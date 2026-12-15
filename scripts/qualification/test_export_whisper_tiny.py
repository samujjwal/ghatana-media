"""Offline integrity boundaries for the local Whisper export."""
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import export_whisper_tiny as exporter


class ExportTest(unittest.TestCase):
    def test_checked_snapshot_matches_input_and_rejects_changes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source"
            source.write_bytes(b"input")
            digest = hashlib.sha256(b"input").hexdigest()
            exporter.verify(source, digest, 5, root / "copy")
            self.assertEqual((root / "copy").read_bytes(), b"input")
            with self.assertRaises(ValueError):
                exporter.verify(source, digest, 4)
            source.write_bytes(b"other")
            with self.assertRaisesRegex(ValueError, "pin mismatch"):
                exporter.verify(source, digest, 5, root / "rejected")
            self.assertFalse((root / "rejected").exists())
            (root / "link").symlink_to(source)
            with self.assertRaises(OSError):
                exporter.verify(root / "link", digest, 5)

    def test_private_cache_hit_requires_exact_digest_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(exporter.subprocess, "run") as run:
            root = Path(temp)
            target = root / "ggml-tiny.bin"
            target.write_bytes(b"cache")
            with patch.object(exporter, "OUTPUT", hashlib.sha256(b"cache").hexdigest()):
                self.assertEqual(exporter.export(None, None, None, root), target)
            with self.assertRaisesRegex(ValueError, "pin mismatch"):
                exporter.export(None, None, None, root)
            self.assertEqual(target.read_bytes(), b"cache")
            root.chmod(0o755)
            with self.assertRaisesRegex(ValueError, "owner-only"):
                exporter.export(None, None, None, root)
            run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
