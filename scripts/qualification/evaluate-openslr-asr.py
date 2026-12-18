"""Bounded, local-only OpenSLR diagnostic for pinned Whisper exports.

SLR12 test-clean is CC BY 4.0. SLR54 is CC BY-SA 4.0 and is a *training*
corpus, so the speaker-unique sample is not a publisher-held-out evaluation.
No claim of model-training disjointness or qualification is made. Source:
https://www.openslr.org/12/ and https://www.openslr.org/54/ (Kjartansson et al., 2018).
Audio, transcripts and predictions remain transient. Only aggregate results are emitted.
"""
import argparse
import array
import hashlib
import json
import math
import os
from pathlib import Path, PurePosixPath
import platform
import random
import re
import resource
import statistics
import subprocess
import tarfile
import tempfile
import time
import traceback
import wave
import zipfile

ROOT = Path(__file__).resolve().parents[2]
MODEL_SHA256 = 'a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059'
MODEL_PINS = {'tiny': MODEL_SHA256,
              'small': '80345e749f165c908a4790f13191894c57bae4681872495cf0f4c302639c8076',
              # WEIGHTS in the installed whisper-large-v3-turbo manifest, revision
              # 5359861c739e955e79d9a303bcbc70fb988958b1. Diagnostic use grants no language admission.
              'large-v3-turbo': '1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69',
              # ggerganov/whisper.cpp ggml-large-v3.bin, MIT. The content digest pins the artifact.
              'large-v3': '64d182b440b98d5203c4f9bd541544d84c605196c4f7b845dfa11fb23594d1e2'}
PINS = {
    'en': {'name': 'test-clean.tar.gz', 'md5': '32fa31d27d2e1cad72775fee3f4849a9',
           'sha256': '39fde525e59672dc6d1551919b1478f724438a95aa55f874b576be21967e6c23', 'bytes': 346663984,
           'source': 'https://www.openslr.org/12/', 'license': 'CC-BY-4.0'},
    'ne': {'name': 'asr_nepali_0.zip', 'md5': '965785fb110788e9b36c16f6b4ced324',
           'sha256': '6c783a5a731c7a9c2cac678823a2ee7866db1acbad7f9a199bce3bf7a64e22b6', 'bytes': 589002210,
           'source': 'https://www.openslr.org/54/', 'license': 'CC-BY-SA-4.0'},
    'neIndex': {'name': 'utt_spk_text.tsv', 'md5': 'da36a9c70a3e7e5d89603c416ed92199',
                'sha256': '2e4379f4799a280ef71150bce91dc629cc87e89ae344db1ec1575b00c76740fa',
                'bytes': 10883770, 'source': 'https://www.openslr.org/54/', 'license': 'CC-BY-SA-4.0'},
}
CLIPS = 100
MAX_AUDIO = 16 * 1024 * 1024
MAX_SECONDS = 60
WHISPER_BATCH_SIZE = 4
DECODER_SECONDS_PER_ITEM = 90


class DiagnosticError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise DiagnosticError(message)


def digest(path, algorithm='sha256'):
    require(path.is_file() and not path.is_symlink(), 'input must be a regular non-symlink file')
    h = hashlib.new(algorithm)
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def verify_source(path, pin):
    require(path.name == pin['name'] and path.stat().st_size == pin['bytes']
            and digest(path, 'md5') == pin['md5'] and digest(path) == pin['sha256'], 'source checksum mismatch')
    return pin['sha256']


def select(candidates, source, profile='historical-diagnostic'):
    # Select before inference, with at most three utterances per source speaker.
    # This does not establish disjointness from model training.
    require(profile in ('historical-diagnostic', 'development-disjoint-v1'), 'unknown selection profile')
    candidates = list(candidates)
    excluded_speakers = set()
    if profile == 'development-disjoint-v1':
        # Exclude every speaker in the previously measured diagnostic, not just
        # its clip IDs. This does not establish disjointness from model training.
        excluded_speakers = {row[1] for row in select(candidates, source)}
    rank_source = source if profile == 'historical-diagnostic' else source + '\0development-disjoint-v1'
    ranked = sorted(candidates, key=lambda row: hashlib.sha256(
        (rank_source + '\0' + row[0]).encode()).digest())
    selected, speakers, ids = [], {}, set()
    for row in ranked:
        clip, speaker, transcript, _ = row
        require(clip not in ids, 'duplicate source clip')
        ids.add(clip)
        if speaker in excluded_speakers or speakers.get(speaker, 0) >= 3 or not transcript.strip() or len(transcript) > 4096:
            continue
        speakers[speaker] = speakers.get(speaker, 0) + 1
        selected.append(row)
        if len(selected) == CLIPS:
            break
    require(len(selected) == CLIPS and len(speakers) >= 34, 'not enough source speakers')
    return selected


def english(path, profile='historical-diagnostic'):
    transcripts, audio = {}, {}
    with tarfile.open(path, 'r|gz') as archive:
        for member in archive:
            name = PurePosixPath(member.name).name
            if not member.isfile():
                continue
            if name.endswith('.trans.txt'):
                require(member.size <= MAX_AUDIO, 'oversized transcript')
                for line in archive.extractfile(member).read().decode('utf8').splitlines():
                    key, _, text = line.partition(' ')
                    require(key not in transcripts, 'duplicate transcript')
                    transcripts[key] = text
            elif re.fullmatch(r'\d+-\d+-\d+\.flac', name):
                require(member.size <= MAX_AUDIO, 'oversized audio')
                key = name[:-5]
                require(key not in audio, 'duplicate audio')
                audio[key] = member.name
    rows = [(key, key.split('-')[0], transcripts[key], name)
            for key, name in audio.items() if key in transcripts]
    return select(rows, 'openslr12-test-clean', profile)


def nepali(path, index, profile='historical-diagnostic'):
    transcripts = {}
    with index.open(encoding='utf8') as stream:
        for line in stream:
            parts = line.rstrip('\r\n').split('\t')
            require(len(parts) == 3 and parts[0] not in transcripts, 'invalid transcript index')
            transcripts[parts[0]] = (parts[1], parts[2])
    with zipfile.ZipFile(path) as archive:
        rows = []
        for member in archive.infolist():
            name = PurePosixPath(member.filename).name
            if not name.endswith('.flac'):
                continue
            key = name[:-5]
            if key in transcripts:
                require(member.file_size <= MAX_AUDIO, 'oversized audio')
                speaker, text = transcripts[key]
                rows.append((key, speaker, text, member.filename))
    return select(rows, 'openslr54-shard-0', profile)


def run_command(command, **kwargs):
    subprocess.run(command, check=True, timeout=90, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, **kwargs)


def decode_prediction(data):
    require(len(data) <= 2 * 1024 * 1024, 'model output exceeds size bound')
    try:
        result = json.loads(data.decode('utf8', errors='strict'))
        segments = result['transcription']
        require(isinstance(segments, list) and all(isinstance(s.get('text'), str) for s in segments),
                'invalid model output structure')
        return ' '.join(segment['text'].strip() for segment in segments).strip(), False
    except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError, AttributeError, DiagnosticError):
        # Invalid output is a model failure, scored as a full deletion rather than
        # silently repaired or omitted from the denominator.
        return '', True


def speaker_bootstrap(rows, iterations=1000):
    """Percentile interval over speaker clusters, deterministic for a frozen sample."""
    require(rows and iterations == 1000, 'invalid bootstrap input')
    groups = {}
    for speaker, errors, words in rows:
        require(words > 0 and errors >= 0, 'invalid bootstrap counts')
        previous = groups.get(speaker, (0, 0))
        groups[speaker] = (previous[0] + errors, previous[1] + words)
    require(len(groups) >= 2, 'bootstrap requires multiple speakers')
    values = list(groups.values())
    rng = random.Random(20261216)
    rates = []
    for _ in range(iterations):
        sample = rng.choices(values, k=len(values))
        rates.append(sum(row[0] for row in sample) / sum(row[1] for row in sample))
    rates.sort()
    return {'method': 'SPEAKER_CLUSTER_PERCENTILE_1000_SEED_20261216',
            'lower': rates[24], 'upper': rates[974]}


def prepare_wav(data, args, work, suffix):
    require(0 < len(data) <= MAX_AUDIO, 'invalid audio size')
    flac, wav = work / f'input-{suffix}.flac', work / f'input-{suffix}.wav'
    flac.write_bytes(data)
    run_command([args.ffmpeg, '-nostdin', '-v', 'error', '-y', '-i', str(flac),
                 '-ac', '1', '-ar', '16000', '-c:a', 'pcm_s16le', str(wav)])
    with wave.open(str(wav), 'rb') as pcm:
        require(pcm.getnchannels() == 1 and pcm.getsampwidth() == 2
                and pcm.getframerate() == 16000, 'unexpected PCM format')
        seconds = pcm.getnframes() / 16000
        require(0 < seconds <= MAX_SECONDS, 'selected clip outside duration bound')
        samples = array.array('h', pcm.readframes(pcm.getnframes()))
        require(any(samples), 'silent source clip')
    return wav, seconds


def whisper_batch(data, language, args, work):
    """Run the pinned CLI once for up to four independent WAVs. Fail the batch on process failure."""
    require(0 < len(data) <= WHISPER_BATCH_SIZE, 'invalid decoder batch size')
    try:
        inputs, outputs, durations = [], [], []
        for index, audio in enumerate(data):
            wav, seconds = prepare_wav(audio, args, work, f'whisper-{index}')
            inputs.append(wav)
            outputs.append(work / f'result-whisper-{index}.json')
            durations.append(seconds)
        command = [str(args.whisper_cli), '-ng', '-m', str(args.model), '-l', language,
                   '-t', str(getattr(args, 'threads', 2)), '-np', '-oj']
        # whisper.cpp pairs repeated -f and -of values by index.
        for wav, output in zip(inputs, outputs):
            command.extend(['-f', str(wav), '-of', str(output.with_suffix(''))])
        started = time.monotonic()
        timeout = failed = False
        try:
            subprocess.run(command, check=True, timeout=DECODER_SECONDS_PER_ITEM * len(data),
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8',
                                'LD_LIBRARY_PATH': str(args.whisper_cli.parent)})
        except subprocess.TimeoutExpired:
            timeout = True
        except subprocess.CalledProcessError:
            failed = True
        elapsed = time.monotonic() - started
        results = []
        for output, seconds in zip(outputs, durations):
            if timeout or failed or not output.is_file() or output.stat().st_size > 2 * 1024 * 1024:
                text, invalid = '', True
            else:
                text, invalid = decode_prediction(output.read_bytes())
            results.append((text, invalid, timeout, failed, elapsed / len(data), seconds))
        return results
    finally:
        # The evaluator owns this private temporary directory. Never remove source files.
        for path in work.iterdir():
            path.unlink()


def infer(source, selected, language, args, work):
    # Stream the selected FLACs from the verified source, never extract archive paths.
    wanted = {row[3]: row for row in selected}
    audio = {}
    def retain(name, data):
        require(len(data) <= MAX_AUDIO and sum(map(len, audio.values())) + len(data) <= 64 * 1024 * 1024,
                'selected audio exceeds memory bound')
        audio[name] = data
    if language == 'en':
        with tarfile.open(source, 'r|gz') as archive:
            for member in archive:
                if member.name in wanted:
                    require(member.isfile() and member.size <= MAX_AUDIO, 'invalid audio member')
                    retain(member.name, archive.extractfile(member).read(MAX_AUDIO + 1))
    else:
        with zipfile.ZipFile(source) as archive:
            for name in wanted:
                with archive.open(name) as stream:
                    retain(name, stream.read(MAX_AUDIO + 1))
    require(set(audio) == set(wanted), 'selected audio missing')
    clips, predictions, speakers, latency, durations = [], [], [], [], []
    invalid_outputs = 0
    decoder_timeouts = 0
    decoder_failures = 0
    batching = getattr(args, 'model_candidate', None) in ('large-v3-turbo', 'large-v3')
    batch_results = []
    for index, (key, speaker, reference, name) in enumerate(selected, 1):
        if batching:
            offset = (index - 1) % WHISPER_BATCH_SIZE
            if offset == 0:
                batch = selected[index - 1:index - 1 + WHISPER_BATCH_SIZE]
                batch_results = whisper_batch([audio.pop(row[3]) for row in batch], language, args, work)
            text, invalid, timeout, failed, elapsed, seconds = batch_results[offset]
            decoder_timeouts += int(timeout)
            decoder_failures += int(failed)
            latency.append(elapsed)
        else:
            wav, seconds = prepare_wav(audio.pop(name), args, work, 'single')
            output = work / 'result'
            started = time.monotonic()
            failed = False
            try:
                run_command([str(args.whisper_cli), '-ng', '-m', str(args.model), '-f', str(wav), '-l', language,
                             '-t', str(getattr(args, 'threads', 2)), '-np', '-oj', '-of', str(output)],
                            env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8',
                                 'LD_LIBRARY_PATH': str(args.whisper_cli.parent)})
            except subprocess.TimeoutExpired:
                decoder_timeouts += 1
                failed = True
            except subprocess.CalledProcessError:
                decoder_failures += 1
                failed = True
            latency.append(time.monotonic() - started)
            result_file = output.with_suffix('.json')
            if failed or not result_file.is_file() or result_file.stat().st_size > 2 * 1024 * 1024:
                text, invalid = '', True
            else:
                text, invalid = decode_prediction(result_file.read_bytes())
        durations.append(seconds)
        invalid_outputs += int(invalid)
        clips.append({'clipId': key, 'transcript': reference})
        speakers.append(speaker)
        predictions.append({'clipId': key, 'text': text})
        for file in work.iterdir():
            file.unlink()
        if index % 25 == 0:
            print(f'{language}: {index}/{len(selected)} clips processed', file=__import__('sys').stderr, flush=True)
    # Reuse the same bounded WER/CER implementation as the existing ASR evaluator.
    scorer = """import {readFileSync} from 'node:fs';
const {scoreLocale}=await import(process.argv[1]);
const {clips,predictions,perClip}=JSON.parse(readFileSync(0,'utf8'));
let result;
if(perClip) {
 const scores=clips.map((clip,i)=>scoreLocale([clip],[predictions[i]]));
 const sum=(key)=>scores.reduce((total,score)=>total+score[key],0);
 const wordErrors=sum('wordErrors'), referenceWords=sum('referenceWords');
 const charErrors=sum('charErrors'), referenceCodepoints=sum('referenceCodepoints');
 result={clipCount:scores.length,wordErrors,referenceWords,wer:wordErrors/referenceWords,
   charErrors,referenceCodepoints,cer:charErrors/referenceCodepoints,
   perClip:scores.map(r=>[r.wordErrors,r.referenceWords])};
} else result=scoreLocale(clips,predictions);
process.stdout.write(JSON.stringify(result));"""
    development = getattr(args, 'selection_profile', 'historical-diagnostic') == 'development-disjoint-v1'
    process = subprocess.run(['node', '--input-type=module', '-e', scorer,
                              (ROOT / 'scripts/qualification/asr-scoring.mjs').as_uri()],
                             input=json.dumps({'clips': clips, 'predictions': predictions, 'perClip': development}), text=True,
                             capture_output=True, timeout=30, check=True)
    ordered = sorted(latency)
    score = json.loads(process.stdout)
    if development:
        counts = score.pop('perClip')
        score['werConfidence95'] = speaker_bootstrap([(speaker, *count) for speaker, count in zip(speakers, counts)])
    return {**score, 'audioSeconds': round(sum(durations), 3),
            'invalidModelOutputs': invalid_outputs, 'decoderTimeouts': decoder_timeouts,
            'decoderProcessFailures': decoder_failures,
            'processLatencyP50Seconds': round(statistics.median(ordered), 3),
            'processLatencyP95Seconds': round(ordered[math.ceil(.95 * len(ordered)) - 1], 3),
            'processRealTimeFactor': round(sum(latency) / sum(durations), 4),
            'selectionSha256': hashlib.sha256(('\n'.join(row[0] for row in selected)).encode()).hexdigest(),
            'pcm': 'MONO_16K_S16_NON_SILENT', 'decoderEot': 'NOT_OBSERVED_BY_CLI',
            **({'decoderBatchSize': WHISPER_BATCH_SIZE, 'processLatencyBasis': 'BATCH_ELAPSED_DIVIDED_BY_ITEMS'}
               if batching else {})}


def resolve_sources(args):
    """Verify and select only the requested locales before any inference.

    A single-locale diagnostic must not require the other locale's archive or
    transcript index. The default two-locale run still verifies both.
    """
    locales = ('en', 'ne') if args.locale == 'both' else (args.locale,)
    require(all(locale in ('en', 'ne') for locale in locales), 'unsupported locale')
    paths = {}
    if 'en' in locales:
        require(args.english is not None, 'English archive is required for en')
        paths['en'] = args.english
    if 'ne' in locales:
        require(args.nepali is not None and args.index is not None,
                'Nepali archive and transcript index are required for ne')
        paths['ne'] = args.nepali
        paths['neIndex'] = args.index
    hashes = {key: verify_source(path, PINS[key]) for key, path in paths.items()}
    selections = {}
    if 'en' in locales:
        selections['en'] = english(paths['en'], args.selection_profile) if hasattr(args, 'selection_profile') else english(paths['en'])
    if 'ne' in locales:
        selections['ne'] = (nepali(paths['ne'], paths['neIndex'], args.selection_profile)
                            if hasattr(args, 'selection_profile') else nepali(paths['ne'], paths['neIndex']))
    return hashes, selections


def development_profile():
    profile = json.loads((ROOT / 'config/qualification/openslr-asr-development.v1.json').read_text())
    selection = profile['selection']
    require(profile['scope'] == 'DEVELOPMENT_DIAGNOSTIC_ONLY'
            and selection['profile'] == 'development-disjoint-v1'
            and selection['clipsPerLocale'] == CLIPS and selection['maxClipsPerSpeaker'] == 3
            and selection['excludeHistoricalDiagnosticSpeakers'] is True
            and selection['independentQualifiedHoldout'] is False
            and not any(profile['claims'].values()), 'invalid development profile')
    return profile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('english', 'nepali', 'index'):
        parser.add_argument('--' + name, type=Path)
    for name in ('model', 'whisper-cli'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--whisper-cli-sha256', required=True)
    parser.add_argument('--ffmpeg', type=Path, default=Path('/usr/bin/ffmpeg'))
    parser.add_argument('--ffmpeg-sha256', required=True)
    parser.add_argument('--locale', choices=('en', 'ne', 'both'), default='both')
    parser.add_argument('--model-candidate', choices=tuple(MODEL_PINS), default='tiny')
    parser.add_argument('--threads', type=int, choices=range(1, 9), default=2)
    parser.add_argument('--selection-profile', choices=('historical-diagnostic', 'development-disjoint-v1'),
                        default='historical-diagnostic')
    args = parser.parse_args()
    profile = development_profile() if args.selection_profile == 'development-disjoint-v1' else None
    if args.locale in ('en', 'both') and args.english is None:
        parser.error('--english is required for the selected locale')
    if args.locale in ('ne', 'both') and (args.nepali is None or args.index is None):
        parser.error('--nepali and --index are required for the selected locale')
    require(digest(args.model) == MODEL_PINS[args.model_candidate], 'model export pin mismatch')
    require(digest(args.whisper_cli) == args.whisper_cli_sha256
            and os.access(args.whisper_cli, os.X_OK), 'whisper executable pin mismatch')
    require(digest(args.ffmpeg) == args.ffmpeg_sha256 and os.access(args.ffmpeg, os.X_OK),
            'ffmpeg executable pin mismatch')
    hashes, selections = resolve_sources(args)
    results = {}
    with tempfile.TemporaryDirectory(prefix='media-asr-openslr-run-') as directory:
        for locale, source in [('en', args.english), ('ne', args.nepali)]:
            if args.locale not in (locale, 'both'):
                continue
            results[locale] = infer(source, selections[locale], locale, args, Path(directory))
    print(json.dumps({'scope': 'DIAGNOSTIC_ONLY_NOT_QUALIFIED', 'samplePolicy': '100_HASH_RANKED_MAX_3_PER_SPEAKER',
                      'sourceTrainingOverlap': 'UNKNOWN',
                      **({'nepaliSplit': 'PUBLISHER_TRAINING_SHARD_0'} if 'ne' in selections else {}),
                      'sources': {k: {**PINS[k], 'sha256': value} for k, value in hashes.items()},
                      'selectionProfile': args.selection_profile, 'modelCandidate': args.model_candidate,
                      'threads': args.threads,
                      **({'developmentProfile': profile['profileId'], 'provisionalGates': profile['provisionalGates']}
                         if profile else {}),
                      'modelExportSha256': MODEL_PINS[args.model_candidate], 'whisperCliSha256': args.whisper_cli_sha256,
                      'ffmpegSha256': args.ffmpeg_sha256,
                      'attribution': (['LibriSpeech: Panayotov, Chen, Povey and Khudanpur (2015)']
                                      if 'en' in selections else []) +
                                     (['SLR54: Kjartansson, Sarin, Pipatsrisawat, Jansche and Ha (2018)']
                                      if 'ne' in selections else []),
                      'host': {'os': platform.system(), 'architecture': platform.machine()},
                      'maxChildRssKiB': resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
                      'results': results}, ensure_ascii=True, sort_keys=True))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError, KeyError, tarfile.TarError, zipfile.BadZipFile) as failure:
        # Report only a code location and static validation messages, never input values or paths.
        frame = traceback.extract_tb(failure.__traceback__)[-1]
        detail = f': {failure}' if isinstance(failure, DiagnosticError) else ''
        raise SystemExit(f'OpenSLR diagnostic failed ({type(failure).__name__} at {frame.name}:{frame.lineno}{detail}); '
                         'input content was not printed.') from None
