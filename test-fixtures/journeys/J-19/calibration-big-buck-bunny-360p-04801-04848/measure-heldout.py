#!/usr/bin/env python3
"""Calibrate the frozen objective on held-out, predetermined encoder probes.

The selected evaluation sequence is never opened. This bounded CRF response
curve uses only frames 04801–04848, performs no optimizer search or selection,
and keeps the user-frozen SSIM target, PSNR role, and search bounds unchanged.
"""
from __future__ import annotations

import hashlib
import json
import math
import subprocess
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CONFIG = ROOT / "evaluation-config.json"
EXPECTED_CONFIG_SHA256 = "de771424509fd7d9ef601b7f7226c8c8d1120402c56677fcca4cc32552e51f68"
PREVIOUS_V1_CONFIG_SHA256 = "f5d40be4b0c66e69177d38145e77b19bbcef603b1e0419e6f68d635546fdef61"
PREVIOUS_V1_RESULT_SHA256 = "77b340c9cfbbf9a31453eaac6a061d7a31a16735e40dada2a58cfe889330b74a"
MAX_TOTAL_SECONDS = 300
MAX_CUMULATIVE_ENCODED_BYTES = 64 * 1024 * 1024
WIDTH, HEIGHT, FRAME_COUNT = 640, 360, 48
FRAME_BYTES = WIDTH * HEIGHT
WINDOW, STRIDE = 8, 4
C1 = (0.01 * 255) ** 2
C2 = (0.03 * 255) ** 2


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def run_json(command: list[str]) -> dict:
    completed = subprocess.run(command, check=True, capture_output=True, text=True)
    return json.loads(completed.stdout)


def presentation_times(path: Path) -> list[str]:
    result = run_json([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_frames",
        "-show_entries", "frame=best_effort_timestamp_time,pts_time", "-of", "json", str(path),
    ])
    frames = result.get("frames", [])
    values = [row.get("best_effort_timestamp_time", row.get("pts_time")) for row in frames]
    if len(values) != FRAME_COUNT or any(value is None for value in values):
        raise SystemExit(f"expected {FRAME_COUNT} exact presentation timestamps in {path}")
    return values


def decode_luma(path: Path, rgb_reference: bool = False) -> bytes:
    video_filter = (
        "scale=out_color_matrix=bt709:out_range=tv,format=yuv444p,extractplanes=y"
        if rgb_reference else "extractplanes=y"
    )
    completed = subprocess.run([
        "ffmpeg", "-nostdin", "-hide_banner", "-v", "error", "-xerror", "-i", str(path),
        "-map", "0:v:0", "-vf", video_filter, "-pix_fmt", "gray", "-f", "rawvideo",
        "-fps_mode", "passthrough", "-",
    ], check=True, capture_output=True)
    raw = completed.stdout
    if len(raw) != FRAME_BYTES * FRAME_COUNT:
        raise SystemExit(f"decoded luma byte count differs from {FRAME_COUNT} {WIDTH}x{HEIGHT} frames: {path}")
    return raw


def measure_pair(reference_raw: bytes, candidate_raw: bytes) -> dict[str, float | int]:
    if len(reference_raw) != FRAME_BYTES * FRAME_COUNT or len(candidate_raw) != len(reference_raw):
        raise SystemExit("decoded luma frame sequences are not exactly aligned")
    frame_ssim: list[float] = []
    frame_mse: list[float] = []
    for index in range(FRAME_COUNT):
        start = index * FRAME_BYTES
        reference = reference_raw[start:start + FRAME_BYTES]
        candidate = candidate_raw[start:start + FRAME_BYTES]
        squared_error = sum((x - y) * (x - y) for x, y in zip(reference, candidate))
        frame_mse.append(squared_error / FRAME_BYTES)
        frame_ssim.append(ssim_luma(reference, candidate))
    mean_mse = sum(frame_mse) / FRAME_COUNT
    psnr = lambda mse: 100.0 if mse <= 0 else min(100.0, 10.0 * math.log10(255.0 * 255.0 / mse))
    return {
        "meanSsimY": round_half_up(sum(frame_ssim) / FRAME_COUNT, 6),
        "minSsimY": round_half_up(min(frame_ssim), 6),
        "meanPsnrY": round_half_up(sum(psnr(mse) for mse in frame_mse) / FRAME_COUNT, 4),
        "globalPsnrY": round_half_up(psnr(mean_mse), 4),
        "minPsnrY": round_half_up(min(psnr(mse) for mse in frame_mse), 4),
        "identicalFrames": sum(value == 0 for value in frame_mse),
    }


def encode_probe(source: Path, output: Path, crf: int, remaining_seconds: float) -> None:
    command = [
        "ffmpeg", "-nostdin", "-hide_banner", "-v", "error", "-xerror", "-y", "-i", str(source),
        "-map", "0:v:0", "-map", "0:a?", "-sn", "-dn", "-c:v", "libx264", "-preset", "medium",
        "-crf", str(crf), "-pix_fmt", "yuv420p", "-threads", "1", "-fps_mode", "passthrough",
        "-fflags", "+bitexact", "-flags:v", "+bitexact", "-map_metadata", "-1",
        "-video_track_timescale", "1000", "-c:a", "copy", str(output),
    ]
    try:
        subprocess.run(command, check=True, capture_output=True, timeout=max(0.1, remaining_seconds))
    except subprocess.TimeoutExpired as expired:
        raise SystemExit(f"held-out calibration exceeded its frozen {MAX_TOTAL_SECONDS}s execution budget") from expired


def verify_probe_shape(path: Path, expected_times: list[str]) -> None:
    probe = run_json(["ffprobe", "-v", "error", "-count_frames", "-show_streams", "-show_format",
                      "-of", "json", str(path)])
    streams = probe.get("streams", [])
    video = [stream for stream in streams if stream.get("codec_type") == "video"]
    if len(streams) != 1 or len(video) != 1:
        raise SystemExit(f"held-out probe must contain one video stream and no audio: {path}")
    stream = video[0]
    if (int(stream.get("width", 0)), int(stream.get("height", 0)),
            stream.get("avg_frame_rate"), int(stream.get("nb_read_frames", "0"))) != (640, 360, "24/1", 48):
        raise SystemExit(f"held-out probe has unexpected geometry or frame rate: {path}")
    if presentation_times(path) != expected_times:
        raise SystemExit(f"held-out probe presentation times differ from the frozen reference: {path}")


def ssim_luma(a: bytes, b: bytes) -> float:
    total = 0.0
    windows = 0
    for y in range(0, HEIGHT - WINDOW + 1, STRIDE):
        for x in range(0, WIDTH - WINDOW + 1, STRIDE):
            sa = sb = saa = sbb = sab = 0
            for row in range(y, y + WINDOW):
                offset = row * WIDTH + x
                for col in range(WINDOW):
                    va = a[offset + col]
                    vb = b[offset + col]
                    sa += va
                    sb += vb
                    saa += va * va
                    sbb += vb * vb
                    sab += va * vb
            n = WINDOW * WINDOW
            ma, mb = sa / n, sb / n
            va, vb = saa / n - ma * ma, sbb / n - mb * mb
            cov = sab / n - ma * mb
            total += ((2 * ma * mb + C1) * (2 * cov + C2)) / ((ma * ma + mb * mb + C1) * (va + vb + C2))
            windows += 1
    return total / windows


def round_half_up(value: float, places: int) -> float:
    scale = 10 ** places
    return math.floor(value * scale + 0.5) / scale


def main() -> None:
    started = time.monotonic()
    result_path = ROOT / "calibration-results.json"
    previous_result_sha256 = sha256(result_path)
    previous_report = json.loads(result_path.read_text(encoding="utf-8"))
    if previous_report.get("schema") == "media.j19.held-out-calibration-result.v1":
        if (previous_result_sha256 != PREVIOUS_V1_RESULT_SHA256
                or previous_report.get("evaluationConfigSha256") != PREVIOUS_V1_CONFIG_SHA256
                or previous_report.get("status") != "MEASURED_FIXED_INPUT_ONLY"):
            raise SystemExit("the original v1 fixed-input calibration result changed unexpectedly")
        old = previous_report.get("measurements", {})
        prior_fixed_input_check: dict[str, object] = {
            "configurationId": "J-19-BBB-360p-frames-04801-04848-eval-v1",
            "evaluationConfigSha256": PREVIOUS_V1_CONFIG_SHA256,
            "resultSha256": previous_result_sha256,
            "status": "MEASURED_FIXED_INPUT_ONLY",
            "configurationSummary": {
                "status": "FROZEN_BEFORE_MEASUREMENT",
                "fixedInputProfile": {"codec": "H.264/AVC", "encoder": "libx264", "preset": "medium",
                                       "crf": 32, "pixelFormat": "yuv420p"},
                "qualityMetric": "mean luma SSIM (8x8 windows, stride 4)",
                "threshold": 0.95,
                "secondaryMetric": "global luma PSNR",
                "secondaryMetricRole": "report-only",
                "measurementScope": "fixed CRF-32 degraded source versus separate lossless reference; no candidate encodes",
            },
            "measurements": {key: old[key] for key in (
                "meanSsimY", "minSsimY", "meanPsnrY", "globalPsnrY", "minPsnrY", "threshold",
                "fixedInputMeetsThreshold")},
            "interpretation": "The v1 run was a fixed CRF-32 feasibility measurement, not a threshold response calibration.",
        }
    elif previous_report.get("schema") == "media.j19.held-out-calibration-result.v2":
        prior_fixed_input_check = previous_report.get("priorFixedInputCheck", {})
        if (prior_fixed_input_check.get("evaluationConfigSha256") != PREVIOUS_V1_CONFIG_SHA256
                or prior_fixed_input_check.get("resultSha256") != PREVIOUS_V1_RESULT_SHA256):
            raise SystemExit("the v2 report no longer preserves the original v1 fixed-input check")
    else:
        raise SystemExit("the existing calibration result has an unexpected schema")

    config_bytes = CONFIG.read_bytes()
    config_digest = hashlib.sha256(config_bytes).hexdigest()
    if config_digest != EXPECTED_CONFIG_SHA256:
        raise SystemExit(f"frozen evaluation config SHA-256 mismatch: {config_digest}")
    config = json.loads(config_bytes)
    if config.get("status") != "FROZEN_BEFORE_MEASUREMENT":
        raise SystemExit("evaluation settings were not frozen before measurement")
    if config.get("measurement", {}).get("threshold") != 0.95:
        raise SystemExit("unexpected frozen luma SSIM threshold")
    bounds = config.get("optimizerPolicy", {})
    if (bounds.get("goal") != "MIN_BYTES_AT_QUALITY" or bounds.get("crfMin") != 12
            or bounds.get("crfMax") != 45 or bounds.get("maxAttempts") != 8
            or bounds.get("deadlineSeconds") != MAX_TOTAL_SECONDS
            or bounds.get("encoderConcurrency") != 1
            or bounds.get("maxCumulativeCandidateBytes") != MAX_CUMULATIVE_ENCODED_BYTES):
        raise SystemExit("optimizer bounds changed from the owner-frozen J-19 evaluation config")
    calibration = config.get("heldOutCalibrationProbes", {})
    crfs = calibration.get("crfValues")
    if (not isinstance(crfs, list) or len(crfs) != 8 or crfs != sorted(set(crfs))
            or any(not isinstance(value, int) or value < 12 or value > 45 for value in crfs)
            or calibration.get("maxProbeEncodes") != 8 or calibration.get("encoderConcurrency") != 1
            or calibration.get("maxTotalExecutionSeconds") != MAX_TOTAL_SECONDS
            or calibration.get("maxCumulativeEncodedBytes") != MAX_CUMULATIVE_ENCODED_BYTES
            or calibration.get("selection") != "NONE; report all fixed probes without choosing an output"):
        raise SystemExit("held-out calibration probes differ from the frozen bounded grid")

    manifest_path = ROOT / "provenance.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if manifest.get("fixtureId") != "J-19-BBB-360p-frames-04801-04848":
        raise SystemExit("unexpected held-out fixture identity")
    frames = manifest["source"].get("frames", [])
    if len(frames) != FRAME_COUNT:
        raise SystemExit(f"expected {FRAME_COUNT} source frame provenance rows, got {len(frames)}")
    for expected_number, row in enumerate(frames, start=4801):
        path = ROOT / row["file"]
        if row.get("sourceFrameNumber") != expected_number or sha256(path) != row["sha256"]:
            raise SystemExit(f"source frame provenance mismatch: {path}")

    reference = ROOT / "prepared" / "big-buck-bunny-04801-04848-24fps-ffv1.mkv"
    degraded = ROOT / "prepared" / "big-buck-bunny-04801-04848-24fps-h264-crf32.mp4"
    expected_outputs = manifest["preparedInputs"]
    if sha256(reference) != expected_outputs["losslessReference"]["sha256"]:
        raise SystemExit("lossless reference hash differs from preparation manifest")
    if sha256(degraded) != expected_outputs["degradedSource"]["sha256"]:
        raise SystemExit("fixed CRF-32 degraded input hash differs from preparation manifest")

    reference_times = presentation_times(reference)
    degraded_times = presentation_times(degraded)
    if reference_times != degraded_times:
        raise SystemExit("reference and degraded source presentation times do not match")

    reference_raw = decode_luma(reference, rgb_reference=True)
    degraded_raw = decode_luma(degraded)
    fixed_measurement = measure_pair(reference_raw, degraded_raw)
    threshold = float(config["measurement"]["threshold"])
    probes: list[dict[str, object]] = []
    cumulative_encoded_bytes = 0
    with tempfile.TemporaryDirectory(prefix="j19-held-out-calibration-") as temporary:
        temporary_root = Path(temporary)
        for index, crf in enumerate(crfs, start=1):
            elapsed = time.monotonic() - started
            if elapsed >= MAX_TOTAL_SECONDS:
                raise SystemExit(f"held-out calibration exceeded its frozen {MAX_TOTAL_SECONDS}s execution budget")
            output = temporary_root / f"fixed-probe-{index}-crf-{crf}.mp4"
            encode_probe(degraded, output, crf, MAX_TOTAL_SECONDS - elapsed)
            verify_probe_shape(output, reference_times)
            output_bytes = output.stat().st_size
            cumulative_encoded_bytes += output_bytes
            if cumulative_encoded_bytes > MAX_CUMULATIVE_ENCODED_BYTES:
                raise SystemExit("held-out calibration exceeded the frozen cumulative encoded-byte budget")
            metrics = measure_pair(reference_raw, decode_luma(output))
            probes.append({
                "probe": index,
                "crf": crf,
                "bytes": output_bytes,
                "sha256": sha256(output),
                "alignmentVerified": True,
                **metrics,
                "meetsFrozenMeanSsimThreshold": metrics["meanSsimY"] >= threshold,
            })
            if time.monotonic() - started >= MAX_TOTAL_SECONDS:
                raise SystemExit(f"held-out calibration exceeded its frozen {MAX_TOTAL_SECONDS}s execution budget")

    report = {
        "schema": "media.j19.held-out-calibration-result.v2",
        "fixtureId": manifest["fixtureId"],
        "status": "OBJECTIVE_RESPONSE_CURVE_MEASURED_NO_SELECTION",
        "purpose": "held-out objective response calibration only; no optimizer search, selection, or perceptual claim",
        "evaluationConfigSha256": config_digest,
        "priorFixedInputCheck": prior_fixed_input_check,
        "provenance": {
            "sourceManifestSha256": sha256(manifest_path),
            "sourceChecksumFileSha256": sha256(ROOT / "SOURCE_SHA256SUMS"),
            "preparationScriptSha256": sha256(ROOT / "prepare.sh"),
            "measurementScriptSha256": sha256(Path(__file__).resolve()),
        },
        "measurementMethod": {
            "methodRef": "media.dev.quality-measurement.luma.v1",
            "methodVersion": "1",
            "scope": "LUMA_FRAME_SEQUENCE",
            "ssim": "mean per-frame SSIM using 8x8 uniform windows, stride 4, C1=(0.01*255)^2, C2=(0.03*255)^2",
            "psnr": "10*log10(255^2 / global mean luma MSE); report-only",
            "inputNormalization": {
                "h264Yuv420p": "extract the encoded 8-bit Y plane directly",
                "ffv1RgbReference": "BT.709 limited-range scale, format=yuv444p, then extract the 8-bit Y plane",
            },
            "independentOfEncoder": True,
            "probeEncode": "Sequential libx264 medium CRF probes re-encoded from the exact fixed degraded input; no adaptive search or output selection",
        },
        "inputs": {
            "reference": {"file": reference.relative_to(ROOT).as_posix(), "sha256": sha256(reference)},
            "fixedDegradedInput": {
                "file": degraded.relative_to(ROOT).as_posix(),
                "sha256": sha256(degraded),
                "codec": "H.264/AVC",
                "encoder": "libx264",
                "crf": 32,
            },
        },
        "alignment": {
            "width": WIDTH,
            "height": HEIGHT,
            "framesPerSecond": "24/1",
            "alignedFrames": FRAME_COUNT,
            "audio": "none",
            "presentationTimesMatch": True,
            "presentationClockSha256": hashlib.sha256("\n".join(reference_times).encode("ascii")).hexdigest(),
        },
        "measurements": {
            "fixedInput": fixed_measurement,
            "threshold": threshold,
            "fixedInputMeetsThreshold": fixed_measurement["meanSsimY"] >= threshold,
            "probeCount": len(probes),
            "probeGrid": probes,
            "optimizerSearchInvoked": False,
            "candidateSelection": "NONE",
            "objectiveOnlyCalibration": True,
            "perceptualThresholdCalibration": "NOT_ESTABLISHED; no human-labeled quality judgments were used",
        },
        "execution": {
            "optimizerInvoked": False,
            "optimizerCandidatesGenerated": 0,
            "fixedCalibrationProbesGenerated": len(probes),
            "maxProbeEncodes": 8,
            "maxTotalExecutionSeconds": MAX_TOTAL_SECONDS,
            "maxCumulativeEncodedBytes": MAX_CUMULATIVE_ENCODED_BYTES,
            "cumulativeEncodedBytes": cumulative_encoded_bytes,
            "encoderConcurrency": 1,
            "selectedEvaluationSequenceExamined": False,
            "measurementScriptSha256": sha256(Path(__file__).resolve()),
            "ffmpegVersion": subprocess.run(["ffmpeg", "-version"], check=True, capture_output=True, text=True).stdout.splitlines()[0],
        },
        "elapsedSeconds": round(time.monotonic() - started, 3),
        "interpretation": "The held-out grid maps fixed libx264 CRF probes to encoder-independent luma SSIM, PSNR, and byte measurements against a separate lossless reference. The user-frozen 0.95 objective was not changed. This is objective response calibration only, not perceptual calibration, optimizer execution, candidate selection, or evaluation-sequence evidence.",
    }
    result_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["measurements"], indent=2))


if __name__ == "__main__":
    main()
