#!/usr/bin/env python3
"""Independently decode, measure, and hash the checked-in PCM16 reference pack."""

from __future__ import annotations

import hashlib
import json
import math
import wave
from pathlib import Path


ROOT = Path(__file__).resolve().parent
SAMPLE_RATE = 48_000
FRAME_COUNT = 96_000
TARGET_WHITE_NOISE_SNR_DB = 12.0
PHASE_FREQUENCY_HZ = 250.0
SEARCH_LAG_SAMPLES = 96
NOISE_PREFIX_SEED = 20_261_130
NOISE_ONLY_PREFIX_FRAMES = 12_000
PAIRED_FRAME_COUNT = NOISE_ONLY_PREFIX_FRAMES + FRAME_COUNT


def read_wav(path: Path, expected_frames: int = FRAME_COUNT) -> list[int]:
    with wave.open(str(path), "rb") as wav:
        assert wav.getcomptype() == "NONE", f"compressed WAV: {path.name}"
        assert wav.getnchannels() == 1, f"channels: {path.name}"
        assert wav.getsampwidth() == 2, f"sample width: {path.name}"
        assert wav.getframerate() == SAMPLE_RATE, f"sample rate: {path.name}"
        assert wav.getnframes() == expected_frames, f"frame count: {path.name}"
        raw = wav.readframes(expected_frames)
    return [int.from_bytes(raw[i:i + 2], "little", signed=True) for i in range(0, len(raw), 2)]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(128 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def snr_db(signal: list[int], reference: list[int]) -> float:
    reference_energy = sum(float(value) * value for value in reference)
    error_energy = sum(float(value - ref) * (value - ref) for value, ref in zip(signal, reference, strict=True))
    if reference_energy == 0 or error_energy == 0:
        raise AssertionError("reference and error energy must both be positive")
    return 10.0 * math.log10(reference_energy / error_energy)


def clipped_plateau_samples(samples: list[int]) -> int:
    peak = max(abs(value) for value in samples)
    floor = max(1_024, peak // 4)
    total = 0
    i = 0
    while i < len(samples):
        end = i + 1
        while end < len(samples) and samples[end] == samples[i]:
            end += 1
        run = end - i
        if run >= 3 and abs(samples[i]) >= floor:
            total += run
        i = end
    return total


def best_lag(signal: list[int], reference: list[int]) -> int:
    best = (float("-inf"), 0)
    for lag in range(-SEARCH_LAG_SAMPLES, SEARCH_LAG_SAMPLES + 1):
        if lag < 0:
            pairs = zip(signal[-lag:], reference[:lag], strict=True)
        elif lag > 0:
            pairs = zip(signal[:-lag], reference[lag:], strict=True)
        else:
            pairs = zip(signal, reference, strict=True)
        score = sum(float(a) * b for a, b in pairs)
        if score > best[0]:
            best = (score, lag)
    return best[1]


def phase_radians(samples: list[int]) -> float:
    sin_sum = 0.0
    cos_sum = 0.0
    angular_step = 2.0 * math.pi * PHASE_FREQUENCY_HZ / SAMPLE_RATE
    for index, sample in enumerate(samples):
        angle = angular_step * index
        sin_sum += sample * math.sin(angle)
        cos_sum += sample * math.cos(angle)
    return math.atan2(cos_sum, sin_sum)


def phase_delta_degrees(signal: list[int], reference: list[int]) -> float:
    delta = phase_radians(signal) - phase_radians(reference)
    wrapped = (delta + math.pi) % (2.0 * math.pi) - math.pi
    return math.degrees(wrapped)


def expected_noise_prefix(clean: list[int]) -> list[int]:
    """Independently reproduce only the deterministic noise-only prefix recipe."""
    mean_square = sum(float(value) * value for value in clean) / len(clean)
    sigma = math.sqrt(mean_square / (10.0 ** (TARGET_WHITE_NOISE_SNR_DB / 10.0)))
    state = NOISE_PREFIX_SEED & ((1 << 64) - 1)
    expected = []
    for _ in range(NOISE_ONLY_PREFIX_FRAMES):
        unit_variance_noise = 0.0
        for _ in range(12):
            state = (state + 0x9E3779B97F4A7C15) & ((1 << 64) - 1)
            value = state
            value = ((value ^ (value >> 30)) * 0xBF58476D1CE4E5B9) & ((1 << 64) - 1)
            value = ((value ^ (value >> 27)) * 0x94D049BB133111EB) & ((1 << 64) - 1)
            value ^= value >> 31
            unit_variance_noise += 2.0 * ((value >> 11) / float(1 << 53)) - 1.0
        sample = sigma * unit_variance_noise / 2.0
        rounded = math.floor(sample + 0.5) if sample >= 0 else math.ceil(sample - 0.5)
        expected.append(max(-32_768, min(32_767, rounded)))
    return expected


def rms(samples: list[int]) -> float:
    return math.sqrt(sum(float(value) * value for value in samples) / len(samples))


def file_entry(name: str, role: str) -> dict[str, object]:
    path = ROOT / name
    return {"path": name, "role": role, "bytes": path.stat().st_size, "sha256": sha256(path)}


def main() -> None:
    clean = read_wav(ROOT / "clean-reference.wav")
    noise_only = read_wav(ROOT / "white-noise-12db.wav")
    clipped = read_wav(ROOT / "hard-clipped.wav")
    degraded = read_wav(ROOT / "noise-hum-clipped.wav")
    paired_clean = read_wav(ROOT / "rms-gate-clean-reference.wav", PAIRED_FRAME_COUNT)
    paired_source = read_wav(ROOT / "rms-gate-source-noise-prefix.wav", PAIRED_FRAME_COUNT)

    noise_snr = snr_db(noise_only, clean)
    degraded_snr = snr_db(degraded, clean)
    clean_clips = clipped_plateau_samples(clean)
    clipped_count = clipped_plateau_samples(clipped)
    degraded_clips = clipped_plateau_samples(degraded)
    noise_lag = best_lag(noise_only, clean)
    degraded_lag = best_lag(degraded, clean)
    noise_phase = phase_delta_degrees(noise_only, clean)
    degraded_phase = phase_delta_degrees(degraded, clean)

    paired_prefix = paired_source[:NOISE_ONLY_PREFIX_FRAMES]
    paired_clean_prefix = paired_clean[:NOISE_ONLY_PREFIX_FRAMES]
    paired_clean_content = paired_clean[NOISE_ONLY_PREFIX_FRAMES:]
    paired_source_content = paired_source[NOISE_ONLY_PREFIX_FRAMES:]
    paired_content_snr = snr_db(paired_source_content, paired_clean_content)
    paired_full_snr = snr_db(paired_source, paired_clean)
    prefix_rms = rms(paired_prefix)
    paired_clean_clips = clipped_plateau_samples(paired_clean)
    paired_source_clips = clipped_plateau_samples(paired_source)
    paired_content_lag = best_lag(paired_source_content, paired_clean_content)
    paired_content_phase = phase_delta_degrees(paired_source_content, paired_clean_content)
    expected_prefix = expected_noise_prefix(clean)
    clean_suffix_matches = paired_clean_content == clean
    source_suffix_matches = paired_source_content == noise_only

    assert len(paired_clean) == len(paired_source) == PAIRED_FRAME_COUNT
    assert paired_clean_prefix == [0] * NOISE_ONLY_PREFIX_FRAMES
    assert paired_prefix == expected_prefix, "the designated source prefix is not the authored noise-only sequence"
    assert any(value != 0 for value in paired_prefix), "the designated noise-only prefix must contain noise"
    assert clean_suffix_matches, "the clean paired fixture must retain the exact clean signal after its silence prefix"
    assert source_suffix_matches, "the source paired fixture must retain the exact noisy signal after its noise-only prefix"
    assert abs(paired_content_snr - TARGET_WHITE_NOISE_SNR_DB) < 0.05, paired_content_snr
    assert paired_content_lag == 0, paired_content_lag
    assert abs(paired_content_phase) < 0.5, paired_content_phase
    assert paired_clean_clips == 0, paired_clean_clips

    # PCM16 rounding contributes a small measured departure from the float
    # target while preserving the exact quantized samples in the manifest.
    assert abs(noise_snr - TARGET_WHITE_NOISE_SNR_DB) < 0.05, noise_snr
    assert clean_clips == 0, clean_clips
    assert clipped_count > 100, clipped_count
    assert degraded_clips > 100, degraded_clips
    assert noise_lag == 0 and degraded_lag == 0, (noise_lag, degraded_lag)
    assert abs(noise_phase) < 0.5 and abs(degraded_phase) < 2.0, (noise_phase, degraded_phase)

    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.audio-restoration.v1",
        "scope": "LOCAL_TEST_AND_DEV_ONLY_INPUTS; not production rights or quality qualification",
        "provenance": {
            "basis": "Generated from the included deterministic math script; no recording, human voice, model, or third-party audio is used.",
            "generator": "generate_pack.py",
            "generatorSha256": sha256(ROOT / "generate_pack.py"),
            "verifier": "verify_pack.py",
            "verifierSha256": sha256(ROOT / "verify_pack.py"),
            "seed": 20_261_129,
            "permittedPurpose": "Local TEST/DEV_ONLY audio-restoration processing and algorithm comparison in this repository.",
            "rightsBoundary": "No production-use authorization, human perceptual acceptance, or real-world quality claim is made."
        },
        "format": {
            "container": "RIFF/WAVE PCM",
            "codec": "PCM signed 16-bit little-endian",
            "sampleRateHz": SAMPLE_RATE,
            "channels": 1,
            "frames": FRAME_COUNT,
            "durationSeconds": FRAME_COUNT / SAMPLE_RATE
        },
        "pairedRmsBlockGateFixture": {
            "cleanReferencePath": "rms-gate-clean-reference.wav",
            "sourcePath": "rms-gate-source-noise-prefix.wav",
            "format": {
                "container": "RIFF/WAVE PCM",
                "codec": "PCM signed 16-bit little-endian",
                "sampleRateHz": SAMPLE_RATE,
                "channels": 1,
                "frames": PAIRED_FRAME_COUNT,
                "durationSeconds": PAIRED_FRAME_COUNT / SAMPLE_RATE
            },
            "noiseOnlyFrameRange": {"startFrame": 0, "endFrame": NOISE_ONLY_PREFIX_FRAMES},
            "noiseOnlyFrameRangeSemantics": "Half-open decoded PCM frame span [startFrame,endFrame) in the exact source artifact/version; this is authored noise-only content, not Media classification.",
            "contentFrameRange": {"startFrame": NOISE_ONLY_PREFIX_FRAMES, "endFrame": PAIRED_FRAME_COUNT},
            "contentPairing": "After the prefix, source samples exactly match white-noise-12db.wav and clean-reference samples exactly match clean-reference.wav.",
            "noisePrefixSeed": NOISE_PREFIX_SEED,
            "noisePrefixRecipe": "SplitMix64 stream, twelve U[-1,1] samples divided by two per PCM frame, scaled to the same 12 dB target noise RMS as the noisy content; no tonal signal is added in this prefix.",
            "scope": "LOCAL_TEST_AND_DEV_ONLY_INPUTS; not production rights or quality qualification"
        },
        "recipe": {
            "cleanSignal": "sum of 250/500/1000/1750 Hz sine components at amplitudes 5000/2600/1400/600 PCM units; integer-cycle two-second duration",
            "whiteNoise": "SplitMix64 stream; twelve U[-1,1] samples divided by two per frame; amplitude normalized to target 12 dB SNR against decoded clean PCM",
            "hum": "50 Hz at amplitude 330 plus 100 Hz at amplitude 132 PCM units",
            "hardClip": "symmetrical ceiling at 60 percent of the relevant pre-clip sample peak",
            "pairedRmsBlockGate": "A 0.25-second SplitMix64 noise-only prefix is added before the existing two-second paired body. The clean reference has matching silence in that prefix; after it, the clean and noisy bodies are byte-decoded sample-for-sample identical to the existing clean-reference.wav and white-noise-12db.wav files."
        },
        "independentMeasurements": {
            "whiteNoiseSnrDb": noise_snr,
            "combinedHumNoiseClippedSnrDb": degraded_snr,
            "cleanClippedPlateauSamples": clean_clips,
            "hardClippedPlateauSamples": clipped_count,
            "combinedDegradedPlateauSamples": degraded_clips,
            "whiteNoiseBestLagSamplesWithinPlusMinus96": noise_lag,
            "combinedBestLagSamplesWithinPlusMinus96": degraded_lag,
            "whiteNoise250HzPhaseDeltaDegrees": noise_phase,
            "combined250HzPhaseDeltaDegrees": degraded_phase,
            "pairedNoiseOnlyPrefixRmsPcm": prefix_rms,
            "pairedNoiseOnlyPrefixNonzeroSamples": sum(value != 0 for value in paired_prefix),
            "pairedCleanReferencePrefixNonzeroSamples": sum(value != 0 for value in paired_clean_prefix),
            "pairedContentSnrDb": paired_content_snr,
            "pairedFullSnrDb": paired_full_snr,
            "pairedCleanReferenceClippedPlateauSamples": paired_clean_clips,
            "pairedSourceClippedPlateauSamples": paired_source_clips,
            "pairedSourceContentBestLagSamplesWithinPlusMinus96": paired_content_lag,
            "pairedSourceContent250HzPhaseDeltaDegrees": paired_content_phase,
            "pairedCleanSuffixMatchesExistingCleanReference": clean_suffix_matches,
            "pairedSourceSuffixMatchesExistingWhiteNoiseVariant": source_suffix_matches,
            "method": "Verifier independently decodes checked-in WAV bytes, then computes energy SNR, RMS, flat-top runs, bounded cross-correlation lag, and 250 Hz sine/cosine projection phase. The designated noise-only prefix is independently regenerated from the declared seed and checked sample-for-sample; the verifier does not import the generator."
        },
        "tolerances": {
            "whiteNoiseSnrDb": {"target": TARGET_WHITE_NOISE_SNR_DB, "absoluteErrorLessThan": 0.05},
            "cleanClippedPlateauSamples": {"equals": 0},
            "hardClippedPlateauSamples": {"greaterThan": 100},
            "combinedDegradedPlateauSamples": {"greaterThan": 100},
            "whiteNoiseAndCombinedBestLagSamples": {"equals": 0, "searchRange": [-SEARCH_LAG_SAMPLES, SEARCH_LAG_SAMPLES]},
            "whiteNoise250HzPhaseDeltaDegrees": {"absoluteValueLessThan": 0.5},
            "combined250HzPhaseDeltaDegrees": {"absoluteValueLessThan": 2.0},
            "pairedRmsBlockGateFixture": {
                "noiseOnlyFrameRange": [0, NOISE_ONLY_PREFIX_FRAMES],
                "sourceNoisePrefixMatchesIndependentRecipe": True,
                "cleanReferencePrefixAllZero": True,
                "sourceAndCleanSuffixesMatchExistingFixtures": True,
                "contentSnrDb": {"target": TARGET_WHITE_NOISE_SNR_DB, "absoluteErrorLessThan": 0.05},
                "contentBestLagSamples": 0,
                "content250HzPhaseDeltaDegreesAbsoluteValueLessThan": 0.5
            }
        },
        "files": [
            file_entry("clean-reference.wav", "clean mathematical reference"),
            file_entry("white-noise-12db.wav", "known additive white-noise variant"),
            file_entry("hard-clipped.wav", "known hard-clipping variant"),
            file_entry("noise-hum-clipped.wav", "combined noise, hum, and clipping variant"),
            file_entry("rms-gate-clean-reference.wav", "shape-matched clean reference with silence over the declared noise-only prefix"),
            file_entry("rms-gate-source-noise-prefix.wav", "source with declared noise-only prefix followed by the exact existing white-noise variant")
        ]
    }
    (ROOT / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps({"result": "PASS", "manifest": "manifest.json", "measurements": manifest["independentMeasurements"]}, indent=2))


if __name__ == "__main__":
    main()
