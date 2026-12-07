package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The hidden tab's sessions and debugging (the shared iOS/Android contract): {@code opts.session} (shared by default,
 * isolated, anything else bad_args; kept pages matched by key AND session; an isolated page never shown; no multi-profile
 * → session_unsupported), {@code relay.fetch}'s {@code session: 'isolated'} = {@code credentials: 'omit'}, the
 * {@code challenge} blocker and its timing, every answer's url/title/status/ms/session (+ phase, waited_ms), the
 * activity log ({@code app_log}) and {@code app_browse_debug}'s request and report: cookie NAMES only, never a value.
 */
public class HiddenTabTest {
    final ManualClock clock = new ManualClock(1_764_000_000_000L);
    final List<Page> made = new ArrayList<Page>();
    final List<String> shown = new ArrayList<String>();
    boolean isolatedSupported = true;
    /** What each new page does; set before the call. */
    Setup setup;
    final FileStore.Memory files = new FileStore.Memory();
    final ActivityLog log = new ActivityLog(files, "relay-apps/acct", clock);
    HttpServer server;

    interface Setup {
        void apply(Page p);
    }

    @After
    public void tearDown() {
        if (server != null) server.stop(0);
    }

    /** A page whose state follows the manual clock: a challenge from {@code challengeFrom} until {@code challengeUntil}. */
    final class Page implements HiddenPage {
        final String session;
        String loaded;
        String current;
        boolean closed;
        long challengeFrom = -1;
        long challengeUntil = Long.MAX_VALUE;
        boolean captcha;
        int challengeStatus = 403;
        /** waitFor holds from this elapsed time on (-1: never). */
        long readyAt = 0;
        List<String> blockers = Collections.emptyList();
        String runValue = "{\"price\":1990}";
        RunOutcome runOutcome;
        String loadFails;
        String cookie = "sid=SECRET-SESSION-VALUE; theme=dark";
        boolean frozen;
        int textReads, runs;
        String title = "Ёлка — купить";
        int status = 200;
        /** The page prints and logs its cookies (document.cookie, a debug blob). */
        boolean leaks;

        Page(String session) {
            this.session = session;
        }

        boolean challenged() {
            long now = clock.elapsedMs();
            return challengeFrom >= 0 && now >= challengeFrom && now < challengeUntil;
        }

        @Override
        public String load(String url, long timeoutMs) {
            loaded = url;
            current = url + "#loaded";
            clock.advance(1_000);
            return loadFails;
        }

        @Override
        public String loadedUrl() {
            return loaded;
        }

        @Override
        public void settle(long timeoutMs) {
            clock.advance(400);
        }

        @Override
        public boolean check(BrowseRequest.WaitFor waitFor, JsonArray args, long timeoutMs) {
            return readyAt >= 0 && !challenged() && clock.elapsedMs() >= readyAt;
        }

        @Override
        public List<String> blockers() {
            return blockers;
        }

        @Override
        public boolean isFrozen() {
            return frozen;
        }

        @Override
        public boolean isCrashed() {
            return closed;
        }

        @Override
        public RunOutcome run(String source, JsonArray args, long timeoutMs) {
            runs++;
            clock.advance(50);
            return runOutcome != null ? runOutcome : RunOutcome.value(runValue);
        }

        @Override
        public String url() {
            return current;
        }

        @Override
        public String title() {
            if (leaks) return "sid SECRET-SESSION-VALUE";
            return challenged() ? "Доступ ограничен" : title;
        }

        @Override
        public int status() {
            return challenged() ? challengeStatus : status;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public JsonObject debugState() {
            return new JsonObject();
        }

        @Override
        public Challenge.Signals challengeSignals() {
            if (!challenged()) return new Challenge.Signals(status, 12_000, title + "\nЁлка искусственная 180 см, 1 990 ₽ …", false);
            return new Challenge.Signals(challengeStatus, 120, "Доступ ограничен\nПодтвердите, что вы не робот", captcha);
        }

        @Override
        public String text(int max) {
            textReads++;
            String t = "Ёлка искусственная 180 см\n1 990 ₽" + (leaks ? "\ncookies: " + cookie : "");
            return t.length() > max ? t.substring(0, max) : t;
        }

        @Override
        public JsonArray console() {
            JsonArray a = new JsonArray();
            if (leaks) {
                JsonObject l = new JsonObject();
                l.addProperty("level", "log");
                l.addProperty("text", "--DEBUG_INFO-- {\"xcid\":\"SECRET-SESSION-VALUE\",\"page\":1}");
                a.add(l);
                return a;
            }
            for (int i = 0; i < 60; i++) {
                JsonObject l = new JsonObject();
                l.addProperty("level", i == 59 ? "error" : "log");
                l.addProperty("text", "line " + i);
                a.add(l);
            }
            return a;
        }

        @Override
        public String cookieHeader(String url) {
            return session.equals(BrowseRequest.ISOLATED) ? null : cookie;
        }

        @Override
        public String userAgent() {
            return "Mozilla/5.0 (Linux; Android 15) Relay";
        }

        @Override
        public byte[] screenshotJpeg() {
            return new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2};
        }
    }

    final HiddenPage.Factory factory = new HiddenPage.Factory() {
        @Override
        public HiddenPage create(String appId, String key) {
            return create(appId, key, BrowseRequest.SHARED);
        }

        @Override
        public HiddenPage create(String appId, String key, String session) {
            Page p = new Page(session);
            if (setup != null) setup.apply(p);
            made.add(p);
            return p;
        }

        @Override
        public boolean isolatedSupported() {
            return isolatedSupported;
        }

        @Override
        public String isolatedUnsupportedReason() {
            return "this phone's Android System WebView 99 has no multi-profile support";
        }
    };

    NativeHelpers helpers(Clock c) {
        NativeHelpers h = new NativeHelpers(new NativeFetch(c), null, factory, new HiddenPage.Person() {
            @Override
            public String present(String url, String appId, String appName, String reason, long timeoutMs, AgentCalls.Cancel cancel) {
                shown.add(reason);
                clock.advance(5_000);
                for (Page p : made) p.challengeUntil = clock.elapsedMs();
                return "done";
            }
        }, new NativeHelpers.Environment() {
            @Override
            public String userAgent() {
                return "UA";
            }

            @Override
            public String acceptLanguage() {
                return "en-US";
            }

            @Override
            public String appName(String appId) {
                return "Ёлка";
            }

            @Override
            public boolean isForeground() {
                return true;
            }
        }, c);
        h.setActivityLog(log);
        return h;
    }

    final NativeHelpers helpers = helpers(clock);

    static JsonObject d(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    NativeHelpers.Answer browse(String json) {
        return helpers.browse("elka", d(json), AgentCalls.NEVER);
    }

    static List<String> blockers(NativeHelpers.Answer a) {
        List<String> out = new ArrayList<String>();
        if (a.head.has("blockers")) for (com.google.gson.JsonElement e : a.head.getAsJsonArray("blockers")) out.add(e.getAsString());
        return out;
    }

    // MARK: Sessions

    @Test
    public void sessionDefaultsToSharedIsolatedOrBadArgs() {
        BrowseRequest shared = BrowseRequest.parse(d("{\"url\":\"https://www.ozon.ru/product/1\",\"fn\":\"f\"}")).request;
        assertEquals("shared", shared.session);
        assertFalse(shared.isolatedSession());
        assertEquals("shared", BrowseRequest.parse(d("{\"url\":\"https://x.test/\",\"fn\":\"f\",\"session\":\"shared\"}")).request.session);
        assertTrue(BrowseRequest.parse(d("{\"url\":\"https://x.test/\",\"fn\":\"f\",\"session\":\"isolated\"}")).request.isolatedSession());
        for (String bad : new String[]{"\"private\"", "\"ISOLATED\"", "\"\"", "1", "true", "{}"}) {
            BrowseRequest.Parsed p = BrowseRequest.parse(d("{\"url\":\"https://x.test/\",\"fn\":\"f\",\"session\":" + bad + "}"));
            assertNull(bad, p.request);
            assertEquals(bad, "bad_args", p.error);
            assertTrue(p.message, p.message.contains("'shared'") && p.message.contains("'isolated'"));
        }
        // The answer of a refused call still says url, status, ms, session and phase.
        NativeHelpers.Answer a = browse("{\"url\":\"https://x.test/\",\"fn\":\"f\",\"session\":\"nope\"}");
        assertEquals("bad_args", a.error());
        assertEquals("https://x.test/", Util.str(a.head, "url"));
        assertEquals("shared", Util.str(a.head, "session"));
        assertEquals("load", Util.str(a.head, "phase"));
        assertEquals(0, a.head.get("status").getAsInt());
        assertTrue(made.isEmpty());
    }

    @Test
    public void pagesAreMadeOnTheirSessionAndKeptPagesMatchKeyAndSession() {
        NativeHelpers.Answer s = browse("{\"url\":\"https://shop.test/a\",\"fn\":\"f\",\"keep\":\"shop\"}");
        assertTrue(s.json(), s.ok());
        assertEquals("shared", Util.str(s.head, "session"));
        assertEquals("shared", made.get(0).session);
        // Same key, isolated: never the shared page.
        NativeHelpers.Answer i = browse("{\"url\":\"https://shop.test/a\",\"fn\":\"f\",\"keep\":\"shop\",\"session\":\"isolated\"}");
        assertTrue(i.json(), i.ok());
        assertEquals("isolated", Util.str(i.head, "session"));
        assertEquals(2, made.size());
        assertEquals("isolated", made.get(1).session);
        assertFalse(parsed(i).get("reused").getAsBoolean());
        // Follow-ups find each by its own session.
        NativeHelpers.Answer s2 = browse("{\"url\":null,\"fn\":\"f\",\"keep\":\"shop\"}");
        NativeHelpers.Answer i2 = browse("{\"url\":null,\"fn\":\"f\",\"keep\":\"shop\",\"session\":\"isolated\"}");
        assertTrue(s2.ok() && i2.ok());
        assertEquals(2, made.size());
        assertEquals("shared", Util.str(s2.head, "session"));
        assertEquals("isolated", Util.str(i2.head, "session"));
        // keptMatches is the rule.
        NativeHelpers.Slot slot = new NativeHelpers.Slot("elka", "shop", "shared", made.get(0), 0);
        assertTrue(NativeHelpers.keptMatches(slot, "elka", BrowseRequest.parse(d("{\"fn\":\"f\",\"keep\":\"shop\"}")).request));
        assertFalse(NativeHelpers.keptMatches(slot, "elka", BrowseRequest.parse(d("{\"fn\":\"f\",\"keep\":\"shop\",\"session\":\"isolated\"}")).request));
        assertFalse(NativeHelpers.keptMatches(slot, "other", BrowseRequest.parse(d("{\"fn\":\"f\",\"keep\":\"shop\"}")).request));
        // An isolated kept page closed: a follow-up without url is gone (the shared one stays).
        helpers.closePages("elka", "shop");
        NativeHelpers.Answer gone = browse("{\"url\":null,\"fn\":\"f\",\"keep\":\"shop\",\"session\":\"isolated\"}");
        assertEquals("bad_args", gone.error());
        assertTrue(Util.str(gone.head, "message").contains("session isolated"));
    }

    @Test
    public void isolatedWithoutMultiProfileIsSessionUnsupportedAndNeverShared() {
        isolatedSupported = false;
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/\",\"fn\":\"f\",\"session\":\"isolated\"}");
        assertEquals("session_unsupported", a.error());
        assertTrue(Util.str(a.head, "message"), Util.str(a.head, "message").contains("multi-profile"));
        assertEquals("isolated", Util.str(a.head, "session"));
        assertTrue("no page at all (never the person's session)", made.isEmpty());
        // Shared still works.
        assertTrue(browse("{\"url\":\"https://shop.test/\",\"fn\":\"f\"}").ok());
    }

    @Test
    public void anIsolatedPageIsNeverShownToThePerson() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.blockers = Arrays.asList("login");
            }
        };
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/account\",\"fn\":\"f\",\"session\":\"isolated\",\"interactive\":true}");
        assertEquals("needs_person", a.error());
        assertEquals(Arrays.asList("login"), blockers(a));
        assertTrue(Util.str(a.head, "message"), Util.str(a.head, "message").contains("isolated session, which is never shown to the person"));
        assertEquals("person", Util.str(a.head, "phase"));
        assertEquals("not_shown", Util.str(a.head, "person"));
        assertTrue(shown.isEmpty());
        // show: true on an isolated page: not shown either.
        setup = null;
        NativeHelpers.Answer s = browse("{\"url\":\"https://shop.test/\",\"fn\":\"f\",\"session\":\"isolated\",\"show\":true}");
        assertEquals("needs_person", s.error());
        assertEquals("opts.show cannot show an isolated session to the person (session: 'shared' can)", Util.str(s.head, "message"));
        assertTrue(shown.isEmpty());
    }

    @Test
    public void fetchSessionIsolatedIsCredentialsOmit() {
        assertTrue(FetchRequest.parse(d("{\"url\":\"https://x.test/\"}")).request.withCookies);
        assertTrue(FetchRequest.parse(d("{\"url\":\"https://x.test/\",\"session\":\"shared\"}")).request.withCookies);
        assertFalse(FetchRequest.parse(d("{\"url\":\"https://x.test/\",\"session\":\"isolated\"}")).request.withCookies);
        assertFalse(FetchRequest.parse(d("{\"url\":\"https://x.test/\",\"credentials\":\"omit\"}")).request.withCookies);
        assertFalse(FetchRequest.parse(d("{\"url\":\"https://x.test/\",\"credentials\":\"include\",\"session\":\"isolated\"}")).request.withCookies);
    }

    @Test
    public void fetchOutcomesGoToTheLogWithoutQueryOrCookies() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final List<String> cookiesSeen = Collections.synchronizedList(new ArrayList<String>());
        server.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                cookiesSeen.add(String.valueOf(ex.getRequestHeaders().getFirst("Cookie")));
                ex.getResponseHeaders().add("Set-Cookie", "fresh=NEW-SECRET; Path=/");
                byte[] body = "{\"ok\":1}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(ex.getRequestURI().getPath().equals("/missing") ? 404 : 200, body.length);
                OutputStream o = ex.getResponseBody();
                o.write(body);
                o.close();
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        NativeFetchTest.Jar jar = new NativeFetchTest.Jar();
        jar.set(base + "/", "sid=COOKIE-SECRET");
        NativeHelpers real = new NativeHelpers(new NativeFetch(Clock.SYSTEM), jar, factory, null, new NativeHelpers.Environment() {
            @Override
            public String userAgent() {
                return "UA";
            }

            @Override
            public String acceptLanguage() {
                return "en";
            }

            @Override
            public String appName(String appId) {
                return "A";
            }

            @Override
            public boolean isForeground() {
                return true;
            }
        }, Clock.SYSTEM);
        real.setActivityLog(log);
        int rawBefore = jar.raw.size();
        NativeHelpers.Answer iso = real.fetch("elka", d("{\"url\":\"" + base + "/price?token=QUERY-SECRET#frag\",\"session\":\"isolated\"}"), null,
                AgentCalls.NEVER, null, "widget");
        assertTrue(iso.json(), iso.ok());
        assertEquals("isolated: no Cookie sent", "null", cookiesSeen.get(0));
        assertEquals("isolated: no Set-Cookie saved", rawBefore, jar.raw.size());
        NativeHelpers.Answer shared = real.fetch("elka", d("{\"url\":\"" + base + "/missing?k=QUERY-SECRET\"}"), null, AgentCalls.NEVER, null, "app");
        assertTrue(shared.ok());
        assertEquals("sid=COOKIE-SECRET", cookiesSeen.get(1));
        List<ActivityLog.Entry> entries = log.entries("elka", 50);
        assertEquals(2, entries.size());
        ActivityLog.Entry e0 = entries.get(0);
        assertEquals("fetch", e0.kind);
        assertEquals("widget", e0.origin);
        assertEquals(base + "/price", e0.url);
        assertEquals("ok", e0.code);
        assertEquals(Integer.valueOf(200), e0.status);
        assertEquals("isolated", e0.session);
        assertEquals("http_404", entries.get(1).code);
        assertEquals("shared", entries.get(1).session);
        String all = ActivityLog.json(entries).toString();
        assertFalse(all, all.contains("SECRET"));
        assertFalse(all, all.contains("frag"));
    }

    // MARK: The challenge blocker

    @Test
    public void challengeDetection() {
        assertTrue(Challenge.detect(new Challenge.Signals(403, 200, "", false)).present);
        assertTrue(Challenge.detect(new Challenge.Signals(429, 10, "", false)).present);
        assertTrue(Challenge.detect(new Challenge.Signals(503, 2_999, "", false)).present);
        assertFalse("a 403 page full of text is just a page", Challenge.detect(new Challenge.Signals(403, 9_000, "Forbidden: a long article…", false)).present);
        assertFalse(Challenge.detect(new Challenge.Signals(404, 10, "", false)).present);
        assertFalse(Challenge.detect(new Challenge.Signals(200, 50_000, "Ёлка искусственная", false)).present);
        assertFalse(Challenge.detect(null).present);
        for (String w : new String[]{"Just a moment...", "Checking your browser before accessing", "Verify you are human", "Are you a robot?",
                "Доступ ограничен", "Подтвердите, что вы не робот", "antibot challenge"}) {
            Challenge c = Challenge.detect(new Challenge.Signals(200, 500, "Title\n" + w, false));
            assertTrue(w, c.present);
            assertFalse(w, c.captcha);
            assertEquals(Arrays.asList("challenge"), c.blockers());
            assertFalse("wording counts only on a short page: " + w, Challenge.detect(new Challenge.Signals(200, 40_000, "Title\n" + w, false)).present);
        }
        Challenge cap = Challenge.detect(new Challenge.Signals(200, 40_000, "", true));
        assertTrue(cap.present && cap.captcha);
        assertEquals(Arrays.asList("challenge", "captcha"), cap.blockers());
        // Wording far down a long page does not count.
        StringBuilder longPage = new StringBuilder();
        while (longPage.length() < 8_000) longPage.append("Ёлка искусственная 180 см. ");
        longPage.append("are you a robot");
        assertFalse(Challenge.detect(new Challenge.Signals(200, longPage.length(), longPage.toString(), false)).present);
        // The reason on the bar.
        assertEquals("Complete the check on www.ozon.ru so Ёлка can read the page.",
                BrowseRequest.reason(Arrays.asList("challenge", "captcha"), "www.ozon.ru", "Ёлка"));
        Challenge.Watch w = new Challenge.Watch();
        w.observe(cap, 0);
        assertFalse(w.persisted(5_999));
        assertTrue(w.persisted(6_000));
        w.observe(Challenge.NONE, 6_100);
        assertFalse("a challenge that went away starts over", w.persisted(20_000));
    }

    @Test
    public void aTransientChallengeThatResolvesDoesNotFail() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                long now = clock.elapsedMs();
                p.challengeFrom = now; // the JS check shows at once…
                p.challengeUntil = now + 4_000; // …and passes by itself after 4 s
                p.readyAt = now + 4_500;
            }
        };
        NativeHelpers.Answer a = browse("{\"url\":\"https://www.ozon.ru/product/elka-1/\",\"fn\":\"f\",\"waitFor\":{\"fn\":\"readOffer\"},\"interactive\":false,\"timeout\":20000}");
        assertTrue(a.json(), a.ok());
        assertEquals("{\"price\":1990}", a.valueJson);
        assertEquals("https://www.ozon.ru/product/elka-1/#loaded", Util.str(a.head, "url"));
        assertEquals("Ёлка — купить", Util.str(a.head, "title"));
        assertEquals(200, a.head.get("status").getAsInt());
        assertEquals("shared", Util.str(a.head, "session"));
        assertTrue(a.head.get("ms").getAsLong() > 4_000);
        assertFalse("no phase on success", a.head.has("phase"));
    }

    @Test
    public void aPersistentChallengeIsNeedsPersonWithChallenge() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs();
            }
        };
        long t0 = clock.elapsedMs();
        NativeHelpers.Answer a = browse("{\"url\":\"https://www.ozon.ru/product/elka-1/\",\"fn\":\"f\",\"waitFor\":{\"fn\":\"readOffer\"},\"interactive\":false,\"timeout\":20000}");
        assertEquals("needs_person", a.error());
        assertEquals(Arrays.asList("challenge"), blockers(a));
        long took = clock.elapsedMs() - t0;
        assertTrue("answered once the check lasted 6 s, not at the 20 s timeout: " + took, took >= Challenge.PERSIST_MS && took < 12_000);
        assertEquals("Доступ ограничен", Util.str(a.head, "title"));
        assertEquals(403, a.head.get("status").getAsInt());
        assertEquals("person", Util.str(a.head, "phase"));
        assertTrue(a.head.get("waited_ms").getAsLong() >= 5_000);
        assertTrue(Util.str(a.head, "message"), Util.str(a.head, "message").contains("bot check"));
        assertTrue(shown.isEmpty());
    }

    @Test
    public void aCaptchaFrameAddsCaptchaAndInteractiveShowsItOnce() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs();
                p.captcha = true;
            }
        };
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"waitFor\":{\"selector\":\".price\"},\"interactive\":false}");
        assertEquals("needs_person", a.error());
        assertEquals(Arrays.asList("challenge", "captcha"), blockers(a));
        // interactive: the person completes it once; then the page shows what the app waited for.
        NativeHelpers.Answer b = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"waitFor\":{\"selector\":\".price\"},\"timeout\":30000}");
        assertTrue(b.json(), b.ok());
        assertEquals(1, shown.size());
        assertEquals("Complete the check on shop.test so Ёлка can read the page.", shown.get(0));
        assertEquals("done", Util.str(b.head, "person"));
    }

    @Test
    public void aChallengeStillThereAtTheTimeoutIsNeedsPersonNotWaitTimeout() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs() + 1_000; // after the first look
            }
        };
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"waitFor\":{\"selector\":\".price\"},\"interactive\":false,\"timeout\":4000}");
        assertEquals("needs_person", a.error());
        assertEquals(Arrays.asList("challenge"), blockers(a));
        assertEquals("wait", Util.str(a.head, "phase"));
        // Without a challenge the same timeout is wait_timeout, with the page's title and status.
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.readyAt = -1;
            }
        };
        NativeHelpers.Answer w = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"waitFor\":{\"selector\":\".price\"},\"interactive\":false,\"timeout\":4000}");
        assertEquals("wait_timeout", w.error());
        assertEquals("wait", Util.str(w.head, "phase"));
        assertEquals("Ёлка — купить", Util.str(w.head, "title"));
        assertEquals(200, w.head.get("status").getAsInt());
        assertTrue(w.head.get("waited_ms").getAsLong() >= 2_000);
        assertTrue(w.head.has("ms") && w.head.has("session"));
    }

    @Test
    public void phasesOfFailures() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.loadFails = "net::ERR_NAME_NOT_RESOLVED";
            }
        };
        NativeHelpers.Answer load = browse("{\"url\":\"https://nope.test/\",\"fn\":\"f\"}");
        assertEquals("load_failed", load.error());
        assertEquals("load", Util.str(load.head, "phase"));
        assertEquals(0, load.head.get("waited_ms").getAsLong());
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.runOutcome = HiddenPage.RunOutcome.failed("script_error", "boom", "Error: boom");
            }
        };
        NativeHelpers.Answer run = browse("{\"url\":\"https://shop.test/\",\"fn\":\"f\"}");
        assertEquals("script_error", run.error());
        assertEquals("run", Util.str(run.head, "phase"));
        assertEquals("Ёлка — купить", Util.str(run.head, "title"));
    }

    @Test
    public void aSnapshotNeverShowsThePerson() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.blockers = Arrays.asList("login");
            }
        };
        NativeHelpers.Answer a = helpers.browse("elka", d("{\"url\":\"https://shop.test/account\",\"fn\":\"f\",\"interactive\":true,\"show\":true}"),
                AgentCalls.NEVER, NativeHelpers.ORIGIN_SNAPSHOT);
        assertEquals("needs_person", a.error());
        assertTrue(Util.str(a.head, "message").contains("interactive: false"));
        assertTrue(shown.isEmpty());
        assertEquals("snapshot", log.entries("elka", 1).get(0).origin);
    }

    // MARK: The activity log

    @Test
    public void browseOutcomesAndLogLinesGoToTheAppsLog() {
        files.write("relay-apps/acct/elka/data.json", "{}".getBytes(StandardCharsets.UTF_8)); // the app is on the device
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.readyAt = -1;
            }
        };
        browse("{\"url\":\"https://www.ozon.ru/product/elka-1/?at=TOKEN-IN-QUERY#x\",\"fn\":\"f\",\"waitFor\":{\"fn\":\"readOffer\"},\"interactive\":false,\"timeout\":3000}");
        NativeHelpers.Answer l = helpers.log("elka", d("{\"level\":\"warn\",\"text\":\"price widget: no offer\"}"), "widget");
        assertTrue(l.ok());
        assertEquals("{\"ok\":true}", l.json());
        helpers.log("elka", d("{\"level\":\"loud\",\"text\":\"" + repeat('x', 700) + "\"}"), "app");
        List<ActivityLog.Entry> entries = log.entries("elka", 20);
        assertEquals(3, entries.size());
        ActivityLog.Entry b = entries.get(0);
        assertEquals("browse", b.kind);
        assertEquals("app", b.origin);
        assertEquals("wait_timeout", b.code);
        assertEquals("https://www.ozon.ru/product/elka-1/", b.url);
        assertEquals("Ёлка — купить", b.title);
        assertEquals(Integer.valueOf(200), b.status);
        assertEquals("shared", b.session);
        assertNotNull(b.message);
        assertEquals("log", entries.get(1).kind);
        assertEquals("warn", entries.get(1).level);
        assertEquals("price widget: no offer", entries.get(1).text);
        assertEquals("an unknown level is info", "info", entries.get(2).level);
        assertEquals(500, entries.get(2).text.length());
        String all = ActivityLog.json(entries).toString();
        assertFalse(all.contains("TOKEN"));
        // Persisted in the app's folder and read back by a new log (a relaunch).
        assertTrue(files.exists("relay-apps/acct/elka/native/log.json"));
        ActivityLog again = new ActivityLog(files, "relay-apps/acct");
        assertEquals(ActivityLog.json(entries).toString(), ActivityLog.json(again.entries("elka", 50)).toString());
    }

    @Test
    public void theLogKeepsTheLast50AndForgets() {
        files.write("relay-apps/acct/elka/data.json", new byte[]{'{', '}'});
        for (int i = 0; i < 60; i++) {
            log.append("elka", new ActivityLog.Entry(1_000 + i, "log", "app", "ok").text("line " + i, "info"));
        }
        List<ActivityLog.Entry> all = log.entries("elka", 100);
        assertEquals(50, all.size());
        assertEquals("line 10", all.get(0).text);
        assertEquals("line 59", all.get(49).text);
        assertEquals(20, log.entries("elka", 20).size());
        assertEquals("line 40", log.entries("elka", 20).get(0).text);
        assertEquals(10, log.since("elka", 1_050, null).size());
        assertEquals(0, log.since("elka", 1_050, "snapshot").size());
        ActivityLog reloaded = new ActivityLog(files, "relay-apps/acct");
        assertEquals(50, reloaded.entries("elka", 50).size());
        log.clear("elka");
        assertEquals(0, log.entries("elka", 50).size());
        assertFalse(files.exists("relay-apps/acct/elka/native/log.json"));
        // An app the device does not have: kept in memory only.
        log.append("ghost", new ActivityLog.Entry(1, "log", "debug", "ok").text("x", "info"));
        assertEquals(1, log.entries("ghost", 5).size());
        assertFalse(files.exists("relay-apps/acct/ghost/native/log.json"));
        // Deleted with the app: the folder goes (AppCache.forget), and the memory with forget().
        log.append("elka", new ActivityLog.Entry(2, "log", "app", "ok").text("y", "info"));
        files.delete("relay-apps/acct/elka");
        log.forget("elka");
        assertEquals(0, log.entries("elka", 50).size());
    }

    @Test
    public void urlsKeepSchemeHostAndPathOnly() {
        assertEquals("https://www.ozon.ru/product/elka-1/", ActivityLog.redact("https://www.ozon.ru/product/elka-1/?at=abc&sid=1#reviews"));
        assertEquals("https://host.test:8443/a", ActivityLog.redact("https://user:pass@host.test:8443/a?x=1"));
        assertEquals("https://host.test", ActivityLog.redact("https://host.test?x"));
        assertEquals("not a url", ActivityLog.redact("not a url?secret=1"));
        assertEquals(300, ActivityLog.redact("https://h.test/" + repeat('a', 400)).length());
        ActivityLog.Entry e = new ActivityLog.Entry(1, "browse", "app", "needs_person").title(repeat('t', 100)).message(repeat('m', 300));
        assertEquals(80, e.title.length());
        assertEquals(200, e.message.length());
    }

    // MARK: app_browse_debug

    @Test
    public void debugArgs() {
        BrowseDebug.Request r = BrowseDebug.parse(d("{\"url\":\"https://www.ozon.ru/product/1/\"}")).request;
        assertNull(r.app);
        assertEquals("shared", r.session);
        assertFalse(r.interactive);
        assertTrue(r.screenshot);
        assertEquals(30_000, r.timeoutMs);
        assertNull(r.waitFor);
        assertNull(r.fn);
        assertEquals("bad_args", BrowseDebug.parse(d("{}")).error);
        assertEquals("invalid_url", BrowseDebug.parse(d("{\"url\":\"ftp://x/\"}")).error);
        assertEquals("invalid_url", BrowseDebug.parse(d("{\"url\":\"/relative\"}")).error);
        assertEquals("bad_args", BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"session\":\"incognito\"}")).error);
        assertEquals("bad_args", BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"wait_for\":5}")).error);
        assertEquals("bad_args", BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"timeout_ms\":\"soon\"}")).error);
        assertEquals(1_000, BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"timeout_ms\":5}")).request.timeoutMs);
        assertEquals(120_000, BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"timeout_ms\":999999}")).request.timeoutMs);
        BrowseDebug.Request full = BrowseDebug.parse(d("{\"app\":\" Elka \",\"url\":\"https://x.test/\",\"wait_for\":\"[data-widget=webPrice]\","
                + "\"fn\":\"return document.title\",\"session\":\"isolated\",\"interactive\":true,\"screenshot\":false}")).request;
        assertEquals("elka", full.app);
        assertEquals("[data-widget=webPrice]", full.waitFor.selector);
        assertTrue(full.fn.startsWith("async function () {"));
        assertEquals("isolated", full.session);
        assertTrue(full.interactive);
        assertFalse(full.screenshot);
        for (String fn : new String[]{"() => !!document.querySelector('.p')", "async () => 1", "function () { return 1 }", "el => el", "  (a) => a"}) {
            assertTrue(fn, BrowseDebug.looksLikeFunction(fn));
            assertEquals(fn, BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"wait_for\":" + new com.google.gson.JsonPrimitive(fn) + "}")).request.waitFor.function);
        }
        for (String sel : new String[]{".price", "#offer", "div[data-x]", "span > b", "functional-thing"}) {
            assertFalse(sel, BrowseDebug.looksLikeFunction(sel));
        }
        BrowseRequest br = full.browseRequest();
        assertNull("never kept", br.keep);
        assertEquals("isolated", br.session);
        assertEquals(BrowseDebug.PERSON_TIMEOUT_MS, br.personTimeoutMs);
    }

    @Test
    public void cookieNamesNeverValues() {
        assertEquals(Arrays.asList("sid", "theme", "__Secure-x"), BrowseDebug.cookieNames("sid=abc; theme=dark;  __Secure-x=1; sid=again; bare"));
        assertEquals(Collections.<String>emptyList(), BrowseDebug.cookieNames(null));
        JsonObject c = BrowseDebug.cookies("https://www.ozon.ru/p?q=1", null, "a=SECRET1; b=SECRET2");
        assertEquals("www.ozon.ru", Util.str(c, "host"));
        assertEquals(0, c.getAsJsonObject("before").get("count").getAsInt());
        assertEquals(2, c.getAsJsonObject("after").get("count").getAsInt());
        assertEquals("[\"a\",\"b\"]", c.getAsJsonObject("after").get("names").toString());
        assertFalse(c.toString().contains("SECRET"));
    }

    @Test
    public void debugRunReportsWithoutCookieValues() {
        files.write("relay-apps/acct/elka/data.json", new byte[]{'{', '}'});
        BrowseDebug.Request r = BrowseDebug.parse(d("{\"app\":\"elka\",\"url\":\"https://www.ozon.ru/product/elka-1/?token=QSECRET\","
                + "\"wait_for\":\"() => !!document.querySelector('[data-widget=webPrice]')\",\"fn\":\"() => ({price: 1990})\"}")).request;
        NativeHelpers.DebugRun run = helpers.debugBrowse("elka", r, AgentCalls.NEVER);
        JsonObject rep = run.report;
        assertEquals(rep.toString(), "ok", Util.str(rep, "outcome"));
        assertEquals("the log's spelling: no query, no fragment", "https://www.ozon.ru/product/elka-1/", Util.str(rep, "url"));
        assertEquals(200, rep.get("status").getAsInt());
        assertEquals("Ёлка — купить", Util.str(rep, "title"));
        assertEquals("[]", rep.get("blockers").toString());
        assertEquals("shared", Util.str(rep, "session"));
        JsonObject t = rep.getAsJsonObject("timings");
        for (String k : new String[]{"load_ms", "settle_ms", "wait_ms", "run_ms", "total_ms"}) assertTrue(k, t.has(k));
        assertEquals(1_000, t.get("load_ms").getAsLong());
        assertEquals(400, t.get("settle_ms").getAsLong());
        assertTrue(rep.get("wait_for_matched").getAsBoolean());
        assertEquals("fn's value as JSON text", "{\"price\":1990}", rep.get("value").getAsString());
        assertTrue(Util.str(rep, "text").startsWith("Ёлка искусственная"));
        assertEquals(50, rep.getAsJsonArray("console").size());
        assertEquals("line 59", Util.str(rep.getAsJsonArray("console").get(49).getAsJsonObject(), "text"));
        JsonObject cookies = rep.getAsJsonObject("cookies");
        assertEquals("www.ozon.ru", Util.str(cookies, "host"));
        assertEquals("[\"sid\",\"theme\"]", cookies.getAsJsonObject("before").get("names").toString());
        assertEquals(2, cookies.getAsJsonObject("after").get("count").getAsInt());
        assertEquals("Mozilla/5.0 (Linux; Android 15) Relay", Util.str(rep, "user_agent"));
        assertNotNull(run.jpeg);
        assertFalse("no cookie value anywhere", rep.toString().contains("SECRET-SESSION-VALUE"));
        assertTrue("the page was closed", made.get(0).closed);
        // The app's log has the run, origin debug, without the query.
        ActivityLog.Entry e = log.entries("elka", 1).get(0);
        assertEquals("debug", e.origin);
        assertEquals("https://www.ozon.ru/product/elka-1/", e.url);
        assertFalse(ActivityLog.json(log.entries("elka", 50)).toString().contains("QSECRET"));
    }

    @Test
    public void debugRunOfAFailureAndWithoutFnOrWaitFor() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs();
            }
        };
        BrowseDebug.Request r = BrowseDebug.parse(d("{\"url\":\"https://www.ozon.ru/product/elka-1/\",\"wait_for\":\"[data-widget=webPrice]\",\"session\":\"isolated\",\"screenshot\":false}")).request;
        NativeHelpers.DebugRun run = helpers.debugBrowse(null, r, AgentCalls.NEVER);
        JsonObject rep = run.report;
        assertEquals("needs_person", Util.str(rep, "outcome"));
        assertEquals("[\"challenge\"]", rep.get("blockers").toString());
        assertEquals("isolated", Util.str(rep, "session"));
        assertFalse(rep.get("wait_for_matched").getAsBoolean());
        assertFalse("no fn: no value", rep.has("value"));
        assertEquals(0, rep.getAsJsonObject("cookies").getAsJsonObject("after").get("count").getAsInt());
        assertNull(run.jpeg);
        assertTrue("no app: nothing logged", log.entries("elka", 50).isEmpty());
        setup = null;
        JsonObject plain = helpers.debugBrowse(null, BrowseDebug.parse(d("{\"url\":\"https://x.test/\"}")).request, AgentCalls.NEVER).report;
        assertEquals("ok", Util.str(plain, "outcome"));
        assertTrue(plain.get("wait_for_matched").isJsonNull());
        assertFalse(plain.has("value"));
        // isolated without multi-profile
        isolatedSupported = false;
        JsonObject un = helpers.debugBrowse(null, BrowseDebug.parse(d("{\"url\":\"https://x.test/\",\"session\":\"isolated\"}")).request, AgentCalls.NEVER).report;
        assertEquals("session_unsupported", Util.str(un, "outcome"));
    }

    @Test
    public void scrubReplacesCookieValuesNotShortOnes() {
        String header = "xcid=0f3a9c1e77d24b8f; abt=1; __Secure-ETC=hello%20world%21; lang=ru";
        List<String> secrets = BrowseDebug.secrets(header, null, "xcid=0f3a9c1e77d24b8f");
        assertEquals(Arrays.asList("0f3a9c1e77d24b8f", "hello%20world%21", "hello world!"), secrets);
        String ozon = "--DEBUG_INFO-- {\"xcid\":\"0f3a9c1e77d24b8f\",\"abt\":1,\"page\":1}";
        assertEquals("--DEBUG_INFO-- {\"xcid\":\"[cookie]\",\"abt\":1,\"page\":1}", BrowseDebug.scrub(ozon, secrets));
        assertEquals("the percent-decoded spelling too", "note: [cookie] and [cookie]", BrowseDebug.scrub("note: hello world! and hello%20world%21", secrets));
        assertEquals("a short value (\"1\", \"ru\") is left alone", "page 1 of 10, lang ru", BrowseDebug.scrub("page 1 of 10, lang ru", secrets));
        // Longest first: a value inside a longer one does not leave the rest behind.
        List<String> nested = BrowseDebug.secrets("a=abcdef; b=abcdefgh123");
        assertEquals("[[cookie]]", BrowseDebug.scrub("[abcdefgh123]", nested));
        assertEquals("x", BrowseDebug.scrub("x", null));
        assertEquals(Arrays.asList("quoted-value"), BrowseDebug.secrets("q=\"quoted-value\""));
        assertEquals("caf\u00e9-latte", BrowseDebug.percentDecode("caf%C3%A9-latte"));
        assertEquals("bad%zzvalue", BrowseDebug.percentDecode("bad%zzvalue"));
    }

    @Test
    public void theDebugReportScrubsValuesThePagePrintsOrLogs() {
        files.write("relay-apps/acct/elka/data.json", new byte[]{'{', '}'});
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.leaks = true;
                p.runValue = "{\"cookie\":\"sid=SECRET-SESSION-VALUE; theme=dark\"}";
            }
        };
        NativeHelpers.DebugRun run = helpers.debugBrowse("elka", BrowseDebug.parse(d("{\"app\":\"elka\",\"url\":\"https://shop.test/leak\",\"fn\":\"() => ({cookie: document.cookie})\"}")).request,
                AgentCalls.NEVER);
        String all = run.report.toString();
        assertFalse(all, all.contains("SECRET-SESSION-VALUE"));
        assertTrue(Util.str(run.report, "text"), Util.str(run.report, "text").contains("sid=[cookie]; theme=dark"));
        assertEquals("--DEBUG_INFO-- {\"xcid\":\"[cookie]\",\"page\":1}", Util.str(run.report.getAsJsonArray("console").get(0).getAsJsonObject(), "text"));
        assertEquals("sid [cookie]", Util.str(run.report, "title"));
        assertEquals("{\"cookie\":\"sid=[cookie]; theme=dark\"}", Util.str(run.report, "value"));
        assertEquals("[\"sid\",\"theme\"]", run.report.getAsJsonObject("cookies").getAsJsonObject("after").get("names").toString());
        assertFalse("nor in the app's log", ActivityLog.json(log.entries("elka", 50)).toString().contains("SECRET-SESSION-VALUE"));
    }


    // MARK: Review fixes

    @Test
    public void anAppUpdateKeepsTheLog() {
        org.relaychat.agent.apps.AppCache cache = new org.relaychat.agent.apps.AppCache(files, "acct");
        assertEquals("relay-apps/acct", cache.dir);
        byte[] v = "{}".getBytes(StandardCharsets.UTF_8);
        assertTrue(cache.writeVersion("elka", "v1", v, null));
        log.append("elka", new ActivityLog.Entry(1, "log", "app", "ok").text("before the update", "info"));
        assertTrue(files.exists("relay-apps/acct/elka/native/log.json"));
        assertTrue(cache.writeVersion("elka", "v2", v, "v1"));
        assertTrue(cache.writeVersion("elka", "v3", v, "v2"));
        assertEquals(Arrays.asList("v2", "v3"), cache.versionsOnDisk("elka"));
        assertTrue("pruning versions never touches the log", files.exists("relay-apps/acct/elka/native/log.json"));
        assertEquals("before the update", new ActivityLog(files, "relay-apps/acct", clock).entries("elka", 5).get(0).text);
    }

    @Test
    public void noWaitForAChallengeThatClearsThenFnRuns() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs();
                p.challengeUntil = clock.elapsedMs() + 3_000;
            }
        };
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"interactive\":false,\"timeout\":20000}");
        assertTrue(a.json(), a.ok());
        assertEquals(1, made.get(0).runs);
        assertEquals(200, a.head.get("status").getAsInt());
    }

    @Test
    public void noWaitForAChallengeThatLastsIsNeedsPersonAndFnNeverRuns() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.challengeFrom = clock.elapsedMs();
            }
        };
        long t0 = clock.elapsedMs();
        NativeHelpers.Answer a = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"interactive\":false,\"timeout\":20000}");
        assertEquals("needs_person", a.error());
        assertEquals(Arrays.asList("challenge"), blockers(a));
        assertEquals(0, made.get(0).runs);
        assertTrue(clock.elapsedMs() - t0 < 12_000);
        // The deadline before 6 s: still needs_person, never fn on a check page.
        NativeHelpers.Answer b = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"interactive\":false,\"timeout\":3000}");
        assertEquals("needs_person", b.error());
        assertEquals(Arrays.asList("challenge"), blockers(b));
        assertTrue(Util.str(b.head, "message"), Util.str(b.head, "message").contains("at the timeout"));
        assertEquals(0, made.get(1).runs);
        // interactive: shown once, then fn runs on the real page.
        NativeHelpers.Answer c = browse("{\"url\":\"https://shop.test/p\",\"fn\":\"f\",\"timeout\":20000}");
        assertTrue(c.json(), c.ok());
        assertEquals(Arrays.asList("Complete the check on shop.test so Ёлка can read the page."), shown);
    }

    @Test
    public void logMessagesKeepUrlsWithoutQueries() {
        ActivityLog.Entry e = new ActivityLog.Entry(1, "fetch", "app", "invalid_url")
                .message("relay.fetch needs an absolute http(s) URL, got \"https://api.test/v1/price?key=K-SECRET#x\" (and http://b.test/p?q=1)");
        assertEquals("relay.fetch needs an absolute http(s) URL, got \"https://api.test/v1/price\" (and http://b.test/p)", e.message);
        assertEquals("no url here", ActivityLog.redactUrls("no url here"));
    }

    @Test
    public void aSnapshotNeverKeepsOrClosesPages() {
        assertTrue(browse("{\"url\":\"https://shop.test/a\",\"fn\":\"f\",\"keep\":\"shop\"}").ok());
        assertEquals(1, helpers.pages());
        NativeHelpers.Answer s = helpers.browse("elka", d("{\"url\":\"https://shop.test/a\",\"fn\":\"f\",\"keep\":\"shop\"}"), AgentCalls.NEVER, NativeHelpers.ORIGIN_SNAPSHOT);
        assertTrue(s.json(), s.ok());
        assertFalse("not the kept page", parsed(s).get("kept").getAsBoolean());
        assertEquals("a new page, closed after the call", 2, made.size());
        assertTrue(made.get(1).closed);
        assertEquals(0, helpers.closePages("elka", null, NativeHelpers.ORIGIN_SNAPSHOT));
        assertEquals(1, helpers.pages());
        assertEquals(1, helpers.closePages("elka", null, NativeHelpers.ORIGIN_APP));
    }

    @Test
    public void relayLogIsLimitedTo60LinesAMinute() {
        int dropped = 0;
        for (int i = 0; i < 75; i++) {
            NativeHelpers.Answer a = helpers.log("elka", d("{\"text\":\"line " + i + "\"}"), "widget");
            assertTrue(a.ok());
            if (a.head.has("dropped")) dropped++;
        }
        assertEquals(15, dropped);
        List<ActivityLog.Entry> now = log.entries("elka", 50);
        assertEquals("line 59", now.get(now.size() - 1).text);
        clock.advance(61_000);
        // Once the minute is over, one line says how many went (read or written next).
        List<ActivityLog.Entry> later = log.entries("elka", 50);
        ActivityLog.Entry note = later.get(later.size() - 1);
        assertEquals("warn", note.level);
        assertEquals("relay.log: 15 lines dropped (over 60 a minute)", note.text);
        assertEquals("widget", note.origin);
        assertTrue(helpers.log("elka", d("{\"text\":\"next minute\"}"), "widget").ok());
        assertEquals("next minute", log.entries("elka", 1).get(0).text);
        assertEquals("one note only", 1, countText(log.entries("elka", 50), "lines dropped"));
    }

    static int countText(List<ActivityLog.Entry> list, String part) {
        int n = 0;
        for (ActivityLog.Entry e : list) if (e.text != null && e.text.contains(part)) n++;
        return n;
    }

    @Test
    public void jwtShapedStringsBecomeToken() {
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdEFGH_ij";
        assertEquals("Authorization: Bearer [token]", BrowseDebug.scrub("Authorization: Bearer " + jwt, null));
        assertEquals("eyJshort.x.y", BrowseDebug.scrub("eyJshort.x.y", null));
        JsonObject head = new JsonObject();
        head.addProperty("ok", true);
        head.addProperty("title", "token " + jwt);
        JsonObject rep = BrowseDebug.report(new NativeHelpers.Answer(head, "\"" + jwt + "\"", null), true, new JsonObject(), null, "t " + jwt,
                new JsonArray(), null, "UA");
        assertFalse(rep.toString().contains("eyJhbGci"));
        assertEquals("\"[token]\"", Util.str(rep, "value"));
    }

    @Test
    public void aFrozenPageIsNotReadAfterTheDebugRun() {
        setup = new Setup() {
            @Override
            public void apply(Page p) {
                p.frozen = true;
            }
        };
        NativeHelpers.DebugRun run = helpers.debugBrowse(null, BrowseDebug.parse(d("{\"url\":\"https://shop.test/\"}")).request, AgentCalls.NEVER);
        assertEquals("page_frozen", Util.str(run.report, "outcome"));
        assertEquals(0, made.get(0).textReads);
        assertNull(run.jpeg);
        assertEquals("", Util.str(run.report, "text"));
        assertTrue("the broken page is closed: no pool slot held", made.get(0).closed);
        assertEquals(0, helpers.pages());
    }

    @Test
    public void bigValuesAreCapped() {
        JsonObject head = new JsonObject();
        head.addProperty("ok", true);
        String big = "\"" + repeat('v', 5_000) + "\"";
        JsonObject rep = BrowseDebug.report(new NativeHelpers.Answer(head, big, null), true, new JsonObject(), null, repeat('t', 3_000), null, null, "UA");
        assertEquals(4_001, Util.str(rep, "value").length());
        assertTrue(Util.str(rep, "value").endsWith("…"));
        assertEquals(2_000, Util.str(rep, "text").length());
    }

    static JsonObject parsed(NativeHelpers.Answer a) {
        return JsonParser.parseString(a.json()).getAsJsonObject();
    }

    static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }
}
