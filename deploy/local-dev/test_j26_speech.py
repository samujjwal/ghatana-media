"""Offline checks for the temporary, target-bound J-26 speech grant."""
import copy
import hashlib
import json
import pathlib
import tempfile
import unittest
import uuid
from unittest import mock

import j26_speech as speech
import j03_target
import stack


class SpeechScopeTest(unittest.TestCase):
    def setUp(self):
        self.base = {"action": "grant", "tenantId": "media-local", "workspaceId": "workspace",
                     "principalId": "principal", "requestId": str(uuid.uuid4()), "expectedRevision": "3",
                     "scopes": ["existing.scope"], "expiresAt": "2030-01-01T00:00:00Z"}
        self.target = {"targetBindingRef": "sha256:" + "a" * 64}
        self.revision = 3
        self.applied = {}

    def admin(self, state, shared, request, target):
        self.assertEqual(target, self.target)
        key = request["requestId"]
        if key in self.applied:
            self.assertEqual(self.applied[key], request)
            return
        if int(request["expectedRevision"]) != self.revision:
            raise stack.StackError("revision conflict")
        self.applied[key] = copy.deepcopy(request)
        self.revision += 1

    def test_scope_is_exact_and_restored_after_failure(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            (state / "owners").mkdir()
            with self.assertRaisesRegex(RuntimeError, "probe"):
                with speech.temporary_scope(state, "chosen"):
                    self.assertEqual(self.revision, 5)
                    grant = list(self.applied.values())[-1]
                    self.assertEqual(grant["scopes"], ["existing.scope", speech.SCOPE])
                    self.assertEqual(grant["expiresAt"], self.base["expiresAt"])
                    raise RuntimeError("probe")
            self.assertEqual(self.revision, 6)
            restore = list(self.applied.values())[-1]
            self.assertEqual(restore["scopes"], self.base["scopes"])
            journal, = (state / "owners").glob("*.json")
            self.assertEqual(json.loads(journal.read_text())["state"], "RESTORED")
            with speech.temporary_scope(state, "chosen"):
                self.assertEqual(self.revision, 7)
            self.assertEqual(self.revision, 8)

    def test_pending_journal_reconciles_before_new_grant(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            owners = state / "owners"
            owners.mkdir()
            grant, restore = speech.requests_for(self.base, 4)
            self.admin(state, None, self.base, self.target)
            self.admin(state, None, grant, self.target)
            stem = hashlib.sha256(b"chosen").hexdigest()[:16]
            stack._write_private(owners / (stem + "-j26-speech-membership.json"), json.dumps({
                **self.target, "state": "PENDING", "grant": grant, "restore": restore}))
            with speech.temporary_scope(state, "chosen"):
                self.assertEqual(self.revision, 7)
            self.assertEqual(self.revision, 8)

    def test_journal_rejects_other_targets_and_extra_scopes(self):
        grant, restore = speech.requests_for(self.base, 4)
        journal = {**self.target, "grant": grant, "restore": restore}
        speech.validate_journal(journal, self.base, self.target)
        with self.assertRaises(stack.StackError):
            speech.validate_journal(journal, self.base, {"targetBindingRef": "sha256:" + "b" * 64})
        grant["scopes"].append("unrelated.scope")
        with self.assertRaises(stack.StackError):
            speech.validate_journal(journal, self.base, self.target)

    def test_preserves_prior_j03_scopes_and_expiry(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            (state / "owners").mkdir()
            request = j03_target.scope_request(self.base, self.target, str(uuid.uuid4()))
            stem = hashlib.sha256(b"chosen").hexdigest()[:16]
            stack._write_private(state / ("j03-owner-scope-" + stem + ".json"), json.dumps({
                "targetBindingRef": self.target["targetBindingRef"], "priorRequestId": self.base["requestId"],
                "request": request}))
            with speech.temporary_scope(state, "chosen"):
                grant = list(self.applied.values())[-1]
                self.assertEqual(grant["scopes"], [*request["scopes"], speech.SCOPE])
                self.assertEqual(grant["expiresAt"], request["expiresAt"])
            restore = list(self.applied.values())[-1]
            self.assertEqual(restore["scopes"], request["scopes"])
            self.assertEqual(restore["expiresAt"], request["expiresAt"])

    def test_foreign_revision_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            (state / "owners").mkdir()
            with self.assertRaisesRegex(stack.StackError, "revision conflict"):
                with speech.temporary_scope(state, "chosen"):
                    self.revision += 1
            journal, = (state / "owners").glob("*.json")
            self.assertEqual(json.loads(journal.read_text())["state"], "PENDING")
            self.assertEqual(self.revision, 6)

    def test_interleaved_render_and_speech_scopes_restore_only_their_addition(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            (state / "owners").mkdir()
            for scope in (speech.SCOPE, speech.RENDER_SCOPE, speech.SCOPE, speech.RENDER_SCOPE):
                with speech.temporary_scope(state, "chosen", scope):
                    grant = list(self.applied.values())[-1]
                    self.assertEqual(grant["scopes"], [*self.base["scopes"], scope])
                    self.assertEqual(grant["expiresAt"], self.base["expiresAt"])
                self.assertEqual(list(self.applied.values())[-1]["scopes"], self.base["scopes"])
            self.assertEqual(self.revision, 12)
            self.assertEqual(len(list((state / "owners").glob("*.json"))), 4)

    def test_render_journal_cannot_add_a_different_scope(self):
        grant, restore = speech.requests_for(self.base, 4, speech.RENDER_SCOPE)
        journal = {**self.target, "grant": grant, "restore": restore}
        speech.validate_journal(journal, self.base, self.target, speech.RENDER_SCOPE)
        with self.assertRaises(stack.StackError):
            speech.validate_journal(journal, self.base, self.target, speech.SCOPE)
        with self.assertRaises(stack.StackError):
            speech.requests_for(self.base, 4, "unrelated.scope")

    def test_legacy_restored_checkpoint_is_replayed_before_render_grant(self):
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(stack, "_owner_workspace_request", return_value=self.base), \
             mock.patch.object(stack, "_load_json", return_value=self.target), \
             mock.patch.object(stack, "_apply_membership_grant", side_effect=self.admin):
            state = pathlib.Path(tmp)
            owners = state / "owners"
            owners.mkdir()
            self.admin(state, None, self.base, self.target)
            grant, restore = speech.requests_for(self.base, 8)
            self.applied[grant["requestId"]] = grant
            self.applied[restore["requestId"]] = restore
            self.revision = 10
            stem = hashlib.sha256(b"chosen").hexdigest()[:16]
            stack._write_private(owners / (stem + speech.JOURNALS[speech.SCOPE]), json.dumps({
                **self.target, "state": "RESTORED", "grant": grant, "restore": restore}))
            with speech.temporary_scope(state, "chosen", speech.RENDER_SCOPE):
                self.assertEqual(self.revision, 11)
            self.assertEqual(self.revision, 12)


if __name__ == "__main__":
    unittest.main()
