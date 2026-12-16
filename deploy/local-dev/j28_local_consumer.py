#!/usr/bin/env python3
"""Receive the J-28 local download and its conversion report in a private package.

Input is one JSON report line followed by the exact downloaded MP4 bytes. This
consumer performs a durable byte readback. It does not publish externally.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import tempfile
import zipfile

MAX_BYTES = 128 * 1024 * 1024


def sha(data):
    return hashlib.sha256(data).hexdigest()


def receive(state, report, content, *, readback=False):
    target = json.loads((state / "target.json").read_text())["targetBindingRef"]
    if (not re.fullmatch(r"sha256:[a-f0-9]{64}", target) or report.get("target") != target
            or report.get("schema") != "media.dev.spatial-conversion-report.v1"
            or report.get("destination") != "media-local-private-download"
            or not 0 < len(content) <= MAX_BYTES or report.get("sizeBytes") != len(content)
            or report.get("sha256") != sha(content) or not content[4:8] == b"ftyp"
            or any(not isinstance(report.get(k), str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", report[k])
                   for k in ("artifactId", "artifactVersionId", "sourceArtifactId", "sourceVersionId"))
            or not re.fullmatch(r"[a-f0-9]{64}", str(report.get("sourceSha256")))
            or report.get("projection") != "EQUIRECTANGULAR" or report.get("stereoMode") != "MONO"
            or report.get("sourceLicense") != "CC0-1.0" or report.get("sourceOrigin") != "ORIGINAL_PROGRAMMATIC_SPHERE"
            or report.get("frames") != 20 or (report.get("width"), report.get("height")) != (640, 320)
            or report.get("lossyFeatures") != [] or report.get("unsupportedRequestedFeatures") != []
            or not re.fullmatch(r"[a-f0-9]{64}", str(report.get("videoPacketSha256")))):
        raise ValueError("invalid or unbound spatial download")
    directory = state / "j28-consumer"
    if readback and not directory.is_dir():
        raise ValueError("consumer storage is missing")
    directory.mkdir(mode=0o700, exist_ok=True)
    if directory.is_symlink() or directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077:
        raise ValueError("consumer storage is not private")
    key = sha(json.dumps([target, report["artifactId"], report["artifactVersionId"], report["sha256"]],
                         separators=(",", ":")).encode())
    destination = directory / (key + ".zip")
    report_bytes = (json.dumps(report, sort_keys=True, separators=(",", ":")) + "\n").encode()
    package = io.BytesIO()
    with zipfile.ZipFile(package, "w", compression=zipfile.ZIP_STORED) as archive:
        for name, data in (("spatial.mp4", content), ("conversion-report.json", report_bytes)):
            entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            entry.external_attr = 0o600 << 16
            archive.writestr(entry, data)
    expected = package.getvalue()
    if destination.is_symlink():
        raise ValueError("consumer package is a symbolic link")
    if readback and not destination.exists():
        raise ValueError("consumer package is missing")
    if not destination.exists():
        fd, temporary = tempfile.mkstemp(dir=directory)
        try:
            with os.fdopen(fd, "wb") as output:
                output.write(expected)
                output.flush()
                os.fsync(output.fileno())
            try:
                os.link(temporary, destination)
            except FileExistsError:
                pass
        finally:
            os.unlink(temporary)
        fd = os.open(directory, os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    actual = destination.read_bytes()
    if actual != expected:
        raise ValueError("existing consumer package differs")
    with zipfile.ZipFile(io.BytesIO(actual)) as archive:
        if archive.namelist() != ["spatial.mp4", "conversion-report.json"] or archive.read("spatial.mp4") != content \
                or archive.read("conversion-report.json") != report_bytes:
            raise ValueError("consumer package readback differs")
    return {"destination": report["destination"], "packageSha256": sha(actual), "artifactSha256": sha(content),
            "reportSha256": sha(report_bytes), "packageKey": key}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--readback", action="store_true")
    args = parser.parse_args()
    import sys
    try:
        header = sys.stdin.buffer.readline(16385)
        if len(header) > 16384 or not header.endswith(b"\n"):
            raise ValueError("invalid report header")
        result = receive(args.state.resolve(strict=True), json.loads(header), sys.stdin.buffer.read(MAX_BYTES + 1),
                         readback=args.readback)
        print(json.dumps(result, sort_keys=True))
    except (ValueError, OSError, KeyError) as error:
        parser.exit(1, "J-28 local consumer failed: " + str(error) + "\n")
