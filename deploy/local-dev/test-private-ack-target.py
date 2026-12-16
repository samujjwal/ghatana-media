import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import private_ack_target
import stack


class PrivateAckTargetTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.state = Path(self.temp.name)
        stack._write_private(self.state / "target.json", '{"id":"test-target","tenant":"test-tenant"}')
        stack._save_env(self.state, dict(stack.DELIVERY_RECEIVER_ENV_DEFAULTS))
        self.check = patch.object(stack, "_check_execution_target")
        self.check.start()

    def tearDown(self):
        self.check.stop()
        self.temp.cleanup()

    def test_provision_is_idempotent_and_bound_to_target(self):
        private_ack_target.provision(self.state, self.state)
        first = stack._private_ack_configuration(self.state)
        self.assertEqual(first["tenant"], "test-tenant")
        env = stack._env_values(self.state)
        self.assertNotEqual(env[stack.DELIVERY_RECEIVER_CREDENTIAL_ENV], env[stack.DELIVERY_RECEIVER_ACK_KEY_ENV])
        private_ack_target.provision(self.state, self.state)
        self.assertEqual(stack._env_values(self.state), env)
        stack._write_private(self.state / "target.json", '{"id":"other-target","tenant":"test-tenant"}')
        with self.assertRaises(stack.StackError):
            stack._private_ack_configuration(self.state)

    def test_existing_operator_receiver_is_preserved(self):
        env = stack._env_values(self.state)
        env[stack.DELIVERY_RECEIVER_URL_ENV] = "http://127.0.0.1:18923"
        stack._save_env(self.state, env)
        with self.assertRaises(stack.StackError):
            private_ack_target.provision(self.state, self.state)
        self.assertEqual(stack._env_values(self.state), env)
        self.assertFalse((self.state / "private-ack").exists())


if __name__ == "__main__":
    unittest.main()
