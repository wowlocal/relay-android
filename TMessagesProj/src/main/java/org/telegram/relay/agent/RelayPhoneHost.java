package org.telegram.relay.agent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Point;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.phone.PhoneDevice;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.relay.phone.RelayAccessibilityService;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Relay's phone control host (docs/relay/AGENT-PHONE.md): the {@link PhoneDevice} over {@link RelayAccessibilityService}
 * and the person's "turn on accessibility" alert. No per-account state: one phone, one accessibility service.
 */
public final class RelayPhoneHost implements AgentHost.Phone, PhoneDevice {
    private static final String TAG = "RelayAgent";
    private static final RelayPhoneHost INSTANCE = new RelayPhoneHost();

    private RelayPhoneHost() {
    }

    public static RelayPhoneHost instance() {
        return INSTANCE;
    }

    // MARK: AgentHost.Phone

    @Override
    public PhoneDevice device() {
        return this;
    }

    @Override
    public boolean requestAccessibility(final String botName, AgentLanguage language, long timeoutMs) {
        if (RelayAccessibilityService.connected()) return true;
        final Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return false;
        final long deadline = SystemClock.elapsedRealtime() + Math.max(1_000, timeoutMs);
        final AtomicBoolean open = new AtomicBoolean(false);
        final CountDownLatch answered = new CountDownLatch(1);
        final AlertDialog[] shown = {null};
        Boolean displayed = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Activity activity = LaunchActivity.instance;
                if (activity == null || activity.isFinishing() || !org.telegram.messenger.AndroidUtilities.isSafeToShow(activity)) return Boolean.FALSE;
                final AgentStrings s = new AgentStrings(language != null ? language : AgentLanguage.EN);
                AlertDialog.Builder b = new AlertDialog.Builder(activity);
                b.setTitle(LocaleController.getString("RelayPhoneAccessibilityTitle"));
                b.setMessage(s.phoneAccessibilityText(botName == null ? "Agent" : botName));
                b.setPositiveButton(LocaleController.getString("RelayPhoneAccessibilityOpen"), (d, w) -> {
                    open.set(true);
                    answered.countDown();
                });
                b.setNegativeButton(LocaleController.getString("RelayPhoneAccessibilityCancel"), (d, w) -> answered.countDown());
                b.setOnDismissListener(d -> answered.countDown());
                AlertDialog dialog = b.create();
                dialog.setCanceledOnTouchOutside(true);
                shown[0] = dialog;
                try {
                    dialog.show();
                } catch (Throwable t) {
                    Log.w(TAG, "phone accessibility alert not shown: " + t);
                    return Boolean.FALSE;
                }
                return Boolean.TRUE;
            }
        }, Boolean.FALSE);
        if (displayed == null || !displayed) return false;
        try {
            if (!answered.await(Math.max(1_000, Math.min(60_000, deadline - SystemClock.elapsedRealtime())), TimeUnit.MILLISECONDS)) {
                dismiss(shown[0]);
                return RelayAccessibilityService.connected();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!open.get()) {
            dismiss(shown[0]);
            return RelayAccessibilityService.connected();
        }
        // Open Settings -> Accessibility; the person turns Relay on there. Wait for the service to connect.
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "accessibility settings: " + t);
        }
        boolean ok = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (RelayAccessibilityService.connected()) {
                ok = true;
                break;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        dismiss(shown[0]);
        return ok && RelayAccessibilityService.connected();
    }

    private static void dismiss(final AlertDialog dialog) {
        if (dialog == null) return;
        RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Throwable ignore) {
                }
                return Boolean.TRUE;
            }
        }, Boolean.FALSE);
    }

    // MARK: PhoneDevice

    @Override
    public boolean ready() {
        return RelayAccessibilityService.connected();
    }

    @Override
    public String notReadyCode() {
        if (!RelayAccessibilityService.connected()) return "accessibility_off";
        Point p = screenSize();
        if (p.x <= 0 || p.y <= 0) return "no_screen";
        return "";
    }

    @Override
    public List<App> apps() {
        List<App> out = new ArrayList<App>();
        try {
            PackageManager pm = ApplicationLoader.applicationContext.getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(launcher, 0);
            for (ResolveInfo ri : list) {
                ActivityInfo ai = ri.activityInfo;
                if (ai == null) continue;
                String pkg = ai.packageName;
                if (pkg == null || pkg.equals(ApplicationLoader.applicationContext.getPackageName())) continue;
                CharSequence label = ri.loadLabel(pm);
                out.add(new App(pkg, label != null ? label.toString().trim() : pkg));
            }
            Collections.sort(out, new Comparator<App>() {
                @Override
                public int compare(App a, App b) {
                    return a.label.compareToIgnoreCase(b.label);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "phone apps: " + t);
        }
        return out;
    }

    @Override
    public boolean openApp(String packageName) {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(packageName);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "phone open " + packageName + ": " + t);
            return false;
        }
    }

    @Override
    public String foregroundApp() {
        RelayAccessibilityService s = service();
        if (s == null) return "";
        try {
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            if (root == null || root.getPackageName() == null) return "";
            return root.getPackageName().toString();
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public Observation observe() {
        RelayAccessibilityService s = service();
        if (s == null) return null;
        Point size = screenSize();
        String pkg = "";
        String title = "";
        try {
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) pkg = root.getPackageName().toString();
            List<AccessibilityWindowInfo> windows = s.getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w != null && w.isActive() && w.getTitle() != null) {
                        title = w.getTitle().toString().trim();
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "phone observe: " + t);
        }
        String label = labelOf(pkg);
        List<PhoneDevice.Node> nodes = s.flatten();
        return new Observation(pkg, label, title, size.x, size.y, nodes);
    }

    private static String labelOf(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            PackageManager pm = ApplicationLoader.applicationContext.getPackageManager();
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            return label != null ? label.toString().trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public boolean tap(float x, float y) {
        RelayAccessibilityService s = service();
        return s != null && s.gesture(x, y, 60, x, y);
    }

    @Override
    public boolean longPress(float x, float y, long ms) {
        RelayAccessibilityService s = service();
        return s != null && s.gesture(x, y, Math.max(400, ms), x, y);
    }

    @Override
    public boolean swipe(float x1, float y1, float x2, float y2, long ms) {
        RelayAccessibilityService s = service();
        return s != null && s.gesture(x1, y1, Math.max(50, ms), x2, y2);
    }

    @Override
    public boolean setText(String text) {
        RelayAccessibilityService s = service();
        return s != null && s.setText(text != null ? text : "");
    }

    @Override
    public boolean imeEnter() {
        RelayAccessibilityService s = service();
        return s != null && s.imeEnter();
    }

    @Override
    public boolean global(String action) {
        RelayAccessibilityService s = service();
        return s != null && s.global(action);
    }

    @Override
    public int width() {
        return screenSize().x;
    }

    @Override
    public int height() {
        return screenSize().y;
    }

    private Point screenSize() {
        Point p = new Point(0, 0);
        try {
            Context ctx = ApplicationLoader.applicationContext;
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            Display d = wm != null ? wm.getDefaultDisplay() : null;
            if (d != null) d.getRealSize(p);
        } catch (Throwable t) {
            Log.w(TAG, "screen size: " + t);
        }
        return p;
    }

    @Override
    public byte[] screenshotJpeg(int maxEdge, int quality) {
        RelayAccessibilityService s = service();
        return s != null ? s.screenshotJpeg(maxEdge, quality) : null;
    }

    @Override
    public long lastChangeMs() {
        return RelayAccessibilityService.lastChangeElapsedMs();
    }

    @Override
    public long nowMs() {
        return SystemClock.elapsedRealtime();
    }

    private static RelayAccessibilityService service() {
        return RelayAccessibilityService.current();
    }
}
