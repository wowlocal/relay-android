package org.relaychat.agent.hub;

/**
 * The chat list's inline Hub (owner 2026-12-07, mock option 6): the pure decisions the screen makes. y offsets are the
 * header's scroll offset (0 open, negative scrolled up), in px.
 */
public final class HubInlineRules {
    private HubInlineRules() {
    }

    /**
     * The Hub header is drawn and takes touches: Hub mode, the header laid out (the stories mechanics' hasStories), no
     * search open or opening (it would sit invisible over the search results and steal their taps), not a preview.
     */
    public static boolean shown(boolean hubMode, boolean hasStories, boolean searchShown, float searchProgress, boolean preview) {
        return hubMode && hasStories && !searchShown && searchProgress < 1f && !preview;
    }

    /**
     * The scroll offset after the Hub's height changes from {@code oldPx} to {@code newPx}: open (offset 0) it grows
     * in place; otherwise the content under it stays where it is (hidden stays hidden, the search field does not pop
     * in over the chats), never past {@code maxScroll} (the Hub and the search field together).
     */
    public static float scrollAfterResize(float scrollY, int oldPx, int newPx, int maxScroll) {
        if (scrollY > -1f) return scrollY;
        return Math.max(-maxScroll, scrollY - (newPx - oldPx));
    }

    /** The Hub header's height while it leaves (the last cards' height until the hide animation ends), else 0. */
    public static int exitHeightDp(boolean hubMode, boolean exiting, int currentDp, int lastDp) {
        if (hubMode) return Math.max(1, currentDp);
        return exiting ? Math.max(1, lastDp) : 0;
    }
}
