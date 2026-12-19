import contextlib
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import profile_control_plane as profile


class CapacityRoleLifecycleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.state = Path(temp.name)
        gate = self.state / "transcode-spool/fault-gates"
        gate.mkdir(parents=True, mode=0o700)
        gate.parent.chmod(0o700)
        target_id = "0123456789abcdef"
        self.target = {"targetBindingRef": "sha256:" + "a" * 64, "id": target_id,
                       "composeProject": profile.stack.PROJECT_PREFIX + target_id,
                       "localPortOffset": 10000,
                       "reusedImages": ["sha256:" + "b" * 64, "sha256:" + "c" * 64]}
        self.facts = {"targetBindingRef": self.target["targetBindingRef"], "tenantId": "media-local",
                      "principalId": "owner", "workspaceId": "workspace", "sha256": "b" * 64}
        for name, value in (("target.json", self.target), ("transcode-source.json", self.facts)):
            profile.stack._write_private(self.state / name, json.dumps(value))
        self.binding = {"targetBindingRef": self.target["targetBindingRef"], "principal": "owner",
                        "workspaceId": "workspace", "subject": "subject"}
        self.base = set(profile.transcode.DESTINATION_ROLES) | {"media:job:create", "media:job:read", "media:job:reconcile"}
        self.roles = set(self.base)
        self.events = []
        self.grant_failure = self.revoke_failure = self.readback_failure = False
        self.run_failure = False
        self.changed_binding = False
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(patch.object(profile.stack, "PORT_OFFSET", 10000))
        for name, value in (("_check_execution_target", None), ("_verify_installed_dispatch", {"media": "container"})):
            self.stack.enter_context(patch.object(profile.stack, name, return_value=value))
        self.stack.enter_context(patch.object(profile.stack, "_env_values", return_value={}))
        self.stack.enter_context(patch.object(profile.stack, "_owner_policy_snapshot_configuration",
                                              return_value=("/owned-policy", "a" * 64)))
        self.stack.enter_context(patch.object(profile, "require_installed_hold"))
        self.installed_policy = self.stack.enter_context(patch.object(profile, "require_installed_policy"))
        self.pool = self.stack.enter_context(patch.object(profile, "pool_snapshot", return_value=("instance", {})))
        self.stack.enter_context(patch.object(profile, "require_host_capacity"))
        self.stack.enter_context(patch.object(profile, "require_idle"))
        self.profile_check = self.stack.enter_context(patch.object(profile, "require_current_profile"))
        self.stack.enter_context(patch.object(profile, "require_admitted_source"))
        self.stack.enter_context(patch.object(profile, "archive_recovered_journal"))
        self.stack.enter_context(patch.object(profile.shutil, "disk_usage", return_value=SimpleNamespace(free=10**12)))
        self.stack.enter_context(patch.object(profile.transcode, "destination_identity", side_effect=self.identity))
        self.stack.enter_context(patch.object(profile.faults, "source_media_roles", side_effect=self.read_roles))
        self.stack.enter_context(patch.object(profile.faults, "cancel_role", side_effect=self.update_role))
        self.stack.enter_context(patch.object(profile, "_execute_profile", side_effect=self.run_profile))

    def identity(self, state, shared, *, source=False, cancel=False):
        self.assertTrue(source)
        self.events.append("identity-cancel" if cancel else "identity-base")
        binding = {**self.binding, "subject": "other"} if cancel and self.changed_binding else self.binding
        return binding, "cancel-token" if cancel else "base-token"

    def read_roles(self, state, binding):
        self.assertEqual(binding, self.binding)
        self.events.append("read")
        if self.readback_failure and "revoke" in self.events:
            raise OSError("readback unavailable")
        return set(self.roles)

    def update_role(self, state, binding, grant):
        self.assertEqual(binding, self.binding)
        self.events.append("grant" if grant else "revoke")
        if grant:
            self.roles.add("media:job:cancel")
            if self.grant_failure:
                raise OSError("grant response lost")
        else:
            if self.revoke_failure:
                raise OSError("revoke response lost")
            self.roles.discard("media:job:cancel")

    def run_profile(self, *args):
        self.events.append("run")
        self.assertEqual(args[-1], "cancel-token")
        (self.state / "capacity-profile-journal.jsonl").write_text("original journal\n")
        if self.run_failure:
            raise RuntimeError("run failed")
        return {"qualified": True, "targetRestored": True}

    def test_success_restores_exact_base_roles(self):
        result = profile.execute(self.state, Path("shared"))
        self.assertTrue(result["qualified"])
        self.assertTrue(result["cancelRoleRestored"])
        self.assertEqual(self.roles, self.base)
        self.assertEqual(self.events, ["identity-base", "read", "grant", "read", "identity-cancel", "run", "revoke", "read"])
        self.assertEqual(json.loads((self.state / "capacity-profile-result.json").read_text()), result)

    def test_expired_profile_refuses_before_identity_grant_and_journal_rotation(self):
        self.profile_check.side_effect = profile.stack.StackError("profile expired")
        with self.assertRaisesRegex(profile.stack.StackError, "profile expired"):
            profile.execute(self.state, Path("shared"))
        self.assertEqual(self.events, [])
        profile.archive_recovered_journal.assert_not_called()
        profile._execute_profile.assert_not_called()

    def test_missing_required_pool_snapshot_stops_before_any_work(self):
        self.pool.return_value = None
        with self.assertRaisesRegex(profile.stack.StackError, "pool telemetry"):
            profile.execute(self.state, Path("shared"))
        self.pool.assert_called_once_with("container")
        self.assertEqual(self.events, [])
        profile.archive_recovered_journal.assert_not_called()
        profile._execute_profile.assert_not_called()

    def test_fresh_target_creates_private_gate_before_execution(self):
        gate = self.state / "transcode-spool/fault-gates"
        gate.rmdir()
        result = profile.execute(self.state, Path("shared"))
        self.assertTrue(result["qualified"])
        self.assertEqual(gate.stat().st_mode & 0o777, 0o700)

    def test_unsafe_spool_is_rejected_before_grant(self):
        spool = self.state / "transcode-spool"
        (spool / "fault-gates").rmdir()
        spool.rmdir()
        spool.symlink_to(self.state, target_is_directory=True)
        with self.assertRaisesRegex(profile.stack.StackError, "private transcode spool"):
            profile.execute(self.state, Path("shared"))
        self.assertNotIn("grant", self.events)

    def test_missing_owner_policy_is_rejected(self):
        with patch.object(profile.stack, "_env_values", return_value={}), \
                patch.object(profile.stack, "_owner_policy_snapshot_configuration", return_value=None):
            self.assertRaisesRegex(profile.stack.StackError, "owner-provided deployment policy",
                                   profile.require_policy_snapshot, self.state)

    def test_unexpected_base_roles_refuse_before_grant(self):
        self.roles.add("media:job:cancel")
        with self.assertRaisesRegex(profile.stack.StackError, "identity differs"):
            profile.execute(self.state, Path("shared"))
        self.assertNotIn("grant", self.events)
        self.assertNotIn("revoke", self.events)

    def test_stale_deployed_policy_refuses_before_identity_or_temporary_grant(self):
        self.installed_policy.side_effect = profile.stack.StackError("stale mount")
        with self.assertRaisesRegex(profile.stack.StackError, "stale mount"):
            profile.execute(self.state, Path("shared"))
        self.assertEqual(self.events, [])
        self.assertEqual(self.roles, self.base)

    def test_unknown_grant_and_run_failure_both_revoke(self):
        for failure in ("grant_failure", "run_failure"):
            with self.subTest(failure=failure):
                self.events.clear()
                setattr(self, failure, True)
                with self.assertRaises((OSError, RuntimeError)):
                    profile.execute(self.state, Path("shared"))
                setattr(self, failure, False)
                self.assertEqual(self.roles, self.base)
                self.assertEqual(self.events[-2:], ["revoke", "read"])

    def test_changed_cancel_binding_is_never_used(self):
        self.changed_binding = True
        with self.assertRaisesRegex(profile.stack.StackError, "identity changed"):
            profile.execute(self.state, Path("shared"))
        self.assertNotIn("run", self.events)
        self.assertEqual(self.roles, self.base)
        self.assertEqual(self.events[-2:], ["revoke", "read"])

    def test_cleanup_failure_cannot_qualify_or_discard_journal(self):
        for failure in ("revoke_failure", "readback_failure"):
            with self.subTest(failure=failure):
                self.roles = set(self.base)
                self.events.clear()
                setattr(self, failure, True)
                with self.assertRaisesRegex(profile.stack.StackError, "cleanup could not be verified"):
                    profile.execute(self.state, Path("shared"))
                setattr(self, failure, False)
                report = json.loads((self.state / "capacity-profile-result.json").read_text())
                self.assertFalse(report["qualified"])
                self.assertFalse(report["cancelRoleRestored"])
                self.assertEqual((self.state / "capacity-profile-journal.jsonl").read_text(), "original journal\n")


if __name__ == "__main__":
    unittest.main()
