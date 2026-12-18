"""Offline, pinned Grounding DINO candidate. This does not grant provider admission."""
import hashlib
import json
import math
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[3]
CONFIG = ROOT / "config/qualification/grounding-dino-tiny-candidate.v1.json"


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1 << 20), b""):
            result.update(block)
    return result.hexdigest()


def verify_model(directory, config):
    """Reject substituted weights, tokenizer, configuration, and unlisted files."""
    directory = Path(directory)
    expected = config["files"]
    if directory.is_symlink() or {p.name for p in directory.iterdir()} != set(expected):
        raise ValueError("MODEL_FILE_SET_MISMATCH")
    for name, sha in expected.items():
        path = directory / name
        if path.is_symlink() or not path.is_file() or digest(path) != sha:
            raise ValueError("MODEL_FILE_DIGEST_MISMATCH")
    file_set = hashlib.sha256("".join(f"{k}:{expected[k]}\n" for k in sorted(expected)).encode()).hexdigest()
    if file_set != config["fileSetSha256"]:
        raise ValueError("MODEL_FILE_SET_DIGEST_MISMATCH")


class GroundingDino:
    """One CPU model with bounded images and explicit class vocabulary."""

    def __init__(self, directory, config_path=CONFIG):
        self.config = json.loads(Path(config_path).read_text())
        verify_model(directory, self.config)
        import torch
        import PIL
        import safetensors
        import tokenizers
        import transformers
        versions = {"torch": torch.__version__, "transformers": transformers.__version__,
                    "pillow": PIL.__version__, "tokenizers": tokenizers.__version__,
                    "safetensors": safetensors.__version__}
        if versions != self.config["runtimeVersions"]:
            raise ValueError("RUNTIME_VERSION_MISMATCH")
        from transformers import AutoModelForZeroShotObjectDetection, AutoProcessor
        self.torch = torch
        self.processor = AutoProcessor.from_pretrained(str(directory), local_files_only=True, trust_remote_code=False)
        self.model = AutoModelForZeroShotObjectDetection.from_pretrained(
            str(directory), local_files_only=True, trust_remote_code=False, use_safetensors=True
        ).to(device="cpu", dtype=torch.float32).eval()

    def predict(self, image, labels, box_threshold):
        if (not isinstance(labels, (list, tuple)) or not 1 <= len(labels) <= 32
                or any(not isinstance(label, str) or not re.fullmatch(r"[A-Za-z][A-Za-z0-9 -]{0,63}", label)
                       or label != label.strip() for label in labels)
                or len({label.casefold() for label in labels}) != len(labels)):
            raise ValueError("INVALID_CLASS_LABELS")
        if not 0 < box_threshold < 1:
            raise ValueError("INVALID_BOX_THRESHOLD")
        width, height = image.size
        if width <= 0 or height <= 0 or width * height > self.config["maxImagePixels"]:
            raise ValueError("IMAGE_SIZE_LIMIT")
        vocabulary = {label.casefold(): label for label in labels}
        inputs = self.processor(images=image.convert("RGB"), text=[[label.lower() for label in labels]],
                                return_tensors="pt")
        with self.torch.inference_mode():
            outputs = self.model(**inputs)
        result = self.processor.post_process_grounded_object_detection(
            outputs, input_ids=inputs.input_ids, threshold=box_threshold,
            text_threshold=self.config["textThreshold"], target_sizes=[(height, width)]
        )[0]
        predictions = []
        for bounds, score, phrase in zip(result["boxes"].tolist(), result["scores"].tolist(), result["text_labels"]):
            if not math.isfinite(score) or not phrase.strip():
                continue
            values = [float(bounds[0]) / width, float(bounds[1]) / height,
                      float(bounds[2]) / width, float(bounds[3]) / height]
            if not all(math.isfinite(v) for v in values):
                continue
            x1, y1, x2, y2 = (min(1.0, max(0.0, v)) for v in values)
            if x1 < x2 and y1 < y2:
                label = vocabulary.get(phrase.strip().rstrip(".").strip().casefold())
                predictions.append({"box": [x1, y1, x2, y2], "score": score, "label": label, "phrase": phrase})
        predictions.sort(key=lambda p: (-p["score"], p["box"], p["phrase"]))
        return predictions[:self.config["maxDetections"]]
