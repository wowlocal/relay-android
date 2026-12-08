package org.relaychat.agent.android.apps;

import android.content.Context;
import android.content.MutableContextWrapper;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.ActivityLog;
import org.relaychat.agent.helpers.BackgroundTabs;
import org.relaychat.agent.helpers.BrowseRequest;
import org.relaychat.agent.helpers.Challenge;
import org.relaychat.agent.helpers.HiddenPage;
import org.relaychat.agent.helpers.NativeHelpers;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Background tabs on Android (docs relay-background-tabs.md §1, §3): the process's one {@link BackgroundTabs} pool, its
 * pages and the bridge's {@code background.*} calls.
 *
 * <ul>
 *   <li>A tab's page is a {@link HiddenWebPage} built on a {@link MutableContextWrapper} of the application context
 *       (a destroyed activity is never leaked; the base is the activity while attached), in a 1 px holder on the
 *       activity's content root like relay.browse's pages. When the activity is destroyed the holders leave it (the
 *       pages are kept) and go to the next activity's root ({@link #reattach}).</li>
 *   <li>An audio tab plays without a gesture ({@code setMediaPlaybackRequiresUserGesture(false)}); every other tab
 *       needs one, so it stays silent.</li>
 *   <li>{@code background-tab.js} at document start: {@code relayTab.post} and, for audio, the media observer, over
 *       the WebMessageListener {@code __relayTab} (posts from the top frame only).</li>
 *   <li>Every 30 s while tabs live: the pool's sweep (crashed, capability dropped, idle).</li>
 * </ul>
 */
public final class BackgroundTabPages {
    private static final String TAG = "RelayBgTabs";
    static final String CHANNEL = "__relayTab";
    public static final long SWEEP_MS = 30_000;

    /** What Relay gives: the window, the apps' head manifests, their activity logs, who shows the tabs. */
    public interface Host {
        /** The view pages are attached to (the activity's content root), or null without a window. Main thread. */
        ViewGroup hostView();

        /** The head relay.json's {@code background} of the app ({@code owner}: the account), or null without the app. */
        List<String> declared(String owner, String appId);

        ActivityLog activityLog(String owner);

        BackgroundTabs.Listener listener();
    }

    private static volatile BackgroundTabs tabs;
    private static Host host;
    private static Context appContext;
    private static Clock clock;
    private static String script;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** The pages' reports, in order, off the main thread (the pool may write the activity log). */
    private static final ExecutorService REPORTS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "relay-bgtabs-reports");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService WORK = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "relay-bgtabs");
        t.setDaemon(true);
        return t;
    });
    /** The live pages (main thread). */
    private static final List<Page> PAGES = new ArrayList<Page>();
    private static boolean sweeping;

    private BackgroundTabPages() {
    }

    /** Once per process (later calls keep the first): the pool. */
    public static synchronized BackgroundTabs install(Context context, Host h, Clock c) {
        if (tabs != null) return tabs;
        appContext = context.getApplicationContext();
        host = h;
        clock = c;
        tabs = new BackgroundTabs(new BackgroundTabs.Factory() {
            @Override
            public BackgroundTabs.TabPage create(String owner, String appId, String name, String session, boolean audio) {
                return createPage(appId, name, session, audio);
            }

            @Override
            public boolean isolatedSupported() {
                return HiddenWebPage.isolatedSupported();
            }
        }, new BackgroundTabs.Environment() {
            @Override
            public List<String> declared(String owner, String appId) {
                return host.declared(owner, appId);
            }

            @Override
            public ActivityLog activityLog(String owner) {
                return host.activityLog(owner);
            }
        }, c);
        // A coalesced relayTab.post goes out when its window ends, in order with the page's other reports.
        tabs.setScheduler((ms, r) -> MAIN.postDelayed(() -> REPORTS.execute(r), ms));
        tabs.setListener(new BackgroundTabs.Listener() {
            @Override
            public void event(String owner, String appId, JsonObject detail) {
                BackgroundTabs.Listener l = host.listener();
                if (l != null) l.event(owner, appId, detail);
            }

            @Override
            public void changed() {
                BackgroundTabs.Listener l = host.listener();
                if (l != null) l.changed();
                scheduleSweep();
            }
        });
        return tabs;
    }

    /** The pool, or null before {@link #install}. */
    public static BackgroundTabs tabs() {
        return tabs;
    }

    /** Off the main thread. */
    public static void work(Runnable r) {
        try {
            WORK.execute(r);
        } catch (RuntimeException ignore) {
            // never shut down
        }
    }

    // MARK: Calls from app pages and widgets

    /**
     * A page's {@code background.open|eval|media|status|close} ({@code {request: {...}}}): answered from a helper
     * thread. The open's and eval's flows are not cancelled when the calling page closes: the tab is the app's, and
     * the work a tap started (press Play) goes on after its card closes (the call's timeout still bounds it).
     */
    public static boolean handle(final String owner, final AppWebPage.NativeCall call, final NativeHelpers helpers) {
        if (!call.op.startsWith("background.")) return false;
        work(new Runnable() {
            @Override
            public void run() {
                BackgroundTabs t = tabs;
                JsonObject req = call.message != null && call.message.has("request") && call.message.get("request").isJsonObject()
                        ? call.message.getAsJsonObject("request") : new JsonObject();
                NativeHelpers.Answer a;
                try {
                    if (t == null) {
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", false);
                        o.addProperty("error", "unsupported");
                        o.addProperty("message", "background tabs are not set up in this build");
                        call.answer(o, null, null);
                        return;
                    }
                    String origin = call.origin();
                    switch (call.op) {
                        case "background.open":
                            a = t.open(owner, call.appId, origin, req, helpers, AgentCalls.NEVER);
                            break;
                        case "background.eval":
                            a = t.eval(owner, call.appId, origin, req, AgentCalls.NEVER);
                            break;
                        case "background.media":
                            a = t.media(owner, call.appId, origin, req);
                            break;
                        case "background.status":
                            a = t.status(owner, call.appId, origin, req);
                            break;
                        case "background.close":
                            a = t.close(owner, call.appId, origin, req);
                            break;
                        default: {
                            JsonObject o = new JsonObject();
                            o.addProperty("ok", false);
                            o.addProperty("error", "bad_args");
                            o.addProperty("message", "unknown relay.background call " + call.op);
                            call.answer(o, null, null);
                            return;
                        }
                    }
                } catch (RuntimeException e) {
                    Log.e(TAG, call.op, e);
                    JsonObject o = new JsonObject();
                    o.addProperty("ok", false);
                    o.addProperty("error", "bridge");
                    o.addProperty("message", String.valueOf(e));
                    call.answer(o, null, null);
                    return;
                }
                call.answer(a.head, a.valueJson, null);
            }
        });
        return true;
    }

    // MARK: Lifecycle of the window

    /**
     * Main thread (the activity resumed, or a new one): every page's holder goes to the current content root and its
     * context's base to that activity.
     */
    public static void reattach() {
        if (host == null) return;
        ViewGroup root = host.hostView();
        for (Page p : new ArrayList<Page>(PAGES)) {
            if (root != null) {
                p.context.setBaseContext(root.getContext());
                p.inner.reattach(root);
            }
        }
    }

    /**
     * Main thread (an activity is destroyed): the pages attached to it (a finishing or destroyed activity) leave it,
     * kept, on the application context until the next one; pages already on a newer activity stay.
     */
    public static void detach() {
        for (Page p : new ArrayList<Page>(PAGES)) {
            ViewGroup parent = p.inner.attachedTo();
            android.app.Activity owner = parent != null ? activityOf(parent.getContext()) : null;
            if (parent != null && owner != null && !owner.isFinishing() && !owner.isDestroyed()) continue;
            p.inner.reattach(null);
            p.context.setBaseContext(appContext);
        }
    }

    private static android.app.Activity activityOf(Context c) {
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    public static JsonObject debugState() {
        BackgroundTabs t = tabs;
        JsonObject o = t != null ? t.debugState() : new JsonObject();
        o.addProperty("pages", PAGES.size());
        return o;
    }

    private static void scheduleSweep() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                if (sweeping || tabs == null || tabs.count() == 0) return;
                sweeping = true;
                MAIN.postDelayed(SWEEP, SWEEP_MS);
            }
        });
    }

    private static final Runnable SWEEP = new Runnable() {
        @Override
        public void run() {
            work(new Runnable() {
                @Override
                public void run() {
                    BackgroundTabs t = tabs;
                    if (t != null) t.sweep();
                    final boolean more = t != null && t.count() > 0;
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (more) {
                                MAIN.postDelayed(SWEEP, SWEEP_MS);
                            } else {
                                sweeping = false;
                            }
                        }
                    });
                }
            });
        }
    };

    // MARK: Pages

    /** A tab's page, made on the main thread (an isolated one on a reserved, wiped profile). Helper thread; null when it cannot be. */
    static Page createPage(final String appId, final String name, final String session, final boolean audio) {
        final boolean isolated = BrowseRequest.ISOLATED.equals(session);
        // A late answer (after the wait gave up) is undone: the profile is released, the page closed.
        final String profile = isolated ? onMainOrUndo(new Callable<String>() {
            @Override
            public String call() {
                return HiddenWebPage.reserveIsolated();
            }
        }, new Undo<String>() {
            @Override
            public void undo(String name) {
                HiddenWebPage.releaseIsolated(name);
            }
        }, 5_000) : null;
        if (isolated) {
            if (profile == null) return null;
            final CountDownLatch wiped = new CountDownLatch(1);
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    HiddenWebPage.wipe(profile, new Runnable() {
                        @Override
                        public void run() {
                            wiped.countDown();
                        }
                    });
                }
            });
            boolean clean;
            try {
                clean = wiped.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                clean = false;
            }
            if (!clean) {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        HiddenWebPage.releaseIsolated(profile);
                    }
                });
                return null;
            }
        }
        final Page made = onMainOrUndo(new Callable<Page>() {
            @Override
            public Page call() {
                ViewGroup root = host != null ? host.hostView() : null;
                if (root == null) {
                    if (profile != null) HiddenWebPage.releaseIsolated(profile);
                    return null;
                }
                MutableContextWrapper context = new MutableContextWrapper(appContext);
                HiddenWebPage inner;
                try {
                    inner = new HiddenWebPage(context, root, clock, session, profile, audio);
                } catch (RuntimeException e) {
                    Log.w(TAG, "background tab page (" + session + ") not made: " + e);
                    if (profile != null) HiddenWebPage.releaseIsolated(profile);
                    return null;
                }
                // Attached: its base is the activity (dialogs, the theme); the application context again when it goes.
                context.setBaseContext(root.getContext());
                Page p = new Page(appId, name, inner, context, audio);
                PAGES.add(p);
                Log.i(TAG, "background tab " + appId + "/" + name + " made (" + session + (audio ? ", audio" : "") + ")");
                return p;
            }
        }, new Undo<Page>() {
            @Override
            public void undo(Page p) {
                Log.w(TAG, "background tab " + appId + "/" + name + " made after its call gave up: closed");
                p.close();
            }
        }, 5_000);
        // Not made in time: the page's body still runs; a page it makes late is closed (its profile with it) and a
        // failure there releases the profile itself.
        return made;
    }

    static String script(boolean audio) {
        if (script == null) {
            try (java.io.InputStream in = appContext.getAssets().open("relay-agent/background-tab.js")) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                script = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                Log.e(TAG, "background-tab.js", e);
                script = "";
            }
        }
        return script.replace("__RELAY_AUDIO__", audio ? "true" : "false");
    }

    /** One tab's page: {@link HiddenWebPage} plus the tab's script and channel. */
    static final class Page implements BackgroundTabs.TabPage {
        final String appId;
        final String name;
        final HiddenWebPage inner;
        final MutableContextWrapper context;
        final boolean audio;
        private volatile BackgroundTabs.Sink sink;

        Page(String appId, String name, HiddenWebPage inner, MutableContextWrapper context, boolean audio) {
            this.appId = appId;
            this.name = name;
            this.inner = inner;
            this.context = context;
            this.audio = audio;
            WebView webView = inner.webView();
            String source = script(audio);
            if (!source.isEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    WebViewCompat.addDocumentStartJavaScript(webView, source, Collections.singleton("*"));
                } catch (RuntimeException e) {
                    Log.w(TAG, "background tab script", e);
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                try {
                    WebViewCompat.addWebMessageListener(webView, CHANNEL, Collections.singleton("*"), new WebViewCompat.WebMessageListener() {
                        @Override
                        public void onPostMessage(WebView view, WebMessageCompat message, Uri sourceOrigin, boolean isMainFrame, JavaScriptReplyProxy reply) {
                            onReport(message.getData(), isMainFrame);
                        }
                    });
                } catch (RuntimeException e) {
                    Log.w(TAG, "background tab channel", e);
                }
            }
            inner.setOnGone(new Runnable() {
                @Override
                public void run() {
                    final BackgroundTabs.Sink s = sink;
                    if (s != null) {
                        REPORTS.execute(new Runnable() {
                            @Override
                            public void run() {
                                s.gone();
                            }
                        });
                    }
                    PAGES.remove(Page.this);
                }
            });
        }

        /** Main thread: one message of the tab's script. */
        private void onReport(String data, boolean mainFrame) {
            final BackgroundTabs.Sink s = sink;
            if (s == null || data == null) return;
            final JsonObject m;
            try {
                m = Util.parseObject(data);
            } catch (RuntimeException e) {
                return;
            }
            if (m == null) return;
            final String type = Util.str(m, "type");
            if ("post".equals(type)) {
                if (!mainFrame) return; // relayTab.post is the top frame's
                final String json = Util.str(m, "data");
                if (json == null) return;
                REPORTS.execute(new Runnable() {
                    @Override
                    public void run() {
                        s.message(json);
                    }
                });
            } else if ("media".equals(type) && audio && mainFrame && m.has("media") && m.get("media").isJsonObject()) {
                // The top frame only: Relay's media actions reach the top frame's __relayMediaAction.
                final JsonObject media = m.getAsJsonObject("media");
                REPORTS.execute(new Runnable() {
                    @Override
                    public void run() {
                        s.media(media);
                    }
                });
            }
        }

        @Override
        public void bind(BackgroundTabs.Sink s) {
            sink = s;
        }

        /** The page's answer ({@code handler}, {@code element}, {@code none}), waited ≤ 2 s off main; null: none. */
        @Override
        public String mediaAction(final String action, final Double value) {
            final String js = "(function () { try { return window.__relayMediaAction ? String(window.__relayMediaAction("
                    + Util.toJson(new com.google.gson.JsonPrimitive(action)) + ", " + (value != null ? String.valueOf(value) : "null")
                    + ")) : 'none'; } catch (e) { return 'none'; } })()";
            final String[] out = {null};
            final CountDownLatch done = new CountDownLatch(1);
            final boolean onMain = Looper.myLooper() == Looper.getMainLooper();
            Runnable r = new Runnable() {
                @Override
                public void run() {
                    if (inner.isCrashed()) {
                        done.countDown();
                        return;
                    }
                    inner.webView().evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String v) {
                            if (v != null && v.length() >= 2 && v.startsWith("\"")) out[0] = v.substring(1, v.length() - 1);
                            done.countDown();
                        }
                    });
                }
            };
            if (onMain) {
                // Never block the main thread: the action is sent; its answer is not waited for.
                r.run();
                return "sent";
            }
            MAIN.post(r);
            try {
                done.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return out[0];
        }

        @Override
        public String load(String url, long timeoutMs) {
            return inner.load(url, timeoutMs);
        }

        @Override
        public String loadedUrl() {
            return inner.loadedUrl();
        }

        @Override
        public void settle(long timeoutMs) {
            inner.settle(timeoutMs);
        }

        @Override
        public boolean check(BrowseRequest.WaitFor waitFor, JsonArray args, long timeoutMs) {
            return inner.check(waitFor, args, timeoutMs);
        }

        @Override
        public List<String> blockers() {
            return inner.blockers();
        }

        @Override
        public boolean isFrozen() {
            return inner.isFrozen();
        }

        @Override
        public boolean isCrashed() {
            return inner.isCrashed();
        }

        @Override
        public RunOutcome run(String source, JsonArray args, long timeoutMs) {
            return inner.run(source, args, timeoutMs);
        }

        @Override
        public String url() {
            return inner.url();
        }

        @Override
        public String title() {
            return inner.title();
        }

        @Override
        public int status() {
            return inner.status();
        }

        @Override
        public Challenge.Signals challengeSignals() {
            return inner.challengeSignals();
        }

        @Override
        public String text(int max) {
            return inner.text(max);
        }

        @Override
        public JsonArray console() {
            return inner.console();
        }

        @Override
        public String cookieHeader(String url) {
            return inner.cookieHeader(url);
        }

        @Override
        public String userAgent() {
            return inner.userAgent();
        }

        @Override
        public void close() {
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    PAGES.remove(Page.this);
                    inner.close();
                    context.setBaseContext(appContext);
                    Log.i(TAG, "background tab " + appId + "/" + name + " closed");
                }
            });
        }

        @Override
        public JsonObject debugState() {
            JsonObject o = inner.debugState();
            o.addProperty("audio", audio);
            return o;
        }
    }

    interface Undo<T> {
        void undo(T value);
    }

    /**
     * {@code body} on the main thread, waited at most {@code timeoutMs}; a value it makes after the wait gave up is
     * handed to {@code undo} (on main) instead of being lost (a WebView, an isolated profile).
     */
    private static <T> T onMainOrUndo(final Callable<T> body, final Undo<T> undo, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return body.call();
            } catch (Exception e) {
                Log.e(TAG, "main", e);
                return null;
            }
        }
        final Object[] out = {null};
        final java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(); // 0 waiting, 1 done, 2 gave up
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                T v = null;
                try {
                    v = body.call();
                } catch (Exception e) {
                    Log.e(TAG, "main", e);
                }
                synchronized (out) {
                    out[0] = v;
                }
                if (!state.compareAndSet(0, 1)) {
                    if (v != null) undo.undo(v);
                }
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (state.compareAndSet(0, 2)) return null; // gave up: a late value is undone
        synchronized (out) {
            @SuppressWarnings("unchecked") T t = (T) out[0];
            return t;
        }
    }
}
