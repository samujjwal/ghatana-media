"""Validate the private Tiny bundle before adding its read-only Compose overlay."""
import json
import os
from functools import lru_cache
from pathlib import Path
import runpy

REPOSITORY = Path(__file__).resolve().parents[2]
OVERLAY = Path(__file__).with_name("compose.whisper-tiny.yml")
PINS = runpy.run_path(str(REPOSITORY / "scripts/qualification/prepare-whisper-tiny-dev.py"))


@lru_cache(maxsize=128)
def _digest_at(path, device, inode, size, modified, changed):
    return PINS["digest"](path)


def _digest(path):
    stat = path.stat()
    return _digest_at(path, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns)


def verified_overlay(root):
    root = Path(root).resolve(strict=True)
    info = root.stat()
    if (not root.is_dir() or root.is_relative_to(REPOSITORY) or info.st_uid != os.getuid()
            or info.st_mode & 0o077 or ":" in str(root)):
        raise ValueError("Tiny requires an owner-only model root outside the repository")
    model = root / "models" / PINS["MODEL_KEY"]
    runtime = root / "runtimes/whisper-tiny-v1"
    for directory in (model, runtime):
        if directory.resolve(strict=True) != directory or not directory.is_dir():
            raise ValueError("Tiny bundle directories must not contain symlinks")
    expected_runtime = {"whisper-cli": PINS["RUNTIME"], **PINS["RUNTIME_LIBRARIES"]}
    expected_model = {"ggml-tiny.bin": PINS["WEIGHTS"], "LICENSE-openai-whisper.txt": PINS["OPENAI_LICENSE"],
                      "LICENSE-whisper.cpp.txt": PINS["CPP_LICENSE"]}
    expected_model.update({name: pin for name, (_, pin) in PINS["ABI_NOTICES"].items()})
    for directory, pins, extra in ((runtime, expected_runtime, set()), (model, expected_model, {"manifest.json"})):
        if {entry.name for entry in directory.iterdir()} != set(pins) | extra:
            raise ValueError("Tiny bundle has missing or unexpected files")
        for name, pin in pins.items():
            file = directory / name
            if file.is_symlink() or not file.is_file() or _digest(file) != pin:
                raise ValueError("Tiny bundle file does not match its pin: " + name)
    manifest_file = model / "manifest.json"
    if manifest_file.is_symlink() or not manifest_file.is_file() or manifest_file.stat().st_size > 256 * 1024:
        raise ValueError("Tiny manifest is unavailable")
    manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
    binding = manifest.get("runtime", {})
    if (manifest.get("modelKey") != PINS["MODEL_KEY"] or binding.get("executableSha256") != PINS["RUNTIME"]
            or binding.get("librarySha256") != PINS["RUNTIME_LIBRARIES"]
            or manifest.get("admission", {}).get("productionEligible") is not False
            or not os.access(runtime / "whisper-cli", os.X_OK)):
        raise ValueError("Tiny manifest or executable is inconsistent")
    return ["-f", str(OVERLAY)], {"MEDIA_WHISPER_TINY_ROOT": str(root)}
