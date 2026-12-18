"""Offline export of the official multilingual Whisper Small checkpoint for evaluation."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from export_whisper_tiny import CONVERTER, ROOT, verify

CHECKPOINT = '9ecf779972d90ba49c06d968637d720dd632c55bbf19d441fb42bf17a411e794'
# The pinned OpenAI source maps this multilingual checkpoint to its MIT license.
SOURCE_REVISION = '86098128c0b4f24f0e2aa2994de830614b474227'
SOURCE_URL = f'https://openaipublic.azureedge.net/main/whisper/models/{CHECKPOINT}/small.pt'
LICENSE_URL = f'https://github.com/openai/whisper/blob/{SOURCE_REVISION}/LICENSE'
OUTPUT = '80345e749f165c908a4790f13191894c57bae4681872495cf0f4c302639c8076'
ASSETS = {
    'multilingual.tiktoken': ('b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126', 1_000_000),
    'mel_filters.npz': ('7450ae70723a5ef9d341e3cee628c7cb0177f36ce42c44b7ed2bf3325f0f6d4c', 10_000),
}


def export(checkpoint, assets, converter, destination):
    destination = destination.resolve(strict=True)
    info = destination.stat()
    if (destination.is_relative_to(ROOT) or not destination.is_dir()
            or info.st_uid != os.getuid() or info.st_mode & 0o077):
        raise ValueError('use an owner-only directory outside Media')
    output = destination / 'ggml-small.bin'
    if output.exists() or output.is_symlink():
        verify(output, OUTPUT, 500_000_000)
        return output
    with tempfile.TemporaryDirectory(dir=destination) as directory:
        work = Path(directory)
        target = work / 'whisper' / 'assets'
        target.mkdir(parents=True)
        verify(converter, CONVERTER, 50_000, work / 'convert.py')
        for name, (pin, limit) in ASSETS.items():
            verify(assets / name, pin, limit, target / name)
        verify(checkpoint, CHECKPOINT, 500_000_000, work / 'small.pt')
        subprocess.run([sys.executable, '-I', 'convert.py', 'small.pt', '.', '.'],
                       cwd=work, check=True, timeout=300, stdout=subprocess.DEVNULL,
                       env={**os.environ, 'OMP_NUM_THREADS': '1', 'OPENBLAS_NUM_THREADS': '1',
                            'MKL_NUM_THREADS': '1', 'CUDA_VISIBLE_DEVICES': '',
                            'TORCH_FORCE_WEIGHTS_ONLY_LOAD': '1'})
        generated = work / 'ggml-model.bin'
        verify(generated, OUTPUT, 500_000_000)
        generated.chmod(0o600)
        os.link(generated, output)
    return output


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('checkpoint', 'assets', 'converter', 'destination'):
        parser.add_argument('--' + name, required=True, type=Path)
    print(export(**vars(parser.parse_args())))
