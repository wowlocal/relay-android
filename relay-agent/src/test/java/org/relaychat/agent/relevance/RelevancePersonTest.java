package org.relaychat.agent.relevance;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The person's choices (relevance design §2.4 rows 2–4, §4.7, §5): pins per device, Show Now, synced snoozes and Show Less. */
public class RelevancePersonTest {
    /** 2026-12-05 09:00 in Moscow (UTC+3). */
    static final long T0 = 1_796_450_400_000L;
    static final TimeZone MSK = TimeZone.getTimeZone("Europe/Moscow");
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);

    RelevancePerson person() {
        return new RelevancePerson(files, "acc", clock, MSK);
    }

    @Test
    public void pinsArePerSurfaceOrderedAndSurviveARestart() {
        RelevancePerson p = person();
        p.pin("hub", "hub:weather");
        p.pin("hub", "hub:notes");
        p.pin("hub", "hub:coffee", 0); // Move to Top
        p.pin("apps", "widget:coffee/buy");
        assertEquals(Arrays.asList("hub:coffee", "hub:weather", "hub:notes"), p.pins("hub"));
        assertTrue(p.pinned("apps", "widget:coffee/buy"));
        assertFalse(p.pinned("hub", "widget:coffee/buy"));
        p.pin("hub", "hub:notes", 1); // drag within Pinned
        assertEquals(Arrays.asList("hub:coffee", "hub:notes", "hub:weather"), person().pins("hub"));
        p.unpin("hub", "hub:coffee");
        assertEquals(Arrays.asList("hub:notes", "hub:weather"), person().pins("hub"));
    }

    @Test
    public void aPinSurvivesTheBotsNewLayoutRevision() {
        // Pins live apart from the bot's layout: a revision that lists the pinned tile under hidden leaves it shown.
        RelevancePerson p = person();
        p.pin("apps", "widget:coffee/buy");
        List<RelevanceCompose.AppsItem> revision = Arrays.asList(
                new RelevanceCompose.AppsItem("widget:coffee/buy", "s", Arrays.asList("s", "m"), null, p.pinned("apps", "widget:coffee/buy"), true, false),
                new RelevanceCompose.AppsItem("widget:coffee/other", "s", Arrays.asList("s"), null, false, true, false));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(revision, Collections.<String, Relex.Verdict>emptyMap(), 2, true);
        assertEquals(Collections.singletonList("widget:coffee/buy"), r.keys());
        assertTrue(r.tiles.get(0).pinned);
    }

    @Test
    public void showNowLastsUntilLocalMidnightOnThisDevice() {
        RelevancePerson p = person();
        p.showNow("widget:coffee/buy");
        long midnight = 1_796_504_400_000L; // 2026-12-06 00:00 +03:00
        assertEquals(Long.valueOf(midnight), p.shownNowUntil("widget:coffee/buy", T0));
        assertEquals(Long.valueOf(midnight), person().shownNowUntil("widget:coffee/buy", T0));
        assertNull(p.shownNowUntil("widget:coffee/buy", midnight));
        assertFalse(p.syncPayload().toString().contains("coffee")); // per device, never synced
    }

    @Test
    public void snoozesEndAndAreSynced() {
        RelevancePerson p = person();
        assertFalse(p.dirty());
        p.snooze("hub:weather", T0 + 3_600_000);
        assertEquals(Long.valueOf(T0 + 3_600_000), p.snoozedUntil("hub:weather", T0));
        assertNull(p.snoozedUntil("hub:weather", T0 + 3_600_000));
        assertTrue(p.dirty());
        JsonObject sent = p.syncPayload();
        JsonObject w = sent.getAsJsonObject("targets").getAsJsonObject("hub:weather");
        assertEquals(T0 + 3_600_000, w.get("snoozed_until").getAsLong());
        assertEquals(T0, w.get("t").getAsLong());
        p.endSnooze("hub:weather");
        assertNull(p.snoozedUntil("hub:weather", T0));
        assertTrue(p.syncPayload().getAsJsonObject("targets").getAsJsonObject("hub:weather").get("snoozed_until").isJsonNull());
        p.synced(sent); // what was sent is no longer current: still dirty
        assertTrue(p.dirty());
        p.synced(p.syncPayload());
        assertFalse(p.dirty());
        assertFalse(person().dirty());
    }

    @Test
    public void tomorrowMorningIsTheNextLocal0800() {
        RelevancePerson p = person();
        assertEquals(1_796_533_200_000L, p.tomorrowMorning(T0)); // Sat 09:00 → Sun 08:00
        assertEquals(1_796_446_800_000L + 86_400_000L, p.tomorrowMorning(1_796_446_800_000L - 1)); // 07:59:59.999 → next day
        assertEquals(1_796_446_800_000L, p.tomorrowMorning(1_796_436_000_000L)); // 05:00 → today 08:00
    }

    @Test
    public void showLessHasThreeLevels() {
        RelevancePerson p = person();
        assertEquals(1, p.showLess("widget:a/b"));
        assertEquals(2, p.showLess("widget:a/b"));
        assertEquals(3, p.showLess("widget:a/b"));
        assertEquals(3, p.showLess("widget:a/b"));
        assertEquals(3, person().lessLevel("widget:a/b"));
        p.resetLess("widget:a/b");
        assertEquals(0, p.lessLevel("widget:a/b"));
    }

    @Test
    public void mergeKeepsTheLaterWritePerTarget() {
        RelevancePerson p = person();
        p.snooze("hub:a", T0 + 1000);           // t = T0
        clock.advance(10);
        p.showLess("hub:b");                    // t = T0 + 10
        final List<String> told = new ArrayList<String>();
        p.setListener(new RelevancePerson.Listener() {
            @Override
            public void changed(String target) {
                told.add(target);
            }
        });
        JsonObject server = JsonParser.parseString("{\"rev\":4,\"targets\":{\"hub:a\":{\"snoozed_until\":" + (T0 + 9999) + ",\"t\":" + (T0 - 1) + "},"
                + "\"hub:c\":{\"snoozed_until\":" + (T0 + 5000) + ",\"t\":" + (T0 + 1) + ",\"device\":\"ipad\"},"
                + "\"hub:b\":{\"show_less\":3,\"t\":" + (T0 + 20) + "}}}").getAsJsonObject();
        p.merge(server);
        assertEquals(Long.valueOf(T0 + 1000), p.snoozedUntil("hub:a", T0)); // the server's is older
        assertEquals(Long.valueOf(T0 + 5000), p.snoozedUntil("hub:c", T0)); // another device's snooze arrives
        assertEquals(3, p.lessLevel("hub:b"));                               // a later Show Less from elsewhere
        assertEquals(Arrays.asList("hub:c", "hub:b"), told);
        // A 0 from an older plugin reads as no snooze.
        p.merge(JsonParser.parseString("{\"targets\":{\"hub:c\":{\"snoozed_until\":0,\"t\":" + (T0 + 25) + "}}}").getAsJsonObject());
        assertNull(p.snoozedUntil("hub:c", T0));
        p.merge(JsonParser.parseString("{\"targets\":{\"hub:c\":{\"snoozed_until\":" + (T0 + 5000) + ",\"t\":" + (T0 + 26) + "}}}").getAsJsonObject());
        // A null snooze from a later write ends it here too.
        p.merge(JsonParser.parseString("{\"targets\":{\"hub:c\":{\"snoozed_until\":null,\"t\":" + (T0 + 30) + "}}}").getAsJsonObject());
        assertNull(p.snoozedUntil("hub:c", T0));
    }

    @Test
    public void twoWritesInOneMillisecondStillOrder() {
        RelevancePerson p = person();
        p.snooze("hub:a", T0 + 1000);
        p.endSnooze("hub:a");
        long t1 = p.syncPayload().getAsJsonObject("targets").getAsJsonObject("hub:a").get("t").getAsLong();
        assertEquals(T0 + 1, t1);
        assertNull(p.snoozedUntil("hub:a", T0));
    }

    @Test
    public void aCorruptFileReadsAsNoChoices() {
        files.write("relay-apps/acc/relevance-person.json", Util.utf8("{\"pins\": 7, \"snoozes\": [1]"));
        RelevancePerson p = person();
        assertTrue(p.pins("hub").isEmpty());
        assertNull(p.snoozedUntil("x", T0));
    }
}
