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


def capture_pins(state):
    values = stack._env_values(state)
    if (not stack._capture_grpc_overrides(state, values) or not stack._capture_source_overrides(state, values)
            or values.get("MEDIA_CAPTURE_GRPC_HOST") != "127.0.0.1"
            or not values.get("MEDIA_CAPTURE_SOURCE_PORT")
            or values.get("MEDIA_CAPTURE_GRPC_PORT") != values["MEDIA_CAPTURE_SOURCE_PORT"]
            or values.get("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES") != "1"
            or not values.get("MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF")
            or values.get("MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START", "0") != "0"):
        raise stack.StackError("the bound target requires staged video on its loopback source port from sequence zero with BATCH_VIDEO_FRAMES=1")
    return {k: v for k, v in values.items() if k.startswith(("MEDIA_CAPTURE_GRPC_", "MEDIA_CAPTURE_SOURCE_"))}


def run(state, shared, username, consent):
    installer = runpy.run_path(str(HERE / "capture-video-target.py"))
    installer["verify_owner_target"](state, shared)
    pins = capture_pins(state)
    index = state / "capture-source" / "index.json"
    checkpoint = state / "j29-capture-checkpoint.json"
    if checkpoint.exists() or checkpoint.is_symlink():
        raise stack.StackError("a J-29 checkpoint already exists; inspect it before starting another session")
    before = container_id(state, shared)

    def client(mode, *extra):
        _, env = installer["owner_environment"](state, username)
        env.update(pins)
        result = stack._run(["node", str(HERE / "capture-session-recovery.mjs"), mode, str(index), str(checkpoint),
                             consent, *extra], cwd=stack.MEDIA_ROOT, env=env, timeout=600)
        return json.loads(result.stdout)

    started = client("start")
    if started.get("outcome") != "CHECKPOINTED":
        raise stack.StackError("initial capture did not establish the checkpoint")
    stack.recreate_media_target(state, shared)
    # The new listener and capture peer must be verified before the next owner sign-in.
    installer["verify_owner_target"](state, shared)
    if capture_pins(state) != pins:
        raise stack.StackError("capture configuration changed during restart")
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
