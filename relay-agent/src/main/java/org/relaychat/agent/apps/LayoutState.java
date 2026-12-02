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
 */
public final class LayoutState {
    /** One app's widgets as a version declares them. */
    public static final class AppWidgets {
        public final String version;
        public final List<AppManifest.Widget> widgets;

        public AppWidgets(String version, List<AppManifest.Widget> widgets) {
            this.version = version;
            this.widgets = new ArrayList<AppManifest.Widget>(widgets);
        }
    }

    /** An app as {@link #reconcile} needs it. */
    public static final class AppRef {
        public final String id;
        public final long updatedAt;

        public AppRef(String id, long updatedAt) {
            this.id = id;
            this.updatedAt = updatedAt;
        }
    }

    public final List<GridItem> items = new ArrayList<GridItem>();
    /** {@code <app>/<widget>} the person removed (Remove Widget); Show Widget brings one back. */
    public final TreeSet<String> removed = new TreeSet<String>();
    /** Widgets added since the person last opened their app (the NEW badge on the tile). */
    public final TreeSet<String> fresh = new TreeSet<String>();
    public final TreeMap<String, AppWidgets> manifests = new TreeMap<String, AppWidgets>();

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
            if (!items.contains(GridItem.app(app.id)) && !inserted.contains(GridItem.app(app.id))) {
                inserted.add(GridItem.app(app.id));
            }
        }
        if (!inserted.isEmpty()) {
            items.addAll(items.indexOf(GridItem.BROWSER) + 1, inserted);
        }
        return !before.equals(Util.toJson(toJson()));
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
        for (Iterator<GridItem> it = items.iterator(); it.hasNext(); ) {
            if (key.equals(it.next().widgetKey())) it.remove();
        }
    }

    /** Show Widget: back at the top, at its default size. */
    public void showWidget(String app, String widget) {
        String key = app + "/" + widget;
        removed.remove(key);
        AppManifest.Widget spec = widget(app, widget);
        if (spec == null || indexOfWidget(key) >= 0) {
            return;
        }
        items.add(items.indexOf(GridItem.BROWSER) + 1, GridItem.widget(app, widget, spec.defaultSize));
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
            JsonArray w = new JsonArray();
            for (AppManifest.Widget spec : e.getValue().widgets) w.add(spec.toJson());
            entry.add("widgets", w);
            m.add(e.getKey(), entry);
        }
        o.add("manifests", m);
        return o;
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
                if (version != null) state.manifests.put(e.getKey(), new AppWidgets(version, widgets));
            }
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
