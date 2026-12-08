package org.relaychat.agent.hub;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;

import java.util.Arrays;
import java.util.ArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Live cards in the account's Hub (docs relay-hub-live.md §1): the list's {@code live} / {@code checked_at}, the local
 * state applied into the widgets handed out (fields, data mirror, checkedAt; never dataRev), keyed by id + createdAt,
 * the device's PUT (when it is sent, its answers), events without {@code rev}, the {@code hub_live} gate, tile updates.
 */
public class HubStoreLiveTest {
    static final long T0 = 1_700_000_000_000L;

    final FakeHubPlugin plugin = new FakeHubPlugin();
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);
    int notified;

    {
        plugin.features = new ArrayList<String>(Arrays.asList("hub", "hub_live"));
        plugin.now = T0;
    }

    HubStore store() {
        return new HubStore(plugin, files, "acc", clock, new HubStore.Listener() {
            @Override
            public void hubChanged() {
                notified++;
            }
        });
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    JsonObject liveWidget(String slug, long createdAt, int value, long checkedAt) {
        JsonObject v = FakeHubPlugin.view("b", slug, slug, createdAt);
        v.addProperty("template", "stat");
        v.add("fields", json("{\"title\":\"Pressure\",\"value\":" + value + ",\"unit\":\"bar\"}"));
        v.add("data", json("{\"title\":\"Pressure\",\"value\":" + value + ",\"unit\":\"bar\"}"));
        v.add("live", json("{\"app\":\"zont\",\"widget\":\"pressure\",\"every\":900}"));
        if (checkedAt > 0) v.addProperty("checked_at", checkedAt);
        return plugin.put(v);
    }

    static HubLive.Outcome ok(String fields, long at) {
        return HubLive.Outcome.ok(json(fields), at);
    }

    // MARK: the list

    @Test
    public void theListCarriesLiveAndCheckedAt() {
        liveWidget("p", 1, 1, T0 - 60_000);
        HubStore s = store();
        assertTrue(s.refresh("launch"));
        HubWidget w = s.widget("b.p");
        assertNotNull(w.live);
        assertEquals("zont", w.live.app);
        assertEquals("pressure", w.live.widget);
        assertEquals(900, w.live.every);
        assertEquals(T0 - 60_000, w.checkedAt);
        assertEquals(Math.max(w.updatedAt, w.checkedAt), w.dataUpdated());
        assertTrue(s.liveFeature());
        // Persisted with the list.
        HubWidget again = store().widget("b.p");
        assertEquals(T0 - 60_000, again.checkedAt);
        assertEquals("pressure", again.live.widget);
        // A static card has neither.
        assertNull(HubWidget.fromJson(FakeHubPlugin.view("b", "x", "x", 1)).live);
    }

    @Test
    public void stalenessUsesTheCheckTime() {
        JsonObject v = liveWidget("p", 1, 1, T0 - 10_000);
        v.addProperty("stale_after", 60);
        v.addProperty("updated_at", T0 - 3_600_000);
        HubStore s = store();
        s.refresh("launch");
        assertFalse(s.widget("b.p").stale(T0));
        assertTrue(s.widget("b.p").stale(T0 + 120_000));
    }

    // MARK: the local value

    @Test
    public void aRunsValueIsAppliedIntoTheWidget() {
        liveWidget("p", 1, 1, T0 - 3_600_000);
        HubStore s = store();
        s.refresh("launch");
        int before = notified;
        assertTrue(s.recordRun("b.p", ok("{\"value\":1.4,\"unit\":\"bar\"}", T0 - 1_000)));
        HubWidget w = s.widget("b.p");
        assertEquals("1.4", w.fields.get("value").getAsString());
        assertEquals(w.fields, w.data); // the data mirror
        assertEquals(T0 - 1_000, w.checkedAt);
        assertEquals(1, w.dataRev); // never a local data_rev
        assertEquals("1", s.serverWidget("b.p").fields.get("value").getAsString());
        assertEquals("1.4", s.tiles(T0).get(0).widget.fields.get("value").getAsString());
        assertEquals("1.4", s.widgets().get(0).fields.get("value").getAsString());
        assertEquals(before + 1, notified);
        HubLive.Local l = s.liveState("b.p");
        assertEquals(HubLive.OK, l.status);
        assertEquals(T0, l.lastAttempt);
        assertTrue(l.pending);
        // A later failure keeps the value and says so on this device only.
        clock.advance(120_000);
        s.recordRun("b.p", HubLive.Outcome.needsPerson(Arrays.asList("login"), "https://my.zont.online/"));
        assertEquals("1.4", s.widget("b.p").fields.get("value").getAsString());
        l = s.liveState("b.p");
        assertEquals(HubLive.NEEDS_PERSON, l.status);
        assertEquals(Arrays.asList("login"), l.blockers);
        assertEquals(1, l.failures);
        // Persisted per account.
        HubStore next = store();
        assertEquals(HubLive.NEEDS_PERSON, next.liveState("b.p").status);
        assertEquals("1.4", next.widget("b.p").fields.get("value").getAsString());
        // Nothing of it went to the server.
        assertEquals(0, plugin.count("PUT v1/hub/widgets/b/p/live"));
    }

    @Test
    public void theServersNewerValueWins() {
        liveWidget("p", 1, 1, T0 - 10_000);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", ok("{\"value\":2}", T0 - 20_000)); // older than the server's check
        assertEquals("1", s.widget("b.p").fields.get("value").getAsString());
        assertEquals(T0 - 10_000, s.widget("b.p").checkedAt);
    }

    @Test
    public void localStateIsKeyedByCreatedAt() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", HubLive.Outcome.error("network"));
        assertEquals(HubLive.ERROR, s.liveState("b.p").status);
        // Removed and posted again: a new created_at, a clean state.
        plugin.widgets.remove("b.p");
        liveWidget("p", 2, 1, 0);
        s.refresh("again");
        assertEquals(HubLive.NONE, s.liveState("b.p").status);
        assertFalse(files.read("relay-hub/acc/live.json") != null && new String(files.read("relay-hub/acc/live.json")).contains("b.p@1"));
        // A card that is not live has no state.
        JsonObject v = FakeHubPlugin.view("b", "s", "s", 3);
        plugin.put(v);
        s.refresh("third");
        assertNull(s.liveState("b.s"));
        assertFalse(s.recordRun("b.s", ok("{\"value\":1}", T0)));
    }

    // MARK: the PUT

    @Test
    public void aChangedValueIsSentAndTheRecordTakesTheAnswer() {
        liveWidget("p", 1, 1, T0 - 3_600_000);
        HubStore s = store();
        s.refresh("launch");
        long revBefore = s.rev(), seenBefore = s.seenRev();
        s.recordRun("b.p", ok("{\"value\":1.4,\"unit\":\"bar\"}", T0 - 2_000));
        HubStore.Push p = s.pushLive("b.p");
        assertEquals("sent", p.outcome);
        assertEquals(1, plugin.count("PUT v1/hub/widgets/b/p/live"));
        JsonObject body = json(plugin.bodies.get(plugin.bodies.size() - 1));
        assertEquals(2_000, body.get("age_ms").getAsLong());
        assertEquals("1.4", body.getAsJsonObject("fields").get("value").getAsString());
        HubWidget server = s.serverWidget("b.p");
        assertEquals(2, server.dataRev);
        assertEquals(T0 - 2_000, server.checkedAt);
        assertEquals("1.4", server.fields.get("value").getAsString());
        assertEquals("Pressure", server.fields.get("title").getAsString()); // the title kept
        assertNull(s.liveState("b.p").fields); // the server has it now
        assertFalse(s.liveState("b.p").pending);
        assertEquals(revBefore, s.rev());
        assertEquals(seenBefore, s.seenRev());
        // Nothing pending: nothing sent again.
        assertEquals("skipped", s.pushLive("b.p").outcome);
        assertEquals(1, plugin.count("PUT v1/hub/widgets/b/p/live"));
    }

    @Test
    public void theSameValueIsSentOnlyWhenTheCheckIsOld() {
        liveWidget("p", 1, 1, T0 - 60_000);
        HubStore s = store();
        s.refresh("launch");
        // Same fields (the title comes from the stored ones), checked a minute ago (every/2 = 7.5 min): not sent.
        s.recordRun("b.p", ok("{\"value\":1,\"unit\":\"bar\"}", T0 - 1_000));
        assertEquals("skipped", s.pushLive("b.p").outcome);
        assertEquals(0, plugin.count("PUT v1/hub/widgets/b/p/live"));
        // Checked 8 minutes ago: sent; unchanged, so only checked_at moves.
        plugin.widgets.get("b.p").addProperty("checked_at", T0 - 480_000);
        s.refresh("again");
        clock.advance(120_000);
        plugin.now += 120_000;
        s.recordRun("b.p", ok("{\"value\":1,\"unit\":\"bar\"}", clock.wallMs()));
        HubStore.Push p = s.pushLive("b.p");
        assertEquals("sent", p.outcome);
        assertEquals(1, s.serverWidget("b.p").dataRev);
        assertEquals(clock.wallMs(), s.serverWidget("b.p").checkedAt);
    }

    @Test
    public void withoutTheFeatureTheValueStaysLocal() {
        plugin.features = new ArrayList<String>(Arrays.asList("hub"));
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        assertFalse(s.liveFeature());
        s.recordRun("b.p", ok("{\"value\":5}", T0));
        assertEquals("local", s.pushLive("b.p").outcome);
        assertEquals(0, plugin.count("PUT v1/hub/widgets/b/p/live"));
        assertEquals("5", s.widget("b.p").fields.get("value").getAsString());
    }

    @Test
    public void rejectedValuesAreDropped() {
        for (int status : new int[]{400, 404, 409}) {
            plugin.widgets.clear();
            liveWidget("p", status, 1, 0);
            HubStore s = store();
            s.refresh("launch");
            plugin.liveStatus = status;
            s.recordRun("b.p", ok("{\"value\":9}", T0));
            HubStore.Push p = s.pushLive("b.p");
            assertEquals("rejected", p.outcome);
            assertNotNull(p.detail);
            assertTrue(p.detail, p.detail.contains("test"));
            assertNull(s.liveState("b.p").fields);
            assertFalse(s.liveState("b.p").pending);
            assertEquals("1", s.widget("b.p").fields.get("value").getAsString()); // the server's again
            assertEquals(0, s.widget("b.p").checkedAt); // and its stamp: never checked
            assertEquals(0, s.liveState("b.p").at); // the due rule does not think it fresh
            plugin.liveStatus = 0;
        }
    }

    @Test
    public void rateLimitAndNoNetworkKeepItForTheNextPull() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", ok("{\"value\":3}", T0));
        plugin.liveStatus = 429;
        assertEquals("kept", s.pushLive("b.p").outcome);
        assertTrue(s.liveState("b.p").pending);
        plugin.liveStatus = 0;
        plugin.offline = true;
        assertEquals("kept", s.pushLive("b.p").outcome);
        assertTrue(s.liveState("b.p").pending);
        assertEquals("3", s.widget("b.p").fields.get("value").getAsString());
        plugin.offline = false;
        assertTrue(s.refresh("connected")); // the pull sends it
        assertEquals(3, plugin.count("PUT v1/hub/widgets/b/p/live"));
        assertFalse(s.liveState("b.p").pending);
        assertEquals("3", s.serverWidget("b.p").fields.get("value").getAsString());
    }

    @Test
    public void aStaleWriteDropsOursAndPulls() {
        liveWidget("p", 1, 1, T0 - 1_000);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", ok("{\"value\":3}", T0)); // newer here
        plugin.widgets.get("b.p").addProperty("checked_at", T0 + 5_000); // another device, meanwhile
        plugin.now = T0 + 5_000;
        HubStore.Push p = s.pushLive("b.p");
        assertEquals("stale", p.outcome);
        assertTrue(p.pull);
        assertNull(s.liveState("b.p").fields);
    }

    @Test
    public void theStoredTitleStaysOnALocalValue() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", ok("{\"value\":5}", T0));
        assertEquals("Pressure", s.widget("b.p").fields.get("title").getAsString());
        assertEquals("5", s.widget("b.p").fields.get("value").getAsString());
        assertEquals(s.widget("b.p").fields, s.widget("b.p").data);
    }

    @Test
    public void aValueBeforeTheFeaturesAreKnownIsSentByThePull() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        HubStore next = store(); // a relaunch: the saved list, no v2/config yet
        next.recordRun("b.p", ok("{\"value\":6}", T0));
        assertEquals("kept", next.pushLive("b.p").outcome);
        assertTrue(next.liveState("b.p").pending);
        assertEquals(0, plugin.count("PUT v1/hub/widgets/b/p/live"));
        assertTrue(next.refresh("connected"));
        assertEquals(1, plugin.count("PUT v1/hub/widgets/b/p/live"));
        assertEquals("6", next.serverWidget("b.p").fields.get("value").getAsString());
    }

    @Test
    public void anAnswerForAnOlderValueLeavesTheNewerOne() {
        liveWidget("p", 1, 1, 0);
        final HubStore[] s = {null};
        // The server answers while a newer run lands (the request is out).
        PluginTransportProxy proxy = new PluginTransportProxy(plugin, new Runnable() {
            @Override
            public void run() {
                clock.advance(1_000);
                s[0].recordRun("b.p", ok("{\"value\":8}", clock.wallMs()));
            }
        });
        s[0] = new HubStore(proxy, files, "acc", clock, null);
        s[0].refresh("launch");
        s[0].recordRun("b.p", ok("{\"value\":7}", T0));
        assertEquals("sent", s[0].pushLive("b.p").outcome);
        HubLive.Local l = s[0].liveState("b.p");
        assertEquals("8", l.fields.get("value").getAsString());
        assertTrue(l.pending);
        assertEquals("8", s[0].widget("b.p").fields.get("value").getAsString());
    }

    /** Runs {@code during} as a live PUT is answered. */
    static final class PluginTransportProxy implements org.relaychat.agent.wire.PluginTransport {
        final FakeHubPlugin inner;
        final Runnable during;

        PluginTransportProxy(FakeHubPlugin inner, Runnable during) {
            this.inner = inner;
            this.during = during;
        }

        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            Response r = inner.request(method, path, body, timeoutMs);
            if (method.equals("PUT") && path.endsWith("/live")) during.run();
            return r;
        }
    }

    // MARK: events

    @Test
    public void anEventWithoutRevMergesWithoutAPullOrTheDot() {
        liveWidget("p", 1, 1, T0 - 3_600_000);
        HubStore s = store();
        s.refresh("launch");
        s.markSeen();
        long rev = s.rev();
        int before = notified;
        // Another device's value.
        assertFalse(s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"data_rev\":2,\"checked_at\":"
                + (T0 - 5_000) + ",\"fields\":{\"title\":\"Pressure\",\"value\":1.6},\"data\":{\"title\":\"Pressure\",\"value\":1.6}}")));
        assertEquals(rev, s.rev());
        assertEquals(rev, s.seenRev());
        assertEquals("1.6", s.widget("b.p").fields.get("value").getAsString());
        assertEquals(2, s.widget("b.p").dataRev);
        assertEquals(T0 - 5_000, s.widget("b.p").checkedAt);
        assertEquals(before + 1, notified);
        // checked_at only (an unchanged value).
        assertFalse(s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"data_rev\":2,\"checked_at\":" + T0 + "}")));
        assertEquals(T0, s.widget("b.p").checkedAt);
        assertEquals("1.6", s.widget("b.p").fields.get("value").getAsString());
        assertEquals(rev, s.rev());
        assertEquals(1, plugin.count("GET v1/hub"));
        // Persisted.
        assertEquals(T0, store().widget("b.p").checkedAt);
    }

    @Test
    public void aLocalValueTheServerCaughtUpWithIsDropped() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        s.recordRun("b.p", ok("{\"value\":3}", T0 - 1_000));
        assertNotNull(s.liveState("b.p").fields);
        s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"data_rev\":2,\"checked_at\":" + T0
                + ",\"fields\":{\"value\":4},\"data\":{\"value\":4}}"));
        assertNull(s.liveState("b.p").fields);
        assertEquals(HubLive.OK, s.liveState("b.p").status); // the status stays this device's
        assertEquals("4", s.widget("b.p").fields.get("value").getAsString());
    }

    @Test
    public void onlyAnUpdateWithCheckedAtIsADeviceWrite() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        // No rev and no checked_at (not a device write): as before, html only pulls.
        assertTrue(s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"data_rev\":1,\"html_rev\":2}")));
        // A meta change always pulls.
        assertTrue(s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"data_rev\":1,\"checked_at\":5,\"meta\":true}")));
    }

    @Test
    public void aRevEventStillWorksAsBefore() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        // A bot's fields write: rev moves, the dot lights, checked_at does not.
        assertFalse(s.handleEvent(json("{\"kind\":\"update\",\"bot\":\"b\",\"slug\":\"p\",\"id\":\"b.p\",\"rev\":9,\"data_rev\":2,\"html_rev\":1,"
                + "\"fields\":{\"value\":8},\"data\":{\"value\":8}}")));
        assertEquals(9, s.rev());
        assertEquals(0, s.widget("b.p").checkedAt);
    }

    // MARK: a tile on screen

    @Test
    public void aTileUpdatesOnceAMinuteAndNeverClearsNeedsYou() {
        liveWidget("p", 1, 1, 0);
        HubStore s = store();
        s.refresh("launch");
        assertTrue(s.recordTile("b.p", json("{\"value\":2}"), null));
        assertEquals("2", s.widget("b.p").fields.get("value").getAsString());
        assertEquals(T0, s.widget("b.p").checkedAt);
        clock.advance(30_000);
        assertFalse(s.recordTile("b.p", json("{\"value\":3}"), null));
        clock.advance(31_000);
        assertTrue(s.recordTile("b.p", json("{\"value\":3}"), clock.wallMs() + 99_999)); // a future time is now
        assertEquals(clock.wallMs(), s.widget("b.p").checkedAt);
        assertEquals(0, s.liveState("b.p").lastAttempt); // not a run
        s.recordRun("b.p", HubLive.Outcome.needsPerson(Arrays.asList("login"), null));
        clock.advance(61_000);
        assertFalse(s.recordTile("b.p", json("{\"value\":4}"), null));
        assertEquals("3", s.widget("b.p").fields.get("value").getAsString());
    }
}
