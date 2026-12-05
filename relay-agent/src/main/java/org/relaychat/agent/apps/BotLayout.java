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
    /**
     * The devices it is for (plugin 0.12.1, "A screen per device"): {@code all} (also "" and absent), {@code phone},
     * {@code tablet} or {@code device:<id>}.
     */
    public final String target;
    /** {@code {app: expand|fullscreen}}: the open modes on the devices it applies to (empty: none). */
    public final java.util.Map<String, String> openModes;
    /** {@code widgets_first}: widgets first, then icons (null: absent, unchanged). */
    public final Boolean widgetsFirst;
    /** The plugin made it (a new tablet's screen), not the bot. */
    public final boolean generated;
    /**
     * An open-modes-only revision: a device that applied its {@link #baseRev} (or later) keeps its arrangement and takes
     * only {@code open_modes} and {@code widgets_first}; one below it applies the tiles it carries (the replaced
     * revision's).
     */
    public final boolean tilesKept;
    /** For {@code tiles_kept}: the rev of the revision whose tiles it carries (0: absent). */
    public final int baseRev;

    public static final String ALL = "all", PHONE = "phone", TABLET = "tablet", DEVICE = "device:";

    public BotLayout(int rev, String bot, long setAt, List<Tile> tiles, List<Tile> hidden, List<String> apps) {
        this(rev, bot, setAt, tiles, hidden, apps, ALL, null, null, false, false, 0);
    }

    public BotLayout(int rev, String bot, long setAt, List<Tile> tiles, List<Tile> hidden, List<String> apps, String target,
                     java.util.Map<String, String> openModes, Boolean widgetsFirst, boolean generated, boolean tilesKept) {
        this(rev, bot, setAt, tiles, hidden, apps, target, openModes, widgetsFirst, generated, tilesKept, 0);
    }

    public BotLayout(int rev, String bot, long setAt, List<Tile> tiles, List<Tile> hidden, List<String> apps, String target,
                     java.util.Map<String, String> openModes, Boolean widgetsFirst, boolean generated, boolean tilesKept, int baseRev) {
        this.baseRev = baseRev;
        this.rev = rev;
        this.bot = bot;
        this.setAt = setAt;
        this.tiles = Collections.unmodifiableList(new ArrayList<Tile>(tiles));
        this.hidden = Collections.unmodifiableList(new ArrayList<Tile>(hidden));
        this.apps = Collections.unmodifiableList(new ArrayList<String>(apps));
        this.target = target == null || target.isEmpty() ? ALL : target;
        java.util.TreeMap<String, String> modes = new java.util.TreeMap<String, String>();
        if (openModes != null) {
            for (java.util.Map.Entry<String, String> e : openModes.entrySet()) {
                String m = AppManifest.openMode(e.getValue());
                if (m != null) modes.put(e.getKey(), m);
            }
        }
        this.openModes = Collections.unmodifiableMap(modes);
        this.widgetsFirst = widgetsFirst;
        this.generated = generated;
        this.tilesKept = tilesKept;
    }

    /**
     * How specifically it applies to a device ({@code deviceId}, {@code form}: phone or tablet): 3 for its own
     * {@code device:<id>}, 2 for its form, 1 for all; 0: not for this device (another device, the other form, a target
     * this build does not know).
     */
    public int specificity(String deviceId, String form) {
        if (ALL.equals(target)) return 1;
        if (target.startsWith(DEVICE)) return deviceId != null && target.equals(DEVICE + deviceId) ? 3 : 0;
        if (PHONE.equals(target) || TABLET.equals(target)) return target.equals(form) ? 2 : 0;
        return 0;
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
        java.util.Map<String, String> modes = new java.util.TreeMap<String, String>();
        JsonElement m = o.get("open_modes");
        if (m != null && m.isJsonObject()) {
            for (java.util.Map.Entry<String, JsonElement> me : m.getAsJsonObject().entrySet()) {
                String mode = me.getValue().isJsonPrimitive() && me.getValue().getAsJsonPrimitive().isString() ? AppManifest.openMode(me.getValue().getAsString()) : null;
                if (mode != null) modes.put(me.getKey(), mode);
            }
        }
        return new BotLayout(rev.getAsInt(), bot, Util.num(o, "set_at", 0), tiles, hidden != null ? hidden : new ArrayList<Tile>(), apps,
                Util.str(o, "target"), modes, AppManifest.jsonBool(o.get("widgets_first")), Util.bool(o, "generated", false), Util.bool(o, "tiles_kept", false),
                (int) Util.num(o, "base_rev", 0));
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
        o.addProperty("target", target);
        if (!openModes.isEmpty()) {
            JsonObject m = new JsonObject();
            for (java.util.Map.Entry<String, String> e : openModes.entrySet()) m.addProperty(e.getKey(), e.getValue());
            o.add("open_modes", m);
        }
        if (widgetsFirst != null) o.addProperty("widgets_first", widgetsFirst);
        if (generated) o.addProperty("generated", true);
        if (tilesKept) o.addProperty("tiles_kept", true);
        if (baseRev > 0) o.addProperty("base_rev", baseRev);
        return o;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
