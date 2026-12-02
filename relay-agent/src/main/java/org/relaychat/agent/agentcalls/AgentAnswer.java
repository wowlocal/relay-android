package org.relaychat.agent.agentcalls;

import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

/**
 * What {@code POST /__relay/agent} answers the page (iOS {@code RelayAppNative.json} / {@code failure}): an HTTP status
 * and a JSON object; the page's {@code relay.agent} throws {@code RelayAgentError(out)} unless {@code out.ok}.
 */
public final class AgentAnswer {
    /** The {@code RelayAgentError.code}s the device itself produces (the bot's own come through as they are). */
    public static final String AGENT_UNAVAILABLE = "agent_unavailable";
    public static final String RATE_LIMITED = "rate_limited";
    public static final String TIMEOUT = "timeout";
    public static final String CANCELLED = "cancelled";
    public static final String NETWORK = "network";
    public static final String BAD_ARGS = "bad_args";
    public static final String BRIDGE = "bridge";

    public final int status;
    public final JsonObject body;

    public AgentAnswer(int status, JsonObject body) {
        this.status = status;
        this.body = body;
    }

    static AgentAnswer json(int status, JsonObject body) {
        return new AgentAnswer(status, body);
    }

    static AgentAnswer failure(int status, String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", message);
        return new AgentAnswer(status, o);
    }

    public boolean ok() {
        return Util.bool(body, "ok", false);
    }

    public String error() {
        return Util.str(body, "error");
    }

    public byte[] bytes() {
        return Util.toBytes(body);
    }

    @Override
    public String toString() {
        return status + " " + Util.toJson(body);
    }
}
