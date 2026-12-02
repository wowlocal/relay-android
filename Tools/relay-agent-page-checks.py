#!/usr/bin/env python3
"""Main-world honesty checks (docs/relay/AGENT-BROWSER.md §4.1, §8.6) on Android's own test pages
(Tools/relay-agent-testpage/serve.py on 127.0.0.1:8895, adb reverse tcp:8895 tcp:8895):

  csp     a strict CSP page: observation, a tap, and the :hover emulation (adoptedStyleSheets, no <style> element)
  tamper  a page that replaced getBoundingClientRect, querySelectorAll, dispatchEvent, click, JSON.stringify and
          Array.prototype.map: the agent still lists, taps and types; the prelude reports the restores; the page keeps
          its own replacements afterwards
  frames  a same-origin iframe: does the document-start prelude run in it; the agent lists and taps its button

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-page-checks.py --user <person> --channel <DM> --shots DIR
"""
import argparse, importlib.util, json, os, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
BASE = "http://127.0.0.1:8895"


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
    checks, index = [], []

    def check(label, ok, detail=""):
        checks.append({"check": label, "ok": bool(ok), "detail": detail})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + str(detail)[:200] if detail != "" else ""))

    def cmd(action, args=None):
        r = smoke.command(base, token, a.user, a.channel, action, args, 60)
        r.pop("image_base64", None)
        print(f"=== {action} {json.dumps(args or {})} -> ok={r.get('ok')} {(r.get('outcome') or r.get('error') or '')[:160]}")
        return r

    def shot(name, caption):
        time.sleep(0.6)
        d.screenshot(os.path.join(a.shots, name))
        index.append({"file": name, "caption": caption, "step": "page-checks"})

    # CSP
    with smoke.ConsentAnswerer(d):
        r = cmd("open", {"url": BASE + "/csp.html"})
    obs = r.get("observation") or ""
    print(obs)
    hov = smoke.find(obs, "<hoverable>")
    check("csp: the :hover menu is listed as hoverable", hov is not None, obs.count("hoverable"))
    b = smoke.find(obs, "Count")
    cmd("click", {"index": b})
    check("csp: a tap counts (page state via js)", d.js("return document.getElementById('count').textContent") == "Clicks: 1")
    if hov is not None:
        r = cmd("hover", {"index": hov})
        link = smoke.find(r.get("observation"), "Settings")
        check("csp: hover reveals the CSS :hover submenu (its link is listed)", link is not None, r.get("observation", "")[:300])
        info = d.js("return {adopted: document.adoptedStyleSheets.length, styleElement: !!document.getElementById('__relay_hover_css'),"
                    " shown: getComputedStyle(document.querySelector('.sub')).display}")
        check("csp: the emulation is an adopted style sheet, not a <style> element", isinstance(info, dict) and info.get("adopted", 0) >= 1 and not info.get("styleElement"), info)
        shot("csp-hover.png", "Strict CSP page: hover opened the CSS :hover menu through an adopted style sheet")
        if link is not None:
            cmd("click", {"index": link})
            check("csp: the revealed link is tapped", d.js("return document.getElementById('picked').textContent") == "Picked: Settings")

    # Tamper
    r = cmd("navigate", {"url": BASE + "/tamper.html"})
    obs = r.get("observation") or ""
    print(obs)
    b = smoke.find(obs, "Count")
    name = smoke.find(obs, "Your name")
    check("tamper: the button and the field are listed despite the replaced built-ins", b is not None and name is not None)
    if b is not None:
        cmd("click", {"index": b})
        check("tamper: the tap counts", d.js("return document.getElementById('count').textContent") == "Clicks: 1")
    if name is not None:
        cmd("type", {"index": name, "text": "Ada"})
        check("tamper: typing lands", d.js("return document.getElementById('name').value") == "Ada")
    trust = (d.remote("trust").get("extra") or {})
    check("tamper: the prelude captured at document start and restored built-ins for the calls",
          (trust.get("trust") or {}).get("early") and (trust.get("trust") or {}).get("restored", 0) > 0, trust)
    page = d.js("return {stringify: JSON.stringify({a: 1}), rect: document.body.getBoundingClientRect().width, tampered: window.__tampered}")
    check("tamper: the page keeps its own replacements after the agent's calls", isinstance(page, dict) and page.get("stringify") == '"TAMPERED"' and page.get("rect") == 0, page)
    shot("tamper.png", "Tamper page: the agent listed, tapped and typed although the page replaced its built-ins")

    # Frames
    r = cmd("navigate", {"url": BASE + "/frames.html"})
    obs = r.get("observation") or ""
    inner = smoke.find(obs, "Inner button")
    check("frames: the iframe's button is listed", inner is not None, obs[:300])
    pre = d.js("var rx = /^__r[0-9a-f]{16}_p$/; return {top: Object.getOwnPropertyNames(window).filter(function (n) { return rx.test(n); }).length,"
               " frame: Object.getOwnPropertyNames(frames[0]).filter(function (n) { return rx.test(n); }).length}")
    check("frames: the document-start prelude ran in the same-origin iframe too", isinstance(pre, dict) and pre.get("frame") == 1, pre)
    if inner is not None:
        cmd("click", {"index": inner})
        check("frames: the iframe's button is tapped", d.js("return frames[0].document.getElementById('c').textContent") == "Inner: 1")
    cmd("close")
    json.dump(checks, open(os.path.join(a.shots, "page-checks.json"), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, index)
    failed = [c for c in checks if not c["ok"]]
    print(f"\n{len(checks) - len(failed)}/{len(checks)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
