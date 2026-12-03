"""Parallel tasks smoke (docs relay-agent-tasks.md "Smoke --tasks", docs/relay/AGENT-TASKS.md) for
Tools/relay-agent-browser-smoke.py --tasks. Cases 1-21 of the design against the real plugin (0.9.0) and the emulator,
with the smoke bot (and tgw-smoke as the second bot in case 13); the device side through the DEBUG_AGENT remote and
real taps where the person acts on the list. Every case is independent: a failure is recorded and the next case runs.

Pages: task A on the test shop (127.0.0.1:8893), task B on the offscreen test page (127.0.0.1:8899, the "second
site"), C on the shop with another path. A page's load identity is `performance.timeOrigin` (it changes with every
navigation or reload).
"""
import json, os, random, threading, time, uuid

from relay_agent_modes import background as bg
from relay_agent_o2o3 import open_dm, pv, tap, _nodes

SHOP = "http://127.0.0.1:8893/index.html"
SECOND = "http://127.0.0.1:8899/offscreen.html?task=b"
THIRD = "http://127.0.0.1:8893/index.html?task=c"
SECOND_BOT_TOKEN = "mmdev-tgw-smoke.token"


class Tasks:
    def __init__(self, r):
        self.r, self.a, self.d = r, r.a, r.d
        self.bot = r.bot_id()
        self.run_id = uuid.uuid4().hex[:6]

    def tid(self, name):
        return "t%s.%s" % (self.run_id, name)

    def key(self, name, bot=None):
        return "%s/%s" % (bot or self.bot, self.tid(name))

    def cmd(self, name, action, args=None, timeout=90, title=None, token=None, channel=None, user=None, quiet=False):
        """One command of task `name` (None: the default task)."""
        task = self.tid(name) if name else None
        res = self.r.smoke.command(self.r.base, token or self.r.token, user or self.a.user, channel or self.a.channel, action, args, timeout,
                                   task=task, task_title=(title if title is not None else ("T " + name if name else None)))
        res.pop("image_base64", None)
        self.r.log.append({"task": task, "action": action, "args": args, "result": res})
        if not quiet:
            print("  [%s] %s %s -> ok=%s %s (%ss)" % (name or "default", action, json.dumps(args or {})[:80], res.get("ok"), res.get("error") or "", res.get("_seconds")))
        return res

    def state(self):
        return self.d.remote("state", wait=15).get("extra") or {}

    def task_row(self, name, st=None, bot=None):
        st = st or self.state()
        for t in st.get("tasks") or []:
            if t.get("key") == self.key(name, bot):
                return t
        return None

    def page_load(self, name, bot=None):
        r = self.d.remote("js", code="return String(performance.timeOrigin) + '|' + location.href", task=self.key(name, bot))
        res = (r.get("extra") or {}).get("result") or {}
        return res.get("value")

    def allow_when_asked(self, seconds=20):
        """Answers the permission card when it shows (the debug remote, as the person's Allow); True when it showed."""
        end = time.time() + seconds
        while time.time() < end:
            if self.state().get("consentVisible"):
                self.d.remote("allow")
                return True
            time.sleep(0.4)
        return False

    def open(self, name, url, title=None, token=None, channel=None, expect_ask=None):
        pending = bg(lambda: self.cmd(name, "open", {"url": url}, title=title, token=token, channel=channel))
        asked = False
        end = time.time() + 25
        while time.time() < end and pending.alive():
            st = self.state()
            if st.get("consentVisible"):
                asked = True
                self.d.remote("allow")
                break
            time.sleep(0.4)
        res = pending.join(120)
        if expect_ask is not None:
            self.r.check("open %s %s the person" % (name, "asked" if expect_ask else "did not ask"), asked == expect_ask, {"asked": asked})
        return res, asked

    def reset(self):
        self.d.remote("max-pages", n="default")
        self.d.remote("evictable-after", s="default")
        self.d.remote("keep-awake-gap", s="default")
        self.d.remote("stop-all")
        time.sleep(1.0)


def tasks(r):
    t = Tasks(r)
    d, a = t.d, t.a
    d.remote("offscreen", on="1")
    t.reset()
    open_dm(r)
    cases = [case1, case2, case3, case4, case5, case6, case7, case8, case9, case10, case11, case12, case13, case14, case15,
             case16, case17, case18, case19, case20, case21, case22, case23, case24, case25, case26, case27, case28, case29, case30]
    only = os.environ.get("RELAY_TASKS_CASES")
    if only:
        wanted = {int(x) for x in only.split(",")}
        cases = [c for c in cases if int(c.__name__[4:]) in wanted]
    for fn in cases:
        print("\n=== --tasks %s: %s" % (fn.__name__, (fn.__doc__ or "").strip().splitlines()[0]))
        started = time.time()
        try:
            fn(t)
        except Exception as e:  # a case's crash is a failed check, the next case runs
            import traceback
            traceback.print_exc()
            r.check("%s ran to the end" % fn.__name__, False, repr(e)[:300])
        print("  (%s: %.0f s)" % (fn.__name__, time.time() - started))
        try:
            t.reset()
        except Exception:
            pass
    return r.finish("tasks")


def host_of(url):
    url = url or ""
    return url.split("//", 1)[-1].split("/", 1)[0]


def case1(t):
    """Two tasks at once, different sites, interleaved: every result's task and url belong to its own task; each page's load identity is unchanged."""
    r = t.r
    ra, _ = t.open("a", SHOP, expect_ask=None)
    rb, _ = t.open("b", SECOND)
    r.check("(1) A opened the shop", ra.get("ok") and host_of(ra.get("url")) == "127.0.0.1:8893", ra.get("url"))
    r.check("(1) B opened the second site", rb.get("ok") and host_of(rb.get("url")) == "127.0.0.1:8899", rb.get("url"))
    la0, lb0 = t.page_load("a"), t.page_load("b")
    results = {"a": [], "b": []}

    def worker(name, actions):
        for action, args in actions:
            results[name].append(t.cmd(name, action, args, quiet=True))
            time.sleep(random.uniform(0.0, 0.4))

    acts_a = [("snapshot", None), ("type", {"index": 0, "text": "mug"}), ("scroll", {"direction": "down"}), ("snapshot", None), ("extract", {"query": "cart"})]
    acts_b = [("snapshot", None), ("scroll", {"direction": "down"}), ("snapshot", None), ("scroll", {"direction": "up"}), ("snapshot", None)]
    th = [threading.Thread(target=worker, args=("a", acts_a)), threading.Thread(target=worker, args=("b", acts_b))]
    for x in th:
        x.start()
    for x in th:
        x.join(180)
    bad = []
    for name, want in (("a", "127.0.0.1:8893"), ("b", "127.0.0.1:8899")):
        for res in results[name]:
            if res.get("task") != t.tid(name) or (res.get("url") and host_of(res.get("url")) != want):
                bad.append({"task": name, "got_task": res.get("task"), "url": res.get("url"), "error": res.get("error")})
    r.check("(1) every result's task and site are its own (%d results)" % (len(results["a"]) + len(results["b"])), not bad, bad[:3])
    r.check("(1) every interleaved command answered ok", all(x.get("ok") for x in results["a"] + results["b"]),
            [x.get("error") for x in results["a"] + results["b"] if not x.get("ok")])
    la1, lb1 = t.page_load("a"), t.page_load("b")
    r.check("(1) neither page was reloaded or navigated by the other task", la0 == la1 and lb0 == lb1, {"a": [la0, la1], "b": [lb0, lb1]})
    st = t.state()
    r.check("(1) two live task pages on the stage", st.get("livePages") == 2, st.get("livePages"))


def case2(t):
    """A slow task does not block: A waits 10 s, B's three commands each answer within 3 s."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    wait = bg(lambda: t.cmd("a", "wait", {"seconds": 10}, timeout=60))
    time.sleep(1.0)
    times = []
    for action in ("snapshot", "scroll", "snapshot"):
        started = time.time()
        res = t.cmd("b", action, {"direction": "down"} if action == "scroll" else None)
        times.append((round(time.time() - started, 2), res.get("ok")))
    r.check("(2) B's three commands answered within 3 s each while A waited", all(s < 3.0 and ok for s, ok in times), times)
    res = wait.join(60)
    r.check("(2) A's wait ended ok", res.get("ok"), res.get("outcome"))


def case3(t):
    """A randomized interleave: 3 tasks x 12 commands from 3 threads; every result's site is its task's (cap 4 for this case: a bot has N - 1)."""
    r = t.r
    t.d.remote("max-pages", n="4")
    sites = {"a": SHOP, "b": SECOND, "c": THIRD}
    for name, url in sites.items():
        t.open(name, url)
    results = {k: [] for k in sites}

    def worker(name):
        rnd = random.Random(name)
        for _ in range(12):
            action = rnd.choice(["snapshot", "scroll", "extract", "status"])
            args = {"direction": rnd.choice(["up", "down"])} if action == "scroll" else {"query": "title"} if action == "extract" else None
            results[name].append(t.cmd(name, action, args, quiet=True))
            time.sleep(rnd.uniform(0.0, 0.3))

    th = [threading.Thread(target=worker, args=(n,)) for n in sites]
    for x in th:
        x.start()
    for x in th:
        x.join(300)
    bad = []
    for name, url in sites.items():
        for res in results[name]:
            u = res.get("url") or ""
            if res.get("task") != t.tid(name) or (u and not u.startswith(url.split("?")[0][:30]) ) or (u and name == "c" and "task=c" not in u) or (u and name == "a" and "task=c" in u):
                bad.append({"task": name, "got": res.get("task"), "url": u, "error": res.get("error")})
    n = sum(len(v) for v in results.values())
    r.check("(3) %d interleaved results: each belongs to its task and its site" % n, not bad and n == 36, bad[:4])


def case4(t):
    """The chip lists the tasks: the stack with its count; the task list (screenshot, labels)."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    open_dm(r)
    time.sleep(1.5)
    p = pv(t.d)
    r.check("(4) the pill is a stack of 2", p.get("pillCount") == 2, {"count": p.get("pillCount"), "pill": p.get("pill")})
    r.check("(4) the pill's label counts the tasks", "2 agent tasks" in (p.get("pillDescription") or ""), p.get("pillDescription"))
    r.shot("tasks-04-stack.png", "--tasks (4): two tasks: the pill is a stack with its count 2 (front task's thumbnail and lines)", "stack")
    # A real tap on the pill opens the list (two tasks).
    if p.get("pillRect"):
        tap(r, p["pillRect"])
        time.sleep(1.2)
    p = pv(t.d)
    if not p.get("taskListOpen"):
        t.d.remote("task-list", on="1")
        time.sleep(1.0)
        p = pv(t.d)
    rows = ((p.get("taskList") or {}).get("rows")) or []
    labels = [x.get("label") for x in rows]
    r.check("(4) the list shows both rows", len(rows) == 2, labels)
    r.check("(4) the rows' labels name the bot and the task", any("T a" in (l or "") for l in labels) and any("T b" in (l or "") for l in labels), labels)
    r.shot("tasks-04-list.png", "--tasks (4): the task list (rows: bot · title over site · activity; Stop all)", "list")
    # A tap outside the card closes the list and acts on nothing underneath.
    card = (p.get("taskList") or {}).get("cardRect") or {}
    if card:
        t.d.tap(card["cx"], min(card["y"] + card["h"] + 200, 1400))
        time.sleep(0.8)
    r.check("(4) a tap outside closed the list", not pv(t.d).get("taskListOpen"))


def case5(t):
    """Watching one while another works: watch A; B runs open/click/type; "1 more" shows; switching to B from the list puts A back without a reload."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    la0 = t.page_load("a")
    t.d.remote("watch", task=t.key("a"))
    time.sleep(1.5)
    res = [t.cmd("b", "open", {"url": SECOND + "&again=1"}), t.cmd("b", "click", {"index": 0}), t.cmd("b", "snapshot")]
    r.check("(5) B ran open/click/snapshot while A was watched", all(x.get("ok") or x.get("error") == "no_element" for x in res), [x.get("error") for x in res])
    st = t.state()
    ra = t.task_row("a", st)
    r.check("(5) A is the watched page", ra and ra.get("watched"), ra)
    p = pv(t.d)
    r.check("(5) the \"more\" pill shows the other task", p.get("more") == "1 more", p.get("more"))
    r.shot("tasks-05-watching-more.png", "--tasks (5): A watched (its bar); \"1 more\" at the top right for B", "watch")
    if p.get("moreRect"):
        tap(r, p["moreRect"])
        time.sleep(1.2)
    rows = ((pv(t.d).get("taskList") or {}).get("rows")) or []
    row_b = next((x for x in rows if x.get("key") == t.key("b")), None)
    if row_b and row_b.get("rect"):
        tap(r, row_b["rect"])
        time.sleep(3.0)
    st = t.state()
    r.check("(5) B is watched after its row's tap", (t.task_row("b", st) or {}).get("watched"), t.task_row("b", st))
    r.check("(5) A went back to the stage", (t.task_row("a", st) or {}).get("placement") == "staged", t.task_row("a", st))
    r.check("(5) A was not reloaded", t.page_load("a") == la0)
    r.shot("tasks-05-switched.png", "--tasks (5): switched to B from the list; A back on the stage", "switch")
    t.d.remote("unwatch")
    time.sleep(1.0)


def case6(t):
    """Per-task Stop: B's wait and queued command answer stopped; A goes on; B's next open and a new task name both ask again."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    wait = bg(lambda: t.cmd("b", "wait", {"seconds": 15}, timeout=60))
    time.sleep(1.0)
    queued = bg(lambda: t.cmd("b", "snapshot", timeout=60))
    time.sleep(1.0)
    t.d.remote("stop", task=t.key("b"))
    w, q = wait.join(30), queued.join(30)
    r.check("(6) B's running wait answered stopped", w.get("error") == "stopped", w.get("error"))
    r.check("(6) B's queued command answered stopped", q.get("error") == "stopped", q.get("error"))
    ra = t.cmd("a", "snapshot")
    r.check("(6) A goes on", ra.get("ok"), ra.get("error"))
    _, asked = t.open("b", SECOND)
    r.check("(6) B's next open asked again", asked)
    t.d.remote("stop", task=t.key("b"))
    time.sleep(0.5)
    _, asked2 = t.open("n", THIRD)
    r.check("(6) an open under a new task name asked again too", asked2)


def case7(t):
    """Per-task hand-over, two at once: the older is in front; watching A shows A's card only; Done on A ends only A's (note names A's title); Stop on B ends B's."""
    r = t.r
    t.open("a", SHOP, title="flights")
    t.open("b", SECOND, title="hotels")
    ha = t.cmd("a", "hand_over", {"reason": "Sign in for A", "message": "Please sign in (A)"}, title="flights")
    time.sleep(1.0)
    hb = t.cmd("b", "hand_over", {"reason": "Sign in for B", "message": "Please sign in (B)"}, title="hotels")
    ida, idb = ha.get("handover_id"), hb.get("handover_id")
    r.check("(7) both hand-overs started", ha.get("ok") and hb.get("ok") and ida and idb, {"a": ha.get("error"), "b": hb.get("error")})
    st = t.state()
    r.check("(7) the front task is the older request (A)", st.get("frontTask") == t.key("a"), st.get("frontTask"))
    open_dm(r)
    time.sleep(1.0)
    p = pv(t.d)
    r.check("(7) the pill reads A's request in front", "Please sign in (A)" in (p.get("pill") or ""), p.get("pill"))
    r.check("(7) the count is accent (a task needs the person)", p.get("pillCountAccent"), p.get("pillCountAccent"))
    r.shot("tasks-07-two-requests.png", "--tasks (7): two hand-overs: the front card is A's (older), the count accent", "handover")
    t.d.remote("watch", task=t.key("a"))
    time.sleep(1.8)
    p = pv(t.d)
    rq = (p.get("requestCard") or {}).get("text") or ""
    r.check("(7) watching A shows A's request card only", "Please sign in (A)" in rq and "(B)" not in rq, rq)
    r.shot("tasks-07-watch-a-card.png", "--tasks (7): A watched: its own request card", "handover")
    rb_before = t.cmd("b", "snapshot")
    r.check("(7) B's commands answer person_in_control (B is handed over too)", rb_before.get("error") == "person_in_control", rb_before.get("error"))
    t.d.remote("done", task=t.key("a"))
    time.sleep(2.0)
    sa, va = r.handover(ida)
    sb, vb = r.handover(idb)
    r.check("(7) Done on A ended A's hand-over done", (va or {}).get("state") == "done", va)
    r.check("(7) B's hand-over is still active (its record exists and has not ended)", bool(vb) and bool((vb or {}).get("state"))
            and (vb or {}).get("state") not in ("done", "stopped", "declined", "app_lost", "browser_closed", "timeout", "expired"), vb)
    r.check("(7) A's hand-over record has its task title", (va or {}).get("task_title") == "flights", (va or {}).get("task_title"))
    t.d.remote("unwatch")
    time.sleep(1.0)
    t.d.remote("stop", task=t.key("b"))
    time.sleep(2.0)
    sb, vb = r.handover(idb)
    r.check("(7) Stop on B ended B's hand-over stopped", (vb or {}).get("state") == "stopped", vb)


def case8(t):
    """Take over one while another runs: A's commands answer person_in_control; B's run."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    t.d.remote("watch", task=t.key("a"))
    time.sleep(1.5)
    ok = t.d.remote("takeover", task=t.key("a")).get("ok")
    r.check("(8) Take over A", ok)
    ra = t.cmd("a", "snapshot")
    rb = t.cmd("b", "snapshot")
    r.check("(8) A answers person_in_control", ra.get("error") == "person_in_control", ra.get("error"))
    r.check("(8) B runs", rb.get("ok"), rb.get("error"))
    t.d.remote("giveback", task=t.key("a"))
    time.sleep(0.5)
    ra2 = t.cmd("a", "snapshot")
    r.check("(8) after Give back A runs again", ra2.get("ok"), ra2.get("error"))
    t.d.remote("unwatch")


def case9(t):
    """Cap and eviction (N = 2 here; a bot alone may use all N): A busy, B evictable, C opens -> B evicted (task_closed, last_url), A untouched, no new card, the notice by the pill; A and C busy: D answers busy."""
    r = t.r
    t.d.remote("max-pages", n="2")
    t.open("a", SHOP)
    t.open("b", SECOND)
    t.d.remote("evictable-after", s="2")
    wait = bg(lambda: t.cmd("a", "wait", {"seconds": 15}, timeout=60))
    time.sleep(3.0)
    rc, asked = t.open("c", THIRD)
    p9 = pv(t.d) or {}
    r.check("(9) C opened by evicting the bot's own evictable B", rc.get("ok"), rc.get("error"))
    nr, pr = p9.get("noticeRect") or {}, p9.get("pillRect") or {}
    near = bool(nr and pr) and nr.get("y", 0) >= 200 and (abs((nr.get("y", 0) + nr.get("h", 0)) - pr.get("y", 0)) < 3 * pr.get("h", 1)
                                                           or abs(nr.get("y", 0) - (pr.get("y", 0) + pr.get("h", 0))) < 3 * pr.get("h", 1))
    r.check("(9) the eviction notice shows by the pill, clear of the chat header", near, {"notice": p9.get("notice"), "noticeRect": nr, "pillRect": pr})
    r.check("(9) no consent card for C (the bot is allowed)", not asked)
    rbs = t.cmd("b", "snapshot")
    r.check("(9) B answers no_browser with task_closed evicted", rbs.get("error") == "no_browser" and rbs.get("task_closed") == "evicted", {k: rbs.get(k) for k in ("error", "task_closed")})
    r.check("(9) B's last_url is its site", host_of(rbs.get("last_url")) == "127.0.0.1:8899", rbs.get("last_url"))
    st = t.state()
    r.check("(9) A untouched (still live)", (t.task_row("a", st) or {}).get("live"), t.task_row("a", st))
    open_dm(r)
    r.shot("tasks-09-evicted-notice.png", "--tasks (9): after the eviction (the notice \"Closed … to make room\" shows for 4 s)", "evict")
    t.d.remote("evictable-after", s="600")
    wait2 = bg(lambda: t.cmd("c", "wait", {"seconds": 10}, timeout=60))
    time.sleep(1.0)
    rd = t.cmd("d", "open", {"url": SECOND})
    r.check("(9) A and C busy: D's open answers busy", rd.get("error") == "busy", rd.get("error"))
    body = json.dumps(rd).lower()
    named = [n for n in ("agent browser", "agent-browser", "tgw", "widget smoke", t.bot.lower()) if n in body]
    r.check("(9) busy carries retry_after_s, tasks_running and its reason, and names no bot", rd.get("retry_after_s") == 30 and rd.get("tasks_running") == 2
            and rd.get("reason") in ("bot_limit", "device_full") and not named, {"retry_after_s": rd.get("retry_after_s"), "tasks_running": rd.get("tasks_running"),
                                                                              "reason": rd.get("reason"), "named": named})
    wait.join(60)
    wait2.join(60)
    t.d.remote("max-pages", n="default")
    r.check("(9) the real N is 3", t.state().get("maxLivePages") == 3, t.state().get("maxLivePages"))


def case10(t):
    """Keep-awake counting: A and B working: holds 2; Stop A: still held; B's gap passes: released."""
    r = t.r
    # Isolated from the cases before it: their runs released first (a previous case's late run kept a hold once).
    end = time.time() + 30
    while time.time() < end and ((t.state().get("keepAwake") or {}).get("holdCount") or 0) > 0:
        time.sleep(1.0)
    t.d.remote("keep-awake-gap", s="6")
    t.open("a", SHOP)
    t.open("b", SECOND)
    t.cmd("a", "snapshot")
    t.cmd("b", "snapshot")
    ka = t.state().get("keepAwake") or {}
    r.check("(10) two tasks hold", ka.get("holdCount") == 2, ka.get("holdCount"))
    t.d.remote("stop", task=t.key("a"))
    time.sleep(1.0)
    ka = t.state().get("keepAwake") or {}
    r.check("(10) Stop A: B still holds", ka.get("holdCount") == 1 and ka.get("state") == "WORKING", {k: ka.get(k) for k in ("holdCount", "state")})
    # B's gap (6 s) and the tick: released within 20 s (polled, not one fixed sleep).
    end = time.time() + 20
    ka = t.state().get("keepAwake") or {}
    while time.time() < end and not (ka.get("holdCount") == 0 and ka.get("state") == "IDLE"):
        time.sleep(1.0)
        ka = t.state().get("keepAwake") or {}
    r.check("(10) B's gap passed: released", ka.get("holdCount") == 0 and ka.get("state") == "IDLE", {k: ka.get(k) for k in ("holdCount", "state")})


def case11(t):
    """Default task: two commands without task share one page, which is not A's or B's."""
    r = t.r
    t.open("a", SHOP)
    r1, _ = t.open(None, SECOND + "&default=1")
    r2 = t.cmd(None, "snapshot")
    r.check("(11) the default task's commands carry no task", "task" not in r1 and "task" not in r2, {"r1": r1.get("task"), "r2": r2.get("task")})
    r.check("(11) the second default command read the default page", "default=1" in (r2.get("url") or ""), r2.get("url"))
    st = t.state()
    keys = [x.get("key") for x in st.get("tasks") or []]
    r.check("(11) the default task is its own record (<bot>/)", (t.bot + "/") in keys and t.key("a") in keys, keys)


def case12(t):
    """Unknown and closed tasks: a never-opened task: no_browser; status/close there ok; close {all} ends a queued command of another task (no_browser, closed)."""
    r = t.r
    rs = t.cmd("never", "snapshot")
    r.check("(12) snapshot in a never-opened task: no_browser without task_closed", rs.get("error") == "no_browser" and "task_closed" not in rs, rs.get("error"))
    r.check("(12) status there: ok", t.cmd("never", "status").get("ok"))
    r.check("(12) close there: ok", t.cmd("never", "close").get("ok"))
    t.open("a", SHOP)
    t.open("b", SECOND)
    wait = bg(lambda: t.cmd("a", "wait", {"seconds": 12}, timeout=60))
    time.sleep(1.0)
    queued = bg(lambda: t.cmd("a", "snapshot", timeout=60))
    time.sleep(1.0)
    st = t.cmd("b", "status")
    names = [x.get("task") for x in st.get("tasks") or []]
    r.check("(12) status lists the bot's tasks (never 'watched')", t.tid("a") in names and t.tid("b") in names and "watched" not in json.dumps(st.get("tasks")), names)
    ca = t.cmd("c", "close", {"all": True})
    q, w = queued.join(30), wait.join(30)
    r.check("(12) close {all}: ok", ca.get("ok"), ca.get("outcome"))
    r.check("(12) A's queued command answered no_browser, task_closed closed", q.get("error") == "no_browser" and q.get("task_closed") == "closed", {k: q.get(k) for k in ("error", "task_closed")})
    r.check("(12) A's running wait answered no_browser, task_closed closed", w.get("error") == "no_browser" and w.get("task_closed") == "closed", {k: w.get(k) for k in ("error", "task_closed")})
    r.check("(12) no live pages after close {all}", t.state().get("livePages") == 0, t.state().get("livePages"))


def _second_bot(t):
    path = os.path.join(os.path.dirname(os.environ.get("RELAY_BROWSER_MM_TOKEN_FILE", "")), SECOND_BOT_TOKEN)
    if not os.path.exists(path):
        return None, None, None
    token = open(path).read().strip()
    status, me = t.r.smoke.http(t.r.base, token, "GET", "/api/v4/users/me")
    status, dm = t.r.smoke.http(t.r.base, token, "POST", "/api/v4/channels/direct", [me.get("id"), t.a.user])
    return token, (dm or {}).get("id"), me.get("id")


def case13(t):
    """Two bots at once: each with a task; consent once per bot; neither's status lists the other's task; busy names no other bot."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2 or not dm2:
        r.check("(13) a second bot token (tgw-smoke) and its DM with the person", False, "missing")
        return
    t.d.remote("forget")
    _, asked1 = t.open("a", SHOP)
    res2, asked2 = t.open("x", SECOND, token=token2, channel=dm2)
    r.check("(13) the second bot's task opened its own page", res2.get("ok"), res2.get("error"))
    _, again1 = t.open("a2", THIRD)
    r.check("(13) each bot was asked once (the first page of each asked; the smoke bot's second task did not)", asked1 and asked2 and not again1,
            {"bot1": asked1, "bot2": asked2, "bot1 second task": again1})
    t.cmd("a2", "close")
    s1 = t.cmd("a", "status")
    s2 = t.cmd("x", "status", token=token2, channel=dm2)
    n1 = [x.get("task") for x in s1.get("tasks") or []]
    n2 = [x.get("task") for x in s2.get("tasks") or []]
    r.check("(13) the smoke bot's status lists only its own tasks", t.tid("x") not in n1 and t.tid("a") in n1, n1)
    r.check("(13) the second bot's status lists only its own", t.tid("a") not in n2 and t.tid("x") in n2, n2)
    t.d.remote("max-pages", n="2")
    rb = t.cmd("y", "open", {"url": THIRD}, token=token2, channel=dm2)
    body = json.dumps(rb).lower()
    named = [n for n in ("agent browser", "agent-browser", t.bot.lower(), t.tid("a").lower()) if n in body]
    r.check("(13) the second bot at its own cap: busy (bot_limit), naming no other bot or its task", rb.get("error") == "busy"
            and rb.get("reason") == "bot_limit" and not named, {"error": rb.get("error"), "reason": rb.get("reason"), "named": named})
    t.cmd("x", "close", {"all": True}, token=token2, channel=dm2)


def case14(t):
    """Concurrent evals: one code card at a time, each answered separately."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SHOP + "?b=1")
    ea = bg(lambda: t.cmd("a", "eval", {"code": "return document.title", "purpose": "A's title"}, timeout=90))
    time.sleep(0.5)
    eb = bg(lambda: t.cmd("b", "eval", {"code": "return location.search", "purpose": "B's query"}, timeout=90))
    seen = []
    end = time.time() + 40
    answered = 0
    while time.time() < end and answered < 2:
        st = t.state()
        if st.get("evalPromptVisible"):
            if answered == 0 and st.get("evalWaiting", 0) < 1 and time.time() < end - 25:
                # Give the second eval time to reach its turn (it waits behind the first card).
                time.sleep(0.4)
                continue
            seen.append({"prompt": st.get("evalPrompt"), "waiting": st.get("evalWaiting")})
            if answered == 0:
                r.shot("tasks-14-code-card.png", "--tasks (14): one code card at a time (the other waits its turn)", "eval")
            t.d.remote("eval-once")
            answered += 1
            time.sleep(1.5)
        time.sleep(0.3)
    a, b = ea.join(60), eb.join(60)
    r.check("(14) the second card waited while the first was up", seen and seen[0].get("waiting") == 1, seen[:2])
    r.check("(14) both evals ran after their own answers", a.get("ok") and b.get("ok"), {"a": a.get("error"), "b": b.get("error")})


def case15(t):
    """Cancel across tasks: cancelling B's queued command leaves A's queue."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    bw = bg(lambda: t.cmd("b", "wait", {"seconds": 6}, timeout=60))
    aw = bg(lambda: t.cmd("a", "wait", {"seconds": 6}, timeout=60))
    time.sleep(1.0)
    cid = str(uuid.uuid4())
    bq = bg(lambda: t.r.smoke.command(t.r.base, t.r.token, t.a.user, t.a.channel, "snapshot", None, 60, cid, task=t.tid("b")))
    aq = bg(lambda: t.cmd("a", "snapshot", timeout=60))
    time.sleep(1.5)
    t.r.http("POST", "/plugins/org.relaychat.browser/v2/commands/%s/cancel" % cid, {})
    b, a = bq.join(30), aq.join(30)
    r.check("(15) B's queued command answered cancelled", b.get("error") == "cancelled", b.get("error"))
    r.check("(15) A's queued command ran", a.get("ok"), a.get("error"))
    aw.join(30)
    bw.join(30)


def case16(t):
    """A popup inside a task stays in its stack; closing the task closes both; the other task is untouched."""
    r = t.r
    t.open("a", "http://127.0.0.1:8893/oauth-opener.html")
    t.open("b", SECOND)
    snap = t.cmd("a", "snapshot")
    obs = snap.get("observation") or ""
    idx = None
    for line in obs.splitlines():
        if ("sign in" in line.lower() or "popup" in line.lower() or "continue" in line.lower()) and line.startswith("["):
            idx = int(line[1:line.index("]")])
            break
    if idx is None:
        r.check("(16) the popup test page is served (http://127.0.0.1:8893/oauth-opener.html)", False, (snap.get("error") or obs[:200]))
        return
    t.cmd("a", "click", {"index": idx})
    time.sleep(2.0)
    st = t.state()
    entries = [e for e in ((t.d.remote("stage").get("extra") or {}).get("stage") or {}).get("entries") or [] if e.get("task") == t.key("a")]
    r.check("(16) the popup is in A's stack", len(entries) >= 2, [e.get("url") for e in entries])
    t.cmd("a", "close")
    time.sleep(1.5)
    entries = [e for e in ((t.d.remote("stage").get("extra") or {}).get("stage") or {}).get("entries") or [] if e.get("task") == t.key("a")]
    r.check("(16) closing A closed its whole stack", not entries, entries)
    r.check("(16) B untouched", t.cmd("b", "snapshot").get("ok"))


def case17(t):
    """Relaunch with two tasks: both running commands answer app_restarted; both hand-overs end app_lost."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    ha = t.cmd("a", "hand_over", {"reason": "relaunch test A"})
    t.d.remote("giveback", task=t.key("a"))
    hb = t.cmd("b", "hand_over", {"reason": "relaunch test B"})
    ida, idb = ha.get("handover_id"), hb.get("handover_id")
    t.d.remote("done", task=t.key("a"))
    time.sleep(1.0)
    wa = bg(lambda: t.cmd("a", "wait", {"seconds": 20}, timeout=60))
    time.sleep(2.0)
    t.d.relaunch(settle=10)
    w = wa.join(60)
    r.check("(17) A's running wait answered app_restarted", w.get("error") == "app_restarted", w.get("error"))
    time.sleep(3.0)
    sb, vb = r.handover(idb) if idb else (0, {})
    r.check("(17) B's open hand-over ended app_lost", (vb or {}).get("state") == "app_lost", vb)
    open_dm(r)


def case18(t):
    """Background and foreground with two tasks running; the foreground notification lists both tasks."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    t.cmd("a", "snapshot")
    t.cmd("b", "snapshot")
    notes = t.d.adb("shell", "dumpsys notification --noredact")
    block = notes[notes.find("relay_agent_browsing"):][:4000] if "relay_agent_browsing" in notes else ""
    r.check("(18) the service notification lists both tasks", "agent tasks are browsing" in notes and "T a" in notes and "T b" in notes,
            block[:300])
    t.d.adb("shell", "cmd statusbar expand-notifications")
    time.sleep(1.5)
    r.shot("tasks-18-notification.png", "--tasks (18): the foreground notification: \"2 agent tasks are browsing\", one line per task, Stop all", "background")
    t.d.adb("shell", "cmd statusbar collapse")
    t.d.adb("shell", "input keyevent HOME")
    time.sleep(3.0)
    ra = t.cmd("a", "snapshot")
    rb = t.cmd("b", "snapshot")
    r.check("(18) in the background both tasks' commands ran (their service holds)", ra.get("ok") and rb.get("ok"), {"a": ra.get("error"), "b": rb.get("error")})
    t.d.launch()
    time.sleep(2.0)
    r.check("(18) in front again both run", t.cmd("a", "snapshot").get("ok") and t.cmd("b", "snapshot").get("ok"))


def case19(t):
    """Offscreen off: the two tasks take turns on the visible browser; client_features lacks tasks."""
    r = t.r
    t.d.remote("offscreen", on="0")
    try:
        t.d.remote("browse", url=SHOP)
        time.sleep(3.0)
        res = [bg(lambda: t.cmd("a", "wait", {"seconds": 3}, timeout=60))]
        time.sleep(0.3)
        res.append(bg(lambda: t.cmd("b", "snapshot", timeout=60)))
        # Offscreen off: the permission is the sheet; the person allows (the debug remote).
        t.allow_when_asked(15)
        a, b = res[0].join(60), res[1].join(60)
        r.check("(19) both answered on the one browser", a.get("ok") and b.get("ok"), {"a": a.get("error"), "b": b.get("error")})
        r.check("(19) the device sent no tasks feature (task_ignored)", b.get("_task_ignored") is True and "tasks" not in (b.get("_client_features") or []), {k: b.get(k) for k in ("_task_ignored", "_client_features")})
        r.check("(19) B's snapshot waited its turn (A's wait held the page)", 2.0 <= b.get("_seconds", 0) < 30, b.get("_seconds"))
    finally:
        t.d.remote("close-browser")
        t.d.remote("offscreen", on="1")
        time.sleep(1.0)


def case20(t):
    """Attribution: A's and B's visits are driver bot with their titles; a page the person opened is driver person and the context's page; page_text never reads another bot's page."""
    r = t.r
    t.d.remote("clear-history")
    t.open("a", SHOP, title="shop")
    t.open("b", SECOND, title="probe")
    t.d.remote("browse", url="http://127.0.0.1:8899/keepawake.html?person=1")
    time.sleep(4.0)
    ctx = (t.d.remote("context").get("extra") or {}).get("browsing") or {}
    visits = ctx.get("visits") or []
    # The newest visit of each page (earlier cases' visits of the same sites stay in the context: case 19 drove the shop
    # in the person's own browser with offscreen off, a bot visit without a task).
    newest = list(reversed(visits))
    va = next((v for v in newest if "8893" in (v.get("url") or "")), {})
    vb = next((v for v in newest if "offscreen.html?task=b" in (v.get("url") or "")), {})
    vp = next((v for v in newest if "keepawake.html" in (v.get("url") or "")), {})
    r.check("(20) A's visit: driver bot, task shop", va.get("driver") == "bot" and va.get("task") == "shop", {k: va.get(k) for k in ("driver", "bot", "task")})
    r.check("(20) B's visit: driver bot, task probe", vb.get("driver") == "bot" and vb.get("task") == "probe", {k: vb.get(k) for k in ("driver", "bot", "task")})
    r.check("(20) the person's page: driver person", vp.get("driver") == "person", {k: vp.get(k) for k in ("driver",)})
    nxt = json.dumps(ctx.get("next") or ctx.get("descriptor") or {})
    r.check("(20) the context's page is the person's", "keepawake.html" in nxt.split('"recent"')[0] if '"page"' in nxt else False, nxt[:300])
    r.check("(20) no visit of a task page is recorded as the person's", not any(v.get("driver") == "person" and ("8893" in (v.get("url") or "") or "offscreen.html" in (v.get("url") or "")) for v in visits),
            [(v.get("url"), v.get("driver")) for v in visits][-6:])
    t.d.remote("close-browser")
    # page_text never reads another bot's page: the second bot's task page watched (on top), the smoke bot reads.
    token2, dm2, bot2 = _second_bot(t)
    if token2 and dm2:
        t.open("x", SECOND + "&secret=other-bot", token=token2, channel=dm2)
        t.d.remote("watch", task=t.key("x", bot2))
        time.sleep(1.5)
        pt = t.cmd(None, "page_text")
        r.check("(20) page_text from the smoke bot did not read the second bot's watched page", "other-bot" not in json.dumps(pt), (pt.get("url"), pt.get("error")))
        t.d.remote("unwatch")
        t.cmd("x", "close", {"all": True}, token=token2, channel=dm2)


def case21(t):
    """Notification tap: Relay in the background, B needs the person; the attention notification opens B."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND)
    hb = t.cmd("b", "hand_over", {"reason": "tap test", "message": "Tap test for B"})
    t.d.adb("shell", "input keyevent HOME")
    time.sleep(3.0)
    t.d.adb("shell", "cmd statusbar expand-notifications")
    time.sleep(1.5)
    r.shot("tasks-21-needs-you.png", "--tasks (21): Relay in the background; the notification names the task that needs the person", "notification")
    nodes = _nodes(t.d)
    target = next((b for txt, b in nodes if "needs you" in txt), None)
    if target:
        t.d.tap((target[0] + target[2]) // 2, (target[1] + target[3]) // 2)
    else:
        t.d.adb("shell", "cmd statusbar collapse")
    time.sleep(5.0)
    st = t.state()
    r.check("(21) the notification's tap watched B", (t.task_row("b", st) or {}).get("watched"), {"b": t.task_row("b", st), "nodes": bool(target)})
    r.shot("tasks-21-watched-b.png", "--tasks (21): after the tap: B watched with its request card", "notification")
    t.d.remote("unwatch")


# ------------------------------------------------------------------- the independent review's cases (Android, 22-29)

THIRD_BOT_TOKEN = "mmdev-tasks-two.token"


def _bot_by_token(t, name):
    path = os.path.join(os.path.dirname(os.environ.get("RELAY_BROWSER_MM_TOKEN_FILE", "")), name)
    if not os.path.exists(path):
        return None, None, None
    token = open(path).read().strip()
    _, me = t.r.smoke.http(t.r.base, token, "GET", "/api/v4/users/me")
    _, dm = t.r.smoke.http(t.r.base, token, "POST", "/api/v4/channels/direct", [me.get("id"), t.a.user])
    return token, (dm or {}).get("id"), me.get("id")


def case22(t):
    """Review 1: another bot never reads or learns a bot's page: no text kept after close, page_text {url} and unknown_page's recent, the relay_context of another bot's DM."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2:
        r.check("(22) a second bot", False, "missing")
        return
    secret = "SECRET-22-" + t.run_id
    url1 = SECOND + "&r22=" + t.run_id
    res, _ = t.open("sec", url1)
    r.check("(22) the smoke bot's task opened", res.get("ok"), res.get("error"))
    t.d.remote("js", task=t.key("sec"), code="document.body.insertAdjacentHTML('beforeend','<p>%s</p>'); return 1" % secret)
    own = t.cmd("sec", "page_text", {"url": url1})
    r.check("(22) the bot's own page_text of its task page never answers from a kept copy", own.get("source") != "snapshot",
            {"error": own.get("error"), "source": own.get("source")})
    t.cmd("sec", "close")
    time.sleep(3.0)
    other = t.cmd(None, "page_text", {"url": url1}, token=token2, channel=dm2)
    r.check("(22) after the close, the second bot's page_text {url} gets none of its text", secret not in json.dumps(other),
            {"error": other.get("error"), "source": other.get("source")})
    unk = t.cmd(None, "page_text", {"url": "http://127.0.0.1:8893/nope-%s.html" % t.run_id}, token=token2, channel=dm2)
    ctx = (t.d.remote("context", channel=dm2).get("extra") or {})
    visits = (ctx.get("browsing") or {}).get("visits") or []
    # Each address listed must be one the person visited (or the second bot's own); never the smoke bot's task page.
    foreign = [u for u in unk.get("recent") or [] if "r22=" in u
               or not any(v.get("url") == u and (v.get("driver") == "person" or v.get("channel") == dm2) for v in visits)]
    r.check("(22) unknown_page's recent lists only the person's pages, none of the smoke bot's", not foreign, {"recent": unk.get("recent"), "foreign": foreign})
    kept = [x.get("url") for x in (ctx.get("browsing") or {}).get("snapshots") or [] if "r22=" in (x.get("url") or "")]
    r.check("(22) no kept text of the task page", not kept, kept)
    desc = json.dumps(ctx.get("descriptorFor") or {})
    r.check("(22) the relay_context of the second bot's DM lists none of the smoke bot's pages", "r22=" not in desc and "offscreen.html" not in desc, desc[:300])
    own_desc = json.dumps((t.d.remote("context", channel=t.a.channel).get("extra") or {}).get("descriptorFor") or {})
    r.check("(22) the smoke bot's own DM lists its page without the query string", "offscreen.html" in own_desc and "r22=" not in own_desc, own_desc[:300])


def case23(t):
    """Review 2: a bot never allowed, denied, evicts nothing; allowed, one page makes room when its page is made."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    token3, dm3, bot3 = _bot_by_token(t, THIRD_BOT_TOKEN)
    if not token2 or not token3:
        r.check("(23) a second and a third bot", False, "missing")
        return
    t.d.remote("max-pages", n="2")
    t.d.remote("evictable-after", s="1")
    t.open("a", SHOP)
    t.open("x", SECOND + "&x=23", token=token2, channel=dm2)
    time.sleep(2.5)
    ev0 = t.state().get("evictions") or 0
    pending = bg(lambda: t.cmd("z", "open", {"url": SHOP + "?z=23"}, token=token3, channel=dm3))
    asked, live_during = False, None
    end = time.time() + 20
    while time.time() < end and pending.alive():
        st = t.state()
        if st.get("consentVisible"):
            asked = True
            live_during = st.get("livePages")
            t.d.remote("deny")
            break
        time.sleep(0.3)
    z = pending.join(60)
    st = t.state()
    r.check("(23) the third bot was asked and denied", asked and z.get("error") == "denied", {"asked": asked, "error": z.get("error")})
    r.check("(23) nothing was evicted before or after the Deny", live_during == 2 and (st.get("evictions") or 0) == ev0,
            {"live while asked": live_during, "evictions": [ev0, st.get("evictions")]})
    ra = t.cmd("a", "snapshot")
    r.check("(23) the smoke bot's page still works", ra.get("ok"), ra.get("error"))
    res, _ = t.open("z", SHOP + "?z=23b", token=token3, channel=dm3)
    st = t.state()
    r.check("(23) allowed: its page opened and one page made room", res.get("ok") and (st.get("evictions") or 0) == ev0 + 1, {"z": res.get("error"), "evictions": st.get("evictions")})
    t.cmd("x", "close", {"all": True}, token=token2, channel=dm2)
    t.cmd("z", "close", {"all": True}, token=token3, channel=dm3)


def case24(t):
    """Review 3: the pill's touch-and-hold menu acts on the task it showed when it opened, even when another comes to the front."""
    import re
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2:
        r.check("(24) a second bot", False, "missing")
        return
    t.open("a", SHOP, title="one")
    t.open("x", SECOND + "&x=24", token=token2, channel=dm2, title="two")
    t.cmd("x", "snapshot", token=token2, channel=dm2, title="two")
    time.sleep(0.5)
    t.cmd("a", "snapshot", title="one")
    open_dm(r)
    time.sleep(1.5)
    st = t.state()
    r.check("(24) the front task is the smoke bot's", st.get("frontTask") == t.key("a"), st.get("frontTask"))
    rect = (pv(t.d) or {}).get("pillRect") or {}
    if not rect:
        r.check("(24) the pill is on screen", False, pv(t.d))
        return
    t.d.long_press(rect["cx"], rect["cy"], 900)
    time.sleep(1.2)
    r.shot("tasks-24-hold-menu.png", "--tasks (24): the pill's hold menu, opened on the smoke bot's task", "menu")
    nodes = _nodes(t.d)
    take = next((b for txt, b in nodes if txt == "Take over"), None)
    # The second bot works now: its task comes to the front while the menu is up.
    t.cmd("x", "scroll", {"direction": "down"}, token=token2, channel=dm2, title="two")
    front_at_pick = t.state().get("frontTask")
    if take:
        t.d.tap((take[0] + take[2]) // 2, (take[1] + take[3]) // 2)
    time.sleep(2.5)
    st = t.state()
    ra, rx = t.task_row("a", st) or {}, t.task_row("x", st, bot2) or {}
    r.check("(24) Take over took the smoke bot's task (the one the menu showed), not the second bot's",
            bool(take) and ra.get("takenOver") and not rx.get("takenOver"),
            {"menu": bool(take), "front at pick": front_at_pick, "a": ra.get("takenOver"), "x": rx.get("takenOver")})
    t.d.remote("giveback", task=t.key("a"))
    t.d.remote("giveback", task=t.key("x", bot2))
    t.d.remote("unwatch")
    t.cmd("x", "close", {"all": True}, token=token2, channel=dm2)


def case25(t):
    """Review 4: A's page freezes (the renderer is terminated): B's next command answers page_crashed, then no_browser with task_closed crashed and last_url."""
    r = t.r
    t.open("a", SHOP)
    t.open("b", SECOND + "&r25=1")
    t.cmd("b", "snapshot")
    pe = bg(lambda: t.cmd("a", "eval", {"purpose": "spin", "code": "while (true) {}", "timeout_ms": 2000}, timeout=120))
    end = time.time() + 30
    while time.time() < end and pe.alive():
        if t.state().get("evalPromptVisible"):
            t.d.remote("eval-once")
            break
        time.sleep(0.3)
    ra = pe.join(120)
    r.check("(25) A answered page_frozen", ra.get("error") == "page_frozen", ra.get("error"))
    time.sleep(4.0)
    b1 = t.cmd("b", "snapshot")
    b2 = t.cmd("b", "snapshot")
    r.check("(25) B's next command: page_crashed with task_closed crashed and last_url", b1.get("error") == "page_crashed"
            and b1.get("task_closed") == "crashed" and "r25=1" in (b1.get("last_url") or ""), {k: b1.get(k) for k in ("error", "task_closed", "last_url")})
    r.check("(25) then no_browser with task_closed crashed and last_url", b2.get("error") == "no_browser" and b2.get("task_closed") == "crashed"
            and "r25=1" in (b2.get("last_url") or ""), {k: b2.get(k) for k in ("error", "task_closed", "last_url")})
    open_dm(r)
    rb, asked = t.open("b", SECOND + "&r25=2")
    r.check("(25) B reopens without a new card", rb.get("ok") and not asked, {"b": rb.get("error"), "asked": asked})


def case26(t):
    """Review 5 and B: a per-task Stop persists ask-next-time at once: a new page asks while another task runs, after a process death too; Allow clears it."""
    r = t.r
    t.d.remote("forget")
    pa = bg(lambda: t.cmd("a", "open", {"url": SHOP}))
    end = time.time() + 20
    while time.time() < end and pa.alive():
        if t.state().get("consentVisible"):
            t.d.remote("allow-always")
            break
        time.sleep(0.4)
    pa.join(60)
    _, asked_b = t.open("b", SECOND)
    r.check("(26) always allowed: b did not ask", not asked_b)
    t.d.remote("stop", task=t.key("a"))
    time.sleep(1.0)
    rb = t.cmd("b", "snapshot")
    r.check("(26) B runs on after the Stop of A", rb.get("ok"), rb.get("error"))
    pid = t.d.adb("shell", "pidof org.relaychat.android.debug").strip()
    t.d.adb("shell", "run-as org.relaychat.android.debug kill -9 %s" % pid)
    time.sleep(2.0)
    t.d.launch()
    time.sleep(10.0)
    open_dm(r)
    _, asked_c = t.open("c", SHOP + "?c=26")
    r.check("(26) after a process death (B was still live at the Stop): the bot's new page asks", asked_c)
    _, asked_d = t.open("d", SHOP + "?d=26")
    r.check("(26) the Allow cleared it: the next new page does not ask (always allowed)", not asked_d)
    t.d.remote("forget")


def case27(t):
    """Review A and p9: a lone bot may use all N pages; with them all the person's, another bot gets busy device_full; while the lone bot keeps its N tasks busy, another bot's open gets a page within seconds (its least recently used page beyond N - 1 goes); the lone bot keeps N - 1, its evicted task answers task_closed evicted; then it is at its own cap (bot_limit)."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2:
        r.check("(27) a second bot", False, "missing")
        return
    t.d.remote("evictable-after", s="600")
    n = t.state().get("maxLivePages") or 3
    names = ["p%d" % i for i in range(n)]
    oks = [t.open(nm, SHOP + "?" + nm + "=27")[0].get("ok") for nm in names]
    r.check("(27) the smoke bot alone opened all %d pages" % n, all(oks), oks)
    # All the person's (taken over): nothing qualifies.
    for nm in names:
        t.d.remote("takeover", task=t.key(nm))
        time.sleep(0.8)
    full = t.cmd("x", "open", {"url": SECOND + "&x=27"}, token=token2, channel=dm2)
    r.check("(27) every page the person's: the second bot gets busy, reason device_full", full.get("error") == "busy" and full.get("reason") == "device_full",
            {k: full.get(k) for k in ("error", "reason")})
    for nm in names:
        t.d.remote("giveback", task=t.key(nm))
    t.d.remote("unwatch")
    open_dm(r)
    time.sleep(1.5)
    # The lone bot keeps all N busy with short commands in a loop.
    stop = {"v": False}
    seen = {nm: [] for nm in names}

    def loop(nm):
        while not stop["v"]:
            res = t.cmd(nm, "snapshot", quiet=True)
            seen[nm].append({k: res.get(k) for k in ("ok", "error", "task_closed", "last_url")})
            if res.get("task_closed") == "evicted":
                return
    threads = [threading.Thread(target=loop, args=(nm,), daemon=True) for nm in names]
    for th in threads:
        th.start()
    time.sleep(2.0)
    started = time.time()
    res, asked = t.open("x", SECOND + "&x=27b", token=token2, channel=dm2)
    took = time.time() - started
    time.sleep(1.5)
    stop["v"] = True
    for th in threads:
        th.join(30)
    st = t.state()
    mine = [x for x in st.get("tasks") or [] if x.get("bot") == t.bot and x.get("live")]
    r.check("(27) while the lone bot's %d tasks work, the second bot's open got a page within a few seconds" % n, res.get("ok") and took < 10,
            {"x": res.get("error"), "seconds": round(took, 1), "asked": asked})
    r.check("(27) the lone bot keeps %d live pages" % (n - 1), len(mine) == n - 1, [x.get("key") for x in mine])
    evicted = [nm for nm in names if any(e.get("task_closed") == "evicted" for e in seen[nm])]
    gone = next(iter(evicted), None)
    after = t.cmd(gone, "snapshot") if gone else {}
    r.check("(27) its evicted task's next command: no_browser with task_closed evicted and last_url",
            gone is not None and after.get("error") == "no_browser" and after.get("task_closed") == "evicted" and "=27" in (after.get("last_url") or ""),
            {"evicted": evicted, "after": {k: after.get(k) for k in ("error", "task_closed", "last_url")}})
    over = t.cmd("q", "open", {"url": SHOP + "?q=27"})
    r.check("(27) now the smoke bot is at its own cap while another bot is live: busy, reason bot_limit",
            over.get("error") == "busy" and over.get("reason") == "bot_limit", {k: over.get(k) for k in ("error", "reason")})
    t.cmd("x", "close", {"all": True}, token=token2, channel=dm2)


def case28(t):
    """Review D: offscreen off, two bots share the visible browser: a Stop of one bot's task while its command waits for the page stops it there."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2:
        r.check("(28) a second bot", False, "missing")
        return
    t.d.remote("offscreen", on="0")
    try:
        t.open(None, SHOP)
        _, _ = t.open(None, SHOP, token=token2, channel=dm2)
        w = bg(lambda: t.cmd(None, "wait", {"seconds": 6}))
        time.sleep(1.0)
        y0 = (t.d.remote("js", code="return String(window.scrollY)").get("extra") or {}).get("result") or {}
        waiting = bg(lambda: t.cmd(None, "scroll", {"direction": "down"}, token=token2, channel=dm2))
        time.sleep(1.0)
        t.d.remote("stop", task=bot2 + "/")
        res = waiting.join(30)
        w.join(30)
        y1 = (t.d.remote("js", code="return String(window.scrollY)").get("extra") or {}).get("result") or {}
        r.check("(28) the waiting command answered stopped and did not scroll", res.get("error") == "stopped" and y0.get("value") == y1.get("value"),
                {"error": res.get("error"), "scrollY": [y0.get("value"), y1.get("value")]})
    finally:
        t.d.remote("close-browser")
        t.d.remote("offscreen", on="1")


def case29(t):
    """Review E: page_text and status of a task this device does not hold claim at once (no 500 ms wait); a snapshot there still waits."""
    r = t.r
    st = t.cmd("none29", "status")
    pt = t.cmd("none29", "page_text")
    sn = t.cmd("none29", "snapshot")
    r.check("(29) status and page_text of an unheld task answered under 0.45 s; a snapshot there took 0.5 s or more",
            (st.get("_seconds") or 9) < 0.45 and (pt.get("_seconds") or 9) < 0.45 and (sn.get("_seconds") or 0) >= 0.5,
            {"status": st.get("_seconds"), "page_text": pt.get("_seconds"), "snapshot": sn.get("_seconds")})


def case30(t):
    """Review: what the person browses on a handed-over task page stays that task's: never another bot's relay_context or unknown_page."""
    r = t.r
    token2, dm2, bot2 = _second_bot(t)
    if not token2:
        r.check("(30) a second bot", False, "missing")
        return
    code = "code-%s" % t.run_id
    t.open("h", SHOP)
    hv = t.cmd("h", "hand_over", {"reason": "sign in", "message": "Please sign in (30)"})
    r.check("(30) the hand-over started", hv.get("ok"), hv.get("error"))
    t.d.remote("watch", task=t.key("h"))
    time.sleep(1.5)
    # The person browses on the handed-over page to an address with a secret in its query.
    t.d.remote("js", task=t.key("h"), code="location.href = 'http://127.0.0.1:8899/offscreen.html?secret=%s'; return 1" % code)
    time.sleep(3.0)
    ctx = t.d.remote("context", channel=dm2).get("extra") or {}
    desc = json.dumps(ctx.get("descriptorFor") or {})
    r.check("(30) the second bot's relay_context has none of it", code not in desc and "offscreen.html" not in desc, desc[:300])
    unk = t.cmd(None, "page_text", {"url": "http://127.0.0.1:8893/nope-30-%s.html" % t.run_id}, token=token2, channel=dm2)
    r.check("(30) the second bot's unknown_page lists none of it", not any(code in u or "offscreen.html?secret" in u for u in unk.get("recent") or []), unk.get("recent"))
    pt = t.cmd(None, "page_text", {"url": "http://127.0.0.1:8899/offscreen.html?secret=%s" % code}, token=token2, channel=dm2)
    r.check("(30) the second bot's page_text of that address learns nothing", code not in json.dumps({k: v for k, v in pt.items() if k != "_id"}) or pt.get("error") == "unknown_page",
            {k: pt.get(k) for k in ("error", "url", "source")})
    visits = (ctx.get("browsing") or {}).get("visits") or []
    v = next((x for x in reversed(visits) if code in (x.get("url") or "")), {})
    r.check("(30) the visit is the task's (driver bot)", v.get("driver") == "bot", {k: v.get(k) for k in ("driver", "bot", "task")})
    t.d.remote("unwatch")
    t.d.remote("done", task=t.key("h"))
    time.sleep(1.0)
