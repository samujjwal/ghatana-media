import hashlib
import importlib.util
import sqlite3
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

import verify_private_delivery as verify


spec = importlib.util.spec_from_file_location("private_ack", Path(__file__).with_name("private-ack-receiver.py"))
ack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ack)


class ReadbackTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        self.data = root / "data"
        self.data.mkdir(mode=0o700)
        self.credential = root / "credential"
        self.signing = root / "signing"
        for path, value in ((self.credential, "test-upload-credential"), (self.signing, "test-signing-key-00001")):
            path.write_text(value)
            path.chmod(0o600)
        self.receiver = ack.Receiver(self.data, "test-receiver", self.credential, self.signing)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self.receiver.handler())
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.body = b"actual receiver bytes"
        self.binding = {"targetId": "target", "tenantId": "tenant", "principalId": "owner",
                        "requestId": "request", "artifactId": "artifact", "artifactVersionId": "version",
                        "artifactDigest": "sha256:" + hashlib.sha256(self.body).hexdigest(),
                        "destinationId": "dev-http-receiver", "destinationReceiptRef": "pending",
                        "sizeBytes": len(self.body), "status": "DESTINATION_CONFIRMED"}
        key = hashlib.sha256(b"tenant\0owner\0request").hexdigest()
        self.key = key
        self.receiver.put(key, 0, len(self.body), hashlib.sha256(self.body).hexdigest(), self.body)
        self.binding["destinationReceiptRef"] = "dev-http-receiver-receipt:" + self.receiver.status(key)["ackId"]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        self.temp.cleanup()

    def status(self, key):
        return verify.read_signed_status("http://127.0.0.1:" + str(self.server.server_port), key,
                                         self.credential.read_text(), self.signing.read_bytes())

    def check(self, binding=None):
        return verify.verify(binding or self.binding, "test-receiver", self.data / "objects.sqlite", self.status)

    def test_signed_status_and_independent_byte_readback(self):
        result = self.check()
        self.assertEqual(result["scope"], "RECEIVER_READBACK_ONLY")
        self.assertEqual(result["sha256"], hashlib.sha256(self.body).hexdigest())
        self.assertEqual(result["bytes"], len(self.body))
        self.assertTrue(result["signedReceiptVerified"])

    def test_wrong_request_receipt_or_digest_is_refused(self):
        for field, value in (("requestId", "other"), ("destinationReceiptRef", "dev-http-receiver-receipt:other"),
                             ("artifactDigest", "sha256:" + "0" * 64), ("sizeBytes", 1),
                             ("status", "SENT"), ("destinationId", "dev-local-directory")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.check({**self.binding, field: value})

    def test_corrupt_bytes_are_not_accepted_even_with_valid_status(self):
        status = self.status(self.key)
        with sqlite3.connect(self.data / "objects.sqlite") as db:
            db.execute("UPDATE parts SET data=? WHERE object_key=?", (b"corrupt", self.key))
        with self.assertRaises(ValueError):
            verify.verify(self.binding, "test-receiver", self.data / "objects.sqlite", lambda _: status)

    def test_invalid_signature_and_wrong_receiver_refused(self):
        self.signing.write_text("different-signing-key")
        # Both endpoints use the current key, so independently supply a wrong verifier key.
        with self.assertRaises(ValueError):
            verify.read_signed_status("http://127.0.0.1:" + str(self.server.server_port), self.key,
                                      self.credential.read_text(), b"wrong-key")
        with self.assertRaises(ValueError):
            verify.verify(self.binding, "wrong-receiver", self.data / "objects.sqlite", self.status)


if __name__ == "__main__":
    unittest.main()
