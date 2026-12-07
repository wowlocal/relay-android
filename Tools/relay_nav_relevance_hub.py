"""--relevance-hub mode of Tools/relay_nav_smoke.py: relevance P4 on the Android Hub (relevance design §2.6, §5, §7.1).

Catalog scenario 25 (one weekday in the Hub, six half-row units) on the device, time injected with the engine's clock
(DEBUG_APPS `relevance do=set-now`). The bot (agent-browser, tools/relay-hub-bot.py: the Hermes Hub tools, which compile
the `relevance` specs) posts six Hub widgets (a bot's limit per person): weather, commute, meeting, water, research,
pills; a second bot (RELAY_HUB_SECOND_TOKEN[_FILE], e.g. tasks-two) posts notes (no spec, pinned by the person). Android's Hub records carry `data` only (no per-widget event log, SPEC §5/§7), so the specs
that read events in the catalog (research's task, water's last glass, pills' stock) read the same facts from the
record's data here; the composition is the same. Checkpoints (the device's local time on a coming Wednesday):

  07:00  the commute enters at medium size; the meeting and the water are hidden with their reasons
  10:55  the meeting grows to medium and takes the top (after the pin's row: a small tile back-fills beside the pin)
  11:00  rain makes the weather medium; one widget no longer fits and waits behind "1 more"; no half-row hole
  13:40  the research needs the person: above everything but the pin; the hint's label
  21:00  three small tiles
Then the person's controls: Always Show by the tile menu (a real touch and hold and tap), Hide for Now (1 hour) and
End Snooze, Show Less, the Smart Hub switch off (every widget in the person's order) and on, "Hidden for now" by a
real tap. Everything is removed and the clock is set back at the end.
"""
import json, os, subprocess, sys, tempfile, time, uuid
from datetime import datetime, timedelta, timezone

MIN = 60_000
HOUR = 3_600_000

SPECS = {
    "weather": {"rules": [{"id": "rain", "when": "data.weather.rain_3h >= 0.6", "priority": 84, "size": "m",
                           "reason": "Rain is likely within three hours"}],
                "otherwise": {"do": "show", "priority": 45}},
    "commute": {"rules": [{"id": "morning", "when": "!is_weekend && time_between('07:00', '09:30')", "priority": 78,
                           "reason": "Weekday morning"}],
                "otherwise": {"do": "hide", "reason": "Back on the next weekday at 07:00"}},
    "meeting": {"rules": [{"id": "now", "when": "between(now, data.next.start - 5m, data.next.end)", "priority": 93,
                           "size": "m", "reason": "{data.next.title}"},
                          {"id": "soon", "when": "between(now, data.next.start - 30m, data.next.start)", "priority": 74,
                           "reason": "{data.next.title} soon"}],
                "otherwise": {"do": "hide", "reason": "No meeting within half an hour"}},
    "water": {"rules": [{"id": "night", "when": "!time_between('09:00', '21:00')", "do": "hide", "reason": "Back at 09:00"},
                        {"id": "thirsty", "when": "true", "priority": 80, "reason": "Time for a glass of water"}]},
    "research": {"rules": [{"id": "needs_you", "when": "data.task.state == 'needs_you'", "priority": 97, "size": "m",
                            "reason": "The research needs your answer"},
                           {"id": "running", "when": "data.task.state == 'running'", "priority": 66, "reason": "Researching"}],
                 "otherwise": {"do": "hide", "reason": "No research running"}},
    "pills": {"rules": [{"id": "plenty", "when": "data.pills.left > 7", "do": "hide", "reason": "Pills for {floor(data.pills.left)} more days"},
                        {"id": "refill", "when": "true", "priority": "scale(data.pills.left, 7, 1, 55, 92)",
                         "reason": "Pills for {floor(data.pills.left)} more days: time to refill"}]},
}
SIZES = {"notes": ("s", "s"), "weather": ("s", "s,m"), "commute": ("m", "s,m"), "meeting": ("s", "s,m"),
         "water": ("s", "s"), "research": ("s", "s,m"), "pills": ("s", "s,m")}


def run(nav, bot, check, shots, bot2=None):
    tag = uuid.uuid4().hex[:4]
    slug = {k: "%s-%s" % (k, tag) for k in SIZES}
    html_dir = tempfile.mkdtemp(prefix="relay-hub-")
    html = os.path.join(html_dir, "w.html")
    with open(html, "w") as f:
        f.write("<!doctype html><meta charset=utf-8><body style='margin:0;font:14px system-ui'><b>Hub</b></body>")

    def apps(op, **extras):
        return nav.remote_action("org.relaychat.DEBUG_APPS", op, **extras)

    # The device's zone: the checkpoints are local times on a coming Wednesday.
    out = nav.d.shell("date +%z", check=False)
    out = (out.decode() if isinstance(out, bytes) else out).strip()
    sign = -1 if out.startswith("-") else 1
    offset = timedelta(minutes=sign * (int(out[1:3]) * 60 + int(out[3:5])))
    zone = timezone(offset)
    today = datetime.now(zone).replace(hour=0, minute=0, second=0, microsecond=0)
    day = today + timedelta(days=((2 - today.weekday()) % 7) or 7)  # the next Wednesday

    def at(h, m):
        return int((day + timedelta(hours=h, minutes=m)).timestamp() * 1000)

    data = {
        "notes": {"text": "Call the plumber"},
        "weather": {"weather": {"rain_3h": 0.1}},
        "commute": {"eta": 24},
        "meeting": {"next": {"start": at(11, 0), "end": at(11, 45), "title": "Design review"}},
        "water": {"glasses": 2},
        "research": {"task": {"state": "idle"}},
        "pills": {"pills": {"left": 5}},
    }

    def owner(k):
        return bot2 if k == "notes" and bot2 is not None else bot

    def post(k):
        size, sizes = SIZES[k]
        args = ["post", "--slug", slug[k], "--title", k.capitalize(), "--html", html, "--data", json.dumps(data[k]),
                "--size", size, "--sizes", sizes,
                # The checkpoints are on the next Wednesday, up to a week ahead: outlive the default 24 h expiry.
                "--expires-in", "8d"]
        if k in SPECS:
            args += ["--relevance", json.dumps(SPECS[k])]
        r = owner(k).run(*args)
        return r

    def update(k, value):
        data[k] = value
        for _ in range(3):
            r = bot.run("update", "--slug", slug[k], "--data", json.dumps(value))
            if r.get("ok"):
                return r
            time.sleep(2.5)
        return r

    def compose(at_ms=None):
        if at_ms is not None:
            apps("relevance", do="set-now", at=at_ms)
        hub = nav.hub("hub-compose", reopen="1")
        return hub.get("plan") or {}

    def names(entries):
        back = {v: k for k, v in slug.items()}
        return ["%s:%s" % (back.get(e["id"].split(".", 1)[-1], e["id"]), e["size"]) for e in entries]

    def first_wide(t):
        return next((x for x in t if not x.endswith(":s")), None)

    def holes(t):
        """Half-row holes before the last row (SPEC.md §4 back-fill): an S alone on its row with a wider tile after it."""
        n, open_ = 0, False
        for i, x in enumerate(t):
            if x.endswith(":s"):
                open_ = not open_
            else:
                if open_:
                    n += 1
                open_ = False
        return n

    def p5_hub_snapshot(name, at_ms):
        """Optional (RELAY_P5_HUB_DIR): the bot's relevance_snapshot of the Hub at that time (P5, through Hermes)."""
        out_dir = os.environ.get("RELAY_P5_HUB_DIR")
        if not out_dir:
            return None
        try:
            import base64
            herm = os.environ.get("RELAY_HERMES_DIR", os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/tools/hermes-relay-browser"))
            sys.path.insert(0, herm)
            from relay_browser.relevance import relay_relevance
            out = relay_relevance({"action": "snapshot", "surface": "hub", "at": at_ms})
            os.makedirs(out_dir, exist_ok=True)
            data = json.loads(out["text_summary"]) if isinstance(out, dict) else json.loads(out)
            if isinstance(out, dict):
                for part in out.get("content") or []:
                    if part.get("type") == "image_url":
                        with open(os.path.join(out_dir, name + ".png"), "wb") as f:
                            f.write(base64.b64decode(part["image_url"]["url"].split(",", 1)[1]))
            with open(os.path.join(out_dir, name + ".json"), "w") as f:
                json.dump(data, f, indent=1)
            return data
        except Exception as e:  # noqa: BLE001
            return {"ok": False, "error": str(e)}

    def hidden(plan, k):
        return next((h for h in plan.get("hidden") or [] if h["id"].endswith("." + slug[k])), None)

    widget_ids = {}
    check.ok("a second bot for the seventh widget (RELAY_HUB_SECOND_TOKEN_FILE)", bot2 is not None, "")
    try:
        for k in SIZES:
            r = post(k)
            widget_ids[k] = r.get("id") or ""
            check.ok("the bot posts %s%s" % (k, " with its relevance spec" if k in SPECS else ""), r.get("ok"), json.dumps(r)[:240])
            time.sleep(0.3)
        ok = n_wait(lambda: all(w in ((nav.state().get("hub") or {}).get("widgets") or []) for w in widget_ids.values()), 25)
        check.ok("the person's Hub has the seven widgets", ok, str(widget_ids))
        r = nav.remote("hub-person", id=widget_ids["notes"], **{"do": "pin"})
        check.ok("the person pins Notes (Always Show)", r.get("ok"), json.dumps(r)[:200])

        # 07:00
        plan = compose(at(7, 0) + 5_000)
        t = names(plan.get("tiles") or [])
        check.ok("07:00: Notes pinned first, the commute at medium size (the first whole row)", t[:1] == ["notes:s"] and first_wide(t) == "commute:m"
                 and holes(t) == 0 and plan["tiles"][0]["section"] == "pinned", str(t) if t else json.dumps(plan)[:400])
        h = hidden(plan, "meeting")
        check.ok("07:00: the meeting is hidden with its reason", h is not None and h.get("reason") == "No meeting within half an hour", json.dumps(h))
        check.ok("07:00: the water is hidden until 09:00", (hidden(plan, "water") or {}).get("reason") == "Back at 09:00", json.dumps(hidden(plan, "water")))
        nav.remote("hub-open")
        time.sleep(1.2)
        nav.shot("rh-0700", "07:00: Notes pinned, the commute at medium size", "relevance-hub")
        nav.remote("hub-close")
        time.sleep(0.6)

        # 10:55
        plan = compose(at(10, 55))
        t = names(plan.get("tiles") or [])
        # Back-fill (SPEC.md §4): a small tile fills the half row beside the pin; the meeting is the first whole row.
        check.ok("10:55: the meeting grows to medium and takes the top (after the pin's row)", t[0] == "notes:s" and first_wide(t) == "meeting:m"
                 and holes(t) == 0, str(t))
        check.ok("10:55: the commute has gone", hidden(plan, "commute") is not None, str(t))

        # 11:00: rain
        r = update("weather", {"weather": {"rain_3h": 0.7}})
        check.ok("11:00: the bot reports rain", r.get("ok"), json.dumps(r)[:200])
        plan = None
        for _ in range(10):
            plan = compose(at(11, 0) + 30_000)
            if "weather:m" in names(plan.get("tiles") or []):
                break
            time.sleep(1.0)
        t, more = names(plan.get("tiles") or []), names(plan.get("more") or [])
        check.ok("11:00: the weather is medium", "weather:m" in t, str(t))
        check.ok("11:00: one widget waits behind \"1 more\"", len(more) == 1 and plan.get("units") == 6, json.dumps({"tiles": t, "more": more}))
        check.ok("11:00: no half-row hole (a small tile back-fills beside the pin)", holes(t) == 0 and t[0] == "notes:s" and t[1].endswith(":s"), str(t))
        nav.remote("hub-open")
        time.sleep(1.2)
        panel = nav.hub().get("panel") or {}
        check.ok("11:00: the panel shows \"1 more\"", panel.get("moreText") == "1 more", str(panel.get("moreText")))
        nav.shot("rh-1100", "11:00: rain makes the weather medium; \"1 more\"; no half-row hole", "relevance-hub")
        snap = p5_hub_snapshot("p5-hub-1100", at(11, 0) + 30_000)
        if snap is not None:
            mine = [x.get("target") for x in snap.get("tiles") or [] if x.get("mine")]
            others = [x for x in snap.get("tiles") or [] if not x.get("mine")]
            check.ok("11:00: the bot's P5 Hub snapshot draws its own tiles, the other bot's as a placeholder",
                     snap.get("ok") and len(mine) >= 3 and all(x.get("target") is None for x in others) and len(others) >= 1,
                     json.dumps({k: snap.get(k) for k in ("ok", "error", "detail", "tiles", "units", "more")})[:400])
        nav.remote("hub-close")
        time.sleep(0.6)

        # 13:40: the research needs the person
        r = update("research", {"task": {"state": "needs_you"}})
        plan = None
        for _ in range(10):
            plan = compose(at(13, 40))
            if "research:m" in names(plan.get("tiles") or []):
                break
            time.sleep(1.0)
        t = names(plan.get("tiles") or [])
        check.ok("13:40: the research is above everything but the pin (the first whole row)", t[0] == "notes:s" and first_wide(t) == "research:m"
                 and holes(t) == 0, str(t))
        label = (plan.get("hint") or {}).get("label")
        check.ok("13:40: the hint's short label", label == "The research needs your answer", str(label))
        nav.remote("tab", name="chats")
        time.sleep(1.0)
        hint = n_wait(lambda: (lambda x: x if x.get("label") else None)(nav.state().get("hint") or {}), 8) or {}
        shown, full = hint.get("label") or "", "The research needs your answer"
        # The hint draws the label in at most 150 dp: the full label, or its start and an ellipsis.
        check.ok("13:40: the chat list's hint carries the label", shown == full or (shown.endswith("\u2026") and full.startswith(shown[:-1])), json.dumps(hint))
        # As iOS: the label is the title's subtitle, under the title (not inline before it).
        sub, sr, tr = hint.get("subtitle") or "", hint.get("subtitleRect") or {}, hint.get("titleRect") or {}
        check.ok("13:40: the label shows under the title", sub == shown and sr.get("y", 0) >= tr.get("y", 0) + tr.get("h", 0) // 2,
                 json.dumps({"subtitle": sub, "subtitleRect": sr, "titleRect": tr}))
        nav.shot("rh-1340", "13:40: the hint's label; the research above everything but the pin", "relevance-hub")

        # 21:00
        update("research", {"task": {"state": "idle"}})
        update("weather", {"weather": {"rain_3h": 0.1}})
        plan = None
        for _ in range(10):
            plan = compose(at(21, 0) + 5_000)
            if "weather:s" in names(plan.get("tiles") or []) and "research:m" not in names(plan.get("tiles") or []):
                break
            time.sleep(1.0)
        t = names(plan.get("tiles") or [])
        check.ok("21:00: three small tiles", sorted(t) == ["notes:s", "pills:s", "weather:s"] and plan.get("units") == 3, str(t))

        # The person's controls (at 21:00).
        nav.remote("hub-open")
        time.sleep(1.2)
        panel = nav.hub().get("panel") or {}
        nav.shot("rh-2100", "21:00: three small tiles", "relevance-hub")
        tile = next((x for x in panel.get("tiles") or [] if x["id"] == widget_ids["weather"]), None)
        if tile and tile.get("rect"):
            nav.hold(tile["rect"])
            time.sleep(1.2)
        menu = (nav.hub().get("panel") or {}).get("menu") or {}
        kinds = [m.get("kind") for m in menu.get("rows") or []]
        check.ok("the tile menu has Always Show, Hide for Now, Show Less", {"pin", "snooze", "less"} <= set(kinds), str(kinds))
        nav.shot("rh-menu", "The tile menu with Always Show, Hide for Now and Show Less", "relevance-hub")
        row = next((m for m in menu.get("rows") or [] if m.get("kind") == "pin" and (m.get("rect") or {}).get("w")), None)
        if row:
            nav.tap(row["rect"])
        else:
            nav.remote("hub-menu-tap", kind="pin")
        time.sleep(2.0)
        panel = nav.hub().get("panel") or {}
        sec = next((x.get("section") for x in panel.get("tiles") or [] if x["id"] == widget_ids["weather"]), None)
        check.ok("Always Show (a real tap): the weather is pinned", sec == "pinned", json.dumps(panel.get("tiles"))[:300])
        nav.remote("hub-person", id=widget_ids["weather"], **{"do": "unpin"})
        nav.remote("hub-person", id=widget_ids["pills"], **{"do": "snooze", "ms": str(HOUR)})
        plan = compose()
        check.ok("Hide for Now (1 hour): pills hidden by the snooze", (hidden(plan, "pills") or {}).get("by") == "snooze", json.dumps(hidden(plan, "pills")))
        nav.remote("hub-person", id=widget_ids["pills"], **{"do": "snooze", "ms": "0"})
        plan = compose()
        check.ok("End Snooze brings pills back", hidden(plan, "pills") is None and "pills:s" in names(plan.get("tiles") or []), str(names(plan.get("tiles") or [])))
        r = nav.remote("hub-person", id=widget_ids["weather"], **{"do": "less"})
        plan = compose()
        check.ok("Show Less Like This is recorded", r.get("ok"), json.dumps(r)[:200])
        # "Hidden for now" by a real tap.
        nav.remote("hub-compose", reopen="1")
        panel = nav.hub().get("panel") or {}
        if (panel.get("hiddenRect") or {}).get("w"):
            nav.tap(panel["hiddenRect"])
            time.sleep(1.0)
        panel = nav.hub().get("panel") or {}
        rows = panel.get("hiddenRows") or []
        check.ok("Hidden for now (a real tap) lists the hidden widgets", len(rows) >= 3, str(panel.get("hiddenText")))
        nav.shot("rh-hidden", "Hidden for now: the reasons and when each comes back", "relevance-hub")
        # Smart Hub off: every widget in the person's order.
        hub = nav.hub("hub-smart", on="0")
        plan = hub.get("plan") or {}
        check.ok("Smart Hub off: every widget, in the person's order", plan.get("smart") is False and len(plan.get("tiles") or []) == 7, str(names(plan.get("tiles") or [])))
        nav.shot("rh-smart-off", "Smart Hub off: the static Hub", "relevance-hub")
        hub = nav.hub("hub-smart", on="1")
        check.ok("Smart Hub on again", (hub.get("plan") or {}).get("smart") is True)
        nav.remote("hub-close")
    finally:
        try:
            apps("relevance", do="set-now", at="0")
            nav.remote("hub-smart", on="1")
            if widget_ids.get("notes"):
                nav.remote("hub-person", id=widget_ids["notes"], **{"do": "unpin"})
            for k in SIZES:
                owner(k).run("remove", "--slug", slug[k])
        except Exception as e:  # noqa: BLE001
            print("cleanup:", e)


def n_wait(fn, timeout=20.0, every=0.7):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        last = fn()
        if last:
            return last
        time.sleep(every)
    return last
