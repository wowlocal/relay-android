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
 */
final class RelayPageStopped {
    private static final String TAG = "RelayAgent";
    private static final Map<BotWebViewContainer, PageStoppedView> SHOWN = new WeakHashMap<BotWebViewContainer, PageStoppedView>();
    private static int stoppedCount;
    private static int reloadCount;
    private static String lastReloadUrl = "";

    private RelayPageStopped() {
    }

    /** BWVC's onRenderProcessGone of a browser page: true = handled here (a person's page). */
    static boolean onRenderGone(BotWebViewContainer container, WebView dead, String why) {
        if (container == null || dead == null || dead instanceof RelayAgentWebView) return false;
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
        PageStoppedView already = SHOWN.get(container);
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

    private static void show(final BotWebViewContainer container, final String url, String why) {
        PageStoppedView old = SHOWN.get(container);
        if (old != null) AndroidUtilities.removeFromParent(old);
        final PageStoppedView v = new PageStoppedView(container.getContext(), RelayAgentUi.theme(), url, why, new Runnable() {
            @Override
            public void run() {
                reload(container);
            }
        });
        container.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        v.bringToFront();
        SHOWN.put(container, v);
    }

    /** Reload: the stopped view goes and the old address loads in the container's (new) WebView. */
    static void reload(BotWebViewContainer container) {
        PageStoppedView v = SHOWN.remove(container);
        if (v == null) return;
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
                if (w == null || w instanceof RelayAgentWebView || SHOWN.containsKey(page.webViewContainer)) continue;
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
        JsonArray shown = new JsonArray();
        for (Map.Entry<BotWebViewContainer, PageStoppedView> e : new ArrayList<Map.Entry<BotWebViewContainer, PageStoppedView>>(SHOWN.entrySet())) {
            JsonObject s = new JsonObject();
            s.addProperty("url", e.getValue().url());
            s.addProperty("onScreen", e.getValue().isShown());
            Rect r = e.getValue().reloadRect();
            if (r != null) s.add("reloadRect", RelayAgentUi.rect(r));
            shown.add(s);
        }
        o.add("pages", shown);
        return o;
    }

    /** Debug fallback: reloads every stopped page (tests tap the button; this is for cleanup). */
    static int reloadAll() {
        int n = 0;
        for (BotWebViewContainer c : new ArrayList<BotWebViewContainer>(SHOWN.keySet())) {
            reload(c);
            n++;
        }
        return n;
    }
}
