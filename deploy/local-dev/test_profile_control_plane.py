import tempfile
import threading
import time
import unittest
import json
import hashlib
import re
import zipfile
from contextlib import ExitStack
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
    def test_preflight_reports_independent_failures_without_mutating(self):
        with ExitStack() as patches:
            def mock(obj, name, **kwargs):
                return patches.enter_context(patch.object(obj, name, **kwargs))

            mock(profile.stack, "_check_execution_target")
            mock(profile.stack, "_load_json", side_effect=[
                {"reusedImages": [], "targetBindingRef": "binding"},
                {"targetBindingRef": "binding", "tenantId": "media-local", "sha256": "a" * 64}])
            mock(profile, "require_isolated_target")
            mock(profile, "require_host_capacity")
            mock(profile.stack, "_verify_installed_dispatch", return_value={"media": "container"})
            mock(profile, "require_policy_snapshot", side_effect=profile.stack.StackError("missing policy"))
            mock(profile.stack, "_env_values", return_value={})
            mock(profile.stack, "_source_rights_allowlist_configuration", return_value=None)
            mock(profile, "require_installed_hold")
            mock(profile, "pool_snapshot", return_value=("process", {}))
            installed_policy = mock(profile, "require_installed_policy")
            mock(profile, "require_idle")
            mock(profile, "require_current_profile", side_effect=profile.stack.StackError("no approval"))
            write = mock(profile.stack, "_write_private", side_effect=AssertionError("preflight wrote"))
            provision = mock(profile, "provision", side_effect=AssertionError("preflight provisioned"))
            result = profile.preflight(Path("/target"), Path("/shared"))
            self.assertFalse(result["preliminaryChecksPassed"])
            self.assertFalse(result["qualified"])
            self.assertEqual(result["checks"]["ownerPolicy"], "FAIL")
            self.assertEqual(result["checks"]["currentProfileApproval"], "FAIL")
            self.assertEqual(result["checks"]["installedPolicy"], "NOT_CHECKED")
            self.assertEqual(result["checks"]["idleJobs"], "PASS")
            installed_policy.assert_not_called()
            write.assert_not_called()
            provision.assert_not_called()

    def test_preflight_stops_at_unbound_target(self):
        with (patch.object(profile.stack, "_check_execution_target", side_effect=profile.stack.StackError("wrong target")),
              patch.object(profile.stack, "_verify_installed_dispatch") as installed):
            result = profile.preflight(Path("/target"), Path("/shared"))
        self.assertEqual(result["checks"], {"targetBinding": "FAIL"})
        self.assertFalse(result["preliminaryChecksPassed"])
        installed.assert_not_called()

    def test_replacement_rebinds_private_receiver_and_model_peers_before_readiness(self):
        calls = []
        def run(cmd, **kwargs):
            self.assertIn("--force-recreate", cmd)
            self.assertIn("--no-deps", cmd)
            self.assertEqual(cmd[cmd.index("--pull") + 1], "never")
            if cmd[-1] == "private-ack-receiver":
                self.assertIn("--wait", cmd)
            calls.append(cmd[-1])
        with (patch.object(profile.stack, "_run", side_effect=run),
              patch.object(profile.stack, "_private_ack_configuration", return_value={}),
              patch.object(profile.stack, "_start_grounded_sidecar", side_effect=lambda *_: calls.append("vision")),
              patch.object(profile.stack, "_start_dino_sidecar", side_effect=lambda *_: calls.append("dino")),
              patch.object(profile.stack, "_wait_media_readiness", side_effect=lambda *a, **kw: calls.append("ready"))):
            profile.stack._recreate_media_and_peers(self.gate, ["docker", "compose"], {}, self.gate, {})
        self.assertEqual(calls, ["media", "private-ack-receiver", "vision", "dino", "ready"])

    def test_receiver_rebind_failure_cannot_report_ready(self):
        with (patch.object(profile.stack, "_private_ack_configuration", return_value={}),
              patch.object(profile.stack, "_run", side_effect=[None, profile.stack.StackError("receiver unhealthy")]),
              patch.object(profile.stack, "_wait_media_readiness") as ready):
            with self.assertRaisesRegex(profile.stack.StackError, "receiver unhealthy"):
                profile.stack._recreate_media_and_peers(self.gate, ["docker", "compose"], {}, None, None)
        ready.assert_not_called()

    def test_hold_waits_for_private_marker_before_canonical_readback(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job = {"jobId": "job-1", "requestId": "request-1", "requestFingerprint": "fingerprint"}
        marker = self.gate / "qualification-job-1"
        def publish(_):
            marker.write_text("job-1\nrequest-1\n" + self.facts["sha256"] + "\n")
        with patch.object(profile.time, "sleep", side_effect=publish), \
                patch.object(backend, "get_job", return_value={"status": "RUNNING", "version": 7}) as read:
            backend.verify_hold(job)
        self.assertEqual(read.call_count, 1)
        self.assertEqual(backend.held_versions["job-1"], ("request-1", "fingerprint", 7))

    def test_cancel_uses_bounded_backoff_and_requires_terminal_readback(self):
        job = {"jobId": "job-1", "requestId": "request-1", "requestFingerprint": "fingerprint"}
        def cancel_response(token, path, method, body, *args, **kwargs):
            return {"state": "CANCEL_REQUESTED", "jobId": job["jobId"], "requestId": body["requestId"],
                    "cancellationRequestId": body["requestId"]}
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, cancel_response)
        backend.owned["job-1"] = job
        backend.held_versions["job-1"] = ("request-1", "fingerprint", 7)
        terminal = {"status": "CANCELLED", "version": 9, "result": {"cancellationRequest": {
            "state": "CANCELLED", "requestId": "pxd296-cancel-job-1", "expectedJobVersion": 7,
            "providerOutcome": "NO_EFFECT_PROVEN"}}}
        with patch.object(backend, "get_job", side_effect=[{"status": "RUNNING"}, {"status": "RUNNING"}, terminal]), \
                patch.object(profile.time, "sleep") as sleep:
            backend.cancel(job)
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [.005, .01])
        self.assertFalse(backend.owned)
        self.assertEqual(self.journal.events[-1]["state"], "CANCELLED")

    def test_capacity_requires_a_separate_pinned_target_before_mutation(self):
        target = {"id": "0123456789abcdef", "composeProject": "media-local-0123456789abcdef",
                  "localPortOffset": 10000, "reusedImages": ["sha256:" + "a" * 64, "sha256:" + "b" * 64]}
        with patch.object(profile.stack, "PORT_OFFSET", 10000):
            profile.require_isolated_target(target)
            for change in ({"localPortOffset": 0}, {"composeProject": "media-local-ffffffffffffffff"},
                           {"reusedImages": None}, {"reusedImages": ["local", "latest"]}):
                with self.subTest(change=change), self.assertRaises(profile.stack.StackError):
                    profile.require_isolated_target({**target, **change})
            with (patch.object(profile.stack, "_check_execution_target"),
                  patch.object(profile.stack, "_load_json", return_value={**target, "reusedImages": None}),
                  patch.object(profile, "require_policy_snapshot") as policy,
                  patch.object(profile, "require_host_capacity") as host):
                with self.assertRaisesRegex(profile.stack.StackError, "separately bound"):
                    profile.execute(self.gate, self.gate)
                policy.assert_not_called()
                host.assert_not_called()
        with patch.object(profile.stack, "PORT_OFFSET", 0), self.assertRaises(profile.stack.StackError):
            profile.require_isolated_target(target)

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
            job["version"] += 1
            job["result"] = {"cancellationRequest": {
                **body, "state": "CANCELLED", "providerOutcome": "NO_EFFECT_PROVEN"}}
            (self.gate / ("qualification-" + job["jobId"])).unlink()
            return {"state": "CANCEL_REQUESTED", "requestId": body["requestId"],
                    "cancellationRequestId": body["requestId"], "jobId": job["jobId"]}
        raise AssertionError(path)

    def test_exact_receipt_hold_and_cancel(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        backend.read(job, 0)
        backend.cancel(job)
        self.assertEqual(set(backend.admission_timing()), {"receiptAndJournalMs", "holdVerificationMs"})
        self.assertEqual(set(backend.cleanup_timing()),
                         {"beforePostMs", "postMs", "terminalProofMs", "journalAndReleaseMs"})
        self.assertTrue(all(ms >= 0 for ms in backend.cleanup_timing().values()))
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

    def test_cancel_reuses_only_exact_terminal_projection(self):
        for mismatch in (None, "fingerprint", "request", "version", "state"):
            with self.subTest(mismatch=mismatch):
                self.jobs.clear()
                journal = Journal()
                def call(token, path, method="GET", body=None, expected=200, headers=None):
                    result = self.call(token, path, method, body, expected, headers)
                    if path.endswith("/cancel"):
                        job = dict(self.jobs[result["jobId"]])
                        if mismatch == "fingerprint":
                            job["requestFingerprint"] = "different"
                        elif mismatch == "request":
                            job["result"]["cancellationRequest"]["requestId"] = "other"
                        elif mismatch == "version":
                            job["version"] -= 1
                        elif mismatch == "state":
                            job["status"] = "RUNNING"
                        result.update(currentJobState="CANCELLED", job=job)
                    return result
                backend = profile.Backend(self.facts, lambda: "token", self.gate, journal, call)
                job, _ = backend.submit()
                if mismatch is None:
                    backend.cancel(job)
                    self.assertEqual(backend.request_counts()["cleanupReadback"], 0)
                    self.assertEqual(journal.events[-1]["state"], "CANCELLED")
                else:
                    with self.assertRaises(RuntimeError):
                        backend.cancel(job)
                    self.assertTrue(backend.halted.is_set())
                    self.assertIn(job["jobId"], backend.cancel_pending)

    def test_direct_and_polled_terminal_require_the_same_cancellation_proof(self):
        for direct in (True, False):
            for mismatch in ("missing", "request", "version", "expected", "boolean", "state", "effect"):
                with self.subTest(direct=direct, mismatch=mismatch):
                    self.jobs.clear()
                    journal = Journal()
                    def call(token, path, method="GET", body=None, expected=200, headers=None):
                        result = self.call(token, path, method, body, expected, headers)
                        if path.endswith("/cancel"):
                            job = self.jobs[result["jobId"]]
                            cancellation = job["result"]["cancellationRequest"]
                            if mismatch == "missing":
                                del job["result"]
                            elif mismatch == "version":
                                job["version"] = body["expectedJobVersion"]
                            else:
                                cancellation.update({
                                    "request": {"requestId": "other"},
                                    "expected": {"expectedJobVersion": body["expectedJobVersion"] + 1},
                                    "boolean": {"expectedJobVersion": True},
                                    "state": {"state": "CANCEL_REQUESTED"},
                                    "effect": {"providerOutcome": "UNKNOWN"},
                                }[mismatch])
                            if direct:
                                result.update(currentJobState="CANCELLED", job=job)
                        return result
                    backend = profile.Backend(self.facts, lambda: "token", self.gate, journal, call)
                    job, _ = backend.submit()
                    with self.assertRaisesRegex(RuntimeError, "projection differs"):
                        backend.cancel(job)
                    with self.assertRaisesRegex(RuntimeError, "do not resend"):
                        backend.cancel(job)
                    self.assertIn(job["jobId"], backend.owned)
                    self.assertTrue(backend.halted.is_set())
                    self.assertEqual(backend.request_counts()["cleanupCancel"], 1)
                    self.assertEqual(journal.events[-1]["state"], "CANCEL_SUBMITTING")

    def test_invalid_or_already_cancelled_hold_never_dispatches(self):
        for status, version in (("CANCELLED", 3), ("RUNNING", True), ("RUNNING", 0), ("RUNNING", 2**53)):
            with self.subTest(status=status, version=version):
                backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
                job, _ = backend.submit()
                backend.held_versions.clear()
                self.jobs[job["jobId"]].update(status=status, version=version)
                with self.assertRaises(RuntimeError):
                    backend.cancel(job)
                self.assertIn(job["jobId"], backend.owned)
                self.assertEqual(backend.request_counts()["cleanupCancel"], 0)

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

    def test_journal_syncs_every_identity_and_preserves_interrupted_tail_and_legacy_readback(self):
        path = self.gate / "capacity-profile-journal.jsonl"
        journal = profile.Journal(path)
        events = [{"state": "SUBMITTING", "requestId": "r1", "requestDigest": "a" * 64},
                  {"state": "ACKNOWLEDGED", "requestId": "r1", "jobId": "job", "requestFingerprint": "b" * 64}]
        try:
            with patch.object(profile.os, "fdatasync", wraps=profile.os.fdatasync) as sync:
                for index, event in enumerate(events, 1):
                    journal.write(event)
                    self.assertEqual(sync.call_count, index)
                    self.assertEqual(list(profile._journal_events(self.gate)), events[:index])
            self.assertGreater(path.stat().st_size, 2 * profile.JOURNAL_SLOT)
        finally:
            journal.close()
        self.assertEqual(path.stat().st_size, 2 * profile.JOURNAL_SLOT)
        self.assertEqual(list(profile._journal_events(self.gate)), events)
        path.write_text("".join(json.dumps(event) + "\n" for event in events))
        self.assertEqual(list(profile._journal_events(self.gate)), events)

    def test_journal_rejects_interior_gaps_torn_records_and_wrong_size(self):
        path = self.gate / "capacity-profile-journal.jsonl"
        journal = profile.Journal(path)
        journal.write({"state": "SUBMITTING"})
        journal.write({"state": "ACKNOWLEDGED"})
        journal.close()
        raw = path.read_bytes()
        path.write_bytes(profile.UNUSED_SLOT + raw[profile.JOURNAL_SLOT:])
        with self.assertRaisesRegex(profile.stack.StackError, "gap"):
            list(profile._journal_events(self.gate))
        path.write_bytes(raw[:-1])
        with self.assertRaisesRegex(profile.stack.StackError, "incomplete"):
            list(profile._journal_events(self.gate))
        path.write_bytes(raw[:profile.JOURNAL_SLOT] + b'{"state":\n' + profile.UNUSED_SLOT)
        with self.assertRaises(json.JSONDecodeError):
            list(profile._journal_events(self.gate))

    def test_journal_sync_failure_fences_dispatch_and_preserves_uncertain_record(self):
        path = self.gate / "capacity-profile-journal.jsonl"
        journal = profile.Journal(path)
        calls = []
        backend = profile.Backend(self.facts, lambda: "token", self.gate, journal, lambda *args: calls.append(args))
        try:
            with patch.object(profile.os, "fdatasync", side_effect=OSError("sync failed")):
                with self.assertRaises(OSError):
                    backend.submit()
            with self.assertRaisesRegex(RuntimeError, "inspection"):
                journal.write({"state": "NOT_SENT"})
        finally:
            journal.close()
        self.assertFalse(calls)
        self.assertEqual(len(profile.inspect_journal(self.gate)["unknownSubmissions"]), 1)

    def test_journal_enforces_reserved_size_limit_without_losing_synced_events(self):
        self.assertLessEqual(4 * profile.MAX_SUBMISSIONS * profile.JOURNAL_SLOT, profile.MAX_JOURNAL_BYTES)
        path = self.gate / "capacity-profile-journal.jsonl"
        with patch.object(profile, "MAX_JOURNAL_BYTES", profile.JOURNAL_SLOT):
            journal = profile.Journal(path)
            try:
                journal.write({"state": "SUBMITTING"})
                with self.assertRaisesRegex(RuntimeError, "limit"):
                    journal.write({"state": "ACKNOWLEDGED"})
            finally:
                journal.close()
            self.assertEqual(list(profile._journal_events(self.gate)), [{"state": "SUBMITTING"}])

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

    def test_empty_journal_requires_no_dispatch_and_verified_restoration(self):
        target = {"targetBindingRef": "target", "mediaDatabase": "db"}
        self.facts.update(targetBindingRef="target")
        args = (self.gate, target, self.facts, "shared")
        journal = self.gate / "capacity-profile-journal.jsonl"
        result = self.gate / "capacity-profile-result.json"
        profile.stack._write_private(journal, "")
        report = {"schema": "media.dev.capacity-profile.v1", "scope": "DEV_ONLY_CONTROL_PLANE",
                  "qualified": False, "submitted": 0, "targetRestored": True, "cancelRoleRestored": True,
                  "unknownRequestIds": [], "unresolvedJobIds": [], "tiers": [], "deploymentPolicySha256": "policy",
                  "externalWork": {"state": "NOT_MEASURED", "intervals": None}}
        with (patch.object(profile, "require_policy_snapshot", return_value=("path", "policy")),
              patch.object(profile.stack, "_psql", return_value=b"0") as read):
            for key, invalid in (("submitted", 1), ("submitted", False), ("tiers", [{}]), ("qualified", True),
                                 ("deploymentPolicySha256", "other"), ("unknownRequestIds", ["request"]),
                                 ("unresolvedJobIds", ["job"]), ("runId", "unbound"),
                                 ("targetRestored", False), ("cancelRoleRestored", False)):
                profile.stack._write_private(result, json.dumps({**report, key: invalid}))
                with self.subTest(key=key), self.assertRaises(profile.stack.StackError):
                    profile.archive_recovered_journal(*args)
            read.assert_not_called()
            profile.stack._write_private(result, json.dumps(report))
            self.assertRegex(profile.verify_unstarted_run(self.gate, "shared", target, self.facts),
                             r"^unstarted-[0-9]+$")
            run = "a" * 32
            report["runId"] = run
            profile.stack._write_private(result, json.dumps(report))
            read.return_value = b"1"
            with self.assertRaisesRegex(profile.stack.StackError, "durable work"):
                profile.archive_recovered_journal(*args)
            self.assertTrue(journal.exists())
            self.assertIn("pxd296-" + run + "-%", read.call_args.args[-1])
            read.return_value = b"0"
            profile.archive_recovered_journal(*args)
        self.assertFalse(journal.exists())
        self.assertEqual(journal.with_name(journal.name + ".recovered-unstarted-" + run).read_bytes(), b"")
        self.assertEqual(json.loads(result.with_name(result.name + ".recovered-unstarted-" + run).read_text()), report)

    def test_drained_warmup_requires_every_terminal_record_before_preserving_history(self):
        self.facts.update(targetBindingRef="target", workspaceId="workspace")
        target = {"targetBindingRef": "target", "mediaDatabase": "db"}
        prefix = "pxd296-" + "a" * 32
        args = (self.gate, target, self.facts, "shared")
        path = self.gate / "capacity-profile-journal.jsonl"
        result = self.gate / "capacity-profile-result.json"
        report = {"schema": "media.dev.capacity-profile.v1", "scope": "DEV_ONLY_CONTROL_PLANE",
                  "qualified": False, "submitted": 2, "targetRestored": True, "cancelRoleRestored": True,
                  "unknownRequestIds": [], "unresolvedJobIds": [],
                  "externalWork": {"state": "EXCLUDED_BY_INSTALLED_HOLD", "intervals": []}}
        rows, entries = [], []
        for index in (1, 2):
            request = f"{prefix}-{index}"
            job = f"job-{index}"
            fingerprint = "sha256:" + str(index) * 64
            identity = {"jobId": job, "requestId": request, "requestFingerprint": fingerprint}
            command = {"requestId": "pxd296-cancel-" + job, "expectedJobVersion": 3}
            digest = profile.transcode.digest(profile.transcode.canonical(
                profile.transcode.transcode_request(self.facts, request)))
            entries.append([{"state": "SUBMITTING", "requestId": request, "requestDigest": digest},
                            {"state": "ACKNOWLEDGED", **identity},
                            {"state": "CANCEL_SUBMITTING", **identity, "cancellation": command},
                            {"state": "CANCELLED", **identity}])
            operation = f"local-ffmpeg-transcode:{job}:1"
            rows.append({"request": request, "job": job, "fingerprint": fingerprint, "operation": operation,
                         "receipt": hashlib.sha256((operation + ":" + fingerprint[7:]).encode()).hexdigest(),
                         "state": "NO_EFFECT_PROVEN", "status": "CANCELLED", "version": 5,
                         "cancel": {**command, "state": "CANCELLED", "providerOutcome": "NO_EFFECT_PROVEN"}})
        events = [e for step in zip(*entries) for e in step]
        raw = "".join(json.dumps(e) + "\n" for e in events)
        profile.stack._write_private(path, raw)
        profile.stack._write_private(result, json.dumps(report))
        with patch.object(profile.stack, "_psql") as read:
            for invalid in (rows[:1], [rows[0], rows[0]], [rows[0], dict(rows[1], receipt="wrong")],
                            [rows[0], dict(rows[1], state="UNKNOWN")],
                            [rows[0], dict(rows[1], cancel=dict(rows[1]["cancel"], expectedJobVersion=2))]):
                read.return_value = json.dumps(invalid)
                with self.assertRaises(profile.stack.StackError):
                    profile.archive_recovered_journal(*args)
                self.assertEqual(path.read_text(), raw)
            read.return_value = json.dumps(rows[::-1])
            for invalid in (raw + json.dumps(events[-1]) + "\n", raw.replace("job-2", "job-3", 1),
                            raw.replace(events[0]["requestDigest"], "wrong")):
                profile.stack._write_private(path, invalid)
                with self.assertRaises(profile.stack.StackError):
                    profile.archive_recovered_journal(*args)
            profile.stack._write_private(path, raw)
            profile.stack._write_private(result, json.dumps(dict(report, cancelRoleRestored=False)))
            with self.assertRaises(profile.stack.StackError):
                profile.archive_recovered_journal(*args)
            profile.stack._write_private(result, json.dumps(report))
            profile.archive_recovered_journal(*args)
        self.assertEqual(path.with_name(path.name + ".recovered-" + prefix).read_text(), raw)
        self.assertEqual(json.loads(result.with_name(result.name + ".recovered-" + prefix).read_text()), report)
        self.assertFalse(path.exists())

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
        self.assertEqual(result["admission"]["clientShedByStage"], {"held": 0, "cancellation": 0, "admissionOrHold": 0})
        self.assertEqual(len(driver.cancelled), 4)
        self.assertEqual(lanes, ["new", "new"])
        self.assertEqual(result["admission"]["latencyScope"], "ENDPOINT_RESPONSE")
        self.assertIsNotNone(result["admission"]["workflowLatency"]["p95Ms"])
        self.assertTrue(profile.window_complete(result, 4))
        for field, value in (("scheduled", 3), ("offered", 3), ("startedWorkflows", 3), ("latencySamples", 3),
                             ("invalidLatencySamples", 1), ("p95Ms", None), ("p95Ms", float("nan")),
                             ("p95Ms", float("inf")), ("p95Ms", -1), ("p95Ms", True)):
            with self.subTest(field=field, value=value), patch.dict(result["status"], {field: value}):
                self.assertFalse(profile.window_complete(result, 4))
        for field, value in (("started", 3), ("failed", 1), ("succeeded", 3), ("unfilledLanes", 1)):
            with self.subTest(field=field), patch.dict(result["admission"]["cleanup"], {field: value}):
                self.assertFalse(profile.window_complete(result, 4))
        self.assertFalse(profile.window_complete({"admission": result["admission"]}, 4))

    def test_status_does_not_wait_for_a_mutation_journal_flush(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        job, _ = backend.submit()
        with profile.futures.ThreadPoolExecutor(max_workers=1) as pool:
            with backend.lock:
                result = pool.submit(backend.read, job, 0)
                self.assertGreaterEqual(result.result(timeout=2), 0)
        self.assertEqual(backend.request_counts()["status"], 1)

    def test_incomplete_warmup_stops_future_load_and_drains_owned_jobs_before_restore(self):
        backend = profile.Backend(self.facts, lambda: "token", self.gate, self.journal, self.call)
        hold = self.gate / "hold"
        with (patch.object(profile.transcode, "media_call"),
              patch.object(profile, "Backend", return_value=backend),
              patch.object(profile, "Token"), patch.object(profile, "require_idle"),
              patch.object(profile, "require_installed_policy") as policy_check,
              patch.object(profile, "require_current_profile") as profile_check,
              patch.object(profile, "require_admitted_source") as admitted,
              patch.object(profile, "provision", return_value={}) as provision,
              patch.object(profile.stack, "_verify_installed_dispatch", return_value={"media": "bound"}),
              patch.object(profile, "pool_snapshot"), patch.object(profile, "admission_snapshot"),
              patch.object(profile, "metrics_snapshot", return_value=None),
              patch.object(profile, "pool_delta", return_value={"state": "MEASURED"}),
              patch.object(profile, "admission_delta", return_value={}),
              patch.object(profile, "Resources") as resources, patch.object(profile, "PostgresDiagnostics") as postgres,
              patch.object(profile, "run_window", return_value={"status": {"clientShed": 1}, "admission": {}}) as window,
              patch.object(profile.stack, "recreate_media_target") as restore):
            resources.return_value.finish.return_value = {"state": "MEASURED", "withinLimits": True}
            postgres.return_value.finish.return_value = {"state": "MEASURED"}
            restore.side_effect = lambda *_: self.assertEqual(self.jobs["job-1"]["status"], "CANCELLED")
            report = profile._execute_profile(self.gate, self.gate, {"mediaDatabase": "db"}, self.facts,
                                              self.gate, hold, {"workspaceId": "workspace"}, ("/policy", "a" * 64), "token")
        self.assertFalse(report["qualified"])
        self.assertTrue(report["targetRestored"])
        self.assertEqual(report["submitted"], 1)
        self.assertEqual(report["tiers"][0]["stoppedAfter"], "INCOMPLETE_WARMUP")
        self.assertNotIn("measured", report["tiers"][0])
        self.assertEqual(window.call_args.args[2:], (30, 50))
        window.assert_called_once()
        provision.assert_called_once()
        self.assertEqual(policy_check.call_count, 3)
        profile_check.assert_called_once_with(self.gate, self.gate, {"mediaDatabase": "db"}, self.facts)
        policy_check.assert_called_with(self.gate, "bound", ("/policy", "a" * 64))
        admitted.assert_called_once_with(self.facts, "token")
        restore.assert_called_once()
        self.assertFalse(hold.exists())

    def test_profile_requires_one_current_exact_authority_decision(self):
        facts = dict(self.facts, schemaDigest="sha256:" + "e" * 64)
        command = profile.transcode.transcode_request(facts, "preflight")
        expected = {**command["profile"], **command["resourceBudget"], **command["deadline"],
                    "schemaDigest": facts["schemaDigest"], "classification": "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION"}
        args = (self.gate, self.gate, {"mediaDatabase": "db"}, facts)
        with (patch.object(profile.stack, "_psql", return_value=json.dumps([expected])) as sql,
              patch.object(profile.transcode, "target_schema", return_value=facts["schemaDigest"]) as schema):
            profile.require_current_profile(*args)
            query = sql.call_args.args[-1]
            for predicate in ("valid_from<=now()", "valid_until>now()", "event_kind='REVOKED'",
                              "qualification_state='QUALIFIED'", "destination_state='APPROVED'", "LIMIT 2"):
                self.assertIn(predicate, query)
            for rows in ([], [expected, expected], [dict(expected, maximumAttempts=2)],
                         [dict(expected, configurationDigest="other")], [dict(expected, classification="PUBLIC")]):
                sql.return_value = json.dumps(rows)
                with self.assertRaisesRegex(profile.stack.StackError, "unique current approval"):
                    profile.require_current_profile(*args)
            sql.return_value = json.dumps([expected])
            schema.return_value = "other"
            with self.assertRaisesRegex(profile.stack.StackError, "unique current approval"):
                profile.require_current_profile(*args)

    def test_policy_must_match_read_only_mount_and_actual_container_bytes(self):
        policy = ("/policy", "a" * 64)
        destination = profile.stack.OWNER_POLICY_CONTAINER_PATH
        mount = {"Source": policy[0], "Destination": destination, "RW": False, "Type": "bind"}
        def verify(mounts, digest):
            with (patch.object(profile, "require_policy_snapshot", return_value=policy),
                  patch.object(profile.stack, "_run", side_effect=[
                      SimpleNamespace(stdout=json.dumps(mounts).encode()),
                      SimpleNamespace(stdout=f"{digest}  {destination}\n".encode(), returncode=0)])):
                profile.require_installed_policy(self.gate, "container", policy)
        verify([mount], policy[1])
        for mounts in ([], [mount, mount], [{**mount, "RW": True}], [{**mount, "Source": "/other"}],
                       [{**mount, "Type": "volume"}]):
            with self.assertRaisesRegex(profile.stack.StackError, "read-only deployment policy"):
                verify(mounts, policy[1])
        with self.assertRaisesRegex(profile.stack.StackError, "readback differs"):
            verify([mount], "b" * 64)
        with (patch.object(profile, "require_policy_snapshot", return_value=("/other", policy[1])),
              self.assertRaisesRegex(profile.stack.StackError, "policy changed")):
            profile.require_installed_policy(self.gate, "container", policy)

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

    def test_slow_cancellation_is_counted_at_the_original_arrival_without_catch_up(self):
        arrival = threading.Event()

        class Driver:
            halted = threading.Event()

            def cancel(self, job):
                if not arrival.wait(2):
                    raise RuntimeError("status arrival was not scheduled independently")

            def read(self, job, index, on_dispatch=None):
                arrival.set()
                on_dispatch()
                return 1

            def submit(self, *args, **kwargs):
                raise AssertionError("occupied lane must not dispatch")

        result = profile.run_window(Driver(), ["held"], 1, 10)
        self.assertFalse(profile.window_complete(result, 1))
        self.assertEqual(result["admission"]["clientShedByStage"],
                         {"cancellation": 1, "admissionOrHold": 0, "held": 0})
        self.assertEqual(result["admission"]["endpointInitiated"], 0)
        self.assertEqual(result["admission"]["cleanup"]["succeeded"], 1)

    def test_late_admission_is_cancelled_even_after_its_cleanup_deadline_passes(self):
        arrival = threading.Event()

        class Driver:
            halted = threading.Event()

            def __init__(self):
                self.cancelled = []

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                if index == 2:
                    arrival.set()
                return 1

            def cancel(self, job):
                self.cancelled.append(job)

            def submit(self, arrival_time, on_dispatch=None):
                on_dispatch()
                if not arrival.wait(2):
                    raise RuntimeError("the later arrival was not offered")
                return "replacement", 1

        driver = Driver()
        result = profile.run_window(driver, ["initial"], 3, 10)["admission"]
        self.assertEqual(driver.cancelled, ["initial", "replacement"])
        self.assertEqual(result["cleanup"]["succeeded"], 2)
        self.assertGreater(result["clientShed"], 0)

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

    def test_short_resource_interval_is_diagnostic_only(self):
        resources = profile.Resources("container")
        resources.thread = SimpleNamespace(join=lambda _: None, is_alive=lambda: False)
        resources.samples = [(1, 500_000, 1024, 10, 20)]
        with patch.object(resources, "sample", return_value=(1.5, 750_000, 2048, 11, 21)):
            result = resources.finish(1)
        self.assertEqual(result["state"], "NOT_MEASURED")
        self.assertNotIn("withinLimits", result)
        self.assertEqual(result["throughDrain"]["cpuUtilization"], .25)
        self.assertEqual(result["throughDrain"]["tasks"], 11)
        with patch.object(resources, "sample", side_effect=RuntimeError("private")):
            self.assertEqual(resources.finish(1), {"state": "NOT_MEASURED"})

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

    def test_local_client_accepts_only_bounded_server_timings(self):
        class Response:
            status = 200
            will_close = False
            header = "media-handler;dur=12.000, workspace-authority;dur=3.000"
            def getheader(self, name):
                return self.header if name == "Server-Timing" else None
            def read(self, limit):
                return b'{"ok":true}'
        class Connection:
            def request(self, *args, **kwargs):
                pass
            def getresponse(self):
                return Response()
            def close(self):
                pass
        client = profile.LocalHttpClient(Connection)
        self.addCleanup(client.close)
        client("token", "/api/v2/jobs", "POST", {})
        self.assertEqual(client.server_timing(), {"handlerMs": 12.0, "workspaceAuthorityMs": 3.0})
        Response.header += ", gateway-dispatch;dur=0.250"
        client("token", "/api/v2/jobs", "POST", {})
        self.assertEqual(client.server_timing(), {"handlerMs": 12.0, "workspaceAuthorityMs": 3.0, "gatewayDispatchMs": 0.25})
        for header in ("media-handler;dur=1.000, workspace-authority;dur=3.000", "untrusted", None):
            Response.header = header
            client("token", "/other")
            self.assertIsNone(client.server_timing())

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


class AdmissionMetricsTest(unittest.TestCase):
    def test_stage_inventory_matches_media_timer(self):
        source = (Path(__file__).resolve().parents[2] /
                  "launcher/src/main/java/com/ghatana/media/launcher/MediaTranscodeAdmissionMetrics.java").read_text()
        enum = re.search(r"enum Stage\s*\{([^}]+)\}", source)
        self.assertIsNotNone(enum)
        stages = tuple(stage.strip().lower() for stage in enum.group(1).split(","))
        self.assertEqual(profile.ADMISSION_STAGES, stages)

    @staticmethod
    def scrape(count=2, seconds=.02, first_bucket=1, name=profile.ADMISSION_TIMER, stages=profile.ADMISSION_STAGES):
        lines = []
        for stage in stages:
            lines.extend((f'{name}_bucket{{stage="{stage}",le="0.01"}} {first_bucket}.0',
                          f'{name}_bucket{{le="0.1",stage="{stage}"}} {count}.0',
                          f'{name}_bucket{{stage="{stage}",le="+Inf"}} {count}.0',
                          f'{name}_count{{stage="{stage}"}} {count}.0',
                          f'{name}_sum{{stage="{stage}"}} {seconds}'))
        return "\n".join(lines) + "\n"

    def test_source_timings_do_not_mix_processes_or_include_unbounded_labels(self):
        text = self.scrape(name=profile.SOURCE_TIMER, stages=profile.SOURCE_STAGES)
        before = ("one", profile.parse_source_metrics(text + self.scrape()))
        after = ("one", profile.parse_source_metrics(self.scrape(6, .14, 3, profile.SOURCE_TIMER, profile.SOURCE_STAGES)))
        result = profile.stage_delta(before, after, profile.SOURCE_STAGES)
        self.assertEqual(set(result["stages"]), set(profile.SOURCE_STAGES))
        self.assertAlmostEqual(result["stages"]["source_policy"]["meanMs"], 30)
        self.assertEqual(profile.stage_delta(before, ("two", after[1]), profile.SOURCE_STAGES),
                         {"state": "NOT_MEASURED"})
        with self.assertRaises(ValueError):
            profile.parse_source_metrics(text.replace('stage="issue"', 'stage="issue",tenant="secret"'))

    def test_stage_deltas_do_not_mix_labels_or_treat_resets_as_zero(self):
        before = ("instance", profile.parse_admission_metrics(self.scrape()))
        after = ("instance", profile.parse_admission_metrics(self.scrape(6, .14, 3)))
        result = profile.admission_delta(before, after)
        self.assertEqual(result["state"], "MEASURED")
        self.assertEqual(set(result["stages"]), set(profile.ADMISSION_STAGES))
        self.assertEqual(result["stages"]["rights"]["observations"], 4)
        self.assertAlmostEqual(result["stages"]["rights"]["meanMs"], 30)
        self.assertEqual(result["stages"]["rights"]["p95UpperBoundMs"], 100)
        for invalid in (None, ("restarted", after[1]), before):
            self.assertEqual(profile.admission_delta(after, invalid), {"state": "NOT_MEASURED"})
        unchanged = profile.admission_delta(before, before)
        self.assertIsNone(unchanged["stages"]["rights"]["p95UpperBoundMs"])
        self.assertEqual(result["stages"]["activation_queue"]["observations"], 4)

    def test_rejects_missing_duplicate_and_unbounded_labels(self):
        text = self.scrape()
        for invalid in ("", text.replace('stage="rights"', 'stage="caller-123"'),
                        text.replace('le="+Inf"', 'le="0.1"'),
                        text.replace('stage="rights"}', 'stage="rights",tenant="private"}'),
                        text + text.splitlines()[0] + "\n", text.replace(" 0.02", " NaN")):
            with self.subTest(invalid=invalid[:100]), self.assertRaises(ValueError):
                profile.parse_admission_metrics(invalid)


class PoolMetricsTest(unittest.TestCase):
    @staticmethod
    def scrape(count=2, total=.02, timeouts=0, first_bucket=1):
        lines = ["# HELP ignored private unrelated metric", f"{profile.POOL_TIMEOUTS} {timeouts}.0"]
        for name in profile.POOL_TIMERS.values():
            lines.extend((f'{name}_bucket{{le="0.01"}} {first_bucket}.0',
                          f'{name}_bucket{{le="0.1"}} {count}.0',
                          f'{name}_bucket{{le="+Inf"}} {count}.0',
                          f"{name}_count {count}.0", f"{name}_sum {total}"))
        return "\n".join(lines) + "\n"

    def test_valid_delta_and_histogram_bound(self):
        before = ("same-container", profile.parse_pool_metrics(self.scrape()))
        after = ("same-container", profile.parse_pool_metrics(self.scrape(6, .14, 1, 3)))
        result = profile.pool_delta(before, after)
        self.assertEqual(result["state"], "MEASURED")
        self.assertEqual(result["checkoutTimeouts"], 1)
        for kind in ("checkout", "usage"):
            self.assertEqual(result[kind]["observations"], 4)
            self.assertAlmostEqual(result[kind]["meanMs"], 30)
            self.assertEqual(result[kind]["p95UpperBoundMs"], 100)

    def test_missing_malformed_reset_and_restarted_process_are_unmeasured(self):
        text = self.scrape()
        for malformed in ("", text.replace(profile.POOL_TIMEOUTS, "absent"),
                          text.replace('le="+Inf"', 'le="0.1"'),
                          text.replace(" 0.02", " NaN"), text.replace(" 2.0", " -1"),
                          text.replace('le="0.01"', 'le="NaN"'),
                          text + f"{profile.POOL_TIMEOUTS} 0\n"):
            with self.subTest(malformed=malformed), self.assertRaises(ValueError):
                profile.parse_pool_metrics(malformed)
        before = ("original", profile.parse_pool_metrics(self.scrape(6, .14, 2, 3)))
        for after in (None, ("restarted", before[1]),
                      ("original", profile.parse_pool_metrics(self.scrape(2, .02, 0, 1))),
                      ("original", profile.parse_pool_metrics(self.scrape(6, .14, 2, 3))),
                      ("original", profile.parse_pool_metrics(self.scrape(8, .2, 2, 2)))):
            with self.subTest(after=after):
                self.assertEqual(profile.pool_delta(before, after), {"state": "NOT_MEASURED"})
        self.assertEqual(profile.pool_delta(None, before), {"state": "NOT_MEASURED"})

    def test_snapshot_is_local_bounded_and_closes_on_failure(self):
        class Connection:
            def __init__(self, *args, **kwargs):
                self.closed = False
                self.requested = None

            def request(self, method, path, headers):
                self.requested = (method, path, headers)

            def getresponse(self):
                return self

            status = 200

            def read(self, limit):
                self.limit = limit
                return b"x" * limit

            def close(self):
                self.closed = True

        connection = Connection()
        identity = "a" * 64 + " 2026-12-17T00:00:00.000000000Z true"
        with patch.object(profile.stack, "_run", return_value=SimpleNamespace(stdout=identity.encode())), \
                patch.object(profile.http.client, "HTTPConnection", return_value=connection) as factory:
            self.assertIsNone(profile.pool_snapshot("container"))
        factory.assert_called_once_with("127.0.0.1", profile.stack.MEDIA_PORT, timeout=5)
        self.assertEqual(connection.requested[:2], ("GET", "/metrics"))
        self.assertEqual(connection.limit, profile.POOL_METRICS_LIMIT + 1)
        self.assertTrue(connection.closed)


class PostgresDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.sample = {"visible": True, "transactions": 3, "maxTransactionAgeMs": 125,
                       "lockWaiters": 1, "unknownLockWaitAges": 0, "maxLockWaitAgeMs": 42}
        self.diagnostics = profile.PostgresDiagnostics("state", "shared", "isolated_media")

    def test_sample_reads_only_aggregate_ages_from_selected_database(self):
        with patch.object(profile.stack, "_psql", return_value=json.dumps(self.sample).encode()) as sql:
            self.assertEqual(self.diagnostics.sample(), {"transactions": 3, "maxTransactionAgeMs": 125,
                             "lockWaiters": 1, "maxLockWaitAgeMs": 42})
        state, shared, db, query = sql.call_args.args
        self.assertEqual((state, shared, db), ("state", "shared", "isolated_media"))
        self.assertIn("BEGIN READ ONLY", query)
        self.assertIn("statement_timeout", query)
        self.assertIn("pg_stat_activity", query)
        self.assertIn("pg_locks", query)
        self.assertIn("current_database()", query)
        self.assertIn("pid <> pg_backend_pid()", query)
        self.assertNotRegex(query, r"\b(query|usename|application_name)\b")

    def test_single_database_observation_cannot_qualify(self):
        self.diagnostics.count = 1
        self.diagnostics.peaks["transactions"] = 3
        result = self.diagnostics.finish()
        self.assertEqual(result["state"], "NOT_MEASURED")
        self.assertEqual(result["singleObservation"]["transactions"], 3)
        self.assertNotIn("peakTransactions", result)

    def test_invalid_or_incomplete_measurements_fail_closed(self):
        for value in (b"not json", b"null", json.dumps({**self.sample, "visible": False}).encode(),
                      json.dumps({**self.sample, "unknownLockWaitAges": 1}).encode(),
                      json.dumps({**self.sample, "transactions": True}).encode(),
                      json.dumps({**self.sample, "maxLockWaitAgeMs": -1}).encode(),
                      json.dumps({**self.sample, "lockWaiters": 0}).encode(),
                      json.dumps({**self.sample, "query": "private details"}).encode()):
            with self.subTest(value=value), patch.object(profile.stack, "_psql", return_value=value):
                self.diagnostics.loop()
                self.assertTrue(self.diagnostics.failed)
                self.assertEqual(self.diagnostics.finish(), {"state": "NOT_MEASURED"})
                self.assertNotIn("private details", repr(self.diagnostics.finish()))
                self.diagnostics = profile.PostgresDiagnostics("state", "shared", "isolated_media")

    def test_sql_failure_is_sanitized_and_stops_sampling(self):
        with patch.object(profile.stack, "_psql", side_effect=RuntimeError("private connection details")) as sql:
            self.diagnostics.start()
            self.diagnostics.thread.join(2)
            result = self.diagnostics.finish()
        self.assertFalse(self.diagnostics.thread.is_alive())
        self.assertEqual(result, {"state": "NOT_MEASURED"})
        self.assertEqual(sql.call_count, 1)
        self.assertNotIn("private", repr(result))

    def test_stop_joins_worker_and_returns_only_observed_peaks(self):
        ready = threading.Event()
        count = 0

        def sample():
            nonlocal count
            count += 1
            if count == 2:
                ready.set()
            return {"transactions": count, "maxTransactionAgeMs": 100 * count,
                    "lockWaiters": 1, "maxLockWaitAgeMs": 20 * count}

        self.diagnostics.INTERVAL_SECONDS = .01
        with patch.object(self.diagnostics, "sample", side_effect=sample):
            self.diagnostics.start()
            self.assertTrue(ready.wait(2))
            result = self.diagnostics.finish()
        self.assertFalse(self.diagnostics.thread.is_alive())
        self.assertEqual(result["state"], "MEASURED")
        self.assertGreaterEqual(result["samples"], 2)
        self.assertEqual(result["peakTransactionAgeMs"], 100 * result["peakTransactions"])
        self.assertEqual(result["peakLockWaitAgeMs"], 20 * result["peakTransactions"])
        self.assertNotIn("query", result)

    def test_sample_limit_and_late_failure_do_not_qualify(self):
        self.diagnostics.MAX_SAMPLES = 2
        self.diagnostics.INTERVAL_SECONDS = 0
        sample = {k: v for k, v in self.sample.items() if k not in ("visible", "unknownLockWaitAges")}
        with patch.object(self.diagnostics, "sample", return_value=sample) as sql:
            self.diagnostics.start()
            self.diagnostics.thread.join(2)
            self.assertEqual(self.diagnostics.finish(), {"state": "NOT_MEASURED"})
        self.assertEqual(sql.call_count, 2)
        self.assertFalse(self.diagnostics.thread.is_alive())


if __name__ == "__main__":
    unittest.main()
