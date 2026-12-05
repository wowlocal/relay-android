package org.relaychat.agent.wire;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the client answers ({@code POST /v2/commands/{id}/result}); the bot's tool reads it as is (iOS
 * {@code AgentBrowserResult}).
 */
public final class AgentResult {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public boolean ok;
    public String outcome;
    public String error;
    public String url;
    public String title;
    /** The page as the agent reads it ({@code PageSnapshot.modelDescription}). */
    public String observation;
    public List<String> blockers = new ArrayList<String>();
    public byte[] imageJpeg;
    /** The picture's type when it is not a JPEG (an offscreen snapshot's PNG). */
    public String imageMime;
    public String note;
    /** One action's own fields (phase, handover_id, taken_over, …), merged into the JSON. */
    public JsonObject extra = new JsonObject();

    public AgentResult(boolean ok, String outcome, String error) {
        this.ok = ok;
        this.outcome = outcome;
        this.error = error;
    }

    public static AgentResult ok(String outcome) {
        return new AgentResult(true, outcome, null);
    }

    public static AgentResult failure(String code, String detail) {
        return new AgentResult(false, detail, code);
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", ok);
        o.addProperty("outcome", outcome != null ? outcome : "");
        if (error != null) o.addProperty("error", error);
        if (url != null) o.addProperty("url", url);
        if (title != null) o.addProperty("title", title);
        if (observation != null) o.addProperty("observation", observation);
        if (!blockers.isEmpty()) {
            JsonArray a = new JsonArray();
            for (String b : blockers) a.add(b);
            o.add("blockers", a);
        }
        if (imageJpeg != null) {
            o.addProperty("image_base64", Base64.encode(imageJpeg));
            o.addProperty("image_mime", imageMime != null ? imageMime : "image/jpeg");
        }
        if (note != null) o.addProperty("note", note);
        for (Map.Entry<String, JsonElement> e : extra.entrySet()) {
            if (!o.has(e.getKey())) {
                o.add(e.getKey(), e.getValue());
            }
        }
        return o;
    }

    /** Serialized once per delivery: a retry re-posts the same bytes (the plugin compares them). */
    public byte[] toBytes() {
        return GSON.toJson(toJson()).getBytes(StandardCharsets.UTF_8);
    }

    public String extraString(String key) {
        JsonElement e = extra.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    /** Standard base64 without java.util.Base64 (API 26) or android.util.Base64 (not on the JVM). */
    static final class Base64 {
        private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

        static String encode(byte[] data) {
            StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
            int i = 0;
            for (; i + 2 < data.length; i += 3) {
                int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
                out.append(ALPHABET[(n >> 18) & 63]).append(ALPHABET[(n >> 12) & 63]).append(ALPHABET[(n >> 6) & 63]).append(ALPHABET[n & 63]);
            }
            int rest = data.length - i;
            if (rest == 1) {
                int n = (data[i] & 0xff) << 16;
                out.append(ALPHABET[(n >> 18) & 63]).append(ALPHABET[(n >> 12) & 63]).append("==");
            } else if (rest == 2) {
                int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
                out.append(ALPHABET[(n >> 18) & 63]).append(ALPHABET[(n >> 12) & 63]).append(ALPHABET[(n >> 6) & 63]).append('=');
            }
            return out.toString();
        }
    }
}
