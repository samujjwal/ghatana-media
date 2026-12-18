#!/usr/bin/env python3
"""Freeze the capped single-query candidate on development data, then evaluate once."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import resource
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
RUNTIME = ROOT / "tools/model-runtimes/vision"
sys.path.insert(0, str(RUNTIME))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import grounding_dino_capped as capped
import grounding_dino as dino


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


single = load("single_query", Path(__file__).with_name("evaluate-open-images-grounding-dino-single-query.py"))
scorer = single.scorer


def preflight():
    single_config, base, dev_pack, dev = single.preflight()
    config = json.loads(capped.CONFIG.read_text())
    prior_path = dev_pack / "grounding-dino-single-query-result-cpu.json"
    if (config["schemaVersion"] != "ghatana.media.grounding-dino-capped-query.v1"
            or config["promptMode"] != "single-requested-class"
            or config["baseCandidateSha256"] != dino.digest(dino.CONFIG)
            or config["baseRuntimeSha256"] != dino.digest(Path(dino.__file__))
            or config["singleQueryConfigSha256"] != dino.digest(single.CONFIG)
            or config["developmentResultSha256"] != dino.digest(prior_path)
            or config["boxThreshold"] not in single_config["developmentBoxThresholds"]):
        raise ValueError("CAPPED_QUERY_BINDING_MISMATCH")
    prior = json.loads(prior_path.read_text())
    binding = {"configSha256": dino.digest(single.CONFIG), "runnerSha256": dino.digest(Path(single.__file__)),
               "baseCandidateSha256": config["baseCandidateSha256"], "runtimeSha256": config["baseRuntimeSha256"],
               "scoringRunnerSha256": dino.digest(Path(scorer.__file__))}
    if prior["binding"] != binding or prior["manifestSha256"] != scorer.grounding.PINS["development"][0]:
        raise ValueError("DEVELOPMENT_RESULT_NOT_CURRENT")
    selected = []
    for sample in prior["samples"]:
        label = sample["requestedClass"]
        selected.append({"imageId": sample["imageId"], "predictions": capped.select_boxes(
            sample["predictions"], label, config["boxThreshold"], config["nmsIou"], config["maxResults"])})
    metrics = scorer.measure(dev, selected, config["boxThreshold"])
    if not metrics["thresholdsMet"]:
        raise ValueError("DEVELOPMENT_FLOORS_NOT_MET")
    return config, base, metrics, scorer.grounding.HELD_OUT


def evaluate(model_dir):
    config, base, development, pack = preflight()
    marker = pack / "grounding-dino-capped-run-started.json"
    output = pack / "grounding-dino-capped-query-result-cpu.json"
    if marker.exists() or output.exists():
        raise ValueError("HOLDOUT_ALREADY_STARTED")
    manifest = json.loads((pack / "manifest.json").read_text())
    if any(sample["targetLabel"] not in base["classVocabulary"] for sample in manifest["samples"]):
        raise ValueError("UNSUPPORTED_REQUESTED_CLASS")
    binding = {"configSha256": dino.digest(capped.CONFIG), "runnerSha256": dino.digest(Path(__file__)),
               "runtimeSha256": dino.digest(Path(capped.__file__)),
               "baseRuntimeSha256": config["baseRuntimeSha256"], "developmentResultSha256": config["developmentResultSha256"]}
    os.environ["HF_HUB_OFFLINE"] = os.environ["TRANSFORMERS_OFFLINE"] = "1"
    import torch
    from PIL import Image
    torch.set_num_threads(base["threads"])
    torch.set_num_interop_threads(1)
    engine = capped.CappedGroundingDino(model_dir)
    # An interrupted evaluation remains consumed and requires explicit investigation.
    with marker.open("x") as stream:
        json.dump({"binding": binding, "boxThreshold": config["boxThreshold"]}, stream, indent=2)
        stream.write("\n")
    samples = []
    for sample in manifest["samples"]:
        with Image.open(pack / sample["file"]) as original:
            image = original.convert("RGB")
        start = time.monotonic()
        predictions = engine.predict(image, sample["targetLabel"])
        samples.append({"imageId": sample["imageId"], "predictions": predictions,
                        "seconds": round(time.monotonic() - start, 3)})
    measured = scorer.measure(manifest, samples, config["boxThreshold"])
    result = {"schemaVersion": "ghatana.media.grounding-dino-capped-result.v1", "stage": "heldout",
              "binding": binding, "manifestSha256": scorer.grounding.PINS["heldout"][0],
              "licenseEvidenceSha256": scorer.grounding.PINS["heldout"][1], "modelId": base["modelId"],
              "revision": base["revision"], "fileSetSha256": base["fileSetSha256"],
              "runtimeVersions": base["runtimeVersions"], "device": base["device"], "dtype": base["dtype"],
              "development": {k: v for k, v in development.items() if k != "samples"},
              "measurements": measured, "samples": samples,
              "peakRssKiB": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
              "scope": "SINGLE_REQUESTED_CLASS_TARGET_ANNOTATIONS_ONLY",
              "qualification": "HELDOUT_MEASUREMENT_ONLY_NOT_PRODUCTION_QUALIFICATION"}
    with output.open("x") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")
    return {k: v for k, v in measured.items() if k != "samples"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stage", choices=("development", "heldout"), required=True)
    parser.add_argument("--model-dir", type=Path)
    args = parser.parse_args()
    if args.stage == "development":
        _, _, result, _ = preflight()
        print(json.dumps({k: v for k, v in result.items() if k != "samples"}))
    elif args.model_dir is None:
        parser.error("--model-dir is required for heldout evaluation")
    else:
        print(json.dumps(evaluate(args.model_dir)))
