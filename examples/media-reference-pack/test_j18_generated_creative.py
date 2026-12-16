import hashlib
import json
from pathlib import Path
import struct
import unittest
import wave

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / "examples/media-reference-pack/j18-generated-creative-v1"


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class J18GeneratedCreativeTest(unittest.TestCase):
    def test_exact_sources_and_truthful_authorship(self):
        manifest = json.loads((PACK / "manifest.json").read_text())
        self.assertEqual(manifest["scope"], "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE")
        self.assertIs(manifest["ownerAuthored"], False)
        self.assertIs(manifest["satisfiesPxd299OwnerOverlay"], False)
        self.assertEqual(sha(PACK.parent / manifest["generator"]["path"]), manifest["generator"]["sha256"])
        self.assertEqual(sha(ROOT / manifest["sourcePack"]["path"]), manifest["sourcePack"]["sha256"])
        self.assertIs(manifest["voice"]["cloning"], False)
        self.assertEqual(manifest["voice"]["spdxLicense"], "Apache-2.0")
        for file in manifest["files"]:
            path = PACK / file["path"]
            self.assertEqual(path.stat().st_size, file["sizeBytes"])
            self.assertEqual(sha(path), file["sha256"])

    def test_graphic_and_pcm_clock(self):
        manifest = json.loads((PACK / "manifest.json").read_text())
        png = (PACK / "generated-credit.png").read_bytes()
        self.assertEqual(png[:8], b"\x89PNG\r\n\x1a\n")
        self.assertEqual(struct.unpack(">II", png[16:24]), (600, 68))
        self.assertEqual(png[25], 6)
        with wave.open(str(PACK / "stock-narration.wav"), "rb") as audio:
            self.assertEqual((audio.getnchannels(), audio.getsampwidth(), audio.getframerate()), (1, 2, 24000))
            self.assertEqual(audio.getnframes(), manifest["clock"]["sampleFrames"])
            pcm = audio.readframes(audio.getnframes())
        interval = manifest["speechInterval"]
        start, end = interval["startSample"], interval["endSampleExclusive"]
        self.assertTrue(0 < start < end <= 24000 * 8)
        self.assertFalse(any(pcm[:start * 2]))
        self.assertTrue(any(pcm[start * 2:end * 2]))
        self.assertFalse(any(pcm[end * 2:]))


if __name__ == "__main__":
    unittest.main()
