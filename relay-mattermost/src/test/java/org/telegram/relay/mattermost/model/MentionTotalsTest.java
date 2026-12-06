package org.telegram.relay.mattermost.model;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The Activity tab's Mentions count (docs relay-nav-activity-hub.md §2.1). */
public class MentionTotalsTest {
    private final List<Channel> channels = new ArrayList<>();
    private final Map<String, ChannelMember> members = new HashMap<>();

    private Channel channel(String id, String type, long mentions, long mentionsRoot) {
        Channel c = new Channel();
        c.id = id;
        c.type = type;
        channels.add(c);
        ChannelMember m = new ChannelMember();
        m.channelId = id;
        m.mentionCount = mentions;
        m.mentionCountRoot = mentionsRoot;
        members.put(id, m);
        return c;
    }

    @Test
    public void sumsChannelsOnly() {
        channel("open", Channel.TYPE_OPEN, 2, 1);
        channel("private", Channel.TYPE_PRIVATE, 3, 3);
        channel("dm", Channel.TYPE_DIRECT, 7, 7);
        channel("gm", Channel.TYPE_GROUP, 5, 5);
        assertEquals("DMs and GMs never show a mention badge", 5, MentionTotals.total(channels, members, false));
    }

    @Test
    public void collapsedThreadsUseTheRootCounter() {
        channel("open", Channel.TYPE_OPEN, 4, 1);
        channel("private", Channel.TYPE_PRIVATE, 2, 0);
        assertEquals(1, MentionTotals.total(channels, members, true));
        assertEquals(6, MentionTotals.total(channels, members, false));
    }

    @Test
    public void readOnAnyDeviceClears() {
        channel("open", Channel.TYPE_OPEN, 3, 3);
        assertEquals(3, MentionTotals.total(channels, members, true));
        members.get("open").mentionCount = 0;
        members.get("open").mentionCountRoot = 0;
        assertEquals(0, MentionTotals.total(channels, members, true));
    }

    @Test
    public void archivedMissingMemberAndNegativeCountsAreZero() {
        channel("open", Channel.TYPE_OPEN, 3, 3).deleteAt = 1000;
        channel("gone", Channel.TYPE_OPEN, 4, 4);
        members.remove("gone");
        channel("odd", Channel.TYPE_OPEN, -2, -2);
        assertEquals(0, MentionTotals.total(channels, members, false));
        assertEquals(0, MentionTotals.total(null, members, false));
        assertEquals(0, MentionTotals.channelMentions(null, null, true));
    }

    @Test
    public void saturates() {
        channel("a", Channel.TYPE_OPEN, Long.MAX_VALUE, 0);
        channel("b", Channel.TYPE_OPEN, Integer.MAX_VALUE, 0);
        assertEquals(Integer.MAX_VALUE, MentionTotals.total(channels, members, false));
    }
}
