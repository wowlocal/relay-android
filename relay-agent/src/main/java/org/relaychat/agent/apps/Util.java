package org.relaychat.agent.apps;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Small helpers the cores share, within minSdk 23 without desugaring: JSON without HTML escaping and with sorted keys
 * (iOS {@code JSONSerialization .sortedKeys}), base64 decoding ({@code java.util.Base64} is API 26), SHA-256, and
 * prefixes that never split a surrogate pair.
 */
public final class Util {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private Util() {
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static String string(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    public static String toJson(JsonElement e) {
        return GSON.toJson(e);
    }

    public static byte[] toBytes(JsonElement e) {
        return utf8(GSON.toJson(e));
    }

    /** The bytes as a JSON object; null when they are not one. */
    public static JsonObject parseObject(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        return parseObject(string(bytes));
    }

    public static JsonObject parseObject(String text) {
        try {
            JsonElement e = JsonParser.parseString(text);
            return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** A copy with every object's keys sorted (recursively): a stable serialization. */
    public static JsonElement sorted(JsonElement e) {
        if (e == null) {
            return null;
        }
        if (e.isJsonObject()) {
            List<String> keys = new ArrayList<String>(e.getAsJsonObject().keySet());
            Collections.sort(keys);
            JsonObject out = new JsonObject();
            for (String k : keys) out.add(k, sorted(e.getAsJsonObject().get(k)));
            return out;
        }
        if (e.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement v : e.getAsJsonArray()) out.add(sorted(v));
            return out;
        }
        return e;
    }

    public static String str(JsonObject o, String key) {
        JsonElement e = o != null ? o.get(key) : null;
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    public static long num(JsonObject o, String key, long fallback) {
        JsonElement e = o != null ? o.get(key) : null;
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            try {
                return (long) e.getAsDouble();
            } catch (RuntimeException ignored) {
            }
        }
        return fallback;
    }

    /** A number with its fraction ({@link #num} truncates: a density of 2.625 read back as 2). */
    public static double real(JsonObject o, String key, double fallback) {
        JsonElement e = o != null ? o.get(key) : null;
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            try {
                return e.getAsDouble();
            } catch (RuntimeException ignored) {
            }
        }
        return fallback;
    }

    public static boolean bool(JsonObject o, String key, boolean fallback) {
        JsonElement e = o != null ? o.get(key) : null;
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : fallback;
    }

    /** At most {@code limit} code points of {@code s} (Swift's {@code prefix} counts characters; close enough). */
    public static String prefix(String s, int limit) {
        if (s == null) {
            return "";
        }
        if (s.length() <= limit) {
            return s;
        }
        int count = s.codePointCount(0, s.length());
        if (count <= limit) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, limit));
    }

    public static int length(String s) {
        return s.codePointCount(0, s.length());
    }

    public static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder out = new StringBuilder(d.length * 2);
            for (byte b : d) {
                out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Standard base64 (padding optional, white space skipped); null when it is not base64. */
    public static byte[] base64Decode(String text) {
        int[] values = new int[text.length()];
        int n = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '+' || c == '-') v = 62;
            else if (c == '/' || c == '_') v = 63;
            else if (c == '=') break;
            else if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            else return null;
            values[n++] = v;
        }
        if (n % 4 == 1) {
            return null;
        }
        byte[] out = new byte[n * 3 / 4];
        int o = 0;
        int i = 0;
        for (; i + 3 < n; i += 4) {
            int x = (values[i] << 18) | (values[i + 1] << 12) | (values[i + 2] << 6) | values[i + 3];
            out[o++] = (byte) (x >> 16);
            out[o++] = (byte) (x >> 8);
            out[o++] = (byte) x;
        }
        if (n - i == 2) {
            int x = (values[i] << 18) | (values[i + 1] << 12);
            out[o++] = (byte) (x >> 16);
        } else if (n - i == 3) {
            int x = (values[i] << 18) | (values[i + 1] << 12) | (values[i + 2] << 6);
            out[o++] = (byte) (x >> 16);
            out[o++] = (byte) (x >> 8);
        }
        return out;
    }

    /** Standard base64 with padding. */
    public static String base64Encode(byte[] data) {
        final char[] alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        for (; i + 2 < data.length; i += 3) {
            int x = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
            out.append(alphabet[(x >> 18) & 63]).append(alphabet[(x >> 12) & 63]).append(alphabet[(x >> 6) & 63]).append(alphabet[x & 63]);
        }
        int rest = data.length - i;
        if (rest == 1) {
            int x = (data[i] & 0xff) << 16;
            out.append(alphabet[(x >> 18) & 63]).append(alphabet[(x >> 12) & 63]).append("==");
        } else if (rest == 2) {
            int x = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
            out.append(alphabet[(x >> 18) & 63]).append(alphabet[(x >> 12) & 63]).append(alphabet[(x >> 6) & 63]).append('=');
        }
        return out.toString();
    }
}
