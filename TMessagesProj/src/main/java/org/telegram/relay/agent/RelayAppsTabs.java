package org.telegram.relay.agent;

import org.telegram.ui.Components.glass.GlassTabView;

/**
 * The Apps tab in Relay's tab bar (docs/relay/AGENT-BROWSER.md §4.12): its badge counts the New and Updated apps (opening
 * an app clears its own), and it follows every change of the account's apps. MainTabsActivity calls this (one line each).
 */
public final class RelayAppsTabs {
    private RelayAppsTabs() {
    }

    private static final String[] shown = new String[16];

    /** The badge: how many apps are New or Updated; none at zero. Its content description carries it too. */
    public static void updateBadge(GlassTabView tab, int account, boolean animated) {
        if (tab == null) {
            return;
        }
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        int n = c != null ? c.apps.sync.badgeCount() : 0;
        String badge = n > 0 ? (n > 99 ? "99+" : String.valueOf(n)) : null;
        tab.setCounter(badge, false, animated);
        tab.setContentDescription(badge != null ? "Apps, " + badge + " new or updated" : "Apps");
        if (account >= 0 && account < shown.length) {
            shown[account] = badge != null ? badge : "";
        }
    }

    /** Nav (docs relay-nav-activity-hub.md §1): the same badge on the round Apps button at the end of the bar. */
    public static void updateBadge(org.telegram.relay.nav.RelayAppsButton button, int account, boolean animated) {
        if (button == null) {
            return;
        }
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        int n = c != null ? c.apps.sync.badgeCount() : 0;
        String badge = n > 0 ? (n > 99 ? "99+" : String.valueOf(n)) : null;
        button.setBadge(badge);
        if (account >= 0 && account < shown.length) {
            shown[account] = badge != null ? badge : "";
        }
    }

    /** The badge as last shown (debug state). */
    static String shownBadge(int account) {
        return account >= 0 && account < shown.length && shown[account] != null ? shown[account] : "";
    }

    /** Calls {@code onChange} (main thread) whenever the apps change; the returned token stops it. */
    public static Object watch(final Runnable onChange) {
        RelayApps.Watcher w = new RelayApps.Watcher() {
            @Override
            public void appsChanged(int account) {
                onChange.run();
            }
        };
        RelayApps.addWatcher(w);
        return w;
    }

    public static void unwatch(Object token) {
        if (token instanceof RelayApps.Watcher) {
            RelayApps.removeWatcher((RelayApps.Watcher) token);
        }
    }

    /** The tab bar's labels: which are cut at the current width (the six-tab check, §4.12), with the text size used. */
    static com.google.gson.JsonArray labels(GlassTabView[] tabs) {
        com.google.gson.JsonArray out = new com.google.gson.JsonArray();
        if (tabs == null) return out;
        for (GlassTabView t : tabs) {
            if (t == null || t.getVisibility() != android.view.View.VISIBLE || t.getParent() == null || t.getWidth() == 0) continue;
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("label", t.relayLabel());
            o.addProperty("truncated", t.relayLabelTruncated());
            o.addProperty("widthPx", t.getWidth());
            int[] loc = new int[2];
            t.getLocationOnScreen(loc);
            o.addProperty("x", loc[0]);
            o.addProperty("y", loc[1]);
            o.addProperty("cx", loc[0] + t.getWidth() / 2);
            o.addProperty("cy", loc[1] + t.getHeight() / 2);
            out.add(o);
        }
        return out;
    }
}
