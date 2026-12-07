package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * JSON helpers of the cloud hand-off (docs relay-cloud-handoff.md, iOS {@code CloudJSON}): a canonical form (sorted
 * keys) so a value hashes the same however it was built, the mirror's 8-byte hashes, and lenient readers (a missing or
 * mistyped key takes its default, so a newer plugin's additions never break an older phone). Values are secrets:
 * nothing here logs them.
 */
public final class CloudJson {
    /** The hash of an absent value (a storage key that is not there). */
    public static final String ABSENT = "-";

    private CloudJson() {
    }

    /** The canonical text of {@code value}: objects with sorted keys, no spaces. */
    public static String canonical(JsonElement value) {
        StringBuilder b = new StringBuilder();
        write(b, value);
        return b.toString();
    }

    private static void write(StringBuilder b, JsonElement v) {
        if (v == null || v.isJsonNull()) {
            b.append("null");
        } else if (v.isJsonObject()) {
            TreeMap<String, JsonElement> sorted = new TreeMap<String, JsonElement>();
            for (Map.Entry<String, JsonElement> e : v.getAsJsonObject().entrySet()) sorted.put(e.getKey(), e.getValue());
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonElement> e : sorted.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(new JsonPrimitive(e.getKey()).toString()).append(':');
                write(b, e.getValue());
            }
            b.append('}');
        } else if (v.isJsonArray()) {
            b.append('[');
            boolean first = true;
            for (JsonElement x : v.getAsJsonArray()) {
                if (!first) b.append(',');
                first = false;
                write(b, x);
            }
            b.append(']');
        } else {
            b.append(v.toString());
        }
    }

    /** UTF-8 bytes of the canonical text (what the budgets count). */
    public static int size(JsonElement value) {
        return canonical(value).getBytes(StandardCharsets.UTF_8).length;
    }

    /** The mirror's hash of a value: 8 bytes of SHA-256, hex; {@link #ABSENT} for null. */
    public static String hash(String value) {
        if (value == null) return ABSENT;
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder s = new StringBuilder(16);
            for (int i = 0; i < 8; i++) s.append(String.format("%02x", d[i] & 0xff));
            return s.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The hash of any JSON value (its canonical text). */
    public static String hashJson(JsonElement value) {
        return hash(canonical(value));
    }

    public static JsonElement parse(String text) {
        try {
            return JsonParser.parseString(text);
        } catch (RuntimeException e) {
            return JsonNull.INSTANCE;
        }
    }

    public static JsonObject parseObject(String text) {
        JsonElement e = parse(text);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    }

    // MARK: Lenient readers

    public static String str(JsonObject o, String key, String fallback) {
        if (o == null) return fallback;
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return fallback;
        try {
            return e.getAsString();
        } catch (RuntimeException x) {
            return fallback;
        }
    }

    /** A string, or null when absent / null / not a string. */
    public static String optStr(JsonObject o, String key) {
        return str(o, key, null);
    }

    public static boolean bool(JsonObject o, String key, boolean fallback) {
        if (o == null) return fallback;
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return fallback;
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isBoolean()) return p.getAsBoolean();
        if (p.isString()) return "true".equalsIgnoreCase(p.getAsString());
        return fallback;
    }

    public static long num(JsonObject o, String key, long fallback) {
        if (o == null) return fallback;
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return fallback;
        try {
            return (long) e.getAsDouble();
        } catch (RuntimeException x) {
            return fallback;
        }
    }

    /** A number, or null when absent. */
    public static Long optNum(JsonObject o, String key) {
        if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) return null;
        try {
            return (long) o.get(key).getAsDouble();
        } catch (RuntimeException x) {
            return null;
        }
    }

    public static JsonObject obj(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    public static JsonArray arr(JsonObject o, String key) {
        if (o == null) return new JsonArray();
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    public static List<String> strings(JsonArray a) {
        List<String> out = new ArrayList<String>();
        if (a == null) return out;
        for (JsonElement e : a) {
            if (e != null && e.isJsonPrimitive()) out.add(e.getAsString());
        }
        return out;
    }

    public static JsonArray array(Iterable<String> values) {
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        return a;
    }

    /** A string map ({@code localStorage}) from a JSON object; non-string values are left out. Insertion order kept. */
    public static Map<String, String> stringMap(JsonElement value) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (value == null || !value.isJsonObject()) return out;
        for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) {
            JsonElement v = e.getValue();
            if (v != null && v.isJsonPrimitive()) out.put(e.getKey(), v.getAsString());
        }
        return out;
    }

    public static JsonObject toObject(Map<String, String> map) {
        JsonObject o = new JsonObject();
        List<String> keys = new ArrayList<String>(map.keySet());
        Collections.sort(keys);
        for (String k : keys) o.addProperty(k, map.get(k));
        return o;
    }
}
