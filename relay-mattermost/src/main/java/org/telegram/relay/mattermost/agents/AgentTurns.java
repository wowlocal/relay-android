package org.telegram.relay.mattermost.agents;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Agent turns in bots' DMs (thread follow, docs/relay/THREAD-FOLLOW.md): which bots answer in threads, when to open
 * the thread, and what the indicators show. Port of iOS {@code MattermostSyncCore/Agents/AgentTurns.swift}; keep the
 * two in step (the JVM tests are a 1:1 port of {@code AgentTurnsTests.swift}).
 *
 * <p>Pure state: the bridge ({@code RelayAgentTurns}) feeds it WebSocket events and acts on its effects. Not
 * thread-safe: use it from one thread (the account's bridge executor). Times are milliseconds of the device's clock
 * (receive time), never the server's {@code create_at}.
 */
public final class AgentTurns {

    /** How a bot answers the person's top-level post in its DM. */
    public enum ReplyStyle {
        /** In a thread under the person's post (Hermes {@code MATTERMOST_REPLY_MODE=thread}). */
        THREAD("thread"),
        /** As top-level posts in the DM. */
        FLAT("flat");

        public final String raw;

        ReplyStyle(String raw) {
            this.raw = raw;
        }

        public static ReplyStyle of(String raw) {
            for (ReplyStyle style : values()) {
                if (style.raw.equals(raw)) {
                    return style;
                }
            }
            return null;
        }
    }

    /** What a turn shows. */
    public enum Phase {
        /** Sent, nothing from the bot yet, within the wait grace. */
        WAITING,
        /** The bot is typing or reporting progress. */
        WORKING,
        /** The bot answered (a post that is not progress) and stopped working. */
        ANSWERED,
        /** Nothing from the bot for the silence window, no answer. */
        SILENT,
        /** The connection is down, or came back without fresh evidence: nothing is shown from memory. */
        UNKNOWN;

        /** The bot is (as far as we know) still on it: the indicators show. */
        public boolean isActive() {
            return this == WAITING || this == WORKING;
        }
    }

    /** What the person's post shows on its replies button. */
    public enum Footer {
        /** "Vitalik is replying…" with a spinner. */
        REPLYING,
        /** "No reply yet" (at 0 replies). */
        NO_REPLY
    }

    /** One turn: the person's top-level post in a bot's DM and what the bot did since. */
    public static final class Turn {
        public final String channelId;
        public final String botUserId;
        public final String rootPostId;
        public final long startedAt;
        /** The last typing event, progress post or progress edit (ms); null: none. */
        Long lastActivityAt;
        /** The first answer post (in the thread, or flat). */
        Long answeredAt;
        /** The last answer post. */
        Long lastAnswerAt;
        /** Bot posts in the root's thread so far. */
        int threadReplyCount;
        /** The answer came flat (into the DM, not the thread). */
        boolean answeredFlat;
        /** The progress post (Hermes edits one post as tools run). */
        String progressPostId;
        /** The thread was asked to open for this turn (once per root). */
        boolean openRequested;
        /** The connection dropped during the turn: only fresh evidence shows it again. */
        boolean needsFreshEvidence;
        /** The person sent it from this device just now (not another device, not a send queued long ago). */
        boolean localSend;
        /** The person's reply in a thread (a follow-up), not a new top-level post: never opens, never teaches "flat". */
        boolean followUp;
        /** The flat answer was committed as the bot's style (once per turn). */
        boolean flatSettled;
        /** The person's reply that made this turn a follow-up (its echo doesn't restart the turn). */
        String followUpPostId;

        Turn(String channelId, String botUserId, String rootPostId, long startedAt) {
            this.channelId = channelId;
            this.botUserId = botUserId;
            this.rootPostId = rootPostId;
            this.startedAt = startedAt;
        }

        public Long lastActivityAt() {
            return lastActivityAt;
        }

        public Long answeredAt() {
            return answeredAt;
        }

        public Long lastAnswerAt() {
            return lastAnswerAt;
        }

        public int threadReplyCount() {
            return threadReplyCount;
        }

        public boolean answeredFlat() {
            return answeredFlat;
        }

        public boolean openRequested() {
            return openRequested;
        }

        public boolean localSend() {
            return localSend;
        }

        public boolean followUp() {
            return followUp;
        }

        public boolean answeredFlatUnsettled() {
            return answeredFlat && !flatSettled && !followUp && threadReplyCount == 0;
        }
    }

    /** Why the thread opens. */
    public enum OpenTrigger {
        /** Right after the person's post was confirmed, for a bot known to answer in threads. */
        SENT,
        /**
         * On the bot's first reply in the thread, for a bot whose style was not known (this device's send, within
         * {@code firstReplyOpenWindow} of it).
         */
        FIRST_REPLY
    }

    /** Something to act on. */
    public static final class Effect {
        public enum Type {
            OPEN_THREAD,
            STYLE_LEARNED,
            /** The bot answered flat while the person's root waited for a thread reply. */
            ANSWERED_FLAT
        }

        public final Type type;
        public final String channelId;
        public final String rootPostId;
        public final OpenTrigger trigger;
        public final String botUserId;
        public final ReplyStyle style;
        public final String answerPostId;

        private Effect(Type type, String channelId, String rootPostId, OpenTrigger trigger, String botUserId, ReplyStyle style, String answerPostId) {
            this.type = type;
            this.channelId = channelId;
            this.rootPostId = rootPostId;
            this.trigger = trigger;
            this.botUserId = botUserId;
            this.style = style;
            this.answerPostId = answerPostId;
        }

        public static Effect openThread(String channelId, String rootPostId, OpenTrigger trigger) {
            return new Effect(Type.OPEN_THREAD, channelId, rootPostId, trigger, null, null, null);
        }

        public static Effect styleLearned(String botUserId, ReplyStyle style) {
            return new Effect(Type.STYLE_LEARNED, null, null, null, botUserId, style, null);
        }

        public static Effect answeredFlat(String channelId, String rootPostId, String answerPostId) {
            return new Effect(Type.ANSWERED_FLAT, channelId, rootPostId, null, null, null, answerPostId);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Effect)) {
                return false;
            }
            Effect e = (Effect) o;
            return type == e.type && Objects.equals(channelId, e.channelId) && Objects.equals(rootPostId, e.rootPostId)
                    && trigger == e.trigger && Objects.equals(botUserId, e.botUserId) && style == e.style
                    && Objects.equals(answerPostId, e.answerPostId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, channelId, rootPostId, trigger, botUserId, style, answerPostId);
        }

        @Override
        public String toString() {
            switch (type) {
                case OPEN_THREAD:
                    return "openThread(" + channelId + ", " + rootPostId + ", " + trigger + ")";
                case STYLE_LEARNED:
                    return "styleLearned(" + botUserId + ", " + style + ")";
                default:
                    return "answeredFlat(" + channelId + ", " + rootPostId + ", " + answerPostId + ")";
            }
        }
    }

    public static final class Timing {
        /** After the send, how long "working" shows before the bot's first sign of life. */
        public long waitGrace = 30_000;
        /** After the bot's last sign of life, how long "working" stays without an answer. */
        public long silence = 30_000;
        /** After an answer, typing within this window is the same turn's typing loop winding down. */
        public long answerSettle = 3_000;
        /** After an answer, how long renewed typing or progress counts as the same turn going on. */
        public long active = 8_000;
        /** A turn's channel typing is attributed to its thread for at most this long. */
        public long mirrorMaxAge = 30 * 60_000L;
        /** A flat bot post counts as the answer to a root only this soon after it. */
        public long flatAnswerWindow = 10 * 60_000L;
        /** The confirmed send opens the thread only this soon after Send (ms on the device's clock). */
        public double openAfterSendCap = 1_500;
        /** The bot's first thread reply opens the thread only this soon after the send. */
        public long firstReplyOpenWindow = 90_000;
    }

    public final Timing timing;
    private final Map<String, ReplyStyle> styles = new HashMap<>();
    /** The newest turn per DM channel. */
    private final Map<String, Turn> turns = new HashMap<>();
    /** The person's recent roots per channel (for thread evidence on older roots). */
    private final Map<String, List<String>> ownRoots = new HashMap<>();

    public AgentTurns() {
        this(Collections.<String, ReplyStyle>emptyMap(), new Timing());
    }

    public AgentTurns(Map<String, ReplyStyle> styles) {
        this(styles, new Timing());
    }

    public AgentTurns(Map<String, ReplyStyle> styles, Timing timing) {
        this.styles.putAll(styles);
        this.timing = timing;
    }

    public ReplyStyle style(String botUserId) {
        return styles.get(botUserId);
    }

    /** The learned styles (a copy, for persisting). */
    public Map<String, ReplyStyle> styles() {
        return new HashMap<>(styles);
    }

    /** A style known from elsewhere (the stored history). */
    public void setStyle(ReplyStyle style, String botUserId) {
        styles.put(botUserId, style);
    }

    public Turn turn(String channelId) {
        return turns.get(channelId);
    }

    /** The current turns (a copy). */
    public List<Turn> turns() {
        return new ArrayList<>(turns.values());
    }

    public List<Effect> ownRootPosted(String channelId, String botUserId, String postId, String message, long at, Double sendElapsedMs) {
        return ownRootPosted(channelId, botUserId, postId, message, at, sendElapsedMs, false);
    }

    /**
     * The person posted top-level in a bot's DM. {@code sendElapsedMs} is the time from Send to the server's
     * confirmation when this device sent it just now (null: another device, a send queued long ago, the echo before
     * the confirmation). Only such sends open the thread: at once (a known thread bot, a text post, a fast
     * confirmation), or on the bot's first thread reply within {@code firstReplyOpenWindow}. A slash command is no turn.
     */
    public List<Effect> ownRootPosted(String channelId, String botUserId, String postId, String message, long at, Double sendElapsedMs, boolean hasFiles) {
        List<Effect> effects = new ArrayList<>();
        if (AgentProgressText.trim(message != null ? message : "", false).startsWith("/")) {
            // A command supersedes the turn before it (the bot's typing now is the command's).
            turns.remove(channelId);
            return effects;
        }
        boolean opensNow = styles.get(botUserId) == ReplyStyle.THREAD && sendElapsedMs != null && sendElapsedMs <= timing.openAfterSendCap && !hasFiles;
        Turn current = turns.get(channelId);
        if (current != null && current.rootPostId.equals(postId)) {
            // The post's echo after its request, or a replay. The echo can come first, before this device's send
            // reports its confirmation: that one still makes it this device's send, and may open the thread.
            if (sendElapsedMs != null) {
                current.localSend = true;
            }
            if (!opensNow || current.openRequested || current.threadReplyCount != 0) {
                return effects;
            }
            current.openRequested = true;
            effects.add(Effect.openThread(channelId, postId, OpenTrigger.SENT));
            return effects;
        }
        List<String> roots = ownRoots.get(channelId);
        if (roots != null && roots.contains(postId)) {
            return effects; // a late echo of an older post: the newer turn stays
        }
        if (roots == null) {
            roots = new ArrayList<>();
            ownRoots.put(channelId, roots);
        }
        roots.add(postId);
        while (roots.size() > 20) {
            roots.remove(0);
        }
        Turn turn = new Turn(channelId, botUserId, postId, at);
        turn.localSend = sendElapsedMs != null;
        if (opensNow) {
            turn.openRequested = true;
            effects.add(Effect.openThread(channelId, postId, OpenTrigger.SENT));
        }
        turns.put(channelId, turn);
        return effects;
    }

    /**
     * The person replied in a thread of the bot's DM (a follow-up in the current thread, or in an older one): that
     * thread becomes the turn, so the bot's typing and "replying…" follow it. Nothing opens (the person is there).
     */
    public void ownReplyPosted(String channelId, String botUserId, String postId, String rootId, long at) {
        Turn previous = turns.get(channelId);
        if (previous != null && postId != null && postId.equals(previous.followUpPostId)) {
            return; // the reply's echo after its request, or a replay
        }
        Turn turn = new Turn(channelId, botUserId, rootId, at);
        turn.openRequested = true;
        turn.followUp = true;
        turn.followUpPostId = postId;
        if (previous != null && previous.rootPostId.equals(rootId)) {
            turn.threadReplyCount = previous.threadReplyCount;
        }
        turns.put(channelId, turn);
    }

    /**
     * A post by the bot in its DM ({@code rootId} empty: top-level). Plugin posts ({@code props.from_plugin}) are not
     * the bot's model talking: the caller leaves them out.
     */
    public List<Effect> botPosted(String channelId, String botUserId, String postId, String rootId, String message, long at) {
        return botPosted(channelId, botUserId, postId, rootId, message, at, false);
    }

    /**
     * {@code isProgress}: the post carries {@code props.relay_progress} (docs/relay-agent-progress.md): it is the
     * progress post whatever its text says (its fallback text, "✓ 14 шагов · 2 мин", reads like an answer).
     */
    public List<Effect> botPosted(String channelId, String botUserId, String postId, String rootId, String message, long at, boolean isProgress) {
        List<Effect> effects = new ArrayList<>();
        AgentProgressText.Kind kind = isProgress ? AgentProgressText.Kind.PROGRESS : AgentProgressText.kind(message);
        if (rootId != null && !rootId.isEmpty()) {
            // A reply under one of the person's roots: the bot answers in threads.
            List<String> roots = ownRoots.get(channelId);
            if (roots != null && roots.contains(rootId)) {
                effects.addAll(learn(botUserId, ReplyStyle.THREAD));
            }
            Turn turn = turns.get(channelId);
            if (turn == null || !turn.rootPostId.equals(rootId) || !turn.botUserId.equals(botUserId)) {
                return effects;
            }
            turn.threadReplyCount += 1;
            turn.answeredFlat = false; // a stray flat post before it was not the answer
            if (turn.threadReplyCount == 1 && !turn.openRequested && turn.localSend && at - turn.startedAt <= timing.firstReplyOpenWindow) {
                turn.openRequested = true;
                effects.add(Effect.openThread(channelId, rootId, OpenTrigger.FIRST_REPLY));
            }
            record(kind, postId, at, turn);
            return effects;
        }
        // Top-level: the answer to the waiting root, when the bot answers flat.
        Turn turn = turns.get(channelId);
        if (turn == null || !turn.botUserId.equals(botUserId) || turn.followUp || at < turn.startedAt || at - turn.startedAt > timing.flatAnswerWindow
                || turn.threadReplyCount != 0) {
            return effects;
        }
        if (kind == AgentProgressText.Kind.ANSWER && turn.answeredAt == null) {
            // The answer came flat (the "replied in the chat" notice, only while the turn has no thread reply). The
            // style becomes flat only when the turn ends that way (settle): one top-level post teaches nothing yet.
            turn.answeredFlat = true;
            effects.add(Effect.answeredFlat(channelId, turn.rootPostId, postId));
        }
        record(kind, postId, at, turn);
        return effects;
    }

    /** An edit of a bot post: the progress post growing is the bot working. */
    public void botEdited(String channelId, String postId, String message, long at) {
        botEdited(channelId, postId, message, at, false);
    }

    /** {@code isProgress} as in {@link #botPosted(String, String, String, String, String, long, boolean)}. */
    public void botEdited(String channelId, String postId, String message, long at, boolean isProgress) {
        Turn turn = turns.get(channelId);
        if (turn == null || !postId.equals(turn.progressPostId) || (!isProgress && AgentProgressText.kind(message) != AgentProgressText.Kind.PROGRESS)) {
            return;
        }
        if (turn.lastAnswerAt != null && at - turn.lastAnswerAt < timing.answerSettle) {
            return; // the progress post's last flush, after the answer
        }
        turn.lastActivityAt = at;
        turn.needsFreshEvidence = false;
    }

    /**
     * The bot's typing in its DM. Returns the root whose thread the typing belongs to when it was sent without a
     * {@code parent_id} (Hermes types in the channel), so it shows in the thread too; null when it doesn't belong.
     */
    public String botTyping(String channelId, String botUserId, String parentId, long at) {
        Turn turn = turns.get(channelId);
        String parent = parentId != null ? parentId : "";
        if (turn == null || !turn.botUserId.equals(botUserId) || !(parent.isEmpty() || parent.equals(turn.rootPostId))) {
            return null;
        }
        if (turn.lastAnswerAt != null && at - turn.lastAnswerAt < timing.answerSettle) {
            return null; // the typing loop of the turn that just answered, winding down
        }
        turn.lastActivityAt = at;
        turn.needsFreshEvidence = false;
        if (turn.answeredFlat || styles.get(botUserId) == ReplyStyle.FLAT || at - turn.startedAt > timing.mirrorMaxAge) {
            return null;
        }
        return parent.isEmpty() ? turn.rootPostId : null;
    }

    /**
     * Commits what ended turns teach: a turn that answered flat and stayed without a thread reply for the silence
     * window after its last answer makes the bot "flat". Called with the indicators' tick.
     */
    public List<Effect> settle(long now) {
        List<Effect> effects = new ArrayList<>();
        for (Turn turn : new ArrayList<>(turns.values())) {
            if (!turn.answeredFlat || turn.flatSettled || turn.followUp || turn.threadReplyCount != 0) {
                continue;
            }
            long last = Math.max(turn.lastAnswerAt != null ? turn.lastAnswerAt : turn.startedAt,
                    turn.lastActivityAt != null ? turn.lastActivityAt : turn.startedAt);
            if (now - last < timing.silence) {
                continue;
            }
            turn.flatSettled = true;
            effects.addAll(learn(turn.botUserId, ReplyStyle.FLAT));
        }
        return effects;
    }

    /** The root was deleted: its turn ends. */
    public void postDeleted(String channelId, String postId) {
        Turn turn = turns.get(channelId);
        if (turn != null && turn.rootPostId.equals(postId)) {
            turns.remove(channelId);
        }
    }

    /** The WebSocket dropped: events may be missed, so turns show nothing until fresh evidence. */
    public void connectionLost() {
        for (Turn turn : turns.values()) {
            turn.needsFreshEvidence = true;
        }
    }

    public Phase phase(String channelId, long now) {
        Turn turn = turns.get(channelId);
        return turn != null ? phase(turn, now) : null;
    }

    public Phase phase(Turn turn, long now) {
        if (turn.needsFreshEvidence) {
            return Phase.UNKNOWN;
        }
        if (turn.lastAnswerAt != null) {
            if (turn.lastActivityAt != null && turn.lastActivityAt > turn.lastAnswerAt && now - turn.lastActivityAt <= timing.active) {
                return Phase.WORKING; // more after an interim answer
            }
            return Phase.ANSWERED;
        }
        if (turn.lastActivityAt == null) {
            return now - turn.startedAt <= timing.waitGrace ? Phase.WAITING : Phase.SILENT;
        }
        return now - turn.lastActivityAt <= timing.silence ? Phase.WORKING : Phase.SILENT;
    }

    /**
     * What the person's post shows (its replies button): "replying" while the bot works, "no reply" when it went silent
     * without a reply. Nothing for a bot that answers flat, and, for a bot whose style isn't known yet, nothing until it
     * shows a sign of life (so bots that never answer leave no trace).
     */
    public Footer footer(Turn turn, long now) {
        ReplyStyle style = styles.get(turn.botUserId);
        if (style == ReplyStyle.FLAT || turn.answeredFlat) {
            return null;
        }
        boolean alive = turn.lastActivityAt != null || turn.threadReplyCount > 0;
        switch (phase(turn, now)) {
            case WORKING:
                return Footer.REPLYING;
            case WAITING:
                return style == ReplyStyle.THREAD ? Footer.REPLYING : null;
            case SILENT:
                return turn.threadReplyCount == 0 && !turn.followUp && (style == ReplyStyle.THREAD || alive) ? Footer.NO_REPLY : null;
            default:
                return null;
        }
    }

    private void record(AgentProgressText.Kind kind, String postId, long at, Turn turn) {
        turn.needsFreshEvidence = false;
        switch (kind) {
            case PROGRESS:
                turn.progressPostId = postId;
                turn.lastActivityAt = at;
                break;
            case TRANSCRIPT:
                turn.lastActivityAt = at;
                break;
            case ANSWER:
                if (turn.answeredAt == null) {
                    turn.answeredAt = at;
                }
                turn.lastAnswerAt = at;
                break;
        }
    }

    private List<Effect> learn(String botUserId, ReplyStyle style) {
        if (styles.get(botUserId) == style) {
            return Collections.emptyList();
        }
        styles.put(botUserId, style);
        return Collections.singletonList(Effect.styleLearned(botUserId, style));
    }
}
