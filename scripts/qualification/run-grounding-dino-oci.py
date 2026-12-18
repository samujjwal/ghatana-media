#!/usr/bin/env python3
"""Run one bounded DEV Grounding DINO inference in a digest-pinned local OCI image.

This is an isolated qualification runner. It is not the protected Media OCI broker.
The image must already be present and the model must match the frozen file set.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import shutil
import subprocess
import tempfile
import uuid

ROOT = Path(__file__).resolve().parents[2]
VISION = "tools/model-runtimes/vision/"
PINS = {
    VISION + "grounding_dino.py": "ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766",
    VISION + "grounding_dino_capped.py": "17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453",
    VISION + "grounding_dino_sidecar.py": "b1b7cc185ba4dae987e9595479bcb5915bc52f2820705f39ec47f236cda23c7e",
    VISION + "vision_sidecar.py": "d51e10c7be87da800813dd311b9e862f4fe832177788e04a8b339838a8b47c3f",
    "config/qualification/grounding-dino-tiny-candidate.v1.json": "ca042ddae92977b2c0af258459f40cf968c19d05ee654127578200fdf4bb7bb0",
    "config/qualification/grounding-dino-capped-query.v1.json": "e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875",
}
MAX_REQUEST = 44 * 1024 * 1024
MAX_RESPONSE = 16 * 1024
MEMORY = 4 * 1024 ** 3
PIDS, FDS = 64, 128
ENTRY = "/usr/local/bin/python3"
SCRIPT = "/app/" + VISION + "grounding_dino_oci_worker.py"
LABEL = "com.ghatana.media.dino-dev.owner"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def stage_source(destination):
    files = dict(PINS)
    for name in ("grounding_dino_oci_worker.py",):
        path = ROOT / VISION / name
        files[VISION + name] = sha(path.read_bytes())
    # Stage only the pinned runtime, configuration and this DEV worker.
    for relative, expected in files.items():
        source = ROOT / relative
        if source.is_symlink() or not source.is_file():
            raise ValueError("SOURCE_NOT_REGULAR")
        data = source.read_bytes()
        if sha(data) != expected:
            raise ValueError("SOURCE_DIGEST_MISMATCH")
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        target.chmod(0o444)
    return files


def create_command(image, name, owner, app, model, uid, gid):
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", image) or uid <= 0 or gid <= 0:
        raise ValueError("INVALID_IMAGE_OR_IDENTITY")
    if any(not p.is_absolute() or "," in str(p) or "\n" in str(p) for p in (app, model)):
        raise ValueError("INVALID_MOUNT_PATH")
    return ["docker", "create", "--name", name, "--interactive", "--pull=never", "--platform=linux/amd64",
            "--label", LABEL + "=" + owner, "--memory=" + str(MEMORY), "--memory-swap=" + str(MEMORY),
            "--cpus=2", "--pids-limit=" + str(PIDS), "--ulimit=nofile=" + str(FDS) + ":" + str(FDS),
            "--ulimit=core=0:0", "--ulimit=fsize=134217728:134217728", "--network=none", "--ipc=private",
            "--cgroupns=private", "--read-only", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true", "--init", "--stop-timeout=2",
            "--tmpfs", "/tmp:rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096", "--user=" + str(uid) + ":" + str(gid),
            "--workdir=/tmp", "--env=HOME=/tmp", "--env=HF_HUB_OFFLINE=1", "--env=TRANSFORMERS_OFFLINE=1",
            "--env=OMP_NUM_THREADS=2", "--env=MKL_NUM_THREADS=2", "--env=OPENBLAS_NUM_THREADS=1",
            "--mount", "type=bind,source=" + str(app) + ",target=/app,readonly",
            "--mount", "type=bind,source=" + str(model) + ",target=/model,readonly",
            "--entrypoint=" + ENTRY, image, "-I", SCRIPT]


def effective_limits_match(info, image, owner, app, model, uid, gid):
    host, config = info["HostConfig"], info["Config"]
    mounts = info["Mounts"]
    expected_mounts = {"/app": str(app), "/model": str(model)}
    actual_mounts = {m["Destination"]: m["Source"] for m in mounts if m["Type"] == "bind" and not m["RW"]}
    nofile = [u for u in host.get("Ulimits", []) if u.get("Name") == "nofile"]
    limits = {u["Name"]: (u["Soft"], u["Hard"]) for u in host.get("Ulimits", [])}
    return (info["Image"] == image and config["User"] == f"{uid}:{gid}"
            and config["Entrypoint"] == [ENTRY] and config["Cmd"] == ["-I", SCRIPT]
            and config["Labels"].get(LABEL) == owner and config.get("OpenStdin") is True
            and host["NetworkMode"] == "none" and host["ReadonlyRootfs"] is True
            and host["Memory"] == MEMORY and host["MemorySwap"] == MEMORY and host["NanoCpus"] == 2_000_000_000
            and host["PidsLimit"] == PIDS and host.get("Init") is True and not host.get("Privileged")
            and host.get("IpcMode") == "private" and host.get("CgroupnsMode") == "private"
            and host.get("PidMode") == "" and host.get("UTSMode") == "" and host.get("UsernsMode") == ""
            and not any(host.get(k) for k in ("Devices", "DeviceRequests", "Binds", "VolumesFrom", "ExtraHosts", "GroupAdd"))
            and host.get("CapDrop") == ["ALL"] and not host.get("CapAdd")
            and host.get("SecurityOpt") == ["no-new-privileges:true"]
            and len(nofile) == 1 and nofile[0]["Soft"] == FDS and nofile[0]["Hard"] == FDS
            and limits.get("core") == (0, 0) and limits.get("fsize") == (134217728, 134217728)
            and actual_mounts == expected_mounts and all(m["Type"] == "bind" and not m["RW"] for m in mounts)
            and (host.get("Tmpfs") or {}).get("/tmp") == "rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096")


def docker(args, timeout=15):
    return subprocess.run(["docker", *args], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          timeout=timeout, check=True).stdout


def limit_output():
    resource.setrlimit(resource.RLIMIT_FSIZE, (MAX_RESPONSE, MAX_RESPONSE))


def run(image, model, request, timeout, scratch_root=None):
    if not 15 <= timeout <= 600 or not request or len(request) > MAX_REQUEST:
        raise ValueError("INVALID_REQUEST_OR_TIMEOUT")
    if model.is_symlink() or not model.is_dir():
        raise ValueError("INVALID_MODEL_DIRECTORY")
    model = model.resolve(strict=True)
    uid, gid = os.getuid(), os.getgid()
    owner = uuid.uuid4().hex
    name = "media-dino-dev-" + owner
    container = None
    # Docker Desktop may not share /tmp with its daemon. Stage only the
    # bounded source set under the checkout's ignored integration build tree.
    scratch_root = (scratch_root or ROOT / "integration-tests/build").resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="media-dino-oci-", dir=scratch_root) as tmp:
        app = Path(tmp).resolve() / "app"
        files = stage_source(app)
        command = create_command(image, name, owner, app, model, uid, gid)
        try:
            created = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=15, check=True)
            ident = created.stdout.decode().strip()
            if not re.fullmatch(r"[0-9a-f]{64}", ident):
                raise ValueError("INVALID_CONTAINER_ID")
            container = ident
            info = json.loads(docker(["inspect", ident]))[0]
            if not effective_limits_match(info, image, owner, app, model, uid, gid):
                raise ValueError("SANDBOX_PREFLIGHT_MISMATCH")
            with tempfile.TemporaryFile() as output:
                try:
                    result = subprocess.run(["docker", "start", "--attach", "--interactive", ident], input=request,
                            stdout=output, stderr=subprocess.DEVNULL, timeout=timeout, preexec_fn=limit_output)
                except subprocess.TimeoutExpired as exc:
                    raise ValueError("WORKER_TIMEOUT") from exc
                state = json.loads(docker(["inspect", ident]))[0]["State"]
                if state.get("OOMKilled"):
                    raise ValueError("WORKER_OOM")
                output.seek(0)
                response = output.read(MAX_RESPONSE + 1)
                if result.returncode or state.get("ExitCode") != 0 or len(response) > MAX_RESPONSE:
                    raise ValueError("WORKER_FAILED")
                body = json.loads(response)
                if body.get("status") != "OK" or body.get("workerSha256") != files[VISION + "grounding_dino_oci_worker.py"]:
                    raise ValueError("WORKER_IDENTITY_MISMATCH")
                return {"imageId": image, "sourceSha256": files, "result": body}
        finally:
            # A failed create can have an unknown outcome. Remove by name only
            # after checking the unguessable ownership label on that container.
            if container is None:
                try:
                    info = json.loads(docker(["inspect", name]))[0]
                    if info["Config"]["Labels"].get(LABEL) == owner:
                        container = info["Id"]
                except (OSError, ValueError, KeyError, subprocess.SubprocessError):
                    pass
            if container and re.fullmatch(r"[0-9a-f]{64}", container):
                docker(["rm", "--force", container], timeout=30)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True, help="local immutable image ID, sha256:...")
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--request", required=True, type=Path, help="bounded JSON request file")
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("--scratch-root", type=Path, help="Docker-shared private scratch parent")
    args = parser.parse_args()
    with args.request.open("rb") as stream:
        request = stream.read(MAX_REQUEST + 1)
    print(json.dumps(run(args.image, args.model_dir, request, args.timeout, args.scratch_root), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
