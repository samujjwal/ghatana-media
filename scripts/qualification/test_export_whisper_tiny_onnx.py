"""Fast, model-free tests for the review-only ONNX export boundary."""
import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().with_name("export_whisper_tiny_onnx.py")
SPEC = importlib.util.spec_from_file_location("whisper_export", SCRIPT)
EXPORT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(EXPORT)


class PinnedInputTest(unittest.TestCase):
    def test_matching_bytes_are_used(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input"
            path.write_bytes(b"example")
            pin = hashlib.sha256(b"example").hexdigest()
            self.assertEqual(EXPORT.pinned_bytes(path, pin, 20), b"example")

    def test_changed_or_oversized_input_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input"
            path.write_bytes(b"example")
            pin = hashlib.sha256(b"example").hexdigest()
            with self.assertRaises(ValueError):
                EXPORT.pinned_bytes(path, "0" * 64, 20)
            with self.assertRaises(ValueError):
                EXPORT.pinned_bytes(path, pin, 3)

    def test_symlink_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input"
            path.write_bytes(b"example")
            link = Path(directory) / "link"
            link.symlink_to(path)
            with self.assertRaises(OSError):
                EXPORT.pinned_bytes(link, hashlib.sha256(b"example").hexdigest(), 20)

    def test_catalog_remains_review_only(self):
        model, tokenizer, mel = EXPORT.pins()
        self.assertEqual(model["status"], "REVIEW_ONLY")
        self.assertEqual(model["proposedUse"], "LOCAL_EVALUATION")
        self.assertEqual(len(tokenizer), 64)
        self.assertEqual(len(mel), 64)


if __name__ == "__main__":
    unittest.main()
