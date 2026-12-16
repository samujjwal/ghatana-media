import unittest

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


if __name__ == "__main__":
    unittest.main()
