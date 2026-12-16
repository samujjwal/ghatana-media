"""Private, durable DEV_ONLY receiver for the Media signed-ACK protocol.

The receiver owns its database and signing key. It never accepts a caller's
digest as proof of stored bytes. The upload credential is reread on each
request so revocation does not require restarting the service.
"""
import argparse
from contextlib import contextmanager
import hashlib
import hmac
import json
import os
import re
import sqlite3
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_PART = 4 * 1024 * 1024
MAX_OBJECT = 128 * 1024 * 1024
MAX_STORAGE = 1024 * 1024 * 1024
MAX_OBJECTS = 256
OBJECT_PATH = re.compile(r"/v1/objects/([0-9a-f]{64})(/parts\?offset=(0|[1-9][0-9]{0,8}))?")
SHA = re.compile(r"[0-9a-f]{64}")
NONCE = re.compile(r"[0-9a-f]{32}")


def digest(data):
    return hashlib.sha256(data).hexdigest()


class Receiver:
    def __init__(self, directory, identity, credential_file, signing_key_file):
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", identity):
            raise ValueError("invalid receiver identity")
        self.directory = Path(directory)
        self.identity = identity
        self.credential_file = Path(credential_file)
        self.signing_key_file = Path(signing_key_file)
        if not self.directory.is_dir() or self.directory.is_symlink():
            raise ValueError("receiver storage must be an existing private directory")
        if self.directory.stat().st_mode & 0o077:
            raise ValueError("receiver storage must be private")
        self.database = self.directory / "objects.sqlite"
        if self.database.is_symlink():
            raise ValueError("receiver database must not be a symlink")
        old_mask = os.umask(0o077)
        try:
            with self.connect() as db:
                db.executescript("""
                    CREATE TABLE IF NOT EXISTS objects (
                      object_key TEXT PRIMARY KEY, size INTEGER NOT NULL,
                      sha256 TEXT NOT NULL, received INTEGER NOT NULL, ack_id TEXT NOT NULL
                    );
                    CREATE TABLE IF NOT EXISTS parts (
                      object_key TEXT NOT NULL, offset INTEGER NOT NULL, data BLOB NOT NULL,
                      PRIMARY KEY (object_key, offset)
                    );
                """)
        finally:
            os.umask(old_mask)

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.database, timeout=15)
        try:
            db.execute("PRAGMA synchronous=FULL")
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def secret(path):
        if path.is_symlink() or not path.is_file():
            raise ValueError("receiver secret unavailable")
        if path.stat().st_mode & 0o077:
            raise ValueError("receiver secret must be private")
        value = path.read_bytes().strip()
        if len(value) < 16 or len(value) > 512:
            raise ValueError("receiver secret invalid")
        return value

    def authorized(self, header):
        try:
            expected = b"Bearer " + self.secret(self.credential_file)
            return hmac.compare_digest(header.encode("ascii"), expected)
        except (ValueError, OSError, UnicodeError):
            return False

    def status(self, key):
        with self.connect() as db:
            row = db.execute("SELECT size, sha256, received, ack_id FROM objects WHERE object_key=?",
                             (key,)).fetchone()
            if row is None:
                return dict(state="ABSENT", size=0, receivedBytes=0, sha256="", ackId="")
            size, expected, received, ack_id = row
            actual = ""
            if received == size:
                actual = self.stored_digest(db, key)
                if actual != expected:
                    raise ValueError("stored object integrity failure")
            return dict(state="COMPLETE" if received == size else "PARTIAL",
                        size=size, receivedBytes=received, sha256=actual, ackId=ack_id)

    @staticmethod
    def stored_digest(db, key):
        result = hashlib.sha256()
        for (part,) in db.execute("SELECT data FROM parts WHERE object_key=? ORDER BY offset", (key,)):
            result.update(part)
        return result.hexdigest()

    def put(self, key, offset, size, expected, part):
        if not 0 < size <= MAX_OBJECT or not part or offset + len(part) > size:
            raise ValueError("invalid object range")
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT size, sha256, received FROM objects WHERE object_key=?", (key,)).fetchone()
            if row is None:
                if offset != 0:
                    raise ValueError("missing prefix")
                count, reserved = db.execute("SELECT COUNT(*), COALESCE(SUM(size), 0) FROM objects").fetchone()
                if count >= MAX_OBJECTS or reserved + size > MAX_STORAGE:
                    raise ValueError("receiver capacity exhausted")
                db.execute("INSERT INTO objects VALUES (?, ?, ?, 0, ?)", (key, size, expected, str(uuid.uuid4())))
                row = size, expected, 0
            if row[:2] != (size, expected):
                raise ValueError("object identity mismatch")
            received = row[2]
            if offset < received:
                previous = db.execute("SELECT data FROM parts WHERE object_key=? AND offset=?",
                                      (key, offset)).fetchone()
                if previous is None or previous[0] != part:
                    raise ValueError("replay differs")
            elif offset == received:
                db.execute("INSERT INTO parts VALUES (?, ?, ?)", (key, offset, part))
                received += len(part)
                if received == size and self.stored_digest(db, key) != expected:
                    raise ValueError("object digest mismatch")
                db.execute("UPDATE objects SET received=? WHERE object_key=?", (received, key))
            else:
                raise ValueError("noncontiguous part")
        return dict(offset=offset, nextOffset=offset + len(part), partSha256=digest(part), ackId=str(uuid.uuid4()))

    def handler(self):
        receiver = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.0"

            def log_message(self, *args):
                pass

            def setup(self):
                super().setup()
                self.connection.settimeout(15)

            def reply(self, status, body, signed=False):
                data = json.dumps(body, separators=(",", ":"), sort_keys=True).encode()
                signature = (hmac.new(receiver.secret(receiver.signing_key_file), data, hashlib.sha256).hexdigest()
                             if signed else None)
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                if signature:
                    self.send_header("X-Ack-Signature", "v1=" + signature)
                self.end_headers()
                self.wfile.write(data)

            def handle_request(self, write):
                if not receiver.authorized(self.headers.get("Authorization", "")):
                    self.reply(401, {"error": "unauthorized"})
                    return
                match = OBJECT_PATH.fullmatch(self.path)
                nonce = self.headers.get("X-Ack-Nonce", "")
                if not match or not NONCE.fullmatch(nonce) or bool(match[2]) != write:
                    self.reply(400, {"error": "invalid request"})
                    return
                key = match[1]
                try:
                    if write:
                        length_text = self.headers.get("Content-Length", "")
                        size_text = self.headers.get("X-Object-Size", "")
                        part_sha = self.headers.get("X-Part-Sha256", "")
                        object_sha = self.headers.get("X-Object-Sha256", "")
                        if (not length_text.isdecimal() or not size_text.isdecimal()
                                or not 0 < int(length_text) <= MAX_PART
                                or not SHA.fullmatch(part_sha) or not SHA.fullmatch(object_sha)):
                            raise ValueError("invalid part headers")
                        part = self.rfile.read(int(length_text))
                        if len(part) != int(length_text) or digest(part) != part_sha:
                            raise ValueError("part digest mismatch")
                        result = receiver.put(key, int(match[3]), int(size_text), object_sha, part)
                    else:
                        result = receiver.status(key)
                    result.update(v=1, kind="PART" if write else "STATUS", identity=receiver.identity,
                                  destinationId="dev-http-receiver", objectKey=key, nonce=nonce)
                    self.reply(200, result, signed=True)
                except (ValueError, OSError, sqlite3.Error):
                    self.reply(409, {"error": "receiver refused request"})

            def do_GET(self):
                self.handle_request(False)

            def do_PUT(self):
                self.handle_request(True)

        return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True)
    parser.add_argument("--identity", required=True)
    parser.add_argument("--credential-file", required=True)
    parser.add_argument("--signing-key-file", required=True)
    parser.add_argument("--port", type=int, default=18922)
    args = parser.parse_args()
    receiver = Receiver(args.directory, args.identity, args.credential_file, args.signing_key_file)
    receiver.secret(receiver.credential_file)
    receiver.secret(receiver.signing_key_file)
    ThreadingHTTPServer(("127.0.0.1", args.port), receiver.handler()).serve_forever()


if __name__ == "__main__":
    main()
