package org.relaychat.agent.hub;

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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The account's Hub over the plugin (docs relay-nav-activity-hub.md §5; {@code server/hub.go}): feature gating, the
 * list, the {@code hub_changed} events (inline data, older data_rev, meta, post, remove, mute), the person's Remove and
 * Mute, the hint (rev / seenRev) and its bots, persistence.
 */
public class HubStoreTest {
    static final long T0 = 1_700_000_000_000L;

    final FakeHubPlugin plugin = new FakeHubPlugin();
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);
    int notified;

    HubStore store() {
        return new HubStore(plugin, files, "acc", clock, new HubStore.Listener() {
            @Override
            public void hubChanged() {
                notified++;
            }
        });
    }

    static JsonObject event(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    JsonObject statWidget(String bot, String slug, long createdAt, int value) {
        JsonObject v = FakeHubPlugin.view(bot, slug, slug, createdAt);
        v.addProperty("template", "stat");
        v.add("fields", JsonParser.parseString("{\"value\":" + value + "}"));
        v.add("data", JsonParser.parseString("{\"value\":" + value + "}"));
        return plugin.put(v);
    }

    // MARK: gating

    @Test
    public void configWithoutHubIsDisabled() {
        plugin.features = new ArrayList<String>(Arrays.asList("widget_snapshot"));
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        assertFalse(s.refresh("launch"));
        assertFalse(s.enabled());
        assertEquals(0, plugin.count("GET v1/hub"));
        assertFalse(s.hasVisible(T0));
        assertEquals(0, s.tiles(T0).size());
        // The config is asked once per store lifetime.
        assertFalse(s.refresh("foreground"));
        assertEquals(1, plugin.count("GET v2/config"));
        assertEquals("disabled", s.debugState().getAsJsonObject("lastRefresh").get("status").getAsString());
    }

    @Test
    public void configWithHubReadsTheList() {
        statWidget("b1", "a", 10, 1);
        statWidget("b2", "c", 20, 2);
        plugin.muted.add("b2");
        HubStore s = store();
        assertTrue(s.refresh("launch"));
        assertTrue(s.enabled());
        assertEquals(2, s.widgets().size());
        assertEquals(Arrays.asList("b2"), s.mutedBots());
        assertTrue(s.widget("b2.c").muted);
        assertFalse(s.widget("b1.a").muted);
        assertEquals(2, s.rev());
        assertEquals(1, notified);
        // Muted ones are in widgets() and not in the tiles.
        assertEquals(1, s.tiles(T0).size());
        assertEquals("b1.a", s.tiles(T0).get(0).widget.id);
        assertTrue(s.hasVisible(T0));
        // Again: one config, two lists; nothing changed: no notification.
        assertTrue(s.refresh("foreground"));
        assertEquals(1, plugin.count("GET v2/config"));
        assertEquals(2, plugin.count("GET v1/hub"));
        assertEquals(1, notified);
    }

    @Test
    public void hub404Disables() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        assertTrue(s.refresh("launch"));
        plugin.noHubRoute = true;
        assertFalse(s.refresh("foreground"));
        assertFalse(s.enabled());
        assertEquals(0, s.widgets().size());
        // After a 404 the config is asked again.
        plugin.noHubRoute = false;
        assertTrue(s.refresh("again"));
        assertEquals(2, plugin.count("GET v2/config"));
        assertTrue(s.enabled());
    }

    @Test
    public void config404IsAnOldServer() {
        plugin.features = null;
        HubStore s = store();
        assertFalse(s.refresh("launch"));
        assertFalse(s.enabled());
        assertFalse(s.refresh("launch"));
        assertEquals(2, plugin.count("GET v2/config"));
        assertEquals(0, plugin.count("GET v1/hub"));
    }

    @Test
    public void offlineKeepsTheLastState() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        assertTrue(s.refresh("launch"));
        plugin.offline = true;
        assertFalse(s.refresh("foreground"));
        assertTrue(s.enabled());
        assertEquals(1, s.widgets().size());
        assertEquals("offline", s.debugState().getAsJsonObject("lastRefresh").get("status").getAsString());
        // Offline before the config was ever read: nothing learned, nothing lost; asked again next time.
        HubStore fresh = store();
        assertFalse(fresh.refresh("launch"));
        assertTrue(fresh.enabled()); // the saved state
        assertEquals(1, fresh.widgets().size());
        plugin.offline = false;
        assertTrue(fresh.refresh("online"));
    }

    @Test
    public void theLastStateIsThereAtLaunch() {
        statWidget("b", "a", 1, 7);
        HubStore s = store();
        s.refresh("launch");
        HubStore next = store();
        assertTrue(next.enabled());
        assertEquals(1, next.widgets().size());
        assertEquals(7, next.widget("b.a").fields.get("value").getAsInt());
        assertEquals(1, next.rev());
        assertEquals(0, plugin.count("GET v2/config") - 1); // the constructor asks nothing
    }

    @Test
    public void aWidgetGoneFromTheListIsForgottenInTheLayout() {
        statWidget("b", "a", 1, 1);
        statWidget("b", "c", 2, 1);
        HubStore s = store();
        s.refresh("launch");
        s.tiles(T0);
        s.layout().moveToTop("b.a");
        s.layout().setSize("b.a", "m");
        plugin.widgets.remove("b.a");
        s.refresh("again");
        assertEquals(new ArrayList<String>(), s.layout().order());
        assertNull(s.layout().sizeOverride("b.a"));
    }

    // MARK: events

    @Test
    public void updateWithInlineDataIsApplied() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        int before = notified;
        assertFalse(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":5,"
                + "\"data_rev\":2,\"html_rev\":1,\"data\":{\"value\":42},\"fields\":{\"value\":42,\"unit\":\"%\"}}")));
        HubWidget w = s.widget("b.a");
        assertEquals(2, w.dataRev);
        assertEquals(42, w.data.getAsJsonObject().get("value").getAsInt());
        assertEquals("%", w.fields.get("unit").getAsString());
        assertEquals("42", HubTemplate.of(w).value);
        assertEquals(5, s.rev());
        assertEquals(before + 1, notified);
        // Persisted.
        assertEquals(42, store().widget("b.a").fields.get("value").getAsInt());
    }

    @Test
    public void anOlderDataRevIsIgnored() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":5,\"data_rev\":3,\"html_rev\":1,"
                + "\"data\":{\"value\":3},\"fields\":{\"value\":3}}"));
        int before = notified;
        assertFalse(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":4,\"data_rev\":2,"
                + "\"html_rev\":1,\"data\":{\"value\":2},\"fields\":{\"value\":2}}")));
        assertEquals(3, s.widget("b.a").dataRev);
        assertEquals(3, s.widget("b.a").fields.get("value").getAsInt());
        assertEquals(5, s.rev()); // a smaller rev is not taken
        assertEquals(before, notified);
    }

    @Test
    public void updateWithoutFieldsKeepsThemAndClearedDataIsNull() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        assertFalse(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":3,\"data_rev\":2,\"html_rev\":1,\"data\":null}")));
        assertTrue(s.widget("b.a").data.isJsonNull());
        assertEquals(1, s.widget("b.a").fields.get("value").getAsInt());
    }

    @Test
    public void metaUpdatePostAndUnknownAskForARefresh() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        // meta with data: the data applies and a refresh is due.
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":3,\"data_rev\":2,"
                + "\"html_rev\":1,\"data\":{\"value\":2},\"fields\":{\"value\":2},\"meta\":true}")));
        assertEquals(2, s.widget("b.a").dataRev);
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":4,\"data_rev\":2,\"html_rev\":1,\"meta\":true}")));
        // html only (no inline data).
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":5,\"data_rev\":2,\"html_rev\":2}")));
        // An unknown widget.
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"z\",\"id\":\"b.z\",\"kind\":\"update\",\"rev\":6,\"data_rev\":1,\"html_rev\":1,\"data\":{}}")));
        // A post.
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"n\",\"id\":\"b.n\",\"kind\":\"post\",\"rev\":7,\"data_rev\":1,\"html_rev\":1,\"created\":true}")));
        assertEquals(7, s.rev());
        // An unknown kind.
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"kind\":\"reorder\",\"rev\":8}")));
    }

    @Test
    public void removeEventDropsAndForgets() {
        statWidget("b", "a", 1, 1);
        statWidget("b", "c", 2, 1);
        HubStore s = store();
        s.refresh("launch");
        s.tiles(T0);
        s.layout().moveToTop("b.a");
        int before = notified;
        assertFalse(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"remove\",\"rev\":9,\"by\":\"bot\"}")));
        assertNull(s.widget("b.a"));
        assertEquals(new ArrayList<String>(), s.layout().order());
        assertEquals(0, s.layout().firstSeen("b.a"));
        assertEquals(9, s.rev());
        assertEquals(before + 1, notified);
        assertNull(store().widget("b.a"));
    }

    @Test
    public void muteEventFlipsTheBotsWidgets() {
        statWidget("b1", "a", 1, 1);
        statWidget("b1", "b", 2, 1);
        statWidget("b2", "c", 3, 1);
        HubStore s = store();
        s.refresh("launch");
        assertFalse(s.handleEvent(event("{\"bot\":\"b1\",\"kind\":\"mute\",\"rev\":10,\"muted\":true}")));
        assertTrue(s.widget("b1.a").muted);
        assertTrue(s.widget("b1.b").muted);
        assertFalse(s.widget("b2.c").muted);
        assertEquals(Arrays.asList("b1"), s.mutedBots());
        assertEquals(1, s.tiles(T0).size());
        // Unmute: flags back, and a refresh (the muted bot's changes sent no events).
        assertTrue(s.handleEvent(event("{\"bot\":\"b1\",\"kind\":\"mute\",\"rev\":11,\"muted\":false}")));
        assertFalse(s.widget("b1.a").muted);
        assertEquals(new ArrayList<String>(), s.mutedBots());
        assertEquals(3, s.tiles(T0).size());
    }

    @Test
    public void unmuteEventPullsAndMuteDoesNot() {
        statWidget("b1", "a", 1, 1);
        plugin.muted.add("b1");
        HubStore s = store();
        s.refresh("launch");
        assertTrue(s.widget("b1.a").muted);
        // The muted bot changed its widget meanwhile (no event); the unmute event asks for a pull that brings it.
        plugin.widgets.get("b1.a").add("fields", JsonParser.parseString("{\"value\":5}"));
        plugin.muted.clear();
        assertTrue(s.handleEvent(event("{\"bot\":\"b1\",\"kind\":\"mute\",\"rev\":9,\"muted\":false}")));
        assertTrue(s.refresh("event"));
        assertFalse(s.widget("b1.a").muted);
        assertEquals(5, s.widget("b1.a").fields.get("value").getAsInt());
        assertFalse(s.handleEvent(event("{\"bot\":\"b1\",\"kind\":\"mute\",\"rev\":10,\"muted\":true}")));
    }

    @Test
    public void templateWidgetWithDataOnlyRendersFromData() {
        JsonObject v = FakeHubPlugin.view("b", "a", "A", 1);
        v.addProperty("template", "progress");
        v.add("data", JsonParser.parseString("{\"percent\":40}"));
        plugin.put(v);
        HubStore s = store();
        s.refresh("launch");
        assertEquals(HubTemplate.Kind.PROGRESS, HubTemplate.of(s.widget("b.a")).kind);
        // An inline data update without fields re-renders from the new data.
        s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":5,\"data_rev\":2,\"html_rev\":1,\"data\":{\"percent\":80}}"));
        assertEquals(80.0, HubTemplate.of(s.widget("b.a")).percent, 0);
    }

    @Test
    public void eventsWhileDisabledAskForARefresh() {
        plugin.features = new ArrayList<String>();
        HubStore s = store();
        s.refresh("launch");
        assertFalse(s.enabled());
        // The server learnt the Hub (an upgrade): its event makes the store ask the config again.
        plugin.features = new ArrayList<String>(Arrays.asList("hub"));
        statWidget("b", "a", 1, 1);
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"post\",\"rev\":1}")));
        assertTrue(s.refresh("event"));
        assertTrue(s.enabled());
        assertEquals(2, plugin.count("GET v2/config"));
    }

    // MARK: the person's ops

    @Test
    public void removeAsksTheServerAndDropsLocally() {
        statWidget("b", "a", 1, 1);
        statWidget("b", "c", 2, 1);
        HubStore s = store();
        s.refresh("launch");
        s.markSeen();
        s.tiles(T0);
        s.layout().setSize("b.a", "m");
        assertTrue(s.remove("b.a"));
        assertTrue(plugin.requests.contains("DELETE v1/hub/widgets/b/a"));
        assertNull(s.widget("b.a"));
        assertNull(s.layout().sizeOverride("b.a"));
        assertEquals(3, s.rev());
        // The person's own change does not light the hint.
        assertEquals(3, s.seenRev());
        // Its event later changes nothing.
        assertFalse(s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"remove\",\"rev\":3,\"by\":\"person\"}")));
        assertEquals(3, s.seenRev());
        // 404 (gone meanwhile) drops it too.
        plugin.widgets.remove("b.c");
        assertTrue(s.remove("b.c"));
        assertNull(s.widget("b.c"));
        // An id the store does not know is still sent as {bot}/{slug}.
        assertTrue(s.remove("bot9.gone"));
        assertTrue(plugin.requests.contains("DELETE v1/hub/widgets/bot9/gone"));
        assertFalse(s.remove("no-dot"));
        // Offline: nothing changes.
        statWidget("b", "d", 3, 1);
        s.refresh("again");
        plugin.offline = true;
        assertFalse(s.remove("b.d"));
        assertNotNull(s.widget("b.d"));
    }

    @Test
    public void muteAndUnmute() {
        statWidget("b1", "a", 1, 1);
        statWidget("b2", "c", 2, 1);
        HubStore s = store();
        s.refresh("launch");
        assertTrue(s.mute("b1", true));
        assertEquals("{\"bot\":\"b1\",\"muted\":true}", plugin.bodies.get(plugin.bodies.size() - 1));
        assertTrue(plugin.requests.contains("PUT v1/hub/mute"));
        assertEquals(Arrays.asList("b1"), s.mutedBots());
        assertTrue(s.widget("b1.a").muted);
        assertEquals(Arrays.asList("b2.c"), ids(s.tiles(T0)));
        int lists = plugin.count("GET v1/hub");
        assertTrue(s.mute("b1", false));
        assertEquals(new ArrayList<String>(), s.mutedBots());
        assertFalse(s.widget("b1.a").muted);
        assertEquals(lists + 1, plugin.count("GET v1/hub")); // read again after the unmute
        plugin.offline = true;
        assertFalse(s.mute("b1", true));
        assertFalse(s.widget("b1.a").muted);
        // Persisted.
        plugin.offline = false;
        s.mute("b2", true);
        assertEquals(Arrays.asList("b2"), store().mutedBots());
        assertTrue(store().widget("b2.c").muted);
    }

    static List<String> ids(List<HubLayout.Tile> tiles) {
        List<String> out = new ArrayList<String>();
        for (HubLayout.Tile t : tiles) out.add(t.widget.id);
        return out;
    }

    // MARK: the hint

    @Test
    public void seenRevIsPersisted() {
        statWidget("b", "a", 1, 1);
        statWidget("b", "c", 2, 1);
        HubStore s = store();
        s.refresh("launch");
        assertEquals(2, s.rev());
        assertEquals(0, s.seenRev());
        assertTrue(s.rev() > s.seenRev());
        s.markSeen();
        assertEquals(2, s.seenRev());
        assertEquals(2, store().seenRev());
        s.handleEvent(event("{\"bot\":\"b\",\"slug\":\"a\",\"id\":\"b.a\",\"kind\":\"update\",\"rev\":3,\"data_rev\":2,\"html_rev\":1,\"data\":{}}"));
        assertTrue(s.rev() > s.seenRev());
        HubStore again = store();
        assertEquals(3, again.rev());
        assertEquals(2, again.seenRev());
        again.markSeen();
        assertEquals(3, store().seenRev());
    }

    @Test
    public void aResetServerLowersSeenRev() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        s.handleEvent(event("{\"bot\":\"b\",\"kind\":\"reorder\",\"rev\":50}"));
        s.markSeen();
        assertEquals(50, s.seenRev());
        s.refresh("again"); // the server says rev 1
        assertEquals(1, s.rev());
        assertEquals(1, s.seenRev());
    }

    @Test
    public void hintBotsMostRecentlyUpdatedFirst() {
        JsonObject a = statWidget("b1", "a", 1, 1);
        a.addProperty("updated_at", 100);
        JsonObject b = statWidget("b2", "b", 2, 1);
        b.addProperty("updated_at", 300);
        JsonObject c = statWidget("b1", "c", 3, 1);
        c.addProperty("updated_at", 400);
        JsonObject d = statWidget("b3", "d", 4, 1);
        d.addProperty("updated_at", 200);
        JsonObject e = statWidget("b4", "e", 5, 1);
        e.addProperty("updated_at", 500);
        e.addProperty("expires_at", T0 - 1);
        statWidget("b5", "f", 6, 1).addProperty("updated_at", 600);
        plugin.muted.add("b5");
        HubStore s = store();
        s.refresh("launch");
        assertEquals(Arrays.asList("b1", "b2", "b3"), s.hintBots(T0, 3));
        assertEquals(Arrays.asList("b1", "b2"), s.hintBots(T0, 2));
        assertEquals(new ArrayList<String>(), s.hintBots(T0, 0));
        // A data update makes its bot the most recent.
        clock.advance(1000);
        s.handleEvent(event("{\"bot\":\"b3\",\"slug\":\"d\",\"id\":\"b3.d\",\"kind\":\"update\",\"rev\":9,\"data_rev\":2,\"html_rev\":1,\"data\":{}}"));
        assertEquals(Arrays.asList("b3", "b1", "b2"), s.hintBots(clock.wallMs(), 3));
    }

    @Test
    public void relevanceHidesFromTilesHintAndVisible() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        final Map<String, Boolean> hidden = new HashMap<String, Boolean>();
        hidden.put("b.a", true);
        s.setRelevance(new WidgetRelevance() {
            @Override
            public Verdict judge(HubWidget w, long nowMs) {
                return hidden.containsKey(w.id) ? new Verdict(false, null, nowMs + 1000, "later") : null;
            }
        });
        assertFalse(s.hasVisible(T0));
        assertEquals(0, s.tiles(T0).size());
        assertEquals(0, s.hintBots(T0, 3).size());
        JsonObject debug = s.debugState();
        assertFalse(debug.getAsJsonArray("widgets").get(0).getAsJsonObject().get("visible").getAsBoolean());
        hidden.clear();
        assertTrue(s.hasVisible(T0));
        s.setRelevance(null);
        assertTrue(s.hasVisible(T0));
    }

    @Test
    public void debugStateAndOverride() {
        statWidget("b", "a", 1, 1);
        HubStore s = store();
        s.refresh("launch");
        s.tiles(T0);
        s.layout().moveToTop("b.a");
        JsonObject d = s.debugState();
        assertTrue(d.get("enabled").getAsBoolean());
        assertEquals(1, d.get("rev").getAsLong());
        JsonObject w = d.getAsJsonArray("widgets").get(0).getAsJsonObject();
        assertEquals("b.a", w.get("id").getAsString());
        assertEquals("stat", w.get("template").getAsString());
        assertEquals("stat", w.get("kind").getAsString());
        assertEquals(1, w.get("dataRev").getAsInt());
        assertFalse(w.get("expired").getAsBoolean());
        assertEquals("b.a", d.getAsJsonArray("order").get(0).getAsString());
        assertEquals("launch", d.getAsJsonObject("lastRefresh").get("reason").getAsString());
        assertTrue(d.getAsJsonArray("log").size() > 0);
        s.setEnabledOverride(false);
        assertFalse(s.enabled());
        assertFalse(s.hasVisible(T0));
        s.setEnabledOverride(null);
        assertTrue(s.enabled());
        assertTrue(Util.toJson(d).length() > 0);
    }

    // MARK: scenes (relevance P4)

    @Test
    public void theBotsScenesComeWithTheListAndAScenesEventPulls() {
        statWidget("b", "weather", 1, 1);
        plugin.scenes.put("b", JsonParser.parseString("{\"v\":1,\"scenes\":[]}"));
        HubStore s = store();
        assertTrue(s.refresh("launch"));
        assertEquals(1, s.scenes().size());
        assertTrue(s.scenes().containsKey("b"));
        // Kept across a restart (hub.json).
        assertTrue(store().scenes().containsKey("b"));
        // The bot drops its scenes: the event pulls, the list no longer has them.
        plugin.scenes.clear();
        assertTrue(s.handleEvent(event("{\"bot\":\"b\",\"kind\":\"scenes\",\"rev\":9}")));
        assertTrue(s.refresh("event scenes"));
        assertTrue(s.scenes().isEmpty());
    }
}
