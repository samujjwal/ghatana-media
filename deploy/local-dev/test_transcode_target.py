import pathlib
import shutil
import subprocess
import unittest
from unittest.mock import patch

import transcode_target as target


class TranscodeTargetTest(unittest.TestCase):
    def test_fixture_and_schema_are_stable(self):
        self.assertEqual(target.fixture(), target.fixture())
        self.assertRegex(target.target_schema(), r"^sha256:[0-9a-f]{64}$")
        self.assertEqual(target.digest(target.canonical({"b": 2, "a": 1})),
                         target.digest(target.canonical({"a": 1, "b": 2})))

    def test_unbound_destination_cannot_issue_decisions(self):
        with self.assertRaises(target.stack.StackError):
            target.provision_decisions(pathlib.Path("/unused"), pathlib.Path("/unused"),
                                       {"configurationDigest": "sha256:one", "outputDigest": "sha256:two"},
                                       {"configurationDigest": "sha256:other"})

    def test_database_binding_rejects_other_hosts(self):
        with patch.object(target.stack, "_env_values", return_value={"MEDIA_DB_URL": "jdbc:postgresql://elsewhere/media"}):
            with self.assertRaises(target.stack.StackError):
                target.database_name(pathlib.Path("/unused"))

    @unittest.skipUnless(shutil.which("ffmpeg") and target.ctypes.util.find_library("sndfile"),
                         "FFmpeg and independent libsndfile decoder required")
    def test_real_decode_and_reject_corruption(self):
        result = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", "pipe:0", "-vn",
                                 "-map_metadata", "-1", "-ac", "1", "-ar", "8000", "-fflags", "+bitexact",
                                 "-flags:a", "+bitexact", "-f", "flac", "pipe:1"],
                                input=target.fixture(), capture_output=True, check=True, timeout=30)
        decoded = target.independently_decode(result.stdout)
        self.assertEqual((decoded["frames"], decoded["sampleRateHz"], decoded["channels"]), (8000, 8000, 1))
        self.assertGreater(decoded["referenceCorrelation"], 0.98)
        with self.assertRaises(target.stack.StackError):
            target.independently_decode(b"not a FLAC file")


if __name__ == "__main__":
    unittest.main()
