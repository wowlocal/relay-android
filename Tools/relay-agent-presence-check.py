#!/usr/bin/env python3
"""Relay's own presence after WebSocket reconnects (docs/relay/AGENT-BROWSER.md §9.9, §10): forces N reconnects of
bob's socket in the running app (the DEBUG_AGENT remote's `ws-reconnect`, resumed by default) and after each one reads
bob's Mattermost status (POST /users/status/ids with the bot's token) for a few seconds, then sends the plugin a
`status` command (no browser needed; the plugin refuses it with 409 "no Relay client online" while bob is offline).

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-presence-check.py --user <bob> --channel <DM> \\
        [--iterations 30] [--fresh] [--out FILE]

Counts the iterations that ended with bob offline (status read 4 s after the reconnect, and the command refused).
--fresh forgets the resume state before each reconnect (a new connection instead of a resumed one).
Exit 1 when any iteration ended offline.
"""
import argparse, importlib.util, json, os, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--iterations", type=int, default=30)
    ap.add_argument("--fresh", action="store_true")
    ap.add_argument("--settle", type=float, default=4.0, help="seconds after the reconnect before the verdict")
    ap.add_argument("--out")
    a = ap.parse_args()
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()
    d = smoke.Device(a.serial)

    def status():
        code, body = smoke.http(base, token, "POST", "/api/v4/users/status/ids", [a.user])
        return body[0]["status"] if code == 200 and isinstance(body, list) and body else "?(%s)" % code

    rows, offline, early_bad = [], 0, 0
    print("before:", status())
    for i in range(a.iterations):
        d.remote("ws-reconnect", fresh="1" if a.fresh else "0")
        t0 = time.time()
        early = {}
        th = __import__("threading").Thread(target=lambda: early.update(smoke.command(base, token, a.user, a.channel, "status", None, 15)))
        th.start()
        trace = []
        while time.time() - t0 < a.settle:
            trace.append((round(time.time() - t0, 1), status()))
            time.sleep(0.1)
        th.join(20)
        final = status()
        r = smoke.command(base, token, a.user, a.channel, "status", None, 15)
        refused = r.get("http") == 409 or "online" in str(r.get("error") or r.get("detail") or "")
        early_refused = early.get("http") == 409 or "online" in str(early.get("error") or early.get("detail") or "")
        bad = final == "offline" or refused
        rows_early = early_refused
        offline += bad
        changes = []
        for t, s in trace:
            if not changes or changes[-1][1] != s:
                changes.append((t, s))
        early_bad += rows_early
        rows.append({"i": i + 1, "trace": changes, "final": final, "command": r.get("outcome") or r.get("error") or r.get("detail"), "http": r.get("http"),
                     "offline": bad, "command_right_after": early.get("outcome") or early.get("error"), "refused_right_after": rows_early})
        print("%2d  %-60s final=%-8s right after: %-22s later: %s%s" % (i + 1, " ".join("%s:%s" % c for c in changes), final,
                                                       (early.get("outcome") or early.get("error") or "")[:22], (r.get("outcome") or r.get("error") or "")[:30], "  <-- OFFLINE" if bad else ""))
    print("\n%d/%d iterations ended with bob offline; %d/%d commands sent right after the reconnect were refused" % (offline, a.iterations, early_bad, a.iterations))
    if a.out:
        json.dump({"fresh": a.fresh, "iterations": a.iterations, "offline": offline, "refused_right_after": early_bad, "rows": rows}, open(a.out, "w"), indent=1)
    sys.exit(1 if offline or early_bad else 0)


if __name__ == "__main__":
    main()
