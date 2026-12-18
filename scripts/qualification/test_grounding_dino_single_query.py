import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "single_query", Path(__file__).with_name("evaluate-open-images-grounding-dino-single-query.py"))
candidate = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(candidate)


class SingleQueryTest(unittest.TestCase):
    def test_development_binding_and_original_floors(self):
        config, base, pack, manifest = candidate.preflight()
        self.assertEqual(config["promptMode"], "single-requested-class")
        self.assertEqual(pack.name, "open-images-vision-development-v1")
        self.assertEqual(manifest["evaluation"]["iouThreshold"], 0.5)
        self.assertEqual(manifest["evaluation"]["minimumMicroPrecision"], 0.5)
        self.assertEqual(manifest["evaluation"]["minimumMicroRecall"], 0.5)
        self.assertTrue(all(sample["targetLabel"] in base["classVocabulary"] for sample in manifest["samples"]))

    def test_binding_change_is_rejected(self):
        config = json.loads(candidate.CONFIG.read_text())
        config["runtimeSha256"] = "0" * 64
        with tempfile.TemporaryDirectory() as tmp:
            altered = Path(tmp) / "candidate.json"
            altered.write_text(json.dumps(config))
            with patch.object(candidate, "CONFIG", altered):
                with self.assertRaisesRegex(ValueError, "SINGLE_QUERY_BINDING_MISMATCH"):
                    candidate.preflight()

    def test_joint_floor_and_class_matching(self):
        manifest = {"evaluation": {"iouThreshold": 0.5, "minimumMicroPrecision": 0.5, "minimumMicroRecall": 0.5},
                    "samples": [{"imageId": "a", "targetLabel": "lamp", "boxes": [
                        {"xyxy": [0, 0, 1, 1], "group": False, "inside": False, "depiction": False}]}]}
        samples = [{"imageId": "a", "predictions": [
            {"box": [0, 0, 1, 1], "score": 0.7, "label": "lamp"},
            {"box": [0, 0, 1, 1], "score": 0.8, "label": "dog"}]}]
        self.assertEqual(candidate.scorer.select(manifest, samples, [0.5, 0.75]), 0.5)
        self.assertIsNone(candidate.scorer.select(manifest, samples, [0.75]))


if __name__ == "__main__":
    unittest.main()
