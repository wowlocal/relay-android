package org.telegram.relay.agent;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.stage.StageHolder;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ArticleViewer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * DEBUG probe for parallel agent tasks, phase 0 (the cap of live task pages, iOS-tasks doc "Measurements"): N extra
 * agent pages staged the way {@link RelayAgentStage} stages the account's page ({@code ArticleViewer.makeSheet},
 * {@code setRelayAgent}, {@code open} → {@code RelayAgentHooks.stage} → the {@link StageHolder} at window size,
 * resumed, muted, never focusable), but outside the stage's entries and every session: no bot, no queue, no presence,
 * no browsing context. Only the afatDebug debug remote calls it ({@code op=probe-*}). Main thread.
 */
final class RelayAgentStageProbe {
    private static final ArrayList<ArticleViewer> PAGES = new ArrayList<ArticleViewer>();
    /** Every viewer the probe made (weak), also while it closes: its hooks stay out of the session's paths. */
    private static final Set<ArticleViewer> EVER = Collections.newSetFromMap(new WeakHashMap<ArticleViewer, Boolean>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Runnable scroller;
    private static int scrollTicks;
    /** Each page's scrollY after its last scroll (the page answered: it scrolled). */
    private static final WeakHashMap<WebView, String> LAST_SCROLL_Y = new WeakHashMap<WebView, String>();

    private RelayAgentStageProbe() {
    }

    static boolean owns(ArticleViewer viewer) {
        return viewer != null && EVER.contains(viewer);
    }

    /** Opens or closes probe pages until there are {@code n}; page i loads {@code urls[i % urls.length]}. */
    static int ensure(int account, String[] urls, int n) {
        while (PAGES.size() > n) close(PAGES.remove(PAGES.size() - 1));
        while (PAGES.size() < n) {
            BaseFragment fragment = RelayAgentStage.sheetFragment();
            if (fragment == null || fragment.getParentActivity() == null) return -1;
            ArticleViewer viewer = ArticleViewer.makeSheet(fragment);
            viewer.setRelayAgent(account);
            EVER.add(viewer);
            PAGES.add(viewer);
            viewer.open(urls[(PAGES.size() - 1) % urls.length]);
        }
        return PAGES.size();
    }

    /** {@code RelayAgentStage.stage} for a probe viewer: the same placement, no entry. */
    static void stage(ArticleViewer viewer) {
        StageHolder holder = RelayAgentStage.holder();
        if (holder == null || viewer.sheet == null) {
            PAGES.remove(viewer);
            close(viewer);
            return;
        }
        holder.add(viewer.sheet.windowView);
        if (viewer.pages[0] != null) viewer.pages[0].resume();
        if (viewer.pages[1] != null) viewer.pages[1].resume();
        viewer.sheet.animateOpen(true, false, null);
        RelayAgentStage.markAgentRuntime(viewer);
        RelayAgentStage.audible(viewer, false);
    }

    static void closeAll() {
        scroll(false, 0, 0);
        while (!PAGES.isEmpty()) close(PAGES.remove(PAGES.size() - 1));
    }

    private static void close(ArticleViewer viewer) {
        if (viewer == null || viewer.sheet == null) return;
        StageHolder holder = RelayAgentStage.holder();
        if (holder != null) holder.remove(viewer.sheet.windowView);
        viewer.sheet.reset();
        viewer.sheet.dismissInstant();
    }

    /** As {@code RelayAgentStage.forceVisible} for a working account's pages. */
    static void forceVisible(boolean on) {
        for (ArticleViewer v : PAGES) {
            WebView w = RelayBrowserHost.webView(v);
            if (w instanceof RelayAgentWebView) ((RelayAgentWebView) w).setForceVisible(on);
        }
    }

    /** Every {@code periodMs}, each page scrolls by {@code dy} CSS px (back to the top at the end), as an agent's scroll. */
    static void scroll(boolean on, final long periodMs, final int dy) {
        if (scroller != null) {
            MAIN.removeCallbacks(scroller);
            scroller = null;
        }
        if (!on) return;
        scrollTicks = 0;
        final String js = "(function(){var e=document.scrollingElement||document.documentElement;"
                + "var max=Math.max(0,e.scrollHeight-innerHeight);if(scrollY+" + dy + ">=max)scrollTo(0,0);else scrollBy(0," + dy + ");"
                + "return Math.round(scrollY);})()";
        scroller = new Runnable() {
            @Override
            public void run() {
                if (scroller != this) return;
                scrollTicks++;
                for (ArticleViewer v : PAGES) {
                    WebView w = RelayBrowserHost.webView(v);
                    if (w != null) {
                        final WebView page = w;
                        w.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                LAST_SCROLL_Y.put(page, value);
                            }
                        });
                    }
                }
                MAIN.postDelayed(this, periodMs);
            }
        };
        MAIN.post(scroller);
    }

    /** The value of {@code code} (an expression) in page {@code index}, as evaluateJavascript returns it; null after 5 s. */
    static String eval(int index, String code) throws InterruptedException {
        final String[] out = {null};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final ArticleViewer v = index >= 0 && index < PAGES.size() ? PAGES.get(index) : null;
        final WebView w = RelayBrowserHost.webView(v);
        if (w == null) return null;
        final String js = code;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                w.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        out[0] = value;
                        latch.countDown();
                    }
                });
            }
        });
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        return out[0];
    }

    static JsonObject state() {
        JsonObject o = new JsonObject();
        JsonArray list = new JsonArray();
        for (ArticleViewer v : PAGES) {
            JsonObject j = new JsonObject();
            WebView w = RelayBrowserHost.webView(v);
            if (w != null) {
                j.addProperty("url", String.valueOf(w.getUrl()));
                j.addProperty("title", String.valueOf(w.getTitle()));
                j.addProperty("progress", w.getProgress());
                j.addProperty("size", w.getWidth() + "x" + w.getHeight());
                j.addProperty("attached", w.isAttachedToWindow());
                j.addProperty("focusable", w.isFocusable());
                j.addProperty("staged", RelayAgentStage.holder() != null && v.sheet != null && RelayAgentStage.holder().holds(v.sheet.windowView));
                if (w instanceof RelayAgentWebView) j.addProperty("forceVisible", ((RelayAgentWebView) w).isForceVisible());
                j.addProperty("audioMuted", RelayAgentStage.audioMuted(w));
                j.addProperty("lastScrollY", LAST_SCROLL_Y.get(w));
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 29
                            && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.GET_WEB_VIEW_RENDERER)) {
                        Object p = androidx.webkit.WebViewCompat.getWebViewRenderProcess(w);
                        j.addProperty("renderer", p != null ? Integer.toHexString(System.identityHashCode(p)) : "none");
                    }
                } catch (Throwable t) {
                    j.addProperty("renderer", "error " + t);
                }
            }
            list.add(j);
        }
        o.add("pages", list);
        o.addProperty("scrolling", scroller != null);
        o.addProperty("scrollTicks", scrollTicks);
        StageHolder holder = RelayAgentStage.holder();
        o.addProperty("holderChildren", holder != null ? holder.getChildCount() : -1);
        o.addProperty("stageEntries", RelayAgentStage.entries().size());
        return o;
    }
}
