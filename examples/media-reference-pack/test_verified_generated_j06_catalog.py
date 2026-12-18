import importlib.util
import json
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("license_catalog", ROOT / "generate-verified-source-license-catalog.py")
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


class GeneratedJ06CatalogTest(unittest.TestCase):
    def test_exact_generated_source_is_narrowly_scoped(self):
        generated, = catalog.j06_generated_entries()
        installed = json.loads(catalog.OUTPUT.read_text())["entries"]
        self.assertEqual([entry for entry in installed if entry["id"] == generated["id"]], [generated])
        self.assertEqual(generated["allowedProcessingPurposes"], ["grounded-answer"])
        self.assertFalse(generated["requiresHumanConsent"])
        self.assertEqual(generated["licenseId"], "CC0-1.0")
        self.assertTrue(any(entry["id"] == "blender-tears-of-steel-j06-cross-modal-source"
                            and entry["requiresHumanConsent"] for entry in installed))

    def test_recorder_sources_have_separate_exact_scopes(self):
        installed = json.loads(catalog.OUTPUT.read_text())["entries"]
        generated = catalog.j06_recorder_entries()
        self.assertEqual(len(generated), 3)
        for entry in generated:
            self.assertEqual([item for item in installed if item["id"] == entry["id"]], [entry])
            self.assertEqual(entry["allowedProcessingPurposes"], ["media.project.source-asset.attach", "media.recording.render"])
            self.assertFalse(entry["requiresHumanConsent"])
        manifest = json.loads((catalog.J06_GENERATED / "manifest.json").read_text())
        self.assertEqual((catalog.J06_GENERATED / "sources/narration.txt").read_text(),
                         " ".join(scene["speech"] for scene in manifest["scenes"]))


if __name__ == "__main__":
    unittest.main()
