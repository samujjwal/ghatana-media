#!/usr/bin/env python3
"""Compare independently supplied audio annotations with decoded authored-face pixels.

This measures coarse open/closed activity only. Annotation authority and human
lip-sync qualification are not established by this offline diagnostic.
"""

import argparse
import hashlib
import importlib.util
import io
import json
import math
from pathlib import Path
import subprocess
import wave

RATE = 24000
MAX_REFERENCE_BYTES = 1 << 20
MAX_VIDEO_BYTES = 64 << 20
MAX_SECONDS = 10
TRANSITION_MATCH_SAMPLES = RATE // 4  # Diagnostic pairing window, not an acceptance threshold.


def sha(data):
    return hashlib.sha256(data).hexdigest()


def load_helper(name, filename):
    path = Path(__file__).with_name(filename)
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def face_generator():
    return load_helper("j16_face_generator", "reanimate-j16-authored-face.py")


def validate_source_binding(record):
    generator = face_generator()
    source = record.get("sourceVideoSha256")
    speech = generator.source_speech_sha(source)
    if record.get("faceGeneratorSha256") != generator.GENERATOR_SHA:
        raise ValueError("CANDIDATE_SOURCE_MISMATCH")
    if source == generator.SOURCE_V4_VIDEO_SHA:
        if (record.get("sourceSpeechSha256") != speech
                or record.get("sourceContainerGeneratorSha256") != generator.CONTAINER_GENERATOR_SHA):
            raise ValueError("CANDIDATE_SOURCE_MISMATCH")
    elif record.get("sourceSpeechSha256", speech) != speech:
        raise ValueError("CANDIDATE_SOURCE_MISMATCH")
    return generator


def load_json(path):
    if not path.is_file() or path.stat().st_size > MAX_REFERENCE_BYTES:
        raise ValueError("REFERENCE_UNAVAILABLE_OR_TOO_LARGE")
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError("DUPLICATE_REFERENCE_FIELD")
            result[key] = value
        return result
    with path.open("rb") as stream:
        data = stream.read(MAX_REFERENCE_BYTES + 1)
    if len(data) > MAX_REFERENCE_BYTES:
        raise ValueError("REFERENCE_UNAVAILABLE_OR_TOO_LARGE")
    return json.loads(data.decode("utf-8"), object_pairs_hook=unique), sha(data)


def reference_intervals(reference, video_sha, pcm_sha, samples):
    if (reference.get("schemaVersion") != "ghatana.media.j16.audio-annotations.v1"
            or reference.get("videoSha256") != video_sha or reference.get("pcmSha256") != pcm_sha
            or type(reference.get("sampleRate")) is not int or reference["sampleRate"] != RATE
            or reference.get("basis") != "INDEPENDENT_AUDIO_OBSERVATION"
            or not isinstance(reference.get("annotationRef"), str)
            or not reference["annotationRef"].strip()):
        raise ValueError("ANNOTATION_BINDING_MISMATCH")
    intervals = reference.get("intervals")
    if not isinstance(intervals, list) or not 0 < len(intervals) <= 4096:
        raise ValueError("INVALID_ANNOTATION_INTERVALS")
    previous = 0
    for item in intervals:
        if not isinstance(item, dict):
            raise ValueError("INVALID_ANNOTATION_INTERVAL")
        start, end, state = item.get("startSample"), item.get("endSampleExclusive"), item.get("mouthState")
        if (type(start) is not int or type(end) is not int or not previous <= start < end <= samples
                or state not in ("OPEN", "CLOSED")):
            raise ValueError("INVALID_ANNOTATION_INTERVAL")
        previous = end
    return intervals


def transition_lags(expected, observed):
    """Maximize ordered one-to-one matches, then minimize absolute lag within each annotated region."""
    # Two score rows and one byte of traceback per cell. There are at most
    # 4095 annotation boundaries and 249 visual transitions.
    previous = [(0, 0)] * (len(observed) + 1)
    trace = []
    for sample, state, region in expected:
        current = [(0, 0)]
        steps = bytearray(len(observed))
        for j, (when, actual, group) in enumerate(observed):
            score = previous[j + 1]
            if current[j] > score:
                score, steps[j] = current[j], 1
            distance = abs(when - sample)
            if group == region and actual == state and distance <= TRANSITION_MATCH_SAMPLES:
                count, cost = previous[j]
                match = (count + 1, cost - distance)
                if match > score:
                    score, steps[j] = match, 2
            current.append(score)
        previous = current
        trace.append(steps)
    i, j = len(expected), len(observed)
    lags = []
    while i and j:
        action = trace[i - 1][j - 1]
        if action == 2:
            lags.append((observed[j - 1][0] - expected[i - 1][0]) * 1000 / RATE)
        if action != 1:
            i -= 1
        if action != 0:
            j -= 1
    return lags[::-1]


def compare(times, aperture, intervals):
    if (len(times) != len(aperture) or not 2 <= len(times) <= 250
            or any(not math.isfinite(value) or value < 0 for value in aperture)
            or max(aperture) <= min(aperture)):
        raise ValueError("VISUAL_ACTIVITY_UNAVAILABLE")
    if (times[0] != 0 or any(not math.isfinite(t) or not 0 <= t < MAX_SECONDS for t in times)
            or any(b <= a for a, b in zip(times, times[1:]))):
        raise ValueError("INVALID_FRAME_CLOCK")
    # Use the same decoded-pixel threshold as the existing J16 activity measure.
    threshold = min(aperture) + 0.20 * (max(aperture) - min(aperture))
    counts = {"OPEN": {"OPEN": 0, "CLOSED": 0}, "CLOSED": {"OPEN": 0, "CLOSED": 0}}
    regions = [0]
    expected_transitions = []
    for left, right in zip(intervals, intervals[1:]):
        gap = left["endSampleExclusive"] != right["startSample"]
        regions.append(regions[-1] + int(gap))
        if not gap and left["mouthState"] != right["mouthState"]:
            expected_transitions.append((right["startSample"], right["mouthState"], regions[-1]))
    frame_regions = []
    cursor = 0
    for time, pixels in zip(times, aperture):
        sample = round(time * RATE)
        while cursor < len(intervals) and sample >= intervals[cursor]["endSampleExclusive"]:
            cursor += 1
        if cursor == len(intervals) or sample < intervals[cursor]["startSample"]:
            frame_regions.append(None)
            continue
        frame_regions.append(regions[cursor])
        expected = intervals[cursor]["mouthState"]
        observed = "OPEN" if pixels > threshold else "CLOSED"
        counts[expected][observed] += 1
    total = sum(sum(row.values()) for row in counts.values())
    if not total or any(sum(row.values()) == 0 for row in counts.values()):
        raise ValueError("INSUFFICIENT_ANNOTATED_STATES")
    observed_states = ["OPEN" if pixels > threshold else "CLOSED" for pixels in aperture]
    changes = [i for i in range(1, len(times)) if observed_states[i] != observed_states[i - 1]]
    observed_transitions = [(round(times[i] * RATE), observed_states[i], frame_regions[i]) for i in changes
                            if frame_regions[i] is not None and frame_regions[i] == frame_regions[i - 1]]
    lags = transition_lags(expected_transitions, observed_transitions)
    return {"annotatedFrames": total, "unannotatedFrames": len(times) - total, "confusion": counts,
            "frameAgreement": (counts["OPEN"]["OPEN"] + counts["CLOSED"]["CLOSED"]) / total,
            "visualPixelThreshold": threshold, "matchedTransitions": len(lags),
            "unmatchedAnnotatedTransitions": len(expected_transitions) - len(lags),
            "unmatchedVisualTransitions": len(observed_transitions) - len(lags),
            "unannotatedVisualTransitions": len(changes) - len(observed_transitions),
            "transitionLagMillis": lags, "transitionMatchWindowMillis": 250,
            "frameObservation": "PRESENTATION_TIMESTAMP"}


def measure(video, dub, provenance, reference, ffmpeg, ffprobe):
    if reference is None or not reference.is_file():
        return {"status": "NOT_ESTABLISHED", "reason": "INDEPENDENT_ANNOTATION_UNAVAILABLE",
                "visualSyncQualification": "NOT_ESTABLISHED"}
    if any(not p.is_file() for p in (video, dub, provenance)) or video.stat().st_size > MAX_VIDEO_BYTES \
            or dub.stat().st_size > MAX_VIDEO_BYTES:
        raise ValueError("MEDIA_UNAVAILABLE_OR_TOO_LARGE")
    record, provenance_sha = load_json(provenance)
    video_sha = sha(video.read_bytes())
    generator = validate_source_binding(record)
    dub_bytes = dub.read_bytes()
    if (record.get("candidateSha256") != video_sha
            or record.get("dubWavSha256") != sha(dub_bytes)
            or record.get("framesPerSecond") != generator.FPS or record.get("sampleFrames") != generator.SAMPLES
            or record.get("sampleRate") != RATE
            or record.get("method") != "PINNED_VECTOR_FACE_DUB_PCM_COMPRESSED_RMS_APERTURE"):
        raise ValueError("CANDIDATE_PROVENANCE_MISMATCH")
    def run(command):
        return subprocess.run(command, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout
    metadata = json.loads(run([str(ffprobe), "-v", "error", "-show_streams", "-of", "json", str(video)]))
    streams = metadata["streams"]
    videos = [s for s in streams if s.get("codec_type") == "video"]
    audios = [s for s in streams if s.get("codec_type") == "audio"]
    if len(videos) != 1 or (videos[0].get("width"), videos[0].get("height")) != (640, 360) \
            or not 0 < float(videos[0].get("duration", 0)) <= MAX_SECONDS \
            or not 1 <= int(videos[0].get("nb_frames", 0)) <= 250 \
            or len(audios) != 1 or audios[0].get("codec_name") != "alac" \
            or int(audios[0].get("sample_rate", 0)) != RATE or audios[0].get("channels") != 1 \
            or not all(abs(float(s.get("start_time", -1))) <= 1 / RATE for s in videos + audios):
        raise ValueError("UNSUPPORTED_AUTHORED_FACE_CLOCK")
    def pcm(path):
        return run([str(ffmpeg), "-nostdin", "-v", "error", "-i", str(path), "-t", str(MAX_SECONDS), "-map", "0:a:0",
                    "-ac", "1", "-ar", str(RATE), "-c:a", "pcm_s16le", "-f", "s16le", "-"])
    with wave.open(io.BytesIO(dub_bytes), "rb") as audio:
        if ((audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getcomptype()) != (1, 2, RATE, "NONE")
                or audio.getnframes() != generator.SAMPLES):
            raise ValueError("UNSUPPORTED_DUB_CLOCK")
        expected = audio.readframes(audio.getnframes())
    if (len(expected) != 2 * generator.SAMPLES
            or not all(abs(float(s.get("duration", 0)) - len(expected) / (2 * RATE)) <= 1 / RATE
                       for s in videos + audios)
            or pcm(video) != expected):
        raise ValueError("DECODED_AUDIO_MISMATCH")
    annotations, reference_sha = load_json(reference)
    intervals = reference_intervals(annotations, video_sha, sha(expected), len(expected) // 2)
    visual = load_helper("j16_visual", "measure-j16-visual-activity.py")
    times, aperture, _ = visual.decoded(video, str(ffmpeg), str(ffprobe))
    if (len(times) != int(videos[0]["nb_frames"]) or len(times) * RATE != generator.SAMPLES * generator.FPS
            or not all(abs(t - i / generator.FPS) <= 1 / RATE for i, t in enumerate(times))
            or sha(video.read_bytes()) != video_sha):
        raise ValueError("CANDIDATE_PROVENANCE_MISMATCH")
    return {"status": "DIAGNOSTIC_MEASUREMENT", "measurement": compare(times, aperture, intervals),
            "videoSha256": video_sha, "pcmSha256": sha(expected), "referenceSha256": reference_sha,
            "provenanceSha256": provenance_sha,
            "referenceAuthority": "NOT_VERIFIED", "visualSyncQualification": "NOT_ESTABLISHED",
            "scope": "Decoded authored-face aperture versus supplied audio annotations; no phonetic or human qualification."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("video", "dub", "provenance"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--reference", type=Path)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--ffprobe", default="ffprobe")
    args = parser.parse_args()
    try:
        result = measure(args.video, args.dub, args.provenance, args.reference, args.ffmpeg, args.ffprobe)
    except (ValueError, OSError, KeyError, TypeError, AttributeError, AssertionError, wave.Error, subprocess.SubprocessError):
        result = {"status": "NOT_ESTABLISHED", "reason": "INVALID_OR_UNAVAILABLE_EVIDENCE",
                  "visualSyncQualification": "NOT_ESTABLISHED"}
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
