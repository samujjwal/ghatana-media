import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import open_images_license

SPEC = importlib.util.spec_from_file_location('vision_evaluation', Path(__file__).with_name('evaluate-open-images-vision-pilot.py'))
evaluation = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(evaluation)


class HeldOutVisionTest(unittest.TestCase):
    def test_frozen_sources_are_distinct_and_licensed(self):
        manifest = evaluation.validate_pack(evaluation.HELD_OUT)
        pilot = evaluation.validate_pack(evaluation.PACK)
        evidence = open_images_license.verify_local(evaluation.HELD_OUT)
        self.assertEqual(len(evidence['records']), 8)
        self.assertEqual(len(manifest['samples']), 8)
        self.assertEqual(manifest['evaluation'], pilot['evaluation'])
        self.assertFalse({s['imageId'] for s in manifest['samples']} & {s['imageId'] for s in pilot['samples']})
        self.assertFalse({s['targetLabel'] for s in manifest['samples']} & {s['targetLabel'] for s in pilot['samples']})

    def test_preflight_rejects_changed_manifest_before_model_load(self):
        with tempfile.TemporaryDirectory() as temporary:
            pack = Path(temporary)
            (pack / 'manifest.json').write_text('{}')
            with patch.object(evaluation, 'HELD_OUT', pack), self.assertRaisesRegex(ValueError, 'HELD_OUT_BINDING_MISMATCH'):
                evaluation.held_out_preflight(Path('/model'))

    def test_preflight_requires_pinned_model_manifest(self):
        with tempfile.TemporaryDirectory() as temporary:
            model = Path(temporary)
            (model / 'ghatana-model-manifest.json').write_text('{}')
            with self.assertRaisesRegex(ValueError, 'HELD_OUT_BINDING_MISMATCH'):
                evaluation.held_out_preflight(model)


if __name__ == '__main__':
    unittest.main()
