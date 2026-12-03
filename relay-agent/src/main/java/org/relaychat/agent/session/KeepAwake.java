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

        Holds(boolean screen, boolean wakeLock, long wakeLockTimeoutMs, boolean fgs, Set<Integer> forceVisible, String notification, int account,
              String bot, String host, String message, boolean declinable, long deadManMs, boolean needsYouPlain, boolean paused) {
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
                    + " forceVisible=" + forceVisible + " notification=" + notification + (needsYouPlain ? " needsYouPlain" : "") + (paused ? " paused" : "");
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

    /** One account's run. */
    private static final class Run {
        final int account;
        State state = State.WORKING;
        String botUserId;
        String bot;
        String host = "";
        String message = "";
        boolean declinable;
        boolean running;
        long commandDeadline;
        final long startedAt;
        long since;
        long lastEnd;
        long workingMs;
        long waitingMs;
        boolean fgsCapped;
        int commands;

        Run(int account, long now) {
            this.account = account;
            this.startedAt = now;
            this.since = now;
            this.lastEnd = now;
        }
    }

    public final Timing timing;
    private final Clock clock;
    private volatile Effector effector;
    private final Log log;
    private final LinkedHashMap<Integer, Run> runs = new LinkedHashMap<Integer, Run>();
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

    /**
     * A command starts on the account's agent page (after consent; a consent wait never starts a run). IDLE → WORKING;
     * WORKING: the wake lock is re-armed to the command's remaining time + the margin. Ignored while the person has the
     * page (WAITING_PERSON).
     */
    public synchronized void commandStarted(int account, String botUserId, String botName, String host, long deadlineElapsedMs) {
        long now = clock.elapsedMs();
        Run r = runs.get(account);
        if (r == null) {
            r = new Run(account, now);
            runs.put(account, r);
            note(account, "IDLE → WORKING (" + botName + ")");
        } else if (r.state == State.WAITING_PERSON) {
            note(account, "command while waiting for the person: ignored");
            return;
        }
        r.botUserId = botUserId;
        r.bot = botName;
        if (host != null && !host.isEmpty()) r.host = host;
        r.running = true;
        r.commandDeadline = deadlineElapsedMs;
        r.commands++;
        publish("command");
    }

    /** The command's result was delivered: the gap starts (the wake lock is re-armed to the margin). */
    public synchronized void commandEnded(int account, String host) {
        Run r = runs.get(account);
        if (r == null) return;
        r.running = false;
        r.lastEnd = clock.elapsedMs();
        if (host != null && !host.isEmpty()) r.host = host;
        publish("result");
    }

    /** The page's host changed (the notification text). */
    public synchronized void hostChanged(int account, String host) {
        Run r = runs.get(account);
        if (r == null || host == null || host.isEmpty() || host.equals(r.host)) return;
        r.host = host;
        publish("host");
    }

    /** A command of the run's bot was claimed: the gap starts over (review Important 5, "cancelled by a claim"). */
    public synchronized void noteClaim(int account) {
        Run r = runs.get(account);
        if (r != null) r.lastEnd = Math.max(r.lastEnd, clock.elapsedMs());
    }

    /** {@code hand_over}: WORKING → WAITING_PERSON (the service with "needs you" only). */
    public synchronized void handOver(int account, String message, boolean declinable) {
        Run r = runs.get(account);
        if (r == null || r.state != State.WORKING) {
            note(account, "hand-over ignored (" + (r == null ? "IDLE" : r.state.name()) + ")");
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
        note(account, "WORKING → WAITING_PERSON");
        publish("hand_over");
    }

    /** Done on a hand-over: WAITING_PERSON → WORKING (re-acquired; the gap starts now). */
    public synchronized void handOverDone(int account) {
        Run r = runs.get(account);
        if (r == null || r.state != State.WAITING_PERSON) return;
        long now = clock.elapsedMs();
        r.waitingMs += now - r.since;
        r.since = now;
        r.lastEnd = now;
        r.state = State.WORKING;
        r.message = "";
        r.fgsCapped = false;
        note(account, "WAITING_PERSON → WORKING (Done)");
        publish("done");
    }

    /** Ends the account's run: everything it held is released. */
    public synchronized void end(int account, String reason) {
        Run r = runs.remove(account);
        if (r == null) return;
        finishRun(r, reason);
        publish(reason);
    }

    /**
     * Ends the account's run only when it is {@code botUserId}'s (independent review, minor: another bot's
     * {@code denied} ended the first bot's run). True when it ended.
     */
    public synchronized boolean endIfBot(int account, String botUserId, String reason) {
        Run r = runs.get(account);
        if (r == null || botUserId == null || !botUserId.equals(r.botUserId)) return false;
        runs.remove(account);
        finishRun(r, reason);
        publish(reason);
        return true;
    }

    /** The bot whose run the account has, or null (tests, debug). */
    public synchronized String runBot(int account) {
        Run r = runs.get(account);
        return r != null ? r.botUserId : null;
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
                runs.remove(r.account);
                finishRun(r, reason);
                any = true;
            }
        }
        if (any) publish(reason);
    }

    /**
     * The account's session thread, periodically: the 180 s gap ({@code busy}: a command runs, is queued, or a claim is
     * in flight, so no gap), a command past its deadline + grace, the hand-over service cap. Returns the reason when
     * the run ended now, else null.
     */
    public synchronized String tick(int account, boolean busy) {
        Run r = runs.get(account);
        if (r == null) return null;
        long now = clock.elapsedMs();
        if (r.state == State.WORKING) {
            if (r.running && r.commandDeadline > 0 && now > r.commandDeadline + timing.deadlineGraceMs) {
                runs.remove(account);
                finishRun(r, "deadline");
                publish("deadline");
                return "deadline";
            }
            if (!busy && !r.running && now - r.lastEnd >= timing.gapMs) {
                runs.remove(account);
                finishRun(r, "idle");
                if (!foreground && effector != null) effector.notice("stopped", account, r.bot, r.host);
                publish("idle");
                return "idle";
            }
        } else if (r.state == State.WAITING_PERSON && !r.fgsCapped && now - r.since >= timing.handOverFgsCapMs) {
            r.fgsCapped = true;
            note(account, "hand-over: the service stops after " + (timing.handOverFgsCapMs / 1000) + " s; a plain notification stays");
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

    public synchronized State state(int account) {
        Run r = runs.get(account);
        return r != null ? r.state : State.IDLE;
    }

    /** A run holds the phone for this account now (the pill's "Awake" glyph). */
    public synchronized boolean holding(int account) {
        Run r = runs.get(account);
        return r != null && (r.state == State.WORKING || !r.fgsCapped);
    }

    /**
     * §7: with the run's service up, the run's bot's commands are claimed in the background (WORKING or WAITING_PERSON
     * before the hand-over cap); other bots, no run, or no service: no.
     */
    public synchronized boolean claimsInBackground(int account, String botUserId) {
        Run r = runs.get(account);
        if (r == null || !fgsUp || botUserId == null || !botUserId.equals(r.botUserId)) return false;
        return r.state == State.WORKING || (r.state == State.WAITING_PERSON && !r.fgsCapped);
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
        Run r = runs.get(account);
        long now = clock.elapsedMs();
        o.addProperty("state", r != null ? r.state.name() : State.IDLE.name());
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
        long deadMan = 0;
        for (Run r : runs.values()) {
            if (r.state == State.WORKING) {
                working = true;
                workingRun = r;
                fv.add(r.account);
                long remaining = r.running && r.commandDeadline > 0 ? Math.max(0, r.commandDeadline - now) : 0;
                wakeLockMs = Math.max(wakeLockMs, remaining + timing.wakeLockMarginMs);
                deadMan = Math.max(deadMan, remaining + timing.wakeLockMarginMs);
            } else if (r.state == State.WAITING_PERSON) {
                if (r.fgsCapped) {
                    plain = true;
                    if (waiting == null) waiting = r;
                } else {
                    waiting = r;
                    deadMan = Math.max(deadMan, Math.max(30_000, timing.handOverFgsCapMs - (now - r.since) + 30_000));
                }
            }
        }
        boolean waitingFgs = waiting != null && !waiting.fgsCapped;
        boolean fgs = working || waitingFgs;
        String notification = waitingFgs ? "needs_you" : working ? "browsing" : "none";
        Run shown = waitingFgs ? waiting : workingRun != null ? workingRun : waiting;
        boolean paused = working && !fgsUp && !foreground;
        return new Holds(working, working, wakeLockMs, fgs, fv, notification, shown != null ? shown.account : -1,
                shown != null ? shown.bot : "", shown != null ? shown.host : "", shown != null ? shown.message : "",
                shown != null && shown.declinable, deadMan, plain && !waitingFgs, paused);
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
        String line = "keep-awake" + (account >= 0 ? " [" + account + "]" : "") + ": " + text;
        events.add(line);
        while (events.size() > 40) events.remove(0);
        if (log != null) log.log(line);
    }

    /** For tests: the runs' accounts. */
    synchronized Map<Integer, State> states() {
        Map<Integer, State> m = new LinkedHashMap<Integer, State>();
        for (Run r : runs.values()) m.put(r.account, r.state);
        return m;
    }
}
