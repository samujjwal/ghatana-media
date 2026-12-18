#!/usr/bin/env python3
"""Download only the pinned public Safetensors candidate into a new directory."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
CONFIG = ROOT / "config/qualification/grounding-dino-tiny-candidate.v1.json"


def install_local(destination, source, config):
    """Install an already acquired, exactly pinned model without another download."""
    sys.path.insert(0, str(ROOT / "tools/model-runtimes/vision"))
    from grounding_dino import verify_model
    if destination.exists() or destination.is_symlink() or not destination.parent.is_dir():
        raise ValueError("INVALID_DESTINATION")
    verify_model(source, config)
    with tempfile.TemporaryDirectory(prefix=".grounding-dino-", dir=destination.parent) as scratch:
        model = Path(scratch) / "model"
        model.mkdir(mode=0o700)
        for name in config["files"]:
            if Path(name).name != name:
                raise ValueError("INVALID_FILE_BINDING")
            shutil.copyfile(source / name, model / name)
        verify_model(model, config)
        if destination.exists() or destination.is_symlink():
            raise ValueError("DESTINATION_ALREADY_EXISTS")
        os.rename(model, destination)


def prepare(destination):
    config = json.loads(CONFIG.read_text())
    if destination.exists() or destination.is_symlink():
        raise ValueError("DESTINATION_ALREADY_EXISTS")
    if not destination.parent.is_dir():
        raise ValueError("DESTINATION_PARENT_MISSING")
    if (not re.fullmatch("[a-f0-9]{40}", config["revision"])
            or config["modelId"] != "IDEA-Research/grounding-dino-tiny"):
        raise ValueError("INVALID_MODEL_BINDING")
    with tempfile.TemporaryDirectory(prefix=".grounding-dino-", dir=destination.parent) as scratch:
        model = Path(scratch) / "model"
        model.mkdir()
        for name, expected in config["files"].items():
            if Path(name).name != name or not re.fullmatch("[a-f0-9]{64}", expected):
                raise ValueError("INVALID_FILE_BINDING")
            url = (f"https://huggingface.co/{config['modelId']}/resolve/"
                   f"{config['revision']}/{name}")
            digest = hashlib.sha256()
            with urllib.request.urlopen(url, timeout=90) as response, (model / name).open("xb") as output:
                for chunk in iter(lambda: response.read(1 << 20), b""):
                    digest.update(chunk)
                    output.write(chunk)
            if digest.hexdigest() != expected:
                raise ValueError("DOWNLOADED_FILE_DIGEST_MISMATCH: " + name)
        # The destination is required to be absent. Never overwrite a previous installation.
        if destination.exists() or destination.is_symlink():
            raise ValueError("DESTINATION_ALREADY_EXISTS")
        os.rename(model, destination)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True, help="new directory outside the checkout")
    parser.add_argument("--from-local", type=Path, help="reuse an existing exact pinned model directory")
    args = parser.parse_args()
    if args.from_local:
        install_local(args.model_dir, args.from_local, json.loads(CONFIG.read_text()))
    else:
        prepare(args.model_dir)
