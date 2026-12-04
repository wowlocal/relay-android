package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * The answers this device sent to typed prompts, by post id, kept 30 days (iOS {@code AgentApprovalAnswers}): one JSON
 * value {@code {postId: {"at": seconds, "state": "once"|…|"closed"}}} in the account's key/value store under
 * {@link #CURSOR_KEY}, so a prompt keeps its single disabled button when the post is converted again (refetch, edit).
 */
public final class AgentApprovalAnswers {
    public static final String CURSOR_KEY = "agent-approval-answers";
    public static final long MAX_AGE_SECONDS = 30L * 24 * 3600;

    public static final class Entry {
        /** An {@link AgentApprovalChoice} raw value, or "closed". */
        public final String state;
        /** Seconds since 1970. */
        public final long at;

        public Entry(String state, long at) {
            this.state = state;
            this.at = at;
        }
    }

    /** Sorted, so the stored JSON is stable. */
    public final Map<String, Entry> entries = new TreeMap<String, Entry>();

    public AgentApprovalAnswers() {
    }

    /** From the stored JSON; empty for none or garbage. */
    public static AgentApprovalAnswers fromCursor(String cursor) {
        AgentApprovalAnswers answers = new AgentApprovalAnswers();
        if (cursor == null || cursor.isEmpty()) {
            return answers;
        }
        try {
            JsonElement parsed = JsonParser.parseString(cursor);
            if (!parsed.isJsonObject()) {
                return answers;
            }
            for (Map.Entry<String, JsonElement> e : parsed.getAsJsonObject().entrySet()) {
                if (!e.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject o = e.getValue().getAsJsonObject();
                String state = PostActionLayout.scalarString(o.get("state"));
                JsonElement at = o.get("at");
                if (state == null || at == null || !at.isJsonPrimitive() || !at.getAsJsonPrimitive().isNumber()) {
                    continue;
                }
                answers.entries.put(e.getKey(), new Entry(state, at.getAsLong()));
            }
        } catch (RuntimeException ignore) {
            answers.entries.clear();
        }
        return answers;
    }

    public String cursor() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("at", e.getValue().at);
            entry.addProperty("state", e.getValue().state);
            o.add(e.getKey(), entry);
        }
        return o.toString();
    }

    public AgentApprovalState state(String postId) {
        Entry entry = postId != null ? entries.get(postId) : null;
        if (entry == null) {
            return AgentApprovalState.OPEN;
        }
        AgentApprovalChoice choice = AgentApprovalChoice.of(entry.state);
        return choice != null ? AgentApprovalState.sent(choice) : AgentApprovalState.CLOSED;
    }

    /** Records {@code state} and drops entries older than 30 days. {@code now} in seconds. */
    public void set(String postId, AgentApprovalState state, long now) {
        if (state.type == AgentApprovalState.Type.OPEN) {
            entries.remove(postId);
        } else if (state.type == AgentApprovalState.Type.SENT) {
            entries.put(postId, new Entry(state.choice.rawValue, now));
        } else {
            entries.put(postId, new Entry("closed", now));
        }
        for (Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
            if (now - it.next().getValue().at > MAX_AGE_SECONDS) {
                it.remove();
            }
        }
    }
}
