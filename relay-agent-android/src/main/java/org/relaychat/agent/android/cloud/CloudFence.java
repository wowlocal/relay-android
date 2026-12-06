package org.relaychat.agent.android.cloud;

import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The fence on the phone (docs relay-cloud-handoff.md, "What moves" step 4 and finding 9): from the commit (or 2 s
 * after the sync socket went down), a fenced task page is paused. Android has no content rule list, so the host's
 * {@code shouldInterceptRequest} answers every request of a fenced WebView with an empty 204 (main frame, subresources,
 * fetch and XHR alike), and the sync hooks hold new fetch/XHR calls in the page ({@link CloudWebPage#pause}). WebSocket
 * frames and service-worker fetches are not reached by either (a page that keeps a socket open keeps it).
 */
public final class CloudFence {
    private static final Map<WebView, String> FENCED = Collections.synchronizedMap(new WeakHashMap<WebView, String>());
    private static volatile int blocked;

    private CloudFence() {
    }

    /** Fences ({@code why}: commit, socket) or lets go of a page. Any thread. */
    public static void fence(WebView webView, boolean on, String why) {
        if (webView == null) return;
        if (on) FENCED.put(webView, why != null ? why : "fenced");
        else FENCED.remove(webView);
        CloudWebPage.of(webView).pause(on);
    }

    /**
     * The commit's fence, awaited (never on the main thread): every request of the page answered 204 from now, and its
     * new fetch/XHR held in the page once this returns (CloudCommitSequence step 1).
     */
    public static boolean fenceAndWait(WebView webView, String why, long timeoutMs) {
        if (webView == null) return false;
        FENCED.put(webView, why != null ? why : "fenced");
        return CloudWebPage.of(webView).pauseNow(true, timeoutMs);
    }

    public static boolean isFenced(WebView webView) {
        return webView != null && FENCED.containsKey(webView);
    }

    /** {@code shouldInterceptRequest} (a WebView thread): an empty 204 for a fenced page, else null (load as usual). */
    public static WebResourceResponse intercept(WebView webView) {
        if (webView == null || !FENCED.containsKey(webView)) return null;
        blocked++;
        return empty();
    }

    /** An empty 204 (no body, no caching). */
    public static WebResourceResponse empty() {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", headers, new ByteArrayInputStream(new byte[0]));
    }

    public static int blockedCount() {
        return blocked;
    }

    /** The fenced pages and why (debug). */
    public static List<String> describe() {
        List<String> out = new ArrayList<String>();
        synchronized (FENCED) {
            for (Map.Entry<WebView, String> e : FENCED.entrySet()) out.add(Integer.toHexString(System.identityHashCode(e.getKey())) + " " + e.getValue());
        }
        return out;
    }
}
