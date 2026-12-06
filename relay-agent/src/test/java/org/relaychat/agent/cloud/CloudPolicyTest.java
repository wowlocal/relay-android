package org.relaychat.agent.cloud;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The committable rule, Android's commit triggers, the lazy return and the 2 s socket fence. */
public class CloudPolicyTest {
    static final long NOW = 1_796_500_000_000L;

    static CloudPolicy.PageFacts ok() {
        CloudPolicy.PageFacts f = new CloudPolicy.PageFacts();
        f.site = "github.com";
        f.synced = true;
        return f;
    }

    @Test
    public void committable() {
        assertNull(CloudPolicy.keptReason(ok(), NOW));
        CloudPolicy.PageFacts f = ok();
        f.hasLivePage = false;
        assertEquals("no page", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.isAppOrWidget = true;
        f.personHasPage = true;
        assertEquals("a bot app's page", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.personHasPage = true;
        assertEquals("you have the page", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.questionUp = true;
        assertEquals("a question is waiting for you", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.inTransit = true;
        assertEquals("the page was moving on screen", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.hasPopupStack = true;
        assertEquals("the page has a popup open", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.keptOnPhone = true;
        assertEquals("you keep github.com on the phone", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.refusedAt = NOW - 3_600_000;
        assertEquals("the site wouldn't continue in the cloud", CloudPolicy.keptReason(f, NOW));
        f.refusedAt = NOW - CloudPolicy.REFUSAL_MEMORY_MS;
        assertNull(CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.overBudget = "too much page data (over 2 MB)";
        assertEquals("too much page data (over 2 MB)", CloudPolicy.keptReason(f, NOW));
        f = ok();
        f.synced = false;
        assertEquals("the cloud has not got the page yet", CloudPolicy.keptReason(f, NOW));
    }

    @Test
    public void androidCommitsOnlyWhenTheServiceLetsGo() {
        // In front: never.
        assertNull(CloudPolicy.commitReason(true, 0, false, false, true));
        // The service keeps the working page running: a short (or long) absence keeps it on the phone.
        assertNull(CloudPolicy.commitReason(false, 600_000, true, true, false));
        // The service went while the run holds: the person turned it off, or Android refused it.
        assertEquals("service_off", CloudPolicy.commitReason(false, 0, true, false, false));
        // The run ended in the background (the gap): the service stops at its cap.
        assertEquals("service_cap", CloudPolicy.commitReason(false, 0, false, false, true));
        // No run: after the debounce only.
        assertNull(CloudPolicy.commitReason(false, CloudPolicy.COMMIT_DEBOUNCE_MS - 1, false, true, false));
        assertEquals("no_service", CloudPolicy.commitReason(false, CloudPolicy.COMMIT_DEBOUNCE_MS, false, true, false));
    }

    static CloudWire.Route route(String state, String device, String tasksJson, Long since) {
        return CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"github.com\",\"state\":\"" + state + "\",\"device\":\"" + device
                + "\",\"epoch\":3" + (since != null ? ",\"since\":" + since : "") + ",\"tasks\":" + tasksJson + "}"));
    }

    @Test
    public void lazyReturn() {
        String one = "[{\"bot\":\"b\",\"task\":\"t\",\"last_command_at\":" + (NOW - 5_000) + "}]";
        assertEquals(CloudPolicy.ReturnKind.RESUME_HERE, CloudPolicy.returnAction(null, "d1", NOW, false).kind);
        assertEquals(CloudPolicy.ReturnKind.RESUME_HERE, CloudPolicy.returnAction(route("phone", "d1", "[]", null), "d1", NOW, false).kind);
        assertEquals(CloudPolicy.ReturnKind.ELSEWHERE, CloudPolicy.returnAction(route("phone", "d2", "[]", null), "d1", NOW, false).kind);
        assertEquals(CloudPolicy.ReturnKind.UNFENCE, CloudPolicy.returnAction(route("committed", "d1", one, null), "d1", NOW, false).kind);
        assertEquals(CloudPolicy.ReturnKind.ELSEWHERE, CloudPolicy.returnAction(route("committed", "d2", one, null), "d1", NOW, false).kind);
        assertEquals(CloudPolicy.ReturnKind.STAY, CloudPolicy.returnAction(route("moving", "cloud:reliable", one, null), "d1", NOW, false).kind);
        assertEquals("person", CloudPolicy.returnAction(route("moving", "cloud:reliable", one, null), "d1", NOW, true).reason);
        // Opening Relay does not pull a working agent's page back.
        assertEquals(CloudPolicy.ReturnKind.STAY, CloudPolicy.returnAction(route("cloud", "cloud:reliable", one, null), "d1", NOW, false).kind);
        assertEquals("person", CloudPolicy.returnAction(route("cloud", "cloud:reliable", one, null), "d1", NOW, true).reason);
        String handover = "[{\"bot\":\"b\",\"task\":\"t\",\"handover\":{\"id\":\"h1\",\"message\":\"Sign in\"}}]";
        assertEquals("handover", CloudPolicy.returnAction(route("cloud", "cloud:reliable", handover, null), "d1", NOW, false).reason);
        assertEquals("task_end", CloudPolicy.returnAction(route("cloud", "cloud:reliable", "[]", null), "d1", NOW, false).reason);
        String idle = "[{\"bot\":\"b\",\"task\":\"t\",\"last_command_at\":" + (NOW - CloudPolicy.IDLE_RETURN_MS) + "}]";
        assertEquals("idle", CloudPolicy.returnAction(route("cloud", "cloud:reliable", idle, null), "d1", NOW, false).reason);
        // No command yet: counted from the route's since.
        String none = "[{\"bot\":\"b\",\"task\":\"t\"}]";
        assertEquals(CloudPolicy.ReturnKind.STAY, CloudPolicy.returnAction(route("cloud", "cloud:reliable", none, NOW - 1000), "d1", NOW, false).kind);
        assertEquals("idle", CloudPolicy.returnAction(route("cloud", "cloud:reliable", none, NOW - 200_000), "d1", NOW, false).reason);
    }

    @Test
    public void socketFence() {
        assertEquals(CloudPolicy.SocketAction.NONE, CloudPolicy.socketAction(-1, 10_000, true, false, false));
        assertEquals(CloudPolicy.SocketAction.NONE, CloudPolicy.socketAction(9_000, 10_000, true, false, false));
        assertEquals(CloudPolicy.SocketAction.FENCE, CloudPolicy.socketAction(8_000, 10_000, true, false, false));
        assertEquals(CloudPolicy.SocketAction.NONE, CloudPolicy.socketAction(0, 10_000, false, false, false));
        assertEquals(CloudPolicy.SocketAction.CHECK_ROUTES, CloudPolicy.socketAction(0, 10_000, true, true, false));
        assertEquals(CloudPolicy.SocketAction.NONE, CloudPolicy.socketAction(0, 10_000, true, true, true));
        assertEquals(CloudPolicy.SocketAction.NONE, CloudPolicy.socketAction(0, 10_000, true, false, true));
    }

    @Test
    public void aSiteCommitsOnlyWhenEveryLiveTaskOnItIsCommittableAndDue() {
        java.util.List<CloudPolicy.SiteTask> t = new java.util.ArrayList<CloudPolicy.SiteTask>();
        // A is committable and due; B on the same site is in a hand-over: neither moves (two holders otherwise).
        t.add(new CloudPolicy.SiteTask("b/A", "github.com", null, "service_cap", false));
        t.add(new CloudPolicy.SiteTask("b/B", "github.com", "you have the page", "service_cap", false));
        // C and D on another site both due: the site moves with both.
        t.add(new CloudPolicy.SiteTask("b/C", "shop.example", null, "no_service", false));
        t.add(new CloudPolicy.SiteTask("b2/D", "shop.example", null, "service_off", false));
        // E committable but its service still works it (no reason): its site stays.
        t.add(new CloudPolicy.SiteTask("b/E", "flights.example", null, "no_service", false));
        t.add(new CloudPolicy.SiteTask("b/F", "flights.example", null, null, false));
        // G's site is already committed (a task fenced): not again.
        t.add(new CloudPolicy.SiteTask("b/G", "docs.example", null, "no_service", false));
        t.add(new CloudPolicy.SiteTask("b/H", "docs.example", null, "no_service", true));
        // A page with no site blocks nothing.
        t.add(new CloudPolicy.SiteTask("b/I", null, "no page", null, false));
        java.util.Map<String, java.util.List<String>> out = CloudPolicy.sitesToCommit(t);
        assertEquals(java.util.Collections.singleton("shop.example"), out.keySet());
        assertEquals(java.util.Arrays.asList("b/C", "b2/D"), out.get("shop.example"));
    }

    @Test
    public void onlyFailedRefusedOnAPhoneRouteIsRemembered() {
        CloudPolicy.Refusals r = new CloudPolicy.Refusals();
        // The service ended the move: the site would not continue in the cloud.
        assertTrue(r.noteRoute(CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"bank.example\",\"state\":\"phone\",\"epoch\":4,\"reason\":\"refused\",\"failed\":\"refused\"}")), NOW));
        assertEquals(NOW, r.refusedAt("bank.example", NOW));
        // Transient failures: the next hide may try again.
        assertFalse(r.noteRoute(CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"full.example\",\"state\":\"phone\",\"epoch\":4,\"failed\":\"cloud_full\"}")), NOW));
        assertFalse(r.noteRoute(CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"restart.example\",\"state\":\"phone\",\"epoch\":4,\"failed\":\"cloud_restarted\"}")), NOW));
        // The commit's top-level refused (not committable) is not a cloud refusal.
        assertFalse(r.noteRoute(CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"kept.example\",\"state\":\"phone\",\"epoch\":4,\"refused\":\"kept_on_phone\"}")), NOW));
        // failed on a route that is not phone (a stale event shape): ignored.
        assertFalse(r.noteRoute(CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"x.example\",\"state\":\"cloud\",\"epoch\":4,\"failed\":\"refused\"}")), NOW));
        assertEquals(-1, r.refusedAt("full.example", NOW));
        assertEquals(-1, r.refusedAt("kept.example", NOW));
        // The committable rule then keeps the site on the phone for 24 hours.
        CloudPolicy.PageFacts f = ok();
        f.site = "bank.example";
        f.refusedAt = r.refusedAt("bank.example", NOW + 1000);
        assertEquals("the site wouldn't continue in the cloud", CloudPolicy.keptReason(f, NOW + 1000));
    }

    @Test
    public void refusalsAreRemembered24Hours() {
        CloudPolicy.Refusals r = new CloudPolicy.Refusals();
        r.refused("bank.example", NOW);
        assertEquals(NOW, r.refusedAt("bank.example", NOW + 1000));
        CloudPolicy.Refusals again = CloudPolicy.Refusals.decode(r.encode(NOW + 1000));
        assertEquals(NOW, again.refusedAt("bank.example", NOW + 2000));
        assertEquals(-1, again.refusedAt("bank.example", NOW + CloudPolicy.REFUSAL_MEMORY_MS));
        assertTrue(CloudPolicy.Refusals.decode(again.encode(NOW + CloudPolicy.REFUSAL_MEMORY_MS)).refusedAt("bank.example", NOW) < 0);
    }

    static CloudWire.Route refusedRoute(String site, long epoch, String tasks) {
        return CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"" + site + "\",\"state\":\"phone\",\"epoch\":" + epoch
                + ",\"reason\":\"refused\",\"failed\":\"refused\",\"tasks\":" + tasks + "}"));
    }

    @Test
    public void aRefusalIsRecordedOncePerEpochNotOnEveryRepublishReadOrRelaunch() {
        CloudPolicy.Refusals r = new CloudPolicy.Refusals();
        assertTrue(r.noteRoute(refusedRoute("lab.example", 7, "[]"), NOW));
        // The plugin keeps failed on the route and publishes it again at the same epoch on a task-list change.
        assertFalse(r.noteRoute(refusedRoute("lab.example", 7, "[{\"bot\":\"b\",\"task\":\"t\"}]"), NOW + 60_000));
        assertEquals("the refusal's time is the first one", NOW, r.refusedAt("lab.example", NOW + 60_000));
        // The refusal forgotten (the lab's cloud-forget-refused): the old failed on a route read does not bring it back.
        r.clear();
        assertFalse(r.noteRoute(refusedRoute("lab.example", 7, "[]"), NOW + 120_000));
        assertEquals(-1, r.refusedAt("lab.example", NOW + 120_000));
        // Nor after a relaunch (the memory persisted), nor once the 24 hours are over.
        CloudPolicy.Refusals relaunched = CloudPolicy.Refusals.decode(r.encode(NOW + 180_000));
        assertFalse(relaunched.noteRoute(refusedRoute("lab.example", 7, "[]"), NOW + 180_000));
        assertFalse(relaunched.noteRoute(refusedRoute("lab.example", 6, "[]"), NOW + 180_000));
        assertEquals(-1, relaunched.refusedAt("lab.example", NOW + 180_000));
        // A new refusal (a newer epoch) is recorded.
        assertTrue(relaunched.noteRoute(refusedRoute("lab.example", 9, "[]"), NOW + 240_000));
        assertEquals(NOW + 240_000, relaunched.refusedAt("lab.example", NOW + 240_000));
        CloudPolicy.Refusals day = CloudPolicy.Refusals.decode(relaunched.encode(NOW + 240_000 + CloudPolicy.REFUSAL_MEMORY_MS));
        assertEquals(-1, day.refusedAt("lab.example", NOW + 240_000 + CloudPolicy.REFUSAL_MEMORY_MS));
        assertFalse(day.noteRoute(refusedRoute("lab.example", 9, "[]"), NOW + 240_000 + CloudPolicy.REFUSAL_MEMORY_MS));
        // A memory written before the counted epochs (a flat map) still reads.
        assertEquals(NOW, CloudPolicy.Refusals.decode("{\"old.example\":" + NOW + "}").refusedAt("old.example", NOW + 1));
    }
}
