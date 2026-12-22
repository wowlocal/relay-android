package org.relaychat.agent.observe;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What the agent (and the model) knows about the page at one instant: the URL and title, every interactive element in
 * reading order with a short index, the scroll position and the visible text. A port of Gepetto's
 * {@code PageSnapshot.swift} (MIT, iOS {@code RelayAgentBrowser/Vendor/PageSnapshot.swift} at Gepetto 0148340c); the
 * model-facing text must stay byte-identical to iOS's (the Hermes guidance reads it), which the golden tests check.
 *
 * <p>The model never sees the DOM. It sees one line per element ({@code [0]<link href="/login">Sign in</link>}) and
 * refers to elements by that index. Indices are renumbered on every snapshot; the {@code ref} behind each is stable for
 * the life of the DOM node.
 */
public final class PageSnapshot {

    public static final class Element {
        public final int index;
        public final String ref;
        /** link, button, input, textarea, select, checkbox, radio, switch, clickable, hoverable, or an ARIA role. */
        public final String kind;
        public final String tag;
        public final String text;
        public final String value;
        public final String inputType;
        public final String placeholder;
        public final List<String> options;
        public final Boolean checked;
        public final String href;
        /** Viewport-relative frame in CSS px. */
        public final double x, y, w, h;
        public final boolean inView;
        /** A password, card or one-time-code field: its value never leaves the page. */
        public final boolean isSecret;
        public final boolean isFilled;
        /** For a field in a form, the label of the button Enter presses. Not shown to the model. */
        public final String submitLabel;
        public final JsonObject context;

        public Element(int index, String ref, String kind, String tag, String text, String value, String inputType, String placeholder,
                       List<String> options, Boolean checked, String href, double x, double y, double w, double h, boolean inView,
                       boolean isSecret, boolean isFilled, String submitLabel, JsonObject context) {
            // A password field is secret whoever built the element, and a secret's value is dropped here too.
            boolean secret = isSecret || (inputType != null && inputType.toLowerCase(Locale.ROOT).equals("password"));
            this.index = index;
            this.ref = ref;
            this.kind = kind;
            this.tag = tag;
            this.text = text;
            this.value = (secret && value != null) ? "" : value;
            this.inputType = inputType;
            this.placeholder = placeholder;
            this.options = options;
            this.checked = checked;
            this.href = href;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.inView = inView;
            this.isSecret = secret;
            this.isFilled = isFilled || (value != null && !value.isEmpty());
            this.submitLabel = submitLabel;
            this.context = secret ? null : productContext(context);
        }

        /** Only the two short product strings used by the shared structured observation. */
        private static JsonObject productContext(JsonObject raw) {
            if (raw == null) return null;
            String title = str(raw, "title"), text = str(raw, "text");
            if (title == null || title.isEmpty() || title.length() > 200 || text == null || text.length() > 200) return null;
            JsonObject out = new JsonObject();
            out.addProperty("title", title);
            out.addProperty("text", text);
            return out;
        }

        /** The one line the model reads for this element. */
        public String modelLine() {
            List<String> attrs = new ArrayList<String>();
            if (kind.equals("input") || kind.equals("textarea")) {
                if (inputType != null && !inputType.isEmpty() && !inputType.equals("text")) attrs.add("type=" + inputType);
                if (placeholder != null && !placeholder.isEmpty()) attrs.add("placeholder=\"" + placeholder + "\"");
                if (isSecret) {
                    attrs.add(isFilled ? "value=\"(filled)\"" : "value=\"\"");
                } else {
                    attrs.add("value=\"" + (value != null ? value : "") + "\"");
                }
            } else if (kind.equals("select")) {
                if (options != null && !options.isEmpty()) attrs.add("options=\"" + join(options, "|") + "\"");
                if (isSecret) {
                    if (isFilled) attrs.add("value=\"(filled)\"");
                } else if (value != null && !value.isEmpty()) {
                    attrs.add("value=\"" + value + "\"");
                }
            } else if (kind.equals("checkbox") || kind.equals("radio") || kind.equals("switch") || kind.equals("menuitemcheckbox") || kind.equals("menuitemradio")) {
                if (Boolean.TRUE.equals(checked)) attrs.add("checked");
            } else if (kind.equals("link")) {
                String shortHref = href != null ? shortHref(href) : null;
                if (shortHref != null) attrs.add("href=\"" + shortHref + "\"");
            }
            String open = attrs.isEmpty() ? kind : kind + " " + join(attrs, " ");
            String label = text.isEmpty() ? (placeholder != null ? placeholder : "") : text;
            return "[" + index + "]<" + open + ">" + label + "</" + kind + ">";
        }

        /**
         * Same-site links become paths, long query strings are cut (Swift: {@code URL(string:)}'s path and query).
         * The agent navigates by index, so this is for the model's understanding only.
         */
        static String shortHref(String href) {
            URI uri;
            try {
                uri = new URI(href);
            } catch (Exception e) {
                return href.isEmpty() ? null : prefix(href, 60);
            }
            String scheme = uri.getScheme();
            if ("javascript".equals(scheme) || href.startsWith("#")) {
                return null;
            }
            // Foundation's URL.path: percent-decoded, without a trailing slash (except the root).
            String path = uri.getPath();
            if (path != null && path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            String s = path == null || path.isEmpty() ? "/" : path;
            String query = uri.getRawQuery();
            if (query != null && !query.isEmpty()) {
                s += "?" + prefix(query, 30);
            }
            if (length(s) > 60) {
                s = prefix(s, 59) + "…";
            }
            return s;
        }

        /** Short human label for status lines ("Sign in" button). */
        public String humanLabel() {
            String base = text.isEmpty() ? (placeholder != null ? placeholder : kind) : text;
            String noun;
            switch (kind) {
                case "link": noun = "link"; break;
                case "button": noun = "button"; break;
                case "input":
                case "textarea": noun = "field"; break;
                case "select": noun = "menu"; break;
                default: noun = ""; break;
            }
            String trimmed = length(base) > 40 ? prefix(base, 39) + "…" : base;
            return noun.isEmpty() ? "“" + trimmed + "”" : "“" + trimmed + "” " + noun;
        }
    }

    public final String url;
    public final String title;
    public final List<Element> elements;
    public final boolean truncated;
    public final double scrollY;
    public final double viewportHeight;
    public final double totalHeight;
    public final String text;
    public final String readyState;
    public final int mutations;
    /** Relay: the page's mark when this snapshot was taken (extras pageMark, in the same call), null from older scripts. */
    public String mark;
    public final JsonArray blockers;
    public final JsonArray sideways;

    public PageSnapshot(String url, String title, List<Element> elements, boolean truncated, double scrollY, double viewportHeight,
                        double totalHeight, String text, String readyState, int mutations, JsonArray blockers, JsonArray sideways) {
        this.url = url != null ? url : "";
        this.title = title != null ? title : "";
        this.elements = elements != null ? elements : Collections.<Element>emptyList();
        this.truncated = truncated;
        this.scrollY = scrollY;
        this.viewportHeight = viewportHeight;
        this.totalHeight = totalHeight;
        this.text = text != null ? text : "";
        this.readyState = readyState != null ? readyState : "";
        this.mutations = mutations;
        this.blockers = blockers;
        this.sideways = sideways;
    }

    public static PageSnapshot empty(String url, String title) {
        return new PageSnapshot(url, title, null, false, 0, 0, 0, "", "complete", 0, null, null);
    }

    public Element element(int index) {
        for (Element e : elements) {
            if (e.index == index) return e;
        }
        return null;
    }

    /** Where the viewport sits in the page, in screenfuls. */
    public String scrollDescription() {
        if (!(totalHeight > viewportHeight + 8) || !(viewportHeight > 0)) {
            return "the whole page is visible";
        }
        double above = scrollY / viewportHeight;
        double below = Math.max(0, totalHeight - scrollY - viewportHeight) / viewportHeight;
        String s = fmt(above) + " pages above, " + fmt(below) + " pages below";
        if (below > 0.05) s += " (scroll down to see more)";
        return s;
    }

    /**
     * A fingerprint of what the page looks like: two snapshots with the same digest mean an action changed nothing
     * visible. (Swift hashes with a per-process seed; the value is only ever compared within one process.)
     */
    public String digest() {
        StringBuilder b = new StringBuilder();
        b.append(url).append('\u0000').append(title).append('\u0000');
        for (Element e : elements) b.append(e.modelLine()).append('\u0000');
        b.append(prefix(text, 400)).append('\u0000').append((int) (scrollY / 50));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(b.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format(Locale.ROOT, "%02x", d[i]));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(b.toString().hashCode());
        }
    }

    public String modelDescription(int maxTextChars, int maxElements, Set<String> previousRefs) {
        List<String> lines = new ArrayList<String>();
        lines.add("URL: " + url);
        lines.add("TITLE: " + (title.isEmpty() ? "(none)" : title));
        lines.add("SCROLL: " + scrollDescription());
        List<Element> shown = elements.subList(0, Math.min(maxElements, elements.size()));
        // Only say "loading" when the document says so: small models take a loading hint as a reason to wait.
        boolean loading = !readyState.isEmpty() && !readyState.equals("complete");
        if (shown.isEmpty()) {
            lines.add(loading
                    ? "ELEMENTS: none yet, the page is still loading. Wait, then look again."
                    : "ELEMENTS: none in this part of the page. Scroll to find controls, or use done if VISIBLE TEXT already answers the task.");
        } else {
            if (loading && shown.size() < 4) lines.add("(The page is still loading; more elements may appear.)");
            boolean more = truncated || elements.size() > maxElements;
            Integer newCount = null;
            if (previousRefs != null) {
                int n = 0;
                for (Element e : shown) if (!previousRefs.contains(e.ref)) n++;
                newCount = n;
            }
            String header = "ELEMENTS (" + shown.size();
            if (more) header += ", more below the fold";
            if (newCount != null && newCount > 0 && newCount < shown.size()) header += ", * = new since your last action";
            header += "):";
            lines.add(header);
            for (Element e : shown) {
                boolean isNew = previousRefs != null && !previousRefs.contains(e.ref);
                lines.add((isNew && newCount != null && newCount < shown.size() ? "*" : "") + e.modelLine());
            }
        }
        if (!text.isEmpty() && maxTextChars > 0) {
            String t = length(text) > maxTextChars ? prefix(text, Math.max(0, maxTextChars - 1)) + "…" : text;
            lines.add("VISIBLE TEXT: " + t);
        }
        return join(lines, "\n");
    }

    public JsonObject modelData(boolean full, int maxTextChars, int maxElements, String sidewaysNote, Set<String> previousRefs) {
        JsonObject page = new JsonObject();
        page.addProperty("version", 1);
        page.addProperty("url", url);
        page.addProperty("title", title);
        page.addProperty("scroll", scrollDescription());
        page.addProperty("full", full);
        page.addProperty("more_elements", truncated || elements.size() > maxElements);
        if (!readyState.isEmpty() && !readyState.equals("complete")) page.addProperty("loading", true);
        if (sidewaysNote != null) page.addProperty("sideways", sidewaysNote);
        page.addProperty("visible_text", length(text) > maxTextChars ? prefix(text, maxTextChars - 1) + "…" : text);
        JsonArray rows = new JsonArray();
        for (int i = 0; i < Math.min(maxElements, elements.size()); i++) {
            Element e = elements.get(i);
            JsonObject row = new JsonObject();
            row.addProperty("index", e.index);
            row.addProperty("kind", e.kind);
            row.addProperty("label", e.text);
            if (previousRefs != null && !previousRefs.contains(e.ref)) row.addProperty("new", true);
            if (e.href != null) {
                String href = Element.shortHref(e.href);
                if (href != null) row.addProperty("href", href);
            }
            if (e.inputType != null && !e.inputType.isEmpty()) row.addProperty("input_type", e.inputType);
            if (e.placeholder != null) row.addProperty("placeholder", e.placeholder);
            if (e.isSecret) {
                row.addProperty("secret", true);
                row.addProperty("filled", e.isFilled);
            } else if (e.value != null) {
                row.addProperty("value", e.value);
            }
            if (e.checked != null) row.addProperty("checked", e.checked);
            if (!e.inView) row.addProperty("offscreen", true);
            if (e.options != null) {
                JsonArray options = new JsonArray();
                for (String option : e.options) options.add(option);
                row.add("options", options);
            }
            if (e.context != null && !e.isSecret) row.add("context", e.context);
            rows.add(row);
        }
        page.add("elements", rows);
        return page;
    }

    // MARK: Decoding from the page script

    public static PageSnapshot fromJson(JsonElement json) {
        if (json == null || !json.isJsonObject()) {
            return null;
        }
        JsonObject dict = json.getAsJsonObject();
        List<Element> elements = new ArrayList<Element>();
        JsonElement raw = dict.get("elements");
        if (raw != null && raw.isJsonArray()) {
            for (JsonElement item : raw.getAsJsonArray()) {
                if (!item.isJsonObject()) continue;
                JsonObject e = item.getAsJsonObject();
                if (!isNumber(e.get("index")) || str(e, "ref") == null) continue;
                JsonObject box = e.has("box") && e.get("box").isJsonObject() ? e.getAsJsonObject("box") : new JsonObject();
                List<String> options = null;
                if (e.has("options") && e.get("options").isJsonArray()) {
                    options = new ArrayList<String>();
                    for (JsonElement o : e.getAsJsonArray("options")) options.add(o.isJsonNull() ? "" : o.getAsString());
                }
                Boolean checked = e.has("checked") && e.get("checked").isJsonPrimitive() && e.get("checked").getAsJsonPrimitive().isBoolean()
                        ? e.get("checked").getAsBoolean() : null;
                String kind = str(e, "kind");
                elements.add(new Element(e.get("index").getAsInt(), str(e, "ref"), kind != null ? kind : "clickable",
                        orEmpty(str(e, "tag")), orEmpty(str(e, "text")), str(e, "value"), str(e, "inputType"), str(e, "placeholder"),
                        options, checked, str(e, "href"), num(box, "x"), num(box, "y"), num(box, "w"), num(box, "h"),
                        bool(e, "inView", true), bool(e, "secret", false), bool(e, "filled", false), str(e, "submitLabel"),
                        e.has("context") && e.get("context").isJsonObject() ? e.getAsJsonObject("context") : null));
            }
        }
        JsonObject scroll = dict.has("scroll") && dict.get("scroll").isJsonObject() ? dict.getAsJsonObject("scroll") : new JsonObject();
        PageSnapshot snapshot = new PageSnapshot(orEmpty(str(dict, "url")), orEmpty(str(dict, "title")), elements, bool(dict, "truncated", false),
                num(scroll, "y"), num(scroll, "viewport"), num(scroll, "total"), orEmpty(str(dict, "text")),
                orEmpty(str(dict, "readyState")), (int) num(dict, "mutations"), array(dict, "blockers"), array(dict, "sideways"));
        snapshot.mark = str(dict, "mark");
        return snapshot;
    }

    private static JsonArray array(JsonObject dict, String name) {
        return dict.has(name) && dict.get(name).isJsonArray() ? dict.getAsJsonArray(name) : null;
    }

    // MARK: Helpers

    static boolean isNumber(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber();
    }

    static double num(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return isNumber(e) ? e.getAsDouble() : 0;
    }

    static boolean bool(JsonObject o, String key, boolean fallback) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : fallback;
    }

    static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    static String orEmpty(String s) {
        return s != null ? s : "";
    }

    /** Swift's {@code %.1f}: always a dot. */
    static String fmt(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    /** The number of characters as Swift counts them (approximated by code points). */
    public static int length(String s) {
        return s.codePointCount(0, s.length());
    }

    /** The first {@code n} characters (code points). */
    public static String prefix(String s, int n) {
        if (n <= 0) return "";
        if (length(s) <= n) return s;
        return s.substring(0, s.offsetByCodePoints(0, n));
    }

    static String join(List<String> parts, String separator) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append(separator);
            b.append(parts.get(i));
        }
        return b.toString();
    }

    public JsonArray refsJson() {
        JsonArray a = new JsonArray();
        for (Element e : elements) a.add(e.ref);
        return a;
    }
}
