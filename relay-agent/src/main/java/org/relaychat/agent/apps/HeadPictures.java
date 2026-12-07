package org.relaychat.agent.apps;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * The off-screen pictures a new head or new data of an app asks for (2026-12-08: after a bot's push the launcher's
 * peeks kept the old head's picture until relaunch), bounded so that frequent data pushes do not keep pages rendering
 * where nobody looks: only the widgets a surface shows or asked for (the Apps tab's window, the launcher's peeks; the
 * drawer refreshes its own while open), debounced per app and at most one round per app every
 * {@link #MIN_INTERVAL_MS}.
 */
public final class HeadPictures {
    private HeadPictures() {
    }

    /** A burst of changes (a push, then its data) renders once. */
    public static final long DEBOUNCE_MS = 1_500;
    /** An app's widgets render off screen at most once in this long (a trailing round takes the last change). */
    public static final long MIN_INTERVAL_MS = 10_000;
    /** While renders are held (a scroll, a sheet, a menu), a render waits this often, then gives up. */
    public static final int MAX_HELD_RETRIES = 5;
    public static final long HELD_RETRY_MS = 2_000;

    /** How long after a change at {@code now} the app's round starts ({@code lastRoundAt} 0: none yet). */
    public static long delayMs(long now, long lastRoundAt) {
        if (lastRoundAt <= 0) return DEBOUNCE_MS;
        return Math.max(DEBOUNCE_MS, lastRoundAt + MIN_INTERVAL_MS - now);
    }

    /** The keys of {@code app} a surface shows ({@code window}) or asked for, without those on screen live. */
    public static List<WidgetKey> keys(String app, Collection<WidgetKey> window, Collection<WidgetKey> asked, Set<WidgetKey> onScreen) {
        List<WidgetKey> out = new ArrayList<WidgetKey>();
        for (Collection<WidgetKey> c : java.util.Arrays.asList(window, asked)) {
            if (c == null) continue;
            for (WidgetKey k : c) {
                if (k != null && k.app.equals(app) && (onScreen == null || !onScreen.contains(k)) && !out.contains(k)) out.add(k);
            }
        }
        return out;
    }
}
