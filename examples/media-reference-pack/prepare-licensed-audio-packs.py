#!/usr/bin/env python3
"""Prepare J07/J17 input files from the checked-in Kenney CC0 source assets."""

from __future__ import annotations

import array
import hashlib
import json
import math
import os
import struct
import subprocess
import sys
import tempfile
import wave
from pathlib import Path


ROOT = Path(__file__).resolve().parent
J07 = ROOT / "j07-licensed-kenney-v1"
J17 = ROOT / "j17-licensed-kenney-v1"
FFMPEG = os.environ.get("MEDIA_FFMPEG", "ffmpeg")
SAMPLE_RATE_J07 = 24_000
SAMPLE_RATE_J17 = 48_000
J07_FRAMES = SAMPLE_RATE_J07 * 8
J17_FRAMES = SAMPLE_RATE_J17 * 4
SEED = 20_261_207
NOISE_SNR_DB = 18.0
HUM_50_HZ_AMPLITUDE = 1320.0
HUM_100_HZ_AMPLITUDE = 528.0
CLIP_FRACTION = 0.60
SPLITMIX_MASK = (1 << 64) - 1

UPSTREAM = {
    "music-jingles": {
        "publisher": "Kenney (Kenney Vleugels)",
        "url": "https://kenney.nl/assets/music-jingles",
    },
    "impact-sounds": {
        "publisher": "Kenney (Kenney Vleugels)",
        "url": "https://kenney.nl/assets/impact-sounds",
    },
    "digital-audio": {
        "publisher": "Kenney (Kenney Vleugels)",
        "url": "https://kenney.nl/assets/digital-audio",
    },
}

# Pin the checked-in upstream audio files and license declarations directly. A
# missing publisher archive is not represented as a verified archive digest;
# the DEV rights catalog is bound to these exact source and prepared-file hashes.
EXPECTED_SOURCE_SHA256 = {
    "music-jingles-preview.ogg": "e3cf15383007de5c5f5dd68027ea87ee4c8c0a7e382a2252ead55c1f21608c60",
    "impactMetal_heavy_000.ogg": "e07045693e4a2b3d165c424e3dab4c781d9ff8880a386880ac89a51315d7f831",
    "lowDown.ogg": "e0215fcfd8b9d7877f74d5c46b239a13d7db0d25998da97b80404931ef9eef5d",
    "twoTone1.ogg": "8732f14d6398407a8f1df77b986c2099cfd88f6583e1272cb60497cb2fe8da1d",
    "spaceTrash1.ogg": "8f702781627c95cf9f91724dab3bcdb46bb87cc0ccf2a350748798dba6bc82aa",
}
EXPECTED_LICENSE_SHA256 = {
    "kenney-music-jingles-LICENSE.txt": "373b1c880ee6c7a83c1ccf209f251cf45fc9ea9b1f0330844fa7be64a401adc4",
    "kenney-impact-sounds-LICENSE.txt": "b49aa9c56b04528b95913de13e506a0f7c5e807b9925db9bfef86af1f91120db",
    "kenney-digital-audio-LICENSE.txt": "654d24e000d1c3b2a1d2264151f49e273e8a26d24e26e9bffc2aeb48cea93815",
}


class SplitMix64:
    def __init__(self, seed: int) -> None:
        self.state = seed & SPLITMIX_MASK

    def uniform_minus_one_to_one(self) -> float:
        self.state = (self.state + 0x9E3779B97F4A7C15) & SPLITMIX_MASK
        value = self.state
        value = ((value ^ (value >> 30)) * 0xBF58476D1CE4E5B9) & SPLITMIX_MASK
        value = ((value ^ (value >> 27)) * 0x94D049BB133111EB) & SPLITMIX_MASK
        value ^= value >> 31
        return 2.0 * ((value >> 11) / float(1 << 53)) - 1.0


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def ffmpeg_version() -> str:
    return subprocess.check_output([FFMPEG, "-version"], text=True).splitlines()[0]


def require_pinned_file(path: Path, expected_by_name: dict[str, str], label: str) -> None:
    expected = expected_by_name.get(path.name)
    if expected is None or sha256(path) != expected:
        raise ValueError(f"{label} SHA-256 differs from the reviewed checked-in bytes: {path}")


def decode_ogg(source: Path, destination: Path, rate: int, channels: int, duration: float | None = None) -> None:
    args = [FFMPEG, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", str(source),
            "-map", "0:a:0", "-map_metadata", "-1", "-vn"]
    if duration is not None:
        args += ["-af", f"atrim=start=0:duration={duration},asetpts=PTS-STARTPTS", "-t", str(duration)]
    args += ["-ac", str(channels), "-ar", str(rate), "-c:a", "pcm_s16le", "-fflags", "+bitexact",
             "-flags:a", "+bitexact", "-f", "wav", str(destination)]
    subprocess.run(args, check=True)


def read_mono_wav(path: Path, rate: int, frames: int) -> list[int]:
    with wave.open(str(path), "rb") as source:
        if (source.getcomptype() != "NONE" or source.getnchannels() != 1 or source.getsampwidth() != 2
                or source.getframerate() != rate or source.getnframes() != frames):
            raise ValueError(f"unexpected mono PCM16 WAV shape: {path}")
        raw = source.readframes(frames)
    return list(struct.unpack(f"<{frames}h", raw))


def read_stereo_wav(path: Path, rate: int) -> list[tuple[int, int]]:
    with wave.open(str(path), "rb") as source:
        if (source.getcomptype() != "NONE" or source.getnchannels() != 2 or source.getsampwidth() != 2
                or source.getframerate() != rate):
            raise ValueError(f"unexpected stereo PCM16 WAV shape: {path}")
        frames = source.getnframes()
        raw = source.readframes(frames)
    values = struct.unpack(f"<{frames * 2}h", raw)
    return list(zip(values[0::2], values[1::2], strict=True))


def write_mono_wav(path: Path, samples: list[int], rate: int) -> None:
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(struct.pack(f"<{len(samples)}h", *samples))


def write_stereo_wav(path: Path, samples: list[tuple[int, int]], rate: int) -> None:
    interleaved = array.array("h", (value for frame in samples for value in frame))
    if sys.byteorder != "little":
        interleaved.byteswap()
    with wave.open(str(path), "wb") as output:
        output.setnchannels(2)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(interleaved.tobytes())


def degrade(clean: list[int]) -> list[int]:
    power = sum(float(sample) * sample for sample in clean) / len(clean)
    sigma = math.sqrt(power / (10.0 ** (NOISE_SNR_DB / 10.0)))
    random = SplitMix64(SEED)
    unbounded: list[float] = []
    for index, sample in enumerate(clean):
        time_seconds = index / SAMPLE_RATE_J07
        noise = sum(random.uniform_minus_one_to_one() for _ in range(12)) / 2.0
        hum = (HUM_50_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 50.0 * time_seconds)
               + HUM_100_HZ_AMPLITUDE * math.sin(2.0 * math.pi * 100.0 * time_seconds))
        unbounded.append(sample + sigma * noise + hum)
    ceiling = CLIP_FRACTION * max(abs(value) for value in unbounded)
    return [max(-32768, min(32767, round(max(-ceiling, min(ceiling, value))))) for value in unbounded]


def snr_db(samples: list[int], reference: list[int]) -> float:
    signal_power = sum(float(value) * value for value in reference)
    error_power = sum(float(value - ref) * (value - ref) for value, ref in zip(samples, reference, strict=True))
    if signal_power <= 0 or error_power <= 0:
        raise ValueError("reference and degradation error must have positive energy")
    return 10.0 * math.log10(signal_power / error_power)


def clipping_plateau(samples: list[int]) -> int:
    peak = max(abs(value) for value in samples)
    threshold = max(1024, peak // 4)
    count = 0
    index = 0
    while index < len(samples):
        end = index + 1
        while end < len(samples) and samples[end] == samples[index]:
            end += 1
        if end - index >= 3 and abs(samples[index]) >= threshold:
            count += end - index
        index = end
    return count


def j07_file_record(path: Path, role: str) -> dict[str, object]:
    return {"path": path.name, "role": role, "bytes": path.stat().st_size, "sha256": sha256(path),
            "container": "RIFF/WAVE PCM", "codec": "PCM signed 16-bit little-endian",
            "sampleRateHz": SAMPLE_RATE_J07, "channels": 1, "frames": J07_FRAMES, "durationSeconds": 8}


def prepare_j07() -> None:
    source = J07 / "sources" / "music-jingles-preview.ogg"
    license_path = J07 / "sources" / "kenney-music-jingles-LICENSE.txt"
    clean_path = J07 / "clean-reference.wav"
    degraded_path = J07 / "degraded-source.wav"
    require_pinned_file(source, EXPECTED_SOURCE_SHA256, "J07 licensed source")
    require_pinned_file(license_path, EXPECTED_LICENSE_SHA256, "J07 license evidence")
    decode_ogg(source, clean_path, SAMPLE_RATE_J07, 1, 8.0)
    clean = read_mono_wav(clean_path, SAMPLE_RATE_J07, J07_FRAMES)
    degraded = degrade(clean)
    write_mono_wav(degraded_path, degraded, SAMPLE_RATE_J07)
    decoded_degraded = read_mono_wav(degraded_path, SAMPLE_RATE_J07, J07_FRAMES)
    if decoded_degraded != degraded:
        raise ValueError("J07 degraded WAV round-trip changed PCM samples")
    upstream = dict(UPSTREAM["music-jingles"])
    upstream.update({"assetName": "Preview.ogg", "upstreamFileSha256": sha256(source),
                     "selectedSourceRangeSeconds": {"start": 0, "end": 8}})
    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.j07-licensed-kenney.v1",
        "purpose": "J07 development restoration input from a publisher-declared CC0 source",
        "rightsStatus": "LICENSE_BASIS_VERIFIED; exact Media PROCESSING registration is per uploaded artifact version",
        "rightsRegistration": "not represented by this local manifest",
        "canonicalArtifactIds": False,
        "license": {"id": "CC0-1.0", "version": "1.0", "licenseTextPath": "sources/kenney-music-jingles-LICENSE.txt",
                    "licenseTextSha256": sha256(license_path), "attributionRequired": False},
        "upstream": upstream,
        "files": [j07_file_record(clean_path, "clean reference decoded from the exact licensed source range"),
                  j07_file_record(degraded_path, "deterministic degraded derivative of clean-reference.wav")],
        "recipe": {"decoder": ffmpeg_version(), "cleanConversion": "FFmpeg decode of source interval [0,8) seconds; mono PCM16 at 24000 Hz; metadata removed; exact 192000 frames",
                   "degradation": "SplitMix64-seeded noise, 50/100 Hz hum, then hard clipping at 60% of the unbounded peak",
                   "seed": SEED, "targetNoiseSnrDbBeforeHumAndClipping": NOISE_SNR_DB,
                   "hum50HzAmplitudePcm": HUM_50_HZ_AMPLITUDE, "hum100HzAmplitudePcm": HUM_100_HZ_AMPLITUDE,
                   "clipFraction": CLIP_FRACTION},
        "measuredInput": {"degradedSnrAgainstCleanDb": snr_db(decoded_degraded, clean),
                          "cleanClippedPlateauSamples": clipping_plateau(clean),
                          "degradedClippedPlateauSamples": clipping_plateau(decoded_degraded)},
        "provenance": {"publisher": "Kenney (Kenney Vleugels)", "sourceUrl": upstream["url"],
                       "sourceAsset": upstream["assetName"], "sourceFileSha256": upstream["upstreamFileSha256"],
                       "transformationsDisclosed": True,
                       "attribution": "Kenney CC0; attribution is optional and no endorsement is implied"},
    }
    (J07 / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


def crossfade_loop(source: list[tuple[int, int]], frames: int, overlap: int) -> list[tuple[int, int]]:
    if not source:
        raise ValueError("cannot loop empty source audio")
    output: list[tuple[int, int]] = []
    while len(output) < frames:
        if not output:
            output.extend(source[:frames])
            continue
        amount = min(overlap, len(output), len(source))
        if amount == 0:
            output.extend(source[:frames - len(output)])
            continue
        base = len(output) - amount
        for index in range(amount):
            incoming_weight = (index + 1) / (amount + 1)
            left = round(output[base + index][0] * (1.0 - incoming_weight) + source[index][0] * incoming_weight)
            right = round(output[base + index][1] * (1.0 - incoming_weight) + source[index][1] * incoming_weight)
            output[base + index] = (left, right)
        output.extend(source[amount:frames - len(output) + amount])
    return output[:frames]


def place_repeated(source: list[tuple[int, int]], starts: list[int], frames: int) -> list[tuple[int, int]]:
    output = [(0, 0)] * frames
    for start in starts:
        for offset, frame in enumerate(source):
            target = start + offset
            if target >= frames:
                break
            output[target] = (max(-32768, min(32767, output[target][0] + frame[0])),
                              max(-32768, min(32767, output[target][1] + frame[1])))
    return output


def j17_source(root: Path, name: str) -> Path:
    source = root / "sources" / name
    if not source.is_file():
        raise FileNotFoundError(source)
    return source


def prepare_j17() -> None:
    sources = {
        "kick": ("impact-sounds", "impactMetal_heavy_000.ogg", "Kenney Impact Sounds / Audio/impactMetal_heavy_000.ogg"),
        "bass": ("digital-audio", "lowDown.ogg", "Kenney Digital Audio / Audio/lowDown.ogg"),
        "pad": ("digital-audio", "twoTone1.ogg", "Kenney Digital Audio / Audio/twoTone1.ogg"),
        "texture": ("digital-audio", "spaceTrash1.ogg", "Kenney Digital Audio / Audio/spaceTrash1.ogg"),
    }
    gains_linear = {"kick": 1.0, "bass": 0.85, "pad": 0.8, "texture": 0.75}
    gains_db = {stem: 20.0 * math.log10(gain) for stem, gain in gains_linear.items()}
    schedule = {"kick": [0, 24_000, 48_000, 72_000, 96_000, 120_000, 144_000, 168_000],
                "bass": [0, 48_000, 96_000, 144_000], "pad": [0], "texture": [0, 96_000]}
    license_digital = J17 / "sources" / "kenney-digital-audio-LICENSE.txt"
    license_impact = J17 / "sources" / "kenney-impact-sounds-LICENSE.txt"
    require_pinned_file(license_digital, EXPECTED_LICENSE_SHA256, "J17 Digital Audio license evidence")
    require_pinned_file(license_impact, EXPECTED_LICENSE_SHA256, "J17 Impact Sounds license evidence")
    stem_records = []
    for stem, (pack, filename, source_description) in sources.items():
        raw_source = j17_source(J17, filename)
        require_pinned_file(raw_source, EXPECTED_SOURCE_SHA256, "J17 licensed source")
        with tempfile.TemporaryDirectory(prefix="ghatana-j17-") as temporary:
            decoded_path = Path(temporary) / "decoded.wav"
            decode_ogg(raw_source, decoded_path, SAMPLE_RATE_J17, 2)
            decoded = read_stereo_wav(decoded_path, SAMPLE_RATE_J17)
        if stem == "pad":
            samples = crossfade_loop(decoded, J17_FRAMES, 2_400)
        else:
            samples = place_repeated(decoded, schedule[stem], J17_FRAMES)
        output = J17 / f"{stem}.wav"
        write_stereo_wav(output, samples, SAMPLE_RATE_J17)
        with wave.open(str(output), "rb") as checked:
            if (checked.getnchannels() != 2 or checked.getsampwidth() != 2
                    or checked.getframerate() != SAMPLE_RATE_J17 or checked.getnframes() != J17_FRAMES):
                raise ValueError(f"unexpected J17 stem output shape: {output}")
        source_record = {"pack": pack, "asset": filename, "sourceDescription": source_description,
                         "fileSha256": sha256(raw_source), "sourceUrl": UPSTREAM[pack]["url"]}
        stem_records.append({"path": output.name, "role": stem, "bytes": output.stat().st_size,
                             "sha256": sha256(output), "container": "RIFF/WAVE PCM",
                             "codec": "PCM signed 16-bit little-endian", "sampleRateHz": SAMPLE_RATE_J17,
                             "channels": 2, "frames": J17_FRAMES, "durationSeconds": 4,
                             "gainLinear": gains_linear[stem], "gainDb": gains_db[stem],
                             "pan": 0.0, "startFrame": 0,
                             "source": source_record,
                             "arrangement": ("repeat the source every 0.5 seconds" if stem == "kick" else
                                             "repeat the source every 1 second" if stem == "bass" else
                                             "loop continuously with a 50 ms linear crossfade" if stem == "pad" else
                                             "repeat the source at 0 and 2 seconds" if stem == "texture" else "")})
    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.j17-licensed-kenney.v1",
        "purpose": "J17 development mastering stems from publisher-declared CC0 sources",
        "rightsStatus": "LICENSE_BASIS_VERIFIED; exact Media PROCESSING registration is per uploaded artifact version",
        "rightsRegistration": "not represented by this local manifest",
        "canonicalArtifactIds": False,
        "format": {"sampleRateHz": SAMPLE_RATE_J17, "channels": 2, "frames": J17_FRAMES,
                   "durationSeconds": 4, "codec": "PCM signed 16-bit little-endian"},
        "masteringProfile": {"integratedLoudnessLufs": -16.0, "loudnessToleranceLu": 0.25,
                              "truePeakCeilingDbtp": -1.0, "outputs": ["WAV", "FLAC", "mastering-report"]},
        "licenses": [
            {"pack": "impact-sounds", "id": "CC0-1.0", "version": "1.0",
             "url": UPSTREAM["impact-sounds"]["url"],
             "licenseTextPath": "sources/kenney-impact-sounds-LICENSE.txt",
             "licenseTextSha256": sha256(license_impact),
             "attributionRequired": False},
            {"pack": "digital-audio", "id": "CC0-1.0", "version": "1.0",
             "url": UPSTREAM["digital-audio"]["url"],
             "licenseTextPath": "sources/kenney-digital-audio-LICENSE.txt",
             "licenseTextSha256": sha256(license_digital),
             "attributionRequired": False},
        ],
        "commonTimeline": {"startFrame": 0, "frameCount": J17_FRAMES,
                           "gainsLinear": gains_linear, "gainsDb": gains_db,
                           "pan": {name: 0.0 for name in gains_linear}},
        "decoder": ffmpeg_version(),
        "stems": stem_records,
        "provenance": {"publisher": "Kenney (Kenney Vleugels)", "transformationsDisclosed": True,
                       "attribution": "Kenney CC0; attribution is optional and no endorsement is implied"},
    }
    (J17 / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


def main() -> None:
    prepare_j07()
    prepare_j17()


if __name__ == "__main__":
    main()
