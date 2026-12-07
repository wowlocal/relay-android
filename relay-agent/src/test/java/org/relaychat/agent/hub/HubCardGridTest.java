package org.relaychat.agent.hub;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * The Hub's compact cards (inline band and panel): half cards pair in order; a full card takes its own row after the
 * pair that is open when it comes; a half card with no half card after it takes the row alone. In px as the views lay
 * them out.
 */
public class HubCardGridTest {
    private static final String H = HubCardGrid.HALF, F = HubCardGrid.FULL;

    @Test
    public void halfCardsPairAndAnOddLastCardSpans() {
        int[][] f = HubCardGrid.frames(Arrays.asList(H, H, H), 1016, 147, 21);
        assertArrayEquals(new int[]{0, 0, 497, 147}, f[0]);
        assertArrayEquals(new int[]{518, 0, 498, 147}, f[1]);
        assertArrayEquals(new int[]{0, 168, 1016, 147}, f[2]);
        assertEquals(315, HubCardGrid.height(Arrays.asList(H, H, H), 147, 21));
        assertEquals(0, HubCardGrid.frames(Collections.<String>emptyList(), 1016, 147, 21).length);
        assertEquals(0, HubCardGrid.height(Collections.<String>emptyList(), 147, 21));
        assertArrayEquals(new int[]{0, 0, 1016, 147}, HubCardGrid.frames(Collections.singletonList(H), 1016, 147, 21)[0]);
    }

    @Test
    public void aFullCardFollowsTheOpenPair() {
        // half, full, half, half: rows [0, 2], [1], [3] (the waiting half card pairs with the next half card).
        int[][] f = HubCardGrid.frames(Arrays.asList(H, F, H, H), 1016, 147, 21);
        assertArrayEquals(new int[]{0, 0, 497, 147}, f[0]);
        assertArrayEquals(new int[]{0, 168, 1016, 147}, f[1]);
        assertArrayEquals(new int[]{518, 0, 498, 147}, f[2]);
        assertArrayEquals(new int[]{0, 336, 1016, 147}, f[3]); // no half card after it: the row alone
        assertEquals(3, HubCardGrid.rowCount(Arrays.asList(H, F, H, H)));
        assertEquals(3 * 147 + 2 * 21, HubCardGrid.height(Arrays.asList(H, F, H, H), 147, 21));
        // A half card with no half card after it takes its row before the deferred full cards.
        java.util.List<int[]> rows = HubCardGrid.rows(Arrays.asList(H, H, H, F, F));
        assertEquals(4, rows.size());
        assertArrayEquals(new int[]{2}, rows.get(1));
        assertArrayEquals(new int[]{3}, rows.get(2));
        // rows = fulls + ceil(halves / 2)
        assertEquals(2 + 2, HubCardGrid.rowCount(Arrays.asList(H, F, H, F, H)));
    }

    @Test
    public void fitUsesTheSharedRule() {
        // 411 dp Android phone: inline grid 387.4 dp.
        assertEquals(165, HubCardFit.halfText(387.4, false));
        assertEquals(125, HubCardFit.halfText(387.4, true));
        assertEquals(H, HubCardFit.span("78%", 387.4, true));
        assertEquals(F, HubCardFit.span("Посылка прибыла в пункт выдачи", 387.4, false));
        assertEquals("Title", HubCardFit.headline("Title", ""));
        assertEquals("Line", HubCardFit.headline("Title", "Line"));
        assertEquals(0, HubCardFit.units("́️"));
        assertEquals(1400, HubCardFit.units("📦"));
        assertEquals(1000, HubCardFit.units("中"));
    }
}
