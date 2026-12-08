package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * {@code relay.json} at the top of an app's folder: its widgets (docs/relay-agent-browser.md, "Widgets"; iOS
 * {@code RelayAppManifest}). The plugin validates it on push ({@code widgets.go} {@code parseManifest}, 400
 * {@code bad_manifest} on the first problem); the device skips what it cannot use instead of failing, so an old or
 * hand-made version still opens. Every manifest the plugin accepts parses here to the same widgets (the plugin trims
 * white space in entry, sizes, default and open; iOS did not, so a few plugin-accepted manifests lost a widget there).
 *
 * <p>A widget-only app (docs/relay/AGENT-BROWSER.md §20, "Widget-only apps") says {@code "page": false}: it has no page
 * (its versions need no {@code index.html}), no icon on the Apps tab (unless none of its widgets is there), and its
 * widgets open nothing. One widget of an app with a page may say {@code "opens": false} instead: a tap on it opens
 * nothing, the app's icon still opens the app. A non-bool {@code page} or {@code opens} is a problem and counts as true.
 *
 * <p>{@code "show_icon": false} (docs/relay/AGENT-BROWSER.md §21, "Hidden app icons") keeps the app's page but leaves its
 * icon off the Apps tab while one of its widgets is there (a tap on a widget still opens the app). The bot's app record
 * ({@link AppSummary#showIcon}) and the person's choice ({@link LayoutState#iconChoice}) come before it. A non-bool
 * {@code show_icon} is a problem and counts as true; {@code false} with no widgets is a problem too (the icon then shows
 * anyway: an app's icon is on the tab whenever none of its widgets is).
 */
public final class AppManifest {
    public static final String FILE_NAME = "relay.json";
    public static final int MAX_WIDGETS = 4;
    /**
     * Bumped when {@link #parse} reads more: the layout file's manifests read with an older parser are read again
     * ({@link LayoutState.AppWidgets#parser}; absent in older files = 0), so a head cached before keeps no stale spec.
     * 1: {@code page}, {@code opens}. 2: {@code show_icon}. 3: {@code open_mode}, {@code card_height}. (iOS counts its own.)
     */
    public static final int PARSER_REVISION = 3;
    /** {@code "open_mode"}: a tap expands the tile in place into a card over the Apps tab (docs relay-apps-layout.md). */
    public static final String OPEN_EXPAND = "expand";
    /** {@code "open_mode"}: a tap opens the app full screen (the morph). */
    public static final String OPEN_FULLSCREEN = "fullscreen";
    public static final double CARD_HEIGHT_MIN = 240;
    public static final double CARD_HEIGHT_MAX = 900;
    /** {@code "background"} capabilities the device knows (docs relay-background-tabs.md §2); others are ignored. */
    public static final String BACKGROUND_AUDIO = "audio";
    public static final String BACKGROUND_KEEPALIVE = "keepalive";
    public static final List<String> BACKGROUND_KNOWN = Collections.unmodifiableList(java.util.Arrays.asList(BACKGROUND_AUDIO, BACKGROUND_KEEPALIVE));

    /** The value itself when it is one of the two open modes, else null. */
    public static String openMode(String value) {
        return OPEN_EXPAND.equals(value) || OPEN_FULLSCREEN.equals(value) ? value : null;
    }
    public static final AppManifest EMPTY = new AppManifest(Collections.<Widget>emptyList());

    /** A widget's size on the 4-column grid: S 2×2 cells, M 4×2, L 4×4 (as on the iOS home screen). */
    public enum Size {
        S("s", "Small", 2, 2), M("m", "Medium", 4, 2), L("l", "Large", 4, 4);

        public final String wire;
        public final String title;
        public final int columns;
        public final int rows;

        Size(String wire, String title, int columns, int rows) {
            this.wire = wire;
            this.title = title;
            this.columns = columns;
            this.rows = rows;
        }

        public static Size of(String wire) {
            if (wire == null) return null;
            String w = wire.toLowerCase(Locale.ROOT);
            for (Size s : values()) {
                if (s.wire.equals(w)) return s;
            }
            return null;
        }
    }

    /** One widget: a page of the app (its own HTML entry, the app's origin and storage) shown on the Apps tab. */
    public static final class Widget {
        public final String id;
        public final String name;
        /** The HTML file in the app's folder that renders it. */
        public final String entry;
        /** Small to large. */
        public final List<Size> sizes;
        public final Size defaultSize;
        /** The app route a tap opens ("/" by default). */
        public final String open;
        /** Taps go to the widget's page; other taps still open the app. */
        public final boolean interactive;
        /**
         * A tap (on the tile, outside an interactive widget's controls, {@code relay.widget.open}, a link to another page
         * of the app) opens the app at {@link #open}. False for {@code "opens": false} and for every widget of a
         * widget-only app ({@code "page": false}): the one flag every tap path checks.
         */
        public final boolean opens;

        public Widget(String id, String name, String entry, List<Size> sizes, Size defaultSize, String open, boolean interactive) {
            this(id, name, entry, sizes, defaultSize, open, interactive, true);
        }

        public Widget(String id, String name, String entry, List<Size> sizes, Size defaultSize, String open, boolean interactive, boolean opens) {
            this.opens = opens;
            this.id = id;
            this.name = name;
            this.entry = entry;
            this.sizes = Collections.unmodifiableList(new ArrayList<Size>(sizes));
            this.defaultSize = defaultSize;
            this.open = open;
            this.interactive = interactive;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("name", name);
            o.addProperty("entry", entry);
            JsonArray s = new JsonArray();
            for (Size size : sizes) s.add(size.wire);
            o.add("sizes", s);
            o.addProperty("default", defaultSize.wire);
            o.addProperty("open", open);
            o.addProperty("interactive", interactive);
            if (!opens) o.addProperty("opens", false); // absent = true: older layout files decode as before
            return o;
        }

        /** The form {@link #toJson} writes (the layout file); null when it is not one. */
        public static Widget fromJson(JsonObject o) {
            String id = Util.str(o, "id");
            String entry = Util.str(o, "entry");
            Size def = Size.of(Util.str(o, "default"));
            JsonElement s = o.get("sizes");
            if (id == null || entry == null || def == null || s == null || !s.isJsonArray()) {
                return null;
            }
            List<Size> sizes = new ArrayList<Size>();
            for (JsonElement e : s.getAsJsonArray()) {
                Size size = e.isJsonPrimitive() ? Size.of(e.getAsString()) : null;
                if (size != null && !sizes.contains(size)) sizes.add(size);
            }
            Collections.sort(sizes);
            String name = Util.str(o, "name");
            String open = Util.str(o, "open");
            return new Widget(id, name != null ? name : id, entry, sizes, def, open != null ? open : "/", Util.bool(o, "interactive", false),
                    Util.bool(o, "opens", true));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Widget && Util.toJson(toJson()).equals(Util.toJson(((Widget) other).toJson()));
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    /** The manifest and what was wrong with it (each problem as iOS words it). */
    public static final class Parsed {
        public final AppManifest manifest;
        public final List<String> problems;

        Parsed(AppManifest manifest, List<String> problems) {
            this.manifest = manifest;
            this.problems = Collections.unmodifiableList(problems);
        }
    }

    public final List<Widget> widgets;
    /** False: a widget-only app ({@code "page": false}), with no page to open. */
    public final boolean page;
    /** {@code "show_icon"} (default true). False: no icon tile while one of the app's widgets is on the tab. */
    public final boolean showIcon;
    /**
     * {@code "open_mode"}: {@link #OPEN_EXPAND} or {@link #OPEN_FULLSCREEN}; null: by the tile (a widget expands, an icon
     * opens full screen). An explicit {@code "expand"} is kept: it makes the icon expand too.
     */
    public final String openMode;
    /** {@code "card_height"}: the expanded card's height in dp (240…900); null: the default (72% of the space). */
    public final Double cardHeight;
    /**
     * {@code "background"} (docs relay-background-tabs.md §2): the background-tab capabilities the app declares, among
     * {@link #BACKGROUND_KNOWN} in that order ({@code "background_audio": true} counts as {@code audio}); empty: none.
     */
    public final List<String> background;

    public AppManifest(List<Widget> widgets) {
        this(widgets, true);
    }

    public AppManifest(List<Widget> widgets, boolean page) {
        this(widgets, page, true);
    }

    public AppManifest(List<Widget> widgets, boolean page, boolean showIcon) {
        this(widgets, page, showIcon, null, null);
    }

    public AppManifest(List<Widget> widgets, boolean page, boolean showIcon, String openMode, Double cardHeight) {
        this(widgets, page, showIcon, openMode, cardHeight, null);
    }

    public AppManifest(List<Widget> widgets, boolean page, boolean showIcon, String openMode, Double cardHeight, List<String> background) {
        List<String> caps = new ArrayList<String>();
        for (String known : BACKGROUND_KNOWN) if (background != null && background.contains(known)) caps.add(known);
        this.background = Collections.unmodifiableList(caps);
        this.widgets = Collections.unmodifiableList(new ArrayList<Widget>(widgets));
        this.page = page;
        this.showIcon = showIcon;
        this.openMode = openMode(openMode);
        this.cardHeight = cardHeight;
    }

    public Widget widget(String id) {
        for (Widget w : widgets) {
            if (w.id.equals(id)) return w;
        }
        return null;
    }

    static boolean validId(String id) {
        if (id == null || id.isEmpty() || id.length() > 30) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-')) return false;
        }
        return true;
    }

    /** {@code files}: the version's paths, so an entry that is not there is skipped (null: not checked). */
    public static Parsed parse(byte[] data, Collection<String> files) {
        List<String> problems = new ArrayList<String>();
        JsonElement root;
        try {
            root = JsonParser.parseString(Util.string(data));
        } catch (RuntimeException e) {
            root = null;
        }
        if (root == null || !root.isJsonObject()) {
            problems.add("relay.json is not a JSON object");
            return new Parsed(EMPTY, problems);
        }
        // page: a JSON boolean; anything else keeps the page (the plugin refuses it; the device skips it).
        boolean page = true;
        JsonElement rawPage = root.getAsJsonObject().get("page");
        if (rawPage != null) {
            Boolean flag = jsonBool(rawPage);
            if (flag != null) {
                page = flag;
            } else {
                problems.add("page must be true or false");
            }
        }
        // show_icon: a JSON boolean; anything else shows the icon (a problem, as page).
        boolean showIcon = true;
        JsonElement rawShowIcon = root.getAsJsonObject().get("show_icon");
        if (rawShowIcon != null) {
            Boolean flag = jsonBool(rawShowIcon);
            if (flag != null) {
                showIcon = flag;
            } else {
                problems.add("show_icon must be true or false");
            }
        }
        // open_mode (docs relay-apps-layout.md): "expand" or "fullscreen"; anything else: by the tile (a problem).
        String openMode = null;
        JsonElement rawOpenMode = root.getAsJsonObject().get("open_mode");
        if (rawOpenMode != null) {
            openMode = rawOpenMode.isJsonPrimitive() && rawOpenMode.getAsJsonPrimitive().isString() ? openMode(rawOpenMode.getAsString()) : null;
            if (openMode == null) problems.add("open_mode must be \"expand\" or \"fullscreen\"");
        }
        // card_height: a number of dp from 240 to 900; anything else: the default card (a problem).
        Double cardHeight = null;
        JsonElement rawCardHeight = root.getAsJsonObject().get("card_height");
        if (rawCardHeight != null) {
            if (rawCardHeight.isJsonPrimitive() && rawCardHeight.getAsJsonPrimitive().isNumber()) {
                double h = rawCardHeight.getAsDouble();
                if (h >= CARD_HEIGHT_MIN && h <= CARD_HEIGHT_MAX) cardHeight = h;
            }
            if (cardHeight == null) problems.add("card_height must be a number of points from 240 to 900");
        }
        List<String> background = background(root.getAsJsonObject(), problems);
        JsonElement raw = root.getAsJsonObject().get("widgets");
        if (raw == null) {
            if (!page) problems.add("page: false needs at least one widget");
            if (!showIcon) problems.add("show_icon: false needs at least one widget");
            boolean plain = page && showIcon && openMode == null && cardHeight == null && background.isEmpty();
            return new Parsed(plain ? EMPTY : new AppManifest(Collections.<Widget>emptyList(), page, showIcon, openMode, cardHeight, background), problems);
        }
        if (!raw.isJsonArray()) {
            problems.add("widgets must be a list");
            if (!showIcon) problems.add("show_icon: false needs at least one widget");
            return new Parsed(new AppManifest(Collections.<Widget>emptyList(), page, showIcon, openMode, cardHeight, background), problems);
        }
        JsonArray list = raw.getAsJsonArray();
        List<Widget> widgets = new ArrayList<Widget>();
        for (int index = 0; index < list.size(); index++) {
            String at = "widgets[" + index + "]";
            JsonElement item = list.get(index);
            if (!item.isJsonObject()) {
                problems.add(at + " must be an object");
                continue;
            }
            JsonObject w = item.getAsJsonObject();
            String id = Util.str(w, "id");
            if (!validId(id)) {
                problems.add(at + ".id must be 1 to 30 of a-z, 0-9 and -");
                continue;
            }
            boolean twice = false;
            for (Widget have : widgets) twice |= have.id.equals(id);
            if (twice) {
                problems.add(at + ".id " + id + " is used twice");
                continue;
            }
            String entry = Util.str(w, "entry");
            entry = entry != null ? entry.trim() : "";
            while (entry.startsWith("/")) entry = entry.substring(1);
            if (entry.isEmpty()) {
                problems.add(at + ".entry is required (the widget's HTML file)");
                continue;
            }
            if (files != null && !files.contains(entry)) {
                problems.add(at + ".entry " + entry + " is not in the files");
                continue;
            }
            List<Size> sizes = new ArrayList<Size>();
            JsonElement rawSizes = w.get("sizes");
            if (rawSizes != null && rawSizes.isJsonArray()) {
                for (JsonElement value : rawSizes.getAsJsonArray()) {
                    Size size = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? Size.of(value.getAsString().trim()) : null;
                    if (size != null && !sizes.contains(size)) {
                        sizes.add(size);
                    } else {
                        problems.add(at + ".sizes must be among s, m, l");
                    }
                }
            }
            if (sizes.isEmpty()) {
                problems.add(at + ".sizes needs at least one of s, m, l");
                continue;
            }
            Size defaultSize = sizes.get(0);
            String def = Util.str(w, "default");
            if (def != null) {
                Size size = Size.of(def.trim());
                if (size != null && sizes.contains(size)) {
                    defaultSize = size;
                } else {
                    problems.add(at + ".default must be one of its sizes");
                }
            }
            String open = Util.str(w, "open");
            open = open != null ? open.trim() : "";
            if (!open.startsWith("/")) {
                open = "/" + open;
            }
            String name = Util.str(w, "name");
            name = name != null ? name.trim() : "";
            // opens: false, or a widget-only app, and a tap opens nothing (its open path is then ignored).
            boolean opens = page;
            JsonElement rawOpens = w.get("opens");
            if (rawOpens != null) {
                Boolean flag = jsonBool(rawOpens);
                if (flag == null) {
                    problems.add(at + ".opens must be true or false");
                } else if (!flag) {
                    opens = false;
                }
            }
            Collections.sort(sizes);
            widgets.add(new Widget(id, Util.prefix(name.isEmpty() ? id : name, 40), entry, sizes, defaultSize,
                    Util.prefix(open, 200), Util.bool(w, "interactive", false), opens));
            if (widgets.size() == MAX_WIDGETS && index < list.size() - 1) {
                problems.add("an app has at most " + MAX_WIDGETS + " widgets");
                break;
            }
        }
        if (!page && widgets.isEmpty()) {
            problems.add("page: false needs at least one widget");
        }
        if (!showIcon && widgets.isEmpty()) {
            // Kept false (the debug state shows it); the tab shows the icon anyway while none of its widgets is there.
            problems.add("show_icon: false needs at least one widget");
        }
        return new Parsed(new AppManifest(widgets, page, showIcon, openMode, cardHeight, background), problems);
    }

    /**
     * {@code "background": ["audio", "keepalive"]} and the alias {@code "background_audio": true}: the known names (the
     * plugin refuses unknown ones on push; the device ignores them, noting a problem).
     */
    static List<String> background(JsonObject root, List<String> problems) {
        List<String> out = new ArrayList<String>();
        JsonElement raw = root.get("background");
        if (raw != null && !raw.isJsonNull()) {
            if (raw.isJsonArray()) {
                for (JsonElement e : raw.getAsJsonArray()) {
                    String name = e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString().trim().toLowerCase(Locale.ROOT) : null;
                    if (name != null && BACKGROUND_KNOWN.contains(name)) {
                        if (!out.contains(name)) out.add(name);
                    } else {
                        problems.add("background lists " + BACKGROUND_AUDIO + ", " + BACKGROUND_KEEPALIVE);
                    }
                }
            } else {
                problems.add("background must be a list");
            }
        }
        JsonElement alias = root.get("background_audio");
        if (alias != null) {
            Boolean flag = jsonBool(alias);
            if (flag == null) {
                problems.add("background_audio must be true or false");
            } else if (flag && !out.contains(BACKGROUND_AUDIO)) {
                out.add(BACKGROUND_AUDIO);
            }
        }
        return out;
    }

    /** A JSON {@code true} / {@code false}, else null (a string "false" or a number is not one). */
    static Boolean jsonBool(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof AppManifest && ((AppManifest) other).widgets.equals(widgets) && ((AppManifest) other).page == page
                && ((AppManifest) other).showIcon == showIcon && eq(((AppManifest) other).openMode, openMode)
                && (cardHeight == null ? ((AppManifest) other).cardHeight == null : cardHeight.equals(((AppManifest) other).cardHeight))
                && background.equals(((AppManifest) other).background);
    }

    @Override
    public int hashCode() {
        return widgets.hashCode() * 31 + (page ? 1 : 0) + (showIcon ? 2 : 0);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
