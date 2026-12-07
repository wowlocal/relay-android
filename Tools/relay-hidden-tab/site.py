"""A tiny site for the hidden-tab e2e: /set sets a cookie, /page shows it, /echo answers the Cookie header's names,
/challenge is a bot-check-looking 403 page that never shows .price."""
import http.server, json, sys


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, body, ctype="text/html; charset=utf-8", headers=()):
        b = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        for k, v in headers:
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        p = self.path.split("?")[0]
        names = [c.split("=")[0].strip() for c in (self.headers.get("Cookie") or "").split(";") if "=" in c]
        if p == "/set":
            self.send(200, "<title>Set</title><p>cookie set</p>", headers=[("Set-Cookie", "relay_e2e=dummy-not-secret-42; Path=/; Max-Age=3600")])
        elif p == "/page":
            self.send(200, "<title>Hidden tab page</title><div class=price>1 990 ₽</div><p>names: %s</p>" % ",".join(names))
        elif p == "/echo":
            self.send(200, json.dumps({"names": names}), "application/json")
        elif p == "/challenge":
            self.send(403, "<title>Just a moment...</title><p>Checking your browser before accessing the site.</p>"
                           "<script>console.log('challenge page'); console.error('bot check pending')</script>")
        else:
            self.send(404, "nope")


http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
