package org.relaychat.agent.hub;

/**
 * The Hub's compact card grid (2026-12-07, one presentation for the inline band and the panel): two columns of cards
 * of one height, an odd last card spanning the row, every widget size alike. Pure; px in, frames out.
 */
public final class HubCardGrid {
    private HubCardGrid() {
    }

    /** {x, y, w, h} per card in a {@code width} wide grid, rows {@code cardPx} high and {@code gapPx} apart. */
    public static int[][] frames(int count, int width, int cardPx, int gapPx) {
        int[][] out = new int[Math.max(0, count)][];
        int half = (width - gapPx) / 2;
        for (int i = 0; i < out.length; i++) {
            int row = i / 2, col = i % 2;
            boolean full = i == count - 1 && count % 2 == 1;
            int x = col * (half + gapPx);
            out[i] = new int[]{x, row * (cardPx + gapPx), full ? width : (col == 1 ? width - x : half), cardPx};
        }
        return out;
    }

    /** The grid's height: its rows and the gaps between them (0 without cards). */
    public static int height(int count, int cardPx, int gapPx) {
        int rows = (Math.max(0, count) + 1) / 2;
        return rows == 0 ? 0 : rows * cardPx + (rows - 1) * gapPx;
    }
}
