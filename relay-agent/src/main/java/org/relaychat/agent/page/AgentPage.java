package org.relaychat.agent.page;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.List;

/**
 * Gepetto's page observation and the extras' actions on one page (port of iOS {@code AgentPage.swift}), over a
 * {@link PageRuntime}. Blocking; runs on the session's runner thread. A call that times out marks the page frozen and
 * every later one answers at once with the default.
 */
public final class AgentPage {
    public interface StopWaiting {
        /** True when a wait for a load should end now (an HTTP sign-in dialog waits for the person). */
        boolean stop();
    }

    public final PageRuntime runtime;
    private final Clock clock;
    public StopWaiting stopWaiting;
    private boolean frozen;

    public AgentPage(PageRuntime runtime, Clock clock) {
        this.runtime = runtime;
        this.clock = clock;
    }

    public boolean isFrozen() {
        return frozen || runtime.isFrozen();
    }

    /** {@code NS.<function>(args)}; JsonNull when it failed, and the page frozen when it timed out. */
    public JsonElement call(String function, Object... args) {
        if (isFrozen()) {
            return JsonNull.INSTANCE;
        }
        JsonElement[] encoded = new JsonElement[args.length];
        for (int i = 0; i < args.length; i++) {
            encoded[i] = json(args[i]);
        }
        try {
            JsonElement r = runtime.call(function, encoded);
            return r != null ? r : JsonNull.INSTANCE;
        } catch (PageFrozenException e) {
            frozen = true;
            return JsonNull.INSTANCE;
        }
    }

    static JsonElement json(Object value) {
        if (value == null) return JsonNull.INSTANCE;
        if (value instanceof JsonElement) return (JsonElement) value;
        if (value instanceof Boolean) return new JsonPrimitive((Boolean) value);
        if (value instanceof Number) return new JsonPrimitive((Number) value);
        return new JsonPrimitive(String.valueOf(value));
    }

    void sleep(long ms) {
        try {
            clock.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // MARK: Observation

    /** {@code forAgent}: this observation goes to the agent, so its element numbers become the ones actions resolve. */
    public PageSnapshot observe(boolean full, boolean forAgent) {
        return observe(full, forAgent, false);
    }

    public PageSnapshot observe(boolean full, boolean forAgent, boolean structured) {
        JsonObject options = new JsonObject();
        options.addProperty("viewportOnly", !full);
        options.addProperty("maxElements", full ? 150 : 80);
        options.addProperty("textMax", full ? 8000 : 2000);
        options.addProperty("includeText", true);
        options.addProperty("forAgent", forAgent);
        if (structured) {
            options.addProperty("structured", true);
            options.addProperty("clearHighlight", true);
        }
        PageSnapshot snapshot = PageSnapshot.fromJson(call("snapshot", options));
        if (snapshot != null) {
            return snapshot;
        }
        return PageSnapshot.empty(isFrozen() ? "" : runtime.url(), isFrozen() ? "" : runtime.title());
    }

    public List<String> blockers() {
        JsonElement r = call("blockers");
        return blockerNames(r.isJsonArray() ? r.getAsJsonArray() : new JsonArray());
    }

    public static List<String> blockerNames(JsonArray blockers) {
        List<String> out = new ArrayList<String>();
        for (JsonElement e : blockers) out.add(e.getAsString());
        return out;
    }

    /**
     * Until the document has loaded and the DOM has been quiet for {@code quietMs}, or {@code timeoutMs} passes. Between
     * looks it sleeps until the quiet window would close (the page says how long: extras {@code settleLeft}), at most
     * 120 ms: the rule of a fixed 120 ms beat without overshooting it by up to a beat (docs/relay-browser-speed.md).
     */
    public boolean waitForSettle(int quietMs, long timeoutMs) {
        long start = clock.elapsedMs();
        sleep(80);
        while (clock.elapsedMs() - start < timeoutMs && !isFrozen()) {
            if (runtime.isGone()) {
                // The window closed itself (a sign-in popup after Continue): nothing more will settle here.
                return false;
            }
            long pause = 120;
            if (!runtime.isLoading()) {
                JsonElement left = call("settleLeft", quietMs);
                if (left.isJsonPrimitive() && left.getAsJsonPrimitive().isNumber()) {
                    long ms = left.getAsLong();
                    if (ms == 0) {
                        return true;
                    }
                    if (ms > 0) {
                        pause = Math.min(Math.max(ms, SETTLE_MIN_PAUSE_MS), 120);
                    }
                } else if (isTrue(call("isSettled", quietMs))) {
                    // A document whose extras predate settleLeft.
                    return true;
                }
            }
            if (stopWaiting != null && stopWaiting.stop()) {
                return false;
            }
            sleep(pause);
        }
        return false;
    }

    /** The shortest sleep between two looks at a page that is not quiet yet. */
    static final long SETTLE_MIN_PAUSE_MS = 15;

    public boolean waitForSettle() {
        return waitForSettle(350, 8000);
    }

    /** Loads {@code url} and waits for the page ({@code timeoutMs} for the load, then the settle). */
    public void load(String url, long timeoutMs) {
        LoadState before = loadState();
        runtime.load(url);
        waitForLoad(timeoutMs, before != null ? before.document : null);
    }

    public void waitForLoad(long timeoutMs) {
        waitForLoad(timeoutMs, null);
    }

    /** A load that has run this long without finishing may end the wait early (docs/relay-browser-speed.md). */
    public static volatile long slowLoadAfterMs = 3000;
    /** ... once its new document is parsed and its DOM has been quiet this long. */
    public static final int SLOW_LOAD_QUIET_MS = 1000;

    /**
     * Until the page has loaded ({@code timeoutMs}), then the settle. A slow load ends early: once it has run for
     * {@link #slowLoadAfterMs}, a new document (not {@code previousDocument}, the one shown before) that is parsed and
     * has been quiet for {@link #SLOW_LOAD_QUIET_MS} is the page the agent reads, while its pictures, ads and trackers
     * keep loading (measured: the load event of profi.ru came 9–36 s after its DOM was ready). A wait that cannot tell
     * the documents apart (null, or the new one was already shown) waits for the load as before.
     */
    public void waitForLoad(long timeoutMs, String previousDocument) {
        long start = clock.elapsedMs();
        String previous = previousDocument;
        // A load that just started may not have flipped isLoading yet.
        while (!runtime.isLoading() && clock.elapsedMs() - start < 1000) {
            sleep(50);
        }
        if (previous == null && runtime.isLoading()) {
            // The document shown now: the one being left, unless the new one is in already (then nothing ends early).
            LoadState now = loadState();
            previous = now != null ? now.document : null;
        }
        while (runtime.isLoading() && clock.elapsedMs() - start < timeoutMs) {
            if (stopWaiting != null && stopWaiting.stop()) {
                return;
            }
            if (previous != null && clock.elapsedMs() - start >= slowLoadAfterMs) {
                LoadState now = loadState();
                if (now != null && !now.document.equals(previous) && now.parsed && now.quietMs >= SLOW_LOAD_QUIET_MS) {
                    return;
                }
            }
            sleep(100);
        }
        waitForSettle(350, 5000);
    }

    /** The document the page script runs in (a new id in every new document), whether it is parsed, its quiet time. */
    public static final class LoadState {
        public final String document;
        public final boolean parsed;
        public final int quietMs;

        LoadState(String document, boolean parsed, int quietMs) {
            this.document = document;
            this.parsed = parsed;
            this.quietMs = quietMs;
        }
    }

    public LoadState loadState() {
        JsonElement r = call("loadState");
        if (!r.isJsonObject()) return null;
        String document = str(r.getAsJsonObject(), "doc");
        if (document == null) return null;
        JsonElement quiet = r.getAsJsonObject().get("quiet");
        return new LoadState(document, isTrue(r.getAsJsonObject().get("parsed")),
                quiet != null && quiet.isJsonPrimitive() && quiet.getAsJsonPrimitive().isNumber() ? quiet.getAsInt() : 0);
    }

    /**
     * The page's state in one cheap call (its document, its own DOM changes, scroll, viewport, address): equal marks
     * mean nothing on the page moved between them. Null when the page did not answer.
     */
    public String pageMark() {
        JsonElement r = call("pageMark");
        return r.isJsonPrimitive() && r.getAsJsonPrimitive().isString() ? r.getAsString() : null;
    }

    // MARK: Actions by index

    public static final class ActionResult {
        public final boolean ok;
        public final String detail;
        public final String error;
        /** The page's answer as is (click: handled, tap point). */
        public final JsonObject raw;

        public ActionResult(boolean ok, String detail, String error, JsonObject raw) {
            this.ok = ok;
            this.detail = detail;
            this.error = error;
            this.raw = raw != null ? raw : new JsonObject();
        }
    }

    ActionResult result(JsonElement raw, String... keys) {
        if (raw == null || !raw.isJsonObject()) {
            return new ActionResult(false, "", "no result from the page", null);
        }
        JsonObject r = raw.getAsJsonObject();
        boolean ok = isTrue(r.get("ok"));
        StringBuilder detail = new StringBuilder();
        for (String k : keys) {
            JsonElement v = r.get(k);
            if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                if (detail.length() > 0) detail.append(' ');
                detail.append(v.getAsString());
            }
        }
        String error = r.has("error") && r.get("error").isJsonPrimitive() ? r.get("error").getAsString() : null;
        if (!ok && r.has("options") && r.get("options").isJsonArray()) {
            StringBuilder o = new StringBuilder();
            for (JsonElement e : r.getAsJsonArray("options")) {
                if (o.length() > 0) o.append(" | ");
                o.append(e.isJsonNull() ? "" : e.getAsString());
            }
            error = (error != null ? error : "") + " options: " + o;
        }
        return new ActionResult(ok, detail.toString(), ok ? null : (error != null ? error : "failed"), r);
    }

    public ActionResult click(int index) {
        return result(call("click", index), "text");
    }

    public ActionResult click(int index, boolean structured) {
        return structured ? result(call("click", index, true), "text") : click(index);
    }

    public ActionResult prepareTap(int index) {
        return result(call("prepareTap", index));
    }

    public ActionResult hover(int index) {
        return result(call("hover", index), "text");
    }

    public ActionResult select(int index, String value) {
        return result(call("select", index, value), "selected");
    }

    public ActionResult setChecked(int index, boolean checked) {
        return result(call("setChecked", index, checked), "state");
    }

    public ActionResult press(String key) {
        return result(call("pressKey", key), "target");
    }

    public void scrollIntoView(int index) {
        call("scrollIntoView", index);
    }

    /** Into view only when it is not wholly on screen. */
    public void reveal(int index) {
        call("reveal", index);
    }

    /**
     * Where a tap on element {@code index} lands and what it needs (extras {@code tapInfo}): {@code {ok, x, y, onScreen,
     * covered, activation, vvLeft, vvTop, vvWidth}}; null when no element.
     */
    public JsonObject tapInfo(int index) {
        JsonElement r = call("tapInfo", index);
        return r.isJsonObject() && isTrue(r.getAsJsonObject().get("ok")) ? r.getAsJsonObject() : null;
    }

    /** The extras' count of the page's own DOM changes (not the agent's attributes, rings and styles). */
    public int changes() {
        JsonElement r = call("changes");
        return r.isJsonPrimitive() && r.getAsJsonPrimitive().isNumber() ? r.getAsInt() : -1;
    }

    /**
     * Types into field {@code index}: inputs and textareas at once (Gepetto); a rich text editor gets input events,
     * a moment, the browser's editing commands if the text is not there, and a last look a moment later.
     */
    public ActionResult type(int index, String text, boolean submit) {
        JsonElement raw = call("type", index, text, submit);
        if (!(raw.isJsonObject() && isTrue(raw.getAsJsonObject().get("rich")) && isTrue(raw.getAsJsonObject().get("ok")))) {
            ActionResult r = result(raw, "label");
            return new ActionResult(r.ok, "", r.error, r.raw);
        }
        sleep(150);
        JsonElement finishedRaw = call("typeRichFinish", index, text, submit);
        if (!finishedRaw.isJsonObject() || !isTrue(finishedRaw.getAsJsonObject().get("ok"))) {
            return new ActionResult(false, "", "the editor went away while typing", null);
        }
        JsonObject finished = finishedRaw.getAsJsonObject();
        boolean viaCommands = "execCommand".equals(str(finished, "method"));
        String shown = str(finished, "shown");
        if (shown == null) shown = "";
        boolean landed = isTrue(finished.get("landed"));
        if (landed && !submit) {
            // Enter may rightly clear a field that sends (a chat composer), so only text that stays is checked.
            sleep(150);
            JsonElement check = call("richShows", index, text);
            landed = check.isJsonObject() && isTrue(check.getAsJsonObject().get("matches"));
            String s = check.isJsonObject() ? str(check.getAsJsonObject(), "shown") : null;
            if (s != null) shown = s;
        }
        if (!landed) {
            return new ActionResult(false, "", "the rich text editor did not keep the text" + (shown.isEmpty() ? "" : "; it shows \"" + shown + "\""), finished);
        }
        return new ActionResult(true, viaCommands
                ? "(a rich text editor; it ignored input events, so the text went in with the browser's editing commands)"
                : "(a rich text editor)", null, finished);
    }

    /** {atTop, atBottom} after scrolling the page (or the panel holding it) by {@code dy}. */
    public boolean[] scrollBy(int dy) {
        JsonElement r = call("scrollBy", dy);
        JsonObject o = r.isJsonObject() ? r.getAsJsonObject() : new JsonObject();
        return new boolean[]{isTrue(o.get("atTop")), isTrue(o.get("atBottom"))};
    }

    /** What one sideways or element scroll did. */
    public static final class ScrollResult {
        public boolean ok;
        /** "page" or "container". */
        public String scrolled;
        public String container;
        public int moved;
        public boolean atStart;
        public boolean atEnd;
        public String error;
    }

    ScrollResult scrollResult(JsonElement raw) {
        JsonObject r = raw.isJsonObject() ? raw.getAsJsonObject() : new JsonObject();
        ScrollResult s = new ScrollResult();
        s.ok = isTrue(r.get("ok"));
        s.scrolled = str(r, "where") != null ? str(r, "where") : "page";
        s.container = str(r, "label") != null ? str(r, "label") : "";
        s.moved = r.has("moved") && r.get("moved").isJsonPrimitive() ? r.get("moved").getAsInt() : 0;
        s.atStart = isTrue(r.get("atStart"));
        s.atEnd = isTrue(r.get("atEnd"));
        s.error = str(r, "error") != null ? str(r, "error") : (raw.isJsonNull() ? "no result from the page" : null);
        return s;
    }

    /** Right (1) or left (-1). */
    public ScrollResult scrollSideways(int direction) {
        return scrollResult(call("scrollX", direction));
    }

    public ScrollResult scrollContainer(int index, String direction) {
        return scrollResult(call("scrollElement", index, direction));
    }

    /** The {@code SIDEWAYS:} line for scrollers on screen with something hidden to a side, or null. */
    public String sidewaysNote(int elementCount) {
        JsonElement raw = call("sideways", elementCount);
        if (!raw.isJsonArray() || raw.getAsJsonArray().size() == 0) {
            return null;
        }
        return sidewaysLine(raw.getAsJsonArray());
    }

    /** iOS {@code AgentPage.sidewaysNote}'s text from the extras' list (public for the golden tests). */
    public static String sidewaysLine(JsonArray list) {
        List<String> parts = new ArrayList<String>();
        for (JsonElement e : list) {
            JsonObject item = e.getAsJsonObject();
            int left = item.has("left") ? item.get("left").getAsInt() : 0;
            int right = item.has("right") ? item.get("right").getAsInt() : 0;
            List<String> sides = new ArrayList<String>();
            if (right >= 8) sides.add("right");
            if (left >= 8) sides.add("left");
            String more = "more to the " + join(sides, " and ");
            if (isTrue(item.get("page"))) {
                parts.add("the page itself is wider than the screen (" + more + ")");
                continue;
            }
            List<Integer> indexes = new ArrayList<Integer>();
            if (item.has("indexes") && item.get("indexes").isJsonArray()) {
                for (JsonElement i : item.getAsJsonArray("indexes")) indexes.add(i.getAsInt());
            }
            String name = str(item, "label") != null ? str(item, "label") : "a row";
            String range = indexes.isEmpty() ? "" : (indexes.size() == 1 ? " [" + indexes.get(0) + "]" : " [" + indexes.get(0) + "]–[" + indexes.get(indexes.size() - 1) + "]");
            String side = sides.isEmpty() ? "" : sides.get(0);
            String how = indexes.isEmpty() ? "scroll {direction: " + side + "}" : "scroll {direction: " + side + ", index: " + indexes.get(0) + "}";
            parts.add(name + range + " has " + more + ": " + how);
        }
        return "SIDEWAYS: " + join(parts, "; ");
    }

    // MARK: Overlays (what the person sees the agent do)

    /** The agent's colour on the page: the ring and its label (the lab's purple; docs/relay-browser-v2.md, 1.5). */
    public static final String RING_COLOR = "#7B61FF";

    public void highlight(int index) {
        highlight(index, "");
    }

    /**
     * Rings the element and, with a {@code label}, puts the step beside it (docs/relay-browser-v2.md, 1.5): the person
     * sees what the next tap does («Нажимаю «В корзину»»).
     */
    public void highlight(int index, String label) {
        call("highlight", index, RING_COLOR, label != null ? label : "");
    }

    /** Takes the ring and its label off: they fade out ~1.2 s after the step (the person reads what the agent did). */
    public void clearHighlight() {
        call("clearHighlight");
    }

    /** At once, not after the fade (before the bot's own screenshot). */
    public void clearHighlightNow() {
        call("clearHighlight", "now");
    }

    /**
     * "Needs you" (docs/relay-browser-v2.md, 1.4): an orange ring and a dim around field {@code index}, scrolled into the
     * middle of the page's view once the page has its new height (the dock under it). False when the index names no
     * element here (or one in a frame of another site).
     */
    public boolean spotlight(int index) {
        return isTrue(call("relaySpotlight", index));
    }

    /** Takes the spotlight off. */
    public void clearSpotlight() {
        call("relayClearSpotlight");
    }

    /** Brings the focused field (or the spotlit one) back into view after the page's height changed (the dock, the keyboard). */
    public void revealFocus() {
        call("relayRevealFocus");
    }

    public void showMarks() {
        call("showMarks", "#2AABEE");
    }

    public void hideMarks() {
        call("hideMarks");
    }

    public byte[] screenshotJpeg() {
        if (isFrozen()) return null;
        return runtime.screenshotJpeg(900, 70);
    }

    // MARK: Helpers

    public static boolean isTrue(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    static String join(List<String> parts, String sep) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append(sep);
            b.append(parts.get(i));
        }
        return b.toString();
    }
}
