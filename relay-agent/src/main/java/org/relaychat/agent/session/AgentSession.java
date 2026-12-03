package org.relaychat.agent.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.policy.AgentText;
import org.relaychat.agent.policy.EvalGrants;
import org.relaychat.agent.policy.Permissions;
import org.relaychat.agent.store.CommandStore;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;
import org.relaychat.agent.wire.PluginEvents;
import org.relaychat.agent.wire.PluginTransport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Relay Agent Browser's session for one account (port of iOS {@code AgentBrowserSession.swift}, contract v2): a bot's
 * commands from the {@code org.relaychat.browser} plugin, claimed by this device (the ack), run one at a time in arrival
 * order after the person allows that bot, their results posted again until the deadline, the phase of every claimed
 * command saved so a relaunch can say what was lost ({@code app_restarted}), cancel of a queued or running command, and
 * the person having the page (a hand-over or Take over: commands refused at once with {@code person_in_control}).
 *
 * <p>Threads (docs/relay/AGENT-BROWSER.md §8.8): all state is confined to one session thread (iOS: the main actor). A
 * command's page work runs on the runner thread and reaches state only through {@link #onSession}. Plugin requests run
 * on their own lanes, so a claim, a result and a hand-over end never queue behind one another or behind long polls.
 * Nothing here ever blocks the main thread; the host's blocking calls are made from the runner or session thread.
 */
public final class AgentSession implements PluginEvents.Listener, ExecutorHost {
    public interface Log {
        void log(String message);
    }

    /** Waits and retries (iOS's values; tests shorten them). */
    public static final class Timing {
        /** The plugin's ack window: a claim is tried for this long. */
        public long ackWindowMs = 8_000;
        public int ackTryTimeoutMs = 5_000;
        public long ackFirstDelayMs = 300;
        public long ackMaxDelayMs = 2_000;
        public int resultTimeoutMs = 20_000;
        public long resultFirstDelayMs = 500;
        public long resultMaxDelayMs = 4_000;
        public long handoverEndForMs = 600_000;
        public long handoverFirstDelayMs = 500;
        public long handoverMaxDelayMs = 8_000;
        /** A device that does not show the app waits before claiming its load report. */
        public long appReportDelayMs = 500;
        /** A pause between commands longer than this ends the task the person minimized the page during. */
        public long personMinimizedGapMs = 30_000;
        /** How often a closed browser is looked for while the person has the page. */
        public long personCheckMs = 1_000;
        /** How long a maximize may take. */
        public long maximizeWaitMs = 1_500;
        /** How long a new browser may take to get its web view. */
        public long openWaitMs = 3_000;
        /** Offscreen: a staged agent page with no command for this long closes (AGENT-OFFSCREEN §3.5, iOS 5 min). */
        public long agentIdleCloseMs = 300_000;
        /** A command waits at most this long for the agent's page to settle between watched and staged (iOS review #3). */
        public long transitWaitMs = 3_000;
    }

    /** Commands that only read the page: a minimized browser stays minimized for them. */
    static final Set<String> READ_ONLY = new HashSet<String>(Arrays.asList("snapshot", "status", "extract", "screenshot", "console", "page_text", "close"));
    /** What a device in the background (or not showing this account) still claims (§8.9). */
    static final Set<String> BACKGROUND = new HashSet<String>(Arrays.asList("page_text", "app_report"));

    public static final String CONSENT_DETAIL = "It will open pages, read them and tap and type on them in Relay's browser. Its page reads leave out what you type into password fields. You can take the page over or stop it at any time.";

    private final PluginTransport transport;
    private final AgentHost.Screens screens;
    private final AgentHost.Ui ui;
    private final AgentHost.AppState app;
    private final KeyValueStore accountStore;
    private final Clock clock;
    private final Timing timing;
    private final Log log;
    public final CommandStore store;
    final Executor executor;

    private final ExecutorService session;
    private final ExecutorService runner;
    private final ScheduledExecutorService ackLane;
    private final ScheduledExecutorService resultLane;
    private final ScheduledExecutorService handoverLane;
    /**
     * The periodic idle / keep-awake gap check only (independent review, minor): on the hand-over lane it waited behind
     * a hand-over end POST (up to 20 s, retried), so the gap could end a run late.
     */
    private final ScheduledExecutorService awakeTimer;
    /** page_text reads (live, with a wall-clock timeout) beside the queue, never on the session thread. */
    private final ExecutorService textLane;
    private volatile Thread sessionThread;
    /** The browser a bot's command acts on now (iOS isBotDriving), for the browsing context's feeds on the main thread. */
    private volatile AgentHost.BrowserPage drivingPage;
    private volatile String drivingBot;
    private volatile boolean stopped;
    /** The account's bot apps (B4); null until the host sets them (app verbs then answer not_supported). */
    private volatile AgentHost.Apps apps;
    /**
     * Offscreen (docs/relay/AGENT-OFFSCREEN.md §3.9, §4): a bot's commands go to the account's own agent page on the
     * stage, never to the person's browser. The app store's {@code agent_offscreen}: on by default since O4; "0" (the debug
     * switch) turns it off, back to the phases 1–8 behaviour.
     */
    private volatile boolean offscreen;
    private final KeyValueStore appStore;
    /**
     * Offscreen: the agent page the session holds while the person does not have it (review B1: the bot owns the page
     * between commands too, so its redirects and late loads are the bot's visits, not the person's).
     */
    private volatile AgentHost.BrowserPage ownedPage;
    /** The person has the page (a hand-over or Take over), for the host's main-thread checks. */
    private volatile boolean personControl;
    /** What a staged page presented and the host answered (§3.6); one-shot, in the next result's {@code dialogs}. */
    private final List<String> pageDialogs = new ArrayList<String>();
    /** Offscreen O3: the process's keep-awake (docs/relay/AGENT-OFFSCREEN.md §6) and this session's account in it. */
    private volatile KeepAwake awake = KeepAwake.none();
    private volatile int awakeAccount;
    /** The debug remote's {@code features add=}: added to every command event (O2's I can't against plugin 0.8.1). */
    private final Set<String> debugFeatures = java.util.Collections.synchronizedSet(new HashSet<String>());

    // Session-thread state.
    private final ArrayDeque<AgentCommand> queue = new ArrayDeque<AgentCommand>();
    private AgentCommand running;
    private boolean executing;
    private final Set<String> resolvedIds = new HashSet<String>();
    private final Set<String> cancelledIds = new HashSet<String>();
    /** Commands whose browser went away while they ran (the activity was destroyed, §8.4). */
    private final Set<String> browserGoneIds = new HashSet<String>();
    private boolean cancelStoppedRun;
    private final Set<String> allowedBots = new HashSet<String>();
    private Permissions permissions;
    /** Site grants and the server's eval list (eval steps 2-5; in memory only, as on iOS). */
    private final EvalGrants evalGrants = new EvalGrants();
    private AgentHost.EvalPrompt evalPrompt;
    /** This session's evals, newest last (debug state; at most 200). */
    private final JsonArray evalLog = new JsonArray();
    /** The bar's code line ("</> …"), recomputed after each command and when grants or permissions change. */
    private String codeLine;
    private boolean coverUp;
    private AgentCommand activeBot;
    private AgentHost.BrowserPage browser;
    /**
     * The running command acts on its bot's own app (iOS {@code runningOnOwnApp}): no permission, eval without a
     * sheet ({@code approval: app}), no bar (the cover still shows), Stop does not interrupt it.
     */
    private boolean runningOnOwnApp;
    private AgentHost.ConsentPrompt consentPrompt;
    private String handOverId;
    private String handOverBot;
    private long handOverSince;
    /** Offscreen (§5.5, §9): the hand-over's cleaned message, whether I can't may end it, where its ring is. */
    private String handOverMessage;
    private boolean handOverDeclinable;
    private Boolean handOverRingTop;
    /** Background claims in flight on the ack lane (the gap holds while one is, review Important 5). */
    private int claimsInFlight;
    /** The pill as last shown (null: none); the agent page's host for it. */
    private AgentHost.Presence presence;
    private String agentHost = "";
    private AgentHost.RequestCard requestCard;
    private long lastDriveAt = -1;
    /** When the last command finished (offscreen idle close). */
    private long lastCommandEndAt = -1;
    private AgentHost.BrowserPage personMinimized;
    private long takenOverSince = -1;
    private String takeOverId;
    private boolean takenOverDuringRun;
    private int refusedWhilePersonHasPage;
    private String giveBackNote;
    private int giveBackSeconds;
    private ScheduledFuture<?> personTimer;
    private String barActivity = "";
    private String barMode = "driving";
    private String barReason;
    private boolean barShown;
    private final List<String> events = new ArrayList<String>();
    /** Claims sent and their outcome (debug state, tests). */
    private int claims;

    public AgentSession(PluginTransport transport, AgentHost.Screens screens, AgentHost.Ui ui, AgentHost.AppState app,
                        KeyValueStore accountStore, KeyValueStore appStore, Clock clock, Timing timing, Log log, String name) {
        this.transport = transport;
        this.screens = screens;
        this.ui = ui;
        this.app = app;
        this.accountStore = accountStore;
        this.clock = clock;
        this.timing = timing != null ? timing : new Timing();
        this.log = log;
        this.store = new CommandStore(accountStore, appStore, clock);
        this.appStore = appStore;
        this.offscreen = !"0".equals(appStore.get("agent_offscreen"));
        this.executor = new Executor(this, clock);
        this.session = Executors.newSingleThreadExecutor(factory("agent-session-" + name, true));
        this.runner = Executors.newSingleThreadExecutor(factory("agent-run-" + name, false));
        this.ackLane = Executors.newScheduledThreadPool(3, factory("agent-ack-" + name, false));
        this.resultLane = Executors.newScheduledThreadPool(2, factory("agent-result-" + name, false));
        this.handoverLane = Executors.newScheduledThreadPool(1, factory("agent-handover-" + name, false));
        this.awakeTimer = Executors.newSingleThreadScheduledExecutor(factory("agent-awake-" + name, false));
        this.textLane = Executors.newCachedThreadPool(factory("agent-text-" + name, false));
    }

    private ThreadFactory factory(final String name, final boolean isSession) {
        return new ThreadFactory() {
            private int n;

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name + (isSession ? "" : "-" + (++n)));
                t.setDaemon(true);
                if (isSession) {
                    sessionThread = t;
                }
                return t;
            }
        };
    }

    // MARK: Lifecycle

    /** Loads the saved permissions and answers what the last launch left unfinished. */
    public void start() {
        post(new Runnable() {
            @Override
            public void run() {
                permissions = Permissions.load(accountStore);
                reportWhatTheLastLaunchLeft();
            }
        });
        // The idle close, the keep-awake gap (§6.1) and the pill's idle state (20 s) are checked on the session thread.
        long period = Math.max(50, Math.min(Math.min(5_000, timing.agentIdleCloseMs / 4), awake.timing.gapMs / 8));
        try {
            awakeTimer.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            idleCheck();
                        }
                    });
                }
            }, period, period, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    /**
     * Session thread, offscreen: a staged agent page without a command for {@link Timing#agentIdleCloseMs} closes as the
     * bot's close would (§3.5); never while a command runs or waits, during a hand-over or take-over, or while watched.
     * The bot's next command reopens it ({@code open}) or answers no_browser.
     */
    private void idleCheck() {
        awakeTick();
        updatePresence();
        AgentHost.BrowserPage p = browser;
        if (!offscreen || p == null || p.appId() != null || running != null || executing || !queue.isEmpty()
                || handOverId != null || takenOverSince >= 0 || consentPrompt != null || evalPrompt != null) {
            return;
        }
        long since = Math.max(lastCommandEndAt, lastDriveAt);
        if (since < 0 || clock.elapsedMs() - since < timing.agentIdleCloseMs) {
            return;
        }
        if (!"staged".equals(screens.placement(p))) {
            return;
        }
        removeBar();
        removeCover();
        browser = null;
        allowedBots.clear();
        evalGrants.clearAll();
        codeLine = null;
        refreshDriving();
        awake.end(awakeAccount, "idle_close");
        note("offscreen: the agent page closed after " + (timing.agentIdleCloseMs / 1000) + " s without a command");
        p.close(false);
        updatePresence();
    }

    /**
     * Session thread: the keep-awake's gap and deadline checks for this account (§6.1), on the thread that also decides
     * background claims, so a claim and the gap never race (review Important 5).
     */
    private void awakeTick() {
        if (offscreen && browser != null && browser.appId() == null && running == null && !browser.isAlive()) {
            // The agent's page closed by itself (✕, the activity's rebuild, a crash) between commands: the run ends
            // now, not at the gap (§6.1 "the page closing"); a popup's opener takes over as before.
            if (liveBrowser() == null) {
                awake.end(awakeAccount, "page_closed");
                removeBar();
                removeCover();
                allowedBots.clear();
                evalGrants.clearAll();
                if (handOverId != null || takenOverSince >= 0) endPersonControl("browser_closed");
                refreshDriving();
                note("offscreen: the agent page closed");
            }
        }
        boolean busy = running != null || executing || !queue.isEmpty() || claimsInFlight > 0;
        String ended = awake.tick(awakeAccount, busy);
        if (ended != null) {
            note("keep-awake released: " + ended);
            updatePresence();
        }
    }

    /** Logged out or the account's live path stopped: nothing more is claimed or posted. */
    public void stop() {
        stopped = true;
        awake.end(awakeAccount, "session_stopped");
        session.shutdownNow();
        runner.shutdownNow();
        ackLane.shutdownNow();
        resultLane.shutdownNow();
        handoverLane.shutdownNow();
        awakeTimer.shutdownNow();
        textLane.shutdownNow();
    }

    public String deviceId() {
        return store.deviceId;
    }

    /** The account's bot apps (B4): {@code app_open}, {@code app_report} and the agent on an app. */
    public void setApps(AgentHost.Apps apps) {
        this.apps = apps;
    }

    /** Offscreen O3: the process's keep-awake (§6) and this session's account in it. Before {@link #start()}. */
    public void setKeepAwake(KeepAwake keepAwake, int account) {
        this.awake = keepAwake != null ? keepAwake : KeepAwake.none();
        this.awakeAccount = account;
    }

    public KeepAwake keepAwake() {
        return awake;
    }

    void post(Runnable r) {
        if (!stopped) {
            try {
                session.execute(r);
            } catch (RuntimeException ignore) {
                // shut down
            }
        }
    }

    /** Runs {@code body} on the session thread and returns its value (from any other thread; blocking). */
    public <T> T onSession(Callable<T> body) {
        if (Thread.currentThread() == sessionThread) {
            try {
                return body.call();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        try {
            Future<T> f = session.submit(body);
            return f.get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void onSessionRun(final Runnable body) {
        onSession(new Callable<Void>() {
            @Override
            public Void call() {
                body.run();
                return null;
            }
        });
    }

    /** A debug event from the host (the browsing context's feeds), in the session's event list. Any thread. */
    public void noteFromOutside(final String event) {
        post(new Runnable() {
            @Override
            public void run() {
                note(event);
            }
        });
    }

    void note(String event) {
        events.add(event);
        while (events.size() > 40) events.remove(0);
        if (log != null) log.log(event);
    }

    // MARK: Events (socket thread → session thread)

    @Override
    public void onEvent(final String name, final JsonObject data) {
        post(new Runnable() {
            @Override
            public void run() {
                handle(name, data);
            }
        });
    }

    @Override
    public void onConnected(final boolean resumed) {
        post(new Runnable() {
            @Override
            public void run() {
                // iOS's hello pulls apps and posts presence (B4, B6); presence only from the foreground (§8.1).
                note("hello" + (resumed ? " (resumed)" : ""));
            }
        });
    }

    private void handle(String name, JsonObject data) {
        if (AgentCommand.RESOLVED_EVENT.equals(name)) {
            String id = AgentCommand.decodeId(data);
            if (id != null) {
                resolvedIds.add(id);
                for (Iterator<AgentCommand> it = queue.iterator(); it.hasNext(); ) {
                    if (it.next().id.equals(id)) {
                        it.remove();
                        store.clearPhase(id);
                    }
                }
            }
            return;
        }
        if (AgentCommand.CANCEL_EVENT.equals(name)) {
            String id = AgentCommand.decodeId(data);
            if (id != null) {
                cancel(id);
            }
            return;
        }
        if (!AgentCommand.COMMAND_EVENT.equals(name)) {
            return;
        }
        AgentCommand wire = AgentCommand.decode(data, clock.wallMs());
        if (wire == null) {
            return;
        }
        // A command is delivered once per device: a WebSocket replay after a reconnect may repeat it.
        if (!store.markSeen(wire.id)) {
            note("replay of " + shortId(wire.id) + " ignored");
            return;
        }
        // The server's deadline on our monotonic clock (v1 keeps it; v2 replaces it with remaining_ms). Every field,
        // features included, is kept (review Important 8).
        AgentCommand c = wire.withDeadline(clock.elapsedMs() + (wire.deadlineMs() - clock.wallMs()));
        for (String f : debugFeaturesCopy()) c = c.withFeature(f);
        final AgentCommand command = c;
        if (!app.isSelectedAccount()) {
            note("not claimed (another account shown): " + command);
            return;
        }
        if (!app.isForeground() && !BACKGROUND.contains(command.action)) {
            if (!claimsInBackground(command)) {
                // The bot gets client_unavailable after the ack window; Relay's presence on resume wakes it (§4.10, §7).
                note("not claimed (background): " + command);
                return;
            }
            // §7: a run's bot while its foreground service holds the page: claimed, and the gap starts over (atomic with
            // the gap check, both on this thread, review Important 5).
            awake.noteClaim(awakeAccount);
            note("claimed in the background (the run's service is up): " + command);
        }
        claimsInFlight++;
        try {
            ackLane.execute(new Runnable() {
                @Override
                public void run() {
                    claimAndQueue(command);
                }
            });
        } catch (RuntimeException e) {
            claimsInFlight--;
        }
    }

    /** §7's table, offscreen only: the run's bot with its service up (WORKING, or WAITING_PERSON before the cap). */
    private boolean claimsInBackground(AgentCommand command) {
        return offscreen && awake.claimsInBackground(awakeAccount, command.botUserId);
    }

    /**
     * Offscreen, Relay in the background, and no run's service holds the page for this bot (the fallback, or the run
     * ended): a claimed or queued page command fails fast instead of waiting for its deadline (review Important 5). It
     * answers client_unavailable as the plugin does when nobody claims, so the bot's side registers its one wake.
     */
    private boolean failsInBackground(AgentCommand command) {
        return offscreen && !app.isForeground() && !BACKGROUND.contains(command.action) && !command.action.startsWith("app_")
                && !awake.claimsInBackground(awakeAccount, command.botUserId);
    }

    private static AgentResult backgroundResult() {
        return AgentResult.failure("client_unavailable", "Relay went to the background on the person's phone before this ran, so the task is paused; it can go on when they open Relay again");
    }

    private List<String> debugFeaturesCopy() {
        synchronized (debugFeatures) {
            return new ArrayList<String>(debugFeatures);
        }
    }

    /** Ack lane: claims the command, then queues it on the session thread. */
    private void claimAndQueue(final AgentCommand command) {
        if (command.action.equals("app_report") && !showsApp(command.string("app")) && !showsWidgets(command.string("app"))) {
            // A device that shows the app claims its load report first; this one answers only if none does.
            sleep(timing.appReportDelayMs);
        }
        final boolean[] cancelRequested = {false};
        if (command.contractVersion >= 2) {
            Long remaining = claim(command, cancelRequested);
            if (remaining == null) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        claimsInFlight = Math.max(0, claimsInFlight - 1);
                    }
                });
                return;
            }
            command.setDeadlineMs(clock.elapsedMs() + remaining);
        } else {
            // A plugin before 0.4.0: the v1 ack claims nothing; the first answer wins.
            resultLane.execute(new Runnable() {
                @Override
                public void run() {
                    transport.request("POST", "v1/commands/" + command.id + "/ack", null, 20_000);
                }
            });
        }
        post(new Runnable() {
            @Override
            public void run() {
                queueClaimed(command, cancelRequested[0]);
            }
        });
    }

    /** Whether this device shows the Apps tab with one of the app's widgets, for the app_report claim. Ack lane. */
    private boolean showsWidgets(String appId) {
        AgentHost.Apps a = apps;
        if (a == null || appId == null || appId.isEmpty()) {
            return false;
        }
        try {
            return a.showsWidgetsOf(appId.toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether this device shows the app now (its screen is open), for the app_report claim. Ack lane. */
    private boolean showsApp(String appId) {
        AgentHost.Apps a = apps;
        if (a == null || appId == null || appId.isEmpty()) {
            return false;
        }
        try {
            return a.openScreen(appId.toLowerCase(java.util.Locale.ROOT)) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * {@code POST /v2/commands/{id}/ack}, again while the network fails, for at most the ack window. The time left, or
     * null when the plugin refused the claim (another device, expired, cancelled: 409) or could not be reached.
     */
    private Long claim(AgentCommand command, boolean[] cancelRequested) {
        JsonObject body = new JsonObject();
        body.addProperty("device_id", store.deviceId);
        body.addProperty("contract_version", 2);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        long started = clock.elapsedMs();
        long delay = timing.ackFirstDelayMs;
        while (!stopped) {
            countClaim();
            PluginTransport.Response response = transport.request("POST", "v2/commands/" + command.id + "/ack", bytes, timing.ackTryTimeoutMs);
            if (response != null) {
                JsonObject object = response.json();
                if (response.status == 200 && object.has("remaining_ms")) {
                    cancelRequested[0] = object.has("cancel_requested") && object.get("cancel_requested").getAsBoolean();
                    return object.get("remaining_ms").getAsLong();
                }
                if (response.status < 500) {
                    final String why = "claim " + shortId(command.id) + ": " + response.status + " " + (object.has("error") ? object.get("error").getAsString() : "");
                    post(new Runnable() {
                        @Override
                        public void run() {
                            note(why);
                        }
                    });
                    return null;
                }
            }
            if (clock.elapsedMs() - started > timing.ackWindowMs) {
                final String why = "claim " + shortId(command.id) + ": gave up";
                post(new Runnable() {
                    @Override
                    public void run() {
                        note(why);
                    }
                });
                return null;
            }
            sleep(delay);
            delay = Math.min(delay * 2, timing.ackMaxDelayMs);
        }
        return null;
    }

    private synchronized void countClaim() {
        claims++;
    }

    private void queueClaimed(AgentCommand command, boolean cancelRequested) {
        claimsInFlight = Math.max(0, claimsInFlight - 1);
        if (cancelRequested) {
            cancelledIds.add(command.id);
        }
        if (resolvedIds.contains(command.id)) {
            return;
        }
        if (command.action.equals("page_text")) {
            // Reads only what the person already looked at: no permission, no queue, no bar, also while the person
            // has the page.
            // The live read waits for the page (a wall-clock timeout, then the kept copy): on its own lane, so the
            // session thread and the queue go on meanwhile.
            store.setPhase(CommandStore.Phase.EXECUTING, command);
            try {
                textLane.execute(new Runnable() {
                    @Override
                    public void run() {
                        AgentResult r;
                        try {
                            r = screens.pageText(command);
                        } catch (Throwable t) {
                            r = AgentResult.failure("action_failed", "the device failed to read the page: " + t);
                        }
                        if (r == null) {
                            r = AgentResult.failure("unknown_page", "the person's phone has no page to read (no browser open, nothing kept)");
                        }
                        final AgentResult result = r;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                note("page_text " + command.botUsername + ": " + (result.ok ? result.extraString("source") : result.error));
                                deliver(result, command);
                            }
                        });
                    }
                });
            } catch (RuntimeException ignore) {
                // shut down
            }
            return;
        }
        store.setPhase(CommandStore.Phase.QUEUED, command);
        if (cancelledIds.contains(command.id)) {
            deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), command);
            return;
        }
        if (personHasPage()) {
            refuseWhilePersonHasPage(command);
            return;
        }
        if (failsInBackground(command)) {
            note("background: " + command + " answered client_unavailable (no service holds the page)");
            deliver(backgroundResult(), command);
            return;
        }
        queue.addLast(command);
        runNext();
    }

    /**
     * Posts the result: again while the network or the server fails, until the command's deadline (the plugin keeps
     * the first; the same bytes again are fine). Its saved phase goes once it is delivered or refused.
     */
    void deliver(AgentResult result, final AgentCommand command) {
        final byte[] body = result.toBytes();
        final String path = command.contractVersion >= 2
                ? "v2/commands/" + command.id + "/result?device_id=" + store.deviceId
                : "v1/commands/" + command.id + "/result";
        store.setPhase(CommandStore.Phase.DELIVERING, command);
        resultLane.execute(new Runnable() {
            long delay = timing.resultFirstDelayMs;

            @Override
            public void run() {
                PluginTransport.Response response = transport.request("POST", path, body, timing.resultTimeoutMs);
                if (response != null && response.status < 500) {
                    final int status = response.status;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            if (status >= 300) {
                                note("result " + shortId(command.id) + ": " + status);
                            }
                            store.clearPhase(command.id);
                        }
                    });
                    return;
                }
                if (clock.elapsedMs() >= command.deadlineMs()) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            note("result " + shortId(command.id) + ": not delivered by the deadline");
                            store.clearPhase(command.id);
                        }
                    });
                    return;
                }
                long wait = delay;
                delay = Math.min(delay * 2, timing.resultMaxDelayMs);
                if (!stopped) {
                    resultLane.schedule(this, wait, TimeUnit.MILLISECONDS);
                }
            }
        });
    }

    /** The bot cancelled a claimed command: a queued one is answered at once, a running one at its next chance. */
    private void cancel(String id) {
        cancelledIds.add(id);
        for (Iterator<AgentCommand> it = queue.iterator(); it.hasNext(); ) {
            AgentCommand command = it.next();
            if (command.id.equals(id)) {
                it.remove();
                deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), command);
                return;
            }
        }
        if (running != null && running.id.equals(id) && consentPrompt != null) {
            consentPrompt.answer(AgentHost.ConsentAnswer.DENY);
        }
        if (running != null && running.id.equals(id) && evalPrompt != null) {
            evalPrompt.answer(AgentHost.EvalAnswer.DENY);
        }
    }

    private void runNext() {
        if (running != null || queue.isEmpty() || personHasPage()) {
            return;
        }
        while (!queue.isEmpty() && failsInBackground(queue.peekFirst())) {
            AgentCommand waiting = queue.removeFirst();
            note("background: queued " + waiting + " answered client_unavailable (no service holds the page)");
            deliver(backgroundResult(), waiting);
        }
        if (queue.isEmpty()) {
            return;
        }
        final AgentCommand command = queue.removeFirst();
        running = command;
        cancelStoppedRun = false;
        runner.execute(new Runnable() {
            @Override
            public void run() {
                AgentResult result;
                try {
                    result = runOnRunner(command);
                } catch (Throwable t) {
                    result = AgentResult.failure("action_failed", "the device failed: " + t);
                }
                final AgentResult done = result;
                post(new Runnable() {
                    @Override
                    public void run() {
                        finish(command, done);
                    }
                });
            }
        });
    }

    private void finish(AgentCommand command, AgentResult result) {
        if (browserGoneIds.remove(command.id) && !"page_frozen".equals(result.error)) {
            result = AgentResult.failure("no_browser", "the browser closed while this ran (Relay's screen was closed); open it again");
        }
        if (!pageDialogs.isEmpty() && !command.action.startsWith("app_")) {
            // What the staged page tried to show since the last result (an alert answered OK, a link to another app
            // cancelled…): told once (AGENT-OFFSCREEN §3.6).
            result.extra.add("dialogs", array(pageDialogs));
            pageDialogs.clear();
        }
        if (cancelledIds.contains(command.id)) {
            if (cancelStoppedRun && result.ok) {
                result = AgentResult.failure("cancelled", "the bot cancelled this command; it stopped early (" + result.outcome + ")");
            } else if (result.ok) {
                result.outcome += " (The cancel came while it ran; it finished anyway.)";
                result.extra.addProperty("cancel_came_late", true);
            } else if (!"page_frozen".equals(result.error)) {
                result = AgentResult.failure("cancelled", "the bot cancelled this command; it stopped before finishing");
            }
        }
        if (!resolvedIds.contains(command.id) || cancelledIds.contains(command.id)) {
            deliver(result, command);
        } else {
            store.clearPhase(command.id);
        }
        running = null;
        lastCommandEndAt = clock.elapsedMs();
        // Keep-awake (§6.1): the gap counts from the last result; the page's own end releases at once.
        if ("page_frozen".equals(result.error) || "page_crashed".equals(result.error)) {
            awake.end(awakeAccount, result.error);
        } else if ("no_browser".equals(result.error) && browser == null) {
            awake.end(awakeAccount, "page_closed");
        } else if ("denied".equals(result.error) && !allowedBots.contains(command.botUserId)) {
            // Only this bot's own run ends (independent review: a second bot's denial ended the first bot's run).
            if (!awake.endIfBot(awakeAccount, command.botUserId, "denied")) awake.commandEnded(awakeAccount, agentHost);
        } else {
            awake.commandEnded(awakeAccount, agentHost);
        }
        updatePresence();
        runNext();
    }

    // MARK: Running a command (runner thread)

    private AgentResult runOnRunner(final AgentCommand command) {
        String early = onSession(new Callable<String>() {
            @Override
            public String call() {
                if (clock.elapsedMs() > command.deadlineMs() || resolvedIds.contains(command.id)) return "timeout";
                if (cancelledIds.contains(command.id)) return "cancelled";
                return null;
            }
        });
        if ("timeout".equals(early)) {
            return AgentResult.failure("timeout", "the command expired before the device could run it");
        }
        if ("cancelled".equals(early)) {
            return AgentResult.failure("cancelled", "the bot cancelled this command before it ran");
        }
        if (command.action.startsWith("app_")) {
            return runAppCommand(command);
        }
        // Offscreen: the last target, an app on top, else the account's agent page; never the person's browser (§4.1).
        final AgentHost.BrowserPage top = offscreen ? offscreenTarget() : screens.topPage();
        // The bot's own app on top: the person's own tool, no permission (iOS runningOnOwnApp). A website address with
        // an app on top opens a new browser, which needs the permission as always.
        final boolean opensWebsite = (command.action.equals("open") || command.action.equals("navigate")) && command.string("url") != null;
        final AgentHost.BrowserPage ownPage = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                AgentHost.BrowserPage p = top != null ? top : (browser != null && browser.isAlive() ? browser : null);
                runningOnOwnApp = !opensWebsite && p != null && p.appId() != null && command.botUserId.equals(p.appBotUserId());
                return runningOnOwnApp ? p : null;
            }
        });
        if (ownPage != null) {
            if (command.action.equals("hand_over")) {
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        runningOnOwnApp = false;
                    }
                });
                return AgentResult.failure("not_supported", "the page is the person's app: they can use it already; ask them in the chat instead of handing it over");
            }
            return execute(command);
        }
        final boolean noPage = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                // A sign-in popup that closed hands the browser back to its opener (§4.9): the same permission.
                liveBrowser();
                if (browser == null) {
                    // The browser the person allowed was closed: ask again (unless the bot is always allowed).
                    allowedBots.clear();
                    evalGrants.clearAll();
                    removeBar();
                    removeCover();
                }
                return top == null && browser == null;
            }
        });
        if (noPage && !command.action.equals("open") && !command.action.equals("navigate")) {
            // Nothing to act on: answer at once, without asking (asking first answered no_browser anyway).
            if (command.action.equals("close") || command.action.equals("status")) {
                return AgentResult.ok("no browser is open");
            }
            return AgentResult.failure("no_browser", noBrowserDetail());
        }
        boolean allowed = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return allowedBots.contains(command.botUserId);
            }
        });
        if (!allowed) {
            if (command.action.equals("close")) {
                return AgentResult.ok("no browser is open");
            }
            final String bot = command.botUserId;
            boolean ask = onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return !permissions.alwaysAllowed.contains(bot) || permissions.askNextTime.contains(bot);
                }
            });
            if (ask) {
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        store.setPhase(CommandStore.Phase.CONSENT, command);
                    }
                });
                final boolean[] unanswered = {false};
                final AgentHost.ConsentAnswer answer = askConsent(command, unanswered);
                String after = onSession(new Callable<String>() {
                    @Override
                    public String call() {
                        if (cancelledIds.contains(command.id)) return "cancelled";
                        if (resolvedIds.contains(command.id)) return "resolved";
                        return null;
                    }
                });
                if ("cancelled".equals(after)) {
                    return AgentResult.failure("cancelled", "the bot cancelled this command while the person was asked");
                }
                if ("resolved".equals(after)) {
                    return AgentResult.failure("timeout", "the bot stopped waiting");
                }
                if (answer == AgentHost.ConsentAnswer.DENY) {
                    if (unanswered[0]) {
                        return AgentResult.failure("denied", "nobody answered the permission card on the person's phone before the command's deadline, so "
                                + command.botName() + " may not use their browser");
                    }
                    return AgentResult.failure("denied", "the person did not allow " + command.botName() + " to use their browser");
                }
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        Permissions updated = permissions.copy();
                        updated.askNextTime.remove(bot);
                        if (answer == AgentHost.ConsentAnswer.ALWAYS && !updated.alwaysAllowed.contains(bot)) {
                            updated.alwaysAllowed.add(bot);
                        }
                        savePermissions(updated);
                    }
                });
            }
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    allowedBots.add(bot);
                }
            });
        }
        return execute(command);
    }

    // MARK: Bot apps (runner thread)

    /**
     * {@code app_open {app}}: shows the bot's app (its cached head) so the browser tools act on it; {@code app_report
     * {app, version, wait_ms?, screenshot?}}: after a push, how the open app loaded that version, or that it is not
     * open (iOS {@code runAppCommand}). No permission: an app is the person's own tool, made by this bot.
     */
    private AgentResult runAppCommand(final AgentCommand command) {
        String raw = command.string("app");
        final String appId = raw != null ? raw.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (appId.isEmpty()) {
            return AgentResult.failure("bad_args", command.action + " needs app (the app id)");
        }
        final AgentHost.Apps a = apps;
        if (a == null) {
            return AgentResult.failure("not_supported", "this Relay has no bot apps (" + command.action + ")");
        }
        if (!command.action.equals("app_open") && !command.action.equals("app_report")) {
            return AgentResult.failure("unknown_action", "unknown app action " + command.action + "; use app_open or app_report");
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                store.setPhase(CommandStore.Phase.EXECUTING, command);
            }
        });
        if (a.botOf(appId) == null) {
            a.pull(command.action + " " + appId);
        }
        String bot = a.botOf(appId);
        if (bot == null) {
            return AgentResult.failure("app_not_found", "the device has no app " + appId + " (deleted, or not this person's)");
        }
        if (!bot.equals(command.botUserId)) {
            return AgentResult.failure("not_your_app", appId + " was made by another bot");
        }
        String version = command.string("version");
        if (version != null && !version.isEmpty()) {
            a.ensureVersion(appId, version);
        }
        String name = a.nameOf(appId);
        String head = a.headOf(appId) != null ? a.headOf(appId) : "";
        boolean page = a.hasPage(appId);
        if (command.action.equals("app_open")) {
            if (!page) {
                // A widget-only app (relay.json "page": false) has nothing to show; its widgets are what app_report renders.
                AgentResult refused = AgentResult.failure("no_page", appId + " is a widget-only app (relay.json page: false): it has no page to open; app_report shows its widgets");
                refused.extra.addProperty("app", appId);
                refused.extra.addProperty("page", false);
                return refused;
            }
            final AgentHost.AppPage screen = a.show(appId);
            if (screen == null) {
                return AgentResult.failure("unavailable", "the app cannot be shown now");
            }
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (browser != null && !screen.equals(browser)) {
                        removeBar();
                    }
                    browser = screen;
                    note("app_open " + appId + " for " + command.botUsername);
                }
            });
            JsonObject report = screen.loadReport(head, 8_000);
            report.remove("waited_ms");
            boolean ok = report.has("reloaded") && report.get("reloaded").getAsBoolean();
            AgentResult result = ok
                    ? AgentResult.ok("showing " + name + " (" + appId + " " + (head.isEmpty() ? "no version" : head) + ") on the person's phone; the browser tools (snapshot, click, type, screenshot, console, eval) now act on it")
                    : AgentResult.failure("not_reloaded", "showing " + name + " (" + appId + ") on the person's phone, but " + (report.has("detail") ? report.get("detail").getAsString() : "it did not finish loading"));
            PageRuntime runtime = screen.runtime();
            if (runtime != null) {
                result.url = runtime.url();
                result.title = runtime.title();
            }
            for (Map.Entry<String, com.google.gson.JsonElement> e : report.entrySet()) result.extra.add(e.getKey(), e.getValue());
            if (ok) {
                // Through the executor: the agent's indexes then name this observation's elements.
                result = executor.attachObservation(result);
            }
            return result;
        }
        // app_report
        String want = version != null && !version.isEmpty() ? version : head;
        Integer waitArg = command.integer("wait_ms");
        long wait = Math.min(Math.max(waitArg != null ? waitArg : 3_000, 200), 15_000);
        boolean background = !app.isForeground();
        // Widgets first: they render whether or not the app is open (docs/relay-agent-browser.md "Widgets").
        com.google.gson.JsonArray widgets = a.widgetReports(appId, want, background, Math.max(wait, 4_000));
        boolean wantsSheet = "widgets".equals(command.string("screenshot"));
        Boolean shotArg = command.bool("screenshot");
        boolean wantsShot = shotArg != null && shotArg;
        AgentHost.AppPage screen = page ? a.openScreen(appId) : null;
        if (screen == null) {
            AgentResult result = AgentResult.ok(page
                    ? name + " is not open on the person's phone; " + want
                    + " is cached there (its icon in the Apps tab shows New or Updated) and loads when they open it"
                    : name + " is a widget-only app (page: false): it has no page to open; " + want + " is cached on the person's phone");
            result.extra.addProperty("open", false);
            if (!page) result.extra.addProperty("page", false);
            result.extra.addProperty("app", appId);
            result.extra.addProperty("cached_version", a.cachedVersion(appId));
            if (widgets != null) {
                result.extra.add("widgets", widgets);
                result.outcome += "; " + describeWidgets(widgets);
                if ((wantsShot || wantsSheet) && !background) {
                    result.imageJpeg = a.widgetSheet(appId);
                }
            }
            return result;
        }
        JsonObject report = screen.loadReport(want, wait);
        boolean reloaded = report.has("reloaded") && report.get("reloaded").getAsBoolean();
        int errors = report.has("errors") && report.get("errors").isJsonArray() ? report.getAsJsonArray("errors").size() : 0;
        AgentResult result = reloaded
                ? AgentResult.ok("the open app reloaded " + want + " in " + (report.has("load_ms") ? report.get("load_ms").getAsString() : "0") + " ms with " + errors + " error" + (errors == 1 ? "" : "s"))
                : AgentResult.failure("not_reloaded", report.has("detail") ? report.get("detail").getAsString() : "the open app did not reload");
        for (Map.Entry<String, com.google.gson.JsonElement> e : report.entrySet()) result.extra.add(e.getKey(), e.getValue());
        if (widgets != null) {
            result.extra.add("widgets", widgets);
            result.outcome += "; " + describeWidgets(widgets);
        }
        PageRuntime runtime = screen.runtime();
        if (runtime != null) {
            result.url = runtime.url();
        }
        if (wantsSheet && widgets != null && !background) {
            result.imageJpeg = a.widgetSheet(appId);
        } else if (wantsShot && runtime != null) {
            result.imageJpeg = runtime.screenshotJpeg(900, 70);
        }
        return result;
    }

    /** The outcome's part about the widgets of an app_report (iOS {@code describeWidgets}). */
    static String describeWidgets(com.google.gson.JsonArray widgets) {
        return org.relaychat.agent.apps.WidgetReports.describe(widgets);
    }

    /**
     * Asks the person (blocking the runner) until they answer, the bot cancels, or the deadline ({@code unanswered[0]}:
     * nobody answered). Offscreen: a card, never a sheet over the person's screen (§5.5).
     */
    private AgentHost.ConsentAnswer askConsent(final AgentCommand command, boolean[] unanswered) {
        String detail = CONSENT_DETAIL;
        String url = command.string("url");
        String wantedHost = "";
        if (url != null) {
            String host = Executor.uriHost(url);
            if (host == null) host = Executor.uriHost("https://" + url);
            if (host != null) {
                detail = "It wants to open " + host + ".\n\n" + detail;
                wantedHost = host;
            }
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AgentHost.ConsentAnswer[] answer = {AgentHost.ConsentAnswer.DENY};
        AgentHost.ConsentListener listener = new AgentHost.ConsentListener() {
            @Override
            public void onAnswer(AgentHost.ConsentAnswer a) {
                answer[0] = a;
                latch.countDown();
            }
        };
        final AgentHost.ConsentPrompt prompt = offscreen
                ? ui.askConsentCard(AgentText.clean(command.botName(), 60), wantedHost, CONSENT_DETAIL, listener)
                : ui.askConsent(command.botName(), detail, listener);
        if (prompt == null) {
            return AgentHost.ConsentAnswer.DENY;
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                consentPrompt = prompt;
                note("consent asked for " + command.botUsername);
            }
        });
        try {
            long wait = Math.max(1_000, command.deadlineMs() - clock.elapsedMs());
            if (!latch.await(wait, TimeUnit.MILLISECONDS)) {
                // The bot stops waiting at its deadline: unanswered counts as Don't Allow.
                unanswered[0] = true;
                prompt.answer(AgentHost.ConsentAnswer.DENY);
            }
        } catch (InterruptedException e) {
            prompt.answer(AgentHost.ConsentAnswer.DENY);
            Thread.currentThread().interrupt();
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (consentPrompt == prompt) consentPrompt = null;
                note("consent " + answer[0].name().toLowerCase() + " for " + command.botUsername);
            }
        });
        return answer[0];
    }

    /** Runs an allowed command on the page (the executor), with the bar's state kept. */
    private AgentResult execute(final AgentCommand command) {
        // Keep-awake (§6.1): a run starts with the first command executed on the agent's page after consent. The host
        // for the notification: the address the command opens, else the page's (read here, off the session thread).
        String opens = command.string("url");
        String wantedHost = opens != null ? Executor.uriHost(opens.contains("://") ? opens : "https://" + opens) : null;
        final String startHost = wantedHost != null ? wantedHost : agentHostNow();
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (offscreen && !runningOnOwnApp && handOverId == null) {
                    if (startHost != null && !startHost.isEmpty()) agentHost = startHost;
                    awake.commandStarted(awakeAccount, command.botUserId, command.botName(), agentHost, command.deadlineMs());
                }
                store.setPhase(CommandStore.Phase.EXECUTING, command);
                activeBot = command;
                // Keeping the page minimized is for the task in progress (iOS personMinimized).
                if (lastDriveAt >= 0 && clock.elapsedMs() - lastDriveAt > timing.personMinimizedGapMs) {
                    personMinimized = null;
                }
                lastDriveAt = clock.elapsedMs();
                executing = true;
                takenOverDuringRun = false;
                updateBar();
                updateCover();
                updatePresence();
            }
        });
        AgentResult result;
        try {
            result = executor.execute(command);
        } finally {
            final AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
                @Override
                public AgentHost.BrowserPage call() {
                    executing = false;
                    updateCover();
                    return browser;
                }
            });
            if (page != null) {
                screens.driving(page, false);
            }
        }
        boolean wantsObservation = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return giveBackNote != null && !command.action.equals("hand_over");
            }
        });
        if (wantsObservation) {
            final AgentResult current = result;
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (!command.action.equals("close")) {
                        // The page may have changed under the bot: say so, and show it as it is now.
                        current.outcome = giveBackNote + " " + current.outcome;
                        current.extra.addProperty("person_had_page_s", giveBackSeconds);
                    }
                    giveBackNote = null;
                }
            });
            if (!command.action.equals("close") && result.observation == null && !"page_frozen".equals(result.error)) {
                result = executor.attachObservation(result);
            }
        }
        final AgentResult finalResult = result;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (takenOverDuringRun) {
                    takenOverDuringRun = false;
                    finalResult.outcome += " The person took the page over while this ran; until they give it back your commands answer person_in_control.";
                    finalResult.extra.addProperty("taken_over", true);
                    if (takenOverSince >= 0 && takeOverId != null) {
                        CommandStore.PersonWait wait = new CommandStore.PersonWait(takeOverRecordId(takeOverId, command.botUserId), "take_over", command.botUserId, command.channelId);
                        store.addPersonWait(wait);
                        finalResult.extra.addProperty("handover_id", wait.id);
                        finalResult.extra.addProperty("handover_kind", wait.kind);
                    }
                }
                if (command.action.equals("close")) {
                    allowedBots.remove(command.botUserId);
                    evalGrants.clearBot(command.botUserId);
                }
                if (command.action.equals("eval")) {
                    evalGrants.setAllowedSites(command.evalAllowedSites);
                    String approval = finalResult.extraString("approval");
                    if (approval != null) {
                        JsonObject entry = new JsonObject();
                        entry.addProperty("time", clock.wallMs());
                        entry.addProperty("bot", command.botUsername);
                        entry.addProperty("botUserId", command.botUserId);
                        entry.addProperty("origin", finalResult.extraString("origin") != null ? finalResult.extraString("origin") : "");
                        entry.addProperty("approval", approval);
                        entry.addProperty("codeLength", command.string("code") != null ? command.string("code").length() : 0);
                        entry.addProperty("ok", finalResult.ok);
                        evalLog.add(entry);
                        while (evalLog.size() > 200) evalLog.remove(0);
                    }
                }
                barActivity = "";
                runningOnOwnApp = false;
            }
        });
        // The code line reads the page's address (the main thread), so it is worked out here, off the session thread.
        refreshCodeLine();
        return result;
    }

    /** Works out the bar's code line for the bot driving the page shown and updates the bar. Runner thread. */
    private void refreshCodeLine() {
        final AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        PageRuntime runtime = page != null && page.isAlive() ? page.runtime() : null;
        final String url = runtime != null && !runtime.isFrozen() ? runtime.url() : null;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                codeLine = activeBot != null && url != null
                        ? evalGrants.barLine(activeBot.botUserId, url, allowedBots, permissions) : null;
                updateBar();
                String h = url != null ? Executor.uriHost(url) : null;
                if (h != null && page != null && page.appId() == null) {
                    agentHost = h;
                    awake.hostChanged(awakeAccount, h);
                }
            }
        });
    }

    /** Runner thread: the agent page's host now (the page's address), or null. */
    private String agentHostNow() {
        AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        PageRuntime runtime = page != null && page.appId() == null && page.isAlive() ? page.runtime() : null;
        String url = runtime != null && !runtime.isFrozen() ? runtime.url() : null;
        return url != null ? Executor.uriHost(url) : null;
    }

    /** The plugin's take-over record id: {@code pc-} + 36 + {@code -} + 8 (its ids are at most 64, §8.9). */
    static String takeOverRecordId(String base, String bot) {
        return "pc-" + prefix(base, 36) + "-" + prefix(bot, 8);
    }

    // MARK: ExecutorHost (runner thread)

    @Override
    public PageRuntime agentPage(boolean open, String url) {
        if (offscreen) {
            return offscreenPage(open, url);
        }
        AgentHost.BrowserPage top = screens.topPage();
        final AgentHost.BrowserPage current = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        AgentHost.BrowserPage page = top != null ? top : (current != null && current.isAlive() ? current : null);
        if (page != null && !(url != null && page.appId() != null)) {
            // (A website never opens inside an app: an address with an app on top opens a new browser.)
            final String action = onSession(new Callable<String>() {
                @Override
                public String call() {
                    return running != null ? running.action : "";
                }
            });
            final AgentHost.BrowserPage p = page;
            boolean keptByPerson = onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return p.equals(personMinimized);
                }
            });
            if (screens.isMinimized(page) && keptByPerson && !action.equals("hand_over")) {
                noteOnSession("browser: kept minimized for " + action + " (the person put it away)");
            } else if (screens.isMinimized(page) && !READ_ONLY.contains(action)) {
                noteOnSession("browser: maximized the minimized browser for " + action);
                screens.maximize(page);
                long started = clock.elapsedMs();
                while (screens.isMinimized(page) && clock.elapsedMs() - started < timing.maximizeWaitMs) {
                    sleep(50);
                }
            }
            screens.driving(page, true);
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (!p.equals(browser)) {
                        removeBar();
                    }
                    browser = p;
                    showBar();
                    // The command acts on this browser now: the cover too (it went up at the start only when the
                    // browser was already known, so the first command on a new browser had none).
                    updateCover();
                }
            });
            PageRuntime runtime = page.runtime();
            if (runtime != null) {
                return runtime;
            }
        }
        if (!open) {
            return null;
        }
        final AgentHost.BrowserPage opened = screens.openBrowser(url != null ? url : "https://duckduckgo.com/");
        if (opened == null) {
            return null;
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (browser != null && !opened.equals(browser)) {
                    removeBar();
                }
                browser = opened;
                refreshDriving();
            }
        });
        long started = clock.elapsedMs();
        while (clock.elapsedMs() - started < timing.openWaitMs) {
            PageRuntime runtime = opened.runtime();
            if (runtime != null) {
                screens.driving(opened, true);
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        showBar();
                        updateCover();
                    }
                });
                return runtime;
            }
            sleep(50);
        }
        return opened.runtime();
    }

    /**
     * Runner thread, offscreen on (AGENT-OFFSCREEN §4.1 rules 3-4): the last target while it lives (the agent page, its
     * popup, or the app {@code app_open} showed), else a bot app on top, else the account's agent page; null when none.
     * The person's own browsers (shown or minimized) are never a target.
     */
    private AgentHost.BrowserPage offscreenTarget() {
        settle();
        AgentHost.BrowserPage last = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return liveBrowser();
            }
        });
        if (last != null && (last.appId() != null || screens.placement(last) != null) && last.isAlive()) {
            return last;
        }
        AgentHost.BrowserPage top = screens.topPage();
        if (top != null && top.appId() != null) {
            return top;
        }
        AgentHost.BrowserPage mine = screens.agentPage();
        return mine != null && mine.isAlive() ? mine : null;
    }

    /**
     * Runner thread: while the agent's page is in transit between watched and staged (the person's ⌄, swipe down or
     * Back; an animation of ~250 ms), wait for it to settle, at most {@link Timing#transitWaitMs}: a command that came
     * meanwhile runs on the same page once it is placed, never on a page being moved and never no_browser (iOS
     * review #3).
     */
    private void settle() {
        AgentHost.BrowserPage p = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        if (p == null) p = screens.agentPage();
        if (p == null || !screens.inTransit(p)) return;
        long started = clock.elapsedMs();
        while (screens.inTransit(p) && clock.elapsedMs() - started < timing.transitWaitMs) {
            sleep(50);
        }
        final long waited = clock.elapsedMs() - started;
        noteOnSession("offscreen: waited " + waited + " ms for the page to settle (watched → staged)");
    }

    /**
     * Runner thread, offscreen on: the page a command acts on (§4.1). An address with an app as the target, or no
     * target, makes the agent page on the stage (rule 1, 6): at the address, else at the person's live address, else a
     * blank search start. Nothing is maximized and nothing is shown.
     */
    private PageRuntime offscreenPage(boolean open, String url) {
        AgentHost.BrowserPage page = offscreenTarget();
        if (page != null && url != null && page.appId() != null) {
            // A website never opens inside an app: the agent page (made if needed) takes the address.
            AgentHost.BrowserPage mine = screens.agentPage();
            page = mine != null && mine.isAlive() ? mine : null;
        }
        if (page != null) {
            final AgentHost.BrowserPage p = page;
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (!p.equals(browser)) {
                        removeBar();
                    }
                    browser = p;
                    showBar();
                    updateCover();
                }
            });
            PageRuntime runtime = page.runtime();
            if (runtime != null) {
                return runtime;
            }
        }
        if (!open) {
            return null;
        }
        String target = url;
        if (target == null) {
            String live = screens.personLiveUrl();
            target = live != null && (live.startsWith("https://") || live.startsWith("http://")) ? live : "https://duckduckgo.com/";
        }
        final AgentHost.BrowserPage opened = screens.openAgentPage(target);
        if (opened == null) {
            return null;
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (browser != null && !opened.equals(browser)) {
                    removeBar();
                }
                browser = opened;
                note("offscreen: the agent page opened on the stage");
                showBar();
                updateCover();
            }
        });
        long started = clock.elapsedMs();
        while (clock.elapsedMs() - started < timing.openWaitMs) {
            PageRuntime runtime = opened.runtime();
            if (runtime != null) {
                return runtime;
            }
            sleep(50);
        }
        return opened.runtime();
    }

    @Override
    public boolean handOver(final AgentCommand command, final String reason, final String message, final Boolean ringTop) {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (browser == null) {
                    return false;
                }
                startHandOver(command.id, command.botUserId, command.botName(), reason, command.string("reason"), message, command.handOverDeclinable(), ringTop);
                store.addPersonWait(new CommandStore.PersonWait(command.id, "hand_over", command.botUserId, command.channelId, command.handOverDeclinable()));
                return true;
            }
        });
    }

    @Override
    public boolean offscreen() {
        return offscreen;
    }

    @Override
    public String noBrowserDetail() {
        String plain = "no browser is open on the person's device; call open (with a url) first";
        if (!offscreen) return plain;
        String live = null;
        try {
            live = screens.personLiveUrl();
        } catch (RuntimeException ignored) {
        }
        if (live == null || !(live.startsWith("https://") || live.startsWith("http://"))) {
            return "no page of yours is open; call open (with a url) first";
        }
        // §4.1 rule 5: the person's own browser is never the bot's.
        return "no page of yours is open; the person's own browser shows " + PageSnapshot.prefix(live, 300)
                + " (it is theirs, not yours): open that address in your own page, or read it with page_text";
    }

    /**
     * Session thread: the person has the page for the bot. Offscreen (§5.3, §5.5, §6.1): the pill's attention, the
     * request card (shown when they watch), the keep-awake's WAITING_PERSON ("needs you" notification).
     */
    private void startHandOver(String id, String botUserId, String botName, String reason, String cardReason, String message, boolean declinable, Boolean ringTop) {
        handOverId = id;
        handOverBot = botUserId;
        handOverSince = clock.elapsedMs();
        refusedWhilePersonHasPage = 0;
        String cleanMessage = message != null ? AgentText.clean(message) : "";
        String cleanReason = cardReason != null ? AgentText.clean(cardReason) : "";
        handOverMessage = !cleanMessage.isEmpty() ? cleanMessage : !cleanReason.isEmpty() ? cleanReason
                : AgentText.clean(botName, 60) + " needs you to finish something on this page. Tap Done when you're finished.";
        handOverDeclinable = declinable;
        handOverRingTop = ringTop;
        barMode = "hand_over";
        barReason = reason;
        showBar();
        startPersonTimer();
        updateCover();
        if (offscreen && browser != null && browser.appId() == null) {
            screens.personFocus(browser, true);
            awake.handOver(awakeAccount, handOverMessage, declinable);
            requestCard = new AgentHost.RequestCard(AgentText.clean(botName, 60), agentHost, handOverMessage, declinable, ringTop);
            ui.requestCard(browser, requestCard, requestActions);
        }
        updatePresence();
    }

    @Override
    public void closeBrowser(final boolean frozen) {
        // Review Important 5: in the background (a forceVisible regression makes a working page look frozen there) the
        // shared renderer is never terminated, which would kill the person's tabs: the page closes, the holds go.
        // Independent review (Important 2): the host still gets the real frozen. Its ladder closes the page and asks
        // "in front?" right before the terminate; refused there, the stuck renderer (which the person's own pages
        // share) is recovered when Relay comes to the front, with "This page stopped" on their pages.
        final boolean terminate = frozen && app.isForeground();
        AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                awake.end(awakeAccount, frozen ? (terminate ? "page_frozen" : "page_frozen_background") : "close");
                AgentHost.BrowserPage p = browser;
                evalGrants.clearAll();
                if (p == null && runningOnOwnApp) {
                    // close as a bot's first command on its own app: the session has not taken the page yet.
                    p = screens.topPage();
                }
                removeBar();
                removeCover();
                browser = null;
                if (handOverId != null || takenOverSince >= 0) {
                    endPersonControl("browser_closed");
                }
                refreshDriving();
                note(frozen ? "browser closed: page_frozen" + (terminate ? "" : " (in the background: no renderer terminate now; the host recovers it in front)") : "browser closed by the bot");
                updatePresence();
                return p;
            }
        });
        if (page != null) {
            page.close(frozen);
        }
    }

    @Override
    public String interruption() {
        return onSession(new Callable<String>() {
            @Override
            public String call() {
                if (running != null && cancelledIds.contains(running.id)) {
                    cancelStoppedRun = true;
                    return "the bot cancelled this command";
                }
                if (personHasPage()) {
                    return "the person took the page over";
                }
                if (running != null && !allowedBots.contains(running.botUserId) && !runningOnOwnApp) {
                    return "the person stopped you";
                }
                return null;
            }
        });
    }

    @Override
    public void activity(final String text) {
        post(new Runnable() {
            @Override
            public void run() {
                barActivity = text;
                updateBar();
            }
        });
    }

    @Override
    public String pendingHttpAuth() {
        AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        return page != null ? screens.pendingHttpAuth(page) : null;
    }

    @Override
    public String approveEval(final AgentCommand command, final String url, final String origin, final String purpose, final String code, final String world) {
        final String bot = command.botUserId;
        String decided = onSession(new Callable<String>() {
            @Override
            public String call() {
                if (resolvedIds.contains(command.id) || cancelledIds.contains(command.id)) return "denied";
                EvalGrants.Decision d = evalGrants.decide(bot, url, command.evalAllowedSites, allowedBots, permissions);
                if (d == EvalGrants.Decision.TRUSTED) return "trusted";
                if (d == EvalGrants.Decision.SITE) return "site";
                if (d == EvalGrants.Decision.REFUSED) return "denied";
                return null;
            }
        });
        if (decided != null) {
            return decided;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AgentHost.EvalAnswer[] answer = {AgentHost.EvalAnswer.DENY};
        AgentHost.EvalListener listener = new AgentHost.EvalListener() {
            @Override
            public void onAnswer(AgentHost.EvalAnswer a) {
                answer[0] = a;
                latch.countDown();
            }
        };
        // Offscreen: a card whose Review… opens the code sheet at the person's tap (§5.5).
        final AgentHost.EvalPrompt prompt = offscreen
                ? ui.askEvalCard(AgentText.clean(command.botName(), 60), origin, purpose, code, world, listener)
                : ui.askEval(command.botName(), origin, purpose, code, world, listener);
        final boolean[] unanswered = {false};
        if (prompt == null) {
            return "denied";
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                evalPrompt = prompt;
                note("code sheet for " + command.botUsername + " on " + origin);
            }
        });
        try {
            long wait = Math.max(1_000, command.deadlineMs() - clock.elapsedMs());
            if (!latch.await(wait, TimeUnit.MILLISECONDS)) {
                // The bot stops waiting at its deadline: unanswered counts as Don't Allow.
                unanswered[0] = true;
                prompt.answer(AgentHost.EvalAnswer.DENY);
            }
        } catch (InterruptedException e) {
            prompt.answer(AgentHost.EvalAnswer.DENY);
            Thread.currentThread().interrupt();
        }
        return onSession(new Callable<String>() {
            @Override
            public String call() {
                if (evalPrompt == prompt) evalPrompt = null;
                note("code sheet " + (unanswered[0] ? "unanswered" : answer[0].name().toLowerCase()) + " for " + command.botUsername);
                if (resolvedIds.contains(command.id) || cancelledIds.contains(command.id)) return "denied";
                if (unanswered[0] && offscreen) return "unanswered";
                switch (answer[0]) {
                    case ONCE:
                        return "once";
                    case SITE:
                        // Only while the bot still holds the browser (Stop may have ended it meanwhile).
                        if (!evalGrants.grantSite(bot, origin, allowedBots)) return "denied";
                        codeLine = evalGrants.barLine(bot, url, allowedBots, permissions);
                        updateBar();
                        return "site";
                    default:
                        return "denied";
                }
            }
        });
    }

    @Override
    public boolean isOwnApp(final String url, final String botUserId) {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                // The page the command acts on is the bot's own app (its screen names its bot).
                return runningOnOwnApp && browser != null && browser.appId() != null && botUserId.equals(browser.appBotUserId());
            }
        });
    }

    // MARK: The bar (session thread)

    private void showBar() {
        if (browser == null || browser.appId() != null) {
            // A bot app is the person's own tool: no bar over it.
            return;
        }
        if (running != null && !allowedBots.contains(running.botUserId)) {
            // The person stopped this bot while its command was starting: the bar stays away.
            return;
        }
        barShown = true;
        ui.showBar(browser, barState(), barActions);
    }

    private void updateBar() {
        if (barShown && browser != null) {
            ui.showBar(browser, barState(), barActions);
        }
    }

    private void removeBar() {
        if (barShown) {
            barShown = false;
            ui.removeBar();
        }
    }

    private AgentHost.BarState barState() {
        String name = activeBot != null ? activeBot.botName() : "Agent";
        boolean forgettable = activeBot != null && permissions != null && permissions.alwaysAllowed.contains(activeBot.botUserId);
        return new AgentHost.BarState(name, barMode, barActivity, barReason, refusedWhilePersonHasPage, codeLine, forgettable,
                offscreen && handOverId != null && browser != null && browser.appId() == null);
    }

    // MARK: The cover (session thread)

    /** Up while a command acts on the page, except while the person has it (Take over, a hand-over). */
    private void updateCover() {
        boolean wanted = executing && takenOverSince < 0 && handOverId == null && browser != null;
        refreshDriving();
        if (wanted == coverUp) {
            return;
        }
        coverUp = wanted;
        ui.setCover(browser, wanted, activeBot != null ? activeBot.botName() : "Agent");
    }

    /** Session thread: what {@link #isBotDriving} answers (the cover's condition, without touching the cover). */
    private void refreshDriving() {
        boolean driving = executing && takenOverSince < 0 && handOverId == null && browser != null;
        drivingPage = driving ? browser : null;
        personControl = takenOverSince >= 0 || handOverId != null;
        ownedPage = offscreen && browser != null && browser.appId() == null && !personControl ? browser : null;
        drivingBot = (driving || ownedPage != null) && activeBot != null ? activeBot.botName() : null;
    }

    private void removeCover() {
        if (coverUp) {
            coverUp = false;
            ui.setCover(browser, false, "");
        }
    }

    private final AgentHost.BarActions barActions = new AgentHost.BarActions() {
        @Override
        public void done() {
            finishHandOver();
        }

        @Override
        public void stop(boolean forget) {
            AgentSession.this.stopAgent(forget);
        }

        @Override
        public void takeOver() {
            AgentSession.this.takeOver();
        }

        @Override
        public void giveBack() {
            giveBackPage();
        }
    };

    // MARK: The person has the page (session thread)

    /** The bot handed the page over, or the person took it. A browser closed meanwhile ends it. */
    private boolean personHasPage() {
        if (handOverId == null && takenOverSince < 0) {
            return false;
        }
        if (liveBrowser() == null) {
            endPersonControl("browser_closed");
            return false;
        }
        return true;
    }

    private void refuseWhilePersonHasPage(AgentCommand command) {
        CommandStore.PersonWait wait;
        if (handOverId != null && command.botUserId.equals(handOverBot)) {
            wait = new CommandStore.PersonWait(handOverId, "hand_over", command.botUserId, command.channelId);
        } else {
            String base = handOverId != null ? handOverId : (takeOverId != null ? takeOverId : UUID.randomUUID().toString());
            wait = new CommandStore.PersonWait(takeOverRecordId(base, command.botUserId), "take_over", command.botUserId, command.channelId);
            store.addPersonWait(wait);
        }
        String detail = handOverId != null
                ? "the person is still doing what you handed the page over for; a message comes in this chat when they are done: wait for it"
                : "the person took the page over; a message comes in this chat when they give it back: wait for it (or ask them in the chat to tap Give back)";
        AgentResult result = AgentResult.failure("person_in_control", detail);
        result.extra.addProperty("handover_id", wait.id);
        result.extra.addProperty("handover_kind", wait.kind);
        deliver(result, command);
        refusedWhilePersonHasPage++;
        if (takenOverSince >= 0) {
            updateBar();
        }
    }

    /** Take over: the running command finishes, later ones are refused until Give back. */
    public boolean takeOver() {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (takenOverSince >= 0 || handOverId != null || browser == null || !barShown) {
                    return false;
                }
                takenOverSince = clock.elapsedMs();
                takeOverId = "takeover-" + UUID.randomUUID().toString().toLowerCase();
                refusedWhilePersonHasPage = 0;
                if (executing) {
                    takenOverDuringRun = true;
                }
                List<AgentCommand> waiting = new ArrayList<AgentCommand>(queue);
                queue.clear();
                for (AgentCommand c : waiting) refuseWhilePersonHasPage(c);
                barMode = "person_has_page";
                updateBar();
                startPersonTimer();
                updateCover();
                if (offscreen && browser.appId() == null) screens.personFocus(browser, true);
                // Keep-awake: the person has the page in front now (iOS: released at once on Take over); the bot's
                // next command after Give back starts a new run.
                awake.end(awakeAccount, "take_over");
                updatePresence();
                return true;
            }
        });
    }

    /** Give back: the next result says how long the person had the page. */
    public boolean giveBackPage() {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (takenOverSince < 0) {
                    return false;
                }
                int seconds = (int) Math.round((clock.elapsedMs() - takenOverSince) / 1000.0);
                endPersonControl("done");
                giveBackNote = "The person took the page for " + seconds + "s and gave it back; the page may have changed.";
                giveBackSeconds = seconds;
                barMode = "driving";
                updateBar();
                updateCover();
                updatePresence();
                runNext();
                return true;
            }
        });
    }

    /** Done on a hand-over: the bot is told (through the plugin) and its next result shows the page as it is now. */
    public boolean finishHandOver() {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (handOverId == null) {
                    return false;
                }
                int seconds = (int) Math.round((clock.elapsedMs() - handOverSince) / 1000.0);
                // Keep-awake: back to WORKING (the gap starts now), before the hand-over's state is cleared.
                awake.handOverDone(awakeAccount);
                endPersonControl("done");
                giveBackNote = "The person had the page for " + seconds + "s and tapped Done; the page may have changed.";
                giveBackSeconds = seconds;
                barMode = "driving";
                updateBar();
                updateCover();
                updatePresence();
                runNext();
                return true;
            }
        });
    }

    /**
     * I can't on the request card or the notification (§5.5, §9): only for a hand-over whose command carried
     * {@code handover_declined}. Ends it {@code declined} (plugin 0.8.2; a 400 falls back to {@code done} once); the
     * next result begins "The person tapped I can't after Ns."; the keep-awake releases.
     */
    public boolean declineHandOver() {
        return onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (handOverId == null || !handOverDeclinable) {
                    return false;
                }
                int seconds = (int) Math.round((clock.elapsedMs() - handOverSince) / 1000.0);
                awake.end(awakeAccount, "declined");
                endPersonControl("declined");
                giveBackNote = "The person tapped I can't after " + seconds + "s; ask them in the chat what went wrong, and do not retry the same thing.";
                giveBackSeconds = seconds;
                barMode = "driving";
                updateBar();
                updateCover();
                updatePresence();
                runNext();
                return true;
            }
        });
    }

    /** Ends the person's time with the page and every hand-over a bot waits on. */
    private void endPersonControl(String state) {
        if (offscreen && browser != null && browser.appId() == null && (handOverId != null || takenOverSince >= 0)) {
            // The person gave the page back (or it ended): the agent page is non-focusable again (§8 rule 4).
            screens.personFocus(browser, false);
        }
        if (handOverId != null && !"done".equals(state)) {
            // stopped, browser_closed, declined, app_lost: the run ends (§6.1).
            awake.end(awakeAccount, "handover_" + state);
        }
        if (requestCard != null) {
            requestCard = null;
            ui.requestCard(browser, null, requestActions);
        }
        handOverId = null;
        handOverBot = null;
        handOverMessage = null;
        handOverDeclinable = false;
        handOverRingTop = null;
        takenOverSince = -1;
        takeOverId = null;
        refusedWhilePersonHasPage = 0;
        if (personTimer != null) {
            personTimer.cancel(false);
            personTimer = null;
        }
        barMode = "driving";
        for (CommandStore.PersonWait wait : store.takePersonWaits()) {
            // declined only where the hand-over command said the plugin knows it; a take-over record is ended done.
            endPersonWait(wait, "declined".equals(state) && !(wait.declinable && "hand_over".equals(wait.kind)) ? "done" : state);
        }
    }

    /**
     * {@code POST /v2/handovers/{id}/end}, again while the network fails (for up to ten minutes). {@code declined} that
     * a plugin before 0.8.2 refuses (400 bad_request) is posted again once as {@code done} (review Important 8: only a
     * 400; a 401, 403 or 404 never becomes done).
     */
    private void endPersonWait(final CommandStore.PersonWait wait, final String state) {
        JsonObject body = new JsonObject();
        body.addProperty("state", state);
        body.addProperty("kind", wait.kind);
        body.addProperty("bot_user_id", wait.bot);
        body.addProperty("channel_id", wait.channel);
        final byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        note("hand-over " + prefix(wait.id, 12) + " → " + state);
        final long started = clock.elapsedMs();
        handoverLane.execute(new Runnable() {
            long delay = timing.handoverFirstDelayMs;

            @Override
            public void run() {
                PluginTransport.Response response = transport.request("POST", "v2/handovers/" + wait.id + "/end", bytes, 20_000);
                if (response != null && response.status == 400 && "declined".equals(state)) {
                    JsonObject o = response.json();
                    String error = o.has("error") && o.get("error").isJsonPrimitive() ? o.get("error").getAsString() : "";
                    if (error.isEmpty() || "bad_request".equals(error)) {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                note("hand-over " + prefix(wait.id, 12) + ": declined refused (400, plugin before 0.8.2): ended done instead");
                                endPersonWait(wait, "done");
                            }
                        });
                        return;
                    }
                }
                if (response != null && response.status < 500) {
                    return;
                }
                if (clock.elapsedMs() - started > timing.handoverEndForMs || stopped) {
                    return;
                }
                long w = delay;
                delay = Math.min(delay * 2, timing.handoverMaxDelayMs);
                handoverLane.schedule(this, w, TimeUnit.MILLISECONDS);
            }
        });
    }

    private void startPersonTimer() {
        if (personTimer != null) {
            return;
        }
        personTimer = handoverLane.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        personHasPage();
                    }
                });
            }
        }, timing.personCheckMs, timing.personCheckMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Stop: the bot loses the browser until the person allows it again, and asks again even if always allowed
     * ({@code forget} also drops that). Waiting commands are answered; a hand-over ends {@code stopped}.
     */
    public void stopAgent(final boolean forget) {
        post(new Runnable() {
            @Override
            public void run() {
                Set<String> bots = new HashSet<String>(allowedBots);
                if (activeBot != null) bots.add(activeBot.botUserId);
                Permissions updated = permissions.copy();
                if (forget) {
                    updated.alwaysAllowed.removeAll(bots);
                    updated.askNextTime.removeAll(bots);
                } else {
                    for (String bot : bots) {
                        if (updated.alwaysAllowed.contains(bot) && !updated.askNextTime.contains(bot)) updated.askNextTime.add(bot);
                    }
                }
                savePermissions(updated);
                allowedBots.clear();
                evalGrants.clearAll();
                codeLine = null;
                if (evalPrompt != null) {
                    evalPrompt.answer(AgentHost.EvalAnswer.DENY);
                }
                List<AgentCommand> waiting = new ArrayList<AgentCommand>(queue);
                queue.clear();
                for (AgentCommand c : waiting) {
                    deliver(AgentResult.failure("stopped", "the person stopped the agent"), c);
                }
                endPersonControl("stopped");
                awake.end(awakeAccount, "stop");
                giveBackNote = null;
                removeBar();
                removeCover();
                if (offscreen && browser != null && browser.appId() == null) {
                    // The session no longer holds its page: staged, it closes; watched, it is the person's now (§3.8).
                    screens.releaseAgentPage(browser);
                    browser = null;
                }
                refreshDriving();
                updatePresence();
                note("stopped by the person" + (forget ? " (forget)" : ""));
            }
        });
    }

    /**
     * Every browser is gone (the activity was destroyed while the process lives, §8.4): the running command fails at
     * its next page call, allowed bots and hand-overs end.
     */
    public void browsersGone(final String why) {
        post(new Runnable() {
            @Override
            public void run() {
                browser = null;
                barShown = false;
                coverUp = false;
                allowedBots.clear();
                evalGrants.clearAll();
                codeLine = null;
                if (evalPrompt != null) {
                    evalPrompt.answer(AgentHost.EvalAnswer.DENY);
                }
                if (running != null) {
                    browserGoneIds.add(running.id);
                }
                if (handOverId != null || takenOverSince >= 0) {
                    endPersonControl("browser_closed");
                }
                if (consentPrompt != null) {
                    consentPrompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                awake.end(awakeAccount, "activity_destroyed");
                requestCard = null;
                refreshDriving();
                updatePresence();
                note("browsers gone: " + why);
            }
        });
    }

    /**
     * Whether a bot's command acts on {@code page} now (iOS {@code isBotDriving}): not during a hand-over or while the
     * person has the page (the trail they browse then is theirs). Any thread.
     */
    public boolean isBotDriving(AgentHost.BrowserPage page) {
        AgentHost.BrowserPage p = drivingPage;
        if (p != null && page != null && p.equals(page)) return true;
        // Offscreen (review B1): the bot owns its agent page between commands too.
        AgentHost.BrowserPage o = ownedPage;
        return o != null && page != null && o.equals(page);
    }

    /** The person has the session's page now (a hand-over or Take over). Any thread. */
    public boolean personHasPageNow() {
        return personControl;
    }

    // MARK: Offscreen (docs/relay/AGENT-OFFSCREEN.md)

    public boolean isOffscreen() {
        return offscreen;
    }

    // MARK: Presence: the pill, the request card (§5, O2)

    /** How long after its last command a run's pill reads idle (D10). */
    static final long PILL_IDLE_MS = 20_000;

    /**
     * Session thread: what the pill shows now, pushed to the host when it changed. A page the session drops shows
     * "✓ <bot> finished" once (the host takes it away after 2.5 s).
     */
    private void updatePresence() {
        AgentHost.Presence next = null;
        if (offscreen && browser != null && browser.appId() == null && activeBot != null) {
            String state;
            if (handOverId != null) state = "attention";
            else if (executing || (lastDriveAt >= 0 && clock.elapsedMs() - lastDriveAt < PILL_IDLE_MS)) state = "working";
            else state = "idle";
            boolean forgettable = permissions != null && permissions.alwaysAllowed.contains(activeBot.botUserId);
            String activity = handOverId != null ? "" : executing ? barActivity : "";
            next = new AgentHost.Presence(state, AgentText.clean(activeBot.botName(), 60), agentHost, activity,
                    handOverId != null ? handOverMessage : null, awake.state(awakeAccount) == KeepAwake.State.WORKING, takenOverSince >= 0, forgettable, browser);
        } else if (presence != null && !"done".equals(presence.state)) {
            next = new AgentHost.Presence("done", presence.botName, presence.host, "", null, false, false, false, presence.page);
        }
        if (next == null ? presence == null : next.equals(presence)) {
            return;
        }
        presence = next;
        ui.presence(next, presenceActions);
        if (next != null && "done".equals(next.state)) {
            // The host shows "finished" for 2.5 s by itself; the session forgets it.
            presence = null;
        }
    }

    private final AgentHost.PresenceActions presenceActions = new AgentHost.PresenceActions() {
        @Override
        public void watch() {
            watchAgentPage();
        }

        @Override
        public void takeOver() {
            // iOS review #8: Take over from the pill watches first (the bar is on the watched page).
            if (watchAgentPage()) AgentSession.this.takeOver();
        }

        @Override
        public void stop(boolean forget) {
            stopAgent(forget);
        }
    };

    private final AgentHost.RequestActions requestActions = new AgentHost.RequestActions() {
        @Override
        public void done() {
            finishHandOver();
        }

        @Override
        public void cantDo() {
            declineHandOver();
        }

        @Override
        public void stop() {
            stopAgent(false);
        }
    };

    /** The pill's tap and the notification's tap: the agent's page is shown (no reload). Not on the main thread. */
    public boolean watchAgentPage() {
        final AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return offscreen && browser != null && browser.appId() == null ? browser : null;
            }
        });
        if (page == null) return false;
        if (!"watched".equals(screens.placement(page))) screens.watch(page);
        boolean watched = "watched".equals(screens.placement(page));
        noteFromOutside(watched ? "offscreen: watched" : "offscreen: watch failed (" + screens.placement(page) + ")");
        return watched;
    }

    /** The request card's (or the notification's) Done, I can't, Stop; the bar's ⌄ is the host's. Not on the main thread. */
    public AgentHost.RequestActions requestActions() {
        return requestActions;
    }

    public AgentHost.PresenceActions presenceActions() {
        return presenceActions;
    }

    /** The pill as last pushed (debug state). */
    public AgentHost.Presence presenceNow() {
        return onSession(new Callable<AgentHost.Presence>() {
            @Override
            public AgentHost.Presence call() {
                return presence;
            }
        });
    }

    /** Relay came to the front or left it (keep-awake's paused notice, §6.2). Any thread. */
    public void appForeground(boolean front) {
        awake.setForeground(front);
    }

    /** The debug remote's {@code features add=|remove=}: what every command event carries on top (O2 tests). */
    public JsonArray debugFeatures(String add, String remove) {
        if (add != null && !add.isEmpty()) debugFeatures.add(add);
        if (remove != null && !remove.isEmpty()) debugFeatures.remove(remove);
        return array(debugFeaturesCopy());
    }

    /**
     * The debug remote's {@code sim}: drives the presence and the keep-awake without a bot (no plugin request is made):
     * {@code run} (the agent page at {@code url} becomes a bot's run, a command starts), {@code command} (another
     * command starts), {@code result} (the command's result), {@code hand-over} ({@code message}, {@code declinable},
     * {@code ringTop}), {@code consent-card} and {@code eval-card} (the cards, answered by the person's taps; the
     * answer is in the events). Done / I can't / Stop go through the normal paths. Not on the main thread.
     */
    public String debugSimulate(final String what, final String botName, final String url, final String message, final boolean declinable, final Boolean ringTop) {
        if ("consent-card".equals(what) || "eval-card".equals(what)) {
            final String bot = botName != null ? botName : "Gepetto";
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    final CountDownLatch latch = new CountDownLatch(1);
                    final String[] answer = {"none"};
                    if ("consent-card".equals(what)) {
                        AgentHost.ConsentPrompt p = ui.askConsentCard(bot, url != null ? Executor.uriHost(url) : "shop.example", CONSENT_DETAIL, new AgentHost.ConsentListener() {
                            @Override
                            public void onAnswer(AgentHost.ConsentAnswer a) {
                                answer[0] = a.name().toLowerCase();
                                latch.countDown();
                            }
                        });
                        if (p == null) answer[0] = "not shown";
                        else consentPromptSim(p, latch);
                    } else {
                        AgentHost.EvalPrompt p = ui.askEvalCard(bot, url != null ? url : "https://shop.example", message != null ? message : "Read the cart total",
                                "const total = document.querySelector('#total');\nreturn total ? total.textContent : null;\n// line 3\n// line 4", "page",
                                new AgentHost.EvalListener() {
                                    @Override
                                    public void onAnswer(AgentHost.EvalAnswer a) {
                                        answer[0] = a.name().toLowerCase();
                                        latch.countDown();
                                    }
                                });
                        if (p == null) answer[0] = "not shown";
                        else evalPromptSim(p, latch);
                    }
                    noteFromOutside("sim " + what + " answered: " + answer[0]);
                }
            }, "agent-sim-card");
            t.setDaemon(true);
            t.start();
            return "asked";
        }
        if ("run".equals(what)) {
            AgentHost.BrowserPage page = screens.agentPage();
            if (page == null) page = screens.openAgentPage(url != null ? url : "https://duckduckgo.com/");
            if (page == null) return "no agent page";
            final AgentHost.BrowserPage p = page;
            final String h = url != null ? Executor.uriHost(url) : null;
            return onSession(new Callable<String>() {
                @Override
                public String call() {
                    AgentCommand sim = new AgentCommand("sim-" + UUID.randomUUID(), "open", new JsonObject(), "sim-bot", "sim-bot",
                            botName != null ? botName : "Gepetto", "sim-channel", clock.elapsedMs() + 120_000, 2, null);
                    if (browser != null && !p.equals(browser)) removeBar();
                    browser = p;
                    activeBot = sim;
                    allowedBots.add(sim.botUserId);
                    if (h != null) agentHost = h;
                    lastDriveAt = clock.elapsedMs();
                    awake.commandStarted(awakeAccount, sim.botUserId, sim.botName(), agentHost, sim.deadlineMs());
                    executing = true;
                    barActivity = "Simulated command";
                    showBar();
                    refreshDriving();
                    updatePresence();
                    note("sim run: " + sim.botName() + " on " + agentHost);
                    return "working";
                }
            });
        }
        String r = onSession(new Callable<String>() {
            @Override
            public String call() {
                if (activeBot == null || browser == null) return "no run (sim run first)";
                switch (what) {
                    case "command":
                        lastDriveAt = clock.elapsedMs();
                        executing = true;
                        barActivity = "Simulated command";
                        awake.commandStarted(awakeAccount, activeBot.botUserId, activeBot.botName(), agentHost, clock.elapsedMs() + 120_000);
                        break;
                    case "result":
                        executing = false;
                        barActivity = "";
                        lastCommandEndAt = clock.elapsedMs();
                        awake.commandEnded(awakeAccount, agentHost);
                        break;
                    case "close":
                        // As the bot's close.
                        executing = false;
                        break;
                    case "error":
                        // As a run ending on an error (page_crashed): released, the page closes without a terminate.
                        executing = false;
                        awake.end(awakeAccount, "error");
                        break;
                    case "hand-over":
                        executing = false;
                        awake.commandEnded(awakeAccount, agentHost);
                        // No person wait is stored: nothing is posted to the plugin for a simulated hand-over.
                        startHandOver("sim-" + UUID.randomUUID(), activeBot.botUserId, activeBot.botName(), "Simulated hand-over", null, message, declinable, ringTop);
                        break;
                    default:
                        return "unknown sim " + what;
                }
                updateBar();
                updatePresence();
                note("sim " + what);
                return awake.state(awakeAccount).name();
            }
        });
        if ("close".equals(what) || "error".equals(what)) {
            closeBrowser(false);
            return awake.state(awakeAccount).name();
        }
        return r;
    }

    private void consentPromptSim(final AgentHost.ConsentPrompt p, CountDownLatch latch) {
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                consentPrompt = p;
            }
        });
        try {
            if (!latch.await(120, TimeUnit.SECONDS)) {
                p.answer(AgentHost.ConsentAnswer.DENY);
            }
        } catch (InterruptedException ignore) {
            p.answer(AgentHost.ConsentAnswer.DENY);
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (consentPrompt == p) consentPrompt = null;
            }
        });
    }

    private void evalPromptSim(final AgentHost.EvalPrompt p, CountDownLatch latch) {
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                evalPrompt = p;
            }
        });
        try {
            if (!latch.await(120, TimeUnit.SECONDS)) {
                p.answer(AgentHost.EvalAnswer.DENY);
            }
        } catch (InterruptedException ignore) {
            p.answer(AgentHost.EvalAnswer.DENY);
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (evalPrompt == p) evalPrompt = null;
            }
        });
    }

    /** Turns offscreen on or off (the debug switch; on by default since O4). Off releases the agent page the session holds. */
    public void setOffscreen(final boolean on) {
        offscreen = on;
        appStore.put("agent_offscreen", on ? "1" : "0");
        post(new Runnable() {
            @Override
            public void run() {
                note("offscreen " + (on ? "on" : "off"));
                if (!on) awake.end(awakeAccount, "offscreen_off");
                AgentHost.BrowserPage p = browser;
                if (!on && p != null && p.appId() == null && screens.placement(p) != null) {
                    removeBar();
                    removeCover();
                    browser = null;
                    screens.releaseAgentPage(p);
                }
                refreshDriving();
                updatePresence();
            }
        });
    }

    /** The debug remote: a shorter idle close of a staged agent page (tests; §3.5's 300 s by default). Any thread. */
    public void debugIdleCloseMs(final long ms) {
        post(new Runnable() {
            @Override
            public void run() {
                timing.agentIdleCloseMs = ms;
                note("debug: idle close after " + ms + " ms");
            }
        });
    }

    /** The host answered something a staged page tried to present (§3.6): told once in the next result. Any thread. */
    public void pageDialog(final String text) {
        post(new Runnable() {
            @Override
            public void run() {
                pageDialogs.add(text);
                while (pageDialogs.size() > 20) pageDialogs.remove(0);
                note("page dialog: " + text);
            }
        });
    }

    /** The session's page, for the host (debug state). Any thread but the session's own. */
    public AgentHost.BrowserPage currentPage() {
        return onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
    }

    /** The name of the bot driving now (with {@link #isBotDriving}), else "Agent". Any thread. */
    public String drivingBotName() {
        String b = drivingBot;
        return b != null ? b : "Agent";
    }

    // MARK: Sign-in popups (docs/relay/AGENT-BROWSER.md §4.9, §15)

    /**
     * Session thread: the session's browser, or, when it was a popup that closed, the opener it came from (the
     * person allowed that browser; the popup was part of it). Null when no browser is left. The bar goes along.
     */
    private AgentHost.BrowserPage liveBrowser() {
        if (browser == null || browser.isAlive()) {
            return browser;
        }
        AgentHost.BrowserPage opener = screens.openerOf(browser);
        if (opener == null) {
            browser = null;
            return null;
        }
        moveTo(opener, "popup: closed; back on its opener");
        return browser;
    }

    /** Session thread: the session acts on {@code page} now; the bar (and a cover that is up) follow it. */
    private void moveTo(AgentHost.BrowserPage page, String why) {
        boolean bar = barShown;
        boolean cover = coverUp;
        removeBar();
        if (cover) {
            coverUp = false;
            ui.setCover(browser, false, "");
        }
        AgentHost.BrowserPage from = browser;
        browser = page;
        if (bar) {
            showBar();
        }
        if (requestCard != null) {
            // A hand-over goes on across a popup opening or closing: the request card (with its Done) follows the
            // page the person now has. Measured on the device: after the handed-over popup closed, the opener was
            // watched with no card and no Done anywhere (O2's bar has none during a hand-over). The ring was the
            // other page's: no ring placement on the new one.
            ui.requestCard(from, null, requestActions);
            requestCard = new AgentHost.RequestCard(requestCard.botName, requestCard.host, requestCard.message, requestCard.declinable, null);
            ui.requestCard(browser, requestCard, requestActions);
        }
        updateCover();
        note(why);
    }

    /**
     * A page opened a window over {@code opener} (a sign-in popup: Telegram's second browser over it, the opener
     * attached and running underneath, not minimized). When the session acts on the opener, the popup is its page now:
     * the bar goes to it (an agent's {@code click} on "Continue with Google" lands here before its result). Any thread.
     */
    public void popupOpened(final AgentHost.BrowserPage popup, final AgentHost.BrowserPage opener) {
        post(new Runnable() {
            @Override
            public void run() {
                if (opener.equals(browser)) {
                    moveTo(popup, "popup: a window opened over the bot's browser; it is the top page");
                } else {
                    note("popup: a window opened over a browser the session does not drive");
                }
            }
        });
    }

    /**
     * A popup closed ({@code window.close()}, the person's close or Back, the bot's {@code close}). When the session
     * acted on it, the opener is its page again, with the bar. Any thread.
     */
    public void popupClosed(final AgentHost.BrowserPage popup) {
        post(new Runnable() {
            @Override
            public void run() {
                if (popup.equals(browser)) {
                    liveBrowser();
                }
            }
        });
    }

    /** The person minimized the browser while a bot drove it: its next commands leave it minimized. */
    public void personMinimized(final AgentHost.BrowserPage page) {
        post(new Runnable() {
            @Override
            public void run() {
                if (page.equals(browser) && lastDriveAt >= 0 && clock.elapsedMs() - lastDriveAt < timing.personMinimizedGapMs) {
                    personMinimized = page;
                    note("browser: the person minimized it while the bot drove; kept minimized");
                }
            }
        });
    }

    /** The person brought {@code page} back on top: a later minimize starts over. */
    public void personMaximized(final AgentHost.BrowserPage page) {
        post(new Runnable() {
            @Override
            public void run() {
                if (page.equals(personMinimized)) {
                    personMinimized = null;
                    note("browser: the person brought it back");
                }
            }
        });
    }

    /**
     * The person wrote to a bot in its DM: a new request. A page they put away during the last task comes back on top
     * for the next one.
     */
    public void personSentRequest() {
        post(new Runnable() {
            @Override
            public void run() {
                if (personMinimized != null) {
                    personMinimized = null;
                    note("browser: a new request from the person; a minimized browser comes back for it");
                }
            }
        });
    }

    // MARK: Relaunch, permissions

    private void reportWhatTheLastLaunchLeft() {
        long now = clock.wallMs();
        for (CommandStore.Pending entry : store.takePending()) {
            if (entry.deadlineWallMs <= now) {
                continue;
            }
            AgentCommand command = entry.command(clock);
            AgentResult result = AgentResult.failure("app_restarted", "the Relay app restarted while this command was " + entry.phase.description
                    + "; it did not finish. Read the page again (client_browser_snapshot) before going on.");
            result.extra.addProperty("phase", entry.phase.wire);
            note("relaunch: " + shortId(entry.id) + " app_restarted (" + entry.phase.wire + ")");
            deliver(result, command);
        }
        for (CommandStore.PersonWait wait : store.takePersonWaits()) {
            note("relaunch: hand-over " + shortId(wait.id) + " app_lost");
            endPersonWait(wait, "app_lost");
        }
    }

    private void savePermissions(Permissions value) {
        if (value.equals(permissions)) {
            return;
        }
        permissions = value;
        value.save(accountStore);
        updateBar();
    }

    // MARK: Answers from outside the sheets (debug remote)

    /** Answers the permission prompt as its buttons do; false when none is up. Any thread except the session's own wait. */
    public boolean answerConsent(final AgentHost.ConsentAnswer answer) {
        AgentHost.ConsentPrompt prompt = onSession(new Callable<AgentHost.ConsentPrompt>() {
            @Override
            public AgentHost.ConsentPrompt call() {
                return consentPrompt;
            }
        });
        if (prompt == null) {
            return false;
        }
        prompt.answer(answer);
        return true;
    }

    /** Answers the code sheet as its buttons do; false when none is up. */
    public boolean answerEval(final AgentHost.EvalAnswer answer) {
        AgentHost.EvalPrompt prompt = onSession(new Callable<AgentHost.EvalPrompt>() {
            @Override
            public AgentHost.EvalPrompt call() {
                return evalPrompt;
            }
        });
        if (prompt == null) {
            return false;
        }
        prompt.answer(answer);
        return true;
    }

    /** The session's state (the debug remote's {@code state}). Any thread but the main thread. */
    public JsonObject debugState() {
        final AgentHost.BrowserPage page = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return browser;
            }
        });
        final String hosting = screens.hosting(page != null ? page : screens.topPage());
        final boolean onPopup = page != null && screens.openerOf(page) != null;
        final String placement = page != null ? screens.placement(page) : null;
        return onSession(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject s = new JsonObject();
                s.add("allowedBots", array(allowedBots));
                s.add("alwaysAllowedBots", array(permissions != null ? permissions.alwaysAllowed : new ArrayList<String>()));
                s.add("askNextTime", array(permissions != null ? permissions.askNextTime : new ArrayList<String>()));
                s.addProperty("running", running != null);
                s.addProperty("runningAction", running != null ? running.action : "");
                s.addProperty("queued", queue.size());
                s.addProperty("consentVisible", consentPrompt != null);
                if (consentPrompt != null) s.addProperty("consentPrompt", consentPrompt.debugText());
                s.addProperty("evalPromptVisible", evalPrompt != null);
                if (evalPrompt != null) s.addProperty("evalPrompt", evalPrompt.debugText());
                JsonObject eval = evalGrants.debugState(allowedBots, permissions != null ? permissions : Permissions.empty());
                for (Map.Entry<String, com.google.gson.JsonElement> e : eval.entrySet()) s.add(e.getKey(), e.getValue());
                s.add("evalLog", evalLog.deepCopy());
                s.addProperty("coverVisible", coverUp);
                s.addProperty("codeLine", codeLine != null ? codeLine : "");
                s.addProperty("personMinimized", personMinimized != null);
                s.addProperty("handedOver", handOverId != null);
                s.addProperty("handOverId", handOverId != null ? handOverId : "");
                s.addProperty("takenOver", takenOverSince >= 0);
                s.addProperty("browserOpen", browser != null);
                s.addProperty("browserApp", browser != null && browser.appId() != null ? browser.appId() : "");
                s.addProperty("runningOnOwnApp", runningOnOwnApp);
                s.addProperty("hosting", hosting);
                s.addProperty("browserIsPopup", onPopup);
                s.addProperty("offscreen", offscreen);
                s.add("keepAwake", awake.debugState(awakeAccount));
                s.addProperty("presence", presence != null ? presence.text() : "");
                s.addProperty("presenceState", presence != null ? presence.state : "");
                s.addProperty("requestCard", requestCard != null ? requestCard.text() : "");
                s.addProperty("handOverMessage", handOverMessage != null ? handOverMessage : "");
                s.addProperty("handOverDeclinable", handOverDeclinable);
                s.addProperty("claimsInFlight", claimsInFlight);
                s.add("debugFeatures", array(debugFeaturesCopy()));
                s.addProperty("placement", placement != null ? placement : "");
                s.addProperty("ownedByBot", ownedPage != null);
                s.add("pendingDialogs", array(pageDialogs));
                s.addProperty("deviceId", store.deviceId);
                JsonObject pending = new JsonObject();
                for (Map.Entry<String, String> e : store.phases().entrySet()) pending.addProperty(e.getKey(), e.getValue());
                s.add("pending", pending);
                JsonObject waits = new JsonObject();
                for (Map.Entry<String, String> e : store.personWaits().entrySet()) waits.addProperty(e.getKey(), e.getValue());
                s.add("personWaits", waits);
                s.add("cancelled", array(cancelledIds));
                s.add("events", array(events));
                s.addProperty("appActive", app.isForeground());
                s.addProperty("selectedAccount", app.isSelectedAccount());
                s.addProperty("bar", barShown ? barState().text() : "");
                s.addProperty("inputMode", executor.inputMode.name().toLowerCase());
                s.addProperty("lastInput", executor.lastInput);
                s.addProperty("seenIds", store.seenCount());
                return s;
            }
        });
    }

    public void setInputMode(Executor.InputMode mode) {
        executor.inputMode = mode;
    }

    /** Test hook: how many ack requests were sent. */
    public synchronized int claimsSent() {
        return claims;
    }

    // MARK: Helpers

    private void noteOnSession(final String event) {
        post(new Runnable() {
            @Override
            public void run() {
                note(event);
            }
        });
    }

    private void sleep(long ms) {
        try {
            clock.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String shortId(String id) {
        return prefix(id, 8);
    }

    static String prefix(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }

    static JsonArray array(Iterable<String> values) {
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        return a;
    }

    static Map<String, String> map() {
        return new HashMap<String, String>();
    }
}
