package org.relaychat.agent.android.apps;

import com.google.gson.JsonObject;

import org.relaychat.agent.apps.AppData;
import org.relaychat.agent.apps.AppRouter;
import org.relaychat.agent.apps.AppSnapshot;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.ScrollBench;
import org.relaychat.agent.apps.Util;

import java.util.HashMap;
import java.util.Map;

/**
 * The scroll benchmark's local apps (iOS {@code RelayScrollBenchmark.installApps}): {@code relay-bench-local} with the
 * test widgets' pages and 64 icons, served from memory while the test grid shows. Never synced, never on the server.
 */
public final class BenchApps implements AppRouter.Source {
    private static final String[] EMOJI = {"💧", "📈", "🗓", "🧾", "🎧", "🏃", "🍎", "📚"};
    private static final String[] COLORS = {"#2a9df4", "#34c759", "#ff9500", "#af52de", "#ff2d55", "#5ac8fa", "#5856d6", "#ffcc00"};
    private final Map<String, AppSummary> apps = new HashMap<String, AppSummary>();
    private final Map<String, AppSnapshot> snapshots = new HashMap<String, AppSnapshot>();

    public BenchApps() {
        long now = System.currentTimeMillis();
        Map<String, byte[]> files = new HashMap<String, byte[]>();
        files.put("index.html", Util.utf8(ScrollBench.APP_PAGE));
        files.put("w.html", Util.utf8(ScrollBench.widgetPage(false)));
        files.put("anim.html", Util.utf8(ScrollBench.widgetPage(true)));
        put(ScrollBench.APP_ID, "Bench", "⏱", "#5856d6", now, files);
        for (int i = 0; i < ScrollBench.ICON_COUNT; i++) {
            Map<String, byte[]> f = new HashMap<String, byte[]>();
            f.put("index.html", Util.utf8(ScrollBench.APP_PAGE));
            put(ScrollBench.ICON_PREFIX + i, "App " + (i + 1), EMOJI[i % EMOJI.length], COLORS[i % COLORS.length], now, f);
        }
    }

    private void put(String id, String name, String icon, String color, long now, Map<String, byte[]> files) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("name", name);
        o.addProperty("icon", icon);
        o.addProperty("color", color);
        o.addProperty("bot_user_id", "");
        o.addProperty("bot_username", "bench");
        o.addProperty("bot_display_name", "Benchmark");
        o.addProperty("channel_id", "");
        o.addProperty("head", "v1");
        o.addProperty("created_at", now);
        o.addProperty("updated_at", now);
        o.addProperty("data_updated_at", now);
        apps.put(id, AppSummary.fromJson(o));
        snapshots.put(id, new AppSnapshot(id, "v1", files));
    }

    @Override
    public AppSummary app(String id) {
        return apps.get(id);
    }

    @Override
    public AppSnapshot headSnapshot(String id) {
        return snapshots.get(id);
    }

    @Override
    public AppData data(String id) {
        return null;
    }
}
