#!/usr/bin/env python3
"""Run J-29 on a bound DEV target with an existing dedicated consent and staged video."""
import argparse
import json
import re
import runpy
import subprocess
from pathlib import Path

import stack

HERE = Path(__file__).resolve().parent


def container_id(state, shared):
    value = stack._compose(state, shared, ["ps", "--quiet", "media"]).stdout.decode().strip()
    if not re.fullmatch(r"[a-f0-9]{64}", value):
        raise stack.StackError("one bound Media container is required")
    return value


def run(state, shared, username, consent):
    # Bind both listeners, containers, database and image identities before the
    # browser signs in or sends a bearer token. Reuse the video installer's check.
    verify_owner_target = runpy.run_path(str(HERE / "capture-video-target.py"))["verify_owner_target"]
    verify_owner_target(state, shared)
    values = stack._env_values(state)
    stack._capture_grpc_overrides(state, values)
    stack._capture_source_overrides(state, values)
    if values.get("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES") != "1" or not values.get("MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF"):
        raise stack.StackError("the bound target must already have video capture with BATCH_VIDEO_FRAMES=1")
    index = state / "capture-source" / "index.json"
    checkpoint = state / "j29-capture-checkpoint.json"
    if checkpoint.exists() or checkpoint.is_symlink():
        raise stack.StackError("a J-29 checkpoint already exists; inspect it before starting another session")
    owner = stack._owner_workspace_request(state, username)
    # Reuse the authenticated owner environment without importing a CLI module.
    from hashlib import sha256
    owner_file = state / "owners" / (sha256(username.encode()).hexdigest()[:16] + ".json")
    stack._read_private(owner_file)
    env = {**stack.os.environ, "MEDIA_CAPTURE_OWNER_FILE": str(owner_file), "MEDIA_CAPTURE_OWNER_USERNAME": username,
           "MEDIA_CAPTURE_WORKSPACE": owner["workspaceId"], "MEDIA_CAPTURE_PRINCIPAL": owner["principalId"],
           "MEDIA_CAPTURE_ISSUER": stack.ISSUER, "MEDIA_CAPTURE_MEDIA_ORIGIN": stack.MEDIA_ORIGIN}
    before = container_id(state, shared)

    def client(mode, *extra):
        result = stack._run(["node", str(HERE / "capture-session-recovery.mjs"), mode, str(index), str(checkpoint),
                             consent, *extra], cwd=stack.MEDIA_ROOT, env=env, timeout=600)
        return json.loads(result.stdout)

    started = client("start")
    if started.get("outcome") != "CHECKPOINTED":
        raise stack.StackError("initial capture did not establish the checkpoint")
    stack.recreate_media_target(state, shared)
    after = container_id(state, shared)
    if before == after:
        raise stack.StackError("Media container did not change; refusing to claim restart recovery")
    return client("finish", "--revoke-dedicated-consent")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--consent-id", required=True)
    parser.add_argument("--recreate-bound-media", action="store_true", required=True,
                        help="authorize recreation of the selected bound DEV Media service")
    parser.add_argument("--revoke-dedicated-consent", action="store_true", required=True,
                        help="authorize revocation of the supplied dedicated capture consent")
    args = parser.parse_args()
    try:
        print(json.dumps(run(args.state_dir.resolve(strict=True), args.shared_root.resolve(strict=True),
                             args.owner_username, args.consent_id), sort_keys=True))
    except (stack.StackError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, "J-29 capture recovery stopped; preserve any checkpoint for inspection. " + str(error) + "\n")


if __name__ == "__main__":
    main()
