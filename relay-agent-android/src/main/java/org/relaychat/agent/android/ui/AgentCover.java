package org.relaychat.agent.android.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;

/**
 * Over the web content while a command acts on the page (iOS RelayAgentBrowserCover): transparent, it swallows the
 * person's touches so they cannot race the agent, and reports each touch (the bar then shows a hint). The browser's
 * header and the bar are not under it. The agent's own native taps go to the WebView directly, never through it.
 */
public final class AgentCover extends View {
    public interface Listener {
        void onTouched();
    }

    private final Listener listener;
    private int touches;

    public AgentCover(Context context, String botName, Listener listener) {
        super(context);
        this.listener = listener;
        setBackgroundColor(0);
        setClickable(true);
        setFocusable(false);
        setContentDescription(botName + " is working on this page. Tap Take over on the bar to use the page yourself.");
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            touches++;
            if (listener != null) listener.onTouched();
        }
        return true;
    }

    /** Touches it swallowed (debug state). */
    public int touches() {
        return touches;
    }
}
