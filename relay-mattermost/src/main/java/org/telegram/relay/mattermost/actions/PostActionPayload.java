package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * What a tapped button carries (a Telegram callback button's {@code data}), so the tap needs no lookup beyond the post
 * (iOS {@code MattermostPostActionData}):
 * <ul>
 *   <li>{@code {"kind":"mm-action","actionId":…,"name":…,"isSelect":…,"options":[{"text","value"}],"dataSource":…,"cookie":…}}:
 *       {@code POST /posts/{post}/actions/{actionId}};</li>
 *   <li>{@code {"kind":"mm-reply","command":"/approve","choice":"once","rootId":…}}: posts the command as the user's
 *       message in the prompt's channel and thread.</li>
 * </ul>
 * Answered and disabled buttons carry no payload (Telegram's disabled button type).
 */
public final class PostActionPayload {
    public static final String KIND_ACTION = "mm-action";
    public static final String KIND_REPLY = "mm-reply";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public final String kind;
    /** {@link #KIND_ACTION} only. */
    public final PostActionButton.Integration integration;
    /** {@link #KIND_REPLY} only. */
    public final String command;
    public final AgentApprovalChoice choice;
    /** The prompt's thread root ({@code ""} for a top-level prompt); informative, the bridge uses the post's own. */
    public final String rootId;

    private PostActionPayload(String kind, PostActionButton.Integration integration, String command, AgentApprovalChoice choice, String rootId) {
        this.kind = kind;
        this.integration = integration;
        this.command = command;
        this.choice = choice;
        this.rootId = rootId != null ? rootId : "";
    }

    public static PostActionPayload action(PostActionButton.Integration integration) {
        return new PostActionPayload(KIND_ACTION, integration, null, null, null);
    }

    public static PostActionPayload reply(String command, AgentApprovalChoice choice, String rootId) {
        return new PostActionPayload(KIND_REPLY, null, command, choice, rootId);
    }

    /** The payload of a button, or null for one that does nothing (disabled, answered). */
    public static PostActionPayload of(PostActionButton button, String rootId) {
        if (button.isDisabled) {
            return null;
        }
        switch (button.kind.type) {
            case INTEGRATION:
                return action(button.kind.integration);
            case REPLY:
                return reply(button.kind.command, button.kind.choice, rootId);
            default:
                return null;
        }
    }

    public boolean isAction() {
        return KIND_ACTION.equals(kind);
    }

    public boolean isReply() {
        return KIND_REPLY.equals(kind);
    }

    public byte[] encode() {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        if (isAction()) {
            o.addProperty("actionId", integration.id);
            o.addProperty("name", integration.name);
            o.addProperty("isSelect", integration.isSelect);
            JsonArray options = new JsonArray();
            for (PostActionButton.Option option : integration.options) {
                JsonObject item = new JsonObject();
                item.addProperty("text", option.text);
                item.addProperty("value", option.value);
                options.add(item);
            }
            o.add("options", options);
            o.addProperty("dataSource", integration.dataSource);
            o.addProperty("cookie", integration.cookie);
        } else {
            o.addProperty("command", command);
            o.addProperty("choice", choice != null ? choice.rawValue : "");
            o.addProperty("rootId", rootId);
        }
        return o.toString().getBytes(UTF8);
    }

    /** Our payload in a callback button's data, or null for any other data. */
    public static PostActionPayload decode(byte[] data) {
        if (data == null || data.length < 2 || data[0] != '{') {
            return null;
        }
        try {
            JsonElement parsed = JsonParser.parseString(new String(data, UTF8));
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonObject o = parsed.getAsJsonObject();
            String kind = string(o, "kind");
            if (KIND_ACTION.equals(kind)) {
                String id = string(o, "actionId");
                if (id.isEmpty()) {
                    return null;
                }
                List<PostActionButton.Option> options = new ArrayList<PostActionButton.Option>();
                JsonElement raw = o.get("options");
                if (raw != null && raw.isJsonArray()) {
                    for (JsonElement item : raw.getAsJsonArray()) {
                        if (item.isJsonObject()) {
                            options.add(new PostActionButton.Option(string(item.getAsJsonObject(), "text"), string(item.getAsJsonObject(), "value")));
                        }
                    }
                }
                boolean isSelect = o.has("isSelect") && o.get("isSelect").isJsonPrimitive() && o.get("isSelect").getAsBoolean();
                return action(new PostActionButton.Integration(id, string(o, "name"), isSelect, options, string(o, "dataSource"), string(o, "cookie")));
            }
            if (KIND_REPLY.equals(kind)) {
                String command = string(o, "command");
                AgentApprovalChoice choice = AgentApprovalChoice.of(string(o, "choice"));
                if (command.isEmpty() || choice == null) {
                    return null;
                }
                return reply(command, choice, string(o, "rootId"));
            }
        } catch (RuntimeException ignore) {
        }
        return null;
    }

    private static String string(JsonObject o, String key) {
        String value = PostActionLayout.scalarString(o.get(key));
        return value != null ? value : "";
    }

    /** The JSON body of {@code POST /posts/{id}/actions/{action}}: {@code {}}, or with {@code selected_option} / {@code cookie}. */
    public static JsonObject actionBody(String selectedOption, String cookie) {
        JsonObject body = new JsonObject();
        if (selectedOption != null) {
            body.addProperty("selected_option", selectedOption);
        }
        if (cookie != null && !cookie.isEmpty()) {
            body.addProperty("cookie", cookie);
        }
        return body;
    }
}
