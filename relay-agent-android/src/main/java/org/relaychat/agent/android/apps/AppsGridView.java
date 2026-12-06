package org.relaychat.agent.android.apps;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;

import java.util.ArrayList;
import java.util.List;

/**
 * The Apps tab's grid (iOS {@code RelayAppsGridView}): its tiles in the layout's order, placed by {@link GridPacker}
 * (4 columns, 8 when the content is wider than 700 dp; 20 dp gutters, 97 dp icon rows). Widgets (phase 7) take their
 * S / M / L spans in the same packing, so they slot in without changing the order of the icons.
 */
public final class AppsGridView extends ViewGroup {
    private final float density;
    private final List<View> tiles = new ArrayList<View>();
    private final List<GridItem> items = new ArrayList<GridItem>();
    private List<GridPacker.Placement> placements = new ArrayList<GridPacker.Placement>();
    private GridPacker.Metrics metrics;
    private GridPacker.Layout layout;

    public AppsGridView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setClipChildren(false);
        setClipToPadding(false);
    }

    /** The tiles, each with its item, in order. */
    public void setTiles(List<GridItem> items, List<View> views) {
        // Views kept across rebuilds stay attached (a widget's web view in its tile must not leave the window).
        for (View old : tiles) {
            if (!views.contains(old)) removeView(old);
        }
        this.items.clear();
        this.items.addAll(items);
        tiles.clear();
        tiles.addAll(views);
        for (View v : views) {
            if (v.getParent() == this) continue;
            if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
            addView(v);
        }
        requestLayout();
    }

    /** The leading items nothing may be packed ahead of (the Browser, leading pins, promoted tiles); 0: none. */
    private int front;

    public void setFront(int front) {
        if (this.front == front) return;
        this.front = front;
        requestLayout();
    }

    public List<View> tiles() {
        return new ArrayList<View>(tiles);
    }

    public int columns() {
        return metrics != null ? metrics.columns : 4;
    }

    public List<GridItem> items() {
        return new ArrayList<GridItem>(items);
    }

    public int indexOf(GridItem item) {
        return items.indexOf(item);
    }

    /** The metrics for a view of {@code widthPx} (the tab's grid before it is measured, the agent's sizes). */
    public static GridPacker.Metrics metricsFor(int widthPx, float density) {
        return new GridPacker.Metrics(Math.max(320f, widthPx / density) - GridPacker.Metrics.GUTTER * 2f);
    }

    public GridPacker.Metrics metrics() {
        return metrics != null ? metrics : metricsFor(getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels, density);
    }

    /** A widget's glass size in px at {@code size} on this grid. */
    public int[] glassSizePx(org.relaychat.agent.apps.AppManifest.Size size) {
        float[] g = metrics().glassSize(size);
        return new int[]{Math.round(g[0] * density), Math.round(g[1] * density)};
    }

    /** The slot of item {@code index} in this view's coordinates (px), or null. */
    public android.graphics.Rect slotFrame(int index) {
        if (layout == null || index < 0 || index >= placements.size()) return null;
        float[] f = layout.slot(index, getWidth() / density);
        int x = Math.round(f[0] * density);
        int y = Math.round(f[1] * density) + getPaddingTop();
        return new android.graphics.Rect(x, y, x + Math.round(f[2] * density), y + Math.round(f[3] * density));
    }

    /** What the morph flies of item {@code index}: a widget's glass (top-centred in its slot), an icon's 60 dp icon. */
    public android.graphics.Rect morphFrame(int index) {
        android.graphics.Rect slot = slotFrame(index);
        if (slot == null) return null;
        GridItem item = items.get(index);
        if (item.type == GridItem.Type.WIDGET) {
            int[] g = glassSizePx(item.size);
            int left = slot.left + (int) Math.floor((slot.width() - g[0]) / 2.0);
            return new android.graphics.Rect(left, slot.top, left + g[0], slot.top + g[1]);
        }
        int icon = Math.round(GridPacker.Metrics.ICON_SIZE * density);
        int left = slot.left + (slot.width() - icon) / 2;
        return new android.graphics.Rect(left, slot.top, left + icon, slot.top + icon);
    }

    /** A tile's frame (dp): a widget's glass at its slot's top, an icon's slot. */
    private float[] frameOf(int i, float widthDp) {
        GridItem item = i < items.size() ? items.get(i) : null;
        return layout.frame(i, widthDp, item != null && item.type == GridItem.Type.WIDGET ? item.size : null);
    }

    /** The grid's rows (dp) for the debug state: tops and heights. */
    public GridPacker.Layout layout() {
        return layout;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        float widthDp = width / density;
        metrics = new GridPacker.Metrics(Math.max(320f, widthDp) - GridPacker.Metrics.GUTTER * 2f);
        // Rows sized to what they hold (the home screen's proportions: a widget is never taller than its glass).
        layout = GridPacker.Layout.of(metrics, items, front);
        placements = layout.placements;
        for (int i = 0; i < tiles.size() && i < placements.size(); i++) {
            float[] f = frameOf(i, widthDp);
            tiles.get(i).measure(MeasureSpec.makeMeasureSpec(Math.round(f[2] * density), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(Math.round(f[3] * density), MeasureSpec.EXACTLY));
        }
        float height = placements.isEmpty() ? 0 : layout.height;
        setMeasuredDimension(width, Math.round(height * density) + getPaddingTop() + getPaddingBottom());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        float widthDp = (r - l) / density;
        for (int i = 0; i < tiles.size() && i < placements.size(); i++) {
            float[] f = frameOf(i, widthDp);
            int x = Math.round(f[0] * density);
            int y = Math.round(f[1] * density) + getPaddingTop();
            View v = tiles.get(i);
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }
}
