#!/usr/bin/env python3
"""Select a pinned DINO operating point on development data, then run the frozen holdout once."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import resource
import time

import open_images_license

ROOT = Path(__file__).resolve().parents[2]


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


grounding = load_module("florence_grounding", Path(__file__).with_name("evaluate-open-images-vision-grounding.py"))
dino = load_module("grounding_dino", ROOT / "tools/model-runtimes/vision/grounding_dino.py")


def preflight():
    for stage, pack in (("development", grounding.DEVELOPMENT), ("heldout", grounding.HELD_OUT)):
        actual = tuple(dino.digest(pack / name) for name in ("manifest.json", "license-admission.json"))
        if actual != grounding.PINS[stage]:
            raise ValueError("FROZEN_PACK_BINDING_MISMATCH")
        evidence = open_images_license.verify_local(pack)
        manifest = grounding.evaluation.validate_pack(pack)
        if evidence["excluded"] or len(evidence["records"]) != len(manifest["samples"]):
            raise ValueError("UNADMITTED_EVALUATION_IMAGE")
    packs = (grounding.evaluation.PACK, grounding.evaluation.HELD_OUT, grounding.DEVELOPMENT, grounding.HELD_OUT)
    seen = set()
    for pack in packs:
        ids = {sample["imageId"] for sample in grounding.evaluation.validate_pack(pack)["samples"]}
        if ids & seen:
            raise ValueError("EVALUATION_SETS_OVERLAP")
        seen.update(ids)
    dev, held = (json.loads((pack / "manifest.json").read_text())
                 for pack in (grounding.DEVELOPMENT, grounding.HELD_OUT))
    if dev["evaluation"] != held["evaluation"]:
        raise ValueError("EVALUATION_POLICY_MISMATCH")
    return dev, held


def measure(manifest, samples, threshold):
    if len(manifest["samples"]) != len(samples):
        raise ValueError("PREDICTION_COUNT_MISMATCH")
    scored = []
    for source, sample in zip(manifest["samples"], samples):
        if source["imageId"] != sample["imageId"]:
            raise ValueError("PREDICTION_ID_MISMATCH")
        boxes = [item["box"] for item in sample["predictions"]
                 if item["score"] > threshold and item["label"] == source["targetLabel"]]
        counts = grounding.evaluation.score(source["boxes"], boxes, manifest["evaluation"]["iouThreshold"])
        scored.append({"imageId": source["imageId"], "predictions": boxes, **counts})
    return {"samples": scored, **grounding.summarize(scored, manifest["evaluation"])}


def select(manifest, samples, thresholds):
    candidates = []
    for threshold in thresholds:
        metrics = measure(manifest, samples, threshold)
        if metrics["thresholdsMet"]:
            candidates.append((metrics["microRecall"], metrics["microPrecision"], threshold))
    return max(candidates)[2] if candidates else None


def evaluate(model_dir, stage):
    dev, held = preflight()
    pack, manifest = (grounding.DEVELOPMENT, dev) if stage == "development" else (grounding.HELD_OUT, held)
    config = json.loads(dino.CONFIG.read_text())
    classes = dev["selection"]["classes"] + held["selection"]["classes"]
    if config["classVocabulary"] != classes or len(set(classes)) != len(classes):
        raise ValueError("CLASS_SCOPE_MISMATCH")
    binding = {"configSha256": dino.digest(dino.CONFIG), "runtimeSha256": dino.digest(Path(dino.__file__)),
               "runnerSha256": dino.digest(Path(__file__))}
    prior_sha, cutoff = None, None
    if stage == "heldout":
        prior = grounding.DEVELOPMENT / "grounding-dino-result-cpu.json"
        result = json.loads(prior.read_text())
        if (result["binding"] != binding or result["manifestSha256"] != grounding.PINS["development"][0]
                or result["selectedThreshold"] not in config["developmentBoxThresholds"]):
            raise ValueError("DEVELOPMENT_SELECTION_NOT_CURRENT")
        cutoff, prior_sha = result["selectedThreshold"], dino.digest(prior)
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image
    torch.set_num_threads(config["threads"])
    torch.set_num_interop_threads(1)
    engine = dino.GroundingDino(model_dir)
    if stage == "heldout":
        # An interrupted run remains visible and cannot silently be retried on the same holdout.
        with (pack / "grounding-dino-run-started.json").open("x") as marker:
            json.dump({"binding": binding, "developmentResultSha256": prior_sha, "threshold": cutoff}, marker)
            marker.write("\n")
    thresholds = config["developmentBoxThresholds"]
    samples = []
    for sample in manifest["samples"]:
        with Image.open(pack / sample["file"]) as original:
            image = original.convert("RGB")
        start = time.monotonic()
        predictions = engine.predict(image, config["classVocabulary"],
                                     min(thresholds) if stage == "development" else cutoff)
        samples.append({"imageId": sample["imageId"], "targetLabel": sample["targetLabel"],
                        "predictions": predictions, "seconds": round(time.monotonic() - start, 3)})
    if stage == "development":
        cutoff = select(manifest, samples, thresholds)
        measurements = {str(t): measure(manifest, samples, t) for t in thresholds}
    else:
        measurements = {str(cutoff): measure(manifest, samples, cutoff)}
    return {"schemaVersion": "ghatana.media.grounding-dino-evaluation.v1", "stage": stage,
            "binding": binding, "manifestSha256": grounding.PINS[stage][0],
            "licenseEvidenceSha256": grounding.PINS[stage][1], "developmentResultSha256": prior_sha,
            "modelId": config["modelId"], "revision": config["revision"], "fileSetSha256": config["fileSetSha256"],
            "runtimeVersions": config["runtimeVersions"], "device": config["device"], "dtype": config["dtype"],
            "selectedThreshold": cutoff, "samples": samples, "measurements": measurements,
            "classVocabulary": config["classVocabulary"],
            "scope": "FIXED_VOCABULARY_TARGET_ANNOTATIONS_ONLY", "qualification": "DEVELOPMENT_ONLY_NOT_PRODUCTION_QUALIFICATION",
            "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--stage", required=True, choices=("development", "heldout"))
    args = parser.parse_args()
    pack = grounding.DEVELOPMENT if args.stage == "development" else grounding.HELD_OUT
    destination = pack / "grounding-dino-result-cpu.json"
    if destination.exists():
        raise SystemExit("RESULT_ALREADY_EXISTS")
    result = evaluate(args.model_dir, args.stage)
    with destination.open("x") as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write("\n")
    print(json.dumps({"selectedThreshold": result["selectedThreshold"], "measurements": {
        key: {k: v for k, v in value.items() if k != "samples"} for key, value in result["measurements"].items()
    }}))
