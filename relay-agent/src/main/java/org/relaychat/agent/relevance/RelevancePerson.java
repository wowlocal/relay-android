package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * The person's relevance choices (relevance design §2.4 rows 2–4, §4.7, §5), which sit above the bot's rules:
 *
 * <ul>
 *   <li><b>Pin</b> ("Always Show"), per device and per surface ({@code apps}, {@code hub}): never hidden, never moved
 *       by priority, keeps the person's size. Kept apart from the bot's layout, so a pin survives any new layout
 *       revision. The Hub's pins are an ordered list (the Edit sheet's Pinned list: the person's manual order).</li>
 *   <li><b>Show Now</b>, per device: a hidden tile back until local midnight, without pinning it.</li>
 *   <li><b>Hide for now</b> (a snooze: 1 hour, until tomorrow, a week, or a widget's own "Later"), synced.</li>
 *   <li><b>Show Less Like This</b>, synced: ×0.6 on the rules' priority per level, three levels; at level 2 and above
 *       the tile is never promoted.</li>
 * </ul>
 *
 * Targets are the design's keys ({@code widget:<app>/<widget>}, {@code app:<app>}, {@code hub:<bot>.<slug>}). The synced
 * part merges last-write-wins per target by time ({@link #merge}) and is sent with {@link #syncPayload} ({@code PUT
 * /v1/relevance/person}) while {@link #dirty}. File {@code relay-apps/<account>/relevance-person.json}; a corrupt file
 * reads as no choices. Thread-safe.
 */
public final class RelevancePerson {
    public static final int MAX_LESS = 3;

    public interface Listener {
        /** A choice about {@code target} changed (null: several). */
        void changed(String target);
    }

    private final FileStore files;
    private final String path;
    private final Clock clock;
    private TimeZone zone;
    /** surface → target → pinned at (wall ms); the Hub's in the person's order. */
    private final Map<String, LinkedHashMap<String, Long>> pins = new LinkedHashMap<String, LinkedHashMap<String, Long>>();
    private final Map<String, Long> shownNow = new LinkedHashMap<String, Long>();
    /** target → {until, t}; until 0 = ended. */
    private final Map<String, long[]> snoozes = new LinkedHashMap<String, long[]>();
    /** target → {level, t}. */
    private final Map<String, long[]> less = new LinkedHashMap<String, long[]>();
    private boolean dirty;
    private volatile Listener listener;
    /** Changes made under the lock, told after it. */
    private final List<String> pending = new ArrayList<String>();

    public RelevancePerson(FileStore files, String account, Clock clock, TimeZone zone) {
        this.files = files;
        this.path = "relay-apps/" + account + "/relevance-person.json";
        this.clock = clock;
        this.zone = zone != null ? zone : TimeZone.getDefault();
        load();
    }

    public synchronized void setListener(Listener l) {
        listener = l;
    }

    public synchronized void setZone(TimeZone zone) {
        if (zone != null) this.zone = zone;
    }

    private void load() {
        JsonObject o = Util.parseObject(files.read(path));
        if (o == null) return;
        JsonElement p = o.get("pins");
        if (p != null && p.isJsonObject()) {
            for (Map.Entry<String, JsonElement> s : p.getAsJsonObject().entrySet()) {
                if (!s.getValue().isJsonArray()) continue;
                LinkedHashMap<String, Long> m = new LinkedHashMap<String, Long>();
                for (JsonElement e : s.getValue().getAsJsonArray()) {
                    if (e.isJsonObject() && Util.str(e.getAsJsonObject(), "target") != null) {
                        m.put(Util.str(e.getAsJsonObject(), "target"), Util.num(e.getAsJsonObject(), "at", 0));
                    }
                }
                pins.put(s.getKey(), m);
            }
        }
        readLongs(o.get("shown_now"), shownNow);
        readPairs(o.get("snoozes"), snoozes, "until");
        readPairs(o.get("show_less"), less, "level");
        dirty = Util.bool(o, "dirty", false);
    }

    private static void readLongs(JsonElement e, Map<String, Long> into) {
        if (e == null || !e.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            if (en.getValue().isJsonPrimitive() && en.getValue().getAsJsonPrimitive().isNumber()) into.put(en.getKey(), en.getValue().getAsLong());
        }
    }

    private static void readPairs(JsonElement e, Map<String, long[]> into, String field) {
        if (e == null || !e.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            if (!en.getValue().isJsonObject()) continue;
            JsonObject v = en.getValue().getAsJsonObject();
            into.put(en.getKey(), new long[]{Util.num(v, field, 0), Util.num(v, "t", 0)});
        }
    }

    private void save() {
        JsonObject o = new JsonObject();
        JsonObject p = new JsonObject();
        for (Map.Entry<String, LinkedHashMap<String, Long>> s : pins.entrySet()) {
            JsonArray a = new JsonArray();
            for (Map.Entry<String, Long> en : s.getValue().entrySet()) {
                JsonObject x = new JsonObject();
                x.addProperty("target", en.getKey());
                x.addProperty("at", en.getValue());
                a.add(x);
            }
            p.add(s.getKey(), a);
        }
        o.add("pins", p);
        JsonObject sn = new JsonObject();
        for (Map.Entry<String, Long> en : shownNow.entrySet()) sn.addProperty(en.getKey(), en.getValue());
        o.add("shown_now", sn);
        o.add("snoozes", pairs(snoozes, "until"));
        o.add("show_less", pairs(less, "level"));
        o.addProperty("dirty", dirty);
        files.write(path, Util.toBytes(o));
    }

    private static JsonObject pairs(Map<String, long[]> m, String field) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, long[]> en : m.entrySet()) {
            JsonObject v = new JsonObject();
            v.addProperty(field, en.getValue()[0]);
            v.addProperty("t", en.getValue()[1]);
            o.add(en.getKey(), v);
        }
        return o;
    }

    /** Under the lock: saved now, told after the lock is released ({@link #fire}). */
    private void changed(String target) {
        save();
        pending.add(target);
    }

    /** Tells the listener, never while holding this object's lock (see {@link RelevanceStore}). */
    private void fire() {
        if (Thread.holdsLock(this)) return;
        List<String> todo;
        synchronized (this) {
            if (pending.isEmpty()) return;
            todo = new ArrayList<String>(pending);
            pending.clear();
        }
        Listener l = listener;
        if (l != null) for (String t : todo) l.changed(t);
    }

    // ---------- pins (per device) ----------

    private LinkedHashMap<String, Long> pinsOf(String surface) {
        LinkedHashMap<String, Long> m = pins.get(surface);
        if (m == null) {
            m = new LinkedHashMap<String, Long>();
            pins.put(surface, m);
        }
        return m;
    }

    /** Always Show on {@code surface}; on the Hub at {@code index} of the pinned list (-1 or past the end: last; 0: Move to Top). */
    public void pin(String surface, String target, int index) {
        try {
            synchronized (this) {
                LinkedHashMap<String, Long> m = pinsOf(surface);
                Long at = m.remove(target);
                List<Map.Entry<String, Long>> entries = new ArrayList<Map.Entry<String, Long>>(m.entrySet());
                LinkedHashMap<String, Long> out = new LinkedHashMap<String, Long>();
                int i = index < 0 || index > entries.size() ? entries.size() : index;
                for (int k = 0; k < entries.size(); k++) {
                    if (k == i) out.put(target, at != null ? at : clock.wallMs());
                    out.put(entries.get(k).getKey(), entries.get(k).getValue());
                }
                if (!out.containsKey(target)) out.put(target, at != null ? at : clock.wallMs());
                pins.put(surface, out);
                changed(target);
            }
        } finally {
            fire();
        }
    }

    public void pin(String surface, String target) {
        try {
            synchronized (this) {
                pin(surface, target, -1);
            }
        } finally {
            fire();
        }
    }

    public void unpin(String surface, String target) {
        try {
            synchronized (this) {
                if (pinsOf(surface).remove(target) != null) changed(target);
            }
        } finally {
            fire();
        }
    }

    public synchronized boolean pinned(String surface, String target) {
        return pinsOf(surface).containsKey(target);
    }

    /** The pinned targets of a surface in the person's order. */
    public synchronized List<String> pins(String surface) {
        return Collections.unmodifiableList(new ArrayList<String>(pinsOf(surface).keySet()));
    }

    // ---------- show now (per device) ----------

    /** Show Now: back until the next local midnight on this device. */
    public void showNow(String target) {
        try {
            synchronized (this) {
                shownNow.put(target, nextMidnight(clock.wallMs()));
                changed(target);
            }
        } finally {
            fire();
        }
    }

    /** The end of a Show Now in force at {@code now}; null when none. */
    public synchronized Long shownNowUntil(String target, long now) {
        Long u = shownNow.get(target);
        if (u == null) return null;
        if (u <= now) {
            shownNow.remove(target);
            save();
            return null;
        }
        return u;
    }

    /** The end of a Show Now in force at {@code now}, without forgetting an ended one (a pure read, SPEC.md §8). */
    public synchronized Long shownNowEnd(String target, long now) {
        Long u = shownNow.get(target);
        return u != null && u > now ? u : null;
    }

    long nextMidnight(long now) {
        Calendar c = Calendar.getInstance(zone);
        c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.DAY_OF_MONTH, 1);
        return c.getTimeInMillis();
    }

    // ---------- snooze (synced) ----------

    /** Hide for now until {@code untilMs} (synced). The engine also logs a {@code snooze} event for an app's widget. */
    public void snooze(String target, long untilMs) {
        try {
            synchronized (this) {
                snoozes.put(target, new long[]{untilMs, stamp(snoozes.get(target))});
                dirty = true;
                changed(target);
            }
        } finally {
            fire();
        }
    }

    /** End Snooze. */
    public void endSnooze(String target) {
        try {
            synchronized (this) {
                if (!snoozes.containsKey(target)) return;
                snoozes.put(target, new long[]{0, stamp(snoozes.get(target))});
                dirty = true;
                changed(target);
            }
        } finally {
            fire();
        }
    }

    /** The end of a snooze in force at {@code now}; null when none. */
    public synchronized Long snoozedUntil(String target, long now) {
        long[] s = snoozes.get(target);
        return s != null && s[0] > now ? Long.valueOf(s[0]) : null;
    }

    /** "Until tomorrow": the next local 08:00 (today's when it is still ahead), as the design's example. */
    public synchronized long tomorrowMorning(long now) {
        Calendar c = Calendar.getInstance(zone);
        c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, 8);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= now + 3_600_000L) c.add(Calendar.DAY_OF_MONTH, 1);
        return c.getTimeInMillis();
    }

    // ---------- show less (synced) ----------

    /** One more level of Show Less Like This (at most three). Returns the new level. */
    public int showLess(String target) {
        try {
            synchronized (this) {
                int level = (int) Math.min(MAX_LESS, lessLevel(target) + 1);
                less.put(target, new long[]{level, stamp(less.get(target))});
                dirty = true;
                changed(target);
                return level;
            }
        } finally {
            fire();
        }
    }

    public void resetLess(String target) {
        try {
            synchronized (this) {
                if (lessLevel(target) == 0) return;
                less.put(target, new long[]{0, stamp(less.get(target))});
                dirty = true;
                changed(target);
            }
        } finally {
            fire();
        }
    }

    public synchronized int lessLevel(String target) {
        long[] l = less.get(target);
        return l != null ? (int) Math.max(0, Math.min(MAX_LESS, l[0])) : 0;
    }

    /** A write time newer than the previous one for the target (so two writes in one millisecond still order). */
    private long stamp(long[] old) {
        long now = clock.wallMs();
        return old != null && old[1] >= now ? old[1] + 1 : now;
    }

    // ---------- sync ----------

    public synchronized boolean dirty() {
        return dirty;
    }

    /**
     * {@code {targets: {"<target>": {snoozed_until: ms | null, show_less: 0..3, t}}}} for {@code PUT
     * /v1/relevance/person} (SPEC.md §7; the transport adds {@code device}). An ended snooze is sent as null.
     */
    /** Debug: every choice as stored (pins, Show Now, snoozes, Show Less). */
    public synchronized JsonObject debugChoices() {
        JsonObject o = new JsonObject();
        o.addProperty("pins", String.valueOf(pins));
        o.addProperty("shown_now", String.valueOf(shownNow));
        JsonObject sn = new JsonObject();
        for (Map.Entry<String, long[]> e : snoozes.entrySet()) sn.addProperty(e.getKey(), java.util.Arrays.toString(e.getValue()));
        o.add("snoozes", sn);
        JsonObject ls = new JsonObject();
        for (Map.Entry<String, long[]> e : less.entrySet()) ls.addProperty(e.getKey(), java.util.Arrays.toString(e.getValue()));
        o.add("less", ls);
        return o;
    }

    public synchronized JsonObject syncPayload() {
        JsonObject targets = new JsonObject();
        List<String> keys = new ArrayList<String>(snoozes.keySet());
        for (String k : less.keySet()) if (!keys.contains(k)) keys.add(k);
        for (String k : keys) {
            JsonObject o = new JsonObject();
            long t = 0;
            long[] s = snoozes.get(k);
            if (s != null) {
                // An ended snooze is sent as null (SPEC.md §7: null clears it); a 0 read back also means none.
                if (s[0] > 0) o.addProperty("snoozed_until", s[0]);
                else o.add("snoozed_until", com.google.gson.JsonNull.INSTANCE);
                t = Math.max(t, s[1]);
            }
            long[] l = less.get(k);
            if (l != null) {
                o.addProperty("show_less", l[0]);
                t = Math.max(t, l[1]);
            }
            o.addProperty("t", t);
            targets.add(k, o);
        }
        JsonObject out = new JsonObject();
        out.add("targets", targets);
        return out;
    }

    /** The payload sent was stored (only clears dirty when nothing changed since). */
    public synchronized void synced(JsonObject sent) {
        if (sent != null && sent.equals(syncPayload())) {
            dirty = false;
            save();
        }
    }

    /**
     * The server's record ({@code PUT}'s or {@code GET /v1/relevance}'s {@code person}: {@code {rev, targets: {"<target>":
     * {snoozed_until?, show_less?, t, device}}}}): per target and field, the later {@code t} wins; a field absent from
     * the record keeps its value.
     */
    public void merge(JsonObject person) {
        try {
            synchronized (this) {
                if (person == null) return;
                JsonElement targets = person.get("targets");
                if (targets == null || !targets.isJsonObject()) return;
                List<String> touched = new ArrayList<String>();
                for (Map.Entry<String, JsonElement> en : targets.getAsJsonObject().entrySet()) {
                    if (!en.getValue().isJsonObject()) continue;
                    JsonObject in = en.getValue().getAsJsonObject();
                    long t = Util.num(in, "t", 0);
                    boolean any = false;
                    if (in.has("snoozed_until")) {
                        long[] old = snoozes.get(en.getKey());
                        if (old == null || t > old[1]) {
                            JsonElement u = in.get("snoozed_until");
                            long until = u != null && u.isJsonPrimitive() && u.getAsJsonPrimitive().isNumber() ? u.getAsLong() : 0;
                            snoozes.put(en.getKey(), new long[]{until, t});
                            any = true;
                        }
                    }
                    if (in.has("show_less")) {
                        long[] old = less.get(en.getKey());
                        if (old == null || t > old[1]) {
                            less.put(en.getKey(), new long[]{Math.max(0, Math.min(MAX_LESS, Util.num(in, "show_less", 0))), t});
                            any = true;
                        }
                    }
                    if (any) touched.add(en.getKey());
                }
                if (touched.isEmpty()) return;
                save();
                pending.addAll(touched);
            }
        } finally {
            fire();
        }
    }

    /**
     * A full read ({@code GET /v1/relevance}'s {@code person}): {@link #merge}, and since the plugin leaves ended snoozes
     * and cleared targets out of reads, a synced choice about a plugin target the record no longer lists is cleared here
     * too, unless a change of this device's still waits to be sent.
     */
    public void mergeFull(JsonObject person) {
        try {
            synchronized (this) {
                if (person == null) return;
                merge(person);
                if (dirty) return;
                JsonElement targets = person.get("targets");
                java.util.Set<String> listed = targets != null && targets.isJsonObject() ? targets.getAsJsonObject().keySet() : new java.util.HashSet<String>();
                List<String> touched = new ArrayList<String>();
                long now = clock.wallMs();
                for (Map.Entry<String, long[]> en : snoozes.entrySet()) {
                    if (en.getValue()[0] > now && !listed.contains(en.getKey()) && RelevanceSync.syncable(en.getKey())) {
                        en.getValue()[0] = 0;
                        touched.add(en.getKey());
                    }
                }
                for (Map.Entry<String, long[]> en : less.entrySet()) {
                    if (en.getValue()[0] > 0 && !listed.contains(en.getKey()) && RelevanceSync.syncable(en.getKey())) {
                        en.getValue()[0] = 0;
                        if (!touched.contains(en.getKey())) touched.add(en.getKey());
                    }
                }
                if (touched.isEmpty()) return;
                save();
                pending.addAll(touched);
            }
        } finally {
            fire();
        }
    }

    /** The device report's {@code pins}: every pinned target of both surfaces, without repeats. */
    public synchronized JsonArray reportPins() {
        JsonArray a = new JsonArray();
        List<String> seen = new ArrayList<String>();
        for (LinkedHashMap<String, Long> m : pins.values()) {
            for (String t : m.keySet()) {
                if (!seen.contains(t)) {
                    seen.add(t);
                    a.add(t);
                }
            }
        }
        return a;
    }

    /** The device report's {@code shown_now}: {@code {target: until}} still in force at {@code now}. */
    public synchronized JsonObject reportShownNow(long now) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Long> en : shownNow.entrySet()) if (en.getValue() > now) o.addProperty(en.getKey(), en.getValue());
        return o;
    }
}
