import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import os
from unittest.mock import patch

import whisper_tiny
import stack


class TinyOverlayTest(unittest.TestCase):
    def test_stack_accepts_only_target_bound_overlay(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp).resolve()
            env = {"MEDIA_LOCAL_DEV_ROOT": str(state), "MEDIA_WHISPER_TINY_ROOT": str(state / "whisper-tiny")}
            with patch.object(stack, "_env_values", return_value=env), patch.object(
                    whisper_tiny, "verified_overlay", return_value=(["-f", "tiny.yml"], {})) as verified:
                self.assertEqual(stack._whisper_tiny_overrides(state), ["-f", "tiny.yml"])
                verified.assert_called_once_with(state / "whisper-tiny")
                env["MEDIA_WHISPER_TINY_ROOT"] = str(state / "other")
                with self.assertRaises(stack.StackError):
                    stack._whisper_tiny_overrides(state)
                env.pop("MEDIA_WHISPER_TINY_ROOT")
                self.assertEqual(stack._whisper_tiny_overrides(state), [])

    def test_ambient_tiny_root_is_not_inherited_by_compose(self):
        with patch.dict(os.environ, {"MEDIA_WHISPER_TINY_ROOT": "/untrusted"}):
            self.assertNotIn("MEDIA_WHISPER_TINY_ROOT", stack._compose_process_environment())

    def test_small_is_target_bound_and_exclusive(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp).resolve()
            env = {"MEDIA_LOCAL_DEV_ROOT": str(state), "MEDIA_WHISPER_SMALL_ROOT": str(state / "whisper-small")}
            with patch.object(stack, "_env_values", return_value=env), patch.object(
                    whisper_tiny, "verified_overlay", return_value=(["-f", "small.yml"], {})) as verified:
                self.assertEqual(stack._whisper_small_overrides(state), ["-f", "small.yml"])
                verified.assert_called_once_with(state / "whisper-small", "small")
                env["MEDIA_WHISPER_TINY_ROOT"] = str(state / "whisper-tiny")
                with self.assertRaises(stack.StackError):
                    stack._whisper_small_overrides(state)
                env.pop("MEDIA_WHISPER_TINY_ROOT")
                env["MEDIA_WHISPER_SMALL_ROOT"] = str(state / "other")
                with self.assertRaises(stack.StackError):
                    stack._whisper_small_overrides(state)
        with patch.dict(os.environ, {"MEDIA_WHISPER_SMALL_ROOT": "/untrusted"}):
            self.assertNotIn("MEDIA_WHISPER_SMALL_ROOT", stack._compose_process_environment())

    def test_isolated_small_verifies_the_bound_bundle_without_changing_target_selection(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp).resolve()
            env = {"MEDIA_LOCAL_DEV_ROOT": str(state), "MEDIA_WHISPER_TINY_ROOT": str(state / "whisper-tiny")}
            with (patch.object(stack, "_env_values", return_value=env),
                  patch.object(whisper_tiny, "verified_overlay", return_value=(["-f", "small.yml"], {})) as verified):
                self.assertEqual(stack._whisper_small_overrides(state), [])
                self.assertEqual(stack._whisper_small_overrides(state, require_selected=False), ["-f", "small.yml"])
                verified.assert_called_once_with(state / "whisper-small", "small")
                self.assertNotIn("MEDIA_WHISPER_SMALL_ROOT", env)
                env["MEDIA_WHISPER_SMALL_ROOT"] = str(state / "other")
                with self.assertRaises(stack.StackError):
                    stack._whisper_small_overrides(state, require_selected=False)

    def test_small_requires_exact_weights_and_spanish_evidence(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            model = root / "models" / whisper_tiny.SMALL_KEY
            runtime = root / "runtimes/whisper-tiny-v1"
            model.mkdir(parents=True)
            runtime.mkdir(parents=True)
            files = {"ggml-small.bin": b"weights", "LICENSE-openai-whisper.txt": b"openai",
                     "LICENSE-whisper.cpp.txt": b"cpp"}
            for name, data in files.items():
                (model / name).write_bytes(data)
            (runtime / "whisper-cli").write_bytes(b"cli")
            (runtime / "whisper-cli").chmod(0o700)
            sha = lambda data: hashlib.sha256(data).hexdigest()
            pins = dict(whisper_tiny.PINS, OPENAI_LICENSE=sha(b"openai"), CPP_LICENSE=sha(b"cpp"),
                        RUNTIME=sha(b"cli"), RUNTIME_LIBRARIES={}, ABI_NOTICES={})
            manifest = {"modelKey": whisper_tiny.SMALL_KEY, "runtime": {"executableSha256": pins["RUNTIME"],
                        "librarySha256": {}}, "admission": {"productionEligible": False},
                        "verifiedLanguages": ["en", "es"], "languageAdmissions": [
                            {"language": "es", "evidenceSha256": whisper_tiny.SMALL_EVIDENCE}]}
            manifest_path = model / "manifest.json"
            manifest_path.write_text(json.dumps(manifest))
            with patch.object(whisper_tiny, "PINS", pins), patch.object(whisper_tiny, "SMALL_WEIGHTS", sha(b"weights")):
                args, env = whisper_tiny.verified_overlay(root, "small")
                self.assertEqual(args, ["-f", str(whisper_tiny.SMALL_OVERLAY)])
                self.assertEqual(env["MEDIA_WHISPER_SMALL_ROOT"], str(root))
                manifest["languageAdmissions"][0]["evidenceSha256"] = "0" * 64
                manifest_path.write_text(json.dumps(manifest))
                with self.assertRaisesRegex(ValueError, "Spanish"):
                    whisper_tiny.verified_overlay(root, "small")
                (model / "ggml-small.bin").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "pin"):
                    whisper_tiny.verified_overlay(root, "small")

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
