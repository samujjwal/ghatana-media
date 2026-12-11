#!/usr/bin/env python3
"""Generate a synthetic J18 multitrack pack for local DEV preparation only."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import struct
import subprocess
import zlib
from pathlib import Path


VIDEO_FILTER = (
    "scale=in_color_matrix=bt601:out_color_matrix=bt709:in_range=tv:out_range=tv,format=yuv420p,"
    "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv"
)
VIDEO_SPECS = (
    ("video-a.mp4", "0x365b74", "first synthetic solid-color video"),
    ("video-b.mp4", "0xa84a2c", "second synthetic solid-color video"),
)
SAMPLE_RATE = 48_000
AUDIO_SECONDS = 6
AUDIO_FRAMES = SAMPLE_RATE * AUDIO_SECONDS
OVERLAY_WIDTH = 360
OVERLAY_HEIGHT = 80

FONT = {
    "A": ("010", "101", "111", "101", "101"), "B": ("110", "101", "110", "101", "110"),
    "C": ("011", "100", "100", "100", "011"), "D": ("110", "101", "101", "101", "110"),
    "E": ("111", "100", "110", "100", "111"), "F": ("111", "100", "110", "100", "100"),
    "G": ("011", "100", "101", "101", "011"), "H": ("101", "101", "111", "101", "101"),
    "I": ("111", "010", "010", "010", "111"), "J": ("001", "001", "001", "101", "010"),
    "K": ("101", "101", "110", "101", "101"), "L": ("100", "100", "100", "100", "111"),
    "M": ("101", "111", "111", "101", "101"), "N": ("101", "111", "111", "111", "101"),
    "O": ("010", "101", "101", "101", "010"), "P": ("110", "101", "110", "100", "100"),
    "Q": ("010", "101", "101", "111", "011"), "R": ("110", "101", "110", "101", "101"),
    "S": ("011", "100", "010", "001", "110"), "T": ("111", "010", "010", "010", "010"),
    "U": ("101", "101", "101", "101", "111"), "V": ("101", "101", "101", "101", "010"),
    "W": ("101", "101", "111", "111", "101"), "X": ("101", "101", "010", "101", "101"),
    "Y": ("101", "101", "010", "010", "010"), "Z": ("111", "001", "010", "100", "111"),
    "|": ("010", "010", "010", "010", "010"),
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def run(ffmpeg: str, args: list[str]) -> str:
    result = subprocess.run([ffmpeg, *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=600, check=False)
    if result.returncode != 0:
        raise RuntimeError(f"ffmpeg exited {result.returncode}: {result.stdout[-4000:]}")
    return result.stdout


def write_chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)


def attribution_png() -> bytes:
    """Create a small transparent owner-editable placeholder without external image libraries."""
    pixels = bytearray()
    for y in range(OVERLAY_HEIGHT):
        row = bytearray([0])  # PNG filter: None
        for x in range(OVERLAY_WIDTH):
            inside = 6 <= x < OVERLAY_WIDTH - 6 and 6 <= y < OVERLAY_HEIGHT - 6
            row.extend((18, 34, 52, 210) if inside else (0, 0, 0, 0))
        pixels.extend(row)

    def draw(text: str, x: int, y: int) -> None:
        scale = 2
        for char in text:
            pattern = FONT.get(char, ("000",) * 5) if char != " " else ("000",) * 5
            for gy, glyph_row in enumerate(pattern):
                for gx, bit in enumerate(glyph_row):
                    if bit != "1":
                        continue
                    for dy in range(scale):
                        for dx in range(scale):
                            px = x + gx * scale + dx
                            py = y + gy * scale + dy
                            if 0 <= px < OVERLAY_WIDTH and 0 <= py < OVERLAY_HEIGHT:
                                offset = py * (1 + OVERLAY_WIDTH * 4) + 1 + px * 4
                                pixels[offset:offset + 4] = bytes((255, 255, 255, 255))
            x += 8

    draw("OWNER EDITABLE ATTRIBUTION REQUIRED", 12, 18)
    draw("SYNTHETIC | NOT OWNER EVIDENCE", 12, 48)
    header = struct.pack(">IIBBBBB", OVERLAY_WIDTH, OVERLAY_HEIGHT, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + write_chunk(b"IHDR", header) + write_chunk(b"sRGB", b"\x00")
            + write_chunk(b"IDAT", zlib.compress(bytes(pixels), 9)) + write_chunk(b"IEND", b""))


def file_record(path: Path, role: str, content_type: str, **details: object) -> dict[str, object]:
    return {"path": path.name, "role": role, "contentType": content_type,
            "bytes": path.stat().st_size, "sha256": sha256(path), **details}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", required=True, help="path to the installed ffmpeg binary")
    parser.add_argument("--output-dir", required=True, type=Path,
                        help="new or empty directory for generated sources and manifest")
    args = parser.parse_args()
    ffmpeg = shutil.which(args.ffmpeg)
    if not ffmpeg or not os.access(ffmpeg, os.X_OK):
        parser.error("--ffmpeg must identify an executable binary")
    output = args.output_dir.expanduser().resolve()
    if output.exists() and (not output.is_dir() or any(output.iterdir())):
        parser.error("--output-dir must not exist or must be empty")
    output.mkdir(parents=True, exist_ok=True)

    for name, color, _role in VIDEO_SPECS:
        run(ffmpeg, ["-hide_banner", "-loglevel", "error", "-nostdin", "-n", "-f", "lavfi", "-i",
                     f"color=c={color}:s=640x360:r=25:d=4", "-vf", VIDEO_FILTER, "-an", "-c:v", "libx264",
                     "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-threads", "1", "-x264-params",
                     "threads=1", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
                     "-color_range", "tv", "-movflags", "+faststart", str(output / name)])

    run(ffmpeg, ["-hide_banner", "-loglevel", "error", "-nostdin", "-n", "-f", "lavfi", "-i",
                 f"sine=frequency=440:sample_rate={SAMPLE_RATE}:duration={AUDIO_SECONDS}", "-ac", "1", "-ar",
                 str(SAMPLE_RATE), "-c:a", "pcm_s16le", str(output / "audio-1-440hz.wav")])
    impulse = r"aevalsrc=0.08*sin(2*PI*660*t)+if(between(n\,120000\,120239)\,0.8\,0):s=48000:d=6"
    run(ffmpeg, ["-hide_banner", "-loglevel", "error", "-nostdin", "-n", "-f", "lavfi", "-i", impulse,
                 "-ac", "1", "-ar", str(SAMPLE_RATE), "-c:a", "pcm_s16le", str(output / "audio-2-660hz-impulse.wav")])

    captions = output / "captions.vtt"
    captions.write_text("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nSynthetic opening caption\n\n"
                        "00:00:03.000 --> 00:00:04.000\nSynthetic closing caption\n", encoding="utf-8")
    overlay = output / "ov-1-attribution-placeholder.png"
    overlay.write_bytes(attribution_png())

    files: list[dict[str, object]] = []
    for name, _color, role in VIDEO_SPECS:
        files.append(file_record(output / name, role, "video/mp4", codec="H.264", width=640, height=360,
                                 frameRate="25/1", frames=100, durationSeconds=4, color="BT.709 limited-range SDR"))
    for name, role in (("audio-1-440hz.wav", "synthetic 440 Hz nonhuman tone"),
                       ("audio-2-660hz-impulse.wav", "synthetic 660 Hz nonhuman tone with 5 ms impulse")):
        files.append(file_record(output / name, role, "audio/wav", codec="PCM signed 16-bit little-endian",
                                 sampleRateHz=SAMPLE_RATE, channels=1, frames=AUDIO_FRAMES,
                                 durationSeconds=AUDIO_SECONDS))
    files.append(file_record(captions, "two synthetic WebVTT cues", "text/vtt", cues=2))
    files.append(file_record(overlay, "owner-editable attribution placeholder; replace with genuine owner-authored content",
                             "image/png", width=OVERLAY_WIDTH, height=OVERLAY_HEIGHT, colorSpace="sRGB",
                             alpha="transparent outside placeholder panel", ownerAuthored=False))

    version = subprocess.run([ffmpeg, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, timeout=30, check=False)
    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.j18-multitrack.v1",
        "purpose": "Repository-local J18 TEST/DEV source preparation only",
        "scope": "LOCAL_TEST_AND_DEV_ONLY_INPUTS",
        "sourceRightsStatus": "NOT_PROVISIONED",
        "rightsRegistration": "NOT_PERFORMED",
        "policyCreated": False,
        "canonicalArtifactIds": False,
        "synthetic": True,
        "humanRecordingOrVoiceUsed": False,
        "thirdPartyMediaUsed": False,
        "files": files,
        "provenance": {
            "basis": "Generated locally by this recipe using FFmpeg lavfi signals and a generated placeholder PNG; no recording or third-party sample is read.",
            "generator": Path(__file__).name,
            "generatorSha256": sha256(Path(__file__).resolve()),
            "ffmpegVersion": version.stdout.splitlines()[0] if version.returncode == 0 and version.stdout else "UNKNOWN",
            "rightsBoundary": "Synthetic-byte provenance only; not a source-owner attestation, consent, legal decision, policy authorization, independent acceptance, canonical artifact/version identity, production qualification, or release approval.",
            "attributionOverlay": "ov-1-attribution-placeholder.png is not owner-authored evidence; the actual owner must replace or author the exact attribution artwork and establish its truthful provenance before use.",
        },
    }
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(output / "manifest.json")


if __name__ == "__main__":
    main()
