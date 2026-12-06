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
        /** hidden key → when it really comes back ({@link RelevanceEngine#backAt}); absent: no time brings it back. */
        public final Map<String, Long> backAt = new HashMap<String, Long>();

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
        AppsTab tab = new AppsTab(out, r.hidden, sizes, tiles, verdicts);
        long now = clock.wallMs();
        for (RelevanceCompose.Hidden h : r.hidden) {
            Long back = engine.backAt(targets, h.key, "apps", h.until, now);
            if (back != null) tab.backAt.put(h.key, back);
        }
        return tab;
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
        return pageRelevance(v, false);
    }

    /** {@code relay.widget.relevance} for a verdict ({@code withSize}: also its size, as a snapshot at a time draws it). */
    public static JsonObject pageRelevance(Relex.Verdict v, boolean withSize) {
        JsonObject o = new JsonObject();
        o.addProperty("show", v.show);
        o.addProperty("by", v.by);
        o.addProperty("rule", v.rule);
        o.addProperty("face", v.face);
        o.addProperty("priority", v.priority);
        o.addProperty("reason", v.reason);
        o.addProperty("until", v.until);
        if (withSize) o.addProperty("size", v.size);
        return o;
    }

    // ---------- verification commands (SPEC.md §8, design P5) ----------

    /** A Hub widget as the Hub list has it (the app supplies them for P5). */
    public static final class HubEntry {
        public final String bot, slug, name, size, personSize;
        public final List<String> sizes;

        /** {@code personSize}: the person's size override (null: none). */
        public HubEntry(String bot, String slug, String name, List<String> sizes, String size, String personSize) {
            this.bot = bot;
            this.slug = slug;
            this.name = name;
            this.sizes = sizes;
            this.size = size;
            this.personSize = personSize;
        }

        public String key() {
            return "hub:" + bot + "." + slug;
        }
    }

    /** What the app knows of its surfaces for a verification command: the Apps layout, the Hub list, the device. */
    public static final class Surfaces {
        public List<GridItem> layout = new ArrayList<GridItem>();
        public Map<String, String> bots = new HashMap<String, String>();
        public Map<String, String> names = new HashMap<String, String>();
        public Map<String, List<AppManifest.Widget>> widgets = new HashMap<String, List<AppManifest.Widget>>();
        public boolean tablet;
        /** The live Hub widgets in the person's manual order (as the panel arranges them). */
        public List<HubEntry> hub = new ArrayList<HubEntry>();
        /** The Hub's Smart switch and the tiles it showed last (stickiness), as the panel composes. */
        public boolean hubSmart = true;
        public List<String> hubPrevious = new ArrayList<String>();
        /** {@code {id, name, form, platform, tz}}. */
        public JsonObject device = new JsonObject();
    }

    /** One tile of a snapshot to draw, in display order. */
    public static final class DrawTile {
        public final String key;
        public final boolean mine;
        /** Apps: the grid item at its shown size; null on the Hub. */
        public final GridItem item;
        /** s, m or l. */
        public final String size;
        /** The verdict at {@code at} (the face for a widget page); null for another's tile. */
        public final Relex.Verdict verdict;
        /** A promoted Apps tile (the grid's front ends after the last one). */
        public final boolean promoted;

        DrawTile(String key, boolean mine, GridItem item, String size, Relex.Verdict verdict, boolean promoted) {
            this.key = key;
            this.mine = mine;
            this.item = item;
            this.size = size;
            this.verdict = verdict;
            this.promoted = promoted;
        }
    }

    /** A snapshot's composition: the report (everything but the picture) and what to draw. */
    public static final class Snapshot {
        public final JsonObject report;
        public final List<DrawTile> draw;
        public final String surface;
        public final long at;
        public final boolean dark;
        /** The hypothetical inputs (a Hub tile draws its replaced data). */
        public final RelevanceWith with;

        Snapshot(JsonObject report, List<DrawTile> draw, String surface, long at, boolean dark, RelevanceWith with) {
            this.report = report;
            this.draw = draw;
            this.surface = surface;
            this.at = at;
            this.dark = dark;
            this.with = with;
        }
    }

    static JsonObject failure(String error, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", error);
        o.addProperty("detail", detail);
        return o;
    }

    private static Long longArg(JsonObject args, String key) {
        JsonElement e = args.get(key);
        if (e == null || e.isJsonNull()) return null;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException(key + " is ms (a number)");
        return e.getAsLong();
    }

    /** The Apps targets of the layout, in order (the Browser has none). */
    private List<RelevanceEngine.Target> appsTargets(Surfaces s) {
        List<RelevanceEngine.Target> out = new ArrayList<RelevanceEngine.Target>();
        for (GridItem it : s.layout) {
            if (it.type == GridItem.Type.BROWSER) continue;
            String bot = s.bots.get(it.app) != null ? s.bots.get(it.app) : it.app;
            String name = s.names.get(it.app) != null ? s.names.get(it.app) : it.app;
            out.add(target(it, bot, name));
        }
        return out;
    }

    private RelevanceCompose.AppsResult composeAppsWith(Surfaces s, Map<String, Relex.Verdict> verdicts) {
        List<RelevanceCompose.AppsItem> items = new ArrayList<RelevanceCompose.AppsItem>();
        for (GridItem it : s.layout) {
            String key = key(it);
            if (it.type == GridItem.Type.BROWSER) {
                items.add(new RelevanceCompose.AppsItem(key, null, null, null, false, false, true));
                continue;
            }
            List<String> sizes = new ArrayList<String>();
            List<AppManifest.Widget> ws = s.widgets.get(it.app);
            if (it.type == GridItem.Type.WIDGET && ws != null) for (AppManifest.Widget w : ws) if (w.id.equals(it.widget)) for (AppManifest.Size z : w.sizes) sizes.add(z.wire);
            items.add(new RelevanceCompose.AppsItem(key, it.size != null ? it.size.wire : null, sizes, null, person.pinned("apps", key), false, false));
        }
        return RelevanceCompose.apps(items, verdicts, s.tablet ? 4 : 2, suggestionsOnTop());
    }

    private List<RelevanceEngine.Target> hubTargets(Surfaces s) {
        List<RelevanceEngine.Target> out = new ArrayList<RelevanceEngine.Target>();
        for (HubEntry h : s.hub) out.add(RelevanceEngine.Target.hub(h.bot, h.slug, h.name, h.size));
        return out;
    }

    private RelevanceCompose.HubResult composeHubWith(Surfaces s, Map<String, Relex.Verdict> verdicts, long at, RelevanceWith w,
                                                      Map<String, RelevanceCompose.ActiveScene> scenes) {
        List<RelevanceCompose.HubItem> items = new ArrayList<RelevanceCompose.HubItem>();
        for (HubEntry h : s.hub) {
            items.add(new RelevanceCompose.HubItem(h.key(), h.bot, h.slug, h.sizes, h.size, h.personSize, person.pinned("hub", h.key()), null));
        }
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = s.tablet ? RelevanceCompose.CAPACITY_TABLET : RelevanceCompose.CAPACITY_PHONE;
        o.pinOrder = person.pins("hub");
        o.scenes = scenes;
        o.smart = s.hubSmart;
        o.previous = s.hubPrevious;
        boolean anySpec = false;
        for (Relex.Verdict v : verdicts.values()) if (v != null && v.by != null && !"none".equals(v.by)) anySpec = true;
        if (!anySpec && scenes.isEmpty()) o.sticky = 0; // the static Hub: new widgets stay on top (as the panel)
        return RelevanceCompose.hub(items, verdicts, o);
    }

    private boolean known(RelevanceEngine.Target t, Surfaces s) {
        if (t.key.startsWith("hub:")) {
            for (HubEntry h : s.hub) if (h.key().equals(t.key)) return true;
            return false;
        }
        return s.bots.containsKey(t.app);
    }

    private static JsonObject verdictJson(Relex.Verdict v) {
        JsonObject o = RelevanceEngine.toJson(v);
        if (!o.has("error")) o.add("error", com.google.gson.JsonNull.INSTANCE);
        return o;
    }

    private JsonObject engineJson() {
        JsonObject e = new JsonObject();
        e.addProperty("ir", Relex.IR_VERSION);
        e.addProperty("version", RelevanceEngine.ENGINE_VERSION);
        return e;
    }

    /**
     * {@code relevance_explain} (SPEC.md §8): the target as it would be at {@code at} with the real inputs plus
     * {@code with}, its trace, the person's choices, its inputs and where it sits. Nothing is written. Any thread but
     * main (it takes the engine's lock).
     */
    public JsonObject explainCommand(JsonObject args, Surfaces s) {
        RelevanceEngine.Target asked = parseTarget(Util.str(args, "target"));
        if (asked == null) return failure("bad_args", "target is widget:<app>/<widget>, app:<app> or hub:<bot>.<slug>");
        String surface = Util.str(args, "surface");
        if (surface == null) surface = asked.key.startsWith("hub:") ? "hub" : "apps";
        if (!surface.equals("apps") && !surface.equals("hub")) return failure("bad_args", "surface is apps or hub");
        long at;
        RelevanceWith w;
        try {
            Long a = longArg(args, "at");
            at = a != null ? a : clock.wallMs();
            w = RelevanceWith.parse(args.get("with"), at, Util.str(args, "bot"));
        } catch (IllegalArgumentException | RelevanceWith.BadArgs e) {
            return failure("bad_args", e.getMessage());
        }
        if (!known(asked, s)) return failure("not_found", "this device has no " + asked.key);
        String askingBot = Util.str(args, "bot");
        if (askingBot != null && !askingBot.equals(botOf(asked.key, s))) return failure("not_found", asked.key + " is not this bot's");
        List<RelevanceEngine.Target> targets = surface.equals("hub") ? hubTargets(s) : appsTargets(s);
        RelevanceEngine.Target t = null;
        for (RelevanceEngine.Target x : targets) if (x.key.equals(asked.key)) t = x;
        if (t == null) {
            // Not on that surface's line-up (a widget the person removed, an app widget asked on the Hub): evaluate it alone.
            String bot = asked.app != null && s.bots.get(asked.app) != null ? s.bots.get(asked.app) : asked.bot;
            t = asked.widget != null ? RelevanceEngine.Target.widget(asked.app, asked.widget, bot, asked.app, null)
                    : asked.app != null ? RelevanceEngine.Target.icon(asked.app, bot, asked.app) : asked;
            targets = new ArrayList<RelevanceEngine.Target>(targets);
            targets.add(t);
        }
        Map<String, Relex.Verdict> verdicts = engine.evaluateWith(targets, surface, at, w, t.key);
        Relex.Verdict v = verdicts.get(t.key);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("target", t.key);
        o.addProperty("at", at);
        o.addProperty("surface", surface);
        o.add("device", s.device);
        o.add("engine", engineJson());
        RelevanceSpec spec = engine.spec(t);
        o.addProperty("spec", spec == null ? "none" : spec.error != null ? "fails open: " + spec.error
                : spec.lockHash != null ? spec.lockHash : spec.hash.substring(0, Math.min(16, spec.hash.length())));
        o.add("verdict", verdictJson(v));
        o.add("lets", v.traceLets != null ? v.traceLets : new JsonObject());
        o.add("rules", v.traceRules != null ? v.traceRules : new JsonArray());
        JsonObject p = new JsonObject();
        p.addProperty("pinned", person.pinned(surface, t.key));
        p.addProperty("hidden", false);
        p.addProperty("less", person.lessLevel(t.key));
        p.add("snoozed_until", Relex.toJson(person.snoozedUntil(t.key, at)));
        p.add("shown_now_until", Relex.toJson(person.shownNowEnd(t.key, at)));
        o.add("person", p);
        o.add("inputs", inputs(t, w, s));
        JsonObject comp = composition(t.key, surface, s, verdicts, at, w);
        if (comp != null) o.add("composition", comp);
        return o;
    }

    private JsonObject inputs(RelevanceEngine.Target t, RelevanceWith w, Surfaces s) {
        JsonObject in = new JsonObject();
        if (t.app != null) {
            List<Object> events = w.events(t.app, new ArrayList<Object>(store.events(t.app)));
            List<Object> semantic = new ArrayList<Object>();
            for (Object e : events) {
                Object type = ((Map<?, ?>) e).get("type");
                if (!"shown".equals(type) && !"tap".equals(type) && !"open".equals(type) && !"action".equals(type)) semantic.add(e);
            }
            java.util.Collections.sort(semantic, new java.util.Comparator<Object>() {
                @Override
                public int compare(Object a, Object b) {
                    return Double.compare(Relex.evT(a), Relex.evT(b));
                }
            });
            in.addProperty("events_seq", store.eventsSeq(t.app));
            in.addProperty("events", semantic.size());
            JsonArray last = new JsonArray();
            for (int i = Math.max(0, semantic.size() - 10); i < semantic.size(); i++) {
                JsonObject e = new JsonObject();
                e.addProperty("t", (long) Relex.evT(semantic.get(i)));
                e.add("type", Relex.toJson(((Map<?, ?>) semantic.get(i)).get("type")));
                last.add(e);
            }
            in.add("last_events", last);
            AppData d = cache.readData(t.app);
            JsonArray keys = new JsonArray();
            java.util.TreeSet<String> ks = new java.util.TreeSet<String>(w.dataKeys(t.app));
            if (d != null) ks.addAll(d.items.keySet());
            for (String k : ks) keys.add(k);
            in.add("data_keys", keys);
            in.add("data_etag", Relex.toJson(d != null ? d.etag : null));
            in.add("state", Relex.toJson(w.state(t.app, store.state(t.app))));
            in.add("state_etag", Relex.toJson(store.stateEtag(t.app)));
        } else {
            in.addProperty("events", 0);
            in.add("last_events", new JsonArray());
            in.add("data_keys", new JsonArray());
        }
        in.add("tz", s.device.has("tz") ? s.device.get("tz") : com.google.gson.JsonNull.INSTANCE);
        return in;
    }

    /** Where the target sits on that surface: {surface, section, position}; null when hidden or not on it. */
    private JsonObject composition(String key, String surface, Surfaces s, Map<String, Relex.Verdict> verdicts, long at, RelevanceWith w) {
        JsonObject c = new JsonObject();
        c.addProperty("surface", surface);
        if (surface.equals("apps")) {
            RelevanceCompose.AppsResult r = composeAppsWith(s, verdicts);
            for (int i = 0; i < r.tiles.size(); i++) {
                RelevanceCompose.AppsTile t = r.tiles.get(i);
                if (!t.key.equals(key)) continue;
                c.addProperty("section", appsSection(t));
                c.addProperty("position", i);
                return c;
            }
            return null;
        }
        RelevanceCompose.HubResult r = composeHubWith(s, verdicts, at, w, engine.activeScenes(at, w));
        for (int i = 0; i < r.tiles.size(); i++) {
            if (!r.tiles.get(i).id.equals(key)) continue;
            c.addProperty("section", r.tiles.get(i).section);
            c.addProperty("position", i);
            return c;
        }
        for (int i = 0; i < r.more.size(); i++) {
            if (!r.more.get(i).id.equals(key)) continue;
            c.addProperty("section", "more");
            c.addProperty("position", r.tiles.size() + i);
            return c;
        }
        return null;
    }

    static String appsSection(RelevanceCompose.AppsTile t) {
        return t.pinned ? "pinned" : t.promoted ? "promoted" : t.demoted ? "demoted" : "normal";
    }

    /** The bot of a target: an app's bot from the layout's apps, a Hub target's from its key. */
    private static String botOf(String key, Surfaces s) {
        if (key.startsWith("hub:")) return key.indexOf('.') > 4 ? key.substring(4, key.indexOf('.')) : null;
        String app = RelevanceStore.appOf(key);
        return app != null ? s.bots.get(app) : null;
    }

    /**
     * {@code relevance_snapshot} (SPEC.md §8): the surface composed as it would be at {@code at} with the real inputs
     * plus {@code with}; the report lists only the asking bot's targets, and the draw list marks the others as
     * placeholders. Nothing is written. Any thread but main.
     */
    public Snapshot snapshotCommand(JsonObject args, Surfaces s) throws RelevanceWith.BadArgs {
        String surface = Util.str(args, "surface");
        if (!"apps".equals(surface) && !"hub".equals(surface)) throw new RelevanceWith.BadArgs("surface is apps or hub");
        String theme = Util.str(args, "theme") != null ? Util.str(args, "theme") : "light";
        if (!theme.equals("light") && !theme.equals("dark")) throw new RelevanceWith.BadArgs("theme is light or dark");
        String bot = Util.str(args, "bot");
        long at;
        try {
            Long a = longArg(args, "at");
            at = a != null ? a : clock.wallMs();
        } catch (IllegalArgumentException e) {
            throw new RelevanceWith.BadArgs(e.getMessage());
        }
        RelevanceWith w = RelevanceWith.parse(args.get("with"), at, bot);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("rendered_on", s.tablet ? "tablet" : "phone");
        o.addProperty("surface", surface);
        o.addProperty("at", at);
        o.addProperty("theme", theme);
        o.add("device", s.device);
        JsonArray tiles = new JsonArray(), hidden = new JsonArray(), more = new JsonArray();
        JsonObject verdictsJson = new JsonObject();
        List<DrawTile> draw = new ArrayList<DrawTile>();
        Map<String, Relex.Verdict> verdicts;
        if (surface.equals("apps")) {
            verdicts = engine.evaluateWith(appsTargets(s), "apps", at, w, null);
            RelevanceCompose.AppsResult r = composeAppsWith(s, verdicts);
            Map<String, GridItem> byKey = new HashMap<String, GridItem>();
            for (GridItem it : s.layout) byKey.put(key(it), it);
            for (int i = 0; i < r.tiles.size(); i++) {
                RelevanceCompose.AppsTile t = r.tiles.get(i);
                boolean mine = bot != null && bot.equals(botOf(t.key, s));
                JsonObject x = new JsonObject();
                x.add("target", mine ? new com.google.gson.JsonPrimitive(t.key) : com.google.gson.JsonNull.INSTANCE);
                x.addProperty("mine", mine);
                x.addProperty("position", i);
                GridItem it = byKey.get(t.key);
                String size = it.type == GridItem.Type.WIDGET ? (t.size != null ? t.size : it.size.wire) : "icon";
                x.addProperty("size", size);
                if (mine) {
                    x.addProperty("section", appsSection(t));
                    x.addProperty("priority", t.priority);
                    x.addProperty("reason", t.reason);
                    x.addProperty("promoted", t.promoted);
                    x.addProperty("pinned", t.pinned);
                }
                tiles.add(x);
                GridItem shown = it.type == GridItem.Type.WIDGET && AppManifest.Size.of(size) != null ? GridItem.widget(it.app, it.widget, AppManifest.Size.of(size)) : it;
                draw.add(new DrawTile(t.key, mine, shown, size, mine ? verdicts.get(t.key) : null, t.promoted));
            }
            for (RelevanceCompose.Hidden h : r.hidden) if (bot != null && bot.equals(botOf(h.key, s))) hidden.add(hiddenJson(h));
        } else {
            verdicts = engine.evaluateWith(hubTargets(s), "hub", at, w, null);
            Map<String, RelevanceCompose.ActiveScene> scenes = engine.activeScenes(at, w);
            RelevanceCompose.HubResult r = composeHubWith(s, verdicts, at, w, scenes);
            for (int i = 0; i < r.tiles.size(); i++) {
                RelevanceCompose.HubTile t = r.tiles.get(i);
                boolean mine = bot != null && bot.equals(t.bot);
                JsonObject x = new JsonObject();
                x.add("target", mine ? new com.google.gson.JsonPrimitive(t.id) : com.google.gson.JsonNull.INSTANCE);
                x.addProperty("mine", mine);
                x.addProperty("position", i);
                x.addProperty("size", t.size);
                if (mine) {
                    x.addProperty("section", t.section);
                    x.addProperty("priority", t.priority);
                    x.addProperty("reason", t.reason);
                    x.addProperty("promoted", t.priority >= RelevanceCompose.PROMOTED);
                    x.addProperty("pinned", "pinned".equals(t.section));
                }
                tiles.add(x);
                draw.add(new DrawTile(t.id, mine, null, t.size, mine ? verdicts.get(t.id) : null, false));
            }
            for (RelevanceCompose.HubTile t : r.more) {
                if (bot == null || !bot.equals(t.bot)) continue;
                JsonObject x = new JsonObject();
                x.addProperty("target", t.id);
                x.addProperty("priority", t.priority);
                x.addProperty("size", t.size);
                more.add(x);
            }
            for (RelevanceCompose.Hidden h : r.hidden) if (bot != null && bot.equals(botOf(h.key, s))) hidden.add(hiddenJson(h));
            RelevanceCompose.ActiveScene sc = bot != null ? scenes.get(bot) : null;
            if (sc != null) {
                JsonObject scene = new JsonObject();
                scene.addProperty("id", sc.id);
                scene.addProperty("name", sc.name);
                o.add("scene", scene);
            } else {
                o.add("scene", com.google.gson.JsonNull.INSTANCE);
            }
            JsonObject units = new JsonObject();
            units.addProperty("used", r.units);
            units.addProperty("capacity", s.tablet ? RelevanceCompose.CAPACITY_TABLET : RelevanceCompose.CAPACITY_PHONE);
            o.add("units", units);
            o.add("more", more);
        }
        for (Map.Entry<String, Relex.Verdict> en : verdicts.entrySet()) {
            if (bot != null && bot.equals(botOf(en.getKey(), s))) verdictsJson.add(en.getKey(), verdictJson(en.getValue()));
        }
        o.add("tiles", tiles);
        o.add("hidden", hidden);
        o.add("verdicts", verdictsJson);
        return new Snapshot(o, draw, surface, at, theme.equals("dark"), w);
    }

    private static JsonObject hiddenJson(RelevanceCompose.Hidden h) {
        JsonObject x = new JsonObject();
        x.addProperty("target", h.key);
        x.addProperty("by", h.by);
        x.addProperty("reason", h.reason);
        x.add("until", Relex.toJson(h.until));
        return x;
    }

    /**
     * {@code widget_snapshot} with {@code face} (SPEC.md §8): {@code relay.widget.relevance} for the rule whose
     * {@code face} (or id) is that name, its priority, size and reason evaluated now; null when the widget's spec has no
     * such face ({@code bad_args}).
     */
    public JsonObject faceRelevance(String app, String widget, String face) {
        RelevanceEngine.Target t = RelevanceEngine.Target.widget(app, widget, app, app, null);
        RelevanceSpec spec = engine.spec(t);
        if (spec == null || !spec.runnable() || face == null) return null;
        Map<String, Object> rule = null;
        List<Object> rules = new ArrayList<Object>(Relex.asList(spec.ir.get("rules")));
        if (spec.ir.get("otherwise") instanceof Map) rules.add(spec.ir.get("otherwise"));
        for (Object ro : rules) {
            Map<String, Object> r = Relex.asMap(ro);
            if (r == null) continue;
            Object f = r.get("face") instanceof String ? r.get("face") : r.get("id") != null ? r.get("id") : "otherwise";
            if (face.equals(f)) {
                rule = r;
                break;
            }
        }
        if (rule == null) return null;
        Map<String, Object> one = new java.util.LinkedHashMap<String, Object>(rule);
        one.put("when", Boolean.TRUE);
        one.put("do", "show");
        Map<String, Object> compiled = new java.util.LinkedHashMap<String, Object>(spec.ir);
        List<Object> only = new ArrayList<Object>();
        only.add(one);
        compiled.put("rules", only);
        Relex.Verdict v = engine.evaluateSpec(t, compiled, "apps", clock.wallMs());
        JsonObject o = new JsonObject();
        o.addProperty("show", true);
        o.addProperty("rule", v.rule);
        o.addProperty("face", face);
        o.addProperty("priority", v.priority);
        o.addProperty("size", v.size);
        o.addProperty("reason", v.reason);
        o.addProperty("by", "face");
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
        o.add("stores", store.debugFootprint());
        o.add("person", person.debugChoices());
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
