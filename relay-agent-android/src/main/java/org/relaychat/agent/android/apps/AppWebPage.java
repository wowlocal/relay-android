package org.relaychat.agent.android.apps;

import org.relaychat.agent.links.LinkTapRule;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.AppData;
import org.relaychat.agent.apps.AppRouter;
import org.relaychat.agent.apps.AppSnapshot;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.ReloadPolicy;
import org.relaychat.agent.apps.Util;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One WebView showing a bot app from the device's cache (docs/relay/AGENT-BROWSER.md §4.3, §4.4, §5 B4; port of iOS
 * {@code RelayAppPage}):
 *
 * <ul>
 *   <li>served at {@code https://<app>.relayapp.invalid/} (or {@code <app>--<tag>} without profiles) by
 *       {@code shouldInterceptRequest} over {@link AppRouter}: one pinned snapshot per main-document load, no-store,
 *       no-referrer, {@code /__data}, {@code /__relay/info.json}, the index fallback; any other {@code .relayapp.invalid}
 *       host (another app) answers 404 and a navigation to it is refused;</li>
 *   <li>on the account's WebView profile ({@link AppProfiles}), service workers blocked there;</li>
 *   <li>the bridge ({@code app-bridge.js}) at document start for the app hosts only, over an origin-restricted
 *       {@code addWebMessageListener} ({@code __relayNative}): console capture (300 lines, uncaught errors, unhandled
 *       rejections, failed loads), scroll restore across reloads, {@code window.relay}; {@code relay.fetch},
 *       {@code relay.browse} and {@code relay.agent} go to the {@link NativeHandler} as {@link NativeCall}s (bodies
 *       both ways as ArrayBuffer messages, §4.4); a new document or the page's end cancels the calls it made;</li>
 *   <li>{@code prefers-color-scheme} follows Relay's theme (a themed context per WebView, §8.10: Telegram themes do not
 *       change {@code uiMode});</li>
 *   <li>links to http(s) go to the host (Relay's browser); load reports for the agent's {@code app_open} and
 *       {@code app_report}; a new head reloads after 120 ms ({@link ReloadPolicy}), new data is dispatched as
 *       {@code relay:data};</li>
 *   <li>the renderer going away (the agent terminated a frozen page: one renderer for all WebViews, §4.10) recreates the
 *       WebView and reloads it from the cache.</li>
 * </ul>
 *
 * Views on the main thread; {@link #loadReport}, {@link #waitForLoad}, {@link #clearStorageInPage} and
 * {@link #runReset} block their (non-main) caller.
 */
public final class AppWebPage {
    private static final String TAG = "RelayApps";
    public static final int MAX_CONSOLE_LINES = 300;
    static final String NATIVE_OBJECT = "__relayNative";
    static final java.util.Set<String> APP_ORIGINS = Collections.singleton("https://*" + AppRouter.HOST_SUFFIX);

    public enum Purpose { SHOW, RESET, WIDGET }

    /** The console line for a tap / open / navigation in a widget that does not open its app (widget.js says the same). */
    public static final String NO_OPEN_WARNING = "relay.widget.open: this widget does not open its app (relay.json page: false / opens: false)";

    /**
     * What a widget page tells its host (docs/relay-agent-browser.md "Widget pages"; iOS {@code RelayAppPage} purpose
     * {@code .widget}). Main thread.
     */
    public interface WidgetListener {
        /** The page became ready (again after a reload; a {@code signal} after an {@code auto} one too). */
        void onReady(org.relaychat.agent.apps.WidgetReports.Ready ready);

        /** Open the app at this path: a tap outside an interactive widget's controls, a link, {@code relay.widget.open}. */
        void onOpen(String path);

        /** The person used one of an interactive widget's controls. */
        void onUsed();
    }

    /**
     * A widget's {@code relay.widget.card(fields, {at})} and {@code relay.widget.needsPerson({blocker, url})} (docs
     * relay-hub-live.md §2): a card run collects them, a tile on screen forwards card() to the Hub. A page without one (a
     * plain snapshot) drops them. Main thread.
     */
    public interface CardListener {
        /** {@code fields}: the card's template fields; {@code at}: the value's own time (ms), or null; {@code calledAt}: now. */
        void onCard(JsonObject fields, Long at, long calledAt);

        void onNeedsPerson(String blocker, String url);
    }

    /** What the screen hosting the page does for it. */
    public interface Host {
        /**
         * A link out of the app (a main-frame navigation to a website or another scheme, {@code relay.openLink}): the
         * host opens it by its open mode, carried as the {@code relay-open} marker at the end of the url's fragment
         * ({@link org.relaychat.agent.links.LinkOpen}; none: Relay's in-app browser). Main thread.
         */
        void openExternal(String url);

        /** A widget's link did not open (no tap behind it, or not on screen): for the app's log, once per load and reason. */
        default void onLinkNotOpened(String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
        }

        /** A load finished (the page's screen updates its capsule, the browsing context). */
        void onLoad(LoadReport report);

        /** The WebView was replaced (its renderer went away): the screen puts the new one where the old one was. */
        void onWebViewReplaced(WebView replacement);
    }

    /**
     * Where the page's {@code relay.fetch} / {@code relay.browse} / {@code relay.agent} requests go (phases 5, 6): told on
     * the main thread, answered from any thread with {@link NativeCall#answer}.
     */
    public interface NativeHandler {
        void request(NativeCall call);
    }

    /** One request of the page: {@code op} ({@code fetch}, {@code browse}, {@code browse.close}, {@code agent}). */
    public static final class NativeCall implements org.relaychat.agent.agentcalls.AgentCalls.Cancel {
        public final String appId;
        /** The widget's id when the call comes from a widget page; null from an app screen. */
        public final String widget;
        public final String op;
        public final JsonObject message;
        /** The request's body (relay.fetch), or null. */
        public final byte[] body;
        final int rid;
        final long generation;
        private final AppWebPage page;
        private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean answered = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile Runnable onCancel;
        /** Where the call comes from for the activity log; a snapshot's handler says {@code snapshot}. */
        private volatile String origin;
        /** Runs once the call is answered (a snapshot counts its helper calls in flight). */
        private final java.util.concurrent.atomic.AtomicReference<Runnable> onAnswered = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        /** Sees the answer's head before it goes to the page (a card run reads each helper's code, blockers and URL). */
        private volatile AnswerObserver answerObserver;

        NativeCall(AppWebPage page, String op, JsonObject message, byte[] body, int rid, long generation) {
            this.page = page;
            this.appId = page.appId;
            this.widget = page.widgetSpec != null ? page.widgetSpec.id : null;
            this.op = op;
            this.message = message;
            this.body = body;
            this.rid = rid;
            this.generation = generation;
        }

        /** {@code app} (an app screen), {@code widget} (a widget page) or {@code snapshot} (a bot's offscreen look). */
        public String origin() {
            String o = origin;
            return o != null ? o : widget != null ? "widget" : "app";
        }

        public void setOrigin(String origin) {
            this.origin = origin;
        }

        /** What a card run reads of a helper's answer: its head ({@code ok}, {@code error}, {@code blockers}, {@code url} …). */
        public interface AnswerObserver {
            void answered(NativeCall call, JsonObject head);
        }

        /** {@code o} sees the answer's head (once, on the answering thread), before {@link #onAnswered}. */
        public void setAnswerObserver(AnswerObserver o) {
            answerObserver = o;
        }

        /** {@code r} runs once when the call is answered (at once if it already was). */
        public void onAnswered(Runnable r) {
            onAnswered.set(r);
            if (answered.get()) runAnswered();
        }

        private void runAnswered() {
            Runnable r = onAnswered.getAndSet(null);
            if (r != null) {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    Log.w(TAG, "answered " + op, e);
                }
            }
        }

        /** The page aborted it ({@code AbortSignal}), went to a new document, or closed. */
        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        /** Runs at once when the call is cancelled (on whichever thread cancels it). */
        public void onCancel(Runnable r) {
            onCancel = r;
            if (cancelled.get()) r.run();
        }

        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                Runnable r = onCancel;
                if (r != null) {
                    try {
                        r.run();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "cancel " + op, e);
                    }
                }
            }
        }

        /** The answer: {@code head} (JSON), a browse value spliced in as {@code value} (JSON text), and a body. Any thread. */
        public void answer(JsonObject head, String valueJson, byte[] body) {
            if (!answered.compareAndSet(false, true)) return;
            AnswerObserver o = answerObserver;
            if (o != null) {
                try {
                    o.answered(this, head);
                } catch (RuntimeException e) {
                    Log.w(TAG, "answer observer " + op, e);
                }
            }
            page.reply(this, head, valueJson, body);
            runAnswered();
        }
    }

    /** One page load: the version it showed, when, and the errors it logged. */
    public static final class LoadReport {
        public String version = "";
        public final long started;
        public long finished;
        public final List<String> errors = new ArrayList<String>();
        public String failed;
        final long seq;

        LoadReport(long started, long seq) {
            this.started = started;
            this.seq = seq;
        }

        public long durationMs() {
            return (finished > 0 ? finished : SystemClock.elapsedRealtime()) - started;
        }
    }

    private static String bridgeSource;
    private static String widgetSource;

    public final String appId;
    public final String account;
    public final String host;
    public final Purpose purpose;
    private final Context baseContext;
    private final AppRouter.Source source;
    private final AppRouter router;
    private final Host hostCallbacks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ReloadPolicy policy;
    private volatile boolean dark;
    private WebView webView;
    /** The WebView's own profile (false: the default profile, the account in the host). */
    public final boolean onProfile;
    private volatile boolean destroyed;

    private final Object lock = new Object();
    private final List<String> console = new ArrayList<String>();
    private LoadReport current;
    private LoadReport lastLoad;
    private long loadSeq;
    private int loads;
    private long headChangedAt = -1;
    private JsonObject resetResult;
    private CountDownLatch resetLatch;
    private int rendererRestarts;
    private String startPath = "/";
    /** A widget page: its spec, size and theme (null otherwise). */
    private final org.relaychat.agent.apps.AppManifest.Widget widgetSpec;
    private final org.relaychat.agent.apps.AppManifest.Size widgetSize;
    private WidgetTheme widgetTheme;
    private volatile WidgetListener widgetListener;
    private androidx.webkit.ScriptHandler widgetScript;
    /** Where the page is shown (docs relay-apps-layout.md): {@code card} (expanded on the Apps tab) or {@code screen}. */
    private volatile String presentation = "screen";
    /** When the page's root scroller last overscrolled at its top (uptime ms; 0: never). */
    private volatile long topOverscrollAt;
    private androidx.webkit.ScriptHandler presentationScript;
    private volatile org.relaychat.agent.apps.WidgetReports.Ready widgetReady;
    private int answerSeq;
    private final Map<Integer, android.webkit.ValueCallback<String>> answers = new java.util.HashMap<Integer, android.webkit.ValueCallback<String>>();
    private volatile NativeHandler nativeHandler;
    /** The document's generation: a new main document cancels the calls of the one before. */
    private long generation;
    private JavaScriptReplyProxy replyProxy;
    private final Map<Integer, NativeCall> calls = new java.util.HashMap<Integer, NativeCall>();
    /** Request bodies that arrived before their JSON (ArrayBuffer messages: [uint32 rid][bytes]). */
    private final Map<Integer, byte[]> bodies = new java.util.HashMap<Integer, byte[]>();

    private AppWebPage(Context context, String appId, String account, AppRouter.Source source, boolean dark, Purpose purpose, Host host) {
        this(context, appId, account, source, dark, purpose, host, null, null, null, null);
    }

    private AppWebPage(Context context, String appId, String account, AppRouter.Source source, boolean dark, Purpose purpose, Host host,
                       org.relaychat.agent.apps.AppManifest.Widget widget, org.relaychat.agent.apps.AppManifest.Size size, WidgetTheme theme,
                       WidgetListener listener) {
        this.widgetSpec = widget;
        this.widgetSize = size;
        this.widgetTheme = theme;
        this.widgetListener = listener;
        this.baseContext = context;
        this.appId = appId.toLowerCase(java.util.Locale.ROOT);
        this.account = account;
        this.source = source;
        this.dark = dark;
        this.purpose = purpose;
        this.hostCallbacks = host;
        this.host = AppProfiles.host(this.appId, account);
        this.router = new AppRouter(this.appId, this.host, source, "window.__relayReport");
        this.policy = new ReloadPolicy(new ReloadPolicy.Scheduler() {
            @Override
            public ReloadPolicy.Cancellable schedule(final Runnable work, long delayMs) {
                main.postDelayed(work, delayMs);
                return new ReloadPolicy.Cancellable() {
                    @Override
                    public void cancel() {
                        main.removeCallbacks(work);
                    }
                };
            }
        }, new ReloadPolicy.Page() {
            @Override
            public String pinnedVersion() {
                return AppWebPage.this.pinnedVersion();
            }

            @Override
            public String headVersion() {
                return AppWebPage.this.headVersion();
            }

            @Override
            public void reloadToHead() {
                AppWebPage.this.reloadToHead();
            }

            @Override
            public void dispatchData() {
                dispatchDataEvent();
            }
        });
        this.webView = makeWebView();
        this.onProfile = lastOnProfile;
    }

    private boolean lastOnProfile;

    /**
     * A widget page (main thread): the app's {@code entry} loaded top level at its origin with {@code ?widget=<id>&size=
     * <s>}, transparent, no scrolling, overscroll or selection, {@code prefers-color-scheme} from {@code theme}, the
     * widget script at document start after the bridge. Nothing loads until {@link #load}.
     */
    public static AppWebPage createWidget(Context context, String appId, String account, AppRouter.Source source,
                                          org.relaychat.agent.apps.AppManifest.Widget widget, org.relaychat.agent.apps.AppManifest.Size size,
                                          WidgetTheme theme, Host host, WidgetListener listener) {
        if (bridgeSource == null) {
            bridgeSource = asset(context, "relay-agent/app-bridge.js");
        }
        if (widgetSource == null) {
            widgetSource = asset(context, "relay-agent/widget.js");
        }
        return new AppWebPage(context, appId, account, source, theme.dark, Purpose.WIDGET, host, widget, size, theme, listener);
    }

    /** A new page (main thread); nothing loads until {@link #load}. */
    public static AppWebPage create(Context context, String appId, String account, AppRouter.Source source, boolean dark, Purpose purpose, Host host) {
        if (bridgeSource == null) {
            bridgeSource = asset(context, "relay-agent/app-bridge.js");
        }
        return new AppWebPage(context, appId, account, source, dark, purpose, host);
    }

    static String asset(Context context, String name) {
        try (java.io.InputStream in = context.getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("missing asset " + name, e);
        }
    }

    /** A context whose theme (and night mode) says light or dark: WebView's {@code prefers-color-scheme} reads it. */
    static Context themed(Context base, boolean dark) {
        ContextThemeWrapper wrapper = new ContextThemeWrapper(base, dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        Configuration config = new Configuration();
        config.uiMode = (base.getResources().getConfiguration().uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        wrapper.applyOverrideConfiguration(config);
        return wrapper;
    }

    @SuppressLint({"SetJavaScriptEnabled", "RequiresFeature"})
    private WebView makeWebView() {
        WebView w = new WebView(themed(baseContext, dark)) {
            @Override
            protected void onOverScrolled(int scrollX, int scrollY, boolean clampedX, boolean clampedY) {
                super.onOverScrolled(scrollX, scrollY, clampedX, clampedY);
                // The root scroller hit its top: an expanded card may take the downward drag (docs relay-apps-layout.md).
                if (clampedY && scrollY <= 0) topOverscrollAt = android.os.SystemClock.uptimeMillis();
            }
        };
        // The profile first: nothing else may be done with a WebView before it gets its profile.
        lastOnProfile = AppProfiles.apply(w, account);
        if (purpose == Purpose.WIDGET) watchTaps(w);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            // The page's own dark styles (prefers-color-scheme), never Chrome's automatic darkening.
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false);
        }
        boolean widget = purpose == Purpose.WIDGET;
        if (widget) {
            // Over native glass: transparent, no scrolling or overscroll (the Apps tab scrolls), no selection or long
            // press menu; laid out at its tile's size (no wide viewport). Touches: the tile decides (non-interactive
            // widgets are tapped as a whole).
            w.setBackgroundColor(0x00000000);
            w.setVerticalScrollBarEnabled(false);
            w.setHorizontalScrollBarEnabled(false);
            w.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
            s.setUseWideViewPort(false);
            s.setLoadWithOverviewMode(false);
            s.setSupportZoom(false);
            s.setBuiltInZoomControls(false);
            w.setLongClickable(false);
            w.setHapticFeedbackEnabled(false);
            w.setOnLongClickListener(new android.view.View.OnLongClickListener() {
                @Override
                public boolean onLongClick(android.view.View v) {
                    return true;
                }
            });
            w.setImportantForAccessibility(widgetSpec.interactive ? android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    : android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        } else {
            w.setBackgroundColor(dark ? 0xFF000000 : 0xFFFFFFFF);
            w.setOverScrollMode(WebView.OVER_SCROLL_IF_CONTENT_SCROLLS);
        }
        // The agent's page runtime (its document-start prelude: small, the page script itself comes only when used) and
        // the app's console for its `console` verb; widget pages have it too (the debug remote's widget-js).
        ScriptRuntime.onBrowserWebView(w);
        ScriptRuntime runtime = ScriptRuntime.of(w);
        if (runtime != null) {
            runtime.setConsoleSource(new ScriptRuntime.ConsoleSource() {
                @Override
                public String[] lines() {
                    return consoleLines();
                }
            });
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(w, bridgeSource, APP_ORIGINS);
            if (widget) {
                // After the bridge (scripts run in the order they were added).
                widgetScript = WebViewCompat.addDocumentStartJavaScript(w, widgetScriptSource(), APP_ORIGINS);
            } else if (purpose == Purpose.SHOW) {
                presentationScript = WebViewCompat.addDocumentStartJavaScript(w, presentationSource(presentation, false), APP_ORIGINS);
            }
        } else {
            Log.w(TAG, "no document-start scripts: the bridge is added at page start (console of the first scripts lost)");
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(w, NATIVE_OBJECT, APP_ORIGINS, new WebViewCompat.WebMessageListener() {
                @Override
                public void onPostMessage(WebView view, WebMessageCompat message, Uri sourceOrigin, boolean isMainFrame, JavaScriptReplyProxy reply) {
                    onMessage(message, sourceOrigin, isMainFrame, reply);
                }
            });
        }
        w.setWebViewClient(new Client());
        w.setWebChromeClient(new android.webkit.WebChromeClient());
        return w;
    }

    public WebView webView() {
        return webView;
    }

    /** Where relay.fetch / relay.browse / relay.agent go; without one they answer {@code not_supported}. */
    public void setNativeHandler(NativeHandler handler) {
        nativeHandler = handler;
    }

    /**
     * A snapshot page (a bot's look, a Hub card's run): its {@code localStorage} / {@code sessionStorage} writes go to an
     * in-memory overlay that dies with the page; reads see the app's real storage (iOS
     * {@code RelayAppPage.snapshotStorageScript}). The WebView storage is shared with the person's live pages, and a
     * snapshot whose {@code relay.browse} was refused saved its "no connection" state over the last good data, which the
     * live tile then showed (vitalik review 2026-12-21, «Прогресс»). Call before {@link #load()}. A live Hub card's run is
     * the person's own refresh and is not sandboxed (as on iOS).
     */
    public void sandboxStorage() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, SNAPSHOT_STORAGE_SOURCE, APP_ORIGINS);
        } else {
            Log.w(TAG, "no document-start scripts: a snapshot's storage writes are not sandboxed");
        }
    }

    /** The overlay script of {@link #sandboxStorage()} (the same source as iOS). */
    public static final String SNAPSHOT_STORAGE_SOURCE = "(function () {\n"
            + "  var hasOwn = Object.prototype.hasOwnProperty;\n"
            + "  function overlay(real) {\n"
            + "    var set = Object.create(null), gone = Object.create(null), cleared = false;\n"
            + "    function realGet(k) { try { return real ? real.getItem(k) : null; } catch (e) { return null; } }\n"
            + "    function get(k) { k = String(k); if (hasOwn.call(set, k)) return set[k]; if (cleared || gone[k]) return null; return realGet(k); }\n"
            + "    function keys() {\n"
            + "      var out = [], seen = Object.create(null), i, k;\n"
            + "      if (!cleared && real) {\n"
            + "        try { for (i = 0; i < real.length; i++) { k = real.key(i); if (k !== null && !gone[k]) { seen[k] = 1; out.push(k); } } } catch (e) {}\n"
            + "      }\n"
            + "      for (k in set) { if (!seen[k]) out.push(k); }\n"
            + "      return out;\n"
            + "    }\n"
            + "    var api = {\n"
            + "      getItem: get,\n"
            + "      setItem: function (k, v) { k = String(k); set[k] = String(v); delete gone[k]; },\n"
            + "      removeItem: function (k) { k = String(k); delete set[k]; gone[k] = 1; },\n"
            + "      clear: function () { set = Object.create(null); gone = Object.create(null); cleared = true; },\n"
            + "      key: function (i) { var ks = keys(); return i >= 0 && i < ks.length ? ks[i] : null; }\n"
            + "    };\n"
            + "    var proto = Object.create(typeof Storage === \"function\" ? Storage.prototype : Object.prototype);\n"
            + "    // As a Storage: methods on the prototype, keys as properties (storage.key, storage[k], k in storage,\n"
            + "    // Object.keys, for…in, delete, assignment).\n"
            + "    return new Proxy(Object.create(proto), {\n"
            + "      get: function (t, p) {\n"
            + "        if (p === \"length\") return keys().length;\n"
            + "        if (typeof p === \"symbol\") return undefined;\n"
            + "        if (hasOwn.call(api, p)) return api[p];\n"
            + "        var v = get(p);\n"
            + "        return v === null ? undefined : v;\n"
            + "      },\n"
            + "      set: function (t, p, v) { if (typeof p !== \"symbol\") api.setItem(p, v); return true; },\n"
            + "      has: function (t, p) { return typeof p !== \"symbol\" && (hasOwn.call(api, p) || p === \"length\" || get(p) !== null); },\n"
            + "      deleteProperty: function (t, p) { if (typeof p !== \"symbol\") api.removeItem(p); return true; },\n"
            + "      ownKeys: function () { return keys(); },\n"
            + "      getOwnPropertyDescriptor: function (t, p) {\n"
            + "        if (typeof p === \"symbol\") return undefined;\n"
            + "        var v = get(p);\n"
            + "        return v === null ? undefined : { value: v, writable: true, enumerable: true, configurable: true };\n"
            + "      },\n"
            + "      getPrototypeOf: function () { return proto; }\n"
            + "    });\n"
            + "  }\n"
            + "  var on = true;\n"
            + "  [\"localStorage\", \"sessionStorage\"].forEach(function (name) {\n"
            + "    var real = null, made = null;\n"
            + "    try { real = window[name]; } catch (e) {}\n"
            + "    try { made = overlay(real); Object.defineProperty(window, name, { value: made, configurable: true, enumerable: true }); } catch (e) {}\n"
            + "    try { if (window[name] !== made) on = false; } catch (e) { on = false; }\n"
            + "  });\n"
            + "  window.__relaySnapshotStorage = on;\n"
            + "})();\n";

    /** Calls in flight (debug state). */
    public int nativeCalls() {
        synchronized (lock) {
            return calls.size();
        }
    }

    public String pinnedVersion() {
        AppSnapshot p = router.pinned();
        return p != null ? p.version : null;
    }

    public String headVersion() {
        AppSummary app = source.app(appId);
        return app != null ? app.headVersion() : null;
    }

    /** The widget script with this page's config and theme. */
    private String widgetScriptSource() {
        JsonObject config = new JsonObject();
        config.addProperty("id", widgetSpec.id);
        config.addProperty("size", widgetSize.wire);
        config.addProperty("interactive", widgetSpec.interactive);
        config.addProperty("open", widgetSpec.open);
        config.addProperty("opens", widgetSpec.opens);
        return widgetSource.replace("__RELAY_WIDGET_CONFIG__", Util.toJson(config))
                .replace("__RELAY_WIDGET_THEME__", widgetTheme.cssJson())
                .replace("__RELAY_WIDGET_DARK__", String.valueOf(widgetTheme.dark));
    }

    /** The root (or a route such as {@code /#today}) of the app; a widget's entry with its id and size. */
    public String rootUrl() {
        if (purpose == Purpose.WIDGET) {
            return "https://" + host + "/" + Uri.encode(widgetSpec.entry, "/") + "?widget=" + widgetSpec.id + "&size=" + widgetSize.wire;
        }
        return "https://" + host + (startPath != null && startPath.startsWith("/") ? startPath : "/");
    }

    public void setStartPath(String path) {
        startPath = path;
    }

    /** Loads the app's cached head (main thread). */
    public void load() {
        if (purpose == Purpose.RESET) {
            webView.loadUrl("https://" + host + "/__relay/reset");
        } else {
            webView.loadUrl(rootUrl());
        }
    }

    /** Relay's theme changed: the next load follows it (a new WebView is needed for {@code prefers-color-scheme}). */
    public boolean isDark() {
        return dark;
    }

    // MARK: Changes from sync

    /** A new head: the page reloads 120 ms after the last of a burst (only when it does not show the head yet). */
    public void headChanged() {
        synchronized (lock) {
            headChangedAt = SystemClock.elapsedRealtime();
        }
        policy.headChanged();
    }

    /** New data: {@code relay:data} 80 ms after the last change. */
    public void dataChanged() {
        policy.dataChanged();
    }

    public int reloads() {
        return policy.reloads();
    }

    /** Reloads on the cached head, keeping the scroll position (the page's session storage carries it). Main thread. */
    public void reloadToHead() {
        if (destroyed) return;
        final String url = webView.getUrl();
        if (url == null || loads() == 0 || !isAppUrl(url)) {
            load();
            return;
        }
        webView.evaluateJavascript("try { sessionStorage.setItem('__relay_scroll', JSON.stringify([window.scrollX, window.scrollY])) } catch (e) {}; 0",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (destroyed) return;
                        String now = webView.getUrl();
                        if (now != null && isAppUrl(now)) {
                            webView.reload();
                        } else {
                            load();
                        }
                    }
                });
    }

    boolean isAppUrl(String url) {
        Uri u = Uri.parse(url);
        return u.getHost() != null && u.getHost().equalsIgnoreCase(host);
    }

    /**
     * The widget's relevance changed (relevance design §3.6): {@code relay.widget.relevance} is replaced and
     * {@code relay:relevance} fires with it (main thread). {@code json} is the verdict object.
     */
    public void dispatchRelevance(String json) {
        if (destroyed || webView == null) return;
        webView.evaluateJavascript("try { window.__relaySetRelevance && window.__relaySetRelevance(" + json + ") } catch (e) {}; 0", null);
    }

    /** {@code relay:state} with {@code {key, value}} for {@code relay.state.onChange} (main thread). */
    public void dispatchState(String json) {
        if (destroyed || webView == null) return;
        webView.evaluateJavascript("try { window.dispatchEvent(new CustomEvent('relay:state', {detail: " + json + "})) } catch (e) {}; 0", null);
    }

    /** {@code relay:data} with the keys and when (main thread). */
    public void dispatchDataEvent() {
        if (destroyed || loads() == 0) return;
        AppData data = source.data(appId);
        if (data == null) return;
        JsonArray keys = new JsonArray();
        for (String k : data.keys()) keys.add(k);
        String script = "window.dispatchEvent(new CustomEvent('relay:data', {detail: {keys: " + keys + ", updatedAt: " + data.updatedAt
                + ", etag: " + Util.toJson(new JsonPrimitive(data.etag)) + "}})); 0";
        webView.evaluateJavascript(script, null);
    }

    // MARK: Widgets

    public org.relaychat.agent.apps.AppManifest.Widget widgetSpec() {
        return widgetSpec;
    }

    public org.relaychat.agent.apps.AppManifest.Size widgetSize() {
        return widgetSize;
    }

    public WidgetTheme widgetTheme() {
        return widgetTheme;
    }

    /** What the page reported when it became ready (null while it loads). */
    public org.relaychat.agent.apps.WidgetReports.Ready widgetReady() {
        return widgetReady;
    }

    public void setWidgetListener(WidgetListener listener) {
        widgetListener = listener;
    }

    private volatile CardListener cardListener;

    /** Where the widget's card() / needsPerson() go; null (the default, a plain snapshot): dropped. */
    public void setCardListener(CardListener listener) {
        cardListener = listener;
    }

    /** Asks the widget script ({@code __relayWidgetAsk}); the answer (a JSON string's value, or null) on the main thread. */
    private void askWidget(String what, int token, String arg, final android.webkit.ValueCallback<String> done) {
        if (destroyed) {
            if (done != null) done.onReceiveValue(null);
            return;
        }
        webView.evaluateJavascript("(function () { try { return window.__relayWidgetAsk ? window.__relayWidgetAsk(" + Util.toJson(new JsonPrimitive(what))
                + ", " + token + ", " + (arg != null ? arg : "null") + ") : 'missing'; } catch (e) { return 'error'; } })()", new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if (done == null) return;
                String v = value != null && value.length() >= 2 && value.startsWith("\"") ? value.substring(1, value.length() - 1) : null;
                done.onReceiveValue(v);
            }
        });
    }

    /**
     * The bot's data changed (iOS {@code deliverDataToWidget}): a page that listens gets {@code relay:data}; one that read
     * the data at load without listening is reloaded; one that never read it is left alone. {@code done}: event,
     * reload or none (main thread).
     */
    public void deliverDataToWidget(final android.webkit.ValueCallback<String> done) {
        AppData data = source.data(appId);
        if (destroyed || loads() == 0 || data == null) {
            reloadToHead();
            if (done != null) done.onReceiveValue("reload");
            return;
        }
        JsonObject detail = new JsonObject();
        JsonArray keys = new JsonArray();
        for (String k : data.keys()) keys.add(k);
        detail.add("keys", keys);
        detail.addProperty("updatedAt", data.updatedAt);
        detail.addProperty("etag", data.etag);
        askWidget("data", 0, Util.toJson(detail), new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String outcome) {
                if (!"event".equals(outcome) && !"none".equals(outcome)) {
                    outcome = "reload";
                    reloadToHead();
                }
                if (done != null) done.onReceiveValue(outcome);
            }
        });
    }

    /**
     * The app was closed or the tab came back after a while (iOS {@code refreshWidget}): {@code relay.widget.onRefresh}
     * runs, or the page reloads when it registered none. {@code done}: event, reload or loading (main thread).
     */
    public void refreshWidget(final android.webkit.ValueCallback<String> done) {
        if (destroyed || loads() == 0) {
            if (done != null) done.onReceiveValue("loading");
            return;
        }
        askWidget("refresh", 0, null, new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String outcome) {
                if (!"event".equals(outcome)) {
                    outcome = "reload";
                    widgetReady = null;
                    reloadToHead();
                }
                if (done != null) done.onReceiveValue(outcome);
            }
        });
    }

    /**
     * Waits (main thread, callback) until the page has nothing more to draw for now: two frames with nothing in flight
     * and no transition or finite animation running, at most {@code timeoutMs}. False when it did not settle in time
     * or cannot say (not loaded, reloaded meanwhile, frames not running).
     */
    public void widgetSettled(long timeoutMs, final android.webkit.ValueCallback<Boolean> done) {
        if (destroyed || loads() == 0 || widgetReady == null) {
            done.onReceiveValue(false);
            return;
        }
        final int token;
        synchronized (lock) {
            token = ++answerSeq;
        }
        final boolean[] finished = {false};
        final Runnable timeout = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    answers.remove(token);
                }
                if (!finished[0]) {
                    finished[0] = true;
                    done.onReceiveValue(false);
                }
            }
        };
        synchronized (lock) {
            answers.put(token, new android.webkit.ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    main.removeCallbacks(timeout);
                    if (!finished[0]) {
                        finished[0] = true;
                        done.onReceiveValue("settled".equals(value));
                    }
                }
            });
        }
        main.postDelayed(timeout, timeoutMs + 600);
        askWidget("settled", token, String.valueOf(timeoutMs), null);
    }

    // MARK: Presentation (docs relay-apps-layout.md)

    /**
     * Tells the page where it is shown: {@code card} (expanded in place on the Apps tab) or {@code screen} (full
     * screen): {@code relay.presentation}, {@code <html class="relay-card">}, and a {@code relay:presentation} event
     * ({@code {detail: {presentation}}}) on every change and after each load. The same page moves from a card to the
     * screen without a reload. Main thread.
     */
    @SuppressLint("RequiresFeature")
    public void setPresentation(String value) {
        if (destroyed || purpose != Purpose.SHOW || value == null) return;
        boolean changed = !value.equals(presentation);
        presentation = value;
        if (!changed) return;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            if (presentationScript != null) presentationScript.remove();
            presentationScript = WebViewCompat.addDocumentStartJavaScript(webView, presentationSource(value, false), APP_ORIGINS);
        }
        if (loads() > 0) sendPresentation();
    }

    public String presentation() {
        return presentation;
    }

    /** The page's root scroller overscrolled at its top (clamped) at or after {@code sinceUptimeMs}. */
    public boolean overscrolledTopSince(long sinceUptimeMs) {
        return topOverscrollAt >= sinceUptimeMs && topOverscrollAt > 0;
    }

    private void sendPresentation() {
        if (destroyed || purpose != Purpose.SHOW) return;
        webView.evaluateJavascript(presentationSource(presentation, true), null);
    }

    /**
     * The script: at document start it sets the value and, once the document is parsed, the class (a class set before the
     * parser reaches {@code <html>} would drop the page's own); later it toggles the class and sends the event.
     */
    static String presentationSource(String value, boolean event) {
        String p = Util.toJson(new JsonPrimitive(value));
        String cls = "function(){try{document.documentElement.classList.toggle('relay-card',p==='card')}catch(e){}}";
        return "(function(p){try{var r=window.relay;if(!r){r={};window.relay=r}r.presentation=p}catch(e){}"
                + (event ? "(" + cls + ")();try{window.dispatchEvent(new CustomEvent('relay:presentation',{detail:{presentation:p}}))}catch(e){}"
                        : "try{document.addEventListener('DOMContentLoaded'," + cls + ")}catch(e){}")
                + "})(" + p + "); 0";
    }

    /** The theme changed: the CSS variables and {@code relay-dark} at once, and the document-start script for later loads. */
    public void updateWidgetTheme(WidgetTheme theme) {
        if (purpose != Purpose.WIDGET || theme.equals(widgetTheme) || destroyed) return;
        widgetTheme = theme;
        if (widgetScript != null) {
            widgetScript.remove();
            widgetScript = WebViewCompat.addDocumentStartJavaScript(webView, widgetScriptSource(), APP_ORIGINS);
        }
        webView.evaluateJavascript("window.__relayWidgetTheme && window.__relayWidgetTheme(" + theme.cssJson() + ", " + theme.dark + "); 0", null);
    }

    // MARK: Loads

    public int loads() {
        synchronized (lock) {
            return loads;
        }
    }

    public String[] consoleLines() {
        synchronized (lock) {
            return console.toArray(new String[0]);
        }
    }

    /** The main document's request (WebView's IO thread): a new load starts, with a fresh console. */
    private void loadStarted() {
        widgetReady = null;
        synchronized (lock) {
            console.clear();
            current = new LoadReport(SystemClock.elapsedRealtime(), ++loadSeq);
        }
        cancelCalls();
    }

    /** Every call of the document so far is cancelled (a new document, the page's end; iOS: WebKit's stop). */
    private void cancelCalls() {
        List<NativeCall> list;
        synchronized (lock) {
            generation++;
            list = new ArrayList<NativeCall>(calls.values());
            calls.clear();
            bodies.clear();
        }
        for (NativeCall c : list) c.cancel();
    }

    private void loadFinished(String failed) {
        LoadReport report;
        synchronized (lock) {
            report = current;
            if (report == null) return;
            current = null;
            report.finished = SystemClock.elapsedRealtime();
            String v = pinnedVersion();
            report.version = v != null ? v : "";
            report.failed = failed;
            loads++;
            lastLoad = report;
            lock.notifyAll();
        }
        // Every load: the page hears where it is (a card, the screen) once it has run its scripts.
        if (failed == null) sendPresentation();
        if (hostCallbacks != null) hostCallbacks.onLoad(report);
    }

    public LoadReport lastLoad() {
        synchronized (lock) {
            return lastLoad;
        }
    }

    /** Waits (not on the main thread) until a load of {@code version} (any when null) has finished; null after the timeout. */
    public LoadReport waitForLoad(String version, long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + Math.max(0, timeoutMs);
        synchronized (lock) {
            while (true) {
                if (lastLoad != null && current == null && (version == null || version.equals(lastLoad.version))) {
                    return lastLoad;
                }
                long left = end - SystemClock.elapsedRealtime();
                if (left <= 0 || destroyed) return null;
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /**
     * The agent's load report (iOS {@code loadReport}): waits up to {@code timeoutMs} for the page to show
     * {@code version} (reloading it when the device's head is that version and nothing is loading or scheduled).
     */
    public JsonObject loadReport(String version, long timeoutMs) {
        long started = SystemClock.elapsedRealtime();
        boolean kick;
        synchronized (lock) {
            kick = !(version.equals(pinnedVersion()) && current == null) && current == null && version.equals(headVersion()) && !policy.reloadPending();
        }
        if (kick) {
            headChanged();
        }
        LoadReport report = waitForLoad(version, timeoutMs);
        JsonObject result = new JsonObject();
        result.addProperty("open", true);
        result.addProperty("app", appId);
        if (report == null) {
            result.addProperty("reloaded", false);
            String shown = pinnedVersion();
            result.addProperty("shown_version", shown != null ? shown : "");
            result.addProperty("detail", "the open app did not finish loading " + version + " within " + timeoutMs + " ms");
            result.add("console", tail(30));
            return result;
        }
        result.addProperty("reloaded", true);
        result.addProperty("version", report.version);
        result.addProperty("load_ms", report.durationMs());
        long changed;
        synchronized (lock) {
            changed = headChangedAt;
        }
        if (changed >= 0 && report.finished >= changed) {
            result.addProperty("update_to_loaded_ms", report.finished - changed);
        }
        result.addProperty("waited_ms", SystemClock.elapsedRealtime() - started);
        JsonArray errors = new JsonArray();
        synchronized (lock) {
            for (String e : report.errors) errors.add(e);
        }
        result.add("errors", errors);
        if (report.failed != null) result.addProperty("failed", report.failed);
        result.add("console", tail(30));
        result.addProperty("title", onMain(new java.util.concurrent.Callable<String>() {
            @Override
            public String call() {
                String t = destroyed ? null : webView.getTitle();
                return t != null ? t : "";
            }
        }, ""));
        return result;
    }

    private JsonArray tail(int n) {
        JsonArray a = new JsonArray();
        synchronized (lock) {
            for (int i = Math.max(0, console.size() - n); i < console.size(); i++) a.add(console.get(i));
        }
        return a;
    }

    /** The open page's state (debug remote). */
    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("app", appId);
        o.addProperty("host", host);
        o.addProperty("profile", onProfile ? AppProfiles.profileName(account) : "default (account in the host)");
        String v = pinnedVersion();
        o.addProperty("version", v != null ? v : "");
        synchronized (lock) {
            o.addProperty("loads", loads);
            o.addProperty("loading", current != null);
            o.addProperty("consoleLines", console.size());
            if (lastLoad != null) {
                o.addProperty("lastLoadMs", lastLoad.durationMs());
                o.addProperty("lastLoadVersion", lastLoad.version);
                o.addProperty("lastLoadErrors", lastLoad.errors.size());
            }
            o.addProperty("rendererRestarts", rendererRestarts);
        }
        o.addProperty("reloads", policy.reloads());
        o.addProperty("dark", dark);
        o.add("console", tail(40));
        return o;
    }

    // MARK: Storage reset

    /** Reset Data with the page open: the page clears its origin's storage, then reloads. Blocks ≤ timeout. */
    public JsonObject clearStorageInPage(long timeoutMs) {
        final CountDownLatch latch = beginReset();
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                webView.evaluateJavascript("(async () => { " + AppRouter.CLEAR_STORAGE_BODY + " })().then((o) => window.__relayReport(o), (e) => window.__relayReport({error: String(e)})); 0", null);
            }
        });
        JsonObject out = awaitReset(latch, timeoutMs);
        main.post(new Runnable() {
            @Override
            public void run() {
                reloadToHead();
            }
        });
        return out;
    }

    /** A {@link Purpose#RESET} page: loads the reset page at the app's origin and waits for it. Blocks ≤ timeout. */
    public JsonObject runReset(long timeoutMs) {
        final CountDownLatch latch = beginReset();
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) load();
            }
        });
        return awaitReset(latch, timeoutMs);
    }

    private CountDownLatch beginReset() {
        synchronized (lock) {
            resetResult = null;
            resetLatch = new CountDownLatch(1);
            return resetLatch;
        }
    }

    private JsonObject awaitReset(CountDownLatch latch, long timeoutMs) {
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (lock) {
            return resetResult;
        }
    }

    // MARK: Messages from the page (main thread)

    private void onMessage(WebMessageCompat message, Uri sourceOrigin, boolean isMainFrame, JavaScriptReplyProxy reply) {
        // Only this app's own top frame: a third-party iframe in the app, or another app, cannot use the channel.
        if (!isMainFrame || sourceOrigin == null || sourceOrigin.getHost() == null || !sourceOrigin.getHost().equalsIgnoreCase(host)
                || !"https".equals(sourceOrigin.getScheme())) {
            return;
        }
        if (message.getType() == WebMessageCompat.TYPE_ARRAY_BUFFER) {
            byte[] framed = message.getArrayBuffer();
            if (framed != null && framed.length >= 4) {
                int rid = java.nio.ByteBuffer.wrap(framed, 0, 4).getInt();
                synchronized (lock) {
                    bodies.put(rid, java.util.Arrays.copyOfRange(framed, 4, framed.length));
                    while (bodies.size() > 32) bodies.remove(bodies.keySet().iterator().next());
                }
            }
            return;
        }
        if (message.getType() != WebMessageCompat.TYPE_STRING) {
            return;
        }
        JsonObject m = Util.parseObject(message.getData());
        if (m == null) return;
        String op = Util.str(m, "op");
        if (op != null) {
            onRequest(op, m, reply);
            return;
        }
        String type = Util.str(m, "type");
        if ("console".equals(type)) {
            String level = Util.str(m, "level");
            appendConsole((level != null ? level : "log") + ": " + orEmpty(Util.str(m, "text")));
        } else if ("error".equals(type)) {
            String kind = Util.str(m, "kind");
            String text = orEmpty(Util.str(m, "text"));
            appendConsole("resource".equals(kind) ? "error: " + text : (kind != null ? kind : "error") + ": " + text);
        } else if (type != null && type.startsWith("widget-") && purpose == Purpose.WIDGET) {
            onWidgetMessage(type, m);
        } else if ("reset".equals(type)) {
            synchronized (lock) {
                resetResult = m;
                if (resetLatch != null) resetLatch.countDown();
            }
        }
    }

    private void onWidgetMessage(String type, JsonObject m) {
        WidgetListener l = widgetListener;
        switch (type) {
            case "widget-ready": {
                org.relaychat.agent.apps.WidgetReports.Ready ready = org.relaychat.agent.apps.WidgetReports.Ready.fromMessage(m, System.currentTimeMillis());
                if (ready == null) return;
                widgetReady = ready;
                if (l != null) l.onReady(ready);
                break;
            }
            case "widget-tap":
                // widget.js posts none for a widget that does not open; a stale page's is dropped here too.
                if (!widgetSpec.opens) return;
                if (l != null) l.onOpen(widgetSpec.open);
                break;
            case "widget-open": {
                if (!widgetSpec.opens) {
                    appendConsole("warn: " + NO_OPEN_WARNING);
                    return;
                }
                String path = Util.str(m, "path");
                if (path == null || path.isEmpty()) path = widgetSpec.open;
                if (!path.startsWith("/")) path = "/" + path;
                if (l != null) l.onOpen(path);
                break;
            }
            case "widget-used":
                if (l != null) l.onUsed();
                break;
            case "widget-card": {
                CardListener c = cardListener;
                com.google.gson.JsonElement f = m.get("fields");
                if (c == null || f == null || !f.isJsonObject()) return;
                com.google.gson.JsonElement a = m.get("at");
                // ≤ 0 is none; a Unix time in seconds is taken too (HubLive.cardTime, as iOS).
                Long at = org.relaychat.agent.hub.HubLive.cardTime(a != null && a.isJsonPrimitive() && a.getAsJsonPrimitive().isNumber() ? a.getAsDouble() : null);
                c.onCard(f.getAsJsonObject(), at, System.currentTimeMillis());
                break;
            }
            case "widget-needs-person": {
                CardListener c = cardListener;
                if (c != null) c.onNeedsPerson(Util.str(m, "blocker"), Util.str(m, "url"));
                break;
            }
            case "widget-answer": {
                android.webkit.ValueCallback<String> cb;
                synchronized (lock) {
                    cb = answers.remove((int) Util.num(m, "token", -1));
                }
                if (cb != null) cb.onReceiveValue(Util.str(m, "value"));
                break;
            }
            default:
                break;
        }
    }

    private void onRequest(String op, JsonObject m, JavaScriptReplyProxy reply) {
        int rid = (int) Util.num(m, "rid", -1);
        replyProxy = reply;
        if (op.equals("cancel")) {
            NativeCall c;
            synchronized (lock) {
                c = calls.remove(rid);
            }
            if (c != null) c.cancel();
            return;
        }
        byte[] body = null;
        synchronized (lock) {
            if (m.has("body")) body = bodies.remove(rid);
        }
        if (body == null && Util.str(m, "body_b64") != null) {
            body = Util.base64Decode(Util.str(m, "body_b64"));
        }
        NativeCall call;
        synchronized (lock) {
            call = new NativeCall(this, op, m, body, rid, generation);
            calls.put(rid, call);
        }
        NativeHandler handler = nativeHandler;
        if (handler == null || destroyed) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("error", "not_supported");
            String what = op.equals("agent") ? "relay.agent" : op.startsWith("browse") ? "relay.browse" : "relay." + op;
            out.addProperty("message", what + " is not available on this page");
            call.answer(out, null, null);
            return;
        }
        try {
            handler.request(call);
        } catch (RuntimeException e) {
            Log.e(TAG, "native " + op, e);
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("error", "bridge");
            out.addProperty("message", String.valueOf(e));
            call.answer(out, null, null);
        }
    }

    /** Posts a call's answer to the page (main thread): the JSON, then the body as an ArrayBuffer [uint32 rid][bytes]. */
    void reply(final NativeCall call, final JsonObject head, final String valueJson, final byte[] body) {
        Runnable send = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    calls.remove(call.rid);
                    if (call.generation != generation) return;
                }
                if (destroyed || call.isCancelled() || replyProxy == null) return;
                JsonObject h = head.deepCopy();
                h.addProperty("rid", call.rid);
                boolean buffers = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER);
                boolean hasBody = body != null && body.length > 0;
                if (hasBody) {
                    h.addProperty("body", body.length);
                    if (!buffers) h.addProperty("body_b64", Util.base64Encode(body));
                }
                String text = Util.toJson(h);
                if (valueJson != null) {
                    text = text.substring(0, text.length() - 1) + ",\"value\":" + valueJson + "}";
                }
                try {
                    replyProxy.postMessage(text);
                    if (hasBody && buffers) {
                        byte[] framed = new byte[body.length + 4];
                        java.nio.ByteBuffer.wrap(framed, 0, 4).putInt(call.rid);
                        System.arraycopy(body, 0, framed, 4, body.length);
                        replyProxy.postMessage(framed);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "reply " + call.op, e);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            send.run();
        } else {
            main.post(send);
        }
    }

    /** The person's taps on a widget page: only they open its links. */
    private final LinkTapRule linkTaps = new LinkTapRule(android.content.res.Resources.getSystem().getDisplayMetrics().density);
    private final java.util.Set<LinkTapRule.Verdict> linksNotOpened = java.util.EnumSet.noneOf(LinkTapRule.Verdict.class);

    /** Sees the touches the widget's view gets, taking none. */
    @SuppressLint("ClickableViewAccessibility")
    private void watchTaps(WebView w) {
        w.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    linkTaps.down(e.getRawX(), e.getRawY(), android.os.SystemClock.uptimeMillis());
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    linkTaps.move(e.getRawX(), e.getRawY());
                    break;
                case android.view.MotionEvent.ACTION_UP:
                    linkTaps.up(e.getRawX(), e.getRawY(), android.os.SystemClock.uptimeMillis());
                    break;
                case android.view.MotionEvent.ACTION_POINTER_DOWN:
                case android.view.MotionEvent.ACTION_CANCEL:
                    linkTaps.cancel();
                    break;
            }
            return false;
        });
    }

    /** For the widget's bot: the page's console, and the app's log once per load and reason (a timer may try for ever). */
    public void noteLinkNotOpened(String url, LinkTapRule.Verdict why) {
        appendConsole("warn: link not opened, " + why.reason + ": " + org.relaychat.agent.links.LinkOpen.scheme(url) + ":");
        if (linksNotOpened.add(why) && hostCallbacks != null) hostCallbacks.onLinkNotOpened(url, why);
    }

    private void appendConsole(String line) {
        synchronized (lock) {
            console.add(line.length() > 2000 ? line.substring(0, 2000) : line);
            while (console.size() > MAX_CONSOLE_LINES) console.remove(0);
            if (isErrorLine(line) && current != null) {
                current.errors.add(line);
            }
        }
    }

    public static boolean isErrorLine(String line) {
        return line.startsWith("error:") || line.startsWith("uncaught:") || line.startsWith("unhandledrejection:");
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }

    // MARK: Serving and navigation

    private final class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String h = u != null ? u.getHost() : null;
            if (h == null || !h.toLowerCase(java.util.Locale.ROOT).endsWith(AppRouter.HOST_SUFFIX)) {
                return null; // the network, as any page (a CORS API works; the native helpers are for the rest)
            }
            if (request.isForMainFrame() && h.equalsIgnoreCase(host)) {
                loadStarted();
            }
            AppRouter.Response r = router.respond(h, u.getPath(), request.isForMainFrame());
            return new WebResourceResponse(r.mimeType(), r.encoding(), r.status, r.reason(), r.headers, new ByteArrayInputStream(r.body));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) {
                return false;
            }
            Uri u = request.getUrl();
            String scheme = u.getScheme() != null ? u.getScheme().toLowerCase(java.util.Locale.ROOT) : "";
            String h = u.getHost() != null ? u.getHost().toLowerCase(java.util.Locale.ROOT) : "";
            if (h.endsWith(AppRouter.HOST_SUFFIX)) {
                if (h.equals(host) && purpose == Purpose.WIDGET) {
                    // A widget only ever shows its entry: a link (or a form) to another page of the app opens the app there.
                    String path = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
                    if (path.equals("/" + widgetSpec.entry)) return false;
                    if (!widgetSpec.opens) {
                        // A widget that does not open its app stays on its entry: the navigation does nothing.
                        appendConsole("warn: " + NO_OPEN_WARNING + "; navigation to " + path + " refused");
                        return true;
                    }
                    if (u.getEncodedQuery() != null) path += "?" + u.getEncodedQuery();
                    if (u.getEncodedFragment() != null) path += "#" + u.getEncodedFragment();
                    WidgetListener l = widgetListener;
                    if (l != null) l.onOpen(path);
                    return true;
                }
                if (h.equals(host)) return false;
                appendConsole("error: navigation to another app refused: " + u);
                return true;
            }
            org.relaychat.agent.links.LinkOpen.Kind kind = org.relaychat.agent.links.LinkOpen.classify(u.toString());
            if (kind == org.relaychat.agent.links.LinkOpen.Kind.WEB || kind == org.relaychat.agent.links.LinkOpen.Kind.OTHER) {
                if (purpose == Purpose.WIDGET) {
                    // A widget's link opens at once from the person's tap on it, and never without one: code that
                    // navigates by itself (on load, on a timer) opens nothing (docs/relay-inline-widgets.md §9). Decided
                    // from the touches (LinkTapRule), not from the page's own gesture flag.
                    LinkTapRule.Verdict verdict = linkTaps.take(android.os.SystemClock.uptimeMillis(), view.isShown() && view.getGlobalVisibleRect(new android.graphics.Rect()));
                    if (verdict != LinkTapRule.Verdict.OPEN) {
                        noteLinkNotOpened(u.toString(), verdict);
                        return true;
                    }
                }
                // Links out of the app (a link, location, window.open, relay.openLink): Relay's in-app browser unless the
                // relay-open marker says otherwise; tel:, mailto:, an app's scheme: the system's, as in Telegram.
                if (hostCallbacks != null) hostCallbacks.openExternal(u.toString());
                return true;
            }
            appendConsole("warn: navigation refused (" + scheme + ": links do not open from " + (purpose == Purpose.WIDGET ? "widgets" : "apps") + ")");
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            linksNotOpened.clear();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && isAppUrl(url)) {
                loadFinished(null);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request.isForMainFrame()) {
                String why = android.os.Build.VERSION.SDK_INT >= 23 ? String.valueOf(error.getDescription()) : "error";
                appendConsole("error: the page failed to load (" + why + ")");
                loadFinished(why);
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // One renderer for every WebView of the app (§4.10): when the agent ends a frozen page's renderer, the app
            // reloads from the cache in a new WebView. Returning true keeps Relay's process alive (§8.2).
            Log.w(TAG, "renderer gone for app " + appId + "; reloading it");
            replaceWebView();
            return true;
        }
    }

    private void replaceWebView() {
        if (destroyed) return;
        WebView old = webView;
        ViewGroup parent = old.getParent() instanceof ViewGroup ? (ViewGroup) old.getParent() : null;
        int index = parent != null ? parent.indexOfChild(old) : -1;
        ViewGroup.LayoutParams lp = old.getLayoutParams();
        synchronized (lock) {
            rendererRestarts++;
            current = null;
            answers.clear();
        }
        widgetReady = null;
        if (parent != null) parent.removeView(old);
        old.destroy();
        webView = makeWebView();
        if (parent != null) {
            parent.addView(webView, index, lp != null ? lp : new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (hostCallbacks != null) hostCallbacks.onWebViewReplaced(webView);
        load();
    }

    /** The page goes (main thread). */
    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        policy.cancel();
        cancelCalls();
        synchronized (lock) {
            lock.notifyAll();
            if (resetLatch != null) resetLatch.countDown();
            answers.clear();
        }
        if (webView.getParent() instanceof ViewGroup) {
            ((ViewGroup) webView.getParent()).removeView(webView);
        }
        webView.stopLoading();
        webView.destroy();
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    private <T> T onMain(final java.util.concurrent.Callable<T> body, T fallback) {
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
                } catch (Exception ignore) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    /** Header map helper for tests. */
    static Map<String, String> headers(AppRouter.Response r) {
        return r.headers;
    }
}
