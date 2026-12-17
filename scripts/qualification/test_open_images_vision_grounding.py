import importlib.util
import json
from pathlib import Path
import unittest

import open_images_license

SPEC = importlib.util.spec_from_file_location(
    'grounding_evaluation', Path(__file__).with_name('evaluate-open-images-vision-grounding.py'))
grounding = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(grounding)
RANKED_SPEC = importlib.util.spec_from_file_location(
    'ranked_evaluation', Path(__file__).with_name('evaluate-open-images-vision-ranked.py'))
ranked = importlib.util.module_from_spec(RANKED_SPEC)
RANKED_SPEC.loader.exec_module(ranked)


class GroundingEvaluationTest(unittest.TestCase):
    def test_frozen_sets_are_licensed_and_disjoint(self):
        seen = set()
        policies = []
        for pack in (grounding.evaluation.PACK, grounding.evaluation.HELD_OUT,
                     grounding.DEVELOPMENT, grounding.HELD_OUT):
            manifest = grounding.evaluation.validate_pack(pack)
            ids = {s['imageId'] for s in manifest['samples']}
            self.assertFalse(seen & ids)
            seen.update(ids)
            if pack in (grounding.DEVELOPMENT, grounding.HELD_OUT):
                stage = 'development' if pack == grounding.DEVELOPMENT else 'heldout'
                self.assertEqual(tuple(grounding.evaluation.digest(pack / f) for f in
                                       ('manifest.json', 'license-admission.json')), grounding.PINS[stage])
                self.assertEqual(len(open_images_license.verify_local(pack)['records']), len(ids))
                policies.append(manifest['evaluation'])
        self.assertEqual(policies[0], policies[1])
        self.assertEqual(policies[0]['minimumMicroPrecision'], 0.5)
        self.assertEqual(policies[0]['minimumMicroRecall'], 0.5)

    def test_empty_predictions_do_not_pass(self):
        samples = [{'truePositive': 0, 'falsePositive': 0, 'falseNegative': 2, 'ignoredPrediction': 0}]
        result = grounding.summarize(samples, {'minimumMicroPrecision': 0.5, 'minimumMicroRecall': 0.5})
        self.assertIsNone(result['microPrecision'])
        self.assertEqual(result['microRecall'], 0)
        self.assertFalse(result['thresholdsMet'])

    def test_location_scores_require_complete_finite_groups(self):
        tokens = ['text', '<loc_1>', '<loc_2>', '<loc_3>', '<loc_4>', 'end']
        self.assertEqual(ranked.box_scores(tokens, [-1, -1, -2, -3, -4, -1], 1), [-2.5])
        with self.assertRaisesRegex(ValueError, 'INCOMPLETE_LOCATION_TOKENS'):
            ranked.box_scores(tokens[:-2] + ['end'], [-1] * 5, 1)
        with self.assertRaisesRegex(ValueError, 'INVALID_TOKEN_SCORE'):
            ranked.box_scores(tokens, [-1, float('nan'), -2, -3, -4, -1], 1)
        with self.assertRaisesRegex(ValueError, 'LOCATION_SCORE_BINDING_MISMATCH'):
            ranked.box_scores(tokens, [-1] * 6, 2)

    def test_cutoff_uses_original_precision_and_recall_floors(self):
        policy = {'iouThreshold': 0.5, 'minimumMicroPrecision': 0.5, 'minimumMicroRecall': 0.5}
        truth = {'xyxy': [0.1, 0.1, 0.3, 0.3], 'group': False, 'inside': False, 'depiction': False}
        manifest = {'evaluation': policy, 'samples': [{'imageId': 'a', 'boxes': [truth]}]}
        predictions = [{'imageId': 'a', 'boxes': [
            {'box': [0.1, 0.1, 0.3, 0.3], 'logScore': -0.2},
            {'box': [0.5, 0.5, 0.8, 0.8], 'logScore': -0.8}]}]
        self.assertEqual(ranked.select_cutoff(manifest, predictions, 0), -0.2)
        self.assertIsNone(ranked.select_cutoff(manifest, predictions, 1))

    def test_recorded_results_recompute_from_frozen_annotations(self):
        development_result = grounding.DEVELOPMENT / 'result-cpu.json'
        self.assertTrue(development_result.exists())
        stages = [('development', grounding.DEVELOPMENT)]
        dev = json.loads(development_result.read_text())
        if dev['selectedMode'] == 'query':
            stages.append(('heldout', grounding.HELD_OUT))
        for stage, pack in stages:
            result = json.loads((pack / 'result-cpu.json').read_text())
            manifest = json.loads((pack / 'manifest.json').read_text())
            self.assertEqual(result['stage'], stage)
            self.assertEqual(result['runnerSha256'], grounding.evaluation.digest(Path(grounding.__file__)))
            self.assertEqual(result['manifestSha256'], grounding.PINS[stage][0])
            for measurement in result['measurements'].values():
                self.assertEqual(len(measurement['samples']), len(manifest['samples']))
                rescored = []
                for source, sample in zip(manifest['samples'], measurement['samples']):
                    self.assertEqual(source['imageId'], sample['imageId'])
                    counts = grounding.evaluation.score(source['boxes'], sample['predictions'],
                                                        manifest['evaluation']['iouThreshold'])
                    self.assertEqual(counts, {key: sample[key] for key in counts})
                    rescored.append(counts)
                self.assertEqual(grounding.summarize(rescored, manifest['evaluation']),
                                 {key: value for key, value in measurement.items() if key != 'samples'})
        query, generic = dev['measurements']['query'], dev['measurements']['generic']
        expected = 'query' if query['thresholdsMet'] and query['microRecall'] > (generic['microRecall'] or 0) else None
        self.assertEqual(dev['selectedMode'], expected)

    def test_recorded_ranking_selection_recomputes(self):
        result = json.loads((grounding.DEVELOPMENT / 'ranked-result-cpu.json').read_text())
        baseline = json.loads((grounding.DEVELOPMENT / 'result-cpu.json').read_text())
        manifest = json.loads((grounding.DEVELOPMENT / 'manifest.json').read_text())
        self.assertEqual(result['runnerSha256'], grounding.evaluation.digest(Path(ranked.__file__)))
        self.assertEqual(result['manifestSha256'], grounding.PINS['development'][0])
        self.assertEqual([p['imageId'] for p in result['predictions']],
                         [s['imageId'] for s in manifest['samples']])
        cutoff = ranked.select_cutoff(manifest, result['predictions'],
                                      baseline['measurements']['generic']['microRecall'] or 0)
        self.assertEqual(result['selectedCutoff'], cutoff)
        self.assertEqual(result['measurements'],
                         ranked.measure(manifest, result['predictions'], cutoff) if cutoff is not None else None)
        if cutoff is None:
            self.assertFalse((grounding.HELD_OUT / 'ranked-result-cpu.json').exists())


if __name__ == '__main__':
    unittest.main()
