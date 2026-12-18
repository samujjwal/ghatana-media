#!/usr/bin/env python3
"""Evaluate frozen DINO tracking on a separately annotated, locally licensed image derivative."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import resource
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location(
    "multi_object_probe", HERE / "verify-grounding-dino-multi-object-tracking.py")
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)
geometry = probe.geometry
PACK = geometry.ROOT / "examples/media-reference-pack/open-images-vision-followup-heldout-v1"
MANIFEST_SHA = "be89ee2d704d636a0d2f2f89d162727e20308ed753b37a60e08c61473ca5b68a"
LICENSE_SHA = "824543147b9f9a42c0aef6fd9670f16827ef35790a0e8bed73642b315d1a6f43"
IMAGE_ID = "c8df8dacf9b9ba42"
IMAGE_SHA = "e0e251b4c7f66c4399e5b93e7e9014654785622f3acd36adad953734515de3b1"


def evaluate(args):
    if (geometry.sha(geometry.candidate.CONFIG) != geometry.FROZEN_BINDING["configSha256"]
            or geometry.sha(Path(geometry.candidate.__file__)) != geometry.FROZEN_BINDING["runtimeSha256"]
            or geometry.sha(Path(geometry.base.__file__)) != geometry.FROZEN_BINDING["baseRuntimeSha256"]
            or geometry.sha(geometry.base.CONFIG) != geometry.BASE_CONFIG_SHA):
        raise ValueError("FROZEN_CANDIDATE_BINDING_MISMATCH")
    if geometry.sha(PACK / "manifest.json") != MANIFEST_SHA or geometry.sha(PACK / "license-admission.json") != LICENSE_SHA:
        raise ValueError("SOURCE_BINDING_MISMATCH")
    admission = geometry.open_images_license.verify_local(PACK)
    record = next(r for r in admission["records"] if r["imageId"] == IMAGE_ID)
    sample = next(s for s in json.loads((PACK / "manifest.json").read_text())["samples"] if s["imageId"] == IMAGE_ID)
    if record["sha256"] != IMAGE_SHA or sample["targetLabel"] != "train" or len(geometry.truth(sample)) != 1:
        raise ValueError("INDEPENDENT_ANNOTATIONS_MISMATCH")
    if sample["targetLabel"] not in json.loads(geometry.base.CONFIG.read_text())["classVocabulary"]:
        raise ValueError("TARGET_NOT_IN_FROZEN_PROVIDER_VOCABULARY")
    geometry.PACK = PACK
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image, ImageOps
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    started = time.monotonic()
    model = geometry.candidate.CappedGroundingDino(args.model_dir)
    with tempfile.TemporaryDirectory(prefix="media-dino-independent-", dir=args.scratch_root) as temp:
        work = Path(temp)
        video, transforms, (width, height) = geometry.video_fixture(work, sample, args.ffmpeg, Image, ImageOps)
        video_sha = geometry.sha(video)
        pts, time_base, frames = geometry.decode_video(work, video, args.ffmpeg, args.ffprobe, Image)
        gold, detections, predictions = [], [], []
        for i, image in enumerate(frames):
            x, y = transforms[i]
            gold.append([[x + b[0] * width, y + b[1] * height, x + b[2] * width, y + b[3] * height]
                         for b in geometry.truth(sample)])
            found = model.predict(image, sample["targetLabel"])
            predictions.append(found)
            detections.append([geometry.pixel_box(p["box"], geometry.WIDTH, geometry.HEIGHT) for p in found])
        tracks = geometry.tracker(work, args.java_home, pts, detections)
        matched = {"track": None, "frames": []}
        for track, observations in tracks.items():
            frames = []
            for observation in observations:
                i = observation["frame"]
                x, y, w, h = observation["box"]
                gx1, gy1, gx2, gy2 = gold[i][0]
                if geometry.iou([x, y, x + w, y + h], [gx1, gy1, gx2, gy2]) >= 0.5:
                    frames.append(i)
            if len(frames) > len(matched["frames"]):
                matched = {"track": track, "frames": frames}
        return {
            "schemaVersion": "ghatana.media.dino-independent-video-tracking.v1",
            "scope": "LOCAL_EVALUATION_OF_ANNOTATED_STILL_DERIVATIVE_ONLY",
            "passed": len(matched["frames"]) >= 3,
            "criterion": "ONE_STABLE_TRACK_IOU_GE_0_5_IN_AT_LEAST_3_OF_4_FRAMES",
            "candidate": geometry.FROZEN_BINDING, "baseConfigSha256": geometry.BASE_CONFIG_SHA,
            "source": {"imageId": IMAGE_ID, "sha256": IMAGE_SHA, "manifestSha256": MANIFEST_SHA,
                       "licenseEvidenceSha256": LICENSE_SHA, "author": record["author"],
                       "originalPage": record["originalPage"], "license": record["license"],
                       "annotationSource": "Google LLC Open Images validation bounding boxes, CC-BY-4.0",
                       "label": sample["targetLabel"]},
            "scriptSha256": geometry.sha(Path(__file__)), "videoSha256": video_sha,
            "timeBase": str(time_base), "pts": pts, "goldPixelXyxy": gold,
            "predictions": predictions, "tracks": tracks, "matched": matched,
            "seconds": round(time.monotonic() - started, 3),
            "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
        }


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
    with args.output.open("x") as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write("\n")
    print(json.dumps({"passed": result["passed"], "seconds": result["seconds"], "matched": result["matched"]}))
    sys.exit(0 if result["passed"] else 1)
