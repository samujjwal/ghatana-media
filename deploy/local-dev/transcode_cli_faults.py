"""Exercise the installed DEV CLI against a real gated transcode, then inspect after restart."""
import argparse
import json
import os
import pathlib
import re
import time

import transcode_target as t

stack = t.stack


def write(path, value, *, exclusive=True):
    stack._write_private(path, json.dumps(value, sort_keys=True, indent=2) + "\n", exclusive=exclusive)


def _role_mapping(state, binding):
    """Read the exact target-bound submitter's realm role mapping."""
    target = stack._load_json(state / "target.json")
    saved = stack._load_json(state / "secrets/transcode-submitter-binding.json")
    if saved != binding or binding.get("targetBindingRef") != target["targetBindingRef"]:
        raise stack.StackError("cancellation identity changed")
    admin = stack._keycloak_admin_token(stack._env_values(state))
    endpoint = f"/admin/realms/{stack.REALM}/users/{binding['subject']}/role-mappings/realm"
    status, roles = stack._api_json("GET", endpoint, admin)
    if status != 200 or not isinstance(roles, list):
        raise stack.StackError("cancellation role mapping unavailable")
    if any(not isinstance(role, dict) or not isinstance(role.get("name"), str) for role in roles):
        raise stack.StackError("cancellation role mapping is invalid")
    return admin, endpoint, roles


def source_media_roles(state, binding):
    """Read Media roles without provisioning or modifying the mapping."""
    _, _, roles = _role_mapping(state, binding)
    names = [role["name"] for role in roles if role["name"].startswith("media:")]
    if len(names) != len(set(names)):
        raise stack.StackError("cancellation role mapping is ambiguous")
    return set(names)


def cancel_role(state, binding, grant):
    """Temporarily change only the isolated submitter's DEV cancellation role."""
    admin, endpoint, roles = _role_mapping(state, binding)
    found = [r for r in roles if r.get("name") == "media:job:cancel"]
    if grant and not found:
        role = stack._ensure_local_realm_role(admin, "media:job:cancel", "Media local job cancellation")
        status, _ = stack._api_json("POST", endpoint, admin, [role])
    elif not grant and found:
        if len(found) != 1:
            raise stack.StackError("cancellation role mapping is ambiguous")
        status, _ = stack._api_json("DELETE", endpoint, admin, found)
    else:
        return
    if status not in (200, 204):
        raise stack.StackError("cancellation role update failed")


def cli(state, binding, token, arguments, *, check=False):
    binary = state / "transcode-j24-fault-package/consumer/node_modules/.bin/ghatanamedia-api-dev"
    env = {**os.environ, "GHATANA_MEDIA_BEARER_TOKEN": token, "MEDIA_OIDC_ISSUER": stack.ISSUER,
           "MEDIA_OIDC_AUDIENCE": stack.AUDIENCE}
    common = ["--endpoint", "http://127.0.0.1:18090", "--tenant", "media-local", "--principal", binding["principal"]]
    return stack._run([str(binary), *arguments, *common], env=env, timeout=120, check=check)


def prepare_package(state):
    client = stack.MEDIA_ROOT / "libs/audio-video-client"
    pin = t.digest(t.canonical({str(p.relative_to(client)): t.digest(p.read_bytes())
        for directory in (client / "dist", client / "dist-cjs") for p in sorted(directory.rglob("*")) if p.is_file()}))
    marker = state / "transcode-j24-fault-package.json"
    package = state / "transcode-j24-fault-package"
    if marker.exists():
        if stack._load_json(marker).get("packageDigest") != pin:
            raise stack.StackError("fault CLI package changed")
    else:
        if package.exists():
            raise stack.StackError("unbound fault CLI package exists")
        stack._run(["node", str(client / "scripts/test-isolated-package-consumer.mjs"), "--install-only", str(package)], timeout=180)
        write(marker, {"packageDigest": pin})


def hold(state, shared):
    stack._check_execution_target(state, shared)
    containers = stack._verify_installed_dispatch(state, shared)
    facts = stack._load_json(state / "transcode-source.json")
    binding, token = t.destination_identity(state, shared, source=True)
    if (binding["principal"] != facts["principalId"] or binding["workspaceId"] != facts["workspaceId"]
            or facts["targetBindingRef"] != stack._load_json(state / "target.json")["targetBindingRef"]):
        raise stack.StackError("fault source binding changed")
    t.media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    selection = {"schemaVersion": "media.dev.transcode-binding.v1", "tenantId": facts["tenantId"],
        "principalId": facts["principalId"], "artifactId": facts["artifactId"], "artifactVersionId": facts["artifactVersionId"],
        "profileId": facts["profileId"], "profileVersion": facts["profileVersion"], "destinationRef": facts["destinationRef"],
        "configurationDigest": facts["configurationDigest"], "maximumDurationMs": 20000,
        "resourceBudget": {"maximumInputBytes": 1048576, "maximumOutputBytes": 1048576, "maximumAttempts": 1, "maximumCostUnits": 1}}
    binding_path = state / "transcode-j24-fault-binding.json"
    plan_path = state / "transcode-j24-fault-plan.json"
    report_path = state / "transcode-j24-fault-report.json"
    intent_path = state / "transcode-j24-fault-intent.json"
    if intent_path.exists():
        raise stack.StackError("fault batch already attempted; inspect its original report")
    pin = t.digest(t.canonical(selection))
    plan = {"schemaVersion": "media.dev.batch.v1", "items": [
        {"id": "fault-" + str(i), "command": "job submit", "options": {
            "artifact": facts["artifactId"], "request-id": "transcode-j24-" + pin[7:] + "-fault-" + str(i),
            "job-type": "TRANSCODE", "await-finality-ms": 1000}} for i in (1, 2)]}
    plan_pin = t.digest(t.canonical(plan))
    prepare_package(state)
    stack._write_private(binding_path, t.canonical(selection), exclusive=True)
    stack._write_private(plan_path, t.canonical(plan), exclusive=True)
    gate = state / "transcode-spool/fault-gates"
    hold_path = gate / ("hold-before-effect-" + facts["sha256"][:16])
    reached = gate / ("reached-before-effect-" + facts["sha256"][:16])
    if hold_path.exists() or reached.exists():
        raise stack.StackError("fault gate is already in use")
    write(intent_path, {"planFingerprint": plan_pin, "bindingDigest": pin, "container": containers["media"]})
    stack._write_private(hold_path, "hold\n", exclusive=True)
    previous = os.environ.get("GHATANA_MEDIA_DEV_TRANSCODE_BINDING")
    previous_pin = os.environ.get("GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256")
    os.environ["GHATANA_MEDIA_DEV_TRANSCODE_BINDING"] = str(binding_path)
    os.environ["GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256"] = pin
    try:
        result = cli(state, binding, token, ["batch", "run", "--file", str(plan_path), "--confirm-sha256", plan_pin])
    finally:
        for key, old in (("GHATANA_MEDIA_DEV_TRANSCODE_BINDING", previous), ("GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256", previous_pin)):
            if old is None: os.environ.pop(key, None)
            else: os.environ[key] = old
    try:
        report = json.loads(result.stdout)
    except (ValueError, TypeError) as exc:
        try: code = json.loads(result.stderr).get("code", "UNCLASSIFIED")
        except (ValueError, TypeError): code = "UNCLASSIFIED"
        raise stack.StackError("fault batch outcome unknown (" + str(code) + "); reconcile original request") from exc
    write(report_path, report)
    rows = report.get("items", [])
    if (report.get("planFingerprint") != plan_pin or len(rows) != 2 or rows[0].get("status") != "OUTCOME_UNKNOWN"
            or rows[0].get("finality") != "UNKNOWN" or rows[1].get("status") != "NOT_RUN" or not reached.exists()):
        raise stack.StackError("fault batch did not produce the expected bounded unknown outcome")
    job_id = rows[0]["jobId"]
    job = t.media_call(token, "/api/v1/jobs/" + job_id, headers={"X-Request-ID": rows[0]["requestId"]})
    if (job.get("status") != "RUNNING" or job.get("principalId") != binding["principal"]
            or job.get("artifactId") != facts["artifactId"] or job.get("requestId") != rows[0]["requestId"]):
        raise stack.StackError("gated job binding differs")
    args = ["job", "cancel", "--job", job_id, "--request-id", "transcode-j24-cancel-" + pin[7:39],
            "--expected-version", str(job["version"])]
    denied = cli(state, binding, token, args)
    if denied.returncode == 0 or b"LOCAL_DEV_IDENTITY_REJECTED" not in denied.stderr:
        raise stack.StackError("cancellation without the role was not denied")
    try:
        cancel_role(state, binding, True)
        _, cancel_token = t.destination_identity(state, shared, source=True, cancel=True)
        first = cli(state, binding, cancel_token, args, check=True)
        replay = cli(state, binding, cancel_token, args, check=True)
        a, b = json.loads(first.stdout)["cancellation"], json.loads(replay.stdout)["cancellation"]
        if (a.get("outcome") != "CONFIRMED" or a["job"].get("status") != "CANCELLED"
                or b.get("outcome") != "CONFIRMED" or b.get("replayed") is not True
                or b["job"].get("jobId") != job_id):
            raise stack.StackError("cancellation did not confirm the original job")
        write(state / "transcode-j24-fault-cancel.json", {"jobId": job_id, "deniedWithoutRole": True,
              "outcome": a["outcome"], "replayed": b["replayed"], "version": b["job"]["version"]})
        hold_path.unlink()
    finally:
        cancel_role(state, binding, False)
    return job_id


def reset_undispatched(state, shared):
    """Archive a rejected local plan only when the exact requests never reached Media."""
    stack._check_execution_target(state, shared)
    intent = stack._load_json(state / "transcode-j24-fault-intent.json")
    plan = stack._load_json(state / "transcode-j24-fault-plan.json")
    facts = stack._load_json(state / "transcode-source.json")
    gate = state / "transcode-spool/fault-gates"
    reached = gate / ("reached-before-effect-" + facts["sha256"][:16])
    hold_path = gate / ("hold-before-effect-" + facts["sha256"][:16])
    if (reached.exists() or not hold_path.exists() or (state / "transcode-j24-fault-report.json").exists()
            or intent.get("planFingerprint") != t.digest(t.canonical(plan))):
        raise stack.StackError("fault plan is not proven undispatched")
    ids = [item["options"]["request-id"] for item in plan["items"]]
    if len(ids) != 2 or any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", i) for i in ids):
        raise stack.StackError("fault request identities are invalid")
    query = ("SELECT count(*) FROM media_processing_jobs WHERE tenant_id='media-local' AND request_id IN ("
             + ",".join(t.sql_text(i) for i in ids) + ");")
    if stack._psql(state, shared, t.database_name(state), query).decode().strip() != "0":
        raise stack.StackError("fault requests reached Media; reconcile instead of resetting")
    names = ("transcode-j24-fault-intent.json", "transcode-j24-fault-plan.json", "transcode-j24-fault-binding.json")
    archive = state / ("transcode-j24-rejected-" + intent["planFingerprint"][7:] + ".json")
    write(archive, {name: stack._load_json(state / name) for name in names})
    for name in names: (state / name).unlink()
    hold_path.unlink()
    return "undispatched plan archived"


def inspect_after_restart(state, shared):
    stack._check_execution_target(state, shared)
    containers = stack._verify_installed_dispatch(state, shared)
    intent = stack._load_json(state / "transcode-j24-fault-intent.json")
    cancel = stack._load_json(state / "transcode-j24-fault-cancel.json")
    if containers["media"] == intent["container"]:
        raise stack.StackError("a managed Media restart is required before inspection")
    binding, token = t.destination_identity(state, shared, source=True)
    plan_path = state / "transcode-j24-fault-plan.json"
    report_path = state / "transcode-j24-fault-report.json"
    result = cli(state, binding, token, ["batch", "inspect", "--file", str(plan_path),
        "--confirm-sha256", intent["planFingerprint"], "--report", str(report_path)])
    document = json.loads(result.stdout)
    rows = document.get("items", [])
    if (document.get("summary", {}).get("readOnly") is not True or len(rows) != 2
            or rows[0].get("jobId") != cancel["jobId"] or rows[0].get("finality") != "CANCELLED"
            or rows[1].get("status") != "NOT_RUN"):
        raise stack.StackError("post restart batch inspection differs")
    write(state / "transcode-j24-fault-inspection.json", document)
    return cancel["jobId"]


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--state", type=pathlib.Path, required=True)
    p.add_argument("--shared", type=pathlib.Path, required=True)
    p.add_argument("action", choices=("hold", "reset-undispatched", "inspect-after-restart"))
    args = p.parse_args()
    try:
        action = {"hold": hold, "reset-undispatched": reset_undispatched, "inspect-after-restart": inspect_after_restart}[args.action]
        result = action(args.state.resolve(strict=True), args.shared.resolve(strict=True))
        print("Verified J24 fault job: " + result)
    except (stack.StackError, OSError, ValueError, KeyError) as failure:
        raise SystemExit("J24 fault verification failed: " + str(failure)) from failure
