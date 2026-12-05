package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hypothetical inputs for {@code relevance_explain} and {@code relevance_snapshot} (SPEC.md §8 {@code with}): events
 * appended to an app's log, data keys and state keys replaced, a Hub widget's data replaced whole. Evaluated in memory
 * and thrown away: nothing here ever reaches the store, the outbox or the report. Immutable.
 */
public final class RelevanceWith {
    public static final int MAX_ITEMS = 50;
    public static final RelevanceWith NONE = new RelevanceWith();

    /** app → plain events ({@code {id, t, type, widget?, props?}}). */
    private final Map<String, List<Object>> events = new LinkedHashMap<String, List<Object>>();
    /** app → key → {value (plain), at}. */
    private final Map<String, Map<String, Object[]>> data = new LinkedHashMap<String, Map<String, Object[]>>();
    /** app → key → value (plain; null deletes). */
    private final Map<String, Map<String, Object>> state = new LinkedHashMap<String, Map<String, Object>>();
    /** {@code <bot>.<slug>} → the Hub widget's data (JSON). */
    private final Map<String, JsonElement> hub = new LinkedHashMap<String, JsonElement>();

    private RelevanceWith() {
    }

    public boolean isEmpty() {
        return events.isEmpty() && data.isEmpty() && state.isEmpty() && hub.isEmpty();
    }

    /** Thrown for a {@code with} the device cannot read ({@code bad_args}). */
    public static final class BadArgs extends Exception {
        public BadArgs(String m) {
            super(m);
        }
    }

    /**
     * {@code with} as the plugin sends it; {@code at} is the command's (the default for items without one); {@code bot}
     * names the asking bot (a {@code hub} item is that bot's slug).
     */
    public static RelevanceWith parse(JsonElement json, long at, String bot) throws BadArgs {
        RelevanceWith w = new RelevanceWith();
        if (json == null || json.isJsonNull()) return w;
        if (!json.isJsonObject()) throw new BadArgs("with is an object {events, data, state}");
        JsonObject o = json.getAsJsonObject();
        int n = 0;
        for (JsonElement el : list(o, "events")) {
            JsonObject e = obj(el, "with.events");
            String app = Util.str(e, "app"), type = Util.str(e, "type");
            if (app == null || type == null) throw new BadArgs("with.events[] needs app and type");
            Map<String, Object> ev = new LinkedHashMap<String, Object>();
            ev.put("id", "with:" + String.format(java.util.Locale.ROOT, "%04d", n++));
            ev.put("t", (double) num(e, "at", at));
            ev.put("type", type);
            if (Util.str(e, "widget") != null) ev.put("widget", Util.str(e, "widget"));
            if (e.has("props") && e.get("props").isJsonObject()) ev.put("props", Relex.fromJson(e.get("props")));
            List<Object> l = w.events.get(app);
            if (l == null) w.events.put(app, l = new ArrayList<Object>());
            l.add(Collections.unmodifiableMap(ev));
        }
        for (JsonElement el : list(o, "data")) {
            JsonObject d = obj(el, "with.data");
            if (Util.str(d, "hub") != null) {
                w.hub.put(bot + "." + Util.str(d, "hub"), d.has("value") ? d.get("value").deepCopy() : null);
                continue;
            }
            String app = Util.str(d, "app"), key = Util.str(d, "key");
            if (app == null || key == null) throw new BadArgs("with.data[] is {app, key, value, at?} or {hub, value}");
            Map<String, Object[]> m = w.data.get(app);
            if (m == null) w.data.put(app, m = new LinkedHashMap<String, Object[]>());
            m.put(key, new Object[]{Relex.fromJson(d.get("value")), num(d, "at", at)});
        }
        for (JsonElement el : list(o, "state")) {
            JsonObject s = obj(el, "with.state");
            String app = Util.str(s, "app"), key = Util.str(s, "key");
            if (app == null || key == null) throw new BadArgs("with.state[] is {app, key, value}");
            Map<String, Object> m = w.state.get(app);
            if (m == null) w.state.put(app, m = new LinkedHashMap<String, Object>());
            m.put(key, Relex.fromJson(s.get("value")));
        }
        return w;
    }

    private static List<JsonElement> list(JsonObject o, String key) throws BadArgs {
        JsonElement e = o.get(key);
        List<JsonElement> out = new ArrayList<JsonElement>();
        if (e == null || e.isJsonNull()) return out;
        if (!e.isJsonArray()) throw new BadArgs("with." + key + " is a list");
        JsonArray a = e.getAsJsonArray();
        if (a.size() > MAX_ITEMS) throw new BadArgs("with." + key + " has more than " + MAX_ITEMS + " items");
        for (JsonElement x : a) out.add(x);
        return out;
    }

    private static JsonObject obj(JsonElement e, String where) throws BadArgs {
        if (e == null || !e.isJsonObject()) throw new BadArgs(where + "[] are objects");
        return e.getAsJsonObject();
    }

    private static long num(JsonObject o, String key, long fallback) throws BadArgs {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) return fallback;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new BadArgs(key + " is ms (a number)");
        return e.getAsLong();
    }

    // ---------- the overlay ----------

    /** The app's events with the hypothetical ones added. */
    List<Object> events(String app, List<Object> real) {
        List<Object> extra = events.get(app);
        if (extra == null) return real;
        List<Object> out = new ArrayList<Object>(real);
        out.addAll(extra);
        return out;
    }

    /** The app's data and update times ({@code {data, dataUpdated}} as plain maps) with the hypothetical keys. */
    @SuppressWarnings("unchecked")
    Object[] data(String app, Object[] real) {
        Map<String, Object[]> extra = data.get(app);
        if (extra == null) return real;
        Map<String, Object> d = new LinkedHashMap<String, Object>((Map<String, Object>) real[0]);
        Map<String, Object> u = new LinkedHashMap<String, Object>((Map<String, Object>) real[1]);
        for (Map.Entry<String, Object[]> en : extra.entrySet()) {
            d.put(en.getKey(), en.getValue()[0]);
            u.put(en.getKey(), (double) (Long) en.getValue()[1]);
        }
        return new Object[]{d, u};
    }

    Map<String, Object> state(String app, Map<String, Object> real) {
        Map<String, Object> extra = state.get(app);
        if (extra == null) return real;
        Map<String, Object> out = new LinkedHashMap<String, Object>(real);
        for (Map.Entry<String, Object> en : extra.entrySet()) {
            if (en.getValue() == null) out.remove(en.getKey());
            else out.put(en.getKey(), en.getValue());
        }
        return out;
    }

    /** A Hub widget's data is replaced ({@code <bot>.<slug>}). */
    public boolean replacesHub(String key) {
        return hub.containsKey(key);
    }

    /** A Hub widget's data replaced ({@code <bot>.<slug>}); {@code fallback} when not. */
    public JsonElement hubData(String key, JsonElement fallback) {
        return hub.containsKey(key) ? hub.get(key) : fallback;
    }

    /** How many hypothetical events an app gets (explain's inputs). */
    int eventCount(String app) {
        List<Object> l = events.get(app);
        return l != null ? l.size() : 0;
    }

    java.util.Set<String> dataKeys(String app) {
        Map<String, Object[]> m = data.get(app);
        return m != null ? m.keySet() : Collections.<String>emptySet();
    }
}
