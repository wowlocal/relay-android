package org.relaychat.agent.relevance;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A compiled relevance spec for one target (relevance design §2.3, §3.2, §4.4, §6.1), decoded and checked against the
 * device's limits. A spec the device cannot run (a newer IR, a corrupt tree, over a limit, source text instead of IR)
 * is kept with an {@link #error}: the engine then fails open (show, {@code by: "error"}) and reports why.
 *
 * <p>Compiled form (what Hermes' checker emits; devices never parse Relex text):
 * <pre>
 * { "v": 1, "track": {name: stock}, "lets": {name: IR},
 *   "rules": [ {"id", "when": IR, "do": "show"|"hide", "priority": number|IR, "size": "s"|"m"|"l",
 *               "reason": ["text", {"ir": IR}, …], "face"} ],
 *   "otherwise": {…same outcome fields…}, "group": {"id", "pick": "first"|"best", "max", "order"} | null }
 * </pre>
 * Also: {@link Lock} (an app's {@code relevance.lock.json}: its widgets' and icon's specs) and {@link Scenes} (a bot's
 * Hub scenes, target {@code hub}). Immutable.
 */
public final class RelevanceSpec {
    /** Limits (design §4.4). */
    public static final int MAX_RULES = 12, MAX_LETS = 8, MAX_TRACKS = 4, MAX_NODES = 200, MAX_DEPTH = 16;
    /** The compiled tree as JSON text, at most (8 KB of source compiles to well under this). */
    public static final int MAX_BYTES = 32 * 1024;

    /** The compiled tree as plain values ({@link Relex#fromJson}); null when {@link #error} says it could not be read. */
    public final Map<String, Object> ir;
    /** SHA-256 of the canonical JSON (part of the cache key); "" when there was nothing. */
    public final String hash;
    /** Why the device cannot run it ({@code ir_version}, {@code corrupt}, {@code limits}, {@code source}); null: runnable. */
    public final String error;
    /** The spec's group; null when none. */
    public final Group group;
    /** Widget ids named by {@code visible("…")} literals (dependency order). */
    public final List<String> visibleRefs;
    /** The lock entry's {@code hash} (16 hex, what Hermes and the bot see); null when the spec did not come from a lock. */
    public String lockHash;

    /** {@code {id, pick, max, order}} (design §2.3). */
    public static final class Group {
        public final String id;
        /** {@code first} (lowest order wins: chains) or {@code best} (highest priority wins). */
        public final String pick;
        public final int max;
        public final double order;

        public Group(String id, String pick, int max, double order) {
            this.id = id;
            this.pick = "best".equals(pick) ? "best" : "first";
            this.max = Math.max(1, max);
            this.order = order;
        }
    }

    private RelevanceSpec(Map<String, Object> ir, String hash, String error, Group group, List<String> visibleRefs) {
        this.ir = ir;
        this.hash = hash;
        this.error = error;
        this.group = group;
        this.visibleRefs = visibleRefs;
    }

    public boolean runnable() {
        return error == null && ir != null;
    }

    static RelevanceSpec failed(String hash, String error) {
        return new RelevanceSpec(null, hash, error, null, Collections.<String>emptyList());
    }

    /** Decodes a compiled spec; never null (an unreadable one carries an {@link #error}). */
    public static RelevanceSpec parse(JsonElement json) {
        if (json == null || json.isJsonNull()) return failed("", "corrupt: no spec");
        String text = Util.toJson(Util.sorted(json));
        String hash = Util.sha256Hex(Util.utf8(text));
        if (text.length() > MAX_BYTES) return failed(hash, "limits: the compiled spec is over " + MAX_BYTES + " bytes");
        Object plain = Relex.fromJson(json);
        Map<String, Object> m = Relex.asMap(plain);
        if (m == null) return failed(hash, "corrupt: a spec is an object");
        // {"ir": compiled, "source": …} as a Hub widget's record may carry it.
        if (m.get("ir") instanceof Map && !m.containsKey("rules")) m = Relex.asMap(m.get("ir"));
        String err = check(m);
        if (err != null) return failed(hash, err);
        Group group = null;
        Map<String, Object> g = Relex.asMap(m.get("group"));
        if (g != null && g.get("id") instanceof String) {
            group = new Group((String) g.get("id"), g.get("pick") instanceof String ? (String) g.get("pick") : "first",
                    Relex.isNum(g.get("max")) ? (int) Relex.num(g.get("max")) : 1,
                    Relex.isNum(g.get("order")) ? Relex.num(g.get("order")) : 0);
        }
        List<String> refs = new ArrayList<String>();
        collectVisible(m, refs);
        return new RelevanceSpec(Collections.unmodifiableMap(m), hash, null, group, Collections.unmodifiableList(refs));
    }

    /** The first problem, or null. */
    static String check(Map<String, Object> m) {
        Object v = m.get("v");
        if (!(Relex.isNum(v) && Relex.num(v) == Relex.IR_VERSION)) {
            return "ir_version: IR v" + Relex.text(v) + "; this device runs v" + Relex.IR_VERSION;
        }
        List<Object> rules = Relex.asList(m.get("rules"));
        if (rules == null) return "corrupt: \"rules\" is a list";
        if (rules.size() > MAX_RULES) return "limits: " + rules.size() + " rules (at most " + MAX_RULES + ")";
        Map<String, Object> lets = m.get("lets") == null ? new LinkedHashMap<String, Object>() : Relex.asMap(m.get("lets"));
        if (lets == null) return "corrupt: \"lets\" is an object";
        if (lets.size() > MAX_LETS) return "limits: " + lets.size() + " lets (at most " + MAX_LETS + ")";
        for (Map.Entry<String, Object> en : lets.entrySet()) {
            String e = checkExpr(en.getValue(), "lets." + en.getKey());
            if (e != null) return e;
        }
        Map<String, Object> tracks = m.get("track") == null ? new LinkedHashMap<String, Object>() : Relex.asMap(m.get("track"));
        if (tracks == null) return "corrupt: \"track\" is an object";
        if (tracks.size() > MAX_TRACKS) return "limits: " + tracks.size() + " tracks (at most " + MAX_TRACKS + ")";
        for (Map.Entry<String, Object> en : tracks.entrySet()) {
            Map<String, Object> t = Relex.asMap(en.getValue());
            if (t == null) return "corrupt: track." + en.getKey() + " is an object";
            Object kind = t.get("kind");
            if (kind != null && !"stock".equals(kind)) return "ir_version: track." + en.getKey() + " has kind \"" + Relex.text(kind) + "\"";
        }
        for (int i = 0; i < rules.size(); i++) {
            Map<String, Object> r = Relex.asMap(rules.get(i));
            if (r == null) return "corrupt: rules[" + i + "] is an object";
            if (!(r.get("id") instanceof String)) return "corrupt: rules[" + i + "] has no id";
            if (r.get("when") instanceof String) return "source: rules[" + i + "].when is text; the device runs the compiled IR";
            String e = checkExpr(r.get("when"), "rules[" + i + "].when");
            if (e == null) e = checkOutcome(r, "rules[" + i + "]");
            if (e != null) return e;
        }
        if (m.get("otherwise") != null) {
            Map<String, Object> o = Relex.asMap(m.get("otherwise"));
            if (o == null) return "corrupt: \"otherwise\" is an object";
            String e = checkOutcome(o, "otherwise");
            if (e != null) return e;
        }
        if (m.get("group") != null && Relex.asMap(m.get("group")) == null) return "corrupt: \"group\" is an object";
        return null;
    }

    static String checkOutcome(Map<String, Object> r, String where) {
        Object d = r.get("do");
        if (d != null && !"show".equals(d) && !"hide".equals(d)) return "corrupt: " + where + ".do is show or hide";
        Object p = r.get("priority");
        if (p instanceof String) return "source: " + where + ".priority is text";
        if (p != null && !(p instanceof Double)) {
            String e = checkExpr(p, where + ".priority");
            if (e != null) return e;
        }
        Object s = r.get("size");
        if (s != null && !"s".equals(s) && !"m".equals(s) && !"l".equals(s)) return "corrupt: " + where + ".size is s, m or l";
        Object reason = r.get("reason");
        if (reason instanceof String) return "source: " + where + ".reason is text; the device runs the compiled parts";
        if (reason != null) {
            List<Object> parts = Relex.asList(reason);
            if (parts == null) return "corrupt: " + where + ".reason is a list";
            for (Object part : parts) {
                if (part instanceof String) continue;
                Map<String, Object> pm = Relex.asMap(part);
                if (pm == null || !pm.containsKey("ir")) return "corrupt: " + where + ".reason has a part that is neither text nor {ir}";
                String e = checkExpr(pm.get("ir"), where + ".reason");
                if (e != null) return e;
            }
        }
        return null;
    }

    /** Nodes and depth of one expression (design §4.4: 200 nodes, depth 16); null when within. */
    static String checkExpr(Object ir, String where) {
        int[] nodes = new int[1];
        int depth = measure(ir, 1, nodes);
        if (depth < 0) return "corrupt: " + where + " has a node without an operator";
        if (nodes[0] > MAX_NODES) return "limits: " + where + " has " + nodes[0] + " nodes (at most " + MAX_NODES + ")";
        if (depth > MAX_DEPTH) return "limits: " + where + " is " + depth + " deep (at most " + MAX_DEPTH + ")";
        return null;
    }

    private static int measure(Object n, int level, int[] nodes) {
        List<Object> l = Relex.asList(n);
        if (l == null) return level - 1;
        nodes[0]++;
        if (l.isEmpty() || !(l.get(0) instanceof String)) return -1;
        if (level > MAX_DEPTH + 1 || nodes[0] > MAX_NODES + 1) return level;
        int deepest = level;
        for (int i = 1; i < l.size(); i++) {
            Object c = l.get(i);
            if ("map".equals(l.get(0)) && i % 2 == 1) continue; // map keys are literals
            int d = measure(c, level + 1, nodes);
            if (d < 0) return -1;
            deepest = Math.max(deepest, d);
        }
        return deepest;
    }

    static void collectVisible(Object n, List<String> out) {
        List<Object> l = Relex.asList(n);
        if (l != null) {
            if (l.size() >= 2 && "visible".equals(l.get(0)) && l.get(1) instanceof String && !out.contains(l.get(1))) {
                out.add((String) l.get(1));
            }
            for (Object c : l) collectVisible(c, out);
            return;
        }
        Map<String, Object> m = Relex.asMap(n);
        if (m != null) for (Object c : m.values()) collectVisible(c, out);
    }

    // ---------- an app's lock ----------

    /**
     * An app's {@code relevance.lock.json} (SPEC.md §7): {@code {v, ir, compiler, source_sha256, widgets: {id: {hash,
     * spec}}, icon?: {hash, spec}}}; bare compiled specs under {@code widgets} read the same.
     */
    public static final class Lock {
        public final Map<String, RelevanceSpec> widgets;
        /** The app icon tile's spec; null when none. */
        public final RelevanceSpec icon;
        /** Why the whole file could not be read; null when it could (each spec still has its own error). */
        public final String error;

        Lock(Map<String, RelevanceSpec> widgets, RelevanceSpec icon, String error) {
            this.widgets = Collections.unmodifiableMap(widgets);
            this.icon = icon;
            this.error = error;
        }

        public static final Lock EMPTY = new Lock(new LinkedHashMap<String, RelevanceSpec>(), null, null);

        /** Never null. A file that is not an object is an empty lock with an error (every target fails open). */
        public static Lock parse(byte[] bytes) {
            if (bytes == null) return EMPTY;
            JsonObject o;
            try {
                o = Util.parseObject(bytes);
            } catch (RuntimeException e) {
                o = null;
            }
            if (o == null) return new Lock(new LinkedHashMap<String, RelevanceSpec>(), null, "corrupt: relevance.lock.json is not an object");
            return parse(o);
        }

        public static Lock parse(JsonObject o) {
            JsonElement v = o.get("v");
            if (v != null && !v.isJsonNull() && !(v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && v.getAsDouble() == Relex.IR_VERSION)) {
                return new Lock(new LinkedHashMap<String, RelevanceSpec>(), null, "ir_version: lock v" + v.getAsString());
            }
            Map<String, RelevanceSpec> widgets = new LinkedHashMap<String, RelevanceSpec>();
            JsonElement w = o.get("widgets");
            if (w != null && w.isJsonObject()) {
                for (Map.Entry<String, JsonElement> en : w.getAsJsonObject().entrySet()) widgets.put(en.getKey(), parse(en.getValue(), v));
            }
            JsonElement icon = o.get("icon");
            return new Lock(widgets, icon != null && !icon.isJsonNull() ? parse(icon, v) : null, null);
        }

        private static RelevanceSpec parse(JsonElement entry, JsonElement lockV) {
            // SPEC.md §7: each entry is {hash, spec}; a bare compiled spec reads the same.
            JsonElement spec = entry;
            String lockHash = null;
            if (entry != null && entry.isJsonObject() && entry.getAsJsonObject().has("spec") && !entry.getAsJsonObject().has("rules")) {
                spec = entry.getAsJsonObject().get("spec");
                lockHash = Util.str(entry.getAsJsonObject(), "hash");
            }
            RelevanceSpec parsed = parseEntry(spec, lockV);
            parsed.lockHash = lockHash;
            return parsed;
        }

        private static RelevanceSpec parseEntry(JsonElement spec, JsonElement lockV) {
            // A spec without its own "v" inherits the lock's.
            if (spec != null && spec.isJsonObject() && !spec.getAsJsonObject().has("v") && lockV != null) {
                JsonObject copy = spec.getAsJsonObject().deepCopy();
                copy.add("v", lockV);
                return RelevanceSpec.parse(copy);
            }
            return RelevanceSpec.parse(spec);
        }
    }

    // ---------- a bot's Hub scenes ----------

    /**
     * A bot's Hub scenes (design §2.6; SPEC.md §4): {@code {v, lets, scenes: [{id, name, when: IR, priority: number |
     * IR, slots: [{widget, size, priority}]}], otherwise: {slots: "all" | [...]}}}. The engine evaluates them with
     * {@link Relex#evaluateScenes}; an unreadable list has an {@link #error} and the bot's widgets compose as without
     * scenes (fail open).
     */
    public static final class Scenes {
        public static final class Slot {
            public final String widget;
            /** s, m or l; null: the widget's own. */
            public final String size;
            /** Null: the scene's. */
            public final Integer priority;

            public Slot(String widget, String size, Integer priority) {
                this.widget = widget;
                this.size = size;
                this.priority = priority;
            }
        }

        /** The compiled scenes as plain values; null when {@link #error}. */
        public final Map<String, Object> compiled;
        public final String hash;
        public final String error;

        Scenes(Map<String, Object> compiled, String hash, String error) {
            this.compiled = compiled;
            this.hash = hash;
            this.error = error;
        }

        /** Never null. */
        public static Scenes parse(JsonElement json) {
            if (json == null || json.isJsonNull()) return new Scenes(null, "", "corrupt: no scenes");
            String hash = Util.sha256Hex(Util.utf8(Util.toJson(Util.sorted(json))));
            Map<String, Object> m = Relex.asMap(Relex.fromJson(json));
            if (m == null) return new Scenes(null, hash, "corrupt: scenes are an object");
            Object v = m.get("v");
            if (v != null && !(Relex.isNum(v) && Relex.num(v) == Relex.IR_VERSION)) return new Scenes(null, hash, "ir_version: scenes v" + Relex.text(v));
            List<Object> list = Relex.asList(m.get("scenes"));
            if (list == null) return new Scenes(null, hash, "corrupt: \"scenes\" is a list");
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> s = Relex.asMap(list.get(i));
                if (s == null || !(s.get("id") instanceof String)) return new Scenes(null, hash, "corrupt: scenes[" + i + "]");
                if (s.get("when") instanceof String) return new Scenes(null, hash, "source: scenes[" + i + "].when is text");
                String e = checkExpr(s.get("when"), "scenes[" + i + "].when");
                if (e == null && s.get("priority") instanceof List) e = checkExpr(s.get("priority"), "scenes[" + i + "].priority");
                if (e != null) return new Scenes(null, hash, e);
            }
            return new Scenes(Collections.unmodifiableMap(m), hash, null);
        }

        /** A scene's slots ({@link Relex.SceneOutcome#slots}); null for "all". */
        public static List<Slot> slots(Object o) {
            List<Object> l = Relex.asList(o);
            if (l == null) return null;
            List<Slot> out = new ArrayList<Slot>();
            for (Object x : l) {
                Map<String, Object> s = Relex.asMap(x);
                if (s == null || !(s.get("widget") instanceof String)) continue;
                Object size = s.get("size");
                out.add(new Slot((String) s.get("widget"), "s".equals(size) || "m".equals(size) || "l".equals(size) ? (String) size : null,
                        Relex.isNum(s.get("priority")) ? Integer.valueOf((int) Math.max(0, Math.min(100, Relex.num(s.get("priority"))))) : null));
            }
            return Collections.unmodifiableList(out);
        }
    }
}
