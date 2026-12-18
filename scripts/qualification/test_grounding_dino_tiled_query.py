import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location(
    "tiled_query", Path(__file__).with_name("evaluate-open-images-grounding-dino-tiled-query.py"))
tiled = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tiled)


class TiledQueryTest(unittest.TestCase):
    def test_grid_covers_image_with_overlap(self):
        bounds = tiled.tile_bounds(100, 80, 0.2)
        self.assertEqual(bounds, [(0, 0, 60, 48), (40, 0, 100, 48),
                                  (0, 32, 60, 80), (40, 32, 100, 80)])
        with self.assertRaises(ValueError):
            tiled.tile_bounds(1, 80, 0.2)

    def test_projection_rejects_internal_edges_and_keeps_image_edges(self):
        predictions = [{"box": [0, 0, 0.5, 0.5], "label": "dog", "score": 0.8},
                       {"box": [0.2, 0.2, 0.99, 0.8], "label": "dog", "score": 0.7}]
        projected = tiled.project(predictions, (0, 0, 60, 48), 100, 80, 0.02, "tile-0")
        self.assertEqual(len(projected), 1)
        self.assertEqual(projected[0]["box"], [0, 0, 0.3, 0.3])
        self.assertEqual(projected[0]["origin"], "tile-0")
        with self.assertRaises(ValueError):
            tiled.project(predictions, (0, 0, 101, 48), 100, 80, 0.02, "invalid")

    def test_nms_keeps_highest_score_and_separate_labels(self):
        predictions = [{"box": [0, 0, 1, 1], "label": "dog", "score": 0.5},
                       {"box": [0, 0, 1, 1], "label": "dog", "score": 0.9},
                       {"box": [0, 0, 1, 1], "label": "cat", "score": 0.6}]
        self.assertEqual([p["score"] for p in tiled.suppress(predictions, 0.5)], [0.9, 0.6])
        with self.assertRaises(ValueError):
            tiled.suppress(predictions, 0)

    def test_pinned_full_frame_is_current(self):
        config, _, _, manifest, full = tiled.preflight()
        self.assertEqual(config["nmsIou"], 0.5)
        self.assertEqual(len(manifest["samples"]), len(full["samples"]))
        self.assertEqual(manifest["evaluation"]["minimumMicroPrecision"], 0.5)
        self.assertEqual(manifest["evaluation"]["minimumMicroRecall"], 0.5)


if __name__ == "__main__":
    unittest.main()
