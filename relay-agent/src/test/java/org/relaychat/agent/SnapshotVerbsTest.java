package org.relaychat.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Offscreen snapshots in the session (docs/relay-widget-snapshot.md; iOS AgentBrowserSessionSnapshots): claimed with the
 * features that say so, no permission, no page, no queue, nothing shown; only the app's own bot; the PNG and the report
 * go back; chat widgets are not run on Android.
 */
public class SnapshotVerbsTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    static final class Apps extends AppVerbsTest.Apps {
        final AtomicInteger widgetCalls = new AtomicInteger();
        final AtomicInteger pageCalls = new AtomicInteger();
        volatile String lastWidget, lastSize, lastPath;
        volatile boolean[] lastDarks;
        volatile boolean lastFull;

        Apps(Fakes.Screens screens) {
            super(screens);
        }

        @Override
        public AgentHost.Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, long timeoutMs) {
            widgetCalls.incrementAndGet();
            lastWidget = widget;
            lastSize = size;
            lastDarks = darks;
            JsonObject report = new JsonObject();
            JsonArray widgets = new JsonArray();
            JsonObject w = new JsonObject();
            w.addProperty("id", "today");
            w.addProperty("size", "s");
            w.addProperty("rendered", true);
            w.addProperty("ready", "signal");
            w.addProperty("ready_ms", 30);
            w.add("errors", new JsonArray());
            widgets.add(w);
            report.add("widgets", widgets);
            return new AgentHost.Snapshot(PNG, 400, 300, report);
        }

        @Override
        public AgentHost.Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs) {
            pageCalls.incrementAndGet();
            lastPath = path;
            lastDarks = darks;
            lastFull = full;
            JsonObject report = new JsonObject();
            JsonObject page = new JsonObject();
            page.addProperty("rendered", true);
            page.addProperty("title", "Counter");
            report.add("page", page);
            return new AgentHost.Snapshot(PNG, 600, 900, report);
        }
    }

    private Fakes.Device device(FakePlugin plugin, Apps[] apps) {
        Fakes.Device d = new Fakes.Device("snap-" + devices.size(), plugin);
        apps[0] = new Apps(d.screens);
        d.session.setApps(apps[0]);
        devices.add(d);
        return d;
    }

    private static JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = plugin.send(System.nanoTime() + "-" + action, action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    @Test
    public void widgetSnapshotReturnsThePngAndReportsWithoutPermissionOrAPage() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        JsonObject r = run(plugin, "widget_snapshot", "{\"app\":\"counter\",\"widget\":\"today\",\"size\":\"s\",\"theme\":\"dark\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("image/png", str(r, "image_mime"));
        assertNotNull(str(r, "image_base64"));
        assertEquals("phone", str(r, "rendered_on"));
        assertEquals("today", apps[0].lastWidget);
        assertEquals("s", apps[0].lastSize);
        assertArrayEquals(new boolean[]{true}, apps[0].lastDarks);
        assertEquals(1, r.getAsJsonArray("widgets").size());
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("today@s"));
        assertEquals("no permission", 0, d.ui.asked.get());
        assertNull("nothing shown: no app screen", apps[0].open);
    }

    @Test
    public void appSnapshotDefaultsAndNoPageForWidgetOnlyApps() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        JsonObject r = run(plugin, "app_snapshot", "{\"app\":\"counter\",\"path\":\"#week\",\"full\":true}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("/#week", apps[0].lastPath);
        assertTrue(apps[0].lastFull);
        assertArrayEquals(new boolean[]{false, true}, apps[0].lastDarks);
        assertEquals("Counter", str(r.getAsJsonObject("page"), "title"));
        assertNull("nothing shown: no app screen", apps[0].open);
        apps[0].page = false;
        JsonObject r2 = run(plugin, "app_snapshot", "{\"app\":\"counter\"}");
        assertEquals("no_page", str(r2, "error"));
    }

    @Test
    public void onlyTheAppsOwnBotAndValidArguments() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        assertEquals("not_your_app", str(run(plugin, "widget_snapshot", "{\"app\":\"theirs\"}"), "error"));
        assertEquals("bad_args", str(run(plugin, "widget_snapshot", "{\"app\":\"counter\",\"theme\":\"sepia\"}"), "error"));
        assertEquals("bad_args", str(run(plugin, "widget_snapshot", "{\"app\":\"counter\",\"size\":\"xl\"}"), "error"));
        assertEquals("unsupported", str(run(plugin, "chat_widget_snapshot", "{\"post_id\":\"pppppppppppppppppppppppppp\"}"), "error"));
        assertEquals(0, apps[0].widgetCalls.get());
    }

    @Test
    public void theClaimSaysWhichSnapshotsThisDeviceRuns() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        run(plugin, "widget_snapshot", "{\"app\":\"counter\"}");
        String acks = plugin.ackBodies.toString();
        assertTrue(acks, acks.contains("widget_snapshot") && acks.contains("app_snapshot"));
        assertFalse(acks, acks.contains("chat_widget_snapshot"));
    }

    @Test
    public void snapshotThemes() {
        assertArrayEquals(new boolean[]{false, true}, org.relaychat.agent.session.AgentSession.snapshotThemes(null));
        assertArrayEquals(new boolean[]{false}, org.relaychat.agent.session.AgentSession.snapshotThemes("Light"));
        assertNull(org.relaychat.agent.session.AgentSession.snapshotThemes("x"));
    }
}
