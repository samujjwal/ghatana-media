import hashlib
from array import array
import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import unittest
import wave

ROOT = Path(__file__).resolve().parent
PACK = ROOT / 'j06-generated-grounded-v1'
SCRIPT = ROOT / 'prepare-j06-generated-grounded.py'
SPEC = importlib.util.spec_from_file_location('j06_generated', SCRIPT)
GEN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GEN)


class GeneratedGroundedSourceTest(unittest.TestCase):
    def setUp(self):
        self.manifest = json.loads((PACK / 'manifest.json').read_text())

    def test_pinned_source_and_generator(self):
        self.assertEqual(hashlib.sha256(SCRIPT.read_bytes()).hexdigest(), self.manifest['generator']['sha256'])
        for item in self.manifest['files']:
            path = PACK / item['path']
            self.assertTrue(path.is_file())
            self.assertFalse(path.is_symlink())
            self.assertEqual(path.stat().st_size, item['sizeBytes'])
            self.assertEqual(GEN.sha(path), item['sha256'])
        self.assertEqual(self.manifest['voice']['voice'], 'af_heart')
        self.assertFalse(self.manifest['voice']['cloning'])

    def test_frame_and_pcm_clocks_match_the_generator(self):
        clock = self.manifest['clock']
        with wave.open(str(PACK / 'sources/narration.wav'), 'rb') as audio:
            self.assertEqual((audio.getnchannels(), audio.getsampwidth(), audio.getframerate()), (1, 2, GEN.RATE))
            self.assertEqual(audio.getnframes(), GEN.RATE * GEN.SEGMENT_SECONDS * len(GEN.SCENES))
            pcm = audio.readframes(audio.getnframes())
        self.assertEqual(clock['durationFrames'], GEN.FPS * GEN.SEGMENT_SECONDS * len(GEN.SCENES))
        for i, scene in enumerate(self.manifest['scenes']):
            start = i * GEN.FPS * GEN.SEGMENT_SECONDS
            self.assertEqual(scene['firstFrame'], start)
            self.assertEqual(scene['endFrameExclusive'], start + GEN.FPS * GEN.SEGMENT_SECONDS)
            self.assertEqual(scene['text'], GEN.SCENES[i]['text'])
            for frame, bounds in enumerate(scene['frameBoxesXyxy']):
                self.assertEqual(bounds, GEN.shape_box(*GEN.center(GEN.SCENES[i], frame)))
                self.assertTrue(0 <= bounds[0] < bounds[2] < GEN.WIDTH)
                self.assertTrue(0 <= bounds[1] < bounds[3] < GEN.HEIGHT)
            interval = scene['speechInterval']
            self.assertEqual(interval['text'], GEN.SCENES[i]['speech'])
            self.assertLess(interval['startSample'], interval['endSample'])
            self.assertTrue(any(pcm[2 * interval['startSample']:2 * interval['endSample']]))

    @unittest.skipUnless(shutil.which('ffprobe') and shutil.which('ffmpeg'), 'FFmpeg tools unavailable')
    def test_prepared_video_decodes_with_expected_streams(self):
        path = PACK / 'prepared/j06-grounded-geometry.mp4'
        info = json.loads(subprocess.check_output(['ffprobe', '-v', 'error', '-show_streams', '-show_format',
                                                  '-of', 'json', str(path)]))
        video, audio = info['streams']
        self.assertEqual((video['codec_name'], video['width'], video['height'], video['nb_frames']),
                         ('h264', GEN.WIDTH, GEN.HEIGHT, str(self.manifest['clock']['durationFrames'])))
        self.assertEqual((audio['codec_name'], audio['sample_rate'], audio['channels']), ('aac', str(GEN.RATE), 1))
        self.assertEqual(float(info['format']['duration']), GEN.SEGMENT_SECONDS * len(GEN.SCENES))
        subprocess.run(['ffmpeg', '-v', 'error', '-i', str(path), '-f', 'null', '-'], check=True)

    @unittest.skipUnless(shutil.which('ffmpeg'), 'FFmpeg unavailable')
    def test_decoded_frames_and_audio_match_reference_intervals(self):
        path = PACK / 'prepared/j06-grounded-geometry.mp4'
        numbers = [0, 60, 119, 120, 180, 239, 240, 300, 359]
        selection = "select='" + '+'.join(f'eq(n,{n})' for n in numbers) + "'"
        rgb = subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(path), '-vf', selection,
                                       '-vsync', '0', '-f', 'rawvideo', '-pix_fmt', 'rgb24', 'pipe:1'])
        stride = GEN.WIDTH * GEN.HEIGHT * 3
        self.assertEqual(len(rgb), len(numbers) * stride)
        for i, number in enumerate(numbers):
            frame = rgb[i * stride:(i + 1) * stride]
            xs, ys = [], []
            for y in range(GEN.HEIGHT):
                for x in range(GEN.WIDTH):
                    j = (y * GEN.WIDTH + x) * 3
                    r, g, b = frame[j:j + 3]
                    colored = (b > 120 and b > r + 60 and b > g + 30) if number < 120 else (
                        (r > 140 and r > g + 70 and r > b + 60) if number < 240 else
                        (g > 70 and g > r + 30 and g > b + 15))
                    if colored:
                        xs.append(x)
                        ys.append(y)
            self.assertTrue(xs, f'No shape decoded in frame {number}')
            scene, local = divmod(number, GEN.FPS * GEN.SEGMENT_SECONDS)
            expected = self.manifest['scenes'][scene]['frameBoxesXyxy'][local]
            actual = [min(xs), min(ys), max(xs), max(ys)]
            # Color masks exclude the dark outline and compression edges.
            self.assertTrue(all(abs(a - b) <= 7 for a, b in zip(actual, expected)), (number, actual, expected))
        pcm = array('h', subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(path), '-map', '0:a:0',
                                                 '-ac', '1', '-ar', str(GEN.RATE), '-f', 's16le', 'pipe:1']))
        for scene in self.manifest['scenes']:
            interval = scene['speechInterval']
            samples = pcm[interval['startSample']:interval['endSample']]
            self.assertGreater(max(map(abs, samples)), 256)


if __name__ == '__main__':
    unittest.main()
