#!/usr/bin/env python3
"""Measure the catalogued J06 AAC cues and decoded shapes on their shared presentation clock.

This checks source preparation only. The generated utterances do not establish
spoken-word truth, model accuracy, current runtime admission or human review.
"""

from datetime import datetime, timezone
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import wave

import numpy as np


PACKS = Path(__file__).resolve().parents[2] / "examples/media-reference-pack"
WIDTH, HEIGHT, FPS, RATE = 640, 360, 24, 24_000
SCENES, SCENE_FRAMES = 3, 120
FRAMES = SCENES * SCENE_FRAMES
SAMPLES_PER_FRAME = RATE // FPS
SAMPLES = FRAMES * SAMPLES_PER_FRAME
SPEECH_RATE = 16_000
SPEECH_SAMPLES = SAMPLES * SPEECH_RATE // RATE
FRAME_BYTES = WIDTH * HEIGHT * 3
# Same decoded color-mask tolerance as test_j06_generated_grounded.py.
EDGE_TOLERANCE = 7


def reference():
    spec = importlib.util.spec_from_file_location("source_catalog", PACKS / "generate-verified-source-license-catalog.py")
    catalog = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(catalog)
    expected, = catalog.j06_generated_entries()
    entries = json.loads(catalog.OUTPUT.read_bytes())["entries"]
    if ([item for item in entries if item["id"] == expected["id"]] != [expected]
            or expected["allowedProcessingPurposes"] != ["grounded-answer"]
            or expected["requiresHumanConsent"] is not False
            or datetime.fromisoformat(expected["expiresAt"].replace("Z", "+00:00")) <= datetime.now(timezone.utc)):
        raise ValueError("J06_CATALOG_BINDING_MISMATCH")
    # Use these same immutable bytes for probing, decoding and measuring.
    def pinned(name, digest):
        path = catalog.J06_GENERATED / name
        if path.is_symlink() or not path.is_file():
            raise ValueError("J06_INPUT_UNAVAILABLE")
        with path.open("rb") as stream:
            data = stream.read(1_048_577)
        if len(data) > 1_048_576 or hashlib.sha256(data).hexdigest() != digest:
            raise ValueError("J06_INPUT_MISMATCH")
        return data
    manifest = json.loads(pinned("manifest.json", expected["preparationManifestSha256"]))
    video = pinned("prepared/j06-grounded-geometry.mp4", expected["preparedArtifactSha256"])
    wav = pinned("sources/narration.wav", expected["upstreamFileSha256s"][0])
    if manifest["clock"] != {"fpsNumerator": FPS, "fpsDenominator": 1, "width": WIDTH, "height": HEIGHT,
                             "sampleRate": RATE, "durationFrames": FRAMES}:
        raise ValueError("J06_REFERENCE_CLOCK_MISMATCH")
    with wave.open(io.BytesIO(wav)) as audio:
        if (audio.getframerate(), audio.getsampwidth(), audio.getnchannels(), audio.getnframes(),
                audio.getcomptype()) != (RATE, 2, 1, SAMPLES, "NONE"):
            raise ValueError("J06_PCM_CLOCK_MISMATCH")
        pcm = np.frombuffer(audio.readframes(SAMPLES), dtype="<i2")
    if pcm.size != SAMPLES:
        raise ValueError("J06_PCM_TRUNCATED")
    return expected, manifest["scenes"], video, pcm


def check_clock(probe):
    """Require exact PTS for every frame, including a proven final AAC padding count."""
    video, audio = probe["streams"]
    if ((video["codec_name"], video["time_base"], video["start_pts"], video["duration_ts"],
         video["width"], video["height"]) != ("h264", "1/12288", 0, FRAMES * 512, WIDTH, HEIGHT)
            or (audio["codec_name"], audio["time_base"], audio["start_pts"], audio["duration_ts"],
                audio["channels"], audio["sample_rate"]) != ("aac", "1/24000", 0, SAMPLES, 1, str(RATE))):
        raise ValueError("J06_STREAM_CLOCK_MISMATCH")
    ordinal = cursor = padding = 0
    for frame in probe["frames"]:
        pts = frame["pts"]
        duration = frame.get("duration", frame.get("pkt_duration"))
        if type(pts) is not int or type(duration) is not int or duration <= 0:
            raise ValueError("J06_INVALID_FRAME_CLOCK")
        if frame["media_type"] == "video":
            if pts != ordinal * 512 or duration != 512:
                raise ValueError("J06_VIDEO_CLOCK_DISCONTINUITY")
            ordinal += 1
        elif frame["media_type"] == "audio":
            if (pts != cursor or frame["nb_samples"] != 1024 or cursor >= SAMPLES
                    or duration != min(1024, SAMPLES - cursor)):
                raise ValueError("J06_AUDIO_CLOCK_DISCONTINUITY")
            cursor += duration
            padding = frame["nb_samples"] - duration
        else:
            raise ValueError("J06_UNEXPECTED_STREAM")
    if (ordinal, cursor) != (FRAMES, SAMPLES):
        raise ValueError("J06_INCOMPLETE_CLOCK")
    return padding


def locate_cue(template, decoded):
    """Search all complete, non-wrapping placements by normalized waveform correlation."""
    x, y = np.asarray(template, dtype=np.float64), np.asarray(decoded, dtype=np.float64)
    if not 1 < len(x) <= len(y) <= SAMPLES:
        raise ValueError("J06_INVALID_CUE")
    # Linear convolution with the reversed cue. Only complete windows are eligible.
    n = 1 << (len(x) + len(y) - 2).bit_length()
    dots = np.fft.irfft(np.fft.rfft(x[::-1], n) * np.fft.rfft(y, n), n)[len(x) - 1:len(y)]
    energy = np.concatenate(([0.0], np.cumsum(y * y)))
    norms = np.sqrt(np.sum(x * x) * (energy[len(x):] - energy[:-len(x)]))
    scores = np.divide(dots, norms, out=np.full_like(dots, -np.inf), where=norms > 0)
    position = int(np.argmax(scores))
    best = float(scores[position])
    if not 0 < best <= 1 + 1e-10 or np.count_nonzero(np.isclose(scores, best, rtol=1e-10, atol=1e-12)) != 1:
        raise ValueError("J06_CUE_ABSENT_OR_AMBIGUOUS")
    return position, min(1.0, best)


def check_speech_cue(pcm, start, end, speech):
    """Measure the speech child's 16 kHz clock independently of FFmpeg's resampler."""
    if (len(speech) != SPEECH_SAMPLES or not 0 <= start < end <= len(pcm)
            or start % 3 or end % 3):
        raise ValueError("J06_SPEECH_CLOCK_MISMATCH")
    # A 16 kHz sample is exactly 1.5 source samples apart. Interpolation gives
    # a separate timing reference at 0, 1.5, 3, 4.5 ... without using model output.
    triples = pcm[start:end].astype(np.float64).reshape(-1, 3)
    template = np.column_stack((triples[:, 0], (triples[:, 1] + triples[:, 2]) / 2)).ravel()
    position, score = locate_cue(template, speech)
    expected = start * SPEECH_RATE // RATE
    if position != expected:
        raise ValueError("J06_SPEECH_CUE_DISPLACED")
    return {"speechStartSample": position, "speechEndSampleExclusive": position + len(template),
            "speechLagSamples": position - expected, "speechNormalizedCorrelation": score}


def shape_bounds(rgb, shape):
    # Preserve the source-pack masks. Signed channels avoid uint8 addition overflow.
    r, g, b = np.frombuffer(rgb, dtype=np.uint8).reshape(HEIGHT, WIDTH, 3).astype(np.int16).transpose(2, 0, 1)
    if shape == "square":
        mask = (b > 120) & (b > r + 60) & (b > g + 30)
    elif shape == "circle":
        mask = (r > 140) & (r > g + 70) & (r > b + 60)
    elif shape == "triangle":
        mask = (g > 70) & (g > r + 30) & (g > b + 15)
    else:
        raise ValueError("J06_UNKNOWN_SHAPE")
    xs, ys = np.flatnonzero(mask.any(axis=0)), np.flatnonzero(mask.any(axis=1))
    if not len(xs):
        raise ValueError("J06_MISSING_REGION")
    return [int(xs[0]), int(ys[0]), int(xs[-1]), int(ys[-1])]


def compare(scenes, pcm, decoded, frames):
    if len(scenes) != SCENES or len(pcm) != SAMPLES or len(decoded) != SAMPLES:
        raise ValueError("J06_INCOMPLETE_SOURCE")
    results = []
    for i, scene in enumerate(scenes):
        first, end = i * SCENE_FRAMES, (i + 1) * SCENE_FRAMES
        cue = scene["speechInterval"]
        a, b = cue["startSample"], cue["endSample"]
        if ((scene["firstFrame"], scene["endFrameExclusive"]) != (first, end)
                or len(scene["frameBoxesXyxy"]) != SCENE_FRAMES or type(a) is not int or type(b) is not int
                or not first * SAMPLES_PER_FRAME <= a < b <= end * SAMPLES_PER_FRAME):
            raise ValueError("J06_SCENE_BINDING_MISMATCH")
        position, score = locate_cue(pcm[a:b], decoded)
        if position != a:
            raise ValueError("J06_CUE_DISPLACED")
        worst = 0
        for box in scene["frameBoxesXyxy"]:
            rgb = frames.read(FRAME_BYTES)
            if len(rgb) != FRAME_BYTES:
                raise ValueError("J06_FRAME_MISSING")
            actual = shape_bounds(rgb, scene["shape"])
            worst = max(worst, max(abs(x - y) for x, y in zip(actual, box, strict=True)))
        if worst > EDGE_TOLERANCE:
            raise ValueError("J06_REGION_MISMATCH")
        results.append({"startSample": a, "endSampleExclusive": b, "lagSamples": position - a,
                        "normalizedCorrelation": score, "firstOverlappingFrame": a // SAMPLES_PER_FRAME,
                        "endFrameExclusive": (b + SAMPLES_PER_FRAME - 1) // SAMPLES_PER_FRAME,
                        "sceneFramesCompared": SCENE_FRAMES, "maximumBoxEdgeErrorPixels": worst})
    if frames.read(1):
        raise ValueError("J06_UNEXPECTED_FRAME")
    return results


def measure():
    binding, scenes, video, pcm = reference()
    def decode(command, output=subprocess.PIPE):
        return subprocess.run(command, input=video, stdout=output, stderr=subprocess.PIPE,
                              check=True, timeout=45).stdout
    probe = decode(["ffprobe", "-v", "error", "-protocol_whitelist", "pipe", "-show_entries",
                    "stream=codec_name,time_base,start_pts,duration_ts,width,height,channels,sample_rate:"
                    "frame=media_type,pts,duration,pkt_duration,nb_samples", "-of", "json", "pipe:0"])
    padding = check_clock(json.loads(probe))
    command = ["ffmpeg", "-v", "error", "-nostdin", "-xerror", "-threads", "1",
               "-protocol_whitelist", "pipe", "-i", "pipe:0"]
    raw = decode(command + ["-map", "0:a:0", "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1"])
    samples = np.frombuffer(raw, dtype="<i2")
    if len(samples) != SAMPLES + padding:
        raise ValueError("J06_DECODE_LENGTH_MISMATCH")
    # Match LocalMediaAudioExtractor's trim-before-resampling order.
    speech = np.frombuffer(decode(command + ["-map", "0:a:0", "-af", f"atrim=end_sample={SAMPLES}",
                           "-ac", "1", "-ar", str(SPEECH_RATE), "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1"]),
                           dtype="<i2")
    with tempfile.TemporaryFile() as frames:
        decode(command + ["-map", "0:v:0", "-fps_mode", "passthrough", "-frames:v", str(FRAMES + 1),
                          "-threads", "1", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1"], frames)
        frames.seek(0)
        measurements = compare(scenes, pcm, samples[:SAMPLES], frames)
    for cue in measurements:
        cue.update(check_speech_cue(pcm, cue["startSample"], cue["endSampleExclusive"], speech))
    return {"status": "DIAGNOSTIC_MEASUREMENT", "scope": "GENERATED_SOURCE_CLOCK_AND_GEOMETRY_ONLY",
            "videoSha256": binding["preparedArtifactSha256"], "manifestSha256": binding["preparationManifestSha256"],
            "audioSamples": SAMPLES, "sampleRate": RATE, "terminalPaddingSamples": padding,
            "speechSamples": len(speech), "speechSampleRate": SPEECH_RATE,
            "videoFrames": FRAMES, "framesPerSecond": FPS, "cues": measurements,
            "spokenWordAccuracy": "NOT_MEASURED", "groundingQualification": "NOT_ESTABLISHED"}


if __name__ == "__main__":
    try:
        print(json.dumps(measure(), sort_keys=True, allow_nan=False))
    except (ValueError, TypeError, KeyError, OSError, EOFError, wave.Error, subprocess.SubprocessError):
        raise SystemExit("J06 source alignment unavailable or inconsistent. No qualification established.") from None
