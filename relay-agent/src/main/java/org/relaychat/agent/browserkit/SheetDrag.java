package org.relaychat.agent.browserkit;

/**
 * rc-3 BROW-073: the browser sheet comes down by its header at any scroll position, as Telegram's browser and mini-app
 * sheets do. Telegram Android pulls the sheet down only by over-pulling a page that is at its top
 * ({@code WebViewSwipeContainer}); a page scrolled down (by the person or by the agent) only scrolls, and its header
 * ({@code WebActionBar}) takes no drag at all. The header's drag uses the same rules as that over-pull, in dp:
 * Telegram's thresholds, so a drag from the header and an over-pull of the page end alike.
 */
public final class SheetDrag {
    private SheetDrag() {
    }

    /** Telegram's swipe: vertical when |dy| · 1.5 ≥ |dx| (WebViewSwipeContainer.onScroll). */
    public static final float VERTICAL_RATIO = 1.5f;
    /** A fling down this fast (dp/s) minimizes (WebViewSwipeContainer.onFling: dp(650)). */
    public static final float FLING_DP_S = 650f;
    /** A fling up this fast (dp/s) puts the sheet back (onFling: -700). */
    public static final float FLING_BACK_DP_S = 700f;
    /** A gesture minimizes only when it lasted this long or went this far (onFling / dispatchTouchEvent). */
    public static final long MIN_TIME_MS = 250;
    public static final float MIN_DISTANCE_DP = 200f;
    /** Pulled at least this far, a release minimizes (Telegram's sticky range: 64 dp, 8 dp in landscape). */
    public static final float STICKY_DP = 64f;
    public static final float STICKY_LANDSCAPE_DP = 8f;

    public enum Release { MINIMIZE, RESTORE }

    /**
     * Whether a move of ({@code dx}, {@code dy}) dp from the header's touch-down is the sheet's drag: downward, past the
     * touch slop and vertical by Telegram's rule. A sideways move stays the title's (tabs, UI4-1) and the buttons'.
     */
    public static boolean claims(float dx, float dy, float slop) {
        return dy >= slop && dy * VERTICAL_RATIO >= Math.abs(dx);
    }

    /** How far down the sheet is drawn for a finger {@code dy} dp below where the drag was claimed: 1:1, never up. */
    public static float offset(float dy) {
        return Math.max(0f, dy);
    }

    /**
     * The end of the header's drag: the sheet {@code pulled} dp down, the finger's velocity {@code velocity} dp/s
     * (positive down), {@code distance} dp from the touch-down, {@code elapsedMs} since it. Telegram's rules for an
     * over-pull of the page: a fast fling down minimizes, a fling up puts it back; else a sheet pulled past the sticky
     * range minimizes when the gesture lasted or travelled long enough.
     */
    public static Release release(float pulled, float velocity, float distance, long elapsedMs, boolean landscape) {
        final boolean deliberate = elapsedMs > MIN_TIME_MS || distance > MIN_DISTANCE_DP;
        if (velocity >= FLING_DP_S && deliberate && pulled > 0f) return Release.MINIMIZE;
        if (velocity <= -FLING_BACK_DP_S) return Release.RESTORE;
        final float sticky = landscape ? STICKY_LANDSCAPE_DP : STICKY_DP;
        return pulled > sticky && deliberate ? Release.MINIMIZE : Release.RESTORE;
    }
}
