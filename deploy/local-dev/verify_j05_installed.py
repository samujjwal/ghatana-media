#!/usr/bin/env python3
"""Run J-05 once on its managed DEV target, recreating Media and revoking its dedicated source license."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import time

import stack
from prepare_j05_source import prepare

TEST = "apps/media-experience-explorer/test/"
GOLD = "examples/media-reference-pack/open-images-dog-tracking-dev-v1/gold.json"
GOLD_SHA = "39e86628d413e7e492d30396ba7cad1287f894a262fe2aa380e17c3a8ba4ddad"


def owner_token(env):
    token = stack._run(["node", TEST + "j05-owner-token.mjs"], cwd=stack.MEDIA_ROOT, env=env, timeout=120).stdout.decode()
    if not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token):
        raise stack.StackError("the J-05 owner did not obtain an OIDC access token")
    return token


class BrowserEvents:
    def __init__(self, process):
        self.process = process
        self.buffer = b""

    def expect(self, expected, timeout=900):
        deadline = time.monotonic() + timeout
        while b"\n" not in self.buffer:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([self.process.stdout], [], [], remaining)[0]:
                raise stack.StackError("J-05 browser timed out before " + expected)
            chunk = os.read(self.process.stdout.fileno(), 65536)
            if not chunk:
                raise stack.StackError("J-05 browser stopped before " + expected)
            self.buffer += chunk
            if len(self.buffer) > 65536:
                raise stack.StackError("J-05 browser emitted an oversized event")
        line, self.buffer = self.buffer.split(b"\n", 1)
        event = json.loads(line)
        if event.get("event") != expected:
            raise stack.StackError("unexpected J-05 browser event")
        return event


def verify(state: Path, username: str):
    state = state.resolve(strict=True)
    private = stack._env_values(state)
    if (private.get("MEDIA_DEV_GROUNDING_DINO_SIDECAR_ENABLED") != "true"
            or private.get("MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS") != "dog"
            or not (state / "secrets/grounding-dino-token").is_file()):
        raise stack.StackError("J-05 requires the selected managed DEV DINO sidecar with target dog")
    if stack._dino_sidecar_configuration(state, private) is None:
        raise stack.StackError("the managed DEV DINO sidecar is not configured")
    binding = prepare(state, username, verify=True)
    env = {**os.environ, "MEDIA_J05_OWNER_USERNAME": username}
    stack._installed_owner_environment(state, env, "J05", prepare=True)
    gold = stack.MEDIA_ROOT / GOLD
    if hashlib.sha256(gold.read_bytes()).hexdigest() != GOLD_SHA:
        raise stack.StackError("the J-05 gold annotations differ from the pinned source")
    vite = stack.MEDIA_ROOT / "apps/media-experience-explorer/node_modules/vite/bin/vite.js"
    playwright = stack.MEDIA_ROOT / "node_modules/playwright/index.mjs"
    if not vite.is_file() or not playwright.is_file():
        raise stack.StackError("the installed Vite and Playwright packages are required")
    vite_version = json.loads((vite.resolve().parent.parent / "package.json").read_bytes())["version"]
    subject = stack._env_values(state).get("MEDIA_LICENSE_REGISTRAR_SUBJECT", "")
    if not subject:
        raise stack.StackError("the selected target has no pinned license registrar")
    stack._assert_product_license_registrar_token(state, subject)
    token = owner_token(env)
    browser_env = {k: v for k, v in env.items() if not k.startswith("MEDIA_J05_")}
    browser_env.update({
        "MEDIA_DEV_VISION_BROWSER_TOKEN": token,
        "MEDIA_DEV_VISION_BROWSER_VIDEO_ID": binding["artifactId"],
        "MEDIA_DEV_VISION_BROWSER_VIDEO_VERSION": binding["artifactVersionId"],
        "MEDIA_DEV_VISION_BROWSER_VIDEO_SHA256": binding["sha256"],
        "MEDIA_DEV_VISION_BROWSER_DOG_GOLD": str(gold),
        "MEDIA_DEV_VISION_BROWSER_REQUIRE_DINO_DOG": "1",
        "MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT": str(stack.MEDIA_PORT),
        "MEDIA_DEV_VITE_BINARY": str(vite),
        "MEDIA_DEV_VITE_VERSION": vite_version,
        "MEDIA_DEV_PLAYWRIGHT_MODULE": str(playwright),
    })
    journal = state / "j05-installed-browser-run.json"
    progress = {"source": binding, "stage": "started"}
    # A run mutates a dedicated license. Do not silently repeat a partial or completed run.
    stack._write_private(journal, json.dumps(progress, sort_keys=True) + "\n", exclusive=True)

    def record(stage, **fields):
        progress.update(stage=stage, **fields)
        stack._write_private(journal, json.dumps(progress, sort_keys=True) + "\n")

    process = subprocess.Popen(["node", TEST + "dev-vision-tracks-live-browser.mjs"],
                               cwd=stack.MEDIA_ROOT, env=browser_env, stdin=subprocess.PIPE,
                               stdout=subprocess.PIPE, start_new_session=True)
    try:
        events = BrowserEvents(process)
        created = events.expect("created")
        output_id, output_sha = created.get("outputId", ""), created.get("outputSha", "")
        if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", output_id)
                or not re.fullmatch(r"[a-f0-9]{64}", output_sha) or output_id == binding["artifactId"]
                or created.get("dinoModel") != {"id": "IDEA-Research/grounding-dino-tiny", "qualification": "DEV_ONLY"}):
            raise stack.StackError("the J-05 browser returned an invalid output identity")
        record("created", outputId=output_id, outputSha=output_sha, dinoModel=created["dinoModel"])
        shared = (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
        stack.recreate_media_target(state, shared)
        stack._installed_owner_environment(state, env, "J05", prepare=True)
        fresh = owner_token(env)
        process.stdin.write(("host-restarted " + fresh + "\n").encode())
        process.stdin.flush()
        reopened = events.expect("readback")
        if (reopened.get("outputId") != output_id or reopened.get("outputSha") != output_sha
                or reopened.get("dinoModel") != created["dinoModel"]):
            raise stack.StackError("the J-05 reopened output differs from the created output")
        record("readback")
        stack._assert_product_license_registrar_token(state, subject)
        env.update(MEDIA_J05_SOURCE_ID=binding["artifactId"],
                   MEDIA_J05_SOURCE_VERSION=binding["artifactVersionId"],
                   MEDIA_J05_REGISTRAR_SECRET_FILE=str(state / "secrets/media-product-license-registrar-client-secret"))
        # Save intent before the irreversible request in case its response is lost.
        record("revocation-requested")
        stack._run(["node", TEST + "prepare-j05-source.mjs", "--revoke"],
                   cwd=stack.MEDIA_ROOT, env=env, timeout=180)
        record("revoked")
        process.stdin.write(b"rights-revoked\n")
        process.stdin.flush()
        events.expect("denied")
        process.stdin.close()
        if process.wait(timeout=60) != 0:
            raise stack.StackError("the J-05 browser failed its final checks")
        record("complete")
        return progress
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGTERM)
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
        if process.stdout:
            process.stdout.close()
        if process.stdin and not process.stdin.closed:
            process.stdin.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--owner-username", required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.state_dir, args.owner_username), sort_keys=True))
    except (stack.StackError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, "J-05 installed verification failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
