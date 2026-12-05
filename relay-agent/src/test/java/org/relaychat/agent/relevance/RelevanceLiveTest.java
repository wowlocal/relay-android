package org.relaychat.agent.relevance;

import com.google.gson.JsonObject;

import org.junit.Assume;
import org.junit.Test;
import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The sync against a running plugin (0.13.1+), skipped unless {@code RELAY_RELEVANCE_LIVE_TOKEN_FILE} names a file with
 * a person's session token ({@code RELAY_RELEVANCE_LIVE_URL}, default {@code http://127.0.0.1:8065}). It writes one
 * snooze for a test Hub target and clears it again, and reports as device {@code relevance-jvm-live}.
 */
public class RelevanceLiveTest {
    public static PluginTransport transport(final String base, final String token) {
        return new PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(base + "/plugins/org.relaychat.browser/" + path).openConnection();
                    c.setRequestMethod(method);
                    c.setConnectTimeout(timeoutMs);
                    c.setReadTimeout(timeoutMs);
                    c.setRequestProperty("Authorization", "Bearer " + token);
                    c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
                    if (body != null) {
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/json");
                        try (OutputStream o = c.getOutputStream()) {
                            o.write(body);
                        }
                    }
                    int status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[8192];
                        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                        in.close();
                    }
                    return new Response(status, out.toByteArray());
                } catch (Exception e) {
                    return null;
                }
            }
        };
    }

    @Test
    public void personChoicesAndTheReportRoundTripThroughTheRealPlugin() throws Exception {
        String file = System.getenv("RELAY_RELEVANCE_LIVE_TOKEN_FILE");
        Assume.assumeTrue("set RELAY_RELEVANCE_LIVE_TOKEN_FILE to run against a live plugin", file != null);
        String base = System.getenv("RELAY_RELEVANCE_LIVE_URL") != null ? System.getenv("RELAY_RELEVANCE_LIVE_URL") : "http://127.0.0.1:8065";
        PluginTransport t = transport(base, new String(Files.readAllBytes(Paths.get(file))).trim());
        FileStore.Memory files = new FileStore.Memory();
        RelevanceAccount a = new RelevanceAccount(files, "live", "relevance-jvm-live", Clock.SYSTEM, t, new AppCache(files, "live"),
                TimeZone.getTimeZone("Europe/Moscow"));
        String target = "hub:relevancelivetestprobe0000.probe";
        long until = System.currentTimeMillis() + 3_600_000L;
        a.person.snooze(target, until);
        assertTrue(a.sync.log().toString(), a.sync("JVM live test", "live"));
        // A second device reads the snooze back from the plugin.
        FileStore.Memory other = new FileStore.Memory();
        RelevanceAccount b = new RelevanceAccount(other, "live", "relevance-jvm-live-2", Clock.SYSTEM, t, new AppCache(other, "live"),
                TimeZone.getTimeZone("Europe/Moscow"));
        assertTrue(b.sync.pull());
        assertEquals(Long.valueOf(until), b.person.snoozedUntil(target, System.currentTimeMillis()));
        // End it (a null): gone for both after the next round trip.
        a.person.endSnooze(target);
        assertTrue(a.sync.pushPerson());
        assertTrue(b.sync.pull());
        assertNull(b.person.snoozedUntil(target, System.currentTimeMillis()));
        // The report was taken.
        PluginTransport.Response r = t.request("GET", "v1/relevance", null, 10_000);
        assertEquals(200, r.status);
        JsonObject o = r.json();
        assertTrue(Util.toJson(o), Util.toJson(o.get("devices")).contains("relevance-jvm-live"));
    }
}
