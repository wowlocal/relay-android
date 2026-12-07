package org.relaychat.agent.apps;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The widget host's decisions (docs/relay-agent-browser.md "Pool, window and snapshots"; iOS {@code RelayWidgetHost}
 * {@code applyWindow}, {@code showsLive} and {@code RelayAppsGridView.updateWidgetWindow}), pure so they are JVM-tested:
 *
 * <ul>
 *   <li>the <b>window</b>: the widget tiles within the viewport ±0.5 screen, nearest first;</li>
 *   <li>the <b>plan</b>: the first {@link #MAX_LIVE} of the window get a live page (under {@code snapshotOnly} only those
 *       whose snapshot is missing, stale or of the other theme, and the interactive ones); a page out of the window is
 *       kept detached in an LRU of {@link #LRU_SIZE}, the rest are torn down (only their snapshots stay). The host
 *       applies a plan only when the grid does not scroll: no WebView is created or torn down while it scrolls;</li>
 *   <li>whether a tile shows its live page or its snapshot under a policy.</li>
 * </ul>
 */
public final class WidgetPool {
    public static final int MAX_LIVE = 8;
    public static final int LRU_SIZE = 4;
    /** The most live pages a regular-width (tablet) screen gets: its dashboard shows more widgets at once (iOS). */
    public static final int MAX_LIVE_REGULAR = 12;

    /**
     * The live cap: {@link #MAX_LIVE}; on a regular-width screen raised to the visible widgets (at most
     * {@link #MAX_LIVE_REGULAR}), so a dashboard that shows them all gives each a page (iOS parity, 2026-12-06).
     */
    public static int liveCap(boolean regularWidth, int visible) {
        return regularWidth ? Math.max(MAX_LIVE, Math.min(visible, MAX_LIVE_REGULAR)) : MAX_LIVE;
    }

    /** How many distinct widget tiles are on screen (the window's leading run). */
    public static int visibleCount(List<Tile> tiles, float viewTop, float viewBottom) {
        Set<WidgetKey> seen = new HashSet<WidgetKey>();
        for (Tile t : tiles) {
            if (t.bottom > viewTop && t.top < viewBottom) seen.add(t.key);
        }
        return seen.size();
    }

    /**
     * The window with its visible run reordered: the visible tiles without a current picture (missing, stale, the other
     * theme) first, then the visible ones that have one, each in its order; the rest (off screen) as they were. So a
     * tile on screen past the live cap is not the one that never gets a page, hence never a picture (iOS parity: the
     * same tile lost every time on a full dashboard). Once every visible tile has its picture this is the window.
     */
    public static List<WidgetKey> prioritize(List<WidgetKey> window, int visibleCount, Map<WidgetKey, EntryState> entries) {
        int n = Math.max(0, Math.min(visibleCount, window.size()));
        List<WidgetKey> first = new ArrayList<WidgetKey>(), then = new ArrayList<WidgetKey>();
        for (int i = 0; i < n; i++) {
            WidgetKey k = window.get(i);
            EntryState e = entries.get(k);
            if (e != null && e.needsSnapshot) first.add(k);
            else then.add(k);
        }
        List<WidgetKey> out = new ArrayList<WidgetKey>(window.size());
        out.addAll(first);
        out.addAll(then);
        out.addAll(window.subList(n, window.size()));
        return out;
    }

    /**
     * The window's tiles the plan leaves without a page that still need a picture: the host renders these off screen,
     * one at a time (a full dashboard past the cap, snapshotOnly), so no visible tile keeps its fallback for good.
     */
    public static List<WidgetKey> offscreenRenders(List<WidgetKey> window, Map<WidgetKey, EntryState> entries, Plan plan) {
        List<WidgetKey> out = new ArrayList<WidgetKey>();
        for (WidgetKey k : window) {
            EntryState e = entries.get(k);
            if (e != null && e.needsSnapshot && !e.hasPage && !plan.live.contains(k) && !out.contains(k)) out.add(k);
        }
        return out;
    }

    private WidgetPool() {
    }

    public enum Policy {
        LIVE("live"), SNAPSHOT_WHILE_SCROLLING("snapshotWhileScrolling"), SNAPSHOT_ONLY("snapshotOnly");

        public final String wire;

        Policy(String wire) {
            this.wire = wire;
        }

        public static Policy of(String wire) {
            for (Policy p : values()) {
                if (p.wire.equalsIgnoreCase(wire) || p.name().equalsIgnoreCase(wire)) return p;
            }
            return null;
        }
    }

    /** A widget tile in the grid's content coordinates (any unit, the viewport's). */
    public static final class Tile {
        public final WidgetKey key;
        public final float top;
        public final float bottom;

        public Tile(WidgetKey key, float top, float bottom) {
            this.key = key;
            this.top = top;
            this.bottom = bottom;
        }
    }

    /** The tiles within the viewport ±0.5 of its height, nearest to it first (the ones on screen first, in order). */
    public static List<WidgetKey> window(List<Tile> tiles, float viewTop, float viewBottom) {
        final float height = Math.max(0f, viewBottom - viewTop);
        float bandTop = viewTop - height * 0.5f;
        float bandBottom = viewBottom + height * 0.5f;
        final List<Tile> in = new ArrayList<Tile>();
        final List<Float> distance = new ArrayList<Float>();
        for (Tile t : tiles) {
            if (t.bottom <= bandTop || t.top >= bandBottom) continue;
            boolean visible = t.bottom > viewTop && t.top < viewBottom;
            in.add(t);
            distance.add(visible ? 0f : Math.min(Math.abs(t.top - viewBottom), Math.abs(t.bottom - viewTop)));
        }
        List<Integer> order = new ArrayList<Integer>();
        for (int i = 0; i < in.size(); i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Float.compare(distance.get(a), distance.get(b)); // stable: equal distances keep the grid's order
            }
        });
        List<WidgetKey> out = new ArrayList<WidgetKey>();
        Set<WidgetKey> seen = new HashSet<WidgetKey>();
        for (int i : order) {
            if (seen.add(in.get(i).key)) out.add(in.get(i).key);
        }
        return out;
    }

    /** What the plan needs to know of one entry. */
    public static final class EntryState {
        public final boolean hasPage;
        public final boolean interactive;
        /** Its snapshot is missing, stale or of the other theme (snapshotOnly then still needs a page for it). */
        public final boolean needsSnapshot;
        /** When a tile last showed it (any clock: only the order matters). */
        public final long lastUsed;

        public EntryState(boolean hasPage, boolean interactive, boolean needsSnapshot, long lastUsed) {
            this.hasPage = hasPage;
            this.interactive = interactive;
            this.needsSnapshot = needsSnapshot;
            this.lastUsed = lastUsed;
        }
    }

    /** What to do with the pages. */
    public static final class Plan {
        /** In the window and given a live page (created or kept), nearest first. */
        public final List<WidgetKey> live = new ArrayList<WidgetKey>();
        /** Of {@link #live}, the ones without a page yet. */
        public final List<WidgetKey> create = new ArrayList<WidgetKey>();
        /** Out of the window, kept detached (the LRU). */
        public final List<WidgetKey> detach = new ArrayList<WidgetKey>();
        /** Out of the window beyond the LRU (or any not needed under snapshotOnly): torn down. */
        public final List<WidgetKey> teardown = new ArrayList<WidgetKey>();
    }

    public static Plan plan(List<WidgetKey> window, Map<WidgetKey, EntryState> entries, Policy policy) {
        return plan(window, entries, policy, MAX_LIVE);
    }

    /** {@code maxLive}: the live cap ({@link #liveCap}). */
    public static Plan plan(List<WidgetKey> window, Map<WidgetKey, EntryState> entries, Policy policy, int maxLive) {
        Plan plan = new Plan();
        Set<WidgetKey> keep = new LinkedHashSet<WidgetKey>();
        for (WidgetKey key : window) {
            EntryState e = entries.get(key);
            if (e == null || keep.contains(key)) continue;
            boolean needsPage = policy != Policy.SNAPSHOT_ONLY || e.interactive || e.needsSnapshot;
            if (needsPage && keep.size() < maxLive) {
                keep.add(key);
                plan.live.add(key);
                if (!e.hasPage) plan.create.add(key);
            }
        }
        List<Map.Entry<WidgetKey, EntryState>> others = new ArrayList<Map.Entry<WidgetKey, EntryState>>();
        for (Map.Entry<WidgetKey, EntryState> e : entries.entrySet()) {
            if (e.getValue().hasPage && !keep.contains(e.getKey())) others.add(e);
        }
        Collections.sort(others, new Comparator<Map.Entry<WidgetKey, EntryState>>() {
            @Override
            public int compare(Map.Entry<WidgetKey, EntryState> a, Map.Entry<WidgetKey, EntryState> b) {
                int c = Long.compare(b.getValue().lastUsed, a.getValue().lastUsed);
                return c != 0 ? c : a.getKey().toString().compareTo(b.getKey().toString());
            }
        });
        for (int i = 0; i < others.size(); i++) {
            Map.Entry<WidgetKey, EntryState> e = others.get(i);
            if (i < LRU_SIZE && policy != Policy.SNAPSHOT_ONLY) {
                plan.detach.add(e.getKey());
            } else {
                plan.teardown.add(e.getKey());
            }
        }
        return plan;
    }

    /** Whether a tile shows its live page (else its snapshot). Interactive widgets are live under every policy. */
    public static boolean showsLive(Policy policy, boolean interactive, boolean scrolling, boolean hasSnapshot) {
        if (interactive) return true;
        switch (policy) {
            case SNAPSHOT_WHILE_SCROLLING:
                return !scrolling || !hasSnapshot;
            case SNAPSHOT_ONLY:
                return !hasSnapshot;
            default:
                return true;
        }
    }
}
