"""Offline regression tests for the development source-license generator."""

import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("generate-verified-source-license-catalog.py")
SPEC = importlib.util.spec_from_file_location("generate_verified_source_license_catalog", SCRIPT)
catalog = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(catalog)


class VerifiedSourceCatalogTest(unittest.TestCase):
    def test_regeneration_preserves_exact_catalog_and_manifest_bindings(self):
        expected = catalog.OUTPUT.read_bytes()
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp) / "catalog.json"
            with patch.object(catalog, "OUTPUT", output):
                catalog.main()
            actual = output.read_bytes()
        self.assertEqual(actual, expected)
        document = json.loads(actual)
        self.assertEqual(document["schemaVersion"], 2)
        for item in document["entries"]:
            with self.subTest(entry=item["id"]):
                manifest = catalog.REPO / item["preparationManifestRef"].removeprefix("repo:")
                self.assertEqual(catalog.sha256(manifest), item["preparationManifestSha256"])

    def test_replacement_clip_cannot_inherit_nonhuman_grounding_classification(self):
        with tempfile.TemporaryDirectory() as temp:
            source = Path(temp)
            manifest = json.loads((catalog.J19 / "provenance.json").read_text())
            manifest["preparedInputs"]["losslessReference"]["sha256"] = "0" * 64
            (source / "provenance.json").write_text(json.dumps(manifest))
            (source / "SOURCE_SHA256SUMS").symlink_to(catalog.J19 / "SOURCE_SHA256SUMS")
            with patch.object(catalog, "J19", source):
                with self.assertRaisesRegex(ValueError, "unreviewed J-19 grounding source"):
                    catalog.j19_entries()

    def test_changed_subtitles_cannot_be_bound_to_existing_cross_modal_source(self):
        with tempfile.TemporaryDirectory() as temp:
            source = Path(temp)
            manifest = catalog.J06 / "provenance.json"
            (source / manifest.name).write_bytes(manifest.read_bytes())
            (source / "prepared").symlink_to(catalog.J06 / "prepared", target_is_directory=True)
            (source / "sources").mkdir()
            (source / "sources/TOS-en.srt").write_bytes(b"changed")
            with patch.object(catalog, "J06", source), patch.object(catalog, "REPO", source):
                with self.assertRaisesRegex(ValueError, "source digest mismatch for sources/TOS-en.srt"):
                    catalog.j06_entries()


if __name__ == "__main__":
    unittest.main()
