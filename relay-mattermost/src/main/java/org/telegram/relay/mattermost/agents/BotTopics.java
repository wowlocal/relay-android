package org.telegram.relay.mattermost.agents;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bot topics (docs/relay/BOT-TOPICS.md, iOS {@code docs/relay-bot-topics.md}): a DM with a bot that answers in threads is
 * shown as Telegram's bot forum, one topic per Mattermost thread. The decisions here are pure; the Android bridge
 * ({@code RelayBotTopics}) applies them to TL. 1:1 with iOS {@code MattermostSyncCore/Agents/BotTopics.swift}, plus the
 * Android-only pieces the TL bridge needs (sticky forum set, reply header shape, topic paging, the dialog's badge).
 */
public final class BotTopics {
    private BotTopics() {
    }

    /** The debug override ({@code DEBUG_AGENT op=bot-topics}): {@code AUTO} follows the learned reply style. */
    public enum Mode {
        AUTO("auto"),
        /** Every bot DM is a forum. */
        ON("on"),
        /** No bot DM is a forum. */
        OFF("off");

        public final String raw;

        Mode(String raw) {
            this.raw = raw;
        }

        public static Mode of(String raw) {
            if (raw == null) {
                return null;
            }
            for (Mode o : values()) {
                if (o.raw.equalsIgnoreCase(raw.trim())) {
                    return o;
                }
            }
            return null;
        }
    }

    /** Telegram's six topic icon colours ({@code ForumCreateTopicScreen.iconColors}). */
    public static final int[] ICON_COLORS = {0x6FB9F0, 0xFFD67E, 0xCB86DB, 0x8EEE98, 0xFF93B2, 0xFB6F5F};

    /** Telegram's placeholder length (the first 16 characters of the text). */
    public static final int PLACEHOLDER_LENGTH = 16;

    /** The title when the root has neither text nor a file. */
    public static final String NEW_THREAD = "New Thread";

    /**
     * Whether the DM with a bot is shown as a forum: the override, else a bot whose learned style is thread, else
     * (style unknown) the stored DM's evidence (a bot reply in the thread of an own post).
     */
    public static boolean isForum(Mode override, Mode perBot, AgentTurns.ReplyStyle style, boolean storedThreadEvidence) {
        Mode effective = perBot != null ? perBot : (override != null ? override : Mode.AUTO);
        switch (effective) {
            case ON:
                return true;
            case OFF:
                return false;
            default:
                if (style == AgentTurns.ReplyStyle.THREAD) {
                    return true;
                }
                if (style == AgentTurns.ReplyStyle.FLAT) {
                    return false;
                }
                return storedThreadEvidence;
        }
    }

    /**
     * {@link #isForum} with the sticky rule (iOS: the forum peers kept in the sync state): a DM that was a forum stays
     * one in {@code AUTO} (a single flat turn must not take the tabs away); only the override turns it off.
     */
    public static boolean decide(Mode override, Mode perBot, AgentTurns.ReplyStyle style, boolean storedThreadEvidence, boolean wasForum) {
        Mode effective = perBot != null ? perBot : (override != null ? override : Mode.AUTO);
        if (effective == Mode.AUTO && wasForum) {
            return true;
        }
        return isForum(override, perBot, style, storedThreadEvidence);
    }

    /**
     * Whether a top-level post of a forum DM is a topic root: every top-level post of the person, and every top-level
     * post (of the bot) that has replies. A bot's top-level post without replies (a notification, cron output) stays
     * outside topics, in the "New Chat" feed.
     */
    public static boolean isTopicRoot(boolean isOwn, boolean hasReplies, boolean isSystem) {
        return isTopicRoot(isOwn, hasReplies, isSystem, "");
    }

    /**
     * {@link #isTopicRoot(boolean, boolean, boolean)} with the post's text (iOS {@code isTopicRoot(isOwn:hasReplies:
     * isSystem:text:)}): the person's slash command posted as text (one the server doesn't know, e.g. Hermes' /new) is no
     * topic, unless someone answered in its thread.
     */
    public static boolean isTopicRoot(boolean isOwn, boolean hasReplies, boolean isSystem, String text) {
        if (isSystem) {
            return false;
        }
        if (isOwn && !hasReplies && isSlashCommand(text)) {
            return false;
        }
        return isOwn || hasReplies;
    }

    /**
     * The local message a send or forward goes under (its thread's root is looked up from it): the replied-to message,
     * else the reply header's {@code top_msg_id}, else the request's own {@code top_msg_id} (a forward into a topic
     * names the topic only there). 0: a top-level post.
     */
    public static int targetLocalId(int replyToMsgId, int replyTopMsgId, int requestTopMsgId) {
        if (replyToMsgId != 0) {
            return replyToMsgId;
        }
        if (replyTopMsgId != 0) {
            return replyTopMsgId;
        }
        return Math.max(0, requestTopMsgId);
    }

    /** A slash command ("/…"): sent from "New Chat" it goes out top-level and never becomes a topic. */
    public static boolean isSlashCommand(String text) {
        return text != null && text.startsWith("/");
    }

    /**
     * A slash command the server does not know ({@code api.command.execute_command.not_found.app_error}) in a DM with a
     * bot goes out as a plain message, without the "Unknown command" question (2026-12-08: Hermes bots read
     * {@code /approve}, {@code /deny}, {@code /stop}, {@code /new} … as messages). Elsewhere the question stays; a command
     * the server ran, or one that failed otherwise, is never sent as text.
     */
    public static boolean sendsUnknownCommandAsMessage(boolean notFound, boolean directWithBot) {
        return notFound && directWithBot;
    }

    /**
     * Where the person last was in each bot forum DM (2026-12-08: re-entering the DM always selected "New Chat", so the
     * next message started a new topic by mistake): account + dialog → topic id, 0 for "New Chat". For the app session
     * (topic ids are local message ids, which a renumber changes: {@link #forgetDialog}).
     */
    public static final class LastTopics {
        private final Map<String, Long> topics = new HashMap<>();

        private static String key(int account, long dialogId) {
            return account + ":" + dialogId;
        }

        /** The person is in {@code topicId} (0: "New Chat") of the DM now, or left it there. */
        public synchronized void record(int account, long dialogId, long topicId) {
            if (dialogId == 0) return;
            topics.put(key(account, dialogId), Math.max(0, topicId));
        }

        /** The topic last in (0: "New Chat"), or null when the DM was not open in this session. */
        public synchronized Long remembered(int account, long dialogId) {
            return topics.get(key(account, dialogId));
        }

        /** The DM's topic ids changed (a renumber): nothing is remembered for it. */
        public synchronized void forgetDialog(int account, long dialogId) {
            topics.remove(key(account, dialogId));
        }
    }

    /**
     * The topic a bot forum DM opens on: the one the person was last in when the DM is opened plainly (the chat list,
     * a profile, the Apps pill; not a message, a thread, a deep link or a notification), else "New Chat" (0). A
     * remembered topic that no longer exists ({@code exists} false) opens "New Chat".
     */
    public static long topicToOpen(boolean plainOpen, Long remembered, boolean exists) {
        if (!plainOpen || remembered == null || remembered <= 0 || !exists) return 0;
        return remembered;
    }

    /** The thread id of a message in a forum DM: a reply's root's local id, a topic root's own, else none (0). */
    public static int threadId(int rootLocalId, int ownLocalId, boolean isTopicRoot) {
        if (rootLocalId != 0) {
            return rootLocalId;
        }
        return isTopicRoot ? ownLocalId : 0;
    }

    /**
     * The reply header a message of a forum DM carries (Telegram: a message is in a topic only with
     * {@code reply_to.forum_topic}): {@code reply_to_top_id} = the thread id, no {@code reply_to_msg_id} (Relay's
     * collapsed threads never quote the root, and Telegram hides the quote of a topic's own message anyway). Null: no
     * header (a flat post outside topics).
     */
    public static ReplyHeader replyHeader(int rootLocalId, int ownLocalId, boolean isTopicRoot) {
        int thread = threadId(rootLocalId, ownLocalId, isTopicRoot);
        return thread == 0 ? null : new ReplyHeader(thread, true);
    }

    /** The shape of a TL {@code messageReplyHeader} the bridge writes. */
    public static final class ReplyHeader {
        public final int topId;
        public final boolean forumTopic;

        ReplyHeader(int topId, boolean forumTopic) {
            this.topId = topId;
            this.forumTopic = forumTopic;
        }
    }

    /**
     * The topic's title: the stored one (the bot's or the person's), else Telegram's placeholder (the first 16
     * characters of the root's first line), else the first file's name, else "New Thread".
     */
    public static String title(String stored, String rootText, String fileName) {
        if (stored != null && !stored.trim().isEmpty()) {
            return stored.trim();
        }
        String firstLine = "";
        if (rootText != null) {
            for (String line : rootText.split("\\r?\\n|\\r")) {
                if (!line.isEmpty()) {
                    firstLine = line;
                    break;
                }
            }
        }
        String cleaned = firstLine.trim();
        if (!cleaned.isEmpty()) {
            return prefix(cleaned, PLACEHOLDER_LENGTH);
        }
        if (fileName != null && !fileName.isEmpty()) {
            return prefix(fileName, PLACEHOLDER_LENGTH);
        }
        return NEW_THREAD;
    }

    /**
     * The first {@code n} user-perceived characters (grapheme clusters, as Swift's {@code String.prefix}): an emoji with
     * modifiers, a ZWJ sequence, a flag or a letter with combining marks is never cut. Own segmentation (the JVM's
     * {@code BreakIterator} and Android's ICU one differ on emoji sequences).
     */
    static String prefix(String s, int n) {
        int clusters = 0;
        int i = 0;
        while (i < s.length()) {
            if (clusters == n) {
                return s.substring(0, i);
            }
            i = nextCluster(s, i);
            clusters++;
        }
        return s;
    }

    /** The end of the grapheme cluster starting at {@code start} (extended clusters, the cases text titles meet). */
    static int nextCluster(String s, int start) {
        int cp = s.codePointAt(start);
        int i = start + Character.charCount(cp);
        if (cp == '\r' && i < s.length() && s.charAt(i) == '\n') {
            return i + 1;
        }
        if (isRegionalIndicator(cp)) {
            // A flag is a pair of regional indicators.
            if (i < s.length() && isRegionalIndicator(s.codePointAt(i))) {
                i += Character.charCount(s.codePointAt(i));
            }
            return i;
        }
        while (i < s.length()) {
            int next = s.codePointAt(i);
            if (isExtend(next)) {
                i += Character.charCount(next);
            } else if (next == 0x200D && i + 1 < s.length()) {
                // ZWJ joins the next pictograph into this cluster.
                i += 1;
                i += Character.charCount(s.codePointAt(i));
            } else {
                break;
            }
        }
        return i;
    }

    private static boolean isRegionalIndicator(int cp) {
        return cp >= 0x1F1E6 && cp <= 0x1F1FF;
    }

    private static boolean isExtend(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK || type == Character.COMBINING_SPACING_MARK
                || cp >= 0xFE00 && cp <= 0xFE0F // variation selectors
                || cp >= 0x1F3FB && cp <= 0x1F3FF // skin tones
                || cp >= 0xE0020 && cp <= 0xE007F; // tags (subdivision flags)
    }

    /**
     * Whether the override forces the decision (on or off) rather than the learned style: a forced forum is not
     * remembered as sticky (iOS), so returning to auto decides by the style again.
     */
    public static boolean remembersForum(Mode override, Mode perBot, boolean forum) {
        Mode effective = perBot != null ? perBot : (override != null ? override : Mode.AUTO);
        return effective == Mode.AUTO && forum;
    }

    /** A stable icon colour for a topic, from its root post id (FNV-1a 32 over UTF-8, as iOS). */
    public static int iconColor(String rootPostId) {
        int hash = 0x811C9DC5; // 2166136261
        for (byte b : rootPostId.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xFF)) * 16777619;
        }
        long unsigned = hash & 0xFFFFFFFFL;
        return ICON_COLORS[(int) (unsigned % ICON_COLORS.length)];
    }

    /** A stored message of a topic (the root or a reply), as the read state needs it. */
    public static final class Message {
        public final int localId;
        public final long createAt;
        public final boolean isIncoming;
        /** A part after the first of a multi-file post ({@code <post id>#NN}): never counted. */
        public final boolean isLaterPart;

        public Message(int localId, long createAt, boolean isIncoming) {
            this(localId, createAt, isIncoming, false);
        }

        public Message(int localId, long createAt, boolean isIncoming, boolean isLaterPart) {
            this.localId = localId;
            this.createAt = createAt;
            this.isIncoming = isIncoming;
            this.isLaterPart = isLaterPart;
        }
    }

    /** What a topic's record says about reading. */
    public static final class ReadState {
        public final int incomingUnreadCount;
        public final int maxIncomingReadId;
        public final int maxKnownMessageId;
        public final int maxOutgoingReadId;

        public ReadState(int incomingUnreadCount, int maxIncomingReadId, int maxKnownMessageId, int maxOutgoingReadId) {
            this.incomingUnreadCount = incomingUnreadCount;
            this.maxIncomingReadId = maxIncomingReadId;
            this.maxKnownMessageId = maxKnownMessageId;
            this.maxOutgoingReadId = maxOutgoingReadId;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ReadState)) {
                return false;
            }
            ReadState r = (ReadState) o;
            return incomingUnreadCount == r.incomingUnreadCount && maxIncomingReadId == r.maxIncomingReadId
                    && maxKnownMessageId == r.maxKnownMessageId && maxOutgoingReadId == r.maxOutgoingReadId;
        }

        @Override
        public int hashCode() {
            return ((incomingUnreadCount * 31 + maxIncomingReadId) * 31 + maxKnownMessageId) * 31 + maxOutgoingReadId;
        }

        @Override
        public String toString() {
            return "ReadState{unread=" + incomingUnreadCount + ", read=" + maxIncomingReadId + ", known=" + maxKnownMessageId
                    + ", out=" + maxOutgoingReadId + "}";
        }
    }

    /**
     * The topic's read state from its stored messages and the server's thread ({@code last_viewed_at},
     * {@code unread_replies}).
     *
     * @param lastViewedAt null when the person doesn't follow the thread (then everything stored counts as read, as
     *                     Mattermost has no unread replies for it)
     * @param serverUnread the server's {@code unread_replies} (it counts replies not stored yet too); null: count the
     *                     stored incoming messages after {@code lastViewedAt}
     */
    public static ReadState readState(List<Message> messages, Long lastViewedAt, Long serverUnread) {
        List<Message> sorted = new ArrayList<>(messages);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.localId, b.localId));
        int maxKnown = sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1).localId;
        if (lastViewedAt == null) {
            return new ReadState(0, maxKnown, maxKnown, maxKnown);
        }
        int maxRead = 0;
        int storedUnread = 0;
        for (Message message : sorted) {
            if (message.createAt <= lastViewedAt || !message.isIncoming) {
                if (message.createAt <= lastViewedAt) {
                    maxRead = Math.max(maxRead, message.localId);
                }
            } else if (!message.isLaterPart) {
                storedUnread++;
            }
        }
        int unread = storedUnread;
        if (serverUnread != null) {
            unread = (int) Math.max(0, Math.min(Integer.MAX_VALUE, serverUnread));
        }
        if (unread == 0) {
            maxRead = maxKnown;
        } else if (maxRead == 0 && !sorted.isEmpty()) {
            // Nothing read yet (a bot's topic seen for the first time): the root counts as read (never ≤ 1, which
            // would open the oldest message), unread starts after it (iOS, Fable review).
            maxRead = sorted.get(0).localId;
        }
        return new ReadState(unread, maxRead, maxKnown, maxKnown);
    }

    // MARK: - Android: the chat list badge, topic paging, titles from the server plugin

    /**
     * The forum DM's chat list badge, as a normal DM counts it: its unread root posts (Mattermost's {@code _root}
     * counters, so flat bot posts still badge) plus the unread replies of its topics.
     */
    public static int dialogUnread(long unreadRoots, List<Integer> topicUnread) {
        long total = Math.max(0, unreadRoots);
        for (Integer n : topicUnread) {
            if (n != null && n > 0) {
                total += n;
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /** One topic as {@code messages.getForumTopics} pages them: its id and newest message. */
    public static class TopicKey {
        public final int topicId;
        public final int topMessageId;
        /** The newest message's date, seconds. */
        public final int topDate;

        public TopicKey(int topicId, int topMessageId, int topDate) {
            this.topicId = topicId;
            this.topMessageId = topMessageId;
            this.topDate = topDate;
        }
    }

    /**
     * A page of {@code messages.getForumTopics}: newest activity first (date, then message id, then topic id), after
     * the offset ({@code offset_date}/{@code offset_id}/{@code offset_topic} of the last topic shown; all 0 = from the
     * newest), at most {@code limit} (≤ 0: 100).
     */
    public static <T extends TopicKey> List<T> page(List<T> topics, int offsetDate, int offsetId, int offsetTopic, int limit) {
        List<T> sorted = new ArrayList<>(topics);
        Collections.sort(sorted, (a, b) -> {
            if (a.topDate != b.topDate) {
                return Integer.compare(b.topDate, a.topDate);
            }
            if (a.topMessageId != b.topMessageId) {
                return Integer.compare(b.topMessageId, a.topMessageId);
            }
            return Integer.compare(b.topicId, a.topicId);
        });
        boolean fromStart = offsetDate == 0 && offsetId == 0 && offsetTopic == 0;
        List<T> out = new ArrayList<>();
        int max = limit > 0 ? limit : 100;
        for (T t : sorted) {
            if (!fromStart && !isOlder(t, offsetDate, offsetId, offsetTopic)) {
                continue;
            }
            out.add(t);
            if (out.size() >= max) {
                break;
            }
        }
        return out;
    }

    private static boolean isOlder(TopicKey t, int offsetDate, int offsetId, int offsetTopic) {
        if (offsetDate != 0 && t.topDate != offsetDate) {
            return t.topDate < offsetDate;
        }
        if (offsetId != 0 && t.topMessageId != offsetId) {
            return t.topMessageId < offsetId;
        }
        return offsetTopic == 0 || t.topicId < offsetTopic;
    }

    /**
     * The server plugin's {@code GET /plugins/org.relaychat.browser/v2/topics?channel_id=…} answer
     * ({@code {channel_id, titles: {root_id: title}}}) as root id → title (empty titles dropped).
     */
    public static Map<String, String> parseTitles(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.isEmpty()) {
            return out;
        }
        JsonElement root = JsonParser.parseString(json);
        if (!root.isJsonObject()) {
            return out;
        }
        JsonElement titles = root.getAsJsonObject().get("titles");
        if (titles == null || !titles.isJsonObject()) {
            return out;
        }
        for (Map.Entry<String, JsonElement> e : titles.getAsJsonObject().entrySet()) {
            if (e.getValue() != null && e.getValue().isJsonPrimitive()) {
                String title = e.getValue().getAsString().trim();
                if (!title.isEmpty()) {
                    out.put(e.getKey(), title);
                }
            }
        }
        return out;
    }

    /** The live event {@code custom_org.relaychat.browser_topic_title}. */
    public static final String TITLE_EVENT = "custom_org.relaychat.browser_topic_title";

    /** The body of {@code PUT /plugins/org.relaychat.browser/v2/topics/{root_id}}. */
    public static String titleBody(String title) {
        JsonObject body = new JsonObject();
        body.addProperty("title", title == null ? "" : title.trim());
        return body.toString();
    }
}
