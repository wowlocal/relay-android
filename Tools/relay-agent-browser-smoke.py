#!/usr/bin/env python3
"""Scripted agent for Relay for Android's Agent Browser (docs/relay/AGENT-BROWSER.md §5): drives the person's Relay
browser on the emulator through the org.relaychat.browser plugin with a bot token, step by step, and prints each
result. A port of iOS tools/relay-agent-browser-smoke.py: the bot side is the same (REST as agent-browser, contract
v2, --one, --v1); the device side is adb (the DEBUG_AGENT broadcast remote, screencap).

    RELAY_BROWSER_MM_URL=http://127.0.0.1:8065 RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> \\
    Tools/relay-agent-browser-smoke.py --user <person id> --channel <DM id> [--serial emulator-5554] [--shots DIR]

Default mode (the test shop, tools/relay-agent-browser-testpage/index.html served on 127.0.0.1:8893 behind
`adb reverse tcp:8893 tcp:8893`): open the shop (the person's Allow is answered through the debug remote), search for
"mug" (type + Enter), add the first result to the cart, fill the e-mail field, take an annotated screenshot, close.
The page's state is checked through the debug remote's `js` op (the cart line, the e-mail field), never uiautomator.
Device screenshots, the agent's annotated image, smoke-log.json and index.json ([{file, caption, step}]) go to --shots.

--one <action> sends one command and prints its result as JSON (with --args, --id, --timeout).
--v1 drives the plugin with contract v1 (one request held until the result).

--nav: the navigation smoke (tab bar, Activity, Apps button and launcher, composer Apps, the Hub): Tools/relay_nav_smoke.py,
which takes the remaining arguments (--channel, --bot-dm, --person, --other, --serial, --shots, --hub-bot).

--popups (phase 8): sign-in popups with real taps and the agent's click into a popup (Tools/relay_agent_popups.py).

Offscreen (docs/relay/AGENT-OFFSCREEN.md) is on by default since O4: every run turns the debug switch on first (the
app's default; a device may still hold an earlier "off"), keeps the person's own browser open at offscreen.html and
minimized before (it must be untouched after: same load, same address, still minimized; --no-person-page or the modes
that manage the person's browsers themselves skip it), and the person's chat (--dm, default the bot's DM) on top while
the bot works; the bot's pages are staged. Modes that tap the page watch it first (`op=watch`). --offscreen is the
same (kept for older commands). --offscreen-off runs the phases 1-8 behaviour for comparison: the switch off for the
run, back on (the default) at the end.

--context (phase 3) needs the real model: the relaybrowser Hermes profile answers the person in the bot's DM. It sends
real DM posts from Relay's composer (real taps, `adb shell input text`), reads the posts back with REST (the person's
own token for the shared channel and the DM with a person: --person-token-file) and the turns' api_content from the
profile's state.db, read-only. See Tools/relay_agent_modes.py `context`.
"""
import argparse, base64, importlib.util, json, os, subprocess, sys, threading, time, urllib.error, urllib.request, uuid

PLUGIN = "/plugins/org.relaychat.browser"
PACKAGE = "org.relaychat.android.debug"
ADB = os.path.join(os.environ.get("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk")), "platform-tools", "adb")
USE_V1 = False


def http(base, token, method, path, body=None, timeout=30):
    """(status, JSON) of one request to Mattermost; status 0 when it failed."""
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method,
                                 headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read() or b"{}"
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"raw": raw[:300].decode(errors="replace")}
    except Exception as e:
        return 0, {"error": "request_failed", "detail": str(e)[:200]}


def command(base, token, user, channel, action, args=None, timeout=90, cid=None, task=None, task_title=None, root_id=None):
    """One command. v2: POST /v2/commands (waits ≤20 s), then GET ?wait=20 until it ends; every request is short.
    Parallel tasks (plugin 0.9.0): `task`, `task_title`, `root_id` go in the body when given."""
    started = time.time()
    if USE_V1:
        status, out = http(base, token, "POST", PLUGIN + "/v1/commands", {"user_id": user, "channel_id": channel,
                           "action": action, "args": args or {}, "timeout_ms": timeout * 1000}, timeout + 15)
        if status != 200:
            out.setdefault("http", status)
        out["_seconds"] = round(time.time() - started, 2)
        return out
    cid = cid or str(uuid.uuid4())
    body = {"id": cid, "user_id": user, "channel_id": channel, "action": action, "args": args or {},
            "timeout_ms": timeout * 1000}
    if task is not None:
        body["task"] = task
    if task_title is not None:
        body["task_title"] = task_title
    if root_id is not None:
        body["root_id"] = root_id
    status, view = http(base, token, "POST", PLUGIN + "/v2/commands?wait=20", body)
    requests = 1
    while status in (0, 202) or status >= 500:
        if time.time() - started > timeout + 30:
            break
        if status != 202:
            time.sleep(1.0)
            status, view = http(base, token, "POST", PLUGIN + "/v2/commands?wait=20", body)
        else:
            status, view = http(base, token, "GET", PLUGIN + f"/v2/commands/{cid}?wait=20")
        requests += 1
    if status == 200 and view.get("state") == "done":
        out = dict(view.get("result") or {})
    elif status == 200:
        out = {"ok": False, "error": view.get("error"), "detail": view.get("detail")}
    else:
        out = dict(view)
        out.setdefault("ok", False)
        out["http"] = status
    for key in ("warning", "client_contract_version", "client_features", "task_ignored"):
        if key in view:
            out["_" + key] = view[key]
    out.update({"_seconds": round(time.time() - started, 2), "_id": cid, "_state": view.get("state"), "_requests": requests})
    return out


class Device:
    """The emulator through adb: the DEBUG_AGENT remote and screenshots."""

    def __init__(self, serial):
        self.serial = serial
        self.lock = threading.Lock()

    def adb(self, *args, timeout=60, binary=False):
        res = subprocess.run([ADB, "-s", self.serial] + list(args), capture_output=True, timeout=timeout)
        return res.stdout if binary else res.stdout.decode(errors="replace")

    def remote(self, op, wait=25, **extras):
        """One debug-remote op; its answer file (files/relay-agent-<rid>.json) as a dict."""
        rid = uuid.uuid4().hex[:10]
        cmd = ["am", "broadcast", "-a", "org.relaychat.DEBUG_AGENT", "-p", PACKAGE, "--es", "op", op, "--es", "rid", rid]
        for key, value in extras.items():
            cmd += ["--es", key, "'%s'" % str(value).replace("'", "'\\''")]
        with self.lock:
            self.adb("shell", " ".join(cmd))
        end = time.time() + wait
        while time.time() < end:
            raw = self.adb("shell", "run-as %s cat files/relay-agent-%s.json" % (PACKAGE, rid))
            if raw.startswith("{"):
                self.adb("shell", "run-as %s rm -f files/relay-agent-%s.json" % (PACKAGE, rid))
                try:
                    return json.loads(raw)
                except ValueError:
                    return {"ok": False, "error": "bad answer: " + raw[:200]}
            time.sleep(0.25)
        return {"ok": False, "error": "no answer from the debug remote (op %s)" % op}

    def js(self, code, which="top"):
        """The value of an async function body in the page world of the browser on top (or the minimized one)."""
        r = self.remote("js", code=code, which=which)
        res = (r.get("extra") or {}).get("result") or {}
        return res.get("value") if res.get("ok") else {"error": res.get("error") or r.get("error")}

    def screenshot(self, path):
        png = self.adb("exec-out", "screencap", "-p", binary=True, timeout=30)
        with open(path, "wb") as f:
            f.write(png)
        print("  screenshot:", path)

    def state(self):
        return self.remote("state").get("extra") or {}

    def ui(self):
        return self.remote("ui").get("extra") or {}

    def tap(self, x, y):
        """A real finger (InputDispatcher), at display px."""
        self.adb("shell", "input tap %d %d" % (x, y))

    def long_press(self, x, y, ms=800):
        """A real touch and hold: `input swipe x y x y ms`."""
        self.adb("shell", "input swipe %d %d %d %d %d" % (x, y, x, y, ms))

    def tap_rect(self, rect):
        self.tap(rect["cx"], rect["cy"])

    def launch(self):
        self.adb("shell", "am start -W -n %s/org.telegram.messenger.DefaultIcon" % PACKAGE)

    def force_stop(self):
        self.adb("shell", "am force-stop " + PACKAGE)

    def relaunch(self, settle=6.0):
        self.force_stop()
        time.sleep(1.0)
        self.launch()
        time.sleep(settle)

    def pids(self):
        """(the app's pid, its WebView renderer pids)."""
        app = self.adb("shell", "pidof " + PACKAGE).strip()
        rows = self.adb("shell", "ps -A -o PID,PPID,NAME").splitlines()
        renderers = [r.split()[0] for r in rows if "sandboxed_process" in r or ":webview" in r.lower()]
        return app, renderers

    def su(self, cmd):
        """A root shell command (google_apis image: `su 0`; no adbd restart, so the adb reverses stay)."""
        return self.adb("shell", "su 0 " + cmd)


class ConsentAnswerer:
    """Answers the permission prompt as the person would (debug remote `allow`), while a step runs."""

    def __init__(self, device, answer="allow", shots=None, index=None):
        self.device, self.answer, self.shots, self.index = device, answer, shots, index
        self.stop = threading.Event()
        self.answered = 0
        self.thread = threading.Thread(target=self.run, daemon=True)

    def run(self):
        while not self.stop.is_set():
            state = self.device.remote("state", wait=10).get("extra") or {}
            if state.get("consentVisible"):
                if self.shots and self.answered == 0:
                    time.sleep(0.8)
                    path = os.path.join(self.shots, "consent-sheet.png")
                    self.device.screenshot(path)
                    self.index.append({"file": "consent-sheet.png", "caption": "The permission sheet: " + state.get("consentPrompt", "").replace("\n", " ")[:160], "step": "open"})
                r = self.device.remote(self.answer)
                print("  person:", self.answer, "->", r.get("ok"))
                self.answered += 1
            time.sleep(0.5)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.stop.set()
        self.thread.join(15)


def find(observation, needle):
    for line in (observation or "").splitlines():
        line = line.lstrip("*")
        if line.startswith("[") and needle.lower() in line.lower():
            return int(line[1:line.index("]")])
    return None


def token_from_env():
    if os.environ.get("RELAY_BROWSER_MM_TOKEN"):
        return os.environ["RELAY_BROWSER_MM_TOKEN"]
    path = os.environ.get("RELAY_BROWSER_MM_TOKEN_FILE")
    if path:
        return open(path).read().strip()
    raise SystemExit("set RELAY_BROWSER_MM_TOKEN or RELAY_BROWSER_MM_TOKEN_FILE")


def main():
    if "--nav" in sys.argv[1:]:
        # The navigation smoke (docs relay-nav-activity-hub.md §6): Tools/relay_nav_smoke.py with the other arguments.
        spec = importlib.util.spec_from_file_location("relay_nav_smoke", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_nav_smoke.py"))
        nav = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(nav)
        sys.exit(nav.main([x for x in sys.argv[1:] if x != "--nav"]))
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--serial", default=os.environ.get("RELAY_SERIAL", "emulator-5554"))
    ap.add_argument("--page", default="http://127.0.0.1:8893/index.html")
    ap.add_argument("--shots", default=".")
    ap.add_argument("--keep-open", action="store_true")
    ap.add_argument("--v1", action="store_true", help="use contract v1 (one held request per command)")
    ap.add_argument("--one", help="send one command (action) and print its result as JSON (with --args, --id)")
    ap.add_argument("--args", default="{}", help="--one: the args as JSON")
    ap.add_argument("--id", help="--one: the command id")
    ap.add_argument("--timeout", type=int, default=90, help="--one: the command's timeout in seconds")
    ap.add_argument("--save-image", help="--one: write image_base64 there")
    # Phase 2 (person UX), Tools/relay_agent_modes.py.
    ap.add_argument("--extras", action="store_true", help="editors, hover menu, carousel, the cover and its hint (real tap), Take over / Give back")
    ap.add_argument("--permissions", action="store_true", help="Always Allow (real touch and hold), close, relaunch, trusted eval, Stop, Stop and Forget")
    ap.add_argument("--eval", action="store_true", help="eval: the code sheet (real taps), site grants, timeout, throw, cut values, strict CSP, origin re-check, page_frozen")
    ap.add_argument("--all-sites", action="store_true", help="--eval: the server's EvalAllowedSites is * (case 4 asks)")
    ap.add_argument("--durability", action="store_true", help="consent after Stop, hand-over, reconnects, a killed bot, cancels, the watchdog (HOME, SIGSTOP), relaunches")
    ap.add_argument("--http-auth", action="store_true", help="the HTTP sign-in dialog (Basic auth on the Android test server)")
    ap.add_argument("--auth-port", type=int, default=8896, help="--http-auth: the port of Tools/relay-agent-testpage/serve.py (started if needed)")
    ap.add_argument("--real-site", action="store_true", help="--http-auth: also the-internet.herokuapp.com/basic_auth")
    ap.add_argument("--keyboard", action="store_true", help="sheets never under the keyboard, the draft kept, the bar above the keyboard")
    ap.add_argument("--tablet", action="store_true", help="--keyboard: the display is at its own size (wm size reset): dialog hosting")
    ap.add_argument("--task", help="--one: the command's task id (parallel tasks, plugin 0.9.0)")
    ap.add_argument("--tasks", action="store_true", help="parallel tasks: the design's cases 1-21 (Tools/relay_agent_tasks.py; RELAY_TASKS_CASES=1,2 runs some)")
    ap.add_argument("--task-title", help="--one: the command's task_title")
    ap.add_argument("--renderer", action="store_true", help="O4: the shared renderer's recovery ladder (alone: no terminate; with the person's pages: terminate as the last rung, their pages show Reload; real taps)")
    ap.add_argument("--minimized", action="store_true", help="the minimized-browser rules: kept minimized for the task, a DM to the bot, hand_over")
    # Phase 3 (browsing context), Tools/relay_agent_modes.py.
    ap.add_argument("--context", action="store_true", help="browsing context with the real model: DM posts from Relay's composer after browsing, page_text, Clear Browsing History")
    ap.add_argument("--state-db", help="--context: the bot's Hermes state.db, read-only (default ~/.hermes/profiles/relaybrowser/state.db)")
    ap.add_argument("--person-token-file", help="--context: the person's own token (their posts in a shared channel and a DM with a person); else RELAY_PERSON_MM_TOKEN_FILE")
    ap.add_argument("--shared-channel", default="o7iiycoyqtdq5gmtux7cp4fz1w", help="--context: a shared channel the person is in (default: sandbox)")
    ap.add_argument("--person-dm", default="jg4wm9pjr7nhjde1j1x5r1s7qw", help="--context: the person's DM with another person (default: bob and alice)")
    # Phase 4 (bot apps), Tools/relay_agent_apps.py.
    ap.add_argument("--relevance", action="store_true", help="the widget relevance engine (Tools/relay_agent_relevance.py): a bot app with a compiled relevance.lock.json, the tab's composition (promoted, Hidden for now), the engine's clock, pins, snoozes, Show Less, Suggestions on Top, events to and from the plugin")
    ap.add_argument("--apps", action="store_true", help="bot apps: create/push/report/open, the agent on an app, reload, data, rollback, rename, Reset Data, storage, offline, the Browser tile, delete (real taps)")
    # Phases 5 and 6 (native helpers, relay.agent), Tools/relay_agent_native.py.
    ap.add_argument("--native-helpers", action="store_true", help="relay.fetch / relay.browse from a bot app, the Browser tile, real sign-ins (no model)")
    ap.add_argument("--agent", action="store_true", help="relay.agent against the relaybrowser profile's live worker: tools, call, ask, into, cache, tells, the outbox, presence wakes, §8.1 (not app_worker: false)")
    # Phase 7 (widgets, the scroll benchmark), Tools/relay_agent_widgets.py.
    ap.add_argument("--widget-only", dest="widget_only", action="store_true", help="widget-only apps (relay.json page: false) and opens: false (§20; 24/24 on emulator-5554, 2026-12-04)")
    ap.add_argument("--layout", action="store_true", help="the Apps tab's layout (docs relay-apps-layout.md): no widget labels, a widget tap expands in place (card), collapse by dim / Back / swipe, full screen from the card, the bot's layout (PUT /v1/layout), Move to Top, a new revision, open_mode (plugin 0.12.0; real taps)")
    ap.add_argument("--icon-hidden", dest="icon_hidden", action="store_true", help="hidden app icons: relay.json show_icon false, the bot's record (PATCH show_icon), Hide Icon / Show Icon, the icon back with no widget (§21; plugin 0.9.3)")
    ap.add_argument("--widgets", action="store_true", help="widgets: relay.json, the tab, app_report widgets + contact sheet, data, interactive (real taps), the morph, Size/Remove/Show, snapshots, renderer kill, policies, versions")
    ap.add_argument("--scrollbench", choices=["quick", "full", "smoke"], help="the DEBUG scroll benchmark on the device (apps do=scrollbench), its results and the posted report")
    # Phase 8 (sign-in popups), Tools/relay_agent_popups.py.
    ap.add_argument("--popups", action="store_true", help="sign-in popups: popup, blank-first, written, post, cookies, closed (Back), redirect (real taps), the agent's click into a popup and back, a hand-over on a popup")
    ap.add_argument("--popup-cases", help="--popups: only these cases (comma list)")
    # Offscreen O1 (docs/relay/AGENT-OFFSCREEN.md §10.3).
    ap.add_argument("--offscreen", action="store_true", help="(the default since O4) offscreen on: the bot's pages are staged, the person's chat stays on top, the person's own browser is untouched")
    ap.add_argument("--offscreen-off", action="store_true", help="the phases 1-8 behaviour for comparison: offscreen off for the run, back on (the default) at the end")
    ap.add_argument("--no-person-page", action="store_true", help="offscreen: no minimized browser of the person's own kept during the run")
    ap.add_argument("--dm", help="--offscreen: the chat the person keeps open (default --channel)")
    ap.add_argument("--person-page", default="http://127.0.0.1:8899/offscreen.html?person=1", help="--offscreen: the person's own minimized browser")
    # Offscreen O2/O3 (docs/relay/AGENT-OFFSCREEN.md §10.2): Tools/relay_agent_o2o3.py.
    ap.add_argument("--o2", action="store_true", help="with --offscreen: 1-5b with real taps on the cards, the pill, the request card and the notification (I can't via the features override against 0.8.1)")
    ap.add_argument("--card-placement", action="store_true", help="O4: where the request card sits (no index: bottom; ring top half: bottom; ring bottom half: top), the keyboard, the fold; real taps")
    ap.add_argument("--background", action="store_true", help="with --offscreen: §7, commands claimed in the background with the run's service, none without; no presence from the background")
    a = ap.parse_args()
    # O4: offscreen is the default; --offscreen-off is the comparison run.
    a.offscreen = not a.offscreen_off
    global USE_V1
    USE_V1 = a.v1
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), token_from_env()
    if a.one:
        res = command(base, token, a.user, a.channel, a.one, json.loads(a.args), a.timeout, a.id, task=a.task, task_title=a.task_title)
        image = res.pop("image_base64", None)
        if image and a.save_image:
            open(a.save_image, "wb").write(base64.b64decode(image))
            res["image_saved"] = a.save_image
        print(json.dumps(res))
        return
    os.makedirs(a.shots, exist_ok=True)
    device = Device(a.serial)
    # --popups and --context open and close the person's own browsers themselves (their person cases): no extra one
    # kept there (--context's Clear Browsing History and closes would fail "untouched" by construction).
    person = None
    if a.offscreen:
        # No kept page of the person's where the mode relaunches the app (--permissions, --durability, --widgets, --agent: a minimized tab does not survive the
        # process: "untouched" would fail by construction) or opens and minimizes the person's own browsers itself
        # (--apps, --native-helpers: the Browser tile; the end check reads the last minimized browser).
        person = offscreen_begin(device, a, keep_person_page=not (a.tasks or a.popups or a.context or a.renderer or a.permissions or a.durability or a.widgets or a.widget_only or a.icon_hidden or a.layout or a.agent or a.card_placement or a.apps or a.relevance or a.native_helpers or a.no_person_page))
    else:
        print("offscreen (comparison run):", device.remote("offscreen", on="0").get("extra"))
    failed_count_end = 0
    try:
        failed_count = run_all(a, device, base, token)
    finally:
        if a.offscreen:
            failed_count_end = offscreen_end(device, a, person)
        else:
            print("offscreen back to the default:", device.remote("offscreen", on="1").get("extra"))
    failed_count += failed_count_end
    sys.exit(1 if failed_count else 0)


def offscreen_begin(device, a, keep_person_page=True):
    """Offscreen on; the person's own browser at --person-page, minimized; their chat on top."""
    print("offscreen:", device.remote("offscreen", on="1").get("extra"))
    device.remote("stage-close")
    if not keep_person_page:
        device.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PACKAGE, a.dm or a.channel))
        time.sleep(2.5)
        return None
    device.remote("browse", url=a.person_page)
    time.sleep(4)
    before = device.js("return window.probeViewport ? probeViewport() : location.href", which="top")
    device.remote("minimize")
    time.sleep(1.5)
    device.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PACKAGE, a.dm or a.channel))
    time.sleep(2.5)
    st = device.remote("state").get("extra") or {}
    print("person's browser:", before, "minimized:", st.get("browsersMinimized"))
    return {"before": before, "minimized": st.get("browsersMinimized")}


def offscreen_end(device, a, person):
    """The person's own browser untouched (same load, address, still minimized); offscreen stays on (the default since
    O4). Failed count."""
    if person is None:
        device.remote("stage-close")
        close_leftover_browsers(device)
        return 0
    st = device.remote("state").get("extra") or {}
    after = device.js("return window.probeViewport ? probeViewport() : location.href", which="minimized")
    b = (person or {}).get("before")
    ok = isinstance(b, dict) and isinstance(after, dict) and after.get("loadId") == b.get("loadId") \
        and st.get("browsersMinimized", 0) >= 1 and (person or {}).get("minimized", 0) >= 1
    stopped = [p for p in ((st.get("pageStopped") or {}).get("pages") or []) if p.get("url") == a.person_page]
    rec = st.get("rendererRecovery") or {}
    if not ok and stopped and rec.get("terminated") and st.get("browsersMinimized", 0) >= 1:
        # O4: the run froze the shared renderer on purpose (--eval's `while (true) {}`) and the ladder ended with the
        # terminate: the person's page must be kept (still minimized) with "This page stopped" and Reload, and a real
        # tap on Reload must load it again.
        print("  PASS offscreen: the person's own browser was kept (still minimized) and shows \"This page stopped\" after the run's last-resort terminate",
              {"ladder": rec.get("steps")})
        device.remote("maximize")
        time.sleep(2.0)
        st2 = device.remote("state").get("extra") or {}
        on = [p for p in ((st2.get("pageStopped") or {}).get("pages") or []) if p.get("onScreen") and p.get("reloadRect")]
        if on:
            device.screenshot(os.path.join(a.shots, "person-page-stopped.png"))
            merge_index(a.shots, [{"file": "person-page-stopped.png", "caption": "The person's own page after the agent's stuck page forced a terminate of the shared renderer: \"This page stopped\" with Reload", "step": "end"}])
            device.tap_rect(on[0]["reloadRect"])
            time.sleep(4)
        again = device.js("return window.probeViewport ? probeViewport() : location.href", which="top")
        ok = bool(on) and isinstance(again, dict) and again.get("loadId") != b.get("loadId") and \
            a.person_page in str(device.js("return location.href", which="top"))
        print(("  PASS " if ok else "  FAIL ") + "offscreen: Reload (a real tap) loaded the person's page again (same address, a new load)", {"after": again})
    else:
        print(("  PASS " if ok else "  FAIL ") + "offscreen: the person's own browser is untouched (same load, still minimized)",
              {"before": b, "after": after, "minimized": st.get("browsersMinimized")})
    comp = device.remote("composer").get("extra") or {}
    print("offscreen: chat on top at the end:", bool(comp.get("field")), comp.get("dialogId"))
    device.remote("stage-close")
    close_leftover_browsers(device)
    return 0 if ok else 1


def close_leftover_browsers(device):
    """Leave no browser behind: the next suite counts browsers (measured: a kept one made popups' "nothing shown" 1)."""
    for _ in range(4):
        st = device.remote("state").get("extra") or {}
        if not st.get("browsersShown") and not st.get("browsersMinimized"):
            break
        if st.get("browsersMinimized") and not st.get("browsersShown"):
            device.remote("maximize")
            time.sleep(1.5)
        device.remote("close-browser")
        time.sleep(1.5)


def run_all(a, device, base, token):
    modes = [m for m in ("extras", "permissions", "eval", "durability", "http_auth", "keyboard", "minimized", "renderer", "context", "apps", "native_helpers", "agent", "widgets", "widget_only", "icon_hidden", "layout", "scrollbench", "popups", "o2", "background", "card_placement", "tasks", "relevance") if getattr(a, m)]
    if modes:
        spec = importlib.util.spec_from_file_location("relay_agent_modes", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_modes.py"))
        mods = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mods)
        failed = []
        apps_spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
        apps_mod = importlib.util.module_from_spec(apps_spec)
        apps_spec.loader.exec_module(apps_mod)
        native_spec = importlib.util.spec_from_file_location("relay_agent_native", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_native.py"))
        native_mod = importlib.util.module_from_spec(native_spec)
        native_spec.loader.exec_module(native_mod)
        widgets_spec = importlib.util.spec_from_file_location("relay_agent_widgets", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_widgets.py"))
        widgets_mod = importlib.util.module_from_spec(widgets_spec)
        widgets_spec.loader.exec_module(widgets_mod)
        for m in modes:
            run = mods.Run(a, sys.modules[__name__], device, base, token)
            if m == "widgets":
                failed += widgets_mod.widgets(run)
                continue
            if m == "scrollbench":
                failed += widgets_mod.scrollbench(run, a.scrollbench)
                continue
            if m == "widget_only":
                failed += widgets_mod.widget_only(run)
                continue
            if m == "icon_hidden":
                failed += widgets_mod.icon_hidden(run)
                continue
            if m == "layout":
                failed += widgets_mod.layout(run)
                continue
            if m == "relevance":
                rel_spec = importlib.util.spec_from_file_location("relay_agent_relevance", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_relevance.py"))
                rel_mod = importlib.util.module_from_spec(rel_spec)
                rel_spec.loader.exec_module(rel_mod)
                failed += rel_mod.relevance(run)
                continue
            if m == "tasks":
                sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
                tasks_spec = importlib.util.spec_from_file_location("relay_agent_tasks", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_tasks.py"))
                tasks_mod = importlib.util.module_from_spec(tasks_spec)
                tasks_spec.loader.exec_module(tasks_mod)
                failed += tasks_mod.tasks(run)
                continue
            if m == "popups":
                popups_spec = importlib.util.spec_from_file_location("relay_agent_popups", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_popups.py"))
                popups_mod = importlib.util.module_from_spec(popups_spec)
                popups_spec.loader.exec_module(popups_mod)
                failed += popups_mod.popups(run, a.popup_cases)
                continue
            if m in ("o2", "background", "card_placement") or (m == "keyboard" and a.offscreen):
                sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
                o23_spec = importlib.util.spec_from_file_location("relay_agent_o2o3", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_o2o3.py"))
                o23 = importlib.util.module_from_spec(o23_spec)
                o23_spec.loader.exec_module(o23)
                failed += (o23.offscreen_o2 if m == "o2" else o23.background_mode if m == "background"
                           else o23.card_placement if m == "card_placement" else o23.keyboard_offscreen)(run)
                continue
            fn = (mods.eval_mode if m == "eval" else apps_mod.apps if m == "apps" else native_mod.native_helpers if m == "native_helpers"
                  else native_mod.agent if m == "agent" else getattr(mods, m))
            failed += fn(run)
        return len(failed)
    log, index, checks = [], [], []

    def check(label, ok, detail=""):
        checks.append({"check": label, "ok": bool(ok), "detail": detail})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + str(detail) if detail else ""))

    def shot(name, caption, step):
        path = os.path.join(a.shots, name)
        time.sleep(0.6)
        device.screenshot(path)
        index.append({"file": name, "caption": caption, "step": step})

    def step(action, args=None, timeout=90, cid=None):
        res = command(base, token, a.user, a.channel, action, args, timeout, cid)
        image = res.pop("image_base64", None)
        if image:
            name = f"step{len(log) + 1}-{action}.jpg"
            open(os.path.join(a.shots, name), "wb").write(base64.b64decode(image))
            res["image_saved"] = name
            index.append({"file": name, "caption": f"The agent's {action} image ({json.dumps(args or {})})", "step": action})
        log.append({"action": action, "args": args, "result": res})
        print(f"\n=== {action} {json.dumps(args or {})[:200]} -> ok={res.get('ok')} ({res['_seconds']}s)")
        print(res.get("outcome") or res.get("detail") or res.get("error"))
        if res.get("observation"):
            print(res["observation"][:1200])
        return res

    state = device.remote("state").get("extra") or {}
    print("device:", state.get("deviceId"), "foreground:", state.get("appActive"), "selected:", state.get("selectedAccount"))
    with ConsentAnswerer(device, shots=a.shots, index=index) as person:
        r = step("open", {"url": a.page}, timeout=120)
    check("open loads the shop", r.get("ok") and "Test Shop" in (r.get("title") or ""), r.get("outcome"))
    check("the person was asked once and allowed", person.answered == 1, person.answered)
    if not r.get("ok"):
        json.dump(log, open(os.path.join(a.shots, "smoke-log.json"), "w"), indent=1, ensure_ascii=False)
        return 1
    state = device.remote("state").get("extra") or {}
    check("the bar shows who drives", "is using this page" in (state.get("barView") or ""), state.get("barView"))
    if a.offscreen:
        comp = device.remote("composer").get("extra") or {}
        check("offscreen: the shop is staged, the person's chat stays on top",
              state.get("hosting") == "staged" and state.get("placement") == "staged" and bool(comp.get("field")), (state.get("hosting"), comp.get("dialogId")))
        shot("01-open-staged-chat.png", "offscreen: the bot opened the test shop on the stage; the person's chat stays on top", "open")
    else:
        check("hosting reported", state.get("hosting") in ("activity", "dialog"), state.get("hosting"))
        shot("01-open-bar.png", "open: the test shop in Relay's in-app browser with the agent bar (" + str(state.get("hosting")) + " hosting)", "open")
    q = find(r.get("observation"), "search products") or find(r.get("observation"), "type=search")
    r = step("type", {"index": q, "text": "mug", "submit": True})
    check("type + Enter searched", r.get("ok") and "Blue mug" in (r.get("observation") or ""), r.get("outcome"))
    check("the receipt names the new elements", "new element" in (r.get("outcome") or ""), r.get("outcome"))
    add = find(r.get("observation"), "add to cart")
    r = step("click", {"index": add})
    cart = device.js("return document.getElementById('cart').textContent")
    check("click added the first mug to the cart (page state via js)", cart == "Cart: Blue mug", cart)
    shot("02-added-to-cart.png", ("offscreen: the person's chat while the bot added a mug to the cart (cart: %s)" if a.offscreen else "click: 'Add to cart' tapped, the cart line says %s") % cart, "click")
    if a.offscreen:
        device.remote("watch")
        time.sleep(1.5)
        shot("02b-watched.png", "offscreen: the person tapped to watch: the same page (cart: %s), no reload" % cart, "watch")
        again = device.js("return document.getElementById('cart').textContent")
        check("offscreen: watched, the page kept its state (no reload)", again == cart, again)
        device.remote("unwatch")
        time.sleep(1.2)
        shot("02c-unwatched.png", "offscreen: unwatched: back to the chat; the bot goes on", "unwatch")
    r = step("snapshot", {"full": True})
    email = find(r.get("observation"), "email")
    check("the full snapshot lists the e-mail field", email is not None)
    if email is not None:
        r = step("type", {"index": email, "text": "agent@example.com"})
        value = device.js("return document.getElementById('email').value")
        check("the e-mail field holds the text (page state via js)", value == "agent@example.com", value)
    r = step("screenshot", {"annotate": True})
    check("annotated screenshot returned an image", bool(r.get("image_saved")), r.get("outcome"))
    marks = device.js("return document.querySelectorAll('#__gep_overlay div').length")
    check("the marks were taken off the page after the screenshot", marks == 0, marks)
    if not a.keep_open:
        r = step("close")
        check("close", r.get("ok"), r.get("outcome"))
        time.sleep(1.0)
        state = device.remote("state").get("extra") or {}
        if a.offscreen:
            entries = (state.get("stage") or {}).get("entries")
            check("no agent page after close", not state.get("browserOpen") and not entries, entries)
        else:
            check("no browser after close", not state.get("browserOpen") and state.get("topHosting") == "none", state.get("topHosting"))
        shot("03-closed.png", "close: the browser is gone, back to the chat", "close")
    json.dump(log, open(os.path.join(a.shots, "smoke-log.json"), "w"), indent=1, ensure_ascii=False)
    json.dump(checks, open(os.path.join(a.shots, "smoke-checks.json"), "w"), indent=1, ensure_ascii=False)
    merge_index(a.shots, index)
    failed = [c for c in checks if not c["ok"]]
    print(f"\n{len(checks) - len(failed)}/{len(checks)} checks passed; log: {os.path.join(a.shots, 'smoke-log.json')}")
    return len(failed)


def merge_index(shots, entries):
    path = os.path.join(shots, "index.json")
    existing = []
    if os.path.exists(path):
        try:
            existing = json.load(open(path))
        except ValueError:
            existing = []
    names = {e["file"] for e in entries}
    existing = [e for e in existing if e.get("file") not in names] + entries
    json.dump(existing, open(path, "w"), indent=1, ensure_ascii=False)


if __name__ == "__main__":
    main()
