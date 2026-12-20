package org.telegram.relay.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.relaychat.agent.session.KeepAwake;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

/**
 * The agent's notifications (docs/relay/AGENT-OFFSCREEN.md §5.6, §6.2; D2, D3): the foreground service's
 * "&lt;bot&gt; is browsing &lt;host&gt;" (low channel, Stop, tap = watch) and "&lt;bot&gt; needs you" during a hand-over
 * (high channel, the bot's cleaned message, I can't only with {@code handover_declined}, Stop; a public version on the
 * lock screen), and the plain ones: needs you after the service's cap, the paused fallback, a run stopped by the gap
 * in the background, a code card waiting, and the heads-up when attention starts under a dialog.
 */
final class RelayAgentNotifications {
    static final String CH_BROWSING = "relay_agent_browsing";
    static final String CH_NEEDS_YOU = "relay_agent_needs_you";
    static final int ID_SERVICE = 0x52414731;
    static final int ID_NEEDS_YOU_PLAIN = 0x52414732;
    static final int ID_PAUSED = 0x52414733;
    static final int ID_STOPPED = 0x52414734;
    static final int ID_EVAL = 0x52414735;
    static final int ID_HEADS_UP = 0x52414736;
    static final int ID_CONSENT = 0x52414737;
    /** Cloud hand-off: "<bot> continues in the cloud: <site>" (replaces "paused" for a task that moved). */
    static final int ID_CLOUD = 0x52414738;
    static final String ACTION_WATCH = "org.relaychat.AGENT_WATCH";
    static final String EXTRA_ACCOUNT = "relay_agent_account";
    static final String EXTRA_WHAT = "relay_agent_what";
    /** Parallel tasks: the task key ({@code <bot>/<task>}) a tap watches ("" or absent: the front task, or the list). */
    static final String EXTRA_TASK = "relay_agent_task";

    private RelayAgentNotifications() {
    }

    static Context context() {
        return ApplicationLoader.applicationContext;
    }

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH_BROWSING) == null) {
            NotificationChannel ch = new NotificationChannel(CH_BROWSING, LocaleController.getString(R.string.RelayAgentChannelBrowsing), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_NEEDS_YOU) == null) {
            NotificationChannel ch = new NotificationChannel(CH_NEEDS_YOU, LocaleController.getString(R.string.RelayAgentChannelNeedsYou), NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
        }
    }

    /**
     * Independent review (minor): the bot's display name (and its message) as the cards and the pill show them, without
     * bidi controls or invisible format characters, joined and capped (AgentText.clean, iOS review #9).
     */
    static String botName(String bot) {
        String b = org.relaychat.agent.policy.AgentText.clean(bot, 60);
        return b.isEmpty() ? LocaleController.getString(R.string.RelayAgentDefaultName) : b;
    }

    private static String cleanText(String text) {
        return org.relaychat.agent.policy.AgentText.clean(text);
    }

    private static String cleanHost(String host) {
        return org.relaychat.agent.policy.AgentText.clean(host, 100);
    }

    static boolean allowed() {
        try {
            return NotificationManagerCompat.from(context()).areNotificationsEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Opens Relay and watches the agent's page (after a passcode, with no dialog on top, review B2). */
    static PendingIntent watchIntent(Context c, int account, String what) {
        return watchIntent(c, account, what, "");
    }

    /**
     * As above for one task: the data URI and the request code carry the task, so each task's notification opens its
     * own task (docs relay-agent-tasks.md "Keep-awake and the background").
     */
    static PendingIntent watchIntent(Context c, int account, String what, String task) {
        Intent i = new Intent(c, LaunchActivity.class);
        i.setAction(ACTION_WATCH);
        i.putExtra(EXTRA_ACCOUNT, account);
        i.putExtra(EXTRA_WHAT, what);
        String t = task != null ? task : "";
        i.putExtra(EXTRA_TASK, t);
        i.setData(android.net.Uri.parse("relay-agent://watch/" + account + "/" + android.net.Uri.encode(t) + "/" + what));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(c, 0x5241 + account * 8 + what.hashCode() % 7 + 31 * t.hashCode(), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** The attention notification id of one task (the heads-up while a dialog is on top). */
    static int headsUpId(int account, String task) {
        return task == null || task.isEmpty() ? ID_HEADS_UP : ID_HEADS_UP + 0x100 + ((account * 31 + task.hashCode()) & 0xffff);
    }

    /** An action handled by the service (an explicit intent: an FGS start exemption, review Important 7). */
    static PendingIntent serviceIntent(Context c, String action, int request) {
        Intent i = new Intent(c, RelayAgentService.class).setAction(action);
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        return Build.VERSION.SDK_INT >= 26 ? PendingIntent.getForegroundService(c, request, i, flags) : PendingIntent.getService(c, request, i, flags);
    }

    /** The service's notification for {@code h}: browsing or needs you. */
    static Notification service(Context c, KeepAwake.Holds h) {
        channels(c);
        boolean needs = "needs_you".equals(h.notification);
        // In front the pill and the glow already ask (§5.3): the needs-you notification alerts (high channel, heads-up)
        // only while Relay is in the background; going there re-posts it on the high channel.
        boolean alert = needs && ApplicationLoader.mainInterfacePaused;
        String bot = botName(h.bot);
        String host = !cleanHost(h.host).isEmpty() ? cleanHost(h.host) : LocaleController.getString(R.string.RelayAgentAPage);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, alert ? CH_NEEDS_YOU : CH_BROWSING)
                .setSmallIcon(R.drawable.notification)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(watchIntent(c, Math.max(0, h.account), needs ? "request" : "watch", h.runs > 1 && !needs ? "" : h.task))
                .setDeleteIntent(serviceIntent(c, RelayAgentService.ACTION_DISMISSED, 3))
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
        if (h.lines.size() > 1) {
            // Parallel tasks: one line per task ("Vitalik · flights — github.com — working"); Stop is Stop all.
            NotificationCompat.InboxStyle inbox = new NotificationCompat.InboxStyle();
            for (String line : h.lines) inbox.addLine(cleanText(line));
            String title = !h.title.isEmpty() ? cleanText(h.title) : LocaleController.formatPluralString("RelayAgentTasksBrowsing", h.lines.size()); // lines.size() > 1 here
            inbox.setBigContentTitle(title);
            b.setContentTitle(title)
                    .setContentText(needs ? (!cleanText(h.message).isEmpty() ? cleanText(h.message) : LocaleController.getString(R.string.RelayAgentTapToSeeTasks)) : LocaleController.getString(R.string.RelayAgentTapToWatch))
                    .setStyle(inbox)
                    .setOnlyAlertOnce(!alert)
                    .setCategory(needs ? NotificationCompat.CATEGORY_REMINDER : NotificationCompat.CATEGORY_PROGRESS)
                    .setPriority(alert ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_LOW);
            if (needs) {
                b.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setPublicVersion(new NotificationCompat.Builder(c, CH_NEEDS_YOU).setSmallIcon(R.drawable.notification)
                                .setContentTitle(LocaleController.getString(R.string.RelayAgentAnAgentNeedsYou)).build());
                if (h.declinable) b.addAction(0, LocaleController.getString(R.string.RelayAgentICant), serviceIntent(c, RelayAgentService.ACTION_CANT, 2));
            }
            b.addAction(0, LocaleController.getString(R.string.RelayAgentStopAll), serviceIntent(c, RelayAgentService.ACTION_STOP, 1));
            return b.build();
        }
        if (needs) {
            String message = !cleanText(h.message).isEmpty() ? cleanText(h.message) : LocaleController.formatString(R.string.RelayAgentNeedsYouOn, bot, host);
            b.setContentTitle(LocaleController.formatString(R.string.RelayAgentNeedsYou, bot))
                    .setContentText(message)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setPriority(alert ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_LOW)
                    .setOnlyAlertOnce(!alert)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(new NotificationCompat.Builder(c, CH_NEEDS_YOU).setSmallIcon(R.drawable.notification)
                            .setContentTitle(LocaleController.getString(R.string.RelayAgentAnAgentNeedsYou)).build());
            if (h.phone) b.addAction(0, LocaleController.getString(R.string.RelayAgentDone), serviceIntent(c, RelayAgentService.ACTION_DONE, 4));
            if (h.declinable) b.addAction(0, LocaleController.getString(R.string.RelayAgentICant), serviceIntent(c, RelayAgentService.ACTION_CANT, 2));
            b.addAction(0, LocaleController.getString(R.string.RelayAgentStop), serviceIntent(c, RelayAgentService.ACTION_STOP, 1));
        } else {
            // D2: always "<bot> is browsing <host>" with Stop; a phone run says "is using <app>".
            b.setContentTitle(LocaleController.formatString(h.phone ? R.string.RelayAgentIsUsing : R.string.RelayAgentIsBrowsing, bot, host))
                    .setContentText(LocaleController.getString(R.string.RelayAgentTapToWatch))
                    .setOnlyAlertOnce(true)
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .addAction(0, LocaleController.getString(R.string.RelayAgentStop), serviceIntent(c, RelayAgentService.ACTION_STOP, 1));
        }
        return b.build();
    }

    private static void post(int id, Notification n) {
        try {
            NotificationManagerCompat.from(context()).notify(id, n);
        } catch (SecurityException e) {
            android.util.Log.w("RelayAgent", "notification not allowed: " + e.getMessage());
        }
    }

    static void cancel(int id) {
        NotificationManagerCompat.from(context()).cancel(id);
    }

    private static NotificationCompat.Builder plain(Context c, String channel, String title, String text) {
        channels(c);
        return new NotificationCompat.Builder(c, channel)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true);
    }

    /** D3: the hand-over outlived the service's cap; the hand-over stays open and this stays. */
    static void needsYouPlain(int account, String bot, String message) {
        needsYouPlain(account, bot, message, "");
    }

    static void needsYouPlain(int account, String bot, String message, String task) {
        Context c = context();
        bot = botName(bot);
        message = cleanText(message);
        post(ID_NEEDS_YOU_PLAIN, plain(c, CH_NEEDS_YOU, LocaleController.formatString(R.string.RelayAgentNeedsYou, bot), !message.isEmpty() ? message : LocaleController.getString(R.string.RelayAgentOpenToFinish))
                .setContentIntent(watchIntent(c, account, "request", task)).setCategory(NotificationCompat.CATEGORY_REMINDER).build());
    }

    /** §6.2: the fallback (no service) while Relay is in the background. */
    static void paused(int account, String bot, String host) {
        Context c = context();
        bot = botName(bot);
        host = cleanHost(host);
        post(ID_PAUSED, plain(c, CH_BROWSING, LocaleController.formatString(R.string.RelayAgentPaused, bot), LocaleController.formatString(R.string.RelayAgentPausedText, host.isEmpty() ? LocaleController.getString(R.string.RelayAgentThePage) : host)).setContentIntent(watchIntent(c, account, "open")).build());
    }

    /**
     * Cloud hand-off (docs relay-cloud-handoff.md, "Indicators"): one notification when pages move; it replaces the
     * "paused" (and "stopped") notification for a task that moved.
     */
    static void continuesInCloud(int account, String bot, String sites) {
        Context c = context();
        bot = botName(bot);
        cancel(ID_PAUSED);
        cancel(ID_STOPPED);
        post(ID_CLOUD, plain(c, CH_BROWSING, LocaleController.formatString(R.string.RelayAgentContinuesInCloud, bot, sites), LocaleController.formatString(R.string.RelayAgentContinuesInCloudText, bot))
                .setContentIntent(watchIntent(c, account, "open")).setTimeoutAfter(60 * 60_000L).build());
    }

    static void cancelCloud() {
        cancel(ID_CLOUD);
    }

    /** Review minor: a run ended by the gap while Relay is in the background. */
    static void stopped(int account, String bot, String host) {
        Context c = context();
        bot = botName(bot);
        host = cleanHost(host);
        post(ID_STOPPED, plain(c, CH_BROWSING, LocaleController.formatString(R.string.RelayAgentStoppedBrowsing, bot), LocaleController.formatString(R.string.RelayAgentStoppedBrowsingText, host.isEmpty() ? LocaleController.getString(R.string.RelayAgentThePage) : host)).setContentIntent(watchIntent(c, account, "open")).setTimeoutAfter(30 * 60_000L).build());
    }

    /** §5.6: a code card waits while Relay is in the background. */
    static void evalWaiting(int account, String bot, String host) {
        Context c = context();
        bot = botName(bot);
        host = cleanHost(host);
        post(ID_EVAL, plain(c, CH_NEEDS_YOU, LocaleController.formatString(R.string.RelayAgentWantsCode, bot, host == null || host.isEmpty() ? LocaleController.getString(R.string.RelayAgentAPage) : host), LocaleController.getString(R.string.RelayAgentOpenToReview))
                .setContentIntent(watchIntent(c, account, "card")).setPriority(NotificationCompat.PRIORITY_HIGH).build());
    }

    static void cancelEvalWaiting() {
        cancel(ID_EVAL);
    }

    /** iOS review #6: the permission card waits while Relay is in the background; the tap opens Relay with it. */
    static void consentWaiting(int account, String bot, String host) {
        Context c = context();
        bot = botName(bot);
        host = cleanHost(host);
        post(ID_CONSENT, plain(c, CH_NEEDS_YOU, LocaleController.formatString(R.string.RelayAgentWantsBrowser, bot), (host == null || host.isEmpty() ? "" : LocaleController.formatString(R.string.RelayAgentWantsToOpen, host) + " ")
                + LocaleController.getString(R.string.RelayAgentOpenToAllow))
                .setContentIntent(watchIntent(c, account, "card")).setPriority(NotificationCompat.PRIORITY_HIGH).build());
    }

    static void cancelConsentWaiting() {
        cancel(ID_CONSENT);
    }

    /** §5.1 / D6: attention started while a dialog window is on top (the pill and glow are not over it). */
    static void headsUpNeedsYou(int account, String bot, String message) {
        headsUpNeedsYou(account, bot, message, "");
    }

    /** Parallel tasks: a heads-up per task ("Vitalik · flights needs you"); its tap watches that task. */
    static void headsUpNeedsYou(int account, String bot, String message, String task) {
        Context c = context();
        bot = botName(bot);
        int id = headsUpId(account, task);
        HEADS_UP.add(id);
        post(id, plain(c, CH_NEEDS_YOU, LocaleController.formatString(R.string.RelayAgentNeedsYou, bot), cleanText(message))
                .setContentIntent(watchIntent(c, account, "request", task)).setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER).build());
    }

    private static final java.util.Set<Integer> HEADS_UP = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());

    static void cancelHeadsUp() {
        cancel(ID_HEADS_UP);
        synchronized (HEADS_UP) {
            for (Integer id : HEADS_UP) cancel(id);
            HEADS_UP.clear();
        }
    }

    static void cancelHeadsUp(int account, String task) {
        int id = headsUpId(account, task);
        HEADS_UP.remove(id);
        cancel(id);
    }
}
