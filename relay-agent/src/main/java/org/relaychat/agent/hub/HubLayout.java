package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Hub's order and sizes on this device (docs relay-nav-activity-hub.md §5.3; {@code relay-hub/<account>/layout.json}),
 * local, never sent to the server.
 *
 * <p>State: {@code order} (the ids the person moved, Move to Top puts the id first), {@code sizes} (the person's size
 * per id), {@code known} (id → wall ms the layout first showed it) and {@code lastMoveAt} (wall ms of the last Move to
 * Top).
 *
 * <p>{@link #arrange}:
 * <ul>
 *   <li>skips expired widgets ({@link HubWidget#expired}), muted bots' widgets and widgets the relevance provider hides;
 *   <li>the first time it shows an id it records it in {@code known} with the clock's wall time (skipped widgets are
 *       not recorded, so a widget that becomes visible later counts as new then);
 *   <li>the order is: [unmoved widgets first shown after {@code lastMoveAt}: "new on top"] + [the moved ids in
 *       {@code order} that are shown, in that order] + [the other unmoved widgets]. Each unmoved group is sorted by the
 *       relevance score, highest first (widgets without a score after scored ones), then newest {@code created_at},
 *       then id. Before any move ({@code lastMoveAt} 0) every widget is in the first group;
 *   <li>a tile's size is the person's override when the bot allows it ({@link HubWidget#allowsSize}), else the bot's
 *       {@code size} (the override is kept: the bot may allow it again);
 *   <li>a tile is {@code stale} by {@link HubWidget#stale}; {@code moved} when its id is in {@code order}; {@code score}
 *       is the provider's.
 * </ul>
 * A bot's replace keeps the id, so the widget keeps its position and the person's size. {@link #forget} (the widget
 * was removed) drops the id from everything. Saved on every change ({@link #moveToTop}, {@link #setSize},
 * {@link #forget}, newly known ids); a missing or corrupt file is an empty layout. Thread-safe.
 */
public final class HubLayout {
    /** One tile of the panel, in order. */
    public static final class Tile {
        public final HubWidget widget;
        /** The size drawn: {@link HubWidget#SMALL} or {@link HubWidget#WIDE}. */
        public final String size;
        /** Dim it: older than its {@code stale_after}. */
        public final boolean stale;
        /** The person moved it (its id is in the layout's order). */
        public final boolean moved;
        /** The relevance provider's score; null when none. */
        public final Double score;

        Tile(HubWidget widget, String size, boolean stale, boolean moved, Double score) {
            this.widget = widget;
            this.size = size;
            this.stale = stale;
            this.moved = moved;
            this.score = score;
        }
    }

    /** At most this many {@code known} ids are kept (the oldest first seen go). */
    static final int MAX_KNOWN = 200;

    private final FileStore files;
    private final String path;
    private final Clock clock;

    private final List<String> order = new ArrayList<String>();
    private final Map<String, String> sizes = new LinkedHashMap<String, String>();
    private final Map<String, Long> known = new LinkedHashMap<String, Long>();
    private long lastMoveAt;
    /** Smart Hub (relevance design §2.6; on by default): off = every widget in the person's order, nothing hidden by rules. */
    private boolean smart = true;
    /** The relevance targets shown at the last open (stickiness, the arrival dot). */
    private final List<String> lastShown = new ArrayList<String>();

    public HubLayout(FileStore files, String path, Clock clock) {
        this.files = files;
        this.path = path;
        this.clock = clock;
        load(Util.parseObject(files.read(path)));
    }

    private void load(JsonObject o) {
        if (o == null) {
            return;
        }
        JsonElement a = o.get("order");
        if (a != null && a.isJsonArray()) {
            for (JsonElement e : a.getAsJsonArray()) {
                if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && !order.contains(e.getAsString())) {
                    order.add(e.getAsString());
                }
            }
        }
        JsonElement s = o.get("sizes");
        if (s != null && s.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : s.getAsJsonObject().entrySet()) {
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString() && HubWidget.validSize(v.getAsString())) {
                    sizes.put(e.getKey(), v.getAsString());
                }
            }
        }
        JsonElement k = o.get("known");
        if (k != null && k.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : k.getAsJsonObject().entrySet()) {
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                    known.put(e.getKey(), v.getAsLong());
                }
            }
        }
        lastMoveAt = Math.max(0, Util.num(o, "lastMoveAt", 0));
        smart = Util.bool(o, "smart", true);
        JsonElement ls = o.get("lastShown");
        if (ls != null && ls.isJsonArray()) {
            for (JsonElement e : ls.getAsJsonArray()) {
                if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) lastShown.add(e.getAsString());
            }
        }
    }

    public synchronized boolean smart() {
        return smart;
    }

    /** The Smart Hub switch (this device). */
    public synchronized void setSmart(boolean on) {
        if (smart == on) return;
        smart = on;
        save();
    }

    public synchronized List<String> lastShown() {
        return new ArrayList<String>(lastShown);
    }

    /** What the panel showed at this open (relevance targets), for the next one. */
    public synchronized void setLastShown(List<String> shown) {
        if (shown == null || shown.equals(lastShown)) return;
        lastShown.clear();
        lastShown.addAll(shown);
        save();
    }

    /** Where the file is written; null: at once on the caller's thread (tests). The app gives a disk lane (main thread). */
    private java.util.concurrent.Executor writer;

    public synchronized void setWriter(java.util.concurrent.Executor writer) {
        this.writer = writer;
    }

    private void save() {
        final byte[] bytes = Util.toBytes(toJson());
        if (writer == null) {
            files.write(path, bytes);
            return;
        }
        writer.execute(new Runnable() {
            @Override
            public void run() {
                files.write(path, bytes);
            }
        });
    }

    /** Move to Top: the id goes first among the moved, and above every widget seen so far. */
    public synchronized void moveToTop(String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        order.remove(id);
        order.add(0, id);
        lastMoveAt = Math.max(lastMoveAt, clock.wallMs());
        save();
    }

    /** The person's size for the id ({@code s} or {@code m}); null: back to the bot's size. Other values are ignored. */
    public synchronized void setSize(String id, String size) {
        if (id == null || id.isEmpty()) {
            return;
        }
        if (size == null) {
            if (sizes.remove(id) != null) save();
            return;
        }
        if (!HubWidget.validSize(size) || size.equals(sizes.get(id))) {
            return;
        }
        sizes.put(id, size);
        save();
    }

    /** The person's size for the id, or null. */
    public synchronized String sizeOverride(String id) {
        return sizes.get(id);
    }

    /** The widget was removed: its position, size and first-seen time go. */
    public synchronized void forget(String id) {
        boolean changed = order.remove(id);
        changed |= sizes.remove(id) != null;
        changed |= known.remove(id) != null;
        if (changed) {
            save();
        }
    }

    /** The ids the person moved, first on top. */
    public synchronized List<String> order() {
        return new ArrayList<String>(order);
    }

    /** Wall ms of the last Move to Top; 0: never. */
    public synchronized long lastMoveAt() {
        return lastMoveAt;
    }

    /** Wall ms the layout first showed the id; 0: never. */
    public synchronized long firstSeen(String id) {
        Long at = known.get(id);
        return at != null ? at : 0;
    }

    /** The widget is shown now: not expired, its bot not muted, the provider says visible. */
    public static boolean shown(HubWidget w, long nowMs, WidgetRelevance relevance) {
        return !w.expired(nowMs) && !w.muted && verdict(w, nowMs, relevance).visible;
    }

    static WidgetRelevance.Verdict verdict(HubWidget w, long nowMs, WidgetRelevance relevance) {
        WidgetRelevance.Verdict v = (relevance != null ? relevance : WidgetRelevance.DEFAULT).judge(w, nowMs);
        return v != null ? v : WidgetRelevance.Verdict.VISIBLE;
    }

    /** The tiles in order (see the class comment); records newly shown ids. */
    public synchronized List<Tile> arrange(List<HubWidget> widgets, long nowMs, WidgetRelevance relevance) {
        final Map<String, Double> scores = new HashMap<String, Double>();
        Map<String, HubWidget> byId = new LinkedHashMap<String, HubWidget>();
        long wall = clock.wallMs();
        boolean changed = false;
        for (HubWidget w : widgets) {
            if (w == null || byId.containsKey(w.id) || w.expired(nowMs) || w.muted) {
                continue;
            }
            WidgetRelevance.Verdict v = verdict(w, nowMs, relevance);
            if (!v.visible) {
                continue;
            }
            byId.put(w.id, w);
            scores.put(w.id, v.score);
            if (!known.containsKey(w.id)) {
                known.put(w.id, wall);
                changed = true;
            }
        }
        List<HubWidget> fresh = new ArrayList<HubWidget>();
        List<HubWidget> rest = new ArrayList<HubWidget>();
        for (HubWidget w : byId.values()) {
            if (order.contains(w.id)) continue;
            Long seen = known.get(w.id);
            if (seen != null && seen > lastMoveAt) {
                fresh.add(w);
            } else {
                rest.add(w);
            }
        }
        Comparator<HubWidget> unmoved = new Comparator<HubWidget>() {
            @Override
            public int compare(HubWidget a, HubWidget b) {
                Double sa = scores.get(a.id);
                Double sb = scores.get(b.id);
                if (sa != null && sb != null) {
                    int c = Double.compare(sb, sa);
                    if (c != 0) return c;
                } else if (sa != null) {
                    return -1;
                } else if (sb != null) {
                    return 1;
                }
                if (a.createdAt != b.createdAt) {
                    return a.createdAt > b.createdAt ? -1 : 1;
                }
                return a.id.compareTo(b.id);
            }
        };
        Collections.sort(fresh, unmoved);
        Collections.sort(rest, unmoved);
        List<Tile> out = new ArrayList<Tile>();
        for (HubWidget w : fresh) out.add(tile(w, nowMs, false, scores.get(w.id)));
        for (String id : order) {
            HubWidget w = byId.get(id);
            if (w != null) out.add(tile(w, nowMs, true, scores.get(id)));
        }
        for (HubWidget w : rest) out.add(tile(w, nowMs, false, scores.get(w.id)));
        if (known.size() > MAX_KNOWN) {
            pruneKnown(byId);
            changed = true;
        }
        if (changed) {
            save();
        }
        return out;
    }

    /** Drops the oldest first-seen ids not shown now, down to {@link #MAX_KNOWN}. */
    private void pruneKnown(Map<String, HubWidget> shownNow) {
        List<Map.Entry<String, Long>> entries = new ArrayList<Map.Entry<String, Long>>(known.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                return Long.compare(a.getValue(), b.getValue());
            }
        });
        int excess = known.size() - MAX_KNOWN;
        for (Map.Entry<String, Long> e : entries) {
            if (excess <= 0) break;
            if (shownNow.containsKey(e.getKey())) continue;
            known.remove(e.getKey());
            excess--;
        }
    }

    /** A tile as another arrangement placed it (the relevance composition, {@link HubComposer}). */
    public static Tile placed(HubWidget w, String size, boolean stale, boolean moved, Double score) {
        return new Tile(w, size, stale, moved, score);
    }

    private Tile tile(HubWidget w, long nowMs, boolean moved, Double score) {
        String override = sizes.get(w.id);
        String size = override != null && w.allowsSize(override) ? override : w.size;
        return new Tile(w, size, w.stale(nowMs), moved, score);
    }

    /** The saved form: {@code {order: [ids], sizes: {id: s|m}, known: {id: ms}, lastMoveAt: ms}}. */
    public synchronized JsonObject toJson() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (String id : order) a.add(id);
        o.add("order", a);
        JsonObject s = new JsonObject();
        for (Map.Entry<String, String> e : sizes.entrySet()) s.addProperty(e.getKey(), e.getValue());
        o.add("sizes", s);
        JsonObject k = new JsonObject();
        for (Map.Entry<String, Long> e : known.entrySet()) k.addProperty(e.getKey(), e.getValue());
        o.add("known", k);
        o.addProperty("lastMoveAt", lastMoveAt);
        o.addProperty("smart", smart);
        JsonArray ls = new JsonArray();
        for (String t : lastShown) ls.add(t);
        o.add("lastShown", ls);
        return o;
    }
}
