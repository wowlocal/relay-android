package org.telegram.relay.mattermost.model;

import java.util.Collection;
import java.util.Map;

/**
 * The Activity tab's Mentions count (docs relay-nav-activity-hub.md §2.1; iOS {@code MattermostSyncCore}): the sum of
 * the server's mention counts over the channels that show a mention badge in the chat list. DMs and GMs never show
 * one (Mattermost counts every DM/GM post as a mention), so they are left out; with collapsed reply threads the
 * {@code _root} counter is the badge. It clears when the channel is read on any device (the server's counters).
 */
public final class MentionTotals {
    private MentionTotals() {
    }

    /** One channel's mention badge (0 for DMs, GMs, archived channels and channels the user is not in). */
    public static int channelMentions(Channel channel, ChannelMember member, boolean collapsedThreads) {
        if (channel == null || member == null || channel.isDirect() || channel.isGroup() || channel.isArchived()) {
            return 0;
        }
        long count = collapsedThreads ? member.mentionCountRoot : member.mentionCount;
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, count));
    }

    /** The sum over {@code channels} (members by channel id); saturates at {@link Integer#MAX_VALUE}. */
    public static int total(Collection<Channel> channels, Map<String, ChannelMember> members, boolean collapsedThreads) {
        if (channels == null || members == null) {
            return 0;
        }
        long sum = 0;
        for (Channel channel : channels) {
            if (channel == null) {
                continue;
            }
            sum += channelMentions(channel, members.get(channel.id), collapsedThreads);
        }
        return (int) Math.min(Integer.MAX_VALUE, sum);
    }
}
