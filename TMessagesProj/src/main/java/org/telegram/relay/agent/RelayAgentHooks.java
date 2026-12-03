package org.telegram.relay.agent;

import android.os.SystemClock;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebView;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.web.BotWebViewContainer;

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
            if (webView instanceof RelayAgentWebView) {
                // An agent's offscreen page: native input on the stage, never requestFocus; no autoplay while staged.
                ScriptRuntime.of(webView).setAgentPage(true);
                webView.getSettings().setMediaPlaybackRequiresUserGesture(true);
                agentPageDenials(webView);
            }
        } catch (Throwable t) {
            Log.e(TAG, "prelude", t);
        }
    }

    /** Document-start script of an agent's page: no vibration (WebView has no switch for it; iOS review #8). */
    private static final String NO_VIBRATE = "(function(){try{var f=function(){return false;};"
            + "Object.defineProperty(Navigator.prototype,'vibrate',{value:f,writable:false,configurable:false});}catch(e){}})();";
    private static final java.util.Map<WebView, androidx.webkit.ScriptHandler> VIBRATE_DENIALS =
            new java.util.WeakHashMap<WebView, androidx.webkit.ScriptHandler>();

    /**
     * iOS review #8, deny by default: an agent's page starts muted (it is created to be staged; watching unmutes it)
     * and never vibrates the phone (navigator.vibrate is a no-op in every frame; a bot's native tap is a user gesture,
     * which is all Chromium asks for). Released to the person, the vibration comes back ({@link #personPage}).
     */
    private static void agentPageDenials(WebView webView) {
        try {
            if (RelayAgentStage.muteSupported()) androidx.webkit.WebViewCompat.setAudioMuted(webView, true);
        } catch (Throwable t) {
            Log.w(TAG, "mute", t);
        }
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                java.util.Set<String> all = new java.util.HashSet<String>();
                all.add("*");
                VIBRATE_DENIALS.put(webView, androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, NO_VIBRATE, all));
            }
        } catch (Throwable t) {
            Log.w(TAG, "no vibrate", t);
        }
    }

    /** An agent's page became the person's browser (Stop while watched): vibration as on any page again. */
    static void personPage(WebView webView) {
        androidx.webkit.ScriptHandler h = webView != null ? VIBRATE_DENIALS.remove(webView) : null;
        if (h != null) {
            try {
                h.remove();
            } catch (Throwable ignored) {
            }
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

    /**
     * BWVC's onRenderProcessGone of a browser page that is not an agent's: the person's page stays where it is with
     * "This page stopped — Reload" instead of closing or Telegram's alert (O4, the shared renderer). True = handled.
     */
    public static boolean personPageStopped(BotWebViewContainer container, WebView dead) {
        try {
            return RelayPageStopped.onRenderGone(container, dead, isAgentTerminate()
                    ? "Relay ended its web process to recover from an agent's page that stopped responding."
                    : "The page's web process ended.");
        } catch (Throwable t) {
            Log.e(TAG, "page stopped", t);
            return false;
        }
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
            RelayAgentPresence.activityDestroyed();
        } catch (Throwable t) {
            Log.e(TAG, "presence on destroy", t);
        }
        try {
            // Every staged and watched agent page closes with the activity (AGENT-OFFSCREEN §3.5).
            RelayAgentStage.activityDestroyed();
        } catch (Throwable t) {
            Log.e(TAG, "stage on destroy", t);
        }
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
        try {
            RelayAgentStage.onDestroyed(viewer);
        } catch (Throwable t) {
            Log.e(TAG, "stage destroy", t);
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
            RelayAgentPresence.onPause();
        } catch (Throwable t) {
            Log.e(TAG, "presence on pause", t);
        }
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
        try {
            // The presence layer is installed and last (over every fragment), the pill as the session says.
            RelayAgentPresence.onResume();
        } catch (Throwable t) {
            Log.e(TAG, "presence on resume", t);
        }
        RelayAgentWatch.resumed();
    }

    /**
     * LaunchActivity.handleIntent, first: the agent's notification tap ({@code org.relaychat.AGENT_WATCH}) watches the
     * agent's page once the passcode is entered and no dialog is on top (review B2). True = handled.
     */
    public static boolean onAgentIntent(android.content.Intent intent) {
        try {
            return RelayAgentWatch.onIntent(intent);
        } catch (Throwable t) {
            Log.e(TAG, "agent intent", t);
            return false;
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

    // MARK: Offscreen (docs/relay/AGENT-OFFSCREEN.md §3)

    /** BotWebViewContainer.setupWebView for an agent's page: its non-focusable WebView (§3.3). */
    public static BotWebViewContainer.MyWebView newAgentWebView(android.content.Context context) {
        return new RelayAgentWebView(context);
    }

    /** ArticleViewer.open of an agent's page, in place of {@code sheet.show()}: onto the stage. */
    public static void stage(ArticleViewer viewer) {
        try {
            RelayAgentStage.stage(viewer);
        } catch (Throwable t) {
            Log.e(TAG, "stage", t);
        }
    }

    /**
     * First in Sheet.dismiss(tabs) (§5.4): for an agent's page held by a session, a minimize (swipe down, ⌄, any
     * programmatic minimize) or a Back unwatches; a staged page never minimizes and closes on any other dismiss; ✕ on a
     * watched page closes it as usual. True = handled (the dismiss stops here).
     */
    public static boolean onAgentSheetDismiss(ArticleViewer viewer, boolean tabs) {
        try {
            RelayAgentStage.Entry e = RelayAgentStage.entryOf(viewer);
            boolean back = viewer.sheet != null && viewer.sheet.relayBackDismiss;
            if (viewer.sheet != null) viewer.sheet.relayBackDismiss = false;
            if (e == null) return false;
            if (e.unwatching) return true;
            if (e.placement == RelayAgentStage.Placement.STAGED) {
                if (!tabs) RelayAgentStage.close(e);
                return true;
            }
            if (e.placement == RelayAgentStage.Placement.WATCHED && (tabs || back)) {
                RelayAgentStage.unwatch(e);
                return true;
            }
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "agent dismiss", t);
            return false;
        }
    }

    /** First in onAttachedBackPressed (review Important 1): while a bot drives its watched page, Back unwatches first. */
    public static boolean onAgentBack(ArticleViewer viewer) {
        try {
            RelayAgentStage.Entry e = RelayAgentStage.entryOf(viewer);
            if (e == null || e.placement != RelayAgentStage.Placement.WATCHED) return false;
            if (e.unwatching) return true;
            RelayAgentCoordinator c = RelayAgentCoordinator.of(e.account);
            if (c != null && c.session.personHasPageNow()) return false; // the person's Back navigates their page
            return RelayAgentStage.unwatch(e);
        } catch (Throwable t) {
            Log.e(TAG, "agent back", t);
            return false;
        }
    }

    /** BottomSheetTabDialog.dismiss (the dialog's system Back, review B2): an agent's page unwatches, not closes. */
    public static void onDialogBack(org.telegram.ui.ActionBar.BottomSheetTabsOverlay.Sheet sheet) {
        if (sheet instanceof ArticleViewer.Sheet) ((ArticleViewer.Sheet) sheet).relayBackDismiss = true;
    }

    /** The page belongs to an agent (staged or watched). */
    public static boolean isAgentPage(WebView webView) {
        return RelayAgentStage.entryOf(webView) != null;
    }

    /** True for a staged agent page: nothing on it may present UI (§3.6, deny by default). */
    public static boolean headless(WebView webView) {
        return webView instanceof RelayAgentWebView && RelayAgentStage.isStaged(webView);
    }

    /**
     * Review B1: the bot owns its agent page (a session holds it, the person does not have it), also between commands:
     * its visits stay out of the person's Recently Visited.
     */
    public static boolean botOwnsPage(WebView webView) {
        try {
            RelayAgentStage.Entry e = RelayAgentStage.entryOf(webView);
            if (e == null) return false;
            RelayAgentCoordinator c = RelayAgentCoordinator.of(e.account);
            return c != null && c.session.isBotDriving(c.screens.new Page(e.viewer));
        } catch (Throwable t) {
            return false;
        }
    }

    /** One line for the bot's next result ({@code dialogs}, §3.6). */
    static void noteDialog(WebView webView, String text) {
        RelayAgentStage.Entry e = RelayAgentStage.entryOf(webView);
        RelayAgentCoordinator c = e != null ? RelayAgentCoordinator.of(e.account) : null;
        Log.i(TAG, "staged page: " + text);
        if (c != null) c.session.pageDialog(text);
    }

    static String clip(String text) {
        if (text == null) return "";
        String t = text.replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]", "").replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    /**
     * shouldOverrideUrlLoading on a staged page (review B5): http(s) loads in the page (never openInExternalApp, which
     * starts the other app as a side effect); an intent: link with a web fallback loads the fallback; any other scheme
     * (tel:, mailto:, market:, an app's own) is cancelled and told.
     */
    public static boolean headlessUrl(WebView webView, String url) {
        String u = url.trim();
        android.net.Uri uri = android.net.Uri.parse(u);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(java.util.Locale.ROOT) : "";
        if (scheme.equals("http") || scheme.equals("https") || scheme.equals("about") || scheme.equals("data")
                || scheme.equals("blob") || scheme.equals("tonsite") || scheme.isEmpty()) {
            return false;
        }
        if (scheme.equals("intent")) {
            try {
                android.content.Intent intent = android.content.Intent.parseUri(u, android.content.Intent.URI_INTENT_SCHEME);
                String fallback = intent.getStringExtra("browser_fallback_url");
                if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://"))) {
                    noteDialog(webView, "link to another app: loaded its web fallback " + clip(fallback));
                    webView.loadUrl(fallback);
                    return true;
                }
            } catch (Throwable ignore) {
                // not an intent we can read: cancelled below
            }
        }
        noteDialog(webView, "link to another app cancelled: " + scheme);
        return true;
    }

    /** onJsAlert / Confirm / Prompt / BeforeUnload on a staged page (§3.6): answered at once, told once. */
    public static boolean headlessJs(WebView webView, String kind, String message, android.webkit.JsResult result) {
        if (!headless(webView)) return false;
        switch (kind) {
            case "alert":
                result.confirm();
                noteDialog(webView, "alert: " + clip(message));
                break;
            case "beforeunload":
                result.confirm();
                noteDialog(webView, "leave-page prompt answered Leave");
                break;
            default:
                result.cancel();
                noteDialog(webView, kind + " (cancelled): " + clip(message));
                break;
        }
        return true;
    }

    public static boolean headlessFileChooser(WebView webView, android.webkit.ValueCallback<android.net.Uri[]> callback) {
        if (!headless(webView)) return false;
        callback.onReceiveValue(null);
        noteDialog(webView, "file picker cancelled (only the person can choose files: hand_over)");
        return true;
    }

    public static boolean headlessGeolocation(WebView webView, String origin, android.webkit.GeolocationPermissions.Callback callback) {
        if (!headless(webView)) return false;
        callback.invoke(origin, false, false);
        noteDialog(webView, "location request denied");
        return true;
    }

    public static boolean headlessPermission(WebView webView, android.webkit.PermissionRequest request) {
        if (!headless(webView)) return false;
        String what = request.getResources() != null ? android.text.TextUtils.join(", ", request.getResources()) : "";
        request.deny();
        noteDialog(webView, "camera or microphone request denied" + (what.isEmpty() ? "" : ": " + what));
        return true;
    }

    public static boolean headlessDownload(WebView webView, String url, String contentDisposition, String mimeType) {
        if (!headless(webView)) return false;
        String file = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType);
        noteDialog(webView, "download not started: " + clip(file));
        return true;
    }

    /**
     * onRenderProcessGone of an agent's page, staged or watched: no alert (Telegram's "Aw, Snap! … consider updating
     * Android WebView" came up over a watched agent page, iOS review #5); the page closes and the bot is told once. A
     * page is never reloaded after a crash, so a page that crashes its renderer cannot loop: the bot's next open is the
     * only new load.
     */
    public static boolean headlessRenderGone(WebView webView) {
        if (!(webView instanceof RelayAgentWebView) || RelayAgentStage.entryOf(webView) == null) return false;
        agentCrashes++;
        noteDialog(webView, "the page crashed (its renderer is gone) and closed; it is not reloaded: open it again if you need it");
        return true;
    }

    private static volatile int agentCrashes;

    static int agentCrashes() {
        return agentCrashes;
    }

    /** BWVC.onCreateWindow of an agent's page: the popup is staged over it (§3.7). */
    public static boolean openAgentPopup(BotWebViewContainer.MyWebView opener, android.os.Message resultMsg, String fromUrl) {
        try {
            return RelayAgentStage.openPopup(opener, resultMsg, fromUrl);
        } catch (Throwable t) {
            Log.e(TAG, "agent popup", t);
            return false;
        }
    }

    /** The menu item exists only where an agent session runs (always in Relay; false keeps Telegram's menu). */
    public static boolean hasBrowsingHistory() {
        return RelayAgentCoordinator.of(org.telegram.messenger.UserConfig.selectedAccount) != null;
    }
}
