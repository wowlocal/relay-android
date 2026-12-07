package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The merges of a take-back (docs relay-cloud-handoff.md, "Storage written while offline"; iOS {@code CloudMerge}).
 * Pure: the WebView side reads the phone's state, asks these what to write, and writes it.
 *
 * <p>The base is what the phone last synced to the cloud's shadow ({@link CloudSyncState.Mirror}): a cookie's value, a
 * storage key's hash, an IndexedDB store's hash. Against it each side either changed a value or did not.
 */
public final class CloudMerge {
    private CloudMerge() {
    }

    // MARK: Cookies: three-way

    public static final class CookieOutcome {
        /** The cloud's cookies to write (wire objects). */
        public final List<JsonObject> set = new ArrayList<JsonObject>();
        /** Keys of the phone's cookies to delete. */
        public final List<String> delete = new ArrayList<String>();
        /** Cookies only the phone changed since the base: the phone's value stays. */
        public final List<String> keptPhone = new ArrayList<String>();
        /** Left out by the import filter. */
        public int filtered;
    }

    /**
     * The cloud's cookies win, except a cookie only the phone changed since the base (the cloud's value is still the
     * base); a cookie the cloud deleted goes only when the phone has not changed it since the base. {@code phone}: key
     * → the phone's value now; {@code base}: key → {@code CloudJson.hash} of the value at the last sync (hashes only).
     */
    public static CookieOutcome cookies(List<JsonObject> cloud, List<JsonObject> deleted, Map<String, String> phone,
                                        Map<String, String> base, CloudSite.ImportFilter filter) {
        CookieOutcome out = new CookieOutcome();
        for (JsonObject cookie : cloud) {
            String name = CloudJson.optStr(cookie, "name");
            String domain = CloudJson.optStr(cookie, "domain");
            if (name == null || domain == null) continue;
            if (filter != null && !filter.allowsCookieDomain(domain)) {
                out.filtered++;
                continue;
            }
            String key = CloudSite.cookieKey(name, domain, CloudJson.optStr(cookie, "path"));
            String value = CloudJson.optStr(cookie, "value");
            String have = phone.get(key);
            String was = base.get(key);
            if (have != null && was != null && !CloudJson.hash(have).equals(was) && was.equals(CloudJson.hash(value != null ? value : ""))) {
                out.keptPhone.add(key);
                continue;
            }
            // The same value as the phone's is still written, so its flags and expiry follow the cloud's.
            out.set.add(cookie);
        }
        for (JsonObject cookie : deleted) {
            String name = CloudJson.optStr(cookie, "name");
            String domain = CloudJson.optStr(cookie, "domain");
            if (name == null || domain == null) continue;
            if (filter != null && !filter.allowsCookieDomain(domain)) {
                out.filtered++;
                continue;
            }
            String key = CloudSite.cookieKey(name, domain, CloudJson.optStr(cookie, "path"));
            String have = phone.get(key);
            if (have == null) continue;
            String was = base.get(key);
            if (was != null && !CloudJson.hash(have).equals(was)) {
                out.keptPhone.add(key); // the phone changed it since: it stays
                continue;
            }
            out.delete.add(key);
        }
        return out;
    }

    // MARK: localStorage / sessionStorage: per key

    public static final class StorageOutcome {
        /** The area as it is written back (replacing what the origin has). */
        public final Map<String, String> merged = new LinkedHashMap<String, String>();
        /** Keys changed only on the phone since the base: the phone's value (or its deletion) stays. */
        public final List<String> keptPhone = new ArrayList<String>();
        /** Keys changed only in the cloud: the cloud's. */
        public final List<String> tookCloud = new ArrayList<String>();
        /** Keys changed on both: the cloud's (it held the site's session), logged. */
        public final List<String> conflicts = new ArrayList<String>();
    }

    /** One area of one origin. {@code base}: key → {@code CloudJson.hash(value)} at the last sync (missing: absent). */
    public static StorageOutcome storage(Map<String, String> phone, Map<String, String> cloud, Map<String, String> base) {
        StorageOutcome out = new StorageOutcome();
        TreeSet<String> keys = new TreeSet<String>();
        keys.addAll(phone.keySet());
        keys.addAll(cloud.keySet());
        keys.addAll(base.keySet());
        for (String key : keys) {
            String was = base.containsKey(key) ? base.get(key) : CloudJson.ABSENT;
            String phoneValue = phone.get(key);
            String cloudValue = cloud.get(key);
            boolean phoneChanged = !CloudJson.hash(phoneValue).equals(was);
            boolean cloudChanged = !CloudJson.hash(cloudValue).equals(was);
            String chosen;
            if (phoneChanged && !cloudChanged) {
                chosen = phoneValue;
                out.keptPhone.add(key);
            } else if (cloudChanged && !phoneChanged) {
                chosen = cloudValue;
                out.tookCloud.add(key);
            } else if (phoneChanged) {
                chosen = cloudValue;
                if (phoneValue == null ? cloudValue != null : !phoneValue.equals(cloudValue)) out.conflicts.add(key);
            } else {
                // Neither changed: both are the base (equal), whichever is present.
                chosen = cloudValue != null ? cloudValue : phoneValue;
            }
            if (chosen != null) out.merged.put(key, chosen);
        }
        return out;
    }

    /**
     * sessionStorage at take-back (found on iOS in the lab's {@code session} case): the phone's page closed at the
     * takeover, so the restore's fresh page reads it empty; merged against the base that reads as the phone deleting every
     * key, and the page comes back signed out. The phone cannot have changed it since: the cloud's values, as they are.
     */
    public static Map<String, String> sessionTakeBack(Map<String, String> cloud) {
        return new LinkedHashMap<String, String>(cloud);
    }

    // MARK: IndexedDB: per store

    /** {@code db\u0001store}: a store's key in the mirror. */
    public static String storeKey(String db, String store) {
        return db + "\u0001" + store;
    }

    /** storeKey → hash of the store (its schema and records), over a transfer.js {@code indexedDB} dump. */
    public static Map<String, String> storeHashes(JsonArray databases) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (databases == null) return out;
        for (JsonElement d : databases) {
            if (d == null || !d.isJsonObject()) continue;
            String name = CloudJson.optStr(d.getAsJsonObject(), "name");
            if (name == null) continue;
            for (JsonElement s : CloudJson.arr(d.getAsJsonObject(), "stores")) {
                if (s == null || !s.isJsonObject()) continue;
                String store = CloudJson.optStr(s.getAsJsonObject(), "name");
                if (store == null) continue;
                out.put(storeKey(name, store), CloudJson.hashJson(s));
            }
        }
        return out;
    }

    public static final class IndexedDBOutcome {
        /** The cloud's databases with only the stores it changed (each listed store cleared and refilled). */
        public final JsonArray write = new JsonArray();
        public final List<String> tookCloud = new ArrayList<String>();
        public final List<String> keptPhone = new ArrayList<String>();
    }

    /**
     * The cloud's store when it changed there since the base, else the phone's (left alone). A store the cloud does not
     * have is left alone too (one it could not export, or deleted: the phone's stays).
     */
    public static IndexedDBOutcome indexedDB(JsonArray cloud, Map<String, String> base) {
        IndexedDBOutcome out = new IndexedDBOutcome();
        if (cloud == null) return out;
        for (JsonElement d : cloud) {
            if (d == null || !d.isJsonObject()) continue;
            JsonObject db = d.getAsJsonObject();
            String name = CloudJson.optStr(db, "name");
            if (name == null) continue;
            JsonArray stores = new JsonArray();
            for (JsonElement s : CloudJson.arr(db, "stores")) {
                if (s == null || !s.isJsonObject()) continue;
                String store = CloudJson.optStr(s.getAsJsonObject(), "name");
                if (store == null) continue;
                String key = storeKey(name, store);
                if (!CloudJson.hashJson(s).equals(base.get(key))) {
                    stores.add(s);
                    out.tookCloud.add(key);
                } else {
                    out.keptPhone.add(key);
                }
            }
            if (stores.size() > 0) {
                JsonObject copy = db.deepCopy();
                copy.add("stores", stores);
                out.write.add(copy);
            }
        }
        return out;
    }

    /** The keys of a list, sorted (debug lines). */
    static List<String> sorted(List<String> in) {
        List<String> out = new ArrayList<String>(in);
        Collections.sort(out);
        return out;
    }
}
