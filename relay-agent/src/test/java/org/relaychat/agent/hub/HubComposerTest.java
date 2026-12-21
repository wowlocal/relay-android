package org.relaychat.agent.hub;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Before;
import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.relevance.RelevanceCompose;
import org.relaychat.agent.relevance.RelevanceSpec;
import org.relaychat.agent.relevance.Relex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The Hub's arrangement with verdicts (relevance design §2.6, P4; catalog scenario 25). */
public class HubComposerTest {
    private ManualClock clock;
    private HubLayout layout;
    private final List<HubWidget> widgets = new ArrayList<HubWidget>();
    private final Map<String, Relex.Verdict> verdicts = new HashMap<String, Relex.Verdict>();
    private List<String> pins = new ArrayList<String>();
    private long created = 1_000;

    @Before
    public void setUp() {
        clock = new ManualClock(1_796_612_400_000L);
        layout = new HubLayout(new FileStore.Memory(), "relay-hub/a/layout.json", clock);
    }

    private HubWidget add(String bot, String slug, String size, String... sizes) {
        JsonObject o = FakeHubPlugin.view(bot, slug, slug, created++);
        o.addProperty("size", size);
        JsonArray a = new JsonArray();
        for (String s : sizes.length > 0 ? sizes : new String[]{size}) a.add(s);
        o.add("sizes", a);
        HubWidget w = HubWidget.fromJson(o);
        widgets.add(w);
        return w;
    }

    private static Relex.Verdict show(int priority, String size, String reason) {
        Relex.Verdict v = new Relex.Verdict();
        v.show = true;
        v.by = "rule";
        v.priority = priority;
        v.size = size;
        v.reason = reason;
        return v;
    }

    private static Relex.Verdict hide(String reason, Long until) {
        Relex.Verdict v = new Relex.Verdict();
        v.show = false;
        v.by = "rule";
        v.priority = 0;
        v.reason = reason;
        v.until = until;
        return v;
    }

    private void verdict(HubWidget w, Relex.Verdict v) {
        verdicts.put(HubComposer.target(w), v);
    }

    private HubComposer.Plan compose() {
        return compose(Collections.<String, RelevanceCompose.ActiveScene>emptyMap());
    }

    private HubComposer.Plan compose(Map<String, RelevanceCompose.ActiveScene> scenes) {
        HubComposer.Input in = new HubComposer.Input();
        in.widgets = widgets;
        in.nowMs = clock.wallMs();
        in.pins = pins;
        in.layout = layout;
        in.verdicts = verdicts;
        in.scenes = scenes;
        return HubComposer.compose(in);
    }

    private static List<String> slugs(List<HubComposer.Entry> list) {
        List<String> out = new ArrayList<String>();
        for (HubComposer.Entry e : list) out.add(e.widget.slug + ":" + e.size);
        return out;
    }

    @Test
    public void pinsFirstThenPriorityIntoTheBudgetRestBehindMore() {
        HubWidget notes = add("v", "notes", "s");
        HubWidget meeting = add("v", "meeting", "s", "s", "m");
        HubWidget weather = add("v", "weather", "s", "s", "m");
        HubWidget water = add("c", "water", "s");
        HubWidget pills = add("c", "pills", "s");
        pins = Arrays.asList(HubComposer.target(notes));
        verdict(meeting, show(93, "m", "Design review"));
        verdict(weather, show(86, "m", "Rain is likely within three hours"));
        verdict(water, show(80, null, "Time for a glass of water"));
        verdict(pills, show(67, null, "Pills for 5 more days"));
        HubComposer.Plan p = compose();
        // The water tile back-fills the half row beside the pinned notes (SPEC.md §4, back-fill).
        assertEquals(Arrays.asList("notes:s", "water:s", "meeting:m", "weather:m"), slugs(p.tiles));
        assertEquals("pinned", p.tiles.get(0).section);
        assertEquals(Arrays.asList("pills:s"), slugs(p.more));
        assertEquals(6, p.units);
        assertEquals("Design review", p.hintLabel);
    }

    @Test
    public void aCandidateThatDoesNotFitTriesItsSmallerSize() {
        HubWidget a = add("v", "a", "m", "s", "m");
        HubWidget b = add("v", "b", "m", "s", "m");
        HubWidget c = add("v", "c", "m", "s", "m");
        HubWidget d = add("v", "d", "m", "s", "m");
        verdict(a, show(90, "m", "a"));
        verdict(b, show(80, "m", "b"));
        verdict(c, show(70, "m", "c"));
        verdict(d, show(60, "m", "d"));
        HubComposer.Plan p = compose();
        assertEquals(Arrays.asList("a:m", "b:m", "c:m"), slugs(p.tiles));
        assertEquals(1, p.more.size());
    }

    @Test
    public void hiddenWidgetsCarryTheirReasons() {
        HubWidget commute = add("v", "commute", "m", "s", "m");
        HubWidget weather = add("v", "weather", "s");
        verdict(commute, hide("Back on the next weekday at 07:00", 1_796_700_000_000L));
        verdict(weather, show(45, null, null));
        HubComposer.Plan p = compose();
        assertEquals(Arrays.asList("weather:s"), slugs(p.tiles));
        assertEquals(1, p.hidden.size());
        assertEquals("Back on the next weekday at 07:00", p.hidden.get(0).reason);
        assertEquals(Long.valueOf(1_796_700_000_000L), p.hidden.get(0).until);
        assertEquals(commute.id, p.hidden.get(0).widget.id);
    }

    @Test
    public void withoutSpecsTheHubIsTheStaticOneNewWidgetsOnTop() {
        HubWidget a = add("v", "a", "s");
        HubComposer.Plan first = compose();
        layout.setLastShown(first.shownTargets());
        clock.advanceWall(60_000);
        HubWidget b = add("v", "b", "s");
        HubComposer.Plan p = compose();
        assertEquals(Arrays.asList("b:s", "a:s"), slugs(p.tiles));
        assertTrue(p.tiles.get(0).entered);
        assertFalse(p.tiles.get(1).entered);
        assertTrue(p.hintDot);
    }

    @Test
    public void stickinessKeepsTheLastOpensOrderForNearlyEqualPriorities() {
        HubWidget a = add("v", "a", "s");
        HubWidget b = add("v", "b", "s");
        verdict(a, show(70, null, "a"));
        verdict(b, show(72, null, "b"));
        HubComposer.Plan first = compose();
        assertEquals("b", first.tiles.get(0).widget.slug); // both band to 70: the manual order (b is newer) breaks the tie
        layout.setLastShown(Arrays.asList(HubComposer.target(a))); // a was the one shown at the last open
        HubComposer.Plan p = compose();
        assertEquals("a", p.tiles.get(0).widget.slug); // +10 for a: no swap between two opens
        verdict(b, show(95, null, "b"));
        assertEquals("b", compose().tiles.get(0).widget.slug); // a real difference still wins
    }

    @Test
    /** Off is ranking off, not rules off (SPEC.md §4, "Smart Hub off"; owner report 2026-12-21, the rain card). */
    public void smartOffIsThePersonsOrderAndABotsHideStillHides() {
        HubWidget a = add("v", "a", "s");
        HubWidget b = add("v", "b", "s");
        HubWidget c = add("v", "c", "s");
        verdict(a, hide("Дождь не идет", null));
        verdict(b, show(99, "m", "urgent"));
        verdict(c, show(10, null, null));
        layout.setSmart(false);
        HubComposer.Plan p = compose();
        assertFalse(p.smart);
        assertEquals(Arrays.asList("c:s", "b:s"), slugs(p.tiles));
        assertEquals("manual", p.tiles.get(0).section);
        assertEquals(1, p.hidden.size());
        assertEquals("a", p.hidden.get(0).widget.slug);
        assertEquals("Дождь не идет", p.hidden.get(0).reason);
        assertNull(p.hintLabel);
    }

    @Test
    public void personSizeWinsAndMovingIsPinning() {
        HubWidget a = add("v", "a", "s", "s", "m");
        HubWidget b = add("v", "b", "s");
        verdict(a, show(50, null, null));
        verdict(b, show(90, null, "now"));
        layout.setSize(a.id, "m");
        pins = Arrays.asList(HubComposer.target(a));
        HubComposer.Plan p = compose();
        assertEquals(Arrays.asList("a:m", "b:s"), slugs(p.tiles));
        assertTrue(p.tiles.get(0).pinned());
    }

    @Test
    public void mutedAndExpiredWidgetsNeverTakePart() {
        JsonObject o = FakeHubPlugin.view("v", "gone", "gone", created++);
        o.addProperty("expires_at", clock.wallMs() - 1);
        widgets.add(HubWidget.fromJson(o));
        widgets.add(HubWidget.fromJson(FakeHubPlugin.view("m", "quiet", "quiet", created++)).withMuted(true));
        HubWidget keep = add("v", "keep", "s");
        HubComposer.Plan p = compose();
        assertEquals(Arrays.asList("keep:s"), slugs(p.tiles));
        assertTrue(p.hidden.isEmpty());
        assertEquals(keep.id, p.tiles.get(0).widget.id);
    }

    @Test
    public void aScenesSlotsOrderTheBotsWidgetsAndHideTheRest() {
        HubWidget weather = add("v", "weather", "s", "s", "m");
        HubWidget commute = add("v", "commute", "s", "s", "m");
        HubWidget meeting = add("v", "meeting", "s", "s", "m");
        HubWidget task = add("v", "task", "s");
        verdict(weather, show(50, null, null));
        verdict(commute, show(50, null, null));
        verdict(meeting, show(50, null, null));
        verdict(task, show(95, null, "Needs you"));
        Map<String, RelevanceCompose.ActiveScene> scenes = new HashMap<String, RelevanceCompose.ActiveScene>();
        scenes.put("v", new RelevanceCompose.ActiveScene("v", "morning", "Morning", 72, Arrays.asList(
                new RelevanceSpec.Scenes.Slot("weather", "m", null), new RelevanceSpec.Scenes.Slot("commute", "m", null)), null));
        HubComposer.Plan p = compose(scenes);
        assertEquals(Arrays.asList("task:s", "weather:m", "commute:m"), slugs(p.tiles));
        assertEquals(1, p.hidden.size());
        assertEquals("Not part of Morning", p.hidden.get(0).reason);
        assertEquals("scene", p.hidden.get(0).by);
        assertEquals("Morning", p.scenes.get("v"));
    }

    @Test
    public void hubDayCheckpoints() {
        // Catalog scenario 25 (one weekday, six half-row units), its verdicts at each checkpoint.
        HubWidget notes = add("v", "notes", "s");
        HubWidget weather = add("v", "weather", "s", "s", "m");
        HubWidget commute = add("v", "commute", "m", "s", "m");
        HubWidget meeting = add("v", "meeting", "s", "s", "m");
        HubWidget water = add("c", "water", "s");
        HubWidget research = add("s", "research", "s", "s", "m");
        HubWidget pills = add("c", "pills", "s", "s", "m");
        pins = Arrays.asList(HubComposer.target(notes));
        // 07:00: the commute enters at medium size.
        verdict(weather, show(45, null, null));
        verdict(commute, show(78, null, "Weekday morning"));
        verdict(meeting, hide("No meeting within half an hour", null));
        verdict(water, hide("Back at 09:00", null));
        verdict(research, hide("No research running", null));
        verdict(pills, show(67, null, "Pills for 5 more days"));
        HubComposer.Plan p = compose();
        // The pill tile back-fills the half row beside the pinned notes (SPEC.md §4, back-fill).
        assertEquals(Arrays.asList("notes:s", "pills:s", "commute:m", "weather:s"), slugs(p.tiles));
        layout.setLastShown(p.shownTargets());
        // 10:55: the meeting grows to medium and takes the first whole row; a small tile back-fills beside the pin.
        verdict(commute, hide("Back on the next weekday at 07:00", null));
        verdict(meeting, show(93, "m", "Design review"));
        verdict(water, show(80, null, "Time for a glass of water"));
        p = compose();
        assertEquals("meeting:m", firstWide(p));
        assertEquals("s", p.tiles.get(1).size);
        assertTrue(p.more.isEmpty());
        layout.setLastShown(p.shownTargets());
        // 11:00: rain makes the weather medium; something no longer fits and waits behind "1 more".
        verdict(weather, show(84, "m", "Rain is likely within three hours"));
        p = compose();
        // Priorities are banded to 5 (84 → 80): weather and water tie and keep the manual order between them.
        assertEquals("notes:s", slugs(p.tiles).get(0));
        assertEquals("meeting:m", firstWide(p));
        assertTrue(slugs(p.tiles).containsAll(Arrays.asList("weather:m", "water:s")));
        assertEquals(Arrays.asList("pills:s"), slugs(p.more));
        layout.setLastShown(p.shownTargets());
        // 13:40: the research needs the person: above everything but the pin, and the hint's label.
        verdict(meeting, hide("No meeting within half an hour", null));
        verdict(research, show(97, "m", "The research needs your answer"));
        p = compose();
        assertEquals("research:m", firstWide(p));
        assertEquals("pinned", p.tiles.get(0).section);
        assertEquals("The research needs your answer", p.hintLabel);
        layout.setLastShown(p.shownTargets());
        // 21:00: three small tiles.
        verdict(weather, show(45, null, null));
        verdict(water, hide("Back at 09:00", null));
        verdict(research, hide("No research running", null));
        p = compose();
        assertEquals(Arrays.asList("notes:s", "pills:s", "weather:s"), slugs(p.tiles));
        assertEquals(3, p.units);
        assertNull(p.hintLabel);
    }

    /** The first tile on a whole row (M or L): what "takes the top" means once small tiles back-fill beside the pin. */
    static String firstWide(HubComposer.Plan p) {
        for (String t : slugs(p.tiles)) if (!t.endsWith(":s")) return t;
        return null;
    }
}
