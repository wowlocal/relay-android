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
        r.check("clicking Teapots picked it", "Picked: Teapots" in (res.get("observation") or "") and "#picked-teapots" in (res.get("url") or ""), res.get("url"))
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
    st = r.wait_state(lambda s: s.get("coverUp") and s.get("runningAction") == "wait", 10)
    r.check("the cover is up while a command runs", st.get("coverVisible") and st.get("coverUp"), {k: st.get(k) for k in ("coverVisible", "coverUp")})
    r.check("the bar offers Take over and Stop while the agent drives", "[Take over]" in st.get("barView", "") and "[Stop" in st.get("barView", ""), st.get("barView"))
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
    bar = (st.get("barRects") or {}).get("bar") or {}
    done = (st.get("barRects") or {}).get("done") or {}
    ime = st.get("imeHeight") or 0
    r.check("the keyboard is up for the page's e-mail field during the hand-over", st.get("keyboardShown"), ime)
    r.check("the bar (and Done) sit above the keyboard", bar and done and bar.get("y", 0) + bar.get("h", 0) <= height - ime and done.get("y", 0) + done.get("h", 0) <= height - ime,
            (bar, ime, height))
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
    pending = background(lambda: r.step("eval", {"purpose": "Read the e-mail field", "code": "return document.getElementById('email').value;"}, timeout=60))
    st = r.wait_state(lambda s: s.get("evalPromptVisible") and s.get("sheetCard"), 20)
    time.sleep(1.2)
    st = d.state()
    card = st.get("sheetCard") or {}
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
    (a real message from the composer), and a hand_over brings it back."""
    a, d = r.a, r.d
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
