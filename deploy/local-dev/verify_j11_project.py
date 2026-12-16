#!/usr/bin/env python3
"""Run one authorized J11 project phase, retaining exact local bindings between phases.

Policy activation and Media restarts remain deployment operations. No phase
repeats inference or a write once its successful result has been recorded.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess

import stack

PHASES = ("upload", "requalify", "register", "verify-source", "project", "track", "refresh-track", "edit", "refresh-edit", "cancel", "reopen", "attach", "apply", "undo", "verify")


def run(state, username, phase):
    path = state / "j11-project-run.json"
    saved = stack._load_json(path) if path.exists() else {}
    if ((phase == "upload" and "source" in saved)
            or (phase in saved and phase not in {"verify-source", "reopen", "verify"})):
        raise stack.StackError("this J11 phase already has a recorded result; inspect it before further work")
    env = {**os.environ, "MEDIA_J11_OWNER_USERNAME": username, "MEDIA_J11_PROJECT_VARIANT": "1"}
    env.setdefault("MEDIA_DEV_CHROMIUM_EXECUTABLE", "/usr/bin/google-chrome")
    if "source" in saved:
        env.update(MEDIA_J11_SOURCE_ID=saved["source"]["artifactId"],
                   MEDIA_J11_SOURCE_VERSION=saved["source"]["artifactVersionId"])
    stack._installed_owner_environment(state, env, "J11", prepare=phase in {"upload", "requalify", "register", "verify-source"})
    stack._configure_render_tool_environment(env)
    env["MEDIA_J11_REGISTRAR_SECRET_FILE"] = str(state / "secrets/media-license-source-registrar-client-secret")
    if "track" in saved:
        track = saved.get("refresh-track", saved["track"])
        env.update(MEDIA_J11_TRACKS_ID=track["artifactId"], MEDIA_J11_TRACKS_VERSION=track["artifactVersionId"],
                   MEDIA_J11_TRACK_ID=track["trackId"])
    if "project" in saved:
        env["MEDIA_J11_PROJECT_ID"] = saved["project"]["project"]
        env["MEDIA_J11_PROJECT_HEAD"] = saved["project"]["head"]
    if "refresh-edit" in saved:
        env["MEDIA_J11_PROJECT_EDIT_VERSION"] = str(saved["refresh-edit"]["version"])
    for phase_name, field in (("attach", "ATTACHED"), ("apply", "APPLIED"), ("undo", "RESTORED")):
        if phase_name in saved:
            env["MEDIA_J11_PROJECT_" + field] = saved[phase_name]["revisionId"]
    source_script = "apps/media-experience-explorer/test/prepare-j11-project-source.mjs"
    tracked_script = "apps/media-experience-explorer/test/dev-installed-tracked-edit.mjs"
    project_script = "apps/media-experience-explorer/test/dev-installed-j11-project.mjs"
    scripts = {"upload": [source_script, "--upload"], "requalify": [source_script, "--requalify"], "register": [source_script, "--register"],
               "verify-source": [source_script, "--verify"],
               "project": ["apps/media-experience-explorer/test/prepare-j11-project.mjs"],
               "track": [tracked_script, "--track"], "refresh-track": [tracked_script, "--refresh-track"],
               "edit": [tracked_script, "--edit"],
               "refresh-edit": [tracked_script, "--refresh-edit"],
               "cancel": [tracked_script, "--cancel"], "reopen": [tracked_script, "--reopen"],
               "attach": [project_script, "--attach"],
               "apply": [project_script, "--apply"], "undo": [project_script, "--undo"],
               "verify": [project_script, "--verify"]}
    required = {"requalify": ("source",), "register": ("source",), "verify-source": ("source",), "project": ("source", "verified-source"),
                "track": ("source", "verified-source"), "refresh-track": ("source", "track"),
                "edit": ("source", "track"), "refresh-edit": ("source", "refresh-track", "edit"),
                "cancel": ("source", "track"),
                "reopen": ("source", "track", "edit"), "attach": ("source", "project", "edit"),
                "apply": ("source", "project", "attach", "refresh-edit"),
                "undo": ("source", "project", "attach", "apply"),
                "verify": ("source", "project", "attach", "apply", "undo")}
    if any(key not in saved for key in required.get(phase, ())):
        raise stack.StackError("the preceding J11 phase results are required")
    result = subprocess.run(["node", *scripts[phase]], cwd=stack.MEDIA_ROOT, env=env,
                            stdout=subprocess.PIPE, text=True, timeout=1500, check=True)
    value = json.loads(result.stdout)
    if phase == "upload":
        saved["source"] = value
    elif phase in {"requalify", "verify-source"}:
        if value != saved["source"]:
            raise stack.StackError("verified source differs from the recorded upload")
        saved["requalify" if phase == "requalify" else "verified-source"] = value
    elif phase not in {"reopen", "verify"}:
        saved[phase] = value
    stack._write_private(path, json.dumps(saved, sort_keys=True) + "\n")
    print(json.dumps(value, sort_keys=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("phase", choices=PHASES)
    args = parser.parse_args()
    try:
        run(args.state_dir.resolve(strict=True), args.owner_username, args.phase)
    except (stack.StackError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, "J11 project phase failed: " + type(error).__name__ + "\n")


if __name__ == "__main__":
    main()
