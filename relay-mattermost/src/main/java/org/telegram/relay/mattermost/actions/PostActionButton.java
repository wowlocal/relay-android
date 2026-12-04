package org.telegram.relay.mattermost.actions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A button under a post (docs/relay-post-actions.md; iOS {@code PostActionButtons.swift}), as a plain value the
 * bridge turns into Telegram's inline keyboard:
 * <ul>
 *   <li>an action of Mattermost's interactive message attachments ({@code props.attachments[].actions}): a tap is
 *       {@code POST /posts/{post}/actions/{id}} ({@code selected_option} for menus);</li>
 *   <li>a choice of an agent's typed approval prompt ({@link AgentApprovalPrompt}): a tap posts the command the prompt
 *       asks for;</li>
 *   <li>the answered prompt: one disabled button.</li>
 * </ul>
 */
public final class PostActionButton {
    public enum Style {
        PLAIN,
        PRIMARY,
        SUCCESS,
        DANGER
    }

    public enum KindType {
        /** An attachment action. */
        INTEGRATION,
        /** Posts {@link Kind#command} as the user's message in the prompt's channel and thread. */
        REPLY,
        /** Shows what was answered; does nothing. */
        ANSWERED
    }

    /** One option of a menu. */
    public static final class Option {
        public final String text;
        public final String value;

        public Option(String text, String value) {
            this.text = text;
            this.value = value;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Option)) {
                return false;
            }
            Option other = (Option) o;
            return text.equals(other.text) && value.equals(other.value);
        }

        @Override
        public int hashCode() {
            return text.hashCode() * 31 + value.hashCode();
        }

        @Override
        public String toString() {
            return text + "=" + value;
        }
    }

    /** One action of a message attachment. */
    public static final class Integration {
        public final String id;
        public final String name;
        public final boolean isSelect;
        public final List<Option> options;
        /** {@code users} or {@code channels} for dynamic menus. */
        public final String dataSource;
        /** Set for actions of ephemeral posts, which are not in the database. */
        public final String cookie;

        public Integration(String id, String name) {
            this(id, name, false, Collections.<Option>emptyList(), "", "");
        }

        public Integration(String id, String name, boolean isSelect, List<Option> options, String dataSource, String cookie) {
            this.id = id;
            this.name = name;
            this.isSelect = isSelect;
            this.options = Collections.unmodifiableList(new ArrayList<Option>(options));
            this.dataSource = dataSource != null ? dataSource : "";
            this.cookie = cookie != null ? cookie : "";
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Integration)) {
                return false;
            }
            Integration other = (Integration) o;
            return id.equals(other.id) && name.equals(other.name) && isSelect == other.isSelect && options.equals(other.options)
                    && dataSource.equals(other.dataSource) && cookie.equals(other.cookie);
        }

        @Override
        public int hashCode() {
            return id.hashCode() * 31 + name.hashCode();
        }

        @Override
        public String toString() {
            return "Integration(" + id + ", " + name + (isSelect ? ", select " + options + " " + dataSource : "") + (cookie.isEmpty() ? "" : ", cookie") + ")";
        }
    }

    /** What a tap does. */
    public static final class Kind {
        public final KindType type;
        /** {@link KindType#INTEGRATION} only. */
        public final Integration integration;
        /** {@link KindType#REPLY} only. */
        public final String command;
        /** {@link KindType#REPLY} only. */
        public final AgentApprovalChoice choice;

        private Kind(KindType type, Integration integration, String command, AgentApprovalChoice choice) {
            this.type = type;
            this.integration = integration;
            this.command = command;
            this.choice = choice;
        }

        public static Kind integration(Integration integration) {
            return new Kind(KindType.INTEGRATION, integration, null, null);
        }

        public static Kind reply(String command, AgentApprovalChoice choice) {
            return new Kind(KindType.REPLY, null, command, choice);
        }

        public static Kind answered() {
            return new Kind(KindType.ANSWERED, null, null, null);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Kind)) {
                return false;
            }
            Kind other = (Kind) o;
            return type == other.type && eq(integration, other.integration) && eq(command, other.command) && choice == other.choice;
        }

        @Override
        public int hashCode() {
            return type.hashCode();
        }

        @Override
        public String toString() {
            switch (type) {
                case INTEGRATION:
                    return integration.toString();
                case REPLY:
                    return "Reply(" + command + ", " + choice + ")";
                default:
                    return "Answered";
            }
        }
    }

    public final String title;
    public final Style style;
    public final boolean isDisabled;
    public final Kind kind;

    public PostActionButton(String title, Style style, boolean isDisabled, Kind kind) {
        this.title = title;
        this.style = style;
        this.isDisabled = isDisabled;
        this.kind = kind;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof PostActionButton)) {
            return false;
        }
        PostActionButton other = (PostActionButton) o;
        return title.equals(other.title) && style == other.style && isDisabled == other.isDisabled && kind.equals(other.kind);
    }

    @Override
    public int hashCode() {
        return title.hashCode();
    }

    @Override
    public String toString() {
        return "Button(" + title + ", " + style + (isDisabled ? ", disabled" : "") + ", " + kind + ")";
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }
}
