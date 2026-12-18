"""Single-query Grounding DINO with bounded, deterministic overlap suppression."""
import json
import math
from pathlib import Path

from grounding_dino import GroundingDino

ROOT = Path(__file__).resolve().parents[3]
CONFIG = ROOT / "config/qualification/grounding-dino-capped-query.v1.json"


def iou(a, b):
    intersection = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - intersection
    return intersection / union if union > 0 else 0


def select_boxes(predictions, label, threshold, nms_iou, limit):
    if not 0 < threshold < 1 or not 0 < nms_iou < 1 or type(limit) is not int or not 1 <= limit <= 100:
        raise ValueError("INVALID_DETECTION_SELECTION")
    valid = []
    for prediction in predictions:
        box, score = prediction["box"], prediction["score"]
        if (prediction["label"] != label or not math.isfinite(score) or score <= threshold
                or len(box) != 4 or not all(math.isfinite(v) and 0 <= v <= 1 for v in box)
                or box[0] >= box[2] or box[1] >= box[3]):
            continue
        valid.append(prediction)
    retained = []
    for prediction in sorted(valid, key=lambda p: (-p["score"], p["box"])):
        if all(iou(prediction["box"], other["box"]) <= nms_iou for other in retained):
            retained.append(prediction)
            if len(retained) == limit:
                break
    return retained


class CappedGroundingDino:
    def __init__(self, model_dir):
        self.config = json.loads(CONFIG.read_text())
        self.engine = GroundingDino(model_dir)

    def predict(self, image, label):
        c = self.config
        predictions = self.engine.predict(image, [label], c["boxThreshold"])
        return select_boxes(predictions, label, c["boxThreshold"], c["nmsIou"], c["maxResults"])
