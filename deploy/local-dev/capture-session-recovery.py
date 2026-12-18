#!/usr/bin/env python3
"""Run J-29 on a bound DEV target with an existing dedicated consent and staged video."""
import argparse
import hashlib
import json
import re
import runpy
import ssl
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


def verify_live_capture(state, container, pins, installer):
    """Require the running launcher to use the selected index, video pins and TLS peer."""
    paths = installer["require_tls"](state)
    directory = state / "capture-source"
    raw = stack._read_private(directory / "index.json", max_bytes=32 * 1024 * 1024)
    index = json.loads(raw)
    sources = index.get("sources") if isinstance(index, dict) else None
    cert = stack._read_private(paths["grpc-client-cert"])
    peer = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.decode("ascii").strip())).hexdigest()
    if (hashlib.sha256(raw).hexdigest() != pins["MEDIA_CAPTURE_SOURCE_INDEX_SHA256"]
            or not isinstance(sources, list) or len(sources) != 1 or not isinstance(sources[0], dict)
            or sources[0].get("peerSha256") != peer or sources[0].get("purpose") != "capture"):
        raise stack.StackError("capture index does not bind the current client and capture purpose")

    mounts = json.loads(stack._run(["docker", "inspect", "--format", "{{json .Mounts}}", container],
                                   timeout=20).stdout)
    expected = {"/run/media/capture-source": directory}
    expected.update({"/run/secrets/" + path.name: path for path in paths.values()})
    for destination, source in expected.items():
        matches = [mount for mount in mounts if mount.get("Destination") == destination]
        if (len(matches) != 1 or matches[0].get("Type") != "bind" or matches[0].get("RW") is not False
                or matches[0].get("Source") != str(source)):
            raise stack.StackError("capture runtime requires the exact read-only target mounts")
    # Ask for named capture settings only. Never inspect the complete container
    # environment or emit its credentials in a failure.
    settings = {**pins, "MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START": "0",
                "MEDIA_CAPTURE_SOURCE_INDEX_FILE": "/run/media/capture-source/index.json"}
    for key, path in paths.items():
        settings["MEDIA_CAPTURE_" + key.upper().replace("-", "_")] = "/run/secrets/" + path.name
    live = stack._run(["docker", "exec", container, "printenv", *settings], timeout=20).stdout
    if live != "".join(value + "\n" for value in settings.values()).encode():
        raise stack.StackError("running capture settings differ from the selected target")
    # A read-only bind can still refer to a previous inode after rotation.
    files = {settings["MEDIA_CAPTURE_SOURCE_INDEX_FILE"]: raw,
             settings["MEDIA_CAPTURE_GRPC_CLIENT_CERT"]: cert}
    for mounted, content in files.items():
        observed = stack._run(["docker", "exec", container, "sha256sum", mounted], timeout=20).stdout
        if observed.decode().split() != [hashlib.sha256(content).hexdigest(), mounted]:
            raise stack.StackError("running capture index or client certificate differs")


def run(state, shared, username, consent):
    installer = runpy.run_path(str(HERE / "capture-video-target.py"))
    installer["verify_owner_target"](state, shared)
    pins = capture_pins(state)
    index = state / "capture-source" / "index.json"
    checkpoint = state / "j29-capture-checkpoint.json"
    if checkpoint.exists() or checkpoint.is_symlink():
        raise stack.StackError("a J-29 checkpoint already exists; inspect it before starting another session")
    before = container_id(state, shared)
    verify_live_capture(state, before, pins, installer)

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
    verify_live_capture(state, after, pins, installer)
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
