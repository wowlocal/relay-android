package org.telegram.relay.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * A chat widget's request to its bot ({@code TelegramWidget.request}; iOS docs/relay-telegram-widgets.md §3.4):
 * Telegram-Android asks with {@code messages.getBotWidgetQueryAnswer(peer, msg_id, data)}; here that becomes the
 * {@code org.relaychat.browser} plugin's {@code POST /v2/widget-queries?wait=15 {id, post_id, data}} with the person's
 * session (then {@code GET /v2/widget-queries/{id}?wait=} while it is pending), as the iOS client does. The answer
 * is {@code messages.botWidgetQueryAnswer{result}}; the plugin's refusals and timeouts become the errors WidgetMedia
 * maps to the widget's codes (WIDGET_RESPONSE_TIMEOUT → TIMEOUT, FLOOD_WAIT → RATE_LIMITED, anything else FAILED).
 *
 * <p>The post is resolved on the bridge executor; the HTTP waits (up to Telegram's 15 s) run on their own thread
 * and answer through {@link RelayBridge#defer()}, so the account's serial executor is never held.
 */
final class RelayWidgetQueries {
    private static final String TAG = "RelayWidgetQueries";
    private static final String PLUGIN = "org.relaychat.browser";
    /** Telegram's limit for a widget request (the widget's own timer ends it at 15 s too). */
    private static final long DEADLINE_MS = 15_000;

    private RelayWidgetQueries() {
    }

    static TLObject answer(RelayBridge bridge, RelayAccount account, TLRPC.TL_messages_getBotWidgetQueryAnswer r) throws Exception {
        RelayReadPath path = RelayReadPath.of(account);
        String channelId = path.directory.channelIdOf(r.peer);
        RelayHistory.Unit unit = channelId != null ? path.history.unitAt(channelId, r.msg_id) : null;
        if (unit == null) {
            return RelayTl.error(400, "MESSAGE_ID_INVALID");
        }
        Post post = unit.layout.post;
        if (post.props == null || !post.props.has("relay_widget")) {
            return RelayTl.error(400, "WIDGET_INVALID");
        }
        if (r.query_type instanceof TLRPC.TL_widgetQueryTypeData && ((TLRPC.TL_widgetQueryTypeData) r.query_type).with_wallet) {
            return RelayTl.error(400, "WIDGET_QUERY_TYPE_UNSUPPORTED"); // no wallet in Relay
        }
        String data = r.data != null ? new String(r.data, StandardCharsets.UTF_8) : "";
        String postId = post.id;
        RelayBridge.Deferred deferred = bridge.defer();
        Thread worker = new Thread(() -> deferred.complete(run(account, postId, data, deferred)), "RelayWidgetQuery");
        worker.setDaemon(true);
        worker.start();
        return RelayBridge.DEFERRED;
    }

    private static TLObject run(RelayAccount account, String postId, String data, RelayBridge.Deferred deferred) {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        String id = UUID.randomUUID().toString();
        try {
            JsonObject body = new JsonObject();
            body.addProperty("id", id);
            body.addProperty("post_id", postId);
            body.addProperty("data", data);
            MattermostClient.PluginResponse res = account.client.pluginRaw("POST", PLUGIN, "v2/widget-queries?wait=14",
                    body.toString().getBytes(StandardCharsets.UTF_8), (int) DEADLINE_MS + 2000);
            while (true) {
                TLObject answer = view(res);
                if (answer != null) {
                    return answer;
                }
                long left = deadline - System.currentTimeMillis();
                if (left < 500 || deferred.isCancelled()) {
                    return RelayTl.error(400, "WIDGET_RESPONSE_TIMEOUT");
                }
                int wait = (int) Math.max(1, Math.min(14, left / 1000));
                res = account.client.pluginRaw("GET", PLUGIN, "v2/widget-queries/" + id + "?wait=" + wait, null, wait * 1000 + 3000);
            }
        } catch (Exception e) {
            RelayConfig.log(TAG, "widget query on " + postId + " failed: " + e.getMessage());
            return RelayTl.error(400, "WIDGET_QUERY_FAILED");
        }
    }

    /** The plugin's answer as the TL answer or error; null while the request is still pending (202). */
    static TLObject view(MattermostClient.PluginResponse res) {
        JsonObject json = parse(res.body);
        if (res.statusCode == 202) {
            return null;
        }
        if (res.statusCode == 429) {
            return RelayTl.error(420, "FLOOD_WAIT_1");
        }
        if (res.statusCode == 200 && json != null && "done".equals(string(json, "state")) && !json.has("error")
                || res.statusCode == 200 && json != null && json.has("result")) {
            TLRPC.TL_messages_botWidgetQueryAnswer answer = new TLRPC.TL_messages_botWidgetQueryAnswer();
            JsonElement result = json.has("result") && json.get("result").isJsonObject()
                    ? json.getAsJsonObject("result").get("result") : null;
            if (result != null && !result.isJsonNull()) {
                answer.result = result.isJsonPrimitive() ? result.getAsString() : result.toString();
                answer.flags |= TLObject.FLAG_0;
            }
            return answer;
        }
        String error = json != null ? string(json, "error") : null;
        if ("timeout".equals(error) || "agent_unavailable".equals(error)) {
            return RelayTl.error(400, "WIDGET_RESPONSE_TIMEOUT");
        }
        return RelayTl.error(400, "WIDGET_QUERY_" + (error != null && error.matches("[a-z_]{1,40}") ? error.toUpperCase() : "FAILED"));
    }

    private static JsonObject parse(String body) {
        try {
            JsonElement e = body == null || body.isEmpty() ? null : JsonParser.parseString(body);
            return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
