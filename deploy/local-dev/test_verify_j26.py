"""Offline runner boundaries for the disposable owner journey."""
import contextlib
import hashlib
import pathlib
import tempfile
import unittest
from unittest import mock

import stack
import verify_j26


class OwnerErasureTest(unittest.TestCase):
    def test_default_uses_verified_install_and_requires_selected_target(self):
        with (mock.patch.object(stack, "_check_execution_target") as check,
              mock.patch.object(verify_j26, "run") as invoke):
            args = ["--state-dir", "/tmp", "verify-j26-owner", "--owner-username", "chosen"]
            self.assertEqual(stack.main(args), 0)
            invoke.assert_called_once_with(pathlib.Path("/tmp").resolve(), "chosen", None)
            with contextlib.ExitStack() as cleanup:
                self.assertEqual(verify_j26.provider_mount(None, None, cleanup), [])
            invoke.reset_mock()
            check.side_effect = stack.StackError("unverified target")
            self.assertEqual(stack.main(args), 2)
            invoke.assert_not_called()

    def test_no_store_started_without_verified_owner(self):
        with (mock.patch.object(stack, "_installed_owner_environment", side_effect=stack.StackError("unverified")),
              mock.patch.object(verify_j26, "docker") as docker):
            with self.assertRaisesRegex(stack.StackError, "unverified"):
                verify_j26.run(pathlib.Path("/tmp"), "chosen")
            docker.assert_not_called()

    def test_only_digest_pinned_provider_may_shadow_install_in_disposable_container(self):
        with tempfile.TemporaryDirectory() as work, contextlib.ExitStack() as cleanup:
            root = pathlib.Path(work)
            jar = "aws-postgresql-1.jar"
            installed = root / "lib" / jar
            built = root / "providers/aws-postgresql/build/libs" / jar
            for path in (installed, built):
                path.parent.mkdir(parents=True)
            installed.write_bytes(b"installed")
            built.write_bytes(b"provider")
            with mock.patch.object(stack, "MEDIA_ROOT", root):
                for invalid in ("", "../other", "0" * 64):
                    with self.assertRaises(stack.StackError):
                        verify_j26.provider_mount(root, invalid, cleanup)
                mount = verify_j26.provider_mount(root, hashlib.sha256(b"provider").hexdigest(), cleanup)
            source, destination, mode = mount[1].split(":")
            self.assertEqual((destination, mode), ("/opt/media/lib/" + jar, "ro"))
            built.write_bytes(b"replacement")
            self.assertEqual(pathlib.Path(source).read_bytes(), b"provider")
            self.assertEqual(installed.read_bytes(), b"installed")
        self.assertFalse(pathlib.Path(source).exists())

    def test_restore_requires_independent_journal_and_excludes_erased_identity(self):
        row = ["tenant", "artifact", "erasure", "AUDIO", "a" * 64, "2026-12-15T00:00:00Z"]
        candidate = {"journal": [row], "artifacts": [["other", "artifact"]], "copies": []}
        check = verify_j26.check_restore_candidate
        with self.assertRaises(stack.StackError):
            check([], candidate)
        self.assertEqual(check([row], candidate), "METADATA_COMPATIBLE")
        self.assertEqual(check([row], dict(candidate, journal=[])), "MISSING_TOMBSTONE")
        self.assertEqual(check([row], dict(candidate, journal=[row[:-1] + ["later"]])), "MISSING_TOMBSTONE")
        candidate["artifacts"].append(row[:2])
        self.assertEqual(check([row], candidate), "ERASED_IDENTITY_PRESENT")

    def test_restore_rejects_orphaned_derived_copy_and_incomplete_inventory(self):
        row = ["tenant", "artifact", "erasure", "AUDIO", "a" * 64, "2026-12-15T00:00:00Z"]
        candidate = {"journal": [row], "artifacts": [], "copies": [["other", "artifact"]]}
        check = verify_j26.check_restore_candidate
        self.assertEqual(check([row], candidate), "METADATA_COMPATIBLE")
        self.assertEqual(check([row], dict(candidate, copies=[["tenant", "artifact"]])),
                         "ERASED_DERIVED_RECORD_PRESENT")
        self.assertEqual(check([row], {"journal": [row], "artifacts": []}), "INCOMPLETE_INVENTORY")
        self.assertEqual(check([row], dict(candidate, copies=[["tenant"]])), "INCOMPLETE_INVENTORY")
