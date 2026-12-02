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
            RelayAgentCoordinator.browserMinimized(viewer, true);
        } catch (Throwable t) {
            Log.e(TAG, "minimized", t);
        }
    }

    /** BottomSheetTabs.openTab of a browser: it comes back on top. */
    public static void onBrowserRestored(org.telegram.ui.ArticleViewer viewer) {
        try {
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
        RelayAgentCoordinator.browsersGone("the activity was destroyed");
    }
}
