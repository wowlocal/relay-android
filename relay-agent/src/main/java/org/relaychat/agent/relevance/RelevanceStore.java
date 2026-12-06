package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The relevance engine's replicated inputs on this device (relevance design §3.6, §4.6, §4.7), per account:
 *
 * <ul>
 *   <li><b>Event log</b> per app: append-only {@code {id, t, type, widget?, props?, device}}, merged by id (a server copy
 *       replaces the local one: the server may have clamped its time), ordered by (t, id), a ring of {@link #MAX_EVENTS}
 *       events and {@link #MAX_AGE_MS}; props at most {@link #MAX_PROPS_BYTES} as JSON.</li>
 *   <li><b>State</b> per app: last write wins per key by (t, device); {@link #MAX_STATE_BYTES} per app,
 *       {@link #MAX_KEY_BYTES} per key (else {@code too_large}); a null value deletes (kept as a tombstone).</li>
 *   <li><b>Engagement</b>: this device's raw impressions and uses ({@code shown}, {@code tap}, {@code open},
 *       {@code action}) per app, never synced raw; reported as per-day aggregates ({@link #countersReport}), and the
 *       other devices' aggregates ({@link #mergeCounters}) read back as synthetic events, so {@code seen_count()} and
 *       the rest count every device.</li>
 *   <li><b>Outbox</b>: local events and state writes until the server acknowledges them ({@link #ack}); persisted, so
 *       they replay after a restart; event posts are idempotent by id.</li>
 * </ul>
 *
 * Files under {@code relay-apps/<account>/<app>/relevance/} ({@code events.json}, {@code state.json},
 * {@code engagement.json}) and {@code relay-apps/<account>/relevance-outbox.json}, {@code relevance-counters.json}.
 * A missing or corrupt file reads as empty. Thread-safe. Pure Java; the transport (P3) calls {@link #outbox},
 * {@link #ack}, {@link #mergeEvents}, {@link #mergeState}, {@link #mergeCounters}.
 */
public final class RelevanceStore {
    public static final int MAX_EVENTS = 500;
    public static final long MAX_AGE_MS = 90L * 86_400_000L;
    public static final int MAX_PROPS_BYTES = 256;
    public static final int MAX_STATE_BYTES = 32 * 1024;
    public static final int MAX_KEY_BYTES = 4 * 1024;
    /** Raw engagement kept on this device. */
    public static final int MAX_ENGAGEMENT = 1000;
    public static final long ENGAGEMENT_AGE_MS = 30L * 86_400_000L;
    /** Counters are reported at most this often (design §4.7: aggregates with up to 15 minutes' lag). */
    public static final long COUNTERS_EVERY_MS = 15L * 60_000L;
    /** A local event time more than this ahead of the clock is clamped (the server does the same on receipt). */
    public static final long FUTURE_SLACK_MS = 5L * 60_000L;

    static final String[] ENGAGEMENT_TYPES = {"shown", "tap", "open", "action"};

    /** A change listener: {@code app} whose inputs changed ({@code events}, {@code state}, {@code engagement}). */
    public interface Listener {
        void changed(String app, String kind);
    }

    private final FileStore files;
    private final String root;
    private final String device;
    private final Clock clock;
    private final Map<String, AppLog> apps = new HashMap<String, AppLog>();
    private final List<JsonObject> outbox = new ArrayList<JsonObject>();
    private JsonObject remoteCounters = new JsonObject();
    private long countersFlushedAt;
    private boolean countersDirty;
    private long idSeq;
    /** Store-wide, so an app's rev never repeats (not even after {@link #clear}). */
    private long revSeq;
    private TimeZone zone = TimeZone.getDefault();
    private volatile Listener listener;
    /** Changes made under the lock, told after it ({@link #fire}). */
    private final List<String[]> pending = new ArrayList<String[]>();

    private static final class AppLog {
        final TreeMap<String, JsonObject> events = new TreeMap<String, JsonObject>();
        final TreeMap<String, JsonObject> state = new TreeMap<String, JsonObject>();
        final List<JsonObject> engagement = new ArrayList<JsonObject>();
        long seq;
        long rev;
        String stateEtag;
        List<Object> plainEvents;
        Map<String, Object> plainState;
    }

    public RelevanceStore(FileStore files, String account, String device, Clock clock) {
        this.files = files;
        this.root = "relay-apps/" + account;
        // "bot" and "server" are reserved by the server (SPEC.md §7): never post as either.
        this.device = "bot".equals(device) || "server".equals(device) || device == null || device.isEmpty() ? "device-" + device : device;
        this.clock = clock;
        JsonObject o = Util.parseObject(files.read(root + "/relevance-outbox.json"));
        if (o != null && o.has("items") && o.get("items").isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray("items")) if (e.isJsonObject()) outbox.add(e.getAsJsonObject());
            idSeq = Util.num(o, "id_seq", 0);
        }
        JsonObject c = Util.parseObject(files.read(root + "/relevance-counters.json"));
        if (c != null) {
            if (c.has("remote") && c.get("remote").isJsonObject()) remoteCounters = c.getAsJsonObject("remote");
            countersFlushedAt = Util.num(c, "flushed_at", 0);
            countersDirty = Util.bool(c, "dirty", false);
        }
    }

    public synchronized void setListener(Listener l) {
        this.listener = l;
    }

    public String device() {
        return device;
    }

    // ---------- per-app files ----------

    private String dir(String app) {
        return root + "/" + app + "/relevance";
    }

    private AppLog log(String app) {
        AppLog l = apps.get(app);
        if (l != null) return l;
        l = new AppLog();
        JsonObject ev = Util.parseObject(files.read(dir(app) + "/events.json"));
        if (ev != null) {
            l.seq = Util.num(ev, "seq", 0);
            JsonElement list = ev.get("events");
            if (list != null && list.isJsonArray()) {
                for (JsonElement e : list.getAsJsonArray()) {
                    if (e.isJsonObject() && Util.str(e.getAsJsonObject(), "id") != null) l.events.put(Util.str(e.getAsJsonObject(), "id"), e.getAsJsonObject());
                }
            }
        }
        JsonObject st = Util.parseObject(files.read(dir(app) + "/state.json"));
        if (st != null && st.has("items") && st.get("items").isJsonObject()) {
            l.stateEtag = Util.str(st, "etag");
            for (Map.Entry<String, JsonElement> en : st.getAsJsonObject("items").entrySet()) if (en.getValue().isJsonObject()) l.state.put(en.getKey(), en.getValue().getAsJsonObject());
        }
        JsonObject en = Util.parseObject(files.read(dir(app) + "/engagement.json"));
        if (en != null && en.has("events") && en.get("events").isJsonArray()) {
            for (JsonElement e : en.getAsJsonArray("events")) if (e.isJsonObject()) l.engagement.add(e.getAsJsonObject());
        }
        apps.put(app, l);
        return l;
    }

    private void saveEvents(String app, AppLog l) {
        JsonObject o = new JsonObject();
        o.addProperty("seq", l.seq);
        JsonArray a = new JsonArray();
        for (JsonObject e : ordered(l)) a.add(e);
        o.add("events", a);
        files.write(dir(app) + "/events.json", Util.toBytes(o));
    }

    private void saveState(String app, AppLog l) {
        JsonObject items = new JsonObject();
        for (Map.Entry<String, JsonObject> en : l.state.entrySet()) items.add(en.getKey(), en.getValue());
        JsonObject o = new JsonObject();
        if (l.stateEtag != null) o.addProperty("etag", l.stateEtag);
        o.add("items", items);
        files.write(dir(app) + "/state.json", Util.toBytes(o));
    }

    private void saveEngagement(String app, AppLog l) {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (JsonObject e : l.engagement) a.add(e);
        o.add("events", a);
        files.write(dir(app) + "/engagement.json", Util.toBytes(o));
    }

    private void saveOutbox() {
        JsonObject o = new JsonObject();
        o.addProperty("id_seq", idSeq);
        JsonArray a = new JsonArray();
        for (JsonObject e : outbox) a.add(e);
        o.add("items", a);
        files.write(root + "/relevance-outbox.json", Util.toBytes(o));
    }

    private void saveCounters() {
        JsonObject o = new JsonObject();
        o.add("remote", remoteCounters);
        o.addProperty("flushed_at", countersFlushedAt);
        o.addProperty("dirty", countersDirty);
        files.write(root + "/relevance-counters.json", Util.toBytes(o));
    }

    /** Under the lock: the inputs moved; the listener hears it after the lock is released ({@link #fire}). */
    private void changed(String app, AppLog l, String kind) {
        l.rev = ++revSeq;
        if (kind.equals("events") || kind.equals("engagement") || kind.equals("counters")) l.plainEvents = null;
        if (kind.equals("state")) l.plainState = null;
        pending.add(new String[]{app, kind});
    }

    /**
     * Tells the listener what changed, never while holding this store's lock (the engine's listener takes the engine's
     * lock, and the engine reads the store under it: notifying under the lock would order the locks both ways). A call
     * nested in a locked one leaves it to the outer call.
     */
    private void fire() {
        if (Thread.holdsLock(this)) return;
        List<String[]> todo;
        synchronized (this) {
            if (pending.isEmpty()) return;
            todo = new ArrayList<String[]>(pending);
            pending.clear();
        }
        Listener li = listener;
        if (li != null) for (String[] x : todo) li.changed(x[0], x[1]);
    }

    static final Comparator<JsonObject> ORDER = new Comparator<JsonObject>() {
        @Override
        public int compare(JsonObject a, JsonObject b) {
            int c = Double.compare(t(a), t(b));
            if (c != 0) return c;
            String ia = Util.str(a, "id"), ib = Util.str(b, "id");
            return Relex.compareScalars(ia != null ? ia : "", ib != null ? ib : "");
        }
    };

    static double t(JsonObject e) {
        JsonElement t = e.get("t");
        return t != null && t.isJsonPrimitive() && t.getAsJsonPrimitive().isNumber() ? t.getAsDouble() : Double.NaN;
    }

    private static List<JsonObject> ordered(AppLog l) {
        List<JsonObject> out = new ArrayList<JsonObject>(l.events.values());
        Collections.sort(out, ORDER);
        return out;
    }

    /** The ring: older than 90 days goes, then the oldest beyond 500. */
    private boolean trim(AppLog l) {
        long now = clock.wallMs();
        boolean any = false;
        List<JsonObject> all = ordered(l);
        int keepFrom = 0;
        for (int i = 0; i < all.size(); i++) if (t(all.get(i)) < now - MAX_AGE_MS) keepFrom = i + 1;
        keepFrom = Math.max(keepFrom, all.size() - MAX_EVENTS);
        for (int i = 0; i < keepFrom; i++) {
            l.events.remove(Util.str(all.get(i), "id"));
            any = true;
        }
        return any;
    }

    /**
     * {@code <device>:<seq>-<random>} within the server's id alphabet {@code [A-Za-z0-9_.:-]{1,80}}: events order by
     * (t, id), so a device's own events in one millisecond keep the order they happened in (the sequence is persisted).
     */
    private String newId() {
        idSeq++;
        String seq = Long.toString(idSeq);
        StringBuilder pad = new StringBuilder();
        for (int i = seq.length(); i < 12; i++) pad.append('0');
        return safeDevice() + ":" + pad + seq + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String safeDevice() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < device.length() && sb.length() < 40; i++) {
            char c = device.charAt(i);
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' ? c : '_');
        }
        return sb.length() > 0 ? sb.toString() : "device";
    }

    // ---------- events ----------

    /**
     * Appends a local event (a page's {@code relay.event}, a task's lifecycle, the person's snooze or dismiss): into
     * the log at once and into the outbox. Null when refused: an empty type, or props over 256 bytes.
     */
    public JsonObject append(String app, String type, String widget, JsonObject props) {
        try {
            synchronized (this) {
                return append(app, type, widget, props, clock.wallMs());
            }
        } finally {
            fire();
        }
    }

    /** {@link #append} at a given time (clamped to now + 5 minutes). */
    public JsonObject append(String app, String type, String widget, JsonObject props, long t) {
        try {
            synchronized (this) {
                if (app == null || type == null || type.isEmpty()) return null;
                if (props != null && Util.toBytes(props).length > MAX_PROPS_BYTES) return null;
                long now = clock.wallMs();
                JsonObject e = new JsonObject();
                e.addProperty("id", newId());
                e.addProperty("t", Math.min(t, now + FUTURE_SLACK_MS));
                e.addProperty("type", type);
                if (widget != null && !widget.isEmpty()) e.addProperty("widget", widget);
                if (props != null && props.size() > 0) e.add("props", props.deepCopy());
                e.addProperty("device", device);
                AppLog l = log(app);
                l.events.put(Util.str(e, "id"), e);
                trim(l);
                saveEvents(app, l);
                JsonObject item = new JsonObject();
                item.addProperty("kind", "event");
                item.addProperty("id", Util.str(e, "id"));
                item.addProperty("app", app);
                item.add("event", e.deepCopy());
                outbox.add(item);
                saveOutbox();
                changed(app, l, "events");
                return e.deepCopy();
            }
        } finally {
            fire();
        }
    }

    /** {@link #mergeEvents(String, JsonArray, long, boolean)} without a reset. */
    public int mergeEvents(String app, JsonArray events, long seq) {
        try {
            synchronized (this) {
                return mergeEvents(app, events, seq, false);
            }
        } finally {
            fire();
        }
    }

    /**
     * The server's log after a sequence number ({@code GET /v1/apps/{id}/events?after=} → {@code {seq, events,
     * reset}}): a union by id, the server's copy replacing a local one. {@code reset}: the device's {@code after} left
     * the server's ring, so the answer is the whole log and replaces the local copy (events still waiting in the outbox
     * stay). Returns how many events were new or changed.
     */
    public int mergeEvents(String app, JsonArray events, long seq, boolean reset) {
        try {
            synchronized (this) {
                AppLog l = log(app);
                int n = 0;
                if (reset) {
                    List<String> keep = new ArrayList<String>();
                    if (events != null) for (JsonElement el : events) if (el.isJsonObject() && Util.str(el.getAsJsonObject(), "id") != null) keep.add(Util.str(el.getAsJsonObject(), "id"));
                    for (JsonObject o : outbox) if ("event".equals(Util.str(o, "kind")) && app.equals(Util.str(o, "app"))) keep.add(Util.str(o, "id"));
                    for (String id : new ArrayList<String>(l.events.keySet())) {
                        if (!keep.contains(id)) {
                            l.events.remove(id);
                            n++;
                        }
                    }
                    l.seq = seq;
                }
                if (events != null) {
                    for (JsonElement el : events) {
                        if (!el.isJsonObject()) continue;
                        JsonObject e = el.getAsJsonObject();
                        String id = Util.str(e, "id");
                        if (id == null || Util.str(e, "type") == null || Double.isNaN(t(e))) continue;
                        JsonObject old = l.events.get(id);
                        if (old != null && old.equals(e)) continue;
                        l.events.put(id, e.deepCopy());
                        n++;
                    }
                }
                boolean trimmed = trim(l);
                boolean seqMoved = seq > l.seq || reset;
                if (seqMoved) l.seq = seq;
                if (n > 0 || trimmed || seqMoved) saveEvents(app, l);
                if (n > 0 || trimmed) changed(app, l, "events");
                return n;
            }
        } finally {
            fire();
        }
    }

    /** The last server sequence merged (for {@code ?after=}). */
    /** Debug: per app {events, seq, state_etag} (a footprint the P5 smoke compares before and after). */
    public synchronized JsonObject debugFootprint() {
        JsonObject o = new JsonObject();
        for (String app : new java.util.TreeSet<String>(apps.keySet())) {
            JsonObject x = new JsonObject();
            x.addProperty("events", eventList(app).size());
            x.addProperty("seq", eventsSeq(app));
            x.addProperty("state_etag", stateEtag(app));
            o.add(app, x);
        }
        return o;
    }

    public synchronized long eventsSeq(String app) {
        return log(app).seq;
    }

    /** The app's semantic events in (t, id) order, as JSON copies. */
    public synchronized List<JsonObject> eventList(String app) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : ordered(log(app))) out.add(e.deepCopy());
        return out;
    }

    /**
     * What the evaluator reads: the semantic log plus engagement (this device's raw events and the other devices'
     * aggregates as synthetic events), as plain values in (t, id) order. Cached until the app's inputs change; do not
     * modify.
     */
    public synchronized List<Object> events(String app) {
        AppLog l = log(app);
        if (l.plainEvents != null) return l.plainEvents;
        List<JsonObject> all = ordered(l);
        all.addAll(l.engagement);
        all.addAll(remoteEngagement(app));
        Collections.sort(all, ORDER);
        List<Object> out = new ArrayList<Object>(all.size());
        for (JsonObject e : all) out.add(Relex.fromJson(e));
        l.plainEvents = Collections.unmodifiableList(out);
        return l.plainEvents;
    }

    /** Bumps on every change of the app's inputs (events, state, engagement): part of the engine's cache key. */
    public synchronized long rev(String app) {
        return log(app).rev;
    }

    // ---------- state ----------

    /**
     * Writes a key of the app's synced state ({@code relay.state.set}; null deletes): null when written,
     * {@code "too_large"} when the value is over 4 KB or the app's state would be over 32 KB.
     */
    public String putState(String app, String key, JsonElement value) {
        try {
            synchronized (this) {
                if (app == null || key == null || key.isEmpty()) return "bad_key";
                JsonElement v = value != null ? value : JsonNull.INSTANCE;
                if (Util.toBytes(v).length > MAX_KEY_BYTES) return "too_large";
                AppLog l = log(app);
                int total = 0;
                for (Map.Entry<String, JsonObject> en : l.state.entrySet()) {
                    if (en.getKey().equals(key)) continue;
                    JsonElement ev = en.getValue().get("value");
                    if (ev != null && !ev.isJsonNull()) total += Util.toBytes(ev).length + Util.utf8(en.getKey()).length;
                }
                if (!v.isJsonNull() && total + Util.toBytes(v).length + Util.utf8(key).length > MAX_STATE_BYTES) return "too_large";
                long now = clock.wallMs();
                JsonObject old = l.state.get(key);
                long t = old != null ? Math.max(now, Util.num(old, "t", 0) + 1) : now; // a local write is always the newest here
                JsonObject entry = new JsonObject();
                entry.add("value", v.deepCopy());
                entry.addProperty("t", t);
                entry.addProperty("device", device);
                l.state.put(key, entry);
                saveState(app, l);
                String id = "state:" + app + ":" + key;
                for (int i = outbox.size() - 1; i >= 0; i--) if (id.equals(Util.str(outbox.get(i), "id"))) outbox.remove(i);
                JsonObject item = new JsonObject();
                item.addProperty("kind", "state");
                item.addProperty("id", id);
                item.addProperty("app", app);
                item.addProperty("key", key);
                item.add("value", v.deepCopy());
                item.addProperty("t", t);
                item.addProperty("device", device);
                outbox.add(item);
                saveOutbox();
                changed(app, l, "state");
                return null;
            }
        } finally {
            fire();
        }
    }

    /** {@link #mergeState(String, JsonObject, String)} without an etag. */
    public int mergeState(String app, JsonObject items) {
        try {
            synchronized (this) {
                return mergeState(app, items, null);
            }
        } finally {
            fire();
        }
    }

    /**
     * The server's state ({@code GET /v1/apps/{id}/state} → {@code {etag, items: {key: {value, t, device}}}}, or one
     * PUT's {@code item}): per key the newer by (t, device) wins (a tie goes to the larger device id), so writes from
     * two devices settle the same everywhere. Returns how many keys changed.
     */
    public int mergeState(String app, JsonObject server, String etag) {
        try {
            synchronized (this) {
                if (server == null) return 0;
                AppLog l = log(app);
                if (etag != null && !etag.equals(l.stateEtag)) {
                    l.stateEtag = etag;
                    saveState(app, l);
                }
                int n = 0;
                for (Map.Entry<String, JsonElement> en : server.entrySet()) {
                    if (!en.getValue().isJsonObject()) continue;
                    JsonObject in = en.getValue().getAsJsonObject();
                    JsonObject old = l.state.get(en.getKey());
                    if (old != null && !newer(in, old)) continue;
                    JsonObject entry = new JsonObject();
                    entry.add("value", in.has("value") ? in.get("value").deepCopy() : JsonNull.INSTANCE);
                    entry.addProperty("t", Util.num(in, "t", 0));
                    entry.addProperty("device", Util.str(in, "device") != null ? Util.str(in, "device") : "");
                    if (old != null && old.equals(entry)) continue;
                    l.state.put(en.getKey(), entry);
                    n++;
                }
                if (n > 0) {
                    saveState(app, l);
                    changed(app, l, "state");
                }
                return n;
            }
        } finally {
            fire();
        }
    }

    static boolean newer(JsonObject a, JsonObject b) {
        long ta = Util.num(a, "t", 0), tb = Util.num(b, "t", 0);
        if (ta != tb) return ta > tb;
        String da = Util.str(a, "device"), db = Util.str(b, "device");
        return Relex.compareScalars(da != null ? da : "", db != null ? db : "") > 0;
    }

    /** The server's state etag last merged (compare with {@code GET /v1/relevance} {@code state_etag}); null: none. */
    public synchronized String stateEtag(String app) {
        return log(app).stateEtag;
    }

    /** The app's state as plain values (deleted keys left out). Cached; do not modify. */
    public synchronized Map<String, Object> state(String app) {
        AppLog l = log(app);
        if (l.plainState != null) return l.plainState;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, JsonObject> en : l.state.entrySet()) {
            JsonElement v = en.getValue().get("value");
            if (v != null && !v.isJsonNull()) out.put(en.getKey(), Relex.fromJson(v));
        }
        l.plainState = Collections.unmodifiableMap(out);
        return l.plainState;
    }

    // ---------- engagement ----------

    /** A tile of the app's widget was on screen for a second (once per appearance; the host decides). */
    public void recordSeen(String app, String widget) {
        try {
            synchronized (this) {
                recordEngagement(app, widget, "shown");
            }
        } finally {
            fire();
        }
    }

    /** The person used the widget: {@code tap}, {@code open} or {@code action}. */
    public void recordUsed(String app, String widget, String kind) {
        try {
            synchronized (this) {
                recordEngagement(app, widget, "tap".equals(kind) || "action".equals(kind) ? kind : "open");
            }
        } finally {
            fire();
        }
    }

    private void recordEngagement(String app, String widget, String type) {
        if (app == null) return;
        AppLog l = log(app);
        long now = clock.wallMs();
        JsonObject e = new JsonObject();
        idSeq++;
        e.addProperty("id", safeDevice() + ":e" + idSeq);
        e.addProperty("t", now);
        e.addProperty("type", type);
        if (widget != null && !widget.isEmpty()) e.addProperty("widget", widget);
        l.engagement.add(e);
        Collections.sort(l.engagement, ORDER);
        int from = 0;
        for (int i = 0; i < l.engagement.size(); i++) if (t(l.engagement.get(i)) < now - ENGAGEMENT_AGE_MS) from = i + 1;
        from = Math.max(from, l.engagement.size() - MAX_ENGAGEMENT);
        if (from > 0) l.engagement.subList(0, from).clear();
        saveEngagement(app, l);
        countersDirty = true;
        saveCounters();
        changed(app, l, "engagement");
    }

    /** The device's zone: counters are kept by local date (SPEC.md §7). */
    public void setZone(TimeZone zone) {
        try {
            synchronized (this) {
                if (zone == null || zone.getID().equals(this.zone.getID())) return;
                this.zone = zone;
                for (String app : new ArrayList<String>(apps.keySet())) changed(app, log(app), "counters");
            }
        } finally {
            fire();
        }
    }

    private String localDate(long t) {
        Calendar c = Calendar.getInstance(zone);
        c.setTimeInMillis(t);
        return c.get(Calendar.YEAR) + "-" + pad(c.get(Calendar.MONTH) + 1) + "-" + pad(c.get(Calendar.DAY_OF_MONTH));
    }

    private static String pad(int n) {
        return n < 10 ? "0" + n : Integer.toString(n);
    }

    /** The last millisecond of a local date ("YYYY-MM-DD"); -1 when it is not a date. */
    private long endOfDate(String date) {
        try {
            String[] p = date.split("-");
            Calendar c = Calendar.getInstance(zone);
            c.clear();
            c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1, Integer.parseInt(p[2]), 0, 0, 0);
            c.add(Calendar.DAY_OF_MONTH, 1);
            return c.getTimeInMillis() - 1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    static String target(String app, String widget) {
        return widget != null && !widget.isEmpty() ? "widget:" + app + "/" + widget : "app:" + app;
    }

    /**
     * This device's engagement for the device report ({@code PUT /v1/relevance/device}, SPEC.md §7): {@code
     * {"<target>": {days: {"YYYY-MM-DD": {seen, used}}, last_seen, last_used}}}, days the device's local dates.
     */
    public synchronized JsonObject countersReport() {
        JsonObject out = new JsonObject();
        List<String> names = new ArrayList<String>(apps.keySet());
        for (String app : files.list(root)) if (!names.contains(app) && files.exists(dir(app) + "/engagement.json")) names.add(app);
        Collections.sort(names);
        for (String app : names) {
            AppLog l = log(app);
            for (JsonObject e : l.engagement) {
                String key = target(app, Util.str(e, "widget"));
                long t = (long) t(e);
                if (!out.has(key)) {
                    JsonObject c = new JsonObject();
                    c.add("days", new JsonObject());
                    out.add(key, c);
                }
                JsonObject c = out.getAsJsonObject(key);
                JsonObject days = c.getAsJsonObject("days");
                String day = localDate(t);
                if (!days.has(day)) {
                    JsonObject d = new JsonObject();
                    d.addProperty("seen", 0);
                    d.addProperty("used", 0);
                    days.add(day, d);
                }
                JsonObject d = days.getAsJsonObject(day);
                boolean seen = "shown".equals(Util.str(e, "type"));
                d.addProperty(seen ? "seen" : "used", Util.num(d, seen ? "seen" : "used", 0) + 1);
                String last = seen ? "last_seen" : "last_used";
                c.addProperty(last, Math.max(t, Util.num(c, last, 0)));
            }
        }
        return out;
    }

    /** The counters changed since the last report and 15 minutes have passed. */
    public synchronized boolean countersDue() {
        return countersDirty && clock.wallMs() - countersFlushedAt >= COUNTERS_EVERY_MS;
    }

    /** The report carrying {@link #countersReport} was accepted. */
    public synchronized void countersFlushed() {
        countersDirty = false;
        countersFlushedAt = clock.wallMs();
        saveCounters();
    }

    /**
     * The other devices' counters ({@code GET /v1/relevance} {@code devices: [{device, counters}]}). Each device's
     * record replaces its previous one; this device's own is ignored; a device no longer listed is dropped.
     */
    public void mergeCounters(JsonArray devices) {
        try {
            synchronized (this) {
                if (devices == null) return;
                JsonObject next = new JsonObject();
                for (JsonElement el : devices) {
                    if (!el.isJsonObject()) continue;
                    JsonObject d = el.getAsJsonObject();
                    // GET /v1/relevance lists {device: {id, name, form, platform, tz}, counters, …}; a bare id reads the same.
                    String id = Util.str(d, "device");
                    if (id == null && d.get("device") != null && d.get("device").isJsonObject()) id = Util.str(d.getAsJsonObject("device"), "id");
                    JsonElement c = d.get("counters");
                    if (id == null || id.equals(device) || c == null || !c.isJsonObject()) continue;
                    next.add(id, c.deepCopy());
                }
                if (next.equals(remoteCounters)) return;
                List<String> touched = new ArrayList<String>();
                for (JsonObject side : new JsonObject[]{remoteCounters, next}) {
                    for (Map.Entry<String, JsonElement> dev : side.entrySet()) {
                        if (!dev.getValue().isJsonObject()) continue;
                        for (String key : dev.getValue().getAsJsonObject().keySet()) {
                            String app = appOf(key);
                            if (app != null && !touched.contains(app)) touched.add(app);
                        }
                    }
                }
                remoteCounters = next;
                saveCounters();
                for (String app : touched) changed(app, log(app), "counters");
            }
        } finally {
            fire();
        }
    }

    /** The app of a target key ({@code widget:<app>/<widget>}, {@code app:<app>}); null for others. */
    static String appOf(String target) {
        if (target.startsWith("widget:")) {
            int slash = target.indexOf('/');
            return slash > 7 ? target.substring(7, slash) : null;
        }
        return target.startsWith("app:") ? target.substring(4) : null;
    }

    static String widgetOf(String target) {
        int slash = target.indexOf('/');
        return target.startsWith("widget:") && slash > 0 ? target.substring(slash + 1) : null;
    }

    /**
     * The other devices' counts as events (SPEC.md §7): a day's {@code seen} as {@code shown} events and its {@code
     * used} as {@code tap} events, all at that day's last instant, or at {@code last_seen} / {@code last_used} on the
     * day that holds it (so today's counts are in the past). Deterministic for the same aggregates.
     */
    private List<JsonObject> remoteEngagement(String app) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        List<String> devices = new ArrayList<String>(remoteCounters.keySet());
        Collections.sort(devices);
        for (String dev : devices) {
            JsonElement perDev = remoteCounters.get(dev);
            if (!perDev.isJsonObject()) continue;
            for (Map.Entry<String, JsonElement> tg : perDev.getAsJsonObject().entrySet()) {
                if (!app.equals(appOf(tg.getKey())) || !tg.getValue().isJsonObject()) continue;
                JsonObject c = tg.getValue().getAsJsonObject();
                JsonElement days = c.get("days");
                if (days == null || !days.isJsonObject()) continue;
                long lastSeen = Util.num(c, "last_seen", -1), lastUsed = Util.num(c, "last_used", -1);
                String seenDay = lastSeen >= 0 ? localDate(lastSeen) : null, usedDay = lastUsed >= 0 ? localDate(lastUsed) : null;
                String widget = widgetOf(tg.getKey());
                for (Map.Entry<String, JsonElement> d : days.getAsJsonObject().entrySet()) {
                    if (!d.getValue().isJsonObject()) continue;
                    long end = endOfDate(d.getKey());
                    if (end < 0) continue;
                    JsonObject n = d.getValue().getAsJsonObject();
                    at(out, dev, widget, "shown", d.getKey(), (int) Math.min(1000, Util.num(n, "seen", 0)), d.getKey().equals(seenDay) ? lastSeen : end);
                    at(out, dev, widget, "tap", d.getKey(), (int) Math.min(1000, Util.num(n, "used", 0)), d.getKey().equals(usedDay) ? lastUsed : end);
                }
            }
        }
        return out;
    }

    private static void at(List<JsonObject> out, String dev, String widget, String type, String day, int n, long t) {
        for (int i = 1; i <= n; i++) {
            JsonObject e = new JsonObject();
            e.addProperty("id", dev + "~" + type + "~" + (widget != null ? widget : "") + "~" + day + "~" + i);
            e.addProperty("t", t);
            e.addProperty("type", type);
            if (widget != null) e.addProperty("widget", widget);
            e.addProperty("device", dev);
            out.add(e);
        }
    }

    // ---------- outbox ----------

    /**
     * What waits for the server, oldest first: {@code {kind: "event", id, app, event}} ({@code POST
     * /v1/apps/{app}/events}, idempotent by id) and {@code {kind: "state", id, app, key, value, t, device}} ({@code PUT
     * /v1/apps/{app}/state/{key}}). Copies.
     */
    public synchronized List<JsonObject> outbox() {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject o : outbox) out.add(o.deepCopy());
        return out;
    }

    /** The server accepted these outbox ids (events: accepted or duplicates). */
    public synchronized void ack(List<String> ids) {
        boolean any = false;
        for (int i = outbox.size() - 1; i >= 0; i--) {
            if (ids.contains(Util.str(outbox.get(i), "id"))) {
                outbox.remove(i);
                any = true;
            }
        }
        if (any) saveOutbox();
    }

    // ---------- reset ----------

    /** Reset Data for one app (design §7.5): its log, state and engagement, and what of it waits in the outbox. */
    public void clear(String app) {
        try {
            synchronized (this) {
                files.delete(dir(app));
                apps.remove(app);
                for (int i = outbox.size() - 1; i >= 0; i--) if (app.equals(Util.str(outbox.get(i), "app"))) outbox.remove(i);
                saveOutbox();
                AppLog l = log(app);
                changed(app, l, "events");
                changed(app, l, "state");
            }
        } finally {
            fire();
        }
    }
}
