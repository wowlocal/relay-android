package org.relaychat.agent.policy;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The switch "Show bot-message banners while browsing": both states. */
public class BotBannersTest {
    @Test
    public void onByDefaultAndStoredAsZeroOrOne() {
        assertTrue("never set = today's behaviour (banners)", BotBanners.showWhileBrowsing(null));
        assertTrue(BotBanners.showWhileBrowsing("1"));
        assertFalse(BotBanners.showWhileBrowsing("0"));
        assertFalse(BotBanners.showWhileBrowsing(" 0 "));
        assertEquals("0", BotBanners.store(false));
        assertTrue(BotBanners.showWhileBrowsing(BotBanners.store(true)));
        assertFalse(BotBanners.showWhileBrowsing(BotBanners.store(false)));
    }

    @Test
    public void onBotMessagesWhileBrowsingStillBanner() {
        // The switch on (the default): a bot's message while the person browses is a banner, as before.
        assertFalse(BotBanners.quiet(true, true, true, true));
    }

    @Test
    public void offBotMessagesWhileBrowsingAreQuiet() {
        assertTrue(BotBanners.quiet(false, true, true, true));
    }

    @Test
    public void offChangesNothingElse() {
        assertFalse("a person's message still banners", BotBanners.quiet(false, true, true, false));
        assertFalse("no browser in front: the chat list or a chat still banners", BotBanners.quiet(false, true, false, true));
        assertFalse("Relay in the background: the system's notification as before", BotBanners.quiet(false, false, true, true));
    }
}
