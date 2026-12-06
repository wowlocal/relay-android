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
    public void pageSyncOverBudgetRefuses() {
        CloudSyncState.PageSync p = new CloudSyncState.PageSync("bot/big", "example.com");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300 * 1024; i++) big.append('x');
        CloudSyncState.PageSync.Outgoing out = p.prepare(snap(ls("blob", big.toString())), 0);
        assertNull(out.frame);
        assertEquals("too much page data (over 256 KB a minute)", out.refused);
        assertTrue(out.retryAfterWindow);
        assertEquals(out.refused, p.overBudget);
        assertTrue(p.needFull);
    }

    @Test
    public void hostsInPlay() {
        assertEquals(3, CloudSyncState.hostsInPlay(URL, Collections.singletonList("login.idp.net"),
                Collections.singletonList("https://api.example.com"), null).size());
    }
}
