package org.relaychat.agent.links;

/**
 * When a link a bot put in a widget may open (docs/relay-inline-widgets.md §9, "Only from a tap"; iOS
 * {@code RelayLinkTapRule}): the person tapped that widget a moment ago, and the widget is on screen. Then it opens at
 * once, with no question; else nothing opens and the reason goes to the app's log. Fed the touches Android delivered to
 * the widget's view, never what the page says. Thread-safe: the touches come on the UI thread, a widget's call may not.
 */
public final class LinkTapRule {
    /** How long after the finger lifted a tap may still open its link (a page may fetch first); iOS has the same. */
    public static final long WINDOW_MS = 2_000;
    /** A finger that moved further than this (dp) scrolled or dragged: no tap. */
    public static final float SLOP_DP = 10f;
    /** A finger held this long is a hold (the tile's menu), not a tap; iOS has the same. */
    public static final long HOLD_MS = 400;

    public enum Verdict {
        OPEN("open", "opened"),
        /** No tap on the widget, or an earlier link already used it (one tap opens one link). */
        NO_TAP("no_tap", "no tap behind it: a widget's link opens only when the person taps the widget, one link per tap"),
        LATE_TAP("late_tap", "too long after the tap: call openLink within " + WINDOW_MS / 1000 + " s of it"),
        OFF_SCREEN("off_screen", "the widget is not on screen");

        public final String code;
        /** For the app's log, which the bot reads. */
        public final String reason;

        Verdict(String code, String reason) {
            this.code = code;
            this.reason = reason;
        }
    }

    private final float slopPx;
    private boolean down;
    private float downX, downY;
    private long downAt;
    private boolean tapped;
    private long tapAt;

    public LinkTapRule(float density) {
        slopPx = SLOP_DP * density;
    }

    /** The first finger went down ({@code now}: any monotonic clock, the same for {@link #up} and {@link #take}). */
    public synchronized void down(float x, float y, long now) {
        down = true;
        downAt = now;
        downX = x;
        downY = y;
    }

    public synchronized void move(float x, float y) {
        if (down && Math.hypot(x - downX, y - downY) > slopPx) down = false;
    }

    /** The last finger lifted. */
    public synchronized void up(float x, float y, long now) {
        move(x, y);
        if (down && now - downAt < HOLD_MS) {
            tapped = true;
            tapAt = now;
        }
        down = false;
    }

    /** A second finger, or the touch was taken away (a scroll above): no tap. */
    public synchronized void cancel() {
        down = false;
    }

    /** The widget asks to open a link: the answer uses the tap up, whatever it is. */
    public synchronized Verdict take(long now, boolean onScreen) {
        boolean had = tapped;
        tapped = false;
        if (!onScreen) return Verdict.OFF_SCREEN;
        if (!had) return Verdict.NO_TAP;
        return now - tapAt <= WINDOW_MS ? Verdict.OPEN : Verdict.LATE_TAP;
    }
}
