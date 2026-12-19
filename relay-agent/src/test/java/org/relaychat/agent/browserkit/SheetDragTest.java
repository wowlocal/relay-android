package org.relaychat.agent.browserkit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * rc-3 BROW-073: the browser sheet's header drags the sheet down at any scroll position, by Telegram's rules for an
 * over-pull of the page (WebViewSwipeContainer).
 */
public class SheetDragTest {
    private static final float SLOP = 8f;

    @Test
    public void aDownwardVerticalMoveIsTheSheetsDrag() {
        assertTrue(SheetDrag.claims(0f, 12f, SLOP));
        assertTrue("Telegram's 1.5 ratio", SheetDrag.claims(15f, 10f, SLOP));
        assertFalse("within the touch slop it is still a tap", SheetDrag.claims(0f, 6f, SLOP));
        assertFalse("upward is not the sheet's", SheetDrag.claims(0f, -40f, SLOP));
    }

    @Test
    public void aSidewaysMoveStaysTheTitlesSwipeBetweenTabs() {
        // UI4-1 claims |dx| ≥ 2|dy|: never both.
        for (float dy = 1f; dy < 200f; dy += 7f) {
            float dx = 2f * dy;
            assertFalse("dx " + dx + " dy " + dy, SheetDrag.claims(dx, dy, SLOP));
            assertFalse(SheetDrag.claims(-dx, dy, SLOP));
        }
    }

    @Test
    public void theSheetFollowsTheFingerAndNeverGoesUp() {
        assertEquals(120f, SheetDrag.offset(120f), 0f);
        assertEquals(0f, SheetDrag.offset(-30f), 0f);
    }

    @Test
    public void aPullPastTheStickyRangeMinimizes() {
        assertEquals(SheetDrag.Release.MINIMIZE, SheetDrag.release(140f, 0f, 150f, 600, false));
        assertEquals(SheetDrag.Release.RESTORE, SheetDrag.release(40f, 0f, 50f, 600, false));
        // Landscape: Telegram's 8 dp sticky range.
        assertEquals(SheetDrag.Release.MINIMIZE, SheetDrag.release(40f, 0f, 50f, 600, true));
    }

    @Test
    public void aFlingDownMinimizesAndAFlingUpPutsItBack() {
        assertEquals(SheetDrag.Release.MINIMIZE, SheetDrag.release(30f, 900f, 60f, 300, false));
        assertEquals(SheetDrag.Release.RESTORE, SheetDrag.release(150f, -900f, 220f, 600, false));
    }

    @Test
    public void aQuickTwitchDoesNotMinimize() {
        // Telegram: shorter than 250 ms and 200 dp is not a deliberate pull.
        assertEquals(SheetDrag.Release.RESTORE, SheetDrag.release(90f, 900f, 100f, 120, false));
        assertEquals(SheetDrag.Release.RESTORE, SheetDrag.release(90f, 0f, 100f, 120, false));
        assertEquals(SheetDrag.Release.MINIMIZE, SheetDrag.release(210f, 0f, 220f, 120, false));
    }
}
