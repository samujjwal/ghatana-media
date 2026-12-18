"""Offline tests for the opt-in DEV DINO Compose boundary."""

import importlib.util
import json
import os
import pathlib
import subprocess
import tempfile
import unittest
from unittest import mock


spec = importlib.util.spec_from_file_location("dino_local_stack", pathlib.Path(__file__).with_name("stack.py"))
stack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stack)
IMAGE = "sha256:" + "a" * 64


def result(output):
    return subprocess.CompletedProcess([], 0, stdout=output.encode())


class DinoSidecarTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.home = pathlib.Path(self.temp.name).resolve()
        self.home_patch = mock.patch.object(pathlib.Path, "home", return_value=self.home)
        self.home_patch.start()
        self.addCleanup(self.home_patch.stop)
        self.state = self.home / "target"
        self.state.mkdir()
        self.root = self.home / ".local/share/ghatana-media"
        model = self.root / "models/grounding-dino-tiny"
        model.mkdir(parents=True)
        candidate = json.loads((stack.MEDIA_ROOT / "config/qualification/grounding-dino-tiny-candidate.v1.json").read_text())
        for name in candidate["files"]:
            (model / name).touch()
        (self.root / "runtimes/vision-venv/lib/python3.12/site-packages").mkdir(parents=True)
        self.env = {
            "MEDIA_LOCAL_DEV_ROOT": str(self.state),
            "MEDIA_DEV_GROUNDING_DINO_SIDECAR_ENABLED": "true",
            "MEDIA_DEV_GROUNDING_DINO_SIDECAR_IMAGE": IMAGE,
            "MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS": "table",
        }

    def test_configuration_is_opt_in_and_token_is_private_per_target(self):
        self.assertIsNone(stack._dino_sidecar_configuration(self.state, {}))
        with mock.patch.object(stack, "_run", return_value=result(f"{IMAGE} linux amd64")):
            config = stack._dino_sidecar_configuration(self.state, self.env)
            self.assertEqual(config, {"DINO_DEV_ROOT": str(self.root), "DINO_DEV_IMAGE": IMAGE,
                                      "DINO_DEV_TARGET": "table"})
            token = self.state / "secrets/grounding-dino-token"
            original = token.read_bytes()
            self.assertRegex(original, rb"^[0-9a-f]{64}$")
            self.assertEqual(token.stat().st_mode & 0o777, 0o600)
            stack._dino_sidecar_configuration(self.state, self.env)
            self.assertEqual(token.read_bytes(), original)
            other = self.home / "other"
            other.mkdir()
            stack._dino_sidecar_configuration(other, {**self.env, "MEDIA_LOCAL_DEV_ROOT": str(other)})
            self.assertNotEqual((other / "secrets/grounding-dino-token").read_bytes(), original)

    def test_rejects_invalid_target_image_broker_and_unsafe_token(self):
        for change in ({"MEDIA_LOCAL_DEV_ROOT": "/wrong"},
                       {"MEDIA_DEV_GROUNDING_DINO_SIDECAR_IMAGE": "mutable:latest"},
                       {"MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS": "unknown"},
                       {"MEDIA_DEV_GROUNDING_DINO_BROKER_SOCKET": "/run/broker.sock"},
                       {"MEDIA_DEV_GROUNDING_DINO_SIDECAR_ENABLED": "yes"}):
            with self.subTest(change=change), self.assertRaises(stack.StackError):
                stack._dino_sidecar_configuration(self.state, {**self.env, **change})
        with mock.patch.object(stack, "_run", return_value=result(f"{IMAGE} linux amd64")):
            stack._dino_sidecar_configuration(self.state, self.env)
            (self.state / "secrets/grounding-dino-token").chmod(0o644)
            with self.assertRaises(stack.StackError):
                stack._dino_sidecar_configuration(self.state, self.env)

    def test_rejects_wrong_image_and_unsafe_model(self):
        with mock.patch.object(stack, "_run", return_value=result(f"{IMAGE} linux arm64")):
            with self.assertRaisesRegex(stack.StackError, "platform"):
                stack._dino_sidecar_configuration(self.state, self.env)
        (self.root / "models/grounding-dino-tiny/extra").touch()
        with self.assertRaisesRegex(stack.StackError, "unsafe"):
            stack._dino_sidecar_configuration(self.state, self.env)

    def test_start_checks_exact_image_and_health(self):
        container = "b" * 64
        for health, succeeds in (("healthy", True), ("unhealthy", False)):
            with self.subTest(health=health), mock.patch.object(stack, "_run", side_effect=[
                    result(""), result(container), result(f"{IMAGE} {health}")]) as run:
                if succeeds:
                    stack._start_dino_sidecar(["docker", "compose"], {"DINO_DEV_IMAGE": IMAGE})
                else:
                    with self.assertRaisesRegex(stack.StackError, "health"):
                        stack._start_dino_sidecar(["docker", "compose"], {"DINO_DEV_IMAGE": IMAGE})
                self.assertIn("--force-recreate", run.call_args_list[0].args[0])
                self.assertEqual(run.call_args_list[1].args[0][-3:], ["ps", "--quiet", "dino-dev-sidecar"])

    def test_shell_cannot_override_compose_bindings(self):
        with mock.patch.dict(os.environ, {"DINO_DEV_IMAGE": "wrong", "DINO_DEV_ROOT": "/wrong",
                                          "DINO_DEV_TARGET": "wrong", "GROUNDED_ROOT": "/wrong",
                                          "GROUNDED_IMAGE": "wrong"}):
            env = stack._compose_process_environment()
            for key in ("DINO_DEV_IMAGE", "DINO_DEV_ROOT", "DINO_DEV_TARGET", "GROUNDED_ROOT", "GROUNDED_IMAGE"):
                self.assertNotIn(key, env)

    def test_cleanup_removes_only_verified_target_service(self):
        container = "b" * 64
        with mock.patch.object(stack, "_run", side_effect=[
                result(container), result("media-test dino-dev-sidecar"), result("")]) as run:
            stack._remove_dino_sidecar("media-test")
            self.assertEqual(run.call_args_list[-1].args[0], ["docker", "rm", "--force", container])
        with mock.patch.object(stack, "_run", side_effect=[
                result(container), result("other-project dino-dev-sidecar")]) as run:
            with self.assertRaisesRegex(stack.StackError, "ownership"):
                stack._remove_dino_sidecar("media-test")
            self.assertEqual(run.call_count, 2)


if __name__ == "__main__":
    unittest.main()
