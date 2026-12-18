#!/usr/bin/env python3
"""Measure decoded synthetic mouth aperture against the audio on two MP4 clocks.

This is an activity measurement for the authored vector face. It cannot establish
phonetic, viseme, or human lip synchronization.
"""

import argparse
import json
import math
from pathlib import Path
import statistics
import struct
import subprocess

RATE = 24000
MAX_LAG_FRAMES = 10  # 500 ms on the authored 20 fps clock, diagnostic search only


def run(command):
    return subprocess.run(command, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout


def correlation(left, right):
    assert len(left) == len(right) and len(left) > 1
    a, b = statistics.mean(left), statistics.mean(right)
    numerator = sum((x - a) * (y - b) for x, y in zip(left, right))
    denominator = math.sqrt(sum((x - a) ** 2 for x in left) * sum((y - b) ** 2 for y in right))
    return numerator / denominator if denominator else None


def require_audio_continuity(stream, frames):
    """Raw PCM drops presentation timestamps. Prove every sample window before comparing it."""
    total = stream.get("duration_ts")
    if (stream.get("time_base") != f"1/{RATE}" or stream.get("start_pts") != 0
            or type(total) is not int or not 0 < total <= RATE * 10
            or abs(float(stream["duration"]) - total / RATE) > 1 / RATE):
        raise ValueError("invalid J16 audio sample clock")
    cursor = 0
    for frame in frames:
        pts, samples = frame.get("pts"), frame.get("nb_samples")
        duration = frame.get("duration", frame.get("pkt_duration"))
        if (type(pts) is not int or pts != cursor or type(samples) is not int or samples <= 0
                or type(duration) is not int or duration != samples or cursor + samples > total):
            raise ValueError("discontinuous J16 audio sample clock")
        cursor += samples
    if cursor != total:
        raise ValueError("incomplete J16 audio sample clock")
    return total


def require_activity_clock(path, ffprobe):
    """Require a shared zero origin and a continuous audio presentation clock."""
    streams = json.loads(run([ffprobe, "-v", "error", "-show_entries",
        "stream=codec_type,start_time,duration,sample_rate,channels,time_base,start_pts,duration_ts",
        "-of", "json", str(path)]))["streams"]
    video = [s for s in streams if s.get("codec_type") == "video"]
    audio = [s for s in streams if s.get("codec_type") == "audio"]
    if (len(video) != 1 or len(audio) != 1 or int(audio[0].get("sample_rate", 0)) != RATE
            or audio[0].get("channels") != 1
            or not all(abs(float(s.get("start_time", -1))) <= 1 / RATE for s in video + audio)
            or not 0 < float(video[0].get("duration", 0)) <= 10
            or not abs(float(video[0]["duration"]) - float(audio[0].get("duration", 0))) <= 1 / RATE):
        raise ValueError("a shared zero-origin mono 24 kHz audio/video clock is required")
    frames = json.loads(run([ffprobe, "-v", "error", "-select_streams", "a:0", "-show_entries",
        "frame=pts,duration,pkt_duration,nb_samples", "-of", "json", str(path)]))["frames"]
    return require_audio_continuity(audio[0], frames)


def decoded(path, ffmpeg, ffprobe):
    expected_samples = require_activity_clock(path, ffprobe)
    metadata = json.loads(run([ffprobe, "-v", "error", "-select_streams", "v:0", "-show_frames",
        "-show_entries", "stream=width,height,start_time,duration:frame=best_effort_timestamp_time", "-of", "json", str(path)]))
    stream = metadata["streams"][0]
    if (stream["width"], stream["height"], float(stream["start_time"])) != (640, 360, 0):
        raise ValueError("unexpected J16 video dimensions or origin")
    times = [float(f["best_effort_timestamp_time"]) for f in metadata["frames"]]
    end = float(stream["duration"])
    if not times or times[0] != 0 or not all(b > a for a, b in zip(times, times[1:] + [end])):
        raise ValueError("invalid J16 video presentation clock")
    if len(times) > 250 or end > 10:
        raise ValueError("decoded video exceeds the J16 diagnostic bounds")
    rgb = run([ffmpeg, "-nostdin", "-v", "error", "-i", str(path), "-map", "0:v:0", "-fps_mode", "passthrough",
               "-frames:v", "251", "-pix_fmt", "rgb24", "-f", "rawvideo", "-"])
    frame_size = 640 * 360 * 3
    if len(rgb) != len(times) * frame_size:
        raise ValueError("incomplete J16 video decode")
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
    raw = run([ffmpeg, "-nostdin", "-v", "error", "-i", str(path), "-t", "10", "-map", "0:a:0", "-ac", "1", "-ar", str(RATE),
               "-c:a", "pcm_s16le", "-f", "s16le", "-"])
    if len(raw) != 2 * expected_samples:
        raise ValueError("decoded PCM length differs from the J16 sample clock")
    samples = struct.unpack(f"<{expected_samples}h", raw)
    energy = []
    for start, stop in zip(times, times[1:] + [end]):
        window = samples[round(start * RATE):round(stop * RATE)]
        if not window:
            raise ValueError("empty J16 audio sample window")
        energy.append(math.sqrt(sum(s * s for s in window) / len(window)))
    return times, apertures, energy


def lagged_activity(times, apertures, energy):
    """Compare decoded aperture and RMS over equal, non-circular overlap at each lag.

    Positive lag means the visible activity follows the audio. This measures
    coarse activity, not phonetic agreement, and has no pass/fail threshold.
    """
    n = len(times)
    if (n != len(apertures) or n != len(energy) or n <= 2 * MAX_LAG_FRAMES + 1
            or any(not math.isfinite(t) for t in times)
            or any(abs((b - a) - 0.05) > 0.000001 for a, b in zip(times, times[1:]))):
        raise ValueError("a uniform 20 fps presentation clock is required")
    margin = MAX_LAG_FRAMES
    audio = energy[margin:n - margin]
    scores = []
    for lag in range(-margin, margin + 1):
        score = correlation(apertures[margin + lag:n - margin + lag], audio)
        if score is not None:
            scores.append((lag, score))
    if not scores:
        raise ValueError("visual or acoustic activity is constant")
    best_lag, best_score = max(scores, key=lambda pair: (pair[1], -abs(pair[0]), -pair[0]))
    return {"zeroLagCorrelation": next((score for lag, score in scores if lag == 0), None),
            "bestLagFrames": best_lag, "bestLagMillis": best_lag * 50,
            "bestLagCorrelation": best_score, "comparedFrames": len(audio),
            "searchLimitMillis": margin * 50,
            "lagConvention": "POSITIVE_VISUAL_FOLLOWS_AUDIO"}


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
            "nearestAudioOnsetMeanAbsoluteMs": statistics.mean(onset_errors) if onset_errors else None,
            "laggedActivity": lagged_activity(times, apertures, energy)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source")
    parser.add_argument("rendered", nargs="?")
    parser.add_argument("--activity-only", action="store_true", help="measure one decoded authored-face video")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--ffprobe", default="ffprobe")
    args = parser.parse_args()
    if args.activity_only:
        path = Path(args.source)
        if args.rendered or not path.is_file() or path.stat().st_size > 64 * 1024 * 1024:
            parser.error("activity-only requires one bounded video")
        print(json.dumps({"scope": "DECODED_AUTHORED_MOUTH_AND_PCM_ACTIVITY",
                          "visualSyncQualification": "NOT_ESTABLISHED",
                          "measurement": summarize(*decoded(path, args.ffmpeg, args.ffprobe))}, sort_keys=True))
        return
    if not args.rendered:
        parser.error("rendered video is required unless --activity-only is used")
    source = decoded(args.source, args.ffmpeg, args.ffprobe)
    rendered = decoded(args.rendered, args.ffmpeg, args.ffprobe)
    if source[0] != rendered[0]:
        raise ValueError("rendered frame timestamps changed")
    if source[1] != rendered[1]:
        raise ValueError("rendered mouth pixels changed")
    print(json.dumps({"scope": "synthetic visual activity only", "visualSyncQualification": "NOT_ESTABLISHED",
                      "source": summarize(*source), "rendered": summarize(*rendered)}, sort_keys=True))


if __name__ == "__main__":
    main()
