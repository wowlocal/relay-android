package org.telegram.relay.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.relay.mattermost.MattermostException;
import org.telegram.relay.mattermost.agents.AgentTurns.ReplyStyle;
import org.telegram.relay.mattermost.agents.BotTopics;
import org.telegram.relay.mattermost.model.Channel;
import org.telegram.relay.mattermost.model.FileInfo;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.relay.mattermost.model.User;
import org.telegram.relay.mattermost.model.UserThread;
import org.telegram.relay.mattermost.ws.WebSocketEvent;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_forum;
import org.telegram.tgnet.tl.TL_update;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bot topics (docs/relay/BOT-TOPICS.md): a DM with a bot that answers in threads is shown as Telegram's native bot
 * forum in its user-managed form ({@code bot_forum_view} + {@code bot_forum_can_manage_topics}: top tabs, "New Chat"
 * first). One topic is one Mattermost thread; the topic id is the root's local message id.
 *
 * <ul>
 *   <li>Which DMs ({@link #isForum}): bots whose learned reply style is thread (thread follow's
 *       {@code agent_reply_styles}), unknown style → the stored DM's evidence, the debug override
 *       ({@value #KV_OVERRIDE}, not remembered); sticky once the style made it one ({@value #KV_FORUMS}); collapsed
 *       reply threads on. What the client shows is {@value #KV_SHOWN}; a change reloads the DM.</li>
 *   <li>Messages: topic roots and their replies carry {@code reply_to {forum_topic, reply_to_top_id}}
 *       ({@link RelayReadPath#messages}); a forum DM's main history is the whole DM ("New Chat").</li>
 *   <li>{@code messages.getForumTopics} / {@code getForumTopicsByID} from the DM's roots and the followed threads,
 *       {@code editForumTopic} → the server plugin's title, {@code deleteTopicHistory} → delete the root post,
 *       pin/reorder answered locally.</li>
 *   <li>Titles: the server plugin {@code org.relaychat.browser} ({@code GET/PUT v2/topics}, live
 *       {@value BotTopics#TITLE_EVENT}); placeholder = Telegram's first 16 characters.</li>
 *   <li>Sending from "New Chat": no {@code createForumTopic} (a provisional id cannot be mapped); the post goes out as
 *       a root and {@link #ownRootSent} completes the topic with its real id.</li>
 * </ul>
 */
public final class RelayBotTopics {
    private static final String TAG = "RelayBotTopics";
    /** Channel ids of the DMs that are forums (sticky: a single flat turn does not take the tabs away). */
    static final String KV_FORUMS = "bot_topics_forums";
    /** The debug override: {@code {"all": "auto|on|off", "bots": {"<bot user id>": "on|off|auto"}}}. */
    static final String KV_OVERRIDE = "bot_topics_override";
    /** Channel ids of the DMs the client shows as forums (sticky ones and the ones the override forces). */
    static final String KV_SHOWN = "bot_topics_shown";
    private static final String KV_TITLES = "bot_topics_titles:";
    private static final String PLUGIN = "org.relaychat.browser";
    /** A decision is re-checked after this long (stored-DM evidence can appear as posts are loaded). */
    private static final long DECISION_TTL_MS = 5_000;
    private static final int TOPIC_PAGE = 200;

    private static final WeakHashMap<RelayAccount, RelayBotTopics> instances = new WeakHashMap<>();

    public static RelayBotTopics of(RelayAccount account) {
        synchronized (instances) {
            RelayBotTopics topics = instances.get(account);
            if (topics == null) {
                instances.put(account, topics = new RelayBotTopics(account));
            }
            return topics;
        }
    }

    private final RelayAccount account;
    private final RelayReadPath path;
    /** DMs the learned style made forums (sticky in auto). */
    private final Set<String> sticky = Collections.synchronizedSet(new LinkedHashSet<String>());
    /** DMs the client shows as forums now (a change reloads the DM). */
    private final Set<String> shown = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Map<String, Decision> decisions = new ConcurrentHashMap<>();
    /** Channel id → root post id → title (the server plugin's; cached in the account kv for offline starts). */
    private final Map<String, Map<String, String>> titles = new ConcurrentHashMap<>();
    private final Set<String> titlesLoaded = Collections.synchronizedSet(new HashSet<String>());

    private static final class Decision {
        final boolean forum;
        final long at;

        Decision(boolean forum, long at) {
            this.forum = forum;
            this.at = at;
        }
    }

    private RelayBotTopics(RelayAccount account) {
        this.account = account;
        this.path = RelayReadPath.of(account);
        loadSet(sticky, KV_FORUMS);
        if (account.db().kv(KV_SHOWN) != null) {
            loadSet(shown, KV_SHOWN);
        } else {
            shown.addAll(sticky); // an install of the first bot topics build: what it showed were its sticky forums
        }
    }

    private void loadSet(Set<String> set, String key) {
        String raw = account.db().kv(key);
        if (raw != null) {
            try {
                for (JsonElement e : JsonParser.parseString(raw).getAsJsonArray()) {
                    set.add(e.getAsString());
                }
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "bad " + key, t);
            }
        }
    }

    // MARK: - Which DMs

    /** The other user of a DM when topics can apply (not the self-DM, collapsed threads on), or null. No network. */
    private String partnerOf(Channel channel) {
        if (channel == null || !channel.isDirect() || !RelayThreadsHooks.collapsedThreads(account.account)) {
            return null;
        }
        String partner = path.directory.dmUser(channel);
        if (partner == null || partner.isEmpty() || partner.equals(account.session.userId)) {
            return null;
        }
        return partner;
    }

    /** The bot of a DM when topics can apply: a DM with a bot account (not the self-DM), collapsed threads on. No network. */
    String botOf(Channel channel) {
        String partner = partnerOf(channel);
        User user = partner != null ? account.cachedUser(partner) : null;
        return user != null && user.isBot ? partner : null;
    }

    /** DM partners being fetched (a user not cached yet: the DM keeps what it shows until the user is known). */
    private final Set<String> fetching = Collections.synchronizedSet(new HashSet<String>());

    private void fetchUser(String partner, String channelId) {
        if (!fetching.add(partner)) {
            return;
        }
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try {
                account.ensureUsers(Collections.singletonList(partner));
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "user " + partner, t);
            } finally {
                fetching.remove(partner);
                decisions.remove(channelId); // decided again with the user known
            }
        });
    }

    /** True when the DM is shown as a bot forum (any thread; reads memory and the account kv only). */
    public boolean isForum(Channel channel) {
        if (channel == null || !channel.isDirect()) {
            return false;
        }
        Decision d = decisions.get(channel.id);
        long now = System.currentTimeMillis();
        if (d != null && now - d.at < DECISION_TTL_MS) {
            return d.forum;
        }
        boolean shownNow = shown.contains(channel.id);
        String partner = partnerOf(channel);
        User user = partner != null ? account.cachedUser(partner) : null;
        if (partner != null && user == null) {
            // Not known yet (a start before the users load): keep what the client shows, decide once it is known.
            fetchUser(partner, channel.id);
            decisions.put(channel.id, new Decision(shownNow, now - DECISION_TTL_MS + 1000));
            return shownNow;
        }
        String bot = user != null && user.isBot ? partner : null;
        boolean forum = false;
        if (bot != null) {
            ReplyStyle style = style(bot);
            Map<String, String> overrides = overrides();
            BotTopics.Mode global = BotTopics.Mode.of(overrides.get(""));
            BotTopics.Mode perBot = BotTopics.Mode.of(overrides.get(bot));
            boolean evidence = style == null && threadEvidence(channel, bot);
            forum = BotTopics.decide(global, perBot, style, evidence, sticky.contains(channel.id));
            // Sticky only for a forum the learned style made (iOS): a forced one is not remembered; "off" forgets.
            if (BotTopics.remembersForum(global, perBot, forum)) {
                if (!sticky.contains(channel.id)) {
                    setSet(sticky, KV_FORUMS, channel.id, true);
                }
            } else if (!forum && sticky.contains(channel.id)) {
                setSet(sticky, KV_FORUMS, channel.id, false);
            }
        }
        decisions.put(channel.id, new Decision(forum, now));
        if (bot != null && forum != shownNow) {
            setSet(shown, KV_SHOWN, channel.id, forum);
            RelayConfig.log(TAG, "DM " + channel.id + " with " + bot + (forum ? " is a bot forum now" : " is no longer a bot forum"));
            RelayBridge bridge = RelayBridge.get(account.account);
            final boolean switchedTo = forum;
            bridge.post(() -> applyChange(channel, switchedTo));
        }
        return forum;
    }

    /** {@link #isForum} by the bot's Mattermost user id (its DM from the directory snapshot), for the TL user. */
    boolean isForumBot(String mmUserId) {
        RelayDirectory.Snapshot snapshot = path.directory.peek();
        if (snapshot == null) {
            return false;
        }
        String channelId = snapshot.dmByUser.get(mmUserId);
        Channel channel = channelId != null ? snapshot.channels.get(channelId) : null;
        return channel != null && isForum(channel);
    }

    /**
     * {@code RelayAccount.tlUser}: the bot of a forum DM gets Telegram's user-managed bot forum flags (top tabs with
     * "New Chat", topics created on send). {@code bot} stays false: Telegram's bot UI (Start, commands, "bot" status)
     * keeps away as for every Relay user.
     */
    public static void decorate(RelayAccount account, User user, TLRPC.TL_user u) {
        if (user == null || !user.isBot || u.self) {
            return;
        }
        try {
            if (of(account).isForumBot(user.id)) {
                u.bot_forum_view = true;
                u.bot_forum_can_manage_topics = true;
            }
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "decorate " + user.id, t);
        }
    }

    private ReplyStyle style(String bot) {
        String raw = account.db().kv(RelayAgentTurns.KV_STYLES);
        if (raw == null) {
            return null;
        }
        try {
            JsonElement e = JsonParser.parseString(raw).getAsJsonObject().get(bot);
            return e != null ? ReplyStyle.of(e.getAsString()) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The override: "" → the global mode, a bot id → its own. */
    private Map<String, String> overrides() {
        Map<String, String> out = new HashMap<>();
        String raw = account.db().kv(KV_OVERRIDE);
        if (raw == null) {
            return out;
        }
        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            if (json.has("all")) {
                out.put("", json.get("all").getAsString());
            }
            if (json.has("bots")) {
                for (Map.Entry<String, JsonElement> e : json.getAsJsonObject("bots").entrySet()) {
                    out.put(e.getKey(), e.getValue().getAsString());
                }
            }
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "bad " + KV_OVERRIDE, t);
        }
        return out;
    }

    /** A bot reply in the thread of one of the person's posts, in the bridge's post cache (as thread follow infers). */
    private boolean threadEvidence(Channel channel, String bot) {
        List<Post> posts = path.history.cachedPosts(channel.id);
        Map<String, Post> byId = new HashMap<>();
        for (Post post : posts) {
            byId.put(post.id, post);
        }
        for (Post post : posts) {
            if (!bot.equals(post.userId) || !post.isReply() || post.isDeleted()) {
                continue;
            }
            Post root = byId.get(post.rootId);
            if (root != null && account.session.userId.equals(root.userId)) {
                return true;
            }
        }
        return false;
    }

    private void setSet(Set<String> set, String key, String channelId, boolean member) {
        JsonArray array = new JsonArray();
        synchronized (set) {
            if (member) {
                set.add(channelId);
            } else {
                set.remove(channelId);
            }
            for (String id : set) {
                array.add(id);
            }
        }
        account.db().putKv(key, array.toString());
    }

    /** Thread follow learned a style, or the override changed: decide the bot's DM again now. */
    void reevaluate(String bot) {
        RelayDirectory.Snapshot snapshot = path.directory.peek();
        if (snapshot == null) {
            return;
        }
        for (Channel channel : snapshot.channels.values()) {
            if (channel.isDirect() && (bot == null || bot.equals(path.directory.dmUser(channel)))) {
                decisions.remove(channel.id);
                isForum(channel);
            }
        }
    }

    /**
     * Debug override ({@code DEBUG_AGENT op=bot-topics}): {@code bot} null sets the global mode, else the bot's own
     * ({@code null} mode removes it). Answers the state as JSON.
     */
    public static JsonObject debugSetOverride(int slot, String bot, String mode) throws Exception {
        RelayAccount account = RelayAccount.get(slot);
        if (account == null) {
            throw new IllegalStateException("not logged in");
        }
        RelayBotTopics topics = of(account);
        String botId = bot;
        if (bot != null && !bot.matches("[a-z0-9]{26}")) {
            botId = account.client.userByUsername(bot.startsWith("@") ? bot.substring(1) : bot).id;
        }
        JsonObject json;
        String raw = account.db().kv(KV_OVERRIDE);
        try {
            json = raw != null ? JsonParser.parseString(raw).getAsJsonObject() : new JsonObject();
        } catch (Throwable t) {
            json = new JsonObject();
        }
        if (mode != null) {
            BotTopics.Mode m = BotTopics.Mode.of(mode);
            if (m == null) {
                throw new IllegalArgumentException("mode is auto, on or off");
            }
            if (botId == null) {
                json.addProperty("all", m.raw);
            } else {
                JsonObject bots = json.has("bots") ? json.getAsJsonObject("bots") : new JsonObject();
                bots.addProperty(botId, m.raw);
                json.add("bots", bots);
            }
            account.db().putKv(KV_OVERRIDE, json.toString());
            final String target = botId;
            RelayBridge.get(slot).post(() -> topics.reevaluate(target));
        }
        JsonObject out = new JsonObject();
        out.add("override", json);
        JsonArray forums = new JsonArray();
        synchronized (topics.shown) {
            for (String id : topics.shown) {
                forums.add(id);
            }
        }
        JsonArray remembered = new JsonArray();
        synchronized (topics.sticky) {
            for (String id : topics.sticky) {
                remembered.add(id);
            }
        }
        out.add("sticky", remembered);
        out.add("forums", forums);
        out.addProperty("styles", account.db().kv(RelayAgentTurns.KV_STYLES));
        return out;
    }

    /**
     * The DM switched (bridge executor): the bot's TL user with its new flags, the DM's cached history and topics
     * dropped and reloaded from the bridge (headers and the main history differ), titles loaded.
     */
    private void applyChange(Channel channel, boolean forum) {
        try {
            String bot = path.directory.dmUser(channel);
            long dialogId = path.directory.dialogId(channel);
            ArrayList<TLRPC.User> users = path.users(Collections.singletonList(bot));
            AndroidUtilities.runOnUIThread(() -> {
                MessagesController mc = MessagesController.getInstance(account.account);
                mc.putUsers(users, false);
                MessagesStorage.getInstance(account.account).putUsersAndChats(users, null, false, true);
                mc.getTopicsController().reloadTopics(-dialogId, false); // forgets the dialog's topics in memory
                NotificationCenter.getInstance(account.account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME);
            });
            if (forum) {
                loadTitles(channel, true);
            } else {
                forgetUiTitles(account.account, dialogId);
            }
            RelayDmCache.overwrite(account.account, path.dialogsOf(Collections.singletonList(channel)));
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "forum switch of " + channel.id, t);
        }
    }

    // MARK: - Titles

    private Map<String, String> titlesOf(String channelId) {
        Map<String, String> map = titles.get(channelId);
        if (map == null) {
            map = new ConcurrentHashMap<>();
            String raw = account.db().kv(KV_TITLES + channelId);
            if (raw != null) {
                try {
                    map.putAll(BotTopics.parseTitles(raw));
                } catch (Throwable ignore) {
                }
            }
            Map<String, String> prev = titles.putIfAbsent(channelId, map);
            if (prev != null) {
                map = prev;
            }
        }
        return map;
    }

    private void saveTitles(String channelId) {
        JsonObject titlesJson = new JsonObject();
        for (Map.Entry<String, String> e : titlesOf(channelId).entrySet()) {
            titlesJson.addProperty(e.getKey(), e.getValue());
        }
        JsonObject json = new JsonObject();
        json.addProperty("channel_id", channelId);
        json.add("titles", titlesJson);
        account.db().putKv(KV_TITLES + channelId, json.toString());
    }

    /** The stored title of a root (the bot's or the person's), or null. */
    String storedTitle(String channelId, String rootId) {
        return titlesOf(channelId).get(rootId);
    }

    /** The topic title of a root: stored, else Telegram's placeholder. */
    String titleOf(Channel channel, Post root) {
        List<FileInfo> files = root.getFiles();
        String fileName = files.isEmpty() ? null : files.get(0).name;
        return BotTopics.title(storedTitle(channel.id, root.id), RelayThreads.previewText(root), fileName);
    }

    /**
     * {@code GET …/v2/topics?channel_id=}: the DM's titles (when it becomes a forum and after every (re)connect); changed
     * titles go to the client as {@code updateEditForumTopic}. Bridge executor.
     */
    void loadTitles(Channel channel, boolean force) {
        if (!force && titlesLoaded.contains(channel.id)) {
            return;
        }
        Map<String, String> fresh;
        try {
            MattermostClient.PluginResponse r = account.client.pluginRaw("GET", PLUGIN, "v2/topics?channel_id=" + channel.id, null, 10_000);
            if (!r.isSuccessful()) {
                RelayConfig.log(TAG, "titles of " + channel.id + ": HTTP " + r.statusCode);
                return;
            }
            fresh = BotTopics.parseTitles(r.body);
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "titles of " + channel.id, t);
            return;
        }
        titlesLoaded.add(channel.id);
        Map<String, String> known = titlesOf(channel.id);
        Set<String> roots = new LinkedHashSet<>(known.keySet());
        roots.addAll(fresh.keySet());
        List<String> changed = new ArrayList<>();
        for (String root : roots) {
            String now = fresh.get(root);
            String before = known.get(root);
            if (now == null ? before != null : !now.equals(before)) {
                changed.add(root);
            }
        }
        known.clear();
        known.putAll(fresh);
        saveTitles(channel.id);
        RelayConfig.log(TAG, "titles of " + channel.id + ": " + fresh.size() + " (" + changed.size() + " changed)");
        for (String root : changed) {
            emitTitle(channel, root);
        }
    }

    /** {@value BotTopics#TITLE_EVENT} {@code {channel_id, root_id, title}} ("" = removed). Bridge executor. */
    void onTitleEvent(WebSocketEvent event) {
        String channelId = event.dataString("channel_id");
        String rootId = event.dataString("root_id");
        String title = event.dataString("title");
        if (channelId == null || rootId == null) {
            return;
        }
        Map<String, String> known = titlesOf(channelId);
        if (title == null || title.trim().isEmpty()) {
            known.remove(rootId);
        } else {
            known.put(rootId, title.trim());
        }
        saveTitles(channelId);
        RelayConfig.log(TAG, "title of " + rootId + " in " + channelId + " changed (" + (title == null ? 0 : title.length()) + " chars)");
        try {
            Channel channel = path.directory.channel(channelId);
            if (channel != null && isForum(channel)) {
                emitTitle(channel, rootId);
            }
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "title event", t);
        }
    }

    /** {@code updateEditForumTopic} with the root's current title (stored or placeholder). */
    private void emitTitle(Channel channel, String rootId) {
        int topicId = path.history.localIdOf(channel.id, rootId);
        if (topicId == 0) {
            return; // not mapped: the topic comes with its title when the client loads it
        }
        try {
            Post root = path.history.post(rootId);
            if (root == null) {
                return;
            }
            TL_update.TL_updateEditForumTopic u = new TL_update.TL_updateEditForumTopic();
            u.peer = path.directory.peer(channel);
            u.topic_id = topicId;
            u.title = titleOf(channel, root);
            u.flags |= TLObject.FLAG_0;
            rememberTitle(channel, root, topicId);
            ArrayList<TLRPC.Update> list = new ArrayList<>();
            list.add(u);
            RelayLive live = RelayLive.peek(account);
            if (live != null) {
                live.updates.deliver(list, live.refs(channel, Collections.<String>emptyList()));
            }
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "emit title of " + rootId, t);
        }
    }

    /** Every (re)connect: titles of the forum DMs again (events are not replayed). Bridge executor. */
    void onConnected() {
        RelayDirectory.Snapshot snapshot = path.directory.peek();
        if (snapshot == null) {
            return;
        }
        for (Channel channel : snapshot.channels.values()) {
            if (channel.isDirect() && shown.contains(channel.id) && isForum(channel)) {
                loadTitles(channel, true);
            }
        }
    }

    // MARK: - Topics

    /** One topic of a forum DM, built from its root and what is known of its thread. */
    static final class Topic extends BotTopics.TopicKey {
        final Post root;
        final RelayHistory.Unit rootUnit;
        final RelayHistory.Unit topUnit;
        final BotTopics.ReadState read;

        Topic(Post root, RelayHistory.Unit rootUnit, RelayHistory.Unit topUnit, BotTopics.ReadState read) {
            super(rootUnit.localId, topUnit.localId, (int) (topUnit.layout.post.createAt / 1000));
            this.root = root;
            this.rootUnit = rootUnit;
            this.topUnit = topUnit;
            this.read = read;
        }
    }

    /**
     * The DM's topics: its roots (the person's top-level posts and every top-level post with replies) from the newest
     * page and the followed threads, newest activity first. Bridge executor (network).
     */
    List<Topic> topics(Channel channel) throws Exception {
        RelayHistory.Latest latest = latestPage(channel);
        Map<String, Post> roots = new LinkedHashMap<>();
        Map<String, List<RelayHistory.Unit>> threadUnits = new HashMap<>();
        Set<String> withReplies = new HashSet<>();
        for (RelayHistory.Unit unit : latest.units) {
            Post post = unit.layout.post;
            if (post.isDeleted()) {
                continue;
            }
            String rootId = post.isReply() ? post.rootId : post.id;
            List<RelayHistory.Unit> list = threadUnits.get(rootId);
            if (list == null) {
                threadUnits.put(rootId, list = new ArrayList<>());
            }
            list.add(unit);
            if (post.isReply()) {
                withReplies.add(post.rootId);
            } else if (!roots.containsKey(post.id)) {
                roots.put(post.id, post);
            }
        }
        Map<String, UserThread> followed = RelayThreads.of(account).followedIn(channel.id);
        for (String rootId : followed.keySet()) {
            withReplies.add(rootId);
        }
        Set<String> rootIds = new LinkedHashSet<>(roots.keySet());
        rootIds.addAll(withReplies);
        List<Topic> out = new ArrayList<>();
        for (String rootId : rootIds) {
            Post root = roots.get(rootId);
            if (root == null) {
                root = path.history.post(rootId);
            }
            if (root == null || root.isDeleted() || root.isReply() || !channel.id.equals(root.channelId)) {
                continue;
            }
            boolean own = account.session.userId.equals(root.userId);
            boolean hasReplies = withReplies.contains(rootId) || root.replyCount > 0;
            if (!BotTopics.isTopicRoot(own, hasReplies, root.isSystemMessage(), root.message)) {
                continue;
            }
            Topic topic = topic(channel, root, threadUnits.get(rootId), followed.get(rootId));
            if (topic != null) {
                out.add(topic);
            }
        }
        return out;
    }

    /** A topic from its root, the thread's known messages and its followed state; null when the root has no local id. */
    private Topic topic(Channel channel, Post root, List<RelayHistory.Unit> known, UserThread thread) throws Exception {
        int rootLocal = path.history.localIdOf(channel.id, root.id);
        if (rootLocal == 0) {
            rootLocal = path.history.mapSingle(channel.id, root);
        }
        if (rootLocal == 0) {
            return null;
        }
        List<RelayHistory.Unit> units = known != null ? new ArrayList<>(known) : new ArrayList<RelayHistory.Unit>();
        long newestKnown = 0;
        for (RelayHistory.Unit unit : units) {
            newestKnown = Math.max(newestKnown, unit.layout.post.createAt);
        }
        if (thread != null && thread.lastReplyAt > newestKnown) {
            // Replies older than the newest page (or not loaded): the thread itself (cached briefly).
            units.addAll(RelayThreads.of(account).threadUnits(channel.id, root.id));
        }
        RelayHistory.Unit rootUnit = null;
        RelayHistory.Unit top = null;
        Map<Integer, BotTopics.Message> messages = new LinkedHashMap<>();
        for (RelayHistory.Unit unit : units) {
            if (unit.localId == 0) {
                continue;
            }
            Post post = unit.layout.post;
            if (post.id.equals(root.id) && unit.part == 0) {
                rootUnit = unit;
            }
            if (top == null || unit.localId > top.localId) {
                top = unit;
            }
            messages.put(unit.localId, new BotTopics.Message(unit.localId, post.createAt,
                    !account.session.userId.equals(post.userId), unit.part > 0));
        }
        if (rootUnit == null) {
            List<RelayHistory.Unit> mapped = path.history.assignIds(channel.id, RelayHistory.oldestFirst(Collections.singletonList(root)));
            for (RelayHistory.Unit unit : mapped) {
                if (unit.part == 0) {
                    rootUnit = unit;
                }
                if (top == null || unit.localId > top.localId) {
                    top = unit;
                }
                messages.put(unit.localId, new BotTopics.Message(unit.localId, root.createAt, !account.session.userId.equals(root.userId), unit.part > 0));
            }
        }
        if (rootUnit == null || top == null) {
            return null;
        }
        BotTopics.ReadState read = BotTopics.readState(new ArrayList<>(messages.values()),
                thread != null ? thread.lastViewedAt : null, thread != null ? thread.unreadReplies : null);
        return new Topic(root, rootUnit, top, read);
    }

    private static final long PAGE_TTL_MS = 60_000;

    private static final class Page {
        final RelayHistory.Latest latest;
        final long at;

        Page(RelayHistory.Latest latest, long at) {
            this.latest = latest;
            this.at = at;
        }
    }

    /** The newest page of each forum DM, reused until a post of the DM changes (live events) or a minute passes. */
    private final Map<String, Page> pages = new ConcurrentHashMap<>();

    private RelayHistory.Latest latestPage(Channel channel) throws Exception {
        Page page = pages.get(channel.id);
        long now = System.currentTimeMillis();
        if (page != null && now - page.at < PAGE_TTL_MS) {
            return page.latest;
        }
        RelayHistory.Latest latest = path.history.latest(channel.id, TOPIC_PAGE);
        pages.put(channel.id, new Page(latest, now));
        return latest;
    }

    /** A post of the channel was created, edited or deleted (live), or its ids moved: the newest page is read again. */
    void invalidatePage(String channelId) {
        if (channelId != null) {
            pages.remove(channelId);
        }
    }

    /** The TL record of a topic. */
    TLRPC.TL_forumTopic tlTopic(Channel channel, Topic topic) {
        TLRPC.TL_forumTopic t = new TLRPC.TL_forumTopic();
        t.id = topic.topicId;
        t.date = (int) (topic.root.createAt / 1000);
        t.peer = path.directory.peer(channel);
        t.title = titleOf(channel, topic.root);
        rememberTitle(channel, topic.root, t.id);
        t.title_missing = storedTitle(channel.id, topic.root.id) == null;
        t.icon_color = BotTopics.iconColor(topic.root.id);
        t.top_message = topic.topMessageId;
        t.read_inbox_max_id = Math.max(topic.read.maxIncomingReadId, 1);
        t.read_outbox_max_id = 1; // no read receipts in Mattermost (dialogs say 1 too)
        t.unread_count = topic.read.incomingUnreadCount;
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = account.userTlId(topic.root.userId);
        t.from_id = from;
        t.my = account.session.userId.equals(topic.root.userId);
        t.notify_settings = RelayStubs.notifySettings();
        return t;
    }

    /** {@code messages.forumTopics} for topics of one DM (their root and newest messages, users). */
    private TLRPC.TL_messages_forumTopics response(Channel channel, List<Topic> page, int count) throws Exception {
        TLRPC.TL_messages_forumTopics res = new TLRPC.TL_messages_forumTopics();
        List<RelayHistory.Unit> units = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (Topic topic : page) {
            res.topics.add(tlTopic(channel, topic));
            if (seen.add(topic.rootUnit.localId)) {
                units.add(topic.rootUnit);
            }
            if (seen.add(topic.topUnit.localId)) {
                units.add(topic.topUnit);
            }
        }
        Set<String> users = new LinkedHashSet<>();
        res.messages.addAll(path.messages(channel, units, users));
        String dmUser = path.directory.dmUser(channel);
        if (dmUser != null) {
            users.add(dmUser);
        }
        res.users.addAll(path.users(users));
        res.count = count;
        res.pts = account.db().pts(org.telegram.relay.account.RelayDatabase.BOX_COMMON);
        return res;
    }

    // MARK: - Handlers

    static void register(Map<Class<?>, RelayHandlers.Handler> map) {
        map.put(TL_forum.TL_messages_getForumTopics.class, (bridge, account, req) -> of(account).getForumTopics((TL_forum.TL_messages_getForumTopics) req));
        map.put(TL_forum.TL_messages_getForumTopicsByID.class, (bridge, account, req) -> of(account).getForumTopicsByID((TL_forum.TL_messages_getForumTopicsByID) req));
        map.put(TL_forum.TL_messages_editForumTopic.class, (bridge, account, req) -> of(account).editForumTopic((TL_forum.TL_messages_editForumTopic) req));
        map.put(TL_forum.TL_messages_createForumTopic.class, (bridge, account, req) -> RelayTl.error(400, "RELAY_TOPIC_ON_SEND"));
        map.put(TL_forum.TL_messages_deleteTopicHistory.class, (bridge, account, req) -> RelayWrite.of(bridge, account).deleteTopicHistory((TL_forum.TL_messages_deleteTopicHistory) req));
        // Pin and reorder stay local (TopicsController applies them before asking): an empty answer.
        map.put(TL_forum.TL_messages_updatePinnedForumTopic.class, (bridge, account, req) -> emptyUpdates(account));
        map.put(TL_forum.TL_messages_reorderPinnedForumTopics.class, (bridge, account, req) -> emptyUpdates(account));
    }

    private static TLRPC.TL_updates emptyUpdates(RelayAccount account) {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        res.date = RelayStubs.now(account.account);
        return res;
    }

    private Channel forumOf(TLRPC.InputPeer peer) throws MattermostException {
        String channelId = path.directory.channelIdOf(peer);
        Channel channel = channelId != null ? path.directory.channel(channelId) : null;
        return channel != null && isForum(channel) ? channel : null;
    }

    TLObject getForumTopics(TL_forum.TL_messages_getForumTopics req) throws Exception {
        Channel channel = forumOf(req.peer);
        if (channel == null) {
            return new TLRPC.TL_messages_forumTopics();
        }
        long started = System.currentTimeMillis();
        loadTitles(channel, false);
        List<Topic> all = topics(channel);
        if (req.q != null && !req.q.trim().isEmpty()) {
            String q = req.q.trim().toLowerCase(java.util.Locale.ROOT);
            List<Topic> matching = new ArrayList<>();
            for (Topic topic : all) {
                if (titleOf(channel, topic.root).toLowerCase(java.util.Locale.ROOT).contains(q)) {
                    matching.add(topic);
                }
            }
            all = matching;
        }
        List<Topic> page = BotTopics.page(all, req.offset_date, req.offset_id, req.offset_topic, req.limit);
        TLRPC.TL_messages_forumTopics res = response(channel, page, all.size());
        RelayConfig.log(TAG, "getForumTopics " + channel.id + " offset=" + req.offset_date + "/" + req.offset_id + "/" + req.offset_topic
                + " limit=" + req.limit + " -> " + page.size() + " of " + all.size() + " in " + (System.currentTimeMillis() - started) + " ms");
        return res;
    }

    TLObject getForumTopicsByID(TL_forum.TL_messages_getForumTopicsByID req) throws Exception {
        Channel channel = forumOf(req.peer);
        boolean any = false;
        for (Integer id : req.topics) {
            any |= id != null && id > 0;
        }
        if (channel == null || !any) {
            return new TLRPC.TL_messages_forumTopics();
        }
        Map<Integer, Topic> byId = new HashMap<>();
        for (Topic topic : topics(channel)) {
            byId.put(topic.topicId, topic);
        }
        List<Topic> page = new ArrayList<>();
        List<Integer> missing = new ArrayList<>();
        for (Integer id : req.topics) {
            if (id == null || id <= 0) {
                continue; // -1: Telegram's "pending topic" of a bot forum post outside topics ("New Chat")
            }
            Topic topic = byId.get(id);
            if (topic == null) {
                topic = topicAt(channel, id);
            }
            if (topic != null) {
                page.add(topic);
            } else {
                missing.add(id);
            }
        }
        TLRPC.TL_messages_forumTopics res = response(channel, page, page.size());
        for (Integer id : missing) {
            TLRPC.TL_forumTopicDeleted deleted = new TLRPC.TL_forumTopicDeleted();
            deleted.id = id;
            res.topics.add(deleted);
        }
        RelayConfig.log(TAG, "getForumTopicsByID " + req.topics + " -> " + page.size() + " (" + missing.size() + " gone)");
        return res;
    }

    /** A topic by its id (a root outside the newest page), or null when the id is no topic root. */
    private Topic topicAt(Channel channel, int localId) throws Exception {
        RelayHistory.Unit unit = path.history.unitAt(channel.id, localId);
        if (unit == null || unit.part != 0 || unit.layout.post.isReply()) {
            return null;
        }
        Post root = unit.layout.post;
        boolean own = account.session.userId.equals(root.userId);
        UserThread thread = RelayThreads.of(account).followedIn(channel.id).get(root.id);
        List<RelayHistory.Unit> units = RelayThreads.of(account).threadUnits(channel.id, root.id);
        boolean hasReplies = thread != null || units.size() > new RelayConvert.Layout(root).parts;
        if (!BotTopics.isTopicRoot(own, hasReplies, root.isSystemMessage(), root.message)) {
            return null;
        }
        return topic(channel, root, units, thread);
    }

    TLObject editForumTopic(TL_forum.TL_messages_editForumTopic req) throws Exception {
        Channel channel = forumOf(req.peer);
        TLRPC.TL_updates res = emptyUpdates(account);
        if (channel == null || (req.flags & TLObject.FLAG_0) == 0) {
            return res; // icon, close, hide: local only
        }
        RelayHistory.Unit unit = path.history.unitAt(channel.id, req.topic_id);
        if (unit == null || unit.layout.post.isReply()) {
            return RelayTl.error(400, "TOPIC_ID_INVALID");
        }
        String rootId = unit.layout.post.id;
        String title = req.title == null ? "" : req.title.trim();
        MattermostClient.PluginResponse r;
        try {
            if (debugFailRename) {
                throw new IllegalStateException("debug: rename fails (DEBUG_AGENT op=bot-topics fail-rename)");
            }
            r = account.client.pluginRaw("PUT", PLUGIN, "v2/topics/" + rootId,
                    BotTopics.titleBody(title).getBytes(StandardCharsets.UTF_8), 10_000);
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "rename " + rootId, t);
            emitTitle(channel, rootId); // the stored title goes back
            return RelayTl.error(400, "TOPIC_TITLE_FAILED");
        }
        if (!r.isSuccessful()) {
            RelayConfig.log(TAG, "rename " + rootId + ": HTTP " + r.statusCode);
            emitTitle(channel, rootId); // the client applied the typed title already: the stored one goes back (iOS)
            return RelayTl.error(400, "TOPIC_TITLE_FAILED");
        }
        if (title.isEmpty()) {
            titlesOf(channel.id).remove(rootId);
        } else {
            titlesOf(channel.id).put(rootId, title);
        }
        saveTitles(channel.id);
        RelayConfig.log(TAG, "renamed " + rootId + " (" + title.length() + " chars)");
        TL_update.TL_updateEditForumTopic u = new TL_update.TL_updateEditForumTopic();
        u.peer = path.directory.peer(channel);
        u.topic_id = req.topic_id;
        u.title = titleOf(channel, unit.layout.post);
        u.flags |= TLObject.FLAG_0;
        res.updates.add(u);
        return res;
    }

    // MARK: - Sending from "New Chat"

    /**
     * The person's new top-level post in a forum DM (the write path, after the server confirmed it): its topic exists
     * now, with the root's real id. The open "New Chat" view moves into it (Telegram's {@code botForumTopicDidCreate}),
     * as upstream does after {@code createForumTopic}. Slash commands never become topics.
     */
    void ownRootSent(Channel channel, Post post, long[] randomIds) {
        if (post == null || post.isReply() || channel == null || !channel.isDirect()) {
            return;
        }
        long dialogId = path.directory.dialogId(channel);
        int topicId = 0;
        try {
            if (isForum(channel) && (post.type == null || post.type.isEmpty())
                    && BotTopics.isTopicRoot(true, false, post.isSystemMessage(), post.message)) {
                topicId = topicCreated(channel, post, dialogId);
            }
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "topic of " + post.id, t);
        }
        final int created = topicId;
        // The sends that waited in "New Chat" for this root (matched by its random ids): into its topic, or (no topic)
        // sent again. After the client has the send's answer (the root replaces the pending message).
        AndroidUtilities.runOnUIThread(() -> org.telegram.messenger.BotForumHelper.getInstance(account.account)
                .relayRootDone(dialogId, randomIds, created), 400);
    }

    /** The topic of a root just sent from this device: its record, and the open "New Chat" moves into it. Its id, or 0. */
    private int topicCreated(Channel channel, Post post, long dialogId) throws Exception {
        List<RelayHistory.Unit> units = path.history.assignIds(channel.id, RelayHistory.oldestFirst(Collections.singletonList(post)));
        if (units.isEmpty()) {
            return 0;
        }
        RelayHistory.Unit rootUnit = units.get(0);
        RelayHistory.Unit top = units.get(units.size() - 1);
        BotTopics.ReadState read = new BotTopics.ReadState(0, top.localId, top.localId, top.localId);
        Topic topic = new Topic(post, rootUnit, top, read);
        TLRPC.TL_forumTopic t = tlTopic(channel, topic);
        List<String> users = new ArrayList<>();
        ArrayList<TLRPC.Message> messages = path.messages(channel, Collections.singletonList(rootUnit), users);
        if (messages.isEmpty()) {
            return 0;
        }
        TLRPC.Message start = messages.get(0);
        start.dialog_id = dialogId;
        t.topicStartMessage = start;
        t.topMessage = start;
        RelayConfig.log(TAG, "topic " + t.id + " created by sending " + post.id);
        AndroidUtilities.runOnUIThread(() -> {
            MessagesController mc = MessagesController.getInstance(account.account);
            mc.getTopicsController().onTopicCreated(dialogId, t, true);
            NotificationCenter.getInstance(account.account).postNotificationName(NotificationCenter.botForumTopicDidCreate,
                    new org.telegram.messenger.BotForumHelper.BotForumTopicCreateNotification(dialogId, t.id));
        }, 350);
        return t.id;
    }

    /**
     * An id renumber moved messages of a forum DM ({@link RelayRenumber}): topic ids are root ids, so the client's
     * topic records are dropped (storage and memory) and the open strip loads them again from {@code getForumTopics}.
     */
    void onRenumbered(Channel channel) {
        invalidatePage(channel.id);
        if (!isForum(channel)) {
            return;
        }
        long dialogId = path.directory.dialogId(channel);
        LAST_TOPICS.forgetDialog(account.account, dialogId); // topic ids are root ids: the remembered one moved
        MessagesStorage storage = MessagesStorage.getInstance(account.account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast("DELETE FROM topics WHERE did = " + dialogId).stepThis().dispose();
                storage.getDatabase().executeFast("DELETE FROM messages_topics WHERE uid = " + dialogId).stepThis().dispose();
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "topics reset after renumber", t);
            }
            AndroidUtilities.runOnUIThread(() -> {
                MessagesController mc = MessagesController.getInstance(account.account);
                mc.getTopicsController().reloadTopics(-dialogId, false);
                // reloadTopics clears on a later UI pass: load after it.
                AndroidUtilities.runOnUIThread(() -> mc.getTopicsController().loadTopics(-dialogId, false, org.telegram.messenger.TopicsController.LOAD_TYPE_PRELOAD));
            });
        });
        RelayConfig.log(TAG, "renumber in " + channel.id + ": topics reloaded");
    }

    /**
     * Mattermost's {@code thread_updated} / {@code thread_read_changed} for a followed thread (bridge executor): a topic
     * of a forum DM takes the server's read state ({@code last_viewed_at}, {@code unread_replies}) live, so a read on
     * another device clears its tab and the chat list badge without reopening. The client applies it only forward
     * ({@code MessagesStorage.updateRepliesMaxReadId} ignores an older read mark).
     */
    void onThreadState(UserThread thread) {
        if (thread == null || thread.post == null || thread.post.channelId == null) {
            return;
        }
        try {
            Channel channel = path.directory.channel(thread.post.channelId);
            if (channel == null || !isForum(channel)) {
                return;
            }
            int topicId = path.history.localIdOf(channel.id, thread.id);
            if (topicId == 0) {
                return;
            }
            List<BotTopics.Message> messages = new ArrayList<>();
            for (RelayHistory.Unit unit : RelayThreads.of(account).threadUnits(channel.id, thread.id)) {
                if (unit.localId != 0) {
                    Post post = unit.layout.post;
                    messages.add(new BotTopics.Message(unit.localId, post.createAt, !account.session.userId.equals(post.userId), unit.part > 0));
                }
            }
            if (messages.isEmpty()) {
                return;
            }
            BotTopics.ReadState read = BotTopics.readState(messages, thread.lastViewedAt, thread.unreadReplies);
            long dialogId = path.directory.dialogId(channel);
            MessagesStorage.getInstance(account.account).updateRepliesMaxReadId(-dialogId, topicId, read.maxIncomingReadId, read.incomingUnreadCount, true);
            RelayConfig.log(TAG, "topic " + topicId + " read state from the server: " + read);
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "thread state of " + thread.id, t);
        }
    }

    // MARK: - Client side (UI / storage threads; no network)

    /** True when the dialog is a Relay bot forum (the user's flags, as Telegram's own checks read them). */
    public static boolean isBotForumDialog(int account, long dialogId) {
        if (!RelayConfig.ENABLED || dialogId <= 0) {
            return false;
        }
        TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
        return user != null && user.bot_forum_view;
    }

    // MARK: - The topic last in (2026-12-08: re-entering a bot's DM always selected "New Chat")

    private static final BotTopics.LastTopics LAST_TOPICS = new BotTopics.LastTopics();

    /** {@code ChatActivity}: the bot forum DM shows {@code topicId} ("New Chat" = 0); {@code why}: tab, pause, leave. */
    public static void noteTopic(int account, long dialogId, long topicId, String why) {
        if (!isBotForumDialog(account, dialogId)) {
            return;
        }
        Long before = LAST_TOPICS.remembered(account, dialogId);
        LAST_TOPICS.record(account, dialogId, topicId);
        if (before == null || before != Math.max(0, topicId)) {
            RelayConfig.log(TAG, "last topic of " + dialogId + ": " + topicId + " (" + why + ")");
        }
    }

    /** The remembered topic of a DM (0: "New Chat"), or null (debug, tests). */
    public static Long lastTopic(int account, long dialogId) {
        return LAST_TOPICS.remembered(account, dialogId);
    }

    /**
     * {@code ChatActivity.onFragmentCreate} for a plain open (no message, thread, deep link or notification): a bot forum
     * DM opens on the topic the person was last in, "New Chat" when that was where they were or the topic is gone.
     */
    public static void reopenLastTopic(org.telegram.ui.ChatActivity chat, int account, long dialogId) {
        if (!isBotForumDialog(account, dialogId)) {
            return;
        }
        Long remembered = LAST_TOPICS.remembered(account, dialogId);
        TLRPC.TL_forumTopic topic = remembered != null && remembered > 0
                ? MessagesController.getInstance(account).getTopicsController().findTopic(-dialogId, remembered) : null;
        long open = BotTopics.topicToOpen(true, remembered, topic != null && topic.topicStartMessage != null);
        if (open == 0) {
            if (remembered != null && remembered > 0) {
                RelayConfig.log(TAG, "last topic " + remembered + " of " + dialogId + " is gone: New Chat");
            }
            return;
        }
        ArrayList<org.telegram.messenger.MessageObject> objects = new ArrayList<>();
        objects.add(new org.telegram.messenger.MessageObject(account, topic.topicStartMessage, false, false));
        chat.setThreadMessages(objects, null, topic.id, topic.read_inbox_max_id, topic.read_outbox_max_id, topic);
        RelayConfig.log(TAG, "reopened " + dialogId + " on its last topic " + open);
    }

    /** {@code BotForumHelper.beforeSendingFinalRequest}: Relay sends from "New Chat" as roots, never through createForumTopic. */
    public static boolean sendsTopicsAsRoots() {
        return RelayConfig.ENABLED;
    }

    /** The topic menu offers Delete for the person's own topics (it deletes the root post, so the whole thread). */
    public static boolean canDeleteTopic(int account, long dialogId, TLRPC.TL_forumTopic topic) {
        return isBotForumDialog(account, dialogId) && topic != null && topic.my;
    }

    /** Debug ({@code DEBUG_AGENT op=bot-topics --es fail-rename 1}): renames fail as if the server were unreachable. */
    public static volatile boolean debugFailRename;

    /** Debug ({@code DEBUG_AGENT op=bot-topics --es fail-next-send 1}): the next text send is rejected (once). */
    public static volatile boolean debugFailNextSend;

    /** Topic titles the bridge handed out, for the chat list row before the client has loaded the topics. */
    private static final Map<String, String> uiTitles = new ConcurrentHashMap<>();

    private static String uiKey(int account, long dialogId, long topicId) {
        return account + ":" + dialogId + ":" + topicId;
    }

    /** The chat list titles of one dialog ({@code dialogId} ≠ 0) or of the whole account (logout, 0). */
    public static void forgetUiTitles(int account, long dialogId) {
        String prefix = dialogId != 0 ? account + ":" + dialogId + ":" : account + ":";
        for (String key : new ArrayList<>(uiTitles.keySet())) {
            if (key.startsWith(prefix)) {
                uiTitles.remove(key);
            }
        }
    }

    /** The bridge converted a message of a topic (or built its record): its title for the chat list row. */
    void rememberTitle(Channel channel, Post root, int topicId) {
        if (root == null || topicId == 0) {
            return;
        }
        String title = titleOf(channel, root);
        String prev = uiTitles.put(uiKey(account.account, path.directory.dialogId(channel), topicId), title);
        if (prev != null && !prev.equals(title)) {
            AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account.account).postNotificationName(NotificationCenter.dialogsNeedReload));
        }
    }

    /** {@code DialogCell}: the topic of a bot forum's newest message, or null (not a Relay bot forum, or no topic). */
    public static String dialogTopicName(int account, TLRPC.User user, org.telegram.messenger.MessageObject message) {
        if (!RelayConfig.ENABLED || user == null || !user.bot_forum_view || message == null || message.messageOwner == null) {
            return null;
        }
        long topicId = org.telegram.messenger.MessageObject.getTopicId(account, message.messageOwner, MessagesStorage.FORUM_TYPE_BOT);
        if (topicId <= 0) {
            return null;
        }
        TLRPC.TL_forumTopic topic = MessagesController.getInstance(account).getTopicsController().findTopic(-user.id, topicId);
        if (topic != null && topic.title != null && !topic.title.isEmpty()) {
            return topic.title;
        }
        return uiTitles.get(uiKey(account, user.id, topicId));
    }

    /** Debug/state: the forum DMs' channel ids. */
    Set<String> forums() {
        synchronized (shown) {
            return new LinkedHashSet<>(shown);
        }
    }
}
