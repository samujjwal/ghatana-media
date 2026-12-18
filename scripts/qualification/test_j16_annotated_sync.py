import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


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


if __name__ == "__main__":
    unittest.main()
