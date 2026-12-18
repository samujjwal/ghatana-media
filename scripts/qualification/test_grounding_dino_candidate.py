import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location(
    "candidate_runtime", ROOT / "tools/model-runtimes/vision/grounding_dino.py")
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)
spec = importlib.util.spec_from_file_location(
    "candidate_evaluation", Path(__file__).with_name("evaluate-open-images-grounding-dino.py"))
evaluation = importlib.util.module_from_spec(spec)
spec.loader.exec_module(evaluation)
spec = importlib.util.spec_from_file_location(
    "candidate_installer", Path(__file__).with_name("prepare-grounding-dino.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


class CandidateTest(unittest.TestCase):
    def test_local_install_verifies_source_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source, destination = root / "source", root / "installed"
            source.mkdir()
            (source / "config.json").write_bytes(b"{}")
            digest = hashlib.sha256(b"{}").hexdigest()
            config = {"files": {"config.json": digest},
                      "fileSetSha256": hashlib.sha256(f"config.json:{digest}\n".encode()).hexdigest()}
            installer.install_local(destination, source, config)
            runtime.verify_model(destination, config)
            with self.assertRaisesRegex(ValueError, "INVALID_DESTINATION"):
                installer.install_local(destination, source, config)
            (source / "config.json").write_bytes(b"tampered")
            with self.assertRaisesRegex(ValueError, "MODEL_FILE_DIGEST_MISMATCH"):
                installer.install_local(root / "other", source, config)
            self.assertFalse((root / "other").exists())

    def test_frozen_packs_and_vocabulary(self):
        dev, held = evaluation.preflight()
        config = json.loads(runtime.CONFIG.read_text())
        self.assertEqual(config["classVocabulary"], dev["selection"]["classes"] + held["selection"]["classes"])
        self.assertEqual(dev["evaluation"]["iouThreshold"], 0.5)
        self.assertEqual(dev["evaluation"]["minimumMicroPrecision"], 0.5)
        self.assertEqual(dev["evaluation"]["minimumMicroRecall"], 0.5)

    def test_file_set_is_exact_and_tampering_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            (path / "config.json").write_bytes(b"{}")
            sha = hashlib.sha256(b"{}").hexdigest()
            config = {"files": {"config.json": sha},
                      "fileSetSha256": hashlib.sha256(f"config.json:{sha}\n".encode()).hexdigest()}
            runtime.verify_model(path, config)
            (path / "config.json").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "MODEL_FILE_DIGEST_MISMATCH"):
                runtime.verify_model(path, config)
            (path / "config.json").write_bytes(b"{}")
            (path / "unlisted.py").write_text("")
            with self.assertRaisesRegex(ValueError, "MODEL_FILE_SET_MISMATCH"):
                runtime.verify_model(path, config)

    def test_selection_requires_both_floors_and_exact_target(self):
        manifest = {"evaluation": {"iouThreshold": 0.5, "minimumMicroPrecision": 0.5, "minimumMicroRecall": 0.5},
                    "samples": [{"imageId": "a", "targetLabel": "lamp", "boxes": [
                        {"xyxy": [0, 0, 1, 1], "group": False, "inside": False, "depiction": False}]}]}
        samples = [{"imageId": "a", "predictions": [
            {"box": [0, 0, 1, 1], "score": 0.7, "label": "lamp"},
            {"box": [0, 0, 1, 1], "score": 0.8, "label": "dog"},
            {"box": [0, 0, 0.2, 0.2], "score": 0.6, "label": "lamp"}]}]
        self.assertEqual(evaluation.select(manifest, samples, [0.5, 0.65, 0.75]), 0.65)
        self.assertIsNone(evaluation.select(manifest, samples, [0.75]))
        samples[0]["imageId"] = "other"
        with self.assertRaisesRegex(ValueError, "PREDICTION_ID_MISMATCH"):
            evaluation.measure(manifest, samples, 0.5)

    def test_invalid_prompt_rejected_before_inference(self):
        candidate = runtime.GroundingDino.__new__(runtime.GroundingDino)
        for labels in ([], ["lamp", "LAMP"], ["lamp. dog"], ["\n"], "lamp"):
            with self.subTest(labels=labels), self.assertRaisesRegex(ValueError, "INVALID_CLASS_LABELS"):
                candidate.predict(None, labels, 0.5)


if __name__ == "__main__":
    unittest.main()
