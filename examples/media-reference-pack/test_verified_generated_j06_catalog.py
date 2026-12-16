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


if __name__ == "__main__":
    unittest.main()
