package org.telegram.relay.agent;

import android.os.SystemClock;
import android.util.Log;
import android.webkit.WebView;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.context.BrowsingContext;
import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.page.AgentPage;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.web.BrowserHistory;

import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * The browsing context for one account (docs/relay/AGENT-BROWSER.md §5 B3, §11; iOS coordinator's "Browsing
 * context"): Relay's browsers feed {@link BrowsingContext} — address and title as they change (with who drives), the
 * page's text when the person closes (every path, §8.10), minimizes or leaves the app, the live state — and it answers
 * {@code page_text} and the descriptor for posts to bots. Feeds arrive on the main thread; the context's file writes
 * and the page reads run on this class's own threads.
 */
final class RelayBrowsing {
    private static final String TAG = "RelayAgent";
    /** How long a kept-text read may take (wall time): the close path waits for it before the page is destroyed. */
    static final long CAPTURE_BUDGET_MS = 1_200;
    /** The live read for page_text; a minimized page that does not answer gets one more try resumed (§8.3). */
    static final long LIVE_READ_MS = 2_500;
    static final long LIVE_RETRY_MS = 2_000;
    /** The close path never waits longer than this for a read (then the page goes anyway). */
    static final long DESTROY_DEFER_CAP_MS = 2_500;
    static final String SELECTION_JS = "String(window.getSelection ? window.getSelection() : '').slice(0, 2000)";

    final BrowsingContext context;
    private final RelayAgentCoordinator owner;
    private final Clock clock;
    /** Context writes in order (the file), off the main thread. */
    private final ExecutorService io;
    /** Page reads: each blocks on the page (main-thread evaluateJavascript) for up to its budget. */
    private final ExecutorService readers;

    // Main thread.
    /** What each browser reported last (address + title): a re-layout or a minimize is not a new visit. */
    private final WeakHashMap<ArticleViewer, String> lastSeen = new WeakHashMap<ArticleViewer, String>();
    /** Browsers whose destroy waits for their kept text, and those whose destroy may now run. */
    private final Set<ArticleViewer> deferred = Collections.newSetFromMap(new WeakHashMap<ArticleViewer, Boolean>());
    private final Set<ArticleViewer> destroyNow = Collections.newSetFromMap(new WeakHashMap<ArticleViewer, Boolean>());

    RelayBrowsing(RelayAgentCoordinator owner, String userId, String deviceId, Clock clock) {
        this.owner = owner;
        this.clock = clock;
        FileStore files = new FileStore.Dir(ApplicationLoader.applicationContext.getFilesDir());
        this.context = new BrowsingContext(files, path(userId), deviceId, clock);
        this.io = Executors.newSingleThreadExecutor(factory("agent-browsing-" + owner.account));
        this.readers = Executors.newCachedThreadPool(factory("agent-read-" + owner.account));
    }

    static String path(String userId) {
        return "relay-browsing/" + userId.replaceAll("[^A-Za-z0-9_-]", "") + ".json";
    }

    /** Logout: the account's browsing context goes with it. */
    static void deleteFor(String userId) {
        if (userId == null) return;
        File f = new File(ApplicationLoader.applicationContext.getFilesDir(), path(userId));
        if (f.exists() && !f.delete()) Log.w(TAG, "browsing context not deleted: " + f);
    }

    private static ThreadFactory factory(final String name) {
        return new ThreadFactory() {
            private int n;

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name + "-" + (++n));
                t.setDaemon(true);
                return t;
            }
        };
    }

    void stop() {
        io.shutdownNow();
        readers.shutdownNow();
    }

    private void onIo(Runnable r) {
        try {
            io.execute(r);
        } catch (RuntimeException ignore) {
            // stopped
        }
    }

    private void onReader(Runnable r) {
        try {
            readers.execute(r);
        } catch (RuntimeException ignore) {
            // stopped
        }
    }

    // MARK: Feeds (main thread)

    /** {@code ArticleViewer.relayPage()} as {url, title, kind}, null without a page. */
    static String[] page(ArticleViewer v) {
        String[] p = v != null ? v.relayPage() : null;
        if (p == null || p[0] == null || p[0].isEmpty() || p[0].equals("about:blank")) return null;
        return p;
    }

    private boolean isMinimized(ArticleViewer v) {
        return !RelayBrowserHost.shown(v) && owner.screens.tab(v) != null;
    }

    /** ArticleViewer.updateTitle: the address or title may have changed (onURLChanged, onTitleChanged, page swaps). */
    void pageChanged(final ArticleViewer v) {
        final String[] p = page(v);
        if (p == null) return;
        // The session's page and the rest of its stack (an opener under its popup) are the bot's (independent review,
        // Important 3).
        boolean owned = RelayAgentStage.botOwnsStack(owner, v);
        // Parallel tasks: the bot and task of the page's own task (never "the active bot").
        RelayAgentStage.Entry entry = RelayAgentStage.entryOf(v);
        String[] labels = null;
        if (!owned && entry != null) {
            // An agent's task page loads before the session holds it (its first load races the session thread): it is
            // still the task's, never the person's, unless the person holds that task's page (a hand-over, Take over).
            boolean personHolds = false;
            for (RelayAgentStage.Entry x : RelayAgentStage.stackOf(RelayAgentStage.rootOf(entry))) {
                if (owner.session.personHasPageNow(owner.screens.new Page(x.viewer))) personHolds = true;
            }
            labels = owner.session.taskLabels(entry.task);
            owned = !personHolds;
        }
        final boolean bot = owned;
        RelayBrowserHost.Page rootPage = entry != null ? owner.screens.new Page(RelayAgentStage.rootOf(entry).viewer) : owner.screens.new Page(v);
        RelayBrowserHost.Page here = owner.screens.new Page(v);
        if (bot && labels == null && entry != null) labels = owner.session.taskLabels(entry.task);
        String name = bot ? owner.session.drivingBotName(here) : null;
        if (bot && "Agent".equals(name)) name = owner.session.drivingBotName(rootPage);
        if (bot && "Agent".equals(name) && labels != null) name = labels[0];
        final String botName = name;
        String taskTitle = bot ? owner.session.drivingTaskTitle(here) : "";
        if (bot && taskTitle.isEmpty()) taskTitle = owner.session.drivingTaskTitle(rootPage);
        if (bot && taskTitle.isEmpty() && labels != null) taskTitle = labels[1];
        final String task = taskTitle;
        String channel = bot ? owner.session.drivingTaskChannel(here.equals(rootPage) ? here : rootPage) : "";
        if (bot && channel.isEmpty() && labels != null) channel = labels[2];
        final String taskChannel = channel;
        final boolean minimized = isMinimized(v);
        String seen = p[0] + "\n" + p[1] + "\n" + bot;
        final boolean changed = !seen.equals(lastSeen.get(v));
        lastSeen.put(v, seen);
        onIo(new Runnable() {
            @Override
            public void run() {
                if (changed) {
                    // A bot's command acting on this browser drives it; otherwise the person does (also during a
                    // hand-over or Take over: the trail they browse is theirs).
                    context.recordVisit(p[0], p[1], p[2], bot ? "bot" : "person", botName, task, taskChannel, v);
                }
                context.setLiveState(minimized ? "minimized" : "foreground", v, p[0]);
            }
        });
    }

    /** Sheet.dismiss(true): the person put the browser into the tab strip; its text is kept. */
    void minimized(ArticleViewer v) {
        final String[] p = page(v);
        if (p == null) return;
        final ArticleViewer viewer = v;
        onIo(new Runnable() {
            @Override
            public void run() {
                context.setLiveState("minimized", viewer, p[0]);
            }
        });
        capture(v, "minimize", null);
    }

    /** BottomSheetTabs.openTab: back on top. */
    void restored(final ArticleViewer v) {
        final String[] p = page(v);
        if (p == null) return;
        onIo(new Runnable() {
            @Override
            public void run() {
                context.setLiveState("foreground", v, p[0]);
            }
        });
    }

    /** LaunchActivity.onPause: the person leaves Relay (or turns the screen off); the live page's text is kept. */
    void appPaused() {
        ArticleViewer v = liveViewer();
        if (v != null) capture(v, "background", null);
    }

    /**
     * ArticleViewer.destroy() of a browser (every close path ends here: the close button and the tab strip's close,
     * back, {@code dismissInstant}, a frozen page closed by the agent): the page's text is read first, then the destroy
     * runs (§8.10: the read is async and the destroy would cancel it). True: the destroy was deferred and will run
     * again later; false: go on.
     */
    boolean beforeDestroy(final ArticleViewer v) {
        if (destroyNow.remove(v)) {
            return false;
        }
        if (deferred.contains(v)) {
            return true;
        }
        final String[] p = page(v);
        final WebView w = RelayBrowserHost.webView(v);
        boolean worth = p != null && BrowsingContext.KIND_WEB.equals(p[2]) && w != null
                && context.visit(BrowsingContext.key(p[0])) != null;
        if (!worth) {
            closed(v, p);
            return false;
        }
        deferred.add(v);
        final boolean[] done = {false};
        final Runnable finish = new Runnable() {
            @Override
            public void run() {
                if (done[0]) return;
                done[0] = true;
                deferred.remove(v);
                destroyNow.add(v);
                closed(v, p);
                try {
                    v.destroy();
                } catch (Throwable t) {
                    Log.e(TAG, "browser destroy after its text was kept", t);
                }
            }
        };
        capture(v, "close", new Runnable() {
            @Override
            public void run() {
                RelayMain.post(finish);
            }
        });
        RelayMain.postDelayed(finish, DESTROY_DEFER_CAP_MS);
        return true;
    }

    private void closed(final ArticleViewer v, final String[] p) {
        lastSeen.remove(v);
        onIo(new Runnable() {
            @Override
            public void run() {
                context.setLiveState("closed", v, p != null ? p[0] : null);
            }
        });
    }

    /** The activity is being destroyed (§8.4): a last try at the live browser's text (onPause kept it already). */
    void activityDestroyed() {
        ArticleViewer v = liveViewer();
        if (v != null) capture(v, "close", null);
    }

    /** "Clear Browsing History" (the browser's menu, the debug remote): ours and Telegram's browser history. */
    void clear() {
        // lastSeen stays as it is: a page open across the clear, reported again with the same address and title (a
        // re-layout, a restore), records nothing, so it is not kept again until the person browses.
        onIo(new Runnable() {
            @Override
            public void run() {
                context.clear();
            }
        });
        try {
            BrowserHistory.clearHistory();
        } catch (Throwable t) {
            Log.e(TAG, "BrowserHistory.clearHistory", t);
        }
        owner.session.noteFromOutside("browsing: history cleared");
    }

    /** A bot app's screen appeared ({@code open}) or went away, or one of its widgets was used (Phase 4 calls this). */
    void appUsed(final String id, final String name, final String bot, final boolean open) {
        onIo(new Runnable() {
            @Override
            public void run() {
                context.recordApp(id, name, bot, open);
            }
        });
    }

    /** Waits until the context's queued writes ran (a post's descriptor must see the last feed). Any thread but main. */
    void flush() {
        if (RelayMain.isMain()) return;
        try {
            io.submit(new Runnable() {
                @Override
                public void run() {
                }
            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignore) {
            // stopped or slow: the descriptor uses what is there
        }
    }

    // MARK: Reading pages

    /** The browser the person sees, else the one they minimized last (main thread). */
    ArticleViewer liveViewer() {
        ArticleViewer v = owner.screens.shownViewer();
        return v != null ? v : owner.screens.minimizedViewer();
    }

    /**
     * Keeps the text of the page {@code v} shows (iOS {@code takeSnapshot}): only a web page in the history (a page
     * open across a clear stays forgotten), not read in the last 1.5 s. Main thread; {@code then} runs after (any
     * thread) whether or not anything was read.
     */
    private void capture(final ArticleViewer v, final String reason, final Runnable then) {
        final String[] p = page(v);
        final WebView w = RelayBrowserHost.webView(v);
        // An agent page (a bot's task page, staged or watched) is never kept: it is not the person's browsing.
        if (p == null || w == null || !BrowsingContext.KIND_WEB.equals(p[2]) || RelayAgentStage.entryOf(v) != null) {
            if (then != null) then.run();
            return;
        }
        final ScriptRuntime runtime = ScriptRuntime.of(w);
        onReader(new Runnable() {
            @Override
            public void run() {
                try {
                    if (context.beginCapture(p[0], p[2])) {
                        long started = SystemClock.elapsedRealtime();
                        BrowsingContext.Snapshot s = read(runtime, reason, SystemClock.elapsedRealtime() + CAPTURE_BUDGET_MS);
                        if (s != null && context.visit(s.key) != null) {
                            context.addSnapshot(s);
                            owner.session.noteFromOutside("browsing: kept " + s.key + " (" + reason + ", " + s.text.length() + " chars, "
                                    + (SystemClock.elapsedRealtime() - started) + " ms)");
                        } else {
                            owner.session.noteFromOutside("browsing: could not read " + BrowsingContext.key(p[0]) + " (" + reason + ")");
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "browsing capture", t);
                } finally {
                    if (then != null) then.run();
                }
            }
        });
    }

    /**
     * The page's text now (iOS {@code readPage}): the whole page (8,000 characters, as {@code extract}), the visible
     * part, the selection; null when it did not answer by {@code untilElapsed} (never marks the page frozen, §8.3).
     * Off the main thread.
     */
    BrowsingContext.Snapshot read(ScriptRuntime runtime, String reason, long untilElapsed) {
        if (runtime == null || runtime.isFrozen()) {
            return null;
        }
        String url = runtime.url();
        if (url == null || url.isEmpty() || url.equals("about:blank")) {
            return null;
        }
        AgentPage page = new AgentPage(runtime.quiet(untilElapsed), clock);
        PageSnapshot full = page.observe(true, false);
        if (page.isFrozen()) {
            return null;
        }
        PageSnapshot viewport = page.observe(false, false);
        String selection = null;
        JsonElement sel = runtime.expressionQuietly(SELECTION_JS, untilElapsed);
        if (sel != null && sel.isJsonPrimitive()) {
            selection = sel.getAsString();
        }
        String title = runtime.title();
        return BrowsingContext.Snapshot.capture(url, title != null && !title.isEmpty() ? title : full.title,
                page.isFrozen() ? "" : viewport.text, full.text, selection, reason, clock.wallMs());
    }

    /** {@code page_text {url?}} (session's text lane). */
    AgentResult pageText(final AgentCommand command) {
        final String wanted = command.string("url");
        final ArticleViewer v = RelayMain.call(new Callable<ArticleViewer>() {
            @Override
            public ArticleViewer call() {
                // The person's own browser, or a page of the asking bot's own task; never another bot's page (a watched
                // task page is on top, but it is not the person's: docs relay-agent-tasks.md "The browsing context").
                ArticleViewer live = liveViewer();
                RelayAgentStage.Entry e = RelayAgentStage.entryOf(live);
                if (e != null && !e.task.startsWith(command.botUserId + "/")) {
                    live = owner.screens.minimizedViewer();
                    if (RelayAgentStage.entryOf(live) != null) live = null;
                }
                return live;
            }
        }, null);
        BrowsingContext.LivePage live = null;
        if (v != null) {
            final WebView w = RelayMain.call(new Callable<WebView>() {
                @Override
                public WebView call() {
                    return RelayBrowserHost.webView(v);
                }
            }, null);
            if (w != null) {
                final ScriptRuntime runtime = ScriptRuntime.of(w);
                final boolean minimized = Boolean.TRUE.equals(RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return isMinimized(v);
                    }
                }, Boolean.FALSE));
                live = new BrowsingContext.LivePage() {
                    @Override
                    public String url() {
                        return runtime.url();
                    }

                    @Override
                    public boolean minimized() {
                        return minimized;
                    }

                    @Override
                    public BrowsingContext.Snapshot read() {
                        BrowsingContext.Snapshot s = RelayBrowsing.this.read(runtime, "page_text", SystemClock.elapsedRealtime() + LIVE_READ_MS);
                        if (s == null && minimized && !runtime.isFrozen()) {
                            // A minimized page is detached and paused (§8.3): resumed in the 1 px holder, once more.
                            RelayBrowserHost.Page page = owner.screens.new Page(v);
                            owner.screens.readerResume(page, true);
                            try {
                                s = RelayBrowsing.this.read(runtime, "page_text", SystemClock.elapsedRealtime() + LIVE_RETRY_MS);
                            } finally {
                                owner.screens.readerResume(page, false);
                            }
                            owner.session.noteFromOutside("page_text: the minimized page " + (s != null ? "answered once resumed" : "did not answer; the kept copy answers"));
                        }
                        return s;
                    }
                };
            }
        }
        return context.pageText(wanted, live, command.channelId);
    }

    // MARK: Posts

    /** Debug remote {@code context}: visits, kept pages, app, what each DM was told, the next descriptor. */
    JsonObject debugState() {
        flush();
        return context.debugState();
    }
}
