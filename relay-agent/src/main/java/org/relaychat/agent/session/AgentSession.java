package org.relaychat.agent.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStepPhrase;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.browserkit.StartPageModel;
import org.relaychat.agent.page.AgentPage;
import org.relaychat.agent.phone.PhoneDevice;
import org.relaychat.agent.phone.PhoneExecutor;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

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
 *
 * <p>Parallel tasks (docs relay-agent-tasks.md in the iOS repo; docs/relay/AGENT-TASKS.md): every command belongs to a
 * task, keyed {@code <bot user id>/<task id>} (no {@code task}: the bot's default task). Each {@link Task} has its own
 * queue, runner thread, executor (it is the executor's host), page, bar, cover, hand-over and keep-awake run; tasks run
 * concurrently. The account keeps the plugin events, claims, deliveries, permissions per bot, the prompts (consent per
 * bot with waiters, one code card at a time), the pill, the cap of live pages ({@link #MAX_LIVE_PAGES}) and eviction.
 */
public final class AgentSession implements PluginEvents.Listener {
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
        /** rc-3 BROW-073: the longest a page-moving command waits for the person's gesture on its page. */
        public long personGestureMaxWaitMs = PersonGestureWait.MAX_WAIT_MS;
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
        /** Parallel tasks: a live task page with no command for this long is evictable (and throttled while staged). */
        public long evictableAfterMs = 90_000;
        /** A task page the person holds (hand-over, Take over) that nobody watched for this long ends {@code browser_closed}. */
        public long personHeldUnwatchedMs = 30 * 60_000L;
        /** An evicted task is remembered this long ({@code task_closed: evicted}, {@code last_url}). */
        public long evictedMemoryMs = 10 * 60_000L;
        /** After an eviction the bot keeps its permission this long (the idle close window), so a reopen does not ask. */
        public long evictionGraceMs = 5 * 60_000L;
        /** After a memory warning the cap is one lower for this long. */
        public long memoryLowMs = 10 * 60_000L;
        /** {@code busy}'s {@code retry_after_s}. */
        public int busyRetryAfterS = 30;
        /** How long the pill shows "Closed … to make room". */
        public long evictionNoticeMs = 4_000;
    }

    /**
     * The cap of live task pages per account (docs relay-agent-tasks.md "The cap and eviction"), measured on the
     * emulator (docs/relay/AGENT-TASKS.md "Measurements": 3 pages add ~225 MB, one renderer serves them all). A bot has
     * at most N − 1. The debug remote's {@code max-pages} overrides it.
     */
    public static final int MAX_LIVE_PAGES = 3;
    /** The lock of the one shared page surface (a bot's app; the visible browser with offscreen off). */
    static final String SHARED_LOCK = "shared";

    /** Commands that only read the page: a minimized browser stays minimized for them. */
    static final Set<String> READ_ONLY = new HashSet<String>(Arrays.asList("snapshot", "status", "extract", "screenshot", "console", "page_text", "close"));
    /** What a device in the background (or not showing this account) still claims (§8.9). */
    // take_back (cloud-first): the agent returns a hand-over's page to the cloud whatever Relay's state (Android restores
    // a give-back in the background; the page goes back from there too).
    static final Set<String> BACKGROUND = new HashSet<String>(Arrays.asList("page_text", "app_report", "take_back"));
    /**
     * Agent control (docs/relay-agent-control.md): the app's settings, screen and navigation. Claimed only while Relay is
     * in front for this account (never in the background, whatever runs there); no consent, no task page, no queue.
     */
    public static final Set<String> CONTROL = new HashSet<String>(Arrays.asList("ui_settings_list", "ui_settings_get",
            "ui_settings_set", "ui_navigate", "ui_screen"));
    /**
     * Phone control (docs/relay/AGENT-PHONE.md): the other apps on the person's phone, through the accessibility
     * service. Claimed in the background while the bot's keep-awake run is up (the app the bot works in is in front,
     * never Relay); no task page; the phone lane runs them one at a time, after the person's yes for that bot.
     */
    public static final Set<String> PHONE = new HashSet<String>(Arrays.asList("phone_apps", "phone_open", "phone_snapshot",
            "phone_click", "phone_hold", "phone_tap_at", "phone_type", "phone_scroll", "phone_back", "phone_home",
            "phone_recents", "phone_wait", "phone_screenshot", "phone_hand_over", "phone_status", "phone_close",
            "phone_do"));
    /** The device feature in the ack (the plugin refuses phone_* to a device that does not list it). */
    public static final String FEATURE_PHONE = "phone";
    /** Offscreen snapshots (docs/relay-widget-snapshot.md): claimed at once, no task page, no queue, nothing shown. */
    static final Set<String> SNAPSHOTS = new HashSet<String>(Arrays.asList("widget_snapshot", "app_snapshot", "chat_widget_snapshot", "widget_report",
            "relevance_explain", "relevance_snapshot", "app_log", "app_browse_debug"));


    private final PluginTransport transport;
    private final AgentHost.Screens screens;
    private final AgentHost.Ui ui;
    private final AgentHost.AppState app;
    private final KeyValueStore accountStore;
    private final Clock clock;
    private final Timing timing;
    private final Log log;
    public final CommandStore store;
    private final String name;

    private final ExecutorService session;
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
    private volatile boolean stopped;
    /** The account's bot apps (B4); null until the host sets them (app verbs then answer not_supported). */
    private volatile AgentHost.Apps apps;
    /** Agent control (docs/relay-agent-control.md); null: ui_* are never claimed and the ack has no app_control. */
    private volatile AgentHost.Control control;
    /** Agent control's commands, one at a time (one toast per turn, in order), beside the queue. */
    private final ExecutorService controlLane;
    /** Phone control (docs/relay/AGENT-PHONE.md); null: phone_* are never claimed and the ack has no phone feature. */
    private volatile AgentHost.Phone phone;
    /** The phone's commands: one at a time on the one phone, beside the queue. */
    private final ExecutorService phoneLane;
    /** Bots the person allowed to act on the phone's other apps this session (Allow, or Always Allow). */
    private final Set<String> phoneAllowedBots = new HashSet<String>();
    /** The phone's live state per task key: its executor (the last observation's elements) and an active hand-over. */
    private final Map<String, PhoneRun> phoneRuns = new HashMap<String, PhoneRun>();
    /** The phone's permission question per bot: the commands waiting on it share one alert (like {@link #consents}). */
    private final Map<String, PhoneConsent> phoneConsents = new HashMap<String, PhoneConsent>();
    /**
     * Offscreen (docs/relay/AGENT-OFFSCREEN.md §3.9, §4): a bot's commands go to its task's own agent page on the stage,
     * never to the person's browser. The app store's {@code agent_offscreen}: on by default since O4; "0" (the debug
     * switch) turns it off, back to the phases 1–8 behaviour (every task then takes turns on the visible browser).
     */
    private volatile boolean offscreen;
    private final KeyValueStore appStore;
    /** Offscreen O3: the process's keep-awake (docs/relay/AGENT-OFFSCREEN.md §6) and this session's account in it. */
    private volatile KeepAwake awake = KeepAwake.none();
    private volatile int awakeAccount;
    /** The debug remote's {@code features add=}: added to every command event (O2's I can't against plugin 0.8.1). */
    private final Set<String> debugFeatures = java.util.Collections.synchronizedSet(new HashSet<String>());
    /** The input strategy new executors start with (the debug remote's {@code input}). */
    private volatile Executor.InputMode inputMode = Executor.InputMode.AUTO;

    // Session-thread state (the account).
    /** The tasks by key, oldest first. A record lives while it has a live page, a queued or running command, or the person has its page. */
    private final java.util.LinkedHashMap<String, Task> tasks = new java.util.LinkedHashMap<String, Task>();
    /** The tasks for other threads (isBotDriving, the host's checks); replaced on the session thread when {@link #tasks} changes. */
    private volatile List<Task> taskSnapshot = new ArrayList<Task>();
    private final Set<String> resolvedIds = new HashSet<String>();
    private final Set<String> cancelledIds = new HashSet<String>();
    /** Commands whose browser went away while they ran (the activity was destroyed, §8.4). */
    private final Set<String> browserGoneIds = new HashSet<String>();
    /** Bots the person allowed: while any page of the bot lives, or a command is between its Allow and its page. */
    private final Set<String> allowedBots = new HashSet<String>();
    /** Bots stopped on one of their tasks: any new page asks again (and eval asks again) until the person's Allow. */
    private final Set<String> askAgain = new HashSet<String>();
    /** An eviction keeps the bot's permission until then (the idle close window). */
    private final Map<String, Long> evictionGrace = new HashMap<String, Long>();
    private Permissions permissions;
    /** Site grants and the server's eval list (eval steps 2-5; in memory only, as on iOS). */
    private final EvalGrants evalGrants = new EvalGrants();
    /** The code card or sheet up now (one at a time) and its task; the others wait for {@link #evalTurns}. */
    private AgentHost.EvalPrompt evalPrompt;
    private Task evalTask;
    private final Semaphore evalTurns = new Semaphore(1, true);
    /** This session's evals, newest last (debug state; at most 200). */
    private final JsonArray evalLog = new JsonArray();
    /** Consent cards per bot, each with its waiters (commands of any of the bot's tasks). */
    private final Map<String, ConsentGroup> consents = new java.util.LinkedHashMap<String, ConsentGroup>();
    /** Background claims in flight on the ack lane (the gap holds while one is, review Important 5). */
    private int claimsInFlight;
    /** The pill as last shown (null: none). */
    private AgentHost.Presence presence;

    // MARK: Language (docs/relay-browser-v2.md, D1 and review 9)

    /** Pins every agent string (the debug remote, tests), whatever the conversation's language; null: none. */
    public volatile AgentLanguage languageOverride;
    /** The person's last conversation language with a bot (chrome without a conversation); the host restores it. */
    private volatile AgentLanguage rememberedLanguage;
    /** The device's preferred languages, first first (the host sets the system's; never the app's forced English). */
    public volatile List<String> preferredLanguages = java.util.Collections.singletonList("en");

    /** The app's interface language (Telegram's, Settings › Language), read when a word is made. */
    public interface LanguageSource {
        AgentLanguage get();
    }

    /**
     * Telegram's language, set by the app (null: none, as in tests): when set, the agent's words follow it, as Relay's
     * other words and Telegram's own do, so a screen never mixes languages (the iOS rule since rc-1, pipeline CHAT-001:
     * AgentBrowserSession.telegramLanguage). The conversation's language decides only without it.
     */
    public volatile LanguageSource appLanguage;

    private AgentLanguage appLanguageNow() {
        LanguageSource source = appLanguage;
        return source != null ? source.get() : null;
    }

    /** Where the remembered language is kept (Android: SharedPreferences). */
    public interface LanguageMemory {
        void remember(AgentLanguage language);
    }

    public volatile LanguageMemory languageMemory;

    /** The remembered conversation language, as the host stored it (at start), or null. */
    public void restoreLanguage(AgentLanguage language) {
        rememberedLanguage = language;
    }

    public AgentLanguage rememberedLanguage() {
        return rememberedLanguage;
    }

    /** The chrome's language when no conversation says it (the start page, the close question of an unknown page). */
    public AgentLanguage chromeLanguage() {
        AgentLanguage o = languageOverride;
        if (o != null) return o;
        AgentLanguage app = appLanguageNow();
        if (app != null) return app;
        return AgentLanguage.resolve(null, null, rememberedLanguage, preferredLanguages);
    }

    /**
     * The dock's code permission line (EvalGrants.barLine, English) in the task's language: «</> Может выполнять свой
     * код на … без вопросов».
     */
    static String codeGrantLine(String line, AgentStrings strings) {
        if (line == null || strings.language == AgentLanguage.EN) return line;
        String always = "</> Always allowed to run code on ";
        String own = "</> Can run its own code on ";
        String site = null;
        if (line.startsWith(always)) {
            site = line.substring(always.length());
        } else if (line.startsWith(own) && line.endsWith(" without asking")) {
            site = line.substring(own.length(), line.length() - " without asking".length());
        }
        if (site == null) return line;
        return "</> " + strings.codeGrant("allowed sites".equals(site) ? "разрешённых сайтах" : site);
    }

    /** Touch pause (docs/relay-browser-v2.md, review 6): a command that arrives while a touch paused the agent waits this long. */
    public volatile long pauseHoldMs = 15_000;
    private final List<String> events = new ArrayList<String>();
    /** Claims sent and their outcome (debug state, tests). */
    private int claims;
    /** One session-wide counter; each run records the value it runs under. */
    private long epochCounter;
    /** Evicted tasks, remembered for {@code task_closed: evicted} with {@code last_url}. */
    private final Map<String, Evicted> evicted = new java.util.LinkedHashMap<String, Evicted>();
    /** The debug remote's {@code max-pages} (0: {@link #MAX_LIVE_PAGES}). */
    private volatile int maxPagesOverride;
    /** A memory warning lowers the cap by one until then. */
    private long memoryLowUntil = -1;
    private int evictions;
    private String noticeText;
    private long noticeUntil = -1;
    /** The page locks (one command per page): only the shared surface needs one; a task's own page is its own runner's. */
    private final Map<String, ReentrantLock> pageLocks = new HashMap<String, ReentrantLock>();

    static final class Evicted {
        final String url;
        final String bot;
        final long at;
        /** evicted (closed to make room), or crashed (the shared renderer died under it). */
        final String reason;
        /** A crashed page's page_crashed was told (its next commands answer no_browser with task_closed). */
        boolean told;

        Evicted(String url, String bot, long at) {
            this(url, bot, at, "evicted");
        }

        Evicted(String url, String bot, long at, String reason) {
            this.url = url != null ? url : "";
            this.bot = bot;
            this.at = at;
            this.reason = reason;
        }
    }

    /**
     * When the shared renderer last died ({@link #rendererGone}): a task page that closes by itself within
     * {@link #RENDERER_GONE_WINDOW_MS} died with it (Android: every WebView shares one renderer process).
     */
    private long rendererGoneAt = -1;
    static final long RENDERER_GONE_WINDOW_MS = 15_000;
    /** Review p9: how long a page that needs an over-cap page waits for that page's running command. */
    static final long OVER_CAP_WAIT_MS = 5_000;

    /**
     * The shared web renderer died or is being terminated (a frozen page's recovery, a crash, a kill): every task page
     * that closes by itself now is remembered as crashed: its next command answers {@code page_crashed}, then
     * {@code no_browser} with {@code task_closed: crashed} and {@code last_url} (AGENT-TASKS.md, independent review 4).
     * Any thread.
     */
    public void rendererGone(final String why) {
        post(new Runnable() {
            @Override
            public void run() {
                rendererGoneAt = clock.elapsedMs();
                note("renderer gone: " + why);
            }
        });
    }

    /** Session thread: {@code t}'s page closed by itself; with the renderer's death, it is remembered as crashed. */
    private void pageLostByItself(Task t) {
        if (rendererGoneAt < 0 || clock.elapsedMs() - rendererGoneAt > RENDERER_GONE_WINDOW_MS) return;
        // Only a page that was there when the renderer died (one made after it closed for another reason).
        if (t.createdAt < 0 || t.createdAt > rendererGoneAt) return;
        Evicted known = evicted.get(t.key);
        if (known != null && "crashed".equals(known.reason) && known.at >= rendererGoneAt) return;
        String url = t.pageUrlCached;
        if (url.isEmpty()) url = t.pageUrl();
        evicted.put(t.key, new Evicted(url, t.botKey, clock.elapsedMs(), "crashed"));
        // As after an eviction, the bot reopens without a new card for a while.
        evictionGrace.put(t.botKey, clock.elapsedMs() + timing.evictionGraceMs);
        note("crashed: " + t.key + " (" + url + ")");
    }

    /** One consent card of a bot and the commands waiting on it (docs relay-agent-tasks.md "Prompts"). */
    final class ConsentGroup {
        final String bot;
        AgentHost.ConsentPrompt prompt;
        int waiters;
        final CountDownLatch answered = new CountDownLatch(1);
        AgentHost.ConsentAnswer answer;
        final Set<Task> tasksWaiting = new HashSet<Task>();
        final Set<String> hosts = new java.util.LinkedHashSet<String>();

        ConsentGroup(String bot) {
            this.bot = bot;
        }
    }

    /** One task's phone control: the executor (its observation's elements) and the hand-over the person has now. */
    static final class PhoneRun {
        final PhoneExecutor executor;
        String handoverId;
        String handoverBot;
        String handoverMessage;
        boolean handoverDeclinable;
        long handoverSince;

        PhoneRun(PhoneExecutor executor) {
            this.executor = executor;
        }
    }

    /** The phone's permission question of one bot and the commands waiting on it. */
    final class PhoneConsent {
        final String bot;
        AgentHost.ConsentPrompt prompt;
        int waiters;
        final CountDownLatch answered = new CountDownLatch(1);
        AgentHost.ConsentAnswer answer;

        PhoneConsent(String bot) {
            this.bot = bot;
        }
    }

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
        this.name = name;
        this.store = new CommandStore(accountStore, appStore, clock);
        this.appStore = appStore;
        this.offscreen = !"0".equals(appStore.get("agent_offscreen"));
        this.session = Executors.newSingleThreadExecutor(factory("agent-session-" + name, true));
        this.ackLane = Executors.newScheduledThreadPool(3, factory("agent-ack-" + name, false));
        this.resultLane = Executors.newScheduledThreadPool(2, factory("agent-result-" + name, false));
        this.handoverLane = Executors.newScheduledThreadPool(1, factory("agent-handover-" + name, false));
        this.awakeTimer = Executors.newSingleThreadScheduledExecutor(factory("agent-awake-" + name, false));
        this.textLane = Executors.newCachedThreadPool(factory("agent-text-" + name, false));
        this.controlLane = Executors.newSingleThreadExecutor(factory("agent-control-" + name, false));
        this.phoneLane = Executors.newSingleThreadExecutor(factory("agent-phone-" + name, false));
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

    /** Session thread, periodically: every task's keep-awake gap, idle close, throttle and person-held end; the pill. */
    private void idleCheck() {
        for (Task t : new ArrayList<Task>(tasks.values())) {
            t.awakeTick();
            t.idleTick();
        }
        long now = clock.elapsedMs();
        for (Iterator<Map.Entry<String, Evicted>> it = evicted.entrySet().iterator(); it.hasNext(); ) {
            if (now - it.next().getValue().at > timing.evictedMemoryMs) it.remove();
        }
        updatePresence();
        checkAllowedBots();
    }

    /** Logged out or the account's live path stopped: nothing more is claimed or posted. */
    public void stop() {
        stopped = true;
        awake.end(awakeAccount, "session_stopped");
        session.shutdownNow();
        for (Task t : taskSnapshot) t.shutdown();
        ackLane.shutdownNow();
        resultLane.shutdownNow();
        handoverLane.shutdownNow();
        awakeTimer.shutdownNow();
        textLane.shutdownNow();
        controlLane.shutdownNow();
        phoneLane.shutdownNow();
    }

    public String deviceId() {
        return store.deviceId;
    }

    /** The account's bot apps (B4): {@code app_open}, {@code app_report} and the agent on an app. */
    public void setApps(AgentHost.Apps apps) {
        this.apps = apps;
    }

    /** Agent control (docs/relay-agent-control.md): the app's {@code ui_*} commands; the ack then lists app_control. */
    public void setControl(AgentHost.Control control) {
        this.control = control;
    }

    /** Phone control (docs/relay/AGENT-PHONE.md); null: phone_* are not claimed. */
    public void setPhone(AgentHost.Phone phone) {
        this.phone = phone;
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

    /**
     * The bot's turn in a conversation ended (its answer posted, or its progress post finished; the bridge's
     * RelayAgentTurns). Its idle tasks stop reading «Работаю…» / «Думаю над…» at once: the pill showed the bot at work
     * for up to the 20 s drive window and then thinking until the 3 min keep-awake gap (rc-1 QA BROW-041; iOS ends
     * the island's work state from the progress feed). A command still running, a hand-over or the person's page
     * are not touched. Any thread.
     */
    public void botTurnEnded(final String botUserId) {
        if (botUserId == null || botUserId.isEmpty()) return;
        post(new Runnable() {
            @Override
            public void run() {
                boolean changed = false;
                for (Task t : new ArrayList<Task>(tasks.values())) {
                    if (t.activeBot == null || !botUserId.equals(t.activeBot.botUserId)) continue;
                    if (t.executing || t.handOverId != null || t.takenOverSince >= 0) continue;
                    t.lastDriveAt = -1;
                    awake.endIfBot(awakeAccount, t.key, botUserId, "turn_ended");
                    changed = true;
                }
                if (changed) {
                    note("turn ended for " + prefix(botUserId, 8));
                    updatePresence();
                }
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

    /**
     * The device's command log (debug state {@code commandLog}, the campaign's overlap check): each command's start
     * and end with its task, action, wall time, the page's address at its end and its error. At most 300 entries.
     */
    private final List<JsonObject> commandLog = new ArrayList<JsonObject>();

    void logCommand(AgentCommand command, String phase, AgentResult result) {
        JsonObject e = new JsonObject();
        e.addProperty("id", command.id);
        e.addProperty("task", command.taskKey());
        e.addProperty("action", command.action);
        e.addProperty("phase", phase);
        e.addProperty("t", clock.wallMs());
        if (result != null) {
            if (result.url != null) e.addProperty("url", result.url);
            if (result.error != null) e.addProperty("error", result.error);
        }
        commandLog.add(e);
        while (commandLog.size() > 300) commandLog.remove(0);
    }

    void note(String event) {
        events.add(event);
        while (events.size() > 40) events.remove(0);
        if (log != null) log.log(event);
    }

    // MARK: Tasks (session thread)

    /** The task record of {@code key}, made when {@code command} needs one. */
    private Task task(AgentCommand command) {
        Task t = tasks.get(command.taskKey());
        if (t == null) {
            t = new Task(command.botUserId, command.task);
            tasks.put(t.key, t);
            refreshSnapshot();
            note("task " + t.key + " made");
        }
        if (!command.taskTitle.isEmpty()) t.title = command.taskTitle;
        if (t.botName.isEmpty()) t.botName = command.botName();
        t.channelId = command.channelId;
        return t;
    }

    private void refreshSnapshot() {
        taskSnapshot = new ArrayList<Task>(tasks.values());
    }

    /** The task {@code key} names, else (null or "") the only task or the front one; null when none. */
    private Task taskOrFront(String key) {
        if (key != null && !key.isEmpty()) {
            Task t = tasks.get(key);
            if (t == null && !key.contains("/")) {
                // A bare task id (the debug remote): the task of any bot with that id.
                for (Task x : tasks.values()) if (x.taskId.equals(key)) return x;
            }
            return t;
        }
        return front();
    }

    /** The front task: the one needing the person (the oldest request), else the one working most recently, else the newest. */
    private Task front() {
        Task best = null;
        for (Task t : tasks.values()) {
            if (t.handOverId != null && (best == null || best.handOverId == null || t.handOverSince < best.handOverSince)) best = t;
        }
        if (best != null) return best;
        for (Task t : tasks.values()) {
            if (best == null || t.lastActivity() >= best.lastActivity()) best = t;
        }
        return best;
    }

    /** The live task pages of the account (popups count with their stack) and the reserved slots. */
    private int liveCount(String bot) {
        int n = 0;
        for (Task t : tasks.values()) {
            if ((bot == null || bot.equals(t.botKey)) && (t.hasLivePage() || t.reserved)) n++;
        }
        return n;
    }

    /** The cap now: the debug override, else {@link #MAX_LIVE_PAGES}, one lower for a while after a memory warning. */
    int maxLivePages() {
        int n = maxPagesOverride > 0 ? maxPagesOverride : MAX_LIVE_PAGES;
        if (memoryLowUntil > 0 && clock.elapsedMs() < memoryLowUntil) n = Math.max(1, n - 1);
        return n;
    }

    /**
     * Session thread: a slot for a new page of {@code t} (docs relay-agent-tasks.md "The cap and eviction"). Null when
     * granted (the task is marked reserved until its page is made or its command ends); else the {@code busy} result.
     * N live pages, or the bot at its own cap (N − 1 when N > 1): the oldest evictable page closes, the requesting bot's
     * own first; none evictable: busy.
     */
    private AgentResult reserveSlot(Task t) {
        return reserveSlot(t, true);
    }

    /**
     * {@code mayEvict} false (before the permission card): a free slot is reserved, but nothing is evicted; when the
     * page would need another task's page closed, the answer is only whether one could be (null) or not (busy). A bot
     * the person has not allowed yet never closes another task's page before the person's Allow (independent review 2).
     */
    private AgentResult reserveSlot(Task t, boolean mayEvict) {
        return reserveSlot(t, mayEvict, false);
    }

    /** {@link #reserveSlot}: the over-cap page is mid-command; the caller waits (at most 5 s) and asks again. */
    static final AgentResult OVER_CAP_WAIT = AgentResult.failure("over_cap_wait", "");

    /**
     * {@code evenBusy}: the 5 s wait for an over-cap page's command is over: it is evicted now (review p9).
     */
    private AgentResult reserveSlot(Task t, boolean mayEvict, boolean evenBusy) {
        if (t.hasLivePage() || t.reserved) return null;
        int n = maxLivePages();
        for (int round = 0; round < n + 1; round++) {
            int live = liveCount(null);
            int mine = liveCount(t.botKey);
            // The bot's own cap (N − 1) holds only while another bot has a live page: a bot alone may use all N.
            boolean botCapped = n > 1 && live - mine > 0 && mine >= n - 1;
            if (live < n && !botCapped) {
                t.reserved = true;
                return null;
            }
            Task victim = pickEvictable(t, botCapped);
            if (victim == null && !botCapped) {
                // Review p9: a bot holding more than N − 1 pages gives its least recently used page beyond N − 1 to
                // another bot at once (no idle rule), unless that page is the person's, watched, moving or asking.
                Task over = pickOverCap(t);
                if (over != null) {
                    if (!mayEvict) return null;
                    if (over.running != null || over.executing) {
                        if (!evenBusy) {
                            // Mid-command: evicted when that command ends (Task.finish), or after 5 s.
                            over.evictWhenDone = true;
                            return OVER_CAP_WAIT;
                        }
                        note("over cap: " + over.key + " still busy after 5 s: evicted anyway");
                    }
                    victim = over;
                }
            }
            if (victim == null) {
                String reason = botCapped ? "bot_limit" : "device_full";
                t.busyReason = reason;
                note("busy (" + reason + "): " + t.key + " (" + live + " of " + n + " pages live, " + mine + " its bot's; none evictable)");
                return busyResult(reason);
            }
            // Before the person's Allow nothing is closed: only whether a page could make room (review 2).
            if (!mayEvict) return null;
            evict(victim);
        }
        t.busyReason = "device_full";
        return busyResult("device_full");
    }

    AgentResult busyResult(String reason) {
        int n = maxLivePages();
        AgentResult r = AgentResult.failure("busy", "bot_limit".equals(reason)
                ? "you already have as many browser tasks open on the person's phone as one bot may while others work (" + (n - 1) + "); close or finish one, or try again in a minute"
                : "the person's phone is running as many browser tasks as it allows (" + n + "); try again in a minute");
        r.extra.addProperty("reason", reason);
        r.extra.addProperty("retry_after_s", timing.busyRetryAfterS);
        r.extra.addProperty("tasks_running", liveCount(null));
        return r;
    }

    /**
     * The page to close: {@code ownOnly} (the bot at its own cap): its own oldest evictable page. Otherwise (the device
     * full): an evictable page of the bot holding the most live pages, the requester's own on a tie, the oldest of them.
     */
    private Task pickEvictable(Task requester, boolean ownOnly) {
        Task best = null;
        int bestHeld = -1;
        boolean bestOwn = false;
        for (Task c : tasks.values()) {
            if (c == requester || !c.evictable()) continue;
            boolean own = c.botKey.equals(requester.botKey);
            if (ownOnly && !own) continue;
            int held = liveCount(c.botKey);
            boolean better;
            if (best == null) better = true;
            else if (held != bestHeld) better = held > bestHeld;
            else if (own != bestOwn) better = own;
            else better = c.lastActivity() < best.lastActivity();
            if (better) {
                best = c;
                bestHeld = held;
                bestOwn = own;
            }
        }
        return best;
    }

    /**
     * Review p9: when another bot needs a page, a bot holding more than N − 1 live pages: its least recently used page
     * beyond N − 1 (by its last activity), never one the person holds or watches, one in transit, or one with a question
     * up (a consent or code card, a hand-over). The bot holding the most first. Null when none qualifies.
     */
    private Task pickOverCap(Task requester) {
        int n = maxLivePages();
        Task best = null;
        int bestHeld = -1;
        for (Task c : tasks.values()) {
            if (c == requester || c.botKey.equals(requester.botKey) || !c.hasLivePage()) continue;
            int held = liveCount(c.botKey);
            if (held <= n - 1) continue;
            if (c.waitingConsent || evalTask == c || c.handOverId != null || c.takenOverSince >= 0) continue;
            if (screens.inTransit(c.browser) || !"staged".equals(screens.placement(c.browser))) continue;
            if (best == null || held > bestHeld || (held == bestHeld && c.lastActivity() < best.lastActivity())) {
                best = c;
                bestHeld = held;
            }
        }
        return best;
    }

    /** Closes an evictable task's pages to make room: remembered with its address; the bot keeps its permission a while. */
    private void evict(Task victim) {
        String url = victim.pageUrl();
        evicted.put(victim.key, new Evicted(url, victim.botKey, clock.elapsedMs()));
        evictionGrace.put(victim.botKey, clock.elapsedMs() + timing.evictionGraceMs);
        evictions++;
        noticeText = "Closed " + victim.who() + " to make room";
        noticeUntil = clock.elapsedMs() + timing.evictionNoticeMs;
        note("evicted " + victim.key + " (" + url + ")");
        victim.closePage("evicted");
        updatePresence();
    }

    /**
     * A memory warning (Android {@code onTrimMemory} ≥ {@code RUNNING_LOW}): every evictable page closes and the cap is
     * one lower for {@link Timing#memoryLowMs}. Any thread.
     */
    public void memoryWarning(final String why) {
        post(new Runnable() {
            @Override
            public void run() {
                memoryLowUntil = clock.elapsedMs() + timing.memoryLowMs;
                int closed = 0;
                for (Task t : new ArrayList<Task>(tasks.values())) {
                    if (t.evictable()) {
                        evict(t);
                        closed++;
                    }
                }
                note("memory warning (" + why + "): " + closed + " evictable page" + (closed == 1 ? "" : "s") + " closed; cap " + maxLivePages() + " for "
                        + (timing.memoryLowMs / 60_000) + " min");
            }
        });
    }

    /** The evicted memory of {@code key} (within {@link Timing#evictedMemoryMs}), or null. */
    private Evicted evictedOf(String key) {
        Evicted e = evicted.get(key);
        if (e == null) return null;
        if (clock.elapsedMs() - e.at > timing.evictedMemoryMs) {
            evicted.remove(key);
            return null;
        }
        return e;
    }

    /**
     * Session thread: the bot's permission ends when it has no live page and no command left (parallel tasks: never
     * because one task is between pages), unless an eviction keeps it a while. A bot stopped on a task ("ask before any
     * new page") gets the persisted {@code askNextTime} with its last task, as today's Stop.
     */
    private void releaseBotIfIdle(String bot, Task except) {
        if (bot == null) return;
        // Cloud hand-off (finding 6): Allow lasts while any page of the bot lives, here or in the cloud.
        if (botInCloud(bot)) return;
        for (Task t : tasks.values()) {
            if (t == except || !bot.equals(t.botKey)) continue;
            if (t.hasLivePage() || t.running != null || !t.queue.isEmpty() || t.reserved) return;
        }
        Long grace = evictionGrace.get(bot);
        if (grace != null && clock.elapsedMs() < grace) return;
        evictionGrace.remove(bot);
        if (askAgain.remove(bot) && permissions != null && permissions.alwaysAllowed.contains(bot) && !permissions.askNextTime.contains(bot)) {
            Permissions updated = permissions.copy();
            updated.askNextTime.add(bot);
            savePermissions(updated);
        }
        if (allowedBots.remove(bot)) note("permission of " + prefix(bot, 8) + " ended with its last page");
        evalGrants.clearBot(bot);
    }

    /** The permissions as eval sees them: a bot stopped on a task is not trusted until the person allows it again. */
    private Permissions effectivePermissions() {
        Permissions p = permissions != null ? permissions : Permissions.empty();
        if (askAgain.isEmpty()) return p;
        Permissions copy = p.copy();
        for (String bot : askAgain) if (!copy.askNextTime.contains(bot)) copy.askNextTime.add(bot);
        return copy;
    }

    /**
     * Session thread: what every result of a task carries (docs relay-agent-tasks.md "Results and errors"): its
     * {@code task} (absent for the default task); {@code status}'s list of the bot's tasks; {@code close}'s
     * {@code channel_pages}; an evicted task's {@code task_closed: evicted} and {@code last_url}.
     */
    AgentResult decorate(AgentCommand command, AgentResult result) {
        String key = command.taskKey();
        if (command.action.equals("status")) {
            JsonArray list = new JsonArray();
            for (Task t : tasks.values()) {
                if (!t.botKey.equals(command.botUserId) || !t.hasLivePage()) continue;
                JsonObject o = new JsonObject();
                o.addProperty("task", t.taskId);
                o.addProperty("title", t.title);
                o.addProperty("url", t.pageUrlCached);
                o.addProperty("state", t.handOverId != null || t.takenOverSince >= 0 ? "person" : t.running != null || t.executing ? "working" : "idle");
                list.add(o);
            }
            for (Map.Entry<String, Evicted> e : evicted.entrySet()) {
                if (!e.getValue().bot.equals(command.botUserId)) continue;
                JsonObject o = new JsonObject();
                o.addProperty("task", e.getKey().substring(e.getKey().indexOf('/') + 1));
                o.addProperty("url", e.getValue().url);
                o.addProperty("state", "closed");
                list.add(o);
            }
            if (offscreen) result.extra.add("tasks", list);
        }
        if (command.action.equals("close") && offscreen) {
            int n = 0;
            for (Task t : tasks.values()) {
                if (t.botKey.equals(command.botUserId) && command.channelId.equals(t.channelId) && t.hasLivePage()) n++;
            }
            result.extra.addProperty("channel_pages", n);
        }
        Evicted gone = evictedOf(key);
        boolean crashed = gone != null && "crashed".equals(gone.reason);
        if (crashed && !gone.told && "no_browser".equals(result.error)) {
            // The task's first command after its page died with the renderer: page_crashed, once.
            gone.told = true;
            result.error = "page_crashed";
            result.outcome = "your page for this task crashed (the phone's web renderer ended) and is gone; what you did there may be lost. "
                    + "Open it again (it was at " + PageSnapshot.prefix(gone.url, 300) + ")";
            result.extra.addProperty("task_closed", "crashed");
            result.extra.addProperty("last_url", gone.url);
        } else if (gone != null && ("no_browser".equals(result.error)
                || (result.ok && (command.action.equals("status") || command.action.equals("close")) && "no browser is open".equals(result.outcome)))) {
            if (crashed) gone.told = true;
            result.extra.addProperty("task_closed", gone.reason);
            result.extra.addProperty("last_url", gone.url);
            if ("no_browser".equals(result.error)) {
                result.outcome = crashed
                        ? "your page for this task crashed (the phone's web renderer ended); open it again (it was at " + PageSnapshot.prefix(gone.url, 300) + ")"
                        : "your page for this task was closed to make room for another task; open it again (it was at " + PageSnapshot.prefix(gone.url, 300) + ")";
            }
        }
        return result;
    }

    /** {@code close {all: true}}: every task of the bot closes; their running and queued commands answer no_browser. */
    private AgentResult closeAllOf(AgentCommand command, Task self) {
        com.google.gson.JsonArray closedTasks = new com.google.gson.JsonArray();
        int closed = 0;
        for (Task t : new ArrayList<Task>(tasks.values())) {
            if (!t.botKey.equals(command.botUserId)) continue;
            closedTasks.add(t.taskId);
            for (AgentCommand c : new ArrayList<AgentCommand>(t.queue)) {
                deliver(decorate(c, closedResult()), c);
            }
            t.queue.clear();
            if (t != self && t.running != null) t.closedAll = true;
            if (t.hasLivePage()) closed++;
            if (t.handOverId != null || t.takenOverSince >= 0) t.endPersonControl("browser_closed");
            t.closePage("closed");
        }
        allowedBots.remove(command.botUserId);
        evalGrants.clearBot(command.botUserId);
        note("close all of " + command.botUsername + ": " + closed + " page" + (closed == 1 ? "" : "s"));
        updatePresence();
        AgentResult result = AgentResult.ok("closed " + closed + " page" + (closed == 1 ? "" : "s") + " of yours");
        result.extra.add("closed_tasks", closedTasks);
        return result;
    }

    static AgentResult closedResult() {
        AgentResult r = AgentResult.failure("no_browser", "your pages were closed (close all); open one again");
        r.extra.addProperty("task_closed", "closed");
        return r;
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
                for (Task t : tasks.values()) {
                    for (Iterator<AgentCommand> it = t.queue.iterator(); it.hasNext(); ) {
                        if (it.next().id.equals(id)) {
                            it.remove();
                            store.clearPhase(id);
                        }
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
        if (!offscreen && !c.task.isEmpty()) {
            // Offscreen off: one visible browser for every task (the plugin told the bot task_ignored: no tasks feature).
            c = c.withTask("", c.taskTitle);
        }
        final AgentCommand command = c;
        Task fenced = tasks.get(command.taskKey());
        if (fenced != null && fenced.cloudFenced) {
            // Committed to the cloud (docs relay-cloud-handoff.md): the plugin holds and re-targets its commands. Kept
            // until the commit is answered: a refused or failed commit claims them then (else they end no_ack).
            store.forgetSeen(command.id);
            if (fenced.cloudSkipped.size() < 50) fenced.cloudSkipped.add(command);
            note("not claimed (committed to the cloud): " + command);
            return;
        }
        if (!app.isSelectedAccount()) {
            note("not claimed (another account shown): " + command);
            return;
        }
        if (CONTROL.contains(command.action) && (control == null || !app.isForeground())) {
            // Agent control acts on what the person is looking at: only a Relay in front of them claims it (another
            // device, or client_unavailable; docs/relay-agent-control.md, decision 2). A run's service never counts.
            note("not claimed (" + (control == null ? "no agent control" : "background") + "): " + command);
            return;
        }
        if (!app.isForeground() && !BACKGROUND.contains(command.action)) {
            // Phone control: the app the bot works in is in front, not Relay; the bot's keep-awake run keeps it claimable.
            boolean phoneBackground = PHONE.contains(command.action) && awake.claimsInBackground(awakeAccount, command.botUserId);
            if (!claimsInBackground(command) && !phoneBackground) {
                // The bot gets client_unavailable after the ack window; Relay's presence on resume wakes it (§4.10, §7).
                note("not claimed (background): " + command);
                return;
            }
            // §7: a run's bot while its foreground service holds the page: claimed, and the gap starts over (atomic with
            // the gap check, both on this thread, review Important 5).
            awake.noteClaim(awakeAccount, command.botUserId);
            note("claimed in the background (the run's service is up): " + command);
        }
        // A command of a task this device does not hold (not an open, page_text or status) waits before claiming, so the device
        // that holds the task's page wins it (several devices of one person).
        // Never for page_text and status (they need no task page: the person's browser, the task list).
        final boolean defer = !command.task.isEmpty() && !command.action.equals("open") && !command.action.equals("navigate")
                && !command.action.equals("page_text") && !command.action.equals("status") && !SNAPSHOTS.contains(command.action)
                && !CONTROL.contains(command.action) && !PHONE.contains(command.action) && !holdsPage(command.taskKey());
        claimsInFlight++;
        try {
            ackLane.execute(new Runnable() {
                @Override
                public void run() {
                    if (defer) sleep(timing.appReportDelayMs);
                    claimAndQueue(command);
                }
            });
        } catch (RuntimeException e) {
            claimsInFlight--;
        }
    }

    /** light / dark / both (the default) → the themes to render; null for anything else. */
    public static boolean[] snapshotThemes(String value) {
        String v = value == null ? "both" : value.trim().toLowerCase(java.util.Locale.ROOT);
        if (v.equals("light")) return new boolean[]{false};
        if (v.equals("dark")) return new boolean[]{true};
        if (v.equals("both") || v.isEmpty()) return new boolean[]{false, true};
        return null;
    }

    /**
     * {@code widget_snapshot {app, widget?, size?, theme?, version?}} and {@code app_snapshot {app, path?, theme?, full?,
     * version?}} (iOS {@code AgentBrowserSession.runSnapshot}); {@code chat_widget_snapshot} is unsupported here. Only the
     * app's own bot. A lane thread.
     */
    AgentResult runSnapshot(AgentCommand command) {
        long started = clock.elapsedMs();
        if (command.action.startsWith("relevance_") || command.action.equals("app_log") || command.action.equals("app_browse_debug")) {
            AgentResult r = command.action.equals("app_log") ? appLogResult(command)
                    : command.action.equals("app_browse_debug") ? browseDebugResult(command) : relevanceResult(command);
            if (!r.extra.has("total_ms")) r.extra.addProperty("total_ms", clock.elapsedMs() - started);
            return r;
        }
        AgentResult result = snapshotResult(command);
        result.extra.addProperty("rendered_on", "phone");
        JsonObject device = new JsonObject();
        device.addProperty("model", "Android");
        result.extra.add("device", device);
        result.extra.addProperty("total_ms", clock.elapsedMs() - started);
        return result;
    }

    private AgentResult snapshotResult(AgentCommand command) {
        if (command.action.equals("widget_report")) {
            return AgentResult.failure("unsupported", "this Android build has no offscreen widget diagnostics");
        }
        if (command.action.equals("chat_widget_snapshot")) {
            return AgentResult.failure("unsupported", "this device (Relay for Android) does not run Telegram-format chat widgets");
        }
        String raw = command.string("app");
        String appId = raw != null ? raw.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (appId.isEmpty()) return AgentResult.failure("bad_args", command.action + " needs app (the app id)");
        AgentHost.Apps a = apps;
        if (a == null) return AgentResult.failure("unsupported", "this Relay has no bot apps");
        AgentResult refused = ownApp(a, command, appId);
        if (refused != null) return refused;
        String version = command.string("version");
        if (version != null && !version.isEmpty()) a.ensureVersion(appId, version);
        String cached = a.cachedVersion(appId);
        if (cached == null || cached.isEmpty()) return AgentResult.failure("version_not_cached", "the device has no version of " + appId + " yet");
        boolean[] darks = snapshotThemes(command.string("theme"));
        if (darks == null) return AgentResult.failure("bad_args", "theme is light, dark or both");
        long browseWaitMs = snapshotBrowseWaitMs(command);
        if (browseWaitMs < 0) return AgentResult.failure("bad_args", "browse_wait_ms is a number of milliseconds (at most " + SNAPSHOT_BROWSE_MAX_MS + ")");
        AgentHost.Snapshot shot;
        if (command.action.equals("app_snapshot")) {
            if (!a.hasPage(appId)) return AgentResult.failure("no_page", appId + " is a widget-only app (relay.json page: false): widget_snapshot shows its widgets");
            String path = command.string("path");
            if (path == null || path.isEmpty()) path = "/";
            if (!path.startsWith("/")) path = "/" + path;
            Boolean full = command.bool("full");
            shot = a.appSnapshot(appId, path, darks, full != null && full, 8_000, browseWaitMs);
        } else {
            String size = command.string("size");
            if (size != null && !size.isEmpty() && !size.matches("[sml]")) return AgentResult.failure("bad_args", "size is s, m or l");
            String face = command.string("face");
            if (face != null && face.isEmpty()) face = null;
            shot = browseWaitMs > 0
                    ? a.widgetSnapshot(appId, command.string("widget"), size == null || size.isEmpty() ? null : size, darks, face, 5_000, browseWaitMs)
                    : a.widgetSnapshot(appId, command.string("widget"), size == null || size.isEmpty() ? null : size, darks, face, 5_000);
            if (shot != null && face != null && !shot.report.has("error")) shot.report.addProperty("face", face);
        }
        if (shot == null) return AgentResult.failure("unsupported", "this Relay cannot render " + command.action);
        if (shot.report.has("error")) {
            return AgentResult.failure(shot.report.get("error").getAsString(), shot.report.has("detail") ? shot.report.get("detail").getAsString() : command.action + " failed");
        }
        boolean ok = shot.png != null;
        if (ok && shot.report.has("widgets")) {
            // As iOS: ok when at least one widget rendered (the picture still comes back with the reasons).
            boolean any = false;
            for (com.google.gson.JsonElement w : shot.report.getAsJsonArray("widgets")) {
                if (w.isJsonObject() && w.getAsJsonObject().has("rendered") && w.getAsJsonObject().get("rendered").getAsBoolean()) any = true;
            }
            ok = any;
        }
        AgentResult result = ok ? AgentResult.ok("rendered " + appId + " offscreen (nothing shown on the person's screen)")
                : AgentResult.failure("not_rendered", "nothing rendered");
        if (shot.png != null) {
            result.imageJpeg = shot.png;
            result.imageMime = "image/png";
            JsonArray size = new JsonArray();
            size.add(shot.width);
            size.add(shot.height);
            result.extra.add("image_size", size);
        }
        for (Map.Entry<String, com.google.gson.JsonElement> e : shot.report.entrySet()) result.extra.add(e.getKey(), e.getValue());
        if (shot.report.has("widgets")) result.outcome += "; " + describeWidgets(shot.report.getAsJsonArray("widgets"));
        result.extra.addProperty("app", appId);
        result.extra.addProperty("version", cached);
        return result;
    }

    static final long SNAPSHOT_BROWSE_DEFAULT_MS = 25_000;
    static final long SNAPSHOT_BROWSE_MAX_MS = 60_000;

    /**
     * A snapshot's {@code browse: true}: how long the capture waits for the page's relay.browse / relay.fetch calls
     * ({@code browse_wait_ms}, default 25 s, at most 60 s); 0 without {@code browse} (relay.browse answers
     * {@code snapshot}); -1 for a bad value.
     */
    static long snapshotBrowseWaitMs(AgentCommand command) {
        Boolean browse = command.bool("browse");
        if (browse == null || !browse) return 0;
        if (command.args == null || !command.args.has("browse_wait_ms") || command.args.get("browse_wait_ms").isJsonNull()) return SNAPSHOT_BROWSE_DEFAULT_MS;
        Integer ms = command.integer("browse_wait_ms");
        if (ms == null || ms < 0) return -1;
        return Math.max(1_000, Math.min(SNAPSHOT_BROWSE_MAX_MS, ms));
    }

    /** Only the app's own bot (as the snapshots): null when {@code command}'s bot made {@code appId}, else the refusal. */
    private AgentResult ownApp(AgentHost.Apps a, AgentCommand command, String appId) {
        if (a.botOf(appId) == null) a.pull(command.action + " " + appId);
        String bot = a.botOf(appId);
        if (bot == null) return AgentResult.failure("app_not_found", "the device has no app " + appId + " (deleted, or not this person's)");
        if (!bot.equals(command.botUserId)) return AgentResult.failure("not_your_app", appId + " was made by another bot");
        return null;
    }

    static final int APP_LOG_DEFAULT = 20;

    /**
     * {@code app_log {app, last?, clear?}}: the app's activity log on this device (its relay.fetch / relay.browse
     * outcomes and relay.log lines, oldest first; {@code last} default 20, at most 50); {@code clear: true} clears it and
     * answers {@code entries: [], count: 0}. Only the app's own bot. A lane thread.
     */
    AgentResult appLogResult(AgentCommand command) {
        String raw = command.string("app");
        String appId = raw != null ? raw.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (appId.isEmpty()) return AgentResult.failure("bad_args", "app_log needs app (the app id)");
        int last = APP_LOG_DEFAULT;
        if (command.args != null && command.args.has("last") && !command.args.get("last").isJsonNull()) {
            Integer n = command.integer("last");
            if (n == null) return AgentResult.failure("bad_args", "last is a number of entries (1.." + org.relaychat.agent.helpers.ActivityLog.LIMIT + ")");
            last = Math.max(1, Math.min(org.relaychat.agent.helpers.ActivityLog.LIMIT, n));
        }
        Boolean clear = command.bool("clear");
        AgentHost.Apps a = apps;
        if (a == null) return AgentResult.failure("unsupported", "this Relay has no bot apps");
        AgentResult refused = ownApp(a, command, appId);
        if (refused != null) return refused;
        org.relaychat.agent.helpers.ActivityLog log = a.activityLog();
        if (log == null) return AgentResult.failure("unsupported", "this Relay keeps no activity log for apps");
        List<org.relaychat.agent.helpers.ActivityLog.Entry> entries;
        AgentResult r;
        if (clear != null && clear) {
            // clear: true clears and answers nothing (read first without it to see what is there).
            log.clear(appId);
            entries = new ArrayList<org.relaychat.agent.helpers.ActivityLog.Entry>();
            r = AgentResult.ok("cleared " + appId + "'s activity log on this device");
        } else {
            entries = log.entries(appId, last);
            r = AgentResult.ok(entries.size() + " entr" + (entries.size() == 1 ? "y" : "ies") + " of " + appId + "'s activity log on this device");
        }
        r.extra.addProperty("app", appId);
        r.extra.add("entries", org.relaychat.agent.helpers.ActivityLog.json(entries));
        r.extra.addProperty("count", entries.size());
        Boolean live = command.bool("live");
        if (live != null && live && (clear == null || !clear)) {
            // What the person sees of the app's own tiles now (WidgetHost.liveState).
            Boolean picture = command.bool("picture");
            AgentHost.Apps.LiveTiles tiles = a.appLiveState(appId, picture != null && picture);
            if (tiles != null) {
                r.extra.add("tiles", tiles.tiles);
                if (tiles.jpeg != null) r.imageJpeg = tiles.jpeg;
            }
        }
        return r;
    }

    /**
     * {@code app_browse_debug {app?, url, wait_for?, fn?, session?, interactive?, timeout_ms?, screenshot?}}: a hidden-tab
     * browse run now, as the app would, with its report and a JPEG of the page. With {@code app}: only its own bot, and
     * the run goes into its activity log (origin {@code debug}); without: the bot must have an app on this device. A
     * lane thread.
     */
    AgentResult browseDebugResult(final AgentCommand command) {
        org.relaychat.agent.helpers.BrowseDebug.Parsed parsed = org.relaychat.agent.helpers.BrowseDebug.parse(command.args);
        if (parsed.request == null) return AgentResult.failure(parsed.error, parsed.message);
        org.relaychat.agent.helpers.BrowseDebug.Request req = parsed.request;
        AgentHost.Apps a = apps;
        if (a == null) return AgentResult.failure("unsupported", "this Relay has no bot apps");
        if (req.app != null) {
            AgentResult refused = ownApp(a, command, req.app);
            if (refused != null) return refused;
        } else if (a.appsOf(command.botUserId).isEmpty()) {
            a.pull(command.action);
            if (a.appsOf(command.botUserId).isEmpty()) {
                return AgentResult.failure("not_allowed", "app_browse_debug runs for a bot that has an app on this device, and this bot has none here");
            }
        }
        org.relaychat.agent.helpers.NativeHelpers.DebugRun run = a.browseDebug(req.app, req, new org.relaychat.agent.agentcalls.AgentCalls.Cancel() {
            @Override
            public boolean isCancelled() {
                return stopped;
            }
        });
        if (run == null) return AgentResult.failure("unsupported", "this Relay cannot run a hidden-tab browse");
        String outcome = run.report.has("outcome") ? run.report.get("outcome").getAsString() : "";
        AgentResult r = AgentResult.ok("ran a hidden-tab browse of " + req.url.replaceAll("[?#].*$", "") + " on this device (" + req.session + " session): " + outcome
                + (run.report.has("message") && !"ok".equals(outcome) ? " — " + run.report.get("message").getAsString() : ""));
        if (req.app != null) r.extra.addProperty("app", req.app);
        // The report's address, as the log keeps it (scheme://host/path).
        if (run.report.has("url")) r.url = run.report.get("url").getAsString();
        r.extra.add("report", run.report);
        if (run.jpeg != null) {
            r.imageJpeg = run.jpeg;
            r.imageMime = "image/jpeg";
        }
        return r;
    }

    /**
     * {@code relevance_explain} and {@code relevance_snapshot} (relevance SPEC.md §8): bot-only, about the bot's own
     * targets (the plugin checked; {@code args.bot} names it). Flat answers; nothing is written. A lane thread.
     */
    private AgentResult relevanceResult(AgentCommand command) {
        AgentHost.Apps a = apps;
        if (a == null || !a.supportsRelevance()) return AgentResult.failure("unsupported", "this Relay has no relevance engine");
        JsonObject args = command.args != null ? command.args.deepCopy() : new JsonObject();
        if (!args.has("bot") && command.botUserId != null) args.addProperty("bot", command.botUserId);
        if (command.action.equals("relevance_explain")) {
            JsonObject out = a.relevanceExplain(args);
            if (out == null) return AgentResult.failure("unsupported", "this Relay cannot explain relevance");
            boolean ok = out.has("ok") && out.get("ok").getAsBoolean();
            AgentResult r = ok ? AgentResult.ok("explained " + args.get("target") + " (nothing was written)")
                    : AgentResult.failure(out.has("error") ? out.get("error").getAsString() : "failed", out.has("detail") ? out.get("detail").getAsString() : "relevance_explain failed");
            for (Map.Entry<String, com.google.gson.JsonElement> e : out.entrySet()) if (!e.getKey().equals("ok")) r.extra.add(e.getKey(), e.getValue());
            return r;
        }
        AgentHost.Snapshot shot = a.relevanceSnapshot(args, 15_000);
        if (shot == null) return AgentResult.failure("unsupported", "this Relay cannot render a relevance snapshot");
        if (shot.report.has("error") && !(shot.report.has("ok") && shot.report.get("ok").getAsBoolean())) {
            return AgentResult.failure(shot.report.get("error").getAsString(), shot.report.has("detail") ? shot.report.get("detail").getAsString() : "relevance_snapshot failed");
        }
        AgentResult r = shot.png != null ? AgentResult.ok("composed the " + args.get("surface") + " offscreen (nothing shown, nothing written)")
                : AgentResult.failure("render_failed", "nothing rendered");
        if (shot.png != null) {
            r.imageJpeg = shot.png;
            r.imageMime = "image/png";
            JsonArray size = new JsonArray();
            size.add(shot.width);
            size.add(shot.height);
            r.extra.add("image_size", size);
        }
        for (Map.Entry<String, com.google.gson.JsonElement> e : shot.report.entrySet()) if (!e.getKey().equals("ok")) r.extra.add(e.getKey(), e.getValue());
        return r;
    }

    /** Session thread: this device holds a live page of the task. */
    private boolean holdsPage(String key) {
        Task t = tasks.get(key);
        return t != null && t.browser != null;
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
        if (offscreen) {
            // Parallel tasks: a page per task, only while offscreen is on (docs relay-agent-tasks.md "Device → plugin").
            JsonArray features = new JsonArray();
            features.add("tasks");
            body.add("features", features);
        }
        // Offscreen snapshots (docs/relay-widget-snapshot.md): plugin 0.11.0 refuses them to a device that does not
        // list them. No chat widgets on Android (chat_widget_snapshot goes to the person's iPhone or the bot's Mac).
        JsonArray features = body.has("features") ? body.getAsJsonArray("features") : new JsonArray();
        features.add("widget_snapshot");
        features.add("app_snapshot");
        // The hidden tab's debugging (docs/relay/AGENT-BROWSER.md "Hidden tab sessions and debugging").
        features.add("app_browse_debug");
        features.add("app_log");
        features.add("snapshot_browse");
        AgentHost.Apps host = apps;
        if (host != null && host.supportsRelevance()) {
            // The relevance engine's verification commands (relevance SPEC.md §8).
            features.add("relevance_explain");
            features.add("relevance_snapshot");
            features.add("widget_snapshot_face");
        }
        if (control != null) {
            // Agent control (plugin 0.19.0 refuses ui_* to a device that does not list it).
            features.add(org.relaychat.agent.control.AgentControl.FEATURE);
        }
        // Cloud-first (plugin 0.22.0): the agent's take_back of a page the person has.
        features.add(org.relaychat.agent.cloud.CloudWire.FEATURE_TAKE_BACK);
        if (phone != null) {
            // Phone control (docs/relay/AGENT-PHONE.md): the plugin refuses phone_* to a device that does not list it.
            features.add(FEATURE_PHONE);
        }
        body.add("features", features);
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
                    if (response.status == 409 && object.has("error") && org.relaychat.agent.cloud.CloudWire.ROUTED_ELSEWHERE.equals(object.get("error").getAsString())) {
                        // Cloud hand-off (plugin 0.16.0): the site is held elsewhere; the same id comes again when the
                        // route returns to the phone, so only claimed ids count as seen.
                        final String again = command.id;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                store.forgetSeen(again);
                            }
                        });
                    }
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
                                deliver(pageTextResult(command, result), command);
                            }
                        });
                    }
                });
            } catch (RuntimeException ignore) {
                // shut down
            }
            return;
        }
        if (CONTROL.contains(command.action)) {
            // Agent control (docs/relay-agent-control.md): the app's settings, screen and navigation. No prompt, no
            // queue, no task page; the host decides what reaches the screen (a banner while the person types).
            if (cancelledIds.contains(command.id)) {
                deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), command);
                return;
            }
            store.setPhase(CommandStore.Phase.EXECUTING, command);
            final AgentHost.Control host = control;
            try {
                controlLane.execute(new Runnable() {
                    @Override
                    public void run() {
                        AgentResult r;
                        try {
                            r = host != null ? host.run(command) : null;
                        } catch (Throwable t) {
                            r = AgentResult.failure("action_failed", "the device failed to run " + command.action + ": " + t);
                        }
                        if (r == null) {
                            r = AgentResult.failure("unsupported", "this client has no agent control");
                        }
                        final AgentResult result = r;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                note(command.action + " " + command.botUsername + ": " + (result.ok ? result.outcome : result.error));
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
        if (PHONE.contains(command.action)) {
            queuePhoneClaimed(command, cancelRequested);
            return;
        }
        if (SNAPSHOTS.contains(command.action)) {
            // A bot's offscreen look at its app or widgets: no prompt, no queue, no task page; on its own lane.
            store.setPhase(CommandStore.Phase.EXECUTING, command);
            try {
                textLane.execute(new Runnable() {
                    @Override
                    public void run() {
                        AgentResult r;
                        try {
                            r = runSnapshot(command);
                        } catch (Throwable t) {
                            r = AgentResult.failure("action_failed", "the device failed to render the snapshot: " + t);
                        }
                        final AgentResult result = r;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                note("snapshot " + command.action + " " + command.botUsername + ": " + (result.ok ? "ok" : result.error));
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
        if (command.action.equals("take_back")) {
            // Cloud-first: the agent takes the page the person has back to the cloud (also while they have it).
            store.setPhase(CommandStore.Phase.EXECUTING, command);
            takeBack(command);
            return;
        }
        // The command's task (made when it has none): its own queue, run concurrently with the other tasks.
        Task t = task(command);
        t.noteLanguage(command);
        if (command.cloudFirst) {
            // Here only for the person's consent: after it, the page returns to the cloud.
            t.returnAfterConsent = true;
        }
        if (command.cloudFallback != null) {
            t.cloudFallback = command.cloudFallback;
        }
        if (t.personHasPage()) {
            if (t.pausedByTouch) {
                // A tap paused the agent: the command waits a little for «Продолжить» (docs/relay-browser-v2.md,
                // review 6) rather than ending the bot's turn at once.
                t.holdWhilePaused(command);
                return;
            }
            t.refuseWhilePersonHasPage(command);
            return;
        }
        if (failsInBackground(command)) {
            note("background: " + command + " answered client_unavailable (no service holds the page)");
            deliver(backgroundResult(), command);
            t.dropIfEmpty();
            return;
        }
        t.queue.addLast(command);
        t.runNext();
    }
    // MARK: Phone control (docs/relay/AGENT-PHONE.md)

    /**
     * A claimed phone command: the phone lane runs it (one phone, one command at a time), then its result is delivered
     * from the session thread like any other. Consent, the accessibility service and the hand-over are checked there.
     */
    private void queuePhoneClaimed(final AgentCommand command, boolean cancelRequested) {
        claimsInFlight = Math.max(0, claimsInFlight - 1);
        if (cancelRequested) cancelledIds.add(command.id);
        if (resolvedIds.contains(command.id)) return;
        if (cancelledIds.contains(command.id)) {
            deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), command);
            return;
        }
        final AgentHost.Phone host = phone;
        if (host == null) {
            deliver(AgentResult.failure("unsupported", "this Relay has no phone control: it cannot act on other apps"), command);
            return;
        }
        store.setPhase(CommandStore.Phase.EXECUTING, command);
        try {
            phoneLane.execute(new Runnable() {
                @Override
                public void run() {
                    AgentResult r;
                    try {
                        r = runPhoneCommand(host, command);
                    } catch (Throwable t) {
                        r = AgentResult.failure("action_failed", "the device failed to run " + command.action + ": " + t);
                    }
                    final AgentResult result = r;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            note(command.action + " " + command.botUsername + ": " + (result.ok ? result.outcome : result.error));
                            deliver(result, command);
                        }
                    });
                }
            });
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    /** Phone lane, blocking: the person's yes (once per bot), the accessibility service, the hand-over, keep-awake. */
    private AgentResult runPhoneCommand(final AgentHost.Phone host, final AgentCommand command) {
        String early = onSession(new Callable<String>() {
            @Override
            public String call() {
                if (clock.elapsedMs() > command.deadlineMs()) return "timeout";
                if (cancelledIds.contains(command.id)) return "cancelled";
                if (resolvedIds.contains(command.id)) return "resolved";
                return null;
            }
        });
        if ("timeout".equals(early)) return AgentResult.failure("timeout", "the command expired before the device could run it");
        if ("cancelled".equals(early)) return AgentResult.failure("cancelled", "the bot cancelled this command before it ran");
        if ("resolved".equals(early)) return AgentResult.failure("timeout", "the bot stopped waiting");
        final String action = command.action;
        final String key = command.taskKey();
        if (action.equals("phone_close")) {
            final PhoneRun closing = onSession(new Callable<PhoneRun>() {
                @Override
                public PhoneRun call() {
                    return phoneRuns.remove(key);
                }
            });
            if (closing != null) {
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        endPhoneHandover(key, closing, "closed");
                    }
                });
            }
            return AgentResult.ok("closed phone control; the phone stays as it is");
        }
        if (!action.equals("phone_status")) {
            AgentResult asked = phoneConsent(command);
            if (asked != null) return asked;
        }
        final PhoneDevice device = host.device();
        if (!action.equals("phone_status") && !device.ready()) {
            long left = command.deadlineMs() - clock.elapsedMs();
            boolean on = host.requestAccessibility(command.botName(), phoneLanguage(command), Math.max(1_000, Math.min(left, 120_000)));
            if (!on) {
                return AgentResult.failure("accessibility_off", "Relay's accessibility service is off, so it cannot see or act on this phone's apps, and the person did not turn it on (Relay opened Settings > Accessibility for them). Nothing was done; ask them to turn Relay on there and try again.");
            }
        }
        if (action.equals("phone_status")) {
            // A look at the phone: no task, no keep-awake, no consent.
            return new PhoneExecutor(clock, device).execute(command);
        }
        final PhoneRun run = onSession(new Callable<PhoneRun>() {
            @Override
            public PhoneRun call() {
                PhoneRun r = phoneRuns.get(key);
                if (r == null) {
                    r = new PhoneRun(new PhoneExecutor(clock, device));
                    phoneRuns.put(key, r);
                }
                return r;
            }
        });
        if (run == null) return AgentResult.failure("stopped", "this Relay's agent stopped");
        final String activeHandover = onSession(new Callable<String>() {
            @Override
            public String call() {
                return run.handoverId;
            }
        });
        if (activeHandover != null) {
            AgentResult busy = AgentResult.failure("person_in_control", "the person has the phone now: until they tap Done (or stop you) your commands answer person_in_control");
            busy.extra.addProperty("handover_id", activeHandover);
            busy.extra.addProperty("handover_kind", "hand_over");
            return busy;
        }
        if (action.equals("phone_hand_over")) {
            String reason = command.string("reason");
            String message = command.string("message");
            final String shown = message != null && !message.trim().isEmpty() ? message.trim()
                    : (reason != null && !reason.trim().isEmpty() ? reason.trim() : "The agent needs you to do something in the app.");
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    run.handoverId = command.id;
                    run.handoverBot = command.botUserId;
                    run.handoverMessage = shown;
                    run.handoverDeclinable = command.handOverDeclinable();
                    run.handoverSince = clock.elapsedMs();
                    store.addPersonWait(new CommandStore.PersonWait(command.id, "hand_over", command.botUserId, command.channelId, command.handOverDeclinable(), key));
                    awake.handOver(awakeAccount, key, shown, command.handOverDeclinable());
                    updatePresence();
                    note("phone hand-over for " + command.botUsername + " (" + key + ")");
                }
            });
            AgentResult r = AgentResult.ok("handed the phone to the person: they see your message in the notification (Needs you, with Done"
                    + (command.handOverDeclinable() ? " and I can't" : "") + ") and can act in the app meanwhile. Until they finish, your commands answer person_in_control. When they tap Done (or stop you) a message comes in this chat: end your turn now and wait for it.");
            r.extra.addProperty("handover_id", command.id);
            r.extra.addProperty("handover_kind", "hand_over");
            return r;
        }
        final PhoneExecutor executor = run.executor;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                if (run.handoverId == null) {
                    // Keep-awake: the app is in front, not Relay; the run's service keeps the bot's next phone commands
                    // claimable in the background (as the browser's page does) and its notification says what it uses.
                    awake.commandStarted(awakeAccount, key, command.botUserId, command.botName(), command.taskTitle, executor.lastApp(), command.deadlineMs(), true);
                }
            }
        });
        AgentResult result;
        try {
            result = executor.execute(command);
        } finally {
            final String app = executor.lastApp();
            if (app != null && !app.isEmpty()) awake.hostChanged(awakeAccount, key, app);
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (run.handoverId == null) awake.commandEnded(awakeAccount, key, executor.lastApp());
                }
            });
        }
        return result;
    }

    /** The language of the phone's question: the command's {@code lang}, else the conversation's remembered one. */
    private AgentLanguage phoneLanguage(AgentCommand command) {
        AgentLanguage l = AgentLanguage.fromCode(command.string("lang"));
        if (l != null) return l;
        AgentLanguage remembered = rememberedLanguage;
        if (remembered != null) return remembered;
        return appLanguageNow();
    }

    /**
     * The person's yes for the bot to act on the phone's other apps (docs/relay/AGENT-PHONE.md): null when it is given
     * (already allowed, or the alert's Allow / Always Allow), else the refusal (denied, cancelled, the deadline). Phone lane.
     */
    private AgentResult phoneConsent(final AgentCommand command) {
        final String bot = command.botUserId;
        Boolean allowed = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (phoneAllowedBots.contains(bot)) return Boolean.TRUE;
                if (permissions.phoneAlwaysAllowed.contains(bot) && !permissions.phoneAskNextTime.contains(bot)) {
                    phoneAllowedBots.add(bot);
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        if (Boolean.TRUE.equals(allowed)) return null;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                store.setPhase(CommandStore.Phase.CONSENT, command);
            }
        });
        final PhoneConsent[] made = {null};
        final PhoneConsent group = onSession(new Callable<PhoneConsent>() {
            @Override
            public PhoneConsent call() {
                PhoneConsent g = phoneConsents.get(bot);
                if (g == null) {
                    g = new PhoneConsent(bot);
                    phoneConsents.put(bot, g);
                    made[0] = g;
                }
                g.waiters++;
                note("phone consent " + (made[0] != null ? "asked" : "joined") + " for " + command.botUsername);
                return g;
            }
        });
        if (made[0] != null) {
            final AgentHost.ConsentListener listener = new AgentHost.ConsentListener() {
                @Override
                public void onAnswer(AgentHost.ConsentAnswer a) {
                    group.answer = a;
                    group.answered.countDown();
                }
            };
            final AgentHost.ConsentPrompt prompt = ui.askPhoneConsent(AgentText.clean(command.botName(), 60), phoneLanguage(command), listener);
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    group.prompt = prompt;
                    if (prompt == null) {
                        group.answer = AgentHost.ConsentAnswer.DENY;
                        group.answered.countDown();
                    }
                }
            });
        }
        boolean gotAnswer = false;
        String left = null;
        try {
            while (true) {
                if (group.answered.await(200, TimeUnit.MILLISECONDS)) {
                    gotAnswer = true;
                    break;
                }
                left = onSession(new Callable<String>() {
                    @Override
                    public String call() {
                        if (cancelledIds.contains(command.id)) return "cancelled";
                        if (resolvedIds.contains(command.id)) return "resolved";
                        return null;
                    }
                });
                if (left != null) break;
                if (clock.elapsedMs() >= command.deadlineMs()) {
                    left = "deadline";
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            left = "interrupted";
        }
        final boolean answered = gotAnswer;
        final String why = left;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                group.waiters--;
                if (!answered && group.waiters <= 0 && group.answer == null) {
                    if (group.prompt != null) group.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                if (group.waiters <= 0 && phoneConsents.get(group.bot) == group) phoneConsents.remove(group.bot);
                if (answered && phoneConsents.get(group.bot) == group) phoneConsents.remove(group.bot);
                note("phone consent " + (answered && group.answer != null ? group.answer.name().toLowerCase() : "left (" + why + ")") + " for " + command.botUsername);
            }
        });
        if (!answered) {
            if ("cancelled".equals(why)) return AgentResult.failure("cancelled", "the bot cancelled this command while the person was asked");
            if ("deadline".equals(why)) {
                return AgentResult.failure("denied", "nobody answered the permission question on the person's phone before the command's deadline, so " + command.botName() + " may not use the phone's other apps");
            }
            return AgentResult.failure("denied", "the person did not allow " + command.botName() + " to use the phone's other apps");
        }
        AgentHost.ConsentAnswer answer = group.answer != null ? group.answer : AgentHost.ConsentAnswer.DENY;
        if (answer == AgentHost.ConsentAnswer.DENY) {
            return AgentResult.failure("denied", "the person did not allow " + command.botName() + " to use apps on their phone");
        }
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                phoneAllowedBots.add(bot);
                if (group.answer == AgentHost.ConsentAnswer.ALWAYS) {
                    Permissions updated = permissions.copy();
                    if (!updated.phoneAlwaysAllowed.contains(bot)) updated.phoneAlwaysAllowed.add(bot);
                    updated.phoneAskNextTime.remove(bot);
                    savePermissions(updated);
                } else if (permissions.phoneAskNextTime.contains(bot)) {
                    Permissions updated = permissions.copy();
                    updated.phoneAskNextTime.remove(bot);
                    savePermissions(updated);
                }
            }
        });
        return null;
    }

    /** Session thread: the phone's hand-over of the task ended (done, declined, stopped, closed, app_lost). */
    private void endPhoneHandover(final String key, final PhoneRun run, final String state) {
        if (run.handoverId == null) {
            if ("closed".equals(state) || "stopped".equals(state)) awake.end(awakeAccount, key, "phone_" + state);
            return;
        }
        if ("done".equals(state)) {
            awake.handOverDone(awakeAccount, key);
        } else {
            awake.end(awakeAccount, key, "handover_" + state);
        }
        CommandStore.PersonWait wait = store.takePersonWait(run.handoverId);
        if (wait != null) {
            endPersonWait(wait, "declined".equals(state) && !(wait.declinable && "hand_over".equals(wait.kind)) ? "done" : state);
        }
        note("phone hand-over " + prefix(run.handoverId, 8) + " > " + state + " (" + key + ")");
        run.handoverId = null;
        run.handoverBot = null;
        run.handoverMessage = null;
        run.handoverDeclinable = false;
        run.handoverSince = 0;
        updatePresence();
    }

    /** Done on a phone hand-over (the notification's Done, the debug remote): the plugin is told, the run goes on. Any thread. */
    public boolean finishPhoneHandOver(final String key) {
        Boolean done = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return endPhoneHandOverHere(key, "done");
            }
        });
        return done != null && done;
    }

    /** I can't on a phone hand-over: only when its command carried {@code handover_declined}. Any thread. */
    public boolean declinePhoneHandOver(final String key) {
        Boolean done = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return endPhoneHandOverHere(key, "declined");
            }
        });
        return done != null && done;
    }

    /** Session thread: ends the phone hand-over of {@code key} (null or empty: the oldest). */
    private boolean endPhoneHandOverHere(final String key, final String state) {
        String k = key;
        if (k == null || k.isEmpty()) {
            PhoneRun best = null;
            for (Map.Entry<String, PhoneRun> e : phoneRuns.entrySet()) {
                PhoneRun r = e.getValue();
                if (r.handoverId != null && (best == null || r.handoverSince < best.handoverSince)) {
                    best = r;
                    k = e.getKey();
                }
            }
            if (best == null) return false;
        }
        PhoneRun run = phoneRuns.get(k);
        if (run == null || run.handoverId == null) return false;
        if ("declined".equals(state) && !run.handoverDeclinable) return false;
        endPhoneHandover(k, run, state);
        return true;
    }

    /** Debug remote: one phone command as if a bot sent it (no plugin, consent granted): its result JSON. Any thread. */
    public String debugPhone(final String action, final String argsJson) {
        final AgentHost.Phone host = phone;
        if (host == null) return "{\"ok\":false,\"error\":\"unsupported\",\"outcome\":\"no phone control\"}";
        if (action == null || !PHONE.contains(action)) {
            return "{\"ok\":false,\"error\":\"bad_args\",\"outcome\":\"unknown phone action\"}";
        }
        JsonObject args = new JsonObject();
        if (argsJson != null && !argsJson.trim().isEmpty()) {
            try {
                args = com.google.gson.JsonParser.parseString(argsJson).getAsJsonObject();
            } catch (RuntimeException e) {
                return "{\"ok\":false,\"error\":\"bad_args\",\"outcome\":\"args is not a JSON object\"}";
            }
        }
        final AgentCommand c = new AgentCommand("dbg-" + UUID.randomUUID(), action, args, "debug-bot", "debug-bot", "Debug", "debug",
                clock.elapsedMs() + 120_000, 2, null);
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                phoneAllowedBots.add(c.botUserId);
            }
        });
        AgentResult r = runPhoneCommand(host, c);
        final String id = c.id;
        post(new Runnable() {
            @Override
            public void run() {
                store.clearPhase(id);
            }
        });
        return r.toJson().toString();
    }

    /**
     * Posts the result: again while the network or the server fails, until the command's deadline (the plugin keeps
     * the first; the same bytes again are fine). Its saved phase goes once it is delivered or refused.
     */
    void deliver(AgentResult result, final AgentCommand command) {
        if (!command.task.isEmpty() && !result.extra.has("task")) {
            // Every result of a task carries it (the device's bookkeeping and the smoke's cross-talk checks).
            result.extra.addProperty("task", command.task);
        }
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
    /** page_text's result: the live read of the person's browser or the asking bot's own task (the host decides). */
    private AgentResult pageTextResult(AgentCommand command, AgentResult result) {
        return result;
    }

    /** The bot cancelled a claimed command: a queued one is answered at once, a running one at its next chance. */
    private void cancel(String id) {
        cancelledIds.add(id);
        for (Task t : tasks.values()) {
            // Held while a touch paused the agent (docs/relay-browser-v2.md, review 6).
            AgentCommand held = t.takeHeld(id);
            if (held != null) {
                deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), held);
                return;
            }
            for (Iterator<AgentCommand> it = t.queue.iterator(); it.hasNext(); ) {
                AgentCommand command = it.next();
                if (command.id.equals(id)) {
                    it.remove();
                    deliver(AgentResult.failure("cancelled", "the bot cancelled this command before it ran"), command);
                    t.dropIfEmpty();
                    return;
                }
            }
        }
        // A running command waiting on a card: its own wait ends (a consent card stays for the bot's other waiters).
        if (evalPrompt != null && evalTask != null && evalTask.running != null && evalTask.running.id.equals(id)) {
            evalPrompt.answer(AgentHost.EvalAnswer.DENY);
        }
    }

    /**
     * Asks the person (blocking the runner) until they answer, the bot cancels, the task is stopped, or the deadline
     * ({@code unanswered[0]}: nobody answered). Consent belongs to the bot: one question with a list of waiters
     * (commands of any of its tasks, docs relay-agent-tasks.md "Prompts"); a waiter's cancel, Stop or deadline removes
     * only that waiter, the question lives until the last waiter goes, one answer answers all. The question is
     * Telegram's alert (docs/relay-consent-alert.md, BROW-050), offscreen or not; the host shows one at a time.
     */
    private AgentHost.ConsentAnswer askConsent(final AgentCommand command, final Task t, boolean[] unanswered) {
        String url = command.string("url");
        String wantedHost = "";
        // The question in the language of the conversation that asked it (docs/relay-browser-v2.md, D1).
        final AgentStrings strings = t.strings();
        if (url != null) {
            String host = Executor.uriHost(url);
            if (host == null) host = Executor.uriHost("https://" + url);
            if (host != null) wantedHost = host;
        }
        final String host = wantedHost;
        final ConsentGroup[] made = {null};
        final ConsentGroup group = onSession(new Callable<ConsentGroup>() {
            @Override
            public ConsentGroup call() {
                ConsentGroup g = consents.get(command.botUserId);
                if (g == null) {
                    g = new ConsentGroup(command.botUserId);
                    consents.put(command.botUserId, g);
                    made[0] = g;
                } else if (!host.isEmpty() && g.hosts.add(host) && g.prompt != null) {
                    g.prompt.addHost(host);
                }
                if (!host.isEmpty()) g.hosts.add(host);
                g.waiters++;
                g.tasksWaiting.add(t);
                t.waitingConsent = true;
                note("consent " + (made[0] != null ? "asked" : "joined") + " for " + command.botUsername + " (" + t.key + ")");
                return g;
            }
        });
        if (made[0] != null) {
            AgentHost.ConsentListener listener = new AgentHost.ConsentListener() {
                @Override
                public void onAnswer(AgentHost.ConsentAnswer a) {
                    group.answer = a;
                    group.answered.countDown();
                }
            };
            final AgentHost.ConsentPrompt prompt = ui.askConsent(AgentText.clean(command.botName(), 60), host, strings.language, listener);
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    group.prompt = prompt;
                    if (prompt == null) {
                        group.answer = AgentHost.ConsentAnswer.DENY;
                        group.answered.countDown();
                    } else {
                        // Hosts that joined while the card was being made.
                        for (String h : group.hosts) if (!h.equals(host)) prompt.addHost(h);
                    }
                }
            });
        }
        boolean gotAnswer = false;
        String left = null;
        try {
            while (true) {
                if (group.answered.await(200, TimeUnit.MILLISECONDS)) {
                    gotAnswer = true;
                    break;
                }
                left = onSession(new Callable<String>() {
                    @Override
                    public String call() {
                        if (cancelledIds.contains(command.id)) return "cancelled";
                        if (resolvedIds.contains(command.id)) return "resolved";
                        if (t.stopRequested || t.closedAll) return "stopped";
                        return null;
                    }
                });
                if (left != null) break;
                if (clock.elapsedMs() >= command.deadlineMs()) {
                    left = "deadline";
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            left = "interrupted";
        }
        final boolean answered = gotAnswer;
        final String why = left;
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                t.waitingConsent = false;
                group.tasksWaiting.remove(t);
                group.waiters--;
                if (!answered && group.waiters <= 0 && group.answer == null) {
                    // The last waiter went (its deadline, cancel or Stop): the alert goes, answered as Cancel.
                    if (group.prompt != null) group.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                if (group.waiters <= 0 && consents.get(group.bot) == group) consents.remove(group.bot);
                if (answered && consents.get(group.bot) == group) {
                    // Answered: later commands of the bot ask a new question, if they need one at all.
                    consents.remove(group.bot);
                }
                note("consent " + (answered ? (group.answer != null ? group.answer.name().toLowerCase() : "?") : "left (" + why + ")") + " for " + command.botUsername + " (" + t.key + ")");
            }
        });
        if (answered) {
            return group.answer != null ? group.answer : AgentHost.ConsentAnswer.DENY;
        }
        if ("deadline".equals(why)) unanswered[0] = true;
        return AgentHost.ConsentAnswer.DENY;
    }

    /**
     * Waits for the code card's turn (one at a time; the others queue, each with its own deadline); false when the
     * command's deadline, a cancel or its task's Stop came first. Runner thread.
     */
    private boolean evalTurn(final AgentCommand command, final Task t) {
        try {
            while (!evalTurns.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                if (clock.elapsedMs() >= command.deadlineMs()) return false;
                boolean gone = onSession(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return cancelledIds.contains(command.id) || resolvedIds.contains(command.id) || t.stopRequested || t.closedAll;
                    }
                });
                if (gone) return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** One command per page: the shared surface (a bot's app, the visible browser with offscreen off) is taken in turn. */
    private AgentResult withPageLock(String page, Callable<AgentResult> body) {
        ReentrantLock lock;
        synchronized (pageLocks) {
            lock = pageLocks.get(page);
            if (lock == null) {
                lock = new ReentrantLock(true);
                pageLocks.put(page, lock);
            }
        }
        lock.lock();
        try {
            return body.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@code POST /v2/handovers/{id}/end}, again while the network fails (for up to ten minutes). {@code declined} that
     * a plugin before 0.8.2 refuses (400 bad_request) is posted again once as {@code done} (review Important 8: only a
     * 400; a 401, 403 or 404 never becomes done).
     */
    private void endPersonWait(final CommandStore.PersonWait wait, final String state) {
        endPersonWait(wait, state, null);
    }

    /** {@code auto} (cloud-first): the hand-over ended without the person's tap ({@code done_url}, {@code agent}). */
    private void endPersonWait(final CommandStore.PersonWait wait, final String state, final String auto) {
        endPersonWait(wait, state, auto, false);
    }

    private void endPersonWait(final CommandStore.PersonWait wait, final String state, final String auto, boolean localOnly) {
        JsonObject body = new JsonObject();
        body.addProperty("state", state);
        body.addProperty("kind", wait.kind);
        body.addProperty("device_id", store.deviceId);
        body.addProperty("bot_user_id", wait.bot);
        body.addProperty("channel_id", wait.channel);
        if (wait.bot != null && wait.task != null && wait.task.startsWith(wait.bot + "/")) {
            body.addProperty("task", wait.task.substring(wait.bot.length() + 1));
            if (localOnly) body.addProperty("local_only", true);
        }
        if (auto != null) body.addProperty("auto", auto);
        final byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        note("hand-over " + prefix(wait.id, 12) + " → " + state);
        final long started = clock.elapsedMs();
        handoverLane.execute(new Runnable() {
            long delay = timing.handoverFirstDelayMs;

            /** The end was sent (or given up): a wait still in the store (cloud-first's ending ones) leaves it. */
            void forget() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        store.removePersonWait(wait.id);
                    }
                });
            }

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
                                endPersonWait(wait, "done", auto);
                            }
                        });
                        return;
                    }
                }
                if (response != null && response.status < 500) {
                    forget();
                    return;
                }
                if (clock.elapsedMs() - started > timing.handoverEndForMs || stopped) {
                    if (!stopped) forget();
                    return;
                }
                long w = delay;
                delay = Math.min(delay * 2, timing.handoverMaxDelayMs);
                handoverLane.schedule(this, w, TimeUnit.MILLISECONDS);
            }
        });
    }

    /** The outcome's part about the widgets of an app_report (iOS {@code describeWidgets}). */
    static String describeWidgets(com.google.gson.JsonArray widgets) {
        return org.relaychat.agent.apps.WidgetReports.describe(widgets);
    }

    /** The plugin's take-over record id: {@code pc-} + 36 + {@code -} + 8 (its ids are at most 64, §8.9). */
    static String takeOverRecordId(String base, String bot) {
        return "pc-" + prefix(base, 36) + "-" + prefix(bot, 8);
    }

    // MARK: Stop (session thread through post)

    /**
     * Stop all (the list's footer, the notification's Stop, the debug remote's {@code stop-all}): today's Stop for every
     * task and bot. Every bot asks again (even if always allowed; {@code forget} also drops that). Waiting commands are
     * answered; hand-overs end {@code stopped}; staged pages close, a watched one stays the person's.
     */
    public void stopAgent(final boolean forget) {
        post(new Runnable() {
            @Override
            public void run() {
                Set<String> bots = new HashSet<String>(allowedBots);
                for (Task t : tasks.values()) bots.add(t.botKey);
                bots.addAll(phoneAllowedBots);
                Permissions updated = permissions.copy();
                if (forget) {
                    updated.alwaysAllowed.removeAll(bots);
                    updated.askNextTime.removeAll(bots);
                    updated.phoneAlwaysAllowed.removeAll(bots);
                    updated.phoneAskNextTime.removeAll(bots);
                } else {
                    for (String bot : bots) {
                        if (updated.alwaysAllowed.contains(bot) && !updated.askNextTime.contains(bot)) updated.askNextTime.add(bot);
                        if (updated.phoneAlwaysAllowed.contains(bot) && !updated.phoneAskNextTime.contains(bot)) updated.phoneAskNextTime.add(bot);
                    }
                }
                savePermissions(updated);
                allowedBots.clear();
                askAgain.clear();
                evictionGrace.clear();
                evalGrants.clearAll();
                if (evalPrompt != null) {
                    evalPrompt.answer(AgentHost.EvalAnswer.DENY);
                }
                for (ConsentGroup g : new ArrayList<ConsentGroup>(consents.values())) {
                    if (g.prompt != null) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                for (PhoneConsent g : new ArrayList<PhoneConsent>(phoneConsents.values())) {
                    if (g.prompt != null) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                for (Map.Entry<String, PhoneRun> e : new ArrayList<Map.Entry<String, PhoneRun>>(phoneRuns.entrySet())) {
                    PhoneRun run = e.getValue();
                    if (run.handoverId != null) endPhoneHandover(e.getKey(), run, "stopped");
                    else awake.end(awakeAccount, e.getKey(), "phone_stop");
                }
                phoneRuns.clear();
                phoneAllowedBots.clear();
                for (Task t : new ArrayList<Task>(tasks.values())) t.stopHere("stop");
                updatePresence();
                note("stopped by the person (all tasks)" + (forget ? " (forget)" : ""));
            }
        });
    }

    /**
     * Stop one task (a row of the list, its bar, its request card; the debug remote's {@code stop task=}): its queue
     * and running command answer {@code stopped}, its hand-over ends {@code stopped}, its pages close (a watched page
     * stays the person's), its keep-awake goes. The bot is marked "ask before any new page" (its other tasks run on).
     * {@code forget}: "Stop all of <bot>'s tasks and forget". Any thread.
     */
    public void stopTask(final String key, final boolean forget) {
        post(new Runnable() {
            @Override
            public void run() {
                Task t = taskOrFront(key);
                if (t == null) {
                    note("stop: no task " + key);
                    return;
                }
                String bot = t.botKey;
                stopPhoneTask(key, bot, forget);
                if (forget) {
                    Permissions updated = permissions.copy();
                    updated.alwaysAllowed.remove(bot);
                    updated.askNextTime.remove(bot);
                    updated.phoneAlwaysAllowed.remove(bot);
                    updated.phoneAskNextTime.remove(bot);
                    savePermissions(updated);
                    phoneAllowedBots.remove(bot);
                    for (Task x : new ArrayList<Task>(tasks.values())) if (x.botKey.equals(bot)) x.stopHere("stop");
                    allowedBots.remove(bot);
                    askAgain.remove(bot);
                    evalGrants.clearBot(bot);
                    note("stopped all tasks of " + prefix(bot, 8) + " and forgot its permission");
                } else {
                    askAgain.add(bot);
                    // Persisted at once (not only with the bot's last task): a process death while its other tasks run
                    // would lose askAgain, and an always-allowed bot would open again without a card (review 5).
                    if (!permissions.askNextTime.contains(bot) || (phoneAllowedBots.contains(bot) && !permissions.phoneAskNextTime.contains(bot))) {
                        Permissions updated = permissions.copy();
                        updated.askNextTime.add(bot);
                        if (phoneAllowedBots.contains(bot)) updated.phoneAskNextTime.add(bot);
                        savePermissions(updated);
                    }
                    if (phoneAllowedBots.remove(bot)) note("phone permission of " + prefix(bot, 8) + " asks again");
                    t.stopHere("stop");
                    note("stopped " + t.key + "; its bot asks before any new page");
                    releaseBotIfIdle(bot, null);
                }
                for (ConsentGroup g : new ArrayList<ConsentGroup>(consents.values())) {
                    if (g.bot.equals(bot) && g.prompt != null && g.tasksWaiting.isEmpty()) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                updatePresence();
            }
        });
    }

    /** Session thread: the task's phone control stops with the task (its hand-over ends, its keep-awake ends). */
    private void stopPhoneTask(final String key, final String bot, final boolean forget) {
        PhoneRun run = phoneRuns.remove(key);
        if (run != null) {
            if (run.handoverId != null) endPhoneHandover(key, run, "stopped");
            else awake.end(awakeAccount, key, "phone_stop");
        }
        for (PhoneConsent g : new ArrayList<PhoneConsent>(phoneConsents.values())) {
            if (g.bot.equals(bot) && g.prompt != null && g.waiters <= 0) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
        }
    }

    /**
     * Every browser is gone (the activity was destroyed while the process lives, §8.4): the running commands fail at
     * their next page call, allowed bots and hand-overs end.
     */
    public void browsersGone(final String why) {
        post(new Runnable() {
            @Override
            public void run() {
                allowedBots.clear();
                askAgain.clear();
                evictionGrace.clear();
                evalGrants.clearAll();
                if (evalPrompt != null) {
                    evalPrompt.answer(AgentHost.EvalAnswer.DENY);
                }
                for (ConsentGroup g : new ArrayList<ConsentGroup>(consents.values())) {
                    if (g.prompt != null) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                for (PhoneConsent g : new ArrayList<PhoneConsent>(phoneConsents.values())) {
                    if (g.prompt != null) g.prompt.answer(AgentHost.ConsentAnswer.DENY);
                }
                for (Map.Entry<String, PhoneRun> e : new ArrayList<Map.Entry<String, PhoneRun>>(phoneRuns.entrySet())) {
                    if (e.getValue().handoverId != null) endPhoneHandover(e.getKey(), e.getValue(), "app_lost");
                }
                phoneRuns.clear();
                phoneAllowedBots.clear();
                for (Task t : new ArrayList<Task>(tasks.values())) t.browsersGone();
                awake.end(awakeAccount, "activity_destroyed");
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
        return page != null && taskOfPage(page) != null;
    }

    /** The task that drives or owns {@code page} now (the browsing context's attribution), or null. Any thread. */
    private Task taskOfPage(AgentHost.BrowserPage page) {
        if (page == null) return null;
        for (Task t : taskSnapshot) {
            AgentHost.BrowserPage p = t.drivingPage;
            if (p != null && p.equals(page)) return t;
            // Offscreen (review B1): the bot owns its agent page between commands too.
            AgentHost.BrowserPage o = t.ownedPage;
            if (o != null && o.equals(page)) return t;
        }
        return null;
    }

    /** The person has a task's page now (a hand-over or Take over). Any thread. */
    public boolean personHasPageNow() {
        for (Task t : taskSnapshot) if (t.personControl) return true;
        return false;
    }

    /** The person has {@code page}'s task now. Any thread. */
    public boolean personHasPageNow(AgentHost.BrowserPage page) {
        if (page == null) return personHasPageNow();
        for (Task t : taskSnapshot) {
            AgentHost.BrowserPage b = t.browser;
            if (b != null && b.equals(page)) return t.personControl;
        }
        return false;
    }

    // MARK: Offscreen (docs/relay/AGENT-OFFSCREEN.md)

    public boolean isOffscreen() {
        return offscreen;
    }

    // MARK: Presence: the pill, the task list, the request cards (§5, O2; parallel tasks)

    /** How long after its last command a run's pill reads idle (D10). */
    static final long PILL_IDLE_MS = 20_000;

    /**
     * Session thread: what the pill shows now, pushed to the host when it changed. One task: today's pill. Two or more:
     * the front task (the oldest request, else the one working most recently) with the others in {@code tasks} (the
     * stack and its count, the list). A task page the session drops shows "✓ <bot> finished" once when it was the last.
     */
    private void updatePresence() {
        checkAllowedBots();
        List<AgentHost.Presence> all = new ArrayList<AgentHost.Presence>();
        Task frontTask = null;
        for (Task t : tasks.values()) {
            AgentHost.Presence p = t.presence();
            if (p == null) continue;
            all.add(p);
        }
        addCloudPresence(all);
        AgentHost.Presence next = null;
        if (!all.isEmpty()) {
            frontTask = front();
            AgentHost.Presence head = null;
            if (frontTask != null) for (AgentHost.Presence p : all) if (p.key.equals(frontTask.key) && !p.cloud) head = p;
            if (head == null) for (AgentHost.Presence p : all) if (!p.cloud) head = p;
            if (head == null) head = all.get(all.size() - 1);
            List<AgentHost.Presence> ordered = new ArrayList<AgentHost.Presence>();
            ordered.add(head);
            for (AgentHost.Presence p : all) if (p != head) ordered.add(p);
            next = head;
            next.tasks = all.size() > 1 ? ordered : new ArrayList<AgentHost.Presence>();
        } else if (presence != null && !"done".equals(presence.state)) {
            next = new AgentHost.Presence("done", presence.botName, presence.host, "", null, false, false, false, presence.page);
            next.title = presence.title;
            next.lang = presence.lang;
            next.key = presence.key;
        }
        if (next != null && noticeText != null && clock.elapsedMs() < noticeUntil) {
            next.notice = noticeText;
        } else if (noticeText != null && clock.elapsedMs() >= noticeUntil) {
            noticeText = null;
        }
        if (next == null && noticeText != null) {
            // The eviction emptied the stage: the notice still shows (as a done pill with the line).
            next = new AgentHost.Presence("done", "Agent", "", "", null, false, false, false, null);
            next.lang = chromeLanguage();
            next.notice = noticeText;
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
            watchTask(null);
        }

        @Override
        public void takeOver() {
            takeOver((String) null);
        }

        @Override
        public void stop(boolean forget) {
            stopTask(null, forget);
        }

        @Override
        public void watch(String key) {
            watchTask(key);
        }

        @Override
        public void takeOver(String key) {
            // iOS review #8: Take over from the pill or a row watches first (the bar is on the watched page).
            if (watchTask(key)) AgentSession.this.takeOver(key);
        }

        @Override
        public void stop(String key, boolean forget) {
            stopTask(key, forget);
        }

        @Override
        public void stopAll() {
            stopAgent(false);
        }
    };

    /** The pill's tap and the notification's tap: the front task's page is shown (no reload). Not on the main thread. */
    public boolean watchAgentPage() {
        return watchTask(null);
    }

    /**
     * Watches the task {@code key} (null: the only or the front task). One page at a time: a page watched now goes back
     * to the stage first and settles (at most 1.5 s), then the other is shown. Not on the main thread.
     */
    public boolean watchTask(final String key) {
        final AgentHost.BrowserPage[] pages = onSession(new Callable<AgentHost.BrowserPage[]>() {
            @Override
            public AgentHost.BrowserPage[] call() {
                Task t = taskOrFront(key);
                AgentHost.BrowserPage page = t != null && offscreen && t.browser != null && t.browser.appId() == null ? t.browser : null;
                List<AgentHost.BrowserPage> others = new ArrayList<AgentHost.BrowserPage>();
                for (Task o : tasks.values()) {
                    if (o != t && o.browser != null && o.browser.appId() == null) others.add(o.browser);
                }
                AgentHost.BrowserPage[] out = new AgentHost.BrowserPage[others.size() + 1];
                out[0] = page;
                for (int i = 0; i < others.size(); i++) out[i + 1] = others.get(i);
                return out;
            }
        });
        AgentHost.BrowserPage page = pages[0];
        if (page == null) return false;
        if ("watched".equals(screens.placement(page))) return true;
        for (int i = 1; i < pages.length; i++) {
            AgentHost.BrowserPage other = pages[i];
            if ("watched".equals(screens.placement(other)) || screens.inTransit(other)) {
                if ("watched".equals(screens.placement(other))) screens.unwatch(other);
                long started = clock.elapsedMs();
                while ((screens.inTransit(other) || "watched".equals(screens.placement(other))) && clock.elapsedMs() - started < 1_500) {
                    sleep(50);
                }
            }
        }
        screens.watch(page);
        boolean watched = "watched".equals(screens.placement(page));
        noteFromOutside(watched ? "offscreen: watched " + (key != null ? key : "the front task") : "offscreen: watch failed (" + screens.placement(page) + ")");
        post(new Runnable() {
            @Override
            public void run() {
                updatePresence();
            }
        });
        return watched;
    }

    /** The front task's request card actions (Done, I can't, Stop); the bar's ⌄ is the host's. Not on the main thread. */
    public AgentHost.RequestActions requestActions() {
        return requestActions(null);
    }

    /** The request card actions of task {@code key} (the attention notification of that task). */
    public AgentHost.RequestActions requestActions(final String key) {
        return new AgentHost.RequestActions() {
            @Override
            public void done() {
                finishHandOver(key);
            }

            @Override
            public void cantDo() {
                declineHandOver(key);
            }

            @Override
            public void stop() {
                stopTask(key, false);
            }
        };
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

    // MARK: Person control by key (the list's rows, the debug remote)

    /** Take over the task {@code key} (null: the only or front task). */
    public boolean takeOver(final String key) {
        Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                return taskOrFront(key);
            }
        });
        return t != null && t.takeOver();
    }

    public boolean takeOver() {
        return takeOver((String) null);
    }

    public boolean decideCloudReturn(final String key, final boolean here) {
        return onSession(new Callable<Boolean>() {
            @Override public Boolean call() {
                Task t = tasks.get(key);
                return t != null && t.decideReturn(here);
            }
        });
    }

    public boolean giveBackPage(final String key) {
        Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                Task x = taskOrFront(key);
                if (key == null || key.isEmpty()) {
                    // Give back acts on the task the person has.
                    for (Task y : tasks.values()) if (y.takenOverSince >= 0) return y;
                }
                return x;
            }
        });
        return t != null && t.giveBackPage();
    }

    /**
     * Touch pauses the agent (docs/relay-browser-v2.md, D4): as if the person tapped the task's page (the debug remote,
     * the Lab). {@code key} null: the front task. True when it paused. Not on the main thread.
     */
    public boolean pauseByTouch(final String key) {
        Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                return taskOrFront(key);
            }
        });
        return t != null && t.pauseByTouch();
    }

    /**
     * Close ≠ stop (docs/relay-browser-v2.md, review 14): the live task on {@code page} (a command runs, waits, or ended
     * within the keep-awake gap, or the person has its page), as {task key, «bot · title», language code}; null when
     * none. Any thread (the session's snapshot of tasks, no session call).
     */
    public String[] liveTaskOn(AgentHost.BrowserPage page) {
        if (page == null) return null;
        for (Task t : taskSnapshot) {
            AgentHost.BrowserPage b = t.browser;
            if (b == null || !b.equals(page)) continue;
            boolean live = t.drivingPage != null || t.personControl || t.liveSince();
            if (!live) continue;
            String bot = t.botName != null && !t.botName.isEmpty() ? t.botName : "Agent";
            return new String[]{t.key, bot + (t.title.isEmpty() ? "" : " · " + t.title), t.language().code};
        }
        return null;
    }

    /**
     * The start page's «Сейчас идёт» (docs/relay-browser-v2.md, 1.7): every live task of the account with a page, in
     * the chrome's language. Any thread.
     */
    public List<StartPageModel.LiveTask> startPageTasks() {
        List<StartPageModel.LiveTask> out = new ArrayList<StartPageModel.LiveTask>();
        for (Task t : taskSnapshot) {
            if (t.browser == null || !(t.drivingPage != null || t.personControl || t.liveSince())) continue;
            String state = t.handOverIdNow != null ? StartPageModel.LiveTask.NEEDS_YOU
                    : t.personControl ? StartPageModel.LiveTask.PERSON_HAS_PAGE
                    : t.drivingPage != null ? StartPageModel.LiveTask.WORKING : StartPageModel.LiveTask.WAITING;
            String line = t.handOverIdNow != null ? t.handOverLine : t.lastStepNow;
            out.add(new StartPageModel.LiveTask(t.key, t.botName != null && !t.botName.isEmpty() ? t.botName : "Agent", t.title, t.pageUrlCached != null ? AgentStepPhrase.siteOf(t.pageUrlCached) : "", state, line));
        }
        return out;
    }

    public boolean giveBackPage() {
        return giveBackPage(null);
    }

    public boolean finishHandOver(final String key) {
        Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                if (key == null || key.isEmpty()) {
                    // Done acts on the oldest hand-over (the front card), never on a task without one.
                    Task best = null;
                    for (Task y : tasks.values()) if (y.handOverId != null && (best == null || y.handOverSince < best.handOverSince)) best = y;
                    return best;
                }
                return taskOrFront(key);
            }
        });
        if (t != null && t.handOverId != null && t.finishHandOver()) return true;
        return finishPhoneHandOver(key);
    }

    public boolean finishHandOver() {
        return finishHandOver(null);
    }

    public boolean declineHandOver(final String key) {
        Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                if (key == null || key.isEmpty()) {
                    Task best = null;
                    for (Task y : tasks.values()) if (y.handOverId != null && (best == null || y.handOverSince < best.handOverSince)) best = y;
                    return best;
                }
                return taskOrFront(key);
            }
        });
        if (t != null && t.handOverId != null && t.declineHandOver()) return true;
        return declinePhoneHandOver(key);
    }

    public boolean declineHandOver() {
        return declineHandOver(null);
    }

    /** The debug remote's {@code max-pages n=} (0: the built-in {@link #MAX_LIVE_PAGES}). Any thread. */
    public int setMaxLivePages(int n) {
        maxPagesOverride = Math.max(0, n);
        noteFromOutside("debug: max live pages " + (n > 0 ? n : MAX_LIVE_PAGES + " (default)"));
        return n > 0 ? n : MAX_LIVE_PAGES;
    }

    /** The debug remote's {@code evictable-after s=}: a live page is evictable this soon after its last command. */
    public void debugEvictableAfterMs(final long ms) {
        post(new Runnable() {
            @Override
            public void run() {
                timing.evictableAfterMs = ms;
                note("debug: evictable after " + ms + " ms");
            }
        });
    }

    /** The task list as the host shows it: {@code task-list on=1}. Any thread. */
    public void showTaskList(boolean on) {
        ui.taskList(on);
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
    /** The debug remote's simulated run is a task of its own (a bot that does not exist: nothing is posted). */
    public static final String SIM_KEY = "sim-bot/";
    private AgentHost.ConsentPrompt simConsent;
    private AgentHost.EvalPrompt simEval;

    /**
     * The debug remote's {@code sim}: drives the presence and the keep-awake without a bot (no plugin request is made):
     * {@code run} (the agent page at {@code url} becomes a bot's run, a command starts), {@code command} (another
     * command starts), {@code result} (the command's result), {@code hand-over} ({@code message}, {@code declinable},
     * {@code ringTop}), {@code consent-card} (the permission alert) and {@code eval-card} (the code card), answered by
     * the person's taps (the answer is in the events). Done / I can't / Stop go through the normal paths. Not on the
     * main thread.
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
                        AgentHost.ConsentPrompt p = ui.askConsent(bot, url != null ? Executor.uriHost(url) : "shop.example", AgentLanguage.EN, new AgentHost.ConsentListener() {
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
            AgentHost.BrowserPage page = screens.agentPage(SIM_KEY);
            if (page == null) page = screens.openAgentPage(SIM_KEY, url != null ? url : "https://duckduckgo.com/");
            if (page == null) return "no agent page";
            final AgentHost.BrowserPage p = page;
            final String h = url != null ? Executor.siteLabel(url) : null;
            return onSession(new Callable<String>() {
                @Override
                public String call() {
                    AgentCommand sim = new AgentCommand("sim-" + UUID.randomUUID(), "open", new JsonObject(), "sim-bot", "sim-bot",
                            botName != null ? botName : "Gepetto", "sim-channel", clock.elapsedMs() + 120_000, 2, null);
                    Task t = task(sim);
                    if (t.browser != null && !p.equals(t.browser)) t.removeBar();
                    t.browser = p;
                    t.activeBot = sim;
                    allowedBots.add(sim.botUserId);
                    if (h != null) t.agentHost = h;
                    t.lastDriveAt = clock.elapsedMs();
                    awake.commandStarted(awakeAccount, t.key, sim.botUserId, sim.botName(), t.title, t.agentHost, sim.deadlineMs());
                    t.executing = true;
                    t.barActivity = "Simulated command";
                    t.showBar();
                    t.refreshDriving();
                    updatePresence();
                    note("sim run: " + sim.botName() + " on " + t.agentHost);
                    return "working";
                }
            });
        }
        String r = onSession(new Callable<String>() {
            @Override
            public String call() {
                Task t = tasks.get(SIM_KEY);
                if (t == null) t = front();
                if (t == null || t.activeBot == null || t.browser == null) return "no run (sim run first)";
                return t.simulate(what, message, declinable, ringTop);
            }
        });
        if ("close".equals(what) || "error".equals(what)) {
            Task t = onSession(new Callable<Task>() {
                @Override
                public Task call() {
                    Task x = tasks.get(SIM_KEY);
                    return x != null ? x : front();
                }
            });
            if (t != null) t.closeBrowser(false);
            return awake.state(awakeAccount).name();
        }
        return r;
    }

    private void consentPromptSim(final AgentHost.ConsentPrompt p, CountDownLatch latch) {
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                simConsent = p;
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
                if (simConsent == p) simConsent = null;
            }
        });
    }

    private void evalPromptSim(final AgentHost.EvalPrompt p, CountDownLatch latch) {
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                simEval = p;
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
                if (simEval == p) simEval = null;
            }
        });
    }

    /** Turns offscreen on or off (the debug switch; on by default since O4). Off releases the agent pages the session holds. */
    public void setOffscreen(final boolean on) {
        offscreen = on;
        appStore.put("agent_offscreen", on ? "1" : "0");
        post(new Runnable() {
            @Override
            public void run() {
                note("offscreen " + (on ? "on" : "off"));
                if (!on) awake.end(awakeAccount, "offscreen_off");
                for (Task t : new ArrayList<Task>(tasks.values())) {
                    AgentHost.BrowserPage p = t.browser;
                    if (!on && p != null && p.appId() == null && screens.placement(p) != null) {
                        t.removeBar();
                        t.removeCover();
                        t.browser = null;
                        screens.releaseAgentPage(p);
                    }
                    t.refreshDriving();
                    t.dropIfEmpty();
                }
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
        pageDialog(null, text);
    }

    /** As {@link #pageDialog(String)} for the page that raised it: its task's next result tells it. Any thread. */
    public void pageDialog(final AgentHost.BrowserPage page, final String text) {
        post(new Runnable() {
            @Override
            public void run() {
                Task t = null;
                if (page != null) for (Task x : tasks.values()) if (page.equals(x.browser)) t = x;
                if (t == null) t = front();
                if (t == null) return;
                t.pageDialogs.add(text);
                while (t.pageDialogs.size() > 20) t.pageDialogs.remove(0);
                note("page dialog (" + t.key + "): " + text);
            }
        });
    }

    /** The front task's page, for the host (debug state). Any thread but the session's own. */
    public AgentHost.BrowserPage currentPage() {
        return onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                Task t = front();
                return t != null ? t.browser : null;
            }
        });
    }

    /** The task pages of the account (debug state, the host's checks). */
    public List<AgentHost.BrowserPage> taskPages() {
        List<AgentHost.BrowserPage> out = new ArrayList<AgentHost.BrowserPage>();
        for (Task t : taskSnapshot) {
            AgentHost.BrowserPage b = t.browser;
            if (b != null) out.add(b);
        }
        return out;
    }

    /** The name of the bot driving the front task now (with {@link #isBotDriving}), else "Agent". Any thread. */
    public String drivingBotName() {
        for (Task t : taskSnapshot) {
            String b = t.drivingBot;
            if (b != null) return b;
        }
        return "Agent";
    }

    /** The name of the bot whose task drives or owns {@code page}, else "Agent". Any thread. */
    public String drivingBotName(AgentHost.BrowserPage page) {
        Task t = taskOfPage(page);
        String b = t != null ? t.drivingBot : null;
        return b != null ? b : "Agent";
    }

    /** The title of the task that drives or owns {@code page} ("" when none or untitled). Any thread. */
    public String drivingTaskTitle(AgentHost.BrowserPage page) {
        Task t = taskOfPage(page);
        return t != null ? t.title : "";
    }

    /** The channel of the commands of the task that drives or owns {@code page} ("" when none). Any thread. */
    public String drivingTaskChannel(AgentHost.BrowserPage page) {
        Task t = taskOfPage(page);
        return t != null ? t.channelId : "";
    }

    /**
     * The task {@code key}'s labels for the browsing context: {bot name, title, channel}, or null without a record. Any
     * thread (an agent page loads before the session holds it: its visits are still the task's).
     */
    public String[] taskLabels(String key) {
        for (Task t : taskSnapshot) {
            if (t.key.equals(key)) {
                String name = !t.botName.isEmpty() ? t.botName : t.activeBot != null ? t.activeBot.botName() : "Agent";
                return new String[]{name, t.title, t.channelId};
            }
        }
        return null;
    }

    /** The bot user id of the task that drives or owns {@code page}, or null. Any thread. */
    public String drivingBotUserId(AgentHost.BrowserPage page) {
        Task t = taskOfPage(page);
        return t != null ? t.botKey : null;
    }

    // MARK: Sign-in popups (docs/relay/AGENT-BROWSER.md §4.9, §15)

    /**
     * A page opened a window over {@code opener} (a sign-in popup). When a task acts on the opener, the popup is its
     * page now: the bar goes to it. Any thread.
     */
    public void popupOpened(final AgentHost.BrowserPage popup, final AgentHost.BrowserPage opener) {
        post(new Runnable() {
            @Override
            public void run() {
                for (Task t : tasks.values()) {
                    if (opener.equals(t.browser)) {
                        t.moveTo(popup, "popup: a window opened over the bot's browser; it is the top page (" + t.key + ")");
                        return;
                    }
                }
                note("popup: a window opened over a browser the session does not drive");
            }
        });
    }

    /** A popup closed: the task that acted on it is back on its opener. Any thread. */
    public void popupClosed(final AgentHost.BrowserPage popup) {
        post(new Runnable() {
            @Override
            public void run() {
                for (Task t : tasks.values()) {
                    if (popup.equals(t.browser)) t.liveBrowser();
                }
            }
        });
    }

    /** The person minimized the browser while a bot drove it: its next commands leave it minimized. */
    public void personMinimized(final AgentHost.BrowserPage page) {
        post(new Runnable() {
            @Override
            public void run() {
                for (Task t : tasks.values()) {
                    if (page.equals(t.browser) && t.lastDriveAt >= 0 && clock.elapsedMs() - t.lastDriveAt < timing.personMinimizedGapMs) {
                        t.personMinimized = page;
                        note("browser: the person minimized it while the bot drove; kept minimized");
                    }
                }
            }
        });
    }

    /** The person brought {@code page} back on top: a later minimize starts over. */
    public void personMaximized(final AgentHost.BrowserPage page) {
        post(new Runnable() {
            @Override
            public void run() {
                for (Task t : tasks.values()) {
                    if (page.equals(t.personMinimized)) {
                        t.personMinimized = null;
                        note("browser: the person brought it back");
                    }
                }
            }
        });
    }

    /** The person wrote to a bot in its DM: a page they put away during the last task comes back for the next one. */
    public void personSentRequest() {
        post(new Runnable() {
            @Override
            public void run() {
                for (Task t : tasks.values()) {
                    if (t.personMinimized != null) {
                        t.personMinimized = null;
                        note("browser: a new request from the person; a minimized browser comes back for it");
                    }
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
        for (Task t : tasks.values()) t.updateBar();
        // Always Allow / a fresh consent changes the cloud's allowed_bots list at once: the plugin settles its
        // ask-next marks for the bots the phone now allows (no consent card on the next page after Always Allow).
        checkAllowedBots();
    }

    // MARK: Answers from outside the sheets (debug remote)

    /** Answers the permission alert as its buttons do; false when none is asked. Any thread except the session's own wait. */
    public boolean answerConsent(final AgentHost.ConsentAnswer answer) {
        AgentHost.ConsentPrompt prompt = onSession(new Callable<AgentHost.ConsentPrompt>() {
            @Override
            public AgentHost.ConsentPrompt call() {
                // The alert on screen, else the oldest question waiting.
                AgentHost.ConsentPrompt first = null;
                for (ConsentGroup g : consents.values()) {
                    if (g.prompt == null || g.answer != null) continue;
                    if (g.prompt.shown()) return g.prompt;
                    if (first == null) first = g.prompt;
                }
                return first != null ? first : simConsent;
            }
        });
        if (prompt == null) {
            return false;
        }
        prompt.answer(answer);
        return true;
    }

    /** Answers the code sheet up now as its buttons do; false when none is up. */
    public boolean answerEval(final AgentHost.EvalAnswer answer) {
        AgentHost.EvalPrompt prompt = onSession(new Callable<AgentHost.EvalPrompt>() {
            @Override
            public AgentHost.EvalPrompt call() {
                return evalPrompt != null ? evalPrompt : simEval;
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
        final Task[] fr = {null};
        final List<Task> all = onSession(new Callable<List<Task>>() {
            @Override
            public List<Task> call() {
                fr[0] = front();
                return new ArrayList<Task>(tasks.values());
            }
        });
        final Task f = fr[0];
        final AgentHost.BrowserPage page = f != null ? f.browser : null;
        // Placement and the page's address per task, read off the session thread (the host's main thread).
        final Map<Task, String[]> pageInfo = new HashMap<Task, String[]>();
        for (Task t : all) {
            AgentHost.BrowserPage b = t.browser;
            String pl = b != null ? screens.placement(b) : null;
            String u = t.pageUrl();
            pageInfo.put(t, new String[]{pl != null ? pl : "", u != null ? u : ""});
        }
        final String hosting = screens.hosting(page != null ? page : screens.topPage());
        final boolean onPopup = page != null && screens.openerOf(page) != null;
        final String placement = page != null ? screens.placement(page) : null;
        return onSession(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject s = new JsonObject();
                Task front = f != null && tasks.containsValue(f) ? f : front();
                s.add("allowedBots", array(allowedBots));
                s.add("alwaysAllowedBots", array(permissions != null ? permissions.alwaysAllowed : new ArrayList<String>()));
                s.add("askNextTime", array(permissions != null ? permissions.askNextTime : new ArrayList<String>()));
                s.addProperty("running", front != null && front.running != null);
                s.addProperty("runningAction", front != null && front.running != null ? front.running.action : "");
                s.addProperty("queued", front != null ? front.queue.size() : 0);
                AgentHost.ConsentPrompt cp = simConsent;
                for (ConsentGroup g : consents.values()) if (g.prompt != null && g.answer == null && (cp == null || !cp.shown())) cp = g.prompt;
                s.addProperty("consentVisible", cp != null);
                // The alert on screen (docs/relay-consent-alert.md): a question may wait while another bot's is up.
                s.addProperty("consentAlertShown", cp != null && cp.shown());
                if (cp != null) s.addProperty("consentPrompt", cp.debugText());
                s.addProperty("consentCards", consents.size());
                AgentHost.EvalPrompt ep = evalPrompt != null ? evalPrompt : simEval;
                s.addProperty("evalPromptVisible", ep != null);
                if (ep != null) s.addProperty("evalPrompt", ep.debugText());
                s.addProperty("evalWaiting", evalTurns.getQueueLength());
                JsonObject eval = evalGrants.debugState(allowedBots, permissions != null ? permissions : Permissions.empty());
                for (Map.Entry<String, com.google.gson.JsonElement> e : eval.entrySet()) s.add(e.getKey(), e.getValue());
                s.add("evalLog", evalLog.deepCopy());
                s.addProperty("coverVisible", front != null && front.coverUp);
                s.addProperty("codeLine", front != null && front.codeLine != null ? front.codeLine : "");
                s.addProperty("personMinimized", front != null && front.personMinimized != null);
                s.addProperty("handedOver", front != null && front.handOverId != null);
                s.addProperty("handOverId", front != null && front.handOverId != null ? front.handOverId : "");
                s.addProperty("takenOver", front != null && front.takenOverSince >= 0);
                s.addProperty("browserOpen", front != null && front.browser != null);
                s.addProperty("browserApp", front != null && front.browser != null && front.browser.appId() != null ? front.browser.appId() : "");
                s.addProperty("runningOnOwnApp", front != null && front.runningOnOwnApp);
                s.addProperty("hosting", hosting);
                s.addProperty("browserIsPopup", onPopup);
                s.addProperty("offscreen", offscreen);
                s.add("keepAwake", awake.debugState(awakeAccount));
                s.addProperty("maxLivePages", maxLivePages());
                s.addProperty("livePages", liveCount(null));
                s.addProperty("evictions", evictions);
                JsonArray ev = new JsonArray();
                for (Map.Entry<String, Evicted> e : evicted.entrySet()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("key", e.getKey());
                    o.addProperty("url", e.getValue().url);
                    o.addProperty("ageS", (clock.elapsedMs() - e.getValue().at) / 1000);
                    o.addProperty("reason", e.getValue().reason);
                    o.addProperty("told", e.getValue().told);
                    ev.add(o);
                }
                s.add("evicted", ev);
                s.add("askAgain", array(askAgain));
                JsonArray list = new JsonArray();
                for (Task t : tasks.values()) list.add(t.debugJson(pageInfo.get(t)));
                s.add("tasks", list);
                s.addProperty("frontTask", front != null ? front.key : "");
                s.addProperty("presence", presence != null ? presence.text() : "");
                s.addProperty("presenceState", presence != null ? presence.state : "");
                s.addProperty("requestCard", front != null && front.requestCard != null ? front.requestCard.text() : "");
                s.addProperty("handOverMessage", front != null && front.handOverMessage != null ? front.handOverMessage : "");
                s.addProperty("handOverDeclinable", front != null && front.handOverDeclinable);
                s.addProperty("claimsInFlight", claimsInFlight);
                s.add("debugFeatures", array(debugFeaturesCopy()));
                s.addProperty("placement", placement != null ? placement : "");
                s.addProperty("ownedByBot", front != null && front.ownedPage != null);
                s.add("pendingDialogs", array(front != null ? front.pageDialogs : new ArrayList<String>()));
                s.addProperty("deviceId", store.deviceId);
                JsonObject pending = new JsonObject();
                for (Map.Entry<String, String> e : store.phases().entrySet()) pending.addProperty(e.getKey(), e.getValue());
                s.add("pending", pending);
                JsonObject waits = new JsonObject();
                for (Map.Entry<String, String> e : store.personWaits().entrySet()) waits.addProperty(e.getKey(), e.getValue());
                s.add("personWaits", waits);
                s.add("cancelled", array(cancelledIds));
                JsonArray log = new JsonArray();
                for (JsonObject e : commandLog) log.add(e.deepCopy());
                s.add("commandLog", log);
                s.add("events", array(events));
                s.addProperty("appActive", app.isForeground());
                s.addProperty("selectedAccount", app.isSelectedAccount());
                s.addProperty("bar", front != null && front.barShown ? front.barState().text() : "");
                s.addProperty("pausedByTouch", front != null && front.pausedByTouch);
                s.addProperty("held", front != null ? front.held.size() : 0);
                s.addProperty("language", front != null ? front.language().code : chromeLanguage().code);
                s.addProperty("inputMode", inputMode.name().toLowerCase());
                s.addProperty("lastInput", front != null ? front.executor.lastInput : "");
                s.addProperty("seenIds", store.seenCount());
                return s;
            }
        });
    }

    public void setInputMode(Executor.InputMode mode) {
        inputMode = mode;
        for (Task t : taskSnapshot) t.executor.inputMode = mode;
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


    // MARK: Cloud hand-off (docs relay-cloud-handoff.md in the iOS repo, "The task on the phone while its page is in the cloud")

    /** The person's tasks the cloud holds, from the routes the host keeps (Relay: {@code RelayCloudHandoff}). */
    public interface CloudTasks {
        List<org.relaychat.agent.cloud.CloudRoutes.RemoteTask> remoteTasks();
    }

    private volatile CloudTasks cloudTasks;
    /** Task keys brought back from the cloud: they go on (as they did there) whatever their bot's permission now. */
    private final Set<String> cloudContinue = new HashSet<String>();
    /** Bots that had a task in the cloud at the last route change (their permission is re-checked when it ends). */
    private final Set<String> cloudBots = new HashSet<String>();

    public void setCloudTasks(CloudTasks c) {
        cloudTasks = c;
        cloudChanged();
    }

    private List<org.relaychat.agent.cloud.CloudRoutes.RemoteTask> remoteTasksNow() {
        CloudTasks c = cloudTasks;
        try {
            return c != null ? c.remoteTasks() : new ArrayList<org.relaychat.agent.cloud.CloudRoutes.RemoteTask>();
        } catch (RuntimeException e) {
            return new ArrayList<org.relaychat.agent.cloud.CloudRoutes.RemoteTask>();
        }
    }

    private boolean botInCloud(String bot) {
        for (org.relaychat.agent.cloud.CloudRoutes.RemoteTask t : remoteTasksNow()) if (t.bot.equals(bot)) return true;
        return false;
    }

    /**
     * The routes changed (any thread): the pill and the list follow, and a remote task counts as a live page for its
     * bot's permission (finding 6), also after a relaunch rebuilt it from the routes, unless the person stopped the bot.
     */
    public void cloudChanged() {
        post(new Runnable() {
            @Override
            public void run() {
                Set<String> now = new HashSet<String>();
                for (org.relaychat.agent.cloud.CloudRoutes.RemoteTask t : remoteTasksNow()) now.add(t.bot);
                // Never re-allow a bot because the plugin reports a remote task of it (the consent model): its tasks go on
                // (continue_tasks), new ones ask. A bot already allowed keeps the permission while a task of it is away.
                for (String bot : new ArrayList<String>(cloudBots)) {
                    if (!now.contains(bot)) releaseBotIfIdle(bot, null);
                }
                cloudBots.clear();
                cloudBots.addAll(now);
                updatePresence();
            }
        });
    }

    /** {@code GET /v2/cloud/routes}'s {@code ask_next}, and a remote task's Stop: the bot asks again before any new page. */
    public void cloudAskNext(final List<String> bots) {
        post(new Runnable() {
            @Override
            public void run() {
                for (String bot : bots) {
                    if (askAgain.add(bot)) note("ask next time: " + prefix(bot, 8) + " (stopped in the cloud)");
                }
                checkAllowedBots();
            }
        });
    }

    /** Session thread: the remote tasks' rows (a task brought back here already has its own row). */
    private void addCloudPresence(List<AgentHost.Presence> all) {
        for (org.relaychat.agent.cloud.CloudRoutes.RemoteTask t : remoteTasksNow()) {
            Task local = tasks.get(t.key);
            if (local != null && local.hasLivePage()) continue;
            boolean needs = t.handover != null;
            String message = needs ? (t.handover.message != null && !t.handover.message.isEmpty() ? AgentText.clean(t.handover.message, 200) : new AgentStrings(chromeLanguage()).needsYou()) : null;
            boolean forgettable = permissions != null && permissions.alwaysAllowed.contains(t.bot);
            AgentHost.Presence p = new AgentHost.Presence(needs ? "attention" : "idle", AgentText.clean(t.botName == null || t.botName.isEmpty() ? "Agent" : t.botName, 60),
                    t.site, "in the cloud", message, false, false, forgettable, null);
            p.key = t.key;
            p.title = t.title != null ? t.title : "";
            p.cloud = true;
            p.lang = chromeLanguage();
            all.add(p);
        }
    }

    /** What the session knows of a task page for the committable rule (CloudPolicy.PageFacts) and the commit. */
    public static final class CloudFacts {
        public String key;
        public String bot;
        public String botName;
        public String task;
        public String title;
        public String channel;
        public String url = "";
        public boolean livePage;
        public boolean personHasPage;
        public boolean questionUp;
        public boolean inTransit;
        public boolean popupStack;
        public boolean appPage;
        /** Committed already (fenced). */
        public boolean fenced;
        /** A command runs (or is queued) now. */
        public boolean busy;
        /** Since its last command ended (ms), -1 when none yet. */
        public long idleMs;
        /** The page (for the host's WebView lookups), or null. */
        public AgentHost.BrowserPage page;
        /** Cloud-first: the active hand-over's {@code done_url} (null: none, or no hand-over). */
        public String doneUrl;
        /** The page is going back to the cloud now (cloud-first). */
        public boolean returning;
        public boolean requiresLogin;
        public String returnWait;
    }

    /** The offscreen task pages now (any thread but the session's and the main one). */
    public List<CloudFacts> cloudFacts() {
        List<CloudFacts> out = onSession(new Callable<List<CloudFacts>>() {
            @Override
            public List<CloudFacts> call() {
                List<CloudFacts> list = new ArrayList<CloudFacts>();
                if (!offscreen) return list;
                long now = clock.elapsedMs();
                for (Task t : tasks.values()) {
                    if (t.browser == null) continue;
                    CloudFacts f = new CloudFacts();
                    f.key = t.key;
                    f.bot = t.botKey;
                    f.botName = t.activeBot != null ? t.activeBot.botName() : t.cloudBotName != null ? t.cloudBotName : t.botName;
                    f.task = t.taskId;
                    f.title = t.title;
                    f.channel = t.channelId;
                    f.url = t.pageUrlCached;
                    f.livePage = t.hasLivePage() && t.browser.isAlive();
                    f.appPage = t.browser.appId() != null;
                    f.personHasPage = t.handOverId != null || t.takenOverSince >= 0;
                    f.questionUp = t.waitingConsent || evalTask == t;
                    f.inTransit = screens.inTransit(t.browser);
                    f.popupStack = screens.openerOf(t.browser) != null;
                    f.fenced = t.cloudFenced;
                    f.busy = t.running != null || t.executing || !t.queue.isEmpty();
                    f.idleMs = t.lastActivity() < 0 ? -1 : now - t.lastActivity();
                    f.page = t.browser;
                    f.doneUrl = t.handOverId != null ? t.doneUrl : null;
                    f.returning = t.returningToCloud;
                    f.requiresLogin = "login_required".equals(t.cloudFallback);
                    f.returnWait = t.personReturnWait();
                    list.add(f);
                }
                return list;
            }
        });
        return out != null ? out : new ArrayList<CloudFacts>();
    }

    /** What a commit names besides its pages (docs relay-cloud-wire.md, {@code POST /v2/cloud/commit}). */
    public static final class CloudCommitParts {
        /** {id, phase}: commands still running at the commit (the plugin answers them app_backgrounded). */
        public final List<String[]> interrupted = new ArrayList<String[]>();
        /** Claimed by this device, not started: the plugin re-targets them. */
        public final List<String> released = new ArrayList<String>();
        /**
         * Task key → its eval grant at the commit (the wire's {@code sites[].tasks[].eval}): the same rule the device
         * uses to run the bot's code without asking, and the origins the person allowed the bot.
         */
        public final Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant> eval = new HashMap<String, org.relaychat.agent.cloud.CloudWire.EvalGrant>();
        /** The bots the device lets start new tasks without asking now (the wire's {@code allowed_bots}). */
        public List<String> allowedBots = new ArrayList<String>();
        /** Every live task key, here or in the cloud (the wire's {@code continue_tasks}). */
        public List<String> continueTasks = new ArrayList<String>();
    }

    /**
     * The commit landed ({@code landed}: the plugin answered for these tasks' sites, it re-targets their released
     * commands) or did not ({@code false}: no answer, refused): the released commands come back to the queue, seen
     * again, in their order, and the tasks take commands here. Any thread.
     */
    public void cloudCommitAnswered(final java.util.Collection<String> keys, final boolean landed) {
        post(new Runnable() {
            @Override
            public void run() {
                for (String key : keys) {
                    Task t = tasks.get(key);
                    if (t == null) continue;
                    List<AgentCommand> released = new ArrayList<AgentCommand>(t.cloudReleased);
                    t.cloudReleased.clear();
                    if (landed) continue;
                    t.cloudFenced = false;
                    for (int i = released.size() - 1; i >= 0; i--) {
                        AgentCommand c = released.get(i);
                        if (resolvedIds.contains(c.id)) continue;
                        store.markSeen(c.id);
                        store.setPhase(CommandStore.Phase.QUEUED, c);
                        t.queue.addFirst(c);
                    }
                    note("cloud: " + key + " not committed: " + released.size() + " released command(s) back in the queue");
                    t.runNext();
                    reclaimSkipped(t);
                }
                updatePresence();
            }
        });
    }

    /**
     * Session thread: the commands of a task that were not claimed while its commit was in flight, claimed now that the
     * site stays on the phone (a refused or failed commit): the plugin still offers them within their ack window.
     */
    private void reclaimSkipped(Task t) {
        if (t.cloudSkipped.isEmpty()) return;
        List<AgentCommand> skipped = new ArrayList<AgentCommand>(t.cloudSkipped);
        t.cloudSkipped.clear();
        for (final AgentCommand c : skipped) {
            if (resolvedIds.contains(c.id) || clock.elapsedMs() > c.deadlineMs() || !store.markSeen(c.id)) continue;
            note("cloud: " + t.key + " stays here: claiming " + shortId(c.id) + " after all");
            claimsInFlight++;
            try {
                ackLane.execute(new Runnable() {
                    @Override
                    public void run() {
                        claimAndQueue(c);
                    }
                });
            } catch (RuntimeException e) {
                claimsInFlight--;
            }
        }
    }

    /**
     * The route of a site turned phone for this device (a Bring back, a give-back): the task's record exists at once,
     * with its restore gate up, so a command arriving before its page and state are back waits for them (bounded),
     * instead of finding no page. Any thread.
     */
    public void cloudPrepare(final String bot, final String taskId, final String title, final String botName, final String channel) {
        post(new Runnable() {
            @Override
            public void run() {
                String key = bot + "/" + (taskId != null ? taskId : "");
                Task t = tasks.get(key);
                if (t == null) {
                    t = new Task(bot, taskId);
                    tasks.put(t.key, t);
                    refreshSnapshot();
                    note("task " + t.key + " made (coming back from the cloud)");
                }
                if (title != null && !title.isEmpty()) t.title = title;
                if (botName != null && !botName.isEmpty()) {
                    t.botName = botName;
                    t.cloudBotName = botName;
                }
                if (channel != null && !channel.isEmpty()) t.channelId = channel;
                if (t.browser == null) t.cloudRestoringUntil = clock.elapsedMs() + CLOUD_RESTORE_MAX_MS;
            }
        });
    }

    /** Whether the task has a live page here now (a pending take-back of a refused takeover keeps it). Any thread. */
    public boolean cloudHasLivePage(final String key) {
        Boolean b = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Task t = tasks.get(key);
                return t != null && t.browser != null && t.browser.isAlive() && t.browser.appId() == null;
            }
        });
        return b != null && b;
    }

    /** How long a page's commands wait for the cloud's state to be applied (Bring back). */
    public static final long CLOUD_RESTORE_MAX_MS = 60_000;

    /** The cloud's state is applied to the task's page ({@code on}) or done: its commands wait meanwhile, bounded. */
    public void cloudRestoring(final String key, final boolean on) {
        if (!on && Thread.currentThread() != sessionThread) {
            // The take-back loaded the page, not a command: its address (the task's site, CloudFacts.url) is read now, off
            // the session thread (the host's main thread answers), or the task has no site until its next command and a
            // takeover of the site would leave its phone page open.
            try {
                Task t0 = onSession(new Callable<Task>() {
                    @Override
                    public Task call() {
                        return tasks.get(key);
                    }
                });
                if (t0 != null) t0.pageUrl();
            } catch (RuntimeException ignore) {
            }
        }
        post(new Runnable() {
            @Override
            public void run() {
                Task t = tasks.get(key);
                if (t == null) return;
                t.cloudRestoringUntil = on ? clock.elapsedMs() + CLOUD_RESTORE_MAX_MS : -1;
                if (!on) {
                    t.runNext();
                    // A gate lifted on a task whose page was not brought back (it ended in the cloud, its page could not
                    // be made): nothing queued, no page, it goes.
                    if (t.browser == null) t.dropIfEmpty();
                }
            }
        });
    }

    /** The host's side of the allowed-bots set (sent to {@code PUT /v2/cloud/allowed-bots} when it changes). */
    public interface CloudAllowedBotsListener {
        /** {@code allowed_bots} and {@code continue_tasks} changed. */
        void allowedBotsChanged(List<String> bots, List<String> continueTasks);
    }

    private volatile CloudAllowedBotsListener allowedBotsListener;
    private List<String> lastAllowedBots;
    private List<String> lastContinueTasks;

    /**
     * The host's side of a task page the bot closes: called on the command's thread before the page closes and before the
     * close answers the bot (the cloud hand-off sends the page's last state there, bounded). Never for a frozen page.
     */
    public interface CloudPageClosing {
        void beforeClose(String key, AgentHost.BrowserPage page);
    }

    private volatile CloudPageClosing cloudPageClosing;

    public void setCloudPageClosing(CloudPageClosing c) {
        cloudPageClosing = c;
    }

    public void setCloudAllowedBotsListener(CloudAllowedBotsListener l) {
        allowedBotsListener = l;
        post(new Runnable() {
            @Override
            public void run() {
                lastAllowedBots = null;
                lastContinueTasks = null;
                checkAllowedBots();
            }
        });
    }

    /**
     * Session thread: {@code allowed_bots}, the bots that may start new tasks without asking (the consent model):
     * allowed this session or Always Allow, and not stopped (ask again) or ask-next. A bot's live tasks go on through
     * {@code continue_tasks} ({@link #cloudContinueTasksNow}) whatever its state: a per-task Stop ends only that task.
     */
    private List<String> cloudAllowedBotsNow() {
        java.util.TreeSet<String> out = new java.util.TreeSet<String>();
        Permissions p = permissions != null ? permissions : Permissions.empty();
        out.addAll(allowedBots);
        out.addAll(p.alwaysAllowed);
        out.removeAll(askAgain);
        out.removeAll(p.askNextTime);
        return new ArrayList<String>(out);
    }

    /** Session thread: {@code continue_tasks}: every live task key, on the phone or in the cloud. */
    private List<String> cloudContinueTasksNow() {
        java.util.TreeSet<String> out = new java.util.TreeSet<String>();
        for (Task t : tasks.values()) if (t.hasLivePage()) out.add(t.key);
        for (org.relaychat.agent.cloud.CloudRoutes.RemoteTask t : remoteTasksNow()) out.add(t.key);
        return new ArrayList<String>(out);
    }

    /** Session thread: tells the host when the set changed. */
    private void checkAllowedBots() {
        CloudAllowedBotsListener l = allowedBotsListener;
        if (l == null || permissions == null) return;
        List<String> now = cloudAllowedBotsNow();
        List<String> tasksNow = cloudContinueTasksNow();
        if (now.equals(lastAllowedBots) && tasksNow.equals(lastContinueTasks)) return;
        lastAllowedBots = now;
        lastContinueTasks = tasksNow;
        try {
            l.allowedBotsChanged(now, tasksNow);
        } catch (RuntimeException e) {
            note("allowed bots listener: " + e);
        }
    }

    /** Any thread: {@code continue_tasks} now. */
    public List<String> cloudContinueTasks() {
        List<String> out = onSession(new Callable<List<String>>() {
            @Override
            public List<String> call() {
                return cloudContinueTasksNow();
            }
        });
        return out != null ? out : new ArrayList<String>();
    }

    /**
     * Cloud-first's page report: the eval grant of each bot that may start tasks now ({@code allowed_bots}): trusted
     * (Always Allow for code) and the origins the person allowed it, the same values a commit's task {@code eval}
     * carries; only bots with something to grant. Any thread but the session's.
     */
    public Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant> cloudGrants() {
        Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant> out = onSession(new Callable<Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant>>() {
            @Override
            public Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant> call() {
                Map<String, org.relaychat.agent.cloud.CloudWire.EvalGrant> m = new java.util.TreeMap<String, org.relaychat.agent.cloud.CloudWire.EvalGrant>();
                if (permissions == null) return m;
                for (String bot : cloudAllowedBotsNow()) {
                    boolean trusted = EvalGrants.isTrusted(bot, allowedBots, effectivePermissions());
                    List<String> origins = evalGrants.sites(bot);
                    if (trusted || (origins != null && !origins.isEmpty())) {
                        m.put(bot, new org.relaychat.agent.cloud.CloudWire.EvalGrant(trusted, origins));
                    }
                }
                return m;
            }
        });
        return out != null ? out : new HashMap<String, org.relaychat.agent.cloud.CloudWire.EvalGrant>();
    }

    /** Any thread: the set now (the host's debug state). */
    public List<String> cloudAllowedBots() {
        List<String> out = onSession(new Callable<List<String>>() {
            @Override
            public List<String> call() {
                return cloudAllowedBotsNow();
            }
        });
        return out != null ? out : new ArrayList<String>();
    }

    /**
     * The commit of {@code keys} (finding 3): their pages are fenced (the host blocks their loads), queued commands are
     * released (no result here; their ids may come again), a running one is named interrupted. Any thread but the
     * session's.
     */
    public CloudCommitParts cloudCommit(final java.util.Collection<String> keys) {
        CloudCommitParts out = onSession(new Callable<CloudCommitParts>() {
            @Override
            public CloudCommitParts call() {
                CloudCommitParts parts = new CloudCommitParts();
                // Once, before anything changes: the consent state and every live task (they go on in the cloud).
                parts.allowedBots = cloudAllowedBotsNow();
                parts.continueTasks = cloudContinueTasksNow();
                for (String key : keys) {
                    Task t = tasks.get(key);
                    if (t == null) continue;
                    t.cloudFenced = true;
                    for (AgentCommand c : t.queue) {
                        parts.released.add(c.id);
                        store.clearPhase(c.id);
                        store.forgetSeen(c.id);
                        t.cloudReleased.add(c);
                    }
                    t.queue.clear();
                    if (t.running != null) parts.interrupted.add(new String[]{t.running.id, "executing"});
                    // Evaluated before anything changes (the bot still holds the page here).
                    parts.eval.put(key, new org.relaychat.agent.cloud.CloudWire.EvalGrant(
                            EvalGrants.isTrusted(t.botKey, allowedBots, effectivePermissions()), evalGrants.sites(t.botKey)));
                    note("cloud: " + key + " committed (" + parts.released.size() + " released, " + parts.interrupted.size() + " interrupted)");
                }
                updatePresence();
                return parts;
            }
        });
        return out != null ? out : new CloudCommitParts();
    }

    /** The commit did not land, or the phone kept the sites (un-fenced): their tasks take commands here again. */
    public void cloudUnfence(final java.util.Collection<String> keys) {
        post(new Runnable() {
            @Override
            public void run() {
                for (String key : keys) {
                    Task t = tasks.get(key);
                    if (t != null && t.cloudFenced) {
                        t.cloudFenced = false;
                        note("cloud: " + key + " un-fenced");
                    }
                    if (t != null) reclaimSkipped(t);
                }
            }
        });
    }

    /**
     * The cloud took the task's page over (its route went moving/cloud): the phone's stale copy closes quietly and frees
     * its cap slot; the task is a remote task now (its bot keeps the permission). Any thread.
     */
    public void cloudRelease(final String key) {
        post(new Runnable() {
            @Override
            public void run() {
                Task t = tasks.get(key);
                if (t == null || t.browser == null) return;
                note("cloud: " + key + " is in the cloud: its phone page closes");
                t.cloudFenced = false;
                t.cloudFallback = null; // it runs in the cloud again: no «на телефоне» note
                t.cloudSkipped.clear(); // the plugin re-targets them to the cloud
                List<AgentCommand> waiting = new ArrayList<AgentCommand>(t.queue);
                t.queue.clear();
                for (AgentCommand c : waiting) {
                    store.clearPhase(c.id);
                    store.forgetSeen(c.id);
                }
                t.closePage("cloud");
                updatePresence();
            }
        });
    }

    // MARK: Cloud-first (docs/relay-cloud-first.md in the iOS repo, plugin 0.22.0)

    /** Whether a page goes back to the cloud, and the return itself (Relay: {@code RelayCloudHandoff}). */
    public interface CloudReturn {
        /** Quick, any thread (the session's): the person's cloud browser runs cloud-first on this device. */
        boolean cloudFirst();

        /** Refresh after a new start if the route event has not arrived yet. Never blocks the session thread. */
        default void refreshAfterConsent() {}

        /**
         * Quick, the session thread: the page of {@code key} (last seen at {@code url}) goes back to the cloud now that the
         * person's part is over: cloud-first, a website page of a site neither kept on the phone nor refused lately, and
         * no other return running.
         */
        boolean shouldReturn(String key, String url);

        /** A person may explicitly retry a return. Automatic starts still respect refusal memory. */
        default boolean offersReturn(String key, String url) { return shouldReturn(key, url); }

        /**
         * Any thread (never blocks): the site of {@code key}'s page is committed to the cloud now ({@code immediate}):
         * fenced, its final delta sent (synced, up to 3 s), {@code POST /v2/cloud/commit} with {@code note} for the
         * agent; on success the toast ({@code byAgent}: the agent's take_back) in {@code lang}. {@code done} once, on any
         * thread, after the plugin answered.
         */
        void returnToCloud(String key, String note, boolean byAgent, AgentLanguage lang, ReturnOutcome done);
    }

    /** The return's outcome. */
    public interface ReturnOutcome {
        /** Only advances after the receiving worker confirmed those bytes. */
        default void progress(int percent) {}
        /** Committed: the page closes when the cloud has it. */
        int LANDED = 1;
        /** Not committed (refused, unreachable, no answer yet): the page goes on here, with the row's note. */
        int FAILED = 0;
        /** Nothing was tried (the site stays on the phone, no page): nothing changes. */
        int NOT_RETURNED = -1;

        /**
         * {@code why} (FAILED): the row's note code ({@code kept_on_phone}, {@code refused}, {@code cloud_full}; null:
         * cloud_unavailable). A commit that got no answer is not answered here until the routes settle it (the page stays
         * fenced and the hand-over open meanwhile).
         */
        void done(int outcome, String why);
    }

    /** Session-thread callback of a return (true: committed). */
    interface ReturnDone {
        void done(boolean landed);
    }

    private volatile CloudReturn cloudReturn;

    public void setCloudReturn(CloudReturn r) {
        cloudReturn = r;
    }

    /**
     * Session thread: the agent's {@code take_back} (plugin feature {@code cloud_take_back}): the page the person has
     * goes back to the cloud; answered once the commit is answered: {@code ok} with {@code moved_to: cloud}, else
     * {@code not_moved} (or {@code person_in_control} when the person took the page over themselves).
     */
    private void takeBack(final AgentCommand command) {
        final String key = command.taskKey();
        for (org.relaychat.agent.cloud.CloudRoutes.RemoteTask r : remoteTasksNow()) {
            if (!r.key.equals(key)) continue;
            AgentResult ok = AgentResult.ok("the page already runs in the person's cloud browser (" + r.site + ")");
            ok.extra.addProperty("moved_to", "cloud");
            ok.extra.addProperty("moved", false);
            deliver(ok, command);
            return;
        }
        final Task t = tasks.get(key);
        if (t == null || t.browser == null || !t.browser.isAlive()) {
            deliver(AgentResult.failure("not_moved", "this phone has no page of the task"), command);
            return;
        }
        CloudReturn cr = cloudReturn;
        if (cr == null || !cr.cloudFirst()) {
            deliver(AgentResult.failure("not_moved", "the person's cloud browser is off: the page stays on their phone"), command);
            return;
        }
        if (t.returnFailed || t.returningToCloud || (t.takenOverSince >= 0 && t.handOverId == null)) {
            deliver(AgentResult.failure("person_in_control", "the person took the page over themselves; wait for them to give it back"), command);
            return;
        }
        if (!t.shouldReturnNow()) {
            deliver(AgentResult.failure("not_moved", "this page stays on the person's phone (the site is kept there or refused the cloud)"), command);
            return;
        }
        final boolean[] answered = {false};
        ReturnDone answer = new ReturnDone() {
            @Override
            public void done(boolean landed) {
                if (answered[0]) return;
                answered[0] = true;
                if (landed) {
                    AgentResult ok = AgentResult.ok("the page went back to the person's cloud browser; read it again before acting");
                    ok.extra.addProperty("moved_to", "cloud");
                    ok.extra.addProperty("moved", true);
                    deliver(ok, command);
                } else {
                    deliver(AgentResult.failure("not_moved", "the cloud browser could not take the page just now; it stays with the person"), command);
                }
            }
        };
        note("cloud: take_back of " + key + (t.handOverId != null ? " (ends the hand-over)" : ""));
        if (t.handOverId != null) {
            t.endAuto = "agent";
            t.pendingTakeBack = answer;
            if (!t.finishHandOver()) {
                t.pendingTakeBack = null;
                t.endAuto = null;
                answer.done(false);
            }
        } else {
            t.startReturn(null, true, answer);
        }
    }

    /**
     * The page of {@code key} reached {@code url} after a finished main-frame load (the host's watch of a hand-over's
     * {@code done_url}): the hand-over ends for the person ({@code auto: done_url}) and the page returns. Any thread.
     */
    public void cloudDoneUrlReached(final String key, final String url) {
        post(new Runnable() {
            @Override
            public void run() {
                Task t = tasks.get(key);
                if (t == null || t.handOverId == null || t.doneUrl == null || !org.relaychat.agent.cloud.CloudDoneUrl.matches(t.doneUrl, url)) return;
                if (sameAddress(url, t.doneUrlFrom)) {
                    // The page the hand-over began on (the restore's own load): the person has not got anywhere yet.
                    note("cloud: done_url on " + key + ": the hand-over's own page, not an end");
                    return;
                }
                note("cloud: done_url reached on " + key);
                if (url != null) t.pageUrlCached = url;
                t.endAuto = "done_url";
                if (!t.finishHandOver()) t.endAuto = null;
            }
        });
    }

    static boolean sameAddress(String a, String b) {
        if (a == null || b == null) return false;
        String x = a.endsWith("/") ? a.substring(0, a.length() - 1) : a;
        String y = b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
        return x.equals(y);
    }

    /**
     * «Взять управление» on a task the cloud had, its page brought back here: the page in Take over, on screen (the
     * agent waits); «Вернуть» returns it. Not on the session or the main thread. True when the person has the page.
     */
    public boolean cloudTakeOver(final String key) {
        Boolean has = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Task t = tasks.get(key);
                return t != null && (t.handOverId != null || t.takenOverSince >= 0);
            }
        });
        if (has != null && has) {
            watchTask(key);
            return true;
        }
        if (!watchTask(key)) return false;
        // A page brought back from the cloud has run no command here yet: its bar (Take over's home) is not up. It goes
        // up now, with the bot's name from the route (CLOU-006).
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                Task t = taskOrFront(key);
                if (t != null && !t.barShown && t.browser != null && t.browser.isAlive()) t.showBar();
            }
        });
        return takeOver(key);
    }

    /** A remote task's Stop went to the plugin: the bot asks again before its next page (as a per-task Stop). */
    public void cloudStopped(final String bot) {
        cloudAskNext(java.util.Collections.singletonList(bot));
    }

    /**
     * A hand-over the bot made in the cloud, still open when the site came back (relay-cloud-wire.md, "What a device
     * reads on a route"): the request card on the restored page and the person-wait under the hand-over's id, exactly
     * as for a hand-over made on the phone: Done, I can't and Stop end it with {@code POST /v2/handovers/{id}/end}
     * (which also clears it from the route). Any thread but the session's. False when the task has no page here.
     */
    public boolean cloudHandOver(final String key, final String handoverId, final String botName, final String channel, final String message) {
        return cloudHandOver(key, handoverId, botName, channel, message, null);
    }

    /** As above, with the hand-over's {@code done_url} (cloud-first; null: none). */
    public boolean cloudHandOver(final String key, final String handoverId, final String botName, final String channel, final String message,
                                 final String doneUrl) {
        return cloudHandOver(key, handoverId, botName, channel, message, doneUrl, null);
    }

    /** As above; {@code restoredUrl}: the address the restore loaded (its own load never ends the hand-over). */
    public boolean cloudHandOver(final String key, final String handoverId, final String botName, final String channel, final String message,
                                 final String doneUrl, final String restoredUrl) {
        Boolean ok = onSession(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Task t = tasks.get(key);
                if (t == null || t.browser == null || handoverId == null || handoverId.isEmpty()) return false;
                if (t.handOverId != null) return handoverId.equals(t.handOverId);
                String name = botName != null && !botName.isEmpty() ? botName : !t.botName.isEmpty() ? t.botName : "Agent";
                String ch = channel != null && !channel.isEmpty() ? channel : t.channelId;
                // Plugin 0.16.0 knows "declined" (I can't), as every plugin since 0.8.2.
                t.startHandOver(handoverId, t.botKey, name, "handed the page over in the cloud", null, message, true, null);
                t.doneUrl = doneUrl != null && !doneUrl.trim().isEmpty() ? doneUrl.trim() : null;
                t.doneUrlFrom = restoredUrl != null ? restoredUrl : t.pageUrlCached;
                store.addPersonWait(new CommandStore.PersonWait(handoverId, "hand_over", t.botKey, ch, true, key));
                note("cloud: " + key + " handed over in the cloud: the request card on the restored page (" + prefix(handoverId, 12) + ")");
                return true;
            }
        });
        return ok != null && ok;
    }

    /**
     * Bring back (docs relay-cloud-handoff.md "Open → phone" step 3): the task's page is made on the stage at {@code url}
     * through the cap (evict an idle page, or wait as a new page does, at most 5 s), before its state is applied. The
     * caller's thread (never the main thread or the session's). Null when none could be made ({@code why[0]}: busy …).
     */
    public AgentHost.BrowserPage cloudAdopt(final String bot, final String taskId, final String title, final String botName, final String channel,
                                            final String url, final String[] why) {
        final Task t = onSession(new Callable<Task>() {
            @Override
            public Task call() {
                String key = bot + "/" + (taskId != null ? taskId : "");
                Task x = tasks.get(key);
                if (x == null) {
                    x = new Task(bot, taskId);
                    tasks.put(x.key, x);
                    refreshSnapshot();
                    note("task " + x.key + " made (brought back from the cloud)");
                }
                if (title != null && !title.isEmpty()) x.title = title;
                if (botName != null && !botName.isEmpty()) {
                    x.botName = botName;
                    x.cloudBotName = botName;
                }
                if (channel != null && !channel.isEmpty()) x.channelId = channel;
                x.cloudFenced = false;
                return x;
            }
        });
        if (t == null) {
            if (why != null) why[0] = "no session";
            return null;
        }
        AgentHost.BrowserPage existing = onSession(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                return t.browser != null && t.browser.isAlive() && t.browser.appId() == null ? t.browser : null;
            }
        });
        if (existing != null) return existing;
        final long deadline = clock.elapsedMs() + OVER_CAP_WAIT_MS;
        AgentResult capped;
        for (;;) {
            final boolean last = clock.elapsedMs() >= deadline;
            capped = onSession(new Callable<AgentResult>() {
                @Override
                public AgentResult call() {
                    return reserveSlot(t, true, last);
                }
            });
            if (capped != OVER_CAP_WAIT) break;
            sleep(50);
        }
        if (capped != null) {
            if (why != null) why[0] = capped.error + (capped.extra.has("reason") ? " (" + capped.extra.get("reason").getAsString() + ")" : "");
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    t.dropIfEmpty();
                }
            });
            return null;
        }
        final AgentHost.BrowserPage opened = screens.openAgentPage(t.key, url != null ? url : "about:blank");
        onSessionRun(new Runnable() {
            @Override
            public void run() {
                t.reserved = false;
                if (opened == null) {
                    t.dropIfEmpty();
                    return;
                }
                t.browser = opened;
                t.createdAt = clock.elapsedMs();
                t.lastCommandEndAt = clock.elapsedMs();
                // Its commands wait for the cloud's state (the host ends it with cloudRestoring(key, false)).
                t.cloudRestoringUntil = clock.elapsedMs() + CLOUD_RESTORE_MAX_MS;
                evicted.remove(t.key);
                // The task goes on here as it did in the cloud (continue_tasks); its bot is not re-allowed for new tasks
                // because of it. An Always Allow bot (the person's own standing choice) is allowed as on any page.
                cloudContinue.add(t.key);
                Permissions p = permissions != null ? permissions : Permissions.empty();
                if (p.alwaysAllowed.contains(bot) && !p.askNextTime.contains(bot) && !askAgain.contains(bot)) allowedBots.add(bot);
                note("cloud: " + t.key + " brought back to the stage");
                updatePresence();
            }
        });
        if (opened == null && why != null) why[0] = "no stage (no activity)";
        return opened;
    }

    // MARK: A task (parallel tasks; session-thread state unless marked volatile)

    /**
     * One bot's line of work (docs relay-agent-tasks.md "Terms"): key {@code <bot user id>/<task id>}, its queue run in
     * order on its own runner thread (tasks run concurrently), its page stack, executor (this is its host), bar, cover,
     * hand-over / Take over, request card, keep-awake run and idle timers. Everything a command, a page or the person's
     * control touches lives here; names on the bar, the card and the pill come from the task's bot.
     */
    final class Task implements ExecutorHost {
        final String key;
        final String botKey;
        final String taskId;
        /** The bot's latest title for the task ("" when none) and its display name. */
        volatile String title = "";
        volatile String botName = "";
        /** The channel of the task's latest command ({@code channel_pages} on close). */
        volatile String channelId = "";
        final Executor executor;
        private ExecutorService runner;

        final ArrayDeque<AgentCommand> queue = new ArrayDeque<AgentCommand>();
        AgentCommand running;
        boolean executing;
        boolean cancelStoppedRun;
        /** Per-task Stop while a command ran (it answers stopped), close {all} of the bot (no_browser closed). */
        volatile boolean stopRequested;
        volatile boolean closedAll;
        /** The page could not be made: the cap was reached meanwhile (the command answers busy). */
        boolean capBusy;
        /** Review p9: this over-cap page is evicted as soon as its running command ends (another bot waits for it). */
        boolean evictWhenDone;
        /** Why the cap answered busy (bot_limit or device_full). */
        String busyReason;
        /** A slot of the cap is held for this task's page (between the cap check and the page). */
        boolean reserved;
        long epoch;
        long createdAt = -1;
        /** The command waits on its bot's consent card. */
        boolean waitingConsent;
        /** Throttled while evictable on the stage (WebView paused, forceVisible off). */
        boolean throttled;
        /** Since when the person holds the task's page without watching it (-1: watched or not held). */
        long personHeldUnwatchedSince = -1;
        /** The page's address as last read (status and the debug state). */
        volatile String pageUrlCached = "";

        /** The task's page (written on the session thread; volatile for the host's checks on other threads). */
        volatile AgentHost.BrowserPage browser;
        /** The browser a bot's command acts on now (iOS isBotDriving), for the browsing context's feeds on the main thread. */
        volatile AgentHost.BrowserPage drivingPage;
        volatile String drivingBot;
        /** Offscreen: the agent page the task holds while the person does not have it (review B1). */
        volatile AgentHost.BrowserPage ownedPage;
        /** The person has the page (a hand-over or Take over), for the host's main-thread checks. */
        volatile boolean personControl;
        /** What a staged page presented and the host answered (§3.6); one-shot, in the next result's {@code dialogs}. */
        final List<String> pageDialogs = new ArrayList<String>();
        /** The bar's code line ("</> …"), recomputed after each command and when grants or permissions change. */
        String codeLine;
        boolean coverUp;
        AgentCommand activeBot;
        /**
         * The running command acts on its bot's own app (iOS {@code runningOnOwnApp}): no permission, eval without a
         * sheet ({@code approval: app}), no bar (the cover still shows), Stop does not interrupt it.
         */
        boolean runningOnOwnApp;
        String handOverId;
        String handOverBot;
        long handOverSince;
        /** Offscreen (§5.5, §9): the hand-over's cleaned message, whether I can't may end it, where its ring is. */
        String handOverMessage;
        boolean handOverDeclinable;
        Boolean handOverRingTop;
        String agentHost = "";
        AgentHost.RequestCard requestCard;
        long lastDriveAt = -1;
        /** When the last command finished (offscreen idle close). */
        volatile long lastCommandEndAt = -1;
        /** For other threads (the start page, close ≠ stop): the hand-over, its message, the last step. */
        volatile String handOverIdNow;
        volatile String handOverLine = "";
        volatile String lastStepNow = "";
        AgentHost.BrowserPage personMinimized;
        long takenOverSince = -1;
        String takeOverId;
        boolean takenOverDuringRun;
        int refusedWhilePersonHasPage;
        String giveBackNote;
        int giveBackSeconds;
        ScheduledFuture<?> personTimer;
        String barActivity = "";
        /** The current step's line with its icon («👆 Нажимаю «В корзину»»), "" between commands; the last one stays. */
        String stepLine = "";
        String lastStep = "";
        /** The task's language, latched from the first text of the conversation that tells it (D1, review 9). */
        volatile AgentLanguage language;
        /** The person's tap paused the agent (Take over by touch): commands are held, not refused (review 6). */
        boolean pausedByTouch;
        /** Commands held while paused by touch, each with its own timer (within its own deadline). */
        final List<AgentCommand> held = new ArrayList<AgentCommand>();
        final Map<String, ScheduledFuture<?>> heldTimers = new HashMap<String, ScheduledFuture<?>>();
        String barMode = "driving";
        String barReason;
        boolean barShown;
        /** Cloud hand-off: committed (fenced: its commands are the plugin's to hold), or adopted back from the cloud. */
        volatile boolean cloudFenced;
        /** The bot's name for a page brought back from the cloud before its first command here (the pill's line). */
        String cloudBotName;
        /** Commands released at the commit, kept until the plugin answered it (a failed commit puts them back). */
        final List<AgentCommand> cloudReleased = new ArrayList<AgentCommand>();
        /** Commands not claimed while the commit was in flight (fenced): claimed after all if the site stays here. */
        final List<AgentCommand> cloudSkipped = new ArrayList<AgentCommand>();
        /** The cloud's state is being applied to this page: its commands wait until then (bounded), -1 when not. */
        long cloudRestoringUntil = -1;
        // Cloud-first (docs/relay-cloud-first.md in the iOS repo).
        /** The hand-over's {@code done_url}: the page reaching it ends the hand-over for the person. */
        String doneUrl;
        /** The page's address when the hand-over began (a restore's own load): never a done_url match. */
        String doneUrlFrom;
        /** The page is going back to the cloud: no command runs here meanwhile (they go as released in the commit). */
        volatile boolean returningToCloud;
        Integer uploadPercent;
        // A failed return keeps the original person wait and the WebView, including after a redirect.
        boolean returnFailed;
        boolean returnExpected;
        boolean returnDeclined;
        private long returnAttempt;

        private String personReturnWait() {
            if (handOverId != null) return handOverId;
            return takeOverId == null ? null : takeOverRecordId(takeOverId, botKey);
        }
        /**
         * The ends of the person's time with the page wait for the return's commit (so the bot's next command is held for
         * the cloud, never run here).
         */
        boolean deferPersonWaits;
        final List<Object[]> deferredWaits = new ArrayList<Object[]>();
        /** The agent's take_back of this hand-over waits for the return's outcome. */
        ReturnDone pendingTakeBack;
        /** How the hand-over ended without the person's tap ({@code done_url}, {@code agent}), told to the plugin. */
        String endAuto;
        /** The plugin sent this task's command here only for the person's consent: after it, the page returns. */
        boolean returnAfterConsent;
        /** Only the cloud may post the result of an unopened command it accepted. */
        String yieldedOpenId;
        /** Why this task's page runs on the phone although the person's cloud browser is on (the row's second line). */
        volatile String cloudFallback;

        Task(String bot, String taskId) {
            this.botKey = bot;
            this.taskId = taskId != null ? taskId : "";
            this.key = bot + "/" + this.taskId;
            this.executor = new Executor(this, clock);
            this.executor.inputMode = inputMode;
        }

        private void runNext() {
            if (running != null || queue.isEmpty() || personHasPage() || returningToCloud) {
                return;
            }
            if (cloudRestoringUntil >= 0) {
                long left = cloudRestoringUntil - clock.elapsedMs();
                if (left > 0) {
                    // Bring back: the page gets the cloud's state first; its commands wait (at most CLOUD_RESTORE_MAX_MS).
                    try {
                        awakeTimer.schedule(new Runnable() {
                            @Override
                            public void run() {
                                post(new Runnable() {
                                    @Override
                                    public void run() {
                                        runNext();
                                    }
                                });
                            }
                        }, Math.min(left, 500), TimeUnit.MILLISECONDS);
                    } catch (RuntimeException ignore) {
                        // shut down
                    }
                    return;
                }
                cloudRestoringUntil = -1;
                note("cloud: " + key + " restore took too long: its commands run");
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
            stopRequested = false;
            closedAll = false;
            capBusy = false;
            epoch = ++epochCounter;
            logCommand(command, "start", null);
            runner().execute(new Runnable() {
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
            if (closedAll) {
                // close {all: true} of the bot ended this task's page while this ran (its epoch moved).
                result = closedResult();
            } else if (stopRequested && !"page_frozen".equals(result.error)) {
                // The person stopped this task while it ran: the bot hears stopped, its other tasks run on.
                result = AgentResult.failure("stopped", "the person stopped this task while it ran" + (result.ok ? " (" + result.outcome + ")" : ""));
            } else if (capBusy && "no_browser".equals(result.error)) {
                result = busyResult(busyReason != null ? busyReason : "device_full");
            }
            result = decorate(command, result);
            logCommand(command, "end", result);
            if (command.id.equals(yieldedOpenId)) {
                yieldedOpenId = null;
                store.clearPhase(command.id);
            } else if (!resolvedIds.contains(command.id) || cancelledIds.contains(command.id)) {
                deliver(result, command);
            } else {
                store.clearPhase(command.id);
            }
            running = null;
            reserved = false;
            stopRequested = false;
            closedAll = false;
            capBusy = false;
            lastCommandEndAt = clock.elapsedMs();
            // The page's address as of its last result: told as last_url when the page is lost (evicted, crashed).
            if (result.url != null && !result.url.isEmpty() && browser != null) pageUrlCached = result.url;
            else if (browser != null) pageUrl();
            // Keep-awake (§6.1): the gap counts from the last result; the page's own end releases at once.
            if ("page_frozen".equals(result.error) || "page_crashed".equals(result.error)) {
                awake.end(awakeAccount, key, result.error);
            } else if ("no_browser".equals(result.error) && browser == null) {
                awake.end(awakeAccount, key, "page_closed");
            } else if ("denied".equals(result.error) && !allowedBots.contains(command.botUserId)) {
                // Only this bot's own run ends (independent review: a second bot's denial ended the first bot's run).
                if (!awake.endIfBot(awakeAccount, key, command.botUserId, "denied")) awake.commandEnded(awakeAccount, key, agentHost);
            } else {
                awake.commandEnded(awakeAccount, key, agentHost);
            }
            if (evictWhenDone) {
                evictWhenDone = false;
                if (hasLivePage() && handOverId == null && takenOverSince < 0 && liveCount(botKey) > maxLivePages() - 1
                        && liveCount(null) >= maxLivePages()) {
                    note("over cap: " + key + " evicted after its command (another bot needs a page)");
                    evict(this);
                }
            }
            updatePresence();
            if (returnAfterConsent && result.ok && handOverId == null && takenOverSince < 0 && browser != null) {
                CloudReturn cr = cloudReturn;
                if (cr != null && cr.shouldReturn(key, pageUrlCached)) {
                    // Cloud-first: the person allowed the bot; its page goes to the cloud now (the rest runs there).
                    returnAfterConsent = false;
                    note("cloud: " + key + " returns to the cloud after the person's consent");
                    startReturn(null, false, null);
                }
            }
            runNext();
            dropIfEmpty();
        }

        // MARK: Cloud-first: the return (docs/relay-cloud-first.md in the iOS repo, "Return to the cloud")

        /** Whether the page goes back to the cloud now that the person's part is over (session thread). */
        boolean shouldReturnNow() {
            CloudReturn cr = cloudReturn;
            if (cr == null || returningToCloud || browser == null || browser.appId() != null || !cr.shouldReturn(key, pageUrlCached)) return false;
            return onlyPersonOnSite();
        }

        private boolean onlyPersonOnSite() {
            // One holder per site: while another live page of the site is the person's, this one stays too.
            String site = org.relaychat.agent.cloud.CloudSite.siteOfUrl(pageUrlCached);
            if (site == null) return true;
            for (Task o : tasks.values()) {
                if (o == this || o.browser == null || o.browser.appId() != null || (o.handOverId == null && o.takenOverSince < 0)) continue;
                if (site.equals(org.relaychat.agent.cloud.CloudSite.siteOfUrl(o.pageUrlCached))) return false;
            }
            return true;
        }

        /**
         * Session thread: the page's site goes back to the cloud now ({@code immediate}, with {@code note} for the agent's
         * first cloud result); {@code after} once the plugin answered (true: committed). Meanwhile no command runs here.
         * Not committed: the page goes on here, with the row's note.
         */
        void startReturn(String note, boolean byAgent, final ReturnDone after) {
            final CloudReturn cr = cloudReturn;
            if (cr == null) {
                if (after != null) after.done(false);
                runNext();
                return;
            }
            returningToCloud = true;
            uploadPercent = -1;
            updatePresence();
            final boolean[] once = {false};
            try {
                cr.returnToCloud(key, note, byAgent, language(), new ReturnOutcome() {
                    @Override
                    public void progress(int percent) {
                        post(() -> {
                            if (once[0] || !returningToCloud || percent < 0 || percent > 100
                                    || java.util.Objects.equals(uploadPercent, percent)) return;
                            uploadPercent = percent;
                            updateBar();
                        });
                    }

                    @Override
                    public void done(final int outcome, final String why) {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                if (once[0]) return;
                                once[0] = true;
                                uploadPercent = null;
                                returningToCloud = false;
                                if (outcome == ReturnOutcome.FAILED) cloudFallback = why != null ? why : "cloud_unavailable";
                                else if (outcome == ReturnOutcome.LANDED) cloudFallback = null;
                                note("cloud: " + key + " return: " + (outcome == ReturnOutcome.LANDED ? "committed" : outcome == ReturnOutcome.FAILED ? "cloud return failed" : "not returned"));
                                if (after != null) after.done(outcome == ReturnOutcome.LANDED);
                                if (outcome != ReturnOutcome.LANDED) runNext();
                                updatePresence();
                            }
                        });
                    }
                });
            } catch (RuntimeException e) {
                once[0] = true;
                uploadPercent = null;
                returningToCloud = false;
                note("cloud: " + key + " return failed: " + e);
                if (after != null) after.done(false);
                runNext();
            }
        }

        /**
         * Session thread, after the person's part (Готово, Не могу, Вернуть, done_url, the agent's take_back): the page
         * returns to the cloud and the hand-over's ends go to the plugin once the commit is answered; without cloud-first
         * they go at once and the queue runs here.
         */
        void finishPersonPart() {
            final List<Object[]> waits = new ArrayList<Object[]>(deferredWaits);
            deferredWaits.clear();
            final String auto = endAuto;
            endAuto = null;
            final ReturnDone pending = pendingTakeBack;
            pendingTakeBack = null;
            if (!shouldReturnNow()) {
                endDeferredWaits(waits, auto);
                if (pending != null) pending.done(false);
                runNext();
                return;
            }
            String note = giveBackNote != null ? prefix(giveBackNote, 400) : null;
            startReturn(note, "agent".equals(auto), new ReturnDone() {
                @Override
                public void done(boolean landed) {
                    // The cloud's first result says what the person did; the phone's own note would never be read.
                    if (landed) giveBackNote = null;
                    endDeferredWaits(waits, auto);
                    if (pending != null) pending.done(landed);
                }
            });
        }

        private void endDeferredWaits(List<Object[]> waits, String auto) {
            for (Object[] w : waits) endPersonWait((CommandStore.PersonWait) w[0], (String) w[1], auto);
        }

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
                // A bot's own app is one page for every task of the bot: they take turns on it (one command per page).
                return lockedForTask(new Callable<AgentResult>() {
                    @Override
                    public AgentResult call() {
                        return runAppCommand(command);
                    }
                });
            }
            if (command.action.equals("close") && Boolean.TRUE.equals(command.bool("all"))) {
                return onSession(new Callable<AgentResult>() {
                    @Override
                    public AgentResult call() {
                        return closeAllOf(command, Task.this);
                    }
                });
            }
            unthrottle();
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
                return lockedForTask(new Callable<AgentResult>() {
                    @Override
                    public AgentResult call() {
                        return execute(command);
                    }
                });
            }
            final boolean noPage = onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    // A sign-in popup that closed hands the browser back to its opener (§4.9): the same permission.
                    boolean had = browser != null;
                    liveBrowser();
                    if (browser == null) {
                        // The browser the person allowed was closed: ask again (unless the bot is always allowed).
                        if (had) pageLostByItself(Task.this);
                        pageGone();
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
            final boolean opens = command.action.equals("open") || command.action.equals("navigate");
            if (offscreen && opens && noPage) {
                // The cap, before the consent card (docs relay-agent-tasks.md "The cap and eviction"): busy at once when no
                // page could make room; an evictable page closes only where the page is made, after the person's Allow.
                AgentResult capped = onSession(new Callable<AgentResult>() {
                    @Override
                    public AgentResult call() {
                        return reserveSlot(Task.this, false);
                    }
                });
                if (capped != null) {
                    return capped;
                }
            }
            boolean allowed = onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    // A bot stopped on one of its tasks asks again before any new page (a new task name included).
                    return (allowedBots.contains(command.botUserId) || (cloudContinue.contains(key) && browser != null))
                            && !((askAgain.contains(command.botUserId)
                            || permissions.askNextTime.contains(command.botUserId)) && noPage && opens);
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
                        return !permissions.alwaysAllowed.contains(bot) || permissions.askNextTime.contains(bot) || askAgain.contains(bot);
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
                    final AgentHost.ConsentAnswer answer = askConsent(command, Task.this, unanswered);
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
                            return AgentResult.failure("denied", "nobody answered the permission question on the person's phone before the command's deadline, so "
                                    + command.botName() + " may not use their browser");
                        }
                        return AgentResult.failure("denied", "the person did not allow " + command.botName() + " to use their browser");
                    }
                    onSessionRun(new Runnable() {
                        @Override
                        public void run() {
                            askAgain.remove(bot);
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
            CloudReturn cr = cloudReturn;
            if (noPage && opensWebsite && "open".equals(command.action) && command.cloudFirst
                    && command.contractVersion >= 2 && command.features.contains("cloud_consent_start")
                    && cr != null && cr.cloudFirst()) {
                AgentResult result = startAfterConsent(command, cr);
                if (result != null) return result;
            }
            // Offscreen off: every task's target is the one visible browser, so tasks take turns there (one command per page).
            return offscreen ? execute(command) : lockedForTask(new Callable<AgentResult>() {
                @Override
                public AgentResult call() {
                    return execute(command);
                }
            });
        }

        private boolean canYieldOpen(final AgentCommand command) {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return running == command && !stopRequested && !closedAll && browser == null
                            && handOverId == null && takenOverSince < 0 && clock.elapsedMs() < command.deadlineMs()
                            && !cancelledIds.contains(command.id) && !resolvedIds.contains(command.id)
                            && allowedBots.contains(botKey) && !askAgain.contains(botKey);
                }
            });
        }

        /** Keep the permission dialog on the phone without loading a second copy of the URL. */
        private AgentResult startAfterConsent(final AgentCommand command, CloudReturn cr) {
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    returnAfterConsent = false;
                    checkAllowedBots();
                }
            });
            String path = "v2/commands/" + command.id + "/cloud-start?device_id=" + store.deviceId;
            boolean uncertain = false;
            for (int attempt = 0; attempt < 6; attempt++) {
                if (Thread.currentThread().isInterrupted() || !canYieldOpen(command)) {
                    return AgentResult.failure("cancelled", "the task changed before its first page opened");
                }
                PluginTransport.Response response = transport.request("POST", path, null, 4000);
                int status = response == null ? 503 : response.status;
                if (status == 204) {
                    onSessionRun(new Runnable() {
                        @Override
                        public void run() {
                            yieldedOpenId = command.id;
                        }
                    });
                    // The session grant ends with the last page. Allow the route
                    // to arrive before dropping this pageless local task.
                    if (!botInCloud(botKey)) {
                        cr.refreshAfterConsent();
                        for (int i = 0; i < 30 && !botInCloud(botKey) && !stopRequested; i++) sleep(100);
                    }
                    return AgentResult.ok("the cloud accepted the unopened command");
                }
                // Only a definitive refusal before the transfer permits local execution.
                if (status == 412 && !uncertain && canYieldOpen(command)) return null;
                if (status != 425) {
                    if (status < 500 || uncertain) break;
                    uncertain = true;
                }
                if (attempt < 5) sleep((attempt + 1) * 180L);
            }
            return AgentResult.failure("cloud_unavailable", "could not confirm the cloud start, so Relay did not open a second copy");
        }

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

        /** Runs an allowed command on the page (the executor), with the bar's state kept. */
        private AgentResult execute(final AgentCommand command) {
            AgentResult afterGesture = waitForPersonGesture(command);
            if (afterGesture != null) return afterGesture;
            // Keep-awake (§6.1): a run starts with the first command executed on the agent's page after consent. The host
            // for the notification: the address the command opens, else the page's (read here, off the session thread).
            String opens = command.string("url");
            String wantedHost = opens != null ? Executor.siteLabel(opens.contains("://") ? opens : "https://" + opens) : null;
            final String startHost = wantedHost != null ? wantedHost : agentHostNow();
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    if (offscreen && !runningOnOwnApp && handOverId == null) {
                        if (startHost != null && !startHost.isEmpty()) agentHost = startHost;
                        if (!command.taskTitle.isEmpty()) title = command.taskTitle;
                        awake.commandStarted(awakeAccount, key, command.botUserId, command.botName(), title, agentHost, command.deadlineMs());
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
                            CommandStore.PersonWait wait = new CommandStore.PersonWait(takeOverRecordId(takeOverId, command.botUserId), "take_over", command.botUserId, command.channelId, false, key);
                            store.addPersonWait(wait);
                            finalResult.extra.addProperty("handover_id", wait.id);
                            finalResult.extra.addProperty("handover_kind", wait.kind);
                        }
                    }
                    if (command.action.equals("close")) {
                        // The bot's permission lasts while any page of it lives (parallel tasks): only its last page ends it.
                        releaseBotIfIdle(command.botUserId, Task.this);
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

        /**
         * rc-3 BROW-073: the person's gesture first. While their finger is on this task's page (a drag of the browser
         * sheet or of the page) or the sheet settles, a command that moves the page waits ({@link PersonGestureWait}, at
         * most {@link Timing#personGestureMaxWaitMs} and never past the command's deadline); reads go at once. A touch on
         * the dock's ■ or ✋ is such a gesture too: what the person did meanwhile wins (review of dd4370d50). Null: run
         * the command; else its answer without acting (stopped, person_in_control, cancelled). Runner thread.
         */
        private AgentResult waitForPersonGesture(final AgentCommand command) {
            if (!PersonGestureWait.waits(command.action)) return null;
            final Object[] at = onSession(new Callable<Object[]>() {
                @Override
                public Object[] call() {
                    return new Object[]{browser, epoch};
                }
            });
            final AgentHost.BrowserPage page = (AgentHost.BrowserPage) at[0];
            final long mine = (Long) at[1];
            if (page == null) return null;
            final long now = clock.elapsedMs();
            final long left = command.deadlineMs() > 0 ? command.deadlineMs() - now - 1_000 : Long.MAX_VALUE;
            final long maxMs = Math.max(0, Math.min(timing.personGestureMaxWaitMs, left));
            final int[] polls = {0};
            long waited;
            boolean interrupted = false;
            try {
                waited = PersonGestureWait.await(new PersonGestureWait.Probe() {
                    @Override
                    public boolean gesture() {
                        return screens.personGesture(page);
                    }

                    @Override
                    public boolean interrupted() {
                        if (stopRequested || closedAll) return true;
                        // The session's own state and the page every 250 ms (isAlive asks the main thread).
                        if (++polls[0] % 5 != 0) return false;
                        boolean stop = onSession(new Callable<Boolean>() {
                            @Override
                            public Boolean call() {
                                return cancelledIds.contains(command.id) || epoch != mine || handOverId != null || takenOverSince >= 0;
                            }
                        });
                        return stop || !page.isAlive();
                    }
                }, clock, maxMs, PersonGestureWait.POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted = true;
                waited = -1;
            }
            if (waited == 0) return null;
            final long ms = waited;
            final boolean broken = interrupted;
            return onSession(new Callable<AgentResult>() {
                @Override
                public AgentResult call() {
                    if (ms > 0) note("task " + key + ": " + command.action + " waited " + ms + " ms for the person's gesture");
                    if (cancelledIds.contains(command.id)) {
                        return AgentResult.failure("cancelled", "the bot cancelled this command while it waited for the person's gesture");
                    }
                    if (stopRequested || closedAll || epoch != mine) {
                        return AgentResult.failure("stopped", "the person stopped this task while your command waited for their gesture");
                    }
                    if (personHasPage()) {
                        return personInControl(command);
                    }
                    if (broken) {
                        return AgentResult.failure("action_failed", "the device stopped while the command waited for the person's gesture");
                    }
                    return null;
                }
            });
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
                            ? evalGrants.barLine(activeBot.botUserId, url, allowedBots, effectivePermissions()) : null;
                    updateBar();
                    String h = url != null ? Executor.siteLabel(url) : null;
                    if (h != null && page != null && page.appId() == null) {
                        agentHost = h;
                        awake.hostChanged(awakeAccount, key, h);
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
            return url != null ? Executor.siteLabel(url) : null;
        }

        @Override
        public PageRuntime agentPage(boolean open, String url) {
            PageTarget target = pageForCommand(open, url);
            return target == null ? null : target.runtime;
        }

        @Override
        public PageTarget pageForCommand(boolean open, String url) {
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
                    return new PageTarget(runtime, false);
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
                    return new PageTarget(runtime, url != null);
                }
                sleep(50);
            }
            return new PageTarget(opened.runtime(), url != null);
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
            if (top != null && top.appId() != null && botKey.equals(top.appBotUserId())) {
                // The bot's own app on top (parallel tasks: never another bot's app; a task never acts on another's page).
                return top;
            }
            AgentHost.BrowserPage mine = screens.agentPage(key);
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
            if (p == null) p = screens.agentPage(key);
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
        private PageTarget offscreenPage(boolean open, String url) {
            AgentHost.BrowserPage page = offscreenTarget();
            if (page != null && url != null && page.appId() != null) {
                // A website never opens inside an app: the agent page (made if needed) takes the address.
                AgentHost.BrowserPage mine = screens.agentPage(key);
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
                    return new PageTarget(runtime, false);
                }
            }
            if (!open) {
                return null;
            }
            // The cap again where the page is made (another task may have taken the last slot meanwhile). An over-cap
            // page that is mid-command is evicted when its command ends: waited for here, at most 5 s (review p9).
            final long overCapDeadline = clock.elapsedMs() + OVER_CAP_WAIT_MS;
            AgentResult capped = null;
            for (;;) {
                final boolean last = clock.elapsedMs() >= overCapDeadline;
                capped = onSession(new Callable<AgentResult>() {
                    @Override
                    public AgentResult call() {
                        return reserveSlot(Task.this, true, last);
                    }
                });
                if (capped != OVER_CAP_WAIT) break;
                sleep(50);
            }
            if (capped != null) {
                onSessionRun(new Runnable() {
                    @Override
                    public void run() {
                        capBusy = true;
                    }
                });
                return null;
            }
            String target = url;
            if (target == null) {
                String live = screens.personLiveUrl();
                target = live != null && (live.startsWith("https://") || live.startsWith("http://")) ? live : "https://duckduckgo.com/";
            }
            final AgentHost.BrowserPage opened = screens.openAgentPage(key, target);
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
                    reserved = false;
                    createdAt = clock.elapsedMs();
                    evicted.remove(key);
                    note("offscreen: the agent page of " + key + " opened on the stage");
                    showBar();
                    updateCover();
                }
            });
            long started = clock.elapsedMs();
            while (clock.elapsedMs() - started < timing.openWaitMs) {
                PageRuntime runtime = opened.runtime();
                if (runtime != null) {
                    return new PageTarget(runtime, url != null);
                }
                sleep(50);
            }
            return new PageTarget(opened.runtime(), url != null);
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
                    String doneUrlArg = command.string("done_url");
                    doneUrl = doneUrlArg != null && !doneUrlArg.trim().isEmpty() ? doneUrlArg.trim() : null;
                    doneUrlFrom = pageUrlCached;
                    store.addPersonWait(new CommandStore.PersonWait(command.id, "hand_over", command.botUserId, command.channelId, command.handOverDeclinable(), key));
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
            Evicted gone = evictedOf(key);
            if (gone != null) {
                return "your page for this task was closed to make room for another task; open it again (it was at " + PageSnapshot.prefix(gone.url, 300) + ")";
            }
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
            returnExpected = offersPersonReturn();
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
                awake.handOver(awakeAccount, key, handOverMessage, declinable);
                requestCard = new AgentHost.RequestCard(AgentText.clean(botName, 60) + (title.isEmpty() ? "" : " · " + title), agentHost, handOverMessage, declinable, ringTop);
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
                    awake.end(awakeAccount, key, frozen ? (terminate ? "page_frozen" : "page_frozen_background") : "close");
                    AgentHost.BrowserPage p = browser;
                    pageGone();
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
                // The page's last state goes to the cloud's shadow before the close answers the bot (its last step may
                // have rotated a refresh token; the bot, or whatever follows, may end Relay right after the answer).
                CloudPageClosing closing = cloudPageClosing;
                if (!frozen && closing != null) {
                    try {
                        closing.beforeClose(key, page);
                    } catch (RuntimeException e) {
                        note("cloud: before close of " + key + ": " + e);
                    }
                }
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
                    if (closedAll) {
                        return "the bot closed all its tasks";
                    }
                    if (stopRequested || (running != null && !allowedBots.contains(running.botUserId) && !runningOnOwnApp)) {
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
                    // An empty line ends the step: the dock keeps the last step (without its "…"); the chip says it thinks.
                    barActivity = text;
                    stepLine = text;
                    if (!text.isEmpty()) lastStep = text;
                    updateBar();
                }
            });
        }

        /**
         * The step a command takes, in the task's language and the chat's words (docs/relay-browser-v2.md, D2): the dock
         * and the chip show it; its text goes beside the ring. Runner thread.
         */
        @Override
        public String step(String action, String label, String value, String title, String english) {
            final AgentStepPhrase.Step step = AgentStepPhrase.step(action, label, value, title, language());
            post(new Runnable() {
                @Override
                public void run() {
                    barActivity = step.text;
                    stepLine = step.line();
                    lastStep = step.line();
                    lastStepNow = lastStep;
                    updateBar();
                    updatePresence();
                }
            });
            return step.text;
        }

        /** The task's language: the override, the latched one, a Russian title, the remembered one, the device's. */
        AgentLanguage language() {
            AgentLanguage o = languageOverride;
            if (o != null) return o;
            AgentLanguage app = appLanguageNow();
            if (app != null) return app;
            AgentLanguage l = language;
            if (l != null) return l;
            AgentLanguage name = AgentLanguage.detectName(title);
            return AgentLanguage.resolve(name != null ? name.code : null, null, rememberedLanguage, preferredLanguages);
        }

        AgentStrings strings() {
            return new AgentStrings(language());
        }

        /**
         * Session thread: latches the task's language from the first text of the conversation that tells it: a
         * plugin's {@code lang}, a Russian title, the bot's own sentences (a hand-over message, its reason, an eval's
         * purpose). Never what it types: a search says nothing about the conversation. Remembered for chrome without one.
         */
        void noteLanguage(AgentCommand command) {
            if (language != null) return;
            AgentLanguage[] candidates = {
                    AgentLanguage.fromCode(command.string("lang")),
                    AgentLanguage.detectName(command.taskTitle),
                    AgentLanguage.detect(command.string("message")),
                    AgentLanguage.detect(command.string("reason")),
                    AgentLanguage.detect(command.string("purpose")),
            };
            for (AgentLanguage l : candidates) {
                if (l == null) continue;
                language = l;
                rememberedLanguage = l;
                LanguageMemory memory = languageMemory;
                if (memory != null) {
                    try {
                        memory.remember(l);
                    } catch (RuntimeException ignore) {
                        // the host's store failed: the latch stands
                    }
                }
                updateBar();
                updatePresence();
                return;
            }
        }

        /** Any thread: the last command ended within the keep-awake gap. */
        boolean liveSince() {
            long end = lastCommandEndAt;
            return end >= 0 && clock.elapsedMs() - end < awake.timing.gapMs;
        }

        /** Session thread: the task is live (a command runs, waits, or ended within the keep-awake gap: D4, review 5). */
        boolean live() {
            if (executing || running != null || !queue.isEmpty()) return true;
            return lastCommandEndAt >= 0 && clock.elapsedMs() - lastCommandEndAt < awake.timing.gapMs;
        }

        /**
         * A tap on the task's page (the cover while a command runs, or the page between commands): the agent pauses and
         * the page is the person's («Страница у вас · Продолжить»). Only while the task is live, never while its
         * permission or code question is up, on a bot's app, or when the person already has the page.
         */
        boolean pauseByTouch() {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    if (handOverId != null || takenOverSince >= 0 || browser == null || browser.appId() != null) return false;
                    if (waitingConsent || evalTask == Task.this || !live()) return false;
                    pausedByTouch = true;
                    note("task " + key + ": paused by a touch on the page");
                    return true;
                }
            }) && pauseTakeOver();
        }

        private boolean pauseTakeOver() {
            if (takeOver()) return true;
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    pausedByTouch = false;
                }
            });
            return false;
        }

        /**
         * Session thread: a command that came while a touch paused the agent waits up to {@link #pauseHoldMs} (within its
         * own deadline) for «Продолжить», then is refused as any command while the person has the page.
         */
        void holdWhilePaused(final AgentCommand command) {
            held.add(command);
            note("task " + key + ": " + command.action + " held while paused by touch");
            // The device keeps deadlines on its own elapsed clock (withDeadline at the claim).
            long left = command.deadlineMs() > 0 ? command.deadlineMs() - clock.elapsedMs() - 3_000 : pauseHoldMs;
            long wait = Math.max(500, Math.min(pauseHoldMs, left));
            final String id = command.id;
            try {
                heldTimers.put(id, handoverLane.schedule(new Runnable() {
                    @Override
                    public void run() {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                heldTimers.remove(id);
                                AgentCommand c = takeHeld(id);
                                if (c == null) return;
                                if (personHasPage()) {
                                    refuseWhilePersonHasPage(c);
                                } else {
                                    queue.addLast(c);
                                    runNext();
                                }
                            }
                        });
                    }
                }, wait, TimeUnit.MILLISECONDS));
            } catch (RuntimeException ignore) {
                // shut down
            }
        }

        /** Session thread: the held command {@code id} leaves the hold (its timer goes), or null. */
        AgentCommand takeHeld(String id) {
            for (Iterator<AgentCommand> it = held.iterator(); it.hasNext(); ) {
                AgentCommand c = it.next();
                if (c.id.equals(id)) {
                    it.remove();
                    ScheduledFuture<?> timer = heldTimers.remove(id);
                    if (timer != null) timer.cancel(false);
                    return c;
                }
            }
            return null;
        }

        /** Session thread: every held command leaves the hold (resumed, stopped, closed); their timers go. */
        List<AgentCommand> takeAllHeld() {
            List<AgentCommand> out = new ArrayList<AgentCommand>(held);
            held.clear();
            for (ScheduledFuture<?> timer : heldTimers.values()) timer.cancel(false);
            heldTimers.clear();
            return out;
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
                    EvalGrants.Decision d = evalGrants.decide(bot, url, command.evalAllowedSites, allowedBots, effectivePermissions());
                    if (d == EvalGrants.Decision.TRUSTED) return "trusted";
                    if (d == EvalGrants.Decision.SITE) return "site";
                    if (d == EvalGrants.Decision.REFUSED) return "denied";
                    return null;
                }
            });
            if (decided != null) {
                return decided;
            }
            // One code card or sheet at a time (docs relay-agent-tasks.md "Prompts"): the others wait their turn, each with its
            // own deadline; a deadline or cancel ends only its own prompt.
            if (!evalTurn(command, this)) {
                return "denied";
            }
            try {
                return askEval(command, url, origin, purpose, code, world);
            } finally {
                evalTurns.release();
            }
        }

        private String askEval(final AgentCommand command, final String url, final String origin, final String purpose, final String code, final String world) {
            final String bot = command.botUserId;
            final CountDownLatch latch = new CountDownLatch(1);
            final AgentHost.EvalAnswer[] answer = {AgentHost.EvalAnswer.DENY};
            AgentHost.EvalListener listener = new AgentHost.EvalListener() {
                @Override
                public void onAnswer(AgentHost.EvalAnswer a) {
                    answer[0] = a;
                    latch.countDown();
                }
            };
            // Offscreen: a card whose Review… opens the code sheet at the person's tap (§5.5). In the language of the
            // bot's purpose, else the task's (docs/relay-browser-v2.md, D1).
            AgentLanguage said = AgentLanguage.detect(purpose);
            final AgentLanguage lang = said != null ? said : language();
            final AgentHost.EvalPrompt prompt = offscreen
                    ? ui.askEvalCard(AgentText.clean(command.botName(), 60), origin, purpose, code, world, lang, listener)
                    : ui.askEval(command.botName(), origin, purpose, code, world, lang, listener);
            final boolean[] unanswered = {false};
            if (prompt == null) {
                return "denied";
            }
            onSessionRun(new Runnable() {
                @Override
                public void run() {
                    evalPrompt = prompt;
                    evalTask = Task.this;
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
                    if (evalPrompt == prompt) {
                        evalPrompt = null;
                        evalTask = null;
                    }
                    note("code sheet " + (unanswered[0] ? "unanswered" : answer[0].name().toLowerCase()) + " for " + command.botUsername);
                    if (resolvedIds.contains(command.id) || cancelledIds.contains(command.id)) return "denied";
                    if (unanswered[0] && offscreen) return "unanswered";
                    switch (answer[0]) {
                        case ONCE:
                            return "once";
                        case SITE:
                            // Only while the bot still holds the browser (Stop may have ended it meanwhile).
                            if (!evalGrants.grantSite(bot, origin, allowedBots)) return "denied";
                            codeLine = evalGrants.barLine(bot, url, allowedBots, effectivePermissions());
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
                ui.removeBar(browser);
            }
        }

        private AgentHost.BarState barState() {
            String name = activeBot != null ? activeBot.botName() + (title.isEmpty() ? "" : " · " + title)
                    : cloudBotName != null && !cloudBotName.isEmpty() ? cloudBotName + (title.isEmpty() ? "" : " · " + title) : "Agent";
            boolean forgettable = activeBot != null && permissions != null && permissions.alwaysAllowed.contains(activeBot.botUserId);
            AgentStrings strings = strings();
            // The headline: the step with "…" while it runs, the last step between commands, else "" (the dock: thinking).
            String headline = !stepLine.isEmpty() ? (executing ? stepLine + "…" : stepLine) : lastStep;
            // v2: the dock carries the hand-over (its message, Done and I can't); nothing floats over the page.
            String mode = barMode;
            if (handOverId != null || takenOverSince >= 0) {
                if (returningToCloud) mode = "cloud_returning";
                else if (returnFailed) mode = ("refused".equals(cloudFallback) || "login_required".equals(cloudFallback)) ? "cloud_unverified"
                    : "snapshot_size".equals(cloudFallback) ? "cloud_size"
                    : "snapshot_rate".equals(cloudFallback) ? "cloud_rate"
                    : "local_unconfirmed".equals(cloudFallback) ? "local_unconfirmed" : "cloud_failed";
                else if (returnExpected || offersPersonReturn()) {
                    returnExpected = true;
                    mode = handOverId != null ? "cloud_hand_over" : "cloud_person";
                }
            }
            return new AgentHost.BarState(name, mode, headline, barReason, refusedWhilePersonHasPage, codeGrantLine(codeLine, strings), forgettable,
                    false, strings.language, handOverMessage != null ? handOverMessage : "", handOverDeclinable, uploadPercent);
        }

        /** Up while a command acts on the page, except while the person has it (Take over, a hand-over). */
        private void updateCover() {
            // A Take over during the command keeps it up until the command returns (it stops before acting:
            // docs/relay-browser-v2.md, review 1), so the person's touches never race it.
            boolean wanted = executing && ((takenOverSince < 0 && handOverId == null) || (takenOverDuringRun && handOverId == null)) && browser != null;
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
            handOverIdNow = handOverId;
            handOverLine = handOverMessage != null ? handOverMessage : "";
            lastStepNow = lastStep;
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
                stopTask(key, forget);
            }

            @Override
            public void takeOver() {
                Task.this.takeOver();
            }

            @Override
            public void giveBack() {
                giveBackPage();
            }

            @Override
            public void retryReturn() {
                decideReturn(false);
            }

            @Override
            public void continueHere() {
                decideReturn(true);
            }

            @Override
            public void cantDo() {
                declineHandOver();
            }

            @Override
            public boolean pauseByTouch() {
                return Task.this.pauseByTouch();
            }
        };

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
            AgentResult result = decorate(command, personInControl(command));
            deliver(result, command);
            refusedWhilePersonHasPage++;
            if (takenOverSince >= 0) {
                updateBar();
            }
        }

        /** Session thread: person_in_control for {@code command} (the bot waits for the person's message). */
        private AgentResult personInControl(AgentCommand command) {
            CommandStore.PersonWait wait;
            if (handOverId != null && command.botUserId.equals(handOverBot)) {
                wait = new CommandStore.PersonWait(handOverId, "hand_over", command.botUserId, command.channelId, false, key);
            } else {
                String base = handOverId != null ? handOverId : (takeOverId != null ? takeOverId : UUID.randomUUID().toString());
                wait = new CommandStore.PersonWait(takeOverRecordId(base, command.botUserId), "take_over", command.botUserId, command.channelId, false, key);
                store.addPersonWait(wait);
            }
            String detail = handOverId != null
                    ? "the person is still doing what you handed the page over for; a message comes in this chat when they are done: wait for it"
                    : "the person took the page over; a message comes in this chat when they give it back: wait for it (or ask them in the chat to tap Resume, «Продолжить», under the page)";
            AgentResult result = AgentResult.failure("person_in_control", detail);
            result.extra.addProperty("handover_id", wait.id);
            result.extra.addProperty("handover_kind", wait.kind);
            return result;
        }

        /** Take over: the running command finishes, later ones are refused until Give back. */
        public boolean takeOver() {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    // An in-flight transfer can already be accepted remotely.
                    // Wait for ownership, then use the normal Bring back path.
                    if (returningToCloud || cloudFenced || takenOverSince >= 0 || handOverId != null || browser == null || !barShown) {
                        return false;
                    }
                    takenOverSince = clock.elapsedMs();
                    takeOverId = "takeover-" + UUID.randomUUID().toString().toLowerCase();
                    returnExpected = offersPersonReturn();
                    refusedWhilePersonHasPage = 0;
                    if (executing) {
                        takenOverDuringRun = true;
                    }
                    List<AgentCommand> waiting = new ArrayList<AgentCommand>(queue);
                    queue.clear();
                    for (AgentCommand c : waiting) {
                        if (pausedByTouch) holdWhilePaused(c); else refuseWhilePersonHasPage(c);
                    }
                    barMode = "person_has_page";
                    updateBar();
                    startPersonTimer();
                    updateCover();
                    if (offscreen && browser.appId() == null) screens.personFocus(browser, true);
                    // Keep-awake: the person has the page in front now (iOS: released at once on Take over); the bot's
                    // next command after Give back starts a new run.
                    awake.end(awakeAccount, key, "take_over");
                    updatePresence();
                    return true;
                }
            });
        }

        /** Give back: the next result says how long the person had the page. */
        private boolean offersPersonReturn() {
            CloudReturn cr = cloudReturn;
            return cr != null && cr.cloudFirst() && browser != null && browser.appId() == null
                    && cr.offersReturn(key, pageUrlCached);
        }

        // Do not change the person state, tell the plugin "done" or open the queue until the actual
        // cloud page has been verified. A failed transfer is a choice, not permission to drive this phone.
        private boolean returnWithPerson(final String note) {
            if (returningToCloud || (handOverId == null && takenOverSince < 0)) return false;
            final long attempt = ++returnAttempt;
            final boolean declined = returnDeclined;
            final ReturnDone pending = pendingTakeBack;
            pendingTakeBack = null;
            final String auto = endAuto;
            endAuto = null;
            returnFailed = false;
            startReturn(note, "agent".equals(auto), new ReturnDone() {
                @Override
                public void done(boolean landed) {
                    if (attempt != returnAttempt || (handOverId == null && takenOverSince < 0)) {
                        if (pending != null) pending.done(false);
                        return;
                    }
                    if (landed) {
                        if (handOverId != null) awake.handOverDone(awakeAccount, key);
                        endAuto = auto;
                        endPersonControl(declined ? "declined" : "done");
                        endAuto = null;
                        giveBackNote = null;
                        // The cloud has the page. Local actions from before handoff may never replay.
                        for (AgentCommand c : takeAllHeld()) {
                            deliver(AgentResult.failure("taken_over", "the page moved to the cloud; read it again"), c);
                        }
                    } else {
                        returnFailed = true;
                        doneUrl = null;
                        if (cloudFallback == null) cloudFallback = "cloud_unavailable";
                    }
                    updateBar();
                    updateCover();
                    updatePresence();
                    if (pending != null) pending.done(landed);
                }
            });
            updateBar();
            return true;
        }

        private boolean confirmOnDevice() {
            final String wait = personReturnWait();
            if (wait == null) return false;
            final String state = returnDeclined && handOverId != null ? "declined" : "done";
            JsonObject body = new JsonObject();
            body.addProperty("device_id", store.deviceId);
            body.addProperty("bot_user_id", botKey);
            body.addProperty("channel_id", channelId);
            body.addProperty("task", taskId);
            body.addProperty("state", state);
            body.addProperty("kind", handOverId == null ? "take_over" : "hand_over");
            body.addProperty("local_only", true);
            final byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            final long attempt = ++returnAttempt;
            returningToCloud = true;
            updateBar();
            handoverLane.execute(new Runnable() {
                @Override public void run() {
                    boolean accepted = false;
                    try {
                        PluginTransport.Response response = transport.request("POST", "v2/handovers/" + wait + "/end", bytes, 10_000);
                        if (response != null && response.status == 200) {
                            JsonObject reply = response.json();
                            accepted = store.deviceId.equals(reply.get("local_device").getAsString())
                                    && wait.equals(reply.get("id").getAsString()) && state.equals(reply.get("state").getAsString())
                                    && botKey.equals(reply.get("bot").getAsString()) && channelId.equals(reply.get("channel").getAsString())
                                    && taskId.equals(reply.has("task") ? reply.get("task").getAsString() : "");
                        }
                    } catch (RuntimeException ignored) {
                        // An invalid receipt leaves the user in control.
                    }
                    final boolean confirmed = accepted;
                    post(new Runnable() {
                        @Override public void run() {
                            if (attempt != returnAttempt || !wait.equals(personReturnWait())) return;
                            returningToCloud = false;
                            if (confirmed) {
                                store.removePersonWait(wait);
                                finishPerson(true);
                            } else {
                                cloudFallback = "local_unconfirmed";
                                updateBar();
                                updatePresence();
                            }
                        }
                    });
                }
            });
            return true;
        }

        private boolean decideReturn(final boolean here) {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    if (!returnFailed || returningToCloud || !personHasPage()) return false;
                    if (!here && !offersPersonReturn()) return false;
                    return here ? confirmOnDevice() : finishPerson(false);
                }
            });
        }

        private boolean finishPerson(boolean here) {
            if (returningToCloud || (handOverId == null && takenOverSince < 0)) return false;
            boolean requested = handOverId != null;
            long since = requested ? handOverSince : takenOverSince;
            int seconds = (int) Math.round((clock.elapsedMs() - since) / 1000.0);
            String summary;
            if (returnDeclined) {
                summary = "The person declined this request. Do not retry the step or treat this as approval.";
            } else if (!requested) {
                summary = "The person took the page for " + seconds + "s and gave it back; the page may have changed.";
            } else if ("done_url".equals(endAuto)) {
                summary = "The person had the page for " + seconds + "s and it reached the address you gave (done_url).";
            } else if ("agent".equals(endAuto)) {
                summary = "The person had the page for " + seconds + "s; you took it back (take_back).";
            } else {
                summary = "The person had the page for " + seconds + "s and tapped Done; the page may have changed.";
            }
            if (!here && (returnExpected || offersPersonReturn())) {
                returnExpected = true;
                // Take Over may have no blocked command yet. Record its wait
                // before any local refusal, including another tab of this site.
                if (handOverId == null && takeOverId != null) {
                    store.addPersonWait(new CommandStore.PersonWait(personReturnWait(), "take_over", botKey, channelId, false, key));
                }
                if (offersPersonReturn() && onlyPersonOnSite()) return returnWithPerson(summary);
                returnFailed = true;
                doneUrl = null;
                endAuto = null;
                if (pendingTakeBack != null) {
                    ReturnDone pending = pendingTakeBack;
                    pendingTakeBack = null;
                    pending.done(false);
                }
                updateBar();
                updatePresence();
                return true;
            }
            // After a failure only the separate on-device action is authority to resume locally.
            if (returnFailed && !here) return false;
            List<AgentCommand> waited = takeAllHeld();
            if (requested) awake.handOverDone(awakeAccount, key);
            endPersonControl(returnDeclined ? "declined" : "done", here);
            endAuto = null;
            giveBackNote = summary;
            giveBackSeconds = seconds;
            barMode = "driving";
            for (int i = waited.size() - 1; i >= 0; i--) queue.addFirst(waited.get(i));
            updateBar();
            updateCover();
            updatePresence();
            if (pendingTakeBack != null) {
                ReturnDone pending = pendingTakeBack;
                pendingTakeBack = null;
                pending.done(false);
            }
            runNext();
            return true;
        }

        public boolean giveBackPage() {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return takenOverSince >= 0 && finishPerson(false);
                }
            });
        }

        public boolean finishHandOver() {
            return onSession(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return handOverId != null && finishPerson(false);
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
                    if (returningToCloud || returnFailed || handOverId == null || !handOverDeclinable) {
                        return false;
                    }
                    if (returnExpected || offersPersonReturn()) {
                        returnDeclined = true;
                        return finishPerson(false);
                    }
                    int seconds = (int) Math.round((clock.elapsedMs() - handOverSince) / 1000.0);
                    boolean returning = shouldReturnNow();
                    awake.end(awakeAccount, key, "declined");
                    deferPersonWaits = returning;
                    endPersonControl("declined");
                    deferPersonWaits = false;
                    giveBackNote = "The person tapped I can't after " + seconds + "s; ask them in the chat what went wrong, and do not retry the same thing.";
                    giveBackSeconds = seconds;
                    barMode = "driving";
                    updateBar();
                    updateCover();
                    updatePresence();
                    if (returning) {
                        // Cloud-first: «Не могу» also returns the page (the person's part is over either way).
                        finishPersonPart();
                    } else {
                        runNext();
                    }
                    return true;
                }
            });
        }

        /**
         * Session thread: the hand-over's spotlight (orange ring and dim) leaves the page when the hand-over ends
         * (docs/relay-browser-v2.md, 1.4), on the task's runner (the page's script is called off the session thread).
         */
        private void clearSpotlight() {
            final AgentHost.BrowserPage page = browser;
            if (page == null) return;
            try {
                runner().execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            PageRuntime r = page.isAlive() ? page.runtime() : null;
                            if (r != null && !r.isFrozen()) new AgentPage(r, clock).clearSpotlight();
                        } catch (RuntimeException ignore) {
                            // the page went meanwhile
                        }
                    }
                });
            } catch (RuntimeException ignore) {
                // shut down
            }
        }

        /** Ends the person's time with the page and every hand-over a bot waits on. */
        private void endPersonControl(String state) {
            endPersonControl(state, false);
        }

        private void endPersonControl(String state, boolean localOnly) {
            returnAttempt++;
            returnFailed = false;
            returnExpected = false;
            returnDeclined = false;
            if (offscreen && browser != null && browser.appId() == null && (handOverId != null || takenOverSince >= 0)) {
                // The person gave the page back (or it ended): the agent page is non-focusable again (§8 rule 4).
                screens.personFocus(browser, false);
            }
            if (handOverId != null && !"done".equals(state)) {
                // stopped, browser_closed, declined, app_lost: the run ends (§6.1).
                awake.end(awakeAccount, key, "handover_" + state);
            }
            if (requestCard != null) {
                requestCard = null;
                ui.requestCard(browser, null, requestActions);
            }
            if (handOverId != null) clearSpotlight();
            handOverId = null;
            handOverBot = null;
            handOverMessage = null;
            handOverDeclinable = false;
            handOverRingTop = null;
            takenOverSince = -1;
            takeOverId = null;
            refusedWhilePersonHasPage = 0;
            pausedByTouch = false;
            if (!"done".equals(state) && !held.isEmpty()) {
                for (AgentCommand c : takeAllHeld()) {
                    deliver(decorate(c, "stopped".equals(state)
                            ? AgentResult.failure("stopped", "the person stopped you while your command waited")
                            : AgentResult.failure("no_browser", "the person closed the page while your command waited")), c);
                }
            }
            if (personTimer != null) {
                personTimer.cancel(false);
                personTimer = null;
            }
            barMode = "driving";
            personHeldUnwatchedSince = -1;
            // Cloud-first: the waits whose end is told once the page's return is committed (finishPersonPart) stay in the
            // store, marked ending, so a relaunch meanwhile still ends them app_lost.
            List<CommandStore.PersonWait> waitsNow = deferPersonWaits ? store.endingPersonWaits(key) : store.takePersonWaits(key);
            for (CommandStore.PersonWait wait : waitsNow) {
                // declined only where the hand-over command said the plugin knows it; a take-over record is ended done.
                String ended = "declined".equals(state) && !(wait.declinable && "hand_over".equals(wait.kind)) ? "done" : state;
                if (deferPersonWaits) {
                    deferredWaits.add(new Object[]{wait, ended});
                } else {
                    endPersonWait(wait, ended, endAuto, localOnly);
                }
            }
            doneUrl = null;
            doneUrlFrom = null;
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
         * Session thread: the session's browser, or, when it was a popup that closed, the opener it came from (the
         * person allowed that browser; the popup was part of it). Null when no browser is left. The bar goes along.
         */
        private AgentHost.BrowserPage liveBrowser() {
            if (browser == null || browser.isAlive()) {
                return browser;
            }
            AgentHost.BrowserPage opener = screens.openerOf(browser);
            if (opener == null) {
                // The page died by itself: with the shared renderer's death, the task is told page_crashed once.
                pageLostByItself(this);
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
                stopTask(key, false);
            }
        };

        // MARK: The task's own bookkeeping (session thread)

        /** The task's runner thread (made on first use; one per live task). */
        ExecutorService runner() {
            if (runner == null) runner = Executors.newSingleThreadExecutor(factory("agent-run-" + name + "-" + prefix(botKey, 6) + "-" + (taskId.isEmpty() ? "default" : prefix(taskId, 12)), false));
            return runner;
        }

        void shutdown() {
            if (runner != null) runner.shutdownNow();
        }

        /** "Vitalik · flights" (or "Vitalik"). */
        String who() {
            String b = !botName.isEmpty() ? botName : activeBot != null ? activeBot.botName() : "Agent";
            return AgentText.clean(b, 60) + (title.isEmpty() ? "" : " · " + title);
        }

        boolean hasLivePage() {
            return browser != null && browser.appId() == null;
        }

        long lastActivity() {
            return Math.max(Math.max(lastCommandEndAt, lastDriveAt), createdAt);
        }

        /** The page's address now (the host's main thread); "" when none. Not on the main thread. */
        String pageUrl() {
            AgentHost.BrowserPage p = browser;
            if (p == null) return pageUrlCached;
            try {
                PageRuntime r = p.isAlive() ? p.runtime() : null;
                String u = r != null && !r.isFrozen() ? r.url() : null;
                if (u != null) pageUrlCached = u;
            } catch (RuntimeException ignore) {
            }
            return pageUrlCached;
        }

        /**
         * Evictable (docs relay-agent-tasks.md "Terms"): a live page, no command running or queued, no question up, the
         * person does not have it, not watched or in transit, its last command ended at least 90 s ago.
         */
        boolean evictable() {
            if (!hasLivePage() || running != null || executing || !queue.isEmpty() || reserved) return false;
            if (waitingConsent || (evalTask == this)) return false;
            if (handOverId != null || takenOverSince >= 0) return false;
            if (clock.elapsedMs() - lastActivity() < timing.evictableAfterMs) return false;
            if (screens.inTransit(browser)) return false;
            String placement = screens.placement(browser);
            return "staged".equals(placement);
        }

        /**
         * The shared page lock for this task's command: the epoch is taken before the wait, so a Stop (or close {all})
         * while the command waits for the lock stops it there; it never acts on the page after the person's Stop
         * (as iOS: review D).
         */
        private AgentResult lockedForTask(final Callable<AgentResult> body) {
            final long mine = epoch;
            return withPageLock(SHARED_LOCK, new Callable<AgentResult>() {
                @Override
                public AgentResult call() throws Exception {
                    boolean gone = onSession(new Callable<Boolean>() {
                        @Override
                        public Boolean call() {
                            return stopRequested || closedAll || epoch != mine;
                        }
                    });
                    if (gone) return AgentResult.failure("stopped", "the person stopped this task while it waited for the page");
                    return body.call();
                }
            });
        }

        /** Session thread: the task's keep-awake gap and its page closing by itself between commands. */
        void awakeTick() {
            if (offscreen && browser != null && browser.appId() == null && running == null && !browser.isAlive()) {
                // The agent's page closed by itself (✕, the activity's rebuild, a crash) between commands: the run ends
                // now, not at the gap (§6.1 "the page closing"); a popup's opener takes over as before.
                if (liveBrowser() == null) {
                    pageLostByItself(this);
                    awake.end(awakeAccount, key, "page_closed");
                    removeBar();
                    removeCover();
                    if (handOverId != null || takenOverSince >= 0) endPersonControl("browser_closed");
                    refreshDriving();
                    note("offscreen: the agent page of " + key + " closed");
                    pageGone();
                    dropIfEmpty();
                }
            }
            boolean busy = running != null || executing || !queue.isEmpty() || claimsInFlight > 0;
            String ended = awake.tick(awakeAccount, key, busy);
            if (ended != null) {
                note("keep-awake of " + key + " released: " + ended);
            }
        }

        /**
         * Session thread, offscreen: the idle close (300 s without a command, §3.5), the throttle of an evictable staged
         * page (90 s), and a person-held page nobody watched for 30 minutes (ends as the person closing it).
         */
        void idleTick() {
            AgentHost.BrowserPage p = browser;
            if (!offscreen || p == null || p.appId() != null) return;
            long now = clock.elapsedMs();
            if (handOverId != null || takenOverSince >= 0) {
                if ("watched".equals(screens.placement(p))) {
                    personHeldUnwatchedSince = -1;
                } else if (personHeldUnwatchedSince < 0) {
                    personHeldUnwatchedSince = now;
                } else if (now - personHeldUnwatchedSince >= timing.personHeldUnwatchedMs) {
                    note("offscreen: " + key + " was held by the person and not watched for " + (timing.personHeldUnwatchedMs / 60_000) + " min: closed");
                    endPersonControl("browser_closed");
                    closePage("person_held_unwatched");
                    return;
                }
                return;
            }
            if (running != null || executing || !queue.isEmpty() || waitingConsent || evalTask == this) return;
            long since = Math.max(lastCommandEndAt, lastDriveAt);
            if (since >= 0 && now - since >= timing.agentIdleCloseMs && "staged".equals(screens.placement(p))) {
                note("offscreen: the agent page of " + key + " closed after " + (timing.agentIdleCloseMs / 1000) + " s without a command");
                closePage("idle_close");
                return;
            }
            if (!throttled && evictable()) {
                throttled = true;
                screens.throttle(p, true);
                note("offscreen: " + key + " throttled (evictable, " + ((now - lastActivity()) / 1000) + " s without a command)");
            }
        }

        /** Before a command acts: a throttled page runs at full rate again. Runner thread. */
        void unthrottle() {
            AgentHost.BrowserPage p = onSession(new Callable<AgentHost.BrowserPage>() {
                @Override
                public AgentHost.BrowserPage call() {
                    if (!throttled) return null;
                    throttled = false;
                    return browser;
                }
            });
            if (p != null) {
                screens.throttle(p, false);
                noteOnSession("offscreen: " + key + " resumed for a command");
            }
        }

        /**
         * Session thread: the task's pages close (evicted, closed, idle close, person-held end): the bar and cover go,
         * its keep-awake goes, the bot's permission ends if this was its last page (an eviction keeps it a while).
         */
        void closePage(String why) {
            AgentHost.BrowserPage p = browser;
            removeBar();
            removeCover();
            browser = null;
            throttled = false;
            codeLine = null;
            refreshDriving();
            awake.end(awakeAccount, key, why);
            pageGone();
            if (p != null) {
                if ("cloud".equals(why)) p.closeAfterCloudTransfer();
                else p.close(false);
            }
            dropIfEmpty();
            updatePresence();
        }

        /** The task's page is gone (or never was): the bot's permission and grants end with its last page. */
        void pageGone() {
            removeBar();
            removeCover();
            releaseBotIfIdle(botKey, this);
        }

        /** Session thread: the task's own Stop (from {@link #stopTask} or Stop all). */
        void stopHere(String why) {
            if (running != null) stopRequested = true;
            // Stopped: no longer live (the start page, close ≠ stop, the touch pause).
            lastCommandEndAt = -1;
            if (evalPrompt != null && evalTask == this) evalPrompt.answer(AgentHost.EvalAnswer.DENY);
            List<AgentCommand> waiting = new ArrayList<AgentCommand>(queue);
            queue.clear();
            for (AgentCommand c : waiting) {
                deliver(decorate(c, AgentResult.failure("stopped", "the person stopped this task")), c);
            }
            endPersonControl("stopped");
            awake.end(awakeAccount, key, why);
            giveBackNote = null;
            removeBar();
            removeCover();
            if (offscreen && browser != null && browser.appId() == null) {
                // The task no longer holds its page: staged, it closes; watched, it is the person's now (§3.8).
                screens.releaseAgentPage(browser);
                browser = null;
                }
            refreshDriving();
            dropIfEmpty();
        }

        /** Session thread: every browser went (§8.4). */
        void browsersGone() {
            browser = null;
            barShown = false;
            coverUp = false;
            codeLine = null;
            if (running != null) {
                browserGoneIds.add(running.id);
            }
            if (handOverId != null || takenOverSince >= 0) {
                endPersonControl("browser_closed");
            }
            requestCard = null;
            refreshDriving();
            dropIfEmpty();
        }

        /** Session thread: the record goes with its last page and command (nothing else is kept but evictions). */
        void dropIfEmpty() {
            if (browser != null || running != null || executing || !queue.isEmpty() || reserved || waitingConsent
                    || handOverId != null || takenOverSince >= 0) {
                return;
            }
            if (cloudRestoringUntil >= 0 && clock.elapsedMs() < cloudRestoringUntil) return; // its page is being brought back
            cloudContinue.remove(key);
            if (tasks.get(key) == this) {
                tasks.remove(key);
                refreshSnapshot();
                if (runner != null) runner.shutdown();
                runner = null;
                note("task " + key + " ended");
                releaseBotIfIdle(botKey, this);
            }
        }

        /** The task's pill state (null when it has no offscreen page). */
        AgentHost.Presence presence() {
            if (!offscreen || browser == null || browser.appId() != null || (activeBot == null && cloudBotName == null)) return null;
            String state;
            if (handOverId != null) state = "attention";
            else if (executing || (lastDriveAt >= 0 && clock.elapsedMs() - lastDriveAt < PILL_IDLE_MS)) state = "working";
            else state = "idle";
            boolean forgettable = permissions != null && permissions.alwaysAllowed.contains(botKey);
            String activity = handOverId != null ? "" : executing ? barActivity : "";
            AgentHost.Presence p = new AgentHost.Presence(state, AgentText.clean(activeBot != null ? activeBot.botName() : cloudBotName, 60), agentHost, activity,
                    handOverId != null ? handOverMessage : null, awake.holding(awakeAccount, key) && awake.state(awakeAccount, key) == KeepAwake.State.WORKING,
                    takenOverSince >= 0, forgettable, browser);
            p.key = key;
            p.title = title;
            p.lang = language();
            // Cloud-first: why the page runs on the phone although the cloud browser is on (the row's second line).
            p.cloudNote = cloudFallback;
            return p;
        }

        /** The debug state's row (docs relay-agent-tasks.md "DEBUG remotes"). */
        JsonObject debugJson(String[] info) {
            JsonObject o = new JsonObject();
            o.addProperty("key", key);
            o.addProperty("bot", botKey);
            o.addProperty("botName", who());
            o.addProperty("task", taskId);
            o.addProperty("title", title);
            o.addProperty("url", info != null ? info[1] : pageUrlCached);
            o.addProperty("placement", info != null ? info[0] : "");
            o.addProperty("live", hasLivePage());
            o.addProperty("evictable", hasLivePage() && running == null && !executing && queue.isEmpty() && !waitingConsent && evalTask != this
                    && handOverId == null && takenOverSince < 0 && clock.elapsedMs() - lastActivity() >= timing.evictableAfterMs
                    && info != null && "staged".equals(info[0]));
            o.addProperty("idleS", lastActivity() < 0 ? -1 : (clock.elapsedMs() - lastActivity()) / 1000);
            o.addProperty("watched", info != null && "watched".equals(info[0]));
            o.addProperty("personHas", handOverId != null || takenOverSince >= 0);
            o.addProperty("attention", handOverId != null);
            o.addProperty("handOverId", handOverId != null ? handOverId : "");
            o.addProperty("takenOver", takenOverSince >= 0);
            o.addProperty("queue", queue.size());
            o.addProperty("running", running != null ? running.action : "");
            o.addProperty("epoch", epoch);
            o.addProperty("throttled", throttled);
            o.addProperty("waitingConsent", waitingConsent);
            o.addProperty("reserved", reserved);
            o.addProperty("channel", channelId);
            o.addProperty("bar", barShown ? barState().text() : "");
            o.addProperty("pausedByTouch", pausedByTouch);
            o.addProperty("held", held.size());
            o.addProperty("language", language().code);
            o.addProperty("languageLatched", language != null ? language.code : "");
            o.addProperty("requestCard", requestCard != null ? requestCard.text() : "");
            o.addProperty("keepAwake", awake.state(awakeAccount, key).name());
            o.addProperty("cloudFenced", cloudFenced);
            return o;
        }

        /** The debug remote's {@code sim} verbs on this task (no plugin request is made). */
        String simulate(String what, String message, boolean declinable, Boolean ringTop) {
            switch (what) {
                case "command":
                    lastDriveAt = clock.elapsedMs();
                    executing = true;
                    barActivity = "Simulated command";
                    awake.commandStarted(awakeAccount, key, activeBot.botUserId, activeBot.botName(), title, agentHost, clock.elapsedMs() + 120_000);
                    break;
                case "result":
                    executing = false;
                    barActivity = "";
                    lastCommandEndAt = clock.elapsedMs();
                    awake.commandEnded(awakeAccount, key, agentHost);
                    break;
                case "close":
                    // As the bot's close.
                    executing = false;
                    break;
                case "error":
                    // As a run ending on an error (page_crashed): released, the page closes without a terminate.
                    executing = false;
                    awake.end(awakeAccount, key, "error");
                    break;
                case "hand-over":
                    executing = false;
                    awake.commandEnded(awakeAccount, key, agentHost);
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

    }
}
