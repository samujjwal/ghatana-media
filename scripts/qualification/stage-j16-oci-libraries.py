#!/usr/bin/env python3
"""Stage only host libraries needed by the isolated J-16 Linux OCI fixture."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess

SYSTEM = Path("/usr/lib/x86_64-linux-gnu")
BASE = ("libc.so.6", "ld-linux-x86-64.so.2", "libm.so.6", "libdl.so.2", "libpthread.so.0",
        "librt.so.1", "libutil.so.1", "libstdc++.so.6", "libgcc_s.so.1", "libgomp.so.1", "libz.so.1",
        "libzstd.so.1", "libssl.so.3", "libcrypto.so.3", "libffi.so.8", "libnss_files.so.2",
        "libnss_dns.so.2", "libresolv.so.2", "libcrypt.so.1")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    parser.add_argument("python", type=Path)
    parser.add_argument("venv", type=Path)
    parser.add_argument("whisper", nargs="?", type=Path)
    args = parser.parse_args()
    if not SYSTEM.is_dir() or args.destination.exists():
        raise SystemExit("J16 requires a new owned library directory on x86-64 Linux")
    args.destination.mkdir(parents=True)
    python = args.python.resolve()
    targets = {python}
    targets.update(p for p in args.venv.rglob("*.so*") if p.is_file())
    targets.update(p for p in python.parent.parent.glob("lib/python*/lib-dynload/*.so") if p.is_file())
    if args.whisper:
        targets.add(args.whisper)
    libraries = {SYSTEM / name for name in BASE if (SYSTEM / name).is_file()}
    for target in sorted(targets):
        result = subprocess.run(["ldd", str(target)], capture_output=True, text=True, timeout=15, check=False)
        for value in re.findall(r"(?:=>\s+|^\s*)(/[^\s]+)", result.stdout, flags=re.MULTILINE):
            path = Path(os.path.normpath(value))
            if path.is_relative_to(SYSTEM) and path.is_file():
                libraries.add(path)
    for source in sorted(libraries):
        dest = args.destination / source.relative_to(SYSTEM)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, dest)
        dest.chmod(0o555 if source.name == "ld-linux-x86-64.so.2" else 0o444)
    if not (args.destination / "libc.so.6").is_file() or not (args.destination / "ld-linux-x86-64.so.2").is_file():
        raise SystemExit("J16 host C runtime is unavailable")
    (args.destination / ".complete").write_text("J16 OCI host libraries\n")


if __name__ == "__main__":
    main()
