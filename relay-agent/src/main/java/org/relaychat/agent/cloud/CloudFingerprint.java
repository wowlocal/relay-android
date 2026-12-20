package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.List;

/**
 * The phone WebView's browser profile for the cloud engine (asset {@code cloud-fingerprint.js}): UA, UA-CH, languages,
 * screen/window, CPU/memory, touch, WebGL adapter and worker navigator. The device syncs it as {@code fingerprint}
 * (CloudWebPage.snapshot -> misc.fingerprint); the cloud service's Chromium engine builds its context from it
 * (engines.py: stealth_for) so the page the site sees after the hand-off matches the phone. Whitelisted and bounded:
 * primitives, short strings, small lists, and the numeric fields the engine uses.
 */
public final class CloudFingerprint {
    private CloudFingerprint() {
    }

    static final List<String> STRINGS = Arrays.asList("ua", "platform", "language", "tz", "chrome", "notification", "mediaDevices",
            "vendor", "vendorSub", "productSub", "appName", "appCodeName", "appVersion");
    static final List<String> NUMS = Arrays.asList("hardwareConcurrency", "deviceMemory", "maxTouchPoints");
    static final List<String> GL_STRINGS = Arrays.asList("ver", "sl", "vendor", "renderer", "umv", "umr");
    static final List<String> GL_NUMS = Arrays.asList("maxTex", "maxVA", "maxVU", "maxFU", "maxTIU");
    static final List<String> GL_RANGES = Arrays.asList("vp", "lineRange", "pointRange");

    /** The script's answer as the wire's {@code fingerprint}; null when it is not one (no user agent string). */
    public static JsonObject collect(JsonElement raw) {
        if (raw == null || !raw.isJsonObject()) return null;
        JsonObject in = raw.getAsJsonObject();
        JsonObject out = new JsonObject();
        for (String k : STRINGS) {
            String v = CloudJson.optStr(in, k);
            if (v != null) out.addProperty(k, v.length() > 400 ? v.substring(0, 400) : v);
        }
        if (!out.has("ua")) return null;
        for (String k : NUMS) {
            Long n = CloudJson.optNum(in, k);
            if (n != null) out.addProperty(k, Math.max(0, Math.min(n, 4096)));
        }
        for (String list : new String[]{"languages", "mimeTypes"}) {
            JsonArray a = new JsonArray();
            JsonArray src = CloudJson.arr(in, list);
            if (src != null) {
                for (JsonElement e : src) {
                    if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && a.size() < 16) {
                        String v = e.getAsString();
                        a.add(v.length() > 64 ? v.substring(0, 64) : v);
                    }
                }
            }
            if (a.size() > 0) out.add(list, a);
        }
        JsonArray plugins = new JsonArray();
        JsonArray srcP = CloudJson.arr(in, "plugins");
        if (srcP != null) {
            for (JsonElement e : srcP) {
                if (plugins.size() >= 12) break;
                if (e == null || !e.isJsonObject()) continue;
                JsonObject po = e.getAsJsonObject();
                JsonObject o = new JsonObject();
                for (String k : new String[]{"name", "filename", "description"}) {
                    String v = CloudJson.optStr(po, k);
                    if (v != null) o.addProperty(k, v.length() > 80 ? v.substring(0, 80) : v);
                }
                if (o.has("name")) plugins.add(o);
            }
        }
        if (plugins.size() > 0) out.add("plugins", plugins);
        if ((in.has("pdfViewerEnabled") || in.has("cookieEnabled") || in.has("onLine"))) {
            for (String k : new String[]{"pdfViewerEnabled", "cookieEnabled", "onLine"}) {
                if (in.has(k) && in.get(k).isJsonPrimitive() && in.get(k).getAsJsonPrimitive().isBoolean()) out.addProperty(k, in.get(k).getAsBoolean());
            }
        }
        JsonObject uad = CloudJson.obj(in, "uad");
        if (uad != null) out.add("uad", uad(uad));
        JsonObject gl = CloudJson.obj(in, "gl");
        if (gl != null) out.add("gl", gl(gl));
        JsonObject worker = CloudJson.obj(in, "worker");
        if (worker != null) out.add("worker", worker(worker));
        for (String k : new String[]{"screen", "window"}) {
            JsonObject d = CloudJson.obj(in, k);
            if (d == null) continue;
            JsonObject o = new JsonObject();
            String[] nums = k.equals("screen") ? new String[]{"width", "height", "availWidth", "availHeight", "colorDepth", "pixelDepth"}
                    : new String[]{"innerWidth", "innerHeight", "outerWidth", "outerHeight", "devicePixelRatio", "screenX", "screenY"};
            for (String n : nums) {
                Long v = CloudJson.optNum(d, n);
                if (v != null) o.addProperty(n, v);
            }
            if (k.equals("screen")) {
                String ori = CloudJson.optStr(d, "orientation");
                if (ori != null) o.addProperty("orientation", ori.length() > 40 ? ori.substring(0, 40) : ori);
            }
            if (o.size() > 0) out.add(k, o);
        }
        return out;
    }

    private static JsonObject uad(JsonObject in) {
        JsonObject o = new JsonObject();
        for (String k : new String[]{"platform", "platformVersion", "architecture", "model", "bitness", "uaFullVersion"}) {
            String v = CloudJson.optStr(in, k);
            if (v != null) o.addProperty(k, v.length() > 80 ? v.substring(0, 80) : v);
        }
        for (String k : new String[]{"mobile", "wow64"}) {
            if (in.has(k) && in.get(k).isJsonPrimitive() && in.get(k).getAsJsonPrimitive().isBoolean()) o.addProperty(k, in.get(k).getAsBoolean());
        }
        for (String list : new String[]{"brands", "fullVersionList"}) {
            JsonArray a = new JsonArray();
            JsonArray src = CloudJson.arr(in, list);
            if (src != null) {
                for (JsonElement e : src) {
                    if (a.size() >= 8 || e == null || !e.isJsonObject()) continue;
                    JsonObject bo = e.getAsJsonObject();
                    String brand = CloudJson.optStr(bo, "brand"), ver = CloudJson.optStr(bo, "version");
                    if (brand == null) continue;
                    JsonObject b = new JsonObject();
                    b.addProperty("brand", brand.length() > 40 ? brand.substring(0, 40) : brand);
                    b.addProperty("version", ver != null ? (ver.length() > 30 ? ver.substring(0, 30) : ver) : "");
                    a.add(b);
                }
            }
            if (a.size() > 0) o.add(list, a);
        }
        return o;
    }

    private static JsonObject gl(JsonObject in) {
        JsonObject o = new JsonObject();
        for (String k : GL_STRINGS) {
            String v = CloudJson.optStr(in, k);
            if (v != null) o.addProperty(k, v.length() > 200 ? v.substring(0, 200) : v);
        }
        for (String k : GL_NUMS) {
            Long n = CloudJson.optNum(in, k);
            if (n != null) o.addProperty(k, Math.max(0, Math.min(n, 1 << 20)));
        }
        for (String k : GL_RANGES) {
            JsonArray src = CloudJson.arr(in, k);
            if (src == null) continue;
            JsonArray a = new JsonArray();
            for (JsonElement e : src) {
                if (a.size() >= 2) break;
                if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) a.add(e.getAsDouble());
            }
            if (a.size() == 2) o.add(k, a);
        }
        JsonArray exts = new JsonArray();
        JsonArray srcE = CloudJson.arr(in, "exts");
        if (srcE != null) {
            for (JsonElement e : srcE) {
                if (exts.size() >= 256) break;
                if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) exts.add(e.getAsString().length() > 64 ? e.getAsString().substring(0, 64) : e.getAsString());
            }
        }
        if (exts.size() > 0) o.add("exts", exts);
        if (in.has("webgl2") && in.get("webgl2").isJsonPrimitive() && in.get("webgl2").getAsJsonPrimitive().isBoolean()) o.addProperty("webgl2", in.get("webgl2").getAsBoolean());
        return o;
    }

    private static JsonObject worker(JsonObject in) {
        JsonObject o = new JsonObject();
        for (String k : new String[]{"userAgent", "platform", "language"}) {
            String v = CloudJson.optStr(in, k);
            if (v != null) o.addProperty(k, v.length() > 400 ? v.substring(0, 400) : v);
        }
        for (String k : new String[]{"hardwareConcurrency", "deviceMemory", "maxTouchPoints"}) {
            Long n = CloudJson.optNum(in, k);
            if (n != null) o.addProperty(k, Math.max(0, Math.min(n, 4096)));
        }
        JsonArray langs = new JsonArray();
        JsonArray src = CloudJson.arr(in, "languages");
        if (src != null) {
            for (JsonElement e : src) {
                if (langs.size() >= 8) break;
                if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) langs.add(e.getAsString().length() > 32 ? e.getAsString().substring(0, 32) : e.getAsString());
            }
        }
        if (langs.size() > 0) o.add("languages", langs);
        return o;
    }
}
