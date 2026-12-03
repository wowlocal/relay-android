package org.telegram.relay.agent;

import android.content.Context;
import android.view.View;
import android.view.inputmethod.InputMethodManager;

import org.telegram.ui.web.BotWebViewContainer;

/**
 * The WebView of an agent's offscreen page (docs/relay/AGENT-OFFSCREEN.md §3.3): Telegram's browser WebView, created by
 * {@code BotWebViewContainer.setupWebView} when its ArticleViewer carries {@code relayAgent}.
 *
 * <ul>
 * <li>Non-focusable from creation (pass 2 (d): a focusable WebView raised the person's keyboard on the agent's first
 * native tap, took their composer's focus, and their next keys went into the hidden page). The agent still types
 * (KeyEvents, {@code InputConnection.commitText}).</li>
 * <li>{@link #setForceVisible}: Chromium is told the view is visible while it is not (Relay in the background), so a
 * working page is not throttled (pass 2: timers 10/s for 120 s with the screen locked). Off by default; O3's
 * keep-awake turns it on while a run works.</li>
 * <li>Autofill excluded and sound effects off while the bot drives (review B5): a tap by the agent never brings up the
 * person's autofill or plays a click.</li>
 * </ul>
 */
public final class RelayAgentWebView extends BotWebViewContainer.MyWebView {
    private boolean forceVisible;
    private boolean personFocus;
    /** Released to the person (Stop while watched, §3.8): an ordinary page of theirs from now on. */
    private boolean personsPage;

    public RelayAgentWebView(Context context) {
        super(context, false, 0);
        setFocusable(false);
        setFocusableInTouchMode(false);
        botDrives(true);
    }

    /** Whether Chromium is told this view is visible whatever its window does (per instance). */
    public void setForceVisible(boolean on) {
        if (forceVisible == on) return;
        forceVisible = on;
        // Tell Chromium now (the probe set it before going to the background; O0 measures toggling while hidden).
        onWindowVisibilityChanged(getWindowVisibility());
        onVisibilityChanged(this, getVisibility());
    }

    public boolean isForceVisible() {
        return forceVisible;
    }

    /**
     * Measured (O0, dialog hosting): a window leaving touch mode restores its default focus through every descendant,
     * and WebView.requestFocus lets Chromium focus the page's first field (and scroll to it) even though the view
     * itself refuses focus. A non-focusable agent page never gets there.
     */
    @Override
    public boolean requestFocus(int direction, android.graphics.Rect previouslyFocusedRect) {
        if (!personFocus) return false;
        return super.requestFocus(direction, previouslyFocusedRect);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(forceVisible ? View.VISIBLE : visibility);
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, forceVisible ? View.VISIBLE : visibility);
    }

    /**
     * The person has the page (Take over, a hand-over, or the page became theirs): focusable, so their keyboard types
     * into it. Off: focus cleared and the IME hidden <b>before</b> it becomes non-focusable again (the other order leaves
     * the IME attached, pass 2 (d)).
     */
    public void setPersonFocus(boolean on) {
        if (personFocus == on) return;
        personFocus = on;
        if (on) {
            focusedWhilePerson = false;
            setFocusable(true);
            setFocusableInTouchMode(true);
            botDrives(false);
        } else {
            boolean had = hasFocus();
            clearFocus();
            if (had || isFocused()) {
                InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && getWindowToken() != null) imm.hideSoftInputFromWindow(getWindowToken(), 0);
            }
            setFocusable(false);
            setFocusableInTouchMode(false);
            botDrives(true);
            // Measured (O0, WebView 133): after a native focus and its loss, Chromium keeps the page blurred
            // (document.hasFocus() false) and drops commitText; a fresh non-focusable WebView is "focused" for Chromium.
            // Tell Chromium so again; Android focus stays where it is (this view is not focusable, so the IME does not
            // move: checked by the 1b run after a take-over).
            // Only after the person's own native focus (a take-over, a hand-over's typing): replayed on a view that
            // never had it (a hand-over Done while staged or not typed into), View.onFocusChanged(true) broke the
            // window's Back with the composer's keyboard up: one Back hid the keyboard and closed the chat (O2,
            // measured on emulator-5554, WebView 124).
            if (focusedWhilePerson) onFocusChanged(true, View.FOCUS_DOWN, null);
            focusedWhilePerson = false;
        }
    }

    /** The view had native focus while the person had the page (Chromium blurs the page when it loses it). */
    private boolean focusedWhilePerson;

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
        if (gainFocus && personFocus) focusedWhilePerson = true;
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
    }

    public boolean hasPersonFocus() {
        return personFocus;
    }

    /**
     * The page became the person's ordinary browser (released while watched). Until then the WebView is an agent's page
     * even after its stage entry is gone (closed, its destroy deferred up to 2.5 s): the gates stay closed (independent
     * review, minor "gates fail open").
     */
    public void setPersonsPage() {
        personsPage = true;
    }

    public boolean isPersonsPage() {
        return personsPage;
    }

    private void botDrives(boolean bot) {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            setImportantForAutofill(bot ? View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS : View.IMPORTANT_FOR_AUTOFILL_AUTO);
        }
        setSoundEffectsEnabled(!bot);
    }
}
