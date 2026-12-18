import importlib.util
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools/model-runtimes/vision"))
import grounding_dino_capped as capped

spec = importlib.util.spec_from_file_location("capped_evaluation", Path(__file__).with_name(
    "evaluate-open-images-grounding-dino-capped-query.py"))
evaluation = importlib.util.module_from_spec(spec)
spec.loader.exec_module(evaluation)


class CappedQueryTest(unittest.TestCase):
    def test_suppresses_overlap_before_limiting_and_filters_invalid_predictions(self):
        def prediction(box, score, label="lamp"):
            return {"box": box, "score": score, "label": label}
        first = prediction([0, 0, 0.5, 0.5], 0.9)
        second = prediction([0.6, 0.6, 1, 1], 0.7)
        values = [second, prediction([0.01, 0.01, 0.49, 0.49], 0.8), first,
                  prediction([0, 0, 1, 1], 0.99, "other"), prediction([0, 0, 1, 1], float("nan")),
                  prediction([0, 0, 0, 1], 0.99), prediction([0, 0, 1, 1], 0.2)]
        self.assertEqual([first, second], capped.select_boxes(values, "lamp", 0.2, 0.5, 2))
        with self.assertRaises(ValueError):
            capped.select_boxes(values, "lamp", 0.2, 0.5, 0)

    def test_frozen_development_result_meets_both_floors(self):
        config, _, metrics, _ = evaluation.preflight()
        self.assertEqual(2, config["maxResults"])
        self.assertEqual(0.5, metrics["microPrecision"])
        self.assertEqual(0.5, metrics["microRecall"])
        self.assertTrue(metrics["thresholdsMet"])


if __name__ == "__main__":
    unittest.main()
