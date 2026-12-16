#!/usr/bin/env python3
"""Register the renewed J10 license or prepare a separately scoped project candidate."""
import argparse
import json
from pathlib import Path
import re

import stack


def prepare(state, username, *, register=False):
    env = dict(__import__("os").environ, MEDIA_J10_OWNER_USERNAME=username)
    stack._installed_owner_environment(state, env, "J10")
    target = stack._load_json(state / "target.json")
    owner = {"principal": env["MEDIA_J10_PRINCIPAL"], "workspace": env["MEDIA_J10_WORKSPACE"],
             "target": target["targetBindingRef"]}
    original_path = state / "j10-reference-binding.json"
    original = json.loads(stack._read_private(original_path, max_bytes=4096))
    if original.get("bindingRevision") != 2 or any(original.get(k) != v for k, v in owner.items()):
        raise stack.StackError("J-10 original binding does not match this owner and target")
    env["MEDIA_J10_BINDING_FILE"] = str(original_path)
    destination = state / "j10-project-candidate.json"
    if not register and destination.exists():
        saved = json.loads(stack._read_private(destination, max_bytes=4096))
        if (saved.get("bindingRevision") != 2 or any(saved.get(k) != v for k, v in owner.items())
                or saved.get("sourceId") != original["sourceId"]
                or saved.get("sourceVersion") != original["sourceVersion"]
                or saved.get("runId") == original["runId"]):
            raise stack.StackError("J-10 project candidate binding differs")
        print("Existing J-10 project candidate retained.")
        return saved
    if register:
        private_env = stack._env_values(state)
        subject = private_env.get("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", "")
        if not subject:
            raise stack.StackError("the scoped local license registrar is not configured")
        stack._assert_license_registrar_token(state, subject)
        env["MEDIA_J10_REGISTRAR_SECRET_FILE"] = str(state / "secrets/media-license-source-registrar-client-secret")
    command = ["node", "apps/media-experience-explorer/test/dev-installed-reference-scene.mjs",
               "--register-project-license" if register else "--prepare-project-candidate"]
    result = stack._run(command, cwd=stack.MEDIA_ROOT, env=env, timeout=600, check=False)
    if result.returncode:
        diagnostic = result.stderr.decode(errors="replace")
        match = re.search(r"J-10 installed check failed: ((?:GET|POST|PUT) /[A-Za-z0-9/_-]+ HTTP [0-9]{3} [A-Z_]*)(?:\n|$)", diagnostic)
        detail = ": " + match.group(1) if match else ""
        raise stack.StackError(("J-10 scoped license registration failed" if register else
                                "J-10 separately licensed candidate generation failed") + detail)
    try:
        value = json.loads(result.stdout)
    except (TypeError, ValueError) as error:
        raise stack.StackError("invalid J-10 project candidate result") from error
    if register:
        if value != {"sourceId": original["sourceId"], "sourceVersion": original["sourceVersion"],
                     "sha256": "54a41726fe34a405d95502505d0fa225f1024bb2671a7996bfc0d197c355a760"}:
            raise stack.StackError("J-10 licensed source changed")
        print("J-10 current project-compatible license and source rights read back.")
        return value
    opaque = lambda v: isinstance(v, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", v)
    if (value.get("bindingRevision") != 2 or value.get("sourceId") != original["sourceId"]
            or value.get("sourceVersion") != original["sourceVersion"]
            or not opaque(value.get("referenceSetId")) or value.get("referenceSetId") == original["referenceSetId"]
            or not opaque(value.get("runId")) or value["runId"] == original["runId"]):
        raise stack.StackError("J-10 project candidate does not bind the selected source")
    for key, media_type in (("candidate", "video/mp4"), ("observation", "application/json")):
        artifact = value.get(key, {})
        if (not opaque(artifact.get("artifactId")) or not opaque(artifact.get("artifactVersionId"))
                or artifact.get("contentType") != media_type
                or not re.fullmatch(r"[0-9a-f]{64}", str(artifact.get("sha256", "")))
                or artifact["artifactId"] == original[key]["artifactId"]):
            raise stack.StackError("J-10 project candidate artifact is invalid or unchanged")
    if value["candidate"]["sha256"] == original["candidate"]["sha256"]:
        raise stack.StackError("J-10 project candidate bytes did not change")
    saved = {**value, **owner}
    stack._write_private(destination, json.dumps(saved, sort_keys=True) + "\n", 0o400, exclusive=True)
    print("J-10 separately licensed project candidate and continuity verified.")
    return saved


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--register", action="store_true")
    args = parser.parse_args()
    try:
        prepare(args.state_dir.resolve(), args.owner_username, register=args.register)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-10 project candidate preparation failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
