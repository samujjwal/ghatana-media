#!/usr/bin/env bash
# Opt-in, source-pinned Linux ARM64 or AMD64 FFmpeg worker. No binary vendoring.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: bash scripts/qualification/build-wave2-vision-real-oci-image.sh MEDIA_LINUX_CODECS_DIR" >&2
  exit 2
fi
root="$(cd "$1" && pwd -P)"
test -f "$root/PROVISION.json" || { echo "Pinned codec provenance missing" >&2; exit 3; }
for cmd in docker python3; do
  command -v "$cmd" >/dev/null || { echo "Required command unavailable: $cmd" >&2; exit 3; }
done
script_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
arch="$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["nativeRuntime"]["architecture"])' "$root/PROVISION.json")"
case "$arch" in
  arm64) expected=ead92446d2d51015500843fa70a3ead35391898fe9850b7471c042f11d533586; count=6 ;;
  amd64) expected=233ba61cec5c7056698c963b67b2a4a04f1bfe67783948eb9f68b2ec9b0e2199; count=10 ;;
  *) echo 'Unsupported codec architecture' >&2; exit 3 ;;
esac
pin="$(bash "$script_root/scripts/prepare-wave2-codecs.sh" --verify-runtime "linux-$arch" "$root/native-runtime-packages")"
IFS=$'\t' read -r profile verified_arch base <<< "$pin"
[[ "$arch" == "$verified_arch" && "$base" =~ ^ubuntu:24\.04@sha256:[a-f0-9]{64}$ ]] || exit 3
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
python3 -I - "$root" "$scratch" "$arch" "$expected" "$count" "$profile" "$base" <<'PY'
import hashlib
import json
import pathlib
import shutil
import sys
import tarfile

root, staging = map(pathlib.Path, sys.argv[1:3])
arch, expected, count, profile, base = sys.argv[3:]
provision = json.loads((root / "PROVISION.json").read_text())
native = provision["nativeRuntime"]
if (provision["schemaVersion"] != "ghatana.media.test-codecs.v1"
        or provision["source"] != "serversideup/ffmpeg-lgpl-builds" or provision["release"] != "v8.1.2-27"
        or provision["archiveSha256"] != expected or native["profile"] != profile
        or native["architecture"] != arch or native["sidecarImage"] != base or len(native["packages"]) != int(count)):
    raise SystemExit("Codec provenance does not match the pinned profile")
archives = list(root.glob("ffmpeg-*.tar.gz"))
if len(archives) != 1 or archives[0].is_symlink() or archives[0].stat().st_size > 65_000_000:
    raise SystemExit("Expected one bounded original archive")
with archives[0].open("rb") as archive:
    digest = hashlib.sha256()
    for chunk in iter(lambda: archive.read(1024 * 1024), b""):
        digest.update(chunk)
    if digest.hexdigest() != expected:
        raise SystemExit("FAIL_CLOSED_ARCHIVE_SHA256")
    archive.seek(0)
    with tarfile.open(fileobj=archive, mode="r:gz") as tar:
        for name in ("ffmpeg", "ffprobe"):
            entries = [entry for entry in tar.getmembers() if entry.name in (name, "./" + name)]
            if len(entries) != 1:
                raise SystemExit("Expected one pinned codec executable: " + name)
            member = entries[0]
            path = root / name
            if not member.isfile() or path.is_symlink() or path.stat().st_size != member.size:
                raise SystemExit("Invalid codec executable: " + name)
            with tar.extractfile(member) as pinned, (staging / name).open("wb") as target:
                shutil.copyfileobj(pinned, target)
            digest = hashlib.sha256((staging / name).read_bytes()).hexdigest()
            if digest != provision["binarySha256"][name] or digest != hashlib.sha256(path.read_bytes()).hexdigest():
                raise SystemExit("FAIL_CLOSED_BINARY_SHA256: " + name)
packages = sorted((root / "native-runtime-packages").glob("*.deb"))
if len(packages) != int(count) or any(p.is_symlink() or not p.is_file() for p in packages):
    raise SystemExit("Unexpected native package set")
dest = staging / "native-runtime-packages"
dest.mkdir()
with (dest / "SHA256SUMS").open("w") as checksums:
    for package in packages:
        staged = dest / package.name
        shutil.copyfile(package, staged)
        checksums.write(hashlib.sha256(staged.read_bytes()).hexdigest() + "  " + package.name + "\n")
PY
bash "$script_root/scripts/prepare-wave2-codecs.sh" --verify-runtime "linux-$arch" "$scratch/native-runtime-packages" >/dev/null
tag="ghatana-media-vision-real-codec:local-test-$arch"
docker build --platform "linux/$arch" --network none --build-arg "CODEC_BASE=$base" \
  --file "$script_root/modules/vision/vision-service/src/test/resources/vision-oci-real/Dockerfile" \
  --tag "$tag" "$scratch"
image="$(docker image inspect --format '{{.Id}}' "$tag")"
actual="$(docker image inspect --format '{{.Architecture}}' "$image")"
if [[ ! "$image" =~ ^sha256:[a-f0-9]{64}$ || "$actual" != "$arch" ]]; then
  echo "Refusing unpinned or wrong-architecture OCI worker image" >&2
  exit 4
fi
printf 'GHATANA_MEDIA_VISION_WORKER_IMAGE=%s\n' "$image"
printf 'GHATANA_MEDIA_VISION_WORKER_PLATFORM=linux/%s\n' "$arch"
printf 'GHATANA_MEDIA_VISION_REAL_CODEC_TEST=RUN\n'
printf 'Run HostOciVisionRealCodecIntegrationTest separately from stub-based suites.\n'
