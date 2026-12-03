package org.relaychat.agent.android.page;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebViewRenderProcess;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The recovery ladder for a page whose JavaScript is stuck (docs/relay/AGENT-OFFSCREEN.md "Offscreen as built": the
 * shared renderer). Every WebView of a profile shares one renderer process, so a page spinning in a loop stalls the
 * person's pages too, and terminating that renderer kills them all. Terminate is therefore the last rung:
 *
 * <ol>
 *   <li>(the caller, before this) the page did not answer within its foreground budget and then failed a trivial
 *       evaluation within 1 s: the second signal ({@link ScriptRuntime}), the page counts as frozen;</li>
 *   <li><b>stop</b>: {@code stopLoading()} on the frozen page;</li>
 *   <li><b>close</b>: the frozen page closes and its WebView is destroyed. When it was the renderer's only page,
 *       Chromium ends that renderer itself and nobody else is touched;</li>
 *   <li><b>settle</b> {@link #SETTLE_MS}, then <b>probe</b>: a fresh, blank WebView of the same profile, attached on
 *       the stage (it joins the renderer if one is still running) must answer a trivial evaluation within
 *       {@link #GRACE_MS}. An answer means the renderer serves pages again (it was
 *       ended with its last page, or the loop finished): stop here, no terminate;</li>
 *   <li><b>terminate</b> (last resort): only when the probe got no answer and the caller allows it <i>at that
 *       moment</i> ({@link Gate}, asked right before the terminate: Relay in front; in the background it never
 *       terminates, review Important 5). The pages that shared the renderer then show "This page stopped — Reload"
 *       ({@link org.relaychat.agent.android.ui.PageStoppedView}); apps and widgets reload themselves in a new WebView.
 *       Refused by the gate, the report says {@link Report#stuckLeft}: the host runs the ladder again (probe, then
 *       terminate) when Relay is in front again (independent review, Important 2).</li>
 * </ol>
 *
 * {@link #recover} blocks its caller (never the main thread) for at most about {@link #GRACE_MS} + 1 s.
 */
public final class RendererRecovery {
    private static final String TAG = "RelayAgent";
    /** How long the probe page gets to answer after the frozen page closed. */
    public static final long GRACE_MS = 3_000;
    /** Debug only (the debug remote's {@code op=recovery}): the probe's grace, and whether the last rung may run. */
    public static volatile long debugGraceMs = GRACE_MS;
    public static volatile boolean debugNoTerminate;
    private static final long POLL_MS = 250;
    /** After the close, before the probe: the renderer ends by itself when the frozen page was its only page. */
    public static final long SETTLE_MS = 1_000;
    private static volatile Report last;

    /** Runs on the main thread and waits for it (the host's {@code RelayMain.call}). */
    public interface Main {
        void run(Runnable r);
    }

    /**
     * Main thread: a new, blank WebView of the frozen page's profile, attached to a window (measured: a WebView that was
     * never attached starts no renderer, so it never answers). The ladder detaches and destroys it.
     */
    public interface ProbeFactory {
        WebView create();
    }

    /** Whether the last rung may run now: asked right before the terminate (the ladder takes ~4 s). */
    public interface Gate {
        boolean mayTerminate();
    }

    public static final class Report {
        public final List<String> steps = new ArrayList<String>();
        public boolean closed;
        public boolean probeAnswered;
        public long probeMs = -1;
        public boolean terminated;
        /** The renderer was still stuck and the gate refused the terminate (Relay in the background). */
        public boolean stuckLeft;
        public String outcome = "";
        public long startedAt = System.currentTimeMillis();
        public long tookMs;

        void step(String s) {
            steps.add(s);
            Log.w(TAG, "renderer recovery: " + s);
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            JsonArray a = new JsonArray();
            for (String s : steps) a.add(s);
            o.add("steps", a);
            o.addProperty("closed", closed);
            o.addProperty("probeAnswered", probeAnswered);
            o.addProperty("probeMs", probeMs);
            o.addProperty("terminated", terminated);
            o.addProperty("stuckLeft", stuckLeft);
            o.addProperty("outcome", outcome);
            o.addProperty("startedAt", startedAt);
            o.addProperty("tookMs", tookMs);
            return o;
        }
    }

    private RendererRecovery() {
    }

    /** The last ladder run in this process (debug state), or null. */
    public static Report last() {
        return last;
    }

    /**
     * The ladder for {@code frozen} (rungs 2–5 above). {@code close} closes the frozen page (main thread);
     * {@code beforeTerminate} runs on the main thread right before a terminate (the host marks the deaths that follow
     * as its own). Not on the main thread.
     */
    public static Report recover(Main main, final WebView frozen, final Runnable close, final ProbeFactory probes,
                                 final boolean mayTerminate, final Runnable beforeTerminate) {
        return recover(main, frozen, close, probes, new Gate() {
            @Override
            public boolean mayTerminate() {
                return mayTerminate;
            }
        }, beforeTerminate);
    }

    /**
     * As above with the terminate decided at the moment it would run ({@code gate}). {@code frozen} and {@code close}
     * may be null: the frozen page closed already (a stuck renderer left from the background), only probe and
     * terminate run.
     */
    public static Report recover(Main main, final WebView frozen, final Runnable close, final ProbeFactory probes,
                                 final Gate gate, final Runnable beforeTerminate) {
        final Report report = new Report();
        last = report;
        long t0 = SystemClock.elapsedRealtime();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("the recovery ladder waits: never on the main thread");
        }
        main.run(new Runnable() {
            @Override
            public void run() {
                try {
                    if (frozen != null) frozen.stopLoading();
                    report.step("stop: stopLoading() on the frozen page");
                } catch (Throwable t) {
                    report.step("stop: failed (" + t + ")");
                }
                if (close == null) {
                    report.step("close: nothing to close (the frozen page closed earlier)");
                    return;
                }
                try {
                    close.run();
                    report.closed = true;
                    report.step("close: the frozen page closed (its WebView destroyed)");
                } catch (Throwable t) {
                    report.step("close: failed (" + t + ")");
                }
            }
        });
        // Settle: with nothing else on it, the system ends the renderer as soon as its last page is destroyed
        // (measured: "isolated not needed" within milliseconds). A probe made before that joins the stuck renderer and
        // keeps it alive (measured), so it waits first.
        if (close != null) {
            try {
                Thread.sleep(SETTLE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            report.step("settle: " + SETTLE_MS + " ms for the renderer to end with its last page");
        }
        // The probe: a fresh page must answer within the grace. Made again when its renderer dies under it (measured:
        // a probe made right after the close can land on the renderer that is shutting down with its last page).
        final AtomicReference<WebView> probe = new AtomicReference<WebView>();
        final AtomicBoolean answered = new AtomicBoolean();
        final AtomicBoolean probeDied = new AtomicBoolean();
        final Handler handler = new Handler(Looper.getMainLooper());
        final long grace = debugGraceMs;
        long start = SystemClock.elapsedRealtime();
        int made = 0;
        while (!answered.get() && SystemClock.elapsedRealtime() - start < grace) {
            if (probe.get() == null || probeDied.get()) {
                if (made >= 4) break;
                if (probeDied.get()) report.step("probe: its renderer ended under it (the old renderer shut down); a new probe");
                final WebView old = probe.get();
                probeDied.set(false);
                made++;
                main.run(new Runnable() {
                    @Override
                    public void run() {
                        if (old != null) {
                            try {
                                if (old.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) old.getParent()).removeView(old);
                                old.destroy();
                            } catch (Throwable ignored) {
                            }
                        }
                        try {
                            WebView w = probes.create();
                            w.setWebViewClient(new WebViewClient() {
                                @Override
                                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                                    // Handled (or Android ends Relay's process); the loop makes another probe.
                                    if (view == probe.get()) probeDied.set(true);
                                    return true;
                                }
                            });
                            w.getSettings().setJavaScriptEnabled(true);
                            w.loadDataWithBaseURL(null, "<!doctype html><title>relay renderer probe</title>", "text/html", "utf-8", null);
                            probe.set(w);
                        } catch (Throwable t) {
                            probe.set(null);
                            report.step("probe: could not make a probe page (" + t + ")");
                        }
                    }
                });
                if (probe.get() == null) break;
            }
            final WebView w = probe.get();
            final CountDownLatch posted = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        w.evaluateJavascript("1+1", new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                if ("2".equals(value)) answered.set(true);
                            }
                        });
                    } catch (Throwable ignored) {
                    }
                    posted.countDown();
                }
            });
            try {
                posted.await(POLL_MS * 2, TimeUnit.MILLISECONDS);
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        final WebView w = probe.get();
        if (w != null) {
            report.probeAnswered = answered.get();
            if (report.probeAnswered) {
                report.probeMs = SystemClock.elapsedRealtime() - start;
                report.step("probe: a fresh page of the profile answered in " + report.probeMs + " ms (probe " + made + "): the renderer serves pages again");
            } else {
                report.step("probe: no answer from a fresh page in " + grace + " ms (" + made + " probe(s)): the renderer is still stuck");
            }
        }
        if (w != null && !report.probeAnswered) {
            if (debugNoTerminate || !gate.mayTerminate()) {
                report.step(debugNoTerminate ? "terminate: not done (debug: terminate off)"
                        : "terminate: not done (Relay is in the background: the person's pages are never killed from there; again when Relay is in front)");
                report.stuckLeft = !debugNoTerminate;
                report.outcome = "stuck_not_terminated";
            } else {
                main.run(new Runnable() {
                    @Override
                    public void run() {
                        if (!gate.mayTerminate()) {
                            // Asked again on the main thread, right before: Relay may have left the front meanwhile.
                            report.stuckLeft = true;
                            report.step("terminate: not done (Relay went to the background during the ladder; again when Relay is in front)");
                            return;
                        }
                        if (Build.VERSION.SDK_INT < 29 || !WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_RENDERER)
                                || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
                            report.step("terminate: not supported on this WebView");
                            return;
                        }
                        WebViewRenderProcess p = WebViewCompat.getWebViewRenderProcess(w);
                        if (p == null) {
                            report.step("terminate: the probe has no renderer");
                            return;
                        }
                        if (beforeTerminate != null) beforeTerminate.run();
                        report.terminated = p.terminate();
                        report.step("terminate: " + (report.terminated ? "the stuck renderer was terminated (last resort)" : "refused"));
                    }
                });
                report.outcome = report.terminated ? "terminated" : "stuck_not_terminated";
            }
        } else if (w != null) {
            report.outcome = "freed_without_terminate";
        } else {
            report.outcome = "no_probe";
        }
        main.run(new Runnable() {
            @Override
            public void run() {
                if (w != null) {
                    try {
                        if (w.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) w.getParent()).removeView(w);
                        w.destroy();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        report.tookMs = SystemClock.elapsedRealtime() - t0;
        report.step("done in " + report.tookMs + " ms: " + report.outcome);
        return report;
    }
}
