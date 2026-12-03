"""Offscreen O2/O3 smoke modes with a real bot (docs/relay/AGENT-OFFSCREEN.md §10.2 `--offscreen` 1-5b, `--background`,
`--keyboard` as amended), for Tools/relay-agent-browser-smoke.py --offscreen --o2 | --background | --keyboard.

Cards, the pill, the request card and the notification are answered by real taps (`adb shell input tap` at rects from
the debug state, iOS review #12), never only by `do=allow`. Against mmdev's plugin 0.8.1: no `features`, so I can't is
absent; 5b turns it on with the DEBUG override (`op=features add=handover_declined`) and checks the 400 -> done
fallback. The no-bot parts (pill states, the keep-awake matrix) are Tools/relay-agent-presence.py.
"""
import json, os, re, time

from relay_agent_modes import background as bg


def ime_shown(d):
    return "isOnScreen=true" in d.adb("shell", "dumpsys window InputMethod")


def pv(d):
    return (d.remote("presence").get("extra") or {}).get("presenceViews") or {}


def open_dm(r):
    r.d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (r.smoke.PACKAGE, r.a.dm or r.a.channel))
    time.sleep(2.5)


def focus_composer(r, text=None):
    c = r.d.remote("composer").get("extra") or {}
    if not c.get("field"):
        return False
    r.d.tap(c["field"]["cx"], c["field"]["cy"])
    time.sleep(1.2)
    if text:
        r.d.adb("shell", "input text " + text)
        time.sleep(0.6)
    return ime_shown(r.d)


def wait_card(r, kind, seconds=25):
    end = time.time() + seconds
    while time.time() < end:
        card = pv(r.d).get("card") or {}
        if card.get("kind") == kind and card.get("rects"):
            return card
        time.sleep(0.4)
    return {}


def tap(r, rect):
    r.d.tap(rect["cx"], rect["cy"])


def consent_by_card(r, url, how="allow", shot=None):
    """`open url` with the permission card answered by a real tap (allow) or touch and hold (always) or Don't Allow."""
    pending = bg(lambda: r.step("open", {"url": url}, timeout=90))
    card = wait_card(r, "permission")
    if not card:
        return None, pending.join(120)
    time.sleep(0.9)  # armed after 0.7 s
    if shot:
        r.shot(shot[0], shot[1], "card")
    if how == "always":
        a = card["rects"]["allow"]
        r.d.long_press(a["cx"], a["cy"], 900)
        time.sleep(1.0)
        items = (pv(r.d).get("menu") or {}).get("items") or []
        if items and items[0].get("rect"):
            tap(r, items[0]["rect"])
    else:
        tap(r, card["rects"]["allow" if how == "allow" else "deny"])
    return card, pending.join(120)


def _nodes(d):
    xml = d.adb("shell", "uiautomator dump /sdcard/relay-ui.xml >/dev/null && cat /sdcard/relay-ui.xml")
    out = []
    for m in re.finditer(r"<node [^>]*>", xml):
        n = m.group(0)
        t = (re.search(r'text="([^"]*)"', n) or [None, ""])[1]
        b = re.findall(r"\d+", (re.search(r'bounds="([^"]*)"', n) or [None, ""])[1])
        if t and len(b) == 4:
            out.append((t, tuple(map(int, b))))
    return out


def shade_tap_action(d, title_part, action):
    """Opens the shade, scrolls to and expands the notification whose title contains `title_part`, taps `action`."""
    d.adb("shell", "cmd statusbar expand-notifications")
    time.sleep(1.5)
    for _ in range(4):
        nodes = _nodes(d)
        title = next((b for t, b in nodes if title_part in t), None)
        if title and title[3] < 1400:
            if not any(t.lower() == action.lower() for t, _ in nodes):
                x = (title[0] + title[2]) // 2
                d.adb("shell", "input swipe %d %d %d %d 300" % (x, title[1], x, title[1] + 400))
                time.sleep(1.0)
                nodes = _nodes(d)
            act = next((b for t, b in nodes if t.lower() == action.lower()), None)
            if act:
                d.tap((act[0] + act[2]) // 2, (act[1] + act[3]) // 2)
                return True
            return False
        d.adb("shell", "input swipe 375 1300 375 500 300")
        time.sleep(0.8)
    return False


def offscreen_o2(r):
    """--offscreen 1, 3, 4, 5, 5b with a real bot."""
    a, d = r.a, r.d
    page = a.page
    r.check("offscreen is on", (d.remote("offscreen").get("extra") or {}).get("offscreen"))
    r.check("the bot is not always allowed (the card must ask)", r.ensure_not_always_allowed())
    d.remote("stage-close")
    open_dm(r)

    # (4) The permission card over the chat while the person types: the keyboard stays, Allow by a real tap.
    kb = focus_composer(r, "draft%d" % int(time.time() % 10000))
    r.check("(4) the composer has the keyboard with a draft", kb)
    card, res = consent_by_card(r, page, "allow", ("o2b-01-permission-card.png", "(4) the permission card over bob's DM while his keyboard stays up for the composer"))
    r.check("(4) the permission card asked (not a sheet)", card and card.get("kind") == "permission", card.get("text") if card else None)
    r.check("(4) open answered after Allow (real tap)", res and res.get("ok"), res)
    r.check("(4) the keyboard stayed up for the composer", ime_shown(d) and (d.remote("composer").get("extra") or {}).get("focused"))
    st = d.state()
    r.check("(1) the page is staged, the chat stays frontmost, the pill shows", st.get("placement") == "staged" and (st.get("presenceViews") or {}).get("pillVisible"),
            {"placement": st.get("placement"), "pill": (st.get("presenceViews") or {}).get("pill")})
    # (1) the bot works while the person types and sends.
    pending = bg(lambda: r.step("snapshot"))
    d.adb("shell", "input text hello%20from%20bob")
    comp = d.remote("composer").get("extra") or {}
    if comp.get("sendVisible") and comp.get("send"):
        d.tap(comp["send"]["cx"], comp["send"]["cy"])
    res = pending.join(90)
    r.check("(1) a command answered while the person typed and sent", res and res.get("ok"), res.get("error") if res else None)
    r.shot("o2b-02-working-chat.png", "(1) bob types and sends in the DM while the bot works on its staged page: the pill", "working")

    # (3) The pill's tap watches the same page (no reload); swipe down / Back unwatch while commands run.
    load = d.js("return window.__loadId || location.href", which="agent")
    tap(r, pv(d).get("pillRect"))
    time.sleep(1.5)
    st = d.state()
    r.check("(3) pill tap (real) watched the page, same load", st.get("placement") == "watched" and d.js("return window.__loadId || location.href", which="agent") == load,
            st.get("placement"))
    pending = bg(lambda: r.step("wait", {"seconds": 2}))
    d.adb("shell", "input keyevent BACK")
    res = pending.join(60)
    st = d.state()
    r.check("(3) Back unwatched while a wait ran; it answered", st.get("placement") == "staged" and res and res.get("ok"), (st.get("placement"), res.get("error") if res else None))

    # (5) hand_over with message and index while bob is in the chat.
    snap = r.step("snapshot")
    obs = snap.get("observation") or ""
    m = re.search(r"\[(\d+)\]", obs)
    index = int(m.group(1)) if m else 0
    haptics0 = pv(d).get("pillHaptics", 0)
    msg = "Please tap the highlighted button for me, then tap Done. I'll continue after."
    ho = r.step("hand_over", {"reason": "needs the person", "message": msg, "index": index})
    hid = ho.get("handover_id")
    r.check("(5) hand_over accepted with a message and an index", ho.get("ok") and hid, ho.get("outcome"))
    time.sleep(1.5)
    p = pv(d)
    r.check("(5) attention: pill, pulse, glow, one haptic", p.get("pillState") == "attention" and p.get("glow") and p.get("pillHaptics") == haptics0 + 1,
            {k: p.get(k) for k in ("pillState", "glow", "pillHaptics")})
    r.shot("o2b-03-attention.png", "(5) the bot's hand_over while bob is in the chat: the pill's ring, the edge glow", "attention")
    tap(r, p.get("pillRect"))
    time.sleep(1.8)
    rc = pv(d).get("requestCard") or {}
    r.check("(5) the pill's tap shows the request card with the bot's message", msg in rc.get("text", ""), rc.get("text"))
    # The server plugin decides: 0.8.2+ sends features ["handover_declined"] with the hand_over (mmdev: 0.8.3 since
    # 2026-12-03), 0.8.1 none. The device's own reading of the command is the oracle here.
    native = bool(d.state().get("handOverDeclinable"))
    r.native_declined = native
    print("  plugin sends handover_declined:", native)
    if native:
        r.check("(5) the plugin sent handover_declined (0.8.2+): the card offers I can't", "I can't" in rc.get("text", ""), rc.get("text"))
    else:
        r.check("(5) no I can't against plugin 0.8.1 (no features)", "I can't" not in rc.get("text", ""), rc.get("text"))
    ring = d.js("return !!document.querySelector('#__gep_overlay .__gep_ring')", which="agent")
    r.data_ring = ring
    r.check("(5) the element is ringed on the page while the person has it", ring is True, ring)
    r.shot("o2b-04-request-card.png", "(5) the watched page with the request card (the bot's message) and the ringed element", "request-card")
    tap(r, rc["rects"]["done"])
    time.sleep(2)
    status, h = r.handover(hid)
    r.check("(5) Done (real tap) ended the hand-over done", (h or {}).get("state") == "done", h)
    d.adb("shell", "input keyevent BACK")
    time.sleep(1.2)
    # In the background: the notification's text is the message; its tap opens the watched page.
    ho = r.step("hand_over", {"reason": "needs the person", "message": msg})
    hid = ho.get("handover_id")
    d.adb("shell", "input keyevent HOME")
    time.sleep(2.5)
    notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
    nyou = [n for n in notes if n.get("title", "").endswith(" needs you")]
    r.check("(5) Relay in the background: the needs-you notification's text is the message (high channel)", nyou and nyou[0].get("text") == msg
            and nyou[0].get("channel") == "relay_agent_needs_you", nyou[:1])
    d.adb("shell", "cmd statusbar expand-notifications")
    time.sleep(1.5)
    r.shot("o2b-05-shade.png", "(5) the shade while Relay is in the background: '<bot> needs you' with the message", "notification")
    xml = d.adb("shell", "uiautomator dump /sdcard/relay-ui.xml >/dev/null && cat /sdcard/relay-ui.xml")
    mm = re.search(r'text="[^"]*needs you"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if mm:
        x1, y1, x2, y2 = map(int, mm.groups())
        d.tap((x1 + x2) // 2, (y1 + y2) // 2)
        time.sleep(3)
    st = d.state()
    r.check("(5) the notification's tap opened Relay with the watched page and the card", st.get("placement") == "watched" and (st.get("presenceViews") or {}).get("requestCard"),
            {"placement": st.get("placement"), "watch": st.get("agentWatch")})
    rc = (st.get("presenceViews") or {}).get("requestCard") or {}
    if rc.get("rects"):
        tap(r, rc["rects"]["done"])
        time.sleep(2)
    status, h = r.handover(hid)
    r.check("(5) …and Done there ended it done", (h or {}).get("state") == "done", h)
    d.adb("shell", "input keyevent BACK")
    time.sleep(1.2)
    for _ in range(2):
        # A first Back may only hide a keyboard that came up with Relay's return (seen on API 36): a person presses again.
        if d.state().get("placement") != "watched":
            break
        print("  (still watched after Back; keyboard shown: %s): Back again" % ime_shown(d))
        d.adb("shell", "input keyevent BACK")
        time.sleep(1.2)

    # (5b) I can't. Plugin 0.8.2+: end to end, the plugin records declined. 0.8.1: the DEBUG features override,
    # declined -> 400 -> done once.
    native = getattr(r, "native_declined", False)
    if not native:
        d.remote("features", add="handover_declined")
    snap = r.step("snapshot")
    m = re.search(r"\[(\d+)\]", snap.get("observation") or "")
    ho = r.step("hand_over", {"reason": "captcha", "message": "Please solve the captcha.", "index": int(m.group(1)) if m else 0})
    hid = ho.get("handover_id")
    time.sleep(1.2)
    tap(r, pv(d).get("pillRect"))
    time.sleep(1.8)
    rc = pv(d).get("requestCard") or {}
    r.check("(5b) with handover_declined the card offers I can't", "I can't" in rc.get("text", ""), rc.get("text"))
    r.shot("o2b-06-cant.png", "(5b) with the features override the request card offers I can't", "request-card")
    if (rc.get("rects") or {}).get("cant"):
        tap(r, rc["rects"]["cant"])
        time.sleep(3)
    status, h = r.handover(hid)
    ev = d.state().get("events") or []
    if native:
        r.check("(5b) end to end (plugin 0.8.2+): I can't (real tap) ended the hand-over declined; the plugin records it", (h or {}).get("state") == "declined", h)
        r.check("(5b) no fallback: the plugin took declined", not any("declined refused (400" in e for e in ev), ev[-6:])
    else:
        r.check("(5b) plugin 0.8.1 refused declined (400): the device ended it done once", (h or {}).get("state") == "done", h)
        r.check("(5b) the fallback is in the events", any("declined refused (400" in e for e in ev), ev[-6:])
    nxt = r.step("snapshot")
    r.check("(5b) the next result begins 'The person tapped I can't'", (nxt.get("outcome") or "").startswith("The person tapped I can't"), nxt.get("outcome"))
    if not native:
        d.remote("features", remove="handover_declined")

    # (3) ✕ closes the page: the next command is no_browser. The code card (4).
    pending = bg(lambda: r.step("eval", {"code": "return document.title", "purpose": "Read the page title"}, timeout=90))
    card = wait_card(r, "code")
    r.check("(4) the code card asked", card.get("kind") == "code", card.get("text"))
    time.sleep(0.9)
    if card.get("rects"):
        once = None
        for attempt in range(2):
            card = pv(d).get("card") or card
            if not card.get("rects"):
                break
            tap(r, card["rects"]["review"])
            time.sleep(1.8)
            ui = d.remote("ui").get("extra") or {}
            once = (ui.get("sheetRects") or {}).get("once")
            if once:
                break
            print("  note: Review… did not open the sheet (card %s); again" % json.dumps(pv(d).get("card"))[:300])
            r.shot("o2b-07x-review-miss.png", "(4) Review… tapped but the code sheet did not open (diagnostic)", "cards")
        r.check("(4) Review… opened the code sheet", once is not None)
        r.shot("o2b-07-code-sheet.png", "(4) Review… on the code card opened the code sheet", "cards")
        if once:
            tap(r, once)
    res = pending.join(120)
    r.check("(4) eval ran once after Run Once (real taps)", res and res.get("ok") and res.get("approval") == "once", res)
    if d.state().get("placement") != "watched":
        tap(r, pv(d).get("pillRect"))
        time.sleep(1.5)
    xr = (d.remote("screen-rect").get("extra") or {})
    if xr.get("y") is not None:
        d.tap(50, max(60, xr["y"] - 50))  # the browser's ✕ (top left of its action bar)
        time.sleep(1.5)
    res = r.step("click", {"index": 0})
    r.check("(3) ✕ closed the agent page: the next command is no_browser", res.get("error") == "no_browser", res.get("error"))
    d.remote("stop")
    return r.finish("offscreen-o2")


def background_mode(r):
    """--background (§7): with the run's service up the bot's commands are claimed in the background; without, none;
    no presence from the background, one wake after a run ended there (the bot side's client_unavailable)."""
    a, d = r.a, r.d
    d.remote("stage-close")
    open_dm(r)
    card, res = consent_by_card(r, a.page, "allow")
    r.check("a run starts in front (open after the card)", res and res.get("ok"), res.get("error") if res else None)
    ka = (d.remote("keep-awake").get("extra") or {}).get("keepAwake") or {}
    r.check("the service is up", ka.get("serviceRunning"), ka.get("state"))
    d.adb("logcat", "-c")
    d.adb("shell", "input keyevent HOME")
    time.sleep(3)
    res = r.step("snapshot")
    r.check("Relay in the background with the service: the run's bot's command is claimed and answered", res.get("ok"), res.get("error"))
    res = r.step("click", {"index": 0})
    r.check("…a click too (the page runs at full rate under forceVisible)", res.get("ok") or res.get("error") not in ("client_unavailable",), res.get("error"))
    log = d.adb("logcat", "-d", "-s", "RelayAgent:*", "RelayAppAgent:*")
    posts = [l for l in log.splitlines() if "presence" in l.lower() and ("post" in l.lower() or "sent" in l.lower())]
    r.check("no presence POST from the background", not posts, posts[:3])
    # Stop from the notification: later commands are not claimed (client_unavailable -> one wake on the bot's side).
    tapped = shade_tap_action(d, " is browsing ", "Stop")
    r.check("the notification's Stop was tapped (real tap in the shade)", tapped)
    time.sleep(2)
    d.adb("shell", "cmd statusbar collapse")
    res = r.step("snapshot", timeout=30)
    r.check("after Stop in the notification: not claimed in the background (client_unavailable)", res.get("error") == "client_unavailable", res.get("error"))
    # Back in front: presence once (the bot's wake), never a loop.
    d.adb("logcat", "-c")
    d.launch()
    time.sleep(8)
    log = d.adb("logcat", "-d", "-s", "RelayAgent:*", "RelayAppAgent:*")
    posts = [l for l in log.splitlines() if "presence" in l.lower() and ("post" in l.lower() or "sent" in l.lower())]
    r.check("in front again: at most one presence POST (no wake loop)", len(posts) <= 1, posts[:3])
    # Without the service (the fallback): nothing is claimed in the background.
    card, res = consent_by_card(r, a.page, "allow")
    d.remote("keep-awake-end", reason="background_test")
    d.adb("shell", "input keyevent HOME")
    time.sleep(3)
    res = r.step("snapshot", timeout=30)
    r.check("no run's service: not claimed in the background", res.get("error") == "client_unavailable", res.get("error"))
    d.launch()
    time.sleep(3)
    d.remote("stop")
    return r.finish("background")


def keyboard_offscreen(r):
    """--keyboard with offscreen on (§10.2 amended): the permission card leaves the keyboard up; the code sheet after
    Review… hides it (the person asked for it)."""
    a, d = r.a, r.d
    d.adb("shell", "settings put secure show_ime_with_hard_keyboard 1")
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    d.remote("stage-close")
    open_dm(r)
    draft = "draft%dkept" % int(time.time() % 10000)
    r.check("the composer has the keyboard and a draft", focus_composer(r, draft))
    card, res = consent_by_card(r, a.page, "allow", ("kbd-off-01-card.png", "--keyboard offscreen: the permission card; the keyboard stays up"))
    r.check("the permission card left the keyboard up", ime_shown(d))
    r.check("the draft is kept", draft in ((d.remote("composer").get("extra") or {}).get("text") or ""))
    pending = bg(lambda: r.step("eval", {"code": "return 1", "purpose": "a test"}, timeout=90))
    card = wait_card(r, "code")
    r.check("the code card left the keyboard up", ime_shown(d))
    time.sleep(0.9)
    tap(r, card["rects"]["review"])
    time.sleep(1.8)
    r.check("Review… opened the code sheet and the keyboard went away (§4.8)", not ime_shown(d))
    r.shot("kbd-off-02-code-sheet.png", "--keyboard offscreen: Review… opened the code sheet; the keyboard went away", "eval")
    ui = d.remote("ui").get("extra") or {}
    if (ui.get("sheetRects") or {}).get("deny"):
        tap(r, ui["sheetRects"]["deny"])
    pending.join(90)
    r.check("the draft is still there", draft in ((d.remote("composer").get("extra") or {}).get("text") or ""))
    d.remote("stop")
    d.remote("compose", text="")  # leave bob's DM without the test's draft
    if ime_shown(d):
        d.adb("shell", "input keyevent KEYCODE_BACK")  # the keyboard down
    return r.finish("keyboard-offscreen")


def wait_heads_up(d, limit=12.0):
    """Until SystemUI has no pinned heads-up (Relay's in-app notification for a bot post covers the top)."""
    began = time.time()
    while time.time() - began < limit:
        out = d.adb("shell", "dumpsys activity service com.android.systemui/.SystemUIService | grep -m1 headsUpPinned=")
        if "headsUpPinned=true" not in out:
            return
        time.sleep(0.5)


def card_placement(r):
    """O4 (the lead's decision): where the request card sits on the watched page, with real taps and screenshots.
    (a) no index: docked at the bottom, above the bar; the page (its WebView) ends above the card, so nothing of the page
    is under it; a real tap into a field brings the keyboard: card and bar move above it, the field stays in view above
    the card. (b) an index ringed in the top half: the bottom. (c) an index ringed in the bottom half: the top, away from
    it. The chevron folds the card; Done (a real tap) ends each hand-over."""
    a, d = r.a, r.d
    r.check("offscreen is on", (d.remote("offscreen").get("extra") or {}).get("offscreen"))
    d.remote("stage-close")
    open_dm(r)
    card, res = consent_by_card(r, a.page, "allow")
    r.check("the bot's page is staged", res and res.get("ok") and d.state().get("placement") == "staged", res and res.get("error"))

    def watch_and_card():
        p = pv(d)
        if p.get("pillRect"):
            tap(r, p["pillRect"])
        else:
            d.remote("watch")
        time.sleep(1.8)
        return pv(d).get("requestCard") or {}

    def bar_rect():
        return (d.state().get("barRects") or {}).get("bar")

    def done(rc):
        if (rc.get("rects") or {}).get("done"):
            tap(r, rc["rects"]["done"])
            time.sleep(1.5)
        d.remote("unwatch")
        time.sleep(1.0)

    # (a) No index.
    r.step("navigate", {"url": a.page})
    ho = r.step("hand_over", {"reason": "sign in", "message": "Please sign in with your e-mail, then tap Done."})
    rc = watch_and_card()
    card_r = (rc.get("rects") or {}).get("card") or {}
    bar = bar_rect() or {}
    web = d.remote("screen-rect").get("extra") or {}
    print("  card", card_r, "bar", bar, "webview", web)
    r.check("(a) no index: docked at the bottom", rc.get("docked") == "bottom", rc.get("docked"))
    r.check("(a) the card sits above the bar", card_r and bar and card_r["y"] + card_r["h"] <= bar["y"], (card_r, bar))
    r.check("(a) the page ends above the card (nothing of the page under it)", web and card_r and web["y"] + web["height"] <= card_r["y"], (web, card_r))
    wait_heads_up(d)
    r.shot("card-01-no-index-bottom.png", "O4: a hand-over without an index: the request card docked at the bottom above the bar; the page ends above it", "hand_over")
    email = d.js("var e=document.getElementById('email'); e.scrollIntoView({block:'center'}); var b=e.getBoundingClientRect(); return {y:b.top+b.height/2, x:b.left+b.width/2, ih: innerHeight}", which="agent")
    time.sleep(0.6)
    web = d.remote("screen-rect").get("extra") or {}
    if isinstance(email, dict) and web:
        scale = web["width"] / 375.0 if web.get("width") else 2.0
        d.tap(int(web["x"] + email["x"] * scale), int(web["y"] + email["y"] * scale))
        time.sleep(2.0)
    rc = pv(d).get("requestCard") or {}
    card_r = (rc.get("rects") or {}).get("card") or {}
    bar = bar_rect() or {}
    web = d.remote("screen-rect").get("extra") or {}
    ime = ime_shown(d)
    field = d.js("var b=document.getElementById('email').getBoundingClientRect(); return {top:b.top, bottom:b.bottom, ih: innerHeight, focused: document.activeElement && document.activeElement.id}", which="agent")
    print("  keyboard:", ime, "card", card_r, "bar", bar, "webview", web, "field", field)
    r.check("(a) a real tap into the e-mail field brings the keyboard; the card and the bar stay above it, card over bar",
            ime and card_r and bar and card_r["y"] + card_r["h"] <= bar["y"] and web and web["y"] + web["height"] <= card_r["y"], (ime, card_r, bar, web))
    r.check("(a) the focused field is in view above the card (inside the page's shortened viewport)",
            isinstance(field, dict) and field.get("focused") == "email" and field.get("bottom", 1e9) <= field.get("ih", 0) and field.get("top", -1) >= 0, field)
    r.shot("card-02-keyboard.png", "O4: the person taps the e-mail field: the keyboard comes up, the card and the bar sit above it, the field stays in view above the card", "keyboard")
    if ime:
        d.adb("shell", "input keyevent BACK")
        time.sleep(1.0)
    rc = pv(d).get("requestCard") or {}
    chev = (rc.get("rects") or {}).get("chevron")
    if chev:
        tap(r, chev)
        time.sleep(0.8)
    rc = pv(d).get("requestCard") or {}
    r.check("(a) the chevron folds the card to one line (real tap)", rc.get("collapsed") is True, rc.get("text"))
    r.shot("card-03-folded.png", "O4: the card folded by its chevron (one line at the bottom); the page grows back down to it", "fold")
    if (rc.get("rects") or {}).get("chevron"):
        tap(r, rc["rects"]["chevron"])
        time.sleep(0.8)
    rc = pv(d).get("requestCard") or {}
    done(rc)
    r.check("(a) Done (real tap) ended the hand-over", not d.state().get("handedOver"))

    def handover_at(selector, where):
        # Scroll the element to `where` (fraction of the viewport), take a fresh observation, ring it by its index.
        d.js("var e=document.querySelector(%s); var b=e.getBoundingClientRect(); window.scrollBy(0, b.top + b.height/2 - innerHeight*%s); return true" % (json.dumps(selector), where), which="agent")
        time.sleep(0.6)
        snap = r.step("snapshot")
        obs = snap.get("observation") or ""
        label = {"#go": "Search", "#login button[type=submit]": "Sign in"}[selector]
        idx = None
        for line in obs.splitlines():
            m = re.match(r"\s*\[(\d+)\]\s*<button>" + re.escape(label) + r"</button>", line)
            if m:
                idx = int(m.group(1))
        return r.step("hand_over", {"reason": "tap it", "message": "Please tap the ringed \"%s\" button, then tap Done." % label, "index": idx}), idx

    # (b) Ringed in the top half: the bottom.
    ho, idx = handover_at("#go", "0.25")
    rc = watch_and_card()
    r.check("(b) index %s ringed in the top half: the card docks at the bottom" % idx, ho.get("ok") and idx is not None and rc.get("docked") == "bottom", (ho.get("outcome"), rc.get("docked")))
    ring = d.js("var g=document.querySelector('#__gep_overlay .__gep_ring'); return g ? Math.round(g.getBoundingClientRect().top) : null", which="agent")
    r.check("(b) the ring stays on the page while the person has it", isinstance(ring, (int, float)), ring)
    wait_heads_up(d)
    r.shot("card-04-ring-top-card-bottom.png", "O4: the ringed \"Search\" button in the top half; the card at the bottom, away from it", "hand_over")
    done(rc)
    # (c) Ringed in the bottom half: the top.
    ho, idx = handover_at("#login button[type=submit]", "0.75")
    rc = watch_and_card()
    r.check("(c) index %s ringed in the bottom half: the card goes to the top" % idx, ho.get("ok") and idx is not None and rc.get("docked") == "top", (ho.get("outcome"), rc.get("docked")))
    ring = d.js("var g=document.querySelector('#__gep_overlay .__gep_ring'); return g ? Math.round(g.getBoundingClientRect().top) : null", which="agent")
    r.check("(c) the ring stays on the page while the person has it", isinstance(ring, (int, float)), ring)
    wait_heads_up(d)
    r.shot("card-05-ring-bottom-card-top.png", "O4: the ringed \"Sign in\" button in the bottom half; the card at the top, away from it", "hand_over")
    done(rc)
    r.step("close")
    return r.finish("card-placement")
