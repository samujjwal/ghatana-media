"""Compare pinned Turbo and large-v3 on four frozen, previously used development clips."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import resource
import tempfile
import traceback
import os
import subprocess

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('openslr_asr', Path(__file__).with_name('evaluate-openslr-asr.py'))
ASR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASR)
PROFILE = ROOT / 'config/qualification/openslr-asr-large-v3-nepali-pilot.v1.json'


def selection_digest(rows):
    return hashlib.sha256('\n'.join(row[0] for row in rows).encode()).hexdigest()


def pilot_selection(profile, rows):
    ASR.require(profile['scope'] == 'DEVELOPMENT_PILOT_ONLY_NOT_QUALIFIED'
                and profile['sourceProfile'] == 'development-disjoint-v1' and profile['sourceLocale'] == 'ne'
                and profile['pilotSelection'] == 'FIRST_FOUR_OF_FROZEN_DEVELOPMENT_SELECTION'
                and profile['pilotClips'] == 4 and profile['batchSize'] == ASR.WHISPER_BATCH_SIZE
                and profile['decoderSecondsPerItem'] == ASR.DECODER_SECONDS_PER_ITEM
                and profile['threads'] == 8 and profile['untouchedHoldoutUsed'] is False
                and profile['productionEligible'] is False, 'invalid pilot profile')
    ASR.require(profile['models'] == {key: ASR.MODEL_PINS[key] for key in ('large-v3-turbo', 'large-v3')},
                'invalid pilot model pins')
    ASR.require(len(rows) == ASR.CLIPS and selection_digest(rows) == profile['sourceSelectionSha256'],
                'development selection mismatch')
    selected = rows[:4]
    ASR.require(selection_digest(selected) == profile['pilotSelectionSha256']
                and len({row[1] for row in selected}) >= 2, 'pilot selection mismatch')
    return selected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('source-dir', 'turbo-model', 'large-model', 'whisper-cli', 'ffmpeg'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    profile = json.loads(PROFILE.read_text())
    archive, index = args.source_dir / 'asr_nepali_0.zip', args.source_dir / 'utt_spk_text.tsv'
    sources = {'ne': ASR.verify_source(archive, ASR.PINS['ne']),
               'neIndex': ASR.verify_source(index, ASR.PINS['neIndex'])}
    ASR.require(ASR.digest(args.whisper_cli) == profile['whisperCliSha256'] and os.access(args.whisper_cli, os.X_OK),
                'whisper executable pin mismatch')
    ASR.require(ASR.digest(args.ffmpeg) == profile['ffmpegSha256'] and os.access(args.ffmpeg, os.X_OK),
                'ffmpeg executable pin mismatch')
    models = {'large-v3-turbo': args.turbo_model, 'large-v3': args.large_model}
    for name, path in models.items():
        ASR.require(ASR.digest(path) == profile['models'][name], 'model export pin mismatch')
    rows = ASR.nepali(archive, index, profile['sourceProfile'])
    selected = pilot_selection(profile, rows)
    results = {}
    with tempfile.TemporaryDirectory(prefix='media-asr-pilot-') as directory:
        for name, path in models.items():
            work = Path(directory) / name
            work.mkdir(mode=0o700)
            settings = argparse.Namespace(ffmpeg=args.ffmpeg, whisper_cli=args.whisper_cli, model=path,
                                          model_candidate=name, threads=profile['threads'],
                                          selection_profile=profile['sourceProfile'])
            results[name] = ASR.infer(archive, selected, 'ne', settings, work)
    print(json.dumps({'scope': profile['scope'], 'profileId': profile['profileId'],
                      'profileSha256': ASR.digest(PROFILE), 'sources': sources, 'models': profile['models'],
                      'whisperCliSha256': profile['whisperCliSha256'], 'ffmpegSha256': profile['ffmpegSha256'],
                      'pilotSelectionSha256': profile['pilotSelectionSha256'],
                      'sourceSelectionSha256': profile['sourceSelectionSha256'], 'threads': profile['threads'],
                      'untouchedHoldoutUsed': False, 'productionEligible': False,
                      'maxChildRssKiB': resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
                      'results': results}, sort_keys=True))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError, KeyError) as failure:
        frame = traceback.extract_tb(failure.__traceback__)[-1]
        raise SystemExit(f'Pilot failed ({type(failure).__name__} at {frame.name}:{frame.lineno}); input content withheld.') from None
