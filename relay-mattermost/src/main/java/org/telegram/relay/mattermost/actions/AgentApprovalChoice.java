package org.telegram.relay.mattermost.actions;

/** The answers of an agent's approval (Hermes {@code approvals}: {@code once}, {@code session}, {@code always}, {@code deny}). */
public enum AgentApprovalChoice {
    ONCE("once", "Allow Once", PostActionButton.Style.SUCCESS),
    SESSION("session", "Allow Session", PostActionButton.Style.PLAIN),
    ALWAYS("always", "Always Allow", PostActionButton.Style.PLAIN),
    DENY("deny", "Deny", PostActionButton.Style.DANGER);

    /** Hermes's name of the answer. */
    public final String rawValue;
    /** Hermes's own button label ({@code gateway.exec_approval.action_*}). */
    public final String title;
    public final PostActionButton.Style style;

    AgentApprovalChoice(String rawValue, String title, PostActionButton.Style style) {
        this.rawValue = rawValue;
        this.title = title;
        this.style = style;
    }

    /** The choice of a raw value, or null. */
    public static AgentApprovalChoice of(String rawValue) {
        if (rawValue == null) {
            return null;
        }
        for (AgentApprovalChoice choice : values()) {
            if (choice.rawValue.equals(rawValue)) {
                return choice;
            }
        }
        return null;
    }
}
