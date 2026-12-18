"""One-attempt, preregistered Spanish ASR diagnostic. No J-16 or production claim.

The anonymized FileID prefix is the grouping proxy used in the development
protocol. It is not independently verified speaker identity. Only the
bit-one/bit-one partition is selected; no bit-zero audio is decoded.

Run freeze first, inspect the selection, then run once with the same inputs.
The attempt marker survives interruption. Audio and predictions stay in
private temporary storage, and the result contains aggregate counts only.
"""
import argparse
import array
import hashlib
import importlib.util
import json
import os
from pathlib import Path, PurePosixPath
import subprocess
import tempfile
import time
import wave
import zipfile

ROOT = Path(__file__).resolve().parents[2]
CONFIG = ROOT / 'config/qualification/whisper-small-spanish-validation.v1.json'
DEV_EVIDENCE = ROOT / 'config/qualification/whisper-small-spanish-development.v1.json'
STATE = CONFIG.parent
PREFIX = 'whisper-small-spanish-validation'
MAX_AUDIO = 16 * 1024 * 1024

spec = importlib.util.spec_from_file_location(
    'spanish_dev_protocol', Path(__file__).with_name('compare-whisper-spanish-dev.py'))
DEV = importlib.util.module_from_spec(spec)
spec.loader.exec_module(DEV)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def canonical(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + '\n').encode()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def config():
    c = json.loads(CONFIG.read_text())
    require(c['archiveSha256'] == DEV.ARCHIVE and c['indexSha256'] == DEV.INDEX
            and c['modelSha256'] == DEV.SMALL and c['cliSha256'] == DEV.CLI
            and c['developmentEvidenceSha256'] == DEV.digest(DEV_EVIDENCE),
            'configuration differs from the pinned development selection')
    require(c['selection']['partition'] == 'SPEAKER_AND_NORMALIZED_TEXT_HASH_BIT_ONE'
            and c['selection']['clips'] == 24 and c['selection']['maxClipsPerSpeaker'] == 4
            and c['werMax'] == 0.30, 'unexpected validation protocol')
    return c


def select(index, c):
    """Use the opposite hash bit for both FileID prefix and normalized text."""
    rows, seen = [], set()
    for line in index.splitlines():
        key, sep, text = line.partition('\t')
        require(sep and DEV.re.fullmatch(r'arm_\d{5}_\d{11}', key)
                and DEV.normalize(text) and len(text) <= 4096 and key not in seen,
                'invalid or duplicate source index row')
        seen.add(key)
        group = key.rsplit('_', 1)[0]
        if DEV.partition('slr61-speaker\0' + group) != 1 or \
                DEV.partition('slr61-text\0' + DEV.normalize(text)) != 1:
            continue
        rank = hashlib.sha256((c['selection']['rankPrefix'] + '\0' + key).encode()).digest()
        rows.append((rank, key, group, text))
    selected, counts = [], {}
    for _, key, group, text in sorted(rows):
        if counts.get(group, 0) >= c['selection']['maxClipsPerSpeaker']:
            continue
        counts[group] = counts.get(group, 0) + 1
        selected.append((key, group, text))
        if len(selected) == c['selection']['clips']:
            return selected
    raise ValueError('insufficient validation material')


def validate_inputs(args, c):
    for name, pin in (('archive', 'archiveSha256'), ('index', 'indexSha256'),
                      ('model', 'modelSha256'), ('cli', 'cliSha256'), ('ffmpeg', 'ffmpegSha256')):
        require(DEV.digest(getattr(args, name)) == c[pin], name + ' checksum mismatch')


def members(archive):
    result = {}
    for item in archive.infolist():
        name = PurePosixPath(item.filename).name
        if not name.endswith('.wav'):
            continue
        key = name[:-4]
        require(key not in result, 'duplicate archive audio')
        result[key] = item
    return result


def selection_record(selected, c):
    keys = [key for key, _, _ in selected]
    return {'profileId': c['profileId'], 'scope': c['scope'],
            'configSha256': DEV.digest(CONFIG), 'runnerSha256': DEV.digest(Path(__file__)),
            'developmentProtocolSha256': DEV.digest(Path(DEV.__file__)),
            'selectionSha256': sha('\n'.join(keys).encode()), 'clipIds': keys,
            'grouping': 'ANONYMIZED_FILE_ID_PREFIX; speaker identity unverified',
            'partition': c['selection']['partition'], 'modelSha256': c['modelSha256'],
            'archiveSha256': c['archiveSha256'], 'indexSha256': c['indexSha256']}


def create_once(path, data):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'wb') as stream:
        stream.write(canonical(data))
        stream.flush()
        os.fsync(stream.fileno())


def prepare(args):
    c = config()
    validate_inputs(args, c)
    selected = select(args.index.read_text(encoding='utf8'), c)
    with zipfile.ZipFile(args.archive) as archive:
        entries = members(archive)
        for key, _, _ in selected:
            info = entries.get(key)
            require(info is not None and 0 < info.file_size <= MAX_AUDIO, 'missing or oversized selected audio')
    return c, selected, selection_record(selected, c)


def infer(args, c, selected):
    errors = words = empty = failures = 0
    limits = c['limits']
    deadline = time.monotonic() + limits['totalSeconds']
    with zipfile.ZipFile(args.archive) as archive, tempfile.TemporaryDirectory(prefix='media-spanish-validation-') as tmp:
        entries, work = members(archive), Path(tmp)
        source, wav, output = work / 'source.wav', work / 'input.wav', work / 'result'
        for key, _, reference in selected:
            remaining = deadline - time.monotonic()
            require(remaining > 0, 'validation time budget exhausted')
            with archive.open(entries[key]) as stream:
                audio = stream.read(MAX_AUDIO + 1)
            require(0 < len(audio) <= MAX_AUDIO, 'invalid selected audio size')
            source.write_bytes(audio)
            subprocess.run([str(args.ffmpeg), '-nostdin', '-v', 'error', '-y', '-i', str(source),
                            '-ac', '1', '-ar', '16000', '-c:a', 'pcm_s16le', str(wav)],
                           check=True, timeout=min(30, remaining), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            with wave.open(str(wav), 'rb') as pcm:
                require(pcm.getnchannels() == 1 and pcm.getsampwidth() == 2 and pcm.getframerate() == 16000
                        and 0 < pcm.getnframes() <= limits['clipSeconds'] * 16000, 'invalid PCM source')
                require(any(array.array('h', pcm.readframes(pcm.getnframes()))), 'silent source')
            result = output.with_suffix('.json')
            result.unlink(missing_ok=True)
            prediction = ''
            remaining = deadline - time.monotonic()
            require(remaining > 0, 'validation time budget exhausted')
            try:
                subprocess.run([str(args.cli), '-ng', '-m', str(args.model), '-f', str(wav), '-l', 'es',
                                '-t', str(limits['threads']), '-np', '-oj', '-of', str(output)],
                               check=True, timeout=min(limits['decoderTimeoutSeconds'], remaining),
                               env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8'},
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if result.is_file() and result.stat().st_size <= 2 * 1024 * 1024:
                    # The development scorer's normalization is shared; invalid output counts as deletion.
                    data = json.loads(result.read_text(encoding='utf8'))
                    segments = data['transcription']
                    require(isinstance(segments, list) and all(isinstance(s.get('text'), str) for s in segments),
                            'invalid decoder output')
                    prediction = ' '.join(s['text'].strip() for s in segments).strip()
                else:
                    failures += 1
            except (subprocess.TimeoutExpired, subprocess.CalledProcessError, ValueError, KeyError, TypeError, AttributeError):
                failures += 1
            error_count, word_count = DEV.score(reference, prediction)
            errors += error_count
            words += word_count
            empty += int(not DEV.normalize(prediction))
            for path in (source, wav, result):
                path.unlink(missing_ok=True)
    require(words > 0, 'empty reference denominator')
    return {'clips': len(selected), 'wordErrors': errors, 'referenceWords': words,
            'wer': errors / words, 'emptyOutputs': empty, 'decoderFailures': failures}


def execute(args):
    c, selected, record = prepare(args)
    frozen = STATE / (PREFIX + '-selection.v1.json')
    attempt = STATE / (PREFIX + '-attempt.v1.json')
    result = STATE / (PREFIX + '-result.v1.json')
    if args.action == 'freeze':
        create_once(frozen, record)
        return {'selectionSha256': record['selectionSha256'], 'clips': len(selected), 'status': 'FROZEN'}
    require(frozen.is_file() and not frozen.is_symlink()
            and json.loads(frozen.read_text()) == record, 'selection or protocol changed after freeze')
    require(not result.exists() and not result.is_symlink(), 'result already exists')
    create_once(attempt, {'profileId': c['profileId'], 'selectionSha256': record['selectionSha256'],
                          'configSha256': record['configSha256'], 'status': 'ATTEMPT_RESERVED'})
    counts = infer(args, c, selected)
    report = {'profileId': c['profileId'], 'scope': c['scope'], 'source': c['source'],
              'sourceUrl': c['sourceUrl'], 'license': c['license'], 'attribution': c['attribution'],
              'selectionSha256': record['selectionSha256'], 'configSha256': record['configSha256'],
              'modelSha256': c['modelSha256'], 'cliSha256': c['cliSha256'], 'ffmpegSha256': c['ffmpegSha256'],
              'archiveSha256': c['archiveSha256'], 'indexSha256': c['indexSha256'],
              'werMax': c['werMax'], 'withinWerCeiling': counts['wer'] <= c['werMax'],
              'claims': c['claims'], 'results': counts}
    create_once(result, report)
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('freeze', 'run'))
    for name in ('archive', 'index', 'model', 'cli', 'ffmpeg'):
        parser.add_argument('--' + name, type=lambda p: Path(p).absolute(), required=True)
    print(json.dumps(execute(parser.parse_args()), sort_keys=True))
