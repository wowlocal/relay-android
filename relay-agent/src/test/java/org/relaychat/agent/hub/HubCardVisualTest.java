package org.relaychat.agent.hub;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The widget's {@code visual} survives the list's round trip and the event copies; its resolution's edges. */
public class HubCardVisualTest {
    private static HubWidget widget(String template, String fields, String visual) {
        JsonObject v = FakeHubPlugin.view("bot", "w", "W", 1);
        if (template != null) v.addProperty("template", template);
        if (fields != null) v.add("fields", JsonParser.parseString(fields));
        if (visual != null) v.add("visual", JsonParser.parseString(visual));
        return HubWidget.fromJson(v);
    }

    @Test
    public void visualRoundTripsAndSurvivesCopies() {
        HubWidget w = widget("stat", "{\"value\":3}", "{\"icon\":\"📦\"}");
        assertEquals("{\"icon\":\"📦\"}", w.visual.toString());
        HubWidget back = HubWidget.fromJson(w.toJson());
        assertEquals(w.visual, back.visual);
        assertEquals(w.visual, w.withData(JsonNull.INSTANCE, null, 2, 1, 5).visual);
        assertEquals(w.visual, w.withMuted(true).visual);
        assertEquals("📦", HubCardVisual.of(w).text);
        assertNull(widget("stat", "{\"value\":3}", null).visual);
        assertNull(widget("stat", "{\"value\":3}", "\"📦\"").visual); // not an object
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":3}", null)));
    }

    @Test
    public void edges() {
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":3}", "{\"icon\":\"   \"}")));
        assertEquals(HubCardVisual.Kind.RING, HubCardVisual.of(widget("stat", "{\"value\":\" 8,5%\"}", "{\"chart\":\"ring\"}")).kind);
        assertEquals(0.085, HubCardVisual.of(widget("stat", "{\"value\":\" 8,5%\"}", "{\"chart\":\"ring\"}")).value, 1e-9);
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":\"abc%\"}", "{\"chart\":\"ring\"}")));
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":true,\"unit\":\"%\"}", "{\"chart\":\"ring\"}")));
        // spark: the first 12 numbers, booleans and strings skipped.
        HubCardVisual s = HubCardVisual.of(widget("stat", "{\"value\":1,\"spark\":[0,true,\"5\",1,2,3,4,5,6,7,8,9,10,11,99]}", "{\"chart\":\"spark\"}"));
        assertEquals(12, s.values.length);
        assertEquals(1.0, s.values[11], 1e-9);
        assertNull(HubCardVisual.of(widget("list", "{\"rows\":[{\"label\":\"a\",\"value\":-1},{\"label\":\"b\",\"value\":0}]}", "{\"chart\":\"bars\"}")));
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":1}", "{\"chart\":\"pie\"}")));
        // Review: a spark over huge numbers stays finite (halved before the range); a blank unit is not "no unit".
        HubCardVisual huge = HubCardVisual.of(widget("stat", "{\"value\":1,\"spark\":[-1e308,1e308,0]}", "{\"chart\":\"spark\"}"));
        for (double v : huge.values) assertTrue(Double.isFinite(v));
        assertNull(HubCardVisual.of(widget("stat", "{\"value\":\"42%\",\"unit\":\" \"}", "{\"chart\":\"ring\"}")));
    }
}
