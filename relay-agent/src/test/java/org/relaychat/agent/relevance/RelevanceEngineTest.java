package org.relaychat.agent.relevance;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** The engine (relevance design §4): inputs, the cache, the one timer, dependency order, groups, the person, the Hub provider. */
public class RelevanceEngineTest {
    /** 2026-12-05 09:00 in Moscow, a Saturday. */
    static final long T0 = 1_796_450_400_000L;
    static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;

    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);
    final Map<String, JsonObject> data = new HashMap<String, JsonObject>();
    final Map<String, Map<String, Long>> updated = new HashMap<String, Map<String, Long>>();
    final List<Long> scheduled = new ArrayList<Long>();
    int cancels;
    final List<String> changes = new ArrayList<String>();
    RelevanceStore store;
    RelevancePerson person;

    RelevanceEngine engine() {
        store = new RelevanceStore(files, "acc", "phone", clock);
        person = new RelevancePerson(files, "acc", clock, TimeZone.getTimeZone("Europe/Moscow"));
        RelevanceEngine e = new RelevanceEngine(store, person, new RelevanceEngine.Inputs() {
            @Override
            public JsonObject data(String app) {
                return data.get(app);
            }

            @Override
            public Map<String, Long> dataUpdated(String app) {
                return updated.get(app);
            }
        }, clock, files, "acc");
        e.setZone(TimeZone.getTimeZone("Europe/Moscow"));
        e.setScheduler(new RelevanceEngine.Scheduler() {
            @Override
            public void schedule(long atWallMs) {
                scheduled.add(atWallMs);
            }

            @Override
            public void cancel() {
                cancels++;
            }
        });
        e.setListener(new RelevanceEngine.Listener() {
            @Override
            public void changed(String surface, Set<String> targets) {
                changes.add(surface + ":" + targets);
            }
        });
        return e;
    }

    static RelevanceSpec.Lock lock(String json) {
        return RelevanceSpec.Lock.parse(Util.utf8(json));
    }

    /** A water widget: hidden for 90 minutes after "drank", else shown at 70. */
    static final String WATER = "{\"v\":1,\"widgets\":{\"water\":{\"rules\":["
            + "{\"id\":\"just_drank\",\"when\":[\"<\",[\"since\",\"drank\"],5400000],\"do\":\"hide\",\"reason\":[\"Just had one\"]}],"
            + "\"otherwise\":{\"id\":\"otherwise\",\"do\":\"show\",\"priority\":70,\"reason\":[\"Time for water\"]}}}}";

    static RelevanceEngine.Target water() {
        return RelevanceEngine.Target.widget("coach", "water", "coach", "Water", "s");
    }

    @Test
    public void noSpecIsShownAndALockThatCannotRunFailsOpen() {
        RelevanceEngine e = engine();
        assertEquals("none", e.verdict(water(), "apps").by);
        e.setLock("coach", lock("{\"v\":2,\"widgets\":{\"water\":{\"rules\":[]}}}"));
        Relex.Verdict v = e.verdict(water(), "apps");
        assertTrue(v.show);
        assertEquals("error", v.by);
        e.setLock("coach", lock("{\"widgets\":{\"water\":{\"v\":1,\"rules\":[{\"id\":\"a\",\"when\":\"since('x') < 2d\",\"do\":\"hide\"}]}}}"));
        assertEquals("error", e.verdict(water(), "apps").by);
        assertTrue(e.verdict(water(), "apps").error.startsWith("source"));
        e.setLock("coach", RelevanceSpec.Lock.parse(Util.utf8("garbage")));
        assertEquals("error", e.verdict(water(), "apps").by);
        assertTrue(e.errors().toString(), e.errors().get(0).startsWith("app:coach: corrupt"));
    }

    @Test
    public void verdictsAreCachedUntilTheirInputsOrTheirUntilChange() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        List<RelevanceEngine.Target> ts = Arrays.asList(water());
        Relex.Verdict first = e.evaluate(ts, "hub").get(water().key);
        assertTrue(first.show);
        assertNull(first.until);
        assertSame(first, e.evaluate(ts, "hub").get(water().key)); // cached
        store.append("coach", "drank", null, null); // a local event: the watched target is evaluated again at once
        Relex.Verdict drank = e.evaluate(ts, "hub").get(water().key);
        assertFalse(drank.show);
        assertEquals(Long.valueOf(T0 + 90 * MIN + 1), drank.until);
        assertEquals(1, changes.size());
        assertTrue(changes.get(0), changes.get(0).contains(water().key));
        clock.advance(90 * MIN + 1);
        assertTrue(e.evaluate(ts, "hub").get(water().key).show); // the until passed
    }

    @Test
    public void oneTimerAtTheEarliestUntilFlooredAtAMinuteForegroundOnly() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        store.append("coach", "drank", null, null, T0 - 90 * MIN + 30_000); // flips in 30 s
        e.evaluate(Arrays.asList(water()), "apps");
        assertTrue(scheduled.isEmpty()); // background: no timer
        e.setForeground(true);
        assertEquals(Long.valueOf(T0 + RelevanceEngine.MIN_RECHECK_MS), e.scheduledAt()); // floored at 60 s
        clock.advance(RelevanceEngine.MIN_RECHECK_MS);
        changes.clear();
        e.tick();
        assertTrue(changes.toString(), changes.toString().contains(water().key)); // shown again: reported
        assertNull(e.scheduledAt()); // nothing left to wait for
        e.setForeground(false);
        assertNull(e.scheduledAt());
    }

    @Test
    public void dataChangesReachTheRules() {
        RelevanceEngine e = engine();
        e.setLock("rain", lock("{\"v\":1,\"widgets\":{\"umbrella\":{\"rules\":[{\"id\":\"rain\",\"when\":[\">=\",[\"get\",[\"get\",[\"var\",\"data\"],"
                + "\"weather\"],\"rain_3h\"],0.6],\"do\":\"show\",\"priority\":84}],\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\"}}}}"));
        RelevanceEngine.Target t = RelevanceEngine.Target.widget("rain", "umbrella", "vitalik", "Umbrella", "s");
        assertFalse(e.evaluate(Arrays.asList(t), "hub").get(t.key).show);
        data.put("rain", JsonParser.parseString("{\"weather\":{\"rain_3h\":0.8}}").getAsJsonObject());
        e.dataChanged("rain");
        Relex.Verdict v = e.evaluate(Arrays.asList(t), "hub").get(t.key);
        assertTrue(v.show);
        assertEquals(84, v.priority);
    }

    @Test
    public void visibleReadsOtherWidgetsInDependencyOrderAndGroupsPickAWinner() {
        RelevanceEngine e = engine();
        // b shows only while a is hidden; a hides while state.on; steps 1 and 2 share a group (pick first, max 1).
        e.setLock("w", lock("{\"v\":1,\"widgets\":{"
                + "\"b\":{\"rules\":[{\"id\":\"instead\",\"when\":[\"!\",[\"visible\",\"a\"]],\"do\":\"show\",\"priority\":75}],\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\"}},"
                + "\"a\":{\"rules\":[{\"id\":\"off\",\"when\":[\"==\",[\"get\",[\"var\",\"state\"],\"on\"],true],\"do\":\"hide\"}]},"
                + "\"s1\":{\"rules\":[],\"group\":{\"id\":\"setup\",\"pick\":\"first\",\"max\":1,\"order\":1}},"
                + "\"s2\":{\"rules\":[],\"group\":{\"id\":\"setup\",\"pick\":\"first\",\"max\":1,\"order\":2}}}}"));
        List<RelevanceEngine.Target> ts = new ArrayList<RelevanceEngine.Target>();
        for (String w : new String[]{"b", "a", "s1", "s2"}) ts.add(RelevanceEngine.Target.widget("w", w, "bot", w.toUpperCase(), "s"));
        Map<String, Relex.Verdict> vs = e.evaluate(ts, "apps");
        assertFalse(vs.get("widget:w/b").show); // a is visible
        assertTrue(vs.get("widget:w/s1").show);
        assertFalse(vs.get("widget:w/s2").show);
        assertEquals("After: S1", vs.get("widget:w/s2").reason);
        store.putState("w", "on", new com.google.gson.JsonPrimitive(true));
        vs = e.evaluate(ts, "apps");
        assertFalse(vs.get("widget:w/a").show);
        assertTrue(vs.get("widget:w/b").show); // evaluated after a, although listed first
        // A pin beats the group.
        person.pin("apps", "widget:w/s2");
        assertTrue(e.evaluate(ts, "apps").get("widget:w/s2").show);
    }

    @Test
    public void snoozeLogsAnEventHidesUntilItsEndAndEndSnoozeBringsItBack() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        e.snooze(water(), T0 + 2 * HOUR);
        Relex.Verdict v = e.verdict(water(), "apps");
        assertFalse(v.show);
        assertEquals("snooze", v.by);
        assertEquals("You asked to be reminded later", v.reason);
        assertEquals(Long.valueOf(T0 + 2 * HOUR), v.until);
        assertEquals("snooze", Util.str(store.eventList("coach").get(0), "type")); // synced through the log too
        assertTrue(person.dirty());
        e.endSnooze(water());
        assertTrue(e.verdict(water(), "apps").show);
        // A Hub widget without an app: the person's synced record alone.
        RelevanceEngine.Target hubT = RelevanceEngine.Target.hub("vitalik", "notes", "Notes", "s");
        e.snooze(hubT, T0 + HOUR);
        assertEquals("snooze", e.verdict(hubT, "hub").by);
    }

    @Test
    public void showNowBringsARuleHiddenTileBackUntilMidnight() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        store.append("coach", "drank", null, null);
        assertFalse(e.verdict(water(), "apps").show);
        person.showNow(water().key);
        Relex.Verdict v = e.verdict(water(), "apps");
        assertTrue(v.show);
        assertEquals("show_now", v.by);
        assertEquals(Long.valueOf(T0 + 90 * MIN + 1), v.until); // the rule's own end comes first
    }

    @Test
    public void showLessScalesThePriority() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        person.showLess(water().key);
        Relex.Verdict v = e.verdict(water(), "apps");
        assertEquals(42, v.priority); // 70 × 0.6
        assertEquals(1, v.less);
    }

    @Test
    public void taskLifecycleEventsDriveTask() {
        RelevanceEngine e = engine();
        e.setLock("coffee", lock("{\"v\":1,\"widgets\":{\"buy\":{\"lets\":{\"o\":[\"task\",\"buy-beans\"]},\"rules\":["
                + "{\"id\":\"confirm\",\"when\":[\"==\",[\"get\",[\"var\",\"o\"],\"state\"],\"needs_you\"],\"priority\":95,\"reason\":[\"Waiting for your OK\"]},"
                + "{\"id\":\"ordering\",\"when\":[\"==\",[\"get\",[\"var\",\"o\"],\"state\"],\"running\"],\"priority\":80}]}}}"));
        RelevanceEngine.Target buy = RelevanceEngine.Target.widget("coffee", "buy", "barista", "Buy", "s");
        assertNull(e.taskEvent("coffee", "buy-beans", "exploded", null));
        e.taskEvent("coffee", "buy-beans", "started", null);
        Relex.Verdict v = e.verdict(buy, "apps");
        assertEquals("ordering", v.rule);
        assertEquals(Long.valueOf(T0 + 30 * MIN + 1), v.until); // liveness: stale after 30 minutes without an event
        e.taskEvent("coffee", "buy-beans", "needs_you", null);
        assertEquals("confirm", e.verdict(buy, "apps").rule);
    }

    @Test
    public void aLockCarriesHashedEntriesAndAnOpaqueHubHintIsNoSpec() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock("{\"v\":1,\"ir\":1,\"compiler\":\"relex-py/1.0.0\",\"source_sha256\":\"ab\",\"widgets\":{\"water\":"
                + "{\"hash\":\"0123456789abcdef\",\"spec\":{\"v\":1,\"rules\":[{\"id\":\"never\",\"when\":false}],"
                + "\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\",\"reason\":[\"Nope\"]}}}}}"));
        assertEquals("Nope", e.verdict(water(), "apps").reason);
        e.setHubWidget("vitalik", "old", JsonParser.parseString("{\"hint\":\"morning\"}"), null, T0);
        assertEquals("none", e.judgeHub("vitalik", "old", "Old", "s").verdict.by);
        assertTrue(e.errors().isEmpty());
    }

    @Test
    public void theHubProviderAnswersVisibleScoreRecheckAndReason() {
        RelevanceEngine e = engine();
        RelevanceEngine.HubAnswer none = e.judgeHub("vitalik", "notes", "Notes", "s");
        assertTrue(none.visible);
        assertNull(none.score);
        e.setHubWidget("vitalik", "meeting", JsonParser.parseString("{\"v\":1,\"rules\":[{\"id\":\"soon\",\"when\":[\"between\",[\"var\",\"now\"],"
                + "[\"-\",[\"get\",[\"var\",\"data\"],\"start\"],1800000],[\"get\",[\"var\",\"data\"],\"start\"]],\"priority\":74,\"reason\":[{\"ir\":[\"get\",[\"var\",\"data\"],\"title\"]}]}],"
                + "\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\"}}"),
                JsonParser.parseString("{\"start\":" + (T0 + HOUR) + ",\"title\":\"Design review\"}"), T0);
        RelevanceEngine.HubAnswer before = e.judgeHub("vitalik", "meeting", "Meeting", "s");
        assertFalse(before.visible);
        assertEquals(Long.valueOf(T0 + 30 * MIN + 1), before.recheckAt); // the first whole ms after the crossing
        clock.advance(31 * MIN);
        RelevanceEngine.HubAnswer soon = e.judgeHub("vitalik", "meeting", "Meeting", "s");
        assertTrue(soon.visible);
        assertEquals(Double.valueOf(74), soon.score);
        assertEquals("Design review", soon.reason);
    }

    @Test
    public void theHubsWidgetRelevanceHookIsBackedByTheEngine() {
        RelevanceEngine e = engine();
        RelevanceHubProvider provider = new RelevanceHubProvider(e);
        org.relaychat.agent.hub.HubWidget plain = org.relaychat.agent.hub.HubWidget.fromJson(JsonParser.parseString(
                "{\"id\":\"w1\",\"bot\":\"vitalik\",\"slug\":\"notes\",\"title\":\"Notes\",\"relevance\":{\"hint\":1}}").getAsJsonObject());
        org.relaychat.agent.hub.WidgetRelevance.Verdict v = provider.judge(plain, T0);
        assertTrue(v.visible);
        assertNull(v.score);
        org.relaychat.agent.hub.HubWidget rain = org.relaychat.agent.hub.HubWidget.fromJson(JsonParser.parseString(
                "{\"id\":\"w2\",\"bot\":\"vitalik\",\"slug\":\"rain\",\"title\":\"Rain\",\"updated_at\":" + T0 + ","
                        + "\"data\":{\"p\":0.2},\"relevance\":{\"v\":1,\"rules\":[{\"id\":\"wet\",\"when\":[\">=\",[\"get\",[\"var\",\"data\"],\"p\"],0.6],"
                        + "\"priority\":84,\"reason\":[\"Rain soon\"]}],\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\",\"reason\":[\"Dry\"]}}}").getAsJsonObject());
        assertFalse(provider.judge(rain, T0).visible);
        assertEquals("Dry", provider.judge(rain, T0).reason);
        org.relaychat.agent.hub.HubWidget wet = rain.withData(JsonParser.parseString("{\"p\":0.9}"), null, 2, 0, T0 + 1);
        org.relaychat.agent.hub.WidgetRelevance.Verdict w = provider.judge(wet, T0);
        assertTrue(w.visible);
        assertEquals(Double.valueOf(84), w.score);
        assertEquals("hub:vitalik.rain", RelevanceHubProvider.target(wet));
        // The person's snooze of the Hub target applies.
        person.snooze(RelevanceHubProvider.target(wet), T0 + HOUR);
        assertFalse(provider.judge(wet, T0).visible);
        assertEquals(Long.valueOf(T0 + HOUR), provider.judge(wet, T0).recheckAt);
        assertTrue(changes.isEmpty()); // judging notifies no one
    }

    @Test
    public void scenesSeeEachWidgetsDataAndComposeTheBotsWidgets() {
        RelevanceEngine e = engine();
        e.setHubWidget("vitalik", "boarding", null, JsonParser.parseString("{\"dep\":" + (T0 + 5 * HOUR) + "}"), T0);
        e.setHubWidget("vitalik", "weather", null, JsonParser.parseString("{}"), T0);
        e.setScenes("vitalik", JsonParser.parseString("{\"v\":1,\"scenes\":[{\"id\":\"travel\",\"name\":\"Travel day\","
                + "\"when\":[\"<\",[\"var\",\"now\"],[\"get\",[\"get\",[\"var\",\"data\"],\"boarding\"],\"dep\"]],\"priority\":88,"
                + "\"slots\":[{\"widget\":\"boarding\",\"size\":\"l\"}]}],\"otherwise\":{\"slots\":\"all\"}}"));
        Map<String, RelevanceCompose.ActiveScene> active = e.activeScenes();
        RelevanceCompose.ActiveScene travel = active.get("vitalik");
        assertNotNull(travel);
        assertEquals("Travel day", travel.name);
        assertEquals(Long.valueOf(T0 + 5 * HOUR + 1), travel.until);
        List<RelevanceCompose.HubItem> items = Arrays.asList(
                RelevanceCompose.HubItem.of("boarding", "vitalik", Arrays.asList("m", "l"), "m"),
                RelevanceCompose.HubItem.of("weather", "vitalik", Arrays.asList("s"), "s"));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = RelevanceCompose.CAPACITY_TABLET;
        o.scenes = active;
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, new HashMap<String, Relex.Verdict>(), o);
        assertEquals("[boarding:l(88)]", r.tiles.toString());
        assertEquals("Not part of Travel day", r.hidden.get(0).reason);
        clock.advance(5 * HOUR + 1);
        assertTrue(e.activeScenes().isEmpty()); // otherwise: all
    }

    @Test
    public void theMirrorGivesTheFirstFrameAndTheReportCarriesVerdictsPinsAndCounters() {
        RelevanceEngine e = engine();
        e.setLock("coach", lock(WATER));
        store.append("coach", "drank", null, null);
        e.evaluate(Arrays.asList(water()), "apps");
        person.pin("hub", "hub:notes");
        store.recordSeen("coach", "water");
        RelevanceEngine again = engine(); // a restart
        Relex.Verdict first = again.lastVerdicts("apps").get(water().key);
        assertFalse(first.show);
        assertEquals("just_drank", first.rule);
        JsonObject report = e.deviceReport("Pixel");
        JsonObject device = report.getAsJsonObject("device");
        assertEquals("phone", device.get("id").getAsString());
        assertEquals("Pixel", device.get("name").getAsString());
        assertEquals("android", device.get("platform").getAsString());
        assertEquals("Europe/Moscow", device.get("tz").getAsString());
        assertEquals(1, report.getAsJsonObject("engine").get("ir").getAsInt());
        JsonObject v = report.getAsJsonObject("verdicts").getAsJsonObject(water().key);
        assertFalse(v.get("show").getAsBoolean());
        assertEquals("just_drank", v.get("rule").getAsString());
        assertEquals("hub:notes", report.getAsJsonArray("pins").get(0).getAsString());
        assertEquals(1, report.getAsJsonObject("counters").getAsJsonObject(water().key).getAsJsonObject("days")
                .getAsJsonObject("2026-12-05").get("seen").getAsInt());
    }

    /** The owner's rain card (report 2026-12-21, rc-3): the exact spec, data and live fields the agent posted. */
    static final String RAIN_SPEC = "{\"v\":1,\"track\":{},\"lets\":{},\"rules\":[{\"id\":\"now\",\"when\":[\"==\",[\"get\",[\"var\",\"data\"],\"now\"],1],"
            + "\"do\":\"show\",\"priority\":88,\"size\":\"m\",\"reason\":[\"Дождь идет сейчас\"]}],"
            + "\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\",\"reason\":[\"Дождь не идет\"]},\"group\":null}";

    static String rainFields(int now) {
        return "{\"soon\":0,\"wet\":" + now + ",\"now\":" + now + ",\"title\":\"Дождь · 16:56\",\"value\":\"" + (now == 1 ? "идёт" : "нет")
                + "\",\"caption\":\"Минск\",\"tone\":\"neutral\"}";
    }

    @Test
    public void theRainCardHidesWithoutRainAndShowsWithIt() {
        RelevanceEngine e = engine();
        RelevanceEngine.Target rain = RelevanceEngine.Target.hub("vitalik", "rain", "Дождь", "s");
        List<RelevanceEngine.Target> ts = Arrays.asList(rain);
        e.setHubWidget("vitalik", "rain", JsonParser.parseString(RAIN_SPEC), JsonParser.parseString(rainFields(0)), T0);
        Relex.Verdict dry = e.evaluate(ts, "hub").get(rain.key);
        assertFalse(dry.show);
        assertEquals("rule", dry.by);
        assertEquals("otherwise", dry.rule);
        assertEquals("Дождь не идет", dry.reason);
        // The live source's next value (same updatedAt, as a device's own check can be): the data itself counts.
        e.setHubWidget("vitalik", "rain", JsonParser.parseString(RAIN_SPEC), JsonParser.parseString(rainFields(1)), T0);
        Relex.Verdict wet = e.evaluate(ts, "hub").get(rain.key);
        assertTrue(wet.show);
        assertEquals("now", wet.rule);
        assertEquals(88, wet.priority);
        assertEquals("m", wet.size);
        e.setHubWidget("vitalik", "rain", JsonParser.parseString(RAIN_SPEC), JsonParser.parseString(rainFields(0)), T0);
        assertFalse(e.evaluate(ts, "hub").get(rain.key).show);
        // A source whose output lacks "now": null == 1 is false, hidden (data never fails open).
        e.setHubWidget("vitalik", "rain", JsonParser.parseString(RAIN_SPEC), JsonParser.parseString("{\"title\":\"Дождь\"}"), T0);
        assertFalse(e.evaluate(ts, "hub").get(rain.key).show);
    }
}
