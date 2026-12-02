package org.relaychat.agent.apps;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** iOS {@code RelayAppPage.respond} and {@code RelayAppSchemeHandler.send} (Handler rules), on Android's host (§4.3). */
public class AppRouterTest {
    final FakeAppsPlugin plugin = new FakeAppsPlugin();
    final AppSync sync = new AppSync(plugin, new AppCache(new FileStore.Memory(), "u1"), new ManualClock(0), new AppSyncTest.Recorder());
    final String host = AppRouter.host("water", null);
    final AppRouter router = new AppRouter("water", host, AppRouter.source(sync), "relayAppBridge.reset");

    void push(String... kv) {
        if (!plugin.apps.containsKey("water")) plugin.create("water", "Water");
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        plugin.push("water", m);
        sync.pull("test");
    }

    @Test
    public void hosts() {
        assertEquals("water.relayapp.invalid", host);
        assertEquals("water--ab12cd34.relayapp.invalid", AppRouter.host("water", "ab12cd34"));
    }

    @Test
    public void notCachedThenFilesWithHeaders() {
        AppRouter.Response r = router.respond(host, "/", true);
        assertEquals(503, r.status);
        assertEquals(AppRouter.Kind.NOT_CACHED, r.kind);
        push("index.html", "<p>v1", "app.js", "x()", "css/site.css", "b{}", "data.bin", "\u0001");
        r = router.respond("WATER.relayapp.invalid", "/", true);
        assertEquals(200, r.status);
        assertEquals("<p>v1", r.text());
        assertEquals("text/html", r.mimeType());
        assertEquals("utf-8", r.encoding());
        assertEquals("no-store", r.headers.get("Cache-Control"));
        assertEquals("no-referrer", r.headers.get("Referrer-Policy"));
        assertEquals("OK", r.reason());
        assertEquals("text/javascript; charset=utf-8", router.respond(host, "/app.js", false).headers.get("Content-Type"));
        assertEquals("text/css", router.respond(host, "/css/site.css", false).mimeType());
        assertEquals("application/octet-stream", router.respond(host, "/data.bin", false).mimeType());
    }

    @Test
    public void aLoadIsPinnedToOneSnapshot() {
        push("index.html", "<p>v1", "app.js", "v1()");
        assertEquals("<p>v1", router.respond(host, "/index.html", true).text());
        push("index.html", "<p>v2", "app.js", "v2()");
        // The page's subresources still come from the version its document loaded.
        assertEquals("v1()", router.respond(host, "/app.js", false).text());
        assertEquals("v1", router.pinned().version);
        // The next main-frame load takes the new head.
        assertEquals("<p>v2", router.respond(host, "/", true).text());
        assertEquals("v2()", router.respond(host, "/app.js", false).text());
    }

    @Test
    public void clientRoutesFallBackToIndex() {
        push("index.html", "<p>app", "about.html", "<p>about");
        AppRouter.Response r = router.respond(host, "/settings/profile", true);
        assertEquals(AppRouter.Kind.INDEX_FALLBACK, r.kind);
        assertEquals("<p>app", r.text());
        assertEquals("<p>about", router.respond(host, "/about.html", true).text());
        r = router.respond(host, "/missing.js", false);
        assertEquals(404, r.status);
        assertEquals("not found: missing.js is not in version v1", r.text());
        assertEquals("a dotted path is never a route", 404, router.respond(host, "/v1.2/route", false).status);
    }

    @Test
    public void appsCannotLoadEachOther() {
        push("index.html", "<p>app");
        AppRouter.Response r = router.respond("notes.relayapp.invalid", "/index.html", true);
        assertEquals(404, r.status);
        assertTrue(r.text().contains("apps cannot load each other's files"));
        assertEquals(404, router.respond(null, "/", true).status);
    }

    @Test
    public void dataInfoResetAndNativePaths() {
        push("index.html", "<p>app");
        assertEquals("{\"etag\":\"\",\"updated_at\":0,\"items\":{}}", router.respond(host, "/__data", false).text());
        plugin.putData("water", "today", "{\"glasses\":3}");
        sync.pull("test");
        AppRouter.Response all = router.respond(host, "/__data/", false);
        assertTrue(all.text().contains("\"today\":{\"value\":{\"glasses\":3}"));
        assertEquals(String.valueOf(plugin.apps.get("water").dataUpdatedAt), all.headers.get("X-Relay-Updated-At"));
        AppRouter.Response one = router.respond(host, "/__data/today", false);
        assertEquals("{\"glasses\":3}", one.text());
        assertEquals("application/json", one.mimeType());
        assertEquals(String.valueOf(plugin.apps.get("water").dataUpdatedAt), one.headers.get("X-Relay-Updated-At"));
        AppRouter.Response none = router.respond(host, "/__data/nope", false);
        assertEquals(404, none.status);
        assertEquals("{\"error\":\"no data for this key yet\"}", none.text());
        router.respond(host, "/", true);
        AppRouter.Response info = router.respond(host, "/__relay/info.json", false);
        assertEquals("{\"app\":\"water\",\"version\":\"v1\",\"name\":\"Water\",\"bot\":\"Water Bot\",\"data_etag\":\""
                + plugin.apps.get("water").dataEtag + "\",\"data_updated_at\":" + plugin.apps.get("water").dataUpdatedAt + "}", info.text());
        AppRouter.Response reset = router.respond(host, "/__relay/reset", true);
        assertEquals(AppRouter.Kind.RESET, reset.kind);
        assertTrue(reset.text().contains("out.type = 'reset'; relayAppBridge.reset(out);"));
        assertTrue(reset.text().contains("indexedDB.deleteDatabase"));
        assertEquals(AppRouter.Kind.NATIVE, router.respond(host, "/__relay/agent", false).kind);
        assertEquals(AppRouter.Kind.NATIVE, router.respond(host, "/__relay/fetch", false).kind);
    }
}
