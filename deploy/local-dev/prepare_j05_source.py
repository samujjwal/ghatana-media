#!/usr/bin/env python3
"""Prepare or verify the exact catalog-backed J-05 video on an installed DEV target."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re

import stack

CATALOG_ID = "open-images-dog-tracking-268f2cec5f170637-v1"
SHA = "6cd1f1a3b2cc861e15d644c8461bbbd178797f776a61c7fc1146937f24ed9538"
VIDEO = "examples/media-reference-pack/open-images-dog-tracking-dev-v1/video.mp4"
CLIENT = "apps/media-experience-explorer/test/prepare-j05-source.mjs"


def prepare(state: Path, username: str, verify: bool = False) -> dict:
    state = state.resolve(strict=True)
    candidate = stack._runtime_selection_path(state)
    if candidate is None:
        raise stack.StackError("a selected managed runtime candidate is required")
    # The selected candidate verifies the catalog digest and rejects symlinks.
    # Its public catalog can retain the source file's ordinary read permissions.
    entries = [e for e in json.loads((candidate / "catalog.json").read_bytes())["entries"] if e["id"] == CATALOG_ID]
    if (len(entries) != 1 or entries[0]["preparedArtifactSha256"] != SHA
            or entries[0]["allowedProcessingPurposes"] != ["vision.track"]
            or hashlib.sha256((stack.MEDIA_ROOT / VIDEO).read_bytes()).hexdigest() != SHA):
        raise stack.StackError("the selected runtime must contain the exact J-05 tracking license and video")
    env = {**os.environ, "MEDIA_J05_OWNER_USERNAME": username}
    stack._installed_owner_environment(state, env, "J05", prepare=True)
    binding_file = state / "j05-source-binding.json"
    expected = {"tenantId": "media-local", "principalId": env["MEDIA_J05_PRINCIPAL"],
                "workspaceId": env["MEDIA_J05_WORKSPACE"], "catalogEntryId": CATALOG_ID, "sha256": SHA}

    def client(mode):
        result = stack._run(["node", CLIENT, mode], cwd=stack.MEDIA_ROOT, env=env, timeout=180)
        value = json.loads(result.stdout)
        if (value.get("sha256") != SHA or not all(isinstance(value.get(key), str)
                and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", value[key])
                for key in ("artifactId", "artifactVersionId"))):
            raise stack.StackError("J-05 source readback does not bind the exact video")
        return value

    if binding_file.exists():
        binding = stack._load_json(binding_file)
        if any(binding.get(key) != value for key, value in expected.items()):
            raise stack.StackError("the existing J-05 source belongs to a different owner or catalog")
    else:
        if verify:
            raise stack.StackError("the J-05 source has not been prepared")
        uploaded = client("--upload")
        binding = {**expected, **uploaded}
        # Preserve the exact uploaded identity before the separate registrar action.
        stack._write_private(binding_file, json.dumps(binding, sort_keys=True) + "\n", 0o400, exclusive=True)

    env["MEDIA_J05_SOURCE_ID"] = binding["artifactId"]
    env["MEDIA_J05_SOURCE_VERSION"] = binding["artifactVersionId"]
    if not verify:
        subject = stack._env_values(state).get("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", "")
        if not subject:
            raise stack.StackError("the selected target has no pinned license registrar")
        stack._assert_license_registrar_token(state, subject)
        env["MEDIA_J05_REGISTRAR_SECRET_FILE"] = str(state / "secrets/media-license-source-registrar-client-secret")
    observed = client("--verify" if verify else "--register")
    if any(observed.get(key) != binding.get(key) for key in ("artifactId", "artifactVersionId", "sha256")):
        raise stack.StackError("J-05 registered source differs from its saved binding")
    return binding


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    try:
        print(json.dumps(prepare(args.state_dir, args.owner_username, args.verify), sort_keys=True))
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-05 source preparation failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
