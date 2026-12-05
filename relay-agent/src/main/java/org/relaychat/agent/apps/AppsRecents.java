package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The launcher menu's recents (docs relay-nav-activity-hub.md §3; iOS {@code RelayAppsRecents}), kept on the device at
 * {@code relay-apps/<account>/recents.json}: the last {@value #MAX_APPS} apps used (a screen shown, a card opened) and
 * the last {@value #MAX_WIDGETS} widgets used (a widget tapped), most recent first, without repeats. Saved on every
 * change; a missing or corrupt file is empty. Thread-safe.
 */
public final class AppsRecents {
    public static final int MAX_APPS = 8;
    public static final int MAX_WIDGETS = 4;

    private final FileStore files;
    private final String path;
    private final Clock clock;
    private final List<String> apps = new ArrayList<String>();
    /** "app/widget". */
    private final List<String> widgets = new ArrayList<String>();
    private long updatedAt;

    public AppsRecents(FileStore files, String account, Clock clock) {
        this.files = files;
        this.path = "relay-apps/" + account + "/recents.json";
        this.clock = clock;
        JsonObject o = Util.parseObject(files.read(path));
        if (o != null) {
            read(o.get("apps"), apps, MAX_APPS, false);
            read(o.get("widgets"), widgets, MAX_WIDGETS, true);
            updatedAt = Util.num(o, "updated_at", 0);
        }
    }

    private static void read(JsonElement e, List<String> into, int max, boolean widget) {
        if (e == null || !e.isJsonArray()) {
            return;
        }
        for (JsonElement item : e.getAsJsonArray()) {
            if (into.size() >= max) break;
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) continue;
            String s = item.getAsString();
            if (s.isEmpty() || into.contains(s) || (widget && split(s) == null)) continue;
            into.add(s);
        }
    }

    private void save() {
        updatedAt = clock.wallMs();
        files.write(path, Util.toBytes(toJson()));
    }

    /** The app was used (its screen shown, its card opened): first among the recent apps. */
    public synchronized void appUsed(String app) {
        if (app == null || app.isEmpty()) {
            return;
        }
        if (touch(apps, app, MAX_APPS)) {
            save();
        }
    }

    /** A widget of the app was used (tapped): first among the recent widgets. */
    public synchronized void widgetUsed(String app, String widget) {
        if (app == null || app.isEmpty() || widget == null || widget.isEmpty() || app.indexOf('/') >= 0) {
            return;
        }
        if (touch(widgets, app + "/" + widget, MAX_WIDGETS)) {
            save();
        }
    }

    private static boolean touch(List<String> list, String key, int max) {
        if (!list.isEmpty() && list.get(0).equals(key)) {
            return false;
        }
        list.remove(key);
        list.add(0, key);
        while (list.size() > max) list.remove(list.size() - 1);
        return true;
    }

    /** The recent apps, most recent first. */
    public synchronized List<String> apps() {
        return new ArrayList<String>(apps);
    }

    /** The recent widgets as {app, widget}, most recent first. */
    public synchronized List<String[]> widgets() {
        List<String[]> out = new ArrayList<String[]>();
        for (String key : widgets) {
            String[] pair = split(key);
            if (pair != null) out.add(pair);
        }
        return out;
    }

    /** The app was deleted: it and its widgets leave the recents. */
    public synchronized void forgetApp(String app) {
        if (app == null) {
            return;
        }
        boolean changed = apps.remove(app);
        String prefix = app + "/";
        for (int i = widgets.size() - 1; i >= 0; i--) {
            if (widgets.get(i).startsWith(prefix)) {
                widgets.remove(i);
                changed = true;
            }
        }
        if (changed) {
            save();
        }
    }

    /** The saved form: {@code {apps: [ids], widgets: ["app/widget"], updated_at: ms}}. */
    public synchronized JsonObject toJson() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (String s : apps) a.add(s);
        o.add("apps", a);
        JsonArray w = new JsonArray();
        for (String s : widgets) w.add(s);
        o.add("widgets", w);
        o.addProperty("updated_at", updatedAt);
        return o;
    }

    private static String[] split(String key) {
        int slash = key.indexOf('/');
        if (slash <= 0 || slash == key.length() - 1) {
            return null;
        }
        return new String[]{key.substring(0, slash), key.substring(slash + 1)};
    }

    /** {@link #launcherApps(List, List, Set, int)} with every app counted as having a page. */
    public static List<String> launcherApps(List<String> recents, List<AppSummary> all, int max) {
        return launcherApps(recents, all, null, max);
    }

    /**
     * The launcher menu's apps, at most {@code max}: the recent apps that still exist (in {@code all}) and can open a
     * page (in {@code withPage}; null: every app can; widget-only apps, {@code "page": false}, cannot), most recent
     * first. When none of the recents qualifies, the bots' apps that can open a page and have been pushed (a non-empty
     * head), newest first: {@code updated_at} desc, then {@code created_at} desc, then id.
     */
    public static List<String> launcherApps(List<String> recents, List<AppSummary> all, Set<String> withPage, int max) {
        List<String> out = new ArrayList<String>();
        if (max <= 0 || all == null) {
            return out;
        }
        Map<String, AppSummary> byId = new HashMap<String, AppSummary>();
        for (AppSummary a : all) {
            if (a != null) byId.put(a.id, a);
        }
        if (recents != null) {
            for (String id : recents) {
                if (out.size() >= max) break;
                if (id != null && byId.containsKey(id) && (withPage == null || withPage.contains(id)) && !out.contains(id)) {
                    out.add(id);
                }
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        List<AppSummary> newest = new ArrayList<AppSummary>();
        for (AppSummary a : byId.values()) {
            if (!a.head.isEmpty() && (withPage == null || withPage.contains(a.id))) newest.add(a);
        }
        Collections.sort(newest, new Comparator<AppSummary>() {
            @Override
            public int compare(AppSummary a, AppSummary b) {
                if (a.updatedAt != b.updatedAt) return a.updatedAt > b.updatedAt ? -1 : 1;
                if (a.createdAt != b.createdAt) return a.createdAt > b.createdAt ? -1 : 1;
                return a.id.compareTo(b.id);
            }
        });
        for (AppSummary a : newest) {
            if (out.size() >= max) break;
            out.add(a.id);
        }
        return out;
    }
}
