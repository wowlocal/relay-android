package org.relaychat.agent.apps;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** {@link AppSync} against iOS {@code RelayAppsManager} (pull, events, badges, cache) over a fake plugin. */
public class AppSyncTest {
    final FakeAppsPlugin plugin = new FakeAppsPlugin();
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(1_764_000_000_000L);
    final Recorder events = new Recorder();

    static final class Recorder implements AppSync.Listener {
        final List<String> log = Collections.synchronizedList(new ArrayList<String>());

        @Override public void changed() { log.add("changed"); }
        @Override public void headChanged(String app) { log.add("head " + app); }
        @Override public void dataChanged(String app) { log.add("data " + app); }
        @Override public void removed(String app) { log.add("removed " + app); }
        @Override public void widgetForgotten(String app, String widget) { log.add("forget " + app + "/" + widget); }

        boolean has(String e) {
            return log.contains(e);
        }
    }

    AppSync sync() {
        return new AppSync(plugin, new AppCache(files, "u1"), clock, events);
    }

    static Map<String, String> files(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    public void pullFetchesHeadsAndDataIntoTheCacheLayout() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "<p>v1", "app.js", "1"));
        plugin.putData("water", "today", "{\"glasses\":3}");
        plugin.create("notes", "Notes"); // no head yet
        AppSync s = sync();
        s.pull("install");
        assertEquals(2, s.apps().size());
        assertEquals(Arrays.asList(
                "relay-apps/u1/apps.json",
                "relay-apps/u1/layout.json",
                "relay-apps/u1/water/data.json",
                "relay-apps/u1/water/v1.json"), files.paths());
        assertEquals("<p>v1", Util.string(s.headSnapshot("water").files.get("index.html")));
        assertEquals("{\"glasses\":3}", s.data("water").items.get("today").json);
        assertNull(s.headSnapshot("notes"));
        assertFalse(s.lastSyncFailed());
        assertTrue(events.has("head water"));
        assertTrue(events.has("data water"));
        assertFalse("no head, no data: nothing to tell", events.has("head notes"));
        // A second pull fetches nothing new.
        int gets = plugin.count("GET v1/apps/");
        s.pull("foreground");
        assertEquals(gets, plugin.count("GET v1/apps/"));
    }

    @Test
    public void offlineShowsTheCache() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "<p>v1"));
        sync().pull("install");
        plugin.offline = true;
        AppSync again = sync();
        again.pull("launch");
        assertTrue(again.lastSyncFailed());
        assertEquals("the cached list", "water", again.apps().get(0).id);
        assertNotNull("opens offline", again.headSnapshot("water"));
    }

    @Test
    public void versionEventFetchesAtOnceAndKeepsHeadAndPrevious() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1"));
        AppSync s = sync();
        s.pull("install");
        plugin.push("water", files("index.html", "2"));
        events.log.clear();
        s.handleEvent(plugin.event("water", "version"));
        assertEquals("v2", s.app("water").head);
        assertEquals("2", Util.string(s.headSnapshot("water").files.get("index.html")));
        assertTrue(events.has("head water"));
        plugin.push("water", files("index.html", "3"));
        s.handleEvent(plugin.event("water", "version"));
        // Only the head and the one before stay (a screen may still show it until it reloads).
        assertEquals(Arrays.asList("v2", "v3"), new AppCache(files, "u1").versionsOnDisk("water"));
    }

    @Test
    public void dataEventFetchesAndTells() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1"));
        AppSync s = sync();
        s.pull("install");
        plugin.putData("water", "today", "7");
        events.log.clear();
        s.handleEvent(plugin.event("water", "data"));
        assertEquals("7", s.data("water").items.get("today").json);
        assertEquals(plugin.apps.get("water").dataEtag, s.app("water").dataEtag);
        assertEquals("told once (the event), not again by the pull that follows", 1, Collections.frequency(events.log, "data water"));
    }

    @Test
    public void deletedElsewhereIsForgottenAndReset() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1", "relay.json", "{\"widgets\":[{\"id\":\"today\",\"entry\":\"index.html\",\"sizes\":[\"s\"]}]}"));
        AppSync s = sync();
        s.pull("install");
        s.markSeen("water");
        plugin.apps.get("water").deleted = true; // the plugin keeps a tombstone; it is never listed again
        s.handleEvent(plugin.event("water", "deleted"));
        assertNull(s.app("water"));
        assertTrue(events.has("removed water"));
        assertTrue(events.has("forget water/null"));
        for (String p : files.paths()) assertFalse(p, p.startsWith("relay-apps/u1/water/"));
        assertEquals("[browser]", s.layout().debugNames().toString());
        assertFalse(new AppCache(files, "u1").readSeenHeads().containsKey("water"));
    }

    @Test
    public void personDeletesForEveryDevice() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1"));
        AppSync s = sync();
        s.pull("install");
        assertTrue(s.delete("water"));
        assertTrue(plugin.apps.get("water").deleted);
        assertNull(s.app("water"));
        assertTrue(events.has("removed water"));
        plugin.offline = true;
        plugin.create("x", "X");
        assertFalse("refused while offline", sync().delete("x"));
    }

    @Test
    public void badgesNewUpdatedAndClearedOnOpen() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1"));
        AppSync s = sync();
        s.pull("install");
        assertEquals("New", s.badge("water"));
        assertEquals(1, s.badgeCount());
        s.markSeen("water");
        assertNull(s.badge("water"));
        plugin.push("water", files("index.html", "2"));
        s.pull("tab");
        assertEquals("Updated", s.badge("water"));
        s.markSeen("water");
        assertNull(s.badge("water"));
        assertEquals("seen heads survive a relaunch", null, sync().badge("water"));
        plugin.create("empty", "Empty");
        s.pull("tab");
        assertNull("no head: no badge", s.badge("empty"));
    }

    @Test
    public void newAppFromAnEventIsAddedByAPull() {
        AppSync s = sync();
        s.pull("install");
        plugin.create("fresh", "Fresh");
        plugin.push("fresh", files("index.html", "1"));
        s.handleEvent(plugin.event("fresh", "version"));
        assertNotNull(s.app("fresh"));
        assertNotNull(s.headSnapshot("fresh"));
    }

    @Test
    public void planIsPure() {
        AppSummary a1 = summary("a", "v1", "e1");
        AppSummary b1 = summary("b", "v1", "");
        AppSummary a2 = summary("a", "v2", "e2");
        AppSummary c1 = summary("c", "v1", "e1");
        AppSync.Plan plan = AppSync.plan(Arrays.asList(a2, c1), Arrays.asList(a1, b1), new AppSync.CacheView() {
            @Override public boolean hasVersion(String app, String version) { return app.equals("c"); }
            @Override public String dataEtag(String app) { return app.equals("a") ? "e1" : "e1"; }
        });
        assertEquals("[a/v2]", list(plan.versions));
        assertEquals("[a]", plan.data.toString());
        assertEquals("[b]", plan.removed.toString());
        assertEquals("[a, c]", plan.headChanged.toString());
        assertEquals("[a, c]", plan.dataChanged.toString());
    }

    @Test
    public void concurrentPullsBecomeOnePlusOne() throws Exception {
        plugin.create("water", "Water");
        final AppSync s = sync();
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final int[] lists = {0};
        AppSync slow = new AppSync(new org.relaychat.agent.wire.PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                if (path.startsWith("v1/apps") && !path.startsWith("v1/apps/")) {
                    synchronized (lists) {
                        lists[0]++;
                    }
                    inside.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                return plugin.request(method, path, body, timeoutMs);
            }
        }, new AppCache(new FileStore.Memory(), "u2"), clock, events);
        final AppSync target = slow;
        Thread first = new Thread(new Runnable() { public void run() { target.pull("a"); } });
        first.start();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        List<Thread> others = new ArrayList<Thread>();
        for (int i = 0; i < 5; i++) {
            Thread t = new Thread(new Runnable() { public void run() { target.pull("b"); } });
            others.add(t);
            t.start();
        }
        Thread.sleep(100);
        release.countDown();
        first.join(5000);
        for (Thread t : others) t.join(5000);
        assertEquals(2, lists[0]);
        assertNotNull(s);
    }

    @Test
    public void layoutFollowsTheHeadsManifest() {
        plugin.create("water", "Water");
        plugin.push("water", files("index.html", "1", "w.html", "<p>w", "relay.json",
                "{\"widgets\":[{\"id\":\"today\",\"entry\":\"w.html\",\"sizes\":[\"m\",\"s\"]},{\"id\":\"week\",\"entry\":\"w.html\",\"sizes\":[\"l\"]}]}"));
        AppSync s = sync();
        s.pull("install");
        assertEquals("[browser, widget:water/today:m, widget:water/week:l, app:water]", s.layout().debugNames().toString());
        s.setWidgetSize("water", "today", AppManifest.Size.S);
        // A new head drops the week widget and no longer offers S for today: it falls back to its default.
        plugin.push("water", files("index.html", "2", "w.html", "<p>w", "relay.json",
                "{\"widgets\":[{\"id\":\"today\",\"entry\":\"w.html\",\"sizes\":[\"m\"]}]}"));
        s.handleEvent(plugin.event("water", "version"));
        assertEquals("[browser, widget:water/today:m, app:water]", s.layout().debugNames().toString());
        assertTrue(events.has("forget water/week"));
        assertEquals("the layout survives a relaunch", "[browser, widget:water/today:m, app:water]",
                sync().layout().debugNames().toString());
    }

    static AppSummary summary(String id, String head, String etag) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("id", id);
        o.addProperty("name", id);
        o.addProperty("head", head);
        o.addProperty("data_etag", etag);
        return AppSummary.fromJson(o);
    }

    static String list(List<String[]> l) {
        List<String> out = new ArrayList<String>();
        for (String[] s : l) out.add(s[0] + "/" + s[1]);
        return out.toString();
    }
}
