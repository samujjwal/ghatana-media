"""Add the isolated deployment's exact-job recovered-output policy rule."""
import hashlib
import json
import pathlib
import re

import stack
import transcode_policy


def make_snapshot(original, facts, job):
    job_id = job.get("jobId", "")
    if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", job_id)
            or job.get("tenantId") != "media-local" or job.get("principalId") != facts["principalId"]
            or job.get("artifactId") != facts["artifactId"] or job.get("jobType") != "TRANSCODE"
            or job.get("status") not in ("RUNNING", "OUTCOME_UNKNOWN")
            or original.get("schemaVersion") != "media.policy-snapshot.v1" or not original.get("rules")):
        raise stack.StackError("exact bound transcode job and existing policy are required")
    conditions = {"actorPrincipalId": facts["principalId"], "operation": "media.operation-slice.reconcile-job-outcome",
                  "policyTargetType": "MEDIA_JOB", "policyTargetId": job_id, "jobId": job_id,
                  "permission": "media:job:reconcile", "purpose": "recovered-output package-finalization purpose"}
    pin = hashlib.sha256(json.dumps(conditions, sort_keys=True).encode()).hexdigest()
    rule = {"id": "media-dev-transcode-reconcile-" + pin, "name": "Exact recovered transcode job",
            "priority": 100, "applicableActionClasses": ["WRITE_IRREVERSIBLE"],
            "applicableCriticalities": ["HIGH"], "tenantScopes": ["media-local"],
            "decision": "ALLOW", "conditions": conditions, "enabled": True}
    matching = [r for r in original["rules"] if r["id"] == rule["id"]]
    if matching and matching != [rule]:
        raise stack.StackError("existing reconciliation policy rule differs")
    if matching:
        return original
    return {"schemaVersion": original["schemaVersion"], "source": "media-local-deployment-policy",
            "version": "media-local-reconcile-" + hashlib.sha256(
                json.dumps([original["version"], pin]).encode()).hexdigest(), "rules": [*original["rules"], rule]}


def provision(state, facts, job):
    env = stack._env_values(state)
    config = stack._owner_policy_snapshot_configuration(env)
    if config is None or stack._load_json(state / "target.json").get("targetBindingRef") != facts["targetBindingRef"]:
        raise stack.StackError("bound deployment policy is required")
    original = json.loads(stack._read_private(pathlib.Path(config[0])))
    result = make_snapshot(original, facts, job)
    if result != original:
        transcode_policy.install_snapshot(state, env, result)
