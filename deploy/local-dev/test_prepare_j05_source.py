"""Focused checks for the installed J-05 source preparation boundary."""

import json
from pathlib import Path
import subprocess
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

    def test_preparation_verifies_automatic_product_registration(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            candidate = state / "candidate"
            candidate.mkdir()
            (candidate / "catalog.json").write_text(json.dumps({"entries": [{
                "id": j05.CATALOG_ID, "preparedArtifactSha256": j05.SHA,
                "allowedProcessingPurposes": ["vision.track"],
            }]}))
            def owner_environment(_state, env, _journey, **_kwargs):
                env.update(MEDIA_J05_PRINCIPAL="principal", MEDIA_J05_WORKSPACE="workspace")
            output = json.dumps({"artifactId": "artifact", "artifactVersionId": "version", "sha256": j05.SHA})
            with (mock.patch.object(j05.stack, "_runtime_selection_path", return_value=candidate),
                  mock.patch.object(j05.stack, "_installed_owner_environment", side_effect=owner_environment),
                  mock.patch.object(j05.stack, "_run", return_value=subprocess.CompletedProcess(
                      [], 0, stdout=output.encode())) as run):
                binding = j05.prepare(state, "test-owner")
            self.assertEqual(binding["artifactId"], "artifact")
            self.assertEqual([call.args[0][-1] for call in run.call_args_list], ["--upload", "--verify"])
            self.assertNotIn("MEDIA_J05_REGISTRAR_SECRET_FILE", run.call_args.kwargs["env"])


if __name__ == "__main__":
    unittest.main()
