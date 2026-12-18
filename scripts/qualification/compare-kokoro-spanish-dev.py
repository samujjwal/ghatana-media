#!/usr/bin/env python3
"""Measure stock Spanish synthesis with Tiny and Small on separate development text.

This round trip cannot distinguish pronunciation errors from recognizer errors by
itself. It does not qualify J-16, visual synchronization, or a human review.
No source text, audio, or hypotheses are written to the result.
"""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time
import wave

ROOT = Path(__file__).resolve().parents[2]
CLI = '317a49f84b54d5bca8a55095bbc017496da557837d39c664178663f32bef1e5f'
FFMPEG = 'bdf6aabffdba7411edff8d36c389d695257fcdf823d196020176e117612862f6'
MODELS = {'tiny': 'a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059',
          'small': '80345e749f165c908a4790f13191894c57bae4681872495cf0f4c302639c8076'}
KOKORO = {'kokoro-v1_0.pth': '496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4',
          'config.json': '5abb01e2403b072bf03d04fde160443e209d7a0dad49a423be15196b9b43c17f',
          'voices/ef_dora.pt': 'd9d69b0f8a2b87a345f269d89639f89dfbd1a6c9da0c498ae36dd34afcf35530',
          'voices/em_alex.pt': '5eac53f767c3f31a081918ba531969aea850bed18fe56419b804d642c6973431',
          'voices/em_santa.pt': 'aa8620cb96cec705823efca0d956a63e158e09ad41aca934d354b7f0778f63cb'}
SENTENCES = (
    'La biblioteca cerrará temprano porque hoy hay una feria de ciencias.',
    'Antes de salir, guarda las fotografías en la carpeta compartida.',
    'El tren de la costa llegará después del almuerzo.',
    'Una pequeña lámpara ilumina las páginas del cuaderno azul.',
    'La próxima semana revisaremos las notas de la entrevista.',
    '¿Puedes escuchar la grabación y señalar el comienzo de cada frase?',
)


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def sha256(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError('expected a regular file')
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def require_pin(path, expected):
    if sha256(path) != expected:
        raise ValueError('input pin mismatch')


def run(args):
    for name, pin in KOKORO.items():
        require_pin(args.kokoro / name, pin)
    for name, path in (('tiny', args.tiny), ('small', args.small)):
        require_pin(path, MODELS[name])
    require_pin(args.cli, CLI)
    require_pin(args.ffmpeg, FFMPEG)
    scoring = load_module('spanish_development', ROOT / 'scripts/qualification/compare-whisper-spanish-dev.py')
    worker = load_module('kokoro_worker', ROOT / 'tools/model-runtimes/kokoro_worker.py')
    import torch
    torch.set_num_threads(4)
    engine = worker.KokoroEngine(str(args.kokoro), 'cpu')
    results = {name: {voice: {'wordErrors': 0, 'referenceWords': 0, 'characterErrors': 0,
                              'referenceCharacters': 0, 'emptyOutputs': 0, 'decoderFailures': 0}
                      for voice in ('ef_dora', 'em_alex', 'em_santa')} for name in MODELS}
    durations = []
    with tempfile.TemporaryDirectory(prefix='media-kokoro-spanish-dev-') as directory:
        scratch = Path(directory)
        for voice in ('ef_dora', 'em_alex', 'em_santa'):
            for sentence in SENTENCES:
                samples = engine.synthesize(sentence, str(args.kokoro / 'voices' / (voice + '.pt')),
                                            1.0, 'e', time.monotonic() + 180)
                source, wav = scratch / 'source.wav', scratch / 'input.wav'
                source.write_bytes(worker.pcm16_wav(samples))
                subprocess.run([str(args.ffmpeg), '-nostdin', '-v', 'error', '-y', '-i', str(source),
                                '-ac', '1', '-ar', '16000', '-c:a', 'pcm_s16le', str(wav)],
                               check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                with wave.open(str(wav), 'rb') as audio:
                    if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, 16000):
                        raise ValueError('invalid PCM format')
                    durations.append(audio.getnframes() / 16000)
                for name, model in (('tiny', args.tiny), ('small', args.small)):
                    output = scratch / name
                    data = output.with_suffix('.json')
                    failed = False
                    try:
                        subprocess.run([str(args.cli), '-ng', '-m', str(model), '-f', str(wav), '-l', 'es',
                                        '-t', '2', '-np', '-oj', '-of', str(output)], check=True, timeout=180,
                                       env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C.UTF-8',
                                            'LD_LIBRARY_PATH': str(args.cli.parent)},
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                        if not data.is_file() or data.stat().st_size > 2 * 1024 * 1024:
                            raise ValueError('invalid model output')
                        segments = json.loads(data.read_text(encoding='utf8'))['transcription']
                        prediction = ' '.join(segment['text'].strip() for segment in segments).strip()
                    except (subprocess.SubprocessError, ValueError, KeyError, TypeError, AttributeError):
                        # Preserve the denominator and report failures separately.
                        prediction, failed = '', True
                    errors, words = scoring.score(sentence, prediction)
                    result = results[name][voice]
                    result['wordErrors'] += errors
                    result['referenceWords'] += words
                    reference_text, hypothesis_text = scoring.normalize(sentence), scoring.normalize(prediction)
                    result['characterErrors'] += scoring.distance(reference_text, hypothesis_text)
                    result['referenceCharacters'] += len(reference_text)
                    result['emptyOutputs'] += int(not scoring.normalize(prediction))
                    result['decoderFailures'] += int(failed)
                    data.unlink(missing_ok=True)
                source.unlink()
                wav.unlink()
    for voices in results.values():
        for result in voices.values():
            result['wer'] = result['wordErrors'] / result['referenceWords']
            result['cer'] = result['characterErrors'] / result['referenceCharacters']
    return {'scope': 'STOCK_SYNTHESIS_ASR_DEVELOPMENT_DIAGNOSTIC_ONLY', 'qualification': 'NOT_QUALIFIED',
            'modelSha256': MODELS, 'kokoroFilesSha256': KOKORO, 'cliSha256': CLI, 'ffmpegSha256': FFMPEG,
            'textSetSha256': hashlib.sha256('\n'.join(SENTENCES).encode()).hexdigest(),
            'normalization': 'NFC lowercase punctuation removed whitespace collapsed accents retained',
            'samples': len(durations), 'audioSeconds': round(sum(durations), 3), 'results': results,
            'j16WerCeiling': 0.30, 'limitations': 'No independent pronunciation or visual synchronization assessment'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('kokoro', 'tiny', 'small', 'cli', 'ffmpeg'):
        parser.add_argument('--' + name, type=lambda p: Path(p).absolute(), required=True)
    print(json.dumps(run(parser.parse_args()), sort_keys=True))
