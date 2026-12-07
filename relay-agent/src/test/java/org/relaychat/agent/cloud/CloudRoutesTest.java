package org.relaychat.agent.cloud;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Routes and remote tasks: GET /v2/cloud/routes, the cloud_route event, the lease, the status line. */
public class CloudRoutesTest {
    static CloudWire.Route route(String site, String state, String device, long epoch, long since, String... tasks) {
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < tasks.length; i++) {
            if (i > 0) t.append(',');
            t.append("{\"bot\":\"b1\",\"bot_name\":\"Vitalik\",\"task\":\"").append(tasks[i]).append("\",\"title\":\"").append(tasks[i]).append("\"}");
        }
        String json = "{\"site\":\"" + site + "\",\"state\":\"" + state + "\",\"device\":\"" + device + "\",\"epoch\":" + epoch
                + ",\"since\":" + since + ",\"tasks\":[" + t + "]}";
        return CloudWire.Route.decode(CloudJson.parseObject(json));
    }

    @Test
    public void replaceApplyAndEpochs() {
        CloudRoutes r = new CloudRoutes();
        assertFalse(r.isLoaded());
        r.replaceAll(Arrays.asList(route("github.com", "cloud", "cloud:reliable", 4, 100, "pr"), route("a.com", "phone", "d1", 2, 50)));
        assertTrue(r.isLoaded());
        assertNull(r.route("a.com")); // a phone route is no route
        assertEquals(CloudWire.RouteState.CLOUD, r.route("github.com").state);
        assertFalse(r.apply(route("github.com", "committed", "d1", 3, 100))); // older
        assertTrue(r.apply(route("github.com", "phone", "d1", 5, 100)));
        assertNull(r.route("github.com"));
        assertTrue(r.apply(route("x.org", "moving", "cloud:standard", 1, 10, "t")));
        assertNotNull(r.routeForUrl("https://www.x.org/a"));
        assertTrue(r.awaitLoaded(0));
    }

    @Test
    public void anOlderEpochNeverReplacesANewerOne() {
        CloudRoutes r = new CloudRoutes();
        assertTrue(r.apply(route("github.com", "cloud", "cloud:reliable", 6, 100, "pr")));
        // Back to the phone at 7: the route goes from the table, its epoch stays known.
        assertTrue(r.apply(route("github.com", "phone", "d1", 7, 100)));
        assertNull(r.route("github.com"));
        // A late event of epoch 6 (cloud) must not bring it back.
        assertFalse(r.apply(route("github.com", "cloud", "cloud:reliable", 6, 100, "pr")));
        assertNull(r.route("github.com"));
        assertEquals(7, r.epoch("github.com"));
        // Same epoch (a task-list change) applies.
        assertTrue(r.apply(route("github.com", "phone", "d1", 7, 100)));
        // A GET answered before a newer event landed: the event stands.
        assertTrue(r.apply(route("x.org", "cloud", "cloud:reliable", 9, 10, "t")));
        r.replaceAll(Collections.singletonList(route("x.org", "committed", "d1", 8, 10, "t")));
        assertEquals(CloudWire.RouteState.CLOUD, r.route("x.org").state);
        r.replaceAll(Collections.singletonList(route("github.com", "cloud", "cloud:reliable", 5, 100, "pr")));
        assertNull("an older list never brings back a site the phone holds at a newer epoch", r.route("github.com"));
    }

    @Test
    public void aSiteHandedBackWhileRelayWasClosedIsPendingUntilTakenBack() {
        CloudRoutes r = new CloudRoutes();
        CloudWire.Route back = CloudWire.Route.decode(CloudJson.parseObject("{\"site\":\"wp.example\",\"state\":\"phone\",\"device\":\"d1\",\"epoch\":12,"
                + "\"pending_takeback\":true,\"tasks\":[{\"bot\":\"b1\",\"bot_name\":\"Vitalik\",\"task\":\"post\",\"url\":\"https://wp.example/wp-admin/\","
                + "\"handover\":{\"id\":\"h9\",\"message\":\"Sign in\"}}]}"));
        assertTrue(back.pendingTakeback);
        // GET /v2/cloud/routes at launch lists it beside the others; it is no lease (the phone holds the site).
        r.replaceAll(Arrays.asList(back, route("github.com", "cloud", "cloud:reliable", 4, 200, "pr")));
        assertEquals(1, r.pendingTakebacks().size());
        assertEquals("h9", r.pendingTakebacks().get(0).tasks.get(0).handover.id);
        assertNull(r.route("wp.example"));
        assertNull(r.lease("wp.example", "d2"));
        r.takenBack("wp.example");
        assertTrue(r.pendingTakebacks().isEmpty());
        // The same flag on a cloud_route event; a later change of the site clears it.
        assertTrue(r.apply(back));
        assertEquals(1, r.pendingTakebacks().size());
        assertTrue(r.apply(route("wp.example", "committed", "d1", 13, 300, "post")));
        assertTrue(r.pendingTakebacks().isEmpty());
        // A plain phone route is not pending.
        assertTrue(r.apply(route("wp.example", "phone", "d1", 14, 300)));
        assertTrue(r.pendingTakebacks().isEmpty());
    }

    @Test
    public void leaseAndRemoteTasks() {
        CloudRoutes r = new CloudRoutes();
        r.replaceAll(Arrays.asList(
                route("github.com", "cloud", "cloud:reliable", 4, 200, "pr", "issues"),
                route("flights.example", "moving", "cloud:standard", 2, 100, "flights"),
                route("mine.com", "committed", "d1", 3, 300, "m"),
                route("other.com", "committed", "d2", 3, 300, "o")));
        assertNotNull(r.lease("github.com", "d1"));
        assertNotNull(r.lease("mine.com", "d1")); // until the un-fence lands
        assertNotNull(r.lease("other.com", "d1"));
        assertNull(r.lease("free.com", "d1"));
        List<CloudRoutes.RemoteTask> tasks = r.remoteTasks();
        assertEquals(3, tasks.size());
        assertEquals("b1/flights", tasks.get(0).key); // the oldest site first
        assertEquals("Vitalik · flights", tasks.get(0).label());
        assertEquals("github.com", tasks.get(1).site);
        assertTrue(r.botInCloud("b1"));
        assertFalse(r.botInCloud("b2"));
        assertEquals(Arrays.asList("flights.example", "github.com"), r.cloudSites());
        assertNotNull(r.remoteTask("b1/issues"));
    }

    @Test
    public void statusLine() {
        assertEquals("Off", CloudRoutes.statusLine(false, false, null));
        assertEquals("Cloud unreachable · pages stay on the phone", CloudRoutes.statusLine(true, true, null));
        assertEquals("On · nothing in the cloud", CloudRoutes.statusLine(true, false, Collections.<String>emptyList()));
        assertEquals("On · 2 pages in the cloud (github.com, flights.example)", CloudRoutes.statusLine(true, false, Arrays.asList("github.com", "flights.example")));
        assertEquals("On · 1 page in the cloud (github.com)", CloudRoutes.statusLine(true, false, Collections.singletonList("github.com")));
    }
}
