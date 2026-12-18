#!/usr/bin/env python3
"""Rebuild the attributed local DEV tracking video from the admitted Open Images photo."""

import argparse
import importlib.util
import json
from pathlib import Path
import tempfile

from PIL import Image, ImageOps, __version__ as pillow_version

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SPEC = importlib.util.spec_from_file_location("geometry", HERE / "verify-grounding-dino-geometry-tracking.py")
geometry = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(geometry)
SOURCE = ROOT / "examples/media-reference-pack/open-images-vision-development-v1"
PACK = ROOT / "examples/media-reference-pack/open-images-dog-tracking-dev-v1"
IMAGE_ID = "268f2cec5f170637"
SOURCE_SHA = "892b43556500eef2b71e0ec98f369382eee93b77e4350e21534021d0ab7e5c81"
MANIFEST_SHA = "3051f22bfaa647a04db13f1635c2e79cbcd5a97158180eeeaa949cb2ce7a3243"
EVIDENCE_SHA = "cac2f1137aec8e83ddbfe090a8ecb573c6a33661632a665e7ed30479e7598980"
FFMPEG_SHA = "bdf6aabffdba7411edff8d36c389d695257fcdf823d196020176e117612862f6"
PILLOW_VERSION = "12.1.1"


def build(work, ffmpeg):
    if (geometry.sha(SOURCE / "manifest.json") != MANIFEST_SHA
            or geometry.sha(SOURCE / "license-admission.json") != EVIDENCE_SHA
            or geometry.sha(ffmpeg) != FFMPEG_SHA or pillow_version != PILLOW_VERSION):
        raise ValueError("TRACKING_REBUILD_INPUT_MISMATCH")
    evidence = geometry.open_images_license.verify_local(SOURCE)
    record = next(r for r in evidence["records"] if r["imageId"] == IMAGE_ID)
    if record["sha256"] != SOURCE_SHA or record["license"] != "CC-BY-2.0":
        raise ValueError("TRACKING_SOURCE_LICENSE_MISMATCH")
    sample = next(s for s in json.loads((SOURCE / "manifest.json").read_text())["samples"] if s["imageId"] == IMAGE_ID)
    geometry.PACK = SOURCE
    video, transforms, (sw, sh) = geometry.video_fixture(work, sample, str(ffmpeg), Image, ImageOps)
    geometry.run([ffmpeg, "-nostdin", "-v", "error", "-i", video, "-fps_mode", "vfr", "-c:v", "libx264",
                  "-bf", "0", "-threads", "1", "-pix_fmt", "yuv420p", "-video_track_timescale", "1000",
                  "-t", "0.28", "-y", work / "video.mp4"])
    gold = [[[x + b[0] * sw, y + b[1] * sh, x + b[2] * sw, y + b[3] * sh]
             for b in geometry.truth(sample)] for x, y in transforms]
    (work / "gold.json").write_text(json.dumps(gold, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", type=Path, default=Path("/usr/bin/ffmpeg"))
    parser.add_argument("--output-dir", type=Path, required=True, help="new or empty output directory")
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    if any(args.output_dir.iterdir()):
        parser.error("output directory must be empty")
    with tempfile.TemporaryDirectory(prefix="open-images-dog-tracking-") as directory:
        work = Path(directory)
        build(work, args.ffmpeg)
        for name in ("video.mp4", "gold.json"):
            (args.output_dir / name).write_bytes((work / name).read_bytes())


if __name__ == "__main__":
    main()
