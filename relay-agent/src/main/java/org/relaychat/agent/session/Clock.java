package org.relaychat.agent.session;

/**
 * Time for the session. Deadlines are kept on the monotonic clock ({@code SystemClock.elapsedRealtime()} on Android,
 * {@code System.nanoTime()} here) plus the plugin's {@code remaining_ms}, so the device never compares its wall clock
 * with the server's; the wall clock is only for what is saved across launches.
 */
public interface Clock {
    /** Monotonic milliseconds (Android: elapsedRealtime, which also counts deep sleep). */
    long elapsedMs();

    /** Wall-clock Unix milliseconds. */
    long wallMs();

    void sleep(long ms) throws InterruptedException;

    Clock SYSTEM = new Clock() {
        private final long origin = System.nanoTime();

        @Override
        public long elapsedMs() {
            return (System.nanoTime() - origin) / 1_000_000L;
        }

        @Override
        public long wallMs() {
            return System.currentTimeMillis();
        }

        @Override
        public void sleep(long ms) throws InterruptedException {
            if (ms > 0) {
                Thread.sleep(ms);
            }
        }
    };
}
