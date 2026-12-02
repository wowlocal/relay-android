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
    /** Pages that reset an app's storage while it is not open (main thread). */
    private FrameLayout resetHolder;
    /** The latest pull's reason and when (debug). */
    volatile String lastPullReason = "";
    /** relay.fetch / relay.browse (B5): the browser's cookies, hidden pages in the activity's content root. */
    final org.relaychat.agent.android.apps.AppNative appNative;
    /** Where the app pages' native calls go: relay.agent to the account's {@link RelayAppAgent}, the rest to {@link #appNative}. */
    final AppWebPage.NativeHandler nativeHandler = new AppWebPage.NativeHandler() {
        @Override
        public void request(AppWebPage.NativeCall call) {
            if (call.op.equals("agent")) {
                owner.agent.handle(call);
            } else if (!appNative.handle(call)) {
                JsonObject o = new JsonObject();
                o.addProperty("ok", false);
                o.addProperty("error", "bad_args");
                o.addProperty("message", "unknown request " + call.op);
                call.answer(o, null, null);
            }
        }
    };

    RelayApps(RelayAgentCoordinator owner, String userId, PluginTransport transport, Clock clock) {
        this.owner = owner;
        this.account = owner.account;
        this.userId = userId;
        FileStore files = new FileStore.Dir(ApplicationLoader.applicationContext.getFilesDir());
        this.cache = new AppCache(files, safe(userId));
        this.sync = new AppSync(transport, cache, clock, this);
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
        this.lane = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "apps-" + owner.account);
                t.setDaemon(true);
                return t;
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
        lane.shutdownNow();
        appNative.stop();
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : new ArrayList<RelayAppScreen>(screens)) s.closeScreen();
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
            }
        });
    }

    /** {@code custom_org.relaychat.browser_app_changed}: a hint (socket thread). */
    void onEvent(final JsonObject data) {
        onLane(new Runnable() {
            @Override
            public void run() {
                sync.handleEvent(data);
            }
        });
    }

    boolean isDark() {
        return Theme.isCurrentThemeDark();
    }

    AppRouter.Source source() {
        return AppRouter.source(sync);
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
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : screens) {
                    if (s.appId.equals(app)) s.headChanged();
                }
            }
        });
    }

    @Override
    public void dataChanged(final String app) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (RelayAppScreen s : screens) {
                    if (s.appId.equals(app)) s.dataChanged();
                }
            }
        });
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
                return null;
            }
        }, null, 3_000);
        JsonObject r = resetHidden(app);
        sync.noteFromHost("storage of removed " + app + ": " + (r != null ? r.toString() : "reset page did not answer"));
    }

    @Override
    public void widgetForgotten(String app, String widget) {
        // Widgets are phase 7.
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
        JsonObject r;
        if (open != null && open.page() != null) {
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
        RelayAppScreen top = topScreen();
        if (top != null && top.appId.equals(app)) {
            return top;
        }
        BaseFragment last = LaunchActivity.getLastFragment();
        if (last == null || sync.app(app) == null) {
            return null;
        }
        RelayAppScreen screen = new RelayAppScreen(account, app);
        if (!last.presentFragment(screen)) {
            return null;
        }
        return screen;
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
                return s != null ? s.agentPage : null;
            }
        }, null);
    }

    @Override
    public AgentHost.AppPage show(final String appId) {
        return RelayMain.call(new Callable<AgentHost.AppPage>() {
            @Override
            public AgentHost.AppPage call() {
                RelayAppScreen s = open(appId);
                return s != null ? s.agentPage : null;
            }
        }, null, 5_000);
    }

    @Override
    public JsonArray widgetReports(String appId, String version, boolean background) {
        AppSnapshot snapshot = sync.snapshot(appId, version);
        if (snapshot == null) snapshot = sync.headSnapshot(appId);
        if (snapshot == null || snapshot.manifest().widgets.isEmpty()) {
            return null;
        }
        JsonArray out = new JsonArray();
        for (AppManifest.Widget w : snapshot.manifest().widgets) {
            JsonObject o = new JsonObject();
            o.addProperty("id", w.id);
            o.addProperty("size", w.defaultSize.wire);
            o.addProperty("rendered", false);
            o.addProperty("reason", background ? "relay in background" : "widgets are not rendered by Relay for Android yet");
            o.addProperty("shown_in_tab", false);
            out.add(o);
        }
        return out;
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
        return o;
    }
}
