package org.relaychat.agent.agentcalls;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * relay.agent's result cache (iOS {@code RelayAppAgent.cache}): with {@code maxAge} an ok answer is kept under the SHA-256
 * of the call (op, app, tool or text, args, data, schema, into: the request body without {@code sent_at},
 * {@code timeout_ms} and {@code id}, keys sorted), on disk per account ({@code relay-apps/<account>/agent-cache.json}),
 * at most 120 entries (the oldest go) of at most 256 KB each. Times are wall-clock ms (they outlive the process).
 */
public final class ResultCache {
    public static final int MAX_ENTRIES = 120;
    public static final int MAX_ANSWER_BYTES = 256 * 1024;

    private static final class Entry {
        final long at;
        final String answer;

        Entry(long at, String answer) {
            this.at = at;
            this.answer = answer;
        }
    }

    private final FileStore files;
    private final String path;
    private final Map<String, Entry> entries = new HashMap<String, Entry>();

    public ResultCache(FileStore files, String path) {
        this.files = files;
        this.path = path;
        JsonObject o = Util.parseObject(files.read(path));
        if (o != null) {
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                String answer = Util.str(e.getValue().getAsJsonObject(), "answer");
                if (answer != null) entries.put(e.getKey(), new Entry(Util.num(e.getValue().getAsJsonObject(), "at", 0), answer));
            }
        }
    }

    /** The key of a call: SHA-256 over the request body without its per-call fields, keys sorted. */
    public static String key(JsonObject body) {
        JsonObject keyed = body.deepCopy();
        keyed.remove("sent_at");
        keyed.remove("timeout_ms");
        keyed.remove("id");
        return Util.sha256Hex(Util.toBytes(Util.sorted(keyed)));
    }

    /** The answer kept under {@code key} if it is at most {@code maxAgeMs} old, with {@code cached} and {@code age_ms}. */
    public synchronized JsonObject get(String key, long maxAgeMs, long nowMs) {
        Entry e = entries.get(key);
        if (e == null || nowMs - e.at > maxAgeMs) {
            return null;
        }
        JsonObject answer = Util.parseObject(e.answer);
        if (answer == null) {
            return null;
        }
        answer.addProperty("cached", true);
        answer.addProperty("age_ms", nowMs - e.at);
        return answer;
    }

    /** Keeps an ok answer (one over 256 KB is not kept); false when it was not. */
    public synchronized boolean put(String key, JsonObject answer, long nowMs) {
        String raw = Util.toJson(answer);
        if (Util.utf8(raw).length > MAX_ANSWER_BYTES) {
            return false;
        }
        entries.put(key, new Entry(nowMs, raw));
        if (entries.size() > MAX_ENTRIES) {
            List<Map.Entry<String, Entry>> all = new ArrayList<Map.Entry<String, Entry>>(entries.entrySet());
            Collections.sort(all, new Comparator<Map.Entry<String, Entry>>() {
                @Override
                public int compare(Map.Entry<String, Entry> a, Map.Entry<String, Entry> b) {
                    return Long.compare(a.getValue().at, b.getValue().at);
                }
            });
            for (int i = 0; i < all.size() - MAX_ENTRIES; i++) entries.remove(all.get(i).getKey());
        }
        save();
        return true;
    }

    public synchronized int size() {
        return entries.size();
    }

    /** The debug remote's {@code agent-cache-clear}. */
    public synchronized void clear() {
        entries.clear();
        save();
    }

    private void save() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            JsonObject v = new JsonObject();
            v.addProperty("at", e.getValue().at);
            v.addProperty("answer", e.getValue().answer);
            o.add(e.getKey(), v);
        }
        files.write(path, Util.toBytes(o));
    }
}
