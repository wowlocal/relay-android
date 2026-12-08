package org.telegram.relay.hub;

import android.util.Log;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.WidgetHost;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.hub.HubComposer;
import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubLive;
import org.relaychat.agent.hub.HubStore;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.relay.RelayConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live Hub cards on this device (docs relay-hub-live.md §3, §4; iOS {@code RelayHubLive} + {@code RelayHubLiveRunner}):
 * which cards run and when, one run at a time on its own thread, and what a run's outcome does (the local state, the
 * card redrawn, the PUT, the widget's tile refreshed). Foreground only: a run needs the Activity's window, so Android
 * has no background runs in this build (plan §3 trigger 2).
 *
 * <p>Triggers: the Hub revealed (the inline band whole, the panel opened; after the reveal settles, at most
 * {@link HubLive#REVEAL_CAP}, visible cards first, then those hidden by relevance), the source app's head or data
 * changed (2 s debounce), a tile on screen calling {@code relay.widget.card} (a free update, no run), and the person's
 * tap on a needs-you card (the person's run: relay.browse interactive, Relay's bar shows the page).
 */
public final class RelayHubLive {
    private static final String TAG = "RelayHubLive";
    /** A reveal's runs start once its animation has settled. */
    public static final long REVEAL_SETTLE_MS = 700;
    /** App changes are coalesced this long. */
    static final long APP_CHANGE_DEBOUNCE_MS = 2_000;

    /** What a run needs from the account's apps (RelayApps). */
    public interface Runner {
        /** The widget's spec and its size on this device (placed on the Apps tab, else its default); null when the app or widget is not here. */
        Target target(String app, String widget);

        /** One card run (blocking; not on main). */
        WidgetHost.CardRun run(Target target, long budgetMs, boolean person);

        /** After an ok run: the widget's tiles render live next time (any thread). */
        void storageChanged(String app, String widget);

        /** A line in the app's activity log, which the bot reads (app_log). */
        void appLog(String app, String line, String level);

        /**
         * Shows {@code url} to the person in Relay's own browser with the hand-over bar (as relay.browse's person turn:
         * the same session as relay.fetch's cookies), until Done ({@code done}), the browser closed ({@code closed}),
         * Stop ({@code stopped}) or the timeout; null when it cannot be shown. Blocks; not on main.
         */
        String present(String app, String url, List<String> blockers);
    }

    public static final class Target {
        public final String app;
        public final AppManifest.Widget spec;
        public final AppManifest.Size size;

        public Target(String app, AppManifest.Widget spec, AppManifest.Size size) {
            this.app = app;
            this.spec = spec;
            this.size = size;
        }
    }

    private final RelayHub hub;
    private final ExecutorService runs;
    private volatile Runner runner;
    /** Card ids waiting for a run, in order; the person's tap goes first. Guarded by itself. */
    private final Deque<String> queue = new ArrayDeque<>();
    private final Set<String> personQueued = new HashSet<>();
    private volatile String running;
    /** The run going now is the person's own (a second tap on that card is ignored). */
    private volatile boolean runningPerson;
    private final Set<String> changedApps = new LinkedHashSet<>();
    private final List<String> history = new ArrayList<>();

    RelayHubLive(RelayHub hub) {
        this.hub = hub;
        this.runs = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hub-live-" + hub.account);
            t.setDaemon(true);
            return t;
        });
        // A refused value, from a run's PUT or a pull's retry: the bot reads why in the app's log.
        hub.store.setLiveRejected((w, detail) -> {
            Runner r = runner;
            if (r != null && w.live != null) r.appLog(w.live.app, "hub card " + w.slug + ": the server refused the widget's card() fields: " + detail, "warn");
        });
    }

    public void setRunner(Runner r) {
        runner = r;
    }

    void stop() {
        runs.shutdownNow();
    }

    // MARK: triggers

    /** The Hub was revealed (main thread): the due cards are queued once the reveal has settled. */
    public void revealed(final String source) {
        AndroidUtilities.runOnUIThread(() -> hub.onLane(() -> queueDue(HubLive.REVEAL, null, HubLive.REVEAL_CAP, source)), REVEAL_SETTLE_MS);
    }

    private final Runnable appChanges = this::flushAppChanges;

    /** Main thread, 2 s after the last app change: their cards' due runs (foreground only). */
    private void flushAppChanges() {
        List<String> apps;
        synchronized (changedApps) {
            apps = new ArrayList<>(changedApps);
            changedApps.clear();
        }
        if (ApplicationLoader.mainInterfacePaused) return;
        for (final String app : apps) hub.onLane(() -> queueDue(HubLive.APP_CHANGE, app, Integer.MAX_VALUE, "app " + app));
    }

    /** A source app's head or data changed (any thread): its cards run 2 s later, coalesced. */
    public void appChanged(String app) {
        if (app == null) return;
        synchronized (changedApps) {
            changedApps.add(app);
        }
        AndroidUtilities.cancelRunOnUIThread(appChanges);
        AndroidUtilities.runOnUIThread(appChanges, APP_CHANGE_DEBOUNCE_MS);
    }

    /** A tile on screen called card() (main thread): its bound cards take the value (at most once a minute each), no run. */
    public void tileCard(final String app, final String widget, final JsonObject fields, final Long at) {
        hub.onLane(() -> {
            long now = System.currentTimeMillis();
            for (HubWidget w : hub.store.widgets()) {
                if (w.live == null || w.muted || w.expired(now) || !w.live.app.equals(app) || !w.live.widget.equals(widget)) continue;
                if (hub.store.recordTile(w.id, fields, at)) {
                    note(w.id + ": tile value");
                    push(w);
                    hub.liveChanged();
                }
            }
        });
    }

    /** The card needs the person on this device (its tap is the person's run). */
    public boolean needsPerson(String id) {
        HubLive.Local l = hub.store.liveState(id);
        return l != null && HubLive.NEEDS_PERSON.equals(l.status);
    }

    /** The person tapped a needs-you card (main thread): the widget runs once with relay.browse interactive. */
    public void personRun(HubWidget w) {
        if (w == null || w.live == null) return;
        RelayConfig.log(TAG, "person run " + w.id);
        enqueue(w.id, true);
    }

    /** A run is queued or running (debug: wait for it). */
    public boolean busy() {
        synchronized (queue) {
            return running != null || !queue.isEmpty();
        }
    }

    /** Debug: a run now, whatever the due rule says ({@code person}: as the person's tap). */
    public void debugRun(String id, boolean person) {
        enqueue(id, person);
    }

    // MARK: the due cards

    /**
     * Lane: the cards {@code trigger} makes due, in the Hub's order (visible, then hidden by relevance; the person's own
     * hiding, mutes and ends exclude), at most {@code cap}, queued. {@code app}: only that source's cards.
     */
    private void queueDue(String trigger, String app, int cap, String why) {
        Runner r = runner;
        if (r == null || !hub.store.enabled()) return;
        long now = System.currentTimeMillis();
        int queued = 0;
        for (Candidate c : candidates(now)) {
            if (queued >= cap) break;
            HubWidget w = c.widget;
            if (app != null && !w.live.app.equals(app)) continue;
            HubLive.Local l = hub.store.liveState(w.id);
            if (l == null) continue;
            boolean excluded = c.excluded || r.target(w.live.app, w.live.widget) == null;
            if (!due(w, l, trigger, excluded, now)) continue;
            if (enqueue(w.id, false)) queued++;
        }
        if (queued > 0) note(trigger + " (" + why + "): " + queued + " queued");
    }

    static boolean due(HubWidget w, HubLive.Local l, String trigger, boolean excluded, long now) {
        long good = Math.max(l.at, w.checkedAt);
        return HubLive.due(now, w.live.every, good > 0 ? good : null, l.lastAttempt > 0 ? l.lastAttempt : null, l.status, l.failures, trigger, excluded);
    }

    private static final class Candidate {
        final HubWidget widget;
        final boolean excluded;
        final String where;

        Candidate(HubWidget widget, boolean excluded, String where) {
            this.widget = widget;
            this.excluded = excluded;
            this.where = where;
        }
    }

    /**
     * Every live card in run order: the composition's tiles and its "more", then what relevance hid (a value may bring it
     * back); snoozed or hidden by the person, muted and ended ones are excluded. Without relevance: the person's layout.
     */
    private List<Candidate> candidates(long now) {
        List<Candidate> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        HubComposer.Plan plan = hub.plan();
        if (plan != null) {
            for (HubComposer.Entry e : plan.tiles) add(out, seen, e.widget.id, false, "visible", now);
            for (HubComposer.Entry e : plan.more) add(out, seen, e.widget.id, false, "more", now);
            for (HubComposer.Hidden h : plan.hidden) {
                boolean byPerson = "snooze".equals(h.by) || "person".equals(h.by);
                add(out, seen, h.widget.id, byPerson, byPerson ? "hidden by the person" : "hidden", now);
            }
        } else {
            for (HubLayout.Tile t : hub.store.tiles(now)) add(out, seen, t.widget.id, false, "visible", now);
        }
        for (HubWidget w : hub.store.widgets()) add(out, seen, w.id, true, "not shown", now);
        return out;
    }

    private void add(List<Candidate> out, Set<String> seen, String id, boolean excluded, String where, long now) {
        if (!seen.add(id)) return;
        HubWidget w = hub.store.widget(id);
        if (w == null || w.live == null) return;
        out.add(new Candidate(w, excluded || w.muted || w.expired(now), where));
    }

    // MARK: runs

    /** Queues a run (the person's first); false when it is queued or running already. */
    private boolean enqueue(final String id, boolean person) {
        synchronized (queue) {
            if (id.equals(running) && (!person || runningPerson)) return false; // a second tap while theirs runs
            if (person && personQueued.contains(id)) return false;
            if (queue.contains(id)) {
                if (!person || personQueued.contains(id)) return false;
                queue.remove(id);
            }
            if (person) {
                personQueued.add(id);
                queue.addFirst(id);
            } else {
                queue.addLast(id);
            }
        }
        try {
            runs.execute(this::runNext);
        } catch (RuntimeException e) {
            return false; // stopped
        }
        return true;
    }

    /** The runs' thread: the next queued card. */
    private void runNext() {
        String id;
        boolean person;
        synchronized (queue) {
            id = queue.pollFirst();
            if (id == null) return;
            person = personQueued.remove(id);
            running = id;
            runningPerson = person;
        }
        try {
            runOne(id, person);
        } catch (Throwable t) {
            Log.w(TAG, "[" + hub.account + "] run " + id + ": " + t);
        } finally {
            synchronized (queue) {
                running = null;
                runningPerson = false;
            }
        }
    }

    private void runOne(String id, boolean person) {
        Runner r = runner;
        HubWidget w = hub.store.widget(id);
        if (r == null || w == null || w.live == null) return;
        if (!person && ApplicationLoader.mainInterfacePaused) {
            note(id + ": skipped (in the background)");
            return;
        }
        Target t = r.target(w.live.app, w.live.widget);
        if (t == null) {
            note(id + ": skipped (" + w.live.app + "/" + w.live.widget + " is not on this device)");
            return;
        }
        WidgetHost.CardRun run = r.run(t, HubLive.BUDGET_MS, person);
        HubLive.Outcome outcome = judge(id, run, person);
        if (outcome == null) return;
        if (person && HubLive.NEEDS_PERSON.equals(outcome.status) && !run.personShown && outcome.url != null) {
            // The widget said so itself (a relay.fetch met a sign-in), so no browse showed the person a page: Relay's
            // own browser does, with the hand-over bar, in the session relay.fetch uses; after Done the widget runs once
            // more and the card takes that outcome.
            note(id + ": showing " + outcome.url.replaceAll("[?#].*$", "") + " to the person");
            String shown = r.present(w.live.app, outcome.url, outcome.blockers);
            note(id + ": the person " + (shown != null ? shown : "was not shown the page"));
            if ("done".equals(shown) || "closed".equals(shown)) {
                if (Thread.currentThread().isInterrupted()) return;
                run = r.run(t, HubLive.BUDGET_MS, true);
                HubLive.Outcome again = judge(id, run, true);
                if (again != null) outcome = again;
            }
        }
        record(w, outcome, person);
    }

    /** A run's outcome (null: nothing ran to judge: no window, or the runner stopped). */
    private HubLive.Outcome judge(String id, WidgetHost.CardRun run, boolean person) {
        if ("no_window".equals(run.failure) || "interrupted".equals(run.failure)) {
            note(id + ": skipped (" + run.failure + ")");
            return null; // not a failure: nothing ran
        }
        HubLive.Outcome outcome = run.failure != null ? HubLive.Outcome.error(run.failure) : HubLive.outcome(run.run);
        note(id + (person ? " (person)" : "") + ": " + outcome.status + (outcome.reason != null ? " " + outcome.reason : "")
                + (!outcome.blockers.isEmpty() ? " " + outcome.blockers : "") + ", " + (run.report.has("total_ms") ? run.report.get("total_ms").getAsLong() : 0) + " ms");
        return outcome;
    }

    /** The outcome into the store (lane), then the tile, the app's log, the PUT, relevance. */
    private void record(final HubWidget w, final HubLive.Outcome outcome, final boolean person) {
        final Runner r = runner;
        final String id = w.id;
        if (r == null) return;
        hub.onLane(() -> {
            if (!hub.store.recordRun(id, outcome, person)) return;
            if (HubLive.OK.equals(outcome.status)) {
                r.storageChanged(w.live.app, w.live.widget);
            } else {
                // The bot reads why its card did not move (app_log); never the URL's query (ActivityLog redacts).
                String why = HubLive.NEEDS_PERSON.equals(outcome.status) ? "needs the person on this device (" + android.text.TextUtils.join(", ", outcome.blockers) + ")"
                        : "failed: " + outcome.reason;
                r.appLog(w.live.app, "hub card " + w.slug + ": the widget's run " + why, "warn");
            }
            push(w);
            hub.liveChanged();
        });
    }

    /** Lane: the card's pending value to the server (a refused one is said in the app's log: the store's hook); a stale one pulls. */
    private void push(HubWidget w) {
        HubStore.Push p;
        try {
            p = hub.store.pushLive(w.id);
        } catch (Throwable t) {
            Log.w(TAG, "[" + hub.account + "] push " + w.id + ": " + t);
            return;
        }
        if (p.pull) hub.refreshSoon("live stale");
    }

    // MARK: debug

    private void note(String line) {
        RelayConfig.log(TAG, "[" + hub.account + "] " + line);
        synchronized (history) {
            history.add(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) + " " + line);
            while (history.size() > 30) history.remove(0);
        }
    }

    /** The debug remote's {@code hub-live}: every live card's local state and what each trigger would do now; the queue; the last runs. */
    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        long now = System.currentTimeMillis();
        o.addProperty("feature", hub.store.liveFeature());
        o.addProperty("runner", runner != null);
        o.addProperty("foreground", !ApplicationLoader.mainInterfacePaused);
        JsonArray cards = hub.store.liveDebug();
        Runner r = runner;
        java.util.Map<String, Candidate> where = new java.util.HashMap<>();
        for (Candidate c : candidates(now)) where.put(c.widget.id, c);
        for (int i = 0; i < cards.size(); i++) {
            JsonObject c = cards.get(i).getAsJsonObject();
            String id = c.get("id").getAsString();
            HubWidget w = hub.store.widget(id);
            HubLive.Local l = hub.store.liveState(id);
            Candidate cand = where.get(id);
            if (w == null || l == null) continue;
            boolean onDevice = r != null && r.target(w.live.app, w.live.widget) != null;
            boolean excluded = cand == null || cand.excluded || !onDevice;
            c.addProperty("where", cand != null ? cand.where : "gone");
            c.addProperty("onDevice", onDevice);
            c.addProperty("excluded", excluded);
            JsonObject due = new JsonObject();
            for (String trigger : new String[]{HubLive.REVEAL, HubLive.APP_CHANGE, HubLive.TAP}) due.addProperty(trigger, due(w, l, trigger, excluded, now));
            c.add("due", due);
            c.addProperty("needsPerson", HubLive.NEEDS_PERSON.equals(l.status));
            if (HubLive.NEEDS_PERSON.equals(l.status)) c.addProperty("needs", HubLive.needsKind(l.blockers));
        }
        o.add("cards", cards);
        JsonArray q = new JsonArray();
        synchronized (queue) {
            for (String id : queue) q.add(id);
            if (running != null) o.addProperty("running", running);
        }
        o.add("queue", q);
        JsonArray h = new JsonArray();
        synchronized (history) {
            for (String line : history) h.add(line);
        }
        o.add("history", h);
        return o;
    }
}
