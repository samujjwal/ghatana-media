import unittest

import prepare_j18_creative as policy


class CreativePolicyTest(unittest.TestCase):
    def setUp(self):
        self.original = {"schemaVersion": "media.policy-snapshot.v1", "version": "original", "rules": [{"id": "prior"}]}
        self.owner = {"principalId": "owner", "workspaceId": "workspace"}
        self.project = {"project": "project", "head": "head", "timeline": "timeline-main",
                        "timelineVersion": "semantic", "attached": False, "sources": {},
                        "creativeScenario": "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE", "ownerAuthored": False,
                        "satisfiesPxd299OwnerOverlay": False}
        self.sources, entries = {}, []
        for index, (role, entry_id) in enumerate(policy.SOURCE_IDS.items()):
            digest = f"{index + 1:064x}"
            artifact, version = "artifact-" + role, "version-" + role
            self.sources[role] = {"tenant": "media-local", "artifact": artifact, "version": version,
                "sha256": digest, "principal": "owner", "workspace": "workspace", "revoked": False,
                "kind": "LICENSED_NONHUMAN", "consent": "NOT_APPLICABLE_HUMAN_CONSENT",
                "licenseOrigin": "VERIFIED_LICENSE", "catalogId": entry_id, "regions": "local",
                "retention": "NONE", "pairs": "PAIR_V1:" + policy.ATTACH_OP + "=" + policy.ATTACH
                    + "," + policy.RENDER_OP + "=" + policy.RECORDING,
                "provenance": "verified-license:att-" + role, "epoch": 0}
            self.project["sources"][role] = {"artifactId": artifact, "versionId": version, "sha256": digest}
            entries.append({"id": entry_id, "scope": "PROCESSING", "preparedArtifactSha256": digest,
                            "allowedProcessingPurposes": [policy.ATTACH, policy.RECORDING]})
        self.catalog = {"entries": entries}

    def test_attach_is_exact_and_preserves_prior_rules(self):
        result = policy.make_snapshot(self.original, self.sources, self.owner, self.project, self.catalog)
        self.assertEqual(result["rules"][0], self.original["rules"][0])
        self.assertEqual(len(result["rules"]), 13)
        self.assertEqual({r["applicableActionClasses"][0] for r in result["rules"][1:]}, {"READ", "WRITE_REVERSIBLE"})
        self.assertEqual(result["rules"][1]["conditions"]["expectedHeadRevisionId"], "head")
        self.assertEqual(policy.make_snapshot(result, self.sources, self.owner, self.project, self.catalog), result)

    def test_render_uses_measured_provider_and_never_grants_external_destinations(self):
        self.project["attached"] = True
        with self.assertRaises(policy.stack.StackError):
            policy.make_snapshot(self.original, self.sources, self.owner, self.project, self.catalog)
        result = policy.make_snapshot(self.original, self.sources, self.owner, self.project, self.catalog, "ffmpeg version 8.1.4")
        self.assertEqual(len(result["rules"]), 7)
        for rule in result["rules"][1:]:
            self.assertEqual(rule["applicableActionClasses"], ["CALL_EXTERNAL"])
            self.assertEqual(rule["conditions"]["providerVersion"], "ffmpeg version 8.1.4")
            self.assertEqual(rule["conditions"]["providerRetention"], "NONE")
            self.assertEqual(rule["conditions"]["purpose"], policy.RECORDING)

    def test_rejects_revocation_identity_and_catalog_mismatches(self):
        for field, value in (("revoked", True), ("principal", "other"), ("workspace", "other"),
                             ("pairs", "LEGACY_CARTESIAN_V1"), ("retention", "TRANSIENT"),
                             ("sha256", "0" * 64), ("catalogId", "other")):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                sources = {**self.sources, "videoA": {**self.sources["videoA"], field: value}}
                policy.make_snapshot(self.original, sources, self.owner, self.project, self.catalog)

    def test_generated_alternative_cannot_claim_owner_authorship_or_pxd299(self):
        for field, value in (("creativeScenario", "OWNER_AUTHORED"), ("ownerAuthored", True),
                             ("satisfiesPxd299OwnerOverlay", True)):
            with self.subTest(field=field), self.assertRaises(policy.stack.StackError):
                policy.make_snapshot(self.original, self.sources, self.owner,
                                     {**self.project, field: value}, self.catalog)


if __name__ == "__main__":
    unittest.main()
