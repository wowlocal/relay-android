package org.relaychat.agent.hub;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.apps.Util;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The native rendering model of a Hub widget on Android (docs relay-nav-activity-hub.md §5.2: Android draws the
 * {@code stat}, {@code progress} and {@code list} templates from {@code fields}; any other widget, a raw html one
 * included, is a title-only tile). Pure: {@link #of} reads the widget, {@link #plan} decides what a tile of a size
 * shows. Tolerant: values of the wrong type read as absent; lists longer than the server allows are cut. A template
 * widget reads {@code fields}, else its {@code data} when that is an object (the server mirrors fields into data).
 *
 * <p>Fields (server {@code checkHubFields}):
 * <ul>
 *   <li>all: {@code title?} (else the widget's title), {@code tone?} ({@code neutral|ok|warn|bad|info});
 *   <li>{@code stat}: {@code value} (string or number; required, else TITLE), {@code unit?}, {@code caption?},
 *       {@code delta?} (string, or number shown with its sign: {@code +3}, {@code -1.5}), {@code trend?}
 *       ({@code up|down|flat}; absent with a numeric delta: from its sign), {@code spark?} (the last 12 numbers;
 *       other entries are skipped);
 *   <li>{@code progress}: {@code steps?} (the first 6 strings), {@code current?} (an index, clamped to the steps; -1
 *       without steps), {@code percent?} (clamped to 0..100; absent: {@code current / (steps - 1) * 100} with more
 *       than one step and a current), {@code eta?}, {@code caption?}. Needs steps or a percent, else TITLE;
 *   <li>{@code list}: {@code rows} (the first 4 objects with a non-empty {@code label}; {@code value?} string or
 *       number; {@code state?} {@code ok|warn|bad|info}). Needs at least one row, else TITLE.
 * </ul>
 * Numbers are written without a trailing {@code .0} ({@code 3}, {@code 2.5}, {@code 1200}).
 */
public final class HubTemplate {
    public enum Kind { STAT, PROGRESS, LIST, TITLE }

    public enum Tone {
        NEUTRAL, OK, WARN, BAD, INFO;

        /** The tone named (case-insensitive); {@link #NEUTRAL} when absent or unknown. */
        public static Tone of(String s) {
            Tone t = orNull(s);
            return t != null ? t : NEUTRAL;
        }

        /** The tone named, or null when absent or unknown. */
        static Tone orNull(String s) {
            if (s == null) return null;
            String k = s.trim().toLowerCase(Locale.ROOT);
            if (k.equals("neutral")) return NEUTRAL;
            if (k.equals("ok")) return OK;
            if (k.equals("warn")) return WARN;
            if (k.equals("bad")) return BAD;
            if (k.equals("info")) return INFO;
            return null;
        }
    }

    /** A list row. */
    public static final class Row {
        public final String label;
        /** Null when none. */
        public final String value;
        /** {@link Tone#OK}, {@link Tone#WARN}, {@link Tone#BAD} or {@link Tone#INFO}; null when none. */
        public final Tone state;

        Row(String label, String value, Tone state) {
            this.label = label;
            this.value = value;
            this.state = state;
        }
    }

    /**
     * What a tile of one size shows. Tiles are 96 dp tall: {@code s} half width (~171 dp on a 402 dp phone), {@code m}
     * full width (~362 dp). Every kind shows its title.
     * <ul>
     *   <li>STAT s: value + unit, the delta when there is one, the caption only when there is no delta, no spark.
     *       STAT m: value + unit, delta (with the trend arrow), caption, the spark when it has at least 2 points;
     *   <li>PROGRESS s: a bar when there is a percent (given or derived) unless the bot gave steps and no percent: then
     *       the steps as dots (current highlighted, no labels); the current step's label (or the percent) with the eta
     *       at its right, then the caption on one line (as iOS's s layout). PROGRESS m: the steps with labels (all, at most 6), the bar and its percent when there is
     *       one, and one line of caption and eta ({@code "caption · eta"});
     *   <li>LIST s: 2 rows in 1 column. LIST m: up to 4 rows, in 2 columns when there are more than 2 rows, else 1;
     *   <li>TITLE: only the title.
     * </ul>
     * {@link #maxRows} is the number of rows to draw (≤ the rows there are); {@link #caption} is the caption line's
     * text when {@link #showCaption}.
     */
    public static final class Plan {
        public final int maxRows;
        public final int columns;
        public final boolean showCaption;
        public final boolean showSpark;
        /** Progress: draw the steps (dots on {@code s}, with labels when {@link #showStepLabels}). */
        public final boolean showSteps;
        public final boolean showEta;
        public final boolean showDelta;
        public final boolean showUnit;
        /** Progress: the step labels under/next to the dots. */
        public final boolean showStepLabels;
        /** Progress: the bar (and its percent text). */
        public final boolean showBar;
        /** The caption line's text (stat: caption; progress: see the class comment); null when none. */
        public final String caption;

        Plan(int maxRows, int columns, boolean showCaption, boolean showSpark, boolean showSteps, boolean showEta,
             boolean showDelta, boolean showUnit, boolean showStepLabels, boolean showBar, String caption) {
            this.maxRows = maxRows;
            this.columns = columns;
            this.showCaption = showCaption && caption != null;
            this.showSpark = showSpark;
            this.showSteps = showSteps;
            this.showEta = showEta;
            this.showDelta = showDelta;
            this.showUnit = showUnit;
            this.showStepLabels = showStepLabels;
            this.showBar = showBar;
            this.caption = this.showCaption ? caption : null;
        }
    }

    public static final int MAX_SPARK = 12;
    public static final int MAX_STEPS = 6;
    public static final int MAX_ROWS = 4;

    public final Kind kind;
    /** {@code fields.title}, else the widget's title. */
    public final String title;
    public final Tone tone;

    // stat
    public final String value;
    public final String unit;
    /** Stat and progress. */
    public final String caption;
    public final String delta;
    /** {@code up}, {@code down}, {@code flat} or null. */
    public final String trend;
    /** Never null; empty when none. */
    public final double[] spark;

    // progress
    /** Never null. */
    public final List<String> steps;
    /** The current step's index; -1 when none. */
    public final int current;
    /** 0..100; null when none. */
    public final Double percent;
    /** The bot gave {@code percent} (not derived from the steps). */
    public final boolean percentGiven;
    public final String eta;

    // list
    /** Never null. */
    public final List<Row> rows;

    private HubTemplate(Kind kind, String title, Tone tone, String value, String unit, String caption, String delta,
                        String trend, double[] spark, List<String> steps, int current, Double percent,
                        boolean percentGiven, String eta, List<Row> rows) {
        this.kind = kind;
        this.title = title;
        this.tone = tone;
        this.value = value;
        this.unit = unit;
        this.caption = caption;
        this.delta = delta;
        this.trend = trend;
        this.spark = spark;
        this.steps = Collections.unmodifiableList(steps);
        this.current = current;
        this.percent = percent;
        this.percentGiven = percentGiven;
        this.eta = eta;
        this.rows = Collections.unmodifiableList(rows);
    }

    private static HubTemplate title(String title, Tone tone) {
        return new HubTemplate(Kind.TITLE, title, tone, null, null, null, null, null, new double[0],
                new ArrayList<String>(), -1, null, false, null, new ArrayList<Row>());
    }

    /**
     * The one-line value of the Hub's compact card (the chat list's inline Hub, 2026-12-07: "Deploys · 3 green"): a
     * stat's value and unit (its caption without a unit), a progress's current step and percent, a list's first row
     * (label · value, "+N" for the rest); "" for a title-only widget.
     */
    public String compactLine() {
        switch (kind) {
            case STAT: {
                String v = value != null ? value : "";
                if (unit != null && !unit.isEmpty()) return (v + (tightUnit(unit) ? "" : " ") + unit).trim();
                if (caption != null && !caption.isEmpty()) return (v + " " + caption).trim();
                return v;
            }
            case PROGRESS: {
                String step = current >= 0 && current < steps.size() ? steps.get(current) : null;
                String pct = percent != null ? format(Math.round(percent)) + "%" : null;
                if (step != null && pct != null) return step + " · " + pct;
                if (step != null) return step;
                if (pct != null) return pct;
                return eta != null ? eta : "";
            }
            case LIST: {
                if (rows.isEmpty()) return "";
                Row r = rows.get(0);
                String line = r.value != null && !r.value.isEmpty() ? r.label + " · " + r.value : r.label;
                return rows.size() > 1 ? line + " +" + (rows.size() - 1) : line;
            }
            default:
                return "";
        }
    }

    /** A unit written against its number ("42%", "21°", "18°C"); any other takes a space ("128 мс"). */
    static boolean tightUnit(String unit) {
        String u = unit.trim();
        // "°С" with a Cyrillic С (U+0421) too: a symbol unit as written in Russian.
        return u.equals("%") || u.equals("‰") || u.equals("°") || u.equals("°C") || u.equals("°F") || u.equals("°\u0421");
    }

    /** The model of a widget's tile. */
    public static HubTemplate of(HubWidget w) {
        // The title: fields.title, else the widget's title, else its slug (any template, an unknown one included).
        String widgetTitle = w.title != null && !w.title.trim().isEmpty() ? w.title.trim() : (w.slug != null ? w.slug : "");
        JsonObject f = w.fields;
        if (f == null && w.data != null && w.data.isJsonObject()) {
            // The server mirrors fields into data (Hermes's publicData): read it when fields are absent.
            f = w.data.getAsJsonObject();
        }
        if (w.template == null || f == null) {
            return title(widgetTitle, Tone.NEUTRAL);
        }
        String t = text(f, "title");
        String title = t != null ? t : widgetTitle;
        Tone tone = Tone.of(Util.str(f, "tone"));
        if (w.template.equals("stat")) {
            String value = textOrNumber(f.get("value"));
            if (value == null) {
                return title(title, tone);
            }
            String delta = null;
            String derived = null;
            JsonElement d = f.get("delta");
            if (isNumber(d)) {
                double n = d.getAsDouble();
                if (finite(n)) {
                    delta = n > 0 ? "+" + format(n) : format(n);
                    derived = n > 0 ? "up" : n < 0 ? "down" : "flat";
                }
            } else {
                delta = text(f, "delta");
            }
            String trend = Util.str(f, "trend");
            if (!"up".equals(trend) && !"down".equals(trend) && !"flat".equals(trend)) {
                trend = derived;
            }
            List<Double> points = new ArrayList<Double>();
            JsonElement s = f.get("spark");
            if (s != null && s.isJsonArray()) {
                for (JsonElement e : s.getAsJsonArray()) {
                    if (isNumber(e)) {
                        double n = e.getAsDouble();
                        if (!Double.isNaN(n) && !Double.isInfinite(n)) points.add(n);
                    }
                }
            }
            int from = Math.max(0, points.size() - MAX_SPARK);
            double[] spark = new double[points.size() - from];
            for (int i = from; i < points.size(); i++) spark[i - from] = points.get(i);
            return new HubTemplate(Kind.STAT, title, tone, value, text(f, "unit"), text(f, "caption"), delta, trend,
                    spark, new ArrayList<String>(), -1, null, false, null, new ArrayList<Row>());
        }
        if (w.template.equals("progress")) {
            List<String> steps = new ArrayList<String>();
            JsonElement s = f.get("steps");
            if (s != null && s.isJsonArray()) {
                for (JsonElement e : s.getAsJsonArray()) {
                    if (steps.size() >= MAX_STEPS) break;
                    String label = e.isJsonPrimitive() ? textOrNumber(e) : null;
                    if (label != null) steps.add(label);
                }
            }
            int current = -1;
            JsonElement c = f.get("current");
            if (isNumber(c) && !steps.isEmpty() && !Double.isNaN(c.getAsDouble())) {
                double n = c.getAsDouble(); // ±Infinity and huge values clamp to the steps
                current = (int) Math.max(0, Math.min(steps.size() - 1, Math.floor(n)));
            }
            Double percent = null;
            boolean given = false;
            JsonElement p = f.get("percent");
            if (isNumber(p) && !Double.isNaN(p.getAsDouble())) {
                percent = Math.max(0.0, Math.min(100.0, p.getAsDouble()));
                given = true;
            } else if (steps.size() > 1 && current >= 0) {
                percent = current * 100.0 / (steps.size() - 1);
            }
            String eta = text(f, "eta");
            if (steps.isEmpty() && percent == null && eta == null) {
                return title(title, tone);
            }
            return new HubTemplate(Kind.PROGRESS, title, tone, null, null, text(f, "caption"), null, null,
                    new double[0], steps, current, percent, given, eta, new ArrayList<Row>());
        }
        if (w.template.equals("list")) {
            List<Row> rows = new ArrayList<Row>();
            JsonElement r = f.get("rows");
            if (r != null && r.isJsonArray()) {
                for (JsonElement e : r.getAsJsonArray()) {
                    if (rows.size() >= MAX_ROWS) break;
                    if (!e.isJsonObject()) continue;
                    JsonObject row = e.getAsJsonObject();
                    String label = text(row, "label");
                    if (label == null) continue;
                    Tone state = Tone.orNull(Util.str(row, "state"));
                    if (state == Tone.NEUTRAL) state = null;
                    rows.add(new Row(label, textOrNumber(row.get("value")), state));
                }
            }
            if (rows.isEmpty()) {
                return title(title, tone);
            }
            return new HubTemplate(Kind.LIST, title, tone, null, null, null, null, null, new double[0],
                    new ArrayList<String>(), -1, null, false, null, rows);
        }
        return title(title, tone);
    }

    /** What a tile of {@code size} ({@code s}, {@code m}; anything else is {@code s}) shows (see {@link Plan}). */
    public Plan plan(String size) {
        boolean wide = HubWidget.WIDE.equals(size);
        switch (kind) {
            case STAT:
                if (wide) {
                    return new Plan(0, 1, caption != null, spark.length >= 2, false, false, delta != null,
                            unit != null, false, false, caption);
                }
                return new Plan(0, 1, caption != null && delta == null, false, false, false, delta != null,
                        unit != null, false, false, caption);
            case PROGRESS:
                if (wide) {
                    String line = join(caption, eta);
                    return new Plan(0, 1, line != null, false, !steps.isEmpty(), eta != null, false, false,
                            !steps.isEmpty(), percent != null, line);
                }
                // s (as iOS): the current step (or the percent) with the eta at its right, the dots or the bar,
                // then the caption on one line. The step label is the tile's main line, not the caption.
                boolean dots = !steps.isEmpty() && !percentGiven;
                return new Plan(0, 1, caption != null, false, dots, eta != null, false, false, false,
                        !dots && percent != null, caption);
            case LIST:
                if (wide) {
                    int n = Math.min(MAX_ROWS, rows.size());
                    return new Plan(n, n > 2 ? 2 : 1, false, false, false, false, false, false, false, false, null);
                }
                return new Plan(Math.min(2, rows.size()), 1, false, false, false, false, false, false, false, false, null);
            default:
                return new Plan(0, 1, false, false, false, false, false, false, false, false, null);
        }
    }

    /** The percent as the bar's label ({@code "40%"}, rounded); null when none. */
    public String percentText() {
        return percent != null ? Math.round(percent) + "%" : null;
    }

    /** A number without a trailing {@code .0}: {@code 3}, {@code 2.5}, {@code -1.25}, {@code 1200}. */
    public static String format(double n) {
        if (Double.isNaN(n) || Double.isInfinite(n)) {
            return String.valueOf(n);
        }
        if (n == Math.rint(n) && Math.abs(n) < 1e15) {
            return Long.toString((long) n);
        }
        return BigDecimal.valueOf(n).stripTrailingZeros().toPlainString();
    }

    private static boolean finite(double n) {
        return !Double.isNaN(n) && !Double.isInfinite(n);
    }

    private static boolean isNumber(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber();
    }

    /** A non-empty string, or a number formatted; null otherwise. */
    private static String textOrNumber(JsonElement e) {
        if (e == null || !e.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isNumber()) {
            double n = p.getAsDouble();
            return finite(n) ? format(n) : null; // NaN and infinities read as absent
        }
        if (p.isString()) {
            String s = p.getAsString().trim();
            return s.isEmpty() ? null : s;
        }
        return null;
    }

    /** A non-empty (after trimming) string field; null otherwise. */
    /** A non-empty string field, trimmed; null otherwise. */
    private static String text(JsonObject o, String key) {
        String s = Util.str(o, key);
        return s != null && !s.trim().isEmpty() ? s.trim() : null;
    }

    private static String join(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a + " · " + b;
    }

    // MARK: facts (a tile without a template)

    /** One line of a tile without a template: {@code key} is null for a preferred key (the value says it all). */
    public static final class Fact {
        public final String key;
        public final String value;

        Fact(String key, String value) {
            this.key = key;
            this.value = value;
        }

        @Override
        public String toString() {
            return key != null ? key + ": " + value : value;
        }
    }

    private static final String[] PREFERRED = {"value", "text", "caption", "status", "state", "eta", "summary", "message", "title"};

    /**
     * Up to {@code max} scalar fields of a widget's data for a tile that has no template (raw html: Android has no
     * widget runtime in the Hub), so the tile is not an empty box. Scalars of the data object and of the objects in it
     * (one level down) count, in their order; the preferred keys come first ({@code value, text, caption, status, state,
     * eta, …}, shown without their key), then the first other scalars as "key: value". A value equal to the tile's title
     * is skipped. Times in ms (keys like start, end, at, time) show as HH:mm.
     */
    public static List<Fact> facts(HubWidget w, int max) {
        List<Fact> out = new ArrayList<Fact>();
        JsonElement data = w.fields != null ? w.fields : w.data;
        if (data == null || !data.isJsonObject() || max <= 0) return out;
        List<String[]> scalars = new ArrayList<String[]>();
        collect(data.getAsJsonObject(), 0, scalars);
        String title = w.title != null ? w.title.trim() : "";
        List<String[]> left = new ArrayList<String[]>();
        for (String[] s : scalars) {
            if (!s[1].equalsIgnoreCase(title)) left.add(s);
        }
        for (String key : PREFERRED) {
            for (int i = 0; i < left.size() && out.size() < max; i++) {
                if (left.get(i)[0].equalsIgnoreCase(key)) {
                    out.add(new Fact(null, left.remove(i)[1]));
                    break;
                }
            }
        }
        for (int i = 0; i < left.size() && out.size() < max; i++) {
            if ("tone".equals(left.get(i)[0])) continue;
            out.add(new Fact(left.get(i)[0].replace('_', ' '), left.get(i)[1]));
        }
        return out;
    }

    private static void collect(JsonObject o, int depth, List<String[]> out) {
        for (java.util.Map.Entry<String, JsonElement> e : o.entrySet()) {
            JsonElement v = e.getValue();
            if (v == null || v.isJsonNull()) continue;
            if (v.isJsonPrimitive()) {
                String s = scalar(e.getKey(), v.getAsJsonPrimitive());
                if (s != null) out.add(new String[]{e.getKey(), s});
            } else if (v.isJsonObject() && depth < 1) {
                collect(v.getAsJsonObject(), depth + 1, out);
            }
        }
    }

    private static String scalar(String key, JsonPrimitive p) {
        if (p.isBoolean()) return p.getAsBoolean() ? "yes" : "no";
        if (p.isNumber()) {
            double n = p.getAsDouble();
            String k = key.toLowerCase(Locale.ROOT);
            if (n > 1e12 && n < 1e14 && (k.endsWith("start") || k.endsWith("end") || k.endsWith("at") || k.endsWith("time") || k.endsWith("_ms"))) {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm", Locale.getDefault());
                return f.format(new java.util.Date((long) n));
            }
            return format(n);
        }
        String s = p.getAsString().trim();
        if (s.isEmpty() || s.length() > 200) return null;
        return s;
    }
}
