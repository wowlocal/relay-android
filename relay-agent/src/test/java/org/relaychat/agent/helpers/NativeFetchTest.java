package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * relay.fetch's HTTP side (docs/relay/AGENT-BROWSER.md §4.5, §8.7) against a real local server (the JDK's): the browser's
 * cookies per redirect hop through the network interceptor, every raw Set-Cookie written back (attributes intact) and
 * flushed, the page's own Cookie only on the first hop, redirect follow / manual / error, the defaults (user agent,
 * Accept, Accept-Language), bodies, HEAD, the 64 MB cap, timeouts, unknown hosts and cancellation.
 */
public class NativeFetchTest {
    HttpServer server;
    String base;
    final List<Map<String, String>> seen = Collections.synchronizedList(new ArrayList<Map<String, String>>());

    /** A cookie store like CookieManager's, as far as the tests need: name=value per host, raw Set-Cookie kept. */
    static final class Jar implements BrowserCookies {
        final Map<String, String> values = new LinkedHashMap<String, String>();
        final List<String> raw = new ArrayList<String>();
        int flushes;

        @Override
        public synchronized String get(String url) {
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, String> e : values.entrySet()) {
                if (b.length() > 0) b.append("; ");
                b.append(e.getKey()).append('=').append(e.getValue());
            }
            return b.length() == 0 ? null : b.toString();
        }

        @Override
        public synchronized void set(String url, String setCookie) {
            raw.add(setCookie);
            String pair = setCookie.split(";", 2)[0];
            String[] nv = pair.split("=", 2);
            if (setCookie.toLowerCase(Locale.ROOT).contains("max-age=0")) {
                values.remove(nv[0].trim());
            } else {
                values.put(nv[0].trim(), nv.length > 1 ? nv[1].trim() : "");
            }
        }

        @Override
        public synchronized void flush() {
            flushes++;
        }
    }

    static void answer(HttpExchange x, int status, String type, byte[] body, String... headers) throws IOException {
        for (int i = 0; i + 1 < headers.length; i += 2) x.getResponseHeaders().add(headers[i], headers[i + 1]);
        if (type != null) x.getResponseHeaders().add("Content-Type", type);
        boolean head = x.getRequestMethod().equals("HEAD");
        x.sendResponseHeaders(status, head || body.length == 0 ? -1 : body.length);
        if (!head && body.length > 0) {
            OutputStream out = x.getResponseBody();
            out.write(body);
        }
        x.close();
    }

    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange x) throws IOException {
                Map<String, String> h = new LinkedHashMap<String, String>();
                h.put(":path", x.getRequestURI().toString());
                h.put(":method", x.getRequestMethod());
                for (Map.Entry<String, List<String>> e : x.getRequestHeaders().entrySet()) h.put(e.getKey().toLowerCase(Locale.ROOT), String.join(",", e.getValue()));
                byte[] body = read(x.getRequestBody());
                h.put(":body", new String(body, "UTF-8"));
                seen.add(h);
                String path = x.getRequestURI().getPath();
                String q = x.getRequestURI().getQuery();
                switch (path) {
                    case "/redirect": {
                        int n = Integer.parseInt(q.substring(2));
                        answer(x, 302, null, new byte[0], "Location", n > 1 ? "/redirect?n=" + (n - 1) : "/me",
                                "Set-Cookie", "hop" + n + "=1; Path=/; Max-Age=600; SameSite=None; Secure; Partitioned");
                        return;
                    }
                    case "/me":
                        answer(x, 200, "application/json", Util.utf8("{\"cookie\":\"" + (h.containsKey("cookie") ? h.get("cookie") : "") + "\"}"),
                                "Set-Cookie", "seen=1; Path=/", "X-Test", "yes");
                        return;
                    case "/logout":
                        answer(x, 303, null, new byte[0], "Location", "/me", "Set-Cookie", "session=; Path=/; Max-Age=0; HttpOnly");
                        return;
                    case "/big":
                        // Declares 65 MB: refused before reading.
                        x.sendResponseHeaders(200, 65L * 1024 * 1024);
                        x.getResponseBody().write(new byte[1024]);
                        x.close();
                        return;
                    case "/slow":
                        try {
                            Thread.sleep(3_000);
                        } catch (InterruptedException ignored) {
                        }
                        answer(x, 200, "text/plain", Util.utf8("late"));
                        return;
                    case "/bytes": {
                        byte[] b = new byte[300_000];
                        for (int i = 0; i < b.length; i++) b[i] = (byte) (i % 251);
                        answer(x, 200, "application/octet-stream", b);
                        return;
                    }
                    default:
                        answer(x, 200, "application/json", Util.utf8("{\"ok\":true}"));
                }
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    final NativeFetch fetch = new NativeFetch(Clock.SYSTEM);

    static JsonObject desc(String url, String... kv) {
        JsonObject d = new JsonObject();
        d.addProperty("url", url);
        for (int i = 0; i + 1 < kv.length; i += 2) d.addProperty(kv[i], kv[i + 1]);
        return d;
    }

    NativeFetch.Result run(JsonObject d, byte[] body, BrowserCookies jar) {
        FetchRequest.Parsed p = FetchRequest.parse(d);
        assertNull(p.message, p.error);
        return fetch.fetch(p.request, body, jar, "Mozilla/5.0 (Linux; Android 15; K) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36",
                "en-US, de-DE;q=0.8", AgentCalls.NEVER, null);
    }

    @Test
    public void cookiesPerHopWrittenBackAndFlushed() {
        Jar jar = new Jar();
        jar.values.put("session", "abc");
        JsonObject d = desc(base + "/redirect?n=3");
        JsonArray headers = new JsonArray();
        JsonArray own = new JsonArray();
        own.add("Cookie");
        own.add("mine=1");
        headers.add(own);
        d.add("headers", headers);
        NativeFetch.Result r = run(d, null, jar);
        assertTrue(r.error, r.ok());
        assertEquals(200, Util.num(r.meta, "status", 0));
        assertTrue(Util.str(r.meta, "url").endsWith("/me"));
        assertTrue(Util.bool(r.meta, "redirected", false));
        assertEquals(3, r.meta.getAsJsonArray("redirects").size());
        // Four hops; each sees the cookies the hops before it set (the network interceptor runs per hop).
        assertEquals(4, seen.size());
        assertEquals("session=abc; mine=1", seen.get(0).get("cookie"));
        assertEquals("the page's own Cookie only on the first hop", "session=abc; hop3=1", seen.get(1).get("cookie"));
        assertEquals("session=abc; hop3=1; hop2=1", seen.get(2).get("cookie"));
        assertEquals("session=abc; hop3=1; hop2=1; hop1=1", seen.get(3).get("cookie"));
        // Every raw Set-Cookie went to the store with its attributes (SameSite, Partitioned kept, §8.7).
        assertEquals(4, Util.num(r.meta, "cookies_saved", 0));
        assertEquals("hop3=1; Path=/; Max-Age=600; SameSite=None; Secure; Partitioned", jar.raw.get(0));
        assertEquals("seen=1; Path=/", jar.raw.get(3));
        assertEquals(1, jar.flushes);
        // Set-Cookie is not among the headers the page sees (a Response never shows it); others are, lowercased.
        String hs = r.meta.get("headers").toString();
        assertFalse(hs.contains("set-cookie"));
        assertTrue(hs.contains("[\"x-test\",\"yes\"]"));
    }

    @Test
    public void expiredCookieDeletesAndOmitSendsNothing() {
        Jar jar = new Jar();
        jar.values.put("session", "abc");
        NativeFetch.Result r = run(desc(base + "/logout"), null, jar);
        assertTrue(r.ok());
        assertFalse(jar.values.containsKey("session"));
        seen.clear();
        jar.raw.clear();
        jar.values.put("session", "abc");
        r = run(desc(base + "/me", "credentials", "omit"), null, jar);
        assertTrue(r.ok());
        assertNull("credentials: 'omit' sends no cookies", seen.get(0).get("cookie"));
        assertEquals(0, Util.num(r.meta, "cookies_saved", -1));
        assertFalse("nor saves any", jar.raw.contains("seen=1; Path=/"));
    }

    @Test
    public void redirectManualAndError() {
        NativeFetch.Result manual = run(desc(base + "/redirect?n=1", "redirect", "manual"), null, new Jar());
        assertTrue(manual.ok());
        assertEquals(302, Util.num(manual.meta, "status", 0));
        assertFalse(Util.bool(manual.meta, "redirected", true));
        assertTrue(manual.meta.get("headers").toString().contains("[\"location\",\"/me\"]"));
        assertEquals(1, seen.size());
        NativeFetch.Result error = run(desc(base + "/redirect?n=1", "redirect", "error"), null, new Jar());
        assertEquals("redirect", error.error);
        assertTrue(error.message, error.message.contains("/me") && error.message.contains("\"error\""));
    }

    @Test
    public void defaultsAndOverrides() {
        NativeFetch.Result r = run(desc(base + "/echo"), null, null);
        assertTrue(r.ok());
        Map<String, String> h = seen.get(0);
        assertTrue(h.get("user-agent").contains("Android 15; K"));
        assertEquals("*/*", h.get("accept"));
        assertEquals("en-US, de-DE;q=0.8", h.get("accept-language"));
        assertNull("no Origin", h.get("origin"));
        seen.clear();
        JsonObject d = desc(base + "/echo");
        JsonArray headers = new JsonArray();
        for (String[] p : new String[][]{{"Accept", "application/vnd.github+json"}, {"User-Agent", "mine"}, {"X-Test", "yes"}}) {
            JsonArray pair = new JsonArray();
            pair.add(p[0]);
            pair.add(p[1]);
            headers.add(pair);
        }
        d.add("headers", headers);
        run(d, null, null);
        h = seen.get(0);
        assertEquals("application/vnd.github+json", h.get("accept"));
        assertEquals("mine", h.get("user-agent"));
        assertEquals("yes", h.get("x-test"));
    }

    @Test
    public void bodiesKeepTheirContentType() {
        JsonObject d = desc(base + "/echo", "method", "PUT");
        JsonArray headers = new JsonArray();
        JsonArray ct = new JsonArray();
        ct.add("Content-Type");
        ct.add("multipart/form-data; boundary=----WebKitFormBoundaryABC");
        headers.add(ct);
        d.add("headers", headers);
        run(d, Util.utf8("------WebKitFormBoundaryABC--\r\n"), null);
        assertEquals("PUT", seen.get(0).get(":method"));
        assertEquals("multipart/form-data; boundary=----WebKitFormBoundaryABC", seen.get(0).get("content-type"));
        assertEquals("------WebKitFormBoundaryABC--\r\n", seen.get(0).get(":body"));
        // POST without a body still goes (OkHttp needs one: an empty one).
        seen.clear();
        assertTrue(run(desc(base + "/echo", "method", "post"), null, null).ok());
        assertEquals("POST", seen.get(0).get(":method"));
        // A GET's body is dropped (as fetch refuses one).
        seen.clear();
        assertTrue(run(desc(base + "/echo"), Util.utf8("x"), null).ok());
        assertEquals("", seen.get(0).get(":body"));
    }

    @Test
    public void headAndBinary() {
        NativeFetch.Result head = run(desc(base + "/me", "method", "HEAD"), null, null);
        assertTrue(head.ok());
        assertEquals(0, head.body.length);
        NativeFetch.Result bin = run(desc(base + "/bytes"), null, null);
        byte[] want = new byte[300_000];
        for (int i = 0; i < want.length; i++) want[i] = (byte) (i % 251);
        assertArrayEquals(want, bin.body);
        assertEquals(300_000, Util.num(bin.meta, "bytes", 0));
    }

    @Test
    public void errors() {
        assertEquals("invalid_url", FetchRequest.parse(desc("ftp://example.com/")).error);
        assertEquals("invalid_url", FetchRequest.parse(desc("/relative")).error);
        assertEquals("invalid_url", FetchRequest.parse(new JsonObject()).error);
        assertEquals("too_large", run(desc(base + "/big"), null, null).error);
        NativeFetch.Result dns = run(desc("https://no-such-host.invalid/"), null, null);
        assertEquals("network", dns.error);
        JsonObject slow = desc(base + "/slow");
        slow.addProperty("timeout", 1000);
        long t0 = System.nanoTime();
        NativeFetch.Result t = run(slow, null, null);
        assertEquals("timeout", t.error);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_900);
    }

    @Test
    public void cancelEndsTheCallAtOnce() throws Exception {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final okhttp3.Call[] call = new okhttp3.Call[1];
        Thread canceller = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {
                }
                cancelled.set(true);
                synchronized (call) {
                    if (call[0] != null) call[0].cancel();
                }
            }
        });
        canceller.start();
        long t0 = System.nanoTime();
        NativeFetch.Result r = fetch.fetch(FetchRequest.parse(desc(base + "/slow")).request, null, null, "ua", "en", new AgentCalls.Cancel() {
            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        }, new NativeFetch.CallHolder() {
            @Override
            public void set(okhttp3.Call c) {
                synchronized (call) {
                    call[0] = c;
                }
            }
        });
        assertEquals("cancelled", r.error);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000);
    }

    @Test
    public void parseAndAcceptLanguage() {
        JsonObject d = desc("https://api.github.com/users/x", "method", "delete", "redirect", "nonsense", "credentials", "include");
        d.addProperty("timeout", 999_999);
        FetchRequest r = FetchRequest.parse(d).request;
        assertEquals("DELETE", r.method);
        assertEquals("follow", r.redirect);
        assertTrue(r.withCookies);
        assertEquals(300_000, r.timeoutMs);
        d.addProperty("timeout", 5);
        assertEquals(1_000, FetchRequest.parse(d).request.timeoutMs);
        assertEquals("en-US, de-DE;q=0.8, fr;q=0.6", FetchRequest.acceptLanguage(Arrays.asList(Locale.US, Locale.GERMANY, Locale.FRENCH, Locale.ITALIAN)));
        assertEquals("en-US", FetchRequest.acceptLanguage(Collections.<Locale>emptyList()));
    }
}
