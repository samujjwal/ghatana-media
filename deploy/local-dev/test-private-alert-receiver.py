import importlib.util
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

SPEC = importlib.util.spec_from_file_location("private_alert", Path(__file__).with_name("private-alert-receiver.py"))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)

DRILL_SPEC = importlib.util.spec_from_file_location("private_alert_drill", Path(__file__).with_name("test-private-alerts.py"))
DRILL = importlib.util.module_from_spec(DRILL_SPEC)
DRILL_SPEC.loader.exec_module(DRILL)


class PrivateAlertReceiverTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.directory = Path(self.temp.name)
        self.token = self.directory / "token"
        self.token.write_text("a" * 64)
        self.token.chmod(0o600)
        self.receipts = MODULE.Receipts(self.directory, self.token)

    def tearDown(self):
        self.temp.cleanup()

    def body(self, status="firing", labels=None):
        return json.dumps({"alerts": [{"status": status, "labels": labels or MODULE.EXPECTED,
                                       "fingerprint": "0123456789abcdef",
                                       "startsAt": "2026-12-15T01:02:03.123456789Z"}]}).encode()

    def test_durable_idempotent_receipts_and_reject_foreign_alerts(self):
        self.receipts.record(self.body())
        self.receipts.record(self.body())
        self.receipts.record(self.body("resolved"))
        reopened = MODULE.Receipts(self.directory, self.token)
        self.assertEqual([r["status"] for r in reopened.read()], ["firing", "resolved"])
        with self.assertRaises(ValueError):
            reopened.record(self.body(labels={"alertname": "other"}))
        with self.assertRaises(ValueError):
            reopened.record(self.body("unknown"))
        self.assertEqual(len(reopened.read()), 2)

    def test_readback_includes_all_bounded_receipts(self):
        with self.receipts.connect() as db:
            db.executemany("INSERT INTO receipts VALUES (?, ?, ?, ?, ?)",
                           ((f"{i:016x}", "2026-12-15T01:02:03Z", "resolved", f"{i:08d}", "a" * 64)
                            for i in range(1001)))
        self.assertEqual(len(self.receipts.read()), 1001)

    def test_drill_requires_healthy_receiver_and_container_readback(self):
        container = "a" * 64
        row = {"fingerprint": "0123456789abcdef", "startsAt": "2026-12-15T01:02:03Z", "status": "resolved"}
        compose = ["docker", "compose", "-p", "isolated"]
        for replies in (["", "healthy"], [container, "starting"], [container, "healthy", "invalid"],
                        [container, "healthy", '[{"status":"resolved"}]']):
            with self.subTest(replies=replies):
                command = mock.Mock(side_effect=replies)
                self.assertIsNone(DRILL.live_receiver_receipts(compose, command))
        command = mock.Mock(side_effect=[container, "healthy", json.dumps([row])])
        self.assertEqual(DRILL.live_receiver_receipts(compose, command),
                         {(row["fingerprint"], row["startsAt"], row["status"])})
        self.assertEqual(command.call_args.args[0][-1], "--read")
        self.assertEqual(command.call_args.args[0][:len(compose)], compose)

    def test_token_rotation_and_private_permissions(self):
        self.assertTrue(self.receipts.authorized("Bearer " + "a" * 64))
        self.token.write_text("b" * 64)
        self.assertFalse(self.receipts.authorized("Bearer " + "a" * 64))
        self.assertTrue(self.receipts.authorized("Bearer " + "b" * 64))
        self.token.chmod(0o644)
        self.assertFalse(self.receipts.authorized("Bearer " + "b" * 64))

    def test_real_http_accepts_only_authorized_bounded_alert(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), self.receipts.handler())
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        url = "http://127.0.0.1:%d/v1/alerts" % server.server_port
        try:
            def post(token, body):
                req = urllib.request.Request(url, data=body, headers={"Authorization": "Bearer " + token})
                try:
                    with urllib.request.urlopen(req, timeout=5) as response:
                        return response.status
                except urllib.error.HTTPError as error:
                    with error:
                        return error.code
            self.assertEqual(post("invalid", self.body()), 401)
            self.assertEqual(post("a" * 64, b"x" * (MODULE.MAX_BODY + 1)), 400)
            self.assertEqual(post("a" * 64, self.body()), 200)
            self.assertEqual(len(self.receipts.read()), 1)
        finally:
            server.shutdown()
            thread.join(timeout=5)
            server.server_close()


if __name__ == "__main__":
    unittest.main()
