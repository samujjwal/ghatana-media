"""Check local target port and OIDC binding without starting services."""
import importlib.util
import hashlib
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


ROOT = pathlib.Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("local_port_stack", ROOT / "stack.py")
stack = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stack)


class LocalPortBindingTest(unittest.TestCase):
    def test_default_and_isolated_origins(self):
        code = ("import stack; print(stack.MEDIA_PORT, stack.KEYCLOAK_PORT, "
                "stack.SHARED_PORT, stack.S3_PORT, stack.ISSUER)")
        for offset in (0, 10000, 40000):
            with self.subTest(offset=offset):
                env = {**os.environ, "MEDIA_LOCAL_DEV_PORT_OFFSET": str(offset)}
                result = subprocess.run([sys.executable, "-c", code], cwd=ROOT, env=env,
                                        capture_output=True, text=True, check=True)
                self.assertEqual(result.stdout.strip(),
                    f"{18090 + offset} {18180 + offset} {18443 + offset} {19000 + offset} "
                    f"http://127.0.0.1:{18180 + offset}/realms/ghatana-media")

    def test_invalid_offsets_are_rejected(self):
        for offset in ("-1", "040", "40001", "1.2", " 1", ""):
            with self.subTest(offset=offset):
                result = subprocess.run([sys.executable, "-c", "import stack"], cwd=ROOT,
                    env={**os.environ, "MEDIA_LOCAL_DEV_PORT_OFFSET": offset}, capture_output=True)
                self.assertNotEqual(result.returncode, 0)

    def test_binding_rejects_target_port_or_issuer_drift(self):
        env = {name: str(port) for name, port in stack.LOCAL_PORT_ENV.items()}
        env["WORKSPACE_OIDC_ISSUER"] = stack.ISSUER
        target = {"localPortOffset": stack.PORT_OFFSET}
        stack._check_port_binding(target, env)
        with self.assertRaisesRegex(stack.StackError, "offset"):
            stack._check_port_binding({"localPortOffset": stack.PORT_OFFSET + 1}, env)
        with self.assertRaisesRegex(stack.StackError, "port configuration"):
            stack._check_port_binding(target, {**env, "MEDIA_LOCAL_MEDIA_PORT": "1"})
        with self.assertRaisesRegex(stack.StackError, "OIDC issuer"):
            stack._check_port_binding(target, {**env, "WORKSPACE_OIDC_ISSUER": "http://other.test"})

    def test_legacy_defaults_and_shell_interpolation(self):
        with mock.patch.object(stack, "PORT_OFFSET", 0), mock.patch.object(stack, "LOCAL_PORT_ENV", {
            "MEDIA_LOCAL_MEDIA_PORT": 18090, "MEDIA_LOCAL_KEYCLOAK_PORT": 18180,
            "MEDIA_LOCAL_SHARED_PORT": 18443, "MEDIA_LOCAL_S3_PORT": 19000,
        }):
            stack._check_port_binding({}, {})
        with mock.patch.dict(os.environ, {name: "1" for name in stack.LOCAL_PORT_ENV}):
            self.assertTrue(set(stack.LOCAL_PORT_ENV).isdisjoint(stack._compose_process_environment()))
        compose = stack.COMPOSE_FILE.read_text()
        for name, port in stack.LOCAL_PORT_ENV.items():
            self.assertIn(f"${{{name}:-{port}}}", compose)

    def test_image_reuse_pins_new_isolated_target_and_rejects_drift(self):
        images = ["sha256:" + c * 64 for c in "ab"]
        target = {"id": "0123456789abcdef", "composeProject": "media-local-0123456789abcdef",
                  "localPortOffset": 10000, "databaseSystemIdentifier": None}
        tags = {}

        def run(args, **kwargs):
            if args[1:3] == ["image", "tag"]:
                tags[args[4]] = args[3]
                return subprocess.CompletedProcess(args, 0, b"")
            image = args[-1]
            value = image if image in images else tags.get(image)
            return subprocess.CompletedProcess(args, 0 if value else 1, (value or "").encode())

        with tempfile.TemporaryDirectory() as temp, mock.patch.object(stack, "PORT_OFFSET", 10000), \
                mock.patch.object(stack, "_run", side_effect=run):
            state = pathlib.Path(temp)
            stack._write_private(state / "target.json", stack.json.dumps(target))
            self.assertTrue(stack._pin_reused_images(state, images))
            self.assertEqual(stack._load_json(state / "target.json")["reusedImages"], images)
            self.assertEqual(set(tags.values()), set(images))
            self.assertTrue(stack._pin_reused_images(state, None))
            with self.assertRaisesRegex(stack.StackError, "identities differ"):
                stack._pin_reused_images(state, list(reversed(images)))
            tags[next(iter(tags))] = images[1]
            with self.assertRaisesRegex(stack.StackError, "another image"):
                stack._pin_reused_images(state, None)

    def test_image_reuse_refuses_default_or_preexisting_database(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            target = {"id": "0123456789abcdef", "composeProject": "media-local-0123456789abcdef",
                      "localPortOffset": 10000, "databaseSystemIdentifier": "123"}
            stack._write_private(state / "target.json", stack.json.dumps(target))
            with mock.patch.object(stack, "PORT_OFFSET", 10000):
                with self.assertRaisesRegex(stack.StackError, "before initializing"):
                    stack._pin_reused_images(state, ["sha256:" + "a" * 64] * 2)
            with mock.patch.object(stack, "PORT_OFFSET", 0):
                with self.assertRaisesRegex(stack.StackError, "distinct"):
                    stack._pin_reused_images(state, ["sha256:" + "a" * 64] * 2)

    def test_signed_leaf_binds_endpoint_and_database(self):
        with tempfile.TemporaryDirectory() as temp, mock.patch.object(stack, "PORT_OFFSET", 10000):
            state = pathlib.Path(temp)
            (state / "shared-bootstrap").mkdir()
            leaf, public = b"leaf-der", b"public-der"
            payload = stack.json.dumps({"leafCertificateSha256": hashlib.sha256(leaf).hexdigest(),
                                       "serverSystemIdentifier": "123"}).encode()
            stack._write_private(state / "shared-bootstrap/target-binding.json", payload)
            target = {"targetBindingRef": "sha256:" + hashlib.sha256(payload).hexdigest(),
                      "deployerPublicKeySha256": "sha256:" + hashlib.sha256(public).hexdigest(),
                      "databaseSystemIdentifier": "123"}

            def openssl(args):
                if "subjectAltName" in args:
                    return ("DNS:db, URI:" + stack._endpoint_certificate_uri()).encode()
                return public if args[0] == "pkey" else leaf

            with mock.patch.object(stack, "_openssl", side_effect=openssl), mock.patch.object(stack, "_run"):
                stack._check_certificate_port_binding(state, target)
                with self.assertRaisesRegex(stack.StackError, "binding changed"):
                    stack._check_certificate_port_binding(state, {**target, "databaseSystemIdentifier": "456"})
                with mock.patch.object(stack, "PORT_OFFSET", 0):
                    with self.assertRaisesRegex(stack.StackError, "does not bind"):
                        stack._check_certificate_port_binding(state, target)


if __name__ == "__main__":
    unittest.main()
