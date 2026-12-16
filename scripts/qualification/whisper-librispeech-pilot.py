"""Measure pinned Tiny on a bounded private sample of OpenSLR SLR12 test-clean.

The publisher's CC BY 4.0 corpus is read through TLS. This is an English read
speech pilot, not Common Voice, a general quality qualification, or a grant to
process any user recording. Audio and text exist only in a private temporary
directory and memory. Only aggregate measurements and provenance are printed.
"""
import argparse
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import re
import runpy
import stat
import subprocess
import tarfile
import tempfile
import time
import urllib.request
import wave

URL = "https://openslr.trmal.net/resources/12/test-clean.tar.gz"
MODEL_SHA256 = "a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059"
PREFIX_SHA256 = "a3f15328f137c47d3135902a104e894daaaef89c4560eb7177d76a1d382a2094"
ARCHIVE_SHA256 = "39fde525e59672dc6d1551919b1478f724438a95aa55f874b576be21967e6c23"
ARCHIVE_MD5 = "32fa31d27d2e1cad72775fee3f4849a9"
MAX_ARCHIVE = 512 * 1024 * 1024
MAX_SCANNED = 1024 * 1024 * 1024
SPEAKERS = 12
MAX_PREFIX = 16 * 1024 * 1024
MAX_CLIP = 4 * 1024 * 1024
CLIPS = 24
AUDIO = re.compile(r"LibriSpeech/test-clean/(\d+)/(\d+)/(\d+-\d+-\d+)\.flac\Z")
REFERENCE = re.compile(r"LibriSpeech/test-clean/(\d+)/(\d+)/(\d+-\d+)\.trans\.txt\Z")


def digest_file(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def select_clips(stream, directory, count=CLIPS):
    """Select the first bounded audio members and their publisher transcripts.

    Names are parsed, never extracted as paths. The prefix selection is biased
    toward the first chapters and is not a speaker-disjoint holdout.
    """
    selected, references = {}, {}
    with tarfile.open(fileobj=stream, mode="r|gz") as archive:
        for member in archive:
            if not member.isfile():
                continue
            audio = AUDIO.fullmatch(member.name)
            reference = REFERENCE.fullmatch(member.name)
            if audio and len(selected) < count:
                speaker, chapter, clip = audio.groups()
                if not clip.startswith(f"{speaker}-{chapter}-") or clip in selected:
                    raise ValueError("invalid or repeated audio identity")
                if not 0 < member.size <= MAX_CLIP:
                    raise ValueError("audio member exceeds its bound")
                content = archive.extractfile(member).read(MAX_CLIP + 1)
                if len(content) != member.size:
                    raise ValueError("truncated audio member")
                path = directory / f"{len(selected):03}.flac"
                path.write_bytes(content)
                selected[clip] = (path, hashlib.sha256(content).hexdigest(), (speaker, chapter))
            elif reference:
                speaker, chapter, name = reference.groups()
                if name != f"{speaker}-{chapter}":
                    raise ValueError("invalid reference identity")
                if not 0 < member.size <= 1024 * 1024:
                    raise ValueError("reference member exceeds its bound")
                content = archive.extractfile(member).read(1024 * 1024 + 1).decode("utf-8", "strict")
                for line in content.splitlines():
                    clip, separator, text = line.partition(" ")
                    # Archive order is not sorted: a chapter transcript can
                    # precede some of its audio members.
                    if separator and re.fullmatch(rf"{speaker}-{chapter}-\d+", clip):
                        if clip in references or not text.strip() or len(references) >= 4096:
                            raise ValueError("invalid or repeated reference")
                        references[clip] = text.strip()
            if len(selected) == count and selected.keys() <= references.keys():
                break
    if len(selected) != count or not selected.keys() <= references.keys():
        raise ValueError("bounded publisher prefix lacks complete references")
    return [(clip, value[0], value[1], references[clip]) for clip, value in selected.items()]


def select_speaker_balanced_clips(stream, directory, speaker_count=SPEAKERS):
    """Select the first two archive-order clips for each of the first speakers.

    Only generated filenames are written. The stream and reference cache are
    bounded, and incomplete speaker pairs or missing publisher references fail.
    """
    if not 1 <= speaker_count <= SPEAKERS:
        raise ValueError("invalid speaker count")
    speakers, selected, references = {}, {}, {}
    scanned = 0
    with tarfile.open(fileobj=stream, mode="r|gz") as archive:
        for member_index, member in enumerate(archive):
            scanned += member.size
            if member_index >= 200_000 or member.size < 0 or member.size > 64 * 1024 * 1024 or scanned > MAX_SCANNED:
                raise ValueError("archive scan exceeds its bound")
            if not member.isfile():
                continue
            audio, reference = AUDIO.fullmatch(member.name), REFERENCE.fullmatch(member.name)
            if audio:
                speaker, chapter, clip = audio.groups()
                if not clip.startswith(f"{speaker}-{chapter}-"):
                    raise ValueError("invalid audio identity")
                if speaker not in speakers:
                    if len(speakers) == speaker_count:
                        continue
                    speakers[speaker] = 0
                if speakers[speaker] == 2:
                    continue
                if clip in selected or not 0 < member.size <= MAX_CLIP:
                    raise ValueError("invalid or repeated audio member")
                content = archive.extractfile(member).read(MAX_CLIP + 1)
                if len(content) != member.size:
                    raise ValueError("truncated audio member")
                path = directory / f"{len(selected):03}.flac"
                path.write_bytes(content)
                selected[clip] = (path, hashlib.sha256(content).hexdigest())
                speakers[speaker] += 1
            elif reference:
                speaker, chapter, name = reference.groups()
                if name != f"{speaker}-{chapter}":
                    raise ValueError("invalid reference identity")
                if speaker not in speakers:
                    # A chapter transcript can precede its first audio member.
                    if len(speakers) == speaker_count:
                        continue
                    speakers[speaker] = 0
                if not 0 < member.size <= 1024 * 1024:
                    raise ValueError("reference member exceeds its bound")
                content = archive.extractfile(member).read(1024 * 1024 + 1)
                if len(content) != member.size:
                    raise ValueError("truncated reference member")
                for line in content.decode("utf-8", "strict").splitlines():
                    clip, separator, text = line.partition(" ")
                    if separator and re.fullmatch(rf"{speaker}-{chapter}-\d+", clip):
                        if clip in references or not text.strip() or len(references) >= 4096:
                            raise ValueError("invalid or repeated reference")
                        references[clip] = text.strip()
            if len(selected) == 2 * speaker_count and selected.keys() <= references.keys():
                break
    if (len(speakers) != speaker_count or any(count != 2 for count in speakers.values())
            or not selected.keys() <= references.keys()):
        raise ValueError("archive lacks complete speaker-balanced references")
    return [(clip, value[0], value[1], references[clip]) for clip, value in selected.items()]


@contextlib.contextmanager
def pinned_archive(path):
    """Verify the entire local publisher archive before reading any members."""
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode) or not 0 < before.st_size <= MAX_ARCHIVE:
            raise ValueError("archive must be a bounded regular file")
        sha, md5 = hashlib.sha256(), hashlib.md5(usedforsecurity=False)
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
            md5.update(block)
        if sha.hexdigest() != ARCHIVE_SHA256 or md5.hexdigest() != ARCHIVE_MD5:
            raise ValueError("publisher archive digest mismatch")
        stream.seek(0)
        yield stream
        after = os.fstat(stream.fileno())
        if (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise ValueError("publisher archive changed during selection")


def verified_bundle(root):
    """Reuse the installed Tiny verifier and its exact bundled runtime pins."""
    verifier = Path(__file__).resolve().parents[2] / "deploy/local-dev/whisper_tiny.py"
    runpy.run_path(str(verifier))["verified_overlay"](root)
    root = root.resolve(strict=True)
    runtime = root / "runtimes/whisper-tiny-v1"
    return (root / "models/whisper-tiny-multilingual/ggml-tiny.bin", runtime / "whisper-cli",
            runtime / "ld-linux-x86-64.so.2")


def normalize_english(text):
    # LibriSpeech references are uppercase and omit punctuation. Keep apostrophes.
    return " ".join(re.sub(r"[^a-z0-9' ]", " ", text.lower()).split())


def pcm_seconds(path):
    with wave.open(str(path), "rb") as audio:
        if audio.getnchannels() != 1 or audio.getsampwidth() != 2 or audio.getframerate() != 16000:
            raise ValueError("unexpected converted PCM format")
        seconds = audio.getnframes() / audio.getframerate()
        if not 0 < seconds <= 120:
            raise ValueError("converted audio duration exceeds pilot bounds")
        return seconds


def publisher_prefix(local_prefix=None):
    if local_prefix:
        with local_prefix.open("rb") as stream:
            data = stream.read(MAX_PREFIX + 1)
    else:
        request = urllib.request.Request(URL, headers={"Range": f"bytes=0-{MAX_PREFIX - 1}", "User-Agent": "Ghatana-Media-Dev-Pilot/1"})
        with urllib.request.urlopen(request, timeout=45) as response:
            if response.geturl() != URL or response.status not in (200, 206):
                raise ValueError("unexpected publisher endpoint")
            if response.status == 206 and not response.headers.get("Content-Range", "").startswith(f"bytes 0-{MAX_PREFIX - 1}/"):
                raise ValueError("unexpected publisher byte range")
            data = response.read(MAX_PREFIX)
    if len(data) != MAX_PREFIX or hashlib.sha256(data).hexdigest() != PREFIX_SHA256:
        raise ValueError("publisher prefix digest mismatch")
    return data


def evaluate(model, whisper, ffmpeg, scorer, local_prefix=None, local_archive=None, bundle_root=None):
    if local_prefix and local_archive:
        raise ValueError("choose either the prefix or the full archive")
    loader = None
    if bundle_root:
        model, whisper, loader = verified_bundle(bundle_root)
    if local_archive and not loader:
        raise ValueError("archive mode requires the verified Tiny bundle")
    if digest_file(model) != MODEL_SHA256:
        raise ValueError("pinned model digest mismatch")
    with tempfile.TemporaryDirectory(prefix="media-stt-pilot-") as tmp:
        directory = Path(tmp)
        if local_archive:
            with pinned_archive(local_archive) as archive:
                clips = select_speaker_balanced_clips(archive, directory)
            source_evidence = {"archiveSha256": ARCHIVE_SHA256, "archiveMd5": ARCHIVE_MD5,
                               "speakerCount": SPEAKERS, "selectionMode": "FIRST_TWO_PER_SPEAKER_ARCHIVE_ORDER"}
        else:
            prefix = publisher_prefix(local_prefix)
            clips = select_clips(io.BytesIO(prefix), directory)
            source_evidence = {"prefixBytesRead": len(prefix), "prefixSha256": PREFIX_SHA256}
        whisper_command = ([str(loader), "--library-path", str(whisper.parent), str(whisper)]
                           if loader else [str(whisper)])
        whisper_env = ({"PATH": os.defpath, "LANG": "C.UTF-8", "OMP_NUM_THREADS": "4"}
                       if loader else None)
        rows, predictions = [], []
        elapsed = audio_seconds = 0.0
        manifest = []
        for clip, path, audio_sha, reference in clips:
            wav, output = path.with_suffix(".wav"), path.with_suffix("")
            subprocess.run([ffmpeg, "-nostdin", "-v", "error", "-y", "-i", str(path), "-t", "121", "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(wav)],
                           check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            audio_seconds += pcm_seconds(wav)
            start = time.monotonic()
            subprocess.run([*whisper_command, "-m", str(model), "-f", str(wav), "-l", "en", "-t", "4", "-ng", "-np", "-oj", "-of", str(output)],
                           env=whisper_env, check=True, timeout=120, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            elapsed += time.monotonic() - start
            result = json.loads(output.with_suffix(".json").read_text(encoding="utf-8"))
            text = " ".join(segment["text"] for segment in result["transcription"])
            rows.append({"clipId": clip, "transcript": normalize_english(reference)})
            predictions.append({"clipId": clip, "text": normalize_english(text)})
            manifest.append([clip, audio_sha, hashlib.sha256(reference.encode()).hexdigest()])
        # Reuse the existing scorer without writing references or predictions to disk.
        code = ("import {scoreLocale} from " + json.dumps(scorer.as_uri()) + ";"
                "let s=''; for await (const c of process.stdin) s+=c; "
                "const {rows,predictions}=JSON.parse(s); process.stdout.write(JSON.stringify(scoreLocale(rows,predictions))); ")
        result = subprocess.run(["node", "--input-type=module", "-e", code],
                                input=json.dumps({"rows": rows, "predictions": predictions}), text=True,
                                capture_output=True, check=True, timeout=30)
        return {"scope": ("ENGLISH_READ_SPEECH_SPEAKER_BALANCED_PILOT_ONLY" if local_archive
                          else "ENGLISH_READ_SPEECH_PREFIX_PILOT_ONLY"), "source": URL,
                "attribution": "LibriSpeech, Vassil Panayotov et al.; LibriVox recordings; CC BY 4.0, https://www.openslr.org/12/",
                "license": "https://creativecommons.org/licenses/by/4.0/", "modelSha256": MODEL_SHA256,
                "runtimeSha256": digest_file(Path(whisper)), "ffmpegSha256": digest_file(Path(ffmpeg)),
                **({"runtimeLoaderSha256": digest_file(loader)} if loader else {}),
                **source_evidence,
                "normalization": "lowercase, retain ASCII letters/digits/apostrophes, collapse whitespace",
                "selectionSha256": hashlib.sha256(json.dumps(manifest, separators=(",", ":")).encode()).hexdigest(),
                "inferenceSecondsIncludingModelLoads": elapsed, "audioSeconds": audio_seconds,
                "realTimeFactorIncludingModelLoads": elapsed / audio_seconds,
                "scoring": json.loads(result.stdout),
                "limitations": ["training-speaker overlap not established", "not Common Voice", "no Nepali or app-domain evaluation",
                                "no product rights or consent inferred", "not full qualification"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path)
    parser.add_argument("--whisper", type=Path)
    parser.add_argument("--bundle-root", type=Path, help="Verified installed Tiny bundle root")
    parser.add_argument("--ffmpeg", type=Path, required=True)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--prefix", type=Path, help="Optional cached publisher prefix; digest is verified")
    source.add_argument("--archive", type=Path, help="Pinned local full archive; requires --bundle-root")
    args = parser.parse_args()
    if (args.bundle_root and (args.model or args.whisper)) or (not args.bundle_root and not (args.model and args.whisper)):
        parser.error("provide either --bundle-root or both --model and --whisper")
    if args.archive and not args.bundle_root:
        parser.error("--archive requires --bundle-root")
    try:
        print(json.dumps(evaluate(args.model, args.whisper, args.ffmpeg,
                                  Path(__file__).resolve().with_name("asr-scoring.mjs"), args.prefix,
                                  args.archive, args.bundle_root), sort_keys=True))
    except Exception as error:
        # Report only the local code location and exception type, never decoder
        # output, private paths, source audio, or transcripts.
        trace = error.__traceback__
        line = None
        while trace:
            if trace.tb_frame.f_code.co_filename == __file__:
                line = trace.tb_lineno
            trace = trace.tb_next
        raise SystemExit(f"LibriSpeech pilot failed ({type(error).__name__}, line {line}); no clip data emitted") from None
