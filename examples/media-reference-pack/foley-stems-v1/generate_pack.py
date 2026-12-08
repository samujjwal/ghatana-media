#!/usr/bin/env python3
"""Generate an original, nonhuman, four-stem stereo PCM16 source pack."""

from __future__ import annotations

import hashlib
import json
import math
import random
import wave
from array import array
from pathlib import Path


ROOT = Path(__file__).resolve().parent
SAMPLE_RATE = 48_000
CHANNELS = 2
FRAMES = SAMPLE_RATE * 4
SEED = 17_202_612
TAU = math.tau


def clamp_sample(value: float) -> int:
    return max(-32_768, min(32_767, int(round(value * 32_767))))


def write_stereo_wav(name: str, samples: list[tuple[float, float]]) -> None:
    if len(samples) != FRAMES:
        raise ValueError(f"{name}: expected {FRAMES} stereo frames, got {len(samples)}")
    pcm = array("h")
    for left, right in samples:
        pcm.append(clamp_sample(left))
        pcm.append(clamp_sample(right))
    if pcm.itemsize != 2:
        raise RuntimeError("this generator requires 16-bit array('h') samples")
    if __import__("sys").byteorder != "little":
        pcm.byteswap()
    with wave.open(str(ROOT / name), "wb") as output:
        output.setnchannels(CHANNELS)
        output.setsampwidth(2)
        output.setframerate(SAMPLE_RATE)
        output.writeframes(pcm.tobytes())


def kick_stem() -> list[tuple[float, float]]:
    result = []
    beat = SAMPLE_RATE // 2
    duration = 0.24
    for index in range(FRAMES):
        offset = index % beat
        t = offset / SAMPLE_RATE
        if t >= duration:
            result.append((0.0, 0.0))
            continue
        phase = TAU * (92.0 * t - 42.0 * t * t / (2.0 * duration))
        body = 0.70 * math.exp(-17.0 * t) * math.sin(phase)
        click = 0.12 * math.exp(-900.0 * t) if offset < SAMPLE_RATE // 200 else 0.0
        result.append((body + click, body * 0.94 + click * 0.82))
    return result


def bass_stem() -> list[tuple[float, float]]:
    notes = (55.0, 55.0, 65.4064, 73.4162, 82.4069, 73.4162, 65.4064, 61.7354)
    beat = SAMPLE_RATE // 2
    result = []
    for index in range(FRAMES):
        beat_index, offset = divmod(index, beat)
        t = offset / SAMPLE_RATE
        note = notes[beat_index % len(notes)]
        attack = min(1.0, t / 0.018)
        release = min(1.0, max(0.0, (0.48 - t) / 0.07))
        envelope = attack * release
        phase = TAU * note * t
        signal = 0.48 * envelope * (math.sin(phase) + 0.20 * math.sin(2.0 * phase))
        result.append((signal * 0.98, signal))
    return result


def pad_stem() -> list[tuple[float, float]]:
    chords = (
        (220.0, 261.6256, 329.6276),
        (174.6141, 220.0, 261.6256),
        (130.8128, 164.8138, 196.0),
        (196.0, 246.9417, 293.6648),
    )
    chord_frames = SAMPLE_RATE
    result = []
    for index in range(FRAMES):
        chord_index, offset = divmod(index, chord_frames)
        t = offset / SAMPLE_RATE
        fade_in = min(1.0, t / 0.12)
        fade_out = min(1.0, max(0.0, (1.0 - t) / 0.10))
        envelope = fade_in * fade_out
        notes = chords[chord_index % len(chords)]
        left = sum(math.sin(TAU * frequency * t) for frequency in notes) / len(notes)
        right = sum(math.sin(TAU * frequency * (t + 0.00019)) for frequency in notes) / len(notes)
        result.append((0.28 * envelope * left, 0.28 * envelope * right))
    return result


def texture_stem() -> list[tuple[float, float]]:
    rng = random.Random(SEED)
    filtered_left = 0.0
    filtered_right = 0.0
    beat = SAMPLE_RATE // 2
    result = []
    for index in range(FRAMES):
        offset = index % beat
        t = offset / SAMPLE_RATE
        # Short, seeded filtered-noise swells land between the kick beats.
        burst_t = t - 0.25
        gate = math.exp(-24.0 * burst_t) if offset >= beat // 2 else 0.0
        filtered_left = 0.88 * filtered_left + 0.12 * rng.uniform(-1.0, 1.0)
        filtered_right = 0.88 * filtered_right + 0.12 * rng.uniform(-1.0, 1.0)
        result.append((0.24 * gate * filtered_left, 0.24 * gate * filtered_right))
    return result


def file_entry(name: str, role: str, gain: float, pan: float) -> dict[str, object]:
    path = ROOT / name
    data = path.read_bytes()
    return {
        "filename": name,
        "sourceVersionLabel": f"foley-stems-v1/{name.removesuffix('.wav')}@1",
        "role": role,
        "gain": gain,
        "pan": pan,
        "container": "RIFF/WAVE PCM",
        "sampleRateHz": SAMPLE_RATE,
        "channels": CHANNELS,
        "bitsPerSample": 16,
        "frameCount": FRAMES,
        "durationSeconds": FRAMES / SAMPLE_RATE,
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


def main() -> None:
    sources = (
        ("kick.wav", "low-frequency percussion", 1.0, 0.0, kick_stem),
        ("bass.wav", "tonal bass", 0.85, 0.0, bass_stem),
        ("pad.wav", "chord pad", 0.80, 0.0, pad_stem),
        ("texture.wav", "seeded filtered-noise percussion", 0.75, 0.0, texture_stem),
    )
    for name, _role, _gain, _pan, render in sources:
        write_stereo_wav(name, render())
    manifest = {
        "packId": "foley-stems-v1",
        "sourceKind": "ORIGINAL_NONHUMAN",
        "creatorMethod": "first-principles deterministic synthesis; no recordings, samples, speech, models, or third-party audio",
        "generator": "generate_pack.py",
        "generatorVersion": 1,
        "seed": SEED,
        "sampleClock": {
            "sampleRateHz": SAMPLE_RATE,
            "channels": CHANNELS,
            "bitsPerSample": 16,
            "frameCount": FRAMES,
            "durationSeconds": FRAMES / SAMPLE_RATE,
            "format": "PCM_S16LE",
        },
        "rightsRegistration": "NOT_PERFORMED",
        "authorityNote": "Original source provenance only. No Media source-rights record, mastering-profile approval, quality qualification, or delivery authority is asserted.",
        "files": [file_entry(name, role, gain, pan) for name, role, gain, pan, _render in sources],
    }
    (ROOT / "manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    main()
