package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The take-back's merges (docs relay-cloud-handoff.md, "Storage written while offline"). */
public class CloudMergeTest {
    static JsonObject cookie(String name, String domain, String value) {
        JsonObject c = new JsonObject();
        c.addProperty("name", name);
        c.addProperty("domain", domain);
        c.addProperty("path", "/");
        c.addProperty("value", value);
        return c;
    }

    static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static Map<String, String> hashes(Map<String, String> values) {
        Map<String, String> m = new HashMap<String, String>();
        for (Map.Entry<String, String> e : values.entrySet()) m.put(e.getKey(), CloudJson.hash(e.getValue()));
        return m;
    }

    @Test
    public void cookiesThreeWay() {
        String sid = "sid|example.com|/", pref = "pref|example.com|/", gone = "gone|example.com|/", mine = "mine|example.com|/";
        // The base is hashes only (it is kept on disk): CloudJson.hash of each value at the last sync.
        Map<String, String> base = hashes(map(sid, "s1", pref, "p1", gone, "g1", mine, "m1"));
        // The phone changed pref and mine offline; the cloud changed sid, kept pref, deleted gone and mine.
        Map<String, String> phone = map(sid, "s1", pref, "p2", gone, "g1", mine, "m2");
        List<JsonObject> cloud = Arrays.asList(cookie("sid", ".example.com", "s9"), cookie("pref", ".example.com", "p1"), cookie("x", ".evil.com", "1"));
        List<JsonObject> deleted = Arrays.asList(cookie("gone", ".example.com", ""), cookie("mine", ".example.com", ""));
        CloudSite.ImportFilter filter = new CloudSite.ImportFilter(Collections.singletonList("example.com"), null);
        CloudMerge.CookieOutcome out = CloudMerge.cookies(cloud, deleted, phone, base, filter);
        assertEquals(1, out.set.size());
        assertEquals("s9", out.set.get(0).get("value").getAsString());
        assertEquals(Arrays.asList(pref, mine), out.keptPhone);
        assertEquals(Collections.singletonList(gone), out.delete);
        assertEquals(1, out.filtered);
    }

    @Test
    public void storagePerKey() {
        Map<String, String> base = map("same", "1", "phoneOnly", "a", "cloudOnly", "x", "both", "b", "phoneDeleted", "d", "cloudDeleted", "e");
        Map<String, String> phone = map("same", "1", "phoneOnly", "a2", "cloudOnly", "x", "both", "b-phone", "cloudDeleted", "e", "phoneNew", "n");
        Map<String, String> cloud = map("same", "1", "phoneOnly", "a", "cloudOnly", "x2", "both", "b-cloud", "phoneDeleted", "d", "cloudNew", "c");
        CloudMerge.StorageOutcome out = CloudMerge.storage(phone, cloud, hashes(base));
        assertEquals("1", out.merged.get("same"));
        assertEquals("a2", out.merged.get("phoneOnly"));
        assertEquals("x2", out.merged.get("cloudOnly"));
        assertEquals("b-cloud", out.merged.get("both"));
        assertFalse(out.merged.containsKey("phoneDeleted"));
        assertFalse(out.merged.containsKey("cloudDeleted"));
        assertEquals("n", out.merged.get("phoneNew"));
        assertEquals("c", out.merged.get("cloudNew"));
        assertEquals(Collections.singletonList("both"), out.conflicts);
        assertTrue(out.keptPhone.contains("phoneOnly") && out.keptPhone.contains("phoneDeleted") && out.keptPhone.contains("phoneNew"));
        assertTrue(out.tookCloud.contains("cloudOnly") && out.tookCloud.contains("cloudDeleted") && out.tookCloud.contains("cloudNew"));
    }

    @Test
    public void sessionStorageAtTakeBackIsTheCloudsAsItIs() {
        // The lab's session case: the restore's fresh page reads sessionStorage empty. Merged against the base that reads
        // as the phone deleting every key (signed out); the take-back takes the cloud's values as they are.
        Map<String, String> cloud = map("sess", "token-1", "step", "3");
        Map<String, String> base = hashes(map("sess", "token-1", "step", "2"));
        CloudMerge.StorageOutcome naive = CloudMerge.storage(new HashMap<String, String>(), cloud, base);
        assertFalse("the bug: an unchanged session key read as deleted on the phone", naive.merged.containsKey("sess"));
        assertEquals(cloud, CloudMerge.sessionTakeBack(cloud));
    }

    @Test
    public void storageWithNoBaseTakesTheCloudOnConflict() {
        // Never synced (no base): both sides "changed"; the cloud's value wins where they differ, union otherwise.
        CloudMerge.StorageOutcome out = CloudMerge.storage(map("k", "phone", "p", "1"), map("k", "cloud", "c", "2"), new HashMap<String, String>());
        assertEquals("cloud", out.merged.get("k"));
        assertEquals("1", out.merged.get("p"));
        assertEquals("2", out.merged.get("c"));
        assertEquals(Collections.singletonList("k"), out.conflicts);
    }

    static JsonObject db(String name, String... storeAndRecord) {
        JsonObject d = new JsonObject();
        d.addProperty("name", name);
        d.addProperty("version", 1);
        JsonArray stores = new JsonArray();
        for (int i = 0; i < storeAndRecord.length; i += 2) {
            JsonObject s = new JsonObject();
            s.addProperty("name", storeAndRecord[i]);
            JsonArray records = new JsonArray();
            JsonObject r = new JsonObject();
            r.addProperty("k", 1);
            r.addProperty("v", storeAndRecord[i + 1]);
            records.add(r);
            s.add("records", records);
            stores.add(s);
        }
        d.add("stores", stores);
        return d;
    }

    @Test
    public void indexedDbPerStore() {
        JsonArray phoneDump = new JsonArray();
        phoneDump.add(db("app", "keys", "k1", "cache", "c1"));
        Map<String, String> base = CloudMerge.storeHashes(phoneDump);
        assertEquals(2, base.size());
        JsonArray cloud = new JsonArray();
        cloud.add(db("app", "keys", "k1", "cache", "c2"));
        CloudMerge.IndexedDBOutcome out = CloudMerge.indexedDB(cloud, base);
        assertEquals(Collections.singletonList(CloudMerge.storeKey("app", "cache")), out.tookCloud);
        assertEquals(Collections.singletonList(CloudMerge.storeKey("app", "keys")), out.keptPhone);
        assertEquals(1, out.write.size());
        assertEquals(1, out.write.get(0).getAsJsonObject().getAsJsonArray("stores").size());
        // Nothing changed in the cloud: nothing written.
        CloudMerge.IndexedDBOutcome none = CloudMerge.indexedDB(phoneDump, base);
        assertEquals(0, none.write.size());
        assertEquals(new ArrayList<String>(), none.tookCloud);
    }
}
