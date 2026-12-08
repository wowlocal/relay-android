package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Background tabs (docs relay-background-tabs.md): the pool, its limits, the capability, origin, tap, idle and
 * one-playing rules, the closings, the status JSON, the events and the activity log, over fake pages on a manual clock.
 */
public class BackgroundTabsTest {
    static final String ME = "0";
    static final String APP = "music";
    final ManualClock clock = new ManualClock(1_764_000_000_000L);
    final List<FakeTab> made = new ArrayList<FakeTab>();
    final List<JsonObject> events = new ArrayList<JsonObject>();
    final List<String> eventApps = new ArrayList<String>();
    int changes;
    /** The head's relay.json "background" per app (absent: none declared). */
    final Map<String, List<String>> declared = new HashMap<String, List<String>>();
    final ActivityLog activity = new ActivityLog(null, null, clock);
    boolean factoryWorks = true;

    final class FakeTab implements BackgroundTabs.TabPage {
        final String app;
        final String name;
        final boolean audio;
        BackgroundTabs.Sink sink;
        String loaded;
        int loads;
        int runs;
        boolean closed;
        boolean crashed;
        final List<String> actions = new ArrayList<String>();
        String runValue = "\"v\"";

        FakeTab(String app, String name, boolean audio) {
            this.app = app;
            this.name = name;
            this.audio = audio;
        }

        @Override
        public void bind(BackgroundTabs.Sink sink) {
            this.sink = sink;
        }

        @Override
        public void mediaAction(String action, Double value) {
            actions.add(action + (value != null ? " " + value : ""));
            // The fake page answers like the observer: its element plays or pauses.
            if (sink != null && (action.equals("play") || action.equals("pause"))) {
                sink.media(media(action.equals("play"), "Song"));
            }
        }

        @Override
        public String load(String url, long timeoutMs) {
            loads++;
            loaded = url;
            clock.advance(100);
            return null;
        }

        @Override
        public String loadedUrl() {
            return loaded;
        }

        @Override
        public void settle(long timeoutMs) {
            clock.advance(100);
        }

        @Override
        public boolean check(BrowseRequest.WaitFor waitFor, JsonArray args, long timeoutMs) {
            return true;
        }

        @Override
        public List<String> blockers() {
            return Collections.emptyList();
        }

        @Override
        public boolean isFrozen() {
            return false;
        }

        @Override
        public boolean isCrashed() {
            return crashed || closed;
        }

        @Override
        public RunOutcome run(String source, JsonArray args, long timeoutMs) {
            runs++;
            return RunOutcome.value(runValue);
        }

        @Override
        public String url() {
            return loaded;
        }

        @Override
        public String title() {
            return "Apple Music";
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

    final BackgroundTabs tabs = new BackgroundTabs(new BackgroundTabs.Factory() {
        @Override
        public BackgroundTabs.TabPage create(String owner, String appId, String name, String session, boolean audio) {
            if (!factoryWorks) return null;
            FakeTab t = new FakeTab(appId, name, audio);
            made.add(t);
            return t;
        }
    }, new BackgroundTabs.Environment() {
        @Override
        public List<String> declared(String owner, String appId) {
            return declared.get(appId);
        }

        @Override
        public ActivityLog activityLog(String owner) {
            return activity;
        }
    }, clock);

    final NativeHelpers helpers = new NativeHelpers(new NativeFetch(clock), null, new HiddenPage.Factory() {
        @Override
        public HiddenPage create(String appId, String key) {
            throw new AssertionError("background tabs never use relay.browse's pool");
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
            return "Music";
        }

        @Override
        public boolean isForeground() {
            return true;
        }
    }, clock);

    {
        declared.put(APP, Arrays.asList("audio", "keepalive"));
        declared.put("other", Collections.<String>emptyList());
        declared.put("third", Collections.<String>emptyList());
        tabs.setListener(new BackgroundTabs.Listener() {
            @Override
            public void event(String owner, String appId, JsonObject detail) {
                events.add(detail);
                eventApps.add(appId);
            }

            @Override
            public void changed() {
                changes++;
            }
        });
    }

    static JsonObject d(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    static JsonObject media(boolean playing, String title) {
        JsonObject m = new JsonObject();
        m.addProperty("playing", playing);
        m.addProperty("title", title);
        m.addProperty("artist", "Artist");
        m.addProperty("position", 12.34);
        m.addProperty("duration", 200);
        JsonArray a = new JsonArray();
        a.add("play");
        a.add("pause");
        a.add("next");
        a.add("bogus");
        m.add("actions", a);
        return m;
    }

    NativeHelpers.Answer open(String app, String origin, String json) {
        return tabs.open(ME, app, origin, d(json), helpers, AgentCalls.NEVER);
    }

    NativeHelpers.Answer openAudio(String name) {
        return open(APP, "app", "{\"name\":\"" + name + "\",\"url\":\"https://music.test/" + name + "\",\"capabilities\":[\"audio\"],\"tapped\":true}");
    }

    static JsonObject parsed(NativeHelpers.Answer a) {
        return JsonParser.parseString(a.json()).getAsJsonObject();
    }

    FakeTab page(String name) {
        FakeTab last = null;
        for (FakeTab t : made) if (t.name.equals(name)) last = t;
        return last;
    }

    List<ActivityLog.Entry> logOf(String app) {
        return activity.entries(app, 50);
    }

    // MARK: relay.json

    @Test
    public void manifestBackgroundParsesAliasAndIgnoresUnknownNames() {
        AppManifest m = AppManifest.parse(Util.utf8("{\"background\": [\"keepalive\", \"audio\", \"audio\"]}"), null).manifest;
        assertEquals(Arrays.asList("audio", "keepalive"), m.background);
        AppManifest.Parsed alias = AppManifest.parse(Util.utf8("{\"background_audio\": true}"), null);
        assertEquals(Collections.singletonList("audio"), alias.manifest.background);
        assertTrue(alias.problems.isEmpty());
        AppManifest.Parsed unknown = AppManifest.parse(Util.utf8("{\"background\": [\"refresh\", \"keepalive\", 3]}"), null);
        assertEquals(Collections.singletonList("keepalive"), unknown.manifest.background);
        assertEquals("[background lists audio, keepalive, background lists audio, keepalive]", unknown.problems.toString());
        assertEquals(Collections.singletonList("audio"), AppManifest.parse(Util.utf8("{\"background\": [\"audio\"], \"background_audio\": true}"), null).manifest.background);
        assertTrue(AppManifest.parse(Util.utf8("{\"background_audio\": false}"), null).manifest.background.isEmpty());
        assertEquals("[background_audio must be true or false]", AppManifest.parse(Util.utf8("{\"background_audio\": \"yes\"}"), null).problems.toString());
        assertEquals("[background must be a list]", AppManifest.parse(Util.utf8("{\"background\": \"audio\"}"), null).problems.toString());
        // No background: the plain manifest as before; with widgets too.
        assertTrue(AppManifest.parse(Util.utf8("{}"), null).manifest == AppManifest.EMPTY);
        AppManifest withWidgets = AppManifest.parse(Util.utf8("{\"background\": [\"audio\"], \"widgets\": [{\"id\": \"w\", \"entry\": \"w.html\", \"sizes\": [\"s\"]}]}"), null).manifest;
        assertEquals(Collections.singletonList("audio"), withWidgets.background);
        assertEquals(1, withWidgets.widgets.size());
        assertFalse(withWidgets.equals(AppManifest.parse(Util.utf8("{\"widgets\": [{\"id\": \"w\", \"entry\": \"w.html\", \"sizes\": [\"s\"]}]}"), null).manifest));
    }

    // MARK: open, reuse, status

    @Test
    public void openRunsTheBrowseFlowAndAnswersTheStatus() {
        NativeHelpers.Answer a = open(APP, "app", "{\"name\":\"player\",\"url\":\"https://music.apple.com/x?token=1\",\"fn\":\"() => 7\","
                + "\"capabilities\":[\"audio\"],\"label\":\"Apple Music\",\"tapped\":true,\"args\":[]}");
        assertTrue(a.json(), a.ok());
        JsonObject o = parsed(a);
        assertEquals("v", o.get("value").getAsString());
        JsonObject tab = o.getAsJsonObject("tab");
        assertEquals("player", Util.str(tab, "name"));
        assertEquals(APP, Util.str(tab, "app"));
        assertEquals("https://music.apple.com/x?token=1", Util.str(tab, "url"));
        assertEquals("Apple Music", Util.str(tab, "title"));
        assertEquals("Apple Music", Util.str(tab, "label"));
        assertEquals("[\"audio\"]", tab.get("capabilities").toString());
        assertEquals("ready", Util.str(tab, "state"));
        assertEquals("shared", Util.str(tab, "session"));
        assertEquals(clock.wallMs() - 200, tab.get("since").getAsLong());
        assertEquals(clock.wallMs(), tab.get("last_used").getAsLong());
        assertEquals("an audio tab always has media", "{\"playing\":false}", tab.get("media").toString());
        assertNull(tab.get("last_message"));
        assertEquals(1, made.size());
        assertTrue(made.get(0).audio);
        assertEquals(0, helpers.pages());
        // The state event announces it to the app's surfaces.
        assertEquals(1, events.size());
        assertEquals("state", Util.str(events.get(0), "kind"));
        assertEquals("player", Util.str(events.get(0), "name"));
        assertEquals("ready", Util.str(events.get(0).getAsJsonObject("status"), "state"));
        // The activity log (as iOS): kind background, text "<op> <name>"; the URL without its query.
        ActivityLog.Entry e = logOf(APP).get(0);
        assertEquals("background", e.kind);
        assertEquals("ok", e.code);
        assertEquals("open player", e.text);
        assertEquals("https://music.apple.com/x", e.url);
        assertEquals("{\"at\":" + e.at + ",\"kind\":\"background\",\"origin\":\"app\",\"url\":\"https://music.apple.com/x\",\"code\":\"ok\","
                + "\"title\":\"Apple Music\",\"text\":\"open player\"}", e.json().toString());
    }

    @Test
    public void openReusesTheTabByNameWithoutReloadingUnlessAskedOrANewUrl() {
        assertTrue(openAudio("player").ok());
        FakeTab p = page("player");
        assertEquals(1, p.loads);
        // A reattach (no tap needed, no capabilities restated): the same page, nothing loaded, no fn run.
        NativeHelpers.Answer again = open(APP, "widget", "{\"name\":\"player\",\"url\":\"https://music.test/player\"}");
        assertTrue(again.json(), again.ok());
        assertEquals(1, made.size());
        assertEquals(1, p.loads);
        assertEquals(1, p.runs);
        assertNull("no fn: no value", parsed(again).get("value"));
        assertEquals("[\"audio\"]", parsed(again).getAsJsonObject("tab").get("capabilities").toString());
        // reload: loads again; a new url loads it.
        assertTrue(open(APP, "app", "{\"name\":\"player\",\"url\":\"https://music.test/player\",\"reload\":true}").ok());
        assertEquals(2, p.loads);
        assertTrue(open(APP, "app", "{\"name\":\"player\",\"url\":\"https://music.test/other\"}").ok());
        assertEquals(3, p.loads);
        assertEquals("https://music.test/other", p.loaded);
        // fn on a reused tab runs without a load.
        NativeHelpers.Answer fn = open(APP, "app", "{\"name\":\"player\",\"url\":\"https://music.test/other\",\"fn\":\"() => 1\"}");
        assertEquals("v", parsed(fn).get("value").getAsString());
        assertEquals(3, p.loads);
        assertEquals(1, tabs.count());
    }

    @Test
    public void openWithoutAUrlNeedsAnOpenTab() {
        NativeHelpers.Answer a = open(APP, "app", "{\"name\":\"player\"}");
        assertEquals("bad_args", a.error());
        assertEquals("bad_args", open(APP, "app", "{\"url\":\"https://x.test/\"}").error());
        assertEquals("invalid_url", open(APP, "app", "{\"name\":\"p\",\"url\":\"ftp://x.test/\"}").error());
        assertEquals("bad_args", open(APP, "app", "{\"name\":\"p\",\"url\":\"https://x.test/\",\"capabilities\":[\"video\"]}").error());
        assertEquals("bad_args", open(APP, "app", "{\"name\":\"p\",\"url\":\"https://x.test/\",\"capabilities\":\"audio\"}").error());
        assertEquals(0, tabs.count());
        assertTrue(made.isEmpty());
    }

    @Test
    public void statusOfOneTabOrAllOfTheApp() {
        assertTrue(openAudio("player").ok());
        assertTrue(open(APP, "app", "{\"name\":\"feed\",\"url\":\"https://feed.test/\"}").ok());
        JsonObject one = parsed(tabs.status(ME, APP, "app", d("{\"name\":\"feed\"}")));
        assertTrue(one.get("ok").getAsBoolean());
        assertEquals("feed", Util.str(one.getAsJsonObject("tab"), "name"));
        assertEquals("feed.test", Util.str(one.getAsJsonObject("tab"), "label"));
        assertEquals("[]", one.getAsJsonObject("tab").get("capabilities").toString());
        JsonObject none = parsed(tabs.status(ME, APP, "app", d("{\"name\":\"nope\"}")));
        assertTrue(none.get("tab").isJsonNull());
        JsonObject all = parsed(tabs.status(ME, APP, "app", d("{}")));
        assertEquals(2, all.getAsJsonArray("tabs").size());
        assertEquals(0, parsed(tabs.status(ME, "other", "app", d("{}"))).getAsJsonArray("tabs").size());
        // Another account's tabs are not this one's.
        assertEquals(0, parsed(tabs.status("1", APP, "app", d("{}"))).getAsJsonArray("tabs").size());
    }

    // MARK: Rules

    @Test
    public void limitsAreTwoPerAppAndFourInAll() {
        assertTrue(open(APP, "app", "{\"name\":\"a\",\"url\":\"https://x.test/a\"}").ok());
        assertTrue(open(APP, "app", "{\"name\":\"b\",\"url\":\"https://x.test/b\"}").ok());
        NativeHelpers.Answer third = open(APP, "app", "{\"name\":\"c\",\"url\":\"https://x.test/c\"}");
        assertEquals("limit", third.error());
        assertTrue(third.head.get("message").getAsString().contains("at most 2"));
        // Reusing one of the two is not a new tab.
        assertTrue(open(APP, "app", "{\"name\":\"b\",\"url\":\"https://x.test/b\"}").ok());
        assertTrue(open("other", "app", "{\"name\":\"a\",\"url\":\"https://x.test/a\"}").ok());
        assertTrue(open("other", "app", "{\"name\":\"b\",\"url\":\"https://x.test/b\"}").ok());
        NativeHelpers.Answer fifth = open("third", "app", "{\"name\":\"a\",\"url\":\"https://x.test/a\"}");
        assertEquals("limit", fifth.error());
        assertTrue(fifth.head.get("message").getAsString().contains("at most 4"));
        assertEquals(4, tabs.count());
        // Closing one makes room.
        assertEquals(1, parsed(tabs.close(ME, "other", "app", d("{\"name\":\"a\"}"))).get("closed").getAsInt());
        assertTrue(open("third", "app", "{\"name\":\"a\",\"url\":\"https://x.test/a\"}").ok());
    }

    @Test
    public void capabilitiesMustBeInTheHeadManifest() {
        NativeHelpers.Answer a = open("other", "app", "{\"name\":\"p\",\"url\":\"https://x.test/\",\"capabilities\":[\"audio\"],\"tapped\":true}");
        assertEquals("not_declared", a.error());
        assertTrue(a.head.get("message").getAsString().contains("relay.json"));
        assertEquals("not_declared", open("unknown-app", "app", "{\"name\":\"p\",\"url\":\"https://x.test/\",\"capabilities\":[\"keepalive\"]}").error());
        // A tab without capabilities is allowed for any app.
        assertTrue(open("other", "app", "{\"name\":\"p\",\"url\":\"https://x.test/\",\"capabilities\":[]}").ok());
        assertTrue(open("unknown-app", "app", "{\"name\":\"p\",\"url\":\"https://x.test/\"}").ok());
        assertEquals("not_declared", logOf("other").get(0).code);
    }

    @Test
    public void anAudioTabNeedsATapToBeMadeButNotToReattach() {
        NativeHelpers.Answer a = open(APP, "app", "{\"name\":\"player\",\"url\":\"https://music.test/\",\"capabilities\":[\"audio\"],\"tapped\":false}");
        assertEquals("needs_tap", a.error());
        assertTrue(made.isEmpty());
        // Without audio no tap is needed.
        assertTrue(open(APP, "app", "{\"name\":\"plain\",\"url\":\"https://music.test/\",\"capabilities\":[\"keepalive\"],\"tapped\":false}").ok());
        // Adding audio to an open tab replaces its page: that needs a tap too.
        assertEquals("needs_tap", open(APP, "app", "{\"name\":\"plain\",\"url\":\"https://music.test/\",\"capabilities\":[\"audio\"],\"tapped\":false}").error());
        assertEquals(1, made.size());
        assertTrue(open(APP, "app", "{\"name\":\"plain\",\"url\":\"https://music.test/\",\"capabilities\":[\"audio\"],\"tapped\":true}").ok());
        assertEquals(2, made.size());
        assertTrue("the silent page was replaced", made.get(0).closed);
        assertTrue(made.get(1).audio);
        assertTrue("capabilities only grow on a reattach", tabs.views().get(0).audio && tabs.views().get(0).keepalive);
        // Reattaching to the audio tab: no tap, and no capabilities to restate.
        assertTrue(open(APP, "widget", "{\"name\":\"plain\",\"url\":\"https://music.test/\",\"capabilities\":[\"audio\"],\"tapped\":false}").ok());
        assertTrue(open(APP, "widget", "{\"name\":\"plain\",\"url\":\"https://music.test/\",\"tapped\":false}").ok());
        assertEquals(2, made.size());
    }

    @Test
    public void originsSnapshotOnlyStatusOtherOriginsStatusAndEval() {
        assertTrue(openAudio("player").ok());
        assertEquals("snapshot", open(APP, "snapshot", "{\"name\":\"x\",\"url\":\"https://x.test/\"}").error());
        assertEquals("snapshot", tabs.eval(ME, APP, "snapshot", d("{\"name\":\"player\",\"fn\":\"() => 1\"}"), AgentCalls.NEVER).error());
        assertEquals("snapshot", tabs.media(ME, APP, "snapshot", d("{\"name\":\"player\",\"action\":\"pause\"}")).error());
        assertEquals("snapshot", tabs.close(ME, APP, "snapshot", d("{}")).error());
        assertTrue(tabs.status(ME, APP, "snapshot", d("{\"name\":\"player\"}")).ok());
        // A card run (a future origin): status and eval, never open, media or close (the same code as iOS).
        assertEquals("snapshot", open(APP, "card", "{\"name\":\"x\",\"url\":\"https://x.test/\"}").error());
        assertEquals("snapshot", tabs.media(ME, APP, "card", d("{\"name\":\"player\",\"action\":\"pause\"}")).error());
        assertEquals("snapshot", tabs.close(ME, APP, "card", d("{}")).error());
        NativeHelpers.Answer e = tabs.eval(ME, APP, "card", d("{\"name\":\"player\",\"fn\":\"() => 1\"}"), AgentCalls.NEVER);
        assertTrue(e.json(), e.ok());
        assertTrue(tabs.status(ME, APP, "card", d("{}")).ok());
        assertEquals(1, tabs.count());
    }

    @Test
    public void evalRunsInTheOpenTab() {
        NativeHelpers.Answer none = tabs.eval(ME, APP, "app", d("{\"name\":\"player\",\"fn\":\"() => 1\"}"), AgentCalls.NEVER);
        assertEquals("no_tab", none.error());
        assertTrue(openAudio("player").ok());
        page("player").runValue = "{\"price\":3}";
        NativeHelpers.Answer a = tabs.eval(ME, APP, "widget", d("{\"name\":\"player\",\"fn\":\"() => 1\",\"args\":[1],\"world\":\"isolated\"}"), AgentCalls.NEVER);
        assertTrue(a.json(), a.ok());
        JsonObject o = parsed(a);
        assertEquals(3, o.getAsJsonObject("value").get("price").getAsInt());
        assertEquals("player", Util.str(o.getAsJsonObject("tab"), "name"));
        assertEquals("isolated", Util.str(o, "world_requested"));
        ActivityLog.Entry last = logOf(APP).get(logOf(APP).size() - 1);
        assertEquals("eval player", last.text);
        assertEquals("widget", last.origin);
        assertEquals("bad_args", tabs.eval(ME, APP, "app", d("{\"name\":\"player\"}"), AgentCalls.NEVER).error());
    }

    @Test
    public void aCrashedPageClosesTheTab() {
        assertTrue(openAudio("player").ok());
        page("player").crashed = true;
        NativeHelpers.Answer a = tabs.eval(ME, APP, "app", d("{\"name\":\"player\",\"fn\":\"() => 1\"}"), AgentCalls.NEVER);
        assertEquals("page_crashed", a.error());
        assertEquals(0, tabs.count());
        JsonObject closed = events.get(events.size() - 1);
        assertEquals("closed", Util.str(closed, "kind"));
        assertEquals("crashed", Util.str(closed, "reason"));
        assertEquals("closed", Util.str(closed.getAsJsonObject("status"), "state"));
        // The renderer going away tells the sink: the tab goes at once.
        assertTrue(openAudio("player").ok());
        page("player").sink.gone();
        assertEquals(0, tabs.count());
        assertEquals("crashed", Util.str(events.get(events.size() - 1), "reason"));
    }

    @Test
    public void noWindowMeansLoadFailedAndNoTab() {
        factoryWorks = false;
        NativeHelpers.Answer a = openAudio("player");
        assertEquals("load_failed", a.error());
        assertEquals(0, tabs.count());
        assertTrue("a tab that never opened sends no event", events.isEmpty());
    }

    @Test
    public void theIdleRuleSparesPlayingAndKeepaliveTabs() {
        assertTrue(openAudio("player").ok());
        assertTrue(open(APP, "app", "{\"name\":\"warm\",\"url\":\"https://x.test/\",\"capabilities\":[\"keepalive\"]}").ok());
        assertTrue(open("other", "app", "{\"name\":\"plain\",\"url\":\"https://x.test/\"}").ok());
        page("player").sink.media(media(true, "Song"));
        clock.advance(BackgroundTabs.IDLE_MS - 1_000);
        assertEquals(0, tabs.sweep());
        // A call keeps a tab: status by name counts.
        assertTrue(tabs.status(ME, "other", "app", d("{\"name\":\"plain\"}")).ok());
        clock.advance(2_000);
        assertEquals(0, tabs.sweep());
        clock.advance(BackgroundTabs.IDLE_MS);
        assertEquals(1, tabs.sweep());
        assertEquals("idle", Util.str(events.get(events.size() - 1), "reason"));
        assertEquals("plain", Util.str(events.get(events.size() - 1), "name"));
        // The playing one and the keepalive one stay; paused, the audio one goes at the next look.
        assertEquals(2, tabs.count());
        page("player").sink.media(media(false, "Song"));
        assertEquals(1, tabs.sweep());
        assertEquals(1, tabs.count());
        assertEquals("warm", tabs.views().get(0).name);
    }

    @Test
    public void aSnapshotsStatusDoesNotKeepATab() {
        assertTrue(open("other", "app", "{\"name\":\"plain\",\"url\":\"https://x.test/\"}").ok());
        clock.advance(BackgroundTabs.IDLE_MS - 1_000);
        assertTrue(tabs.status(ME, "other", "snapshot", d("{\"name\":\"plain\"}")).ok());
        clock.advance(2_000);
        assertEquals(1, tabs.sweep());
        assertEquals("idle", logOf("other").get(logOf("other").size() - 1).code);
    }

    @Test
    public void oneTabPlaysAtATime() {
        assertTrue(openAudio("one").ok());
        assertTrue(openAudio("two").ok());
        page("one").sink.media(media(true, "First"));
        assertEquals("playing", tabs.views().get(0).state);
        assertEquals("First — Artist", tabs.playing().mediaTitle());
        // The second starts by itself (auto-advance): the first is paused.
        page("two").sink.media(media(true, "Second"));
        assertEquals("[pause]", page("one").actions.toString());
        assertEquals("two", tabs.playing().name);
        assertEquals("paused", tabs.views().get(0).state);
        // media play on the first pauses the second first.
        NativeHelpers.Answer a = tabs.media(ME, APP, "app", d("{\"name\":\"one\",\"action\":\"play\"}"));
        assertTrue(a.json(), a.ok());
        assertEquals("[pause]", page("two").actions.toString());
        assertEquals("[pause, play]", page("one").actions.toString());
        assertEquals("one", tabs.playing().name);
        // toggle follows the state; seek needs seconds.
        assertTrue(tabs.media(ME, APP, "app", d("{\"name\":\"one\",\"action\":\"toggle\"}")).ok());
        assertEquals("[pause, play, pause]", page("one").actions.toString());
        assertTrue(tabs.media(ME, APP, "app", d("{\"name\":\"one\",\"action\":\"seek\",\"value\":30}")).ok());
        assertEquals("seek 30.0", page("one").actions.get(3));
        assertEquals("bad_args", tabs.media(ME, APP, "app", d("{\"name\":\"one\",\"action\":\"seek\"}")).error());
        assertEquals("bad_args", tabs.media(ME, APP, "app", d("{\"name\":\"one\",\"action\":\"stop\"}")).error());
        assertEquals("no_tab", tabs.media(ME, APP, "app", d("{\"name\":\"three\",\"action\":\"play\"}")).error());
        ActivityLog.Entry last = logOf(APP).get(logOf(APP).size() - 1);
        assertEquals("media three", last.text);
        assertEquals("no_tab", last.code);
    }

    @Test
    public void mediaNeedsAnAudioTab() {
        assertTrue(open(APP, "app", "{\"name\":\"plain\",\"url\":\"https://x.test/\"}").ok());
        assertEquals("not_declared", tabs.media(ME, APP, "app", d("{\"name\":\"plain\",\"action\":\"play\"}")).error());
        assertTrue(page("plain").actions.isEmpty());
        // A silent tab's media reports are ignored.
        page("plain").sink.media(media(true, "x"));
        assertNull(tabs.views().get(0).media);
    }

    @Test
    public void mediaEventsAndStatusCarryTheMetadata() {
        assertTrue(openAudio("player").ok());
        events.clear();
        page("player").sink.media(media(true, "Song"));
        assertEquals(2, events.size());
        assertEquals("media", Util.str(events.get(0), "kind"));
        assertEquals("state", Util.str(events.get(1), "kind"));
        JsonObject m = events.get(0).getAsJsonObject("status").getAsJsonObject("media");
        assertEquals("{\"playing\":true,\"title\":\"Song\",\"artist\":\"Artist\",\"position\":12.3,\"duration\":200.0,\"actions\":[\"play\",\"pause\",\"next\"]}", m.toString());
        // Only the position moved: no event.
        JsonObject later = media(true, "Song");
        later.addProperty("position", 40);
        page("player").sink.media(later);
        assertEquals(2, events.size());
        assertEquals(40.0, parsed(tabs.status(ME, APP, "app", d("{\"name\":\"player\"}"))).getAsJsonObject("tab").getAsJsonObject("media").get("position").getAsDouble(), 0.01);
    }

    @Test
    public void relayTabPostsBecomeMessagesWithinTheirLimits() {
        assertTrue(open(APP, "app", "{\"name\":\"feed\",\"url\":\"https://x.test/\"}").ok());
        events.clear();
        BackgroundTabs.Sink sink = page("feed").sink;
        sink.message("{\"price\":1}");
        assertEquals(1, events.size());
        assertEquals("message", Util.str(events.get(0), "kind"));
        assertEquals("{\"price\":1}", events.get(0).get("data").toString());
        assertEquals("{\"price\":1}", events.get(0).getAsJsonObject("status").get("last_message").toString());
        // At most 4 a second.
        for (int i = 2; i <= 6; i++) sink.message("{\"price\":" + i + "}");
        assertEquals(4, events.size());
        clock.advance(1_000);
        sink.message("{\"price\":7}");
        assertEquals(5, events.size());
        // At most 64 KB; not JSON is dropped.
        StringBuilder big = new StringBuilder("\"");
        while (big.length() <= BackgroundTabs.MAX_MESSAGE_BYTES) big.append("x");
        big.append('"');
        sink.message(big.toString());
        sink.message("{not json");
        assertEquals(5, events.size());
        JsonObject tab = parsed(tabs.status(ME, APP, "app", d("{\"name\":\"feed\"}"))).getAsJsonObject("tab");
        assertEquals("{\"price\":7}", tab.get("last_message").toString());
        assertEquals(APP, eventApps.get(0));
    }

    @Test
    public void capabilityDroppedByANewHeadClosesTheTabs() {
        assertTrue(openAudio("player").ok());
        assertTrue(open(APP, "app", "{\"name\":\"warm\",\"url\":\"https://x.test/\",\"capabilities\":[\"keepalive\"]}").ok());
        declared.put(APP, Collections.singletonList("keepalive"));
        assertEquals(1, tabs.headChanged(ME, APP));
        assertEquals("capability", Util.str(events.get(events.size() - 1), "reason"));
        assertEquals("player", Util.str(events.get(events.size() - 1), "name"));
        assertTrue(page("player").closed);
        assertEquals("paused before it closed", "[pause]", page("player").actions.toString());
        // Checked at each call too: a head without keepalive, then eval.
        declared.put(APP, Collections.<String>emptyList());
        assertEquals("not_declared", tabs.eval(ME, APP, "app", d("{\"name\":\"warm\",\"fn\":\"() => 1\"}"), AgentCalls.NEVER).error());
        assertEquals(0, tabs.count());
        assertEquals("capability", Util.str(events.get(events.size() - 1), "reason"));
    }

    @Test
    public void closingReasonsAndTheirLog() {
        assertTrue(openAudio("player").ok());
        assertTrue(open(APP, "app", "{\"name\":\"feed\",\"url\":\"https://x.test/\"}").ok());
        JsonObject c = parsed(tabs.close(ME, APP, "app", d("{}")));
        assertEquals(2, c.get("closed").getAsInt());
        assertEquals("app", Util.str(events.get(events.size() - 1), "reason"));
        assertEquals(0, parsed(tabs.close(ME, APP, "app", d("{\"name\":\"feed\"}"))).get("closed").getAsInt());

        assertTrue(openAudio("player").ok());
        assertTrue(tabs.stop(ME, APP, "player"));
        assertFalse(tabs.stop(ME, APP, "player"));
        assertEquals("person", Util.str(events.get(events.size() - 1), "reason"));

        assertTrue(openAudio("player").ok());
        assertEquals(1, tabs.appRemoved(ME, APP));
        assertEquals("removed", Util.str(events.get(events.size() - 1), "reason"));

        assertTrue(openAudio("player").ok());
        assertTrue(tabs.open("1", APP, "app", d("{\"name\":\"p\",\"url\":\"https://x.test/\"}"), helpers, AgentCalls.NEVER).ok());
        assertEquals(1, tabs.ownerSelected("1"));
        assertEquals("account", Util.str(events.get(events.size() - 1), "reason"));
        assertEquals(1, tabs.ownerGone("1"));
        assertEquals(0, tabs.count());

        assertTrue(openAudio("player").ok());
        assertTrue(open("other", "app", "{\"name\":\"x\",\"url\":\"https://x.test/\"}").ok());
        assertEquals(2, tabs.stopAll());

        List<String> closings = new ArrayList<String>();
        for (ActivityLog.Entry e : logOf(APP)) if (e.text.startsWith("close ") && !e.code.equals("ok")) closings.add(e.origin + ":" + e.code);
        assertEquals("[app:app, app:app, person:person, relay:removed, relay:account, relay:account, person:person]", closings.toString());
        ActivityLog.Entry removed = null;
        for (ActivityLog.Entry e : logOf(APP)) if ("removed".equals(e.code)) removed = e;
        assertNotNull(removed);
        assertEquals("the app was deleted", removed.message);
    }

    @Test
    public void memoryTrimClosesIdleNonPlayingTabsFirstAndNeverAPlayingOne() {
        assertTrue(openAudio("player").ok());
        assertTrue(open(APP, "app", "{\"name\":\"warm\",\"url\":\"https://x.test/\",\"capabilities\":[\"keepalive\"]}").ok());
        assertTrue(open("other", "app", "{\"name\":\"old\",\"url\":\"https://x.test/\"}").ok());
        page("player").sink.media(media(true, "Song"));
        clock.advance(BackgroundTabs.TRIM_RECENT_MS + 1);
        assertTrue(open("other", "app", "{\"name\":\"recent\",\"url\":\"https://x.test/\"}").ok());
        // Not critical: only the idle one without keepalive.
        assertEquals(1, tabs.trimMemory(false));
        assertEquals("old", Util.str(events.get(events.size() - 1), "name"));
        assertEquals("memory", Util.str(events.get(events.size() - 1), "reason"));
        // Critical: every tab that does not play.
        assertEquals(2, tabs.trimMemory(true));
        assertEquals(1, tabs.count());
        assertEquals("player", tabs.views().get(0).name);
        assertTrue(tabs.anyAudio());
        assertFalse(tabs.anyKeepalive());
    }

    @Test
    public void thePersonsPlayPause() {
        assertTrue(openAudio("player").ok());
        tabs.personMedia(ME, APP, "player", "toggle");
        assertEquals("[play]", page("player").actions.toString());
        assertTrue(tabs.playing() != null);
        tabs.personMedia(ME, APP, "player", "toggle");
        assertEquals("[play, pause]", page("player").actions.toString());
        ActivityLog.Entry e = logOf(APP).get(logOf(APP).size() - 1);
        assertEquals("person", e.origin);
        assertEquals("media player", e.text);
        assertEquals("pause", e.message);
    }

    @Test
    public void keptBrowsePagesAndTabsArePoolsApart() {
        assertTrue(openAudio("player").ok());
        helpers.closeApp(APP);
        assertEquals(0, helpers.trimMemory());
        assertEquals(0, helpers.sweep());
        assertEquals(1, tabs.count());
        assertFalse(page("player").closed);
    }
}
