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
EVALUATION_PROFILE = ROOT / 'config/qualification/openslr-buzzasr-nepali-reserved-evaluation.v1.json'
EVALUATION_RESULT = EVALUATION_PROFILE.with_name('openslr-buzzasr-nepali-reserved-evaluation-result.v1.json')


def evaluation_selection(archive, index):
    """Freeze a new local evaluation sample without reusing any earlier speakers."""
    reserved, historical, development = reserved_selection(archive, index)
    excluded = {row[1] for row in reserved + historical + development}
    transcripts = {}
    with index.open(encoding='utf8') as stream:
        for line in stream:
            parts = line.rstrip('\r\n').split('\t')
            ASR.require(len(parts) == 3 and parts[0] not in transcripts, 'invalid transcript index')
            transcripts[parts[0]] = (parts[1], parts[2])
    candidates = []
    with zipfile.ZipFile(archive) as source:
        for member in source.infolist():
            name = PurePosixPath(member.filename).name
            if not name.endswith('.flac') or name[:-5] not in transcripts:
                continue
            ASR.require(member.file_size <= ASR.MAX_AUDIO, 'oversized audio')
            speaker, text = transcripts[name[:-5]]
            candidates.append((name[:-5], speaker, text, member.filename))
    ranked = sorted(candidates, key=lambda row: hashlib.sha256(
        ('openslr54-shard-0\0evaluation-disjoint-v3\0' + row[0]).encode()).digest())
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
    ASR.require(len(selected) == ASR.CLIPS and len(speakers) >= 34, 'not enough disjoint evaluation speakers')
    ASR.require(not (set(speakers) & excluded), 'evaluation speaker overlap')
    return selected, reserved, historical, development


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


def validate_evaluation_profile(profile):
    ASR.require(profile['scope'] == 'RESERVED_EVALUATION_ONLY_NOT_QUALIFIED'
                and profile['sourceProfile'] == 'evaluation-disjoint-v3'
                and profile['clips'] == ASR.CLIPS and profile['batchSize'] == 4
                and profile['batchTimeoutSeconds'] == 360 and profile['provisionalWerMax'] == .55
                and profile['selectionTuning'] is False and profile['sourceTrainingOverlap'] == 'UNKNOWN'
                and profile['productionEligible'] is False, 'invalid evaluation profile')
    for path, pin in ((RESERVED_PROFILE, profile['reservedProfileSha256']),
                      (ROOT / 'config/qualification/openslr-buzzasr-nepali-reserved-development-result.v1.json',
                       profile['reservedResultSha256'])):
        ASR.require(ASR.digest(path) == pin, 'evaluation prerequisite pin mismatch')
    reserved = json.loads(RESERVED_PROFILE.read_text())
    pilot = validate_reserved_profile(reserved)
    ASR.require(all(profile[key] == reserved[key] for key in
                    ('pilotProfileSha256', 'pilotResultSha256', 'baselineResultSha256'))
                and profile['runtime'] == {**pilot['runtime'], 'torch': '2.14.0+cpu'}
                and len(profile['torchWheelSha256']) == 64
                and all(c in '0123456789abcdef' for c in profile['torchWheelSha256']),
                'evaluation runtime or provenance mismatch')
    result = json.loads((ROOT / 'config/qualification/openslr-buzzasr-nepali-reserved-development-result.v1.json').read_text())
    ASR.require(result['modelSha256'] == pilot['files']['model.safetensors']
                and result['results']['ne']['provisionalWerGateMet'] is True
                and profile['excludedReservedSelectionSha256'] == reserved['selectionSha256']
                and profile['excludedHistoricalSelectionSha256'] == reserved['excludedHistoricalSelectionSha256']
                and profile['excludedDevelopmentSelectionSha256'] == reserved['excludedDevelopmentSelectionSha256'],
                'evaluation candidate or prior selection mismatch')
    return pilot


def check_recorded_evaluation():
    """Check the frozen aggregate against the selected inputs without reading audio or running inference."""
    profile_bytes = EVALUATION_PROFILE.read_bytes()
    profile = json.loads(profile_bytes)
    pilot = validate_evaluation_profile(profile)
    report = json.loads(EVALUATION_RESULT.read_text())
    # Reproduce the evaluator's sorted JSON encoding so formatting changes are harmless.
    # The original digest also covers the bootstrap interval, which the aggregate
    # alone cannot reconstruct without the per-speaker predictions.
    encoded = (json.dumps(report, sort_keys=True) + '\n').encode()
    ASR.require(hashlib.sha256(encoded).hexdigest() == 'd1a2f4cb725ef49e19e2596ee09b3a4fdbd8a317386fa4fe3fdf6b6461b77018',
                'recorded evaluation changed')
    keys = ('profileId', 'scope', 'sourceProfile', 'runtime', 'torchWheelSha256', 'provisionalWerMax',
            'pilotProfileSha256', 'pilotResultSha256', 'baselineResultSha256', 'reservedProfileSha256',
            'reservedResultSha256', 'excludedReservedSelectionSha256', 'excludedHistoricalSelectionSha256',
            'excludedDevelopmentSelectionSha256', 'sourceTrainingOverlap')
    ASR.require(all(report[key] == profile[key] for key in keys)
                and report['profileSha256'] == hashlib.sha256(profile_bytes).hexdigest()
                and report['threads'] == profile['runtime']['threads']
                and report['sourceRevision'] == pilot['revision']
                and report['modelSha256'] == pilot['files']['model.safetensors']
                and report['sources'] == {key: ASR.PINS[key]['sha256'] for key in ('ne', 'neIndex')}
                and report['localDisjointEvaluationUsed'] is True and report['untouchedHoldoutUsed'] is False
                and report['productionEligible'] is False, 'recorded evaluation binding mismatch')
    result = report['results']['ne']
    ASR.require(result['selectionSha256'] == profile['selectionSha256']
                and result['clipCount'] == profile['clips'] and result['decoderBatchSize'] == profile['batchSize']
                and result['decoderTimeouts'] == result['decoderProcessFailures'] == result['invalidModelOutputs'] == 0
                and result['decoderEot'] == 'OBSERVED_FOR_SUCCESSFUL_BATCHES'
                and result['referenceWords'] > 0 and result['referenceCodepoints'] > 0
                and result['wer'] == result['wordErrors'] / result['referenceWords']
                and result['cer'] == result['charErrors'] / result['referenceCodepoints']
                and result['provisionalWerGateMet'] is (result['wer'] <= profile['provisionalWerMax']),
                'recorded evaluation metrics mismatch')
    return {'scope': report['scope'], 'inferenceExecuted': False, 'productionEligible': False,
            'sourceTrainingOverlap': report['sourceTrainingOverlap'], 'provisionalWerMax': profile['provisionalWerMax'],
            **{key: result[key] for key in ('clipCount', 'wer', 'cer', 'werConfidence95', 'provisionalWerGateMet')}}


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
    profile_path = EVALUATION_PROFILE if args.evaluation else RESERVED_PROFILE if args.reserved else PROFILE
    profile = json.loads(profile_path.read_text())
    pilot = (validate_evaluation_profile(profile) if args.evaluation else
             validate_reserved_profile(profile) if args.reserved else validate_profile(profile))
    ASR.require(set(p.name for p in args.model.iterdir()) == set(pilot['files']), 'unexpected model files')
    for name, pin in pilot['files'].items():
        ASR.require(ASR.digest(args.model / name) == pin, 'model file pin mismatch')
    ASR.require(ASR.digest(args.ffmpeg) == pilot['ffmpegSha256'] and os.access(args.ffmpeg, os.X_OK),
                'ffmpeg pin mismatch')
    archive, index = args.source_dir / 'asr_nepali_0.zip', args.source_dir / 'utt_spk_text.tsv'
    sources = {'ne': ASR.verify_source(archive, ASR.PINS['ne']), 'neIndex': ASR.verify_source(index, ASR.PINS['neIndex'])}
    if args.evaluation:
        selected, reserved, historical, development = evaluation_selection(archive, index)
        for rows, key in ((reserved, 'excludedReservedSelectionSha256'),
                          (historical, 'excludedHistoricalSelectionSha256'),
                          (development, 'excludedDevelopmentSelectionSha256')):
            ASR.require(PILOT.selection_digest(rows) == profile[key], 'excluded selection mismatch')
        ASR.require(len({row[1] for row in selected}) == profile['speakers'], 'evaluation speaker count mismatch')
        PILOT.select_pilot(pilot, development)
    elif args.reserved:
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
    if args.evaluation:
        ASR.require(args.torch_wheel is not None and ASR.digest(args.torch_wheel) == profile['torchWheelSha256'],
                    'evaluation torch wheel pin mismatch')
    runtime = profile['runtime'] if args.evaluation else pilot['runtime']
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
    if args.evaluation:
        report.update({key: profile[key] for key in ('sourceProfile', 'reservedProfileSha256', 'reservedResultSha256',
                      'excludedReservedSelectionSha256', 'excludedHistoricalSelectionSha256',
                      'excludedDevelopmentSelectionSha256')})
        report['localDisjointEvaluationUsed'] = True
        report['runtime'] = runtime
        report['torchWheelSha256'] = profile['torchWheelSha256']
    print(json.dumps(report, sort_keys=True))


if __name__ == '__main__':
    try:
        parser = argparse.ArgumentParser(description=__doc__)
        mode = parser.add_mutually_exclusive_group()
        mode.add_argument('--reserved', action='store_true', help='run the separately frozen reserved development sample')
        mode.add_argument('--evaluation', action='store_true', help='run the frozen locally disjoint evaluation once')
        mode.add_argument('--check-evaluation', action='store_true',
                          help='check only the recorded evaluation and its pins, without decoding')
        for name in ('source-dir', 'model', 'ffmpeg'):
            parser.add_argument('--' + name, type=Path)
        parser.add_argument('--torch-wheel', type=Path, help='pinned CPU wheel for the evaluation runtime')
        args = parser.parse_args()
        inputs = (args.source_dir, args.model, args.ffmpeg)
        if args.check_evaluation:
            if any(inputs) or args.torch_wheel:
                parser.error('--check-evaluation reads only the recorded result and accepts no runtime inputs')
            print(json.dumps(check_recorded_evaluation(), sort_keys=True))
        elif not all(inputs):
            parser.error('decoding requires --source-dir, --model and --ffmpeg')
        else:
            run(args)
    except (ValueError, OSError, subprocess.SubprocessError, KeyError, ImportError) as failure:
        frame = traceback.extract_tb(failure.__traceback__)[-1]
        raise SystemExit(f'Development diagnostic failed ({type(failure).__name__} at {frame.name}:{frame.lineno}); '
                         'input content withheld.') from None
