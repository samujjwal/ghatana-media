"""Offline tests for coherent local launcher and license-catalog selection."""
import importlib.util
import json
import pathlib
import tempfile
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("media_local_dev_stack_candidate", pathlib.Path(__file__).with_name("stack.py"))
stack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stack)


class RuntimeCandidateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.repo = self.root / "repo"
        self.state = self.root / "state"
        self.state.mkdir()
        launcher = self.repo / "launcher/build/managed-install/launcher"
        (launcher / "bin").mkdir(parents=True)
        (launcher / "bin/launcher").write_text("launcher v1")
        (launcher / "lib").mkdir()
        (launcher / "lib/runtime.jar").write_bytes(b"jar v1")
        evidence = self.repo / "proof/license.txt"
        evidence.parent.mkdir()
        evidence.write_text("license")
        catalog = self.repo / "config/development/verified-source-license-catalog.json"
        catalog.parent.mkdir(parents=True)
        catalog.write_text(json.dumps({"schemaVersion": 2, "entries": [{
            "verificationEvidenceRef": "https://publisher.example/;repo:proof/license.txt",
            "preparationManifestRef": "repo:proof/license.txt",
        }]}))
        self.launcher = launcher
        self.catalog = catalog
        self.patch = mock.patch.object(stack, "MEDIA_ROOT", self.repo)
        self.patch.start()
        self.addCleanup(self.patch.stop)

    def test_pair_is_frozen_and_old_selection_can_be_restored(self):
        with mock.patch.object(stack, "_probe_runtime_catalog") as probe:
            first = stack.stage_runtime_candidate(self.state)
            self.assertEqual(probe.call_count, 1)
            (self.launcher / "lib/runtime.jar").write_bytes(b"jar v2")
            self.catalog.write_text(self.catalog.read_text() + " ")
            selected = stack._runtime_selection_path(self.state)
            self.assertEqual((selected / "launcher/lib/runtime.jar").read_bytes(), b"jar v1")
            second = stack.stage_runtime_candidate(self.state)
            self.assertNotEqual(first, second)
            stack._select_runtime_candidate(self.state, first)
            self.assertEqual(stack._runtime_selection_path(self.state), selected)

    def test_legacy_live_mount_is_not_used_as_managed_source(self):
        legacy = self.repo / "launcher/build/install/launcher"
        (legacy / "bin").mkdir(parents=True)
        (legacy / "bin/launcher").write_text("live")
        (legacy / "lib").mkdir()
        (legacy / "lib/runtime.jar").write_bytes(b"live")
        with mock.patch.object(stack, "_probe_runtime_catalog"):
            identity = stack.stage_runtime_candidate(self.state)
        candidate = stack._runtime_selection_path(self.state)
        self.assertEqual(candidate.name, identity)
        self.assertEqual((candidate / "launcher/lib/runtime.jar").read_bytes(), b"jar v1")
        self.assertEqual((legacy / "lib/runtime.jar").read_bytes(), b"live")

    def test_incompatible_catalog_preserves_previous_selection(self):
        with mock.patch.object(stack, "_probe_runtime_catalog"):
            first = stack.stage_runtime_candidate(self.state)
        with mock.patch.object(stack, "_probe_runtime_catalog", side_effect=stack.StackError("incompatible")), \
                mock.patch.object(stack, "_run") as external:
            with self.assertRaises(stack.StackError):
                stack.stage_runtime_candidate(self.state)
            external.assert_not_called()
        self.assertEqual(stack._runtime_selection_path(self.state).name, first)

    def test_modified_candidate_fails_before_recreation(self):
        with mock.patch.object(stack, "_probe_runtime_catalog"):
            stack.stage_runtime_candidate(self.state)
        selected = stack._runtime_selection_path(self.state)
        (selected / "catalog.json").write_text("{}")
        with mock.patch.object(stack, "_check_execution_target"), \
                mock.patch.object(stack, "_verify_installed_dispatch"), \
                mock.patch.object(stack, "_verify_compose_paths"), \
                mock.patch.object(stack, "_run") as external:
            with self.assertRaises(stack.StackError):
                stack.recreate_media_target(self.state, self.root)
            external.assert_not_called()

    def test_missing_or_symlink_evidence_is_rejected(self):
        (self.repo / "proof/license.txt").unlink()
        (self.repo / "proof/license.txt").symlink_to(self.catalog)
        with mock.patch.object(stack, "_probe_runtime_catalog") as probe:
            with self.assertRaises(stack.StackError):
                stack.stage_runtime_candidate(self.state)
            probe.assert_not_called()
        self.assertIsNone(stack._runtime_selection_path(self.state))


if __name__ == "__main__":
    unittest.main()
