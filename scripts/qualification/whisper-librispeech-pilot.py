"""Measure pinned Tiny on a bounded, private prefix of OpenSLR SLR12 test-clean.

The publisher's CC BY 4.0 corpus is read through TLS. This is an English read
speech pilot, not Common Voice, a general quality qualification, or a grant to
process any user recording. Audio and text exist only in a private temporary
directory and memory. Only aggregate measurements and provenance are printed.
"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
import time
import urllib.request

URL = "https://openslr.trmal.net/resources/12/test-clean.tar.gz"
MODEL_SHA256 = "a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059"
PREFIX_SHA256 = "a3f15328f137c47d3135902a104e894daaaef89c4560eb7177d76a1d382a2094"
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


def normalize_english(text):
    # LibriSpeech references are uppercase and omit punctuation. Keep apostrophes.
    return " ".join(re.sub(r"[^a-z0-9' ]", " ", text.lower()).split())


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


def evaluate(model, whisper, ffmpeg, scorer, local_prefix=None):
    if digest_file(model) != MODEL_SHA256:
        raise ValueError("pinned model digest mismatch")
    prefix = publisher_prefix(local_prefix)
    with tempfile.TemporaryDirectory(prefix="media-stt-pilot-") as tmp:
        directory = Path(tmp)
        clips = select_clips(io.BytesIO(prefix), directory)
        rows, predictions = [], []
        elapsed = 0.0
        manifest = []
        for clip, path, audio_sha, reference in clips:
            wav, output = path.with_suffix(".wav"), path.with_suffix("")
            subprocess.run([ffmpeg, "-nostdin", "-v", "error", "-y", "-i", str(path), "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(wav)],
                           check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            start = time.monotonic()
            subprocess.run([whisper, "-m", str(model), "-f", str(wav), "-l", "en", "-t", "4", "-ng", "-np", "-oj", "-of", str(output)],
                           check=True, timeout=120, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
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
        return {"scope": "ENGLISH_READ_SPEECH_PREFIX_PILOT_ONLY", "source": URL,
                "attribution": "LibriSpeech, Vassil Panayotov et al.; LibriVox recordings; CC BY 4.0, https://www.openslr.org/12/",
                "license": "https://creativecommons.org/licenses/by/4.0/", "modelSha256": MODEL_SHA256,
                "runtimeSha256": digest_file(Path(whisper)),
                "prefixBytesRead": len(prefix), "prefixSha256": PREFIX_SHA256,
                "normalization": "lowercase, retain ASCII letters/digits/apostrophes, collapse whitespace",
                "selectionSha256": hashlib.sha256(json.dumps(manifest, separators=(",", ":")).encode()).hexdigest(),
                "inferenceSecondsIncludingModelLoads": elapsed, "scoring": json.loads(result.stdout),
                "limitations": ["not speaker-disjoint", "not Common Voice", "no Nepali or app-domain evaluation",
                                "no product rights or consent inferred", "not full qualification"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--whisper", type=Path, required=True)
    parser.add_argument("--ffmpeg", type=Path, required=True)
    parser.add_argument("--prefix", type=Path, help="Optional cached publisher prefix; digest is verified")
    args = parser.parse_args()
    try:
        print(json.dumps(evaluate(args.model, args.whisper, args.ffmpeg,
                                  Path(__file__).resolve().with_name("asr-scoring.mjs"), args.prefix), sort_keys=True))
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
