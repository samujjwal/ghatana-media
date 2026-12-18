#!/usr/bin/env python3
"""Compare independently supplied audio annotations with decoded authored-face pixels.

This measures coarse open/closed activity only. Annotation authority and human
lip-sync qualification are not established by this offline diagnostic.
"""

import argparse
import hashlib
import importlib.util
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


def face_generator():
    path = Path(__file__).with_name("reanimate-j16-authored-face.py")
    spec = importlib.util.spec_from_file_location("j16_face_generator", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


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
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)


def reference_intervals(reference, video_sha, pcm_sha, samples):
    if (reference.get("schemaVersion") != "ghatana.media.j16.audio-annotations.v1"
            or reference.get("videoSha256") != video_sha or reference.get("pcmSha256") != pcm_sha
            or reference.get("sampleRate") != RATE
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


def compare(times, aperture, intervals):
    if len(times) != len(aperture) or len(times) < 2 or max(aperture) <= min(aperture):
        raise ValueError("VISUAL_ACTIVITY_UNAVAILABLE")
    if any(not math.isfinite(t) or t < 0 for t in times) or any(b <= a for a, b in zip(times, times[1:])):
        raise ValueError("INVALID_FRAME_CLOCK")
    # Use the same decoded-pixel threshold as the existing J16 activity measure.
    threshold = min(aperture) + 0.20 * (max(aperture) - min(aperture))
    counts = {"OPEN": {"OPEN": 0, "CLOSED": 0}, "CLOSED": {"OPEN": 0, "CLOSED": 0}}
    cursor = 0
    for time, pixels in zip(times, aperture):
        sample = round(time * RATE)
        while cursor < len(intervals) and sample >= intervals[cursor]["endSampleExclusive"]:
            cursor += 1
        if cursor == len(intervals) or sample < intervals[cursor]["startSample"]:
            continue
        expected = intervals[cursor]["mouthState"]
        observed = "OPEN" if pixels > threshold else "CLOSED"
        counts[expected][observed] += 1
    total = sum(sum(row.values()) for row in counts.values())
    if not total or any(sum(row.values()) == 0 for row in counts.values()):
        raise ValueError("INSUFFICIENT_ANNOTATED_STATES")
    expected_transitions = [(right["startSample"], right["mouthState"])
                            for left, right in zip(intervals, intervals[1:])
                            if left["endSampleExclusive"] == right["startSample"]
                            and left["mouthState"] != right["mouthState"]]
    observed_states = ["OPEN" if pixels > threshold else "CLOSED" for pixels in aperture]
    observed_transitions = [(round(times[i] * RATE), observed_states[i]) for i in range(1, len(times))
                            if observed_states[i] != observed_states[i - 1]]
    available = set(range(len(observed_transitions)))
    lags = []
    for sample, state in expected_transitions:
        candidates = [i for i in available if observed_transitions[i][1] == state
                      and abs(observed_transitions[i][0] - sample) <= TRANSITION_MATCH_SAMPLES]
        if candidates:
            nearest = min(candidates, key=lambda i: (abs(observed_transitions[i][0] - sample), i))
            available.remove(nearest)
            lags.append((observed_transitions[nearest][0] - sample) * 1000 / RATE)
    return {"annotatedFrames": total, "unannotatedFrames": len(times) - total, "confusion": counts,
            "frameAgreement": (counts["OPEN"]["OPEN"] + counts["CLOSED"]["CLOSED"]) / total,
            "visualPixelThreshold": threshold, "matchedTransitions": len(lags),
            "unmatchedAnnotatedTransitions": len(expected_transitions) - len(lags),
            "transitionLagMillis": lags, "transitionMatchWindowMillis": 250,
            "frameObservation": "PRESENTATION_TIMESTAMP"}


def measure(video, dub, provenance, reference, ffmpeg, ffprobe):
    if reference is None or not reference.is_file():
        return {"status": "NOT_ESTABLISHED", "reason": "INDEPENDENT_ANNOTATION_UNAVAILABLE",
                "visualSyncQualification": "NOT_ESTABLISHED"}
    if any(not p.is_file() for p in (video, dub, provenance)) or video.stat().st_size > MAX_VIDEO_BYTES \
            or dub.stat().st_size > MAX_VIDEO_BYTES:
        raise ValueError("MEDIA_UNAVAILABLE_OR_TOO_LARGE")
    record = load_json(provenance)
    video_sha = sha(video.read_bytes())
    validate_source_binding(record)
    if (record.get("candidateSha256") != video_sha
            or record.get("dubWavSha256") != sha(dub.read_bytes())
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
            or abs(float(audios[0].get("start_time", -1))) > 1 / RATE:
        raise ValueError("UNSUPPORTED_AUTHORED_FACE_CLOCK")
    def pcm(path):
        return run([str(ffmpeg), "-nostdin", "-v", "error", "-i", str(path), "-t", str(MAX_SECONDS), "-map", "0:a:0",
                    "-ac", "1", "-ar", str(RATE), "-c:a", "pcm_s16le", "-f", "s16le", "-"])
    with wave.open(str(dub), "rb") as audio:
        if ((audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getcomptype()) != (1, 2, RATE, "NONE")
                or not 0 < audio.getnframes() <= MAX_SECONDS * RATE):
            raise ValueError("UNSUPPORTED_DUB_CLOCK")
        expected = audio.readframes(audio.getnframes())
    if (not expected or abs(float(audios[0].get("duration", 0)) - len(expected) / (2 * RATE)) > 1 / RATE
            or pcm(video) != expected):
        raise ValueError("DECODED_AUDIO_MISMATCH")
    intervals = reference_intervals(load_json(reference), video_sha, sha(expected), len(expected) // 2)
    spec = importlib.util.spec_from_file_location("j16_visual", Path(__file__).with_name("measure-j16-visual-activity.py"))
    visual = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(visual)
    times, aperture, _ = visual.decoded(video, str(ffmpeg), str(ffprobe))
    return {"status": "DIAGNOSTIC_MEASUREMENT", "measurement": compare(times, aperture, intervals),
            "videoSha256": video_sha, "pcmSha256": sha(expected), "referenceSha256": sha(reference.read_bytes()),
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
