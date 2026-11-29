# Audio restoration reference pack v1

This pack contains a clean mathematical PCM reference plus known white-noise, hum, and hard-clipping variants for local audio-restoration tests. The original files are mono, 48 kHz, 16-bit signed PCM, 2 seconds each.

The `rms-gate-*` pair adds a 0.25-second noise-only prefix for exercising the source-declared `RMS_BLOCK_GATE_V1` input range. `rms-gate-source-noise-prefix.wav` has that prefix in decoded PCM frames `[0, 12000)` followed by the exact two-second `white-noise-12db.wav` signal. `rms-gate-clean-reference.wav` has silence over `[0, 12000)` followed by the exact two-second `clean-reference.wav` signal. Both are mono, 48 kHz, 16-bit signed PCM, 2.25 seconds, and contain the same number of decoded frames. The range is part of the authored fixture recipe; Media must not infer or classify it.

The waveform is generated from the included sine-component recipe and a fixed SplitMix64 noise stream. It contains no recording, human voice, model output, or third-party audio. Use it only as repository-local TEST/DEV_ONLY input. It does not establish production rights, human perceptual acceptance, or real-world quality.

Files, exact frame ranges, independent input SNR/clipping measurements, and SHA-256 hashes are in [manifest.json](manifest.json).

Regenerate and verify from the repository root:

```sh
python3 examples/media-reference-pack/audio-restoration-v1/generate_pack.py
python3 examples/media-reference-pack/audio-restoration-v1/verify_pack.py
```

The verifier reads the emitted WAV bytes without importing the generator. It checks PCM shape, the paired prefix's deterministic noise samples and matching clean-reference silence, exact sample pairing after the prefix, 12 dB target content SNR within PCM16 quantization tolerance, clipped plateaus, zero-lag alignment, and 250 Hz phase delta. The measurements describe these deterministic files only; they do not score a restoration algorithm's perceptual quality.
