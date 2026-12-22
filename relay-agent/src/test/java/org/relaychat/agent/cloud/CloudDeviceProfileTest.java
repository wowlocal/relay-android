package org.relaychat.agent.cloud;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;

/** The device profile the cloud engine gets: ordinary device emulation only, nothing about the hardware. */
public class CloudDeviceProfileTest {
    @Test
    public void transfersCssSizeWithoutRoundingItToTheNativeView() {
        JsonObject css = JsonParser.parseString("{\"width\":412,\"height\":720}").getAsJsonObject();
        assertEquals(css, CloudDeviceProfile.viewport(css, 411, 719));
        css.addProperty("height", 0);
        assertEquals(JsonParser.parseString("{\"width\":411,\"height\":719}"), CloudDeviceProfile.viewport(css, 411, 719));
    }

    @Test
    public void malformedOptionalFieldsCannotChangeTheBrowserContext() {
        assertNull(CloudDeviceProfile.collect(JsonParser.parseString("{\"ua\":true}")));
        assertNull(CloudDeviceProfile.collect(JsonParser.parseString("{\"ua\":\"line\\nbreak\"}")));
        JsonObject out = CloudDeviceProfile.collect(JsonParser.parseString(
                "{\"ua\":\"Test\",\"languages\":[false,\"\",\"en\\n\"],\"tz\":7,\"screen\":{\"width\":\"390\",\"height\":844},\"dpr\":true}"));
        assertEquals(JsonParser.parseString("{\"ua\":\"Test\"}"), out);
    }

    @Test
    public void aMissingOptionalAssetLeavesTheDumpAlone() {
        assertEquals("", CloudDeviceProfile.attachToDump(null));
    }

    @Test
    public void keepsOnlyTheEmulationFields() {
        JsonObject out = CloudDeviceProfile.collect(JsonParser.parseString("{\"ua\":\"Mozilla/5.0 (Linux; Android 16) Mobile\","
                + "\"languages\":[\"ru-RU\",\"ru\",\"en-US\",\"en\",\"de\"],\"tz\":\"Europe/Moscow\",\"screen\":{\"width\":412,\"height\":915},"
                + "\"dpr\":2.625,\"gl\":{\"renderer\":\"Adreno\"},\"hardwareConcurrency\":8,\"deviceMemory\":8,\"plugins\":[],"
                + "\"uad\":{\"model\":\"Pixel\"},\"worker\":{},\"platform\":\"Linux armv81\"}"));
        assertEquals(new HashSet<String>(Arrays.asList("ua", "languages", "tz", "screen", "dpr")), out.keySet());
        assertEquals(4, out.getAsJsonArray("languages").size());
        assertEquals("Europe/Moscow", out.get("tz").getAsString());
        assertEquals(412, out.getAsJsonObject("screen").get("width").getAsInt());
        assertEquals(2.625, out.get("dpr").getAsDouble(), 1e-9);
    }

    @Test
    public void noUserAgentNoProfileAndBadValuesDropped() {
        assertNull(CloudDeviceProfile.collect(null));
        assertNull(CloudDeviceProfile.collect(JsonParser.parseString("{\"tz\":\"Europe/Moscow\"}")));
        JsonObject out = CloudDeviceProfile.collect(JsonParser.parseString(
                "{\"ua\":\"UA\",\"screen\":{\"width\":9,\"height\":9},\"dpr\":40,\"tz\":\"\"}"));
        assertEquals("UA", out.get("ua").getAsString());
        assertFalse(out.has("screen") || out.has("dpr") || out.has("tz") || out.has("languages"));
    }
}
