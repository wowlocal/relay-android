package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonElement;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * If you don't answer within 5 minutes it will NOT run.
 * </pre>
 *
 * The wording follows the agent's language; the commands don't. A prompt is a bot's post without attachments, with the
 * command in a fenced block and, in the text after the last fence, inline-code commands of one prefix ({@code /} or
 * {@code !}, Hermes's {@code typed_command_prefix}) that include a deny and at least one approve. Only the text after
 * the last fence counts, so a command that itself contains fences and backticks can't add choices.
 */
public final class AgentApprovalPrompt {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    public static final int DEFAULT_DEADLINE_SECONDS = 300;

    public final String prefix;
    /** In the order once, session, always, deny. */
    public final List<AgentApprovalChoice> choices;
    /** How long the agent waits (its stated deadline; Hermes's default 5 minutes when the text names none). */
    public final int deadlineSeconds;

    public AgentApprovalPrompt(String prefix, List<AgentApprovalChoice> choices) {
        this(prefix, choices, DEFAULT_DEADLINE_SECONDS);
    }

    public AgentApprovalPrompt(String prefix, List<AgentApprovalChoice> choices, int deadlineSeconds) {
        this.prefix = prefix;
        this.choices = Collections.unmodifiableList(new ArrayList<AgentApprovalChoice>(choices));
        this.deadlineSeconds = deadlineSeconds;
    }

    public String command(AgentApprovalChoice choice) {
        return command(choice, null);
    }

    /**
     * The command for {@code choice}; {@code mention} (the agent's username) in channels and groups, where Hermes only
     * reads posts that mention it (it strips the mention before reading the command).
     */
    public String command(AgentApprovalChoice choice, String mention) {
        String command;
        switch (choice) {
            case ONCE:
                command = prefix + "approve";
                break;
            case SESSION:
                command = prefix + "approve session";
                break;
            case ALWAYS:
                command = prefix + "approve always";
                break;
            default:
                command = prefix + "deny";
                break;
        }
        if (mention != null && !mention.isEmpty()) {
            return "@" + mention + " " + command;
        }
        return command;
    }

    /**
     * The prompt of a post: its message, when the post has no message attachments. Hermes's button card carries the
     * same text plus an attachment, also once resolved ({@code [{"text": "✅ Approved once"}]}): its buttons, or their
     * absence, are the card's own.
     */
    public static AgentApprovalPrompt parse(String message, JsonElement attachments) {
        if (attachments != null && attachments.isJsonArray() && attachments.getAsJsonArray().size() > 0) {
            return null;
        }
        return parse(message);
    }

    /** {@link #parse(String, JsonElement)} for a post known only to have attachments or not. */
    static AgentApprovalPrompt parse(String message, boolean hasAttachments) {
        return hasAttachments ? null : parse(message);
    }

    /** The prompt in a post's message, or null. */
    public static AgentApprovalPrompt parse(String message) {
        if (message == null || message.getBytes(UTF8).length > 64 * 1024) {
            return null;
        }
        String tail = textAfterLastFence(message);
        if (tail == null) {
            return null;
        }
        String prefix = null;
        EnumSet<AgentApprovalChoice> found = EnumSet.noneOf(AgentApprovalChoice.class);
        for (String span : inlineCodeSpans(tail)) {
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
        // EnumSet iterates in declaration order: once, session, always, deny.
        return new AgentApprovalPrompt(prefix, new ArrayList<AgentApprovalChoice>(found), deadlineSeconds(tail));
    }

    /** Rows of the prompt's buttons: two to a row, Deny last; a sent or closed prompt is one disabled button. */
    public List<List<PostActionButton>> rows(AgentApprovalState state) {
        List<List<PostActionButton>> rows = new ArrayList<List<PostActionButton>>();
        if (state != null && state.type == AgentApprovalState.Type.SENT) {
            rows.add(Collections.singletonList(new PostActionButton("✓ Sent: " + state.choice.title, state.choice.style, true, PostActionButton.Kind.answered())));
            return rows;
        }
        if (state != null && state.type == AgentApprovalState.Type.CLOSED) {
            rows.add(Collections.singletonList(new PostActionButton(AgentApprovalState.CLOSED_TITLE, PostActionButton.Style.PLAIN, true, PostActionButton.Kind.answered())));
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

    /**
     * A stable fingerprint of a prompt's text (FNV-1a 64 over UTF-8, hex): the button carries it, and a tap is refused
     * when the post on the server no longer has the same text.
     */
    public static String fingerprint(String message) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : (message != null ? message : "").getBytes(UTF8)) {
            hash ^= (b & 0xff);
            hash *= 0x100000001b3L;
        }
        return String.format(Locale.ROOT, "%016x", hash);
    }

    /** {@code /approve}, {@code /approve session}, {@code /approve always}, {@code /deny} (or with {@code !}): {prefix, choice}; nothing else. */
    static Object[] command(String span) {
        List<String> words = words(span);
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

    /** Whether a post's text answers a prompt: an approve or deny command, alone (after an optional {@code @mention}). */
    public static boolean isAnswer(String message) {
        if (message == null) {
            return false;
        }
        String text = message.trim();
        if (text.startsWith("@")) {
            int space = -1;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == ' ' || text.charAt(i) == '\n') {
                    space = i;
                    break;
                }
            }
            if (space >= 0) {
                text = text.substring(space).trim();
            }
        }
        List<String> words = words(text);
        if (words.isEmpty()) {
            return false;
        }
        String first = words.get(0).toLowerCase(Locale.ROOT);
        char prefix = first.charAt(0);
        if (prefix != '/' && prefix != '!') {
            return false;
        }
        String name = first.substring(1);
        return name.equals("approve") || name.equals("deny");
    }

    private static List<String> words(String text) {
        List<String> words = new ArrayList<String>();
        for (String word : text.split("[ \t]+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words;
    }

    /**
     * The text after the last fenced block; null without a complete fenced block. Fences follow CommonMark: a block
     * opened by N backticks closes on a line of at least N backticks and nothing else.
     */
    static String textAfterLastFence(String text) {
        int fence = 0;
        List<String> tail = new ArrayList<String>();
        boolean sawBlock = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = trimSpaces(line);
            int ticks = 0;
            while (ticks < trimmed.length() && trimmed.charAt(ticks) == '`') {
                ticks++;
            }
            if (fence == 0) {
                if (ticks >= 3) {
                    fence = ticks;
                    tail.clear();
                } else {
                    tail.add(line);
                }
            } else if (ticks >= fence && ticks == trimmed.length()) {
                fence = 0;
                sawBlock = true;
                tail.clear();
            }
        }
        if (!sawBlock || fence != 0) {
            return null;
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < tail.size(); i++) {
            if (i > 0) {
                joined.append('\n');
            }
            joined.append(tail.get(i));
        }
        return joined.toString();
    }

    private static final Pattern DEADLINE = Pattern.compile("within\\s+(\\d+)\\s*(second|sec|minute|min|hour|hr)s?\\b", Pattern.CASE_INSENSITIVE);

    /** The stated deadline: "within 5 minutes" / "30 seconds" / "1 hour" (English, Hermes's default wording); otherwise Hermes's default. */
    static int deadlineSeconds(String text) {
        Matcher m = DEADLINE.matcher(text);
        if (!m.find()) {
            return DEFAULT_DEADLINE_SECONDS;
        }
        int number;
        try {
            number = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return DEFAULT_DEADLINE_SECONDS;
        }
        if (number <= 0) {
            return DEFAULT_DEADLINE_SECONDS;
        }
        String unit = m.group(2).toLowerCase(Locale.ROOT);
        if (unit.equals("second") || unit.equals("sec")) {
            return number;
        }
        if (unit.equals("hour") || unit.equals("hr")) {
            return number * 3600;
        }
        return number * 60;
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
        return c == ' ' || c == '\t' || (Character.isSpaceChar(c) && c != '\n' && c != '\r');
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof AgentApprovalPrompt)) {
            return false;
        }
        AgentApprovalPrompt other = (AgentApprovalPrompt) o;
        return prefix.equals(other.prefix) && choices.equals(other.choices) && deadlineSeconds == other.deadlineSeconds;
    }

    @Override
    public int hashCode() {
        return prefix.hashCode() * 31 + choices.hashCode();
    }

    @Override
    public String toString() {
        return "AgentApprovalPrompt(" + prefix + ", " + choices + ", " + deadlineSeconds + " s)";
    }
}
