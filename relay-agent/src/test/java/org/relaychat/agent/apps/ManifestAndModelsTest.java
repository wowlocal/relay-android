package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The device-side relay.json parser against widgets_test.go and iOS {@code RelayAppManifest.parse}; models. */
public class ManifestAndModelsTest {
    static final Set<String> FILES = new HashSet<String>(Arrays.asList("index.html", "widget.html", "log.html", "notes.txt"));

    static AppManifest.Parsed parse(String json) {
        return AppManifest.parse(Util.utf8(json), FILES);
    }

    @Test
    public void acceptsWhatThePluginAccepts() {
        // widgets_test.go TestWidgetManifestAccepted, verbatim manifest.
        AppManifest.Parsed p = parse("{\"widgets\": [\n"
                + "{\"id\": \"today\", \"name\": \"Water today\", \"entry\": \"widget.html\", \"sizes\": [\"m\", \"s\"], \"default\": \"s\", \"open\": \"/#today\"},\n"
                + "{\"id\": \"log\", \"entry\": \"/log.html\", \"sizes\": [\"s\"], \"interactive\": true, \"future_key\": 1}\n"
                + "], \"something_else\": true}");
        assertTrue(p.problems.isEmpty());
        assertEquals(2, p.manifest.widgets.size());
        AppManifest.Widget first = p.manifest.widgets.get(0);
        assertEquals("today", first.id);
        assertEquals("Water today", first.name);
        assertEquals(AppManifest.Size.S, first.defaultSize);
        assertEquals("/#today", first.open);
        assertEquals("sizes small to large", Arrays.asList(AppManifest.Size.S, AppManifest.Size.M), first.sizes);
        assertFalse(first.interactive);
        AppManifest.Widget second = p.manifest.widgets.get(1);
        assertEquals("log", second.name);
        assertEquals("log.html", second.entry);
        assertEquals(AppManifest.Size.S, second.defaultSize);
        assertEquals("/", second.open);
        assertTrue(second.interactive);
        // No widgets key: none, no problem (TestWidgetManifestAccepted's {"name": "x"}).
        assertTrue(parse("{\"name\": \"x\"}").manifest.widgets.isEmpty());
        assertTrue(parse("{\"name\": \"x\"}").problems.isEmpty());
        // The plugin trims entry, sizes, default and open (widgets.go): so does the device (iOS did not).
        AppManifest.Parsed trimmed = parse("{\"widgets\":[{\"id\":\"a\",\"entry\":\" widget.html \",\"sizes\":[\" S \"],\"default\":\" s\",\"open\":\" /x \"}]}");
        assertTrue(trimmed.problems.toString(), trimmed.problems.isEmpty());
        assertEquals("widget.html", trimmed.manifest.widgets.get(0).entry);
        assertEquals("/x", trimmed.manifest.widgets.get(0).open);
    }

    @Test
    public void skipsWhatTheDeviceCannotUse() {
        // The cases of widgets_test.go TestWidgetManifestRejected: the plugin refuses the push; the device skips the
        // widget (iOS) and keeps the good ones.
        assertEquals("[relay.json is not a JSON object]", parse("not json").problems.toString());
        assertEquals("[widgets must be a list]", parse("{\"widgets\": {\"id\": \"x\"}}").problems.toString());
        String good = "{\"id\": \"ok\", \"entry\": \"widget.html\", \"sizes\": [\"s\"]}";
        String[][] cases = {
                {"{\"entry\": \"widget.html\", \"sizes\": [\"s\"]}", "widgets[0].id must be 1 to 30 of a-z, 0-9 and -"},
                {"{\"id\": \"Today\", \"entry\": \"widget.html\", \"sizes\": [\"s\"]}", "widgets[0].id must be 1 to 30"},
                {"{\"id\": \"a\", \"sizes\": [\"s\"]}", "widgets[0].entry is required"},
                {"{\"id\": \"a\", \"entry\": \"missing.html\", \"sizes\": [\"s\"]}", "widgets[0].entry missing.html is not in the files"},
                {"{\"id\": \"a\", \"entry\": \"widget.html\"}", "widgets[0].sizes needs at least one"},
                {"{\"id\": \"a\", \"entry\": \"widget.html\", \"sizes\": [\"xl\"]}", "widgets[0].sizes must be among s, m, l"},
        };
        for (String[] c : cases) {
            AppManifest.Parsed p = parse("{\"widgets\": [" + c[0] + ", " + good + "]}");
            assertTrue(c[0] + " → " + p.problems, p.problems.size() >= 1 && p.problems.get(0).startsWith(c[1]));
            assertEquals(c[0], "ok", p.manifest.widgets.get(p.manifest.widgets.size() - 1).id);
            assertNull(c[0], p.manifest.widget("a"));
        }
        // Repairable: a duplicate size, a default it does not have, interactive not a bool.
        AppManifest.Parsed p = parse("{\"widgets\": [{\"id\": \"a\", \"entry\": \"widget.html\", \"sizes\": [\"s\", \"s\"], \"default\": \"l\", \"interactive\": \"yes\"}]}");
        assertEquals(1, p.manifest.widgets.size());
        assertEquals(AppManifest.Size.S, p.manifest.widgets.get(0).defaultSize);
        assertFalse(p.manifest.widgets.get(0).interactive);
        assertEquals(2, p.problems.size());
        // An id twice: the second is skipped.
        p = parse("{\"widgets\": [" + good + "," + good + "]}");
        assertEquals("[widgets[1].id ok is used twice]", p.problems.toString());
        // At most 4.
        StringBuilder five = new StringBuilder("{\"widgets\": [");
        for (int i = 0; i < 5; i++) five.append(i > 0 ? "," : "").append("{\"id\": \"w").append(i).append("\", \"entry\": \"widget.html\", \"sizes\": [\"s\"]}");
        p = parse(five + "]}");
        assertEquals(4, p.manifest.widgets.size());
        assertEquals("[an app has at most 4 widgets]", p.problems.toString());
        // Long names are cut at 40, an open without / gets one.
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 50; i++) name.append('n');
        p = parse("{\"widgets\": [{\"id\": \"a\", \"name\": \"" + name + "\", \"entry\": \"widget.html\", \"sizes\": [\"s\"], \"open\": \"#x\"}]}");
        assertEquals(40, p.manifest.widgets.get(0).name.length());
        assertEquals("/#x", p.manifest.widgets.get(0).open);
    }

    @Test
    public void snapshotDecodesBase64AndReadsItsManifestOnce() {
        JsonObject files = new JsonObject();
        files.addProperty("index.html", Util.base64Encode(Util.utf8("<p>hi")));
        files.addProperty("img.bin", Util.base64Encode(new byte[]{0, (byte) 255, 1}));
        files.addProperty("relay.json", Util.base64Encode(Util.utf8("{\"widgets\":[{\"id\":\"a\",\"entry\":\"index.html\",\"sizes\":[\"l\"]}]}")));
        JsonObject o = new JsonObject();
        o.addProperty("id", "v3");
        o.addProperty("app", "water");
        o.add("files", files);
        AppSnapshot s = AppSnapshot.decode(Util.toBytes(o));
        assertNotNull(s);
        assertEquals("v3", s.version);
        assertArrayEquals(new byte[]{0, (byte) 255, 1}, s.files.get("img.bin"));
        assertEquals(1, s.manifest().widgets.size());
        assertTrue(s.manifest() == s.manifest());
        files.addProperty("bad", "%%%");
        assertNull(AppSnapshot.decode(Util.toBytes(o)));
        assertNull(AppSnapshot.decode(Util.utf8("[]")));
    }

    @Test
    public void base64RoundTrips() {
        for (int n = 0; n < 40; n++) {
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) b[i] = (byte) (i * 37 + 5);
            assertArrayEquals(b, Util.base64Decode(Util.base64Encode(b)));
        }
        assertArrayEquals(Util.utf8("hello"), Util.base64Decode("aGVs\nbG8="));
    }

    @Test
    public void dataIndexAsIOS() {
        AppData d = AppData.decode(Util.utf8("{\"etag\":\"e\\\"1\",\"updated_at\":5,\"items\":{"
                + "\"z\":{\"value\":{\"a\":null,\"b\":[1,2.5]},\"updated_at\":4},"
                + "\"a\":{\"value\":\"<x>\",\"updated_at\":3},"
                + "\"n\":{\"value\":null,\"updated_at\":2},"
                + "\"skip\":{\"updated_at\":1}}}"));
        assertEquals(Arrays.asList("a", "n", "z"), d.keys());
        assertEquals("{\"etag\":\"e\\\"1\",\"updated_at\":5,\"items\":{\"a\":{\"value\":\"<x>\",\"updated_at\":3},"
                + "\"n\":{\"value\":null,\"updated_at\":2},\"z\":{\"value\":{\"a\":null,\"b\":[1,2.5]},\"updated_at\":4}}}",
                Util.string(d.indexJson()));
        assertNull(AppData.decode(Util.utf8("nope")));
    }

    @Test
    public void summaryAndAge() {
        JsonObject o = new JsonObject();
        o.addProperty("id", "water");
        o.addProperty("name", "Water");
        o.addProperty("bot_username", "water-bot");
        o.addProperty("head", "");
        AppSummary s = AppSummary.fromJson(o);
        assertNull(s.headVersion());
        assertEquals("water-bot", s.botName());
        assertEquals("v2", s.withHead("v2").headVersion());
        assertEquals("e9", s.withData("e9", 7).dataEtag);
        o.addProperty("id", "Bad ID");
        assertNull(AppSummary.fromJson(o));
        long now = 10_000_000;
        assertEquals("now", AppSummary.age(now - 44_000, now));
        assertEquals("1m", AppSummary.age(now - 50_000, now));
        assertEquals("5m", AppSummary.age(now - 300_000, now));
        assertEquals("3h", AppSummary.age(now - 3 * 3600_000 - 1, now));
        assertEquals("2d", AppSummary.age(now - 2 * 86400_000L, now));
    }
}
