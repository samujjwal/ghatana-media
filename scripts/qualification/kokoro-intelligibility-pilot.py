"""Measure a bounded stock-voice pilot with an independent pinned recognizer.

The texts are original machine-authored test inputs. Recognition error is a
proxy for intelligibility and cannot establish human or app-domain quality.
Audio and transcripts stay in an owner-only temporary directory.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import time
import wave

ROOT = Path(__file__).resolve().parents[2]
TEXTS = (
    "The blue notebook is on the shelf beside the window.",
    "Please move the small box to the second table after lunch.",
    "The recording begins at nine thirty and ends at eleven.",
    "Turn left at the garden gate, then follow the narrow path.",
)
VOICE = "af_heart"
REVISION = "f3ff3571791e39611d31c381e3a41a3af07b4987"
PINS = {"kokoro-v1_0.pth": "496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4",
        "config.json": "5abb01e2403b072bf03d04fde160443e209d7a0dad49a423be15196b9b43c17f",
        "voices/af_heart.pt": "0ab5709b8ffab19bfd849cd11d98f75b60af7733253ad0d67b12382a102cb4ff",
        "LICENSE-Apache-2.0.txt": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def normalize(text):
    import re
    return " ".join(re.sub(r"[^a-z0-9' ]", " ", text.lower()).split())


def pcm_measurement(path):
    with wave.open(str(path), "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getcomptype()) != (1, 2, 24000, "NONE"):
            raise ValueError("expected mono 24 kHz PCM16 WAV")
        frames = audio.getnframes()
        if not 0 < frames <= 24000 * 60:
            raise ValueError("invalid audio duration")
        data = audio.readframes(frames)
        if len(data) != frames * 2:
            raise ValueError("truncated PCM")
    samples = struct.unpack("<" + "h" * frames, data)
    peak = max(abs(x) for x in samples)
    if peak == 0:
        raise ValueError("silent PCM")
    return {"durationSeconds": frames / 24000, "peak": peak,
            "rms": math.sqrt(sum(x * x for x in samples) / frames) / 32768,
            "clippedSamples": sum(x in (-32768, 32767) for x in samples), "sha256": sha256(path)}


def run_pilot(model_dir, python, whisper_bundle, ffmpeg):
    sys.path.insert(0, str(ROOT / "deploy/local-dev"))
    import whisper_tiny
    whisper_tiny.verified_overlay(whisper_bundle)
    pins = whisper_tiny.PINS
    model_dir = model_dir.resolve(strict=True)
    manifest_path = model_dir / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest.get("modelKey") != "kokoro-82m" or manifest.get("modelId") != "hexgrad/Kokoro-82M"
            or manifest.get("source", {}).get("revision") != REVISION
            or manifest.get("license", {}).get("spdx") != "Apache-2.0"
            or manifest.get("voiceCloning") != "NOT_SUPPORTED" or "en" not in manifest.get("verifiedLanguages", [])):
        raise ValueError("unexpected Kokoro model or voice policy")
    entries = {entry["path"]: entry for entry in manifest["files"]}
    for name in PINS:
        path = model_dir / name
        if (path.resolve(strict=True) != path or entries[name]["sha256"] != PINS[name]
                or sha256(path) != PINS[name]):
            raise ValueError("Kokoro file differs from its manifest")
    if entries["voices/" + VOICE + ".pt"]["role"] != "VOICE":
        raise ValueError("stock voice is not in the manifest")
    script = ROOT / "tools/model-runtimes/kokoro_synth.py"
    if sha256(script) != manifest["runtime"]["executableSha256"]:
        raise ValueError("Kokoro synthesis script differs from its manifest")
    bundle = whisper_bundle.resolve(strict=True)
    whisper = bundle / "runtimes/whisper-tiny-v1/whisper-cli"
    weights = bundle / "models" / pins["MODEL_KEY"] / "ggml-tiny.bin"
    environment = dict(os.environ, HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", CUDA_VISIBLE_DEVICES="",
                       OMP_NUM_THREADS="4", MKL_NUM_THREADS="4")
    whisper_environment = dict(environment, LD_LIBRARY_PATH=str(whisper.parent))
    rows, predictions, measurements = [], [], []
    with tempfile.TemporaryDirectory(prefix="media-kokoro-quality-") as temporary:
        directory = Path(temporary)
        for index, reference in enumerate(TEXTS):
            text = directory / f"{index}.txt"
            wav = directory / f"{index}.wav"
            pcm = directory / f"{index}-16k.wav"
            output = directory / f"{index}-recognized"
            text.write_text(reference, encoding="utf-8")
            started = time.monotonic()
            subprocess.run([python, "-I", script, "--model-dir", model_dir, "--voice", VOICE, "--lang", "a",
                            "--text-file", text, "--out", wav], env=environment, check=True, timeout=180,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            synthesis_seconds = time.monotonic() - started
            measurement = pcm_measurement(wav)
            subprocess.run([ffmpeg, "-nostdin", "-v", "error", "-y", "-i", wav, "-ar", "16000", "-ac", "1",
                            "-c:a", "pcm_s16le", pcm], check=True, timeout=30,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            started = time.monotonic()
            subprocess.run([whisper, "-m", weights, "-f", pcm, "-l", "en", "-t", "4", "-ng", "-np", "-oj", "-of", output],
                           env=whisper_environment, check=True, timeout=120,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            recognition_seconds = time.monotonic() - started
            result = json.loads(output.with_suffix(".json").read_text(encoding="utf-8"))
            hypothesis = " ".join(segment["text"] for segment in result["transcription"])
            rows.append({"clipId": str(index), "transcript": normalize(reference)})
            predictions.append({"clipId": str(index), "text": normalize(hypothesis)})
            measurements.append(dict(measurement, synthesisSeconds=synthesis_seconds,
                                     recognitionSeconds=recognition_seconds))
        scorer = Path(__file__).with_name("asr-scoring.mjs").resolve().as_uri()
        code = ("import {scoreLocale} from " + json.dumps(scorer) + ";"
                "let s=''; for await (const c of process.stdin) s+=c; "
                "const {rows,predictions}=JSON.parse(s); process.stdout.write(JSON.stringify(scoreLocale(rows,predictions)));")
        score = subprocess.run(["node", "--input-type=module", "-e", code], input=json.dumps({"rows": rows,
                               "predictions": predictions}), text=True, capture_output=True, check=True, timeout=30)
    return {"scope": "MACHINE_AUTHORED_ENGLISH_STOCK_VOICE_PILOT_ONLY", "qualification": "NOT_QUALIFIED",
            "modelRevision": manifest["source"]["revision"], "voice": VOICE,
            "kokoroWeightsSha256": entries["kokoro-v1_0.pth"]["sha256"], "voiceSha256": entries["voices/" + VOICE + ".pt"]["sha256"],
            "recognizerSha256": pins["WEIGHTS"], "runtimeSha256": pins["RUNTIME"],
            "referenceSha256": hashlib.sha256(json.dumps(TEXTS).encode()).hexdigest(),
            "scoring": json.loads(score.stdout), "measurements": measurements,
            "limitations": ["recognizer errors affect this proxy", "no human intelligibility assessment",
                            "no app-domain or multilingual qualification", "no product rights or consent implied"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("model-dir", "kokoro-python", "whisper-bundle", "ffmpeg"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(run_pilot(args.model_dir, args.kokoro_python, args.whisper_bundle, args.ffmpeg), sort_keys=True))
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, "Stock voice pilot failed (" + type(error).__name__ + ")\n")


if __name__ == "__main__":
    main()
