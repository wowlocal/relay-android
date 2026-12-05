package org.telegram.relay.agent;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Runs adapter code on the main thread for the agent's session and runner threads (which may block; main never does). */
final class RelayMain {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private RelayMain() {
    }

    static boolean isMain() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /** {@code body}'s value from the main thread, or {@code fallback} after {@code timeoutMs} or on a failure. */
    static <T> T call(final Callable<T> body, T fallback, long timeoutMs) {
        if (isMain()) {
            try {
                return body.call();
            } catch (Throwable t) {
                Log.e("RelayAgent", "main call", t);
                return fallback;
            }
        }
        final Object[] out = {fallback};
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = body.call();
                } catch (Throwable t) {
                    Log.e("RelayAgent", "main call", t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return fallback;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback;
        }
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    static <T> T call(Callable<T> body, T fallback) {
        return call(body, fallback, 3_000);
    }

    static void post(Runnable r) {
        MAIN.post(r);
    }

    static void postDelayed(Runnable r, long ms) {
        MAIN.postDelayed(r, ms);
    }

    static void cancel(Runnable r) {
        MAIN.removeCallbacks(r);
    }
}
