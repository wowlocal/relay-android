package org.relaychat.agent.apps;

import java.util.ArrayList;
import java.util.List;

/**
 * The Apps tab's geometry and packing (iOS {@code RelayAppsGridMetrics} and {@code RelayAppsGridPacker},
 * {@code RelayAppsGrid.swift}): a deterministic first-fit over an occupancy grid, row by row, in the items' order. S starts
 * at an even column, M and L at a multiple of 4 (column 0 on a phone), icons fill any free cell, so "S + four icons"
 * packs into a 4×2 block as on iOS. Frames are in grid units; {@link Metrics} turns them into dp.
 */
public final class GridPacker {
    private GridPacker() {
    }

    /** Where one item goes, in grid cells. */
    public static final class Placement {
        public final int column;
        public final int row;
        public final int columns;
        public final int rows;

        public Placement(int column, int row, int columns, int rows) {
            this.column = column;
            this.row = row;
            this.columns = columns;
            this.rows = rows;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Placement)) return false;
            Placement p = (Placement) other;
            return p.column == column && p.row == row && p.columns == columns && p.rows == rows;
        }

        @Override
        public int hashCode() {
            return ((column * 31 + row) * 31 + columns) * 31 + rows;
        }

        @Override
        public String toString() {
            return "(" + column + "," + row + " " + columns + "x" + rows + ")";
        }
    }

    public static List<Placement> pack(List<GridItem> items, int columns) {
        return pack(items, columns, 0);
    }

    /** {@link #pack(int[][], int, int)} over grid items. */
    public static List<Placement> pack(List<GridItem> items, int columns, int front) {
        int[][] spans = new int[items.size()][];
        for (int i = 0; i < items.size(); i++) {
            spans[i] = new int[]{items.get(i).columns(), items.get(i).rows()};
        }
        return pack(spans, columns, front);
    }

    /** {@code spans[i] = {columns, rows}}. */
    public static List<Placement> pack(int[][] spans, int columns) {
        return pack(spans, columns, 0);
    }

    /**
     * {@code front}: the leading items (relevance design §2.5: the Browser, a leading run of pinned tiles and the
     * promoted tiles). An item after the front is never placed in a row above the top row of the front's highest widget
     * (or of its last tile when it has no widget), so no icon is back-filled above a promoted M on the first rows; from
     * that row on first-fit back-fills as iOS does, so the cells beside the Browser and a promoted S fill up. 0: plain
     * first-fit.
     */
    public static List<Placement> pack(int[][] spans, int columns, int front) {
        List<boolean[]> occupied = new ArrayList<boolean[]>();
        List<Placement> result = new ArrayList<Placement>();
        int floorRow = -1;
        for (int i = 0; i < spans.length; i++) {
            int[] span = spans[i];
            if (i == front && front > 0 && !result.isEmpty()) {
                floorRow = result.get(result.size() - 1).row;
                for (int k = 0; k < result.size(); k++) {
                    Placement p = result.get(k);
                    if (p.columns > 1 || p.rows > 1) floorRow = Math.min(floorRow, p.row);
                }
            }
            int w = Math.min(span[0], columns);
            int h = Math.max(1, span[1]);
            // Where a tile of this width may start.
            int step = w >= 4 ? 4 : (w >= 2 ? 2 : 1);
            Placement placed = null;
            for (int row = 0; placed == null; row++) {
                for (int column = 0; column + w <= columns; column += step) {
                    if (row < floorRow) continue;
                    if (free(occupied, columns, column, row, w, h)) {
                        placed = new Placement(column, row, w, h);
                        break;
                    }
                }
            }
            while (occupied.size() < placed.row + h) occupied.add(new boolean[columns]);
            for (int r = placed.row; r < placed.row + h; r++) {
                for (int c = placed.column; c < placed.column + w; c++) occupied.get(r)[c] = true;
            }
            result.add(placed);
        }
        return result;
    }

    /**
     * The rows of {@code placements} in runs that no item spans out of ({@code {firstRow, lastRow}}, top to bottom).
     */
    public static List<int[]> bandsOf(List<Placement> placements) {
        List<int[]> out = new ArrayList<int[]>();
        int rows = 0;
        for (Placement p : placements) rows = Math.max(rows, p.row + p.rows);
        int start = 0;
        while (start < rows) {
            int end = start;
            boolean grew = true;
            while (grew) {
                grew = false;
                for (Placement p : placements) {
                    int last = p.row + p.rows - 1;
                    if (p.row <= end && last > end) {
                        end = last;
                        grew = true;
                    }
                }
            }
            out.add(new int[]{start, end});
            start = end + 1;
        }
        return out;
    }

    private static boolean free(List<boolean[]> occupied, int columns, int column, int row, int w, int h) {
        if (column + w > columns) {
            return false;
        }
        for (int r = row; r < row + h; r++) {
            if (r >= occupied.size()) continue;
            for (int c = column; c < column + w; c++) {
                if (occupied.get(r)[c]) return false;
            }
        }
        return true;
    }

    /** The grid's geometry in dp (design: 4 columns, 20 dp gutters; S/M/L map onto the grid exactly). */
    public static final class Metrics {
        public static final float GUTTER = 20f;
        public static final float ICON_SIZE = 60f;
        public static final float ICON_ROW_HEIGHT = 97f;
        public static final float ROW_GAP = 16f;
        /** The widest a block of four columns gets (the tablet dashboard grid, iOS {@code maxBlockWidth}). */
        public static final float MAX_BLOCK_WIDTH = 600f;

        /** The grid's width (at most {@code blocks × 600} plus gutters), its columns and one column's width, in dp. */
        public final float width;
        public final int columns;
        public final float columnWidth;

        /**
         * {@code width}: the content width (the view's width less the side insets). As iOS {@code RelayAppsGridMetrics}:
         * blocks of 4 columns side by side, one phone grid each, so S/M/L keep their shape: 4 columns under 700 dp, 8 to
         * 1060, 12 to 1420, then 16; each block at most 600 dp wide, the grid centred ({@link #frame}).
         */
        public Metrics(float width) {
            int blocks = blocks(width);
            this.width = Math.min(width, blocks * MAX_BLOCK_WIDTH + (blocks - 1) * GUTTER);
            this.columns = blocks * 4;
            this.columnWidth = (float) (Math.floor((this.width - GUTTER * (columns - 1)) / columns * 2.0) / 2.0);
        }

        /**
         * Blocks of four columns for a content width: 1 below 700 dp, then one more per 360 dp, at most 4. A floor keeps
         * a column at least an icon wide (never reached from 700 dp: 8 columns there are 70 dp).
         */
        public static int blocks(float width) {
            if (width < 700f) return 1;
            int b = Math.max(2, Math.min(4, (int) Math.floor((width + GUTTER) / 360f)));
            while (b > 1 && (width - GUTTER * (b * 4 - 1)) / (b * 4) < ICON_SIZE) b--;
            return b;
        }

        public float spanWidth(int columns) {
            return columnWidth * columns + GUTTER * (columns - 1);
        }

        public float rowsHeight(int rows) {
            return ICON_ROW_HEIGHT * rows + ROW_GAP * (rows - 1);
        }

        /** {x, y, width, height} of a placement, with the grid centred in {@code viewWidth}. */
        public float[] frame(Placement p, float viewWidth) {
            float left = (float) Math.floor((viewWidth - spanWidth(columns)) / 2.0);
            return new float[]{left + p.column * (columnWidth + GUTTER), p.row * (ICON_ROW_HEIGHT + ROW_GAP),
                    spanWidth(p.columns), rowsHeight(p.rows)};
        }

        /**
         * The widget unit: an S widget's side (2 columns and their gutter: 171 dp on a 362 dp grid). Widgets have the
         * home screen's proportions (owner, 2026-12-06: "when we removed widget names we made widgets grow in height"):
         * S square, M two S and a gutter wide by one S high, L two S and a gap each way.
         */
        public float unit() {
            return spanWidth(2);
        }

        /**
         * A widget's glass {width, height} (no name under it, docs relay-apps-layout.md): S unit × unit (171 × 171 on a
         * 362 dp grid), M 4 columns × unit (362 × 171), L 4 columns × (2 units + a row gap) (362 × 358). The packing's
         * rows are sized to fit (a {@link Layout}): a row of widgets only is as tall as they are, a row with icons keeps
         * the icons' name lines.
         */
        public float[] glassSize(AppManifest.Size size) {
            float u = unit();
            float h = size.rows >= 4 ? 2 * u + ROW_GAP : u;
            return new float[]{spanWidth(size.columns), h};
        }

        public static float cornerRadius(AppManifest.Size size) {
            return size == AppManifest.Size.S ? 22f : 24f;
        }
    }

    /**
     * The rows' heights for a packing (dp): a row holding an icon is an icon row ({@link Metrics#ICON_ROW_HEIGHT}: the
     * icon and its name); a widget spanning rows needs its glass's height across them, so a row of widgets only is as
     * tall as the widgets (no name line to leave room for), and a widget beside icons sits at the top of their taller
     * rows. Rows are {@link Metrics#ROW_GAP} apart, with one more gap under the last (the grid's own bottom gap).
     */
    public static final class Layout {
        public final Metrics metrics;
        public final List<Placement> placements;
        private final boolean[] widget;
        private final float[] rowTop;
        private final float[] rowHeight;
        /** The grid's height in dp (all rows and their gaps, one under the last). */
        public final float height;

        private Layout(Metrics metrics, List<Placement> placements, boolean[] widget, float[] rowTop, float[] rowHeight, float height) {
            this.metrics = metrics;
            this.placements = placements;
            this.widget = widget;
            this.rowTop = rowTop;
            this.rowHeight = rowHeight;
            this.height = height;
        }

        /** {@code sizes[i]}: item i's widget size, or null for an icon (an app, the Browser). */
        public static Layout of(Metrics metrics, List<Placement> placements, AppManifest.Size[] sizes) {
            int rows = 0;
            for (Placement p : placements) rows = Math.max(rows, p.row + p.rows);
            float[] h = new float[rows];
            boolean[] widget = new boolean[placements.size()];
            for (int i = 0; i < placements.size(); i++) {
                Placement p = placements.get(i);
                widget[i] = i < sizes.length && sizes[i] != null;
                if (!widget[i]) {
                    for (int r = p.row; r < p.row + p.rows; r++) h[r] = Math.max(h[r], Metrics.ICON_ROW_HEIGHT);
                }
            }
            // Widgets by their row span (S and M before L), then top to bottom: each gets its glass's height across its
            // rows, the shortfall shared by its rows that nothing sized yet (else by all of them).
            Integer[] order = new Integer[placements.size()];
            for (int i = 0; i < order.length; i++) order[i] = i;
            final List<Placement> ps = placements;
            java.util.Arrays.sort(order, new java.util.Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    Placement pa = ps.get(a), pb = ps.get(b);
                    if (pa.rows != pb.rows) return pa.rows - pb.rows;
                    if (pa.row != pb.row) return pa.row - pb.row;
                    return a - b;
                }
            });
            for (int i : order) {
                if (!widget[i]) continue;
                Placement p = placements.get(i);
                float need = metrics.glassSize(sizes[i])[1];
                float have = Metrics.ROW_GAP * (p.rows - 1);
                int empty = 0;
                for (int r = p.row; r < p.row + p.rows; r++) {
                    have += h[r];
                    if (h[r] == 0f) empty++;
                }
                if (have >= need) continue;
                float add = (need - have) / (empty > 0 ? empty : p.rows);
                for (int r = p.row; r < p.row + p.rows; r++) {
                    if (empty == 0 || h[r] == 0f) h[r] += add;
                }
            }
            float[] top = new float[rows];
            float y = 0;
            for (int r = 0; r < rows; r++) {
                if (h[r] <= 0f) h[r] = Metrics.ICON_ROW_HEIGHT;
                top[r] = y;
                y += h[r] + Metrics.ROW_GAP;
            }
            return new Layout(metrics, placements, widget, top, h, y);
        }

        public static Layout of(Metrics metrics, List<GridItem> items, int front) {
            List<Placement> placements = pack(items, metrics.columns, front);
            AppManifest.Size[] sizes = new AppManifest.Size[items.size()];
            for (int i = 0; i < items.size(); i++) {
                GridItem it = items.get(i);
                sizes[i] = it.type == GridItem.Type.WIDGET ? it.size : null;
            }
            return of(metrics, placements, sizes);
        }

        public int rows() {
            return rowHeight.length;
        }

        /** The rows and the gaps between them, without the one under the last (the shared fixture's content_height). */
        public float contentHeight() {
            return rowHeight.length == 0 ? 0f : height - Metrics.ROW_GAP;
        }

        /**
         * The rows in runs that no item spans out of ({@code {firstRow, lastRow}}, top to bottom): each run can be shown
         * as one strip of its own (the Apps drawer's widget rows), an L widget's two rows always in the same one.
         */
        public List<int[]> bands() {
            return bandsOf(placements);
        }

        /**
         * How many leading {@link #bands()} make the Apps drawer's Top (shared rule, 2026-12-07): whole bands from the
         * first until they hold at least {@code atLeast} items (at least one band; 0 without items). The rest is More.
         */
        public int leadingBands(int atLeast) {
            List<int[]> bands = bands();
            int count = 0, items = 0;
            for (int[] band : bands) {
                count++;
                for (Placement p : placements) if (p.row >= band[0] && p.row <= band[1]) items++;
                if (items >= atLeast) break;
            }
            return count;
        }

        /** The height of rows {@code first}..{@code last} and the gaps between them (dp). */
        public float bandHeight(int first, int last) {
            return rowTop[last] + rowHeight[last] - rowTop[first];
        }

        public float rowTop(int row) {
            return rowTop[row];
        }

        public float rowHeight(int row) {
            return rowHeight[row];
        }

        /** Item {@code i}'s slot {x, y, width, height} (its rows and columns), the grid centred in {@code viewWidth}. */
        public float[] slot(int i, float viewWidth) {
            Placement p = placements.get(i);
            float left = (float) Math.floor((viewWidth - metrics.spanWidth(metrics.columns)) / 2.0);
            float bottom = rowTop[p.row + p.rows - 1] + rowHeight[p.row + p.rows - 1];
            return new float[]{left + p.column * (metrics.columnWidth + Metrics.GUTTER), rowTop[p.row],
                    metrics.spanWidth(p.columns), bottom - rowTop[p.row]};
        }

        /**
         * What item {@code i} draws: a widget's glass at the top of its slot (its own proportions, never stretched to a
         * taller slot); an icon's whole slot.
         */
        public float[] frame(int i, float viewWidth, AppManifest.Size size) {
            float[] f = slot(i, viewWidth);
            if (!widget[i] || size == null) return f;
            float[] g = metrics.glassSize(size);
            return new float[]{f[0], f[1], g[0], g[1]};
        }
    }
}
