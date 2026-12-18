#!/usr/bin/env python3
"""Set the bounded Shared gateway capacity for an isolated DEV load target.

The normal gateway configuration remains the default. Restore after the run,
once all Media jobs have reached a terminal state.
"""
import argparse
import json
from pathlib import Path
import re

import profile_control_plane as profile
import stack

OVERLAY = stack.COMPOSE_FILE.with_name("compose.capacity-auth.yml")
LIMIT = {"RATE_LIMIT_REQUESTS_PER_MINUTE": "60000", "RATE_LIMIT_BURST_SIZE": "1000",
         "AUTH_DB_WORKERS": "16", "AUTH_DB_POOL_MAX_SIZE": "20"}
DEFAULT = {"RATE_LIMIT_REQUESTS_PER_MINUTE": "100", "RATE_LIMIT_BURST_SIZE": "100",
           "AUTH_DB_WORKERS": "4", "AUTH_DB_POOL_MAX_SIZE": "10"}
PREVIOUS_LIMIT = {**DEFAULT, "RATE_LIMIT_REQUESTS_PER_MINUTE": "60000", "RATE_LIMIT_BURST_SIZE": "1000"}


def require_isolated(target):
    project = target.get("composeProject", "")
    images = target.get("reusedImages")
    if (not stack.PORT_OFFSET or target.get("localPortOffset") != stack.PORT_OFFSET
            or not re.fullmatch(r"media-local-[0-9a-f]{16}", project)
            or project != stack.PROJECT_PREFIX + str(target.get("id", ""))
            or not isinstance(images, list) or len(images) != 2
            or any(not re.fullmatch(r"sha256:[0-9a-f]{64}", str(i)) for i in images)):
        raise stack.StackError("gateway capacity requires a separately bound target with pinned images")


def gateway_limits(state, shared, target):
    container = stack._compose(state, shared, ["ps", "--quiet", "auth-gateway"], timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", container):
        raise stack.StackError("isolated gateway container is unavailable")
    raw = stack._run(["docker", "inspect", "--format", "{{json .}}", container], timeout=20).stdout
    info = json.loads(raw)
    labels = info["Config"]["Labels"]
    if (labels.get("com.docker.compose.project") != target["composeProject"]
            or labels.get("com.docker.compose.service") != "auth-gateway"
            or info["Image"] != target["reusedImages"][1] or not info["State"]["Running"]):
        raise stack.StackError("isolated gateway ownership or image differs")
    values = dict(item.split("=", 1) for item in info["Config"]["Env"] if "=" in item)
    return {key: values.get(key, default) for key, default in DEFAULT.items()}


def configure(state, shared, enable):
    stack._check_execution_target(state, shared)
    target = stack._load_json(state / "target.json")
    require_isolated(target)
    stack._verify_installed_dispatch(state, shared)
    profile.require_idle(state, shared, target)
    current = gateway_limits(state, shared, target)
    wanted = LIMIT if enable else DEFAULT
    if current == wanted:
        return wanted
    if current not in (DEFAULT, LIMIT, PREVIOUS_LIMIT):
        raise stack.StackError("gateway capacity settings differ from the expected isolated configuration")
    args = stack._compose_args(state, shared)
    if enable:
        args[args.index("-p"):args.index("-p")] = ["-f", str(OVERLAY)]
    stack._run(args + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate", "auth-gateway"],
               cwd=stack.MEDIA_ROOT, env=stack._compose_process_environment(), timeout=180)
    stack._compose(state, shared, ["exec", "-T", "shared-https", "nginx", "-s", "reload"], timeout=30)
    stack._wait_http(stack.SHARED_ORIGIN + "/health", timeout=180, ca_path=state / "certs/shared-https.crt")
    if gateway_limits(state, shared, target) != wanted:
        raise stack.StackError("isolated gateway capacity settings were not applied")
    return wanted


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("action", choices=("enable", "restore"))
    args = parser.parse_args()
    print(json.dumps(configure(args.state_dir.resolve(), args.shared_root.resolve(), args.action == "enable"), sort_keys=True))
