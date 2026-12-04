#!/usr/bin/env python3
"""Parallel agent tasks, phase 0: what N staged agent pages cost (memory, CPU) on the emulator.

    Tools/relay-agent-tasks-measure.py --out DIR [--serial emulator-5554] [--ns 1,2,3,4,5,6] [--idle-s 30] [--active-s 30] [--urls a,b,c]

Needs an afatDebug build with the debug remote's probe ops (`probe-pages`, `probe-state`, `probe-scroll`,
`probe-close`, `probe-force-visible`: RelayAgentStageProbe) and a signed-in account. For each N the app is force-stopped
and relaunched (a fresh process and no renderer), then:
  1. baseline: 15 s settle, meminfo of the app, CPU of the app for 15 s;
  2. N probe pages on the stage (page i loads urls[i % len], default the three URLS), wait until each reports progress 100 (max 90 s), 5 s settle;
  3. idle 30 s: `top -b` samples every 3 s and /proc/<pid>/stat CPU deltas of the app and its renderer(s); then meminfo;
  4. active 30 s: every page scrolls by 700 CSS px every 2 s (in-app timer, no adb per tick); CPU as in 3; meminfo;
  5. the pages close.
Raw output per N under DIR/n<N>/, a summary in DIR/summary.json.
"""
import argparse, json, os, re, subprocess, time, uuid

ADB = os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")
PACKAGE = "org.relaychat.android.debug"
URLS = ["https://en.wikipedia.org/wiki/Eiffel_Tower", "https://github.com/torvalds/linux", "https://www.bbc.com/news"]


class Dev:
    def __init__(self, serial):
        self.serial = serial

    def adb(self, *args, timeout=120):
        r = subprocess.run([ADB, "-s", self.serial] + list(args), capture_output=True, timeout=timeout)
        return r.stdout.decode(errors="replace")

    def sh(self, cmd, timeout=120):
        return self.adb("shell", cmd, timeout=timeout)

    def remote(self, op, wait=30, **extras):
        rid = uuid.uuid4().hex[:10]
        cmd = ["am", "broadcast", "-a", "org.relaychat.DEBUG_AGENT", "-p", PACKAGE, "--es", "op", op, "--es", "rid", rid]
        for k, v in extras.items():
            cmd += ["--es", k, "'%s'" % str(v).replace("'", "'\\''")]
        self.sh(" ".join(cmd))
        end = time.time() + wait
        while time.time() < end:
            raw = self.sh("run-as %s cat files/relay-agent-%s.json" % (PACKAGE, rid))
            if raw.startswith("{"):
                self.sh("run-as %s rm -f files/relay-agent-%s.json" % (PACKAGE, rid))
                return json.loads(raw)
            time.sleep(0.3)
        return {"ok": False, "error": "no answer (op %s)" % op}

    def processes(self):
        """{pid: (user, name)} of the app, its isolated helpers and every WebView sandboxed renderer."""
        out = {}
        for line in self.sh("ps -A -o PID,PPID,USER,NAME").splitlines()[1:]:
            parts = line.split()
            if len(parts) < 4:
                continue
            pid, ppid, user, name = parts[0], parts[1], parts[2], " ".join(parts[3:])
            if PACKAGE in name or "sandboxed_process" in name:
                out[pid] = {"ppid": ppid, "user": user, "name": name}
        return out

    def renderer_hosts(self):
        """Which app each sandboxed renderer serves (dumpsys activity services: the app that binds the service)."""
        return self.sh("dumpsys activity processes | grep -E 'sandboxed_process|isolatedEntryPoint|hostingRecord|PID #|pid='")


def meminfo(dev, pid):
    raw = dev.sh("dumpsys meminfo %s" % pid, timeout=60)
    pss = rss = swap = None
    m = re.search(r"TOTAL PSS:\s+(\d+)", raw)
    if m:
        pss = int(m.group(1))
    m = re.search(r"TOTAL RSS:\s+(\d+)", raw)
    if m:
        rss = int(m.group(1))
    m = re.search(r"TOTAL SWAP PSS:\s+(\d+)", raw)
    if m:
        swap = int(m.group(1))
    if pss is None:
        m = re.search(r"^\s*TOTAL\s+(\d+)", raw, re.M)
        if m:
            pss = int(m.group(1))
    return {"pss_kb": pss, "rss_kb": rss, "swap_pss_kb": swap}, raw


def proc_ticks(dev, pids):
    """utime+stime ticks per pid (root: isolated renderers' /proc is not the shell's)."""
    if not pids:
        return {}
    raw = dev.sh("su 0 sh -c 'for p in %s; do echo $p $(cat /proc/$p/stat 2>/dev/null); done'" % " ".join(pids))
    out = {}
    for line in raw.splitlines():
        parts = line.split()
        if len(parts) < 2:
            continue
        pid = parts[0]
        rest = " ".join(parts[1:])
        if ")" not in rest:
            continue
        fields = rest[rest.rindex(")") + 2:].split()
        # after "(comm) ": state(0) ppid(1) ... utime is field 14 → index 11, stime index 12
        out[pid] = int(fields[11]) + int(fields[12])
    return out


def cpu_window(dev, pids, seconds, label, nd):
    """top samples (3 s) and /proc tick deltas over `seconds`; % of one core."""
    t0 = time.time()
    ticks0 = proc_ticks(dev, pids)
    n = max(1, int(seconds // 3))
    top = dev.sh("top -b -d 3 -n %d -p %s -o PID,%%CPU,RES,NAME" % (n + 1, ",".join(pids)), timeout=seconds + 60)
    ticks1 = proc_ticks(dev, pids)
    el = time.time() - t0
    with open(os.path.join(nd, "top-%s.txt" % label), "w") as f:
        f.write(top)
    # top: per pid, the samples after the first (the first is since the process started)
    samples = {}
    for block in top.split("Tasks:")[2:]:
        for line in block.splitlines():
            parts = line.split()
            if len(parts) >= 3 and parts[0] in pids:
                try:
                    samples.setdefault(parts[0], []).append(float(parts[1]))
                except ValueError:
                    pass
    hz = 100.0
    res = {}
    for p in pids:
        d = (ticks1.get(p, 0) - ticks0.get(p, 0)) if p in ticks0 and p in ticks1 else None
        s = samples.get(p, [])
        res[p] = {
            "proc_cpu_pct": round(d / hz / el * 100, 2) if d is not None else None,
            "top_mean_pct": round(sum(s) / len(s), 2) if s else None,
            "top_max_pct": max(s) if s else None,
            "top_samples": s,
        }
    return {"seconds": round(el, 1), "per_pid": res}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--out", required=True)
    ap.add_argument("--ns", default="1,2,3,4,5,6")
    ap.add_argument("--idle-s", type=int, default=30)
    ap.add_argument("--active-s", type=int, default=30)
    ap.add_argument("--load-timeout-s", type=int, default=90)
    ap.add_argument("--urls", default=",".join(URLS), help="comma list; page i loads urls[i %% len]")
    ap.add_argument("--force-visible", action="store_true", help="pages forceVisible as while their task works")
    a = ap.parse_args()
    dev = Dev(a.serial)
    os.makedirs(a.out, exist_ok=True)
    urls = a.urls.split(",")
    summary = {"serial": a.serial, "urls": urls, "started": time.strftime("%Y-%m-%d %H:%M:%S"),
               "device": {"sdk": dev.sh("getprop ro.build.version.sdk").strip(), "cpus": dev.sh("nproc").strip(),
                          "memtotal": dev.sh("grep MemTotal /proc/meminfo").strip(),
                          "webview": dev.sh("dumpsys webviewupdate | grep -i 'current webview package'").strip(),
                          "wm_size": dev.sh("wm size").strip()},
               "runs": []}
    for n in [int(x) for x in a.ns.split(",")]:
        nd = os.path.join(a.out, "n%d" % n)
        os.makedirs(nd, exist_ok=True)
        print("== N=%d" % n, flush=True)
        run = {"n": n}
        dev.sh("am force-stop " + PACKAGE)
        time.sleep(2)
        dev.sh("am start -W -n %s/org.telegram.messenger.DefaultIcon" % PACKAGE)
        # the session must be up for the remote
        for _ in range(40):
            if dev.remote("probe-state", wait=5).get("ok"):
                break
            time.sleep(1)
        time.sleep(15)
        app = dev.sh("pidof " + PACKAGE).strip().split()[0]
        procs0 = dev.processes()
        run["app_pid"] = app
        run["procs_before"] = procs0
        mi, raw = meminfo(dev, app)
        open(os.path.join(nd, "meminfo-app-baseline.txt"), "w").write(raw)
        run["baseline_mem"] = {"app": mi}
        run["baseline_cpu"] = cpu_window(dev, [app], 15, "baseline", nd)
        open(os.path.join(nd, "proc-meminfo-baseline.txt"), "w").write(dev.sh("cat /proc/meminfo"))
        # pages
        t0 = time.time()
        r = dev.remote("probe-pages", n=n, urls=",".join(urls))
        run["open"] = r
        loaded_s = None
        state = {}
        while time.time() - t0 < a.load_timeout_s:
            state = (dev.remote("probe-state").get("extra") or {})
            pages = state.get("pages") or []
            if len(pages) == n and all(p.get("progress") == 100 for p in pages):
                loaded_s = round(time.time() - t0, 1)
                break
            time.sleep(1)
        run["loaded_s"] = loaded_s
        run["state_loaded"] = state
        print("  loaded in %s s" % loaded_s, flush=True)
        if a.force_visible:
            dev.remote("probe-force-visible", on=1)
        time.sleep(5)
        procs = dev.processes()
        new = {p: v for p, v in procs.items() if p not in procs0}
        renderers = [p for p, v in procs.items() if "sandboxed_process" in v["name"] and p not in procs0]
        run["procs_after_open"] = procs
        run["new_processes"] = new
        run["renderer_pids"] = renderers
        open(os.path.join(nd, "processes.txt"), "w").write(dev.sh("ps -A -o PID,PPID,USER,RSS,STIME,NAME"))
        open(os.path.join(nd, "activity-processes.txt"), "w").write(dev.renderer_hosts())
        pids = [app] + renderers
        # idle
        run["idle_cpu"] = cpu_window(dev, pids, a.idle_s, "idle", nd)
        mem = {}
        for p in pids:
            mi, raw = meminfo(dev, p)
            mem[p] = mi
            open(os.path.join(nd, "meminfo-idle-%s.txt" % p), "w").write(raw)
        run["idle_mem"] = mem
        open(os.path.join(nd, "proc-meminfo-idle.txt"), "w").write(dev.sh("cat /proc/meminfo"))
        # active
        dev.remote("probe-scroll", on=1, period_ms=2000, dy=700)
        run["active_cpu"] = cpu_window(dev, pids, a.active_s, "active", nd)
        st = dev.remote("probe-state").get("extra") or {}
        dev.remote("probe-scroll", on=0)
        run["state_active"] = st
        mem = {}
        for p in pids:
            mi, raw = meminfo(dev, p)
            mem[p] = mi
            open(os.path.join(nd, "meminfo-active-%s.txt" % p), "w").write(raw)
        run["active_mem"] = mem
        run["procs_end"] = dev.processes()
        # alive check: lmk kills, renderer gone?
        run["renderers_alive_end"] = [p for p in renderers if p in run["procs_end"]]
        open(os.path.join(nd, "logcat-lmk.txt"), "w").write(dev.sh("logcat -d -b main,system,events -t 3000 | grep -iE 'lowmemorykiller|lmkd|kill.*sandboxed|RenderProcessGone|onRenderProcessGone|am_kill'"))
        dev.remote("probe-close")
        summary["runs"].append(run)
        json.dump(run, open(os.path.join(nd, "run.json"), "w"), indent=1)
        json.dump(summary, open(os.path.join(a.out, "summary.json"), "w"), indent=1)
        def tot(m):
            return sum((v.get("pss_kb") or 0) for v in m.values())
        print("  idle PSS app+renderers %d MB (baseline app %d MB), active %d MB; renderers %s" % (
            tot(run["idle_mem"]) / 1024, (run["baseline_mem"]["app"]["pss_kb"] or 0) / 1024, tot(run["active_mem"]) / 1024, renderers), flush=True)
    summary["ended"] = time.strftime("%Y-%m-%d %H:%M:%S")
    json.dump(summary, open(os.path.join(a.out, "summary.json"), "w"), indent=1)


if __name__ == "__main__":
    main()
