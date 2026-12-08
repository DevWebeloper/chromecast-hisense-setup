#!/usr/bin/env python3
"""Tiny LAN endpoint: GET /sleep/<token> puts this PC to sleep.

Called by the Chromecast (Automate app) when its screen turns on.
GET /display/<tv|desk|toggle>/<token> runs ~/.local/bin/pc-display (TV only / laptop + Philips, and the TV's
input to match). Called by the Chromecast launcher from a game controller button.
Token and port are read from ~/.config/chromecast-sleep/config.
Anything else gets 403. No dependencies.
"""
import hmac
import subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

CONF = dict(
    line.strip().split("=", 1)
    for line in (Path.home() / ".config/chromecast-sleep/config").read_text().splitlines()
    if "=" in line
)
GOOD_PATH = "/sleep/" + CONF["token"]
MODES = ("tv", "desk", "toggle")   # run by ~/.local/bin/pc-display, shared with the Super+F8 shortcut
DISPLAY_PATHS = {"/display/" + name + "/" + CONF["token"]: name for name in MODES}
PC_DISPLAY = str(Path.home() / ".local/bin/pc-display")


def display_layout(path):
    """The mode a valid /display/<mode>/<token> path asks for, else None (constant-time token check)."""
    hit = None
    for good, name in DISPLAY_PATHS.items():
        if hmac.compare_digest(path.encode(), good.encode()):
            hit = name
    return hit


def apply_layout(name):
    """Runs pc-display; returns the mode it applied (tv/desk), or None when it failed."""
    try:
        r = subprocess.run([PC_DISPLAY, name], capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        return None
    out = r.stdout.strip()
    if r.stderr.strip():  # the failure reason, or "TV input only" outside GNOME
        print("pc-display %s: %s" % (name, r.stderr.strip().splitlines()[-1]), flush=True)
    return out if r.returncode == 0 and out in ("tv", "desk") else None


class Handler(BaseHTTPRequestHandler):
    timeout = 5  # drop clients that connect and send nothing

    def do_GET(self):
        layout = display_layout(self.path)
        if layout:
            done = apply_layout(layout)
            body = b"display " + (done or layout + " failed").encode() + b"\n"
            self.send_response(200 if done else 500)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
            print(f"{self.client_address[0]}: display {layout} -> {done or 'failed'}", flush=True)
            return
        ok = hmac.compare_digest(self.path.encode(), GOOD_PATH.encode())
        body = b"sleeping\n" if ok else b"forbidden\n"
        self.send_response(200 if ok else 403)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
        self.wfile.flush()
        print(f"{self.client_address[0]}: {'sleep' if ok else 'rejected'}", flush=True)
        if ok:
            subprocess.Popen(["systemctl", "suspend"])

    def log_message(self, *args):  # default log would print the token
        pass


HTTPServer(("0.0.0.0", int(CONF["port"])), Handler).serve_forever()
