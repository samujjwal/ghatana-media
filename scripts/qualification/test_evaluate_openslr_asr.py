import importlib.util
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('openslr_asr', Path(__file__).with_name('evaluate-openslr-asr.py'))
ASR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASR)


class OpenSlrDiagnosticTest(unittest.TestCase):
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
