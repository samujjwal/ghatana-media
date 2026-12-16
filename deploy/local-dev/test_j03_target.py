import unittest
import uuid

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


if __name__ == "__main__":
    unittest.main()
