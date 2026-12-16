#!/usr/bin/env python3
"""Tiny fake Frigate for UI runs without the real server (no personal data).

    python3 tools/fake_frigate.py [port]      # default 5099; emulator URL http://10.0.2.2:5099
Login: demo / demo. Tokens expire after 60 s to exercise the silent re-login.
Cameras: front_door, garden, driveway; latest.jpg = a generated solid-colour PNG.
"""
import json, struct, sys, time, zlib, secrets
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKENS = {}
CAMS = {"front_door": (70, 110, 160), "garden": (60, 140, 80), "driveway": (150, 110, 70)}

def png(color, w=640, h=360):
    row = b"\x00" + bytes(color) * w
    raw = row * h
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))

class H(BaseHTTPRequestHandler):
    def _send(self, code, body=b"", ctype="application/json", headers=()):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in headers:
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _authed(self):
        c = self.headers.get("Cookie", "")
        tok = c.split("frigate_token=")[-1].split(";")[0] if "frigate_token=" in c else None
        return tok in TOKENS and TOKENS[tok] > time.time()

    def do_POST(self):
        if self.path == "/api/login":
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
            if self.headers.get("X-CSRF-TOKEN") != "1":
                return self._send(403, b'{"message":"csrf"}')
            if body.get("user") == "demo" and body.get("password") == "demo":
                tok = secrets.token_hex(16)
                TOKENS[tok] = time.time() + 60
                return self._send(200, b'{"message":"ok"}', headers=[("Set-Cookie", f"frigate_token={tok}; Path=/; HttpOnly")])
            return self._send(401, b'{"message":"Login failed"}')
        self._send(404)

    def do_GET(self):
        p = self.path.split("?")[0]
        if p == "/api/logout":
            return self._send(200, b"{}", headers=[("Set-Cookie", "frigate_token=; Max-Age=0; Path=/")])
        if not self._authed():
            return self._send(401, b'{"message":"unauthorized"}')
        if p == "/api/version":  # behind auth, like the real sidecar
            return self._send(200, b"0.18.2-fake", "text/plain")
        if p == "/api/profile":
            return self._send(200, json.dumps({"username": "demo", "role": "viewer", "allowed_cameras": list(CAMS)}).encode())
        if p == "/api/config":
            return self._send(200, json.dumps({"cameras": {c: {} for c in CAMS}}).encode())
        for cam, color in CAMS.items():
            if p == f"/api/{cam}/latest.jpg":
                return self._send(200, png(color), "image/png")
        self._send(404)

if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 5099
    ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
