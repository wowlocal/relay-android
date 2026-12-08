package org.telegram.relay.mattermost.agents;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.relay.mattermost.agents.AgentTurns.ReplyStyle;
import org.telegram.relay.mattermost.agents.BotTopics.Message;
import org.telegram.relay.mattermost.agents.BotTopics.Mode;
import org.telegram.relay.mattermost.agents.BotTopics.ReadState;
import org.telegram.relay.mattermost.agents.BotTopics.TopicKey;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** iOS {@code BotTopicsTests.swift} 1:1 (the first five), then the Android bridge's own pieces. */
public class BotTopicsTest {
    @Test
    public void whichDmsAreForums() {
        assertTrue(BotTopics.isForum(Mode.AUTO, null, ReplyStyle.THREAD, false));
        assertFalse(BotTopics.isForum(Mode.AUTO, null, ReplyStyle.FLAT, true));
        // Unknown style: the stored DM decides, as thread follow does.
        assertTrue(BotTopics.isForum(Mode.AUTO, null, null, true));
        assertFalse(BotTopics.isForum(Mode.AUTO, null, null, false));
        // The debug override wins, a per-bot one over the global one.
        assertTrue(BotTopics.isForum(Mode.ON, null, ReplyStyle.FLAT, false));
        assertFalse(BotTopics.isForum(Mode.OFF, null, ReplyStyle.THREAD, true));
        assertTrue(BotTopics.isForum(Mode.OFF, Mode.ON, null, false));
        assertFalse(BotTopics.isForum(Mode.ON, Mode.OFF, ReplyStyle.THREAD, true));
        assertTrue(BotTopics.isForum(Mode.ON, Mode.AUTO, ReplyStyle.THREAD, false));
    }

    @Test
    public void topicRootsAndThreadIds() {
        // The person's top-level post is a topic at once (user-managed: sending from "New Chat" creates one).
        assertTrue(BotTopics.isTopicRoot(true, false, false));
        // A bot's notification without replies stays in the feed; with replies it is a topic.
        assertFalse(BotTopics.isTopicRoot(false, false, false));
        assertTrue(BotTopics.isTopicRoot(false, true, false));
        assertFalse(BotTopics.isTopicRoot(true, true, true));
        // A slash command posted as text is no topic (unless someone answered in its thread), as iOS.
        assertFalse(BotTopics.isTopicRoot(true, false, false, "/new"));
        assertTrue(BotTopics.isTopicRoot(true, true, false, "/approve always"));
        assertTrue(BotTopics.isTopicRoot(true, false, false, "a/b"));
        assertFalse(BotTopics.isTopicRoot(false, false, false, "/new"));
        // Root: its own local id; reply: its root's; flat: none.
        assertEquals(1 << 30, BotTopics.threadId(0, 1 << 30, true));
        assertEquals(1 << 30, BotTopics.threadId(1 << 30, (1 << 30) + 16, false));
        assertEquals(0, BotTopics.threadId(0, 5, false));
    }

    @Test
    public void titles() {
        // Telegram's own placeholder: the first 16 characters (of the first line here).
        assertEquals("Add Anna to App ", BotTopics.title(null, "Add Anna to App Store Connect", null));
        assertEquals("Hi", BotTopics.title(null, "Hi\nplease look at this", null));
        assertEquals("Short", BotTopics.title("  ", "Short", null));
        assertEquals("Trip to Rome", BotTopics.title("Trip to Rome", "Plan a trip", null));
        assertEquals("invoice-2026-11.", BotTopics.title(null, "", "invoice-2026-11.pdf"));
        assertEquals("New Thread", BotTopics.title(null, "  ", null));
        // Android: a blank first line is skipped (Swift's split drops empty pieces); emoji count as one character.
        assertEquals("Second", BotTopics.title(null, "\n\nSecond", null));
        assertEquals("😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀", BotTopics.title(null, "😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀", null));
        // 16 user-perceived characters: a ZWJ family, a flag, a skin tone and a combining accent are one each, never cut.
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
        String flag = "\uD83C\uDDEE\uD83C\uDDF9";
        String thumb = "\uD83D\uDC4D\uD83C\uDFFD";
        String e = "e\u0301";
        assertEquals("Trip " + flag + " to Rome " + family, BotTopics.title(null, "Trip " + flag + " to Rome " + family + " soon", null));
        assertEquals("abcdefghijklmno" + family, BotTopics.title(null, "abcdefghijklmno" + family + "x", null));
        assertEquals("abcdefghijklmno" + thumb, BotTopics.title(null, "abcdefghijklmno" + thumb + thumb, null));
        assertEquals("abcdefghijklmno" + e, BotTopics.title(null, "abcdefghijklmno" + e + "z", null));
        assertEquals("\u2764\uFE0F", BotTopics.title(null, "\u2764\uFE0F", null));
    }

    @Test
    public void iconColorIsStableAndTelegrams() {
        int a = BotTopics.iconColor("es4rn9kjkjbqxb1inxembof1cc");
        assertEquals(a, BotTopics.iconColor("es4rn9kjkjbqxb1inxembof1cc"));
        boolean known = false;
        for (int c : BotTopics.ICON_COLORS) {
            known |= c == a;
        }
        assertTrue(known);
        Set<Integer> spread = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            spread.add(BotTopics.iconColor("post" + i));
        }
        assertTrue(spread.size() > 3);
    }

    @Test
    public void readState() {
        Message root = new Message(100, 1000, false);
        Message a1 = new Message(116, 2000, true);
        Message a2 = new Message(132, 3000, true);
        Message a2part = new Message(133, 3000, true, true);

        // Not followed: nothing unread, everything read.
        assertEquals(new ReadState(0, 116, 116, 116), BotTopics.readState(Arrays.asList(root, a1), null, null));
        // Viewed after the first answer: the second is unread (its later file part never counts), the view opens after a1.
        assertEquals(new ReadState(1, 116, 133, 133), BotTopics.readState(Arrays.asList(root, a1, a2, a2part), 2500L, null));
        // The server's count wins (replies not stored yet).
        assertEquals(3, BotTopics.readState(Arrays.asList(root, a1), 1500L, 3L).incomingUnreadCount);
        // All read: the read id is the newest message.
        assertEquals(132, BotTopics.readState(Arrays.asList(root, a1, a2), 5000L, 0L).maxIncomingReadId);
        // A bot's topic never viewed: the read id is its root (never ≤ 1, which would open the oldest message).
        Message botRoot = new Message(200, 4000, true);
        Message botReply = new Message(216, 4100, true);
        assertEquals(new ReadState(2, 200, 216, 216), BotTopics.readState(Arrays.asList(botRoot, botReply), 0L, null));
        // Own follow-up after the last view is not unread.
        Message own = new Message(148, 4000, false);
        assertEquals(0, BotTopics.readState(Arrays.asList(root, a1, own), 2500L, null).incomingUnreadCount);
    }

    // MARK: - Android

    @Test
    public void stickyForum() {
        // A thread bot's DM became a forum; one flat turn (style learned flat) keeps the tabs in auto.
        assertTrue(BotTopics.decide(Mode.AUTO, null, ReplyStyle.FLAT, false, true));
        assertFalse(BotTopics.decide(Mode.AUTO, null, ReplyStyle.FLAT, false, false));
        // Only the override turns it off, the global one or the bot's own.
        assertFalse(BotTopics.decide(Mode.OFF, null, ReplyStyle.THREAD, true, true));
        assertFalse(BotTopics.decide(Mode.AUTO, Mode.OFF, ReplyStyle.THREAD, true, true));
        assertTrue(BotTopics.decide(Mode.OFF, Mode.AUTO, ReplyStyle.FLAT, false, true));
        assertTrue(BotTopics.decide(null, null, ReplyStyle.THREAD, false, false));
        // A forum forced by the override is not remembered (back in auto the style decides); an auto one is.
        assertTrue(BotTopics.remembersForum(Mode.AUTO, null, true));
        assertFalse(BotTopics.remembersForum(Mode.ON, null, true));
        assertFalse(BotTopics.remembersForum(Mode.AUTO, Mode.ON, true));
        assertFalse(BotTopics.remembersForum(Mode.AUTO, null, false));
        assertEquals(Mode.ON, Mode.of(" On "));
        assertNull(Mode.of("maybe"));
    }

    @Test
    public void replyHeaders() {
        // A topic's root: in its own topic (Telegram keys topic membership on reply_to.forum_topic + reply_to_top_id).
        BotTopics.ReplyHeader root = BotTopics.replyHeader(0, 1 << 30, true);
        assertEquals(1 << 30, root.topId);
        assertTrue(root.forumTopic);
        // A reply: in its root's topic.
        BotTopics.ReplyHeader reply = BotTopics.replyHeader(1 << 30, (1 << 30) + 16, false);
        assertEquals(1 << 30, reply.topId);
        assertTrue(reply.forumTopic);
        // A bot's notification without replies: no header, "New Chat" only.
        assertNull(BotTopics.replyHeader(0, 77, false));
        assertTrue(BotTopics.isSlashCommand("/help"));
        assertFalse(BotTopics.isSlashCommand("a/b"));
        assertFalse(BotTopics.isSlashCommand(null));
    }

    @Test
    public void sendTargets() {
        // A reply goes under the message it answers; a send in a topic under the topic; a forward into a topic names
        // the topic in the request's top_msg_id only.
        assertEquals(1 << 30 | 32, BotTopics.targetLocalId(1 << 30 | 32, 1 << 30, 0));
        assertEquals(1 << 30, BotTopics.targetLocalId(0, 1 << 30, 0));
        assertEquals(1 << 30, BotTopics.targetLocalId(0, 0, 1 << 30));
        assertEquals(0, BotTopics.targetLocalId(0, 0, 0));
        assertEquals(0, BotTopics.targetLocalId(0, 0, -1));
    }

    @Test
    public void dialogBadgeCountsRootsAndTopics() {
        // Flat bot posts still badge (unread roots), plus each topic's unread replies.
        assertEquals(1 + 2 + 3, BotTopics.dialogUnread(1, Arrays.asList(2, 3, 0, null)));
        assertEquals(0, BotTopics.dialogUnread(-4, Collections.<Integer>emptyList()));
    }

    @Test
    public void topicPages() {
        TopicKey a = new TopicKey(100, 180, 5000);
        TopicKey b = new TopicKey(200, 260, 7000);
        TopicKey c = new TopicKey(300, 300, 6000);
        TopicKey d = new TopicKey(400, 400, 6000);
        List<TopicKey> all = Arrays.asList(a, b, c, d);
        // Newest activity first; equal dates by message id.
        List<TopicKey> first = BotTopics.page(all, 0, 0, 0, 2);
        assertEquals(Arrays.asList(b, d), first);
        // The next page starts after the last one shown.
        TopicKey last = first.get(first.size() - 1);
        assertEquals(Arrays.asList(c, a), BotTopics.page(all, last.topDate, last.topMessageId, last.topicId, 10));
        assertEquals(4, BotTopics.page(all, 0, 0, 0, 0).size());
    }

    @Test
    public void pluginTitles() {
        Map<String, String> titles = BotTopics.parseTitles("{\"channel_id\":\"c1\",\"titles\":{\"r1\":\"Trip to Rome\",\"r2\":\" \",\"r3\":\"Mac\"}}");
        assertEquals(2, titles.size());
        assertEquals("Trip to Rome", titles.get("r1"));
        assertEquals("Mac", titles.get("r3"));
        assertTrue(BotTopics.parseTitles("{\"channel_id\":\"c1\"}").isEmpty());
        assertTrue(BotTopics.parseTitles("").isEmpty());
        assertEquals("{\"title\":\"Trip\"}", BotTopics.titleBody(" Trip "));
        assertEquals("{\"title\":\"\"}", BotTopics.titleBody(null));
    }

    @Test
    public void reenteringABotForumReturnsToTheTopicLastIn() {
        // 2026-12-08: re-entering the DM always selected "New Chat" and the next message started a new topic.
        BotTopics.LastTopics last = new BotTopics.LastTopics();
        assertNull("never open in this session", last.remembered(0, 42));
        assertEquals(0, BotTopics.topicToOpen(true, last.remembered(0, 42), true));
        last.record(0, 42, 1007);
        assertEquals(Long.valueOf(1007), last.remembered(0, 42));
        assertEquals(1007, BotTopics.topicToOpen(true, last.remembered(0, 42), true));
        // Per account and dialog.
        assertNull(last.remembered(1, 42));
        assertNull(last.remembered(0, 43));
        // A message, a thread, a deep link or a notification opens what it names, never the remembered topic.
        assertEquals(0, BotTopics.topicToOpen(false, last.remembered(0, 42), true));
        // A topic that is gone opens "New Chat".
        assertEquals(0, BotTopics.topicToOpen(true, last.remembered(0, 42), false));
        // Last on "New Chat": it stays there.
        last.record(0, 42, 0);
        assertEquals(Long.valueOf(0), last.remembered(0, 42));
        assertEquals(0, BotTopics.topicToOpen(true, last.remembered(0, 42), true));
        // A renumber changes topic ids: forgotten.
        last.record(0, 42, 1009);
        last.forgetDialog(0, 42);
        assertNull(last.remembered(0, 42));
    }

    @Test
    public void unknownSlashCommandsInABotsDmGoOutAsMessages() {
        // 2026-12-08: "/approve" in a bot's DM asked "Unknown command — send as message?".
        assertTrue(BotTopics.sendsUnknownCommandAsMessage(true, true));
        assertFalse("elsewhere the question stays", BotTopics.sendsUnknownCommandAsMessage(true, false));
        assertFalse("a command that failed otherwise is no message", BotTopics.sendsUnknownCommandAsMessage(false, true));
        assertFalse(BotTopics.sendsUnknownCommandAsMessage(false, false));
    }
}
