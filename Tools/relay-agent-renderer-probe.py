#!/usr/bin/env python3
"""Minimized browsers and the shared renderer, measured on the emulator (docs/relay/AGENT-BROWSER.md §4.10, §8.2, §8.3).

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-renderer-probe.py --user <person> --channel <DM> --shots DIR

1. A browser (A) opened by the agent on the test article, then minimized (`release()`: detached and paused):
   evaluateJavascript latency, 10 ms timers and animation frames in 2 s, paused and with the page resumed as while a
   bot drives it; the agent's snapshot and screenshot on it (read-only: it stays minimized).
2. A second browser (B) on top: do A and B share a renderer (WebViewCompat.getWebViewRenderProcess, and the sandboxed
   processes in `ps`)?
3. B's page busy-loops for 60 s: does A still answer; the agent's snapshot on B answers page_frozen after the watchdog
   and the second signal; the renderer is terminated: which WebViews die (onRenderProcessGone), does the app survive,
   is the "Chrome crashed" alert suppressed; a new open and snapshot work afterwards.
Writes renderer-probe.json and screenshots to --shots.
"""
import argparse, importlib.util, json, os, re, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)

TICKS = ("var t = 0, f = 0, run = true; var i = setInterval(function () { t++; }, 10);"
         " (function loop() { if (!run) return; f++; requestAnimationFrame(loop); })();"
         " await new Promise(function (r) { setTimeout(r, 2000); }); run = false; clearInterval(i); return {timers: t, frames: f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--shots", default=".")
    a = ap.parse_args()
    os.makedirs(a.shots, exist_ok=True)
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()
    d = smoke.Device(a.serial)
    out, index = {}, []

    def cmd(action, args=None, timeout=60):
        r = smoke.command(base, token, a.user, a.channel, action, args, timeout)
        r.pop("image_base64", None)
        print(f"  {action} {json.dumps(args or {})} -> ok={r.get('ok')} {r.get('error') or ''} {(r.get('outcome') or '')[:140]} ({r['_seconds']}s)")
        return r

    def js(code, which="top", resume=False, timeout=10000):
        started = time.time()
        r = d.remote("js", wait=40, code=code, which=which, resume="1" if resume else "0", timeout=timeout)
        ex = r.get("extra") or {}
        res = ex.get("result") or {}
        return {"value": res.get("value"), "error": res.get("error") or r.get("error") or ex.get("frozen"), "ms": ex.get("ms"), "wall_s": round(time.time() - started, 2)}

    def renderers():
        r = d.remote("renderer").get("extra") or {}
        ps = d.adb("shell", "ps -A -o PID,USER,NAME").splitlines()
        sandboxed = [l.strip() for l in ps if "sandboxed_process" in l or "webview" in l.lower() and "privileged" in l.lower()]
        return {"webViews": r.get("webViews"), "pid": r.get("pid"), "renderer_processes": sandboxed}

    def shot(name, caption):
        time.sleep(0.6)
        d.screenshot(os.path.join(a.shots, name))
        index.append({"file": name, "caption": caption, "step": "renderer-probe"})

    with smoke.ConsentAnswerer(d):
        cmd("open", {"url": "http://127.0.0.1:8893/article.html"})
    out["A_shown_eval"] = js("return 1")
    out["A_shown_ticks"] = js(TICKS)
    d.remote("minimize")
    time.sleep(1.5)
    st = d.remote("state").get("extra") or {}
    out["A_minimized_hosting"] = st.get("topHosting")
    shot("renderer-01-minimized.png", "Browser A minimized into the tab strip (detached, paused)")
    out["A_minimized_eval"] = js("return 1", which="minimized")
    out["A_minimized_ticks_paused"] = js(TICKS, which="minimized", timeout=8000)
    out["A_minimized_ticks_resumed"] = js(TICKS, which="minimized", resume=True, timeout=8000)
    r = cmd("snapshot")
    out["A_minimized_snapshot"] = {"ok": r.get("ok"), "error": r.get("error"), "seconds": r["_seconds"], "url": r.get("url")}
    r = smoke.command(base, token, a.user, a.channel, "screenshot", {}, 60)
    img = r.pop("image_base64", None)
    if img:
        import base64
        open(os.path.join(a.shots, "renderer-02-minimized-screenshot.jpg"), "wb").write(base64.b64decode(img))
        index.append({"file": "renderer-02-minimized-screenshot.jpg", "caption": "The agent's screenshot of the minimized browser A (read-only: it stays minimized)", "step": "renderer-probe"})
    out["A_minimized_screenshot"] = {"ok": r.get("ok"), "outcome": r.get("outcome"), "image": bool(img), "seconds": r["_seconds"]}
    print("  screenshot on minimized:", out["A_minimized_screenshot"])
    st = d.remote("state").get("extra") or {}
    out["A_after_readonly_hosting"] = st.get("topHosting")

    # B on top (a tapped link opens a new browser while A stays minimized).
    d.remote("browse", url="http://127.0.0.1:8893/pointer-probe.html")
    time.sleep(4)
    out["renderers_two_browsers"] = renderers()
    print("  renderers:", json.dumps(out["renderers_two_browsers"])[:600])
    shot("renderer-03-two-browsers.png", "Browser B on top, A minimized below (the tab strip)")

    # B freezes for 60 s.
    out["B_freeze_start"] = js("setTimeout(function () { var e = Date.now() + 60000; while (Date.now() < e) {} }, 200); return 'scheduled'")
    time.sleep(1.0)
    out["A_while_B_frozen"] = js("return 1", which="minimized", resume=True, timeout=4000)
    print("  A while B frozen:", out["A_while_B_frozen"])
    gone_before = (d.remote("state").get("extra") or {}).get("renderGone")
    started = time.time()
    r = cmd("snapshot", timeout=60)
    out["B_frozen_snapshot"] = {"ok": r.get("ok"), "error": r.get("error"), "outcome": r.get("outcome"), "seconds": round(time.time() - started, 1)}
    time.sleep(2.5)
    st = d.remote("state").get("extra") or {}
    out["after_terminate"] = {"renderGone": st.get("renderGone"), "renderGoneBefore": gone_before, "lastRenderGone": st.get("lastRenderGone"),
                              "browserOpen": st.get("browserOpen"), "topHosting": st.get("topHosting"),
                              "browsersMinimized": st.get("browsersMinimized"), "events": st.get("events", [])[-5:]}
    out["app_pid_alive"] = d.adb("shell", "pidof org.relaychat.android.debug").strip()
    out["renderers_after"] = renderers()
    shot("renderer-04-after-terminate.png", "After page_frozen: the frozen browser closed and its renderer terminated, no 'Chrome crashed' alert")
    with smoke.ConsentAnswerer(d):
        r = cmd("open", {"url": "http://127.0.0.1:8893/index.html"})
    out["open_after"] = {"ok": r.get("ok"), "outcome": r.get("outcome")}
    r = cmd("snapshot")
    out["snapshot_after"] = {"ok": r.get("ok"), "elements": (r.get("observation") or "").count("\n[")}
    out["renderers_new"] = renderers()
    cmd("close")
    json.dump(out, open(os.path.join(a.shots, "renderer-probe.json"), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, index)
    print(json.dumps(out, indent=1)[:6000])


if __name__ == "__main__":
    main()
