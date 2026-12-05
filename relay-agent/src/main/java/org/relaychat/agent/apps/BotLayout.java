package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One bot's layout of the person's Apps tab, as the plugin keeps it ({@code GET /v1/apps} → {@code layouts}, plugin
 * 0.12.0; iOS {@code RelayAppsBotLayout}; docs relay-apps-layout.md): a revision ({@code rev}, counting up per bot) with
 * the bot's tiles shown in order and its other tiles hidden. A device applies each revision once
 * ({@link LayoutState#apply}), as if the person had arranged the tab that way; the person's changes after it stay until
 * the bot's next revision. Immutable.
 */
public final class BotLayout {
    /** {@code {"tile": "browser" | "app" | "widget", "app"?, "widget"?, "size"?}}. */
    public static final class Tile {
        public final String tile;
        public final String app;
        public final String widget;
        public final String size;

        public Tile(String tile, String app, String widget, String size) {
            this.tile = tile;
            this.app = app;
            this.widget = widget;
            this.size = size;
        }

        public static Tile browser() {
            return new Tile("browser", null, null, null);
        }

        public static Tile app(String app) {
            return new Tile("app", app, null, null);
        }

        public static Tile widget(String app, String widget, String size) {
            return new Tile("widget", app, widget, size);
        }

        /** Null when it is not an object with a string {@code tile}. */
        static Tile fromJson(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String tile = Util.str(o, "tile");
            if (tile == null) return null;
            return new Tile(tile, Util.str(o, "app"), Util.str(o, "widget"), Util.str(o, "size"));
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("tile", tile);
            if (app != null) o.addProperty("app", app);
            if (widget != null) o.addProperty("widget", widget);
            if (size != null) o.addProperty("size", size);
            return o;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Tile)) return false;
            Tile t = (Tile) other;
            return eq(tile, t.tile) && eq(app, t.app) && eq(widget, t.widget) && eq(size, t.size);
        }

        @Override
        public int hashCode() {
            return Util.toJson(toJson()).hashCode();
        }

        @Override
        public String toString() {
            return Util.toJson(toJson());
        }
    }

    public final int rev;
    public final String bot;
    /** Wall ms (as the plugin stamps it); 0 when absent. Revisions apply oldest first. */
    public final long setAt;
    /** Its tiles shown, in order. */
    public final List<Tile> tiles;
    /** Its other tiles, hidden. */
    public final List<Tile> hidden;
    /** Its apps when it was set (a revision waits until each of them on this device has its head read). */
    public final List<String> apps;

    public BotLayout(int rev, String bot, long setAt, List<Tile> tiles, List<Tile> hidden, List<String> apps) {
        this.rev = rev;
        this.bot = bot;
        this.setAt = setAt;
        this.tiles = Collections.unmodifiableList(new ArrayList<Tile>(tiles));
        this.hidden = Collections.unmodifiableList(new ArrayList<Tile>(hidden));
        this.apps = Collections.unmodifiableList(new ArrayList<String>(apps));
    }

    /** One layout of the list; null when it is not one this build can read (no numeric rev, no bot, no tiles list). */
    public static BotLayout fromJson(JsonElement e) {
        if (e == null || !e.isJsonObject()) return null;
        JsonObject o = e.getAsJsonObject();
        JsonElement rev = o.get("rev");
        String bot = Util.str(o, "bot");
        if (rev == null || !rev.isJsonPrimitive() || !rev.getAsJsonPrimitive().isNumber() || bot == null) return null;
        List<Tile> tiles = tiles(o.get("tiles"));
        if (tiles == null) return null;
        List<Tile> hidden = tiles(o.get("hidden"));
        List<String> apps = new ArrayList<String>();
        JsonElement a = o.get("apps");
        if (a != null && a.isJsonArray()) {
            for (JsonElement v : a.getAsJsonArray()) {
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) apps.add(v.getAsString());
            }
        }
        return new BotLayout(rev.getAsInt(), bot, Util.num(o, "set_at", 0), tiles, hidden != null ? hidden : new ArrayList<Tile>(), apps);
    }

    /** {@code layouts} of the list: the ones this build can read (none from an older plugin). */
    public static List<BotLayout> listFromJson(JsonElement e) {
        List<BotLayout> out = new ArrayList<BotLayout>();
        if (e == null || !e.isJsonArray()) return out;
        for (JsonElement item : e.getAsJsonArray()) {
            BotLayout l = fromJson(item);
            if (l != null) out.add(l);
        }
        return out;
    }

    private static List<Tile> tiles(JsonElement e) {
        if (e == null || e.isJsonNull()) return new ArrayList<Tile>();
        if (!e.isJsonArray()) return null;
        List<Tile> out = new ArrayList<Tile>();
        for (JsonElement item : e.getAsJsonArray()) {
            Tile t = Tile.fromJson(item);
            if (t != null) out.add(t);
        }
        return out;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("rev", rev);
        o.addProperty("bot", bot);
        o.addProperty("set_at", setAt);
        JsonArray t = new JsonArray();
        for (Tile tile : tiles) t.add(tile.toJson());
        o.add("tiles", t);
        JsonArray h = new JsonArray();
        for (Tile tile : hidden) h.add(tile.toJson());
        o.add("hidden", h);
        JsonArray a = new JsonArray();
        for (String app : apps) a.add(app);
        o.add("apps", a);
        return o;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
