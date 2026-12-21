package org.telegram.relay.agent;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.PresenceLayer;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.KeepAwake;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.util.HashSet;
import java.util.Set;

/**
 * The keep-awake over Android (docs/relay/AGENT-OFFSCREEN.md §6; review B4, Important 5-7; D2, D3): the process's
 * {@link KeepAwake} and what its holds mean here.
 *
 * <ul>
 * <li>screen: {@code setKeepScreenOn} on the presence layer, a view in LaunchActivity's window (review B4: Telegram
 *     clears the window's {@code FLAG_KEEP_SCREEN_ON} in several places; a view's flag is collected by the window
 *     independently). Only effective while Relay is visible, as the flag;</li>
 * <li>a {@code PARTIAL_WAKE_LOCK} "relay:agent", not reference counted, re-armed with the machine's timeout;</li>
 * <li>the {@code specialUse} service {@link RelayAgentService} with the run's notification; when it cannot start
 *     ({@code ForegroundServiceStartNotAllowedException}), the fallback (§6.2): the run goes on only in front and the
 *     "paused" notification is posted while Relay is in the background;</li>
 * <li>forceVisible on the agent pages of the working accounts (and their staged popups).</li>
 * </ul>
 * The machine's holds are applied on the main thread; the effective values are in the debug state.
 */
final class RelayAgentAwake implements KeepAwake.Effector {
    private static final String TAG = "RelayAgent";
    private static final RelayAgentAwake EFFECTOR = new RelayAgentAwake();
    private static volatile KeepAwake machine;
    private static PowerManager.WakeLock wakeLock;
    private static long wakeLockSince;
    private static long wakeLockTimeout;
    private static volatile KeepAwake.Holds applied;
    private static boolean pausedPosted;
    private static boolean plainPosted;
    private static volatile String lastFgsError = "";
    private static volatile int fgsStartAttempts;
    /** One start per wanted period (a failed start is not retried in a loop; again when Relay comes to the front). */
    private static boolean startTried;
    private static final Set<Integer> forced = new HashSet<Integer>();

    private RelayAgentAwake() {
    }

    /** The process's keep-awake (created once, on SystemClock.elapsedRealtime as the sessions' clock). */
    static synchronized KeepAwake machine() {
        if (machine == null) {
            Clock clock = new Clock() {
                @Override
                public long elapsedMs() {
                    return SystemClock.elapsedRealtime();
                }

                @Override
                public long wallMs() {
                    return System.currentTimeMillis();
                }

                @Override
                public void sleep(long ms) throws InterruptedException {
                    if (ms > 0) Thread.sleep(ms);
                }
            };
            machine = new KeepAwake(clock, null, EFFECTOR, new KeepAwake.Log() {
                @Override
                public void log(String line) {
                    Log.i(TAG, line);
                }
            });
        }
        return machine;
    }

    static KeepAwake.Holds holdsNow() {
        return machine().holds();
    }

    static KeepAwake.Holds placeholderHolds() {
        return machine().holds();
    }

    // MARK: Effector (called with the machine's lock held: post only)

    @Override
    public void apply(final KeepAwake.Holds h) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                applyNow(h);
            }
        });
    }

    @Override
    public void notice(final String kind, final int account, final String bot, final String host) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if ("stopped".equals(kind)) RelayAgentNotifications.stopped(account, bot, host);
            }
        });
    }

    /** Main thread: Android follows the machine's newest holds. */
    private static void applyNow(KeepAwake.Holds ignoredStale) {
        KeepAwake.Holds h = machine().holds();
        applied = h;
        // Screen (review B4): the presence layer's keepScreenOn.
        PresenceLayer layer = RelayAgentPresence.layer(h.screen);
        if (layer != null) layer.setKeepScreenOn(h.screen);
        // The wake lock, re-armed with the machine's timeout.
        Context c = ApplicationLoader.applicationContext;
        if (h.wakeLock) {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relay:agent");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLockSince = SystemClock.elapsedRealtime();
            wakeLock.acquire(Math.max(1_000, h.wakeLockTimeoutMs));
            wakeLockTimeout = h.wakeLockTimeoutMs;
        } else if (wakeLock != null && wakeLock.isHeld()) {
            Log.i(TAG, "keep-awake: wake lock released after " + ((SystemClock.elapsedRealtime() - wakeLockSince) / 1000) + " s");
            wakeLock.release();
        }
        // The service.
        if (h.fgs) {
            if (RelayAgentService.running) {
                RelayAgentService.update(h);
            } else if (!startTried) {
                startTried = true;
                startService(c);
            }
        } else {
            startTried = false;
            if (RelayAgentService.running) {
                RelayAgentService.update(h);
                c.stopService(new Intent(c, RelayAgentService.class));
            }
        }
        // forceVisible on the working tasks' agent pages (parallel tasks: per task; a throttled page stays off).
        Set<String> want = new HashSet<String>(h.forceVisibleTasks);
        for (String k : new HashSet<String>(forcedTasks)) {
            if (!want.contains(k)) RelayAgentStage.forceVisible(accountOf(k), taskOf(k), false);
        }
        for (String k : want) RelayAgentStage.forceVisible(accountOf(k), taskOf(k), true);
        forcedTasks.clear();
        forcedTasks.addAll(want);
        forced.clear();
        forced.addAll(h.forceVisible);
        // Plain notifications.
        if (h.needsYouPlain && !plainPosted) {
            RelayAgentNotifications.needsYouPlain(h.account, h.bot, h.message, h.task);
            plainPosted = true;
        } else if (!h.needsYouPlain && plainPosted) {
            RelayAgentNotifications.cancel(RelayAgentNotifications.ID_NEEDS_YOU_PLAIN);
            plainPosted = false;
        }
        if (h.paused && !pausedPosted) {
            RelayAgentNotifications.paused(h.account, h.bot, h.host);
            pausedPosted = true;
        } else if (!h.paused && pausedPosted) {
            RelayAgentNotifications.cancel(RelayAgentNotifications.ID_PAUSED);
            pausedPosted = false;
        }
        if (h.screen || h.fgs) RelayAgentNotifications.cancel(RelayAgentNotifications.ID_STOPPED);
        if (h.nothing()) checkInvariant();
        RelayCloudHandoff.poke(); // cloud hand-off: the service may have stopped (its cap, turned off): commit now
        // The pill's "Awake" glyph follows (the sessions recompute their presence on their next tick).
    }

    /** IDLE: nothing may be held (logged as the probe did). */
    private static void checkInvariant() {
        boolean screen = RelayAgentPresence.layer(false) != null && RelayAgentPresence.layer(false).getKeepScreenOn();
        boolean wl = wakeLock != null && wakeLock.isHeld();
        boolean fv = !forced.isEmpty();
        boolean ok = !screen && !wl && !fv;
        Log.i(TAG, "keep-awake: INVARIANT " + (ok ? "ok" : "VIOLATION") + " (screen=" + screen + " wakeLock=" + wl + " forceVisible=" + fv
                + " service=" + RelayAgentService.running + ")");
    }

    /** Debug: the next starts fail as Android's refusal would (the fallback where the device allows the start). */
    static volatile boolean debugDenyStart;

    private static void startService(Context c) {
        fgsStartAttempts++;
        if (debugDenyStart) {
            lastFgsError = "ForegroundServiceStartNotAllowedException: (debug: refused by fgs-deny)";
            Log.w(TAG, "keep-awake: the service did not start: " + lastFgsError);
            machine().fgsReport(false, "ForegroundServiceStartNotAllowedException(debug)");
            return;
        }
        Intent i = new Intent(c, RelayAgentService.class).setAction(RelayAgentService.ACTION_UPDATE);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            // API 31+: ForegroundServiceStartNotAllowedException; 26-30: IllegalStateException. The fallback (§6.2).
            lastFgsError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "keep-awake: the service did not start: " + lastFgsError);
            machine().fgsReport(false, t.getClass().getSimpleName());
        }
    }

    // MARK: The service's reports

    static void serviceState(boolean up, String error) {
        machine().fgsReport(up, error);
    }

    /** The service's own dead-man fired: every run ends (the machine stopped feeding it). */
    static void deadMan() {
        machine().endAll("dead_man");
    }

    static void taskRemoved() {
        machine().endAll("task_removed");
    }

    /** Stop in the notification: the session of the run it shows stops the agent (a notification posts no presence). */
    static void notificationStop() {
        KeepAwake.Holds h = machine().holds();
        RelayAgentCoordinator c = RelayAgentCoordinator.of(h.account >= 0 ? h.account : UserConfig.selectedAccount);
        if (c != null) c.session.stopAgent(false);
        else machine().endAll("notification_stop");
    }

    /** Done in the needs-you notification (a phone hand-over, docs/relay/AGENT-PHONE.md): the hand-over ends done. */
    static void notificationDone() {
        final KeepAwake.Holds h = machine().holds();
        final RelayAgentCoordinator c = RelayAgentCoordinator.of(h.account >= 0 ? h.account : UserConfig.selectedAccount);
        if (c == null) return;
        RelayAgentPresence.off("notification-done", new Runnable() {
            @Override
            public void run() {
                c.session.finishHandOver(h.task != null && !h.task.isEmpty() ? h.task : null);
            }
        });
    }

    /** I can't in the needs-you notification. */
    static void notificationCantDo() {
        final KeepAwake.Holds h = machine().holds();
        final RelayAgentCoordinator c = RelayAgentCoordinator.of(h.account >= 0 ? h.account : UserConfig.selectedAccount);
        if (c == null) return;
        RelayAgentPresence.off("notification-cant", new Runnable() {
            @Override
            public void run() {
                // The notification shows the front request (its task): I can't ends that one only.
                c.session.declineHandOver(h.task != null && !h.task.isEmpty() ? h.task : null);
            }
        });
    }

    // MARK: Hooks

    /** The layer was (re)made: the screen hold goes onto it. */
    static void reapplyScreen() {
        KeepAwake m = machine;
        if (m == null) return;
        PresenceLayer layer = RelayAgentPresence.layer(false);
        if (layer != null) layer.setKeepScreenOn(m.holds().screen);
    }

    /** A new agent page (a staged popup) of a working account is forced visible at once. */
    static boolean forceVisibleFor(int account) {
        return forced.contains(account);
    }

    /** The task ({@code <bot>/<task>}) of the account works now: its new pages are forced visible at once. */
    static boolean forceVisibleFor(int account, String task) {
        return forcedTasks.contains(account + "|" + task);
    }

    /** The working tasks whose pages are forced visible ({@code <account>|<bot>/<task>}). */
    private static final Set<String> forcedTasks = new HashSet<String>();

    private static int accountOf(String key) {
        try {
            return Integer.parseInt(key.substring(0, key.indexOf('|')));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static String taskOf(String key) {
        return key.substring(key.indexOf('|') + 1);
    }

    static void foreground(final boolean front) {
        if (front) {
            // In front a start is allowed again (the fallback ends when the service can run).
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    startTried = false;
                    applyNow(null);
                }
            });
        }
        machine().setForeground(front);
    }

    /** The person switched accounts (review Important 6): the others' holds go. */
    static void accountSelected(int account) {
        machine().endOthers(account, "account_switch");
    }

    // MARK: Debug

    /** {@code state.keepAwake}: the machine's state with the effective values Android holds now. Main thread. */
    static JsonObject debugState(int account) {
        JsonObject o = machine().debugState(account);
        PresenceLayer layer = RelayAgentPresence.layer(false);
        LaunchActivity a = LaunchActivity.instance;
        boolean windowFlag = a != null && a.getWindow() != null
                && (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0;
        boolean viewFlag = layer != null && layer.getKeepScreenOn();
        boolean viewCollected = viewFlag && layer.isShown() && layer.isAttachedToWindow();
        o.addProperty("screenView", viewFlag);
        o.addProperty("screenWindowFlag", windowFlag);
        // What the window manager sees: a shown view's keepScreenOn or the window's flag (review B4).
        o.addProperty("screenOn", viewCollected || windowFlag);
        o.addProperty("wakeLockHeld", wakeLock != null && wakeLock.isHeld());
        o.addProperty("wakeLockHeldMs", wakeLock != null && wakeLock.isHeld() ? SystemClock.elapsedRealtime() - wakeLockSince : 0);
        o.addProperty("wakeLockTimeoutApplied", wakeLockTimeout);
        o.addProperty("serviceRunning", RelayAgentService.running);
        o.addProperty("serviceForeground", RelayAgentService.foreground);
        o.addProperty("serviceStarts", RelayAgentService.starts);
        o.addProperty("serviceLastAction", RelayAgentService.lastAction);
        o.addProperty("serviceDismissals", RelayAgentService.dismissals);
        o.addProperty("serviceDeadManInMs", RelayAgentService.running ? RelayAgentService.deadManAt - SystemClock.elapsedRealtime() : 0);
        o.addProperty("serviceDeadManFired", RelayAgentService.deadManFired);
        o.addProperty("fgsStartAttempts", fgsStartAttempts);
        o.addProperty("lastFgsError", lastFgsError);
        o.addProperty("notificationsAllowed", RelayAgentNotifications.allowed());
        o.addProperty("pausedPosted", pausedPosted);
        o.addProperty("needsYouPlainPosted", plainPosted);
        JsonArray fv = new JsonArray();
        for (RelayAgentStage.Entry e : RelayAgentStage.entries()) {
            if (e.viewer.pages == null) continue;
            for (ArticleViewer.PageLayout p : e.viewer.pages) {
                if (p != null && p.isWeb() && p.getWebView() instanceof RelayAgentWebView && ((RelayAgentWebView) p.getWebView()).isForceVisible()) {
                    fv.add(e.account);
                }
            }
        }
        o.add("forceVisiblePages", fv);
        // Every live agent WebView, staged or not (a page that left the stage must not stay forced visible).
        int forced = 0;
        for (java.util.Map.Entry<android.webkit.WebView, org.relaychat.agent.android.page.ScriptRuntime> en : org.relaychat.agent.android.page.ScriptRuntime.all().entrySet()) {
            android.webkit.WebView w = en.getKey();
            if (w instanceof RelayAgentWebView && ((RelayAgentWebView) w).isForceVisible() && !en.getValue().isGone()) forced++;
        }
        o.addProperty("agentWebViewsForced", forced);
        boolean idle = machine().holds().nothing();
        boolean held = viewFlag || (wakeLock != null && wakeLock.isHeld()) || fv.size() > 0;
        o.addProperty("effectiveInvariant", !idle || !held ? "ok" : "VIOLATION");
        o.addProperty("batterySaver", isPowerSave());
        return o;
    }

    private static boolean isPowerSave() {
        PowerManager pm = (PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isPowerSaveMode();
    }
}
