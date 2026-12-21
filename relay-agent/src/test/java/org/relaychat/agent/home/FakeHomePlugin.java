package org.relaychat.agent.home;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The plugin's home cards as the person sees them ({@code server/home.go}): {@code GET v1/home[?if_rev]} (304 when the
 * rev matches), the person's {@code DELETE v1/home/widgets/{bot}/{slug}} and the scoreboard action
 * {@code POST v1/home/widgets/{bot}/{slug}/action {ops}} (commutative, idempotent by op id, clamped at 0).
 */
final class FakeHomePlugin implements PluginTransport {
    final Map<String, JsonObject> cards = new LinkedHashMap<String, JsonObject>();
    final Set<String> seenOps = new HashSet<String>();
    long rev = 1;
    long seq = 10;
    volatile boolean offline;
    /** The list answers this status instead (401, 404, 500 …); 0: as the server would. */
    int listStatus;
    /** The action answers this status instead (409, 429 …); 0: as the server would. */
    int actionStatus;
    /** The action is applied but its answer never arrives (a timeout after the server wrote it). */
    volatile boolean loseActionAnswer;
    /** The server's clock for its 50 ops / 10 s per card limit; null: no limit. */
    org.relaychat.agent.session.Clock clock;
    /** Per card: when each taken op arrived (the rate window). */
    final Map<String, List<Long>> opTimes = new LinkedHashMap<String, List<Long>>();
    long now = 1_765_800_000_000L;
    final List<String> requests = Collections.synchronizedList(new ArrayList<String>());
    final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());

    static JsonObject view(String bot, String slug, String title, String template, JsonObject fields, long updatedAt) {
        JsonObject o = new JsonObject();
        o.addProperty("id", bot + "." + slug);
        o.addProperty("bot", bot);
        o.addProperty("bot_username", bot + "-user");
        o.addProperty("bot_display_name", "Bot " + bot);
        o.addProperty("channel_id", "dm-" + bot);
        o.addProperty("slug", slug);
        o.addProperty("title", title);
        o.addProperty("template", template);
        o.add("fields", fields);
        o.addProperty("data_rev", 1);
        o.addProperty("created_at", updatedAt);
        o.addProperty("updated_at", updatedAt);
        JsonObject link = new JsonObject();
        link.addProperty("chat", true);
        o.add("link", link);
        return o;
    }

    static JsonObject score(int a, int b) {
        return JsonParser.parseString("{\"title\":\"Пиклбол\",\"sides\":[{\"name\":\"Мы\",\"score\":" + a + "},{\"name\":\"Они\",\"score\":" + b + "}]}").getAsJsonObject();
    }

    void put(JsonObject view) {
        cards.put(Util.str(view, "id"), view);
        rev++;
    }

    @Override
    public synchronized Response request(String method, String path, byte[] body, int timeoutMs) {
        requests.add(method + " " + path);
        if (body != null) bodies.add(new String(body, StandardCharsets.UTF_8));
        if (offline) return null;
        if (method.equals("GET") && path.startsWith("v1/home")) {
            if (listStatus != 0) return json(listStatus, new JsonObject());
            int q = path.indexOf("if_rev=");
            if (q >= 0 && Long.parseLong(path.substring(q + 7)) == rev) return new Response(304, null);
            JsonObject o = new JsonObject();
            JsonArray list = new JsonArray();
            for (JsonObject v : cards.values()) list.add(v.deepCopy());
            o.add("widgets", list);
            o.addProperty("rev", rev);
            return json(200, o);
        }
        if (path.startsWith("v1/home/widgets/")) {
            String[] parts = path.substring("v1/home/widgets/".length()).split("/");
            String id = parts[0] + "." + parts[1];
            JsonObject card = cards.get(id);
            if (method.equals("DELETE") && parts.length == 2) {
                if (card == null) return json(404, new JsonObject());
                cards.remove(id);
                rev++;
                return json(200, new JsonObject());
            }
            if (method.equals("POST") && parts.length == 3 && parts[2].equals("action")) {
                if (actionStatus != 0) return json(actionStatus, new JsonObject());
                if (card == null) return json(404, new JsonObject());
                boolean list = "list".equals(Util.str(card, "template"));
                if (!"scoreboard".equals(Util.str(card, "template")) && !list) return json(409, new JsonObject());
                JsonObject in = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                int count = in.getAsJsonArray("ops").size();
                // home.go: more than 50 ops in one request is refused whole; more than 50 per card in 10 s is a 429.
                if (count > 50) return json(400, new JsonObject());
                if (clock != null) {
                    List<Long> times = opTimes.get(id);
                    if (times == null) opTimes.put(id, times = new ArrayList<Long>());
                    long t = clock.wallMs();
                    for (int i = times.size() - 1; i >= 0; i--) if (t - times.get(i) >= 10_000) times.remove(i);
                    if (times.size() + count > 50) return json(429, new JsonObject());
                    for (int i = 0; i < count; i++) times.add(t);
                }
                JsonArray applied = new JsonArray();
                JsonArray duplicate = new JsonArray();
                JsonObject fields = card.getAsJsonObject("fields");
                for (JsonElement e : in.getAsJsonArray("ops")) {
                    JsonObject op = e.getAsJsonObject();
                    String opId = op.get("op_id").getAsString();
                    if (!seenOps.add(opId)) {
                        duplicate.add(opId);
                        continue;
                    }
                    if (list) {
                        // home.go's row ops: {op_id, row, key, set | add} into fields.row_state (add clamped at 0).
                        if (!op.has("row") || !op.has("key")) return json(400, new JsonObject());
                        if (!fields.has("row_state")) fields.add("row_state", new JsonObject());
                        JsonObject all = fields.getAsJsonObject("row_state");
                        String row = op.get("row").getAsString();
                        if (!all.has(row)) all.add(row, new JsonObject());
                        JsonObject values = all.getAsJsonObject(row);
                        String key = op.get("key").getAsString();
                        if (op.has("set")) values.add(key, op.get("set"));
                        else values.addProperty(key, Math.max(0, (values.has(key) ? values.get(key).getAsLong() : 0) + op.get("add").getAsLong()));
                        applied.add(opId);
                        continue;
                    }
                    JsonObject side = fields.getAsJsonArray("sides").get(op.get("side").getAsInt()).getAsJsonObject();
                    side.addProperty("score", Math.max(0, side.get("score").getAsInt() + op.get("delta").getAsInt()));
                    applied.add(opId);
                }
                if (applied.size() > 0) {
                    card.addProperty("data_rev", ++seq);
                    card.addProperty("updated_at", ++now);
                    rev++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.add("fields", fields.deepCopy());
                out.addProperty("data_rev", card.get("data_rev").getAsLong());
                out.addProperty("updated_at", card.get("updated_at").getAsLong());
                out.add("applied", applied);
                out.add("duplicate", duplicate);
                if (loseActionAnswer) return null;
                return json(200, out);
            }
        }
        return json(404, new JsonObject());
    }

    private static Response json(int status, JsonObject o) {
        return new Response(status, Util.toBytes(o));
    }
}
