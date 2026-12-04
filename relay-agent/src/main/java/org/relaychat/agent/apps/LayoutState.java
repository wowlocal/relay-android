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

        public AppWidgets(String version, List<AppManifest.Widget> widgets) {
            this(version, widgets, true, AppManifest.PARSER_REVISION);
        }

        public AppWidgets(String version, List<AppManifest.Widget> widgets, boolean page, int parser) {
            this(version, widgets, page, true, parser);
        }

        public AppWidgets(String version, List<AppManifest.Widget> widgets, boolean page, boolean showIcon, int parser) {
            this.version = version;
            this.widgets = new ArrayList<AppManifest.Widget>(widgets);
            this.page = page;
            this.showIcon = showIcon;
            this.parser = parser;
        }
    }

    /** An app as {@link #reconcile} needs it. */
    public static final class AppRef {
        public final String id;
        public final long updatedAt;
        /** The bot's app record's {@code show_icon} ({@link AppSummary#showIcon}); null: not set. */
        public final Boolean showIcon;

        public AppRef(String id, long updatedAt) {
            this(id, updatedAt, null);
        }

        public AppRef(String id, long updatedAt, Boolean showIcon) {
            this.id = id;
            this.updatedAt = updatedAt;
            this.showIcon = showIcon;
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
        botShowIcon.clear();
        for (AppRef a : apps) {
            if (a.showIcon != null) botShowIcon.put(a.id, a.showIcon);
        }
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
            items.addAll(items.indexOf(GridItem.BROWSER) + 1, inserted);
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
        GridItem icon = GridItem.app(app);
        boolean want = !iconHidden(app) || !hasStandInIn(items, app);
        if (!want) {
            items.remove(icon);
        } else if (!items.contains(icon)) {
            int at = items.indexOf(GridItem.BROWSER) + 1;
            for (int i = 0; i < items.size(); i++) {
                GridItem item = items.get(i);
                if (item.type == GridItem.Type.WIDGET && item.app.equals(app)) at = Math.max(at, i + 1);
            }
            items.add(at, icon);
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
            int browser = items.indexOf(GridItem.BROWSER);
            items.add(Math.max(at >= 0 ? at : browser + 1, browser + 1), GridItem.app(app));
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
        items.add(items.indexOf(GridItem.BROWSER) + 1, GridItem.widget(app, widget, spec.defaultSize));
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
            JsonArray w = new JsonArray();
            for (AppManifest.Widget spec : e.getValue().widgets) w.add(spec.toJson());
            entry.add("widgets", w);
            m.add(e.getKey(), entry);
        }
        o.add("manifests", m);
        // Hidden app icons (absent in older files: no choice, no bot record).
        if (!iconChoice.isEmpty()) o.add("iconChoice", bools(iconChoice));
        if (!botShowIcon.isEmpty()) o.add("botShowIcon", bools(botShowIcon));
        return o;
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
                    state.manifests.put(e.getKey(), new AppWidgets(version, widgets, Util.bool(entry, "page", true),
                            Util.bool(entry, "showIcon", true), (int) Util.num(entry, "parser", 0)));
                }
            }
        }
        bools(o.get("iconChoice"), state.iconChoice);
        bools(o.get("botShowIcon"), state.botShowIcon);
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
