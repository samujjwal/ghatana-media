import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import export_whisper_small as exporter

SPEC = importlib.util.spec_from_file_location('spanish_dev', Path(__file__).with_name('compare-whisper-spanish-dev.py'))
DEV = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DEV)


class SpanishDevelopmentTest(unittest.TestCase):
    def test_selection_is_deterministic_and_excludes_reserved_speakers_and_text(self):
        rows = [f'arm_{speaker:05}_{clip:011}\tFrase de prueba {speaker}-{clip}'
                for speaker in range(100) for clip in range(4)]
        selected = DEV.select('\n'.join(rows))
        self.assertEqual(selected, DEV.select('\n'.join(reversed(rows))))
        self.assertEqual(len(selected), DEV.COUNT)
        for key, text in selected:
            self.assertEqual(DEV.partition('slr61-speaker\0' + key.rsplit('_', 1)[0]), 0)
            self.assertEqual(DEV.partition('slr61-text\0' + DEV.normalize(text)), 0)
        speakers = [key.rsplit('_', 1)[0] for key, _ in selected]
        self.assertTrue(all(speakers.count(speaker) <= 4 for speaker in speakers))

    def test_invalid_or_duplicate_index_fails(self):
        for index in ('invalid', 'arm_00001_00000000001\t',
                      'arm_00001_00000000001\tHola\narm_00001_00000000001\tHola'):
            with self.subTest(index=index), self.assertRaises(ValueError):
                DEV.select(index)

    def test_scoring_preserves_accents_and_counts_missing_words(self):
        self.assertEqual(DEV.score('¡Mañana, sí!', 'mañana sí'), (0, 2))
        self.assertEqual(DEV.score('Mañana sí', 'Manana sí'), (1, 2))
        self.assertEqual(DEV.score('Mañana sí', ''), (2, 2))
        with self.assertRaises(ValueError):
            DEV.score('!!!', '')

    def test_small_cache_is_pinned_and_never_overwritten(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(exporter.subprocess, 'run') as run:
            root = Path(directory)
            (root / 'ggml-small.bin').write_bytes(b'wrong')
            with self.assertRaises(ValueError):
                exporter.export(None, None, None, root)
            self.assertEqual((root / 'ggml-small.bin').read_bytes(), b'wrong')
            run.assert_not_called()


if __name__ == '__main__':
    unittest.main()
