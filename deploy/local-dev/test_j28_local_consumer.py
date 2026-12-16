import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

import j28_local_consumer as consumer


class J28LocalConsumerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.state = Path(self.temp.name)
        self.target = "sha256:" + "a" * 64
        (self.state / "target.json").write_text(json.dumps({"targetBindingRef": self.target}))
        self.content = b"\x00\x00\x00\x10ftypmp42test"
        self.report = {"schema": "media.dev.spatial-conversion-report.v1", "target": self.target,
                       "destination": "media-local-private-download", "artifactId": "export",
                       "artifactVersionId": "version", "sourceArtifactId": "source", "sourceVersionId": "source-version",
                       "sourceSha256": "b" * 64, "sha256": hashlib.sha256(self.content).hexdigest(),
                       "sizeBytes": len(self.content), "projection": "EQUIRECTANGULAR", "stereoMode": "MONO",
                       "lossyFeatures": [], "unsupportedRequestedFeatures": [], "videoPacketSha256": "c" * 64,
                       "sourceLicense": "CC0-1.0", "sourceOrigin": "ORIGINAL_PROGRAMMATIC_SPHERE",
                       "frames": 20, "width": 640, "height": 320}

    def test_readback_and_replay(self):
        with self.assertRaisesRegex(ValueError, "missing"):
            consumer.receive(self.state, self.report, self.content, readback=True)
        receipt = consumer.receive(self.state, self.report, self.content)
        self.assertEqual(consumer.receive(self.state, self.report, self.content, readback=True), receipt)
        self.assertEqual(consumer.receive(self.state, self.report, self.content), receipt)
        with zipfile.ZipFile(self.state / "j28-consumer" / (receipt["packageKey"] + ".zip")) as package:
            self.assertEqual(package.read("spatial.mp4"), self.content)
            self.assertEqual(json.loads(package.read("conversion-report.json")), self.report)

    def test_rejects_wrong_target_bytes_and_changed_report(self):
        for key, value in (("target", "other"), ("sha256", "0" * 64), ("stereoMode", "STEREO"),
                           ("lossyFeatures", ["audio"])):
            with self.subTest(key=key), self.assertRaises(ValueError):
                consumer.receive(self.state, {**self.report, key: value}, self.content)
        consumer.receive(self.state, self.report, self.content)
        with self.assertRaisesRegex(ValueError, "differs"):
            consumer.receive(self.state, {**self.report, "timeBase": "other"}, self.content)


if __name__ == "__main__":
    unittest.main()
