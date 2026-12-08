# Original Foley and mastering source pack

`generate_pack.py` creates four original, nonhuman, four-second stereo PCM16 stems: a low percussion pulse, a tonal bass line, a chord pad, and seeded filtered-noise percussion. It uses no recordings, samples, speech, models, or third-party audio. `manifest.json` binds each generated WAV to its exact format, frame count, byte count, SHA-256, and local source-version label.

Regenerate with Python 3:

```bash
python3 examples/media-reference-pack/foley-stems-v1/generate_pack.py
```

These files are reusable original development source material. The local labels in the manifest are not Media artifact/version IDs. Rights registration was not performed because the source-rights command and authenticated isolated DEV authority are not configured in this environment. The pack does not claim an approved mastering profile, independent perceptual acceptance, standards-certified true peak, canonical project revision, delivery, or production clearance. Register the exact WAV artifact versions through the existing owner-authenticated source-rights workflow before any canonical or externally effective processing.
