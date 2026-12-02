package org.relaychat.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.page.AgentPage;
import org.relaychat.agent.session.Executor;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;

/**
 * The observation text, the receipts, the SIDEWAYS line and the status-line labels against iOS's own Swift code
 * (expected.json, made by Tools/relay-agent-goldens.py from the iOS sources over fixtures.json): the Hermes guidance
 * reads these strings, so the port must say exactly what iOS says.
 */
public class GoldenTest {
    private static JsonObject read(String name) throws Exception {
        try (InputStream in = GoldenTest.class.getResourceAsStream("/golden/" + name)) {
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static PageSnapshot snap(JsonObject fixtures, String name) {
        return PageSnapshot.fromJson(fixtures.getAsJsonObject("snapshots").get(name));
    }

    @Test
    public void descriptions() throws Exception {
        JsonObject fixtures = read("fixtures.json");
        JsonArray expected = read("expected.json").getAsJsonArray("descriptions");
        JsonArray cases = fixtures.getAsJsonArray("descriptions");
        assertEquals(cases.size(), expected.size());
        for (int i = 0; i < cases.size(); i++) {
            JsonObject c = cases.get(i).getAsJsonObject();
            Set<String> refs = null;
            if (c.get("previousRefs").isJsonArray()) {
                refs = new HashSet<String>();
                for (JsonElement r : c.getAsJsonArray("previousRefs")) refs.add(r.getAsString());
            }
            String got = snap(fixtures, c.get("snapshot").getAsString()).modelDescription(c.get("maxText").getAsInt(), c.get("maxElements").getAsInt(), refs);
            assertEquals("description case " + i + " " + c, expected.get(i).getAsString(), got);
        }
    }

    @Test
    public void receipts() throws Exception {
        JsonObject fixtures = read("fixtures.json");
        JsonArray expected = read("expected.json").getAsJsonArray("receipts");
        JsonArray cases = fixtures.getAsJsonArray("receipts");
        assertEquals(cases.size(), expected.size());
        for (int i = 0; i < cases.size(); i++) {
            JsonObject c = cases.get(i).getAsJsonObject();
            String got = Executor.receipt(snap(fixtures, c.get("before").getAsString()), snap(fixtures, c.get("after").getAsString()), c.get("action").getAsString());
            assertEquals("receipt case " + i + " " + c, expected.get(i).getAsString(), got);
        }
    }

    @Test
    public void sideways() throws Exception {
        JsonObject fixtures = read("fixtures.json");
        JsonArray expected = read("expected.json").getAsJsonArray("sideways");
        JsonArray cases = fixtures.getAsJsonArray("sideways");
        for (int i = 0; i < cases.size(); i++) {
            assertEquals("sideways case " + i, expected.get(i).getAsString(), AgentPage.sidewaysLine(cases.get(i).getAsJsonArray()));
        }
    }

    @Test
    public void humanLabels() throws Exception {
        JsonObject fixtures = read("fixtures.json");
        JsonArray expected = read("expected.json").getAsJsonArray("humanLabels");
        PageSnapshot shop = snap(fixtures, "shop");
        for (int i = 0; i < shop.elements.size(); i++) {
            assertEquals(expected.get(i).getAsString(), shop.elements.get(i).humanLabel());
        }
    }
}
