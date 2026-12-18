"""Run the frozen 100-clip BuzzASR Nepali development diagnostic locally."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
from pathlib import PurePosixPath
import resource
import statistics
import subprocess
import sys
import tempfile
import time
import traceback
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('buzzasr_pilot', Path(__file__).with_name('evaluate-buzzasr-nepali-pilot.py'))
PILOT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PILOT)
ASR = PILOT.ASR
PROFILE = ROOT / 'config/qualification/openslr-buzzasr-nepali-development.v1.json'
RESERVED_PROFILE = ROOT / 'config/qualification/openslr-buzzasr-nepali-reserved-development.v1.json'


def reserved_selection(archive, index):
    """Select a new speaker-disjoint development sample without running inference."""
    transcripts = {}
    with index.open(encoding='utf8') as stream:
        for line in stream:
            parts = line.rstrip('\r\n').split('\t')
            ASR.require(len(parts) == 3 and parts[0] not in transcripts, 'invalid transcript index')
            transcripts[parts[0]] = (parts[1], parts[2])
    with zipfile.ZipFile(archive) as source:
        candidates = []
        for member in source.infolist():
            name = PurePosixPath(member.filename).name
            if not name.endswith('.flac') or name[:-5] not in transcripts:
                continue
            ASR.require(member.file_size <= ASR.MAX_AUDIO, 'oversized audio')
            speaker, text = transcripts[name[:-5]]
            candidates.append((name[:-5], speaker, text, member.filename))
    source_id = 'openslr54-shard-0'
    historical = ASR.select(candidates, source_id)
    development = ASR.select(candidates, source_id, 'development-disjoint-v1')
    excluded = {row[1] for row in historical + development}
    ranked = sorted(candidates, key=lambda row: hashlib.sha256(
        (source_id + '\0development-reserved-v2\0' + row[0]).encode()).digest())
    selected, speakers, seen = [], {}, set()
    for row in ranked:
        clip, speaker, transcript, _ = row
        ASR.require(clip not in seen, 'duplicate source clip')
        seen.add(clip)
        if speaker in excluded or speakers.get(speaker, 0) >= 3 or not transcript.strip() or len(transcript) > 4096:
            continue
        speakers[speaker] = speakers.get(speaker, 0) + 1
        selected.append(row)
        if len(selected) == ASR.CLIPS:
            break
    ASR.require(len(selected) == ASR.CLIPS and len(speakers) >= 34, 'not enough reserved speakers')
    ASR.require(not ({row[0] for row in selected} & {row[0] for row in historical + development})
                and not (set(speakers) & excluded), 'reserved selection overlaps previous samples')
    return selected, historical, development


def validate_profile(profile):
    ASR.require(profile['scope'] == 'DEVELOPMENT_DIAGNOSTIC_ONLY'
                and profile['sourceProfile'] == 'development-disjoint-v1'
                and profile['clips'] == ASR.CLIPS and profile['batchSize'] == 4
                and profile['batchTimeoutSeconds'] == 360 and profile['provisionalWerMax'] == .55
                and profile['selectionTuning'] is False and profile['sourceTrainingOverlap'] == 'UNKNOWN'
                and profile['untouchedHoldoutUsed'] is False and profile['productionEligible'] is False,
                'invalid development profile')
    for path, pin in ((PILOT.PROFILE, profile['pilotProfileSha256']),
                      (ROOT / 'config/qualification/openslr-buzzasr-nepali-pilot-result.v1.json', profile['pilotResultSha256']),
                      (ROOT / 'config/qualification/openslr-asr-turbo-nepali-development.v1.json', profile['baselineResultSha256'])):
        ASR.require(ASR.digest(path) == pin, 'development prerequisite pin mismatch')
    pilot = json.loads(PILOT.PROFILE.read_text())
    baseline = json.loads((ROOT / 'config/qualification/openslr-asr-turbo-nepali-development.v1.json').read_text())
    ASR.require(profile['selectionSha256'] == pilot['sourceSelectionSha256']
                == baseline['results']['ne']['selectionSha256'], 'baseline selection mismatch')
    return pilot


def validate_reserved_profile(profile):
    ASR.require(profile['scope'] == 'RESERVED_DEVELOPMENT_DIAGNOSTIC_ONLY'
                and profile['sourceProfile'] == 'development-reserved-v2'
                and profile['clips'] == ASR.CLIPS and profile['speakers'] == 80 and profile['batchSize'] == 4
                and profile['batchTimeoutSeconds'] == 360 and profile['provisionalWerMax'] == .55
                and profile['selectionTuning'] is False and profile['sourceTrainingOverlap'] == 'UNKNOWN'
                and profile['untouchedHoldoutUsed'] is False and profile['productionEligible'] is False,
                'invalid reserved development profile')
    for path, pin in ((PROFILE, profile['developmentProfileSha256']),
                      (ROOT / 'config/qualification/openslr-buzzasr-nepali-development-result.v1.json',
                       profile['developmentResultSha256'])):
        ASR.require(ASR.digest(path) == pin, 'reserved prerequisite pin mismatch')
    development_profile = json.loads(PROFILE.read_text())
    pilot = validate_profile(development_profile)
    ASR.require(profile['excludedDevelopmentSelectionSha256'] == development_profile['selectionSha256'],
                'excluded development selection mismatch')
    return pilot


def decode_batch(model, runtime, wavs, work, timeout):
    env = {'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8', 'HF_HUB_OFFLINE': '1', 'TRANSFORMERS_OFFLINE': '1',
           'HF_HUB_DISABLE_TELEMETRY': '1', 'HF_HOME': str(work / 'hf-cache'), 'PYTHONDONTWRITEBYTECODE': '1',
           'OMP_NUM_THREADS': '8', 'MKL_NUM_THREADS': '8'}
    try:
        result = subprocess.run([sys.executable, str(Path(PILOT.__file__).resolve()), '--worker', str(model),
                                 json.dumps(runtime), *map(str, wavs)], env=env, capture_output=True,
                                timeout=timeout, check=True)
        ASR.require(len(result.stdout) <= 2 * 1024 * 1024, 'oversized decoder output')
        predictions = json.loads(result.stdout)
        ASR.require(isinstance(predictions, list) and len(predictions) == len(wavs)
                    and all(isinstance(value, str) for value in predictions), 'invalid decoder output')
        return predictions, 0, 0
    except subprocess.TimeoutExpired:
        return [''] * len(wavs), len(wavs), 0
    except (subprocess.CalledProcessError, ValueError):
        return [''] * len(wavs), 0, len(wavs)


def run(args):
    profile_path = RESERVED_PROFILE if args.reserved else PROFILE
    profile = json.loads(profile_path.read_text())
    pilot = validate_reserved_profile(profile) if args.reserved else validate_profile(profile)
    ASR.require(set(p.name for p in args.model.iterdir()) == set(pilot['files']), 'unexpected model files')
    for name, pin in pilot['files'].items():
        ASR.require(ASR.digest(args.model / name) == pin, 'model file pin mismatch')
    ASR.require(ASR.digest(args.ffmpeg) == pilot['ffmpegSha256'] and os.access(args.ffmpeg, os.X_OK),
                'ffmpeg pin mismatch')
    archive, index = args.source_dir / 'asr_nepali_0.zip', args.source_dir / 'utt_spk_text.tsv'
    sources = {'ne': ASR.verify_source(archive, ASR.PINS['ne']), 'neIndex': ASR.verify_source(index, ASR.PINS['neIndex'])}
    if args.reserved:
        selected, historical, development = reserved_selection(archive, index)
        ASR.require(PILOT.selection_digest(historical) == profile['excludedHistoricalSelectionSha256']
                    and PILOT.selection_digest(development) == profile['excludedDevelopmentSelectionSha256']
                    and len({row[1] for row in selected}) == profile['speakers'],
                    'excluded selection mismatch')
        PILOT.select_pilot(pilot, development)
    else:
        selected = ASR.nepali(archive, index, profile['sourceProfile'])
        PILOT.select_pilot(pilot, selected)  # Verify the original frozen development selection.
    ASR.require(PILOT.selection_digest(selected) == profile['selectionSha256'], 'selection mismatch')
    runtime = pilot['runtime']
    ASR.require(runtime['threads'] == 8 and runtime['device'] == 'cpu' and runtime['dtype'] == 'float32'
                and runtime['numBeams'] == 1 and runtime['maxNewTokens'] == 256
                and runtime['timeoutSeconds'] == profile['batchTimeoutSeconds'],
                'invalid runtime profile')
    settings = argparse.Namespace(ffmpeg=args.ffmpeg)
    predictions, elapsed, durations = [], [], []
    timeouts = failures = 0
    with zipfile.ZipFile(archive) as source, tempfile.TemporaryDirectory(prefix='media-buzzasr-dev-') as directory:
        root = Path(directory)
        for start in range(0, len(selected), profile['batchSize']):
            batch = selected[start:start + profile['batchSize']]
            with tempfile.TemporaryDirectory(prefix='batch-', dir=root) as batch_dir:
                work = Path(batch_dir)
                wavs = []
                for i, row in enumerate(batch):
                    with source.open(row[3]) as stream:
                        data = stream.read(ASR.MAX_AUDIO + 1)
                    wav, duration = ASR.prepare_wav(data, settings, work, str(i))
                    wavs.append(wav)
                    durations.append(duration)
                started = time.monotonic()
                output, timeout_count, failure_count = decode_batch(
                    args.model, runtime, wavs, work, profile['batchTimeoutSeconds'])
                elapsed.extend([(time.monotonic() - started) / len(batch)] * len(batch))
                predictions.extend(output)
                timeouts += timeout_count
                failures += failure_count
            if len(predictions) % 20 == 0:
                print(f'ne: {len(predictions)}/{len(selected)} clips processed', file=sys.stderr, flush=True)
    result = PILOT.score(selected, predictions)
    ordered = sorted(elapsed)
    result.update({'audioSeconds': round(sum(durations), 3), 'decoderTimeouts': timeouts,
                   'decoderProcessFailures': failures, 'invalidModelOutputs': timeouts + failures,
                   'decoderEot': 'OBSERVED_FOR_SUCCESSFUL_BATCHES' if timeouts + failures < len(selected) else 'NOT_OBSERVED',
                   'decoderBatchSize': profile['batchSize'], 'processLatencyBasis': 'BATCH_ELAPSED_DIVIDED_BY_ITEMS',
                   'processLatencyP50Seconds': round(statistics.median(ordered), 3),
                   'processLatencyP95Seconds': round(ordered[94], 3),
                   'processRealTimeFactor': round(sum(elapsed) / sum(durations), 4),
                   'selectionSha256': PILOT.selection_digest(selected),
                   'provisionalWerGateMet': result['wer'] <= profile['provisionalWerMax']})
    report = {'scope': profile['scope'], 'profileId': profile['profileId'], 'profileSha256': ASR.digest(profile_path),
                      'pilotProfileSha256': profile['pilotProfileSha256'], 'pilotResultSha256': profile['pilotResultSha256'],
                      'baselineResultSha256': profile['baselineResultSha256'], 'sourceRevision': pilot['revision'],
                      'modelSha256': pilot['files']['model.safetensors'], 'sourceTrainingOverlap': 'UNKNOWN',
                      'sources': sources, 'threads': runtime['threads'], 'provisionalWerMax': profile['provisionalWerMax'],
                      'untouchedHoldoutUsed': False, 'productionEligible': False,
                      'maxChildRssKiB': resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
                      'results': {'ne': result}}
    if args.reserved:
        report.update({key: profile[key] for key in ('sourceProfile', 'developmentProfileSha256',
                      'developmentResultSha256', 'excludedHistoricalSelectionSha256',
                      'excludedDevelopmentSelectionSha256')})
    print(json.dumps(report, sort_keys=True))


if __name__ == '__main__':
    try:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument('--reserved', action='store_true', help='run the separately frozen reserved development sample')
        for name in ('source-dir', 'model', 'ffmpeg'):
            parser.add_argument('--' + name, type=Path, required=True)
        run(parser.parse_args())
    except (ValueError, OSError, subprocess.SubprocessError, KeyError, ImportError) as failure:
        frame = traceback.extract_tb(failure.__traceback__)[-1]
        raise SystemExit(f'Development diagnostic failed ({type(failure).__name__} at {frame.name}:{frame.lineno}); '
                         'input content withheld.') from None
