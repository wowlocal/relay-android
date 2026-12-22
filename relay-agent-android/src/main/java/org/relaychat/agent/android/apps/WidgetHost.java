package org.relaychat.agent.android.apps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.FrameLayout;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebViewRenderProcess;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppRouter;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.apps.WidgetKey;
import org.relaychat.agent.apps.HeadPictures;
import org.relaychat.agent.apps.WidgetPool;
import org.relaychat.agent.apps.WidgetReports;
import org.relaychat.agent.hub.HubLive;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The Apps tab's widget pages (docs/relay/AGENT-BROWSER.md §5 B7; port of iOS {@code RelayWidgetHost}), one per
 * account, keyed by (app, widget, size), pooled and windowed, with an on-disk snapshot of each for an instant first
 * paint.
 *
 * <ul>
 *   <li>Tiles never own web views: a tile <i>shows</i> an entry ({@link #display}) and the WebView moves between the
 *       tile and a 1 px holder in the activity's content root without reloading.</li>
 *   <li>The window ({@link #setWindow}): tiles within the viewport ±0.5 screen, nearest first; the first 8 get live
 *       pages, a page that leaves the window is detached and kept in an LRU of 4, beyond that it is torn down and only
 *       its snapshot stays ({@link WidgetPool#plan}). <b>No WebView is created or torn down while the grid scrolls</b>:
 *       the window is applied when scrolling stops.</li>
 *   <li>Snapshots ({@code draw()} into a bitmap, §4.11; {@code <dir>/<app>/widgets/<widget>-<size>-<light|dark>.png} +
 *       {@code .json}: version, data etag, size, time) are taken of a page that is on screen in its tile and has
 *       settled, after every ready and after data or refresh events; shown at once when the tab opens, offline, while a
 *       page reloads and after its renderer died ({@code onRenderProcessGone}: the page recovers in a new WebView).</li>
 *   <li>The policy: {@code live}, {@code snapshotWhileScrolling}, {@code snapshotOnly}; interactive widgets are live
 *       under every policy.</li>
 *   <li>The agent's reports ({@link #report}) and contact sheet ({@link #contactSheet}) block their caller (never the
 *       main thread).</li>
 * </ul>
 *
 * Main thread, except {@link #report} and {@link #contactSheet}.
 */
public final class WidgetHost {
    private static final String TAG = "RelayWidgets";

    /** What the host needs from Relay. */
    public interface Environment {
        Context context();

        /** The activity's content root (the holder goes there), or null. */
        ViewGroup hostView();

        /** The account's profile tag (AppProfiles). */
        String account();

        /** Where an app's files come from (the account's apps; the benchmark's local app). */
        AppRouter.Source source(String app);

        /** {@code files/relay-apps/<user>/}: snapshots go under {@code <app>/widgets/}. */
        File directory();

        /** A widget asked to open its app at {@code path} (a tap outside an interactive widget's controls, a link). */
        void openApp(WidgetKey key, String path);

        /** The person used an interactive widget's control (counts as using the app). */
        void used(String app);

        /**
         * A link out of the app the person tapped in a widget tile on screen (a link, location, window.open,
         * relay.openLink): Relay opens it at once by its mode (docs/relay-inline-widgets.md, "Links").
         */
        default void openLink(WidgetKey key, String url) {
        }

        /** A widget's link that did not open, for the app's log (its bot reads why). */
        default void linkNotOpened(String app, String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
        }

        /** relay.fetch / relay.browse / relay.agent for widget pages. */
        AppWebPage.NativeHandler nativeHandler();

        /**
         * A snapshot page asked for {@code relay.browse} and was refused: the app's activity log says so (kind browse,
         * code snapshot, «skip: snapshot (offscreen render)»). Default: nothing.
         */
        default void snapshotSkip(String app, String url) {
        }

        /** A widget's glass size (px) at {@code size} on this screen. */
        int[] glassSize(AppManifest.Size size);
    }

    static final class Entry {
        final WidgetKey key;
        AppManifest.Widget spec;
        int width, height;
        AppWebPage page;
        Bitmap snapshot;
        WidgetReports.SnapshotMeta snapshotMeta;
        String snapshotTheme;
        WidgetReports.Ready ready;
        String readyVersion;
        long loadStarted;
        long lastUsed = SystemClock.elapsedRealtime();
        WidgetTileView tile;
        Runnable reloadWork;
        Runnable snapshotWork;
        boolean landed;
        boolean snapshotFresh;
        boolean snapshotPending;
        int snapshotRequest;
        boolean parked;
        int revealGeneration;
        boolean refreshPending;
        boolean stale;
        /** The page's theme differs from the host's: made again behind its snapshot when the window is applied. */
        boolean themeOld;

        Entry(WidgetKey key, AppManifest.Widget spec, int width, int height) {
            this.key = key;
            this.spec = spec;
            this.width = width;
            this.height = height;
        }
    }

    private final Environment env;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
    private final Map<WidgetKey, Entry> entries = new LinkedHashMap<WidgetKey, Entry>();
    private List<WidgetKey> window = new ArrayList<WidgetKey>();
    private WidgetPool.Policy policy = WidgetPool.Policy.LIVE;
    private WidgetTheme theme = WidgetTheme.fallback(false);
    private volatile boolean tabVisible;
    private boolean pagesAway;
    private boolean bringingBack;
    private volatile boolean scrolling;
    private boolean morphing;
    private FrameLayout holder;
    private final Map<String, Integer> stats = new TreeMap<String, Integer>();
    private final List<String> log = new ArrayList<String>();
    private long snapshotMsTotal;
    private long snapshotMsMax;

    /** Engagement for the relevance engine (design §3.6): a tile on screen for a second, a use. Main thread. */
    public interface Engagement {
        void seen(String app, String widget);

        void used(String app, String widget, String kind);
    }

    /** A widget tile counts as seen after this long on screen, once per appearance. */
    public static final long SEEN_AFTER_MS = 1000;
    private Engagement engagement;

    public void setEngagement(Engagement e) {
        engagement = e;
    }

    /** One impression per appearance: still the same tile, the tab visible and the person not flinging past it. */
    private void scheduleSeen(final WidgetKey key, final WidgetTileView tile) {
        if (engagement == null) return;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                Entry e = entries.get(key);
                if (e == null || e.tile != tile || tile.key != key || !tabVisible()) return;
                if (scrolling) {
                    main.postDelayed(this, SEEN_AFTER_MS);
                    return;
                }
                Engagement g = engagement;
                if (g != null) g.seen(key.app, key.widget);
            }
        }, SEEN_AFTER_MS);
    }

    public WidgetHost(Environment env) {
        this.env = env;
    }

    // MARK: Pictures for other surfaces (the Apps drawer, the launcher's peeks)

    /**
     * What other surfaces that show widget pictures hear (2026-12-08: after a bot's push the drawer kept the old head's
     * pictures until relaunch). Main thread.
     */
    public interface PictureListener {
        /** The app has a new head or new data: its pictures shown elsewhere are made again. */
        void appChanged(String app);

        /**
         * A new picture of {@code key} in {@code themeName} was taken (a tile's, or an off-screen one); {@code meta} says
         * which head and data it shows (a tile's page may still be on the old head for a moment).
         */
        void pictureChanged(WidgetKey key, String themeName, Bitmap image, WidgetReports.SnapshotMeta meta);
    }

    private final List<PictureListener> pictureListeners = new ArrayList<>();

    public void addPictureListener(PictureListener l) {
        if (l != null && !pictureListeners.contains(l)) pictureListeners.add(l);
    }

    public void removePictureListener(PictureListener l) {
        pictureListeners.remove(l);
    }

    private void firePictureChanged(WidgetKey key, String themeName, Bitmap image, WidgetReports.SnapshotMeta meta) {
        for (PictureListener l : new ArrayList<>(pictureListeners)) {
            try {
                l.pictureChanged(key, themeName, image, meta);
            } catch (RuntimeException ex) {
                Log.w(TAG, "picture listener", ex);
            }
        }
    }

    private void fireAppChanged(String app) {
        for (PictureListener l : new ArrayList<>(pictureListeners)) {
            try {
                l.appChanged(app);
            } catch (RuntimeException ex) {
                Log.w(TAG, "picture listener", ex);
            }
        }
    }

    /** The entry's picture shows the app's head and data now (a picture of an older head is not handed out). */
    private boolean snapshotCurrent(Entry e) {
        if (e == null || e.snapshot == null || !theme.name().equals(e.snapshotTheme)) return false;
        AppSummary app = summary(e.key.app);
        if (app == null) return e.snapshotMeta != null;
        return WidgetReports.SnapshotMeta.current(e.snapshotMeta, app.headVersion(), app.dataEtag != null ? app.dataEtag : "");
    }

    // MARK: Small things

    private void count(String key) {
        Integer n = stats.get(key);
        stats.put(key, n == null ? 1 : n + 1);
    }

    void note(String text) {
        String stamp = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        synchronized (log) {
            log.add(stamp + " " + text);
            while (log.size() > 80) log.remove(0);
        }
    }

    public WidgetPool.Policy policy() {
        return policy;
    }

    public WidgetTheme theme() {
        return theme;
    }

    public boolean isScrolling() {
        return scrolling;
    }

    public boolean tabVisible() {
        return tabVisible;
    }

    public void setTabVisible(boolean visible) {
        tabVisible = visible;
    }

    public void setPolicy(WidgetPool.Policy p) {
        if (p == null || p == policy) return;
        policy = p;
        note("policy " + p.wire);
        if (p != WidgetPool.Policy.LIVE) {
            for (Entry e : entries.values()) {
                if (e.tile != null && e.page != null && !e.spec.interactive && e.snapshot != null && !showsLive(e)) {
                    e.tile.showSnapshot(e.snapshot);
                }
            }
        } else {
            for (Entry e : entries.values()) {
                if (e.tile != null && e.page != null && e.ready != null && !e.tile.liveShown()) revealWhenSettled(e, 2500);
            }
        }
        applyWindow();
    }

    private FrameLayout holder() {
        ViewGroup host = env.hostView();
        if (host == null) return null;
        if (holder == null || holder.getParent() != host) {
            if (holder != null && holder.getParent() instanceof ViewGroup) ((ViewGroup) holder.getParent()).removeView(holder);
            holder = new FrameLayout(host.getContext());
            holder.setAlpha(0.01f);
            holder.setClickable(false);
            holder.setFocusable(false);
            holder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            host.addView(holder, 0, new FrameLayout.LayoutParams(1, 1));
        }
        return holder;
    }

    private FrameLayout backHolder;

    /**
     * A window-sized holder behind the activity's views (alpha 0.01): the contact sheet's pages draw there at their full
     * size. In the 1 px holder a page's {@code draw()} paints the renderer's background colour over a dark page (the
     * canvas colour of {@code color-scheme: dark}), found on the emulator: the dark column's widgets came out opaque.
     */
    private FrameLayout backHolder() {
        ViewGroup host = env.hostView();
        if (host == null) return null;
        if (backHolder == null || backHolder.getParent() != host) {
            if (backHolder != null && backHolder.getParent() instanceof ViewGroup) ((ViewGroup) backHolder.getParent()).removeView(backHolder);
            backHolder = new FrameLayout(host.getContext());
            backHolder.setAlpha(0.01f);
            backHolder.setClickable(false);
            backHolder.setFocusable(false);
            backHolder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            host.addView(backHolder, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return backHolder;
    }

    private void toHolder(Entry e) {
        FrameLayout h = holder();
        if (h == null || e.page == null) return;
        WebView w = e.page.webView();
        if (w.getParent() == h) return;
        if (w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
        h.addView(w, new FrameLayout.LayoutParams(e.width, e.height));
    }

    private static void detach(WebView w) {
        if (w != null && w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
    }

    private boolean inTile(Entry e) {
        return e.page != null && e.tile != null && e.page.webView().getParent() == e.tile.webContainer;
    }

    private boolean isOnScreen(Entry e) {
        return inTile(e) && e.tile.isAttachedToWindow() && e.tile.isShown();
    }

    private String where(Entry e) {
        if (e.page == null) return "";
        Object p = e.page.webView().getParent();
        if (p == null) return "nothing";
        if (p == holder) return "holder";
        return e.tile != null && p == e.tile.webContainer ? "tile" : "elsewhere";
    }

    // MARK: Entries and pages

    private Entry entry(WidgetKey key, AppManifest.Widget spec, int width, int height) {
        Entry e = entries.get(key);
        if (e != null) {
            if (!e.spec.equals(spec)) {
                e.spec = spec;
                e.stale = true;
                teardown(e);
            }
            if (e.width != width || e.height != height) {
                e.width = width;
                e.height = height;
                if (e.page != null) {
                    ViewGroup.LayoutParams lp = e.page.webView().getLayoutParams();
                    if (lp != null && e.page.webView().getParent() == holder) {
                        lp.width = width;
                        lp.height = height;
                        e.page.webView().setLayoutParams(lp);
                    }
                }
                if (e.snapshotMeta != null && e.snapshotMeta.sizeDiffers(width, height)) e.stale = true;
            }
            return e;
        }
        e = new Entry(key, spec, width, height);
        loadSnapshot(e);
        entries.put(key, e);
        return e;
    }

    private AppWebPage ensurePage(final Entry e) {
        if (e.page != null) return e.page;
        AppRouter.Source source = env.source(e.key.app);
        if (source == null || source.headSnapshot(e.key.app) == null) return null;
        final WidgetKey key = e.key;
        final AppWebPage[] made = new AppWebPage[1];
        AppWebPage page = AppWebPage.createWidget(env.context(), key.app, env.account(), source, e.spec, key.size, theme, new AppWebPage.Host() {
            @Override
            public void openExternal(String url) {
                // The page saw the person's tap (AppWebPage); one parked off screen (in the holder, a tile out of the
                // window) still opens nothing (iOS RelayWidgetHost).
                Entry now = entries.get(key);
                if (now == null || now.page != made[0] || !isOnScreen(now)) {
                    count("linkDropped");
                    note(key + ": a link from a widget not on screen, dropped");
                    if (made[0] != null) made[0].noteLinkNotOpened(url, org.relaychat.agent.links.LinkTapRule.Verdict.OFF_SCREEN);
                    return;
                }
                count("link");
                Engagement g = engagement;
                if (g != null) g.used(key.app, key.widget, "tap");
                env.openLink(key, url);
            }

            @Override
            public void onLinkNotOpened(String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
                env.linkNotOpened(key.app, url, why);
            }

            @Override
            public void onLoad(AppWebPage.LoadReport report) {
            }

            @Override
            public void onWebViewReplaced(WebView replacement) {
                Entry now = entries.get(key);
                if (now == null || now.page != made[0]) return;
                count("rendererGone");
                note(key + ": renderer gone; the snapshot shows until it is ready again");
                now.ready = null;
                now.loadStarted = SystemClock.elapsedRealtime();
                now.snapshotFresh = false;
                now.revealGeneration++;
                if (now.tile != null) {
                    now.tile.showSnapshot(now.snapshot);
                    if (replacement.getParent() != now.tile.webContainer) now.tile.adopt(replacement);
                }
            }
        }, new AppWebPage.WidgetListener() {
            @Override
            public void onReady(WidgetReports.Ready ready) {
                pageReady(key, made[0], ready);
            }

            @Override
            public void onOpen(String path) {
                if (!e.spec.opens) {
                    note(key + ": open " + path + " ignored (the widget does not open its app)");
                    return;
                }
                env.openApp(key, path);
            }

            @Override
            public void onUsed() {
                env.used(key.app);
                Engagement g = engagement;
                if (g != null) g.used(key.app, key.widget, "action");
            }
        });
        made[0] = page;
        page.setNativeHandler(env.nativeHandler());
        page.setCardListener(tileCards(key, page, e));
        e.page = page;
        e.ready = null;
        e.themeOld = false;
        e.loadStarted = SystemClock.elapsedRealtime();
        count("created");
        if (scrolling) count("createdWhileScrolling"); // only the agent's report may (it waits for no scroll)
        if (e.tile != null && !e.parked) {
            e.tile.adopt(page.webView());
        } else {
            toHolder(e);
        }
        page.load();
        note(key + ": page created (" + liveCount() + " live)");
        return page;
    }

    private int liveCount() {
        int n = 0;
        for (Entry e : entries.values()) if (e.page != null) n++;
        return n;
    }

    private void teardown(Entry e) {
        if (e.page == null) return;
        if (e.reloadWork != null) main.removeCallbacks(e.reloadWork);
        if (e.snapshotWork != null) main.removeCallbacks(e.snapshotWork);
        e.reloadWork = null;
        e.snapshotWork = null;
        AppWebPage page = e.page;
        page.setWidgetListener(null);
        e.page = null;
        e.ready = null;
        e.parked = false;
        e.refreshPending = false;
        e.snapshotFresh = false;
        e.snapshotPending = false;
        e.revealGeneration++;
        if (e.tile != null) e.tile.showSnapshot(e.snapshot);
        page.destroy();
        count("tornDown");
        if (scrolling) count("tornDownWhileScrolling");
    }

    // MARK: Pages of another surface (the Apps drawer)

    /** What a {@link #createPage} page tells the surface that shows it. Main thread. */
    public interface PageListener {
        /** The page is ready (again after a reload or a renderer replacement). */
        void onReady();

        /** The widget asked to open its app at {@code path} (only for a widget that opens its app). */
        void onOpen(String path);

        /**
         * A link out of the app the person tapped in the page: the surface opens it at once while it shows the page
         * (docs/relay-inline-widgets.md, "Links").
         */
        default void onLink(String url) {
        }

        /** The renderer went away: the page shows again in {@code replacement} (put where the old one was). */
        void onReplaced(WebView replacement);

        /** The page reloads (a new head, or data it had read): it is not ready until the next {@link #onReady}. */
        default void onReloading() {
        }
    }

    /** A page {@link #createPage} made: it gets the app's data pushes and new heads as a tile's does. */
    private static final class OtherPage {
        final WidgetKey key;
        final AppWebPage page;
        final PageListener listener;
        boolean ready;
        Runnable reloadWork;

        OtherPage(WidgetKey key, AppWebPage page, PageListener listener) {
            this.key = key;
            this.page = page;
            this.listener = listener;
        }
    }

    /** The pages of other surfaces (the drawer's), until destroyed (pruned as they are walked). */
    private final List<OtherPage> otherPages = new ArrayList<>();

    private List<OtherPage> otherPagesOf(String app) {
        List<OtherPage> out = new ArrayList<>();
        for (java.util.Iterator<OtherPage> it = otherPages.iterator(); it.hasNext(); ) {
            OtherPage o = it.next();
            if (o.page.isDestroyed()) {
                if (o.reloadWork != null) main.removeCallbacks(o.reloadWork);
                it.remove();
            } else if (o.key.app.equals(app)) {
                out.add(o);
            }
        }
        return out;
    }

    /**
     * A live widget page that is not the tab's (the Apps drawer's interactive widgets, 2026-12-07): the same kind of
     * page as a tile's ({@link AppWebPage#createWidget} at {@code size}, the current {@link #theme}, the tab's native
     * handler, so relay.agent.task and relay.fetch behave as on the tab), never pooled, windowed or snapshotted here.
     * Its "used" counts as using the widget (as the tab's); its "open" goes to {@code listener} only when the widget
     * opens its app. The caller adds the web view, calls {@link AppWebPage#load} and {@link AppWebPage#destroy}s it.
     * Null when the app's version is not on the device. Main thread.
     */
    public AppWebPage createPage(final WidgetKey key, final AppManifest.Widget spec, final PageListener listener) {
        AppRouter.Source source = env.source(key.app);
        if (source == null || source.headSnapshot(key.app) == null) return null;
        final OtherPage[] tracked = new OtherPage[1];
        AppWebPage page = AppWebPage.createWidget(env.context(), key.app, env.account(), source, spec, key.size, theme, new AppWebPage.Host() {
            @Override
            public void openExternal(String url) {
                // As a tile's: the page saw the tap, the surface decides whether it is shown.
                listener.onLink(url);
            }

            @Override
            public void onLinkNotOpened(String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
                env.linkNotOpened(key.app, url, why);
            }

            @Override
            public void onLoad(AppWebPage.LoadReport report) {
            }

            @Override
            public void onWebViewReplaced(WebView replacement) {
                note(key + " (other surface): renderer gone");
                if (tracked[0] != null) tracked[0].ready = false;
                listener.onReplaced(replacement);
            }
        }, new AppWebPage.WidgetListener() {
            @Override
            public void onReady(WidgetReports.Ready ready) {
                if (tracked[0] != null) tracked[0].ready = true;
                listener.onReady();
            }

            @Override
            public void onOpen(String path) {
                if (!spec.opens) {
                    note(key + " (other surface): open " + path + " ignored (the widget does not open its app)");
                    return;
                }
                listener.onOpen(path);
            }

            @Override
            public void onUsed() {
                env.used(key.app);
                Engagement g = engagement;
                if (g != null) g.used(key.app, key.widget, "action");
            }
        });
        page.setNativeHandler(env.nativeHandler());
        page.setCardListener(tileCards(key, page, null));
        tracked[0] = new OtherPage(key, page, listener);
        otherPages.add(tracked[0]);
        count("otherPages");
        note(key + ": page created for another surface");
        return page;
    }

    // MARK: Tiles

    /** A tile shows the widget: its snapshot at once, the live page when it is ready. */
    public void display(WidgetKey key, AppManifest.Widget spec, int width, int height, WidgetTileView tile) {
        Entry e = entry(key, spec, width, height);
        if (e.tile != null && e.tile != tile) e.tile.clear();
        e.tile = tile;
        tile.key = key;
        e.lastUsed = SystemClock.elapsedRealtime();
        tile.showSnapshot(e.snapshot);
        scheduleSeen(key, tile);
        if (e.page != null) {
            if (pagesAway && e.ready != null && e.snapshotFresh && e.snapshot != null) {
                // The tab is out of the window (or under a morph): the picture, and the page later (bringPagesBack).
                if (e.page.webView().getParent() != null && e.page.webView().getParent() != holder) detach(e.page.webView());
                e.parked = true;
            } else {
                e.parked = false;
                tile.adopt(e.page.webView());
                if (e.ready != null && showsLive(e) && !e.landed) tile.revealLive(false);
                if (e.snapshotPending && e.ready != null) scheduleSnapshot(e, 300);
            }
        }
        if (window.contains(key)) applyWindow();
    }

    /** The tile went away (the grid was rebuilt, the tile scrolled off): the page goes to the holder while in the window. */
    public void undisplay(WidgetTileView tile) {
        WidgetKey key = tile.key;
        Entry e = key != null ? entries.get(key) : null;
        if (e == null || e.tile != tile) {
            tile.clear();
            return;
        }
        e.tile = null;
        e.parked = false;
        e.landed = false;
        e.revealGeneration++;
        tile.clear();
        if (e.page != null) {
            if (window.contains(key)) {
                toHolder(e);
            } else {
                detach(e.page.webView());
            }
        }
    }

    private boolean showsLive(Entry e) {
        return WidgetPool.showsLive(policy, e.spec.interactive, scrolling, e.snapshot != null);
    }

    /** The widget tiles in the live window, nearest first (the tab computes it as it scrolls; only changes matter). */
    public void setWindow(List<WidgetKey> keys) {
        setWindow(keys, 0, false);
    }

    /** How many of the window lead on screen, and whether this is a regular-width (tablet) screen. */
    private int windowVisible;
    private boolean regularWidth;
    /** A key the person touched while it showed only its picture (an interactive tile): live before the rest. */
    private WidgetKey promoted;

    /**
     * The window with {@code visible} of its keys on screen; {@code regular}: a regular-width screen (its dashboard
     * shows more at once: the live cap rises to the visible widgets, at most 12; iOS parity).
     */
    public void setWindow(List<WidgetKey> keys, int visible, boolean regular) {
        if (keys.equals(window) && visible == windowVisible && regular == regularWidth) return;
        window = new ArrayList<WidgetKey>(keys);
        windowVisible = visible;
        regularWidth = regular;
        applyWindow();
    }

    /**
     * An interactive tile showing only its picture was touched (past the live cap): it gets its live page now, ahead of
     * the window (iOS parity). False when it is live already or unknown.
     */
    public boolean promote(WidgetKey key) {
        Entry e = key != null ? entries.get(key) : null;
        if (e == null || (e.page != null && e.tile != null && e.tile.liveShown())) return false;
        promoted = key;
        e.lastUsed = SystemClock.elapsedRealtime();
        applyWindow();
        return true;
    }

    public List<WidgetKey> window() {
        return new ArrayList<WidgetKey>(window);
    }

    /** The screen density now (the context's: a display-size change updates it). */
    private float density() {
        return env.context().getResources().getDisplayMetrics().density;
    }

    private float pagesDensity;

    /**
     * The density changed (display size, a wm override): pages made at the old one lay their content out at the old scale
     * (pass 8: a tile's picture at 0.76×), so they are made again and every picture is stale.
     */
    private void checkDensity() {
        float d = density();
        if (pagesDensity == 0f) {
            pagesDensity = d;
            return;
        }
        if (Math.abs(d - pagesDensity) < 0.01f) return;
        note("density " + pagesDensity + " → " + d + ": pages made again, pictures stale");
        pagesDensity = d;
        for (Entry e : new ArrayList<Entry>(entries.values())) {
            if (e.page != null) teardown(e);
            e.stale = true;
        }
    }

    private void applyWindow() {
        checkDensity();
        // No WebView is made or torn down while the grid scrolls (creating one costs the main thread tens of ms), nor
        // while a card, the drawer or a morph animates (render holds: applied again when they end).
        if (scrolling || rendersHeld) return;
        Map<WidgetKey, WidgetPool.EntryState> states = new LinkedHashMap<WidgetKey, WidgetPool.EntryState>();
        for (Entry e : entries.values()) {
            if (e.themeOld && e.page != null && window.contains(e.key)) {
                // prefers-color-scheme comes from the WebView's context: the page is made again in the new theme.
                teardown(e);
            }
            boolean needsSnapshot = e.snapshot == null || e.stale || !theme.name().equals(e.snapshotTheme);
            states.put(e.key, new WidgetPool.EntryState(e.page != null, e.spec.interactive, needsSnapshot, e.lastUsed));
        }
        // Visible tiles without a current picture first (else the same tile past the cap never gets a page, hence never
        // a picture: iOS parity), a promoted (touched) one before all; the cap rises on a regular-width screen.
        List<WidgetKey> ordered = WidgetPool.prioritize(window, windowVisible, states);
        int cap = WidgetPool.liveCap(regularWidth, windowVisible);
        if (promoted != null && states.containsKey(promoted)) {
            ordered.remove(promoted);
            ordered.add(0, promoted);
            if (!window.contains(promoted)) promoted = null; // out of the window: no longer held
        }
        WidgetPool.Plan plan = WidgetPool.plan(ordered, states, policy, cap);
        queueOffscreen(WidgetPool.offscreenRenders(ordered, states, plan));
        long now = SystemClock.elapsedRealtime();
        for (WidgetKey key : plan.live) {
            Entry e = entries.get(key);
            e.lastUsed = now;
            if (e.page != null) {
                if (e.tile == null && e.page.webView().getParent() == null) toHolder(e);
                if (e.stale && e.ready != null) {
                    e.stale = false;
                    scheduleReload(e);
                }
            } else {
                e.stale = false;
                ensurePage(e);
            }
        }
        for (WidgetKey key : plan.detach) {
            Entry e = entries.get(key);
            if (e.tile == null && e.page != null) detach(e.page.webView());
        }
        for (WidgetKey key : plan.teardown) teardown(entries.get(key));
    }

    // MARK: Off-screen pictures (tiles the live cap leaves without a page)

    private static final ExecutorService OFFSCREEN = Executors.newSingleThreadExecutor();
    private final java.util.Set<WidgetKey> offscreenQueued = new java.util.HashSet<WidgetKey>();
    /** When a key's off-screen picture last failed (a page that never gets ready): tried again a minute later. */
    private final Map<WidgetKey, Long> offscreenFailed = new java.util.HashMap<WidgetKey, Long>();

    /**
     * Renders each key's picture off screen, one at a time (a fresh page in the back holder, as the drawer's refresh),
     * for the window's tiles that get no page and have no current picture: none keeps its fallback for good.
     */
    private void queueOffscreen(List<WidgetKey> keys) {
        queueOffscreen(keys, false, 0);
    }

    /** Pending per-app rounds of {@link #queueAppPictures}, and when each app's last round ran (elapsed ms). */
    private final Map<String, Runnable> appPictureWork = new java.util.HashMap<String, Runnable>();
    private final Map<String, Long> appPictureAt = new java.util.HashMap<String, Long>();
    /** Keys a surface asked a current picture of ({@link #requestPicture}: the launcher's peeks), the latest few. */
    private final java.util.LinkedHashSet<WidgetKey> askedPictures = new java.util.LinkedHashSet<WidgetKey>();

    /**
     * A new head or new data of {@code app} (2026-12-08: the launcher's peeks and the drawer showed the old head's
     * picture until relaunch): the app's widgets that a surface shows or asked for (the tab's window, the launcher's
     * peeks; the drawer refreshes its own while open) and whose page is not on screen get a picture off screen
     * ({@link HeadPictures}: debounced, at most one round per app every 10 s, the failure cooldown kept).
     */
    private void queueAppPictures(final String app) {
        Runnable pending = appPictureWork.remove(app);
        if (pending != null) main.removeCallbacks(pending);
        Long last = appPictureAt.get(app);
        long delay = HeadPictures.delayMs(SystemClock.elapsedRealtime(), last != null ? last : 0);
        Runnable work = new Runnable() {
            @Override
            public void run() {
                appPictureWork.remove(app);
                appPictureAt.put(app, SystemClock.elapsedRealtime());
                java.util.Set<WidgetKey> onScreen = new java.util.HashSet<WidgetKey>();
                for (Entry e : entries.values()) if (isOnScreen(e)) onScreen.add(e.key);
                List<WidgetKey> keys = HeadPictures.keys(app, window, askedPictures, onScreen);
                if (!keys.isEmpty()) queueOffscreen(keys, true, 0);
            }
        };
        appPictureWork.put(app, work);
        main.postDelayed(work, delay);
    }

    /**
     * A surface shows {@code key}'s picture and wants it current (the launcher's peeks as they are built): rendered off
     * screen when its entry's picture is not of the head and data (now, or once renders are no longer held), and kept
     * among the keys a new head or data renders again. Main thread.
     */
    public void requestPicture(WidgetKey key) {
        Entry e = key != null ? entries.get(key) : null;
        if (e == null) return;
        askedPictures.remove(key);
        askedPictures.add(key);
        while (askedPictures.size() > 8) {
            java.util.Iterator<WidgetKey> it = askedPictures.iterator();
            it.next();
            it.remove();
        }
        if (!isOnScreen(e) && !snapshotCurrent(e)) queueOffscreen(java.util.Collections.singletonList(key), true, 0);
    }

    /** {@code forHead}: an entry off screen whose picture is not of the current head and data; else the window's. */
    private void queueOffscreen(List<WidgetKey> keys, final boolean forHead, final int attempt) {
        for (final WidgetKey key : keys) {
            final Entry e = entries.get(key);
            Long failed = offscreenFailed.get(key);
            if (failed != null && SystemClock.elapsedRealtime() - failed < 60_000) continue;
            if (e == null || !offscreenQueued.add(key)) continue;
            final AppManifest.Widget spec = e.spec;
            final String themeName = theme.name();
            note(key + ": off-screen picture queued (no live page)");
            OFFSCREEN.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean[] want = {false};
                    final boolean[] later = {false};
                    final java.util.concurrent.CountDownLatch asked = new java.util.concurrent.CountDownLatch(1);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            Entry cur = entries.get(key);
                            if (forHead) {
                                boolean due = cur != null && theme.name().equals(themeName) && !isOnScreen(cur) && !snapshotCurrent(cur);
                                want[0] = due && !scrolling && !rendersHeld;
                                later[0] = due && !want[0]; // a scroll, a sheet or a menu holds renders: again shortly
                            } else {
                                want[0] = cur != null && window.contains(key) && theme.name().equals(themeName) && !scrolling && !rendersHeld
                                        && (cur.snapshot == null || cur.stale || !themeName.equals(cur.snapshotTheme));
                            }
                            asked.countDown();
                        }
                    });
                    try {
                        asked.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    boolean wanted = want[0];
                    Bitmap made = null;
                    if (wanted) {
                        try {
                            made = refreshPicture(key.app, spec, key.size, 8_000);
                        } catch (RuntimeException ex) {
                            Log.w(TAG, "off-screen picture " + key + ": " + ex);
                        }
                    }
                    final boolean ok = made != null;
                    final boolean tried = wanted;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            offscreenQueued.remove(key);
                            if (tried && !ok) offscreenFailed.put(key, SystemClock.elapsedRealtime());
                            if (ok) offscreenFailed.remove(key);
                            if (later[0] && attempt < HeadPictures.MAX_HELD_RETRIES) {
                                main.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        queueOffscreen(java.util.Collections.singletonList(key), true, attempt + 1);
                                    }
                                }, HeadPictures.HELD_RETRY_MS);
                            }
                            Entry cur = entries.get(key);
                            if (!ok || cur == null || !theme.name().equals(themeName)) return;
                            if (forHead) count("offscreen.headPicture");
                            // A live page may have written a newer one meanwhile: the files are the truth (unless the
                            // entry already took the new picture: the file may still be being written).
                            if (!snapshotCurrent(cur)) loadSnapshot(cur);
                            count("offscreen.picture");
                            if (cur.tile != null && cur.snapshot != null && !cur.tile.liveShown()) cur.tile.showSnapshot(cur.snapshot);
                            applyWindow(); // re-ranked: it needs no picture now
                        }
                    });
                }
            });
        }
    }

    // MARK: Ready and snapshots

    private void pageReady(WidgetKey key, AppWebPage page, WidgetReports.Ready ready) {
        Entry e = entries.get(key);
        if (e == null || e.page != page) return;
        boolean first = e.ready == null;
        e.ready = ready;
        e.readyVersion = page.pinnedVersion();
        count("ready." + ready.how);
        note(key + ": ready (" + ready.how + ", " + ready.ms + " ms" + (ready.overflowY() ? ", overflows down" : "") + (ready.overflowX() ? ", overflows sideways" : "") + ")");
        if (first && e.tile != null && showsLive(e) && inTile(e)) {
            if (e.snapshot != null) {
                revealWhenSettled(e, 2500);
            } else {
                e.landed = false;
                e.tile.revealLive(false);
            }
        }
        scheduleSnapshot(e, 50);
    }

    /** The tile shows its snapshot over a ready page: the page takes its place when it has settled (200 ms cross-fade). */
    private void revealWhenSettled(final Entry e, long timeoutMs) {
        if (e.page == null || e.ready == null) return;
        final int generation = ++e.revealGeneration;
        final AppWebPage page = e.page;
        page.widgetSettled(timeoutMs, new ValueCallback<Boolean>() {
            @Override
            public void onReceiveValue(Boolean settled) {
                if (e.page != page || e.revealGeneration != generation || e.ready == null || e.tile == null || !isOnScreen(e)) return;
                e.landed = false;
                if (showsLive(e) && !e.tile.liveShown()) e.tile.revealLive(true);
                if (!e.snapshotFresh) scheduleSnapshot(e, 50);
            }
        });
    }

    /** Something may have changed what the page shows: its snapshot is taken again, and is not its picture until then. */
    private void scheduleSnapshot(final Entry e, long delayMs) {
        if (e.snapshotWork != null) main.removeCallbacks(e.snapshotWork);
        e.snapshotFresh = false;
        e.snapshotRequest++;
        e.snapshotWork = new Runnable() {
            @Override
            public void run() {
                e.snapshotWork = null;
                if (entries.get(e.key) != e) return;
                if (scrolling || rendersHeld) {
                    scheduleSnapshot(e, 500); // after the scroll or the animation: draw() and the PNG are not free
                    return;
                }
                writeSnapshot(e, 2500, new Runnable() {
                    @Override
                    public void run() {
                        if (policy == WidgetPool.Policy.SNAPSHOT_ONLY && !e.spec.interactive && e.snapshot != null && !window.isEmpty()) {
                            teardown(e);
                        }
                    }
                });
            }
        };
        main.postDelayed(e.snapshotWork, delayMs);
    }

    /**
     * Takes the page's snapshot when it is on screen in its tile and has settled (at most {@code settleMs}); else it
     * stays due ({@code snapshotPending}) until the page is back in its tile.
     */
    private void writeSnapshot(final Entry e, long settleMs, final Runnable then) {
        final AppWebPage page = e.page;
        if (page == null || e.ready == null) {
            if (then != null) then.run();
            return;
        }
        if (!isOnScreen(e)) {
            e.snapshotPending = true;
            if (then != null) then.run();
            return;
        }
        final int request = e.snapshotRequest;
        page.widgetSettled(settleMs, new ValueCallback<Boolean>() {
            @Override
            public void onReceiveValue(Boolean settled) {
                if (e.page != page || e.ready == null || !isOnScreen(e) || scrolling) {
                    e.snapshotPending = true;
                    if (then != null) then.run();
                    return;
                }
                Bitmap image = draw(page.webView(), e.width, e.height);
                if (image == null) {
                    e.snapshotPending = true;
                    if (then != null) then.run();
                    return;
                }
                String themeName = theme.name();
                e.snapshot = image;
                e.snapshotTheme = themeName;
                e.snapshotPending = false;
                e.snapshotFresh = settled && request == e.snapshotRequest;
                AppSummary app = summary(e.key.app);
                e.snapshotMeta = new WidgetReports.SnapshotMeta(page.pinnedVersion(), app != null ? app.dataEtag : "", e.width, e.height,
                        System.currentTimeMillis(), WidgetReports.SnapshotMeta.REVISION, settled, density());
                e.stale = false;
                if (e.tile != null) e.tile.updateSnapshot(image);
                count("snapshots");
                writeFiles(e.key, themeName, image, e.snapshotMeta);
                firePictureChanged(e.key, themeName, image, e.snapshotMeta);
                if (then != null) then.run();
            }
        });
    }

    /** {@code draw()} of the WebView into an ARGB bitmap (§4.11 (b)): keeps the transparency. Main thread. */
    private Bitmap draw(WebView w, int width, int height) {
        if (width <= 0 || height <= 0 || w.getWidth() <= 0) return null;
        long t0 = SystemClock.elapsedRealtime();
        try {
            Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.translate(-w.getScrollX(), -w.getScrollY());
            w.draw(c);
            long ms = SystemClock.elapsedRealtime() - t0;
            snapshotMsTotal += ms;
            snapshotMsMax = Math.max(snapshotMsMax, ms);
            return b;
        } catch (RuntimeException ex) {
            Log.w(TAG, "snapshot draw failed", ex);
            return null;
        }
    }

    private File snapshotBase(WidgetKey key, String themeName) {
        return new File(new File(new File(env.directory(), key.app), "widgets"), key.widget + "-" + key.size.wire + "-" + themeName);
    }

    private void writeFiles(WidgetKey key, String themeName, final Bitmap image, final WidgetReports.SnapshotMeta meta) {
        final File base = snapshotBase(key, themeName);
        DISK.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    base.getParentFile().mkdirs();
                    File png = new File(base.getPath() + ".png");
                    File tmp = new File(base.getPath() + ".png.tmp");
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        image.compress(Bitmap.CompressFormat.PNG, 100, out);
                    }
                    if (!tmp.renameTo(png)) Log.w(TAG, "rename failed: " + png);
                    File json = new File(base.getPath() + ".json");
                    try (FileOutputStream out = new FileOutputStream(json)) {
                        out.write(Util.toBytes(meta.toJson()));
                    }
                } catch (Exception ex) {
                    Log.w(TAG, "snapshot write failed: " + base, ex);
                }
            }
        });
    }

    private void loadSnapshot(Entry e) {
        File base = snapshotBase(e.key, theme.name());
        e.snapshotFresh = false;
        WidgetReports.SnapshotMeta meta = null;
        Bitmap image = null;
        try {
            File json = new File(base.getPath() + ".json");
            File png = new File(base.getPath() + ".png");
            if (json.exists() && png.exists()) {
                byte[] raw;
                try (java.io.FileInputStream in = new java.io.FileInputStream(json)) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                    raw = buf.toByteArray();
                }
                meta = WidgetReports.SnapshotMeta.fromJson(Util.parseObject(raw));
                if (meta != null) image = BitmapFactory.decodeFile(png.getPath());
            }
        } catch (Exception ex) {
            meta = null;
        }
        if (meta == null || image == null) {
            e.snapshot = null;
            e.snapshotMeta = null;
            e.snapshotTheme = null;
            return;
        }
        e.snapshot = image;
        e.snapshotTheme = theme.name();
        e.snapshotMeta = meta;
        AppSummary app = summary(e.key.app);
        if (app != null && meta.staleFor(app.headVersion(), app.dataEtag != null ? app.dataEtag : "")) e.stale = true;
        if (meta.sizeDiffers(e.width, e.height)) e.stale = true;
        if (meta.densityDiffers(density())) e.stale = true;
    }

    // MARK: The Apps drawer's pictures (docs relay-apps-drawer.md: pictures only, no grid, no live pages)

    /** A saved picture of a widget at a size, read from disk for the current theme. */
    public static final class DiskPicture {
        public final Bitmap image;
        /** It no longer shows the app's head or data: refresh it ({@link #refreshPicture}). */
        public final boolean stale;

        DiskPicture(Bitmap image, boolean stale) {
            this.image = image;
            this.stale = stale;
        }
    }

    /**
     * The picture the Apps tab saved for {@code key} in the current theme (the same files), read without an entry or a
     * tile; null when there is none. Disk: not on the main thread.
     */
    public DiskPicture diskPicture(WidgetKey key) {
        File base = snapshotBase(key, theme.name());
        try {
            File json = new File(base.getPath() + ".json");
            File png = new File(base.getPath() + ".png");
            if (!json.exists() || !png.exists()) return null;
            byte[] raw;
            try (java.io.FileInputStream in = new java.io.FileInputStream(json)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                raw = buf.toByteArray();
            }
            WidgetReports.SnapshotMeta meta = WidgetReports.SnapshotMeta.fromJson(Util.parseObject(raw));
            if (meta == null) return null;
            Bitmap image = BitmapFactory.decodeFile(png.getPath());
            if (image == null) return null;
            AppSummary app = summary(key.app);
            boolean stale = app != null && meta.staleFor(app.headVersion(), app.dataEtag != null ? app.dataEtag : "");
            // Too old (a widget may change with time alone: the owner's watch read 19:05 in the drawer at 21:00).
            if (meta.tooOld(System.currentTimeMillis())) stale = true;
            // A picture of another size (the tiles' proportions changed) is shown until it is re-rendered, never kept.
            int[] px = env.glassSize(key.size);
            if (px != null && meta.sizeDiffers(px[0], px[1])) stale = true;
            if (meta.densityDiffers(density())) stale = true;
            return new DiskPicture(image, stale);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Takes a fresh picture of {@code app}'s widget at {@code size} off screen (a fresh page in the back holder, as the
     * bots' snapshots) and writes it where the tab and the drawer read it; the image, or null. Blocks: not on the main
     * thread; one at a time is the caller's job.
     */
    /** How long a tile picture's render waits for the widget's relay.browse / relay.fetch calls. */
    static final long PICTURE_BROWSE_WAIT_MS = 8_000;

    public Bitmap refreshPicture(String app, AppManifest.Widget spec, AppManifest.Size size, long timeoutMs) {
        WidgetTheme t = theme;
        // The data it shows is at most as new as the data here when the render starts (a push during the render
        // leaves it stale, so it is made again, never marked current).
        AppSummary before = summary(app);
        String etagBefore = before != null && before.dataEtag != null ? before.dataEtag : "";
        // The person's own tile, drawn for them: its relay.browse runs (never shown), or a widget that reads a page draws
        // its "no data" state into the picture (vitalik review 2026-12-21, «Прогресс»; iOS RelayWidgetHost.runOffscreen).
        Shot shot = snapshotWidget(app, spec, size, t, timeoutMs, null, PICTURE_BROWSE_WAIT_MS);
        if (shot == null || shot.image == null) return null;
        // Only a page that got ready (not the timeout's picture, not a blank one) replaces the saved picture: a
        // half-loaded page ("Loading …") would stay on the tiles and in the launcher's peeks until the next refresh.
        if (shot.report != null && ("timeout".equals(Util.str(shot.report, "ready")) || Util.bool(shot.report, "blank", false))) return null;
        // Labelled with the version the page loaded (writeSnapshot's rule), not the head when the render ends: a push
        // during the render must not mark the old picture current.
        String version = shot.version != null ? shot.version : (before != null ? before.headVersion() : "");
        int[] px = env.glassSize(size);
        WidgetReports.SnapshotMeta meta = new WidgetReports.SnapshotMeta(version, etagBefore, px[0], px[1], System.currentTimeMillis(),
                WidgetReports.SnapshotMeta.REVISION, true, density());
        final WidgetKey key = new WidgetKey(app, spec.id, size);
        writeFiles(key, t.name(), shot.image, meta);
        final Bitmap image = shot.image;
        final String themeName = t.name();
        // The tab's entry takes it unless it has a current picture of its own (a live tile's): its in-memory picture
        // was of the old head, and the launcher's peeks and the tab showed it until relaunch (2026-12-08).
        main.post(new Runnable() {
            @Override
            public void run() {
                Entry e = entries.get(key);
                if (e != null && theme.name().equals(themeName) && !snapshotCurrent(e)) {
                    e.snapshot = image;
                    e.snapshotTheme = themeName;
                    e.snapshotMeta = meta;
                    e.snapshotFresh = false;
                    if (e.page == null) e.stale = false;
                    if (e.tile != null && !e.tile.liveShown()) e.tile.showSnapshot(image);
                    count("pictureAdopted");
                    note(key + ": off-screen picture adopted (" + meta.version + ")");
                }
                firePictureChanged(key, themeName, image, meta);
            }
        });
        return image;
    }

    private AppSummary summary(String app) {
        AppRouter.Source s = env.source(app);
        return s != null ? s.app(app) : null;
    }

    // MARK: Scrolling

    public void scrollingChanged(boolean now) {
        if (now == scrolling) return;
        scrolling = now;
        if (policy == WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING) {
            for (Entry e : entries.values()) {
                if (e.tile == null || e.page == null || e.spec.interactive || e.snapshot == null) continue;
                if (now) {
                    e.tile.showSnapshot(e.snapshot);
                    e.tile.setLiveHidden(true);
                } else {
                    e.tile.setLiveHidden(false);
                    if (e.ready != null) e.tile.revealLive(true);
                }
            }
        }
        if (!now) {
            for (Entry e : entries.values()) {
                if (e.page != null && e.ready != null && e.tile != null && (e.snapshotPending || !e.snapshotFresh)) scheduleSnapshot(e, 300);
            }
            applyWindow();
        }
    }

    // MARK: Changes

    private void scheduleReload(final Entry e) {
        if (e.reloadWork != null) main.removeCallbacks(e.reloadWork);
        e.reloadWork = new Runnable() {
            @Override
            public void run() {
                e.reloadWork = null;
                if (entries.get(e.key) != e || e.page == null) return;
                e.ready = null;
                e.loadStarted = SystemClock.elapsedRealtime();
                if (e.tile != null) e.tile.showSnapshot(e.snapshot);
                count("reloads");
                e.page.reloadToHead();
            }
        };
        main.postDelayed(e.reloadWork, 120);
    }

    /** A new head of the app: its widgets reload behind their snapshots (120 ms debounce, as the app screen). */
    public void headDidChange(String app) {
        for (final OtherPage o : otherPagesOf(app)) {
            String head = o.page.headVersion();
            if (head == null || head.equals(o.page.pinnedVersion())) continue;
            if (o.reloadWork != null) main.removeCallbacks(o.reloadWork);
            o.reloadWork = new Runnable() {
                @Override
                public void run() {
                    o.reloadWork = null;
                    if (o.page.isDestroyed()) return;
                    o.ready = false;
                    count("otherReloads");
                    note(o.key + " (other surface): new head, reload");
                    o.listener.onReloading();
                    o.page.reloadToHead();
                }
            };
            main.postDelayed(o.reloadWork, 120);
        }
        for (Entry e : entries.values()) {
            if (!e.key.app.equals(app)) continue;
            if (e.page != null) {
                String head = e.page.headVersion();
                if (head != null && !head.equals(e.page.pinnedVersion())) scheduleReload(e);
            } else {
                e.stale = true;
            }
        }
        applyWindow();
        queueAppPictures(app);
        fireAppChanged(app);
    }

    /** New data: a page that listens gets {@code relay:data}, one that read it reloads, one that never did is left alone. */
    public void dataDidChange(String app) {
        for (final OtherPage o : otherPagesOf(app)) {
            // As a tile's page: one that listens gets relay:data, one that read the data reloads. A page not ready yet
            // reads the new data as it loads.
            if (!o.ready) continue;
            o.page.deliverDataToWidget(new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String outcome) {
                    count("otherData." + outcome);
                    note(o.key + " (other surface): data → " + outcome);
                    if ("reload".equals(outcome) && !o.page.isDestroyed()) {
                        o.ready = false;
                        o.listener.onReloading();
                    }
                }
            });
        }
        for (final Entry e : entries.values()) {
            if (!e.key.app.equals(app)) continue;
            if (e.page != null && e.ready != null) {
                final AppWebPage page = e.page;
                page.deliverDataToWidget(new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String outcome) {
                        count("data." + outcome);
                        note(e.key + ": data → " + outcome);
                        if ("reload".equals(outcome) && e.page == page) {
                            e.ready = null;
                            e.loadStarted = SystemClock.elapsedRealtime();
                            if (e.tile != null) e.tile.showSnapshot(e.snapshot);
                            count("reloads");
                        }
                    }
                });
                scheduleSnapshot(e, 800);
            } else {
                e.stale = true;
            }
        }
        applyWindow();
        queueAppPictures(app);
        fireAppChanged(app);
    }

    /**
     * Refreshes a ready page ({@code relay.widget.onRefresh}, or a reload) behind its snapshot. A page out of the window
     * refreshes when it is back in its tile.
     */
    private void refresh(final Entry e) {
        final AppWebPage page = e.page;
        if (page == null || e.ready == null) return;
        if (!page.webView().isAttachedToWindow()) {
            e.refreshPending = true;
            return;
        }
        e.refreshPending = false;
        if (e.tile != null && e.tile.liveShown() && e.snapshotFresh && e.snapshot != null) e.tile.showSnapshot(e.snapshot);
        page.refreshWidget(new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String outcome) {
                if (e.page != page) return;
                count("refresh." + outcome);
                if ("reload".equals(outcome)) {
                    e.landed = false;
                    e.ready = null;
                    e.loadStarted = SystemClock.elapsedRealtime();
                    e.snapshotFresh = false;
                    e.revealGeneration++;
                    if (e.tile != null) e.tile.showSnapshot(e.snapshot);
                    count("reloads");
                } else {
                    e.snapshotFresh = false;
                    if (e.tile != null && !e.tile.liveShown()) {
                        revealWhenSettled(e, 2500);
                    } else {
                        scheduleSnapshot(e, 300);
                    }
                }
            }
        });
    }

    /**
     * The app's morph lands on this widget's tile: the picture that flies, and the tile shows the same one until the
     * app's close has refreshed the widget (the hand-over changes no pixel). Null without a snapshot in this theme.
     */
    public Bitmap landingPicture(WidgetKey key) {
        Entry e = entries.get(key);
        if (e == null || e.snapshot == null || !theme.name().equals(e.snapshotTheme)) return null;
        if (e.tile != null) {
            e.revealGeneration++;
            e.tile.showSnapshot(e.snapshot);
            e.landed = true;
        }
        return e.snapshot;
    }

    /** The app was closed (it may have changed its storage): its widgets refresh. */
    public void appClosed(String app) {
        for (Entry e : entries.values()) {
            if (!e.key.app.equals(app)) continue;
            if (e.page != null && e.ready != null) {
                refresh(e);
            } else {
                e.landed = false;
                e.stale = true;
            }
        }
        applyWindow();
    }

    /** A morph flies over the tab: pages do not come back into their tiles until it ends. */
    public void setMorphing(boolean on) {
        morphing = on;
        holdRenders("morph", on);
        if (!on) bringPagesBack();
    }

    // MARK: Render holds (pass 7, MUST 2: picture renders ran during the card's animation and made it stutter)

    private final java.util.Set<String> renderHolds = new java.util.HashSet<String>();
    /** Read off the main thread by the off-screen renders (snapshotWidget waits while it is set). */
    private volatile boolean rendersHeld;
    private final Runnable rendersResume = new Runnable() {
        @Override
        public void run() {
            if (!renderHolds.isEmpty()) return;
            rendersHeld = false;
            note("renders resume");
            applyWindow(); // the off-screen queue picks up what it dropped
            for (Entry e : entries.values()) {
                if (e.snapshotPending && e.ready != null && isOnScreen(e)) scheduleSnapshot(e, 100);
            }
        }
    };

    /**
     * No picture is rendered while {@code source} animates (a card opens or closes, the drawer moves, a morph flies):
     * not a live tile's snapshot (draw() on the main thread), not an off-screen page. They resume 300 ms after the last
     * hold ends. Main thread.
     */
    public void holdRenders(String source, boolean on) {
        main.removeCallbacks(rendersResume);
        if (on) {
            renderHolds.add(source);
            rendersHeld = true;
        } else {
            renderHolds.remove(source);
            if (renderHolds.isEmpty()) main.postDelayed(rendersResume, 300);
        }
    }

    /** Off the main thread: waits (at most {@code maxMs}) while renders are held. */
    private void awaitRenderSlot(long maxMs) {
        long end = SystemClock.elapsedRealtime() + maxMs;
        while (rendersHeld && SystemClock.elapsedRealtime() < end) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * The tab's view is leaving the window (a screen covers it, another tab shows, Relay goes to the background): the
     * tiles whose snapshot is their page's picture show it and their pages leave the tiles; any other tile keeps its page.
     */
    public void tabWillLeaveWindow() {
        pagesAway = true;
        for (Entry e : entries.values()) {
            if (e.tile == null || e.page == null || e.ready == null || !e.snapshotFresh || e.snapshot == null || !inTile(e)) continue;
            e.revealGeneration++;
            e.tile.showSnapshot(e.snapshot);
            detach(e.page.webView());
            e.parked = true;
        }
    }

    /** The tab is the screen again: its pages come back, and widgets last ready over a minute ago refresh. */
    public void tabAppeared() {
        long now = System.currentTimeMillis();
        for (Entry e : entries.values()) {
            if (e.page != null && e.ready != null && now - e.ready.atMs > 60_000) refresh(e);
        }
        bringPagesBack();
    }

    /** The pages go back into their tiles, one a frame, and each shows when it has settled. */
    public void bringPagesBack() {
        if (!tabVisible || bringingBack || morphing) return;
        bringingBack = true;
        main.post(new Runnable() {
            @Override
            public void run() {
                List<Entry> inWindow = new ArrayList<Entry>();
                boolean anyTile = false;
                for (Entry e : entries.values()) {
                    if (e.tile != null) anyTile = true;
                    if (e.tile != null && e.tile.isAttachedToWindow()) inWindow.add(e);
                }
                if (!tabVisible || morphing || (inWindow.isEmpty() && anyTile)) {
                    bringingBack = false;
                    return;
                }
                pagesAway = false;
                for (Entry e : inWindow) {
                    if (e.ready == null || !isOnScreen(e)) continue;
                    if (e.refreshPending) {
                        refresh(e);
                    } else if (e.snapshotPending) {
                        scheduleSnapshot(e, 300);
                    }
                }
                List<Entry> keys = new ArrayList<Entry>();
                for (Entry e : inWindow) {
                    if (e.page != null && (e.parked || !e.tile.liveShown())) keys.add(e);
                }
                Collections.sort(keys, new Comparator<Entry>() {
                    @Override
                    public int compare(Entry a, Entry b) {
                        int c = Boolean.compare(!a.landed, !b.landed);
                        return c != 0 ? c : a.key.toString().compareTo(b.key.toString());
                    }
                });
                bringBack(keys, 0);
            }
        });
    }

    private void bringBack(final List<Entry> keys, final int index) {
        if (index >= keys.size() || !tabVisible || pagesAway || morphing) {
            bringingBack = false;
            return;
        }
        final Entry e = keys.get(index);
        final long started = SystemClock.uptimeMillis();
        if (e.tile != null && e.tile.isAttachedToWindow() && e.page != null) {
            e.parked = false;
            e.tile.adopt(e.page.webView());
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                long ms = SystemClock.uptimeMillis() - started;
                if (ms > 50) {
                    count("slowPageReturns");
                    note(e.key + ": back in its tile, the turn took " + ms + " ms");
                }
                if (e.tile != null && e.page != null && inTile(e)) {
                    if (e.refreshPending) {
                        refresh(e);
                    } else if (e.ready != null && !e.tile.liveShown() && showsLive(e)) {
                        revealWhenSettled(e, 2500);
                    }
                    if (e.snapshotPending) scheduleSnapshot(e, 100);
                }
                bringBack(keys, index + 1);
            }
        });
    }

    /** Relay's theme changed: CSS variables at once, snapshots of the theme, pages made again for prefers-color-scheme. */
    public void setTheme(WidgetTheme t) {
        if (t.equals(theme)) return;
        boolean darkChanged = t.dark != theme.dark;
        theme = t;
        for (Entry e : entries.values()) {
            if (e.page != null) {
                e.page.updateWidgetTheme(t);
                if (darkChanged) e.themeOld = true;
            }
            loadSnapshot(e);
            if (e.snapshot == null) e.stale = true;
            if (e.tile != null && e.snapshot != null) e.tile.showSnapshot(e.snapshot);
        }
        applyWindow();
    }

    /** The app or a widget went away: pages, tiles and snapshots. */
    public void forget(String app, String widget) {
        for (java.util.Iterator<Map.Entry<WidgetKey, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<WidgetKey, Entry> me = it.next();
            WidgetKey key = me.getKey();
            if (!key.app.equals(app) || (widget != null && !key.widget.equals(widget))) continue;
            teardown(me.getValue());
            if (me.getValue().tile != null) me.getValue().tile.clear();
            it.remove();
        }
        for (java.util.Iterator<WidgetKey> it = window.iterator(); it.hasNext(); ) {
            WidgetKey k = it.next();
            if (k.app.equals(app) && (widget == null || k.widget.equals(widget))) it.remove();
        }
        if (widget == null) {
            final File folder = new File(new File(env.directory(), app), "widgets");
            DISK.execute(new Runnable() {
                @Override
                public void run() {
                    File[] files = folder.listFiles();
                    if (files != null) for (File f : files) f.delete();
                    folder.delete();
                }
            });
        }
    }

    /** Everything off (the benchmark resets between runs). */
    public void tearDownAll() {
        for (Entry e : entries.values()) teardown(e);
        window = new ArrayList<WidgetKey>();
    }

    /** The benchmark's local app: forget its entries (snapshots stay on disk for the next run). */
    public void dropEntriesOf(String app) {
        for (java.util.Iterator<Map.Entry<WidgetKey, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<WidgetKey, Entry> me = it.next();
            if (!me.getKey().app.equals(app)) continue;
            teardown(me.getValue());
            it.remove();
        }
    }

    /** {displayed, settled, live, pages}: the tiles on screen, how many show their widget, live pages in the window, all pages. */
    public int[] displayedSettled() {
        int displayed = 0, settled = 0, live = 0, pages = 0;
        for (Entry e : entries.values()) {
            if (e.tile != null) {
                displayed++;
                if (e.ready != null || (e.page == null && e.snapshot != null)) settled++;
            }
            if (e.page != null) {
                pages++;
                if (window.contains(e.key)) live++;
            }
        }
        return new int[]{displayed, settled, live, pages};
    }

    /**
     * The entry's picture while it shows the app's current head and data, else null (the caller reads the newest one on
     * disk): an entry made for an older head (a push's widget report, a tile off screen) kept its picture.
     */
    public Bitmap snapshot(WidgetKey key) {
        Entry e = entries.get(key);
        // Also too old a picture (a surface of pictures only: the launcher's peek; a clock moves with time alone).
        if (e != null && e.snapshotMeta != null && e.snapshotMeta.tooOld(System.currentTimeMillis())) return null;
        return snapshotCurrent(e) ? e.snapshot : null;
    }

    /** The live page's WebView (ready or not), or null. */
    public WebView webView(WidgetKey key) {
        Entry e = entries.get(key);
        return e != null && e.page != null ? e.page.webView() : null;
    }

    /** The entry of {@code app/widget} at {@code size}, or (size null) the one with a live page, else any. */
    /** The live pages of an app's widget ({@code widget} null: all of the app's), any size. Main thread. */
    public List<AppWebPage> pagesOf(String app, String widget) {
        List<AppWebPage> out = new ArrayList<AppWebPage>();
        for (Map.Entry<WidgetKey, Entry> en : entries.entrySet()) {
            WidgetKey k = en.getKey();
            if (k.app.equals(app) && (widget == null || k.widget.equals(widget)) && en.getValue().page != null) out.add(en.getValue().page);
        }
        return out;
    }

    public WidgetKey find(String app, String widget, AppManifest.Size size) {
        WidgetKey any = null;
        for (Map.Entry<WidgetKey, Entry> me : entries.entrySet()) {
            WidgetKey k = me.getKey();
            if (!k.app.equals(app) || !k.widget.equals(widget)) continue;
            if (size != null) {
                if (k.size == size) return k;
                continue;
            }
            if (me.getValue().page != null) return k;
            if (any == null) any = k;
        }
        return any;
    }

    /** DEBUG: ends the apps profile's renderer under the widget's page (every app page and widget recovers). */
    public boolean killRenderer(WidgetKey key) {
        Entry e = entries.get(key);
        if (e == null || e.page == null || android.os.Build.VERSION.SDK_INT < 29
                || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
            return false;
        }
        WebViewRenderProcess r = WebViewCompat.getWebViewRenderProcess(e.page.webView());
        return r != null && r.terminate();
    }

    // MARK: The agent's reports (blocking, never on the main thread)

    private <T> T onMain(final Callable<T> body, T fallback, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return body.call();
            } catch (Exception ex) {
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
                } catch (Exception ex) {
                    Log.w(TAG, "main call", ex);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The report of each widget {@code specs} declares, at its placed size (or its default): rendered by the tab's live
     * tile when it is on screen (its snapshot is taken again then), else in a page in the holder (from which no snapshot
     * is kept). All pages start at once, then the reports wait for them together, at most {@code timeoutMs}. Not on the
     * main thread.
     */
    public JsonArray report(final String app, final String version, final Map<String, AppManifest.Size> placed, final List<AppManifest.Widget> specs, long timeoutMs) {
        final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        final long timeoutMsFinal = timeoutMs;
        final List<Object[]> jobs = onMain(new Callable<List<Object[]>>() {
            @Override
            public List<Object[]> call() {
                List<Object[]> out = new ArrayList<Object[]>();
                for (AppManifest.Widget spec : specs) {
                    AppManifest.Size size = placed.containsKey(spec.id) ? placed.get(spec.id) : spec.defaultSize;
                    WidgetKey key = new WidgetKey(app, spec.id, size);
                    int[] px = env.glassSize(size);
                    Entry e = entry(key, spec, px[0], px[1]);
                    if (e.page == null) {
                        ensurePage(e);
                    } else if (version != null && !version.equals(e.page.pinnedVersion())) {
                        scheduleReload(e);
                    }
                    String renderedBy = "tile";
                    if (!isOnScreen(e)) {
                        renderedBy = "offscreen";
                        // A page out of the window (a tab that is not on screen, a parked page) never gets ready there.
                        if (e.page != null && !e.page.webView().isAttachedToWindow()) toHolder(e);
                    }
                    out.add(new Object[]{spec, size, key, e, renderedBy});
                }
                return out;
            }
        }, new ArrayList<Object[]>(), 5_000);
        JsonArray out = new JsonArray();
        for (final Object[] job : jobs) {
            final Entry e = (Entry) job[3];
            final AppManifest.Widget spec = (AppManifest.Widget) job[0];
            final AppManifest.Size size = (AppManifest.Size) job[1];
            final String renderedBy = (String) job[4];
            while (SystemClock.elapsedRealtime() < deadline) {
                Boolean done = onMain(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return e.ready != null && e.reloadWork == null && e.page != null
                                && (version == null || version.equals(e.page.pinnedVersion()));
                    }
                }, false, 2_000);
                if (done != null && done) break;
                sleep(40);
            }
            JsonObject item = onMain(new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    boolean shown = placed.containsKey(spec.id);
                    if (e.page != null && e.ready != null) {
                        return WidgetReports.rendered(spec, size, shown, renderedBy, e.page.pinnedVersion(), e.ready, Arrays.asList(e.page.consoleLines()));
                    }
                    String reason = e.page == null ? "the app's version is not on the device" : "not ready within " + timeoutMsFinal + " ms";
                    return WidgetReports.notRendered(spec, size, shown, renderedBy, reason, e.page != null ? Arrays.asList(e.page.consoleLines()) : null);
                }
            }, new JsonObject(), 3_000);
            out.add(item);
            if ("tile".equals(renderedBy)) {
                // Its tile's snapshot is taken again (the push may have changed it).
                onMain(new Callable<Void>() {
                    @Override
                    public Void call() {
                        if (e.page != null && e.ready != null) scheduleSnapshot(e, 50);
                        return null;
                    }
                }, null, 2_000);
            }
        }
        onMain(new Callable<Void>() {
            @Override
            public Void call() {
                for (Object[] job : jobs) {
                    if (!"offscreen".equals(job[4])) continue;
                    Entry e = (Entry) job[3];
                    if (e.tile != null && e.page != null) {
                        if (pagesAway && e.snapshotFresh && e.snapshot != null) {
                            e.tile.showSnapshot(e.snapshot);
                            detach(e.page.webView());
                            e.parked = true;
                        } else {
                            e.parked = false;
                            e.tile.adopt(e.page.webView());
                            if (e.ready != null && showsLive(e)) revealWhenSettled(e, 2500);
                        }
                    } else if (!window.contains(job[2])) {
                        teardown(e);
                    }
                }
                return null;
            }
        }, null, 3_000);
        return out;
    }

    /**
     * Renders the widgets in both themes at their sizes, each on a backdrop with a glass-like card and its label, into
     * one JPEG (the {@code screenshot} of a push's report). Not on the main thread.
     */
    public byte[] contactSheet(final String app, final List<AppManifest.Widget> specs, final Map<String, AppManifest.Size> placed, final WidgetTheme[] themes) {
        if (specs.isEmpty()) return null;
        final AppRouter.Source source = env.source(app);
        if (source == null || source.headSnapshot(app) == null) return null;
        final float density = env.context().getResources().getDisplayMetrics().density;
        final Map<String, Bitmap> shots = new HashMap<String, Bitmap>();
        for (final AppManifest.Widget spec : specs) {
            final AppManifest.Size size = placed.containsKey(spec.id) ? placed.get(spec.id) : spec.defaultSize;
            final int[] px = env.glassSize(size);
            for (final WidgetTheme t : themes) {
                final boolean[] ready = {false};
                final AppWebPage page = onMain(new Callable<AppWebPage>() {
                    @Override
                    public AppWebPage call() {
                        FrameLayout h = backHolder();
                        if (h == null) return null;
                        AppWebPage p = AppWebPage.createWidget(env.context(), app, env.account(), source, spec, size, t, null, new AppWebPage.WidgetListener() {
                            @Override
                            public void onReady(WidgetReports.Ready r) {
                                ready[0] = true;
                            }

                            @Override
                            public void onOpen(String path) {
                            }

                            @Override
                            public void onUsed() {
                            }
                        });
                        p.setNativeHandler(env.nativeHandler());
                        h.addView(p.webView(), new FrameLayout.LayoutParams(px[0], px[1]));
                        p.load();
                        return p;
                    }
                }, null, 5_000);
                if (page == null) continue;
                long end = SystemClock.elapsedRealtime() + 5_000;
                while (SystemClock.elapsedRealtime() < end) {
                    Boolean r = onMain(new Callable<Boolean>() {
                        @Override
                        public Boolean call() {
                            return ready[0];
                        }
                    }, false, 1_000);
                    if (r != null && r) break;
                    sleep(50);
                }
                sleep(120);
                Bitmap image = onMain(new Callable<Bitmap>() {
                    @Override
                    public Bitmap call() {
                        Bitmap b = draw(page.webView(), px[0], px[1]);
                        page.destroy();
                        if (b != null) {
                            note("contact sheet " + app + "/" + spec.id + " " + t.name() + ": corner alpha " + Color.alpha(b.getPixel(b.getWidth() - 3, b.getHeight() - 3)));
                        }
                        return b;
                    }
                }, null, 5_000);
                if (image != null) shots.put(spec.id + "|" + t.dark, image);
            }
        }
        // The sheet: one column per theme, one row per widget.
        float pad = 16 * density;
        int columnWidth = 0;
        List<Integer> rowHeights = new ArrayList<Integer>();
        for (AppManifest.Widget spec : specs) {
            AppManifest.Size size = placed.containsKey(spec.id) ? placed.get(spec.id) : spec.defaultSize;
            int[] px = env.glassSize(size);
            columnWidth = Math.max(columnWidth, Math.round(px[0] + pad * 2));
            rowHeights.add(Math.round(px[1] + 30 * density + pad));
        }
        int height = Math.round(pad + 24 * density);
        for (int h : rowHeights) height += h;
        Bitmap sheet = Bitmap.createBitmap(columnWidth * themes.length, height, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(sheet);
        c.drawColor(0xFFFFFFFF);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int col = 0; col < themes.length; col++) {
            WidgetTheme t = themes[col];
            float left = col * columnWidth;
            int[] colors = t.dark ? new int[]{0xFF1A1F38, 0xFF33193D} : new int[]{0xFFDBEBFF, 0xFFFAE0ED};
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF000000); // a shader draws at the paint's alpha: opaque
            p.setShader(new LinearGradient(left, 0, left + columnWidth, height, colors[0], colors[1], Shader.TileMode.CLAMP));
            c.drawRect(left, 0, left + columnWidth, height, p);
            p.setShader(null);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextSize(13 * density);
            text.setColor(t.dark ? Color.WHITE : Color.BLACK);
            c.drawText(t.dark ? "Dark" : "Light", left + pad, 6 * density + 13 * density, text);
            float y = pad + 24 * density;
            for (int i = 0; i < specs.size(); i++) {
                AppManifest.Widget spec = specs.get(i);
                AppManifest.Size size = placed.containsKey(spec.id) ? placed.get(spec.id) : spec.defaultSize;
                int[] px = env.glassSize(size);
                RectF glass = new RectF(left + pad, y, left + pad + px[0], y + px[1]);
                float radius = org.relaychat.agent.apps.GridPacker.Metrics.cornerRadius(size) * density;
                p.setStyle(Paint.Style.FILL);
                p.setColor(t.dark ? 0x1AFFFFFF : 0x8CFFFFFF);
                c.drawRoundRect(glass, radius, radius, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1f, 0.5f * density));
                p.setColor(t.dark ? 0x2EFFFFFF : 0x14000000);
                c.drawRoundRect(glass, radius, radius, p);
                p.setStyle(Paint.Style.FILL);
                Bitmap shot = shots.get(spec.id + "|" + t.dark);
                if (shot != null) {
                    c.save();
                    android.graphics.Path clip = new android.graphics.Path();
                    clip.addRoundRect(glass, radius, radius, android.graphics.Path.Direction.CW);
                    c.clipPath(clip);
                    c.drawBitmap(shot, null, glass, null);
                    c.restore();
                }
                text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                text.setTextSize(12 * density);
                text.setColor(t.dark ? 0xFFD9D9D9 : 0xFF333333);
                c.drawText(spec.name + " · " + size.wire.toUpperCase(Locale.ROOT) + (spec.interactive ? " · interactive" : ""), glass.left, glass.bottom + 18 * density, text);
                y += rowHeights.get(i);
            }
        }
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        sheet.compress(Bitmap.CompressFormat.JPEG, 82, jpeg);
        return jpeg.toByteArray();
    }

    // MARK: Offscreen snapshots (docs/relay-widget-snapshot.md)

    /** One picture and its report (a widget at one size and theme, or a page in one theme). */
    public static final class Shot {
        public final Bitmap image;
        public final int widthDp, heightDp;
        public final JsonObject report;
        /** The app version the page that drew it loaded (a widget's shot), or null. */
        public final String version;

        Shot(Bitmap image, int widthDp, int heightDp, JsonObject report) {
            this(image, widthDp, heightDp, report, null);
        }

        Shot(Bitmap image, int widthDp, int heightDp, JsonObject report, String version) {
            this.image = image;
            this.widthDp = widthDp;
            this.heightDp = heightDp;
            this.report = report;
            this.version = version;
        }
    }

    /**
     * The page's native helpers in a snapshot (iOS {@code RelayAppPage.snapshotMode}): {@code relay.browse} and
     * {@code relay.agent} (except status and tools) answer {@code snapshot}, so a load nobody sees never wakes the bot,
     * spends its model or shows the person a sign-in; {@code relay.fetch} goes through.
     */
    AppWebPage.NativeHandler snapshotHandler() {
        return snapshotHandler(null);
    }

    /**
     * {@link #snapshotHandler()} with relevance sandboxed (relevance SPEC.md §8): a snapshot page never writes the app's
     * log, state or the person's choices ({@code relay.event}, {@code relay.state.set}, {@code relay.widget.snooze /
     * dismiss / done} answer ok and do nothing); {@code relay.widget.relevance} is {@code relevance} when given (a face,
     * a verdict at another time), else the live one.
     */
    AppWebPage.NativeHandler snapshotHandler(final JsonObject relevance) {
        return snapshotHandler(relevance, null);
    }

    /**
     * A snapshot's helper calls (the snapshot's {@code browse: true}): relay.browse runs (never shown: the helpers force
     * {@code interactive: false} for origin {@code snapshot}), and the calls in flight are counted so the capture waits
     * for them.
     */
    public static final class SnapshotCalls {
        final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        volatile long lastDone = SystemClock.elapsedRealtime();
        volatile int made;

        /** Until no helper call is in flight and none started for {@code quietMs}, at most {@code maxMs}; how long it waited. */
        long await(long maxMs, long quietMs) {
            long t0 = SystemClock.elapsedRealtime();
            long end = t0 + maxMs;
            while (SystemClock.elapsedRealtime() < end) {
                if (inFlight.get() == 0 && SystemClock.elapsedRealtime() - lastDone >= quietMs) break;
                sleep(100);
            }
            return SystemClock.elapsedRealtime() - t0;
        }
    }

    AppWebPage.NativeHandler snapshotHandler(final JsonObject relevance, final SnapshotCalls calls) {
        final AppWebPage.NativeHandler inner = env.nativeHandler();
        return new AppWebPage.NativeHandler() {
            @Override
            public void request(AppWebPage.NativeCall call) {
                call.setOrigin("snapshot");
                if (calls != null && (call.op.equals("fetch") || call.op.equals("browse"))) {
                    calls.inFlight.incrementAndGet();
                    calls.made++;
                    calls.lastDone = SystemClock.elapsedRealtime();
                    call.onAnswered(new Runnable() {
                        @Override
                        public void run() {
                            calls.lastDone = SystemClock.elapsedRealtime();
                            calls.inFlight.decrementAndGet();
                        }
                    });
                }
                if (call.op.equals("relevance")) {
                    JsonObject request = call.message != null && call.message.has("request") && call.message.get("request").isJsonObject()
                            ? call.message.getAsJsonObject("request") : new JsonObject();
                    String op = Util.str(request, "op");
                    if ("widget.relevance".equals(op) && relevance != null) {
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", true);
                        out.add("value", relevance.deepCopy());
                        call.answer(out, null, null);
                        return;
                    }
                    if (!"widget.relevance".equals(op) && !"state.get".equals(op) && !"state.all".equals(op)) {
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", true);
                        out.add("value", com.google.gson.JsonNull.INSTANCE);
                        call.answer(out, null, null); // nothing a snapshot does is written
                        return;
                    }
                }
                if (refusedInSnapshot(call.op, call.message) && !(calls != null && call.op.startsWith("browse"))) {
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", false);
                    out.addProperty("error", "snapshot");
                    String what = call.op.equals("agent") ? "relay.agent" : "relay.browse";
                    if (call.op.equals("browse")) {
                        // In the app's activity log, as the skip it is (a refusal nobody saw read as a failed fetch).
                        env.snapshotSkip(call.appId, browseUrl(call.message));
                    }
                    out.addProperty("message", what + " does not run in a snapshot (a bot's offscreen look at the app)");
                    out.addProperty("detail", what + " does not run in a snapshot");
                    call.answer(out, null, null);
                    return;
                }
                if (inner != null) inner.request(call);
            }
        };
    }

    /** The URL a relay.browse call asks for (its request's {@code url}), or null. */
    static String browseUrl(JsonObject message) {
        JsonObject request = message != null && message.has("request") && message.get("request").isJsonObject() ? message.getAsJsonObject("request") : message;
        return request != null ? Util.str(request, "url") : null;
    }

    static boolean refusedInSnapshot(String op, JsonObject message) {
        if (op.startsWith("browse")) return true;
        if (!op.equals("agent")) return false;
        JsonObject request = message != null && message.has("request") && message.get("request").isJsonObject() ? message.getAsJsonObject("request") : null;
        String inner = request != null ? Util.str(request, "op") : null;
        // App tasks: a snapshot may read them, never start, cancel or open one.
        return !"status".equals(inner) && !"tools".equals(inner) && !"task_status".equals(inner)
                && !"task_list".equals(inner) && !"task_policy".equals(inner);
    }

    /** One widget for a bot: a fresh page (never the tile's) in the window-sized back holder, waited ready and settled. Not on main. */
    public Shot snapshotWidget(final String app, final AppManifest.Widget spec, final AppManifest.Size size, final WidgetTheme theme, long timeoutMs) {
        return snapshotWidget(app, spec, size, theme, timeoutMs, null);
    }

    /** {@link #snapshotWidget} with {@code relay.widget.relevance} set to {@code relevance} (a face, a verdict at a time). */
    public Shot snapshotWidget(final String app, final AppManifest.Widget spec, final AppManifest.Size size, final WidgetTheme theme, long timeoutMs,
                               final JsonObject relevance) {
        return snapshotWidget(app, spec, size, theme, timeoutMs, relevance, 0);
    }

    /**
     * {@link #snapshotWidget} with the snapshot's {@code browse: true} ({@code browseWaitMs} > 0): relay.browse runs in
     * the page and the capture waits for its helper calls, at most {@code browseWaitMs}.
     */
    public Shot snapshotWidget(final String app, final AppManifest.Widget spec, final AppManifest.Size size, final WidgetTheme theme, long timeoutMs,
                               final JsonObject relevance, final long browseWaitMs) {
        final SnapshotCalls calls = browseWaitMs > 0 ? new SnapshotCalls() : null;
        if (Looper.myLooper() != Looper.getMainLooper()) awaitRenderSlot(Math.max(1_000, timeoutMs));
        long started = SystemClock.elapsedRealtime();
        final int[] px = env.glassSize(size);
        final float density = env.context().getResources().getDisplayMetrics().density;
        final JsonObject report = new JsonObject();
        report.addProperty("id", spec.id);
        report.addProperty("name", spec.name);
        report.addProperty("size", size.wire);
        report.addProperty("theme", theme.dark ? "dark" : "light");
        report.addProperty("rendered_by", "offscreen");
        final AppRouter.Source source = env.source(app);
        if (source == null || source.headSnapshot(app) == null) {
            report.addProperty("rendered", false);
            report.addProperty("reason", "the app's version is not on the device");
            return new Shot(null, Math.round(px[0] / density), Math.round(px[1] / density), report);
        }
        final java.util.concurrent.atomic.AtomicReference<WidgetReports.Ready> readyRef = new java.util.concurrent.atomic.AtomicReference<WidgetReports.Ready>();
        final java.util.concurrent.atomic.AtomicBoolean abandoned = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<AppWebPage> made = new java.util.concurrent.atomic.AtomicReference<AppWebPage>();
        final AppWebPage page = onMain(new Callable<AppWebPage>() {
            @Override
            public AppWebPage call() {
                FrameLayout h = backHolder();
                if (h == null || abandoned.get()) return null;
                AppWebPage p = AppWebPage.createWidget(env.context(), app, env.account(), source, spec, size, theme, null, new AppWebPage.WidgetListener() {
                    @Override
                    public void onReady(WidgetReports.Ready r) {
                        WidgetReports.Ready had = readyRef.get();
                        if (had == null || "signal".equals(r.how)) readyRef.set(r);
                    }

                    @Override
                    public void onOpen(String path) {
                    }

                    @Override
                    public void onUsed() {
                    }
                });
                p.setNativeHandler(snapshotHandler(relevance, calls));
                p.sandboxStorage();
                blockFocus(p.webView());
                h.addView(p.webView(), new FrameLayout.LayoutParams(px[0], px[1]));
                made.set(p);
                p.load();
                return p;
            }
        }, null, 5_000);
        if (page == null) {
            abandoned.set(true);
            destroyLater(made);
            report.addProperty("rendered", false);
            report.addProperty("reason", "no window to render in (Relay is not in front)");
            return new Shot(null, Math.round(px[0] / density), Math.round(px[1] / density), report);
        }
        Bitmap image = null;
        AppWebPage.LoadReport load = null;
        final String[] pinned = {null};
        try {
            load = page.waitForLoad(null, timeoutMs);
            long end = started + timeoutMs;
            while (SystemClock.elapsedRealtime() < end) {
                WidgetReports.Ready r = readyRef.get();
                if (r != null && ("signal".equals(r.how) || SystemClock.elapsedRealtime() - started > 1_500)) break;
                sleep(40);
            }
            if (calls != null) {
                report.addProperty("browse_wait_ms", calls.await(browseWaitMs, 800));
                report.addProperty("native_calls", calls.made);
                report.addProperty("native_in_flight", calls.inFlight.get());
            }
            sleep(150);
            image = onMain(new Callable<Bitmap>() {
                @Override
                public Bitmap call() {
                    pinned[0] = page.pinnedVersion();
                    return draw(page.webView(), px[0], px[1]);
                }
            }, null, 5_000);
        } finally {
            destroyLater(made);
        }
        final WidgetReports.Ready[] ready = {readyRef.get()};
        if (load != null) report.addProperty("load_ms", load.durationMs());
        String[] lines = page.consoleLines();
        JsonArray errors = new JsonArray(), console = new JsonArray();
        for (String l : lines) if (l.startsWith("error:") || l.startsWith("uncaught:") || l.startsWith("unhandledrejection:")) errors.add(l);
        for (int i = Math.max(0, lines.length - 12); i < lines.length; i++) console.add(lines[i]);
        report.add("errors", errors);
        report.add("console", console);
        WidgetReports.Ready r = ready[0];
        if (r != null) {
            report.addProperty("rendered", image != null);
            report.addProperty("ready", r.how);
            report.addProperty("ready_ms", r.ms);
            report.add("overflow", r.overflow());
            report.addProperty("background", WidgetReports.background(r.background, r.htmlBackground));
        } else {
            report.addProperty("rendered", image != null);
            report.addProperty("ready", "timeout");
            report.addProperty("reason", load == null ? "the page did not load within " + timeoutMs + " ms" : "never ready within " + timeoutMs + " ms");
        }
        if (image != null && looksBlank(image)) report.addProperty("blank", true);
        report.addProperty("total_ms", SystemClock.elapsedRealtime() - started);
        note("snapshot " + app + "/" + spec.id + "@" + size.wire + " " + (theme.dark ? "dark" : "light") + ": " + (r != null ? r.how : "timeout"));
        return new Shot(image, Math.round(px[0] / density), Math.round(px[1] / density), report, pinned[0]);
    }

    // MARK: Live Hub cards (docs relay-hub-live.md §2, §4, §5)

    /** Where a tile's {@code relay.widget.card(...)} goes (the account's Hub). Main thread. */
    public interface CardSink {
        void tileCard(String app, String widget, JsonObject fields, Long at);
    }

    private volatile CardSink cardSink;

    public void setCardSink(CardSink sink) {
        cardSink = sink;
    }

    /**
     * A tile's (or another surface's) page: card() goes to the Hub while the page is on screen, a free update that never
     * starts a run; needsPerson() from a tile changes nothing (only a run says a card needs the person).
     */
    private AppWebPage.CardListener tileCards(final WidgetKey key, final AppWebPage page, final Entry e) {
        return new AppWebPage.CardListener() {
            @Override
            public void onCard(JsonObject fields, Long at, long calledAt) {
                CardSink sink = cardSink;
                boolean shown = e != null ? e.page == page && isOnScreen(e) : page.webView().isShown();
                if (sink == null || !shown) return;
                count("tileCard");
                sink.tileCard(key.app, key.widget, fields, at);
            }

            @Override
            public void onNeedsPerson(String blocker, String url) {
            }
        };
    }

    /**
     * A card run's result: what the page said ({@code card()} / {@code needsPerson()}) and how its helpers answered, for
     * {@link HubLive#outcome}; {@link #failure} when the run did not get that far ({@code no_app_version},
     * {@code no_window}: nothing to judge) or its script failed with nothing said ({@code script_error: …}).
     */
    public static final class CardRun {
        public final HubLive.Run run = new HubLive.Run();
        public final JsonObject report = new JsonObject();
        public volatile String failure;
        /** A browse showed the page to the person (the person's run). */
        public volatile boolean personShown;
    }

    /**
     * A live card's run (relay-hub-live.md §4; iOS {@code RelayHubLiveRunner}): a fresh page of the widget in the back
     * holder (as {@link #snapshotWidget}), never shown and no picture taken, with the {@code card} handler; it ends when
     * the page has called card() / needsPerson() and its helper calls have been quiet for {@link HubLive#QUIET_MS}, or at
     * {@code budgetMs}. {@code person}: the person's tap on a needs-you card (relay.browse forced interactive, so Relay
     * shows the page with its bar; the budget grows by the browse's person timeout). Foreground only: it needs the
     * Activity's window. Blocks; not on main.
     */
    public CardRun runCard(final String app, final AppManifest.Widget spec, final AppManifest.Size size, final long budgetMs, final boolean person) {
        final CardRun out = new CardRun();
        if (Looper.myLooper() != Looper.getMainLooper()) awaitRenderSlot(5_000);
        final long started = SystemClock.elapsedRealtime();
        final java.util.concurrent.atomic.AtomicLong deadline = new java.util.concurrent.atomic.AtomicLong(started + budgetMs);
        final int[] px = env.glassSize(size);
        out.report.addProperty("id", spec.id);
        out.report.addProperty("size", size.wire);
        out.report.addProperty("person", person);
        final AppRouter.Source source = env.source(app);
        if (source == null || source.headSnapshot(app) == null) {
            out.failure = "no_app_version";
            return out;
        }
        final SnapshotCalls calls = new SnapshotCalls();
        final long[] spokeAt = {0};
        final java.util.concurrent.atomic.AtomicBoolean abandoned = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<AppWebPage> made = new java.util.concurrent.atomic.AtomicReference<AppWebPage>();
        final WidgetTheme t = theme;
        final AppWebPage page = onMain(new Callable<AppWebPage>() {
            @Override
            public AppWebPage call() {
                FrameLayout h = backHolder();
                if (h == null || abandoned.get()) return null;
                AppWebPage p = AppWebPage.createWidget(env.context(), app, env.account(), source, spec, size, t, null, new AppWebPage.WidgetListener() {
                    @Override
                    public void onReady(WidgetReports.Ready r) {
                    }

                    @Override
                    public void onOpen(String path) {
                    }

                    @Override
                    public void onUsed() {
                    }
                });
                p.setCardListener(new AppWebPage.CardListener() {
                    @Override
                    public void onCard(JsonObject fields, Long at, long calledAt) {
                        out.run.card(new HubLive.Card(fields.deepCopy(), calledAt, at));
                        spokeAt[0] = SystemClock.elapsedRealtime();
                    }

                    @Override
                    public void onNeedsPerson(String blocker, String url) {
                        out.run.needs(new HubLive.Needs(blocker, url));
                        spokeAt[0] = SystemClock.elapsedRealtime();
                    }
                });
                p.setNativeHandler(cardHandler(out, calls, deadline, person));
                blockFocus(p.webView());
                h.addView(p.webView(), new FrameLayout.LayoutParams(px[0], px[1]));
                made.set(p);
                p.load();
                return p;
            }
        }, null, 5_000);
        if (page == null) {
            abandoned.set(true);
            destroyLater(made);
            out.failure = "no_window";
            return out;
        }
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    // The runner was stopped (the account went): nothing ran to judge.
                    out.failure = "interrupted";
                    break;
                }
                long now = SystemClock.elapsedRealtime();
                if (now >= deadline.get()) {
                    out.run.setTimedOut(true);
                    break;
                }
                // Done once the page said so, or a browse needed the person (that decides the outcome), and the
                // helpers are quiet.
                if ((out.run.spoke() || out.run.helperNeedsPerson()) && calls.inFlight.get() == 0
                        && now - Math.max(calls.lastDone, spokeAt[0]) >= HubLive.QUIET_MS) break;
                sleep(50);
            }
        } finally {
            destroyLater(made);
        }
        String[] lines = page.consoleLines();
        JsonArray errors = new JsonArray();
        for (String l : lines) if (l.startsWith("uncaught:") || l.startsWith("unhandledrejection:")) errors.add(l);
        out.report.add("errors", errors);
        out.report.addProperty("native_calls", calls.made);
        out.report.addProperty("timed_out", out.run.timedOut());
        out.report.addProperty("total_ms", SystemClock.elapsedRealtime() - started);
        if (!out.run.spoke() && out.run.helperCount() == 0 && errors.size() > 0) {
            out.failure = "script_error: " + org.relaychat.agent.helpers.ActivityLog.clip(errors.get(0).getAsString(), 160);
        }
        count("cardRuns");
        note("card run " + app + "/" + spec.id + (person ? " (person)" : "") + ": " + (out.failure != null ? out.failure
                : (out.run.spoke() ? "spoke" : "silent") + ", " + calls.made + " helper calls" + (out.run.timedOut() ? ", budget" : "")));
        return out;
    }

    /**
     * The native helpers in a card run (relay-hub-live.md §4): as a snapshot's (relay.agent refused but its reads,
     * relevance writes sandboxed), with origin {@code card}: relay.fetch runs, relay.browse runs forced
     * {@code interactive: false} (true in the person's run), never shown unasked, never kept, its timeout clamped to
     * what is left of the run (so a site check is classified needs_person before the run ends); every helper answer is
     * read for the outcome (code, blockers, URL).
     */
    AppWebPage.NativeHandler cardHandler(final CardRun out, final SnapshotCalls calls, final java.util.concurrent.atomic.AtomicLong deadline, final boolean person) {
        final AppWebPage.NativeHandler inner = env.nativeHandler();
        return new AppWebPage.NativeHandler() {
            @Override
            public void request(AppWebPage.NativeCall call) {
                call.setOrigin(org.relaychat.agent.helpers.NativeHelpers.ORIGIN_CARD);
                if (call.op.equals("fetch") || call.op.equals("browse")) {
                    final JsonObject request = call.message != null && call.message.has("request") && call.message.get("request").isJsonObject()
                            ? call.message.getAsJsonObject("request") : null;
                    final String asked = request != null ? Util.str(request, "url") : null;
                    if (call.op.equals("browse") && request != null) {
                        request.addProperty("interactive", person);
                        request.addProperty("show", false);
                        request.remove("keep");
                        long requested = (long) Util.num(request, "timeout", org.relaychat.agent.helpers.BrowseRequest.DEFAULT_TIMEOUT_MS);
                        if (person) {
                            // The person's turn may take its whole personTimeout: the run waits for it.
                            long personMs = (long) Util.num(request, "personTimeout", org.relaychat.agent.helpers.BrowseRequest.DEFAULT_PERSON_MS);
                            personMs = Math.max(org.relaychat.agent.helpers.BrowseRequest.MIN_PERSON_MS, Math.min(org.relaychat.agent.helpers.BrowseRequest.MAX_PERSON_MS, personMs));
                            final long until = SystemClock.elapsedRealtime() + requested + personMs + 2_000;
                            long d;
                            while ((d = deadline.get()) < until && !deadline.compareAndSet(d, until)) {
                                // another browse moved it meanwhile: try again
                            }
                        } else {
                            // Its answer must come back before the run ends: a check counted at its timeout is needs_person.
                            long left = deadline.get() - SystemClock.elapsedRealtime() - 1_500;
                            request.addProperty("timeout", Math.max(org.relaychat.agent.helpers.BrowseRequest.MIN_TIMEOUT_MS, Math.min(requested, left)));
                        }
                    }
                    calls.inFlight.incrementAndGet();
                    calls.made++;
                    calls.lastDone = SystemClock.elapsedRealtime();
                    final String kind = call.op;
                    call.setAnswerObserver(new AppWebPage.NativeCall.AnswerObserver() {
                        @Override
                        public void answered(AppWebPage.NativeCall c, JsonObject head) {
                            out.run.helper(helperOf(kind, head, asked));
                            if ("browse".equals(kind) && head != null && head.has("person") && !"not_shown".equals(Util.str(head, "person"))) out.personShown = true;
                        }
                    });
                    call.onAnswered(new Runnable() {
                        @Override
                        public void run() {
                            calls.lastDone = SystemClock.elapsedRealtime();
                            calls.inFlight.decrementAndGet();
                        }
                    });
                }
                if (call.op.startsWith("background.")) {
                    // relay.background.status / eval on an open tab (relay-background-tabs.md §4; origin card: the rest
                    // is refused by BackgroundTabs.refusedFor). Counted as a helper in flight, as on iOS, so the run
                    // does not end under it; an eval in a background check ends with the run.
                    if (!person && call.op.equals("background.eval") && call.message != null && call.message.has("request")
                            && call.message.get("request").isJsonObject()) {
                        JsonObject request = call.message.getAsJsonObject("request");
                        long requested = (long) Util.num(request, "timeout", org.relaychat.agent.helpers.BrowseRequest.DEFAULT_TIMEOUT_MS);
                        long left = deadline.get() - SystemClock.elapsedRealtime() - 1_500;
                        request.addProperty("timeout", Math.max(org.relaychat.agent.helpers.BrowseRequest.MIN_TIMEOUT_MS, Math.min(requested, left)));
                    }
                    calls.inFlight.incrementAndGet();
                    calls.lastDone = SystemClock.elapsedRealtime();
                    call.onAnswered(new Runnable() {
                        @Override
                        public void run() {
                            calls.lastDone = SystemClock.elapsedRealtime();
                            calls.inFlight.decrementAndGet();
                        }
                    });
                }
                if (call.op.equals("relevance")) {
                    JsonObject request = call.message != null && call.message.has("request") && call.message.get("request").isJsonObject()
                            ? call.message.getAsJsonObject("request") : new JsonObject();
                    String op = Util.str(request, "op");
                    if (!"widget.relevance".equals(op) && !"state.get".equals(op) && !"state.all".equals(op)) {
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", true);
                        o.add("value", com.google.gson.JsonNull.INSTANCE);
                        call.answer(o, null, null); // nothing a card run does is written
                        return;
                    }
                }
                if (call.op.equals("agent") && refusedInSnapshot(call.op, call.message)) {
                    JsonObject o = new JsonObject();
                    o.addProperty("ok", false);
                    o.addProperty("error", "snapshot");
                    o.addProperty("message", "relay.agent does not run in a card run (a live Hub card's offscreen check)");
                    o.addProperty("detail", "relay.agent does not run in a card run");
                    call.answer(o, null, null);
                    return;
                }
                if (inner != null) inner.request(call);
            }
        };
    }

    /**
     * A helper's answer as the outcome reads it: a fetch is ok for a 2xx/3xx status, {@code http_<status>} otherwise; a
     * browse is ok or its error ({@code needs_person} with its blockers and URL, else the URL it was asked for).
     */
    static HubLive.Helper helperOf(String kind, JsonObject head, String asked) {
        if (head == null) return new HubLive.Helper(kind, "error", null, asked);
        String code;
        if (Util.bool(head, "ok", false)) {
            int status = (int) Util.num(head, "status", 200);
            code = "fetch".equals(kind) && (status < 200 || status > 399) ? "http_" + status : HubLive.OK;
        } else {
            code = Util.str(head, "error");
            if (code == null) code = "error";
        }
        List<String> blockers = new ArrayList<String>();
        if (head.has("blockers") && head.get("blockers").isJsonArray()) {
            for (com.google.gson.JsonElement b : head.getAsJsonArray("blockers")) if (b.isJsonPrimitive()) blockers.add(b.getAsString());
        }
        String url = Util.str(head, "url");
        return new HubLive.Helper(kind, code, blockers, url != null && !url.isEmpty() ? url : asked);
    }

    /**
     * A card run executed the widget's code at the app's origin (its storage may be fresh now): its tiles refresh, or
     * render live the next time they show, instead of keeping the old picture (relay-hub-live.md §5). Main thread.
     */
    public void widgetStorageChanged(String app, String widget) {
        boolean any = false;
        for (Entry e : entries.values()) {
            if (!e.key.app.equals(app) || !e.key.widget.equals(widget)) continue;
            any = true;
            if (e.page != null && e.ready != null) {
                refresh(e);
            } else {
                e.landed = false;
                e.stale = true;
            }
        }
        if (any) applyWindow();
    }

    /** The app's page for a bot: a fresh page (never the person's open app) at the back holder's size. Not on main. */
    public Shot snapshotPage(final String app, final String path, final boolean dark, final boolean full, long timeoutMs) {
        return snapshotPage(app, path, dark, full, timeoutMs, 0);
    }

    /** {@link #snapshotPage} with the snapshot's {@code browse: true} ({@code browseWaitMs} > 0, as {@link #snapshotWidget}). */
    public Shot snapshotPage(final String app, final String path, final boolean dark, final boolean full, long timeoutMs, final long browseWaitMs) {
        final SnapshotCalls calls = browseWaitMs > 0 ? new SnapshotCalls() : null;
        long started = SystemClock.elapsedRealtime();
        final float density = env.context().getResources().getDisplayMetrics().density;
        final JsonObject report = new JsonObject();
        report.addProperty("theme", dark ? "dark" : "light");
        report.addProperty("path", path);
        report.addProperty("rendered_by", "offscreen");
        final AppRouter.Source source = env.source(app);
        if (source == null || source.headSnapshot(app) == null) {
            report.addProperty("rendered", false);
            report.addProperty("reason", "the app's version is not on the device");
            return new Shot(null, 0, 0, report);
        }
        final int[] size = new int[2];
        final java.util.concurrent.atomic.AtomicBoolean abandoned = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<AppWebPage> made = new java.util.concurrent.atomic.AtomicReference<AppWebPage>();
        final AppWebPage page = onMain(new Callable<AppWebPage>() {
            @Override
            public AppWebPage call() {
                FrameLayout h = backHolder();
                ViewGroup host = env.hostView();
                if (h == null || host == null || abandoned.get()) return null;
                size[0] = Math.max(1, host.getWidth());
                size[1] = Math.max(1, host.getHeight());
                AppWebPage p = AppWebPage.create(env.context(), app, env.account(), source, dark, AppWebPage.Purpose.SHOW, null);
                p.setNativeHandler(snapshotHandler(null, calls));
                p.sandboxStorage();
                p.setStartPath(path);
                blockFocus(p.webView());
                h.addView(p.webView(), new FrameLayout.LayoutParams(size[0], size[1]));
                made.set(p);
                p.load();
                return p;
            }
        }, null, 5_000);
        if (page == null) {
            abandoned.set(true);
            destroyLater(made);
            report.addProperty("rendered", false);
            report.addProperty("reason", "no window to render in (Relay is not in front)");
            return new Shot(null, 0, 0, report);
        }
        try {
            return pageShot(page, report, size, density, dark, full, timeoutMs, started, calls, browseWaitMs);
        } finally {
            destroyLater(made);
        }
    }

    private Shot pageShot(final AppWebPage page, JsonObject report, final int[] size, float density, boolean dark, boolean full, long timeoutMs, long started,
                          SnapshotCalls calls, long browseWaitMs) {
        AppWebPage.LoadReport load = page.waitForLoad(null, timeoutMs);
        sleep(600);
        if (calls != null) {
            report.addProperty("browse_wait_ms", calls.await(browseWaitMs, 800));
            report.addProperty("native_calls", calls.made);
            report.addProperty("native_in_flight", calls.inFlight.get());
            sleep(300);
        }
        final String[] info = {null};
        onMain(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                page.webView().evaluateJavascript("(function(){var b=document.body;return JSON.stringify({title:document.title||'',text:(b?b.innerText:'').slice(0,4000),height:Math.max(document.documentElement.scrollHeight,b?b.scrollHeight:0)})})()", new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        info[0] = value;
                    }
                });
                return true;
            }
        }, false, 2_000);
        long until = SystemClock.elapsedRealtime() + 2_000;
        while (info[0] == null && SystemClock.elapsedRealtime() < until) sleep(30);
        JsonObject parsed = new JsonObject();
        try {
            String json = info[0] != null ? com.google.gson.JsonParser.parseString(info[0]).getAsString() : "{}";
            parsed = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException ignore) {
            // no info: the picture still says it
        }
        int contentCss = parsed.has("height") ? parsed.get("height").getAsInt() : 0;
        final int shotHeight = full && contentCss * density > size[1] ? Math.min(Math.round(contentCss * density), Math.round(2400 * density)) : size[1];
        if (shotHeight != size[1]) {
            onMain(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    page.webView().setLayoutParams(new FrameLayout.LayoutParams(size[0], shotHeight));
                    return true;
                }
            }, false, 2_000);
            sleep(300);
            report.addProperty("truncated", contentCss > 2400);
        }
        Bitmap image = onMain(new Callable<Bitmap>() {
            @Override
            public Bitmap call() {
                return draw(page.webView(), size[0], shotHeight);
            }
        }, null, 5_000);
        report.addProperty("rendered", image != null);
        if (load != null) report.addProperty("load_ms", load.durationMs());
        else report.addProperty("reason", "the page did not finish loading within " + timeoutMs + " ms");
        report.addProperty("title", parsed.has("title") ? parsed.get("title").getAsString() : "");
        report.addProperty("text", parsed.has("text") ? parsed.get("text").getAsString() : "");
        report.addProperty("content_height", contentCss);
        report.addProperty("full_page", full);
        String[] lines = page.consoleLines();
        JsonArray errors = new JsonArray(), console = new JsonArray();
        for (String l : lines) if (l.startsWith("error:") || l.startsWith("uncaught:") || l.startsWith("unhandledrejection:")) errors.add(l);
        for (int i = Math.max(0, lines.length - 12); i < lines.length; i++) console.add(lines[i]);
        report.add("errors", errors);
        report.add("console", console);
        if (image != null && looksBlank(image)) report.addProperty("blank", true);
        report.addProperty("total_ms", SystemClock.elapsedRealtime() - started);
        return new Shot(image, Math.round(size[0] / density), Math.round(shotHeight / density), report);
    }

    /** A snapshot page never takes focus: a page that focuses an input on load must not take the person's keys. */
    private static void blockFocus(WebView w) {
        w.setFocusable(false);
        w.setFocusableInTouchMode(false);
        if (w instanceof ViewGroup) ((ViewGroup) w).setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
    }

    /** Destroys a snapshot page on main (also one made after its caller gave up waiting); destroy is idempotent. */
    private static void destroyLater(final java.util.concurrent.atomic.AtomicReference<AppWebPage> made) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                AppWebPage p = made.get();
                if (p == null) {
                    // Made after this ran (the create step was still queued): try once more shortly.
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            AppWebPage late = made.getAndSet(null);
                            if (late != null) late.destroy();
                        }
                    }, 2_000);
                    return;
                }
                made.set(null);
                p.destroy();
            }
        });
    }

    /** One flat colour (all transparent included): nothing was painted, or only a background. */
    static boolean looksBlank(Bitmap image) {
        Bitmap small = Bitmap.createScaledBitmap(image, 24, 24, true);
        int[] low = {255, 255, 255, 255}, high = {0, 0, 0, 0};
        for (int y = 0; y < 24; y++) {
            for (int x = 0; x < 24; x++) {
                int c = small.getPixel(x, y);
                int[] v = {Color.alpha(c), Color.red(c), Color.green(c), Color.blue(c)};
                for (int i = 0; i < 4; i++) {
                    low[i] = Math.min(low[i], v[i]);
                    high[i] = Math.max(high[i], v[i]);
                }
            }
        }
        for (int i = 0; i < 4; i++) if (high[i] - low[i] > 6) return false;
        return true;
    }

    /**
     * The sheet (iOS {@code RelaySnapshotSheet.compose}): a column per theme over Relay-like backdrops, each picture on
     * its card (glass for widgets, a phone outline for pages) with its label; PNG, the long edge at most maxPx.
     */
    public byte[] composeSheet(List<List<Shot>> columns, boolean[] darks, boolean pages, int maxPx, int[] outSize) {
        final float density = env.context().getResources().getDisplayMetrics().density;
        float pad = 16, title = 26, label = 24;
        float width = 0, height = 0;
        for (List<Shot> col : columns) {
            float w = 0, h = pad + title;
            for (Shot s : col) {
                w = Math.max(w, s.widthDp);
                h += s.heightDp + label + pad / 2;
            }
            width += w + pad * 2;
            height = Math.max(height, h + pad / 2);
        }
        float scale = Math.min(density, maxPx / Math.max(1f, Math.max(width, height)));
        Bitmap sheet = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(sheet);
        c.scale(scale, scale);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        float left = 0;
        for (int col = 0; col < columns.size(); col++) {
            boolean dark = darks[col];
            float colWidth = 0;
            for (Shot s : columns.get(col)) colWidth = Math.max(colWidth, s.widthDp);
            colWidth += pad * 2;
            int[] colors = dark ? new int[]{0xFF1A1F38, 0xFF33193D} : new int[]{0xFFDBEBFF, 0xFFFAE0ED};
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF000000);
            p.setShader(new LinearGradient(left, 0, left + colWidth, height, colors[0], colors[1], Shader.TileMode.CLAMP));
            c.drawRect(left, 0, left + colWidth, height, p);
            p.setShader(null);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextSize(13);
            text.setColor(dark ? 0xFFE0E0E0 : 0xFF262626);
            c.drawText(dark ? "Dark" : "Light", left + pad, 19, text);
            float y = pad + title - 8;
            for (Shot s : columns.get(col)) {
                RectF frame = new RectF(left + pad, y, left + pad + s.widthDp, y + s.heightDp);
                float radius = pages ? 18 : ("s".equals(Util.str(s.report, "size")) ? 22 : 24);
                if (!pages) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(dark ? 0x1AFFFFFF : 0x8CFFFFFF);
                    c.drawRoundRect(frame, radius, radius, p);
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(0.5f);
                p.setColor(dark ? 0x2EFFFFFF : 0x40000000);
                c.drawRoundRect(frame, radius, radius, p);
                p.setStyle(Paint.Style.FILL);
                if (s.image != null) {
                    c.save();
                    android.graphics.Path clip = new android.graphics.Path();
                    clip.addRoundRect(frame, radius, radius, android.graphics.Path.Direction.CW);
                    c.clipPath(clip);
                    c.drawBitmap(s.image, null, frame, null);
                    c.restore();
                }
                text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                text.setTextSize(12);
                text.setColor(dark ? 0xFFD9D9D9 : 0xFF333333);
                String name = pages ? Util.str(s.report, "path") : Util.str(s.report, "name") + " · " + String.valueOf(Util.str(s.report, "size")).toUpperCase(Locale.ROOT);
                c.drawText(name != null ? name : "", frame.left, frame.bottom + 17, text);
                y += s.heightDp + label + pad / 2;
            }
            left += colWidth;
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        sheet.compress(Bitmap.CompressFormat.PNG, 100, png);
        if (outSize != null) {
            outSize[0] = sheet.getWidth();
            outSize[1] = sheet.getHeight();
        }
        return png.toByteArray();
    }

    // MARK: Debug

    /** {@link #liveState}'s answer: the tiles, and one JPEG of the first (or null). */
    public static final class LiveState {
        public final JsonArray tiles = new JsonArray();
        public byte[] jpeg;
    }

    /**
     * What the person sees of {@code app}'s tiles now, for its bot ({@code app_log … live: true}; iOS
     * {@code RelayWidgetHost.liveState}): on screen, live or a picture (and how old), the live page's rendered text,
     * errors and console. Only the app's own tiles, never the rest of the screen; nothing runs or reloads to answer.
     * {@code picture}: a JPEG of the first tile (the live page drawn, or the picture the tile shows). Not on main.
     */
    public LiveState liveState(final String app, final boolean picture) {
        final LiveState out = new LiveState();
        final java.util.concurrent.atomic.AtomicReferenceArray<String>[] textsRef = new java.util.concurrent.atomic.AtomicReferenceArray[1];
        // Built on main into its own objects and handed over whole (a timed-out onMain leaves `out` untouched); the
        // texts come back into an array the lane thread reads once (review: Gson objects are not thread-safe).
        final Object[] built = onMain(new Callable<Object[]>() {
            @Override
            public Object[] call() {
                final List<Entry> mine = new ArrayList<Entry>();
                for (Entry e : entries.values()) if (e.key.app.equals(app)) mine.add(e);
                Collections.sort(mine, new Comparator<Entry>() {
                    @Override
                    public int compare(Entry a, Entry b) {
                        boolean aOn = a.tile != null && a.tile.isAttachedToWindow(), bOn = b.tile != null && b.tile.isAttachedToWindow();
                        return aOn != bOn ? (aOn ? -1 : 1) : a.key.toString().compareTo(b.key.toString());
                    }
                });
                final JsonArray tiles = new JsonArray();
                final java.util.concurrent.atomic.AtomicReferenceArray<String> texts = new java.util.concurrent.atomic.AtomicReferenceArray<String>(mine.size());
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(mine.size());
                byte[] jpeg = null;
                long now = System.currentTimeMillis();
                for (int index = 0; index < mine.size(); index++) {
                    Entry e = mine.get(index);
                    final JsonObject item = new JsonObject();
                    boolean onScreen = e.tile != null && e.tile.isAttachedToWindow();
                    boolean live = e.page != null && e.ready != null && onScreen && e.tile.liveShown();
                    item.addProperty("widget", e.key.widget);
                    item.addProperty("size", e.key.size.wire);
                    item.addProperty("on_screen", onScreen);
                    item.addProperty("shows", live ? "live" : (e.snapshot != null ? "picture" : "nothing"));
                    if (e.snapshotMeta != null) {
                        item.addProperty("picture_taken_ago_s", Math.max(0, (now - e.snapshotMeta.takenAt) / 1000));
                        item.addProperty("picture_version", e.snapshotMeta.version);
                    }
                    if (e.stale) item.addProperty("picture_stale", true);
                    if (picture && jpeg == null) {
                        Bitmap image = null;
                        android.view.View v = live ? e.page.webView() : null;
                        int w = v != null ? v.getWidth() : (e.snapshot != null ? e.snapshot.getWidth() : 0);
                        int h = v != null ? v.getHeight() : (e.snapshot != null ? e.snapshot.getHeight() : 0);
                        if (w > 0 && h > 0) {
                            // Over the tab's glass tone: a JPEG of the transparent tile would turn its background black.
                            image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                            android.graphics.Canvas canvas = new android.graphics.Canvas(image);
                            canvas.drawColor(theme.dark ? 0xFF1F1F1F : 0xFFF0F0F0);
                            if (v != null) v.draw(canvas);
                            else canvas.drawBitmap(e.snapshot, 0, 0, null);
                        }
                        if (image != null) {
                            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                            image.compress(Bitmap.CompressFormat.JPEG, 80, buffer);
                            jpeg = buffer.toByteArray();
                            item.addProperty("picture", live ? "the live page" : "the picture the tile shows");
                        }
                    }
                    tiles.add(item);
                    if (e.page == null) {
                        item.addProperty("page", "none (the tile shows its last picture; its code is not running)");
                        latch.countDown();
                        continue;
                    }
                    item.addProperty("version", e.page.pinnedVersion() != null ? e.page.pinnedVersion() : "");
                    item.addProperty("ready", e.ready != null ? e.ready.how : "not ready");
                    JsonArray console = new JsonArray(), errors = new JsonArray();
                    String[] lines = e.page.consoleLines();
                    for (int i = Math.max(0, lines.length - 12); i < lines.length; i++) console.add(lines[i]);
                    List<String> errorLines = new ArrayList<String>();
                    for (String line : lines) if (line != null && line.toLowerCase(java.util.Locale.ROOT).contains("error")) errorLines.add(line);
                    for (int i = Math.max(0, errorLines.size() - 10); i < errorLines.size(); i++) errors.add(errorLines.get(i));
                    item.add("console", console);
                    item.add("errors", errors);
                    if (e.ready == null) {
                        latch.countDown();
                        continue;
                    }
                    final int slot = index;
                    e.page.webView().evaluateJavascript("(document.body && document.body.innerText) || ''", new android.webkit.ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            try {
                                String text = value != null ? com.google.gson.JsonParser.parseString(value).getAsString() : "";
                                texts.set(slot, text.length() > 2000 ? text.substring(0, 2000) : text);
                            } catch (RuntimeException ignored) {
                            }
                            latch.countDown();
                        }
                    });
                }
                return new Object[] {tiles, texts, latch, jpeg};
            }
        }, null, 5_000);
        if (built == null) return out;
        JsonArray tiles = (JsonArray) built[0];
        java.util.concurrent.atomic.AtomicReferenceArray<String> texts = (java.util.concurrent.atomic.AtomicReferenceArray<String>) built[1];
        try {
            ((java.util.concurrent.CountDownLatch) built[2]).await(2_000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        for (int i = 0; i < tiles.size(); i++) {
            JsonObject item = tiles.get(i).getAsJsonObject().deepCopy();
            String text = texts.get(i);
            if (text != null) item.addProperty("text", text);
            out.tiles.add(item);
        }
        out.jpeg = (byte[]) built[3];
        return out;
    }

    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("policy", policy.wire);
        o.addProperty("theme", theme.name());
        o.addProperty("tabVisible", tabVisible);
        o.addProperty("pagesAway", pagesAway);
        o.addProperty("scrolling", scrolling);
        o.addProperty("morphing", morphing);
        int inWindow = 0;
        for (Entry e : entries.values()) if (e.tile != null && e.tile.isAttachedToWindow()) inWindow++;
        o.addProperty("tilesInWindow", inWindow);
        JsonArray w = new JsonArray();
        for (WidgetKey k : window) w.add(k.toString());
        o.add("window", w);
        List<String> live = new ArrayList<String>(), lru = new ArrayList<String>();
        for (Entry e : entries.values()) {
            if (e.page == null) continue;
            (window.contains(e.key) ? live : lru).add(e.key.toString());
        }
        Collections.sort(live);
        Collections.sort(lru);
        JsonArray l = new JsonArray();
        for (String s : live) l.add(s);
        o.add("live", l);
        JsonArray r = new JsonArray();
        for (String s : lru) r.add(s);
        o.add("lru", r);
        JsonArray list = new JsonArray();
        List<Entry> sorted = new ArrayList<Entry>(entries.values());
        Collections.sort(sorted, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return a.key.toString().compareTo(b.key.toString());
            }
        });
        for (Entry e : sorted) {
            JsonObject item = new JsonObject();
            item.addProperty("key", e.key.toString());
            item.addProperty("live", e.page != null);
            item.addProperty("ready", e.ready != null ? e.ready.how : "");
            item.addProperty("readyMs", e.ready != null ? e.ready.ms : -1);
            item.addProperty("version", e.page != null && e.page.pinnedVersion() != null ? e.page.pinnedVersion() : "");
            item.addProperty("tile", e.tile != null);
            item.addProperty("liveShown", e.tile != null && e.tile.liveShown());
            item.addProperty("showing", e.tile != null ? e.tile.showing() : "");
            item.addProperty("parked", e.parked);
            item.addProperty("landed", e.landed);
            item.addProperty("snapshotFresh", e.snapshotFresh);
            item.addProperty("pageIn", where(e));
            item.addProperty("pageInWindow", e.page != null && e.page.webView().isAttachedToWindow());
            item.addProperty("snapshot", e.snapshot != null);
            item.addProperty("snapshotOnDisk", new File(snapshotBase(e.key, theme.name()).getPath() + ".png").exists());
            item.addProperty("snapshotVersion", e.snapshotMeta != null ? e.snapshotMeta.version : "");
            item.addProperty("stale", e.stale);
            JsonArray size = new JsonArray();
            size.add(e.width);
            size.add(e.height);
            item.add("size", size);
            item.addProperty("interactive", e.spec.interactive);
            if (e.ready != null) {
                item.add("overflow", e.ready.overflow());
                item.addProperty("background", WidgetReports.background(e.ready.background, e.ready.htmlBackground));
            }
            if (e.page != null) {
                JsonArray console = new JsonArray();
                String[] lines = e.page.consoleLines();
                for (int i = Math.max(0, lines.length - 8); i < lines.length; i++) console.add(lines[i]);
                item.add("console", console);
                item.addProperty("rendererRestarts", e.page.debugState().get("rendererRestarts").getAsInt());
            }
            list.add(item);
        }
        o.add("entries", list);
        JsonObject s = new JsonObject();
        for (Map.Entry<String, Integer> me : stats.entrySet()) s.addProperty(me.getKey(), me.getValue());
        o.add("stats", s);
        int snaps = stats.containsKey("snapshots") ? stats.get("snapshots") : 0;
        o.addProperty("snapshotDrawMsAvg", snaps > 0 ? snapshotMsTotal / snaps : 0);
        o.addProperty("snapshotDrawMsMax", snapshotMsMax);
        JsonArray lg = new JsonArray();
        synchronized (log) {
            for (int i = Math.max(0, log.size() - 40); i < log.size(); i++) lg.add(log.get(i));
        }
        o.add("log", lg);
        return o;
    }
}
