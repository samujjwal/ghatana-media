import hashlib
import importlib.util
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
import wave


def load(name):
    path = Path(__file__).with_name(name)
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


GEN = load("reanimate-j16-authored-face.py")
MEASURE = load("measure-j16-reanimated-activity.py")


def wav(samples, rate=24000):
    out = io.BytesIO()
    with wave.open(out, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(rate)
        audio.writeframes(struct.pack(f"<{len(samples)}h", *samples))
    return out.getvalue()


class ReanimatedFaceTest(unittest.TestCase):
    def test_decoded_activity_lag_detects_shifted_audio_without_wraparound(self):
        visual = MEASURE.load_measurer()
        import random
        rng = random.Random(16)
        mouth = [rng.random() for _ in range(130)]
        times = [i / 20 for i in range(130)]
        aligned = visual.lagged_activity(times, mouth, mouth)
        delayed_audio = [0.0] * 4 + mouth[:-4]
        shifted = visual.lagged_activity(times, mouth, delayed_audio)
        self.assertEqual(aligned["bestLagFrames"], 0)
        self.assertEqual(shifted["bestLagFrames"], -4)
        self.assertEqual(shifted["bestLagMillis"], -200)
        self.assertAlmostEqual(shifted["bestLagCorrelation"], 1.0)
        self.assertLess(shifted["zeroLagCorrelation"], 0.5)
        self.assertEqual(aligned["comparedFrames"], shifted["comparedFrames"])

    def test_lag_measurement_rejects_irregular_or_constant_activity(self):
        visual = MEASURE.load_measurer()
        times = [i / 20 for i in range(130)]
        with self.assertRaises(ValueError):
            visual.lagged_activity(times, [0] * 130, list(range(130)))
        times[10] += 0.01
        with self.assertRaises(ValueError):
            visual.lagged_activity(times, list(range(130)), list(range(130)))

    def test_aperture_uses_each_exact_pcm_window(self):
        samples = [0] * 1200 + [1000] * 1200 + [0] * (156000 - 2400)
        apertures = GEN.apertures(wav(samples))
        self.assertEqual(len(apertures), 130)
        self.assertEqual(apertures[:3], [1, 14, 1])

    def test_rejects_silence_and_inexact_clock(self):
        for data in (wav([0] * 156000), wav([1] * 155999), wav([1] * 156000, 22050)):
            with self.assertRaises(ValueError):
                GEN.apertures(data)

    def test_compression_retains_quieter_articulation(self):
        samples = [250] * 1200 + [1000] * 1200 + [0] * (156000 - 2400)
        self.assertEqual(GEN.apertures(wav(samples))[:3], [7, 14, 1])

    def test_rejects_unpinned_video_and_timing_before_encoding(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source, audio, timing, baseline = (root / name for name in ("source", "audio", "timing", "baseline"))
            source.write_bytes(b"untrusted")
            audio.write_bytes(b"audio")
            timing.write_text("{}")
            baseline.write_bytes(b"baseline")
            with self.assertRaisesRegex(ValueError, "pinned authored"):
                GEN.generate(source, audio, timing, baseline, root / "out", Path("/usr/bin/ffmpeg"))
            self.assertFalse((root / "out").exists())

    def test_measurement_rejects_unbound_provenance_before_decoding(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            baseline, candidate, audio, provenance = (root / name for name in ("baseline", "candidate", "audio", "provenance"))
            for path in (baseline, candidate, audio):
                path.write_bytes(path.name.encode())
            provenance.write_text(json.dumps({"baselineSha256": hashlib.sha256(b"baseline").hexdigest(),
                                              "candidateSha256": "0" * 64}))
            with self.assertRaisesRegex(ValueError, "provenance"):
                MEASURE.measure(baseline, candidate, audio, provenance, Path("/usr/bin/ffmpeg"),
                                Path("/usr/bin/ffprobe"))


if __name__ == "__main__":
    unittest.main()
