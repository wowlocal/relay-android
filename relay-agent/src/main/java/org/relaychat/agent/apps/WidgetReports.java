package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The agent's view of widgets (docs/relay-agent-browser.md "The agent"; iOS {@code RelayWidgetHost.report},
 * {@code describeBackground}, {@code AgentBrowserSession.describeWidgets}): what a widget page reported when it became
 * ready, the per-widget report of an {@code app_report}, the one-line outcome naming the problems, and the snapshot
 * files' metadata. Pure: the Android host fills them from its pages.
 */
public final class WidgetReports {
    private WidgetReports() {
    }

    /** {@code relay.widget}'s ready report: how, ms from the load's start, the page's layout (CSS px). */
    public static final class Ready {
        /** {@code signal} ({@code relay.widget.ready()}), {@code auto} or {@code timeout}. */
        public final String how;
        public final long ms;
        public final long atMs;
        public final int viewportW, viewportH, contentW, contentH;
        public final String background, htmlBackground;

        public Ready(String how, long ms, long atMs, int viewportW, int viewportH, int contentW, int contentH, String background, String htmlBackground) {
            this.how = how;
            this.ms = ms;
            this.atMs = atMs;
            this.viewportW = viewportW;
            this.viewportH = viewportH;
            this.contentW = contentW;
            this.contentH = contentH;
            this.background = background != null ? background : "";
            this.htmlBackground = htmlBackground != null ? htmlBackground : "";
        }

        /** The page's {@code widget-ready} message; null when it is not one. */
        public static Ready fromMessage(JsonObject m, long atMs) {
            String how = Util.str(m, "how");
            if (how == null) return null;
            return new Ready(how, (long) Util.num(m, "ms", 0), atMs, (int) Util.num(m, "w", 0), (int) Util.num(m, "h", 0),
                    (int) Util.num(m, "sw", 0), (int) Util.num(m, "sh", 0), Util.str(m, "bg"), Util.str(m, "htmlBg"));
        }

        public boolean overflowX() {
            return contentW > viewportW + 1;
        }

        public boolean overflowY() {
            return contentH > viewportH + 1;
        }

        public JsonObject overflow() {
            JsonObject o = new JsonObject();
            o.addProperty("x", overflowX());
            o.addProperty("y", overflowY());
            JsonArray v = new JsonArray();
            v.add(viewportW);
            v.add(viewportH);
            o.add("viewport", v);
            JsonArray c = new JsonArray();
            c.add(contentW);
            c.add(contentH);
            o.add("content", c);
            return o;
        }
    }

    /** {@code transparent}, or {@code opaque (<css>): …} when the body or html paints over the glass. */
    public static String background(String body, String html) {
        if (opaque(body) || opaque(html)) {
            return "opaque (" + (opaque(body) ? body : html) + "): the glass behind is hidden; make html and body transparent";
        }
        return "transparent";
    }

    static boolean opaque(String css) {
        if (css == null) return false;
        String v = css.replace(" ", "").toLowerCase(Locale.ROOT);
        if (v.isEmpty() || v.equals("transparent") || v.endsWith(",0)")) return false;
        if (v.startsWith("rgba(")) {
            String[] parts = v.substring(5, v.length() - 1).split(",");
            try {
                return Double.parseDouble(parts[parts.length - 1]) >= 0.95;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return v.startsWith("rgb(");
    }

    /** The report of one widget that rendered. */
    public static JsonObject rendered(AppManifest.Widget spec, AppManifest.Size size, boolean shownInTab, String renderedBy, String version,
                                      Ready ready, List<String> console) {
        JsonObject o = base(spec, size, shownInTab, renderedBy);
        o.addProperty("rendered", true);
        o.addProperty("version", version != null ? version : "");
        o.addProperty("ready", ready.how);
        o.addProperty("ready_ms", ready.ms);
        o.add("overflow", ready.overflow());
        o.addProperty("background", background(ready.background, ready.htmlBackground));
        addConsole(o, console);
        return o;
    }

    /** The report of one widget that did not render ({@code console} null: no page). */
    public static JsonObject notRendered(AppManifest.Widget spec, AppManifest.Size size, boolean shownInTab, String renderedBy, String reason, List<String> console) {
        JsonObject o = base(spec, size, shownInTab, renderedBy);
        o.addProperty("rendered", false);
        o.addProperty("reason", reason);
        if (console != null) addConsole(o, console);
        return o;
    }

    /** In the background nothing renders (§8.9): {@code {id, size, rendered: false, reason, shown_in_tab}}. */
    public static JsonObject background(AppManifest.Widget spec, AppManifest.Size size, boolean shownInTab) {
        JsonObject o = new JsonObject();
        o.addProperty("id", spec.id);
        o.addProperty("size", size.wire);
        o.addProperty("rendered", false);
        o.addProperty("reason", "relay in background");
        o.addProperty("shown_in_tab", shownInTab);
        return o;
    }

    private static JsonObject base(AppManifest.Widget spec, AppManifest.Size size, boolean shownInTab, String renderedBy) {
        JsonObject o = new JsonObject();
        o.addProperty("id", spec.id);
        o.addProperty("name", spec.name);
        o.addProperty("size", size.wire);
        JsonArray sizes = new JsonArray();
        for (AppManifest.Size s : spec.sizes) sizes.add(s.wire);
        o.add("sizes", sizes);
        o.addProperty("interactive", spec.interactive);
        if (!spec.opens) o.addProperty("opens", false); // a tap on it opens nothing (relay.json page / opens: false)
        o.addProperty("shown_in_tab", shownInTab);
        o.addProperty("rendered_by", renderedBy);
        return o;
    }

    private static boolean isError(String line) {
        return line.startsWith("error:") || line.startsWith("uncaught:") || line.startsWith("unhandledrejection:");
    }

    private static void addConsole(JsonObject o, List<String> console) {
        List<String> errors = new ArrayList<String>();
        for (String line : console) {
            if (isError(line)) errors.add(line);
        }
        JsonArray e = new JsonArray();
        for (int i = Math.max(0, errors.size() - 10); i < errors.size(); i++) e.add(errors.get(i));
        o.add("errors", e);
        JsonArray c = new JsonArray();
        for (int i = Math.max(0, console.size() - 12); i < console.size(); i++) c.add(console.get(i));
        o.add("console", c);
    }

    /** The outcome's part about widgets (iOS {@code describeWidgets}): {@code widgets: bad@s signal 31 ms, 1 error, …}. */
    public static String describe(JsonArray widgets) {
        StringBuilder out = new StringBuilder("widgets: ");
        boolean first = true;
        for (JsonElement el : widgets) {
            if (!el.isJsonObject()) continue;
            JsonObject w = el.getAsJsonObject();
            if (!first) out.append("; ");
            first = false;
            String id = Util.str(w, "id") + "@" + Util.str(w, "size");
            if (!Util.bool(w, "rendered", false)) {
                out.append(id).append(" not rendered (").append(orEmpty(Util.str(w, "reason"))).append(")");
                continue;
            }
            List<String> notes = new ArrayList<String>();
            notes.add(orEmpty(Util.str(w, "ready")) + " " + (long) Util.num(w, "ready_ms", 0) + " ms");
            JsonElement errors = w.get("errors");
            int n = errors != null && errors.isJsonArray() ? errors.getAsJsonArray().size() : 0;
            if (n > 0) notes.add(n + " error" + (n == 1 ? "" : "s"));
            JsonElement ov = w.get("overflow");
            if (ov != null && ov.isJsonObject() && (Util.bool(ov.getAsJsonObject(), "x", false) || Util.bool(ov.getAsJsonObject(), "y", false))) {
                JsonArray content = ov.getAsJsonObject().getAsJsonArray("content");
                JsonArray viewport = ov.getAsJsonObject().getAsJsonArray("viewport");
                if (content != null && viewport != null && content.size() == 2 && viewport.size() == 2) {
                    notes.add("overflows: content " + content.get(0).getAsInt() + "×" + content.get(1).getAsInt() + " in "
                            + viewport.get(0).getAsInt() + "×" + viewport.get(1).getAsInt());
                } else {
                    notes.add("overflows");
                }
            }
            String bg = Util.str(w, "background");
            if (bg != null && !bg.equals("transparent")) notes.add("opaque background");
            out.append(id).append(" ");
            for (int i = 0; i < notes.size(); i++) out.append(i == 0 ? "" : ", ").append(notes.get(i));
        }
        return out.toString();
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }

    /** A snapshot file's metadata ({@code <widget>-<size>-<theme>.json}): what it shows and when it was taken. */
    public static final class SnapshotMeta {
        /**
         * 2: taken in the tile, on screen, after the page settled (iOS {@code snapshotRevision}). 3: widgets fill their slot
         * (no name under them), so pictures of the square tiles are not shown.
         */
        public static final int REVISION = 3;
        public final String version;
        public final String dataEtag;
        public final int width;
        public final int height;
        public final long takenAt;
        public final int rev;
        public final boolean settled;
        /** The screen density it was rendered at (0: not recorded, an older picture). */
        public final float density;

        public SnapshotMeta(String version, String dataEtag, int width, int height, long takenAt, int rev, boolean settled) {
            this(version, dataEtag, width, height, takenAt, rev, settled, 0f);
        }

        public SnapshotMeta(String version, String dataEtag, int width, int height, long takenAt, int rev, boolean settled, float density) {
            this.density = density;
            this.version = version != null ? version : "";
            this.dataEtag = dataEtag != null ? dataEtag : "";
            this.width = width;
            this.height = height;
            this.takenAt = takenAt;
            this.rev = rev;
            this.settled = settled;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("version", version);
            o.addProperty("dataEtag", dataEtag);
            o.addProperty("width", width);
            o.addProperty("height", height);
            o.addProperty("takenAt", takenAt);
            o.addProperty("rev", rev);
            o.addProperty("settled", settled);
            if (density > 0f) o.addProperty("density", density);
            return o;
        }

        /** Null when it is not one, or of another revision (not shown: it may be an unsettled page's). */
        public static SnapshotMeta fromJson(JsonObject o) {
            if (o == null || (int) Util.num(o, "rev", 0) != REVISION) return null;
            return new SnapshotMeta(Util.str(o, "version"), Util.str(o, "dataEtag"), (int) Util.num(o, "width", 0), (int) Util.num(o, "height", 0),
                    (long) Util.num(o, "takenAt", 0), REVISION, Util.bool(o, "settled", true),
                    // Not num(): it truncates, and every picture at a fractional density (2.625) read back stale.
                    (float) Util.real(o, "density", 0));
        }

        /**
         * Rendered at another density than {@code density} (or not recorded): the page's content is laid out at the other
         * scale, though the picture has the tile's pixel size (pass 8: a Coffee tile at 0.76× after a density change).
         */
        public boolean densityDiffers(float density) {
            return this.density <= 0f || Math.abs(this.density - density) > 0.01f;
        }

        /**
         * How old a picture may be before a surface that shows only pictures (the Apps drawer, the launcher's peek)
         * renders it again: a clock's hands, a countdown, «2 мин назад» move with time alone, with no new head or data
         * (the owner's single-hand watch read 19:05 in the drawer at 21:00, 2026-12-21; iOS
         * {@code RelayWidgetHost.pictureMaxAge}).
         */
        public static final long PICTURE_MAX_AGE_MS = 120_000L;

        /** Taken more than {@link #PICTURE_MAX_AGE_MS} before {@code nowMs} (a picture of unknown age is never too old). */
        public boolean tooOld(long nowMs) {
            return takenAt > 0 && nowMs - takenAt > PICTURE_MAX_AGE_MS;
        }

        /** {@link #staleFor(String, String)}, or {@link #tooOld} at {@code nowMs}. */
        public boolean staleFor(String headVersion, String dataEtag, long nowMs) {
            return staleFor(headVersion, dataEtag) || tooOld(nowMs);
        }

        /** It no longer shows the head or the data. */
        public boolean staleFor(String headVersion, String dataEtag) {
            return (headVersion != null && !headVersion.equals(version)) || (dataEtag != null && !dataEtag.equals(this.dataEtag));
        }

        /**
         * A picture kept in memory is the widget's picture only while it shows the app's current head and data
         * (2026-12-08: after a bot's push the launcher's peeks kept the old head's picture until relaunch). No meta (a
         * picture of unknown origin): not current. An app this device does not list (null head): current.
         */
        public static boolean current(SnapshotMeta meta, String headVersion, String dataEtag) {
            return meta != null && !meta.staleFor(headVersion, dataEtag);
        }

        /** Taken at another size (more than 1 px off). */
        public boolean sizeDiffers(int width, int height) {
            return Math.abs(this.width - width) > 1 || Math.abs(this.height - height) > 1;
        }
    }
}
