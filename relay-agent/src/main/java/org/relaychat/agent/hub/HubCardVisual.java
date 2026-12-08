package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

/**
 * A Hub card's optional visual (owner 2026-12-07; the same rule on iOS: RelayHubCardVisual, reference
 * infra/relay-browser/hub/card_vectors.py {@code visual()}): the widget's {@code visual} object, {@code {icon:
 * "<emoji>"}} or {@code {chart: spark | bars | ring}} drawn natively from the template's fields (else its {@code data}
 * object, as {@link HubTemplate#of} reads them). Anything else draws nothing, and then the card has no slot at all.
 * <ul>
 *   <li>icon: the string trimmed, 1–8 code points;
 *   <li>spark: a stat's {@code spark} (its first 12 finite numbers), at least 2, normalized to 0…1 (all equal: 0.5);
 *   <li>bars: a stat's spark, or a list's rows (labelled, the first 4) whose value is a number or starts with one
 *       ("54%"), at least 2, each max(0, x) / max (none when the max ≤ 0);
 *   <li>ring: a progress's percent as its compact line computes it (the given percent clamped to 0–100, else from
 *       current and steps), or a stat whose unit is "%" and whose value is numeric, or a stat without a unit whose
 *       value ends in "%"; clamped, as 0…1.
 * </ul>
 * Pure.
 */
public final class HubCardVisual {
    public enum Kind {
        ICON, SPARK, BARS, RING;

        /** "icon", "spark", "bars", "ring" (the vectors' names). */
        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public final Kind kind;
    /** The emoji ({@link Kind#ICON}); null otherwise. */
    public final String text;
    /** 0…1 per point or bar ({@link Kind#SPARK}, {@link Kind#BARS}); empty otherwise. */
    public final double[] values;
    /** 0…1 ({@link Kind#RING}); 0 otherwise. */
    public final double value;

    private HubCardVisual(Kind kind, String text, double[] values, double value) {
        this.kind = kind;
        this.text = text;
        this.values = values;
        this.value = value;
    }

    /** The widget's visual, or null (none, unknown, or nothing to draw). */
    public static HubCardVisual of(HubWidget w) {
        if (w == null || w.visual == null) return null;
        JsonObject v = w.visual;
        JsonElement icon = v.get("icon");
        if (icon != null && icon.isJsonPrimitive() && icon.getAsJsonPrimitive().isString()) {
            String t = strip(icon.getAsString());
            int n = t.codePointCount(0, t.length());
            return n > 0 && n <= 8 ? new HubCardVisual(Kind.ICON, t, new double[0], 0) : null;
        }
        String chart = string(v.get("chart"));
        String template = w.template;
        if (template == null) return null;
        JsonObject f = w.fields;
        if (f == null) f = w.data != null && w.data.isJsonObject() ? w.data.getAsJsonObject() : null;
        if (f == null || chart == null) return null;
        List<Double> spark = new ArrayList<Double>();
        JsonElement s = f.get("spark");
        if (s != null && s.isJsonArray()) {
            for (JsonElement e : s.getAsJsonArray()) {
                Double x = finiteNumber(e);
                if (x != null && spark.size() < 12) spark.add(x);
            }
        }
        if (chart.equals("spark")) {
            if (!template.equals("stat") || spark.size() < 2) return null;
            double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
            for (double x : spark) {
                lo = Math.min(lo, x);
                hi = Math.max(hi, x);
            }
            double[] out = new double[spark.size()];
            // Halved first: a range near ±1e308 overflows to infinity otherwise (card_vectors.py the same).
            for (int i = 0; i < out.length; i++) out[i] = hi == lo ? 0.5 : (spark.get(i) / 2 - lo / 2) / (hi / 2 - lo / 2);
            return new HubCardVisual(Kind.SPARK, null, out, 0);
        }
        if (chart.equals("bars")) {
            List<Double> values = new ArrayList<Double>();
            if (template.equals("stat")) {
                values.addAll(spark);
            } else if (template.equals("list") && f.get("rows") != null && f.get("rows").isJsonArray()) {
                int taken = 0;
                for (JsonElement e : f.getAsJsonArray("rows")) {
                    if (taken >= 4) break;
                    if (!e.isJsonObject()) continue;
                    String label = string(e.getAsJsonObject().get("label"));
                    if (label == null || strip(label).isEmpty()) continue;
                    taken++;
                    Double n = num(e.getAsJsonObject().get("value"));
                    if (n != null) values.add(n);
                }
            }
            if (values.size() < 2) return null;
            double top = 0;
            for (double x : values) top = Math.max(top, x);
            if (top <= 0) return null;
            double[] out = new double[values.size()];
            for (int i = 0; i < out.length; i++) out[i] = Math.max(0, values.get(i)) / top;
            return new HubCardVisual(Kind.BARS, null, out, 0);
        }
        if (chart.equals("ring")) {
            Double percent = null;
            if (template.equals("progress")) {
                Double p = finiteNumber(f.get("percent"));
                if (p != null) {
                    percent = Math.min(100.0, Math.max(0.0, p));
                } else {
                    int steps = 0;
                    JsonElement st = f.get("steps");
                    if (st != null && st.isJsonArray()) {
                        for (JsonElement e : st.getAsJsonArray()) {
                            if (steps >= 6) break;
                            String str = string(e);
                            if (str != null ? !strip(str).isEmpty() : finiteNumber(e) != null) steps++;
                        }
                    }
                    Double c = finiteNumber(f.get("current"));
                    if (steps > 1 && c != null) {
                        int cur = (int) Math.min(steps - 1, Math.max(0, Math.floor(c)));
                        percent = cur * 100.0 / (steps - 1);
                    }
                }
            } else if (template.equals("stat")) {
                JsonElement value = f.get("value"), unit = f.get("unit");
                String u = string(unit);
                boolean noUnit = unit == null || unit.isJsonNull() || "".equals(u);
                if (u != null && strip(u).equals("%")) {
                    percent = num(value);
                } else if (noUnit && string(value) != null && strip(string(value)).endsWith("%")) {
                    percent = num(value);
                }
                if (percent != null) percent = Math.min(100.0, Math.max(0.0, percent));
            }
            return percent == null ? null : new HubCardVisual(Kind.RING, null, new double[0], percent / 100.0);
        }
        return null;
    }

    /** A JSON number (not a boolean) that is finite; null otherwise. */
    private static Double finiteNumber(JsonElement e) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
        double d = e.getAsDouble();
        return Double.isNaN(d) || Double.isInfinite(d) ? null : d;
    }

    /** A finite number, or a string that starts with one ("54%", "8,5 ч"); null otherwise. */
    static Double num(JsonElement e) {
        Double n = finiteNumber(e);
        if (n != null) return n;
        String s = string(e);
        if (s == null) return null;
        // ^[ \t\n]*(-?[0-9]+(?:[.,][0-9]+)?): ASCII digits; a comma is a decimal point ("1,240" is 1.24).
        int i = 0, len = s.length();
        while (i < len && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\n')) i++;
        StringBuilder b = new StringBuilder();
        if (i < len && s.charAt(i) == '-') {
            b.append('-');
            i++;
        }
        int digits = 0;
        while (i < len && ascii(s.charAt(i))) {
            b.append(s.charAt(i++));
            digits++;
        }
        if (digits == 0) return null;
        if (i + 1 < len && (s.charAt(i) == '.' || s.charAt(i) == ',') && ascii(s.charAt(i + 1))) {
            b.append('.');
            i++;
            while (i < len && ascii(s.charAt(i))) b.append(s.charAt(i++));
        }
        try {
            return Double.parseDouble(b.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean ascii(char c) {
        return c >= '0' && c <= '9';
    }

    private static String string(JsonElement e) {
        return e != null && e.isJsonPrimitive() && ((JsonPrimitive) e).isString() ? e.getAsString() : null;
    }

    /** Python's str.strip(): whitespace off both ends (Unicode). */
    static String strip(String s) {
        int a = 0, b = s.length();
        while (a < b && space(s.charAt(a))) a++;
        while (b > a && space(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    private static boolean space(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
    }

    /** {kind, text | values | value} (debug, tests). */
    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind.key());
        if (kind == Kind.ICON) o.addProperty("text", text);
        if (kind == Kind.SPARK || kind == Kind.BARS) {
            JsonArray a = new JsonArray();
            for (double x : values) a.add(x);
            o.add("values", a);
        }
        if (kind == Kind.RING) o.addProperty("value", value);
        return o;
    }
}
