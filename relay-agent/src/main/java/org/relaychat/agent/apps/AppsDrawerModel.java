package org.relaychat.agent.apps;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The Apps drawer's sections (docs relay-apps-drawer.md, shared with iOS's RelayAppsDrawerModel and the fixture
 * {@code relevance/vectors/apps-drawer.json}). Pure.
 *
 * <p>{@code items} is the Apps tab's composed list in order (the bots' layouts, the person's arrangement, relevance's
 * pins, promotions and demotions), plus the items only search reaches: icons the person hid and relevance-hidden
 * items. Without a query: "Suggested" is the first 8 icons (the Browser counts as an app), "All apps" the rest; the
 * widgets (each at its size, S by default) are packed once, widgets only, in layout order with the tab's packer
 * ({@link GridPacker}, {@link #COLUMNS} columns) and grouped in bands (runs of rows no widget spans out of): the top
 * widgets are whole bands from the first until they hold at least {@link #TOP_WIDGETS}, "More widgets" the rest, each
 * in layout order (2026-12-07 S1). The hint says "Pull up for all N apps and M widgets" unless everything fits (≤ 8
 * apps and no more widgets: one detent, no hint). With a query (trimmed,
 * case-insensitive substring): icons whose name matches, hidden ones
 * included, in list order, in "All apps" (search filters apps only). The search field shows only with at least 17
 * visible icons ({@link #SEARCH_MIN_APPS}).
 */
public final class AppsDrawerModel {
    public static final int SUGGESTED = 8;
    public static final int TOP_WIDGETS = 2;
    /** The packing's columns (a phone's block, the fixture's "columns"). */
    public static final int COLUMNS = 4;
    /** Search shows at full with at least this many visible icons (the owner; the fixture's search_min_apps; the Browser
     * counts, hidden and relevance-hidden ones do not). */
    public static final int SEARCH_MIN_APPS = 17;
    /**
     * At most this many widgets get a live page of the drawer's own (2026-12-07: a widget's button did nothing in the
     * drawer, which showed pictures only; 2026-12-21: any web widget, a clock's picture stood still), unless more tiles
     * are on screen ({@link #liveLimit}); the rest stay pictures.
     */
    public static final int MAX_LIVE_WIDGETS = 4;
    /**
     * The widget tiles on screen at once can be more than {@link #MAX_LIVE_WIDGETS} (a full drawer of S squares): each of
     * them gets a page, up to this many, so none on screen stands still in time (iOS {@code maxOnScreen}, 2026-12-21: 10,
     * the iPhone Air's full drawer shows 9 tiles, some in part).
     */
    public static final int MAX_LIVE_ON_SCREEN = 10;

    /** The live cap for {@code onScreen} web tiles on screen: every one of them, up to 10; at least 4 overall. */
    public static int liveLimit(int onScreen) {
        return Math.max(MAX_LIVE_WIDGETS, Math.min(onScreen, MAX_LIVE_ON_SCREEN));
    }

    public enum Kind { APP, WIDGET, BROWSER }

    public static final class Item {
        /** {@code browser}, {@code app:<id>} or {@code widget:<app>/<widget>} (relevance keys). */
        public final String key;
        public final Kind kind;
        /** The app's name (an icon) or the widget's name. */
        public final String name;
        /** A widget's app name (matched by search); null for icons. */
        public final String app;
        /** The person hid the icon (search only). */
        public final boolean hiddenIcon;
        /** Relevance hid it for now (search only). */
        public final boolean relevanceHidden;
        /** The caller's own object (the grid item), carried through. */
        public final Object tag;
        /** A widget-only app (no page): search never lists it. */
        public final boolean widgetOnly;
        /** A widget's size in the layout (S when not given); null for icons. */
        public final AppManifest.Size size;

        public Item(String key, Kind kind, String name, String app, boolean hiddenIcon, boolean relevanceHidden, Object tag) {
            this(key, kind, name, app, hiddenIcon, relevanceHidden, tag, false);
        }

        public Item(String key, Kind kind, String name, String app, boolean hiddenIcon, boolean relevanceHidden, Object tag, boolean widgetOnly) {
            this(key, kind, name, app, hiddenIcon, relevanceHidden, tag, widgetOnly, null);
        }

        public Item(String key, Kind kind, String name, String app, boolean hiddenIcon, boolean relevanceHidden, Object tag, boolean widgetOnly,
                    AppManifest.Size size) {
            this.size = kind == Kind.WIDGET ? (size != null ? size : AppManifest.Size.S) : null;
            this.key = key;
            this.kind = kind;
            this.name = name != null ? name : "";
            this.app = app;
            this.hiddenIcon = hiddenIcon;
            this.relevanceHidden = relevanceHidden;
            this.tag = tag;
            this.widgetOnly = widgetOnly;
        }

        public boolean icon() {
            return kind != Kind.WIDGET;
        }

        public boolean visible() {
            return !hiddenIcon && !relevanceHidden;
        }

        @Override
        public String toString() {
            return key;
        }
    }

    public final List<Item> suggested;
    public final List<Item> topWidgets;
    public final List<Item> allApps;
    public final List<Item> moreWidgets;
    public final int appCount;
    public final int widgetCount;
    /** Pull-up hint, or null (everything fits, or a search). */
    public final String hint;
    /** Everything fits: the half detent only. */
    public final boolean singleDetent;
    public final boolean empty;
    /** The query this was made for ("" without one). */
    public final String query;
    /** The search field shows (at full): at least {@link #SEARCH_MIN_APPS} visible icons, a query or not. */
    public final boolean searchable;

    private AppsDrawerModel(List<Item> suggested, List<Item> topWidgets, List<Item> allApps, List<Item> moreWidgets,
                            int appCount, int widgetCount, String hint, boolean singleDetent, boolean empty, String query,
                            boolean searchable) {
        this.suggested = Collections.unmodifiableList(suggested);
        this.topWidgets = Collections.unmodifiableList(topWidgets);
        this.allApps = Collections.unmodifiableList(allApps);
        this.moreWidgets = Collections.unmodifiableList(moreWidgets);
        this.appCount = appCount;
        this.widgetCount = widgetCount;
        this.hint = hint;
        this.singleDetent = singleDetent;
        this.empty = empty;
        this.query = query;
        this.searchable = searchable;
    }

    /** The sections of {@code items} for {@code query} (null or blank: none). */
    public static AppsDrawerModel of(List<Item> items, String query) {
        // The Browser goes first when the list does not place it and something is visible (the Apps tab's rule).
        boolean hasBrowser = false, anyVisible = false;
        for (Item it : items) {
            if (it.kind == Kind.BROWSER) hasBrowser = true;
            if (it.visible()) anyVisible = true;
        }
        if (!hasBrowser && anyVisible) {
            List<Item> with = new ArrayList<Item>(items.size() + 1);
            with.add(new Item("browser", Kind.BROWSER, "Browser", null, false, false, null));
            with.addAll(items);
            items = with;
        }
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        List<Item> suggested = new ArrayList<Item>(), top = new ArrayList<Item>(), all = new ArrayList<Item>(), more = new ArrayList<Item>();
        if (q.isEmpty()) {
            int apps = 0;
            List<Item> widgetItems = new ArrayList<Item>();
            for (Item it : items) {
                if (!it.visible()) continue;
                if (it.icon()) {
                    apps++;
                    if (suggested.size() < SUGGESTED) suggested.add(it);
                    else all.add(it);
                } else {
                    widgetItems.add(it);
                }
            }
            int widgets = widgetItems.size();
            boolean[] inTop = topBands(widgetItems);
            for (int i = 0; i < widgets; i++) (inTop[i] ? top : more).add(widgetItems.get(i));
            boolean single = apps <= SUGGESTED && more.isEmpty();
            String hint = single ? null : "Pull up for all " + apps + " apps and " + widgets + " widgets";
            return new AppsDrawerModel(suggested, top, all, more, apps, widgets, hint, single, apps + widgets == 0, "", apps >= SEARCH_MIN_APPS);
        }
        // Search filters apps only (the owner): icons whose name matches, hidden ones included.
        int visibleIcons = 0;
        for (Item it : items) {
            if (it.icon() && it.visible()) visibleIcons++;
            if (it.icon() && !it.widgetOnly && matches(it.name, q)) all.add(it);
        }
        return new AppsDrawerModel(suggested, top, all, more, all.size(), 0, null, false, all.isEmpty(), q, visibleIcons >= SEARCH_MIN_APPS);
    }

    /**
     * Which widgets are in the top: the widget-only packing's whole bands from the first until they hold at least
     * {@link #TOP_WIDGETS} widgets (at least one band).
     */
    static boolean[] topBands(List<Item> widgets) {
        boolean[] out = new boolean[widgets.size()];
        if (widgets.isEmpty()) return out;
        int[][] spans = new int[widgets.size()][];
        for (int i = 0; i < spans.length; i++) {
            AppManifest.Size s = widgets.get(i).size != null ? widgets.get(i).size : AppManifest.Size.S;
            spans[i] = new int[]{s.columns, s.rows};
        }
        List<GridPacker.Placement> placed = GridPacker.pack(spans, COLUMNS);
        List<int[]> bands = GridPacker.bandsOf(placed);
        int held = 0;
        for (int[] band : bands) {
            for (int i = 0; i < placed.size(); i++) {
                GridPacker.Placement p = placed.get(i);
                if (p.row >= band[0] && p.row <= band[1]) {
                    out[i] = true;
                    held++;
                }
            }
            if (held >= TOP_WIDGETS) break;
        }
        return out;
    }

    /**
     * The widgets that get a live page in the drawer (iOS {@code RelayAppsDrawerModel.liveWidgets}): the first
     * {@link #MAX_LIVE_WIDGETS} of {@code widgets} (the widgets shown at the detent, in drawer order: the top bands at
     * half, then More at full) whose key is in {@code liveCapable} (interactive and rendered by a web page; a picture tap
     * cannot reach their controls). Keys in order, each once.
     */
    /**
     * The widgets of {@code appId} among {@code widgets} (keys {@code widget:<app>/<widget>}): their pictures are made
     * again when the app gets a new head or new data while the drawer is open (2026-12-08: they kept the old head's).
     */
    public static List<String> widgetKeysOf(List<Item> widgets, String appId) {
        List<String> out = new ArrayList<>();
        if (appId == null || appId.isEmpty()) return out;
        String prefix = "widget:" + appId + "/";
        for (Item i : widgets) {
            if (i != null && i.kind == Kind.WIDGET && i.key.startsWith(prefix) && !out.contains(i.key)) out.add(i.key);
        }
        return out;
    }

    public static List<String> liveWidgets(List<Item> widgets, java.util.Set<String> liveCapable) {
        return liveWidgets(widgets, liveCapable, null);
    }

    /**
     * {@link #liveWidgets(List, java.util.Set)} with {@code promoted} first (most recent first): interactive widgets the
     * person touched while they showed only their picture (past the cap, or not ready yet), as the Apps tab promotes
     * them. A promoted key counts only while it is among {@code widgets} and live-capable; at the cap the last of the
     * rule's own picks goes.
     */
    public static List<String> liveWidgets(List<Item> widgets, java.util.Set<String> liveCapable, List<String> promoted) {
        return liveWidgets(widgets, liveCapable, promoted, null);
    }

    /**
     * As above, with the widgets {@code onScreen} now (the list at rest) right after the promoted ones, before the rest in
     * drawer order (iOS {@code RelayAppsDrawerLiveWidgets.liveKeys(onScreen:)}, QA 2026-12-14: a fifth interactive widget
     * scrolled to showed its picture, and the first tap on its button did nothing).
     */
    public static List<String> liveWidgets(List<Item> widgets, java.util.Set<String> liveCapable, List<String> promoted, java.util.Set<String> onScreen) {
        return liveWidgets(widgets, liveCapable, liveCapable, promoted, onScreen, MAX_LIVE_WIDGETS);
    }

    /**
     * The owner's single-hand watch read 19:05 in the drawer at 21:00 (2026-12-21; iOS
     * {@code RelayAppsDrawerLiveWidgets.liveKeys}): a picture is a moment, so every widget drawn by a web page
     * ({@code web}) may get a live page, not only the interactive ones. Order: {@code promoted}, then the tiles
     * {@code onScreen}, then the rest in drawer order; within each of the last two, {@code interactive} ones first (a
     * picture of them does nothing at a tap). At most {@code limit} ({@link #liveLimit}). Keys in order, each once.
     */
    public static List<String> liveWidgets(List<Item> widgets, java.util.Set<String> web, java.util.Set<String> interactive,
                                           List<String> promoted, java.util.Set<String> onScreen, int limit) {
        List<String> out = new ArrayList<String>();
        if (widgets == null || web == null) return out;
        java.util.Set<String> shown = new java.util.HashSet<String>();
        for (Item it : widgets) {
            if (it != null && it.kind == Kind.WIDGET && web.contains(it.key)) shown.add(it.key);
        }
        if (promoted != null) {
            for (String key : promoted) {
                if (out.size() >= limit) break;
                if (key != null && shown.contains(key) && !out.contains(key)) out.add(key);
            }
        }
        // On screen (interactive, then the others), then the rest (interactive, then the others).
        for (int pass = 0; pass < 4; pass++) {
            boolean visiblePass = pass < 2;
            boolean interactivePass = pass % 2 == 0;
            if (visiblePass && onScreen == null) continue;
            for (Item it : widgets) {
                if (out.size() >= limit) break;
                if (it == null || !shown.contains(it.key) || out.contains(it.key)) continue;
                if (visiblePass && !onScreen.contains(it.key)) continue;
                boolean isInteractive = interactive != null && interactive.contains(it.key);
                if (isInteractive != interactivePass) continue;
                out.add(it.key);
            }
        }
        return out;
    }

    /** "Search N apps" (the visible icons). */
    public String searchPlaceholder() {
        return "Search " + appCount + (appCount == 1 ? " app" : " apps");
    }

    private static boolean matches(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }
}
