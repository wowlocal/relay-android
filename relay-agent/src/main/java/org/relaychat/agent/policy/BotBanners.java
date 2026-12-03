package org.relaychat.agent.policy;

/**
 * The owner's switch "Show bot-message banners while browsing" (relay_global {@link #KEY}): when it is off, a new
 * message from a bot account arrives quietly (in the notification shade, without the heads-up banner, sound or
 * vibration) while the person is in Relay with a browser in front of them (their own page or a bot's page they
 * watch). On by default: that is the behaviour before the switch existed (Telegram's in-app notifications).
 */
public final class BotBanners {
    /** The key in Relay's global preferences: absent or anything but "0" = banners shown (the default). */
    public static final String KEY = "bot_banners_browsing";

    private BotBanners() {
    }

    /** The stored value read as the switch: null (never set) and anything but "0" mean on. */
    public static boolean showWhileBrowsing(String stored) {
        return stored == null || !"0".equals(stored.trim());
    }

    /** The value to store for the switch. */
    public static String store(boolean show) {
        return show ? "1" : "0";
    }

    /**
     * Whether this message's notification goes out quietly instead of as a banner: only when the switch is off, the
     * person is in Relay (not in the background), a browser is in front of them, and the sender is a bot.
     */
    public static boolean quiet(boolean showWhileBrowsing, boolean inApp, boolean browserInFront, boolean fromBot) {
        return !showWhileBrowsing && inApp && browserInFront && fromBot;
    }
}
