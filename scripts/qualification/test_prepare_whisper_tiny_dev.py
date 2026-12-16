"""Checks for private, immutable Tiny DEV installation preparation."""
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("prepare", Path(__file__).with_name("prepare-whisper-tiny-dev.py"))
prepare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prepare)


class TinyPreparationTest(unittest.TestCase):
    def test_rejects_unpinned_inputs_and_public_root(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            binary = root / "binary"
            binary.write_bytes(b"untrusted")
            binary.chmod(0o700)
            with self.assertRaisesRegex(ValueError, "pinned digest"):
                prepare.prepare(root, binary, binary, binary, binary)
            root.chmod(0o755)
            with self.assertRaisesRegex(ValueError, "owner-only"):
                prepare.prepare(root, binary, binary, binary, binary)

    def test_manifest_preserves_scope_and_never_replaces_existing_install(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            inputs = [root / name for name in ("weights", "binary", "openai", "cpp")]
            for path in inputs:
                path.write_bytes(path.name.encode())
            inputs[1].chmod(0o700)
            pins = [hashlib.sha256(path.read_bytes()).hexdigest() for path in inputs]
            library = root / "libfixture.so.1"
            library.write_bytes(b"library")
            libraries = {library.name: hashlib.sha256(library.read_bytes()).hexdigest()}
            with patch.multiple(prepare, WEIGHTS=pins[0], RUNTIME=pins[1],
                                OPENAI_LICENSE=pins[2], CPP_LICENSE=pins[3], RUNTIME_LIBRARIES=libraries, ABI_NOTICES={}):
                target = prepare.prepare(root, *inputs)
                manifest = json.loads((target / "manifest.json").read_text())
                self.assertFalse(manifest["admission"]["productionEligible"])
                self.assertEqual(manifest["verifiedLanguages"], ["en"])
                self.assertEqual(manifest["provenance"]["qualification"], "NOT_QUALIFIED")
                self.assertEqual(manifest["provenance"]["pilotObservationScope"], "HISTORICAL_PINNED_ARTIFACT_ONLY")
                self.assertEqual(manifest["provenance"]["currentHostQualification"], "NOT_RUN")
                self.assertEqual(manifest["runtime"]["executableSha256"], pins[1])
                self.assertEqual(manifest["runtime"]["librarySha256"], libraries)
                self.assertEqual((root / "runtimes/whisper-tiny-v1" / library.name).read_bytes(), b"library")
                with self.assertRaisesRegex(ValueError, "already exists"):
                    prepare.prepare(root, *inputs)

    def test_rejects_changed_runtime_library_before_installation(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source"
            source.write_bytes(b"input")
            source.chmod(0o700)
            (root / "libfixture.so.1").write_bytes(b"changed")
            pin = hashlib.sha256(source.read_bytes()).hexdigest()
            with patch.multiple(prepare, WEIGHTS=pin, RUNTIME=pin, OPENAI_LICENSE=pin, CPP_LICENSE=pin,
                                RUNTIME_LIBRARIES={"libfixture.so.1": "0" * 64}):
                with self.assertRaisesRegex(ValueError, "runtime library"):
                    prepare.prepare(root, source, source, source, source)
            self.assertFalse((root / "models").exists())


if __name__ == "__main__":
    unittest.main()
