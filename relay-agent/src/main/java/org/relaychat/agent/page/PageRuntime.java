package org.relaychat.agent.page;

import com.google.gson.JsonElement;

/**
 * One web page as the agent's code reaches it (docs/relay/AGENT-BROWSER.md §4.1, §4.2). Android: {@code ScriptRuntime}
 * on a WebView (main world, random namespace, document-start prelude, foreground watchdog); a {@code CdpRuntime} with a
 * real isolated world could replace it without touching the verbs. Every method blocks the calling thread (never the
 * main thread) until the page answered.
 */
public interface PageRuntime {
    /** The page's scripts' namespace functions: {@code NS.<function>(args…)}; JsonNull for undefined or null. */
    JsonElement call(String function, JsonElement... args) throws PageFrozenException;

    /**
     * The body of an async function run in the page's world (await and return work), in a closure that sees none of
     * the agent's own names; its value is collected by polling (no page-reachable native channel on websites).
     *
     * <p>Answers {@code {"ok":true,"value":<JSON>}}, {@code {"ok":false,"error":"<the rejection>"}},
     * {@code {"ok":false,"error":"syntax"}} when the source did not run at all, or {@code {"ok":false,"error":"timeout"}}
     * when no value came within {@code timeoutMs} of foreground time while the page still answers. When the page does
     * not answer at all by then (a trivial evaluation fails too: the renderer is stuck), the page is frozen and this
     * throws. With {@code expectedOrigin}, the first statement of the evaluated source compares
     * {@code location.origin} with it and, when they differ, answers {@code {"ok":true,"value":{"originChanged":
     * <origin>}}} and stops the source there, before any of {@code functionBody} runs.
     */
    JsonElement evalAsync(String functionBody, long timeoutMs, String expectedOrigin) throws PageFrozenException;

    /** {@link #evalAsync(String, long, String)} without an origin guard. */
    JsonElement evalAsync(String functionBody, long timeoutMs) throws PageFrozenException;

    /** A call timed out: every later call fails at once until the page is closed. */
    boolean isFrozen();

    String url();

    String title();

    boolean isLoading();

    void load(String url);

    boolean canGoBack();

    boolean canGoForward();

    void goBack();

    void goForward();

    void reload();

    /** The visible page as JPEG, at most {@code maxWidth} px wide; null when it cannot be taken. */
    byte[] screenshotJpeg(int maxWidth, int quality);

    /**
     * A trusted tap (a real MotionEvent into the WebView) at a point of the viewport in CSS px, scaled with the visual
     * viewport ({@code vvWidth} CSS px wide, offset {@code vvLeft}, {@code vvTop}); false when the page is not on
     * screen.
     */
    boolean nativeTap(double x, double y, double vvLeft, double vvTop, double vvWidth);

    /** A trusted key (KeyEvent) to the focused element: Enter, Tab, Escape, Backspace, arrows, Space; false if not on screen. */
    boolean nativeKey(String key);

    /** The page's console since it loaded, or null when it has no capture (websites). */
    String[] console();

    /**
     * A command acts on the page from now until {@code false}: the WebView then lets script open windows
     * ({@code setJavaScriptCanOpenWindowsAutomatically}), so a synthetic click on "Continue with Google" opens its popup
     * (docs/relay/AGENT-BROWSER.md §8, D2 after review).
     */
    void setActing(boolean acting);

    /** Whether a WebView of the page is shown to the person (attached and visible), for native input. */
    boolean isOnScreen();

    /**
     * The page's web view was destroyed (its browser closed, e.g. a sign-in popup that closed itself after a click):
     * calls answer at once with nothing; the page is gone, not frozen.
     */
    boolean isGone();

    /**
     * The page is an agent's offscreen page (docs/relay/AGENT-OFFSCREEN.md §3.3): native input reaches it while it is
     * staged, and its WebView never takes the person's focus.
     */
    default boolean isAgentPage() {
        return false;
    }

    /**
     * The agent's page is on the stage now (not watched): nothing on it may present UI, and native taps never go to
     * elements that open Chromium's own pickers (review B5).
     */
    default boolean isHeadless() {
        return false;
    }

    /**
     * Types {@code text} into the page's focused field as a keyboard would (§8): KeyEvents for printable ASCII and
     * Enter, the WebView's own {@code InputConnection.commitText} for any other text. False when it cannot.
     */
    default boolean nativeText(String text) {
        return false;
    }
}
