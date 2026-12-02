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
        int[][] spans = new int[items.size()][];
        for (int i = 0; i < items.size(); i++) {
            spans[i] = new int[]{items.get(i).columns(), items.get(i).rows()};
        }
        return pack(spans, columns);
    }

    /** {@code spans[i] = {columns, rows}}. */
    public static List<Placement> pack(int[][] spans, int columns) {
        List<boolean[]> occupied = new ArrayList<boolean[]>();
        List<Placement> result = new ArrayList<Placement>();
        for (int[] span : spans) {
            int w = Math.min(span[0], columns);
            int h = Math.max(1, span[1]);
            // Where a tile of this width may start.
            int step = w >= 4 ? 4 : (w >= 2 ? 2 : 1);
            Placement placed = null;
            for (int row = 0; placed == null; row++) {
                for (int column = 0; column + w <= columns; column += step) {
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
        public static final float LABEL_HEIGHT = 22f;
        /** Content wider than this gets 8 columns: two phone grids side by side, so S/M/L keep their shape. */
        public static final float WIDE = 700f;

        public final float width;
        public final int columns;
        public final float columnWidth;

        /** {@code width}: the content width (the view's width less the side insets). */
        public Metrics(float width) {
            this.width = width;
            this.columns = width > WIDE ? 8 : 4;
            this.columnWidth = (float) (Math.floor((width - GUTTER * (columns - 1)) / columns * 2.0) / 2.0);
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

        /** A widget's glass {width, height}: S square (2c+g), M as wide as the grid and as tall as S, L square at full width. */
        public float[] glassSize(AppManifest.Size size) {
            float small = spanWidth(2);
            switch (size) {
                case S:
                    return new float[]{small, small};
                case M:
                    return new float[]{spanWidth(4), small};
                default:
                    return new float[]{spanWidth(4), small * 2f + GUTTER};
            }
        }

        public static float cornerRadius(AppManifest.Size size) {
            return size == AppManifest.Size.S ? 22f : 24f;
        }
    }
}
