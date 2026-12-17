package org.relaychat.agent.browserkit;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The swipe on the browser's address bar (docs/relay-browser-ui-v4.md, UI4-1); the same cases as iOS TabStripTests. */
public class TabStripTest {
    @Test
    public void newTabsGoToTheEndAndSwitchingNeverReorders() {
        TabStrip strip = new TabStrip();
        strip.sync(Arrays.asList("a"));
        strip.sync(Arrays.asList("b", "a"));
        strip.sync(Arrays.asList("a", "c", "b"));
        assertEquals(Arrays.asList("a", "b", "c"), strip.order());
        strip.sync(Arrays.asList("c", "b", "a"));
        assertEquals(Arrays.asList("a", "b", "c"), strip.order());
    }

    @Test
    public void aClosedTabLeavesItsPlace() {
        TabStrip strip = new TabStrip();
        strip.sync(Arrays.asList("a", "b", "c"));
        strip.sync(Arrays.asList("a", "c"));
        assertEquals("c", strip.neighbor("a", TabStrip.Direction.NEXT, false, false));
    }

    @Test
    public void neighbors() {
        TabStrip strip = new TabStrip();
        strip.sync(Arrays.asList("a", "b", "c"));
        assertEquals("a", strip.neighbor("b", TabStrip.Direction.PREVIOUS, false, false));
        assertEquals("c", strip.neighbor("b", TabStrip.Direction.NEXT, false, false));
        assertNull(strip.neighbor("a", TabStrip.Direction.PREVIOUS, false, true));
        assertNull(strip.neighbor("c", TabStrip.Direction.NEXT, false, false));
        assertEquals(TabStrip.NEW_TAB, strip.neighbor("c", TabStrip.Direction.NEXT, false, true));
        assertNull(strip.neighbor("c", TabStrip.Direction.NEXT, true, true));
        assertNull(strip.neighbor("agent", TabStrip.Direction.NEXT, false, true));
    }

    @Test
    public void orderedPutsUnknownIdsLast() {
        TabStrip strip = new TabStrip();
        strip.sync(Arrays.asList("a", "b", "c"));
        assertEquals(Arrays.asList("a", "b", "c", "x", "y"), strip.ordered(Arrays.asList("c", "x", "a", "y", "b")));
    }

    @Test
    public void commitNeedsAThirdOrAFlick() {
        float w = 1080f;
        assertNull(TabStrip.commits(-200f, -100f, w));
        assertEquals(TabStrip.Direction.NEXT, TabStrip.commits(-400f, 0f, w));
        assertEquals(TabStrip.Direction.PREVIOUS, TabStrip.commits(400f, 0f, w));
        assertEquals(TabStrip.Direction.NEXT, TabStrip.commits(-20f, -800f, w));
        assertNull(TabStrip.commits(-500f, 900f, w));
        assertNull(TabStrip.commits(-5f, -900f, w));
    }

    @Test
    public void rubberBand() {
        assertEquals(80f, TabStrip.offset(80f, true, 1080f), 0.001f);
        float banded = TabStrip.offset(80f, false, 1080f);
        assertTrue(banded > 0 && banded < 80f);
    }
}
