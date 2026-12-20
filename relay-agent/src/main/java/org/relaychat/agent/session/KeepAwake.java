package org.relaychat.agent.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Keep-awake while an agent works offscreen (docs/relay/AGENT-OFFSCREEN.md §6, the owner's override; the probe's
 * {@code Session.java} made host-agnostic): one per process, a run per account session.
 *
 * <pre>
 * IDLE ──first command executed on the agent's page (after consent)──▶ WORKING
 * WORKING ──hand_over──▶ WAITING_PERSON ──Done──▶ WORKING
 * any ──Stop (bar, pill, notification), close, the page closing, denied, page_frozen/crashed, I can't, browser_closed,
 *       180 s without a command, a command past its deadline + 30 s, the activity's end, logout, offscreen off, an
 *       account switch, take over, the service's dead-man──▶ IDLE (everything released)
 * </pre>
 *
 * WORKING holds the screen on, a partial wake lock (re-armed at each command start to {@code remaining_ms + 210 s},
 * and to 210 s at each result), the foreground service with "&lt;bot&gt; is browsing &lt;host&gt;", and forceVisible on the
 * account's agent pages. WAITING_PERSON holds only the service, with "&lt;bot&gt; needs you"; after 10 min the service
 * stops and a plain "needs you" notification stays (D3). No absolute run cap (D2): a run that keeps issuing commands
 * keeps the phone working; hold durations are logged so the decision can be revisited.
 *
 * <p>Pure Java: the host turns {@link Holds} into Android's holds ({@link Effector}) and reports whether the foreground
 * service could start. Every method is thread-safe; the gap is checked by the account's session thread
 * ({@link #tick}), the same thread that decides background claims (review Important 5: atomic).
 */
public final class KeepAwake {
    public enum State { IDLE, WORKING, WAITING_PERSON }

    /** The thresholds (D10); tests and the debug remote shorten them. */
    public static final class Timing {
        /** No command for this long (counted from the last result; a claim or a running command holds) ends a run. */
        public volatile long gapMs = 180_000;
        /** A single command running this long past its deadline ends the run. */
        public volatile long deadlineGraceMs = 30_000;
        /** The wake lock's own timeout beyond a command's remaining time (it cannot outlive a dead machine by more). */
        public volatile long wakeLockMarginMs = 210_000;
        /** WAITING_PERSON keeps the foreground service this long, then a plain notification stays (D3). */
        public volatile long handOverFgsCapMs = 600_000;
    }

    /** What the host should hold now, over every account's run. */
    public static final class Holds {
        public final boolean screen;
        public final boolean wakeLock;
        public final long wakeLockTimeoutMs;
        public final boolean fgs;
        /** The accounts whose agent pages are forced visible (WORKING). */
        public final Set<Integer> forceVisible;
        /** {@code none}, {@code browsing} or {@code needs_you} (the service's notification). */
        public final String notification;
        public final int account;
        public final String bot;
        public final String host;
        public final String message;
        public final boolean declinable;
        /** The service stops itself when not fed again within this (review Important 7; tied to the gap, not a run cap). */
        public final long deadManMs;
        /** A plain "&lt;bot&gt; needs you" notification without the service (the hand-over cap passed). */
        public final boolean needsYouPlain;
        /** WORKING without the service while Relay is in the background: the "paused" notification (§6.2). */
        public final boolean paused;
        /** Phone control's run: the notification says "is using <app>" and its hand-over offers Done. */
        public final boolean phone;
        /**
         * Parallel tasks: the task keys ({@code <account>|<bot>/<task>}) whose pages are forced visible (WORKING), one line
         * per run for the service notification ("Vitalik · flights — github.com — working"), and its title ("Vitalik
         * needs you" / "2 agent tasks are browsing" / "" for one task: the host keeps today's text).
         */
        public final Set<String> forceVisibleTasks;
        public final List<String> lines;
        public final String title;
        /** Runs holding now (WORKING or WAITING_PERSON before the cap). */
        public final int runs;
        /** The task key ({@code <bot>/<task>}) of the run the notification shows ("" when none): its tap watches it. */
        public String task = "";

        Holds(boolean screen, boolean wakeLock, long wakeLockTimeoutMs, boolean fgs, Set<Integer> forceVisible, String notification, int account,
              String bot, String host, String message, boolean declinable, long deadManMs, boolean needsYouPlain, boolean paused) {
            this(screen, wakeLock, wakeLockTimeoutMs, fgs, forceVisible, notification, account, bot, host, message, declinable, deadManMs,
                    needsYouPlain, paused, new TreeSet<String>(), new ArrayList<String>(), "", 0, false);
        }

        Holds(boolean screen, boolean wakeLock, long wakeLockTimeoutMs, boolean fgs, Set<Integer> forceVisible, String notification, int account,
              String bot, String host, String message, boolean declinable, long deadManMs, boolean needsYouPlain, boolean paused,
              Set<String> forceVisibleTasks, List<String> lines, String title, int runs) {
            this(screen, wakeLock, wakeLockTimeoutMs, fgs, forceVisible, notification, account, bot, host, message, declinable, deadManMs,
                    needsYouPlain, paused, forceVisibleTasks, lines, title, runs, false);
        }

        Holds(boolean screen, boolean wakeLock, long wakeLockTimeoutMs, boolean fgs, Set<Integer> forceVisible, String notification, int account,
              String bot, String host, String message, boolean declinable, long deadManMs, boolean needsYouPlain, boolean paused,
              Set<String> forceVisibleTasks, List<String> lines, String title, int runs, boolean phone) {
            this.phone = phone;
            this.forceVisibleTasks = Collections.unmodifiableSet(forceVisibleTasks);
            this.lines = Collections.unmodifiableList(lines);
            this.title = title;
            this.runs = runs;
            this.screen = screen;
            this.wakeLock = wakeLock;
            this.wakeLockTimeoutMs = wakeLockTimeoutMs;
            this.fgs = fgs;
            this.forceVisible = Collections.unmodifiableSet(forceVisible);
            this.notification = notification;
            this.account = account;
            this.bot = bot;
            this.host = host;
            this.message = message;
            this.declinable = declinable;
            this.deadManMs = deadManMs;
            this.needsYouPlain = needsYouPlain;
            this.paused = paused;
        }

        /** Nothing held (the invariant after every IDLE). */
        public boolean nothing() {
            return !screen && !wakeLock && !fgs && forceVisible.isEmpty() && "none".equals(notification);
        }

        public String describe() {
            return "screen=" + screen + " wakeLock=" + wakeLock + (wakeLock ? "(" + (wakeLockTimeoutMs / 1000) + "s)" : "") + " fgs=" + fgs
                    + " forceVisible=" + forceVisible + (forceVisibleTasks.isEmpty() ? "" : forceVisibleTasks.toString()) + " notification=" + notification
                    + (runs > 1 ? " runs=" + runs : "") + (needsYouPlain ? " needsYouPlain" : "") + (paused ? " paused" : "");
        }
    }

    /** The host's side (Relay: {@code RelayAgentAwake}). Called with the machine's lock held: post, never block or call back. */
    public interface Effector {
        void apply(Holds holds);

        /** A one-shot notice: {@code stopped} (a run ended by the gap while Relay is in the background, review minor). */
        void notice(String kind, int account, String bot, String host);
    }

    public interface Log {
        void log(String line);
    }

    /** One task's run (parallel tasks: a run per task key; the default task's key is "<bot>/"). */
    private static final class Run {
        final int account;
        final String task;
        String title = "";
        State state = State.WORKING;
        String botUserId;
        String bot;
        String host = "";
        String message = "";
        boolean declinable;
        boolean running;
        /** Acts on the phone's other apps (docs/relay/AGENT-PHONE.md): its notification says so (Done on a hand-over). */
        boolean phone;
        long commandDeadline;
        final long startedAt;
        long since;
        long lastEnd;
        long workingMs;
        long waitingMs;
        boolean fgsCapped;
        int commands;

        Run(int account, String task, long now) {
            this.account = account;
            this.task = task;
            this.startedAt = now;
            this.since = now;
            this.lastEnd = now;
        }
    }

    public final Timing timing;
    private final Clock clock;
    private volatile Effector effector;
    private final Log log;
    /** Runs by {@code <account>|<task key>}. */
    private final LinkedHashMap<String, Run> runs = new LinkedHashMap<String, Run>();
    private boolean foreground = true;
    private boolean fgsUp;
    private String fgsStartError = "";
    private int fgsFailures;
    private Holds last;
    private String lastReason = "start";
    private long lastChangeAt;
    private final List<JsonObject> holdLog = new ArrayList<JsonObject>();
    private final List<String> events = new ArrayList<String>();
    private boolean invariantOk = true;

    public KeepAwake(Clock clock, Timing timing, Effector effector, Log log) {
        this.clock = clock;
        this.timing = timing != null ? timing : new Timing();
        this.effector = effector;
        this.log = log;
        this.last = computeHolds(0);
    }

    /** A machine that holds nothing anywhere (tests and hosts without keep-awake). */
    public static KeepAwake none() {
        return new KeepAwake(Clock.SYSTEM, null, null, null);
    }

    public void setEffector(Effector e) {
        synchronized (this) {
            effector = e;
            publish("effector");
        }
    }

    // MARK: Events

    private static String key(int account, String task) {
        return account + "|" + (task != null ? task : "");
    }

    /** The account's runs (any task). */
    private List<Run> runsOf(int account) {
        List<Run> out = new ArrayList<Run>();
        for (Run r : runs.values()) if (r.account == account) out.add(r);
        return out;
    }

    /** The task-less API of a single run per account (tests, the debug remote): the task "". */
    public void commandStarted(int account, String botUserId, String botName, String host, long deadlineElapsedMs) {
        commandStarted(account, "", botUserId, botName, "", host, deadlineElapsedMs);
    }

    /**
     * A command starts on the task's agent page (after consent; a consent wait never starts a run). IDLE → WORKING;
     * WORKING: the wake lock is re-armed to the command's remaining time + the margin. Ignored while the person has the
     * page (WAITING_PERSON).
     */
    public synchronized void commandStarted(int account, String task, String botUserId, String botName, String title, String host, long deadlineElapsedMs) {
        commandStarted(account, task, botUserId, botName, title, host, deadlineElapsedMs, false);
    }

    /** {@code phone}: the command acts on the phone's other apps (docs/relay/AGENT-PHONE.md), not on a page. */
    public synchronized void commandStarted(int account, String task, String botUserId, String botName, String title, String host, long deadlineElapsedMs, boolean phone) {
        long now = clock.elapsedMs();
        Run r = runs.get(key(account, task));
        if (r == null) {
            r = new Run(account, task, now);
            runs.put(key(account, task), r);
            note(account, task, "IDLE → WORKING (" + botName + ")");
        } else if (r.state == State.WAITING_PERSON) {
            note(account, task, "command while waiting for the person: ignored");
            return;
        }
        r.botUserId = botUserId;
        r.bot = botName;
        r.phone = phone;
        if (title != null) r.title = title;
        if (host != null && !host.isEmpty()) r.host = host;
        r.running = true;
        r.commandDeadline = deadlineElapsedMs;
        r.commands++;
        publish("command");
    }

    public void commandEnded(int account, String host) {
        commandEnded(account, "", host);
    }

    /** The command's result was delivered: the gap starts (the wake lock is re-armed to the margin). */
    public synchronized void commandEnded(int account, String task, String host) {
        Run r = runs.get(key(account, task));
        if (r == null) return;
        r.running = false;
        r.lastEnd = clock.elapsedMs();
        if (host != null && !host.isEmpty()) r.host = host;
        publish("result");
    }

    /** The page's host changed (the notification text). */
    public synchronized void hostChanged(int account, String task, String host) {
        Run r = runs.get(key(account, task));
        if (r == null || host == null || host.isEmpty() || host.equals(r.host)) return;
        r.host = host;
        publish("host");
    }

    public void hostChanged(int account, String host) {
        hostChanged(account, "", host);
    }

    /** A command of a run's bot was claimed: the gap of that bot's runs starts over (review Important 5). */
    public synchronized void noteClaim(int account) {
        for (Run r : runsOf(account)) r.lastEnd = Math.max(r.lastEnd, clock.elapsedMs());
    }

    /** A command of {@code botUserId} was claimed in the background: the gap of its runs starts over. */
    public synchronized void noteClaim(int account, String botUserId) {
        for (Run r : runsOf(account)) {
            if (botUserId != null && botUserId.equals(r.botUserId)) r.lastEnd = Math.max(r.lastEnd, clock.elapsedMs());
        }
    }

    public void handOver(int account, String message, boolean declinable) {
        handOver(account, "", message, declinable);
    }

    /** {@code hand_over}: WORKING → WAITING_PERSON (the service with "needs you" only). */
    public synchronized void handOver(int account, String task, String message, boolean declinable) {
        Run r = runs.get(key(account, task));
        if (r == null || r.state != State.WORKING) {
            note(account, task, "hand-over ignored (" + (r == null ? "IDLE" : r.state.name()) + ")");
            return;
        }
        long now = clock.elapsedMs();
        r.workingMs += now - r.since;
        r.since = now;
        r.state = State.WAITING_PERSON;
        r.running = false;
        r.message = message != null ? message : "";
        r.declinable = declinable;
        r.fgsCapped = false;
        note(account, task, "WORKING → WAITING_PERSON");
        publish("hand_over");
    }

    public void handOverDone(int account) {
        handOverDone(account, "");
    }

    /** Done on a hand-over: WAITING_PERSON → WORKING (re-acquired; the gap starts now). */
    public synchronized void handOverDone(int account, String task) {
        Run r = runs.get(key(account, task));
        if (r == null || r.state != State.WAITING_PERSON) return;
        long now = clock.elapsedMs();
        r.waitingMs += now - r.since;
        r.since = now;
        r.lastEnd = now;
        r.state = State.WORKING;
        r.message = "";
        r.fgsCapped = false;
        note(account, task, "WAITING_PERSON → WORKING (Done)");
        publish("done");
    }

    /** Ends every run of the account (all its tasks): everything they held is released. */
    public synchronized void end(int account, String reason) {
        List<Run> all = runsOf(account);
        if (all.isEmpty()) return;
        for (Run r : all) {
            runs.remove(key(r.account, r.task));
            finishRun(r, reason);
        }
        publish(reason);
    }

    /** Ends one task's run: everything it held is released (the other tasks' runs hold on). */
    public synchronized void end(int account, String task, String reason) {
        Run r = runs.remove(key(account, task));
        if (r == null) return;
        finishRun(r, reason);
        publish(reason);
    }

    /**
     * Ends the account's run only when it is {@code botUserId}'s (independent review, minor: another bot's
     * {@code denied} ended the first bot's run). True when it ended. Task-less: the default task's run.
     */
    public boolean endIfBot(int account, String botUserId, String reason) {
        return endIfBot(account, "", botUserId, reason);
    }

    public synchronized boolean endIfBot(int account, String task, String botUserId, String reason) {
        Run r = runs.get(key(account, task));
        if (r == null || botUserId == null || !botUserId.equals(r.botUserId)) return false;
        runs.remove(key(account, task));
        finishRun(r, reason);
        publish(reason);
        return true;
    }

    /** The bot whose run the account has (the first one), or null (tests, debug). */
    public synchronized String runBot(int account) {
        List<Run> all = runsOf(account);
        return all.isEmpty() ? null : all.get(0).botUserId;
    }

    /** Ends every run (the activity's end, the debug remote). */
    public synchronized void endAll(String reason) {
        if (runs.isEmpty()) return;
        for (Run r : new ArrayList<Run>(runs.values())) finishRun(r, reason);
        runs.clear();
        publish(reason);
    }

    /** The person switched accounts (review Important 6): a switched-away account cannot claim, so its holds go. */
    public synchronized void endOthers(int keep, String reason) {
        boolean any = false;
        for (Run r : new ArrayList<Run>(runs.values())) {
            if (r.account != keep) {
                runs.remove(key(r.account, r.task));
                finishRun(r, reason);
                any = true;
            }
        }
        if (any) publish(reason);
    }

    public String tick(int account, boolean busy) {
        return tick(account, "", busy);
    }

    /**
     * The account's session thread, periodically, per task: the 180 s gap ({@code busy}: a command of the task runs, is
     * queued, or a claim is in flight, so no gap), a command past its deadline + grace, the hand-over service cap.
     * Returns the reason when the task's run ended now, else null.
     */
    public synchronized String tick(int account, String task, boolean busy) {
        Run r = runs.get(key(account, task));
        if (r == null) return null;
        long now = clock.elapsedMs();
        if (r.state == State.WORKING) {
            if (r.running && r.commandDeadline > 0 && now > r.commandDeadline + timing.deadlineGraceMs) {
                runs.remove(key(account, task));
                finishRun(r, "deadline");
                publish("deadline");
                return "deadline";
            }
            if (!busy && !r.running && now - r.lastEnd >= timing.gapMs) {
                runs.remove(key(account, task));
                finishRun(r, "idle");
                if (!foreground && effector != null) effector.notice("stopped", account, r.bot, r.host);
                publish("idle");
                return "idle";
            }
        } else if (r.state == State.WAITING_PERSON && !r.fgsCapped && now - r.since >= timing.handOverFgsCapMs) {
            r.fgsCapped = true;
            note(account, task, "hand-over: the service stops after " + (timing.handOverFgsCapMs / 1000) + " s; a plain notification stays");
            publish("handover_cap");
        }
        return null;
    }

    /** Relay came to the front or left it (the paused notice of the fallback). */
    public synchronized void setForeground(boolean front) {
        if (foreground == front) return;
        foreground = front;
        publish(front ? "foreground" : "background");
    }

    /** The host: whether the foreground service runs now, and why it could not start (empty when it could). */
    public synchronized void fgsReport(boolean up, String error) {
        boolean changed = fgsUp != up;
        fgsUp = up;
        if (error != null && !error.isEmpty()) {
            fgsStartError = error;
            fgsFailures++;
            note(-1, "foreground service did not start: " + error);
            changed = true;
        }
        if (changed) publish(up ? "fgs_up" : "fgs_down");
    }

    // MARK: Queries

    /** The account's state over its tasks: WORKING when any task works, else WAITING_PERSON when any waits, else IDLE. */
    public synchronized State state(int account) {
        State out = State.IDLE;
        for (Run r : runsOf(account)) {
            if (r.state == State.WORKING) return State.WORKING;
            out = State.WAITING_PERSON;
        }
        return out;
    }

    public synchronized State state(int account, String task) {
        Run r = runs.get(key(account, task));
        return r != null ? r.state : State.IDLE;
    }

    /** A run holds the phone for this account now (any task). */
    public synchronized boolean holding(int account) {
        for (Run r : runsOf(account)) if (r.state == State.WORKING || !r.fgsCapped) return true;
        return false;
    }

    /** The task's run holds the phone now (the row's and the pill's "Awake" glyph). */
    public synchronized boolean holding(int account, String task) {
        Run r = runs.get(key(account, task));
        return r != null && (r.state == State.WORKING || !r.fgsCapped);
    }

    /** How many of the account's tasks hold now (the debug state's {@code keepAwake.holds}). */
    public synchronized int holdCount(int account) {
        int n = 0;
        for (Run r : runsOf(account)) if (r.state == State.WORKING || !r.fgsCapped) n++;
        return n;
    }

    /**
     * §7: with a run's service up, that run's bot's commands are claimed in the background (WORKING or WAITING_PERSON
     * before the hand-over cap); other bots, no run, or no service: no. Parallel tasks: any run of the bot counts (a
     * second task of a bot that is working follows the same rule as its first).
     */
    public synchronized boolean claimsInBackground(int account, String botUserId) {
        if (!fgsUp || botUserId == null) return false;
        for (Run r : runsOf(account)) {
            if (!botUserId.equals(r.botUserId)) continue;
            if (r.state == State.WORKING || (r.state == State.WAITING_PERSON && !r.fgsCapped)) return true;
        }
        return false;
    }

    /** Some run works now with the service up (the watchdog counts background time then, §7). */
    public synchronized boolean workingWithService() {
        if (!fgsUp) return false;
        for (Run r : runs.values()) if (r.state == State.WORKING) return true;
        return false;
    }

    public synchronized boolean fgsUp() {
        return fgsUp;
    }

    public synchronized Holds holds() {
        return last;
    }

    /** The debug state's {@code keepAwake} (without the host's effective values, which the host adds). */
    public synchronized JsonObject debugState(int account) {
        JsonObject o = new JsonObject();
        List<Run> mine = runsOf(account);
        Run r = mine.isEmpty() ? null : mine.get(0);
        for (Run x : mine) if (x.state == State.WAITING_PERSON) r = x;
        for (Run x : mine) if (x.state == State.WORKING && (r == null || r.state != State.WAITING_PERSON)) r = x;
        long now = clock.elapsedMs();
        o.addProperty("state", state(account).name());
        o.addProperty("reason", lastReason);
        o.addProperty("sinceMs", r != null ? now - r.since : now - lastChangeAt);
        if (r != null) {
            o.addProperty("bot", r.bot);
            o.addProperty("host", r.host);
            o.addProperty("running", r.running);
            o.addProperty("commands", r.commands);
            o.addProperty("idleMs", r.running ? 0 : now - r.lastEnd);
            o.addProperty("runMs", now - r.startedAt);
            o.addProperty("handOverCapped", r.fgsCapped);
        }
        o.addProperty("runs", runs.size());
        o.addProperty("holdCount", holdCount(account));
        JsonArray tasks = new JsonArray();
        for (Run x : mine) {
            JsonObject t = new JsonObject();
            t.addProperty("task", x.task);
            t.addProperty("state", x.state.name());
            t.addProperty("bot", x.bot);
            t.addProperty("title", x.title);
            t.addProperty("host", x.host);
            t.addProperty("running", x.running);
            t.addProperty("idleMs", x.running ? 0 : now - x.lastEnd);
            tasks.add(t);
        }
        o.add("tasks", tasks);
        o.addProperty("title", last.title);
        JsonArray lines = new JsonArray();
        for (String l : last.lines) lines.add(l);
        o.add("lines", lines);
        o.addProperty("wantScreen", last.screen);
        o.addProperty("wantWakeLock", last.wakeLock);
        o.addProperty("wakeLockTimeoutMs", last.wakeLockTimeoutMs);
        o.addProperty("wantFgs", last.fgs);
        o.addProperty("notification", last.notification);
        o.addProperty("needsYouPlain", last.needsYouPlain);
        o.addProperty("paused", last.paused);
        o.addProperty("deadManMs", last.deadManMs);
        JsonArray fv = new JsonArray();
        for (Integer a : last.forceVisible) fv.add(a);
        o.add("wantForceVisible", fv);
        o.addProperty("fgs", fgsUp);
        o.addProperty("fgsStartError", fgsStartError);
        o.addProperty("fgsFailures", fgsFailures);
        o.addProperty("foreground", foreground);
        o.addProperty("gapMs", timing.gapMs);
        o.addProperty("handOverFgsCapMs", timing.handOverFgsCapMs);
        o.addProperty("invariant", invariantOk ? "ok" : "VIOLATION");
        JsonArray holdsLog = new JsonArray();
        for (JsonObject h : holdLog) holdsLog.add(h.deepCopy());
        o.add("holds", holdsLog);
        JsonArray ev = new JsonArray();
        for (String e : events) ev.add(e);
        o.add("events", ev);
        return o;
    }

    // MARK: Internals (lock held)

    private void finishRun(Run r, String reason) {
        long now = clock.elapsedMs();
        if (r.state == State.WORKING) r.workingMs += now - r.since;
        else r.waitingMs += now - r.since;
        JsonObject h = new JsonObject();
        h.addProperty("account", r.account);
        h.addProperty("bot", r.bot);
        h.addProperty("host", r.host);
        h.addProperty("reason", reason);
        h.addProperty("commands", r.commands);
        h.addProperty("workingMs", r.workingMs);
        h.addProperty("waitingMs", r.waitingMs);
        h.addProperty("totalMs", now - r.startedAt);
        holdLog.add(h);
        while (holdLog.size() > 20) holdLog.remove(0);
        note(r.account, r.state.name() + " → IDLE (" + reason + "); held " + ((now - r.startedAt) / 1000) + " s: working "
                + (r.workingMs / 1000) + " s, waiting " + (r.waitingMs / 1000) + " s, " + r.commands + " commands");
    }

    private Holds computeHolds(long now) {
        boolean working = false;
        long wakeLockMs = 0;
        Run waiting = null;
        Run workingRun = null;
        boolean plain = false;
        Set<Integer> fv = new TreeSet<Integer>();
        Set<String> fvTasks = new TreeSet<String>();
        List<String> lines = new ArrayList<String>();
        long deadMan = 0;
        int holdingRuns = 0;
        int waitingFgsRuns = 0;
        for (Run r : runs.values()) {
            String who = (r.bot != null ? r.bot : "Agent") + (r.title.isEmpty() ? "" : " · " + r.title);
            if (r.state == State.WORKING) {
                working = true;
                workingRun = r;
                fv.add(r.account);
                fvTasks.add(key(r.account, r.task));
                long remaining = r.running && r.commandDeadline > 0 ? Math.max(0, r.commandDeadline - now) : 0;
                wakeLockMs = Math.max(wakeLockMs, remaining + timing.wakeLockMarginMs);
                deadMan = Math.max(deadMan, remaining + timing.wakeLockMarginMs);
                holdingRuns++;
                lines.add(who + (r.host.isEmpty() ? "" : " — " + r.host) + " — working");
            } else if (r.state == State.WAITING_PERSON) {
                if (r.fgsCapped) {
                    plain = true;
                    if (waiting == null) waiting = r;
                } else {
                    if (waiting == null || waiting.fgsCapped) waiting = r;
                    waitingFgsRuns++;
                    holdingRuns++;
                    deadMan = Math.max(deadMan, Math.max(30_000, timing.handOverFgsCapMs - (now - r.since) + 30_000));
                }
                lines.add(who + (r.host.isEmpty() ? "" : " — " + r.host) + " — needs you");
            }
        }
        boolean waitingFgs = waiting != null && !waiting.fgsCapped;
        boolean fgs = working || waitingFgs;
        String notification = waitingFgs ? "needs_you" : working ? "browsing" : "none";
        Run shown = waitingFgs ? waiting : workingRun != null ? workingRun : waiting;
        boolean paused = working && !fgsUp && !foreground;
        String title = "";
        if (runs.size() > 1) {
            title = waitingFgs ? (waiting.bot != null ? waiting.bot : "Agent") + " needs you" : (holdingRuns == 1 ? "1 agent task is browsing" : holdingRuns + " agent tasks are browsing");
        }
        Holds out = new Holds(working, working, wakeLockMs, fgs, fv, notification, shown != null ? shown.account : -1,
                shown != null ? shown.bot : "", shown != null ? shown.host : "", shown != null ? shown.message : "",
                shown != null && shown.declinable, deadMan, plain && !waitingFgs, paused, fvTasks, lines, title, holdingRuns,
                shown != null && shown.phone);
        out.task = shown != null ? shown.task : "";
        return out;
    }

    private void publish(String reason) {
        long now = clock.elapsedMs();
        Holds h = computeHolds(now);
        last = h;
        lastReason = reason;
        lastChangeAt = now;
        if (runs.isEmpty()) {
            invariantOk = h.nothing();
            note(-1, "INVARIANT " + (invariantOk ? "ok" : "VIOLATION") + " after " + reason + ": " + h.describe());
        }
        Effector e = effector;
        if (e != null) e.apply(h);
    }

    private void note(int account, String text) {
        note(account, "", text);
    }

    private void note(int account, String task, String text) {
        String line = "keep-awake" + (account >= 0 ? " [" + account + (task != null && !task.isEmpty() && !task.endsWith("/") ? " " + task : "") + "]" : "") + ": " + text;
        events.add(line);
        while (events.size() > 40) events.remove(0);
        if (log != null) log.log(line);
    }

    /** For tests: the runs' accounts. */
    synchronized Map<Integer, State> states() {
        Map<Integer, State> m = new LinkedHashMap<Integer, State>();
        for (Run r : runs.values()) m.put(r.account, state(r.account));
        return m;
    }
}
