package org.telegram.relay.mattermost.forward;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class ForwardCopyTest {
    private static final String A = repeat('a');
    private static final String B = repeat('b');

    private static String repeat(char c) {
        char[] chars = new char[26];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    @Test
    public void routeChoice() {
        assertEquals(ForwardCopy.Route.PERMALINK, ForwardCopy.choose("O", "s", "t", true));
        assertEquals(ForwardCopy.Route.PERMALINK, ForwardCopy.choose("D", "s", "s", true));
        assertEquals(ForwardCopy.Route.PERMALINK, ForwardCopy.choose("P", "s", "s", false));
        for (String type : new String[]{"D", "G", "P"}) {
            assertEquals(type, ForwardCopy.Route.SERVER_COPY, ForwardCopy.choose(type, "s", "t", true));
            assertEquals(type, ForwardCopy.Route.COPY, ForwardCopy.choose(type, "s", "t", false));
        }
    }

    @Test
    public void featureAndUnsupportedAnswers() {
        assertTrue(ForwardCopy.isAvailable("{\"features\":[\"hub\",\"forward_copy\"]}"));
        assertFalse(ForwardCopy.isAvailable("{\"features\":[\"hub\"]}"));
        assertFalse(ForwardCopy.isAvailable("not json"));
        assertTrue(ForwardCopy.isUnsupported(404, "{\"ok\":false,\"error\":\"not_found\"}"));
        assertTrue(ForwardCopy.isUnsupported(404, "{\"ok\":false,\"error\":\"forward_disabled\"}"));
        assertTrue(ForwardCopy.isUnsupported(404, "{\"id\":\"api.plugin.not_found\",\"status_code\":404}"));
        assertTrue(ForwardCopy.isUnsupported(404, "404 page not found"));
        assertTrue(ForwardCopy.isUnsupported(501, ""));
        assertFalse(ForwardCopy.isUnsupported(404, "{\"ok\":false,\"error\":\"source_not_found\"}"));
        assertFalse(ForwardCopy.isUnsupported(403, "{\"ok\":false,\"error\":\"cannot_post\"}"));
        assertFalse(ForwardCopy.isUnsupported(500, ""));
    }

    @Test
    public void requestAndAnswer() {
        JsonObject all = JsonParser.parseString(ForwardCopy.requestBody(A, B, null)).getAsJsonObject();
        assertEquals(A, all.get("post_id").getAsString());
        assertEquals(B, all.get("target_channel_id").getAsString());
        assertFalse(all.has("file_ids"));
        JsonObject none = JsonParser.parseString(ForwardCopy.requestBody(A, B, Collections.<String>emptyList())).getAsJsonObject();
        assertEquals(0, none.getAsJsonArray("file_ids").size());

        String answer = "{\"ok\":true,\"source_post_id\":\"" + A + "\",\"file_id_map\":{\"old1\":\"new1\",\"old2\":\"new2\"},\"message\":\"hi\","
                + "\"props\":{\"relay_voice\":{\"v\":1}},\"relay_forward\":{\"v\":1,\"from_user_id\":\"" + B + "\",\"original_post_id\":\"" + A + "\"}}";
        ForwardCopy.Copy copy = ForwardCopy.parseCopy(answer);
        assertNotNull(copy);
        assertEquals(A, copy.sourcePostId);
        assertEquals("hi", copy.message);
        assertEquals(Arrays.asList("new2", "new1"), copy.copiesOf(Arrays.asList("old2", "old1")));
        assertNull(copy.copiesOf(Arrays.asList("old1", "missing")));
        JsonObject props = copy.postProps();
        assertTrue(props.has("relay_voice"));
        assertEquals(B, props.getAsJsonObject("relay_forward").get("from_user_id").getAsString());
        assertNull(ForwardCopy.parseCopy("{\"source_post_id\":\"" + A + "\",\"relay_forward\":{\"from_user_id\":\"x\"}}"));
        assertNull(ForwardCopy.parseCopy("<html>"));
    }

    @Test
    public void marker() {
        JsonObject value = new JsonObject();
        value.addProperty("from_user_id", A);
        value.addProperty("original_post_id", B);
        value.addProperty("from_display_name", " Виталик ");
        value.addProperty("from_username", "agent-vitalik");
        value.addProperty("from_channel_id", B);
        value.addProperty("original_create_at", 1796643029023L);
        ForwardCopy.Marker m = ForwardCopy.Marker.parse(value);
        assertNotNull(m);
        assertEquals(A, m.fromUserId);
        assertEquals("Виталик", m.displayName());
        assertEquals(B, m.fromChannelId);
        assertEquals(1796643029023L, m.originalCreateAt);
        // As a JSON string too.
        assertEquals(A, ForwardCopy.Marker.parse(new JsonPrimitive(value.toString())).fromUserId);
        JsonObject bare = new JsonObject();
        bare.addProperty("from_user_id", A);
        bare.addProperty("original_post_id", B);
        bare.addProperty("from_username", "dave");
        bare.addProperty("from_channel_id", "x");
        bare.addProperty("original_create_at", true);
        ForwardCopy.Marker b = ForwardCopy.Marker.parse(bare);
        assertEquals("@dave", b.displayName());
        assertEquals("", b.fromChannelId);
        assertEquals(0, b.originalCreateAt);
        assertFalse(m.fromOverride);
        JsonObject hook = new JsonObject();
        hook.addProperty("from_user_id", A);
        hook.addProperty("original_post_id", B);
        hook.addProperty("from_display_name", "Build Bot");
        hook.addProperty("from_override", true);
        assertTrue(ForwardCopy.Marker.parse(hook).fromOverride);
        assertEquals(30, ForwardCopy.retryAfter("{\"error\":\"rate_limited\",\"retry_after\":30}"));
        assertEquals(-1, ForwardCopy.retryAfter("x"));
        JsonObject bad = new JsonObject();
        bad.addProperty("from_user_id", "short");
        bad.addProperty("original_post_id", B);
        assertNull(ForwardCopy.Marker.parse(bad));
        assertNull(ForwardCopy.Marker.parse(null));
        assertNull(ForwardCopy.Marker.parse(new JsonPrimitive("not json")));
    }

    @Test
    public void channelMentionsAreQuieted() {
        assertEquals("@⁠channel look", ForwardCopy.quietChannelMentions("@channel look"));
        assertEquals("hi @⁠all, and @⁠HERE.", ForwardCopy.quietChannelMentions("hi @all, and @HERE."));
        for (String text : new String[]{"@carol", "mail me@all.com", "@channels", "@all-hands", "@here_now", "no mentions"}) {
            assertEquals(text, ForwardCopy.quietChannelMentions(text));
        }
    }
}
