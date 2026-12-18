"""Focused checks for the installed J-05 source preparation boundary."""

import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import prepare_j05_source as j05


class PrepareJ05SourceTest(unittest.TestCase):
    def test_verified_public_catalog_permissions_are_accepted(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            candidate = state / "candidate"
            candidate.mkdir()
            catalog = candidate / "catalog.json"
            catalog.write_text(json.dumps({"entries": [{
                "id": j05.CATALOG_ID, "preparedArtifactSha256": j05.SHA,
                "allowedProcessingPurposes": ["vision.track"],
            }]}))
            catalog.chmod(0o664)
            with (mock.patch.object(j05.stack, "_runtime_selection_path", return_value=candidate),
                  mock.patch.object(j05.stack, "_installed_owner_environment", side_effect=RuntimeError("owner check"))):
                with self.assertRaisesRegex(RuntimeError, "owner check"):
                    j05.prepare(state, "test-owner")


if __name__ == "__main__":
    unittest.main()
