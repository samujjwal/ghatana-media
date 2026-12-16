import pathlib
import unittest
from unittest.mock import patch

import transcode_cli_faults as faults


class TranscodeCliFaultTest(unittest.TestCase):
    def test_cancel_role_refuses_a_different_identity(self):
        with patch.object(faults.stack, "_load_json", side_effect=[{"targetBindingRef": "target"}, {"subject": "other"}]), \
             patch.object(faults.stack, "_keycloak_admin_token") as admin:
            with self.assertRaises(faults.stack.StackError):
                faults.cancel_role(pathlib.Path("/unused"), {"subject": "subject", "targetBindingRef": "target"}, True)
            admin.assert_not_called()

    def test_role_readback_rejects_ambiguous_media_roles_without_mutation(self):
        roles = [{"name": "media:job:read"}, {"name": "media:job:read"}, {"name": "default-roles"}]
        with patch.object(faults, "_role_mapping", return_value=("admin", "endpoint", roles)), \
             patch.object(faults.stack, "_api_json") as api:
            with self.assertRaisesRegex(faults.stack.StackError, "ambiguous"):
                faults.source_media_roles(pathlib.Path("/unused"), {})
            api.assert_not_called()

    def test_inspection_requires_a_different_media_process(self):
        with patch.object(faults.stack, "_check_execution_target"), \
             patch.object(faults.stack, "_verify_installed_dispatch", return_value={"media": "same"}), \
             patch.object(faults.stack, "_load_json", side_effect=[{"container": "same"}, {"jobId": "job"}]), \
             patch.object(faults.t, "destination_identity") as identity:
            with self.assertRaisesRegex(faults.stack.StackError, "restart"):
                faults.inspect_after_restart(pathlib.Path("/unused"), pathlib.Path("/unused"))
            identity.assert_not_called()


if __name__ == "__main__":
    unittest.main()
