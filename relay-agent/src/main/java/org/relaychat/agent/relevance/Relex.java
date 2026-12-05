package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Relex IR evaluator (IR version 1): a port of the normative Python reference
 * ({@code relay_browser/relex/evaluator.py}; the rules are {@code infra/relay-browser/relevance/SPEC.md}). Devices never
 * parse Relex text: Hermes compiles it once into the JSON tree this walks.
 *
 * <p>Values are plain Java: {@code null}, {@link Boolean}, {@link Double} (the only number type, always finite),
 * {@link String}, {@code List<Object>}, {@code Map<String, Object>}. Evaluation yields the value, its slope per ms (a
 * number that moves with time) and its horizon (the next instant it can change with the inputs unchanged).
 * Comparing two time-affine numbers solves for the crossing, so {@code since("x") > 3d} answers "false, until …".
 *
 * <p>Local time: {@code ctx.tz} (IANA, through {@link TimeZone}; calendar horizons capped at a daylight-saving
 * transition found to the millisecond) or {@code ctx.tzOffsetMin}. Pure: no clock, no I/O. Android-safe (minSdk 23,
 * no desugaring). Every vector in {@code relevance/vectors/} must pass ({@code RelevanceVectorsTest}).
 */
public final class Relex {
    private Relex() {}

    public static final int IR_VERSION = 1;
    public static final int MAX_STEPS = 2000;
    public static final int MAX_LIST = 500;

    static final double S = 1000, M = 60 * S, H = 60 * M, D = 24 * H;
    /** Conditions over values that are not affine in time. */
    public static final double TICK = 5 * M;
    /** Priorities and wording. */
    public static final double RANK_TICK = 6 * TICK;
    /** A running task with no event for this long reads as failed ("stale"). */
    public static final double STALE_TASK = 30 * M;
    static final double INF = Double.POSITIVE_INFINITY;
    static final String[] WEEKDAYS = {"mon", "tue", "wed", "thu", "fri", "sat", "sun"};
    static final String[] DAY_NAMES = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    static final String[] DAYPART_NAMES = {"night", "morning", "afternoon", "evening"};
    static final int[] DAYPART_START = {0, 6, 12, 18};
    public static final String[] TASK_STATES = {"started", "needs_you", "done", "failed", "cancelled"};
    static final String[] USE_EVENTS = {"tap", "open", "action"};
    static final String[] SCORE_KEYS = {"urgency", "value", "habit", "freshness"};
    static final double[] SCORE_W = {40, 25, 20, 15};

    /** The functions this evaluator implements ({@code library.json}'s table must be a subset). */
    public static final String[] FUNCTIONS = {
            "time_between", "date_between", "days_until", "since", "happened", "count", "last", "sum", "seen_count",
            "used_count", "ignored_count", "since_used", "snoozed", "dismissed", "stock", "rate", "runout_in", "runout_at",
            "age", "stale", "fresh", "has", "task", "task_active", "visible", "at", "between", "min", "max", "abs", "round",
            "floor", "ceil", "clamp", "scale", "avg", "stddev", "zscore", "pct_change", "len", "score", "day", "ago"};

    /** An expression that cannot be evaluated. {@link #code}: budget, cycle, unknown_function, bad_ir, error. */
    public static final class RelexError extends RuntimeException {
        public final String code;

        public RelexError(String m, String code) {
            super(m);
            this.code = code;
        }
    }

    /** A verdict (design §2.2; SPEC.md §4). */
    public static final class Verdict {
        public boolean show;
        /** {@code rule}, {@code pin}, {@code person}, {@code snooze}, {@code scene}, {@code group}, {@code error}, {@code none}; the engine adds {@code show_now}. */
        public String by;
        public int priority;
        public String size;
        public String rule;
        public String face;
        public String reason;
        /** Whole ms; null: only an input change can alter it. */
        public Long until;
        public Long reasonUntil;
        public int steps;
        /** Rules skipped by an error: "id: code". */
        public List<String> skipped = new ArrayList<String>();
        /** The Show Less level applied (0..3; at 2 and above never promoted). */
        public int less;
        /** Why it failed open ({@code by: "error"}); else null. */
        public String error;
        /** With {@code ctx.trace: true}: every rule looked at ({@code {rule, do, matched, value, until}} or {@code {rule, do, error, code}}). */
        public JsonArray traceRules;
        /** With {@code ctx.trace: true}: the lets evaluated on the way ({@code {value, until}} or {@code {error, code}}). */
        public JsonObject traceLets;

        public Verdict copy() {
            Verdict v = new Verdict();
            v.show = show;
            v.by = by;
            v.priority = priority;
            v.size = size;
            v.rule = rule;
            v.face = face;
            v.reason = reason;
            v.until = until;
            v.reasonUntil = reasonUntil;
            v.steps = steps;
            v.skipped = new ArrayList<String>(skipped);
            v.less = less;
            v.error = error;
            return v;
        }

        @Override
        public String toString() {
            return (show ? "show" : "hide") + " by=" + by + " rule=" + rule + " p=" + priority + " size=" + size + " until=" + until + " reason=" + reason;
        }
    }

    /** No spec: shown, priority 50, {@code by: "none"}. */
    public static Verdict none() {
        Verdict v = new Verdict();
        v.show = true;
        v.by = "none";
        v.priority = 50;
        return v;
    }

    /** Fail open: a spec the device cannot run shows, {@code by: "error"}. */
    public static Verdict failOpen(String error) {
        Verdict v = none();
        v.by = "error";
        v.error = error;
        return v;
    }

    /** A map some of whose keys move with time ({@code task(name).since}): {@code get} hands out the key's slope. */
    static final class Moving extends LinkedHashMap<String, Object> {
        final Map<String, Double> slopes = new HashMap<String, Double>();
    }

    /** A value, its slope per ms and its horizon. */
    static final class R {
        final Object v;
        final double s;
        final double h;

        R(Object v, double s, double h) {
            this.v = v;
            this.s = s;
            this.h = h;
        }
    }

    static R K(Object v) {
        return new R(v, 0, INF);
    }

    static R K(Object v, double h) {
        return new R(v, 0, h);
    }

    // ---------- JSON <-> plain values ----------

    /** Gson tree → plain values; numbers from their text ({@code Double.parseDouble}). */
    public static Object fromJson(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        if (e.isJsonPrimitive()) {
            JsonPrimitive p = e.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) {
                double d = Double.parseDouble(p.getAsString());
                return Double.isInfinite(d) || Double.isNaN(d) ? null : (Object) d; // too large for a double: null
            }
            String str = p.getAsString();
            // Gson's lenient reader can hand a very long number literal over as an unquoted string (depending on where
            // it falls in its read buffer). A number literal too large for a double is that number: null (SPEC.md §3).
            if (str.length() > 308 && NUMBER.matcher(str).matches() && Double.isInfinite(Double.parseDouble(str))) return null;
            return str;
        }
        if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            ArrayList<Object> out = new ArrayList<Object>(a.size());
            for (JsonElement x : a) out.add(fromJson(x));
            return out;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) out.put(en.getKey(), fromJson(en.getValue()));
        return out;
    }

    /** Plain values → Gson tree (integral numbers below 2^53 as longs). */
    public static JsonElement toJson(Object v) {
        if (v == null) return JsonNull.INSTANCE;
        if (v instanceof Boolean) return new JsonPrimitive((Boolean) v);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 9007199254740992.0) return new JsonPrimitive((long) d);
            return new JsonPrimitive(d);
        }
        if (v instanceof String) return new JsonPrimitive((String) v);
        List<Object> l = asList(v);
        if (l != null) {
            JsonArray a = new JsonArray();
            for (Object x : l) a.add(toJson(x));
            return a;
        }
        Map<String, Object> m = asMap(v);
        if (m != null) {
            JsonObject o = new JsonObject();
            for (Map.Entry<String, Object> en : m.entrySet()) o.add(en.getKey(), toJson(en.getValue()));
            return o;
        }
        return new JsonPrimitive(String.valueOf(v));
    }

    // ---------- values ----------

    static boolean isNum(Object x) {
        if (!(x instanceof Double)) return false;
        double d = (Double) x;
        return !Double.isNaN(d) && !Double.isInfinite(d);
    }

    static double num(Object x) {
        return (Double) x;
    }

    /** A finite number or null: every arithmetic result passes through here. */
    static Double fin(double d) {
        return Double.isNaN(d) || Double.isInfinite(d) ? null : Double.valueOf(d);
    }

    static boolean truthy(Object v) {
        return Boolean.TRUE.equals(v);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    /** Scalar identity (numbers by value, strings and booleans by content, null with null). */
    static boolean strictEq(Object a, Object b) {
        if (a == null || b == null) return a == null && b == null;
        if (a instanceof Double && b instanceof Double) return num(a) == num(b);
        if (a instanceof String && b instanceof String) return a.equals(b);
        if (a instanceof Boolean && b instanceof Boolean) return a.equals(b);
        return false;
    }

    /** Structural equality; a boolean never equals a number; strings by scalar values. */
    static boolean same(Object a, Object b) {
        if (a instanceof Boolean || b instanceof Boolean) return a instanceof Boolean && a.equals(b);
        if (isNum(a) && isNum(b)) return num(a) == num(b);
        if (a == null || b == null) return a == null && b == null;
        if (a instanceof String && b instanceof String) return a.equals(b);
        List<Object> la = asList(a), lb = asList(b);
        if (la != null && lb != null) {
            if (la.size() != lb.size()) return false;
            for (int i = 0; i < la.size(); i++) if (!same(la.get(i), lb.get(i))) return false;
            return true;
        }
        Map<String, Object> ma = asMap(a), mb = asMap(b);
        if (ma != null && mb != null) {
            if (ma.size() != mb.size()) return false;
            for (Map.Entry<String, Object> en : ma.entrySet()) {
                if (!mb.containsKey(en.getKey()) || !same(en.getValue(), mb.get(en.getKey()))) return false;
            }
            return true;
        }
        return false;
    }

    /** Orders strings by Unicode scalar value (not UTF-16 units). */
    static int compareScalars(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i), cb = b.codePointAt(j);
            if (ca != cb) return ca < cb ? -1 : 1;
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        int ra = a.length() - i, rb = b.length() - j;
        return ra == rb ? 0 : ra < rb ? -1 : 1;
    }

    static boolean integral(double d) {
        return d == Math.rint(d) && !Double.isInfinite(d);
    }

    /** A map key from a value: a string, or an integral number as its decimal digits; else null. */
    static String keyOf(Object k) {
        if (k instanceof String) return (String) k;
        if (isNum(k) && integral(num(k))) return new BigDecimal(num(k)).toPlainString();
        return null;
    }

    /** A map's own key (the stock helpers' props). */
    static Object ownGet(Object o, Object key) {
        Map<String, Object> m = asMap(o);
        String k = keyOf(key);
        return m != null && k != null ? m.get(k) : null;
    }

    /** Round half up toward +∞, exact (0.49999999999999994 → 0, -0.5 → 0). */
    static double roundHalfUp(double x) {
        double f = Math.floor(x);
        return x - f >= 0.5 ? f + 1 : f;
    }

    /** A number in a reason: at most one decimal (half up), no exponent, -0 as 0. */
    public static String formatNumber(double x) {
        if (Double.isInfinite(x * 10) || Double.isNaN(x)) return "?";
        BigDecimal n = new BigDecimal(roundHalfUp(x * 10));
        String sign = n.signum() < 0 ? "-" : "";
        BigDecimal[] qr = n.abs().divideAndRemainder(BigDecimal.TEN);
        String tenth = qr[1].toBigInteger().toString();
        return sign + qr[0].toBigInteger().toString() + (tenth.equals("0") ? "" : "." + tenth);
    }

    /** How a reason prints a value: null → ?, booleans, numbers ({@link #formatNumber}), strings; else ?. */
    static String textOf(Object v) {
        if (v == null) return "?";
        if (v instanceof Boolean) return (Boolean) v ? "true" : "false";
        if (isNum(v)) return formatNumber(num(v));
        if (v instanceof String) return (String) v;
        return "?";
    }

    /** ECMAScript-style shortest number text (keys, test output). */
    static String jsNum(double d) {
        if (d != d) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
        if (d == 0) return "0";
        if (d == Math.rint(d) && Math.abs(d) < 9007199254740992.0) return Long.toString((long) d);
        BigDecimal exact = new BigDecimal(Math.abs(d));
        for (int p = 1; p <= 17; p++) {
            BigDecimal r = exact.round(new MathContext(p, RoundingMode.HALF_EVEN));
            if (Double.parseDouble(r.toString()) == Math.abs(d) || p == 17) return (d < 0 ? "-" : "") + r.stripTrailingZeros().toPlainString();
        }
        return Double.toString(d);
    }

    /** The text of a value for keys and messages. */
    static String text(Object v) {
        if (v == null) return "null";
        if (v instanceof Double) return jsNum((Double) v);
        return String.valueOf(v);
    }

    // ---------- time zones ----------

    /** The device's zone: an IANA name ({@code ctx.tz}) or a fixed offset in minutes ({@code ctx.tzOffsetMin}). */
    static final class Zone {
        TimeZone zone;
        double fixed;

        Zone(Map<String, Object> ctx) {
            Object name = ctx.get("tz");
            if (name instanceof String && !((String) name).isEmpty()) {
                TimeZone z = TimeZone.getTimeZone((String) name);
                if (z.getID().equals(name)) zone = z;
            }
            if (zone == null) {
                Object off = ctx.get("tzOffsetMin");
                fixed = (isNum(off) ? num(off) : 0) * M;
            }
        }

        double offset(double t) {
            if (zone == null) return fixed;
            return zone.getOffset((long) Math.floor(t / 1000) * 1000L);
        }

        /** A calendar horizon computed with offset(now), capped at the first instant in (now, h] where the offset differs. */
        double transition(double now, double h) {
            if (zone == null || h == INF) return h;
            double off0 = offset(now);
            if (offset(h) == off0) return h;
            double lo = now, hi = h;
            while (hi - lo > 1) {
                double mid = Math.floor((lo + hi) / 2);
                if (offset(mid) == off0) lo = mid;
                else hi = mid;
            }
            return hi;
        }
    }

    static long floorDiv(long a, long b) {
        long q = a / b;
        if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
        return q;
    }

    static long floorMod(long a, long b) {
        return a - floorDiv(a, b) * b;
    }

    static long[] civilFromDays(long z) {
        z += 719468;
        long era = floorDiv(z, 146097);
        long doe = z - era * 146097;
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long y = yoe + era * 400;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        long d = doy - (153 * mp + 2) / 5 + 1;
        long m = mp < 10 ? mp + 3 : mp - 9;
        return new long[]{m <= 2 ? y + 1 : y, m, d};
    }

    static long daysFromCivil(long y, long m, long d) {
        y -= m <= 2 ? 1 : 0;
        long era = floorDiv(y, 400);
        long yoe = y - era * 400;
        long doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097 + doe - 719468;
    }

    static final class Parts {
        double dayStart, ms, hour, minute, off;
        String weekday;
        int wd;
        long y, mo, dom;
    }

    static Parts localParts(Zone zone, double t) {
        double off = zone.offset(t);
        double local = t + off;
        long days = (long) Math.floor(local / D);
        Parts p = new Parts();
        p.off = off;
        p.dayStart = days * D - off;
        p.ms = local - days * D;
        p.hour = Math.floor(p.ms / H);
        p.minute = Math.floor((p.ms % H) / M);
        p.wd = (int) floorMod(days + 3, 7);
        p.weekday = WEEKDAYS[p.wd];
        long[] c = civilFromDays(days);
        p.y = c[0];
        p.mo = c[1];
        p.dom = c[2];
        return p;
    }

    static String pad(long n) {
        return n < 10 ? "0" + n : Long.toString(n);
    }

    static final Pattern NUMBER = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");
    static final Pattern CLOCK = Pattern.compile("([0-9]{1,2}):([0-9]{2})");
    static final Pattern MD = Pattern.compile("(?:([0-9]{4})-)?([0-9]{2})-([0-9]{2})");
    static final Pattern DATE = Pattern.compile("([0-9]{4})-([0-9]{2})-([0-9]{2})(?:T([0-9]{2}):([0-9]{2}))?");

    static Double parseClock(Object s) {
        if (!(s instanceof String)) return null;
        Matcher m = CLOCK.matcher((String) s);
        if (!m.matches()) return null;
        int h = Integer.parseInt(m.group(1)), mi = Integer.parseInt(m.group(2));
        if (h > 24 || mi > 59) return null;
        return h * H + mi * M;
    }

    // ---------- the environment ----------

    static final class Env {
        Map<String, Object> ctx, spec, lets;
        List<Map<String, Object>> events, past;
        double now, maxSteps, tick = TICK;
        Zone zone;
        Object widget, app;
        int steps;
        Map<String, RelevanceTrack.Result> tracks = new HashMap<String, RelevanceTrack.Result>();
        Map<String, R> letCache = new HashMap<String, R>();
        JsonObject traceLets;
        List<String> letStack = new ArrayList<String>();
        Parts local;
    }

    static double evT(Object e) {
        Map<String, Object> m = asMap(e);
        Object t = m != null ? m.get("t") : null;
        return isNum(t) ? num(t) : Double.NaN;
    }

    static Object evType(Object e) {
        Map<String, Object> m = asMap(e);
        return m != null ? m.get("type") : null;
    }

    static Object evProps(Object e) {
        Map<String, Object> m = asMap(e);
        return m != null ? m.get("props") : null;
    }

    static String evId(Map<String, Object> e) {
        Object id = e.get("id");
        return id instanceof String ? (String) id : "";
    }

    /** Valid events (numeric t, string type) ordered by (t, id), stably. */
    static List<Map<String, Object>> sortEvents(Object events) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        List<Object> l = asList(events);
        if (l != null) {
            for (Object o : l) {
                Map<String, Object> e = asMap(o);
                if (e != null && isNum(e.get("t")) && e.get("type") instanceof String) out.add(e);
            }
        }
        Collections.sort(out, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                int c = Double.compare(num(a.get("t")), num(b.get("t")));
                return c != 0 ? c : compareScalars(evId(a), evId(b));
            }
        });
        return out;
    }

    static Env makeEnv(Map<String, Object> compiled, Map<String, Object> ctx) {
        Env E = new Env();
        E.ctx = ctx;
        E.spec = compiled != null ? compiled : new LinkedHashMap<String, Object>();
        Map<String, Object> lets = asMap(E.spec.get("lets"));
        E.lets = lets != null ? lets : new LinkedHashMap<String, Object>();
        if (!isNum(ctx.get("now"))) throw new RelexError("ctx.now is not a number", "error");
        E.now = num(ctx.get("now"));
        E.events = sortEvents(ctx.get("events"));
        E.past = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> e : E.events) if (num(e.get("t")) <= E.now) E.past.add(e);
        E.zone = new Zone(ctx);
        E.widget = ctx.get("widget");
        E.app = ctx.get("app");
        E.maxSteps = isNum(ctx.get("maxSteps")) ? num(ctx.get("maxSteps")) : MAX_STEPS;
        return E;
    }

    static Parts parts(Env E) {
        if (E.local == null) E.local = localParts(E.zone, E.now);
        return E.local;
    }

    static double cal(Env E, double h) {
        return E.zone.transition(E.now, h);
    }

    static Map<String, Object> obj(String name, Env E) {
        Map<String, Object> m = asMap(E.ctx.get(name));
        return m != null ? m : new LinkedHashMap<String, Object>();
    }

    static List<Map<String, Object>> eventsOf(Env E, Object type) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> e : E.past) if (e.get("type").equals(type)) out.add(e);
        return out;
    }

    static boolean falsy(Object v) {
        return v == null || Boolean.FALSE.equals(v) || "".equals(v) || (v instanceof Double && num(v) == 0);
    }

    static List<Map<String, Object>> selfEvents(Env E, String... types) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> e : E.past) {
            boolean in = false;
            for (String t : types) if (t.equals(e.get("type"))) in = true;
            if (!in) continue;
            Object ew = e.get("widget");
            if (falsy(ew) || falsy(E.widget) || same(ew, E.widget)) out.add(e);
        }
        return out;
    }

    /** {count, h}. */
    static double[] windowCount(Env E, List<Map<String, Object>> lst, Object win) {
        if (!isNum(win)) return new double[]{lst.size(), INF};
        double w = num(win), lim = E.now - w, h = INF;
        int n = 0;
        for (Map<String, Object> e : lst) {
            double t = num(e.get("t"));
            if (t > lim) {
                n++;
                h = Math.min(h, t + w);
            }
        }
        return new double[]{n, h};
    }

    static RelevanceTrack.Result track(Env E, Object name) {
        Map<String, Object> cfgs = asMap(E.spec.get("track"));
        if (!(name instanceof String) || cfgs == null || asMap(cfgs.get(name)) == null) return null;
        RelevanceTrack.Result r = E.tracks.get(name);
        if (r == null) {
            List<Object> past = new ArrayList<Object>(E.past);
            r = RelevanceTrack.compute(asMap(cfgs.get(name)), past, E.now);
            E.tracks.put((String) name, r);
        }
        return r;
    }

    static boolean isTaskState(String s) {
        for (String t : TASK_STATES) if (t.equals(s)) return true;
        return false;
    }

    /** {@code task(name)} with liveness; returns {view, h}. */
    static Object[] taskView(Env E, Object name) {
        Map<String, Object> empty = new LinkedHashMap<String, Object>();
        empty.put("state", null);
        empty.put("since", null);
        empty.put("at", null);
        empty.put("result", null);
        if (!(name instanceof String)) return new Object[]{empty, INF};
        Map<String, Object> last = null;
        double live = 0;
        String prefix = name + ".";
        for (Map<String, Object> e : E.past) {
            String typ = (String) e.get("type");
            if (!typ.startsWith(prefix)) continue;
            live = num(e.get("t"));
            if (isTaskState(typ.substring(prefix.length()))) last = e;
        }
        if (last == null) return new Object[]{empty, INF};
        String st = ((String) last.get("type")).substring(prefix.length());
        Map<String, Object> props = asMap(last.get("props"));
        if (props == null) props = new LinkedHashMap<String, Object>();
        double at = num(last.get("t"));
        double h = INF;
        if (st.equals("started")) {
            Object sa = props.get("stale_after");
            double limit = isNum(sa) && num(sa) > 0 ? num(sa) : STALE_TASK;
            double staleAt = live + limit + 1;
            if (E.now >= staleAt) {
                Moving m = new Moving();
                m.put("state", "failed");
                m.put("since", E.now - (staleAt - 1));
                m.put("at", staleAt - 1);
                Map<String, Object> res = new LinkedHashMap<String, Object>();
                res.put("error", "stale");
                m.put("result", res);
                m.slopes.put("since", 1.0);
                return new Object[]{m, INF};
            }
            h = staleAt;
        }
        Moving m = new Moving();
        m.put("state", st.equals("started") ? "running" : st);
        m.put("since", E.now - at);
        m.put("at", at);
        m.put("result", props);
        m.slopes.put("since", 1.0);
        return new Object[]{m, h};
    }

    static List<String> taskNames(Env E) {
        List<String> names = new ArrayList<String>();
        for (Map<String, Object> e : E.past) {
            String typ = (String) e.get("type");
            int d = typ.lastIndexOf('.');
            if (d > 0 && isTaskState(typ.substring(d + 1)) && !names.contains(typ.substring(0, d))) names.add(typ.substring(0, d));
        }
        return names;
    }

    // ---------- evaluation ----------

    static Object arg(List<Object> a, int i) {
        return i < a.size() ? a.get(i) : null;
    }

    static R evalNode(Object n, Env E) {
        List<Object> l = asList(n);
        if (l == null) return K(n instanceof Number && !(n instanceof Double) ? (Object) ((Number) n).doubleValue() : n);
        E.steps++;
        if (E.steps > E.maxSteps) throw new RelexError("the expression is too expensive (step budget)", "budget");
        if (l.isEmpty() || !(l.get(0) instanceof String)) throw new RelexError("not an IR node", "bad_ir");
        String op = (String) l.get(0);
        List<Object> a = l.subList(1, l.size());
        switch (op) {
            case "var":
                return evalVar(arg(a, 0), E);
            case "get": {
                R o = evalNode(arg(a, 0), E), k = evalNode(arg(a, 1), E);
                double h = Math.min(o.h, k.h);
                Map<String, Object> om = asMap(o.v);
                if (om != null) {
                    String key = keyOf(k.v);
                    if (key != null && om.containsKey(key)) {
                        Double s = om instanceof Moving ? ((Moving) om).slopes.get(key) : null;
                        return new R(om.get(key), s != null ? s : 0, h);
                    }
                } else {
                    List<Object> ol = asList(o.v);
                    if (ol != null && isNum(k.v) && integral(num(k.v)) && num(k.v) >= 0 && num(k.v) < ol.size()) {
                        return new R(ol.get((int) num(k.v)), 0, h);
                    }
                }
                return K(null, h);
            }
            case "list": {
                List<Object> vs = new ArrayList<Object>(a.size());
                double h = INF;
                for (Object x : a) {
                    R r = evalNode(x, E);
                    vs.add(r.v);
                    h = Math.min(h, r.h);
                    if (r.s != 0) h = Math.min(h, E.now + E.tick);
                }
                return K(vs, h);
            }
            case "map": {
                Map<String, Object> o = new LinkedHashMap<String, Object>();
                double h = INF;
                for (int i = 0; i + 1 < a.size(); i += 2) {
                    R x = evalNode(a.get(i + 1), E);
                    Object key = a.get(i);
                    o.put(key instanceof String ? (String) key : text(key), x.v);
                    h = Math.min(h, x.h);
                    if (x.s != 0) h = Math.min(h, E.now + E.tick);
                }
                return K(o, h);
            }
            case "&&": {
                R x = evalNode(arg(a, 0), E);
                if (!truthy(x.v)) return K(Boolean.FALSE, x.h);
                R r = evalNode(arg(a, 1), E);
                return K(truthy(r.v), Math.min(x.h, r.h));
            }
            case "||": {
                R x = evalNode(arg(a, 0), E);
                if (truthy(x.v)) return K(Boolean.TRUE, x.h);
                R r = evalNode(arg(a, 1), E);
                return K(truthy(r.v), Math.min(x.h, r.h));
            }
            case "!": {
                R x = evalNode(arg(a, 0), E);
                return K(!truthy(x.v), x.h);
            }
            case "?:": {
                R c = evalNode(arg(a, 0), E);
                R x = evalNode(truthy(c.v) ? arg(a, 1) : arg(a, 2), E);
                return new R(x.v, x.s, Math.min(c.h, x.h));
            }
            case "??": {
                R x = evalNode(arg(a, 0), E);
                if (x.v != null) return x;
                R r = evalNode(arg(a, 1), E);
                return new R(r.v, r.s, Math.min(x.h, r.h));
            }
            case "neg": {
                R x = evalNode(arg(a, 0), E);
                return isNum(x.v) ? new R(-num(x.v), -x.s, x.h) : K(null, x.h);
            }
            case "+": case "-": case "*": case "/": case "%":
                return arith(op, evalNode(arg(a, 0), E), evalNode(arg(a, 1), E), E);
            case "==": case "!=": case "<": case "<=": case ">": case ">=":
                return compare(op, evalNode(arg(a, 0), E), evalNode(arg(a, 1), E), E);
            case "in": {
                R x = evalNode(arg(a, 0), E), xs = evalNode(arg(a, 1), E);
                double h = Math.min(Math.min(x.h, xs.h), x.s != 0 ? E.now + E.tick : INF);
                List<Object> sl = asList(xs.v);
                if (sl != null) {
                    for (Object y : sl) if (same(y, x.v)) return K(Boolean.TRUE, h);
                    return K(Boolean.FALSE, h);
                }
                if (xs.v instanceof String && x.v instanceof String) return K(((String) xs.v).contains((String) x.v), h);
                Map<String, Object> sm = asMap(xs.v);
                if (sm != null) {
                    String key = keyOf(x.v);
                    return K(key != null && sm.containsKey(key), h);
                }
                return K(Boolean.FALSE, h);
            }
            default:
                return evalCall(op, a, E);
        }
    }

    static R arith(String op, R l, R r, Env E) {
        double h = Math.min(l.h, r.h);
        if (op.equals("+") && l.v instanceof String && r.v instanceof String) return K((String) l.v + r.v, h);
        if (!isNum(l.v) || !isNum(r.v)) return K(null, h);
        double lv = num(l.v), rv = num(r.v), ls = l.s, rs = r.s;
        Double v;
        double s;
        switch (op) {
            case "+":
                v = fin(lv + rv);
                s = ls + rs;
                break;
            case "-":
                v = fin(lv - rv);
                s = ls - rs;
                break;
            case "*":
                if (ls != 0 && rs != 0) return K(fin(lv * rv), Math.min(h, E.now + E.tick));
                v = fin(lv * rv);
                s = ls * rv + rs * lv;
                break;
            case "/":
                if (rv == 0) return K(null, rs != 0 ? Math.min(h, E.now + E.tick) : h);
                if (rs != 0) return K(fin(lv / rv), Math.min(h, E.now + E.tick));
                v = fin(lv / rv);
                s = ls / rv;
                break;
            default:
                if (rv == 0) return K(null, h);
                return K(fin(lv - rv * Math.floor(lv / rv)), ls != 0 || rs != 0 ? Math.min(h, E.now + E.tick) : h);
        }
        if (v == null) return K(null, h);
        return new R(v, s, h);
    }

    static R compare(String op, R l, R r, Env E) {
        double h = Math.min(l.h, r.h);
        if (isNum(l.v) && isNum(r.v)) {
            double d = num(l.v) - num(r.v), ds = l.s - r.s;
            if (ds != 0) {
                double cross = E.now - d / ds;
                if (cross > E.now) h = Math.min(h, Math.floor(cross) + 1);
                else if (cross == E.now) h = Math.min(h, E.now + 1);
            }
            switch (op) {
                case "==": return K(d == 0, h);
                case "!=": return K(d != 0, h);
                case "<": return K(d < 0, h);
                case "<=": return K(d <= 0, h);
                case ">": return K(d > 0, h);
                default: return K(d >= 0, h);
            }
        }
        if (op.equals("==")) return K(same(l.v, r.v), h);
        if (op.equals("!=")) return K(!same(l.v, r.v), h);
        if (l.v instanceof String && r.v instanceof String) {
            int c = compareScalars((String) l.v, (String) r.v);
            boolean res = op.equals("<") ? c < 0 : op.equals("<=") ? c <= 0 : op.equals(">") ? c > 0 : c >= 0;
            return K(res, h);
        }
        return K(Boolean.FALSE, h);
    }

    static R evalVar(Object nameO, Env E) {
        if (nameO instanceof String && E.lets.containsKey(nameO)) {
            String name = (String) nameO;
            if (E.letStack.contains(name)) throw new RelexError("let \"" + name + "\" refers to itself", "cycle");
            if (!E.letCache.containsKey(name)) {
                E.letStack.add(name);
                try {
                    R r = evalNode(E.lets.get(name), E);
                    E.letCache.put(name, r);
                    if (E.traceLets != null && !E.traceLets.has(name)) {
                        JsonObject t = new JsonObject();
                        t.add("value", toJson(r.v));
                        t.add("until", toJson(ceilMs(r.h)));
                        E.traceLets.add(name, t);
                    }
                } catch (RelexError ex) {
                    if (E.traceLets != null && !E.traceLets.has(name)) {
                        JsonObject t = new JsonObject();
                        t.addProperty("error", ex.getMessage());
                        t.addProperty("code", ex.code);
                        E.traceLets.add(name, t);
                    }
                    throw ex;
                } finally {
                    E.letStack.remove(E.letStack.size() - 1);
                }
            }
            return E.letCache.get(name);
        }
        if (!(nameO instanceof String)) return K(null);
        String name = (String) nameO;
        Map<String, Object> ctx = E.ctx;
        switch (name) {
            case "now":
                return new R(E.now, 1, INF);
            case "surface": {
                Object s = ctx.get("surface");
                return K(s instanceof String && !((String) s).isEmpty() ? s : "apps");
            }
            case "place": {
                Object p = ctx.get("place");
                return K(p instanceof String ? p : null);
            }
            case "online":
                return K(!Boolean.FALSE.equals(ctx.get("online")));
            case "data": case "state": case "device": case "self":
                return K(obj(name, E));
            case "tasks": {
                double running = 0, needs = 0, failed = 0, h = INF;
                for (String nm : taskNames(E)) {
                    Object[] tv = taskView(E, nm);
                    h = Math.min(h, (Double) tv[1]);
                    Object st = asMap(tv[0]).get("state");
                    if ("running".equals(st)) running++;
                    if ("needs_you".equals(st)) needs++;
                    if ("failed".equals(st)) failed++;
                }
                Map<String, Object> o = new LinkedHashMap<String, Object>();
                o.put("running", running);
                o.put("needs_you", needs);
                o.put("failed", failed);
                return K(o, h);
            }
            case "hour": case "minute": case "minutes": case "weekday": case "is_weekend": case "today": case "month":
            case "day_of_month": case "daypart":
                break;
            default:
                return K(null);
        }
        Parts L = parts(E);
        double nextDay = cal(E, L.dayStart + D);
        switch (name) {
            case "hour":
                return K(L.hour, cal(E, L.dayStart + (L.hour + 1) * H));
            case "minute": {
                double local = E.now + L.off;
                return K(L.minute, cal(E, E.now - (local - Math.floor(local / M) * M) + M));
            }
            case "minutes":
                return new R(L.ms / M, 1 / M, nextDay);
            case "weekday":
                return K(L.weekday, nextDay);
            case "is_weekend":
                return K(L.weekday.equals("sat") || L.weekday.equals("sun"), nextDay);
            case "today":
                return K(L.y + "-" + pad(L.mo) + "-" + pad(L.dom), nextDay);
            case "month":
                return K((double) L.mo, nextDay);
            case "day_of_month":
                return K((double) L.dom, nextDay);
            default: {
                String part = "night";
                int next = 6;
                for (int i = 0; i < DAYPART_START.length; i++) {
                    if (L.hour >= DAYPART_START[i]) {
                        part = DAYPART_NAMES[i];
                        next = i + 1 < DAYPART_START.length ? DAYPART_START[i + 1] : 24;
                    }
                }
                return K(part, cal(E, L.dayStart + next * H));
            }
        }
    }

    static List<Double> nums(Object x) {
        List<Object> l = asList(x);
        if (l == null || l.size() > MAX_LIST) return null;
        List<Double> out = new ArrayList<Double>();
        for (Object y : l) if (isNum(y)) out.add((Double) y);
        return out;
    }

    static double fsum(List<Double> xs) {
        double t = 0;
        for (Double x : xs) t = t + x;
        return t;
    }

    static Double sd(List<Double> xs) {
        if (xs == null || xs.size() < 2) return null;
        double m = fsum(xs) / xs.size();
        double t = 0;
        for (Double c : xs) t = t + (c - m) * (c - m);
        return Math.sqrt(t / (xs.size() - 1));
    }

    /** The first whole ms after a moving x meets level ({@code now + 1} when it meets it now); INF when it never will. */
    static double crossing(R x, double level, Env E) {
        if (x.s == 0) return INF;
        double t = E.now - (num(x.v) - level) / x.s;
        if (t > E.now) return Math.floor(t) + 1;
        return t == E.now ? E.now + 1 : INF;
    }

    /** The horizon of floor(x·p + shift) for a moving x: its next step. */
    static double stepped(R x, double p, double shift, double hAll, Env E) {
        double h = hAll;
        if (x.s != 0) {
            double y = num(x.v) * p + shift;
            double f = Math.floor(y);
            double ys = x.s * p;
            double dt = ys > 0 ? (f + 1 - y) / ys : (y - f) / -ys;
            h = Math.min(h, E.now + Math.max(1, Math.floor(dt) + 1));
        }
        return h;
    }

    static R scaleLike(R x, Object a, Object b, Object c, Object d, double hAll, Env E) {
        if (!isNum(x.v) || !isNum(a) || !isNum(b) || !isNum(c) || !isNum(d) || num(a) == num(b)) return K(null, hAll);
        double av = num(a), bv = num(b), cv = num(c), dv = num(d), xv = num(x.v);
        double lo = Math.min(av, bv), hi = Math.max(av, bv);
        double k = (dv - cv) / (bv - av);
        double cl = Math.min(hi, Math.max(lo, xv));
        Double val = fin(cv + (cl - av) * k);
        double h = hAll, s = 0;
        if (x.s != 0) {
            // Inside, or on an edge and moving into the range: it moves with x until the edge it moves toward.
            if ((lo < xv && xv < hi) || (xv == lo && x.s > 0) || (xv == hi && x.s < 0)) {
                s = x.s * k;
                h = Math.min(h, crossing(x, x.s > 0 ? hi : lo, E));
            } else {
                h = Math.min(h, crossing(x, xv <= lo ? lo : hi, E));
            }
        }
        return new R(val, s, h);
    }

    static double pow10(int d) {
        double p = 1;
        for (int i = 0; i < Math.abs(d); i++) p = p * 10.0;
        return p;
    }

    static R evalCall(String op, List<Object> a, Env E) {
        int n = a.size();
        R[] args = new R[n];
        double hAll = INF;
        boolean moving = false;
        for (int i = 0; i < n; i++) {
            args[i] = evalNode(a.get(i), E);
            hAll = Math.min(hAll, args[i].h);
            if (args[i].s != 0) moving = true;
        }
        double now = E.now;
        double pureH = moving ? Math.min(hAll, now + E.tick) : hAll;
        Object v0 = n > 0 ? args[0].v : null, v1 = n > 1 ? args[1].v : null, v2 = n > 2 ? args[2].v : null;
        Object v3 = n > 3 ? args[3].v : null, v4 = n > 4 ? args[4].v : null;
        switch (op) {
            case "time_between": {
                Double fr = parseClock(v0), to = parseClock(v1);
                if (fr == null || to == null) return K(null, hAll);
                Parts L = parts(E);
                boolean inside = fr <= to ? (fr <= L.ms && L.ms < to) : (L.ms >= fr || L.ms < to);
                double c1 = L.dayStart + fr + (fr > L.ms ? 0 : D), c2 = L.dayStart + to + (to > L.ms ? 0 : D);
                return K(inside, Math.min(hAll, cal(E, Math.min(c1, c2))));
            }
            case "date_between": {
                Matcher ma = v0 instanceof String ? MD.matcher((String) v0) : null;
                Matcher mb = v1 instanceof String ? MD.matcher((String) v1) : null;
                if (ma == null || mb == null || !ma.matches() || !mb.matches()) return K(null, hAll);
                Parts L = parts(E);
                double h = Math.min(hAll, cal(E, L.dayStart + D));
                if (ma.group(1) != null && mb.group(1) != null) {
                    String t = L.y + "-" + pad(L.mo) + "-" + pad(L.dom);
                    return K(((String) v0).compareTo(t) <= 0 && t.compareTo((String) v1) <= 0, h);
                }
                int ak = Integer.parseInt(ma.group(2)) * 100 + Integer.parseInt(ma.group(3));
                int bk = Integer.parseInt(mb.group(2)) * 100 + Integer.parseInt(mb.group(3));
                long cur = L.mo * 100 + L.dom;
                return K(ak <= bk ? (ak <= cur && cur <= bk) : (cur >= ak || cur <= bk), h);
            }
            case "days_until": {
                Matcher m = v0 instanceof String ? DATE.matcher((String) v0) : null;
                if (m == null || !m.matches()) return K(null, hAll);
                Parts L = parts(E);
                double local = daysFromCivil(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), Long.parseLong(m.group(3))) * D
                        + (m.group(4) != null ? Integer.parseInt(m.group(4)) : 0) * H + (m.group(5) != null ? Integer.parseInt(m.group(5)) : 0) * M;
                double t = local - L.off;
                // Computed with today's offset: a daylight-saving change within the next day moves it.
                double nd = L.dayStart + D, h = hAll;
                if (E.zone.zone != null && E.zone.offset(nd) != L.off) h = Math.min(h, E.zone.transition(now, nd));
                return new R((t - now) / D, -1 / D, h);
            }
            case "since": {
                List<Map<String, Object>> es = eventsOf(E, v0);
                return es.isEmpty() ? K(null, hAll) : new R(now - num(es.get(es.size() - 1).get("t")), 1, hAll);
            }
            case "happened": {
                double[] c = windowCount(E, eventsOf(E, v0), v1);
                return K(c[0] > 0, Math.min(hAll, c[1]));
            }
            case "count": {
                double[] c = windowCount(E, eventsOf(E, v0), v1);
                return K(c[0], Math.min(hAll, c[1]));
            }
            case "last": {
                List<Map<String, Object>> es = eventsOf(E, v0);
                if (es.isEmpty()) return K(null, hAll);
                Map<String, Object> e = es.get(es.size() - 1);
                Map<String, Object> o = new LinkedHashMap<String, Object>();
                Map<String, Object> props = asMap(e.get("props"));
                if (props != null) o.putAll(props);
                o.put("t", e.get("t"));
                return K(o, hAll);
            }
            case "sum": {
                List<Map<String, Object>> lst = eventsOf(E, v0);
                double h = hAll;
                if (isNum(v2)) {
                    List<Map<String, Object>> f = new ArrayList<Map<String, Object>>();
                    for (Map<String, Object> e : lst) if (num(e.get("t")) > now - num(v2)) f.add(e);
                    lst = f;
                    for (Map<String, Object> e : lst) h = Math.min(h, num(e.get("t")) + num(v2));
                }
                double acc = 0;
                for (Map<String, Object> e : lst) {
                    Map<String, Object> p = asMap(e.get("props"));
                    Object x = p != null && v1 instanceof String ? p.get(v1) : null;
                    acc = acc + (isNum(x) ? num(x) : 0);
                }
                return K(fin(acc), h);
            }
            case "seen_count": {
                double[] c = windowCount(E, selfEvents(E, "shown"), v0);
                return K(c[0], Math.min(hAll, c[1]));
            }
            case "used_count": {
                double[] c = windowCount(E, selfEvents(E, USE_EVENTS), v0);
                return K(c[0], Math.min(hAll, c[1]));
            }
            case "ignored_count": {
                List<Map<String, Object>> used = selfEvents(E, USE_EVENTS);
                double lastUse = used.isEmpty() ? -INF : num(used.get(used.size() - 1).get("t"));
                int c = 0;
                for (Map<String, Object> e : selfEvents(E, "shown")) if (num(e.get("t")) > lastUse) c++;
                return K((double) c, hAll);
            }
            case "since_used": {
                List<Map<String, Object>> used = selfEvents(E, USE_EVENTS);
                return used.isEmpty() ? K(null, hAll) : new R(now - num(used.get(used.size() - 1).get("t")), 1, hAll);
            }
            case "snoozed": {
                Double until = snoozeUntil(E);
                return until != null ? K(Boolean.TRUE, until) : K(Boolean.FALSE, hAll);
            }
            case "dismissed": {
                double[] c = windowCount(E, selfEvents(E, "dismiss"), v0);
                return K(c[0] > 0, Math.min(hAll, c[1]));
            }
            case "stock": case "rate": case "runout_in": case "runout_at": {
                RelevanceTrack.Result t = track(E, v0);
                double th = t != null ? Math.min(hAll, t.horizon) : hAll;
                if (op.equals("rate")) return K(t == null || t.perDay == null ? null : t.perDay, th);
                if (t == null || t.level == null) return K(null, th);
                if (op.equals("stock")) return new R(t.level, t.slope, th);
                if (t.perDay == null || t.perDay == 0) return K(null, th);
                double ms = t.level / (t.perDay / D);
                double slopeIn = t.slope != 0 ? -1 : 0;
                Double v = fin(op.equals("runout_in") ? ms : now + ms);
                if (v == null) return K(null, th);
                // runout_at = now + runout_in: fixed while draining at its rate, moving with now under use events.
                return new R(v, op.equals("runout_in") ? slopeIn : 1 + slopeIn, th);
            }
            case "age": {
                Object u = v0 instanceof String ? obj("dataUpdated", E).get(v0) : null;
                return isNum(u) ? new R(now - num(u), 1, hAll) : K(null, hAll);
            }
            case "stale": case "fresh": {
                Object u = v0 instanceof String ? obj("dataUpdated", E).get(v0) : null;
                if (!isNum(u) || !isNum(v1)) return K(op.equals("stale"), hAll);
                boolean isStale = now - num(u) > num(v1);
                return K(op.equals("stale") == isStale, isStale ? hAll : Math.min(hAll, num(u) + num(v1) + 1));
            }
            case "has":
                return K(v0 != null, hAll);
            case "task": {
                Object[] tv = taskView(E, v0);
                return K(tv[0], Math.min(hAll, (Double) tv[1]));
            }
            case "task_active": {
                Object[] tv = taskView(E, v0);
                Object st = asMap(tv[0]).get("state");
                return K("running".equals(st) || "needs_you".equals(st), Math.min(hAll, (Double) tv[1]));
            }
            case "visible": {
                if (!(v0 instanceof String)) return K(Boolean.TRUE, hAll);
                String key = (String) v0;
                Object app = E.app;
                String full = key.contains("/") || !(app instanceof String) || ((String) app).isEmpty() ? key : app + "/" + key;
                Map<String, Object> vd = asMap(obj("verdicts", E).get(full));
                return K(vd == null || !Boolean.FALSE.equals(vd.get("show")), hAll);
            }
            case "at": {
                Object p = E.ctx.get("place");
                return K(p instanceof String && same(p, v0), hAll);
            }
            case "between": {
                if (n < 3) throw new RelexError("between() takes three arguments", "error");
                R lo = compare(">=", args[0], args[1], E), hi = compare("<=", args[0], args[2], E);
                return K(truthy(lo.v) && truthy(hi.v), Math.min(lo.h, hi.h));
            }
            case "min": case "max": {
                if (n == 0) return K(null, hAll);
                for (R x : args) if (!isNum(x.v)) return K(null, hAll);
                R best = args[0];
                double h = hAll;
                for (int i = 1; i < n; i++) {
                    R c = compare(op.equals("min") ? "<" : ">", args[i], best, E);
                    h = Math.min(h, c.h);
                    if (truthy(c.v)) best = args[i];
                }
                return new R(best.v, best.s, h);
            }
            case "abs": {
                if (!isNum(v0)) return K(null, hAll);
                double s0 = args[0].s, x0 = num(v0);
                boolean up = x0 > 0 || (x0 == 0 && s0 >= 0); // at 0 it leaves upward whichever way x moves
                double h = s0 != 0 && x0 != 0 ? Math.min(hAll, crossing(args[0], 0, E)) : hAll;
                return new R(Math.abs(x0), up ? s0 : -s0, h);
            }
            case "round": {
                if (!isNum(v0)) return K(null, hAll);
                Object dO = v1 == null ? (Object) 0.0 : v1;
                if (!isNum(dO) || !integral(num(dO)) || Math.abs(num(dO)) > 15) return K(null, hAll);
                int d = (int) num(dO);
                double p = pow10(d);
                R x = args[0];
                double val, h;
                if (d >= 0) {
                    val = roundHalfUp(num(x.v) * p) / p;
                    h = stepped(x, p, 0.5, hAll, E);
                } else {
                    val = roundHalfUp(num(x.v) / p) * p;
                    h = stepped(new R(num(x.v) / p, x.s / p, x.h), 1, 0.5, hAll, E);
                }
                return K(fin(val), h);
            }
            case "floor":
                if (!isNum(v0)) return K(null, hAll);
                return K(Math.floor(num(v0)), stepped(args[0], 1, 0, hAll, E));
            case "ceil": {
                if (!isNum(v0)) return K(null, hAll);
                R neg = new R(-num(v0), -args[0].s, args[0].h);
                return K(-Math.floor(-num(v0)) + 0.0, stepped(neg, 1, 0, hAll, E));
            }
            case "clamp":
                return scaleLike(n > 0 ? args[0] : K(null), v1, v2, v1, v2, hAll, E);
            case "scale":
                return scaleLike(n > 0 ? args[0] : K(null), v1, v2, v3, v4, hAll, E);
            case "avg": {
                List<Double> xs = nums(v0);
                return K(xs != null && !xs.isEmpty() ? (Object) (fsum(xs) / xs.size()) : null, hAll);
            }
            case "stddev":
                return K(sd(nums(v0)), hAll);
            case "zscore": {
                List<Double> xs = nums(v1);
                Double s = sd(xs);
                if (!isNum(v0) || s == null || s == 0) return K(null, pureH);
                return K(fin((num(v0) - fsum(xs) / xs.size()) / s), pureH);
            }
            case "pct_change":
                if (isNum(v0) && isNum(v1) && num(v1) != 0) return K(fin((num(v0) - num(v1)) / Math.abs(num(v1)) * 100), pureH);
                return K(null, pureH);
            case "len": {
                if (v0 instanceof List) return K((double) ((List<?>) v0).size(), hAll);
                if (v0 instanceof Map) return K((double) ((Map<?, ?>) v0).size(), hAll);
                if (v0 instanceof String) return K((double) ((String) v0).codePointCount(0, ((String) v0).length()), hAll);
                return K(null, hAll);
            }
            case "score": {
                Map<String, Object> o = asMap(v0);
                if (o == null) return K(null, hAll);
                double sm = 0, wsum = 0;
                for (int i = 0; i < SCORE_KEYS.length; i++) {
                    Object x = o.get(SCORE_KEYS[i]);
                    if (isNum(x)) {
                        sm = sm + SCORE_W[i] * Math.min(1, Math.max(0, num(x)));
                        wsum = wsum + SCORE_W[i];
                    }
                }
                return K(wsum != 0 ? (Object) roundHalfUp(100 * sm / wsum) : null, hAll);
            }
            case "day": {
                if (!isNum(v0)) return K(null, hAll);
                Parts L = parts(E);
                Parts T = localParts(E.zone, num(v0));
                double diff = roundHalfUp((T.dayStart - L.dayStart) / D);
                String nm = DAY_NAMES[T.wd];
                String txt = diff == 0 ? "today" : diff == 1 ? "tomorrow" : diff == -1 ? "yesterday"
                        : (diff > 1 && diff < 7) ? nm : nm + " " + T.dom + "." + pad(T.mo);
                return K(txt, Math.min(hAll, cal(E, L.dayStart + D)));
            }
            case "ago": {
                if (!isNum(v0)) return K(null, hAll);
                double x = Math.abs(num(v0));
                String txt;
                if (x >= 2 * D) txt = (long) roundHalfUp(x / D) + " days";
                else if (x >= D) txt = "1 day";
                else if (x >= 2 * H) txt = (long) roundHalfUp(x / H) + " hours";
                else if (x >= H) txt = "1 hour";
                else txt = (long) Math.max(1, roundHalfUp(x / M)) + " min";
                double s0 = num(v0) >= 0 ? args[0].s : -args[0].s;
                double unit = x >= 2 * D ? D : x >= 2 * H ? H : M;
                double h = stepped(new R(x / unit, s0 / unit, hAll), 1, 0.5, hAll, E);
                double[] edges = {H, 2 * H, D, 2 * D};
                for (double edge : edges) h = Math.min(h, crossing(new R(x, s0, hAll), edge, E));
                return K(txt, h);
            }
            default:
                throw new RelexError("unknown function " + op + "()", "unknown_function");
        }
    }

    /** The end of an active snooze: the widget's last {@code snooze} event or {@code ctx.person.snoozed_until}. */
    static Double snoozeUntil(Env E) {
        Double until = null;
        List<Map<String, Object>> sn = selfEvents(E, "snooze");
        if (!sn.isEmpty()) {
            Map<String, Object> p = asMap(sn.get(sn.size() - 1).get("props"));
            Object u = p != null ? p.get("until") : null;
            if (isNum(u) && num(u) > E.now) until = num(u);
        }
        Object u = obj("person", E).get("snoozed_until");
        if (isNum(u) && num(u) > E.now) until = until == null ? num(u) : Math.max(until, num(u));
        return until;
    }

    // ---------- expressions, verdicts, scenes ----------

    static Long ceilMs(double h) {
        return h == INF || Double.isNaN(h) ? null : Long.valueOf((long) Math.ceil(h));
    }

    /** One expression's outcome: {@link #value} and {@link #until}, or an {@link #error} code. */
    public static final class Outcome {
        public final Object value;
        public final Long until;
        public final String error;
        public final int steps;

        Outcome(Object value, Long until, String error, int steps) {
            this.value = value;
            this.until = until;
            this.error = error;
            this.steps = steps;
        }
    }

    /** One expression ({@code spec} supplies {@code lets} and {@code track}). */
    public static Outcome evaluateExpression(Object ir, Map<String, Object> ctx, Map<String, Object> spec) {
        Env E;
        try {
            E = makeEnv(spec, ctx);
        } catch (RelexError e) {
            return new Outcome(null, null, e.code, 0);
        }
        try {
            R r = evalNode(ir, E);
            return new Outcome(r.v, ceilMs(r.h), null, E.steps);
        } catch (RelexError e) {
            return new Outcome(null, null, e.code, E.steps);
        }
    }

    /** {priority, h}. */
    static double[] priorityOf(Map<String, Object> r, Env E, List<String> skipped) {
        double priority = 50, h = INF;
        Object rp = r.get("priority");
        if (rp == null) return new double[]{priority, h};
        if (isNum(rp)) return new double[]{num(rp), h};
        try {
            R p = evalNode(rp, E);
            if (isNum(p.v)) priority = num(p.v);
            h = Math.min(h, p.h);
            if (p.s != 0) h = Math.min(h, E.now + Math.max(M, Math.abs(5.0 / p.s)));
        } catch (RelexError ex) {
            if (skipped != null) skipped.add(r.get("id") + ".priority: " + ex.code);
        }
        return new double[]{priority, h};
    }

    static Object[] reasonOf(Map<String, Object> r, Env E) {
        List<Object> parts = asList(r.get("reason"));
        if (parts == null) return new Object[]{null, INF};
        StringBuilder out = new StringBuilder();
        double rh = INF;
        for (Object p : parts) {
            if (p instanceof String) {
                out.append((String) p);
                continue;
            }
            try {
                Map<String, Object> pm = asMap(p);
                R x = evalNode(pm != null ? pm.get("ir") : null, E);
                rh = Math.min(rh, x.h);
                if (x.s != 0) rh = Math.min(rh, E.now + M);
                out.append(textOf(x.v));
            } catch (RelexError ex) {
                out.append('?');
            }
        }
        return new Object[]{out.toString(), rh};
    }

    /**
     * The verdict of a compiled spec for {@code ctx} (SPEC.md §4). Null spec: {@code by: "none"}. A spec this evaluator
     * cannot run (another IR version, rules not a list): fail open.
     */
    public static Verdict evaluate(Map<String, Object> compiled, Map<String, Object> ctx) {
        if (compiled == null) return none();
        if (asList(compiled.get("rules")) == null) return failOpen("bad_spec: the spec is not a compiled relevance spec");
        Object ver = compiled.get("v");
        if (!(isNum(ver) && num(ver) == IR_VERSION)) return failOpen("ir_version: the spec is IR version " + text(ver) + "; this evaluator runs " + IR_VERSION);
        Env E;
        try {
            E = makeEnv(compiled, ctx);
        } catch (RelexError e) {
            return failOpen(e.code + ": " + e.getMessage());
        }
        Verdict out = new Verdict();
        boolean trace = Boolean.TRUE.equals(ctx.get("trace"));
        if (trace) {
            out.traceRules = new JsonArray();
            out.traceLets = E.traceLets = new JsonObject();
        }
        double h = INF;
        Map<String, Object> hit = null;
        for (Object ro : asList(compiled.get("rules"))) {
            Map<String, Object> r = asMap(ro);
            if (r == null) continue;
            JsonObject step = null;
            if (trace) {
                step = new JsonObject();
                step.add("rule", toJson(r.get("id")));
                step.addProperty("do", "hide".equals(r.get("do")) ? "hide" : "show");
                out.traceRules.add(step);
            }
            R res;
            try {
                res = r.get("when") == null ? K(Boolean.FALSE) : evalNode(r.get("when"), E);
            } catch (RelexError ex) {
                out.skipped.add(r.get("id") + ": " + ex.code);
                if (step != null) {
                    step.addProperty("error", ex.getMessage());
                    step.addProperty("code", ex.code);
                }
                continue;
            }
            if (step != null) {
                step.addProperty("matched", truthy(res.v));
                step.add("value", toJson(res.v));
                step.add("until", toJson(ceilMs(res.h)));
            }
            h = Math.min(h, res.h);
            if (truthy(res.v)) {
                hit = r;
                break;
            }
        }
        Map<String, Object> other = asMap(compiled.get("otherwise"));
        if (other == null) {
            other = new LinkedHashMap<String, Object>();
            other.put("id", "otherwise");
            other.put("do", "show");
        }
        Map<String, Object> r = hit != null ? hit : other;
        Object rc = r.get("recheck");
        if (isNum(rc) && num(rc) > 0) h = Math.min(h, E.now + Math.max(M, num(rc)));
        E.tick = RANK_TICK;
        double[] pr = priorityOf(r, E, out.skipped);
        double priority = pr[0];
        h = Math.min(h, pr[1]);
        priority = Math.max(0, Math.min(100, roundHalfUp(priority)));
        Object[] rs = reasonOf(r, E);
        String reason = (String) rs[0];
        double rh = (Double) rs[1];
        boolean show = !"hide".equals(r.get("do"));
        String by = "rule";
        Map<String, Object> person = obj("person", E);
        Object less = person.get("less");
        if (isNum(less) && num(less) > 0) {
            int levels = (int) Math.min(3, Math.floor(num(less)));
            for (int i = 0; i < levels; i++) priority = priority * 0.6;
            priority = roundHalfUp(priority);
            out.less = levels;
        }
        // An event already in the log but after now (a device clock a little ahead) counts from its t.
        for (Map<String, Object> e : E.events) if (num(e.get("t")) > E.now) h = Math.min(h, num(e.get("t")));
        Double until = snoozeUntil(E);
        if (Boolean.TRUE.equals(person.get("pinned"))) { // the pin beats the person's hide and a snooze; the rule's reason stays
            show = true;
            by = "pin";
        } else if (Boolean.TRUE.equals(person.get("hidden"))) {
            show = false;
            by = "person";
            reason = "You hid it";
        } else if (until != null) {
            show = false;
            by = "snooze";
            h = Math.min(h, until);
            reason = "You asked to be reminded later";
        }
        String rid = r.get("id") instanceof String ? (String) r.get("id") : "otherwise";
        Object size = r.get("size");
        Object face = r.get("face");
        out.show = show;
        out.by = by;
        out.priority = (int) priority;
        out.size = "s".equals(size) || "m".equals(size) || "l".equals(size) ? (String) size : null;
        out.rule = rid;
        out.face = face instanceof String && !((String) face).isEmpty() ? (String) face : rid;
        out.reason = reason;
        out.until = ceilMs(h);
        out.reasonUntil = ceilMs(rh);
        out.steps = E.steps;
        return out;
    }

    /** The active Hub scene of one bot (SPEC.md §4 "Hub scenes"). {@link #scene} null: {@code otherwise}. */
    public static final class SceneOutcome {
        public final String scene;
        public final String name;
        public final int priority;
        /** {@code "all"} or the slot list (plain values). */
        public final Object slots;
        public final Long until;

        SceneOutcome(String scene, String name, int priority, Object slots, Long until) {
            this.scene = scene;
            this.name = name;
            this.priority = priority;
            this.slots = slots;
            this.until = until;
        }
    }

    public static SceneOutcome evaluateScenes(Map<String, Object> compiled, Map<String, Object> ctx) {
        if (compiled == null || asList(compiled.get("scenes")) == null) return new SceneOutcome(null, null, 50, "all", null);
        Map<String, Object> spec = new LinkedHashMap<String, Object>();
        Map<String, Object> lets = asMap(compiled.get("lets"));
        spec.put("lets", lets != null ? lets : new LinkedHashMap<String, Object>());
        Env E;
        try {
            E = makeEnv(spec, ctx);
        } catch (RelexError e) {
            return new SceneOutcome(null, null, 50, "all", null);
        }
        double h = INF;
        for (Object so : asList(compiled.get("scenes"))) {
            Map<String, Object> sc = asMap(so);
            if (sc == null) continue;
            R res;
            try {
                res = evalNode(sc.get("when"), E);
            } catch (RelexError ex) {
                continue;
            }
            h = Math.min(h, res.h);
            if (truthy(res.v)) {
                E.tick = RANK_TICK;
                double[] pr = priorityOf(sc, E, null);
                h = Math.min(h, pr[1]);
                Object id = sc.get("id");
                Object name = sc.get("name");
                Object slots = sc.get("slots");
                return new SceneOutcome(id instanceof String ? (String) id : null,
                        name instanceof String && !((String) name).isEmpty() ? (String) name : id instanceof String ? (String) id : null,
                        (int) Math.max(0, Math.min(100, roundHalfUp(pr[0]))), slots != null ? slots : new ArrayList<Object>(), ceilMs(h));
            }
        }
        Map<String, Object> other = asMap(compiled.get("otherwise"));
        Object slots = other != null && other.containsKey("slots") ? other.get("slots") : "all";
        return new SceneOutcome(null, null, 50, slots, ceilMs(h));
    }
}
