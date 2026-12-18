import unittest
import uuid
import hashlib
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

import j03_target


class J03ScopeTest(unittest.TestCase):
    def setUp(self):
        self.prior = {"action": "grant", "tenantId": "media-local", "workspaceId": "workspace",
                      "principalId": "principal", "expiresAt": "2030-01-01T00:00:00Z",
                      "requestId": str(uuid.uuid4()), "expectedRevision": "3", "scopes": ["existing"]}
        self.target = {"targetBindingRef": "sha256:" + "a" * 64}

    def test_exact_scopes_preserve_identity_and_expiry(self):
        request = j03_target.scope_request(self.prior, self.target, str(uuid.uuid4()))
        self.assertEqual(request["expectedRevision"], "4")
        self.assertEqual(request["scopes"], ["existing", *j03_target.SCOPES])
        for key in ("tenantId", "workspaceId", "principalId", "expiresAt"):
            self.assertEqual(request[key], self.prior[key])
        self.assertEqual(self.prior["scopes"], ["existing"])

    def test_invalid_target_or_reused_request_is_rejected(self):
        with self.assertRaises(j03_target.stack.StackError):
            j03_target.scope_request(self.prior, {"targetBindingRef": "wrong"}, str(uuid.uuid4()))
        with self.assertRaises(j03_target.stack.StackError):
            j03_target.scope_request(self.prior, self.target, self.prior["requestId"])

    def test_only_revoke_receives_product_registrar_credential(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "ghatana-shared").mkdir()
            state = root / "state"
            (state / "secrets").mkdir(parents=True)
            suffix = hashlib.sha256(b"owner").hexdigest()[:16]
            binding = {"targetBindingRef": "target", "principal": "principal", "sha256": j03_target.SOURCE_SHA,
                       "artifactId": "artifact", "artifactVersionId": "version"}
            for name, value in (("target.json", {"targetBindingRef": "target"}),
                                (f"j03-stock-binding-{suffix}.json", binding),
                                (f"j03-caption-result-{suffix}.json", binding)):
                path = state / name
                path.write_text(json.dumps(value))
                path.chmod(0o600)
            (state / "secrets/media-product-license-registrar-client-secret").touch(mode=0o600)

            def owner_environment(_state, env, _journey, **_kwargs):
                env.update(MEDIA_J18_OWNER_FILE="owner-file", MEDIA_J18_PRINCIPAL="principal", MEDIA_J18_WORKSPACE="workspace")

            with patch.dict(os.environ, {"MEDIA_LOCAL_DEV_PORT_OFFSET": "12000"}, clear=True), \
                 patch.object(j03_target.stack, "MEDIA_ROOT", root / "ghatana-media"), \
                 patch.object(j03_target.stack, "_installed_owner_environment", side_effect=owner_environment), \
                 patch.object(j03_target.stack, "_run", return_value=SimpleNamespace(stdout=b"{}")) as run:
                j03_target.run(state, "owner", "revoke")
                self.assertEqual(Path(run.call_args.kwargs["env"]["MEDIA_J03_REGISTRAR_SECRET_FILE"]).name,
                                 "media-product-license-registrar-client-secret")
                j03_target.run(state, "owner", "verify")
                self.assertNotIn("MEDIA_J03_REGISTRAR_SECRET_FILE", run.call_args.kwargs["env"])
                self.assertEqual(run.call_args.kwargs["env"]["MEDIA_LOCAL_DEV_PORT_OFFSET"], "12000")


if __name__ == "__main__":
    unittest.main()
