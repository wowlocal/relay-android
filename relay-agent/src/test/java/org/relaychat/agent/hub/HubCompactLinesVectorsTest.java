package org.relaychat.agent.hub;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The Hub's compact card, the same on iOS and Android: every case of the shared vectors
 * ({@code hub/compact-lines.json}, from ios-nav infra/relay-browser/hub): the card's title and its one value line
 * ({@link HubTemplate#compactLine()}; "" is the title alone).
 */
public class HubCompactLinesVectorsTest {
    @Test
    public void everyCaseMatches() throws Exception {
        JsonObject root;
        try (InputStream in = HubCompactLinesVectorsTest.class.getResourceAsStream("/hub/compact-lines.json")) {
            assertNotNull("hub/compact-lines.json (synced from ios-nav)", in);
            root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        int n = 0;
        StringBuilder failures = new StringBuilder();
        for (JsonElement ce : root.getAsJsonArray("cases")) {
            JsonObject c = ce.getAsJsonObject();
            JsonObject w = c.getAsJsonObject("widget");
            JsonObject v = FakeHubPlugin.view("bot", str(w, "slug"), str(w, "title"), 1);
            if (str(w, "template") != null) v.addProperty("template", str(w, "template"));
            else v.remove("template");
            v.remove("fields");
            v.remove("data");
            if (w.has("fields") && !w.get("fields").isJsonNull()) v.add("fields", w.get("fields"));
            if (w.has("data") && !w.get("data").isJsonNull()) v.add("data", w.get("data"));
            HubTemplate t = HubTemplate.of(HubWidget.fromJson(v));
            JsonObject x = c.getAsJsonObject("expect");
            String name = c.get("name").getAsString();
            if (!x.get("title").getAsString().equals(t.title)) failures.append(name).append(": title ").append(t.title).append('\n');
            if (!x.get("line").getAsString().equals(t.compactLine())) failures.append(name).append(": line ").append(t.compactLine()).append('\n');
            n++;
        }
        assertEquals("", failures.toString());
        assertTrue("cases: " + n, n >= 42);
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : null;
    }
}
