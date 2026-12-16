package org.telegram.relay.agent;

import org.relaychat.agent.browserkit.TabStrip;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Relay browser UI v4 on Android (docs/relay-browser-ui-v4.md, UI4-1; iOS {@code RelayBrowserUIv4.swift}): a sideways
 * swipe on the browser's title walks the person's own browsers in one stable order ({@link TabStrip}). The other tabs
 * live in Telegram's tab bar ({@link BottomSheetTabs}); a switch minimizes this browser into it (Telegram's own motion)
 * and opens the other one from it. An agent's page (a watched one) takes no swipe; there is no new tab past the last one
 * (Android's browser opens from links and the Browser tile). Main thread.
 */
public final class RelayBrowserTabs {
    private static final TabStrip strip = new TabStrip();
    /** The longest wait for Telegram's minimize to finish before the other tab opens anyway. */
    private static final long SWITCH_WAIT_MS = 1500;

    private RelayBrowserTabs() {
    }

    static String id(ArticleViewer viewer) {
        return "av-" + System.identityHashCode(viewer);
    }

    static boolean own(ArticleViewer viewer) {
        return viewer != null && viewer.relayAgent < 0 && viewer.sheet != null;
    }

    private static BottomSheetTabs tabsView() {
        return LaunchActivity.instance != null ? LaunchActivity.instance.getBottomSheetTabs() : null;
    }

    /** The person's browsers by id (the minimized ones oldest first, then this one) and the strip synced with them. */
    private static Map<String, BottomSheetTabs.WebTabData> sync(ArticleViewer current) {
        Map<String, BottomSheetTabs.WebTabData> byId = new HashMap<>();
        List<String> live = new ArrayList<>();
        BottomSheetTabs tabs = tabsView();
        if (tabs != null) {
            ArrayList<BottomSheetTabs.WebTabData> list = tabs.getTabs();
            for (int i = list.size() - 1; i >= 0; i--) { // the bar puts the newest first
                BottomSheetTabs.WebTabData tab = list.get(i);
                if (tab == null || tab.relayRestore != null || !own(tab.articleViewer) || tab.articleViewer == current) continue;
                String id = id(tab.articleViewer);
                if (byId.put(id, tab) == null) live.add(id);
            }
        }
        if (own(current)) live.add(id(current));
        strip.sync(live);
        return byId;
    }

    public static boolean canSwipe(ArticleViewer viewer) {
        return own(viewer) && !viewer.relayChromeBusy();
    }

    public static boolean hasTab(ArticleViewer viewer, boolean next) {
        if (!own(viewer)) return false;
        Map<String, BottomSheetTabs.WebTabData> byId = sync(viewer);
        String other = strip.neighbor(id(viewer), next ? TabStrip.Direction.NEXT : TabStrip.Direction.PREVIOUS, false, false);
        return other != null && byId.containsKey(other);
    }

    public static void switchTab(ArticleViewer viewer, boolean next) {
        if (!own(viewer)) return;
        Map<String, BottomSheetTabs.WebTabData> byId = sync(viewer);
        String other = strip.neighbor(id(viewer), next ? TabStrip.Direction.NEXT : TabStrip.Direction.PREVIOUS, false, false);
        final BottomSheetTabs.WebTabData target = other != null ? byId.get(other) : null;
        final BottomSheetTabs tabs = tabsView();
        if (target == null || tabs == null) return;
        viewer.sheet.dismiss(true); // into the tab bar, as ⌄ does
        // The other tab opens once Telegram's minimize has finished (review 6: a fixed delay cut its spring short).
        openWhenIdle(tabs, target, System.currentTimeMillis());
    }

    private static void openWhenIdle(BottomSheetTabs tabs, BottomSheetTabs.WebTabData target, long since) {
        AndroidUtilities.runOnUIThread(() -> {
            org.telegram.ui.ActionBar.BottomSheetTabsOverlay overlay = LaunchActivity.instance != null ? LaunchActivity.instance.getBottomSheetTabsOverlay() : null;
            boolean busy = overlay != null && overlay.relayIsAnimating();
            if (busy && System.currentTimeMillis() - since < SWITCH_WAIT_MS) {
                openWhenIdle(tabs, target, since);
                return;
            }
            if (tabs.getTabs().contains(target)) tabs.openTab(target);
        }, 50);
    }
}
