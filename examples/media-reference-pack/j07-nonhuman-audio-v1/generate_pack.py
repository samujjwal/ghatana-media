#!/usr/bin/env python3
"""Generate the original nonhuman J07 clean/degraded local WAV reference pair."""

from __future__ import annotations

import hashlib
import json
import math
import wave
from pathlib import Path


ROOT = Path(__file__).resolve().parent
SAMPLE_RATE_HZ = 24_000
DURATION_SECONDS = 8
FRAME_COUNT = SAMPLE_RATE_HZ * DURATION_SECONDS
SEED = 20_261_207
TARGET_NOISE_SNR_DB = 12.0
HUM_50_HZ_AMPLITUDE = 330.0
HUM_100_HZ_AMPLITUDE = 132.0
CLIP_FRACTION = 0.60
SPLITMIX_MASK = (1 << 64) - 1


class SplitMix64:
    """Fixed integer PRNG so the recipe has no library or external audio input."""

    def __init__(self, seed: int) -> None:
        self.state = seed & SPLITMIX_MASK

    def uniform_minus_one_to_one(self) -> float:
        self.state = (self.state + 0x9E3779B97F4A7C15) & SPLITMIX_MASK
        value = self.state
        value = ((value ^ (value >> 30)) * 0xBF58476D1CE4E5B9) & SPLITMIX_MASK
        value = ((value ^ (value >> 27)) * 0x94D049BB133111EB) & SPLITMIX_MASK
        value ^= value >> 31
        return 2.0 * ((value >> 11) / float(1 << 53)) - 1.0


def round_away_from_zero(value: float) -> int:
    return math.floor(value + 0.5) if value >= 0 else math.ceil(value - 0.5)


def clamp_pcm16(value: float) -> int:
    return max(-32_768, min(32_767, round_away_from_zero(value)))


def clean_reference() -> list[int]:
    """Eight-second modulated three-tone signal; contains no speech or recording."""
    result: list[int] = []
    for index in range(FRAME_COUNT):
        time_seconds = index / SAMPLE_RATE_HZ
        envelope = (0.62 + 0.22 * math.sin(2.0 * math.pi * 0.25 * time_seconds)
                    + 0.08 * math.sin(2.0 * math.pi * 0.50 * time_seconds))
        signal = (6_800.0 * math.sin(2.0 * math.pi * 197.0 * time_seconds)
                  + 3_100.0 * math.sin(2.0 * math.pi * 571.0 * time_seconds)
                  + 1_200.0 * math.sin(2.0 * math.pi * 1_337.0 * time_seconds))
        result.append(clamp_pcm16(envelope * signal))
    return result


def degraded_source(clean: list[int]) -> list[int]:
    clean_power = sum(float(sample) * sample for sample in clean) / len(clean)
    noise_sigma = math.sqrt(clean_power / (10.0 ** (TARGET_NOISE_SNR_DB / 10.0)))
    random = SplitMix64(SEED)
    unbounded: list[float] = []
    for index, sample in enumerate(clean):
        time_seconds = index / SAMPLE_RATE_HZ
        # Twelve U[-1,1] draws divided by two have unit variance. Add 50/100 Hz
        # hum, then clip to 60% of this exact degraded signal's peak.
        unit_variance_noise = sum(random.uniform_minus_one_to_one() for _ in range(12)) / 2.0
        hum = (HUM_50_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 50.0 * time_seconds)
               + HUM_100_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 100.0 * time_seconds))
        unbounded.append(sample + noise_sigma * unit_variance_noise + hum)
    ceiling = CLIP_FRACTION * max(abs(value) for value in unbounded)
    return [clamp_pcm16(max(-ceiling, min(ceiling, value))) for value in unbounded]


def write_wav(path: Path, samples: list[int]) -> None:
    pcm = b"".join(sample.to_bytes(2, "little", signed=True) for sample in samples)
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(SAMPLE_RATE_HZ)
        output.writeframes(pcm)


def read_wav(path: Path) -> list[int]:
    with wave.open(str(path), "rb") as source:
        if (source.getcomptype() != "NONE" or source.getnchannels() != 1
                or source.getsampwidth() != 2 or source.getframerate() != SAMPLE_RATE_HZ
                or source.getnframes() != FRAME_COUNT):
            raise ValueError(f"unexpected PCM16 mono WAV shape: {path.name}")
        raw = source.readframes(FRAME_COUNT)
    return [int.from_bytes(raw[offset:offset + 2], "little", signed=True)
            for offset in range(0, len(raw), 2)]


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def snr_db(signal: list[int], reference: list[int]) -> float:
    signal_power = sum(float(value) * value for value in reference)
    error_power = sum(float(value - ref) * (value - ref)
                      for value, ref in zip(signal, reference, strict=True))
    if signal_power <= 0 or error_power <= 0:
        raise ValueError("reference and degradation error must have positive energy")
    return 10.0 * math.log10(signal_power / error_power)


def plateau_samples(samples: list[int]) -> int:
    peak = max(abs(sample) for sample in samples)
    floor = max(1_024, peak // 4)
    total = 0
    index = 0
    while index < len(samples):
        end = index + 1
        while end < len(samples) and samples[end] == samples[index]:
            end += 1
        if end - index >= 3 and abs(samples[index]) >= floor:
            total += end - index
        index = end
    return total


def file_record(path: Path, role: str) -> dict[str, object]:
    return {
        "path": path.name,
        "role": role,
        "bytes": path.stat().st_size,
        "sha256": sha256(path),
        "container": "RIFF/WAVE PCM",
        "codec": "PCM signed 16-bit little-endian",
        "sampleRateHz": SAMPLE_RATE_HZ,
        "channels": 1,
        "frames": FRAME_COUNT,
        "durationSeconds": DURATION_SECONDS,
    }


def main() -> None:
    clean = clean_reference()
    degraded = degraded_source(clean)
    clean_path = ROOT / "clean-reference.wav"
    degraded_path = ROOT / "degraded-source.wav"
    write_wav(clean_path, clean)
    write_wav(degraded_path, degraded)

    # Independently reopen the emitted bytes before writing their provenance.
    decoded_clean = read_wav(clean_path)
    decoded_degraded = read_wav(degraded_path)
    if decoded_clean != clean or decoded_degraded != degraded:
        raise ValueError("WAV round-trip changed decoded PCM samples")

    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.j07-nonhuman-audio.v1",
        "purpose": "Repository-local J07 TEST/DEV input preparation only",
        "scope": "LOCAL_TEST_AND_DEV_ONLY_INPUTS",
        "sourceRightsStatus": "NOT_PROVISIONED",
        "rightsRegistration": "NOT_PERFORMED",
        "canonicalArtifactIds": False,
        "files": [
            file_record(clean_path, "clean nonhuman mathematical PCM reference"),
            file_record(degraded_path, "degraded version of the exact clean PCM reference"),
        ],
        "recipe": {
            "cleanSignal": ("Eight-second mono three-tone signal at 197, 571, and 1337 Hz; "
                            "amplitude envelope 0.62 + 0.22*sin(2*pi*0.25*t) + "
                            "0.08*sin(2*pi*0.50*t); PCM16 round-away-from-zero."),
            "degradation": ("Add SplitMix64 seeded noise (seed 20261207; each frame sums twelve "
                            "U[-1,1] values and divides by two) scaled to 12 dB input SNR, "
                            "add 50 Hz hum amplitude 330 and 100 Hz hum amplitude 132, then "
                            "hard-clip at 60% of the unbounded degraded peak."),
            "seed": SEED,
            "targetNoiseSnrDbBeforeHumAndClipping": TARGET_NOISE_SNR_DB,
            "hum50HzAmplitudePcm": HUM_50_HZ_AMPLITUDE,
            "hum100HzAmplitudePcm": HUM_100_HZ_AMPLITUDE,
            "clipFraction": CLIP_FRACTION,
        },
        "measuredInput": {
            "degradedSnrAgainstCleanDb": snr_db(decoded_degraded, decoded_clean),
            "cleanClippedPlateauSamples": plateau_samples(decoded_clean),
            "degradedClippedPlateauSamples": plateau_samples(decoded_degraded),
        },
        "provenance": {
            "basis": ("Generated by the included deterministic Python standard-library recipe. "
                      "No recording, human voice, speech, model output, or third-party sample is used."),
            "generator": "generate_pack.py",
            "generatorSha256": sha256(ROOT / "generate_pack.py"),
            "rightsBoundary": ("This provenance describes local generated bytes only. It is not a "
                              "legal rights decision, source-owner attestation, consent, "
                              "independent acceptance, canonical artifact/version identity, "
                              "production qualification, or release approval."),
        },
    }
    (ROOT / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
