package org.telegram.relay.agent;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonObject;

import org.relaychat.agent.policy.BotBanners;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.account.RelayDatabase;
import org.telegram.relay.mattermost.model.User;

import java.util.concurrent.Callable;

/**
 * The owner's switch "Show bot-message banners while browsing" ({@link BotBanners}): Settings › Notifications ›
 * In-app notifications, or the debug remote's {@code op=bot-banners on=0|1}. On (the default) nothing changes. Off: a
 * bot's new message while the person has a browser in front of them in Relay (their own page, or a bot's page they
 * watch) is posted without its banner ({@code NotificationsController}'s {@code notifyDisabled}: the silent channel,
 * no sound, no heads-up; it is still in the shade and counted).
 */
public final class RelayBotBanners {
    private static final String PREFS = "relay_global";

    private static volatile int quietCount;
    private static volatile int bannerCount;
    private static volatile String last = "";

    private RelayBotBanners() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean showWhileBrowsing() {
        return BotBanners.showWhileBrowsing(prefs().getString(BotBanners.KEY, null));
    }

    public static void setShowWhileBrowsing(boolean show) {
        prefs().edit().putString(BotBanners.KEY, BotBanners.store(show)).apply();
    }

    /**
     * NotificationsController (its queue): whether the notification for {@code message} goes out without a banner.
     * With the switch on (the default) this returns false at once, so today's path does no lookups.
     */
    public static boolean quietWhileBrowsing(int account, MessageObject message, boolean inApp) {
        if (message == null || message.messageOwner == null || message.isOutOwner()) {
            return false;
        }
        boolean show = showWhileBrowsing();
        boolean fromBot = !show && fromBot(account, message);
        boolean browser = !show && fromBot && inApp && browserInFront(account);
        boolean quiet = BotBanners.quiet(show, inApp, browser, fromBot);
        if (fromBot || show) {
            if (quiet) quietCount++;
            else bannerCount++;
            last = "msg " + message.getId() + (show ? ": switch on (nothing looked up)" : ": switch off, inApp=" + inApp + " browser=" + browser
                    + " fromBot=" + fromBot) + " -> " + (quiet ? "quiet" : "banner");
        }
        return quiet;
    }

    private static boolean fromBot(int account, MessageObject message) {
        try {
            long tlId = message.getFromChatId();
            if (tlId <= 0) return false;
            RelayAccount a = RelayAccount.get(account);
            if (a == null) return false;
            String mmId = a.db().mmId(RelayDatabase.KIND_USER, tlId);
            if (mmId == null) return false;
            User user = a.cachedUser(mmId);
            return user != null && user.isBot;
        } catch (Throwable t) {
            return false;
        }
    }

    /** A browser of this account is in front of the person (shown, or a bot's page they watch). */
    static boolean browserInFront(final int account) {
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
                return c != null && c.screens.shownViewer() != null;
            }
        }, Boolean.FALSE, 500);
        return shown != null && shown;
    }

    /** The debug remote's state. */
    static JsonObject debugState(int account) {
        JsonObject o = new JsonObject();
        o.addProperty("showWhileBrowsing", showWhileBrowsing());
        o.addProperty("browserInFront", browserInFront(account));
        o.addProperty("quiet", quietCount);
        o.addProperty("banner", bannerCount);
        o.addProperty("last", last);
        return o;
    }
}
