package org.telegram.relay.mattermost.actions;

/**
 * The approval prompts answered from this device ("answered: &lt;choice&gt;" per post), in the account's key/value
 * store, so a prompt keeps its single "✓ &lt;choice&gt;" button when the post is converted again (refetch, edit).
 */
public final class PostActionAnswers {
    /** The account's key/value store (Relay's per-account SQLite {@code kv} table on Android). */
    public interface Store {
        String get(String key);

        void put(String key, String value);
    }

    static final String PREFIX = "post_action_answer:";

    private final Store store;

    public PostActionAnswers(Store store) {
        this.store = store;
    }

    public static String key(String postId) {
        return PREFIX + postId;
    }

    /** The answer sent for the prompt in {@code postId}, or null. */
    public AgentApprovalChoice answered(String postId) {
        if (postId == null || postId.isEmpty()) {
            return null;
        }
        String value = store.get(key(postId));
        if (value == null || !value.startsWith("answered: ")) {
            return null;
        }
        return AgentApprovalChoice.of(value.substring("answered: ".length()));
    }

    public void remember(String postId, AgentApprovalChoice choice) {
        if (postId == null || postId.isEmpty() || choice == null) {
            return;
        }
        store.put(key(postId), "answered: " + choice.rawValue);
    }
}
