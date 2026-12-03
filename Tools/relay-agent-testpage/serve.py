#!/usr/bin/env python3
"""Android-only test pages for the agent browser (docs/relay/AGENT-BROWSER.md §8.6), next to iOS's test shop:

    Tools/relay-agent-testpage/serve.py [--port 8895]      # 127.0.0.1 only; adb reverse tcp:8895 tcp:8895

  /csp.html     a strict Content-Security-Policy (default-src 'self'; script-src 'self'; style-src 'self'): the agent's
                observation, taps, and the :hover emulation (a menu that opens only with CSS :hover) must still work
  /tamper.html  a page that replaces the built-ins the agent uses (getBoundingClientRect, querySelectorAll,
                dispatchEvent, click, JSON.stringify, Array.prototype.map) before and after load
  /frames.html  a same-origin iframe with a button (does the document-start prelude reach iframes?)
  /popup-cookies.html  a window.open GET and a target=_blank POST to session-server.py's /echo on localhost:8894 (phase 8:
                the popup's first request keeps cookies and the body; serve this on localhost:<port>)
  /keepawake.html  O3's keep-awake probe: a 100 ms timer and a fetch of /ping every second
  /ping?id=&n=&ticks=&v=   records the time (in memory); /pings?id= answers them as JSON (measured from the host)
  /basic-auth   HTTP Basic authentication (user admin, password admin), like the-internet's /basic_auth: 401 with
                WWW-Authenticate until the browser sends the right credentials (the HTTP sign-in dialog, phase 2)
"""
import argparse, base64, http.server, json, os, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
PINGS = {}
PINGS_LOCK = threading.Lock()
CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'"


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=HERE, **kwargs)

    def _json(self, obj):
        body = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        route = self.path.split("?")[0]
        if route in ("/ping", "/pings"):
            from urllib.parse import parse_qs, urlparse
            q = {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}
            pid = q.get("id", "probe")
            if route == "/ping":
                with PINGS_LOCK:
                    PINGS.setdefault(pid, []).append({"t": time.time(), "n": int(q.get("n", 0)), "ticks": int(q.get("ticks", 0)), "v": q.get("v", "")})
                self._json({"ok": True})
            else:
                with PINGS_LOCK:
                    self._json(PINGS.get(pid, []))
            return
        if route == "/basic-auth":
            expected = "Basic " + base64.b64encode(b"admin:admin").decode()
            if self.headers.get("Authorization") != expected:
                body = b"<!doctype html><title>401</title><p>Not authorized</p>"
                self.send_response(401)
                self.send_header("WWW-Authenticate", 'Basic realm="Relay test"')
                self.send_header("Content-Type", "text/html")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            body = (b"<!doctype html><html><head><meta name=viewport content='width=device-width'><title>Basic Auth</title></head>"
                    b"<body><h3>Basic Auth</h3><p>Congratulations! You must have the proper credentials.</p></body></html>")
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        super().do_GET()

    def end_headers(self):
        if self.path.startswith("/csp"):
            self.send_header("Content-Security-Policy", CSP)
        self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8895)
    a = ap.parse_args()
    http.server.ThreadingHTTPServer(("127.0.0.1", a.port), Handler).serve_forever()
