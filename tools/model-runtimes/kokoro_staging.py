"""Disposable, verified Kokoro model root using the current repository worker."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from typing import Iterator


@contextmanager
def stage_kokoro(repo: Path, shared: Path) -> Iterator[Path]:
    """Yield a repo-local model root, removing only its temporary links on exit."""
    repo = repo.resolve()
    shared = shared.resolve()
    source = shared / "models/kokoro-82m"
    manifest = json.loads((source / "manifest.json").read_text())
    with tempfile.TemporaryDirectory(prefix=".media-current-kokoro.", dir=repo) as temporary:
        root = Path(temporary)
        target = root / "models/kokoro-82m"
        target.mkdir(parents=True)
        for entry in manifest["files"]:
            relative = Path(entry["path"])
            if relative.is_absolute() or ".." in relative.parts or (source / relative).is_symlink():
                raise ValueError("unsafe model file path")
            (target / relative).parent.mkdir(parents=True, exist_ok=True)
            os.link(source / relative, target / relative)
        (root / "runtimes").symlink_to(shared / "runtimes", target_is_directory=True)
        runtime = manifest["runtime"]
        command = [sys.executable, "-I", str(repo / "tools/model-runtimes/make_manifest.py"),
                   "--model-root", str(target), "--key", manifest["modelKey"], "--modality", manifest["modality"],
                   "--model-id", manifest["modelId"], "--source-url", manifest["source"]["url"],
                   "--revision", manifest["source"]["revision"], "--spdx", manifest["license"]["spdx"],
                   "--license-source-url", manifest["license"]["licenseSourceUrl"], "--notice", manifest["attribution"]["notice"],
                   "--voice-cloning", manifest["voiceCloning"], "--runtime-name", runtime["name"],
                   "--runtime-version", runtime["version"], "--runtime-exe", str(repo / "tools/model-runtimes/kokoro_synth.py"),
                   "--runtime-worker", str(repo / "tools/model-runtimes/kokoro_worker.py"),
                   "--out", str(target / "manifest.json"), "--evidence-root", str(repo)]
        if manifest["attribution"]["noticeRequired"]:
            command.append("--notice-required")
        for entry in manifest["files"]:
            command.extend(["--file", entry["role"] + ":" + entry["path"]])
        for language in manifest["verifiedLanguages"]:
            command.extend(["--language", language])
        for admission in manifest.get("languageAdmissions", []):
            command.extend(["--language-admission", admission["language"] + "=" + str(repo / admission["evidencePath"])])
        subprocess.run(command, check=True)
        generated = json.loads((target / "manifest.json").read_text())
        for key in ("files", "ownerDecision", "languageAdmissions", "verifiedLanguages", "voiceCloning"):
            if generated.get(key) != manifest.get(key):
                raise ValueError("isolated manifest differs from installed " + key)
        yield root
