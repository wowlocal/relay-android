package org.telegram.relay.mattermost.widgets;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Telegram's «edited» mark ({@code edit_hide}) for a post the server says was edited (iOS
 * {@code MattermostSyncCore/Mapping/EditedMark.swift}). Hidden when the edit is how the post works rather than a
 * change of what someone said: an agent's progress post ({@code props.relay_progress}, edited to show each step) and
 * a bot's widget card ({@code props.relay_widget}, GENU-210: the bot patches the card and its caption when a button is
 * tapped or the state settles; Telegram never marks a bot's inline-keyboard answers as edited). A person's edited
 * post keeps the mark, also when it carries such props.
 */
public final class EditedMark {
    public static final String WIDGET_PROPS_KEY = "relay_widget";

    private EditedMark() {}

    public static boolean hidden(boolean botAuthor, boolean progress, JsonObject props) {
        if (progress) {
            return true;
        }
        return botAuthor && hasWidgetProps(props);
    }

    static boolean hasWidgetProps(JsonObject props) {
        if (props == null || !props.has(WIDGET_PROPS_KEY)) {
            return false;
        }
        JsonElement value = props.get(WIDGET_PROPS_KEY);
        return value != null && !value.isJsonNull();
    }
}
