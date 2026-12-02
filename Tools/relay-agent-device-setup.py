#!/usr/bin/env python3
"""Prepares emulator-5554 for the agent browser suites (docs/relay/AGENT-BROWSER.md §6): clears the debug app, installs
the build, adds the adb reverses (8065 mmdev, 8893 test shop, 8894 session server, 8895 Android test pages), launches
it and signs in as bob through the DEBUG_LOGIN hook (SEED_USER_PASSWORD from the dev-server .env, never printed).

    Tools/relay-agent-device-setup.py [--apk PATH] [--user bob] [--no-clear]

Only bob: carol and dave are the iOS runs' users, and contract v2's first ack claims a command.
"""
import argparse, os, sys, time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-e2e"))
import relaye2e as r  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", default="/Volumes/X5/relay-android/build-ab/TMessagesProj_App/outputs/apk/afat/debug/app.apk")
    ap.add_argument("--user", default="bob")
    ap.add_argument("--no-clear", action="store_true")
    a = ap.parse_args()
    if a.user in ("carol", "dave"):
        sys.exit("carol and dave belong to the iOS runs: never sign them in on Android")
    d = r.Device()
    if not a.no_clear:
        d.clear_data()
        print("cleared", d.package)
    print(d.install(a.apk).strip().splitlines()[-1])
    # The notification prompt would pause the activity (the agent claims page commands only in front).
    d.shell("pm grant %s android.permission.POST_NOTIFICATIONS" % d.package, check=False)
    for port in (8065, 8893, 8894, 8895):
        d.reverse(port)
    d.logcat_clear()
    d.launch()
    time.sleep(4)
    if a.no_clear:
        return
    d.broadcast("org.relaychat.DEBUG_LOGIN", server=r.MM_URL, user=a.user, password=r.mm_password())
    ok = d.wait_log(r"DEBUG_LOGIN (ok|failed)[^\n]*", timeout=40, tags=["RelayDebug"])
    print("login:", ok.group(0) if ok else "no answer")
    if not ok or ok.group(1) != "ok":
        sys.exit(1)
    started = d.wait_log(r"RelayAgent.*started, device \S+", timeout=40, tags=["RelayAgent"])
    print("agent:", started.group(0) if started else "no session start in the log")


if __name__ == "__main__":
    main()
