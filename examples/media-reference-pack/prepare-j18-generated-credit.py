#!/usr/bin/env python3
"""Prepare a machine-authored J18 DEV credit graphic and stock narration.

This alternative never supplies the owner-authored PXD-299 overlay or grants rights.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / "examples/media-reference-pack/j18-licensed-v1/prepared"
REVISION = "f3ff3571791e39611d31c381e3a41a3af07b4987"
FONT_SHA = "e1d733afbbfce842a1b43dced0c9885a76a4e67290dc7e690c4e9b76ebfc7d23"
MODEL_FILES = {
    "kokoro-v1_0.pth": "496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4",
    "config.json": "5abb01e2403b072bf03d04fde160443e209d7a0dad49a423be15196b9b43c17f",
    "voices/af_heart.pt": "0ab5709b8ffab19bfd849cd11d98f75b60af7733253ad0d67b12382a102cb4ff",
}
NARRATION = "Big Buck Bunny is by the Blender Foundation. The music and tone are from Kenney."
RATE = 24_000
FRAMES = 8 * RATE


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def require(path, expected):
    if not Path(path).is_file() or sha(path) != expected:
        raise ValueError("PINNED_INPUT_MISMATCH: " + Path(path).name)


def graphic(path, font_path):
    from PIL import Image, ImageDraw, ImageFont
    image = Image.new("RGBA", (600, 68), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((0, 0, 599, 67), radius=8, fill=(14, 29, 44, 238))
    for text, size, y in (("Big Buck Bunny  |  Blender Foundation", 19, 7),
                          ("CC BY 3.0  |  Excerpts retimed and edited", 15, 36)):
        font = ImageFont.truetype(str(font_path), size)
        if draw.textbbox((0, 0), text, font=font)[2] > 572:
            raise ValueError("CREDIT_TEXT_EXCEEDS_GRAPHIC")
        draw.text((14, y), text, fill=(255, 255, 255, 255), font=font)
    image.save(path, format="PNG")


def narration(output, model, python):
    manifest = json.loads((model / "manifest.json").read_text())
    if (manifest["modelId"] != "hexgrad/Kokoro-82M" or manifest["source"]["revision"] != REVISION
            or manifest["license"]["spdx"] != "Apache-2.0"):
        raise ValueError("KOKORO_IDENTITY_MISMATCH")
    runtime = ROOT / "tools/model-runtimes/kokoro_synth.py"
    require(runtime, manifest["runtime"]["executableSha256"])
    for name, digest in MODEL_FILES.items():
        require(model / name, digest)
    with tempfile.TemporaryDirectory() as temp:
        text, wav = Path(temp) / "text.txt", Path(temp) / "voice.wav"
        text.write_text(NARRATION, encoding="utf-8")
        env = {**os.environ, "HF_HUB_OFFLINE": "1", "TRANSFORMERS_OFFLINE": "1",
               "OMP_NUM_THREADS": "3", "MKL_NUM_THREADS": "3"}
        subprocess.run([str(python), "-I", str(runtime), "--model-dir", str(model), "--voice", "af_heart",
                        "--lang", "a", "--text-file", str(text), "--out", str(wav)],
                       env=env, check=True, stdout=subprocess.DEVNULL, timeout=240)
        with wave.open(str(wav), "rb") as source:
            if (source.getnchannels(), source.getsampwidth(), source.getframerate()) != (1, 2, RATE):
                raise ValueError("UNEXPECTED_PCM_FORMAT")
            samples = source.getnframes()
            pcm = source.readframes(samples)
        offset = RATE // 4
        if not RATE // 4 <= samples <= FRAMES - offset:
            raise ValueError("NARRATION_EXCEEDS_8_SECOND_CLOCK")
        with wave.open(str(output), "wb") as target:
            target.setnchannels(1); target.setsampwidth(2); target.setframerate(RATE)
            target.writeframes(b"\0\0" * offset + pcm + b"\0\0" * (FRAMES - offset - samples))
        return {"startSample": offset, "endSampleExclusive": offset + samples, "text": NARRATION}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("model-dir", "kokoro-python", "font", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise SystemExit("Refusing to overwrite an existing source pack")
    require(args.font, FONT_SHA)
    manifest_path = PACK / "manifest.json"
    licensed = json.loads(manifest_path.read_text())
    if licensed["packId"] != "J18-LICENSED-BBB-KENNEY-v1":
        raise ValueError("J18_SOURCE_PACK_MISMATCH")
    for item in licensed["files"]:
        require(PACK / item["path"], item["sha256"])
    args.output.mkdir(parents=True)
    overlay, audio = args.output / "generated-credit.png", args.output / "stock-narration.wav"
    graphic(overlay, args.font)
    interval = narration(audio, args.model_dir, args.kokoro_python)
    manifest = {
        "schemaVersion": "ghatana.media.j18-generated-creative.v1",
        "scope": "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE",
        "ownerAuthored": False, "satisfiesPxd299OwnerOverlay": False,
        "generator": {"path": Path(__file__).name, "sha256": sha(__file__), "fontSha256": FONT_SHA},
        "sourcePack": {"path": str(manifest_path.relative_to(ROOT)), "sha256": sha(manifest_path)},
        "voice": {"modelId": "hexgrad/Kokoro-82M", "revision": REVISION, "spdxLicense": "Apache-2.0",
                  "voice": "af_heart", "files": MODEL_FILES, "cloning": False},
        "clock": {"sampleRate": RATE, "sampleFrames": FRAMES, "channels": 1, "bitsPerSample": 16},
        "speechInterval": interval,
        "files": [{"path": p.name, "sha256": sha(p), "sizeBytes": p.stat().st_size,
                   "contentType": kind} for p, kind in ((overlay, "image/png"), (audio, "audio/wav"))],
        "boundary": "Machine-authored graphic and synthetic stock narration. No owner authorship, "
                    "human consent, registered rights, review or J18 acceptance is asserted.",
    }
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
