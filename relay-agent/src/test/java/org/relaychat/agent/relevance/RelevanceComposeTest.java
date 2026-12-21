package org.relaychat.agent.relevance;

import org.junit.Test;

import java.util.ArrayList;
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
 * Pure composition (relevance design §2.4–§2.6, §7.4 level 3): the precedence table, the Apps grid's promoted tiles,
 * Hub slots, stickiness, scenes (scenario 26), the Hub day (scenario 25, from the shared catalog) and fail open.
 */
public class RelevanceComposeTest {
    static final List<String> SM = Arrays.asList("s", "m");
    static final List<String> S = Collections.singletonList("s");

    static Relex.Verdict v(boolean show, int priority) {
        Relex.Verdict v = Relex.none();
        v.show = show;
        v.priority = priority;
        v.by = "rule";
        v.rule = show ? "r" : "h";
        v.reason = show ? "shown " + priority : "hidden";
        return v;
    }

    static Relex.Verdict sized(int priority, String size) {
        Relex.Verdict x = v(true, priority);
        x.size = size;
        return x;
    }

    static Map<String, Relex.Verdict> map(Object... kv) {
        Map<String, Relex.Verdict> m = new LinkedHashMap<String, Relex.Verdict>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Relex.Verdict) kv[i + 1]);
        return m;
    }

    static RelevanceCompose.AppsItem item(String key) {
        return RelevanceCompose.AppsItem.of(key, "s", SM);
    }

    static List<RelevanceCompose.AppsItem> grid(String... keys) {
        List<RelevanceCompose.AppsItem> out = new ArrayList<RelevanceCompose.AppsItem>();
        out.add(new RelevanceCompose.AppsItem("browser", null, null, null, false, false, true));
        for (String k : keys) out.add(item(k));
        return out;
    }

    // ---------- the Apps tab ----------

    @Test
    public void appsHiddenTilesLeaveTheGridWithTheirReasonAndReturnDate() {
        Relex.Verdict hidden = v(false, 50);
        hidden.until = 1_800_000_000_000L;
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b", "c"), map("b", hidden), 2, true);
        assertEquals(Arrays.asList("browser", "a", "c"), r.keys());
        assertEquals(1, r.hidden.size());
        assertEquals("b", r.hidden.get(0).key);
        assertEquals("hidden", r.hidden.get(0).reason);
        assertEquals(Long.valueOf(1_800_000_000_000L), r.hidden.get(0).until);
    }

    @Test
    public void appsTwoPromotedOnAPhoneGoToTheFrontAfterTheBrowserTheRestStay() {
        // c 95, e 80, f 72: c and e lead; f (also promoted) stays where the layout has it.
        Map<String, Relex.Verdict> vs = map("c", v(true, 95), "e", v(true, 80), "f", v(true, 72));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b", "c", "d", "e", "f"), vs, 2, true);
        assertEquals(Arrays.asList("browser", "c", "e", "a", "b", "d", "f"), r.keys());
        assertTrue(r.tiles.get(1).promoted);
        assertFalse(r.tiles.get(6).promoted);
    }

    @Test
    public void appsFourPromotedOnATablet() {
        Map<String, Relex.Verdict> vs = map("c", v(true, 95), "e", v(true, 80), "f", v(true, 72), "a", v(true, 70));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b", "c", "d", "e", "f"), vs, 4, true);
        assertEquals(Arrays.asList("browser", "c", "e", "a", "f", "b", "d"), r.keys());
    }

    @Test
    public void appsPromotedOrderUsesTheBandSoNearValuesKeepLayoutOrder() {
        // 74 and 72 are both band 70: layout order decides, not the raw value.
        Map<String, Relex.Verdict> vs = map("a", v(true, 72), "b", v(true, 74));
        assertEquals(Arrays.asList("browser", "a", "b", "c"), RelevanceCompose.apps(grid("a", "b", "c"), vs, 2, true).keys());
        assertEquals(70, RelevanceCompose.band(74));
        assertEquals(0, RelevanceCompose.band(4));
    }

    @Test
    public void appsDemotedTilesGoLastInLayoutOrder() {
        Map<String, Relex.Verdict> vs = map("a", v(true, 20), "c", v(true, 30), "d", v(true, 31));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b", "c", "d"), vs, 2, true);
        assertEquals(Arrays.asList("browser", "b", "d", "a", "c"), r.keys());
        assertTrue(r.tiles.get(3).demoted);
    }

    @Test
    public void appsSuggestionsOffOnlyHidesAndResizes() {
        Map<String, Relex.Verdict> vs = map("a", v(true, 10), "b", v(false, 50), "c", sized(95, "m"));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b", "c"), vs, 2, false);
        assertEquals(Arrays.asList("browser", "a", "c"), r.keys());
        assertEquals("m", r.tiles.get(2).size);
        assertFalse(r.tiles.get(2).promoted);
    }

    @Test
    public void appsPinBeatsHidingRulesAndTheLayoutsHiddenAndIsNeverMoved() {
        List<RelevanceCompose.AppsItem> items = new ArrayList<RelevanceCompose.AppsItem>();
        items.add(new RelevanceCompose.AppsItem("browser", null, null, null, false, false, true));
        items.add(new RelevanceCompose.AppsItem("p", "s", SM, null, true, false, false));
        items.add(item("a"));
        items.add(new RelevanceCompose.AppsItem("q", "s", SM, "m", true, true, false)); // the bot's new layout hides it
        items.add(item("b"));
        Map<String, Relex.Verdict> vs = map("p", v(false, 99), "q", sized(95, "s"), "b", v(true, 90));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(items, vs, 2, true);
        // p: pinned and leading, b promoted after the leading pin; q pinned stays in place at the person's size.
        assertEquals(Arrays.asList("browser", "p", "b", "a", "q"), r.keys());
        assertTrue(r.tiles.get(1).pinned);
        assertEquals("m", r.tiles.get(4).size);
        assertFalse(r.tiles.get(4).promoted);
        assertTrue(r.hidden.isEmpty());
    }

    @Test
    public void appsSizeIsThePersonsElseTheVerdictsWhenDeclaredElseTheLayouts() {
        List<RelevanceCompose.AppsItem> items = Arrays.asList(
                new RelevanceCompose.AppsItem("a", "s", SM, "m", false, false, false),
                RelevanceCompose.AppsItem.of("b", "s", SM),
                RelevanceCompose.AppsItem.of("c", "s", S));
        Map<String, Relex.Verdict> vs = map("a", sized(50, "s"), "b", sized(50, "m"), "c", sized(50, "m"));
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(items, vs, 2, true);
        assertEquals("m", r.tiles.get(0).size);
        assertEquals("m", r.tiles.get(1).size);
        assertEquals("s", r.tiles.get(2).size); // c does not declare m
    }

    @Test
    public void appsShowLessLevelTwoIsNeverPromoted() {
        Relex.Verdict less = v(true, 80);
        less.less = 2;
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b"), map("b", less), 2, true);
        assertEquals(Arrays.asList("browser", "a", "b"), r.keys());
    }

    @Test
    public void failOpenAndMissingVerdictsShow() {
        RelevanceCompose.AppsResult r = RelevanceCompose.apps(grid("a", "b"), map("a", Relex.failOpen("ir_version: v2")), 2, true);
        assertEquals(Arrays.asList("browser", "a", "b"), r.keys());
        assertTrue(r.hidden.isEmpty());
        // And through the evaluator: a newer IR and a corrupt spec fail open.
        Map<String, Object> ctx = new LinkedHashMap<String, Object>();
        ctx.put("now", 1.7e12);
        Map<String, Object> v2 = new LinkedHashMap<String, Object>();
        v2.put("v", 2.0);
        v2.put("rules", new ArrayList<Object>());
        assertEquals("error", Relex.evaluate(v2, ctx).by);
        assertTrue(Relex.evaluate(v2, ctx).show);
        assertEquals("none", Relex.evaluate(null, ctx).by);
        RelevanceSpec corrupt = RelevanceSpec.parse(com.google.gson.JsonParser.parseString("{\"v\":1,\"rules\":[{\"id\":\"a\",\"when\":\"x > 1\"}]}"));
        assertFalse(corrupt.runnable());
        assertTrue(corrupt.error, corrupt.error.startsWith("source"));
    }

    // ---------- the precedence table (§2.4) through the evaluator ----------

    static Map<String, Object> hideSpec() {
        Map<String, Object> rule = new LinkedHashMap<String, Object>();
        rule.put("id", "h");
        rule.put("when", Boolean.TRUE);
        rule.put("do", "hide");
        rule.put("priority", 80.0);
        Map<String, Object> spec = new LinkedHashMap<String, Object>();
        spec.put("v", 1.0);
        spec.put("rules", new ArrayList<Object>(Collections.singletonList(rule)));
        return spec;
    }

    static Map<String, Object> ctx(Map<String, Object> person) {
        Map<String, Object> c = new LinkedHashMap<String, Object>();
        c.put("now", 1_796_450_400_000.0);
        c.put("tzOffsetMin", 180.0);
        c.put("person", person);
        return c;
    }

    static Map<String, Object> person(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    public void precedencePinOverSnoozeOverRulesShowLessScales() {
        Relex.Verdict rule = Relex.evaluate(hideSpec(), ctx(person()));
        assertFalse(rule.show);
        assertEquals("rule", rule.by);
        Relex.Verdict snoozed = Relex.evaluate(hideSpec(), ctx(person("snoozed_until", 1_796_460_000_000.0)));
        assertEquals("snooze", snoozed.by);
        assertEquals(Long.valueOf(1_796_460_000_000L), snoozed.until);
        Relex.Verdict pinned = Relex.evaluate(hideSpec(), ctx(person("snoozed_until", 1_796_460_000_000.0, "pinned", true)));
        assertTrue(pinned.show);
        assertEquals("pin", pinned.by);
        Relex.Verdict less = Relex.evaluate(hideSpec(), ctx(person("less", 2.0)));
        assertEquals(29, less.priority); // 80 × 0.6 × 0.6 = 28.8
        assertEquals(2, less.less);
    }

    // ---------- groups ----------

    static RelevanceCompose.GroupMember member(String key, String pick, int max, double order, boolean pinned) {
        return new RelevanceCompose.GroupMember(key, "bot", new RelevanceSpec.Group("setup", pick, max, order), key.toUpperCase(), pinned);
    }

    @Test
    public void groupPickFirstKeepsTheLowestOrderAndNamesTheWinner() {
        List<RelevanceCompose.GroupMember> ms = Arrays.asList(member("step3", "first", 1, 3, false), member("step2", "first", 1, 2, false),
                member("step1", "first", 1, 1, false));
        Map<String, Relex.Verdict> out = RelevanceCompose.groups(ms, map("step1", v(false, 75), "step2", v(true, 75), "step3", v(true, 75)));
        assertTrue(out.get("step2").show);
        assertFalse(out.get("step3").show);
        assertEquals("group", out.get("step3").by);
        assertEquals("After: STEP2", out.get("step3").reason);
        assertEquals("rule", out.get("step1").by); // hidden by its own rule, untouched
    }

    @Test
    public void groupPickBestKeepsTheHighestPriorityAndPinnedMembersTakeNoPlace() {
        List<RelevanceCompose.GroupMember> ms = Arrays.asList(member("a", "best", 1, 1, false), member("b", "best", 1, 2, false),
                member("c", "best", 1, 3, true));
        Map<String, Relex.Verdict> out = RelevanceCompose.groups(ms, map("a", v(true, 60), "b", v(true, 85), "c", v(true, 99)));
        assertTrue(out.get("b").show);
        assertFalse(out.get("a").show);
        assertTrue(out.get("c").show);
    }

    // ---------- the Hub ----------

    static RelevanceCompose.HubItem hub(String id, String bot, List<String> sizes, String size) {
        return RelevanceCompose.HubItem.of(id, bot, sizes, size);
    }

    @Test
    public void hubSlotOverflowTriesSmallerSizesThenMore() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", SM, "m"), hub("b", "x", SM, "m"), hub("c", "y", SM, "m"),
                hub("d", "y", S, "s"));
        Map<String, Relex.Verdict> vs = map("a", v(true, 90), "b", v(true, 80), "c", v(true, 70), "d", v(true, 60));
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, vs, new RelevanceCompose.HubOptions());
        // a m (2) + b m (2) + c m (2) = 6; d does not fit: more.
        assertEquals("[a:m(90), b:m(80), c:m(70)]", r.tiles.toString());
        assertEquals(1, r.more.size());
        assertEquals("d", r.more.get(0).id);
        assertEquals(6, r.units);
        RelevanceCompose.HubOptions compact = new RelevanceCompose.HubOptions();
        compact.capacity = RelevanceCompose.CAPACITY_COMPACT;
        RelevanceCompose.HubResult c = RelevanceCompose.hub(items, vs, compact);
        // a m (2) + b m (2) = 4; c tries s: no room; d: no room.
        assertEquals("[a:m(90), b:m(80)]", c.tiles.toString());
        assertEquals(2, c.more.size());
    }

    @Test
    public void hubPinsComeFirstInThePersonsOrderAndAreNeverSqueezedOut() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", SM, "m"), hub("p1", "x", SM, "m").pinned(true),
                hub("p2", "y", S, "s").pinned(true), hub("b", "y", SM, "m"));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = 4;
        o.pinOrder = Arrays.asList("p2", "p1");
        Map<String, Relex.Verdict> vs = map("p1", v(false, 10), "a", v(true, 95), "b", v(true, 50));
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, vs, o);
        assertEquals(Arrays.asList("p2", "p1", "a"), r.ids().subList(0, 3));
        assertEquals("pinned", r.tiles.get(1).section);
        // pins took 3 of 4 units: a (m) shrinks to s; b goes to more.
        assertEquals("s", r.tiles.get(2).size);
        assertEquals("b", r.more.get(0).id);
    }

    @Test
    public void hubStickinessKeepsWhatWasShownAheadOfANearEqual() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", S, "s"), hub("b", "y", S, "s"));
        Map<String, Relex.Verdict> vs = map("a", v(true, 60), "b", v(true, 68));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        assertEquals(Arrays.asList("b", "a"), RelevanceCompose.hub(items, vs, o).ids());
        // a was shown and gets +10 (60 → 70) over b's band 65: they do not swap between two opens of equal standing.
        vs = map("a", v(true, 60), "b", v(true, 66));
        o.previous = Collections.singletonList("a");
        assertEquals(Arrays.asList("a", "b"), RelevanceCompose.hub(items, vs, o).ids());
    }

    @Test
    public void hubTieBreaksByThePositionTopFirst() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(new RelevanceCompose.HubItem("a", "x", null, S, "s", null, false, "bottom"),
                new RelevanceCompose.HubItem("b", "y", null, S, "s", null, false, null),
                new RelevanceCompose.HubItem("c", "z", null, S, "s", null, false, "top"));
        assertEquals(Arrays.asList("c", "b", "a"), RelevanceCompose.hub(items, map(), new RelevanceCompose.HubOptions()).ids());
    }

    @Test
    public void hubSmartOffIsThePersonsOrderAndAHideStillHides() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", SM, "m"), hub("b", "y", S, "s"), hub("c", "y", S, "s"));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.smart = false;
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, map("a", v(false, 0), "b", v(true, 10), "c", v(true, 99)), o);
        assertEquals(Arrays.asList("b", "c"), r.ids());
        assertEquals("manual", r.tiles.get(0).section);
        assertEquals(1, r.hidden.size());
        assertEquals("a", r.hidden.get(0).key);
    }

    @Test
    public void hubHintCarriesTheUrgentReasonTheFirstThreeBotsAndTheArrivalDot() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", S, "s"), hub("b", "x", S, "s"), hub("c", "y", S, "s"),
                hub("d", "z", S, "s"));
        Relex.Verdict urgent = v(true, 95);
        urgent.reason = "The order is waiting for your OK";
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.previous = Arrays.asList("a", "b", "c", "d");
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, map("a", urgent, "d", v(true, 10)), o);
        assertEquals("The order is waiting for your OK", r.hint.label);
        assertEquals(Arrays.asList("x", "y"), r.hint.bots);
        assertFalse(r.hint.dot);
        o.previous = Arrays.asList("a", "b");
        assertTrue(RelevanceCompose.hub(items, map(), o).hint.dot);
        assertNull(RelevanceCompose.hub(items, map(), o).hint.label);
        RelevanceCompose.HubResult empty = RelevanceCompose.hub(items, map("a", v(false, 0), "b", v(false, 0), "c", v(false, 0), "d", v(false, 0)), o);
        assertTrue(empty.empty());
        assertEquals(4, empty.hidden.size());
    }

    // ---------- scenario 26: the bot composes the Hub with scenes ----------

    static RelevanceCompose.ActiveScene morning(String bot) {
        return new RelevanceCompose.ActiveScene(bot, "morning", "Morning", 72, Arrays.asList(
                new RelevanceSpec.Scenes.Slot("weather", "m", null), new RelevanceSpec.Scenes.Slot("commute", "m", null),
                new RelevanceSpec.Scenes.Slot("coffee", "s", 60)), 1_796_634_000_000L);
    }

    @Test
    public void scenario26ScenesArrangeOneBotsWidgetsWithTwoBreakThroughs() {
        List<RelevanceCompose.HubItem> items = Arrays.asList(
                hub("tasks", "vitalik", SM, "m"), hub("weather", "vitalik", SM, "s"), hub("commute", "vitalik", SM, "s"),
                hub("coffee", "vitalik", SM, "m"), hub("builds", "vitalik", S, "s"), hub("boarding", "vitalik", SM, "m"),
                hub("notes", "vitalik", S, "s").pinned(true), hub("water", "coach", S, "s"));
        Relex.Verdict needsYou = v(true, 97);
        needsYou.reason = "A build needs you";
        Map<String, Relex.Verdict> vs = map("coffee", v(false, 50) /* bought beans stay hidden */, "builds", needsYou,
                "water", v(true, 75), "boarding", v(true, 50));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = 10;
        o.scenes = Collections.singletonMap("vitalik", morning("vitalik"));
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, vs, o);
        // The pin first; builds (97) breaks through; water (other bot, 75) interleaves by priority with the scene's 72s,
        // which keep the scene's order and sizes.
        assertEquals("[notes:s*(50), builds:s(97), water:s(75), weather:m(72), commute:m(72)]", r.tiles.toString());
        Map<String, RelevanceCompose.Hidden> hidden = new LinkedHashMap<String, RelevanceCompose.Hidden>();
        for (RelevanceCompose.Hidden h : r.hidden) hidden.put(h.key, h);
        assertEquals("Not part of Morning", hidden.get("tasks").reason);
        assertEquals("scene", hidden.get("boarding").by);
        assertEquals(Long.valueOf(1_796_634_000_000L), hidden.get("tasks").until);
        assertEquals("rule", hidden.get("coffee").by); // its own hide wins inside the scene
        assertEquals("hidden", hidden.get("coffee").reason);
    }

    @Test
    public void scenesEvaluatedByTheEvaluatorPickTheFirstTrueScene() {
        // morning: daypart == 'morning' && !is_weekend; travel: data.flight present. 2026-12-07 (Mon) 08:00 +03:00.
        Map<String, Object> compiled = RelevanceVectorsTest.plain("{\"v\":1,\"scenes\":["
                + "{\"id\":\"travel\",\"name\":\"Travel day\",\"when\":[\"has\",[\"get\",[\"get\",[\"var\",\"data\"],\"boarding\"],\"dep\"]],\"priority\":88,"
                + "\"slots\":[{\"widget\":\"boarding\",\"size\":\"l\"}]},"
                + "{\"id\":\"morning\",\"name\":\"Morning\",\"when\":[\"&&\",[\"==\",[\"var\",\"daypart\"],\"morning\"],[\"!\",[\"var\",\"is_weekend\"]]],"
                + "\"priority\":[\"+\",70,2],\"slots\":[{\"widget\":\"weather\",\"size\":\"m\"}]}],\"otherwise\":{\"slots\":\"all\"}}");
        Map<String, Object> ctx = new LinkedHashMap<String, Object>();
        ctx.put("now", 1_796_619_600_000.0);
        ctx.put("tzOffsetMin", 180.0);
        ctx.put("data", new LinkedHashMap<String, Object>());
        Relex.SceneOutcome o = Relex.evaluateScenes(compiled, ctx);
        assertEquals("morning", o.scene);
        assertEquals(72, o.priority);
        assertEquals(Long.valueOf(1_796_634_000_000L), o.until); // noon: the daypart changes
        ctx.put("now", 1_796_634_000_000.0); // noon: afternoon
        assertNull(Relex.evaluateScenes(compiled, ctx).scene);
        assertEquals("all", Relex.evaluateScenes(compiled, ctx).slots);
    }

    // ---------- scenario 25: one weekday in the Hub (the shared catalog's hub_day) ----------

    @Test
    @SuppressWarnings("unchecked")
    public void scenario25HubDay() throws Exception {
        Map<String, Object> catalog = RelevanceVectorsTest.json("/relevance/catalog.json");
        Map<String, Object> specs = (Map<String, Object>) RelevanceVectorsTest.json("/relevance/vectors/scenarios.json").get("specs");
        Map<String, Object> scenarios = new LinkedHashMap<String, Object>();
        for (Object s : (List<Object>) catalog.get("scenarios")) scenarios.put((String) ((Map<String, Object>) s).get("id"), s);
        Map<String, Object> day = (Map<String, Object>) catalog.get("hub_day");
        List<Map<String, Object>> widgets = (List<Map<String, Object>>) (List<?>) day.get("widgets");
        int capacity = ((Double) day.get("capacity")).intValue();
        double from = (Double) day.get("from"), to = (Double) day.get("to");
        List<RelevanceCompose.HubItem> items = new ArrayList<RelevanceCompose.HubItem>();
        for (Map<String, Object> w : widgets) {
            items.add(new RelevanceCompose.HubItem((String) w.get("id"), (String) w.get("bot"), null, (List<String>) (List<?>) w.get("sizes"),
                    (String) w.get("size"), null, Boolean.TRUE.equals(w.get("pinned")), null));
        }
        Map<String, RelevanceCompose.HubResult> at = new LinkedHashMap<String, RelevanceCompose.HubResult>();
        List<String> previous = new ArrayList<String>();
        for (double t = from; t <= to; t += 5 * 60_000) {
            Map<String, Relex.Verdict> vs = new LinkedHashMap<String, Relex.Verdict>();
            for (Map<String, Object> w : widgets) {
                if (w.get("spec_of") == null) continue;
                Map<String, Object> sc = (Map<String, Object>) scenarios.get(w.get("scenario"));
                vs.put((String) w.get("id"), Relex.evaluate((Map<String, Object>) specs.get(w.get("spec_of")), hubDayCtx(sc, w, t)));
            }
            RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
            o.capacity = capacity;
            o.previous = previous;
            RelevanceCompose.HubResult r = RelevanceCompose.hub(items, vs, o);
            long minutes = (long) ((t - from) / 60_000) + 6 * 60;
            at.put(String.format("%02d:%02d", minutes / 60, minutes % 60), r);
            previous = r.ids();
        }
        // 07:00 the commute enters at medium size.
        assertTrue(at.get("06:55").ids().indexOf("commute") < 0);
        assertEquals("m", tile(at.get("07:00"), "commute").size);
        // 10:55 the meeting grows to medium and takes the first whole row; the pill tile back-fills the half row beside the
        // pin (SPEC.md §4, back-fill).
        assertEquals("notes", at.get("10:55").tiles.get(0).id);
        assertEquals("pills", at.get("10:55").tiles.get(1).id);
        assertEquals("meeting", at.get("10:55").tiles.get(2).id);
        assertEquals("m", tile(at.get("10:55"), "meeting").size);
        // 11:00 rain pushes the weather tile to medium; the water tile no longer fits and waits behind "1 more".
        assertEquals("m", tile(at.get("11:00"), "weather").size);
        assertEquals(1, at.get("11:00").more.size());
        assertEquals("water", at.get("11:00").more.get(0).id);
        assertEquals(6, at.get("11:00").units);
        // 13:40 the research task needs the person and jumps above everything but the pin.
        assertEquals("notes", at.get("13:40").tiles.get(0).id);
        RelevanceCompose.HubTile firstWide = null;
        for (RelevanceCompose.HubTile tl : at.get("13:40").tiles) if (firstWide == null && !"s".equals(tl.size)) firstWide = tl;
        assertEquals("research", firstWide.id);
        assertEquals(97, firstWide.priority);
        assertEquals("The research needs your answer", at.get("13:40").hint.label);
        // 21:00 the Hub is down to three small tiles: one and a half rows.
        assertEquals(3, at.get("21:00").tiles.size());
        assertEquals(3, at.get("21:00").units);
        for (RelevanceCompose.HubTile tl : at.get("21:00").tiles) assertEquals("s", tl.size);
        // Never over budget at any step, and the pin is always first.
        for (Map.Entry<String, RelevanceCompose.HubResult> en : at.entrySet()) {
            assertTrue(en.getKey(), en.getValue().units <= capacity);
            assertEquals(en.getKey(), "notes", en.getValue().tiles.get(0).id);
        }
    }

    static RelevanceCompose.HubTile tile(RelevanceCompose.HubResult r, String id) {
        for (RelevanceCompose.HubTile t : r.tiles) if (t.id.equals(id)) return t;
        throw new AssertionError(id + " not shown: " + r.tiles);
    }

    /** A widget's context at t: its catalog scenario's base and run up to t (or its own events), on the Hub. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> hubDayCtx(Map<String, Object> sc, Map<String, Object> w, double t) {
        Map<String, Object> ctx = new LinkedHashMap<String, Object>();
        Map<String, Object> data = new LinkedHashMap<String, Object>(), upd = new LinkedHashMap<String, Object>();
        List<Object> events = new ArrayList<Object>();
        if (sc != null) {
            Map<String, Object> base = (Map<String, Object>) sc.get("base");
            ctx.putAll(base);
            if (base.get("data") != null) data.putAll((Map<String, Object>) base.get("data"));
            if (base.get("dataUpdated") != null) upd.putAll((Map<String, Object>) base.get("dataUpdated"));
            if (base.get("events") != null) events.addAll((List<Object>) base.get("events"));
            Map<String, Object> run = (Map<String, Object>) sc.get("run");
            if (run.get("data") != null) for (Object o : (List<Object>) run.get("data")) {
                Map<String, Object> d = (Map<String, Object>) o;
                if ((Double) d.get("t") <= t) {
                    data.put((String) d.get("key"), d.get("value"));
                    upd.put((String) d.get("key"), d.get("t"));
                }
            }
            if (run.get("events") != null) for (Object o : (List<Object>) run.get("events")) if ((Double) ((Map<String, Object>) o).get("t") <= t) events.add(o);
        } else {
            ctx.put("tzOffsetMin", 180.0);
            if (w.get("events") != null) for (Object o : (List<Object>) w.get("events")) if ((Double) ((Map<String, Object>) o).get("t") <= t) events.add(o);
        }
        ctx.put("now", t);
        ctx.put("surface", "hub");
        ctx.put("data", data);
        ctx.put("dataUpdated", upd);
        ctx.put("events", events);
        return ctx;
    }

    static final List<String> M = Collections.singletonList("m");

    @Test
    public void hubBackFillPullsTheNextSmallTileIntoAHalfRowHole() {
        // s(90) m(80) m(70) s(60) s(50): s60 comes up beside s90; m tiles never move; s50 stays (one hole, one move).
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("a", "x", S, "s"), hub("b", "x", M, "m"), hub("c", "x", M, "m"),
                hub("d", "y", S, "s"), hub("e", "y", S, "s"));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = 10;
        Map<String, Relex.Verdict> vs = map("a", v(true, 90), "b", v(true, 80), "c", v(true, 70), "d", v(true, 60), "e", v(true, 50));
        assertEquals(Arrays.asList("a", "d", "b", "c", "e"), RelevanceCompose.hub(items, vs, o).ids());
        // Smart off: the person's order as it is.
        o.smart = false;
        assertEquals(Arrays.asList("a", "b", "c", "d", "e"), RelevanceCompose.hub(items, vs, o).ids());
    }

    @Test
    public void hubBackFillNeverLiftsAnUnpinnedTileAboveAPin() {
        // Pins p1 (s), p2 (m), p3 (s): p3 fills the hole after p1; then the unpinned s may not climb into the pins.
        List<RelevanceCompose.HubItem> items = Arrays.asList(hub("p1", "x", S, "s").pinned(true), hub("p2", "x", M, "m").pinned(true),
                hub("p3", "x", S, "s").pinned(true), hub("q", "y", S, "s").pinned(true), hub("w", "y", M, "m").pinned(true),
                hub("a", "z", S, "s"));
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = 10;
        o.pinOrder = Arrays.asList("p1", "p2", "p3", "q", "w");
        Map<String, Relex.Verdict> vs = map("a", v(true, 95));
        // p1 p3 | p2 | q _ | w | a  — q's hole takes no unpinned a.
        assertEquals(Arrays.asList("p1", "p3", "p2", "q", "w", "a"), RelevanceCompose.hub(items, vs, o).ids());
    }

    /** The shared Hub back-fill vectors (vectors/compose-hub.json, SPEC.md §4), as iOS RelevanceComposeTests reads them. */
    @Test
    @SuppressWarnings("unchecked")
    public void hubComposeVectors() throws Exception {
        Map<String, Object> file = RelevanceVectorsTest.json("/relevance/vectors/compose-hub.json");
        List<Object> cases = (List<Object>) file.get("cases");
        assertTrue(cases.size() >= 7);
        int beforeChecked = 0;
        for (Object co : cases) {
            Map<String, Object> c = (Map<String, Object>) co;
            String name = (String) c.get("name");
            List<RelevanceCompose.HubItem> items = new ArrayList<RelevanceCompose.HubItem>();
            for (Object io : (List<Object>) c.get("items")) {
                Map<String, Object> it = (Map<String, Object>) io;
                List<String> sizes = new ArrayList<String>();
                for (Object z : (List<Object>) it.get("sizes")) sizes.add((String) z);
                items.add(hub((String) it.get("id"), (String) it.get("bot"), sizes, (String) it.get("size")).pinned(Boolean.TRUE.equals(it.get("pinned"))).fresh(Boolean.TRUE.equals(it.get("fresh"))));
            }
            Map<String, Relex.Verdict> vs = new java.util.HashMap<String, Relex.Verdict>();
            Map<String, Object> vj = (Map<String, Object>) c.get("verdicts");
            if (vj != null) {
                for (Map.Entry<String, Object> en : vj.entrySet()) {
                    Map<String, Object> x = (Map<String, Object>) en.getValue();
                    Relex.Verdict v = v(Boolean.TRUE.equals(x.get("show")), ((Number) x.get("priority")).intValue());
                    v.size = (String) x.get("size");
                    v.reason = (String) x.get("reason");
                    if (x.get("by") != null) v.by = (String) x.get("by");
                    vs.put(en.getKey(), v);
                }
            }
            RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
            o.capacity = ((Number) c.get("capacity")).intValue();
            o.smart = !Boolean.FALSE.equals(c.get("smart"));
            List<String> pins = new ArrayList<String>();
            for (RelevanceCompose.HubItem it : items) if (it.pinned) pins.add(it.id);
            o.pinOrder = pins;
            Map<String, Object> expect = (Map<String, Object>) c.get("expect");
            RelevanceCompose.HubResult r = RelevanceCompose.hub(items, vs, o);
            assertEquals(name, pairs((List<Object>) expect.get("tiles")), tilePairs(r.tiles));
            assertEquals(name + " units", ((Number) expect.get("units")).intValue(), r.units);
            List<String> more = new ArrayList<String>();
            for (RelevanceCompose.HubTile t : r.more) more.add(t.id);
            assertEquals(name + " more", expect.get("more") != null ? expect.get("more") : Collections.emptyList(), more);
            if (expect.get("hidden") != null) {
                List<String> hidden = new ArrayList<String>();
                for (RelevanceCompose.Hidden h : r.hidden) hidden.add(h.key);
                assertEquals(name + " hidden", expect.get("hidden"), hidden);
            }
            if (c.get("before_backfill") != null) {
                o.backfill = false;
                Object before = c.get("before_backfill");
                List<Object> tiles = before instanceof Map ? (List<Object>) ((Map<String, Object>) before).get("tiles") : (List<Object>) before;
                assertEquals(name + " before back-fill", pairs(tiles), tilePairs(RelevanceCompose.hub(items, vs, o).tiles));
                beforeChecked++;
            }
        }
        assertTrue(beforeChecked >= 1);
    }

    @SuppressWarnings("unchecked")
    static List<String> pairs(List<Object> tiles) {
        List<String> out = new ArrayList<String>();
        for (Object t : tiles) {
            List<Object> p = (List<Object>) t;
            out.add(p.get(0) + ":" + p.get(1));
        }
        return out;
    }

    static List<String> tilePairs(List<RelevanceCompose.HubTile> tiles) {
        List<String> out = new ArrayList<String>();
        for (RelevanceCompose.HubTile t : tiles) out.add(t.id + ":" + t.size);
        return out;
    }
}
