import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).with_name('evaluate-open-images-vision-pilot.py')
SPEC = importlib.util.spec_from_file_location('vision_pilot', SCRIPT)
pilot = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(pilot)


def annotation(box, **flags):
    return {'xyxy': box, 'group': False, 'inside': False, 'depiction': False, **flags}


class VisionPilotTest(unittest.TestCase):
    def test_pack_and_exact_hashes(self):
        manifest = pilot.validate_pack()
        self.assertEqual(len(manifest['samples']), 4)
        self.assertEqual(len({s['targetLabel'] for s in manifest['samples']}), 4)
        for sample in manifest['samples']:
            self.assertEqual(sample['source']['license'], 'CC-BY-2.0')
            self.assertTrue(sample['source']['author'])
            self.assertTrue(sample['boxes'])

    def test_matching_is_one_to_one_and_counts_duplicates(self):
        b = [0.1, 0.1, 0.5, 0.5]
        self.assertEqual(pilot.score([annotation(b)], [b, b], .5),
                         {'truePositive': 1, 'falsePositive': 1, 'falseNegative': 0, 'ignoredPrediction': 0})

    def test_missing_and_excluded_annotations_are_distinct(self):
        a, b = [0, 0, .25, .25], [.5, .5, 1, 1]
        self.assertEqual(pilot.score([annotation(a), annotation(b, group=True)], [b], .5),
                         {'truePositive': 0, 'falsePositive': 0, 'falseNegative': 1, 'ignoredPrediction': 1})

    def test_invalid_geometry_and_threshold_fail(self):
        for b in ([0, 0, 0, 1], [-1, 0, 1, 1], [0, 0, float('nan'), 1]):
            with self.assertRaises(ValueError):
                pilot.box(b)
        with self.assertRaises(ValueError):
            pilot.score([], [], 0)

    def test_changed_bytes_are_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            dest = Path(d)
            for path in pilot.PACK.iterdir():
                (dest / path.name).write_bytes(path.read_bytes())
            sample = pilot.validate_pack(dest)['samples'][0]
            (dest / sample['file']).write_bytes(b'changed')
            with self.assertRaisesRegex(ValueError, 'IMAGE_DIGEST_MISMATCH'):
                pilot.validate_pack(dest)


if __name__ == '__main__':
    unittest.main()
