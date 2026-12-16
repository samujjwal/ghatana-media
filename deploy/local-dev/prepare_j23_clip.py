#!/usr/bin/env python3
"""Prepare a dedicated J-23 project and its exact licensed source-reference policy."""
import argparse
import hashlib
import json
import os
from pathlib import Path

import stack
import transcode_policy as snapshots

OPERATION = "media.operation-slice.attach-source-asset"
PURPOSE = "media.project.source-asset.attach"
SHA = "fe7f01f1673d5489ebb32120f66685fff21c0725879fd4e26a8a2df2379ee4bd"


def make_snapshot(original, source, owner, project, catalog, *,
                  catalog_id="media.verified-license.j18.video-a.v1", source_sha=SHA,
                  license_id="CC-BY-3.0", rule_prefix="media-dev-j23-", label="J-23",
                  version_prefix="media-local-j23-"):
    entries = [e for e in catalog["entries"] if e["id"] == catalog_id
               and e["preparedArtifactSha256"] == source_sha and e["licenseId"] == license_id
               and PURPOSE in e["allowedProcessingPurposes"]]
    pairs = source["pairs"].removeprefix("PAIR_V1:").split(",")
    if (len(entries) != 1 or source["tenant"] != "media-local" or source["sha256"] != source_sha
            or source["principal"] != owner["principalId"] or source["workspace"] != owner["workspaceId"]
            or source["revoked"] or source["kind"] != "LICENSED_NONHUMAN"
            or source["consent"] != "NOT_APPLICABLE_HUMAN_CONSENT" or source["licenseOrigin"] != "VERIFIED_LICENSE"
            or source["catalogId"] != entries[0]["id"] or source["regions"] != "local"
            or source["retention"] != "NONE" or "PAIR_V1:" not in source["pairs"]
            or OPERATION + "=" + PURPOSE not in pairs or not source["provenance"].startswith("verified-license:")):
        raise stack.StackError("the clip is not the current licensed J-23 source")
    return append_project_rules(original, source, project, source_sha, rule_prefix, label, version_prefix)


def append_project_rules(original, source, project, source_sha, rule_prefix, label, version_prefix):
    """Append exact source and project decisions after the caller verifies source provenance."""
    if original.get("schemaVersion") != "media.policy-snapshot.v1" or not original.get("rules"):
        raise stack.StackError("an existing policy snapshot is required")
    for key in ("project", "head", "timeline", "timelineVersion", "track", "source", "version"):
        if not isinstance(project.get(key), str) or not project[key] or len(project[key]) > 128:
            raise stack.StackError("invalid dedicated project binding")
    if "revision" in project and (not isinstance(project["revision"], str) or not project["revision"]
                                  or len(project["revision"]) > 128):
        raise stack.StackError("invalid dedicated project revision")
    if (project["source"] != source["artifact"] or project["version"] != source["version"]
            or project["sha256"] != source_sha or source["sha256"] != source_sha):
        raise stack.StackError("project source binding differs from the licensed source")
    common = {"actorPrincipalId": source["principal"], "operation": OPERATION, "sourceVersion": source["version"],
              "sourceSha256": source_sha, "purpose": PURPOSE, "processingRegion": "local", "providerRetention": "NONE",
              "processingBoundary": "LOCAL", "provenanceRef": source["provenance"], "effectMode": "LOCAL_METADATA_REFERENCE",
              "workspaceId": source["workspace"], "sourceWorkspaceId": source["workspace"],
              "projectWorkspaceId": source["workspace"], "projectId": project["project"],
              "expectedHeadRevisionId": project["head"], "projectRevisionId": project.get("revision", project["head"]),
              "timelineId": project["timeline"], "timelineSemanticVersionId": project["timelineVersion"],
              "consentDisposition": source["consent"], "revocationEpoch": str(source["epoch"])}
    rules = list(original["rules"])
    added = []
    for target_type, target_id, action in (("MEDIA_SOURCE_ARTIFACT", source["artifact"], "READ"),
                                           ("MEDIA_PROJECT", project["project"], "WRITE_REVERSIBLE")):
        # A local metadata reference requires a source read and a reversible project write.
        conditions = {**common, "policyTargetType": target_type, "policyTargetId": target_id}
        digest = hashlib.sha256(json.dumps(conditions, sort_keys=True).encode()).hexdigest()
        rule = {"id": rule_prefix + digest, "name": "Exact licensed " + label + " source reference",
                "priority": 100, "applicableActionClasses": [action], "applicableCriticalities": ["HIGH"],
                "tenantScopes": ["media-local"], "decision": "ALLOW", "conditions": conditions, "enabled": True}
        previous = [r for r in rules if r["id"] == rule["id"]]
        if previous and previous != [rule]:
            raise stack.StackError("existing J-23 policy differs")
        if not previous:
            rules.append(rule)
            added.append(rule["id"])
    if not added:
        return original
    return {"schemaVersion": original["schemaVersion"], "source": "media-local-deployment-policy",
            "version": version_prefix + hashlib.sha256(json.dumps([original["version"], added]).encode()).hexdigest(),
            "rules": rules}


def prepare(state, shared, username, *, refresh=False, restart=False):
    env = os.environ.copy()
    env["MEDIA_J23_OWNER_USERNAME"] = username
    stack._installed_owner_environment(state, env, "J23")
    path = state / "j23-clip-binding.json"
    previous = stack._load_json(path) if path.exists() else None
    if refresh and previous is None:
        raise stack.StackError("prepare the dedicated J-23 clip before refreshing it")
    if refresh:
        # Historical uploads can lack a current format signature. Check the exact
        # current licensed binding before asking the authenticated client to
        # reverify it, and skip the upload when metadata is already admitted.
        owner = stack._owner_workspace_request(state, username)
        source = snapshots.load_source(state, shared, previous["source"], previous["version"])
        snapshot = stack._owner_policy_snapshot_configuration(stack._env_values(state))
        if snapshot is None:
            raise stack.StackError("an existing deployment policy snapshot is required")
        make_snapshot(stack._load_json(Path(snapshot[0])), source, owner, previous,
                      json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text()))
        stack._run(["node", "apps/media-experience-explorer/test/prepare-j23-clip-source.mjs", "--ensure-source-format"],
                   cwd=stack.MEDIA_ROOT, env=env, timeout=180)
    command = ["node", "apps/media-experience-explorer/test/prepare-j23-clip-source.mjs"]
    if refresh:
        command.append("--inspect-current")
    result = stack._run(command,
                        cwd=stack.MEDIA_ROOT, env=env, timeout=180)
    project = json.loads(result.stdout)
    if previous and any(project.get(key) != previous.get(key)
                        for key in ("project", "timeline", "track", "source", "version", "sha256")):
        raise stack.StackError("existing J-23 clip binding differs")
    owner = stack._owner_workspace_request(state, username)
    source = snapshots.load_source(state, shared, project["source"], project["version"])
    private_env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(private_env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    policy = make_snapshot(stack._load_json(Path(snapshot[0])), source, owner, project,
                           json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text()))
    if previous and not refresh and previous != project:
        raise stack.StackError("existing J-23 clip binding differs")
    snapshots.install_snapshot(state, private_env, policy)
    if previous != project:
        stack._write_private(path, json.dumps(project, sort_keys=True) + "\n", 0o400, exclusive=previous is None)
    if restart:
        media = stack._verify_installed_dispatch(state, shared)["media"]
        mounted = stack._run(["docker", "exec", media, "sha256sum", "/run/media/owner-policy-snapshot.json"],
                             timeout=20, check=False)
        actual = mounted.stdout.decode().split()
        if mounted.returncode != 0 or not actual or actual[0] != private_env["MEDIA_POLICY_SNAPSHOT_SHA256"]:
            stack.recreate_media_target(state, shared)
            # The newly installed runtime may enforce format admission that the
            # previous process did not. Check the exact source on the new host
            # before the browser attempts a project edit.
            stack._run(["node", "apps/media-experience-explorer/test/prepare-j23-clip-source.mjs", "--ensure-source-format"],
                       cwd=stack.MEDIA_ROOT, env=env, timeout=180)
    else:
        print("J-23 licensed clip and exact policy prepared. Restart Media before the clip check.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--refresh", action="store_true", help="read the current head of the same dedicated project")
    parser.add_argument("--restart", action="store_true", help="recreate the pinned isolated Media service")
    args = parser.parse_args()
    try:
        prepare(args.state_dir.resolve(), args.shared_root.resolve(), args.owner_username,
                refresh=args.refresh, restart=args.restart)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-23 clip preparation failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
