package org.telegram.relay.agent;

import android.os.SystemClock;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebView;

import org.relaychat.agent.android.page.ScriptRuntime;

/**
 * The calls Telegram's code makes into the agent browser (each patch site is marked {@code // Relay} and stays one
 * line): browser WebViews get the document-start prelude, a renderer's death never takes the process with it, and a
 * destroyed activity ends every browser the agent knew.
 */
public final class RelayAgentHooks {
    private static final String TAG = "RelayAgent";
    /** Until when renderer deaths are the agent's own terminate of a frozen page (no "Chrome crashed" alert). */
    private static volatile long agentTerminateUntil;
    private static volatile int renderGoneCount;
    private static volatile String lastRenderGone = "";

    private RelayAgentHooks() {
    }

    /** BotWebViewContainer.setupWebView for a browser (not a Mini App) WebView, before it loads anything. */
    public static void onBrowserWebView(WebView webView) {
        try {
            RelayAgentCoordinator.configureRuntime();
            ScriptRuntime.onBrowserWebView(webView);
        } catch (Throwable t) {
            Log.e(TAG, "prelude", t);
        }
    }

    /** The agent is about to terminate a frozen page's renderer: the deaths that follow are expected. */
    static void agentTerminating() {
        agentTerminateUntil = SystemClock.elapsedRealtime() + 5_000;
    }

    /** Whether a renderer death now is the agent's own terminate (BWVC then closes quietly, no alert). */
    public static boolean isAgentTerminate() {
        return SystemClock.elapsedRealtime() < agentTerminateUntil;
    }

    /**
     * onRenderProcessGone of a WebView that had no handler (WebInstantView, PhotoViewerWebView, WebPlayerView,
     * WebviewActivity): Android kills the whole process when a live WebView's client does not handle it, and all
     * WebViews of the app may share one renderer (docs/relay/AGENT-BROWSER.md §8.2). The dead view is taken out and
     * destroyed; true = handled.
     */
    public static boolean onRenderProcessGone(WebView view, String where) {
        renderGoneCount++;
        lastRenderGone = where + (isAgentTerminate() ? " (agent terminate)" : "");
        Log.w(TAG, "renderer gone in " + lastRenderGone);
        try {
            if (view.getParent() instanceof ViewGroup) {
                ((ViewGroup) view.getParent()).removeView(view);
            }
            view.destroy();
        } catch (Throwable t) {
            Log.e(TAG, "render gone cleanup", t);
        }
        return true;
    }

    /** BWVC's handler noted a death too (it closes its page itself). */
    public static void noteRenderGone(String where) {
        renderGoneCount++;
        lastRenderGone = where + (isAgentTerminate() ? " (agent terminate)" : "");
        Log.w(TAG, "renderer gone in " + lastRenderGone);
    }

    static int renderGoneCount() {
        return renderGoneCount;
    }

    static String lastRenderGone() {
        return lastRenderGone;
    }

    /**
     * BWVC's onReceivedHttpAuthRequest for a browser page: the native sign-in dialog (main thread); false lets WebView
     * cancel as before.
     */
    public static boolean onHttpAuthRequest(WebView view, android.webkit.HttpAuthHandler handler, String host, String realm) {
        try {
            return RelayHttpAuth.onRequest(view, handler, host, realm);
        } catch (Throwable t) {
            Log.e(TAG, "http auth", t);
            return false;
        }
    }

    /**
     * ArticleViewer.Sheet.dismiss(true): the browser goes into the tab strip. The agent never minimizes, so this is the
     * person's own gesture (or the debug remote standing in for it).
     */
    public static void onBrowserMinimized(org.telegram.ui.ArticleViewer viewer) {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (c != null) c.browsing.minimized(viewer);
            RelayAgentCoordinator.browserMinimized(viewer, true);
        } catch (Throwable t) {
            Log.e(TAG, "minimized", t);
        }
    }

    /** BottomSheetTabs.openTab of a browser: it comes back on top. */
    public static void onBrowserRestored(org.telegram.ui.ArticleViewer viewer) {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (c != null) c.browsing.restored(viewer);
            RelayAgentCoordinator.browserMinimized(viewer, false);
        } catch (Throwable t) {
            Log.e(TAG, "restored", t);
        }
    }

    /**
     * LaunchActivity.onDestroy: the keep-alive service may keep the process (and the sessions) alive, but every browser
     * is gone with the activity (docs/relay/AGENT-BROWSER.md §8.4).
     */
    public static void onActivityDestroyed() {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.of(org.telegram.messenger.UserConfig.selectedAccount);
            if (c != null) c.browsing.activityDestroyed();
        } catch (Throwable t) {
            Log.e(TAG, "browsing on destroy", t);
        }
        RelayAgentCoordinator.browsersGone("the activity was destroyed");
    }

    // MARK: Sign-in popups (docs/relay/AGENT-BROWSER.md §4.9, §15)

    /**
     * BWVC.onCreateWindow with the in-app browser on: {@code popup} is the second browser Telegram made over the page
     * of {@code opener} (before its WebView exists: nothing may load into it before {@code setWebView}). Main thread.
     */
    public static void onPopupOpened(org.telegram.ui.ArticleViewer popup, WebView opener) {
        try {
            org.telegram.ui.ArticleViewer openerViewer = RelayBrowserHost.notePopup(popup, opener);
            Log.i(TAG, "popup opened over " + (openerViewer != null ? "a browser" : "an unknown web view"));
            if (openerViewer != null) RelayAgentCoordinator.popupOpened(popup, openerViewer);
        } catch (Throwable t) {
            Log.e(TAG, "popup opened", t);
        }
    }

    // MARK: Browsing context (docs/relay/AGENT-BROWSER.md §5 B3, §11)

    /** ArticleViewer.updateTitle: the browser's address or title may have changed (main thread). */
    public static void onBrowserPage(org.telegram.ui.ArticleViewer viewer) {
        try {
            if (viewer == null || viewer.sheet == null) return;
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (c != null) c.browsing.pageChanged(viewer);
        } catch (Throwable t) {
            Log.e(TAG, "browser page", t);
        }
    }

    /**
     * ArticleViewer.destroy() (every way a browser closes ends there): true when the destroy waits for the page's text
     * to be kept and will run again by itself (at most 2.5 s later); the caller returns at once.
     */
    public static boolean beforeBrowserDestroy(org.telegram.ui.ArticleViewer viewer) {
        try {
            // A popup closed (window.close(), the person, the bot): its opener is the session's page again (§4.9).
            if (viewer != null && RelayBrowserHost.openerViewer(viewer) != null) RelayAgentCoordinator.popupClosed(viewer);
        } catch (Throwable t) {
            Log.e(TAG, "popup closed", t);
        }
        boolean waits = false;
        try {
            if (viewer == null || viewer.sheet == null) return false;
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            waits = c != null && c.browsing.beforeDestroy(viewer);
            return waits;
        } catch (Throwable t) {
            Log.e(TAG, "browser destroy", t);
            return false;
        } finally {
            if (!waits) markPagesGone(viewer);
        }
    }

    /**
     * The browser's WebViews are destroyed now: a destroyed WebView never answers, so the agent's calls into them end
     * at once (the page is gone, not frozen: a popup that closed itself after an agent's click, B8).
     */
    private static void markPagesGone(org.telegram.ui.ArticleViewer viewer) {
        try {
            if (viewer == null || viewer.pages == null) return;
            for (org.telegram.ui.ArticleViewer.PageLayout page : viewer.pages) {
                if (page != null && page.isWeb()) ScriptRuntime.markGone(page.getWebView());
            }
        } catch (Throwable t) {
            Log.e(TAG, "pages gone", t);
        }
    }

    /** LaunchActivity.onPause: the person leaves Relay; the live browser's text is kept. */
    public static void onAppPaused() {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.of(org.telegram.messenger.UserConfig.selectedAccount);
            if (c != null) c.browsing.appPaused();
        } catch (Throwable t) {
            Log.e(TAG, "browsing on pause", t);
        }
        try {
            // relay.agent: the tell outbox is sent when Relay goes to the background (iOS: a background task).
            RelayAgentCoordinator.onBackground();
        } catch (Throwable t) {
            Log.e(TAG, "outbox on pause", t);
        }
    }

    /** LaunchActivity.switchToAccount: the selected account changed (presence for it, §8.1). */
    public static void onAccountSelected(int account) {
        try {
            RelayAgentCoordinator.onAccountSelected(account);
        } catch (Throwable t) {
            Log.e(TAG, "account selected", t);
        }
    }

    /** LaunchActivity.onTrimMemory / onLowMemory: idle kept hidden pages of relay.browse go. */
    public static void onTrimMemory(int level) {
        try {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) RelayAgentCoordinator.onTrimMemory();
        } catch (Throwable t) {
            Log.e(TAG, "trim memory", t);
        }
    }

    /** LaunchActivity.onResume: Relay is in front again; the selected account's bot apps are pulled (B4). */
    public static void onAppResumed() {
        try {
            RelayAgentCoordinator.onForeground();
        } catch (Throwable t) {
            Log.e(TAG, "apps on resume", t);
        }
    }

    /** "Clear Browsing History" in the browser's menu (WebActionBar): what bots could learn, and Telegram's history. */
    public static void onClearBrowsingHistory(org.telegram.ui.ArticleViewer viewer) {
        try {
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (c != null) {
                c.browsing.clear();
            } else {
                org.telegram.ui.web.BrowserHistory.clearHistory();
            }
        } catch (Throwable t) {
            Log.e(TAG, "clear browsing history", t);
        }
    }

    /** Logout: the account's browsing context file goes (the coordinator stopped with RelayLive). */
    public static void onLoggedOut(String userId) {
        try {
            RelayBrowsing.deleteFor(userId);
        } catch (Throwable t) {
            Log.e(TAG, "browsing context delete", t);
        }
        try {
            // The account's bot apps: their cache and their WebView profile (§8.10).
            RelayApps.deleteFor(userId);
        } catch (Throwable t) {
            Log.e(TAG, "apps delete", t);
        }
    }

    /** The menu item exists only where an agent session runs (always in Relay; false keeps Telegram's menu). */
    public static boolean hasBrowsingHistory() {
        return RelayAgentCoordinator.of(org.telegram.messenger.UserConfig.selectedAccount) != null;
    }
}
