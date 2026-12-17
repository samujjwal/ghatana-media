"""Private DEV Alertmanager webhook receiver with durable, bounded receipts."""
import argparse
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import sqlite3

MAX_BODY = 64 * 1024
MAX_RECEIPTS = 4096
EXPECTED = {"alertname": "MediaLocalLauncherScrapeFailed", "environment": "media-local",
            "service": "media-launcher", "severity": "critical"}


def private_file(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError("private file required")
    return path.read_bytes()


class Receipts:
    def __init__(self, directory, token_file):
        directory = Path(directory)
        if directory.is_symlink() or not directory.is_dir() or directory.stat().st_mode & 0o077:
            raise ValueError("private directory required")
        self.path = directory / "receipts.sqlite"
        self.token_file = token_file
        if self.path.is_symlink():
            raise ValueError("invalid database")
        with closing(self.connect()) as db, db:
            db.execute("""CREATE TABLE IF NOT EXISTS receipts (
                fingerprint TEXT NOT NULL, starts_at TEXT NOT NULL, status TEXT NOT NULL,
                received_at TEXT NOT NULL, payload_sha256 TEXT NOT NULL,
                PRIMARY KEY (fingerprint, starts_at, status))""")
        os.chmod(self.path, 0o600)

    def connect(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.execute("PRAGMA synchronous=FULL")
        return db

    def authorized(self, header):
        try:
            token = private_file(self.token_file).strip()
            return 16 <= len(token) <= 256 and hmac.compare_digest(header.encode("ascii"), b"Bearer " + token)
        except (ValueError, OSError, UnicodeError):
            return False

    def record(self, body):
        payload = json.loads(body)
        alerts = payload.get("alerts")
        if not isinstance(alerts, list) or not 1 <= len(alerts) <= 1:
            raise ValueError("one alert required")
        alert = alerts[0]
        labels = alert.get("labels", {})
        status = alert.get("status")
        fingerprint = alert.get("fingerprint", "")
        starts = alert.get("startsAt", "")
        if (not isinstance(labels, dict) or any(labels.get(k) != v for k, v in EXPECTED.items())
                or status not in ("firing", "resolved") or not re.fullmatch(r"[0-9a-f]{16}", fingerprint)
                or not isinstance(starts, str) or len(starts) > 40):
            raise ValueError("unexpected alert")
        if datetime.fromisoformat(starts.replace("Z", "+00:00")).tzinfo is None:
            raise ValueError("timestamp offset required")
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            existing = db.execute("SELECT 1 FROM receipts WHERE fingerprint=? AND starts_at=? AND status=?",
                                  (fingerprint, starts, status)).fetchone()
            if not existing and db.execute("SELECT COUNT(*) FROM receipts").fetchone()[0] >= MAX_RECEIPTS:
                raise ValueError("receipt capacity exhausted")
            db.execute("INSERT OR IGNORE INTO receipts VALUES (?, ?, ?, ?, ?)",
                       (fingerprint, starts, status, datetime.now(timezone.utc).isoformat(),
                        hashlib.sha256(body).hexdigest()))

    def read(self):
        with closing(self.connect()) as db:
            return [dict(zip(("fingerprint", "startsAt", "status", "receivedAt", "payloadSha256"), row))
                    for row in db.execute("SELECT * FROM receipts ORDER BY received_at LIMIT ?", (MAX_RECEIPTS,))]

    def handler(self):
        receipts = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def setup(self):
                super().setup()
                self.connection.settimeout(5)

            def reply(self, status):
                self.send_response(status)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_POST(self):
                if self.path != "/v1/alerts":
                    return self.reply(404)
                if not receipts.authorized(self.headers.get("Authorization", "")):
                    return self.reply(401)
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 < length <= MAX_BODY or self.headers.get("Transfer-Encoding"):
                        return self.reply(400)
                    body = self.rfile.read(length)
                    if len(body) != length:
                        return self.reply(400)
                    receipts.record(body)
                except (ValueError, TypeError, AttributeError, OSError, sqlite3.Error):
                    return self.reply(400)
                self.reply(200)

        return Handler


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True)
    parser.add_argument("--token-file", required=True)
    parser.add_argument("--read", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    receipts = Receipts(args.directory, args.token_file)
    if args.read:
        print(json.dumps(receipts.read()))
    else:
        ThreadingHTTPServer(("0.0.0.0", 8080), receipts.handler()).serve_forever()
