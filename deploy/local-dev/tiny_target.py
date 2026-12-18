"""Prepare and inspect an opt-in Whisper DEV overlay for one recovered Media target.

Enabling changes the private target configuration only. Build/install and service
recreation remain explicit operations through the existing managed stack.
"""
import argparse
import json
from pathlib import Path
import shutil
import sys

import stack
import whisper_tiny


def target(state, shared):
    state, shared = state.resolve(strict=True), shared.resolve(strict=True)
    stack._check_execution_target(state, shared)
    if not stack._document_intelligence_enabled(state):
        raise stack.StackError("the selected target must retain its enabled DI profile")
    return state, shared


def prepare(state, model, executable, openai_license, cpp_license, candidate="tiny"):
    root = state / ("whisper-" + candidate)
    if root.exists() or root.is_symlink():
        raise stack.StackError("Whisper bundle already exists; inspect it before replacing it")
    with stack._private_umask():
        root.mkdir(mode=0o700)
        try:
            whisper_tiny.PINS["prepare"](root, model, executable, openai_license, cpp_license, candidate)
        except Exception:
            shutil.rmtree(root)
            raise
    whisper_tiny.verified_overlay(root, candidate)


def plan(state, shared, bundle=None, candidate="tiny"):
    """Render the complete current Compose configuration without starting services."""
    env = stack._env_values(state)
    root = Path(bundle).resolve(strict=True) if bundle else state / ("whisper-" + candidate)
    other = "small" if candidate == "tiny" else "tiny"
    if env.get("MEDIA_WHISPER_" + other.upper() + "_ROOT") is not None:
        raise stack.StackError("disable the other Whisper candidate before selecting this one")
    overlay, variables = whisper_tiny.verified_overlay(root, candidate)
    owner = stack._require_lifecycle_subscriber_policy_configuration(env)
    selected = stack._load_json(state / "target.json")
    rights = stack._source_rights_allowlist_configuration(env, selected)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=owner is not None,
                                  source_rights_allowlist=rights is not None)
    extra = stack._capture_grpc_overrides(state, env)
    transcode = stack._transcode_override(state, env)
    if transcode is not None:
        extra += ["-f", str(transcode)]
    active = overlay[1] in compose
    if active and root != state / ("whisper-" + candidate):
        raise stack.StackError("the active Whisper overlay belongs to another bundle")
    runtime_env = stack._compose_process_environment()
    runtime_env.update({key: value for key, value in env.items() if key.startswith("MEDIA_DEV_TRANSCODE_")})
    runtime_env.update(variables)
    grounded = stack._grounded_model_root(state, env, provision=False)
    if grounded is not None:
        extra += ["-f", str(stack.COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(grounded), GROUNDED_IMAGE=stack._di_image_id(selected["composeProject"]))
    index = compose.index("-p")
    compose[index:index] = extra
    if not active:
        compose += overlay
    result = stack._run(compose + ["config", "--format", "json"], cwd=stack.MEDIA_ROOT, env=runtime_env, timeout=60)
    # Rendered Compose contains protected values. Inspect only the selected public fields in memory.
    media = json.loads(result.stdout)["services"]["media"]
    configured = media["environment"]
    key = whisper_tiny.PINS["MODEL_KEY"] if candidate == "tiny" else whisper_tiny.SMALL_KEY
    prefix = "/opt/media-whisper-" + candidate
    expected = {"MEDIA_WHISPER_DEV_MODEL_KEY": key,
                "MEDIA_WHISPER_MODEL_ROOT": prefix,
                "MEDIA_WHISPER_CPP_BIN": prefix + "/runtime/whisper-cli",
                "MEDIA_WHISPER_TINY_REQUIRE_READ_ONLY": "true"}
    mounts = {v["target"]: v for v in media.get("volumes", [])}
    required = {prefix + "/models/" + key: root / "models" / key,
                prefix + "/runtime": root / "runtimes/whisper-tiny-v1"}
    if (any(configured.get(k) != v for k, v in expected.items())
            or any(target not in mounts or not mounts[target].get("read_only")
                   or mounts[target].get("source") != str(source) for target, source in required.items())):
        raise stack.StackError("rendered Whisper overlay differs from the verified bundle")
    return {candidate + "ReadOnlyMounts": 2, "diEnabled": True, "groundedOverlay": grounded is not None,
            "transcodeOverlay": transcode is not None, "privateReceiver": stack._private_ack_configuration(state) is not None}


def set_enabled(state, enabled, candidate="tiny"):
    env = stack._env_values(state)
    if enabled:
        root = state / ("whisper-" + candidate)
        other = "small" if candidate == "tiny" else "tiny"
        if env.get("MEDIA_WHISPER_" + other.upper() + "_ROOT") is not None:
            raise stack.StackError("disable the other Whisper candidate before selecting this one")
        whisper_tiny.verified_overlay(root, candidate)
        env["MEDIA_WHISPER_" + candidate.upper() + "_ROOT"] = str(root)
    else:
        env.pop("MEDIA_WHISPER_" + candidate.upper() + "_ROOT", None)
    stack._save_env(state, env)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", required=True, type=Path)
    parser.add_argument("--shared", required=True, type=Path)
    parser.add_argument("--candidate", choices=("tiny", "small"), default="tiny")
    actions = parser.add_subparsers(dest="action", required=True)
    create = actions.add_parser("prepare")
    for name in ("model", "executable", "openai-license", "cpp-license"):
        create.add_argument("--" + name, required=True, type=Path)
    inspect = actions.add_parser("plan")
    inspect.add_argument("--bundle", type=Path, help="inspect a private bundle without activating it")
    actions.add_parser("enable")
    actions.add_parser("disable")
    args = parser.parse_args()
    try:
        state, shared = target(args.state, args.shared)
        if args.action == "prepare":
            prepare(state, args.model, args.executable, args.openai_license, args.cpp_license, args.candidate)
            print(f"Private {args.candidate} bundle prepared and verified; target configuration unchanged.")
        elif args.action == "plan":
            print(json.dumps(plan(state, shared, args.bundle, args.candidate), sort_keys=True))
        else:
            if args.action == "enable":
                plan(state, shared, candidate=args.candidate)
            set_enabled(state, args.action == "enable", args.candidate)
            print(f"Private {args.candidate} configuration updated; no services restarted.")
    except (stack.StackError, ValueError, OSError, KeyError, TypeError) as error:
        print(f"Tiny target: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
