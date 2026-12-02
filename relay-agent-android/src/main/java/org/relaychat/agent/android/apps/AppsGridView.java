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

    public AppsGridView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setClipChildren(false);
        setClipToPadding(false);
    }

    /** The tiles, each with its item, in order. */
    public void setTiles(List<GridItem> items, List<View> views) {
        removeAllViews();
        this.items.clear();
        this.items.addAll(items);
        tiles.clear();
        tiles.addAll(views);
        for (View v : views) addView(v);
        requestLayout();
    }

    public List<View> tiles() {
        return new ArrayList<View>(tiles);
    }

    public int columns() {
        return metrics != null ? metrics.columns : 4;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        float widthDp = width / density;
        metrics = new GridPacker.Metrics(Math.max(320f, widthDp) - GridPacker.Metrics.GUTTER * 2f);
        placements = GridPacker.pack(items, metrics.columns);
        int rows = 0;
        for (GridPacker.Placement p : placements) rows = Math.max(rows, p.row + p.rows);
        for (int i = 0; i < tiles.size() && i < placements.size(); i++) {
            float[] f = metrics.frame(placements.get(i), widthDp);
            tiles.get(i).measure(MeasureSpec.makeMeasureSpec(Math.round(f[2] * density), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(Math.round(f[3] * density), MeasureSpec.EXACTLY));
        }
        float height = rows == 0 ? 0 : rows * (GridPacker.Metrics.ICON_ROW_HEIGHT + GridPacker.Metrics.ROW_GAP);
        setMeasuredDimension(width, Math.round(height * density) + getPaddingTop() + getPaddingBottom());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        float widthDp = (r - l) / density;
        for (int i = 0; i < tiles.size() && i < placements.size(); i++) {
            float[] f = metrics.frame(placements.get(i), widthDp);
            int x = Math.round(f[0] * density);
            int y = Math.round(f[1] * density) + getPaddingTop();
            View v = tiles.get(i);
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }
}
