package org.telegram.relay.mattermost.actions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * Whether a typed prompt is still the one a typed answer would reach (iOS {@code AgentApprovalPending}). Hermes
 * resolves a session's <em>oldest</em> pending approval on {@code /approve} or {@code /deny}, not the one a person
 * looks at, so a tap sends its command only when the prompt is the agent's only open request in its channel and thread
 * (docs/relay-post-actions.md, "Guards").
 */
public final class AgentApprovalPending {
    private AgentApprovalPending() {
    }

    public static final class Item {
        public final String id;
        public final String userId;
        /** The thread root; empty for a top-level post. */
        public final String rootId;
        /** Milliseconds. */
        public final long createAt;
        public final String message;
        public final boolean hasAttachments;
        public final boolean isDeleted;

        public Item(String id, String userId, String rootId, long createAt, String message) {
            this(id, userId, rootId, createAt, message, false, false);
        }

        public Item(String id, String userId, String rootId, long createAt, String message, boolean hasAttachments, boolean isDeleted) {
            this.id = id != null ? id : "";
            this.userId = userId != null ? userId : "";
            this.rootId = rootId != null ? rootId : "";
            this.createAt = createAt;
            this.message = message != null ? message : "";
            this.hasAttachments = hasAttachments;
            this.isDeleted = isDeleted;
        }
    }

    public enum Verdict {
        PENDING,
        /** An approve or deny was posted after it. */
        ANSWERED,
        /** The agent asked again after it. */
        SUPERSEDED,
        /** An older request of the agent is still open there: a typed answer would resolve that one. */
        EARLIER_OPEN,
        /** Past its stated deadline. */
        EXPIRED,
        /** Not a typed prompt of this agent (any more). */
        NOT_A_PROMPT
    }

    /** How far back {@code posts} must reach: older open prompts could still be pending. */
    public static long windowStart(Item prompt, int deadlineSeconds) {
        return prompt.createAt - (long) deadlineSeconds * 1000 - 60_000;
    }

    private static final class Open {
        final String id;
        final long until;

        Open(String id, long until) {
            this.id = id;
            this.until = until;
        }
    }

    /**
     * {@code posts}: the channel's posts from {@link #windowStart} on (any thread; only the prompt's thread counts), the
     * prompt included or not. {@code now} in milliseconds.
     */
    public static Verdict verdict(Item prompt, List<Item> posts, long now) {
        AgentApprovalPrompt parsed = prompt.isDeleted ? null : AgentApprovalPrompt.parse(prompt.message, prompt.hasAttachments);
        if (parsed == null) {
            return Verdict.NOT_A_PROMPT;
        }
        if (now > prompt.createAt + (long) parsed.deadlineSeconds * 1000) {
            return Verdict.EXPIRED;
        }
        List<Item> all = new ArrayList<Item>();
        for (Item item : posts) {
            if (item.rootId.equals(prompt.rootId) && !item.isDeleted && !item.id.equals(prompt.id)) {
                all.add(item);
            }
        }
        all.add(prompt);
        Collections.sort(all, new Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                int c = Long.compare(a.createAt, b.createAt);
                return c != 0 ? c : a.id.compareTo(b.id);
            }
        });
        // Replay Hermes's queue: each prompt of the agent opens a request until its deadline; each answer closes the
        // oldest open one.
        List<Open> open = new ArrayList<Open>();
        for (Item item : all) {
            removeExpired(open, item.createAt);
            if (item.userId.equals(prompt.userId)) {
                AgentApprovalPrompt other = AgentApprovalPrompt.parse(item.message, item.hasAttachments);
                if (other != null) {
                    if (item.createAt > prompt.createAt) {
                        return Verdict.SUPERSEDED;
                    }
                    open.add(new Open(item.id, item.createAt + (long) other.deadlineSeconds * 1000));
                }
            } else if (AgentApprovalPrompt.isAnswer(item.message)) {
                if (item.createAt > prompt.createAt) {
                    // Any answer after the prompt: whichever request it reached, don't send a second one blind.
                    return Verdict.ANSWERED;
                }
                if (!open.isEmpty()) {
                    open.remove(0);
                }
            }
        }
        removeExpired(open, now);
        if (open.isEmpty()) {
            return Verdict.ANSWERED;
        }
        return open.get(0).id.equals(prompt.id) ? Verdict.PENDING : Verdict.EARLIER_OPEN;
    }

    private static void removeExpired(List<Open> open, long at) {
        for (Iterator<Open> it = open.iterator(); it.hasNext(); ) {
            if (it.next().until < at) {
                it.remove();
            }
        }
    }
}
