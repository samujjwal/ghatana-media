#!/usr/bin/env python3
"""Create distinct J16 source identities without changing any decoded media."""
import argparse
import hashlib
import json
from pathlib import Path
import struct

ROOT = Path(__file__).resolve().parent
OUT = ROOT / "j16-animated-stock-v4"
FACE = ROOT / "j16-animated-stock-v3/source.mp4"
SPEECH = ROOT / "j16-generated-stock-v2/stock-speech.wav"
FACE_SHA = "b6ccabfd2382b2756e9eacd35ee470751965dafdbfc365d19b65fcb649b2b774"
SPEECH_SHA = "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def prepare():
    face, speech = FACE.read_bytes(), SPEECH.read_bytes()
    if sha(face) != FACE_SHA or sha(speech) != SPEECH_SHA:
        raise ValueError("pinned source mismatch")
    if speech[:4] != b"RIFF" or speech[8:12] != b"WAVE" or struct.unpack_from("<I", speech, 4)[0] != len(speech) - 8:
        raise ValueError("unexpected RIFF layout")
    # ISO BMFF free and RIFF JUNK boxes are non-media data. No samples or frames are rewritten.
    marker = b"Ghatana J16 animated-source identity v4"
    video = face + struct.pack(">I4s", 8 + len(marker), b"free") + marker
    payload = marker + (b"\0" if len(marker) % 2 else b"")
    wav = bytearray(speech + struct.pack("<4sI", b"JUNK", len(payload)) + payload)
    struct.pack_into("<I", wav, 4, len(wav) - 8)
    return video, bytes(wav)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    video, wav = prepare()
    manifest = {
        "schemaVersion": "ghatana.media.j16-animated-stock-source.v4", "scope": "DEV_ONLY",
        "humanConsent": "NOT_APPLICABLE", "license": "CC0-1.0",
        "generatorSha256": sha(Path(__file__).read_bytes()),
        "parents": {"videoSha256": FACE_SHA, "speechSha256": SPEECH_SHA},
        "files": {"source.mp4": sha(video), "stock-speech.wav": sha(wav)},
        "transformation": "Container-only free/JUNK chunks; decoded frames and PCM are unchanged.",
        "visualScope": "Synthetic vector face; no human or phonetic synchronization claim."
    }
    content = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    if args.check:
        if ((OUT / "source.mp4").read_bytes() != video or (OUT / "stock-speech.wav").read_bytes() != wav
                or (OUT / "manifest.json").read_text() != content):
            raise ValueError("J16 v4 output mismatch")
        return
    OUT.mkdir(exist_ok=True)
    (OUT / "source.mp4").write_bytes(video)
    (OUT / "stock-speech.wav").write_bytes(wav)
    (OUT / "manifest.json").write_text(content)


if __name__ == "__main__":
    main()
