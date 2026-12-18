import pathlib
import datetime as dt
import json
from contextlib import ExitStack
import base64
import hashlib
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import transcode_target as target
import transcode_reconciliation_policy as reconciliation


class TranscodeTargetTest(unittest.TestCase):
    def test_expired_decision_renews_only_after_fresh_evidence_and_readback(self):
        with tempfile.TemporaryDirectory() as temp, ExitStack() as patches:
            state = pathlib.Path(temp)
            (state / "secrets").mkdir()
            binding = "sha256:" + "a" * 64
            schema = "sha256:" + "b" * 64
            config = "sha256:" + "c" * 64
            image = "sha256:" + "d" * 64
            report = {"targetBindingRef": binding, "configurationDigest": config,
                      "configuration": {"image": image, "schema": schema}}
            old, fresh = {"artifactId": "old"}, {"artifactId": "fresh"}
            roles = {p: "media_pxd291_" + p[:1] + "_" + binding[7:19]
                     for p in ("qualification", "destination", "profile")}
            proposal_id = target.digest(target.canonical({"target": binding, "configuration": config, "destination": old}))
            expiry = "2020-01-01T00:00:00+00:00"
            files = {"target.json": {"targetBindingRef": binding, "mediaDatabase": "db"},
                     "transcode-qualification.json": report, "transcode-destination.json": old,
                     "secrets/transcode-decision-proposal.json": {"id": proposal_id, "configurationDigest": config,
                         "schemaDigest": schema, "destinationDigest": target.digest(target.canonical(old)), "validUntil": expiry},
                     "secrets/transcode-decision-logins.json": {"targetBindingRef": binding, "roles": roles}}
            for name, data in files.items():
                target.stack._write_private(state / name, target.canonical(data), 0o400)
            row = {"configuration": config, "schema": schema, "profile": "media.dev.transcode.flac-8khz-mono",
                   "version": "1", "destination": "delivery-destination:media.dev.private-artifact-registration:1",
                   "provider": "local-ffmpeg-transcode", "providerVersion": "local-ffmpeg-transcode-v1",
                   "profileVersionRef": "media.dev.transcode.flac-8khz-mono:1", "issuer": roles["profile"],
                   "classification": "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION", "limits": [1048576, 1048576, 1, 1, 20000],
                   "until": expiry, "revoked": False}
            for obj, name, value in ((target.stack, "_check_execution_target", None),
                                     (target.stack, "_verify_installed_dispatch", {"media": "container"}),
                                     (target.stack, "_run", subprocess.CompletedProcess([], 0, stdout=image.encode())),
                                     (target, "target_schema", schema), (target, "qualify_image", {k: v for k, v in report.items() if k != "targetBindingRef"}),
                                     (target, "verify_destination", fresh), (target, "reread_destination", None),
                                     (target, "provision_decisions", "decision")):
                patches.enter_context(patch.object(obj, name, return_value=value))
            sql = patches.enter_context(patch.object(target.stack, "_psql", side_effect=[b"0", json.dumps(row).encode()]))
            self.assertEqual(target.renew_decisions(state, state), "decision")
            self.assertEqual(target.stack._load_json(state / "transcode-destination.json"), fresh)
            journal = target.stack._load_json(state / ("transcode-decision-renewal-" + proposal_id[7:] + ".json"))
            self.assertEqual(journal["previousDestination"], old)
            self.assertEqual(journal["destination"], fresh)
            self.assertEqual(sql.call_count, 2)

    def test_membership_renews_only_exact_expired_grant_and_preserves_history(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            (state / "secrets").mkdir()
            binding = {"workspaceId": "workspace", "principal": "principal"}
            calls = []

            def grant(_state, _shared, request, _target):
                calls.append(request.copy())
                return {"membershipRevision": str(int(request["expectedRevision"]) + 1)}

            with patch.object(target.stack, "_apply_membership_grant", side_effect=grant):
                target._transcode_membership(state, state, {}, "submitter", binding, ("scope",))
                path = state / "secrets/transcode-submitter-membership.json"
                original = target.stack._load_json(path)
                expired = {**original, "expiresAt": (dt.datetime.now(dt.timezone.utc) - dt.timedelta(seconds=1)).isoformat()}
                target.stack._write_private(path, target.canonical(expired), 0o400)
                target._transcode_membership(state, state, {}, "submitter", binding, ("scope",))
                renewed = target.stack._load_json(path)
                target._transcode_membership(state, state, {}, "submitter", binding, ("scope",))
            self.assertEqual([r["expectedRevision"] for r in calls], ["0", "0", "1", "1"])
            self.assertEqual(target.stack._load_json(path.with_name(path.stem + "-revision-1.json")), expired)
            self.assertNotEqual(original["requestId"], renewed["requestId"])
            for key in ("action", "tenantId", "workspaceId", "principalId", "scopes"):
                self.assertEqual(original[key], renewed[key])

    def test_membership_rejects_changed_binding_and_unverified_renewal(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            (state / "secrets").mkdir()
            binding = {"workspaceId": "workspace", "principal": "principal"}
            with patch.object(target.stack, "_apply_membership_grant", return_value={"membershipRevision": "1"}):
                target._transcode_membership(state, state, {}, "destination", binding, ("scope",))
            path = state / "secrets/transcode-destination-membership.json"
            expired = {**target.stack._load_json(path), "expiresAt": "2020-01-01T00:00:00Z"}
            target.stack._write_private(path, target.canonical(expired), 0o400)
            with patch.object(target.stack, "_apply_membership_grant", side_effect=target.stack.StackError("denied")) as grant:
                with self.assertRaises(target.stack.StackError):
                    target._transcode_membership(state, state, {}, "destination", {**binding, "principal": "other"}, ("scope",))
                grant.assert_not_called()
                with self.assertRaisesRegex(target.stack.StackError, "denied"):
                    target._transcode_membership(state, state, {}, "destination", binding, ("scope",))
            self.assertEqual(target.stack._load_json(path), expired)

    def test_j24_rejects_j20_receipt_from_a_different_request(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            facts = {"artifactId": "source", "artifactVersionId": "v1", "profileId": "profile",
                     "profileVersion": "1", "destinationRef": "destination", "configurationDigest": "config",
                     "tenantId": "tenant", "principalId": "principal", "targetBindingRef": "target"}
            request_id = "transcode-j20-" + target.digest(target.canonical(facts))[7:39] + "-v2"
            receipt = {"requestId": request_id, "requestDigest": "wrong", "jobId": "job", "requestFingerprint": "fp"}
            result = {"status": "COMPLETED", "jobType": "TRANSCODE", "artifactId": "source", "tenantId": "tenant",
                      "principalId": "principal", "requestId": request_id, "jobId": "job", "requestFingerprint": "fp"}
            for name, value in (("transcode-source.json", facts), ("transcode-j20-result.json", result),
                                ("transcode-j20-v2-receipt.json", receipt),
                                ("transcode-qualification.json", {"configurationDigest": "config", "targetBindingRef": "target"}),
                                ("transcode-destination.json", {"configurationDigest": "config"})):
                target.stack._write_private(state / name, target.canonical(value))
            with patch.object(target, "destination_identity", side_effect=AssertionError("must not provision")):
                with self.assertRaises(target.stack.StackError):
                    target.run_j24(state, pathlib.Path("/unused"))

    def test_j24_package_preserves_historical_install_and_verifies_current_bytes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "state"
            state.mkdir()
            legacy = state / "transcode-j24-package"
            legacy.mkdir()
            (legacy / "historical").write_text("keep")
            for name in ("client", "types"):
                for directory in ("dist", "dist-cjs"):
                    path = root / "libs" / ("audio-video-" + name) / directory
                    path.mkdir(parents=True)
                    (path / "index.js").write_text(name + directory)

            def install(command, **_):
                package = pathlib.Path(command[-1])
                for name in ("client", "types"):
                    for directory in ("dist", "dist-cjs"):
                        shutil.copytree(root / "libs" / ("audio-video-" + name) / directory,
                                        package / "consumer/node_modules/@audio-video" / name / directory)

            with patch.object(target.stack, "MEDIA_ROOT", root), patch.object(target.stack, "_run", side_effect=install):
                package, pin = target.prepare_j24_package(state)
                self.assertNotEqual(package, legacy)
                self.assertEqual((legacy / "historical").read_text(), "keep")
                self.assertEqual(target.prepare_j24_package(state), (package, pin))
                (package / "consumer/node_modules/@audio-video/client/dist/index.js").write_text("changed")
                with self.assertRaises(target.stack.StackError):
                    target.prepare_j24_package(state)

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
