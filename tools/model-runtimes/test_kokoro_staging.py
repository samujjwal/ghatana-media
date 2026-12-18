"""Focused tests for disposable Kokoro staging without installing a model."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from kokoro_staging import stage_kokoro


class KokoroStagingTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.repo = Path(self.temporary.name) / "repo"
        self.shared = Path(self.temporary.name) / "shared"
        self.repo.mkdir()
        self.source = self.shared / "models/kokoro-82m"
        self.source.mkdir(parents=True)
        (self.shared / "runtimes").mkdir()
        (self.source / "weights").write_bytes(b"model")
        self.manifest = {
            "files": [{"path": "weights", "role": "WEIGHTS", "sha256": "digest"}],
            "modelKey": "kokoro", "modality": "TEXT_TO_SPEECH", "modelId": "kokoro",
            "source": {"url": "source", "revision": "revision"},
            "license": {"spdx": "Apache-2.0", "licenseSourceUrl": "license"},
            "attribution": {"notice": "notice", "noticeRequired": False},
            "runtime": {"name": "kokoro", "version": "1"},
            "voiceCloning": "NOT_SUPPORTED", "verifiedLanguages": ["es"],
            "languageAdmissions": [{"language": "es", "evidencePath": "evidence.json"}],
            "ownerDecision": {"decision": "existing"},
        }
        self.write_manifest()

    def write_manifest(self):
        (self.source / "manifest.json").write_text(json.dumps(self.manifest))

    def generate(self, command, *, check):
        self.assertTrue(check)
        self.assertIn("--runtime-worker", command)
        self.assertIn("--language-admission", command)
        output = Path(command[command.index("--out") + 1])
        output.write_text(json.dumps(self.manifest))

    def test_links_and_cleans_on_exit(self):
        with patch("kokoro_staging.subprocess.run", side_effect=self.generate):
            with stage_kokoro(self.repo, self.shared) as root:
                self.assertTrue((root / "models/kokoro-82m/weights").samefile(self.source / "weights"))
                self.assertTrue((root / "runtimes").is_symlink())
            self.assertFalse(root.exists())
        self.assertEqual((self.source / "weights").read_bytes(), b"model")

    def test_manifest_mismatch_cleans_without_yielding(self):
        def mismatch(command, *, check):
            self.generate(command, check=check)
            output = Path(command[command.index("--out") + 1])
            output.write_text(json.dumps(dict(self.manifest, ownerDecision={"decision": "changed"})))

        with patch("kokoro_staging.subprocess.run", side_effect=mismatch):
            with self.assertRaisesRegex(ValueError, "ownerDecision"):
                with stage_kokoro(self.repo, self.shared):
                    self.fail("unverified manifest was yielded")
        self.assertEqual(list(self.repo.iterdir()), [])

    def test_rejects_unsafe_file_before_generation(self):
        (self.source / "linked").symlink_to(self.source / "weights")
        self.manifest["files"][0]["path"] = "linked"
        self.write_manifest()
        with patch("kokoro_staging.subprocess.run") as generate:
            with self.assertRaisesRegex(ValueError, "unsafe model file path"):
                with stage_kokoro(self.repo, self.shared):
                    self.fail("unsafe file was yielded")
            generate.assert_not_called()
        self.assertEqual(list(self.repo.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
