#!/usr/bin/env python3
"""Contract v2 on the device (docs/relay/AGENT-BROWSER.md §4.10, §5 B1), with the real plugin and Relay on emulator-5554:

  1. no browser: snapshot answers no_browser and status "no browser is open" at once, without a prompt
  2. cancel of a running wait (the plugin's cancel → the device's cancel event): it stops early, cancelled
  3. cancel of a queued command while a wait runs: answered cancelled at once
  4. a forced WebSocket reconnect (resume) while a wait runs, and a command sent while the socket reconnects
  5. the app killed mid-wait (am force-stop) and launched again: app_restarted with phase executing
  6. the app in the background (HOME): a snapshot is not claimed (client_unavailable after the ack window),
     page_text is claimed (unknown_page, or the kept copy of the last page: the browsing context, phase B3)
  7. --one: one command printed as JSON (the smoke script's --one, run as a child process)
Uses the smoke script's --one as a child process where the iOS durability run does. Writes contract.json to --shots.

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-device-contract.py --user <person> --channel <DM> --shots DIR
"""
import argparse, importlib.util, json, os, subprocess, sys, threading, time, uuid

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
PKG = smoke.PACKAGE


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
    checks, results = [], {}

    def check(label, ok, detail=""):
        checks.append({"check": label, "ok": bool(ok), "detail": detail})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + str(detail)[:220] if detail != "" else ""))

    def cmd(action, args=None, timeout=60, cid=None):
        r = smoke.command(base, token, a.user, a.channel, action, args, timeout, cid)
        r.pop("image_base64", None)
        print(f"=== {action} {json.dumps(args or {})} -> ok={r.get('ok')} {r.get('error') or ''} {(r.get('outcome') or r.get('detail') or '')[:150]} ({r['_seconds']}s)")
        return r

    def background(fn):
        box = {}
        t = threading.Thread(target=lambda: box.setdefault("v", fn()), daemon=True)
        t.start()
        return t, box

    def cancel(cid):
        return smoke.http(base, token, "POST", smoke.PLUGIN + f"/v2/commands/{cid}/cancel")

    def launch():
        d.adb("shell", "am start -W -n %s/org.telegram.messenger.DefaultIcon" % PKG)
        time.sleep(5)

    # 1
    d.remote("close-browser")
    asked_before = sum("consent asked" in e for e in (d.remote("state").get("extra") or {}).get("events", []))
    r = cmd("snapshot")
    check("1 no browser: snapshot answers no_browser", r.get("error") == "no_browser", r.get("outcome"))
    r = cmd("status")
    check("1 no browser: status answers 'no browser is open'", r.get("ok") and r.get("outcome") == "no browser is open")
    st = d.remote("state").get("extra") or {}
    check("1 no prompt was shown", not st.get("consentVisible") and sum("consent asked" in e for e in st.get("events", [])) == asked_before)

    with smoke.ConsentAnswerer(d):
        cmd("open", {"url": "http://127.0.0.1:8893/index.html"})

    # 2 cancel running
    cid = str(uuid.uuid4())
    t, box = background(lambda: cmd("wait", {"seconds": 10}, 30, cid))
    time.sleep(2.5)
    started = time.time()
    status, view = cancel(cid)
    t.join(30)
    r = box.get("v") or {}
    check("2 cancel of a running wait: cancel_requested_running", view.get("outcome") == "cancel_requested_running", view)
    check("2 the wait stopped early and answered cancelled", r.get("error") == "cancelled" and time.time() - started < 5, (r.get("outcome"), round(time.time() - started, 1)))

    # 3 cancel queued
    w = str(uuid.uuid4())
    q = str(uuid.uuid4())
    t1, b1 = background(lambda: cmd("wait", {"seconds": 6}, 30, w))
    time.sleep(1.5)
    t2, b2 = background(lambda: cmd("snapshot", None, 30, q))
    time.sleep(1.5)
    started = time.time()
    status, view = cancel(q)
    t2.join(30)
    r = b2.get("v") or {}
    check("3 cancel of a queued command: answered cancelled before the wait ended",
          r.get("error") == "cancelled" and "before it ran" in (r.get("outcome") or "") and time.time() - started < 3, (r.get("outcome"), round(time.time() - started, 1)))
    t1.join(30)
    check("3 the running wait finished normally", (b1.get("v") or {}).get("ok"), (b1.get("v") or {}).get("outcome"))

    # 5 relaunch mid-wait
    cid = str(uuid.uuid4())
    proc = subprocess.Popen([sys.executable, os.path.join(HERE, "relay-agent-browser-smoke.py"), "--user", a.user, "--channel", a.channel,
                             "--one", "wait", "--args", '{"seconds": 15}', "--id", cid, "--timeout", "60"], stdout=subprocess.PIPE, text=True,
                            env=dict(os.environ))
    time.sleep(3.0)
    phase = ((d.remote("state").get("extra") or {}).get("pending") or {}).get(cid)
    check("5 the wait's phase is saved as executing", phase == "executing", phase)
    d.adb("shell", "am force-stop " + PKG)
    time.sleep(1.0)
    launch()
    out, _ = proc.communicate(timeout=90)
    r = json.loads(out.strip().splitlines()[-1])
    results["relaunch"] = r
    check("5 after a relaunch the command answers app_restarted, phase executing (via --one)", r.get("error") == "app_restarted" and r.get("phase") == "executing", r)
    st = d.remote("state").get("extra") or {}
    check("5 the relaunch report is in the events", any("app_restarted" in e for e in st.get("events", [])), st.get("events"))

    # 6 background
    d.adb("shell", "input keyevent KEYCODE_HOME")
    time.sleep(2.0)
    r = cmd("snapshot", None, 20)
    check("6 background: a page command is not claimed (client_unavailable)", r.get("error") == "client_unavailable", r)
    r = cmd("page_text", None, 20)
    # Claimed (not client_unavailable): unknown_page when the phone kept nothing, else the kept copy of the last page
    # (phase 3, §11.3: source "snapshot"); which one depends on what the device browsed before.
    check("6 background: page_text is claimed and answered", r.get("error") == "unknown_page" or (r.get("ok") and r.get("source") == "snapshot"), r)
    launch()
    st = d.remote("state").get("extra") or {}
    check("6 the device says why it did not claim", any("not claimed (background)" in e for e in st.get("events", [])), st.get("events", [])[-4:])
    with smoke.ConsentAnswerer(d):
        cmd("open", {"url": "http://127.0.0.1:8893/index.html"})

    # 7 --one
    one = subprocess.run([sys.executable, os.path.join(HERE, "relay-agent-browser-smoke.py"), "--user", a.user, "--channel", a.channel,
                          "--one", "status"], capture_output=True, text=True, env=dict(os.environ), timeout=120)
    r = json.loads(one.stdout.strip().splitlines()[-1])
    check("7 --one status prints the result as JSON", r.get("ok") is True and "_id" in r, r.get("outcome"))
    # 4 reconnect (last: after a resumed reconnect Mattermost keeps the person "offline" until the next fresh connect,
    # and the plugin then refuses new commands with 409 "no Relay client online"; see AGENT-BROWSER.md §9)
    t, box = background(lambda: cmd("wait", {"seconds": 4}, 30))
    time.sleep(1.0)
    d.remote("ws-reconnect")
    r2 = cmd("snapshot", None, 30)
    t.join(30)
    check("4 a wait across a forced WebSocket reconnect answers", (box.get("v") or {}).get("ok"), (box.get("v") or {}).get("outcome"))
    check("4 a command sent while the socket reconnects is delivered", r2.get("ok"), r2.get("outcome"))

    json.dump({"checks": checks, "results": results}, open(os.path.join(a.shots, "contract.json"), "w"), indent=1, ensure_ascii=False)
    failed = [c for c in checks if not c["ok"]]
    print(f"\n{len(checks) - len(failed)}/{len(checks)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
