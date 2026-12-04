package org.telegram.relay.bridge;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.MattermostException;
import org.telegram.relay.mattermost.actions.AgentApprovalChoice;
import org.telegram.relay.mattermost.actions.PostActionAnswers;
import org.telegram.relay.mattermost.actions.PostActionButton;
import org.telegram.relay.mattermost.actions.PostActionLayout;
import org.telegram.relay.mattermost.actions.PostActionPayload;
import org.telegram.relay.mattermost.model.Channel;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.relay.mattermost.model.PostDraft;
import org.telegram.relay.mattermost.model.User;
import org.telegram.relay.mattermost.text.MarkdownToEntities;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Buttons under posts (docs/relay-post-actions.md; iOS {@code AttachmentConverter} + {@code PostActions.swift} +
 * {@code MattermostPostActions.swift}). The rules are the pure-Java {@code org.telegram.relay.mattermost.actions}
 * ({@link PostActionLayout}, JVM-tested); this class maps them onto Telegram:
 *
 * <ul>
 *   <li>Conversion ({@link #apply}): the buttons become the message's {@code TL_replyInlineMarkup} of callback buttons
 *       whose data is a {@link PostActionPayload} (disabled and answered buttons: {@code inlineButtonTypeDisabled}).
 *       Mattermost's {@code good}/{@code success}, {@code danger} and {@code primary} map to the fork's
 *       {@code KeyboardButtonStyle}.</li>
 *   <li>A tap is Telegram's {@code messages.getBotCallbackAnswer} ({@code SendMessagesHelper.sendCallback}), answered
 *       here ({@link #getBotCallbackAnswer}) off the bridge executor, so the button's progress shows until the call is
 *       done:
 *       <ul>
 *         <li>{@code mm-action}: {@code POST /posts/{post}/actions/{id}} (with the option a menu picked,
 *             {@code RelayPostActionsUi}); the integration's ephemeral answer within 1.5 s becomes the answer's text
 *             (Telegram's in-chat alert from the bot), a later one goes into the chat as usual
 *             ({@code RelayComposer.onEphemeral}). The integration's update arrives as {@code post_edited}.</li>
 *         <li>{@code mm-reply}: the approval command posted as the user's own post in the prompt's channel and thread
 *             ({@code POST /posts}, never {@code /commands/execute}); the answer is remembered
 *             ({@link PostActionAnswers}, the account's kv table) and the prompt re-emitted with one disabled
 *             "✓ &lt;choice&gt;" button.</li>
 *       </ul>
 *       Failures answer with an alert carrying the server's message; tapping again retries.</li>
 * </ul>
 */
public final class RelayPostActions {
    private static final String TAG = RelayConfig.TAG_BRIDGE;
    /** How long an action waits for its integration's ephemeral answer (iOS: 15 × 100 ms). */
    private static final long EPHEMERAL_WAIT_MS = 1500;

    private RelayPostActions() {
    }

    // MARK: - Conversion

    /** Sets the post's buttons on its (text) message, if it has any. */
    static void apply(RelayAccount account, Post post, TLRPC.TL_message m) {
        try {
            List<List<PostActionButton>> rows = buttons(account, post);
            if (rows.isEmpty()) {
                return;
            }
            TLRPC.TL_replyInlineMarkup markup = new TLRPC.TL_replyInlineMarkup();
            for (List<PostActionButton> row : rows) {
                TL_keyboard.TL_keyboardInlineButtonRow tlRow = new TL_keyboard.TL_keyboardInlineButtonRow();
                for (PostActionButton button : row) {
                    tlRow.buttons.add(tlButton(button, post.rootId));
                }
                markup.rows.add(tlRow);
            }
            m.reply_markup = markup;
            m.flags |= TLObject.FLAG_6;
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "post actions of " + post.id, t);
        }
    }

    static List<List<PostActionButton>> buttons(RelayAccount account, Post post) {
        com.google.gson.JsonElement attachments = post.props != null ? post.props.get("attachments") : null;
        return PostActionLayout.buttons(post.message, attachments, isFromBot(account, post), () -> answers(account).answered(post.id));
    }

    /** A bot's post: {@code props.from_bot} or an {@code is_bot} author. */
    static boolean isFromBot(RelayAccount account, Post post) {
        if (post.isFromBot()) {
            return true;
        }
        if (post.userId == null || post.userId.isEmpty() || post.userId.equals(account.session.userId)) {
            return false;
        }
        User user = account.cachedUser(post.userId);
        return user != null && user.isBot;
    }

    private static TL_keyboard.TL_keyboardInlineButton tlButton(PostActionButton button, String rootId) {
        TL_keyboard.TL_keyboardInlineButton tl = new TL_keyboard.TL_keyboardInlineButton();
        tl.text = button.title;
        PostActionPayload payload = PostActionPayload.of(button, rootId);
        if (payload == null) {
            tl.type = new TL_keyboard.TL_inlineButtonTypeDisabled();
        } else {
            TL_keyboard.TL_inlineButtonTypeCallback callback = new TL_keyboard.TL_inlineButtonTypeCallback();
            callback.data = payload.encode();
            tl.type = callback;
        }
        if (button.style != PostActionButton.Style.PLAIN) {
            TL_keyboard.KeyboardButtonStyle style = new TL_keyboard.KeyboardButtonStyle();
            style.bg_success = button.style == PostActionButton.Style.SUCCESS;
            style.bg_danger = button.style == PostActionButton.Style.DANGER;
            style.bg_primary = button.style == PostActionButton.Style.PRIMARY;
            tl.style = style;
        }
        return tl;
    }

    static PostActionAnswers answers(RelayAccount account) {
        return new PostActionAnswers(new PostActionAnswers.Store() {
            @Override
            public String get(String key) {
                return account.db().kv(key);
            }

            @Override
            public void put(String key, String value) {
                account.db().putKv(key, value);
            }
        });
    }

    // MARK: - Taps

    static void register(Map<Class<?>, RelayHandlers.Handler> map) {
        map.put(TLRPC.TL_messages_getBotCallbackAnswer.class, (bridge, account, req) ->
                getBotCallbackAnswer(bridge, account, (TLRPC.TL_messages_getBotCallbackAnswer) req));
    }

    /** {@code messages.getBotCallbackAnswer} of one of our buttons (bridge executor; the call itself runs on its own thread). */
    static TLObject getBotCallbackAnswer(RelayBridge bridge, RelayAccount account, TLRPC.TL_messages_getBotCallbackAnswer req) throws Exception {
        PostActionPayload payload = PostActionPayload.decode(req.data);
        if (payload == null) {
            return answer(null, false);
        }
        RelayReadPath path = RelayReadPath.of(account);
        long dialogId = path.directory.dialogIdOf(req.peer);
        String channelId = path.directory.channelIdOf(req.peer);
        RelayHistory.Unit unit = channelId != null ? path.history.unitAt(channelId, req.msg_id) : null;
        if (unit == null) {
            return answer(LocaleController.getString(R.string.RelayPostActionNotOnServer), true);
        }
        Post post = unit.layout.post;
        String selected = payload.isAction() ? takeSelection(account.account, dialogId, req.msg_id, req.data) : null;
        RelayBridge.Deferred deferred = bridge.defer();
        Thread worker = new Thread(() -> {
            TLObject response;
            try {
                response = payload.isAction() ? performAction(account, post, payload, selected) : sendReply(bridge, account, post, payload);
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "post action " + payload.kind + " on " + post.id + " failed", t);
                response = answer(describe(t), true);
            }
            deferred.complete(response);
        }, "RelayPostAction");
        worker.start();
        return RelayBridge.DEFERRED;
    }

    private static TLObject performAction(RelayAccount account, Post post, PostActionPayload payload, String selected) throws MattermostException {
        Waiter waiter = new Waiter(account, post.channelId);
        waiters.add(waiter);
        try {
            com.google.gson.JsonObject response = account.client.performPostAction(post.id, payload.integration.id, selected, payload.integration.cookie);
            RelayConfig.log(TAG, "action: " + payload.integration.id + " on " + post.id + (selected != null ? " (" + selected + ")" : "") + " → " + response);
            // The integration's ephemeral answer, if any, comes over the WebSocket right after the response.
            Post ephemeral = waiter.await(EPHEMERAL_WAIT_MS);
            if (ephemeral != null) {
                String text = ephemeralText(ephemeral);
                if (!text.isEmpty()) {
                    return answer(text, false);
                }
            }
            return answer(null, false);
        } finally {
            waiters.remove(waiter);
        }
    }

    private static TLObject sendReply(RelayBridge bridge, RelayAccount account, Post prompt, PostActionPayload payload) throws MattermostException {
        // Only the exact commands a prompt can name, and only under a bot's prompt that still names this one: the
        // post as the server has it now (iOS sendApprovalReply).
        Post fresh = account.client.post(prompt.id);
        com.google.gson.JsonElement attachments = fresh != null && fresh.props != null ? fresh.props.get("attachments") : null;
        if (fresh == null || fresh.isDeleted() || !isFromBot(account, fresh)
                || !org.telegram.relay.mattermost.actions.AgentApprovalPrompt.stillAsks(fresh.message, attachments, payload.command, payload.choice)) {
            return answer(LocaleController.getString(R.string.RelayPostActionChanged), true);
        }
        prompt = fresh;
        RelayReadPath.of(account).history.rememberPost(fresh);
        // The user's own post, in the prompt's channel and thread (not a reply to the prompt, not a slash command).
        PostDraft draft = new PostDraft(prompt.channelId, payload.command).rootId(prompt.rootId != null ? prompt.rootId : "");
        Post sent = account.client.createPost(draft);
        RelayConfig.log(TAG, "approval: " + payload.choice.rawValue + " for " + prompt.id + " → " + (sent != null ? sent.id : "?"));
        answers(account).remember(prompt.id, payload.choice);
        String channelId = prompt.channelId;
        String postId = prompt.id;
        bridge.post(() -> RelayLive.of(bridge, account).reemitPost(channelId, postId));
        return answer(null, false);
    }

    private static TLRPC.TL_messages_botCallbackAnswer answer(String message, boolean alert) {
        TLRPC.TL_messages_botCallbackAnswer answer = new TLRPC.TL_messages_botCallbackAnswer();
        if (message != null) {
            answer.message = message;
            answer.flags |= TLObject.FLAG_0;
            answer.alert = alert;
        }
        answer.cache_time = 0;
        return answer;
    }

    private static String describe(Throwable t) {
        if (t instanceof MattermostException) {
            MattermostException e = (MattermostException) t;
            if (e.getAppError() != null && e.getAppError().message != null && !e.getAppError().message.isEmpty()) {
                return e.getAppError().message;
            }
            if (e.getKind() == MattermostException.Kind.TRANSPORT) {
                return LocaleController.getString(R.string.RelayPostActionUnreachable);
            }
        }
        String message = t.getMessage();
        return message != null && !message.isEmpty() ? message : t.getClass().getSimpleName();
    }

    private static String ephemeralText(Post post) {
        String markdown = post.message != null ? post.message : "";
        try {
            return MarkdownToEntities.convert(markdown, new MarkdownToEntities.Options()).getText().trim();
        } catch (Throwable t) {
            return markdown.trim();
        }
    }

    // MARK: - Ephemeral answers

    private static final class Waiter {
        final RelayAccount account;
        final String channelId;
        final AtomicReference<Post> post = new AtomicReference<>();

        Waiter(RelayAccount account, String channelId) {
            this.account = account;
            this.channelId = channelId;
        }

        Post await(long timeoutMs) {
            long until = System.currentTimeMillis() + timeoutMs;
            synchronized (this) {
                while (post.get() == null) {
                    long left = until - System.currentTimeMillis();
                    if (left <= 0) {
                        break;
                    }
                    try {
                        wait(left);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            return post.get();
        }

        void deliver(Post value) {
            synchronized (this) {
                post.compareAndSet(null, value);
                notifyAll();
            }
        }
    }

    private static final List<Waiter> waiters = new CopyOnWriteArrayList<>();

    /**
     * {@code ephemeral_message} (bridge executor, before {@code RelayComposer} writes it into the chat): hands it to an
     * action waiting in its channel. False when nobody waits.
     */
    static boolean deliverEphemeral(RelayAccount account, Post post) {
        boolean delivered = false;
        for (Waiter waiter : waiters) {
            if (waiter.account == account && waiter.channelId.equals(post.channelId) && waiter.post.get() == null) {
                waiter.deliver(post);
                delivered = true;
            }
        }
        if (delivered) {
            RelayConfig.log(TAG, "live: ephemeral message in " + post.channelId + " answers an action");
        }
        return delivered;
    }

    // MARK: - Menus (RelayPostActionsUi)

    /** Options a menu picked, until its callback request takes them: account:dialog:msg:data → value. */
    private static final Map<String, String> selections = new ConcurrentHashMap<>();

    private static String selectionKey(int account, long dialogId, int msgId, byte[] data) {
        return account + ":" + dialogId + ":" + msgId + ":" + org.telegram.messenger.Utilities.bytesToHex(data);
    }

    /** Our action of a callback button's data, or null. */
    public static PostActionPayload payload(byte[] data) {
        return PostActionPayload.decode(data);
    }

    /** The UI picked {@code value} for the menu of {@code data}; the next callback request for it sends the option. */
    public static void select(int account, long dialogId, int msgId, byte[] data, String value) {
        selections.put(selectionKey(account, dialogId, msgId, data), value);
    }

    public static boolean hasSelection(int account, long dialogId, int msgId, byte[] data) {
        return selections.containsKey(selectionKey(account, dialogId, msgId, data));
    }

    private static String takeSelection(int account, long dialogId, int msgId, byte[] data) {
        return selections.remove(selectionKey(account, dialogId, msgId, data));
    }

    /**
     * A menu's options: its static options, or the known users or channels for dynamic menus ({@code data_source}),
     * as Mattermost's own clients offer them. From caches only (no network; any thread).
     */
    public static List<PostActionButton.Option> menuOptions(int accountNum, PostActionButton.Integration integration) {
        RelayAccount account = RelayAccount.get(accountNum);
        if (account == null || integration.dataSource.isEmpty()) {
            return integration.options;
        }
        RelayDirectory.Snapshot snapshot = RelayReadPath.of(account).directory.cachedSnapshot();
        if (snapshot == null) {
            return integration.options;
        }
        List<PostActionButton.Option> options = new ArrayList<>();
        if ("users".equals(integration.dataSource)) {
            // The people the user has DMs with: the users this device knows.
            for (String userId : snapshot.dmByUser.keySet()) {
                User user = account.cachedUser(userId);
                if (user == null || user.isBot || user.deleteAt != 0 || userId.equals(account.session.userId)) {
                    continue;
                }
                String name = user.getFullName();
                options.add(new PostActionButton.Option(name.isEmpty() ? "@" + user.username : name + " (@" + user.username + ")", user.id));
            }
        } else if ("channels".equals(integration.dataSource)) {
            for (Channel channel : snapshot.channels.values()) {
                if (channel.isDirect() || channel.isGroup()) {
                    continue;
                }
                String name = channel.displayName != null && !channel.displayName.isEmpty() ? channel.displayName : channel.name;
                options.add(new PostActionButton.Option(name, channel.id));
            }
        } else {
            return integration.options;
        }
        Collections.sort(options, (a, b) -> a.text.compareToIgnoreCase(b.text));
        return options;
    }
}
