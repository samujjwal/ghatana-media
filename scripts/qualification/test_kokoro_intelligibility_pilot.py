import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
import wave

spec = importlib.util.spec_from_file_location("pilot", Path(__file__).with_name("kokoro-intelligibility-pilot.py"))
pilot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pilot)


class StockVoicePilotTest(unittest.TestCase):
    def test_frozen_held_out_is_distinct_and_rejects_edits(self):
        held_out = pilot.load_held_out()
        self.assertEqual(len(held_out["references"]), 12)
        self.assertFalse(set(map(pilot.normalize, pilot.TEXTS)) &
                         {pilot.normalize(item["text"]) for item in held_out["references"]})
        with tempfile.TemporaryDirectory() as temporary:
            changed = Path(temporary) / "changed.json"
            changed.write_text(pilot.HELD_OUT_PATH.read_text(encoding="utf-8") + " ", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "frozen"):
                pilot.load_held_out(changed)

    def test_development_checks_require_complete_finite_measurements(self):
        held_out = pilot.load_held_out()
        score = {"clipCount": 12, "wer": 0.15, "cer": 0.10}
        good = {"durationSeconds": 0.5, "rms": 0.001, "clippedSamples": 0,
                "synthesisSeconds": 120, "recognitionSeconds": 120}
        measurements = [dict(good) for _ in range(12)]
        self.assertEqual(pilot.evaluate_development(score, measurements, held_out)["result"], "PASS")
        self.assertEqual(pilot.evaluate_development(score, measurements[:-1], held_out)["result"], "FAIL")
        for field, value, check in (
            ("durationSeconds", 30.01, "pcmDuration"), ("rms", 0, "pcmRms"),
            ("clippedSamples", 1, "clipping"), ("synthesisSeconds", float("nan"), "synthesisTime"),
            ("recognitionSeconds", None, "recognitionTime"),
        ):
            with self.subTest(field=field):
                altered = [dict(good) for _ in range(12)]
                altered[0][field] = value
                result = pilot.evaluate_development(score, altered, held_out)
                self.assertFalse(result["checks"][check])
                self.assertEqual(result["result"], "FAIL")
        for field, value in (("wer", 0.151), ("cer", 0.101), ("wer", float("inf"))):
            with self.subTest(field=field, value=value):
                result = pilot.evaluate_development(dict(score, **{field: value}), measurements, held_out)
                self.assertFalse(result["checks"][field])

    def test_normalizes_reference_without_changing_word_order(self):
        self.assertEqual(pilot.normalize("  Turn LEFT, then don't stop! "), "turn left then don't stop")
        self.assertEqual(len(set(pilot.TEXTS)), len(pilot.TEXTS))

    def test_measures_pcm_and_rejects_silence_and_wrong_format(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "audio.wav"

            def write(rate, samples):
                with wave.open(str(path), "wb") as audio:
                    audio.setparams((1, 2, rate, 0, "NONE", "not compressed"))
                    audio.writeframes(struct.pack("<" + "h" * len(samples), *samples))

            write(24000, [0, 32767, -32768, 1])
            result = pilot.pcm_measurement(path)
            self.assertEqual(result["clippedSamples"], 2)
            self.assertEqual(result["peak"], 32768)
            self.assertEqual(len(result["sha256"]), 64)
            write(24000, [0, 0])
            with self.assertRaisesRegex(ValueError, "silent"):
                pilot.pcm_measurement(path)
            write(16000, [1, 2])
            with self.assertRaisesRegex(ValueError, "PCM16"):
                pilot.pcm_measurement(path)


if __name__ == "__main__":
    unittest.main()
