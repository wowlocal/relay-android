package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The phone page's device profile for the cloud engine (asset {@code cloud-profile.js}), synced as
 * {@code deviceProfile} (CloudWebPage.snapshot, misc.deviceProfile). The cloud service turns it into ordinary
 * Playwright context options only (engines.py, device_context): the User-Agent string, the locale from the first
 * language, the timezone, the screen size and the device scale factor. Nothing else is collected or kept: no WebGL,
 * CPU, memory, plugins or client hints, because the cloud browser must not pose as the phone's hardware.
 */
public final class CloudDeviceProfile {
    private CloudDeviceProfile() {
    }

    /** The script's answer as the wire's {@code deviceProfile}; null when it is not one (no User-Agent string). */
    public static JsonObject collect(JsonElement raw) {
        if (raw == null || !raw.isJsonObject()) return null;
        JsonObject in = raw.getAsJsonObject();
        String ua = CloudJson.optStr(in, "ua");
        if (ua == null || ua.isEmpty() || ua.length() >= 400) return null;
        JsonObject out = new JsonObject();
        out.addProperty("ua", ua);
        JsonArray langs = new JsonArray();
        JsonArray src = CloudJson.arr(in, "languages");
        if (src != null) {
            for (JsonElement e : src) {
                if (langs.size() >= 4) break;
                if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
                    String v = e.getAsString();
                    if (!v.isEmpty() && v.length() <= 35) langs.add(v);
                }
            }
        }
        if (langs.size() > 0) out.add("languages", langs);
        String tz = CloudJson.optStr(in, "tz");
        if (tz != null && !tz.isEmpty() && tz.length() < 64) out.addProperty("tz", tz);
        if (in.has("screen") && in.get("screen").isJsonObject()) {
            JsonObject scr = in.getAsJsonObject("screen");
            Long w = CloudJson.optNum(scr, "width");
            Long h = CloudJson.optNum(scr, "height");
            if (w != null && h != null && w >= 100 && w <= 8000 && h >= 100 && h <= 8000) {
                JsonObject screen = new JsonObject();
                screen.addProperty("width", w);
                screen.addProperty("height", h);
                out.add("screen", screen);
            }
        }
        if (in.has("dpr") && in.get("dpr").isJsonPrimitive() && in.getAsJsonPrimitive("dpr").isNumber()) {
            double dpr = in.get("dpr").getAsDouble();
            if (dpr >= 0.5 && dpr <= 5) out.addProperty("dpr", dpr);
        }
        return out;
    }
}
