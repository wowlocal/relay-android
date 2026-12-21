package org.relaychat.agent.home;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Home Screen list bindings (docs/relay-location-widgets.md; port of iOS {@code RelayHomeRows}): a home {@code list}
 * card's rows may carry an id, a second line, a position (lat/lon) and their own link; the card may declare how the
 * phone orders and filters them ({@code bind}: by distance from the phone, by the rows' state, a limit, distance and
 * walking time shown) and one per-row action ({@code action}: a toggle or a counter) whose state the person changes on
 * the widget ({@code row_state}, synced through the scoreboard's exactly-once queue). Nothing here is about a kind of
 * place or item. Pure: the location comes in; it never leaves the phone.
 */
public final class HomeRows {
    public static final int MAX_ROWS = 30;
    /** A counter without a max stops here (the server's clamp). */
    public static final long MAX_COUNT = 9999;

    /** A row's state value: a toggle's bool or a counter's whole number. */
    public static final class Value {
        public final boolean isBool;
        public final boolean bool;
        public final long number;

        private Value(boolean isBool, boolean bool, long number) {
            this.isBool = isBool;
            this.bool = bool;
            this.number = number;
        }

        public static Value of(boolean b) {
            return new Value(true, b, 0);
        }

        public static Value of(long n) {
            return new Value(false, false, n);
        }

        static Value fromJson(JsonElement e) {
            if (e == null || !e.isJsonPrimitive()) return null;
            JsonPrimitive p = e.getAsJsonPrimitive();
            if (p.isBoolean()) return of(p.getAsBoolean());
            if (p.isNumber()) return of((long) p.getAsDouble());
            return null;
        }

        public JsonPrimitive toJson() {
            return isBool ? new JsonPrimitive(bool) : new JsonPrimitive(number);
        }

        /** A toggle on, a counter not 0. */
        public boolean isOn() {
            return isBool ? bool : number != 0;
        }

        public long asNumber() {
            return isBool ? (bool ? 1 : 0) : number;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Value)) return false;
            Value v = (Value) o;
            return v.isBool == isBool && v.bool == bool && v.number == number;
        }

        @Override
        public int hashCode() {
            return (isBool ? 1 : 0) * 31 + (bool ? 7 : 0) + (int) number;
        }

        @Override
        public String toString() {
            return isBool ? String.valueOf(bool) : String.valueOf(number);
        }
    }

    public static final class Link {
        public final String url;
        /** {@code in_app} (default), {@code external}, {@code app}. */
        public final String open;
        /** Opened when {@link #url} cannot be (an app link with its app missing). */
        public final String fallback;

        public Link(String url, String open, String fallback) {
            this.url = url;
            this.open = open != null ? open : "in_app";
            this.fallback = fallback;
        }
    }

    public static final class Row {
        public final String id;
        public final String label;
        public final String value;
        public final String detail;
        public final String tone;
        public final Double lat;
        public final Double lon;
        public final Link link;

        Row(String id, String label, String value, String detail, String tone, Double lat, Double lon, Link link) {
            this.id = id;
            this.label = label;
            this.value = value;
            this.detail = detail;
            this.tone = tone;
            this.lat = lat;
            this.lon = lon;
            this.link = link;
        }
    }

    public static final class Action {
        public final boolean toggle;
        public final String key;
        public final String label;
        public final String onLabel;
        public final long step;
        public final long min;
        public final Long max;

        Action(boolean toggle, String key, String label, String onLabel, long step, long min, Long max) {
            this.toggle = toggle;
            this.key = key;
            this.label = label;
            this.onLabel = onLabel;
            this.step = step;
            this.min = min;
            this.max = max;
        }
    }

    /** A row drawn: its index in the list and the straight-line metres from the phone (null: no fix or no position). */
    public static final class Drawn {
        public final Row row;
        public final int index;
        public final Double meters;

        Drawn(Row row, int index, Double meters) {
            this.row = row;
            this.index = index;
            this.meters = meters;
        }

        /** The walking metres and minutes, or null. */
        public double[] walk() {
            return meters == null ? null : Walk.estimate(meters);
        }
    }

    /** One tap's op on a row: set a state key, or add to it. */
    public static final class Op {
        public final String row;
        public final String key;
        public final Value set;
        public final Long add;

        public Op(String row, String key, Value set, Long add) {
            this.row = row;
            this.key = key;
            this.set = set;
            this.add = add;
        }

        /** The tap of {@code action} on {@code row}: a toggle flips it (as a set), a counter adds its step. */
        public static Op tap(Action action, String row, Value current) {
            if (action.toggle) return new Op(row, action.key, Value.of(!(current != null && current.isOn())), null);
            return new Op(row, action.key, null, action.step);
        }

        /** What sets the value back to {@code before}. */
        public static Op undo(String row, String key, Value before) {
            return new Op(row, key, before, null);
        }
    }

    public final String title;
    public final String caption;
    public final List<Row> rows;
    public final boolean sortByDistance;
    public final Map<String, Value> filter;
    public final Integer limit;
    public final boolean showDistance;
    public final boolean showWalk;
    public final Action action;
    /** row id → key → value. */
    public final Map<String, Map<String, Value>> state;

    private HomeRows(String title, String caption, List<Row> rows, boolean sortByDistance, Map<String, Value> filter, Integer limit,
                     boolean showDistance, boolean showWalk, Action action, Map<String, Map<String, Value>> state) {
        this.title = title;
        this.caption = caption;
        this.rows = rows;
        this.sortByDistance = sortByDistance;
        this.filter = filter;
        this.limit = limit;
        this.showDistance = showDistance;
        this.showWalk = showWalk;
        this.action = action;
        this.state = state;
    }

    public boolean isBound() {
        return sortByDistance || !filter.isEmpty() || limit != null || showDistance || showWalk || action != null;
    }

    public boolean needsLocation() {
        return sortByDistance || showDistance || showWalk;
    }

    private static String text(JsonElement e) {
        if (e == null || !e.isJsonPrimitive()) return null;
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isBoolean()) return null;
        String s = p.isNumber() ? p.getAsNumber().toString() : p.getAsString();
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    private static Double number(JsonElement e) {
        if (e == null || !e.isJsonPrimitive()) return null;
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isNumber()) return p.getAsDouble();
        if (p.isString()) {
            try {
                return Double.parseDouble(p.getAsString().trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    private static JsonObject obj(JsonObject o, String key) {
        JsonElement e = o != null ? o.get(key) : null;
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    /** A {@code list} card's fields with bindings, or null for a plain list (drawn as before). */
    public static HomeRows parse(JsonObject f) {
        if (f == null) return null;
        JsonObject bind = obj(f, "bind");
        if (bind == null) bind = new JsonObject();
        Action action = null;
        JsonObject a = obj(f, "action");
        if (a != null) {
            String type = text(a.get("type"));
            String key = text(a.get("key"));
            if (key != null && ("toggle".equals(type) || "counter".equals(type))) {
                boolean toggle = "toggle".equals(type);
                String label = text(a.get("label"));
                Double step = number(a.get("step"));
                Double min = number(a.get("min"));
                Double max = number(a.get("max"));
                action = new Action(toggle, key, label != null ? label : (toggle ? "✓" : "+1"), text(a.get("on_label")),
                        Math.max(1, step != null ? step.longValue() : 1), min != null ? min.longValue() : 0, max != null ? max.longValue() : null);
            }
        }
        Set<String> show = new HashSet<String>();
        JsonElement se = bind.get("show");
        if (se != null && se.isJsonArray()) for (JsonElement x : se.getAsJsonArray()) if (text(x) != null) show.add(text(x));
        Map<String, Value> filter = new LinkedHashMap<String, Value>();
        JsonObject fo = obj(bind, "filter");
        if (fo != null) for (Map.Entry<String, JsonElement> e : fo.entrySet()) {
            Value v = Value.fromJson(e.getValue());
            if (v != null) filter.put(e.getKey(), v);
        }
        List<Row> rows = new ArrayList<Row>();
        Set<String> seen = new HashSet<String>();
        JsonElement re = f.get("rows");
        if (re != null && re.isJsonArray()) {
            JsonArray arr = re.getAsJsonArray();
            for (int i = 0; i < arr.size() && rows.size() < MAX_ROWS; i++) {
                JsonElement x = arr.get(i);
                if (!x.isJsonObject()) continue;
                JsonObject r = x.getAsJsonObject();
                String label = text(r.get("label"));
                if (label == null) continue;
                String id = text(r.get("id"));
                if (id == null) id = "row-" + i;
                if (!seen.add(id)) continue;
                Double lat = number(r.get("lat"));
                Double lon = number(r.get("lon"));
                if (lat == null || lon == null || lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                    lat = null;
                    lon = null;
                }
                Link link = null;
                JsonElement le = r.get("link");
                if (le != null && le.isJsonPrimitive() && text(le) != null) {
                    link = new Link(text(le), "in_app", null);
                } else if (le != null && le.isJsonObject() && text(le.getAsJsonObject().get("url")) != null) {
                    JsonObject lo = le.getAsJsonObject();
                    link = new Link(text(lo.get("url")), text(lo.get("open")), text(lo.get("fallback")));
                }
                rows.add(new Row(id, label, text(r.get("value")), text(r.get("detail")), text(r.get("state")), lat, lon, link));
            }
        }
        Map<String, Map<String, Value>> state = new LinkedHashMap<String, Map<String, Value>>();
        JsonObject so = obj(f, "row_state");
        if (so != null) for (Map.Entry<String, JsonElement> e : so.entrySet()) {
            Map<String, Value> values = new LinkedHashMap<String, Value>();
            if (e.getValue().isJsonObject()) for (Map.Entry<String, JsonElement> kv : e.getValue().getAsJsonObject().entrySet()) {
                Value v = Value.fromJson(kv.getValue());
                if (v != null) values.put(kv.getKey(), v);
            }
            state.put(e.getKey(), values);
        }
        Double limit = number(bind.get("limit"));
        HomeRows out = new HomeRows(text(f.get("title")), text(f.get("caption")), Collections.unmodifiableList(rows),
                "distance".equals(text(bind.get("sort"))), filter, limit != null ? Math.max(1, limit.intValue()) : null,
                show.contains("distance"), show.contains("walk"), action, state);
        return out.isBound() ? out : null;
    }

    public Value value(String row, String key) {
        Map<String, Value> m = state.get(row);
        return m != null ? m.get(key) : null;
    }

    public Row row(String id) {
        for (Row r : rows) if (r.id.equals(id)) return r;
        return null;
    }

    /** The row's state matches the filter (missing state is false / 0). */
    public boolean passes(Row row) {
        for (Map.Entry<String, Value> e : filter.entrySet()) {
            Value have = value(row.id, e.getKey());
            Value want = e.getValue();
            if (want.isBool) {
                if ((have != null && have.isOn()) != want.bool) return false;
            } else if ((have != null ? have.asNumber() : 0) != want.number) {
                return false;
            }
        }
        return true;
    }

    public int hiddenCount() {
        int n = 0;
        for (Row r : rows) if (!passes(r)) n++;
        return n;
    }

    /**
     * The rows to draw, in order: filtered, then nearest first (rows without a position last, in list order) when the
     * card sorts by distance and there is a fix ({lat, lon}), at most {@code limit} and {@code cap} (≤ 0: no cap).
     */
    public List<Drawn> drawn(double[] fix, int cap) {
        List<Drawn> out = new ArrayList<Drawn>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (!passes(r)) continue;
            Double m = fix != null && r.lat != null ? Walk.distance(fix[0], fix[1], r.lat, r.lon) : null;
            out.add(new Drawn(r, i, m));
        }
        if (sortByDistance && fix != null) {
            Collections.sort(out, new Comparator<Drawn>() {
                @Override
                public int compare(Drawn a, Drawn b) {
                    if (a.meters != null && b.meters != null) {
                        int c = Double.compare(a.meters, b.meters);
                        return c != 0 ? c : Integer.compare(a.index, b.index);
                    }
                    if (a.meters != null) return -1;
                    if (b.meters != null) return 1;
                    return Integer.compare(a.index, b.index);
                }
            });
        }
        int n = out.size();
        if (limit != null) n = Math.min(n, limit);
        if (cap > 0) n = Math.min(n, cap);
        return new ArrayList<Drawn>(out.subList(0, n));
    }

    /** {@code fields} with one op applied (the optimistic copy of a person's tap; the server does the same). */
    public static JsonObject apply(String row, String key, Value set, Long add, Action action, JsonObject fields) {
        if (fields == null) return null;
        JsonObject out = fields.deepCopy();
        JsonObject all = obj(out, "row_state");
        if (all == null) {
            all = new JsonObject();
            out.add("row_state", all);
        }
        JsonObject values = obj(all, row);
        if (values == null) {
            values = new JsonObject();
            all.add(row, values);
        }
        if (set != null) {
            values.add(key, set.toJson());
        } else if (add != null) {
            Value cur = Value.fromJson(values.get(key));
            long next = (cur != null ? cur.asNumber() : 0) + add;
            next = Math.max(action != null ? action.min : 0, next);
            // The server's cap: an action's max, else 9999 (as a scoreboard's).
            next = Math.min(action != null && action.max != null ? action.max : MAX_COUNT, next);
            values.addProperty(key, next);
        }
        return out;
    }

    /** Distances and the walking estimate: straight line (haversine) × 1.25 for streets, at 4.8 km/h. */
    public static final class Walk {
        public static final double DETOUR = 1.25;
        public static final double METERS_PER_MINUTE = 80.0;

        private Walk() {
        }

        public static double distance(double lat1, double lon1, double lat2, double lon2) {
            double r = 6371008.8;
            double p1 = Math.toRadians(lat1);
            double p2 = Math.toRadians(lat2);
            double dp = Math.toRadians(lat2 - lat1);
            double dl = Math.toRadians(lon2 - lon1);
            double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
            return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
        }

        /** {walking metres, whole minutes (rounded up, at least 1)}. */
        public static double[] estimate(double meters) {
            double walk = meters * DETOUR;
            return new double[] {walk, Math.max(1, (long) Math.ceil(walk / METERS_PER_MINUTE))};
        }

        /** «340 м», «1,5 км», «236 км». */
        public static String distanceText(double meters, boolean russian) {
            if (meters < 950) {
                long rounded = Math.max(10, Math.round(meters / 10) * 10);
                return rounded + (russian ? " м" : " m");
            }
            double km = meters / 1000;
            if (km < 10) {
                String t = String.format(Locale.ROOT, "%.1f", Math.round(km * 10) / 10.0);
                return (russian ? t.replace('.', ',') : t) + (russian ? " км" : " km");
            }
            return Math.round(km) + (russian ? " км" : " km");
        }

        /** «7 мин», «1 ч 5 мин», «3 ч». */
        public static String minutesText(long minutes, boolean russian) {
            if (minutes < 60) return minutes + (russian ? " мин" : " min");
            long h = minutes / 60;
            long rest = minutes % 60;
            if (rest == 0) return h + (russian ? " ч" : " h");
            return russian ? h + " ч " + rest + " мин" : h + " h " + rest + " min";
        }
    }
}
