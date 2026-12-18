"""Local, pinned four-clip BuzzASR Nepali development pilot. No holdout or qualification claims."""
import argparse
import hashlib
import importlib.metadata
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import traceback
import wave
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('openslr_asr', Path(__file__).with_name('evaluate-openslr-asr.py'))
ASR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASR)
PROFILE = ROOT / 'config/qualification/openslr-buzzasr-nepali-pilot.v1.json'


def selection_digest(rows):
    return hashlib.sha256('\n'.join(row[0] for row in rows).encode()).hexdigest()


def select_pilot(profile, rows):
    ASR.require(profile['scope'] == 'DEVELOPMENT_PILOT_ONLY_NOT_QUALIFIED'
                and profile['sourceProfile'] == 'development-disjoint-v1'
                and profile['pilotSelection'] == 'FROZEN_DEVELOPMENT_ROWS_4_THROUGH_7_ZERO_BASED'
                and profile['pilotClips'] == 4 and profile['untouchedHoldoutUsed'] is False
                and profile['productionEligible'] is False, 'invalid pilot profile')
    ASR.require(len(rows) == ASR.CLIPS and selection_digest(rows) == profile['sourceSelectionSha256'],
                'development selection mismatch')
    selected = rows[4:8]
    ASR.require(selection_digest(selected) == profile['pilotSelectionSha256']
                and len({row[1] for row in selected}) >= 2, 'pilot selection mismatch')
    return selected


class DecoderEosTracker:
    """Observe EOS before Whisper's generation wrapper removes it from returned tokens."""

    def __init__(self, eos_token_id, max_new_tokens):
        ASR.require(type(eos_token_id) is int and eos_token_id >= 0, 'invalid decoder EOS token')
        ASR.require(type(max_new_tokens) is int and max_new_tokens > 0, 'invalid decoder token budget')
        self.eos_token_id = eos_token_id
        self.max_new_tokens = max_new_tokens
        self.ended = False
        self.last_length = self.steps = 0

    def observe(self, token_id, sequence_length):
        # Generation may retry. Only the final decoding attempt may establish EOS.
        self.steps = 1 if sequence_length <= self.last_length else self.steps + 1
        self.last_length = sequence_length
        self.ended = token_id == self.eos_token_id

    def __call__(self, input_ids, scores, **kwargs):
        import torch
        ASR.require(input_ids.shape[0] == 1 and input_ids.shape[-1] > 0, 'invalid decoder shape')
        self.observe(int(input_ids[0, -1]), input_ids.shape[-1])
        return torch.zeros(1, dtype=torch.bool, device=input_ids.device)

    def require_ended(self):
        # A forced EOS at the token limit does not establish natural completion.
        ASR.require(self.ended and self.steps < self.max_new_tokens, 'decoder did not emit EOS before limit')


def worker(model, wavs, runtime):
    # Explicit classes and local files prevent loading repository code or contacting a service.
    for package in ('torch', 'transformers', 'safetensors', 'numpy'):
        ASR.require(importlib.metadata.version(package) == runtime[package], 'runtime version mismatch')
    import numpy as np
    import torch
    from transformers import StoppingCriteriaList, WhisperForConditionalGeneration, WhisperProcessor
    torch.set_num_threads(runtime['threads'])
    torch.set_num_interop_threads(1)
    torch.manual_seed(0)
    processor = WhisperProcessor.from_pretrained(str(model), local_files_only=True, trust_remote_code=False)
    engine = WhisperForConditionalGeneration.from_pretrained(
        str(model), local_files_only=True, use_safetensors=True, trust_remote_code=False,
        torch_dtype=torch.float32).to('cpu').eval()
    predictions = []
    with torch.inference_mode():
        for wav in wavs:
            with wave.open(str(wav), 'rb') as pcm:
                ASR.require(pcm.getnchannels() == 1 and pcm.getsampwidth() == 2 and pcm.getframerate() == 16000,
                            'unexpected PCM format')
                samples = np.frombuffer(pcm.readframes(pcm.getnframes()), dtype='<i2').astype(np.float32) / 32768.0
            features = processor(samples, sampling_rate=16000, return_tensors='pt').input_features
            eos = DecoderEosTracker(engine.generation_config.eos_token_id, runtime['maxNewTokens'])
            ids = engine.generate(features, do_sample=False, num_beams=runtime['numBeams'],
                                  no_repeat_ngram_size=runtime['noRepeatNgramSize'],
                                  repetition_penalty=runtime['repetitionPenalty'],
                                  max_new_tokens=runtime['maxNewTokens'], stopping_criteria=StoppingCriteriaList([eos]))
            eos.require_ended()
            predictions.append(processor.batch_decode(ids, skip_special_tokens=True)[0])
    return predictions


def score(selected, predictions):
    scorer = """import {readFileSync} from 'node:fs';
const {scoreLocale}=await import(process.argv[1]);
const {clips,predictions}=JSON.parse(readFileSync(0,'utf8'));
const scores=clips.map((clip,i)=>scoreLocale([clip],[predictions[i]]));
process.stdout.write(JSON.stringify({total:scoreLocale(clips,predictions),
  counts:scores.map(s=>[s.wordErrors,s.referenceWords])}));"""
    clips = [{'clipId': row[0], 'transcript': row[2]} for row in selected]
    outputs = [{'clipId': row[0], 'text': prediction} for row, prediction in zip(selected, predictions)]
    process = subprocess.run(['node', '--input-type=module', '-e', scorer,
                              (ROOT / 'scripts/qualification/asr-scoring.mjs').as_uri()],
                             input=json.dumps({'clips': clips, 'predictions': outputs}), text=True,
                             capture_output=True, timeout=30, check=True)
    result = json.loads(process.stdout)
    result['total']['werConfidence95'] = ASR.speaker_bootstrap(
        [(row[1], *count) for row, count in zip(selected, result['counts'])])
    return result['total']


def run_pilot(args):
    profile = json.loads(PROFILE.read_text())
    ASR.require(profile['source'] == 'https://huggingface.co/BuzzASR/nepali'
                and profile['revision'] == '4741c1bb6d270f2a67d8da91ac4df19bc75b777c'
                and profile['license'] == 'MIT'
                and profile['files']['model.safetensors'] == '1b3c4dfd95b60b66cb0a35726f05c82df3600f9e4a991c56ee7aafee6979b688',
                'invalid model identity')
    ASR.require(set(p.name for p in args.model.iterdir()) == set(profile['files']), 'unexpected model files')
    for name, pin in profile['files'].items():
        ASR.require(ASR.digest(args.model / name) == pin, 'model file pin mismatch')
    ASR.require(ASR.digest(args.turbo_model) == profile['baselineModelSha256']
                == ASR.MODEL_PINS['large-v3-turbo'], 'baseline model pin mismatch')
    ASR.require(ASR.digest(args.whisper_cli) == profile['whisperCliSha256'] and os.access(args.whisper_cli, os.X_OK)
                and ASR.digest(args.ffmpeg) == profile['ffmpegSha256'] and os.access(args.ffmpeg, os.X_OK),
                'tool pin mismatch')
    archive, index = args.source_dir / 'asr_nepali_0.zip', args.source_dir / 'utt_spk_text.tsv'
    sources = {'ne': ASR.verify_source(archive, ASR.PINS['ne']), 'neIndex': ASR.verify_source(index, ASR.PINS['neIndex'])}
    selected = select_pilot(profile, ASR.nepali(archive, index, profile['sourceProfile']))
    runtime = profile['runtime']
    ASR.require(runtime['threads'] == 8 and runtime['device'] == 'cpu' and runtime['dtype'] == 'float32'
                and runtime['numBeams'] == 1 and runtime['maxNewTokens'] == 256
                and runtime['timeoutSeconds'] == 360, 'invalid runtime profile')
    with tempfile.TemporaryDirectory(prefix='media-buzzasr-local-') as directory:
        root = Path(directory)
        baseline_work, candidate_work = root / 'baseline', root / 'candidate'
        baseline_work.mkdir(mode=0o700)
        candidate_work.mkdir(mode=0o700)
        settings = argparse.Namespace(ffmpeg=args.ffmpeg, whisper_cli=args.whisper_cli, model=args.turbo_model,
                                      model_candidate='large-v3-turbo', threads=8, selection_profile=profile['sourceProfile'])
        baseline = ASR.infer(archive, selected, 'ne', settings, baseline_work)
        wavs, durations = [], []
        with zipfile.ZipFile(archive) as source:
            for i, row in enumerate(selected):
                with source.open(row[3]) as stream:
                    data = stream.read(ASR.MAX_AUDIO + 1)
                wav, duration = ASR.prepare_wav(data, settings, candidate_work, str(i))
                wavs.append(wav)
                durations.append(duration)
        env = {'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8', 'HF_HUB_OFFLINE': '1', 'TRANSFORMERS_OFFLINE': '1',
               'HF_HUB_DISABLE_TELEMETRY': '1', 'HF_HOME': str(root / 'hf-cache'), 'PYTHONDONTWRITEBYTECODE': '1',
               'OMP_NUM_THREADS': '8', 'MKL_NUM_THREADS': '8'}
        started = time.monotonic()
        try:
            process = subprocess.run([sys.executable, str(Path(__file__).resolve()), '--worker', str(args.model),
                                      json.dumps(runtime), *map(str, wavs)], env=env, capture_output=True,
                                     timeout=runtime['timeoutSeconds'], check=True)
            ASR.require(len(process.stdout) <= 2 * 1024 * 1024, 'oversized decoder output')
            predictions = json.loads(process.stdout)
            ASR.require(isinstance(predictions, list) and len(predictions) == len(selected)
                        and all(isinstance(value, str) for value in predictions), 'invalid decoder output')
            timed_out = failed = 0
        except subprocess.TimeoutExpired:
            predictions, timed_out, failed = [''] * len(selected), len(selected), 0
        except (subprocess.CalledProcessError, ValueError):
            predictions, timed_out, failed = [''] * len(selected), 0, len(selected)
        elapsed = time.monotonic() - started
        candidate = {**score(selected, predictions), 'audioSeconds': round(sum(durations), 3),
                     'decoderTimeouts': timed_out, 'decoderProcessFailures': failed,
                     'decoderEot': 'OBSERVED' if timed_out + failed == 0 else 'NOT_OBSERVED',
                     'processElapsedSeconds': round(elapsed, 3), 'selectionSha256': selection_digest(selected)}
    print(json.dumps({'scope': profile['scope'], 'profileId': profile['profileId'], 'profileSha256': ASR.digest(PROFILE),
                      'sourceRevision': profile['revision'], 'modelSha256': profile['files']['model.safetensors'],
                      'baselineModelSha256': profile['baselineModelSha256'], 'sources': sources,
                      'pilotSelectionSha256': profile['pilotSelectionSha256'],
                      'sourceSelectionSha256': profile['sourceSelectionSha256'],
                      'untouchedHoldoutUsed': False, 'productionEligible': False,
                      'results': {'buzzasr': candidate, 'large-v3-turbo': baseline}}, sort_keys=True))


if __name__ == '__main__':
    try:
        if len(sys.argv) > 1 and sys.argv[1] == '--worker':
            print(json.dumps(worker(Path(sys.argv[2]), list(map(Path, sys.argv[4:])), json.loads(sys.argv[3]))))
        else:
            parser = argparse.ArgumentParser(description=__doc__)
            for name in ('source-dir', 'model', 'turbo-model', 'whisper-cli', 'ffmpeg'):
                parser.add_argument('--' + name, type=Path, required=True)
            run_pilot(parser.parse_args())
    except (ValueError, OSError, subprocess.SubprocessError, KeyError, ImportError) as failure:
        frame = traceback.extract_tb(failure.__traceback__)[-1]
        raise SystemExit(f'Pilot failed ({type(failure).__name__} at {frame.name}:{frame.lineno}); input content withheld.') from None
