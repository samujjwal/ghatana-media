import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
import uuid
from contextlib import contextmanager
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
                "IpcMode": "private", "CgroupnsMode": "private", "PidMode": "", "UTSMode": "", "UsernsMode": "",
                "Ulimits": [{"Name": "nofile", "Soft": OCI.FDS, "Hard": OCI.FDS},
                           {"Name": "core", "Soft": 0, "Hard": 0},
                           {"Name": "fsize", "Soft": 134217728, "Hard": 134217728}],
                "Tmpfs": {"/tmp": "rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096"}},
                "Mounts": [{"Type": "bind", "Source": "/app", "Destination": "/app", "RW": False},
                           {"Type": "bind", "Source": "/model", "Destination": "/model", "RW": False}]}
        self.assertTrue(OCI.effective_limits_match(info, image, "owner", app, model, 1000, 1000))
        for key, value in (("IpcMode", "host"), ("CgroupnsMode", "host"), ("PidMode", "host"),
                           ("UTSMode", "host"), ("UsernsMode", "host"),
                           ("SecurityOpt", ["no-new-privileges:true", "seccomp=unconfined"]),
                           ("CapDrop", ["ALL", "NET_ADMIN"]), ("DeviceRequests", [{"Count": -1}]),
                           ("VolumesFrom", ["other"]), ("ExtraHosts", ["other:127.0.0.1"]),
                           ("GroupAdd", ["0"]), ("Binds", ["/host:/app"]), ("PidsLimit", -1)):
            with self.subTest(key=key):
                original = info["HostConfig"].get(key)
                info["HostConfig"][key] = value
                self.assertFalse(OCI.effective_limits_match(info, image, "owner", app, model, 1000, 1000))
                info["HostConfig"][key] = original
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


@unittest.skipUnless(re.fullmatch(r"sha256:[a-f0-9]{64}", os.environ.get("MEDIA_DINO_OCI_TEST_IMAGE", "")),
                     "requires an explicitly pinned local DEV worker image")
class DinoOciKernelBoundaryTest(unittest.TestCase):
    """Exercise kernel limits with a test-only worker, without loading or scoring the model."""

    @contextmanager
    def worker(self, program, memory=OCI.MEMORY):
        image = os.environ["MEDIA_DINO_OCI_TEST_IMAGE"]
        # Bind paths must be shared with the Docker daemon. This directory is owned by this test.
        with tempfile.TemporaryDirectory(prefix="media-dino-kernel-", dir=OCI.ROOT / "integration-tests/build") as scratch:
            app, model = Path(scratch).resolve() / "app", Path(scratch).resolve() / "model"
            script = app / OCI.VISION / "grounding_dino_oci_worker.py"
            script.parent.mkdir(parents=True)
            script.write_text(program, encoding="utf-8")
            script.chmod(0o444)
            model.mkdir()
            owner = uuid.uuid4().hex
            name = "media-dino-kernel-" + owner
            with patch.object(OCI, "MEMORY", memory):
                command = OCI.create_command(image, name, owner, app, model, os.getuid(), os.getgid())
                try:
                    cid = subprocess.check_output(command, timeout=20, text=True).strip()
                    self.assertRegex(cid, r"^[a-f0-9]{64}$")
                    info = json.loads(OCI.docker(["inspect", cid]))[0]
                    self.assertTrue(OCI.effective_limits_match(info, image, owner, app, model, os.getuid(), os.getgid()))
                    yield cid
                finally:
                    # An interrupted create can have an unknown result. Remove only our labeled container.
                    try:
                        info = json.loads(OCI.docker(["inspect", name]))[0]
                    except subprocess.CalledProcessError:
                        info = None
                    if info and info["Config"]["Labels"].get(OCI.LABEL) == owner:
                        OCI.docker(["rm", "--force", info["Id"]], timeout=30)

    def test_kernel_oom_is_reported_and_cannot_return_success(self):
        # Use a smaller test limit to exercise the same cgroup policy without exhausting the host.
        with self.worker("bytearray(256 * 1024 * 1024)\n", memory=128 * 1024 * 1024) as cid:
            result = subprocess.run(["docker", "start", "--attach", "--interactive", cid],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
            state = json.loads(OCI.docker(["inspect", cid]))[0]["State"]
            self.assertTrue(state["OOMKilled"])
            self.assertNotEqual(state["ExitCode"], 0)
            self.assertNotEqual(result.returncode, 0)

    def test_kernel_pid_limit_rejects_new_children(self):
        program = """import errno, os, signal, time
children = []
try:
    for _ in range(100):
        try:
            pid = os.fork()
        except OSError as error:
            if error.errno != errno.EAGAIN: raise
            print('PID_LIMIT_REACHED', flush=True)
            break
        if pid == 0:
            time.sleep(20)
            os._exit(0)
        children.append(pid)
finally:
    for pid in children:
        try: os.kill(pid, signal.SIGKILL)
        except ProcessLookupError: pass
    for pid in children: os.waitpid(pid, 0)
"""
        with self.worker(program) as cid:
            result = subprocess.run(["docker", "start", "--attach", "--interactive", cid],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
            self.assertIn(b"PID_LIMIT_REACHED", result.stdout)

    def test_deadline_cleanup_stops_the_owned_worker(self):
        with self.worker("import time\ntime.sleep(60)\n") as cid:
            with self.assertRaises(subprocess.TimeoutExpired):
                subprocess.run(["docker", "start", "--attach", "--interactive", cid],
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=3)
            # Killing the CLI alone leaves the container running. Stop the exact owned container.
            OCI.docker(["rm", "--force", cid], timeout=30)
            with self.assertRaises(subprocess.CalledProcessError):
                OCI.docker(["inspect", cid])


if __name__ == "__main__":
    unittest.main()
