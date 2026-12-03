"""Phase 2 (person UX) modes of Tools/relay-agent-browser-smoke.py (docs/relay/AGENT-BROWSER.md §5 B2, §10), ports of
iOS tools/relay-agent-browser-smoke.py's --extras, --permissions, --eval, --durability, plus Android's --http-auth and
--keyboard. Each mode gets a Run (the bot side, the device, checks, screenshots with index.json) and returns the
failed checks. Real touches go through `adb shell input` (InputDispatcher); the debug remote only reads state and
stands in where no person exists (answering a prompt the test does not exercise).
"""
import json, os, signal, subprocess, sys, threading, time, uuid
import urllib.request

PLUGIN = "/plugins/org.relaychat.browser"


def background(fn):
    """Runs fn on a thread; join() returns its value."""
    box = {}
    thread = threading.Thread(target=lambda: box.setdefault("value", fn()), daemon=True)
    thread.start()

    class Handle:
        def alive(self):
            return thread.is_alive()

        def join(self, timeout=None):
            thread.join(timeout)
            return box.get("value") or {}
    return Handle()


def visible_text(observation):
    for line in (observation or "").splitlines():
        if line.startswith("VISIBLE TEXT:"):
            return line
    return ""


class Run:
    def __init__(self, a, smoke, device, base, token):
        self.a, self.smoke, self.d, self.base, self.token = a, smoke, device, base, token
        self.log, self.index, self.checks = [], [], []
        self.bot = None

    # The bot side.
    def step(self, action, args=None, timeout=90, cid=None, quiet=False):
        res = self.smoke.command(self.base, self.token, self.a.user, self.a.channel, action, args, timeout, cid)
        image = res.pop("image_base64", None)
        if image:
            import base64
            name = "img-%02d-%s.jpg" % (len(self.log) + 1, action)
            open(os.path.join(self.a.shots, name), "wb").write(base64.b64decode(image))
            res["image_saved"] = name
        self.log.append({"action": action, "args": args, "result": res})
        if not quiet:
            print(f"\n=== {action} {json.dumps(args or {})[:160]} -> ok={res.get('ok')} {res.get('error') or ''} ({res.get('_seconds')}s)")
            out = res.get("outcome") or res.get("detail") or ""
            print("   ", (out if isinstance(out, str) else json.dumps(out))[:400])
        return res

    def http(self, method, path, body=None, timeout=30):
        return self.smoke.http(self.base, self.token, method, path, body, timeout)

    def handover(self, hid, wait=0):
        return self.http("GET", PLUGIN + f"/v2/handovers/{hid}?wait={wait}", timeout=wait + 10)

    def posts_since(self, since_ms):
        status, posts = self.http("GET", f"/api/v4/channels/{self.a.channel}/posts?since={since_ms}")
        items = sorted((p for p in (posts.get("posts") or {}).values() if p.get("create_at", 0) >= since_ms), key=lambda p: p["create_at"])
        return [p["message"] for p in items]

    def bot_id(self):
        if self.bot is None:
            status, me = self.http("GET", "/api/v4/users/me")
            self.bot = me.get("id")
        return self.bot

    # Checks and screenshots.
    def check(self, label, ok, detail=""):
        self.checks.append({"check": label, "ok": bool(ok), "detail": detail if isinstance(detail, (str, int, float, bool, type(None))) else json.dumps(detail)[:400]})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + str(detail)[:300] if detail not in ("", None) else ""))
        return bool(ok)

    def shot(self, name, caption, step, settle=0.6):
        time.sleep(settle)
        self.d.screenshot(os.path.join(self.a.shots, name))
        self.index.append({"file": name, "caption": caption, "step": step})

    def wait_state(self, predicate, seconds=20.0, op="state"):
        end = time.time() + seconds
        state = {}
        while time.time() < end:
            state = self.d.remote(op, wait=10).get("extra") or {}
            if predicate(state):
                return state
            time.sleep(0.4)
        return state

    def finish(self, name):
        json.dump(self.log, open(os.path.join(self.a.shots, name + "-log.json"), "w"), indent=1, ensure_ascii=False)
        json.dump(self.checks, open(os.path.join(self.a.shots, name + "-checks.json"), "w"), indent=1, ensure_ascii=False)
        self.smoke.merge_index(self.a.shots, self.index)
        failed = [c for c in self.checks if not c["ok"]]
        print(f"\n{name}: {len(self.checks) - len(failed)}/{len(self.checks)} checks passed")
        for c in failed:
            print("  FAILED:", c["check"], c["detail"])
        return failed

    # The person.
    def answer_consent(self, answer, seconds=30, shot=None, caption=None):
        """Waits for the permission sheet and answers it with the debug remote (allow, allow-always, deny)."""
        state = self.wait_state(lambda st: st.get("consentVisible"), seconds)
        if not state.get("consentVisible"):
            return None
        if shot:
            self.shot(shot, caption or ("The permission sheet: " + state.get("consentPrompt", "")), "consent", settle=0.8)
        self.d.remote(answer)
        return state

    def open_page(self, url=None, answer="allow", timeout=90, shot=None, caption=None):
        """`open`; with `answer` the sheet is answered if it shows (None: it must not show). (prompted, result)."""
        url = url or self.a.page
        pending = background(lambda: self.step("open", {"url": url}, timeout=timeout))
        prompted = False
        end = time.time() + 30
        while time.time() < end and pending.alive():
            st = self.d.state()
            if st.get("consentVisible"):
                prompted = True
                if shot:
                    self.shot(shot, caption or ("The permission sheet: " + st.get("consentPrompt", "")), "consent", settle=0.8)
                self.d.remote(answer or "deny")
                break
            time.sleep(0.4)
        return prompted, pending.join(timeout + 30)

    def ensure_not_always_allowed(self):
        """Stop and Forget for this bot when it is saved (it must drive for Stop to reach it)."""
        st = self.d.state()
        if self.bot_id() in st.get("alwaysAllowedBots", []):
            self.open_page(answer="allow")
            self.d.remote("forget")
            time.sleep(0.5)
            st = self.d.state()
        return self.bot_id() not in st.get("alwaysAllowedBots", [])

    def renderer_pids(self):
        """The app's WebView renderer processes (bound to it as isolated SandboxedProcessService processes)."""
        out = self.d.adb("shell", "dumpsys activity services " + self.smoke.PACKAGE)
        pids = set()
        for line in out.splitlines():
            if "sandboxed_process" in line and "ProcessRecord{" in line:
                part = line.split("ProcessRecord{", 1)[1].split()
                if len(part) >= 2 and ":" in part[1]:
                    pid = part[1].split(":", 1)[0]
                    if pid.isdigit():
                        pids.add(pid)
        return sorted(pids)


# MARK: --extras

def extras(r):
    a, d = r.a, r.d
    prompted, res = r.open_page(answer="allow")
    if not r.check("open the shop", res.get("ok"), res.get("outcome")):
        return r.finish("extras")
    # 1. Rich text editors (the strict one refuses untrusted input: execCommand).
    editors = {"quill": ("Write your review", "Five stars. The mug keeps tea hot.", "Review: "),
               "notes": (">Notes<", "Gift for a friend", "Notes: "),
               "strict": ("Strict editor", "Strict editors need execCommand", "Strict: ")}
    for name, (needle, text, mirror) in editors.items():
        index = r.smoke.find(r.step("snapshot", {"full": True}).get("observation"), needle)
        res = r.step("type", {"index": index, "text": text})
        r.check(f"type into the {name} editor [{index}]", res.get("ok"), res.get("outcome"))
        if name == "strict":
            r.check("the strict editor took the text through the editing commands", "editing commands" in (res.get("outcome") or ""), res.get("outcome"))
    page = r.step("extract").get("outcome") or ""
    for name, (needle, text, mirror) in editors.items():
        r.check(f"the page shows {mirror}{text}", (mirror + text) in page)
    full = r.step("snapshot", {"full": True}).get("observation") or ""
    r.check("the observation shows the editors' text as their values",
            'value="Five stars. The mug keeps tea hot."' in full and 'value="Gift for a friend"' in full)
    r.shot("extras-01-editors.png", "--extras: the three editors (Quill, a contenteditable, the strict editor that refuses untrusted input) typed by the agent", "type")
    # 2. A menu that opens only on hover.
    menu = r.smoke.find(full, "Categories")
    res = r.step("hover", {"index": menu})
    teapots = r.smoke.find(res.get("observation"), "Teapots")
    r.check("hover opened the Categories menu (Teapots listed)", res.get("ok") and teapots is not None, res.get("outcome"))
    r.shot("extras-02-hover-menu.png", "--extras: hover on Categories opened the hover-only menu (Teapots listed)", "hover")
    if teapots is not None:
        res = r.step("click", {"index": teapots})
        # The line under the menu can be outside the click's visible text (offscreen, 2/2 runs: the URL changed, the
        # visible text ended at the menu): then read it on the page itself.
        picked = "Picked: Teapots" in (res.get("observation") or "") or r.d.js("return document.getElementById('menu-picked').textContent", which="agent") == "Picked: Teapots"
        r.check("clicking Teapots picked it", picked and "#picked-teapots" in (res.get("url") or ""), res.get("url"))
    # 3. The Featured carousel, sideways.
    full = r.step("snapshot", {"full": True}).get("observation")
    first = r.smoke.find(full, "View Blue mug")
    res = r.step("scroll_to", {"index": first})
    r.check("Card 6 is off screen before scrolling", "Copper kettle" not in visible_text(res.get("observation")))
    r.check("the observation names the sideways carousel", "SIDEWAYS:" in (res.get("observation") or ""))
    seen, kettle = False, None
    for _ in range(5):
        res = r.step("scroll", {"direction": "right"})
        seen = seen or "Card 6: Copper kettle" in visible_text(res.get("observation"))
        kettle = r.smoke.find(res.get("observation"), "View Copper kettle")
        if kettle is not None:
            break
    r.check("scroll right brought Card 6 (Copper kettle) on screen", seen and kettle is not None)
    if kettle is not None:
        res = r.step("click", {"index": kettle})
        r.check("the revealed card's button works", "Viewed: Copper kettle" in (res.get("observation") or ""))
        r.shot("extras-03-carousel.png", "--extras: the Featured carousel scrolled sideways to Card 6, its button tapped", "scroll")
        res = r.step("scroll", {"direction": "left", "index": r.smoke.find(res.get("observation"), "View Copper kettle")})
        r.check("scroll left with an index moved the carousel", res.get("ok") and "Featured products" in (res.get("outcome") or ""), res.get("outcome"))

    # 4. The cover and its hint, then Take over during a wait.
    running = background(lambda: r.step("wait", {"seconds": 15}, timeout=60))
    # Both views: the session's (coverVisible, session thread) and the UI's (coverUp, main thread), read at
    # different moments of one state call; waiting for the UI's alone failed 2/2 with coverVisible false.
    st = r.wait_state(lambda s: s.get("coverUp") and s.get("coverVisible") and s.get("runningAction") == "wait", 10)
    r.check("the cover is up while a command runs", st.get("coverVisible") and st.get("coverUp"), {k: st.get(k) for k in ("coverVisible", "coverUp")})
    r.check("the bar offers Take over and Stop while the agent drives", "[Take over]" in st.get("barView", "") and "[Stop" in st.get("barView", ""), st.get("barView"))
    if getattr(a, "offscreen", False):
        # Offscreen: the person watches the staged page to tap it (AGENT-OFFSCREEN §10.2).
        r.check("offscreen: watch while the command runs", d.remote("watch").get("ok"))
        time.sleep(1.5)
        st = d.state()
    r.shot("extras-04-driving-bar.png", "The agent bar while a command runs: \"" + st.get("barView", "") + "\"", "wait")
    rect = d.remote("screen-rect").get("extra") or {}
    cx, cy = rect.get("x", 0) + rect.get("width", 0) // 2, rect.get("y", 0) + rect.get("height", 0) // 3
    before = d.js("return location.href + ' ' + document.querySelectorAll('[data-relay-hover]').length")
    d.tap(cx, cy)
    time.sleep(0.5)
    st = d.state()
    r.shot("extras-05-cover-hint.png", "A real tap (adb input tap) on the covered page during a command: the hint above the bar", "cover", settle=0.1)
    r.check("a real tap on the covered page shows the hint", "is working — tap Take over to help" in st.get("barView", ""), st.get("barView"))
    r.check("the cover swallowed the tap (counted) and the wait still runs", st.get("coverTouches", 0) >= 1 and running.alive(), st.get("coverTouches"))
    time.sleep(2.6)
    st = d.state()
    r.check("the hint goes after 2.5 s", "hint:" not in st.get("barView", ""), st.get("barView"))
    rects = st.get("barRects") or {}
    if rects.get("take-over"):
        d.tap_rect(rects["take-over"])
    else:
        d.remote("takeover")
    st = r.wait_state(lambda s: s.get("takenOver"), 5)
    r.check("Take over (a real tap): the bar says You have the page", st.get("takenOver") and "You have the page" in st.get("barView", ""), st.get("barView"))
    r.check("Take over removes the cover", not st.get("coverVisible") and not st.get("coverUp"))
    res = running.join(30)
    r.check("the running wait ended early and says the person took the page over",
            "the person took the page over" in (res.get("outcome") or "") and res.get("taken_over") is True, res.get("outcome"))
    r.check("its result names the take-over record (pc-<36>-<8>)", str(res.get("handover_id", "")).startswith("pc-takeover-") and len(res.get("handover_id", "")) == 48 and res.get("handover_kind") == "take_over", res.get("handover_id"))
    res = r.step("snapshot", {}, timeout=60)
    r.check("a command while the person has the page is refused at once (person_in_control)",
            res.get("error") == "person_in_control" and res["_seconds"] < 5 and res.get("handover_kind") == "take_over", (res.get("error"), res["_seconds"]))
    hid = res.get("handover_id") or "missing"
    status, view = r.handover(hid)
    r.check("the refusal's take-over record is active on the plugin", status == 202 and view.get("state") == "active", (status, view.get("state")))
    st = d.state()
    r.check("the bar counts the refused command", "it asked 1 time" in st.get("barView", ""), st.get("barView"))
    r.shot("extras-06-you-have-the-page.png", "Take over: \"" + st.get("barView", "") + "\"", "take over")
    rects = st.get("barRects") or {}
    if rects.get("give-back"):
        d.tap_rect(rects["give-back"])
    else:
        d.remote("giveback")
    status, view = r.handover(hid, 10)
    r.check("Give back (a real tap) ends the take-over (done)", status == 200 and view.get("state") == "done", (status, view.get("state")))
    res = r.step("snapshot", {})
    r.check("the next command after Give back carries the note and a fresh page",
            (res.get("outcome") or "").startswith("The person took the page for") and res.get("observation") and res.get("person_had_page_s") is not None, (res.get("outcome") or "")[:120])
    # 5. Give back after a Take over without refused commands tells the bot nothing.
    since = int(time.time() * 1000)
    st = d.state()
    rects = st.get("barRects") or {}
    if rects.get("take-over"):
        d.tap_rect(rects["take-over"])
    else:
        d.remote("takeover")
    st = r.wait_state(lambda s: s.get("takenOver"), 5)
    r.check("Take over again", st.get("takenOver"))
    rects = st.get("barRects") or {}
    if rects.get("give-back"):
        d.tap_rect(rects["give-back"])
    else:
        d.remote("giveback")
    time.sleep(2.5)
    r.check("Give back without refused commands posts nothing", not r.posts_since(since), r.posts_since(since))
    res = r.step("status")
    r.check("the next command after Give back carries the note", (res.get("outcome") or "").startswith("The person took the page for"), (res.get("outcome") or "")[:100])
    if not a.keep_open:
        r.step("close")
    return r.finish("extras")


# MARK: --permissions

def permissions(r):
    a, d = r.a, r.d
    bot = r.bot_id()

    def saved():
        return d.state().get("alwaysAllowedBots", [])

    if bot in saved():
        r.open_page(answer="allow")
        d.remote("forget")
        time.sleep(0.5)
    r.check("start: the bot is not always allowed", bot not in saved())
    # 1. Always Allow with a real touch and hold on Allow, then a tap on the menu item.
    pending = background(lambda: r.step("open", {"url": a.page}, timeout=60))
    st = r.wait_state(lambda s: s.get("consentVisible") and (s.get("sheetRects") or {}).get("allow"), 30)
    r.check("1. the first open asks", st.get("consentVisible"), st.get("consentPrompt"))
    r.shot("perm-01-consent.png", "The permission sheet (exact iOS text, with the touch-and-hold hint): " + st.get("consentPrompt", ""), "consent", settle=0.8)
    used_real = False
    menu = {}
    for attempt in range(2):
        # The rect read after the sheet's slide-in animation (a rect read while it slides is lower than the button).
        allow = (d.ui().get("sheetRects") or {}).get("allow")
        if not allow:
            break
        d.long_press(allow["cx"], allow["cy"], 800)
        st2 = r.wait_state(lambda s: (s.get("holdMenu") or {}).get("rect"), 4, op="ui")
        menu = st2.get("holdMenu") or {}
        if menu.get("rect"):
            break
    if menu or allow:
        r.check("   a real touch and hold on Allow opens \"Always Allow <bot>\"", (menu.get("title") or "").startswith("Always Allow "), menu.get("title"))
        r.shot("perm-02-always-allow-menu.png", "Touch and hold on Allow (adb input swipe x y x y 800): the menu \"" + str(menu.get("title")) + "\"", "consent", settle=0.3)
        if menu.get("rect"):
            d.tap_rect(menu["rect"])
            used_real = True
    if not used_real:
        d.remote("allow-always")
    res = pending.join(60)
    r.check("   Always Allow lets it run", res.get("ok"), res.get("outcome"))
    r.check("   the bot is saved in the account's kv", bot in saved())
    r.step("close")
    prompted, res = r.open_page(answer=None)
    r.check("2. after close, open runs without a prompt", not prompted and res.get("ok"), res.get("outcome"))
    # Fully trusted: its eval runs without the sheet on every site the server allows.
    for url in (a.page, a.page.replace("127.0.0.1", "localhost")):
        host = url.split("/")[2]
        r.step("navigate", {"url": url}, timeout=60)
        res = r.step("eval", {"purpose": "Read the title as a trusted bot", "code": "return document.title;"}, timeout=30)
        st = d.state()
        r.check(f"   an always-allowed bot's eval runs without a sheet on {host}",
                res.get("ok") and res.get("approval") == "trusted" and not st.get("evalPromptVisible"), (res.get("approval"), res.get("error")))
        r.check(f"   the bar says it may run its own code ({host})", "Always allowed to run code on " + host in st.get("barView", ""), st.get("barView"))
        r.shot("perm-03-trusted-bar-%s.png" % host.split(":")[0].replace(".", "-"), "A trusted bot's eval ran without a sheet; the bar: \"" + st.get("barView", "") + "\"", "eval")
    r.step("navigate", {"url": a.page}, timeout=60)
    # 3. App relaunch.
    d.relaunch(settle=8)
    r.check("   the saved permission survived the app relaunch", bot in saved())
    prompted, res = r.open_page(answer=None)
    r.check("3. after an app relaunch, open runs without a prompt", not prompted and res.get("ok"), res.get("outcome"))
    # 4. Stop (a real tap): the next command asks again; Allow keeps the saved permission.
    if getattr(a, "offscreen", False):
        # Offscreen: the bar is on the page; the person watches it to reach Stop (the pill's menu has Stop too).
        r.check("   offscreen: watch the agent's page (its bar)", d.remote("watch").get("ok"))
        time.sleep(1.2)
    st = d.state()
    stop = (st.get("barRects") or {}).get("stop")
    r.check("   the bar offers Stop (hold: Forget) for an always-allowed bot", "[Stop (hold: Forget)]" in st.get("barView", ""), st.get("barView"))
    if stop:
        d.tap_rect(stop)
    else:
        d.remote("stop")
    st = r.wait_state(lambda s: bot in s.get("askNextTime", []), 5)
    r.check("   Stop (a real tap) marks the bot ask-next-time", bot in st.get("askNextTime", []))
    prompted, res = r.open_page(answer="allow")
    st = d.state()
    r.check("4. after Stop, the next command asks again", prompted and res.get("ok"), res.get("outcome"))
    r.check("   Allow keeps the saved permission and ends ask-next-time", bot in st.get("alwaysAllowedBots", []) and bot not in st.get("askNextTime", []))
    # 5. Stop and Forget Permission: a real touch and hold on Stop.
    if getattr(a, "offscreen", False):
        r.check("   offscreen: watch the agent's page again", d.remote("watch").get("ok"))
        time.sleep(1.2)
        st = d.state()
    stop = (st.get("barRects") or {}).get("stop")
    used_real = False
    if stop:
        d.long_press(stop["cx"], stop["cy"], 800)
        st2 = r.wait_state(lambda s: (s.get("holdMenu") or {}).get("rect"), 5, op="ui")
        menu = st2.get("holdMenu") or {}
        r.check("   a real touch and hold on Stop opens \"Stop and Forget Permission\"", menu.get("title") == "Stop and Forget Permission", menu.get("title"))
        r.shot("perm-04-stop-menu.png", "Touch and hold on Stop: \"Stop and Forget Permission\"", "stop", settle=0.3)
        if menu.get("rect"):
            d.tap_rect(menu["rect"])
            used_real = True
    if not used_real:
        d.remote("forget")
    time.sleep(1.0)
    r.check("5. Stop and Forget empties the saved list", saved() == [], saved())
    prompted, res = r.open_page(answer="allow")
    r.check("   then the next command asks again", prompted and res.get("ok"))
    if not a.keep_open:
        r.step("close")
    return r.finish("permissions")


# MARK: --eval

class EvalAnswerer:
    """Answers code sheets in order with real taps on their buttons (deny, once, site); screenshots the first."""

    def __init__(self, r):
        self.r = r
        self.answers = []
        self.seen = []
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def run(self):
        while not self.stop.is_set():
            st = self.r.d.state()
            if st.get("evalPromptVisible") and not (st.get("sheetRects") or {}) and self.answers:
                # Offscreen since O2 (AGENT-OFFSCREEN.md): the code card first; Review… (a real tap, once armed) opens the sheet.
                pv = (self.r.d.remote("presence").get("extra") or {}).get("presenceViews") or {}
                card = pv.get("card") or {}
                review = (card.get("rects") or {}).get("review")
                if card.get("kind") == "code" and card.get("armed") and review:
                    self.r.d.tap_rect(review)
                    time.sleep(1.5)
                    continue
            if st.get("evalPromptVisible") and (st.get("sheetRects") or {}) and self.answers:
                entry = self.answers.pop(0)
                answer, shot = entry[0], entry[1]
                self.seen.append(st.get("evalPrompt", ""))
                time.sleep(entry[2] if len(entry) > 2 else 0.6)
                st = self.r.d.state()
                if shot:
                    self.r.shot(shot[0], shot[1] + " — " + st.get("evalPrompt", ""), "eval", settle=0.2)
                rect = (st.get("sheetRects") or {}).get(answer)
                if rect:
                    self.r.d.tap_rect(rect)
                else:
                    self.r.d.remote("eval-" + answer)
                time.sleep(1.0)
            time.sleep(0.3)

    def close(self):
        self.stop.set()
        self.thread.join(10)


def eval_mode(r):
    a, d = r.a, r.d
    started_ms = int(time.time() * 1000)
    other = a.page.replace("127.0.0.1", "localhost")
    r.check("the bot is not always allowed (the sheet must ask)", r.ensure_not_always_allowed())
    answerer = EvalAnswerer(r)

    def show(label, res):
        keep = {k: res.get(k) for k in ("ok", "error", "approval", "origin", "lines", "world", "world_requested", "note", "type", "value",
                                         "console", "duration_ms", "truncated", "value_bytes", "timed_out", "_seconds") if k in res}
        print(f"--- {label}\n" + json.dumps(keep, indent=1, ensure_ascii=False)[:1200])
        return res

    prompted, res = r.open_page(answer="allow")
    if not r.check("open the shop", res.get("ok")):
        answerer.close()
        return r.finish("eval")
    results = {}
    answerer.answers.append(("once", ("eval-01-code-sheet.png", "The code sheet (bot, site, purpose, the code, the warning), answered Run Once by a real tap")))
    results["1"] = show("1 allowed (Run Once)", r.step("eval", {
        "purpose": "Read the page title and count the products, to check the page loaded",
        "code": "console.log('agent eval running on', location.host);\n"
                "console.log('items in the DOM:', document.querySelectorAll('.item').length);\n"
                "console.warn('page world sees relayTestShop:', typeof window.relayTestShop);\n"
                "return document.title;"}, timeout=120))
    answerer.answers.append(("deny", None))
    results["2"] = show("2 denied (Don't Allow)", r.step("eval", {"purpose": "Read the e-mail field", "code": "return document.getElementById('email').value;"}, timeout=120))
    # The origin re-check (before any site grant): the page moves to another origin while the sheet is up; nothing
    # runs, the device looks again and asks again for the new origin.
    moving = a.page + "?redirect=" + urllib.request.quote(other + "?moved=1") + "&after=2500"
    r.step("navigate", {"url": moving}, timeout=60)
    answerer.answers.append(("once", None, 3.5))
    answerer.answers.append(("once", ("eval-04-origin-recheck-sheet.png", "The origin re-check: the page moved to localhost:8893 after the first answer; the device asks again for the new site")))
    results["moved"] = show("origin re-check", r.step("eval", {"purpose": "Read the address after the page moved", "code": "return location.href;"}, timeout=120))
    r.step("navigate", {"url": a.page}, timeout=60)
    answerer.answers.append(("site", ("eval-02-site-grant-sheet.png", "The code sheet before \"Allow on This Site Until I Close the Browser\"")))
    results["3"] = show("3 page world (Allow on This Site)", r.step("eval", {
        "purpose": "Read the shop's own JavaScript state (window.relayTestShop)", "world": "page",
        "code": "const shop = window.relayTestShop;\nconsole.log('catalog size', shop.items.length);\nreturn shop;"}, timeout=120))
    st = d.state()
    r.check("the bar says the bot can run its own code here without asking", "Can run its own code on 127.0.0.1:8893 without asking" in st.get("barView", ""), st.get("barView"))
    r.shot("eval-03-site-grant-bar.png", "After Allow on This Site: \"" + st.get("barView", "") + "\"", "eval")
    results["3b"] = show("3b same origin under the site grant (no sheet)", r.step("eval", {"purpose": "Count the products again", "code": "return window.relayTestShop.items.length;", "world": "page"}, timeout=60))
    # Timeout, a throw, a big value (under the site grant: no sheets).
    results["t"] = show("timeout", r.step("eval", {"purpose": "Wait for nothing", "code": "await new Promise(() => {});", "timeout_ms": 1500}, timeout=60))
    results["x"] = show("throw", r.step("eval", {"purpose": "Throw", "code": "throw new Error('boom from the bot');"}, timeout=60))
    results["big"] = show("big value", r.step("eval", {"purpose": "A long string", "code": "return 'x'.repeat(70000);"}, timeout=60))
    results["dom"] = show("a DOM node", r.step("eval", {"purpose": "The heading", "code": "return document.querySelector('h1');"}, timeout=60))
    r.step("navigate", {"url": other}, timeout=60)
    if a.all_sites:
        answerer.answers.append(("once", None))
        results["4"] = show("4 every site (*): localhost:8893 asks (Run Once)", r.step("eval", {"purpose": "Read the page title", "code": "return document.title;"}, timeout=120))
    else:
        results["4"] = show("4 refused (localhost:8893 is not allowlisted)", r.step("eval", {"purpose": "Read the page title", "code": "return document.title;"}, timeout=60))
    # Android: a strict-CSP page (script-src 'self', no unsafe-eval): the code is inlined, never new Function.
    csp = "http://127.0.0.1:8895/csp.html"
    r.step("navigate", {"url": csp}, timeout=60)
    answerer.answers.append(("once", None))
    results["csp"] = show("csp", r.step("eval", {"purpose": "Read a strict-CSP page", "code": "const t = document.title;\nreturn {title: t, eval: (() => { try { return eval('1'); } catch (e) { return 'eval blocked: ' + e.name; } })()};"}, timeout=120))
    # A stuck page: page_frozen at about timeout + 3 s (+ the 1 s probe), then a new open works.
    r.step("navigate", {"url": a.page}, timeout=60)
    answerer.answers.append(("once", None))
    t0 = time.time()
    results["frozen"] = show("frozen", r.step("eval", {"purpose": "Spin", "code": "while (true) {}", "timeout_ms": 2000}, timeout=120))
    prompted, after = r.open_page(answer="allow")
    snap = r.step("snapshot")
    answerer.close()
    if not a.keep_open:
        r.step("close")
    time.sleep(2.0)
    notes = [m for m in r.posts_since(started_ms) if "JavaScript" in m]
    print("\n--- the plugin's notes in the channel")
    for m in notes:
        print("  ", m)
    expect = {"1": (True, "once"), "2": (False, "denied"), "3": (True, "site"), "3b": (True, "site"),
              "4": (True, "once") if a.all_sites else (False, "refused")}
    for k, (ok, approval) in expect.items():
        r.check(f"case {k}: ok={ok}, approval={approval}", bool(results[k].get("ok")) == ok and results[k].get("approval") == approval,
                (results[k].get("ok"), results[k].get("approval"), results[k].get("error")))
    r1 = results["1"]
    r.check("case 1: value, console lines, duration", r1.get("value") == "Relay Agent Test Shop" and len(r1.get("console") or []) == 3 and r1.get("duration_ms") is not None, (r1.get("value"), r1.get("console")))
    r.check("case 1: world honesty (world page, world_requested isolated, a note)", r1.get("world") == "page" and r1.get("world_requested") == "isolated" and "no isolated world" in (r1.get("note") or ""), (r1.get("world"), r1.get("world_requested"), r1.get("note")))
    r.check("case 3: the shop's own object in the page world", (results["3"].get("value") or {}).get("name") == "Relay Agent Test Shop")
    r.check("case 3b: the site grant ran it without a sheet", results["3b"].get("value") == len((results["3"].get("value") or {}).get("items") or []) and results["3b"].get("approval") == "site", results["3b"].get("value"))
    rt = results["t"]
    r.check("timeout: ok false, error {message, stack, timed_out}", rt.get("ok") is False and rt.get("timed_out") is True and isinstance(rt.get("error"), dict) and "timed out" in rt["error"].get("message", ""), rt.get("error"))
    rx = results["x"]
    r.check("throw: error {message, stack}", isinstance(rx.get("error"), dict) and rx["error"].get("message") == "boom from the bot" and "boom" in rx["error"].get("stack", ""), rx.get("error"))
    rb = results["big"]
    r.check("big value: truncated to 64 KB as a string, value_bytes", rb.get("truncated") is True and len(rb.get("value") or "") == 65536 and rb.get("value_bytes") == 70002, (rb.get("truncated"), rb.get("value_bytes")))
    rd = results["dom"]
    r.check("a DOM node: its outerHTML, stringified, type HTMLHeadingElement", rd.get("stringified") is True and rd.get("type") == "HTMLHeadingElement" and str(rd.get("value", "")).startswith("<h1"), (rd.get("type"), str(rd.get("value"))[:60]))
    if not a.all_sites:
        r.check("case 4: site_not_allowed", results["4"].get("error") == "site_not_allowed")
    rc = results["csp"]
    r.check("strict-CSP page: the code ran (inlined, no new Function); the page's own eval stays blocked",
            rc.get("ok") and (rc.get("value") or {}).get("title") and "blocked" in str((rc.get("value") or {}).get("eval")), rc.get("value"))
    rm = results["moved"]
    r.check("origin re-check: the device asked again for the new origin and ran there", rm.get("ok") and rm.get("origin") == "http://localhost:8893" and "moved=1" in str(rm.get("value")), (rm.get("origin"), rm.get("value")))
    r.check("origin re-check: two sheets (127.0.0.1, then localhost)", len(answerer.seen) >= 3 and "127.0.0.1:8893" in answerer.seen[2] and "localhost:8893" in answerer.seen[3] if len(answerer.seen) > 3 else False, [x[:80] for x in answerer.seen[:5]])
    rf = results["frozen"]
    r.check("a stuck page: page_frozen at about timeout + 3 s, timed_out", rf.get("error") == "page_frozen" and rf.get("timed_out") is True and rf["_seconds"] < 15, (rf.get("error"), rf.get("_seconds")))
    r.check("after page_frozen a new open and snapshot work", after.get("ok") and snap.get("ok"), (after.get("error"), snap.get("error")))
    r.check("the plugin posted a note per eval with an approval", len(notes) >= 6, len(notes))
    return r.finish("eval")


# MARK: --renderer (O4: the shared renderer's recovery ladder and the person's stopped pages)

def renderer(r):
    """The shared-renderer risk (docs/relay/AGENT-OFFSCREEN.md "Offscreen as built"). A: the bot's page alone on the
    renderer freezes (`while (true) {}`): the ladder closes it and the probe answers (Chromium ended the renderer with
    its last page), no terminate. B: the person has a browser shown and one minimized when the bot's page freezes: the
    probe gets no answer, the renderer is terminated as the last rung, and both of the person's pages show "This page
    stopped" with Reload; real taps on Reload load them again (a new load, the same address). Needs the code card
    answered (Review…, then Run Once by real taps)."""
    a, d = r.a, r.d
    person_url = "http://127.0.0.1:8899/offscreen.html?person=renderer"

    def rec():
        return d.state().get("rendererRecovery") or {}

    def stopped():
        return (d.state().get("pageStopped") or {}).get("pages") or []

    def freeze(label):
        answerer.answers.append(("once", None))
        t0 = time.time()
        res = r.step("eval", {"purpose": "Spin (renderer test)", "code": "while (true) {}", "timeout_ms": 2000}, timeout=120)
        return res, time.time() - t0

    r.check("the bot is not always allowed (the code card must ask)", r.ensure_not_always_allowed())
    answerer = EvalAnswerer(r)
    # Nothing of the person's open: the bot's page is the renderer's only page.
    for _ in range(4):
        st = d.state()
        if not st.get("browsersShown") and not st.get("browsersMinimized"):
            break
        if st.get("browsersMinimized") and not st.get("browsersShown"):
            d.remote("maximize")
            time.sleep(1.5)
        d.remote("close-browser")
        time.sleep(1.5)
    prompted, res = r.open_page(answer="allow")
    r.check("A: open the shop (staged)", res.get("ok") and d.state().get("placement") == "staged", res.get("error"))
    res, took = freeze("A")
    rr = rec()
    print("--- A ladder:", json.dumps(rr, indent=1)[:1500])
    r.check("A: page_frozen", res.get("error") == "page_frozen", (res.get("error"), round(took, 1)))
    r.check("A: the bot's page was the only one: closed, the probe answered, no terminate",
            rr.get("closed") and rr.get("probeAnswered") and not rr.get("terminated") and rr.get("outcome") == "freed_without_terminate",
            (rr.get("outcome"), rr.get("steps")))
    r.check("A: page_frozen within 15 s (2 s budget + probe + ladder)", took < 15, round(took, 1))
    # B: the person's own pages share the renderer.
    d.remote("browse", url=person_url + "&n=min")
    time.sleep(4)
    min_before = d.js("return probeViewport()", which="top")
    d.remote("minimize")
    time.sleep(1.5)
    d.remote("browse", url=person_url + "&n=shown")
    time.sleep(4)
    shown_before = d.js("return probeViewport()", which="top")
    st = d.state()
    r.check("B: the person has one browser shown and one minimized",
            st.get("browsersShown", 0) >= 1 and st.get("browsersMinimized", 0) >= 1 and isinstance(min_before, dict) and isinstance(shown_before, dict),
            (st.get("browsersShown"), st.get("browsersMinimized")))
    prompted, res = r.open_page(answer="allow")
    r.check("B: the bot opens the shop on the stage (the person's browser stays on top)", res.get("ok") and d.state().get("placement") == "staged", res.get("error"))
    gone0 = d.state().get("renderGone", 0)
    res, took = freeze("B")
    time.sleep(2.0)
    rr = rec()
    st = d.state()
    print("--- B ladder:", json.dumps(rr, indent=1)[:1500])
    print("--- B stopped:", json.dumps(st.get("pageStopped"), indent=1)[:1500])
    r.check("B: page_frozen", res.get("error") == "page_frozen", (res.get("error"), round(took, 1)))
    r.check("B: the ladder: stop, close, probe without an answer, then terminate (last rung)",
            rr.get("closed") and not rr.get("probeAnswered") and rr.get("terminated") and rr.get("outcome") == "terminated",
            (rr.get("outcome"), rr.get("steps")))
    r.check("B: page_frozen within 15 s", took < 15, round(took, 1))
    pages = stopped()
    on = [p for p in pages if p.get("onScreen")]
    off = [p for p in pages if not p.get("onScreen")]
    r.check("B: the person's shown page shows \"This page stopped\" with Reload (not closed, not blank)",
            len(on) == 1 and "n=shown" in on[0].get("url", "") and on[0].get("reloadRect") and st.get("browsersShown", 0) >= 1,
            (pages, st.get("browsersShown")))
    r.check("B: the person's minimized page is kept (in the tab strip) and stopped too", len(off) == 1 and "n=min" in off[0].get("url", "") and st.get("browsersMinimized", 0) >= 1,
            (pages, st.get("browsersMinimized")))
    r.check("B: no \"Chrome crashed\" alert, Relay's process alive", d.remote("state").get("ok") and st.get("renderGone", 0) > gone0, st.get("lastRenderGone"))
    r.shot("renderer-01-stopped-shown.png", "--renderer B: the person's shown page after the last-resort terminate: \"This page stopped\" with Reload", "stopped")
    if on and on[0].get("reloadRect"):
        d.tap_rect(on[0]["reloadRect"])
        time.sleep(4)
    after = d.js("return probeViewport()", which="top")
    r.check("B: Reload (a real tap) loads the shown page again: same address, a new load",
            isinstance(after, dict) and after.get("loadId") != shown_before.get("loadId") and "n=shown" in str(d.js("return location.href", which="top")),
            (after, shown_before))
    r.shot("renderer-02-reloaded-shown.png", "--renderer B: after Reload the person's page is back", "reload")
    d.remote("close-browser")
    time.sleep(1.5)
    d.remote("maximize")
    time.sleep(2.0)
    pages = stopped()
    on = [p for p in pages if p.get("onScreen")]
    r.check("B: the minimized page, opened again, shows \"This page stopped\" with Reload", len(on) == 1 and "n=min" in on[0].get("url", "") and on[0].get("reloadRect"), pages)
    r.shot("renderer-03-stopped-minimized.png", "--renderer B: the person's minimized page, opened from the tab strip after the terminate", "stopped")
    if on and on[0].get("reloadRect"):
        d.tap_rect(on[0]["reloadRect"])
        time.sleep(4)
    after = d.js("return probeViewport()", which="top")
    r.check("B: Reload (a real tap) loads the minimized page again", isinstance(after, dict) and after.get("loadId") != min_before.get("loadId") and not stopped(),
            (after, min_before, stopped()))
    d.remote("close-browser")
    time.sleep(1.5)
    answerer.close()
    prompted, res = r.open_page(answer="allow")
    snap = r.step("snapshot")
    r.check("after the terminate the bot's next open and snapshot work", res.get("ok") and snap.get("ok"), (res.get("error"), snap.get("error")))
    if not a.keep_open:
        r.step("close")
    return r.finish("renderer")


# MARK: --durability

def durability(r):
    a, d = r.a, r.d
    smoke = r.smoke

    def open_with_answer(answer, shot_name=None, check_text=False):
        pending = background(lambda: r.step("open", {"url": a.page}, timeout=90))
        st = r.wait_state(lambda s: s.get("consentVisible"), 30)
        if st.get("consentVisible"):
            if shot_name:
                r.shot(shot_name, "The permission sheet after Stop: " + st.get("consentPrompt", ""), "consent", settle=0.8)
            if check_text:
                prompt = st.get("consentPrompt", "")
                if getattr(a, "offscreen", False):
                    # Offscreen (O2): a card; the old sheet's text is behind its "More".
                    card = ((d.remote("presence").get("extra") or {}).get("presenceViews") or {}).get("card") or {}
                    prompt = prompt + " | " + (card.get("more") or "")
                r.check("1. the consent text says page reads leave out password fields", "Its page reads leave out what you type into password fields" in prompt, prompt)
                r.check("   and it has the touch-and-hold hint", "Touch and hold Allow to always allow this bot." in prompt)
                r.check("   and never says the bot never sees what is typed", "never sees" not in prompt)
            d.remote(answer)
        return st.get("consentVisible"), pending.join(90)

    # 1. The consent text after Stop.
    open_with_answer("allow-always")
    d.remote("stop")
    shown, res = open_with_answer("allow-always", "dur-01-consent-after-stop.png", check_text=True)
    r.check("1. the consent prompt showed after Stop and open ran", shown and res.get("ok"), res.get("outcome"))

    # 2. Non-blocking hand-over.
    since = int(time.time() * 1000)
    res = r.step("hand_over", {"reason": "Please sign in to the shop, then tap Done."})
    hid = res.get("handover_id")
    r.check("2. hand_over answers at once with a hand-over id", res.get("ok") and res["_seconds"] < 6 and hid == res.get("_id"), (res["_seconds"], hid))
    status, view = r.handover(hid)
    r.check("   the plugin has the hand-over, active", status == 202 and view.get("state") == "active", (status, view.get("state")))
    st = d.state()
    if getattr(a, "offscreen", False):
        # Offscreen (O2): Done lives on the request card over the watched page, the bar has none during a hand-over.
        r.check("   the request card has the reason and Done (offscreen: not the bar)", "[Done]" in st.get("requestCard", "") and "sign in" in st.get("requestCard", "")
                and "[Done]" not in st.get("barView", ""), (st.get("requestCard"), st.get("barView")))
    else:
        r.check("   the bar shows the reason and Done", "[Done]" in st.get("barView", "") and "sign in" in st.get("barView", ""), st.get("barView"))
    r.check("   no cover while the person has the page", not st.get("coverUp"))
    r.shot("dur-02-handover-bar.png", "hand_over: \"" + st.get("barView", "") + "\"", "hand_over")
    r2 = r.step("snapshot", {})
    r.check("   a command during the hand-over is refused at once, naming it", r2.get("error") == "person_in_control" and r2["_seconds"] < 6 and r2.get("handover_id") == hid)
    watcher = background(lambda: r.handover(hid, 20))
    time.sleep(1.0)
    done = (d.state().get("barRects") or {}).get("done")
    if done:
        d.tap_rect(done)
    else:
        d.remote("done")
    status, view = watcher.join(30)
    r.check("   Done (a real tap) ends it: a waiting watcher learns done at once", status == 200 and view.get("state") == "done", (status, view.get("state")))
    time.sleep(1.5)
    notes = r.posts_since(since)
    r.check("   the plugin posted the note as the bot", any(n.endswith("gave the page back") for n in notes), notes)
    r3 = r.step("snapshot", {})
    r.check("   the next result says the person had the page and tapped Done", (r3.get("outcome") or "").startswith("The person had the page for") and r3.get("person_had_page_s") is not None, (r3.get("outcome") or "")[:100])

    # 3. A forced reconnect during a wait; a command sent right after a reconnect.
    running = background(lambda: r.step("wait", {"seconds": 8}, timeout=60))
    time.sleep(2.0)
    d.remote("ws-reconnect")
    res = running.join(60)
    r.check("3. a command survives a forced WebSocket reconnect mid-run", res.get("ok") and "waited 8s" in (res.get("outcome") or ""), res.get("outcome"))
    d.remote("ws-reconnect")
    res = r.step("snapshot", {}, timeout=30)
    r.check("   a command sent while the socket reconnects is delivered", res.get("ok"), (res.get("error"), res.get("detail")))
    status, st_list = r.http("POST", "/api/v4/users/status/ids", [a.user])
    time.sleep(2.0)
    status, st_list = r.http("POST", "/api/v4/users/status/ids", [a.user])
    r.check("   the person is not offline after the reconnects (Relay's presence fix)", isinstance(st_list, list) and st_list and st_list[0].get("status") != "offline", st_list)

    # 4. The bot's process dies mid-command; a cancel later stops it on the phone. A cancelled queued command.
    cid = str(uuid.uuid4())
    child = subprocess.Popen([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-agent-browser-smoke.py"),
                              "--user", a.user, "--channel", a.channel, "--one", "wait", "--args", json.dumps({"seconds": 20}), "--id", cid,
                              "--timeout", "60"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=os.environ.copy())
    st = r.wait_state(lambda s: s.get("runningAction") == "wait", 15)
    time.sleep(1.5)
    child.send_signal(signal.SIGKILL)
    child.wait()
    r.check("4. the bot's process was killed while its wait ran on the phone", st.get("runningAction") == "wait")
    cancel_at = time.time()
    status, cancel = r.http("POST", PLUGIN + f"/v2/commands/{cid}/cancel")
    r.check("   cancel of the running command: cancel_requested_running", status == 200 and cancel.get("outcome") == "cancel_requested_running", cancel)
    status, view = r.http("GET", PLUGIN + f"/v2/commands/{cid}?wait=20", timeout=30)
    took = time.time() - cancel_at
    result = view.get("result") or {}
    r.check(f"   the phone stopped it and answered cancelled ({took:.1f}s after the cancel)", view.get("state") == "done" and result.get("error") == "cancelled" and took < 5, result.get("error"))
    first = background(lambda: r.step("wait", {"seconds": 6}, timeout=60))
    r.wait_state(lambda s: s.get("runningAction") == "wait", 10)
    qid = str(uuid.uuid4())
    queued = background(lambda: r.step("snapshot", {}, timeout=60, cid=qid))
    r.wait_state(lambda s: s.get("queued") == 1, 10)
    status, cancel = r.http("POST", PLUGIN + f"/v2/commands/{qid}/cancel")
    q = queued.join(30)
    r.check("   a queued (claimed) command cancelled is answered cancelled before the running one ends",
            cancel.get("outcome") == "cancel_requested_running" and q.get("error") == "cancelled" and first.alive(), (cancel.get("outcome"), q.get("error")))
    first.join(30)

    # 5. The watchdog counts foreground time only.
    r.step("navigate", {"url": a.page}, timeout=60)
    slow_args = {"purpose": "Wait for the page's slow work, then read the title",
                 "code": "await new Promise(r => setTimeout(r, 8000));\nreturn 'slow done: ' + document.title;", "timeout_ms": 10000}
    slow = background(lambda: r.step("eval", slow_args, timeout=120))
    time.sleep(2.0)
    d.adb("shell", "input keyevent KEYCODE_HOME")
    time.sleep(25.0)
    d.launch()
    time.sleep(1.5)
    r.shot("dur-03-after-background.png", "Back in front after 25 s in the background during an eval (13 s watchdog): the browser is still open", "watchdog")
    res = slow.join(120)
    st = d.state()
    r.check("5. an eval (13 s watchdog) across 25 s in the background (HOME) finishes, not page_frozen",
            res.get("ok") and str(res.get("value", "")).startswith("slow done") and res.get("error") != "page_frozen", (res.get("error"), res.get("value"), res.get("_seconds")))
    r.check("   the browser is still open", st.get("browserOpen"))
    # SIGSTOP of the app and its renderer for 25 s while the eval's page timer runs.
    slow = background(lambda: r.step("eval", slow_args, timeout=120))
    st = r.wait_state(lambda s: s.get("runningAction") == "eval", 10)
    time.sleep(1.5)
    app_pid, _ = d.pids()
    renderers = r.renderer_pids()
    stopped = [p for p in renderers + [app_pid] if p]
    for pid in stopped:
        d.su("kill -STOP " + pid)
    time.sleep(25.0)
    for pid in stopped:
        d.su("kill -CONT " + pid)
    res = slow.join(120)
    time.sleep(1.0)
    st = d.state()
    r.shot("dur-04-after-sigstop.png", "After a 25 s SIGSTOP of the app (pid %s) and its renderer (%s): the eval answered, the browser is open" % (app_pid, ",".join(renderers)), "watchdog")
    r.check(f"   an eval across a 25 s SIGSTOP of the app and its renderer ({len(renderers)}) finishes, not page_frozen",
            app_pid and renderers and res.get("ok") and str(res.get("value", "")).startswith("slow done") and res.get("error") != "page_frozen",
            (app_pid, renderers, res.get("error"), res.get("value"), res.get("_seconds")))
    r.check("   the browser is still open after the stop", st.get("browserOpen"))
    waiting = background(lambda: r.step("wait", {"seconds": 5}, timeout=120))
    time.sleep(1.0)
    d.adb("shell", "input keyevent KEYCODE_HOME")
    time.sleep(15.0)
    d.launch()
    res = waiting.join(120)
    r.check("   a wait across 15 s in the background answers with a page (no page_frozen)", res.get("ok") and res.get("observation") and res.get("error") != "page_frozen", (res.get("error"), res.get("outcome")))

    # 6. Relaunch mid-command: app_restarted (executing, consent); a hand-over ended app_lost.
    time.sleep(2.0)
    cid = str(uuid.uuid4())
    running = background(lambda: r.step("wait", {"seconds": 20}, timeout=90, cid=cid))
    st = r.wait_state(lambda s: (s.get("pending") or {}).get(cid) == "executing", 15)
    r.check("6. the running command's phase is saved (executing)", (st.get("pending") or {}).get(cid) == "executing")
    d.relaunch(settle=4)
    res = running.join(90)
    r.shot("dur-05-app-restarted.png", "After a relaunch mid-command: app_restarted (phase executing) went to the bot", "relaunch")
    r.check("   after the relaunch the bot gets app_restarted, phase executing", res.get("error") == "app_restarted" and res.get("phase") == "executing" and res["_seconds"] < 30, (res.get("error"), res.get("phase"), res.get("_seconds")))
    time.sleep(3.0)
    r.step("open", {"url": a.page}, timeout=60)  # the bot drives again (always allowed), so Stop has a bot to stop
    d.remote("stop")
    cid = str(uuid.uuid4())
    pending = background(lambda: r.step("open", {"url": a.page}, timeout=90, cid=cid))
    st = r.wait_state(lambda s: s.get("consentVisible"), 30)
    r.check("   a command waiting for the person's permission is saved as consent", (st.get("pending") or {}).get(cid) == "consent")
    d.relaunch(settle=4)
    res = pending.join(90)
    r.check("   after the relaunch: app_restarted, phase consent", res.get("error") == "app_restarted" and res.get("phase") == "consent", (res.get("error"), res.get("phase")))
    time.sleep(4.0)
    open_with_answer("allow-always")
    since = int(time.time() * 1000)
    res = r.step("hand_over", {"reason": "Check the cart, then tap Done."})
    hid = res.get("handover_id")
    d.relaunch(settle=2)
    status, view = r.handover(hid, 20)
    if view.get("state") == "active":
        status, view = r.handover(hid, 20)
    r.check("   a hand-over the relaunch interrupted ends as app_lost", view.get("state") == "app_lost", view.get("state"))
    time.sleep(1.5)
    notes = r.posts_since(since)
    r.check("   with its note", any("Relay app closed before they gave the page back" in n for n in notes), notes)
    time.sleep(3.0)
    if not a.keep_open:
        r.step("close")
    return r.finish("durability")


# MARK: --http-auth

def ensure_auth_server(r, port):
    """The Android test pages with /basic-auth (Tools/relay-agent-testpage/serve.py) on `port`, behind adb reverse."""
    url = "http://127.0.0.1:%d/basic-auth" % port
    try:
        urllib.request.urlopen(url, timeout=2)
    except urllib.error.HTTPError as e:
        if e.code == 401:
            r.d.adb("reverse", "tcp:%d" % port, "tcp:%d" % port)
            return url
    except Exception:
        pass
    serve = os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-agent-testpage", "serve.py")
    subprocess.Popen([sys.executable, serve, "--port", str(port)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    time.sleep(1.0)
    r.d.adb("reverse", "tcp:%d" % port, "tcp:%d" % port)
    return url


def http_auth(r):
    a, d = r.a, r.d
    url = ensure_auth_server(r, a.auth_port)
    prompted, res = r.open_page(url=a.page, answer="allow")
    t0 = time.time()
    res = r.step("open", {"url": url}, timeout=60)
    took = time.time() - t0
    r.check("open of a Basic-auth page answers at once (the executor stopped waiting for the load)", took < 12, round(took, 1))
    r.check("   its outcome says a sign-in dialog asks and the page has not loaded",
            "asks for a user name and password" in (res.get("outcome") or "") and "has not loaded" in (res.get("outcome") or ""), res.get("outcome"))
    r.check("   blocker http_auth", "http_auth" in (res.get("blockers") or []), res.get("blockers"))
    r.check("   the observation starts SIGN-IN DIALOG: 127.0.0.1 …", (res.get("observation") or "").startswith("SIGN-IN DIALOG: 127.0.0.1 asks for a user name and password"), (res.get("observation") or "")[:120])
    st = d.state()
    if getattr(a, "offscreen", False):
        # Offscreen (AGENT-OFFSCREEN §3.6): the challenge waits; the dialog shows only when the person watches.
        r.check("offscreen: no sign-in dialog over the person's chat while the page is staged", not st.get("httpAuthDialog") and st.get("placement") == "staged",
                (st.get("httpAuthDialog"), st.get("placement")))
        r.shot("http-00-chat-while-staged.png", "offscreen: the staged page waits for an HTTP sign-in; the person's chat shows no dialog", "open")
        r.check("offscreen: watch", d.remote("watch").get("ok"))
        time.sleep(1.5)
        st = d.state()
    r.check("   the dialog is up for 127.0.0.1", st.get("httpAuthDialog") and st.get("httpAuthHost") == "127.0.0.1", st.get("httpAuthHost"))
    r.check("   the user name field neither capitalizes nor corrects (no CAP flags, NO_SUGGESTIONS)",
            (st.get("httpAuthUserInputType", 0) & 0x7000) == 0 and (st.get("httpAuthUserInputType", 0) & 0x80000) != 0, hex(st.get("httpAuthUserInputType", 0)))
    r.shot("http-01-sign-in-dialog.png", "HTTP sign-in: the native dialog \"Sign in to 127.0.0.1\" over the page (blocker http_auth for the agent)", "open")
    res = r.step("snapshot")
    r.check("a snapshot while it waits has the blocker and the prefix", "http_auth" in (res.get("blockers") or []) and (res.get("observation") or "").startswith("SIGN-IN DIALOG:"))
    # The person types (real taps and key input), then Sign In with the keyboard's Done.
    if st.get("httpAuthUserRect"):
        d.tap_rect(st["httpAuthUserRect"])
        d.adb("shell", "input text admin")
        d.tap_rect(st["httpAuthPasswordRect"])
        d.adb("shell", "input text admin")
        time.sleep(0.5)
        st = d.state()
        r.check("   the person's user name stays as typed (admin)", st.get("httpAuthUser") == "admin", st.get("httpAuthUser"))
        r.shot("http-02-typed.png", "The person typed admin / •••••", "sign in")
        d.adb("shell", "input keyevent KEYCODE_ENTER")
    else:
        d.remote("http-auth", user="admin", password="admin")
    time.sleep(2.0)
    res = r.step("snapshot")
    r.check("after the person signed in the page loaded (no blocker)", "Congratulations" in (res.get("observation") or "") and "http_auth" not in (res.get("blockers") or []), (res.get("observation") or "")[:160])
    r.shot("http-03-signed-in.png", "Signed in: the protected page", "snapshot")
    if a.real_site:
        res = r.step("open", {"url": "https://the-internet.herokuapp.com/basic_auth"}, timeout=60)
        r.check("the-internet's /basic_auth (a real site) shows the dialog too", "http_auth" in (res.get("blockers") or []), (res.get("error"), res.get("outcome")))
        if "http_auth" in (res.get("blockers") or []):
            r.shot("http-04-the-internet.png", "the-internet.herokuapp.com/basic_auth: the sign-in dialog", "open")
            d.remote("http-auth", user="admin", password="admin")
            time.sleep(3.0)
            res = r.step("snapshot")
            r.check("   and signs in with admin/admin", "Congratulations" in (res.get("observation") or ""), (res.get("observation") or "")[:120])
    if not a.keep_open:
        r.step("close")
    return r.finish("http-auth")


# MARK: --keyboard

def keyboard(r):
    """No sheet ever under the keyboard, the composer's draft kept, and the bar above the keyboard while the person types
    on the page; in the hosting the display gives (activity at 750x1536, dialog with --tablet after `wm size reset`)."""
    a, d = r.a, r.d
    tag = "tablet" if a.tablet else "phone"
    d.adb("shell", "settings put secure show_ime_with_hard_keyboard 1")
    r.check("the bot is not always allowed (the permission sheet must ask)", r.ensure_not_always_allowed())
    d.remote("close-browser")
    time.sleep(1.0)
    # The DM with the bot, a draft in the composer, the keyboard up.
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (r.smoke.PACKAGE, a.channel))
    time.sleep(2.5)
    xml = d.adb("shell", "uiautomator dump /sdcard/relay-ui.xml >/dev/null && cat /sdcard/relay-ui.xml")
    import re
    m = re.search(r'class="android.widget.EditText"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if not r.check("the composer is on screen", m is not None):
        return r.finish("keyboard-" + tag)
    x1, y1, x2, y2 = map(int, m.groups())
    d.tap((x1 + x2) // 2, (y1 + y2) // 2)
    time.sleep(0.8)
    draft = "draft%skept" % int(time.time() % 10000)
    d.adb("shell", "input text " + draft)
    st = r.wait_state(lambda s: s.get("keyboardShown"), 8, op="ui")
    r.check("the keyboard is up over the composer with a draft", st.get("keyboardShown"), st.get("imeHeight"))
    r.shot("kbd-%s-01-composer-keyboard.png" % tag, "%s: the DM composer focused with a draft, the keyboard up" % tag, "keyboard")
    # A command: the permission sheet appears; the keyboard goes away, the sheet is above it.
    pending = background(lambda: r.step("open", {"url": a.page}, timeout=60))
    st = r.wait_state(lambda s: s.get("consentVisible") and s.get("sheetCard"), 20)
    time.sleep(1.2)
    st = d.state()
    card = st.get("sheetCard") or {}
    r.check("the permission sheet is up", st.get("consentVisible"))
    r.check("the keyboard went away when the sheet appeared", not st.get("keyboardShown"), (st.get("keyboardShown"), st.get("imeHeight"), st.get("keyboardDismissals")))
    size = d.adb("shell", "wm size").strip().splitlines()[-1].split(":")[-1].strip()
    height = int(size.split("x")[1])
    r.check("the sheet's card is fully on screen (above any keyboard)", card and card.get("y", 0) + card.get("h", 0) <= height - (st.get("imeHeight") or 0) + 2, (card, st.get("imeHeight"), height))
    r.shot("kbd-%s-02-consent-over-composer.png" % tag, "%s: the permission sheet came while the composer had the keyboard: the keyboard went away, the sheet is on top" % tag, "consent")
    # The keyboard comes back while the sheet is up (a composer taking its focus back): put away again.
    d.remote("ime-show")
    st = r.wait_state(lambda s: s.get("keyboardDismissals", 0) >= 1, 5, op="ui")
    time.sleep(0.8)
    st = d.ui()
    r.check("a keyboard that comes back under the sheet is put away again (counted, at most 5)", st.get("keyboardDismissals", 0) >= 1 and not st.get("keyboardShown"),
            (st.get("keyboardDismissals"), st.get("keyboardShown")))
    d.remote("allow")
    res = pending.join(60)
    r.check("open ran after Allow", res.get("ok"), res.get("outcome"))
    st = d.state()
    r.check("hosting reported (%s expected)" % ("dialog" if a.tablet else "activity"), st.get("hosting") == ("dialog" if a.tablet else "activity"), st.get("hosting"))
    # The bar above the keyboard while the person types on the page (a hand-over).
    res = r.step("snapshot", {"full": True})
    email = r.smoke.find(res.get("observation"), "email")
    hand = r.step("hand_over", {"reason": "Type your e-mail, then tap Done."})
    rect = d.remote("screen-rect").get("extra") or {}
    pos = d.js("const e = document.getElementById('email'); e.scrollIntoView({block: 'center'}); const b = e.getBoundingClientRect(); return {x: b.left + b.width / 2, y: b.top + b.height / 2, w: innerWidth};")
    if isinstance(pos, dict) and rect.get("width"):
        scale = rect["width"] / pos["w"]
        d.tap(int(rect["x"] + pos["x"] * scale), int(rect["y"] + pos["y"] * scale))
    time.sleep(1.5)
    d.adb("shell", "input text agent")
    st = r.wait_state(lambda s: s.get("keyboardShown"), 8)
    time.sleep(1.0)
    st = d.state()
    bar = (st.get("barRects") or {}).get("bar") or {}
    done = (st.get("barRects") or {}).get("done") or {}
    ime = st.get("imeHeight") or 0
    r.check("the keyboard is up for the page's e-mail field during the hand-over", st.get("keyboardShown"), ime)
    r.check("the bar (and Done) sit above the keyboard", bar and done and bar.get("y", 0) + bar.get("h", 0) <= height - ime and done.get("y", 0) + done.get("h", 0) <= height - ime,
            (bar, ime, height))
    # Phase 3 polish: the page's visible area ends above the bar while the keyboard is up, so the field the person
    # types into is above the bar, not under it; the bar says the bot's reason once (it already says Done).
    web = st.get("webViewRect") or {}
    field = d.js("const b = document.getElementById('email').getBoundingClientRect(); return {top: b.top, bottom: b.bottom, w: innerWidth, h: innerHeight};")
    r.check("the WebView is inset above the bar while the keyboard is up", (st.get("webInset") or 0) > 0 and web and web.get("y", 0) + web.get("height", 0) <= bar.get("y", 0) + 2,
            (st.get("webInset"), web, bar))
    if isinstance(field, dict) and web.get("width"):
        fscale = web["width"] / field["w"]
        fbottom = web["y"] + field["bottom"] * fscale
        r.check("the focused e-mail field is wholly visible above the bar", field["top"] >= 0 and fbottom <= bar.get("y", 0) and field["bottom"] <= field["h"] + 1,
                {"field_bottom_px": round(fbottom), "bar_top_px": bar.get("y"), "field": field})
    else:
        r.check("the focused e-mail field is wholly visible above the bar", False, field)
    r.check("the hand-over bar shows the bot's reason once (no second 'tap Done' line)", "Type your e-mail, then tap Done." in (st.get("barView") or "") and "finished" not in (st.get("barView") or ""), st.get("barView"))
    r.shot("kbd-%s-03-bar-above-keyboard.png" % tag, "%s: the person types on the page during a hand-over: the bar with Done sits above the keyboard" % tag, "hand_over")
    if done:
        d.tap_rect(done)
    st = r.wait_state(lambda s: not s.get("handedOver"), 5)
    r.check("Done is reachable with the keyboard up (a real tap)", not st.get("handedOver"))
    # The code sheet with the keyboard up on the page.
    if a.tablet:
        pass
    d.tap(int(rect["x"] + pos["x"] * scale), int(rect["y"] + pos["y"] * scale)) if isinstance(pos, dict) and rect.get("width") else None
    time.sleep(1.2)
    code = ("const field = document.getElementById('email'); // one long line: the code sheet scrolls it sideways, it never wraps\n"
            "return field.value;")
    pending = background(lambda: r.step("eval", {"purpose": "Read the e-mail field", "code": code}, timeout=60))
    st = r.wait_state(lambda s: s.get("evalPromptVisible") and s.get("sheetCard"), 20)
    time.sleep(1.2)
    st = d.state()
    card = st.get("sheetCard") or {}
    r.check("the code sheet shows the code's lines unwrapped (2 lines laid out as 2) and scrolls sideways",
            st.get("evalCodeLayoutLines") == 2 and st.get("evalCodeScrollsSideways"), (st.get("evalCodeLayoutLines"), st.get("evalCodeScrollsSideways")))
    r.check("the code sheet put the keyboard away", st.get("evalPromptVisible") and not st.get("keyboardShown"), (st.get("keyboardShown"), st.get("imeHeight")))
    r.check("the code sheet's card is fully on screen", card and card.get("y", 0) >= 0 and card.get("y", 0) + card.get("h", 0) <= height + 2, card)
    r.shot("kbd-%s-04-code-sheet.png" % tag, "%s: the code sheet (scrollable monospaced code, the warning, three answers) came while the page had the keyboard" % tag, "eval")
    rects = st.get("sheetRects") or {}
    if rects.get("once"):
        d.tap_rect(rects["once"])
    else:
        d.remote("eval-once")
    res = pending.join(60)
    r.check("the eval ran (Run Once, a real tap) and read what the person typed", res.get("ok") and "agent" in str(res.get("value")), (res.get("error"), res.get("value")))
    r.step("close")
    # Back in the chat: the draft is still in the composer.
    time.sleep(1.5)
    xml = d.adb("shell", "uiautomator dump /sdcard/relay-ui.xml >/dev/null && cat /sdcard/relay-ui.xml")
    r.check("the composer's draft was kept", draft in xml, draft)
    r.shot("kbd-%s-05-draft-kept.png" % tag, "%s: back in the chat after the sheets: the composer's draft \"%s\" is kept" % (tag, draft), "keyboard")
    # Leave no draft behind in bob's DM: select all and delete.
    d.tap((x1 + x2) // 2, (y1 + y2) // 2)
    time.sleep(0.4)
    d.adb("shell", "input keycombination 113 29")
    d.adb("shell", "input keyevent KEYCODE_DEL")
    d.adb("shell", "input keyevent KEYCODE_BACK")
    d.adb("shell", "input keyevent KEYCODE_BACK")
    return r.finish("keyboard-" + tag)


# MARK: --minimized

def minimized(r):
    """The minimized-browser rules (iOS "On the device"): a browser the person minimizes while a bot drives it stays
    minimized for the task's later commands (they run on it where it is), until the person writes to the bot in its DM
    (a real message from the composer), and a hand_over brings it back. With offscreen on (the default since O4) those
    rules do not exist: see minimized_offscreen."""
    a, d = r.a, r.d
    if getattr(a, "offscreen", False):
        return minimized_offscreen(r)
    import re
    prompted, res = r.open_page(answer="allow")
    r.check("open the shop", res.get("ok"))
    running = background(lambda: r.step("wait", {"seconds": 3}, timeout=30))
    time.sleep(1.0)
    d.remote("minimize")  # as the person's swipe down (Sheet.dismiss(true): the hook sees the person's gesture)
    running.join(30)
    st = d.state()
    r.check("the person minimized the browser while the bot drove: kept minimized", st.get("personMinimized") and st.get("topHosting") == "minimized", (st.get("personMinimized"), st.get("topHosting")))
    res = r.step("scroll", {"direction": "down"})
    st = d.state()
    r.check("the task's next command (scroll) runs on it where it is: still minimized", res.get("ok") and st.get("topHosting") == "minimized", (res.get("error"), st.get("topHosting")))
    r.check("   the events say why", any("kept minimized" in e for e in st.get("events", [])))
    r.shot("min-01-kept-minimized.png", "The person minimized the browser during the bot's task: its next command ran there, the chat stays in front", "scroll")
    # A new request from the person. A real send in bob's DM would start a turn of the bot's Hermes model (the bot
    # answers bob there), which these suites never do: the debug remote calls the session's personSentRequest, the
    # method RelayWrite's hook calls after a post to a bot's DM.
    d.remote("person-request")
    time.sleep(0.8)
    st = d.state()
    r.check("a new request from the person ends the kept-minimized rule", not st.get("personMinimized"), st.get("personMinimized"))
    r.check("   the session heard the new request", any("a new request from the person" in e for e in st.get("events", [])), st.get("events", [])[-3:])
    res = r.step("scroll", {"direction": "up"})
    st = d.state()
    r.check("the next command brings the browser back on top", res.get("ok") and st.get("topHosting") in ("activity", "dialog"), st.get("topHosting"))
    r.shot("min-02-back-on-top.png", "After the person's new request, the bot's next command brought the browser back on top", "scroll")
    # Minimized again during the task: a hand_over still brings it back (it needs the person).
    running = background(lambda: r.step("wait", {"seconds": 2}, timeout=30))
    time.sleep(0.8)
    d.remote("minimize")
    running.join(30)
    res = r.step("hand_over", {"reason": "Check the cart, please."})
    time.sleep(1.0)
    st = d.state()
    r.check("a hand_over brings a person-minimized browser back", res.get("ok") and st.get("topHosting") in ("activity", "dialog") and st.get("handedOver"), st.get("topHosting"))
    d.remote("done")
    if not a.keep_open:
        r.step("close")
    return r.finish("minimized")


def minimized_offscreen(r):
    """--minimized with offscreen on (O4): the person never minimizes the bot's page, they only stop watching it. A
    swipe down (Sheet.dismiss(true), as the person's gesture) on the watched agent page puts it back on the stage, never
    into the tab strip; the task's next commands run there; the person's new request changes nothing; a hand_over does
    not pull the page up (the pill asks), the person watches and answers on the request card (a real tap). The person's
    own minimized browser stays untouched (the harness's end check)."""
    a, d = r.a, r.d
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import relay_agent_o2o3 as o23

    def placement():
        return d.state().get("placement")

    def tabs():
        return d.state().get("browsersMinimized", 0)

    tabs0 = tabs()
    prompted, res = r.open_page(answer="allow")
    r.check("open the shop: staged", res.get("ok") and placement() == "staged", (res.get("error"), placement()))
    r.check("the person watches (pill)", d.remote("watch").get("ok") and placement() == "watched", placement())
    running = background(lambda: r.step("wait", {"seconds": 3}, timeout=30))
    time.sleep(1.0)
    d.remote("minimize")  # the person's swipe down on the watched agent page
    running.join(30)
    time.sleep(0.8)
    st = d.state()
    r.check("a swipe down while the bot drives: the page goes back to the stage, not to the tab strip",
            st.get("placement") == "staged" and tabs() == tabs0 and not st.get("personMinimized"), (st.get("placement"), tabs(), tabs0, st.get("personMinimized")))
    res = r.step("scroll", {"direction": "down"})
    r.check("the task's next command runs on the stage", res.get("ok") and placement() == "staged", (res.get("error"), placement()))
    r.shot("min-off-01-staged.png", "--minimized offscreen: after the person's swipe down the bot's page is back on the stage; the chat stays in front", "scroll")
    d.remote("person-request")
    time.sleep(0.8)
    res = r.step("scroll", {"direction": "up"})
    st = d.state()
    r.check("a new request from the person changes nothing: the next command still runs staged, nothing shown",
            res.get("ok") and st.get("placement") == "staged" and not st.get("browsersShown"), (res.get("error"), st.get("placement"), st.get("browsersShown")))
    res = r.step("hand_over", {"reason": "Check the cart, please.", "message": "Please check the cart and tap Done."})
    time.sleep(1.2)
    st = d.state()
    views = o23.pv(d)
    r.check("a hand_over leaves the page staged and asks through the pill (attention)",
            res.get("ok") and st.get("handedOver") and st.get("placement") == "staged" and views.get("pillState") == "attention",
            (res.get("error"), st.get("placement"), views.get("pillState")))
    pill = views.get("pillRect")
    if pill:
        o23.tap(r, pill)
    else:
        d.remote("watch")
    time.sleep(1.5)
    card = (o23.pv(d).get("requestCard") or {})
    done = (card.get("rects") or {}).get("done")
    r.shot("min-off-02-request-card.png", "--minimized offscreen: the person tapped the pill; the request card (docked %s) with Done" % card.get("docked"), "hand_over")
    r.check("the person watched by tapping the pill: the request card is there", placement() == "watched" and bool(done), (placement(), card.get("text")))
    if done:
        o23.tap(r, done)
        time.sleep(1.5)
    r.check("Done on the request card (a real tap) ends the hand-over", not d.state().get("handedOver"), d.state().get("handedOver"))
    d.remote("unwatch")
    time.sleep(1.0)
    if not a.keep_open:
        r.step("close")
    return r.finish("minimized")


# MARK: --context (phase 3: the browsing context, with the real model)

ARTICLE = "http://127.0.0.1:8893/article.html"
SHOP = "http://127.0.0.1:8893/index.html"
SITE = "http://127.0.0.1:8894"
# Hermes's status posts start with one of these (a tool's emoji, ⚙️ tool_describe, 💾 the self-improvement notice).
STATUS_PREFIXES = ("💾", "⚙️", "📖", "🌐", "👀", "📸", "🧪", "🧾", "👆", "📄", "⌨️", "🤝", "✖️", "↕️", "🖱️", "☑️", "⏎", "⬅️",
                   "📦", "🗂", "📥", "⏪", "✏", "📊", "📱", "💻", "📝", "🔧", "⏰", "✍", "🔍", "⏳")


def context(r):
    """Port of iOS --context (context_cases): real DM posts from Relay's composer (real taps and `adb shell input
    text`) to the bot, a live model (the relaybrowser Hermes profile), after browsing in Relay; the posts are read back
    with REST and the turns' api_content from the profile's state.db (read-only). Pages get a run-unique query: the
    bot's session goes on, and a page it was told about is not told again."""
    import re, sqlite3
    a, d = r.a, r.d
    pkg = r.smoke.PACKAGE
    person_file = a.person_token_file or os.environ.get("RELAY_PERSON_MM_TOKEN_FILE")
    ptoken = open(person_file).read().strip() if person_file else None
    state_db = os.path.expanduser(a.state_db or "~/.hermes/profiles/relaybrowser/state.db")
    status, me = r.http("GET", "/api/v4/users/me")
    bot_id, bot_name = me.get("id"), me.get("username")
    transcripts = []

    def browsing():
        return (d.remote("context").get("extra") or {}).get("browsing") or {}

    def events():
        return d.state().get("events", [])

    def open_chat(channel):
        d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (pkg, channel))
        time.sleep(2.5)

    def type_and_send(text):
        """The person's send: a real tap on the composer, the text typed with `adb shell input text`, a real tap on
        Send (the composer's own path). Falls back to the debug op `compose` (setFieldText + its Send) only when the
        typed text did not arrive as written."""
        comp = d.remote("composer").get("extra") or {}
        if not comp.get("field"):
            return "no composer"
        if comp.get("text"):
            d.remote("compose", text="")
        d.tap_rect(comp["field"])
        time.sleep(0.6)
        typed = text.replace("%", "\\%").replace(" ", "%s").replace("'", "")
        d.adb("shell", "input text '%s'" % typed)
        time.sleep(0.8)
        comp = d.remote("composer").get("extra") or {}
        how = "typed"
        if comp.get("text") != text.replace("'", ""):
            d.remote("compose", text=text)
            time.sleep(0.4)
            comp = d.remote("composer").get("extra") or {}
            how = "set by the debug op (typing gave %r)" % comp.get("text")
        # Send is drawn at the right end of its (wider) view, which overlaps the field: tap the icon itself.
        send = comp["send"]
        d.tap(send["x"] + send["width"] - min(send["height"], send["width"]) // 2, send["cy"])
        time.sleep(0.8)
        if (d.remote("composer").get("extra") or {}).get("text"):
            how += "; the tap on Send did not send: sent with the composer's own Send (debug op)"
            d.remote("compose", send="1")
            time.sleep(0.8)
        return how

    def latest_post(channel, user_id, token, since):
        status, posts = r.smoke.http(r.base, token, "GET", f"/api/v4/channels/{channel}/posts?since={since}")
        mine = [p for p in (posts.get("posts") or {}).values() if p.get("user_id") == user_id and p.get("create_at", 0) >= since]
        return max(mine, key=lambda p: p["create_at"]) if mine else None

    def bot_posts(since):
        status, posts = r.http("GET", f"/api/v4/channels/{a.channel}/posts?since={since}")
        return sorted((p for p in (posts.get("posts") or {}).values() if p.get("user_id") == bot_id), key=lambda p: p["create_at"])

    def ask(text, label, quiet=25.0, limit=300.0):
        """Sends `text` from the person's composer in the bot's DM and waits for the bot's answer: (post, replies).
        While the turn runs, the person answers Hermes's approval questions ("/approve session") and a permission
        sheet (Allow), as the iOS campaign does."""
        open_chat(a.channel)
        since = int(time.time() * 1000) - 500
        how = type_and_send(text)
        post = None
        for _ in range(30):
            post = latest_post(a.channel, a.user, r.token, since)
            if post:
                break
            time.sleep(0.5)
        if not post:
            print(f"\n[{label}] bob: {text} ({how}): the post never reached the server")
            transcripts.append({"label": label, "asked": text, "sent": how, "post_id": None})
            return {}, []
        seen, last_change, began, handled = {}, time.time(), time.time(), set()
        while time.time() - began < limit:
            for p in bot_posts(since):
                if seen.get(p["id"]) != (p.get("update_at"), p["message"]):
                    seen[p["id"]] = (p.get("update_at"), p["message"])
                    last_change = time.time()
                if "needs your OK" in p["message"] and p["id"] not in handled:
                    handled.add(p["id"])
                    print("  person: /approve session (Hermes asked before a local command)")
                    open_chat(a.channel)
                    type_and_send("/approve session")
            st = d.state()
            if st.get("consentVisible"):
                print("  person: Allow (the bot asked for the browser)")
                d.remote("allow")
            answered = any(not m.lstrip().startswith(STATUS_PREFIXES) and "needs your OK" not in m for _, m in seen.values())
            if answered and time.time() - last_change > quiet:
                break
            time.sleep(2.0)
        replies = bot_posts(since)
        answers = [p for p in replies if not p["message"].lstrip().startswith(STATUS_PREFIXES) and "needs your OK" not in p["message"]]
        ctx = ((post or {}).get("props") or {}).get("relay_context")
        transcripts.append({"label": label, "asked": text, "sent": how, "post_id": (post or {}).get("id"), "relay_context": ctx,
                            "tools": turn_tools((post or {}).get("id")), "replies": [p["message"] for p in replies]})
        print(f"\n[{label}] bob: {text} ({how})\n  relay_context: {json.dumps(ctx, ensure_ascii=False)[:700]}\n  tools: {transcripts[-1]['tools']}")
        for p in replies:
            print("  bot:", p["message"][:700].replace("\n", " / "))
        return post or {}, [p["message"] for p in answers]

    def api_content(post_id):
        """The turn's user row in the bot's state.db (read-only): content and api_content (what the model got)."""
        if not post_id or not os.path.exists(state_db):
            return None
        for _ in range(10):
            db = sqlite3.connect("file:" + state_db + "?mode=ro", uri=True)
            try:
                row = db.execute("select session_id, content, api_content from messages where platform_message_id = ? and role = 'user' order by id desc limit 1", (post_id,)).fetchone()
            finally:
                db.close()
            if row:
                return {"session_id": row[0], "content": row[1], "api_content": row[2]}
            time.sleep(1.0)
        return None

    def selection_told_before(turn, selection):
        """Whether an earlier turn of the same Hermes session already quoted `selection` in its note."""
        if not turn or not os.path.exists(state_db):
            return False
        db = sqlite3.connect("file:" + state_db + "?mode=ro", uri=True, timeout=5)
        try:
            rows = db.execute("select api_content from messages where session_id = ? and role = 'user' and api_content like ?",
                              (turn["session_id"], "%Selected on that page: “" + selection + "”%")).fetchall()
        finally:
            db.close()
        return any(r[0] != turn.get("api_content") for r in rows)

    def turn_tools(post_id):
        """The tools the bot called in the turn of `post_id` (state.db, read-only)."""
        if not post_id or not os.path.exists(state_db):
            return []
        db = sqlite3.connect("file:" + state_db + "?mode=ro", uri=True)
        try:
            row = db.execute("select id, session_id from messages where platform_message_id = ? and role = 'user' order by id desc limit 1", (post_id,)).fetchone()
            if not row:
                return []
            nxt = db.execute("select min(id) from messages where session_id = ? and id > ? and role = 'user'", (row[1], row[0])).fetchone()[0]
            rows = db.execute("select tool_name from messages where session_id = ? and id > ? and id < ? and role = 'tool'", (row[1], row[0], nxt or 1 << 60)).fetchall()
        finally:
            db.close()
        return [t[0] for t in rows if t[0]]

    def turn_tool_results(post_id, tries=10):
        """The tool results of the turn of `post_id` (state.db, read-only): the user row of that post, the assistant
        rows after it up to the next user row, the tool_call ids they made, and the tool rows answering those ids:
        [(tool_name, parsed result or the raw text)]. Matched by the turn's own tool_call ids, so a page_text from
        another turn (or a rolling event list) cannot stand in."""
        if not post_id or not os.path.exists(state_db):
            return []
        for _ in range(tries):
            db = sqlite3.connect("file:" + state_db + "?mode=ro", uri=True, timeout=5)
            try:
                row = db.execute("select id, session_id from messages where platform_message_id = ? and role = 'user' order by id desc limit 1", (post_id,)).fetchone()
                if row:
                    nxt = db.execute("select min(id) from messages where session_id = ? and id > ? and role = 'user'", (row[1], row[0])).fetchone()[0] or (1 << 60)
                    ids = set()
                    for (calls,) in db.execute("select tool_calls from messages where session_id = ? and id > ? and id < ? and role = 'assistant' and tool_calls is not null", (row[1], row[0], nxt)):
                        try:
                            for c in json.loads(calls) or []:
                                if isinstance(c, dict) and c.get("id"):
                                    ids.add(c["id"])
                        except ValueError:
                            pass
                    out = []
                    for name, call_id, content in db.execute("select tool_name, tool_call_id, content from messages where session_id = ? and id > ? and id < ? and role = 'tool'", (row[1], row[0], nxt)):
                        if call_id not in ids:
                            continue
                        try:
                            out.append((name, json.loads(content)))
                        except (TypeError, ValueError):
                            out.append((name, content))
                    if out or ids:
                        return out
            finally:
                db.close()
            time.sleep(1.0)
        return []

    def page_text_events():
        return [e for e in events() if e.startswith("page_text")]

    d.remote("close-browser")
    time.sleep(1.0)
    # 0. A clean start: no browsing history.
    d.remote("clear-history")
    run = "?run=%d" % int(time.time())
    article, dynamic = ARTICLE + run, SITE + "/dynamic" + run
    b = browsing()
    r.check("Clear Browsing History empties the device's context (no visits, kept pages or descriptor)",
            not b.get("visits") and not b.get("snapshots") and not b.get("descriptor"), b)

    # 1. "What is this?" after browsing a page in Relay's browser (a link opens it, as a tapped link does; closed with
    # a real tap on ✕).
    d.remote("browse", url=article)
    time.sleep(4.0)
    r.shot("ctx-1a-browser-article.png", "The person browses a review article in Relay's browser", "browse")
    b = browsing()
    visits = b.get("visits") or []
    r.check("the visit is recorded (address, title, driven by the person)",
            visits and visits[-1]["url"].startswith(ARTICLE) and "Lumen" in visits[-1]["title"] and visits[-1]["driver"] == "person", visits[-1:])
    d.tap(52, 104)  # the browser's close button (✕), a real tap
    time.sleep(2.5)
    b = browsing()
    r.check("closing the browser (✕, a real tap) keeps the page's text (snapshot, reason close)",
            any(s["url"].startswith(ARTICLE) and s["reason"] == "close" and s["chars"] > 300 for s in b.get("snapshots") or []), b.get("snapshots"))
    r.check("…and the browser counts as closed", (b.get("descriptor") or {}).get("page", {}).get("state") == "closed", (b.get("descriptor") or {}).get("page"))
    post, replies = ask("what is this?", "1-whats-this")
    ctx = (post.get("props") or {}).get("relay_context") or {}
    page = ctx.get("page") or {}
    r.check("the DM post carries props.relay_context with the page (url, title, closed, the person)",
            page.get("url", "").startswith(ARTICLE) and "Lumen" in page.get("title", "") and page.get("state") == "closed" and page.get("driver") == "person", ctx)
    r.check("the descriptor is at most 2 KB", len(json.dumps(ctx, separators=(",", ":")).encode()) <= 2048, len(json.dumps(ctx)))
    turn1 = api_content(post.get("id"))
    r.check("the turn's api_content (state.db) has the <relay_context> note naming the page",
            turn1 and "<relay_context" in (turn1.get("api_content") or "") and article in turn1["api_content"], ((turn1 or {}).get("api_content") or "")[:600] if turn1 else None)
    final = (replies[-1] if replies else "").lower()
    r.check("the bot answers about that page without being told the URL (Lumen K-7 kettle review)", "lumen" in final or "k-7" in final, replies[-1:] if replies else None)
    r.shot("ctx-1b-chat-whats-this.png", "The DM: “what is this?” and the bot's answer about the page just browsed", "ask")

    # 3. Delta only: a second question with no new browsing.
    post2, replies2 = ask("who wrote it, and what is its one flaw?", "3-delta")
    ctx2 = (post2.get("props") or {}).get("relay_context")
    r.check("a second question with no new browsing carries no relay_context", post2.get("id") and ctx2 is None, ctx2)
    turn2 = api_content(post2.get("id"))
    r.check("…and its turn adds no note (no <relay_context> in api_content)",
            turn2 is not None and "<relay_context" not in (turn2.get("api_content") or ""), ((turn2 or {}).get("api_content") or "")[:300] if turn2 else None)
    final2 = (replies2[-1] if replies2 else "").lower()
    r.check("the bot still answers from the page (Mira Okafor; the hinge)", "okafor" in final2 and "hinge" in final2, replies2[-1:] if replies2 else None)
    r.shot("ctx-3-chat-delta.png", "The second question: no new context attached, the bot answers from the page it read", "ask")
    json.dump({"turn1": turn1, "turn2": turn2}, open(os.path.join(a.shots, "ctx-api-content-delta.json"), "w"), indent=1, ensure_ascii=False)

    # 2. A page built by JavaScript, text selected, minimized: the post says so; the bot reads the live page; then the
    # bot's open reuses the minimized browser.
    d.remote("browse", url=dynamic)
    time.sleep(3.5)
    sel = d.remote("select", text="Kettle $41")
    r.check("the text is selected on the live page", sel.get("ok"), (sel.get("extra") or {}).get("result"))
    r.shot("ctx-2a-dynamic-selected.png", "A page built by JavaScript (prices), “Kettle $41” selected", "select")
    # The bot works on that page (a wait) and the person minimizes it meanwhile: kept minimized for the bot's task
    # (phase 2's rule) until the person writes to the bot — verified here with the real post below.
    # Minimize only once the wait really acts on this browser (the cover is up: executing, the browser known, no
    # hand-over): a minimize while the permission sheet still waits is not during the bot's task, and the command
    # then brings the browser back on top (iOS's rule too). The first version waited for any bar text, which a bar
    # left on an earlier, closed browser satisfied (lead's review run: kept minimized False).
    pending = background(lambda: r.step("wait", {"seconds": 5}, timeout=60))
    acting = {}
    end = time.time() + 30
    while time.time() < end and pending.alive():
        acting = d.state()
        if acting.get("consentVisible"):
            d.remote("allow")
        elif acting.get("runningAction") == "wait" and acting.get("coverVisible"):
            break
        time.sleep(0.3)
    off = bool(getattr(a, "offscreen", False))
    if off:
        # AGENT-OFFSCREEN.md §4: the person's own browsers are never a target while offscreen is on; with no agent
        # page of its own the bot's wait answers no_browser (naming the person's live page in its detail).
        res_wait = pending.join(30) or {}
        r.check("offscreen: the bot's wait does not act on the person's page (no_browser, §4)",
                res_wait.get("error") == "no_browser" and not acting.get("coverVisible"),
                dict({k: acting.get(k) for k in ("runningAction", "coverVisible", "topHosting")}, error=res_wait.get("error")))
    else:
        r.check("the bot's wait acts on the page (the cover is up) before the person minimizes", acting.get("coverVisible"),
                {k: acting.get(k) for k in ("runningAction", "coverVisible", "consentVisible", "topHosting")})
    d.remote("minimize")  # as the person's swipe down (Sheet.dismiss(true))
    pending.join(30)
    time.sleep(1.0)
    st = d.state()
    r.check("the person minimized it while the bot worked on it: kept minimized for the task" if not off else
            "offscreen: the person minimized their own page; it stays minimized",
            (st.get("personMinimized") or off) and st.get("topHosting") == "minimized" and st.get("browsersShown") == 0,
            {k: st.get(k) for k in ("personMinimized", "topHosting", "browsersShown", "browsersMinimized")})
    r.shot("ctx-2b-minimized.png", "The person minimized the browser (it stays in the tab strip)", "minimize")
    b = browsing()
    r.check("minimizing keeps the page (reason minimize) with the selection; the browser counts as minimized",
            b.get("liveState") == "minimized" and any("/dynamic" in s["url"] and s["reason"] == "minimize" and s["selection"] == "Kettle $41" for s in b.get("snapshots") or []), b)
    st = d.state()
    r.check("still minimized when the person writes (nothing brought it back)", st.get("topHosting") == "minimized" and st.get("browsersShown") == 0,
            {k: st.get(k) for k in ("topHosting", "browsersShown", "consentVisible", "runningAction")})
    before = len(page_text_events())
    post3, replies3 = ask("How much is the thing I selected, and which item on that page is the cheapest?", "2-minimized")
    ctx3 = (post3.get("props") or {}).get("relay_context") or {}
    st = d.state()
    r.check("the person's real post to the bot (composer → RelayWrite.createPost) was a new request: no longer kept minimized"
            if not off else "offscreen: the person's post leaves their page minimized (nothing was kept for the bot)",
            not st.get("personMinimized") and (off and st.get("topHosting") == "minimized" or any("a new request from the person" in e for e in st.get("events", []))), (st.get("personMinimized"), [e for e in st.get("events", []) if "request" in e][-2:]))
    r.check("the post says the page is minimized, with the selection",
            (ctx3.get("page") or {}).get("state") == "minimized" and (ctx3.get("page") or {}).get("selection") == "Kettle $41", ctx3)
    turn3 = api_content(post3.get("id"))
    note3 = (turn3 or {}).get("api_content") or ""
    # Hermes (frozen) quotes a selection once per session: a session that heard "Kettle $41" in an earlier run of
    # this suite is not told it again (context.py format_note: selection != told["selection"]).
    told_before = selection_told_before(turn3, "Kettle $41")
    r.check("the turn's note says minimized and quotes the selection (or the session was told it before)",
            turn3 and "minimized" in note3 and ("Kettle $41" in note3 or told_before), {"note": note3[:600], "selection_told_before_in_session": told_before})
    final3 = (replies3[-1] if replies3 else "").lower()
    r.check("the bot answers from the minimized live page ($41; Spoon is the cheapest)", "41" in final3 and "spoon" in final3, replies3[-1:] if replies3 else None)
    # The turn's own tool results in state.db, matched by its tool_call ids (the review: the event list rolls over at 40,
    # so slicing it by an earlier length could miss the read).
    results = turn_tool_results(post3.get("id"))
    live_reads = [res for name, res in results if name == "client_browser_page_text" and isinstance(res, dict) and res.get("source") == "live"]
    snapshots = [res for name, res in results if name == "client_browser_snapshot" and isinstance(res, dict) and res.get("ok")]
    r.check("the bot read the minimized live page (its page_text answered source live, state minimized; or a snapshot of it)",
            any(res.get("state") == "minimized" and "/dynamic" in (res.get("url") or "") for res in live_reads) or bool(snapshots),
            {"tool_results": [(name, {k: res.get(k) for k in ("ok", "source", "state", "url")} if isinstance(res, dict) else str(res)[:80]) for name, res in results]})
    r.shot("ctx-2c-chat-minimized.png", "The DM: the bot answers about the minimized page", "ask")
    st = d.state()
    prompted, res = r.open_page(url=SHOP, answer="allow", timeout=60)
    st2 = d.state()
    r.check("open reuses the minimized browser (it comes back on top; no second browser)" if not off else
            "offscreen: open stages the bot's own page; the person's minimized browser stays minimized (§4)",
            res.get("ok") and (st2.get("placement") == "staged" and st2.get("browsersMinimized") == st.get("browsersMinimized") and not st2.get("browsersShown") if off else
                               st2.get("browsersShown") == 1 and st2.get("browsersMinimized") == 0
                               and any("maximized the minimized browser" in e for e in st2.get("events", []))),
            {"before": {k: st.get(k) for k in ("browsersShown", "browsersMinimized")}, "after": {k: st2.get(k) for k in ("browsersShown", "browsersMinimized")}, "error": res.get("error")})
    r.shot("ctx-2d-open-reused.png", "The bot's open on the minimized browser: the same browser back on top, now on the shop", "open")
    b = browsing()
    r.check("the bot's navigation is recorded as driven by the bot", (b.get("visits") or [{}])[-1].get("driver") == "bot" and (b.get("visits") or [{}])[-1].get("bot"),
            (b.get("visits") or [])[-1:])
    r.step("close", {})
    time.sleep(1.5)

    # 4. The bot app used last: the person opens a bot app from the Apps tab and closes it (real taps), then asks.
    import importlib.util as _ilu
    _spec = _ilu.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    _apps = _ilu.module_from_spec(_spec)
    _spec.loader.exec_module(_apps)
    x = _apps.Apps(r)
    status, listed = r.http("GET", PLUGIN + "/v1/apps?user_id=" + a.user)
    tea = next((y for y in listed.get("apps", []) if y.get("name") == "Tea Timer"), None)
    if not tea:
        status, tea = x.create("tea-timer", "Tea Timer", "🫖", "#34c759")
    tea_id = (tea or {}).get("id")
    status, _ = x.api("POST", f"/{tea_id}/versions", {"files": {"index.html": __import__("base64").b64encode(
        ("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Tea Timer</title>"
         "<body style='font:18px system-ui;padding:80px 20px'><h1>Tea Timer</h1><p>Green tea: 2 min · Black tea: 4 min</p>"
         "<button>Start 3 min</button><!-- run %s --></body>" % run).encode()).decode()}, "message": "context case"})
    x.remote("pull")
    x.remote("tab")
    time.sleep(1.5)
    tile = x.tile("app:" + tea_id) if tea_id else None
    if tile:
        d.tap(tile["frame"]["cx"], tile["frame"]["cy"])  # a real tap on the tile
    time.sleep(3.0)
    st4 = x.state()
    r.check("the person opened the bot app from the Apps tab (a real tap on its tile)", st4.get("openApp") == tea_id, {k: st4.get(k) for k in ("top", "openApp")})
    r.shot("ctx-4a-app-open.png", "The person opens the bot's “Tea Timer” app from the Apps tab", "app")
    ui4 = x.ui()
    if ui4.get("close"):
        d.tap(ui4["close"]["cx"], ui4["close"]["cy"])  # ✕, a real tap
    time.sleep(1.5)
    st4 = x.state()
    b = browsing()
    used = b.get("app") or {}
    r.check("closing it (✕, a real tap) records the app used last (closed)", not st4.get("openApp") and used.get("id") == tea_id and used.get("open") is False, {"open": st4.get("openApp"), "app": used})
    post4, replies4 = ask("what was I just using?", "4-app")
    ctx4 = (post4.get("props") or {}).get("relay_context") or {}
    r.check("the post names the app (relay_context.app: Tea Timer, closed)", (ctx4.get("app") or {}).get("name") == "Tea Timer" and (ctx4.get("app") or {}).get("open") is False, ctx4.get("app"))
    turn4 = api_content(post4.get("id"))
    r.check("the turn's note names the app", turn4 and "Tea Timer" in (turn4.get("api_content") or ""), ((turn4 or {}).get("api_content") or "")[:500] if turn4 else None)
    final4 = (replies4[-1] if replies4 else "").lower()
    r.check("the bot says its name (Tea Timer)", "tea timer" in final4, replies4[-1:] if replies4 else None)
    r.shot("ctx-4b-chat-app.png", "The DM: “what was I just using?” and the bot naming the app", "ask")

    # 5. A shared channel and a DM with a person get no browsing context (the descriptor has news: the shop).
    if ptoken:
        _, pme = r.smoke.http(r.base, ptoken, "GET", "/api/v4/users/me")
        for channel, what in ((a.shared_channel, "a shared channel (sandbox)"), (a.person_dm, "a DM with a person (alice)")):
            open_chat(channel)
            since = int(time.time() * 1000) - 500
            how = type_and_send("(browsing-context test: please ignore)")
            time.sleep(1.5)
            p = latest_post(channel, pme["id"], ptoken, since)
            props = (p or {}).get("props") or {}
            r.check(f"no relay_context in {what}", p is not None and "relay_context" not in props, {"post": (p or {}).get("id"), "props": props, "sent": how})
            transcripts.append({"label": "5-" + channel, "post_id": (p or {}).get("id"), "props": props, "sent": how})
            if channel == a.shared_channel:
                r.shot("ctx-5-shared-channel.png", "A post in a shared channel: no browsing context attached", "post")
        b = browsing()
        r.check("…and those posts told nobody (only the bot's DM is in 'attached')", set((b.get("attached") or {}).keys()) <= {a.channel}, b.get("attached"))
    else:
        r.check("a person token for the shared-channel and DM-with-a-person cases (RELAY_PERSON_MM_TOKEN_FILE)", False)

    # 6. Clear Browsing History from the browser's menu (real taps) and what the next post carries.
    d.remote("browse", url=ARTICLE)
    time.sleep(3.5)
    b = browsing()
    r.check("browsing again is recorded", any(v["url"].startswith(ARTICLE) for v in b.get("visits") or []), b.get("visits"))
    d.tap(695, 104)  # the browser's ⋮
    time.sleep(1.2)
    xml = d.adb("shell", "uiautomator dump /sdcard/relay-ui.xml >/dev/null && cat /sdcard/relay-ui.xml")
    m = re.search(r'text="Clear Browsing History"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    r.shot("ctx-6a-menu.png", "The browser's menu with “Clear Browsing History”", "menu")
    used_menu = m is not None
    if used_menu:
        x1, y1, x2, y2 = map(int, m.groups())
        d.tap((x1 + x2) // 2, (y1 + y2) // 2)
    else:
        print("  the menu item was not found in the view tree: clearing through the debug remote")
        d.remote("clear-history")
    time.sleep(1.0)
    r.shot("ctx-6b-cleared.png", "After Clear Browsing History: the confirmation", "clear")
    b = browsing()
    r.check("Clear Browsing History (the menu, a real tap: %s) empties visits, kept pages and descriptor" % used_menu,
            used_menu and not b.get("visits") and not b.get("snapshots") and not b.get("descriptor"), b)
    hist = (d.remote("context").get("extra") or {}).get("telegramHistory")
    r.check("Telegram's browser history (BrowserHistory) is cleared too", hist == 0, hist)
    d.remote("minimize")
    time.sleep(1.5)
    d.remote("maximize")
    time.sleep(1.5)
    d.remote("close-browser")
    time.sleep(2.0)
    b = browsing()
    r.check("a page open across the clear is not kept again (minimized, restored, closed: nothing)", not b.get("snapshots") and not b.get("visits"), b)
    if off:
        # Offscreen: the bot's open staged its own page (§4), so the person's dynamic page from part 2 is still
        # minimized; page_text reads a live page of the person (measured: "the text of the page the person's
        # browser shows now (minimized)"). Closed here, as offscreen-off's reusing open and close did.
        for _ in range(3):
            st = d.state()
            if not st.get("browsersMinimized") and not st.get("browsersShown"):
                break
            if st.get("browsersMinimized") and not st.get("browsersShown"):
                d.remote("maximize")
                time.sleep(1.5)
            d.remote("close-browser")
            time.sleep(1.5)
    res = r.step("page_text", {}, timeout=30)
    r.check("page_text then has nothing to read (unknown_page)", res.get("error") == "unknown_page", res.get("error"))
    post6, replies6 = ask("Anything new I looked at?", "6-after-clear")
    r.check("the next DM post carries no relay_context", post6.get("id") and "relay_context" not in (post6.get("props") or {}), post6.get("props"))
    r.shot("ctx-6c-chat-after-clear.png", "The DM after the clear: nothing attached", "ask")
    json.dump(transcripts, open(os.path.join(a.shots, "ctx-transcripts.json"), "w"), indent=1, ensure_ascii=False)
    d.adb("shell", "input keyevent KEYCODE_BACK")
    return r.finish("context")
