import importlib.util
import io
import json
from pathlib import Path
import shutil
import unittest
from unittest.mock import patch

import numpy as np

spec = importlib.util.spec_from_file_location("j06_alignment", Path(__file__).with_name("measure-j06-cue-alignment.py"))
alignment = importlib.util.module_from_spec(spec)
spec.loader.exec_module(alignment)


def probe():
    video = {"codec_name": "h264", "time_base": "1/12288", "width": 640, "height": 360,
             "duration_ts": 184320, "start_pts": 0}
    audio = {"codec_name": "aac", "time_base": "1/24000", "sample_rate": "24000", "channels": 1,
             "duration_ts": 360000, "start_pts": 0}
    frames = [{"media_type": "video", "pts": i * 512, "duration": 512} for i in range(360)]
    frames.extend({"media_type": "audio", "pts": start, "duration": min(1024, 360000 - start),
                   "nb_samples": 1024} for start in range(0, 360000, 1024))
    return {"streams": [video, audio], "frames": frames}


class CueAlignmentTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg tools unavailable")
    def test_exact_catalogued_aac_and_all_decoded_frames(self):
        result = alignment.measure()
        self.assertEqual(result["videoSha256"], "7c8b7066110f514a359a542e7747ffaeb66542e965281f3fad1599a9ee8b2e08")
        self.assertEqual(result["groundingQualification"], "NOT_ESTABLISHED")
        self.assertEqual(result["spokenWordAccuracy"], "NOT_MEASURED")
        self.assertEqual((result["videoFrames"], result["audioSamples"], result["terminalPaddingSamples"]),
                         (360, 360000, 448))
        self.assertEqual([(cue["firstOverlappingFrame"], cue["endFrameExclusive"]) for cue in result["cues"]],
                         [(6, 54), (126, 177), (246, 304)])
        self.assertEqual((result["speechSampleRate"], result["speechSamples"]), (16000, 240000))
        self.assertEqual([(cue["speechStartSample"], cue["speechEndSampleExclusive"]) for cue in result["cues"]],
                         [(4000, 36000), (84000, 118000), (164000, 202400)])
        for cue in result["cues"]:
            self.assertEqual(cue["sceneFramesCompared"], 120)
            self.assertEqual(cue["lagSamples"], 0)
            self.assertEqual(cue["speechLagSamples"], 0)
            self.assertLessEqual(cue["maximumBoxEdgeErrorPixels"], 7)
            self.assertGreater(cue["normalizedCorrelation"], 0.99)

    def test_catalog_missing_or_different_purpose_cannot_reach_decoder(self):
        for entries in ([], [{"id": "media-verified-generated-j06-grounded-v1",
                              "allowedProcessingPurposes": ["media.recording.render"]}]):
            with patch.object(Path, "read_bytes", return_value=json.dumps({"entries": entries}).encode()):
                with patch.object(alignment.subprocess, "run") as process, self.assertRaisesRegex(
                        ValueError, "CATALOG_BINDING_MISMATCH"):
                    alignment.measure()
                process.assert_not_called()

    def test_missing_or_reordered_frames_and_unproven_padding_are_refused(self):
        original = probe()
        self.assertEqual(alignment.check_clock(original), 448)
        for index, field, value in ((0, "pts", 1), (89, "pts", 90 * 512), (200, "duration", 511),
                                    (360, "pts", -1024), (361, "duration", 1010),
                                    (-1, "nb_samples", 2048), (-1, "duration", 1024)):
            with self.subTest(index=index, field=field):
                with patch.dict(original["frames"][index], {field: value}), self.assertRaises(ValueError):
                    alignment.check_clock(original)
        for index in (35, 359, 680, -1):
            broken = probe()
            del broken["frames"][index]
            with self.assertRaises(ValueError):
                alignment.check_clock(broken)

    def test_linear_search_finds_subframe_offsets_at_both_ends_and_ignores_gain(self):
        template = np.array([1, 3, -5, 9, -2, 1, -3])
        for offset in (0, 1, 250, 1931):
            samples = np.zeros(1931 + len(template))
            samples[offset:offset + len(template)] = 3 * template
            start, score = alignment.locate_cue(template, samples)
            self.assertEqual(start, offset)
            self.assertAlmostEqual(score, 1)

    def test_silent_empty_and_duplicate_audio_are_ambiguous(self):
        template = [1, -1, 2, 4]
        for cue, samples in (([], template), (template, [0] * 40), ([0] * 4, template),
                             (template, template * 2), (template, template[:-1])):
            with self.assertRaises(ValueError):
                alignment.locate_cue(cue, samples)

    def test_child_clock_detects_one_sample_slip_even_at_the_same_total_length(self):
        pcm = np.array([0, 0, 0, 5, 2, 4, 9, 7, 3], dtype=np.int16)
        speech = np.zeros(alignment.SPEECH_SAMPLES)
        speech[2:6] = [5, 3, 9, 5]
        self.assertEqual(alignment.check_speech_cue(pcm, 3, 9, speech)["speechLagSamples"], 0)
        with self.assertRaisesRegex(ValueError, "SPEECH_CUE_DISPLACED"):
            alignment.check_speech_cue(pcm, 3, 9, np.roll(speech, 1))
        for start, end, samples in ((1, 9, speech), (3, 8, speech), (3, 9, speech[:-1])):
            with self.assertRaisesRegex(ValueError, "SPEECH_CLOCK_MISMATCH"):
                alignment.check_speech_cue(pcm, start, end, samples)

    def test_single_sample_shift_and_reordered_audio_fail_before_frame_comparison(self):
        _, scenes, _, pcm = alignment.reference()
        reordered = pcm.copy()
        reordered[:120000], reordered[120000:240000] = pcm[120000:240000], pcm[:120000]
        for signal in (np.roll(pcm, -1), np.roll(pcm, 1), reordered):
            with self.assertRaisesRegex(ValueError, "CUE_DISPLACED"):
                alignment.compare(scenes, pcm, signal, io.BytesIO())

    def test_truncated_region_or_missing_shape_never_reduces_denominator(self):
        _, scenes, _, pcm = alignment.reference()
        with self.assertRaisesRegex(ValueError, "INCOMPLETE_SOURCE"):
            alignment.compare(scenes[:-1], pcm, pcm, io.BytesIO())
        with self.assertRaisesRegex(ValueError, "FRAME_MISSING"):
            alignment.compare(scenes, pcm, pcm, io.BytesIO(b"partial frame"))
        with self.assertRaisesRegex(ValueError, "MISSING_REGION"):
            alignment.compare(scenes, pcm, pcm, io.BytesIO(bytes(alignment.FRAME_BYTES)))
        scenes[0]["frameBoxesXyxy"].pop()
        with self.assertRaisesRegex(ValueError, "SCENE_BINDING_MISMATCH"):
            alignment.compare(scenes, pcm, pcm, io.BytesIO())


if __name__ == "__main__":
    unittest.main()
