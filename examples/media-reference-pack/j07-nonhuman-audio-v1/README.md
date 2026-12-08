# J07 nonhuman audio reference pair v1

This repository-local pack contains an original deterministic clean/degraded WAV
pair for TEST/DEV scenario preparation. Both files are mono PCM16 WAV at 24 kHz
for 8 seconds (192,000 frames). The clean input is an amplitude-modulated
three-tone mathematical signal. The degraded input adds seeded broadband noise,
50/100 Hz hum, and hard clipping. The recipe and measured shape, SHA-256, SNR,
and clipping data are in [manifest.json](manifest.json).

Regenerate the WAVs and manifest from the repository root:

```sh
python3 examples/media-reference-pack/j07-nonhuman-audio-v1/generate_pack.py
```

The generator uses only the Python standard library. It reads no recordings,
human voices, model output, or third-party audio. The WAV pair is nonhuman
synthetic material and does not fulfill J07's real lawful-source, consent,
independent-reference acceptance, or complete-journey requirements.

`rightsRegistration` is explicitly `NOT_PERFORMED`; source rights are
`NOT_PROVISIONED`. This pack does not establish a source-owner attestation or
legal clearance, consent, canonical artifact/version IDs, production
qualification, or release approval. Use only for repository-local TEST/DEV
validation until the existing authenticated source-rights process is completed.
