package org.telegram.relay.agent;

import android.graphics.Rect;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.android.ui.AgentBar;
import org.relaychat.agent.helpers.HiddenPage;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ArticleViewer;

import java.util.concurrent.Callable;

/**
 * A page a bot app's {@code relay.browse} shows the person (docs/relay/AGENT-BROWSER.md §4.6; iOS
 * {@code AgentPersonPage}): Relay's browser opened on the page's current address with the agent bar in hand-over form
 * ("{@code <app>} handed you the page", the reason, Done, Stop), and a check every half second that the browser is
 * still shown. Done closes the browser and the app continues; closing the browser continues too; Stop leaves the
 * browser and answers {@code cancelled}. One at a time per process (the debug remote's {@code person-done} /
 * {@code person-stop} answer {@link #current}).
 */
final class RelayPersonPage implements HiddenPage.Person {
    static final long TICK_MS = 500;

    /** The person page shown now (debug state). */
    static volatile RelayPersonPage current;

    private final RelayAgentCoordinator owner;
    private AgentBar bar;
    private RelayBarPlacement placement;
    private RelayBrowserHost.Page page;
    private volatile String outcome;
    private volatile String barText = "";

    RelayPersonPage(RelayAgentCoordinator owner) {
        this.owner = owner;
    }

    /** A fresh presenter for one call (the coordinator's {@link HiddenPage.Person}). */
    static HiddenPage.Person forAccount(final RelayAgentCoordinator owner) {
        return new HiddenPage.Person() {
            @Override
            public String present(String url, String appId, String appName, String reason, long timeoutMs, AgentCalls.Cancel cancel) {
                return new RelayPersonPage(owner).present(url, appId, appName, reason, timeoutMs, cancel);
            }
        };
    }

    @Override
    public String present(final String url, String appId, final String appName, final String reason, long timeoutMs, AgentCalls.Cancel cancel) {
        if (ApplicationLoader.mainInterfacePaused) return null;
        synchronized (RelayPersonPage.class) {
            if (current != null) return null;
            current = this;
        }
        try {
            org.relaychat.agent.session.AgentHost.BrowserPage opened = owner.screens.openBrowser(url);
            if (!(opened instanceof RelayBrowserHost.Page)) return null;
            page = (RelayBrowserHost.Page) opened;
            long end = android.os.SystemClock.elapsedRealtime() + timeoutMs;
            int missing = 0;
            while (outcome == null) {
                if (cancel.isCancelled()) {
                    finish("cancelled");
                    break;
                }
                if (android.os.SystemClock.elapsedRealtime() > end) {
                    finish("timeout");
                    break;
                }
                Boolean shown = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        boolean on = RelayBrowserHost.shown(page.viewer) && page.viewer.sheet.windowView != null;
                        if (on) attachBar(page.viewer, appName, reason);
                        return on;
                    }
                }, Boolean.TRUE);
                // The sheet takes a moment to come up: two misses in a row after it was up mean it went.
                if (shown != null && !shown) {
                    if (bar != null || ++missing > 10) {
                        finish("closed");
                        break;
                    }
                }
                try {
                    Thread.sleep(TICK_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    finish("cancelled");
                    break;
                }
            }
            return outcome;
        } finally {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    removeBar();
                }
            });
            synchronized (RelayPersonPage.class) {
                if (current == this) current = null;
            }
        }
    }

    /** Main thread: the bar on the browser's window view, 64 dp above the navigation bar (as the agent's bar). */
    private void attachBar(ArticleViewer viewer, String appName, String reason) {
        ViewGroup parent = viewer.sheet.windowView;
        if (bar == null) {
            bar = new AgentBar(parent.getContext(), RelayAgentUi.theme(), new AgentBar.Listener() {
                @Override
                public void onDone() {
                    finish("done");
                }

                @Override
                public void onStop(boolean forget) {
                    finish("stopped");
                }

                @Override
                public void onTakeOver() {
                }

                @Override
                public void onGiveBack() {
                }
            });
            bar.update(appName + " handed you the page", null, reason, "hand_over", false);
            barText = bar.debugText();
        }
        if (bar.getParent() != parent) {
            removeBar();
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
            lp.leftMargin = AndroidUtilities.dp(12);
            lp.rightMargin = AndroidUtilities.dp(12);
            lp.bottomMargin = AndroidUtilities.dp(64) + AndroidUtilities.navigationBarHeight;
            parent.addView(bar, lp);
            // Above the keyboard while the person types, the page ending above the bar (§4.8), as the agent's bar.
            placement = new RelayBarPlacement(bar, parent, viewer);
        }
        bar.bringToFront();
    }

    /** Main thread. */
    private void removeBar() {
        if (placement != null) {
            placement.detach();
            placement = null;
        }
        if (bar != null) AndroidUtilities.removeFromParent(bar);
    }

    /** Ends it: Done also closes the browser (the app continues); Stop and the rest leave it to the person. */
    void finish(String how) {
        synchronized (this) {
            if (outcome != null) return;
            outcome = how;
        }
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                removeBar();
            }
        });
        if (how.equals("done") && page != null) {
            final RelayBrowserHost.Page p = page;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    owner.screens.closePage(p, false);
                }
            }, "person-page-done").start();
        }
    }

    /** The debug state's {@code personPage}: the bar's text and its buttons on screen (for real taps). */
    static JsonObject debugState() {
        final RelayPersonPage p = current;
        JsonObject o = new JsonObject();
        o.addProperty("shown", p != null);
        if (p == null) return o;
        o.addProperty("text", p.barText);
        JsonObject rects = RelayMain.call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject r = new JsonObject();
                AgentBar b = p.bar;
                if (b == null || !b.isAttachedToWindow()) return r;
                for (String name : new String[]{"done", "stop", "bar"}) {
                    Rect rect = b.rectOf(name);
                    if (rect == null) continue;
                    JsonObject e = new JsonObject();
                    e.addProperty("x", rect.left);
                    e.addProperty("y", rect.top);
                    e.addProperty("width", rect.width());
                    e.addProperty("height", rect.height());
                    e.addProperty("cx", rect.centerX());
                    e.addProperty("cy", rect.centerY());
                    r.add(name, e);
                }
                return r;
            }
        }, new JsonObject());
        o.add("rects", rects);
        o.addProperty("barShown", rects.has("done"));
        return o;
    }
}
