package org.relaychat.agent.browserkit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The person's own browser tabs in one stable order (docs/relay-browser-ui-v4.md, UI4-1; iOS RelayBrowserKit
 * {@code TabStrip}): the order a swipe on the browser's address bar walks. Safari's model: a new tab goes to the end,
 * switching never reorders, a closed tab leaves its place. Telegram's tab bar ({@code BottomSheetTabs}) puts the last
 * minimized first, so the order cannot be read from it.
 */
public final class TabStrip {
    public enum Direction { PREVIOUS, NEXT }

    /** The tab a swipe reaches: {@code id} for a tab, {@link #NEW_TAB} past the last one, null for none. */
    public static final String NEW_TAB = "\u0000new";

    private final ArrayList<String> order = new ArrayList<>();

    public List<String> order() {
        return Collections.unmodifiableList(order);
    }

    /** Forgets the tabs that are gone and appends the new ones at the end, in the order given. */
    public void sync(List<String> live) {
        Set<String> alive = new HashSet<>(live);
        ArrayList<String> next = new ArrayList<>();
        for (String id : order) if (alive.contains(id)) next.add(id);
        Set<String> known = new HashSet<>(next);
        for (String id : live) if (known.add(id)) next.add(id);
        order.clear();
        order.addAll(next);
    }

    /** {@code ids} in the strip's order (unknown ones at the end, in the order given). */
    public List<String> ordered(List<String> ids) {
        final Map<String, Integer> rank = new HashMap<>();
        for (int i = 0; i < order.size(); i++) rank.put(order.get(i), i);
        ArrayList<String> out = new ArrayList<>(ids);
        final Map<String, Integer> given = new HashMap<>();
        for (int i = 0; i < ids.size(); i++) given.put(ids.get(i), i);
        Collections.sort(out, (a, b) -> {
            int ra = rank.containsKey(a) ? rank.get(a) : order.size() + given.get(a);
            int rb = rank.containsKey(b) ? rank.get(b) : order.size() + given.get(b);
            return Integer.compare(ra, rb);
        });
        return out;
    }

    /**
     * The tab a swipe from {@code current} reaches, or null. Past the last tab a new tab ({@link #NEW_TAB}) only when
     * {@code allowNewTab} and the current one is not an empty start page itself.
     */
    public String neighbor(String current, Direction direction, boolean currentIsBlank, boolean allowNewTab) {
        int index = order.indexOf(current);
        if (index < 0) return null;
        if (direction == Direction.PREVIOUS) return index > 0 ? order.get(index - 1) : null;
        if (index + 1 < order.size()) return order.get(index + 1);
        return allowNewTab && !currentIsBlank ? NEW_TAB : null;
    }

    /** A sideways swipe switches past a third of the width or on a flick, and only toward a neighbor (positive: right). */
    public static Direction commits(float translation, float velocity, float width) {
        if (width <= 0) return null;
        final float flick = 500f, distance = width / 3f;
        if (translation < 0 && (translation < -distance || (velocity < -flick && translation < -12f))) {
            return velocity > flick ? null : Direction.NEXT;
        }
        if (translation > 0 && (translation > distance || (velocity > flick && translation > 12f))) {
            return velocity < -flick ? null : Direction.PREVIOUS;
        }
        return null;
    }

    /** The bar's offset for a finger at {@code translation}: 1:1 toward a neighbor, rubber-banded where there is none. */
    public static float offset(float translation, boolean hasNeighbor, float width) {
        if (hasNeighbor || width <= 0) return translation;
        float sign = translation < 0 ? -1f : 1f;
        float x = Math.abs(translation);
        return sign * (1f - 1f / (x * 0.55f / width + 1f)) * width;
    }
}
