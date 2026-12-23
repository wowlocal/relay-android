package org.relaychat.agent.control;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** A report points to one agent DM or one server thread. Never send text from the chat. */
public final class AgentDialogFeedback {
    public enum Kind {
        PROBLEM("problem"), POSITIVE("positive");

        public final String wire;

        Kind(String wire) { this.wire = wire; }
    }

    public static final Kind DEFAULT_KIND = Kind.PROBLEM;
    public static final int MAX_COMMENT = 1000;
    public static final int MAX_VOICE_BYTES = 512 * 1024;

    private AgentDialogFeedback() {}

    public static boolean validComment(String comment) {
        return comment != null && comment.indexOf('\0') < 0 && comment.codePointCount(0, comment.length()) <= MAX_COMMENT;
    }

    /** A local thread ID must resolve. An unmapped topic must not become a whole-DM report. */
    public static JsonObject request(String id, String channel, long thread, String root, Kind kind, String comment) {
        return request(id, channel, thread, root, kind, comment, null);
    }

    public static JsonObject request(String id, String channel, long thread, String root, Kind kind, String comment, String audio) {
        if (channel == null || channel.isEmpty() || thread < 0 || thread > Integer.MAX_VALUE) return null;
        if (thread != 0 && (root == null || root.isEmpty())) return null;
        String text = comment == null ? "" : comment.trim();
        if (!validComment(text)) return null;
        JsonObject body = new JsonObject();
        body.addProperty("id", id);
        body.addProperty("kind", kind.wire);
        body.addProperty("channel_id", channel);
        if (thread != 0) body.addProperty("root_id", root);
        if (audio != null) {
            if (audio.isEmpty() || audio.length() > 4 * ((MAX_VOICE_BYTES + 2) / 3) || !text.isEmpty()) return null;
            body.addProperty("voice_m4a", audio);
        } else if (!text.isEmpty()) {
            body.addProperty("comment", text);
        }
        return body;
    }

    public static boolean acknowledged(int status, String body) {
        if (status != 200 && status != 201) return false;
        try {
            JsonElement ok = JsonParser.parseString(body).getAsJsonObject().get("ok");
            return ok != null && ok.isJsonPrimitive() && ok.getAsJsonPrimitive().isBoolean() && ok.getAsBoolean();
        } catch (RuntimeException invalid) {
            return false;
        }
    }
}
