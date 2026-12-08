package org.telegram.relay.agent;

import android.util.Log;
import android.view.ViewGroup;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.android.apps.BackgroundTabPages;
import org.relaychat.agent.apps.AppSnapshot;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.ActivityLog;
import org.relaychat.agent.helpers.BackgroundTabs;
import org.relaychat.agent.session.Clock;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * Background tabs in Relay (docs relay-background-tabs.md; iOS {@code RelayAgentBackgroundTabs}): installs the
 * process's pool ({@link BackgroundTabPages}) with the apps of every account (the owner is the account's index), sends
 * its {@code relay:background} events to the app's open pages, its expanded card and its widgets, keeps
 * {@link RelayBackgroundTabsService} and the indicator ({@link RelayBackgroundTabsIndicator}) in step, and closes tabs
 * on Relay's lifecycle: app deletion, sign-out, account switch, a new head, a memory trim; the activity's end keeps
 * them (detached) for the next one.
 */
final class RelayBackgroundTabs {
    static final String TAG = "RelayBgTabs";
    private static boolean installed;

    private RelayBackgroundTabs() {
    }

    /** Once per process (from the first account's apps). */
    static synchronized void install(Clock clock) {
        if (installed) return;
        installed = true;
        BackgroundTabPages.install(ApplicationLoader.applicationContext, new BackgroundTabPages.Host() {
            @Override
            public ViewGroup hostView() {
                LaunchActivity a = LaunchActivity.instance;
                return a != null && !a.isFinishing() ? (ViewGroup) a.findViewById(android.R.id.content) : null;
            }

            @Override
            public List<String> declared(String owner, String appId) {
                RelayApps apps = apps(owner);
                if (apps == null || apps.sync.app(appId) == null) return null;
                AppSnapshot head = apps.sync.headSnapshot(appId);
                return head != null ? head.manifest().background : null;
            }

            @Override
            public ActivityLog activityLog(String owner) {
                RelayApps apps = apps(owner);
                return apps != null ? apps.appNative.helpers.activityLog() : null;
            }

            @Override
            public BackgroundTabs.Listener listener() {
                return LISTENER;
            }
        }, clock);
    }

    static BackgroundTabs tabs() {
        return BackgroundTabPages.tabs();
    }

    static RelayApps apps(String owner) {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.of(Integer.parseInt(owner));
            return c != null ? c.apps : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The app's name for the person (its id when unknown). */
    static String appName(String owner, String appId) {
        RelayApps apps = apps(owner);
        AppSummary a = apps != null ? apps.sync.app(appId) : null;
        return a != null && a.name != null && !a.name.isEmpty() ? a.name : appId;
    }

    private static final BackgroundTabs.Listener LISTENER = new BackgroundTabs.Listener() {
        @Override
        public void event(final String owner, final String appId, JsonObject detail) {
            final String json = Util.toJson(detail);
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    dispatch(owner, appId, json);
                }
            });
        }

        @Override
        public void changed() {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    RelayBackgroundTabsIndicator.refresh();
                    RelayBackgroundTabsService.sync();
                }
            });
        }
    };

    /** {@code relay:background} on every open surface of the app: its screens, its card, its widget pages (main thread). */
    static void dispatch(String owner, String appId, String json) {
        RelayApps apps = apps(owner);
        if (apps == null) return;
        List<AppWebPage> pages = new ArrayList<AppWebPage>();
        for (RelayAppScreen s : apps.screens) if (s.appId.equals(appId) && s.page() != null) pages.add(s.page());
        if (apps.card != null && apps.card.appId.equals(appId) && apps.card.page() != null) pages.add(apps.card.page());
        pages.addAll(apps.widgets.pagesOf(appId, null));
        String script = "try { window.dispatchEvent(new CustomEvent('relay:background', {detail: " + json + "})) } catch (e) {}; 0";
        for (AppWebPage p : pages) {
            try {
                if (p.webView() != null) p.webView().evaluateJavascript(script, null);
            } catch (RuntimeException e) {
                Log.w(TAG, "event to " + appId, e);
            }
        }
    }

    // MARK: Relay's lifecycle

    /** The app was deleted (here, elsewhere, by its bot: both reach {@link RelayApps#removed}). */
    static void appRemoved(final int account, final String appId) {
        final BackgroundTabs t = tabs();
        if (t != null) BackgroundTabPages.work(() -> t.appRemoved(String.valueOf(account), appId));
    }

    /** A new head: tabs using a capability it dropped go. */
    static void headChanged(final int account, final String appId) {
        final BackgroundTabs t = tabs();
        if (t != null && t.count() > 0) BackgroundTabPages.work(() -> t.headChanged(String.valueOf(account), appId));
    }

    /** The account's session stopped (sign-out, or its coordinator replaced): its tabs go. */
    static void accountStopped(final int account) {
        final BackgroundTabs t = tabs();
        if (t != null && t.count() > 0) BackgroundTabPages.work(() -> t.ownerGone(String.valueOf(account)));
    }

    /** Another account took the screen: the other accounts' tabs go. */
    static void accountSelected(final int account) {
        final BackgroundTabs t = tabs();
        if (t != null && t.count() > 0) BackgroundTabPages.work(() -> t.ownerSelected(String.valueOf(account)));
    }

    /**
     * onTrimMemory: RUNNING_LOW / MODERATE close idle tabs that do not play; RUNNING_CRITICAL / COMPLETE every tab
     * that does not play. UI_HIDDEN and BACKGROUND are not memory warnings.
     */
    static void trimMemory(int level) {
        final BackgroundTabs t = tabs();
        if (t == null || t.count() == 0) return;
        boolean warning = level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE;
        if (!warning) return;
        final boolean critical = level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE;
        BackgroundTabPages.work(() -> {
            int n = t.trimMemory(critical);
            if (n > 0) Log.i(TAG, "memory trim " + level + ": closed " + n + " background tab(s)");
        });
    }

    /** LaunchActivity.onResume: the pages come to this activity's root, the indicator shows. */
    static void resumed() {
        BackgroundTabPages.reattach();
        RelayBackgroundTabsIndicator.refresh();
        // Relay is in front: a service a tab needs but that could not start in the background starts now.
        RelayBackgroundTabsService.sync();
    }

    /** LaunchActivity.onDestroy: the pages on that activity leave it (kept), the indicator goes with it. */
    static void activityDestroyed() {
        BackgroundTabPages.detach();
        RelayBackgroundTabsIndicator.activityDestroyed();
    }

    // MARK: The person

    static void stop(final BackgroundTabs.View v) {
        final BackgroundTabs t = tabs();
        if (t != null) BackgroundTabPages.work(() -> t.stop(v.owner, v.app, v.name));
    }

    static void stopAll() {
        final BackgroundTabs t = tabs();
        if (t != null) BackgroundTabPages.work(t::stopAll);
    }

    static void toggle(final BackgroundTabs.View v) {
        final BackgroundTabs t = tabs();
        if (t != null) BackgroundTabPages.work(() -> t.personMedia(v.owner, v.app, v.name, "toggle"));
    }

    static void media(final BackgroundTabs.View v, final String action) {
        final BackgroundTabs t = tabs();
        if (t != null) BackgroundTabPages.work(() -> t.personMedia(v.owner, v.app, v.name, action));
    }

    /** Show page: the tab's address in Relay's browser (the person's session: how they sign in again). Main thread. */
    static void showPage(BackgroundTabs.View v) {
        LaunchActivity a = LaunchActivity.instance;
        if (a == null || v.url == null || v.url.isEmpty()) return;
        org.telegram.messenger.browser.Browser.openUrl(a, v.url);
    }

    /** Open app: the app's screen. Main thread. */
    static void openApp(BackgroundTabs.View v) {
        RelayApps apps = apps(v.owner);
        if (apps != null) apps.open(v.app);
    }

    /** The app's tabs (its menus' item). */
    static List<BackgroundTabs.View> tabsOf(int account, String appId) {
        List<BackgroundTabs.View> out = new ArrayList<BackgroundTabs.View>();
        BackgroundTabs t = tabs();
        if (t == null) return out;
        for (BackgroundTabs.View v : t.views()) if (v.owner.equals(String.valueOf(account)) && v.app.equals(appId)) out.add(v);
        return out;
    }

    /** "Stop Background Tab" ("… Tabs (2)") in the app's menus while it has one (the capsule's ⋯, the tile's long-press). */
    static ItemOptions addMenuItem(ItemOptions menu, final RelayApps apps, final String appId) {
        if (apps == null) return menu;
        final int n = tabsOf(apps.account, appId).size();
        if (n == 0) return menu;
        final BackgroundTabs t = tabs();
        return menu.add(org.telegram.messenger.R.drawable.msg_cancel, n == 1 ? "Stop Background Tab" : "Stop Background Tabs (" + n + ")",
                () -> BackgroundTabPages.work(() -> t.stopApp(String.valueOf(apps.account), appId)));
    }

    /** The debug state's {@code background}. */
    static JsonObject debugState() {
        JsonObject o = BackgroundTabPages.debugState();
        o.addProperty("service", RelayBackgroundTabsService.running);
        o.addProperty("service_types", RelayBackgroundTabsService.types);
        return o;
    }
}
