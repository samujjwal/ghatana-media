import importlib.util
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import call, patch

SPEC = importlib.util.spec_from_file_location('openslr_asr', Path(__file__).with_name('evaluate-openslr-asr.py'))
ASR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASR)


class OpenSlrDiagnosticTest(unittest.TestCase):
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
