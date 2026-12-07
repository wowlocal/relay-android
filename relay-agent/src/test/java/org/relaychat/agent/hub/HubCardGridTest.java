package org.relaychat.agent.hub;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/** The Hub's compact cards (inline band and panel): two columns, one height, an odd last card the full width. */
public class HubCardGridTest {
    @Test
    public void twoColumnsAndAnOddLastCardSpans() {
        int[][] f = HubCardGrid.frames(3, 1016, 147, 21);
        assertArrayEquals(new int[]{0, 0, 497, 147}, f[0]);
        assertArrayEquals(new int[]{518, 0, 498, 147}, f[1]);
        assertArrayEquals(new int[]{0, 168, 1016, 147}, f[2]);
        assertEquals(315, HubCardGrid.height(3, 147, 21));
        assertEquals(0, HubCardGrid.frames(0, 1016, 147, 21).length);
        assertEquals(0, HubCardGrid.height(0, 147, 21));
        // One card: the full width.
        assertArrayEquals(new int[]{0, 0, 1016, 147}, HubCardGrid.frames(1, 1016, 147, 21)[0]);
        // Even: two per row, no spanning.
        int[][] g = HubCardGrid.frames(4, 1016, 147, 21);
        assertEquals(497, g[2][2]);
        assertEquals(168, g[3][1]);
    }
}
