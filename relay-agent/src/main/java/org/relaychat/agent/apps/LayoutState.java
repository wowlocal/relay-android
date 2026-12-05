package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The Apps tab's order, kept on the device ({@code relay-apps/<account>/layout.json}; iOS {@code RelayAppsLayoutState}):
 * the items in order with each widget's size, the widgets the person removed, the widgets added since their app was
 * last opened ("fresh", the NEW badge), and every app's widgets as its head declares them (so the tab never reads a
 * version's files to lay itself out). New apps and widgets go in at the top once (after the Browser) and then stay
 * where they are. Not thread-safe: the apps lane owns it.
 *
 * <p>A widget-only app ({@code "page": false}, docs/relay/AGENT-BROWSER.md §20) has no icon item while one of its
 * widgets is on the tab; when none is (the person removed them all), its icon comes back as a fallback (a tap shows
 * its widgets again, its menu has Show Widget ▸ and Delete), and goes away when one of its widgets is shown again.
 *
 * <p>Hidden app icons (docs/relay/AGENT-BROWSER.md §21): an app with a page can have its icon hidden too: by the person
 * on this device ({@link #iconChoice}, Hide Icon / Show Icon), else by the bot's app record ({@code show_icon}, kept in
 * {@link #botShowIcon} from the list), else by its relay.json ({@code show_icon}), first that says something wins
 * ({@link #iconHidden}). The same safety as the widget-only fallback holds: an app's icon is on the tab whenever none of
 * its widgets is (removing the last one puts the icon where it was; that icon opens the app as usual). An icon shown
 * again goes right after the app's last widget on the tab (else at the top, after the Browser).
 */
public final class LayoutState {
    /** One app's widgets as a version declares them. */
    public static final class AppWidgets {
        public final String version;
        public final List<AppManifest.Widget> widgets;
        /** The version's {@code relay.json} {@code page} (false: a widget-only app); absent in the file = true. */
        public final boolean page;
        /** {@link AppManifest#PARSER_REVISION} of the parse (0: before revisions); an older one is read again. */
        public final int parser;
        /** The version's {@code relay.json} {@code show_icon}; absent in the file = true. */
        public final boolean showIcon;
        /** The version's {@code relay.json} {@code open_mode} (expand / fullscreen); null: by the tile. */
        public final String openMode;
        /** The version's {@code relay.json} {@code card_height} (dp, 240…900); null: the default card. */
        public final Double cardHeight;

        public AppWidgets(String version, List<AppManifest.Widget> widgets) {
            this(version, widgets, true, AppManifest.PARSER_REVISION);
        }

        public AppWidgets(String version, List<AppManifest.Widget> widgets, boolean page, int parser) {
            this(version, widgets, page, true, parser);
        }

        public AppWidgets(String version, List<AppManifest.Widget> widgets, boolean page, boolean showIcon, int parser) {
            this(version, widgets, page, showIcon, parser, null, null);
        }

        public AppWidgets(String version, List<AppManifest.Widget> widgets, boolean page, boolean showIcon, int parser, String openMode,
                          Double cardHeight) {
            this.version = version;
            this.widgets = new ArrayList<AppManifest.Widget>(widgets);
            this.page = page;
            this.showIcon = showIcon;
            this.parser = parser;
            this.openMode = AppManifest.openMode(openMode);
            this.cardHeight = cardHeight;
        }
    }

    /** An app as {@link #reconcile} needs it. */
    public static final class AppRef {
        public final String id;
        public final long updatedAt;
        /** The bot's app record's {@code show_icon} ({@link AppSummary#showIcon}); null: not set. */
        public final Boolean showIcon;
        /** The bot's app record's {@code open_mode} ({@link AppSummary#openMode}); null: not set. */
        public final String openMode;

        public AppRef(String id, long updatedAt) {
            this(id, updatedAt, null);
        }

        public AppRef(String id, long updatedAt, Boolean showIcon) {
            this(id, updatedAt, showIcon, null);
        }

        public AppRef(String id, long updatedAt, Boolean showIcon, String openMode) {
            this.id = id;
            this.updatedAt = updatedAt;
            this.showIcon = showIcon;
            this.openMode = AppManifest.openMode(openMode);
        }
    }

    public final List<GridItem> items = new ArrayList<GridItem>();
    /** {@code <app>/<widget>} the person removed (Remove Widget); Show Widget brings one back. */
    public final TreeSet<String> removed = new TreeSet<String>();
    /** Widgets added since the person last opened their app (the NEW badge on the tile). */
    public final TreeSet<String> fresh = new TreeSet<String>();
    public final TreeMap<String, AppWidgets> manifests = new TreeMap<String, AppWidgets>();
    /** The person's Hide Icon / Show Icon on this device: false hidden, true shown; absent: no choice. */
    public final TreeMap<String, Boolean> iconChoice = new TreeMap<String, Boolean>();
    /** The bot's app records' {@code show_icon} as the last list said (set only), kept by {@link #reconcile}. */
    public final TreeMap<String, Boolean> botShowIcon = new TreeMap<String, Boolean>();
    /**
     * The person's Tap Opens ▸ Card / Full Screen per app on this device ({@link AppManifest#OPEN_EXPAND} /
     * {@link AppManifest#OPEN_FULLSCREEN}); absent: the bot's record, the manifest's, the tile's default (docs
     * relay-apps-layout.md).
     */
    public final TreeMap<String, String> openModeChoice = new TreeMap<String, String>();
    /** The bot's app records' {@code open_mode} as the last list said (set only); a changed value drops the choice. */
    public final TreeMap<String, String> botOpenMode = new TreeMap<String, String>();
    /**
     * The open modes of the layout revisions applied on this device ({@link BotLayout#openModes}; "A screen per
     * device"): after the person's choice, before the bot's record.
     */
    public final TreeMap<String, String> layoutOpenMode = new TreeMap<String, String>();
    /** The applied revision said {@code widgets_first}: the tab shows widgets first, then icons ({@link #displayItems}). */
    public boolean widgetsFirst;
    /** Per bot, the layout revision this device applied last ({@link BotLayout#rev}). */
    public final TreeMap<String, Integer> appliedLayoutRevs = new TreeMap<String, Integer>();
    /**
     * Per bot: the person changed the tab after that bot's last revision was applied (reported to the bots). A change
     * sets it for every bot with an applied revision; applying bot X's revision clears only X's.
     */
    public final TreeMap<String, Boolean> changedSinceLayouts = new TreeMap<String, Boolean>();

    /** Any bot's flag is set (the report's {@code changed}). */
    public boolean changedSinceLayout() {
        for (Boolean b : changedSinceLayouts.values()) if (b) return true;
        return false;
    }

    /** A change the person made: kept until each bot's next revision. False when no layout was applied yet. */
    public boolean markPersonChanged() {
        if (appliedLayoutRevs.isEmpty()) return false;
        for (String bot : appliedLayoutRevs.keySet()) changedSinceLayouts.put(bot, true);
        return true;
    }

    /**
     * Brings the items in step with the apps and their widgets. {@code apps}: newest first (the order new ones take).
     * True when anything changed.
     */
    public boolean reconcile(List<AppRef> apps) {
        String before = Util.toJson(toJson());
        TreeSet<String> ids = new TreeSet<String>();
        for (AppRef a : apps) ids.add(a.id);
        boolean firstLaunch = items.isEmpty();
        // Apps and widgets that are gone.
        for (Iterator<GridItem> it = items.iterator(); it.hasNext(); ) {
            GridItem item = it.next();
            if (item.type == GridItem.Type.APP && !ids.contains(item.app)) {
                it.remove();
            } else if (item.type == GridItem.Type.WIDGET) {
                AppManifest.Widget spec = ids.contains(item.app) ? widget(item.app, item.widget) : null;
                if (spec == null || removed.contains(item.widgetKey()) || spec.sizes.isEmpty()) it.remove();
            }
        }
        manifests.keySet().retainAll(ids);
        iconChoice.keySet().retainAll(ids);
        openModeChoice.keySet().retainAll(ids);
        layoutOpenMode.keySet().retainAll(ids);
        // The bot's record: a show_icon or open_mode that changed since the last list is the bot's newer instruction,
        // so the choice on this device for that app (the person's, or a layout's) goes (docs relay-apps-layout.md).
        TreeMap<String, Boolean> nextShowIcon = new TreeMap<String, Boolean>();
        TreeMap<String, String> nextOpenMode = new TreeMap<String, String>();
        for (AppRef a : apps) {
            if (a.showIcon != null) nextShowIcon.put(a.id, a.showIcon);
            if (a.openMode != null) nextOpenMode.put(a.id, a.openMode);
        }
        setBotShowIcon(nextShowIcon);
        setBotOpenMode(nextOpenMode);
        for (Iterator<String> it = removed.iterator(); it.hasNext(); ) {
            String key = it.next();
            int slash = key.indexOf('/');
            if (!ids.contains(slash < 0 ? key : key.substring(0, slash))) it.remove();
        }
        for (Iterator<String> it = fresh.iterator(); it.hasNext(); ) {
            if (indexOfWidget(it.next()) < 0) it.remove();
        }
        // A size the widget no longer declares falls back to its default.
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);
            if (item.type != GridItem.Type.WIDGET) continue;
            AppManifest.Widget spec = widget(item.app, item.widget);
            if (spec != null && !spec.sizes.contains(item.size)) {
                items.set(i, GridItem.widget(item.app, item.widget, spec.defaultSize));
            }
        }
        if (!items.contains(GridItem.BROWSER)) {
            items.add(0, GridItem.BROWSER);
        }
        // New things go in at the top, after the Browser: the newest app's tiles first, each app's widgets before its
        // icon. On the first launch (no layout yet) the order is newest first.
        List<GridItem> inserted = new ArrayList<GridItem>();
        for (AppRef app : apps) {
            AppWidgets declared = manifests.get(app.id);
            if (declared != null) {
                for (AppManifest.Widget spec : declared.widgets) {
                    String key = app.id + "/" + spec.id;
                    if (removed.contains(key) || indexOfWidget(key) >= 0 || containsWidget(inserted, key)) continue;
                    inserted.add(GridItem.widget(app.id, spec.id, spec.defaultSize));
                    if (!firstLaunch) fresh.add(key);
                }
            }
            // A new app's icon goes after its new widgets. An app already on the tab with widgets gets its icon back
            // (shown again, or a page again) right after its last widget: placeIcon below.
            boolean icon = !iconHidden(app.id) || (!hasStandInIn(items, app.id) && !hasStandInIn(inserted, app.id));
            if (icon && !hasWidgetIn(items, app.id) && !items.contains(GridItem.app(app.id)) && !inserted.contains(GridItem.app(app.id))) {
                inserted.add(GridItem.app(app.id));
            }
        }
        if (!inserted.isEmpty()) {
            // The top: after the Browser while it is first, else the very first place (a bot placed the Browser lower).
            items.addAll(topIndex(), inserted);
        }
        // An app whose icon is hidden (widget-only, or show_icon false) keeps no icon while one of its widgets is on the
        // tab; one shown again comes back after its last widget.
        for (AppRef app : apps) placeIcon(app.id);
        return !before.equals(Util.toJson(toJson()));
    }

    /**
     * The app's icon item in step with {@link #iconHidden} and the safety: gone when hidden and one of its widgets is
     * on the tab; else there (when missing: right after its last widget, else at the top after the Browser).
     */
    private void placeIcon(String app) {
        placeIcon(app, -1);
    }

    /** As {@link #placeIcon(String)}; a missing icon goes at {@code preferred} (≥ 0, after the Browser) when given. */
    private void placeIcon(String app, int preferred) {
        GridItem icon = GridItem.app(app);
        boolean want = !iconHidden(app) || !hasStandInIn(items, app);
        if (!want) {
            items.remove(icon);
        } else if (!items.contains(icon)) {
            int top = topIndex();
            int at = top;
            for (int i = 0; i < items.size(); i++) {
                GridItem item = items.get(i);
                if (item.type == GridItem.Type.WIDGET && item.app.equals(app)) at = Math.max(at, i + 1);
            }
            if (preferred >= 0) at = Math.max(top, preferred);
            items.add(Math.min(at, items.size()), icon);
        }
    }

    /**
     * The app's icon is off the tab while one of its widgets is there: a widget-only app (always; the person's choice
     * does not apply), else the person's choice, else the bot's record, else relay.json's {@code show_icon}, else shown.
     */
    public boolean iconHidden(String app) {
        return !hasPage(app) || !showIconSetting(app);
    }

    /** The first of the person's choice, the bot's record, relay.json's {@code show_icon}, true. */
    public boolean showIconSetting(String app) {
        Boolean choice = iconChoice.get(app);
        if (choice != null) return choice;
        Boolean bot = botShowIcon.get(app);
        if (bot != null) return bot;
        return manifestShowIcon(app);
    }

    /** relay.json's {@code show_icon} in the head read (true when not read yet). */
    public boolean manifestShowIcon(String app) {
        AppWidgets w = manifests.get(app);
        return w == null || w.showIcon;
    }

    /** One of the app's widgets is on the tab. */
    public boolean hasWidgetOnTab(String app) {
        return hasWidgetIn(items, app);
    }

    /**
     * A widget of the app that stands in for its icon is on the tab: for an app with a page, one that opens the app
     * (not {@code "opens": false}); for a widget-only app, any (its icon would only bring the widgets back).
     */
    public boolean hasIconStandInOnTab(String app) {
        return hasStandInIn(items, app);
    }

    /** The icon's menu offers Hide Icon: an app with a page and a widget on the tab that opens it (else hiding does nothing). */
    public boolean canHideIcon(String app) {
        return hasPage(app) && hasIconStandInOnTab(app);
    }

    /** A widget's menu offers Show Icon (and Open <app>): an app with a page whose icon is hidden. */
    public boolean canShowIcon(String app) {
        return hasPage(app) && iconHidden(app);
    }

    /**
     * The person's Hide Icon ({@code false}), Show Icon ({@code true}) or no choice ({@code null}, the bot's record and
     * relay.json decide again); the icon follows at once. A widget-only app has no choice: false, nothing changed.
     * True when the choice or the items changed.
     */
    public boolean setIconChoice(String app, Boolean shown) {
        if (!hasPage(app)) return false;
        String before = Util.toJson(toJson());
        if (shown == null) {
            iconChoice.remove(app);
        } else {
            iconChoice.put(app, shown);
        }
        if (manifests.containsKey(app) || items.contains(GridItem.app(app)) || hasWidgetIn(items, app)) placeIcon(app);
        return !before.equals(Util.toJson(toJson()));
    }

    /** False for a widget-only app ({@code "page": false} in its head); true when its head is not known yet. */
    public boolean hasPage(String app) {
        AppWidgets w = manifests.get(app);
        return w == null || w.page;
    }

    /** The app's icon on the tab is the widget-only fallback (none of its widgets is on the tab). */
    public boolean isFallbackIcon(String app) {
        return !hasPage(app) && items.contains(GridItem.app(app));
    }

    /** The app's widgets that are not on the tab (Show Widget ▸), in declared order. */
    public List<AppManifest.Widget> hiddenWidgets(String app) {
        List<AppManifest.Widget> out = new ArrayList<AppManifest.Widget>();
        for (AppManifest.Widget w : widgets(app)) {
            if (indexOfWidget(app + "/" + w.id) < 0) out.add(w);
        }
        return out;
    }

    private boolean hasStandInIn(List<GridItem> list, String app) {
        boolean page = hasPage(app);
        for (GridItem item : list) {
            if (item.type != GridItem.Type.WIDGET || !item.app.equals(app)) continue;
            if (!page) return true;
            AppManifest.Widget spec = widget(app, item.widget);
            if (spec == null || spec.opens) return true;
        }
        return false;
    }

    private static boolean hasWidgetIn(List<GridItem> list, String app) {
        for (GridItem item : list) {
            if (item.type == GridItem.Type.WIDGET && item.app.equals(app)) return true;
        }
        return false;
    }

    public List<AppManifest.Widget> widgets(String app) {
        AppWidgets w = manifests.get(app);
        return w != null ? w.widgets : new ArrayList<AppManifest.Widget>();
    }

    public AppManifest.Widget widget(String app, String widget) {
        for (AppManifest.Widget w : widgets(app)) {
            if (w.id.equals(widget)) return w;
        }
        return null;
    }

    /** The person's Size menu. */
    public void setSize(String app, String widget, AppManifest.Size size) {
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);
            if (item.type == GridItem.Type.WIDGET && item.app.equals(app) && item.widget.equals(widget)) {
                items.set(i, GridItem.widget(app, widget, size));
            }
        }
    }

    public void removeWidget(String app, String widget) {
        String key = app + "/" + widget;
        removed.add(key);
        fresh.remove(key);
        int at = -1;
        for (int i = items.size() - 1; i >= 0; i--) {
            if (key.equals(items.get(i).widgetKey())) {
                items.remove(i);
                at = i;
            }
        }
        // The last widget of an app whose icon is hidden gone (widget-only, or show_icon false): its icon comes back
        // where the widget was, so the person can still reach the app (a widget-only app's: get the widgets back with a
        // tap or Show Widget ▸; an app with a page's: a normal icon that opens it), or delete it.
        if (iconHidden(app) && manifests.containsKey(app) && !hasStandInIn(items, app) && !items.contains(GridItem.app(app))) {
            int top = topIndex();
            items.add(Math.min(items.size(), Math.max(at >= 0 ? at : top, top)), GridItem.app(app));
        }
    }

    /** Show Widget: back at the top, at its default size (the fallback icon of an app whose icon is hidden goes). */
    public void showWidget(String app, String widget) {
        String key = app + "/" + widget;
        removed.remove(key);
        AppManifest.Widget spec = widget(app, widget);
        if (spec == null || indexOfWidget(key) >= 0) {
            return;
        }
        items.add(topIndex(), GridItem.widget(app, widget, spec.defaultSize));
        if (iconHidden(app) && hasStandInIn(items, app)) items.remove(GridItem.app(app));
    }

    /**
     * A tap on a widget-only app's fallback icon: every widget of the app that is not on the tab comes back (as Show
     * Widget for each, in declared order at the top). True when any did.
     */
    public boolean showAllWidgets(String app) {
        List<AppManifest.Widget> hidden = hiddenWidgets(app);
        for (int i = hidden.size() - 1; i >= 0; i--) showWidget(app, hidden.get(i).id);
        return !hidden.isEmpty();
    }

    /** The person opened the app: its widgets are no longer new. */
    public boolean markSeen(String app) {
        boolean changed = false;
        for (Iterator<String> it = fresh.iterator(); it.hasNext(); ) {
            if (it.next().startsWith(app + "/")) {
                it.remove();
                changed = true;
            }
        }
        return changed;
    }

    public boolean hasFresh(String app) {
        for (String key : fresh) {
            if (key.startsWith(app + "/")) return true;
        }
        return false;
    }

    private int indexOfWidget(String key) {
        for (int i = 0; i < items.size(); i++) {
            if (key.equals(items.get(i).widgetKey())) return i;
        }
        return -1;
    }

    private static boolean containsWidget(List<GridItem> list, String key) {
        for (GridItem item : list) {
            if (key.equals(item.widgetKey())) return true;
        }
        return false;
    }

    // MARK: The bot's record (show_icon, open_mode)

    /**
     * The bots' {@code show_icon} per app from the list (absent: not set). A value that changed since the last list
     * drops the choice on this device for that app (the person's, or a layout's): a layout never shadows show_icon.
     * The icons are placed by {@link #reconcile} after it.
     */
    public void setBotShowIcon(Map<String, Boolean> values) {
        TreeSet<String> changed = new TreeSet<String>(botShowIcon.keySet());
        changed.addAll(values.keySet());
        for (String app : changed) {
            Boolean before = botShowIcon.get(app), after = values.get(app);
            if (before == null ? after != null : !before.equals(after)) iconChoice.remove(app);
        }
        botShowIcon.clear();
        botShowIcon.putAll(values);
    }

    /**
     * The bots' {@code open_mode} per app from the list (absent: not set; values other than the two modes ignored). A
     * value that changed since the last list drops the person's choice for that app: the bot's newer instruction wins.
     */
    public void setBotOpenMode(Map<String, String> values) {
        TreeMap<String, String> next = new TreeMap<String, String>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            String mode = AppManifest.openMode(e.getValue());
            if (mode != null) next.put(e.getKey(), mode);
        }
        TreeSet<String> changed = new TreeSet<String>(botOpenMode.keySet());
        changed.addAll(next.keySet());
        for (String app : changed) {
            String before = botOpenMode.get(app), after = next.get(app);
            if (before == null ? after != null : !before.equals(after)) openModeChoice.remove(app);
        }
        botOpenMode.clear();
        botOpenMode.putAll(next);
    }

    // MARK: Open mode (docs relay-apps-layout.md)

    /**
     * What a tap on one of the app's tiles does ({@link AppManifest#OPEN_EXPAND} or {@link AppManifest#OPEN_FULLSCREEN}):
     * the person's choice on this device (Tap Opens), else the bot's on the app's record ({@code open_mode}), else the
     * manifest's {@code open_mode}, else by the tile: a widget expands in place, an icon opens full screen.
     */
    public String openMode(String app, boolean icon) {
        String choice = openModeChoice.get(app);
        if (choice != null) return choice;
        String revision = layoutOpenMode.get(app);
        if (revision != null) return revision;
        String bot = botOpenMode.get(app);
        if (bot != null) return bot;
        AppWidgets w = manifests.get(app);
        if (w != null && w.openMode != null) return w.openMode;
        return icon ? AppManifest.OPEN_FULLSCREEN : AppManifest.OPEN_EXPAND;
    }

    /** The person's Tap Opens ▸ Card / Full Screen ({@code null}: the bot's and the manifest's again). True when it changed. */
    public boolean setOpenModeChoice(String app, String mode) {
        String m = AppManifest.openMode(mode);
        String before = openModeChoice.get(app);
        if (m == null) {
            openModeChoice.remove(app);
        } else {
            openModeChoice.put(app, m);
        }
        return before == null ? m != null : !before.equals(m);
    }

    /** relay.json's {@code card_height} of the head read (dp), or null. */
    public Double cardHeight(String app) {
        AppWidgets w = manifests.get(app);
        return w != null ? w.cardHeight : null;
    }

    // MARK: The person's order

    /** Moves the tile at {@code from} to {@code to} (indices of {@link #items}): Move to Top. True when it moved. */
    public boolean move(int from, int to) {
        if (from == to || from < 0 || to < 0 || from >= items.size() || to >= items.size()) return false;
        GridItem item = items.remove(from);
        items.add(to, item);
        return true;
    }

    /**
     * The top of the tab: right after the Browser while it is first (where it stays unless a bot placed it), else the very
     * first place. Where Move to Top puts a tile, and where new apps and widgets, a widget shown again and an icon with
     * nowhere better go (so they never land mid-tab below the fold after a layout put the Browser lower).
     */
    public int topIndex() {
        return !items.isEmpty() && items.get(0).equals(GridItem.BROWSER) ? 1 : 0;
    }

    /** The index of the item (a widget at any size), or -1. */
    public int indexOf(GridItem item) {
        for (int i = 0; i < items.size(); i++) {
            GridItem it = items.get(i);
            if (it.equals(item) || (item.widgetKey() != null && item.widgetKey().equals(it.widgetKey()))) return i;
        }
        return -1;
    }

    /** The tile offers Move to Top: it is on the tab and not first after the Browser. */
    public boolean canMoveToTop(GridItem item) {
        return indexOf(item) > topIndex();
    }

    /** Move to Top. True when it moved. */
    public boolean moveToTop(GridItem item) {
        int from = indexOf(item);
        return from > topIndex() && move(from, topIndex());
    }

    // MARK: The bots' layouts (docs relay-apps-layout.md)

    /**
     * The bots' layout revisions this device has not applied yet and can apply now, oldest {@code set_at} first: newer
     * than the one applied for that bot, and every app of it that is on this device ({@code heads}: app → head) has its
     * head's manifest read (else its widgets would be unknown and skipped).
     */
    public List<BotLayout> applicable(List<BotLayout> layouts, Map<String, String> heads) {
        return applicable(layouts, heads, null, null);
    }

    /**
     * Per bot, the effective revision for this device: the most specific one that applies to it ({@code device:<id>},
     * then its {@code form}, then all; a newer rev breaks a tie), as {@link #applicable(List, Map)} then filters it.
     */
    public static List<BotLayout> effective(List<BotLayout> layouts, String deviceId, String form) {
        Map<String, BotLayout> best = new java.util.LinkedHashMap<String, BotLayout>();
        for (BotLayout layout : layouts) {
            int spec = layout.specificity(deviceId, form);
            if (spec == 0) continue;
            BotLayout have = best.get(layout.bot);
            int haveSpec = have != null ? have.specificity(deviceId, form) : 0;
            if (have == null || spec > haveSpec || (spec == haveSpec && layout.rev > have.rev)) best.put(layout.bot, layout);
        }
        return new ArrayList<BotLayout>(best.values());
    }

    /** As {@link #applicable(List, Map)}, of each bot's effective revision for this device ({@link #effective}). */
    public List<BotLayout> applicable(List<BotLayout> layouts, Map<String, String> heads, String deviceId, String form) {
        List<BotLayout> out = new ArrayList<BotLayout>();
        for (BotLayout layout : effective(layouts, deviceId, form)) {
            Integer applied = appliedLayoutRevs.get(layout.bot);
            if (layout.rev <= (applied != null ? applied : 0)) continue;
            boolean ready = true;
            for (String app : layout.apps) {
                String head = heads.get(app);
                AppWidgets w = manifests.get(app);
                if (head != null && (w == null || !head.equals(w.version))) ready = false;
            }
            if (ready) out.add(layout);
        }
        java.util.Collections.sort(out, new java.util.Comparator<BotLayout>() {
            @Override
            public int compare(BotLayout a, BotLayout b) {
                int c = Long.compare(a.setAt, b.setAt);
                return c != 0 ? c : a.bot.compareTo(b.bot);
            }
        });
        return out;
    }

    /**
     * Applies a bot's layout revision as if the person had arranged the tab that way (last writer wins): its
     * {@code tiles} in their order first (the Browser stays first unless the bot placed it), then every other tile in
     * its current order (the other bots' tiles, and this bot's tiles it names in neither list); its tiles' icons shown,
     * its widgets un-removed; its {@code hidden} widgets removed (and not fresh), its hidden icons hidden (an app with a
     * page none of whose shown widgets opens it keeps its icon, right after the named tiles). Tiles that are not on this
     * device (an app not pulled yet, a widget a newer version dropped) and duplicates are skipped; a size the widget
     * does not declare is its default. {@code apps}: the apps on the device.
     */
    public void apply(BotLayout layout, java.util.Set<String> apps) {
        // The revision's open modes and widgets_first (also an open-modes-only revision's).
        applyOpenModes(layout);
        if (layout.widgetsFirst != null) widgetsFirst = layout.widgetsFirst;
        Integer applied = appliedLayoutRevs.get(layout.bot);
        if (layout.tilesKept && (applied != null ? applied : 0) >= layout.baseRev) {
            // Open modes only: the arrangement stays as it is, and so does whether the person changed it. (A device
            // that has not applied the revision it is based on applies the tiles it carries, as any revision's.)
            appliedLayoutRevs.put(layout.bot, layout.rev);
            return;
        }
        List<GridItem> named = new ArrayList<GridItem>();
        for (BotLayout.Tile tile : layout.tiles) {
            GridItem item = gridItem(tile, apps);
            if (item == null || containsTile(named, item)) continue;
            named.add(item);
            if (item.type == GridItem.Type.APP) {
                iconChoice.put(item.app, true);
            } else if (item.type == GridItem.Type.WIDGET) {
                removed.remove(item.widgetKey());
            }
        }
        TreeSet<String> hiddenKeys = new TreeSet<String>();
        for (BotLayout.Tile tile : layout.hidden) {
            if (tile.app == null || !apps.contains(tile.app)) continue;
            if ("app".equals(tile.tile)) {
                if (hasPage(tile.app)) {
                    iconChoice.put(tile.app, false);
                    hiddenKeys.add("app:" + tile.app);
                }
            } else if ("widget".equals(tile.tile)) {
                if (tile.widget != null && widget(tile.app, tile.widget) != null) {
                    String key = tile.app + "/" + tile.widget;
                    removed.add(key);
                    fresh.remove(key);
                    hiddenKeys.add(key);
                }
            }
        }
        // Everything else stays in its order after the named tiles.
        List<GridItem> rest = new ArrayList<GridItem>();
        for (GridItem item : items) {
            if (containsTile(named, item)) continue;
            if (item.type == GridItem.Type.APP && hiddenKeys.contains("app:" + item.app)) continue;
            if (item.type == GridItem.Type.WIDGET && hiddenKeys.contains(item.widgetKey())) continue;
            rest.add(item);
        }
        items.clear();
        boolean browserPlaced = named.contains(GridItem.BROWSER);
        if (!browserPlaced) items.add(GridItem.BROWSER);
        items.addAll(named);
        for (GridItem item : rest) {
            if (!browserPlaced && item.equals(GridItem.BROWSER)) continue;
            items.add(item);
        }
        // An app whose icon must stay (nothing shown opens it) goes right after the named tiles (the layout's apps), or
        // where it would anyway.
        int afterNamed = named.size() + (browserPlaced ? 0 : 1);
        TreeSet<String> ruled = new TreeSet<String>(layout.apps);
        for (String app : new ArrayList<String>(manifests.keySet())) {
            if (apps.contains(app)) placeIcon(app, ruled.contains(app) ? afterNamed : -1);
        }
        appliedLayoutRevs.put(layout.bot, layout.rev);
        changedSinceLayouts.put(layout.bot, false);
    }

    /**
     * The revision's {@code open_modes} become the layer for the bot's apps (its {@code apps} and the apps it names): a
     * mode it does not give is cleared (the person's choice stays). A new mode that differs from the layer's drops the
     * person's choice for that app (as with the record).
     */
    private void applyOpenModes(BotLayout layout) {
        TreeSet<String> ruled = new TreeSet<String>(layout.apps);
        ruled.addAll(layout.openModes.keySet());
        for (String app : ruled) {
            String before = layoutOpenMode.get(app), after = layout.openModes.get(app);
            if (before == null ? after == null : before.equals(after)) continue;
            if (after == null) {
                // Cleared: the record's mode again; the person's choice stays (only a new mode drops it).
                layoutOpenMode.remove(app);
            } else {
                layoutOpenMode.put(app, after);
                openModeChoice.remove(app);
            }
        }
    }

    /**
     * The tab's order as shown: the items, or with {@link #widgetsFirst} the widgets first and then the icons (the
     * Browser among them), each group in its order.
     */
    public List<GridItem> displayItems() {
        return displayOrder(items, widgetsFirst);
    }

    public static List<GridItem> displayOrder(List<GridItem> items, boolean widgetsFirst) {
        List<GridItem> out = new ArrayList<GridItem>(items);
        if (!widgetsFirst) return out;
        out.clear();
        for (GridItem i : items) if (i.type == GridItem.Type.WIDGET) out.add(i);
        for (GridItem i : items) if (i.type != GridItem.Type.WIDGET) out.add(i);
        return out;
    }

    private GridItem gridItem(BotLayout.Tile tile, java.util.Set<String> apps) {
        if ("browser".equals(tile.tile)) return GridItem.BROWSER;
        if (tile.app == null || !apps.contains(tile.app)) return null;
        if ("app".equals(tile.tile)) {
            return hasPage(tile.app) ? GridItem.app(tile.app) : null;
        }
        if ("widget".equals(tile.tile) && tile.widget != null) {
            AppManifest.Widget spec = widget(tile.app, tile.widget);
            if (spec == null || spec.sizes.isEmpty()) return null;
            AppManifest.Size size = AppManifest.Size.of(tile.size);
            return GridItem.widget(tile.app, tile.widget, size != null && spec.sizes.contains(size) ? size : spec.defaultSize);
        }
        return null;
    }

    /** The item, or the same widget at another size, is in the list. */
    private static boolean containsTile(List<GridItem> list, GridItem item) {
        for (GridItem it : list) {
            if (it.equals(item) || (item.widgetKey() != null && item.widgetKey().equals(it.widgetKey()))) return true;
        }
        return false;
    }

    /** The tab as the device reports it to the bots ({@code PUT /v1/layout/device}). */
    public List<BotLayout.Tile> reportTiles() {
        // The stored order (as iOS): the bot reads it back and may PUT it again; widgets_first is how it is shown.
        List<BotLayout.Tile> out = new ArrayList<BotLayout.Tile>();
        for (GridItem item : items) {
            switch (item.type) {
                case BROWSER:
                    out.add(BotLayout.Tile.browser());
                    break;
                case APP:
                    out.add(BotLayout.Tile.app(item.app));
                    break;
                default:
                    out.add(BotLayout.Tile.widget(item.app, item.widget, item.size.wire));
                    break;
            }
        }
        return out;
    }

    public List<String> debugNames() {
        List<String> out = new ArrayList<String>();
        for (GridItem item : items) out.add(item.debugName());
        return out;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("version", 1);
        JsonArray a = new JsonArray();
        for (GridItem item : items) a.add(item.toJson());
        o.add("items", a);
        JsonArray r = new JsonArray();
        for (String key : removed) r.add(key);
        o.add("removed", r);
        JsonArray f = new JsonArray();
        for (String key : fresh) f.add(key);
        o.add("fresh", f);
        JsonObject m = new JsonObject();
        for (Map.Entry<String, AppWidgets> e : manifests.entrySet()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("version", e.getValue().version);
            entry.addProperty("parser", e.getValue().parser);
            if (!e.getValue().page) entry.addProperty("page", false); // absent = true (older files)
            if (!e.getValue().showIcon) entry.addProperty("showIcon", false); // absent = true (older files)
            if (e.getValue().openMode != null) entry.addProperty("openMode", e.getValue().openMode);
            if (e.getValue().cardHeight != null) entry.addProperty("cardHeight", e.getValue().cardHeight);
            JsonArray w = new JsonArray();
            for (AppManifest.Widget spec : e.getValue().widgets) w.add(spec.toJson());
            entry.add("widgets", w);
            m.add(e.getKey(), entry);
        }
        o.add("manifests", m);
        // Hidden app icons (absent in older files: no choice, no bot record).
        if (!iconChoice.isEmpty()) o.add("iconChoice", bools(iconChoice));
        if (!botShowIcon.isEmpty()) o.add("botShowIcon", bools(botShowIcon));
        // Open modes and the bots' layouts (docs relay-apps-layout.md; absent in older files).
        if (!openModeChoice.isEmpty()) o.add("openModeChoice", strings(openModeChoice));
        if (!botOpenMode.isEmpty()) o.add("botOpenMode", strings(botOpenMode));
        if (!layoutOpenMode.isEmpty()) o.add("layoutOpenMode", strings(layoutOpenMode));
        if (widgetsFirst) o.addProperty("widgetsFirst", true);
        if (!appliedLayoutRevs.isEmpty()) {
            JsonObject revs = new JsonObject();
            for (Map.Entry<String, Integer> e : appliedLayoutRevs.entrySet()) revs.addProperty(e.getKey(), e.getValue());
            o.add("appliedLayoutRevs", revs);
            o.add("changedSinceLayouts", bools(changedSinceLayouts));
        }
        return o;
    }

    private static JsonObject strings(Map<String, String> map) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, String> e : map.entrySet()) o.addProperty(e.getKey(), e.getValue());
        return o;
    }

    private static void modes(JsonElement e, Map<String, String> into) {
        if (e == null || !e.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> v : e.getAsJsonObject().entrySet()) {
            String mode = v.getValue().isJsonPrimitive() ? AppManifest.openMode(v.getValue().getAsString()) : null;
            if (mode != null) into.put(v.getKey(), mode);
        }
    }

    private static JsonObject bools(Map<String, Boolean> map) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Boolean> e : map.entrySet()) o.addProperty(e.getKey(), e.getValue());
        return o;
    }

    private static void bools(JsonElement e, Map<String, Boolean> into) {
        if (e == null || !e.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> v : e.getAsJsonObject().entrySet()) {
            Boolean b = AppManifest.jsonBool(v.getValue());
            if (b != null) into.put(v.getKey(), b);
        }
    }

    /** The saved form; an empty state when it is not one. */
    public static LayoutState fromJson(JsonObject o) {
        LayoutState state = new LayoutState();
        if (o == null) {
            return state;
        }
        JsonElement items = o.get("items");
        if (items != null && items.isJsonArray()) {
            for (JsonElement e : items.getAsJsonArray()) {
                GridItem item = e.isJsonObject() ? GridItem.fromJson(e.getAsJsonObject()) : null;
                if (item != null && !state.items.contains(item)) state.items.add(item);
            }
        }
        strings(o.get("removed"), state.removed);
        strings(o.get("fresh"), state.fresh);
        JsonElement m = o.get("manifests");
        if (m != null && m.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : m.getAsJsonObject().entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                JsonObject entry = e.getValue().getAsJsonObject();
                List<AppManifest.Widget> widgets = new ArrayList<AppManifest.Widget>();
                JsonElement w = entry.get("widgets");
                if (w != null && w.isJsonArray()) {
                    for (JsonElement spec : w.getAsJsonArray()) {
                        AppManifest.Widget widget = spec.isJsonObject() ? AppManifest.Widget.fromJson(spec.getAsJsonObject()) : null;
                        if (widget != null) widgets.add(widget);
                    }
                }
                String version = Util.str(entry, "version");
                if (version != null) {
                    JsonElement h = entry.get("cardHeight");
                    Double cardHeight = h != null && h.isJsonPrimitive() && h.getAsJsonPrimitive().isNumber() ? h.getAsDouble() : null;
                    state.manifests.put(e.getKey(), new AppWidgets(version, widgets, Util.bool(entry, "page", true),
                            Util.bool(entry, "showIcon", true), (int) Util.num(entry, "parser", 0), Util.str(entry, "openMode"), cardHeight));
                }
            }
        }
        bools(o.get("iconChoice"), state.iconChoice);
        bools(o.get("botShowIcon"), state.botShowIcon);
        modes(o.get("openModeChoice"), state.openModeChoice);
        modes(o.get("botOpenMode"), state.botOpenMode);
        modes(o.get("layoutOpenMode"), state.layoutOpenMode);
        state.widgetsFirst = Util.bool(o, "widgetsFirst", false);
        JsonElement revs = o.get("appliedLayoutRevs");
        if (revs != null && revs.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : revs.getAsJsonObject().entrySet()) {
                if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) state.appliedLayoutRevs.put(e.getKey(), e.getValue().getAsInt());
            }
        }
        bools(o.get("changedSinceLayouts"), state.changedSinceLayouts);
        // A file with the earlier single flag: every applied bot's.
        if (!o.has("changedSinceLayouts") && Util.bool(o, "changedSinceLayout", false)) {
            for (String bot : state.appliedLayoutRevs.keySet()) state.changedSinceLayouts.put(bot, true);
        }
        return state;
    }

    private static void strings(JsonElement e, TreeSet<String> into) {
        if (e != null && e.isJsonArray()) {
            for (JsonElement v : e.getAsJsonArray()) {
                if (v.isJsonPrimitive()) into.add(v.getAsString());
            }
        }
    }
}
