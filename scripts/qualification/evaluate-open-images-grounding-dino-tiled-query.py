#!/usr/bin/env python3
"""Evaluate overlapping, source-coordinate DINO tiles plus the saved full-frame development predictions."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import resource
import time

ROOT = Path(__file__).resolve().parents[2]
CONFIG = ROOT / "config/qualification/grounding-dino-tiled-query.v1.json"
SINGLE_RUNNER = Path(__file__).with_name("evaluate-open-images-grounding-dino-single-query.py")
spec = importlib.util.spec_from_file_location("dino_single_query", SINGLE_RUNNER)
single = importlib.util.module_from_spec(spec)
spec.loader.exec_module(single)


def tile_bounds(width, height, overlap):
    if width < 2 or height < 2 or not 0 < overlap < 0.5:
        raise ValueError("INVALID_TILE_GRID")
    dx, dy = round(width * overlap / 2), round(height * overlap / 2)
    xs = ((0, min(width, (width + 1) // 2 + dx)), (max(0, width // 2 - dx), width))
    ys = ((0, min(height, (height + 1) // 2 + dy)), (max(0, height // 2 - dy), height))
    return [(x1, y1, x2, y2) for y1, y2 in ys for x1, x2 in xs]


def project(predictions, bounds, width, height, margin, tile_id):
    x1, y1, x2, y2 = bounds
    if not (0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height and 0 <= margin < 0.5):
        raise ValueError("INVALID_TILE_BOUNDS")
    result = []
    for prediction in predictions:
        a, b, c, d = prediction["box"]
        # A detection cut by an internal crop edge cannot describe the full object.
        if ((x1 > 0 and a <= margin) or (y1 > 0 and b <= margin)
                or (x2 < width and c >= 1 - margin) or (y2 < height and d >= 1 - margin)):
            continue
        box = [(x1 + a * (x2 - x1)) / width, (y1 + b * (y2 - y1)) / height,
               (x1 + c * (x2 - x1)) / width, (y1 + d * (y2 - y1)) / height]
        result.append({**prediction, "box": box, "origin": tile_id})
    return result


def iou(a, b):
    intersection = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    if intersection == 0:
        return 0.0
    area = lambda box: (box[2] - box[0]) * (box[3] - box[1])
    return intersection / (area(a) + area(b) - intersection)


def suppress(predictions, threshold):
    if not 0 < threshold < 1:
        raise ValueError("INVALID_NMS_THRESHOLD")
    retained = []
    for prediction in sorted(predictions, key=lambda p: -p["score"]):
        if not any(prediction["label"] == other["label"] and iou(prediction["box"], other["box"]) > threshold
                   for other in retained):
            retained.append(prediction)
    return retained


def preflight():
    single_config, base, pack, manifest = single.preflight()
    config = json.loads(CONFIG.read_text())
    full_path = pack / "grounding-dino-single-query-result-cpu.json"
    digest = single.scorer.dino.digest
    if (config["schemaVersion"] != "ghatana.media.grounding-dino-tiled-query.v1"
            or config["singleQueryConfigSha256"] != digest(single.CONFIG)
            or config["singleQueryRunnerSha256"] != digest(SINGLE_RUNNER)
            or config["developmentFullFrameResultSha256"] != digest(full_path)
            or config["tileGrid"] != [2, 2]
            or config["developmentBoxThresholds"] != single_config["developmentBoxThresholds"]):
        raise ValueError("TILED_QUERY_BINDING_MISMATCH")
    full = json.loads(full_path.read_text())
    expected = {"configSha256": digest(single.CONFIG), "runnerSha256": digest(SINGLE_RUNNER),
                "baseCandidateSha256": single_config["baseCandidateSha256"], "runtimeSha256": single_config["runtimeSha256"],
                "scoringRunnerSha256": single_config["scoringRunnerSha256"]}
    if (full["stage"] != "development" or full["binding"] != expected
            or full["manifestSha256"] != single.scorer.grounding.PINS["development"][0]
            or len(full["samples"]) != len(manifest["samples"])
            or any(a["imageId"] != b["imageId"] or a["requestedClass"] != b["targetLabel"]
                   for a, b in zip(full["samples"], manifest["samples"]))):
        raise ValueError("FULL_FRAME_RESULT_NOT_CURRENT")
    return config, base, pack, manifest, full


def evaluate(model_dir):
    config, base, pack, manifest, full = preflight()
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image
    torch.set_num_threads(base["threads"])
    torch.set_num_interop_threads(1)
    engine = single.scorer.dino.GroundingDino(model_dir)
    thresholds = config["developmentBoxThresholds"]
    samples = []
    for sample, frame in zip(manifest["samples"], full["samples"]):
        with Image.open(pack / sample["file"]) as original:
            image = original.convert("RGB")
        width, height = image.size
        candidates = [{**p, "origin": "full"} for p in frame["predictions"]]
        tiles = []
        for index, bounds in enumerate(tile_bounds(width, height, config["overlapFraction"])):
            start = time.monotonic()
            predictions = engine.predict(image.crop(bounds), [sample["targetLabel"]], min(thresholds))
            projected = project(predictions, bounds, width, height, config["internalEdgeMargin"], f"tile-{index}")
            tiles.append({"bounds": bounds, "predictions": predictions, "seconds": round(time.monotonic() - start, 3)})
            candidates.extend(projected)
        samples.append({"imageId": sample["imageId"], "requestedClass": sample["targetLabel"],
                        "imageSize": [width, height], "tiles": tiles,
                        "predictions": suppress(candidates, config["nmsIou"])})
    scorer = single.scorer
    measurements = {str(t): scorer.measure(manifest, samples, t) for t in thresholds}
    return {"schemaVersion": "ghatana.media.grounding-dino-tiled-query-result.v1", "stage": "development",
            "binding": {"configSha256": scorer.dino.digest(CONFIG), "runnerSha256": scorer.dino.digest(Path(__file__)),
                        "singleQueryConfigSha256": config["singleQueryConfigSha256"],
                        "singleQueryRunnerSha256": config["singleQueryRunnerSha256"],
                        "developmentFullFrameResultSha256": config["developmentFullFrameResultSha256"]},
            "manifestSha256": scorer.grounding.PINS["development"][0],
            "licenseEvidenceSha256": scorer.grounding.PINS["development"][1], "modelId": base["modelId"],
            "revision": base["revision"], "fileSetSha256": base["fileSetSha256"], "runtimeVersions": base["runtimeVersions"],
            "device": base["device"], "dtype": base["dtype"], "selectedThreshold": scorer.select(manifest, samples, thresholds),
            "samples": samples, "measurements": measurements, "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            "scope": "SINGLE_REQUESTED_CLASS_TARGET_ANNOTATIONS_ONLY", "qualification": "DEVELOPMENT_ONLY_NOT_PRODUCTION_QUALIFICATION"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", required=True, type=Path)
    args = parser.parse_args()
    destination = single.scorer.grounding.DEVELOPMENT / "grounding-dino-tiled-query-result-cpu.json"
    if destination.exists():
        raise SystemExit("RESULT_ALREADY_EXISTS")
    result = evaluate(args.model_dir)
    with destination.open("x") as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write("\n")
    print(json.dumps({"selectedThreshold": result["selectedThreshold"], "measurements": {
        key: {k: v for k, v in value.items() if k != "samples"} for key, value in result["measurements"].items()}}))
