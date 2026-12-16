import unittest

import prepare_j10_project_policy as policy


class J10ProjectPolicyTest(unittest.TestCase):
    def setUp(self):
        self.owner = {"principalId": "owner", "workspaceId": "workspace"}
        self.sources = [{"artifactId": "video", "artifactVersionId": "video-v1"},
                        {"artifactId": "scene", "artifactVersionId": "scene-v1"},
                        {"artifactId": "original", "artifactVersionId": "original-v1"}]
        self.digests = ["a" * 64, "b" * 64, policy.SHA]
        self.facts = {"workspaceId": "workspace", "projectId": "project", "revisionId": "revision",
                      "timelineId": "timeline", "timelineSemanticVersionId": "timeline-v1",
                      "sources": self.sources, "sourceDigests": self.digests}
        self.records = []
        self.parents = []
        for i, (source, digest) in enumerate(zip(self.sources, self.digests)):
            attestation = "att-derived-license-" + str(i) * 64
            record = {"tenant": "media-local", "principal": "owner", "workspace": "workspace",
                      "artifact": source["artifactId"], "version": source["artifactVersionId"], "sha256": digest,
                      "revoked": False, "kind": "LICENSED_NONHUMAN", "consent": "NOT_APPLICABLE_HUMAN_CONSENT",
                      "regions": "local", "retention": "NONE", "epoch": 0,
                      "pairs": "PAIR_V1:" + policy.project_policy.OPERATION + "=" + policy.project_policy.PURPOSE}
            if i < 2:
                record.update(licenseOrigin="DERIVED_LICENSE", attestation=attestation,
                              sourceOwner="derived-license:" + attestation, provenance="derived-license:" + attestation)
                self.parents.append({"transform": "reference-scene.run", "outputSha256": digest, "parents": [
                    {"artifactId": "original", "artifactVersion": "original-v1", "contentSha256": policy.SHA}]})
            else:
                record.update(licenseOrigin="VERIFIED_LICENSE", catalogId=policy.CATALOG_ID,
                              provenance="verified-license:att-license-test")
                self.parents.append(None)
            self.records.append(record)
        self.catalog = {"entries": [{"id": policy.CATALOG_ID, "preparedArtifactSha256": policy.SHA,
                                     "licenseId": "CC-BY-3.0", "allowedProcessingPurposes": [policy.project_policy.PURPOSE]}]}
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "version": "existing", "rules": [{"id": "prior"}]}

    def test_exact_scoped_rules_preserve_previous_policy_and_are_idempotent(self):
        result = policy.make_snapshot(self.original, self.owner, self.facts, self.records, self.parents, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        self.assertEqual(len(result["rules"]), 7)
        self.assertEqual(policy.make_snapshot(result, self.owner, self.facts, self.records, self.parents, self.catalog), result)
        for rule in result["rules"][1:]:
            self.assertEqual(rule["conditions"]["projectId"], "project")
            self.assertEqual(rule["conditions"]["expectedHeadRevisionId"], "revision")

    def test_missing_scope_revocation_or_mismatched_parent_is_rejected(self):
        for field, value in (("pairs", "PAIR_V1:other=other"), ("revoked", True), ("workspace", "other"),
                             ("sha256", "c" * 64), ("licenseOrigin", "VERIFIED_LICENSE")):
            with self.subTest(field=field):
                records = [dict(r) for r in self.records]
                records[0][field] = value
                with self.assertRaises(policy.stack.StackError):
                    policy.make_snapshot(self.original, self.owner, self.facts, records, self.parents, self.catalog)
        parents = [dict(p) if p else None for p in self.parents]
        parents[0]["parents"] = [{"artifactId": "other", "artifactVersion": "original-v1", "contentSha256": policy.SHA}]
        with self.assertRaises(policy.stack.StackError):
            policy.make_snapshot(self.original, self.owner, self.facts, self.records, parents, self.catalog)


if __name__ == "__main__":
    unittest.main()
