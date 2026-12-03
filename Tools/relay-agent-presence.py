#!/usr/bin/env python3
"""Offscreen O2 (presence) and O3 (keep-awake) on a device, without a bot (docs/relay/AGENT-OFFSCREEN.md §5, §6,
"Offscreen O2-O3 as built"): the agent page is staged with the debug remote (`stage-open`) and a bot's run is
simulated on the session (`sim`: nothing is posted to the plugin); the person's side is real: `adb shell input tap`
and touch-and-hold on the pill, the cards, the request card, the bar's ⌄ and the notification's Stop; holds are read
from the system (`dumpsys power`, `dumpsys activity services`, `dumpsys window`, `dumpsys notification`) as well as
from the debug state.

    Tools/relay-agent-presence.py o2 --serial emulator-5554 --dm <DM channel id> --shots DIR
    Tools/relay-agent-presence.py keep-awake --serial emulator-5554 --dm <DM> --shots DIR [--sleep-s 60] [--only a,b]
    Tools/relay-agent-presence.py fgs-matrix --serial <serial> [--dm <DM>] --shots DIR      # API 35 and API 36
    Tools/relay-agent-presence.py selfcheck                                                  # offline

Needs Tools/relay-agent-testpage/serve.py on --page-port (default 8898) with `adb reverse` of it (keepawake.html and
its /ping log), and offscreen.html on 8899 for the focus checks. Restores every setting it changes. Writes
<mode>-results.json and index.json ([{file, caption, step}]) to --shots.
"""
import argparse, importlib.util, json, os, re, subprocess, sys, time, urllib.request
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
PKG = smoke.PACKAGE
SERVICE = PKG + "/org.telegram.relay.agent.RelayAgentService"


class Run:
    def __init__(self, a, mode):
        self.a, self.mode = a, mode
        self.d = smoke.Device(a.serial)
        self.checks, self.index, self.data = [], [], {}
        self.restore = []
        os.makedirs(a.shots, exist_ok=True)

    # MARK: reporting

    def check(self, label, ok, detail=""):
        self.checks.append({"check": label, "ok": bool(ok), "detail": detail})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + json.dumps(detail, ensure_ascii=False)[:500] if detail != "" else ""))
        return bool(ok)

    def shot(self, name, caption, step, settle=0.6):
        time.sleep(settle)
        self.d.screenshot(os.path.join(self.a.shots, name))
        self.index.append({"file": name, "caption": caption, "step": step})

    def finish(self):
        for undo in reversed(self.restore):
            try:
                undo()
            except Exception as e:
                print("  restore failed:", e)
        json.dump({"checks": self.checks, "data": self.data}, open(os.path.join(self.a.shots, "%s-results-%s.json" % (self.mode, self.a.serial)), "w"),
                  indent=1, ensure_ascii=False)
        smoke.merge_index(self.a.shots, self.index)
        failed = [c for c in self.checks if not c["ok"]]
        print("\n%s: %d/%d checks passed" % (self.mode, len(self.checks) - len(failed), len(self.checks)))
        return failed

    # MARK: the remote and the system

    def remote(self, op, **kw):
        r = self.d.remote(op, **kw)
        if not r.get("ok"):
            print("  remote", op, "->", r.get("error"), json.dumps(r.get("extra") or {})[:200])
        return r

    def state(self):
        return self.d.remote("state").get("extra") or {}

    def ka(self):
        return (self.d.remote("keep-awake").get("extra") or {}).get("keepAwake") or {}

    def pv(self):
        return (self.d.remote("presence").get("extra") or {}).get("presenceViews") or {}

    def system(self):
        """What the system holds for Relay now: the wake lock, the service, the window's KEEP_SCREEN_ON, notifications."""
        power = self.d.adb("shell", "dumpsys power")
        wl = bool(re.search(r"PARTIAL_WAKE_LOCK\s+'relay:agent'", power))
        svc = self.d.adb("shell", "dumpsys activity services " + PKG)
        fgs = "RelayAgentService" in svc and bool(re.search(r"RelayAgentService[\s\S]*?isForeground=true", svc))
        win = self.d.adb("shell", "dumpsys window windows")
        keep = False
        for block in re.split(r"\n  Window #", win):
            if PKG + "/" in block.split("\n")[0] and "BASE_APPLICATION" in block:
                m = re.search(r"fl=([A-Z_ ]+)", block)
                keep = keep or bool(m and "KEEP_SCREEN_ON" in m.group(1))
        notif = self.d.adb("shell", "dumpsys notification --noredact")
        channels = sorted(set(re.findall(r"pkg=" + re.escape(PKG) + r"[^\n]*?channel=(relay_agent_\w+)", notif)))
        if not channels:
            channels = sorted(set(c for c in re.findall(r"channel=(relay_agent_\w+)", notif)))
        alive = self.d.adb("shell", "pidof " + PKG).strip()
        return {"wakeLock": wl, "service": fgs, "keepScreenOn": keep, "channels": channels, "pid": alive}

    def nothing_held(self, label):
        s = self.system()
        k = self.ka()
        ok = not s["wakeLock"] and not s["service"] and not s["keepScreenOn"] and k.get("state") == "IDLE" and k.get("effectiveInvariant") == "ok" \
            and k.get("invariant") == "ok" and not k.get("forceVisiblePages")
        return self.check(label + ": nothing held (system and state)", ok, {"system": s, "state": k.get("state"), "reason": k.get("reason"),
                                                                              "invariant": k.get("invariant"), "effective": k.get("effectiveInvariant")})

    def working_held(self, label):
        s = self.system()
        k = self.ka()
        ok = s["wakeLock"] and s["service"] and s["keepScreenOn"] and k.get("state") == "WORKING" and k.get("screenOn") and k.get("forceVisiblePages")
        return self.check(label + ": WORKING holds the screen (view flag in the window), the wake lock, the service, forceVisible", ok,
                          {"system": s, "state": k.get("state"), "screenOn": k.get("screenOn"), "fv": k.get("forceVisiblePages")})

    def wait(self, pred, seconds=10.0, step=0.5):
        end = time.time() + seconds
        v = None
        while time.time() < end:
            v = pred()
            if v:
                return v
            time.sleep(step)
        return v

    # MARK: the person's screen

    def open_dm(self):
        self.d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, self.a.dm))
        time.sleep(2.5)

    def ime_shown(self):
        return "isOnScreen=true" in self.d.adb("shell", "dumpsys window InputMethod")

    def composer(self):
        return self.d.remote("composer").get("extra") or {}

    def focus_composer(self):
        c = self.composer()
        if c.get("field"):
            self.d.tap(c["field"]["cx"], c["field"]["cy"])
            time.sleep(1.5)
        return self.ime_shown()

    def hide_keyboard(self):
        if self.ime_shown():
            self.d.adb("shell", "input keyevent BACK")
            time.sleep(1.0)

    def chat_list(self):
        self.hide_keyboard()
        if self.composer().get("field"):
            self.d.adb("shell", "input keyevent BACK")
            time.sleep(1.5)

    def fresh_page(self, pid):
        """offscreen on, the agent page staged at keepawake.html?id=<pid>, a simulated run working on it."""
        self.remote("offscreen", on="1")
        self.remote("stage-close")
        time.sleep(0.5)
        self.remote("stage-open", url="http://127.0.0.1:%d/keepawake.html?id=%s" % (self.a.page_port, pid))
        time.sleep(3)
        return self.remote("sim", what="run", bot=self.a.bot, url="http://127.0.0.1:%d/keepawake.html" % self.a.page_port)

    def tap_rect(self, rect):
        self.d.tap(rect["cx"], rect["cy"])

    def dump(self):
        self.d.adb("shell", "uiautomator dump /sdcard/relay-shade.xml")
        xml = self.d.adb("shell", "cat /sdcard/relay-shade.xml")
        self.d.adb("shell", "rm -f /sdcard/relay-shade.xml")
        try:
            return ET.fromstring(xml[xml.index("<?xml"):] if "<?xml" in xml else xml)
        except Exception:
            return None

    def find(self, root, pred):
        if root is None:
            return None
        for node in root.iter("node"):
            if node.get("package") == "com.android.systemui" and pred((node.get("text") or "").strip()):
                m = re.findall(r"\d+", node.get("bounds") or "")
                if len(m) == 4:
                    return tuple(map(int, m))
        return None

    def shade_show(self, title_prefix):
        """Opens the shade with Relay's notification `title_prefix…` on screen and expanded (its actions shown)."""
        self.d.adb("shell", "cmd statusbar expand-notifications")
        time.sleep(1.5)
        for _ in range(4):
            root = self.dump()
            b = self.find(root, lambda t: t.startswith(title_prefix))
            if b and b[3] < 1400:
                if not self.find(root, lambda t: t.lower() == "stop"):
                    # A silent notification shows collapsed: a drag down on it expands it (its actions appear).
                    self.d.adb("shell", "input swipe %d %d %d %d 300" % ((b[0] + b[2]) // 2, b[1], (b[0] + b[2]) // 2, b[1] + 400))
                    time.sleep(1.0)
                return True
            # Not on screen yet: scroll the shade.
            self.d.adb("shell", "input swipe 375 1300 375 500 300")
            time.sleep(0.8)
        return False

    def shade(self, name, caption, step, title_prefix=None):
        if title_prefix:
            self.shade_show(title_prefix)
        else:
            self.d.adb("shell", "cmd statusbar expand-notifications")
            time.sleep(1.5)
        self.shot(name, caption, step, settle=0.2)

    def shade_tap(self, text, exact=True):
        """In the open shade: a real tap on the node labelled `text` (uiautomator's bounds)."""
        b = self.find(self.dump(), (lambda t: t.lower() == text.lower()) if exact else (lambda t: t.startswith(text)))
        if not b:
            return False
        self.d.tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
        return True

    def collapse(self):
        self.d.adb("shell", "cmd statusbar collapse")
        time.sleep(0.8)

    def pings(self, pid):
        try:
            return json.loads(urllib.request.urlopen("http://127.0.0.1:%d/pings?id=%s" % (self.a.page_port, pid), timeout=5).read())
        except Exception as e:
            print("  pings:", e)
            return []

    def setting(self, ns, key, value):
        old = self.d.adb("shell", "settings get %s %s" % (ns, key)).strip()
        self.d.adb("shell", "settings put %s %s %s" % (ns, key, value))
        self.restore.append(lambda: self.d.adb("shell", "settings put %s %s %s" % (ns, key, old)) if old != "null" else self.d.adb("shell", "settings delete %s %s" % (ns, key)))
        return old


# MARK: O2: presence

def o2(a):
    r = Run(a, "o2")
    d = r.d
    d.launch()
    time.sleep(4)
    before = (r.remote("offscreen").get("extra") or {}).get("offscreen")
    r.restore.append(lambda: r.remote("offscreen", on="1" if before else "0"))
    r.restore.append(lambda: r.remote("keep-awake-end", reason="o2_end"))
    r.open_dm()
    r.fresh_page("o2")
    time.sleep(1.5)
    pv, k = r.pv(), r.ka()
    r.check("pill: working over the DM (bot · host, Awake glyph)", pv.get("pillVisible") and pv.get("pillState") == "working" and "Awake" in pv.get("pill", ""), pv.get("pill"))
    r.check("pill: the presence layer is LaunchActivity.frameLayout's last child", pv.get("layerIsLastChild"), pv.get("layerIsLastChild"))
    r.check("pill: content description", "Double-tap to watch" in (pv.get("pillDescription") or ""), pv.get("pillDescription"))
    r.check("keep-awake: WORKING while the run works", k.get("state") == "WORKING", k.get("state"))
    r.shot("o2-01-pill-working-dm.png", "O2: the pill while a (simulated) run works, over bob's DM: thumbnail, 'Gepetto · 127.0.0.1', the activity, ⚡Awake", "pill-working")
    r.chat_list()
    r.shot("o2-02-pill-working-chats.png", "O2: the same pill over the chat list (it is over every Relay screen)", "pill-working")
    # Idle after 20 s without a command.
    r.remote("sim", what="result")
    idle = r.wait(lambda: r.pv().get("pillState") == "idle", 30, 1.0)
    r.check("pill: idle 20 s after the last command", idle, r.pv().get("pill"))
    r.shot("o2-03-pill-idle-chats.png", "O2: the pill idle (grey dot) over the chat list, 20 s after the last result; still ⚡Awake (the 3 min gap)", "pill-idle")
    r.open_dm()
    r.shot("o2-04-pill-idle-dm.png", "O2: the pill idle over the DM", "pill-idle")

    # Tap → watch (real tap), ⌄ → back offscreen.
    pr = r.pv().get("pillRect")
    r.tap_rect(pr)
    time.sleep(1.5)
    st = r.state()
    r.check("pill tap (real) watches the page; the pill hides", st.get("placement") == "watched" and not st.get("presenceViews", {}).get("pillVisible"),
            {"placement": st.get("placement"), "pill": st.get("presenceViews", {}).get("pillVisible")})
    bar = (st.get("barRects") or {})
    r.check("watched: the bar has ⌄", "hide" in bar and st.get("barView", "").startswith("[⌄]"), st.get("barView"))
    r.shot("o2-05-watched.png", "O2: after a real tap on the pill: the page in Relay's browser with the bar and its ⌄", "watch")
    if "hide" in bar:
        r.tap_rect(bar["hide"])
        time.sleep(1.5)
    st = r.state()
    r.check("⌄ (real tap) puts the page back offscreen; the pill returns", st.get("placement") == "staged" and st.get("presenceViews", {}).get("pillVisible"),
            st.get("placement"))

    # Touch and hold → the menu; Take over watches first.
    pr = r.pv().get("pillRect")
    d.long_press(pr["cx"], pr["cy"], 900)
    time.sleep(1.0)
    menu = (r.pv().get("menu") or {}).get("items") or []
    titles = [m.get("title") for m in menu]
    r.check("pill touch and hold: Watch, Take over, Stop <bot>", titles[:3] == ["Watch", "Take over", "Stop " + a.bot], titles)
    r.shot("o2-06-pill-menu.png", "O2: touch and hold on the pill: Watch, Take over, Stop Gepetto", "menu")
    take = next((m for m in menu if m.get("title") == "Take over"), None)
    if take and take.get("rect"):
        r.tap_rect(take["rect"])
        time.sleep(2.0)
    st = r.state()
    r.check("menu Take over: watched first, then the person has the page", st.get("placement") == "watched" and st.get("takenOver"),
            {"placement": st.get("placement"), "takenOver": st.get("takenOver")})
    r.check("Take over releases the keep-awake (iOS parity)", (st.get("keepAwake") or {}).get("state") == "IDLE", (st.get("keepAwake") or {}).get("state"))
    gb = (st.get("barRects") or {}).get("give-back")
    if gb:
        r.tap_rect(gb)
        time.sleep(1.0)
    st = r.state()
    r.check("Give back (real tap)", not st.get("takenOver"), st.get("takenOver"))
    if (st.get("barRects") or {}).get("hide"):
        r.tap_rect(st["barRects"]["hide"])
        time.sleep(1.5)

    # Attention: a hand-over with a message and a ring.
    r.remote("sim", what="command")
    haptics0 = r.pv().get("pillHaptics", 0)
    msg = "Please sign in to GitHub — I'll continue once you're in."
    r.remote("sim", what="hand-over", message=msg, ring="top")
    time.sleep(1.5)
    st = r.state()
    pv, k = st.get("presenceViews") or {}, st.get("keepAwake") or {}
    r.check("attention: pill state, pulse, edge glow, exactly one haptic", pv.get("pillState") == "attention" and pv.get("pillPulsing") and pv.get("glow")
            and pv.get("pillHaptics") == haptics0 + 1, {k2: pv.get(k2) for k2 in ("pillState", "pillPulsing", "glow", "pillHaptics")} | {"before": haptics0})
    r.check("attention: the pill says Needs you: <message>", "Needs you: Please sign in" in pv.get("pill", ""), pv.get("pill"))
    s = r.system()
    r.check("hand-over: only the service holds (no screen flag, no wake lock, no forceVisible)", s["service"] and not s["wakeLock"] and not s["keepScreenOn"]
            and k.get("state") == "WAITING_PERSON" and not k.get("forceVisiblePages"), {"system": s, "state": k.get("state")})
    r.shot("o2-07-attention-dm.png", "O2: 'needs you' over the DM: the pill's accent ring pulses, the edge glow, 'Needs you: Please sign in to GitHub…'", "attention")
    r.chat_list()
    r.shot("o2-08-attention-chats.png", "O2: 'needs you' over the chat list", "attention")
    notes = (r.d.remote("notifications").get("extra") or {}).get("notifications") or []
    nyou = [n for n in notes if n.get("title") == a.bot + " needs you"]
    r.check("notification: '<bot> needs you' with the message, Stop, no I can't on 0.8.1", nyou and nyou[0].get("text") == msg and nyou[0].get("actions") == ["Stop"],
            nyou[:1])
    r.check("in front the needs-you notification is quiet (low channel); the pill asks", nyou and nyou[0].get("channel") == "relay_agent_browsing", nyou[:1])
    # Relay in the background: the needs-you notification alerts (high channel); its tap opens Relay and watches (B2).
    d.adb("shell", "input keyevent HOME")
    time.sleep(2.5)
    notes = (r.d.remote("notifications").get("extra") or {}).get("notifications") or []
    nyou = [n for n in notes if n.get("title") == a.bot + " needs you"]
    r.check("in the background the needs-you notification is on the high channel", nyou and nyou[0].get("channel") == "relay_agent_needs_you", nyou[:1])
    r.shade("o2-09-shade-needs-you.png", "O2: Relay in the background during the hand-over: the shade's '<bot> needs you' with the bot's message and Stop", "notification",
            title_prefix=a.bot + " needs you")
    tapped = r.shade_tap(a.bot + " needs you", exact=False)
    time.sleep(3.0)
    st = r.state()
    r.check("the notification's tap (real) opens Relay and watches the handed-over page", tapped and st.get("placement") == "watched", {"tapped": tapped,
            "placement": st.get("placement"), "agentWatch": st.get("agentWatch")})
    if st.get("placement") != "watched":
        r.open_dm()
        r.tap_rect(r.pv().get("pillRect"))
        time.sleep(1.8)
    st = r.state()
    rc = (st.get("presenceViews") or {}).get("requestCard") or {}
    r.check("watched hand-over: the request card with the bot's message, Done and Stop, no I can't (0.8.1)", msg in rc.get("text", "")
            and "[Done]" in rc.get("text", "") and "I can't" not in rc.get("text", ""), rc.get("text"))
    r.check("the request card is at the bottom (the ring is in the top half)", (rc.get("rects") or {}).get("card", {}).get("y", 0) > 600, (rc.get("rects") or {}).get("card"))
    r.check("the bar has no Done of its own during the hand-over", "[Done]" not in st.get("barView", ""), st.get("barView"))
    r.shot("o2-10-request-card.png", "O2: the watched page with the request card: Gepetto on 127.0.0.1, its message, Stop / Done (no I can't against plugin 0.8.1)", "request-card")
    if (rc.get("rects") or {}).get("chevron"):
        r.tap_rect(rc["rects"]["chevron"])
        time.sleep(0.8)
        rc2 = (r.pv().get("requestCard") or {})
        r.check("chevron collapses the card to one line", "(collapsed)" in rc2.get("text", ""), rc2.get("text"))
        r.shot("o2-11-request-card-collapsed.png", "O2: the request card collapsed by its chevron", "request-card")
        r.tap_rect((rc2.get("rects") or {}).get("chevron") or rc["rects"]["chevron"])
        time.sleep(0.8)
        rc = r.pv().get("requestCard") or rc
    r.tap_rect(rc["rects"]["done"])
    time.sleep(1.5)
    st = r.state()
    r.check("Done (real tap): the hand-over ends, back to WORKING, the card goes", not st.get("handedOver") and (st.get("keepAwake") or {}).get("state") == "WORKING"
            and not (st.get("presenceViews") or {}).get("requestCard"), {"handedOver": st.get("handedOver"), "ka": (st.get("keepAwake") or {}).get("state")})
    # I can't (declinable, as the plugin's handover_declined) by a real tap.
    r.remote("sim", what="hand-over", message="Solve the captcha, please.", declinable="1")
    time.sleep(1.2)
    st = r.state()
    rc = (st.get("presenceViews") or {}).get("requestCard") or {}
    r.check("with handover_declined: I can't is on the card", "[I can't]" in rc.get("text", ""), rc.get("text"))
    r.shot("o2-12-request-card-cant.png", "O2: with handover_declined the request card offers I can't", "request-card")
    notes = (r.d.remote("notifications").get("extra") or {}).get("notifications") or []
    nyou = [n for n in notes if n.get("title") == a.bot + " needs you"]
    r.check("…and the notification too", nyou and nyou[0].get("actions") == ["I can't", "Stop"], nyou[:1])
    if (rc.get("rects") or {}).get("cant"):
        r.tap_rect(rc["rects"]["cant"])
        time.sleep(1.5)
    st = r.state()
    r.check("I can't (real tap): the hand-over ends declined, the keep-awake releases", not st.get("handedOver") and (st.get("keepAwake") or {}).get("state") == "IDLE",
            {"handedOver": st.get("handedOver"), "holds": (st.get("keepAwake") or {}).get("holds", [])[-1:]})
    r.nothing_held("after I can't")
    if (st.get("barRects") or {}).get("hide"):
        r.tap_rect(st["barRects"]["hide"])
        time.sleep(1.5)

    # Cards over the DM, the composer focused with its keyboard up.
    r.open_dm()
    kb = r.focus_composer()
    r.check("the composer is focused with the keyboard up", kb and r.composer().get("focused"), kb)
    r.remote("sim", what="consent-card", bot=a.bot, url="https://shop.example/")
    time.sleep(1.2)
    pv = r.pv()
    card = pv.get("card") or {}
    allow = (card.get("rects") or {}).get("allow")
    r.check("permission card: title, host, Don't Allow / Allow", card.get("kind") == "permission" and "wants to use your browser" in card.get("text", "")
            and "shop.example" in card.get("text", ""), card.get("text"))
    r.check("permission card: the keyboard stays up and the composer keeps focus", r.ime_shown() and r.composer().get("focused"), r.ime_shown())
    r.shot("o2-13-permission-card.png", "O2: the permission card under the status bar while bob's keyboard stays up for the composer", "cards")
    d.adb("shell", "input text hello")
    time.sleep(0.8)
    r.check("the person's typing goes to the composer while the card is up", r.composer().get("text") == "hello", r.composer().get("text"))
    if allow:
        r.tap_rect(card["rects"]["deny"])
        time.sleep(1.0)
    # Arming: a tap right when the card appears does nothing.
    r.remote("sim", what="consent-card", bot=a.bot, url="https://shop.example/")
    if allow:
        r.tap_rect(allow)
    time.sleep(1.0)
    card = r.pv().get("card") or {}
    r.check("a tap in the card's first 0.7 s does nothing (armed later)", card.get("earlyTaps", 0) >= 1 and card.get("kind") == "permission",
            {"earlyTaps": card.get("earlyTaps"), "armed": card.get("armed")})
    # Touch and hold Allow → Always Allow.
    if allow:
        d.long_press(allow["cx"], allow["cy"], 900)
        time.sleep(1.0)
    menu = (r.pv().get("menu") or {}).get("items") or []
    r.check("touch and hold Allow: 'Always Allow <bot>'", menu and menu[0].get("title") == "Always Allow " + a.bot, [m.get("title") for m in menu])
    r.shot("o2-14-always-allow.png", "O2: touch and hold Allow on the card: Always Allow Gepetto", "cards")
    if menu and menu[0].get("rect"):
        r.tap_rect(menu[0]["rect"])
        time.sleep(1.2)
    ev = r.state().get("events") or []
    r.check("Always Allow answered", any("consent-card answered: always" in e for e in ev), ev[-3:])
    # Swipe up → put away → badge → the pill's tap brings it back.
    r.remote("sim", what="consent-card", bot=a.bot, url="https://shop.example/")
    time.sleep(1.2)
    card = r.pv().get("card") or {}
    cr = card.get("rect")
    if cr:
        d.adb("shell", "input swipe %d %d %d %d 250" % (cr["cx"], cr["cy"], cr["cx"], max(5, cr["y"] - 200)))
        time.sleep(1.0)
    pv = r.pv()
    r.check("swipe up puts the card away; the pill shows a badge", not pv.get("card") and pv.get("pillBadge") == 1, {"badge": pv.get("pillBadge"), "card": bool(pv.get("card"))})
    r.shot("o2-15-badge.png", "O2: the card swiped away: the pill keeps a badge (1)", "cards")
    r.tap_rect(pv.get("pillRect"))
    time.sleep(1.2)
    pv = r.pv()
    r.check("the pill's tap brings the card back", (pv.get("card") or {}).get("kind") == "permission" and pv.get("pillBadge") == 0, pv.get("pillBadge"))
    time.sleep(0.8)
    if (pv.get("card") or {}).get("rects"):
        r.tap_rect(pv["card"]["rects"]["deny"])
        time.sleep(1.0)
    # The code card → Review… → the code sheet → Run Once.
    r.remote("sim", what="eval-card", bot=a.bot, url="https://shop.example", message="Read the cart total")
    time.sleep(1.3)
    card = r.pv().get("card") or {}
    r.check("code card: '<bot> wants to run code on <host>', the purpose, the first lines, Don't Allow / Review…", card.get("kind") == "code"
            and "wants to run code on shop.example" in card.get("text", "") and "Review" in card.get("text", ""), card.get("text"))
    r.shot("o2-16-code-card.png", "O2: the code card: Gepetto wants to run code on shop.example, the bot's purpose, the first 3 lines, Don't Allow / Review…", "cards")
    if (card.get("rects") or {}).get("review"):
        r.tap_rect(card["rects"]["review"])
        time.sleep(1.8)
    ui = r.d.remote("ui").get("extra") or {}
    once = (ui.get("sheetRects") or {}).get("once")
    r.check("Review… opens the code sheet (the person asked: it may take the keyboard)", once is not None, ui.get("sheetRects"))
    r.shot("o2-17-code-sheet.png", "O2: Review… opened the code sheet", "cards")
    if once:
        r.tap_rect(once)
        time.sleep(1.5)
    ev = r.state().get("events") or []
    r.check("Run Once answered the same question", any("eval-card answered: once" in e for e in ev), ev[-3:])

    # Stop from the pill's menu: '✓ finished', then the pill goes; everything released.
    r.open_dm()
    r.remote("sim", what="command")
    time.sleep(1.0)
    pr = r.pv().get("pillRect")
    d.long_press(pr["cx"], pr["cy"], 900)
    time.sleep(1.0)
    menu = (r.pv().get("menu") or {}).get("items") or []
    stop = next((m for m in menu if (m.get("title") or "").startswith("Stop ")), None)
    if stop and stop.get("rect"):
        r.tap_rect(stop["rect"])
    time.sleep(0.8)
    pv = r.pv()
    r.check("Stop: the pill shows '✓ <bot> finished'", pv.get("pillState") == "done" and "finished" in pv.get("pill", ""), pv.get("pill"))
    r.shot("o2-18-done.png", "O2: Stop from the pill's menu: '✓ Gepetto finished' for 2.5 s", "done")
    time.sleep(3.0)
    r.check("…then the pill is gone", not r.pv().get("pillVisible"), r.pv().get("pill"))
    r.nothing_held("after Stop from the pill")

    # The dialog case (D6): attention under a dialog posts a heads-up (here the chat's menu is not a dialog; skipped).
    return r.finish()


# MARK: O3: keep-awake

def end_cases(r):
    """The keep-awake matrix (§6.1, the probe's e3) inside Relay: holds checked from the system after each step."""
    a, d = r.a, r.d

    def start(pid, label):
        r.open_dm()
        r.fresh_page(pid)
        time.sleep(1.5)
        return r.working_held(label)

    only = set(a.only.split(",")) if a.only else None
    want = lambda name: only is None or name in only

    if want("close"):
        start("ka-close", "close")
        r.remote("sim", what="close")
        time.sleep(1.5)
        r.nothing_held("the bot's close (done)")
    if want("stop-app"):
        start("ka-stop", "stop (app)")
        r.remote("stop")
        time.sleep(1.5)
        r.nothing_held("Stop from the app")
    if want("stop-notification"):
        start("ka-nstop", "stop (notification)")
        r.shade("ka-01-shade-browsing.png", "O3: the ongoing notification while the agent works: 'Gepetto is browsing 127.0.0.1' with Stop", "notification",
                title_prefix=a.bot + " is browsing")
        tapped = r.shade_tap("Stop")
        time.sleep(2.0)
        r.collapse()
        r.check("the notification's Stop was tapped (a real tap in the shade)", tapped, tapped)
        r.nothing_held("Stop from the notification")
    if want("error"):
        start("ka-error", "error")
        r.remote("sim", what="error")
        time.sleep(1.5)
        r.nothing_held("an error (page_crashed)")
    if want("hand-over"):
        start("ka-ho", "hand-over")
        r.remote("sim", what="hand-over", message="Sign in")
        time.sleep(1.5)
        s, k = r.system(), r.ka()
        r.check("hand-over: the service only (no screen flag, no wake lock, no forceVisible)", s["service"] and not s["wakeLock"] and not s["keepScreenOn"]
                and not k.get("forceVisiblePages") and k.get("state") == "WAITING_PERSON", {"system": s, "state": k.get("state")})
        r.remote("request-done")
        time.sleep(1.5)
        r.working_held("hand-over → Done")
        r.remote("sim", what="hand-over", message="Sign in")
        time.sleep(1.0)
        r.remote("stop")
        time.sleep(1.5)
        r.nothing_held("hand-over → Stop")
    if want("handover-cap"):
        start("ka-cap", "hand-over cap")
        r.remote("keep-awake-cap", s="8")
        r.remote("sim", what="hand-over", message="Sign in")
        time.sleep(14)
        s, k = r.system(), r.ka()
        notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
        plain = [n for n in notes if n.get("title") == a.bot + " needs you" and not n.get("foregroundService")]
        r.check("hand-over cap (8 s here, 10 min in Relay): the service stops, a plain 'needs you' stays, the hand-over stays open",
                not s["service"] and k.get("needsYouPlainPosted") and r.state().get("handedOver"), {"system": s, "plain": plain[:1]})
        r.remote("keep-awake-cap", s="default")
        r.remote("stop")
        time.sleep(1.5)
        r.nothing_held("stop after the cap")
    if want("idle"):
        start("ka-idle", "idle gap")
        r.remote("keep-awake-gap", s="15")
        r.remote("sim", what="result")
        time.sleep(22)
        k = r.ka()
        last = (k.get("holds") or [{}])[-1]
        r.check("180 s without a command (15 s here): released by the gap", last.get("reason") == "idle", last)
        r.nothing_held("idle gap")
        r.remote("keep-awake-gap", s="default")
    if want("account-switch"):
        start("ka-acct", "account switch")
        r.remote("account-switched", to="1")
        time.sleep(1.5)
        r.nothing_held("account switch (the hook, review Important 6)")
        r.remote("account-switched", to="0")
    if want("offscreen-off"):
        start("ka-off", "offscreen off")
        r.remote("offscreen", on="0")
        time.sleep(1.5)
        r.nothing_held("offscreen turned off")
        r.remote("offscreen", on="1")
    if want("battery-saver"):
        # Battery Saver cannot be on while charging: the emulator's battery is unplugged for it (reset after).
        d.adb("shell", "dumpsys battery unplug")
        r.restore.append(lambda: d.adb("shell", "dumpsys battery reset"))
        r.setting("global", "low_power", "1")
        time.sleep(1.5)
        start("ka-bs", "Battery Saver on")
        k = r.ka()
        r.check("Battery Saver is on and the holds are held anyway (the owner's choice)", k.get("batterySaver") is True, k.get("batterySaver"))
        r.remote("stop")
        time.sleep(1.0)
        r.nothing_held("Battery Saver: stop")
        r.restore.pop()()
    if want("process-kill"):
        start("ka-kill", "process kill")
        pid = d.adb("shell", "pidof " + PKG).strip()
        d.adb("shell", "run-as %s kill -9 %s" % (PKG, pid))
        time.sleep(6)
        s = r.system()
        r.check("process killed with the service up: nothing held, the service not restarted (START_NOT_STICKY)",
                not s["pid"] and not s["service"] and not s["wakeLock"], s)
        d.launch()
        time.sleep(6)
        r.nothing_held("after the relaunch (a relaunch starts IDLE)")
    if want("dont-keep-activities") and d.adb("shell", "settings get global development_settings_enabled").strip() != "1":
        # Writing always_finish_activities does not reach the activity manager; the toggle in Developer options does.
        # Never turn Developer options on or off from here: turning them off disables adb (it happened once).
        r.check("Don't keep activities: skipped (Developer options are off on this device; toggle it there by hand)", True)
    elif want("dont-keep-activities"):
        r.setting("global", "always_finish_activities", "1")
        start("ka-dka", "Don't keep activities")
        d.adb("shell", "input keyevent HOME")
        time.sleep(3)
        s = r.system()
        r.check("'Don't keep activities' + HOME: the activity's end releases everything (the page closes)", not s["service"] and not s["wakeLock"], s)
        r.restore.pop()()
        d.launch()
        time.sleep(5)
        r.nothing_held("Don't keep activities")
    if want("task-removed"):
        start("ka-task", "task removed")
        # The person swipes Relay away from Recents: onTaskRemoved ends the run (the process may go on).
        d.adb("shell", "input keyevent KEYCODE_APP_SWITCH")
        time.sleep(1.5)
        r.shot("ka-02-recents.png", "O3: Recents with Relay while the agent works (before the swipe away)", "task-removed")
        w, h = 750, 1536
        d.adb("shell", "input swipe %d %d %d %d 200" % (w // 2, h // 2, w // 2, 50))
        time.sleep(4)
        s = r.system()
        r.check("swiped away from Recents: onTaskRemoved stops the service, nothing held", not s["service"] and not s["wakeLock"], s)
        d.launch()
        time.sleep(6)


def background_runs(r):
    """A staged page's timer and fetch loop with the screen off / another app in front, with the holds and without."""
    a, d = r.a, r.d
    secs = a.sleep_s
    results = {}
    only = set(a.only.split(",")) if a.only else None
    want = lambda name: only is None or name in only

    def measure(pid, with_holds, how):
        r.open_dm()
        r.fresh_page(pid)
        time.sleep(3)
        if not with_holds:
            r.remote("keep-awake-end", reason="measure_without")
            time.sleep(1.5)
        held = r.system()
        t0 = time.time()
        if how == "sleep":
            d.adb("shell", "input keyevent KEYCODE_SLEEP")
        else:
            d.adb("shell", "am start -W -a android.settings.SETTINGS")
            time.sleep(1.5)
            d.adb("shell", "input keyevent HOME")
        time.sleep(secs)
        t1 = time.time()
        if how == "sleep":
            d.adb("shell", "input keyevent KEYCODE_WAKEUP")
            time.sleep(1)
            d.adb("shell", "wm dismiss-keyguard")
        d.launch()
        time.sleep(2)
        pings = [p for p in r.pings(pid) if t0 + 5 <= p["t"] <= t1]
        span = max(1.0, (t1 - t0 - 5))
        ticks = (pings[-1]["ticks"] - pings[0]["ticks"]) if len(pings) >= 2 else 0
        tspan = (pings[-1]["t"] - pings[0]["t"]) if len(pings) >= 2 else 0
        res = {"held": held, "fetches": len(pings), "window_s": round(span), "fetchesPerS": round(len(pings) / span, 2),
               "ticksPerS": round(ticks / tspan, 1) if tspan else 0, "visibility": sorted(set(p["v"] for p in pings))}
        results["%s-%s" % (how, "held" if with_holds else "none")] = res
        r.remote("stop")
        time.sleep(1)
        return res

    if want("sleep"):
        h = measure("bg-sleep-held", True, "sleep")
        r.check("screen off (KEYCODE_SLEEP) %d s with the holds: fetches ~1/s over the real network, 100 ms timer ~10/s" % secs,
                h["fetchesPerS"] >= 0.8 and h["ticksPerS"] >= 7, h)
        n = measure("bg-sleep-none", False, "sleep")
        r.check("screen off without the holds: the page is throttled (far fewer)", n["fetchesPerS"] < h["fetchesPerS"] * 0.6, n)
    if want("app-switch"):
        h = measure("bg-switch-held", True, "switch")
        r.check("another app in front (Settings, then HOME) %d s with the holds: fetches ~1/s, timer ~10/s" % secs,
                h["fetchesPerS"] >= 0.8 and h["ticksPerS"] >= 7, h)
        n = measure("bg-switch-none", False, "switch")
        r.check("another app in front without the holds: throttled or frozen", n["fetchesPerS"] < h["fetchesPerS"] * 0.6, n)
    r.data["background"] = results


def screen_timeout(r):
    """The screen flag itself: with a 15 s screen-off timeout (and not kept on by USB) the screen stays on while WORKING."""
    d = r.d
    r.open_dm()
    r.fresh_page("ka-screen")
    time.sleep(1.5)
    r.setting("global", "stay_on_while_plugged_in", "0")
    r.setting("system", "screen_off_timeout", "15000")
    samples = []
    for _ in range(5):
        time.sleep(5)
        samples.append(re.search(r"mWakefulness=(\w+)", d.adb("shell", "dumpsys power")).group(1))
    r.data["screenSamples"] = samples
    awake = "mWakefulness=Awake" in d.adb("shell", "dumpsys power")
    r.check("WORKING: still awake 25 s into a 15 s screen-off timeout (the layer's keepScreenOn)", awake, samples)
    r.remote("stop")
    time.sleep(25)
    asleep = "mWakefulness=Awake" not in d.adb("shell", "dumpsys power")
    r.check("released: the screen goes off after its 15 s timeout", asleep, asleep)
    d.adb("shell", "input keyevent KEYCODE_WAKEUP")
    time.sleep(1)
    d.adb("shell", "wm dismiss-keyguard")
    r.restore.pop()()
    r.restore.pop()()
    d.launch()
    time.sleep(2)


def keep_awake(a):
    r = Run(a, "keep-awake")
    d = r.d
    d.launch()
    time.sleep(4)
    before = (r.remote("offscreen").get("extra") or {}).get("offscreen")
    r.restore.append(lambda: r.remote("offscreen", on="1" if before else "0"))
    r.restore.append(lambda: r.remote("keep-awake-gap", s="default"))
    r.restore.append(lambda: r.remote("keep-awake-cap", s="default"))
    parts = set(a.parts.split(","))
    if "ends" in parts:
        end_cases(r)
    if "screen" in parts:
        screen_timeout(r)
    if "background" in parts:
        background_runs(r)
    return r.finish()


def fgs_matrix(a):
    """§6.2 on this image: the service starts in front; started from the background it is refused (the fallback: the
    paused notification, no background claims), and Relay coming to the front starts it."""
    r = Run(a, "fgs-matrix")
    d = r.d
    d.launch()
    time.sleep(5)
    sdk = d.adb("shell", "getprop ro.build.version.sdk").strip()
    r.data["sdk"] = sdk
    if a.dm:
        r.open_dm()
    r.fresh_page("fgs-front")
    time.sleep(1.5)
    k = r.ka()
    r.check("API %s: in front the service starts (specialUse)" % sdk, k.get("serviceRunning") and not k.get("lastFgsError"), {"running": k.get("serviceRunning"), "error": k.get("lastFgsError")})
    svc = d.adb("shell", "dumpsys activity services " + PKG)
    r.check("the service's type is specialUse (0x40000000)", "types=0x40000000" in svc, re.findall(r"types=0x[0-9a-f]+", svc)[:2])
    r.remote("stop")
    time.sleep(1.5)
    d.adb("shell", "input keyevent HOME")
    time.sleep(15)
    res = r.remote("sim", what="run", bot=a.bot)
    time.sleep(2.5)
    k = r.ka()
    svc = d.adb("shell", "dumpsys activity services " + PKG)
    why = re.findall(r"RelayAgentService[\s\S]*?infoAllowStartForeground=\[[^]]*?code:(\w+)", svc)
    r.data["backgroundStart"] = {"running": k.get("serviceRunning"), "error": k.get("lastFgsError"), "allowedBy": why[:1]}
    print("  note: API %s, a start from the background: %s" % (sdk, r.data["backgroundStart"]))
    if k.get("serviceRunning"):
        # This device lets Relay start it from the background (the reason above): the fallback is then driven by the
        # debug refusal (`fgs-deny`), the same path Android's ForegroundServiceStartNotAllowedException takes.
        r.remote("stop")
        time.sleep(1.5)
        r.remote("fgs-deny", on="1")
        r.restore.append(lambda: r.remote("fgs-deny", on="0"))
        d.launch()
        time.sleep(3)
        r.fresh_page("fgs-bg")
        d.adb("shell", "input keyevent HOME")
        time.sleep(3)
        r.remote("sim", what="command")
        time.sleep(2)
        k = r.ka()
    r.check("API %s: the start refused (Android's, or the debug refusal): the fallback" % sdk, not k.get("serviceRunning") and k.get("lastFgsError"),
            {"running": k.get("serviceRunning"), "error": k.get("lastFgsError"), "sim": res.get("extra")})
    notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
    paused = [n for n in notes if n.get("title", "").endswith(" paused")]
    r.check("the fallback posts '<bot> paused' while Relay is in the background", paused and "Open Relay to let it continue" in paused[0].get("text", ""), paused[:1])
    r.shade("fgs-01-paused-%s.png" % sdk, "O3 (API %s): the service could not start from the background: '%s paused: Relay is in the background…'" % (sdk, a.bot), "fallback")
    r.collapse()
    r.remote("fgs-deny", on="0")
    d.launch()
    time.sleep(3)
    k = r.ka()
    notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
    r.check("in front again: the paused notification goes and the service starts", k.get("serviceRunning") and not any(n.get("title", "").endswith(" paused") for n in notes),
            {"running": k.get("serviceRunning")})
    r.remote("stop")
    time.sleep(1.5)
    r.nothing_held("fgs matrix end")
    r.remote("stage-close")
    return r.finish()


def selfcheck(a):
    import socket
    problems = []

    def ok(label, cond, detail=""):
        print(("  ok   " if cond else "  FAIL ") + label + ("" if cond else ": " + str(detail)[:300]))
        if not cond:
            problems.append(label)

    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    server = subprocess.Popen([sys.executable, os.path.join(HERE, "relay-agent-testpage", "serve.py"), "--port", str(port)],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        time.sleep(1.0)
        page = urllib.request.urlopen("http://127.0.0.1:%d/keepawake.html" % port, timeout=5).read().decode()
        for needle in ("probeKeepAwake", "/ping?id=", "setInterval"):
            ok("keepawake.html has " + needle, needle in page)
        urllib.request.urlopen("http://127.0.0.1:%d/ping?id=self&n=1&ticks=5&v=visible" % port, timeout=5).read()
        got = json.loads(urllib.request.urlopen("http://127.0.0.1:%d/pings?id=self" % port, timeout=5).read())
        ok("serve.py keeps pings", len(got) == 1 and got[0]["ticks"] == 5, got)
    finally:
        server.terminate()
    out = subprocess.run([sys.executable, __file__, "--help"], capture_output=True, text=True)
    ok("--help", out.returncode == 0 and "keep-awake" in out.stdout)
    print("\nselfcheck: %s" % ("ok" if not problems else "%d problem(s)" % len(problems)))
    return problems


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("mode", choices=["o2", "keep-awake", "fgs-matrix", "selfcheck"])
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--dm", help="a DM channel id of the signed-in person (the chat kept open)")
    ap.add_argument("--shots", default=".")
    ap.add_argument("--bot", default="Gepetto", help="the simulated bot's name")
    ap.add_argument("--page-port", type=int, default=8898)
    ap.add_argument("--sleep-s", type=int, default=60, help="keep-awake: seconds with the screen off / another app in front")
    ap.add_argument("--parts", default="ends,screen,background", help="keep-awake: ends, screen, background")
    ap.add_argument("--only", help="keep-awake: only these cases (comma list)")
    a = ap.parse_args()
    if a.mode == "selfcheck":
        sys.exit(1 if selfcheck(a) else 0)
    if a.mode in ("o2", "keep-awake") and not a.dm:
        ap.error("--dm is needed")
    failed = {"o2": o2, "keep-awake": keep_awake, "fgs-matrix": fgs_matrix}[a.mode](a)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
