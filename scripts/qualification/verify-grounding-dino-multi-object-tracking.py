#!/usr/bin/env python3
"""Measure two independently annotated objects through the production Java tracker.

This is a local development probe. It uses the licensed development image only,
never the holdout, and leaves the frozen detector and acceptance limits unchanged.
"""
import argparse
import importlib.util
import itertools
import json
import os
from pathlib import Path
import resource
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("geometry_probe", HERE / "verify-grounding-dino-geometry-tracking.py")
geometry = importlib.util.module_from_spec(spec)
spec.loader.exec_module(geometry)
PACK = geometry.ROOT / "examples/media-reference-pack/open-images-vision-development-v1"
MANIFEST_SHA = "3051f22bfaa647a04db13f1635c2e79cbcd5a97158180eeeaa949cb2ce7a3243"
LICENSE_SHA = "cac2f1137aec8e83ddbfe090a8ecb573c6a33661632a665e7ed30479e7598980"
IMAGE_ID = "268f2cec5f170637"


def match_tracks(tracks, gold):
    """Find distinct stable tracks covering both objects in the same frames."""
    matches = {}
    for name, observations in tracks.items():
        for obj in range(2):
            frames = set()
            for observation in observations:
                frame = observation["frame"]
                x, y, w, h = observation["box"]
                if geometry.iou([x, y, x + w, y + h], gold[frame][obj]) >= 0.5:
                    frames.add(frame)
            matches[name, obj] = frames
    pairs = []
    for first, second in itertools.permutations(sorted(tracks), 2):
        common = matches[first, 0] & matches[second, 1]
        pairs.append((len(common), first, second, sorted(common)))
    if not pairs:
        return {"tracks": [], "frames": []}
    _, first, second, frames = max(pairs)
    return {"tracks": [first, second], "frames": frames}


def evaluate(args):
    if (geometry.sha(geometry.candidate.CONFIG) != geometry.FROZEN_BINDING["configSha256"]
            or geometry.sha(Path(geometry.candidate.__file__)) != geometry.FROZEN_BINDING["runtimeSha256"]
            or geometry.sha(Path(geometry.base.__file__)) != geometry.FROZEN_BINDING["baseRuntimeSha256"]
            or geometry.sha(geometry.base.CONFIG) != geometry.BASE_CONFIG_SHA):
        raise ValueError("FROZEN_CANDIDATE_BINDING_MISMATCH")
    if geometry.sha(PACK / "manifest.json") != MANIFEST_SHA or geometry.sha(PACK / "license-admission.json") != LICENSE_SHA:
        raise ValueError("DEVELOPMENT_SOURCE_BINDING_MISMATCH")
    evidence = geometry.open_images_license.verify_local(PACK)
    if IMAGE_ID not in {r["imageId"] for r in evidence["records"]}:
        raise ValueError("SOURCE_LICENSE_NOT_ADMITTED_FOR_LOCAL_EVALUATION")
    sample = next(s for s in json.loads((PACK / "manifest.json").read_text())["samples"] if s["imageId"] == IMAGE_ID)
    targets = geometry.truth(sample)
    if len(targets) != 2:
        raise ValueError("TWO_INDEPENDENT_ANNOTATIONS_REQUIRED")
    geometry.PACK = PACK
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image, ImageOps
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    start = time.monotonic()
    model = geometry.candidate.CappedGroundingDino(args.model_dir)
    with tempfile.TemporaryDirectory(prefix="media-dino-multi-frames-", dir=args.scratch_root) as temp:
        work = Path(temp)
        video, transforms, (sw, sh) = geometry.video_fixture(work, sample, args.ffmpeg, Image, ImageOps)
        pts, time_base, images = geometry.decode_video(work, video, args.ffmpeg, args.ffprobe, Image)
        detections, gold, frames = [], [], []
        for i, image in enumerate(images):
            x, y = transforms[i]
            # Convert independently annotated source boxes to video pixel coordinates.
            gold.append([[x + b[0] * sw, y + b[1] * sh, x + b[2] * sw, y + b[3] * sh] for b in targets])
            predictions = model.predict(image, sample["targetLabel"])
            detections.append([geometry.pixel_box(p["box"], geometry.WIDTH, geometry.HEIGHT) for p in predictions])
            frames.append({"frame": i, "pts": pts[i], "predictions": predictions})
        tracks = geometry.tracker(work, args.java_home, pts, detections)
        matched = match_tracks(tracks, gold)
        return {"schemaVersion": "ghatana.media.dino-multi-object-tracking-probe.v1",
                "qualification": "DEV_ONLY_NOT_PROVIDER_ADMISSION", "passed": len(matched["frames"]) >= 3,
                "criterion": "TWO_DISTINCT_STABLE_TRACKS_IOU_GE_0_5_IN_AT_LEAST_3_OF_4_SHARED_FRAMES",
                "candidateConfigSha256": geometry.sha(geometry.candidate.CONFIG),
                "candidateRuntimeSha256": geometry.sha(Path(geometry.candidate.__file__)),
                "baseRuntimeSha256": geometry.sha(Path(geometry.base.__file__)),
                "manifestSha256": MANIFEST_SHA, "licenseSha256": LICENSE_SHA,
                "probeSha256": geometry.sha(Path(__file__)), "geometryProbeSha256": geometry.sha(Path(geometry.__file__)),
                "bridgeSha256": geometry.sha(geometry.BRIDGE),
                "trackerSourcesSha256": {n: geometry.sha(geometry.TRACKING_SOURCES / n) for n in
                                         ("SourceBox.java", "RegionOfInterest.java", "GreedyIouTracker.java")},
                "source": {"imageId": IMAGE_ID, "sha256": sample["sha256"], "attribution": sample["source"]},
                "videoSha256": geometry.sha(video), "timeBase": str(time_base), "pts": pts,
                "goldPixelXyxy": gold, "frames": frames, "tracks": tracks, "matched": matched,
                "seconds": round(time.monotonic() - start, 3),
                "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--ffmpeg", default="/usr/bin/ffmpeg")
    parser.add_argument("--ffprobe", default="/usr/bin/ffprobe")
    parser.add_argument("--scratch-root", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        parser.error("output already exists")
    result = evaluate(args)
    with args.output.open("x") as out:
        json.dump(result, out, indent=2, allow_nan=False)
        out.write("\n")
    print(json.dumps({k: result[k] for k in ("passed", "seconds", "peakRssKiB", "matched")}))
    sys.exit(0 if result["passed"] else 1)
