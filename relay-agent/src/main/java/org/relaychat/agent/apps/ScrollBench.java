package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The DEBUG scroll benchmark's pure parts (docs/relay-agent-browser.md "Scroll benchmark"; iOS {@code RelayFramePacer},
 * {@code RelayScrollBenchmark}): the matrices, the test grid's items and pages, frame pacing (dt between frames against
 * the frame's budget: dropped when dt exceeds 1.5 budgets, hitch time Σ max(0, dt − budget) per second) and the results
 * card's text. The Android library drives the flings ({@code OverScroller}) and reads the frames ({@code Choreographer},
 * {@code FrameMetrics}).
 */
public final class ScrollBench {
    public static final String APP_ID = "relay-bench-local";
    public static final String ICON_PREFIX = "relay-bench-icon-";
    public static final int ICON_COUNT = 64;
    public static final List<AppManifest.Size> SIZES = Collections.unmodifiableList(Arrays.asList(
            AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.M, AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.L,
            AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.M, AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.M));
    /** The design's pass bar: hitch under 5 ms/s, p99 within 16.7 ms, no frame over 33 ms. */
    public static final double PASS_HITCH_MS_PER_S = 5.0;
    public static final double PASS_P99_MS = 16.7;
    public static final double PASS_MAX_MS = 33.4;

    private ScrollBench() {
    }

    /** One run of the matrix. */
    public static final class Config {
        public final int widgets;
        /** {@code liquid}, {@code blur} or {@code none}. */
        public final String glass;
        public final WidgetPool.Policy policy;
        public final boolean animated;

        public Config(int widgets, String glass, WidgetPool.Policy policy, boolean animated) {
            this.widgets = widgets;
            this.glass = glass;
            this.policy = policy;
            this.animated = animated;
        }

        public String name() {
            return widgets + "w " + glass + " " + policy.wire + (animated ? " +anim" : "");
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("widgets", widgets);
            o.addProperty("glass", glass);
            o.addProperty("policy", policy.wire);
            o.addProperty("animated", animated);
            o.addProperty("renderer", "web");
            return o;
        }
    }

    public static final List<String> GLASSES = Collections.unmodifiableList(Arrays.asList("liquid", "blur", "none"));

    /** {@code quick} (9 runs), {@code full} (37), {@code smoke} (3: the emulator check). */
    public static List<Config> configs(String matrix) {
        List<Config> out = new ArrayList<Config>();
        if ("full".equals(matrix)) {
            for (int widgets : new int[]{0, 4, 8, 12}) {
                for (String glass : GLASSES) {
                    for (WidgetPool.Policy policy : WidgetPool.Policy.values()) {
                        // 0 widgets under each policy too: 4 × 3 × 3 + the animated run = 37 (the design's count).
                        out.add(new Config(widgets, glass, policy, false));
                    }
                }
            }
            out.add(new Config(8, "liquid", WidgetPool.Policy.LIVE, true));
            return out;
        }
        if ("smoke".equals(matrix)) {
            out.add(new Config(0, "liquid", WidgetPool.Policy.LIVE, false));
            out.add(new Config(8, "liquid", WidgetPool.Policy.LIVE, false));
            out.add(new Config(8, "blur", WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, true));
            return out;
        }
        out.add(new Config(0, "liquid", WidgetPool.Policy.LIVE, false));
        out.add(new Config(4, "liquid", WidgetPool.Policy.LIVE, false));
        out.add(new Config(8, "liquid", WidgetPool.Policy.LIVE, false));
        out.add(new Config(12, "liquid", WidgetPool.Policy.LIVE, false));
        out.add(new Config(8, "blur", WidgetPool.Policy.LIVE, false));
        out.add(new Config(8, "none", WidgetPool.Policy.LIVE, false));
        out.add(new Config(8, "liquid", WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, false));
        out.add(new Config(8, "liquid", WidgetPool.Policy.SNAPSHOT_ONLY, false));
        out.add(new Config(8, "liquid", WidgetPool.Policy.LIVE, true));
        return out;
    }

    /** The test grid: the Browser, each widget followed by three icons, then the rest of the 64 icons. */
    public static List<GridItem> items(Config config) {
        List<GridItem> items = new ArrayList<GridItem>();
        items.add(GridItem.BROWSER);
        int icon = 0;
        for (int i = 0; i < config.widgets && i < SIZES.size(); i++) {
            items.add(GridItem.widget(APP_ID, "b" + i, SIZES.get(i)));
            for (int k = 0; k < 3 && icon < ICON_COUNT; k++) items.add(GridItem.app(ICON_PREFIX + icon++));
        }
        while (icon < ICON_COUNT) items.add(GridItem.app(ICON_PREFIX + icon++));
        return items;
    }

    /** The test widget {@code b<index>} (the first one CSS-animated in {@code +anim} runs). */
    public static AppManifest.Widget spec(String widget, boolean animatedRun) {
        if (widget == null || !widget.startsWith("b")) return null;
        int index;
        try {
            index = Integer.parseInt(widget.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (index < 0 || index >= SIZES.size()) return null;
        AppManifest.Size size = SIZES.get(index);
        return new AppManifest.Widget(widget, "Metric " + (index + 1), index == 0 && animatedRun ? "anim.html" : "w.html",
                Collections.singletonList(size), size, "/", false);
    }

    public static final String APP_PAGE = "<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
            + "<style>body{font:17px system-ui,sans-serif;margin:0;padding:80px 24px;color:#888}</style><p>A test app of the scroll benchmark.</p>";

    /** The test widget: a label, a number and an SVG sparkline (iOS {@code widgetPage}); {@code animated}: a spinning ring. */
    public static String widgetPage(boolean animated) {
        String ring = animated ? "<div class=ring></div>" : "";
        return "<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
                + "<style>\n"
                + "body{font:600 13px system-ui,sans-serif;padding:14px;box-sizing:border-box;height:100vh;display:flex;flex-direction:column;justify-content:space-between}\n"
                + ".l{color:var(--relay-secondary)} .n{font-size:34px;font-weight:700;letter-spacing:-0.5px} svg{width:100%;height:36%;overflow:visible}\n"
                + ".ring{position:absolute;right:14px;top:14px;width:22px;height:22px;border-radius:50%;border:3px solid var(--relay-accent);border-right-color:transparent;animation:spin 1.1s linear infinite}\n"
                + "@keyframes spin{to{transform:rotate(360deg)}}\n"
                + "</style>\n"
                + "<div class=l id=t></div><div class=n id=n></div>" + ring + "\n"
                + "<svg viewBox=\"0 0 100 30\" preserveAspectRatio=\"none\"><polyline id=p fill=none style=\"stroke:var(--relay-accent);stroke-width:2;vector-effect:non-scaling-stroke\"/></svg>\n"
                + "<script>\n"
                + "const w = relay.widget, k = parseInt(w.id.slice(1)) || 0;\n"
                + "document.getElementById('t').textContent = 'Metric ' + (k + 1) + ' · ' + w.size.toUpperCase();\n"
                + "document.getElementById('n').textContent = (1234 + k * 97).toLocaleString();\n"
                + "const pts = []; for (let i = 0; i <= 24; i++) pts.push((i * 100 / 24).toFixed(1) + ',' + (15 + 11 * Math.sin(i * 0.6 + k)).toFixed(1));\n"
                + "document.getElementById('p').setAttribute('points', pts.join(' '));\n"
                + "</script>\n";
    }

    /** Frame pacing over one run: ticks of the frame clock with each frame's budget. */
    public static final class Pacer {
        private long lastNs = -1;
        private long startNs = -1;
        private long endNs = -1;
        private final List<Double> intervals = new ArrayList<Double>();
        private final List<Double> budgets = new ArrayList<Double>();
        private int dropped;
        private double hitchS;

        /** One frame: its vsync time and the display's frame budget, both in ns. */
        public void tick(long frameTimeNs, long budgetNs) {
            double expected = Math.max(1.0 / 240.0, budgetNs / 1e9);
            if (lastNs >= 0) {
                double dt = (frameTimeNs - lastNs) / 1e9;
                if (dt <= 0) return;
                intervals.add(dt);
                budgets.add(expected);
                if (dt > 1.5 * expected) dropped += Math.max(0, (int) Math.round(dt / expected) - 1);
                hitchS += Math.max(0.0, dt - expected);
            } else {
                startNs = frameTimeNs;
            }
            lastNs = frameTimeNs;
            endNs = frameTimeNs;
        }

        public int frames() {
            return intervals.size();
        }

        static double percentile(List<Double> sorted, double p) {
            if (sorted.isEmpty()) return 0;
            int index = (int) Math.min(sorted.size() - 1, Math.max(0, Math.round((sorted.size() - 1) * p)));
            return sorted.get(index);
        }

        private static double ms(double seconds) {
            return Math.round(seconds * 10000.0) / 10.0;
        }

        public JsonObject summary() {
            double duration = Math.max(0.001, (endNs - startNs) / 1e9);
            List<Double> sorted = new ArrayList<Double>(intervals);
            Collections.sort(sorted);
            List<Double> b = new ArrayList<Double>(budgets);
            Collections.sort(b);
            double p99 = percentile(sorted, 0.99);
            double max = sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
            double hitchRatio = hitchS * 1000.0 / duration;
            JsonObject o = new JsonObject();
            o.addProperty("frames", intervals.size());
            o.addProperty("duration_s", Math.round(duration * 100.0) / 100.0);
            o.addProperty("fps", Math.round(intervals.size() / duration * 10.0) / 10.0);
            o.addProperty("budget_ms", ms(percentile(b, 0.5)));
            JsonObject dt = new JsonObject();
            dt.addProperty("median", ms(percentile(sorted, 0.5)));
            dt.addProperty("p95", ms(percentile(sorted, 0.95)));
            dt.addProperty("p99", ms(p99));
            dt.addProperty("max", ms(max));
            o.add("dt_ms", dt);
            o.addProperty("dropped", dropped);
            o.addProperty("hitch_ms_per_s", Math.round(hitchRatio * 10.0) / 10.0);
            o.addProperty("pass", passes(hitchRatio, p99 * 1000.0, max * 1000.0));
            return o;
        }
    }

    public static boolean passes(double hitchMsPerS, double p99Ms, double maxMs) {
        return hitchMsPerS < PASS_HITCH_MS_PER_S && p99Ms <= PASS_P99_MS && maxMs <= PASS_MAX_MS;
    }

    /** The results card (iOS {@code summaryText}): a table a phone's width fits at 10 sp. */
    public static String summaryText(JsonObject report, String posted) {
        StringBuilder s = new StringBuilder();
        JsonObject device = report.has("device") && report.get("device").isJsonObject() ? report.getAsJsonObject("device") : new JsonObject();
        s.append("Scroll benchmark (").append(str(report, "matrix")).append(")  ").append(str(report, "passed")).append(" pass\n");
        s.append(str(device, "model")).append(" · ").append(str(device, "system")).append(" · ").append(str(device, "max_fps")).append(" Hz · ")
                .append(str(report, "theme")).append(Util.bool(device, "emulator", false) ? " · emulator (indicative only)" : "").append("\n");
        s.append("app ").append(str(device, "app_heap_mb")).append(" MB heap · ").append(str(device, "app_pss_mb")).append(" MB pss\n\n");
        s.append("run              fps  p99  max hitch drp\n");
        JsonElement runs = report.get("runs");
        if (runs != null && runs.isJsonArray()) {
            for (JsonElement e : runs.getAsJsonArray()) {
                JsonObject run = e.getAsJsonObject();
                JsonObject dt = run.has("dt_ms") ? run.getAsJsonObject("dt_ms") : new JsonObject();
                String name = str(run, "name").replace("snapshotWhileScrolling", "snapScroll").replace("snapshotOnly", "snapOnly").replace(" live", "");
                s.append(pad(name, 16))
                        .append(String.format(Locale.ROOT, "%4.0f", dbl(run, "fps")))
                        .append(String.format(Locale.ROOT, "%5.1f", dbl(dt, "p99")))
                        .append(String.format(Locale.ROOT, "%5.1f", dbl(dt, "max")))
                        .append(String.format(Locale.ROOT, "%5.1f", dbl(run, "hitch_ms_per_s")))
                        .append(String.format(Locale.ROOT, "%4d", (int) dbl(run, "dropped")))
                        .append(Util.bool(run, "pass", false) ? " ✓" : " ✗").append("\n");
            }
        }
        s.append("\nPass: hitch < 5 ms/s, p99 ≤ 16.7 ms, max ≤ 33 ms.\n");
        s.append(posted);
        return s.toString();
    }

    private static String pad(String s, int n) {
        StringBuilder b = new StringBuilder(s.length() > n ? s.substring(0, n) : s);
        while (b.length() < n) b.append(' ');
        return b.toString();
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.isJsonPrimitive() ? e.getAsString() : e.toString();
    }

    private static double dbl(JsonObject o, String key) {
        JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsDouble() : 0;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** {@code "7/9"}: the runs that passed. */
    public static String passed(JsonArray runs) {
        int n = 0;
        for (JsonElement e : runs) {
            if (e.isJsonObject() && Util.bool(e.getAsJsonObject(), "pass", false)) n++;
        }
        return n + "/" + runs.size();
    }
}
