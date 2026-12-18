#!/usr/bin/env python3
"""Evaluate a single requested class per image on the frozen development pack only."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import resource
import time

ROOT = Path(__file__).resolve().parents[2]
CONFIG = ROOT / "config/qualification/grounding-dino-single-query.v1.json"
SCORER = Path(__file__).with_name("evaluate-open-images-grounding-dino.py")


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


scorer = load_module("grounding_dino_scoring", SCORER)


def preflight():
    config = json.loads(CONFIG.read_text())
    if (config["schemaVersion"] != "ghatana.media.grounding-dino-single-query.v1"
            or config["promptMode"] != "single-requested-class"
            or config["baseCandidateSha256"] != scorer.dino.digest(scorer.dino.CONFIG)
            or config["runtimeSha256"] != scorer.dino.digest(Path(scorer.dino.__file__))
            or config["scoringRunnerSha256"] != scorer.dino.digest(SCORER)):
        raise ValueError("SINGLE_QUERY_BINDING_MISMATCH")
    base = json.loads(scorer.dino.CONFIG.read_text())
    thresholds = config["developmentBoxThresholds"]
    if (not thresholds or sorted(set(thresholds)) != thresholds
            or any(t not in base["developmentBoxThresholds"] for t in thresholds)):
        raise ValueError("INVALID_THRESHOLD_GRID")
    pack = scorer.grounding.DEVELOPMENT
    if tuple(scorer.dino.digest(pack / name) for name in ("manifest.json", "license-admission.json")) != scorer.grounding.PINS["development"]:
        raise ValueError("FROZEN_DEVELOPMENT_BINDING_MISMATCH")
    evidence = scorer.open_images_license.verify_local(pack)
    manifest = scorer.grounding.evaluation.validate_pack(pack)
    if evidence["excluded"] or len(evidence["records"]) != len(manifest["samples"]):
        raise ValueError("UNADMITTED_EVALUATION_IMAGE")
    return config, base, pack, manifest


def evaluate(model_dir):
    config, base, pack, manifest = preflight()
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image
    torch.set_num_threads(base["threads"])
    torch.set_num_interop_threads(1)
    engine = scorer.dino.GroundingDino(model_dir)
    thresholds = config["developmentBoxThresholds"]
    samples = []
    for sample in manifest["samples"]:
        # The operation receives one requested class. The independent annotation is used only for scoring.
        requested_class = sample["targetLabel"]
        if requested_class not in base["classVocabulary"]:
            raise ValueError("UNSUPPORTED_REQUESTED_CLASS")
        with Image.open(pack / sample["file"]) as original:
            image = original.convert("RGB")
        start = time.monotonic()
        predictions = engine.predict(image, [requested_class], min(thresholds))
        samples.append({"imageId": sample["imageId"], "requestedClass": requested_class,
                        "predictions": predictions, "seconds": round(time.monotonic() - start, 3)})
    measurements = {str(t): scorer.measure(manifest, samples, t) for t in thresholds}
    cutoff = scorer.select(manifest, samples, thresholds)
    return {"schemaVersion": "ghatana.media.grounding-dino-single-query-result.v1", "stage": "development",
            "binding": {"configSha256": scorer.dino.digest(CONFIG), "runnerSha256": scorer.dino.digest(Path(__file__)),
                        "baseCandidateSha256": config["baseCandidateSha256"], "runtimeSha256": config["runtimeSha256"],
                        "scoringRunnerSha256": config["scoringRunnerSha256"]},
            "manifestSha256": scorer.grounding.PINS["development"][0],
            "licenseEvidenceSha256": scorer.grounding.PINS["development"][1], "modelId": base["modelId"],
            "revision": base["revision"], "fileSetSha256": base["fileSetSha256"], "runtimeVersions": base["runtimeVersions"],
            "device": base["device"], "dtype": base["dtype"], "selectedThreshold": cutoff, "samples": samples,
            "measurements": measurements, "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            "scope": "SINGLE_REQUESTED_CLASS_TARGET_ANNOTATIONS_ONLY", "qualification": "DEVELOPMENT_ONLY_NOT_PRODUCTION_QUALIFICATION"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", required=True, type=Path)
    args = parser.parse_args()
    destination = scorer.grounding.DEVELOPMENT / "grounding-dino-single-query-result-cpu.json"
    if destination.exists():
        raise SystemExit("RESULT_ALREADY_EXISTS")
    result = evaluate(args.model_dir)
    with destination.open("x") as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write("\n")
    print(json.dumps({"selectedThreshold": result["selectedThreshold"], "measurements": {
        key: {k: v for k, v in value.items() if k != "samples"} for key, value in result["measurements"].items()}}))
