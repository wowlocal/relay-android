package org.telegram.relay.agent;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.relaychat.agent.session.KeepAwake;

/**
 * The agent's foreground service (docs/relay/AGENT-OFFSCREEN.md §6; review Important 7): type {@code specialUse}, no
 * work of its own. It keeps Relay's process, its network and the agent's page running while the person locks the
 * phone or uses another app, and carries the run's notification ("&lt;bot&gt; is browsing &lt;host&gt;" with Stop; "&lt;bot&gt;
 * needs you" during a hand-over).
 *
 * <ul>
 * <li>{@code onStartCommand} always calls {@code startForeground} first (a state that went IDLE meanwhile is then
 *     stopped), so a {@code startForegroundService} followed by an early stop never crashes;</li>
 * <li>{@code START_NOT_STICKY}: a killed process is not restarted (a relaunch starts IDLE);</li>
 * <li>{@code onTaskRemoved}: the person swiped Relay away: the run ends, the service stops;</li>
 * <li>a dead-man timer of its own, fed by every update, tied to the gap (not to a run length, D2): if the keep-awake
 *     stops feeding it, the service ends the run and stops;</li>
 * <li>Android 14+ lets the person dismiss the notification, which would lose Stop: it is posted again.</li>
 * </ul>
 */
public class RelayAgentService extends Service {
    private static final String TAG = "RelayAgent";
    static final String ACTION_UPDATE = "org.relaychat.agent.SERVICE_UPDATE";
    static final String ACTION_STOP = "org.relaychat.agent.SERVICE_STOP";
    static final String ACTION_CANT = "org.relaychat.agent.SERVICE_CANT";
    static final String ACTION_DONE = "org.relaychat.agent.SERVICE_DONE";
    static final String ACTION_DISMISSED = "org.relaychat.agent.SERVICE_DISMISSED";

    static volatile boolean running;
    static volatile boolean foreground;
    static volatile long startedAt;
    static volatile int starts;
    static volatile int dismissals;
    static volatile String lastAction = "";
    static volatile long deadManAt;
    static volatile int deadManFired;
    private static volatile RelayAgentService instance;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable deadMan = new Runnable() {
        @Override
        public void run() {
            if (SystemClock.elapsedRealtime() < deadManAt) {
                handler.postDelayed(this, Math.max(1_000, deadManAt - SystemClock.elapsedRealtime()));
                return;
            }
            deadManFired++;
            Log.w(TAG, "agent service: dead-man timer fired (not fed for its time): the run ends");
            RelayAgentAwake.deadMan();
            stopNow();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        startedAt = SystemClock.elapsedRealtime();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        starts++;
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_UPDATE;
        lastAction = action;
        KeepAwake.Holds h = RelayAgentAwake.holdsNow();
        // Always startForeground first, whatever happens next.
        if (!goForeground(h)) {
            RelayAgentAwake.serviceState(false, "startForeground failed");
            stopSelf();
            return START_NOT_STICKY;
        }
        RelayAgentAwake.serviceState(true, "");
        switch (action) {
            case ACTION_STOP:
                Log.i(TAG, "agent service: Stop from the notification");
                RelayAgentAwake.notificationStop();
                break;
            case ACTION_CANT:
                Log.i(TAG, "agent service: I can't from the notification");
                RelayAgentAwake.notificationCantDo();
                break;
            case ACTION_DONE:
                Log.i(TAG, "agent service: Done from the notification");
                RelayAgentAwake.notificationDone();
                break;
            case ACTION_DISMISSED:
                // Android 14+: the person swiped the notification away; Stop must stay reachable (review Important 7).
                dismissals++;
                Log.i(TAG, "agent service: the notification was dismissed: posted again");
                break;
            default:
                break;
        }
        h = RelayAgentAwake.holdsNow();
        if (h == null || !h.fgs) {
            stopNow();
            return START_NOT_STICKY;
        }
        feed(h);
        return START_NOT_STICKY;
    }

    private boolean goForeground(KeepAwake.Holds h) {
        Notification n = RelayAgentNotifications.service(this, h != null ? h : RelayAgentAwake.placeholderHolds());
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(RelayAgentNotifications.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(RelayAgentNotifications.ID_SERVICE, n);
            }
            foreground = true;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "agent service: startForeground", t);
            return false;
        }
    }

    /** The keep-awake changed while the service runs: the notification and the dead-man follow. Main thread. */
    static void update(KeepAwake.Holds h) {
        RelayAgentService s = instance;
        if (s == null || !running) return;
        if (!h.fgs) {
            s.stopNow();
            return;
        }
        NotificationManager nm = (NotificationManager) s.getSystemService(Context.NOTIFICATION_SERVICE);
        try {
            nm.notify(RelayAgentNotifications.ID_SERVICE, RelayAgentNotifications.service(s, h));
        } catch (Throwable t) {
            Log.w(TAG, "agent service: notify", t);
        }
        s.feed(h);
    }

    private void feed(KeepAwake.Holds h) {
        deadManAt = SystemClock.elapsedRealtime() + Math.max(30_000, h.deadManMs) + 15_000;
        handler.removeCallbacks(deadMan);
        handler.postDelayed(deadMan, Math.max(30_000, h.deadManMs) + 15_000);
    }

    private void stopNow() {
        handler.removeCallbacks(deadMan);
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignore) {
        }
        foreground = false;
        stopSelf();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.i(TAG, "agent service: task removed: the run ends");
        RelayAgentAwake.taskRemoved();
        stopNow();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(deadMan);
        running = false;
        foreground = false;
        instance = null;
        RelayAgentAwake.serviceState(false, "");
        RelayCloudHandoff.poke(); // cloud hand-off: a working page without its service moves to the cloud (docs/relay/AGENT-CLOUD.md)
        Log.i(TAG, "agent service: stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
