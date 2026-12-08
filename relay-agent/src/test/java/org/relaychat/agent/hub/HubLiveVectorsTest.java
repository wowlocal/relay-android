package org.relaychat.agent.hub;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Live Hub cards, the same on iOS and Android: every case of the shared vectors ({@code hub/live-vectors.json}, from
 * iOS's infra/relay-browser/hub/live-vectors.json): the due rule ({@link HubLive#due}) and a run's outcome
 * ({@link HubLive#outcome}).
 */
public class HubLiveVectorsTest {
    static JsonObject root() throws Exception {
        try (InputStream in = HubLiveVectorsTest.class.getResourceAsStream("/hub/live-vectors.json")) {
            assertNotNull("hub/live-vectors.json (synced from iOS)", in);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    static Long optLong(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsLong();
    }

    static String optStr(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    static List<String> strings(JsonElement e) {
        if (e == null || e.isJsonNull()) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        for (JsonElement x : e.getAsJsonArray()) out.add(x.getAsString());
        return out;
    }

    @Test
    public void everyDueCase() throws Exception {
        int n = 0;
        StringBuilder failures = new StringBuilder();
        for (JsonElement ce : root().getAsJsonArray("due")) {
            JsonObject c = ce.getAsJsonObject();
            boolean got = HubLive.due(c.get("now").getAsLong(), c.get("every").getAsLong(), optLong(c, "lastGood"),
                    optLong(c, "lastAttempt"), c.get("status").getAsString(), c.get("failures").getAsInt(),
                    c.get("trigger").getAsString(), c.get("excluded").getAsBoolean());
            if (got != c.get("due").getAsBoolean()) failures.append(c.get("name").getAsString()).append(": got ").append(got).append('\n');
            n++;
        }
        assertEquals("", failures.toString());
        assertTrue("due cases: " + n, n >= 20);
    }

    @Test
    public void everyOutcomeCase() throws Exception {
        int n = 0;
        StringBuilder failures = new StringBuilder();
        for (JsonElement ce : root().getAsJsonArray("outcome")) {
            JsonObject c = ce.getAsJsonObject();
            String name = c.get("name").getAsString();
            HubLive.Run run = new HubLive.Run();
            for (JsonElement e : c.getAsJsonArray("cards")) {
                JsonObject k = e.getAsJsonObject();
                run.card(new HubLive.Card(k.getAsJsonObject("fields"), k.get("calledAt").getAsLong(), optLong(k, "at")));
            }
            for (JsonElement e : c.getAsJsonArray("needsPerson")) {
                JsonObject k = e.getAsJsonObject();
                run.needs(new HubLive.Needs(optStr(k, "blocker"), optStr(k, "url")));
            }
            for (JsonElement e : c.getAsJsonArray("helpers")) {
                JsonObject k = e.getAsJsonObject();
                run.helper(new HubLive.Helper(k.get("kind").getAsString(), k.get("code").getAsString(), strings(k.get("blockers")), optStr(k, "url")));
            }
            run.setTimedOut(c.get("timedOut").getAsBoolean());
            HubLive.Outcome o = HubLive.outcome(run);
            JsonObject want = c.getAsJsonObject("want");
            String status = want.get("status").getAsString();
            if (!status.equals(o.status)) failures.append(name).append(": status ").append(o.status).append('\n');
            if (want.has("fields") && (o.fields == null || !want.get("fields").equals(o.fields))) failures.append(name).append(": fields ").append(o.fields).append('\n');
            if (want.has("at") && want.get("at").getAsLong() != o.at) failures.append(name).append(": at ").append(o.at).append('\n');
            if (want.has("blockers") && !strings(want.get("blockers")).equals(o.blockers)) failures.append(name).append(": blockers ").append(o.blockers).append('\n');
            if (want.has("url") && !want.get("url").getAsString().equals(o.url)) failures.append(name).append(": url ").append(o.url).append('\n');
            if (want.has("reason") && !want.get("reason").getAsString().equals(o.reason)) failures.append(name).append(": reason ").append(o.reason).append('\n');
            // A failure never carries the run's card() value.
            if (!HubLive.OK.equals(status) && o.fields != null) failures.append(name).append(": fields on a failure\n");
            n++;
        }
        assertEquals("", failures.toString());
        assertTrue("outcome cases: " + n, n >= 10);
    }

    @Test
    public void needsWords() {
        assertEquals("sign_in", HubLive.needsKind(Arrays.asList("login")));
        assertEquals("code", HubLive.needsKind(Arrays.asList("two_factor")));
        assertEquals("check", HubLive.needsKind(Arrays.asList("challenge", "captcha")));
        assertEquals("check", HubLive.needsKind(Arrays.asList("captcha")));
        assertEquals("needs_you", HubLive.needsKind(Arrays.asList("consent")));
        assertEquals("needs_you", HubLive.needsKind(Collections.<String>emptyList()));
    }

    @Test
    public void localStateRoundTripsAndCountsFailures() {
        HubLive.Local l = new HubLive.Local();
        l.apply(HubLive.Outcome.error("network"), 1000);
        l.apply(HubLive.Outcome.error("http_500"), 2000);
        assertEquals(HubLive.ERROR, l.status);
        assertEquals(2, l.failures);
        assertEquals("http_500", l.reason);
        // Another failure kind starts its own count.
        l.apply(HubLive.Outcome.needsPerson(Arrays.asList("login"), "https://a/"), 3000);
        assertEquals(1, l.failures);
        assertEquals(3000, l.lastAttempt);
        JsonObject fields = new JsonObject();
        fields.addProperty("value", 4);
        l.apply(HubLive.Outcome.ok(fields, 3500), 4000);
        assertEquals(0, l.failures);
        assertTrue(l.pending);
        assertTrue(l.blockers.isEmpty());
        HubLive.Local back = HubLive.Local.fromJson(l.toJson());
        assertEquals(HubLive.OK, back.status);
        assertEquals(3500, back.at);
        assertEquals(4000, back.lastAttempt);
        assertEquals(fields, back.fields);
        assertTrue(back.pending);
        // A failure keeps the last good value.
        back.apply(HubLive.Outcome.error("timeout"), 5000);
        assertEquals(fields, back.fields);
        assertEquals(3500, back.at);
    }
}
