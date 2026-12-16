#!/usr/bin/env python3
"""Prepare an exact six second, lossless J-03 crop of the generated stock WAV."""
import hashlib
import json
from pathlib import Path
import wave

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT / "j18-generated-creative-v1"
OUTPUT = ROOT / "j03-generated-stock-v1"
SOURCE_SHA256 = "8a498be225f2e634f800f15fabcbb62773099a31617d5cd2f17dfa6dab0f1662"


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    audio = SOURCE / "stock-narration.wav"
    if sha(audio) != SOURCE_SHA256:
        raise ValueError("generated stock source digest differs")
    original = json.loads((SOURCE / "manifest.json").read_text())
    if (original["voice"]["cloning"] is not False or original["voice"]["spdxLicense"] != "Apache-2.0"
            or original["speechInterval"]["endSampleExclusive"] > 144000):
        raise ValueError("unexpected synthetic source provenance")
    OUTPUT.mkdir(exist_ok=True)
    target = OUTPUT / "stock-speech.wav"
    with wave.open(str(audio), "rb") as src:
        if (src.getnchannels(), src.getsampwidth(), src.getframerate()) != (1, 2, 24000):
            raise ValueError("unexpected source PCM format")
        with wave.open(str(target), "wb") as dst:
            dst.setparams((1, 2, 24000, 144000, "NONE", "not compressed"))
            dst.writeframes(src.readframes(144000))
    manifest = {"schemaVersion": "ghatana.media.j03-generated-stock.v1", "scope": "DEV_ONLY",
                "origin": "LOSSLESS_CROP_OF_SYNTHETIC_STOCK_SPEECH", "humanConsent": "NOT_APPLICABLE",
                "source": {"path": str(audio.relative_to(ROOT)), "sha256": SOURCE_SHA256,
                           "manifestSha256": sha(SOURCE / "manifest.json")},
                "generator": {"path": Path(__file__).name, "sha256": sha(Path(__file__))},
                "voice": original["voice"], "referenceText": original["speechInterval"]["text"],
                "crop": {"startSample": 0, "endSampleExclusive": 144000, "sampleRate": 24000},
                "file": {"path": target.name, "sha256": sha(target), "sizeBytes": target.stat().st_size}}
    (OUTPUT / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
