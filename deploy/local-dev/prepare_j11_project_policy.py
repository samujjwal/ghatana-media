#!/usr/bin/env python3
"""Install the exact local policy for the authenticated J-11 project source."""
import argparse
import json
import os
from pathlib import Path
import re

import prepare_j23_clip as project_policy
import stack
import transcode_policy as snapshots

CATALOG_ID = "media-verified-generated-j11-project-tracked-v1"
SHA = "54085bf0aa1ca7bc2c713b855e46191b781c87edecc00616dd5a67e6b7a6f532"


def make_snapshot(original, source, owner, project, catalog):
    if project.get("principal") != owner["principalId"] or project.get("workspace") != owner["workspaceId"]:
        raise stack.StackError("J-11 project belongs to another owner or workspace")
    return project_policy.make_snapshot(
        original, source, owner, project, catalog, catalog_id=CATALOG_ID, source_sha=SHA,
        license_id="CC0-1.0", rule_prefix="media-dev-j11-", label="J-11",
        version_prefix="media-local-j11-",
    )


def load_rendered_source(state, shared, artifact, version):
    """Read the exact protected derived-source record; runtime rechecks its parents."""
    if not all(re.fullmatch(r"[A-Za-z0-9._:-]{1,255}", v) for v in (artifact, version)):
        raise stack.StackError("invalid rendered source identity")
    target = stack._load_json(state / "target.json")
    query = f"""SELECT json_build_object('tenant',s.tenant_id,'artifact',s.artifact_id,'version',s.source_version,
      'sha256',s.source_sha256,'principal',s.principal_id,'workspace',s.source_workspace_id,
      'kind',s.source_kind,'consent',s.human_consent_disposition,'pairs',s.allowed_operation_purpose_pairs_csv,
      'regions',s.allowed_regions_csv,'retention',s.allowed_provider_retentions_csv,'provenance',s.provenance_ref,
      'sourceOwner',s.source_owner_id,'epoch',s.revocation_epoch,'attestation',a.attestation_id,
      'licenseOrigin',a.attestation_origin,'revoked',(s.revoked_at IS NOT NULL OR a.expires_at IS NULL
        OR a.expires_at <= now() OR s.expires_at <= (extract(epoch FROM now())*1000)::bigint
        OR EXISTS (SELECT 1 FROM media_rights_attestation_events e WHERE e.tenant_id=a.tenant_id
          AND e.attestation_id=a.attestation_id AND e.event_kind='REVOKED')))
      FROM media_source_records s JOIN media_rights_attestations a
        ON a.tenant_id=s.tenant_id AND a.attestation_id=s.license_attestation_id
      WHERE s.tenant_id='media-local' AND s.artifact_id={snapshots.literal(artifact)}
        AND s.source_version={snapshots.literal(version)} AND a.artifact_id=s.artifact_id
        AND a.artifact_version_id=s.source_version AND a.content_sha256=s.source_sha256
        AND a.attestation_origin='DERIVED_LICENSE'"""
    try:
        return json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (TypeError, ValueError) as error:
        raise stack.StackError("the protected rendered source was not found") from error


def make_rendered_snapshot(original, source, owner, project, catalog, rendered):
    # First validate the original licensed source and project binding.
    policy = make_snapshot(original, source, owner, project, catalog)
    selected = project.get("rendered", {})
    pairs = rendered["pairs"].removeprefix("PAIR_V1:").split(",")
    attestation = rendered["attestation"]
    if (rendered["tenant"] != "media-local" or rendered["principal"] != owner["principalId"]
            or rendered["workspace"] != owner["workspaceId"] or rendered["revoked"]
            or rendered["kind"] != "LICENSED_NONHUMAN" or rendered["consent"] != "NOT_APPLICABLE_HUMAN_CONSENT"
            or rendered["licenseOrigin"] != "DERIVED_LICENSE" or not re.fullmatch(r"att-derived-license-[a-f0-9]{64}", attestation)
            or rendered["sourceOwner"] != "derived-license:" + attestation
            or rendered["provenance"] != rendered["sourceOwner"] or rendered["regions"] != "local"
            or rendered["retention"] != "NONE" or "PAIR_V1:" not in rendered["pairs"]
            or project_policy.OPERATION + "=" + project_policy.PURPOSE not in pairs
            or not re.fullmatch(r"[a-f0-9]{64}", rendered["sha256"])
            or selected != {"artifactId": rendered["artifact"], "artifactVersionId": rendered["version"],
                            "sha256": rendered["sha256"]} or rendered["artifact"] == source["artifact"]):
        raise stack.StackError("the rendered source is not the current exact J-11 derivative")
    bound = {**project, "source": rendered["artifact"], "version": rendered["version"], "sha256": rendered["sha256"]}
    return project_policy.append_project_rules(policy, rendered, bound, rendered["sha256"],
                                               "media-dev-j11-", "J-11", "media-local-j11-")


def provision(state, shared, username, artifact, version, *, project_id=None, include_rendered=False, for_undo=False):
    stack._check_execution_target(state, shared, pin=True)
    env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    owner = stack._owner_workspace_request(state, username)
    source = snapshots.load_source(state, shared, artifact, version)
    # The existing authenticated client reads the actual project head and timeline.
    client_env = {**os.environ, "MEDIA_J11_OWNER_USERNAME": username,
                  "MEDIA_J11_SOURCE_ID": artifact, "MEDIA_J11_SOURCE_VERSION": version}
    if project_id:
        client_env["MEDIA_J11_PROJECT_ID"] = project_id
    if include_rendered and not project_id:
        raise stack.StackError("the existing J-11 project is required for rendered policy")
    if for_undo:
        if not project_id or include_rendered:
            raise stack.StackError("undo policy requires the existing project and original source only")
        run = stack._load_json(state / "j11-project-run.json")
        if run["project"]["project"] != project_id:
            raise stack.StackError("undo project differs from the recorded J-11 project")
        client_env["MEDIA_J11_APPLIED_REVISION"] = run["apply"]["revisionId"]
        client_env["MEDIA_J11_ATTACHED_REVISION"] = run["attach"]["revisionId"]
    stack._installed_owner_environment(state, client_env, "J11", prepare=True)
    command = ["node", "apps/media-experience-explorer/test/prepare-j11-project.mjs"]
    if project_id:
        command.append("--inspect")
    if include_rendered:
        command.append("--inspect-rendered")
    if for_undo:
        command.append("--inspect-undo")
    result = stack._run(command,
                        cwd=stack.MEDIA_ROOT, env=client_env, timeout=120)
    project = json.loads(result.stdout)
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    original = stack._load_json(Path(snapshot[0]))
    if include_rendered:
        selected = project["rendered"]
        rendered = load_rendered_source(state, shared, selected["artifactId"], selected["artifactVersionId"])
        policy = make_rendered_snapshot(original, source, owner, project, catalog, rendered)
    else:
        policy = make_snapshot(original, source, owner, project, catalog)
    snapshots.install_snapshot(state, env, policy)
    print("Exact J-11 project source policy installed. Restart Media to activate it.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--project-id", help="read the current head of this existing J-11 project")
    parser.add_argument("--include-rendered", action="store_true", help="also bind the verified edited video")
    parser.add_argument("--for-undo", action="store_true", help="bind the exact previous revision restored by undo")
    parser.add_argument("artifact")
    parser.add_argument("version")
    args = parser.parse_args()
    try:
        provision(args.state_dir.resolve(), args.shared_root.resolve(), args.owner_username, args.artifact, args.version,
                  project_id=args.project_id, include_rendered=args.include_rendered, for_undo=args.for_undo)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-11 project policy provisioning failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
