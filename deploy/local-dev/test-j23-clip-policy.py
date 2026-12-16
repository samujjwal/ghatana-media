import unittest

import prepare_j23_clip as policy


class ClipPolicyTest(unittest.TestCase):
    def setUp(self):
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "version": "original", "rules": [{"id": "prior"}]}
        self.owner = {"principalId": "owner", "workspaceId": "workspace"}
        self.source = {"tenant": "media-local", "artifact": "artifact", "version": "version", "sha256": policy.SHA,
                       "principal": "owner", "workspace": "workspace", "revoked": False, "kind": "LICENSED_NONHUMAN",
                       "consent": "NOT_APPLICABLE_HUMAN_CONSENT", "licenseOrigin": "VERIFIED_LICENSE",
                       "catalogId": "media.verified-license.j18.video-a.v1", "regions": "local", "retention": "NONE",
                       "pairs": "PAIR_V1:" + policy.OPERATION + "=" + policy.PURPOSE,
                       "provenance": "verified-license:source", "epoch": 0}
        self.project = {"project": "project", "head": "head", "timeline": "offline", "timelineVersion": "semantic",
                        "track": "video", "source": "artifact", "version": "version", "sha256": policy.SHA}
        self.catalog = {"entries": [{"id": self.source["catalogId"], "preparedArtifactSha256": policy.SHA,
                                      "licenseId": "CC-BY-3.0", "allowedProcessingPurposes": [policy.PURPOSE]}]}

    def test_exact_source_read_and_project_write_preserve_existing_policy(self):
        result = policy.make_snapshot(self.original, self.source, self.owner, self.project, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        self.assertEqual([r["applicableActionClasses"] for r in result["rules"][1:]], [["READ"], ["WRITE_REVERSIBLE"]])
        self.assertEqual(result["rules"][1]["conditions"]["expectedHeadRevisionId"], "head")
        self.assertEqual(policy.make_snapshot(result, self.source, self.owner, self.project, self.catalog), result)

    def test_rejects_mismatched_source_and_scope(self):
        for field, value in (("revoked", True), ("principal", "other"), ("pairs", "LEGACY_CARTESIAN_V1"),
                             ("retention", "TRANSIENT"), ("sha256", "0" * 64)):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, {**self.source, field: value}, self.owner, self.project, self.catalog)
        with self.assertRaises(policy.stack.StackError):
            policy.make_snapshot(self.original, self.source, self.owner, {**self.project, "version": "other"}, self.catalog)

    def test_restore_binds_prior_revision_and_current_head_separately(self):
        project = {**self.project, "revision": "prior", "head": "applied", "timelineVersion": "prior-semantic"}
        result = policy.make_snapshot(self.original, self.source, self.owner, project, self.catalog)
        for rule in result["rules"][1:]:
            self.assertEqual(rule["conditions"]["expectedHeadRevisionId"], "applied")
            self.assertEqual(rule["conditions"]["projectRevisionId"], "prior")
            self.assertEqual(rule["conditions"]["timelineSemanticVersionId"], "prior-semantic")
        with self.assertRaises(policy.stack.StackError):
            policy.make_snapshot(self.original, self.source, self.owner, {**project, "revision": ""}, self.catalog)


if __name__ == "__main__":
    unittest.main()
