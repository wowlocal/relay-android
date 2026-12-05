package org.telegram.relay.agent;

import android.os.Bundle;
import android.util.Log;

import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AppTasks;
import org.relaychat.agent.apps.Util;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.relay.bridge.RelayHooks;
import org.telegram.relay.bridge.RelayPermalinks;
import org.telegram.relay.ui.RelayThreadsUi;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.LaunchActivity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * App tasks (docs/relay-widget-tasks.md in the iOS repo; iOS {@code RelayAppTasksHost.swift}): Relay's side of
 * {@code relay.agent.task}: open a task (its page while it waits on the person, else its topic in the bot's chat), ask
 * the person once per app about automatic purchases, and the app menu's "Automatic Purchases" switch.
 */
final class RelayAppTasksHost implements AppTasks.Host {
    private static final String TAG = "RelayAppTasks";
    /** How long the purchase question waits for the person. */
    private static final long ASK_TIMEOUT_S = 120;

    private final RelayAgentCoordinator coordinator;

    RelayAppTasksHost(RelayAgentCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    @Override
    public boolean open(String appId, JsonObject task) {
        String state = Util.str(task, "state");
        String page = Util.str(task, "page_task");
        String bot = Util.str(task, "bot_user_id");
        // Waiting on the person (a hand-over or Take over): the page itself, with its request card.
        if ("needs_you".equals(state) && page != null && !page.isEmpty() && bot != null) {
            if (coordinator.session.watchTask(bot + "/" + page)) return true;
        }
        final String root = Util.str(task, "root_id");
        final String channel = Util.str(task, "channel_id");
        final int account = coordinator.account;
        if (root == null || root.isEmpty()) {
            return channel != null && openChat(account, channel);
        }
        RelayPermalinks.resolvePost(account, root, true, (d, error) -> {
            BaseFragment fragment = LaunchActivity.getSafeLastFragment();
            if (fragment == null) return;
            if (d == null || d.kind == RelayPermalinks.Destination.Kind.ERROR) {
                Log.w(TAG, "open: topic " + root + " not found (" + error + "); the chat");
                if (channel != null) openChat(account, channel);
                return;
            }
            MessagesController mc = MessagesController.getInstance(d.account);
            mc.putUsers(d.users, false);
            mc.putChats(d.chats, false);
            int rootMessage = d.rootMessageId != 0 ? d.rootMessageId : d.messageId;
            if (rootMessage != 0) {
                RelayThreadsUi.openThread(fragment, d.account, d.dialogId, rootMessage, 0);
            } else {
                openChat(account, channel);
            }
        });
        return true;
    }

    private static boolean openChat(final int account, final String channel) {
        final long dialogId = RelayHooks.dialogIdOfChannel(account, channel);
        if (dialogId == 0) return false;
        AndroidUtilities.runOnUIThread(() -> {
            Bundle args = new Bundle();
            if (dialogId > 0) {
                args.putLong("user_id", dialogId);
            } else {
                args.putLong("chat_id", -dialogId);
            }
            BaseFragment last = LaunchActivity.getLastFragment();
            if (last != null) last.presentFragment(new ChatActivity(args));
        });
        return true;
    }

    @Override
    public Boolean askAutoConfirm(String appId, final String appName) {
        final AtomicReference<Boolean> answer = new AtomicReference<Boolean>();
        final AtomicReference<AlertDialog> shown = new AtomicReference<AlertDialog>();
        final CountDownLatch done = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment fragment = LaunchActivity.getSafeLastFragment();
            if (fragment == null || fragment.getParentActivity() == null) {
                done.countDown();
                return;
            }
            AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
            b.setTitle("Let " + appName + " buy without asking?");
            b.setMessage(appName + "'s tasks will pay at the last step without stopping for you. You can turn this off in the app's menu (Automatic Purchases).");
            b.setPositiveButton("Allow Automatic Purchases", (d, w) -> {
                answer.set(true);
                done.countDown();
            });
            b.setNegativeButton("Ask Before Paying", (d, w) -> {
                answer.set(false);
                done.countDown();
            });
            // Back or a tap outside decides nothing (as iOS, whose alert has no such way out): the task does not start.
            b.setOnCancelListener(d -> done.countDown());
            AlertDialog dialog = b.create();
            shown.set(dialog);
            fragment.showDialog(dialog);
        });
        boolean answered = false;
        try {
            answered = done.await(ASK_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!answered) {
            // Nobody answered in time: the question goes, so a late tap cannot store a choice nobody waits for.
            AndroidUtilities.runOnUIThread(() -> {
                AlertDialog dialog = shown.get();
                if (dialog != null) dialog.dismiss();
            });
        }
        return answer.get();
    }

    /** The app menu's switch: shown once the person decided for this app (the first {@code confirm: none} task asks). */
    static ItemOptions addMenuItem(ItemOptions menu, RelayApps apps, final String appId) {
        final AppTasks tasks = apps != null && apps.owner != null && apps.owner.agent != null ? apps.owner.agent.tasks : null;
        final Boolean auto = tasks != null ? tasks.policy(appId) : null;
        if (auto == null) return menu;
        return menu.add(org.telegram.messenger.R.drawable.msg_payment_card, "Automatic Purchases: " + (auto ? "On" : "Off"),
                auto ? "Tasks pay without asking" : "Tasks stop before paying", () -> new Thread(() -> {
                    boolean stored = tasks.setPolicy(appId, !auto);
                    Log.i(TAG, "automatic purchases for " + appId + " " + (!auto ? "on" : "off") + " from the menu: " + stored);
                }, "relay-task-policy").start());
    }
}
