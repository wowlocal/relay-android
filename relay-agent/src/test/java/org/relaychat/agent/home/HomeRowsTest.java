package org.relaychat.agent.home;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Home list bindings (docs/relay-location-widgets.md), the same cases as iOS's RowsTests. */
public class HomeRowsTest {
    // Three Minsk points and one in Mozyr (public addresses).
    static final String FIELDS = "{\"title\":\"Печати\",\"rows\":["
            + "{\"id\":\"gum\",\"label\":\"ГУМ\",\"detail\":\"пр. Независимости, 21\",\"lat\":53.9006,\"lon\":27.5590,\"link\":{\"url\":\"https://2gis.by/directions/points/%7C27.559%2C53.9006\",\"open\":\"app\"}},"
            + "{\"id\":\"vokzal\",\"label\":\"Вокзал\",\"lat\":53.8906,\"lon\":27.5520},"
            + "{\"id\":\"nemiga\",\"label\":\"Немига\",\"lat\":53.9050,\"lon\":27.5530},"
            + "{\"id\":\"mozyr\",\"label\":\"Смачна кава\",\"detail\":\"пл. Ленина, 9, Мозырь\",\"lat\":52.0459,\"lon\":29.2722},"
            + "{\"id\":\"nopos\",\"label\":\"Без адреса\"}],"
            + "\"bind\":{\"sort\":\"distance\",\"filter\":{\"done\":false},\"show\":[\"walk\"]},"
            + "\"action\":{\"type\":\"toggle\",\"key\":\"done\",\"label\":\"Уже есть\"},"
            + "\"row_state\":{\"nemiga\":{\"done\":true}}}";

    static JsonObject fields() {
        return JsonParser.parseString(FIELDS).getAsJsonObject();
    }

    static List<String> ids(List<HomeRows.Drawn> drawn) {
        List<String> out = new ArrayList<String>();
        for (HomeRows.Drawn d : drawn) out.add(d.row.id);
        return out;
    }

    @Test
    public void parsesBindingsAndSkipsPlainLists() {
        HomeRows rows = HomeRows.parse(fields());
        assertNotNull(rows);
        assertEquals(5, rows.rows.size());
        assertTrue(rows.sortByDistance);
        assertTrue(rows.needsLocation());
        assertTrue(rows.action.toggle);
        assertEquals("app", rows.row("gum").link.open);
        assertEquals("https://2gis.by/directions/points/%7C27.559%2C53.9006", rows.row("gum").link.url);
        assertNull(HomeRows.parse(JsonParser.parseString("{\"rows\":[{\"label\":\"a\",\"value\":\"1\"}]}").getAsJsonObject()));
    }

    @Test
    public void nearestUndoneFirstAndTheFilterHidesDone() {
        HomeRows rows = HomeRows.parse(fields());
        double[] atNemiga = {53.9055, 27.5535};
        List<HomeRows.Drawn> drawn = rows.drawn(atNemiga, 0);
        assertEquals(Arrays.asList("gum", "vokzal", "mozyr", "nopos"), ids(drawn));
        assertNull(drawn.get(drawn.size() - 1).meters);
        assertEquals("vokzal", rows.drawn(new double[] {53.8910, 27.5515}, 0).get(0).row.id);
        assertEquals(Arrays.asList("gum", "vokzal", "mozyr", "nopos"), ids(rows.drawn(null, 0)));
        assertEquals(2, rows.drawn(atNemiga, 2).size());
        assertEquals(1, rows.hiddenCount());
    }

    @Test
    public void walkingEstimate() {
        double d = HomeRows.Walk.distance(53.9006, 27.5590, 53.8906, 27.5520);
        assertTrue(Math.abs(d - 1213) < 15);
        double[] walk = HomeRows.Walk.estimate(d);
        assertEquals(d * 1.25, walk[0], 0.001);
        assertEquals(19, (long) walk[1]);
        assertEquals(1, (long) HomeRows.Walk.estimate(3)[1]);
        assertEquals("340 м", HomeRows.Walk.distanceText(344, true));
        assertEquals("1,5 км", HomeRows.Walk.distanceText(1516, true));
        assertEquals("1.5 km", HomeRows.Walk.distanceText(1516, false));
        assertEquals("236 км", HomeRows.Walk.distanceText(236_000, true));
        assertEquals("1 ч 5 мин", HomeRows.Walk.minutesText(65, true));
        assertEquals("2 h", HomeRows.Walk.minutesText(120, false));
    }

    @Test
    public void toggleOpsApplyInOrderAndUndo() {
        HomeOps.Op mark = new HomeOps.Op("a", "b1.near", "gum", "done", HomeRows.Value.of(true), null, 1);
        HomeOps.Op undo = new HomeOps.Op("b", "b1.near", "gum", "done", HomeRows.Value.of(false), null, 2);
        HomeRows marked = HomeRows.parse(HomeOps.applyRows(Arrays.asList(mark), fields()));
        assertEquals(HomeRows.Value.of(true), marked.value("gum", "done"));
        assertEquals("vokzal", marked.drawn(null, 0).get(0).row.id);
        HomeRows undone = HomeRows.parse(HomeOps.applyRows(Arrays.asList(mark, undo), fields()));
        assertEquals(HomeRows.Value.of(false), undone.value("gum", "done"));
        assertEquals(HomeRows.Value.of(true), undone.value("nemiga", "done"));
    }

    @Test
    public void counterOpsClampToTheActionRange() {
        JsonObject f = JsonParser.parseString("{\"rows\":[{\"id\":\"w\",\"label\":\"Вода\"}],\"action\":{\"type\":\"counter\",\"key\":\"n\",\"label\":\"+1\",\"step\":1,\"min\":0,\"max\":3}}").getAsJsonObject();
        List<HomeOps.Op> plus = new ArrayList<HomeOps.Op>();
        for (int i = 0; i < 5; i++) plus.add(new HomeOps.Op("p" + i, "b1.c", "w", "n", null, 1L, i));
        assertEquals(HomeRows.Value.of(3), HomeRows.parse(HomeOps.applyRows(plus, f)).value("w", "n"));
        HomeOps.Op minus = new HomeOps.Op("m", "b1.c", "w", "n", null, -9L, 9);
        assertEquals(HomeRows.Value.of(0), HomeRows.parse(HomeOps.applyRows(Arrays.asList(minus), f)).value("w", "n"));
    }

    @Test
    public void wireShapesAndPersistence() {
        HomeOps.Op set = new HomeOps.Op("a", "b1.near", "gum", "done", HomeRows.Value.of(true), null, 1);
        HomeOps.Op add = new HomeOps.Op("b", "b1.c", "w", "n", null, 2L, 1);
        HomeOps.Op score = new HomeOps.Op("c", "b1.pb", 1, 1, 1);
        assertEquals("{\"op_id\":\"a\",\"row\":\"gum\",\"key\":\"done\",\"set\":true}", set.wire().toString());
        assertEquals("{\"op_id\":\"b\",\"row\":\"w\",\"key\":\"n\",\"add\":2}", add.wire().toString());
        assertEquals("{\"op_id\":\"c\",\"side\":1,\"delta\":1}", score.wire().toString());
        List<HomeOps.Op> back = HomeOps.listFromJson(HomeOps.toJson(Arrays.asList(set, add, score)));
        assertEquals(HomeRows.Value.of(true), back.get(0).set);
        assertEquals(Long.valueOf(2), back.get(1).add);
        assertTrue(!back.get(2).isRow());
    }

    @Test
    public void tapFlipsAToggleAndUndoSetsBack() {
        HomeRows.Action action = HomeRows.parse(fields()).action;
        assertEquals(HomeRows.Value.of(true), HomeRows.Op.tap(action, "gum", null).set);
        assertEquals(HomeRows.Value.of(false), HomeRows.Op.tap(action, "gum", HomeRows.Value.of(true)).set);
        assertEquals(HomeRows.Value.of(false), HomeRows.Op.undo("gum", "done", HomeRows.Value.of(false)).set);
    }

    /** Offline then online: drawn at once, sent exactly once, the next row shows; the undo goes back. */
    @Test
    public void storeQueuesRowOpsOfflineAndSendsThemOnce() {
        FakeHomePlugin plugin = new FakeHomePlugin();
        plugin.put(FakeHomePlugin.view("b1", "near", "Печати", "list", fields(), 1000));
        ManualClock clock = new ManualClock(1_765_800_000_000L);
        HomeStore store = new HomeStore(plugin, new FileStore.Memory(), "user-1", clock, new AtomicInteger()::incrementAndGet);
        store.refresh("first");
        plugin.offline = true;
        HomeCard shown = store.rowOp("b1.near", "gum", "done", HomeRows.Value.of(true), null, false);
        assertNotNull(shown);
        assertEquals("vokzal", HomeRows.parse(shown.fields()).drawn(new double[] {53.9055, 27.5535}, 0).get(0).row.id);
        assertEquals(1, store.drainOps());
        assertNotNull(store.undo("b1.near"));
        plugin.offline = false;
        assertEquals(0, store.drainOps());
        assertEquals(0, store.drainOps());
        JsonObject server = plugin.cards.get("b1.near").getAsJsonObject("fields");
        assertEquals(true, server.getAsJsonObject("row_state").getAsJsonObject("gum").get("done").getAsBoolean());
        assertEquals(1, plugin.seenOps.size());
        // The undo: one more op, the row comes back.
        HomeStore.Undo u = store.undo("b1.near");
        store.rowOp("b1.near", u.row, u.key, u.before, null, true);
        assertNull(store.undo("b1.near"));
        assertEquals(0, store.drainOps());
        assertEquals(false, plugin.cards.get("b1.near").getAsJsonObject("fields").getAsJsonObject("row_state").getAsJsonObject("gum").get("done").getAsBoolean());
        assertEquals("gum", HomeRows.parse(store.card("b1.near").fields()).drawn(new double[] {53.9055, 27.5535}, 0).get(0).row.id);
        // Not a bound list's key: nothing queued.
        assertNull(store.rowOp("b1.near", "gum", "other", HomeRows.Value.of(true), null, false));
        clock.advanceWall(HomeStore.UNDO_MS + 1);
        assertNull(store.undo("b1.near"));
    }

    /** Review fixes: a toggle's undo sets a bool back (the state held an int), it survives a relaunch, a counter stops at 9999. */
    @Test
    public void undoIsTypedAndSurvivesARelaunchCounterClamps() {
        FakeHomePlugin plugin = new FakeHomePlugin();
        JsonObject f = fields();
        f.getAsJsonObject("row_state").add("gum", JsonParser.parseString("{\"done\":0}"));
        plugin.put(FakeHomePlugin.view("b1", "near", "Печати", "list", f, 1000));
        ManualClock clock = new ManualClock(1_765_800_000_000L);
        FileStore.Memory files = new FileStore.Memory();
        HomeStore store = new HomeStore(plugin, files, "user-1", clock, new AtomicInteger()::incrementAndGet);
        store.refresh("first");
        store.rowOp("b1.near", "gum", "done", HomeRows.Value.of(true), null, false);
        assertEquals(HomeRows.Value.of(false), store.undo("b1.near").before);
        HomeStore again = new HomeStore(plugin, files, "user-1", clock, new AtomicInteger()::incrementAndGet);
        assertNotNull(again.undo("b1.near"));
        assertEquals(HomeRows.Value.of(false), again.undo("b1.near").before);
        assertEquals("gum", again.undo("b1.near").row);
        JsonObject c = JsonParser.parseString("{\"rows\":[{\"id\":\"w\",\"label\":\"Вода\"}],\"action\":{\"type\":\"counter\",\"key\":\"n\",\"label\":\"+1\"},\"row_state\":{\"w\":{\"n\":9998}}}").getAsJsonObject();
        HomeOps.Op plus = new HomeOps.Op("p", "b1.c", "w", "n", null, 5L, 1);
        assertEquals(HomeRows.Value.of(9999), HomeRows.parse(HomeOps.applyRows(Arrays.asList(plus), c)).value("w", "n"));
    }
}
