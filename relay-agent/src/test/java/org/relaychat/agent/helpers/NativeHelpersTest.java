package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * relay.browse's flow and its hidden pages (iOS {@code RelayAppNative.browse}, docs/relay-agent-browser.md "Native
 * helpers"; docs/relay/AGENT-BROWSER.md §4.6) over fake pages and a fake person, on a manual clock.
 */
public class NativeHelpersTest {
    final ManualClock clock = new ManualClock(1_764_000_000_000L);
    final List<FakePage> made = new ArrayList<FakePage>();
    final List<String> shown = new ArrayList<String>();
    /** What the person does with each page shown to them, in order. */
    final List<String> personAnswers = new ArrayList<String>();
    boolean foreground = true;
    /** What a fresh page does: its blockers until the person had it, then none (a sign-in). */
    List<String> blockersUntilPerson = Collections.emptyList();
    boolean factoryWorks = true;

    final class FakePage implements HiddenPage {
        String loaded;
        String current;
        int loads;
        boolean closed;
        boolean crashed;
        boolean frozen;
        boolean personDone;
        /** Becomes true after this many checks (waitFor). */
        int readyAfterChecks;
        int checks;
        String runValue = "\"v\"";
        RunOutcome runOutcome;
        long loadTakes;
        String loadFails;
        int globals;

        @Override
        public String load(String url, long timeoutMs) {
            loads++;
            loaded = url;
            current = blockersNow().isEmpty() ? url : "https://site.test/login?return_to=/account";
            if (loadTakes > timeoutMs) {
                clock.advance(timeoutMs);
                return "timeout";
            }
            clock.advance(loadTakes);
            return loadFails;
        }

        List<String> blockersNow() {
            return personDone ? Collections.<String>emptyList() : blockersUntilPerson;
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
            checks++;
            return blockersNow().isEmpty() && checks > readyAfterChecks;
        }

        @Override
        public List<String> blockers() {
            return blockersNow();
        }

        @Override
        public boolean isFrozen() {
            return frozen;
        }

        @Override
        public boolean isCrashed() {
            return crashed;
        }

        @Override
        public RunOutcome run(String source, JsonArray args, long timeoutMs) {
            globals++;
            if (runOutcome != null) return runOutcome;
            return RunOutcome.value(runValue.equals("globals") ? String.valueOf(globals) : runValue);
        }

        @Override
        public String url() {
            return current;
        }

        @Override
        public String title() {
            return "T";
        }

        @Override
        public int status() {
            return 200;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public JsonObject debugState() {
            return new JsonObject();
        }
    }

    final NativeHelpers helpers = new NativeHelpers(new NativeFetch(clock), null, new HiddenPage.Factory() {
        @Override
        public HiddenPage create(String appId, String key) {
            if (!factoryWorks) return null;
            FakePage p = new FakePage();
            made.add(p);
            return p;
        }
    }, new HiddenPage.Person() {
        @Override
        public String present(String url, String appId, String appName, String reason, long timeoutMs, AgentCalls.Cancel cancel) {
            shown.add(url + " | " + appName + " | " + reason);
            String answer = personAnswers.isEmpty() ? "done" : personAnswers.remove(0);
            clock.advance(answer.equals("timeout") ? timeoutMs : 11_000);
            if (answer.equals("done") || answer.equals("closed")) {
                for (FakePage p : made) p.personDone = true;
            }
            return answer;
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
            return "Native Helpers";
        }

        @Override
        public boolean isForeground() {
            return foreground;
        }
    }, clock);

    static JsonObject d(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    NativeHelpers.Answer browse(String json) {
        return helpers.browse("native-helpers", d(json), AgentCalls.NEVER);
    }

    static JsonObject parsed(NativeHelpers.Answer a) {
        return JsonParser.parseString(a.json()).getAsJsonObject();
    }

    @Test
    public void valueSplicedAsTheJsonThePageMade() {
        NativeHelpers.Answer a = browse("{\"url\":\"https://site.test/dynamic\",\"fn\":\"() => 1\",\"waitFor\":{\"selector\":\"li.item\"}}");
        assertTrue(a.json(), a.ok());
        JsonObject o = parsed(a);
        assertEquals("v", o.get("value").getAsString());
        assertEquals("page", Util.str(o, "world"));
        assertNull("no world_requested for the page world", o.get("world_requested"));
        assertEquals(200, o.get("status").getAsInt());
        assertFalse(o.get("kept").getAsBoolean());
        assertFalse(o.get("reused").getAsBoolean());
        assertTrue("an unkept page is closed after its call", made.get(0).closed);
        assertEquals(0, helpers.pages());
    }

    @Test
    public void isolatedIsReportedHonestly() {
        JsonObject o = parsed(browse("{\"url\":\"https://site.test/dynamic\",\"fn\":\"() => 1\",\"world\":\"isolated\"}"));
        assertEquals("page", Util.str(o, "world"));
        assertEquals("isolated", Util.str(o, "world_requested"));
        assertTrue(Util.str(o, "note").contains("Android has no isolated world"));
    }

    @Test
    public void waitForPolledEvery250msThenTimesOut() {
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.readyAfterChecks = 1_000;
            }
        };
        long t0 = clock.elapsedMs();
        NativeHelpers.Answer a = browseHooked("{\"url\":\"https://site.test/\",\"fn\":\"f\",\"waitFor\":{\"fn\":\"() => false\"},\"timeout\":2500}");
        assertFalse(a.ok());
        assertEquals("wait_timeout", a.error());
        assertTrue(Util.str(a.head, "message").startsWith("waitFor never returned a truthy value"));
        FakePage p = made.get(made.size() - 1);
        // ~2.5 s budget (less the settle) at 250 ms a check.
        assertTrue("checks " + p.checks, p.checks >= 6 && p.checks <= 12);
        assertTrue(clock.elapsedMs() - t0 >= 2_500);
        // A selector that turns up on the 3rd poll.
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.readyAfterChecks = 2;
            }
        };
        NativeHelpers.Answer ok = browseHooked("{\"url\":\"https://site.test/\",\"fn\":\"f\",\"waitFor\":{\"selector\":\"li\"}}");
        assertTrue(ok.ok());
        assertEquals(3, made.get(made.size() - 1).checks);
    }

    @Test
    public void scriptErrorsAndFrozen() {
        made.clear();
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.runOutcome = HiddenPage.RunOutcome.failed("script_error", "boom", "Error: boom\n at x");
            }
        };
        NativeHelpers.Answer a = browseHooked("{\"url\":\"https://site.test/\",\"fn\":\"() => { throw new Error('boom') }\"}");
        assertEquals("script_error", a.error());
        assertEquals("boom", Util.str(a.head, "message"));
        assertEquals("Error: boom\n at x", Util.str(a.head, "stack"));
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.runOutcome = HiddenPage.RunOutcome.frozen();
            }
        };
        a = browseHooked("{\"url\":\"https://site.test/\",\"fn\":\"() => { while (true) {} }\",\"keep\":\"x\"}");
        assertEquals("timeout", a.error());
        assertTrue("a frozen page is closed even when kept", made.get(made.size() - 1).closed);
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.runOutcome = HiddenPage.RunOutcome.failed("not_serializable", "the value cannot be JSON: cyclic", null);
            }
        };
        assertEquals("not_serializable", browseHooked("{\"url\":\"https://site.test/\",\"fn\":\"f\"}").error());
    }

    interface Hook {
        void made(FakePage p);
    }

    Hook factoryHook;

    NativeHelpers.Answer browseHooked(String json) {
        // The hook runs on the page the factory makes for this call: before the flow uses it.
        final int before = made.size();
        NativeHelpers h = new NativeHelpers(new NativeFetch(clock), null, new HiddenPage.Factory() {
            @Override
            public HiddenPage create(String appId, String key) {
                FakePage p = new FakePage();
                made.add(p);
                if (factoryHook != null) factoryHook.made(p);
                return p;
            }
        }, null, new NativeHelpers.Environment() {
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
        }, clock);
        return h.browse("app", d(json), AgentCalls.NEVER);
    }

    @Test
    public void loadFailureAndSlowLoadGoesOn() {
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.loadFails = "net::ERR_NAME_NOT_RESOLVED";
            }
        };
        NativeHelpers.Answer a = browseHooked("{\"url\":\"https://no-such-host.invalid/\",\"fn\":\"f\"}");
        assertEquals("load_failed", a.error());
        factoryHook = new Hook() {
            @Override
            public void made(FakePage p) {
                p.loadTakes = 60_000;
            }
        };
        a = browseHooked("{\"url\":\"https://slow.test/\",\"fn\":\"f\",\"timeout\":5000}");
        assertTrue("a load still running at the timeout goes on", a.ok());
        assertTrue(parsed(a).get("load_timed_out").getAsBoolean());
    }

    @Test
    public void keepReusesClosesAndForgets() {
        NativeHelpers.Answer k1 = browse("{\"url\":\"https://site.test/dynamic\",\"fn\":\"g\",\"keep\":\"shop\"}");
        made.get(0).runValue = "globals";
        NativeHelpers.Answer k2 = browse("{\"url\":null,\"fn\":\"g\",\"keep\":\"shop\"}");
        assertTrue(k1.ok() && k2.ok());
        assertEquals(1, made.size());
        assertEquals("the same URL does not reload", 1, made.get(0).loads);
        assertTrue(parsed(k2).get("reused").getAsBoolean());
        assertTrue(parsed(k2).get("kept").getAsBoolean());
        browse("{\"url\":\"https://site.test/dynamic\",\"fn\":\"g\",\"keep\":\"shop\",\"reload\":true}");
        assertEquals("reload: true loads it again", 2, made.get(0).loads);
        assertEquals(1, helpers.pages());
        assertEquals(1, helpers.closePages("native-helpers", "shop"));
        assertTrue(made.get(0).closed);
        NativeHelpers.Answer gone = browse("{\"url\":null,\"fn\":\"g\",\"keep\":\"shop\"}");
        assertEquals("bad_args", gone.error());
        assertTrue(Util.str(gone.head, "message").contains("gone"));
    }

    @Test
    public void atMostFourPagesOldestIdleKeptGoesFirstAndIdleSweep() {
        for (int i = 0; i < 4; i++) {
            browse("{\"url\":\"https://site.test/" + i + "\",\"fn\":\"g\",\"keep\":\"k" + i + "\"}");
            clock.advance(1_000);
        }
        assertEquals(4, helpers.pages());
        browse("{\"url\":\"https://site.test/5\",\"fn\":\"g\",\"keep\":\"k5\"}");
        assertEquals(4, helpers.pages());
        assertTrue("the oldest idle kept page went for the new one", made.get(0).closed);
        assertFalse(made.get(1).closed);
        clock.advance(NativeHelpers.KEPT_IDLE_MS - 10_000);
        assertEquals("none idle for 5 min yet", 0, helpers.sweep());
        clock.advance(20_000);
        assertEquals(4, helpers.sweep());
        assertEquals(0, helpers.pages());
        browse("{\"url\":\"https://site.test/a\",\"fn\":\"g\",\"keep\":\"a\"}");
        browse("{\"url\":\"https://site.test/b\",\"fn\":\"g\",\"keep\":\"b\"}");
        assertEquals(2, helpers.trimMemory());
        browse("{\"url\":\"https://site.test/c\",\"fn\":\"g\",\"keep\":\"c\"}");
        helpers.closeApp("native-helpers");
        assertEquals("the app's last screen closed its kept pages", 0, helpers.pages());
    }

    @Test
    public void aCardRunNeverClosesAKeptPage() {
        for (int i = 0; i < 4; i++) {
            browse("{\"url\":\"https://site.test/" + i + "\",\"fn\":\"g\",\"keep\":\"k" + i + "\"}");
            clock.advance(1_000);
        }
        NativeHelpers.Answer a = helpers.browse("native-helpers", d("{\"url\":\"https://site.test/card\",\"fn\":\"g\",\"keep\":\"mine\"}"),
                AgentCalls.NEVER, NativeHelpers.ORIGIN_CARD);
        assertEquals("busy", a.error());
        assertEquals(4, helpers.pages());
        for (int i = 0; i < 4; i++) assertFalse(made.get(i).closed);
        assertEquals(0, helpers.closePages("native-helpers", null, NativeHelpers.ORIGIN_CARD));
        // With room, it runs on a page of its own and leaves none behind (its keep is ignored).
        helpers.closePages("native-helpers", "k0");
        NativeHelpers.Answer b = helpers.browse("native-helpers", d("{\"url\":\"https://site.test/card\",\"fn\":\"g\",\"keep\":\"mine\"}"),
                AgentCalls.NEVER, NativeHelpers.ORIGIN_CARD);
        assertTrue(b.json(), b.ok());
        assertFalse(parsed(b).get("kept").getAsBoolean());
        assertEquals(3, helpers.pages());
    }

    @Test
    public void signInNeededInteractiveFalse() {
        blockersUntilPerson = Arrays.asList("login");
        NativeHelpers.Answer a = browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\",\"interactive\":false}");
        assertEquals("needs_person", a.error());
        assertEquals("[\"login\"]", parsed(a).get("blockers").toString());
        assertEquals("https://site.test/login?return_to=/account", Util.str(a.head, "url"));
        assertTrue(shown.isEmpty());
    }

    @Test
    public void personSignsInDoneThenValue() {
        blockersUntilPerson = Arrays.asList("login");
        long t0 = clock.elapsedMs();
        NativeHelpers.Answer a = browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\",\"waitFor\":{\"fn\":\"() => true\"},\"timeout\":5000}");
        assertTrue(a.json(), a.ok());
        assertEquals(1, shown.size());
        assertEquals("https://site.test/login?return_to=/account | Native Helpers | Sign in on site.test so Native Helpers can read the page.", shown.get(0));
        JsonObject o = parsed(a);
        assertEquals("done", Util.str(o, "person"));
        assertEquals(11_000, o.get("person_ms").getAsLong());
        assertEquals("the address loaded again after the person", 2, made.get(0).loads);
        assertEquals("https://site.test/account", made.get(0).loaded);
        assertTrue("the person's time does not count against the timeout", clock.elapsedMs() - t0 > 5_000);
    }

    @Test
    public void personStopsOrStillBlockedOrTimeoutOrBackground() {
        blockersUntilPerson = Arrays.asList("login");
        personAnswers.add("stopped");
        assertEquals("cancelled", browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\"}").error());
        // Closed without signing in: the page still needs them → needs_person.
        made.clear();
        personAnswers.add("closed_without");
        NativeHelpers.Answer again = browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\"}");
        assertEquals("needs_person", again.error());
        assertTrue(Util.str(again.head, "message").contains("after they had it"));
        personAnswers.add("timeout");
        NativeHelpers.Answer t = browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\",\"personTimeout\":6000}");
        assertEquals("needs_person", t.error());
        assertTrue(Util.str(t.head, "message").contains("personTimeout"));
        foreground = false;
        int before = shown.size();
        NativeHelpers.Answer bg = browse("{\"url\":\"https://site.test/account\",\"fn\":\"f\"}");
        assertEquals("needs_person", bg.error());
        assertEquals("not_shown", Util.str(bg.head, "person"));
        assertEquals("nothing shown in the background", before, shown.size());
    }

    @Test
    public void showAsksThePersonEvenWithoutBlockers() {
        NativeHelpers.Answer a = browse("{\"url\":\"https://site.test/dynamic\",\"fn\":\"f\",\"show\":true}");
        assertTrue(a.ok());
        assertEquals(1, shown.size());
        assertTrue(shown.get(0).endsWith("Native Helpers asked to show you this page."));
    }

    @Test
    public void badArgsAndNoWindow() {
        assertEquals("bad_args", browse("{\"url\":\"https://site.test/\"}").error());
        assertEquals("invalid_url", browse("{\"url\":\"ftp://x/\",\"fn\":\"f\"}").error());
        assertEquals("bad_args", browse("{\"fn\":\"f\"}").error());
        factoryWorks = false;
        assertEquals("load_failed", browse("{\"url\":\"https://site.test/\",\"fn\":\"f\"}").error());
        BrowseRequest r = BrowseRequest.parse(d("{\"url\":\"https://x.test/\",\"fn\":\"f\",\"timeout\":5,\"personTimeout\":99999999}")).request;
        assertEquals(1_000, r.timeoutMs);
        assertEquals(1_800_000, r.personTimeoutMs);
        assertEquals("Enter the code on h so A can read the page.", BrowseRequest.reason(Arrays.asList("two_factor"), "h", "A"));
        assertEquals("h shows a payment step; finish or close it.", BrowseRequest.reason(Arrays.asList("payment"), "h", "A"));
    }

    @Test
    public void answerJsonSplice() {
        JsonObject head = new JsonObject();
        head.addProperty("ok", true);
        NativeHelpers.Answer a = new NativeHelpers.Answer(head, "{\"a\":[1,2]}", null);
        assertEquals("{\"ok\":true,\"value\":{\"a\":[1,2]}}", a.json());
        assertEquals("{\"value\":null}", new NativeHelpers.Answer(new JsonObject(), "null", null).json());
    }
}
