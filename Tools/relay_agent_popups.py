"""Phase 8 (sign-in popups) of Tools/relay-agent-browser-smoke.py: `--popups` (docs/relay/AGENT-BROWSER.md §4.9, §5 B8,
§15), a port of iOS tools/relay-browser-popups-check.py plus the agent's side and the first request's cookies.

The client page is iOS's oauth-opener.html on 127.0.0.1:8893, the provider oauth-provider.html on localhost:8893 (another
site, as accounts.google.com is to x.com); the form POST goes to session-server.py's /echo on localhost:8894. All behind
`adb reverse` (8893, 8894; 8897 for Tools/relay-agent-testpage/serve.py, started here if needed). The person's clicks
are real taps (`adb shell input tap` at the element's place: getBoundingClientRect × devicePixelRatio + the WebView's
`screen-rect`), the person's close is the Back key; page state is read with the debug remote's `js` op
(`which=top|popup|opener`), never uiautomator. Cases:

  popup        window.open(provider): a second browser over the opener (not minimized), window.opener kept, the opener
               keeps running underneath (its timers and frames are measured, its popup.closed poll runs and does not
               fire while the popup is up), Continue posts the code to the opener and closes the popup.
  blank-first  window.open('') and then popup.location set: the same.
  written      window.open('') and document.write: the written page is on screen (a pixel of its colour), its Done
               posts back and closes it.
  post         a form POST with target=_blank to /echo: the new window got the POST and its body.
  cookies      Android only: a window.open GET and a target=_blank POST (same site) carry the browser's cookies.
  closed       the person closes the popup (Back): the opener sees popup.closed and is on top again.
  redirect     the same tab goes to the provider and comes back with ?code=.
  agent        the bot's click on "Sign in with Provider (popup)" opens the popup (D2: the page may open windows only
               while the command acts, restored after); the next snapshot is the popup's, with the bar on it; its click
               on Continue posts back and closes it; the next snapshot is the opener's ("Signed in"), with the bar;
               one permission for both; nothing recorded as the person minimizing.
  agent-handover  the bot opens the popup and hands it over; the person taps Continue (the popup closes) and then Done
               on the bar, which is over the opener now: the hand-over ends done, not browser_closed.
"""
import json, os, struct, subprocess, sys, time, urllib.error, urllib.request

OPENER = "http://127.0.0.1:8893/oauth-opener.html"
COOKIE_PORT = 8897
COOKIE_PAGE = "http://localhost:%d/popup-cookies.html" % COOKIE_PORT
SET_COOKIE = "http://localhost:8894/redirect?n=1"  # sets hop1=1 on localhost, then /api/me

OPENER_STATE = ("return window.__oauth ? {status: window.__oauth.status, closed: window.__oauth.popupClosedSeen,"
                " events: window.__oauth.events.slice(-6)} : null")
PROVIDER = ("return window.__provider ? {url: location.href, opener: !!window.opener, name: window.name,"
            " mode: window.__provider.mode} : null")
ECHO = "try { const t = document.body.innerText.trim(); return t.startsWith('{') ? JSON.parse(t) : null } catch (e) { return null }"
COUNTERS = ("if (!window.__p8m) { window.__p8m = {t: 0, r: 0}; setInterval(() => window.__p8m.t++, 10);"
            " (function f() { window.__p8m.r++; requestAnimationFrame(f); })(); } return 1")
SAMPLE = "return window.__p8m ? {t: window.__p8m.t, r: window.__p8m.r, now: performance.now(), vis: document.visibilityState} : null"


class Popups:
    def __init__(self, r):
        self.r, self.d = r, r.d

    # Device helpers.
    def js(self, code, which="top"):
        v = self.d.js(code, which)
        return None if isinstance(v, dict) and set(v.keys()) == {"error"} else v

    def wait(self, fn, seconds=10.0, every=0.4):
        end = time.time() + seconds
        value = None
        while time.time() < end:
            value = fn()
            if value:
                return value
            time.sleep(every)
        return value

    def state(self):
        return self.d.state()

    def stack(self, st=None):
        st = st or self.state()
        return {"shown": st.get("browsersShown"), "minimized": st.get("browsersMinimized"), "popup": st.get("topIsPopup")}

    def rects(self, selectors):
        """Screen px centres of elements of the top browser's page (CSS px × devicePixelRatio + the WebView's place)."""
        rect = self.d.remote("screen-rect").get("extra") or {}
        code = ("const out = {dpr: devicePixelRatio, ih: innerHeight}; for (const s of " + json.dumps(selectors) + ") {"
                " const e = document.querySelector(s); if (!e) continue; e.scrollIntoView({block: 'center'}); }"
                " for (const s of " + json.dumps(selectors) + ") { const e = document.querySelector(s); if (!e) continue;"
                " const b = e.getBoundingClientRect(); out[s] = [b.left + b.width / 2, b.top + b.height / 2]; } return out")
        v = self.js(code)
        if not isinstance(v, dict) or not rect.get("width"):
            return {}
        out = {}
        for s in selectors:
            if s in v:
                out[s] = (int(rect["x"] + v[s][0] * v["dpr"]), int(rect["y"] + v[s][1] * v["dpr"]))
        return out

    def tap(self, selector, label=None):
        """A real finger on the top page's element."""
        at = self.wait(lambda: self.rects([selector]).get(selector), 8)
        self.r.check("tap " + (label or selector) + " (real tap)", bool(at), at)
        if at:
            time.sleep(0.3)
            self.d.tap(at[0], at[1])
        return bool(at)

    def back(self):
        """The person's Back key (InputDispatcher)."""
        self.d.adb("shell", "input keyevent KEYCODE_BACK")

    def pixel_at_webview_centre(self):
        """The colour (r, g, b) on screen at the middle of the top page's WebView (raw screencap, no PNG decoding)."""
        rect = self.d.remote("screen-rect").get("extra") or {}
        raw = self.d.adb("exec-out", "screencap", binary=True, timeout=30)
        if len(raw) < 16 or not rect.get("width"):
            return None
        w, h, _ = struct.unpack("<III", raw[:12])
        header = len(raw) - w * h * 4
        x = rect["x"] + rect["width"] // 2
        y = rect["y"] + min(rect["height"] // 2, 400)
        o = header + (y * w + x) * 4
        return tuple(raw[o:o + 3]) if 0 <= o < len(raw) - 3 else None

    def close_all(self):
        for _ in range(10):
            st = self.state()
            if not st.get("browsersShown") and not st.get("browsersMinimized"):
                return True
            self.d.remote("close-browser")
            time.sleep(1.2)
        return False

    def reset(self, url=OPENER, ready="return window.__oauth ? location.href : ''"):
        self.close_all()
        self.d.remote("browse", url=url)
        ok = self.wait(lambda: self.js(ready), 15)
        time.sleep(0.6)
        return ok

    def opener_state(self, which):
        return self.js(OPENER_STATE, which) or {}

    def rate(self, which, seconds=2.0):
        a = self.js(SAMPLE, which)
        time.sleep(seconds)
        b = self.js(SAMPLE, which)
        if not isinstance(a, dict) or not isinstance(b, dict):
            return None
        ms = max(1.0, b["now"] - a["now"])
        return {"timers_per_2s": round((b["t"] - a["t"]) * 2000.0 / ms), "frames_per_2s": round((b["r"] - a["r"]) * 2000.0 / ms),
                "visibility": b.get("vis")}

    # Cases.
    def popup_case(self, name, selector, measure=False):
        r = self.r
        r.check(name + ": the opener page loaded", self.reset())
        base = None
        if measure:
            self.js(COUNTERS)
            base = self.rate("top")
            r.check(name + ": the opener's timers and frames on top (baseline)", bool(base), base)
        self.tap(selector)
        popup = self.wait(lambda: (lambda v: v if isinstance(v, dict) and v.get("mode") else None)(self.js(PROVIDER)), 12)
        r.shot("%s-1-popup.png" % name, "%s: the provider (localhost:8893) in a second browser over the opener" % name, name)
        r.check(name + ": the popup is the provider page", isinstance(popup, dict), popup)
        r.check(name + ": the popup has window.opener", isinstance(popup, dict) and popup.get("opener") is True, popup)
        st = self.state()
        r.check(name + ": a second browser over the opener, nothing minimized", self.stack(st) == {"shown": 2, "minimized": 0, "popup": True}, self.stack(st))
        r.check(name + ": the opener stays attached underneath", st.get("openerAttached") is True, {k: st.get(k) for k in ("openerAttached", "openerShown", "openerWebViewShown")})
        r.check(name + ": not recorded as the person minimizing", not st.get("personMinimized") and not any("minimized" in e for e in st.get("events", [])), st.get("personMinimized"))
        time.sleep(1.5)
        op = self.opener_state("opener")
        r.check(name + ": the opener does not see popup.closed while the popup is up", op.get("closed") is False and op.get("status") == "waiting", op)
        if measure:
            under = self.rate("opener")
            r.check(name + ": the opener's timers run under the popup (enough for a popup.closed poll)",
                    bool(under) and under["timers_per_2s"] >= 20, {"on_top": base, "under_popup": under})
            self.measured = {"on_top": base, "under_popup": under}
        self.tap("#continue", "Continue as Test User (in the popup)")
        back = self.wait(lambda: (lambda v: v if v.get("status") == "signed-in-popup" else None)(self.opener_state("top")), 10) or self.opener_state("top")
        time.sleep(1.0)
        r.shot("%s-2-signed-in.png" % name, "%s: the opener after Continue: the popup posted the code and closed itself" % name, name)
        r.check(name + ": the opener got the code (postMessage from localhost:8893) and is on top",
                back.get("status") == "signed-in-popup" and any("message from http://localhost:8893" in e for e in back.get("events", [])), back)
        closed = self.wait(lambda: self.opener_state("top").get("closed"), 6)
        r.check(name + ": the opener's poll saw popup.closed after window.close()", closed is True, closed)
        r.check(name + ": the popup closed, one browser left, not minimized", self.stack() == {"shown": 1, "minimized": 0, "popup": False}, self.stack())

    def written_case(self):
        r = self.r
        r.check("written: the opener page loaded", self.reset())
        self.tap("#written", "Open a window the page writes")
        title = self.wait(lambda: self.js("return document.title === 'Written Window' && document.body.innerText.includes('Written by the opener') ? document.title : ''"), 8)
        time.sleep(1.0)
        r.shot("written-1-window.png", "written: a window the opener wrote with document.write (no navigation)", "written")
        r.check("written: the window holds what the opener wrote", title == "Written Window", title)
        st = self.state()
        r.check("written: it is a popup over the opener", self.stack(st) == {"shown": 2, "minimized": 0, "popup": True}, self.stack(st))
        px = self.pixel_at_webview_centre()
        r.check("written: what was written is on screen (its #fff8e0 background at the WebView's middle)",
                px is not None and abs(px[0] - 0xff) <= 6 and abs(px[1] - 0xf8) <= 6 and abs(px[2] - 0xe0) <= 6, px)
        self.tap("button", "Done (in the written window)")
        back = self.wait(lambda: (lambda v: v if v.get("status") == "written-done" else None)(self.opener_state("top")), 10) or self.opener_state("top")
        r.check("written: Done reached the opener, which is on top", back.get("status") == "written-done", back)
        time.sleep(0.8)
        r.check("written: the window closed, one browser left", self.stack() == {"shown": 1, "minimized": 0, "popup": False}, self.stack())

    def post_case(self):
        r = self.r
        r.check("post: the opener page loaded", self.reset())
        self.tap("#post button", "POST to a new window")
        echo = self.wait(lambda: (lambda v: v if isinstance(v, dict) and v.get("method") else None)(self.js(ECHO)), 10)
        r.shot("post-1-window.png", "post: the new window of a form POST with target=_blank (session-server's echo)", "post")
        r.check("post: the new window was loaded with POST", isinstance(echo, dict) and echo.get("method") == "POST", echo)
        r.check("post: the POST body arrived", isinstance(echo, dict) and "relay_post_field=kept-in-popup" in (echo.get("body") or ""), (echo or {}).get("body"))
        r.check("post: it is a popup over the opener", self.stack().get("popup") is True, self.stack())
        self.back()
        ok = self.wait(lambda: self.stack().get("shown") == 1 and bool(self.js("return window.__oauth ? 'yes' : ''")), 6)
        r.check("post: the person's Back closes the window and the opener is on top", bool(ok), self.stack())

    def cookies_case(self):
        r, d = self.r, self.d
        ensure_cookie_server(d)
        r.check("cookies: a cookie set on localhost:8894", self.reset(SET_COOKIE, "return location.pathname === '/api/me' ? document.cookie || 'set' : ''"))
        r.check("cookies: the cookie page loaded", self.reset(COOKIE_PAGE, "return document.title === 'Popup Cookies' ? 'yes' : ''"))
        self.tap("#get", "Echo in a new window (GET)")
        echo = self.wait(lambda: (lambda v: v if isinstance(v, dict) and v.get("method") else None)(self.js(ECHO)), 10)
        r.shot("cookies-1-get.png", "cookies: a window.open GET to /echo: the browser's cookie went with the popup's first request", "cookies")
        r.check("cookies: window.open GET carries the cookie (hop1=1)", isinstance(echo, dict) and (echo.get("cookies") or {}).get("hop1") == "1", (echo or {}).get("cookies"))
        self.back()
        self.wait(lambda: self.stack().get("shown") == 1, 6)
        time.sleep(0.6)
        self.tap("#post-button", "Echo a POST in a new window")
        echo = self.wait(lambda: (lambda v: v if isinstance(v, dict) and v.get("method") == "POST" else None)(self.js(ECHO)), 10)
        r.shot("cookies-2-post.png", "cookies: a target=_blank POST (same site): the cookie and the body arrived", "cookies")
        r.check("cookies: the POST popup carries the cookie and the body",
                isinstance(echo, dict) and (echo.get("cookies") or {}).get("hop1") == "1" and "relay_cookie_post=same-site-body" in (echo.get("body") or ""),
                {"cookies": (echo or {}).get("cookies"), "body": (echo or {}).get("body")})
        self.back()
        self.wait(lambda: self.stack().get("shown") == 1, 6)

    def closed_case(self):
        r = self.r
        r.check("closed: the opener page loaded", self.reset())
        self.tap("#popup", "Sign in with Provider (popup)")
        self.wait(lambda: self.js("return window.__provider ? 'yes' : ''"), 12)
        time.sleep(1.0)
        r.check("closed: the popup is up", self.stack().get("popup") is True, self.stack())
        self.back()  # the person closes the popup
        back = self.wait(lambda: (lambda v: v if v.get("closed") else None)(self.opener_state("top")), 8) or self.opener_state("top")
        r.shot("closed-1-opener.png", "closed: the opener after the person closed the popup with Back", "closed")
        r.check("closed: the opener sees popup.closed after the person closes it", back.get("closed") is True, back)
        r.check("closed: the opener is back on top, one browser, not minimized", self.stack() == {"shown": 1, "minimized": 0, "popup": False}, self.stack())

    def redirect_case(self):
        r = self.r
        r.check("redirect: the opener page loaded", self.reset())
        self.tap("#redirect", "Sign in with Provider (redirect)")
        provider = self.wait(lambda: self.js("return window.__provider ? window.__provider.mode : ''"), 10)
        r.shot("redirect-1-provider.png", "redirect: the provider in the same tab (redirect mode)", "redirect")
        r.check("redirect: the tab went to the provider (no popup)", provider == "redirect" and self.stack().get("popup") is False, (provider, self.stack()))
        self.tap("#continue", "Continue as Test User")
        back = self.wait(lambda: (lambda v: v if v.get("status") == "signed-in-redirect" else None)(self.opener_state("top")), 10) or self.opener_state("top")
        r.shot("redirect-2-signed-in.png", "redirect: back on the client with ?code=", "redirect")
        r.check("redirect: back on the client, signed in", back.get("status") == "signed-in-redirect", back)

    def agent_case(self):
        r, d = self.r, self.d
        self.close_all()
        smoke = r.smoke
        with smoke.ConsentAnswerer(d) as person:
            res = r.step("open", {"url": OPENER}, timeout=90)
            r.check("agent: open the client page", res.get("ok") and "OAuth Test Client" in (res.get("title") or ""), res.get("outcome"))
            idx = smoke.find(res.get("observation"), "Sign in with Provider (popup)")
            st = self.state()
            r.check("agent: the page may not open windows by itself between commands", st.get("opensWindowsAutomatically") == [], st.get("opensWindowsAutomatically"))
            res = r.step("click", {"index": idx})
            r.check("agent: click on 'Sign in with Provider (popup)'", res.get("ok"), res.get("outcome"))
            up = self.wait(lambda: self.state().get("topIsPopup"), 8)
            time.sleep(1.0)
            st = self.state()
            r.check("agent: the click opened the popup (D2: windows allowed while the command acted)", bool(up) and self.stack(st) == {"shown": 2, "minimized": 0, "popup": True}, self.stack(st))
            r.check("agent: the setting is restored after the command", st.get("opensWindowsAutomatically") == [], st.get("opensWindowsAutomatically"))
            r.check("agent: the bar went to the popup", st.get("barOn") == "top" and st.get("browserIsPopup") is True, {k: st.get(k) for k in ("barOn", "browserIsPopup", "barView")})
            r.shot("agent-1-popup-bar.png", "agent: the bot's click opened the provider popup; the bar is on it", "agent")
            res = r.step("snapshot")
            obs = res.get("observation") or ""
            r.check("agent: the next snapshot is the popup's (the top page)", res.get("ok") and "Continue as Test User" in obs and "localhost:8893/oauth-provider" in obs, obs[:300])
            c = smoke.find(obs, "Continue as Test User")
            res = r.step("click", {"index": c})
            r.check("agent: click on Continue in the popup", res.get("ok"), res.get("outcome"))
            self.wait(lambda: not self.state().get("topIsPopup"), 8)
            time.sleep(0.8)
            res = r.step("snapshot")
            obs = res.get("observation") or ""
            st = self.state()
            r.check("agent: the next snapshot is the opener's, signed in", res.get("ok") and "Signed in (popup)" in obs and "127.0.0.1:8893/oauth-opener" in obs, obs[:300])
            r.check("agent: one browser, the bar on it, the session on the opener",
                    self.stack(st) == {"shown": 1, "minimized": 0, "popup": False} and st.get("barOn") == "top" and st.get("browserIsPopup") is False,
                    {k: st.get(k) for k in ("barOn", "browserIsPopup", "browsersShown")})
            events = st.get("events", [])
            r.check("agent: the session followed the popup and came back", any("popup: a window opened over the bot's browser" in e for e in events)
                    and any("popup: closed; back on its opener" in e for e in events), [e for e in events if "popup" in e][-4:])
            r.check("agent: nothing recorded as the person minimizing", not st.get("personMinimized") and not any("minimized" in e for e in events), st.get("personMinimized"))
            r.check("agent: still no automatic windows after the commands", st.get("opensWindowsAutomatically") == [], st.get("opensWindowsAutomatically"))
            r.shot("agent-2-signed-in.png", "agent: the popup posted back and closed; the opener says Signed in (popup), with the bar", "agent")
        r.check("agent: the person was asked once (the popup is part of the allowed browser)", person.answered == 1, person.answered)
        r.step("close")

    def agent_handover_case(self):
        r, d = self.r, self.d
        self.close_all()
        smoke = r.smoke
        with smoke.ConsentAnswerer(d) as person:
            res = r.step("open", {"url": OPENER}, timeout=90)
            idx = smoke.find(res.get("observation"), "Sign in with Provider (popup)")
            r.step("click", {"index": idx})
            self.wait(lambda: self.state().get("topIsPopup"), 8)
            time.sleep(0.8)
            res = r.step("hand_over", {"reason": "Please sign in with the provider."})
            st = self.wait(lambda: (lambda s: s if s.get("handedOver") else None)(self.state()), 6) or {}
            r.check("agent-handover: the bot hands the popup over", res.get("ok") and st.get("handedOver") and st.get("barOn") == "top" and st.get("topIsPopup"),
                    {k: st.get(k) for k in ("handedOver", "barOn", "topIsPopup")})
            hid = res.get("handover_id") or st.get("handOverId")
            r.shot("agent-handover-1-popup.png", "agent-handover: the popup handed over to the person (Done on the bar)", "agent-handover")
            self.tap("#continue", "Continue as Test User (the person, in the popup)")
            self.wait(lambda: not self.state().get("topIsPopup"), 8)
            time.sleep(1.0)
            st = self.state()
            r.check("agent-handover: the popup closed; the hand-over goes on over the opener",
                    st.get("handedOver") and st.get("barOn") == "top" and not st.get("topIsPopup") and "Done" in (st.get("barView") or ""),
                    {k: st.get(k) for k in ("handedOver", "barOn", "topIsPopup", "barView")})
            r.shot("agent-handover-2-opener.png", "agent-handover: back on the opener, signed in, the bar still asks for Done", "agent-handover")
            status, view = r.handover(hid or "missing")
            r.check("agent-handover: the plugin's hand-over is still active after the popup closed", status == 202 and view.get("state") == "active", (status, view.get("state")))
            done = self.done_rect()
            r.check("agent-handover: Done on the bar (a real tap)", bool(done), done)
            if done:
                d.tap_rect(done)
            status, view = r.handover(hid or "missing", 20)
            if view.get("state") == "active":
                status, view = r.handover(hid or "missing", 20)
            r.check("agent-handover: the hand-over ended done (not browser_closed)", view.get("state") == "done", (status, view.get("state")))
        r.step("close")


    # Offscreen (docs/relay/AGENT-OFFSCREEN.md §3.7): the agent's popups are staged over their opener.
    def staged(self, st=None):
        """`shown` counts the browsers shown beyond those at the case's start (--offscreen keeps the person's own
        browser minimized during the run; it is not the agent's)."""
        st = st or self.state()
        entries = (st.get("stage") or {}).get("entries") or []
        return {"staged": [e.get("placement") for e in entries], "popups": sum(1 for e in entries if e.get("popup")),
                "shown": (st.get("browsersShown") or 0) - getattr(self, "shown0", 0), "sessionOnPopup": st.get("browserIsPopup")}

    def request_card(self):
        pv = (self.d.remote("presence").get("extra") or {}).get("presenceViews") or {}
        return pv.get("requestCard") or {}

    def card_out_of_the_way(self, selector):
        """As the person: the request card (O2) sits over the page's top when no element is ringed; when it covers
        the element they need, they fold it with its chevron (measured: it covered "Continue as Test User")."""
        at = self.wait(lambda: self.rects([selector]).get(selector), 8)
        rc = self.request_card()
        card, chev = (rc.get("rects") or {}).get("card"), (rc.get("rects") or {}).get("chevron")
        if at and card and chev and card["x"] <= at[0] <= card["x"] + card["w"] and card["y"] <= at[1] <= card["y"] + card["h"]:
            self.d.tap_rect(chev)
            time.sleep(0.8)
            return True
        return False

    def done_rect(self):
        """Done during a hand-over: on the bar before O2; on the request card over the watched page since O2
        (AGENT-OFFSCREEN.md, O2: the card carries Done and the bar shows ⌄ and Stop only)."""
        done = (self.d.ui().get("barRects") or {}).get("done")
        if done:
            return done
        rects = self.request_card().get("rects") or {}
        if not rects.get("done") and rects.get("chevron"):
            self.d.tap_rect(rects["chevron"])  # folded: unfold it to reach Done
            time.sleep(0.8)
            rects = self.request_card().get("rects") or {}
        return rects.get("done")

    def chat_on_top(self):
        return bool((self.d.remote("composer").get("extra") or {}).get("field"))

    def agent_offscreen_case(self):
        r, d = self.r, self.d
        smoke = r.smoke
        self.shown0 = self.state().get("browsersShown") or 0
        with smoke.ConsentAnswerer(d) as person:
            res = r.step("open", {"url": OPENER}, timeout=90)
            r.check("agent (offscreen): open the client page on the stage", res.get("ok") and self.state().get("placement") == "staged", res.get("outcome"))
            idx = smoke.find(res.get("observation"), "Sign in with Provider (popup)")
            res = r.step("click", {"index": idx})
            up = self.wait(lambda: self.staged()["popups"] == 1, 8)
            time.sleep(0.8)
            st = self.state()
            r.check("agent (offscreen): the click opened the popup staged over the opener; nothing shown; the session on the popup",
                    bool(up) and self.staged(st) == {"staged": ["staged", "staged"], "popups": 1, "shown": 0, "sessionOnPopup": True}, self.staged(st))
            r.check("agent (offscreen): the person's chat stays on top", self.chat_on_top())
            r.shot("agent-off-1-chat.png", "agent (offscreen): the bot's click opened the provider popup on the stage; the person's chat stays on top", "agent")
            res = r.step("snapshot")
            obs = res.get("observation") or ""
            r.check("agent (offscreen): the next snapshot is the popup's", res.get("ok") and "Continue as Test User" in obs and "localhost:8893/oauth-provider" in obs, obs[:200])
            res = r.step("click", {"index": smoke.find(obs, "Continue as Test User")})
            r.check("agent (offscreen): click on Continue in the popup", res.get("ok"), res.get("outcome"))
            self.wait(lambda: self.staged()["popups"] == 0, 8)
            time.sleep(0.8)
            res = r.step("snapshot")
            obs = res.get("observation") or ""
            st = self.state()
            r.check("agent (offscreen): the opener got the code (postMessage, popup.closed poll ran staged)", res.get("ok") and "Signed in (popup)" in obs, obs[:200])
            r.check("agent (offscreen): one staged page left, the session back on the opener", self.staged(st) == {"staged": ["staged"], "popups": 0, "shown": 0, "sessionOnPopup": False}, self.staged(st))
        r.check("agent (offscreen): the person was asked once", person.answered == 1, person.answered)
        r.step("close")

    def agent_handover_offscreen_case(self):
        r, d = self.r, self.d
        smoke = r.smoke
        self.shown0 = self.state().get("browsersShown") or 0
        with smoke.ConsentAnswerer(d):
            res = r.step("open", {"url": OPENER}, timeout=90)
            r.step("click", {"index": smoke.find(res.get("observation"), "Sign in with Provider (popup)")})
            self.wait(lambda: self.staged()["popups"] == 1, 8)
            time.sleep(0.8)
            res = r.step("hand_over", {"reason": "Please sign in with the provider."})
            hid = res.get("handover_id")
            st = self.state()
            r.check("agent-handover (offscreen): the bot hands the staged popup over", res.get("ok") and st.get("handedOver") and st.get("browserIsPopup"), {k: st.get(k) for k in ("handedOver", "browserIsPopup")})
            r.check("agent-handover (offscreen): watch (the popup over its opener)", d.remote("watch").get("ok"))
            time.sleep(1.5)
            st = self.state()
            r.check("agent-handover (offscreen): watched: two browsers shown, the popup on top", self.staged(st)["shown"] == 2 and st.get("topIsPopup"), self.staged(st))
            r.shot("agent-handover-off-1-watched.png", "agent-handover (offscreen): the person watches the handed-over popup (over its opener)", "agent-handover")
            folded = self.card_out_of_the_way("#continue")
            self.tap("#continue", "Continue as Test User (the person, in the watched popup%s)" % (", the request card folded first" if folded else ""))
            self.wait(lambda: not self.state().get("topIsPopup"), 8)
            time.sleep(1.0)
            st = self.state()
            r.check("agent-handover (offscreen): the popup closed; the opener is watched with the hand-over going on",
                    st.get("handedOver") and not st.get("topIsPopup") and self.staged(st)["shown"] == 1 and self.done_rect(),
                    dict({k: st.get(k) for k in ("handedOver", "topIsPopup", "barView")}, shown=self.staged(st)["shown"], done=self.done_rect()))
            done = self.done_rect()
            r.check("agent-handover (offscreen): Done (the request card's since O2; a real tap)", bool(done), done)
            if done:
                d.tap_rect(done)
            status, view = r.handover(hid or "missing", 20)
            r.check("agent-handover (offscreen): the hand-over ended done", view.get("state") == "done", (status, view.get("state")))
            d.remote("unwatch")
            time.sleep(1.0)
            r.check("agent-handover (offscreen): unwatched, back on the chat", self.chat_on_top() and self.state().get("placement") == "staged")
        r.step("close")


def ensure_cookie_server(d):
    """Tools/relay-agent-testpage/serve.py of this checkout on COOKIE_PORT (it serves popup-cookies.html), adb reverse."""
    try:
        urllib.request.urlopen("http://127.0.0.1:%d/popup-cookies.html" % COOKIE_PORT, timeout=2).read()
    except Exception:
        serve = os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-agent-testpage", "serve.py")
        subprocess.Popen([sys.executable, serve, "--port", str(COOKIE_PORT)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
        time.sleep(1.0)
    d.adb("reverse", "tcp:%d" % COOKIE_PORT, "tcp:%d" % COOKIE_PORT)


def popups(r, only=None):
    """--popups: every case above (or `only`, a comma list). Returns the failed checks."""
    for port in (8893, 8894):
        r.d.adb("reverse", "tcp:%d" % port, "tcp:%d" % port)
    p = Popups(r)
    p.measured = None
    cases = {
        "popup": lambda: p.popup_case("popup", "#popup", measure=True),
        "blank-first": lambda: p.popup_case("blank-first", "#popup-blank"),
        "written": p.written_case,
        "post": p.post_case,
        "cookies": p.cookies_case,
        "closed": p.closed_case,
        "redirect": p.redirect_case,
        "agent": p.agent_offscreen_case if getattr(r.a, "offscreen", False) else p.agent_case,
        "agent-handover": p.agent_handover_offscreen_case if getattr(r.a, "offscreen", False) else p.agent_handover_case,
    }
    for name in (only.split(",") if only else cases.keys()):
        print("\n== " + name)
        cases[name]()
    p.close_all()
    if p.measured:
        json.dump(p.measured, open(os.path.join(r.a.shots, "popups-opener-rates.json"), "w"), indent=1)
    return r.finish("popups")
