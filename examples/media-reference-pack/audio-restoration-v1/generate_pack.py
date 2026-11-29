#!/usr/bin/env python3
"""Generate a small deterministic, nonhuman PCM16 audio restoration pack."""

from __future__ import annotations

import math
import wave
from pathlib import Path


ROOT = Path(__file__).resolve().parent
SAMPLE_RATE = 48_000
DURATION_SECONDS = 2
FRAME_COUNT = SAMPLE_RATE * DURATION_SECONDS
TARGET_WHITE_NOISE_SNR_DB = 12.0
HUM_50_HZ_AMPLITUDE = 330.0
HUM_100_HZ_AMPLITUDE = 132.0
CLIP_FRACTION = 0.60
SEED = 20_261_129
NOISE_PREFIX_SEED = SEED + 1
NOISE_ONLY_PREFIX_SECONDS = 0.25
NOISE_ONLY_PREFIX_FRAMES = int(SAMPLE_RATE * NOISE_ONLY_PREFIX_SECONDS)


class SplitMix64:
    """Small fixed integer PRNG; no third-party random source or audio is used."""

    MASK = (1 << 64) - 1

    def __init__(self, seed: int) -> None:
        self.state = seed & self.MASK

    def uniform_minus_one_to_one(self) -> float:
        self.state = (self.state + 0x9E3779B97F4A7C15) & self.MASK
        value = self.state
        value = ((value ^ (value >> 30)) * 0xBF58476D1CE4E5B9) & self.MASK
        value = ((value ^ (value >> 27)) * 0x94D049BB133111EB) & self.MASK
        value ^= value >> 31
        unit = (value >> 11) / float(1 << 53)
        return 2.0 * unit - 1.0


def round_away_from_zero(value: float) -> int:
    return math.floor(value + 0.5) if value >= 0 else math.ceil(value - 0.5)


def clamp_pcm16(value: float) -> int:
    return max(-32_768, min(32_767, round_away_from_zero(value)))


def write_wav(path: Path, samples: list[int]) -> None:
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(SAMPLE_RATE)
        wav.writeframes(b"".join(int(sample).to_bytes(2, "little", signed=True) for sample in samples))


def make_clean_reference() -> list[int]:
    # Original harmonic signal; every frequency completes an integer number of
    # cycles over the two-second fixture. No recorded or model-generated audio.
    frequencies = ((250.0, 5_000.0), (500.0, 2_600.0), (1_000.0, 1_400.0), (1_750.0, 600.0))
    return [
        clamp_pcm16(sum(amplitude * math.sin(2.0 * math.pi * frequency * i / SAMPLE_RATE)
                        for frequency, amplitude in frequencies))
        for i in range(FRAME_COUNT)
    ]


def add_white_noise(clean: list[int]) -> list[int]:
    mean_square = sum(float(sample) * sample for sample in clean) / len(clean)
    sigma = math.sqrt(mean_square / (10.0 ** (TARGET_WHITE_NOISE_SNR_DB / 10.0)))
    random = SplitMix64(SEED)
    noisy = []
    for sample in clean:
        # The sum of twelve independent U[-1,1] terms divided by two has unit
        # variance. This avoids library PRNG and Gaussian implementations.
        unit_variance_noise = sum(random.uniform_minus_one_to_one() for _ in range(12)) / 2.0
        noisy.append(clamp_pcm16(sample + sigma * unit_variance_noise))
    return noisy


def make_noise_only_prefix(clean: list[int]) -> list[int]:
    """Generate an isolated noise-only span at the same target level as the noisy body."""
    mean_square = sum(float(sample) * sample for sample in clean) / len(clean)
    sigma = math.sqrt(mean_square / (10.0 ** (TARGET_WHITE_NOISE_SNR_DB / 10.0)))
    random = SplitMix64(NOISE_PREFIX_SEED)
    prefix = []
    for _ in range(NOISE_ONLY_PREFIX_FRAMES):
        unit_variance_noise = sum(random.uniform_minus_one_to_one() for _ in range(12)) / 2.0
        prefix.append(clamp_pcm16(sigma * unit_variance_noise))
    return prefix


def add_hum_and_clip(clean: list[int], noise_only: list[int]) -> list[int]:
    unbounded = []
    for i, (sample, noisy) in enumerate(zip(clean, noise_only, strict=True)):
        t = i / SAMPLE_RATE
        injected_noise = noisy - sample
        hum = (HUM_50_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 50.0 * t)
               + HUM_100_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 100.0 * t))
        unbounded.append(sample + injected_noise + hum)
    ceiling = CLIP_FRACTION * max(abs(value) for value in unbounded)
    return [clamp_pcm16(max(-ceiling, min(ceiling, value))) for value in unbounded]


def hard_clip(clean: list[int]) -> list[int]:
    ceiling = CLIP_FRACTION * max(abs(sample) for sample in clean)
    return [clamp_pcm16(max(-ceiling, min(ceiling, sample))) for sample in clean]


def main() -> None:
    clean = make_clean_reference()
    noise_only = add_white_noise(clean)
    noise_prefix = make_noise_only_prefix(clean)
    write_wav(ROOT / "clean-reference.wav", clean)
    write_wav(ROOT / "white-noise-12db.wav", noise_only)
    write_wav(ROOT / "hard-clipped.wav", hard_clip(clean))
    write_wav(ROOT / "noise-hum-clipped.wav", add_hum_and_clip(clean, noise_only))
    write_wav(ROOT / "rms-gate-clean-reference.wav", [0] * NOISE_ONLY_PREFIX_FRAMES + clean)
    write_wav(ROOT / "rms-gate-source-noise-prefix.wav", noise_prefix + noise_only)


if __name__ == "__main__":
    main()
