package org.relaychat.agent.android.apps;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.android.page.BrowserUserAgent;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.BrowseRequest;
import org.relaychat.agent.helpers.HiddenPage;
import org.relaychat.agent.page.AgentPage;
import org.relaychat.agent.page.PageFrozenException;
import org.relaychat.agent.session.Clock;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A WebView off screen for {@code relay.browse} (docs/relay/AGENT-BROWSER.md §4.6; iOS {@code RelayAppHiddenPage}): on
 * the browser's (default) profile, so it has the person's sign-ins; the browser's user agent; laid out at the window's
 * size inside a 1 px holder (alpha 0.01, no touches, hidden from accessibility) attached to the activity's content root,
 * so Chromium does not throttle it (§4.0: rAF runs at full rate for any attached WebView). Media never plays by itself,
 * links to other apps are cancelled, a new window opens in the same page ({@code setSupportMultipleWindows(false)}).
 * The agent's page runtime ({@link ScriptRuntime}, the document-start prelude) observes it: settle, blockers, and the
 * app's function, whose value is collected by polling (no page-reachable native channel on a website, §8.6).
 *
 * <p>Created and closed on the main thread; the {@link HiddenPage} methods block a helper thread.
 */
public final class HiddenWebPage implements HiddenPage {
    private static final String TAG = "RelayNative";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final WebView webView;
    private final FrameLayout holder;
    private final ScriptRuntime runtime;
    private final AgentPage agent;
    private volatile String loadedUrl;
    private volatile int status;
    private volatile boolean crashed;
    private volatile boolean closed;
    private final Object loadLock = new Object();
    private CountDownLatch loadLatch;
    private String loadOutcome;

    /** Main thread. {@code host}: the activity's content root. */
    @SuppressLint("SetJavaScriptEnabled")
    public HiddenWebPage(Context context, ViewGroup host, Clock clock) {
        webView = new WebView(context);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // A hidden page never plays sound by itself.
        s.setMediaPlaybackRequiresUserGesture(true);
        // A new window (target=_blank, window.open) opens in the same page.
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setUserAgentString(BrowserUserAgent.transform(s.getUserAgentString()));
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        webView.setFocusable(false);
        webView.setFocusableInTouchMode(false);
        webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        webView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return true;
            }
        });
        // The agent's prelude at document start, as on every browser WebView.
        ScriptRuntime.onBrowserWebView(webView);
        runtime = ScriptRuntime.of(webView);
        agent = new AgentPage(runtime, clock);
        webView.setWebViewClient(new Client());
        webView.setWebChromeClient(new WebChromeClient());
        holder = new FrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                return false;
            }
        };
        holder.setAlpha(0.01f);
        holder.setClickable(false);
        holder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        int w = Math.max(host.getWidth(), 320);
        int h = Math.max(host.getHeight(), 480);
        holder.addView(webView, new FrameLayout.LayoutParams(w, h));
        host.addView(holder, new FrameLayout.LayoutParams(1, 1));
    }

    public WebView webView() {
        return webView;
    }

    private final class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            String scheme = request.getUrl().getScheme() != null ? request.getUrl().getScheme().toLowerCase(Locale.ROOT) : "";
            // Never another app (intent:, market:, tel:, a custom scheme) from a hidden page.
            return !(scheme.equals("http") || scheme.equals("https") || scheme.equals("about") || scheme.equals("data") || scheme.equals("blob"));
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && !url.startsWith("about:")) finishLoad(null);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request.isForMainFrame()) {
                String why = String.valueOf(error.getDescription());
                if (why.contains("ERR_ABORTED")) return; // replaced by another navigation
                finishLoad(why);
            }
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            super.onReceivedHttpError(view, request, response);
            if (request.isForMainFrame()) status = response.getStatusCode();
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // §8.2: handled (the process lives); the page is broken and closed after its call.
            crashed = true;
            Log.w(TAG, "hidden page: renderer gone");
            finishLoad("the page's renderer ended");
            main.post(new Runnable() {
                @Override
                public void run() {
                    close();
                }
            });
            return true;
        }
    }

    private void finishLoad(String outcome) {
        synchronized (loadLock) {
            if (loadLatch != null) {
                loadOutcome = outcome;
                loadLatch.countDown();
                loadLatch = null;
            }
        }
    }

    private <T> T onMain(final Callable<T> body, T fallback, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return body.call();
            } catch (Exception e) {
                return fallback;
            }
        }
        final Object[] out = {fallback};
        final CountDownLatch latch = new CountDownLatch(1);
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = body.call();
                } catch (Exception ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    // MARK: HiddenPage

    @Override
    public String load(final String url, long timeoutMs) {
        if (closed || crashed) return "the page is closed";
        CountDownLatch latch = new CountDownLatch(1);
        synchronized (loadLock) {
            if (loadLatch != null) {
                loadOutcome = "replaced";
                loadLatch.countDown();
            }
            loadLatch = latch;
            loadOutcome = null;
        }
        loadedUrl = url;
        status = 0;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!closed) webView.loadUrl(url);
            }
        });
        boolean done;
        try {
            done = latch.await(Math.max(500, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = false;
        }
        if (!done) {
            synchronized (loadLock) {
                if (loadLatch == latch) loadLatch = null;
            }
            return "timeout";
        }
        synchronized (loadLock) {
            return loadOutcome;
        }
    }

    @Override
    public String loadedUrl() {
        return loadedUrl;
    }

    @Override
    public void settle(long timeoutMs) {
        if (closed || crashed) return;
        agent.waitForSettle(350, timeoutMs);
    }

    @Override
    public boolean check(BrowseRequest.WaitFor waitFor, JsonArray args, long timeoutMs) {
        if (closed || crashed) return false;
        String body;
        if (waitFor.selector != null) {
            body = "try { return !!document.querySelector(" + Util.toJson(new JsonPrimitive(waitFor.selector)) + "); } catch (e) { return false; }";
        } else {
            body = "try { return !!(await (\n" + waitFor.function + "\n)(..." + Util.toJson(args) + ")); } catch (e) { return false; }";
        }
        try {
            JsonElement r = runtime.evalAsync(body, Math.max(1_000, timeoutMs));
            return r.isJsonObject() && Util.bool(r.getAsJsonObject(), "ok", false) && AgentPage.isTrue(r.getAsJsonObject().get("value"));
        } catch (PageFrozenException e) {
            return false;
        }
    }

    @Override
    public List<String> blockers() {
        return agent.blockers();
    }

    @Override
    public boolean isFrozen() {
        return agent.isFrozen();
    }

    @Override
    public boolean isCrashed() {
        return crashed || closed;
    }

    @Override
    public RunOutcome run(String source, JsonArray args, long timeoutMs) {
        if (closed || crashed) return RunOutcome.failed("page_crashed", "the page's renderer ended", null);
        long ms = Math.max(500, timeoutMs);
        // iOS RelayAppHiddenPage.run: await fn(...args); the value JSON.stringify'd in the page (spliced into the answer
        // unparsed); a throw is script_error with its stack; the page-side timer answers timeout at `ms`.
        String body = "const __relayFn = (\n" + source + "\n);\n"
                + "const __relayArgs = " + Util.toJson(args) + ";\n"
                + "const __relayRun = async () => {\n"
                + "  try {\n"
                + "    const v = await __relayFn(...__relayArgs);\n"
                + "    let s;\n"
                + "    try { s = JSON.stringify(v === undefined ? null : v); } catch (e) { return {error: 'not_serializable', message: 'the value cannot be JSON: ' + String(e && e.message || e)}; }\n"
                + "    return {value: s === undefined ? 'null' : s};\n"
                + "  } catch (e) {\n"
                + "    return {error: 'script_error', message: String(e && e.message || e), stack: String(e && e.stack || '')};\n"
                + "  }\n"
                + "};\n"
                + "return await Promise.race([__relayRun(), new Promise((r) => setTimeout(() => r({error: 'timeout', message: 'fn did not finish within " + ms + " ms'}), " + ms + "))]);";
        JsonElement r;
        try {
            r = runtime.evalAsync(body, ms + 3_000);
        } catch (PageFrozenException e) {
            return RunOutcome.frozen();
        }
        if (crashed) return RunOutcome.failed("page_crashed", "the page's renderer ended", null);
        if (!r.isJsonObject()) return RunOutcome.failed("script_error", "no answer from the page", null);
        JsonObject o = r.getAsJsonObject();
        if (!Util.bool(o, "ok", false)) {
            String error = Util.str(o, "error");
            if ("syntax".equals(error)) return RunOutcome.failed("script_error", "fn's source did not run (a SyntaxError?)", null);
            if ("timeout".equals(error)) return RunOutcome.failed("timeout", "fn did not finish within " + ms + " ms", null);
            return RunOutcome.failed("script_error", error != null ? error : "failed", null);
        }
        JsonElement v = o.get("value");
        if (v == null || !v.isJsonObject()) return RunOutcome.failed("script_error", "no answer from the page", null);
        JsonObject out = v.getAsJsonObject();
        String json = Util.str(out, "value");
        if (json != null) return RunOutcome.value(json);
        return RunOutcome.failed(Util.str(out, "error") != null ? Util.str(out, "error") : "script_error",
                Util.str(out, "message") != null ? Util.str(out, "message") : "failed", Util.str(out, "stack"));
    }

    @Override
    public String url() {
        return onMain(new Callable<String>() {
            @Override
            public String call() {
                return closed ? null : webView.getUrl();
            }
        }, null, 2_000);
    }

    @Override
    public String title() {
        return onMain(new Callable<String>() {
            @Override
            public String call() {
                return closed ? null : webView.getTitle();
            }
        }, null, 2_000);
    }

    @Override
    public int status() {
        int s = status;
        return s != 0 ? s : (loadedUrl != null && !crashed ? 200 : 0);
    }

    @Override
    public void close() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    close();
                }
            });
            return;
        }
        if (closed) return;
        closed = true;
        finishLoad("closed");
        webView.stopLoading();
        if (holder.getParent() instanceof ViewGroup) ((ViewGroup) holder.getParent()).removeView(holder);
        holder.removeAllViews();
        webView.destroy();
    }

    @Override
    public JsonObject debugState() {
        JsonObject o = onMain(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject p = new JsonObject();
                p.addProperty("url", closed ? "" : String.valueOf(webView.getUrl()));
                p.addProperty("in_window", webView.isAttachedToWindow());
                p.addProperty("frame", webView.getWidth() + "x" + webView.getHeight());
                p.addProperty("holder", holder.getWidth() + "x" + holder.getHeight());
                p.addProperty("holder_alpha", holder.getAlpha());
                p.addProperty("visibility", webView.getWindowVisibility() == View.VISIBLE ? "visible" : "not visible");
                return p;
            }
        }, new JsonObject(), 2_000);
        o.addProperty("crashed", crashed);
        o.addProperty("frozen", runtime.isFrozen());
        o.addProperty("earlyPrelude", runtime.earlyPrelude);
        return o;
    }

    /** The host part of a URL (for logs). */
    static String host(String url) {
        Uri u = url != null ? Uri.parse(url) : null;
        return u != null && u.getHost() != null ? u.getHost() : "";
    }

    static boolean isApi(int level) {
        return Build.VERSION.SDK_INT >= level;
    }
}
