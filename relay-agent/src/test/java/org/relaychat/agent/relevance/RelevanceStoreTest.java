package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The store (relevance design §3.6, §4.6, §4.7, §7.4 "Unit"): the ring, merge by id, clamped clocks, outbox replay, last-write-wins state, counters. */
public class RelevanceStoreTest {
    static final long T0 = 1_796_450_400_000L;
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);

    RelevanceStore store() {
        return new RelevanceStore(files, "acc", "phone", clock);
    }

    static JsonObject obj(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    static JsonObject event(String id, long t, String type) {
        JsonObject e = new JsonObject();
        e.addProperty("id", id);
        e.addProperty("t", t);
        e.addProperty("type", type);
        return e;
    }

    static List<String> types(List<JsonObject> events) {
        List<String> out = new ArrayList<String>();
        for (JsonObject e : events) out.add(Util.str(e, "type"));
        return out;
    }

    @Test
    public void appendGoesIntoTheLogAndTheOutboxOrderedByTimeThenId() {
        RelevanceStore s = store();
        s.append("coffee", "b", null, null, T0 + 2);
        s.append("coffee", "a", null, null, T0 + 1);
        JsonObject far = s.append("coffee", "future", "buy", null, T0 + 3_600_000);
        assertEquals(T0 + RelevanceStore.FUTURE_SLACK_MS, far.get("t").getAsLong()); // a wrong clock is clamped
        assertEquals("buy", Util.str(far, "widget"));
        assertEquals("phone", Util.str(far, "device"));
        assertEquals(Arrays.asList("a", "b", "future"), types(s.eventList("coffee")));
        assertEquals(3, s.outbox().size());
        assertEquals("event", Util.str(s.outbox().get(0), "kind"));
        // The evaluator's view is plain values in the same order.
        List<Object> plain = s.events("coffee");
        assertEquals("a", ((Map<?, ?>) plain.get(0)).get("type"));
    }

    @Test
    public void propsOver256BytesAndEmptyTypesAreRefused() {
        RelevanceStore s = store();
        JsonObject big = new JsonObject();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append('x');
        big.addProperty("p", sb.toString());
        assertNull(s.append("coffee", "x", null, big));
        assertNull(s.append("coffee", "", null, null));
        assertTrue(s.eventList("coffee").isEmpty());
        assertTrue(s.outbox().isEmpty());
    }

    @Test
    public void mergeIsAUnionByIdAndTheServersCopyWins() {
        RelevanceStore s = store();
        JsonObject local = s.append("coffee", "brewed", null, null, T0);
        String id = Util.str(local, "id");
        JsonArray server = new JsonArray();
        JsonObject clamped = event(id, T0 - 10, "brewed");
        server.add(clamped);
        server.add(event("ipad-1", T0 - 5, "buy-beans.done"));
        server.add(event("ipad-1", T0 - 5, "buy-beans.done")); // a duplicate in the same page
        server.add(obj("{\"id\":\"bad\",\"type\":\"x\"}")); // no time: ignored
        assertEquals(2, s.mergeEvents("coffee", server, 7));
        assertEquals(7, s.eventsSeq("coffee"));
        List<JsonObject> log = s.eventList("coffee");
        assertEquals(2, log.size());
        assertEquals(T0 - 10, log.get(0).get("t").getAsLong());
        assertEquals(0, s.mergeEvents("coffee", server, 7)); // idempotent
        assertEquals(7, s.eventsSeq("coffee"));
    }

    @Test
    public void theRingKeeps500EventsAnd90Days() {
        RelevanceStore s = store();
        JsonArray server = new JsonArray();
        server.add(event("old", T0 - RelevanceStore.MAX_AGE_MS - 1, "ancient"));
        for (int i = 0; i < 505; i++) server.add(event(String.format("e%04d", i), T0 - 1000 + i, "x" + i));
        s.mergeEvents("app", server, 1);
        List<JsonObject> log = s.eventList("app");
        assertEquals(RelevanceStore.MAX_EVENTS, log.size());
        assertEquals("x5", Util.str(log.get(0), "type")); // the six oldest (and the ancient one) went
        assertEquals("x504", Util.str(log.get(log.size() - 1), "type"));
    }

    @Test
    public void stateIsLastWriteWinsPerKeyByTimeThenDevice() {
        RelevanceStore s = store();
        assertNull(s.putState("w", "workout", obj("{\"active\":true}")));
        assertEquals(Boolean.TRUE, ((Map<?, ?>) s.state("w").get("workout")).get("active"));
        // An older write from another device loses; a newer one wins.
        s.mergeState("w", obj("{\"workout\":{\"value\":{\"active\":false},\"t\":" + (T0 - 1) + ",\"device\":\"ipad\"}}"));
        assertEquals(Boolean.TRUE, ((Map<?, ?>) s.state("w").get("workout")).get("active"));
        s.mergeState("w", obj("{\"workout\":{\"value\":{\"active\":false},\"t\":" + (T0 + 5) + ",\"device\":\"ipad\"}}"));
        assertEquals(Boolean.FALSE, ((Map<?, ?>) s.state("w").get("workout")).get("active"));
        // Same time: the device id orders them, so every device settles the same way.
        s.mergeState("w", obj("{\"n\":{\"value\":1,\"t\":100,\"device\":\"b\"}}"));
        s.mergeState("w", obj("{\"n\":{\"value\":2,\"t\":100,\"device\":\"a\"}}"));
        assertEquals(1.0, s.state("w").get("n"));
        s.mergeState("w", obj("{\"n\":{\"value\":3,\"t\":100,\"device\":\"c\"}}"));
        assertEquals(3.0, s.state("w").get("n"));
        // null deletes.
        assertNull(s.putState("w", "n", null));
        assertFalse(s.state("w").containsKey("n"));
    }

    @Test
    public void stateLimitsAre4KbPerKeyAnd32KbPerApp() {
        RelevanceStore s = store();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4100; i++) sb.append('x');
        assertEquals("too_large", s.putState("a", "k", new JsonPrimitive(sb.toString())));
        String three = sb.substring(0, 3000);
        for (int i = 0; i < 10; i++) assertNull(s.putState("a", "k" + i, new JsonPrimitive(three)));
        assertEquals("too_large", s.putState("a", "k10", new JsonPrimitive(three)));
        assertNull(s.putState("a", "k0", new JsonPrimitive("small"))); // replacing a key counts the new value only
    }

    @Test
    public void theOutboxKeepsOneWritePerStateKeyAcksAndReplaysAfterARestart() {
        RelevanceStore s = store();
        s.append("coffee", "brewed", null, null);
        s.putState("coffee", "k", new JsonPrimitive(1));
        s.putState("coffee", "k", new JsonPrimitive(2));
        List<JsonObject> out = s.outbox();
        assertEquals(2, out.size());
        assertEquals(2, out.get(1).get("value").getAsInt());
        // A new process reads the outbox back (replay).
        RelevanceStore again = store();
        assertEquals(2, again.outbox().size());
        again.ack(Arrays.asList(Util.str(out.get(0), "id")));
        assertEquals(1, again.outbox().size());
        assertEquals(1, store().outbox().size());
        // And the log and state came back too.
        assertEquals(1, store().eventList("coffee").size());
        assertEquals(2.0, store().state("coffee").get("k"));
    }

    @Test
    public void engagementIsLocalRawAndReportedAsDailyAggregatesByTargetAndLocalDate() {
        RelevanceStore s = store();
        s.setZone(TimeZone.getTimeZone("Europe/Moscow"));
        s.recordSeen("coffee", "buy");
        clock.advance(1000);
        s.recordSeen("coffee", "buy");
        clock.advance(1000);
        s.recordUsed("coffee", "buy", "tap");
        s.recordUsed("coffee", null, "open");
        List<String> kinds = new ArrayList<String>();
        for (Object e : s.events("coffee")) kinds.add((String) ((Map<?, ?>) e).get("type"));
        assertEquals(Arrays.asList("shown", "shown", "tap", "open"), kinds);
        assertTrue(s.eventList("coffee").isEmpty()); // never in the synced log
        assertTrue(s.outbox().isEmpty());
        JsonObject report = s.countersReport();
        JsonObject c = report.getAsJsonObject("widget:coffee/buy");
        JsonObject day = c.getAsJsonObject("days").getAsJsonObject("2026-12-05");
        assertEquals(2, day.get("seen").getAsInt());
        assertEquals(1, day.get("used").getAsInt());
        assertEquals(T0 + 1000, c.get("last_seen").getAsLong());
        assertEquals(T0 + 2000, c.get("last_used").getAsLong());
        assertEquals(1, report.getAsJsonObject("app:coffee").getAsJsonObject("days").getAsJsonObject("2026-12-05").get("used").getAsInt());
        // Due once 15 minutes passed since the last report.
        assertTrue(s.countersDue());
        s.countersFlushed();
        assertFalse(s.countersDue());
        s.recordSeen("coffee", "buy");
        assertFalse(s.countersDue());
        clock.advance(RelevanceStore.COUNTERS_EVERY_MS);
        assertTrue(s.countersDue());
    }

    @Test
    public void otherDevicesCountersReadBackAsEventsAtEachDaysLastInstant() {
        RelevanceStore s = store();
        s.setZone(TimeZone.getTimeZone("Europe/Moscow"));
        long endOfDec4 = T0 - 9 * 3_600_000L - 1; // 2026-12-04 23:59:59.999 +03:00
        JsonArray devices = JsonParser.parseString("[{\"device\":\"ipad\",\"counters\":{\"widget:coffee/buy\":{\"days\":{"
                + "\"2026-12-04\":{\"seen\":2,\"used\":0},\"2026-12-05\":{\"seen\":1,\"used\":1}},\"last_seen\":" + (T0 - 5000)
                + ",\"last_used\":" + (T0 - 4000) + "},\"widget:other/x\":{\"days\":{\"2026-12-05\":{\"seen\":9}}}}},"
                + "{\"device\":\"phone\",\"counters\":{\"widget:coffee/buy\":{\"days\":{\"2026-12-05\":{\"seen\":99}}}}}]").getAsJsonArray();
        s.mergeCounters(devices);
        List<String> got = new ArrayList<String>();
        for (Object o : s.events("coffee")) {
            Map<?, ?> e = (Map<?, ?>) o;
            got.add(e.get("type") + "@" + ((Double) e.get("t")).longValue());
            assertEquals("buy", e.get("widget"));
        }
        assertEquals(Arrays.asList("shown@" + endOfDec4, "shown@" + endOfDec4, "shown@" + (T0 - 5000), "tap@" + (T0 - 4000)), got);
        // The evaluator counts them (own device's 99 ignored).
        Map<String, Object> ctx = RelevanceVectorsTest.plain("{\"now\":" + T0 + ",\"widget\":\"buy\"}");
        ctx.put("events", s.events("coffee"));
        assertEquals(3.0, Relex.evaluateExpression(RelevanceVectorsTest.plain("{\"x\":[\"seen_count\"]}").get("x"), ctx, null).value);
        // A device that left the list is dropped.
        s.mergeCounters(new JsonArray());
        assertTrue(s.events("coffee").isEmpty());
    }

    @Test
    public void aResetReplacesTheLocalLogButKeepsWhatWaitsInTheOutbox() {
        RelevanceStore s = store();
        JsonArray first = new JsonArray();
        first.add(event("a", T0 - 100, "old"));
        s.mergeEvents("app", first, 10);
        JsonObject mine = s.append("app", "mine", null, null);
        JsonArray whole = new JsonArray();
        whole.add(event("b", T0 - 50, "new"));
        s.mergeEvents("app", whole, 3, true);
        assertEquals(Arrays.asList("new", "mine"), types(s.eventList("app")));
        assertEquals(3, s.eventsSeq("app"));
        assertTrue(Util.str(mine, "id").startsWith("phone:"));
        assertTrue(Util.str(mine, "id").matches("[A-Za-z0-9_.:-]{1,80}"));
    }

    @Test
    public void theStateEtagIsKept() {
        RelevanceStore s = store();
        s.mergeState("w", obj("{\"k\":{\"value\":1,\"t\":5,\"device\":\"ipad\"}}"), "e1");
        assertEquals("e1", s.stateEtag("w"));
        assertEquals("e1", store().stateEtag("w"));
        assertEquals(1.0, store().state("w").get("k"));
    }

    @Test
    public void revisionsMoveOnEveryChangeAndNeverRepeatAfterAClear() {
        RelevanceStore s = store();
        final List<String> seen = new ArrayList<String>();
        s.setListener(new RelevanceStore.Listener() {
            @Override
            public void changed(String app, String kind) {
                seen.add(app + ":" + kind);
            }
        });
        long r0 = s.rev("a");
        s.append("a", "x", null, null);
        long r1 = s.rev("a");
        s.putState("a", "k", new JsonPrimitive(1));
        long r2 = s.rev("a");
        assertTrue(r1 > r0 && r2 > r1);
        s.clear("a");
        assertTrue(s.eventList("a").isEmpty());
        assertTrue(s.state("a").isEmpty());
        assertTrue(s.outbox().isEmpty());
        assertNotEquals(r0, s.rev("a"));
        assertNotEquals(r1, s.rev("a"));
        assertTrue(seen.contains("a:events") && seen.contains("a:state"));
    }

    @Test
    public void corruptFilesReadAsEmpty() {
        files.write("relay-apps/acc/coffee/relevance/events.json", Util.utf8("{not json"));
        files.write("relay-apps/acc/relevance-outbox.json", Util.utf8("[]"));
        RelevanceStore s = store();
        assertTrue(s.eventList("coffee").isEmpty());
        assertTrue(s.outbox().isEmpty());
        assertNotNull(s.append("coffee", "x", null, null));
    }
}
