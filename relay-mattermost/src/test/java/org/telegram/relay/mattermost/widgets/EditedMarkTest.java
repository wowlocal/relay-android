package org.telegram.relay.mattermost.widgets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

public class EditedMarkTest {
    private static JsonObject props(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    /** GENU-210: a bot's widget card the bot updates (its caption patched on a tap) shows no «изменено». */
    @Test
    public void botWidgetCardHidesTheMark() {
        assertTrue(EditedMark.hidden(true, false, props("{\"relay_widget\":{\"v\":1,\"html\":\"<b>x</b>\"}}")));
    }

    @Test
    public void progressPostHidesTheMark() {
        assertTrue(EditedMark.hidden(true, true, null));
    }

    @Test
    public void ordinaryEditsKeepTheMark() {
        assertFalse(EditedMark.hidden(true, false, null));
        assertFalse(EditedMark.hidden(true, false, props("{\"from_bot\":\"true\"}")));
        assertFalse(EditedMark.hidden(true, false, props("{\"relay_widget\":null}")));
        // A person's post with widget props is not a bot's card: their edit stays marked.
        assertFalse(EditedMark.hidden(false, false, props("{\"relay_widget\":{\"v\":1,\"html\":\"x\"}}")));
    }
}
