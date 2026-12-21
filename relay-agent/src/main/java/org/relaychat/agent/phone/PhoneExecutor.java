package org.relaychat.agent.phone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Runs one phone command (docs/relay/AGENT-PHONE.md) against a {@link PhoneDevice}: the accessibility driver that opens
 * another app and acts on its screen for the bot, the way the browser's {@code Executor} acts on a page. Blocking; runs
 * on the session's phone lane. The executor keeps the last observation's elements: the agent's indexes name those.
 */
public final class PhoneExecutor {
    public static final Set<String> ACTIONS = new TreeSet<String>(Arrays.asList(
            "phone_apps", "phone_open", "phone_snapshot", "phone_click", "phone_hold", "phone_tap_at", "phone_type",
            "phone_scroll", "phone_back", "phone_home", "phone_recents", "phone_wait", "phone_screenshot",
            "phone_status", "phone_close", "phone_do"));
    static final Set<String> DIRECTIONS = new TreeSet<String>(Arrays.asList("down", "up", "left", "right"));
    /** phone_do: the most steps one command runs, so a batch stays inside the bot's command timeout. */
    public static final int MAX_STEPS = 40;
    /** phone_do: the single actions a step may name (no nesting, no consent/status/close). */
    static final Set<String> STEP_ACTIONS = new TreeSet<String>(Arrays.asList(
            "open", "click", "hold", "type", "scroll", "back", "home", "recents", "wait", "snapshot", "screenshot",
            "tap_at"));
    /**
     * Common names people (and so the bot, in their words) use for the system apps, Russian and English, to what the
     * launcher's label or the package carries: a phone in English has "Clock", one in Russian "Часы", the same package.
     * A third-party app is always found by its own label or package (phone_apps).
     */
    private static final String[][] APP_ALIASES = {
            {"будильник|часы|clock|alarm|alarms|timer|stopwatch", "deskclock|alarmclock|clockpackage|clock"},
            {"настройки|настроек|settings", "settings"},
            {"календарь|calendar|events", "calendar"},
            {"калькулятор|calculator", "calculator|calc"},
            {"контакты|контакт|contacts|people", "contacts"},
            {"телефон|звонилка|dialer|phone", "dialer"},
            {"сообщения|сообщение|смс|messages|sms", "messaging|mms|sms|messenger"},
            {"камера|camera", "camera"},
            {"галерея|фото|gallery|photos", "photos|gallery"},
            {"браузер|хром|browser|chrome", "chrome|browser"},
            {"почта|gmail|mail|email", "gmail|mail|email"},
            {"карты|maps", "maps"},
            {"файлы|файловый менеджер|files", "documentsui|files"},
            {"музыка|music", "music|yt music|spotify"},
    };

    private final Clock clock;
    private final PhoneDevice device;
    /** The elements of the last observation sent, by index: what the agent's indexes name. */
    private Map<Integer, PhoneScreen.Element> shown = new HashMap<Integer, PhoneScreen.Element>();
    private String lastDigest = "";
    /** The screen size the latest screenshot was scaled to (the pixels phone_tap_at takes). */
    private int shotWidth, shotHeight;
    private boolean shotFresh;
    private String lastApp = "";
    public volatile long quietMs = 400;
    public volatile long maxSettleMs = 2_500;
    public volatile long openTimeoutMs = 8_000;

    public PhoneExecutor(Clock clock, PhoneDevice device) {
        this.clock = clock;
        this.device = device;
    }

    /** What the last observation's elements are (debug, the awake host label). */
    public String lastApp() {
        return lastApp;
    }

    public AgentResult execute(AgentCommand command) {
        String action = command.action;
        if (!ACTIONS.contains(action)) {
            return AgentResult.failure("unknown_action", "unknown action " + action + "; use one of " + join(ACTIONS, ", "));
        }
        if (action.equals("phone_status")) {
            String app = device.foregroundApp();
            if (!device.ready()) {
                return AgentResult.failure(notReadyCode(), notReadyDetail());
            }
            String label = "";
            PhoneDevice.Observation o = device.observe();
            if (o != null) label = o.appLabel;
            AgentResult r = AgentResult.ok("Relay can act on this phone's screen; the app in front is " + (label.isEmpty() ? "(unknown)" : label)
                    + (app.isEmpty() ? "" : " (" + app + ")"));
            r.extra.addProperty("app", app);
            return r;
        }
        if (action.equals("phone_close")) {
            forgetObservation();
            lastApp = "";
            return AgentResult.ok("closed phone control; the phone stays as it is");
        }
        if (!device.ready()) {
            return AgentResult.failure(notReadyCode(), notReadyDetail());
        }
        if (action.equals("phone_do")) {
            return runSteps(command);
        }
        return runSimple(command);
    }

    /** One phone action (not phone_do): the switch, then the tail that remembers the screen it left. */
    private AgentResult runSimple(AgentCommand command) {
        String action = command.action;
        boolean keepShot = false;
        boolean compareDigest = false;
        String before = lastDigest;
        AgentResult result;
        switch (action) {
            case "phone_apps": {
                result = listApps(command);
                break;
            }
            case "phone_open": {
                result = open(command);
                break;
            }
            case "phone_snapshot": {
                result = AgentResult.ok("looked at the screen");
                break;
            }
            case "phone_click": {
                Integer index = command.integer("index");
                if (index == null) {
                    return AgentResult.failure("bad_args", "phone_click needs index (from your latest phone_snapshot)");
                }
                PhoneScreen.Element e = shown.get(index);
                if (e == null) {
                    return AgentResult.failure("unknown_element", "index " + index + " is not in your latest observation of this screen; call phone_snapshot and use an index from it");
                }
                if (e.risky() && !Boolean.TRUE.equals(command.bool("confirm"))) {
                    AgentResult r = AgentResult.failure("needs_approval", "tapping " + e.humanLabel() + " [" + index + "] may spend, send, call or delete: ask the person in the chat to confirm, then call phone_click again with confirm: true");
                    r.extra.addProperty("index", index);
                    r.extra.addProperty("label", e.label);
                    return r;
                }
                if (!e.enabled) {
                    return AgentResult.failure("disabled", "element [" + index + "] (" + e.humanLabel() + ") is disabled: nothing tapped");
                }
                if (!device.tap(e.centerX(), e.centerY())) {
                    return AgentResult.failure("gesture_failed", "the phone did not accept the tap on " + e.humanLabel() + " [" + index + "]");
                }
                settle();
                result = AgentResult.ok("tapped " + e.humanLabel() + " [" + index + "]");
                compareDigest = true;
                break;
            }
            case "phone_hold": {
                Integer index = command.integer("index");
                if (index == null) {
                    return AgentResult.failure("bad_args", "phone_hold needs index (from your latest phone_snapshot)");
                }
                PhoneScreen.Element e = shown.get(index);
                if (e == null) {
                    return AgentResult.failure("unknown_element", "index " + index + " is not in your latest observation of this screen; call phone_snapshot and use an index from it");
                }
                if (e.risky() && !Boolean.TRUE.equals(command.bool("confirm"))) {
                    AgentResult r = AgentResult.failure("needs_approval", "long-pressing " + e.humanLabel() + " [" + index + "] may spend, send, call or delete: ask the person in the chat to confirm, then call phone_hold again with confirm: true");
                    r.extra.addProperty("index", index);
                    r.extra.addProperty("label", e.label);
                    return r;
                }
                if (!e.enabled) {
                    return AgentResult.failure("disabled", "element [" + index + "] (" + e.humanLabel() + ") is disabled: nothing pressed");
                }
                Integer msArg = command.integer("ms");
                long ms = msArg != null ? Math.min(Math.max(msArg, 400), 5_000) : 700;
                if (!device.longPress(e.centerX(), e.centerY(), ms)) {
                    return AgentResult.failure("gesture_failed", "the phone did not accept the long press on " + e.humanLabel() + " [" + index + "]");
                }
                settle();
                result = AgentResult.ok("long-pressed " + e.humanLabel() + " [" + index + "]");
                compareDigest = true;
                break;
            }
            case "phone_tap_at": {
                Double x = command.number("x");
                Double y = command.number("y");
                if (x == null || y == null) {
                    return AgentResult.failure("bad_args", "phone_tap_at needs x and y (pixels of your latest phone_screenshot)");
                }
                if (!shotFresh || shotWidth <= 0 || shotHeight <= 0) {
                    return AgentResult.failure("stale_screenshot", "take phone_screenshot right before phone_tap_at: its pixels are the coordinates");
                }
                int dw = device.width(), dh = device.height();
                if (dw <= 0 || dh <= 0) {
                    return AgentResult.failure("no_screen", "the phone's screen size is unknown");
                }
                float px = (float) (x * dw / (double) shotWidth);
                float py = (float) (y * dh / (double) shotHeight);
                if (px < 0 || py < 0 || px > dw || py > dh) {
                    return AgentResult.failure("bad_args", "(" + Math.round(x) + ", " + Math.round(y) + ") is outside the screenshot (" + shotWidth + "×" + shotHeight + ")");
                }
                PhoneScreen.Element under = riskyAt(px, py);
                if (under != null && !Boolean.TRUE.equals(command.bool("confirm"))) {
                    AgentResult r = AgentResult.failure("needs_approval", "the point is on " + under.humanLabel() + " [" + under.index + "], which may spend, send, call or delete: ask the person in the chat to confirm, then call phone_tap_at again with confirm: true");
                    observe(r);
                    return r;
                }
                if (!device.tap(px, py)) {
                    return AgentResult.failure("gesture_failed", "the phone did not accept the tap at that point");
                }
                settle();
                result = AgentResult.ok("tapped at the screenshot's (" + Math.round(x) + ", " + Math.round(y) + ")");
                compareDigest = true;
                break;
            }
            case "phone_type": {
                String text = command.string("text");
                if (text == null) {
                    return AgentResult.failure("bad_args", "phone_type needs text (use \"\" to clear the field)");
                }
                Integer index = command.integer("index");
                PhoneScreen.Element e = null;
                if (index != null) {
                    e = shown.get(index);
                    if (e == null) {
                        return AgentResult.failure("unknown_element", "index " + index + " is not in your latest observation of this screen; call phone_snapshot and use an index from it");
                    }
                    if (!e.editable && !e.clickable) {
                        return AgentResult.failure("not_a_field", "element [" + index + "] (" + e.humanLabel() + ") is not a text field; use phone_click for it");
                    }
                    if (!device.tap(e.centerX(), e.centerY())) {
                        return AgentResult.failure("gesture_failed", "the phone did not accept the tap on " + e.humanLabel() + " [" + index + "]");
                    }
                    if (!e.editable) settleQuiet(600, 2_000);
                }
                if (!device.setText(text)) {
                    return AgentResult.failure("no_field", (index != null
                            ? "after tapping " + e.humanLabel() + " [" + index + "] no text field took the text"
                            : "no text field is focused: pass index of a field from your latest observation")
                            + "; nothing typed");
                }
                boolean submitted = false;
                if (Boolean.TRUE.equals(command.bool("submit"))) submitted = device.imeEnter();
                settle();
                String what = text.isEmpty() ? "cleared " : "typed " + quote(text.length() > 60 ? text.substring(0, 59) + "…" : text) + " into ";
                result = AgentResult.ok((index != null ? what + e.humanLabel() + " [" + index + "]" : what + "the focused field")
                        + (Boolean.TRUE.equals(command.bool("submit")) ? (submitted ? " and pressed Enter" : ", but Enter could not be pressed") : ""));
                break;
            }
            case "phone_scroll": {
                String dir = command.string("direction");
                String d = dir != null ? dir.trim().toLowerCase(Locale.ROOT) : "";
                if (!DIRECTIONS.contains(d)) {
                    return AgentResult.failure("bad_args", "phone_scroll needs direction: one of down, up, left, right");
                }
                int left = 0, top = 0, right = device.width(), bottom = device.height();
                Integer index = command.integer("index");
                if (index != null) {
                    PhoneScreen.Element e = shown.get(index);
                    if (e == null) {
                        return AgentResult.failure("unknown_element", "index " + index + " is not in your latest observation of this screen; call phone_snapshot and use an index from it");
                    }
                    left = e.left; top = e.top; right = e.right; bottom = e.bottom;
                }
                float cx = (left + right) / 2f, cy = (top + bottom) / 2f;
                float h = Math.max(1, bottom - top), w = Math.max(1, right - left);
                float x1, y1, x2, y2;
                switch (d) {
                    case "down": x1 = cx; y1 = top + h * 0.72f; x2 = cx; y2 = top + h * 0.28f; break;
                    case "up": x1 = cx; y1 = top + h * 0.28f; x2 = cx; y2 = top + h * 0.72f; break;
                    case "left": x1 = left + w * 0.80f; y1 = cy; x2 = left + w * 0.20f; y2 = cy; break;
                    default: x1 = left + w * 0.20f; y1 = cy; x2 = left + w * 0.80f; y2 = cy; break;
                }
                if (!device.swipe(x1, y1, x2, y2, 300)) {
                    return AgentResult.failure("gesture_failed", "the phone did not accept the swipe");
                }
                settle();
                result = AgentResult.ok("scrolled " + d);
                break;
            }
            case "phone_back":
            case "phone_home":
            case "phone_recents": {
                String g = action.substring("phone_".length());
                if (!device.global(g)) {
                    return AgentResult.failure("gesture_failed", "the phone did not accept the " + g + " action");
                }
                settle();
                result = AgentResult.ok("pressed " + (g.equals("back") ? "Back" : g.equals("home") ? "Home" : "Recents"));
                break;
            }
            case "phone_wait": {
                Integer ms = command.integer("ms");
                long wait = Math.min(Math.max(ms != null ? ms : 1_000, 100), 10_000);
                sleep(wait);
                settle();
                result = AgentResult.ok("waited " + fmt(wait / 1000.0) + "s");
                break;
            }
            case "phone_screenshot": {
                int maxEdge = 1024;
                Integer edge = command.integer("max_edge");
                if (edge != null) maxEdge = Math.min(Math.max(edge, 480), 1600);
                byte[] jpeg = device.screenshotJpeg(maxEdge, 70);
                if (jpeg == null || jpeg.length == 0) {
                    return AgentResult.failure("screenshot_unavailable", "this phone cannot take a screenshot through accessibility (Android 11 or newer is needed, with the Relay accessibility service on)");
                }
                int dw = device.width(), dh = device.height();
                double scale = Math.min(1.0, maxEdge / (double) Math.max(1, Math.max(dw, dh)));
                shotWidth = Math.max(1, (int) Math.round(dw * scale));
                shotHeight = Math.max(1, (int) Math.round(dh * scale));
                shotFresh = true;
                keepShot = true;
                result = AgentResult.ok("screenshot (" + shotWidth + "×" + shotHeight + " px): phone_tap_at takes pixels of this image");
                result.imageJpeg = jpeg;
                break;
            }
            default:
                return AgentResult.failure("unknown_action", "unknown action " + action);
        }
        if (!result.ok) {
            return result;
        }
        if (!keepShot) shotFresh = false;
        if (!action.equals("phone_apps")) {
            observe(result);
            if (compareDigest) unchangedNote(result, before);
        }
        return result;
    }

    /**
     * phone_do (docs/relay/AGENT-PHONE.md): runs several steps in one command on the device — one round trip for the
     * bot instead of one per tap. Each step is {@code {"action": "open"|"click"|"hold"|"type"|"scroll"|"back"|
     * "home"|"recents"|"wait"|"snapshot"}, ...} and may name its element by {@code "label"} (with an optional
     * {@code "kind"}) from the screen right before the step instead of a {@code [index]} of the last observation.
     * Each step runs as the single action would, screen and all. A step that fails stops the batch: the result is that
     * step's error with {@code steps_done}, {@code failed_step} (1-based) and the screen it stopped on, so the bot
     * retries from there (a needs_approval step again with confirm: true).
     */
    private AgentResult runSteps(AgentCommand command) {
        JsonElement raw = command.args.get("steps");
        if (raw == null || !raw.isJsonArray()) {
            return AgentResult.failure("bad_args", "phone_do needs steps: an array like [{\"action\":\"open\",\"app\":\"Clock\"},{\"action\":\"click\",\"label\":\"Add alarm\"}]");
        }
        JsonArray steps = raw.getAsJsonArray();
        if (steps.size() == 0) {
            return AgentResult.failure("bad_args", "phone_do steps is empty: give at least one step");
        }
        if (steps.size() > MAX_STEPS) {
            return AgentResult.failure("bad_args", "phone_do takes at most " + MAX_STEPS + " steps (got " + steps.size() + "): split the work into batches");
        }
        boolean confirm = Boolean.TRUE.equals(command.bool("confirm"));
        List<String> did = new ArrayList<String>();
        AgentResult last = null;
        for (int i = 0; i < steps.size(); i++) {
            int n = i + 1;
            JsonElement el = steps.get(i);
            if (el == null || !el.isJsonObject()) {
                return failedStep(AgentResult.failure("bad_step", "step " + n + " is not an object"));
            }
            JsonObject step = el.getAsJsonObject();
            String rawAction = stepString(step, "action");
            String a = rawAction != null ? rawAction.trim().toLowerCase(Locale.ROOT) : "";
            if (a.startsWith("phone_")) a = a.substring("phone_".length());
            String label = stepString(step, "label");
            String kind = stepString(step, "kind");
            if (a.isEmpty()) {
                return failedStep(AgentResult.failure("bad_step", "step " + n + " needs action: one of " + join(STEP_ACTIONS, ", ")));
            }
            if (!STEP_ACTIONS.contains(a)) {
                return failedStep(AgentResult.failure("bad_step", "step " + n + ": action " + PageSnapshot.prefix(a, 30) + " is not one of " + join(STEP_ACTIONS, ", ")));
            }
            JsonObject args = new JsonObject();
            for (Map.Entry<String, JsonElement> en : step.entrySet()) {
                String k = en.getKey();
                if (k.equals("action") || k.equals("label") || k.equals("kind")) continue;
                args.add(k, en.getValue());
            }
            if ((a.equals("click") || a.equals("hold") || a.equals("type") || a.equals("scroll")) && label != null && !label.trim().isEmpty()) {
                args.remove("index");
                Resolution res = resolveLabel(label.trim(), kind != null ? kind.trim().toLowerCase(Locale.ROOT) : "");
                if (res.error != null) {
                    return failedStep(AgentResult.failure(res.error, "step " + n + " (" + a + " " + quote(PageSnapshot.prefix(label.trim(), 40)) + "): " + res.detail));
                }
                args.addProperty("index", res.index);
            }
            // The person's yes covers the step it was asked for: the first step of this batch (the bot resends the steps
            // from failed_step on), never the ones after it.
            args.remove("confirm");
            if (confirm && i == 0) args.addProperty("confirm", true);
            AgentCommand stepCommand = new AgentCommand(command.id + "#" + n, "phone_" + a, args, command.botUserId, command.botUsername,
                    command.botDisplayName, command.channelId, command.deadlineMs(), command.contractVersion, command.evalAllowedSites,
                    command.features, command.task, command.taskTitle);
            AgentResult r = runSimple(stepCommand);
            if (!r.ok) {
                AgentResult out = new AgentResult(false, "stopped at step " + n + " (" + a
                        + (label != null && !label.trim().isEmpty() ? " " + quote(PageSnapshot.prefix(label.trim(), 40)) : "") + "): " + r.outcome, r.error);
                copyExtras(r, out);
                out.extra.addProperty("steps_done", did.size());
                out.extra.addProperty("failed_step", n);
                attachDid(out, did);
                if (r.observation != null) {
                    out.observation = r.observation;
                    out.title = r.title;
                } else {
                    observe(out);
                }
                if (r.imageJpeg != null) {
                    out.imageJpeg = r.imageJpeg;
                    out.imageMime = r.imageMime;
                }
                return out;
            }
            did.add(r.outcome != null ? r.outcome : a);
            last = r;
        }
        AgentResult out = AgentResult.ok("did " + steps.size() + (steps.size() == 1 ? " step: " : " steps: ") + PhoneScreen.join(did, "; "));
        if (last != null) {
            out.observation = last.observation;
            out.title = last.title;
            copyExtras(last, out);
            if (last.imageJpeg != null) {
                out.imageJpeg = last.imageJpeg;
                out.imageMime = last.imageMime;
            }
        }
        out.extra.addProperty("steps_done", did.size());
        attachDid(out, did);
        return out;
    }

    private AgentResult failedStep(AgentResult r) {
        r.extra.addProperty("steps_done", 0);
        observe(r);
        return r;
    }

    private static void attachDid(AgentResult out, List<String> did) {
        JsonArray arr = new JsonArray();
        for (String d : did) arr.add(d);
        out.extra.add("did", arr);
    }

    private static void copyExtras(AgentResult from, AgentResult to) {
        for (Map.Entry<String, JsonElement> e : from.extra.entrySet()) {
            if (!to.extra.has(e.getKey()) && !e.getKey().equals("did") && !e.getKey().equals("steps_done") && !e.getKey().equals("failed_step")) {
                to.extra.add(e.getKey(), e.getValue());
            }
        }
    }

    private static String stepString(JsonObject step, String key) {
        JsonElement e = step.get(key);
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) return e.getAsString();
        return null;
    }

    private static final class Resolution {
        int index = -1;
        String error;
        String detail;
    }

    /**
     * The element a phone_do step's label names on the screen right before it: exact label or hint first, then a part
     * of one; an optional kind (button, item, field, switch, icon, tab, checkbox, radio) narrows the search. Two or
     * more matches are ambiguous (the bot passes kind or the [index]) rather than a guess.
     */
    /** A risky element of the last screen whose bounds hold the point (device pixels), or null. */
    private PhoneScreen.Element riskyAt(float x, float y) {
        for (PhoneScreen.Element e : shown.values()) {
            if (e.risky() && x >= e.left && x <= e.right && y >= e.top && y <= e.bottom) return e;
        }
        return null;
    }

    private Resolution resolveLabel(String label, String kind) {
        String want = normLabel(label);
        Resolution res = new Resolution();
        List<PhoneScreen.Element> all = new ArrayList<PhoneScreen.Element>(shown.values());
        Collections.sort(all, new java.util.Comparator<PhoneScreen.Element>() {
            @Override
            public int compare(PhoneScreen.Element x, PhoneScreen.Element y) {
                return Integer.compare(x.index, y.index);
            }
        });
        List<PhoneScreen.Element> pool = new ArrayList<PhoneScreen.Element>();
        for (PhoneScreen.Element e : all) {
            if (kind.isEmpty() || e.kind.equals(kind)) pool.add(e);
        }
        if (pool.isEmpty()) {
            res.error = "unknown_label";
            res.detail = (kind.isEmpty() ? "the screen has no elements" : "the screen has no " + kind + " elements")
                    + (all.isEmpty() ? " (call phone_snapshot or phone_open first)" : "; it shows: " + labelSummary(all));
            return res;
        }
        List<PhoneScreen.Element> exact = new ArrayList<PhoneScreen.Element>();
        List<PhoneScreen.Element> loose = new ArrayList<PhoneScreen.Element>();
        for (PhoneScreen.Element e : pool) {
            String l = normLabel(e.label);
            String h = normLabel(e.hint);
            if (l.equals(want) || (!h.isEmpty() && h.equals(want))) exact.add(e);
            else if ((!l.isEmpty() && l.contains(want)) || (!h.isEmpty() && h.contains(want))) loose.add(e);
        }
        List<PhoneScreen.Element> matches = exact.isEmpty() ? loose : exact;
        if (matches.isEmpty()) {
            res.error = "unknown_label";
            res.detail = "no " + (kind.isEmpty() ? "element" : kind) + " matches " + quote(label) + "; the screen shows: " + labelSummary(pool);
            return res;
        }
        if (matches.size() > 1) {
            List<PhoneScreen.Element> enabled = new ArrayList<PhoneScreen.Element>();
            for (PhoneScreen.Element e : matches) if (e.enabled) enabled.add(e);
            if (!enabled.isEmpty()) matches = enabled;
        }
        if (matches.size() > 1) {
            res.error = "ambiguous_label";
            res.detail = quote(label) + " matches " + matches.size() + " elements: " + labelSummary(matches)
                    + "; pass \"kind\" or use the one you mean: inline as {\"action\":\"click\",\"index\":N}";
            return res;
        }
        res.index = matches.get(0).index;
        return res;
    }

    private static String labelSummary(List<PhoneScreen.Element> elements) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < elements.size() && i < 16; i++) {
            PhoneScreen.Element e = elements.get(i);
            String l = e.label.isEmpty() ? e.hint : e.label;
            if (l == null || l.isEmpty()) l = e.kind;
            if (b.length() > 0) b.append(", ");
            b.append('[').append(e.index).append("]<" + e.kind + ">").append(PageSnapshot.prefix(l, 32));
        }
        if (elements.size() > 16) b.append(", …");
        return b.toString();
    }

    private static String normLabel(String s) {
        if (s == null) return "";
        return s.replace('\u00A0', ' ').replace('\u0451', '\u0435').replace('\u0401', '\u0415').replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private AgentResult listApps(AgentCommand command) {
        String query = command.string("query");
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        List<PhoneDevice.App> apps = device.apps();
        List<String> lines = new ArrayList<String>();
        List<String> seen = new ArrayList<String>();
        List<String> aliased = new ArrayList<String>();
        if (!q.isEmpty()) {
            for (PhoneDevice.App a : aliasMatches(apps, q)) aliased.add(a.packageName);
        }
        for (PhoneDevice.App a : apps) {
            if (a == null || a.packageName.isEmpty()) continue;
            if (!q.isEmpty() && !aliased.contains(a.packageName) && !a.label.toLowerCase(Locale.ROOT).contains(q) && !a.packageName.toLowerCase(Locale.ROOT).contains(q)) continue;
            if (seen.contains(a.packageName)) continue;
            seen.add(a.packageName);
            lines.add("- " + (a.label.isEmpty() ? a.packageName : a.label) + " — " + a.packageName);
        }
        StringBuilder b = new StringBuilder("APPS (" + lines.size() + "):\n");
        int max = 150;
        for (int i = 0; i < lines.size() && i < max; i++) b.append(lines.get(i)).append('\n');
        if (lines.size() > max) b.append("… and ").append(lines.size() - max).append(" more; use query to filter\n");
        AgentResult r = AgentResult.ok(lines.isEmpty() ? "no app matches" : lines.size() + " launchable apps");
        r.observation = b.toString().trim();
        return r;
    }

    private AgentResult open(AgentCommand command) {
        String raw = command.string("app");
        String app = raw != null ? raw.trim() : "";
        if (app.isEmpty()) {
            return AgentResult.failure("bad_args", "phone_open needs app: a package name or a name from phone_apps (e.g. \"Clock\" or com.android.deskclock)");
        }
        List<PhoneDevice.App> apps = device.apps();
        List<PhoneDevice.App> exact = new ArrayList<PhoneDevice.App>();
        List<PhoneDevice.App> loose = new ArrayList<PhoneDevice.App>();
        String lower = app.toLowerCase(Locale.ROOT);
        for (PhoneDevice.App a : apps) {
            if (a == null || a.packageName.isEmpty()) continue;
            String pkg = a.packageName.toLowerCase(Locale.ROOT), label = a.label.toLowerCase(Locale.ROOT);
            if (pkg.equals(lower) || label.equals(lower)) exact.add(a);
            else if (label.contains(lower) || pkg.contains(lower)) loose.add(a);
        }
        List<PhoneDevice.App> matches = exact.isEmpty() ? loose : exact;
        if (matches.isEmpty()) matches = aliasMatches(apps, lower);
        if (matches.isEmpty()) {
            AgentResult r = AgentResult.failure("app_not_found", "no launchable app matches \"" + PageSnapshot.prefix(app, 60) + "\": call phone_apps to see what the phone has");
            return r;
        }
        if (matches.size() > 1) {
            StringBuilder b = new StringBuilder();
            for (PhoneDevice.App a : matches) {
                if (b.length() > 0) b.append("; ");
                b.append(a.label.isEmpty() ? a.packageName : a.label).append(" (").append(a.packageName).append(")");
            }
            return AgentResult.failure("ambiguous_app", "\"" + PageSnapshot.prefix(app, 40) + "\" matches several apps: " + b + ". Call phone_open with the package name you meant.");
        }
        PhoneDevice.App target = matches.get(0);
        if (!device.openApp(target.packageName)) {
            return AgentResult.failure("app_not_found", target.label + " (" + target.packageName + ") has no launcher activity the phone could start");
        }
        boolean front = false;
        long start = clock.elapsedMs();
        while (clock.elapsedMs() - start < openTimeoutMs) {
            if (target.packageName.equals(device.foregroundApp())) {
                front = true;
                break;
            }
            sleep(120);
        }
        if (!front) {
            String now = device.foregroundApp();
            PhoneDevice.Observation o = device.observe();
            AgentResult r = AgentResult.failure("did_not_open", "asked the phone to open " + target.label + " (" + target.packageName + "), but "
                    + (now.isEmpty() ? "another screen" : "the app in front is still " + (o != null && !o.appLabel.isEmpty() ? o.appLabel + " (" + now + ")" : now)));
            observe(r);
            return r;
        }
        settleQuiet(600, 2_000);
        AgentResult r = AgentResult.ok("opened " + (target.label.isEmpty() ? target.packageName : target.label) + " (" + target.packageName + ")");
        return r;
    }

    /**
     * The installed apps a common name means (docs/relay/AGENT-PHONE.md): "часы", "будильник", "Clock" -> Clock;
     * "настройки", "Settings" -> Settings; what the package or the label carries.
     */
    static List<PhoneDevice.App> aliasMatches(List<PhoneDevice.App> apps, String lower) {
        List<PhoneDevice.App> out = new ArrayList<PhoneDevice.App>();
        if (lower == null || lower.isEmpty() || apps == null) return out;
        for (String[] row : APP_ALIASES) {
            boolean word = false;
            for (String w : row[0].split("\\|")) {
                if (w.equals(lower)) {
                    word = true;
                    break;
                }
            }
            if (!word) continue;
            for (PhoneDevice.App a : apps) {
                if (a == null || a.packageName.isEmpty()) continue;
                String pkg = a.packageName.toLowerCase(Locale.ROOT);
                String label = a.label.toLowerCase(Locale.ROOT);
                for (String t : row[1].split("\\|")) {
                    if (pkg.contains(t) || label.contains(t)) {
                        if (!out.contains(a)) out.add(a);
                        break;
                    }
                }
            }
        }
        return out;
    }

    /** Observes the screen into {@code result} and remembers its elements for the next command's indexes. */
    private PhoneScreen observe(AgentResult result) {
        PhoneDevice.Observation o = device.observe();
        PhoneScreen screen = PhoneScreen.of(o);
        result.observation = screen.modelDescription();
        result.title = screen.windowTitle.isEmpty() ? screen.appLabel : screen.windowTitle;
        Map<Integer, PhoneScreen.Element> map = new HashMap<Integer, PhoneScreen.Element>();
        for (PhoneScreen.Element e : screen.elements) map.put(e.index, e);
        shown = map;
        lastDigest = screen.digest();
        lastApp = screen.appLabel.isEmpty() ? screen.packageName : screen.appLabel;
        result.extra.addProperty("app", screen.packageName);
        if (!screen.appLabel.isEmpty()) result.extra.addProperty("app_name", screen.appLabel);
        result.extra.addProperty("elements", screen.elements.size());
        return screen;
    }

    private void forgetObservation() {
        shown = new HashMap<Integer, PhoneScreen.Element>();
        lastDigest = "";
        shotFresh = false;
    }

    /** Waits until the screen has been quiet for {@link #quietMs}, at most {@link #maxSettleMs}. */
    private void settle() {
        settleQuiet(quietMs, maxSettleMs);
    }

    private void settleQuiet(long quiet, long max) {
        long start = clock.elapsedMs();
        // A beat first: a soft keyboard takes a few hundred milliseconds to appear after a field is tapped, and until
        // it does the screen's layout does not move yet; an observation taken before it shows the old bounds and the
        // next tap lands where the dialog used to be. The beat ends as soon as the screen reacts (a tap on a digit
        // changes the display in a few tens of milliseconds): then the quiet window runs from the last change, so a
        // fast screen settles in about quiet ms instead of the whole beat plus quiet. Its events restart the quiet
        // window below anyway.
        long last = device.lastChangeMs();
        boolean reacted = false;
        long beat = Math.min(500, quiet);
        while (clock.elapsedMs() - start < beat) {
            if (device.lastChangeMs() != last) {
                reacted = true;
                break;
            }
            sleep(Math.min(50, Math.max(1, beat - (clock.elapsedMs() - start))));
        }
        if (!reacted && clock.elapsedMs() - device.lastChangeMs() >= quiet) {
            return;
        }
        while (clock.elapsedMs() - start < max) {
            long since = clock.elapsedMs() - device.lastChangeMs();
            if (since >= quiet) return;
            sleep(Math.min(quiet - since, 50));
        }
    }

    private void unchangedNote(AgentResult result, String before) {
        if (result.ok && before != null && !before.isEmpty() && before.equals(lastDigest)) {
            result.outcome = result.outcome + "; the screen looks unchanged";
            result.extra.addProperty("unchanged", true);
        }
    }

    private void sleep(long ms) {
        if (ms <= 0) return;
        try {
            clock.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String notReadyCode() {
        String code = device.notReadyCode();
        return code != null && !code.isEmpty() ? code : "not_ready";
    }

    private String notReadyDetail() {
        String code = device.notReadyCode();
        if ("accessibility_off".equals(code)) {
            return "Relay's accessibility service is off, so it cannot see or act on this phone's apps: ask the person to turn it on (Relay opened its screen Settings → Accessibility); nothing was done";
        }
        if ("no_screen".equals(code)) {
            return "the phone's screen is not available now";
        }
        return "Relay cannot act on this phone's apps right now";
    }

    private static String join(Set<String> values, String sep) {
        StringBuilder b = new StringBuilder();
        for (String v : values) {
            if (b.length() > 0) b.append(sep);
            b.append(v);
        }
        return b.toString();
    }

    private static String fmt(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.001) return String.valueOf((long) Math.rint(v));
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String quote(String s) {
        return "“" + (s != null ? s.replace("\n", " ") : "") + "”";
    }
}
