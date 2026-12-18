import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('kokoro_spanish_dev', Path(__file__).with_name('compare-kokoro-spanish-dev.py'))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class KokoroSpanishDevelopmentTest(unittest.TestCase):
    def test_text_is_distinct_from_historical_roundtrip(self):
        evidence = json.loads((MODULE.ROOT / 'docs/development/evidence/media-dev-es-roundtrip-2026-11-15.json').read_text())
        historical = {row['text'] for row in evidence['sentences']}
        self.assertEqual(len(set(MODULE.SENTENCES)), len(MODULE.SENTENCES))
        self.assertTrue(historical.isdisjoint(MODULE.SENTENCES))
        self.assertEqual(set(MODULE.MODELS), {'tiny', 'small'})

    def test_pin_rejects_changed_and_symlinked_files(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'test'
            path.write_bytes(b'original')
            pin = MODULE.sha256(path)
            MODULE.require_pin(path, pin)
            link = Path(directory) / 'link'
            link.symlink_to(path)
            with self.assertRaises(ValueError):
                MODULE.require_pin(link, pin)
            path.write_bytes(b'changed')
            with self.assertRaises(ValueError):
                MODULE.require_pin(path, pin)


if __name__ == '__main__':
    unittest.main()
