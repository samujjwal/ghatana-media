#!/usr/bin/env python3
"""Prepare exact DEV policy for the machine-authored J18 alternative."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import time

import stack
import transcode_policy as snapshots
import j26_speech

ATTACH_OP = "media.operation-slice.attach-source-asset"
ATTACH = "media.project.source-asset.attach"
RENDER_OP = "media.operation.action.submit-render"
RECORDING = "media.recording.render"
SOURCE_IDS = {
    "videoA": "media.verified-license.j18.video-a.v1",
    "videoB": "media.verified-license.j18.video-b.v1",
    "music": "media.verified-license.j18.music-jingle.v1",
    "caption": "media.verified-license.j18.descriptive-vtt.v1",
    "overlay": "media-verified-generated-j18-credit-v1",
    "narration": "media-verified-generated-j18-narration-v1",
}


def make_snapshot(original, sources, owner, project, catalog, provider_version=None):
    if original.get("schemaVersion") != "media.policy-snapshot.v1" or not original.get("rules"):
        raise stack.StackError("an existing deployment policy snapshot is required")
    if set(sources) != set(SOURCE_IDS) or set(project.get("sources", {})) != set(SOURCE_IDS):
        raise stack.StackError("the exact six J-18 creative sources are required")
    if (project.get("creativeScenario") != "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE"
            or project.get("ownerAuthored") is not False or project.get("satisfiesPxd299OwnerOverlay") is not False):
        raise stack.StackError("the J-18 creative binding must retain machine authorship and DEV-only scope")
    for key in ("project", "head", "timeline", "timelineVersion"):
        if not isinstance(project.get(key), str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", project[key]):
            raise stack.StackError("invalid dedicated J-18 project binding")
    if project["timeline"] != "timeline-main" or type(project.get("attached")) is not bool:
        raise stack.StackError("invalid J-18 timeline state")
    rules = list(original["rules"])
    added = []
    for role, source in sources.items():
        entry_id = SOURCE_IDS[role]
        entries = [e for e in catalog["entries"] if e["id"] == entry_id]
        ref = project["sources"][role]
        pairs = source["pairs"].removeprefix("PAIR_V1:").split(",")
        required_pairs = [ATTACH_OP + "=" + ATTACH, RENDER_OP + "=" + RECORDING]
        if (len(entries) != 1 or entries[0].get("scope") != "PROCESSING"
                or entries[0].get("requiresHumanConsent") is True
                or not {ATTACH, RECORDING}.issubset(entries[0]["allowedProcessingPurposes"])
                or entries[0]["preparedArtifactSha256"] != source["sha256"]
                or source["tenant"] != "media-local" or source["principal"] != owner["principalId"]
                or source["workspace"] != owner["workspaceId"] or source["revoked"]
                or source["kind"] != "LICENSED_NONHUMAN"
                or source["consent"] != "NOT_APPLICABLE_HUMAN_CONSENT"
                or source["licenseOrigin"] != "VERIFIED_LICENSE" or source["catalogId"] != entry_id
                or source["regions"] != "local" or source["retention"] != "NONE"
                or not source["pairs"].startswith("PAIR_V1:") or not all(p in pairs for p in required_pairs)
                or not source["provenance"].startswith("verified-license:")
                or ref != {"artifactId": source["artifact"], "versionId": source["version"], "sha256": source["sha256"]}):
            raise stack.StackError("J-18 source does not match its current licensed binding: " + role)
        common = {
            "actorPrincipalId": source["principal"], "sourceVersion": source["version"],
            "sourceSha256": source["sha256"], "processingRegion": "local", "providerRetention": "NONE",
            "processingBoundary": "LOCAL", "provenanceRef": source["provenance"],
            "workspaceId": source["workspace"], "sourceWorkspaceId": source["workspace"],
            "consentDisposition": source["consent"], "revocationEpoch": str(source["epoch"]),
        }
        if project["attached"]:
            if not isinstance(provider_version, str) or not provider_version.startswith("ffmpeg version ") or len(provider_version) > 120:
                raise stack.StackError("a measured local FFmpeg provider version is required")
            targets = [("MEDIA_SOURCE_ARTIFACT", source["artifact"], "CALL_EXTERNAL")]
            operation = {"operation": RENDER_OP, "purpose": RECORDING,
                         "providerId": "ffmpeg/filter_complex+libx264+aac", "providerVersion": provider_version}
        else:
            common.update({"effectMode": "LOCAL_METADATA_REFERENCE", "projectWorkspaceId": source["workspace"],
                           "projectId": project["project"], "expectedHeadRevisionId": project["head"],
                           "projectRevisionId": project["head"], "timelineId": project["timeline"],
                           "timelineSemanticVersionId": project["timelineVersion"]})
            targets = [("MEDIA_SOURCE_ARTIFACT", source["artifact"], "READ"),
                       ("MEDIA_PROJECT", project["project"], "WRITE_REVERSIBLE")]
            operation = {"operation": ATTACH_OP, "purpose": ATTACH}
        for target_type, target_id, action in targets:
            conditions = {**common, **operation, "policyTargetType": target_type, "policyTargetId": target_id}
            digest = hashlib.sha256(json.dumps(conditions, sort_keys=True).encode()).hexdigest()
            rule = {"id": "media-dev-j18-creative-" + digest, "name": "Exact licensed J-18 creative alternative",
                    "priority": 100, "applicableActionClasses": [action], "applicableCriticalities": ["HIGH"],
                    "tenantScopes": ["media-local"], "decision": "ALLOW", "conditions": conditions, "enabled": True}
            previous = [r for r in rules if r["id"] == rule["id"]]
            if previous and previous != [rule]:
                raise stack.StackError("existing J-18 creative rule differs")
            if not previous:
                rules.append(rule)
                added.append(rule["id"])
    if not added:
        return original
    return {"schemaVersion": original["schemaVersion"], "source": "media-local-deployment-policy",
            "version": "media-local-j18-creative-" + hashlib.sha256(
                json.dumps([original["version"], added]).encode()).hexdigest(), "rules": rules}


def recorder_version(state, shared):
    media = stack._verify_installed_dispatch(state, shared)["media"]
    result = stack._run(["docker", "exec", media, "/usr/bin/ffmpeg", "-version"], timeout=20)
    lines = result.stdout.decode().splitlines()
    if not lines or not lines[0].startswith("ffmpeg version "):
        raise stack.StackError("the installed local FFmpeg version is unavailable")
    return lines[0][:120]


def prepare(state, shared, username, *, attach=False, refresh=False, restart=False):
    stack._check_execution_target(state, shared, pin=True)
    env = os.environ.copy()
    env["MEDIA_J18_OWNER_USERNAME"] = username
    stack._installed_owner_environment(state, env, "J18", prepare=True)
    owner = stack._owner_workspace_request(state, username)
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    path = state / "j18-generated-creative-binding.json"
    previous = stack._load_json(path) if path.exists() else None
    if (attach or refresh) and previous is None:
        raise stack.StackError("prepare the dedicated J-18 creative project first")
    mode = "--attach" if attach else "--inspect-current" if refresh else "--prepare"
    result = stack._run(["node", "apps/media-experience-explorer/test/prepare-j18-creative-sources.mjs", mode],
                        cwd=stack.MEDIA_ROOT, env=env, timeout=240)
    project = json.loads(result.stdout)
    if previous and any(project.get(key) != previous.get(key) for key in ("project", "timeline", "sources")):
        raise stack.StackError("existing J-18 creative binding differs")
    sources = {role: snapshots.load_source(state, shared, ref["artifactId"], ref["versionId"])
               for role, ref in project["sources"].items()}
    private_env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(private_env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    policy = make_snapshot(stack._load_json(Path(snapshot[0])), sources, owner, project, catalog,
                           recorder_version(state, shared) if project["attached"] else None)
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
    else:
        phase = "render" if project["attached"] else "attach"
        print("Exact J-18 creative " + phase + " policy prepared. Activate it before the next step.")


def prior_no_effect(state, shared):
    """Read the exact previous job before allowing a distinct replacement request."""
    old = stack._load_json(state / "j18-creative-render.json")
    if (old.get("admission", {}).get("outcome") != "OUTCOME_UNKNOWN"
            or len(old.get("priorRefusals", [])) != 1
            or old.get("submissionIntent", {}).get("effectDigest") != old["preparation"]["effectDigest"]):
        raise stack.StackError("the prior J-18 request is not an exact unresolved submission")
    target = stack._load_json(state / "target.json")
    q = """SELECT json_build_object('jobId',j.job_id,'status',j.status,'failure',j.failure_code,
        'workspace',j.workspace_id,'snapshot',j.render_submission_snapshot::jsonb,
        'attempts',(SELECT count(*) FROM media_processing_attempts a
          WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),
        'delegations',(SELECT count(*) FROM media_job_workload_delegation_refs d
          WHERE d.tenant_id=j.tenant_id AND d.job_id=j.job_id))
        FROM media_processing_jobs j WHERE j.tenant_id='media-local' AND j.principal_id=""" + snapshots.literal(old["principalId"]) + (
        " AND j.request_id=" + snapshots.literal(old["requestId"]))
    raw = stack._psql(state, shared, target["mediaDatabase"], q).decode().strip()
    if not raw:
        raise stack.StackError("the prior J-18 job cannot be reconciled")
    row = json.loads(raw)
    snapshot = row.get("snapshot") or {}
    if (row.get("status") != "FAILED" or row.get("failure") != "WORKLOAD_DELEGATION_DENIED"
            or row.get("workspace") != old["workspaceId"] or row.get("attempts") != 0
            or row.get("delegations") != 0 or snapshot.get("requestId") != old["requestId"]
            or snapshot.get("sourceSnapshot", {}).get("snapshotDigest") != old["preparation"]["sourceSnapshot"]["snapshotDigest"]
            or json.loads(snapshot.get("sourceSnapshot", {}).get("projectRevisionRef", "{}")).get("identity") != old["preparation"]["projectRevisionRef"]):
        raise stack.StackError("the prior J-18 job has no verified no-effect outcome")
    return {"requestId": old["requestId"], "effectDigest": old["preparation"]["effectDigest"],
            "jobId": row["jobId"], "sourceDigest": old["preparation"]["sourceSnapshot"]["snapshotDigest"]}


def prior_space_failure(state, shared):
    """Reconcile the exact failed generated job before creating a distinct request."""
    old = stack._load_json(state / "j18-generated-creative-render.json")
    admission = old.get("admission", {})
    if (admission.get("outcome") != "REQUEST_ACKNOWLEDGED"
            or old.get("submissionIntent", {}).get("effectDigest") != old["preparation"]["effectDigest"]):
        raise stack.StackError("the prior generated J-18 request is not an acknowledged exact submission")
    target = stack._load_json(state / "target.json")
    query = ("SELECT json_build_object('jobId',job_id,'status',status,'failure',failure_code,"
             "'workspace',workspace_id,'result',result_json::jsonb,'snapshot',render_submission_snapshot::jsonb) "
             "FROM media_processing_jobs WHERE tenant_id='media-local' AND principal_id="
             + snapshots.literal(old["principalId"]) + " AND request_id=" + snapshots.literal(old["requestId"])
             + " AND job_id=" + snapshots.literal(admission["logicalJobId"]))
    raw = stack._psql(state, shared, target["mediaDatabase"], query).decode().strip()
    if not raw:
        raise stack.StackError("the prior generated J-18 job cannot be reconciled")
    row = json.loads(raw)
    snapshot = row.get("snapshot") or {}
    source_digest = old["preparation"]["sourceSnapshot"]["snapshotDigest"]
    if (row.get("status") != "FAILED" or row.get("failure") != "RENDER_SPACE_BUDGET"
            or row.get("workspace") != old["workspaceId"] or row.get("result") not in (None, {})
            or snapshot.get("requestId") != old["requestId"]
            or snapshot.get("sourceSnapshot", {}).get("snapshotDigest") != source_digest):
        raise stack.StackError("the prior generated J-18 job lacks the exact pre-staging space failure")
    return {"requestId": old["requestId"], "effectDigest": old["preparation"]["effectDigest"],
            "jobId": row["jobId"], "sourceDigest": source_digest}


def scoped_render(state, shared, username, env, command, verification_directory=None):
    """Keep the original membership revision active until all requested checks finish."""
    with j26_speech.temporary_scope(state, username, j26_speech.RENDER_SCOPE):
        result = stack._run(command, cwd=stack.MEDIA_ROOT, env=env, timeout=180)
        admission = json.loads(result.stdout)
        if admission.get("outcome") != "REQUEST_ACKNOWLEDGED":
            raise stack.StackError("J-18 submission was not acknowledged; inspect the saved exact refusal")
        deadline = time.monotonic() + 600
        while time.monotonic() < deadline:
            result = stack._run(command[:2] + ["inspect"], cwd=stack.MEDIA_ROOT, env=env, timeout=180)
            observation = json.loads(result.stdout)
            if observation.get("effectFinality") == "PUBLISHED":
                if verification_directory is not None:
                    # A replacement membership revision cannot authorize this job.
                    # Restart and read the exact bytes before restoring the original grant.
                    stack.recreate_media_target(state, shared)
                    result = stack._run(command[:2] + ["inspect"], cwd=stack.MEDIA_ROOT, env=env, timeout=180)
                    observation = json.loads(result.stdout)
                    if observation.get("effectFinality") != "PUBLISHED":
                        raise stack.StackError("J-18 publication could not be re-established after restart")
                    result = stack._run(command[:2] + ["download", str(verification_directory)],
                                        cwd=stack.MEDIA_ROOT, env=env, timeout=180)
                    verified = json.loads(result.stdout)
                    if verified.get("outcome") != "DOWNLOADED_AND_DECODED":
                        raise stack.StackError("J-18 exact published bytes were not independently verified")
                    print(json.dumps(verified, sort_keys=True))
                else:
                    print(json.dumps(observation, sort_keys=True))
                return
            if observation.get("effectFinality") == "OUTCOME_UNKNOWN":
                raise stack.StackError("J-18 render outcome is unknown; retain the exact job for reconciliation")
            if observation.get("effectFinality") in ("FAILED", "CANCELLED", "NOT_ADMITTED",
                    "CONTINUATION_FINALITY_UNVERIFIED", "CANCELLATION_EFFECTS_UNFENCED"):
                raise stack.StackError("J-18 render reached a nonpublished terminal outcome")
            time.sleep(5)
        raise stack.StackError("J-18 publication remains unconfirmed; reconcile the saved request before retrying")


def render(state, shared, username, mode, argument=None, generation=1, verification_directory=None):
    stack._check_execution_target(state, shared, pin=True)
    env = os.environ.copy()
    env["MEDIA_J18_OWNER_USERNAME"] = username
    stack._installed_owner_environment(state, env, "J18", prepare=True)
    env["MEDIA_J18_RENDER_GENERATION"] = str(generation)
    if generation == 2:
        env["MEDIA_J18_PRIOR_NO_EFFECT"] = json.dumps(prior_no_effect(state, shared), sort_keys=True)
    if generation == 4:
        env["MEDIA_J18_PRIOR_SPACE_FAILURE"] = json.dumps(prior_space_failure(state, shared), sort_keys=True)
    binding = "j18-generated-creative-binding.json" if generation in (3, 4) else "j18-creative-binding.json"
    if not (state / binding).is_file():
        raise stack.StackError("prepare and attach the dedicated J-18 creative project first")
    if mode in ("submit", "retry", "submit-verify") and not re.fullmatch(r"sha256:[0-9a-f]{64}", argument or ""):
        raise stack.StackError("an explicit exact prepared effect digest is required")
    if mode == "submit-verify":
        if generation not in (2, 3, 4) or verification_directory is None:
            raise stack.StackError("a supported generation and new verification directory are required")
        verification_directory = Path(verification_directory)
        if (verification_directory.parent.resolve() != state.resolve() or verification_directory.exists()
                or verification_directory.is_symlink()):
            raise stack.StackError("verification requires a new directory directly inside the private target")
        filename = {2: "j18-creative-render-r2.json", 3: "j18-generated-creative-render.json",
                    4: "j18-generated-creative-render-r2.json"}[generation]
        saved = stack._load_json(state / filename)
        if (saved.get("preparation", {}).get("effectDigest") != argument
                or saved.get("submissionIntent") or saved.get("admission")):
            raise stack.StackError("verification requires an exact prepared request that has never been submitted")
        env["MEDIA_J18_REQUIRE_FRESH_SUBMISSION"] = "1"
    elif verification_directory is not None:
        raise stack.StackError("verification directory requires submit-verify")
    command = ["node", "apps/media-experience-explorer/test/run-j18-creative-render.mjs",
               "submit" if mode == "submit-verify" else mode]
    if argument is not None:
        command.append(argument)
    if mode not in ("retry", "submit-verify") and not (mode == "submit" and generation in (2, 3, 4)):
        result = stack._run(command, cwd=stack.MEDIA_ROOT, env=env, timeout=180)
        print(result.stdout.decode().strip())
        return
    scoped_render(state, shared, username, env, command, verification_directory)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--render-generation", type=int, choices=(1, 2, 3, 4), default=3)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--attach", action="store_true", help="attach using the active exact policy")
    modes.add_argument("--refresh", action="store_true", help="inspect the current exact project head")
    modes.add_argument("--render-prepare", action="store_true", help="prepare the exact canonical render")
    modes.add_argument("--render-submit", metavar="EFFECT_DIGEST", help="submit only the explicitly confirmed effect")
    modes.add_argument("--render-submit-verify", metavar="EFFECT_DIGEST",
                       help="submit a fresh exact effect, restart, and verify its bytes under the original grant")
    modes.add_argument("--render-retry-denied", metavar="EFFECT_DIGEST", help="retry one definite workspace-scope refusal")
    modes.add_argument("--render-inspect", action="store_true", help="read canonical render finality")
    modes.add_argument("--render-download", metavar="NEW_DIRECTORY", type=Path, help="download published MP4 and VTT")
    parser.add_argument("--verify-directory", type=Path, help="new private target child directory for submit verification")
    parser.add_argument("--restart", action="store_true", help="activate the prepared policy on the isolated Media target")
    args = parser.parse_args()
    try:
        state, shared = args.state_dir.resolve(), args.shared_root.resolve()
        render_mode = ("prepare" if args.render_prepare else "submit-verify" if args.render_submit_verify is not None
                       else "submit" if args.render_submit is not None
                       else "retry" if args.render_retry_denied is not None
                       else "inspect" if args.render_inspect else "download" if args.render_download else None)
        if render_mode:
            if args.restart:
                raise stack.StackError("activate policy separately before rendering")
            argument = (args.render_submit_verify if render_mode == "submit-verify" else args.render_submit if render_mode == "submit" else args.render_retry_denied if render_mode == "retry" else str(args.render_download.resolve())
                        if render_mode == "download" else None)
            render(state, shared, args.owner_username, render_mode, argument, args.render_generation, args.verify_directory)
        else:
            if args.verify_directory is not None:
                raise stack.StackError("verification directory requires submit-verify")
            prepare(state, shared, args.owner_username,
                    attach=args.attach, refresh=args.refresh, restart=args.restart)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-18 creative preparation failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
