package org.relaychat.agent.links;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.relaychat.agent.links.LinkTapRule.Verdict;

/** When a widget's link may open (docs/relay-inline-widgets.md §9). iOS's LinkTapTests has the same cases. */
public class LinkTapRuleTest {
    private final LinkTapRule rule = new LinkTapRule(2f);

    private void tap(long at) {
        rule.down(50, 50, at - 100);
        rule.up(52, 51, at);
    }

    @Test
    public void aTapOpensOneLink() {
        tap(1000);
        assertEquals(Verdict.OPEN, rule.take(1100, true));
        assertEquals(Verdict.NO_TAP, rule.take(1200, true));
        tap(2000);
        assertEquals(Verdict.OPEN, rule.take(2000, true));
    }

    @Test
    public void nothingOpensWithoutATap() {
        assertEquals(Verdict.NO_TAP, rule.take(5000, true));
        rule.down(10, 10, 4900);
        assertEquals("the finger is still down", Verdict.NO_TAP, rule.take(5000, true));
    }

    @Test
    public void aShortFetchBetweenTheTapAndTheLink() {
        tap(1000);
        assertEquals(Verdict.OPEN, rule.take(1000 + LinkTapRule.WINDOW_MS, true));
        tap(9000);
        assertEquals(Verdict.LATE_TAP, rule.take(9001 + LinkTapRule.WINDOW_MS, true));
        assertEquals(Verdict.NO_TAP, rule.take(9002, true));
        assertEquals(2000, LinkTapRule.WINDOW_MS);
    }

    @Test
    public void aScrollASecondFingerOrATakenTouchIsNoTap() {
        rule.down(50, 50, 900);
        rule.move(50, 75); // 12.5 dp
        rule.up(50, 50, 1000);
        assertEquals(Verdict.NO_TAP, rule.take(1001, true));
        rule.down(50, 50, 1900);
        rule.cancel();
        rule.up(50, 50, 2000);
        assertEquals(Verdict.NO_TAP, rule.take(2001, true));
    }

    @Test
    public void aHoldIsNoTap() {
        rule.down(50, 50, 1000);
        rule.up(50, 50, 1000 + LinkTapRule.HOLD_MS);
        assertEquals("the tile's menu came up", Verdict.NO_TAP, rule.take(1500, true));
    }

    @Test
    public void aWidgetOffScreenOpensNothingAndLosesItsTap() {
        tap(1000);
        assertEquals(Verdict.OFF_SCREEN, rule.take(1001, false));
        assertEquals(Verdict.NO_TAP, rule.take(1002, true));
    }
}
