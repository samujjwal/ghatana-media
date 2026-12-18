import importlib.util
import json
from pathlib import Path
import unittest
from unittest.mock import patch
import subprocess
import tempfile
import zipfile

SPEC = importlib.util.spec_from_file_location('buzzasr_pilot', Path(__file__).with_name('evaluate-buzzasr-nepali-pilot.py'))
PILOT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PILOT)
FULL_SPEC = importlib.util.spec_from_file_location('buzzasr_development', Path(__file__).with_name('evaluate-buzzasr-nepali-development.py'))
FULL = importlib.util.module_from_spec(FULL_SPEC)
FULL_SPEC.loader.exec_module(FULL)


class BuzzAsrPilotTest(unittest.TestCase):
    def test_recorded_evaluation_checks_pins_metrics_and_scope_without_decoding(self):
        with patch.object(FULL, 'decode_batch', side_effect=AssertionError('unexpected inference')):
            result = FULL.check_recorded_evaluation()
            self.assertFalse(result['inferenceExecuted'])
            self.assertFalse(result['productionEligible'])
            self.assertEqual(result['wer'], 140 / 294)
            self.assertTrue(result['provisionalWerGateMet'])
            self.assertGreater(result['werConfidence95']['upper'], result['provisionalWerMax'])

    def test_recorded_evaluation_rejects_drift_without_falling_back_to_inference(self):
        report = json.loads(FULL.EVALUATION_RESULT.read_text())
        with tempfile.TemporaryDirectory() as root, patch.object(FULL, 'EVALUATION_RESULT', Path(root) / 'report.json'):
            FULL.EVALUATION_RESULT.write_text(json.dumps(report, indent=2))
            self.assertEqual(FULL.check_recorded_evaluation()['clipCount'], 100)
            with patch.dict(FULL.ASR.PINS, {'ne': {'sha256': '0' * 64}}):
                with self.assertRaisesRegex(FULL.ASR.DiagnosticError, 'binding mismatch'):
                    FULL.check_recorded_evaluation()
            for change in ({'productionEligible': True}, {'modelSha256': '0' * 64},
                           {'runtime': {}}, {'sourceTrainingOverlap': 'NONE'},
                           {'results': {'ne': {**report['results']['ne'], 'wordErrors': 0}}},
                           {'results': {'ne': {**report['results']['ne'], 'werConfidence95': {}}}}):
                FULL.EVALUATION_RESULT.write_text(json.dumps({**report, **change}))
                with self.assertRaises(FULL.ASR.DiagnosticError):
                    FULL.check_recorded_evaluation()

    def test_decoder_requires_observed_eos_in_final_attempt(self):
        tracker = PILOT.DecoderEosTracker(42, 3)
        with self.assertRaisesRegex(PILOT.ASR.DiagnosticError, 'did not emit EOS'):
            tracker.require_ended()
        tracker.observe(42, 5)
        tracker.require_ended()
        # A retry supersedes the prior attempt's EOS, even if it stops early.
        tracker.observe(17, 5)
        with self.assertRaisesRegex(PILOT.ASR.DiagnosticError, 'did not emit EOS'):
            tracker.require_ended()
        tracker.observe(18, 6)
        tracker.observe(42, 7)
        with self.assertRaisesRegex(PILOT.ASR.DiagnosticError, 'before limit'):
            tracker.require_ended()
        for invalid in (None, -1, True):
            with self.subTest(invalid=invalid), self.assertRaises(PILOT.ASR.DiagnosticError):
                PILOT.DecoderEosTracker(invalid, 3)

    def test_reserved_profile_pins_prior_results_and_rejects_tuning(self):
        profile = json.loads(FULL.RESERVED_PROFILE.read_text())
        self.assertEqual(FULL.validate_reserved_profile(profile)['revision'],
                         '4741c1bb6d270f2a67d8da91ac4df19bc75b777c')
        for key, value in [('selectionTuning', True), ('untouchedHoldoutUsed', True),
                           ('provisionalWerMax', 0.6), ('developmentResultSha256', '0' * 64)]:
            with self.subTest(key=key), self.assertRaises(FULL.ASR.DiagnosticError):
                FULL.validate_reserved_profile({**profile, key: value})

    def test_reserved_selection_excludes_both_prior_speaker_sets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            index = root / 'index.tsv'
            index.write_text(''.join(f'clip{i}\tspeaker{i // 2}\treference {i}\n' for i in range(1000)))
            archives = []
            for name, order in [('forward', range(1000)), ('reverse', reversed(range(1000)))]:
                archive = root / (name + '.zip')
                with zipfile.ZipFile(archive, 'w') as output:
                    for i in order:
                        output.writestr(f'clip{i}.flac', b'fixture')
                archives.append(archive)
            selected, historical, development = FULL.reserved_selection(archives[0], index)
            reversed_selected, _, _ = FULL.reserved_selection(archives[1], index)
            self.assertEqual(selected, reversed_selected)
            self.assertEqual(len(selected), 100)
            self.assertFalse({r[1] for r in selected} & {r[1] for r in historical + development})
            self.assertFalse({r[0] for r in selected} & {r[0] for r in historical + development})

    def test_evaluation_is_frozen_separately_and_excludes_all_prior_speakers(self):
        profile = json.loads(FULL.EVALUATION_PROFILE.read_text())
        FULL.validate_evaluation_profile(profile)
        for key, value in [('selectionTuning', True), ('productionEligible', True),
                           ('provisionalWerMax', .6), ('reservedResultSha256', '0' * 64)]:
            with self.subTest(key=key), self.assertRaises(FULL.ASR.DiagnosticError):
                FULL.validate_evaluation_profile({**profile, key: value})
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            index = root / 'index.tsv'
            index.write_text(''.join(f'clip{i}\tspeaker{i // 2}\treference {i}\n' for i in range(1500)))
            archives = []
            for name, order in [('forward', range(1500)), ('reverse', reversed(range(1500)))]:
                archive = root / (name + '.zip')
                with zipfile.ZipFile(archive, 'w') as output:
                    for i in order:
                        output.writestr(f'clip{i}.flac', b'fixture')
                archives.append(archive)
            selected, reserved, historical, development = FULL.evaluation_selection(archives[0], index)
            reversed_selected, *_ = FULL.evaluation_selection(archives[1], index)
            self.assertEqual(selected, reversed_selected)
            self.assertEqual(len(selected), 100)
            self.assertFalse({r[1] for r in selected} & {r[1] for r in reserved + historical + development})

    def test_full_profile_pins_prerequisites_and_rejects_holdout(self):
        profile = json.loads(FULL.PROFILE.read_text())
        self.assertEqual(FULL.validate_profile(profile)['revision'], '4741c1bb6d270f2a67d8da91ac4df19bc75b777c')
        profile['untouchedHoldoutUsed'] = True
        with self.assertRaises(FULL.ASR.DiagnosticError):
            FULL.validate_profile(profile)

    def test_full_batch_timeout_counts_every_clip_as_failure(self):
        with patch.object(FULL.subprocess, 'run', side_effect=subprocess.TimeoutExpired('worker', 360)):
            output, timeouts, failures = FULL.decode_batch(Path('/model'), {}, [Path('/a')] * 4, Path('/work'), 360)
        self.assertEqual(output, [''] * 4)
        self.assertEqual((timeouts, failures), (4, 0))

    def test_frozen_prefix_and_holdout_guards(self):
        profile = json.loads(PILOT.PROFILE.read_text())
        rows = [(str(i), str(i), 'synthetic reference', str(i)) for i in range(PILOT.ASR.CLIPS)]
        profile['sourceSelectionSha256'] = PILOT.selection_digest(rows)
        profile['pilotSelectionSha256'] = PILOT.selection_digest(rows[4:8])
        self.assertEqual(PILOT.select_pilot(profile, rows), rows[4:8])
        with self.assertRaises(PILOT.ASR.DiagnosticError):
            PILOT.select_pilot(profile, list(reversed(rows)))
        profile['untouchedHoldoutUsed'] = True
        with self.assertRaises(PILOT.ASR.DiagnosticError):
            PILOT.select_pilot(profile, rows)

    def test_published_model_and_runtime_are_pinned(self):
        profile = json.loads(PILOT.PROFILE.read_text())
        self.assertEqual(profile['revision'], '4741c1bb6d270f2a67d8da91ac4df19bc75b777c')
        self.assertEqual(profile['files']['model.safetensors'],
                         '1b3c4dfd95b60b66cb0a35726f05c82df3600f9e4a991c56ee7aafee6979b688')
        self.assertEqual(profile['license'], 'MIT')
        self.assertEqual(profile['provisionalWerMax'], 0.55)

    def test_scoring_uses_shared_word_and_character_metrics(self):
        rows = [('a', 'speaker-a', 'one two', ''), ('b', 'speaker-b', 'three', '')]
        result = PILOT.score(rows, ['one two', ''])
        self.assertEqual(result['wordErrors'], 1)
        self.assertEqual(result['referenceWords'], 3)
        self.assertIn('werConfidence95', result)


if __name__ == '__main__':
    unittest.main()
