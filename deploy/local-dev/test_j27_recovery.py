import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import verify_j27_recovery as recovery


class J27RecoveryTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.state = Path(self.directory.name)
        self.job = {"jobId": "a" * 36, "requestId": "submit", "requestFingerprint": "sha256:" + "b" * 64,
                    "tenantId": "media-local", "principalId": "owner", "artifactId": "source",
                    "providerId": "local-ffmpeg-transcode", "jobType": "TRANSCODE", "status": "RUNNING"}
        self.receipt = {"jobId": self.job["jobId"], "outcome": "SUCCEEDED", "requestId": "reconcile",
                        "originalSubmissionFingerprint": self.job["requestFingerprint"],
                        "reconciliationReceiptRef": "receipt", "outputs": ["output"]}
        self.archive = {"targetBindingRef": "target", "old": {"outcomes": {
            "transcode-j20-held.json": self.job, "transcode-j20-result.json": {**self.job, "status": "COMPLETED"},
            "transcode-j20-recovery-command.json": {"requestId": "reconcile"}}}}
        self.save("target.json", {"targetBindingRef": "target", "mediaDatabase": "db"})
        self.save("transcode-j20-recovery-result.json", self.receipt)
        self.save("transcode-promotion-test.json", self.archive)
        self.observed = {"jobId": self.job["jobId"], "requestId": "submit", "principal": "owner", "artifact": "source",
                         "provider": "local-ffmpeg-transcode", "fingerprint": self.job["requestFingerprint"],
                         "status": "COMPLETED", "attempts": 1, "successes": 1, "receipt": "receipt",
                         "reconcileRequest": "reconcile", "originalFingerprint": self.job["requestFingerprint"],
                         "ledgerOutcome": "COMPLETED", "terminal": True, "rights": True, "package": True,
                         "providerReceipt": True}

    def save(self, name, value):
        path = self.state / name
        path.write_text(json.dumps(value))
        path.chmod(0o600)

    def verify(self):
        with patch.object(recovery.stack, "_check_execution_target"), \
             patch.object(recovery.stack, "_psql", return_value=json.dumps(self.observed).encode()):
            return recovery.verify(self.state, self.state)

    def test_exact_single_attempt(self):
        self.assertEqual(self.verify(), self.job["jobId"])

    def test_refuses_fallback_changed_identity_and_missing_receipts(self):
        for key, value in (("attempts", 2), ("successes", 0), ("provider", "fallback"), ("receipt", "other"),
                           ("fingerprint", "other"), ("rights", False), ("terminal", False)):
            with self.subTest(key=key):
                original = self.observed[key]
                self.observed[key] = value
                with self.assertRaises(recovery.stack.StackError):
                    self.verify()
                self.observed[key] = original

    def test_refuses_changed_archive(self):
        self.archive["old"]["outcomes"]["transcode-j20-result.json"]["requestId"] = "other"
        self.save("transcode-promotion-test.json", self.archive)
        with self.assertRaises(recovery.stack.StackError):
            self.verify()


if __name__ == "__main__":
    unittest.main()
