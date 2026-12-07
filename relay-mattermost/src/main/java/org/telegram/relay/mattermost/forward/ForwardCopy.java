package org.telegram.relay.mattermost.forward;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forwards the server copies (iOS {@code ForwardRoute}, {@code RelayForwardCopy}, {@code RelayForwardMarker}; the
 * plugin's {@code POST /plugins/org.relaychat.browser/v2/forward}, plugin 0.16.1, docs/relay-forward-copy.md in the iOS
 * repo). Mattermost's own forward is a permalink, which nobody outside a DM, GM or private channel can open; the plugin
 * instead copies the forwarded post's files (new FileInfo rows over the same stored objects, nothing uploaded again)
 * and names its author, and the device posts a copy marked {@code props.relay_forward}, drawn as "Forwarded from".
 */
public final class ForwardCopy {
    private ForwardCopy() {
    }

    /** The feature {@code GET /v2/config} lists while the route is on. */
    public static final String FEATURE = "forward_copy";
    /** The route, relative to the plugin. */
    public static final String PATH = "v2/forward";
    public static final String MARKER_KEY = "relay_forward";

    /** How a forward with its sender's name goes out. */
    public enum Route {
        /** Mattermost's forward (the permalink): a public channel's post, or one forwarded within its own channel. */
        PERMALINK,
        /** The server's copy: a private channel's, DM's or GM's post into another chat, when the plugin offers it. */
        SERVER_COPY,
        /** A copy made by the device (downloaded and uploaded again): the plugin doesn't offer forward copies. */
        COPY
    }

    /** {@code sourceType}: Mattermost's channel type ({@code O}, {@code P}, {@code D}, {@code G}). */
    public static Route choose(String sourceType, String sourceChannelId, String targetChannelId, boolean serverCopyAvailable) {
        if ("O".equals(sourceType) || (sourceChannelId != null && sourceChannelId.equals(targetChannelId))) {
            return Route.PERMALINK;
        }
        return serverCopyAvailable ? Route.SERVER_COPY : Route.COPY;
    }

    /** Whether a {@code GET /v2/config} answer offers the route. */
    public static boolean isAvailable(String configBody) {
        JsonObject object = object(configBody);
        if (object == null || !object.has("features") || !object.get("features").isJsonArray()) {
            return false;
        }
        for (JsonElement f : object.getAsJsonArray("features")) {
            if (f.isJsonPrimitive() && FEATURE.equals(f.getAsString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * An answer that says the server has no such route (an older plugin's unknown route, the route turned off, the
     * plugin or plugins off): send the forward another way. A refusal of this forward is an answer, not this.
     */
    public static boolean isUnsupported(int status, String body) {
        if (status == 501) {
            return true;
        }
        if (status != 404 && status != 405) {
            return false;
        }
        JsonObject object = object(body);
        if (object == null) {
            return true;
        }
        String error = string(object, "error");
        return "not_found".equals(error) || "forward_disabled".equals(error) || (error == null && object.has("id"));
    }

    /** The request body: the post, the target and the files to copy (null: all of the post's; empty: none). */
    public static String requestBody(String postId, String targetChannelId, List<String> fileIds) {
        JsonObject body = new JsonObject();
        body.addProperty("post_id", postId);
        body.addProperty("target_channel_id", targetChannelId);
        if (fileIds != null) {
            JsonArray files = new JsonArray();
            for (String id : fileIds) {
                files.add(id);
            }
            body.add("file_ids", files);
        }
        return body.toString();
    }

    /** The route's answer. */
    public static final class Copy {
        public final String sourcePostId;
        /** Source file id → its copy's id. */
        public final Map<String, String> fileIdMap;
        /** {@code props.relay_forward} for the new post, as the server wrote it. */
        public final JsonObject marker;
        /** The source's message as written. */
        public final String message;
        /** Relay's media markers of the source, remapped to the copies. */
        public final JsonObject props;

        Copy(String sourcePostId, Map<String, String> fileIdMap, JsonObject marker, String message, JsonObject props) {
            this.sourcePostId = sourcePostId;
            this.fileIdMap = Collections.unmodifiableMap(fileIdMap);
            this.marker = marker;
            this.message = message;
            this.props = props;
        }

        /** The copies of {@code sourceFileIds}, in their order; null when one is missing. */
        public List<String> copiesOf(List<String> sourceFileIds) {
            List<String> out = new ArrayList<>();
            for (String id : sourceFileIds) {
                String copy = fileIdMap.get(id);
                if (copy == null) {
                    return null;
                }
                out.add(copy);
            }
            return out;
        }

        /** The new post's props: the media markers and {@code relay_forward}. */
        public JsonObject postProps() {
            JsonObject out = props != null ? props.deepCopy() : new JsonObject();
            out.add(MARKER_KEY, marker.deepCopy());
            return out;
        }
    }

    /** {@code retry_after} (seconds) of a 429 answer, or -1. */
    public static long retryAfter(String body) {
        JsonObject object = object(body);
        JsonElement e = object != null ? object.get("retry_after") : null;
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsLong() : -1;
    }

    /** The answer of a 200, or null when it isn't one. */
    public static Copy parseCopy(String body) {
        JsonObject object = object(body);
        if (object == null) {
            return null;
        }
        String source = string(object, "source_post_id");
        JsonElement marker = object.get(MARKER_KEY);
        if (source == null || marker == null || !marker.isJsonObject() || Marker.parse(marker) == null) {
            return null;
        }
        Map<String, String> map = new LinkedHashMap<>();
        JsonElement raw = object.get("file_id_map");
        if (raw != null && raw.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : raw.getAsJsonObject().entrySet()) {
                if (e.getValue().isJsonPrimitive()) {
                    map.put(e.getKey(), e.getValue().getAsString());
                }
            }
        }
        JsonElement props = object.get("props");
        String message = string(object, "message");
        return new Copy(source, map, marker.getAsJsonObject(), message != null ? message : "",
                props != null && props.isJsonObject() ? props.getAsJsonObject() : new JsonObject());
    }

    /** {@code props.relay_forward}: the original's author, channel, post and date. */
    public static final class Marker {
        public static final int MAX_NAME = 128;
        public final String fromUserId;
        public final String fromDisplayName;
        public final String fromUsername;
        /** Empty when the marker has none (or not an id). */
        public final String fromChannelId;
        public final String originalPostId;
        /** Milliseconds; 0 when the marker has none. */
        public final long originalCreateAt;
        /** The name is a webhook's or bot's override: show it, not the account that posted. */
        public final boolean fromOverride;

        Marker(String fromUserId, String fromDisplayName, String fromUsername, String fromChannelId, String originalPostId, long originalCreateAt, boolean fromOverride) {
            this.fromUserId = fromUserId;
            this.fromDisplayName = fromDisplayName;
            this.fromUsername = fromUsername;
            this.fromChannelId = fromChannelId;
            this.originalPostId = originalPostId;
            this.originalCreateAt = originalCreateAt;
            this.fromOverride = fromOverride;
        }

        /** The name to show when the author isn't a known user: the display name, else @username. */
        public String displayName() {
            if (!fromDisplayName.isEmpty()) {
                return fromDisplayName;
            }
            return fromUsername.isEmpty() ? "" : "@" + fromUsername;
        }

        /** The marker of a {@code props.relay_forward} value (an object, or its JSON as a string); null unless it names a user and a post. */
        public static Marker parse(JsonElement value) {
            if (value == null || value.isJsonNull()) {
                return null;
            }
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                value = element(value.getAsString());
            }
            if (value == null || !value.isJsonObject()) {
                return null;
            }
            JsonObject o = value.getAsJsonObject();
            String user = string(o, "from_user_id");
            String post = string(o, "original_post_id");
            if (!isId(user) || !isId(post)) {
                return null;
            }
            String channel = text(o, "from_channel_id");
            long createAt = 0;
            JsonElement at = o.get("original_create_at");
            if (at != null && at.isJsonPrimitive() && at.getAsJsonPrimitive().isNumber()) {
                double d = at.getAsDouble();
                if (d > 0 && d < 1e15) {
                    createAt = (long) d;
                }
            }
            String name = text(o, "from_display_name");
            JsonElement override = o.get("from_override");
            boolean isOverride = override != null && override.isJsonPrimitive() && override.getAsJsonPrimitive().isBoolean() && override.getAsBoolean() && !name.isEmpty();
            return new Marker(user, name, text(o, "from_username"), isId(channel) ? channel : "", post, createAt, isOverride);
        }

        private static String text(JsonObject o, String key) {
            String s = string(o, key);
            s = s != null ? s.trim() : "";
            return s.codePointCount(0, s.length()) > MAX_NAME ? s.substring(0, s.offsetByCodePoints(0, MAX_NAME)) : s;
        }
    }

    private static final Pattern CHANNEL_MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_.@-])@(?=(?:channel|all|here)(?![\\p{L}\\p{N}_-]))",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /**
     * The text of a forward with its channel-wide mentions ({@code @channel}, {@code @all}, {@code @here}) kept from
     * notifying the target: a word joiner (U+2060) after the {@code @}. A forward shows what someone wrote elsewhere; it
     * doesn't page a whole channel again.
     */
    public static String quietChannelMentions(String text) {
        if (text == null || text.indexOf('@') < 0) {
            return text;
        }
        Matcher m = CHANNEL_MENTION.matcher(text);
        return m.replaceAll("@⁠");
    }

    static boolean isId(String s) {
        if (s == null || s.length() != 26) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9')) {
                return false;
            }
        }
        return true;
    }

    private static JsonElement element(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            return JsonParser.parseString(body);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject object(String body) {
        JsonElement e = element(body);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }
}
