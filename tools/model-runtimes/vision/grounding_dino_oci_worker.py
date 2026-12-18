#!/usr/bin/env python3
"""One-request DEV-only offline OCI worker. No service admission or quality equivalence is implied."""

import contextlib
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE))
from grounding_dino_sidecar import CONFIG, CAPPED_CONFIG, apply_resource_limits, decode_image, validate_request, verify_pins

MAX_REQUEST = 44 * 1024 * 1024
MAX_RESPONSE = 16 * 1024
CPU_TORCH = "2.15.0+cpu"


def request_from_bytes(raw, vocabulary):
    if not raw or len(raw) > MAX_REQUEST:
        raise ValueError("REQUEST_SIZE")
    request = json.loads(raw)
    label = validate_request(request, vocabulary)
    return decode_image(request["imageBase64"]), label


def run(raw, model):
    verify_pins()
    base = json.loads(CONFIG.read_text())
    capped = json.loads(CAPPED_CONFIG.read_text())
    apply_resource_limits()
    image, label = request_from_bytes(raw, base["classVocabulary"])
    os.environ["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
    # The CPU wheel is a distinct runtime. Preserve the frozen model and detection
    # settings and change only the expected torch build in this DEV projection.
    base["runtimeVersions"] = dict(base["runtimeVersions"], torch=CPU_TORCH)
    from grounding_dino import GroundingDino
    from grounding_dino_capped import select_boxes
    with tempfile.TemporaryDirectory(prefix="dino-config-") as scratch:
        config = Path(scratch) / "runtime.json"
        config.write_text(json.dumps(base))
        engine = GroundingDino(model, config_path=config)
        import torch
        import torchvision
        if torchvision.__version__ != "0.29.2+cpu":
            raise ValueError("TORCHVISION_VERSION_MISMATCH")
        torch.set_num_threads(2)
        predictions = engine.predict(image, [label], capped["boxThreshold"])
        boxes = select_boxes(predictions, label, capped["boxThreshold"], capped["nmsIou"], capped["maxResults"])
    return {"status": "OK", "scope": "DEV_ONLY_OCI_CPU", "modelId": base["modelId"],
            "revision": base["revision"], "fileSetSha256": base["fileSetSha256"],
            "runtimeTorch": CPU_TORCH, "runtimeTorchvision": "0.29.2+cpu",
            "workerSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
            "imageSize": {"width": image.width, "height": image.height}, "results": {"detect": boxes}}


def main():
    try:
        raw = sys.stdin.buffer.read(MAX_REQUEST + 1)
        # Third-party model code may print diagnostics. Keep the protocol on stdout.
        with contextlib.redirect_stdout(sys.stderr):
            result = run(raw, Path("/model"))
        response = json.dumps(result, separators=(",", ":"), allow_nan=False).encode()
        if len(response) > MAX_RESPONSE:
            raise ValueError("RESPONSE_SIZE")
    except Exception:
        sys.stdout.write('{"status":"FAILED","error":"WORKER_REJECTED"}\n')
        return 1
    sys.stdout.buffer.write(response + b"\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
