#!/usr/bin/env python3
"""Run J-03 on a bound local target using the existing Shared membership admin."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import uuid

import stack

SCOPES = ("media.operation.transcription-submission.v1", "media.operation.caption-draft-write.v1",
          "media.operation.caption-version-write.v1")
SOURCE_SHA = "635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef"


def scope_request(prior, target, request_id):
    if (prior.get("tenantId") != "media-local" or prior.get("action") != "grant"
            or not re.fullmatch(r"sha256:[0-9a-f]{64}", target.get("targetBindingRef", ""))
            or not re.fullmatch(r"0|[1-9][0-9]{0,19}", prior.get("expectedRevision", ""))
            or len(set(prior.get("scopes", []))) != len(prior.get("scopes", []))
            or str(uuid.UUID(request_id)) != request_id or request_id == prior.get("requestId")):
        raise stack.StackError("invalid current target-bound owner membership")
    return {**prior, "requestId": request_id, "expectedRevision": str(int(prior["expectedRevision"]) + 1),
            "scopes": [*prior["scopes"], *(s for s in SCOPES if s not in prior["scopes"])]}


def grant(state, shared, username):
    stack._check_execution_target(state, shared, pin=True)
    target = stack._load_json(state / "target.json")
    prior = stack._owner_workspace_request(state, username)
    path = state / ("j03-owner-scope-" + hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    saved = stack._load_json(path) if path.exists() else None
    if saved:
        request = scope_request(prior, target, saved["request"]["requestId"])
        if saved != {"targetBindingRef": target["targetBindingRef"], "priorRequestId": prior["requestId"], "request": request}:
            raise stack.StackError("saved J-03 scope update differs from the current binding")
    else:
        request = scope_request(prior, target, str(uuid.uuid4()))
        stack._write_private(path, json.dumps({"targetBindingRef": target["targetBindingRef"],
                             "priorRequestId": prior["requestId"], "request": request}, sort_keys=True) + "\n", 0o400, exclusive=True)
    # Confirm the exact previous grant before the compare-and-swap. Expiry is preserved.
    stack._apply_membership_grant(state, shared, prior, target)
    stack._apply_membership_grant(state, shared, request, target)


def run(state, username, mode):
    shared = (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
    if mode == "grant":
        grant(state, shared, username)
        print("Exact J-03 owner scopes granted and read back.")
        return
    env = os.environ.copy()
    env["MEDIA_J18_OWNER_USERNAME"] = username
    stack._installed_owner_environment(state, env, "J18", prepare=True)
    for key in ("OWNER_FILE", "PRINCIPAL", "WORKSPACE"):
        env["MEDIA_J03_" + key] = env["MEDIA_J18_" + key]
    env["MEDIA_J03_OWNER_USERNAME"] = username
    if mode == "revoke":
        secret = state / "secrets/media-product-license-registrar-client-secret"
        stack._read_private(secret, max_bytes=4096)
        env["MEDIA_J03_REGISTRAR_SECRET_FILE"] = str(secret.resolve(strict=True))
    binding_path = state / ("j03-stock-binding-" + hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    if binding_path.exists():
        binding = stack._load_json(binding_path)
        if (binding.get("targetBindingRef") != stack._load_json(state / "target.json")["targetBindingRef"]
                or binding.get("principal") != env["MEDIA_J03_PRINCIPAL"] or binding.get("sha256") != SOURCE_SHA
                or not all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", binding.get(k, ""))
                           for k in ("artifactId", "artifactVersionId"))):
            raise stack.StackError("J-03 source binding differs from the target")
        env.update(MEDIA_J03_SOURCE_ID=binding["artifactId"], MEDIA_J03_SOURCE_VERSION=binding["artifactVersionId"])
    elif mode != "prepare":
        raise stack.StackError("prepare the exact J-03 source first")
    else:
        binding = None
    if mode == "prepare" and binding:
        raise stack.StackError("J-03 source is already bound; use verify or register")
    result_path = state / ("j03-caption-result-" + hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    if mode == "denied":
        result = stack._load_json(result_path)
        if result.get("artifactId") != binding["artifactId"] or result.get("artifactVersionId") != binding["artifactVersionId"]:
            raise stack.StackError("J-03 caption result belongs to another source")
        env.update(MEDIA_J03_MACHINE_ID=result["machineCaptionId"], MEDIA_J03_MACHINE_VERSION=result["machineCaptionVersion"])
    result = stack._run(["node", "apps/media-experience-explorer/test/dev-j03-transcript-captions.mjs", "--" + mode],
                        cwd=stack.MEDIA_ROOT, env=env, timeout=600)
    data = json.loads(result.stdout)
    if mode == "prepare":
        if data.get("sha256") != SOURCE_SHA:
            raise stack.StackError("J-03 prepared source digest differs")
        stack._write_private(binding_path, json.dumps({**data, "principal": env["MEDIA_J03_PRINCIPAL"],
                             "targetBindingRef": stack._load_json(state / "target.json")["targetBindingRef"]}, sort_keys=True) + "\n",
                             0o400, exclusive=True)
    elif mode == "run":
        if (data.get("artifactId") != binding["artifactId"] or data.get("artifactVersionId") != binding["artifactVersionId"]
                or data.get("sha256") != SOURCE_SHA):
            raise stack.StackError("J-03 result differs from its exact source")
        if result_path.exists():
            if stack._load_json(result_path) != data:
                raise stack.StackError("J-03 result differs from the prior result")
        else:
            stack._write_private(result_path, json.dumps(data, sort_keys=True) + "\n", 0o400, exclusive=True)
    elif mode == "readback" and stack._load_json(result_path) != data:
        raise stack.StackError("J-03 restart readback differs from the original result")
    print("J-03 " + mode + " completed on the bound local target.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, default=stack.default_state_dir())
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("mode", choices=("grant", "prepare", "register", "verify", "run", "readback", "revoke", "denied"))
    args = parser.parse_args()
    try:
        run(args.state_dir.resolve(strict=True), args.owner_username, args.mode)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-03 operation failed: " + str(error) + "\n")
