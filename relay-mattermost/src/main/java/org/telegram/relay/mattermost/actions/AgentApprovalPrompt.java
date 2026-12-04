package org.telegram.relay.mattermost.actions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * An agent's typed approval prompt (iOS {@code AgentApprovalPrompt}): Hermes asks before a dangerous command, and on
 * Mattermost (without its {@code approval_buttons} card) the prompt only names the commands to type back:
 *
 * <pre>
 * ⚠️ **Hermes wants to run a command that needs your OK**
 * ```
 * rm -rf /tmp/x
 * ```
 * Why it was flagged: recursive delete
 *
 * Reply `/approve` to run it once, `/approve session` to allow this pattern for the rest of this session,
 * `/approve always` to allow it permanently, or `/deny` to cancel.
 * </pre>
 *
 * The wording follows the agent's language; the commands don't. A prompt is a bot's post with the command in a fenced
 * block and, outside it, inline-code commands of one prefix ({@code /} or {@code !}, Hermes's
 * {@code typed_command_prefix}) that include a deny and at least one approve. Its buttons post the very command the
 * prompt names.
 */
public final class AgentApprovalPrompt {
    public final String prefix;
    /** In the order once, session, always, deny. */
    public final List<AgentApprovalChoice> choices;

    public AgentApprovalPrompt(String prefix, List<AgentApprovalChoice> choices) {
        this.prefix = prefix;
        this.choices = Collections.unmodifiableList(new ArrayList<AgentApprovalChoice>(choices));
    }

    public String command(AgentApprovalChoice choice) {
        switch (choice) {
            case ONCE:
                return prefix + "approve";
            case SESSION:
                return prefix + "approve session";
            case ALWAYS:
                return prefix + "approve always";
            default:
                return prefix + "deny";
        }
    }

    /**
     * The prompt of a post: its message, when the post has no message attachments. Hermes's button card carries the
     * same text plus an attachment, also once resolved ({@code [{"text": "✅ Approved once"}]}): its buttons, or their
     * absence, are the card's own.
     */
    public static AgentApprovalPrompt parse(String message, com.google.gson.JsonElement attachments) {
        if (attachments != null && attachments.isJsonArray() && attachments.getAsJsonArray().size() > 0) {
            return null;
        }
        return parse(message);
    }

    /**
     * Whether a prompt post (as just re-fetched) still asks for exactly this reply: only the exact commands a prompt can
     * name, and only while the post still names this one (iOS {@code sendApprovalReply}).
     */
    public static boolean stillAsks(String message, com.google.gson.JsonElement attachments, String command, AgentApprovalChoice choice) {
        AgentApprovalPrompt prompt = parse(message, attachments);
        return prompt != null && choice != null && prompt.choices.contains(choice) && prompt.command(choice).equals(command);
    }

    /** The prompt in a post's message, or null. */
    public static AgentApprovalPrompt parse(String message) {
        if (message == null || message.length() > 64 * 1024) {
            return null;
        }
        String outside = outsideFencedBlocks(message);
        if (outside == null) {
            return null;
        }
        String prefix = null;
        EnumSet<AgentApprovalChoice> found = EnumSet.noneOf(AgentApprovalChoice.class);
        for (String span : inlineCodeSpans(outside)) {
            Object[] command = command(span);
            if (command == null) {
                continue;
            }
            String spanPrefix = (String) command[0];
            if (prefix != null && !prefix.equals(spanPrefix)) {
                return null;
            }
            prefix = spanPrefix;
            found.add((AgentApprovalChoice) command[1]);
        }
        if (prefix == null || !found.contains(AgentApprovalChoice.DENY) || found.size() < 2) {
            return null;
        }
        return new AgentApprovalPrompt(prefix, new ArrayList<AgentApprovalChoice>(found)); // EnumSet iterates in declaration order
    }

    /**
     * Rows of the prompt's buttons: two to a row, Deny last. {@code answered}: the choice already sent from this device,
     * shown alone and disabled.
     */
    public List<List<PostActionButton>> rows(AgentApprovalChoice answered) {
        List<List<PostActionButton>> rows = new ArrayList<List<PostActionButton>>();
        if (answered != null) {
            rows.add(Collections.singletonList(new PostActionButton("✓ " + answered.title, answered.style, true, PostActionButton.Kind.answered())));
            return rows;
        }
        List<PostActionButton> buttons = new ArrayList<PostActionButton>();
        for (AgentApprovalChoice choice : choices) {
            buttons.add(new PostActionButton(choice.title, choice.style, false, PostActionButton.Kind.reply(command(choice), choice)));
        }
        for (int i = 0; i < buttons.size(); i += 2) {
            rows.add(new ArrayList<PostActionButton>(buttons.subList(i, Math.min(i + 2, buttons.size()))));
        }
        return rows;
    }

    /** {@code /approve}, {@code /approve session}, {@code /approve always}, {@code /deny} (or with {@code !}): {prefix, choice}; nothing else. */
    static Object[] command(String span) {
        List<String> words = new ArrayList<String>();
        for (String word : span.split("[ \t]+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        if (words.isEmpty() || words.size() > 2) {
            return null;
        }
        String first = words.get(0);
        char prefix = first.charAt(0);
        if (prefix != '/' && prefix != '!') {
            return null;
        }
        String name = first.substring(1).toLowerCase(Locale.ROOT);
        String argument = words.size() == 2 ? words.get(1).toLowerCase(Locale.ROOT) : null;
        AgentApprovalChoice choice = null;
        if (name.equals("approve")) {
            if (argument == null) {
                choice = AgentApprovalChoice.ONCE;
            } else if (argument.equals("session")) {
                choice = AgentApprovalChoice.SESSION;
            } else if (argument.equals("always")) {
                choice = AgentApprovalChoice.ALWAYS;
            }
        } else if (name.equals("deny") && argument == null) {
            choice = AgentApprovalChoice.DENY;
        }
        return choice == null ? null : new Object[]{String.valueOf(prefix), choice};
    }

    /** The text outside ``` fences; null when there is no fenced block (no command shown) or one is unclosed. */
    static String outsideFencedBlocks(String text) {
        StringBuilder outside = new StringBuilder();
        boolean inFence = false;
        boolean sawFence = false;
        for (String line : text.split("\n", -1)) {
            if (trimSpaces(line).startsWith("```")) {
                inFence = !inFence;
                sawFence = true;
                outside.append('\n');
                continue;
            }
            if (!inFence) {
                outside.append(line).append('\n');
            }
        }
        return sawFence && !inFence ? outside.toString() : null;
    }

    /** Single-backtick spans on one line. */
    static List<String> inlineCodeSpans(String text) {
        List<String> spans = new ArrayList<String>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("`", -1);
            // Odd indexes are inside backticks when the line's backticks pair up.
            for (int index = 1; index < parts.length - 1; index += 2) {
                String span = trimSpaces(parts[index]);
                if (!span.isEmpty()) {
                    spans.add(span);
                }
            }
        }
        return spans;
    }

    /** Trims spaces and tabs (Swift's {@code .whitespaces}: no newlines). */
    static String trimSpaces(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isSpace(s.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == ' ' || (Character.isSpaceChar(c) && c != '\n' && c != '\r');
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof AgentApprovalPrompt)) {
            return false;
        }
        AgentApprovalPrompt other = (AgentApprovalPrompt) o;
        return prefix.equals(other.prefix) && choices.equals(other.choices);
    }

    @Override
    public int hashCode() {
        return prefix.hashCode() * 31 + choices.hashCode();
    }

    @Override
    public String toString() {
        return "AgentApprovalPrompt(" + prefix + ", " + choices + ")";
    }
}
