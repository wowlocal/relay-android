package org.relaychat.agent.apps;

/**
 * When an open app screen or widget reloads (iOS {@code RelayAppView.headDidChange} / {@code dataDidChange},
 * {@code RelayWidgetHost.scheduleReload}): a new head reloads 120 ms after the last of a burst of pushes, and only when
 * the page does not already show the head; new data is dispatched 80 ms after the last change. Pure: the library
 * supplies a {@link Scheduler} (a main-thread {@code Handler}); one policy per page.
 */
public final class ReloadPolicy {
    public static final long RELOAD_DEBOUNCE_MS = 120;
    public static final long DATA_DEBOUNCE_MS = 80;

    /** Runs work later; the token cancels it. */
    public interface Scheduler {
        Cancellable schedule(Runnable work, long delayMs);
    }

    public interface Cancellable {
        void cancel();
    }

    /** The page being reloaded. */
    public interface Page {
        /** The version the page's load is pinned to (null: none yet). */
        String pinnedVersion();

        /** The version the device has as the head now (null: none). */
        String headVersion();

        /** Reload on the head, keeping the scroll position. */
        void reloadToHead();

        /** Dispatch {@code relay:data}. */
        void dispatchData();
    }

    private final Scheduler scheduler;
    private final Page page;
    private Cancellable reloadWork;
    private Cancellable dataWork;
    private int reloads;

    public ReloadPolicy(Scheduler scheduler, Page page) {
        this.scheduler = scheduler;
        this.page = page;
    }

    /** Whether a page pinned to {@code pinned} needs a reload for {@code head}. */
    public static boolean needsReload(String pinned, String head) {
        return head != null && !head.equals(pinned);
    }

    /** A new head: reload shortly (pushes in a burst reload once). */
    public synchronized void headChanged() {
        if (reloadWork != null) reloadWork.cancel();
        reloadWork = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (ReloadPolicy.this) {
                    reloadWork = null;
                }
                if (needsReload(page.pinnedVersion(), page.headVersion())) {
                    synchronized (ReloadPolicy.this) {
                        reloads++;
                    }
                    page.reloadToHead();
                }
            }
        }, RELOAD_DEBOUNCE_MS);
    }

    /** New data: a {@code relay:data} event shortly. */
    public synchronized void dataChanged() {
        if (dataWork != null) dataWork.cancel();
        dataWork = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (ReloadPolicy.this) {
                    dataWork = null;
                }
                page.dispatchData();
            }
        }, DATA_DEBOUNCE_MS);
    }

    /** The page went away. */
    public synchronized void cancel() {
        if (reloadWork != null) reloadWork.cancel();
        if (dataWork != null) dataWork.cancel();
        reloadWork = null;
        dataWork = null;
    }

    public synchronized int reloads() {
        return reloads;
    }

    /** A head reload is scheduled and has not run yet (a load report does not schedule another). */
    public synchronized boolean reloadPending() {
        return reloadWork != null;
    }
}
