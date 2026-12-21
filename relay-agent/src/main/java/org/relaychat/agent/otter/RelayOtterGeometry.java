package org.relaychat.agent.otter;

import java.util.List;

/**
 * Where the floating otter window goes (docs/relay-otter.md, decisions 3 and 4; iOS
 * {@code RelayBrowserKit.RelayOtterGeometry}, ported line for line with the same constants): Telegram's in-app video PiP
 * ({@code OverlayMediaControllerNode.nodePosition} / {@code nodeLocationForPosition}), so the otter snaps, flings and
 * tucks exactly as the PiP does, plus what the PiP does not know: the bottom of the screen is the top of whatever must
 * not be covered under each side (the bottom tabs, a chat's composer, Telegram's minimized bar, the keyboard). Pure (no
 * Android): the unit is whatever the caller measures in (the app passes dp), y points down.
 */
public final class RelayOtterGeometry {
    private RelayOtterGeometry() {
    }

    /**
     * The floating otter's product defaults, in one place (rc-3; the owner had not answered yet, so these are the
     * integration's defaults: change them here, and in iOS's {@code RelayOtterDefaults}, nowhere else).
     */
    public static final class Defaults {
        private Defaults() {
        }

        /** The window at 1x: about 25 % smaller than relay-otter's first 124x136 (phone) and 148x162 (tablet). */
        public static final float PHONE_W = 96f, PHONE_H = 104f;
        public static final float TABLET_W = 112f, TABLET_H = 122f;
        /** The pinch's range around that size. */
        public static final float MIN_SCALE = 0.8f, MAX_SCALE = 1.3f;
        /** Where a new otter sits: bottom right, above the bottom tabs and the composer, clear of search and first rows. */
        public static final Corner CORNER = Corner.BOTTOM_RIGHT;
        /** «Плавающая выдра» before the person or the agent touches it. */
        public static final boolean ENABLED = true;
        /** With the otter on, the agent sheet's swipe-down goes into the otter (not Telegram's minimized bar). */
        public static final boolean SHEET_COLLAPSES_INTO_OTTER = true;
        /** The window's corner radius (dp; 18 at relay-otter's first, larger size), the same at every pinch scale. */
        public static final float CORNER_RADIUS = 14f;
    }

    public enum Corner {
        TOP_LEFT("tl"), TOP_RIGHT("tr"), BOTTOM_LEFT("bl"), BOTTOM_RIGHT("br");

        public final String raw;

        Corner(String raw) {
            this.raw = raw;
        }

        public boolean isLeft() {
            return this == TOP_LEFT || this == BOTTOM_LEFT;
        }

        public boolean isTop() {
            return this == TOP_LEFT || this == TOP_RIGHT;
        }

        public static Corner of(boolean left, boolean top) {
            if (left) return top ? TOP_LEFT : BOTTOM_LEFT;
            return top ? TOP_RIGHT : BOTTOM_RIGHT;
        }

        /** {@code tl|tr|bl|br}; null for anything else. */
        public static Corner parse(String raw) {
            for (Corner c : values()) if (c.raw.equals(raw)) return c;
            return null;
        }
    }

    /** A corner, tucked off its side edge or not (Telegram: {@code isMinimized}). */
    public static final class Place {
        public final Corner corner;
        public final boolean tucked;

        public Place(Corner corner, boolean tucked) {
            this.corner = corner;
            this.tucked = tucked;
        }

        /** The default corner ({@link Defaults#CORNER}), untucked. */
        public static final Place INITIAL = new Place(Defaults.CORNER, false);

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Place)) return false;
            Place p = (Place) o;
            return p.corner == corner && p.tucked == tucked;
        }

        @Override
        public int hashCode() {
            return corner.hashCode() * 2 + (tucked ? 1 : 0);
        }

        @Override
        public String toString() {
            return corner.raw + (tucked ? " tucked" : "");
        }
    }

    public static final class Size {
        public final float width;
        public final float height;

        public Size(float width, float height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Size && ((Size) o).width == width && ((Size) o).height == height;
        }

        @Override
        public int hashCode() {
            return Float.floatToIntBits(width) * 31 + Float.floatToIntBits(height);
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    /** A rectangle (left, top, width, height). */
    public static final class Rect {
        public final float x;
        public final float y;
        public final float width;
        public final float height;

        public Rect(float x, float y, float width, float height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        public float minX() {
            return x;
        }

        public float minY() {
            return y;
        }

        public float maxX() {
            return x + width;
        }

        public float maxY() {
            return y + height;
        }

        public boolean intersects(Rect o) {
            return o.x < maxX() && x < o.maxX() && o.y < maxY() && y < o.maxY();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Rect)) return false;
            Rect r = (Rect) o;
            return r.x == x && r.y == y && r.width == width && r.height == height;
        }

        @Override
        public int hashCode() {
            return (int) (x * 31 + y * 17 + width * 7 + height);
        }

        @Override
        public String toString() {
            return "(" + x + ", " + y + ", " + width + ", " + height + ")";
        }
    }

    /** The room the window has, in the overlay's coordinates. */
    public static final class Bounds {
        /** The overlay's size (the activity's window). */
        public final Size size;
        /** The top limit: below the action bar (status bar + the action bar, as the PiP), and below a call's bar. */
        public final float top;
        public final float leftInset;
        public final float rightInset;
        /**
         * The lowest y a window's bottom may reach on the left and on the right side (the top of the tabs, the composer,
         * the minimized bar or the keyboard under that side; else the bottom system inset).
         */
        public final float bottomLeft;
        public final float bottomRight;

        public Bounds(Size size, float top, float leftInset, float rightInset, float bottomLeft, float bottomRight) {
            this.size = size;
            this.top = top;
            this.leftInset = leftInset;
            this.rightInset = rightInset;
            this.bottomLeft = bottomLeft;
            this.bottomRight = bottomRight;
        }

        public float bottom(boolean left) {
            return left ? bottomLeft : bottomRight;
        }

        public Bounds withBottoms(float left, float right) {
            return new Bounds(size, top, leftInset, rightInset, left, right);
        }

        public Bounds withInsets(float left, float right) {
            return new Bounds(size, top, left, right, bottomLeft, bottomRight);
        }

        /** The same room with another top limit (a chat's header: its action bar and the panels under it, OTTE-015). */
        public Bounds withTop(float top) {
            return new Bounds(size, top, leftInset, rightInset, bottomLeft, bottomRight);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Bounds)) return false;
            Bounds b = (Bounds) o;
            return b.size.equals(size) && b.top == top && b.leftInset == leftInset && b.rightInset == rightInset
                    && b.bottomLeft == bottomLeft && b.bottomRight == bottomRight;
        }

        @Override
        public int hashCode() {
            return size.hashCode() + (int) (top * 13 + bottomLeft * 7 + bottomRight * 3);
        }
    }

    /** Where a released window goes (the corner, and whether it tucks off its side). */
    public static final class Release {
        public final Corner corner;
        public final boolean tuck;

        public Release(Corner corner, boolean tuck) {
            this.corner = corner;
            this.tuck = tuck;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Release && ((Release) o).corner == corner && ((Release) o).tuck == tuck;
        }

        @Override
        public int hashCode() {
            return corner.hashCode() * 2 + (tuck ? 1 : 0);
        }

        @Override
        public String toString() {
            return corner.raw + (tuck ? " tuck" : "");
        }
    }

    /** The PiP's distance from the edges. */
    public static final float MARGIN = 4f;
    /** How much of a tucked window stays on screen (the PiP's 40 with the pull arrow). */
    public static final float TUCKED_VISIBLE = 40f;
    /** The PiP's fling: at least this speed (units/s) picks the corner the finger threw it at. */
    public static final float FLING_SPEED = 500f;
    /** The PiP's sectors around each direction, in degrees. */
    public static final float ANGLE_EPSILON = 30f;
    public static final float MIN_SCALE = Defaults.MIN_SCALE;
    public static final float MAX_SCALE = Defaults.MAX_SCALE;

    /** The window's size: a little smaller than a 16:9 video PiP of the same area class, portrait for a face. */
    public static Size windowSize(boolean regular, float scale) {
        float w = regular ? Defaults.TABLET_W : Defaults.PHONE_W;
        float h = regular ? Defaults.TABLET_H : Defaults.PHONE_H;
        float s = clampScale(scale);
        return new Size(Math.round(w * s), Math.round(h * s));
    }

    /** The pinch's range (Telegram's PiP pinches too). */
    public static float clampScale(float scale) {
        return Math.min(MAX_SCALE, Math.max(MIN_SCALE, scale));
    }

    public static Rect frame(Place place, Size size, Bounds bounds) {
        return frame(place, size, bounds, false);
    }

    /** The window's frame at a place ({@code hidden}: just off its side edge, where it slides in from and out to). */
    public static Rect frame(Place place, Size size, Bounds bounds, boolean hidden) {
        float inset = MARGIN + bounds.leftInset;
        float rightInset = MARGIN + bounds.rightInset;
        float x;
        if (place.corner.isLeft()) {
            if (place.tucked) {
                x = inset - size.width + TUCKED_VISIBLE;
            } else if (hidden) {
                x = -size.width - inset;
            } else {
                x = inset;
            }
        } else {
            if (place.tucked) {
                x = bounds.size.width - rightInset - TUCKED_VISIBLE;
            } else if (hidden) {
                x = bounds.size.width + rightInset;
            } else {
                x = bounds.size.width - rightInset - size.width;
            }
        }
        float y;
        float topY = bounds.top + MARGIN;
        float bottomY = bounds.bottom(place.corner.isLeft()) - MARGIN - size.height;
        if (place.corner.isTop()) {
            y = topY;
        } else {
            // Never above the top limit: with no room the window keeps the top (it is faded out then: hasRoom).
            y = Math.max(topY, bottomY);
        }
        return new Rect(round(x), round(y), size.width, size.height);
    }

    /** Swift's {@code rounded()}: half away from zero. */
    static float round(float v) {
        return v < 0 ? -Math.round(-v) : Math.round(v);
    }

    /** Whether the window fits between the top and the bottom limit on a side (landscape with the keyboard does not). */
    public static boolean hasRoom(Corner corner, Size size, Bounds bounds) {
        return bounds.bottom(corner.isLeft()) - bounds.top - 2f * MARGIN >= size.height;
    }

    /**
     * Where a released window goes: the corner of the half it is in, or the corner the fling points at; {@code tuck} when
     * it was thrown off its side (the PiP's {@code shouldHide}) or let go with its centre past a side edge.
     */
    public static Release release(float centerX, float centerY, float velocityX, float velocityY, Bounds bounds) {
        boolean left = centerX < bounds.size.width / 2f;
        float bottom = bounds.bottom(left);
        boolean top = centerY < bounds.top + (bottom - bounds.top) / 2f;
        Corner result = Corner.of(left, top);
        Corner current = result;
        boolean shouldHide = false;
        if (velocityX * velocityX + velocityY * velocityY >= FLING_SPEED * FLING_SPEED) {
            // OverlayMediaControllerNode.nodeLocationForPosition, the same sectors (angle counter-clockwise from +x, y
            // pointing down on screen).
            double angle = Math.atan2(velocityY, velocityX) * 180.0 / Math.PI * -1.0;
            if (angle < 0.0) {
                angle += 360.0;
            }
            float e = ANGLE_EPSILON;
            switch (current) {
                case TOP_LEFT:
                    if ((angle > 0 && angle < 90 - e) || angle > 360 - e) {
                        result = Corner.TOP_RIGHT;
                    } else if (angle > 180 + e && angle < 270 + e) {
                        result = Corner.BOTTOM_LEFT;
                    } else if (angle > 270 + e && angle < 360 - e) {
                        result = Corner.BOTTOM_RIGHT;
                    } else {
                        shouldHide = true;
                    }
                    break;
                case TOP_RIGHT:
                    if (angle > 90 + e && angle < 180 + e) {
                        result = Corner.TOP_LEFT;
                    } else if (angle > 270 - e && angle < 360 - e) {
                        result = Corner.BOTTOM_RIGHT;
                    } else if (angle > 180 + e && angle < 270 - e) {
                        result = Corner.BOTTOM_LEFT;
                    } else {
                        shouldHide = true;
                    }
                    break;
                case BOTTOM_LEFT:
                    if (angle > 90 - e && angle < 180 - e) {
                        result = Corner.TOP_LEFT;
                    } else if (angle < e || angle > 270 + e) {
                        result = Corner.BOTTOM_RIGHT;
                    } else if (angle > e && angle < 90 - e) {
                        result = Corner.TOP_RIGHT;
                    } else {
                        shouldHide = true;
                    }
                    break;
                case BOTTOM_RIGHT:
                    if (angle > e && angle < 90 + e) {
                        result = Corner.TOP_RIGHT;
                    } else if (angle > 180 - e && angle < 270 - e) {
                        result = Corner.BOTTOM_LEFT;
                    } else if (angle > 90 + e && angle < 180 - e) {
                        result = Corner.TOP_LEFT;
                    } else {
                        shouldHide = true;
                    }
                    break;
            }
        }
        // Let go with its centre past a side edge: tucked on that side (the pull arrow already showed while dragging).
        if (!shouldHide && (centerX < 0f || centerX > bounds.size.width)) {
            shouldHide = true;
            result = Corner.of(centerX < 0f, current.isTop());
        }
        return new Release(result, shouldHide);
    }

    /** While dragged: the side whose pull arrow shows (TRUE: left), null while its centre is inside the screen. */
    public static Boolean dragEdgeIsLeft(float centerX, float width) {
        if (centerX < 0f) {
            return Boolean.TRUE;
        } else if (centerX > width) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * The lowest a window's bottom may go over the horizontal range {@code [spanFrom, spanTo]}: the top of the highest
     * obstruction that overlaps it (anything that must not be covered: tabs, composer, minimized bar, keyboard), else
     * {@code screenBottom}. Rects are in the overlay's coordinates; empty and off-screen ones are ignored.
     */
    public static float bottomLimit(float spanFrom, float spanTo, List<Rect> obstructions, float screenBottom) {
        float limit = screenBottom;
        for (Rect rect : obstructions) {
            if (rect == null || rect.width <= 0.5f || rect.height <= 0.5f || rect.minY() >= screenBottom) {
                continue;
            }
            if (rect.maxX() > spanFrom && rect.minX() < spanTo) {
                limit = Math.min(limit, rect.minY());
            }
        }
        return limit;
    }

    /**
     * The highest a top-corner window's top may be over {@code [spanFrom, spanTo]} (OTTE-019): the bottom of the lowest
     * control that overlaps it (the chat list's search field, its folder tabs), else {@code top}. Controls that start at
     * or below {@code maxY} are not the header's and are ignored, as are empty ones.
     */
    public static float topLimit(float spanFrom, float spanTo, List<Rect> controls, float top, float maxY) {
        float limit = top;
        for (Rect rect : controls) {
            if (rect == null || rect.width <= 0.5f || rect.height <= 0.5f || rect.minY() >= maxY) continue;
            if (rect.maxX() > spanFrom && rect.minX() < spanTo) limit = Math.max(limit, rect.maxY());
        }
        return limit;
    }

    // MARK: - In a chat (OTTE-015)

    /**
     * Where the otter sits in a chat: a bottom corner goes up to the same side's top (below the chat's header), so it
     * only lies over older messages, which scroll under it as under Telegram's PiP; the newest message's row, the
     * composer and the scroll-to-bottom button stay free. A top corner stays, and so does a tucked otter (only its pull
     * tab is on screen; iOS skips the visit when tucked). Never saved: it is the visit's placement, the saved corner
     * stays the person's ({@link ChatVisit}).
     */
    public static Place inChat(Place saved) {
        if (saved.corner.isTop() || saved.tucked) return saved;
        return new Place(Corner.of(saved.corner.isLeft(), true), saved.tucked);
    }

    /** A chat's top limit: below its header (the action bar and the pinned and other panels under it), never higher. */
    public static float chatTop(float top, float headerBottom) {
        return Math.max(top, headerBottom);
    }

    /**
     * One visit of a chat (OTTE-015): from the chat coming to the front until another screen (or another chat) does. In
     * it the otter sits {@link #inChat} its saved corner, until the person drags it: their drag picks (and saves, as
     * every drag does) the corner the otter keeps for the rest of the visit. Leaving goes back to the saved corner, which
     * the lift never changed (after a drag, the one they dropped it in). One update with no chat in front (a sheet over
     * the chat closing, a stack between two states) is not a leave: only a second one in a row ends the visit, so the
     * otter neither bobs down and up nor forgets the person's drag. Main thread only.
     */
    public static final class ChatVisit {
        private Object chat;
        private boolean dragged;
        /** No chat in front at the last update while a visit was on: the next one without it ends the visit. */
        private boolean missing;

        /** The screen in front: the chat's identity (any value with equals), null when it is not a chat. */
        public void onScreen(Object chat) {
            if (chat == null && this.chat != null && !missing) {
                missing = true;
                return;
            }
            missing = false;
            if (chat == null ? this.chat == null : chat.equals(this.chat)) return;
            this.chat = chat;
            dragged = false;
        }

        /** The person dropped the otter somewhere (a drag, a fling, a tuck): it stays there for this visit. */
        public void dragged() {
            if (chat != null) dragged = true;
        }

        public boolean inChat() {
            return chat != null;
        }

        public boolean draggedThisVisit() {
            return dragged;
        }

        /** Where the otter goes now, from the saved place. */
        public Place place(Place saved) {
            return chat != null && !dragged ? RelayOtterGeometry.inChat(saved) : saved;
        }

        public void reset() {
            chat = null;
            dragged = false;
            missing = false;
        }
    }

    /** The horizontal range {from, to} a window of {@code width} covers in a corner of that side (for bottomLimit). */
    public static float[] span(boolean left, float width, Size size, float leftInset, float rightInset) {
        if (left) {
            float x = MARGIN + leftInset;
            return new float[]{x, x + width};
        }
        float x = size.width - MARGIN - rightInset - width;
        return new float[]{x, x + width};
    }
}
