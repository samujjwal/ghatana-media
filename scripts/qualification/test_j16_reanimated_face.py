import hashlib
import importlib.util
import io
import json
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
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
    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg tools unavailable")
    def test_real_encode_preserves_exact_audio_and_caption_stream(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = GEN.ROOT / "examples/media-reference-pack/j16-animated-stock-v4/source.mp4"
            audio = source.with_name("stock-speech.wav")
            captions = root / "captions.srt"
            captions.write_text("1\n00:00:00,000 --> 00:00:06,500\nSynthetic stock test\n")
            baseline = root / "baseline.mp4"
            ffmpeg = Path(shutil.which("ffmpeg")).resolve()
            subprocess.run([str(ffmpeg), "-nostdin", "-v", "error", "-i", str(source), "-i", str(captions),
                            "-map", "0:v", "-map", "0:a", "-map", "1:s", "-c:v", "copy", "-c:a", "copy",
                            "-c:s", "mov_text", str(baseline)], check=True, timeout=30)
            timing = root / "timing.json"
            timing.write_text(json.dumps({"phoneticTiming": {"trackSha256": GEN.digest(audio.read_bytes())},
                "sourceClock": {"source": {"sha256": GEN.SOURCE_V4_PCM_SHA},
                                "sampleRate": GEN.RATE, "sampleFrames": GEN.SAMPLES}}))
            output = root / "output"
            record = GEN.generate(source, audio, timing, baseline, output, ffmpeg)
            candidate = output / "candidate.mp4"
            GEN.require_baseline_audio(ffmpeg, candidate, audio.read_bytes())
            self.assertEqual(record["candidateSha256"], GEN.digest(candidate.read_bytes()))
            self.assertEqual(json.loads((output / "provenance.json").read_text()), record)
            streams = json.loads(subprocess.run([shutil.which("ffprobe"), "-v", "error", "-show_streams",
                "-of", "json", str(candidate)], check=True, capture_output=True, text=True, timeout=30).stdout)["streams"]
            self.assertEqual({stream["codec_type"] for stream in streams}, {"video", "audio", "subtitle"})

    @unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg unavailable")
    def test_baseline_requires_exact_dub_pcm(self):
        with tempfile.TemporaryDirectory() as tmp:
            baseline = Path(tmp) / "baseline.wav"
            exact = wav([100] * GEN.SAMPLES)
            baseline.write_bytes(exact)
            GEN.require_baseline_audio(Path(shutil.which("ffmpeg")), baseline, exact)
            with self.assertRaisesRegex(ValueError, "baseline audio differs"):
                GEN.require_baseline_audio(Path(shutil.which("ffmpeg")), baseline, wav([101] * GEN.SAMPLES))

    def test_failed_encoder_leaves_no_published_candidate(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            audio, timing, baseline = (root / name for name in ("dub.wav", "timing.json", "baseline.mp4"))
            audio.write_bytes(wav([100] * GEN.SAMPLES))
            baseline.write_bytes(b"baseline")
            timing.write_text(json.dumps({"phoneticTiming": {"trackSha256": GEN.digest(audio.read_bytes())},
                "sourceClock": {"source": {"sha256": GEN.SOURCE_V4_PCM_SHA},
                                "sampleRate": GEN.RATE, "sampleFrames": GEN.SAMPLES}}))
            source = GEN.ROOT / "examples/media-reference-pack/j16-animated-stock-v4/source.mp4"
            def run(command, **kwargs):
                if command[-1] == "-":
                    return SimpleNamespace(stdout=struct.pack(f"<{GEN.SAMPLES}h", *([100] * GEN.SAMPLES)))
                Path(command[-1]).write_bytes(b"partial encode")
                raise GEN.subprocess.CalledProcessError(1, command)
            with patch.object(GEN.subprocess, "run", side_effect=run), patch.object(GEN, "apertures", return_value=[]):
                with self.assertRaises(GEN.subprocess.CalledProcessError):
                    GEN.generate(source, audio, timing, baseline, root / "out", Path("/usr/bin/ffmpeg"))
            self.assertEqual(list((root / "out").iterdir()), [])

    @unittest.skipUnless(shutil.which("ffprobe") and shutil.which("ffmpeg"), "FFmpeg tools unavailable")
    def test_pinned_face_has_contiguous_audio_under_all_activity_paths(self):
        source = GEN.ROOT / "examples/media-reference-pack/j16-animated-stock-v4/source.mp4"
        self.assertEqual(GEN.digest(source.read_bytes()), GEN.SOURCE_V4_VIDEO_SHA)
        visual = MEASURE.load_measurer()
        times, aperture, energy = visual.decoded(source, "ffmpeg", "ffprobe")
        self.assertEqual((len(times), len(aperture), len(energy)), (130, 130, 130))
        self.assertEqual(times, [i / 20 for i in range(130)])
        self.assertGreater(max(energy), 0)

    def test_raw_audio_duration_cannot_conceal_a_gap_overlap_or_tail_loss(self):
        visual = MEASURE.load_measurer()
        stream = {"time_base": "1/24000", "start_pts": 0, "duration_ts": 2400, "duration": "0.1"}
        frames = [{"pts": i, "duration": 800, "nb_samples": 800} for i in (0, 800, 1600)]
        self.assertEqual(visual.require_audio_continuity(stream, frames), 2400)
        for key, value in (("pts", 799), ("pts", 801), ("pts", 800.0),
                           ("nb_samples", 799), ("duration", 801)):
            with patch.dict(frames[1], {key: value}), self.assertRaises(ValueError):
                visual.require_audio_continuity(stream, frames)
        for key, value in (("time_base", "1/16000"), ("start_pts", 1), ("duration_ts", 2401)):
            with patch.dict(stream, {key: value}), self.assertRaises(ValueError):
                visual.require_audio_continuity(stream, frames)
        with self.assertRaisesRegex(ValueError, "incomplete"):
            visual.require_audio_continuity(stream, frames[:-1])

    def test_decoded_path_checks_audio_before_observing_pixels(self):
        visual = MEASURE.load_measurer()
        streams = [
            {"codec_type": "video", "start_time": 0, "duration": "0.1"},
            {"codec_type": "audio", "start_time": 0, "duration": "0.1", "time_base": "1/24000",
             "start_pts": 0, "duration_ts": 2400, "sample_rate": "24000", "channels": 1}]
        frames = [{"pts": 0, "duration": 1200, "nb_samples": 1200},
                  {"pts": 1201, "duration": 1200, "nb_samples": 1200}]
        with patch.object(visual, "run", side_effect=[json.dumps({"streams": streams}),
                                                    json.dumps({"frames": frames})]) as run:
            with self.assertRaisesRegex(ValueError, "discontinuous"):
                visual.decoded("clip", "ffmpeg", "ffprobe")
            self.assertEqual([call.args[0][0] for call in run.call_args_list], ["ffprobe", "ffprobe"])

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
