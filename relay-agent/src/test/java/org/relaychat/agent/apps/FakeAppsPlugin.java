package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The plugin's app store as a device sees it ({@code apps.go}): {@code GET /v1/apps} lists the person's apps (deleted
 * ones are tombstones and never listed), versions are immutable snapshots with files base64, data is one record per app.
 */
public final class FakeAppsPlugin implements PluginTransport {
    static final class App {
        String id;
        String name;
        String head = "";
        long updatedAt;
        String dataEtag = "";
        long dataUpdatedAt;
        boolean deleted;
        /** The record's show_icon (PATCH /v1/apps/{id}); null: not set, not listed. */
        Boolean showIcon;
        /** The record's open_mode (PATCH /v1/apps/{id}, plugin 0.12.0); null: not set, not listed. */
        String openMode;
        final Map<String, Map<String, String>> versions = new LinkedHashMap<String, Map<String, String>>();
        final Map<String, String> data = new LinkedHashMap<String, String>();
    }

    final Map<String, App> apps = new LinkedHashMap<String, App>();
    public final List<String> requests = Collections.synchronizedList(new ArrayList<String>());
    /** The bots' layouts the list carries ({@code layouts}, plugin 0.12.0); empty: an older plugin (no key). */
    final List<JsonObject> layouts = new ArrayList<JsonObject>();
    /** The devices' layout reports ({@code PUT v1/layout/device}), newest last. */
    final List<JsonObject> reports = new ArrayList<JsonObject>();
    /** An older plugin: no layout report route (404). */
    volatile boolean noLayoutRoute;
    /** The list requests' query strings ("" for none), in order. */
    final List<String> listQueries = Collections.synchronizedList(new ArrayList<String>());
    /** No answer while true (offline). */
    public volatile boolean offline;
    long now = 1_000;

    App create(String id, String name) {
        App a = new App();
        a.id = id;
        a.name = name;
        a.updatedAt = ++now;
        apps.put(id, a);
        return a;
    }

    /** A push: a new head with these files. */
    String push(String id, Map<String, String> files) {
        App a = apps.get(id);
        String v = "v" + (a.versions.size() + 1);
        a.versions.put(v, new LinkedHashMap<String, String>(files));
        a.head = v;
        a.updatedAt = ++now;
        return v;
    }

    void putData(String id, String key, String json) {
        App a = apps.get(id);
        a.data.put(key, json);
        a.dataUpdatedAt = ++now;
        a.dataEtag = "e" + now;
    }

    /** {@code PATCH /v1/apps/{id} {"show_icon": …}} (null clears); the device hears {@code app_changed kind=meta}. */
    void setShowIcon(String id, Boolean shown) {
        apps.get(id).showIcon = shown;
    }

    JsonObject event(String id, String kind) {
        App a = apps.get(id);
        JsonObject o = new JsonObject();
        o.addProperty("app", id);
        o.addProperty("kind", kind);
        o.addProperty("head", a.head);
        o.addProperty("data_etag", a.dataEtag);
        return o;
    }

    int count(String prefix) {
        int n = 0;
        synchronized (requests) {
            for (String r : requests) if (r.startsWith(prefix)) n++;
        }
        return n;
    }

    @Override
    public synchronized Response request(String method, String path, byte[] body, int timeoutMs) {
        requests.add(method + " " + path);
        if (offline) {
            return null;
        }
        if (method.equals("GET") && (path.equals("v1/apps") || path.startsWith("v1/apps?"))) {
            listQueries.add(path.contains("?") ? path.substring(path.indexOf('?') + 1) : "");
            JsonArray list = new JsonArray();
            for (App a : apps.values()) {
                if (a.deleted) continue;
                JsonObject o = new JsonObject();
                o.addProperty("id", a.id);
                o.addProperty("name", a.name);
                o.addProperty("icon", "💧");
                o.addProperty("color", "#3478f6");
                o.addProperty("bot_user_id", "botid");
                o.addProperty("bot_username", "water-bot");
                o.addProperty("bot_display_name", "Water Bot");
                o.addProperty("channel_id", "chan");
                o.addProperty("head", a.head);
                o.add("versions", new JsonArray());
                o.addProperty("created_at", 1);
                o.addProperty("updated_at", a.updatedAt);
                o.addProperty("data_etag", a.dataEtag);
                o.addProperty("data_updated_at", a.dataUpdatedAt);
                if (a.showIcon != null) o.addProperty("show_icon", a.showIcon);
                if (a.openMode != null) o.addProperty("open_mode", a.openMode);
                list.add(o);
            }
            JsonObject out = new JsonObject();
            out.add("apps", list);
            if (!layouts.isEmpty()) {
                JsonArray l = new JsonArray();
                for (JsonObject layout : layouts) l.add(layout);
                out.add("layouts", l);
            }
            out.addProperty("server_time", now);
            return ok(out);
        }
        if (method.equals("PUT") && path.equals("v1/layout/device")) {
            if (noLayoutRoute) return new Response(404, Util.utf8("{}"));
            reports.add(JsonParser.parseString(Util.string(body)).getAsJsonObject());
            return ok(new JsonObject());
        }
        String[] parts = path.split("/");
        App a = parts.length >= 3 ? apps.get(parts[2]) : null;
        if (a == null || a.deleted) {
            return new Response(404, Util.utf8("{\"ok\":false,\"error\":\"app_not_found\"}"));
        }
        if (method.equals("DELETE") && parts.length == 3) {
            a.deleted = true;
            return ok(new JsonObject());
        }
        if (method.equals("GET") && parts.length == 5 && parts[3].equals("versions")) {
            Map<String, String> files = a.versions.get(parts[4]);
            if (files == null) return new Response(404, Util.utf8("{}"));
            JsonObject f = new JsonObject();
            for (Map.Entry<String, String> e : files.entrySet()) f.addProperty(e.getKey(), Util.base64Encode(Util.utf8(e.getValue())));
            JsonObject out = new JsonObject();
            out.addProperty("id", parts[4]);
            out.addProperty("app", a.id);
            out.addProperty("created_at", 1);
            out.add("files", f);
            return ok(out);
        }
        if (method.equals("GET") && parts.length == 4 && parts[3].equals("data")) {
            JsonObject items = new JsonObject();
            for (Map.Entry<String, String> e : a.data.entrySet()) {
                JsonObject item = new JsonObject();
                item.add("value", JsonParser.parseString(e.getValue()));
                item.addProperty("updated_at", a.dataUpdatedAt);
                items.add(e.getKey(), item);
            }
            JsonObject out = new JsonObject();
            out.addProperty("etag", a.dataEtag);
            out.addProperty("updated_at", a.dataUpdatedAt);
            out.add("items", items);
            return ok(out);
        }
        return new Response(404, Util.utf8("{}"));
    }

    private static Response ok(JsonObject o) {
        return new Response(200, Util.toBytes(o));
    }
}
