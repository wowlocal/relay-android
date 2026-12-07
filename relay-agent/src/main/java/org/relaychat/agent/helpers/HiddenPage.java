package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * A page off screen for {@code relay.browse} (docs/relay/AGENT-BROWSER.md §4.6; iOS {@code RelayAppHiddenPage}): on the
 * browser's session ({@code session: 'shared'}) or a throwaway store of its own ({@code 'isolated'}), with the browser's
 * user agent, laid out at the window's size, attached so it is not throttled. Every method blocks the calling helper
 * thread (never the main thread).
 */
public interface HiddenPage {
    /** Loads {@code url}: null when it finished, {@code "timeout"} when it still loads after {@code timeoutMs}, else why it failed. */
    String load(String url, long timeoutMs);

    /** The address it was last asked to load (before redirects), or null. */
    String loadedUrl();

    /** Until the document loaded and the DOM was quiet for 350 ms, at most {@code timeoutMs}. */
    void settle(long timeoutMs);

    /** Whether {@code waitFor} holds now. */
    boolean check(BrowseRequest.WaitFor waitFor, JsonArray args, long timeoutMs);

    /** Gepetto's blockers: {@code login}, {@code captcha}, {@code two_factor}, {@code payment}. */
    List<String> blockers();

    boolean isFrozen();

    boolean isCrashed();

    /** Runs {@code source} (a function's source) as {@code await fn(...args)} in the page's main frame. */
    RunOutcome run(String source, JsonArray args, long timeoutMs);

    String url();

    String title();

    /** The main document's HTTP status (0: unknown). */
    int status();

    /** Frees it (its views go on the main thread); an isolated page's store is deleted with it. */
    void close();

    /** What the challenge probe reads now (main-frame status, the amount of text, its start, a captcha frame); null: unknown. */
    default Challenge.Signals challengeSignals() {
        return null;
    }

    /** The page's visible text ({@code innerText}), at most {@code max} characters ("" when unknown). */
    default String text(int max) {
        return "";
    }

    /** A JPEG of the page as laid out (off screen), or null. */
    default byte[] screenshotJpeg() {
        return null;
    }

    /** What the page logged since it was made ({@code console.*}, uncaught errors): the last 50 {@code {level, text}}. */
    default JsonArray console() {
        return new JsonArray();
    }

    /**
     * The {@code Cookie} header this page's session would send to {@code url} (null: none). Only for the debug report's
     * cookie NAMES: callers keep the names and drop the values at once ({@link BrowseDebug#cookieNames}).
     */
    default String cookieHeader(String url) {
        return null;
    }

    /** The page's user agent, or null. */
    default String userAgent() {
        return null;
    }

    /** The debug state's line for it (in the window, its size). */
    JsonObject debugState();

    /** What {@link #run} gave. */
    final class RunOutcome {
        /** The value as JSON text (made by {@code JSON.stringify} in the page), when it worked. */
        public final String valueJson;
        public final String error;
        public final String message;
        public final String stack;
        /** The page's JavaScript stopped answering. */
        public final boolean frozen;

        private RunOutcome(String valueJson, String error, String message, String stack, boolean frozen) {
            this.valueJson = valueJson;
            this.error = error;
            this.message = message;
            this.stack = stack;
            this.frozen = frozen;
        }

        public static RunOutcome value(String json) {
            return new RunOutcome(json, null, null, null, false);
        }

        public static RunOutcome failed(String code, String message, String stack) {
            return new RunOutcome(null, code, message, stack != null ? stack : "", false);
        }

        public static RunOutcome frozen() {
            return new RunOutcome(null, "timeout", null, null, true);
        }
    }

    /** Makes hidden pages (main-thread work inside); null when Relay has no window for one. */
    interface Factory {
        /** A page on the person's browser session ({@code session: 'shared'}). */
        HiddenPage create(String appId, String key);

        /**
         * A page on {@code session}: {@link BrowseRequest#SHARED} (the browser's store) or {@link BrowseRequest#ISOLATED}
         * (a store of its own, deleted when the page closes). Null when it cannot be made.
         */
        default HiddenPage create(String appId, String key, String session) {
            return BrowseRequest.ISOLATED.equals(session) ? null : create(appId, key);
        }

        /** The platform can give a page a store of its own (Android: the WebView's {@code MULTI_PROFILE}). */
        default boolean isolatedSupported() {
            return false;
        }

        /** Why not, for {@code session_unsupported} (e.g. the WebView's version). */
        default String isolatedUnsupportedReason() {
            return "this device's WebView cannot keep a separate store for a page (no multi-profile support)";
        }
    }

    /**
     * Shows a page to the person in Relay's browser with the bar in hand-over form ("{@code <app>} handed you the
     * page", the reason, Done, Stop) until they tap Done ({@code done}: the browser closes), close the browser
     * ({@code closed}) or tap Stop ({@code stopped}: the browser stays); {@code timeout} after {@code timeoutMs};
     * {@code cancelled} when {@code cancel} says so. Null at once when it cannot be shown (Relay in the background, no
     * window). Blocks the helper thread.
     */
    interface Person {
        String present(String url, String appId, String appName, String reason, long timeoutMs, org.relaychat.agent.agentcalls.AgentCalls.Cancel cancel);
    }
}
