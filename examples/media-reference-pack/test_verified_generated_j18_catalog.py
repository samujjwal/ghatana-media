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


class GeneratedJ18CatalogTest(unittest.TestCase):
    def test_exact_sources_have_narrow_scopes_and_truthful_attribution(self):
        generated = catalog.j18_generated_entries()
        installed = json.loads(catalog.OUTPUT.read_text())["entries"]
        self.assertEqual(len(generated), 3)
        for item in generated:
            self.assertEqual([entry for entry in installed if entry["id"] == item["id"]], [item])
            self.assertEqual(item["allowedProcessingPurposes"], catalog.J18_PURPOSES)
            self.assertFalse(item["requiresHumanConsent"])
        self.assertIn("not owner-authored", generated[0]["requiredAttribution"])
        self.assertIn("stock voice", generated[1]["requiredAttribution"])
        transcript = catalog.J18_GENERATED / "stock-narration.txt"
        manifest = json.loads((catalog.J18_GENERATED / "manifest.json").read_text())
        self.assertEqual(transcript.read_bytes(), manifest["speechInterval"]["text"].encode("utf-8"))
        self.assertEqual(generated[2]["preparedArtifactSha256"], catalog.sha256(transcript))

    def test_owner_authorship_cannot_be_claimed_by_the_generated_pack(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            manifest = json.loads((catalog.J18_GENERATED / "manifest.json").read_text())
            manifest["ownerAuthored"] = True
            (root / "manifest.json").write_text(json.dumps(manifest))
            with patch.object(catalog, "J18_GENERATED", root):
                with self.assertRaisesRegex(ValueError, "unexpected J-18 generated creative provenance"):
                    catalog.j18_generated_entries()


if __name__ == "__main__":
    unittest.main()
