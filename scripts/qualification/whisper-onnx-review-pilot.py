#!/usr/bin/env python3
"""Run the pinned review-only Java ONNX candidate on LibriSpeech clips.

This diagnostic uses the existing pinned publisher archive and selection helper.
It does not establish Common Voice, app-domain, timestamp or production quality.
Audio, references and predictions stay in a private temporary directory or memory.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("librispeech_pilot", Path(__file__).with_name("whisper-librispeech-pilot.py"))
PILOT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PILOT)
TEST = "com.ghatana.media.stt.engine.onnx.WhisperReviewSpeechPilotTest"
REPORT = ROOT / "libs/java/common/build/test-results/test" / ("TEST-" + TEST + ".xml")


def evaluate(args):
    with tempfile.TemporaryDirectory(prefix="media-whisper-review-pilot-") as directory:
        root = Path(directory)
        for source, name in ((args.graphs / "encoder.onnx", "encoder.onnx"),
                             (args.graphs / "decoder.onnx", "decoder.onnx"),
                             (args.frontend / "multilingual.tiktoken", "multilingual.tiktoken"),
                             (args.frontend / "mel_filters.npz", "mel_filters.npz")):
            os.link(source.resolve(strict=True), root / name)
        with PILOT.pinned_archive(args.archive) as archive:
            clips = PILOT.select_speaker_balanced_clips(archive, root, speaker_count=args.speakers)
        rows, manifest = [], []
        audio_seconds = 0.0
        for index, (clip, path, audio_sha, reference) in enumerate(clips):
            wav = path.with_suffix(".wav")
            subprocess.run([str(args.ffmpeg), "-nostdin", "-v", "error", "-y", "-i", str(path),
                            "-t", "31", "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(wav)],
                           check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            seconds = PILOT.pcm_seconds(wav)
            if seconds > 30:
                raise ValueError("pilot clip exceeds model duration")
            import wave
            with wave.open(str(wav), "rb") as audio:
                (root / f"{index}.pcm").write_bytes(audio.readframes(audio.getnframes()))
            audio_seconds += seconds
            rows.append({"clipId": clip, "transcript": PILOT.normalize_english(reference)})
            manifest.append([clip, audio_sha, hashlib.sha256(reference.encode()).hexdigest()])
        if len(rows) != 2 * args.speakers:
            raise ValueError("incomplete pilot")
        env = {**os.environ, "JAVA_HOME": str(args.java_home.resolve()),
               "GHATANA_MEDIA_WHISPER_PILOT_DIR": str(root),
               "GHATANA_MEDIA_WHISPER_PILOT_CLIPS": str(len(rows)),
               "GHATANA_MEDIA_WHISPER_ORT_INTRA_OP_THREADS": "2", "PYTHONDONTWRITEBYTECODE": "1"}
        start = time.time()
        subprocess.run([str(args.gradle.resolve()), ":services:media:libs:java:common:test", "--tests", TEST,
                        "--rerun", "--offline", "--no-daemon", "--max-workers=2"],
                       cwd=ROOT, env=env, check=True, timeout=1800,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        report = ET.parse(REPORT).getroot()
        if (REPORT.stat().st_mtime < start - 2 or report.get("tests") != "1"
                or any(report.get(key) != "0" for key in ("skipped", "failures", "errors"))):
            raise ValueError("pilot test did not execute successfully")
        predictions = [{"clipId": row["clipId"], "text": PILOT.normalize_english(
            (root / f"{index}.prediction").read_text())} for index, row in enumerate(rows)]
        scorer = (ROOT / "scripts/qualification/asr-scoring.mjs").as_uri()
        code = ("import {scoreLocale} from " + json.dumps(scorer) + ";"
                "let s=''; for await (const c of process.stdin) s+=c;"
                "const {rows,predictions}=JSON.parse(s); process.stdout.write(JSON.stringify(scoreLocale(rows,predictions)));")
        score = subprocess.run(["node", "--input-type=module", "-e", code],
                               input=json.dumps({"rows": rows, "predictions": predictions}), text=True,
                               capture_output=True, check=True, timeout=30)
        inference_seconds = int((root / "inference-nanos").read_text()) / 1_000_000_000
        incomplete = int((root / "incomplete-count").read_text())
        if not 0 <= incomplete <= len(rows):
            raise ValueError("invalid decoder failure count")
        return {"scope": "REVIEW_ONLY_SPEAKER_BALANCED_NOT_QUALIFIED",
                "source": "https://www.openslr.org/12/", "license": "CC BY 4.0",
                "attribution": "LibriSpeech, Vassil Panayotov et al.; LibriVox recordings",
                "archiveSha256": PILOT.ARCHIVE_SHA256,
                "selectionSha256": hashlib.sha256(json.dumps(manifest, separators=(",", ":")).encode()).hexdigest(),
                "encoderSha256": PILOT.digest_file(args.graphs / "encoder.onnx"),
                "decoderSha256": PILOT.digest_file(args.graphs / "decoder.onnx"),
                "speakerCount": args.speakers, "audioSeconds": audio_seconds,
                "decoderIncompleteCount": incomplete,
                "inferenceSeconds": inference_seconds, "realTimeFactor": inference_seconds / audio_seconds,
                "gradleWallSeconds": time.time() - start,
                "scoring": json.loads(score.stdout),
                "limitations": ["archive-order selection", "training overlap unknown", "no word timestamps",
                                "not Common Voice or app-domain qualification", "no production rights inferred"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("archive", "graphs", "frontend", "gradle", "java-home", "ffmpeg"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--speakers", type=int, choices=(1, 12), default=12,
                        help="one-speaker smoke or the existing 12-speaker pilot")
    try:
        print(json.dumps(evaluate(parser.parse_args()), sort_keys=True))
    except Exception as error:
        # Do not emit private paths, source transcripts or model output on failure.
        raise SystemExit(f"Review pilot failed ({type(error).__name__}); no clip data emitted") from None
