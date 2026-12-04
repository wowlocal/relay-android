package org.telegram.relay.mattermost.actions;

/**
 * What this device knows of a typed prompt (iOS {@code AgentApprovalState}): nothing yet (its buttons), the answer it
 * sent (the agent's reply in the chat confirms it), or that it is no longer pending (answered elsewhere, superseded,
 * expired).
 */
public final class AgentApprovalState {
    public enum Type {
        OPEN,
        SENT,
        CLOSED
    }

    public static final String CLOSED_TITLE = "No longer pending";
    public static final String CLOSED_MESSAGE = "This request is no longer pending.";

    public static final AgentApprovalState OPEN = new AgentApprovalState(Type.OPEN, null);
    public static final AgentApprovalState CLOSED = new AgentApprovalState(Type.CLOSED, null);

    public final Type type;
    /** {@link Type#SENT} only. */
    public final AgentApprovalChoice choice;

    private AgentApprovalState(Type type, AgentApprovalChoice choice) {
        this.type = type;
        this.choice = choice;
    }

    public static AgentApprovalState sent(AgentApprovalChoice choice) {
        return new AgentApprovalState(Type.SENT, choice);
    }

    public boolean isOpen() {
        return type == Type.OPEN;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof AgentApprovalState && ((AgentApprovalState) o).type == type && ((AgentApprovalState) o).choice == choice;
    }

    @Override
    public int hashCode() {
        return type.hashCode() * 31 + (choice != null ? choice.hashCode() : 0);
    }

    @Override
    public String toString() {
        return type == Type.SENT ? "sent(" + choice.rawValue + ")" : type.name().toLowerCase(java.util.Locale.ROOT);
    }
}
