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
 * items. Without a query: "Suggested" is the first 8 icons (the Browser counts as an app), the top widgets the first 2
 * widgets, "All apps" and "More widgets" the rest in the same order; the hint says "Pull up for all N apps and M
 * widgets" unless everything fits (≤ 8 apps and ≤ 2 widgets: one detent, no hint). With a query (trimmed,
 * case-insensitive substring): icons whose name matches, hidden ones
 * included, in list order, in "All apps" (search filters apps only). The search field shows only with at least 17
 * visible icons ({@link #SEARCH_MIN_APPS}).
 */
public final class AppsDrawerModel {
    public static final int SUGGESTED = 8;
    public static final int TOP_WIDGETS = 2;
    /** Search shows at full with at least this many visible icons (the owner; the fixture's search_min_apps; the Browser
     * counts, hidden and relevance-hidden ones do not). */
    public static final int SEARCH_MIN_APPS = 17;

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

        public Item(String key, Kind kind, String name, String app, boolean hiddenIcon, boolean relevanceHidden, Object tag) {
            this(key, kind, name, app, hiddenIcon, relevanceHidden, tag, false);
        }

        public Item(String key, Kind kind, String name, String app, boolean hiddenIcon, boolean relevanceHidden, Object tag, boolean widgetOnly) {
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
            int apps = 0, widgets = 0;
            for (Item it : items) {
                if (!it.visible()) continue;
                if (it.icon()) {
                    apps++;
                    if (suggested.size() < SUGGESTED) suggested.add(it);
                    else all.add(it);
                } else {
                    widgets++;
                    if (top.size() < TOP_WIDGETS) top.add(it);
                    else more.add(it);
                }
            }
            boolean single = apps <= SUGGESTED && widgets <= TOP_WIDGETS;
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

    /** "Search N apps" (the visible icons). */
    public String searchPlaceholder() {
        return "Search " + appCount + (appCount == 1 ? " app" : " apps");
    }

    private static boolean matches(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }
}
