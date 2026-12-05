package org.telegram.relay.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppTileView;
import org.relaychat.agent.android.apps.WidgetHost;
import org.relaychat.agent.android.apps.WidgetTheme;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;
import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubWidget;
import org.relaychat.agent.hub.WidgetRelevance;
import org.relaychat.agent.relevance.RelevanceAccount;
import org.relaychat.agent.relevance.RelevanceWith;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.relay.hub.RelayHub;
import org.telegram.relay.hub.RelayHubTileView;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * {@code relevance_snapshot} (relevance SPEC.md §8, design P5): the Apps grid or the Hub panel composed in memory as it
 * would be at {@code at} and drawn offscreen at this device's width. Only the asking bot's tiles are drawn (its widgets
 * with their verdict at {@code at} as {@code relay.widget.relevance}, its icons, its Hub tiles with any replaced data);
 * every other tile is a grey placeholder of its size, with no name or content. Nothing is written or shown.
 */
final class RelayRelevanceSnapshot {
    private static final float PAD = 16f;

    private RelayRelevanceSnapshot() {
    }

    static AgentHost.Snapshot render(RelayApps apps, JsonObject args, long timeoutMs) {
        long started = SystemClock.elapsedRealtime();
        RelevanceAccount.Snapshot plan;
        try {
            plan = apps.relevance.snapshotCommand(args, apps.relevanceSurfaces());
        } catch (RelevanceWith.BadArgs e) {
            return AgentHost.Snapshot.refused("bad_args", e.getMessage());
        } catch (RuntimeException e) {
            return AgentHost.Snapshot.refused("render_failed", "compose: " + e);
        }
        Bitmap image;
        try {
            image = plan.surface.equals("apps") ? drawApps(apps, plan, timeoutMs) : drawHub(apps, plan);
        } catch (Throwable t) {
            return AgentHost.Snapshot.refused("render_failed", "draw: " + t);
        }
        if (image == null) return AgentHost.Snapshot.refused("render_failed", "no picture (Relay could not draw on the main thread)");
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        image.compress(Bitmap.CompressFormat.PNG, 100, png);
        int w = image.getWidth(), h = image.getHeight();
        image.recycle();
        plan.report.addProperty("total_ms", SystemClock.elapsedRealtime() - started);
        return new AgentHost.Snapshot(png.toByteArray(), w, h, plan.report);
    }

    // ---------- shared ----------

    private static DisplayMetrics metrics() {
        return ApplicationLoader.applicationContext.getResources().getDisplayMetrics();
    }

    /** Pixels per dp in the picture: the screen's, at most 3. */
    private static float scale() {
        return Math.min(3f, metrics().density);
    }

    private static float widthDp() {
        DisplayMetrics dm = metrics();
        return dm.widthPixels / dm.density;
    }

    private static int background(boolean dark) {
        return dark ? 0xFF000000 : 0xFFF2F2F7;
    }

    private static int placeholder(boolean dark) {
        return dark ? 0xFF3A3A3C : 0xFFD1D1D6;
    }

    private static void roundRect(Canvas c, RectF r, float radius, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        c.drawRoundRect(r, radius, radius, p);
    }

    private static void bitmapInto(Canvas c, Bitmap b, RectF r, float radius) {
        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);
        c.save();
        c.clipPath(clip);
        c.drawBitmap(b, null, r, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        c.restore();
    }

    /** A view measured to {@code w × h} px and drawn at {@code (x, y)}. Main thread. */
    private static void viewInto(Canvas c, View v, float x, float y, int w, int h) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, w, h);
        c.save();
        c.translate(x, y);
        v.draw(c);
        c.restore();
    }

    // ---------- the Apps grid ----------

    private static Bitmap drawApps(final RelayApps apps, final RelevanceAccount.Snapshot plan, long timeoutMs) {
        final float s = scale();
        final float viewDp = widthDp();
        final GridPacker.Metrics m = new GridPacker.Metrics(Math.max(320f, viewDp) - GridPacker.Metrics.GUTTER * 2f);
        final List<GridItem> items = new ArrayList<GridItem>();
        int front = 0;
        for (int i = 0; i < plan.draw.size(); i++) {
            items.add(plan.draw.get(i).item);
            if (plan.draw.get(i).promoted) front = i + 1;
        }
        final List<GridPacker.Placement> placements = GridPacker.pack(items, m.columns, front);
        int rows = 0;
        for (GridPacker.Placement p : placements) rows = Math.max(rows, p.row + p.rows);
        // The bot's widgets first, off the main thread: each a fresh offscreen page with its verdict at `at`.
        final Map<Integer, Bitmap> shots = new HashMap<Integer, Bitmap>();
        WidgetTheme theme = apps.snapshotTheme(plan.dark);
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        for (int i = 0; i < plan.draw.size(); i++) {
            RelevanceAccount.DrawTile d = plan.draw.get(i);
            if (!d.mine || d.item.type != GridItem.Type.WIDGET || d.verdict == null) continue;
            AppManifest.Widget spec = null;
            for (AppManifest.Widget w : apps.sync.layout().widgets(d.item.app)) if (w.id.equals(d.item.widget)) spec = w;
            long left = end - SystemClock.elapsedRealtime();
            if (spec == null || left < 500) continue;
            WidgetHost.Shot shot = apps.widgets.snapshotWidget(d.item.app, spec, d.item.size, theme, Math.min(5_000, left),
                    RelevanceAccount.pageRelevance(d.verdict, true));
            if (shot.image != null) shots.put(i, shot.image);
        }
        final int width = Math.round(viewDp * s);
        final int height = Math.round((PAD * 2 + rows * (GridPacker.Metrics.ICON_ROW_HEIGHT + GridPacker.Metrics.ROW_GAP)) * s);
        final long now = apps.relevance.clock.wallMs();
        return RelayMain.call(new Callable<Bitmap>() {
            @Override
            public Bitmap call() {
                Bitmap out = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                c.drawColor(background(plan.dark));
                Context ctx = ApplicationLoader.applicationContext;
                float density = ctx.getResources().getDisplayMetrics().density;
                int text = plan.dark ? 0xFFFFFFFF : 0xFF000000;
                for (int i = 0; i < plan.draw.size() && i < placements.size(); i++) {
                    RelevanceAccount.DrawTile d = plan.draw.get(i);
                    float[] f = m.frame(placements.get(i), viewDp);
                    RectF slot = new RectF(f[0] * s, (f[1] + PAD) * s, (f[0] + f[2]) * s, (f[1] + PAD + f[3]) * s);
                    if (d.item.type == GridItem.Type.WIDGET) {
                        float radius = GridPacker.Metrics.cornerRadius(d.item.size) * s;
                        Bitmap b = shots.get(i);
                        if (b != null) bitmapInto(c, b, slot, radius);
                        else roundRect(c, slot, radius, placeholder(plan.dark)); // another's, or not rendered
                        continue;
                    }
                    AppSummary app = d.mine && d.item.app != null ? apps.sync.app(d.item.app) : null;
                    if (app != null) {
                        // The app's own tile view, drawn at the picture's scale.
                        AppTileView v = new AppTileView(ctx, d.item);
                        v.configure(app, null, text, 0xFF8E8E93, now);
                        c.save();
                        c.scale(s / density, s / density);
                        viewInto(c, v, slot.left * density / s, slot.top * density / s, Math.round(slot.width() * density / s),
                                Math.round(slot.height() * density / s));
                        c.restore();
                        continue;
                    }
                    float icon = GridPacker.Metrics.ICON_SIZE * s;
                    float left = slot.centerX() - icon / 2f;
                    roundRect(c, new RectF(left, slot.top, left + icon, slot.top + icon), 14f * s, placeholder(plan.dark));
                    float bar = icon * 0.8f;
                    roundRect(c, new RectF(slot.centerX() - bar / 2f, slot.top + icon + 10f * s, slot.centerX() + bar / 2f, slot.top + icon + 18f * s),
                            4f * s, placeholder(plan.dark));
                }
                return out;
            }
        }, null, 5_000);
    }

    // ---------- the Hub panel ----------

    private static Bitmap drawHub(final RelayApps apps, final RelevanceAccount.Snapshot plan) {
        final RelayHub hub = RelayHub.of(apps.account);
        final Map<String, HubWidget> byKey = new HashMap<String, HubWidget>();
        if (hub != null) {
            for (HubWidget w : hub.store.widgets()) {
                String key = "hub:" + w.bot + "." + w.slug;
                HubWidget shown = w;
                if (plan.with.replacesHub(w.bot + "." + w.slug)) {
                    JsonElement data = plan.with.hubData(w.bot + "." + w.slug, w.data);
                    shown = w.withData(data, w.fields, w.dataRev, w.htmlRev, plan.at);
                }
                byKey.put(key, shown);
            }
        }
        final float s = scale();
        final float viewDp = widthDp();
        // The panel's frames (RelayHubPanel.layoutFrames): S half the width, M and L the whole width, one tile height.
        float width = viewDp - PAD * 2, gap = 10f, h = RelayHubTileView.HEIGHT_DP, half = (width - gap) / 2f;
        final List<float[]> frames = new ArrayList<float[]>();
        float x = 0, y = 0;
        boolean rowOpen = false;
        for (RelevanceAccount.DrawTile d : plan.draw) {
            boolean wide = !"s".equals(d.size);
            if (wide) {
                if (rowOpen) {
                    y += h + gap;
                    rowOpen = false;
                }
                frames.add(new float[]{0, y, width, h});
                y += h + gap;
                x = 0;
            } else if (!rowOpen) {
                frames.add(new float[]{0, y, half, h});
                rowOpen = true;
                x = half + gap;
            } else {
                frames.add(new float[]{x, y, width - x, h});
                rowOpen = false;
                y += h + gap;
                x = 0;
            }
        }
        if (rowOpen) y += h + gap;
        final float contentHeight = Math.max(0, y - (plan.draw.isEmpty() ? 0 : gap));
        final int px = Math.round(viewDp * s), py = Math.round((contentHeight + PAD * 2) * s);
        return RelayMain.call(new Callable<Bitmap>() {
            @Override
            public Bitmap call() {
                Bitmap out = Bitmap.createBitmap(Math.max(1, px), Math.max(1, py), Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                c.drawColor(background(plan.dark));
                Context ctx = ApplicationLoader.applicationContext;
                float density = ctx.getResources().getDisplayMetrics().density;
                for (int i = 0; i < plan.draw.size(); i++) {
                    RelevanceAccount.DrawTile d = plan.draw.get(i);
                    float[] f = frames.get(i);
                    RectF r = new RectF((PAD + f[0]) * s, (PAD + f[1]) * s, (PAD + f[0] + f[2]) * s, (PAD + f[1] + f[3]) * s);
                    HubWidget w = d.mine ? byKey.get(d.key) : null;
                    HubLayout.Tile tile = null;
                    if (w != null && hub != null) {
                        List<HubWidget> one = new ArrayList<HubWidget>();
                        one.add(w);
                        List<HubLayout.Tile> tiles = hub.store.layout().arrange(one, plan.at, WidgetRelevance.DEFAULT);
                        if (!tiles.isEmpty()) tile = tiles.get(0);
                    }
                    if (tile == null) {
                        roundRect(c, r, 20f * s, placeholder(plan.dark));
                        continue;
                    }
                    RelayHubTileView v = new RelayHubTileView(ctx, apps.account);
                    v.bind(tile);
                    c.save();
                    c.scale(s / density, s / density);
                    viewInto(c, v, r.left * density / s, r.top * density / s, Math.round(r.width() * density / s), Math.round(r.height() * density / s));
                    c.restore();
                }
                return out;
            }
        }, null, 5_000);
    }
}
