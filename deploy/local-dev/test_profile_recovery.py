import contextlib
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import profile_control_plane as profile


class CapacityRecoveryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = Path(tmp.name)
        self.request = "pxd296-" + "a" * 32 + "-26"
        self.job_id = "93070719-085e-44f5-a794-70355667618f"
        self.facts = {"targetBindingRef": "target", "tenantId": "media-local", "principalId": "owner",
                      "workspaceId": "workspace", "artifactId": "artifact", "sha256": "b" * 64}
        self.binding = {"targetBindingRef": "target", "principal": "owner", "workspaceId": "workspace"}
        self.observation = {"outcome": "BOUND_JOB_OBSERVED_UNFENCED", "jobId": self.job_id,
                            "requestId": self.request, "requestDigest": "c" * 64,
                            "requestFingerprint": "sha256:" + "d" * 64}
        self.job = {"jobId": self.job_id, "requestId": self.request, "tenantId": "media-local",
                    "principalId": "owner", "artifactId": "artifact", "workspaceId": "workspace",
                    "fingerprint": self.observation["requestFingerprint"], "status": "ACCEPTED", "version": 2,
                    "attempts": [{"number": 1, "state": "DISPATCH_INTENDED", "effect": False}],
                    "delegations": 0, "outputs": 0, "otherActive": 0, "cancel": None}
        for path, value in (("target.json", {"targetBindingRef": "target"}),
                            ("transcode-source.json", self.facts),
                            ("secrets/transcode-submitter-binding.json", self.binding)):
            profile.stack._write_private(self.state / path, json.dumps(value))
        self.gate = self.state / "transcode-spool/fault-gates" / ("hold-before-effect-" + "b" * 16)
        profile.stack._write_private(self.gate, "hold\n", exclusive=True)
        self.base = set(profile.transcode.DESTINATION_ROLES) | {"media:job:create", "media:job:read", "media:job:reconcile"}
        self.roles = set(self.base)
        self.posts = 0
        self.restarts = 0
        self.lost_response = False
        patches = contextlib.ExitStack()
        self.addCleanup(patches.close)
        for name, value in (("_check_execution_target", None), ("_verify_installed_dispatch", {"media": "container"}),
                            ("recreate_media_target", None)):
            patches.enter_context(patch.object(profile.stack, name, return_value=value))
        patches.enter_context(patch.object(profile.stack, "recreate_media_target", side_effect=self.restart))
        patches.enter_context(patch.object(profile, "require_installed_hold"))
        patches.enter_context(patch.object(profile, "require_idle"))
        patches.enter_context(patch.object(profile, "inspect_journal", return_value={
            "unknownSubmissions": {self.request: "c" * 64}, "unresolvedJobs": {}}))
        patches.enter_context(patch.object(profile, "inspect_submission", return_value=self.observation))
        patches.enter_context(patch.object(profile, "recovery_job_readback", side_effect=lambda *a: copy.deepcopy(self.job)))
        patches.enter_context(patch.object(profile, "recovery_token", return_value="token"))
        patches.enter_context(patch.object(profile.faults, "source_media_roles", side_effect=lambda *a: set(self.roles)))
        patches.enter_context(patch.object(profile.faults, "cancel_role", side_effect=self.role))
        patches.enter_context(patch.object(profile.transcode, "media_call", side_effect=self.call))

    def role(self, state, binding, grant):
        self.assertEqual(binding, self.binding)
        if grant:
            self.roles.add("media:job:cancel")
        else:
            self.roles.discard("media:job:cancel")

    def call(self, token, path, method="GET", body=None, expected=200, headers=None):
        self.assertEqual(token, "token")
        if method == "PUT":
            self.assertEqual(path, "/api/v1/workspace-context")
            return None
        if method == "GET":
            return {**self.job, "requestFingerprint": self.job["fingerprint"]}
        self.assertEqual(method, "POST")
        self.assertEqual(path, "/api/v1/jobs/" + self.job_id + "/cancel")
        self.assertIn("media:job:cancel", self.roles)
        self.assertEqual(headers["Idempotency-Key"], body["requestId"])
        self.assertEqual(body["expectedJobVersion"], self.job["version"])
        self.posts += 1
        if self.lost_response:
            raise OSError("response lost")
        self.job["cancel"] = {**body, "providerOutcome": "NO_DISPATCH"}
        return {"jobId": self.job_id, "requestId": body["requestId"],
                "cancellationRequestId": body["requestId"], "state": "CANCEL_REQUESTED"}

    def restart(self, *args):
        self.restarts += 1
        self.job["status"] = "CANCELLED"
        self.job["attempts"][0]["state"] = "NO_EFFECT_PROVEN"
        self.job["cancel"]["providerOutcome"] = "NO_DISPATCH_PROVEN"

    def recover(self):
        return profile.recover_submission(self.state, Path("shared"), self.request, self.job_id)

    def test_cancel_once_and_read_back_fenced_terminal(self):
        proof = self.recover()
        self.assertFalse(proof["redispatched"])
        self.assertTrue(proof["targetRestored"])
        self.assertEqual(proof["readback"]["attemptState"], "NO_EFFECT_PROVEN")
        self.assertEqual(self.roles, self.base)
        self.assertEqual((self.posts, self.restarts), (1, 1))
        self.assertFalse(self.gate.exists())
        self.assertEqual(json.loads((self.state / ("capacity-profile-recovery-" + self.request + ".json")).read_text()), proof)

    def test_mismatch_or_effect_never_cancels(self):
        original = copy.deepcopy(self.job)
        for field, value in (("fingerprint", "other"), ("principalId", "other"), ("outputs", 1),
                             ("delegations", 1), ("otherActive", 1), ("version", True)):
            with self.subTest(field=field):
                self.job = {**copy.deepcopy(original), field: value}
                with self.assertRaises(profile.stack.StackError):
                    self.recover()
        self.job = copy.deepcopy(original)
        self.job["attempts"][0]["effect"] = True
        with self.assertRaises(profile.stack.StackError):
            self.recover()
        self.assertEqual((self.posts, self.restarts), (0, 0))
        self.assertEqual(self.roles, self.base)

    def test_lost_response_revokes_and_never_resends(self):
        self.lost_response = True
        with self.assertRaises(OSError):
            self.recover()
        self.assertEqual(self.roles, self.base)
        with self.assertRaisesRegex(profile.stack.StackError, "not durably proven"):
            self.recover()
        self.assertEqual((self.posts, self.restarts), (1, 0))
        self.assertTrue(self.gate.exists())


if __name__ == "__main__":
    unittest.main()
