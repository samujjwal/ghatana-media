import importlib.util
import json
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

    def test_recorded_result_matches_frozen_annotations_and_thresholds(self):
        manifest = evaluation.validate_pack(evaluation.HELD_OUT)
        result = json.loads((evaluation.HELD_OUT / 'result-cpu.json').read_text())
        self.assertEqual(result['manifestSha256'], evaluation.HELD_OUT_MANIFEST_SHA)
        self.assertEqual(result['licenseEvidenceSha256'], evaluation.HELD_OUT_LICENSE_SHA)
        self.assertEqual(result['model'], manifest['model'])
        self.assertEqual(len(result['samples']), len(manifest['samples']))
        totals = dict.fromkeys(('truePositive', 'falsePositive', 'falseNegative', 'ignoredPrediction'), 0)
        for sample, observed in zip(manifest['samples'], result['samples']):
            self.assertEqual((sample['imageId'], sample['targetLabel']), (observed['imageId'], observed['targetLabel']))
            counts = evaluation.score(sample['boxes'], observed['targetPredictions'], manifest['evaluation']['iouThreshold'])
            self.assertEqual(counts, {k: observed[k] for k in totals})
            for key in totals:
                totals[key] += counts[key]
        self.assertEqual(totals, result['counts'])
        precision = totals['truePositive'] / (totals['truePositive'] + totals['falsePositive'])
        recall = totals['truePositive'] / (totals['truePositive'] + totals['falseNegative'])
        self.assertEqual((precision, recall), (result['microPrecision'], result['microRecall']))
        policy = manifest['evaluation']
        self.assertEqual(result['developmentThresholdsMet'], precision >= policy['minimumMicroPrecision']
                         and recall >= policy['minimumMicroRecall'])
        self.assertEqual(result['qualification'], 'HELD_OUT_DEV_ONLY_NOT_PRODUCTION_QUALIFICATION')


if __name__ == '__main__':
    unittest.main()
