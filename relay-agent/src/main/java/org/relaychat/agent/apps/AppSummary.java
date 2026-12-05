package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * An app as the plugin lists it ({@code GET /v1/apps}, {@code appView} in {@code apps.go}): what the Apps tab shows and
 * the head the device keeps cached (iOS {@code RelayAppSummary}). Immutable; {@link #withHead} and {@link #withData}
 * make the changed copies sync needs. {@link #toJson} writes the plugin's own snake_case shape, so the cached list
 * parses like the server's.
 */
public final class AppSummary {
    /** One version as the list names it (iOS {@code RelayAppVersionInfo}). */
    public static final class VersionInfo {
        public final String id;
        public final long createdAt;
        public final int size;
        public final int files;
        public final String message;
        /** The version a rollback copied. */
        public final String from;
        /** The widgets its relay.json declares, as the plugin summarised them (the device reads relay.json itself). */
        public final JsonArray widgets;

        VersionInfo(JsonObject o) {
            id = Util.str(o, "id");
            createdAt = Util.num(o, "created_at", 0);
            size = (int) Util.num(o, "size", 0);
            files = (int) Util.num(o, "files", 0);
            message = Util.str(o, "message");
            from = Util.str(o, "from");
            JsonElement w = o.get("widgets");
            widgets = w != null && w.isJsonArray() ? w.getAsJsonArray() : null;
        }
    }

    public final String id;
    public final String name;
    public final String icon;
    public final String color;
    public final String botUserId;
    public final String botUsername;
    public final String botDisplayName;
    public final String channelId;
    /** Empty before the bot's first push. */
    public final String head;
    public final List<VersionInfo> versions;
    public final long createdAt;
    public final long updatedAt;
    public final String dataEtag;
    public final long dataUpdatedAt;
    /**
     * The bot's app record's {@code show_icon} (set with {@code PATCH /v1/apps/{id}}, no republish; docs/relay/
     * AGENT-BROWSER.md §21): false hides the app's icon, true shows it whatever its relay.json says; null (absent, or
     * not a JSON bool) leaves it to relay.json. The person's own choice on this device comes before it.
     */
    public final Boolean showIcon;
    /**
     * The bot's app record's {@code open_mode} ({@code PATCH /v1/apps/{id} {open_mode}}, plugin 0.12.0; docs
     * relay-apps-layout.md): {@code expand} or {@code fullscreen}; null (absent, or another value): the manifest's.
     */
    public final String openMode;
    private final JsonObject raw;

    private AppSummary(JsonObject o) {
        raw = o;
        id = Util.str(o, "id");
        name = orEmpty(Util.str(o, "name"));
        icon = Util.str(o, "icon");
        color = Util.str(o, "color");
        botUserId = orEmpty(Util.str(o, "bot_user_id"));
        botUsername = Util.str(o, "bot_username");
        botDisplayName = Util.str(o, "bot_display_name");
        channelId = orEmpty(Util.str(o, "channel_id"));
        head = orEmpty(Util.str(o, "head"));
        List<VersionInfo> list = new ArrayList<VersionInfo>();
        JsonElement v = o.get("versions");
        if (v != null && v.isJsonArray()) {
            for (JsonElement e : v.getAsJsonArray()) {
                if (e.isJsonObject() && Util.str(e.getAsJsonObject(), "id") != null) list.add(new VersionInfo(e.getAsJsonObject()));
            }
        }
        versions = Collections.unmodifiableList(list);
        createdAt = Util.num(o, "created_at", 0);
        updatedAt = Util.num(o, "updated_at", 0);
        dataEtag = Util.str(o, "data_etag");
        dataUpdatedAt = Util.num(o, "data_updated_at", 0);
        showIcon = AppManifest.jsonBool(o.get("show_icon"));
        openMode = AppManifest.openMode(Util.str(o, "open_mode"));
    }

    /** One app object; null when it has no valid id. */
    public static AppSummary fromJson(JsonObject o) {
        if (o == null || !AppCache.validAppId(Util.str(o, "id"))) {
            return null;
        }
        return new AppSummary(o.deepCopy());
    }

    /** {@code {apps: [...]}} as {@code GET /v1/apps} answers; null when the body is not that. */
    public static List<AppSummary> decodeList(byte[] body) {
        JsonObject o = Util.parseObject(body);
        if (o == null || o.get("apps") == null || !o.get("apps").isJsonArray()) {
            return null;
        }
        return fromArray(o.getAsJsonArray("apps"));
    }

    /** The list and the bots' layouts of the tab that come with it (plugin 0.12.0; none before, or when no bot set one). */
    public static final class Listed {
        public final List<AppSummary> apps;
        public final List<BotLayout> layouts;

        Listed(List<AppSummary> apps, List<BotLayout> layouts) {
            this.apps = apps;
            this.layouts = layouts;
        }
    }

    /** {@code {apps: [...], layouts?: [...]}}; null when the body has no apps list. Layouts this build cannot read are left out. */
    public static Listed decodeListAndLayouts(byte[] body) {
        JsonObject o = Util.parseObject(body);
        if (o == null || o.get("apps") == null || !o.get("apps").isJsonArray()) {
            return null;
        }
        return new Listed(fromArray(o.getAsJsonArray("apps")), BotLayout.listFromJson(o.get("layouts")));
    }

    public static List<AppSummary> fromArray(JsonArray a) {
        List<AppSummary> out = new ArrayList<AppSummary>();
        for (JsonElement e : a) {
            AppSummary s = e.isJsonObject() ? fromJson(e.getAsJsonObject()) : null;
            if (s != null) out.add(s);
        }
        return out;
    }

    public JsonObject toJson() {
        return raw.deepCopy();
    }

    /** The bot's display name, else its username, else "Bot". */
    public String botName() {
        if (botDisplayName != null && !botDisplayName.isEmpty()) {
            return botDisplayName;
        }
        return botUsername != null ? botUsername : "Bot";
    }

    /** The head, or null before the first push. */
    public String headVersion() {
        return head.isEmpty() ? null : head;
    }

    public AppSummary withHead(String version) {
        JsonObject o = raw.deepCopy();
        o.addProperty("head", version);
        return new AppSummary(o);
    }

    public AppSummary withData(String etag, long updatedAtMs) {
        JsonObject o = raw.deepCopy();
        o.addProperty("data_etag", etag);
        o.addProperty("data_updated_at", updatedAtMs);
        return new AppSummary(o);
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }

    /** How long ago, short (iOS {@code relayAppAge}): "now" under 45 s, "5m", "3h", "2d". */
    public static String age(long sinceMs, long nowMs) {
        double seconds = Math.max(0, (nowMs - sinceMs) / 1000.0);
        if (seconds < 45) {
            return "now";
        } else if (seconds < 3600) {
            return Math.max(1, Math.round(seconds / 60.0)) + "m";
        } else if (seconds < 86400) {
            return ((int) (seconds / 3600.0)) + "h";
        }
        return ((int) (seconds / 86400.0)) + "d";
    }
}
