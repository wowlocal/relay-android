#!/usr/bin/env python3
"""The pointer-probe table on Android (docs/relay/AGENT-BROWSER.md §4.2; iOS docs "Taps"): how the seven tap handlers
of tools/relay-agent-browser-testpage/pointer-probe.html react to the agent's synthetic tap (extras.js, Android
order), to its native MotionEvent tap (ScriptRuntime.nativeTap), to the default strategy (auto), and to a real finger
(`adb shell input tap`, through InputDispatcher). Also logs the event order of a real finger, the synthetic tap and
the native tap on one button (every pointer, touch, mouse, focus and click event with its pointerType and isTrusted).

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-pointer-probe.py --user <person> --channel <DM> \\
        --shots DIR

Needs the page on 127.0.0.1:8893 (adb reverse tcp:8893 tcp:8893). Page state is read with the debug remote's js op.
Writes pointer-probe.json and pointer-probe.md (the table) to --shots.
"""
import argparse, importlib.util, json, os, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)

PATTERNS = ["p1", "p2", "p3", "p4", "p5", "p6", "p7"]
LABELS = {
    "p1": "p1 plain click", "p2": "p2 opens on pointerenter for a mouse, click toggles",
    "p3": "p3 touchend + preventDefault, click as fallback", "p4": "p4 touchstart only",
    "p5": "p5 select-like: pointerdown for mouse, click for touch", "p6": "p6 mouseenter opens, click toggles",
    "p7": "p7 press on pointerup after pointerdown (react-aria)"}

LOGGER = r"""
var b = document.querySelector('#%s button');
window.__probeLog = [];
var types = ['pointerover','pointerenter','pointerdown','pointermove','pointerup','pointercancel','pointerout','pointerleave',
  'touchstart','touchmove','touchend','touchcancel','mouseover','mouseenter','mousemove','mousedown','mouseup','mouseout',
  'mouseleave','focus','focusin','click'];
if (!window.__probeListeners) {
  window.__probeListeners = true;
  types.forEach(function (t) {
    window.addEventListener(t, function (e) {
      var target = document.querySelector('#' + window.__probeId + ' button');
      if (e.target !== target && !(target && target.contains(e.target))) return;
      window.__probeLog.push(t + (e.pointerType ? '(' + e.pointerType + ')' : '') + (e.isTrusted ? '' : '*'));
    }, true);
  });
}
window.__probeId = '%s';
b.scrollIntoView({block: 'center'});
return true;
"""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--page", default="http://127.0.0.1:8893/pointer-probe.html")
    ap.add_argument("--shots", default=".")
    ap.add_argument("--offscreen", action="store_true", help="the agent's taps on its staged page (AGENT-OFFSCREEN O1, D5); the finger column on the watched page")
    a = ap.parse_args()
    os.makedirs(a.shots, exist_ok=True)
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()
    device = smoke.Device(a.serial)
    if not a.offscreen:
        device.remote("offscreen", on="0")  # the person's browser (phases 1-8): the comparison run
    if a.offscreen:
        device.remote("offscreen", on="1")
        device.remote("stage-close")
        device.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (smoke.PACKAGE, a.channel))
        time.sleep(2.5)

    def cmd(action, args=None):
        r = smoke.command(base, token, a.user, a.channel, action, args, 60)
        print(f"  {action} {json.dumps(args or {})} -> ok={r.get('ok')} {(r.get('outcome') or r.get('error') or '')[:120]}")
        return r

    with smoke.ConsentAnswerer(device):
        r = cmd("open", {"url": a.page})
    if not r.get("ok"):
        sys.exit("open failed")
    r = cmd("snapshot", {"full": True})
    index = {}
    for p in PATTERNS:
        index[p] = smoke.find(r.get("observation"), p + " ")
    print("indexes:", index)

    def reset():
        device.js("window.probeReset(); return true")

    def state():
        return device.js("return window.probeState()")

    def result(p, s):
        if not isinstance(s, dict) or "error" in s:
            return "?"
        if p == "p1":
            return "✓" if s.get("p1") == 1 else ("✗ (%s clicks)" % s.get("p1"))
        return "✓" if s.get(p) else "✗"

    table = {p: {} for p in PATTERNS}
    raw = {}
    for mode in ["synthetic", "native", "auto"]:
        device.remote("input", mode=mode)
        for p in PATTERNS:
            reset()
            # Fresh index each time: the click's receipt observation renumbers nothing (forAgent keeps them).
            cmd("click", {"index": index[p]})
            time.sleep(0.4)
            s = state()
            table[p][mode] = result(p, s)
            raw[f"{mode}:{p}"] = {"state": s, "input": (device.remote("state").get("extra") or {}).get("lastInput")}
    device.remote("input", mode="auto")

    if a.offscreen:
        st = device.remote("state").get("extra") or {}
        print("offscreen: the agent's taps ran on the", st.get("hosting"), "page; the finger column on the watched page")
        device.screenshot(os.path.join(a.shots, "pointer-probe-offscreen-chat.png"))
        device.remote("watch")
        time.sleep(1.5)
    rect = device.remote("screen-rect").get("extra") or {}
    for p in PATTERNS:
        reset()
        device.js(LOGGER % (p, p))
        time.sleep(0.4)
        geo = device.js("var r = document.querySelector('#%s button').getBoundingClientRect(); var vv = window.visualViewport;"
                        " return {x: r.left + r.width / 2, y: r.top + r.height / 2, vvLeft: vv.offsetLeft, vvTop: vv.offsetTop, vvWidth: vv.width}" % p)
        scale = rect["width"] / geo["vvWidth"]
        x = int(rect["x"] + (geo["x"] - geo["vvLeft"]) * scale)
        y = int(rect["y"] + (geo["y"] - geo["vvTop"]) * scale)
        device.adb("shell", "input", "tap", str(x), str(y))
        time.sleep(0.8)
        s = state()
        table[p]["finger"] = result(p, s)
        log = device.js("return window.__probeLog")
        raw[f"finger:{p}"] = {"state": s, "tap": [x, y], "events": log}
        if p == "p1":
            device.screenshot(os.path.join(a.shots, "pointer-probe-finger.png"))

    # The event order on p1's button: finger (above), synthetic, native.
    orders = {"finger": raw["finger:p1"]["events"]}
    for mode in ["synthetic", "native"]:
        device.remote("input", mode=mode)
        reset()
        device.js(LOGGER % ("p1", "p1"))
        cmd("click", {"index": index["p1"]})
        time.sleep(0.4)
        orders[mode] = device.js("return window.__probeLog")
    device.remote("input", mode="auto")
    if a.offscreen:
        device.remote("unwatch")
        time.sleep(1.0)
        # The event orders above ran watched; once more staged.
        for mode in ["synthetic", "native"]:
            device.remote("input", mode=mode)
            reset()
            device.js(LOGGER % ("p1", "p1"))
            cmd("click", {"index": index["p1"]})
            time.sleep(0.4)
            orders[mode + " (staged)"] = device.js("return window.__probeLog")
        device.remote("input", mode="auto")
    cmd("close")
    if not a.offscreen:
        device.remote("offscreen", on="1")  # back to the default (on since O4)

    lines = ["| Pattern | synthetic (extras, Android order) | native MotionEvent | auto (chosen) | real finger (`adb shell input tap`) |",
             "| --- | --- | --- | --- | --- |"]
    for p in PATTERNS:
        lines.append(f"| {LABELS[p]} | {table[p]['synthetic']} | {table[p]['native']} | {table[p]['auto']} | {table[p]['finger']} |")
    md = "\n".join(lines) + "\n\nEvent order on p1 (`*` = untrusted):\n\n"
    for k, v in orders.items():
        md += f"- {k}: {', '.join(v) if isinstance(v, list) else v}\n"
    print("\n" + md)
    open(os.path.join(a.shots, "pointer-probe.md"), "w").write(md)
    json.dump({"table": table, "raw": raw, "orders": orders}, open(os.path.join(a.shots, "pointer-probe.json"), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, [{"file": "pointer-probe-finger.png", "caption": "pointer-probe.html in Relay's browser after a real finger tap on p1 (adb shell input tap)", "step": "pointer-probe"}])


if __name__ == "__main__":
    main()
