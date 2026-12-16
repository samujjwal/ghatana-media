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
