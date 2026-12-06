package org.relaychat.agent.cloud;

import com.google.gson.JsonObject;

import org.junit.Test;
import org.relaychat.agent.store.KeyValueStore;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The merge base survives a process death (relay-cloud-wire.md, "What a device reads on a route"): the mirror is kept
 * in the account's store, hashes only, and the take-back merges against the restored copy as against the live one.
 */
public class CloudMirrorStoreTest {
    static final String COOKIE_VALUE = "s3cr3t-session-0123456789";
    static final String STORAGE_VALUE = "eyJhbGciOiJIUzI1NiJ9.refresh-token-value";
    static final String FIELD_VALUE = "typed-into-a-field-4242";

    @Test
    public void roundTripKeepsHashesAndNoValues() {
        CloudSyncState.Snapshot s = new CloudSyncState.Snapshot("https://app.example.com/inbox", "https://app.example.com");
        JsonObject c = CloudCookies.parseSetCookie("sid=" + COOKIE_VALUE + "; Domain=.example.com; HttpOnly", "app.example.com", 0);
        s.cookies.put(CloudCookies.key(c), c);
        Map<String, String> ls = new LinkedHashMap<String, String>();
        ls.put("refresh", STORAGE_VALUE);
        s.localStorage = ls;
        s.sessionStorage = new LinkedHashMap<String, String>();
        s.misc.put("hosts", CloudJson.array(Collections.singletonList("login.idp.net")));
        // pageState carries what the person typed: never kept as text.
        JsonObject pageState = new JsonObject();
        com.google.gson.JsonArray fields = new com.google.gson.JsonArray();
        JsonObject field = new JsonObject();
        field.addProperty("sel", "#q");
        field.addProperty("value", FIELD_VALUE);
        fields.add(field);
        pageState.add("fields", fields);
        s.misc.put("pageState", pageState);
        CloudSyncState.Mirror mirror = CloudSyncState.compute(s, new CloudSyncState.Mirror(), true).mirror;

        KeyValueStore.Memory kv = new KeyValueStore.Memory();
        new CloudMirrorStore(kv).put("bot/flights", mirror);
        String onDisk = kv.get(CloudMirrorStore.KEY);
        assertNotNull(onDisk);
        assertFalse("no cookie value on disk", onDisk.contains(COOKIE_VALUE));
        assertFalse("no storage value on disk", onDisk.contains(STORAGE_VALUE));
        assertFalse("no field value on disk", onDisk.contains(FIELD_VALUE));
        assertFalse("no page state on disk", onDisk.contains("#q"));
        assertTrue(onDisk.contains(CloudJson.hash(COOKIE_VALUE)));

        // A new process: the base comes back from the store.
        CloudSyncState.Mirror restored = new CloudMirrorStore(kv).get("bot/flights");
        assertNotNull(restored);
        assertEquals(mirror.cookieValues, restored.cookieValues);
        assertEquals(mirror.cookies, restored.cookies);
        assertEquals(mirror.localStorageOf("https://app.example.com"), restored.localStorageOf("https://app.example.com"));
        assertEquals(mirror.sizes.get("https://app.example.com").total(), restored.sizes.get("https://app.example.com").total());
        assertTrue(restored.hosts.contains("login.idp.net"));
        assertTrue(restored.hosts.contains("app.example.com"));
        // Nothing changed since the delta: an empty delta from the restored mirror.
        assertTrue(CloudSyncState.compute(s, restored, false).isEmpty());

        // The take-back against the restored base: the phone's offline edit survives, the cloud's rotation lands.
        Map<String, String> phone = new HashMap<String, String>();
        phone.put("refresh", "phone-edited-offline");
        Map<String, String> cloud = new HashMap<String, String>();
        cloud.put("refresh", STORAGE_VALUE);
        cloud.put("cloudNew", "1");
        CloudMerge.StorageOutcome merged = CloudMerge.storage(phone, cloud, restored.localStorageOf("https://app.example.com"));
        assertEquals("phone-edited-offline", merged.merged.get("refresh"));
        assertEquals("1", merged.merged.get("cloudNew"));
        JsonObject rotated = c.deepCopy();
        rotated.addProperty("value", "rotated-in-the-cloud");
        Map<String, String> phoneCookies = new HashMap<String, String>();
        phoneCookies.put(CloudCookies.key(c), COOKIE_VALUE);
        CloudMerge.CookieOutcome cookies = CloudMerge.cookies(Collections.singletonList(rotated), Collections.<JsonObject>emptyList(), phoneCookies,
                restored.cookieValues, null);
        assertEquals(1, cookies.set.size());

        // Removed with its page.
        CloudMirrorStore store = new CloudMirrorStore(kv);
        store.remove("bot/flights");
        assertNull(new CloudMirrorStore(kv).get("bot/flights"));
    }
}
