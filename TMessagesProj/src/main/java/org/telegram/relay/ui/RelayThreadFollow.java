package org.telegram.relay.ui;

import android.os.Bundle;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.relay.RelayConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.LaunchActivity;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread follow (docs/relay/THREAD-FOLLOW.md): following a bot's answer into its thread, the UI side. Port of iOS
 * {@code TelegramUI/Sources/RelayThreadFollow.swift} plus the footer and title pieces
 * ({@code ChatMessageCommentFooterContentNode}, {@code ChatTitleComponent}).
 *
 * <p>The bridge ({@code RelayAgentTurns}) decides when; this class checks the person is still where they sent from,
 * opens the thread, shows "X replied in the chat", and holds the footer state of each turn's root ("X is replying…"
 * with a spinner, or "No reply yet") that {@code ChatMessageCell} reads. The footer state lives in memory only: a
 * state from an earlier run of the app (killed mid-turn) can't show, as iOS's session id ensures.
 */
public final class RelayThreadFollow {
    private RelayThreadFollow() {
    }

    private static final String TAG = "RelayThreadFollow";

    /** The footer state of a turn's root post. */
    public enum FooterState {
        /** The bot is working (or the send was just confirmed). */
        REPLYING,
        /** The bot went silent without answering. */
        NO_REPLY
    }

    private static final ConcurrentHashMap<String, FooterState> footer = new ConcurrentHashMap<>();

    private static String key(int account, long dialogId, int messageId) {
        return account + ":" + dialogId + ":" + messageId;
    }

    // MARK: - Footer ("X is replying…", "No reply yet")

    /** Bridge: the footer state of a root (null clears it); the bridge then re-sends the root so its cell lays out again. */
    public static void setFooterState(int account, long dialogId, int messageId, FooterState state) {
        FooterState before = state == null ? footer.remove(key(account, dialogId, messageId)) : footer.put(key(account, dialogId, messageId), state);
        if (before != state) {
            AndroidUtilities.runOnUIThread(() -> refreshOpenThreads(account, dialogId, messageId));
        }
    }

    /**
     * The thread of a root whose state changed, when open (anywhere in the stack): its empty-thread header ("Vitalik is
     * working on a reply…" or "No replies here yet") follows, so it never stays "working" after the turn ended.
     */
    private static void refreshOpenThreads(int account, long dialogId, int rootId) {
        BaseFragment last = LaunchActivity.getLastFragment();
        if (last == null || last.getParentLayout() == null) {
            return;
        }
        for (BaseFragment fragment : new java.util.ArrayList<>(last.getParentLayout().getFragmentStack())) {
            if (fragment instanceof ChatActivity) {
                ChatActivity chat = (ChatActivity) fragment;
                if (chat.getCurrentAccount() == account && chat.getDialogId() == dialogId && chat.isThreadChat() && chat.getThreadId() == rootId) {
                    try {
                        chat.updateReplyMessageHeader(true);
                    } catch (Throwable t) {
                        RelayConfig.logError(TAG, "thread header " + rootId, t);
                    }
                }
            }
        }
    }

    /** The footer state a root carries now, or null. */
    public static FooterState footerState(int account, long dialogId, int messageId) {
        return footer.get(key(account, dialogId, messageId));
    }

    /** The live footer state of a root in a bot's DM, or null. */
    public static FooterState footerState(int account, MessageObject message) {
        if (!RelayConfig.ENABLED || message == null || message.messageOwner == null || footer.isEmpty()) {
            return null;
        }
        return footer.get(key(account, message.getDialogId(), message.getId()));
    }

    /**
     * {@code ChatMessageCell}: the replies button's text for an agent turn ("Vitalik is replying…"; "No reply yet" at 0
     * replies), or null for the normal "N Replies".
     */
    public static String footerText(int account, MessageObject message, int replies) {
        FooterState state = footerState(account, message);
        if (state == null) {
            return null;
        }
        switch (state) {
            case REPLYING:
                return LocaleController.formatString(R.string.RelayAgentReplying, botName(account, message.getDialogId()));
            case NO_REPLY:
                return replies == 0 ? LocaleController.getString(R.string.RelayAgentNoReplyYet) : null;
        }
        return null;
    }

    /** {@code ChatMessageCell}: the replies button shows a spinner while the bot works. */
    public static boolean footerSpinner(int account, MessageObject message) {
        return footerState(account, message) == FooterState.REPLYING;
    }

    private static String botName(int account, long dialogId) {
        TLRPC.User user = dialogId > 0 ? MessagesController.getInstance(account).getUser(dialogId) : null;
        return user != null ? UserObject.getFirstName(user) : "";
    }

    // MARK: - Title ("working", "Vitalik is working")

    /**
     * {@code MessagesController.updatePrintingStrings}: a bot's typing in its DM is its agent at work: "working" in the
     * DM (title, chat list), "Vitalik is working" in a thread, whose title doesn't name it. Null: Telegram's text.
     */
    public static CharSequence typingText(int account, long dialogId, int threadId, TLRPC.User user) {
        if (!RelayConfig.ENABLED || user == null || dialogId <= 0 || !isBot(account, user.id)) {
            return null;
        }
        return threadId != 0 ? LocaleController.formatString(R.string.RelayAgentNameWorking, UserObject.getFirstName(user))
                : LocaleController.getString(R.string.RelayAgentWorking);
    }

    private static final ConcurrentHashMap<String, Boolean> bots = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> unknownBots = new ConcurrentHashMap<>();

    /**
     * True when a Telegram user is a Mattermost bot account ({@code is_bot}; Relay's TL users never set {@code bot}, so
     * Telegram's bot UI stays off). Cached per process: whether an account is a bot doesn't change.
     */
    public static boolean isBot(int account, long userTlId) {
        String key = account + ":" + userTlId;
        Boolean cached = bots.get(key);
        if (cached != null) {
            return cached;
        }
        Long unknownAt = unknownBots.get(key);
        if (unknownAt != null && System.currentTimeMillis() - unknownAt < 60_000) {
            return false; // not known a moment ago: no storage read on every typing tick
        }
        boolean bot;
        try {
            org.telegram.relay.account.RelayAccount a = org.telegram.relay.account.RelayAccount.get(account);
            String mmId = a != null ? a.db().mmId(org.telegram.relay.account.RelayDatabase.KIND_USER, userTlId) : null;
            org.telegram.relay.mattermost.model.User user = mmId != null ? a.cachedUser(mmId) : null;
            if (user == null) {
                unknownBots.put(key, System.currentTimeMillis()); // not cached yet: asked again in a minute
                return false;
            }
            bot = user.isBot;
        } catch (Throwable t) {
            unknownBots.put(key, System.currentTimeMillis());
            return false;
        }
        bots.put(key, bot);
        unknownBots.remove(key);
        return bot;
    }

    // MARK: - Events (from the bridge)

    /** Debug builds: extra latency before the automatic open's round trip is handled ({@code DEBUG_AGENT thread-open-delay}). */
    public static volatile long debugOpenDelayMs;

    /**
     * Open the thread of the person's post, if they are still on that DM screen and not doing something there. The
     * guards run again right before the thread is shown (after the {@code getDiscussionMessage} round trip). A refused
     * open is not retried: the turn's {@code openRequested} is set, so nothing opens later for that post (the footer
     * still shows the bot's work).
     */
    public static void openThread(int account, long dialogId, int rootId, boolean afterSend) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = idleDmScreen(account, dialogId, rootId, "open");
            if (chat == null) {
                return;
            }
            boolean keyboardUp = chat.isKeyboardVisible();
            RelayConfig.log(TAG, "open thread " + rootId + " of " + dialogId + " (" + (afterSend ? "after send" : "first reply") + ", keyboard " + keyboardUp + ")");
            String name = botName(account, dialogId);
            RelayThreadsUi.openThread(chat, account, dialogId, rootId, 0,
                    () -> idleDmScreen(account, dialogId, rootId, "show") == chat,
                    thread -> {
                        if (keyboardUp) {
                            // The keyboard stays up, so a follow-up goes to the thread.
                            AndroidUtilities.runOnUIThread(() -> {
                                ChatActivityEnterView field = thread.getChatActivityEnterView();
                                if (field != null && LaunchActivity.getLastFragment() == thread) {
                                    field.setFieldFocused();
                                    field.openKeyboard();
                                }
                            }, 350);
                        }
                        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.makeAccessibilityAnnouncement(
                                LocaleController.formatString(R.string.RelayAgentThreadOpened, name)), 600);
                    }, debugOpenDelayMs);
        });
    }

    /**
     * The DM screen when the person is on it and not doing something there (a follow-up being typed, a recording, a
     * selection, a search, a context menu, the attach sheet, a dialog); null otherwise (logged with {@code what}).
     */
    private static ChatActivity idleDmScreen(int account, long dialogId, int rootId, String what) {
        ChatActivity chat = frontmostChat(account, dialogId);
        if (chat == null || chat.isThreadChat()) {
            RelayConfig.log(TAG, what + " thread " + rootId + " of " + dialogId + ": not on the DM screen");
            return null;
        }
        ChatActivityEnterView enter = chat.getChatActivityEnterView();
        ActionBar actionBar = chat.getActionBar();
        CharSequence text = enter != null ? enter.getFieldText() : null;
        boolean busy = text != null && text.length() > 0 || enter != null && enter.isRecordingAudioVideo()
                || actionBar != null && (actionBar.isActionModeShowed() || actionBar.isSearchFieldVisible())
                || chat.scrimPopupWindow != null && chat.scrimPopupWindow.isShowing()
                || chat.chatAttachAlert != null && chat.chatAttachAlert.isShowing()
                || chat.getVisibleDialog() != null && chat.getVisibleDialog().isShowing();
        if (busy) {
            RelayConfig.log(TAG, what + " thread " + rootId + " of " + dialogId + ": the person is busy on the DM screen");
            return null;
        }
        return chat;
    }

    /** The bot answered in its thread (TalkBack, when that thread is open). */
    public static void answered(int account, long dialogId, int rootId) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = frontmostChat(account, dialogId);
            if (chat == null || !chat.isThreadChat() || chat.getThreadId() != rootId) {
                return;
            }
            AndroidUtilities.makeAccessibilityAnnouncement(LocaleController.formatString(R.string.RelayAgentReplied, botName(account, dialogId)));
        });
    }

    /** The bot answered in the DM, not in the thread the person may be looking at: "X replied in the chat" with Show. */
    public static void answeredInChat(int account, long dialogId, int rootId, int answerId) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = frontmostChat(account, dialogId);
            if (chat == null || !chat.isThreadChat() || chat.getThreadId() != rootId) {
                return;
            }
            String text = LocaleController.formatString(R.string.RelayAgentRepliedInChat, botName(account, dialogId));
            RelayConfig.log(TAG, "answered in the chat: " + answerId + " (thread " + rootId + " of " + dialogId + ")");
            BulletinFactory.of(chat).createSimpleBulletin(R.raw.chats_infotip, text, LocaleController.getString(R.string.RelayAgentRepliedInChatShow),
                    6_000, () -> showInChat(chat, account, dialogId, answerId)).show();
        });
    }

    /** Back to the DM (the screen under this thread when it was opened from there), at the answer. */
    private static void showInChat(ChatActivity thread, int account, long dialogId, int answerId) {
        if (thread.getParentLayout() != null) {
            List<BaseFragment> stack = thread.getParentLayout().getFragmentStack();
            int index = stack.indexOf(thread);
            if (index > 0 && stack.get(index - 1) instanceof ChatActivity) {
                ChatActivity dm = (ChatActivity) stack.get(index - 1);
                if (dm.getDialogId() == dialogId && !dm.isThreadChat() && dm.getChatMode() == 0) {
                    thread.finishFragment();
                    if (answerId != 0) {
                        AndroidUtilities.runOnUIThread(() -> dm.scrollToMessageId(answerId, 0, true, 0, true, 0), 300);
                    }
                    return;
                }
            }
        }
        Bundle args = new Bundle();
        args.putLong("user_id", dialogId);
        if (answerId != 0) {
            args.putInt("message_id", answerId);
        }
        thread.presentFragment(new ChatActivity(args));
    }

    /** The chat screen the person looks at, when it is this DM (or a thread in it) and the app is in the foreground. */
    private static ChatActivity frontmostChat(int account, long dialogId) {
        if (!RelayConfig.ENABLED || ApplicationLoader.mainInterfacePaused) {
            return null;
        }
        BaseFragment last = LaunchActivity.getLastFragment();
        if (!(last instanceof ChatActivity)) {
            return null;
        }
        ChatActivity chat = (ChatActivity) last;
        if (chat.getCurrentAccount() != account || chat.getDialogId() != dialogId || chat.getChatMode() != 0 || chat.isInPreviewMode()
                || chat.getParentActivity() == null) {
            return null;
        }
        // Not while a screen moves: an interactive swipe back, a fragment transition.
        org.telegram.ui.ActionBar.INavigationLayout layout = chat.getParentLayout();
        if (layout != null && (layout.isTransitionAnimationInProgress() || layout.isSwipeInProgress())) {
            return null;
        }
        return chat;
    }
}
