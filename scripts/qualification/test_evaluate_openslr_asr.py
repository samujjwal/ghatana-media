import importlib.util
from pathlib import Path
import tempfile
import subprocess
from types import SimpleNamespace
import unittest
from unittest.mock import call, patch

SPEC = importlib.util.spec_from_file_location('openslr_asr', Path(__file__).with_name('evaluate-openslr-asr.py'))
ASR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASR)
PILOT_SPEC = importlib.util.spec_from_file_location('large_v3_pilot', Path(__file__).with_name('evaluate-openslr-large-v3-pilot.py'))
PILOT = importlib.util.module_from_spec(PILOT_SPEC)
PILOT_SPEC.loader.exec_module(PILOT)


class OpenSlrDiagnosticTest(unittest.TestCase):
    def test_large_v3_pilot_requires_frozen_development_prefix(self):
        import json
        profile = json.loads(PILOT.PROFILE.read_text())
        rows = [(str(i), str(i // 2), 'reference', str(i)) for i in range(ASR.CLIPS)]
        profile['sourceSelectionSha256'] = PILOT.selection_digest(rows)
        profile['pilotSelectionSha256'] = PILOT.selection_digest(rows[:4])
        self.assertEqual(PILOT.pilot_selection(profile, rows), rows[:4])
        with self.assertRaises(PILOT.ASR.DiagnosticError):
            # The pilot imports its own evaluator module.
            PILOT.pilot_selection(profile, list(reversed(rows)))

    def test_whisper_batch_pairs_inputs_and_outputs_and_cleans_private_files(self):
        args = SimpleNamespace(whisper_cli=Path('/bin/whisper'), model=Path('/model'), threads=8)
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)

            def prepare(data, args, work, suffix):
                wav = work / (suffix + '.wav')
                wav.write_bytes(data)
                return wav, 1.0

            def run(command, **kwargs):
                inputs = [Path(command[i + 1]) for i, value in enumerate(command) if value == '-f']
                outputs = [Path(command[i + 1]) for i, value in enumerate(command) if value == '-of']
                self.assertEqual([p.read_bytes() for p in inputs], [b'a', b'b'])
                self.assertEqual(kwargs['timeout'], 2 * ASR.DECODER_SECONDS_PER_ITEM)
                for index, output in enumerate(outputs):
                    output.with_suffix('.json').write_text('{"transcription":[{"text":"%d"}]}' % index)

            with patch.object(ASR, 'prepare_wav', side_effect=prepare), patch.object(ASR.subprocess, 'run', side_effect=run):
                result = ASR.whisper_batch([b'a', b'b'], 'ne', args, work)
            self.assertEqual([r[:4] for r in result], [('0', False, False, False), ('1', False, False, False)])
            self.assertEqual(list(work.iterdir()), [])

    def test_whisper_batch_discards_partial_output_on_timeout(self):
        args = SimpleNamespace(whisper_cli=Path('/bin/whisper'), model=Path('/model'), threads=8)
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)

            def prepare(data, args, work, suffix):
                return work / (suffix + '.wav'), 1.0

            def timeout(command, **kwargs):
                output = Path(command[command.index('-of') + 1]).with_suffix('.json')
                output.write_text('{"transcription":[{"text":"partial"}]}')
                raise subprocess.TimeoutExpired(command, kwargs['timeout'])

            with patch.object(ASR, 'prepare_wav', side_effect=prepare), patch.object(ASR.subprocess, 'run', side_effect=timeout):
                result = ASR.whisper_batch([b'a', b'b'], 'ne', args, work)
            self.assertEqual([r[:4] for r in result], [('', True, True, False)] * 2)
            self.assertEqual(list(work.iterdir()), [])
            with self.assertRaises(ASR.DiagnosticError):
                ASR.whisper_batch([b'a'] * (ASR.WHISPER_BATCH_SIZE + 1), 'ne', args, work)

    def test_model_candidates_have_distinct_sha256_pins(self):
        self.assertEqual(ASR.MODEL_PINS['large-v3-turbo'],
                         '1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69')
        self.assertEqual(len(set(ASR.MODEL_PINS.values())), len(ASR.MODEL_PINS))
        for pin in ASR.MODEL_PINS.values():
            self.assertRegex(pin, r'^[0-9a-f]{64}$')

    def test_single_locale_verifies_and_selects_only_its_sources(self):
        en, ne, index = map(Path, ('english', 'nepali', 'index'))
        for locale, expected in (
                ('en', [(en, 'en')]),
                ('ne', [(ne, 'ne'), (index, 'neIndex')]),
                ('both', [(en, 'en'), (ne, 'ne'), (index, 'neIndex')])):
            with self.subTest(locale=locale), \
                    patch.object(ASR, 'verify_source', side_effect=lambda path, pin: pin['sha256']) as verify, \
                    patch.object(ASR, 'english', return_value=['english selection']) as english, \
                    patch.object(ASR, 'nepali', return_value=['nepali selection']) as nepali:
                args = SimpleNamespace(locale=locale, english=en, nepali=ne, index=index)
                hashes, selections = ASR.resolve_sources(args)
                self.assertEqual(verify.call_args_list, [call(path, ASR.PINS[key]) for path, key in expected])
                self.assertEqual(set(hashes), {key for _, key in expected})
                self.assertEqual(set(selections), {'en', 'ne'} if locale == 'both' else {locale})
                self.assertEqual(english.call_count, int(locale in ('en', 'both')))
                self.assertEqual(nepali.call_count, int(locale in ('ne', 'both')))

    def test_missing_unselected_sources_are_allowed_but_selected_sources_are_required(self):
        english_only = SimpleNamespace(locale='en', english=Path('english'), nepali=None, index=None)
        nepali_only = SimpleNamespace(locale='ne', english=None, nepali=Path('nepali'), index=Path('index'))
        with patch.object(ASR, 'verify_source', return_value='digest'), \
                patch.object(ASR, 'english', return_value=[]), patch.object(ASR, 'nepali', return_value=[]):
            self.assertEqual(set(ASR.resolve_sources(english_only)[1]), {'en'})
            self.assertEqual(set(ASR.resolve_sources(nepali_only)[1]), {'ne'})
            english_only.locale = 'both'
            with self.assertRaisesRegex(ASR.DiagnosticError, 'Nepali archive'):
                ASR.resolve_sources(english_only)
            nepali_only.locale = 'both'
            with self.assertRaisesRegex(ASR.DiagnosticError, 'English archive'):
                ASR.resolve_sources(nepali_only)

    def test_selection_is_deterministic_and_speaker_bounded(self):
        rows = [(str(i), str(i // 5), 'reference', str(i)) for i in range(200)]
        selected = ASR.select(rows, 'source')
        self.assertEqual(selected, ASR.select(list(reversed(rows)), 'source'))
        self.assertEqual(len(selected), 100)
        self.assertTrue(all(sum(r[1] == row[1] for r in selected) <= 3 for row in selected))
        with self.assertRaises(ValueError):
            ASR.select(rows[:5], 'source')

    def test_development_selection_excludes_all_historical_speakers(self):
        rows = [(str(i), str(i // 5), 'reference', str(i)) for i in range(1000)]
        historical = ASR.select(rows, 'source')
        development = ASR.select(rows, 'source', 'development-disjoint-v1')
        self.assertEqual(development, ASR.select(list(reversed(rows)), 'source', 'development-disjoint-v1'))
        self.assertFalse({row[1] for row in historical} & {row[1] for row in development})
        self.assertEqual(len(development), 100)
        with self.assertRaises(ValueError):
            ASR.select(rows, 'source', 'unknown')

    def test_speaker_bootstrap_is_reproducible_and_rejects_invalid_counts(self):
        rows = [('a', 1, 10), ('a', 2, 10), ('b', 4, 10)]
        interval = ASR.speaker_bootstrap(rows)
        self.assertEqual(interval, ASR.speaker_bootstrap(rows))
        self.assertLessEqual(interval['lower'], interval['upper'])
        with self.assertRaises(ValueError):
            ASR.speaker_bootstrap([('a', 1, 0)])

    def test_source_pin_rejects_modified_and_linked_files(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / 'source'
            path.write_bytes(b'not the publisher archive')
            pin = {'name': 'source', 'bytes': path.stat().st_size, 'md5': '0' * 32, 'sha256': '0' * 64}
            with self.assertRaises(ValueError):
                ASR.verify_source(path, pin)
            link = Path(root) / 'link'
            link.symlink_to(path)
            with self.assertRaises(ValueError):
                ASR.digest(link)

    def test_invalid_model_output_is_counted_as_failure_without_repair(self):
        self.assertEqual(ASR.decode_prediction(b'{"transcription":[{"text":"hello"}]}'), ('hello', False))
        for data in (b'\xff', b'not JSON', b'{}', b'{"transcription":[{}]}'):
            self.assertEqual(ASR.decode_prediction(data), ('', True))
        with self.assertRaises(ValueError):
            ASR.decode_prediction(b'x' * (2 * 1024 * 1024 + 1))


if __name__ == '__main__':
    unittest.main()
