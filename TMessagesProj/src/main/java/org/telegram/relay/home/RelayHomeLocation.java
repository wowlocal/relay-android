package org.telegram.relay.home;

import android.content.Context;
import android.os.SystemClock;

import org.relaychat.agent.android.apps.AppLocation;
import org.relaychat.agent.home.HomeCard;
import org.relaychat.agent.home.HomeRows;

/**
 * The phone's location for the Home Screen lists that sort or show by distance (docs/relay-location-widgets.md): a fresh
 * fix when Relay comes to the front and in the widget job (no prompt: the person allows it from the widget's tap, in
 * Relay), then every widget redrawn. The fix stays in the app's preferences ({@link AppLocation#lastFix}).
 */
final class RelayHomeLocation {
    private static final String PREFS = "relay_home_location";
    private static long lastRefresh;

    private RelayHomeLocation() {
    }

    /** The system prompt was shown before (from a widget's tap or an app page: AppLocation keeps the one flag). */
    static boolean askedBefore(Context ctx) {
        return AppLocation.askedBefore(ctx) || ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("asked", false);
    }

    static void markAsked(Context ctx) {
        AppLocation.noteAsked(ctx);
    }

    /** A placed widget's card needs the location. */
    static boolean needed(Context ctx) {
        for (int id : RelayHomeWidgetProvider.placedIds(ctx)) {
            RelayHomeWidgetConfig cfg = RelayHomeWidgetConfig.get(ctx, id);
            if (cfg == null) continue;
            RelayHome home = RelayHome.of(RelayHome.accountOf(cfg.userId, cfg.serverUrl));
            HomeCard card = home != null ? home.store.card(cfg.cardId) : null;
            if (card == null || !"list".equals(card.template)) continue;
            HomeRows rows = HomeRows.parse(card.fields());
            if (rows != null && rows.needsLocation()) return true;
        }
        return false;
    }

    /** A fresh fix (at most every 2 min unless {@code force}) when a placed widget needs it, then the widgets redraw. */
    static void refresh(final Context context, String reason, boolean force) {
        final Context ctx = context.getApplicationContext();
        long now = SystemClock.elapsedRealtime();
        if (!force && lastRefresh != 0 && now - lastRefresh < 120_000) return;
        try {
            if (!needed(ctx)) return;
        } catch (Throwable t) {
            return;
        }
        lastRefresh = now;
        AppLocation.get(ctx).refresh(() -> RelayHomeWidgetProvider.updateAll(ctx, "location (" + reason + ")"));
    }
}
