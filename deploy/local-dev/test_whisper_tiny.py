import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import whisper_tiny


class TinyOverlayTest(unittest.TestCase):
    def test_only_exact_private_bundle_can_be_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            model = root / "models/whisper-tiny-multilingual"
            runtime = root / "runtimes/whisper-tiny-v1"
            model.mkdir(parents=True)
            runtime.mkdir(parents=True)
            model_files = {"ggml-tiny.bin": b"weights", "LICENSE-openai-whisper.txt": b"openai",
                           "LICENSE-whisper.cpp.txt": b"cpp"}
            runtime_files = {"whisper-cli": b"cli", "libfixture.so.1": b"library"}
            for directory, files in ((model, model_files), (runtime, runtime_files)):
                for name, data in files.items():
                    (directory / name).write_bytes(data)
            (runtime / "whisper-cli").chmod(0o700)
            sha = lambda data: hashlib.sha256(data).hexdigest()
            pins = dict(whisper_tiny.PINS, WEIGHTS=sha(b"weights"), OPENAI_LICENSE=sha(b"openai"),
                        CPP_LICENSE=sha(b"cpp"), RUNTIME=sha(b"cli"), RUNTIME_LIBRARIES={"libfixture.so.1": sha(b"library")},
                        ABI_NOTICES={})
            (model / "manifest.json").write_text(json.dumps({"modelKey": pins["MODEL_KEY"],
                "runtime": {"executableSha256": pins["RUNTIME"], "librarySha256": pins["RUNTIME_LIBRARIES"]},
                "admission": {"productionEligible": False}}))
            with patch.object(whisper_tiny, "PINS", pins):
                args, env = whisper_tiny.verified_overlay(root)
                self.assertEqual(args, ["-f", str(whisper_tiny.OVERLAY)])
                self.assertEqual(env["MEDIA_WHISPER_TINY_ROOT"], str(root))
                (runtime / "libfixture.so.1").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "pin"):
                    whisper_tiny.verified_overlay(root)
                (runtime / "libfixture.so.1").unlink()
                (runtime / "libfixture.so.1").symlink_to(model / "ggml-tiny.bin")
                with self.assertRaisesRegex(ValueError, "pin"):
                    whisper_tiny.verified_overlay(root)
                root.chmod(0o755)
                with self.assertRaisesRegex(ValueError, "owner-only"):
                    whisper_tiny.verified_overlay(root)


if __name__ == "__main__":
    unittest.main()
