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

    /** Optional script in its own scope: access denied on one page must not lose the rest of the dump. */
    public static String attachToDump(String script) {
        return script == null ? "" : "try { d.deviceProfile = (() => {\n" + script + "\n})(); } catch (_) {}\n";
    }

    private static String text(JsonElement raw, int limit) {
        if (raw == null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) return null;
        String s = raw.getAsString();
        if (s.isEmpty() || s.length() > limit) return null;
        for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) return null;
        return s;
    }

    private static double number(JsonElement raw) {
        return raw != null && raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isNumber() ? raw.getAsDouble() : Double.NaN;
    }

    /** Chromium can round a fractional physical size up while the host rounds it down.
     * The cloud needs the page's actual CSS dimensions for the same responsive layout. */
    public static JsonObject viewport(JsonElement raw, int fallbackWidth, int fallbackHeight) {
        JsonObject viewport = new JsonObject();
        if (raw != null && raw.isJsonObject()) {
            double w = number(raw.getAsJsonObject().get("width"));
            double h = number(raw.getAsJsonObject().get("height"));
            if (w >= 100 && w <= 8000 && h >= 100 && h <= 8000) {
                viewport.addProperty("width", (int) w);
                viewport.addProperty("height", (int) h);
                return viewport;
            }
        }
        viewport.addProperty("width", fallbackWidth);
        viewport.addProperty("height", fallbackHeight);
        return viewport;
    }

    /** The script's answer as the wire's {@code deviceProfile}; null when it is not one (no User-Agent string). */
    public static JsonObject collect(JsonElement raw) {
        if (raw == null || !raw.isJsonObject()) return null;
        JsonObject in = raw.getAsJsonObject();
        String ua = text(in.get("ua"), 399);
        if (ua == null) return null;
        JsonObject out = new JsonObject();
        out.addProperty("ua", ua);
        JsonArray langs = new JsonArray();
        JsonArray src = CloudJson.arr(in, "languages");
        if (src != null) {
            for (JsonElement e : src) {
                if (langs.size() >= 4) break;
                String lang = text(e, 35);
                if (lang != null) langs.add(lang);
            }
        }
        if (langs.size() > 0) out.add("languages", langs);
        String tz = text(in.get("tz"), 63);
        if (tz != null) out.addProperty("tz", tz);
        if (in.has("screen") && in.get("screen").isJsonObject()) {
            JsonObject scr = in.getAsJsonObject("screen");
            double w = number(scr.get("width"));
            double h = number(scr.get("height"));
            if (w >= 100 && w <= 8000 && h >= 100 && h <= 8000) {
                JsonObject screen = new JsonObject();
                screen.addProperty("width", (int) w);
                screen.addProperty("height", (int) h);
                out.add("screen", screen);
            }
        }
        double dpr = number(in.get("dpr"));
        if (dpr >= 0.5 && dpr <= 5) out.addProperty("dpr", dpr);
        return out;
    }
}
