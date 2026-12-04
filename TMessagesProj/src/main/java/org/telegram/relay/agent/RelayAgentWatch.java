package org.telegram.relay.agent;

import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.LaunchActivity;

/**
 * The agent's notification tap (docs/relay/AGENT-OFFSCREEN.md §5.6; review B2): {@code org.relaychat.AGENT_WATCH}
 * opens Relay and, for "watch" and "request", watches the agent's page. The watch waits until the passcode is entered
 * (Telegram shows its passcode on resume as for any intent) and no dialog window is on top (a browser watched under
 * one would be hosted in a dialog for good, as RelayBrowserHost.openBrowser waits); at most two minutes. Main thread.
 */
final class RelayAgentWatch {
    private static final String TAG = "RelayAgent";
    static final long WAIT_MS = 120_000;
    private static int pendingAccount = -1;
    private static String pendingWhat = "";
    /** The task the tapped notification names ("" for the front task). */
    private static String pendingTask = "";
    private static long pendingUntil;
    private static boolean polling;
    private static volatile String last = "";
    private static volatile int waitedPolls;

    private RelayAgentWatch() {
    }

    static boolean onIntent(Intent intent) {
        if (intent == null || !RelayAgentNotifications.ACTION_WATCH.equals(intent.getAction())) return false;
        int account = intent.getIntExtra(RelayAgentNotifications.EXTRA_ACCOUNT, UserConfig.selectedAccount);
        String what = intent.getStringExtra(RelayAgentNotifications.EXTRA_WHAT);
        String task = intent.getStringExtra(RelayAgentNotifications.EXTRA_TASK);
        intent.setAction(null);
        last = "intent " + what + " account " + account + (task != null && !task.isEmpty() ? " task " + task : "");
        Log.i(TAG, "agent notification tapped: " + what + " (account " + account + ")");
        if ("watch".equals(what) || "request".equals(what)) {
            pendingAccount = account;
            pendingWhat = what;
            pendingTask = task != null ? task : "";
            pendingUntil = SystemClock.elapsedRealtime() + WAIT_MS;
            waitedPolls = 0;
            poll();
        }
        return true;
    }

    /** LaunchActivity.onResume (after the passcode, too): try a waiting watch now. */
    static void resumed() {
        if (pendingAccount >= 0) poll();
    }

    private static boolean blocked() {
        LaunchActivity a = LaunchActivity.instance;
        return a == null || a.isFinishing() || ApplicationLoader.mainInterfacePaused || SharedConfig.isWaitingForPasscodeEnter
                || SharedConfig.appLocked || RelayBrowserHost.dialogOnTop();
    }

    private static void poll() {
        if (polling) return;
        polling = true;
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                polling = false;
                if (pendingAccount < 0) return;
                if (SystemClock.elapsedRealtime() > pendingUntil) {
                    last = "gave up waiting (passcode or a dialog on top for " + (WAIT_MS / 1000) + " s)";
                    pendingAccount = -1;
                    return;
                }
                if (blocked()) {
                    waitedPolls++;
                    poll();
                    return;
                }
                final int account = pendingAccount;
                pendingAccount = -1;
                if (account != UserConfig.selectedAccount) {
                    last = "not watched: account " + account + " is not the one shown";
                    return;
                }
                final RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
                if (c == null) return;
                final String task = pendingTask;
                last = "watching (" + pendingWhat + (task.isEmpty() ? "" : " " + task) + ") after " + (waitedPolls * 250) + " ms of waiting";
                RelayAgentPresence.off("notification-watch", new Runnable() {
                    @Override
                    public void run() {
                        // The task the notification names; gone (or none named with several live): the list opens.
                        boolean ok = c.session.watchTask(task.isEmpty() ? null : task);
                        if (!ok && !task.isEmpty()) {
                            c.session.showTaskList(true);
                            last = last + ": the task is gone; the list opened";
                            return;
                        }
                        last = last + (ok ? ": watched" : ": no agent page to watch");
                    }
                });
            }
        }, 250);
    }

    static String debugState() {
        return last + (pendingAccount >= 0 ? " (waiting: " + (blocked() ? "blocked" : "free") + ")" : "");
    }
}
