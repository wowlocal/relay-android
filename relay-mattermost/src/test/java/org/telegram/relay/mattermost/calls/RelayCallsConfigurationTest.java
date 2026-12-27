package org.telegram.relay.mattermost.calls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonParser;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

/** {@code GET /plugins/org.relaychat.calls/config}, with plugin 0.5.0's {@code voice_bots}. */
public class RelayCallsConfigurationTest {
    private static RelayCallsClient.Configuration parse(String json) {
        return RelayCallsClient.Configuration.from(JsonParser.parseString(json).getAsJsonObject());
    }

    @Test
    public void readsTheVoiceBots() {
        RelayCallsClient.Configuration c = parse("{\"enabled\":true,\"version\":2,\"ringing\":true,\"ring_timeout_seconds\":45,"
            + "\"voice_bots\":[\"wkknx6834ty1bbq367n5w99btr\",\"wkknx6834ty1bbq367n5w99btr\",\"NOT-AN-ID\",7,null,\"abcdefghijklmnopqrstuvwxyz\"]}");
        assertTrue(c.supportsRinging());
        assertEquals(Arrays.asList("wkknx6834ty1bbq367n5w99btr", "abcdefghijklmnopqrstuvwxyz"), c.voiceBots);
        assertTrue(c.isVoiceBot("wkknx6834ty1bbq367n5w99btr"));
        assertFalse(c.isVoiceBot("angwyci8ojffjpm6fkzteu5ehr"));
        assertFalse(c.isVoiceBot(null));
    }

    @Test
    public void anOlderPluginOrAnEmptyListHasNoVoiceBots() {
        assertEquals(Collections.emptyList(), parse("{\"enabled\":true,\"version\":2,\"ringing\":true}").voiceBots);
        assertEquals(Collections.emptyList(), parse("{\"voice_bots\":[]}").voiceBots);
        assertEquals(Collections.emptyList(), parse("{\"voice_bots\":\"wkknx6834ty1bbq367n5w99btr\"}").voiceBots);
    }

    @Test
    public void aDisabledPluginCallsNoBot() {
        RelayCallsClient.Configuration c = parse("{\"enabled\":false,\"voice_bots\":[\"wkknx6834ty1bbq367n5w99btr\"]}");
        assertFalse(c.isVoiceBot("wkknx6834ty1bbq367n5w99btr"));
    }

    @Test
    public void theOtherFieldsStayAsBefore() {
        RelayCallsClient.Configuration c = parse("{\"version\":2,\"max_participants\":8,\"screen_sharing\":true,\"camera\":true,\"ringing\":true,\"ring_timeout_seconds\":30}");
        assertTrue(c.enabled);
        assertEquals(2, c.version);
        assertEquals(8, c.maxParticipants);
        assertTrue(c.screenSharing && c.camera && c.ringing);
        assertEquals(30, c.ringTimeoutSeconds);
    }
}
