package org.telegram.relay.agent;

import android.graphics.Rect;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.FrameLayout;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.PageStoppedView;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.web.BotWebViewContainer;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The person's own pages after their renderer died (the agent's last-resort terminate of a stuck shared renderer, or a
 * crash): the dead WebView goes, a fresh blank one takes its place (so Telegram's browser keeps a live view to talk to),
 * and "This page stopped — Reload" covers it. Reload loads the old address in that WebView. Never a blank page, never
 * Telegram's "Chrome crashed" alert, the browser stays where it was (shown or minimized). Agent pages are not handled
 * here (the session closes them). Main thread.
 *
 * <p>Independent review (Important 4): the view goes with any other load in that container (the person typed another
 * address, a link) and with the container's WebView destroy, not only with its own Reload; the view is found as the
 * container's child, and the registry is keyed weakly by the view (a map from the container to its child view kept
 * the container alive through the child's parent reference).
 */
final class RelayPageStopped {
    private static final String TAG = "RelayAgent";
    /** Every stopped view shown now (weak keys; the container holds its view, nothing here holds the container). */
    private static final Map<PageStoppedView, Boolean> SHOWN = new WeakHashMap<PageStoppedView, Boolean>();
    private static int stoppedCount;
    private static int reloadCount;
    private static String lastReloadUrl = "";

    private RelayPageStopped() {
    }

    /** BWVC's onRenderProcessGone of a browser page: true = handled here (a person's page). */
    static boolean onRenderGone(BotWebViewContainer container, WebView dead, String why) {
        if (container == null || dead == null || isAgents(dead)) return false;
        if (container.getWebView() != dead) {
            // Already replaced (the detached sweep came first): the dead view only has to go.
            destroyQuietly(dead);
            return true;
        }
        String url = null;
        try {
            url = dead.getUrl();
        } catch (Throwable ignored) {
        }
        if (url == null || url.startsWith("data:")) url = "";
        PageStoppedView already = find(container);
        if (url.isEmpty() && already != null) {
            // The blank WebView put in a stopped page's place died too (the shared renderer ended again before the
            // person tapped Reload): Reload keeps the page's own address (iOS review #5: measured, a second crash left
            // "This page stopped" with no address, and Reload did nothing).
            url = already.url();
        }
        if (dead.getParent() instanceof ViewGroup) ((ViewGroup) dead.getParent()).removeView(dead);
        destroyQuietly(dead);
        container.resetWebView();
        try {
            // A blank, live WebView in its place: Telegram's browser code keeps a view to ask (back, title, …).
            container.checkCreateWebView();
        } catch (Throwable t) {
            Log.e(TAG, "page stopped: new WebView", t);
        }
        show(container, url, why);
        stoppedCount++;
        Log.w(TAG, "a person's page stopped (" + why + "): " + url);
        return true;
    }

    private static void destroyQuietly(WebView w) {
        try {
            w.destroy();
        } catch (Throwable ignored) {
        }
    }

    /** An agent's page (never released to the person): the session closes it. */
    private static boolean isAgents(WebView w) {
        return w instanceof RelayAgentWebView && !((RelayAgentWebView) w).isPersonsPage();
    }

    /** The stopped view over {@code container}, or null. */
    static PageStoppedView find(BotWebViewContainer container) {
        if (container == null) return null;
        for (int i = container.getChildCount() - 1; i >= 0; i--) {
            if (container.getChildAt(i) instanceof PageStoppedView) return (PageStoppedView) container.getChildAt(i);
        }
        return null;
    }

    /** Another load in the container, or its WebView destroyed: the stopped view goes (no reload). */
    static void dismiss(BotWebViewContainer container) {
        PageStoppedView v = find(container);
        if (v == null) return;
        SHOWN.remove(v);
        AndroidUtilities.removeFromParent(v);
        dismissCount++;
        Log.i(TAG, "a stopped page's view went (another load or the page's end): " + v.url());
    }

    private static int dismissCount;

    private static void show(final BotWebViewContainer container, final String url, String why) {
        PageStoppedView old = find(container);
        if (old != null) {
            SHOWN.remove(old);
            AndroidUtilities.removeFromParent(old);
        }
        final PageStoppedView v = new PageStoppedView(container.getContext(), RelayAgentUi.theme(), url, why, new Runnable() {
            @Override
            public void run() {
                reload(container);
            }
        });
        container.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        v.bringToFront();
        SHOWN.put(v, Boolean.TRUE);
    }

    /** Reload: the stopped view goes and the old address loads in the container's (new) WebView. */
    static void reload(BotWebViewContainer container) {
        PageStoppedView v = find(container);
        if (v == null) return;
        SHOWN.remove(v);
        AndroidUtilities.removeFromParent(v);
        reloadCount++;
        lastReloadUrl = v.url();
        if (!v.url().isEmpty()) container.loadUrl(UserConfig.selectedAccount, v.url());
        Log.w(TAG, "a stopped page reloads: " + v.url());
    }

    /**
     * After a terminate: browsers whose WebView lost its renderer without being told (a minimized one is detached) get
     * the stopped view too; agent pages are left to the session. Main thread.
     */
    static int sweep(Iterable<ArticleViewer> viewers, String why) {
        int n = 0;
        if (android.os.Build.VERSION.SDK_INT < 29
                || !androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.GET_WEB_VIEW_RENDERER)) {
            return 0;
        }
        for (ArticleViewer v : viewers) {
            if (v == null || v.pages == null || RelayAgentStage.entryOf(v) != null) continue;
            for (ArticleViewer.PageLayout page : v.pages) {
                if (page == null || !page.isWeb() || page.webViewContainer == null) continue;
                WebView w = page.webViewContainer.getWebView();
                if (w == null || isAgents(w) || find(page.webViewContainer) != null) continue;
                if (androidx.webkit.WebViewCompat.getWebViewRenderProcess(w) == null && w.getUrl() != null) {
                    if (onRenderGone(page.webViewContainer, w, why)) n++;
                }
            }
        }
        return n;
    }

    static JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("stoppedCount", stoppedCount);
        o.addProperty("reloadCount", reloadCount);
        o.addProperty("lastReloadUrl", lastReloadUrl);
        o.addProperty("dismissCount", dismissCount);
        o.addProperty("registered", SHOWN.size());
        JsonArray shown = new JsonArray();
        for (PageStoppedView v : new ArrayList<PageStoppedView>(SHOWN.keySet())) {
            if (v == null || !(v.getParent() instanceof BotWebViewContainer)) continue;
            JsonObject s = new JsonObject();
            s.addProperty("url", v.url());
            s.addProperty("onScreen", v.isShown());
            Rect r = v.reloadRect();
            if (r != null) s.add("reloadRect", RelayAgentUi.rect(r));
            shown.add(s);
        }
        o.add("pages", shown);
        return o;
    }

    /** Debug fallback: reloads every stopped page (tests tap the button; this is for cleanup). */
    static int reloadAll() {
        int n = 0;
        for (PageStoppedView v : new ArrayList<PageStoppedView>(SHOWN.keySet())) {
            if (v == null || !(v.getParent() instanceof BotWebViewContainer)) continue;
            reload((BotWebViewContainer) v.getParent());
            n++;
        }
        return n;
    }
}
