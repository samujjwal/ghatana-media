import importlib.util
import io
from pathlib import Path
import tarfile
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location("pilot", Path(__file__).with_name("whisper-librispeech-pilot.py"))
PILOT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PILOT)


def archive(members):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:gz") as tar:
        for name, content in members:
            entry = tarfile.TarInfo(name)
            entry.size = len(content)
            tar.addfile(entry, io.BytesIO(content))
    output.seek(0)
    return output


class PilotSelectionTest(unittest.TestCase):
    def test_transcript_may_precede_audio_and_paths_are_generated(self):
        base = "LibriSpeech/test-clean/10/20/10-20"
        source = archive([
            (f"{base}-0001.flac", b"first"),
            (f"{base}.trans.txt", b"10-20-0000 ZERO\n10-20-0001 ONE\n"),
            (f"{base}-0000.flac", b"second"),
        ])
        with tempfile.TemporaryDirectory() as tmp:
            selected = PILOT.select_clips(source, Path(tmp), 2)
            self.assertEqual([x[0] for x in selected], ["10-20-0001", "10-20-0000"])
            self.assertEqual([x[3] for x in selected], ["ONE", "ZERO"])
            self.assertEqual([x[1].name for x in selected], ["000.flac", "001.flac"])

    def test_missing_reference_and_wrong_chapter_fail(self):
        source = archive([
            ("LibriSpeech/test-clean/10/20/10-20-0000.flac", b"audio"),
            ("LibriSpeech/test-clean/10/21/10-21.trans.txt", b"10-20-0000 WRONG\n"),
        ])
        with tempfile.TemporaryDirectory() as tmp, self.assertRaises(ValueError):
            PILOT.select_clips(source, Path(tmp), 1)

    def test_changed_cached_prefix_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp) / "prefix"
            prefix.write_bytes(b"untrusted")
            with self.assertRaises(ValueError):
                PILOT.publisher_prefix(prefix)

    def test_normalization(self):
        self.assertEqual(PILOT.normalize_english("  Don't,  STOP!\nNow. "), "don't stop now")


if __name__ == "__main__":
    unittest.main()
