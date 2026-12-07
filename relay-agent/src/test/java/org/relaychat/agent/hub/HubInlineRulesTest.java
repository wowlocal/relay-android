package org.relaychat.agent.hub;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The chat list's inline Hub: when it shows, how the list stays put when it changes height, its height as it leaves. */
public class HubInlineRulesTest {
    @Test
    public void shownOnlyInHubModeLaidOutAndWithoutSearch() {
        assertTrue(HubInlineRules.shown(true, true, false, 0f, false));
        // Hub mode but not laid out yet (the show animation): not shown (no full-open flash).
        assertFalse(HubInlineRules.shown(true, false, false, 0f, false));
        // Search open, or fully opening: not shown (it would steal the search results' taps).
        assertFalse(HubInlineRules.shown(true, true, true, 0f, false));
        assertFalse(HubInlineRules.shown(true, true, false, 1f, false));
        assertTrue(HubInlineRules.shown(true, true, false, 0.5f, false));
        assertFalse(HubInlineRules.shown(false, true, false, 0f, false));
        assertFalse(HubInlineRules.shown(true, true, false, 0f, true));
    }

    @Test
    public void aResizeKeepsTheContentWhereItIs() {
        int search = 136;
        // Open: it grows in place.
        assertEquals(0f, HubInlineRules.scrollAfterResize(0f, 189, 357, 357 + search), 0f);
        // Hidden: stays hidden at the new height.
        assertEquals(-357f, HubInlineRules.scrollAfterResize(-189f, 189, 357, 357 + search), 0f);
        // Scrolled down (search hidden too): the search field does not pop in.
        assertEquals(-(357f + search), HubInlineRules.scrollAfterResize(-(189f + search), 189, 357, 357 + search), 0f);
        // Shrinking while hidden.
        assertEquals(-189f, HubInlineRules.scrollAfterResize(-357f, 357, 189, 189 + search), 0f);
        // Never past the maximum.
        assertEquals(-(189f + search), HubInlineRules.scrollAfterResize(-(357f + search) - 50, 357, 189, 189 + search), 0f);
    }

    @Test
    public void theLastHeightStaysWhileItLeaves() {
        assertEquals(72, HubInlineRules.exitHeightDp(true, false, 72, 136));
        assertEquals(136, HubInlineRules.exitHeightDp(false, true, 0, 136));
        assertEquals(0, HubInlineRules.exitHeightDp(false, false, 0, 136));
        assertEquals(1, HubInlineRules.exitHeightDp(true, false, 0, 136));
    }
}
