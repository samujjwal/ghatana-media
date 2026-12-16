#!/usr/bin/env python3
"""Provision and start the isolated target's private signed-ACK receiver."""
import argparse
import hashlib
import json
import os
import secrets
from pathlib import Path

import stack


def provision(state, shared):
    stack._check_execution_target(state, shared, pin=True)
    existing = stack._private_ack_configuration(state)
    if existing is not None:
        return
    target = stack._load_json(state / "target.json")
    env = stack._env_values(state)
    if (env.get(stack.DELIVERY_ENABLED_ENV, "false") != "false"
            or any(env.get(key) for key in (stack.DELIVERY_RECEIVER_URL_ENV, stack.DELIVERY_RECEIVER_IDENTITY_ENV,
                                            stack.DELIVERY_RECEIVER_CREDENTIAL_ENV,
                                            stack.DELIVERY_RECEIVER_ACK_KEY_ENV,
                                            stack.DELIVERY_RECEIVER_TENANTS_ENV))):
        raise stack.StackError("existing receiver configuration will not be replaced")
    root = state / "private-ack"
    if root.exists() or root.is_symlink():
        raise stack.StackError("incomplete receiver provision exists; inspect it before continuing")
    root.mkdir(mode=0o700)
    (root / "data").mkdir(mode=0o700)
    credential = secrets.token_hex(32)
    signing_key = secrets.token_hex(32)
    stack._write_private(root / "upload-credential", credential, exclusive=True)
    stack._write_private(root / "ack-signing-key", signing_key, exclusive=True)
    identity = "media-dev-ack-" + hashlib.sha256(target["id"].encode()).hexdigest()[:16]
    env.update({
        stack.DELIVERY_ENABLED_ENV: "true",
        stack.DELIVERY_RECEIVER_URL_ENV: "http://127.0.0.1:18922",
        stack.DELIVERY_RECEIVER_IDENTITY_ENV: identity,
        stack.DELIVERY_RECEIVER_CREDENTIAL_ENV: credential,
        stack.DELIVERY_RECEIVER_ACK_KEY_ENV: signing_key,
        stack.DELIVERY_RECEIVER_TENANTS_ENV: target["tenant"],
    })
    stack._validate_delivery_receiver_configuration(env)
    stack._save_env(state, env)
    stack._write_private(root / "config.json", json.dumps({
        "schema": "media.dev.private-ack.v1", "targetId": target["id"],
        "tenant": target["tenant"], "identity": identity,
    }, sort_keys=True) + "\n", exclusive=True)
    stack._private_ack_configuration(state)


def start(state, shared):
    stack._check_execution_target(state, shared, pin=True)
    if stack._private_ack_configuration(state) is None:
        raise stack.StackError("provision the target receiver first")
    env = stack._env_values(state)
    target = stack._load_json(state / "target.json")
    policy = stack._require_lifecycle_subscriber_policy_configuration(env)
    allowlist = stack._source_rights_allowlist_configuration(env, target)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=policy is not None,
                                  source_rights_allowlist=allowlist is not None)
    overrides = stack._capture_grpc_overrides(state, env)
    transcode = stack._transcode_override(state, env)
    if transcode:
        overrides += ["-f", str(transcode)]
    grounded = stack._grounded_model_root(state, env, provision=False)
    runtime_env = stack._compose_process_environment()
    if grounded is not None:
        overrides += ["-f", str(stack.COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(grounded), GROUNDED_IMAGE=stack._di_image_id(target["composeProject"]))
    compose[compose.index("-p"):compose.index("-p")] = overrides
    stack._run(compose + ["up", "-d", "--no-deps", "media"], cwd=stack.MEDIA_ROOT,
               timeout=180, env=runtime_env)
    stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=180)
    if grounded is not None:
        stack._start_grounded_sidecar(compose, runtime_env)
    stack._run(compose + ["up", "-d", "--no-deps", "--wait", "--wait-timeout", "90",
                          "private-ack-receiver"], cwd=stack.MEDIA_ROOT, timeout=120, env=runtime_env)
    print("Private signed-ACK receiver is ready. Credentials were not displayed.")


def verify(state, shared):
    stack._check_execution_target(state, shared, pin=True)
    config = stack._private_ack_configuration(state)
    if config is None:
        raise stack.StackError("provision and start the target receiver first")
    env = stack._env_values(state)
    target = stack._load_json(state / "target.json")
    policy = stack._require_lifecycle_subscriber_policy_configuration(env)
    allowlist = stack._source_rights_allowlist_configuration(env, target)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=policy is not None,
                                  source_rights_allowlist=allowlist is not None)
    container = stack._run(compose + ["ps", "-q", "private-ack-receiver"], cwd=stack.MEDIA_ROOT,
                           env=stack._compose_process_environment()).stdout.decode().strip()
    if not container or not all(c in "0123456789abcdef" for c in container):
        raise stack.StackError("the bound private receiver container is unavailable")
    script = Path(__file__).with_name("verify_private_ack.py").read_bytes()
    result = stack._run(["docker", "exec", "-i", container, "python", "-", config["identity"], target["id"]],
                        input_bytes=script, timeout=45)
    print(result.stdout.decode().strip())



def verify_delivery(state, shared, username, binding_path):
    """Verify receiver bytes for a previously confirmed canonical owner result."""
    stack._check_execution_target(state, shared, pin=True)
    config = stack._private_ack_configuration(state)
    if config is None:
        raise stack.StackError("provision and start the target receiver first")
    target = stack._load_json(state / "target.json")
    owner = stack._owner_workspace_request(state, username)
    binding = json.loads(stack._read_private(binding_path, max_bytes=4096))
    if (binding.get("targetId") != target["id"] or binding.get("tenantId") != target["tenant"]
            or binding.get("principalId") != owner["principalId"]):
        raise stack.StackError("delivery binding does not match the selected target and owner")
    import verify_private_delivery
    verify_private_delivery.validate(binding)
    env = stack._env_values(state)
    policy = stack._require_lifecycle_subscriber_policy_configuration(env)
    allowlist = stack._source_rights_allowlist_configuration(env, target)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=policy is not None,
                                  source_rights_allowlist=allowlist is not None)
    container = stack._run(compose + ["ps", "-q", "private-ack-receiver"], cwd=stack.MEDIA_ROOT,
                           env=stack._compose_process_environment()).stdout.decode().strip()
    if not container or not all(c in "0123456789abcdef" for c in container):
        raise stack.StackError("the bound private receiver container is unavailable")
    script = Path(__file__).with_name("verify_private_delivery.py").read_bytes()
    result = stack._run(["docker", "exec", "-i", container, "python", "-", config["identity"],
                        json.dumps(binding, separators=(",", ":"))], input_bytes=script, timeout=45)
    print(result.stdout.decode().strip())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username")
    parser.add_argument("--delivery-binding", type=Path,
                        help="private exact binding from the canonical owner-scoped confirmed result")
    parser.add_argument("action", choices=("provision", "start", "verify", "verify-delivery"))
    args = parser.parse_args()
    state, shared = args.state_dir.expanduser().resolve(), args.shared_root.expanduser().resolve()
    try:
        if args.action == "verify-delivery":
            if not args.owner_username or not args.delivery_binding:
                parser.error("verify-delivery requires --owner-username and --delivery-binding")
            verify_delivery(state, shared, args.owner_username, args.delivery_binding)
        else:
            {"provision": provision, "start": start, "verify": verify}[args.action](state, shared)
        if args.action == "provision":
            print("Private signed-ACK receiver provisioned for the bound target.")
    except (stack.StackError, OSError, ValueError) as failure:
        parser.exit(1, "Private receiver operation failed: " + str(failure) + "\n")


if __name__ == "__main__":
    main()
