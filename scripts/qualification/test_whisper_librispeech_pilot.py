import importlib.util
import io
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import hashlib
import wave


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
    def test_balanced_selection_uses_two_clips_per_distinct_speaker(self):
        members = []
        for speaker in ("10", "20", "30"):
            base = f"LibriSpeech/test-clean/{speaker}/40/{speaker}-40"
            members.extend([(f"{base}-0001.flac", b"one"),
                            (f"{base}.trans.txt", f"{speaker}-40-0000 ZERO\n{speaker}-40-0001 ONE\n".encode()),
                            (f"{base}-0000.flac", b"zero"), (f"{base}-0002.flac", b"extra")])
        with tempfile.TemporaryDirectory() as tmp:
            selected = PILOT.select_speaker_balanced_clips(archive(members), Path(tmp), 3)
            self.assertEqual(len(selected), 6)
            self.assertEqual([clip.split("-")[0] for clip, *_ in selected], ["10", "10", "20", "20", "30", "30"])
            self.assertEqual([row[3] for row in selected], ["ONE", "ZERO"] * 3)
            self.assertEqual([row[1].name for row in selected], [f"{i:03}.flac" for i in range(6)])

    def test_balanced_selection_rejects_incomplete_or_repeated_audio(self):
        base = "LibriSpeech/test-clean/10/20/10-20"
        for members in ([(f"{base}-0001.flac", b"one")],
                        [(f"{base}-0001.flac", b"one"), (f"{base}-0001.flac", b"again")]):
            with self.subTest(members=len(members)), tempfile.TemporaryDirectory() as tmp, self.assertRaises(ValueError):
                PILOT.select_speaker_balanced_clips(archive(members), Path(tmp), 1)

    def test_balanced_reference_can_precede_first_audio_for_speaker(self):
        base = "LibriSpeech/test-clean/10/20/10-20"
        source = archive([(f"{base}.trans.txt", b"10-20-0000 ZERO\n10-20-0001 ONE\n"),
                          (f"{base}-0000.flac", b"zero"), (f"{base}-0001.flac", b"one")])
        with tempfile.TemporaryDirectory() as tmp:
            selected = PILOT.select_speaker_balanced_clips(source, Path(tmp), 1)
            self.assertEqual([row[3] for row in selected], ["ZERO", "ONE"])

    def test_archive_requires_both_pins_and_rejects_symlinks(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "archive.gz"
            data = archive([]).getvalue()
            path.write_bytes(data)
            link = Path(tmp) / "link.gz"
            link.symlink_to(path)
            with self.assertRaises(OSError), PILOT.pinned_archive(link):
                pass
            with self.assertRaises(ValueError), PILOT.pinned_archive(path):
                pass
            sha = hashlib.sha256(data).hexdigest()
            md5 = hashlib.md5(data, usedforsecurity=False).hexdigest()
            with patch.object(PILOT, "ARCHIVE_SHA256", sha), patch.object(PILOT, "ARCHIVE_MD5", md5):
                with PILOT.pinned_archive(path) as stream:
                    self.assertEqual(stream.read(), data)
            with patch.object(PILOT, "ARCHIVE_SHA256", sha), self.assertRaises(ValueError), PILOT.pinned_archive(path):
                pass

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

    def test_pcm_duration_requires_expected_format(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "audio.wav"
            with wave.open(str(path), "wb") as audio:
                audio.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
                audio.writeframes(bytes(16000 * 2))
            self.assertEqual(PILOT.pcm_seconds(path), 1)
            with wave.open(str(path), "wb") as audio:
                audio.setparams((2, 2, 16000, 0, "NONE", "not compressed"))
                audio.writeframes(bytes(16000 * 2))
            with self.assertRaises(ValueError):
                PILOT.pcm_seconds(path)


if __name__ == "__main__":
    unittest.main()
