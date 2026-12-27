package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Warm sync: deltas per page, byte budgets, need_full, acknowledgements (docs relay-cloud-handoff.md step 1). */
public class CloudSyncStateTest {
    static final String URL = "https://app.example.com/inbox";
    static final String ORIGIN = "https://app.example.com";

    static CloudSyncState.Snapshot snap(Map<String, String> ls, String... cookies) {
        CloudSyncState.Snapshot s = new CloudSyncState.Snapshot(URL, ORIGIN);
        for (int i = 0; i < cookies.length; i += 2) {
            JsonObject c = CloudCookies.parseSetCookie(cookies[i] + "=" + cookies[i + 1] + "; Domain=.example.com", "app.example.com", 0);
            s.cookies.put(CloudCookies.key(c), c);
        }
        s.localStorage = ls;
        s.sessionStorage = new LinkedHashMap<String, String>();
        s.misc.put("pageState", new JsonPrimitive("p1"));
        return s;
    }

    static Map<String, String> ls(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    public void fullThenIncremental() {
        CloudSyncState.Mirror empty = new CloudSyncState.Mirror();
        CloudSyncState.Delta full = CloudSyncState.compute(snap(ls("a", "1", "b", "2"), "sid", "s1"), empty, true);
        JsonObject origin = full.delta.getAsJsonObject("origins").getAsJsonObject(ORIGIN);
        assertEquals(2, origin.getAsJsonObject("localStorage_full").size());
        assertTrue(origin.has("sessionStorage_full"));
        assertEquals(1, full.delta.getAsJsonArray("cookies_up").size());
        assertEquals("sid|example.com|/", full.delta.getAsJsonArray("cookies_up").get(0).getAsJsonObject().get("key").getAsString());
        assertEquals(URL, full.delta.get("url").getAsString());
        assertEquals(CloudJson.hash("s1"), full.mirror.cookieValues.get("sid|example.com|/"));
        assertFalse("no cookie value in the mirror", CloudJson.canonical(full.mirror.encode()).contains("s1\""));
        assertTrue(full.mirror.hosts.contains("app.example.com"));
        assertTrue(full.originBytes > 0);

        // Nothing changed: an empty delta.
        CloudSyncState.Delta same = CloudSyncState.compute(snap(ls("a", "1", "b", "2"), "sid", "s1"), full.mirror, false);
        assertTrue(same.isEmpty());

        // One key changed, one removed, a cookie rotated, another gone; the page state is unchanged.
        CloudSyncState.Snapshot next = snap(ls("a", "9"));
        CloudSyncState.Delta d = CloudSyncState.compute(next, full.mirror, false);
        JsonObject o = d.delta.getAsJsonObject("origins").getAsJsonObject(ORIGIN);
        assertEquals("9", o.getAsJsonObject("ls_set").get("a").getAsString());
        assertEquals(1, o.getAsJsonObject("ls_set").size());
        assertEquals("b", o.getAsJsonArray("ls_del").get(0).getAsString());
        assertEquals("sid|example.com|/", d.delta.getAsJsonArray("cookies_del").get(0).getAsString());
        assertFalse(d.delta.has("pageState"));
        assertFalse(d.mirror.cookieValues.containsKey("sid|example.com|/"));
        assertEquals(CloudJson.hash("9"), d.mirror.localStorageOf(ORIGIN).get("a"));
    }

    @Test
    public void bigPartsOnlyWhenChanged() {
        CloudSyncState.Snapshot s = snap(ls());
        JsonArray idb = new JsonArray();
        JsonObject db = new JsonObject();
        db.addProperty("name", "app");
        db.add("stores", new JsonArray());
        idb.add(db);
        s.indexedDB = idb;
        s.cacheStorage = new JsonArray();
        CloudSyncState.Delta first = CloudSyncState.compute(s, new CloudSyncState.Mirror(), false);
        assertTrue(first.delta.getAsJsonObject("origins").getAsJsonObject(ORIGIN).has("cacheStorage"));
        CloudSyncState.Delta again = CloudSyncState.compute(s, first.mirror, false);
        assertTrue(again.isEmpty());
        // A cheap read (no storage parts) never deletes what the shadow has.
        CloudSyncState.Snapshot cheap = new CloudSyncState.Snapshot(URL, ORIGIN);
        cheap.misc.put("pageState", new JsonPrimitive("p1"));
        assertTrue(CloudSyncState.compute(cheap, first.mirror, false).isEmpty());
    }

    @Test
    public void budgets() {
        CloudSyncState.Budget b = new CloudSyncState.Budget();
        assertTrue(b.check(ORIGIN, 200 * 1024, 0, 0).ok);
        b.record(ORIGIN, 200 * 1024, 0);
        CloudSyncState.Budget.Verdict rate = b.check(ORIGIN, 100 * 1024, 0, 30_000);
        assertFalse(rate.ok);
        assertTrue(rate.overRate);
        assertEquals("too much page data (over 256 KB a minute)", rate.reason());
        assertTrue(b.check(ORIGIN, 100 * 1024, 0, 61_000).ok); // the window moved on
        CloudSyncState.Budget.Verdict size = b.check(ORIGIN, 10, 3 * 1024 * 1024, 61_000);
        assertFalse(size.ok);
        assertEquals("too much page data (over 2 MB)", size.reason());
    }

    @Test
    public void pageSyncAcksAndNeedFull() {
        CloudSyncState.PageSync p = new CloudSyncState.PageSync("bot/flights", "example.com");
        assertTrue(p.needFull);
        CloudSyncState.PageSync.Outgoing out = p.prepare(snap(ls("a", "1"), "sid", "s1"), 1000);
        assertNotNull(out.frame);
        JsonObject frame = CloudJson.parseObject(out.frame);
        assertEquals("sync", frame.get("t").getAsString());
        assertTrue(frame.get("full").getAsBoolean());
        assertTrue(frame.get("base").isJsonNull());
        assertEquals(1, frame.get("seq").getAsInt());
        assertEquals("bot/flights", frame.get("page").getAsString());
        p.sent(out, 1000);
        assertTrue(p.inFlight());
        assertFalse(p.isSynced(true));
        assertFalse(p.acked(7, 1100)); // another seq
        assertTrue(p.acked(1, 1100));
        assertTrue(p.isSynced(true));
        assertFalse(p.isSynced(false));

        // An incremental sync with base 1.
        CloudSyncState.PageSync.Outgoing inc = p.prepare(snap(ls("a", "2"), "sid", "s1"), 2000);
        JsonObject f2 = CloudJson.parseObject(inc.frame);
        assertFalse(f2.get("full").getAsBoolean());
        assertEquals(1, f2.get("base").getAsInt());
        assertEquals(2, f2.get("seq").getAsInt());
        p.sent(inc, 2000);
        p.ackTimedOut();
        assertTrue(p.needFull);
        assertFalse(p.isSynced(true));
        // The mirror stayed at the last acknowledged state.
        assertEquals(CloudJson.hash("1"), p.mirror.localStorageOf(ORIGIN).get("a"));

        // Nothing changed after a full sync goes through: no frame.
        CloudSyncState.PageSync.Outgoing f3 = p.prepare(snap(ls("a", "2"), "sid", "s1"), 3000);
        p.sent(f3, 3000);
        assertTrue(p.acked(3, 3100));
        assertNull(p.prepare(snap(ls("a", "2"), "sid", "s1"), 4000).frame);

        p.socketDropped();
        assertTrue(p.needFull);
        p.overBudgetFromService("idb 3 MB");
        assertEquals("too much page data (idb 3 MB)", p.overBudget);
        assertFalse(p.isSynced(true));
    }

    @Test
    public void returnWindowHoldsAllPagesUntilCommitAndPreservesTheReceipt() {
        CloudSyncState.ReturnWindow window = new CloudSyncState.ReturnWindow();
        CloudSyncState.PageSync page = new CloudSyncState.PageSync("bot/tab", "example.com");
        java.util.List<String> keys = java.util.Arrays.asList(page.key, "bot/other");
        assertTrue(window.permits(page.key, null)); // poll started before the request
        assertTrue(window.reserve(keys, "snapshot-1"));
        assertFalse(window.permits(page.key, null)); // even a late poll result cannot send
        assertTrue(window.permits("unrelated", null));
        assertTrue(window.permits(page.key, "snapshot-1"));
        assertFalse(window.reserve(java.util.Arrays.asList("third", "bot/other"), "snapshot-2"));
        assertTrue(window.permits("third", null)); // no partial acquisition
        CloudSyncState.PageSync.Outgoing out = page.prepare(snap(ls("a", "1")), 1000, "snapshot-1");
        page.sent(out, 1000);
        assertTrue(page.acked(1, 1500, "snapshot-1"));
        // There is no frame in flight now. The timer may already be due,
        // but the document recheck and commit are still ahead.
        assertFalse(page.inFlight());
        assertFalse(window.permits(page.key, null));
        assertFalse(window.permits("bot/other", null));
        assertTrue(page.isSynced(true));
        assertEquals("snapshot-1", page.confirmedSnapshot);
        window.release(keys, "snapshot-1");
        assertTrue(window.permits(page.key, null));
        assertTrue(window.permits("bot/other", null));
        assertFalse(window.permits(page.key, "snapshot-1"));
    }

    @Test
    public void returnRetryCannotBeUnlockedByLateCleanupOrAStaleReceipt() {
        CloudSyncState.ReturnWindow window = new CloudSyncState.ReturnWindow();
        java.util.List<String> keys = Collections.singletonList("bot/tab");
        assertFalse(window.reserve(keys, ""));
        assertTrue(window.reserve(keys, "one"));
        window.release(keys, "one");
        assertTrue(window.reserve(keys, "two"));
        window.release(keys, "one");
        assertFalse(window.permits("bot/tab", null));
        assertFalse(window.permits("bot/tab", "one"));
        assertTrue(window.permits("bot/tab", "two"));
        window.release(keys, "two");
        assertTrue(window.permits("bot/tab", null));
    }

    @Test
    public void pageSyncOverBudgetRefuses() {
        CloudSyncState.PageSync p = new CloudSyncState.PageSync("bot/big", "example.com");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i <= CloudSyncState.Budget.SHADOW_LIMIT; i++) big.append('x');
        CloudSyncState.PageSync.Outgoing out = p.prepare(snap(ls("blob", big.toString())), 0);
        assertNull(out.frame);
        assertEquals("too much page data (over 2 MB)", out.refused);
        assertFalse(out.retryAfterWindow);
        assertEquals(out.refused, p.overBudget);
        assertTrue(p.needFull);
    }

    @Test
    public void freshReturnTransfersIndexedDatabaseAndRequiresItsOwnReceipt() {
        CloudSyncState.PageSync p = new CloudSyncState.PageSync("bot/tab", "example.com");
        CloudSyncState.Snapshot s = snap(ls("member", "guest"));
        s.cacheStorage = new JsonArray();
        JsonObject db = new JsonObject();
        db.addProperty("name", "fixture");
        JsonObject store = new JsonObject();
        store.addProperty("name", "prefs");
        JsonArray records = new JsonArray();
        records.add(new JsonPrimitive("A".repeat(282_317)));
        store.add("records", records);
        JsonArray stores = new JsonArray();
        stores.add(store);
        db.add("stores", stores);
        s.indexedDB = new JsonArray();
        s.indexedDB.add(db);
        // Initial copy is not charged to the minute of subsequent edits.
        CloudSyncState.PageSync.Outgoing first = p.prepare(s, 1000);
        assertNotNull(first.frame);
        assertTrue(first.originBytes > 262_144);
        p.sent(first, 1000);
        assertTrue(p.acked(1, 1200));
        s.localStorage.put("member", "demo");
        CloudSyncState.PageSync.Outgoing edit = p.prepare(s, 1250);
        assertTrue(edit.originBytes > 0 && edit.originBytes < 512);
        p.sent(edit, 1250);
        assertTrue(p.acked(2, 1300));
        CloudSyncState.PageSync.Outgoing returned = p.prepare(s, 1500, "return-123");
        assertTrue(returned.frame.contains("return-123"));
        assertTrue(returned.originBytes > 262_144);
        p.sent(returned, 1500);
        assertFalse(p.acked(3, 1600, "earlier-attempt"));
        assertFalse(p.isSynced(true));
        CloudSyncState.PageSync.Outgoing retried = p.prepare(s, 1800, "return-456");
        p.sent(retried, 1800);
        assertFalse(p.acked(3, 1850, "return-123"));
        assertTrue(p.acked(4, 1900, "return-456"));
        assertTrue(p.isSynced(true));
        assertEquals("return-456", p.confirmedSnapshot);
        p.socketDropped();
        assertNull(p.confirmedSnapshot);
    }

    private static JsonObject cookie(String value, double expires) {
        JsonObject c = new JsonObject();
        c.addProperty("value", value);
        c.addProperty("expires", expires);
        return c;
    }

    @Test
    public void onlyThePersonsChangesStopATransferWaitingForItsReceipt() {
        CloudSyncState.Snapshot before = snap(ls("member", "demo"));
        CloudSyncState.Snapshot current = snap(ls("member", "demo"));
        assertEquals("input", before.returnChange(current)); // a page without the hooks proves nothing
        before.returnRevision = current.returnRevision = "doc/4";
        JsonObject live = new JsonObject();
        live.add("fields", new JsonArray());
        live.addProperty("scrollY", 30);
        before.misc.put("pageState", live.deepCopy());
        live.addProperty("scrollY", 250);
        current.misc.put("pageState", live);
        assertNull(before.returnChange(current));
        // The page's own writes: they never stop a transfer.
        current.localStorage.put("heartbeat", "2");
        before.sessionStorage = ls("tab", "1");
        current.sessionStorage = ls("tab", "2");
        before.indexedDB = new JsonArray();
        before.cacheStorage = new JsonArray();
        current.indexedDB = new JsonArray();
        current.indexedDB.add(new JsonPrimitive("new"));
        assertNull(before.returnChange(current));
        // Typing, a changed sign-in and a navigation do.
        current.returnRevision = "doc/5";
        assertEquals("input", before.returnChange(current));
        current.returnRevision = "doc/4";
        live.getAsJsonArray("fields").add(new JsonPrimitive("edit"));
        assertEquals("input", before.returnChange(current));
        live.getAsJsonArray("fields").remove(0);
        before.cookies.put("sid", cookie("1", 100));
        assertEquals("cookies", before.returnChange(current));
        current.cookies.put("sid", cookie("1", 200)); // renewed, the same sign-in
        assertNull(before.returnChange(current));
        current.cookies.put("sid", cookie("2", 100));
        assertEquals("cookies", before.returnChange(current));
        assertEquals("page", before.returnChange(null));
        CloudSyncState.Snapshot elsewhere = new CloudSyncState.Snapshot(before.url + "/other", before.origin);
        elsewhere.returnRevision = "doc/4";
        assertEquals("page", before.returnChange(elsewhere));
        assertFalse(new CloudSyncState.PageSync("bot/tab", "example.com").prepare(before, 0, "return")
                .frame.contains("doc/4"));
    }

    @Test
    public void tabsOfOneOriginSendOneCopyOfTheirStores() {
        CloudSyncState.ReturnStores stores = new CloudSyncState.ReturnStores();
        CloudSyncState.Snapshot one = snap(ls("a", "1"));
        CloudSyncState.Snapshot two = snap(ls("a", "2")); // the page wrote between the two reads
        one.sessionStorage = ls("tab", "1");
        two.sessionStorage = ls("tab", "2");
        one.indexedDB = new JsonArray();
        stores.share(one, "bot/one", "return-1");
        stores.share(two, "bot/two", "return-1");
        assertEquals("1", two.localStorage.get("a"));
        assertEquals(one.indexedDB, two.indexedDB);
        assertEquals("2", two.sessionStorage.get("tab"));
        // Another origin has its own.
        CloudSyncState.Snapshot other = new CloudSyncState.Snapshot("https://other.example.com/", "https://other.example.com");
        other.localStorage = ls("a", "3");
        stores.share(other, "bot/three", "return-1");
        assertEquals("3", other.localStorage.get("a"));
        // A failed tab, or a new attempt, reads everything again.
        stores.drop("unrelated");
        CloudSyncState.Snapshot again = snap(ls("a", "4"));
        stores.share(again, "bot/one", "return-1");
        assertEquals("1", again.localStorage.get("a"));
        stores.drop("bot/two");
        again = snap(ls("a", "4"));
        stores.share(again, "bot/one", "return-1");
        assertEquals("4", again.localStorage.get("a"));
        again = snap(ls("a", "5"));
        stores.share(again, "bot/one", "return-2");
        assertEquals("5", again.localStorage.get("a"));
    }

    @Test
    public void aReturnsTabsShareTheUploadLimit() {
        assertEquals(30 * 1024 * 1024, CloudWire.Upload.storageRoom(1));
        assertEquals(19 * 1024 * 1024, CloudWire.Upload.storageRoom(2));
        CloudSyncState.ReturnWindow window = new CloudSyncState.ReturnWindow();
        java.util.List<String> keys = java.util.Arrays.asList("bot/one", "bot/two");
        assertTrue(window.reserve(keys, "return-1"));
        assertEquals(2, window.tabs("return-1"));
        window.forget("bot/one"); // its page closed
        assertTrue(window.permits("bot/one", null));
        assertEquals(1, window.tabs("return-1"));
    }

    @Test
    public void explicitReturnHasItsOwnBoundedAllowance() {
        CloudSyncState.Budget b = new CloudSyncState.Budget();
        int cap = CloudSyncState.Budget.SHADOW_LIMIT;
        b.record(ORIGIN, cap, 0, CloudSyncState.Budget.Lane.INITIAL);
        assertFalse(b.check(ORIGIN, 300_000, 300_000, 1000, CloudSyncState.Budget.Lane.INITIAL).ok);
        assertTrue(b.check(ORIGIN, 300_000, 300_000, 1000, CloudSyncState.Budget.Lane.RETURN).ok);
        b.record(ORIGIN, cap * 2, 0, CloudSyncState.Budget.Lane.RETURN);
        assertTrue(b.check(ORIGIN, 3_000_000, 3_000_000, 2000, CloudSyncState.Budget.Lane.RETURN).ok);
        assertTrue(b.check(ORIGIN, 300_000, 300_000, 61000, CloudSyncState.Budget.Lane.RETURN).ok);
        assertTrue(b.check(ORIGIN, 1, cap + 1, 61000, CloudSyncState.Budget.Lane.RETURN).ok);
        assertFalse(b.check(ORIGIN, 1, cap + 1, 61000, CloudSyncState.Budget.Lane.WARM).ok);
        assertFalse(b.check(ORIGIN, 1, cap + 1, 61000, CloudSyncState.Budget.Lane.INITIAL).ok);
    }

    @Test
    public void byteAccountingIncludesLargeArraysAndEscapingExactlyOnce() {
        CloudSyncState.Snapshot s = snap(ls("key", "quoted \" and М"), "cookie", "tab");
        s.indexedDB = new JsonArray();
        JsonObject db = new JsonObject();
        db.addProperty("name", "データ");
        db.add("stores", new JsonArray());
        s.indexedDB.add(db);
        s.cacheStorage = new JsonArray();
        s.cacheStorage.add("🌐\\n🌐");
        CloudSyncState.Delta delta = CloudSyncState.compute(s, new CloudSyncState.Mirror(), true);
        assertEquals(CloudJson.size(delta.delta.get("origins")), delta.originBytes);
        assertEquals(CloudJson.size(delta.delta), delta.bytes);
        s.cacheStorage = new JsonArray();
        delta = CloudSyncState.compute(s, delta.mirror, false);
        assertEquals(CloudJson.size(delta.delta.get("origins")), delta.originBytes);
    }

    @Test
    public void largeReturnOnlyAdvancesOnMatchingAcknowledgements() {
        byte[] source = new byte[2_200_000];
        new java.util.Random(37).nextBytes(source);
        CloudWire.Upload upload = new CloudWire.Upload("example.org", "bot/tab", 7, "receipt-1", source);
        java.io.ByteArrayOutputStream restored = new java.io.ByteArrayOutputStream();
        int n = 0;
        while (true) {
            String wire = upload.frame((bytes, offset, length) -> java.util.Base64.getEncoder()
                    .encodeToString(java.util.Arrays.copyOfRange(bytes, offset, offset + length)));
            JsonObject part = CloudJson.parse(wire).getAsJsonObject();
            assertEquals("sync_part", part.get("t").getAsString());
            assertEquals(restored.size(), part.get("offset").getAsInt());
            byte[] data = java.util.Base64.getDecoder().decode(part.get("chunk").getAsString());
            restored.write(data, 0, data.length);
            n++;
            part.remove("chunk");
            part.addProperty("t", "synced_part");
            part.addProperty("received", restored.size());
            CloudWire.Incoming ack = CloudWire.Incoming.decode(part.toString());
            if (upload.last()) {
                assertFalse(upload.acknowledge(ack));
                break;
            }
            ack.returnSnapshot = "other-token";
            assertFalse(upload.acknowledge(ack));
            ack.returnSnapshot = upload.token;
            ack.received = ack.received - 1;
            assertFalse(upload.acknowledge(ack));
            ack.received = ack.received + 1;
            assertTrue(upload.acknowledge(ack));
            assertFalse(upload.acknowledge(ack));
        }
        assertEquals(5, n);
        org.junit.Assert.assertArrayEquals(source, restored.toByteArray());
    }

    @Test
    public void hostsInPlay() {
        assertEquals(3, CloudSyncState.hostsInPlay(URL, Collections.singletonList("login.idp.net"),
                Collections.singletonList("https://api.example.com"), null).size());
    }

    @Test
    public void aPagesReadCarriesTheCookiesOfItsSitesOtherPagesSoAFullSyncKeepsTheirSignIn() {
        // Two followed pages of one site (127.0.0.1.sslip.io): WordPress signed in at /wp-admin/, gitea on its own host.
        // The shadow's jar is one per site and a full sync replaces it: gitea's full sync (after an ack that never came)
        // must still carry WordPress's /wp-admin auth cookie, readable only at an address under /wp-admin.
        final String wp = "wp.127.0.0.1.sslip.io", gitea = "gitea.127.0.0.1.sslip.io";
        CloudSyncState.PageSync wpPage = new CloudSyncState.PageSync("b/wp", "127.0.0.1.sslip.io");
        CloudSyncState.PageSync giteaPage = new CloudSyncState.PageSync("b/gitea", "127.0.0.1.sslip.io");
        CloudSyncState.PageSync other = new CloudSyncState.PageSync("b/shop", "shop.example");
        wpPage.prepare(new CloudSyncState.Snapshot("http://" + wp + ":8982/wp-admin/", "http://" + wp + ":8982"), 1_000);
        giteaPage.prepare(new CloudSyncState.Snapshot("http://" + gitea + ":8981/ch-alice/handoff-test", "http://" + gitea + ":8981"), 1_000);
        other.prepare(new CloudSyncState.Snapshot("https://shop.example/cart", "https://shop.example"), 1_000);
        CloudSyncState.Scope scope = CloudSyncState.siblingScope(giteaPage, java.util.Arrays.asList(wpPage, giteaPage, other));
        assertEquals(Collections.singleton(wp), scope.hosts);
        assertEquals(Collections.singletonList("http://" + wp + ":8982/wp-admin/"), scope.urls);
        assertTrue("its own page is not a sibling", CloudSyncState.siblingScope(other, java.util.Arrays.asList(wpPage, giteaPage, other)).hosts.isEmpty());
        CloudCookies.Source jar = new CloudCookies.Source() {
            @Override
            public boolean infoSupported() {
                return true;
            }

            @Override
            public java.util.List<String> info(String url) {
                java.util.List<String> out = new java.util.ArrayList<String>();
                if (url.contains(gitea)) out.add("i_like_gitea=s1; domain=" + gitea + "; path=/; httponly");
                if (url.contains(wp)) {
                    out.add("wordpress_logged_in_5c0e=admin%7Ctok; domain=" + wp + "; path=/; httponly");
                    if (url.contains("/wp-admin")) out.add("wordpress_5c0e=admin%7Cauth; domain=" + wp + "; path=/wp-admin; httponly");
                }
                return out;
            }

            @Override
            public String header(String url) {
                return null;
            }
        };
        java.util.Set<String> hosts = new java.util.LinkedHashSet<String>(Collections.singletonList(gitea));
        hosts.addAll(scope.hosts);
        Map<String, JsonObject> cookies = CloudCookies.collect(hosts, "http://" + gitea + ":8981/ch-alice/handoff-test", scope.urls, jar, 1_000);
        java.util.Set<String> names = new java.util.TreeSet<String>();
        for (JsonObject c : cookies.values()) names.add(c.get("name").getAsString() + " " + c.get("path").getAsString());
        assertTrue(names.toString(), names.contains("wordpress_5c0e /wp-admin"));
        assertTrue(names.toString(), names.contains("wordpress_logged_in_5c0e /"));
        assertTrue(names.toString(), names.contains("i_like_gitea /"));
        // Without the scope (as before) gitea's full sync carried only its own: WordPress's sign-in left the shadow.
        Map<String, JsonObject> alone = CloudCookies.collect(Collections.singletonList(gitea), "http://" + gitea + ":8981/ch-alice/handoff-test", null, jar, 1_000);
        assertEquals(1, alone.size());
    }
}
