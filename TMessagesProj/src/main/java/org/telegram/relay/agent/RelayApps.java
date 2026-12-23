package org.telegram.relay.agent;

import android.os.SystemClock;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppProfiles;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppRouter;
import org.relaychat.agent.apps.AppSnapshot;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.AppSync;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * The bot apps of one account (docs/relay/AGENT-BROWSER.md §5 B4; iOS {@code RelayAppsManager} + the coordinator's app
 * host): the core's {@link AppSync} over the plugin, its cache under {@code files/relay-apps/<userId>/} (deleted at
 * logout with the account's WebView profile), pulls at launch, on every WebSocket connect, on foreground and when the
 * Apps tab shows, the {@code app_changed} hint, the open app screens (a new head reloads them after 120 ms, new data is
 * dispatched to their pages), Reset Data and Delete, and the session's {@link AgentHost.Apps} for {@code app_open} /
 * {@code app_report}. Sync runs on its own lane ({@code apps-<n>}); views on the main thread.
 */
final class RelayApps implements AgentHost.Apps, AppSync.Listener {
    private static final String TAG = "RelayApps";

    /** Who shows the apps (the tab's grid, the tab bar's badge): told on the main thread when anything changed. */
    interface Watcher {
        void appsChanged(int account);

        /** Verdicts changed (the Hub hint, Hidden for now); the Apps grid applies them when it appears. */
        default void relevanceChanged(int account) {
        }
    }

    private static final CopyOnWriteArrayList<Watcher> watchers = new CopyOnWriteArrayList<Watcher>();

    final RelayAgentCoordinator owner;
    final int account;
    final String userId;
    final AppCache cache;
    final AppSync sync;
    private final ExecutorService lane;
    /** The app screens on the stack (main thread). */
    final List<RelayAppScreen> screens = new ArrayList<RelayAppScreen>();
    /** The app expanded in place on the Apps tab (docs relay-apps-layout.md), while it owns its page (main thread). */
    RelayAppCard card;
    /** Pages that reset an app's storage while it is not open (main thread). */
    private FrameLayout resetHolder;
    /** The latest pull's reason and when (debug). */
    volatile String lastPullReason = "";
    /** The Apps tab's widget pages (B7): pool, window, snapshots, reports. Main thread. */
    final org.relaychat.agent.android.apps.WidgetHost widgets;
    /** The benchmark's local apps (never synced): their source while the test grid shows. */
    volatile AppRouter.Source benchSource;
    /** An app screen's page made on touch-down (prewarm), taken by the screen the tap opens (main thread). */
    private Prewarmed prewarmed;
    /** relay.fetch / relay.browse (B5): the browser's cookies, hidden pages in the activity's content root. */
    final org.relaychat.agent.android.apps.AppNative appNative;
    /** Where the app pages' native calls go: relay.agent to the account's {@link RelayAppAgent}, the rest to {@link #appNative}. */
    final AppWebPage.NativeHandler nativeHandler = new AppWebPage.NativeHandler() {
        @Override
        public void request(AppWebPage.NativeCall call) {
            if (call.op.equals("agent")) {
                owner.agent.handle(call);
            } else if (call.op.equals("relevance")) {
                handleRelevance(call);
            } else if (!appNative.handle(call)) {
                JsonObject o = new JsonObject();
                o.addProperty("ok", false);
                o.addProperty("error", "bad_args");
                o.addProperty("message", "unknown request " + call.op);
                call.answer(o, null, null);
            }
        }
    };

    /** The plugin (the benchmark posts its report). */
    final PluginTransport transport;
    /** Nav (docs relay-nav-activity-hub.md §3): the launcher's recent apps and widgets, fed by opens and widget taps. */
    final org.relaychat.agent.apps.AppsRecents recents;
    /** The widget relevance engine (relevance design P3): the store, the person, the engine and its sync. */
    final org.relaychat.agent.relevance.RelevanceAccount relevance;
    /** The relevance engine's one timer (posted on the main looper, run on the lane). */
    private final Runnable relevanceTick = new Runnable() {
        @Override
        public void run() {
            onLane(new Runnable() {
                @Override
                public void run() {
                    // Foreground only (design §4.2): a paused app is evaluated again when it comes back.
                    if (!ApplicationLoader.mainInterfacePaused) relevance.engine.tick();
                }
            });
        }
    };

    RelayApps(RelayAgentCoordinator owner, String userId, PluginTransport transport, Clock clock) {
        this.owner = owner;
        this.transport = transport;
        this.account = owner.account;
        this.userId = userId;
        FileStore files = new FileStore.Dir(ApplicationLoader.applicationContext.getFilesDir());
        this.cache = new AppCache(files, safe(userId));
        this.sync = new AppSync(transport, cache, clock, this);
        this.recents = new org.relaychat.agent.apps.AppsRecents(files, safe(userId), clock);
        this.relevance = new org.relaychat.agent.relevance.RelevanceAccount(files, safe(userId), owner.session.deviceId(), clock, transport,
                cache, java.util.TimeZone.getDefault());
        relevance.engine.setScheduler(new org.relaychat.agent.relevance.RelevanceEngine.Scheduler() {
            @Override
            public void schedule(long atWallMs) {
                RelayMain.cancel(relevanceTick);
                RelayMain.postDelayed(relevanceTick, Math.max(0, atWallMs - relevance.clock.wallMs()));
            }

            @Override
            public void cancel() {
                RelayMain.cancel(relevanceTick);
            }
        });
        relevance.engine.setListener(new org.relaychat.agent.relevance.RelevanceEngine.Listener() {
            @Override
            public void changed(final String surface, final java.util.Set<String> targets) {
                // Pages redraw their face at once; the grid itself only changes when the tab appears (design §5.3).
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        pushRelevanceToPages(targets);
                        for (Watcher w : watchers) w.relevanceChanged(account);
                    }
                });
            }
        });
        relevance.engine.setForeground(true);
        RelayLocationAsker.install(); // relay.location / navigator.geolocation: the system prompt from Relay's activity
        this.appNative = new org.relaychat.agent.android.apps.AppNative(new org.relaychat.agent.android.apps.AppNative.Host() {
            @Override
            public ViewGroup hostView() {
                // The analogue of iOS's mainWindow.hostView.containerView: the activity's content root (§4.6).
                LaunchActivity a = LaunchActivity.instance;
                return a != null && !a.isFinishing() ? (ViewGroup) a.findViewById(android.R.id.content) : null;
            }

            @Override
            public android.content.Context context() {
                return ApplicationLoader.applicationContext;
            }

            @Override
            public String appName(String appId) {
                AppSummary a = sync.app(appId);
                return a != null && a.name != null && !a.name.isEmpty() ? a.name : appId;
            }

            @Override
            public boolean isForeground() {
                return !ApplicationLoader.mainInterfacePaused;
            }
        }, RelayPersonPage.forAccount(owner), clock, String.valueOf(owner.account));
        // app_log: every app's helper outcomes and relay.log lines, in its own folder (relay-apps/<account>/<app>/native-log.json).
        this.appNative.helpers.setActivityLog(new org.relaychat.agent.helpers.ActivityLog(cache.files, cache.dir));
        RelayBackgroundTabs.install(clock); // relay.background: the process's pool of app-owned tabs (once)
        this.widgets = new org.relaychat.agent.android.apps.WidgetHost(new org.relaychat.agent.android.apps.WidgetHost.Environment() {
            @Override
            public android.content.Context context() {
                LaunchActivity a = LaunchActivity.instance;
                return a != null ? a : ApplicationLoader.applicationContext;
            }

            @Override
            public ViewGroup hostView() {
                LaunchActivity a = LaunchActivity.instance;
                return a != null && !a.isFinishing() ? (ViewGroup) a.findViewById(android.R.id.content) : null;
            }

            @Override
            public String account() {
                return safe(RelayApps.this.userId);
            }

            @Override
            public AppRouter.Source source(String app) {
                return sourceFor(app);
            }

            @Override
            public File directory() {
                return new File(ApplicationLoader.applicationContext.getFilesDir(), "relay-apps/" + safe(RelayApps.this.userId));
            }

            @Override
            public void openApp(org.relaychat.agent.apps.WidgetKey key, String path) {
                openFromWidget(key, path);
            }

            @Override
            public void used(String app) {
                AppSummary a = sync.app(app);
                if (a != null) RelayApps.this.owner.browsing.appUsed(app, a.name, a.botName(), false);
                // A widget-only app is never opened: using its widget is what clears its widgets' NEW.
                if (!sync.hasPage(app)) markSeenSoon(app);
            }

            @Override
            public AppWebPage.NativeHandler nativeHandler() {
                return nativeHandler;
            }

            @Override
            public void snapshotSkip(String app, String url) {
                org.relaychat.agent.helpers.ActivityLog.Entry entry = new org.relaychat.agent.helpers.ActivityLog.Entry(System.currentTimeMillis(),
                        "browse", "snapshot", "snapshot").url(url);
                entry.message = "skip: snapshot (offscreen render): relay.browse does not run here, the live tile runs it";
                appNative.helpers.activityLog().append(app, entry);
            }

            @Override
            public int[] glassSize(AppManifest.Size size) {
                return glassSizePx(size);
            }

            @Override
            public void openLink(org.relaychat.agent.apps.WidgetKey key, String url) {
                // The person tapped it: at once, by its mode (iOS RelayAppsGridView).
                org.telegram.relay.ui.RelayWidgetLinks.openTapped(url);
            }

            @Override
            public void linkNotOpened(String app, String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
                logLinkNotOpened(app, url, why);
            }
        });
        this.widgets.setEngagement(new org.relaychat.agent.android.apps.WidgetHost.Engagement() {
            @Override
            public void seen(final String app, final String widget) {
                onLane(() -> relevance.store.recordSeen(app, widget));
            }

            @Override
            public void used(final String app, final String widget, final String kind) {
                onLane(() -> relevance.store.recordUsed(app, widget, kind));
            }
        });
        // Live Hub cards (docs relay-hub-live.md §2): a tile on screen that calls relay.widget.card updates its cards.
        this.widgets.setCardSink((app, widget, fields, at) -> {
            org.telegram.relay.hub.RelayHub hub = org.telegram.relay.hub.RelayHub.of(account);
            if (hub != null) hub.live.tileCard(app, widget, fields, at);
        });
        this.lane = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "apps-" + owner.account);
                t.setDaemon(true);
                return t;
            }
        });
        // The tab's layout as the bots see it (docs relay-apps-layout.md): reported 2 s after a change, on the lane.
        sync.setReporting(new org.relaychat.agent.apps.ReloadPolicy.Scheduler() {
            @Override
            public org.relaychat.agent.apps.ReloadPolicy.Cancellable schedule(final Runnable work, long delayMs) {
                final Runnable onLane = new Runnable() {
                    @Override
                    public void run() {
                        onLane(work);
                    }
                };
                RelayMain.postDelayed(onLane, delayMs);
                return new org.relaychat.agent.apps.ReloadPolicy.Cancellable() {
                    @Override
                    public void cancel() {
                        RelayMain.cancel(onLane);
                    }
                };
            }
        }, owner.session.deviceId());
        reportDeviceInfo(0);
    }

    /**
     * The device's screen for the bots' per-device layouts (docs relay-apps-layout.md §2b): a tablet when the smallest
     * width is 600 dp or more, the Apps tab's width class ({@code tabWidthDp}; 0: the screen's width), the portrait
     * screen in dp, the model. Any thread.
     */
    /**
     * The form's measure: the smallest side (dp) of the device's largest display (the window's maximum bounds), so a
     * foldable stays a tablet when it is folded; the configuration's smallest width before Android 11.
     */
    static int largestDisplaySmallestWidthDp(android.content.res.Configuration c) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                android.content.Context ctx = LaunchActivity.instance != null ? LaunchActivity.instance : ApplicationLoader.applicationContext;
                android.view.WindowManager wm = ctx.getSystemService(android.view.WindowManager.class);
                android.graphics.Rect b = wm.getMaximumWindowMetrics().getBounds();
                float density = ctx.getResources().getDisplayMetrics().density;
                int smallest = Math.round(Math.min(b.width(), b.height()) / density);
                if (smallest > 0) return Math.max(smallest, c.smallestScreenWidthDp);
            } catch (RuntimeException ignore) {
                // a context without a display: the configuration's
            }
        }
        return c.smallestScreenWidthDp;
    }

    void reportDeviceInfo(int tabWidthDp) {
        android.content.res.Configuration c = ApplicationLoader.applicationContext.getResources().getConfiguration();
        final AppSync.DeviceInfo info = AppSync.DeviceInfo.of(largestDisplaySmallestWidthDp(c), tabWidthDp > 0 ? tabWidthDp : c.screenWidthDp,
                c.screenWidthDp, c.screenHeightDp, android.os.Build.MODEL);
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.setDeviceInfo(info);
            }
        });
    }

    static String safe(String userId) {
        return userId.replaceAll("[^A-Za-z0-9_-]", "");
    }

    static void addWatcher(Watcher w) {
        watchers.addIfAbsent(w);
    }

    static void removeWatcher(Watcher w) {
        watchers.remove(w);
    }

    void stop() {
        RelayBackgroundTabs.accountStopped(account); // sign-out (or the session replaced): the account's background tabs go
        lane.shutdownNow();
        appNative.stop();
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : new ArrayList<RelayAppScreen>(screens)) s.closeScreen();
                if (card != null) card.collapseNow();
                widgets.tearDownAll();
                dropPrewarmed();
                if (resetHolder != null) {
                    resetHolder.removeAllViews();
                    org.telegram.messenger.AndroidUtilities.removeFromParent(resetHolder);
                    resetHolder = null;
                }
            }
        });
    }

    /** On the apps lane (never blocks the caller). */
    void onLane(Runnable r) {
        try {
            lane.execute(r);
        } catch (RuntimeException ignore) {
            // stopped
        }
    }

    /** A pull for {@code reason} (install, launch, connected, foreground, tab, …), on the lane. */
    void pullSoon(final String reason) {
        onLane(new Runnable() {
            @Override
            public void run() {
                lastPullReason = reason;
                sync.pull(reason);
                syncRelevance(reason);
            }
        });
    }

    /** {@code custom_org.relaychat.browser_app_changed}: a hint (socket thread). */
    void onEvent(final JsonObject data) {
        onLane(new Runnable() {
            @Override
            public void run() {
                relevance.handleEvent(RelayAgentCoordinator.APP_CHANGED_EVENT, data); // kinds events and state
                sync.handleEvent(data);
            }
        });
    }

    /** {@code custom_org.relaychat.browser_relevance_changed {kind: person|counters}} (socket thread). */
    void onRelevanceEvent(final String event, final JsonObject data) {
        onLane(() -> relevance.handleEvent(event, data));
    }

    boolean isDark() {
        return Theme.isCurrentThemeDark();
    }

    AppRouter.Source source() {
        return AppRouter.source(sync);
    }

    /** The account's apps, or the benchmark's local apps. */
    AppRouter.Source sourceFor(String app) {
        AppRouter.Source bench = benchSource;
        if (bench != null && app != null && app.startsWith("relay-bench-")) return bench;
        return source();
    }

    /** A widget's glass in px on this screen (the tab's metrics: 375 dp → S 157 dp). */
    static int[] glassSizePx(AppManifest.Size size) {
        android.util.DisplayMetrics dm = ApplicationLoader.applicationContext.getResources().getDisplayMetrics();
        RelayAppsTab tab = RelayAppsTab.visible;
        int width = tab != null && tab.gridWidth() > 0 ? tab.gridWidth() : dm.widthPixels;
        float[] g = org.relaychat.agent.android.apps.AppsGridView.metricsFor(width, dm.density).glassSize(size);
        return new int[]{Math.round(g[0] * dm.density), Math.round(g[1] * dm.density)};
    }

    /** Relay's theme as widget pages see it. */
    static org.relaychat.agent.android.apps.WidgetTheme widgetTheme() {
        return new org.relaychat.agent.android.apps.WidgetTheme(Theme.isCurrentThemeDark(),
                Theme.getColor(Theme.key_windowBackgroundWhiteBlackText), Theme.getColor(Theme.key_windowBackgroundWhiteGrayText),
                Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
    }

    // MARK: AppSync.Listener (the apps lane)

    @Override
    public void changed() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (Watcher w : watchers) w.appsChanged(account);
                for (RelayAppScreen s : screens) s.appChanged();
            }
        });
    }

    @Override
    public void headChanged(final String app) {
        AppSummary summary = sync.app(app);
        if (summary != null) relevance.onHead(app, summary.headVersion()); // the head's relevance.lock.json
        RelayBackgroundTabs.headChanged(account, app); // a head that drops a capability ends the tabs using it
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : screens) {
                    if (s.appId.equals(app)) s.headChanged();
                }
                if (card != null && card.appId.equals(app)) card.headChanged();
                widgets.headDidChange(app);
            }
        });
        hubLiveSourceChanged(app);
    }

    /** A live Hub card's source app changed (a new version, new data): its cards run again (relay-hub-live.md §3). */
    private void hubLiveSourceChanged(String app) {
        org.telegram.relay.hub.RelayHub hub = org.telegram.relay.hub.RelayHub.of(account);
        if (hub != null) hub.live.appChanged(app);
    }

    /** What the account's live Hub cards need from its apps: the widget, a run, the tile refreshed, the app's log. */
    org.telegram.relay.hub.RelayHubLive.Runner hubLiveRunner() {
        return new org.telegram.relay.hub.RelayHubLive.Runner() {
            @Override
            public org.telegram.relay.hub.RelayHubLive.Target target(String app, String widget) {
                if (sync.app(app) == null) return null;
                AppSnapshot snapshot = sync.headSnapshot(app);
                if (snapshot == null) return null;
                for (AppManifest.Widget w : snapshot.manifest().widgets) {
                    if (!w.id.equals(widget)) continue;
                    java.util.Map<String, AppManifest.Size> placed = placedWidgets(app);
                    // The size the person sees it at on the Apps tab, else its default (the layout it renders for).
                    return new org.telegram.relay.hub.RelayHubLive.Target(app, w, placed.containsKey(w.id) ? placed.get(w.id) : w.defaultSize);
                }
                return null;
            }

            @Override
            public org.relaychat.agent.android.apps.WidgetHost.CardRun run(org.telegram.relay.hub.RelayHubLive.Target t, long budgetMs, boolean person) {
                return widgets.runCard(t.app, t.spec, t.size, budgetMs, person);
            }

            @Override
            public void storageChanged(final String app, final String widget) {
                RelayMain.post(() -> widgets.widgetStorageChanged(app, widget));
            }

            @Override
            public void appLog(String app, String line, String level) {
                appNative.helpers.activityLog().append(app, new org.relaychat.agent.helpers.ActivityLog.Entry(System.currentTimeMillis(), "log",
                        org.relaychat.agent.helpers.NativeHelpers.ORIGIN_CARD, "ok").text(line, level));
            }

            @Override
            public String present(String app, String url, java.util.List<String> blockers) {
                // Relay's own browser with the hand-over bar, as relay.browse's person turn (the session relay.fetch uses).
                AppSummary a = sync.app(app);
                String name = a != null && a.name != null ? a.name : app;
                String host;
                try {
                    host = new java.net.URI(url).getHost();
                } catch (Exception e) {
                    host = null;
                }
                String reason = org.relaychat.agent.helpers.BrowseRequest.reason(blockers, host != null ? host : "the site", name);
                return RelayPersonPage.forAccount(owner).present(url, app, name, reason,
                        org.relaychat.agent.helpers.BrowseRequest.DEFAULT_PERSON_MS, org.relaychat.agent.agentcalls.AgentCalls.NEVER);
            }
        };
    }

    @Override
    public void dataChanged(final String app) {
        relevance.onData(app);
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : screens) {
                    if (s.appId.equals(app)) s.dataChanged();
                }
                if (card != null && card.appId.equals(app)) card.dataChanged();
                widgets.dataDidChange(app);
            }
        });
        hubLiveSourceChanged(app);
    }

    @Override
    public void removed(final String app) {
        // Deleted here or elsewhere: its screens close, then its storage is reset (its id is never reused anyway).
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                for (RelayAppScreen s : new ArrayList<RelayAppScreen>(screens)) {
                    if (s.appId.equals(app)) s.closeScreen();
                }
                // Deleted (here, elsewhere, by the bot): its card goes at once.
                if (card != null && card.appId.equals(app)) card.collapseNow();
                return null;
            }
        }, null, 3_000);
        recents.forgetApp(app); // nav: a deleted app leaves the launcher
        RelayBackgroundTabs.appRemoved(account, app); // both deletion paths: its background tabs go
        relevance.onRemoved(app);
        RelayMain.post(() -> RelayAppsDrawer.appRemoved(this, app));
        JsonObject r = resetHidden(app);
        sync.noteFromHost("storage of removed " + app + ": " + (r != null ? r.toString() : "reset page did not answer"));
    }

    @Override
    public void widgetForgotten(final String app, final String widget) {
        // The whole app (its folder, with native-log.json, goes with AppCache.forget): its activity log too.
        if (widget == null) appNative.helpers.activityLog().forget(app);
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                widgets.forget(app, widget);
            }
        });
    }

    // MARK: The person's actions

    /** Reset Data: in the open page when the app is open (then it reloads), else in a hidden page at its origin. Lane. */
    JsonObject resetStorage(final String app) {
        final RelayAppScreen open = RelayMain.call(new Callable<RelayAppScreen>() {
            @Override
            public RelayAppScreen call() {
                return screenOf(app);
            }
        }, null);
        final AppWebPage inCard = open != null ? null : RelayMain.call(new Callable<AppWebPage>() {
            @Override
            public AppWebPage call() {
                return card != null && card.appId.equals(app) && card.isOpen() ? card.page() : null;
            }
        }, null);
        JsonObject r;
        if (inCard != null) {
            r = inCard.clearStorageInPage(10_000);
            sync.noteFromHost("reset " + app + " in its card: " + (r != null ? r.toString() : "no answer"));
        } else if (open != null && open.page() != null) {
            r = open.page().clearStorageInPage(10_000);
            sync.noteFromHost("reset " + app + " in page: " + (r != null ? r.toString() : "no answer"));
        } else {
            r = resetHidden(app);
            sync.noteFromHost("reset " + app + " hidden: " + (r != null ? r.toString() : "no answer"));
        }
        return r;
    }

    /** A page at the app's origin, attached in a 1 px holder, that clears the storage; its answer or null. Lane. */
    JsonObject resetHidden(final String app) {
        final AppWebPage page = RelayMain.call(new Callable<AppWebPage>() {
            @Override
            public AppWebPage call() {
                if (LaunchActivity.instance == null) return null;
                AppWebPage p = AppWebPage.create(LaunchActivity.instance, app, safe(userId), source(), isDark(), AppWebPage.Purpose.RESET, null);
                ViewGroup content = LaunchActivity.instance.findViewById(android.R.id.content);
                if (content != null) {
                    if (resetHolder == null || resetHolder.getParent() != content) {
                        resetHolder = new FrameLayout(content.getContext());
                        resetHolder.setAlpha(0.01f);
                        resetHolder.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                        content.addView(resetHolder, new FrameLayout.LayoutParams(1, 1));
                    }
                    resetHolder.addView(p.webView(), new FrameLayout.LayoutParams(content.getWidth(), content.getHeight()));
                }
                return p;
            }
        }, null);
        if (page == null) return null;
        JsonObject r = page.runReset(10_000);
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                page.destroy();
            }
        });
        return r;
    }

    /** Delete (confirmed): for every device; the screens close and the storage goes ({@link #removed}). Lane. */
    boolean delete(String app) {
        boolean ok = sync.delete(app);
        sync.noteFromHost("delete " + app + ": " + (ok ? "done" : "refused"));
        return ok;
    }

    /** Ask <bot>: the chat the app was made in (main thread). */
    void askBot(String app) {
        AppSummary a = sync.app(app);
        if (a == null) return;
        long dialogId = org.telegram.relay.bridge.RelayHooks.dialogIdOfChannel(account, a.channelId);
        if (dialogId == 0) {
            Log.w(TAG, "ask bot: no dialog for channel " + a.channelId);
            return;
        }
        android.os.Bundle args = new android.os.Bundle();
        if (dialogId > 0) {
            args.putLong("user_id", dialogId);
        } else {
            args.putLong("chat_id", -dialogId);
        }
        BaseFragment last = LaunchActivity.getLastFragment();
        if (last != null) last.presentFragment(new org.telegram.ui.ChatActivity(args));
    }

    /** Opens the app's screen (the person's tap, the agent's app_open, the debug remote). Main thread. */
    RelayAppScreen open(String app) {
        return open(app, null, null);
    }

    /**
     * Opens the app's screen at {@code path} (a widget's route), morphing out of a tile when {@code morph} is given (the
     * tab's tap: pushed without the stack's slide). Main thread.
     */
    RelayAppScreen open(String app, String path, org.relaychat.agent.android.apps.AppMorph morph) {
        if (!sync.hasPage(app)) {
            // A widget-only app (relay.json "page": false) has no page: nothing opens, whoever asks.
            sync.noteFromHost("open " + app + " refused: a widget-only app (page: false)");
            return null;
        }
        RelayAppScreen top = topScreen();
        if (top != null && top.appId.equals(app) && path == null) {
            return top;
        }
        if (morph == null && card != null && card.appId.equals(app) && card.isOpen()) {
            // The app's card is up (the agent's app_open, the debug remote): it goes full screen, one view of the app.
            card.goFullScreen();
            return null;
        }
        BaseFragment last = LaunchActivity.getLastFragment();
        if (last == null || sync.app(app) == null) {
            return null;
        }
        RelayAppScreen screen = new RelayAppScreen(account, app, path, morph);
        if (!last.presentFragment(screen)) {
            return null;
        }
        if (morph != null) morph.mark("push");
        return screen;
    }

    /** A widget asked to open its app (a tap outside an interactive widget's controls, a link): the tab morphs it. */
    void openFromWidget(org.relaychat.agent.apps.WidgetKey key, String path) {
        AppManifest.Widget spec = sync.layout().widget(key.app, key.widget);
        if (spec != null && !spec.opens) return; // the host checked its own spec; the layout's is the newer one
        noteWidgetUsed(key.app, key.widget); // nav: the launcher's recent widgets
        final String rApp = key.app, rWidget = key.widget;
        onLane(() -> relevance.store.recordUsed(rApp, rWidget, "open")); // relevance: a use of the widget
        RelayAppsTab tab = RelayAppsTab.visible;
        if (tab != null && tab.openWidget(key, path)) return;
        open(key.app, path, null);
    }

    // MARK: Prewarm (touch-down on a tile)

    static final class Prewarmed {
        final String app;
        final String path;
        final AppWebPage page;
        final long at = SystemClock.elapsedRealtime();
        final RelayAppScreen.PageHost host;

        Prewarmed(String app, String path, AppWebPage page, RelayAppScreen.PageHost host) {
            this.app = app;
            this.path = path;
            this.page = page;
            this.host = host;
        }
    }

    /** Makes the app's page off screen (the widgets' holder) so the tap's screen shows it at once. Main thread. */
    void prewarm(final String app, final String path) {
        prewarm(app, path, null);
    }

    /**
     * As {@link #prewarm(String, String)}, laid out at {@code size} px ({w, h}: an expanded card's, so its page never
     * resizes while the card moves); null: the window's.
     */
    void prewarm(final String app, final String path, int[] size) {
        if (!sync.hasPage(app)) return;
        if (prewarmed != null && prewarmed.app.equals(app) && eq(prewarmed.path, path) && SystemClock.elapsedRealtime() - prewarmed.at < 3_000) return;
        dropPrewarmed();
        LaunchActivity a = LaunchActivity.instance;
        if (a == null || sync.app(app) == null || sync.headSnapshot(app) == null) return;
        ViewGroup content = a.findViewById(android.R.id.content);
        if (content == null) return;
        RelayAppScreen.PageHost host = new RelayAppScreen.PageHost();
        AppWebPage page = AppWebPage.create(a, app, safe(userId), source(), isDark(), AppWebPage.Purpose.SHOW, host);
        page.setNativeHandler(nativeHandler);
        if (path != null) page.setStartPath(path);
        if (resetHolder == null || resetHolder.getParent() != content) {
            resetHolder = new FrameLayout(content.getContext());
            resetHolder.setAlpha(0.01f);
            resetHolder.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            content.addView(resetHolder, new FrameLayout.LayoutParams(1, 1));
        }
        resetHolder.addView(page.webView(), new FrameLayout.LayoutParams(size != null ? size[0] : content.getWidth(), size != null ? size[1] : content.getHeight()));
        page.load();
        final Prewarmed p = new Prewarmed(app, path, page, host);
        prewarmed = p;
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                // A touch-down that never became a tap (a touch and hold's menu, a scroll) lets it go.
                if (prewarmed == p) dropPrewarmed();
            }
        }, 3_000);
    }

    /**
     * A tap on a widget that does not open its app ({@code "opens": false}, or a widget-only app's): no screen, no
     * prewarm; it counts as the person seeing the app (its widgets' NEW goes). Main thread.
     */
    void tappedWithoutOpen(String app, String widget) {
        sync.noteFromHost("tap " + app + "/" + widget + ": the widget does not open its app");
        markSeenSoon(app);
    }

    /**
     * A tap on a widget-only app's fallback icon (none of its widgets on the tab): they all come back, as Show Widget
     * for each. Main thread.
     */
    void showAllWidgets(final String app) {
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.showAllWidgets(app);
                sync.markSeen(app);
            }
        });
    }

    private void markSeenSoon(final String app) {
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.markSeen(app);
            }
        });
    }

    /** The prewarmed page of {@code app} at {@code path} (taken: the caller owns it now), or null. Main thread. */
    Prewarmed takePrewarmed(String app, String path) {
        Prewarmed p = prewarmed;
        if (p == null || !p.app.equals(app) || !eq(p.path, path) || SystemClock.elapsedRealtime() - p.at > 3_000) return null;
        prewarmed = null;
        return p;
    }

    /** The card hands its page to the screen it goes full screen in (taken by {@link RelayAppScreen} as a prewarmed page). */
    void handOff(Prewarmed p) {
        dropPrewarmed();
        prewarmed = p;
    }

    /** nav: the launcher's recents, written on the apps lane (a file write per use). */
    void noteAppUsed(final String app) {
        onLane(() -> recents.appUsed(app));
    }

    void noteWidgetUsed(final String app, final String widget) {
        onLane(() -> recents.widgetUsed(app, widget));
    }

    /** An app's card came up: it counts as the app being open (badges, the browsing context). Main thread. */
    void cardOpened(RelayAppCard c) {
        // nav: one card at a time (a chat's and the Apps tab's).
        RelayAppCard chatCard = RelayChatAppCard.currentCard();
        if (chatCard != null && chatCard != c && chatCard.isOpen()) chatCard.collapseNow();
        if (card != null && card != c && card.isOpen()) card.collapseNow();
        card = c;
        final String app = c.appId;
        noteAppUsed(app); // nav: the launcher's recents
        if (c.item.type == org.relaychat.agent.apps.GridItem.Type.WIDGET) noteWidgetUsed(app, c.item.widget);
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.markSeen(app);
            }
        });
        AppSummary a = sync.app(app);
        owner.browsing.appUsed(app, a != null ? a.name : app, a != null ? a.botName() : "", true);
    }

    /**
     * The card handed its page to a screen that has registered it ({@link #screenOpened}): the app stays open (its kept
     * hidden pages, the browsing context), the card is just no longer its owner. Main thread.
     */
    void cardHandedOff(RelayAppCard c) {
        if (card == c) card = null;
    }

    /** The card no longer owns its page and the app closes with it (collapsed). Main thread. */
    void cardClosed(RelayAppCard c) {
        if (card == c) card = null;
        widgets.appClosed(c.appId);
        if (screenOf(c.appId) == null) appNative.appClosed(c.appId);
        AppSummary a = sync.app(c.appId);
        owner.browsing.appUsed(c.appId, a != null ? a.name : c.appId, a != null ? a.botName() : "", false);
    }

    void dropPrewarmed() {
        Prewarmed p = prewarmed;
        prewarmed = null;
        if (p != null) p.page.destroy();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** The app's screen on the stack, newest first (main thread). */
    RelayAppScreen screenOf(String app) {
        for (int i = screens.size() - 1; i >= 0; i--) {
            RelayAppScreen s = screens.get(i);
            if (s.appId.equals(app) && s.isOpen()) return s;
        }
        return null;
    }

    /** The app screen that is the top fragment, or null (main thread). */
    static RelayAppScreen topScreen() {
        BaseFragment f = LaunchActivity.getSafeLastFragment();
        return f instanceof RelayAppScreen && ((RelayAppScreen) f).isOpen() ? (RelayAppScreen) f : null;
    }

    void screenOpened(RelayAppScreen s) {
        screens.add(s);
        final String app = s.appId;
        noteAppUsed(app); // nav: the launcher's recents
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.markSeen(app);
            }
        });
        AppSummary a = sync.app(app);
        owner.browsing.appUsed(app, a != null ? a.name : app, a != null ? a.botName() : "", true);
    }

    void screenClosed(RelayAppScreen s) {
        screens.remove(s);
        // The app may have changed its storage: its widgets refresh (onRefresh, or a reload behind the snapshot).
        widgets.appClosed(s.appId);
        if (screenOf(s.appId) == null) {
            // The app's last screen: its kept hidden pages go (iOS: with the app's last screen).
            appNative.appClosed(s.appId);
        }
        AppSummary a = sync.app(s.appId);
        owner.browsing.appUsed(s.appId, a != null ? a.name : s.appId, a != null ? a.botName() : "", false);
    }

    // MARK: AgentHost.Apps (the session's runner thread)

    @Override
    public String botOf(String appId) {
        AppSummary a = sync.app(appId);
        return a != null ? a.botUserId : null;
    }

    @Override
    public String nameOf(String appId) {
        AppSummary a = sync.app(appId);
        return a != null ? a.name : "";
    }

    @Override
    public String headOf(String appId) {
        AppSummary a = sync.app(appId);
        return a != null ? a.head : null;
    }

    @Override
    public String cachedVersion(String appId) {
        AppSnapshot s = sync.headSnapshot(appId);
        return s != null ? s.version : "";
    }

    @Override
    public void pull(String reason) {
        lastPullReason = reason;
        sync.pull(reason);
        syncRelevance(reason);
    }

    @Override
    public boolean ensureVersion(String appId, String version) {
        return sync.ensureVersion(appId, version);
    }

    @Override
    public AgentHost.AppPage openScreen(final String appId) {
        return RelayMain.call(new Callable<AgentHost.AppPage>() {
            @Override
            public AgentHost.AppPage call() {
                RelayAppScreen s = screenOf(appId);
                if (s != null) return s.agentPage;
                // The app's card counts as the app being open.
                return card != null && card.appId.equals(appId) && card.isOpen() ? card.agentPage : null;
            }
        }, null);
    }

    @Override
    public AgentHost.AppPage show(final String appId) {
        final boolean[] promoted = {false};
        AgentHost.AppPage shown = RelayMain.call(new Callable<AgentHost.AppPage>() {
            @Override
            public AgentHost.AppPage call() {
                promoted[0] = card != null && card.appId.equals(appId) && card.isOpen();
                RelayAppScreen s = open(appId);
                return s != null ? s.agentPage : null;
            }
        }, null, 5_000);
        if (shown != null || !promoted[0]) return shown;
        // The card is on its way to full screen (its picture, then the screen): its screen, once it is there.
        long until = SystemClock.elapsedRealtime() + 3_000;
        while (SystemClock.elapsedRealtime() < until) {
            AgentHost.AppPage page = openScreen(appId);
            if (page instanceof RelayAppScreen.AgentPage) return page;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return openScreen(appId);
    }

    /** Where the app's widgets are on the tab: their size (shown in the tab). */
    java.util.Map<String, AppManifest.Size> placedWidgets(String appId) {
        java.util.Map<String, AppManifest.Size> placed = new java.util.HashMap<String, AppManifest.Size>();
        for (org.relaychat.agent.apps.GridItem item : sync.layout().items) {
            if (item.type == org.relaychat.agent.apps.GridItem.Type.WIDGET && item.app.equals(appId)) placed.put(item.widget, item.size);
        }
        return placed;
    }

    @Override
    public JsonArray widgetReports(String appId, String version, boolean background, long timeoutMs) {
        AppSnapshot snapshot = sync.snapshot(appId, version);
        if (snapshot == null) snapshot = sync.headSnapshot(appId);
        if (snapshot == null || snapshot.manifest().widgets.isEmpty()) {
            return null;
        }
        java.util.Map<String, AppManifest.Size> placed = placedWidgets(appId);
        if (background) {
            JsonArray out = new JsonArray();
            for (AppManifest.Widget w : snapshot.manifest().widgets) {
                AppManifest.Size size = placed.containsKey(w.id) ? placed.get(w.id) : w.defaultSize;
                out.add(org.relaychat.agent.apps.WidgetReports.background(w, size, placed.containsKey(w.id)));
            }
            return out;
        }
        return widgets.report(appId, version, placed, snapshot.manifest().widgets, timeoutMs);
    }

    @Override
    public byte[] widgetSheet(String appId) {
        AppSnapshot snapshot = sync.headSnapshot(appId);
        if (snapshot == null || snapshot.manifest().widgets.isEmpty()) return null;
        org.relaychat.agent.android.apps.WidgetTheme mine = RelayMain.call(new Callable<org.relaychat.agent.android.apps.WidgetTheme>() {
            @Override
            public org.relaychat.agent.android.apps.WidgetTheme call() {
                return widgetTheme();
            }
        }, org.relaychat.agent.android.apps.WidgetTheme.fallback(false));
        org.relaychat.agent.android.apps.WidgetTheme other = mine.other();
        org.relaychat.agent.android.apps.WidgetTheme[] themes = mine.dark ? new org.relaychat.agent.android.apps.WidgetTheme[]{other, mine}
                : new org.relaychat.agent.android.apps.WidgetTheme[]{mine, other};
        return widgets.contactSheet(appId, snapshot.manifest().widgets, placedWidgets(appId), themes);
    }

    // MARK: Offscreen snapshots (docs/relay-widget-snapshot.md)

    /** The current theme when it is the wanted one, else the other with the same accent. */
    org.relaychat.agent.android.apps.WidgetTheme snapshotTheme(boolean dark) {
        org.relaychat.agent.android.apps.WidgetTheme mine = RelayMain.call(new Callable<org.relaychat.agent.android.apps.WidgetTheme>() {
            @Override
            public org.relaychat.agent.android.apps.WidgetTheme call() {
                return widgetTheme();
            }
        }, org.relaychat.agent.android.apps.WidgetTheme.fallback(dark));
        return mine.dark == dark ? mine : mine.other();
    }

    @Override
    public AgentHost.Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, long timeoutMs) {
        return widgetSnapshot(appId, widget, size, darks, null, timeoutMs);
    }

    /** {@code widget_snapshot} with {@code face} (relevance SPEC.md §8): that face's relay.widget.relevance, evaluated now. */
    @Override
    public AgentHost.Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs) {
        return widgetSnapshotOf(appId, widget, size, darks, face, timeoutMs, 0);
    }

    private AgentHost.Snapshot widgetSnapshotOf(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs, long browseWaitMs) {
        JsonObject faceRelevance = null;
        if (face != null) {
            if (widget == null || widget.isEmpty()) return AgentHost.Snapshot.refused("bad_args", "face needs widget");
            try {
                faceRelevance = relevance.faceRelevance(appId, widget, face);
            } catch (RuntimeException e) {
                faceRelevance = null;
            }
            if (faceRelevance == null) return AgentHost.Snapshot.refused("bad_args", "widget " + widget + "'s relevance has no face " + face);
        }
        AppSnapshot snapshot = sync.headSnapshot(appId);
        if (snapshot == null) return AgentHost.Snapshot.refused("version_not_cached", "the device has no version of " + appId + " yet");
        java.util.List<AppManifest.Widget> specs = new java.util.ArrayList<AppManifest.Widget>();
        for (AppManifest.Widget w : snapshot.manifest().widgets) {
            if (widget == null || widget.isEmpty() || w.id.equalsIgnoreCase(widget)) specs.add(w);
        }
        if (snapshot.manifest().widgets.isEmpty()) return AgentHost.Snapshot.refused("no_widgets", appId + " declares no widgets (relay.json \"widgets\")");
        if (specs.isEmpty()) return AgentHost.Snapshot.refused("bad_args", appId + " has no widget " + widget);
        AppManifest.Size wanted = AppManifest.Size.of(size);
        java.util.Map<String, AppManifest.Size> placed = placedWidgets(appId);
        java.util.List<java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot>> columns = new java.util.ArrayList<java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot>>();
        JsonArray reports = new JsonArray();
        for (boolean dark : darks) {
            org.relaychat.agent.android.apps.WidgetTheme theme = snapshotTheme(dark);
            java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot> cells = new java.util.ArrayList<org.relaychat.agent.android.apps.WidgetHost.Shot>();
            for (AppManifest.Widget spec : specs) {
                AppManifest.Size chosen = wanted != null ? wanted : placed.containsKey(spec.id) ? placed.get(spec.id) : spec.defaultSize;
                if (wanted != null && !spec.sizes.contains(wanted)) {
                    return AgentHost.Snapshot.refused("bad_args", "widget " + spec.id + " does not have size " + wanted.wire);
                }
                org.relaychat.agent.android.apps.WidgetHost.Shot shot = widgets.snapshotWidget(appId, spec, chosen, theme, timeoutMs, faceRelevance, browseWaitMs);
                shot.report.addProperty("shown_in_tab", placed.containsKey(spec.id));
                if (placed.containsKey(spec.id)) shot.report.addProperty("placed_size", placed.get(spec.id).wire);
                reports.add(shot.report);
                cells.add(shot);
            }
            columns.add(cells);
        }
        int[] px = new int[2];
        byte[] png = widgets.composeSheet(columns, darks, false, 1800, px);
        JsonObject report = new JsonObject();
        report.add("widgets", reports);
        return new AgentHost.Snapshot(png, px[0], px[1], report);
    }

    @Override
    public boolean supportsRelevance() {
        return true;
    }

    /** {@code relevance_explain} (relevance SPEC.md §8): evaluated in memory; nothing written. The session's lane. */
    @Override
    public JsonObject relevanceExplain(JsonObject args) {
        return relevance.explainCommand(args, relevanceSurfaces());
    }

    /** {@code relevance_snapshot} (relevance SPEC.md §8): composed in memory and drawn offscreen; nothing written or shown. */
    @Override
    public AgentHost.Snapshot relevanceSnapshot(JsonObject args, long timeoutMs) {
        return RelayRelevanceSnapshot.render(this, args, timeoutMs);
    }

    /** The tab's layout as shown, every app's bot and name, the live Hub widgets in the person's order, this device. */
    org.relaychat.agent.relevance.RelevanceAccount.Surfaces relevanceSurfaces() {
        org.relaychat.agent.relevance.RelevanceAccount.Surfaces s = new org.relaychat.agent.relevance.RelevanceAccount.Surfaces();
        org.relaychat.agent.apps.LayoutState layout = sync.layout();
        s.layout = layout.displayItems();
        for (AppSummary a : sync.apps()) {
            s.bots.put(a.id, a.botUserId != null ? a.botUserId : a.id);
            s.names.put(a.id, a.name);
            s.widgets.put(a.id, layout.widgets(a.id));
        }
        s.tablet = largestDisplaySmallestWidthDp(ApplicationLoader.applicationContext.getResources().getConfiguration()) >= 600;
        org.telegram.relay.hub.RelayHub hub = org.telegram.relay.hub.RelayHub.of(account);
        if (hub != null) {
            long now = relevance.clock.wallMs();
            java.util.List<org.relaychat.agent.hub.HubWidget> live = new java.util.ArrayList<org.relaychat.agent.hub.HubWidget>();
            for (org.relaychat.agent.hub.HubWidget w : hub.store.widgets()) if (!w.muted && !w.expired(now)) live.add(w);
            org.relaychat.agent.hub.HubLayout hl = hub.store.layout();
            s.hubSmart = hl.smart();
            s.hubPrevious = hl.lastShown();
            for (org.relaychat.agent.hub.HubLayout.Tile t : hl.arrange(live, now, org.relaychat.agent.hub.WidgetRelevance.DEFAULT)) {
                org.relaychat.agent.hub.HubWidget w = t.widget;
                String personSize = hl.sizeOverride(w.id);
                if (personSize != null && !w.allowsSize(personSize)) personSize = null;
                s.hub.add(new org.relaychat.agent.relevance.RelevanceAccount.HubEntry(w.bot, w.slug, w.title, w.sizes, w.size, personSize));
            }
        }
        JsonObject report = relevance.engine.deviceReport(android.os.Build.MODEL);
        if (report.has("device")) s.device = report.getAsJsonObject("device");
        return s;
    }

    @Override
    public AgentHost.Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs) {
        return appSnapshot(appId, path, darks, full, timeoutMs, 0);
    }

    // MARK: The hidden tab's debugging (app_log, app_browse_debug, snapshots with browse: true)

    @Override
    public org.relaychat.agent.helpers.ActivityLog activityLog() {
        return appNative.helpers.activityLog();
    }

    @Override
    public org.relaychat.agent.session.AgentHost.Apps.LiveTiles appLiveState(String appId, boolean picture) {
        org.relaychat.agent.android.apps.WidgetHost.LiveState state = widgets.liveState(appId, picture);
        return new org.relaychat.agent.session.AgentHost.Apps.LiveTiles(state.tiles, state.jpeg);
    }

    @Override
    public java.util.List<String> appsOf(String botUserId) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (botUserId == null) return out;
        for (AppSummary a : sync.apps()) if (botUserId.equals(a.botUserId)) out.add(a.id);
        return out;
    }

    @Override
    public org.relaychat.agent.helpers.NativeHelpers.DebugRun browseDebug(String appId, org.relaychat.agent.helpers.BrowseDebug.Request request,
                                                                          org.relaychat.agent.agentcalls.AgentCalls.Cancel cancel) {
        return appNative.debugBrowse(appId, request, cancel);
    }

    /** The snapshot's activity-log entries ({@code native}), made since {@code sinceWall} by the snapshot's pages. */
    private void addNative(AgentHost.Snapshot shot, String appId, long sinceWall) {
        if (shot == null) return;
        shot.report.add("native", org.relaychat.agent.helpers.ActivityLog.json(
                appNative.helpers.activityLog().since(appId, sinceWall, org.relaychat.agent.helpers.NativeHelpers.ORIGIN_SNAPSHOT)));
    }

    @Override
    public AgentHost.Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs, long browseWaitMs) {
        long since = System.currentTimeMillis();
        AgentHost.Snapshot shot = widgetSnapshotOf(appId, widget, size, darks, face, timeoutMs, browseWaitMs);
        if (browseWaitMs > 0) addNative(shot, appId, since);
        return shot;
    }

    @Override
    public AgentHost.Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs, long browseWaitMs) {
        long since = System.currentTimeMillis();
        if (sync.headSnapshot(appId) == null) return AgentHost.Snapshot.refused("version_not_cached", "the device has no version of " + appId + " yet");
        java.util.List<java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot>> columns = new java.util.ArrayList<java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot>>();
        JsonObject page = null;
        JsonArray errors = new JsonArray();
        for (boolean dark : darks) {
            org.relaychat.agent.android.apps.WidgetHost.Shot shot = widgets.snapshotPage(appId, path, dark, full, timeoutMs, browseWaitMs);
            if (page == null) page = shot.report;
            if (shot.report.has("errors")) for (com.google.gson.JsonElement e : shot.report.getAsJsonArray("errors")) if (!errors.contains(e)) errors.add(e);
            java.util.List<org.relaychat.agent.android.apps.WidgetHost.Shot> cells = new java.util.ArrayList<org.relaychat.agent.android.apps.WidgetHost.Shot>();
            cells.add(shot);
            columns.add(cells);
        }
        if (page != null && darks.length > 1) {
            page.addProperty("theme", "both");
            page.add("errors", errors);
        }
        boolean rendered = page != null && page.has("rendered") && page.get("rendered").getAsBoolean();
        int[] px = new int[2];
        byte[] png = rendered ? widgets.composeSheet(columns, darks, true, 1600, px) : null;
        JsonObject report = new JsonObject();
        report.add("page", page);
        if (page != null && page.has("title")) report.addProperty("title", page.get("title").getAsString());
        AgentHost.Snapshot shot = new AgentHost.Snapshot(png, px[0], px[1], report);
        if (browseWaitMs > 0) addNative(shot, appId, since);
        return shot;
    }

    @Override
    public boolean hasPage(String appId) {
        // The head this device has (app_open may just have fetched it), else what the layout read.
        AppSnapshot s = sync.headSnapshot(appId);
        return s != null ? s.manifest().page : sync.hasPage(appId);
    }

    @Override
    public boolean showsWidgetsOf(String appId) {
        if (ApplicationLoader.mainInterfacePaused || !widgets.tabVisible()) return false;
        for (org.relaychat.agent.apps.GridItem item : sync.layout().items) {
            if (item.type == org.relaychat.agent.apps.GridItem.Type.WIDGET && item.app.equals(appId)) return true;
        }
        return false;
    }

    // MARK: Logout

    /** Logout: the account's apps cache and its WebView profile go (the screens closed with the coordinator). */
    static void deleteFor(final String userId) {
        if (userId == null) return;
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), "relay-apps/" + safe(userId));
        deleteTree(dir);
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                // After the screens and reset pages closed (stop() posted them before): WebView refuses a profile in use.
                boolean deleted = AppProfiles.delete(safe(userId));
                Log.i(TAG, "logout: apps cache deleted, profile " + AppProfiles.profileName(safe(userId)) + (deleted ? " deleted" : " not deleted (none, or in use)"));
            }
        }, 300);
    }

    private static void deleteTree(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        if (f.exists() && !f.delete()) Log.w(TAG, "not deleted: " + f);
    }

    // MARK: Debug

    JsonObject debugState() {
        JsonObject o = sync.debugState();
        o.addProperty("badgeCount", sync.badgeCount());
        o.addProperty("offline", sync.lastSyncFailed());
        o.addProperty("lastPullReason", lastPullReason);
        o.addProperty("multiProfile", AppProfiles.multiProfile());
        o.addProperty("blockedWorkers", AppProfiles.blockedWorkers);
        o.addProperty("profile", AppProfiles.multiProfile() ? AppProfiles.profileName(safe(userId)) : "default (host-encoded " + AppProfiles.hostTag(safe(userId)) + ")");
        o.addProperty("cacheDir", "files/" + cache.dir);
        o.addProperty("elapsedMs", SystemClock.elapsedRealtime());
        o.add("relevance", relevance.debugState());
        o.add("background", RelayBackgroundTabs.debugState());
        return o;
    }

    // MARK: Relevance (design P3)

    /** After a pull (lane): every app's head lock (idempotent), then the relevance sync. */
    void syncRelevance(String reason) {
        for (AppSummary a : sync.apps()) relevance.onHead(a.id, a.headVersion());
        relevance.engine.setForeground(!ApplicationLoader.mainInterfacePaused);
        relevance.sync(android.os.Build.MODEL, reason);
    }

    /** The open pages of a widget (main thread): its live widget pages; the faces redraw from the new verdicts. */
    private void pushRelevanceToPages(java.util.Set<String> targets) {
        for (String t : targets) {
            if (!t.startsWith("widget:") || t.indexOf('/') < 0) continue;
            final String app = t.substring(7, t.indexOf('/')), widget = t.substring(t.indexOf('/') + 1);
            final List<AppWebPage> pages = widgets.pagesOf(app, widget);
            if (pages.isEmpty()) continue;
            onLane(new Runnable() {
                @Override
                public void run() {
                    final String json = org.relaychat.agent.apps.Util.toJson(relevance.widgetRelevance(app, widget, "apps"));
                    RelayMain.post(() -> {
                        for (AppWebPage p : pages) p.dispatchRelevance(json);
                    });
                }
            });
        }
    }

    /** {@code relay.event}, {@code relay.state.*}, {@code relay.widget.*} from a page (main thread; answered from the lane). */
    private void handleRelevance(final AppWebPage.NativeCall call) {
        onLane(new Runnable() {
            @Override
            public void run() {
                JsonObject out = new JsonObject();
                try {
                    out = relevanceRequest(call);
                } catch (RuntimeException e) {
                    out.addProperty("ok", false);
                    out.addProperty("error", "failed");
                    out.addProperty("message", String.valueOf(e.getMessage()));
                }
                call.answer(out, null, null);
            }
        });
    }

    private JsonObject relevanceRequest(AppWebPage.NativeCall call) {
        JsonObject req = call.message.has("request") && call.message.get("request").isJsonObject() ? call.message.getAsJsonObject("request") : new JsonObject();
        String op = org.relaychat.agent.apps.Util.str(req, "op");
        String app = call.appId, widget = call.widget;
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        if (op == null) op = "";
        org.relaychat.agent.relevance.RelevanceEngine.Target target = widget != null
                ? org.relaychat.agent.relevance.RelevanceEngine.Target.widget(app, widget, app, app, null) : null;
        switch (op) {
            case "event": {
                JsonObject props = req.has("props") && req.get("props").isJsonObject() ? req.getAsJsonObject("props") : null;
                String why = relevance.pageEvent(app, widget, org.relaychat.agent.apps.Util.str(req, "type"), props);
                if (why != null) return refused(why, "relay.event: " + why);
                out.add("value", com.google.gson.JsonNull.INSTANCE);
                return out;
            }
            case "state.get": {
                Object v = relevance.store.state(app).get(org.relaychat.agent.apps.Util.str(req, "key"));
                out.add("value", org.relaychat.agent.relevance.Relex.toJson(v));
                return out;
            }
            case "state.all": {
                out.add("value", org.relaychat.agent.relevance.Relex.toJson(relevance.store.state(app)));
                return out;
            }
            case "state.set": {
                String key = org.relaychat.agent.apps.Util.str(req, "key");
                String why = relevance.store.putState(app, key, req.get("value"));
                if (why != null) return refused(why, "relay.state.set: " + why);
                final String json = org.relaychat.agent.apps.Util.toJson(stateDetail(app));
                RelayMain.post(() -> dispatchStateTo(call.appId, json));
                out.add("value", com.google.gson.JsonNull.INSTANCE);
                return out;
            }
            case "widget.relevance": {
                if (widget == null) return refused("not_a_widget", "relay.widget.relevance is for widget pages");
                out.add("value", relevance.widgetRelevance(app, widget, "apps"));
                return out;
            }
            case "widget.snooze": {
                if (target == null) return refused("not_a_widget", "relay.widget.snooze is for widget pages");
                long now = relevance.clock.wallMs();
                long until = req.has("until") && !req.get("until").isJsonNull() ? req.get("until").getAsLong()
                        : req.has("ms") && !req.get("ms").isJsonNull() ? now + req.get("ms").getAsLong() : relevance.person.tomorrowMorning(now);
                relevance.engine.snooze(target, until);
                out.addProperty("value", until);
                return out;
            }
            case "widget.dismiss": {
                if (target == null) return refused("not_a_widget", "relay.widget.dismiss is for widget pages");
                relevance.engine.dismiss(target);
                out.add("value", com.google.gson.JsonNull.INSTANCE);
                return out;
            }
            case "widget.done": {
                if (widget == null) return refused("not_a_widget", "relay.widget.done is for widget pages");
                JsonObject props = req.has("props") && req.get("props").isJsonObject() ? req.getAsJsonObject("props") : null;
                String why = relevance.pageEvent(app, widget, widget + ".done", props);
                if (why != null) return refused(why, "relay.widget.done: " + why);
                out.add("value", com.google.gson.JsonNull.INSTANCE);
                return out;
            }
            default:
                return refused("bad_args", "unknown relevance request " + op);
        }
    }

    private static JsonObject refused(String error, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", error);
        o.addProperty("message", message);
        return o;
    }

    private JsonObject stateDetail(String app) {
        JsonObject d = new JsonObject();
        d.add("state", org.relaychat.agent.relevance.Relex.toJson(relevance.store.state(app)));
        return d;
    }

    /** {@code relay:state} in the app's open pages (main thread). */
    private void dispatchStateTo(String app, String json) {
        for (RelayAppScreen s : screens) if (s.appId.equals(app) && s.page() != null) s.page().dispatchState(json);
        if (card != null && card.appId.equals(app) && card.page() != null) card.page().dispatchState(json);
        for (AppWebPage p : widgets.pagesOf(app, null)) p.dispatchState(json);
    }

    /** A link of an app or one of its widgets that did not open, for its bot ({@code app_log}, kind link). */
    void logLinkNotOpened(String app, String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
        org.relaychat.agent.helpers.ActivityLog.Entry entry = new org.relaychat.agent.helpers.ActivityLog.Entry(System.currentTimeMillis(),
                "link", "app", why.code).url(url);
        entry.message = why.reason;
        appNative.helpers.activityLog().append(app, entry);
    }
}
