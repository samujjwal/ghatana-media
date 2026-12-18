#!/usr/bin/env python3
"""Measure decoded synthetic mouth aperture against the audio on two MP4 clocks.

This is an activity measurement for the authored vector face. It cannot establish
phonetic, viseme, or human lip synchronization.
"""

import argparse
import json
import math
import statistics
import struct
import subprocess

RATE = 24000


def run(command):
    return subprocess.run(command, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout


def correlation(left, right):
    assert len(left) == len(right) and len(left) > 1
    a, b = statistics.mean(left), statistics.mean(right)
    numerator = sum((x - a) * (y - b) for x, y in zip(left, right))
    denominator = math.sqrt(sum((x - a) ** 2 for x in left) * sum((y - b) ** 2 for y in right))
    return numerator / denominator if denominator else None


def decoded(path, ffmpeg, ffprobe):
    metadata = json.loads(run([ffprobe, "-v", "error", "-select_streams", "v:0", "-show_frames",
        "-show_entries", "stream=width,height,start_time,duration:frame=best_effort_timestamp_time", "-of", "json", str(path)]))
    stream = metadata["streams"][0]
    assert (stream["width"], stream["height"], float(stream["start_time"])) == (640, 360, 0)
    times = [float(f["best_effort_timestamp_time"]) for f in metadata["frames"]]
    assert times and times[0] == 0 and all(b > a for a, b in zip(times, times[1:]))
    end = float(stream["duration"])
    assert end > times[-1]
    rgb = run([ffmpeg, "-nostdin", "-v", "error", "-i", str(path), "-map", "0:v:0", "-fps_mode", "passthrough",
               "-pix_fmt", "rgb24", "-f", "rawvideo", "-"])
    frame_size = 640 * 360 * 3
    assert len(rgb) == len(times) * frame_size
    apertures = []
    for frame in range(len(times)):
        count = 0
        for y in range(200, 237):
            offset = frame * frame_size + (y * 640 + 290) * 3
            for _ in range(61):
                r, g, b = rgb[offset:offset + 3]
                count += r < 100 and g < 75 and b < 75
                offset += 3
        apertures.append(count)
    raw = run([ffmpeg, "-nostdin", "-v", "error", "-i", str(path), "-map", "0:a:0", "-ac", "1", "-ar", str(RATE),
               "-c:a", "pcm_s16le", "-f", "s16le", "-"])
    samples = struct.unpack(f"<{len(raw) // 2}h", raw)
    energy = []
    for start, stop in zip(times, times[1:] + [end]):
        window = samples[round(start * RATE):round(stop * RATE)]
        assert window
        energy.append(math.sqrt(sum(s * s for s in window) / len(window)))
    return times, apertures, energy


def summarize(times, apertures, energy):
    assert max(apertures) > min(apertures) and max(energy) > 0
    # Relative thresholds describe this measurement only and are not acceptance criteria.
    visual_threshold = min(apertures) + 0.20 * (max(apertures) - min(apertures))
    audio_threshold = 0.10 * max(energy)
    visual = [a > visual_threshold for a in apertures]
    audible = [e > audio_threshold for e in energy]
    overlap = sum(a and b for a, b in zip(visual, audible))
    union = sum(a or b for a, b in zip(visual, audible))
    visual_onsets = [times[i] for i in range(len(times)) if visual[i] and (i == 0 or not visual[i - 1])]
    audio_onsets = [times[i] for i in range(len(times)) if audible[i] and (i == 0 or not audible[i - 1])]
    onset_errors = [min(abs(v - a) for a in audio_onsets) * 1000 for v in visual_onsets] if audio_onsets else []
    return {"frames": len(times), "mouthPixelRange": [min(apertures), max(apertures)],
            "apertureEnergyCorrelation": correlation(apertures, energy), "activeFrameJaccard": overlap / union,
            "visualOnsets": len(visual_onsets), "audioOnsets": len(audio_onsets),
            "nearestAudioOnsetMeanAbsoluteMs": statistics.mean(onset_errors) if onset_errors else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source")
    parser.add_argument("rendered")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--ffprobe", default="ffprobe")
    args = parser.parse_args()
    source = decoded(args.source, args.ffmpeg, args.ffprobe)
    rendered = decoded(args.rendered, args.ffmpeg, args.ffprobe)
    assert source[0] == rendered[0], "rendered frame timestamps changed"
    assert source[1] == rendered[1], "rendered mouth pixels changed"
    print(json.dumps({"scope": "synthetic visual activity only", "visualSyncQualification": "NOT_ESTABLISHED",
                      "source": summarize(*source), "rendered": summarize(*rendered)}, sort_keys=True))


if __name__ == "__main__":
    main()
