package org.relaychat.agent.apps;

/**
 * The expanded card's geometry and curves (docs relay-apps-layout.md; iOS {@code RelayAppCardGeometry}, after the
 * owner's HybridGlassDemo "rich" rect). Pure functions, in dp (or any one unit), unit-tested.
 *
 * <p>Rest rect: as wide as the grid's content (at most 560, centred), its bottom 12 above the bottom bar (or the
 * keyboard), its top at least 12 below the top bar, its height the app's {@code card_height} or 72% of the space between
 * the bars, clamped to that space.
 */
public final class CardGeometry {
    private CardGeometry() {
    }

    public static final float MARGIN = 12f;
    public static final float MAX_WIDTH = 560f;
    public static final float CORNER_RADIUS = 28f;
    /** From this width (a tablet) the card is centred, at most {@link #CENTRED_MAX_WIDTH} × {@link #CENTRED_MAX_HEIGHT}. */
    public static final float CENTRED_FROM = 700f;
    public static final float CENTRED_MAX_WIDTH = 640f;
    /** From this window width the centred card may be {@link #CENTRED_MAX_WIDTH} wide (560 below). */
    public static final float WIDE_WINDOW = 1060f;
    public static final float CENTRED_MAX_HEIGHT = 800f;
    /** The default height: this share of the space between the bars. */
    public static final float DEFAULT_SHARE = 0.72f;
    /** The top band of the card a swipe starts in anywhere (the grabber). */
    public static final float GRAB_BAND = 56f;

    public static final long OPEN_MS = 400;
    public static final long CLOSE_MS = 360;
    /** The spring's damping ratio (iOS 0.82: peaks about 1% over). */
    public static final double DAMPING = 0.82;

    /**
     * {x, y, width, height} of the card at rest in a container of {@code width} × {@code height}: {@code top} /
     * {@code bottom} are what the bars (and the keyboard) cover there, {@code sideInset} the grid's side inset,
     * {@code cardHeight} the manifest's (null: the default).
     */
    public static float[] restRect(float width, float height, float top, float bottom, float sideInset, Double cardHeight) {
        if (width >= CENTRED_FROM) {
            // A tablet's width (iOS restRect): centred, at most 640 wide (560 below 1060) and 800 tall; centred
            // vertically when the space between the bars is at least 700, else pinned above the bottom bar as on a phone.
            float minY = top + MARGIN;
            float maxY = height - bottom - MARGIN;
            float space = Math.max(120f, maxY - minY);
            float w = Math.min(width >= WIDE_WINDOW ? CENTRED_MAX_WIDTH : MAX_WIDTH, width - sideInset * 2f);
            float wanted = cardHeight != null ? cardHeight.floatValue() : Math.round(space * DEFAULT_SHARE);
            float h = Math.min(Math.min(space, CENTRED_MAX_HEIGHT), Math.max(Math.min(200f, space), wanted));
            float y = space >= 700f ? minY + (float) Math.floor((space - h) / 2f) : maxY - h;
            return new float[]{(float) Math.floor((width - w) / 2f), y, w, h};
        }
        float w = Math.max(100f, Math.min(MAX_WIDTH, width - sideInset * 2f));
        float minY = top + MARGIN;
        float maxY = height - bottom - MARGIN;
        float space = Math.max(120f, maxY - minY);
        float wanted = cardHeight != null ? cardHeight.floatValue() : Math.round(space * DEFAULT_SHARE);
        float h = Math.min(space, Math.max(Math.min(200f, space), wanted));
        return new float[]{(float) Math.floor((width - w) / 2f), maxY - h, w, h};
    }

    /**
     * The open's curve: an underdamped spring (damping {@link #DAMPING}) settled at {@code f = 1}, as a progress from 0
     * to 1 that overshoots about 1% on the way (the demo's DivKit curve peaks at 1.01).
     */
    public static float spring(float f) {
        if (f <= 0f) return 0f;
        if (f >= 1f) return 1f;
        // ω chosen so the envelope is under 0.1% at the end: ζ·ω·1 = ln(1000).
        double zeta = DAMPING;
        double omega = Math.log(1000.0) / zeta;
        double wd = omega * Math.sqrt(1 - zeta * zeta);
        double e = Math.exp(-zeta * omega * f);
        return (float) (1 - e * (Math.cos(wd * f) + zeta * omega / wd * Math.sin(wd * f)));
    }

    /** The close's curve: cubic-bezier(0.2, 0, 0, 1) at {@code f} (no overshoot). */
    public static float closeCurve(float f) {
        return cubicBezier(0.2f, 0f, 0f, 1f, f);
    }

    /** CSS's cubic-bezier(x1, y1, x2, y2) at time {@code t} (0…1). */
    static float cubicBezier(float x1, float y1, float x2, float y2, float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        // Solve x(s) = t by bisection (monotone in s for 0 ≤ x1, x2 ≤ 1), then y(s).
        double lo = 0, hi = 1, s = t;
        for (int i = 0; i < 40; i++) {
            s = (lo + hi) / 2;
            double x = bez(x1, x2, s);
            if (x < t) lo = s; else hi = s;
        }
        return (float) bez(y1, y2, s);
    }

    private static double bez(double p1, double p2, double s) {
        double u = 1 - s;
        return 3 * u * u * s * p1 + 3 * u * s * s * p2 + s * s * s;
    }

    /**
     * The swipe down's release: finish (collapse) or go back, by the progress of the close ({@code fraction}, 0 at rest,
     * 1 on the tile) and the finger's speed down in dp/s (iOS: over 500, or past 30% and not going up faster than 150).
     */
    public static boolean finishSwipe(float fraction, float velocityDown) {
        return velocityDown > 500f || (fraction > 0.3f && velocityDown > -150f);
    }

    /** How far the swipe down goes for a whole close: 70% of the card's height, at least 200. */
    public static float swipeDistance(float cardHeight) {
        return Math.max(200f, cardHeight * 0.7f);
    }
}
