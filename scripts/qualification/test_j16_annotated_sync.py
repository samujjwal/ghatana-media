import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import wave


spec = importlib.util.spec_from_file_location("j16_annotated_sync", Path(__file__).with_name("measure-j16-annotated-sync.py"))
SYNC = importlib.util.module_from_spec(spec)
spec.loader.exec_module(SYNC)


class AnnotatedSyncTest(unittest.TestCase):
    def test_source_binding_matches_existing_generator_and_pinned_video(self):
        generator_path = Path(__file__).with_name("reanimate-j16-authored-face.py")
        spec = importlib.util.spec_from_file_location("j16_generator", generator_path)
        generator = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(generator)
        source = generator.ROOT / "examples/media-reference-pack/j16-animated-stock-v3"
        manifest = json.loads((source / "manifest.json").read_text())
        self.assertEqual(generator.SOURCE_VIDEO_SHA, manifest["videoSha256"])
        self.assertEqual(generator.SOURCE_VIDEO_SHA, SYNC.sha((source / "source.mp4").read_bytes()))

    def test_v4_source_and_container_provenance_are_exactly_bound(self):
        generator = SYNC.face_generator()
        source = generator.ROOT / "examples/media-reference-pack/j16-animated-stock-v4"
        manifest = json.loads((source / "manifest.json").read_text())
        self.assertEqual(generator.SOURCE_V4_VIDEO_SHA, SYNC.sha((source / "source.mp4").read_bytes()))
        self.assertEqual(generator.SOURCE_V4_PCM_SHA, SYNC.sha((source / "stock-speech.wav").read_bytes()))
        self.assertEqual(generator.CONTAINER_GENERATOR_SHA, manifest["generatorSha256"])
        record = {"sourceVideoSha256": generator.SOURCE_V4_VIDEO_SHA,
                  "sourceSpeechSha256": generator.SOURCE_V4_PCM_SHA,
                  "faceGeneratorSha256": generator.GENERATOR_SHA,
                  "sourceContainerGeneratorSha256": generator.CONTAINER_GENERATOR_SHA}
        SYNC.validate_source_binding(record)
        for field in record:
            with self.subTest(field=field), self.assertRaises(ValueError):
                SYNC.validate_source_binding({**record, field: "unbound"})

    def test_legacy_source_binding_remains_readable(self):
        generator = SYNC.face_generator()
        SYNC.validate_source_binding({"sourceVideoSha256": generator.SOURCE_VIDEO_SHA,
                                      "faceGeneratorSha256": generator.GENERATOR_SHA})

    def reference(self):
        return {"schemaVersion": "ghatana.media.j16.audio-annotations.v1", "videoSha256": "video",
                "pcmSha256": "audio", "sampleRate": 24000, "basis": "INDEPENDENT_AUDIO_OBSERVATION",
                "annotationRef": "external-observation", "intervals": [
                    {"startSample": 0, "endSampleExclusive": 2400, "mouthState": "CLOSED"},
                    {"startSample": 2400, "endSampleExclusive": 4800, "mouthState": "OPEN"}]}

    def test_independently_supplied_intervals_are_bound_and_compared(self):
        intervals = SYNC.reference_intervals(self.reference(), "video", "audio", 4800)
        result = SYNC.compare([0.0, 0.05, 0.1, 0.15], [0, 0, 100, 100], intervals)
        self.assertEqual(result["frameAgreement"], 1.0)
        self.assertEqual(result["annotatedFrames"], 4)
        self.assertEqual(result["transitionLagMillis"], [0.0])
        delayed = SYNC.compare([0.0, 0.05, 0.1, 0.15], [0, 0, 0, 100], intervals)
        self.assertEqual(delayed["transitionLagMillis"], [50.0])
        mismatch = SYNC.compare([0.0, 0.05, 0.1, 0.15], [100, 0, 100, 0], intervals)
        self.assertEqual(mismatch["frameAgreement"], 0.5)
        self.assertEqual(mismatch["unmatchedVisualTransitions"], 2)

    def test_matches_cannot_cross_or_reuse_visual_events(self):
        expected = [(2400, "OPEN", 0), (3600, "CLOSED", 0)]
        reversed_events = [(1200, "CLOSED", 0), (2400, "OPEN", 0)]
        self.assertEqual(SYNC.transition_lags(expected, reversed_events), [0.0])
        self.assertEqual(SYNC.transition_lags(expected, [(2400, "OPEN", 1)]), [])
        self.assertEqual(SYNC.transition_lags(expected, [(8400, "OPEN", 0)]), [250.0])
        self.assertEqual(SYNC.transition_lags(expected, [(8401, "OPEN", 0)]), [])
        self.assertEqual(SYNC.transition_lags(expected + [(4800, "OPEN", 0)], [(4800, "OPEN", 0)]), [0.0])

    def test_nearest_transition_must_not_hide_a_complete_chronological_pairing(self):
        expected = [(6000, "OPEN", 0), (7200, "CLOSED", 0), (8400, "OPEN", 0)]
        observed = [(1200, "OPEN", 0), (3600, "CLOSED", 0), (6000, "OPEN", 0)]
        self.assertEqual(SYNC.transition_lags(expected, observed), [-200.0, -150.0, -100.0])

    def test_unknown_interval_cannot_supply_a_transition_even_between_two_sampled_frames(self):
        intervals = self.reference()["intervals"]
        intervals.append({"startSample": 5000, "endSampleExclusive": 8000, "mouthState": "OPEN"})
        result = SYNC.compare([0, 0.05, 0.10, 0.15, 0.25], [0, 0, 0, 0, 100], intervals)
        self.assertEqual(result["matchedTransitions"], 0)
        self.assertEqual(result["unmatchedAnnotatedTransitions"], 1)
        self.assertEqual(result["unannotatedVisualTransitions"], 1)

    def test_reference_digest_binds_the_bytes_used_and_duplicate_fields_fail(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "annotation.json"
            data = json.dumps(self.reference()).encode() + b"\n"
            path.write_bytes(data)
            record, digest = SYNC.load_json(path)
            path.write_text('{"basis":"x","basis":"y"}')
            self.assertEqual(record, self.reference())
            self.assertEqual(digest, SYNC.sha(data))
            with self.assertRaisesRegex(ValueError, "DUPLICATE_REFERENCE_FIELD"):
                SYNC.load_json(path)

    def test_invalid_frame_origins_or_aperture_measurements_fail(self):
        for times, aperture in (([0.1, 0.15], [0, 1]), ([0, 0.1], [0, float("nan")]),
                                ([0, float("inf")], [0, 1]), ([0, 0.1], [-1, 1])):
            with self.assertRaises(ValueError):
                SYNC.compare(times, aperture, self.reference()["intervals"])

    def test_rejects_unbound_predicted_or_overlapping_annotations(self):
        for key, value in (("videoSha256", "other"), ("pcmSha256", "other"),
                           ("basis", "KOKORO_PREDICTED_TOKEN_DURATIONS"), ("annotationRef", "")):
            reference = self.reference()
            reference[key] = value
            with self.assertRaises(ValueError):
                SYNC.reference_intervals(reference, "video", "audio", 4800)
        reference = self.reference()
        reference["intervals"][1]["startSample"] = 2300
        with self.assertRaises(ValueError):
            SYNC.reference_intervals(reference, "video", "audio", 4800)

    def test_gaps_are_unknown_and_single_state_cannot_measure(self):
        reference = self.reference()
        reference["intervals"][0]["endSampleExclusive"] = 1200
        intervals = SYNC.reference_intervals(reference, "video", "audio", 4800)
        result = SYNC.compare([0.0, 0.05, 0.1, 0.15], [0, 0, 100, 100], intervals)
        self.assertEqual(result["unannotatedFrames"], 1)
        with self.assertRaises(ValueError):
            SYNC.compare([0.0, 0.05], [0, 100], intervals[:1])

    def test_missing_reference_never_claims_sync(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "missing"
            result = SYNC.measure(path, path, path, path, "ffmpeg", "ffprobe")
            self.assertEqual(result["status"], "NOT_ESTABLISHED")
            self.assertEqual(result["visualSyncQualification"], "NOT_ESTABLISHED")

    def test_diagnostic_checks_both_media_clocks_and_never_grants_authority(self):
        # Simulate the decoder boundary here. The fixture has no review authority.
        generator = SYNC.face_generator()
        with tempfile.TemporaryDirectory() as directory:
            video, wav, record, reference = (Path(directory) / name for name in ("clip", "dub", "record", "reference"))
            video.write_bytes(b"decoder fixture")
            pcm = bytes(generator.SAMPLES * 2)
            with wave.open(str(wav), "wb") as audio:
                audio.setparams((1, 2, SYNC.RATE, 0, "NONE", ""))
                audio.writeframes(pcm)
            video_sha = SYNC.sha(video.read_bytes())
            record.write_text(json.dumps({"sourceVideoSha256": generator.SOURCE_VIDEO_SHA,
                "faceGeneratorSha256": generator.GENERATOR_SHA, "sampleRate": SYNC.RATE,
                "framesPerSecond": generator.FPS, "sampleFrames": generator.SAMPLES, "candidateSha256": video_sha,
                "dubWavSha256": SYNC.sha(wav.read_bytes()), "method": "PINNED_VECTOR_FACE_DUB_PCM_COMPRESSED_RMS_APERTURE"}))
            reference.write_text(json.dumps({**self.reference(), "videoSha256": video_sha, "pcmSha256": SYNC.sha(pcm)}))
            streams = [{"codec_type": "video", "width": 640, "height": 360, "start_time": 0,
                        "duration": 6.5, "nb_frames": 130},
                       {"codec_type": "audio", "sample_rate": 24000, "channels": 1, "codec_name": "alac",
                        "start_time": 0, "duration": 6.5}]
            times = [i / 20 for i in range(130)]
            def decode(command, **kwargs):
                data = json.dumps({"streams": streams}).encode() if command[0] == "probe" else pcm
                return SYNC.subprocess.CompletedProcess(command, 0, stdout=data)

            def measure():
                return SYNC.measure(video, wav, record, reference, "decoder", "probe")

            with (patch.object(SYNC.subprocess, "run", side_effect=decode),
                  patch.object(SYNC, "face_generator", return_value=generator),
                  patch.object(SYNC, "load_helper") as module):
                module.return_value.decoded.return_value = (times, [0, 0] + [10] * 128, [])
                result = measure()
                self.assertEqual(result["status"], "DIAGNOSTIC_MEASUREMENT")
                self.assertEqual(result["referenceAuthority"], "NOT_VERIFIED")
                self.assertEqual(result["visualSyncQualification"], "NOT_ESTABLISHED")
                for stream, key, wrong in ((0, "start_time", 0.05), (0, "duration", 6.4),
                                           (1, "duration", "NaN"), (0, "nb_frames", 129)):
                    with patch.dict(streams[stream], {key: wrong}), self.assertRaises(ValueError):
                        measure()
                times[7] += 0.01
                with self.assertRaisesRegex(ValueError, "CANDIDATE_PROVENANCE_MISMATCH"):
                    measure()


if __name__ == "__main__":
    unittest.main()
