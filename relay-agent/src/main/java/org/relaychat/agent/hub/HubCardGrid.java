package org.relaychat.agent.hub;

import java.util.ArrayList;
import java.util.List;

/**
 * The Hub's compact card grid (one presentation for the inline band and the panel; option B, owner 2026-12-07): cards
 * of one height in rows. A {@link #FULL} card (its headline does not fit half a row: {@link HubCardFit}) takes its own
 * row. Half cards pair in order; a full card that comes while a half card waits for its partner is placed after that
 * pair (so the waiting half card pairs with the next half card instead of standing alone); a half card with no half card
 * after it takes the row alone (never a lone tile at the left). Nothing else is reordered. The same rule as iOS and
 * card_vectors.py's {@code rows} and {@code frames}. Pure; any unit (dp for the vectors, px on screen).
 */
public final class HubCardGrid {
    public static final String HALF = "half";
    public static final String FULL = "full";

    private HubCardGrid() {
    }

    /** The rows, top to bottom, as the cards' indexes: {i} alone, or {i, j} a pair (left, right). */
    public static List<int[]> rows(List<String> spans) {
        List<int[]> out = new ArrayList<int[]>();
        int n = spans != null ? spans.size() : 0;
        int pending = -1;
        List<Integer> deferred = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            if (FULL.equals(spans.get(i))) {
                if (pending < 0) out.add(new int[]{i});
                else deferred.add(i);
            } else if (pending < 0) {
                pending = i;
            } else {
                out.add(new int[]{pending, i});
                for (int f : deferred) out.add(new int[]{f});
                pending = -1;
                deferred.clear();
            }
        }
        if (pending >= 0) out.add(new int[]{pending});
        for (int f : deferred) out.add(new int[]{f});
        return out;
    }

    /**
     * {x, y, w, h} per card (in the cards' order) from the grid's origin in a {@code grid} wide grid, rows {@code card}
     * high and {@code gap} apart: a pair is [0, half] and [half + gap, floor(grid) − half − gap] with half =
     * floor((grid − gap) / 2); a row alone is [0, floor(grid)].
     */
    public static int[][] frames(List<String> spans, double grid, int card, int gap) {
        int n = spans != null ? spans.size() : 0;
        int[][] out = new int[n][];
        int g = (int) Math.floor(grid);
        int half = (int) Math.floor((grid - gap) / 2);
        int y = 0;
        for (int[] row : rows(spans)) {
            if (row.length == 2) {
                out[row[0]] = new int[]{0, y, half, card};
                out[row[1]] = new int[]{half + gap, y, g - half - gap, card};
            } else {
                out[row[0]] = new int[]{0, y, g, card};
            }
            y += card + gap;
        }
        return out;
    }

    /** The shared dp metrics: 56 high, 8 apart. */
    public static int[][] frames(List<String> spans, double gridDp) {
        return frames(spans, gridDp, HubCardFit.CARD, HubCardFit.GAP);
    }

    /** The grid's height: its rows and the gaps between them (0 without cards). */
    public static int height(List<String> spans, int card, int gap) {
        int rows = rowCount(spans);
        return rows == 0 ? 0 : rows * card + (rows - 1) * gap;
    }

    public static int height(List<String> spans) {
        return height(spans, HubCardFit.CARD, HubCardFit.GAP);
    }

    /** The number of rows the spans make. */
    public static int rowCount(List<String> spans) {
        return rows(spans).size();
    }
}
