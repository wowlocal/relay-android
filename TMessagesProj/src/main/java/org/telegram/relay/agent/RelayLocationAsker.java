package org.telegram.relay.agent;

import android.Manifest;
import android.os.Build;

import org.relaychat.agent.android.apps.AppLocation;
import org.telegram.messenger.NotificationCenter;
import org.telegram.ui.LaunchActivity;

/**
 * Asks Android for the location permission for Relay Apps and the Home Screen widgets that sort by distance
 * (docs/relay-location-widgets.md): the system's own prompt only (fine and coarse), from Relay's activity; the answer
 * comes back through {@link NotificationCenter#activityPermissionsGranted}. Main thread.
 */
public final class RelayLocationAsker implements AppLocation.Asker, NotificationCenter.NotificationCenterDelegate {
    /** Not one of Telegram's request codes (BasePermissionsActivity). */
    static final int REQUEST_CODE = 4711;

    private static boolean installed;
    private Runnable pending;

    public static void install() {
        if (installed) return;
        installed = true;
        AppLocation.setAsker(new RelayLocationAsker());
    }

    @Override
    public void ask(Runnable done) {
        LaunchActivity activity = LaunchActivity.instance;
        if (activity == null || Build.VERSION.SDK_INT < 23) {
            done.run();
            return;
        }
        Runnable previous = pending;
        pending = done;
        if (previous != null) previous.run();
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.activityPermissionsGranted);
        activity.requestPermissions(new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_CODE);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.activityPermissionsGranted || args.length < 1 || !(args[0] instanceof Integer) || (Integer) args[0] != REQUEST_CODE) {
            return;
        }
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.activityPermissionsGranted);
        Runnable done = pending;
        pending = null;
        if (done != null) done.run();
    }
}
