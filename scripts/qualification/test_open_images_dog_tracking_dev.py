import hashlib
import importlib.util
import json
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / 'examples/media-reference-pack/open-images-dog-tracking-dev-v1'
SOURCE = ROOT / 'examples/media-reference-pack/open-images-vision-development-v1'
SPEC = importlib.util.spec_from_file_location(
    'catalog_generator', ROOT / 'examples/media-reference-pack/generate-verified-source-license-catalog.py')
catalog = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(catalog)


class DogTrackingDevelopmentTest(unittest.TestCase):
    def test_exact_source_derivative_and_purpose_are_bound(self):
        manifest = json.loads((PACK / 'manifest.json').read_text())
        entry = catalog.open_images_tracking_entry()
        tracked = json.loads((ROOT / 'config/development/verified-source-license-catalog.json').read_text())
        self.assertEqual([item for item in tracked['entries'] if item['id'] == entry['id']], [entry])
        self.assertEqual(entry['allowedProcessingPurposes'], ['vision.track'])
        self.assertEqual(entry['preparedArtifactSha256'], manifest['files']['video.mp4'])
        self.assertEqual(entry['upstreamAssetSha256'], hashlib.sha256((SOURCE / '268f2cec5f170637.jpg').read_bytes()).hexdigest())
        self.assertIn('Otwarte Klatki', entry['requiredAttribution'])
        self.assertIn('CC BY 2.0', entry['requiredAttribution'])
        self.assertIn('Resized and translated', entry['requiredAttribution'])
        self.assertFalse(entry['requiresHumanConsent'])

    def test_gold_boxes_follow_source_transform(self):
        manifest = json.loads((PACK / 'manifest.json').read_text())
        source = json.loads((SOURCE / 'manifest.json').read_text())
        sample = next(item for item in source['samples'] if item['imageId'] == manifest['source']['imageId'])
        geometry = manifest['geometry']
        gold = json.loads((PACK / 'gold.json').read_text())
        self.assertEqual(geometry['timeBase'], '1/1000')
        self.assertEqual(len(gold), len(geometry['framePtsMs']))
        for boxes, (x, y) in zip(gold, geometry['translationsPx'], strict=True):
            for box, source_box in zip(boxes, sample['boxes'], strict=True):
                left, top, right, bottom = source_box['xyxy']
                self.assertEqual(box, [x + left * geometry['scaledWidth'], y + top * geometry['scaledHeight'],
                                       x + right * geometry['scaledWidth'], y + bottom * geometry['scaledHeight']])


if __name__ == '__main__':
    unittest.main()
