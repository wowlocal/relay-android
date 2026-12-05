package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The bot apps of one account on this device (docs/relay-agent-browser.md, "Bot apps", Sync; iOS
 * {@code RelayAppsManager}): the list, every app's head and data cached through {@link AppCache}, kept in step by a pull
 * ({@code GET /v1/apps}, then the heads and data the device lacks). The plugin's {@code app_changed} event is only a
 * hint: a new head is fetched at once, new data likewise, then a pull brings the list in step. Badges (New / Updated)
 * clear when the person opens the app; an app gone from the list (deleted anywhere: the plugin keeps a tombstone and
 * never lists it again) is forgotten here and its storage reset.
 *
 * Blocking: the wiring runs {@link #pull}, {@link #handleEvent}, {@link #ensureVersion} and {@link #delete} on the apps
 * lane (never the session's or the main thread); the readers ({@link #app}, {@link #badge}, …) are cheap and safe on
 * any thread. Several pulls at once become one, plus one more after it. When to pull (install, {@code onConnected},
 * foreground, the Apps tab shown) is the wiring's; presence is not posted here (§8.1: {@code agentcalls.PresencePolicy}).
 */
public final class AppSync {
    /** What the app's screens and the widget host are told; called on the calling lane, never under a lock. */
    public interface Listener {
        /** The list, a head, data or a badge changed. */
        void changed();

        /** A new head: open screens and widgets reload (debounced, {@link ReloadPolicy}). */
        void headChanged(String app);

        /** New data: a {@code relay:data} event in open pages. */
        void dataChanged(String app);

        /** The app is gone from this device (deleted here or elsewhere): reset its storage. */
        void removed(String app);

        /** Drop a widget's pages and snapshots ({@code widget} null: all of the app's). */
        void widgetForgotten(String app, String widget);
    }

    /** A pull's decisions, from the server's list and the cache (pure: {@link #plan}). */
    public static final class Plan {
        /** {app, version} to fetch: heads the device lacks. */
        public final List<String[]> versions = new ArrayList<String[]>();
        /** Apps whose data etag differs from the cached data's. */
        public final List<String> data = new ArrayList<String>();
        /** Apps listed before and not now. */
        public final List<String> removed = new ArrayList<String>();
        /** Apps whose head differs from the previous list's (new apps too). */
        public final List<String> headChanged = new ArrayList<String>();
        /** Apps whose data etag differs from the previous list's. */
        public final List<String> dataChanged = new ArrayList<String>();
    }

    /** What the plan reads of the cache. */
    public interface CacheView {
        boolean hasVersion(String app, String version);

        /** The cached data's etag, or null. */
        String dataEtag(String app);
    }

    public static final int REQUEST_TIMEOUT_MS = 20_000;
    public static final int LOG_LINES = 60;
    /** Pull reasons that mean Relay is open on this device (iOS {@code presenceReasons}); for the wiring. */
    public static final Set<String> PRESENCE_REASONS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("install", "launch", "foreground", "connected", "tab")));

    private final PluginTransport transport;
    private final AppCache cache;
    private final Clock clock;
    private final Listener listener;

    private List<AppSummary> apps;
    private final Map<String, String> seenHeads;
    private final Map<String, AppSnapshot> snapshots = new HashMap<String, AppSnapshot>();
    private final Map<String, AppData> dataCache = new HashMap<String, AppData>();
    private LayoutState layout;
    private long lastSyncWallMs;
    private boolean lastSyncFailed;
    private final List<String> log = new ArrayList<String>();

    /** The bots' layouts of the tab as the last pull saw them (docs relay-apps-layout.md), each applied once ready. */
    private List<BotLayout> botLayouts = new ArrayList<BotLayout>();
    /** While true (a card, a morph or a tile's menu is up) a new layout waits; set back to false, it applies. */
    private boolean layoutApplyDeferred;
    /** Runs the layout report 2 s after the last change (the host's apps lane); null: no reports (tests, the benchmark). */
    private ReloadPolicy.Scheduler reportScheduler;
    private ReloadPolicy.Cancellable reportWork;
    /** The plugin has no layout report route (before 0.12.0): no more reports this session. */
    private boolean reportUnsupported;
    private String deviceId = "";
    /** The device's screen as it reports it ("A screen per device"); the form picks the revisions that apply here. */
    private DeviceInfo deviceInfo = new DeviceInfo(BotLayout.PHONE, "compact", 0, 0, "");

    /** {@code form} (phone / tablet), {@code size_class} (compact / regular, the Apps tab's width), the portrait screen in dp, the model. */
    public static final class DeviceInfo {
        public final String form;
        public final String sizeClass;
        public final int screenW;
        public final int screenH;
        public final String model;

        public DeviceInfo(String form, String sizeClass, int screenW, int screenH, String model) {
            this.form = BotLayout.TABLET.equals(form) ? BotLayout.TABLET : BotLayout.PHONE;
            this.sizeClass = "regular".equals(sizeClass) ? "regular" : "compact";
            this.screenW = screenW;
            this.screenH = screenH;
            this.model = model != null ? Util.prefix(model.trim(), 40) : "";
        }

        /** Android: a tablet when the smallest width is 600 dp or more; the tab regular at 600 dp or more. */
        public static DeviceInfo of(int smallestWidthDp, int tabWidthDp, int screenWDp, int screenHDp, String model) {
            return new DeviceInfo(smallestWidthDp >= 600 ? BotLayout.TABLET : BotLayout.PHONE, tabWidthDp >= 600 ? "regular" : "compact",
                    Math.min(screenWDp, screenHDp), Math.max(screenWDp, screenHDp), model);
        }

        boolean same(DeviceInfo o) {
            return o != null && form.equals(o.form) && sizeClass.equals(o.sizeClass) && screenW == o.screenW && screenH == o.screenH && model.equals(o.model);
        }
    }
    private int reportsSent;
    /** The body the plugin took last: an unchanged tab is not reported again. */
    private String lastReported;
    public static final long REPORT_DELAY_MS = 2_000;
    /** The list, with the bots' per-device layout revisions ({@code layout_targets=1}, plugin 0.12.1). */
    public static final String LIST_PATH = "v1/apps?layout_targets=1";

    private final Object pullLock = new Object();
    private boolean pulling;
    private boolean pullAgain;
    private long pullsFinished;

    public AppSync(PluginTransport transport, AppCache cache, Clock clock, Listener listener) {
        this.transport = transport;
        this.cache = cache;
        this.clock = clock;
        this.listener = listener;
        this.apps = cache.readList();
        this.seenHeads = cache.readSeenHeads();
        this.layout = cache.readLayout();
        if (updateLayoutLocked(new ArrayList<String[]>())) {
            cache.writeLayout(layout);
        }
    }

    /**
     * Turns the layout report on ({@code PUT v1/layout/device}, 2 s after the last change of the tab): {@code scheduler}
     * runs it on the apps lane; {@code deviceId}: the device's stable id (the agent browser's).
     */
    public synchronized void setReporting(ReloadPolicy.Scheduler scheduler, String deviceId) {
        this.reportScheduler = scheduler;
        this.deviceId = deviceId != null ? deviceId : "";
    }

    /**
     * The device's screen (the host's, on start and when the Apps tab's width changes). A new form can make other
     * revisions apply; any change is reported.
     */
    public void setDeviceInfo(DeviceInfo info) {
        boolean formChanged;
        synchronized (this) {
            if (info == null || info.same(deviceInfo)) return;
            formChanged = !info.form.equals(deviceInfo.form);
            deviceInfo = info;
            scheduleReportLocked();
        }
        if (formChanged) applyBotLayoutIfReady();
    }

    public synchronized DeviceInfo deviceInfo() {
        return deviceInfo;
    }

    /** Saves the layout and schedules the report (under the lock). */
    private void writeLayoutLocked() {
        cache.writeLayout(layout);
        scheduleReportLocked();
    }

    /** A change the person made on this device: kept until that bot's next revision, and the bots can see it. */
    private void personChangedLocked() {
        layout.markPersonChanged();
        writeLayoutLocked();
    }

    // MARK: reading

    public synchronized List<AppSummary> apps() {
        return new ArrayList<AppSummary>(apps);
    }

    public synchronized AppSummary app(String id) {
        for (AppSummary a : apps) {
            if (a.id.equals(id)) return a;
        }
        return null;
    }

    /** The head snapshot, from memory or disk; null before it was fetched. */
    public synchronized AppSnapshot headSnapshot(String id) {
        AppSummary app = app(id);
        return app != null && app.headVersion() != null ? snapshot(id, app.headVersion()) : null;
    }

    public synchronized AppSnapshot snapshot(String id, String version) {
        AppSnapshot s = snapshots.get(id);
        if (s != null && s.version.equals(version)) {
            return s;
        }
        s = cache.readVersion(id, version);
        if (s != null) {
            snapshots.put(id, s);
        }
        return s;
    }

    public synchronized AppData data(String id) {
        AppData d = dataCache.get(id);
        if (d == null) {
            d = cache.readData(id);
            if (d != null) dataCache.put(id, d);
        }
        return d;
    }

    /**
     * "New" (never opened), "Updated" (a head since it was opened), or null. A widget-only app has none (it is never
     * opened; its new widgets carry their own NEW, cleared by a tap on one of them), so it never counts in the tab's badge.
     */
    public synchronized String badge(String id) {
        AppSummary app = app(id);
        if (app == null || app.headVersion() == null || !layout.hasPage(id)) {
            return null;
        }
        String seen = seenHeads.get(id);
        if (seen == null) {
            return "New";
        }
        return seen.equals(app.head) ? null : "Updated";
    }

    /** The tab's badge: how many apps are New or Updated. */
    public synchronized int badgeCount() {
        int n = 0;
        for (AppSummary a : apps) {
            if (badge(a.id) != null) n++;
        }
        return n;
    }

    /** A copy of the tab's layout. */
    public synchronized LayoutState layout() {
        return LayoutState.fromJson(layout.toJson());
    }

    public synchronized boolean lastSyncFailed() {
        return lastSyncFailed;
    }

    /** Wall ms of the last pull that reached the plugin; 0: never in this launch. */
    public synchronized long lastSyncWallMs() {
        return lastSyncWallMs;
    }

    public synchronized List<String> log() {
        return new ArrayList<String>(log);
    }

    // MARK: the person's actions

    /** The person opened the app: its badge and its widgets' NEW go. */
    public void markSeen(String id) {
        boolean changed = false;
        synchronized (this) {
            if (layout.markSeen(id)) {
                writeLayoutLocked();
                changed = true;
            }
            AppSummary app = app(id);
            if (app != null && app.headVersion() != null && !app.head.equals(seenHeads.get(id))) {
                seenHeads.put(id, app.head);
                cache.writeSeenHeads(seenHeads);
                changed = true;
            }
        }
        if (changed) listener.changed();
    }

    public void setWidgetSize(String app, String widget, AppManifest.Size size) {
        synchronized (this) {
            layout.setSize(app, widget, size);
            personChangedLocked();
        }
        listener.changed();
    }

    public void removeWidget(String app, String widget) {
        synchronized (this) {
            layout.removeWidget(app, widget);
            personChangedLocked();
        }
        listener.widgetForgotten(app, widget);
        listener.changed();
    }

    public void showWidget(String app, String widget) {
        synchronized (this) {
            layout.showWidget(app, widget);
            personChangedLocked();
        }
        listener.changed();
    }

    /** A tap on a widget-only app's fallback icon: all its removed widgets come back. True when any did. */
    public boolean showAllWidgets(String app) {
        boolean any;
        synchronized (this) {
            any = layout.showAllWidgets(app);
            if (any) personChangedLocked();
        }
        if (any) listener.changed();
        return any;
    }

    /** False for a widget-only app ({@code "page": false} in the head this device read); true when not known yet. */
    public synchronized boolean hasPage(String app) {
        return layout.hasPage(app);
    }

    /**
     * The person's Hide Icon ({@code false}) / Show Icon ({@code true}) on this device, or no choice ({@code null}:
     * the bot's record and relay.json decide). False for a widget-only app (no choice there) and when nothing changed.
     */
    public boolean setIconChoice(String app, Boolean shown) {
        boolean changed;
        synchronized (this) {
            changed = app(app) != null && layout.setIconChoice(app, shown);
            if (changed) personChangedLocked();
        }
        if (changed) {
            note("icon " + app + ": " + (shown == null ? "default" : shown ? "show" : "hide"));
            listener.changed();
        }
        return changed;
    }

    /** The app's icon is off the tab while one of its widgets is there (§21; widget-only apps too). */
    public synchronized boolean iconHidden(String app) {
        return layout.iconHidden(app);
    }

    /** Expand in place ({@link AppManifest#OPEN_EXPAND}) or full screen for one of the app's tiles (docs relay-apps-layout.md). */
    public synchronized String openMode(String app, boolean icon) {
        return layout.openMode(app, icon);
    }

    /** relay.json's {@code card_height} (dp) of the head this device read, or null. */
    public synchronized Double cardHeight(String app) {
        return layout.cardHeight(app);
    }

    /** The person's Tap Opens ▸ Card / Full Screen ({@code null}: the bot's and the manifest's again). */
    public void setOpenMode(String app, String mode) {
        boolean changed;
        synchronized (this) {
            changed = app(app) != null && layout.setOpenModeChoice(app, mode);
            if (changed) personChangedLocked();
        }
        if (changed) {
            note("open mode " + app + ": " + (mode == null ? "default" : mode));
            listener.changed();
        }
    }

    /** The person's Move to Top: the tile goes right after the Browser. False when it is first already, or not there. */
    public boolean moveToTop(GridItem item) {
        boolean moved;
        synchronized (this) {
            moved = layout.moveToTop(item);
            if (moved) personChangedLocked();
        }
        if (moved) {
            note("move " + item.debugName() + " to the top");
            listener.changed();
        }
        return moved;
    }

    /** Moves the tile (a widget at any size) to index {@code to} of the tab (debug remote). False when it did not move. */
    public boolean moveTile(GridItem item, int to) {
        boolean moved;
        synchronized (this) {
            int from = layout.indexOf(item);
            moved = from >= 0 && layout.move(from, Math.max(0, Math.min(layout.items.size() - 1, to)));
            if (moved) personChangedLocked();
        }
        if (moved) listener.changed();
        return moved;
    }

    // MARK: The bots' layouts (docs relay-apps-layout.md)

    /** While a card, a morph or a tile's menu is up, a new layout waits; back to false, it applies (on the caller's thread). */
    public void setLayoutApplyDeferred(boolean deferred) {
        boolean was;
        synchronized (this) {
            was = layoutApplyDeferred;
            layoutApplyDeferred = deferred;
        }
        if (was && !deferred) applyBotLayoutIfReady();
    }

    public synchronized boolean layoutApplyDeferred() {
        return layoutApplyDeferred;
    }

    public synchronized List<BotLayout> botLayouts() {
        return new ArrayList<BotLayout>(botLayouts);
    }

    /**
     * Applies the bots' newer layout revisions (oldest first) once every app each is about has its head read here, unless
     * something on the tab is up. True when any applied.
     */
    public boolean applyBotLayoutIfReady() {
        List<String> applied = new ArrayList<String>();
        synchronized (this) {
            if (botLayouts.isEmpty() || layoutApplyDeferred) return false;
            Map<String, String> heads = new HashMap<String, String>();
            Set<String> ids = new HashSet<String>();
            for (AppSummary a : apps) {
                ids.add(a.id);
                if (a.headVersion() != null) heads.put(a.id, a.headVersion());
            }
            List<BotLayout> ready = layout.applicable(botLayouts, heads, deviceId, deviceInfo.form);
            if (ready.isEmpty()) return false;
            for (BotLayout l : ready) {
                layout.apply(l, ids);
                applied.add("layout " + Util.prefix(l.bot, 6) + " rev " + l.rev + " (" + l.target + (l.tilesKept ? ", tiles kept" : "") + ") applied ("
                        + l.tiles.size() + " shown, " + l.hidden.size() + " hidden, " + l.openModes.size() + " open modes"
                        + (l.widgetsFirst != null ? ", widgets_first " + l.widgetsFirst : "") + ")");
            }
            writeLayoutLocked();
        }
        for (String line : applied) note(line);
        listener.changed();
        return true;
    }

    /** What the device reports ({@code PUT v1/layout/device}): its tab now, the revisions applied, whether the person changed it. */
    public synchronized JsonObject layoutReportBody() {
        JsonObject o = new JsonObject();
        o.addProperty("device", deviceId);
        o.addProperty("platform", "android");
        o.addProperty("form", deviceInfo.form);
        o.addProperty("size_class", deviceInfo.sizeClass);
        JsonObject screen = new JsonObject();
        screen.addProperty("w", deviceInfo.screenW);
        screen.addProperty("h", deviceInfo.screenH);
        o.add("screen", screen);
        o.addProperty("model", deviceInfo.model);
        JsonObject revs = new JsonObject();
        for (Map.Entry<String, Integer> e : layout.appliedLayoutRevs.entrySet()) revs.addProperty(e.getKey(), e.getValue());
        o.add("applied_revs", revs);
        o.addProperty("changed", layout.changedSinceLayout());
        JsonObject by = new JsonObject();
        for (Map.Entry<String, Boolean> e : layout.changedSinceLayouts.entrySet()) by.addProperty(e.getKey(), e.getValue());
        o.add("changed_by", by);
        JsonArray tiles = new JsonArray();
        for (BotLayout.Tile t : layout.reportTiles()) tiles.add(t.toJson());
        o.add("tiles", tiles);
        JsonObject modes = new JsonObject();
        for (AppSummary a : apps) modes.addProperty(a.id, layout.openMode(a.id, false));
        o.add("open_modes", modes);
        return o;
    }

    private void scheduleReportLocked() {
        if (reportScheduler == null || reportUnsupported) return;
        if (reportWork != null) reportWork.cancel();
        reportWork = reportScheduler.schedule(new Runnable() {
            @Override
            public void run() {
                reportLayout();
            }
        }, REPORT_DELAY_MS);
    }

    /** Sends the report now (the apps lane). False when it was not taken (no plugin, an older one: 404 stops reports). */
    public boolean reportLayout() {
        JsonObject body;
        synchronized (this) {
            reportWork = null;
            if (reportUnsupported) return false;
            body = layoutReportBody();
            if (Util.toJson(body).equals(lastReported)) return true;
        }
        PluginTransport.Response r = transport.request("PUT", "v1/layout/device", Util.toBytes(body), REQUEST_TIMEOUT_MS);
        if (r != null && r.status == 404) {
            synchronized (this) {
                reportUnsupported = true;
            }
            note("layout report: the plugin has no layout route (before 0.12.0); no more reports");
            return false;
        }
        boolean ok = r != null && r.status / 100 == 2;
        synchronized (this) {
            if (ok) {
                reportsSent++;
                lastReported = Util.toJson(body);
            }
        }
        note("layout report: " + (r == null ? "no answer" : "HTTP " + r.status));
        return ok;
    }

    /** Deletes the app on the server (for every device), then here: its cache and storage. False when refused. */
    public boolean delete(String id) {
        PluginTransport.Response r = transport.request("DELETE", "v1/apps/" + id, null, REQUEST_TIMEOUT_MS);
        if (r == null || (r.status != 200 && r.status != 404)) {
            return false;
        }
        listener.removed(id);
        synchronized (this) {
            List<AppSummary> kept = new ArrayList<AppSummary>();
            for (AppSummary a : apps) {
                if (!a.id.equals(id)) kept.add(a);
            }
            apps = kept;
            cache.writeList(apps);
        }
        forgetLocally(id);
        updateLayout();
        listener.changed();
        return true;
    }

    // MARK: sync

    /** The pull's decisions (iOS {@code pullOnce}): pure, from the server's list, the previous list and the cache. */
    public static Plan plan(List<AppSummary> server, List<AppSummary> previous, CacheView cache) {
        Plan plan = new Plan();
        Map<String, AppSummary> before = new LinkedHashMap<String, AppSummary>();
        for (AppSummary a : previous) {
            if (!before.containsKey(a.id)) before.put(a.id, a);
        }
        Set<String> now = new HashSet<String>();
        for (AppSummary app : server) {
            now.add(app.id);
            String head = app.headVersion();
            if (head != null && !cache.hasVersion(app.id, head)) {
                plan.versions.add(new String[]{app.id, head});
            }
            if (app.dataEtag != null && !app.dataEtag.isEmpty() && !app.dataEtag.equals(cache.dataEtag(app.id))) {
                plan.data.add(app.id);
            }
            AppSummary old = before.get(app.id);
            // A new app counts as changed once it has a head or data (no screen shows it yet either way).
            if (old == null ? head != null : !old.head.equals(app.head)) plan.headChanged.add(app.id);
            if (old == null ? !orEmpty(app.dataEtag).isEmpty() : !eq(old.dataEtag, app.dataEtag)) plan.dataChanged.add(app.id);
        }
        for (String id : before.keySet()) {
            if (!now.contains(id)) plan.removed.add(id);
        }
        return plan;
    }

    /** Pulls and returns when the list, heads and data are in step (or the plugin could not be reached). */
    public void pull(String reason) {
        synchronized (pullLock) {
            if (pulling) {
                pullAgain = true;
                long finished = pullsFinished;
                while (pullsFinished == finished) {
                    try {
                        pullLock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                return;
            }
            pulling = true;
        }
        try {
            while (true) {
                synchronized (pullLock) {
                    pullAgain = false;
                }
                pullOnce(reason);
                synchronized (pullLock) {
                    if (!pullAgain) break;
                }
            }
        } finally {
            synchronized (pullLock) {
                pulling = false;
                pullsFinished++;
                pullLock.notifyAll();
            }
        }
    }

    private void pullOnce(String reason) {
        long started = clock.elapsedMs();
        // layout_targets=1: this build applies per-device revisions (an older build would apply every target's: without
        // the parameter the plugin sends only target-all revisions).
        PluginTransport.Response r = transport.request("GET", LIST_PATH, null, REQUEST_TIMEOUT_MS);
        AppSummary.Listed listed = r != null && r.status == 200 ? AppSummary.decodeListAndLayouts(r.body) : null;
        List<AppSummary> list = listed != null ? listed.apps : null;
        if (list == null) {
            synchronized (this) {
                lastSyncFailed = true;
            }
            note("pull (" + reason + ") failed: the plugin could not be reached; showing the cache");
            listener.changed();
            return;
        }
        final List<AppSummary> previous;
        synchronized (this) {
            lastSyncFailed = false;
            lastSyncWallMs = clock.wallMs();
            previous = new ArrayList<AppSummary>(apps);
            botLayouts = new ArrayList<BotLayout>(listed.layouts);
        }
        Plan plan = plan(list, previous, new CacheView() {
            @Override
            public boolean hasVersion(String app, String version) {
                return cache.hasVersion(app, version);
            }

            @Override
            public String dataEtag(String app) {
                AppData d = data(app);
                return d != null ? d.etag : null;
            }
        });
        int fetched = 0;
        for (String[] v : plan.versions) {
            AppSummary old = find(previous, v[0]);
            if (fetchVersion(v[0], v[1], old != null ? old.headVersion() : null)) fetched++;
        }
        for (String id : plan.data) {
            fetchData(id);
        }
        synchronized (this) {
            apps = new ArrayList<AppSummary>(list);
            cache.writeList(apps);
        }
        for (String id : plan.removed) {
            forgetLocally(id);
            // Deleted elsewhere (another device, the bot): its storage here goes too. Its id is never given out again.
            listener.removed(id);
        }
        updateLayout();
        applyBotLayoutIfReady();
        for (String id : plan.headChanged) listener.headChanged(id);
        for (String id : plan.dataChanged) listener.dataChanged(id);
        note("pull (" + reason + "): " + list.size() + " apps, " + fetched + " versions fetched, " + plan.removed.size()
                + " removed, " + (clock.elapsedMs() - started) + " ms");
        listener.changed();
    }

    /**
     * {@code custom_org.relaychat.browser_app_changed {app, kind: version|meta|data|deleted, head, data_etag}}: a new
     * head is fetched at once (the edit loop: push → the open screen reloads), data likewise; then a pull brings the
     * list in step (meta and deleted only pull).
     */
    public void handleEvent(JsonObject event) {
        String id = Util.str(event, "app");
        if (id == null) {
            return;
        }
        String kind = orEmpty(Util.str(event, "kind"));
        String head = orEmpty(Util.str(event, "head"));
        String etag = orEmpty(Util.str(event, "data_etag"));
        note("event " + kind + " " + id + " " + (kind.equals("data") ? etag : head));
        if (kind.equals("version") && !head.isEmpty()) {
            ensureVersion(id, head);
        } else if (kind.equals("data")) {
            AppSummary app = app(id);
            if (app != null && !etag.equals(app.dataEtag)) {
                AppData data = fetchData(id);
                if (data != null) {
                    synchronized (this) {
                        AppSummary current = app(id);
                        replace(id, (current != null ? current : app).withData(etag, data.updatedAt));
                        cache.writeList(apps);
                    }
                    listener.dataChanged(id);
                    listener.changed();
                }
            }
        }
        pull("event " + kind);
    }

    /**
     * Makes {@code version} the app's head on this device (fetching it if needed) and tells its screens. False when it
     * could not be fetched.
     */
    public boolean ensureVersion(String id, String version) {
        AppSummary app = app(id);
        if (!cache.hasVersion(id, version) && !fetchVersion(id, version, app != null ? app.headVersion() : null)) {
            return false;
        }
        app = app(id);
        if (app != null && !app.head.equals(version)) {
            synchronized (this) {
                replace(id, app.withHead(version));
                cache.writeList(apps);
            }
            updateLayout();
            listener.headChanged(id);
            listener.changed();
        } else if (app == null) {
            // An app this device has not listed yet: the pull adds it.
            pull("new app " + id);
        }
        return true;
    }

    private boolean fetchVersion(String id, String version, String keep) {
        long started = clock.elapsedMs();
        PluginTransport.Response r = AppCache.validAppId(id) && AppCache.validVersion(version)
                ? transport.request("GET", "v1/apps/" + id + "/versions/" + version, null, REQUEST_TIMEOUT_MS) : null;
        AppSnapshot snapshot = r != null && r.status == 200 ? AppSnapshot.decode(r.body) : null;
        if (snapshot == null || !cache.writeVersion(id, version, r.body, keep)) {
            note("fetch " + id + " " + version + " failed");
            return false;
        }
        synchronized (this) {
            snapshots.put(id, snapshot);
        }
        note("fetched " + id + " " + version + ": " + snapshot.files.size() + " files, " + snapshot.totalBytes() + " bytes, "
                + (clock.elapsedMs() - started) + " ms");
        return true;
    }

    private AppData fetchData(String id) {
        PluginTransport.Response r = AppCache.validAppId(id) ? transport.request("GET", "v1/apps/" + id + "/data", null, REQUEST_TIMEOUT_MS) : null;
        AppData data = r != null && r.status == 200 ? AppData.decode(r.body) : null;
        if (data == null || !cache.writeData(id, r.body)) {
            note("data " + id + " failed");
            return null;
        }
        synchronized (this) {
            dataCache.put(id, data);
        }
        note("data " + id + ": " + data.items.size() + " keys, etag " + data.etag);
        return data;
    }

    private void forgetLocally(String id) {
        listener.widgetForgotten(id, null);
        synchronized (this) {
            cache.forget(id);
            snapshots.remove(id);
            dataCache.remove(id);
            if (seenHeads.remove(id) != null) {
                cache.writeSeenHeads(seenHeads);
            }
        }
    }

    /** Brings the layout in step with the apps and each head's relay.json; true when it changed (and was saved). */
    boolean updateLayout() {
        List<String[]> forgotten = new ArrayList<String[]>();
        boolean changed;
        synchronized (this) {
            changed = updateLayoutLocked(forgotten);
            if (changed) writeLayoutLocked();
        }
        for (String[] w : forgotten) listener.widgetForgotten(w[0], w[1]);
        return changed;
    }

    private boolean updateLayoutLocked(List<String[]> forgotten) {
        for (AppSummary app : apps) {
            String head = app.headVersion();
            if (head == null) continue;
            LayoutState.AppWidgets known = layout.manifests.get(app.id);
            // Read again when an older parser read it (it may have missed page / opens / show_icon).
            if (known != null && known.version.equals(head) && known.parser == AppManifest.PARSER_REVISION) continue;
            AppSnapshot snapshot = snapshot(app.id, head);
            if (snapshot == null) continue;
            List<AppManifest.Widget> widgets = snapshot.manifest().widgets;
            if (known != null) {
                for (AppManifest.Widget before : known.widgets) {
                    if (snapshot.manifest().widget(before.id) == null) forgotten.add(new String[]{app.id, before.id});
                }
            }
            layout.manifests.put(app.id, new LayoutState.AppWidgets(head, widgets, snapshot.manifest().page, snapshot.manifest().showIcon,
                    AppManifest.PARSER_REVISION, snapshot.manifest().openMode, snapshot.manifest().cardHeight));
        }
        List<AppSummary> newestFirst = new ArrayList<AppSummary>(apps);
        Collections.sort(newestFirst, new Comparator<AppSummary>() {
            @Override
            public int compare(AppSummary a, AppSummary b) {
                return Long.compare(b.updatedAt, a.updatedAt);
            }
        });
        List<LayoutState.AppRef> refs = new ArrayList<LayoutState.AppRef>();
        for (AppSummary a : newestFirst) refs.add(new LayoutState.AppRef(a.id, a.updatedAt, a.showIcon, a.openMode));
        String before = Util.toJson(layout.toJson());
        layout.reconcile(refs);
        return !before.equals(Util.toJson(layout.toJson()));
    }

    private void replace(String id, AppSummary next) {
        List<AppSummary> out = new ArrayList<AppSummary>(apps.size());
        for (AppSummary a : apps) out.add(a.id.equals(id) ? next : a);
        apps = out;
    }

    private static AppSummary find(List<AppSummary> list, String id) {
        for (AppSummary a : list) {
            if (a.id.equals(id)) return a;
        }
        return null;
    }

    /** A line in the sync log from the host (reloads, resets, deletes), with the same ms stamps. Any thread. */
    public void noteFromHost(String text) {
        note(text);
    }

    private void note(String text) {
        String stamp = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date(clock.wallMs()));
        synchronized (this) {
            log.add(stamp + " " + text);
            while (log.size() > LOG_LINES) log.remove(0);
        }
    }

    /** The debug remote's {@code apps do=state} (without the agent and native parts). */
    public synchronized JsonObject debugState() {
        JsonObject o = new JsonObject();
        JsonArray list = new JsonArray();
        for (AppSummary app : apps) {
            JsonObject a = new JsonObject();
            a.addProperty("id", app.id);
            a.addProperty("name", app.name);
            a.addProperty("head", app.head);
            a.addProperty("cached", app.headVersion() != null && cache.hasVersion(app.id, app.head));
            String badge = badge(app.id);
            a.addProperty("badge", badge != null ? badge : "");
            a.addProperty("dataEtag", app.dataEtag != null ? app.dataEtag : "");
            JsonArray keys = new JsonArray();
            AppData d = data(app.id);
            if (d != null) {
                for (String k : d.keys()) keys.add(k);
            }
            a.add("dataKeys", keys);
            // Hidden app icons (§21): relay.json's show_icon, the bot's record, the person's choice, the effective rule.
            a.addProperty("page", layout.hasPage(app.id));
            a.addProperty("showIcon", layout.manifestShowIcon(app.id));
            if (app.showIcon != null) {
                a.addProperty("botShowIcon", app.showIcon);
            } else {
                a.add("botShowIcon", com.google.gson.JsonNull.INSTANCE);
            }
            Boolean choice = layout.iconChoice.get(app.id);
            if (choice != null) {
                a.addProperty("iconChoice", choice);
            } else {
                a.add("iconChoice", com.google.gson.JsonNull.INSTANCE);
            }
            a.addProperty("iconHidden", layout.iconHidden(app.id));
            a.addProperty("iconOnTab", layout.items.contains(GridItem.app(app.id)));
            // Open modes (docs relay-apps-layout.md): effective for a widget / the icon, and where each comes from.
            LayoutState.AppWidgets m = layout.manifests.get(app.id);
            a.addProperty("openMode", layout.openMode(app.id, false));
            a.addProperty("iconOpenMode", layout.openMode(app.id, true));
            a.addProperty("manifestOpenMode", m != null && m.openMode != null ? m.openMode : "");
            String revisionMode = layout.layoutOpenMode.get(app.id);
            a.addProperty("layoutOpenMode", revisionMode != null ? revisionMode : "");
            String botMode = layout.botOpenMode.get(app.id);
            a.addProperty("botOpenMode", botMode != null ? botMode : "");
            String modeChoice = layout.openModeChoice.get(app.id);
            a.addProperty("openModeChoice", modeChoice != null ? modeChoice : "");
            a.addProperty("cardHeight", m != null && m.cardHeight != null ? m.cardHeight : 0);
            list.add(a);
        }
        o.add("apps", list);
        o.addProperty("lastSync", lastSyncWallMs);
        o.addProperty("lastSyncFailed", lastSyncFailed);
        JsonArray l = new JsonArray();
        for (String line : log) l.add(line);
        o.add("log", l);
        JsonArray items = new JsonArray();
        for (String name : layout.debugNames()) items.add(name);
        o.add("layout", items);
        JsonArray removed = new JsonArray();
        for (String k : layout.removed) removed.add(k);
        o.add("widgetsRemoved", removed);
        JsonArray fresh = new JsonArray();
        for (String k : layout.fresh) fresh.add(k);
        o.add("widgetsFresh", fresh);
        JsonArray layouts = new JsonArray();
        for (BotLayout bl : botLayouts) {
            JsonObject b = new JsonObject();
            b.addProperty("bot", bl.bot);
            b.addProperty("rev", bl.rev);
            Integer applied = layout.appliedLayoutRevs.get(bl.bot);
            b.addProperty("applied", applied != null ? applied : 0);
            b.addProperty("tiles", bl.tiles.size());
            b.addProperty("hidden", bl.hidden.size());
            b.addProperty("target", bl.target);
            b.addProperty("tilesKept", bl.tilesKept);
            b.addProperty("generated", bl.generated);
            b.addProperty("openModes", bl.openModes.size());
            layouts.add(b);
        }
        o.add("botLayouts", layouts);
        // Per bot, the revision that applies to this device ("A screen per device").
        JsonObject effective = new JsonObject();
        for (BotLayout bl : LayoutState.effective(botLayouts, deviceId, deviceInfo.form)) effective.addProperty(bl.bot, bl.rev);
        o.add("effectiveRevs", effective);
        JsonObject device = new JsonObject();
        device.addProperty("id", deviceId);
        device.addProperty("form", deviceInfo.form);
        device.addProperty("sizeClass", deviceInfo.sizeClass);
        device.addProperty("screenW", deviceInfo.screenW);
        device.addProperty("screenH", deviceInfo.screenH);
        device.addProperty("model", deviceInfo.model);
        o.add("device", device);
        o.addProperty("widgetsFirst", layout.widgetsFirst);
        JsonArray shown = new JsonArray();
        for (GridItem item : layout.displayItems()) shown.add(item.debugName());
        o.add("shownLayout", shown);
        o.addProperty("layoutChanged", layout.changedSinceLayout());
        JsonObject by = new JsonObject();
        for (Map.Entry<String, Boolean> e : layout.changedSinceLayouts.entrySet()) by.addProperty(e.getKey(), e.getValue());
        o.add("layoutChangedBy", by);
        o.addProperty("layoutDeferred", layoutApplyDeferred);
        o.addProperty("reportUnsupported", reportUnsupported);
        o.addProperty("reportsSent", reportsSent);
        return o;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }
}
