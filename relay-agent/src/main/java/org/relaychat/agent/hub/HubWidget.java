package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A Hub widget as the person's {@code GET v1/hub} lists it ({@code hubView} in {@code server/hub.go}; docs
 * relay-nav-activity-hub.md §5.2): {@code {id: "<bot>.<slug>", bot, bot_username?, bot_display_name?, channel_id,
 * slug, title, size, sizes, link, data, data_rev, html_rev, created_at, updated_at, template?, fields?, stale_after?,
 * expires_at?, relevance?, muted?, visual?, live?, checked_at?}}. The list never carries html. Immutable: {@link #withData},
 * {@link #withMuted} and {@link #withLive} make the copies an event or the device's live value needs. {@link #toJson}
 * writes the same shape, so a saved list parses like the server's.
 */
public final class HubWidget {
    /**
     * A live card's source (docs relay-hub-live.md §1, plugin 0.16.6 {@code hub_live}): an Apps widget of the same bot
     * that the phone runs offscreen, which calls {@code relay.widget.card(fields)}.
     */
    public static final class Live {
        public static final int DEFAULT_EVERY = 900;
        public final String app;
        public final String widget;
        /** Seconds between checks (300 … 86400; the server's default 900). */
        public final int every;

        public Live(String app, String widget, int every) {
            this.app = app;
            this.widget = widget;
            this.every = every;
        }

        /** {@code {app, widget, every?}}; null when it is not one (no app or widget). */
        static Live fromJson(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String app = Util.str(o, "app");
            String widget = Util.str(o, "widget");
            if (empty(app) || empty(widget)) return null;
            long every = Util.num(o, "every", DEFAULT_EVERY);
            return new Live(app, widget, (int) (every > 0 ? every : DEFAULT_EVERY));
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("app", app);
            o.addProperty("widget", widget);
            o.addProperty("every", every);
            return o;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Live)) return false;
            Live l = (Live) other;
            return app.equals(l.app) && widget.equals(l.widget) && every == l.every;
        }

        @Override
        public int hashCode() {
            return app.hashCode() * 31 + widget.hashCode() * 7 + every;
        }
    }

    public static final String SMALL = "s";
    public static final String WIDE = "m";

    public final String id;
    public final String bot;
    /** Null when the list did not name it. */
    public final String botUsername;
    /** Null when the list did not name it. */
    public final String botDisplayName;
    /** The bot's DM with the person ("" when absent). */
    public final String channelId;
    public final String slug;
    /** "" when absent. */
    public final String title;
    /** {@link #SMALL} (half width) or {@link #WIDE} (full width); {@link #SMALL} when absent or unknown. */
    public final String size;
    /** {@code stat}, {@code progress}, {@code list}, or null (a raw html widget). */
    public final String template;
    /** The sizes the bot allows; never empty, always contains {@link #size}. Unmodifiable. */
    public final List<String> sizes;
    public final HubLink link;
    /** The template's fields (an object), or null. Do not change it. */
    public final JsonObject fields;
    /** The widget's {@code publicData}; {@link JsonNull#INSTANCE} when none. Do not change it. */
    public final JsonElement data;
    public final int dataRev;
    public final int htmlRev;
    /** Seconds after {@link #updatedAt} the tile dims; 0: never. */
    public final int staleAfter;
    /** Wall ms the widget ends; 0: no end. */
    public final long expiresAt;
    public final long createdAt;
    public final long updatedAt;
    /** The bot's opaque relevance object, unchanged; null when none. */
    public final JsonElement relevance;
    /** The person muted the widget's bot (the list still carries the widget, flagged). */
    public final boolean muted;
    /**
     * The card's optional visual ({@code {icon}} or {@code {chart}}, plugin 0.16.4 {@code hub_visual}; {@link
     * HubCardVisual}), or null. Do not change it.
     */
    public final JsonObject visual;
    /** The card's live source, or null (a static card). */
    public final Live live;
    /**
     * Wall ms a device last confirmed the fields from the source (the server's {@code checked_at}, or this device's newer
     * local value applied by {@link HubStore}); 0: never.
     */
    public final long checkedAt;

    private HubWidget(String id, String bot, String botUsername, String botDisplayName, String channelId, String slug,
                      String title, String size, String template, List<String> sizes, HubLink link, JsonObject fields,
                      JsonElement data, int dataRev, int htmlRev, int staleAfter, long expiresAt, long createdAt,
                      long updatedAt, JsonElement relevance, boolean muted, JsonObject visual, Live live, long checkedAt) {
        this.id = id;
        this.bot = bot;
        this.botUsername = botUsername;
        this.botDisplayName = botDisplayName;
        this.channelId = channelId;
        this.slug = slug;
        this.title = title;
        this.size = size;
        this.template = template;
        this.sizes = sizes;
        this.link = link;
        this.fields = fields;
        this.data = data != null ? data : JsonNull.INSTANCE;
        this.dataRev = dataRev;
        this.htmlRev = htmlRev;
        this.staleAfter = staleAfter;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.relevance = relevance;
        this.muted = muted;
        this.visual = visual;
        this.live = live;
        this.checkedAt = checkedAt;
    }

    /** One widget of the list; null when it has no id, bot or slug. Values of the wrong type read as absent. */
    public static HubWidget fromJson(JsonObject o) {
        if (o == null) {
            return null;
        }
        String id = Util.str(o, "id");
        String bot = Util.str(o, "bot");
        String slug = Util.str(o, "slug");
        if (empty(id) || empty(bot) || empty(slug)) {
            return null;
        }
        String size = validSize(Util.str(o, "size")) ? Util.str(o, "size") : SMALL;
        List<String> sizes = new ArrayList<String>();
        JsonElement s = o.get("sizes");
        if (s != null && s.isJsonArray()) {
            for (JsonElement e : s.getAsJsonArray()) {
                if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && validSize(e.getAsString()) && !sizes.contains(e.getAsString())) {
                    sizes.add(e.getAsString());
                }
            }
        }
        if (!sizes.contains(size)) {
            sizes.add(0, size);
        }
        String template = Util.str(o, "template");
        if (empty(template)) {
            template = null;
        }
        JsonElement f = o.get("fields");
        JsonObject fields = f != null && f.isJsonObject() ? f.getAsJsonObject().deepCopy() : null;
        JsonElement d = o.get("data");
        JsonElement data = d != null ? d.deepCopy() : JsonNull.INSTANCE;
        JsonElement r = o.get("relevance");
        JsonElement relevance = r != null && !r.isJsonNull() ? r.deepCopy() : null;
        JsonElement vis = o.get("visual");
        JsonObject visual = vis != null && vis.isJsonObject() ? vis.getAsJsonObject().deepCopy() : null;
        String channel = Util.str(o, "channel_id");
        String title = Util.str(o, "title");
        return new HubWidget(id, bot, nonEmpty(Util.str(o, "bot_username")), nonEmpty(Util.str(o, "bot_display_name")),
                channel != null ? channel : "", slug, title != null ? title : "", size, template,
                Collections.unmodifiableList(sizes), HubLink.fromJson(o.get("link")), fields, data,
                (int) Util.num(o, "data_rev", 0), (int) Util.num(o, "html_rev", 0),
                (int) Math.max(0, Util.num(o, "stale_after", 0)), Math.max(0, Util.num(o, "expires_at", 0)),
                Util.num(o, "created_at", 0), Util.num(o, "updated_at", 0), relevance, Util.bool(o, "muted", false), visual,
                Live.fromJson(o.get("live")), Math.max(0, Util.num(o, "checked_at", 0)));
    }

    /** {@code {widgets: [...]}}'s array; entries that are not widgets are left out. */
    public static List<HubWidget> listFromJson(JsonElement e) {
        List<HubWidget> out = new ArrayList<HubWidget>();
        if (e != null && e.isJsonArray()) {
            for (JsonElement item : e.getAsJsonArray()) {
                HubWidget w = item.isJsonObject() ? fromJson(item.getAsJsonObject()) : null;
                if (w != null) out.add(w);
            }
        }
        return out;
    }

    /** The server's shape (round-trips through {@link #fromJson}). */
    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("bot", bot);
        if (botUsername != null) o.addProperty("bot_username", botUsername);
        if (botDisplayName != null) o.addProperty("bot_display_name", botDisplayName);
        o.addProperty("channel_id", channelId);
        o.addProperty("slug", slug);
        o.addProperty("title", title);
        o.addProperty("size", size);
        JsonArray s = new JsonArray();
        for (String size : sizes) s.add(size);
        o.add("sizes", s);
        o.add("link", link.toJson());
        o.add("data", data.deepCopy());
        o.addProperty("data_rev", dataRev);
        o.addProperty("html_rev", htmlRev);
        o.addProperty("created_at", createdAt);
        o.addProperty("updated_at", updatedAt);
        if (template != null) o.addProperty("template", template);
        if (fields != null) o.add("fields", fields.deepCopy());
        if (staleAfter > 0) o.addProperty("stale_after", staleAfter);
        if (expiresAt > 0) o.addProperty("expires_at", expiresAt);
        if (relevance != null) o.add("relevance", relevance.deepCopy());
        if (muted) o.addProperty("muted", true);
        if (visual != null) o.add("visual", visual.deepCopy());
        if (live != null) o.add("live", live.toJson());
        if (checkedAt > 0) o.addProperty("checked_at", checkedAt);
        return o;
    }

    /** The widget ended ({@code expires_at <= now}, as the server purges). */
    public boolean expired(long nowMs) {
        return expiresAt > 0 && expiresAt <= nowMs;
    }

    /**
     * When the card's value last changed or was confirmed: {@code max(updated_at, checked_at)} (relay-hub-live.md §1, §6),
     * so a card a phone keeps current never dims and relevance sees the live time.
     */
    public long dataUpdated() {
        return Math.max(updatedAt, checkedAt);
    }

    /** The tile dims: {@code stale_after} seconds passed since {@link #dataUpdated}. */
    public boolean stale(long nowMs) {
        return staleAfter > 0 && dataUpdated() + staleAfter * 1000L < nowMs;
    }

    /**
     * A copy with new data (an event's inline {@code data}): {@code data} null is {@link JsonNull}; {@code fields} null
     * keeps the current fields.
     */
    public HubWidget withData(JsonElement data, JsonObject fields, int dataRev, int htmlRev, long updatedAt) {
        return new HubWidget(id, bot, botUsername, botDisplayName, channelId, slug, title, size, template, sizes, link,
                fields != null ? fields.deepCopy() : this.fields, data != null ? data.deepCopy() : JsonNull.INSTANCE,
                dataRev, htmlRev, staleAfter, expiresAt, createdAt, updatedAt, relevance, muted, visual, live, checkedAt);
    }

    /**
     * A copy with a device-confirmed value (relay-hub-live.md §1): {@code fields} (null keeps them) and their {@code data}
     * mirror, and {@code checkedAt}. {@code dataRev} is never touched (code keyed by it adds {@link #checkedAt}).
     */
    public HubWidget withLive(JsonObject fields, long checkedAt) {
        JsonObject f = fields != null ? fields.deepCopy() : this.fields;
        JsonElement d = fields != null ? fields.deepCopy() : data;
        return new HubWidget(id, bot, botUsername, botDisplayName, channelId, slug, title, size, template, sizes, link,
                f, d, dataRev, htmlRev, staleAfter, expiresAt, createdAt, updatedAt, relevance, muted, visual, live, checkedAt);
    }

    public HubWidget withMuted(boolean muted) {
        if (muted == this.muted) {
            return this;
        }
        return new HubWidget(id, bot, botUsername, botDisplayName, channelId, slug, title, size, template, sizes, link,
                fields, data, dataRev, htmlRev, staleAfter, expiresAt, createdAt, updatedAt, relevance, muted, visual, live, checkedAt);
    }

    /** The bot allows the tile at this size ({@link #sizes} has it). */
    public boolean allowsSize(String size) {
        return size != null && sizes.contains(size);
    }

    /** The person can choose between Small and Wide (Size ▸ in the tile's menu). */
    public boolean resizable() {
        return sizes.contains(SMALL) && sizes.contains(WIDE);
    }

    /** The bot's display name, else its username, else "Bot". */
    public String botName() {
        if (botDisplayName != null && !botDisplayName.isEmpty()) {
            return botDisplayName;
        }
        if (botUsername != null && !botUsername.isEmpty()) {
            return botUsername;
        }
        return "Bot";
    }

    @Override
    public String toString() {
        return Util.toJson(toJson());
    }

    static boolean validSize(String s) {
        return SMALL.equals(s) || WIDE.equals(s);
    }

    private static boolean empty(String s) {
        return s == null || s.isEmpty();
    }

    private static String nonEmpty(String s) {
        return empty(s) ? null : s;
    }
}
