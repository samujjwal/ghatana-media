#!/usr/bin/env python3
"""Read the exact private receiver object and verify its signed status, without sending bytes.

Run inside the target receiver via private_ack_target.py. This establishes receiver
readback only. The caller must independently obtain the binding from the canonical
owner-scoped delivery result; this program does not authorize or attest to that result.
"""
import hashlib
import hmac
import json
from pathlib import Path
import re
import secrets
import sqlite3
import sys
import urllib.request

MAX_BYTES = 128 * 1024 * 1024
OPAQUE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
SHA = re.compile(r"sha256:([0-9a-f]{64})")
RECEIPT = re.compile(r"dev-http-receiver-receipt:([A-Za-z0-9][A-Za-z0-9._:-]{0,127})")


def validate(binding):
    fields = {"targetId", "tenantId", "principalId", "requestId", "artifactId", "artifactVersionId",
              "artifactDigest", "destinationId", "destinationReceiptRef", "sizeBytes", "status"}
    if not isinstance(binding, dict) or set(binding) != fields:
        raise ValueError("invalid delivery binding fields")
    for field in ("targetId", "tenantId", "principalId", "requestId", "artifactId", "artifactVersionId"):
        if not isinstance(binding[field], str) or not OPAQUE.fullmatch(binding[field]):
            raise ValueError("invalid delivery identity")
    if (not isinstance(binding["artifactDigest"], str) or not SHA.fullmatch(binding["artifactDigest"])
            or not isinstance(binding["destinationReceiptRef"], str)
            or not RECEIPT.fullmatch(binding["destinationReceiptRef"])
            or binding["destinationId"] != "dev-http-receiver" or binding["status"] != "DESTINATION_CONFIRMED"
            or type(binding["sizeBytes"]) is not int or not 0 < binding["sizeBytes"] <= MAX_BYTES):
        raise ValueError("invalid confirmed delivery binding")
    return hashlib.sha256("\0".join(binding[k] for k in ("tenantId", "principalId", "requestId")).encode()).hexdigest()


def verify(binding, identity, database, status_read):
    key = validate(binding)
    expected_digest = binding["artifactDigest"].removeprefix("sha256:")
    expected_ack = binding["destinationReceiptRef"].removeprefix("dev-http-receiver-receipt:")
    status = status_read(key)
    if (status.get("identity"), status.get("destinationId"), status.get("objectKey"), status.get("kind"),
        status.get("state"), status.get("size"), status.get("receivedBytes"), status.get("sha256"),
        status.get("ackId")) != (identity, "dev-http-receiver", key, "STATUS", "COMPLETE",
                                binding["sizeBytes"], binding["sizeBytes"], expected_digest, expected_ack):
        raise ValueError("signed receiver status does not match the exact delivery")
    # SQLite read-only mode prevents creating or changing receiver data. Read all
    # stored parts independently and check contiguity as well as the actual bytes.
    uri = Path(database).resolve(strict=True).as_uri() + "?mode=ro"
    digest = hashlib.sha256()
    count = 0
    with sqlite3.connect(uri, uri=True) as db:
        db.execute("BEGIN")
        row = db.execute("SELECT size, sha256, received, ack_id FROM objects WHERE object_key=?", (key,)).fetchone()
        if row != (binding["sizeBytes"], expected_digest, binding["sizeBytes"], expected_ack):
            raise ValueError("receiver object metadata differs")
        for offset, part in db.execute("SELECT offset, data FROM parts WHERE object_key=? ORDER BY offset", (key,)):
            if offset != count or not part or count + len(part) > binding["sizeBytes"]:
                raise ValueError("receiver object has invalid ranges")
            digest.update(part)
            count += len(part)
    if count != binding["sizeBytes"] or digest.hexdigest() != expected_digest:
        raise ValueError("receiver bytes do not match the exact artifact")
    return {"scope": "RECEIVER_READBACK_ONLY", "requestId": binding["requestId"],
            "artifactId": binding["artifactId"], "artifactVersionId": binding["artifactVersionId"],
            "bytes": count, "sha256": expected_digest, "signedReceiptVerified": True}


def read_signed_status(origin, key, credential, signing_key):
    nonce = secrets.token_hex(16)
    request = urllib.request.Request(origin + "/v1/objects/" + key,
        headers={"Authorization": "Bearer " + credential, "X-Ack-Nonce": nonce})
    with urllib.request.urlopen(request, timeout=10) as response:
        body = response.read(8193)
        signature = response.headers.get("X-Ack-Signature", "")
    if len(body) > 8192 or not hmac.compare_digest(
            signature, "v1=" + hmac.new(signing_key, body, hashlib.sha256).hexdigest()):
        raise ValueError("invalid receiver signature")
    status = json.loads(body)
    if status.get("nonce") != nonce:
        raise ValueError("receiver nonce mismatch")
    return status


def main():
    identity, raw = sys.argv[1:]
    binding = json.loads(raw)
    credential = Path("/run/secrets/upload-credential").read_text().strip()
    signing_key = Path("/run/secrets/ack-signing-key").read_bytes().strip()
    def status_read(key):
        return read_signed_status("http://127.0.0.1:18922", key, credential, signing_key)
    print(json.dumps(verify(binding, identity, "/data/objects.sqlite", status_read), sort_keys=True))


if __name__ == "__main__":
    main()
