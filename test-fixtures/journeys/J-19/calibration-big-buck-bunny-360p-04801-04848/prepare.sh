#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
SOURCE_DIR="$ROOT/source/png"
OUTPUT_DIR="$ROOT/prepared"
mkdir -p "$OUTPUT_DIR"
cd "$ROOT"

for tool in ffmpeg ffprobe sha256sum python3; do
  command -v "$tool" >/dev/null 2>&1 || {
    printf 'required tool is missing: %s\n' "$tool" >&2
    exit 2
  }
done

mapfile -t ACTUAL_FRAMES < <(find "$SOURCE_DIR" -maxdepth 1 -type f -name 'big_buck_bunny_*.png' -printf '%f\n' | sort)
if [[ "${#ACTUAL_FRAMES[@]}" -ne 48 ]]; then
  printf 'expected 48 source PNGs, found %s\n' "${#ACTUAL_FRAMES[@]}" >&2
  exit 2
fi
for frame in $(seq 4801 4848); do
  name="big_buck_bunny_$(printf '%05d' "$frame").png"
  [[ -f "$SOURCE_DIR/$name" ]] || {
    printf 'required source frame is missing: %s\n' "$name" >&2
    exit 2
  }
done
sha256sum --quiet --check SOURCE_SHA256SUMS

REFERENCE="$OUTPUT_DIR/big-buck-bunny-04801-04848-24fps-ffv1.mkv"
DEGRADED="$OUTPUT_DIR/big-buck-bunny-04801-04848-24fps-h264-crf32.mp4"

ffmpeg -hide_banner -loglevel error -nostdin -y \
  -framerate 24 -start_number 4801 -i "$SOURCE_DIR/big_buck_bunny_%05d.png" \
  -map 0:v:0 -frames:v 48 -an -fps_mode cfr \
  -c:v ffv1 -level 3 -coder 1 -context 1 -slicecrc 1 -g 1 -pix_fmt gbrp \
  -fflags +bitexact -flags:v +bitexact \
  -map_metadata -1 "$REFERENCE"

ffmpeg -hide_banner -loglevel error -nostdin -y \
  -framerate 24 -start_number 4801 -i "$SOURCE_DIR/big_buck_bunny_%05d.png" \
  -map 0:v:0 -frames:v 48 -an -fps_mode cfr \
  -vf 'scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd,format=yuv420p' \
  -c:v libx264 -preset medium -crf 32 -profile:v high -level:v 3.1 \
  -bf 0 -g 48 -keyint_min 48 -sc_threshold 0 \
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv \
  -video_track_timescale 1000 -fflags +bitexact -flags:v +bitexact \
  -map_metadata -1 "$DEGRADED"

python3 - "$ROOT" "$REFERENCE" "$DEGRADED" <<'PY'
from __future__ import annotations

import hashlib
import json
import re
import subprocess
import sys
from fractions import Fraction
from pathlib import Path

root = Path(sys.argv[1]).resolve()
reference = Path(sys.argv[2]).resolve()
degraded = Path(sys.argv[3]).resolve()
source_dir = root / "source" / "png"
frames = [source_dir / f"big_buck_bunny_{number:05d}.png" for number in range(4801, 4849)]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def run_json(command: list[str]) -> dict:
    result = subprocess.run(command, check=True, capture_output=True, text=True)
    return json.loads(result.stdout)


def probe(path: Path) -> dict:
    metadata = run_json([
        "ffprobe", "-v", "error", "-count_frames", "-show_streams", "-show_format", "-of", "json", str(path)
    ])
    streams = metadata["streams"]
    video = [stream for stream in streams if stream.get("codec_type") == "video"]
    if len(streams) != 1 or len(video) != 1:
        raise SystemExit(f"expected exactly one video stream and no audio: {path}")
    stream = video[0]
    if (int(stream["width"]), int(stream["height"])) != (640, 360):
        raise SystemExit(f"unexpected output dimensions in {path}: {stream.get('width')}x{stream.get('height')}")
    if stream.get("avg_frame_rate") != "24/1" or stream.get("r_frame_rate") != "24/1":
        raise SystemExit(f"unexpected output rate in {path}: {stream.get('avg_frame_rate')} / {stream.get('r_frame_rate')}")
    if int(stream.get("nb_read_frames", "0")) != 48:
        raise SystemExit(f"expected 48 decoded frames in {path}: {stream.get('nb_read_frames')}")
    frame_data = run_json([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_frames",
        "-show_entries", "frame=pts,best_effort_timestamp,pts_time,best_effort_timestamp_time",
        "-of", "json", str(path)
    ])
    rows = frame_data["frames"]
    if len(rows) != 48:
        raise SystemExit(f"expected 48 frame timestamp records in {path}, got {len(rows)}")
    times = [Fraction(row.get("best_effort_timestamp_time", row.get("pts_time"))) for row in rows]
    if any(right <= left for left, right in zip(times, times[1:])):
        raise SystemExit(f"non-increasing frame timestamps in {path}")
    return {
        "codec": stream["codec_name"],
        "profile": stream.get("profile"),
        "width": int(stream["width"]),
        "height": int(stream["height"]),
        "pixelFormat": stream.get("pix_fmt"),
        "nominalFrameRate": stream["r_frame_rate"],
        "averageFrameRate": stream["avg_frame_rate"],
        "timeBase": stream.get("time_base"),
        "decodedFrameCount": int(stream["nb_read_frames"]),
        "formatName": metadata.get("format", {}).get("format_name"),
        "durationSeconds": metadata.get("format", {}).get("duration"),
        "framePtsTimeSeconds": [str(value) for value in times],
        "frames": rows,
    }


def decoded_rgb_md5(path: Path | None) -> list[str]:
    if path is None:
        command = [
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin",
            "-framerate", "24", "-start_number", "4801", "-i", str(source_dir / "big_buck_bunny_%05d.png"),
            "-map", "0:v:0", "-frames:v", "48", "-fps_mode", "passthrough",
            "-pix_fmt", "rgb24", "-f", "framemd5", "-"
        ]
    else:
        command = [
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-i", str(path),
            "-map", "0:v:0", "-frames:v", "48", "-fps_mode", "passthrough",
            "-pix_fmt", "rgb24", "-f", "framemd5", "-"
        ]
    result = subprocess.run(command, check=True, capture_output=True, text=True)
    hashes = [line.rsplit(",", 1)[-1].strip() for line in result.stdout.splitlines()
              if line.strip() and not line.startswith("#")]
    if len(hashes) != 48 or any(not re.fullmatch(r"[0-9a-f]{32}", value) for value in hashes):
        raise SystemExit(f"could not verify 48 decoded RGB frames for {path or 'source PNG sequence'}")
    return hashes


source_rgb_md5 = decoded_rgb_md5(None)
reference_probe = probe(reference)
degraded_probe = probe(degraded)
reference_rgb_md5 = decoded_rgb_md5(reference)
degraded_rgb_md5 = decoded_rgb_md5(degraded)
if reference_probe["codec"] != "ffv1" or degraded_probe["codec"] != "h264":
    raise SystemExit("prepared output codec does not match requested FFV1/H.264 profiles")
if reference_rgb_md5 != source_rgb_md5:
    raise SystemExit("FFV1 reference decode is not pixel-identical to the source PNG sequence")
if not any(left != right for left, right in zip(reference_rgb_md5, degraded_rgb_md5)):
    raise SystemExit("H.264 source did not introduce any decoded pixel changes")
if reference_probe["framePtsTimeSeconds"] != degraded_probe["framePtsTimeSeconds"]:
    raise SystemExit("reference and H.264 output frame timestamps do not match exactly")

source_rows = []
for index, path in enumerate(frames):
    data = path.read_bytes()
    source_rows.append({
        "file": f"source/png/{path.name}",
        "sourceFrameNumber": 4801 + index,
        "byteLength": len(data),
        "sha256": sha256(path),
        "sequenceIndex": index,
        "assignedPresentationTime": {"numerator": index, "denominator": 24},
        "decodedRgbFrameMd5": source_rgb_md5[index],
    })


def output_record(path: Path, media_probe: dict, decoded_hashes: list[str], **attributes) -> dict:
    return {
        "file": path.relative_to(root).as_posix(),
        "byteLength": path.stat().st_size,
        "sha256": sha256(path),
        "probe": {key: value for key, value in media_probe.items() if key != "frames"},
        "decodedRgbFrameMd5": decoded_hashes,
        **attributes,
    }


version = subprocess.run(["ffmpeg", "-version"], check=True, capture_output=True, text=True).stdout.splitlines()[0]
manifest = {
    "schema": "media.j19.source-fixture-provenance.v1",
    "fixtureId": "J-19-BBB-360p-frames-04801-04848",
    "purpose": "held-out calibration reference and fixed degraded input preparation for J-19 quality feasibility comparison",
    "source": {
        "title": "Big Buck Bunny",
        "creator": "Blender Foundation",
        "sourceHost": "Xiph.org",
        "sourceSequenceUrl": "https://media.xiph.org/BBB/BBB-360-png/",
        "sourceIndexUrl": "https://media.xiph.org/",
        "originalSourceUrl": "https://peach.blender.org/",
        "license": {
            "name": "Creative Commons Attribution 3.0 Unported",
            "shortName": "CC BY 3.0",
            "url": "https://creativecommons.org/licenses/by/3.0/legalcode",
            "creatorLicenseStatementUrl": "https://peach.blender.org/about/",
            "attribution": "© copyright 2008, Blender Foundation / www.bigbuckbunny.org",
        },
        "selectedFrameNumbersInclusive": [4801, 4848],
        "frames": source_rows,
        "modifications": [
            "Selected held-out 48 consecutive 640x360 PNG frames (04801–04848 inclusive).",
            "Assembled the ordered PNGs at 24 frames per second with timestamps assigned from sequence index; the PNG files contain no source timestamps.",
            "Produced a lossless FFV1 reference and one H.264 CRF 32 degraded input; no audio was included.",
        ],
        "mediaRightsAuthorityRegistration": "not claimed by this local fixture preparation",
    },
    "timeline": {
        "width": 640,
        "height": 360,
        "framesPerSecond": "24/1",
        "frameCount": 48,
        "durationSeconds": "2/1",
        "audio": "none",
        "sourceFrameOrderPreserved": True,
        "outputFrameTimestampsMatch": True,
        "outputPresentationTimesSeconds": reference_probe["framePtsTimeSeconds"],
    },
    "preparedInputs": {
        "losslessReference": output_record(
            reference, reference_probe, reference_rgb_md5,
            encodingProfile={"codec": "FFV1", "container": "Matroska", "pixelFormat": "gbrp", "level": 3},
            decodedPixelsMatchSourcePngs=True,
        ),
        "degradedSource": output_record(
            degraded, degraded_probe, degraded_rgb_md5,
            encodingProfile={
                "codec": "H.264/AVC", "container": "MP4", "encoder": "libx264",
                "preset": "medium", "crf": 32, "pixelFormat": "yuv420p",
                "colorPrimaries": "bt709", "transfer": "bt709", "matrix": "bt709", "range": "tv",
                "audio": "none",
            },
            decodedPixelsDifferFromReference=True,
            qualityMetricOrOptimizationCandidateEvaluation="not run",
        ),
    },
    "toolchain": {
        "ffmpegVersionLine": version,
        "ffprobeVersionLine": subprocess.run(["ffprobe", "-version"], check=True, capture_output=True, text=True).stdout.splitlines()[0],
        "preparationScriptSha256": sha256(root / "prepare.sh"),
        "sourceChecksumFile": "SOURCE_SHA256SUMS",
    },
}
(root / "provenance.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
print(f"prepared FFV1 reference: {reference}")
print(f"prepared H.264 degraded source: {degraded}")
print(f"wrote provenance manifest: {root / 'provenance.json'}")
PY
