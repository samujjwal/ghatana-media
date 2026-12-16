import pathlib
import base64
import hashlib
import shutil
import subprocess
import unittest
from unittest.mock import patch

import transcode_target as target
import transcode_reconciliation_policy as reconciliation


class TranscodeTargetTest(unittest.TestCase):
    def test_reconciliation_policy_is_exact_and_preserves_other_rules(self):
        original = {"schemaVersion": "media.policy-snapshot.v1", "version": "old", "rules": [{"id": "existing"}]}
        facts = {"principalId": "principal", "artifactId": "source"}
        job = {"jobId": "job-1", "tenantId": "media-local", "principalId": "principal", "artifactId": "source",
               "jobType": "TRANSCODE", "status": "RUNNING"}
        result = reconciliation.make_snapshot(original, facts, job)
        self.assertEqual(result["rules"][0], original["rules"][0])
        self.assertEqual(result["rules"][-1]["conditions"]["jobId"], "job-1")
        self.assertEqual(reconciliation.make_snapshot(result, facts, job), result)
        with self.assertRaises(target.stack.StackError):
            reconciliation.make_snapshot(original, facts, {**job, "principalId": "other"})
        with self.assertRaises(target.stack.StackError):
            reconciliation.make_snapshot(original, facts, {**job, "status": "COMPLETED"})

    def test_fixture_and_schema_are_stable(self):
        self.assertEqual(target.fixture(), target.fixture())
        self.assertRegex(target.target_schema(), r"^sha256:[0-9a-f]{64}$")
        self.assertEqual(target.digest(target.canonical({"b": 2, "a": 1})),
                         target.digest(target.canonical({"a": 1, "b": 2})))

    def test_unbound_destination_cannot_issue_decisions(self):
        with self.assertRaises(target.stack.StackError):
            target.provision_decisions(pathlib.Path("/unused"), pathlib.Path("/unused"),
                                       {"configurationDigest": "sha256:one", "outputDigest": "sha256:two"},
                                       {"configurationDigest": "sha256:other"})

    def test_promotion_requires_identical_codec_schema_and_output(self):
        report = {"configuration": {"image": "old", "ffmpeg": "binary", "schema": "schema"},
                  "configurationDigest": "old-config", "outputDigest": "sha256:abc",
                  "outputBytes": 12, "sourceDigest": "source"}
        old = {"report": report, "facts": {"configurationDigest": "old-config"},
               "destination": {"configurationDigest": "old-config", "sha256": "abc"}}
        candidate = {**report, "configuration": {**report["configuration"], "image": "new"},
                     "configurationDigest": "new-config"}
        target.validate_promotion(old, candidate)
        for changed in ({**candidate, "configuration": {**candidate["configuration"], "ffmpeg": "other"}},
                        {**candidate, "configuration": {**candidate["configuration"], "schema": "other"}},
                        {**candidate, "outputDigest": "sha256:other"}, {**candidate, "outputBytes": 13}):
            with self.assertRaises(target.stack.StackError):
                target.validate_promotion(old, changed)

    def test_database_binding_rejects_other_hosts(self):
        with patch.object(target.stack, "_env_values", return_value={"MEDIA_DB_URL": "jdbc:postgresql://elsewhere/media"}):
            with self.assertRaises(target.stack.StackError):
                target.database_name(pathlib.Path("/unused"))

    @unittest.skipUnless(shutil.which("ffmpeg") and target.ctypes.util.find_library("sndfile"),
                         "FFmpeg and independent libsndfile decoder required")
    def test_real_decode_and_reject_corruption(self):
        result = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", "pipe:0", "-vn",
                                 "-map_metadata", "-1", "-ac", "1", "-ar", "8000", "-fflags", "+bitexact",
                                 "-flags:a", "+bitexact", "-f", "flac", "pipe:1"],
                                input=target.fixture(), capture_output=True, check=True, timeout=30)
        decoded = target.independently_decode(result.stdout)
        self.assertEqual((decoded["frames"], decoded["sampleRateHz"], decoded["channels"]), (8000, 8000, 1))
        self.assertGreater(decoded["referenceCorrelation"], 0.98)
        with self.assertRaises(target.stack.StackError):
            target.independently_decode(b"not a FLAC file")

    @unittest.skipUnless(shutil.which("ffmpeg") and target.ctypes.util.find_library("sndfile"),
                         "FFmpeg and independent libsndfile decoder required")
    def test_registered_output_requires_exact_reference_bytes_and_decode(self):
        output = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", "pipe:0", "-ac", "1", "-ar", "8000",
                                 "-f", "flac", "pipe:1"], input=target.fixture(), capture_output=True,
                                check=True, timeout=30).stdout
        artifact, version = "artifact-1", "av1_" + "a" * 32
        encode = lambda s: base64.urlsafe_b64encode(s.encode()).decode().rstrip("=")
        ref = "media-artifact-version:v1:" + encode(artifact) + ":" + encode(version)
        job = {"tenantId": "tenant", "principalId": "principal", "result": {"outputVersionRefs": [ref],
               "transcodeResult": {"operationRef": "media.deliver.transcode", "artifactType": "DELIVERY_PACKAGE",
                                   "result": {"artifactVersionRef": ref}}}}
        meta = {"artifactId": artifact, "tenantId": "tenant", "principalId": "principal", "contentType": "audio/flac",
                "sha256": hashlib.sha256(output).hexdigest(), "sizeBytes": len(output)}
        with patch.object(target, "media_call", side_effect=[meta, output]):
            verified = target.verify_registered_output("unused", job)
        self.assertEqual(verified["decodedFrames"], 8000)
        with patch.object(target, "media_call", side_effect=[meta, output + b"bad"]):
            with self.assertRaises(target.stack.StackError):
                target.verify_registered_output("unused", job)


if __name__ == "__main__":
    unittest.main()
