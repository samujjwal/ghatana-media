#!/usr/bin/env python3
"""Generate a nonpersonal, amplitude-driven vector face over the pinned J-16 stock PCM."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT / "j16-generated-stock-v2"
OUTPUT = ROOT / "j16-animated-stock-v3"
PCM_SHA256 = "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe"
FPS = 20
WIDTH, HEIGHT = 640, 360


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def frame(path, aperture):
    pixels = bytearray(bytes((24, 40, 62)) * WIDTH * HEIGHT)

    def ellipse(cx, cy, rx, ry, color):
        for y in range(max(0, cy - ry), min(HEIGHT, cy + ry + 1)):
            half = int(rx * math.sqrt(max(0, 1 - ((y - cy) / ry) ** 2)))
            left, right = max(0, cx - half), min(WIDTH, cx + half + 1)
            offset = (y * WIDTH + left) * 3
            pixels[offset:offset + (right - left) * 3] = bytes(color) * (right - left)

    ellipse(320, 169, 105, 139, (241, 187, 143))
    ellipse(281, 139, 15, 10, (245, 222, 185))
    ellipse(359, 139, 15, 10, (245, 222, 185))
    ellipse(281, 139, 6, 8, (40, 48, 59))
    ellipse(359, 139, 6, 8, (40, 48, 59))
    ellipse(320, 178, 8, 13, (218, 151, 112))
    # The mouth is the only dark feature in its measurement region.
    ellipse(320, 218, 25, aperture, (42, 21, 26))
    path.write_bytes(f"P6\n{WIDTH} {HEIGHT}\n255\n".encode() + pixels)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    source = SOURCE / "stock-speech.wav"
    assert sha(source) == PCM_SHA256
    if args.check:
        manifest = json.loads((OUTPUT / "manifest.json").read_text())
        assert manifest["generatorSha256"] == sha(Path(__file__))
        assert manifest["source"]["pcmSha256"] == PCM_SHA256
        assert manifest["source"]["manifestSha256"] == sha(SOURCE / "manifest.json")
        assert manifest["videoSha256"] == sha(OUTPUT / "source.mp4")
        return
    with wave.open(str(source), "rb") as audio:
        assert (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) == (1, 2, 24000)
        pcm = audio.readframes(audio.getnframes())
    samples = struct.unpack(f"<{len(pcm) // 2}h", pcm)
    assert len(samples) % (24000 // FPS) == 0
    step = 24000 // FPS
    rms = [math.sqrt(sum(x * x for x in samples[i:i + step]) / step) for i in range(0, len(samples), step)]
    peak = max(rms)
    assert peak > 0
    OUTPUT.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="j16-face-") as tmp:
        directory = Path(tmp)
        for i, energy in enumerate(rms):
            frame(directory / f"frame-{i:04d}.ppm", 1 + round(13 * energy / peak))
        subprocess.run([args.ffmpeg, "-nostdin", "-v", "error", "-y", "-framerate", str(FPS),
                        "-i", str(directory / "frame-%04d.ppm"), "-i", str(source), "-map", "0:v:0", "-map", "1:a:0",
                        "-c:v", "libx264", "-threads", "1", "-preset", "medium", "-crf", "18", "-pix_fmt", "yuv420p",
                        "-c:a", "alac", "-map_metadata", "-1", "-movflags", "+faststart", str(OUTPUT / "source.mp4")], check=True)
    manifest = {"schemaVersion": "ghatana.media.j16-animated-stock-source.v3", "scope": "DEV_ONLY",
                "source": {"pcmPath": str(source.relative_to(ROOT)), "pcmSha256": PCM_SHA256,
                           "manifestSha256": sha(SOURCE / "manifest.json")},
                "generatorSha256": sha(Path(__file__)), "videoSha256": sha(OUTPUT / "source.mp4"),
                "video": "Original vector face, mouth aperture driven by each 50 ms stock PCM RMS window; H.264",
                "audio": "Unchanged synthetic Kokoro af_heart stock speech, lossless ALAC",
                "humanConsent": "NOT_APPLICABLE", "visualScope": "Synthetic activity only, no human or phonetic lip-sync claim"}
    (OUTPUT / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
