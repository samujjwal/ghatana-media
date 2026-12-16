#!/usr/bin/env python3
"""Generate or verify an original, nonhuman equirectangular development panorama."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
W, H, FPS, FRAMES = 640, 320, 10, 20
MARKERS = ((-150, 0, (240, 35, 35)), (0, 0, (35, 230, 35)),
           (150, 0, (35, 35, 240)), (0, 60, (235, 215, 35)), (0, -60, (220, 35, 215)))


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def frame(index):
    # The longitude wraps at the seam. Marker positions are specified in degrees.
    pixels = bytearray(W * H * 3)
    centers = [(round((yaw / 360 + .5) * W) % W, round((.5 - pitch / 180) * H), rgb)
               for yaw, pitch, rgb in MARKERS]
    centers.append(((index * 23) % W, H // 2 + 40, (245, 245, 245)))
    for y in range(H):
        for x in range(W):
            rgb = (35 + x * 90 // W, 35 + y * 90 // H, 65 + x * 45 // W)
            if x % 80 < 2 or y % 40 < 2:
                rgb = (145, 145, 145)
            for cx, cy, color in centers:
                if min((x - cx) % W, (cx - x) % W) < 10 and abs(y - cy) < 10:
                    rgb = color
                    break
            p = (y * W + x) * 3
            pixels[p:p + 3] = bytes(rgb)
    return pixels


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verify', action='store_true')
    parser.add_argument('--ffmpeg', default='/usr/bin/ffmpeg')
    parser.add_argument('--ffprobe', default='/usr/bin/ffprobe')
    args = parser.parse_args()
    manifest = json.loads((ROOT / 'manifest.json').read_text())
    out = ROOT / manifest['output']['path']
    if args.verify:
        assert sha(out) == manifest['output']['sha256']
        assert sha(Path(__file__)) == manifest['generatorSha256']
    else:
        subprocess.run([args.ffmpeg, '-v', 'error', '-y', '-f', 'rawvideo', '-pixel_format', 'rgb24',
                        '-video_size', f'{W}x{H}', '-framerate', str(FPS), '-i', '-', '-an',
                        '-c:v', 'libx264', '-threads', '1', '-pix_fmt', 'yuv420p', '-crf', '12',
                        '-map_metadata', '-1', '-movflags', '+faststart', str(out)],
                       input=b''.join(frame(i) for i in range(FRAMES)), check=True)
    probe = json.loads(subprocess.check_output([args.ffprobe, '-v', 'error', '-show_streams',
                                                '-of', 'json', str(out)]))['streams']
    assert len(probe) == 1 and probe[0]['width'] == W and probe[0]['height'] == H
    assert int(probe[0]['nb_frames']) == FRAMES and probe[0]['codec_type'] == 'video'
    print(sha(out))


if __name__ == '__main__':
    main()
