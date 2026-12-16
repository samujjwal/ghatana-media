#!/usr/bin/env python3
"""Provision one exact DEV transcode rule into the existing Shared policy snapshot.

Run by deployment tooling after licensed registration, never by a processing
worker. The source record and license are read from the bound target. Existing
rules are preserved and the original snapshot is left untouched.
"""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re

import stack


def literal(value):
    return "'" + value.replace("'", "''") + "'"


def make_snapshot(original, source, binding, catalog):
    if (source["principal"] != binding["principal"] or source["workspace"] != binding["workspaceId"]
            or source["tenant"] != "media-local" or source["kind"] != "LICENSED_NONHUMAN"
            or source["consent"] != "NOT_APPLICABLE_HUMAN_CONSENT"
            or source["operations"] != "transcode" or source["purposes"] != "media.deliver.transcode"
            or source["pairs"] != "PAIR_V1:transcode=media.deliver.transcode"
            or source["regions"] != "local" or source["retention"] != "TRANSIENT"
            or source["revoked"] or not re.fullmatch(r"[0-9a-f]{64}", source["sha256"])
            or not source["version"] or not source["provenance"].startswith("verified-license:")):
        raise stack.StackError("the source is not an exact current local licensed transcode source")
    entries = [entry for entry in catalog["entries"] if entry["id"] == source["catalogId"]
               and entry["preparedArtifactSha256"] == source["sha256"]
               and entry["licenseId"] == "CC0-1.0"
               and "media.deliver.transcode" in entry["allowedProcessingPurposes"]]
    if len(entries) != 1 or source["licenseOrigin"] != "VERIFIED_LICENSE":
        raise stack.StackError("the source has no matching verified CC0 transcode catalog entry")
    if original.get("schemaVersion") != "media.policy-snapshot.v1" or not original.get("rules"):
        raise stack.StackError("an existing valid policy snapshot is required")
    conditions = {
        "actorPrincipalId": source["principal"], "operation": "TRANSCODE",
        "policyTargetType": "MEDIA_SOURCE_ARTIFACT", "policyTargetId": source["artifact"],
        "sourceVersion": source["version"], "sourceSha256": source["sha256"],
        "purpose": "media.deliver.transcode", "processingRegion": "local", "providerRetention": "TRANSIENT",
        "providerId": "local-ffmpeg-transcode", "providerVersion": "local-ffmpeg-transcode-v1",
        "processingBoundary": "LOCAL", "provenanceRef": source["provenance"],
        "revocationEpoch": str(source["epoch"]), "consentDisposition": "NOT_APPLICABLE_HUMAN_CONSENT",
        "workspaceId": source["workspace"], "sourceWorkspaceId": source["workspace"],
    }
    digest = hashlib.sha256(json.dumps(conditions, sort_keys=True).encode()).hexdigest()
    rule = {"id": "media-dev-transcode-" + digest, "name": "Exact licensed local transcode",
            "priority": 100, "applicableActionClasses": ["CALL_EXTERNAL"],
            "applicableCriticalities": ["HIGH"], "tenantScopes": ["media-local"],
            "decision": "ALLOW", "conditions": conditions, "enabled": True}
    rules = original["rules"]
    matching = [r for r in rules if r["id"] == rule["id"]]
    if matching and matching != [rule]:
        raise stack.StackError("existing transcode policy rule differs")
    if matching:
        return original
    return {"schemaVersion": original["schemaVersion"],
            "source": "media-local-deployment-policy",
            "version": "media-local-transcode-" + hashlib.sha256(
                json.dumps([original["version"], digest]).encode()).hexdigest(),
            "rules": [*rules, rule]}


def load_source(state, shared, artifact, version):
    if not re.fullmatch(r"[A-Za-z0-9._:-]{1,255}", artifact) or not re.fullmatch(r"[A-Za-z0-9._:-]{1,255}", version):
        raise stack.StackError("invalid exact source identity")
    target = stack._load_json(state / "target.json")
    query = f"""
      SELECT json_build_object('tenant',s.tenant_id,'artifact',s.artifact_id,'version',s.source_version,
        'sha256',s.source_sha256,'principal',s.principal_id,'workspace',s.source_workspace_id,
        'kind',s.source_kind,'consent',s.human_consent_disposition,'operations',s.allowed_operations_csv,
        'purposes',s.allowed_purposes_csv,'pairs',s.allowed_operation_purpose_pairs_csv,'regions',s.allowed_regions_csv,
        'retention',s.allowed_provider_retentions_csv,'provenance',s.provenance_ref,'epoch',s.revocation_epoch,
        'revoked',(s.revoked_at IS NOT NULL OR a.attestation_origin <> 'VERIFIED_LICENSE'
          OR a.expires_at IS NULL OR a.expires_at <= now() OR s.expires_at <= (extract(epoch FROM now())*1000)::bigint
          OR EXISTS (SELECT 1 FROM media_rights_attestation_events e WHERE e.tenant_id=a.tenant_id
                     AND e.attestation_id=a.attestation_id AND e.event_kind='REVOKED')),
        'catalogId',a.license_catalog_entry_id,'licenseOrigin',a.attestation_origin)
      FROM media_source_records s JOIN media_rights_attestations a
        ON a.tenant_id=s.tenant_id AND a.attestation_id=s.license_attestation_id
      WHERE s.tenant_id='media-local' AND s.artifact_id={literal(artifact)}
        AND s.source_version={literal(version)}
        AND a.artifact_id=s.artifact_id AND a.artifact_version_id=s.source_version
        AND a.content_sha256=s.source_sha256
    """
    raw = stack._psql(state, shared, target["mediaDatabase"], query).decode().strip()
    try:
        return json.loads(raw)
    except (TypeError, ValueError) as error:
        raise stack.StackError("the exact licensed source was not found") from error


def install_snapshot(state, env, result):
    # Policy producers all use this writer. Reject a stale base before updating
    # the deployment pointer so one producer cannot discard another's rules.
    lock_path = state / "secrets" / "media-policy-install.lock"
    fd = os.open(lock_path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        current = stack._env_values(state)
        keys = ("MEDIA_POLICY_SNAPSHOT_HOST_PATH", "MEDIA_POLICY_SNAPSHOT_SHA256")
        if any(current.get(key) != env.get(key) for key in keys):
            raise stack.StackError("deployment policy changed during preparation; rebuild from the current snapshot")
        _install_snapshot_locked(state, current, result)
        env.update(current)


def _install_snapshot_locked(state, env, result):
    content = (json.dumps(result, indent=2, sort_keys=True) + "\n").encode()
    sha = hashlib.sha256(content).hexdigest()
    path = state / "secrets" / ("media-dev-policy-" + sha + ".json")
    if path.exists():
        if stack._read_private(path) != content:
            raise stack.StackError("existing policy snapshot differs")
    else:
        stack._write_private(path, content.decode(), 0o400, exclusive=True)
    env.update(MEDIA_POLICY_SNAPSHOT_HOST_PATH=str(path), MEDIA_POLICY_SNAPSHOT_SHA256=sha)
    stack._owner_policy_snapshot_configuration(env)
    stack._save_env(state, env)


def provision(state, shared, artifact, version):
    stack._check_execution_target(state, shared, pin=True)
    env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    target = stack._load_json(state / "target.json")
    binding = stack._load_json(state / "secrets/transcode-submitter-binding.json")
    if binding.get("targetBindingRef") != target.get("targetBindingRef"):
        raise stack.StackError("transcode identity belongs to another target")
    source = load_source(state, shared, artifact, version)
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    original = stack._load_json(Path(snapshot[0]))
    result = make_snapshot(original, source, binding, catalog)
    install_snapshot(state, env, result)
    print("Exact local transcode policy provisioned. Restart Media to activate it.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("artifact")
    parser.add_argument("version")
    args = parser.parse_args()
    try:
        provision(args.state_dir.resolve(), args.shared_root.resolve(), args.artifact, args.version)
    except (stack.StackError, OSError, ValueError, KeyError) as failure:
        parser.exit(1, "Transcode policy provisioning failed: " + str(failure) + "\n")


if __name__ == "__main__":
    main()
