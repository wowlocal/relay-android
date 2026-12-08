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
import android.webkit.ConsoleMessage;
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

import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.relaychat.agent.android.page.BrowserUserAgent;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.BrowseRequest;
import org.relaychat.agent.helpers.Challenge;
import org.relaychat.agent.helpers.HiddenPage;
import org.relaychat.agent.page.AgentPage;
import org.relaychat.agent.page.PageFrozenException;
import org.relaychat.agent.session.Clock;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A WebView off screen for {@code relay.browse} (docs/relay/AGENT-BROWSER.md §4.6; iOS {@code RelayAppHiddenPage}): on
 * the browser's (default) profile, so it has the person's sign-ins ({@code session: 'shared'}: Relay's browser,
 * {@code BotWebViewContainer.MyWebView}, never calls {@code setProfile}, so both use the default profile and
 * {@code CookieManager.getInstance()}), or on a profile of its own ({@code session: 'isolated'}: {@code relay-hidden-<uuid>},
 * {@code WebViewFeature.MULTI_PROFILE}, deleted with the page; nothing of the person's cookies, storage or sign-ins);
 * the browser's user agent; laid out at the window's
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
    private volatile boolean loadFailed;
    private final Object loadLock = new Object();
    private CountDownLatch loadLatch;
    private String loadOutcome;
    /** The isolated page's own profile ({@code relay-hidden-<n>}, reserved and wiped for it), or null on the browser's. */
    private final String profileName;
    private final CookieManager cookies;
    /** What the page logged (console.*, uncaught errors): the last 50 {level, text}. */
    private final ArrayDeque<JsonObject> consoleLines = new ArrayDeque<JsonObject>();
    /** Told once (main thread) when the renderer went away: a background tab reports {@code crashed} at once. */
    private volatile Runnable onGone;

    public static final String ISOLATED_PREFIX = "relay-hidden-";
    /**
     * Isolated profiles are a pool: WebView never deletes a profile that was loaded in the running process (measured on
     * WebView 147: {@code deleteProfile} still threw "in use" 44 s after the page's WebView was destroyed), so a profile
     * per page would leave a browser context behind for every call. Instead {@code relay-hidden-0..3} (at most 4 hidden
     * pages at once) are reserved one per page and wiped before it starts and after it closes
     * ({@code WebStorageCompat.deleteBrowsingData}: cookies, storage, cache); all of them are deleted at the next start.
     */
    public static final int ISOLATED_POOL = 4;
    /** The reserved isolated profiles (main thread). */
    private static final Set<String> RESERVED = new HashSet<String>();
    private static boolean swept;

    /** The WebView can give a page a profile of its own ({@code session: 'isolated'}). */
    public static boolean isolatedSupported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
    }

    /** Main thread. {@code host}: the activity's content root. */
    public HiddenWebPage(Context context, ViewGroup host, Clock clock) {
        this(context, host, clock, BrowseRequest.SHARED);
    }

    /** Main thread. {@code session}: {@link BrowseRequest#SHARED}; an isolated page needs its reserved profile. */
    public HiddenWebPage(Context context, ViewGroup host, Clock clock, String session) {
        this(context, host, clock, session, null);
    }

    /**
     * Main thread. {@code session}: {@link BrowseRequest#SHARED} (the browser's default profile) or
     * {@link BrowseRequest#ISOLATED} on {@code isolatedProfile} ({@link #reserveIsolated}, wiped; set before anything else
     * is done with the WebView). Throws when an isolated page cannot have it, so nothing ever falls back to the person's
     * session.
     */
    public HiddenWebPage(Context context, ViewGroup host, Clock clock, String session, String isolatedProfile) {
        this(context, host, clock, session, isolatedProfile, false);
    }

    /**
     * {@code audio}: a background tab with the {@code audio} capability (docs relay-background-tabs.md §3): its media
     * may start without a gesture ({@code evaluateJavascript} is never one on Android; the tap rule on {@code open}
     * stands in). Every other hidden page needs a gesture, so it stays silent.
     */
    @SuppressLint("SetJavaScriptEnabled")
    public HiddenWebPage(Context context, ViewGroup host, Clock clock, String session, String isolatedProfile, boolean audio) {
        webView = new WebView(context);
        if (BrowseRequest.ISOLATED.equals(session)) {
            if (!isolatedSupported() || isolatedProfile == null) {
                webView.destroy();
                throw new IllegalStateException(isolatedProfile == null ? "no isolated profile reserved" : "no MULTI_PROFILE");
            }
            try {
                cookies = ProfileStore.getInstance().getOrCreateProfile(isolatedProfile).getCookieManager();
                WebViewCompat.setProfile(webView, isolatedProfile);
            } catch (RuntimeException e) {
                webView.destroy();
                releaseIsolated(isolatedProfile);
                throw e;
            }
            profileName = isolatedProfile;
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) webView.clearCache(true);
        } else {
            profileName = null;
            cookies = CookieManager.getInstance();
        }
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // A hidden page never plays sound by itself (a background tab with audio: its own media plays).
        s.setMediaPlaybackRequiresUserGesture(!audio);
        // A new window (target=_blank, window.open) opens in the same page.
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setUserAgentString(BrowserUserAgent.transform(s.getUserAgentString()));
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);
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
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                String level;
                switch (m.messageLevel()) {
                    case ERROR:
                        level = "error";
                        break;
                    case WARNING:
                        level = "warn";
                        break;
                    case DEBUG:
                    case TIP:
                        level = "debug";
                        break;
                    default:
                        level = "log";
                }
                JsonObject line = new JsonObject();
                line.addProperty("level", level);
                String text = String.valueOf(m.message());
                line.addProperty("text", text.length() > 500 ? text.substring(0, 500) : text);
                synchronized (consoleLines) {
                    consoleLines.add(line);
                    while (consoleLines.size() > 50) consoleLines.removeFirst();
                }
                return true;
            }
        });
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

    /** Main thread, once: run when the renderer goes away (before the page closes itself). */
    public void setOnGone(Runnable r) {
        onGone = r;
    }

    /**
     * Main thread: the holder moves to {@code host} (a background tab outlives its activity: kept while there is none,
     * attached to the next one's content root). Null: it leaves its parent (the activity was destroyed).
     */
    public void reattach(ViewGroup host) {
        if (closed || holder.getParent() == host) return;
        if (holder.getParent() instanceof ViewGroup) ((ViewGroup) holder.getParent()).removeView(holder);
        if (host != null) host.addView(holder, new FrameLayout.LayoutParams(1, 1));
    }

    /** Main thread: the view it is attached to, or null. */
    public ViewGroup attachedTo() {
        return holder.getParent() instanceof ViewGroup ? (ViewGroup) holder.getParent() : null;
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
                loadFailed = true;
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
            Runnable gone = onGone;
            if (gone != null) {
                try {
                    gone.run();
                } catch (RuntimeException e) {
                    Log.w(TAG, "hidden page: onGone", e);
                }
            }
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
        loadFailed = false;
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

    /**
     * The main document's HTTP status: the document's own ({@code performance}'s navigation entry,
     * {@code responseStatus}), else the last main-frame HTTP error, else 200 after a load that did not fail; 0 unknown.
     */
    @Override
    public int status() {
        if (!closed && !crashed && !agent.isFrozen() && loadedUrl != null) {
            try {
                JsonElement r = runtime.evalAsync("try { const n = performance.getEntriesByType('navigation')[0]; return (n && n.responseStatus) || 0; } catch (e) { return 0; }", 1_500);
                if (r.isJsonObject() && Util.bool(r.getAsJsonObject(), "ok", false)) {
                    JsonElement v = r.getAsJsonObject().get("value");
                    if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && v.getAsInt() > 0) return v.getAsInt();
                }
            } catch (PageFrozenException ignore) {
                // the tracked status below
            }
        }
        int s = status;
        return s != 0 ? s : (loadedUrl != null && !crashed && !loadFailed ? 200 : 0);
    }

    /** The challenge probe ({@link Challenge}): the document's status, how much text it shows, its start, a captcha frame. */
    @Override
    public Challenge.Signals challengeSignals() {
        if (closed || crashed) return null;
        // A captcha counts when it is shown: a visible frame or widget (reCAPTCHA v3's invisible frame on ordinary pages does not).
        String body = "const b = document.body; const t = (b && b.innerText) || '';\n"
                + "const seen = (e) => { const r = e.getBoundingClientRect(); return r.width >= 40 && r.height >= 40; };\n"
                + "let captcha = false;\n"
                + "try { for (const f of document.querySelectorAll('iframe')) { const s = (f.src || '') + ' ' + (f.title || '');\n"
                + "  if (/recaptcha|hcaptcha|turnstile|challenges\\.cloudflare\\.com|smartcaptcha/i.test(s) && !/size=invisible/i.test(s) && seen(f)\n"
                + "      && !(f.closest && f.closest('.grecaptcha-badge'))) captcha = true; } } catch (e) {}\n"
                + "try { for (const e of document.querySelectorAll('.g-recaptcha, .h-captcha, .cf-turnstile, .smart-captcha, #smart-captcha')) if (seen(e)) captcha = true; } catch (e) {}\n"
                + "let status = 0; try { const n = performance.getEntriesByType('navigation')[0]; status = (n && n.responseStatus) || 0; } catch (e) {}\n"
                + "return {status: status, len: t.length, sample: (document.title || '') + '\\n' + t.slice(0, 3000), captcha: captcha};";
        try {
            JsonElement r = runtime.evalAsync(body, 2_000);
            if (!r.isJsonObject() || !Util.bool(r.getAsJsonObject(), "ok", false)) return null;
            JsonElement v = r.getAsJsonObject().get("value");
            if (v == null || !v.isJsonObject()) return null;
            JsonObject o = v.getAsJsonObject();
            int st = (int) Util.num(o, "status", 0);
            if (st <= 0) st = status != 0 ? status : 0;
            return new Challenge.Signals(st, (int) Util.num(o, "len", 0), Util.str(o, "sample"), Util.bool(o, "captcha", false));
        } catch (PageFrozenException e) {
            return null;
        }
    }

    @Override
    public String text(int max) {
        if (closed || crashed) return "";
        try {
            JsonElement r = runtime.evalAsync("return ((document.body && document.body.innerText) || '').slice(0, " + Math.max(0, max) + ");", 2_000);
            if (r.isJsonObject() && Util.bool(r.getAsJsonObject(), "ok", false)) {
                JsonElement v = r.getAsJsonObject().get("value");
                return v != null && v.isJsonPrimitive() ? v.getAsString() : "";
            }
        } catch (PageFrozenException ignore) {
            // nothing to read
        }
        return "";
    }

    @Override
    public JsonArray console() {
        JsonArray a = new JsonArray();
        synchronized (consoleLines) {
            for (JsonObject o : consoleLines) a.add(o.deepCopy());
        }
        return a;
    }

    /** The Cookie header of this page's session for {@code url} (the caller keeps only the names). */
    @Override
    public String cookieHeader(String url) {
        if (closed || url == null) return null;
        try {
            return cookies.getCookie(url);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String userAgent() {
        return onMain(new Callable<String>() {
            @Override
            public String call() {
                return closed ? null : webView.getSettings().getUserAgentString();
            }
        }, null, 2_000);
    }

    /** The page as laid out (its window-sized frame), at most 1080 px wide, as a JPEG; null after 3 s. */
    @Override
    public byte[] screenshotJpeg() {
        return onMain(new Callable<byte[]>() {
            @Override
            public byte[] call() {
                if (closed || webView.getWidth() <= 0 || webView.getHeight() <= 0) return null;
                float scale = Math.min(1f, 1080f / webView.getWidth());
                int w = Math.max(1, Math.round(webView.getWidth() * scale));
                int h = Math.max(1, Math.round(webView.getHeight() * scale));
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                android.graphics.Canvas c = new android.graphics.Canvas(b);
                c.drawColor(android.graphics.Color.WHITE);
                c.scale(scale, scale);
                c.translate(-webView.getScrollX(), -webView.getScrollY());
                webView.draw(c);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.JPEG, 75, out);
                b.recycle();
                return out.toByteArray();
            }
        }, null, 3_000);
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
        if (profileName != null) {
            // Nothing of the page stays: its profile is wiped, then free for the next isolated page.
            final String name = profileName;
            wipe(name, new Runnable() {
                @Override
                public void run() {
                    releaseIsolated(name);
                }
            });
        }
    }

    /**
     * Main thread: reserves a free isolated profile ({@code relay-hidden-<n>}), or null when all are in use. The first
     * call deletes the profiles an earlier process left (none of them is loaded yet, so WebView can).
     */
    public static String reserveIsolated() {
        if (!isolatedSupported()) return null;
        if (!swept) {
            swept = true;
            sweepStaleProfiles();
        }
        for (int i = 0; i < ISOLATED_POOL; i++) {
            String name = ISOLATED_PREFIX + i;
            if (RESERVED.add(name)) return name;
        }
        return null;
    }

    /** Main thread. */
    static void releaseIsolated(String name) {
        RESERVED.remove(name);
    }

    /**
     * Main thread: deletes everything websites stored in profile {@code name} (cookies, local storage, IndexedDB, cache,
     * service workers: {@code WebStorageCompat.deleteBrowsingData}; where WebView lacks it, cookies and web storage, and
     * the page clears its cache); {@code done} runs when it finished (on main).
     */
    public static void wipe(String name, final Runnable done) {
        try {
            androidx.webkit.Profile profile = ProfileStore.getInstance().getOrCreateProfile(name);
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
                androidx.webkit.WebStorageCompat.deleteBrowsingData(profile.getWebStorage(), done);
            } else {
                profile.getWebStorage().deleteAllData();
                profile.getCookieManager().removeAllCookies(new android.webkit.ValueCallback<Boolean>() {
                    @Override
                    public void onReceiveValue(Boolean value) {
                        done.run();
                    }
                });
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "wipe " + name + ": " + e);
            done.run();
        }
    }

    /** Main thread, once per process: isolated profiles a killed or earlier process left behind are deleted. */
    static void sweepStaleProfiles() {
        try {
            for (String name : ProfileStore.getInstance().getAllProfileNames()) {
                if (name.startsWith(ISOLATED_PREFIX) && !RESERVED.contains(name)) {
                    try {
                        ProfileStore.getInstance().deleteProfile(name);
                        Log.i(TAG, "hidden page profile " + name + " deleted (left by an earlier run)");
                    } catch (RuntimeException e) {
                        Log.w(TAG, "stale hidden page profile " + name + ": " + e.getMessage());
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "profile sweep: " + e.getMessage());
        }
    }

    /** The isolated profile's name, or null on the browser's. */
    public String profileName() {
        return profileName;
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
        o.addProperty("session", profileName != null ? BrowseRequest.ISOLATED : BrowseRequest.SHARED);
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
