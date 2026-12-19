import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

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
                       "artifactWorkspace": "workspace", "artifactCurrent": True,
                       "operations": "stream:video", "purposes": "vision.track",
                       "revoked": False, "kind": "ORIGINAL_NONHUMAN", "consent": "NOT_APPLICABLE_HUMAN_CONSENT",
                       "consentId": "", "regions": "local", "retention": "NONE",
                       "pairs": "PAIR_V1:stream:video=vision.track", "provenance": "owner-record",
                       "clockEvidence": "sha256:" + "b" * 64,
                       "metadata": dict(self.measured["metadata"])}

    def test_preflight_checks_exact_rights_without_staging_or_authentication(self):
        for revoked in (False, True):
            with self.subTest(revoked=revoked), tempfile.TemporaryDirectory() as tmp:
                state = Path(tmp)
                with (patch.object(target, "verify_owner_target"),
                      patch.object(target, "node", return_value=self.measured) as node,
                      patch.object(target, "require_tls", return_value={"cert": "present"}),
                      patch.object(target, "owner_environment", return_value=(self.owner, {})),
                      patch.object(target.stack, "_env_values", return_value={}),
                      patch.object(target, "read_record", return_value={**self.record, "revoked": revoked}),
                      patch.object(target.stack, "_save_env") as save):
                    result = target.preflight(state, state, "owner", "asset", "version", "vision.track",
                                              state / "file.mp4", Path("/usr/bin/ffprobe"), 19451, True)
                    self.assertEqual(result["readyForAuthenticatedInspection"], not revoked)
                    self.assertEqual(result["checks"]["exact_source_rights"], "FAIL" if revoked else "PASS")
                    self.assertEqual(result["checks"]["live_session_consent"], "NOT_CHECKED")
                    self.assertEqual(node.call_args.args[1][0], "measure")
                    save.assert_not_called()
                    self.assertEqual(list(state.iterdir()), [])

    def test_preflight_does_not_query_an_unbound_target(self):
        with (patch.object(target, "verify_owner_target", side_effect=target.stack.StackError("unbound")),
              patch.object(target, "node", return_value=self.measured),
              patch.object(target, "require_tls", side_effect=OSError()),
              patch.object(target, "owner_environment") as owner,
              patch.object(target, "read_record") as record):
            result = target.preflight(Path("/unused"), Path("/unused"), "owner", "asset", "version",
                                      "vision.track", Path("/unused"), Path("/unused"), 19451, True)
            self.assertFalse(result["readyForAuthenticatedInspection"])
            self.assertEqual(result["checks"]["bound_live_target"], "FAIL")
            self.assertEqual(result["checks"]["exact_source_rights"], "NOT_CHECKED")
            owner.assert_not_called()
            record.assert_not_called()

    @unittest.skipUnless(Path("/usr/bin/openssl").exists(), "OpenSSL required")
    def test_local_transport_provisioning_is_restricted_and_never_replaces(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            directory = state / "secrets"
            directory.mkdir(mode=0o700)
            with (patch.object(target, "verify_owner_target"),
                  patch.object(target, "owner_environment", return_value=(self.owner, {})),
                  patch.object(target.stack, "_env_values", return_value={})):
                result = target.provision_local_tls(state, state, "owner")
                self.assertFalse(result["rightsGranted"])
                paths = target.require_tls(state)
                self.assertEqual(paths["source-trust-roots"].read_bytes(), paths["grpc-trust-roots"].read_bytes())
                self.assertNotEqual(paths["source-server-key"].read_bytes(), paths["grpc-client-key"].read_bytes())
                wrong = subprocess.run(["/usr/bin/openssl", "verify", "-CAfile", str(paths["source-trust-roots"]),
                                        "-purpose", "sslclient", str(paths["source-server-cert"])], capture_output=True)
                self.assertNotEqual(wrong.returncode, 0)
                original = paths["source-server-cert"].read_bytes()
                with self.assertRaisesRegex(target.stack.StackError, "will not be replaced"):
                    target.provision_local_tls(state, state, "owner")
                self.assertEqual(original, paths["source-server-cert"].read_bytes())
                self.assertFalse(any(p.is_dir() for p in directory.iterdir()))

    def test_local_transport_provisioning_refuses_existing_configuration(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            (state / "secrets").mkdir(mode=0o700)
            with (patch.object(target, "verify_owner_target"),
                  patch.object(target, "owner_environment", return_value=(self.owner, {})),
                  patch.object(target.stack, "_env_values", return_value={"MEDIA_CAPTURE_SOURCE_PORT": "1234"}),
                  patch.object(target.stack, "_openssl") as openssl):
                with self.assertRaisesRegex(target.stack.StackError, "will not be replaced"):
                    target.provision_local_tls(state, state, "owner")
                openssl.assert_not_called()

    def test_rejects_stale_foreign_or_unbound_records(self):
        target.validate_record(self.record, self.owner, "asset", "version", "vision.track", self.measured)
        for key, value in {"revoked": True, "sourceOwner": "other", "workspace": "other",
                           "artifactWorkspace": "other", "artifactCurrent": False,
                           "operations": "stream:audio", "purposes": "capture",
                           "kind": "LICENSED_NONHUMAN", "consentId": "invented", "regions": "remote",
                           "retention": "TRANSIENT", "pairs": "PAIR_V1:vision=vision.track",
                           "clockEvidence": "sha256:" + "c" * 64,
                           "provenance": "fixture:test", "metadata": {"scope": "DEV_ONLY"}}.items():
            with self.subTest(key=key), self.assertRaises(target.stack.StackError):
                target.validate_record({**self.record, key: value}, self.owner, "asset", "version",
                                       "vision.track", self.measured)

    def test_capture_install_pins_single_frame_and_rechecks_rights_before_publication(self):
        for purpose, revoked in (("capture", False), ("capture", True), ("vision.track", False)):
            with self.subTest(purpose=purpose, revoked=revoked), tempfile.TemporaryDirectory() as tmp:
                state = Path(tmp)
                (state / "secrets").mkdir()
                record = {**self.record, "purposes": purpose, "pairs": "PAIR_V1:stream:video=" + purpose}
                def index(*args, **kwargs):
                    (state / "capture-source").mkdir()
                    return SimpleNamespace(stdout=b'{"indexSha256":"digest","peerSha256":"peer"}')
                with (patch.object(target, "verify_owner_target"),
                      patch.object(target, "require_tls", return_value={"grpc-client-cert": state / "cert"}),
                      patch.object(target, "owner_environment", return_value=(self.owner, {})),
                      patch.object(target, "node", return_value=self.measured),
                      patch.object(target, "read_record", side_effect=[record, {**record, "revoked": revoked}]),
                      patch.object(target.stack, "_run", side_effect=index),
                      patch.object(target.stack, "_env_values", return_value={}),
                      patch.object(target.stack, "_capture_source_overrides"),
                      patch.object(target.stack, "_capture_grpc_overrides"),
                      patch.object(target.stack, "_save_env") as save):
                    args = (state, state, "owner", "asset", "version", purpose, state / "file.mp4",
                            Path("/usr/bin/ffprobe"), 19451, True)
                    if revoked:
                        with self.assertRaisesRegex(target.stack.StackError, "video rights"):
                            target.install(*args)
                        save.assert_not_called()
                        self.assertFalse((state / "capture-source").exists())
                    else:
                        target.install(*args)
                        values = save.call_args.args[1]
                        self.assertEqual(values["MEDIA_CAPTURE_GRPC_PORT"], values["MEDIA_CAPTURE_SOURCE_PORT"])
                        self.assertEqual(values.get("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES"),
                                         "1" if purpose == "capture" else None)

    def test_unversioned_or_crossed_purpose_binding_is_refused(self):
        for pairs in (None, "stream:video=vision.track", "PAIR_V1:stream:video=capture,stream:audio=vision.track"):
            with self.subTest(pairs=pairs), self.assertRaises(target.stack.StackError):
                target.validate_record({**self.record, "pairs": pairs}, self.owner, "asset", "version",
                                       "vision.track", self.measured)

    @unittest.skipUnless(Path("/usr/bin/openssl").exists(), "OpenSSL required")
    def test_loopback_tls_requires_both_certificate_key_pairs(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            secrets = state / "secrets"
            secrets.mkdir(mode=0o700)
            def pem(name):
                return secrets / ("media-capture-" + name + ".pem")
            for role, trust in (("source-server", "grpc-trust-roots"), ("grpc-client", "source-trust-roots")):
                subprocess.run(["/usr/bin/openssl", "req", "-x509", "-newkey", "ec",
                                "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-days", "1",
                                "-keyout", str(pem(role + "-key")), "-out", str(pem(role + "-cert")),
                                "-subj", "/CN=isolated-test-" + role, "-addext", "subjectAltName=IP:127.0.0.1"],
                               check=True, capture_output=True, timeout=15)
                pem(trust).write_bytes(pem(role + "-cert").read_bytes())
            for path in secrets.iterdir():
                path.chmod(0o600)
            self.assertEqual(len(target.require_tls(state)), 6)
            for role, other in (("grpc-client", "source-server"), ("source-server", "grpc-client")):
                saved = pem(role + "-key").read_bytes()
                pem(role + "-key").write_bytes(pem(other + "-key").read_bytes())
                with self.subTest(role=role), self.assertRaisesRegex(target.stack.StackError, "key do not match"):
                    target.require_tls(state)
                pem(role + "-key").write_bytes(saved)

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
            measured = json.loads(run("node", str(HERE / "capture-video-owner.mjs"), "measure",
                                       str(root / "generated/generated.mp4"), "/usr/bin/ffprobe"))
            self.assertEqual(measured, {"sha256": manifest["sha256"], "metadata": manifest["metadata"]})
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
