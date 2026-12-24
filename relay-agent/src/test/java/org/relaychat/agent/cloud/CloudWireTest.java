package org.relaychat.agent.cloud;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The exact messages of docs relay-cloud-wire.md, as Android sends and reads them. */
public class CloudWireTest {
    @Test
    public void aMissingRoutesEnvelopeCannotReleaseAPersonReturn() {
        assertFalse(CloudWire.validRoutes("{}"));
        assertFalse(CloudWire.validRoutes("{\"routes\":null}"));
        assertFalse(CloudWire.validRoutes("{\"routes\":[{}]}"));
        assertTrue(CloudWire.validRoutes("{\"routes\":[]}"));
        String body = "{\"routes\":[{\"site\":\"example.org\",\"state\":\"cloud\",\"epoch\":6,\"return_wait\":\"pc-person-1\"}]}";
        assertTrue(CloudWire.validRoutes(body));
        for (String bad : new String[]{"null", "\"6\"", "1.5", "-1"}) {
            assertFalse(CloudWire.validRoutes(body.replace("6", bad)));
        }
        assertEquals("pc-person-1", CloudWire.decodeRoutes(body).get(0).returnWait);
    }

    @Test
    public void cachedTierFollowsTheServerEvenForAuto() {
        CloudWire.Settings s = CloudWire.Settings.decode(CloudJson.parseObject("{\"tier\":\"auto\",\"resolved_tier\":\"standard\"}"));
        assertEquals("standard", s.effectiveTier());
        assertEquals("standard", CloudWire.Settings.decode(s.encode()).effectiveTier());
        s.resolvedTier = null;
        assertEquals("auto", s.effectiveTier());
        s.tier = "reliable";
        assertEquals("reliable", s.effectiveTier());
    }

    @Test
    public void configAndSettings() {
        CloudWire.Config c = CloudWire.Config.fromConfigBody("{\"features\":[\"cloud_handoff\"],\"cloud\":{\"available\":true,\"allowed\":false,\"auto_on\":true,\"tiers\":[\"standard\",\"reliable\"],\"standard_runs_commands\":false}}");
        assertTrue(c.available);
        assertFalse(c.allowed);
        assertTrue(c.autoOn);
        assertEquals(Arrays.asList("standard", "reliable"), c.tiers);
        assertNull(CloudWire.Config.fromConfigBody("{\"features\":[]}"));

        CloudWire.Settings s = CloudWire.Settings.decode(CloudJson.parseObject("{\"enabled\":true,\"tier\":\"weird\",\"kept_on_phone\":[\"bank.example\"],\"admin_on\":true}"));
        assertTrue(s.enabled);
        assertEquals("auto", s.tier);
        assertEquals(Collections.singletonList("bank.example"), s.keptOnPhone);
        assertTrue(s.adminOn);
        assertFalse(s.setByPerson);
        assertEquals("{\"tier\":\"reliable\"}", CloudWire.settingsUpdate(null, "reliable", null).toString());

        CloudWire.SettingsCache cache = new CloudWire.SettingsCache();
        assertFalse(cache.isOn());
        cache.config = c;
        cache.settings = s;
        assertFalse(cache.isOn()); // not allowed
        c.allowed = true;
        assertTrue(CloudWire.SettingsCache.decode(cache.encode()).isOn());
    }

    @Test
    public void ticket() {
        CloudWire.Ticket t = CloudWire.Ticket.decode(CloudJson.parseObject("{\"ticket\":\"v1.u.d.1796500600000.ab+c/\",\"expires_at\":1796500600000,\"service_url\":\"https://cloud.example.com/\",\"tier\":\"standard\"}"));
        assertEquals("wss://cloud.example.com/v1/devices/ws?ticket=v1.u.d.1796500600000.ab%2Bc%2F", t.socketUrl());
        assertEquals(1796500600000L - 120_000, t.renewAt());
        assertEquals("https://cloud.example.com/v1/mailbox/github.com", t.serviceUrl(CloudWire.mailboxPath("github.com")));
        CloudWire.Ticket local = CloudWire.Ticket.decode(CloudJson.parseObject("{\"ticket\":\"x\",\"service_url\":\"http://127.0.0.1:8975\"}"));
        assertEquals("ws://127.0.0.1:8975/v1/devices/ws?ticket=x", local.socketUrl());
        assertEquals("http://127.0.0.1:8975/v1/mailbox/a.com", local.serviceUrl(CloudWire.mailboxPath("a.com")));
        // Cleartext only on loopback (the dev services through adb reverse); wss/https always.
        assertEquals("ws://localhost:8976/v1/devices/ws?ticket=x", ticket("http://localhost:8976/").socketUrl());
        assertEquals("ws://[::1]:8976/v1/devices/ws?ticket=x", ticket("ws://[::1]:8976").socketUrl());
        assertEquals("wss://cloud.example.com/v1/devices/ws?ticket=x", ticket("wss://cloud.example.com").socketUrl());
        assertNull(ticket("http://cloud.example.com").socketUrl());
        assertNull(ticket("http://cloud.example.com").serviceUrl("v1/mailbox/a.com"));
        assertNull(ticket("ws://10.0.2.2:8975").socketUrl());
        assertNull(ticket("http://127.0.0.1.evil.com:8975").socketUrl());
        assertNull(ticket("http://user@evil.com").socketUrl());
        assertNull(ticket("ftp://127.0.0.1").socketUrl());
        // Parsed as a URL: the host is evil.com in each of these.
        assertNull(ticket("http://evil.com#@127.0.0.1").socketUrl());
        assertNull(ticket("http://evil.com?@127.0.0.1").serviceUrl("v1/x"));
        assertNull(ticket("http://evil.com\\@127.0.0.1").socketUrl());
        assertNull(ticket("https://u:p@cloud.example.com").socketUrl());
        assertEquals("wss://cloud.example.com/base/v1/devices/ws?ticket=x", ticket("https://cloud.example.com/base/").socketUrl());
        assertEquals("http://127.0.0.1:8976/v1/x", ticket("http://127.0.0.1:8976").serviceUrl("v1/x"));
        assertNull(CloudWire.Ticket.decode(CloudJson.parseObject("{\"ticket\":\"x\"}")));
    }

    static CloudWire.Ticket ticket(String serviceUrl) {
        JsonObject o = new JsonObject();
        o.addProperty("ticket", "x");
        o.addProperty("service_url", serviceUrl);
        return CloudWire.Ticket.decode(o);
    }

    @Test
    public void routeAndEvent() {
        JsonObject event = CloudJson.parseObject("{\"route\":{\"site\":\"GitHub.com\",\"state\":\"cloud\",\"device\":\"cloud:reliable\",\"epoch\":7,\"since\":1,\"hide_at\":2,\"tier\":\"reliable\","
                + "\"tasks\":[{\"bot\":\"b\",\"bot_name\":\"Vitalik\",\"task\":\"flights\",\"title\":\"flights\",\"channel\":\"c\",\"root\":\"\",\"url\":\"https://github.com/x\","
                + "\"handover\":{\"id\":\"h\",\"message\":\"Sign in\",\"index\":4},\"last_command_at\":5}]}}");
        CloudWire.Route r = CloudWire.decodeRouteEnvelope(event);
        assertEquals("github.com", r.site);
        assertEquals(CloudWire.RouteState.CLOUD, r.state);
        assertEquals(7, r.epoch);
        assertTrue(r.inCloud());
        assertFalse(r.heldBy("d1"));
        CloudWire.RouteTask t = r.tasks.get(0);
        assertEquals("b/flights", t.key());
        assertEquals("Sign in", t.handover.message);
        assertEquals(Integer.valueOf(4), t.handover.index);
        assertEquals(Long.valueOf(5), t.lastCommandAt);
        // A string payload (Mattermost may stringify nested JSON).
        JsonObject s = new JsonObject();
        s.addProperty("route", "{\"site\":\"a.com\",\"state\":\"committed\",\"device\":\"d1\",\"epoch\":2}");
        assertEquals(CloudWire.RouteState.COMMITTED, CloudWire.decodeRouteEnvelope(s).state);
        List<CloudWire.Route> list = CloudWire.decodeRoutes("{\"routes\":[{\"site\":\"a.com\",\"state\":\"phone\",\"refused\":\"you keep a.com on the phone\"}]}");
        assertEquals("you keep a.com on the phone", list.get(0).refused);
        CloudWire.Route back = CloudWire.decodeRouteEnvelope(CloudJson.parseObject("{\"route\":{\"site\":\"a.com\",\"state\":\"phone\",\"device\":\"d1\",\"epoch\":9,\"reason\":\"refused\",\"failed\":\"refused\"}}"));
        assertEquals("refused", back.reason);
        assertTrue(back.siteRefusedCloud());
        assertFalse(list.get(0).siteRefusedCloud());
        assertTrue(list.get(0).heldBy("anything"));
        assertEquals("v2/cloud/routes?device_id=a%20b", CloudWire.routesPath("a b"));
        assertEquals(Collections.singletonList("bot1"), CloudWire.decodeAskNext("{\"routes\":[],\"ask_next\":[\"bot1\"]}"));
        CloudWire.Settings st = CloudWire.Settings.decode(CloudJson.parseObject("{\"enabled\":true,\"available\":true,\"allowed\":false,\"active\":false,\"resolved_tier\":\"reliable\"}"));
        assertEquals(Boolean.FALSE, st.allowed);
        assertEquals("reliable", st.resolvedTier);
        assertNull(CloudWire.Settings.decode(new JsonObject()).available);
    }

    @Test
    public void commitAndOthers() {
        Map<String, List<CloudWire.CommitTask>> sites = new LinkedHashMap<String, List<CloudWire.CommitTask>>();
        sites.put("github.com", Collections.singletonList(new CloudWire.CommitTask("b", "pr", "PR 12", "https://github.com/x")));
        JsonObject commit = CloudWire.commitRequest("d1", 99, sites, Collections.singletonList(new CloudWire.Interrupted("c1", "executing")), Collections.singletonList("c2"));
        assertEquals("{\"device_id\":\"d1\",\"hide_at\":99,\"sites\":[{\"site\":\"github.com\",\"tasks\":[{\"bot\":\"b\",\"task\":\"pr\",\"title\":\"PR 12\",\"url\":\"https://github.com/x\"}]}],"
                + "\"interrupted\":[{\"id\":\"c1\",\"phase\":\"executing\"}],\"released\":[\"c2\"]}", commit.toString());
        assertEquals("{\"device_id\":\"d1\",\"sites\":[\"a.com\"]}", CloudWire.unfenceRequest("d1", Collections.singletonList("a.com")).toString());
        // Each task carries its eval grant (relay-cloud-wire.md, the commit); a task without one carries none (it asks).
        Map<String, List<CloudWire.CommitTask>> withEval = new LinkedHashMap<String, List<CloudWire.CommitTask>>();
        withEval.put("github.com", Arrays.asList(
                new CloudWire.CommitTask("b", "pr", "PR 12", "https://github.com/x", new CloudWire.EvalGrant(false, Arrays.asList("https://github.com", "https://gist.github.com"))),
                new CloudWire.CommitTask("b2", "t", "", "https://github.com/y", new CloudWire.EvalGrant(true, null)),
                new CloudWire.CommitTask("b3", "u", "", "https://github.com/z")));
        JsonObject body = CloudWire.commitRequest("d1", 99, withEval, null, null);
        com.google.gson.JsonArray tasks = body.getAsJsonArray("sites").get(0).getAsJsonObject().getAsJsonArray("tasks");
        assertEquals("{\"trusted\":false,\"origins\":[\"https://github.com\",\"https://gist.github.com\"]}", tasks.get(0).getAsJsonObject().get("eval").toString());
        assertEquals("{\"trusted\":true,\"origins\":[]}", tasks.get(1).getAsJsonObject().get("eval").toString());
        assertFalse(tasks.get(2).getAsJsonObject().has("eval"));
        // The bots the person allowed ride the commit; and their own update.
        JsonObject allowed = CloudWire.commitRequest("d1", 99, withEval, null, null, Arrays.asList("b", "b2"));
        assertEquals("[\"b\",\"b2\"]", allowed.get(CloudWire.ALLOWED_BOTS_FIELD).toString());
        assertFalse(body.has(CloudWire.ALLOWED_BOTS_FIELD));
        assertEquals("{\"device_id\":\"d1\",\"bots\":[\"b\"]}", CloudWire.allowedBotsRequest("d1", Collections.singletonList("b")).toString());
        // The consent model: bots that may start tasks, and the live tasks that go on.
        assertEquals("{\"device_id\":\"d1\",\"bots\":[],\"tasks\":[\"b/t\"]}",
                CloudWire.allowedBotsRequest("d1", Collections.<String>emptyList(), Collections.singletonList("b/t")).toString());
        JsonObject both = CloudWire.commitRequest("d1", 99, withEval, null, null, Arrays.asList("b"), Arrays.asList("b/pr", "b2/t"));
        assertEquals("[\"b/pr\",\"b2/t\"]", both.get(CloudWire.CONTINUE_TASKS_FIELD).toString());
        assertEquals("v2/cloud/allowed-bots", CloudWire.ALLOWED_BOTS);
        assertEquals("{\"device_id\":\"d1\",\"site\":\"a.com\",\"reason\":\"idle\"}", CloudWire.bringBackRequest("d1", "a.com", "idle").toString());
        assertEquals("{\"bot\":\"b\",\"task\":\"t\"}", CloudWire.stopRequest("b", "t").toString());
        assertEquals("{\"device_id\":\"d1\",\"site\":\"wp.example\",\"epoch\":12}", CloudWire.adoptedRequest("d1", "wp.example", 12).toString());
        assertEquals("v2/cloud/adopted", CloudWire.ADOPTED);
    }

    @Test
    public void socketFrames() {
        assertEquals("{\"device_id\":\"d1\",\"t\":\"hello\"}", CloudWire.hello("d1"));
        assertEquals("{\"state\":\"background\",\"t\":\"hb\"}", CloudWire.heartbeat("background"));
        JsonObject d = new JsonObject();
        d.addProperty("url", "https://a.com/");
        assertEquals("{\"base\":3,\"d\":{\"url\":\"https://a.com/\"},\"full\":false,\"page\":\"b/t\",\"seq\":4,\"site\":\"a.com\",\"t\":\"sync\"}",
                CloudWire.sync("a.com", "b/t", 4, 3, false, d));
        CloudWire.Incoming m = CloudWire.Incoming.decode("{\"t\":\"over_budget\",\"site\":\"a.com\",\"page\":\"b/t\",\"detail\":{\"origin\":\"https://a.com\",\"bytes\":3}}");
        assertEquals("over_budget", m.t);
        assertEquals("{\"bytes\":3,\"origin\":\"https://a.com\"}", m.detail);
        assertEquals(Integer.valueOf(9), CloudWire.Incoming.decode("{\"t\":\"synced\",\"page\":\"b/t\",\"seq\":9}").seq);
        assertNull(CloudWire.Incoming.decode("not json"));
    }

    @Test
    public void mailbox() {
        CloudWire.Mailbox m = CloudWire.Mailbox.decode("{\"site\":\"a.com\",\"epoch\":8,\"url\":\"https://a.com/x\",\"pages\":[{\"bot\":\"b\",\"task\":\"t\",\"url\":\"https://a.com/y\",\"pageState\":{\"scrollY\":40}}],"
                + "\"cookies\":[{\"name\":\"sid\",\"value\":\"v\",\"domain\":\".a.com\",\"path\":\"/\"}],\"deleted\":[],\"origins\":{\"https://a.com\":{\"localStorage\":{\"k\":\"v\"}}},\"hosts\":[\"a.com\"]}");
        assertEquals(8, m.epoch);
        assertEquals("https://a.com/y", m.page("b", "t").url);
        assertEquals(40, m.page("b", "t").pageState.getAsJsonObject().get("scrollY").getAsInt());
        assertNull(m.page("b", "other"));
        assertEquals(1, m.cookies.size());
        assertEquals("v", CloudJson.stringMap(m.origins.get("https://a.com").get("localStorage")).get("k"));
        assertEquals("v1/mailbox/a.com/ack", CloudWire.mailboxAckPath("a.com"));
        assertEquals("v1/frames/a.com/b/t", CloudWire.framePath("a.com", "b", "t"));
    }
    @Test
    public void receiptMustBelongToThisAttempt() {
        CloudWire.Route r = new CloudWire.Route();
        r.state = CloudWire.RouteState.CLOUD;
        r.origin = "return";
        r.returnWait = "wait-1111";
        r.returnSnapshot = "attempt-A";
        CloudWire.RouteTask t = new CloudWire.RouteTask();
        t.bot = "bot"; t.task = "task";
        r.tasks.add(t);
        assertFalse(r.confirmsReturn("bot/task", "wait-1111", "attempt-B"));
        assertFalse(r.confirmsReturn("bot/task", "wait-1111", null));
        assertFalse(r.confirmsReturn("bot/other", "wait-1111", "attempt-A"));
        assertTrue(r.confirmsReturn("bot/task", "wait-1111", "attempt-A"));
        assertTrue(r.hasTask("bot/task"));
        assertFalse(r.hasTask("bot/other"));
        assertFalse(r.hasTask("other/task"));
        assertFalse(r.confirmsReturn("bot/task", null, "attempt-A"));
        r.returnWait = null;
        assertTrue(r.confirmsReturn("bot/task", null, "attempt-A"));
        assertFalse(r.confirmsReturn("bot/task", null, "old"));
        assertFalse(r.confirmsReturn("bot/other", null, "attempt-A"));
    }
}
