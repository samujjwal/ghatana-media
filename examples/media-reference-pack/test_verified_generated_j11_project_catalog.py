import importlib.util
import json
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("license_catalog", ROOT / "generate-verified-source-license-catalog.py")
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


class ProjectTrackedCatalogTest(unittest.TestCase):
    def test_project_source_has_distinct_exact_scoped_identity(self):
        original, = catalog.j11_generated_entries()
        project, = catalog.j11_project_entries()
        installed = json.loads(catalog.OUTPUT.read_text())["entries"]
        self.assertIn(original, installed)
        self.assertIn(project, installed)
        self.assertNotEqual(original["preparedArtifactSha256"], project["preparedArtifactSha256"])
        self.assertNotIn("media.project.source-asset.attach", original["allowedProcessingPurposes"])
        self.assertIn("media.project.source-asset.attach", project["allowedProcessingPurposes"])
        self.assertEqual(project["licenseId"], "CC0-1.0")
        self.assertFalse(project["requiresHumanConsent"])


if __name__ == "__main__":
    unittest.main()
