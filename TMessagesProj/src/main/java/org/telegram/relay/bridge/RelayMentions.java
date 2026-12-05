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

    /** Recomputes in {@code delayMs} (the chat list's counters changed, the tab showed); one pending per account. UI thread. */
    public static void refreshSoon(final int account, long delayMs) {
        if (!RelayConfig.ENABLED || account < 0 || account >= totals.length) {
            return;
        }
        if (pending[account] != null) {
            return;
        }
        Runnable r = () -> {
            pending[account] = null;
            compute(account);
            // Once more a little later: the sidebar snapshot may predate the event (it is reused for up to 5 s).
            if (trailing[account] != null) AndroidUtilities.cancelRunOnUIThread(trailing[account]);
            final Runnable again = () -> compute(account);
            trailing[account] = again;
            AndroidUtilities.runOnUIThread(again, 6_000);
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
                RelayDirectory.Snapshot snapshot = directory.get(5_000);
                sum = MentionTotals.total(snapshot.channels.values(), snapshot.members, snapshot.collapsedThreads);
                for (org.telegram.relay.mattermost.model.Channel channel : snapshot.channels.values()) {
                    org.telegram.relay.mattermost.model.ChannelMember member = snapshot.members.get(channel.id);
                    long dialogId = member != null ? directory.dialogId(channel) : 0;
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
