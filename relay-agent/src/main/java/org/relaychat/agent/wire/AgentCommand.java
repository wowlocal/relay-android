package org.relaychat.agent.wire;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One command of the {@code org.relaychat.browser} plugin: the {@code custom_org.relaychat.browser_command} event
 * (iOS {@code AgentBrowserCommand}). {@code args} arrives as a JSON string and is kept decoded.
 */
public final class AgentCommand {
    public static final String EVENT_PREFIX = "custom_org.relaychat.browser_";
    public static final String COMMAND_EVENT = EVENT_PREFIX + "command";
    public static final String RESOLVED_EVENT = EVENT_PREFIX + "resolved";
    /** Contract v2: the bot cancelled a command this person's device claimed. */
    public static final String CANCEL_EVENT = EVENT_PREFIX + "cancel";
    public static final String APP_CHANGED_EVENT = EVENT_PREFIX + "app_changed";
    /** Plugin 0.8.2: the hand-over end state {@code declined} exists (the request card's I can't). */
    public static final String FEATURE_HANDOVER_DECLINED = "handover_declined";

    public final String id;
    public final String action;
    public final JsonObject args;
    public final String botUserId;
    public final String botUsername;
    public final String botDisplayName;
    public final String channelId;
    /**
     * When the bot stops waiting (Unix ms): the server's deadline as sent, then (contract v2) the device's own clock
     * plus the time left the claim returned, so the two clocks are never compared.
     */
    private volatile long deadlineMs;
    /** 1 before plugin 0.4.0: v2 commands are claimed and answered on {@code /v2}. */
    public final int contractVersion;
    /** {@code eval} only: the server's {@code EvalAllowedSites}; empty for other actions. */
    public final List<String> evalAllowedSites;
    /**
     * What the plugin supports beyond contract v2's base (plugin 0.8.2: {@code handover_declined}); empty from 0.8.1
     * (docs/relay/AGENT-OFFSCREEN.md §9). Kept with the hand-over: I can't is tapped after the command ended.
     */
    public final Set<String> features;

    public AgentCommand(String id, String action, JsonObject args, String botUserId, String botUsername, String botDisplayName,
                        String channelId, long deadlineMs, int contractVersion, List<String> evalAllowedSites) {
        this(id, action, args, botUserId, botUsername, botDisplayName, channelId, deadlineMs, contractVersion, evalAllowedSites, null);
    }

    public AgentCommand(String id, String action, JsonObject args, String botUserId, String botUsername, String botDisplayName,
                        String channelId, long deadlineMs, int contractVersion, List<String> evalAllowedSites, Set<String> features) {
        this.id = id;
        this.action = action;
        this.args = args != null ? args : new JsonObject();
        this.botUserId = botUserId;
        this.botUsername = botUsername != null ? botUsername : "";
        this.botDisplayName = botDisplayName != null ? botDisplayName : this.botUsername;
        this.channelId = channelId;
        this.deadlineMs = deadlineMs;
        this.contractVersion = contractVersion;
        this.evalAllowedSites = evalAllowedSites != null ? evalAllowedSites : Collections.<String>emptyList();
        this.features = features != null ? Collections.unmodifiableSet(new LinkedHashSet<String>(features)) : Collections.<String>emptySet();
    }

    /** The same command with another deadline (the device's own clock), every field kept (review Important 8). */
    public AgentCommand withDeadline(long deadline) {
        return new AgentCommand(id, action, args, botUserId, botUsername, botDisplayName, channelId, deadline, contractVersion, evalAllowedSites, features);
    }

    /** The same command with {@code feature} added (the debug remote's {@code features add=}). */
    public AgentCommand withFeature(String feature) {
        Set<String> f = new LinkedHashSet<String>(features);
        f.add(feature);
        return new AgentCommand(id, action, args, botUserId, botUsername, botDisplayName, channelId, deadlineMs, contractVersion, evalAllowedSites, f);
    }

    /** The plugin knows the hand-over end state {@code declined} (I can't). */
    public boolean handOverDeclinable() {
        return features.contains(FEATURE_HANDOVER_DECLINED);
    }

    public static boolean isAgentBrowserEvent(String name) {
        return name != null && name.startsWith(EVENT_PREFIX);
    }

    /** The event's {@code data}; null when it is not a command (no id, action, bot or channel). */
    public static AgentCommand decode(JsonObject data, long nowMs) {
        if (data == null) {
            return null;
        }
        String id = string(data, "id");
        String action = string(data, "action");
        String bot = string(data, "bot_user_id");
        String channel = string(data, "channel_id");
        if (id == null || action == null || bot == null || channel == null) {
            return null;
        }
        JsonObject args = new JsonObject();
        JsonElement raw = data.get("args");
        if (raw != null && raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isString()) {
            try {
                raw = JsonParser.parseString(raw.getAsString());
            } catch (RuntimeException e) {
                raw = null;
            }
        }
        if (raw != null && raw.isJsonObject()) {
            args = raw.getAsJsonObject();
        }
        long deadline = nowMs + 30_000L;
        JsonElement d = data.get("deadline");
        if (d != null && d.isJsonPrimitive() && d.getAsJsonPrimitive().isNumber()) {
            deadline = d.getAsLong();
        }
        int version = 1;
        JsonElement v = data.get("contract_version");
        if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
            version = v.getAsInt();
        }
        List<String> sites = new ArrayList<String>();
        JsonElement s = data.get("eval_allowed_sites");
        if (s != null && s.isJsonArray()) {
            for (JsonElement e : s.getAsJsonArray()) {
                if (e.isJsonPrimitive()) {
                    sites.add(e.getAsString());
                }
            }
        }
        Set<String> features = new LinkedHashSet<String>();
        JsonElement f = data.get("features");
        if (f != null && f.isJsonArray()) {
            for (JsonElement e : f.getAsJsonArray()) {
                if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
                    features.add(e.getAsString());
                }
            }
        }
        String username = string(data, "bot_username");
        String display = string(data, "bot_display_name");
        if (display == null) {
            display = username != null ? username : "Agent";
        }
        return new AgentCommand(id, action, args, bot, username, display, channel, deadline, version, sites, features);
    }

    /** {@code browser_resolved} and {@code browser_cancel}: the command's id. */
    public static String decodeId(JsonObject data) {
        return data == null ? null : string(data, "id");
    }

    public long deadlineMs() {
        return deadlineMs;
    }

    public void setDeadlineMs(long deadlineMs) {
        this.deadlineMs = deadlineMs;
    }

    /** The bot's display name, else its username. */
    public String botName() {
        return botDisplayName.isEmpty() ? botUsername : botDisplayName;
    }

    public String string(String key) {
        JsonElement e = args.get(key);
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
            return e.getAsString();
        }
        return null;
    }

    /** A number, or a string such as {@code "3"} or {@code "[3]"} (models write both). */
    public Integer integer(String key) {
        JsonElement e = args.get(key);
        if (e == null || !e.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isNumber()) {
            return (int) p.getAsDouble();
        }
        if (p.isString()) {
            String s = p.getAsString();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '[' && c != ']' && c != '@' && c != 'e' && c != ' ') {
                    b.append(c);
                }
            }
            try {
                return Integer.parseInt(b.toString());
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    public Boolean bool(String key) {
        JsonElement e = args.get(key);
        if (e == null || !e.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isBoolean()) {
            return p.getAsBoolean();
        }
        if (p.isNumber()) {
            return p.getAsDouble() != 0;
        }
        String s = p.getAsString().toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("yes");
    }

    public Double number(String key) {
        JsonElement e = args.get(key);
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            return e.getAsDouble();
        }
        return null;
    }

    static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            return null;
        }
        return e.getAsString();
    }

    static JsonArray strings(List<String> values) {
        JsonArray a = new JsonArray();
        for (String v : values) {
            a.add(v);
        }
        return a;
    }

    @Override
    public String toString() {
        return action + " " + id.substring(0, Math.min(8, id.length()));
    }
}
