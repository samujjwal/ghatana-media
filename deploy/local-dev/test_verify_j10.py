import json
import pathlib
import subprocess
import tempfile
import unittest
from unittest import mock

import stack
import verify_j10


class ReferenceSceneVerificationTest(unittest.TestCase):
    def test_binding_is_scoped_and_readback_cannot_create(self):
        with tempfile.TemporaryDirectory() as work:
            state = pathlib.Path(work)
            stack._write_private(state / "target.json", json.dumps({"targetBindingRef": "target"}), 0o600)
            def owner(_state, env, _journey):
                env.update(MEDIA_J10_PRINCIPAL="owner", MEDIA_J10_WORKSPACE="workspace")
            binding = dict(bindingRevision=1, runId="run", referenceSetId="set", sourceId="source", sourceVersion="version")
            result = subprocess.CompletedProcess([], 0, json.dumps(binding).encode(), b"")
            with (mock.patch.object(stack, "_installed_owner_environment", side_effect=owner),
                  mock.patch.object(stack, "_configure_render_tool_environment"),
                  mock.patch.object(stack, "_run", return_value=result) as command):
                with self.assertRaisesRegex(stack.StackError, "no previously verified"):
                    verify_j10.run(state, "owner", True)
                command.assert_not_called()
                verify_j10.run(state, "owner")
                saved = json.loads(stack._read_private(state / "j10-reference-binding.json", max_bytes=4096))
                self.assertEqual(saved["workspace"], "workspace")
                self.assertEqual(saved["target"], "target")
                verify_j10.run(state, "owner", True)
                self.assertIn("--readback", command.call_args.args[0])
                saved["workspace"] = "other"
                (state / "j10-reference-binding.json").chmod(0o600)
                (state / "j10-reference-binding.json").write_text(json.dumps(saved))
                with self.assertRaisesRegex(stack.StackError, "does not match"):
                    verify_j10.run(state, "owner", True)

    def test_legacy_binding_requires_new_verified_candidate(self):
        with tempfile.TemporaryDirectory() as work:
            state = pathlib.Path(work)
            stack._write_private(state / "target.json", json.dumps({"targetBindingRef": "target"}), 0o600)
            old = dict(runId="old", referenceSetId="set", sourceId="source", sourceVersion="version",
                       principal="owner", workspace="workspace", target="target")
            stack._write_private(state / "j10-reference-binding.json", json.dumps(old), 0o400)
            def owner(_state, env, _journey):
                env.update(MEDIA_J10_PRINCIPAL="owner", MEDIA_J10_WORKSPACE="workspace")
            new = dict(bindingRevision=1, runId="new", referenceSetId="new-set", sourceId="source", sourceVersion="version")
            with (mock.patch.object(stack, "_installed_owner_environment", side_effect=owner),
                  mock.patch.object(stack, "_run", return_value=subprocess.CompletedProcess([], 0, json.dumps(new).encode(), b"")) as command):
                with self.assertRaisesRegex(stack.StackError, "candidate-bound"):
                    verify_j10.run(state, "owner", True)
                command.assert_not_called()
                verify_j10.run(state, "owner")
            saved = stack._load_json(state / "j10-reference-binding.json")
            self.assertEqual(saved["previousRunId"], "old")
            self.assertEqual(saved["previousReferenceSetId"], "set")
            self.assertEqual(saved["referenceSetId"], "new-set")
            self.assertEqual(saved["runId"], "new")

    def test_failure_does_not_record_a_pass(self):
        with tempfile.TemporaryDirectory() as work:
            state = pathlib.Path(work)
            stack._write_private(state / "target.json", json.dumps({"targetBindingRef": "target"}), 0o600)
            def owner(_state, env, _journey):
                env.update(MEDIA_J10_PRINCIPAL="owner", MEDIA_J10_WORKSPACE="workspace")
            result = subprocess.CompletedProcess([], 1, b"", b"J-10 installed check failed: POST /dev/v1/reference-scenes HTTP 403 DENIED\n")
            with (mock.patch.object(stack, "_installed_owner_environment", side_effect=owner),
                  mock.patch.object(stack, "_configure_render_tool_environment"),
                  mock.patch.object(stack, "_run", return_value=result)):
                with self.assertRaisesRegex(stack.StackError, "HTTP 403 DENIED"):
                    verify_j10.run(state, "owner")
            self.assertFalse((state / "j10-reference-binding.json").exists())
