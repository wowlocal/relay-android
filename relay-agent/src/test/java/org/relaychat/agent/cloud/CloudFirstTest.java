package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;
import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.wire.AgentCommand;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Cloud-first (docs/relay-cloud-first.md in the iOS repo; iOS {@code CloudFirstTests}): the phone never pulls a
 * cloud-first route back on its own, the page report, done_url, the wire's new fields, the mailbox's gen and extra sites.
 */
public class CloudFirstTest {
    static final long NOW = 2_000_000_000L;

    static CloudWire.Route route(String state, String origin, boolean cloudFirst, String device, String tasks) {
        return CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"github.com\",\"state\":\"" + state + "\",\"device\":\"" + device
                + "\",\"epoch\":3,\"tasks\":" + tasks + (cloudFirst ? ",\"cloud_first\":true" : "") + (origin != null ? ",\"origin\":\"" + origin + "\"" : "") + "}"));
    }

    static final String ONE = "[{\"bot\":\"b\",\"task\":\"t\"}]";

    @Test
    public void committedToTheCloudStays() {
        for (String origin : Arrays.asList("start", "return", "away")) {
            CloudWire.Route r = route("committed", origin, true, "", ONE);
            assertTrue(origin, r.committedToCloud());
            assertEquals(origin, CloudPolicy.ReturnKind.STAY, CloudPolicy.returnAction(r, "android-1", NOW, false).kind);
            CloudPolicy.ReturnAction asked = CloudPolicy.returnAction(r, "android-1", NOW, true);
            assertEquals(origin, CloudPolicy.ReturnKind.BRING_BACK, asked.kind);
            assertEquals("person", asked.reason);
            assertTrue(r.showsRemote());
        }
        // A hide commit of this phone is un-fenced as before (back within 10 s).
        CloudWire.Route hide = route("committed", "hide", true, "android-1", ONE);
        assertFalse(hide.committedToCloud());
        assertEquals(CloudPolicy.ReturnKind.UNFENCE, CloudPolicy.returnAction(hide, "android-1", NOW, false).kind);
        // Phone-first routes behave as before.
        CloudWire.Route old = route("committed", "start", false, "", ONE);
        assertFalse(old.committedToCloud());
        assertEquals(CloudPolicy.ReturnKind.UNFENCE, CloudPolicy.returnAction(old, "android-1", NOW, false).kind);
    }

    @Test
    public void noIdleReturn() {
        long longAgo = NOW - 3_600_000;
        String idle = "[{\"bot\":\"b\",\"task\":\"t\",\"last_command_at\":" + longAgo + "}]";
        assertEquals(CloudPolicy.ReturnKind.STAY, CloudPolicy.returnAction(route("cloud", "start", true, "cloud:standard", idle), "android-1", NOW, false).kind);
        CloudPolicy.ReturnAction phoneFirst = CloudPolicy.returnAction(route("cloud", null, false, "cloud:standard", idle), "android-1", NOW, false);
        assertEquals(CloudPolicy.ReturnKind.BRING_BACK, phoneFirst.kind);
        assertEquals("idle", phoneFirst.reason);
        // A hand-over still brings the page back; a route with no task is the task's end.
        CloudPolicy.ReturnAction handover = CloudPolicy.returnAction(route("cloud", "start", true, "cloud:standard",
                "[{\"bot\":\"b\",\"task\":\"t\",\"handover\":{\"id\":\"h\",\"done_url\":\"https://github.com/settings\"}}]"), "android-1", NOW, false);
        assertEquals(CloudPolicy.ReturnKind.BRING_BACK, handover.kind);
        assertEquals("handover", handover.reason);
        assertEquals("task_end", CloudPolicy.returnAction(route("cloud", "start", true, "cloud:standard", "[]"), "android-1", NOW, false).reason);
    }

    @Test
    public void committedTasksAreRemote() {
        CloudRoutes table = new CloudRoutes();
        table.apply(route("committed", "start", true, "", ONE));
        assertEquals(1, table.remoteTasks().size());
        assertEquals("b/t", table.remoteTasks().get(0).key);
        assertTrue(table.botInCloud("b"));
        CloudWire.Route hide = CloudWire.Route.decode(CloudJson.parseObject(
                "{\"site\":\"github.com\",\"state\":\"committed\",\"device\":\"android-1\",\"epoch\":4,\"tasks\":" + ONE + ",\"cloud_first\":true,\"origin\":\"hide\"}"));
        table.apply(hide);
        assertEquals("a hide commit's page is still here", 0, table.remoteTasks().size());
    }

    @Test
    public void decodesTheRoute() {
        CloudWire.Route r = CloudWire.Route.decode(CloudJson.parseObject(
                "{\"site\":\"github.com\",\"state\":\"committed\",\"device\":\"\",\"epoch\":5,\"tasks\":[{\"bot\":\"b\",\"task\":\"t\",\"handover\":{\"id\":\"h1\",\"message\":\"m\",\"done_url\":\"https://github.com/*/done\"}}],\"cloud_first\":true,\"origin\":\"start\",\"seed\":true}"));
        assertTrue(r.cloudFirst);
        assertTrue(r.seed);
        assertEquals("start", r.origin);
        assertEquals("https://github.com/*/done", r.tasks.get(0).handover.doneUrl);
        // The device's memory keeps what it needs of it.
        CloudWire.Route again = CloudWire.Route.decode(r.encode());
        assertTrue(again.cloudFirst);
        assertEquals("start", again.origin);
        assertEquals("https://github.com/*/done", again.tasks.get(0).handover.doneUrl);
        CloudWire.Route old = CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"x.com\",\"state\":\"cloud\",\"epoch\":1}"));
        assertFalse(old.cloudFirst);
        assertNull(old.origin);
        assertFalse(old.seed);
        assertFalse(old.committedToCloud());
    }

    @Test
    public void configAndSettings() {
        CloudWire.Config c = CloudWire.Config.fromConfigBody("{\"cloud\":{\"available\":true,\"allowed\":true,\"tiers\":[\"standard\"],\"cloud_first\":true,\"default_on\":true}}");
        assertTrue(c.cloudFirst);
        assertTrue(c.defaultOn);
        CloudWire.Settings s = CloudWire.Settings.decode(CloudJson.parseObject("{\"enabled\":true,\"default_on\":true,\"cloud_first\":true}"));
        assertTrue(s.cloudFirst);
        assertTrue(s.defaultOn);
        CloudWire.SettingsCache cache = new CloudWire.SettingsCache();
        cache.config = c;
        cache.settings = s;
        assertTrue(cache.isCloudFirst());
        CloudWire.SettingsCache back = CloudWire.SettingsCache.decode(cache.encode());
        assertTrue(back.isCloudFirst());
        assertTrue(back.settings.defaultOn);
        s.enabled = false;
        assertFalse("off is off", cache.isCloudFirst());
        CloudWire.Config old = CloudWire.Config.fromConfigBody("{\"cloud\":{\"available\":true,\"allowed\":true}}");
        assertFalse(old.cloudFirst);
        assertFalse(old.defaultOn);
    }

    @Test
    public void mailboxGenAndExtraSites() {
        CloudWire.Mailbox m = CloudWire.Mailbox.decode("{\"site\":\"shop.example\",\"epoch\":7,\"gen\":1765,\"extra_sites\":[\"IDP.example\",\"\"],\"pages\":[],\"cookies\":[],\"origins\":{},\"hosts\":[]}");
        assertEquals(1765, m.gen);
        assertEquals(Arrays.asList("shop.example", "idp.example"), m.filterSites("shop.example"));
        CloudSite.ImportFilter f = new CloudSite.ImportFilter(m.filterSites("shop.example"), null);
        assertTrue(f.allowsCookieDomain(".accounts.idp.example"));
        assertTrue(f.allowsCookieDomain("shop.example"));
        assertFalse(f.allowsCookieDomain("ads.example"));
        assertTrue(f.allowsOrigin("https://accounts.idp.example"));
        CloudWire.Mailbox old = CloudWire.Mailbox.decode("{\"site\":\"a.com\",\"epoch\":1}");
        assertEquals(0, old.gen);
        assertEquals(Collections.singletonList("a.com"), old.filterSites("a.com"));
    }

    @Test
    public void liveChoiceIsNotANativeHandover() {
        CloudWire.Route r = CloudWire.Route.decode(CloudJson.parseObject(
                "{\"site\":\"example.org\",\"state\":\"cloud\",\"epoch\":7,\"cloud_first\":true,"
                + "\"tasks\":[{\"bot\":\"b\",\"task\":\"t\",\"choice\":{\"id\":\"ask-0001\",\"message\":\"Mint?\"}}]}"));
        CloudRoutes routes = new CloudRoutes();
        routes.replaceAll(Collections.singletonList(r));
        assertNull(routes.remoteTask("b/t").handover);
        assertEquals("ask-0001", routes.remoteTask("b/t").choice.id);
        r.tasks.get(0).choice.id = "../other";
        assertNull(routes.remoteTask("b/t").choice);
        r.tasks.get(0).choice.id = "ask-0001";
        r.tasks.get(0).choice.doneUrl = "*";
        assertNull(routes.remoteTask("b/t").choice);
    }

    @Test
    public void reportAndRequests() {
        CloudWire.PageReport report = new CloudWire.PageReport(Arrays.asList(new CloudWire.ReportedPage("b2", "t", "z.com"),
                new CloudWire.ReportedPage("b1", "t", "a.com"), new CloudWire.ReportedPage("b1", "t", "a.com")), Arrays.asList("y.com", "", "y.com", null));
        assertEquals(2, report.pages.size());
        assertEquals("b1", report.pages.get(0).bot);
        assertEquals("b2", report.pages.get(1).bot);
        assertEquals(Collections.singletonList("y.com"), report.visibleSites);
        assertEquals(Arrays.asList("cloud_first", "cloud_take_back", "handover_done_url", "cloud_choice"), report.features);
        // A change is a change of the sets, whatever the order.
        assertEquals(report, new CloudWire.PageReport(Arrays.asList(new CloudWire.ReportedPage("b1", "t", "a.com"), new CloudWire.ReportedPage("b2", "t", "z.com")),
                Collections.singletonList("y.com")));
        assertFalse(report.equals(new CloudWire.PageReport(Collections.singletonList(new CloudWire.ReportedPage("b1", "t", "a.com")), Collections.singletonList("y.com"))));
        assertEquals(1, report.excluding(Collections.singleton("b2/t")).pages.size());

        JsonObject put = CloudWire.allowedBotsRequest("dev-12345678", Collections.singletonList("b1"), Collections.<String>emptyList(), report);
        JsonArray pages = put.getAsJsonArray("pages");
        assertEquals(2, pages.size());
        assertEquals("a.com", pages.get(0).getAsJsonObject().get("site").getAsString());
        assertEquals("[\"y.com\"]", put.get("visible_sites").toString());
        assertTrue(put.get("features").toString().contains("cloud_take_back"));
        assertFalse("no report: left out", CloudWire.allowedBotsRequest("dev-12345678", Collections.singletonList("b1"), null).has("pages"));

        Map<String, List<CloudWire.CommitTask>> sites = new LinkedHashMap<String, List<CloudWire.CommitTask>>();
        sites.put("a.com", Collections.singletonList(new CloudWire.CommitTask("b1", "t", "", "https://a.com/", null, "The person had the page for 4s and tapped Done.")));
        JsonObject commit = CloudWire.commitRequest("dev-12345678", 1, sites, null, null, Collections.singletonList("b1"), Collections.<String>emptyList(), true, report);
        assertTrue(commit.get("immediate").getAsBoolean());
        JsonObject task = commit.getAsJsonArray("sites").get(0).getAsJsonObject().getAsJsonArray("tasks").get(0).getAsJsonObject();
        assertEquals("The person had the page for 4s and tapped Done.", task.get("note").getAsString());
        assertEquals(2, commit.getAsJsonArray("pages").size());
        // A hide's commit: neither immediate nor a note.
        Map<String, List<CloudWire.CommitTask>> hide = new LinkedHashMap<String, List<CloudWire.CommitTask>>();
        hide.put("a.com", Collections.singletonList(new CloudWire.CommitTask("b1", "t", "", "https://a.com/", null, "  ")));
        JsonObject plain = CloudWire.commitRequest("dev-12345678", 1, hide, null, null, null, null);
        assertFalse(plain.has("immediate"));
        assertFalse(plain.getAsJsonArray("sites").get(0).getAsJsonObject().getAsJsonArray("tasks").get(0).getAsJsonObject().has("note"));
        assertFalse(plain.has("pages"));

        JsonObject seed = CloudWire.seedRequest(3, Collections.<JsonObject>emptyList(), 9);
        assertEquals(9, seed.get("applied_gen").getAsLong());
        assertEquals(3, seed.get("epoch").getAsLong());
        assertEquals(0, seed.getAsJsonArray("cookies").size());
        assertFalse(seed.has("deviceProfile"));
        JsonObject profile = new JsonObject();
        profile.addProperty("ua", "test webview");
        profile.addProperty("tz", "Europe/Amsterdam");
        profile.addProperty("unexpected", "discard");
        JsonObject withProfile = CloudWire.seedRequest(3, Collections.emptyList(), 9, profile);
        assertEquals("Europe/Amsterdam", withProfile.getAsJsonObject("deviceProfile").get("tz").getAsString());
        assertFalse(withProfile.getAsJsonObject("deviceProfile").has("unexpected"));
        assertEquals("v1/seed/shop.example", CloudWire.seedPath("shop.example"));
    }

    @Test
    public void theReportCarriesTheAllowedBotsGrants() {
        Map<String, CloudWire.EvalGrant> grants = new LinkedHashMap<String, CloudWire.EvalGrant>();
        grants.put("b2", new CloudWire.EvalGrant(false, Arrays.asList("https://z.com", "https://a.com", "https://a.com")));
        grants.put("b1", new CloudWire.EvalGrant(true, Collections.<String>emptyList()));
        grants.put("b3", new CloudWire.EvalGrant(false, Collections.<String>emptyList()));
        CloudWire.PageReport report = new CloudWire.PageReport(Collections.<CloudWire.ReportedPage>emptyList(), Collections.<String>emptyList(),
                CloudWire.PageReport.FEATURES, grants);
        assertEquals("a bot with nothing to grant is left out", Arrays.asList("b1", "b2"), new java.util.ArrayList<String>(report.grants.keySet()));
        JsonObject put = CloudWire.allowedBotsRequest("dev-12345678", Arrays.asList("b1", "b2"), Collections.<String>emptyList(), report);
        assertEquals("{\"b1\":{\"trusted\":true,\"origins\":[]},\"b2\":{\"trusted\":false,\"origins\":[\"https://a.com\",\"https://z.com\"]}}",
                put.get("grants").toString());
        // A change of a grant is a change of the report; the commit's tasks carry their own (not the report's).
        assertFalse(report.equals(new CloudWire.PageReport(Collections.<CloudWire.ReportedPage>emptyList(), Collections.<String>emptyList())));
        assertEquals(report, new CloudWire.PageReport(Collections.<CloudWire.ReportedPage>emptyList(), Collections.<String>emptyList(), CloudWire.PageReport.FEATURES, grants));
        JsonObject commit = CloudWire.commitRequest("dev-12345678", 1, new LinkedHashMap<String, List<CloudWire.CommitTask>>(), null, null, null, null, true, report);
        assertFalse(commit.has("grants"));
        JsonObject none = CloudWire.allowedBotsRequest("dev-12345678", Arrays.asList("b1"), null,
                new CloudWire.PageReport(Collections.<CloudWire.ReportedPage>emptyList(), Collections.<String>emptyList()));
        assertFalse("no grants: left out", none.has("grants"));
    }

    @Test
    public void doneUrl() {
        String u = "https://github.com/settings/profile?tab=1";
        assertTrue(CloudDoneUrl.matches("https://github.com/settings", u));
        assertTrue(CloudDoneUrl.matches(" https://github.com/settings/* ", u));
        assertTrue(CloudDoneUrl.matches("https://*.github.com/*", "https://gist.github.com/x"));
        assertTrue(CloudDoneUrl.matches("https://github.com/*/profile", u));
        assertFalse(CloudDoneUrl.matches("https://github.com/login", u));
        assertFalse("a bare * would end every hand-over", CloudDoneUrl.matches("*", u));
        assertFalse(CloudDoneUrl.matches("**", u));
        assertFalse(CloudDoneUrl.matches("", u));
        assertFalse(CloudDoneUrl.matches(null, u));
        assertFalse(CloudDoneUrl.matches("https://github.com/", null));
        assertFalse(CloudDoneUrl.matches("https://github.com/", "about:blank"));
        assertFalse(CloudDoneUrl.matches("about:*", "about:blank"));
        assertFalse(CloudDoneUrl.matches("https://evil.example/*github.com", u));
        // A pattern names a host.
        assertFalse(CloudDoneUrl.matches("https://*", u));
        assertFalse(CloudDoneUrl.matches("http*", u));
        assertFalse(CloudDoneUrl.matches("https://*/*", u));
        assertFalse(CloudDoneUrl.matches("github.com/settings", u));
        // A prefix ends at a boundary.
        assertFalse(CloudDoneUrl.matches("https://a.com", "https://a.com.evil/"));
        assertTrue(CloudDoneUrl.matches("https://a.com", "https://a.com"));
        assertTrue(CloudDoneUrl.matches("https://a.com", "https://a.com/x"));
        assertTrue(CloudDoneUrl.matches("https://a.com", "https://a.com?q=1"));
        assertTrue(CloudDoneUrl.matches("https://a.com", "https://a.com:8443/"));
        assertTrue(CloudDoneUrl.matches("https://a.com/acc", "https://a.com/acc#top"));
        assertFalse(CloudDoneUrl.matches("https://a.com/acc", "https://a.com/account"));
        assertTrue(CloudDoneUrl.matches("https://a.com/acc/", "https://a.com/acc/x"));
        assertFalse(CloudDoneUrl.matches("https://*.a.com/done", "https://x.a.com/doneness"));
        assertTrue(CloudDoneUrl.matches("https://*.a.com/done", "https://x.a.com/done?ok"));
    }

    @Test
    public void publicSuffixExtraSitesAreIgnored() {
        CloudWire.Mailbox m = CloudWire.Mailbox.decode("{\"site\":\"me.github.io\",\"epoch\":1,\"extra_sites\":[\"github.io\",\"com\",\"co.uk\",\"idp.example\"]}");
        assertEquals(Collections.singletonList("idp.example"), m.extraSites);
        assertEquals(Arrays.asList("me.github.io", "idp.example"), m.filterSites("me.github.io"));
    }

    @Test
    public void endingWaitsStayInTheStoreUntilSent() {
        org.relaychat.agent.store.KeyValueStore kv = new org.relaychat.agent.store.KeyValueStore.Memory();
        org.relaychat.agent.store.KeyValueStore app = new org.relaychat.agent.store.KeyValueStore.Memory();
        org.relaychat.agent.store.CommandStore store = new org.relaychat.agent.store.CommandStore(kv, app, org.relaychat.agent.session.Clock.SYSTEM);
        store.addPersonWait(new org.relaychat.agent.store.CommandStore.PersonWait("h1", "hand_over", "b", "ch", true, "b/t"));
        store.addPersonWait(new org.relaychat.agent.store.CommandStore.PersonWait("h2", "hand_over", "b", "ch", true, "b/u"));
        assertEquals(1, store.endingPersonWaits("b/t").size());
        assertEquals("marked once", 0, store.endingPersonWaits("b/t").size());
        assertTrue("not taken again by the task", store.takePersonWaits("b/t").isEmpty());
        // A relaunch before the end was sent still finds it (app_lost).
        org.relaychat.agent.store.CommandStore relaunch = new org.relaychat.agent.store.CommandStore(kv, app, org.relaychat.agent.session.Clock.SYSTEM);
        assertTrue(relaunch.personWaits().containsKey("h1"));
        store.removePersonWait("h1");
        org.relaychat.agent.store.CommandStore later = new org.relaychat.agent.store.CommandStore(kv, app, org.relaychat.agent.session.Clock.SYSTEM);
        assertFalse(later.personWaits().containsKey("h1"));
        assertTrue(later.personWaits().containsKey("h2"));
    }

    @Test
    public void commandEventFields() {
        JsonObject data = CloudJson.parseObject("{\"id\":\"c1\",\"action\":\"open\",\"bot_user_id\":\"b\",\"channel_id\":\"ch\",\"args\":{\"url\":\"https://a.com\"},"
                + "\"cloud_first\":true,\"cloud_fallback\":\"site_on_phone\"}");
        AgentCommand c = AgentCommand.decode(data, 0);
        assertTrue(c.cloudFirst);
        assertEquals("site_on_phone", c.cloudFallback);
        AgentCommand copy = c.withDeadline(5).withTask("t", "T").withFeature("x");
        assertTrue("carried by every copy", copy.cloudFirst);
        assertEquals("site_on_phone", copy.cloudFallback);
        AgentCommand plain = AgentCommand.decode(CloudJson.parseObject("{\"id\":\"c2\",\"action\":\"open\",\"bot_user_id\":\"b\",\"channel_id\":\"ch\",\"cloud_fallback\":\"\"}"), 0);
        assertFalse(plain.cloudFirst);
        assertNull(plain.cloudFallback);
    }

    @Test
    public void strings() {
        AgentStrings ru = new AgentStrings(AgentLanguage.RU);
        AgentStrings en = new AgentStrings(AgentLanguage.EN);
        assertEquals("Виталик продолжает в облаке", ru.continuesInCloud("Виталик"));
        assertEquals("Vitalik continues in the cloud", en.continuesInCloud("Vitalik"));
        assertEquals("Виталик забрал страницу в облако", ru.takenToCloud("Виталик"));
        assertEquals("Оставлять dns-shop.ru на телефоне", ru.keepOnPhone("dns-shop.ru"));
        assertEquals("Keep dns-shop.ru on Phone", en.keepOnPhone("dns-shop.ru"));
        assertEquals("сайт не работает в облаке · на телефоне", ru.cloudFallback("refused"));
        assertEquals("оставлено на телефоне", ru.cloudFallback("kept_on_phone"));
        assertEquals("сайт открыт на телефоне", ru.cloudFallback("site_on_phone"));
        assertEquals("облако занято · на телефоне", ru.cloudFallback("cloud_full"));
        assertEquals("облако недоступно · на телефоне", ru.cloudFallback("cloud_unavailable"));
        assertEquals("the cloud is unreachable · on your phone", en.cloudFallback("anything"));
    }
}
