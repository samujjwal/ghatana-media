#!/usr/bin/env python3
"""Independently measure the decoded J16 authored-face candidate against the actual dub."""

import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import wave

ROOT = Path(__file__).resolve().parents[2]
MEASURER = Path(__file__).with_name("measure-j16-visual-activity.py")
WIDTH, HEIGHT = 640, 360


def load_measurer():
    spec = importlib.util.spec_from_file_location("j16_visual_measurement", MEASURER)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def decode(ffmpeg, path, arguments):
    return subprocess.run([str(ffmpeg), "-nostdin", "-v", "error", "-i", str(path), *arguments, "-"],
                          check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout


def pcm(ffmpeg, path):
    return decode(ffmpeg, path, ["-map", "0:a:0", "-ac", "1", "-ar", "24000", "-c:a", "pcm_s16le",
                                 "-f", "s16le"])


def outside_mouth_error(ffmpeg, baseline, candidate, frames):
    args = ["-map", "0:v:0", "-fps_mode", "passthrough", "-pix_fmt", "rgb24", "-f", "rawvideo"]
    before, after = decode(ffmpeg, baseline, args), decode(ffmpeg, candidate, args)
    frame_bytes = WIDTH * HEIGHT * 3
    if len(before) != frames * frame_bytes or len(after) != len(before):
        raise ValueError("decoded frame sizes differ")
    error, count = 0, 0
    # Sample the unchanged face and background on a fixed grid, excluding the mouth and its codec edge.
    for frame in range(frames):
        base = frame * frame_bytes
        for y in range(0, HEIGHT, 4):
            for x in range(0, WIDTH, 4):
                if 282 <= x <= 358 and 196 <= y <= 240:
                    continue
                offset = base + (y * WIDTH + x) * 3
                error += sum(abs(before[offset + c] - after[offset + c]) for c in range(3))
                count += 3
    return error / count


def measure(baseline, candidate, dub_wav, provenance, ffmpeg, ffprobe):
    record = json.loads(provenance.read_text())
    sha = lambda data: hashlib.sha256(data).hexdigest()
    if (record.get("baselineSha256") != sha(baseline.read_bytes())
            or record.get("candidateSha256") != sha(candidate.read_bytes())
            or record.get("dubWavSha256") != sha(dub_wav.read_bytes())
            or record.get("ffmpegSha256") != sha(ffmpeg.read_bytes())):
        raise ValueError("candidate provenance does not bind the measured inputs")
    with wave.open(str(dub_wav), "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate(), wav.getnframes()) != (1, 2, 24000, 156000):
            raise ValueError("unexpected dub clock")
        expected = wav.readframes(wav.getnframes())
    if pcm(ffmpeg, baseline) != expected or pcm(ffmpeg, candidate) != expected:
        raise ValueError("decoded audio differs from the exact dub PCM")
    visual = load_measurer()
    old, new = visual.decoded(baseline, str(ffmpeg), str(ffprobe)), visual.decoded(candidate, str(ffmpeg), str(ffprobe))
    if old[0] != new[0] or old[2] != new[2] or len(new[0]) != 130:
        raise ValueError("frame clock or decoded audio energy changed")
    previous, current = visual.summarize(*old), visual.summarize(*new)
    error = outside_mouth_error(ffmpeg, baseline, candidate, len(new[0]))
    if error > 8:
        raise ValueError("decoded pixels outside the mouth changed beyond the bounded tolerance")
    return {"baseline": previous, "candidate": current, "outsideMouthMeanAbsolutePixelError": error,
            "audioReadback": "EXACT_PCM", "frameClock": "EXACT",
            "visualSyncQualification": "NOT_ESTABLISHED",
            "note": "Synthetic aperture activity only. Phonetic and human lip synchronization remain unqualified."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("baseline", "candidate", "dub-wav", "provenance", "ffmpeg", "ffprobe"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(measure(args.baseline, args.candidate, args.dub_wav, args.provenance,
                             args.ffmpeg, args.ffprobe), sort_keys=True))


if __name__ == "__main__":
    main()
