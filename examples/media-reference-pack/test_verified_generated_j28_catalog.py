import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("license_catalog", ROOT / "generate-verified-source-license-catalog.py")
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


class GeneratedJ28CatalogTest(unittest.TestCase):
    def test_exact_spherical_source_is_narrowly_scoped(self):
        generated, = catalog.j28_generated_entries()
        installed = json.loads(catalog.OUTPUT.read_text())["entries"]
        self.assertEqual([entry for entry in installed if entry["id"] == generated["id"]], [generated])
        self.assertEqual(generated["allowedProcessingPurposes"], ["media.spatial.export", "media.interactive.demo"])
        self.assertEqual(generated["licenseId"], "CC0-1.0")
        self.assertFalse(generated["requiresHumanConsent"])

    def test_changed_generator_cannot_inherit_license(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "manifest.json").write_bytes((catalog.J28_GENERATED / "manifest.json").read_bytes())
            (root / "prepared").symlink_to(catalog.J28_GENERATED / "prepared", target_is_directory=True)
            (root / "prepare.py").write_text("changed")
            with patch.object(catalog, "J28_GENERATED", root), patch.object(catalog, "REPO", root):
                with self.assertRaisesRegex(ValueError, "source digest mismatch"):
                    catalog.j28_generated_entries()


if __name__ == "__main__":
    unittest.main()
