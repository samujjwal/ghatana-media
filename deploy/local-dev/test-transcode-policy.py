import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import transcode_policy as policy


class TranscodePolicyTest(unittest.TestCase):
    def setUp(self):
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "source": "owner",
                         "version": "original", "rules": [{"id": "existing"}]}
        self.binding = {"principal": "oidc:machine", "workspaceId": "workspace"}
        self.source = {"tenant": "media-local", "artifact": "artifact", "version": "version",
                       "sha256": "a" * 64, "principal": "oidc:machine", "workspace": "workspace",
                       "kind": "LICENSED_NONHUMAN", "consent": "NOT_APPLICABLE_HUMAN_CONSENT",
                       "operations": "transcode", "purposes": "media.deliver.transcode",
                       "pairs": "PAIR_V1:transcode=media.deliver.transcode", "regions": "local",
                       "retention": "TRANSIENT", "provenance": "verified-license:att-license-test",
                       "epoch": 0, "revoked": False, "catalogId": "catalog", "licenseOrigin": "VERIFIED_LICENSE"}
        self.catalog = {"entries": [{"id": "catalog", "preparedArtifactSha256": "a" * 64,
                                      "licenseId": "CC0-1.0", "allowedProcessingPurposes": ["media.deliver.transcode"]}]}

    def test_preserves_existing_rules_and_is_idempotent(self):
        result = policy.make_snapshot(self.original, self.source, self.binding, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        self.assertEqual(len(self.original["rules"]), 1)
        self.assertEqual(result["rules"][1]["conditions"]["policyTargetId"], "artifact")
        self.assertEqual(policy.make_snapshot(result, self.source, self.binding, self.catalog), result)

    def test_rejects_mismatched_or_revoked_sources(self):
        for field, value in (("principal", "other"), ("workspace", "other"), ("revoked", True),
                             ("pairs", "LEGACY_CARTESIAN_V1"), ("retention", "PERSISTENT"),
                             ("licenseOrigin", "HUMAN_DECLARATION"), ("sha256", "b" * 64)):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, {**self.source, field: value}, self.binding, self.catalog)

    def test_snapshot_install_rejects_stale_base_and_preserves_other_settings(self):
        with TemporaryDirectory() as directory:
            state = Path(directory)
            (state / "secrets").mkdir()
            base = {"MEDIA_POLICY_SNAPSHOT_HOST_PATH": "/old", "MEDIA_POLICY_SNAPSHOT_SHA256": "a" * 64}
            policy.stack._save_env(state, {**base, "OTHER_SETTING": "new"})
            with patch.object(policy.stack, "_owner_policy_snapshot_configuration"):
                policy.install_snapshot(state, base.copy(), self.original)
                installed = policy.stack._env_values(state)
                self.assertEqual(installed["OTHER_SETTING"], "new")
                with self.assertRaises(policy.stack.StackError):
                    policy.install_snapshot(state, base, self.original)
                self.assertEqual(policy.stack._env_values(state), installed)


if __name__ == "__main__":
    unittest.main()
