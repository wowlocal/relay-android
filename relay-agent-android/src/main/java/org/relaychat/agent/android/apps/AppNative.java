package org.relaychat.agent.android.apps;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.CookieManager;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.page.BrowserUserAgent;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.BrowseDebug;
import org.relaychat.agent.helpers.BrowseRequest;
import org.relaychat.agent.helpers.BrowserCookies;
import org.relaychat.agent.helpers.FetchRequest;
import org.relaychat.agent.helpers.HiddenPage;
import org.relaychat.agent.helpers.NativeFetch;
import org.relaychat.agent.helpers.NativeHelpers;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;

/**
 * The native helpers on Android (docs/relay/AGENT-BROWSER.md §4.4–§4.6, §5 B5): the core's {@link NativeHelpers} with
 * the browser's {@link CookieManager} as its cookie store (§8.7: every raw Set-Cookie written back, then
 * {@code flush()}), {@link HiddenWebPage}s made on the main thread in the activity's content root, the browser's user
 * agent and the device's languages. The app pages' {@code fetch}, {@code browse} and {@code browse.close} calls run on
 * the {@code relay-native} pool (never the session's lanes or the agent's, §8.8). Idle kept pages are swept every 30 s.
 */
public final class AppNative {
    private static final String TAG = "RelayNative";

    /** What the host (Relay) gives: the window's content root, the app's name, whether Relay is in front. */
    public interface Host {
        /** The view hidden pages are attached to (the activity's content root), or null without a window. Main thread. */
        ViewGroup hostView();

        Context context();

        String appName(String appId);

        boolean isForeground();
    }

    private final Host host;
    private final Clock clock;
    public final NativeHelpers helpers;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool;
    private boolean sweeping;
    /** The account the pages belong to ({@code name}): background tabs are kept per account. */
    private final String owner;

    public AppNative(final Host host, HiddenPage.Person person, final Clock clock, String name) {
        this.host = host;
        this.clock = clock;
        this.owner = name;
        final AtomicInteger n = new AtomicInteger();
        final String prefix = "relay-native-" + name + "-";
        this.pool = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
        BrowserCookies cookies = new BrowserCookies() {
            @Override
            public String get(String url) {
                return CookieManager.getInstance().getCookie(url);
            }

            @Override
            public void set(String url, String setCookie) {
                CookieManager.getInstance().setCookie(url, setCookie);
            }

            @Override
            public void flush() {
                CookieManager.getInstance().flush();
            }
        };
        HiddenPage.Factory factory = new HiddenPage.Factory() {
            @Override
            public HiddenPage create(String appId, String key) {
                return create(appId, key, BrowseRequest.SHARED);
            }

            @Override
            public HiddenPage create(String appId, String key, final String session) {
                final boolean isolated = BrowseRequest.ISOLATED.equals(session);
                // An isolated page: a pooled profile reserved and wiped first (helper thread waits; never a dirty store).
                final String profile = isolated ? onMain(new Callable<String>() {
                    @Override
                    public String call() {
                        return HiddenWebPage.reserveIsolated();
                    }
                }, null, 5_000) : null;
                if (isolated) {
                    if (profile == null) {
                        Log.w(TAG, "no isolated profile free");
                        return null;
                    }
                    final CountDownLatch wiped = new CountDownLatch(1);
                    main.post(new Runnable() {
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
                        Log.w(TAG, "isolated profile " + profile + " not wiped in time: no page");
                        releaseLater(profile);
                        return null;
                    }
                }
                HiddenPage page = onMain(new Callable<HiddenPage>() {
                    @Override
                    public HiddenPage call() {
                        ViewGroup root = host.hostView();
                        if (root == null) {
                            if (profile != null) HiddenWebPage.releaseIsolated(profile);
                            return null;
                        }
                        try {
                            return new HiddenWebPage(root.getContext(), root, clock, session, profile);
                        } catch (RuntimeException e) {
                            // An isolated page that could not get its own profile is never made on the person's.
                            Log.w(TAG, "hidden page (" + session + ") not made: " + e);
                            if (profile != null) HiddenWebPage.releaseIsolated(profile);
                            return null;
                        }
                    }
                }, null, 5_000);
                scheduleSweep();
                return page;
            }

            @Override
            public boolean isolatedSupported() {
                return HiddenWebPage.isolatedSupported();
            }

            @Override
            public String isolatedUnsupportedReason() {
                return "this phone's Android System WebView" + webViewVersion(host.context()) + " has no multi-profile support (WebViewFeature.MULTI_PROFILE)";
            }
        };
        NativeHelpers.Environment env = new NativeHelpers.Environment() {
            @Override
            public String userAgent() {
                return BrowserUserAgent.get(host.context());
            }

            @Override
            public String acceptLanguage() {
                return AppNative.acceptLanguage();
            }

            @Override
            public String appName(String appId) {
                return host.appName(appId);
            }

            @Override
            public boolean isForeground() {
                return host.isForeground();
            }
        };
        this.helpers = new NativeHelpers(new NativeFetch(clock), cookies, factory, person, env, clock);
    }

    /** " <version>" of the WebView package, or "". */
    static String webViewVersion(Context context) {
        try {
            android.content.pm.PackageInfo p = androidx.webkit.WebViewCompat.getCurrentWebViewPackage(context);
            return p != null && p.versionName != null ? " " + p.versionName : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String acceptLanguage() {
        List<Locale> locales = new ArrayList<Locale>();
        if (Build.VERSION.SDK_INT >= 24) {
            LocaleList list = LocaleList.getDefault();
            for (int i = 0; i < list.size(); i++) locales.add(list.get(i));
        } else {
            locales.add(Locale.getDefault());
        }
        return FetchRequest.acceptLanguage(locales);
    }

    /** Handles a page's {@code fetch}, {@code browse} or {@code browse.close}; false for any other op. Main thread. */
    public boolean handle(final AppWebPage.NativeCall call) {
        switch (call.op) {
            case "fetch":
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        final Call[] running = new Call[1];
                        call.onCancel(new Runnable() {
                            @Override
                            public void run() {
                                synchronized (running) {
                                    if (running[0] != null) running[0].cancel();
                                }
                            }
                        });
                        JsonObject desc = call.message.has("request") && call.message.get("request").isJsonObject()
                                ? call.message.getAsJsonObject("request") : null;
                        NativeHelpers.Answer a = helpers.fetch(call.appId, desc, call.body, call, new NativeFetch.CallHolder() {
                            @Override
                            public void set(Call c) {
                                synchronized (running) {
                                    running[0] = c;
                                }
                                if (call.isCancelled()) c.cancel();
                            }
                        }, call.origin());
                        call.answer(a.head, null, a.body);
                    }
                });
                return true;
            case "browse":
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        JsonObject desc = call.message.has("request") && call.message.get("request").isJsonObject()
                                ? call.message.getAsJsonObject("request") : null;
                        NativeHelpers.Answer a;
                        try {
                            a = helpers.browse(call.appId, desc, call, call.origin());
                        } catch (RuntimeException e) {
                            Log.e(TAG, "browse", e);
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
            case "log":
                // relay.log: one line in the app's activity log (a file write: off the main thread).
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        NativeHelpers.Answer a = helpers.log(call.appId, call.message, call.origin());
                        call.answer(a.head, null, null);
                    }
                });
                return true;
            case "location": {
                // relay.location / navigator.geolocation (docs/relay-location-widgets.md): the OS prompt only for a page
                // the person sees (an app screen, a widget on screen while Relay is in front); a snapshot or a card run
                // gets a fix only when the permission is already there.
                String origin = call.origin();
                boolean mayAsk = (NativeHelpers.ORIGIN_APP.equals(origin) || NativeHelpers.ORIGIN_WIDGET.equals(origin)) && host.isForeground();
                AppLocation.get(host.context()).request(call.message, mayAsk, new AppLocation.Callback() {
                    @Override
                    public void answer(JsonObject head) {
                        call.answer(head, null, null);
                    }
                });
                return true;
            }
            case "browse.close":
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        int closed = helpers.closePages(call.appId, Util.str(call.message, "keep"), call.origin());
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", true);
                        o.addProperty("closed", closed);
                        call.answer(o, null, null);
                    }
                });
                return true;
            default:
                // relay.background.* (docs relay-background-tabs.md): the process's pool of app-owned tabs.
                return BackgroundTabPages.handle(owner, call, helpers);
        }
    }

    private void releaseLater(final String profile) {
        main.post(new Runnable() {
            @Override
            public void run() {
                HiddenWebPage.releaseIsolated(profile);
            }
        });
    }

    /** {@code app_browse_debug}: a hidden-tab browse run now (blocks the calling lane thread, never main). */
    public NativeHelpers.DebugRun debugBrowse(String appId, BrowseDebug.Request request, org.relaychat.agent.agentcalls.AgentCalls.Cancel cancel) {
        return helpers.debugBrowse(appId, request, cancel);
    }

    /** The app's last screen closed: its kept pages go. */
    public void appClosed(final String appId) {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                helpers.closeApp(appId);
            }
        });
    }

    /** {@code onTrimMemory}: idle kept pages go. */
    public void trimMemory() {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                helpers.trimMemory();
            }
        });
    }

    public void stop() {
        trimMemory();
        pool.shutdown();
    }

    private void scheduleSweep() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (sweeping) return;
                sweeping = true;
                main.postDelayed(sweep, 30_000);
            }
        });
    }

    private final Runnable sweep = new Runnable() {
        @Override
        public void run() {
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        helpers.sweep();
                        final boolean more = helpers.pages() > 0;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (more) {
                                    main.postDelayed(sweep, 30_000);
                                } else {
                                    sweeping = false;
                                }
                            }
                        });
                    }
                });
            } catch (RuntimeException e) {
                sweeping = false;
            }
        }
    };

    private <T> T onMain(final Callable<T> body, T fallback, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return body.call();
            } catch (Exception e) {
                Log.e(TAG, "main", e);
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
                } catch (Exception e) {
                    Log.e(TAG, "main", e);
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
}
