#!/usr/bin/env python3
"""Android-only test pages for the agent browser (docs/relay/AGENT-BROWSER.md §8.6), next to iOS's test shop:

    Tools/relay-agent-testpage/serve.py [--port 8895]      # 127.0.0.1 only; adb reverse tcp:8895 tcp:8895

  /csp.html     a strict Content-Security-Policy (default-src 'self'; script-src 'self'; style-src 'self'): the agent's
                observation, taps, and the :hover emulation (a menu that opens only with CSS :hover) must still work
  /tamper.html  a page that replaces the built-ins the agent uses (getBoundingClientRect, querySelectorAll,
                dispatchEvent, click, JSON.stringify, Array.prototype.map) before and after load
  /frames.html  a same-origin iframe with a button (does the document-start prelude reach iframes?)
"""
import argparse, http.server, os

HERE = os.path.dirname(os.path.abspath(__file__))
CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'"


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=HERE, **kwargs)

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
