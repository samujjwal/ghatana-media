import unittest

import grounded_policy as policy


class GroundedPolicyTest(unittest.TestCase):
    def setUp(self):
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "source": "owner",
                         "version": "original", "rules": [{"id": "existing"}]}
        self.owner = {"principalId": "oidc:owner", "workspaceId": "workspace"}
        self.source = {"tenant": "media-local", "artifact": "artifact", "version": "version", "sha256": "a" * 64,
                       "principal": "oidc:owner", "workspace": "workspace", "kind": "LICENSED_NONHUMAN",
                       "consent": "NOT_APPLICABLE_HUMAN_CONSENT", "operations": "vision", "purposes": "grounded-answer",
                       "pairs": "PAIR_V1:vision=grounded-answer", "regions": "local", "retention": "NONE",
                       "provenance": "verified-license:license", "epoch": 0, "revoked": False,
                       "licenseOrigin": "VERIFIED_LICENSE"}
        self.catalog = {"entries": [{"id": "media-verified-generated-j06-grounded-v1", "preparedArtifactSha256": "a" * 64,
                                      "licenseId": "CC0-1.0", "allowedProcessingPurposes": ["grounded-answer"]}]}

    def test_exact_rule_preserves_prior_policy_and_is_idempotent(self):
        result = policy.make_snapshot(self.original, self.source, self.owner, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        conditions = result["rules"][1]["conditions"]
        self.assertEqual((conditions["providerId"], conditions["providerVersion"], conditions["providerRetention"]),
                         ("ghatana.paddleocr", "0.1.0", "NONE"))
        self.assertEqual(policy.make_snapshot(result, self.source, self.owner, self.catalog), result)

    def test_rejects_changed_or_unlicensed_sources(self):
        for field, value in (("principal", "other"), ("workspace", "other"), ("revoked", True),
                             ("pairs", "LEGACY_CARTESIAN_V1"), ("retention", "TRANSIENT"),
                             ("licenseOrigin", "HUMAN_DECLARATION"), ("sha256", "b" * 64)):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, {**self.source, field: value}, self.owner, self.catalog)


if __name__ == "__main__":
    unittest.main()
