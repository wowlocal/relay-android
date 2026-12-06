#!/usr/bin/env python3
"""Relevance P5 end to end on Android (relevance SPEC.md §8), a port of ios-nav tools/relay_relevance_p5_smoke.py:
relevance_explain (device: true), relevance_snapshot (apps, hub; at, with, theme) and widget_snapshot face through the
Hermes tool code, as the bot, against the emulator signed in as the person. Saves each answer's JSON and PNG and checks
that nothing real changes (the device's event logs, state and choices, the server's events, the tab, the device's
report on the server) and that only the bot's tiles are named.

  RELAY_BROWSER_MM_URL=http://127.0.0.1:8065 RELAY_BROWSER_MM_TOKEN=<bot token> RELAY_BROWSER_USER_ID=<person> \\
  RELAY_BROWSER_CHANNEL_ID=<bot DM> [RELAY_SERIAL=emulator-5554] [RELAY_P5_OUT=dir] Tools/relay_relevance_p5_smoke.py

The bot side (the Hermes tool code and the catalog's coffee scenario) is read from the iOS checkout (RELAY_IOS_DIR,
default ~/Developer/relay-calls-integration/ios-nav), never written there.
"""
import base64, hashlib, importlib.util, json, os, subprocess, sys, threading, time
from pathlib import Path

IOS = Path(os.environ.get("RELAY_IOS_DIR", os.path.expanduser("~/Developer/relay-calls-integration/ios-nav")))
SERIAL = os.environ.get("RELAY_SERIAL", "emulator-5554")
ADB = os.path.join(os.environ.get("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk")), "platform-tools", "adb")
OUT = Path(os.environ.get("RELAY_P5_OUT") or os.path.expanduser("~/relay-builds/nav-shots/android-relevance-p5"))
OUT.mkdir(parents=True, exist_ok=True)
os.environ.setdefault("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065")
for name in ("RELAY_BROWSER_MM_TOKEN", "RELAY_BROWSER_USER_ID", "RELAY_BROWSER_CHANNEL_ID"):
    if not os.environ.get(name):
        sys.exit(name + " is required")
sys.path.insert(0, str(IOS / "tools"))
sys.path.insert(0, str(IOS / "tools/hermes-relay-browser"))
spec = importlib.util.spec_from_file_location("ios_smoke", IOS / "tools/relay_relevance_smoke.py")
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
from relay_browser.relevance import relay_relevance  # noqa: E402
from relay_browser.snapshots import relay_widget_snapshot  # noqa: E402

here = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("relay_agent_apps", here / "relay_agent_apps.py")
apps_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(apps_mod)

base, token = os.environ["RELAY_BROWSER_MM_URL"], os.environ["RELAY_BROWSER_MM_TOKEN"]
USER, CHANNEL = os.environ["RELAY_BROWSER_USER_ID"], os.environ["RELAY_BROWSER_CHANNEL_ID"]
checks = []


class Device:
    lock = threading.Lock()

    def adb(self, *args):
        return subprocess.run([ADB, "-s", SERIAL] + list(args), capture_output=True, text=True).stdout


D = Device()


def check(name, ok, detail=""):
    checks.append({"name": name, "ok": bool(ok), "detail": str(detail)[:500]})
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  " + str(detail)[:400]), flush=True)


def api(method, path, body=None):
    return smoke.http(base, token, method, smoke.PLUGIN + path, body, timeout=60)


def remote(op, **kw):
    res = apps_mod.apps_remote(D, op, 40, **kw)
    return res.get("ok"), res.get("extra") or {}, res.get("error")


def rel(what, **kw):
    return remote("relevance", do=what, **kw)


def screen(name):
    path = OUT / f"screen-{name}.png"
    path.write_bytes(subprocess.run([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True).stdout)
    return path


def save(name, out):
    """A tool answer: str (JSON) or a multimodal dict. → (json dict, png path?)"""
    png = None
    if isinstance(out, dict) and out.get("_multimodal"):
        data = json.loads(out["text_summary"])
        for part in out["content"]:
            if part.get("type") == "image_url":
                url = part["image_url"]["url"]
                png = OUT / f"{name}.png"
                png.write_bytes(base64.b64decode(url.split(",", 1)[1]))
    else:
        data = json.loads(out)
    (OUT / f"{name}.json").write_text(json.dumps(data, indent=1, ensure_ascii=False))
    print(f"  {name}: ok={data.get('ok')} {data.get('error') or ''} {(data.get('detail') or data.get('outcome') or '')[:200]}" + (f" png={png}" if png else ""), flush=True)
    return data, png


def real_state():
    _, r, _ = rel("state")
    _, c, _ = rel("compose")
    tab = c.get("tab") or {}
    report = dict(r.get("report") or {})
    return {"stores": r.get("stores"), "person": r.get("person"), "offset": r.get("offset_ms"), "outbox": r.get("outbox"),
            "pins": report.get("pins"), "shown_now": report.get("shown_now"), "device": report.get("device"),
            "tab": {"items": [(i.get("key"), i.get("size"), i.get("promoted")) for i in tab.get("items", [])],
                    "hidden": [(h.get("key"), h.get("reason"), h.get("until")) for h in tab.get("hidden", [])]}}


# Setup: the smoke-coffee app with the catalog's coffee spec (a real push, before the baseline).
catalog = json.loads((IOS / "infra/relay-browser/relevance/catalog.json").read_text())
coffee = next(s for s in catalog["scenarios"] if s["id"] == "coffee-restock")
status, listed = api("GET", "/v1/apps?user_id=" + USER)
existing = [x for x in (listed.get("apps", []) if status == 200 else []) if x.get("slug") == "smoke-coffee"]
if existing:
    app = existing[0]
else:
    status, app = api("POST", "/v1/apps", {"user_id": USER, "channel_id": CHANNEL, "slug": "smoke-coffee", "name": "Smoke Coffee", "icon": "☕", "color": "#8b5a2b"})
APP = app.get("id", "smoke-coffee")
print("app", APP, flush=True)
for change in coffee["run"].get("data", []):
    api("DELETE", f"/v1/apps/{APP}/data/{change['key']}")
files, info, refusal = smoke.coffee_files(coffee["spec"])
status, pushed = api("POST", f"/v1/apps/{APP}/versions", {"files": files, "message": "coffee with relevance (P5 e2e, Android)"})
check("setup: push with relevance lock", status in (200, 201), f"{status} {pushed}")
for i, e in enumerate(coffee["base"].get("events", [])):
    api("POST", f"/v1/apps/{APP}/events", {"events": [dict(e, id=f"smoke-base-{i}")]})
remote("tab")
remote("pull")
rel("set-now", at=0)
rel("sync")
time.sleep(4)
TARGET = f"widget:{APP}/buy"
exp = {e.get("rule") + ("@hub" if e.get("surface") == "hub" else ""): e["at"] for e in coffee["expect"]}
ev = coffee["run"]["events"]
data = coffee["run"]["data"]

before = real_state()
(OUT / "real-before.json").write_text(json.dumps(before, indent=1))
st, server_events_before = api("GET", f"/v1/apps/{APP}/events?after=0")
st2, rel_before = api("GET", f"/v1/relevance?user_id={USER}")
screen_before = screen("before")
DEVICE_ID = (before.get("device") or {}).get("id")
check("setup: the device has the app's store", APP in (before["stores"] or {}), list((before["stores"] or {}).keys()))

# 1. explain on the device, now.
d, _ = save("01-explain-now", relay_relevance({"action": "explain", "device": True, "target": TARGET}))
check("explain(device): answered by the Android device", d.get("ok") and (d.get("device") or {}).get("platform") == "android",
      {k: d.get(k) for k in ("ok", "error", "detail", "computed", "device")})
check("explain(device): flat §8 shape", all(k in d for k in ("target", "at", "surface", "engine", "spec", "verdict", "lets", "rules", "person", "inputs")), sorted(d.keys()))
rules = d.get("rules") or []
check("explain(device): trace ends at the matched rule", bool(rules) and rules[-1].get("matched") is True and rules[-1].get("rule") == (d.get("verdict") or {}).get("rule"), rules)
check("explain(device): inputs tz IANA + last_events", (d.get("inputs") or {}).get("tz", "").count("/") >= 1 and isinstance((d.get("inputs") or {}).get("last_events"), list), d.get("inputs"))

# 2. explain at the catalog's "ordering" time with the started event as `with`.
w = {"events": [{"app": APP, "type": ev[0]["type"], "at": ev[0]["t"]}]}
d, _ = save("02-explain-with-started", relay_relevance({"action": "explain", "device": True, "target": TARGET, "at": exp["ordering"], "with": w}))
check("explain(with started, at ordering): ordering 80", (d.get("verdict") or {}).get("rule") == "ordering" and (d.get("verdict") or {}).get("priority") == 80, d.get("verdict") or d)
check("explain(with): composition promoted", (d.get("composition") or {}).get("section") in ("promoted", "pinned"), d.get("composition"))

# 3. explain: the hub surface at the in-transit time with done + data.
w3 = {"events": [{"app": APP, "type": e["type"], "props": e.get("props"), "at": e["t"]} for e in ev],
      "data": [{"app": APP, "key": x["key"], "value": x["value"], "at": x["t"]} for x in data]}
d, _ = save("03-explain-hub-in-transit", relay_relevance({"action": "explain", "device": True, "target": TARGET, "surface": "hub",
                                                           "at": exp["in_transit@hub"] if "in_transit@hub" in exp else exp["in_transit"], "with": w3}))
check("explain(hub, with done+data): in_transit", (d.get("verdict") or {}).get("rule") == "in_transit", d.get("verdict") or d)

# 4. snapshot apps now, as at "empty" (promoted), with the run → ordered (hidden), dark at confirm.
d, png = save("04-snapshot-apps-now", relay_relevance({"action": "snapshot", "surface": "apps"}))
tiles = d.get("tiles") or []
check("snapshot apps: device picture", d.get("ok") and png is not None and d.get("rendered_on") in ("phone", "tablet"),
      {k: d.get(k) for k in ("ok", "error", "detail", "computed", "fallback_reason")})
check("snapshot apps: others are anonymous", all((t.get("target") is None) == (not t.get("mine")) for t in tiles) and any(not t.get("mine") for t in tiles), tiles[:6])
mine = [t for t in tiles if t.get("mine")]
size = d.get("image_size") or [0, 0]
check("snapshot apps: grid picture readable (>= 700 px wide)", size[0] >= 700, size)
check("snapshot apps: own tile listed", any(t.get("target") == TARGET for t in mine), mine)
d, png = save("05-snapshot-apps-empty", relay_relevance({"action": "snapshot", "surface": "apps", "at": exp["empty"]}))
own = next((t for t in d.get("tiles") or [] if t.get("target") == TARGET), {})
check("snapshot apps at empty: promoted, 90", own.get("promoted") is True and own.get("priority") == 90, own)
d, png = save("06-snapshot-apps-ordered-with", relay_relevance({"action": "snapshot", "surface": "apps", "at": exp["ordered"], "with": w3}))
hid = [h for h in d.get("hidden") or [] if h.get("target") == TARGET]
check("snapshot apps at ordered with run: hidden with reason", bool(hid) and (hid[0].get("reason") or "").startswith("Ordered"), d.get("hidden"))
st_me, me = smoke.http(base, token, "GET", "/api/v4/users/me")
BOT = me.get("id")
own_apps = {x["id"] for x in listed.get("apps", []) if (x.get("bot_user_id") or BOT) == BOT} | {APP}


def owned(k):
    if k.startswith("hub:"):
        return k.startswith(f"hub:{BOT}.")
    return k.split(":", 1)[1].split("/", 1)[0] in own_apps


check("snapshot verdicts: own only", all(owned(k) for k in (d.get("verdicts") or {})), [k for k in (d.get("verdicts") or {}) if not owned(k)])
check("snapshot hidden: own only", all(owned(h.get("target") or "") for h in d.get("hidden") or []), d.get("hidden"))
d, png = save("07-snapshot-apps-confirm-dark", relay_relevance({"action": "snapshot", "surface": "apps", "at": exp["confirm"], "theme": "dark",
                                                                 "with": {"events": [{"app": APP, "type": e["type"], "at": e["t"]} for e in ev[:2]]}}))
own = next((t for t in d.get("tiles") or [] if t.get("target") == TARGET), {})
check("snapshot apps at confirm (dark): m, 95", own.get("size") == "m" and own.get("priority") == 95 and d.get("theme") == "dark", own)

# 5. Hub snapshots.
d, png = save("08-snapshot-hub-now", relay_relevance({"action": "snapshot", "surface": "hub"}))
check("snapshot hub: device picture with units", d.get("ok") and png is not None and isinstance(d.get("units"), dict),
      {k: d.get(k) for k in ("ok", "error", "detail", "units", "fallback_reason")})
check("snapshot hub: own tiles only named", all((t.get("target") is None) == (not t.get("mine")) for t in d.get("tiles") or []), d.get("tiles"))
check("snapshot hub: own targets only", all(owned(t.get("target")) for t in d.get("tiles") or [] if t.get("target")) and all(owned(k) for k in d.get("verdicts") or {}),
      [d.get("tiles"), list((d.get("verdicts") or {}).keys())])
d, png = save("09-snapshot-hub-in-transit", relay_relevance({"action": "snapshot", "surface": "hub", "at": exp["ordered"], "with": w3}))
check("snapshot hub (with run): ok", d.get("ok") and png is not None, {k: d.get(k) for k in ("ok", "error", "detail")})

# 6. widget_snapshot face.
for face in ("ordering", "confirm", "empty"):
    d, png = save(f"10-face-{face}", relay_widget_snapshot({"app": APP, "widget": "buy", "face": face, "theme": "light"}))
    reports = d.get("widgets") or []
    check(f"widget_snapshot face={face}: rendered, face echoed", d.get("ok") and png is not None and bool(reports) and d.get("face", (reports[0] if reports else {}).get("face")) == face,
          {k: d.get(k) for k in ("ok", "error", "detail", "outcome", "face", "face_note")})
d, _ = save("11-face-unknown", relay_widget_snapshot({"app": APP, "widget": "buy", "face": "no-such-face"}))
check("widget_snapshot unknown face: bad_args", d.get("ok") is False and d.get("error") == "bad_args", d)

# After: nothing real changed.
time.sleep(2)
after = real_state()
(OUT / "real-after.json").write_text(json.dumps(after, indent=1))
st, server_events_after = api("GET", f"/v1/apps/{APP}/events?after=0")
st2, rel_after = api("GET", f"/v1/relevance?user_id={USER}")
screen_after = screen("after")
check("no real events, state or outbox on the device", before["stores"] == after["stores"] and before["outbox"] == after["outbox"],
      [before["stores"], after["stores"], before["outbox"], after["outbox"]])
check("no real events on the server", len(server_events_before.get("events") or []) == len(server_events_after.get("events") or []),
      [len(server_events_before.get("events") or []), len(server_events_after.get("events") or [])])
check("person unchanged (pins, Show Now, snoozes, Show Less), no clock offset", before["person"] == after["person"] and before["pins"] == after["pins"]
      and before["shown_now"] == after["shown_now"] and not after["offset"], [before["person"], after["person"], after["offset"]])
check("the tab unchanged", before["tab"] == after["tab"], [before["tab"], after["tab"]])


def this_device(r):
    for x in (r or {}).get("devices") or []:
        dev = x.get("device")
        if (dev.get("id") if isinstance(dev, dict) else dev) == DEVICE_ID:
            return {k: v for k, v in x.items() if k not in ("reported_at", "updated_at")}
    return None


check("device report on the server unchanged (but its time)", this_device(rel_before) is not None
      and json.dumps(this_device(rel_before), sort_keys=True) == json.dumps(this_device(rel_after), sort_keys=True), "differs (see JSON)")
(OUT / "server-relevance-before.json").write_text(json.dumps(rel_before, indent=1))
(OUT / "server-relevance-after.json").write_text(json.dumps(rel_after, indent=1))
same = hashlib.sha256(screen_before.read_bytes()).hexdigest() == hashlib.sha256(screen_after.read_bytes()).hexdigest()
print("screen identical bytes:", same)
(OUT / "checks.json").write_text(json.dumps(checks, indent=1))
print("%d/%d passed" % (sum(c["ok"] for c in checks), len(checks)))
