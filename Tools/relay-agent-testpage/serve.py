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
  /basic-auth   HTTP Basic authentication (user admin, password admin), like the-internet's /basic_auth: 401 with
                WWW-Authenticate until the browser sends the right credentials (the HTTP sign-in dialog, phase 2)
"""
import argparse, base64, http.server, os

HERE = os.path.dirname(os.path.abspath(__file__))
CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'"


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=HERE, **kwargs)

    def do_GET(self):
        if self.path.split("?")[0] == "/basic-auth":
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
