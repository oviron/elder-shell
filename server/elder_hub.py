#!/usr/bin/env python3
"""elder-hub: the relay between the administrator's Mac and an elder-shell phone.

It holds no keys. The Mac signs config.json, update.json and commands.json (scripts/sign-config.py)
and uploads each as `<file>.signed`: the Base64 signature, a newline, then the exact payload bytes.
One file is replaced by one rename, so the phone never sees a payload with a stale signature. The hub
serves the payload with the `X-Signature` header the app verifies. The phone posts heartbeats with a bearer token; the hub keeps the latest one and appends
events to a journal for scripts/elderctl.py and elder_hub_watch.py.

Everything lives under a secret path prefix (a capability URL): config.json carries names and phone
numbers of the family, so it must not be readable by anyone who guesses the host.

Environment:
  ELDER_HUB_DIR     data directory (public/, state/), default ~/elder-hub
  ELDER_HUB_PREFIX  secret URL prefix, e.g. /elder/<32 random chars> (required)
  ELDER_HUB_TOKEN   bearer token of the phone heartbeat (required)
  ELDER_HUB_BIND    host:port, default 127.0.0.1:8797
"""

import hmac
import json
import os
import re
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(os.environ.get("ELDER_HUB_DIR", "~/elder-hub")).expanduser()
PUBLIC = ROOT / "public"
STATE = ROOT / "state"
SIGNED = {"config.json", "update.json", "commands.json"}
# Photos are addressed by SHA-256 (the app checks it), APKs by any safe name (the signed manifest has the hash).
FILE_PATTERN = re.compile(r"(photos/[0-9a-f]{64}|apks/[A-Za-z0-9._-]{1,96}\.apk)")
MAX_TELEMETRY = 256 * 1024
MAX_EVENTS_BYTES = 4 * 1024 * 1024


def write_atomic(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temp = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temp, path)
    except BaseException:
        Path(temp).unlink(missing_ok=True)
        raise


def record_heartbeat(body: bytes) -> None:
    packet = json.loads(body.decode("utf-8"))
    if not isinstance(packet, dict) or packet.get("type") != "HEARTBEAT":
        raise ValueError("not a heartbeat")
    received = int(time.time() * 1000)
    events = packet.pop("events", []) or []
    packet["receivedAtEpochMs"] = received
    packet["queuedEvents"] = len(events)
    write_atomic(STATE / "heartbeat.json", json.dumps(packet, ensure_ascii=False, indent=1).encode("utf-8"))
    if events:
        journal = STATE / "events.jsonl"
        if journal.exists() and journal.stat().st_size > MAX_EVENTS_BYTES:
            os.replace(journal, STATE / "events.1.jsonl")
        with journal.open("a", encoding="utf-8") as output:
            for event in events:
                if isinstance(event, dict):
                    output.write(json.dumps({**event, "receivedAtEpochMs": received}, ensure_ascii=False) + "\n")


class Handler(BaseHTTPRequestHandler):
    server_version = "elder-hub"
    sys_version = ""

    def log_message(self, format, *args):  # noqa: A002 - signature of the base class
        sys.stderr.write((format % args) + "\n")

    def _relative(self) -> str | None:
        prefix = self.server.prefix
        path = self.path.split("?", 1)[0]
        if not path.startswith(prefix + "/"):
            return None
        return path[len(prefix) + 1:]

    def _reply(self, status: int, body: bytes = b"", headers: dict | None = None) -> None:
        self.send_response(status)
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if body and self.command != "HEAD":
            self.wfile.write(body)

    def log_request(self, code="-", size="-"):
        # Only method, file name and status: the secret prefix never reaches the journal.
        name = self._relative()
        sys.stderr.write(f"{self.command} {name if name is not None else '?'} {code}\n")

    def do_GET(self):
        name = self._relative()
        if name is None or not (name in SIGNED or FILE_PATTERN.fullmatch(name)):
            return self._reply(404)
        target = PUBLIC / (f"{name}.signed" if name in SIGNED else name)
        if not target.is_file():
            return self._reply(404)
        if name in SIGNED:
            signature, _, payload = target.read_bytes().partition(b"\n")
            headers = {"Content-Type": "application/json", "X-Signature": signature.decode("ascii").strip()}
            return self._reply(200, payload, headers)
        self._reply(200, target.read_bytes(), {"Content-Type": "application/octet-stream"})

    do_HEAD = do_GET

    def do_POST(self):
        if self._relative() != "telemetry":
            return self._reply(404)
        supplied = self.headers.get("Authorization", "")
        if not hmac.compare_digest(supplied.encode(), f"Bearer {self.server.token}".encode()):
            return self._reply(401)
        length = int(self.headers.get("Content-Length") or 0)
        if not 0 < length <= MAX_TELEMETRY:
            return self._reply(413)
        try:
            record_heartbeat(self.rfile.read(length))
        except (ValueError, UnicodeDecodeError):
            return self._reply(400)
        self._reply(204)


def main() -> int:
    prefix = os.environ.get("ELDER_HUB_PREFIX", "").rstrip("/")
    token = os.environ.get("ELDER_HUB_TOKEN", "")
    if not re.fullmatch(r"/[A-Za-z0-9/_-]{24,}", prefix) or len(token) < 24:
        print("elder-hub: set ELDER_HUB_PREFIX (/elder/<secret>, 24+ chars) and ELDER_HUB_TOKEN (24+ chars)",
              file=sys.stderr)
        return 2
    host, _, port = os.environ.get("ELDER_HUB_BIND", "127.0.0.1:8797").rpartition(":")
    PUBLIC.mkdir(parents=True, exist_ok=True)
    STATE.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((host, int(port)), Handler)
    server.prefix = prefix
    server.token = token
    print(f"elder-hub listening on {host}:{port}, data in {ROOT}", file=sys.stderr)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
