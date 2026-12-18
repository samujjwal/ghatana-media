#!/usr/bin/env python3
"""Create an unregistered J16 qualification candidate from the pinned CC0 vector face.

This test helper replaces the authored mouth aperture using the actual dub PCM.
It establishes neither phonetic alignment nor human lip synchronization. The
caller must first obtain the exact authorized source and dub through the normal
Media workflow. It never registers artifacts or grants rights.
"""

import argparse
import hashlib
import importlib.util
import json
import math
from pathlib import Path
import struct
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[2]
SOURCE_VIDEO_SHA = "b6ccabfd2382b2756e9eacd35ee470751965dafdbfc365d19b65fcb649b2b774"
SOURCE_PCM_SHA = "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe"
SOURCE_V4_VIDEO_SHA = "5c0dea9cb2ab1217d6714175bfaa3946933ec06ac32871da53df66a918d896a6"
SOURCE_V4_PCM_SHA = "ba21aa680fa6aec37873c49f4a0c9ac58285e1128f321bc65bbfab124ac01fc5"
CONTAINER_GENERATOR = ROOT / "examples/media-reference-pack/prepare-j16-animated-source-v4.py"
CONTAINER_GENERATOR_SHA = "dbece9bf9178b838c940ae257a1f726b94a78c0ebeb3cfd301ec7a68f0d6692f"
GENERATOR_SHA = "48049a96090192fd3f5c165ca4e883fee47d14c1e79df80e5ae8ec6e61d89ba4"
GENERATOR = ROOT / "examples/media-reference-pack/prepare-j16-animated-source-v3.py"
RATE, FPS, SAMPLES = 24000, 20, 156000


def digest(data):
    return hashlib.sha256(data).hexdigest()


def source_speech_sha(video_sha):
    """Resolve only the pinned face and its container-only v4 derivative."""
    if digest(GENERATOR.read_bytes()) != GENERATOR_SHA:
        raise ValueError("pinned face generator changed")
    if video_sha == SOURCE_VIDEO_SHA:
        return SOURCE_PCM_SHA
    if video_sha == SOURCE_V4_VIDEO_SHA:
        if digest(CONTAINER_GENERATOR.read_bytes()) != CONTAINER_GENERATOR_SHA:
            raise ValueError("pinned container generator changed")
        return SOURCE_V4_PCM_SHA
    raise ValueError("only the pinned authored J16 faces are supported")


def apertures(wav_bytes):
    import io
    with wave.open(io.BytesIO(wav_bytes), "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getnframes()) != (
                1, 2, RATE, SAMPLES):
            raise ValueError("dub must occupy the exact J16 mono PCM clock")
        raw = audio.readframes(SAMPLES)
    samples = struct.unpack(f"<{SAMPLES}h", raw)
    step = RATE // FPS
    rms = [math.sqrt(sum(x * x for x in samples[i:i + step]) / step)
           for i in range(0, SAMPLES, step)]
    peak = max(rms)
    if not peak:
        raise ValueError("dub contains no measurable activity")
    # A 2:1 compression ratio preserves quieter articulation in the drawn aperture.
    # This transfer is independent of the measurement thresholds and the language.
    return [1 + round(13 * math.sqrt(energy / peak)) for energy in rms]


def require_baseline_audio(ffmpeg, baseline, wav_bytes):
    """Require the baseline's decoded audio to be the exact authorized dub."""
    import io
    with wave.open(io.BytesIO(wav_bytes), "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getnframes()) != (
                1, 2, RATE, SAMPLES):
            raise ValueError("dub must occupy the exact J16 mono PCM clock")
        expected = audio.readframes(SAMPLES)
    decoded = subprocess.run([
        str(ffmpeg), "-nostdin", "-v", "error", "-i", str(baseline), "-map", "0:a:0",
        "-ac", "1", "-ar", str(RATE), "-c:a", "pcm_s16le", "-f", "s16le", "-",
    ], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout
    if decoded != expected:
        raise ValueError("baseline audio differs from the exact dub PCM")


def generate(source_video, dub_wav, timing_file, baseline, output_dir, ffmpeg):
    source = source_video.read_bytes()
    wav = dub_wav.read_bytes()
    timing_bytes = timing_file.read_bytes()
    timing = json.loads(timing_bytes)
    source_sha = digest(source)
    source_speech = source_speech_sha(source_sha)
    if (timing.get("phoneticTiming", {}).get("trackSha256") != digest(wav)
            or timing.get("sourceClock", {}).get("source", {}).get("sha256") != source_speech
            or timing.get("sourceClock", {}).get("sampleRate") != RATE
            or timing.get("sourceClock", {}).get("sampleFrames") != SAMPLES):
        raise ValueError("dub timing does not bind the exact J16 source and WAV")
    if not ffmpeg.is_absolute() or not ffmpeg.is_file():
        raise ValueError("an absolute FFmpeg executable is required")
    require_baseline_audio(ffmpeg, baseline, wav)
    output_dir.mkdir(parents=True, exist_ok=True)
    candidate = output_dir / "candidate.mp4"
    provenance = output_dir / "provenance.json"
    if candidate.exists() or provenance.exists():
        raise ValueError("candidate output already exists")
    spec = importlib.util.spec_from_file_location("j16_authored_face", GENERATOR)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    with tempfile.TemporaryDirectory(prefix="j16-face-", dir=output_dir) as temporary:
        directory = Path(temporary)
        for i, aperture in enumerate(apertures(wav)):
            module.frame(directory / f"frame-{i:04d}.ppm", aperture)
        subprocess.run([
            str(ffmpeg), "-nostdin", "-v", "error", "-y", "-framerate", str(FPS),
            "-i", str(directory / "frame-%04d.ppm"), "-i", str(dub_wav), "-i", str(baseline),
            "-map", "0:v:0", "-map", "1:a:0", "-map", "2:s:0", "-map_metadata", "-1",
            "-c:v", "libx264", "-threads:v", "1", "-preset", "medium", "-crf", "18",
            "-vf", "scale=out_color_matrix=bt709:out_range=tv:flags=bitexact,format=yuv420p",
            "-c:a", "alac", "-c:s", "copy", "-movflags", "+faststart", str(directory / "candidate.mp4"),
        ], check=True, timeout=180)
        candidate_bytes = (directory / "candidate.mp4").read_bytes()
    record = {
        "scope": "UNREGISTERED_DEV_QUALIFICATION_CANDIDATE",
        "method": "PINNED_VECTOR_FACE_DUB_PCM_COMPRESSED_RMS_APERTURE",
        "envelopeCompressionRatio": "2:1",
        "sourceVideoSha256": source_sha, "sourceSpeechSha256": source_speech, "faceGeneratorSha256": GENERATOR_SHA,
        "candidateGeneratorSha256": digest(Path(__file__).read_bytes()),
        "dubWavSha256": digest(wav), "timingSha256": digest(timing_bytes),
        "baselineSha256": digest(baseline.read_bytes()), "candidateSha256": digest(candidate_bytes),
        "ffmpegSha256": digest(ffmpeg.read_bytes()),
        "framesPerSecond": FPS, "sampleRate": RATE, "sampleFrames": SAMPLES,
        "visualSyncQualification": "NOT_ESTABLISHED",
    }
    if source_sha == SOURCE_V4_VIDEO_SHA:
        record["sourceContainerGeneratorSha256"] = CONTAINER_GENERATOR_SHA
    # Publish only complete outputs. Exclusive creation protects an existing run.
    created_candidate = False
    try:
        with candidate.open("xb") as stream:
            created_candidate = True
            stream.write(candidate_bytes)
        with provenance.open("x") as stream:
            stream.write(json.dumps(record, sort_keys=True, indent=2) + "\n")
    except BaseException:
        if created_candidate:
            candidate.unlink(missing_ok=True)
        raise
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("source-video", "dub-wav", "timing", "baseline", "output-dir", "ffmpeg"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    generate(args.source_video, args.dub_wav, args.timing, args.baseline, args.output_dir, args.ffmpeg)


if __name__ == "__main__":
    main()
