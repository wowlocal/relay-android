package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.AppData;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSnapshot;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * One account's relevance (design §7.1 P3): the store, the person, the engine and the sync wired to the apps cache, and
 * the Apps tab's compose pass over the stored layout's {@link GridItem}s. Telegram-free; the app holds one per account
 * and calls it on the apps lane:
 *
 * <ul>
 *   <li>{@link #onHead} for each head (AppSync's {@code headChanged}, and once per app at start): the version's
 *       {@code relevance.lock.json};</li>
 *   <li>{@link #onData} for {@code dataChanged}; {@link #onRemoved} for {@code removed};</li>
 *   <li>{@link #sync} after AppSync's pull and on foreground; {@link #handleEvent} for the plugin's WebSocket events;</li>
 *   <li>{@link #composeApps} in the tab's {@code currentItems()} when the tab is about to appear;</li>
 *   <li>the page bridge, the tile menu and the debug remote through the accessors.</li>
 * </ul>
 * Time is {@link #clock()}: the wall clock plus an offset the debug remote sets ({@code set-now}), so a smoke can walk a
 * scenario through days without waiting.
 */
public final class RelevanceAccount {
    /** Time with an offset (the debug remote's {@code set-now}). */
    public static final class ShiftedClock implements Clock {
        private final Clock base;
        private volatile long offset;

        public ShiftedClock(Clock base) {
            this.base = base;
        }

        @Override
        public long elapsedMs() {
            return base.elapsedMs();
        }

        @Override
        public long wallMs() {
            return base.wallMs() + offset;
        }

        @Override
        public void sleep(long ms) throws InterruptedException {
            base.sleep(ms);
        }

        public long offset() {
            return offset;
        }

        public void setOffset(long ms) {
            offset = ms;
        }
    }

    /** The tab's composition: the tiles in order, the "Hidden for now" rows, per-tile marks. */
    public static final class AppsTab {
        public final List<GridItem> items;
        public final List<RelevanceCompose.Hidden> hidden;
        /** item key ({@link #key}) → the verdict's size, where it differs from the layout's. */
        public final Map<String, AppManifest.Size> sizes;
        public final Map<String, RelevanceCompose.AppsTile> tiles;
        public final Map<String, Relex.Verdict> verdicts;

        AppsTab(List<GridItem> items, List<RelevanceCompose.Hidden> hidden, Map<String, AppManifest.Size> sizes,
                Map<String, RelevanceCompose.AppsTile> tiles, Map<String, Relex.Verdict> verdicts) {
            this.items = Collections.unmodifiableList(items);
            this.hidden = Collections.unmodifiableList(hidden);
            this.sizes = Collections.unmodifiableMap(sizes);
            this.tiles = Collections.unmodifiableMap(tiles);
            this.verdicts = Collections.unmodifiableMap(verdicts);
        }
    }

    public final ShiftedClock clock;
    public final RelevanceStore store;
    public final RelevancePerson person;
    public final RelevanceEngine engine;
    public final RelevanceSync sync;
    public final RelevanceHubProvider hubProvider;
    private final AppCache cache;
    private final FileStore files;
    private final String settingsPath;
    private final Map<String, String> heads = new HashMap<String, String>();

    public RelevanceAccount(FileStore files, String account, String deviceId, Clock clock, PluginTransport transport, final AppCache cache,
                            TimeZone zone) {
        this.clock = new ShiftedClock(clock);
        this.cache = cache;
        this.files = files;
        this.settingsPath = "relay-apps/" + account + "/relevance-settings.json";
        this.store = new RelevanceStore(files, account, deviceId, this.clock);
        this.person = new RelevancePerson(files, account, this.clock, zone);
        this.engine = new RelevanceEngine(store, person, new RelevanceEngine.Inputs() {
            @Override
            public JsonObject data(String app) {
                AppData d = cache.readData(app);
                if (d == null) return null;
                JsonObject o = new JsonObject();
                for (Map.Entry<String, AppData.Item> en : d.items.entrySet()) {
                    try {
                        o.add(en.getKey(), com.google.gson.JsonParser.parseString(en.getValue().json));
                    } catch (RuntimeException ignored) {
                        // a value that is not JSON is left out
                    }
                }
                return o;
            }

            @Override
            public Map<String, Long> dataUpdated(String app) {
                AppData d = cache.readData(app);
                Map<String, Long> out = new HashMap<String, Long>();
                if (d != null) for (Map.Entry<String, AppData.Item> en : d.items.entrySet()) out.put(en.getKey(), en.getValue().updatedAt);
                return out;
            }
        }, this.clock, files, account);
        this.engine.setZone(zone);
        this.sync = new RelevanceSync(transport, store, person, engine);
        this.hubProvider = new RelevanceHubProvider(engine);
    }

    // ---------- inputs ----------

    /** A head of {@code app} is cached: its {@code relevance.lock.json} (none: the app's targets have no spec). */
    public void onHead(String app, String version) {
        synchronized (heads) {
            if (version != null && version.equals(heads.get(app))) return;
            heads.put(app, version);
        }
        AppSnapshot snap = version != null ? cache.readVersion(app, version) : null;
        byte[] lock = snap != null ? snap.files.get("relevance.lock.json") : null;
        engine.setLock(app, lock != null ? RelevanceSpec.Lock.parse(lock) : null);
    }

    public void onData(String app) {
        engine.dataChanged(app);
    }

    public void onRemoved(String app) {
        synchronized (heads) {
            heads.remove(app);
        }
        engine.setLock(app, null);
        store.clear(app);
    }

    /** Push, person, pull, report (blocking). */
    public boolean sync(String deviceName, String reason) {
        return sync.sync(deviceName, reason);
    }

    /** A plugin WebSocket event ({@code app_changed} kinds events/state, {@code relevance_changed}); blocking. */
    public boolean handleEvent(String name, JsonObject data) {
        return sync.handleEvent(name, data);
    }

    // ---------- the Apps tab ----------

    /** The key of a grid item: {@code widget:<app>/<widget>}, {@code app:<app>}, {@code browser}. */
    public static String key(GridItem it) {
        if (it.type == GridItem.Type.BROWSER) return "browser";
        if (it.type == GridItem.Type.WIDGET) return "widget:" + it.app + "/" + it.widget;
        return "app:" + it.app;
    }

    /** "Suggestions on top" (design §2.5), per device; on by default. */
    public boolean suggestionsOnTop() {
        JsonObject o = Util.parseObject(files.read(settingsPath));
        return o == null || Util.bool(o, "suggestions_on_top", true);
    }

    public void setSuggestionsOnTop(boolean on) {
        JsonObject o = new JsonObject();
        o.addProperty("suggestions_on_top", on);
        files.write(settingsPath, Util.toBytes(o));
    }

    /**
     * The compose pass (design §2.5) over the stored layout's items: hidden tiles leave for "Hidden for now", at most
     * two promoted (four on a tablet) go to the front, demoted ones to the end, sizes follow the verdict when the widget
     * declares it. {@code bots}: app → its bot's user id; {@code names}: app → a name for "After: …"; {@code widgets}:
     * app → its declared widgets (for sizes). Never rewrites the layout.
     */
    public AppsTab composeApps(List<GridItem> layout, Map<String, String> bots, Map<String, String> names,
                               Map<String, List<AppManifest.Widget>> widgets, boolean tablet) {
        List<RelevanceEngine.Target> targets = new ArrayList<RelevanceEngine.Target>();
        List<RelevanceCompose.AppsItem> items = new ArrayList<RelevanceCompose.AppsItem>();
        Map<String, GridItem> byKey = new LinkedHashMap<String, GridItem>();
        for (GridItem it : layout) {
            String key = key(it);
            byKey.put(key, it);
            if (it.type == GridItem.Type.BROWSER) {
                items.add(new RelevanceCompose.AppsItem(key, null, null, null, false, false, true));
                continue;
            }
            String bot = bots != null && bots.get(it.app) != null ? bots.get(it.app) : it.app;
            String name = names != null && names.get(it.app) != null ? names.get(it.app) : it.app;
            List<String> sizes = new ArrayList<String>();
            if (it.type == GridItem.Type.WIDGET) {
                List<AppManifest.Widget> ws = widgets != null ? widgets.get(it.app) : null;
                if (ws != null) for (AppManifest.Widget w : ws) if (w.id.equals(it.widget)) for (AppManifest.Size s : w.sizes) sizes.add(s.wire);
                targets.add(RelevanceEngine.Target.widget(it.app, it.widget, bot, name, it.size != null ? it.size.wire : null));
            } else {
                targets.add(RelevanceEngine.Target.icon(it.app, bot, name));
            }
            items.add(new RelevanceCompose.AppsItem(key, it.size != null ? it.size.wire : null, sizes, null,
                    person.pinned("apps", key), false, false));
        }
        Map<String, Relex.Verdict> verdicts = engine.evaluate(targets, "apps");
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(items, verdicts, tablet ? 4 : 2, suggestionsOnTop());
        List<GridItem> out = new ArrayList<GridItem>();
        Map<String, AppManifest.Size> sizes = new HashMap<String, AppManifest.Size>();
        Map<String, RelevanceCompose.AppsTile> tiles = new HashMap<String, RelevanceCompose.AppsTile>();
        for (RelevanceCompose.AppsTile t : r.tiles) {
            GridItem it = byKey.get(t.key);
            out.add(it);
            tiles.put(t.key, t);
            if (it.type == GridItem.Type.WIDGET && t.size != null && (it.size == null || !t.size.equals(it.size.wire))) {
                AppManifest.Size s = AppManifest.Size.of(t.size);
                if (s != null) sizes.put(t.key, s);
            }
        }
        return new AppsTab(out, r.hidden, sizes, tiles, verdicts);
    }

    /** The engine's target for a grid item (menus, the bridge). */
    public static RelevanceEngine.Target target(GridItem it, String bot, String name) {
        if (it.type == GridItem.Type.WIDGET) return RelevanceEngine.Target.widget(it.app, it.widget, bot, name, it.size != null ? it.size.wire : null);
        return RelevanceEngine.Target.icon(it.app, bot, name);
    }

    // ---------- the page bridge ----------

    /** {@code relay.event(type, props)} from a page of {@code app} (its widget when a widget page): null, or why refused. */
    public String pageEvent(String app, String widget, String type, JsonObject props) {
        if (type == null || !type.matches("[A-Za-z0-9_.:-]{1,64}")) return "bad_type";
        if ("shown".equals(type) || "tap".equals(type) || "open".equals(type) || "action".equals(type)) return "reserved";
        return store.append(app, type, widget, props) != null ? null : "too_large";
    }

    /** {@code relay.widget.relevance}: {@code {show, rule, face, priority, reason, until}} for a widget page. */
    public JsonObject widgetRelevance(String app, String widget, String surface) {
        Relex.Verdict v = engine.verdict(RelevanceEngine.Target.widget(app, widget, app, app, null), surface != null ? surface : "apps");
        JsonObject o = new JsonObject();
        o.addProperty("show", v.show);
        o.addProperty("by", v.by);
        o.addProperty("rule", v.rule);
        o.addProperty("face", v.face);
        o.addProperty("priority", v.priority);
        o.addProperty("reason", v.reason);
        o.addProperty("until", v.until);
        return o;
    }

    // ---------- the debug remote ----------

    /** {@code relevance do=state}: what the engine knows on this device. */
    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("now", clock.wallMs());
        o.addProperty("offset_ms", clock.offset());
        o.addProperty("suggestions_on_top", suggestionsOnTop());
        o.add("report", engine.deviceReport(null));
        JsonArray errors = new JsonArray();
        for (String e : engine.errors()) errors.add(e);
        o.add("errors", errors);
        o.addProperty("outbox", store.outbox().size());
        o.addProperty("sync_unsupported", sync.unsupported());
        JsonArray log = new JsonArray();
        for (String l : sync.log()) log.add(l);
        o.add("sync_log", log);
        return o;
    }

    /** {@code relevance do=explain target=… surface=…}: the verdict, the rules skipped and the inputs' shape. */
    public JsonObject explain(String target, String surface) {
        RelevanceEngine.Target t = parseTarget(target);
        JsonObject o = new JsonObject();
        if (t == null) {
            o.addProperty("error", "target is widget:<app>/<widget>, app:<app> or hub:<bot>.<slug>");
            return o;
        }
        Relex.Verdict v = engine.verdict(t, surface != null ? surface : "apps");
        o.add("verdict", RelevanceEngine.toJson(v));
        JsonArray skipped = new JsonArray();
        for (String s : v.skipped) skipped.add(s);
        o.add("skipped", skipped);
        o.addProperty("steps", v.steps);
        if (t.app != null) {
            o.addProperty("events", store.eventList(t.app).size());
            o.addProperty("events_seq", store.eventsSeq(t.app));
            JsonArray keys = new JsonArray();
            for (String k : store.state(t.app).keySet()) keys.add(k);
            o.add("state_keys", keys);
        }
        o.addProperty("pinned", person.pinned(surface != null ? surface : "apps", t.key));
        o.addProperty("show_less", person.lessLevel(t.key));
        Long sn = person.snoozedUntil(t.key, clock.wallMs());
        if (sn != null) o.addProperty("snoozed_until", sn);
        return o;
    }

    /** {@code widget:<app>/<widget>}, {@code app:<app>}, {@code hub:<bot>.<slug>}; null otherwise. */
    public static RelevanceEngine.Target parseTarget(String target) {
        if (target == null) return null;
        if (target.startsWith("widget:") && target.indexOf('/') > 7) {
            String app = target.substring(7, target.indexOf('/')), w = target.substring(target.indexOf('/') + 1);
            return RelevanceEngine.Target.widget(app, w, app, app, null);
        }
        if (target.startsWith("app:") && target.length() > 4) return RelevanceEngine.Target.icon(target.substring(4), target.substring(4), target.substring(4));
        if (target.startsWith("hub:") && target.indexOf('.') > 4) {
            String bot = target.substring(4, target.indexOf('.')), slug = target.substring(target.indexOf('.') + 1);
            return RelevanceEngine.Target.hub(bot, slug, slug, null);
        }
        return null;
    }

    /** {@code relevance do=set-now at=<wall ms>} (0 or absent: back to the real clock). */
    public void setNow(long atWallMs) {
        clock.setOffset(0);
        if (atWallMs > 0) clock.setOffset(atWallMs - clock.wallMs());
        engine.invalidate();
    }
}
