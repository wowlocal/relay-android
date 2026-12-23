package org.relaychat.agent.cloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The decisions of a hand-off on Android (docs relay-cloud-handoff.md, "What moves, and when" and "The device ›
 * Android"; iOS {@code CloudFence}): which task pages may move (the committable rule), when Android commits them (the
 * foreground service's cap, the service turned off, no service at all; never at {@code onStop} while the service keeps
 * the page running), when a page on the phone is fenced and let go again (the 2 s socket fence), and what the phone
 * does with a site the cloud holds when Relay is open again (the lazy return). Pure; the glue applies them.
 */
public final class CloudPolicy {
    private CloudPolicy() {
    }

    /** A page whose sync socket has been down this long fences itself (finding 2). */
    public static final long SOCKET_DOWN_FENCE_MS = 2_000;
    /** A site the cloud took over comes back after this long without a command (finding 14). */
    public static final long IDLE_RETURN_MS = 180_000;
    /** A site that refused the cloud stays on the phone this long. */
    public static final long REFUSAL_MEMORY_MS = 24 * 3_600_000L;
    /**
     * iOS: a command running at the hide gets this long to finish and deliver; then it is {@code interrupted}. Android
     * commits only after the foreground service let go of the page (its run ended, or the service is gone), so a
     * running command is named interrupted at once; kept for the shared rule's record.
     */
    public static final long RUNNING_COMMAND_GRACE_MS = 5_000;
    /** Cookies are polled this often while a page is synced (WebView has no cookie observer). */
    public static final long COOKIE_POLL_MS = 2_000;
    /**
     * Android: with no run of the task holding the foreground service, Relay in the background this long commits the
     * page (a system dialog or a picker pauses the activity for a moment; that never moves anything).
     */
    public static final long COMMIT_DEBOUNCE_MS = 3_000;

    // MARK: Committable (finding 5)

    /** What the session knows of a task page when it would commit. */
    public static final class PageFacts {
        public boolean hasLivePage = true;
        /** A hand-over or Take over. */
        public boolean personHasPage;
        /** A consent or eval question of the task is up. */
        public boolean questionUp;
        /** Watched or unwatched right now (the page moves between the stage and the screen). */
        public boolean inTransit;
        /** The task has popups over its page. */
        public boolean hasPopupStack;
        /** A bot app ({@code relayapp://}), a widget page or a {@code relay.browse} page. */
        public boolean isAppOrWidget;
        public String site;
        /** The person keeps the site on the phone (Settings, or the row's Keep on phone). */
        public boolean keptOnPhone;
        /** When the site last refused the cloud (Unix ms), or -1. */
        public long refusedAt = -1;
        /** The budgets kept it on the phone ("too much page data …"), else null. */
        public String overBudget;
        /** The shadow has the page: at least one sync went through and none is owed in full. */
        public boolean synced;
    }

    /** null: committable; else why the page stays on the phone (the row's words). */
    public static String keptReason(PageFacts f, long nowMs) {
        if (!f.hasLivePage || f.site == null || f.site.isEmpty()) return "no page";
        if (f.isAppOrWidget) return "a bot app's page";
        if (f.personHasPage) return "you have the page";
        if (f.questionUp) return "a question is waiting for you";
        if (f.inTransit) return "the page was moving on screen";
        if (f.hasPopupStack) return "the page has a popup open";
        if (f.keptOnPhone) return "you keep " + f.site + " on the phone";
        if (f.refusedAt >= 0 && nowMs - f.refusedAt < REFUSAL_MEMORY_MS) return "the site wouldn't continue in the cloud";
        if (f.overBudget != null) return f.overBudget;
        if (!f.synced) return "the cloud has not got the page yet";
        return null;
    }

    public static boolean committable(PageFacts f, long nowMs) {
        return keptReason(f, nowMs) == null;
    }

    // MARK: When Android commits (design "The device › Android")

    /**
     * Whether a committable task page should be committed now, and why. Android's foreground service already runs a
     * working task for minutes without a reload, so a short absence keeps the page on the phone. A page moves when
     * Relay is in the background and the service no longer keeps it running:
     * <ul>
     * <li>{@code service_off}: the task's run still holds but the service is not up (the person turned it off, or
     *     Android refused to start it);</li>
     * <li>{@code service_cap}: the task's run ended in the background (the 180 s gap, a deadline): the service would
     *     stop at its cap;</li>
     * <li>{@code no_service}: no run of the task holds and Relay has been in the background {@link #COMMIT_DEBOUNCE_MS}
     *     (its page would only be paused there).</li>
     * </ul>
     * Process death has no commit: the plugin's dead-man rule and the phone's socket fence cover it. Null: stay.
     */
    public static String commitReason(boolean foreground, long backgroundForMs, boolean runHolds, boolean fgsUp, boolean runEndedInBackground) {
        if (foreground) return null;
        if (runHolds) return fgsUp ? null : "service_off";
        if (runEndedInBackground) return "service_cap";
        return backgroundForMs >= COMMIT_DEBOUNCE_MS ? "no_service" : null;
    }

    // MARK: The hold is per site (two holders on one site)

    /** One live task page as the site rule sees it. */
    public static final class SiteTask {
        public String key;
        /** The page's site, or null (not an http(s) page: it blocks nothing). */
        public String site;
        /** Why it stays on the phone ({@link #keptReason}), or null: committable. */
        public String kept;
        /** Why Android would commit it now ({@link #commitReason}), or null: not now. */
        public String reason;
        /** Committed already (fenced). */
        public boolean fenced;

        public SiteTask(String key, String site, String kept, String reason, boolean fenced) {
            this.key = key;
            this.site = site;
            this.kept = kept;
            this.reason = reason;
            this.fenced = fenced;
        }
    }

    /**
     * The sites to commit now and their tasks (finding 1: one holder per site). Committability is per task but the hold
     * is per site: a site commits only when every live task on it is committable and due; one that is not (a hand-over,
     * the person's Take over, a question, a service still working it) keeps the whole site on the phone, or the phone
     * would keep a live, unfenced page of a site the cloud holds. A site with a task already fenced is not committed again.
     */
    public static Map<String, java.util.List<String>> sitesToCommit(java.util.List<SiteTask> tasks) {
        Map<String, java.util.List<String>> out = new LinkedHashMap<String, java.util.List<String>>();
        java.util.Set<String> blocked = new java.util.HashSet<String>();
        for (SiteTask t : tasks) {
            if (t.site == null) continue;
            if (t.fenced || t.kept != null || t.reason == null) {
                blocked.add(t.site);
                continue;
            }
            java.util.List<String> list = out.get(t.site);
            if (list == null) out.put(t.site, list = new java.util.ArrayList<String>());
            list.add(t.key);
        }
        for (String site : blocked) out.remove(site);
        return out;
    }

    // MARK: Open → phone (the lazy return)

    public enum ReturnKind {
        /** No route (or this phone's): nothing to do; a page fenced here may resume. */
        RESUME_HERE,
        /** Committed by this device and not taken over: {@code POST /v2/cloud/unfence}, nothing reloads. */
        UNFENCE,
        /** The cloud has it: bring it back ({@link ReturnAction#reason}). */
        BRING_BACK,
        /** The cloud has it (or is taking it over) and keeps it for now: a remote task. */
        STAY,
        /** Another of the person's devices holds it: this phone's copy waits. */
        ELSEWHERE
    }

    public static final class ReturnAction {
        public final ReturnKind kind;
        /** {@code person}, {@code handover}, {@code task_end} or {@code idle} for BRING_BACK. */
        public final String reason;

        ReturnAction(ReturnKind kind, String reason) {
            this.kind = kind;
            this.reason = reason;
        }

        static ReturnAction of(ReturnKind k) {
            return new ReturnAction(k, null);
        }

        static ReturnAction bringBack(String reason) {
            return new ReturnAction(ReturnKind.BRING_BACK, reason);
        }

        @Override
        public String toString() {
            return kind.name().toLowerCase(java.util.Locale.ROOT) + (reason != null ? "(" + reason + ")" : "");
        }
    }

    /**
     * What the phone does with a site's route while Relay is open (in front, at launch, on every route event and every
     * idle check): un-fence a committed site at once; keep a site the cloud took over until Bring back
     * ({@code personAsked}), a hand-over, the task's end, or 180 s without a command ({@code nowMs}: Unix ms).
     * Cloud-first: a site committed to the cloud (start, return, away) stays until Bring back, and no idle bring-back.
     */
    public static ReturnAction returnAction(CloudWire.Route route, String deviceId, long nowMs, boolean personAsked) {
        if (route == null) return ReturnAction.of(ReturnKind.RESUME_HERE);
        switch (route.state) {
            case PHONE:
                return ReturnAction.of(route.heldBy(deviceId) ? ReturnKind.RESUME_HERE : ReturnKind.ELSEWHERE);
            case COMMITTED:
                if (route.committedToCloud()) {
                    // Cloud-first (docs/relay-cloud-first.md): a start, a return or an away commit is the cloud's from the
                    // commit; only the person's own Bring back pulls it.
                    return personAsked ? ReturnAction.bringBack("person") : ReturnAction.of(ReturnKind.STAY);
                }
                return ReturnAction.of(route.device.equals(deviceId) || route.device.isEmpty() ? ReturnKind.UNFENCE : ReturnKind.ELSEWHERE);
            case MOVING:
                // The takeover runs (at most 20 s): Bring back waits for it to land.
                return personAsked ? ReturnAction.bringBack("person") : ReturnAction.of(ReturnKind.STAY);
            case CLOUD:
            default:
                if (personAsked) return ReturnAction.bringBack("person");
                for (CloudWire.RouteTask t : route.tasks) if (t.handover != null && (route.returnWait == null || !route.returnWait.equals(t.handover.id))) return ReturnAction.bringBack("handover");
                if (route.tasks.isEmpty()) return ReturnAction.bringBack("task_end");
                // Cloud-first: an idle page stays in the cloud (the service closes it after 15 min: idle_end).
                if (route.cloudFirst) return ReturnAction.of(ReturnKind.STAY);
                long last = 0;
                for (CloudWire.RouteTask t : route.tasks) if (t.lastCommandAt != null) last = Math.max(last, t.lastCommandAt);
                if (last == 0 && route.since != null) last = route.since;
                if (last > 0 && nowMs - last >= IDLE_RETURN_MS) return ReturnAction.bringBack("idle");
                return ReturnAction.of(ReturnKind.STAY);
        }
    }

    // MARK: Which tasks a take-back reopens

    /**
     * The tasks a take-back of a site reopens on the phone (relay-cloud-wire.md: "A route back on {@code phone} keeps its
     * tasks only while it is a pending take-back"). A pending take-back ({@code pendingRoute}) reopens exactly its route's
     * tasks: a task that ended in the cloud (the bot closed it, the give-back "task end") is not on it and is not made
     * again, even when this device's memory of the commit ({@code remembered}) or the mailbox still names it. Otherwise
     * (this device's own Bring back, a give-back it asked for: the route lists no tasks) the tasks this device remembers
     * of the site's last cloud route, even none (every task ended: the route lost them), else (no memory: a relaunch)
     * the mailbox's pages. A task the mailbox marks {@code ended} is never reopened. {@code mailbox} null: before it is
     * read (the restore gates).
     */
    public static List<CloudWire.RouteTask> tasksToReopen(CloudWire.Route pendingRoute, CloudWire.Route remembered, CloudWire.Mailbox mailbox) {
        List<CloudWire.RouteTask> out = new ArrayList<CloudWire.RouteTask>();
        CloudWire.Route known = pendingRoute != null ? pendingRoute : remembered;
        if (known != null) {
            for (CloudWire.RouteTask t : known.tasks) {
                CloudWire.Mailbox.Page page = mailbox != null ? mailbox.page(t.bot, t.task) : null;
                if (page == null || !page.ended) out.add(t);
            }
            return out;
        }
        if (mailbox != null) {
            for (CloudWire.Mailbox.Page p : mailbox.pages) {
                if (p.ended) continue; // the bot closed it in the cloud: its state only
                CloudWire.RouteTask t = new CloudWire.RouteTask();
                t.bot = p.bot;
                t.task = p.task;
                t.url = p.url;
                out.add(t);
            }
        }
        return out;
    }

    /** The mailbox's pages of tasks {@code reopened} does not name (ended in the cloud): only the site's cookies come back. */
    public static List<CloudWire.Mailbox.Page> endedPages(List<CloudWire.RouteTask> reopened, CloudWire.Mailbox mailbox) {
        List<CloudWire.Mailbox.Page> out = new ArrayList<CloudWire.Mailbox.Page>();
        if (mailbox == null) return out;
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (CloudWire.RouteTask t : reopened) keys.add(t.key());
        for (CloudWire.Mailbox.Page p : mailbox.pages) if (!keys.contains(p.bot + "/" + p.task)) out.add(p);
        return out;
    }

    /**
     * The origins whose localStorage a take-back writes without a task page: only when no page is reopened (every
     * task ended in the cloud; a reopened page's take-back writes every origin of the mailbox itself), each origin the
     * mailbox has localStorage for, without an export error, that {@code filter} allows. Sorted. The device writes
     * them from a document of the origin that runs no site script (sessionStorage is the ended tab's: not written).
     */
    public static List<String> pagelessStorageOrigins(List<CloudWire.RouteTask> reopened, CloudWire.Mailbox mailbox, CloudSite.ImportFilter filter) {
        List<String> out = new ArrayList<String>();
        if (mailbox == null || (reopened != null && !reopened.isEmpty())) return out;
        for (Map.Entry<String, JsonObject> e : mailbox.origins.entrySet()) {
            JsonObject data = e.getValue();
            if (data == null || data.has("error") || !data.has("localStorage") || !data.get("localStorage").isJsonObject()) continue;
            if (filter != null && !filter.allowsOrigin(e.getKey())) continue;
            out.add(e.getKey());
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** A closing page's last-state flush waits at most this for the service's ack (then the page closes all the same). */
    public static final long CLOSE_FLUSH_MS = 2_000;

    /**
     * Whether a task page about to close first sends its last state (storage and cookies, read while it still lives): a
     * page the warm sync follows, on, not fenced (a committed page's state went with the commit and the cloud holds the
     * site now: a delta of it would overwrite the cloud's), not frozen (it would not answer). A rotation the page made
     * just before the close (the bot's after-check refreshing a token) then reaches the shadow; else the next cloud start
     * uses the token the phone has spent.
     */
    public static boolean flushOnClose(boolean on, boolean followed, boolean fenced, boolean frozen) {
        return on && followed && !fenced && !frozen;
    }

    /** Tries of a take-back's pageless storage write before the mailbox is acknowledged without it. */
    public static final int PAGELESS_TRIES = 3;

    /** What a take-back does after its pageless storage write ({@link #pagelessStorageOrigins}). */
    public enum PagelessOutcome {
        /** Every origin written (or none wanted): the mailbox is acknowledged. */
        DONE,
        /** Some origin not written (a WebView that did not answer, Relay in the background): the mailbox and the site's
         * memory are kept and the write is tried again on a later routes read (Relay in front reads them). */
        RETRY,
        /** Not written after {@link #PAGELESS_TRIES} tries: acknowledged with the cookies only. */
        GIVE_UP
    }

    /** {@code written}: origins written (-1: no WebView); {@code tries}: this try's number, from 1. */
    public static PagelessOutcome pagelessOutcome(int written, int wanted, int tries) {
        if (written >= wanted) return PagelessOutcome.DONE;
        return tries >= PAGELESS_TRIES ? PagelessOutcome.GIVE_UP : PagelessOutcome.RETRY;
    }

    // MARK: The socket fence (finding 2)

    public enum SocketAction {
        NONE,
        /** Pause the synced pages (as a commit does). */
        FENCE,
        /** Fenced by the socket: ask the plugin who holds the sites before resuming. */
        CHECK_ROUTES
    }

    /**
     * A synced page whose socket has been down 2 s fences itself; once fenced it asks the plugin who holds its site
     * ({@code routesChecked}: asked since the socket went down) and resumes only when the answer is the phone.
     * {@code socketDownSinceMs} -1: the socket is up (or not wanted).
     */
    public static SocketAction socketAction(long socketDownSinceMs, long nowMs, boolean hasSyncedPages, boolean fencedBySocket, boolean routesChecked) {
        if (!hasSyncedPages || socketDownSinceMs < 0) return SocketAction.NONE;
        if (fencedBySocket) return routesChecked ? SocketAction.NONE : SocketAction.CHECK_ROUTES;
        if (routesChecked) return SocketAction.NONE; // resumed after the plugin said the phone holds the sites
        return nowMs - socketDownSinceMs >= SOCKET_DOWN_FENCE_MS ? SocketAction.FENCE : SocketAction.NONE;
    }

    // MARK: Sites that refused the cloud (remembered 24 h)

    /** Site → when it refused the cloud (Unix ms); persisted as JSON in the account's kv. */
    public static final class Refusals {
        /** The encoded key of {@link #counted} (a site never starts with {@code #}). */
        static final String EPOCHS_KEY = "#epochs";
        /** Sites whose counted epoch is kept (the oldest dropped beyond). */
        static final int MAX_COUNTED = 64;
        private final Map<String, Long> at = new LinkedHashMap<String, Long>();
        /**
         * Site → the route epoch whose {@code failed: refused} was recorded. The plugin keeps {@code failed} on a route
         * until its next state change and publishes the route again at the same epoch on every task-list change (and a
         * route read after a relaunch shows it again): only a newer epoch is a new refusal. Persisted, and kept when the
         * refusal expires or is forgotten ({@link #clear}), so an old {@code failed} is never recorded again.
         */
        private final LinkedHashMap<String, Long> counted = new LinkedHashMap<String, Long>();

        public synchronized void refused(String site, long nowMs) {
            if (site != null && !site.isEmpty()) at.put(site, nowMs);
        }

        /**
         * A route (an event or a route read): remembered when the site refused the cloud ({@code failed: refused}) at an
         * epoch newer than the one already recorded for it. True when it was recorded now.
         */
        public synchronized boolean noteRoute(CloudWire.Route route, long nowMs) {
            if (route == null || !route.siteRefusedCloud() || route.site == null || route.site.isEmpty()) return false;
            Long seen = counted.get(route.site);
            if (seen != null && seen >= route.epoch) return false;
            counted.remove(route.site);
            counted.put(route.site, route.epoch);
            while (counted.size() > MAX_COUNTED) counted.remove(counted.keySet().iterator().next());
            refused(route.site, nowMs);
            return true;
        }

        /** When the site last refused (within the memory), else -1. */
        public synchronized long refusedAt(String site, long nowMs) {
            Long t = site != null ? at.get(site) : null;
            if (t == null) return -1;
            if (nowMs - t >= REFUSAL_MEMORY_MS) {
                at.remove(site);
                return -1;
            }
            return t;
        }

        /** The person explicitly retried this site and the cloud accepted it. */
        public synchronized void accepted(String site) {
            at.remove(site);
        }

        /** Forgets every site's refusal (debug: the lab's cases share one site); the counted epochs stay. */
        public synchronized void clear() {
            at.clear();
        }

        public synchronized String encode(long nowMs) {
            JsonObject o = new JsonObject();
            for (Iterator<Map.Entry<String, Long>> it = at.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Long> e = it.next();
                if (nowMs - e.getValue() >= REFUSAL_MEMORY_MS) it.remove();
                else o.addProperty(e.getKey(), e.getValue());
            }
            if (!counted.isEmpty()) {
                JsonObject epochs = new JsonObject();
                for (Map.Entry<String, Long> e : counted.entrySet()) epochs.addProperty(e.getKey(), e.getValue());
                o.add(EPOCHS_KEY, epochs);
            }
            return o.toString();
        }

        public static Refusals decode(String text) {
            Refusals r = new Refusals();
            JsonObject o = CloudJson.parseObject(text);
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                try {
                    if (EPOCHS_KEY.equals(e.getKey())) {
                        if (e.getValue().isJsonObject()) {
                            for (Map.Entry<String, JsonElement> c : e.getValue().getAsJsonObject().entrySet()) {
                                try {
                                    r.counted.put(c.getKey(), c.getValue().getAsLong());
                                } catch (RuntimeException ignore) {
                                    // a bad entry is dropped
                                }
                            }
                        }
                        continue;
                    }
                    r.at.put(e.getKey(), e.getValue().getAsLong());
                } catch (RuntimeException ignore) {
                    // a bad entry is dropped
                }
            }
            return r;
        }
    }
}
