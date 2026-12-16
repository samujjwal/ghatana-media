#!/usr/bin/env python3
"""Build J-16's authored title card and lossless source-clock stock narration."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parent
INPUT = ROOT / "j03-generated-stock-v1/stock-speech.wav"
OUT = ROOT / "j16-generated-stock-v2"
INPUT_SHA = "635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef"
GLYPHS = {
    "B": "11110 10001 10001 11110 10001 10001 11110", "I": "11111 00100 00100 00100 00100 00100 11111",
    "G": "01110 10001 10000 10111 10001 10001 01110", "U": "10001 10001 10001 10001 10001 10001 01110",
    "C": "01111 10000 10000 10000 10000 10000 01111", "K": "10001 10010 10100 11000 10100 10010 10001",
    "N": "10001 11001 10101 10011 10001 10001 10001", "Y": "10001 10001 01010 00100 00100 00100 00100",
    "O": "01110 10001 10001 10001 10001 10001 01110", "P": "11110 10001 10001 11110 10000 10000 10000",
    "R": "11110 10001 10001 11110 10100 10010 10001", "T": "11111 00100 00100 00100 00100 00100 00100",
    "S": "01111 10000 10000 01110 00001 00001 11110",
    "E": "11111 10000 10000 11110 10000 10000 11111",
    " ": "00000 00000 00000 00000 00000 00000 00000",
}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def card(path):
    width, height = 640, 360
    pixels = bytearray(bytes((20, 30, 48)) * width * height)
    def rect(x, y, w, h, color):
        for row in range(y, y + h):
            start = (row * width + x) * 3
            pixels[start:start + w * 3] = bytes(color) * w
    def text(value, x, y, scale):
        for char in value:
            for row, bits in enumerate(GLYPHS[char].split()):
                for col, bit in enumerate(bits):
                    if bit == "1":
                        rect(x + col * scale, y + row * scale, scale, scale, (246, 211, 102))
            x += 6 * scale
    text("BIG BUCK BUNNY", 32, 48, 6)
    text("STOCK REPORT", 32, 130, 5)
    rect(32, 230, 390, 12, (70, 150, 190))
    rect(32, 256, 250, 12, (70, 150, 190))
    path.write_bytes(f"P6\n{width} {height}\n255\n".encode() + pixels)


def pcm(path):
    with wave.open(str(path), "rb") as audio:
        assert (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) == (1, 2, 24000)
        return audio.readframes(audio.getnframes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    assert sha(INPUT) == INPUT_SHA
    if args.check:
        manifest = json.loads((OUT / "manifest.json").read_text())
        assert manifest["source"]["sha256"] == INPUT_SHA
        assert manifest["generatorSha256"] == sha(Path(__file__))
        assert all(sha(OUT / name) == digest for name, digest in manifest["files"].items())
        assert pcm(OUT / "stock-speech.wav") == bytes(12000) + pcm(INPUT) + bytes(12000)
    else:
        OUT.mkdir(exist_ok=True)
        with wave.open(str(OUT / "stock-speech.wav"), "wb") as audio:
            audio.setnchannels(1)
            audio.setsampwidth(2)
            audio.setframerate(24000)
            audio.writeframes(bytes(12000) + pcm(INPUT) + bytes(12000))
        with tempfile.TemporaryDirectory() as tmp:
            frame = Path(tmp) / "card.ppm"
            card(frame)
            subprocess.run([args.ffmpeg, "-nostdin", "-v", "error", "-y", "-loop", "1", "-framerate", "10",
                            "-i", str(frame), "-i", str(OUT / "stock-speech.wav"), "-map", "0:v:0", "-map", "1:a:0",
                            "-c:v", "libx264", "-threads", "1", "-preset", "medium", "-tune", "stillimage",
                            "-pix_fmt", "yuv420p", "-c:a", "alac", "-map_metadata", "-1", "-t",
                            f"{len(pcm(OUT / 'stock-speech.wav')) / 48000:.6f}",
                            "-movflags", "+faststart", str(OUT / "source.mp4")], check=True)
        files = {name: sha(OUT / name) for name in ("stock-speech.wav", "source.mp4")}
        manifest = {"schemaVersion": "ghatana.media.j16-stock-source.v2", "scope": "DEV_ONLY",
                    "source": {"path": str(INPUT.relative_to(ROOT)), "sha256": INPUT_SHA,
                               "manifestSha256": sha(INPUT.parent / "manifest.json")},
                    "generatorSha256": sha(Path(__file__)), "files": files,
                    "video": "Programmatically authored title card and shapes; H.264 video, lossless ALAC audio",
                    "audio": "J-03 synthetic Kokoro-82M af_heart stock speech with 250 ms silence at each end; no human performance or cloning",
                    "referenceText": "Big Buck Bunny is by the Blender Foundation. The music and tone are from Kenney.",
                    "humanConsent": "NOT_APPLICABLE"}
        (OUT / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    probe = subprocess.check_output(["ffprobe", "-v", "error", "-show_entries",
        "stream=codec_type,start_time,duration", "-of", "json", str(OUT / "source.mp4")])
    streams = json.loads(probe)["streams"]
    video = next(s for s in streams if s["codec_type"] == "video")
    audio = next(s for s in streams if s["codec_type"] == "audio")
    assert float(video["start_time"]) == float(audio["start_time"]) == 0
    assert float(video["duration"]) + 1e-6 >= float(audio["duration"])
    assert abs(float(audio["duration"]) - len(pcm(OUT / "stock-speech.wav")) / 48000) < 1e-6
    with tempfile.TemporaryDirectory() as tmp:
        decoded = Path(tmp) / "decoded.wav"
        subprocess.run([args.ffmpeg, "-nostdin", "-v", "error", "-y", "-i", str(OUT / "source.mp4"),
                        "-map", "0:a:0", "-c:a", "pcm_s16le", str(decoded)], check=True)
        assert pcm(decoded) == pcm(OUT / "stock-speech.wav"), "video audio must match the exact source clock"


if __name__ == "__main__":
    main()
