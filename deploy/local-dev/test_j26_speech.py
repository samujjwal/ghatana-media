"""Offline checks for the temporary, target-bound J-26 speech grant."""
import copy
import contextlib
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
import verify_j26


class StockBindingTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = pathlib.Path(temporary.name)
        self.model = self.root / "model"
        self.model.mkdir()
        self.script = self.root / "synth.py"
        self.worker = self.root / "worker.py"
        self.script.write_bytes(b"synthesis")
        self.worker.write_bytes(b"worker")
        entries = []
        for role, name in (("WEIGHTS", "kokoro-v1_0.pth"), ("CONFIG", "config.json"),
                           ("VOICE", "voices/af_heart.pt"), ("LICENSE", "LICENSE-Apache-2.0.txt"),
                           ("MODEL_CARD", "README.md")):
            path = self.model / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(name.encode())
            entries.append({"role": role, "path": name, "sha256": speech.file_sha256(path)})
        self.pin = {"modelKey": "kokoro-82m", "modelId": "hexgrad/Kokoro-82M", "modality": "TEXT_TO_SPEECH",
                    "source": {"url": "https://example.invalid/model", "revision": "pinned"}, "files": entries}
        pin_path = self.root / "config/model-runtimes/kokoro-82m.manifest.example.json"
        pin_path.parent.mkdir(parents=True)
        pin_path.write_text(json.dumps(self.pin))
        self.manifest = dict(self.pin, license={"spdx": "Apache-2.0"}, voiceCloning="NOT_SUPPORTED",
                             verifiedLanguages=["en"], runtime={"name": "kokoro", "executableSha256": speech.file_sha256(self.script),
                             "workerSha256": "a" * 64, "additionalWorkerSha256": [speech.file_sha256(self.worker)]})
        patch = mock.patch.object(stack, "MEDIA_ROOT", self.root)
        patch.start()
        self.addCleanup(patch.stop)

    def verify(self):
        (self.model / "manifest.json").write_text(json.dumps(self.manifest))
        speech.verify_stock_binding(self.model, self.script, self.worker)

    def test_accepts_exact_stock_artifacts_and_additional_worker_pin(self):
        self.verify()

    def test_refuses_changed_revision_voice_or_worker(self):
        self.manifest["source"] = {"url": "https://example.invalid/model", "revision": "other"}
        with self.assertRaises(stack.StackError):
            self.verify()
        self.manifest["source"] = self.pin["source"]
        voice = self.model / "voices/af_heart.pt"
        voice.write_bytes(b"changed")
        with self.assertRaises(stack.StackError):
            self.verify()
        voice.write_bytes(b"voices/af_heart.pt")
        self.worker.write_bytes(b"changed")
        with self.assertRaises(stack.StackError):
            self.verify()

    def test_refuses_duplicate_entries_and_malformed_worker_pin(self):
        self.manifest["files"] = [*self.pin["files"], self.pin["files"][0]]
        with self.assertRaises(stack.StackError):
            self.verify()
        self.manifest["files"] = self.pin["files"]
        self.manifest["runtime"]["additionalWorkerSha256"].append("invalid")
        with self.assertRaises(stack.StackError):
            self.verify()

    def test_refuses_symlinked_voice_directory(self):
        voices = self.model / "voices"
        outside = self.root / "outside"
        voices.rename(outside)
        voices.symlink_to(outside, target_is_directory=True)
        with self.assertRaises(stack.StackError):
            self.verify()


class DisposableTtsOverlayTest(unittest.TestCase):
    def test_overlay_requires_exact_built_digest_and_never_changes_installed_jar(self):
        with tempfile.TemporaryDirectory() as temporary, contextlib.ExitStack() as cleanup:
            root = pathlib.Path(temporary)
            installed = root / "installed"
            (installed / "lib").mkdir(parents=True)
            (installed / "lib/tts-service.jar").write_bytes(b"installed")
            built = root / "modules/speech/tts-service/build/libs/tts-service.jar"
            built.parent.mkdir(parents=True)
            built.write_bytes(b"built")
            digest = hashlib.sha256(b"built").hexdigest()
            with mock.patch.object(stack, "MEDIA_ROOT", root):
                with self.assertRaises(stack.StackError):
                    verify_j26.tts_provider_mount(installed, "0" * 64, cleanup)
                mount = verify_j26.tts_provider_mount(installed, digest, cleanup)
            self.assertEqual(mount[0], "-v")
            frozen, destination, mode = mount[1].split(":")
            self.assertEqual(pathlib.Path(frozen).read_bytes(), b"built")
            self.assertEqual((destination, mode), ("/opt/media/lib/tts-service.jar", "ro"))
            self.assertEqual((installed / "lib/tts-service.jar").read_bytes(), b"installed")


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
