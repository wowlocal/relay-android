package org.relaychat.agent.apps;

/**
 * The Apps drawer's detents and snapping (docs relay-apps-drawer.md, shared with iOS's RelayAppsDrawerDetents and the
 * fixture {@code relevance/vectors/apps-drawer.json}). Pure; y is the sheet's top edge from the window's top, in any one
 * unit (dp on Android, pt on iOS), velocity in that unit per second, down positive.
 *
 * <ul>
 *   <li>full: {@code safeTop + 8}; half: a sheet of {@code contentHalf + safeBottom} (the content through the first
 *       widget row), clamped to 45–80% of the window (never above full), 52% when unknown; closed: the window's height.
 *   <li>Everything fits: half only. Compact height (landscape phone): full only.
 *   <li>A release is projected {@code y + velocity · 0.2 s}; below the lowest detent's y plus 25% of its sheet height it
 *       closes, otherwise it goes to the nearest detent. A release from full never goes past half.
 *   <li>Above the top detent the sheet follows with a rubber band (0.55, over the window's height); below closed
 *       nothing.
 * </ul>
 */
public final class AppsDrawerDetents {
    public enum Detent { FULL, HALF, CLOSED }

    public static final float PROJECTION_S = 0.2f;
    public static final float RUBBER = 0.55f;

    public final float height;
    /** NaN when this detent does not exist. */
    public final float fullY;
    public final float halfY;
    public final float closedY;

    /** The half detent's sheet at most (a fraction of the window): room for an L widget in the first widget row. */
    public static final float HALF_MAX = 0.80f;
    public static final float HALF_MIN = 0.45f;

    /**
     * {@code contentHalf}: the content through the first widget row (Suggested, then the top widgets' first band; owner
     * 2026-12-07: widgets at their own sizes, an M or L there shows whole), null when unknown.
     */
    public AppsDrawerDetents(float height, float safeTop, float safeBottom, Float contentHalf, boolean compactHeight, boolean singleDetent) {
        this.height = height;
        this.closedY = height;
        float full = safeTop + 8f;
        float halfHeight = halfHeight(height, safeBottom, contentHalf);
        this.halfY = compactHeight ? Float.NaN : Math.max(full, height - halfHeight);
        this.fullY = singleDetent && !compactHeight ? Float.NaN : full;
    }

    /** The half detent's sheet height: {@code contentHalf + safeBottom} within 45–80% of the window, 52% when unknown. */
    public static float halfHeight(float height, float safeBottom, Float contentHalf) {
        if (contentHalf == null) return 0.52f * height;
        return Math.max(HALF_MIN * height, Math.min(HALF_MAX * height, contentHalf + safeBottom));
    }

    public boolean has(Detent d) {
        return !Float.isNaN(y(d));
    }

    public float y(Detent d) {
        switch (d) {
            case FULL:
                return fullY;
            case HALF:
                return halfY;
            default:
                return closedY;
        }
    }

    /** The detent a sheet first opens at: half, or full when there is no half. */
    public Detent opening() {
        return has(Detent.HALF) ? Detent.HALF : Detent.FULL;
    }

    /** The top detent (full, or half without a full). */
    public float topY() {
        return has(Detent.FULL) ? fullY : halfY;
    }

    /** The lowest open detent's y. */
    public float lowestY() {
        return has(Detent.HALF) ? halfY : fullY;
    }

    /** Below this y a release closes (before projection). */
    public float closeThreshold() {
        float low = lowestY();
        return low + 0.25f * (height - low);
    }

    /** Where a release at {@code y} with {@code velocity} (down positive) settles, coming {@code from} a detent. */
    public Detent snap(Detent from, float y, float velocity) {
        float projected = y + velocity * PROJECTION_S;
        Detent target;
        if (projected > closeThreshold()) {
            target = Detent.CLOSED;
        } else {
            target = null;
            float best = Float.MAX_VALUE;
            for (Detent d : new Detent[]{Detent.FULL, Detent.HALF}) {
                if (!has(d)) continue;
                float dist = Math.abs(projected - y(d));
                if (dist < best) {
                    best = dist;
                    target = d;
                }
            }
        }
        // A release from full never goes past half when there is one (any velocity: Fable's parity decision).
        if (from == Detent.FULL && target == Detent.CLOSED && has(Detent.HALF)) target = Detent.HALF;
        return target;
    }

    /** The y shown for a finger-driven {@code y}: a rubber band above the top detent, nothing below closed. */
    public float rubber(float y) {
        float top = topY();
        if (y >= top) return Math.min(y, closedY);
        float x = top - y;
        float d = height;
        return top - (1f - 1f / (x * RUBBER / d + 1f)) * d;
    }

    /** The detent nearest to {@code y} (state reports). */
    public Detent nearest(float y) {
        Detent best = Detent.CLOSED;
        float dist = Math.abs(y - closedY);
        for (Detent d : new Detent[]{Detent.FULL, Detent.HALF}) {
            if (has(d) && Math.abs(y - y(d)) < dist) {
                dist = Math.abs(y - y(d));
                best = d;
            }
        }
        return best;
    }
}
