"""Compare pinned Tiny and Small on disjoint OpenSLR 61 development speech.

This is ASR diagnosis, not J-16 acceptance or a synthesis/listening/visual test.
No holdout inference is available here. The reserved partition is never decoded.
Audio, references and hypotheses stay in private scratch or memory.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
import unicodedata
import zipfile

TINY = 'a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059'
SMALL = '80345e749f165c908a4790f13191894c57bae4681872495cf0f4c302639c8076'
CLI = '317a49f84b54d5bca8a55095bbc017496da557837d39c664178663f32bef1e5f'
INDEX = 'cd3e47467638e14c6173e8eb82058e97f512b231e116e364d9f3967c2f839826'
ARCHIVE = '9f0cd8441370ce6a7fe2693c306a83d699d7d05608170f8a1d42b0556bf3d9bc'
COUNT = 24


def digest(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError('expected a regular non-symlink file')
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def normalize(text):
    # Same NFC, case, punctuation and accent handling as es_roundtrip_evidence.
    text = unicodedata.normalize('NFC', text).lower()
    return ' '.join(re.sub(r'[^\w\s]|_', ' ', text).split())


def distance(a, b):
    previous = list(range(len(b) + 1))
    for i, left in enumerate(a, 1):
        current = [i]
        for j, right in enumerate(b, 1):
            current.append(min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (left != right)))
        previous = current
    return previous[-1]


def partition(value):
    return hashlib.sha256(value.encode('utf8')).digest()[0] & 1


def select(index):
    """Require both speaker and normalized text in the development partition.

    Reserved speakers and texts use the opposite hash bit. Selection is independent
    of model output. At most four utterances per speaker reduce speaker concentration.
    """
    rows, ids = [], set()
    for line in index.splitlines():
        key, sep, text = line.partition('\t')
        if not sep or not re.fullmatch(r'arm_\d{5}_\d{11}', key) or not normalize(text) or len(text) > 4096:
            raise ValueError('invalid source index row')
        if key in ids:
            raise ValueError('duplicate source identity')
        ids.add(key)
        speaker = key.rsplit('_', 1)[0]
        if partition('slr61-speaker\0' + speaker) or partition('slr61-text\0' + normalize(text)):
            continue
        rank = hashlib.sha256(('slr61-dev-v1\0' + key).encode()).digest()
        rows.append((rank, key, speaker, text))
    selected, counts = [], {}
    for _, key, speaker, text in sorted(rows):
        if counts.get(speaker, 0) >= 4:
            continue
        counts[speaker] = counts.get(speaker, 0) + 1
        selected.append((key, text))
        if len(selected) == COUNT:
            return selected
    raise ValueError('insufficient disjoint development material')


def score(reference, prediction):
    ref, hyp = normalize(reference).split(), normalize(prediction).split()
    if not ref:
        raise ValueError('empty reference')
    return distance(ref, hyp), len(ref)


def run(args):
    for path, pin in ((args.archive, ARCHIVE), (args.index, INDEX), (args.tiny, TINY),
                      (args.small, SMALL), (args.cli, CLI), (args.ffmpeg, args.ffmpeg_sha256)):
        if not re.fullmatch(r'[0-9a-f]{64}', pin) or digest(path) != pin:
            raise ValueError('input pin mismatch')
    selected = select(args.index.read_text(encoding='utf8'))
    results = {name: {'wordErrors': 0, 'referenceWords': 0, 'emptyOutputs': 0}
               for name in ('tiny', 'small')}
    with zipfile.ZipFile(args.archive) as archive, tempfile.TemporaryDirectory(prefix='media-spanish-dev-') as tmp:
        root = Path(tmp)
        members = {}
        for info in archive.infolist():
            name = PurePosixPath(info.filename).name
            if name.endswith('.wav'):
                key = name[:-4]
                if key in members:
                    raise ValueError('duplicate archive audio')
                members[key] = info
        for key, reference in selected:
            info = members.get(key)
            if info is None or not 0 < info.file_size <= 16 * 1024 * 1024:
                raise ValueError('missing or oversized selected audio')
            source, wav = root / 'source.wav', root / 'input.wav'
            source.write_bytes(archive.read(info))
            subprocess.run([str(args.ffmpeg), '-nostdin', '-v', 'error', '-y', '-i', str(source),
                            '-ac', '1', '-ar', '16000', '-c:a', 'pcm_s16le', str(wav)],
                           check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            for name, model in (('tiny', args.tiny), ('small', args.small)):
                output = root / name
                subprocess.run([str(args.cli), '-ng', '-m', str(model), '-f', str(wav), '-l', 'es',
                                '-t', '2', '-np', '-oj', '-of', str(output)], check=True, timeout=180,
                               env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8'},
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                result_path = output.with_suffix('.json')
                if result_path.stat().st_size > 2 * 1024 * 1024:
                    raise ValueError('model output exceeds bound')
                data = json.loads(result_path.read_text(encoding='utf8'))
                segments = data.get('transcription')
                if not isinstance(segments, list) or any(not isinstance(s.get('text'), str) for s in segments):
                    raise ValueError('invalid model output')
                prediction = ' '.join(s['text'].strip() for s in segments).strip()
                errors, words = score(reference, prediction)
                results[name]['wordErrors'] += errors
                results[name]['referenceWords'] += words
                results[name]['emptyOutputs'] += int(not normalize(prediction))
                result_path.unlink()
            source.unlink()
            wav.unlink()
    for result in results.values():
        result['wer'] = result['wordErrors'] / result['referenceWords']
    return {'scope': 'SPANISH_ASR_DEVELOPMENT_DIAGNOSTIC_ONLY', 'source': 'OpenSLR 61 es_ar_male',
            'license': 'CC-BY-SA-4.0', 'sourceUrl': 'https://www.openslr.org/61/',
            'attribution': 'Google, Crowdsourcing Latin American Spanish for Low-Resource Text-to-Speech (Guevara-Rukoz et al., 2020)',
            'archiveSha256': ARCHIVE, 'indexSha256': INDEX, 'tinySha256': TINY, 'smallSha256': SMALL,
            'cliSha256': CLI, 'ffmpegSha256': args.ffmpeg_sha256, 'clips': len(selected),
            'selectionSha256': hashlib.sha256('\n'.join(key for key, _ in selected).encode()).hexdigest(),
            'partition': 'SPEAKER_AND_TEXT_HASH_BIT_ZERO; opposite partition reserved, never decoded',
            'normalization': 'NFC lowercase punctuation removed whitespace collapsed accents retained',
            'results': results, 'j16WerCeiling': 0.30,
            'qualification': 'NOT_QUALIFIED; no synthesis, visual synchronization or J16 holdout claim'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('archive', 'index', 'tiny', 'small', 'cli', 'ffmpeg'):
        parser.add_argument('--' + name, type=lambda p: Path(p).absolute(), required=True)
    parser.add_argument('--ffmpeg-sha256', required=True)
    print(json.dumps(run(parser.parse_args()), sort_keys=True))
