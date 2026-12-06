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
         * A widget's glass {width, height}: its whole slot, with no name under it (docs relay-apps-layout.md): S 2 columns
         * × 2 rows (171 × 210 on a 362 dp grid), M 4 × 2 (362 × 210), L 4 × 4 (362 × 436). The rows stay the icons' rows,
         * so widgets and icons still pack together ("S + four icons").
         */
        public float[] glassSize(AppManifest.Size size) {
            return new float[]{spanWidth(size.columns), rowsHeight(size.rows)};
        }

        public static float cornerRadius(AppManifest.Size size) {
            return size == AppManifest.Size.S ? 22f : 24f;
        }
    }
}
