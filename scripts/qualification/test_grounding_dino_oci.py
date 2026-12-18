import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("dino_oci", Path(__file__).with_name("run-grounding-dino-oci.py"))
OCI = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(OCI)


class DinoOciTest(unittest.TestCase):
    def test_stage_contains_only_pinned_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "app"
            files = OCI.stage_source(root)
            self.assertEqual(set(files), {str(p.relative_to(root)) for p in root.rglob("*") if p.is_file()})
            for name, digest in files.items():
                self.assertEqual(OCI.sha((root / name).read_bytes()), digest)

    def test_launch_rejects_mutable_image_and_root_or_unsafe_mount(self):
        for image, app, uid in (("latest", Path("/app"), 1000), ("sha256:" + "a" * 64, Path("/app"), 0),
                               ("sha256:" + "a" * 64, Path("/app,evil"), 1000)):
            with self.assertRaises(ValueError):
                OCI.create_command(image, "name", "owner", app, Path("/model"), uid, 1000)

    def test_sandbox_preflight_rejects_changed_limits_and_extra_mounts(self):
        image, app, model = "sha256:" + "a" * 64, Path("/app"), Path("/model")
        info = {"Image": image, "Config": {"User": "1000:1000", "Entrypoint": [OCI.ENTRY],
                "Cmd": ["-I", OCI.SCRIPT], "Labels": {OCI.LABEL: "owner"}, "OpenStdin": True},
                "HostConfig": {"NetworkMode": "none", "ReadonlyRootfs": True, "Memory": OCI.MEMORY,
                "MemorySwap": OCI.MEMORY, "NanoCpus": 2_000_000_000, "PidsLimit": OCI.PIDS, "Init": True,
                "CapDrop": ["ALL"], "SecurityOpt": ["no-new-privileges:true"],
                "Ulimits": [{"Name": "nofile", "Soft": OCI.FDS, "Hard": OCI.FDS},
                           {"Name": "core", "Soft": 0, "Hard": 0},
                           {"Name": "fsize", "Soft": 134217728, "Hard": 134217728}],
                "Tmpfs": {"/tmp": "rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096"}},
                "Mounts": [{"Type": "bind", "Source": "/app", "Destination": "/app", "RW": False},
                           {"Type": "bind", "Source": "/model", "Destination": "/model", "RW": False}]}
        self.assertTrue(OCI.effective_limits_match(info, image, "owner", app, model, 1000, 1000))
        info["HostConfig"]["NetworkMode"] = "host"
        self.assertFalse(OCI.effective_limits_match(info, image, "owner", app, model, 1000, 1000))
        info["HostConfig"]["NetworkMode"] = "none"
        info["Mounts"].append({"Type": "bind", "Source": "/other", "Destination": "/other", "RW": False})
        self.assertFalse(OCI.effective_limits_match(info, image, "owner", app, model, 1000, 1000))

    def test_invalid_request_fails_before_docker(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(OCI, "docker") as docker:
            with self.assertRaises(ValueError):
                OCI.run("sha256:" + "a" * 64, Path(tmp), b"", 300)
            docker.assert_not_called()


if __name__ == "__main__":
    unittest.main()
