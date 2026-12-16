#!/usr/bin/env python3
"""Provision the exact generated J-06 source for local PaddleOCR processing."""
import argparse
import hashlib
import json
from pathlib import Path

import stack
import transcode_policy as snapshots


def make_snapshot(original, source, owner, catalog):
    expected = [entry for entry in catalog["entries"]
                if entry["id"] == "media-verified-generated-j06-grounded-v1"
                and entry["preparedArtifactSha256"] == source["sha256"]
                and entry["licenseId"] == "CC0-1.0"
                and "grounded-answer" in entry["allowedProcessingPurposes"]]
    if (len(expected) != 1 or source["tenant"] != "media-local" or source["revoked"]
            or source["principal"] != owner["principalId"] or source["workspace"] != owner["workspaceId"]
            or source["kind"] != "LICENSED_NONHUMAN" or source["consent"] != "NOT_APPLICABLE_HUMAN_CONSENT"
            or source["operations"] != "vision" or source["purposes"] != "grounded-answer"
            or source["pairs"] != "PAIR_V1:vision=grounded-answer" or source["regions"] != "local"
            or source["retention"] != "NONE" or source["licenseOrigin"] != "VERIFIED_LICENSE"
            or not source["provenance"].startswith("verified-license:")):
        raise stack.StackError("the source is not the exact current licensed J-06 source")
    if original.get("schemaVersion") != "media.policy-snapshot.v1" or not original.get("rules"):
        raise stack.StackError("an existing valid policy snapshot is required")
    conditions = {"actorPrincipalId": source["principal"], "operation": "VISION",
                  "policyTargetType": "MEDIA_SOURCE_ARTIFACT", "policyTargetId": source["artifact"],
                  "sourceVersion": source["version"], "sourceSha256": source["sha256"],
                  "purpose": "grounded-answer", "processingRegion": "local", "providerRetention": "NONE",
                  "providerId": "ghatana.paddleocr", "providerVersion": "0.1.0", "processingBoundary": "LOCAL",
                  "provenanceRef": source["provenance"], "revocationEpoch": str(source["epoch"]),
                  "consentDisposition": "NOT_APPLICABLE_HUMAN_CONSENT", "workspaceId": source["workspace"],
                  "sourceWorkspaceId": source["workspace"]}
    digest = hashlib.sha256(json.dumps(conditions, sort_keys=True).encode()).hexdigest()
    rule = {"id": "media-dev-grounded-" + digest, "name": "Exact licensed local grounded OCR",
            "priority": 100, "applicableActionClasses": ["CALL_EXTERNAL"], "applicableCriticalities": ["HIGH"],
            "tenantScopes": ["media-local"], "decision": "ALLOW", "conditions": conditions, "enabled": True}
    existing = [r for r in original["rules"] if r["id"] == rule["id"]]
    if existing and existing != [rule]:
        raise stack.StackError("existing grounded policy differs")
    if existing:
        return original
    return {"schemaVersion": original["schemaVersion"], "source": "media-local-deployment-policy",
            "version": "media-local-grounded-" + hashlib.sha256(
                json.dumps([original["version"], digest]).encode()).hexdigest(), "rules": [*original["rules"], rule]}


def provision(state, shared, username, artifact, version):
    stack._check_execution_target(state, shared, pin=True)
    env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    owner = stack._owner_workspace_request(state, username)
    source = snapshots.load_source(state, shared, artifact, version)
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    result = make_snapshot(stack._load_json(Path(snapshot[0])), source, owner, catalog)
    snapshots.install_snapshot(state, env, result)
    print("Exact local grounded OCR policy provisioned. Restart Media to activate it.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("artifact")
    parser.add_argument("version")
    args = parser.parse_args()
    try:
        provision(args.state_dir.resolve(), args.shared_root.resolve(), args.owner_username, args.artifact, args.version)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "Grounded policy provisioning failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
