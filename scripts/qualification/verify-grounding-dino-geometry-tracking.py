#!/usr/bin/env python3
"""DEV-only geometry and source-PTS tracking probe for the frozen capped candidate.

Uses the separately licensed pilot images, never the follow-up holdout. The video
is a deterministic translated derivative of the attributed bicycle image. It
runs the production Java tracker and ROI value objects without Gradle. This is
not provider admission or a new precision/recall qualification.
"""
import argparse
from fractions import Fraction
import hashlib
import json
import os
from pathlib import Path
import resource
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / "examples/media-reference-pack/open-images-vision-pilot-v1"
MANIFEST_SHA = "a12923ad74d81b4ee12624b68f351b6cd80bf561e08a97cb852f42b1a7449791"
LICENSE_SHA = "86971076f4bbd58f9c06d19090b0862f502b000c3245f52ad7ce659dc7b5a68a"
FROZEN_BINDING = {
    "configSha256": "e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875",
    "runtimeSha256": "17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453",
    "baseRuntimeSha256": "ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766",
}
BASE_CONFIG_SHA = "ca042ddae92977b2c0af258459f40cf968c19d05ee654127578200fdf4bb7bb0"
IMAGE_IDS = ("02d3d8579d152a67", "06070528d72660ea")
VIDEO_ID = IMAGE_IDS[1]
PTS_SECONDS = (Fraction(0), Fraction(1, 25), Fraction(4, 25), Fraction(6, 25))
WIDTH, HEIGHT = 640, 480
TRACKING_SOURCES = ROOT / "modules/vision/vision-service/src/main/java/com/ghatana/audio/video/vision/tracking"
BRIDGE = Path(__file__).with_name("VisionGeometryTrackingProbe.java")
sys.path.insert(0, str(ROOT / "tools/model-runtimes/vision"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import grounding_dino_capped as candidate
import grounding_dino as base
import open_images_license


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(command, data=None, timeout=120):
    return subprocess.run([str(v) for v in command], input=data, text=True, capture_output=True,
                          check=True, timeout=timeout).stdout


def preflight():
    if (sha(candidate.CONFIG) != FROZEN_BINDING["configSha256"]
            or sha(Path(candidate.__file__)) != FROZEN_BINDING["runtimeSha256"]
            or sha(Path(base.__file__)) != FROZEN_BINDING["baseRuntimeSha256"]
            or sha(base.CONFIG) != BASE_CONFIG_SHA):
        raise ValueError("FROZEN_CANDIDATE_BINDING_MISMATCH")
    if sha(PACK / "manifest.json") != MANIFEST_SHA or sha(PACK / "license-admission.json") != LICENSE_SHA:
        raise ValueError("PILOT_SOURCE_BINDING_MISMATCH")
    evidence = open_images_license.verify_local(PACK)
    admitted = {r["imageId"] for r in evidence["records"]}
    samples = {s["imageId"]: s for s in json.loads((PACK / "manifest.json").read_text())["samples"]}
    if not set(IMAGE_IDS) <= admitted:
        raise ValueError("SOURCE_LICENSE_NOT_ADMITTED_FOR_LOCAL_EVALUATION")
    return {key: samples[key] for key in IMAGE_IDS}


def truth(sample):
    return [b["xyxy"] for b in sample["boxes"] if not any(b[k] for k in ("group", "inside", "depiction"))]


def iou(a, b):
    return candidate.iou(a, b)


def pixel_box(box, width, height):
    x1, y1, x2, y2 = box
    return [x1 * width, y1 * height, (x2 - x1) * width, (y2 - y1) * height]


def video_fixture(work, sample, ffmpeg, image_module, ops):
    # The source image remains intact. Each frame translates the same licensed raster.
    with image_module.open(PACK / sample["file"]) as image:
        scaled = ops.contain(image.convert("RGB"), (600, 420))
    transforms = [(12 + 6 * i, 20 + 2 * i) for i in range(4)]
    for i, (x, y) in enumerate(transforms):
        canvas = image_module.new("RGB", (WIDTH, HEIGHT), (24, 24, 24))
        canvas.paste(scaled, (x, y))
        canvas.save(work / f"source-{i}.png")
    lines = []
    durations = ("0.04", "0.12", "0.08", "0.16")
    for i, duration in enumerate(durations):
        lines += [f"file 'source-{i}.png'", f"duration {duration}"]
    lines += ["file 'source-3.png'"]
    (work / "frames.txt").write_text("\n".join(lines) + "\n")
    video = work / "translated.mp4"
    run([ffmpeg, "-nostdin", "-v", "error", "-f", "concat", "-safe", "0", "-i", work / "frames.txt",
         "-frames:v", "4", "-fps_mode", "vfr", "-c:v", "libx264", "-threads", "1", "-pix_fmt", "yuv420p",
         "-video_track_timescale", "1000", "-y", video])
    return video, transforms, scaled.size


def decode_video(work, video, ffmpeg, ffprobe, image_module):
    probe = json.loads(run([ffprobe, "-v", "error", "-select_streams", "v:0", "-show_entries",
                            "stream=width,height,time_base:frame=pts", "-of", "json", video]))
    stream = probe["streams"][0]
    if (stream["width"], stream["height"]) != (WIDTH, HEIGHT):
        raise ValueError("VIDEO_GEOMETRY_MISMATCH")
    time_base = Fraction(stream["time_base"])
    pts = [int(f["pts"]) for f in probe["frames"]]
    if tuple(p * time_base for p in pts) != PTS_SECONDS:
        raise ValueError(f"SOURCE_PTS_MISMATCH: {pts} * {time_base}")
    run([ffmpeg, "-nostdin", "-v", "error", "-i", video, "-fps_mode", "passthrough", "-threads", "1",
         "-y", work / "decoded-%02d.png"])
    images = []
    for i in range(4):
        with image_module.open(work / f"decoded-{i + 1:02d}.png") as image:
            images.append(image.convert("RGB"))
    return pts, time_base, images


def tracker(work, java_home, pts, detections):
    classes = work / "classes"
    classes.mkdir()
    run([java_home / "bin/javac", "-d", classes, TRACKING_SOURCES / "SourceBox.java",
         TRACKING_SOURCES / "RegionOfInterest.java", TRACKING_SOURCES / "GreedyIouTracker.java", BRIDGE])
    lines = []
    for i, boxes in enumerate(detections):
        packed = ";".join(",".join(str(n) for n in box) for box in boxes)
        lines.append(f"{i}\t{pts[i]}\t{packed}")
    output = run([java_home / "bin/java", "-cp", classes, "VisionGeometryTrackingProbe"], "\n".join(lines) + "\n")
    rows = output.splitlines()
    if not rows or rows[0] != "ROI_OK":
        raise ValueError("ROI_CHECK_FAILED")
    tracks = {}
    for row in rows[1:]:
        name, frame, stamp, *box = row.split("\t")
        frame, stamp = int(frame), int(stamp)
        if stamp != pts[frame] or len(box) != 4:
            raise ValueError("TRACK_PTS_MISMATCH")
        tracks.setdefault(name, []).append({"frame": frame, "pts": stamp, "box": list(map(float, box))})
    return tracks


def evaluate(args):
    samples = preflight()
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image, ImageOps
    torch.set_num_threads(base_config()["threads"])
    torch.set_num_interop_threads(1)
    start = time.monotonic()
    model = candidate.CappedGroundingDino(args.model_dir)
    image_results = []
    with tempfile.TemporaryDirectory(prefix="media-dino-geometry-", dir=args.scratch_root) as temp:
        work = Path(temp)
        for key, sample in samples.items():
            with Image.open(PACK / sample["file"]) as source:
                image = source.convert("RGB")
            predictions = model.predict(image, sample["targetLabel"])
            overlaps = [iou(p["box"], t) for p in predictions for t in truth(sample)]
            image_results.append({"imageId": key, "label": sample["targetLabel"], "size": image.size,
                                  "predictions": predictions, "bestIou": max(overlaps, default=0)})
        sample = samples[VIDEO_ID]
        video, transforms, scaled_size = video_fixture(work, sample, args.ffmpeg, Image, ImageOps)
        pts, time_base, images = decode_video(work, video, args.ffmpeg, args.ffprobe, Image)
        main = max(truth(sample), key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))
        frame_results, detections, gold = [], [], []
        for i, image in enumerate(images):
            x, y = transforms[i]
            sw, sh = scaled_size
            target = [(x + main[0] * sw) / WIDTH, (y + main[1] * sh) / HEIGHT,
                      (x + main[2] * sw) / WIDTH, (y + main[3] * sh) / HEIGHT]
            predictions = model.predict(image, sample["targetLabel"])
            boxes = [pixel_box(p["box"], WIDTH, HEIGHT) for p in predictions]
            detections.append(boxes)
            gold.append(pixel_box(target, WIDTH, HEIGHT))
            frame_results.append({"frame": i, "pts": pts[i], "predictions": predictions,
                                  "bestIou": max((iou(p["box"], target) for p in predictions), default=0)})
        tracks = tracker(work, args.java_home, pts, detections)
        # Score each actual track against the independently transformed principal annotation.
        coverage = {}
        for name, observations in tracks.items():
            matches = []
            for observation in observations:
                i = observation["frame"]
                x, y, w, h = observation["box"]
                gx, gy, gw, gh = gold[i]
                overlap = iou([x, y, x + w, y + h], [gx, gy, gx + gw, gy + gh])
                if overlap >= 0.5:
                    matches.append(i)
            coverage[name] = matches
        best_track = max(coverage.values(), key=len, default=[])
        passed = all(r["bestIou"] >= 0.5 for r in image_results) and len(best_track) >= 3
        report = {"schemaVersion": "ghatana.media.dino-geometry-tracking-probe.v1",
                  "qualification": "DEV_ONLY_GEOMETRY_MEASUREMENT_NOT_PROVIDER_ADMISSION",
                  "passed": passed, "candidateConfigSha256": sha(candidate.CONFIG),
                  "candidateRuntimeSha256": sha(Path(candidate.__file__)), "baseRuntimeSha256": sha(Path(base.__file__)),
                  "pilotManifestSha256": MANIFEST_SHA, "pilotLicenseSha256": LICENSE_SHA,
                  "probeSha256": sha(Path(__file__)), "bridgeSha256": sha(BRIDGE),
                  "trackerSourcesSha256": {n: sha(TRACKING_SOURCES / n) for n in
                                            ("SourceBox.java", "RegionOfInterest.java", "GreedyIouTracker.java")},
                  "sources": [{"imageId": k, "sha256": s["sha256"], "attribution": s["source"]}
                              for k, s in samples.items()],
                  "video": {"sourceImageId": VIDEO_ID, "sha256": sha(video), "timeBase": str(time_base),
                            "pts": pts, "transformation": "CC-BY-2.0 image resized and translated on a dark canvas",
                            "frames": frame_results, "tracks": tracks, "matchedFramesByTrack": coverage},
                  "images": image_results, "roi": "PRODUCTION_VALUE_OBJECT_MALFORMED_AND_BOUNDS_CHECKS_PASSED",
                  "seconds": round(time.monotonic() - start, 3),
                  "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}
    return report


def base_config():
    return json.loads(base.CONFIG.read_text())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--ffmpeg", default="/usr/bin/ffmpeg")
    parser.add_argument("--ffprobe", default="/usr/bin/ffprobe")
    parser.add_argument("--scratch-root", type=Path)
    parser.add_argument("--output", type=Path, required=True, help="New JSON result file, never overwritten")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("output already exists")
    result = evaluate(args)
    with args.output.open("x") as out:
        json.dump(result, out, indent=2, allow_nan=False)
        out.write("\n")
    print(json.dumps({k: result[k] for k in ("passed", "seconds", "peakRssKiB")}))
    sys.exit(0 if result["passed"] else 1)
