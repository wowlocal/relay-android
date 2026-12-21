package org.telegram.relay.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.control.AgentChats;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.bridge.RelayHooks;
import org.telegram.relay.mattermost.MattermostClient;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * The agent's own settings (docs/relay-agent-models.md): one request to the bot's Hermes through the server plugin
 * ({@code POST /v2/agent-settings}, plugin 0.27.0; the bot's worker answers). iOS: {@code RelayAgentSettingsClient}.
 */
public final class RelayAgentModelClient {
    private RelayAgentModelClient() {
    }

    public static final String UNAVAILABLE = "agent_unavailable";
    public static final String FORBIDDEN = "forbidden";
    public static final String OLD_SERVER = "old_server";
    /** The agent had not answered when Relay stopped waiting: it may still apply. */
    public static final String PENDING = "pending";

    public interface Done {
        /** Main thread: the worker's answer, or null and an error ({@link #UNAVAILABLE}, {@link #FORBIDDEN}, {@link #OLD_SERVER} or a detail). */
        void done(JsonObject result, String error);
    }

    public static void call(final int account, final AgentChats.Chat bot, final String op, final JsonObject args, final Done done) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String[] error = new String[1];
                final JsonObject result = callNow(account, bot, op, args, error);
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        done.done(result, result == null ? (error[0] != null ? error[0] : UNAVAILABLE) : null);
                    }
                });
            }
        }, "relay-agent-settings").start();
    }

    /** Off the main thread. */
    static JsonObject callNow(int account, AgentChats.Chat bot, String op, JsonObject args, String[] error) {
        RelayAccount relayAccount = RelayAccount.get(account);
        if (relayAccount == null || bot == null || bot.botUserId == null) {
            error[0] = UNAVAILABLE;
            return null;
        }
        String id = UUID.randomUUID().toString();
        JsonObject body = new JsonObject();
        body.addProperty("id", id);
        body.addProperty("channel_id", bot.channelId);
        body.addProperty("bot_id", bot.botUserId);
        body.addProperty("op", op);
        body.add("args", args != null ? args : new JsonObject());
        try {
            MattermostClient.PluginResponse r = relayAccount.client.pluginRaw("POST", "org.relaychat.browser", "v2/agent-settings?wait=20",
                    body.toString().getBytes(StandardCharsets.UTF_8), 30_000);
            // Still running after the plugin's wait (a cold model list): wait again, never send it twice.
            for (int polls = 0; r != null && r.statusCode == 202 && polls < 2; polls++) {
                r = relayAccount.client.pluginRaw("GET", "org.relaychat.browser", "v2/agent-settings/" + id + "?wait=20", null, 30_000);
            }
            if (r == null) {
                error[0] = UNAVAILABLE;
                return null;
            }
            if (r.statusCode == 202) {
                error[0] = PENDING;
                return null;
            }
            JsonObject answer = parse(r.body);
            if (r.statusCode == 404) {
                error[0] = OLD_SERVER;
                return null;
            }
            if (r.statusCode == 403) {
                error[0] = FORBIDDEN;
                return null;
            }
            if (r.statusCode == 503) {
                error[0] = UNAVAILABLE;
                return null;
            }
            if (r.statusCode != 200) {
                error[0] = str(answer, "detail", str(answer, "error", "HTTP " + r.statusCode));
                return null;
            }
            if (answer.has("error")) {
                String code = str(answer, "error", "failed");
                error[0] = UNAVAILABLE.equals(code) ? UNAVAILABLE : str(answer, "detail", code);
                return null;
            }
            JsonElement result = answer.get("result");
            if (result == null || !result.isJsonObject()) {
                error[0] = "no result";
                return null;
            }
            JsonObject out = result.getAsJsonObject();
            if (out.has("ok") && out.get("ok").isJsonPrimitive() && !out.get("ok").getAsBoolean()) {
                String code = str(out, "error", "failed");
                error[0] = FORBIDDEN.equals(code) ? FORBIDDEN : str(out, "detail", code);
                return null;
            }
            return out;
        } catch (Throwable t) {
            RelayConfig.log(RelayAgentNavigation.TAG, "agent-settings " + op + ": " + t.getMessage());
            error[0] = UNAVAILABLE;
            return null;
        }
    }

    /** The sheet's chat, its bot and topic: what its ⋯ «Модель агента» opens (null when the sheet is not up). */
    public static final class SheetTarget {
        public final int account;
        public final AgentChats.Chat bot;
        /** The topic's root post, "" for the DM's top level. */
        public final String root;

        SheetTarget(int account, AgentChats.Chat bot, String root) {
            this.account = account;
            this.bot = bot;
            this.root = root;
        }
    }

    /** Off the main thread. */
    public static SheetTarget sheetTarget(int account, long dialogId, long topicId) {
        for (AgentChats.Chat bot : AgentChats.bots(RelayAgentSheet.chats(account))) {
            if (bot.dialogId != dialogId) continue;
            String root = "";
            if (topicId > 0 && topicId <= Integer.MAX_VALUE) {
                String post = RelayHooks.postIdOfMessage(account, dialogId, (int) topicId);
                if (post != null) root = post;
            }
            return new SheetTarget(account, bot, root);
        }
        return null;
    }

    private static JsonObject parse(String body) {
        try {
            JsonElement e = JsonParser.parseString(body == null ? "" : body);
            return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (Throwable t) {
            return new JsonObject();
        }
    }

    private static String str(JsonObject o, String key, String fallback) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : fallback;
    }
}
