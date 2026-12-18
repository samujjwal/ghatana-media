#!/usr/bin/env python3
"""Diagnostic acoustic correspondence for the fixed J16 synthetic stock source.

The reference is a new same-voice synthesis with Kokoro phoneme durations. MFCC
dynamic time warping relates its *audio* to the original audio. The resulting
boundaries are estimates on the original clock. This is not independent speech
recognition, a qualification, or a visual lip-sync measurement.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import time
import wave

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "examples/media-reference-pack/j16-generated-stock-v2"
SOURCE_MANIFEST_SHA = "e11991b7be43ee22dc69730d68a494daa5da88f26e15fc8e35760dfaf2089071"
SOURCE_WAV_SHA = "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe"
TEXT = "Big Buck Bunny is by the Blender Foundation. The music and tone are from Kenney."
PINS = {
    "kokoro-v1_0.pth": "496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4",
    "config.json": "5abb01e2403b072bf03d04fde160443e209d7a0dad49a423be15196b9b43c17f",
    "voices/af_heart.pt": "0ab5709b8ffab19bfd849cd11d98f75b60af7733253ad0d67b12382a102cb4ff",
}
RATE, HOP = 24000, 240  # 10 ms analysis grid
# Fixed diagnostic limits. They have not been calibrated for qualification.
MAX_MEAN_DISTANCE = 0.85
MAX_WORD_DISTANCE = 1.30
MAX_DURATION_RATIO = 1.40
MAX_FRAMES = 1200


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def require(path, digest):
    if not Path(path).is_file() or sha(path) != digest:
        raise ValueError("PINNED_INPUT_MISMATCH: " + Path(path).name)


def source_audio():
    require(SOURCE / "manifest.json", SOURCE_MANIFEST_SHA)
    require(SOURCE / "stock-speech.wav", SOURCE_WAV_SHA)
    manifest = json.loads((SOURCE / "manifest.json").read_text())
    if manifest["referenceText"] != TEXT or manifest["files"]["stock-speech.wav"] != SOURCE_WAV_SHA:
        raise ValueError("SOURCE_BINDING_MISMATCH")
    with wave.open(str(SOURCE / "stock-speech.wav"), "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, RATE):
            raise ValueError("SOURCE_FORMAT_MISMATCH")
        import numpy as np
        return np.frombuffer(audio.readframes(audio.getnframes()), dtype="<i2").astype(np.float32) / 32768


def features(samples):
    """MFCC features, with short analysis windows centered on the source clock."""
    import numpy as np
    if samples.ndim != 1 or len(samples) < RATE // 10 or not np.isfinite(samples).all():
        raise ValueError("INVALID_AUDIO")
    samples = np.concatenate((samples[:1], samples[1:] - 0.97 * samples[:-1]))
    window = 600
    padded = np.pad(samples, (window // 2, window // 2))
    frames = np.lib.stride_tricks.sliding_window_view(padded, window)[::HOP]
    power = np.abs(np.fft.rfft(frames * np.hanning(window), n=1024)) ** 2
    mel = lambda hz: 2595 * np.log10(1 + hz / 700)
    hz = lambda value: 700 * (10 ** (value / 2595) - 1)
    edges = hz(np.linspace(mel(80), mel(11000), 42))
    freq = np.arange(power.shape[1]) * RATE / 1024
    filters = np.stack([np.maximum(0, np.minimum((freq - a) / (b - a), (c - freq) / (c - b)))
                        for a, b, c in zip(edges, edges[1:], edges[2:])])
    log_mel = np.log(np.maximum(power @ filters.T, 1e-10))
    # Orthonormal DCT-II, excluding the energy coefficient.
    dct = np.cos(np.pi * np.arange(1, 14)[:, None] * (np.arange(40) + 0.5) / 40) * np.sqrt(2 / 40)
    return log_mel @ dct.T


def active_range(samples):
    """Remove only leading/trailing low-energy frames, retaining 100 ms of context."""
    import numpy as np
    padded = np.pad(samples, (HOP // 2, HOP // 2))
    rms = np.array([np.sqrt(np.mean(padded[i:i + HOP] ** 2))
                    for i in range(0, len(padded) - HOP + 1, HOP)])
    if not rms.size or rms.max() < 0.0001:
        raise ValueError("SILENT_AUDIO")
    indices = np.flatnonzero(rms >= rms.max() * 0.01)
    return max(0, int(indices[0]) - 10), min(len(rms), int(indices[-1]) + 11)


def warp(reference, source):
    """Slope-constrained DTW. Return the actual matched frame pairs and costs."""
    import numpy as np
    n, m = len(reference), len(source)
    if not (2 <= n <= MAX_FRAMES and 2 <= m <= MAX_FRAMES):
        raise ValueError("FRAME_LIMIT")
    if max(n / m, m / n) > MAX_DURATION_RATIO:
        raise ValueError("DURATION_RATIO")
    joint = np.concatenate((reference, source))
    scale = np.maximum(joint.std(axis=0), 1e-3)
    a, b = reference / scale, source / scale
    squared = (a * a).sum(axis=1)[:, None] + (b * b).sum(axis=1)[None, :] - 2 * a @ b.T
    distances = np.sqrt(np.maximum(0, squared) / reference.shape[1])
    costs = np.full((n, m), np.inf)
    previous = np.full((n, m), -1, dtype=np.int8)
    costs[0, 0] = distances[0, 0]
    steps = ((1, 1), (1, 2), (2, 1))
    for i in range(1, n):
        center = i * (m - 1) / (n - 1)
        for j in range(max(1, int(center - 60)), min(m, int(center + 61))):
            for k, (di, dj) in enumerate(steps):
                if i < di or j < dj:
                    continue
                cost = costs[i - di, j - dj] + distances[i, j] * (di + dj) / 2
                if cost < costs[i, j]:
                    costs[i, j], previous[i, j] = cost, k
    if not np.isfinite(costs[-1, -1]):
        raise ValueError("NO_MONOTONIC_PATH")
    pairs, i, j = [], n - 1, m - 1
    while True:
        pairs.append((i, j, float(distances[i, j])))
        if i == 0 and j == 0:
            break
        k = int(previous[i, j])
        if k < 0:
            raise ValueError("BROKEN_PATH")
        di, dj = steps[k]
        i, j = i - di, j - dj
    return list(reversed(pairs))


def align(reference, source, timing):
    import numpy as np
    # Give both recordings the same analysis context around the active region.
    # This padding belongs only to the reference analysis buffer, never the source clock.
    context = HOP * 10
    reference = np.pad(reference, (context, context))
    r0, r1 = active_range(reference)
    s0, s1 = active_range(source)
    rf, sf = features(reference)[r0:r1], features(source)[s0:s1]
    pairs = warp(rf, sf)
    mean_distance = float(np.mean([p[2] for p in pairs]))
    spans, words = timing["spans"], timing["words"]
    if not spans or not words:
        raise ValueError("NO_REFERENCE_PHONEME_TIMING")
    result, previous_end = [], -1
    for text, first, end in words:
        if not (0 <= first < end <= len(spans)):
            raise ValueError("INVALID_REFERENCE_TIMING")
        start_sample, end_sample = spans[first][1] + context, spans[end - 1][2] + context
        # Select observed path points closest to the model's phoneme boundaries.
        a, b = start_sample / HOP - r0, end_sample / HOP - r0
        start = min(pairs, key=lambda p: abs(p[0] - a))
        stop = min(pairs, key=lambda p: abs(p[0] - b))
        word_costs = [p[2] for p in pairs if a <= p[0] <= b]
        if not word_costs or start[1] >= stop[1] or s0 + start[1] < previous_end:
            raise ValueError("NONPOSITIVE_OR_OVERLAPPING_WORD_INTERVAL")
        distance = float(np.mean(word_costs))
        result.append({"text": text, "startSample": (s0 + start[1]) * HOP,
                       "endSampleExclusive": (s0 + stop[1]) * HOP,
                       "meanAcousticDistance": distance})
        previous_end = s0 + stop[1]
    checks = {"meanDistance": mean_distance <= MAX_MEAN_DISTANCE,
              "allWordDistances": all(w["meanAcousticDistance"] <= MAX_WORD_DISTANCE for w in result)}
    return {"status": "DIAGNOSTIC_CORRESPONDENCE" if all(checks.values()) else "ACOUSTIC_LIMIT_EXCEEDED",
            "meanAcousticDistance": mean_distance, "checks": checks, "words": result}


def run(model_dir):
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    original = source_audio()
    for path, digest in PINS.items():
        require(model_dir / path, digest)
    manifest = json.loads((model_dir / "manifest.json").read_text())
    if (manifest["modelId"] != "hexgrad/Kokoro-82M" or manifest["license"]["spdx"] != "Apache-2.0"
            or manifest["source"]["revision"] != "f3ff3571791e39611d31c381e3a41a3af07b4987"):
        raise ValueError("MODEL_IDENTITY_MISMATCH")
    worker = ROOT / "tools/model-runtimes/kokoro_worker.py"
    spec = importlib.util.spec_from_file_location("kokoro_worker", worker)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    import torch
    torch.set_num_threads(2)
    engine = module.KokoroEngine(str(model_dir), "cpu")
    reference, timing = engine.synthesize_with_timing(TEXT, str(model_dir / "voices/af_heart.pt"),
                                                     1.0, "a", time.monotonic() + 180)
    import re
    if not timing or not timing.get("words") or [w[0].lower() for w in timing["words"]] != [w.lower() for w in re.findall(r"[A-Za-z]+", TEXT)]:
        raise ValueError("REFERENCE_WORD_MAPPING_UNAVAILABLE")
    result = align(reference, original, timing)
    return {"scope": "J16_SOURCE_BOUND_DIAGNOSTIC_ONLY", "sourceWavSha256": SOURCE_WAV_SHA,
            "sourceManifestSha256": SOURCE_MANIFEST_SHA, "textSha256": hashlib.sha256(TEXT.encode()).hexdigest(),
            "referenceFloat32Sha256": hashlib.sha256(reference.astype("<f4").tobytes()).hexdigest(),
            "workerSha256": sha(worker), "modelFiles": PINS, "sampleRate": RATE,
            "limits": {"meanDistance": MAX_MEAN_DISTANCE, "wordDistance": MAX_WORD_DISTANCE,
                       "durationRatio": MAX_DURATION_RATIO}, **result,
            "qualification": "NOT_QUALIFIED", "visualSync": "NOT_MEASURED"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(run(args.model_dir), indent=2, allow_nan=False))
