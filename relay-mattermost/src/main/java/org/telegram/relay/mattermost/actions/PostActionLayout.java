package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * {@code props.attachments[].actions} → rows of buttons (iOS {@code PostActionLayout}), as Mattermost's clients lay
 * them out on a phone: buttons two to a row in their order, every menu on its own row. Actions without an id or a
 * name are skipped (the server can't route them).
 */
public final class PostActionLayout {
    private PostActionLayout() {
    }

    /** At most this many rows under one post (Mattermost sets no limit; a runaway integration shouldn't bury the chat). */
    public static final int MAX_ROWS = 12;

    /** Looks up what this device knows of a prompt (only asked when the post is a prompt). */
    public interface StateLookup {
        AgentApprovalState state();
    }

    /**
     * The buttons of a post: its attachments' actions when it has any; otherwise, for a post whose author may get typed
     * approval buttons and which has no message attachment at all, the buttons of the typed approval prompt in its
     * message (sent or closed: one disabled button); otherwise none. (A resolved Hermes card keeps an attachment and its
     * "`/approve` / `/deny`" text: no typed buttons.)
     *
     * @param typedAllowed the author is a bot ({@code is_bot}, never {@code props.from_bot}) the person has a direct
     *                     message channel with (the DM partner, or one of their own agents in a channel or group)
     */
    public static List<List<PostActionButton>> buttons(String message, JsonElement attachments, boolean typedAllowed, StateLookup states) {
        if (hasActions(attachments)) {
            return rows(attachments);
        }
        if (!typedAllowed) {
            return Collections.emptyList();
        }
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(message, attachments);
        if (prompt == null) {
            return Collections.emptyList();
        }
        return prompt.rows(states != null ? states.state() : AgentApprovalState.OPEN);
    }

    /** {@code attachments}: the {@code props.attachments} value. */
    public static List<List<PostActionButton>> rows(JsonElement attachments) {
        List<List<PostActionButton>> rows = new ArrayList<List<PostActionButton>>();
        if (attachments == null || !attachments.isJsonArray()) {
            return rows;
        }
        for (JsonElement attachment : attachments.getAsJsonArray()) {
            if (attachment == null || !attachment.isJsonObject()) {
                continue;
            }
            rows.addAll(rowsOfActions(attachment.getAsJsonObject().get("actions")));
        }
        return rows.size() > MAX_ROWS ? new ArrayList<List<PostActionButton>>(rows.subList(0, MAX_ROWS)) : rows;
    }

    /** Whether any attachment carries an action (button or menu), shown or not. */
    public static boolean hasActions(JsonElement attachments) {
        if (attachments == null || !attachments.isJsonArray()) {
            return false;
        }
        for (JsonElement attachment : attachments.getAsJsonArray()) {
            if (attachment != null && attachment.isJsonObject()) {
                JsonElement actions = attachment.getAsJsonObject().get("actions");
                if (actions != null && actions.isJsonArray() && actions.getAsJsonArray().size() > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    static List<List<PostActionButton>> rowsOfActions(JsonElement actions) {
        List<List<PostActionButton>> rows = new ArrayList<List<PostActionButton>>();
        if (actions == null || !actions.isJsonArray()) {
            return rows;
        }
        List<PostActionButton> pending = new ArrayList<PostActionButton>();
        for (JsonElement element : actions.getAsJsonArray()) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject action = element.getAsJsonObject();
            String id = orEmpty(scalarString(action.get("id")));
            String name = trim(orEmpty(scalarString(action.get("name"))));
            if (id.isEmpty() || name.isEmpty()) {
                continue;
            }
            boolean isSelect = "select".equals(scalarString(action.get("type")));
            List<PostActionButton.Option> options = new ArrayList<PostActionButton.Option>();
            JsonElement rawOptions = action.get("options");
            if (rawOptions != null && rawOptions.isJsonArray()) {
                for (JsonElement rawOption : rawOptions.getAsJsonArray()) {
                    if (rawOption == null || !rawOption.isJsonObject()) {
                        continue;
                    }
                    String text = scalarString(rawOption.getAsJsonObject().get("text"));
                    String value = scalarString(rawOption.getAsJsonObject().get("value"));
                    if (text != null && value != null) {
                        options.add(new PostActionButton.Option(text, value));
                    }
                }
            }
            PostActionButton.Integration integration = new PostActionButton.Integration(id, name, isSelect, options,
                    orEmpty(scalarString(action.get("data_source"))), orEmpty(scalarString(action.get("cookie"))));
            PostActionButton button = new PostActionButton(
                    isSelect ? name + " ▾" : name,
                    style(orEmpty(scalarString(action.get("style")))),
                    "true".equals(scalarString(action.get("disabled"))),
                    PostActionButton.Kind.integration(integration));
            if (isSelect) {
                if (!pending.isEmpty()) {
                    rows.add(pending);
                    pending = new ArrayList<PostActionButton>();
                }
                rows.add(Collections.singletonList(button));
            } else {
                pending.add(button);
                if (pending.size() == 2) {
                    rows.add(pending);
                    pending = new ArrayList<PostActionButton>();
                }
            }
        }
        if (!pending.isEmpty()) {
            rows.add(pending);
        }
        return rows;
    }

    /** Mattermost's button styles; {@code default}, {@code warning} and hex colours have no Telegram counterpart. */
    public static PostActionButton.Style style(String value) {
        String v = value == null ? "" : value.toLowerCase(Locale.ROOT);
        if (v.equals("good") || v.equals("success")) {
            return PostActionButton.Style.SUCCESS;
        }
        if (v.equals("danger")) {
            return PostActionButton.Style.DANGER;
        }
        if (v.equals("primary")) {
            return PostActionButton.Style.PRIMARY;
        }
        return PostActionButton.Style.PLAIN;
    }

    /** A JSON scalar as Mattermost's Go server reads it into a string (numbers and booleans included); null otherwise. */
    public static String scalarString(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean() ? "true" : "false";
        }
        if (primitive.isNumber()) {
            String text = primitive.getAsNumber().toString();
            // 2.0 → "2", as NSNumber prints it.
            if (text.endsWith(".0")) {
                text = text.substring(0, text.length() - 2);
            }
            return text;
        }
        return primitive.getAsString();
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }

    /** Trims whitespace and newlines (Unicode spaces too). */
    static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (Character.isWhitespace(s.charAt(start)) || Character.isSpaceChar(s.charAt(start)))) {
            start++;
        }
        while (end > start && (Character.isWhitespace(s.charAt(end - 1)) || Character.isSpaceChar(s.charAt(end - 1)))) {
            end--;
        }
        return s.substring(start, end);
    }
}
