#!/usr/bin/env python3
"""Build an original nonhuman J-06 source with timed stock narration and known geometry.

Requires the existing offline Kokoro and Pillow environments. The generated source is a
development input, not a rights decision or evidence of model qualification.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'examples/media-reference-pack/j06-generated-grounded-v1'
MODEL_REV = 'f3ff3571791e39611d31c381e3a41a3af07b4987'
MODEL_FILES = {
    'kokoro-v1_0.pth': '496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4',
    'config.json': '5abb01e2403b072bf03d04fde160443e209d7a0dad49a423be15196b9b43c17f',
    'voices/af_heart.pt': '0ab5709b8ffab19bfd849cd11d98f75b60af7733253ad0d67b12382a102cb4ff',
}
FONT_SHA = 'e1d733afbbfce842a1b43dced0c9885a76a4e67290dc7e690c4e9b76ebfc7d23'
FFMPEG_SHA = 'bdf6aabffdba7411edff8d36c389d695257fcdf823d196020176e117612862f6'
FPS, WIDTH, HEIGHT, RATE, SEGMENT_SECONDS = 24, 640, 360, 24000, 5
SCENES = [
    {'text': ['BLUE SQUARE', 'MOVES RIGHT'], 'speech': 'A blue square moves right.',
     'shape': 'square', 'color': '#1264df', 'start': [70, 225], 'end': [570, 225]},
    {'text': ['RED CIRCLE', 'MOVES DOWN'], 'speech': 'A red circle moves down.',
     'shape': 'circle', 'color': '#dc2929', 'start': [320, 155], 'end': [320, 310]},
    {'text': ['GREEN TRIANGLE', 'STAYS STILL'], 'speech': 'A green triangle stays still.',
     'shape': 'triangle', 'color': '#17843c', 'start': [320, 235], 'end': [320, 235]},
]


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as f:
        for data in iter(lambda: f.read(1 << 20), b''):
            digest.update(data)
    return digest.hexdigest()


def require_digest(path, expected):
    if not path.is_file() or sha(path) != expected:
        raise ValueError('PINNED_INPUT_MISMATCH: ' + path.name)


def center(scene, frame):
    ratio = frame / (FPS * SEGMENT_SECONDS - 1)
    return tuple(round(a + (b - a) * ratio) for a, b in zip(scene['start'], scene['end']))


def shape_box(x, y):
    return [x - 38, y - 38, x + 38, y + 38]


def frame_image(scene, frame, font_path):
    from PIL import Image, ImageDraw, ImageFont
    image = Image.new('RGB', (WIDTH, HEIGHT), '#f6f8fc')
    draw = ImageDraw.Draw(image)
    font = ImageFont.truetype(str(font_path), 39)
    for i, line in enumerate(scene['text']):
        draw.text((24, 8 + i * 45), line, fill='#101820', font=font)
    draw.line((0, 108, WIDTH, 108), fill='#b8c3d2', width=2)
    x, y = center(scene, frame)
    bounds = shape_box(x, y)
    if scene['shape'] == 'square':
        draw.rectangle(bounds, fill=scene['color'], outline='#101820', width=3)
    elif scene['shape'] == 'circle':
        draw.ellipse(bounds, fill=scene['color'], outline='#101820', width=3)
    else:
        draw.polygon([(x, y - 38), (x - 38, y + 38), (x + 38, y + 38)],
                     fill=scene['color'], outline='#101820', width=3)
    return image


def make_audio(work, model_dir, python):
    manifest = json.loads((model_dir / 'manifest.json').read_text())
    if (manifest['modelId'] != 'hexgrad/Kokoro-82M' or manifest['source']['revision'] != MODEL_REV
            or manifest['license']['spdx'] != 'Apache-2.0'):
        raise ValueError('KOKORO_IDENTITY_MISMATCH')
    require_digest(ROOT / 'tools/model-runtimes/kokoro_synth.py', manifest['runtime']['executableSha256'])
    for name, digest in MODEL_FILES.items():
        require_digest(model_dir / name, digest)
    segments = []
    combined = bytearray()
    for i, scene in enumerate(SCENES):
        text = work / ('text-%d.txt' % i)
        audio = work / ('audio-%d.wav' % i)
        text.write_text(scene['speech'], encoding='utf-8')
        env = {**os.environ, 'HF_HUB_OFFLINE': '1', 'TRANSFORMERS_OFFLINE': '1',
               'OMP_NUM_THREADS': '3', 'MKL_NUM_THREADS': '3'}
        subprocess.run([str(python), '-I', str(ROOT / 'tools/model-runtimes/kokoro_synth.py'),
                        '--model-dir', str(model_dir), '--voice', 'af_heart', '--lang', 'a',
                        '--text-file', str(text), '--out', str(audio)], env=env, check=True,
                       stdout=subprocess.DEVNULL, timeout=240)
        with wave.open(str(audio), 'rb') as w:
            if (w.getnchannels(), w.getsampwidth(), w.getframerate()) != (1, 2, RATE):
                raise ValueError('UNEXPECTED_PCM_FORMAT')
            pcm = w.readframes(w.getnframes())
        n = len(pcm) // 2
        offset = RATE // 4
        capacity = RATE * SEGMENT_SECONDS
        if n < RATE // 4 or n + offset > capacity:
            raise ValueError('SPEECH_EXCEEDS_SCENE')
        # The exact PCM interval is provenance for the generated utterance; it does not certify transcription.
        segments.append({'startSample': i * capacity + offset, 'endSample': i * capacity + offset + n,
                         'text': scene['speech']})
        combined.extend(b'\0\0' * offset + pcm + b'\0\0' * (capacity - offset - n))
    output = work / 'narration.wav'
    with wave.open(str(output), 'wb') as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE); w.writeframes(combined)
    return output, segments


def render(work, audio, font, ffmpeg):
    output = work / 'j06-grounded-geometry.mp4'
    command = [str(ffmpeg), '-hide_banner', '-loglevel', 'error', '-y', '-f', 'rawvideo',
               '-pixel_format', 'rgb24', '-video_size', f'{WIDTH}x{HEIGHT}', '-framerate', str(FPS),
               '-i', 'pipe:0', '-i', str(audio), '-map', '0:v:0', '-map', '1:a:0',
               '-map_metadata', '-1', '-c:v', 'libx264', '-threads', '1', '-preset', 'medium',
               '-crf', '20', '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-b:a', '96k',
               '-movflags', '+faststart', str(output)]
    process = subprocess.Popen(command, stdin=subprocess.PIPE)
    try:
        for scene in SCENES:
            for frame in range(FPS * SEGMENT_SECONDS):
                process.stdin.write(frame_image(scene, frame, font).tobytes())
        process.stdin.close()
        if process.wait(timeout=240) != 0:
            raise ValueError('FFMPEG_RENDER_FAILED')
    finally:
        if process.poll() is None:
            process.kill(); process.wait()
    return output


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--model-dir', type=Path, required=True)
    p.add_argument('--kokoro-python', type=Path, required=True)
    p.add_argument('--font', type=Path, required=True)
    p.add_argument('--ffmpeg', type=Path, required=True)
    p.add_argument('--output', type=Path, default=OUT)
    args = p.parse_args()
    require_digest(args.font, FONT_SHA)
    require_digest(args.ffmpeg, FFMPEG_SHA)
    if args.output.exists():
        raise SystemExit('Refusing to overwrite an existing source pack')
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        audio, segments = make_audio(work, args.model_dir, args.kokoro_python)
        video = render(work, audio, args.font, args.ffmpeg)
        (args.output / 'prepared').mkdir(parents=True)
        (args.output / 'sources').mkdir()
        shutil.copyfile(audio, args.output / 'sources/narration.wav')
        shutil.copyfile(video, args.output / 'prepared/j06-grounded-geometry.mp4')
        scenes = []
        for i, scene in enumerate(SCENES):
            count = FPS * SEGMENT_SECONDS
            scenes.append({**scene, 'firstFrame': i * count, 'endFrameExclusive': (i + 1) * count,
                           'frameBoxesXyxy': [shape_box(*center(scene, f)) for f in range(count)],
                           'speechInterval': segments[i]})
        manifest = {'schemaVersion': 'ghatana.media.j06-generated-grounded.v1',
                    'origin': 'ORIGINAL_PROGRAMMATIC_GEOMETRY_AND_SYNTHETIC_STOCK_SPEECH',
                    'visualHumanLikeness': 'NONE', 'thirdPartyVisualContent': 'NONE',
                    'generator': {'path': Path(__file__).name, 'sha256': sha(__file__),
                                  'font': 'DejaVu Sans Bold', 'fontSha256': FONT_SHA, 'ffmpegSha256': FFMPEG_SHA},
                    'voice': {'modelId': 'hexgrad/Kokoro-82M', 'revision': MODEL_REV, 'spdxLicense': 'Apache-2.0',
                              'voice': 'af_heart', 'files': MODEL_FILES, 'cloning': False},
                    'clock': {'fpsNumerator': FPS, 'fpsDenominator': 1, 'width': WIDTH, 'height': HEIGHT,
                              'sampleRate': RATE, 'durationFrames': FPS * SEGMENT_SECONDS * len(SCENES)},
                    'files': [{'path': str(path.relative_to(args.output)), 'sha256': sha(path),
                               'sizeBytes': path.stat().st_size} for path in (
                                   args.output / 'sources/narration.wav',
                                   args.output / 'prepared/j06-grounded-geometry.mp4')],
                    'scenes': scenes,
                    'boundary': 'Generated input and exact clock/geometry references only; no runtime rights, DI, STT or vision qualification implied.'}
        (args.output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')


if __name__ == '__main__':
    main()
