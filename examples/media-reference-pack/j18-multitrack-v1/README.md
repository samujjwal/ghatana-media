# J18 synthetic multitrack source pack v1

Generate two 640×360, 25 fps, four-second BT.709 synthetic videos, two six-second mono 48 kHz PCM WAVs, a two-cue WebVTT file, and an editable `ov-1` attribution overlay placeholder:

```sh
python3 examples/media-reference-pack/j18-multitrack-v1/generate_pack.py \
  --ffmpeg /absolute/path/to/ffmpeg \
  --output-dir /absolute/path/to/j18-source-pack
```

The output directory must be new or empty. `manifest.json` records each generated file's SHA-256, byte count, media shape, generator digest, and FFmpeg version. The source recipe uses only synthetic lavfi tones/colors; it reads no recordings or third-party media.

`ov-1-attribution-placeholder.png` says `OWNER EDITABLE ATTRIBUTION REQUIRED`. It is a transparent synthetic placeholder, **not owner-authored content or attribution evidence**. Replace it with the actual owner's approved attribution artwork and record truthful source provenance before the exact version is used.

The manifest says `NOT_PROVISIONED` and `NOT_PERFORMED`. This generator never uploads or registers artifacts, attests PROCESSING rights, grants source rights, or creates policy. Generated-file metadata does not establish owner identity, consent, legal rights, canonical artifact/version identities, production qualification, or J18 acceptance. See [Media operations](../../../docs/OPERATIONS.md) for the authenticated owner path.
