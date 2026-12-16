import unittest

import prepare_j11_project_policy as policy
import prepare_j23_clip as shared


class J11ProjectPolicyTest(unittest.TestCase):
    def setUp(self):
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "version": "original",
                         "rules": [{"id": "prior"}]}
        self.owner = {"principalId": "owner", "workspaceId": "workspace"}
        self.source = {"tenant": "media-local", "artifact": "artifact", "version": "version",
                       "sha256": policy.SHA, "principal": "owner", "workspace": "workspace",
                       "revoked": False, "kind": "LICENSED_NONHUMAN",
                       "consent": "NOT_APPLICABLE_HUMAN_CONSENT", "licenseOrigin": "VERIFIED_LICENSE",
                       "catalogId": policy.CATALOG_ID, "regions": "local", "retention": "NONE",
                       "pairs": "PAIR_V1:" + shared.OPERATION + "=" + shared.PURPOSE,
                       "provenance": "verified-license:source", "epoch": 0}
        self.project = {"project": "project", "head": "head", "timeline": "region",
                        "timelineVersion": "semantic", "track": "video", "source": "artifact",
                        "version": "version", "sha256": policy.SHA, "principal": "owner", "workspace": "workspace"}
        self.catalog = {"entries": [{"id": policy.CATALOG_ID, "preparedArtifactSha256": policy.SHA,
                                     "licenseId": "CC0-1.0", "allowedProcessingPurposes": [shared.PURPOSE]}]}

    def test_exact_bound_rules_are_idempotent(self):
        result = policy.make_snapshot(self.original, self.source, self.owner, self.project, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        self.assertEqual([r["applicableActionClasses"] for r in result["rules"][1:]],
                         [["READ"], ["WRITE_REVERSIBLE"]])
        self.assertEqual(result["rules"][1]["conditions"]["expectedHeadRevisionId"], "head")
        self.assertEqual(policy.make_snapshot(result, self.source, self.owner, self.project, self.catalog), result)

    def test_rejects_wrong_source_owner_catalog_and_revision(self):
        for field, value in (("revoked", True), ("catalogId", "other"), ("sha256", "0" * 64),
                             ("pairs", "LEGACY_CARTESIAN_V1"), ("retention", "TRANSIENT")):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, {**self.source, field: value}, self.owner, self.project, self.catalog)
        for field in ("principal", "workspace", "version", "head"):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, self.source, self.owner, {**self.project, field: ""}, self.catalog)

    def test_rendered_rules_require_exact_current_derived_source(self):
        attestation = "att-derived-license-" + "c" * 64
        provenance = "derived-license:" + attestation
        rendered = {**self.source, "artifact": "render", "version": "render-version", "sha256": "d" * 64,
                    "licenseOrigin": "DERIVED_LICENSE", "attestation": attestation,
                    "sourceOwner": provenance, "provenance": provenance}
        selected = {"artifactId": "render", "artifactVersionId": "render-version", "sha256": "d" * 64}
        project = {**self.project, "rendered": selected}
        result = policy.make_rendered_snapshot(self.original, self.source, self.owner, project, self.catalog, rendered)
        self.assertTrue(any(r.get("conditions", {}).get("policyTargetId") == "render" for r in result["rules"]))
        for field, value in (("revoked", True), ("sourceOwner", "another"), ("sha256", "e" * 64),
                             ("principal", "other"), ("pairs", "PAIR_V1:other=other"), ("licenseOrigin", "VERIFIED_LICENSE")):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_rendered_snapshot(self.original, self.source, self.owner, project, self.catalog,
                                              {**rendered, field: value})


if __name__ == "__main__":
    unittest.main()
