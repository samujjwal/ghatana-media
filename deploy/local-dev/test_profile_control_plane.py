import tempfile
import threading
import time
import unittest
import json
import hashlib
import zipfile
from pathlib import Path
from unittest.mock import patch
from types import SimpleNamespace

import profile_control_plane as profile


class Journal:
    def __init__(self):
        self.events = []

    def write(self, event):
        self.events.append(event)


class CapacityProfileTest(unittest.TestCase):
    def test_host_capacity_rejects_insufficient_or_unknown_resources_before_images(self):
        for output in (b"12 8321720320\n", b"9 34359738368\n", b"unknown\n"):
            with self.subTest(output=output), patch.object(profile.stack, "_run",
                    return_value=SimpleNamespace(stdout=output)) as run:
                with self.assertRaises(profile.stack.StackError):
                    profile.require_host_capacity(["sha256:" + "a" * 64, "sha256:" + "b" * 64])
                self.assertEqual(run.call_count, 1)

    def test_host_capacity_verifies_exact_local_images(self):
        images = ["sha256:" + "a" * 64, "sha256:" + "b" * 64]
        results = [SimpleNamespace(stdout=b"12 17179869184\n")]
        results.extend(SimpleNamespace(returncode=0, stdout=image.encode()) for image in images)
        with patch.object(profile.stack, "_run", side_effect=results):
            self.assertFalse(profile.require_host_capacity(images)["qualified"])
        for image_result in (SimpleNamespace(returncode=1, stdout=b""),
                             SimpleNamespace(returncode=0, stdout=images[1].encode())):
            with self.subTest(image_result=image_result), patch.object(profile.stack, "_run", side_effect=[
                    results[0], image_result]):
                with self.assertRaisesRegex(profile.stack.StackError, "image is unavailable"):
                    profile.require_host_capacity(images)
        with patch.object(profile.stack, "_run", return_value=results[0]):
            with self.assertRaisesRegex(profile.stack.StackError, "exact local"):
                profile.require_host_capacity(["latest", images[1]])

    def test_rejection_records_only_known_codes_without_response_text(self):
        for raw, expected in (("PROFILE_NOT_ADMITTED", "PROFILE_NOT_ADMITTED"),
                              ("secret-bearing text", "UNRECOGNIZED"), ({}, "UNRECOGNIZED")):
            with self.subTest(raw=raw):
                def reject(token, path, method, body, expected_status):
                    return {"outcome": "REJECTED", "requestId": body["requestId"],
                            "error": {"code": raw, "message": "private details"}}
                backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, reject)
                with self.assertRaises(profile.Rejected):
                    backend.submit()
                self.assertEqual(self.journal.events[-1]["code"], expected)
                self.assertEqual(backend.failure["code"], expected)
                self.assertNotIn("private details", json.dumps(self.journal.events))

    def test_status_window_counts_only_dispatched_successes_and_failures(self):
        class Reader:
            def read(self, job, index, on_dispatch):
                if job != "original":
                    raise ValueError("wrong job")
                on_dispatch()
                if index == 1:
                    raise RuntimeError("read failed")
                return 12.0

        result = profile.run_status_window(Reader(), "original", 3, 10)
        self.assertEqual((result["initiated"], result["succeeded"], result["failed"]), (3, 2, 1))
        self.assertEqual(result["p95Ms"], 12.0)
        self.assertEqual(result["clientShed"], 0)

    def test_status_window_does_not_dispatch_a_late_arrival(self):
        class Reader:
            def read(self, job, index, on_dispatch):
                time.sleep(.05)
                on_dispatch()
                raise AssertionError("late arrival dispatched")

        result = profile.run_status_window(Reader(), "original", 1, 50)
        self.assertEqual((result["initiated"], result["lateBeforeDispatch"], result["failed"]), (0, 1, 0))
        self.assertIsNone(result["p95Ms"])

    def test_installed_hold_requires_the_selected_runtime_mounts_and_provider(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            candidate = root / "candidate"
            launcher = candidate / "launcher"
            (launcher / "lib").mkdir(parents=True)
            helper = "com/ghatana/media/launcher/MediaDevTranscodeQualificationHold.class"
            provider = "com/ghatana/media/launcher/MediaDevFfmpegTranscodeProvider.class"
            with zipfile.ZipFile(launcher / "lib/runtime.jar", "w") as archive:
                archive.writestr(helper, b"hold")
                archive.writestr(provider, b"MediaDevTranscodeQualificationHold")
            mounts = [
                {"Destination": "/opt/media", "Source": str(launcher), "RW": False},
                {"Destination": "/run/media/verified-source-license-catalog.json",
                 "Source": str(candidate / "catalog.json"), "RW": False},
                {"Destination": "/run/media/license-evidence", "Source": str(candidate / "evidence"), "RW": False},
            ]
            with patch.object(profile.stack, "_runtime_selection_path", return_value=candidate), \
                    patch.object(profile.stack, "_run", side_effect=lambda *a, **kw: SimpleNamespace(
                        stdout=json.dumps(mounts).encode())):
                profile.require_installed_hold("container", root)
                mounts[1]["Source"] = str(root / "other-catalog")
                with self.assertRaisesRegex(profile.stack.StackError, "mounts differ"):
                    profile.require_installed_hold("container", root)
                mounts[1]["Source"] = str(candidate / "catalog.json")
                mounts[0]["RW"] = True
                with self.assertRaisesRegex(profile.stack.StackError, "mounts differ"):
                    profile.require_installed_hold("container", root)

    def test_legacy_installed_hold_is_allowed_only_without_selection(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            launcher = root / "launcher/build/install/launcher"
            (launcher / "lib").mkdir(parents=True)
            with zipfile.ZipFile(launcher / "lib/runtime.jar", "w") as archive:
                archive.writestr("com/ghatana/media/launcher/MediaDevTranscodeQualificationHold.class", b"hold")
                archive.writestr("com/ghatana/media/launcher/MediaDevFfmpegTranscodeProvider.class",
                                 b"MediaDevTranscodeQualificationHold")
            mounts = [{"Destination": "/opt/media", "Source": str(launcher), "RW": False}]
            with patch.object(profile.stack, "MEDIA_ROOT", root), \
                    patch.object(profile.stack, "_runtime_selection_path", return_value=None), \
                    patch.object(profile.stack, "_run", return_value=SimpleNamespace(stdout=json.dumps(mounts).encode())):
                profile.require_installed_hold("container", root)
                mounts[0]["Source"] = str(root / "other")
                with patch.object(profile.stack, "_run", return_value=SimpleNamespace(stdout=json.dumps(mounts).encode())):
                    with self.assertRaisesRegex(profile.stack.StackError, "mounts differ"):
                        profile.require_installed_hold("container", root)

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.gate = Path(self.temp.name)
        self.facts = {"tenantId": "media-local", "principalId": "owner", "artifactId": "artifact",
                      "artifactVersionId": "version", "sha256": "a" * 64, "profileId": "media.dev.transcode.flac-8khz-mono",
                      "profileVersion": "1", "destinationRef": "delivery-destination:media.dev.private-artifact-registration:1",
                      "configurationDigest": "sha256:" + "b" * 64}
        self.journal = Journal()
        self.jobs = {}

    def call(self, token, path, method="GET", body=None, expected=200, headers=None):
        self.assertEqual(token, "token")
        if path == "/api/v2/jobs":
            job_id = "job-" + str(len(self.jobs) + 1)
            job = {"jobId": job_id, "requestId": body["requestId"], "requestFingerprint": "sha256:" + "c" * 64,
                   "tenantId": "media-local", "principalId": "owner", "artifactId": "artifact", "jobType": "TRANSCODE",
                   "status": "RUNNING", "version": 2}
            self.jobs[job_id] = job
            (self.gate / ("qualification-" + job_id)).write_text(job_id + "\n" + body["requestId"] + "\n" + "a" * 64 + "\n")
            return {"outcome": "REQUEST_ACKNOWLEDGED", "requestId": body["requestId"],
                    "durableAdmissionReceipt": {"jobId": job_id, "requestFingerprint": job["requestFingerprint"]}}
        if path.startswith("/api/v1/jobs/") and method == "GET":
            return dict(self.jobs[path.rsplit("/", 1)[1]])
        if path.startswith("/api/v1/jobs/") and path.endswith("/cancel"):
            job = self.jobs[path.split("/")[4]]
            self.assertEqual(headers["Idempotency-Key"], body["requestId"])
            self.assertEqual(body["expectedJobVersion"], job["version"])
            job["status"] = "CANCELLED"
            (self.gate / ("qualification-" + job["jobId"])).unlink()
            return {"state": "CANCEL_REQUESTED", "requestId": body["requestId"],
                    "cancellationRequestId": body["requestId"], "jobId": job["jobId"]}
        raise AssertionError(path)

    def test_exact_receipt_hold_and_cancel(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        backend.read(job, 0)
        backend.cancel(job)
        self.assertFalse(backend.owned)
        self.assertFalse(backend.unknown)
        self.assertEqual([e["state"] for e in self.journal.events],
                         ["SUBMITTING", "ACKNOWLEDGED", "CANCEL_SUBMITTING", "CANCELLED"])
        self.assertEqual(backend.request_counts(), {
            "status": 1, "admission": 1, "holdReadback": 1, "cleanupReadback": 1, "cleanupCancel": 1,
        })

    def test_cancel_without_matching_hold_observation_reads_before_mutating(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        backend.held_versions[job["jobId"]] = ("different-request", job["requestFingerprint"], 99)
        backend.cancel(job)
        self.assertEqual(backend.request_counts()["cleanupReadback"], 2)
        self.assertFalse(backend.held_versions)

    def test_stale_hold_version_does_not_retry_cancellation(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        self.jobs[job["jobId"]]["version"] = 3
        with self.assertRaises(AssertionError):
            backend.cancel(job)
        self.assertTrue(backend.halted.is_set())
        self.assertEqual(backend.request_counts()["cleanupCancel"], 1)
        self.assertIn(job["jobId"], backend.cancel_pending)

    def test_unknown_submit_halts_without_replay(self):
        calls = []
        def lost(*args):
            calls.append(args)
            raise OSError("lost response")
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, lost)
        with self.assertRaises(OSError):
            backend.submit()
        with self.assertRaises(RuntimeError):
            backend.submit()
        self.assertEqual(len(calls), 1)
        self.assertEqual(len(backend.unknown), 1)
        self.assertEqual(backend.failure, {"stage": "SUBMISSION", "type": "OSError"})

    def test_unknown_receipt_is_classified_without_replay(self):
        def unknown(*args):
            return {"outcome": "OUTCOME_UNKNOWN", "error": {"code": "AUTHORITY_UNAVAILABLE"}}
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, unknown)
        with self.assertRaisesRegex(RuntimeError, "receipt unavailable"):
            backend.submit()
        self.assertEqual(backend.failure["outcome"], "OUTCOME_UNKNOWN")
        self.assertEqual(backend.failure["code"], "AUTHORITY_UNAVAILABLE")
        self.assertEqual(len(backend.unknown), 1)
        self.assertTrue(backend.halted.is_set())
        self.assertEqual(self.journal.events[-1]["state"], "SUBMISSION_UNKNOWN")
        self.assertEqual(self.journal.events[-1]["requestDigest"], self.journal.events[0]["requestDigest"])

    def test_unknown_receipt_retains_only_known_canonical_reason(self):
        for message, reason in (
            ("current Shared workload authority could not be verified before dispatch", "SHARED_WORKLOAD_AUTHORITY"),
            ("canonical transcode admission could not be durably verified", "DURABLE_ADMISSION_VERIFICATION"),
            ("untrusted response text with private details", None),
        ):
            with self.subTest(reason=reason):
                journal = Journal()
                def unknown(*args):
                    return {"outcome": "UNKNOWN_OUTCOME", "error": {"code": "UNKNOWN_OUTCOME", "message": message}}
                backend = profile.Backend(self.facts, lambda: "token", self.gate, journal, unknown)
                with self.assertRaisesRegex(RuntimeError, "receipt unavailable"):
                    backend.submit()
                self.assertEqual(backend.failure.get("reason"), reason)
                self.assertNotIn(message, json.dumps(journal.events))
                self.assertEqual(len(backend.unknown), 1)
                self.assertTrue(backend.halted.is_set())

    def test_token_failure_is_durably_not_sent_and_never_dispatched(self):
        calls = []
        def unavailable():
            raise OSError("token unavailable")
        backend = profile.Backend(self.facts, unavailable, self.gate, self.journal, lambda *args: calls.append(args))
        with self.assertRaises(OSError):
            backend.submit()
        self.assertFalse(calls)
        self.assertFalse(backend.unknown)
        self.assertTrue(backend.halted.is_set())
        self.assertEqual([e["state"] for e in self.journal.events], ["SUBMITTING", "NOT_SENT"])
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        for event in self.journal.events:
            journal.write(event)
        journal.close()
        self.assertEqual(profile.inspect_journal(self.gate)["unknownSubmissions"], {})
        request_id = self.journal.events[0]["requestId"]
        self.assertIn(request_id, profile.inspect_journal(self.gate)["notSentSubmissions"])

    def test_unsent_archive_requires_restored_exact_bound_request(self):
        self.facts.update(artifactVersionId="version", targetBindingRef="target")
        request_id = "pxd296-" + "a" * 32 + "-1"
        digest = profile.transcode.digest(profile.transcode.canonical(profile.transcode.transcode_request(self.facts, request_id)))
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        journal.write({"state": "SUBMITTING", "requestId": request_id, "requestDigest": digest})
        journal.write({"state": "NOT_SENT", "requestId": request_id, "requestDigest": digest})
        journal.close()
        report = self.gate / "capacity-profile-result.json"
        profile.stack._write_private(report, json.dumps({"targetRestored": False}))
        with self.assertRaisesRegex(profile.stack.StackError, "restored target"):
            profile.archive_recovered_journal(self.gate, {"targetBindingRef": "target"}, self.facts)
        profile.stack._write_private(report, json.dumps({"targetRestored": True}))
        profile.archive_recovered_journal(self.gate, {"targetBindingRef": "target"}, self.facts)
        self.assertTrue((self.gate / ("capacity-profile-journal.jsonl.recovered-" + request_id)).exists())

    def test_rejected_archive_requires_exact_request_and_no_durable_job(self):
        self.facts.update(artifactVersionId="version", targetBindingRef="target")
        target = {"targetBindingRef": "target", "mediaDatabase": "media_test"}
        request = "pxd296-" + "a" * 32 + "-1"
        digest = profile.transcode.digest(profile.transcode.canonical(profile.transcode.transcode_request(self.facts, request)))
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        journal.write({"state": "SUBMITTING", "requestId": request, "requestDigest": digest})
        journal.write({"state": "REJECTED", "requestId": request})
        journal.close()
        profile.stack._write_private(self.gate / "capacity-profile-result.json", '{"targetRestored":true}\n')
        with patch.object(profile.stack, "_psql", return_value=b"1\n"):
            with self.assertRaisesRegex(profile.stack.StackError, "durable job"):
                profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
        with patch.object(profile.stack, "_psql", return_value=b"0\n"):
            profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
        self.assertTrue((self.gate / ("capacity-profile-journal.jsonl.recovered-" + request)).exists())

    def test_stopped_before_dispatch_never_sends(self):
        calls = []
        backend = None
        def token():
            backend.halted.set()
            return "token"
        backend = profile.Backend(self.facts, token, self.gate, self.journal, lambda *args: calls.append(args))
        with self.assertRaisesRegex(RuntimeError, "before dispatch"):
            backend.submit()
        self.assertFalse(calls)
        self.assertFalse(backend.unknown)
        self.assertEqual(self.journal.events[-1]["state"], "NOT_SENT")

    def test_inspect_submission_requires_exact_journal_and_durable_bindings(self):
        self.facts.update(artifactVersionId="version", targetBindingRef="target", workspaceId="workspace", sha256="a" * 64)
        request_id = "pxd296-" + "a" * 32 + "-28"
        request = profile.transcode.transcode_request(self.facts, request_id)
        digest = profile.transcode.digest(profile.transcode.canonical(request))
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        journal.write({"state": "SUBMITTING", "requestId": request_id, "requestDigest": digest})
        journal.write({"state": "SUBMISSION_UNKNOWN", "requestId": request_id, "requestDigest": digest})
        journal.close()
        profile.stack._write_private(self.gate / "transcode-source.json", json.dumps(self.facts))
        profile.stack._write_private(self.gate / "target.json", json.dumps({"targetBindingRef": "target", "mediaDatabase": "db"}))
        fingerprint = "sha256:" + "c" * 64
        snapshot = {"schemaVersion": "media.transcode-submission-snapshot.v1", "tenantId": "media-local",
                    "principalId": "owner", "jobId": "job-1", "originalSubmitRequestId": request_id,
                    "originalSubmissionFingerprint": fingerprint, "targetOperationRef": request["targetOperationRef"],
                    "targetOperationVersion": 1, "capabilityRef": request["capabilityRef"],
                    "profileRef": request["profile"]["profileRef"], "profileVersion": request["profile"]["profileVersion"],
                    "profileVersionRef": request["profile"]["profileVersionRef"], "acceptedPurpose": request["purpose"],
                    "acceptedPurposeRef": request["purposeRef"], "inputs": {"sourceKind": "accepted-media-artifact",
                    "source": {"artifactId": "artifact", "versionId": "version"},
                    "sourceRef": request["typedInputs"][0]["payload"]["sourceRef"], "profileId": self.facts["profileId"],
                    "profileVersion": self.facts["profileVersion"], "destinationRef": self.facts["destinationRef"],
                    "deliveryProfileRef": request["parameters"]["deliveryProfileRef"],
                    "expectedSourceVersionRefs": request["parameters"]["expectedSourceVersionRefs"]}}
        job = {"jobId": "job-1", "requestId": request_id, "principalId": "owner", "artifactId": "artifact",
               "sourceContentVersion": "sha256:" + self.facts["sha256"], "workspaceId": self.facts["workspaceId"],
               "jobType": "TRANSCODE", "status": "ACCEPTED", "requestFingerprint": fingerprint,
               "operationRef": request["targetOperationRef"], "operationVersion": 1, "snapshot": snapshot,
               "attempts": [{"number": 1, "requestId": request_id, "fingerprint": "c" * 64,
                             "state": "DISPATCH_INTENDED", "effectRecorded": False,
                             "reservation": {"facts": {"profileConfigurationDigest": self.facts["configurationDigest"],
                                                        **request["resourceBudget"]}}}], "delegations": 1, "outputs": 0}
        with patch.object(profile.stack, "_check_execution_target") as check, \
                patch.object(profile.stack, "_psql", return_value=b"[]") as sql:
            self.assertEqual(profile.inspect_submission(self.gate, "shared", request_id)["outcome"], "NOT_OBSERVED_UNFENCED")
            sql.return_value = json.dumps([job]).encode()
            result = profile.inspect_submission(self.gate, "shared", request_id)
            self.assertEqual(result["outcome"], "BOUND_JOB_OBSERVED_UNFENCED")
            self.assertFalse(result["mutationAttempted"])
            snapshot["inputs"]["source"]["versionId"] = "other"
            sql.return_value = json.dumps([job]).encode()
            with self.assertRaisesRegex(profile.stack.StackError, "binding differs"):
                profile.inspect_submission(self.gate, "shared", request_id)
            check.assert_called()
        self.facts["sha256"] = "b" * 64
        # The content digest is not a request field; changing the bound profile must change the journal digest.
        self.facts["profileVersion"] = "other"
        profile.stack._write_private(self.gate / "transcode-source.json", json.dumps(self.facts))
        with self.assertRaisesRegex(profile.stack.StackError, "original journal"):
            profile.inspect_submission(self.gate, "shared", request_id)

    def test_source_preflight_requires_current_exact_license(self):
        facts = {**self.facts, "artifactVersionId": "version", "licenseCatalogEntryId": "catalog"}
        attestation = {"origin": "VERIFIED_LICENSE", "contentSha256": facts["sha256"],
                       "artifactId": facts["artifactId"], "artifactVersionId": "version",
                       "licenseProvenance": {"catalogEntryId": "catalog"}}
        rights = {"processingAdmissionByPurpose": {"media.deliver.transcode": {"verdict": "ADMITTED"}},
                  "attestations": [attestation]}
        def call(token, path):
            return facts if path.startswith("/api/v1/") else rights
        profile.require_admitted_source(facts, "token", call)
        attestation["artifactVersionId"] = "other"
        with self.assertRaises(profile.stack.StackError):
            profile.require_admitted_source(facts, "token", call)

    def test_recovered_journal_is_archived_only_with_matching_fence(self):
        target = {"targetBindingRef": "target"}
        request = "pxd296-" + "a" * 32 + "-1"
        digest = profile.transcode.digest(profile.transcode.canonical(profile.transcode.transcode_request(self.facts, request)))
        journal_path = self.gate / "capacity-profile-journal.jsonl"
        journal = profile.Journal(journal_path)
        journal.write({"state": "SUBMITTING", "requestId": request, "requestDigest": digest})
        journal.close()
        report = self.gate / "capacity-profile-result.json"
        profile.stack._write_private(report, "{}")
        proof_path = self.gate / ("capacity-profile-recovery-" + request + ".json")
        proof = {**target, "requestId": request, "requestDigest": digest, "targetRestored": True,
                 "outcome": "NO_DURABLE_ADMISSION_AFTER_MEDIA_FENCE",
                 "readback": {"matches": 0, "attempts": 0, "delegations": 1}}
        profile.stack._write_private(proof_path, json.dumps(proof))
        with self.assertRaises(profile.stack.StackError):
            profile.archive_recovered_journal(self.gate, target, self.facts)
        self.assertTrue(journal_path.exists())
        proof["readback"]["delegations"] = 0
        profile.stack._write_private(proof_path, json.dumps(proof))
        profile.archive_recovered_journal(self.gate, target, self.facts)
        self.assertFalse(journal_path.exists())
        self.assertTrue(journal_path.with_name(journal_path.name + ".recovered-" + request).exists())
        self.assertTrue(report.with_name(report.name + ".recovered-" + request).exists())

    def test_unknown_job_archive_requires_unchanged_terminal_readback_and_no_spool(self):
        target = {"targetBindingRef": "target", "mediaDatabase": "db"}
        job = {"jobId": "job-1", "requestId": "request-1", "requestFingerprint": "sha256:" + "c" * 64}
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        journal.write({"state": "ACKNOWLEDGED", **job})
        journal.close()
        profile.stack._write_private(self.gate / "capacity-profile-result.json", "{}")
        proof = {"targetBindingRef": "target", **job, "targetRestored": True, "redispatched": False,
                 "outcome": "RUNTIME_JOB_UNKNOWN_PROVIDER_SPOOL_ABSENT_AFTER_FENCE"}
        profile.stack._write_private(self.gate / "capacity-profile-recovery-job-1.json", json.dumps(proof))
        observation = {"status": "OUTCOME_UNKNOWN", "attemptState": "OUTCOME_UNKNOWN", "request": "request-1",
                       "fingerprint": job["requestFingerprint"], "owner": "owner", "source": "artifact",
                       "operation": "operation"}
        spool = self.gate / "transcode-spool"
        spool.mkdir()
        path = spool / hashlib.sha256(b"operation").hexdigest()[:40]
        path.mkdir()
        with patch.object(profile.stack, "_psql", return_value=json.dumps(observation).encode()):
            with self.assertRaisesRegex(profile.stack.StackError, "spool"):
                profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
            path.rmdir()
            profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
        self.assertTrue((self.gate / "capacity-profile-journal.jsonl.recovered-job-1").exists())

    def test_unknown_submission_archive_requires_exact_cancelled_job_readback(self):
        target = {"targetBindingRef": "target", "mediaDatabase": "db"}
        request = "pxd296-" + "a" * 32 + "-1"
        digest = profile.transcode.digest(profile.transcode.canonical(profile.transcode.transcode_request(self.facts, request)))
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        journal.write({"state": "SUBMITTING", "requestId": request, "requestDigest": digest})
        journal.close()
        profile.stack._write_private(self.gate / "capacity-profile-result.json", "{}")
        proof = {"targetBindingRef": "target", "requestId": request, "requestDigest": digest,
                 "jobId": "job-1", "requestFingerprint": "sha256:" + "c" * 64,
                 "cancellation": {"requestId": "cancel-1"}, "cancellationRequestId": "cancel-1",
                 "outcome": "DURABLE_ADMISSION_CANCELLED_AFTER_MEDIA_FENCE", "targetRestored": True,
                 "redispatched": False, "readback": {"status": "CANCELLED", "attemptState": "NO_EFFECT_PROVEN",
                                                       "attempts": 1, "outputs": 0}}
        profile.stack._write_private(self.gate / ("capacity-profile-recovery-" + request + ".json"), json.dumps(proof))
        observed = {"status": "CANCELLED", "request": request, "fingerprint": proof["requestFingerprint"],
                    "owner": "owner", "source": "artifact", "attempts": 1, "attemptState": "NO_EFFECT_PROVEN",
                    "marked": True, "outputs": 0, "cancel": {"requestId": "cancel-1", "providerOutcome": "NO_DISPATCH_PROVEN"}}
        with patch.object(profile.stack, "_psql", side_effect=lambda *args: json.dumps(observed).encode()):
            with self.assertRaisesRegex(profile.stack.StackError, "readback differs"):
                profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
            observed["marked"] = False
            profile.archive_recovered_journal(self.gate, target, self.facts, "shared")
        self.assertTrue((self.gate / ("capacity-profile-journal.jsonl.recovered-" + request)).exists())

    def test_unknown_cancel_is_never_resent(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        def lost(token, path, *args, **kwargs):
            if path.endswith("/cancel"):
                raise OSError("lost response")
            return self.call(token, path, *args, **kwargs)
        backend.call = lost
        with self.assertRaises(OSError):
            backend.cancel(job)
        self.assertEqual(backend.failure, {"stage": "CANCELLATION", "type": "OSError"})
        self.assertTrue(backend.halted.is_set())
        with self.assertRaisesRegex(RuntimeError, "do not resend"):
            backend.cancel(job)
        self.assertEqual(backend.failure, {"stage": "CANCELLATION", "type": "OSError"})
        self.assertEqual(sum(e["state"] == "CANCEL_SUBMITTING" for e in self.journal.events), 1)

    def test_limits_are_effective_limits_not_requested_values(self):
        result = SimpleNamespace(stdout=b"200000 100000\n4294967296\n128\nMax open files 4096 4096 files\n")
        with patch.object(profile.stack, "_run", return_value=result):
            self.assertEqual(profile.verify_limits("container", 1)["cpuCores"], 2)
        result.stdout = b"max 100000\n4294967296\n128\nMax open files 4096 4096 files\n"
        with patch.object(profile.stack, "_run", return_value=result):
            with self.assertRaises((ValueError, profile.stack.StackError)):
                profile.verify_limits("container", 1)

    def test_schedule_matches_pxd_limits_and_percentiles(self):
        self.assertEqual(profile.PROFILES[64], (10, 16384, 256, 4096))
        self.assertEqual(profile.MEASURED, 1000)
        self.assertEqual(profile.MAX_SUBMISSIONS, 9351)
        self.assertEqual(profile.summary([4, 1, 3, 2])["p95Ms"], 4)
        self.assertIsNone(profile.summary([])["p95Ms"])

    def test_fixed_rate_window_replaces_only_bound_lanes(self):
        class Driver:
            def __init__(self):
                self.halted = threading.Event()
                self.cancelled = []

            def read(self, job, index, on_dispatch=None):
                self.assert_job(job)
                on_dispatch()
                return 1.0

            def assert_job(self, job):
                if job is None:
                    raise AssertionError("missing lane")

            def cancel(self, job):
                self.cancelled.append(job)

            def submit(self, arrival, on_dispatch=None):
                on_dispatch()
                return "new", 1.0

        driver = Driver()
        lanes = ["first", "second"]
        result = profile.run_window(driver, lanes, 4, 20)
        self.assertEqual(result["status"]["succeeded"], 4)
        self.assertEqual(result["admission"]["succeeded"], 4)
        self.assertEqual(len(driver.cancelled), 4)
        self.assertEqual(lanes, ["new", "new"])
        self.assertEqual(result["admission"]["latencyScope"], "ENDPOINT_RESPONSE")
        self.assertIsNotNone(result["admission"]["workflowLatency"]["p95Ms"])
        self.assertTrue(profile.window_complete(result, 4))

    def test_cleanup_is_scheduled_before_arrival_and_never_exceeds_lane_bound(self):
        class Driver:
            def __init__(self):
                self.halted = threading.Event()
                self.lock = threading.Lock()
                self.active = {"first", "second"}
                self.peak = 2
                self.events = []
                self.sequence = 0

            def cancel(self, job):
                time.sleep(.02)
                with self.lock:
                    self.active.remove(job)
                    self.events.append("cancelled")

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                with self.lock:
                    self.events.append("read")
                return 1

            def submit(self, arrival, on_dispatch=None):
                on_dispatch()
                with self.lock:
                    self.sequence += 1
                    job = str(self.sequence)
                    self.active.add(job)
                    self.peak = max(self.peak, len(self.active))
                    self.events.append("submitted")
                return job, 2

        driver = Driver()
        result = profile.run_window(driver, ["first", "second"], 4, 10)
        self.assertTrue(profile.window_complete(result, 4))
        self.assertLess(driver.events.index("cancelled"), driver.events.index("read"))
        self.assertLessEqual(driver.peak, 2)
        self.assertEqual(len(driver.active), 2)
        self.assertEqual(result["admission"]["cleanup"]["succeeded"], 4)

    def test_late_dispatch_is_never_sent_or_counted_as_endpoint_latency(self):
        class Driver:
            halted = threading.Event()

            def cancel(self, job):
                pass

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                return 1

            def submit(self, arrival, on_dispatch=None):
                time.sleep(.3)
                on_dispatch()
                raise AssertionError("late request was dispatched")

        result = profile.run_window(Driver(), ["job"], 1, 5)
        admission = result["admission"]
        self.assertEqual(admission["lateBeforeDispatch"], 1)
        self.assertEqual(admission["endpointInitiated"], 0)
        self.assertEqual(admission["failed"], 1)
        self.assertIsNone(admission["p95Ms"])
        self.assertFalse(profile.window_complete(result, 1))

    def test_resource_qualification_checks_reservations_and_sampled_headroom(self):
        self.assertTrue(all(profile.reservation_within_limits(tier) for tier in profile.PROFILES))
        with patch.dict(profile.PROFILES, {64: (6, 16384, 256, 4096)}):
            self.assertFalse(profile.reservation_within_limits(64))
        resources = profile.Resources("container")
        resources.thread = SimpleNamespace(join=lambda _: None, is_alive=lambda: False)
        resources.samples = [(0, 0, 1024, 10, 20), (1, 1_800_000, 1024, 10, 20),
                             (2, 2_000_000, 1024, 10, 20)]
        measured = resources.finish(1)
        self.assertAlmostEqual(measured["meanCpuUtilization"], .5)
        self.assertAlmostEqual(measured["peakCpuUtilization"], .9)
        self.assertFalse(measured["withinLimits"])
        resources.samples = [(0, 0, 1024, 10, 20), (1, 1_000_000, 1024, 102, 20)]
        self.assertTrue(resources.finish(1)["withinLimits"])
        resources.samples[-1] = (1, 1_000_000, 1024, 102, 3277)
        self.assertFalse(resources.finish(1)["withinLimits"])

    def test_halted_window_does_not_count_unoffered_arrivals_as_rejections(self):
        class Driver:
            halted = threading.Event()

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                return 1.0

            def cancel(self, job):
                raise RuntimeError("unknown cancellation")

        result = profile.run_window(Driver(), ["job"], 20, 20)
        for surface in result.values():
            self.assertEqual(surface["scheduled"], surface["offered"] + surface["notOffered"])
            self.assertGreater(surface["notOffered"], 0)
            self.assertEqual(surface["offered"], sum(surface[k] for k in ("succeeded", "failed", "rejected", "unknown")))

    def test_local_client_reuses_connection_and_never_replays_failed_mutation(self):
        class Response:
            status = 200
            will_close = False

            def read(self, limit):
                return b'{"ok":true}'

        class Connection:
            def __init__(self):
                self.requests = []
                self.closed = False

            def request(self, method, path, **kwargs):
                self.requests.append((method, path, kwargs))
                if path == "/fail":
                    raise OSError("lost response")

            def getresponse(self):
                return Response()

            def close(self):
                self.closed = True

        connections = []
        def factory():
            connection = Connection()
            connections.append(connection)
            return connection

        client = profile.LocalHttpClient(factory)
        self.addCleanup(client.close)
        self.assertEqual(client("token", "/one"), {"ok": True})
        client("token", "/two", "POST", {"value": 1})
        self.assertEqual(len(connections), 1)
        self.assertEqual(connections[0].requests[1][2]["headers"]["Authorization"], "Bearer token")
        with self.assertRaises(profile.stack.StackError):
            client("token", "/fail", "POST", {})
        self.assertEqual(len(connections), 1)
        self.assertTrue(connections[0].closed)
        with self.assertRaises(profile.stack.StackError):
            client("token", "//other-host")

    def test_journal_inspection_preserves_uncertain_originals(self):
        journal = profile.Journal(self.gate / "capacity-profile-journal.jsonl")
        events = [
            {"state": "SUBMITTING", "requestId": "unknown", "requestDigest": "digest"},
            {"state": "SUBMITTING", "requestId": "known", "requestDigest": "digest"},
            {"state": "ACKNOWLEDGED", "requestId": "known", "jobId": "job", "requestFingerprint": "fingerprint"},
            {"state": "CANCEL_SUBMITTING", "jobId": "job", "cancellation": {"requestId": "cancel"}},
        ]
        for event in events:
            journal.write(event)
        journal.close()
        result = profile.inspect_journal(self.gate)
        self.assertEqual(result["unknownSubmissions"], {"unknown": "digest"})
        self.assertEqual(result["unresolvedJobs"]["job"]["cancellation"], {"requestId": "cancel"})
        self.assertFalse(result["mutationAttempted"])


if __name__ == "__main__":
    unittest.main()
