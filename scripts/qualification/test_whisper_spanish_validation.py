import importlib.util
import io
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import wave
import zipfile

spec = importlib.util.spec_from_file_location(
    'spanish_validation', Path(__file__).with_name('evaluate-whisper-spanish-validation.py'))
VALIDATION = importlib.util.module_from_spec(spec)
spec.loader.exec_module(VALIDATION)


class SpanishValidationTest(unittest.TestCase):
    def test_selection_is_disjoint_from_development_and_order_independent(self):
        config = VALIDATION.config()
        rows = [f'arm_{group:05}_{clip:011}\tFrase número {group} {clip}'
                for group in range(300) for clip in range(8)]
        index = '\n'.join(rows)
        selected = VALIDATION.select(index, config)
        self.assertEqual(selected, VALIDATION.select('\n'.join(reversed(rows)), config))
        self.assertEqual(len(selected), 24)
        dev = VALIDATION.DEV.select(index)
        self.assertFalse({key for key, _, _ in selected} & {key for key, _ in dev})
        for key, group, text in selected:
            self.assertEqual(VALIDATION.DEV.partition('slr61-speaker\0' + group), 1)
            self.assertEqual(VALIDATION.DEV.partition('slr61-text\0' + VALIDATION.DEV.normalize(text)), 1)
        self.assertTrue(all(sum(group == other for _, other, _ in selected) <= 4 for _, group, _ in selected))

    def test_invalid_and_duplicate_index_refused(self):
        for index in ('bad', 'arm_00001_00000000001\tHola\narm_00001_00000000001\tHola'):
            with self.assertRaises(ValueError):
                VALIDATION.select(index, VALIDATION.config())

    def test_frozen_attempt_cannot_be_repeated_after_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            record = {'selectionSha256': 'a' * 64, 'configSha256': 'b' * 64}
            config = {'profileId': 'test'}
            with patch.object(VALIDATION, 'STATE', state), \
                    patch.object(VALIDATION, 'prepare', return_value=(config, ['clip'], record)), \
                    patch.object(VALIDATION, 'infer', side_effect=RuntimeError('interrupted')) as infer:
                with self.assertRaises(ValueError):
                    VALIDATION.execute(SimpleNamespace(action='run'))
                VALIDATION.execute(SimpleNamespace(action='freeze'))
                with self.assertRaises(RuntimeError):
                    VALIDATION.execute(SimpleNamespace(action='run'))
                with self.assertRaises(FileExistsError):
                    VALIDATION.execute(SimpleNamespace(action='run'))
                infer.assert_called_once()
                self.assertTrue((state / (VALIDATION.PREFIX + '-attempt.v1.json')).is_file())

    def test_changed_frozen_selection_is_refused_before_attempt(self):
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(VALIDATION, 'STATE', Path(directory)), \
                    patch.object(VALIDATION, 'prepare', return_value=({'profileId': 'test'}, ['clip'], {'selectionSha256': 'one'})) as prepare, \
                    patch.object(VALIDATION, 'infer') as infer:
                VALIDATION.execute(SimpleNamespace(action='freeze'))
                prepare.return_value = ({'profileId': 'test'}, ['other'], {'selectionSha256': 'two'})
                with self.assertRaises(ValueError):
                    VALIDATION.execute(SimpleNamespace(action='run'))
                infer.assert_not_called()

    def test_decoder_failure_remains_in_denominator(self):
        wav = io.BytesIO()
        with wave.open(wav, 'wb') as out:
            out.setnchannels(1)
            out.setsampwidth(2)
            out.setframerate(16000)
            out.writeframes(b'\x01\x00' * 100)
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / 'source.zip'
            with zipfile.ZipFile(archive, 'w') as out:
                out.writestr('a.wav', wav.getvalue())
                out.writestr('b.wav', wav.getvalue())
            calls = 0
            def run(command, **kwargs):
                nonlocal calls
                if command[0] == 'ffmpeg':
                    shutil.copyfile(command[command.index('-i') + 1], command[-1])
                else:
                    calls += 1
                    if calls == 2:
                        raise subprocess.CalledProcessError(1, command)
                    Path(command[command.index('-of') + 1] + '.json').write_text(
                        json.dumps({'transcription': [{'text': 'Hola mundo'}]}))
            args = SimpleNamespace(archive=archive, ffmpeg='ffmpeg', cli='cli', model='model')
            c = VALIDATION.config()
            with patch.object(VALIDATION.subprocess, 'run', side_effect=run):
                result = VALIDATION.infer(args, c, [('a', 'group', 'Hola mundo'), ('b', 'group', 'Hola mundo')])
            self.assertEqual(result['referenceWords'], 4)
            self.assertEqual(result['wordErrors'], 2)
            self.assertEqual(result['wer'], .5)
            self.assertEqual(result['decoderFailures'], 1)
            self.assertEqual(result['emptyOutputs'], 1)


if __name__ == '__main__':
    unittest.main()
