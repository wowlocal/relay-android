package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The plugin's Hub as the person sees it ({@code server/hub.go}): {@code GET v2/config} with {@code features},
 * {@code GET v1/hub} {@code {widgets, muted_bots, rev}} (muted bots' widgets flagged), the person's
 * {@code DELETE v1/hub/widgets/{bot}/{slug}} and {@code PUT v1/hub/mute}.
 */
final class FakeHubPlugin implements PluginTransport {
    /** v2/config's features; null: the route answers 404 (an old plugin). */
    List<String> features = new ArrayList<String>(Collections.singletonList("hub"));
    /** v1/hub answers 404 (a plugin without the Hub). */
    volatile boolean noHubRoute;
    volatile boolean offline;
    /** Widget views by id, in the list's order. */
    final Map<String, JsonObject> widgets = new LinkedHashMap<String, JsonObject>();
    final List<String> muted = new ArrayList<String>();
    /** The bots' compiled Hub scenes (relevance SPEC §4), listed as {@code scenes} when any. */
    final java.util.Map<String, com.google.gson.JsonElement> scenes = new java.util.LinkedHashMap<String, com.google.gson.JsonElement>();
    long rev;
    final List<String> requests = Collections.synchronizedList(new ArrayList<String>());
    final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());

    static JsonObject view(String bot, String slug, String title, long createdAt) {
        JsonObject o = new JsonObject();
        o.addProperty("id", bot + "." + slug);
        o.addProperty("bot", bot);
        o.addProperty("bot_username", bot + "-user");
        o.addProperty("bot_display_name", bot.toUpperCase());
        o.addProperty("channel_id", "dm-" + bot);
        o.addProperty("slug", slug);
        o.addProperty("title", title);
        o.addProperty("size", "s");
        JsonArray sizes = new JsonArray();
        sizes.add("s");
        sizes.add("m");
        o.add("sizes", sizes);
        JsonObject link = new JsonObject();
        link.addProperty("chat", true);
        o.add("link", link);
        o.add("data", com.google.gson.JsonNull.INSTANCE);
        o.addProperty("data_rev", 1);
        o.addProperty("html_rev", 1);
        o.addProperty("created_at", createdAt);
        o.addProperty("updated_at", createdAt);
        return o;
    }

    JsonObject put(JsonObject view) {
        widgets.put(view.get("id").getAsString(), view);
        rev++;
        return view;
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
        if (body != null) bodies.add(Util.string(body));
        if (offline) {
            return null;
        }
        if (method.equals("GET") && path.equals("v2/config")) {
            if (features == null) return new Response(404, Util.utf8("{\"error\":\"not_found\"}"));
            JsonObject o = new JsonObject();
            o.addProperty("contract_version", 2);
            JsonArray f = new JsonArray();
            for (String s : features) f.add(s);
            o.add("features", f);
            return ok(o);
        }
        if (noHubRoute && path.startsWith("v1/hub")) {
            return new Response(404, Util.utf8("{\"error\":\"not_found\"}"));
        }
        if (method.equals("GET") && path.equals("v1/hub")) {
            JsonArray list = new JsonArray();
            for (JsonObject w : widgets.values()) {
                JsonObject v = w.deepCopy();
                if (muted.contains(v.get("bot").getAsString())) v.addProperty("muted", true);
                list.add(v);
            }
            JsonObject o = new JsonObject();
            o.add("widgets", list);
            JsonArray m = new JsonArray();
            for (String b : muted) m.add(b);
            o.add("muted_bots", m);
            if (!scenes.isEmpty()) {
                JsonObject sc = new JsonObject();
                for (java.util.Map.Entry<String, com.google.gson.JsonElement> en : scenes.entrySet()) sc.add(en.getKey(), en.getValue());
                o.add("scenes", sc);
            }
            o.addProperty("rev", rev);
            return ok(o);
        }
        if (method.equals("DELETE") && path.startsWith("v1/hub/widgets/")) {
            String[] parts = path.substring("v1/hub/widgets/".length()).split("/");
            String id = parts.length == 2 ? parts[0] + "." + parts[1] : "";
            if (widgets.remove(id) == null) {
                return new Response(404, Util.utf8("{\"ok\":false,\"error\":\"hub_widget_not_found\"}"));
            }
            rev++;
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("removed_until", 999);
            o.addProperty("rev", rev);
            return ok(o);
        }
        if (method.equals("PUT") && path.equals("v1/hub/mute")) {
            JsonObject in = JsonParser.parseString(Util.string(body)).getAsJsonObject();
            String bot = in.get("bot").getAsString();
            boolean m = in.get("muted").getAsBoolean();
            if (m != muted.contains(bot)) {
                if (m) {
                    muted.add(bot);
                    Collections.sort(muted);
                } else {
                    muted.remove(bot);
                }
                rev++;
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            JsonArray list = new JsonArray();
            for (String b : muted) list.add(b);
            o.add("muted_bots", list);
            o.addProperty("rev", rev);
            return ok(o);
        }
        return new Response(404, Util.utf8("{}"));
    }

    private static Response ok(JsonObject o) {
        return new Response(200, Util.toBytes(o));
    }
}
