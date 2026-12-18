import importlib.util
from pathlib import Path
import tempfile
import unittest

import numpy as np

spec = importlib.util.spec_from_file_location("alignment", Path(__file__).with_name("align-j16-stock-acoustics.py"))
alignment = importlib.util.module_from_spec(spec)
spec.loader.exec_module(alignment)


class StockAcousticAlignmentTest(unittest.TestCase):
    def test_warp_preserves_order_and_detects_unrelated_features(self):
        rng = np.random.default_rng(420)
        reference = rng.normal(size=(100, 13))
        same = alignment.warp(reference, reference)
        self.assertTrue(all(i == j and cost < 1e-6 for i, j, cost in same))
        different = alignment.warp(reference, rng.normal(size=(100, 13)))
        self.assertGreater(np.mean([p[2] for p in different]), alignment.MAX_MEAN_DISTANCE)
        self.assertTrue(all(a[0] < b[0] and a[1] < b[1] for a, b in zip(different, different[1:])))
        with self.assertRaisesRegex(ValueError, "DURATION_RATIO"):
            alignment.warp(reference, reference[:30])

    def test_original_clock_offset_is_preserved(self):
        t = np.arange(alignment.RATE * 2) / alignment.RATE
        source = (0.15 * np.sin(2 * np.pi * (180 * t + 65 * t * t))).astype(np.float32)
        source = np.concatenate((np.zeros(alignment.RATE // 2), source, np.zeros(alignment.RATE // 2)))
        reference = source[alignment.RATE // 2:alignment.RATE // 2 + 2 * alignment.RATE]
        timing = {"spans": [["a", 0, alignment.RATE], ["b", alignment.RATE, 2 * alignment.RATE]],
                  "words": [["a", 0, 1], ["b", 1, 2]]}
        result = alignment.align(reference, source, timing)
        self.assertEqual(result["status"], "DIAGNOSTIC_CORRESPONDENCE")
        self.assertGreaterEqual(result["words"][0]["startSample"], alignment.RATE // 2 - alignment.HOP)
        self.assertLessEqual(abs(result["words"][0]["endSampleExclusive"] - 3 * alignment.RATE // 2), alignment.HOP)
        self.assertEqual(result["words"][0]["endSampleExclusive"], result["words"][1]["startSample"])

    def test_refuses_missing_or_modified_inputs_and_invalid_timing(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "source.wav"
            with self.assertRaisesRegex(ValueError, "PINNED_INPUT_MISMATCH"):
                alignment.require(path, "0" * 64)
            path.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "PINNED_INPUT_MISMATCH"):
                alignment.require(path, "0" * 64)
        audio = np.sin(np.arange(alignment.RATE) * 0.1).astype(np.float32)
        with self.assertRaisesRegex(ValueError, "NO_REFERENCE_PHONEME_TIMING"):
            alignment.align(audio, audio, {"spans": [], "words": []})
        with self.assertRaisesRegex(ValueError, "INVALID_REFERENCE_TIMING"):
            alignment.align(audio, audio, {"spans": [["a", 0, 100]], "words": [["a", 0, 2]]})


if __name__ == "__main__":
    unittest.main()
