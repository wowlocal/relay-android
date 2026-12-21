package org.telegram.relay.home;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

import org.telegram.messenger.UserConfig;
import org.telegram.relay.account.RelaySessionStore;

import java.util.ArrayList;
import java.util.List;

/**
 * The widgets' background freshness (docs relay-home-widgets.md D5, Android map): while a widget is placed, a periodic
 * job (30 min, any network) pulls each signed-in account's list ({@code GET v1/home?if_rev=}, usually a 304), sends
 * queued score taps and redraws the widgets, so a stamp turns stale and a bot's update arrives with Relay closed. No
 * WorkManager in this build; the Hub's background decision was JobScheduler too.
 */
public class RelayHomeJob extends JobService {
    static final int JOB_ID = 0x52484D45; // "RHME"
    static final long PERIOD_MS = 30 * 60 * 1000L;
    private volatile Thread worker;

    static void schedule(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            for (JobInfo j : js.getAllPendingJobs()) {
                if (j.getId() == JOB_ID) return;
            }
            JobInfo info = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, RelayHomeJob.class))
                    .setPeriodic(PERIOD_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build();
            int r = js.schedule(info);
            Log.i(RelayHome.TAG, "home job scheduled: " + (r == JobScheduler.RESULT_SUCCESS));
        } catch (Throwable t) {
            Log.w(RelayHome.TAG, "home job: " + t);
        }
    }

    static void cancel(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignore) {
        }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        final Context ctx = getApplicationContext();
        if (!RelayHomeWidgetProvider.anyPlaced(ctx)) {
            cancel(ctx);
            return false;
        }
        Thread t = new Thread(() -> {
            try {
                List<RelayHome> homes = new ArrayList<>();
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (RelaySessionStore.get(a) == null) continue;
                    RelayHome h = RelayHome.of(a);
                    if (h != null) homes.add(h);
                }
                for (RelayHome h : homes) h.runAndWait(() -> h.pull("job"), 25_000);
                RelayHomeWidgetProvider.updateAll(ctx, "job");
                // Lists drawn by distance: the newest fix the phone allows a background job (Android may give none
                // without background location, which Relay does not ask for; the fix then comes when Relay runs).
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> RelayHomeLocation.refresh(ctx, "job", true));
            } catch (Throwable e) {
                Log.w(RelayHome.TAG, "home job run: " + e);
            } finally {
                jobFinished(params, false);
            }
        }, "relay-home-job");
        worker = t;
        t.start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Thread t = worker;
        if (t != null) t.interrupt();
        return true;
    }
}
