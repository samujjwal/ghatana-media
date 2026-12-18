import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("capture_video_target", HERE / "capture-video-target.py")
target = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(target)


class CaptureVideoTargetTest(unittest.TestCase):
    def setUp(self):
        self.owner = {"principalId": "owner", "workspaceId": "workspace"}
        self.measured = {"sha256": "a" * 64, "metadata": {"scope": "DEV_ONLY", "sourceClockId": "clock",
                         "sourceClockEvidenceRef": "sha256:" + "b" * 64}}
        self.record = {"tenant": "media-local", "artifact": "asset", "version": "version",
                       "sha256": "a" * 64, "principal": "owner", "sourceOwner": "owner",
                       "workspace": "workspace", "artifactPrincipal": "owner", "contentType": "video/mp4",
                       "revoked": False, "kind": "ORIGINAL_NONHUMAN", "consent": "NOT_APPLICABLE_HUMAN_CONSENT",
                       "consentId": "", "regions": "local", "retention": "NONE",
                       "pairs": "PAIR_V1:stream:video=vision.track", "provenance": "owner-record",
                       "clockEvidence": "sha256:" + "b" * 64,
                       "metadata": dict(self.measured["metadata"])}

    def test_rejects_stale_foreign_or_unbound_records(self):
        target.validate_record(self.record, self.owner, "asset", "version", "vision.track", self.measured)
        for key, value in {"revoked": True, "sourceOwner": "other", "workspace": "other",
                           "kind": "LICENSED_NONHUMAN", "consentId": "invented", "regions": "remote",
                           "retention": "TRANSIENT", "pairs": "PAIR_V1:vision=vision.track",
                           "clockEvidence": "sha256:" + "c" * 64,
                           "provenance": "fixture:test", "metadata": {"scope": "DEV_ONLY"}}.items():
            with self.subTest(key=key), self.assertRaises(target.stack.StackError):
                target.validate_record({**self.record, key: value}, self.owner, "asset", "version",
                                       "vision.track", self.measured)

    @unittest.skipUnless(Path("/usr/bin/ffmpeg").exists() and Path("/usr/bin/ffprobe").exists(), "FFmpeg required")
    def test_generated_source_stages_real_native_packets(self):
        with tempfile.TemporaryDirectory(prefix="capture-video-test-") as tmp:
            root = Path(tmp)
            def run(*args):
                result = subprocess.run(args, cwd=target.stack.MEDIA_ROOT, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr[-3000:])
                return result.stdout
            manifest = json.loads(run("node", str(HERE / "capture-video-source.mjs"), "generate",
                                      str(root / "generated"), "/usr/bin/ffmpeg", "/usr/bin/ffprobe"))
            reproduced = json.loads(run("node", str(HERE / "capture-video-source.mjs"), "generate",
                                        str(root / "reproduced"), "/usr/bin/ffmpeg", "/usr/bin/ffprobe"))
            self.assertEqual(manifest, reproduced)
            self.assertEqual((root / "generated/generated.mp4").read_bytes(),
                             (root / "reproduced/generated.mp4").read_bytes())
            desc = {"kind": "VIDEO", "tenant": "tenant", "principal": "owner", "workspace": "workspace",
                    "purpose": "vision.track", "source": "asset", "version": "version",
                    "fileSha256": manifest["sha256"], "clockEpoch": manifest["metadata"]["sourceClockId"]}
            (root / "descriptor.json").write_text(json.dumps(desc))
            cert = target.stack.MEDIA_ROOT / "libs/common/src/test/resources/tls/rotation-a-cert.pem"
            run("node", str(target.stack.MEDIA_ROOT / "scripts/media-dev-capture-index.mjs"),
                str(root / "descriptor.json"), str(root / "generated/generated.mp4"), str(cert),
                str(root / "staged"), "/usr/bin/ffprobe")
            frames = json.loads((root / "staged/index.json").read_text())["sources"][0]["frames"]
            self.assertEqual(len(frames), 8)
            self.assertEqual([f["video"]["ticks"] for f in frames], sorted(f["video"]["ticks"] for f in frames))
            if os.environ.get("MEDIA_CAPTURE_JAVA_CLASSPATH"):
                cp = os.environ["MEDIA_CAPTURE_JAVA_CLASSPATH"]
                java = Path(os.environ["JAVA_HOME"]) / "bin"
                run(str(java / "javac"), "-cp", cp, "-d", str(root), str(HERE / "CaptureVideoClockCheck.java"))
                run(str(java / "java"), "-cp", str(root) + os.pathsep + cp,
                    "com.ghatana.media.launcher.CaptureVideoClockCheck", str(root), "/usr/bin/ffprobe")


if __name__ == "__main__":
    unittest.main()
