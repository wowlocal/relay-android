package org.relaychat.agent.cloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.store.KeyValueStore;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The take-back's base on disk (relay-cloud-wire.md, "What a device reads on a route": the merge base): per task page
 * ({@code <bot>/<task>}), the hashes of what the phone last synced and the hosts it named ({@link CloudSyncState.Mirror},
 * hashes only: no cookie or storage value is ever written). Kept in the account's store beside the page's record (Relay:
 * the account's kv {@code cloud_mirrors}, deleted at logout), so a process death does not leave the merge without a
 * base. Thread-safe.
 */
public final class CloudMirrorStore {
    public static final String KEY = "cloud_mirrors";

    private final KeyValueStore store;
    private final Map<String, CloudSyncState.Mirror> mirrors = new LinkedHashMap<String, CloudSyncState.Mirror>();

    public CloudMirrorStore(KeyValueStore store) {
        this.store = store;
        JsonObject o = CloudJson.parseObject(store.get(KEY));
        for (Map.Entry<String, JsonElement> e : o.entrySet()) {
            if (e.getValue() != null && e.getValue().isJsonObject()) mirrors.put(e.getKey(), CloudSyncState.Mirror.decode(e.getValue().getAsJsonObject()));
        }
    }

    public synchronized CloudSyncState.Mirror get(String key) {
        CloudSyncState.Mirror m = mirrors.get(key);
        return m != null ? m.copy() : null;
    }

    /** Saves the page's mirror (unchanged: nothing is written). */
    public synchronized void put(String key, CloudSyncState.Mirror mirror) {
        if (key == null || mirror == null) return;
        CloudSyncState.Mirror known = mirrors.get(key);
        if (known != null && CloudJson.canonical(known.encode()).equals(CloudJson.canonical(mirror.encode()))) return;
        mirrors.put(key, mirror.copy());
        save();
    }

    public synchronized void remove(String key) {
        if (mirrors.remove(key) != null) save();
    }

    public synchronized java.util.Set<String> keys() {
        return new java.util.TreeSet<String>(mirrors.keySet());
    }

    /** What is written (tests and the debug state). */
    public synchronized String encode() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, CloudSyncState.Mirror> e : mirrors.entrySet()) o.add(e.getKey(), e.getValue().encode());
        return o.toString();
    }

    private void save() {
        store.put(KEY, encode());
    }
}
