package org.telegram.relay.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.PostsQuery;
import org.telegram.relay.mattermost.agents.AgentProgressBlock;
import org.telegram.relay.mattermost.agents.AgentTurns;
import org.telegram.relay.mattermost.agents.AgentTurns.Effect;
import org.telegram.relay.mattermost.agents.AgentTurns.Phase;
import org.telegram.relay.mattermost.agents.AgentTurns.ReplyStyle;
import org.telegram.relay.mattermost.agents.AgentTurns.Turn;
import org.telegram.relay.mattermost.model.Channel;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.relay.mattermost.model.PostList;
import org.telegram.relay.mattermost.model.User;
import org.telegram.relay.mattermost.ws.WebSocketEvent;
import org.telegram.relay.ui.RelayThreadFollow;
import org.telegram.relay.ui.RelayThreadFollow.FooterState;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Thread follow (docs/relay/THREAD-FOLLOW.md): agent turns in bots' DMs, the bridge side. Port of iOS
 * {@code MattermostSync/Sources/Sync/AgentThreadFollow.swift}: feeds the pure state ({@link AgentTurns},
 * relay-mattermost) with the live path's events and acts on its effects.
 *
 * <ul>
 *   <li>Applies only to a DM whose partner is a Mattermost bot ({@code is_bot}) while collapsed reply threads are on.</li>
 *   <li>Learned reply styles persist in the account's kv ({@value #KV_STYLES}); the first time a bot is met, the
 *       stored DM decides (a bot reply in the thread of one of the person's posts means "thread").</li>
 *   <li>The bot's channel-level typing (Hermes types without {@code parent_id}) is mirrored into the thread of its
 *       newest turn ({@code updateUserTyping} with {@code top_msg_id}) and cancelled when the turn ends.</li>
 *   <li>A 1 s tick while a turn changes with time reconciles the footer state of the turn's root
 *       ({@link RelayThreadFollow#setFooterState}) and re-sends the root as an edit so its cell lays out again.</li>
 *   <li>Events for the chat screens: open the thread, answered (TalkBack), answered in the chat (the toast).</li>
 * </ul>
 * Everything runs on the account's serial bridge executor. Times are the device's receive time.
 */
final class RelayAgentTurns {
    private static final String TAG = "RelayThreadFollow";
    static final String KV_STYLES = "agent_reply_styles";

    private final RelayLive live;
    private final RelayAccount account;
    private final RelayReadPath path;
    private AgentTurns turns;

    /** What was shown per channel: the root carrying the footer state, the state, the phase. */
    private static final class Shown {
        final int root;
        final long dialogId;
        final FooterState state;
        final Phase phase;

        Shown(int root, long dialogId, FooterState state, Phase phase) {
            this.root = root;
            this.dialogId = dialogId;
            this.state = state;
            this.phase = phase;
        }
    }

    /** The thread a bot's channel typing was mirrored into. */
    private static final class Mirrored {
        final long botTlId;
        final int root;

        Mirrored(long botTlId, int root) {
            this.botTlId = botTlId;
            this.root = root;
        }
    }

    private final Map<String, Shown> shown = new HashMap<>();
    private final Map<String, Mirrored> mirrored = new HashMap<>();
    /** Bots whose style the stored DM was asked for already (once per run; live evidence teaches the rest). */
    private final Set<String> inferred = new HashSet<>();
    private boolean ticking;
    /**
     * Posts this device sent (the write path, before its answer goes out): their {@code posted} echo, often handled
     * before the send's own hook runs, must not start the turn as "sent elsewhere".
     */
    private final Set<String> sentHere = new java.util.LinkedHashSet<>();

    RelayAgentTurns(RelayLive live) {
        this.live = live;
        this.account = live.account;
        this.path = live.path;
    }

    private AgentTurns turns() {
        if (turns == null) {
            Map<String, ReplyStyle> styles = new HashMap<>();
            String raw = account.db().kv(KV_STYLES);
            if (raw != null) {
                try {
                    JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
                    for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                        ReplyStyle style = ReplyStyle.of(entry.getValue().getAsString());
                        if (style != null) {
                            styles.put(entry.getKey(), style);
                        }
                    }
                } catch (Throwable t) {
                    RelayConfig.logError(TAG, "bad " + KV_STYLES, t);
                }
            }
            turns = new AgentTurns(styles);
        }
        return turns;
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    /**
     * The bot of a DM channel when the feature applies: a DM (not the self-DM) with a bot account, while collapsed
     * reply threads hide the replies from the DM. Null otherwise.
     */
    private String agentBot(Channel channel) {
        if (channel == null || !channel.isDirect() || !RelayThreads.collapses(account, channel, RelayThreadsHooks.collapsedThreads(account.account))) {
            return null;
        }
        String partner = path.directory.dmUser(channel);
        if (partner == null || partner.isEmpty() || partner.equals(account.session.userId)) {
            return null;
        }
        User user = account.cachedUser(partner);
        if (user == null) {
            // Not cached yet (rare: DM partners are loaded with the chat list). Fetched off the serial executor; this
            // event goes by, the next one sees it.
            if (fetching.add(partner)) {
                org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                    try {
                        account.ensureUsers(Collections.singletonList(partner));
                    } catch (Throwable t) {
                        RelayConfig.logError(TAG, "agent: user " + partner, t);
                    } finally {
                        live.bridge.post(() -> fetching.remove(partner));
                    }
                });
            }
            return null;
        }
        return user.isBot ? partner : null;
    }

    /** DM partners being fetched (bridge executor). */
    private final Set<String> fetching = new HashSet<>();

    private Channel channel(String channelId) {
        try {
            return path.directory.any().channels.get(channelId);
        } catch (Throwable t) {
            return null;
        }
    }

    // MARK: - Inputs

    /** The write path created this post (called inside the write, before {@link #ownPostSent} is posted). */
    void sentHere(String postId) {
        synchronized (sentHere) {
            sentHere.add(postId);
            while (sentHere.size() > 50) {
                sentHere.remove(sentHere.iterator().next());
            }
        }
    }

    private boolean isSentHere(String postId) {
        synchronized (sentHere) {
            return sentHere.contains(postId);
        }
    }

    /**
     * The person's own post in a bot's DM: from this device's send ({@code sendElapsedMs}: Send to the server's answer,
     * null when not a send made just now) or from elsewhere (null). A top-level post starts a turn; a reply in one of the
     * DM's threads makes that thread the turn (a follow-up: nothing opens).
     */
    void ownPostSent(Channel channel, Post post, Double sendElapsedMs) {
        if (post == null || post.type != null && !post.type.isEmpty()) {
            return;
        }
        String bot = agentBot(channel);
        if (bot == null) {
            return;
        }
        AgentTurns turns = turns();
        if (post.isReply()) {
            turns.ownReplyPosted(channel.id, bot, post.id, post.rootId, now());
            RelayConfig.log(TAG, "agent: follow-up " + post.id + " in the thread of " + post.rootId);
            reconcile();
            ensureTicking();
            return;
        }
        if (turns.style(bot) == null && inferred.add(bot)) {
            inferStyle(channel, bot);
        }
        boolean hasFiles = post.fileIds != null && !post.fileIds.isEmpty();
        List<Effect> effects = turns.ownRootPosted(channel.id, bot, post.id, post.message, now(), sendElapsedMs, hasFiles);
        RelayConfig.log(TAG, "agent: turn on " + post.id + " in " + channel.id + " (sent "
                + (sendElapsedMs != null ? "in " + Math.round(sendElapsedMs) + " ms" : "elsewhere") + ")");
        apply(effects, channel);
        reconcile();
        ensureTicking();
    }

    /** A post in a channel (live, mapped): the bot's posts in its DM feed the turn; own posts from elsewhere start one. */
    void posted(Channel channel, Post post) {
        if (post == null || channel == null || !channel.isDirect()) {
            return;
        }
        if (account.session.userId.equals(post.userId)) {
            if (!isSentHere(post.id)) {
                ownPostSent(channel, post, null); // from another device
            }
            return;
        }
        if (post.type != null && !post.type.isEmpty() || "true".equals(post.prop("from_plugin"))) {
            return; // system posts; plugin notes are not the bot's model talking
        }
        String bot = agentBot(channel);
        if (bot == null || !bot.equals(post.userId)) {
            return;
        }
        // A progress post in plain words (docs/relay-agent-progress.md) is progress whatever its fallback text says.
        boolean isProgress = post.props != null && AgentProgressBlock.parse(post.props.get(AgentProgressBlock.PROPS_KEY)) != null;
        if (!isProgress) {
            botTurnEnded(post.userId); // its answer: the agent pill and dock stop showing it at work (BROW-041)
        }
        org.telegram.relay.agent.RelayOtter.notePost(account.account, post.userId, isProgress); // the otter's mood
        List<Effect> effects = turns().botPosted(channel.id, post.userId, post.id, post.rootId, post.message, now(), isProgress);
        apply(effects, channel);
        reconcile();
        ensureTicking();
    }

    void edited(Channel channel, Post post) {
        if (turns == null || post == null || channel == null || account.session.userId.equals(post.userId) || agentBot(channel) == null) {
            return;
        }
        AgentProgressBlock.Props progress = post.props != null ? AgentProgressBlock.parse(post.props.get(AgentProgressBlock.PROPS_KEY)) : null;
        if (progress != null && progress.isFinished()) {
            botTurnEnded(post.userId); // the turn ended: the agent pill and dock stop showing it at work (BROW-041)
            return; // a progress post's last edit (the turn ended: the summary) is not the bot working
        }
        turns.botEdited(channel.id, post.id, post.message, now(), progress != null);
        org.telegram.relay.agent.RelayOtter.notePost(account.account, post.userId, progress != null); // streaming: speaking
        reconcile();
    }

    /** The browser agent's tasks of {@code bot} are not at work any more (rc-1 QA BROW-041). */
    private void botTurnEnded(String bot) {
        org.telegram.relay.agent.RelayAgentCoordinator.botTurnEnded(account.account, bot);
    }

    void deleted(Channel channel, Post post) {
        if (turns == null || post == null || channel == null || agentBot(channel) == null) {
            return;
        }
        turns.postDeleted(channel.id, post.id);
        reconcile();
    }

    /** The bot's typing without a thread: also shown in the thread of its turn (Hermes types in the channel). */
    void typing(Channel channel, WebSocketEvent.Typing typing) {
        if (typing == null || channel == null || !channel.isDirect() || turns == null) {
            return;
        }
        String bot = agentBot(channel);
        if (bot == null || !bot.equals(typing.userId)) {
            return;
        }
        String root = turns.botTyping(channel.id, typing.userId, typing.parentId, now());
        int rootId = root != null ? path.history.localIdOf(channel.id, root) : 0;
        if (rootId != 0) {
            long botTlId = account.userTlId(bot);
            deliverTyping(channel, bot, botTlId, rootId, new TLRPC.TL_sendMessageTypingAction());
            mirrored.put(channel.id, new Mirrored(botTlId, rootId));
        }
        reconcile(); // a silent turn coming back to life shows at once, not at the next tick
        ensureTicking();
    }

    private void deliverTyping(Channel channel, String bot, long botTlId, int rootId, TLRPC.SendMessageAction action) {
        TL_update.TL_updateUserTyping u = new TL_update.TL_updateUserTyping();
        u.user_id = botTlId;
        u.action = action;
        u.top_msg_id = rootId;
        u.flags |= TLObject.FLAG_0;
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(u);
        live.updates.deliver(list, live.refs(channel, Collections.singletonList(bot)));
    }

    // MARK: - Effects and the footer state

    private void saveStyles() {
        JsonObject json = new JsonObject();
        for (Map.Entry<String, ReplyStyle> entry : turns().styles().entrySet()) {
            json.addProperty(entry.getKey(), entry.getValue().raw);
        }
        account.db().putKv(KV_STYLES, json.toString());
        RelayBotTopics.of(account).reevaluate(null); // bot topics: a bot learned to answer in threads becomes a forum
    }

    /** Bot topics: a forum DM shows the turn in its topic (tab and header); nothing opens, no footer on the root. */
    private boolean isForum(Channel channel) {
        return channel != null && RelayBotTopics.of(account).isForum(channel);
    }

    private void apply(List<Effect> effects, Channel channel) {
        long dialogId = path.directory.dialogId(channel);
        for (Effect effect : effects) {
            switch (effect.type) {
                case STYLE_LEARNED:
                    RelayConfig.log(TAG, "agent: " + effect.botUserId + " answers in " + effect.style.raw);
                    saveStyles();
                    break;
                case OPEN_THREAD: {
                    int root = path.history.localIdOf(channel.id, effect.rootPostId);
                    if (root == 0 || isForum(channel)) {
                        break; // bot topics: the person is in the topic already (or "New Chat" moves into it)
                    }
                    boolean afterSend = effect.trigger == AgentTurns.OpenTrigger.SENT;
                    RelayConfig.log(TAG, "agent: open the thread of " + effect.rootPostId + " (" + (afterSend ? "sent" : "first reply") + ")");
                    RelayThreadFollow.openThread(account.account, dialogId, root, afterSend);
                    break;
                }
                case ANSWERED_FLAT: {
                    int root = path.history.localIdOf(channel.id, effect.rootPostId);
                    if (root == 0) {
                        break; // bot topics too (iOS): a forum bot answering flat says so ("replied in the chat")
                    }
                    RelayThreadFollow.answeredInChat(account.account, dialogId, root, path.history.localIdOf(channel.id, effect.answerPostId));
                    break;
                }
            }
        }
    }

    private void ensureTicking() {
        if (ticking || turns == null) {
            return;
        }
        ticking = true;
        try {
            live.bridge.postDelayed(this::tick, 1000);
        } catch (Throwable t) {
            ticking = false; // the bridge is shutting down
        }
    }

    /**
     * The 1 s loop while some turn changes with time. Whatever ends it clears the flag, so the next event starts it
     * again. Events and ticks run on the one bridge executor, so no event can slip in between the last reconcile and
     * the flag reset (iOS looks once more before leaving because its events run concurrently).
     */
    private void tick() {
        boolean again = false;
        try {
            again = reconcile();
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "agent: reconcile", t);
        } finally {
            ticking = false;
            if (again) {
                ensureTicking();
            }
        }
    }

    /** Some turn still changes with time (an active one, or one that answered within the last 10 s). */
    private boolean busy(long now) {
        for (Turn turn : turns.turns()) {
            Phase phase = turns.phase(turn, now);
            if (phase.isActive() || phase == Phase.ANSWERED && turn.lastAnswerAt() != null && now - turn.lastAnswerAt() < 10_000
                    || turn.answeredFlatUnsettled()) { // settle still has to commit "flat"
                return true;
            }
        }
        return false;
    }

    /**
     * Writes each turn's footer state on its root ({@link AgentTurns#footer}), ends mirrored typing with the turn, and
     * reports answers. The state written is compared with what the root carries now (not with what this loop wrote
     * last), and the ID map is read in the same pass; everything runs on the serial bridge executor, so the last pass
     * writes the latest state. True while some turn still changes with time.
     */
    boolean reconcile() {
        if (turns == null) {
            return false;
        }
        if (!live.isConnected()) {
            turns.connectionLost();
        }
        long now = now();
        // What ended turns teach (a turn that answered flat and stayed without a thread reply: the bot is flat).
        for (Effect effect : turns.settle(now)) {
            if (effect.type == Effect.Type.STYLE_LEARNED) {
                RelayConfig.log(TAG, "agent: " + effect.botUserId + " answers in " + effect.style.raw + " (the turn ended flat)");
                saveStyles();
            }
        }
        Set<String> current = new HashSet<>();
        for (Turn turn : turns.turns()) {
            current.add(turn.channelId);
            Phase phase = turns.phase(turn, now);
            AgentTurns.Footer footer = turns.footer(turn, now);
            Channel channel = channel(turn.channelId);
            int root = channel != null ? path.history.localIdOf(turn.channelId, turn.rootPostId) : 0;
            if (root == 0) {
                continue;
            }
            long dialogId = path.directory.dialogId(channel);
            Shown previous = shown.get(turn.channelId);
            if (previous != null && previous.root == root && previous.phase.isActive() && phase == Phase.ANSWERED && !turn.answeredFlat()) {
                RelayThreadFollow.answered(account.account, dialogId, root);
            }
            if (!phase.isActive()) {
                Mirrored m = mirrored.remove(turn.channelId);
                if (m != null) {
                    deliverTyping(channel, turn.botUserId, m.botTlId, m.root, new TLRPC.TL_sendMessageCancelAction());
                }
            }
            if (previous != null && previous.root != root) {
                writeState(channel, previous.dialogId, previous.root, null);
            }
            FooterState state = footer == null || isForum(channel) ? null : footer == AgentTurns.Footer.REPLYING ? FooterState.REPLYING : FooterState.NO_REPLY;
            if (writeState(channel, dialogId, root, state)) {
                RelayConfig.log(TAG, "agent: " + turn.rootPostId + " " + phase + " -> footer " + state);
            }
            shown.put(turn.channelId, new Shown(root, dialogId, state, phase));
        }
        // A turn that ended (a slash command, a deleted root): its root carries nothing any more, its typing goes.
        for (String channelId : new ArrayList<>(shown.keySet())) {
            if (current.contains(channelId)) {
                continue;
            }
            Shown gone = shown.remove(channelId);
            Mirrored m = mirrored.remove(channelId);
            Channel channel = channel(channelId);
            if (channel != null) {
                writeState(channel, gone.dialogId, gone.root, null);
                if (m != null) {
                    deliverTyping(channel, path.directory.dmUser(channel), m.botTlId, m.root, new TLRPC.TL_sendMessageCancelAction());
                }
            } else {
                RelayThreadFollow.setFooterState(account.account, gone.dialogId, gone.root, null);
            }
        }
        return busy(now);
    }

    /** Sets a root's footer state when it differs from what the root carries, re-sending the root. True when changed. */
    private boolean writeState(Channel channel, long dialogId, int root, FooterState state) {
        if (RelayThreadFollow.footerState(account.account, dialogId, root) == state) {
            return false;
        }
        RelayThreadFollow.setFooterState(account.account, dialogId, root, state);
        reemit(channel, root);
        return true;
    }

    /** Re-sends a root as an edit (same content) so its cell lays out again with the footer state. */
    private void reemit(Channel channel, int localId) {
        try {
            RelayHistory.Unit unit = path.history.unitAt(channel.id, localId);
            if (unit == null) {
                return;
            }
            live.emitEdits(channel, Collections.singletonList(unit));
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "agent: re-send " + localId, t);
        }
    }

    /**
     * A bot's style from the stored DM: a reply of the bot in the thread of the person's own post. The bridge's post
     * cache answers at once; otherwise the DM's newest 100 posts are read off the serial executor and the style, if
     * found, applies from the next event on (this send then waits for the bot's first reply, as for an unknown bot).
     */
    private void inferStyle(Channel channel, String bot) {
        if (threadEvidence(path.history.cachedPosts(channel.id), bot)) {
            learnFromHistory(bot);
            return;
        }
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            boolean thread;
            try {
                PostList list = account.client.posts(channel.id, PostsQuery.latest(100));
                thread = list != null && list.posts != null && threadEvidence(new ArrayList<>(list.posts.values()), bot);
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "agent: style of " + bot + " from the history", t);
                live.bridge.post(() -> inferred.remove(bot)); // try again on the next send
                return;
            }
            if (thread) {
                live.bridge.post(() -> learnFromHistory(bot));
            }
        });
    }

    private boolean threadEvidence(List<Post> posts, String bot) {
        Map<String, Post> byId = new HashMap<>();
        for (Post post : posts) {
            byId.put(post.id, post);
        }
        for (Post post : posts) {
            if (!bot.equals(post.userId) || !post.isReply() || post.isDeleted()) {
                continue;
            }
            Post root = byId.get(post.rootId);
            if (root == null) {
                root = path.history.cachedPost(post.rootId);
            }
            if (root != null && account.session.userId.equals(root.userId)) {
                return true;
            }
        }
        return false;
    }

    /** Bridge executor: the stored DM shows the bot answering in threads (live evidence learned since wins). */
    private void learnFromHistory(String bot) {
        if (turns().style(bot) != null) {
            return;
        }
        RelayConfig.log(TAG, "agent: " + bot + " answers in thread (from the stored history)");
        turns().setStyle(ReplyStyle.THREAD, bot);
        saveStyles();
    }
}
