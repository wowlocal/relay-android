package org.relaychat.agent.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.AgentResult;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link BrowsingContext} against iOS {@code RelayBrowsingContext.swift} (descriptor, signature, cutoffs) and the
 * coordinator's {@code readPageText}; the JSON is what Hermes {@code relay_browser/context.py format_note} reads.
 */
public class BrowsingContextTest {
    static final long T0 = 1_764_000_000_000L;
    final ManualClock clock = new ManualClock(T0);
    final FileStore.Memory files = new FileStore.Memory();
    final Object screen = new Object();

    BrowsingContext context() {
        return new BrowsingContext(files, "relay-browsing/u1.json", "android-test", clock);
    }

    @Test
    public void keyIsOriginAndPath() {
        assertEquals("https://example.com/a", BrowsingContext.key("HTTPS://Example.COM/a?x=1#top"));
        assertEquals("https://example.com/", BrowsingContext.key("https://example.com"));
        assertEquals("http://localhost:8893/article.html", BrowsingContext.key("http://localhost:8893/article.html?q"));
        assertEquals("https://x.test/a b", BrowsingContext.key("https://x.test/a%20b"));
        assertEquals("about:blank", BrowsingContext.key("about:blank"));
    }

    @Test
    public void oneLine() {
        assertEquals("a b c", BrowsingContext.oneLine("  a\n\tb   c  ", 80));
        assertEquals("abcd…", BrowsingContext.oneLine("abcdefgh", 5));
        assertEquals("abcde", BrowsingContext.oneLine("abcde", 5));
        // Code points, never half a surrogate pair.
        assertEquals("😀😀…", BrowsingContext.oneLine("😀😀😀😀", 3));
    }

    @Test
    public void visitsMergeByOriginAndPathAndRingOf30() {
        BrowsingContext c = context();
        c.recordVisit("https://shop.test/item?id=1", "Item", "web", "person", null, screen);
        clock.advance(1000);
        c.recordVisit("https://shop.test/item?id=3", "", "web", "person", null, screen);
        List<BrowsingContext.Visit> v = c.visits();
        assertEquals("the same origin and path coalesce", 1, v.size());
        assertEquals("https://shop.test/item?id=3", v.get(0).url);
        assertEquals("an empty title keeps the old one", "Item", v.get(0).title);
        assertEquals(T0, v.get(0).firstAt);
        assertEquals(T0 + 1000, v.get(0).lastAt);
        // Parallel tasks (design "The browsing context"): visits coalesce only when driver, bot and task match, so a
        // bot's visit of the same page is its own, and the person's next visit updates the person's own.
        clock.advance(1000);
        c.recordVisit("https://shop.test/item?id=2#reviews", "", "web", "bot", "agent-browser", "flights", "dm1", new Object());
        v = c.visits();
        assertEquals(2, v.size());
        assertEquals("bot", v.get(1).driver);
        assertEquals("agent-browser", v.get(1).bot);
        assertEquals("flights", v.get(1).task);
        assertEquals("person", v.get(0).driver);
        c.recordVisit("https://shop.test/item", "Item 2", "web", "person", null, screen);
        assertEquals("the person's own visit is updated, not the bot's", 2, c.visits().size());
        assertEquals("Item 2", c.visits().get(0).title);
        assertEquals("bot", c.visits().get(1).driver);
        for (int i = 0; i < 40; i++) {
            c.recordVisit("https://site.test/p" + i, "P" + i, "web", "person", null, screen);
        }
        assertEquals(BrowsingContext.MAX_VISITS, c.visits().size());
        assertEquals("https://site.test/p10", c.visits().get(0).url);
        c.recordVisit("about:blank", "", "web", "person", null, screen);
        assertEquals("https://site.test/p39", c.visits().get(29).url);
    }

    @Test
    public void snapshotsKeepSixAndCut() {
        BrowsingContext c = context();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 9000; i++) big.append('x');
        BrowsingContext.Snapshot s = BrowsingContext.Snapshot.capture("https://a.test/p", "A", big.toString(), big.toString(),
                "  picked \n text " + big, "close", T0);
        assertEquals(2000, s.viewport.length());
        assertEquals(8000, s.text.length());
        assertEquals(500, Util.length(s.selection));
        assertTrue(s.selection.startsWith("picked text x"));
        assertNull(BrowsingContext.Snapshot.capture("https://a.test/p", "A", "", "", " \n ", "close", T0).selection);
        for (int i = 0; i < 8; i++) {
            c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/p" + i, "A", "v", "t", null, "close", T0));
        }
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/p7?again", "A", "v2", "t2", null, "minimize", T0));
        assertEquals("v2", c.snapshot("https://a.test/p7").viewport);
        assertNull(c.snapshot("https://a.test/p1"));
        assertEquals("v2", c.snapshot(null).viewport);
    }

    @Test
    public void descriptorShapeAsIOS() {
        BrowsingContext c = context();
        c.recordVisit("https://news.test/old", "Old news", "web", "person", null, screen);
        clock.advance(60_000);
        c.recordVisit("https://kettle.test/review?utm=1", "Lumen K-7 kettle:\n a field review", "web", "person", null, screen);
        c.setLiveState("minimized", screen, "https://kettle.test/review");
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://kettle.test/review", "K", "v", "t", "boils in 90 s", "minimize", clock.wallMs()));
        // A bot task's visit (parallel tasks): never the page; in recent with its driver and bot, its title only in its DM.
        clock.advance(1_000);
        c.recordVisit("https://flights.test/search?token=abc", "Flights", "web", "bot", "Agent Browser", "flights", "dm1", new Object());
        c.recordApp("water", "Hydration", "Water Bot", true);
        BrowsingContext.Prepared p = c.prepare("dm1");
        assertNotNull(p);
        JsonObject o = p.json;
        // Keys sorted as JSONSerialization .sortedKeys writes them.
        assertEquals("[app, device_id, page, recent, sent_at, v]", new ArrayList<String>(o.keySet()).toString());
        assertEquals(1, o.get("v").getAsInt());
        assertEquals("android-test", o.get("device_id").getAsString());
        assertEquals(clock.wallMs(), o.get("sent_at").getAsLong());
        JsonObject page = o.getAsJsonObject("page");
        assertEquals("[at, driver, selection, state, title, url]", new ArrayList<String>(page.keySet()).toString());
        assertEquals("https://kettle.test/review?utm=1", page.get("url").getAsString());
        assertEquals("Lumen K-7 kettle: a field review", page.get("title").getAsString());
        assertEquals("minimized", page.get("state").getAsString());
        assertEquals("person", page.get("driver").getAsString());
        assertEquals("boils in 90 s", page.get("selection").getAsString());
        JsonArray recent = o.getAsJsonArray("recent");
        assertEquals(2, recent.size());
        JsonObject bot = recent.get(0).getAsJsonObject();
        assertEquals("[at, bot, driver, task, title, url]", new ArrayList<String>(bot.keySet()).toString());
        assertEquals("flights", bot.get("task").getAsString());
        // A bot's address without its query (independent review 1).
        assertEquals("https://flights.test/search", bot.get("url").getAsString());
        assertEquals("[at, title, url]", new ArrayList<String>(recent.get(1).getAsJsonObject().keySet()).toString());
        // Another DM (another bot's) never gets this bot's page, not even its address (independent review 1).
        JsonArray otherRecent = c.prepare("dm2").json.getAsJsonArray("recent");
        for (int i = 0; otherRecent != null && i < otherRecent.size(); i++) {
            assertFalse(otherRecent.get(i).getAsJsonObject().get("url").getAsString().contains("flights.test"));
        }
        JsonObject app = o.getAsJsonObject("app");
        assertEquals("[at, bot, id, name, open]", new ArrayList<String>(app.keySet()).toString());
        assertTrue(app.get("open").getAsBoolean());
        assertEquals(Util.toJson(o), Util.string(p.bytes));
        // A browser closed since: state closed; an Instant View page says its kind; a person's page has no bot.
        c.setLiveState("closed", screen, null);
        assertEquals("closed", c.prepare("dm1").json.getAsJsonObject("page").get("state").getAsString());
        Object instantView = new Object();
        c.recordVisit("https://telegra.ph/x", "IV", "instant", "person", null, instantView);
        c.setLiveState("foreground", instantView, "https://telegra.ph/x");
        JsonObject next = c.prepare("dm1").json.getAsJsonObject("page");
        assertEquals("instant", next.get("kind").getAsString());
        assertFalse(next.has("bot"));
        assertFalse("no snapshot of this page: no selection", next.has("selection"));
        assertEquals("foreground", next.get("state").getAsString());
    }

    @Test
    public void selectionOnlyFromThisVisit() {
        BrowsingContext c = context();
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/", "A", "v", "t", "old selection", "close", T0));
        clock.advance(1000);
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        // A snapshot taken before this visit began (iOS: snapshot.at >= current.firstAt) is not this visit's.
        assertFalse(c.prepare("dm").json.getAsJsonObject("page").has("selection"));
    }

    @Test
    public void recentPagesNewestFirstDistinctAndAtMostFour() {
        BrowsingContext c = context();
        String[] pages = {"a", "b", "c", "b", "d", "e", "f", "g"};
        for (String s : pages) {
            c.recordVisit("https://" + s + ".test/", s.toUpperCase(), "web", "person", null, screen);
            clock.advance(1000);
        }
        JsonObject o = c.prepare("dm").json;
        assertEquals("https://g.test/", o.getAsJsonObject("page").get("url").getAsString());
        JsonArray recent = o.getAsJsonArray("recent");
        assertEquals(4, recent.size());
        String[] want = {"https://f.test/", "https://e.test/", "https://d.test/", "https://b.test/"};
        for (int i = 0; i < 4; i++) assertEquals(want[i], recent.get(i).getAsJsonObject().get("url").getAsString());
    }

    @Test
    public void limitsOfTitlesAndAddresses() {
        BrowsingContext c = context();
        StringBuilder longTitle = new StringBuilder();
        StringBuilder longPath = new StringBuilder();
        for (int i = 0; i < 700; i++) {
            longTitle.append("t ");
            longPath.append('p');
        }
        c.recordVisit("https://x.test/" + longPath, longTitle.toString(), "web", "person", null, screen);
        c.recordVisit("https://y.test/" + longPath, longTitle.toString(), "web", "person", null, screen);
        JsonObject o = c.prepare("dm").json;
        assertEquals(500, o.getAsJsonObject("page").get("url").getAsString().length());
        assertEquals(80, Util.length(o.getAsJsonObject("page").get("title").getAsString()));
        assertTrue(o.getAsJsonObject("page").get("title").getAsString().endsWith("…"));
        JsonObject r = o.getAsJsonArray("recent").get(0).getAsJsonObject();
        assertEquals(300, r.get("url").getAsString().length());
        assertEquals(60, Util.length(r.get("title").getAsString()));
    }

    @Test
    public void atMostTwoKilobytesDroppingTheOldestRecentFirst() {
        BrowsingContext c = context();
        StringBuilder path = new StringBuilder();
        StringBuilder title = new StringBuilder();
        for (int i = 0; i < 400; i++) path.append('q');
        for (int i = 0; i < 100; i++) title.append('w');
        for (int i = 0; i < 6; i++) {
            c.recordVisit("https://s" + i + ".test/" + path, "Page " + i + title, "web", "person", null, screen);
            clock.advance(1000);
        }
        BrowsingContext.Prepared p = c.prepare("dm");
        assertTrue(p.bytes.length <= BrowsingContext.MAX_DESCRIPTOR_BYTES);
        JsonArray recent = p.json.getAsJsonArray("recent");
        assertTrue(recent.size() > 0 && recent.size() < 4);
        // The newest recent pages stay (s4, s3, …); the oldest went first.
        for (int i = 0; i < recent.size(); i++) {
            assertTrue(recent.get(i).getAsJsonObject().get("url").getAsString().startsWith("https://s" + (4 - i) + ".test/"));
        }
    }

    @Test
    public void sixHourCutoff() {
        BrowsingContext c = context();
        c.recordVisit("https://old.test/", "Old", "web", "person", null, screen);
        c.recordApp("water", "Water", null, false);
        clock.advance(BrowsingContext.MAX_AGE_MS);
        assertNull("only old pages and apps: nothing to say", c.prepare("dm"));
        c.recordVisit("https://new.test/", "New", "web", "person", null, screen);
        JsonObject o = c.prepare("dm").json;
        assertFalse(o.has("recent"));
        assertFalse(o.has("app"));
    }

    @Test
    public void signatureCommitPerDM() {
        BrowsingContext c = context();
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        BrowsingContext.Prepared first = c.prepare("dm1");
        assertNotNull(first);
        // Not committed (the post failed): the next post carries it again.
        assertNotNull(c.prepare("dm1"));
        c.commit(first);
        assertNull("told already", c.prepare("dm1"));
        assertNotNull("another DM was told nothing", c.prepare("dm2"));
        // State and age do not count.
        clock.advance(120_000);
        c.setLiveState("minimized", screen, "https://a.test/");
        assertNull(c.prepare("dm1"));
        // Last seen moves with the same address: not news either.
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        assertNull(c.prepare("dm1"));
        // The address is in the signature with its query (iOS: "page:<url>|<title>|<selection>").
        c.recordVisit("https://a.test/?x", "A", "web", "person", null, screen);
        BrowsingContext.Prepared query = c.prepare("dm1");
        assertNotNull(query);
        c.commit(query);
        // A new title is news.
        c.recordVisit("https://a.test/", "A (edited)", "web", "person", null, screen);
        BrowsingContext.Prepared titled = c.prepare("dm1");
        assertNotNull(titled);
        c.commit(titled);
        // Each use of an app is news (its time counts).
        c.recordApp("water", "Water", "Bot", true);
        BrowsingContext.Prepared app = c.prepare("dm1");
        assertNotNull(app);
        c.commit(app);
        assertNull(c.prepare("dm1"));
        clock.advance(1);
        c.recordApp("water", "Water", "Bot", true);
        assertNotNull(c.prepare("dm1"));
    }

    @Test
    public void clearForgetsEverythingAndStaleCommitsAreIgnored() {
        BrowsingContext c = context();
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/", "A", "v", "t", null, "close", clock.wallMs()));
        BrowsingContext.Prepared p = c.prepare("dm");
        c.clear();
        c.commit(p);
        assertTrue(c.visits().isEmpty());
        assertNull(c.snapshot(null));
        assertNull(c.prepare("dm"));
        assertEquals("{}", c.debugState().get("attached").toString());
        // A page open across a clear is not kept until the person browses again.
        assertFalse(c.beginCapture("https://a.test/", "web"));
    }

    @Test
    public void persistsPerAccountFile() {
        BrowsingContext c = context();
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/", "A", "v", "t", "sel", "close", clock.wallMs()));
        c.recordApp("water", "Water", "Bot", false);
        BrowsingContext.Prepared p = c.prepare("dm");
        c.commit(p);
        assertTrue(files.paths().contains("relay-browsing/u1.json"));
        BrowsingContext again = context();
        assertEquals(1, again.visits().size());
        assertEquals("person", again.visits().get(0).driver);
        assertEquals("sel", again.snapshot(null).selection);
        assertEquals("water", again.app().id);
        assertNull("what the DM was told survives a relaunch", again.prepare("dm"));
    }

    @Test
    public void beginCaptureGuards() {
        BrowsingContext c = context();
        assertFalse(c.beginCapture("https://a.test/", "web"));
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        assertFalse(c.beginCapture("about:blank", "web"));
        assertFalse(c.beginCapture("https://a.test/", "instant"));
        clock.advance(5000);
        assertTrue(c.beginCapture("https://a.test/", "web"));
        assertEquals("the visit's last seen moves", clock.wallMs(), c.visits().get(0).lastAt);
        clock.advance(1000);
        assertFalse("a close right after a minimize", c.beginCapture("https://a.test/", "web"));
        clock.advance(600);
        assertTrue(c.beginCapture("https://a.test/", "web"));
    }

    static final class Live implements BrowsingContext.LivePage {
        String url;
        boolean minimized;
        BrowsingContext.Snapshot snapshot;
        int reads;

        @Override public String url() { return url; }
        @Override public boolean minimized() { return minimized; }
        @Override public BrowsingContext.Snapshot read() { reads++; return snapshot; }
    }

    @Test
    public void pageText() {
        BrowsingContext c = context();
        c.recordVisit("https://a.test/doc", "Doc", "web", "person", null, screen);
        c.recordVisit("https://iv.test/", "IV", "instant", "person", null, screen);
        c.recordVisit("https://b.test/", "B", "web", "person", null, screen);
        Live live = new Live();
        live.url = "https://b.test/";
        live.minimized = true;
        live.snapshot = BrowsingContext.Snapshot.capture("https://b.test/", "B", "visible", "all of it", "sel", "page_text", clock.wallMs());
        AgentResult r = c.pageText(null, live);
        assertTrue(r.ok);
        assertEquals("live", r.extraString("source"));
        assertEquals("minimized", r.extraString("state"));
        assertEquals("all of it", r.extraString("text"));
        assertEquals("visible", r.extraString("visible_text"));
        assertEquals("sel", r.extraString("selection"));
        assertNotNull("a live read is kept when the page is in the history", c.snapshot("https://b.test/"));
        // The live page cannot be read in time (paused, stuck): the kept copy answers, never page_frozen (§8.3).
        clock.advance(42_000);
        live.snapshot = null;
        r = c.pageText("https://b.test/", live);
        assertEquals("snapshot", r.extraString("source"));
        assertEquals(42, r.extra.get("captured_age_s").getAsLong());
        assertTrue(r.outcome.contains("when they last asked"));
        // Another address than the live one: its kept copy, no live read.
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://a.test/doc", "Doc", "v", "t", null, "minimize", clock.wallMs() - 3000));
        int reads = live.reads;
        r = c.pageText("https://a.test/doc?again", live);
        assertEquals(reads, live.reads);
        assertEquals("snapshot", r.extraString("source"));
        assertEquals(3, r.extra.get("captured_age_s").getAsLong());
        assertTrue(r.outcome.contains("minimized the browser"));
        // A visited page with no text: no_text.
        r = c.pageText("https://iv.test/", null);
        assertFalse(r.ok);
        assertEquals("no_text", r.error);
        assertTrue(r.outcome.contains("Instant View"));
        // Never visited: unknown_page with the recent addresses, newest first.
        r = c.pageText("https://never.test/", null);
        assertEquals("unknown_page", r.error);
        assertEquals("[\"https://b.test/\",\"https://iv.test/\",\"https://a.test/doc\"]", r.extra.get("recent").toString());
    }

    @Test
    public void descriptorFieldsHaveTheTypesHermesReads() {
        // context.py format_note reads: sent_at (number), page.url/title/state/driver/bot/kind/selection (strings),
        // page.at (number), recent[].url/title (strings) and .at (number), app.id/name/bot (strings), app.open (bool),
        // app.at (number). This checks the types; tools check: the note itself (see the phase report).
        BrowsingContext c = context();
        c.recordVisit("https://a.test/", "A", "web", "person", null, screen);
        c.recordVisit("https://b.test/", "B", "document", "person", null, screen);
        c.recordApp("water", "Water", "Bot", false);
        JsonObject o = c.prepare("dm").json;
        assertTrue(o.get("sent_at").getAsJsonPrimitive().isNumber());
        JsonObject page = o.getAsJsonObject("page");
        assertTrue(page.get("at").getAsJsonPrimitive().isNumber());
        assertEquals("document", page.get("kind").getAsString());
        assertTrue(o.getAsJsonArray("recent").get(0).getAsJsonObject().get("at").getAsJsonPrimitive().isNumber());
        assertTrue(o.getAsJsonObject("app").get("open").getAsJsonPrimitive().isBoolean());
    }

    /** Independent review 1: a bot's page is never kept, served or listed for another bot. */
    @Test
    public void anotherBotsPageNeverReachesABot() {
        BrowsingContext c = context();
        Object page = new Object();
        c.recordVisit("https://bank.test/a?acct=7", "Bank", "web", "bot", "Bot One", "pay", "dm1", page);
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://bank.test/a?acct=7", "Bank", "SECRET", "SECRET", null, "close", clock.wallMs()));
        assertNull("a bot page's text is never kept", c.snapshot(BrowsingContext.key("https://bank.test/a?acct=7")));
        // Bot two (its DM dm2) asks for it: unknown, and the recent list names none of bot one's pages.
        org.relaychat.agent.wire.AgentResult r = c.pageText("https://bank.test/a?acct=7", null, "dm2");
        assertEquals("unknown_page", r.error);
        assertFalse(r.extra.toString().contains("bank.test"));
        org.relaychat.agent.wire.AgentResult r2 = c.pageText("https://nowhere.test/", null, "dm2");
        assertFalse(r2.extra.toString().contains("bank.test"));
        // Bot one itself learns its own visit (no text kept: no_text).
        assertEquals("no_text", c.pageText("https://bank.test/a?acct=7", null, "dm1").error);
        // The person's own page is kept and served as before.
        clock.advance(1_000);
        c.recordVisit("https://news.test/", "News", "web", "person", null, page);
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://news.test/", "News", "v", "t", null, "close", clock.wallMs()));
        assertEquals("snapshot", c.pageText("https://news.test/", null, "dm2").extra.get("source").getAsString());
    }

    /** A bot's visit of another address with the same key never drops the person's kept copy (re-review nit 1). */
    @Test
    public void aBotVisitOfTheSameKeyKeepsThePersonsCopy() {
        BrowsingContext c = context();
        Object page = new Object();
        c.recordVisit("https://docs.test/p?a=1", "Doc", "web", "person", null, page);
        c.addSnapshot(BrowsingContext.Snapshot.capture("https://docs.test/p?a=1", "Doc", "v", "MINE", null, "close", clock.wallMs()));
        clock.advance(1_000);
        c.recordVisit("https://docs.test/p?b=2", "Doc", "web", "bot", "Bot One", "t", "dm1", new Object());
        org.relaychat.agent.wire.AgentResult r = c.pageText("https://docs.test/p?a=1", null, "dm2");
        assertEquals("snapshot", r.extra.get("source").getAsString());
        assertTrue(r.extra.get("text").getAsString().contains("MINE"));
    }
}
