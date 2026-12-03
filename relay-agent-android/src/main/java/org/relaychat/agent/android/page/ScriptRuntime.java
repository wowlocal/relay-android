package org.relaychat.agent.android.page;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebViewRenderProcess;
import androidx.webkit.WebViewRenderProcessClient;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;

import org.relaychat.agent.page.Foreground;
import org.relaychat.agent.page.ForegroundWatchdog;
import org.relaychat.agent.page.PageFrozenException;
import org.relaychat.agent.page.PageRuntime;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The agent's way into one WebView (docs/relay/AGENT-BROWSER.md §4.1, §4.2, §4.10): Android WebView has no isolated
 * world, so the scripts run in the page's main world under a random namespace per WebView instance, with the built-ins
 * captured by a document-start prelude ({@code assets/relay-agent/prelude.js}). Gepetto ({@code page-script.js},
 * verbatim) and the extras are evaluated lazily in each new document. Every call has a foreground-only watchdog; a
 * call that does not answer is followed by a trivial probe, and only when that fails too (or the renderer said it is
 * unresponsive) does the page count as frozen (§8.2: terminating the shared renderer is a last resort).
 *
 * <p>Calls block the caller (the session's runner thread, never the main thread) and run on the WebView's thread.
 */
public final class ScriptRuntime implements PageRuntime {
    private static final String TAG = "RelayAgentPage";
    static final long ANSWER_TIMEOUT_MS = 10_000;
    static final long PROBE_TIMEOUT_MS = 3_000;
    private static final String MISSING = "__relay_missing__";

    /** What the host tells the runtime: the window a view is in (for PixelCopy) and the bar to hide in screenshots. */
    public interface Host {
        Window windowFor(View view);

        /** Views of Relay's own drawn over the page (the agent bar), hidden for a screenshot's frame. */
        View[] overlays();
    }

    private static final Map<WebView, ScriptRuntime> RUNTIMES = Collections.synchronizedMap(new WeakHashMap<WebView, ScriptRuntime>());
    private static String preludeTemplate;
    private static String gepettoSource;
    private static String extrasSource;
    private static Foreground foreground = Foreground.ALWAYS;
    private static Host host;
    private static Handler worker;

    private final WeakReference<WebView> ref;
    private final Handler main;
    public final String namespace;
    /** The prelude was installed at document start (else lazily: a page that patched built-ins first can lie). */
    public final boolean earlyPrelude;
    private volatile boolean frozen;
    /**
     * The renderer the page froze in (API 29+): all WebViews of the app share one, so a page that only waited behind
     * another page's busy loop counts as frozen with it, and is not any more once its WebView has a new renderer.
     */
    private volatile Object frozenRenderer;
    private volatile boolean unresponsive;
    private volatile String lastFrozenReason = "";
    private final AtomicInteger asyncIds = new AtomicInteger();
    private volatile long lastCallMs;

    private ScriptRuntime(WebView webView, boolean earlyPrelude, String namespace) {
        this.ref = new WeakReference<WebView>(webView);
        this.main = new Handler(Looper.getMainLooper());
        this.earlyPrelude = earlyPrelude;
        this.namespace = namespace;
    }

    /** Called once by the host with the app's context, the foreground signal and its window lookup. */
    public static synchronized void configure(Context context, Foreground fg, Host h) {
        foreground = fg != null ? fg : Foreground.ALWAYS;
        host = h;
        if (gepettoSource == null) {
            preludeTemplate = asset(context, "relay-agent/prelude.js");
            gepettoSource = asset(context, "relay-agent/page-script.js");
            extrasSource = asset(context, "relay-agent/extras.js");
        }
        if (worker == null) {
            HandlerThread t = new HandlerThread("agent-page");
            t.start();
            worker = new Handler(t.getLooper());
        }
    }

    static String asset(Context context, String name) {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("missing asset " + name, e);
        }
    }

    static String randomNamespace() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder("__r");
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    /**
     * A browser WebView was set up (main thread, before it loads anything): installs the document-start prelude once
     * per WebView instance (setupWebView may run again for the same view, §8.6). No-op before {@link #configure}.
     */
    public static void onBrowserWebView(WebView webView) {
        if (preludeTemplate == null || webView == null || RUNTIMES.containsKey(webView)) {
            return;
        }
        String ns = randomNamespace();
        boolean early = false;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(webView, preludeTemplate.replace("__RELAY_NS__", ns), Collections.singleton("*"));
                early = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "document-start prelude failed", e);
            }
        }
        final ScriptRuntime runtime = new ScriptRuntime(webView, early, ns);
        RUNTIMES.put(webView, runtime);
        if (Build.VERSION.SDK_INT >= 29 && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
            try {
                WebViewCompat.setWebViewRenderProcessClient(webView, new WebViewRenderProcessClient() {
                    @Override
                    public void onRenderProcessUnresponsive(WebView view, WebViewRenderProcess renderer) {
                        runtime.unresponsive = true;
                        Log.w(TAG, "renderer unresponsive (" + runtime.namespace + ")");
                    }

                    @Override
                    public void onRenderProcessResponsive(WebView view, WebViewRenderProcess renderer) {
                        runtime.unresponsive = false;
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "render process client", e);
            }
        }
    }

    /** The runtime of {@code webView} (made on the spot, with a lazy prelude, for a view set up before the agent). */
    public static ScriptRuntime of(WebView webView) {
        if (webView == null) {
            return null;
        }
        synchronized (RUNTIMES) {
            ScriptRuntime r = RUNTIMES.get(webView);
            if (r == null) {
                r = new ScriptRuntime(webView, false, randomNamespace());
                RUNTIMES.put(webView, r);
            }
            return r;
        }
    }

    /** Every WebView the agent knows (debug state: renderer sharing). */
    public static Map<WebView, ScriptRuntime> all() {
        synchronized (RUNTIMES) {
            return new WeakHashMap<WebView, ScriptRuntime>(RUNTIMES);
        }
    }

    public WebView webView() {
        return ref.get();
    }

    // MARK: Evaluate (blocking, off the main thread)

    private interface OnMain<T> {
        T run(WebView webView);
    }

    /** Runs on the main thread and waits (wall time, short UI work only). */
    <T> T onMain(final OnMain<T> body, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            WebView w = ref.get();
            return w != null ? body.run(w) : null;
        }
        final Object[] out = new Object[1];
        final CountDownLatch latch = new CountDownLatch(1);
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView w = ref.get();
                    out[0] = w != null ? body.run(w) : null;
                } catch (Throwable t) {
                    Log.w(TAG, "main-thread call", t);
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

    /** evaluateJavascript's raw JSON answer; null when the page did not answer within {@code limitMs} of foreground time. */
    String evaluateRaw(final String script, long limitMs) throws InterruptedException {
        return evaluateRaw(script, limitMs, null);
    }

    /** {@link #evaluateRaw(String, long)}, adding the foreground time it waited to {@code spent[0]}. */
    String evaluateRaw(final String script, long limitMs, long[] spent) throws InterruptedException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("ScriptRuntime blocks: never call it on the main thread");
        }
        if (gone) {
            throw new IllegalStateException("the web view is gone");
        }
        final String[] out = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        pending.add(latch);
        final boolean[] posted = {false};
        main.post(new Runnable() {
            @Override
            public void run() {
                WebView w = ref.get();
                if (w == null) {
                    out[0] = null;
                    latch.countDown();
                    return;
                }
                posted[0] = true;
                w.evaluateJavascript(script, new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        out[0] = value;
                        latch.countDown();
                    }
                });
            }
        });
        boolean answered;
        try {
            answered = ForegroundWatchdog.await(latch, limitMs, foreground, spent);
        } finally {
            pending.remove(latch);
        }
        if (gone && out[0] == null) {
            // Destroyed while the call waited (a popup that closed itself): no answer will come; not frozen.
            throw new IllegalStateException("the web view is gone");
        }
        if (!answered) {
            return null;
        }
        if (!posted[0] && out[0] == null) {
            throw new IllegalStateException("the web view is gone");
        }
        return out[0];
    }

    /** Calls waiting for an answer (released when the web view goes). */
    private final java.util.Set<CountDownLatch> pending =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<CountDownLatch, Boolean>());
    private volatile boolean gone;

    /**
     * The web view is being destroyed (its browser closed: a popup's window.close(), the person, the bot). A destroyed
     * WebView never answers evaluateJavascript, so waiting calls end now and later ones at once, and the page is gone,
     * not frozen (B8: an agent's click on "Continue" in a sign-in popup that closes itself). Any thread.
     */
    public void markGone() {
        gone = true;
        for (CountDownLatch l : pending.toArray(new CountDownLatch[0])) l.countDown();
    }

    /** Marks the runtime of {@code webView} gone, if it has one. */
    public static void markGone(WebView webView) {
        ScriptRuntime r = webView != null ? RUNTIMES.get(webView) : null;
        if (r != null) r.markGone();
    }

    @Override
    public boolean isGone() {
        return gone;
    }

    /** One evaluation with the watchdog; a timeout is checked with a trivial probe before the page counts as frozen. */
    JsonElement evaluate(String script) throws PageFrozenException {
        if (isFrozen()) {
            throw new PageFrozenException("frozen: " + lastFrozenReason);
        }
        Long quietUntil = QUIET_UNTIL.get();
        if (quietUntil != null) {
            return evaluateQuietly(script, quietUntil);
        }
        long started = SystemClock.elapsedRealtime();
        try {
            String raw = evaluateRaw(script, ANSWER_TIMEOUT_MS);
            lastCallMs = SystemClock.elapsedRealtime() - started;
            if (raw == null) {
                // Second signal (§8.2): a trivial evaluation, or the renderer's own unresponsive report.
                String probe = evaluateRaw("1", PROBE_TIMEOUT_MS);
                if (probe == null || unresponsive) {
                    markFrozen("no answer in " + ANSWER_TIMEOUT_MS + " ms of foreground time, then a trivial probe failed" + (unresponsive ? " (renderer unresponsive)" : ""));
                    throw new PageFrozenException(lastFrozenReason);
                }
                Log.w(TAG, "a call took over " + ANSWER_TIMEOUT_MS + " ms but the page answers: not frozen");
                return JsonNull.INSTANCE;
            }
            return parse(raw);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return JsonNull.INSTANCE;
        } catch (IllegalStateException e) {
            return JsonNull.INSTANCE;
        }
    }

    // MARK: Quiet reads (page_text, the kept text: docs/relay/AGENT-BROWSER.md §8.3, §8.10)

    /** This thread's quiet deadline (elapsedRealtime), while a {@link #quiet} runtime's call runs. */
    private static final ThreadLocal<Long> QUIET_UNTIL = new ThreadLocal<Long>();

    /**
     * An evaluation bounded by wall time (not foreground time: a read may run while Relay is in the background) that
     * never marks the page frozen: no answer by {@code untilElapsed} throws, and the page stays as it was.
     */
    private JsonElement evaluateQuietly(String script, long untilElapsed) throws PageFrozenException {
        long remaining = untilElapsed - SystemClock.elapsedRealtime();
        if (remaining <= 0) {
            throw new PageFrozenException("a quiet read ran out of time (the page is not marked frozen)");
        }
        try {
            String raw = evaluateRawWall(script, remaining);
            if (raw == null) {
                throw new PageFrozenException("no answer within the read's time (the page is not marked frozen)");
            }
            return parse(raw);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PageFrozenException("interrupted");
        } catch (IllegalStateException e) {
            throw new PageFrozenException("the web view is gone");
        }
    }

    /** evaluateJavascript's raw answer within {@code limitMs} of wall time; null when none came. */
    private String evaluateRawWall(final String script, long limitMs) throws InterruptedException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("ScriptRuntime blocks: never call it on the main thread");
        }
        if (gone) {
            throw new IllegalStateException("the web view is gone");
        }
        final String[] out = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] posted = {false};
        main.post(new Runnable() {
            @Override
            public void run() {
                WebView w = ref.get();
                if (w == null) {
                    latch.countDown();
                    return;
                }
                posted[0] = true;
                w.evaluateJavascript(script, new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        out[0] = value;
                        latch.countDown();
                    }
                });
            }
        });
        if (!latch.await(limitMs, TimeUnit.MILLISECONDS)) {
            return null;
        }
        if (!posted[0]) {
            throw new IllegalStateException("the web view is gone");
        }
        return out[0] != null ? out[0] : "null";
    }

    /**
     * A view of this page for reads that must never answer {@code page_frozen} (§8.3): its {@link PageRuntime#call}s
     * (and the Gepetto install they may need) wait wall time until {@code untilElapsed} ({@code elapsedRealtime}),
     * then throw {@link PageFrozenException} without marking the page frozen. The other methods are this runtime's.
     */
    public PageRuntime quiet(final long untilElapsed) {
        final ScriptRuntime self = this;
        return new PageRuntime() {
            @Override
            public JsonElement call(String function, JsonElement... args) throws PageFrozenException {
                Long before = QUIET_UNTIL.get();
                QUIET_UNTIL.set(untilElapsed);
                try {
                    return self.call(function, args);
                } finally {
                    if (before != null) QUIET_UNTIL.set(before);
                    else QUIET_UNTIL.remove();
                }
            }

            @Override
            public JsonElement evalAsync(String functionBody, long timeoutMs, String expectedOrigin) throws PageFrozenException {
                throw new PageFrozenException("not available on a quiet read");
            }

            @Override
            public JsonElement evalAsync(String functionBody, long timeoutMs) throws PageFrozenException {
                throw new PageFrozenException("not available on a quiet read");
            }

            @Override
            public boolean isFrozen() {
                return self.isFrozen();
            }

            @Override
            public String url() {
                return self.url();
            }

            @Override
            public String title() {
                return self.title();
            }

            @Override
            public boolean isLoading() {
                return self.isLoading();
            }

            @Override
            public void load(String url) {
                throw new UnsupportedOperationException("a quiet read changes nothing");
            }

            @Override
            public boolean canGoBack() {
                return self.canGoBack();
            }

            @Override
            public boolean canGoForward() {
                return self.canGoForward();
            }

            @Override
            public void goBack() {
                throw new UnsupportedOperationException("a quiet read changes nothing");
            }

            @Override
            public void goForward() {
                throw new UnsupportedOperationException("a quiet read changes nothing");
            }

            @Override
            public void reload() {
                throw new UnsupportedOperationException("a quiet read changes nothing");
            }

            @Override
            public byte[] screenshotJpeg(int maxWidth, int quality) {
                return null;
            }

            @Override
            public boolean nativeTap(double x, double y, double vvLeft, double vvTop, double vvWidth) {
                return false;
            }

            @Override
            public boolean nativeKey(String key) {
                return false;
            }

            @Override
            public String[] console() {
                return null;
            }

            @Override
            public void setActing(boolean acting) {
            }

            @Override
            public boolean isOnScreen() {
                return self.isOnScreen();
            }

            @Override
            public boolean isGone() {
                return self.isGone();
            }
        };
    }

    /**
     * A plain expression in the page's world within wall time ({@link #quiet}'s rules: never marks the page frozen);
     * its JSON value, or JsonNull when it did not answer in time or failed.
     */
    public JsonElement expressionQuietly(String expression, long untilElapsed) {
        try {
            return evaluateQuietly("(function () { try { return (" + expression + "); } catch (e) { return null; } })()", untilElapsed);
        } catch (PageFrozenException e) {
            return JsonNull.INSTANCE;
        }
    }

    static JsonElement parse(String raw) {
        if (raw == null || raw.equals("null") || raw.isEmpty()) {
            return JsonNull.INSTANCE;
        }
        try {
            return JsonParser.parseString(raw);
        } catch (RuntimeException e) {
            return JsonNull.INSTANCE;
        }
    }

    private String pref() {
        return "window['" + namespace + "_p']";
    }

    /** Installs the prelude lazily (a page the prelude missed), then Gepetto and the extras, in the current document. */
    private void install() throws PageFrozenException {
        // The prelude guards itself: where the document-start copy ran, this one returns at once; where it did not (the
        // initial about:blank, a WebView set up before the agent), it captures now, after the page's scripts.
        String prelude = preludeTemplate.replace("__RELAY_NS__", namespace) + "\n";
        String gepetto = gepettoSource.replace("__gepetto", namespace);
        String extras = extrasSource.replace("__gepetto", namespace);
        StringBuilder names = new StringBuilder();
        String[] globals = {"JSON", "Map", "Set", "WeakMap", "WeakRef", "MutationObserver", "PointerEvent", "MouseEvent",
                "KeyboardEvent", "InputEvent", "Event", "TouchEvent", "Touch", "CSSStyleSheet"};
        for (int i = 0; i < globals.length; i++) {
            if (i > 0) names.append(", ");
            names.append(globals[i]);
        }
        String script = prelude
                + "(function () {\n"
                + "  var P = " + pref() + ";\n"
                + "  if (!P) return false;\n"
                + "  if (P.ns()) return true;\n"
                + "  try { if (Object.prototype.hasOwnProperty.call(window, '" + namespace + "')) delete window['" + namespace + "']; } catch (e) {}\n"
                + "  window.__RELAY_TAP_STYLE__ = 'android';\n"
                + "  (function (" + names + ") {\n"
                + "    P.pristine(function () {\n" + gepetto + "\n" + extras + "\n    });\n"
                + "  }).apply(window, P.globalsList);\n"
                + "  try { delete window.__RELAY_TAP_STYLE__; } catch (e) {}\n"
                + "  var ok = P.adopt(window['" + namespace + "']);\n"
                + "  try { delete window['" + namespace + "']; } catch (e) {}\n"
                + "  return ok;\n"
                + "})();";
        evaluate(script);
    }

    // MARK: PageRuntime

    @Override
    public JsonElement call(String function, JsonElement... args) throws PageFrozenException {
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) a.append(',');
            a.append(args[i] == null ? "null" : args[i].toString());
        }
        String script = "(function () {\n"
                + "  var P = " + pref() + ";\n"
                + "  var NS = P && P.ns();\n"
                + "  if (!NS) return '" + MISSING + "';\n"
                + "  return P.pristine(function () { var r = NS." + function + "(" + a + "); return r === undefined ? null : r; });\n"
                + "})()";
        JsonElement r = evaluate(script);
        if (r.isJsonPrimitive() && MISSING.equals(r.getAsString())) {
            // A new document: Gepetto and the extras go in, then the call again.
            install();
            r = evaluate(script);
            if (r.isJsonPrimitive() && MISSING.equals(r.getAsString())) {
                return JsonNull.INSTANCE;
            }
        }
        return r;
    }

    @Override
    public JsonElement evalAsync(String functionBody, long timeoutMs) throws PageFrozenException {
        return evalAsync(functionBody, timeoutMs, null);
    }

    /** evalAsync's answer when the document has no prelude (it is installed, and the source runs again). */
    private static final String NO_PRELUDE = "__relay_no_prelude__";

    /** How long a page that ran out of its foreground budget gets to answer a trivial evaluation before it is frozen. */
    static final long EVAL_PROBE_MS = 1_000;

    @Override
    public JsonElement evalAsync(String functionBody, long timeoutMs, String expectedOrigin) throws PageFrozenException {
        if (isFrozen()) {
            throw new PageFrozenException("frozen: " + lastFrozenReason);
        }
        String id = "a" + asyncIds.incrementAndGet();
        StringBuilder source = new StringBuilder();
        if (expectedOrigin != null) {
            // The first statement: the page must still be at the approved origin. On a mismatch the answer goes in the
            // slot and the source stops here (a throw), before any of the function body can run, even code that closes
            // the wrapper's braces.
            source.append("(function () { var P = ").append(pref()).append(";\n")
                    .append("  if (location.origin !== ").append(new com.google.gson.JsonPrimitive(expectedOrigin)).append(") {\n")
                    .append("    if (P) P.put('").append(id).append("', '{\"ok\":true,\"value\":{\"originChanged\":' + P.json(String(location.origin)) + '}}');\n")
                    .append("    throw new Error('relay: the page left the approved origin');\n")
                    .append("  }\n")
                    .append("})();\n");
        }
        // The body is an argument written in the script's top scope: its closure sees none of the agent's names; the
        // slot is reached only from the callbacks.
        source.append("(function (run) {\n")
                .append("  var P = ").append(pref()).append(";\n")
                .append("  if (!P) return '" + NO_PRELUDE + "';\n")
                .append("  run().then(function (v) { P.put('").append(id).append("', '{\"ok\":true,\"value\":' + P.json(v) + '}'); },\n")
                .append("    function (e) { P.put('").append(id).append("', '{\"ok\":false,\"error\":' + P.json(String(e && e.stack || e)) + '}'); });\n")
                .append("  return true;\n")
                .append("})(async function () {\n").append(functionBody).append("\n});");
        String take = "(function () { var P = " + pref() + "; return P ? P.take('" + id + "') : null; })()";
        long[] spent = {0};
        try {
            String started = evaluateRaw(source.toString(), timeoutMs, spent);
            if (started == null) {
                return stuckOrTimedOut(timeoutMs);
            }
            if (("\"" + NO_PRELUDE + "\"").equals(started)) {
                // A document the document-start prelude missed (a window its opener wrote with document.write, B8):
                // the prelude and Gepetto go in now, as for call(), then the source runs once more. Nothing ran yet.
                install();
                started = evaluateRaw(source.toString(), timeoutMs, spent);
                if (started == null) {
                    return stuckOrTimedOut(timeoutMs);
                }
            }
            if (!"true".equals(started)) {
                // Nothing ran: the origin guard stopped it (its answer is in the slot), or the source did not parse.
                String guard = evaluateRaw(take, PROBE_TIMEOUT_MS, null);
                JsonElement g = parse(guard);
                if (g.isJsonPrimitive()) {
                    return parse(g.getAsString());
                }
                return parse("{\"ok\":false,\"error\":\"syntax\"}");
            }
            while (spent[0] < timeoutMs) {
                String raw = evaluateRaw(take, timeoutMs - spent[0], spent);
                if (raw == null) {
                    return stuckOrTimedOut(timeoutMs);
                }
                JsonElement r = parse(raw);
                if (r.isJsonPrimitive()) {
                    return parse(r.getAsString());
                }
                sleepForeground(50, spent);
            }
            return stuckOrTimedOut(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return parse("{\"ok\":false,\"error\":\"timeout\"}");
        } catch (IllegalStateException e) {
            return JsonNull.INSTANCE;
        }
    }

    /**
     * No value within the foreground budget: the second signal (§8.2) decides. A page that answers a trivial evaluation
     * only took long ({@code timeout}); one that does not (or whose renderer reported itself unresponsive) is stuck.
     */
    private JsonElement stuckOrTimedOut(long timeoutMs) throws PageFrozenException, InterruptedException {
        String probe = evaluateRaw("1", EVAL_PROBE_MS, null);
        if (probe == null || unresponsive) {
            markFrozen("no value in " + timeoutMs + " ms of foreground time, then a trivial probe failed" + (unresponsive ? " (renderer unresponsive)" : ""));
            throw new PageFrozenException(lastFrozenReason);
        }
        return parse("{\"ok\":false,\"error\":\"timeout\"}");
    }

    private void markFrozen(String reason) {
        frozen = true;
        frozenRenderer = renderProcess();
        lastFrozenReason = reason;
        Log.w(TAG, "page frozen (" + namespace + "): " + reason);
    }

    /** Sleeps {@code ms} and counts it as foreground time only while the app is in front. */
    private static void sleepForeground(long ms, long[] spent) throws InterruptedException {
        long before = System.nanoTime();
        Thread.sleep(ms);
        if (foreground.isForeground()) {
            spent[0] += Math.min((System.nanoTime() - before) / 1_000_000L, 2 * ms);
        }
    }

    /** The prelude's own report: whether built-ins had to be restored, how many it captured (debug state). */
    public JsonElement trust() throws PageFrozenException {
        return evaluate("(function () { var P = " + pref() + "; return P ? P.trust() : null; })()");
    }

    @Override
    public boolean isFrozen() {
        if (frozen && frozenRenderer != null) {
            Object now = renderProcess();
            if (now != null && now != frozenRenderer) {
                // A new renderer (the frozen one was terminated and the page loaded again): it answers again.
                frozen = false;
                frozenRenderer = null;
                unresponsive = false;
            }
        }
        return frozen;
    }

    public String frozenReason() {
        return lastFrozenReason;
    }

    public long lastCallMs() {
        return lastCallMs;
    }

    @Override
    public String url() {
        return onMain(new OnMain<String>() {
            @Override
            public String run(WebView w) {
                return w.getUrl();
            }
        }, 2_000);
    }

    @Override
    public String title() {
        return onMain(new OnMain<String>() {
            @Override
            public String run(WebView w) {
                return w.getTitle();
            }
        }, 2_000);
    }

    @Override
    public boolean isLoading() {
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                return w.getProgress() < 100;
            }
        }, 2_000);
        return b != null && b;
    }

    @Override
    public void load(final String url) {
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                w.loadUrl(url);
                return null;
            }
        }, 2_000);
    }

    @Override
    public boolean canGoBack() {
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                return w.canGoBack();
            }
        }, 2_000);
        return b != null && b;
    }

    @Override
    public boolean canGoForward() {
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                return w.canGoForward();
            }
        }, 2_000);
        return b != null && b;
    }

    @Override
    public void goBack() {
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                w.goBack();
                return null;
            }
        }, 2_000);
    }

    @Override
    public void goForward() {
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                w.goForward();
                return null;
            }
        }, 2_000);
    }

    @Override
    public void reload() {
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                w.reload();
                return null;
            }
        }, 2_000);
    }

    /** The page's own setting while a command acts (restored after); null while none acts. Main thread. */
    private Boolean windowsBefore;

    /**
     * D2 (§8): while a command acts, script may open windows without a gesture, so a synthetic click on "Continue with
     * Google" opens its popup; the setting the page had comes back after (Telegram's browser leaves it false).
     */
    @Override
    public void setActing(final boolean acting) {
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                android.webkit.WebSettings settings = w.getSettings();
                if (acting) {
                    if (windowsBefore == null) windowsBefore = settings.getJavaScriptCanOpenWindowsAutomatically();
                    settings.setJavaScriptCanOpenWindowsAutomatically(true);
                } else if (windowsBefore != null) {
                    settings.setJavaScriptCanOpenWindowsAutomatically(windowsBefore);
                    windowsBefore = null;
                }
                return null;
            }
        }, 2_000);
    }

    @Override
    public boolean isOnScreen() {
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                // An agent's offscreen page takes native input on the stage too (measured, pass 2 (b)).
                return agentPage ? attached(w) : visible(w) && w.getWindowVisibility() == View.VISIBLE;
            }
        }, 2_000);
        return b != null && b;
    }

    /** An agent's offscreen page (docs/relay/AGENT-OFFSCREEN.md §3.3, §8): set by the host for its own WebViews. */
    private volatile boolean agentPage;

    public void setAgentPage(boolean on) {
        agentPage = on;
    }

    @Override
    public boolean isAgentPage() {
        return agentPage;
    }

    /** Staged (in the 1 px holder, not watched): native input still reaches it, but nothing on it is seen. */
    @Override
    public boolean isHeadless() {
        if (!agentPage) return false;
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                return !visible(w);
            }
        }, 2_000);
        return b == null || b;
    }

    /** Attached to a window with a size: what native input to an agent's page needs (staged or watched). */
    static boolean attached(View w) {
        return w.isAttachedToWindow() && w.getWidth() > 0 && w.getHeight() > 0;
    }

    @Override
    public boolean nativeText(final String text) {
        if (text == null) return false;
        // All keyable ASCII: KeyEvents (a trusted keydown per character). Anything else: the whole text in one
        // commitText (below). The runs are kept apart so either path gets a main-thread turn of its own.
        final java.util.List<String> runs = new java.util.ArrayList<String>();
        final java.util.List<Boolean> keyed = new java.util.ArrayList<Boolean>();
        android.view.KeyCharacterMap map = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
        StringBuilder run = new StringBuilder();
        Boolean runKeyed = null;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean k = ch == '\n' || (ch >= 0x20 && ch < 0x7f && map.getEvents(new char[]{ch}) != null);
            if (runKeyed != null && runKeyed != k) {
                runs.add(run.toString());
                keyed.add(runKeyed);
                run.setLength(0);
            }
            run.append(ch);
            runKeyed = k;
        }
        if (run.length() > 0) {
            runs.add(run.toString());
            keyed.add(runKeyed);
        }
        if (runs.size() > 1) {
            // Mixed text goes in as one commit, as an IME commits a word: the threaded InputConnection delivers commits
            // through the IME thread, so keys after a commit can still overtake it a turn later (measured on WebView
            // 124 after a take-over: "hé👋llo"). Keys only for text that is all keyable.
            runs.clear();
            keyed.clear();
            runs.add(text);
            keyed.add(Boolean.FALSE);
        }
        final boolean[] ok = {true};
        for (int i = 0; i < runs.size(); i++) {
            final String part = runs.get(i);
            final boolean keys = keyed.get(i);
            Boolean b = onMain(new OnMain<Boolean>() {
                @Override
                public Boolean run(WebView w) {
                    if (!attached(w)) return false;
                    if (!keys) {
                        return commit(w, new StringBuilder(part));
                    }
                    android.view.KeyCharacterMap m = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
                    for (int j = 0; j < part.length(); j++) {
                        char ch = part.charAt(j);
                        KeyEvent[] events = ch == '\n'
                                ? new KeyEvent[]{new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER), new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)}
                                : m.getEvents(new char[]{ch});
                        if (events != null) for (KeyEvent e : events) w.dispatchKeyEvent(e);
                    }
                    return true;
                }
            }, 4_000);
            if (b == null || !b) {
                ok[0] = false;
                break;
            }
            if (!keys) {
                // Let the commit's own main-thread task run before the next run's keys.
                onMain(new OnMain<Boolean>() {
                    @Override
                    public Boolean run(WebView w) {
                        return true;
                    }
                }, 2_000);
            }
        }
        return ok[0];
    }

    /**
     * Text no key types (accents, emoji, any script) through the WebView's own InputConnection, as an IME commits it
     * (measured: trusted beforeinput/input); the WebView is non-focusable, so the person's keyboard never attaches.
     */
    private static boolean commit(WebView w, StringBuilder text) {
        android.view.inputmethod.InputConnection ic = w.onCreateInputConnection(new android.view.inputmethod.EditorInfo());
        boolean ok = ic != null && ic.commitText(text.toString(), 1);
        text.setLength(0);
        return ok;
    }

    /** Where a page's console comes from: a bot app's capture (null for websites: {@code console} is not_captured). */
    public interface ConsoleSource {
        String[] lines();
    }

    private volatile ConsoleSource consoleSource;

    /** A bot app's page: its console capture (the {@code console} verb, docs/relay/AGENT-BROWSER.md §5 B4). */
    public void setConsoleSource(ConsoleSource source) {
        consoleSource = source;
    }

    @Override
    public String[] console() {
        ConsoleSource s = consoleSource;
        return s != null ? s.lines() : null;
    }

    // MARK: Native input

    @Override
    public boolean nativeTap(final double x, final double y, final double vvLeft, final double vvTop, final double vvWidth) {
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        onMain(new OnMain<Void>() {
            @Override
            public Void run(final WebView w) {
                if (!(agentPage ? attached(w) : visible(w)) || vvWidth <= 0) {
                    done.countDown();
                    return null;
                }
                double scale = w.getWidth() / vvWidth;
                final float px = (float) ((x - vvLeft) * scale);
                final float py = (float) ((y - vvTop) * scale);
                if (px < 0 || py < 0 || px > w.getWidth() || py > w.getHeight()) {
                    done.countDown();
                    return null;
                }
                final long downTime = SystemClock.uptimeMillis();
                w.dispatchTouchEvent(touch(downTime, downTime, MotionEvent.ACTION_DOWN, px, py));
                w.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        w.dispatchTouchEvent(touch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, px, py));
                        ok[0] = true;
                        done.countDown();
                    }
                }, 60);
                return null;
            }
        }, 2_000);
        try {
            done.await(2_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    /**
     * Attached, shown and really visible: a minimized browser driven in its 1 px holder (alpha 0.01) is attached and
     * "shown" but not on screen, so no native input and no PixelCopy there (draw() instead).
     */
    static boolean visible(View w) {
        if (!w.isAttachedToWindow() || !w.isShown() || w.getWidth() <= 0 || w.getHeight() <= 0) {
            return false;
        }
        float alpha = 1f;
        for (Object p = w; p instanceof View; p = ((View) p).getParent()) {
            View v = (View) p;
            alpha *= v.getAlpha();
            if (v.getWidth() <= 1 || v.getHeight() <= 1) return false;
        }
        return alpha > 0.5f;
    }

    static MotionEvent touch(long downTime, long eventTime, int action, float x, float y) {
        MotionEvent.PointerProperties[] props = {new MotionEvent.PointerProperties()};
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = 1f;
        coords[0].size = 0.05f;
        return MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    @Override
    public boolean nativeKey(String key) {
        final int code = keyCode(key);
        if (code == KeyEvent.KEYCODE_UNKNOWN) {
            return false;
        }
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                if (!(w.isAttachedToWindow() && w.isShown())) {
                    return false;
                }
                if (!agentPage && !w.hasFocus()) {
                    // Never on an agent's page: it would move the person's native focus (AGENT-OFFSCREEN §8).
                    w.requestFocus();
                }
                long now = SystemClock.uptimeMillis();
                w.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
                w.dispatchKeyEvent(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0));
                return true;
            }
        }, 2_000);
        return b != null && b;
    }

    static int keyCode(String key) {
        switch (key) {
            case "Enter": return KeyEvent.KEYCODE_ENTER;
            case "Tab": return KeyEvent.KEYCODE_TAB;
            case "Escape": return KeyEvent.KEYCODE_ESCAPE;
            case "Backspace": return KeyEvent.KEYCODE_DEL;
            case "ArrowDown": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "ArrowUp": return KeyEvent.KEYCODE_DPAD_UP;
            case "ArrowLeft": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "ArrowRight": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "Space": return KeyEvent.KEYCODE_SPACE;
            default: return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    // MARK: Screenshot (§4.11)

    @Override
    public byte[] screenshotJpeg(final int maxWidth, final int quality) {
        // Relay's overlays (the bar) go away for the frame, so the image is the page as the site draws it.
        final View[] overlays = host != null ? onMainOverlays() : new View[0];
        setVisible(overlays, false);
        try {
            sleepQuietly(48);
            Bitmap bitmap = null;
            if (Build.VERSION.SDK_INT >= 26) {
                bitmap = pixelCopy();
            }
            if (bitmap == null) {
                bitmap = onMain(new OnMain<Bitmap>() {
                    @Override
                    public Bitmap run(WebView w) {
                        return drawToBitmap(w);
                    }
                }, 4_000);
            }
            if (bitmap == null || isBlank(bitmap)) {
                return null;
            }
            if (bitmap.getWidth() > maxWidth) {
                int h = Math.round(bitmap.getHeight() * (maxWidth / (float) bitmap.getWidth()));
                bitmap = Bitmap.createScaledBitmap(bitmap, maxWidth, Math.max(1, h), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out);
            return out.toByteArray();
        } finally {
            setVisible(overlays, true);
        }
    }

    private View[] onMainOverlays() {
        View[] v = onMain(new OnMain<View[]>() {
            @Override
            public View[] run(WebView w) {
                return host.overlays();
            }
        }, 2_000);
        return v != null ? v : new View[0];
    }

    private void setVisible(final View[] views, final boolean visible) {
        if (views.length == 0) return;
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                for (View v : views) {
                    if (v != null) v.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
                }
                return null;
            }
        }, 2_000);
    }

    @SuppressLint("NewApi")
    private Bitmap pixelCopy() {
        final Object[] out = new Object[1];
        final CountDownLatch latch = new CountDownLatch(1);
        onMain(new OnMain<Void>() {
            @Override
            public Void run(WebView w) {
                Window window = host != null ? host.windowFor(w) : null;
                if (window == null || !visible(w)) {
                    latch.countDown();
                    return null;
                }
                int[] loc = new int[2];
                w.getLocationInWindow(loc);
                Rect rect = new Rect(loc[0], loc[1], loc[0] + w.getWidth(), loc[1] + w.getHeight());
                final Bitmap bitmap = Bitmap.createBitmap(w.getWidth(), w.getHeight(), Bitmap.Config.ARGB_8888);
                try {
                    PixelCopy.request(window, rect, bitmap, new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int result) {
                            if (result == PixelCopy.SUCCESS) out[0] = bitmap;
                            latch.countDown();
                        }
                    }, worker);
                } catch (RuntimeException e) {
                    latch.countDown();
                }
                return null;
            }
        }, 2_000);
        try {
            latch.await(3_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return (Bitmap) out[0];
    }

    static Bitmap drawToBitmap(WebView w) {
        int width = w.getWidth() > 0 ? w.getWidth() : w.getMeasuredWidth();
        int height = w.getHeight() > 0 ? w.getHeight() : w.getMeasuredHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.translate(-w.getScrollX(), -w.getScrollY());
        w.draw(canvas);
        return bitmap;
    }

    /** A fully transparent bitmap of one colour: a detached WebView drew nothing. */
    static boolean isBlank(Bitmap b) {
        int first = b.getPixel(0, 0);
        int stepX = Math.max(1, b.getWidth() / 16), stepY = Math.max(1, b.getHeight() / 16);
        for (int y = 0; y < b.getHeight(); y += stepY) {
            for (int x = 0; x < b.getWidth(); x += stepX) {
                if (b.getPixel(x, y) != first) return false;
            }
        }
        return Color.alpha(first) == 0;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // MARK: Renderer (§4.10, §8.2)

    /** The renderer behind this WebView (API 29+), for the debug state and terminate. */
    public Object renderProcess() {
        if (Build.VERSION.SDK_INT < 29 || !WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_RENDERER)) {
            return null;
        }
        return onMain(new OnMain<Object>() {
            @Override
            public Object run(WebView w) {
                return WebViewCompat.getWebViewRenderProcess(w);
            }
        }, 2_000);
    }

    /**
     * Kills the renderer of a frozen page (only after the second signal): every WebView sharing it gets
     * onRenderProcessGone. False when unsupported.
     */
    public boolean terminateRenderer() {
        if (!isFrozen() || Build.VERSION.SDK_INT < 29 || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
            return false;
        }
        Boolean b = onMain(new OnMain<Boolean>() {
            @Override
            public Boolean run(WebView w) {
                WebViewRenderProcess p = WebViewCompat.getWebViewRenderProcess(w);
                return p != null && p.terminate();
            }
        }, 2_000);
        return b != null && b;
    }

    public boolean isUnresponsive() {
        return unresponsive;
    }
}
