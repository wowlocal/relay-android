package org.relaychat.agent.page;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code eval}: the wrapper around the JavaScript a bot wrote (port of iOS {@code AgentEval},
 * {@code AgentBrowserEval.swift}) and what comes back from it.
 *
 * <p>The bot's code is inlined in the evaluated source as the body of an inner async function (so {@code await} and
 * {@code return} work), never compiled with {@code new Function} or {@code eval}: a page's CSP without
 * {@code 'unsafe-eval'} would refuse those (docs/relay/AGENT-BROWSER.md §8.6), while {@code evaluateJavascript}'s own
 * source is not subject to the page's CSP. The wrapper compares {@code location.origin} with the approved origin
 * before anything else, swaps the console methods for the run, races the code against its timeout and describes the
 * value. The runtime puts one more origin guard in front of the whole source ({@link PageRuntime#evalAsync(String,
 * long, String)}), so code that closes the wrapper's braces cannot run before the check.
 *
 * <p>Android has no isolated world (§4.1): both {@code world} values run in the page's own world, and the result
 * says so ({@code world: "page"}, {@code world_requested}, {@code note}).
 */
public final class EvalCode {
    public static final int MAX_CODE_BYTES = 32 << 10;
    public static final int MAX_VALUE_BYTES = 64 << 10;
    public static final int MAX_CONSOLE_LINES = 50;
    public static final int DEFAULT_TIMEOUT_MS = 10_000;
    public static final int MAX_TIMEOUT_MS = 30_000;
    /** Past the code's own timeout, how long the device waits for a page that never yields before it counts as stuck. */
    public static final int FALLBACK_MS = 3_000;
    public static final String NO_ISOLATED_WORLD = "Android has no isolated world: the code ran in the page's own world, with the site's scripts";

    private EvalCode() {
    }

    /** Lines of code as people count them (trailing new lines dropped). */
    public static int lineCount(String code) {
        int end = code.length();
        while (end > 0 && (code.charAt(end - 1) == '\n' || code.charAt(end - 1) == '\r')) end--;
        int lines = 1;
        for (int i = 0; i < end; i++) {
            if (code.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    /**
     * The body of the async function the runtime runs: the bot's {@code code} inlined in an inner async function, with
     * the approved {@code origin} and {@code timeoutMs} as literals.
     */
    public static String functionBody(String code, String origin, int timeoutMs) {
        return "const __relayOrigin = " + new JsonPrimitive(origin) + ";\n"
                + "const __relayTimeout = " + timeoutMs + ";\n"
                + "if (location.origin !== __relayOrigin) { return { originChanged: String(location.origin) }; }\n"
                + "const __relayStarted = Date.now();\n"
                + "const __relayConsole = [];\n"
                + "let __relayDropped = 0;\n"
                + "const __relayFormat = (v) => {\n"
                + "  if (typeof v === 'string') return v;\n"
                + "  try { const s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }\n"
                + "};\n"
                + "const __relayMethods = ['log', 'info', 'warn', 'error', 'debug'];\n"
                + "const __relaySaved = {};\n"
                + "for (const m of __relayMethods) {\n"
                + "  const original = console[m];\n"
                + "  __relaySaved[m] = original;\n"
                + "  console[m] = function (...args) {\n"
                + "    if (__relayConsole.length < " + MAX_CONSOLE_LINES + ") {\n"
                + "      try { __relayConsole.push(m + ': ' + args.map(__relayFormat).join(' ').slice(0, 2000)); } catch (e) {}\n"
                + "    } else {\n"
                + "      __relayDropped += 1;\n"
                + "    }\n"
                + "    try { return original.apply(console, args); } catch (e) {}\n"
                + "  };\n"
                + "}\n"
                + "const __relayDescribe = (value) => {\n"
                + "  let type = value === null ? 'null' : (Array.isArray(value) ? 'array' : typeof value);\n"
                + "  if (type === 'object') {\n"
                + "    try { const n = Object.prototype.toString.call(value).slice(8, -1); if (n && n !== 'Object') type = n; } catch (e) {}\n"
                + "  }\n"
                + "  if (value === undefined) return { type: type, json: 'null' };\n"
                + "  const asString = (v) => { try { return JSON.stringify(String(v)); } catch (e) { return '\"(unprintable)\"'; } };\n"
                + "  if (typeof value === 'function' || typeof value === 'symbol' || typeof value === 'bigint') return { type: type, json: asString(value), stringified: true };\n"
                + "  if (typeof Node !== 'undefined' && value instanceof Node) {\n"
                + "    return { type: type, json: JSON.stringify(value.outerHTML !== undefined ? value.outerHTML : String(value.textContent)), stringified: true };\n"
                + "  }\n"
                + "  let stringified = false;\n"
                + "  const seen = new WeakSet();\n"
                + "  try {\n"
                + "    const json = JSON.stringify(value, function (key, v) {\n"
                + "      if (typeof v === 'bigint' || typeof v === 'function' || typeof v === 'symbol') { stringified = true; return String(v); }\n"
                + "      if (v && typeof v === 'object') {\n"
                + "        if (typeof Node !== 'undefined' && v instanceof Node) { stringified = true; return '<' + String(v.nodeName || '').toLowerCase() + '>'; }\n"
                + "        if (seen.has(v)) { stringified = true; return '[Circular]'; }\n"
                + "        seen.add(v);\n"
                + "      }\n"
                + "      return v;\n"
                + "    });\n"
                + "    if (json === undefined) return { type: type, json: asString(value), stringified: true };\n"
                + "    if (json.length > " + (MAX_VALUE_BYTES + 4096) + ") return { type: type, json: json.slice(0, " + (MAX_VALUE_BYTES + 4096) + "), stringified: stringified, truncatedAt: json.length };\n"
                + "    return { type: type, json: json, stringified: stringified };\n"
                + "  } catch (e) {\n"
                + "    return { type: type, json: asString(value), stringified: true };\n"
                + "  }\n"
                + "};\n"
                + "let __relayTimer;\n"
                + "try {\n"
                + "  const __relayValue = await Promise.race([\n"
                + "    (async () => {\n"
                + code + "\n"
                + "    })(),\n"
                + "    new Promise((_, reject) => {\n"
                + "      __relayTimer = setTimeout(() => { const e = new Error('timed out after ' + __relayTimeout + ' ms'); e.relayTimeout = true; reject(e); }, __relayTimeout);\n"
                + "    })\n"
                + "  ]);\n"
                + "  const d = __relayDescribe(__relayValue);\n"
                + "  return { ok: true, type: d.type, json: d.json, stringified: !!d.stringified, truncatedAt: d.truncatedAt || 0, console: __relayConsole, dropped: __relayDropped, ms: Date.now() - __relayStarted };\n"
                + "} catch (e) {\n"
                + "  let message = '', stack = '';\n"
                + "  try { message = String(e && e.message !== undefined ? e.message : e); stack = String((e && e.stack) || ''); } catch (x) { message = '(unprintable error)'; }\n"
                + "  return { ok: false, timedOut: !!(e && e.relayTimeout), message: message, stack: stack, console: __relayConsole, dropped: __relayDropped, ms: Date.now() - __relayStarted };\n"
                + "} finally {\n"
                + "  clearTimeout(__relayTimer);\n"
                + "  for (const m of __relayMethods) { console[m] = __relaySaved[m]; }\n"
                + "}";
    }

    /** One run as the page reported it (iOS {@code AgentEval.Run}). */
    public static final class Run {
        /** The page is no longer at the approved origin; nothing ran. */
        public String originChanged;
        public boolean ok;
        public boolean timedOut;
        public String valueJson;
        public String type = "undefined";
        public boolean stringified;
        /** The value's JSON was cut at the page already (its full length in UTF-16 units). */
        public int truncatedAt;
        public String errorMessage;
        public String errorStack;
        public List<String> console = new ArrayList<String>();
        public int droppedConsole;
        public int durationMs;

        /**
         * From the runtime's answer: {@code {"ok":true,"value":<the wrapper's object>}}, {@code {"ok":false,"error":…}}
         * (the source did not run: a syntax error), or {@code {"ok":false,"error":"timeout"}}.
         */
        public static Run from(JsonElement answer, int timeoutMs) {
            Run run = new Run();
            if (answer == null || !answer.isJsonObject()) {
                run.errorMessage = "the page returned no result";
                return run;
            }
            JsonObject a = answer.getAsJsonObject();
            if (!bool(a, "ok")) {
                String error = string(a, "error");
                if ("timeout".equals(error)) {
                    run.timedOut = true;
                    run.errorMessage = "timed out after " + timeoutMs + " ms";
                } else if ("syntax".equals(error)) {
                    run.errorMessage = "the code is not valid JavaScript (a syntax error); nothing ran";
                    run.errorStack = string(a, "detail");
                } else {
                    run.errorMessage = error != null ? error : "error";
                }
                return run;
            }
            JsonElement v = a.get("value");
            if (v == null || !v.isJsonObject()) {
                run.errorMessage = "the page returned no result";
                return run;
            }
            JsonObject o = v.getAsJsonObject();
            if (o.has("originChanged")) {
                run.originChanged = string(o, "originChanged");
                return run;
            }
            run.ok = bool(o, "ok");
            run.timedOut = bool(o, "timedOut");
            run.valueJson = string(o, "json");
            String type = string(o, "type");
            run.type = type != null ? type : "undefined";
            run.stringified = bool(o, "stringified");
            run.truncatedAt = integer(o, "truncatedAt");
            if (!run.ok) {
                String m = string(o, "message");
                run.errorMessage = m != null ? m : "error";
                run.errorStack = string(o, "stack");
            }
            JsonElement c = o.get("console");
            if (c != null && c.isJsonArray()) {
                for (JsonElement line : c.getAsJsonArray()) {
                    if (line.isJsonPrimitive()) run.console.add(line.getAsString());
                }
            }
            run.droppedConsole = integer(o, "dropped");
            if (o.has("ms")) run.durationMs = integer(o, "ms");
            return run;
        }

        public JsonArray consoleJson() {
            JsonArray a = new JsonArray();
            for (String line : console) a.add(line);
            return a;
        }
    }

    static boolean bool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    static int integer(JsonObject o, String key) {
        JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() ? (int) e.getAsDouble() : 0;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    /** UTF-8 length of a string without encoding it. */
    public static int utf8Length(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) n += 1;
            else if (c < 0x800) n += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else n += 3;
        }
        return n;
    }

    /** The start of {@code s} within {@code maxBytes} of UTF-8, cut at a character boundary. */
    public static String cutUtf8(String s, int maxBytes) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int w;
            int step = 1;
            if (c < 0x80) w = 1;
            else if (c < 0x800) w = 2;
            else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                w = 4;
                step = 2;
            } else w = 3;
            if (n + w > maxBytes) return s.substring(0, i);
            n += w;
            i += step - 1;
        }
        return s;
    }
}
