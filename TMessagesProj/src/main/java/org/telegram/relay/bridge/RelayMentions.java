package org.telegram.relay.bridge;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.model.MentionTotals;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The Activity tab's Mentions count (docs relay-nav-activity-hub.md §2.1): the sum of the server's mention counts over
 * the channels that show a mention badge ({@link MentionTotals}, the rule of {@code RelayDirectory.mentionCount}; DMs
 * and GMs excluded). Computed on the bridge executor from the sidebar snapshot (at most 5 s old, so a read on another
 * device clears it), debounced; read on the UI thread through {@link #total(int)}; listeners hear changes on the UI
 * thread.
 */
public final class RelayMentions {
    private RelayMentions() {
    }

    private static final String TAG = "RelayNav";

    public interface Listener {
        void onMentionsChanged(int account);
    }

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final int[] totals = new int[16];
    private static final boolean[] known = new boolean[16];
    private static final Runnable[] pending = new Runnable[16];
    private static final Runnable[] trailing = new Runnable[16];
    private static final Runnable[] aged = new Runnable[16];
    /** Per account: dialog id → the channel's last_viewed_at (ms), from the last computation (the Mentions rows' unread). */
    @SuppressWarnings("unchecked")
    private static final java.util.Map<Long, Long>[] viewed = new java.util.Map[16];

    public static void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    /** The last computed total (0 before the first). UI thread. */
    public static int total(int account) {
        return account >= 0 && account < totals.length ? totals[account] : 0;
    }

    /** Whether a total was computed for the account yet. */
    public static boolean known(int account) {
        return account >= 0 && account < known.length && known[account];
    }

    /** The channel's last_viewed_at (ms) for a dialog, or -1 when unknown (UI thread; from the last computation). */
    public static long lastViewedAt(int account, long dialogId) {
        java.util.Map<Long, Long> map = account >= 0 && account < viewed.length ? viewed[account] : null;
        Long v = map != null ? map.get(dialogId) : null;
        return v != null ? v : -1;
    }

    /** The sidebar snapshot may be this old for the count (a reload is 4 full calls): at most one per 30 s while messages flow. */
    static final long MAX_AGE_MS = 30_000;

    /**
     * Recomputes in {@code delayMs} (a new message, the tab showed); one pending per account. The snapshot is reused
     * for up to {@link #MAX_AGE_MS} (a read anywhere invalidates it, so reads are fresh), and a recompute follows once
     * it has aged out, so a new mention counts within about 30 s. UI thread.
     */
    public static void refreshSoon(final int account, long delayMs) {
        refresh(account, delayMs, false);
    }

    /** A read here or on another device (channel_viewed): recomputed now and once more 6 s later (the server's counters settle). */
    public static void refreshAfterRead(final int account) {
        refresh(account, 1500, true);
    }

    private static void refresh(final int account, long delayMs, final boolean read) {
        if (!RelayConfig.ENABLED || account < 0 || account >= totals.length) {
            return;
        }
        if (read) {
            if (trailing[account] != null) AndroidUtilities.cancelRunOnUIThread(trailing[account]);
            final Runnable again = () -> {
                trailing[account] = null;
                compute(account);
            };
            trailing[account] = again;
            AndroidUtilities.runOnUIThread(again, 6_000 + Math.max(0, delayMs));
        }
        if (pending[account] != null) {
            return;
        }
        Runnable r = () -> {
            pending[account] = null;
            compute(account);
            // The snapshot may predate this message: once more when it has aged out (one per account).
            if (aged[account] == null) {
                final Runnable later = () -> {
                    aged[account] = null;
                    compute(account);
                };
                aged[account] = later;
                AndroidUtilities.runOnUIThread(later, MAX_AGE_MS + 1_000);
            }
        };
        pending[account] = r;
        AndroidUtilities.runOnUIThread(r, Math.max(0, delayMs));
    }

    private static void compute(final int account) {
        final RelayAccount relayAccount = RelayAccount.get(account);
        if (relayAccount == null) {
            return;
        }
        RelayBridge.get(account).post(() -> {
            int sum;
            final java.util.Map<Long, Long> lastViewed = new java.util.HashMap<>();
            try {
                RelayDirectory directory = RelayReadPath.of(relayAccount).directory;
                RelayDirectory.Snapshot snapshot = directory.get(MAX_AGE_MS);
                sum = MentionTotals.total(snapshot.channels.values(), snapshot.members, snapshot.collapsedThreads);
                for (org.telegram.relay.mattermost.model.Channel channel : snapshot.channels.values()) {
                    org.telegram.relay.mattermost.model.ChannelMember member = snapshot.members.get(channel.id);
                    // Only the channels that count (no DMs, no GMs): the Mentions rows' dots stay within the badge's N.
                    long dialogId = member != null && !channel.isDirect() && !channel.isGroup() ? directory.dialogId(channel) : 0;
                    if (dialogId != 0) lastViewed.put(dialogId, member.lastViewedAt);
                }
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "mention total failed", t);
                return;
            }
            final int total = sum;
            AndroidUtilities.runOnUIThread(() -> {
                boolean viewedChanged = !lastViewed.equals(viewed[account]);
                viewed[account] = lastViewed;
                boolean changed = !known[account] || totals[account] != total || viewedChanged;
                totals[account] = total;
                known[account] = true;
                if (changed) {
                    RelayConfig.log(TAG, "mentions total account=" + account + " total=" + total);
                    for (Listener l : listeners) {
                        l.onMentionsChanged(account);
                    }
                }
            });
        });
    }
}
