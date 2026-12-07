package org.relaychat.agent.hub;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Android's native Hub tiles (docs relay-nav-activity-hub.md §5.2): the model of each template from realistic fields,
 * the clamps and derived values, the fallbacks to a title-only tile, and the per-size plans.
 */
public class HubTemplateTest {
    static HubWidget widget(String template, String fields) {
        JsonObject v = FakeHubPlugin.view("bot", "w", "Widget title", 1);
        if (template != null) v.addProperty("template", template);
        if (fields != null) v.add("fields", JsonParser.parseString(fields));
        return HubWidget.fromJson(v);
    }

    static HubTemplate of(String template, String fields) {
        return HubTemplate.of(widget(template, fields));
    }

    // MARK: the inline Hub's compact card

    @Test
    public void compactLines() {
        assertEquals("3 green", of("stat", "{\"value\":3,\"unit\":\"green\"}").compactLine());
        assertEquals("€1240 left", of("stat", "{\"value\":\"€1240\",\"caption\":\"left\"}").compactLine());
        assertEquals("1.5 L", of("stat", "{\"value\":1.5,\"unit\":\"L\",\"caption\":\"today\"}").compactLine());
        assertEquals("Review · 50%", of("progress", "{\"steps\":[\"Build\",\"Review\",\"Ship\"],\"current\":1}").compactLine());
        assertEquals("80%", of("progress", "{\"percent\":80}").compactLine());
        assertEquals("Staging · green +2", of("list", "{\"rows\":[{\"label\":\"Staging\",\"value\":\"green\"},{\"label\":\"TestFlight\"},"
                + "{\"label\":\"Prod\"}]}").compactLine());
        assertEquals("Milk", of("list", "{\"rows\":[{\"label\":\"Milk\"}]}").compactLine());
        assertEquals("", of(null, null).compactLine());
    }

    @Test
    public void compactLineParityRules() {
        // (b) A progress with only an eta shows the eta.
        HubTemplate eta = of("progress", "{\"eta\":\"5 min\"}");
        assertEquals(HubTemplate.Kind.PROGRESS, eta.kind);
        assertEquals("5 min", eta.compactLine());
        // (e) No space before %, ‰, °, °C, °F; one before any other unit.
        assertEquals("42%", of("stat", "{\"value\":42,\"unit\":\"%\"}").compactLine());
        assertEquals("3‰", of("stat", "{\"value\":3,\"unit\":\"‰\"}").compactLine());
        assertEquals("21°", of("stat", "{\"value\":21,\"unit\":\"°\"}").compactLine());
        assertEquals("18°C", of("stat", "{\"value\":18,\"unit\":\"°C\"}").compactLine());
        assertEquals("64°F", of("stat", "{\"value\":64,\"unit\":\"°F\"}").compactLine());
        assertEquals("18°\u0421", of("stat", "{\"value\":18,\"unit\":\"°\u0421\"}").compactLine()); // a Cyrillic С
        assertEquals("128 мс", of("stat", "{\"value\":128,\"unit\":\"мс\"}").compactLine());
        // (f) Integers in full, other numbers without trailing zeros, never an exponent.
        assertEquals("1200 ms", of("stat", "{\"value\":1200.0,\"unit\":\"ms\"}").compactLine());
        assertEquals("2.5 L", of("stat", "{\"value\":2.50,\"unit\":\"L\"}").compactLine());
        assertEquals("0.000001", of("stat", "{\"value\":1e-6}").compactLine());
        // (g) Values and labels trimmed.
        assertEquals("3 green", of("stat", "{\"value\":\"  3 \",\"unit\":\" green \"}").compactLine());
        assertEquals("Staging · ok", of("list", "{\"rows\":[{\"label\":\"  Staging \",\"value\":\" ok \"}]}").compactLine());
        // (d) Bad rows skipped, at most 4, +N from the valid ones.
        assertEquals("A +3", of("list", "{\"rows\":[{\"label\":\" \"},{\"label\":\"A\"},7,{\"label\":\"B\"},{\"label\":\"C\"},{\"label\":\"D\"},{\"label\":\"E\"}]}").compactLine());
        // (c) An out-of-range current clamps to a step; (a) steps without a percent derive it.
        assertEquals("Ship · 100%", of("progress", "{\"steps\":[\"Build\",\"Test\",\"Ship\"],\"current\":9}").compactLine());
        // (h) An unknown template: fields.title, else the widget's title, else the slug.
        assertEquals("Lights", of("chart", "{\"title\":\"Lights\"}").title);
        assertEquals("Widget title", of("chart", "{}").title);
        JsonObject v = FakeHubPlugin.view("bot", "lamp", "  ", 1);
        v.addProperty("template", "chart");
        assertEquals("lamp", HubTemplate.of(HubWidget.fromJson(v)).title);
    }

    @Test
    public void compactLinesSurviveExtremeNumbers() {
        // JSON has no NaN or Infinity literals (a lenient parser reads them as strings), but 1e400 reads as an
        // infinite double: huge, negative-huge and infinite numbers clamp (progress) or are written out (stat), never
        // an exception.
        assertEquals("100%", of("progress", "{\"percent\":1e20}").compactLine());
        assertEquals("0%", of("progress", "{\"percent\":-1e20}").compactLine());
        assertEquals("100%", of("progress", "{\"percent\":1e400}").compactLine());
        assertEquals("0%", of("progress", "{\"percent\":-1e400}").compactLine());
        // NaN (a string here) is no percent: a title-only tile.
        assertEquals(HubTemplate.Kind.TITLE, of("progress", "{\"percent\":NaN}").kind);
        assertEquals("", of("progress", "{\"percent\":NaN}").compactLine());
        assertEquals("Ship · 100%", of("progress", "{\"steps\":[\"Build\",\"Ship\"],\"current\":1e20}").compactLine());
        assertEquals("Build · 0%", of("progress", "{\"steps\":[\"Build\",\"Ship\"],\"current\":-1e20}").compactLine());
        assertEquals("Ship · 100%", of("progress", "{\"steps\":[\"Build\",\"Ship\"],\"current\":1e400}").compactLine());
        assertEquals(-1, of("progress", "{\"steps\":[\"Build\",\"Ship\"],\"current\":NaN}").current);
        assertEquals("100000000000000000000 L", of("stat", "{\"value\":1e20,\"unit\":\"L\"}").compactLine());
        assertEquals("-100000000000000000000", of("stat", "{\"value\":-1e20}").compactLine());
        // An infinite stat value is no value: a title-only tile; an infinite delta is dropped.
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "{\"value\":1e400}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "{\"value\":-1e400}").kind);
        HubTemplate t = of("stat", "{\"value\":3,\"delta\":1e400}");
        assertNull(t.delta);
        assertNull(t.trend);
    }

    // MARK: stat

    @Test
    public void statWithNumbers() {
        HubTemplate t = of("stat", "{\"title\":\"Water\",\"value\":1.5,\"unit\":\"L\",\"caption\":\"today\",\"delta\":0.25,"
                + "\"spark\":[1,1.2,1.5],\"tone\":\"ok\"}");
        assertEquals(HubTemplate.Kind.STAT, t.kind);
        assertEquals("Water", t.title);
        assertEquals(HubTemplate.Tone.OK, t.tone);
        assertEquals("1.5", t.value);
        assertEquals("L", t.unit);
        assertEquals("today", t.caption);
        assertEquals("+0.25", t.delta);
        assertEquals("up", t.trend); // derived from the delta's sign
        assertArrayEquals(new double[]{1, 1.2, 1.5}, t.spark, 0);
    }

    @Test
    public void statWithStrings() {
        HubTemplate t = of("stat", "{\"value\":\"12 °C\",\"delta\":\"-2°\",\"caption\":\"Berlin\"}");
        assertEquals("12 °C", t.value);
        assertEquals("-2°", t.delta);
        assertNull(t.trend); // not derived from a string
        assertEquals("Widget title", t.title);
        assertEquals(HubTemplate.Tone.NEUTRAL, t.tone);
        assertEquals(0, t.spark.length);
        assertNull(t.unit);
    }

    @Test
    public void numbersAreFormattedWithoutATrailingZero() {
        assertEquals("3", of("stat", "{\"value\":3.0}").value);
        assertEquals("1200", of("stat", "{\"value\":1200}").value);
        assertEquals("-1.5", of("stat", "{\"value\":1,\"delta\":-1.5}").delta);
        assertEquals("+3", of("stat", "{\"value\":1,\"delta\":3}").delta);
        assertEquals("0", of("stat", "{\"value\":1,\"delta\":0}").delta);
        assertEquals("flat", of("stat", "{\"value\":1,\"delta\":0}").trend);
        assertEquals("down", of("stat", "{\"value\":1,\"delta\":-2}").trend);
        assertEquals("0.1", HubTemplate.format(0.1));
        assertEquals("12.3", HubTemplate.format(12.30));
        assertEquals("-0.005", HubTemplate.format(-0.005));
        assertEquals("100000000000000000000", HubTemplate.format(1e20));
    }

    @Test
    public void statTrendGivenWinsAndBadValuesAreIgnored() {
        assertEquals("flat", of("stat", "{\"value\":1,\"delta\":5,\"trend\":\"flat\"}").trend);
        assertEquals("up", of("stat", "{\"value\":1,\"delta\":5,\"trend\":\"sideways\"}").trend);
        assertNull(of("stat", "{\"value\":1,\"trend\":7}").trend);
        assertEquals(HubTemplate.Tone.NEUTRAL, of("stat", "{\"value\":1,\"tone\":\"loud\"}").tone);
        assertEquals(HubTemplate.Tone.BAD, of("stat", "{\"value\":1,\"tone\":\"BAD\"}").tone);
        assertNull(of("stat", "{\"value\":1,\"unit\":5,\"caption\":\"  \"}").unit);
        assertNull(of("stat", "{\"value\":1,\"unit\":5,\"caption\":\"  \"}").caption);
        assertEquals("Widget title", of("stat", "{\"value\":1,\"title\":\"\"}").title);
    }

    @Test
    public void sparkKeepsTheLast12Numbers() {
        HubTemplate t = of("stat", "{\"value\":1,\"spark\":[0,1,2,3,4,5,6,\"x\",7,8,9,10,11,12,13,null]}");
        assertEquals(12, t.spark.length);
        assertEquals(2.0, t.spark[0], 0);
        assertEquals(13.0, t.spark[11], 0);
        assertEquals(0, of("stat", "{\"value\":1,\"spark\":\"1,2\"}").spark.length);
    }

    @Test
    public void statWithoutValueIsTitleOnly() {
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "{\"caption\":\"x\"}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "{\"value\":true}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "{\"value\":{}}").kind);
        HubTemplate t = of("stat", "{\"value\":\"\",\"title\":\"Fields title\",\"tone\":\"warn\"}");
        assertEquals(HubTemplate.Kind.TITLE, t.kind);
        assertEquals("Fields title", t.title);
        assertEquals(HubTemplate.Tone.WARN, t.tone);
    }

    @Test
    public void statPlans() {
        HubTemplate full = of("stat", "{\"value\":3,\"unit\":\"km\",\"caption\":\"run\",\"delta\":1,\"spark\":[1,2]}");
        HubTemplate.Plan s = full.plan("s");
        assertTrue(s.showUnit);
        assertTrue(s.showDelta);
        assertFalse(s.showCaption); // the delta takes the line
        assertNull(s.caption);
        assertFalse(s.showSpark);
        HubTemplate.Plan m = full.plan("m");
        assertTrue(m.showUnit);
        assertTrue(m.showDelta);
        assertTrue(m.showCaption);
        assertEquals("run", m.caption);
        assertTrue(m.showSpark);
        HubTemplate noDelta = of("stat", "{\"value\":3,\"caption\":\"run\",\"spark\":[1]}");
        assertTrue(noDelta.plan("s").showCaption);
        assertFalse(noDelta.plan("s").showDelta);
        assertFalse(noDelta.plan("s").showUnit);
        assertFalse(noDelta.plan("m").showSpark); // one point is not a line
        // Unknown sizes plan as small.
        assertFalse(full.plan("xl").showSpark);
    }

    // MARK: progress

    @Test
    public void progressWithStepsDerivesPercent() {
        HubTemplate t = of("progress", "{\"title\":\"Order\",\"steps\":[\"Paid\",\"Packed\",\"Shipped\",\"Delivered\"],\"current\":2,"
                + "\"eta\":\"Tomorrow\",\"caption\":\"DHL\",\"tone\":\"info\"}");
        assertEquals(HubTemplate.Kind.PROGRESS, t.kind);
        assertEquals(Arrays.asList("Paid", "Packed", "Shipped", "Delivered"), t.steps);
        assertEquals(2, t.current);
        assertEquals(200.0 / 3, t.percent, 1e-9);
        assertFalse(t.percentGiven);
        assertEquals("67%", t.percentText());
        assertEquals("Tomorrow", t.eta);
        assertEquals(HubTemplate.Tone.INFO, t.tone);
    }

    @Test
    public void progressClamps() {
        HubTemplate t = of("progress", "{\"steps\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\"],\"current\":9,\"percent\":140}");
        assertEquals(6, t.steps.size());
        assertEquals(5, t.current);
        assertEquals(100.0, t.percent, 0);
        assertTrue(t.percentGiven);
        assertEquals(0, of("progress", "{\"steps\":[\"a\",\"b\"],\"current\":-3}").current);
        assertEquals(0.0, of("progress", "{\"percent\":-5}").percent, 0);
        // A current without steps is none; one step and a current: no derived percent.
        assertEquals(-1, of("progress", "{\"percent\":10,\"current\":1}").current);
        assertNull(of("progress", "{\"steps\":[\"only\"],\"current\":0}").percent);
        // Steps that are not strings are skipped; a number is a label.
        assertEquals(Arrays.asList("x", "2"), of("progress", "{\"steps\":[\"x\",{},2,null]}").steps);
        // Steps without a current: no percent, no current.
        HubTemplate dots = of("progress", "{\"steps\":[\"a\",\"b\",\"c\"]}");
        assertEquals(-1, dots.current);
        assertNull(dots.percent);
    }

    @Test
    public void progressWithNothingToDrawIsTitleOnly() {
        // An eta alone is something to show (the compact card's line, parity 2026-12-07 b): a progress.
        assertEquals(HubTemplate.Kind.PROGRESS, of("progress", "{\"eta\":\"soon\"}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("progress", "{}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("progress", "{\"steps\":[],\"percent\":\"50\"}").kind);
    }

    @Test
    public void progressPlans() {
        HubTemplate stepped = of("progress", "{\"steps\":[\"Paid\",\"Packed\",\"Shipped\"],\"current\":1,\"eta\":\"Fri\",\"caption\":\"DHL\"}");
        HubTemplate.Plan s = stepped.plan("s");
        assertTrue(s.showSteps); // the bot gave steps, no percent: dots
        assertFalse(s.showStepLabels);
        assertFalse(s.showBar);
        assertTrue(s.showEta); // the eta at the right of the step label, as iOS
        assertTrue(s.showCaption);
        assertEquals("DHL", s.caption); // the bot's caption; the step label is the main line
        HubTemplate.Plan m = stepped.plan("m");
        assertTrue(m.showSteps);
        assertTrue(m.showStepLabels);
        assertTrue(m.showBar); // the derived percent
        assertTrue(m.showEta);
        assertEquals("DHL · Fri", m.caption);

        HubTemplate bar = of("progress", "{\"percent\":40,\"caption\":\"Uploading\"}");
        HubTemplate.Plan bs = bar.plan("s");
        assertTrue(bs.showBar);
        assertFalse(bs.showSteps);
        assertEquals("Uploading", bs.caption);
        HubTemplate.Plan bm = bar.plan("m");
        assertTrue(bm.showBar);
        assertFalse(bm.showSteps);
        assertFalse(bm.showEta);
        assertEquals("Uploading", bm.caption);

        HubTemplate both = of("progress", "{\"steps\":[\"a\",\"b\"],\"percent\":75,\"eta\":\"5 min\"}");
        assertTrue(both.plan("s").showBar); // a given percent: the bar
        assertFalse(both.plan("s").showSteps);
        assertFalse(both.plan("s").showCaption); // no caption
        assertTrue(both.plan("s").showEta);
        HubTemplate parcel = of("progress", "{\"title\":\"Parcel\",\"steps\":[\"Packed\",\"Out for delivery\",\"Delivered\"],"
                + "\"current\":1,\"caption\":\"1 stop away\",\"eta\":\"About 15 min\"}");
        HubTemplate.Plan ps = parcel.plan("s"); // the real-model run: the update must show on s
        assertTrue(ps.showSteps);
        assertTrue(ps.showEta);
        assertEquals("1 stop away", ps.caption);
        assertEquals("5 min", both.plan("m").caption);
    }

    // MARK: list

    @Test
    public void listRows() {
        HubTemplate t = of("list", "{\"title\":\"Servers\",\"rows\":[{\"label\":\"api\",\"value\":\"up\",\"state\":\"ok\"},"
                + "{\"label\":\"db\",\"value\":99.9,\"state\":\"warn\"},{\"label\":\"cdn\"},{\"value\":\"no label\"},"
                + "\"junk\",{\"label\":\"queue\",\"value\":3,\"state\":\"weird\"},{\"label\":\"fifth\"}]}");
        assertEquals(HubTemplate.Kind.LIST, t.kind);
        assertEquals("Servers", t.title);
        assertEquals(4, t.rows.size());
        assertEquals("api", t.rows.get(0).label);
        assertEquals("up", t.rows.get(0).value);
        assertEquals(HubTemplate.Tone.OK, t.rows.get(0).state);
        assertEquals("99.9", t.rows.get(1).value);
        assertEquals(HubTemplate.Tone.WARN, t.rows.get(1).state);
        assertNull(t.rows.get(2).value);
        assertNull(t.rows.get(2).state);
        assertEquals("queue", t.rows.get(3).label);
        assertEquals("3", t.rows.get(3).value);
        assertNull(t.rows.get(3).state);
    }

    @Test
    public void listWithoutRowsIsTitleOnly() {
        assertEquals(HubTemplate.Kind.TITLE, of("list", "{}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("list", "{\"rows\":[]}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("list", "{\"rows\":[{\"value\":1}]}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("list", "{\"rows\":{\"label\":\"a\"}}").kind);
    }

    @Test
    public void listPlans() {
        HubTemplate four = of("list", "{\"rows\":[{\"label\":\"a\"},{\"label\":\"b\"},{\"label\":\"c\"},{\"label\":\"d\"}]}");
        assertEquals(2, four.plan("s").maxRows);
        assertEquals(1, four.plan("s").columns);
        assertEquals(4, four.plan("m").maxRows);
        assertEquals(2, four.plan("m").columns);
        HubTemplate three = of("list", "{\"rows\":[{\"label\":\"a\"},{\"label\":\"b\"},{\"label\":\"c\"}]}");
        assertEquals(3, three.plan("m").maxRows);
        assertEquals(2, three.plan("m").columns);
        HubTemplate two = of("list", "{\"rows\":[{\"label\":\"a\"},{\"label\":\"b\"}]}");
        assertEquals(2, two.plan("m").maxRows);
        assertEquals(1, two.plan("m").columns);
        HubTemplate one = of("list", "{\"rows\":[{\"label\":\"a\"}]}");
        assertEquals(1, one.plan("s").maxRows);
        assertEquals(1, one.plan("m").columns);
        assertFalse(one.plan("m").showCaption);
    }

    // MARK: title-only

    @Test
    public void rawHtmlAndUnknownTemplatesAreTitleOnly() {
        HubTemplate raw = of(null, null);
        assertEquals(HubTemplate.Kind.TITLE, raw.kind);
        assertEquals("Widget title", raw.title);
        assertEquals(HubTemplate.Kind.TITLE, of(null, "{\"value\":3}").kind); // fields without a template
        assertEquals(HubTemplate.Kind.TITLE, of("stat", null).kind); // a template without fields
        assertEquals(HubTemplate.Kind.TITLE, of("chart", "{\"value\":3}").kind);
        assertEquals(HubTemplate.Kind.TITLE, of("stat", "[1,2]").kind); // fields not an object
        HubTemplate.Plan p = raw.plan("m");
        assertEquals(0, p.maxRows);
        assertFalse(p.showCaption || p.showSpark || p.showSteps || p.showEta || p.showDelta || p.showUnit || p.showBar);
    }

    @Test
    public void templateFallsBackToDataWhenFieldsAreAbsent() {
        JsonObject v = FakeHubPlugin.view("bot", "w", "Widget title", 1);
        v.addProperty("template", "stat");
        v.add("data", JsonParser.parseString("{\"value\":7,\"unit\":\"km\"}"));
        HubTemplate t = HubTemplate.of(HubWidget.fromJson(v));
        assertEquals(HubTemplate.Kind.STAT, t.kind);
        assertEquals("7", t.value);
        assertEquals("km", t.unit);
        // Fields win over data.
        v.add("fields", JsonParser.parseString("{\"value\":8}"));
        assertEquals("8", HubTemplate.of(HubWidget.fromJson(v)).value);
        // Data that is not an object: title only.
        v.remove("fields");
        v.add("data", JsonParser.parseString("[1,2]"));
        assertEquals(HubTemplate.Kind.TITLE, HubTemplate.of(HubWidget.fromJson(v)).kind);
        // A raw html widget (no template) with object data stays title only.
        v.remove("template");
        v.add("data", JsonParser.parseString("{\"value\":7}"));
        assertEquals(HubTemplate.Kind.TITLE, HubTemplate.of(HubWidget.fromJson(v)).kind);
    }

    @Test
    public void tones() {
        assertEquals(HubTemplate.Tone.NEUTRAL, HubTemplate.Tone.of(null));
        assertEquals(HubTemplate.Tone.NEUTRAL, HubTemplate.Tone.of("neutral"));
        assertEquals(HubTemplate.Tone.OK, HubTemplate.Tone.of("ok"));
        assertEquals(HubTemplate.Tone.WARN, HubTemplate.Tone.of("warn"));
        assertEquals(HubTemplate.Tone.BAD, HubTemplate.Tone.of("bad"));
        assertEquals(HubTemplate.Tone.INFO, HubTemplate.Tone.of(" info "));
        assertEquals(HubTemplate.Tone.NEUTRAL, HubTemplate.Tone.of("pink"));
    }

    // MARK: facts (raw html, no template)

    static HubWidget raw(String data) {
        JsonObject v = FakeHubPlugin.view("bot", "w", "Notes", 1);
        v.add("data", JsonParser.parseString(data));
        return HubWidget.fromJson(v);
    }

    @Test
    public void factsPreferTheValueKeys() {
        assertEquals("[Call the plumber]", HubTemplate.facts(raw("{\"text\":\"Call the plumber\"}"), 2).toString());
        // Preferred keys first (without their key), then the others as "key: value"; one level down counts.
        assertEquals("[needs_you, done: 3]", HubTemplate.facts(raw("{\"task\":{\"done\":3,\"state\":\"needs_you\"}}"), 2).toString());
        assertEquals("[rain 3h: 0.7]", HubTemplate.facts(raw("{\"weather\":{\"rain_3h\":0.7}}"), 2).toString());
        assertEquals("[24]", HubTemplate.facts(raw("{\"eta\":24}"), 2).toString());
        assertEquals("[glasses: 2, cold: yes]", HubTemplate.facts(raw("{\"glasses\":2,\"cold\":true,\"tone\":\"ok\",\"x\":1}"), 2).toString());
        // The tile's title is not repeated; nothing scalar, nothing shown.
        assertEquals("[Design review]", HubTemplate.facts(raw("{\"title\":\"Notes\",\"next\":{\"title\":\"Design review\"}}"), 1).toString());
        assertTrue(HubTemplate.facts(raw("{\"list\":[1,2],\"deep\":{\"deeper\":{\"x\":1}}}"), 2).isEmpty());
        assertTrue(HubTemplate.facts(raw("[1,2]"), 2).isEmpty());
    }
}
