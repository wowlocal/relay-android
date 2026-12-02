package org.relaychat.agent.android.apps;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.OverScroller;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.ScrollBench;
import org.relaychat.agent.apps.WidgetPool;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * The DEBUG scroll benchmark (docs/relay-agent-browser.md "Scroll benchmark"; iOS {@code RelayScrollBenchmark}): touch
 * and hold the Apps title (or {@code apps do=scrollbench}). It swaps the tab's grid for a test grid (a local app with up
 * to 12 widgets S/M/L and 64 icons, never synced) and, per configuration of the matrix ({@link ScrollBench#configs}):
 * tears the pages down, waits for the tiles on screen to settle, makes a warm pass down the grid (half a screen per step,
 * 0.7 s each), then flings it by itself, 5 × down and up at 4000 dp/s with {@link OverScroller}'s normal deceleration,
 * turning under 120 dp/s or at an end, driven by the same {@link Choreographer} frame callback that measures it (dt
 * between vsyncs against the display's frame budget, {@link ScrollBench.Pacer}); {@code Window.addOnFrameMetricsAvailableListener}
 * adds the frames' own durations. The real grid comes back, the results show on screen and the JSON is posted
 * ({@code POST /v2/debug/bench}). Main thread.
 */
public final class ScrollBenchmark {
    /** The tab, as the benchmark drives it. */
    public interface Grid {
        /** The test grid ({@code items}) with a glass, or the real grid back ({@code null}). */
        void benchApply(List<GridItem> items, String glass, boolean animated);

        ScrollView scrollView();

        /** The widget window, from the scroll view's position now. */
        void benchWindowUpdate();

        /** Where the HUD and the results card go (the tab's content view). */
        ViewGroup overlay();

        Activity activity();

        String themeName();
    }

    /** Posts the report; the outcome ("posted to the server (id)" or "not posted: …"). Called off the main thread. */
    public interface Poster {
        String post(byte[] json);
    }

    /** The last run (the debug remote's {@code apps do=bench-state}). */
    public static volatile JsonObject status = idle();

    private static JsonObject idle() {
        JsonObject o = new JsonObject();
        o.addProperty("state", "idle");
        return o;
    }

    private final Grid grid;
    private final WidgetHost host;
    private final Poster poster;
    private final String matrix;
    private final List<ScrollBench.Config> configs;
    private final JsonArray results = new JsonArray();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float density;
    private boolean cancelled;
    private TextView hud;
    private View card;
    private long started;
    private Runnable onFinish;
    private WidgetPool.Policy savedPolicy;
    private static volatile boolean running;

    public ScrollBenchmark(Grid grid, WidgetHost host, Poster poster, String matrix) {
        this.grid = grid;
        this.host = host;
        this.poster = poster;
        this.matrix = matrix;
        this.configs = ScrollBench.configs(matrix);
        this.density = grid.activity().getResources().getDisplayMetrics().density;
    }

    public static boolean isRunning() {
        return running;
    }

    public void setOnFinish(Runnable r) {
        onFinish = r;
    }

    public void cancel() {
        cancelled = true;
        if (hud != null) hud.setText("Cancelling…");
    }

    public void start() {
        running = true;
        JsonObject s = new JsonObject();
        s.addProperty("state", "running");
        s.addProperty("matrix", matrix);
        s.addProperty("runs", configs.size());
        s.addProperty("done", 0);
        status = s;
        started = System.currentTimeMillis();
        savedPolicy = host.policy();
        showHud();
        runConfig(0);
    }

    private void showHud() {
        hud = new TextView(grid.activity());
        hud.setTextColor(0xFFFFFFFF);
        hud.setTypeface(Typeface.MONOSPACE);
        hud.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hud.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xB8000000);
        bg.setCornerRadius(14 * density);
        hud.setBackground(bg);
        hud.setPadding(dp(10), dp(6), dp(10), dp(6));
        hud.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancel();
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.min(grid.overlay().getWidth() - dp(32), dp(360)), dp(52), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(80);
        grid.overlay().addView(hud, lp);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private void runConfig(final int index) {
        if (index >= configs.size() || cancelled) {
            finish();
            return;
        }
        final ScrollBench.Config config = configs.get(index);
        hud.setText("Scroll benchmark " + (index + 1) + "/" + configs.size() + " · " + config.name() + "\nKeep still · tap to cancel");
        host.tearDownAll();
        host.setPolicy(config.policy);
        grid.benchApply(ScrollBench.items(config), config.glass, config.animated);
        final long settleStart = SystemClock.elapsedRealtime();
        // Settle: the tiles on screen show their widget (at most 6 s), and at least a second.
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                int[] s = host.displayedSettled();
                long ms = SystemClock.elapsedRealtime() - settleStart;
                if (!cancelled && ms < 6000 && !(s[0] == s[1] && ms > 1000)) {
                    main.postDelayed(this, 100);
                    return;
                }
                warmPass(new Runnable() {
                    @Override
                    public void run() {
                        main.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                final int[] settled = host.displayedSettled();
                                fling("smoke".equals(matrix) ? 2 : 5, new Fling.Done() {
                                    @Override
                                    public void done(JsonObject result) {
                                        result.add("config", config.toJson());
                                        result.addProperty("name", config.name());
                                        result.addProperty("settle_ms", SystemClock.elapsedRealtime() - settleStart);
                                        result.addProperty("tiles_settled", settled[1] + "/" + settled[0]);
                                        result.addProperty("app_heap_mb", heapMb());
                                        results.add(result);
                                        JsonObject s = status.deepCopy();
                                        s.addProperty("done", index + 1);
                                        status = s;
                                        runConfig(index + 1);
                                    }
                                });
                            }
                        }, 1000);
                    }
                });
            }
        }, 100);
    }

    /** Down the grid half a screen at a time, 0.7 s a step, so every configuration is measured in its steady state. */
    private void warmPass(final Runnable done) {
        final ScrollView sv = grid.scrollView();
        final int max = maxScroll(sv);
        final int step = Math.max(1, sv.getHeight() / 2);
        main.post(new Runnable() {
            int y = 0;

            @Override
            public void run() {
                if (cancelled || y >= max) {
                    sv.scrollTo(0, 0);
                    grid.benchWindowUpdate();
                    done.run();
                    return;
                }
                y = Math.min(max, y + step);
                sv.scrollTo(0, y);
                grid.benchWindowUpdate();
                main.postDelayed(this, 700);
            }
        });
    }

    static int maxScroll(ScrollView sv) {
        View child = sv.getChildCount() > 0 ? sv.getChildAt(0) : null;
        int content = child != null ? child.getHeight() : 0;
        return Math.max(0, content + sv.getPaddingTop() + sv.getPaddingBottom() - sv.getHeight());
    }

    /** One run of flings, measured by the frame callback that drives it. */
    private static final class Fling implements Choreographer.FrameCallback {
        interface Done {
            void done(JsonObject result);
        }

        final ScrollView sv;
        final OverScroller scroller;
        final ScrollBench.Pacer pacer = new ScrollBench.Pacer();
        final int max;
        final float velocity;
        final float turnBelow;
        final long budgetNs;
        final int cycles;
        final WidgetHost host;
        final Grid grid;
        final Done done;
        final ScrollBenchmark owner;
        int flings;
        int dir = 1;
        int maxLive, maxPages;
        final List<Double> frameMs = Collections.synchronizedList(new ArrayList<Double>());
        Window.OnFrameMetricsAvailableListener metrics;

        Fling(ScrollBenchmark owner, int cycles, Done done) {
            this.owner = owner;
            this.grid = owner.grid;
            this.host = owner.host;
            this.sv = grid.scrollView();
            this.scroller = new OverScroller(sv.getContext());
            this.max = maxScroll(sv);
            this.velocity = 4000 * owner.density;
            this.turnBelow = 120 * owner.density;
            float refresh = grid.activity().getWindowManager().getDefaultDisplay().getRefreshRate();
            this.budgetNs = (long) (1e9 / (refresh > 1 ? refresh : 60));
            this.cycles = cycles;
            this.done = done;
        }

        void start() {
            sv.scrollTo(0, 0);
            host.scrollingChanged(true);
            if (Build.VERSION.SDK_INT >= 24) {
                metrics = new Window.OnFrameMetricsAvailableListener() {
                    @Override
                    public void onFrameMetricsAvailable(Window window, FrameMetrics fm, int dropCount) {
                        frameMs.add(fm.getMetric(FrameMetrics.TOTAL_DURATION) / 1e6);
                    }
                };
                grid.activity().getWindow().addOnFrameMetricsAvailableListener(metrics, new Handler(Looper.getMainLooper()));
            }
            scroller.fling(0, 0, 0, Math.round(velocity), 0, 0, 0, max);
            Choreographer.getInstance().postFrameCallback(this);
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            pacer.tick(frameTimeNanos, budgetNs);
            scroller.computeScrollOffset();
            int y = Math.max(0, Math.min(max, scroller.getCurrY()));
            sv.scrollTo(0, y);
            int[] counts = host.displayedSettled();
            maxLive = Math.max(maxLive, counts[2]);
            maxPages = Math.max(maxPages, counts[3]);
            boolean turn = scroller.isFinished() || scroller.getCurrVelocity() < turnBelow || (dir > 0 && y >= max) || (dir < 0 && y <= 0);
            if (turn && pacer.frames() > 2) {
                flings++;
                dir = y >= max / 2 ? -1 : 1;
                scroller.forceFinished(true);
                scroller.fling(0, y, 0, Math.round(dir * velocity), 0, 0, 0, max);
            }
            if (flings >= cycles * 2 || owner.cancelled || max == 0 && pacer.frames() > 120) {
                end();
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }

        void end() {
            if (metrics != null && Build.VERSION.SDK_INT >= 24) {
                try {
                    grid.activity().getWindow().removeOnFrameMetricsAvailableListener(metrics);
                } catch (RuntimeException ignore) {
                }
            }
            host.scrollingChanged(false);
            JsonObject out = pacer.summary();
            out.addProperty("max_live_widgets", maxLive);
            out.addProperty("max_widget_pages", maxPages);
            out.addProperty("scroll_range_dp", Math.round(max / owner.density));
            List<Double> fm;
            synchronized (frameMs) {
                fm = new ArrayList<Double>(frameMs);
            }
            Collections.sort(fm);
            JsonObject f = new JsonObject();
            f.addProperty("frames", fm.size());
            f.addProperty("p50", fm.isEmpty() ? 0 : Math.round(fm.get(fm.size() / 2) * 10) / 10.0);
            f.addProperty("p99", fm.isEmpty() ? 0 : Math.round(fm.get(Math.min(fm.size() - 1, (int) Math.round((fm.size() - 1) * 0.99))) * 10) / 10.0);
            f.addProperty("max", fm.isEmpty() ? 0 : Math.round(fm.get(fm.size() - 1) * 10) / 10.0);
            int janky = 0;
            for (double d : fm) if (d > budgetNs / 1e6) janky++;
            f.addProperty("over_budget", janky);
            out.add("frame_metrics_ms", f);
            done.done(out);
        }
    }

    private void fling(int cycles, Fling.Done done) {
        new Fling(this, cycles, done).start();
    }

    private static int heapMb() {
        Runtime r = Runtime.getRuntime();
        return (int) ((r.totalMemory() - r.freeMemory()) / (1024 * 1024));
    }

    private JsonObject report() {
        JsonObject o = new JsonObject();
        o.addProperty("v", 1);
        o.addProperty("kind", "apps_scroll");
        o.addProperty("platform", "android");
        o.addProperty("run_id", UUID.randomUUID().toString());
        o.addProperty("matrix", matrix);
        o.addProperty("started_at", started);
        o.addProperty("duration_s", (System.currentTimeMillis() - started) / 1000);
        o.addProperty("cancelled", cancelled);
        JsonObject d = new JsonObject();
        d.addProperty("model", Build.MODEL);
        d.addProperty("system", "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        boolean emulator = Build.FINGERPRINT.contains("generic") || Build.PRODUCT.contains("sdk") || Build.HARDWARE.contains("ranchu");
        d.addProperty("emulator", emulator);
        d.addProperty("max_fps", Math.round(grid.activity().getWindowManager().getDefaultDisplay().getRefreshRate()));
        android.util.DisplayMetrics dm = grid.activity().getResources().getDisplayMetrics();
        JsonArray screen = new JsonArray();
        screen.add(Math.round(dm.widthPixels / dm.density));
        screen.add(Math.round(dm.heightPixels / dm.density));
        d.add("screen", screen);
        d.addProperty("density", dm.density);
        d.addProperty("app_heap_mb", heapMb());
        d.addProperty("app_pss_mb", Debug.getPss() / 1024);
        o.add("device", d);
        o.addProperty("theme", grid.themeName());
        o.addProperty("method", "in-app Choreographer frame callback (vsync dt against the display's frame budget) + Window FrameMetrics; "
                + "5 × down and up flings at 4000 dp/s with OverScroller's deceleration, set by the same frame callback; widgets: a local test app "
                + "(number, label, SVG sparkline; +anim: one CSS-animated); an emulator's numbers are only indicative");
        o.addProperty("passed", ScrollBench.passed(results));
        o.add("runs", results);
        return o;
    }

    private void finish() {
        host.tearDownAll();
        host.setPolicy(savedPolicy != null ? savedPolicy : WidgetPool.Policy.LIVE);
        grid.benchApply(null, null, false);
        if (hud != null && hud.getParent() instanceof ViewGroup) ((ViewGroup) hud.getParent()).removeView(hud);
        final JsonObject report = report();
        JsonObject s = new JsonObject();
        s.addProperty("state", cancelled ? "cancelled" : "posting");
        s.add("report", report);
        status = s;
        final byte[] body = Util.toBytes(report);
        new Thread(new Runnable() {
            @Override
            public void run() {
                String posted;
                try {
                    posted = poster != null ? poster.post(body) : "not posted: no server";
                } catch (RuntimeException e) {
                    posted = "not posted: " + e;
                }
                final String p = posted;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        JsonObject s = new JsonObject();
                        s.addProperty("state", cancelled ? "cancelled" : "done");
                        s.add("report", report);
                        s.addProperty("posted", p);
                        status = s;
                        running = false;
                        showResults(report, p);
                        if (onFinish != null) onFinish.run();
                    }
                });
            }
        }, "relay-bench-post").start();
    }

    private void showResults(JsonObject report, String posted) {
        android.content.Context c = grid.activity();
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        boolean dark = "dark".equals(grid.themeName());
        bg.setColor(dark ? 0xF71C1C1E : 0xF7FFFFFF);
        bg.setCornerRadius(20 * density);
        box.setBackground(bg);
        box.setElevation(12 * density);
        box.setPadding(dp(12), dp(12), dp(12), dp(8));
        TextView text = new TextView(c);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10);
        text.setTextColor(dark ? 0xFFFFFFFF : 0xFF000000);
        text.setText(ScrollBench.summaryText(report, posted));
        text.setContentDescription("relay-bench-results-text");
        ScrollView scroll = new ScrollView(c);
        scroll.addView(text);
        box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        Button close = new Button(c);
        close.setText("Close");
        close.setContentDescription("relay-bench-close");
        box.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.leftMargin = lp.rightMargin = dp(12);
        lp.topMargin = dp(60);
        lp.bottomMargin = dp(90);
        final ViewGroup parent = grid.overlay();
        card = box;
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                parent.removeView(card);
                card = null;
            }
        });
        parent.addView(box, lp);
    }

    /** Removes the results card (debug remote {@code bench-close}, as its Close button); true when one was shown. */
    public static boolean closeResults(ViewGroup overlay) {
        for (int i = 0; i < overlay.getChildCount(); i++) {
            View v = overlay.getChildAt(i);
            if (v instanceof LinearLayout) {
                TextView t = find((ViewGroup) v);
                if (t != null && "relay-bench-results-text".contentEquals(t.getContentDescription() != null ? t.getContentDescription() : "")) {
                    overlay.removeView(v);
                    return true;
                }
            }
        }
        return false;
    }

    /** The results card on screen (debug: its text), or null. */
    public static String shownResults(ViewGroup overlay) {
        for (int i = 0; i < overlay.getChildCount(); i++) {
            View v = overlay.getChildAt(i);
            if (v instanceof LinearLayout) {
                TextView t = find((ViewGroup) v);
                if (t != null && "relay-bench-results-text".contentEquals(t.getContentDescription() != null ? t.getContentDescription() : "")) {
                    return t.getText().toString();
                }
            }
        }
        return null;
    }

    private static TextView find(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v instanceof TextView && !(v instanceof Button)) return (TextView) v;
            if (v instanceof ViewGroup) {
                TextView t = find((ViewGroup) v);
                if (t != null) return t;
            }
        }
        return null;
    }
}
