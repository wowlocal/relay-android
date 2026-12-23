package org.relaychat.agent.control;

import com.google.gson.JsonObject;
import org.junit.Test;
import java.util.Collections;

import static org.junit.Assert.*;

public class AgentDialogFeedbackTest {
    @Test
    public void audioIsOptInAndMutuallyExclusiveWithText() {
        JsonObject b = AgentDialogFeedback.request("nonce", "dm", 7, "root", AgentDialogFeedback.Kind.POSITIVE, "", "AAEC/w==");
        assertEquals("AAEC/w==", b.get("voice_m4a").getAsString());
        assertEquals("positive", b.get("kind").getAsString());
        assertEquals("root", b.get("root_id").getAsString());
        assertFalse(b.has("comment"));
        assertNull(AgentDialogFeedback.request("nonce", "dm", 7, null, AgentDialogFeedback.DEFAULT_KIND, "", "AAEC/w=="));
        assertNull(AgentDialogFeedback.request("nonce", "dm", 0, "", AgentDialogFeedback.DEFAULT_KIND, "duplicate", "AAEC/w=="));
        assertNull(AgentDialogFeedback.request("nonce", "dm", 0, "", AgentDialogFeedback.DEFAULT_KIND, "", ""));
        assertNull(AgentDialogFeedback.request("nonce", "dm", 0, "", AgentDialogFeedback.DEFAULT_KIND, "", new String(new char[700000])));
    }

    @Test
    public void noExtraFieldsWhenThePersonSendsNoComment() {
        JsonObject b = AgentDialogFeedback.request("nonce", "dm", 0, "stale", AgentDialogFeedback.DEFAULT_KIND, "  \n ");
        assertNotNull(b);
        assertEquals(3, b.size());
        assertEquals("problem", b.get("kind").getAsString());
        assertEquals("dm", b.get("channel_id").getAsString());
        assertEquals("nonce", b.get("id").getAsString());
    }

    @Test
    public void threadScopeCannotWiden() {
        assertNull(AgentDialogFeedback.request("nonce", "dm", 23, null, AgentDialogFeedback.DEFAULT_KIND, ""));
        assertNull(AgentDialogFeedback.request("nonce", "dm", 23, "", AgentDialogFeedback.DEFAULT_KIND, ""));
        assertNull(AgentDialogFeedback.request("nonce", "dm", Long.MAX_VALUE, "bad", AgentDialogFeedback.DEFAULT_KIND, ""));
        assertNull(AgentDialogFeedback.request("nonce", "dm", -1, "bad", AgentDialogFeedback.DEFAULT_KIND, ""));
        assertNull(AgentDialogFeedback.request("nonce", "", 0, "", AgentDialogFeedback.DEFAULT_KIND, ""));
        JsonObject b = AgentDialogFeedback.request("nonce", "dm", 23, "root", AgentDialogFeedback.Kind.POSITIVE, "  Проверка 🐞 \n");
        assertNotNull(b);
        assertEquals(5, b.size());
        assertEquals("positive", b.get("kind").getAsString());
        assertEquals("dm", b.get("channel_id").getAsString());
        assertEquals("root", b.get("root_id").getAsString());
        assertEquals("Проверка 🐞", b.get("comment").getAsString());
    }

    @Test
    public void unicodeLimitAndServerReceipt() {
        String max = String.join("", Collections.nCopies(1000, "🐞"));
        assertTrue(AgentDialogFeedback.validComment(max));
        assertFalse(AgentDialogFeedback.validComment(max + "я"));
        assertFalse(AgentDialogFeedback.validComment("a\0b"));
        assertTrue(AgentDialogFeedback.acknowledged(201, "{\"ok\":true}"));
        assertTrue(AgentDialogFeedback.acknowledged(200, "{\"ok\":true}"));
        assertFalse(AgentDialogFeedback.acknowledged(401, "{\"ok\":true}"));
        assertFalse(AgentDialogFeedback.acknowledged(200, "{\"ok\":\"true\"}"));
        assertFalse(AgentDialogFeedback.acknowledged(200, "{\"ok\":false}"));
        assertFalse(AgentDialogFeedback.acknowledged(200, "<html>"));
    }
}
