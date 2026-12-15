"""Offline, review-only export for the Media whisper.cpp JNI smoke test."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
# models/convert-pt-to-ggml.py from the JNI Makefile's whisper.cpp v1.9.6.
CONVERTER = 'e874333f95c52725c23541b39e71594e01442a2a687c96e2e882493c45b887a2'
OUTPUT = 'a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059'


def verify(source, digest, limit, copy=None):
    """Hash the same bytes that will be used, without following a final symlink."""
    with open(source, 'rb', opener=lambda p, flags: os.open(
            p, flags | os.O_NOFOLLOW | os.O_NONBLOCK)) as stream:
        metadata = os.fstat(stream.fileno())
        if not stat.S_ISREG(metadata.st_mode) or not 0 < metadata.st_size <= limit:
            raise ValueError('expected a bounded regular file')
        data = stream.read(limit + 1)
    if len(data) > limit or hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f'pin mismatch for {source.name}')
    if copy is not None:
        with copy.open('xb') as out:
            out.write(data)


def export(checkpoint, assets, converter, destination):
    destination = destination.resolve(strict=True)
    info = destination.stat()
    if (destination.is_relative_to(ROOT) or not destination.is_dir()
            or info.st_uid != os.getuid() or info.st_mode & 0o077):
        raise ValueError('use an owner-only directory outside Media')
    output = destination / 'ggml-tiny.bin'
    if output.exists():
        verify(output, OUTPUT, 80_000_000)
        return output
    catalog = json.loads((ROOT / 'config/qualification/wave2-reference-candidates.v1.json').read_text())
    candidates = {row['id']: row for row in catalog['candidates']}
    model = candidates['stt-whisper-tiny-multilingual']
    tokenizer = candidates['stt-whisper-multilingual-tokenizer']
    mel = model['compatibleOnnxExport']['frontendAsset']
    if any(row['status'] != 'REVIEW_ONLY' or row['proposedUse'] != 'LOCAL_EVALUATION'
           for row in (model, tokenizer)):
        raise ValueError('expected review-only local evaluation inputs')
    with tempfile.TemporaryDirectory(dir=destination) as stage:
        work = Path(stage)
        target = work / 'whisper/assets'
        target.mkdir(parents=True)
        verify(converter, CONVERTER, 50_000, work / 'convert.py')
        verify(assets / 'multilingual.tiktoken', tokenizer['artifactSha256'],
               tokenizer['maxBytes'], target / 'multilingual.tiktoken')
        verify(assets / 'mel_filters.npz', mel['sha256'], mel['sizeBytes'], target / 'mel_filters.npz')
        verify(checkpoint, model['artifactSha256'], model['maxBytes'], work / 'tiny.pt')
        subprocess.run([sys.executable, '-I', 'convert.py', 'tiny.pt', '.', '.'],
                       cwd=work, check=True, timeout=120, stdout=subprocess.DEVNULL,
                       env={**os.environ, 'OMP_NUM_THREADS': '1', 'OPENBLAS_NUM_THREADS': '1',
                            'MKL_NUM_THREADS': '1', 'CUDA_VISIBLE_DEVICES': '',
                            'TORCH_FORCE_WEIGHTS_ONLY_LOAD': '1'})
        generated = work / 'ggml-model.bin'
        verify(generated, OUTPUT, 80_000_000)
        generated.chmod(0o600)
        os.link(generated, output)
    return output


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('checkpoint', 'assets', 'converter', 'destination'):
        parser.add_argument('--' + name, required=True, type=Path)
    print(export(**vars(parser.parse_args())))
