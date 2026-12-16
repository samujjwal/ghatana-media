#!/usr/bin/env python3
"""Install exact J10 project-reference decisions from current protected source records."""
import argparse
import json
from pathlib import Path
import re

import prepare_j11_project_policy as derived
import prepare_j23_clip as project_policy
import stack
import transcode_policy as snapshots
import verify_j10

CATALOG_ID = "blender-big-buck-bunny-j10-reference-frame-02401"
SHA = "54a41726fe34a405d95502505d0fa225f1024bb2671a7996bfc0d197c355a760"


def validate_source(source, owner, expected, digest, *, original, catalog, parent):
    if (source.get("tenant") != "media-local" or source.get("principal") != owner["principalId"]
            or source.get("workspace") != owner["workspaceId"] or source.get("artifact") != expected["artifactId"]
            or source.get("version") != expected["artifactVersionId"] or source.get("sha256") != digest
            or source.get("revoked") is not False or source.get("kind") != "LICENSED_NONHUMAN"
            or source.get("consent") != "NOT_APPLICABLE_HUMAN_CONSENT" or source.get("regions") != "local"
            or source.get("retention") != "NONE" or not re.fullmatch(r"[0-9a-f]{64}", digest)
            or "PAIR_V1:" not in source.get("pairs", "")
            or project_policy.OPERATION + "=" + project_policy.PURPOSE
            not in source["pairs"].removeprefix("PAIR_V1:").split(",")):
        raise stack.StackError("J-10 exact source does not currently permit project attachment")
    if original:
        entries = [e for e in catalog["entries"] if e["id"] == CATALOG_ID
                   and e["preparedArtifactSha256"] == digest == SHA and e["licenseId"] == "CC-BY-3.0"
                   and project_policy.PURPOSE in e["allowedProcessingPurposes"]]
        if (len(entries) != 1 or source.get("licenseOrigin") != "VERIFIED_LICENSE"
                or source.get("catalogId") != CATALOG_ID
                or not source.get("provenance", "").startswith("verified-license:")):
            raise stack.StackError("J-10 original is not the exact licensed project source")
    else:
        attestation = source.get("attestation", "")
        if (source.get("licenseOrigin") != "DERIVED_LICENSE"
                or not re.fullmatch(r"att-derived-license-[a-f0-9]{64}", attestation)
                or source.get("sourceOwner") != "derived-license:" + attestation
                or source.get("provenance") != source["sourceOwner"]
                or not isinstance(parent, dict) or parent.get("transform") != "reference-scene.run"
                or parent.get("outputSha256") != digest or len(parent.get("parents", [])) != 1
                or parent["parents"][0].get("artifactId") != parent["sourceId"]
                or parent["parents"][0].get("artifactVersion") != parent["sourceVersion"]
                or parent["parents"][0].get("contentSha256") != SHA):
            raise stack.StackError("J-10 derived source does not match the exact licensed reference")


def make_snapshot(original, owner, facts, sources, parents, catalog):
    if facts.get("workspaceId") != owner["workspaceId"] or len(sources) != len(facts["sources"]):
        raise stack.StackError("J-10 project belongs to another workspace")
    policy = original
    for i, (source, exact, digest) in enumerate(zip(sources, facts["sources"], facts["sourceDigests"])):
        parent = parents[i]
        if parent is not None:
            parent = {**parent, "sourceId": facts["sources"][-1]["artifactId"],
                      "sourceVersion": facts["sources"][-1]["artifactVersionId"]}
        validate_source(source, owner, exact, digest, original=i == len(sources) - 1, catalog=catalog, parent=parent)
        binding = {"project": facts["projectId"], "head": facts["revisionId"], "timeline": facts["timelineId"],
                   "timelineVersion": facts["timelineSemanticVersionId"], "source": source["artifact"],
                   "version": source["version"], "sha256": digest, "track": "track-0-0"}
        policy = project_policy.append_project_rules(policy, source, binding, digest,
                                                     "media-dev-j10-", "J-10", "media-local-j10-")
    return policy


def load_parent(state, shared, source):
    attestation = source.get("attestation", "")
    if not re.fullmatch(r"att-derived-license-[a-f0-9]{64}", attestation):
        raise stack.StackError("invalid J-10 derived attestation")
    target = stack._load_json(state / "target.json")
    query = f"""SELECT json_build_object(
      'transform', a.derived_license_provenance_json->>'transformOperation',
      'outputSha256', a.derived_license_provenance_json->>'outputSha256',
      'parents', a.derived_license_provenance_json->'parents')
      FROM media_rights_attestations a WHERE a.tenant_id='media-local'
      AND a.attestation_id={snapshots.literal(attestation)} AND a.attestation_origin='DERIVED_LICENSE'"""
    try:
        return json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (ValueError, TypeError) as error:
        raise stack.StackError("J-10 derived provenance is unavailable") from error


def provision(state, shared, username, stage):
    stack._check_execution_target(state, shared, pin=True)
    owner = stack._owner_workspace_request(state, username)
    facts = verify_j10.run(state, username, project_stage=stage)
    env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    sources, parents = [], []
    for i, ref in enumerate(facts["sources"]):
        loader = snapshots.load_source if i == len(facts["sources"]) - 1 else derived.load_rendered_source
        source = loader(state, shared, ref["artifactId"], ref["artifactVersionId"])
        sources.append(source)
        parents.append(None if i == len(facts["sources"]) - 1 else load_parent(state, shared, source))
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    policy = make_snapshot(stack._load_json(Path(snapshot[0])), owner, facts, sources, parents, catalog)
    snapshots.install_snapshot(state, env, policy)
    print("Exact J-10 project policy installed. Activate it through the coordinated Media restart.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--stage", required=True, choices=("prepare-project-binding", "prepare-project-graphs"))
    args = parser.parse_args()
    try:
        provision(args.state_dir.resolve(), args.shared_root.resolve(), args.owner_username, args.stage)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-10 project policy provisioning failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
