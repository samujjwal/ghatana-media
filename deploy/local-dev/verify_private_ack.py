#!/usr/bin/env python3
"""Run inside the private receiver container to verify its real signed protocol.

This is a receiver transport check. It does not authorize a Media export.
"""
import hashlib
import hmac
import json
from pathlib import Path
import secrets
import sys
import urllib.error
import urllib.request


def main():
    identity, target = sys.argv[1:]
    credential = Path("/run/secrets/upload-credential").read_text().strip()
    signing_key = Path("/run/secrets/ack-signing-key").read_bytes().strip()
    data = hashlib.shake_256(("ghatana-private-ack-transport-v1:" + target).encode()).digest(131072)
    sha = hashlib.sha256(data).hexdigest()
    key = hashlib.sha256(("ghatana-private-ack-transport-v1:" + target + ":" + sha).encode()).hexdigest()

    def call(part=None, offset=0, authorized=True):
        nonce = secrets.token_hex(16)
        headers = {"Authorization": "Bearer " + (credential if authorized else "invalid"),
                   "X-Ack-Nonce": nonce}
        url = "http://127.0.0.1:18922/v1/objects/" + key
        if part is not None:
            url += "/parts?offset=" + str(offset)
            headers.update({"X-Part-Sha256": hashlib.sha256(part).hexdigest(),
                            "X-Object-Size": str(len(data)), "X-Object-Sha256": sha})
        request = urllib.request.Request(url, data=part, headers=headers,
                                         method="PUT" if part is not None else "GET")
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                body = response.read(8192)
                signature = response.headers.get("X-Ack-Signature", "")
        except urllib.error.HTTPError as error:
            error.close()
            if not authorized and error.code == 401:
                return None
            raise
        if not authorized:
            raise ValueError("invalid credential was accepted")
        expected = "v1=" + hmac.new(signing_key, body, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(signature, expected):
            raise ValueError("receiver signature mismatch")
        result = json.loads(body)
        if (result["identity"], result["destinationId"], result["objectKey"], result["nonce"], result["kind"]) != (
                identity, "dev-http-receiver", key, nonce, "PART" if part is not None else "STATUS"):
            raise ValueError("receiver identity or request binding mismatch")
        return result

    call(authorized=False)
    previous = call()
    if previous["state"] == "ABSENT":
        first = data[:65536]
        ack = call(first)
        if ack["offset"] != 0 or ack["nextOffset"] != len(first):
            raise ValueError("partial receipt mismatch")
        call(first)  # replay after a lost part acknowledgement
        if call()["receivedBytes"] != len(first):
            raise ValueError("partial readback mismatch")
        call(data[len(first):], len(first))
    elif previous["state"] == "PARTIAL" and previous["receivedBytes"] == 65536:
        call(data[65536:], 65536)
    elif previous["state"] != "COMPLETE":
        raise ValueError("unexpected unfinished transport fixture")
    final = call()  # recover the final acknowledgement by read-only reconciliation
    if (final["state"], final["size"], final["receivedBytes"], final["sha256"]) != ("COMPLETE", len(data), len(data), sha):
        raise ValueError("final receiver readback mismatch")
    print(json.dumps({"scope": "RECEIVER_TRANSPORT_ONLY", "bytes": len(data),
                      "sha256": sha, "signedReceiptVerified": True, "lostAckReconciled": True,
                      "invalidCredentialDenied": True}, sort_keys=True))


if __name__ == "__main__":
    main()
