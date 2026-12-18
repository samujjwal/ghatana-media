"""Offline boundary tests for the private local development target."""

import contextlib
import datetime as dt
import hashlib
import importlib.util
import io
import json
import os
import pathlib
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import unittest
from unittest import mock


STACK_PATH = pathlib.Path(__file__).with_name("stack.py")
SPEC = importlib.util.spec_from_file_location("media_local_dev_stack", STACK_PATH)
stack = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stack)


def journey_task_output(command, failed=False):
    run_id, = [arg.split("=", 1)[1] for arg in command if arg.startswith("-Pghatana.media.journeyRun=")]
    task = "> Task :services:media:integration-tests:test"
    finish = task + " FAILED" if failed else f"MEDIA_JOURNEY_TASK {run_id} END"
    return f"{task}\nMEDIA_JOURNEY_TASK {run_id} START\n{finish}\n".encode()


class LocalStackTest(unittest.TestCase):
    def test_docker_failures_report_only_fixed_categories(self):
        secret = b"credential=do-not-print /private/target"
        for diagnostic, expected in ((b"permission denied", "permission denied"),
                                     (b"no space left on device", "disk capacity exhausted"),
                                     (b"failed to create shim task", "container runtime task creation failed"),
                                     (b"unrecognized failure", None)):
            with self.subTest(diagnostic=diagnostic):
                stderr = secret + b" " + diagnostic
                self.assertEqual(stack._docker_failure_category(stderr), expected)
                failure = subprocess.CompletedProcess(["docker"], 1, b"", stderr)
                with mock.patch.object(stack.subprocess, "run", return_value=failure):
                    with self.assertRaises(stack.StackError) as caught:
                        stack._run(["docker", "compose", "up"])
                self.assertNotIn("do-not-print", str(caught.exception))
                self.assertNotIn("/private/target", str(caught.exception))
                if expected:
                    self.assertIn(expected, str(caught.exception))

    def test_speech_grpc_uses_only_private_target_tls_files(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            env = {"MEDIA_LOCAL_DEV_ROOT": str(state), "MEDIA_DEV_SPEECH_GRPC_PORT": "19092"}
            stack._save_env(state, env)
            self.assertEqual(stack._speech_grpc_override(state, {}), [])
            for name in ("trust-roots", "server-cert", "server-key"):
                stack._write_private(state / "secrets" / ("media-speech-grpc-" + name + ".pem"), "test-only")
            selected = stack._speech_grpc_override(state, env)
            self.assertEqual(selected, ["-f", str(stack.COMPOSE_FILE.with_name("compose.speech-grpc.yml"))])
            compose = pathlib.Path(selected[1]).read_text()
            self.assertEqual(compose.count("read_only: true"), 3)
            self.assertEqual(compose.count("create_host_path: false"), 3)
            with mock.patch.dict(os.environ, {"MEDIA_DEV_SPEECH_GRPC_PORT": "9999"}):
                self.assertNotIn("MEDIA_DEV_SPEECH_GRPC_PORT", stack._compose_process_environment())
            for bad in ({"MEDIA_DEV_SPEECH_GRPC_PORT": "0"}, {"MEDIA_DEV_SPEECH_GRPC_SERVER_KEY": "/wrong"}):
                with self.assertRaises(stack.StackError):
                    stack._speech_grpc_override(state, {**env, **bad})
            key = state / "secrets/media-speech-grpc-server-key.pem"
            key.chmod(0o644)
            with self.assertRaisesRegex(stack.StackError, "unsafe"):
                stack._speech_grpc_override(state, env)
            key.unlink()
            key.symlink_to("media-speech-grpc-server-cert.pem")
            with self.assertRaisesRegex(stack.StackError, "unsafe"):
                stack._speech_grpc_override(state, env)

    def test_j06_excerpt_scenario_requires_explicit_opt_in(self):
        args = ["verify-j06-installed", "--owner-username", "owner", "--source-id", "source",
                "--source-version", "version"]
        self.assertFalse(stack.parser().parse_args(args).excerpts)
        self.assertTrue(stack.parser().parse_args([*args, "--excerpts"]).excerpts)

    def test_grounded_source_requalification_uses_existing_owner_preflight(self):
        for command, journey, mode in (
                ("prepare-j06-source", "J06", "--prepare-source"),
                ("requalify-j06-source", "J06", "--requalify-source"),
                ("prepare-a6-source", "A6", "--prepare-a6-source")):
            with self.subTest(command=command), \
                    mock.patch.object(stack, "_configure_render_tool_environment"), \
                    mock.patch.object(stack, "_installed_owner_environment") as owner, \
                    mock.patch.object(stack, "_run") as run:
                self.assertEqual(stack.main([command]), 0)
                self.assertEqual(owner.call_args.args[2], journey)
                self.assertEqual(owner.call_args.kwargs, {"prepare": True})
                self.assertEqual(run.call_args.args[0], ["node",
                    "apps/media-experience-explorer/test/dev-installed-grounded-answer.mjs", mode])

    def test_grounded_dev_client_is_target_bound_and_narrow(self):
        first = stack._grounded_dev_client("target-one")
        second = stack._grounded_dev_client("target-two")
        self.assertNotEqual(first["clientId"], second["clientId"])
        self.assertEqual(first["attributes"]["access.token.lifespan"], "900")
        self.assertEqual(first["redirectUris"], ["http://127.0.0.1:4178/dev-project-timeline.html"])
        self.assertEqual(first["webOrigins"], ["http://127.0.0.1:4178"])
        self.assertEqual(first["protocolMappers"], stack._explorer_mappers())
        self.assertFalse(first["directAccessGrantsEnabled"])
        self.assertFalse(first["serviceAccountsEnabled"])

    def test_grounded_dev_client_is_removed_after_failed_verification(self):
        with tempfile.TemporaryDirectory() as temp, \
                mock.patch.object(stack, "_check_execution_target"), \
                mock.patch.object(stack, "_load_json", return_value={"id": "target", "tenant": "media-local"}), \
                mock.patch.object(stack, "_env_values", return_value={}), \
                mock.patch.object(stack, "_keycloak_admin_token", return_value="test"), \
                mock.patch.object(stack, "_grounded_client_readback", side_effect=[None, {"id": "client-id"}]), \
                mock.patch.object(stack, "_remove_grounded_client") as cleanup, \
                mock.patch.object(stack, "_api_json", return_value=(201, None)) as api:
            with self.assertRaisesRegex(ValueError, "test failure"):
                with stack._grounded_verification_client(pathlib.Path(temp)) as client:
                    self.assertTrue(client.startswith("ghatana-media-grounded-dev-"))
                    raise ValueError("test failure")
            self.assertEqual([call.args[0] for call in api.call_args_list], ["POST"])
            self.assertEqual(cleanup.call_args.args[2], "client-id")

    def test_qwen_cpu_profile_has_a_fixed_resource_ceiling(self):
        stack._validate_qwen_cpu_profile({})
        stack._validate_qwen_cpu_profile({"MEDIA_DEV_QWEN_CPU_PROFILE": "fp32", "MEDIA_DEV_QWEN_MEMORY_LIMIT": "48g"})
        for profile, memory in (("fp32", "20g"), ("nf4", "48g"), ("fp32", "unlimited"), ("other", "20g")):
            with self.subTest(profile=profile, memory=memory), self.assertRaises(stack.StackError):
                stack._validate_qwen_cpu_profile({"MEDIA_DEV_QWEN_CPU_PROFILE": profile,
                                                  "MEDIA_DEV_QWEN_MEMORY_LIMIT": memory})

    def test_managed_browser_cache_is_used_only_when_needed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            managed, default = root / "managed", root / "default"
            binary = managed / "chromium-1243/chrome-linux64/chrome"
            binary.parent.mkdir(parents=True)
            binary.touch()
            env = {}
            stack._configure_playwright_browser_environment(env, managed, default)
            self.assertEqual(env["PLAYWRIGHT_BROWSERS_PATH"], str(managed))
            explicit = {"PLAYWRIGHT_BROWSERS_PATH": "selected"}
            stack._configure_playwright_browser_environment(explicit, managed, default)
            self.assertEqual(explicit["PLAYWRIGHT_BROWSERS_PATH"], "selected")
            other = default / "chromium-1243/chrome-linux64/chrome"
            other.parent.mkdir(parents=True)
            other.touch()
            env = {}
            stack._configure_playwright_browser_environment(env, managed, default)
            self.assertNotIn("PLAYWRIGHT_BROWSERS_PATH", env)

    def test_capture_source_requires_private_pinned_index_and_tls_files(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            self.assertEqual([], stack._capture_source_overrides(state, {}))
            directory = state / "capture-source"
            secrets = state / "secrets"
            directory.mkdir(mode=0o700)
            secrets.mkdir(mode=0o700)
            stack._write_private(directory / "index.json", '{"schemaVersion":"test"}')
            for name in ("trust-roots", "server-cert", "server-key"):
                stack._write_private(secrets / ("media-capture-source-" + name + ".pem"), "test-only")
            settings = {"MEDIA_LOCAL_DEV_ROOT": str(state.resolve()), "MEDIA_CAPTURE_SOURCE_PORT": "12345",
                        "MEDIA_CAPTURE_SOURCE_INDEX_SHA256": hashlib.sha256((directory / "index.json").read_bytes()).hexdigest()}
            self.assertIn("compose.capture-source.yml", stack._capture_source_overrides(state, settings)[1])
            with self.assertRaisesRegex(stack.StackError, "digest"):
                stack._capture_source_overrides(state, {**settings, "MEDIA_CAPTURE_SOURCE_INDEX_SHA256": "0" * 64})
            (secrets / "media-capture-source-server-key.pem").unlink()
            (secrets / "media-capture-source-server-key.pem").symlink_to(secrets / "media-capture-source-server-cert.pem")
            with self.assertRaises(stack.StackError):
                stack._capture_source_overrides(state, settings)

    def test_managed_clip_binding_rejects_conflicting_explicit_inputs(self):
        binding = {"project": "project", "head": "head", "timeline": "offline", "track": "video",
                   "source": "source", "version": "version", "sha256": "a" * 64}
        with (mock.patch.object(stack, "_load_json", return_value=binding),
              mock.patch.object(stack, "_installed_owner_environment") as installed):
            with self.assertRaisesRegex(stack.StackError, "differ"):
                stack._j23_clip_environment(pathlib.Path("/tmp/target"),
                    {"MEDIA_J23_MANAGED_POLICY": "1", "MEDIA_J23_CLIP_SOURCE_ID": "other"})
            installed.assert_not_called()
            env = {"MEDIA_J23_MANAGED_POLICY": "1"}
            stack._j23_clip_environment(pathlib.Path("/tmp/target"), env)
            self.assertEqual(env["MEDIA_J23_CLIP_SOURCE_ID"], "source")
            self.assertEqual(env["MEDIA_J23_CLIP_SOURCE_OUT_TICKS"], "25")
            installed.assert_called_once()

    def test_recreate_media_uses_current_bound_configuration_without_building(self):
        state = pathlib.Path("/tmp/media-state")
        shared = pathlib.Path("/tmp/shared")
        with (mock.patch.object(stack, "_check_execution_target"),
              mock.patch.object(stack, "_verify_installed_dispatch"),
              mock.patch.object(stack, "_verify_compose_paths"),
              mock.patch.object(stack, "_require_runtime_candidate"),
              mock.patch.object(stack, "_env_values", return_value={}),
              mock.patch.object(stack, "_require_lifecycle_subscriber_policy_configuration", return_value=None),
              mock.patch.object(stack, "_load_json", return_value={"composeProject": "test"}),
              mock.patch.object(stack, "_source_rights_allowlist_configuration", return_value=None),
              mock.patch.object(stack, "_compose_args", return_value=["docker", "compose", "-p", "test"]),
              mock.patch.object(stack, "_capture_grpc_overrides", return_value=[]),
              mock.patch.object(stack, "_transcode_override", return_value=None),
              mock.patch.object(stack, "_grounded_model_root", return_value=None),
              mock.patch.object(stack, "_dino_sidecar_configuration", return_value=None),
              mock.patch.object(stack, "_remove_dino_sidecar") as clean_disabled_dino,
              mock.patch.object(stack, "_private_ack_configuration", return_value=None),
              mock.patch.object(stack, "_wait_media_readiness"), mock.patch.object(stack, "_run") as run):
            stack.recreate_media_target(state, shared)
        clean_disabled_dino.assert_called_once_with("test")
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[0][-8:],
                         ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate", "media"])

    def test_journey_union_deduplicates_and_class_subsumes_methods(self):
        self.assertEqual(stack._journey_union([
            (("a", "one"), ("b", "two")), (("a", "one"), ("b", None), ("a", "three"))]),
            (("a", "one"), ("a", "three"), ("b", None)))

    def test_journey_batch_validates_source_once_and_checks_each_binding(self):
        requirements = {"needsLocalModel": False, "needsChromium": False, "needsNode": True,
                        "needsFfmpeg": False, "requiresVerifiedLicenseCatalog": False}
        ids = ["J-01", "J-02"]
        plans = [{"journeyId": item,
                  "testSelectors": ["com.ghatana.media.integration.SampleIT.sample"],
                  "requirements": requirements} for item in ids]
        response = subprocess.CompletedProcess([], 0, json.dumps(plans), "")
        with mock.patch.object(stack.subprocess, "run", return_value=response) as run:
            parsed = stack._journey_test_plans(ids)
            self.assertEqual(len(parsed), 2)
            self.assertEqual(parsed[0][0], (("com.ghatana.media.integration.SampleIT", "sample"),))
            self.assertEqual(run.call_count, 1)
            self.assertEqual(run.call_args.args[0][-3:], ["--batch-json", *ids])
        for invalid in (plans[:1], list(reversed(plans)), [{**plans[0], "requirements": {}}, plans[1]]):
            response = subprocess.CompletedProcess([], 0, json.dumps(invalid), "")
            with mock.patch.object(stack.subprocess, "run", return_value=response):
                with self.assertRaises(stack.StackError):
                    stack._journey_test_plans(ids)
        with mock.patch.object(stack.subprocess, "run") as run:
            with self.assertRaises(stack.StackError):
                stack._journey_test_plans(["J-01", "J-01"])
            run.assert_not_called()

    def test_journey_batch_rejects_installed_or_resource_dependent_runs(self):
        requirements = {"needsLocalModel": False, "needsChromium": False, "needsNode": False,
                        "needsFfmpeg": False, "requiresVerifiedLicenseCatalog": False}
        for journey, changes in (("J-06", {}), ("J-23", {}), ("J-02", {"needsLocalModel": True}),
                                 ("J-03", {"needsLocalModel": True}), ("J-25", {"needsLocalModel": True})):
            with self.subTest(journey=journey, changes=changes), mock.patch.object(
                    stack, "_journey_test_plans", return_value=[
                        ((("sample", "test"),), {**requirements, **changes}),
                        ((("other", "test"),), requirements)]), \
                    mock.patch.object(stack, "_execute_journey_selection") as execute:
                with self.assertRaisesRegex(stack.StackError, "separate"):
                    stack.run_journey_batch([journey, "J-01"], state=pathlib.Path("/tmp/target"))
                execute.assert_not_called()

    def test_caption_journeys_keep_isolated_and_installed_authorities_separate(self):
        state = pathlib.Path("/tmp/selected-media-target")
        env = {}
        with mock.patch.object(stack, "_whisper_tiny_overrides", return_value=[]) as verify:
            with self.assertRaisesRegex(stack.StackError, "verified Whisper Tiny"):
                stack._caption_speech_environment(state, env)
            verify.assert_called_once_with(state, require_selected=True)
            self.assertNotIn("MEDIA_WHISPER_TINY_ROOT", env)
        with mock.patch.object(stack, "_whisper_tiny_overrides", return_value=["-f", "verified"]):
            stack._caption_speech_environment(state, env)
        self.assertEqual(env["MEDIA_WHISPER_TINY_ROOT"], str(state / "whisper-tiny"))
        with (mock.patch.object(stack, "_journey_test_selectors", return_value=((("sample", "test"),), True)),
              mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_licensed_source_test_environment") as license_env,
              mock.patch.object(stack, "_caption_speech_environment") as speech_env,
              mock.patch.object(stack, "_execute_journey_selection") as execute):
            stack.run_journey_test("J-03", state=state)
            license_env.assert_not_called()
            speech_env.assert_called_once_with(state, {}, isolated=True)
            stack.run_journey_test("J-25", state=state)
            license_env.assert_called_once_with(state, {}, include_product_license_registrar=True)
            self.assertEqual(speech_env.call_count, 2)
            speech_env.assert_called_with(state, {})
            self.assertEqual(execute.call_count, 2)

    def test_isolated_caption_journey_requires_catalog_and_exact_verified_private_bundle(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp).resolve()
            private = {"MEDIA_LOCAL_DEV_ROOT": str(state)}
            overlay = mock.Mock()
            overlay.verified_overlay.return_value = (["-f", "verified"], {})
            with (mock.patch.dict(sys.modules, {"whisper_tiny": overlay}),
                  mock.patch.object(stack, "_env_values", return_value=private)):
                self.assertEqual(stack._whisper_tiny_overrides(state), [])
                overlay.verified_overlay.assert_not_called()
                stack._caption_speech_environment(state, {}, isolated=True)
                overlay.verified_overlay.assert_called_once_with(state / "whisper-tiny")
                overlay.verified_overlay.side_effect = ValueError("digest")
                with self.assertRaisesRegex(stack.StackError, "failed verification"):
                    stack._caption_speech_environment(state, {}, isolated=True)
                private["MEDIA_WHISPER_TINY_ROOT"] = str(state / "some-other-bundle")
                with self.assertRaisesRegex(stack.StackError, "selected private"):
                    stack._caption_speech_environment(state, {}, isolated=True)
            with (mock.patch.object(stack, "_journey_test_selectors", return_value=((("sample", "test"),), False)),
                  mock.patch.object(stack, "_gradle_environment", return_value={}),
                  mock.patch.object(stack, "_execute_journey_selection") as execute):
                with self.assertRaisesRegex(stack.StackError, "license catalog"):
                    stack.run_journey_test("J-03", state=state)
                execute.assert_not_called()

    def test_j16_binds_verified_small_pinned_tools_and_scoped_model_root(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            helper = root / "tools/model-runtimes/kokoro_staging.py"
            helper.parent.mkdir(parents=True)
            helper.write_text("from contextlib import contextmanager\n"
                              "@contextmanager\n"
                              "def stage_kokoro(repo, shared):\n"
                              "    target = repo / 'staged'\n"
                              "    target.mkdir()\n"
                              "    try: yield target\n"
                              "    finally: target.rmdir()\n")
            executable = root / "recorder"
            executable.write_bytes(b"test executable")
            executable.chmod(0o700)
            pin = hashlib.sha256(executable.read_bytes()).hexdigest()
            env = {"MEDIA_DEV_J16_RECORDER_IMAGE": "sha256:" + "a" * 64,
                   "MEDIA_DEV_J16_RECORDER_FFMPEG_SHA256": pin,
                   "MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256": pin,
                   "MEDIA_DEV_RENDER_FFMPEG": str(executable), "MEDIA_DEV_RENDER_FFPROBE": str(executable)}
            with (mock.patch.object(stack, "MEDIA_ROOT", root),
                  mock.patch.object(stack, "_whisper_small_overrides", return_value=["verified"])):
                with stack._j16_journey_environment(root, env):
                    self.assertTrue((root / "staged").is_dir())
                    self.assertEqual(env["MEDIA_LOCAL_MODEL_ROOT"], str(root / "staged"))
                    self.assertEqual(env["MEDIA_DEV_J16_WHISPER_SMALL_ROOT"], str(root / "whisper-small"))
                    self.assertEqual(env["MEDIA_DEV_J16_LOCAL_OIDC"], "true")
                self.assertEqual(env["MEDIA_DEV_RENDER_FFMPEG"], str(executable))
                self.assertEqual(env["MEDIA_DEV_RENDER_FFPROBE"], str(executable))
                self.assertFalse((root / "staged").exists())
                env["MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256"] = "invalid"
                with self.assertRaisesRegex(stack.StackError, "both pinned"):
                    with stack._j16_journey_environment(root, env):
                        self.fail("unverified recorder must not run")

    def test_j16_rejects_missing_selected_speech_or_unpinned_image(self):
        with mock.patch.object(stack, "_whisper_small_overrides", return_value=[]):
            with self.assertRaisesRegex(stack.StackError, "Whisper Small"):
                with stack._j16_journey_environment(pathlib.Path("/tmp/target"), {}):
                    self.fail("missing speech candidate must not run")
        with mock.patch.object(stack, "_whisper_small_overrides", return_value=["verified"]):
            with self.assertRaisesRegex(stack.StackError, "immutable"):
                with stack._j16_journey_environment(pathlib.Path("/tmp/target"), {}):
                    self.fail("unbound image must not run")

    def test_j16_keeps_host_render_tools_separate_from_oci_recorder(self):
        with tempfile.TemporaryDirectory() as temporary:
            host = pathlib.Path(temporary) / "host-ffmpeg"
            host.write_bytes(b"host tool with PNG support")
            host.chmod(0o700)
            env = {"MEDIA_DEV_J16_RECORDER_IMAGE": "sha256:" + "a" * 64,
                   "MEDIA_DEV_J16_RECORDER_FFMPEG_SHA256": "b" * 64,
                   "MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256": "c" * 64,
                   "MEDIA_DEV_RENDER_FFMPEG": str(host), "MEDIA_DEV_RENDER_FFPROBE": str(host)}
            original = dict(env)
            with mock.patch.object(stack, "_run", side_effect=AssertionError("no host tool staging")):
                stack._validate_j16_recorder_configuration(env)
            self.assertEqual(original, env)
            env.pop("MEDIA_DEV_RENDER_FFPROBE")
            with self.assertRaisesRegex(stack.StackError, "host FFPROBE"):
                stack._validate_j16_recorder_configuration(env)

    def test_journey_reports_allow_launcher_but_reject_other_packages(self):
        name = "com.ghatana.media.launcher.MediaLocalSpeechCanonicalToolIT"
        self.assertEqual(stack._journey_report_path(name).name, f"TEST-{name}.xml")
        with self.assertRaises(stack.StackError):
            stack._journey_report_path("com.ghatana.media.other.UntrustedIT")

    def test_j23_journey_uses_managed_clip_binding(self):
        env = {}
        with (mock.patch.object(stack, "_journey_test_selectors", return_value=((("sample", "test"),), False)),
              mock.patch.object(stack, "_gradle_environment", return_value=env),
              mock.patch.object(stack, "_j23_clip_environment") as bind,
              mock.patch.object(stack, "_execute_journey_selection") as execute):
            stack.run_journey_test("J-23", state=pathlib.Path("/tmp/target"))
            self.assertEqual(env["MEDIA_J23_MANAGED_POLICY"], "1")
            bind.assert_called_once_with(pathlib.Path("/tmp/target"), env)
            execute.assert_called_once()

    def test_j05_requires_installed_dino_runtime(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            executable = root / "python-executable"
            executable.write_text("#!/bin/sh\n")
            executable.chmod(0o755)
            python = root / "python"
            python.symlink_to(executable)
            model = root / "model"
            model.mkdir()
            env = {"MEDIA_DINO_SMOKE_PYTHON": str(python), "MEDIA_DINO_SMOKE_MODEL_DIR": str(model)}
            stack._dino_tracking_test_environment(env)
            self.assertEqual(env["MEDIA_DINO_SMOKE_REPO"], str(stack.MEDIA_ROOT))
            self.assertEqual(env["MEDIA_DINO_SMOKE_PYTHON"], str(python))
            self.assertEqual(env["MEDIA_DINO_SMOKE_MODEL_DIR"], str(model.resolve()))
            python.chmod(0o644)
            with self.assertRaisesRegex(stack.StackError, "installed DINO"):
                stack._dino_tracking_test_environment(env)

    def test_journey_batch_executes_union_once(self):
        requirements = {"needsLocalModel": False, "needsChromium": False, "needsNode": False,
                        "needsFfmpeg": False, "requiresVerifiedLicenseCatalog": False}
        plans = [((("a", "one"),), requirements), ((("a", "one"), ("b", None)), requirements)]
        with mock.patch.object(stack, "_journey_test_plans", return_value=plans) as validate, \
                mock.patch.object(stack, "_gradle_environment", return_value={}), \
                mock.patch.object(stack, "_execute_journey_selection") as execute:
            stack.run_journey_batch(["J-01", "J-02"], state=pathlib.Path("/tmp/target"))
        validate.assert_called_once_with(["J-01", "J-02"])
        execute.assert_called_once_with("J-01,J-02", (("a", "one"), ("b", None)), {}, offline=True,
                                        journey_plans={"J-01": plans[0][0], "J-02": plans[1][0]})
        with self.assertRaisesRegex(stack.StackError, "distinct"):
            stack.run_journey_batch(["J-01", "J-01"], state=pathlib.Path("/tmp/target"))

    def test_j13_hosted_browser_is_enabled_only_for_its_selected_journey(self):
        state = pathlib.Path("/tmp/target")
        for selection in ("J-10", "J-13", "J-28"):
            env = {}
            with (mock.patch.object(stack, "_journey_test_selectors", return_value=((("sample", "test"),), False)),
                  mock.patch.object(stack, "_gradle_environment", return_value=env),
                  mock.patch.object(stack, "_execute_journey_selection")):
                stack.run_journey_test(selection, state=state)
            self.assertEqual(env.get("MEDIA_J13_STUDIO_BROWSER"), "true" if selection == "J-13" else None)
        requirements = {"needsLocalModel": False, "requiresVerifiedLicenseCatalog": False}
        env = {}
        with (mock.patch.object(stack, "_journey_test_plans", return_value=[
                  ((("sample", "test"),), requirements), ((("sample", "test"),), requirements)]),
              mock.patch.object(stack, "_gradle_environment", return_value=env),
              mock.patch.object(stack, "_execute_journey_selection")):
            stack.run_journey_batch(["J-10", "J-13"], state=state)
        self.assertEqual(env["MEDIA_J13_STUDIO_BROWSER"], "true")

    def test_packed_client_is_built_once_before_selected_host_tests(self):
        selectors = (("com.ghatana.media.integration.SampleIT", "selected"),)
        for selection, expected in (("J-23", True), ("J-24", True), ("J-23,J-24", True),
                                    ("J-01,J-24", True), ("J-01", False)):
            with (self.subTest(selection=selection),
                  mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
                  mock.patch.object(stack, "_run") as build,
                  mock.patch.object(stack, "_execute_gradle",
                                    side_effect=stack.StackError("stop after preparation")) as gradle):
                with self.assertRaisesRegex(stack.StackError, "stop after preparation"):
                    stack._execute_journey_selection(selection, selectors, {}, offline=True)
                self.assertEqual(build.call_count, int(expected))
                if expected:
                    build.assert_called_once_with(["pnpm", "--filter", "@audio-video/client", "build"],
                                                  cwd=stack.MEDIA_ROOT, timeout=300)
                gradle.assert_called_once()

        with (mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
              mock.patch.object(stack, "_run", side_effect=stack.StackError("build failed")),
              mock.patch.object(stack, "_execute_gradle") as gradle):
            with self.assertRaisesRegex(stack.StackError, "build failed"):
                stack._execute_journey_selection("J-24", selectors, {}, offline=True)
            gradle.assert_not_called()

    def test_j23_installed_requires_a_fresh_client_before_gradle(self):
        with (mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_installed_owner_environment") as owner,
              mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
              mock.patch.object(stack, "_run", side_effect=stack.StackError("build failed")) as build,
              mock.patch.object(stack, "_execute_gradle") as gradle):
            with self.assertRaisesRegex(stack.StackError, "build failed"):
                stack.run_test("j23-installed", state=pathlib.Path("target"))
            owner.assert_called_once_with(pathlib.Path("target"), {}, "J23")
            build.assert_called_once_with(["pnpm", "--filter", "@audio-video/client", "build"],
                                          cwd=stack.MEDIA_ROOT, timeout=300)
            gradle.assert_not_called()

    def test_journey_batch_attributes_only_selected_fresh_cases(self):
        name = "com.ghatana.media.integration.SampleIT"
        with tempfile.TemporaryDirectory() as temp:
            path = pathlib.Path(temp) / "report.xml"
            path.write_text(
                f'<testsuite tests="3" skipped="1" failures="1" errors="0">'
                f'<testcase classname="{name}" name="one()" />'
                f'<testcase classname="{name}" name="two()"><skipped /></testcase>'
                f'<testcase classname="{name}" name="three()"><failure message="private" /></testcase>'
                '</testsuite>')
            plans = {"J-01": ((name, "one"),), "J-02": ((name, "two"),),
                     "J-03": ((name, "three"),), "J-04": ((name, None),)}
            reports = {name: path}
            methods = {name: {"one", "two", "three"}}
            results = stack._journey_batch_readback(plans, reports, {name: None}, 0, methods, reused=False)
            self.assertEqual(results, {"J-01": (1, 0, 0, 0), "J-02": (1, 1, 0, 0),
                                       "J-03": (1, 0, 1, 0), "J-04": (3, 1, 1, 0)})
            stale = stack._journey_batch_readback(plans, reports, {name: stack._report_signature(path)},
                                                  0, methods, reused=False)
            self.assertTrue(all(value is None for value in stale.values()))
            path.write_text('<testsuite tests="1" />')
            malformed = stack._journey_batch_readback(plans, reports, {name: None}, 0, methods, reused=False)
            self.assertTrue(all(value is None for value in malformed.values()))

    def test_journey_batch_missing_method_does_not_hide_other_journey_results(self):
        name = "com.ghatana.media.integration.SampleIT"
        with tempfile.TemporaryDirectory() as temp:
            path = pathlib.Path(temp) / "report.xml"
            path.write_text(f'<testsuite tests="1" skipped="0" failures="0" errors="0">'
                            f'<testcase classname="{name}" name="one()" /></testsuite>')
            plans = {"J-01": ((name, "one"),), "J-02": ((name, "two"),)}
            results = stack._journey_batch_readback(plans, {name: path}, {name: None}, 0,
                                                    {name: {"one", "two"}}, reused=False)
            self.assertEqual(results, {"J-01": (1, 0, 0, 0), "J-02": None})
            rejected = stack._journey_batch_readback(plans, {name: path}, {name: None}, 0,
                                                     {name: {"two"}}, reused=False)
            self.assertTrue(all(value is None for value in rejected.values()))

    def test_failed_build_cannot_attribute_reports_without_executing_integration_task(self):
        name = "com.ghatana.media.integration.SampleIT"
        selectors = ((name, "selected"),)
        with tempfile.TemporaryDirectory() as temp:
            with (mock.patch.object(stack, "MEDIA_ROOT", pathlib.Path(temp)),
                  mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
                  mock.patch.object(stack, "_execute_gradle", return_value=subprocess.CompletedProcess(
                      [], 1, b"> Task :other:compileJava FAILED\n", b"")),
                  mock.patch.object(stack, "_journey_batch_readback") as readback):
                with self.assertRaisesRegex(stack.StackError, "did not execute"):
                    stack._execute_journey_selection("J-01,J-02", selectors, {}, offline=True,
                        journey_plans={"J-01": selectors, "J-02": selectors})
                readback.assert_not_called()

    def test_monitor_operator_paging_keeps_secrets_out_of_compose_environment(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            directory = state / "paging"
            stack._write_private(directory / "url", "https://example.invalid/dispatch\n")
            stack._write_private(directory / "token", "test-only")
            env = stack._paging_environment(state)
            self.assertEqual(set(env), {"MEDIA_PAGING_DIR", "MEDIA_PAGING_USER"})
            self.assertNotIn("test-only", str(env))
            self.assertNotIn("dispatch", str(env))
            for invalid in ("http://host", "https://user@host", "https://host?key=test-only",
                            "https://host#fragment", "https://host:99999", "https://host\nleak"):
                stack._write_private(directory / "url", invalid)
                with self.assertRaises(stack.StackError):
                    stack._paging_environment(state)
            stack._write_private(directory / "url", "https://example.invalid")
            stack._write_private(directory / "token", "a\nb")
            with self.assertRaises(stack.StackError):
                stack._paging_environment(state)
            (directory / "token").chmod(0o644)
            with self.assertRaisesRegex(stack.StackError, "permissions"):
                stack._paging_environment(state)
            (directory / "token").unlink()
            (directory / "token").symlink_to(directory / "url")
            with self.assertRaisesRegex(stack.StackError, "unsafe"):
                stack._paging_environment(state)

    def test_monitor_refuses_drift_or_ambiguous_launcher_before_starting(self):
        target = {"composeProject": "media-test", "databaseSystemIdentifier": "one"}
        with (mock.patch.object(stack, "_load_json", return_value=target),
              mock.patch.object(stack, "_database_identity", return_value="two") as database,
              mock.patch.object(stack, "_compose", return_value=mock.Mock(stdout=b"")) as compose,
              mock.patch.object(stack, "_run") as run):
            with self.assertRaisesRegex(stack.StackError, "database changed"):
                stack.monitor_target(stack.MEDIA_ROOT, stack.MEDIA_ROOT, "up")
            compose.assert_not_called()
            database.return_value = "one"
            with self.assertRaisesRegex(stack.StackError, "one installed"):
                stack.monitor_target(stack.MEDIA_ROOT, stack.MEDIA_ROOT, "up")
            run.assert_not_called()

    def test_monitor_rejects_public_port_and_targets_separate_project(self):
        with (mock.patch.object(stack, "_load_json", return_value={"composeProject": "media-test"}),
              mock.patch.object(stack, "_run", return_value=mock.Mock(stdout=b"0.0.0.0:9090")) as run,
              mock.patch.object(stack, "_wait_http") as wait):
            with self.assertRaisesRegex(stack.StackError, "loopback"):
                stack.monitor_target(stack.MEDIA_ROOT, stack.MEDIA_ROOT, "status")
            self.assertIn("media-test-monitor", run.call_args.args[0])
            wait.assert_not_called()


    def test_recovered_target_daemon_binding_requires_matching_database_and_refuses_drift(self):
        with tempfile.TemporaryDirectory() as temp, mock.patch.dict(os.environ, {"DOCKER_HOST": ""}):
            state = pathlib.Path(temp).resolve()
            target = {"mediaRoot": str(stack.MEDIA_ROOT), "sharedRoot": str(state),
                      "composeProject": "private", "databaseSystemIdentifier": "123"}
            stack._write_private(state / "target.json", json.dumps(target))
            stack._save_env(state, {"MEDIA_ROOT": str(stack.MEDIA_ROOT), "MEDIA_LOCAL_DEV_ROOT": str(state),
                                    "COMPOSE_PROJECT_NAME": "private"})
            with (mock.patch.object(stack, "_docker_context_endpoint", return_value="unix:///local"),
                  mock.patch.object(stack, "_run", return_value=mock.Mock(stdout=b"daemon-one")) as run,
                  mock.patch.object(stack, "_database_identity", return_value="other") as identity):
                with self.assertRaisesRegex(stack.StackError, "database"):
                    stack._check_execution_target(state, state, pin=True)
                self.assertNotIn("dockerBinding", stack._load_json(state / "target.json"))
                identity.return_value = "123"
                stack._check_execution_target(state, state, pin=True)
                stack._check_execution_target(state, state)
                run.return_value.stdout = b"daemon-two"
                with self.assertRaisesRegex(stack.StackError, "daemon"):
                    stack._check_execution_target(state, state)
                with self.assertRaisesRegex(stack.StackError, "checkout"):
                    stack._check_execution_target(state, state.parent)


    def _capture_target(self, state, kinds=("AUDIO",)):
        env = {"MEDIA_LOCAL_DEV_ROOT": str(state.resolve()), "MEDIA_CAPTURE_GRPC_HOST": "peer.example.test",
               "MEDIA_CAPTURE_GRPC_PORT": "443"}
        for kind in kinds:
            prefix = "MEDIA_CAPTURE_GRPC_" + kind + "_"
            env.update({prefix + "SOURCE_REF": "capture://device/session@v4",
                        prefix + "SOURCE_VERSION": "artifact@v4", prefix + "CLOCK_EPOCH": "clock-v2"})
        stack._save_env(state, env)
        for name in ("trust-roots", "client-cert", "client-key"):
            stack._write_private(state / "secrets" / ("media-capture-grpc-" + name + ".pem"), "test-only")
        return stack._env_values(state)

    def test_capture_grpc_disabled_and_shell_cannot_supply_or_replace_settings(self):
        with mock.patch.dict(os.environ, {"MEDIA_CAPTURE_GRPC_HOST": "wrong.test",
                                          "MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF": "wrong",
                                          "MEDIA_CAPTURE_GRPC_CLIENT_KEY": "/wrong"}):
            self.assertFalse(any(key.startswith("MEDIA_CAPTURE_GRPC_")
                                 for key in stack._compose_process_environment()))
            self.assertEqual(stack._capture_grpc_overrides(pathlib.Path("."), {}), [])

    def test_capture_grpc_modalities_select_only_their_pins_and_fixed_read_only_mounts(self):
        for kinds in (("AUDIO",), ("VIDEO",), ("MULTIMODAL",), ("AUDIO", "VIDEO", "MULTIMODAL")):
            with self.subTest(kinds=kinds), tempfile.TemporaryDirectory() as temp:
                state = pathlib.Path(temp)
                env = self._capture_target(state, kinds)
                args = stack._capture_grpc_overrides(state, env)
                self.assertEqual(args[::2], ["-f"] * (1 + len(kinds)))
                files = [pathlib.Path(arg) for arg in args[1::2]]
                merged = "".join(path.read_text() for path in files)
                for kind in ("AUDIO", "VIDEO", "MULTIMODAL"):
                    for field in ("SOURCE_REF", "SOURCE_VERSION", "CLOCK_EPOCH"):
                        self.assertEqual("MEDIA_CAPTURE_GRPC_" + kind + "_" + field in merged, kind in kinds)
                self.assertEqual(merged.count("read_only: true"), 3)
                self.assertEqual(merged.count("create_host_path: false"), 3)
                for name in ("trust-roots", "client-cert", "client-key"):
                    file = "media-capture-grpc-" + name + ".pem"
                    self.assertIn("source: ${MEDIA_LOCAL_DEV_ROOT:?}/secrets/" + file, merged)
                    self.assertIn("target: /run/secrets/" + file, merged)

    def test_capture_grpc_invalid_or_partial_configuration_fails_closed(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            env = self._capture_target(state)
            for field, value in (("HOST", "user@host"), ("HOST", "https://peer"), ("HOST", "host:80"),
                                 ("PORT", "0"), ("PORT", "65536"), ("TIMEOUT_MS", "30001"),
                                 ("TIMEOUT_MS", "0"), ("VIDEO_CLOCK_EPOCH", "v2"), ("AUDIO_SOURCE_REF", ""),
                                 ("AUDIO_SOURCE_VERSION", "${USER}"), ("CLIENT_KEY", "/tmp/key")):
                with self.subTest(field=field, value=value), self.assertRaises(stack.StackError):
                    stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_" + field: value})
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, {k: v for k, v in env.items() if "_AUDIO_" not in k})
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, {**env, "MEDIA_LOCAL_DEV_ROOT": "/other"})

    def test_capture_grpc_audio_batch_frame_limit(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            env = self._capture_target(state)
            for value in ("1", "2", "128"):
                args = stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_BATCH_FRAMES": value})
                self.assertTrue(args)
            for value in ("0", "129", "-1", "invalid"):
                with self.assertRaises(stack.StackError):
                    stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_BATCH_FRAMES": value})

    def test_capture_grpc_sequence_start_is_scoped_and_bounded(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            env = self._capture_target(state, ("AUDIO", "VIDEO"))
            for value in ("0", "8", "2147483646"):
                args = stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START": value})
                files = [pathlib.Path(arg) for arg in args[1::2]]
                self.assertIn("MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START", files[-1].read_text())
            for value in ("-1", "01", "2147483647", "invalid", ""):
                with self.assertRaises(stack.StackError):
                    stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START": value})
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, {**env, "MEDIA_CAPTURE_GRPC_MULTIMODAL_SEQUENCE_START": "8"})

    def test_capture_grpc_refuses_unprotected_key_symlink_and_missing_pem(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            env = self._capture_target(state)
            key = state / "secrets/media-capture-grpc-client-key.pem"
            key.chmod(0o644)
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, env)
            key.chmod(0o400)
            self.assertTrue(stack._capture_grpc_overrides(state, env))
            key.unlink()
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, env)
            key.symlink_to("media-capture-grpc-client-cert.pem")
            with self.assertRaises(stack.StackError):
                stack._capture_grpc_overrides(state, env)
            (state / ".env").chmod(0o644)
            with self.assertRaises(stack.StackError):
                stack._env_values(state)

    def test_grounded_models_require_private_target_di_and_pinned_assets(self):
        with tempfile.TemporaryDirectory() as temp, mock.patch.object(pathlib.Path, "home", return_value=pathlib.Path(temp)):
            state = pathlib.Path(temp).resolve()
            self.assertIsNone(stack._grounded_model_root(state, {}))
            env = {"MEDIA_DEV_GROUNDED_MODELS_ENABLED": "true", "MEDIA_LOCAL_DEV_ROOT": str(state)}
            with self.assertRaisesRegex(stack.StackError, "DI profile"):
                stack._grounded_model_root(state, env)
            env["MEDIA_DOCUMENT_INTELLIGENCE_ENABLED"] = "true"
            with self.assertRaisesRegex(stack.StackError, "selected"):
                stack._grounded_model_root(state / "other", env)
            with self.assertRaises(stack.StackError):
                stack._grounded_model_root(state, env)
            self.assertFalse((state / "secrets/vision-token").exists())

    def test_warm_qwen_checks_selected_target_without_provisioning_or_starting_services(self):
        state = pathlib.Path("/private/test")
        shared = pathlib.Path("/private/shared")
        with (mock.patch.object(stack, "_check_execution_target") as check,
              mock.patch.object(stack, "_env_values", return_value={}),
              mock.patch.object(stack, "_grounded_model_root", return_value=None) as root,
              mock.patch.object(stack, "_run") as run,
              contextlib.redirect_stderr(io.StringIO())):
            self.assertEqual(stack.main(["warm-qwen", "--state-dir", str(state), "--shared-root", str(shared)]), 2)
            check.assert_called_once_with(state, shared)
            root.assert_called_once_with(state, {}, provision=False)
            run.assert_not_called()

    def test_warm_qwen_container_client_posts_once_without_source_or_redirect(self):
        for status, body, code in ((200, b'{"qwenLoaded":true}', 0), (200, b'{"qwenLoaded":1}', 1),
                                   (302, b"", 1), (409, b"", 9), (503, b"", 1)):
            with (self.subTest(status=status, body=body), mock.patch("http.client.HTTPConnection") as connect,
                  mock.patch.object(pathlib.Path, "read_text", return_value="test-only")):
                connection = connect.return_value
                response = connection.getresponse.return_value
                response.status = status
                response.read.return_value = body
                if code:
                    with self.assertRaises(SystemExit) as error:
                        exec(stack._WARM_QWEN_CLIENT, {})
                    self.assertEqual(error.exception.code, code)
                else:
                    exec(stack._WARM_QWEN_CLIENT, {})
                connect.assert_called_once_with("127.0.0.1", 18637, timeout=600)
                connection.request.assert_called_once_with("POST", "/v1/warmup/qwen", body=b"",
                                                           headers={"Authorization": "Bearer test-only"})
                connection.close.assert_called_once_with()

    def test_warm_florence_checks_target_and_posts_only_empty_authenticated_request(self):
        state = pathlib.Path("/private/test")
        with (mock.patch.object(stack, "_check_execution_target") as check,
              mock.patch.object(stack, "_grounded_model_root", return_value=None) as root,
              mock.patch.object(stack, "_env_values", return_value={}),
              mock.patch.object(stack, "_run") as run, contextlib.redirect_stderr(io.StringIO())):
            self.assertEqual(stack.main(["warm-florence", "--state-dir", str(state),
                                         "--shared-root", str(state)]), 2)
            check.assert_called_once_with(state, state)
            root.assert_called_once_with(state, {}, provision=False)
            run.assert_not_called()
        for status, body, code in ((200, b'{"florenceLoaded":true}', 0),
                                   (200, b'{"florenceLoaded":1}', 1),
                                   (302, b"", 1), (409, b"", 9), (503, b"", 1)):
            with (self.subTest(status=status), mock.patch("http.client.HTTPConnection") as connect,
                  mock.patch.object(pathlib.Path, "read_text", return_value="test-only")):
                connection = connect.return_value
                response = connection.getresponse.return_value
                response.status = status
                response.read.return_value = body
                if code:
                    with self.assertRaises(SystemExit) as error:
                        exec(stack._WARM_FLORENCE_CLIENT, {})
                    self.assertEqual(error.exception.code, code)
                else:
                    exec(stack._WARM_FLORENCE_CLIENT, {})
                connect.assert_called_once_with("127.0.0.1", 18637, timeout=600)
                connection.request.assert_called_once_with(
                    "POST", "/v1/warmup/florence", body=b"", headers={"Authorization": "Bearer test-only"})
                connection.close.assert_called_once_with()

    def test_warm_florence_pins_verified_container_and_never_retries(self):
        state = pathlib.Path("/private/test")
        image, container = "sha256:" + "a" * 64, "b" * 64
        for code, error in ((0, None), (9, "busy"), (1, "could not be confirmed")):
            with (self.subTest(code=code),
                  mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_grounded_model_root", return_value=state),
                  mock.patch.object(stack, "_load_json", return_value={"composeProject": "example"}),
                  mock.patch.object(stack, "_di_image_id", return_value=image),
                  mock.patch.object(stack, "_compose_args", return_value=["docker", "compose"]),
                  mock.patch.object(stack, "_run") as run, contextlib.redirect_stdout(io.StringIO())):
                run.side_effect = [subprocess.CompletedProcess([], 0, stdout=container.encode()),
                                   subprocess.CompletedProcess([], 0, stdout=(image + " healthy").encode()),
                                   subprocess.CompletedProcess([], code)]
                if error:
                    with self.assertRaisesRegex(stack.StackError, error):
                        stack._warm_florence(state, state)
                else:
                    stack._warm_florence(state, state)
                self.assertEqual(run.call_count, 3)
                self.assertEqual(run.call_args.args[0], ["docker", "exec", "-i", container,
                                                       "/usr/local/bin/python", "-B", "-"])
                self.assertEqual(run.call_args.kwargs["timeout"], 600)
                self.assertEqual(run.call_args.kwargs["input_bytes"], stack._WARM_FLORENCE_CLIENT)

    def test_warm_qwen_pins_exec_to_verified_container_and_handles_busy_or_unconfirmed_load(self):
        image = "sha256:" + "a" * 64
        container = "b" * 64
        state = pathlib.Path("/private/test")
        for code, error in ((0, None), (9, "busy"), (1, "could not be confirmed")):
            with (self.subTest(code=code),
                  mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_grounded_model_root", return_value=state),
                  mock.patch.object(stack, "_load_json", return_value={"composeProject": "example"}),
                  mock.patch.object(stack, "_di_image_id", return_value=image),
                  mock.patch.object(stack, "_compose_args", return_value=["docker", "compose"]),
                  mock.patch.object(stack, "_run") as run, contextlib.redirect_stdout(io.StringIO())):
                run.side_effect = [subprocess.CompletedProcess([], 0, stdout=container.encode()),
                                   subprocess.CompletedProcess([], 0, stdout=(image + " healthy").encode()),
                                   subprocess.CompletedProcess([], code)]
                if error:
                    with self.assertRaisesRegex(stack.StackError, error):
                        stack._warm_qwen(state, state)
                else:
                    stack._warm_qwen(state, state)
                self.assertEqual(run.call_count, 3)
                self.assertIn("ps", run.call_args_list[0].args[0])
                self.assertIn("inspect", run.call_args_list[1].args[0])
                self.assertEqual(run.call_args.args[0], ["docker", "exec", "-i", container,
                                                       "/usr/local/bin/python", "-B", "-"])
                self.assertEqual(run.call_args.kwargs["timeout"], 600)
                self.assertEqual(run.call_args.kwargs["input_bytes"], stack._WARM_QWEN_CLIENT)

    def test_grounded_sidecar_requires_exact_running_image_and_auth_health(self):
        image = "sha256:" + "a" * 64
        for observation in (image + " healthy", image + " unhealthy", "other healthy"):
            with self.subTest(observation=observation), mock.patch.object(stack, "_run") as run:
                run.side_effect = [subprocess.CompletedProcess([], 0, stdout=value.encode())
                                   for value in ("", "", "b" * 64, observation)]
                if observation == image + " healthy":
                    stack._start_grounded_sidecar(["docker", "compose"], {"GROUNDED_IMAGE": image})
                else:
                    with self.assertRaisesRegex(stack.StackError, "image or health"):
                        stack._start_grounded_sidecar(["docker", "compose"], {"GROUNDED_IMAGE": image})
                self.assertIn("/opt/grounded/whisper-cli", run.call_args_list[0].args[0])
                self.assertIn("--wait", run.call_args_list[1].args[0])


    def test_transcode_spool_is_opt_in_private_and_restart_stable(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp).resolve()
            spool = state / "transcode-spool"
            self.assertIsNone(stack._transcode_override(state, {}))
            self.assertFalse(spool.exists())
            env = {"MEDIA_DEV_TRANSCODE_ENABLED": "true"}
            with self.assertRaises(stack.StackError):
                stack._transcode_override(state, env)
            env["MEDIA_LOCAL_DEV_ROOT"] = str(state)
            with self.assertRaisesRegex(stack.StackError, "IMAGE_ID"):
                stack._transcode_override(state, env)
            for suffix in ("IMAGE_ID", "FFMPEG_DIGEST", "FFPROBE_DIGEST", "CONFIGURATION_DIGEST", "SCHEMA_DIGEST"):
                env["MEDIA_DEV_TRANSCODE_" + suffix] = "sha256:" + "a" * 64
            self.assertTrue(stack._transcode_override(state, env).is_file())
            (spool / "receipt").write_text("retained")
            stack._transcode_override(state, env)
            self.assertEqual("retained", (spool / "receipt").read_text())
            spool.chmod(0o755)
            with self.assertRaises(stack.StackError):
                stack._transcode_override(state, env)
            spool.rename(state / "original")
            spool.symlink_to(state / "original")
            with self.assertRaises(stack.StackError):
                stack._transcode_override(state, env)


    def test_delivery_receiver_defaults_are_optional_and_private_env_upgrade_is_idempotent(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "target"
            state.mkdir()
            stack._save_env(state, {"MEDIA_RIGHTS_DEV_ENABLED": "true"})

            env = stack._env_values(state)
            self.assertTrue(stack._ensure_delivery_receiver_env_defaults(env))
            stack._save_env(state, env)
            first_bytes = (state / ".env").read_bytes()
            self.assertEqual(0o600, (state / ".env").stat().st_mode & 0o777)
            self.assertFalse(stack._validate_delivery_receiver_configuration(env))
            self.assertEqual("false", env[stack.DELIVERY_ENABLED_ENV])
            self.assertEqual("", env[stack.DELIVERY_RECEIVER_URL_ENV])
            self.assertEqual("", env[stack.DELIVERY_RECEIVER_IDENTITY_ENV])
            self.assertEqual(stack.DELIVERY_RECEIVER_CREDENTIAL_REFERENCE,
                             env[stack.DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV])
            self.assertEqual(stack.DELIVERY_RECEIVER_ACK_KEY_REFERENCE,
                             env[stack.DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV])
            self.assertEqual("", env[stack.DELIVERY_RECEIVER_CREDENTIAL_ENV])
            self.assertEqual("", env[stack.DELIVERY_RECEIVER_ACK_KEY_ENV])

            reloaded = stack._env_values(state)
            self.assertFalse(stack._ensure_delivery_receiver_env_defaults(reloaded))
            self.assertEqual(first_bytes, (state / ".env").read_bytes())
            self.assertEqual(0o600, (state / ".env").stat().st_mode & 0o777)

    def test_delivery_receiver_is_inert_when_disabled_or_not_configured(self):
        env = dict(stack.DELIVERY_RECEIVER_ENV_DEFAULTS)
        self.assertFalse(stack._validate_delivery_receiver_configuration(env))
        env[stack.DELIVERY_ENABLED_ENV] = "true"
        self.assertFalse(stack._validate_delivery_receiver_configuration(env))

    def test_enabled_delivery_receiver_rejects_non_loopback_and_incomplete_configuration(self):
        env = dict(stack.DELIVERY_RECEIVER_ENV_DEFAULTS)
        env[stack.DELIVERY_ENABLED_ENV] = "true"
        env[stack.DELIVERY_RECEIVER_URL_ENV] = "http://receiver.example.invalid:8123"
        with self.assertRaisesRegex(stack.StackError, "bare loopback HTTP origin"):
            stack._validate_delivery_receiver_configuration(env)

        env[stack.DELIVERY_RECEIVER_URL_ENV] = "http://127.0.0.1:8123"
        with self.assertRaisesRegex(stack.StackError, "IDENTITY is required"):
            stack._validate_delivery_receiver_configuration(env)

        env[stack.DELIVERY_RECEIVER_IDENTITY_ENV] = "owner-provisioned-id"
        with self.assertRaisesRegex(stack.StackError, "must list unique bounded tenant ids"):
            stack._validate_delivery_receiver_configuration(env)

        env[stack.DELIVERY_RECEIVER_TENANTS_ENV] = "owner-provisioned-tenant"
        with self.assertRaisesRegex(stack.StackError, "protected local secret reference"):
            stack._validate_delivery_receiver_configuration(env)

    def test_compose_uses_private_target_values_for_optional_delivery_configuration(self):
        source = stack.COMPOSE_FILE.read_text()
        for variable in (
                stack.DELIVERY_ENABLED_ENV,
                stack.DELIVERY_RECEIVER_URL_ENV,
                stack.DELIVERY_RECEIVER_IDENTITY_ENV,
                stack.DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV,
                stack.DELIVERY_RECEIVER_CREDENTIAL_ENV,
                stack.DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV,
                stack.DELIVERY_RECEIVER_ACK_KEY_ENV,
                stack.DELIVERY_RECEIVER_TENANTS_ENV,
                stack.DELIVERY_RECEIVER_TIMEOUT_ENV,
                stack.DELIVERY_DISPATCH_LEASE_ENV):
            self.assertIn(f"{variable}:", source)
        self.assertIn("${MEDIA_DELIVERY_DEV_ENABLED:-false}", source)
        self.assertIn("${MEDIA_DELIVERY_DEV_RECEIVER_URL:-}", source)
        self.assertIn("secret:env:MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL", source)
        self.assertIn("secret:env:MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY", source)

    def test_compose_ignores_inherited_receiver_settings(self):
        injected = {name: "" for name in stack.DELIVERY_RECEIVER_ENV_DEFAULTS}
        injected.update({"MEDIA_POLICY_SNAPSHOT_HOST_PATH": "/tmp/untrusted-policy",
                         "MEDIA_POLICY_SNAPSHOT_SHA256": "0" * 64})
        with mock.patch.dict(os.environ, injected, clear=False):
            effective = stack._compose_process_environment()
        self.assertTrue(set(injected).isdisjoint(effective))

    def test_status_reports_when_selected_state_does_not_match_running_target(self):
        state = pathlib.Path("/tmp/selected-media-state")
        shared = pathlib.Path("/tmp/selected-shared-root")
        with mock.patch.object(stack, "_docker_context_endpoint"), \
             mock.patch.object(stack, "_preflight_compose_ports", side_effect=stack.StackError(
                 "required local loopback port 18090 is already owned by project other-target "
                 "(container 0123456789ab)")) as preflight, \
             mock.patch.object(stack, "_compose") as compose:
            with self.assertRaisesRegex(
                    stack.StackError,
                    r"cannot verify the running target from selected state directory "
                    r"/tmp/selected-media-state; .*"
                    r"DOCKER_CONTEXT and MEDIA_LOCAL_DEV_HOME together"):
                stack.status_target(state, shared)

        preflight.assert_called_once_with(state, shared)
        compose.assert_not_called()

    def test_status_does_not_list_an_uninitialized_state_as_an_empty_target(self):
        state = pathlib.Path("/tmp/uninitialized-media-state")
        shared = pathlib.Path("/tmp/selected-shared-root")
        with mock.patch.object(stack, "_docker_context_endpoint"), \
             mock.patch.object(stack, "_preflight_compose_ports", side_effect=stack.StackError(
                 "private target input is missing or unsafe")) as preflight, \
             mock.patch.object(stack, "_compose") as compose:
            with self.assertRaisesRegex(
                    stack.StackError,
                    r"cannot verify the running target from selected state directory "
                    r"/tmp/uninitialized-media-state; .*private target input is missing"):
                stack.status_target(state, shared)

        preflight.assert_called_once_with(state, shared)
        compose.assert_not_called()

    def test_media_readiness_accepts_core_execution_but_reports_full_product_truthfully(self):
        ready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "CORE_EXECUTION",
            "coreExecutionReady": True, "fullProductReady": False,
        }).encode())

        self.assertEqual({
            "readinessScope": "CORE_EXECUTION",
            "coreExecutionReady": True,
            "fullProductReady": False,
        }, ready)

    def test_media_full_product_scope_waits_until_full_product_is_ready(self):
        unready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "FULL_PRODUCT",
            "coreExecutionReady": True, "fullProductReady": False,
        }).encode())
        ready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "FULL_PRODUCT",
            "coreExecutionReady": True, "fullProductReady": True,
        }).encode())

        self.assertIsNone(unready)
        self.assertEqual("FULL_PRODUCT", ready["readinessScope"])
        self.assertTrue(ready["fullProductReady"])

    def test_media_readiness_rejects_http_errors_and_malformed_contracts(self):
        with self.assertRaisesRegex(stack.StackError, "HTTP 404"):
            stack._parse_media_readiness_response(404, b"not found")
        with self.assertRaisesRegex(stack.StackError, "invalid JSON"):
            stack._parse_media_readiness_response(200, b"not json")
        with self.assertRaisesRegex(stack.StackError, "unsupported readiness scope"):
            stack._parse_media_readiness_response(200, json.dumps({
                "status": "READY", "readinessScope": "UNKNOWN",
                "coreExecutionReady": True, "fullProductReady": False,
            }).encode())
        with self.assertRaisesRegex(stack.StackError, "omitted readiness flags"):
            stack._parse_media_readiness_response(200, json.dumps({
                "status": "READY", "readinessScope": "CORE_EXECUTION",
                "coreExecutionReady": True,
            }).encode())

    def test_wait_media_readiness_retries_unready_response_before_accepting_core_scope(self):
        def response(payload):
            result = mock.Mock(status=200)
            result.read.return_value = json.dumps(payload).encode()
            return contextlib.nullcontext(result)

        with mock.patch.object(stack.urllib.request, "urlopen", side_effect=[
                response({"status": "NOT_READY", "readinessScope": "CORE_EXECUTION",
                          "coreExecutionReady": False, "fullProductReady": False}),
                response({"status": "READY", "readinessScope": "CORE_EXECUTION",
                          "coreExecutionReady": True, "fullProductReady": False}),
        ]) as urlopen, mock.patch.object(stack.time, "sleep"):
            readiness = stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=2)

        self.assertTrue(readiness["coreExecutionReady"])
        self.assertFalse(readiness["fullProductReady"])
        self.assertEqual(2, urlopen.call_count)

    def test_wait_media_readiness_bounds_request_and_sleep_by_remaining_timeout(self):
        now = [10.0]

        def sleep(seconds):
            now[0] += seconds

        with mock.patch.object(stack.time, "monotonic", side_effect=lambda: now[0]), \
                mock.patch.object(stack.time, "sleep", side_effect=sleep) as sleeper, \
                mock.patch.object(stack.urllib.request, "urlopen", side_effect=stack.urllib.error.URLError("offline")) as urlopen:
            with self.assertRaisesRegex(stack.StackError, "readiness timed out"):
                stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=0.5)

        self.assertEqual(1, urlopen.call_count)
        self.assertEqual(0.5, urlopen.call_args.kwargs["timeout"])
        sleeper.assert_called_once_with(0.5)

    def test_wait_media_readiness_allows_a_slow_bounded_probe(self):
        response = mock.Mock(status=200)
        response.read.return_value = json.dumps({
            "status": "READY", "readinessScope": "CORE_EXECUTION",
            "coreExecutionReady": True, "fullProductReady": False,
        }).encode()
        with mock.patch.object(stack.urllib.request, "urlopen",
                               return_value=contextlib.nullcontext(response)) as urlopen:
            stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=180)
        self.assertEqual(urlopen.call_count, 1)
        self.assertGreater(urlopen.call_args.kwargs["timeout"], 2)
        self.assertLessEqual(urlopen.call_args.kwargs["timeout"], 60)

    def _owner_target_fixture(self, root: pathlib.Path, username: str = "media-owner"):
        state = root / "operator-state"
        owners = state / "owners"
        owners.mkdir(parents=True)
        shared = root / "shared"
        shared.mkdir()
        subject = "owner-service-subject"
        principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":" + subject
        workspace = stack._workspace_id("media-local", principal)
        target = {
            "tenant": "media-local",
            "sharedRoot": str(shared.resolve()),
            "databaseSystemIdentifier": "1234567890123456789",
            "targetBindingRef": "sha256:" + "a" * 64,
        }
        stack._write_private(state / "target.json", json.dumps(target), 0o600)
        expires = (stack.dt.datetime.now(stack.dt.timezone.utc) + stack.dt.timedelta(days=30)) \
            .isoformat().replace("+00:00", "Z")
        request = {
            "action": "grant", "tenantId": "media-local", "workspaceId": workspace,
            "principalId": principal, "requestId": "becc05c2-1e5d-4bc2-9d8d-7c760d79ccdd",
            "expectedRevision": "0", "scopes": stack.OWNER_SCOPES, "expiresAt": expires,
        }
        owner_stem = hashlib.sha256(username.encode()).hexdigest()[:16]
        owner_file = owners / f"{owner_stem}.json"
        stack._write_private(owners / f"{owner_stem}-membership-request.json",
                             json.dumps(request), 0o400, exclusive=True)
        return state, shared, owner_file, subject, request, target

    @staticmethod
    def _membership_result(request, target, *, status="APPLIED", readback_overrides=None,
                           missing_readback=False):
        readback = {
            "action": "GRANT",
            "membershipRevision": str(int(request.get("expectedRevision", "0")) + 1),
            "membershipState": "ACTIVE",
            "scopes": sorted(request["scopes"]), "issuedAt": "2026-12-08T12:00:00Z",
            "expiresAt": request["expiresAt"], "effectiveRevocationAt": None,
            "targetBindingRef": target["targetBindingRef"],
        }
        readback.update(readback_overrides or {})
        response = {"status": status, "code": status,
                    "readback": None if missing_readback else readback}
        return subprocess.CompletedProcess([], 0, stdout=json.dumps(response).encode(), stderr=b"")

    def test_init_creates_private_target_and_compatible_realm_without_printing_credentials(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            shared = root / "shared"
            (shared / "shared-services/auth-gateway/src/main/resources/db/migration/auth-gateway").mkdir(parents=True)
            (shared / "platform/java/audit/src/main/resources/db/migration/audit").mkdir(parents=True)
            (shared / "shared-services/auth-gateway/docker-compose.yml").write_text("services: {}\n")
            state = root / "operator-state"
            stdout = io.StringIO()
            with mock.patch.object(stack, "_docker_context_endpoint", return_value="unix:///local/docker.sock"), \
                 contextlib.redirect_stdout(stdout):
                stack.init_target(state, shared, new_local_target=True)

            output = stdout.getvalue()
            self.assertNotIn("KEYCLOAK_ADMIN_PASSWORD", output)
            self.assertEqual(0o700, state.stat().st_mode & 0o777)
            for path in (state / ".env", state / "secrets/media-job-worker-client-secret",
                         state / "secrets/media-lifecycle-subscriber-client-secret",
                         state / "secrets/media-license-source-registrar-client-secret",
                         state / "secrets/media-licensed-source-ingester-client-secret",
                         state / "secrets/media-product-license-registrar-client-secret",
                         state / "secrets/media-document-intelligence-client-secret",
                         state / "secrets/keycloak-admin-password", state / "certs/db.key",
                         state / "certs/shared-https.key", state / "certs/trust.p12",
                         state / "realm-import/ghatana-media-realm.json"):
                self.assertEqual(0, path.stat().st_mode & 0o077, path.name)

            env = stack._env_values(state)
            for secret_name in ("media-license-source-registrar-client-secret",
                                "media-licensed-source-ingester-client-secret",
                                "media-product-license-registrar-client-secret",
                                "media-document-intelligence-client-secret"):
                secret = stack._read_private(state / "secrets" / secret_name).decode().strip()
                self.assertNotIn(secret, output)
            self.assertEqual(
                "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329",
                env["S3_COMPATIBLE_IMAGE"],
            )
            self.assertEqual("media:job:execute", stack.WORKLOAD_ROLE)
            self.assertEqual("ghatana-media-workloads", env["WORKLOAD_OIDC_AUDIENCE"])
            self.assertEqual("media-job-worker", env["WORKLOAD_OIDC_PURPOSE"])
            self.assertEqual("media-job-worker", env["WORKLOAD_OIDC_CLIENT_ID"])
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_AUDIENCE,
                             env["DOCUMENT_INTELLIGENCE_OIDC_AUDIENCE"])
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_CLIENT,
                             env["DOCUMENT_INTELLIGENCE_OIDC_CLIENT_ID"])
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_PURPOSE,
                             env["DOCUMENT_INTELLIGENCE_OIDC_PURPOSE"])
            self.assertEqual("media-local", env["DOCUMENT_INTELLIGENCE_OIDC_TENANT_ID"])
            self.assertEqual(
                "http://keycloak:8080/realms/ghatana-media/protocol/openid-connect/certs",
                env["DOCUMENT_INTELLIGENCE_OIDC_JWKS_URI"],
            )
            self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
            self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])
            self.assertNotIn("MEDIA_POLICY_SNAPSHOT_HOST_PATH", env)
            self.assertNotIn("MEDIA_POLICY_SNAPSHOT_SHA256", env)
            self.assertNotIn(stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV, env)
            self.assertEqual("media-lifecycle-subscriber", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID"])
            self.assertEqual(
                "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
                env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL"],
            )
            self.assertEqual(
                "/run/secrets/media-lifecycle-subscriber-client-secret",
                env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE"],
            )
            self.assertEqual("3600", env["MEDIA_WORKLOAD_DELEGATION_MAX_LIFETIME_SECONDS"])
            expected_jwks = "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/certs"
            self.assertEqual(expected_jwks, env["WORKSPACE_OIDC_JWKS_URL"])
            self.assertEqual(expected_jwks, env["WORKLOAD_OIDC_JWKS_URL"])
            self.assertIn("sslrootcert=/run/media/ca.crt", env["MEDIA_DB_URL"])
            self.assertGreaterEqual(len(env["MEDIA_DEV_JWT_HMAC_SECRET"].encode()), 32)
            self.assertNotEqual(env["MEDIA_DEV_JWT_HMAC_SECRET"], env["JWT_KEY_RING"].split("=", 1)[1])
            self.assertIn("jdbc:postgresql://localhost:15432/", env["MEDIA_TIMELINE_DB_URL"])
            self.assertEqual(target_user := stack._load_json(state / "target.json")["mediaTimelineDatabaseUser"],
                             env["MEDIA_TIMELINE_DB_USER"])
            self.assertNotEqual(env["MEDIA_DB_USER"], target_user)
            self.assertNotEqual(env["MEDIA_DB_PASSWORD"], env["MEDIA_TIMELINE_DB_PASSWORD"])
            self.assertIn("media.operation-slice.submit-job.v1", stack.OWNER_SCOPES)
            self.assertIn("media.operation.job.submit.v1", stack.OWNER_SCOPES)
            self.assertIn("media.operation.multimodal-analysis.v1", stack.OWNER_SCOPES)
            self.assertNotEqual(env["MEDIA_S3_SECRET_KEY"], env["MEDIA_LIFECYCLE_FEED_TOKEN_KEY"])
            self.assertNotEqual(env["MEDIA_LIFECYCLE_FEED_TOKEN_KEY"], env["MEDIA_LIFECYCLE_REDACTION_KEY"])
            realm = json.loads((state / "realm-import/ghatana-media-realm.json").read_text())
            public = next(c for c in realm["clients"] if c["clientId"] == "ghatana-media-explorer")
            self.assertTrue(public["enabled"])
            self.assertTrue(public["publicClient"])
            self.assertEqual("openid-connect", public["protocol"])
            self.assertTrue(public["standardFlowEnabled"])
            self.assertFalse(public["implicitFlowEnabled"])
            self.assertFalse(public["directAccessGrantsEnabled"])
            self.assertFalse(public["serviceAccountsEnabled"])
            self.assertNotIn("secret", public)
            self.assertEqual("S256", public["attributes"]["pkce.code.challenge.method"])
            self.assertIn("http://127.0.0.1:4178/*", public["redirectUris"])
            self.assertIn("http://localhost:4178/*", public["redirectUris"])
            self.assertIn("http://127.0.0.1:4178", public["webOrigins"])
            self.assertEqual(["web-origins", "acr", "profile", "basic", "email"],
                             public["defaultClientScopes"])
            self.assertEqual([], public["optionalClientScopes"])
            self.assertNotIn("roles", public["defaultClientScopes"])
            self.assertNotIn("roles", public["optionalClientScopes"])
            public_maps = {m["name"]: m["config"] for m in public["protocolMappers"]}
            self.assertEqual("ghatana-media", public_maps["media-audience"]["included.custom.audience"])
            self.assertEqual("realm_access.roles", public_maps["media-explorer-realm-roles"]["claim.name"])
            self.assertEqual("true", public_maps["media-explorer-realm-roles"]["access.token.claim"])
            self.assertEqual("false", public_maps["media-explorer-realm-roles"]["userinfo.token.claim"])
            self.assertEqual("tenant_id", public_maps["workspace-tenant-id"]["user.attribute"])
            self.assertEqual("workspace-membership", public_maps["workspace-purpose"]["claim.value"])
            self.assertEqual("tenantId", public_maps["workspace-tenant-id"]["claim.name"])
            self.assertEqual("tenant_id", public_maps["media-tenant-id"]["claim.name"])
            worker = next(c for c in realm["clients"] if c["clientId"] == "media-job-worker")
            self.assertFalse(worker["publicClient"])
            self.assertTrue(worker["serviceAccountsEnabled"])
            self.assertNotIn("roles", worker["defaultClientScopes"])
            worker_maps = {m["name"]: m["config"] for m in worker["protocolMappers"]}
            self.assertEqual("ghatana-media-workloads",
                             worker_maps["media-workload-audience"]["included.custom.audience"])
            self.assertEqual("media-job-worker", worker_maps["media-workload-purpose"]["claim.value"])
            self.assertEqual("realm_access.roles",
                             worker_maps["media-workload-realm-roles"]["claim.name"])
            self.assertEqual("tenant_id", worker_maps["media-workload-tenantId"]["user.attribute"])
            self.assertEqual("true", worker_maps["media-workload-realm-roles"]["access.token.claim"])
            self.assertTrue(any(r["name"] == "media:job:execute" for r in realm["roles"]["realm"]))
            self.assertNotIn(env["MEDIA_JOB_WORKER_CLIENT_SECRET"], output)
            self.assertNotIn((state / "secrets/media-lifecycle-subscriber-client-secret").read_text(), output)
            subscriber = next(c for c in realm["clients"] if c["clientId"] == "media-lifecycle-subscriber")
            self.assertFalse(subscriber["publicClient"])
            self.assertTrue(subscriber["serviceAccountsEnabled"])
            self.assertFalse(subscriber["standardFlowEnabled"])
            self.assertFalse(subscriber["directAccessGrantsEnabled"])
            self.assertEqual(["service_account"], subscriber["defaultClientScopes"])
            subscriber_maps = {m["name"]: m["config"] for m in subscriber["protocolMappers"]}
            self.assertEqual("ghatana-media", subscriber_maps["media-lifecycle-subscriber-audience"]["included.custom.audience"])
            self.assertEqual("false", subscriber_maps["media-lifecycle-subscriber-audience"]["userinfo.token.claim"])
            self.assertEqual("workspace-membership", subscriber_maps["workspace-purpose"]["claim.value"])
            self.assertEqual("tenant_id", subscriber_maps["workspace-tenant-id"]["user.attribute"])
            self.assertEqual("tenantId", subscriber_maps["workspace-tenant-id"]["claim.name"])
            self.assertEqual("tenant_id", subscriber_maps["media-tenant-id"]["claim.name"])
            self.assertNotIn("media-workload-realm-roles", subscriber_maps)
            self.assertNotIn("roles", subscriber["defaultClientScopes"])
            self.assertNotIn("media:job:execute", subscriber_maps)
            self.assertEqual([
                "media.operation.lifecycle-events.checkpoint.ack.v1",
                "media.operation.lifecycle-events.checkpoint.read.v1",
                "media.operation.lifecycle-events.projection.apply.v1",
                "media.operation.lifecycle-events.read.v1",
            ], stack.LIFECYCLE_SUBSCRIBER_SCOPES)
            self.assertNotIn("media.operation.job.lifecycle-ref.read.v1", stack.LIFECYCLE_SUBSCRIBER_SCOPES)

    def test_local_pkce_client_contract_rejects_unsafe_or_unusable_changes(self):
        repo_root = STACK_PATH.parents[2]
        realm = json.loads((repo_root / "deploy/keycloak/realm/ghatana-media-realm.json").read_text())
        original = next(c for c in realm["clients"] if c["clientId"] == "ghatana-media-explorer")
        stack._require_local_pkce_client(original)

        mutations = (
            ("PKCE disabled", lambda client: client["attributes"].pop("pkce.code.challenge.method")),
            ("password grant enabled", lambda client: client.update(directAccessGrantsEnabled=True)),
            ("implicit grant enabled", lambda client: client.update(implicitFlowEnabled=True)),
            ("public client disabled", lambda client: client.update(publicClient=False)),
            ("loopback redirect missing", lambda client: client["redirectUris"].remove("http://127.0.0.1:4178/*")),
            ("loopback origin missing", lambda client: client["webOrigins"].remove("http://127.0.0.1:4178")),
        )
        for label, mutate in mutations:
            client = json.loads(json.dumps(original))
            mutate(client)
            with self.subTest(change=label), self.assertRaises(stack.StackError):
                stack._require_local_pkce_client(client)

    def test_lifecycle_subscriber_membership_is_bound_to_owner_workspace_and_exact_scopes(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "operator-state"
            (state / "secrets").mkdir(parents=True)
            owner_principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":owner-sub"
            owner_workspace = stack._workspace_id("media-local", owner_principal)
            owner_request = {
                "action": "grant", "tenantId": "media-local", "workspaceId": owner_workspace,
                "principalId": owner_principal, "requestId": "becc05c2-1e5d-4bc2-9d8d-7c760d79ccdd",
                "expectedRevision": "0", "scopes": stack.OWNER_SCOPES,
                "expiresAt": "2027-01-08T12:00:00Z",
            }
            owner_dir = state / "owners"
            owner_dir.mkdir(mode=0o700)
            owner_stem = hashlib.sha256(b"media-owner").hexdigest()[:16]
            owner_request_path = owner_dir / f"{owner_stem}-membership-request.json"
            stack._write_private(owner_request_path, json.dumps(owner_request), 0o400, exclusive=True)
            bound_owner_request = stack._owner_workspace_request(state, "media-owner")
            target = {"databaseSystemIdentifier": "1234567890123456789",
                      "targetBindingRef": "sha256:" + "a" * 64}

            request = stack._lifecycle_subscriber_membership_request(
                state, target, bound_owner_request, "subscriber-service-account-sub")
            retry = stack._lifecycle_subscriber_membership_request(
                state, target, bound_owner_request, "subscriber-service-account-sub")

            self.assertEqual(request, retry)
            self.assertEqual({"action", "tenantId", "workspaceId", "principalId", "requestId",
                              "expectedRevision", "scopes", "expiresAt"}, set(request))
            self.assertEqual("grant", request["action"])
            self.assertEqual("media-local", request["tenantId"])
            self.assertEqual(owner_workspace, request["workspaceId"])
            self.assertEqual(
                "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24]
                + ":subscriber-service-account-sub", request["principalId"])
            self.assertEqual("0", request["expectedRevision"])
            self.assertEqual(stack.LIFECYCLE_SUBSCRIBER_SCOPES, request["scopes"])
            self.assertNotIn("media.operation.job.lifecycle-ref.read.v1", request["scopes"])
            self.assertNotIn("media:job:execute", request["scopes"])

            request_path = state / "secrets/media-lifecycle-subscriber-membership-request.json"
            self.assertEqual(0o400, request_path.stat().st_mode & 0o777)

            invalid_bindings = (
                {"tenantId": "tenant-other"},
                {"workspaceId": owner_workspace + ".other"},
                {"principalId": owner_principal + ".other"},
                {"scopes": ["media.operation-slice.list-projects.v1"]},
            )
            for changed_fields in invalid_bindings:
                with self.subTest(changed_fields=changed_fields):
                    changed = {**owner_request, **changed_fields}
                    stack._write_private(owner_request_path, json.dumps(changed), 0o400)
                    with self.assertRaisesRegex(stack.StackError, "not bound to the local owner workspace"):
                        stack._owner_workspace_request(state, "media-owner")

    def test_license_ingester_membership_is_exact_and_idempotently_pinned_to_its_workspace(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "operator-state"
            (state / "secrets").mkdir(parents=True)
            subject = "licensed-source-ingester-sub"
            principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":" + subject
            target = {
                "tenant": "media-local",
                "targetBindingRef": "sha256:" + "a" * 64,
                "databaseSystemIdentifier": "1234567890123456789",
                "licensedSourceIngesterSubject": subject,
            }

            request = stack._license_ingester_membership_request(state, target, subject)
            retry = stack._license_ingester_membership_request(state, target, subject)

            self.assertEqual(request, retry)
            self.assertEqual({"action", "tenantId", "workspaceId", "principalId", "requestId",
                              "expectedRevision", "scopes", "expiresAt"}, set(request))
            self.assertEqual("grant", request["action"])
            self.assertEqual("media-local", request["tenantId"])
            self.assertEqual(stack._workspace_id("media-local", principal), request["workspaceId"])
            self.assertEqual(principal, request["principalId"])
            self.assertEqual("0", request["expectedRevision"])
            self.assertEqual(stack.LICENSE_INGESTER_SCOPES, request["scopes"])
            self.assertEqual(8, len(request["scopes"]))
            self.assertEqual(0o400, (state / "secrets/media-licensed-source-ingester-membership-request.json")
                             .stat().st_mode & 0o777)

            for changed in (
                {**target, "licensedSourceIngesterSubject": "different-subject"},
                {**target, "tenant": "other-tenant"},
                {**target, "targetBindingRef": "unbound"},
            ):
                with self.subTest(target=changed), self.assertRaises(stack.StackError):
                    stack._license_ingester_membership_request(state, changed, subject)

            membership_path = state / "secrets/media-licensed-source-ingester-membership-request.json"
            altered = {**request, "scopes": ["media.operation-slice.list-projects.v1"]}
            stack._write_private(membership_path, json.dumps(altered), 0o400)
            with self.assertRaisesRegex(stack.StackError, "binding changed"):
                stack._license_ingester_membership_request(state, target, subject)

    def test_license_ingester_membership_renews_expired_request_at_confirmed_revision(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "operator-state"
            (state / "secrets").mkdir(parents=True)
            subject = "licensed-source-ingester-sub"
            target = {
                "tenant": "media-local",
                "targetBindingRef": "sha256:" + "a" * 64,
                "databaseSystemIdentifier": "1234567890123456789",
                "licensedSourceIngesterSubject": subject,
                "licensedSourceIngesterMembershipRevision": "1",
            }

            original = stack._license_ingester_membership_request(state, {**target,
                "licensedSourceIngesterMembershipRevision": "0"}, subject)
            expired = {**original, "expiresAt": "2020-01-01T00:00:00Z"}
            path = state / "secrets/media-licensed-source-ingester-membership-request.json"
            stack._write_private(path, json.dumps(expired), 0o400)

            renewed = stack._license_ingester_membership_request(state, target, subject)
            replay = stack._license_ingester_membership_request(state, target, subject)

            self.assertEqual(renewed, replay)
            self.assertNotEqual(original["requestId"], renewed["requestId"])
            self.assertEqual("1", renewed["expectedRevision"])
            self.assertEqual(original["tenantId"], renewed["tenantId"])
            self.assertEqual(original["workspaceId"], renewed["workspaceId"])
            self.assertEqual(original["principalId"], renewed["principalId"])
            self.assertEqual(original["scopes"], renewed["scopes"])
            self.assertEqual(0o400, path.stat().st_mode & 0o777)
            expiry = dt.datetime.fromisoformat(renewed["expiresAt"].replace("Z", "+00:00"))
            self.assertGreater(expiry, dt.datetime.now(dt.timezone.utc))
            self.assertLessEqual(expiry, dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=30, minutes=1))

    def test_lifecycle_subscriber_claims_require_exact_service_identity_purpose_audience_and_tenant(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.LIFECYCLE_SUBSCRIBER_CLIENT,
            "sub": "subscriber-service-account-sub", "aud": stack.AUDIENCE,
            "purpose": stack.WORKSPACE_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
        }
        self.assertTrue(stack._lifecycle_subscriber_claims_valid(claims, claims["sub"], now))
        for field, value in (("azp", "media-job-worker"), ("aud", "ghatana-media-workloads"),
                             ("purpose", "media-job-worker"), ("tenant_id", "tenant-other"),
                             ("tenantId", "tenant-other")):
            changed = {**claims, field: value}
            self.assertFalse(stack._lifecycle_subscriber_claims_valid(changed, claims["sub"], now), field)

    def test_license_registrar_claims_require_exact_subject_purpose_audience_permission_and_tenant(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.LICENSE_REGISTRAR_CLIENT,
            "sub": "license-registrar-service-account-sub", "aud": stack.AUDIENCE,
            "purpose": stack.LICENSE_REGISTRAR_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
            "realm_access": {"roles": [stack.LICENSE_REGISTRAR_ROLE, "default-roles-ghatana-media"]},
        }
        self.assertTrue(stack._license_registrar_claims_valid(claims, claims["sub"], now))
        changed_claims = (
            {**claims, "azp": "media-job-worker"},
            {**claims, "aud": "ghatana-media-workloads"},
            {**claims, "purpose": "media-job-worker"},
            {**claims, "tenant_id": "tenant-other"},
            {**claims, "tenantId": "tenant-other"},
            {**claims, "realm_access": {"roles": ["media:job:execute"]}},
            {**claims, "exp": claims["iat"] + 301},
        )
        for changed in changed_claims:
            with self.subTest(claims=changed):
                self.assertFalse(stack._license_registrar_claims_valid(changed, claims["sub"], now))

    def test_license_registrar_is_confidential_service_account_with_only_narrow_permission_mapper(self):
        client = stack._license_registrar_client("private-test-secret")
        self.assertEqual(stack.LICENSE_REGISTRAR_CLIENT, client["clientId"])
        self.assertFalse(client["publicClient"])
        self.assertFalse(client["standardFlowEnabled"])
        self.assertFalse(client["directAccessGrantsEnabled"])
        self.assertTrue(client["serviceAccountsEnabled"])
        self.assertEqual("private-test-secret", client["secret"])
        mappers = {mapper["name"]: mapper for mapper in client["protocolMappers"]}
        self.assertIn("media-license-registrar-audience", mappers)
        self.assertIn("media-license-registrar-realm-roles", mappers)
        self.assertEqual(stack.LICENSE_REGISTRAR_PURPOSE,
                         mappers["media-license-registrar-purpose"]["config"]["claim.value"])
        purpose_mappers = [mapper for mapper in client["protocolMappers"]
                           if mapper["config"].get("claim.name") == "purpose"]
        self.assertEqual(1, len(purpose_mappers), "the dedicated registrar token has exactly one purpose claim")
        broad = {**{
            "iss": stack.ISSUER, "azp": stack.LICENSE_REGISTRAR_CLIENT,
            "sub": "license-registrar-service-account-sub", "aud": stack.AUDIENCE,
            "purpose": stack.LICENSE_REGISTRAR_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": 1_796_720_990, "nbf": 1_796_720_990, "exp": 1_796_721_290,
        }, "realm_access": {"roles": [stack.LICENSE_REGISTRAR_ROLE, "media:artifact:create"]}}
        self.assertFalse(stack._license_registrar_claims_valid(
            broad, "license-registrar-service-account-sub", 1_796_721_000))

    def test_generate_realm_includes_the_separate_document_intelligence_client_and_permissions(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            stack._generate_realm(state, "worker-secret", "subscriber-secret", "registrar-secret", "ingester-secret",
                                  "product-registrar-secret", "document-intelligence-secret")
            realm = json.loads((state / "realm-import/ghatana-media-realm.json").read_text())
            roles = realm["roles"]["realm"]
            self.assertIn(stack.LICENSE_REGISTRAR_ROLE, {role["name"] for role in roles})
            self.assertIn(stack.PRODUCT_LICENSE_REVOKE_ROLE, {role["name"] for role in roles})
            self.assertIn(stack.DOCUMENT_INTELLIGENCE_CATALOG_ROLE, {role["name"] for role in roles})
            self.assertIn(stack.DOCUMENT_INTELLIGENCE_PARSE_ROLE, {role["name"] for role in roles})
            clients = [client for client in realm["clients"]
                       if client.get("clientId") == stack.DOCUMENT_INTELLIGENCE_CLIENT]
            self.assertEqual(1, len(clients))
            self.assertEqual("document-intelligence-secret", clients[0]["secret"])
            self.assertEqual(["service_account"], clients[0]["defaultClientScopes"])
            self.assertTrue(clients[0]["serviceAccountsEnabled"])
            self.assertFalse(clients[0]["standardFlowEnabled"])
            self.assertFalse(clients[0]["directAccessGrantsEnabled"])
            maps = {mapper["name"]: mapper["config"] for mapper in clients[0]["protocolMappers"]}
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_AUDIENCE,
                             maps["media-document-intelligence-audience"]["included.custom.audience"])
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_PURPOSE,
                             maps["media-document-intelligence-purpose"]["claim.value"])
            self.assertEqual("realm_access.roles", maps["media-document-intelligence-realm-roles"]["claim.name"])

    def test_document_intelligence_claims_are_target_pinned_and_narrow(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.DOCUMENT_INTELLIGENCE_CLIENT,
            "sub": "document-intelligence-service-account-sub",
            "aud": [stack.DOCUMENT_INTELLIGENCE_AUDIENCE],
            "purpose": stack.DOCUMENT_INTELLIGENCE_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
            "realm_access": {"roles": sorted(stack.DOCUMENT_INTELLIGENCE_ROLES)
                                      + ["default-roles-ghatana-media"]},
        }
        self.assertTrue(stack._document_intelligence_claims_valid(
            claims, "document-intelligence-service-account-sub", now))
        invalid_claims = (
            {**claims, "iss": "https://wrong.example/realm"},
            {**claims, "azp": stack.WORKLOAD_CLIENT},
            {**claims, "sub": "other-subject"},
            {**claims, "aud": [stack.DOCUMENT_INTELLIGENCE_AUDIENCE, "other-audience"]},
            {**claims, "purpose": stack.WORKLOAD_PURPOSE},
            {**claims, "typ": "Refresh"},
            {**claims, "tenant_id": "other-tenant"},
            {**claims, "tenantId": "other-tenant"},
            {**claims, "realm_access": {"roles": [stack.DOCUMENT_INTELLIGENCE_CATALOG_ROLE]}},
            {**claims, "realm_access": {"roles": sorted(stack.DOCUMENT_INTELLIGENCE_ROLES)
                                            + [stack.WORKLOAD_ROLE]}},
            {**claims, "exp": claims["iat"] + 301},
            {**claims, "exp": now - 1},
        )
        for changed in invalid_claims:
            with self.subTest(claims=changed):
                self.assertFalse(stack._document_intelligence_claims_valid(
                    changed, "document-intelligence-service-account-sub", now))

    def test_document_intelligence_bootstrap_is_idempotent_and_does_not_store_the_secret_in_env(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            secrets_dir = state / "secrets"
            secrets_dir.mkdir()
            secret = "private-document-intelligence-test-secret"
            secret_path = secrets_dir / "media-document-intelligence-client-secret"
            secret_path.write_text(secret)
            secret_path.chmod(0o400)
            target = {"tenant": "media-local"}
            stack._write_private(state / "target.json", json.dumps(target))

            expected_client = stack._document_intelligence_client(secret)
            actual_client = {key: value for key, value in expected_client.items()
                             if key not in {"secret", "protocolMappers", "name", "description"}}
            actual_client["id"] = "document-intelligence-client-internal-id"
            service_account = {
                "id": "document-intelligence-service-account-sub",
                "attributes": {"tenant_id": ["media-local"]},
            }
            roles = [
                {"id": f"role-{index}", "name": name}
                for index, name in enumerate(sorted(stack.DOCUMENT_INTELLIGENCE_ROLES))
            ]
            api_calls = []

            def api_json(method, path, token, body=None):
                api_calls.append((method, path, body))
                if path.endswith(f"clients?clientId={stack.DOCUMENT_INTELLIGENCE_CLIENT}"):
                    return 200, [actual_client]
                if path.endswith("/protocol-mappers/models"):
                    return 200, stack._document_intelligence_mappers()
                if path.endswith("/service-account-user"):
                    return 200, service_account
                if "/roles/" in path and method == "GET":
                    role_name = urllib.parse.unquote(path.rsplit("/", 1)[-1])
                    return 200, next(role for role in roles if role["name"] == role_name)
                if path.endswith("/role-mappings/realm") and method == "GET":
                    return 200, roles
                raise AssertionError(f"unexpected Keycloak request: {method} {path}")

            env = {"MEDIA_DOCUMENT_INTELLIGENCE_ENABLED": "false"}
            with mock.patch.object(stack, "_keycloak_admin_token", return_value="opaque-admin-token"), \
                 mock.patch.object(stack, "_api_json", side_effect=api_json), \
                 mock.patch.object(stack, "_assert_document_intelligence_token") as assert_token:
                first_subject = stack._ensure_document_intelligence_identity(state, env)
                first_env = (state / ".env").read_bytes()
                first_target = (state / "target.json").read_bytes()
                second_subject = stack._ensure_document_intelligence_identity(state, env)

            self.assertEqual(first_subject, second_subject)
            self.assertEqual("document-intelligence-service-account-sub", first_subject)
            self.assertEqual(2, assert_token.call_count)
            self.assertEqual(first_env, (state / ".env").read_bytes())
            self.assertEqual(first_target, (state / "target.json").read_bytes())
            self.assertEqual(0o400, secret_path.stat().st_mode & 0o777)
            self.assertNotIn(secret, (state / ".env").read_text())
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_AUDIENCE,
                             env["DOCUMENT_INTELLIGENCE_OIDC_AUDIENCE"])
            self.assertEqual(stack.DOCUMENT_INTELLIGENCE_CLIENT,
                             env["MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_ID"])
            self.assertEqual("media-local", env["MEDIA_DOCUMENT_INTELLIGENCE_TENANT_ID"])
            self.assertEqual("false", env["MEDIA_DOCUMENT_INTELLIGENCE_ENABLED"])
            self.assertEqual("", env["MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT"])
            self.assertEqual(first_subject, env["MEDIA_DOCUMENT_INTELLIGENCE_SERVICE_SUBJECT"])
            self.assertFalse(any(method in {"POST", "PUT"} for method, _, _ in api_calls))

    def test_licensed_source_ingester_claims_require_exact_identity_and_narrow_roles(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.LICENSE_INGESTER_CLIENT,
            "sub": "licensed-source-ingester-sub", "aud": stack.AUDIENCE,
            "purpose": stack.LICENSE_INGESTER_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
            "realm_access": {"roles": [*stack.LICENSE_INGESTER_ROLES, "default-roles-ghatana-media"]},
        }
        self.assertTrue(stack._license_ingester_claims_valid(claims, claims["sub"], now))
        for field, value in (("azp", stack.LICENSE_REGISTRAR_CLIENT), ("purpose", stack.LICENSE_REGISTRAR_PURPOSE),
                             ("tenant_id", "tenant-other"), ("tenantId", "tenant-other")):
            with self.subTest(field=field):
                self.assertFalse(stack._license_ingester_claims_valid({**claims, field: value}, claims["sub"], now))
        broad = {**claims, "realm_access": {"roles": [*stack.LICENSE_INGESTER_ROLES,
                                                            stack.LICENSE_REGISTRAR_ROLE]}}
        self.assertFalse(stack._license_ingester_claims_valid(broad, claims["sub"], now))

    def test_product_license_registrar_claims_require_exact_client_tenant_permission_and_subject(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.PRODUCT_LICENSE_REGISTRAR_CLIENT,
            "sub": "product-license-registrar-sub", "aud": stack.AUDIENCE,
            "purpose": stack.PRODUCT_LICENSE_REGISTRAR_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
            "realm_access": {"roles": [*sorted(stack.PRODUCT_LICENSE_REGISTRAR_ROLES),
                                        "default-roles-ghatana-media"]},
        }
        self.assertTrue(stack._product_license_registrar_claims_valid(claims, claims["sub"], now))
        invalid = (
            {**claims, "azp": stack.LICENSE_REGISTRAR_CLIENT},
            {**claims, "tenant_id": "other-tenant"},
            {**claims, "tenantId": "other-tenant"},
            {**claims, "realm_access": {"roles": [stack.PRODUCT_LICENSE_REGISTRAR_ROLE,
                                                       "media:artifact:create"]}},
            {**claims, "realm_access": {"roles": [stack.PRODUCT_LICENSE_REGISTRAR_ROLE,
                                                       "default-roles-ghatana-media"]}},
            {**claims, "realm_access": {"roles": [stack.PRODUCT_LICENSE_REVOKE_ROLE,
                                                       "default-roles-ghatana-media"]}},
        )
        for changed in invalid:
            with self.subTest(claims=changed):
                self.assertFalse(stack._product_license_registrar_claims_valid(changed, claims["sub"], now))
        self.assertFalse(stack._product_license_registrar_claims_valid(claims, "different-subject", now))

    def test_product_license_registrar_is_a_distinct_narrow_confidential_client(self):
        client = stack._product_license_registrar_client("product-private-secret")
        self.assertEqual("media-license-registrar", client["clientId"])
        self.assertEqual("product-private-secret", client["secret"])
        self.assertFalse(client["publicClient"])
        self.assertFalse(client["standardFlowEnabled"])
        self.assertFalse(client["directAccessGrantsEnabled"])
        self.assertTrue(client["serviceAccountsEnabled"])
        self.assertNotEqual(stack.LICENSE_REGISTRAR_CLIENT, client["clientId"])
        mappers = {mapper["name"]: mapper for mapper in client["protocolMappers"]}
        self.assertIn("media-product-license-registrar-realm-roles", mappers)
        self.assertEqual(stack.PRODUCT_LICENSE_REGISTRAR_PURPOSE,
                         mappers["media-product-license-registrar-purpose"]["config"]["claim.value"])

    def test_compose_mounts_verified_source_catalog_read_only(self):
        source = stack.COMPOSE_FILE.read_text()
        self.assertIn("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE: /run/media/verified-source-license-catalog.json", source)
        self.assertIn("source: ${MEDIA_RUNTIME_CANDIDATE:-${MEDIA_LOCAL_DEV_ROOT}/runtime-unselected}/catalog.json", source)
        self.assertIn("target: /run/media/verified-source-license-catalog.json", source)
        self.assertIn("read_only: true", source)
        self.assertIn("create_host_path: false", source)
        self.assertIn("MEDIA_DEV_LICENSE_EVIDENCE_ROOT: /run/media/license-evidence", source)
        catalog_path = stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json"
        catalog = json.loads(catalog_path.read_text())
        evidence_paths = {
            reference.rsplit("repo:", 1)[1]
            for entry in catalog["entries"]
            for reference in (entry["verificationEvidenceRef"], entry["preparationManifestRef"])
            if "repo:" in reference
        }
        self.assertEqual(2, catalog["schemaVersion"])
        self.assertTrue(evidence_paths)
        self.assertIn(
            "      - type: bind\n"
            "        source: ${MEDIA_RUNTIME_CANDIDATE:-${MEDIA_LOCAL_DEV_ROOT}/runtime-unselected}/evidence\n"
            "        target: /run/media/license-evidence\n"
            "        read_only: true\n"
            "        bind:\n"
            "          create_host_path: false",
            source,
        )
        for relative in evidence_paths:
            self.assertTrue((stack.MEDIA_ROOT / relative).is_file(), relative)
        self.assertIn("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT: ${MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT:-}", source)
        self.assertIn("MEDIA_DEV_LICENSE_INPUT_SUBJECT: ${MEDIA_DEV_LICENSE_INPUT_SUBJECT:-}", source)
        self.assertIn("MEDIA_LICENSE_SOURCE_CATALOG_FILE: /run/media/verified-source-license-catalog.json", source)
        self.assertIn("MEDIA_LICENSE_EVIDENCE_ROOT: /run/media/license-evidence", source)
        self.assertIn("MEDIA_LICENSE_REGISTRAR_CLIENT_ID: media-license-registrar", source)
        self.assertIn("media-product-license-registrar-client-secret:/run/secrets/media-product-license-registrar-client-secret:ro", source)
        self.assertIn("MEDIA_RIGHTS_AUTHORITY: ${MEDIA_RIGHTS_AUTHORITY:-postgresql}", source)
        self.assertIn("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID: ${MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID:-postgresql-media-source-authorization}", source)

    def test_licensed_source_test_environment_pins_repository_evidence_root(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            secrets = state / "secrets"
            secrets.mkdir()
            registrar_secret = secrets / "media-license-source-registrar-client-secret"
            ingester_secret = secrets / "media-licensed-source-ingester-client-secret"
            product_registrar_secret = secrets / "media-product-license-registrar-client-secret"
            registrar_secret.write_text("test-registrar-secret")
            ingester_secret.write_text("test-ingester-secret")
            product_registrar_secret.write_text("test-product-registrar-secret")
            registrar_secret.chmod(0o400)
            ingester_secret.chmod(0o400)
            product_registrar_secret.chmod(0o400)
            env = {}
            with (
                mock.patch.object(stack, "_env_values", return_value={}),
                mock.patch.object(stack, "_ensure_license_registrar_identity", return_value="registrar-subject"),
                mock.patch.object(stack, "_ensure_license_ingester_identity", return_value="ingester-subject"),
                mock.patch.object(stack, "_read_private"),
            ):
                stack._licensed_source_test_environment(state, env)
            product_env = {}
            with (
                mock.patch.object(stack, "_env_values", return_value={}),
                mock.patch.object(stack, "_ensure_license_registrar_identity", return_value="registrar-subject"),
                mock.patch.object(stack, "_ensure_license_ingester_identity", return_value="ingester-subject"),
                mock.patch.object(stack, "_ensure_product_license_registrar_identity",
                                  return_value="product-registrar-subject") as ensure_product,
                mock.patch.object(stack, "_read_private"),
            ):
                stack._licensed_source_test_environment(state, product_env, include_product_license_registrar=True)
            product_registrar_secret_path = str(product_registrar_secret.resolve(strict=True))
            ensure_product.assert_called_once_with(state, {})

        self.assertEqual(str(stack.MEDIA_ROOT.resolve()), env["MEDIA_DEV_LICENSE_EVIDENCE_ROOT"])
        self.assertEqual(str(stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json"),
                         env["MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE"])
        self.assertNotIn("MEDIA_LICENSE_REGISTRAR_SUBJECT", env)
        self.assertEqual("product-registrar-subject", product_env["MEDIA_LICENSE_REGISTRAR_SUBJECT"])
        self.assertEqual(stack.PRODUCT_LICENSE_REGISTRAR_CLIENT,
                         product_env["MEDIA_LICENSE_REGISTRAR_CLIENT_ID"])
        self.assertEqual(
            "http://127.0.0.1:18180/realms/ghatana-media/protocol/openid-connect/token",
            product_env["MEDIA_LICENSE_REGISTRAR_TOKEN_URL"],
        )
        self.assertEqual(product_registrar_secret_path,
                         product_env["MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"])
        self.assertEqual(str(stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json"),
                         product_env["MEDIA_LICENSE_SOURCE_CATALOG_FILE"])
        self.assertEqual(str(stack.MEDIA_ROOT.resolve()), product_env["MEDIA_LICENSE_EVIDENCE_ROOT"])

    def test_compose_process_uses_target_subjects_instead_of_ambient_workload_overrides(self):
        with mock.patch.dict(os.environ, {
            "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT": "ambient-registrar-override",
            "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL": "https://attacker.example/token",
            "MEDIA_DEV_LICENSE_INPUT_SUBJECT": "ambient-ingester-override",
            "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL": "https://attacker.example/token",
            "MEDIA_LICENSE_REGISTRAR_SUBJECT": "ambient-product-registrar-override",
            "MEDIA_LICENSE_REGISTRAR_TOKEN_URL": "https://attacker.example/token",
        }):
            env = stack._compose_process_environment()
        self.assertNotIn("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", env)
        self.assertNotIn("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", env)
        self.assertNotIn("MEDIA_DEV_LICENSE_INPUT_SUBJECT", env)
        self.assertNotIn("MEDIA_DEV_LICENSE_INPUT_TOKEN_URL", env)
        self.assertNotIn("MEDIA_LICENSE_REGISTRAR_SUBJECT", env)
        self.assertNotIn("MEDIA_LICENSE_REGISTRAR_TOKEN_URL", env)
        self.assertEqual(os.environ.get("PATH"), env.get("PATH"))

    def test_port_preflight_uses_non_authoritative_registrar_subject_only_for_config(self):
        completed = subprocess.CompletedProcess([], 0, stdout=b'{"services":{}}', stderr=b"")
        with mock.patch.dict(os.environ, {
            "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT": "ambient-registrar-override",
            "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL": "https://attacker.example/token",
            "MEDIA_DEV_LICENSE_INPUT_SUBJECT": "ambient-ingester-override",
            "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL": "https://attacker.example/token",
            "MEDIA_LICENSE_REGISTRAR_SUBJECT": "ambient-product-registrar-override",
            "MEDIA_LICENSE_REGISTRAR_TOKEN_URL": "https://attacker.example/token",
        }), \
             mock.patch.object(stack, "_compose_args", return_value=["docker", "compose"]), \
             mock.patch.object(stack, "_run", return_value=completed) as run:
            result = stack._compose_config_for_port_preflight(
                pathlib.Path("/private-target"), pathlib.Path("/shared"))

        self.assertIs(completed, result)
        self.assertEqual("preflight-only-unresolved",
                         run.call_args.kwargs["env"]["MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"])
        self.assertEqual("preflight-only-unresolved",
                         run.call_args.kwargs["env"]["MEDIA_LICENSE_REGISTRAR_SUBJECT"])
        for token_url in ("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL",
                          "MEDIA_LICENSE_REGISTRAR_TOKEN_URL"):
            self.assertNotIn(token_url, run.call_args.kwargs["env"])
        self.assertNotIn("MEDIA_DEV_LICENSE_INPUT_SUBJECT", run.call_args.kwargs["env"])
        self.assertEqual(["docker", "compose", "config", "--format", "json"],
                         run.call_args.args[0])

    def test_local_license_permission_role_bootstrap_is_idempotent(self):
        role = {"id": "role-id", "name": stack.LICENSE_REGISTRAR_ROLE}
        with mock.patch.object(stack, "_api_json", side_effect=[(404, None), (201, None), (200, role)]) as api:
            self.assertEqual(role, stack._ensure_local_realm_role(
                "admin-token", stack.LICENSE_REGISTRAR_ROLE, "narrow registrar role"))
        self.assertEqual(["GET", "POST", "GET"], [call.args[0] for call in api.call_args_list])

        with mock.patch.object(stack, "_api_json", return_value=(200, role)) as api:
            self.assertEqual(role, stack._ensure_local_realm_role(
                "admin-token", stack.LICENSE_REGISTRAR_ROLE, "narrow registrar role"))
        api.assert_called_once()

    def test_keycloak_omitted_authorization_services_flag_matches_only_pinned_false_default(self):
        expected = stack._lifecycle_subscriber_client("private-test-secret")
        client = {key: value for key, value in expected.items() if key != "authorizationServicesEnabled"}

        self.assertTrue(stack._keycloak_client_field_matches(
            client, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "authorizationServicesEnabled": True}, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "authorizationServicesEnabled": None}, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "enabled": None}, "enabled", True))

    def test_lifecycle_subscriber_staging_leaves_worker_disabled_and_workspace_blank(self):
        env = {
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "stale-workspace",
        }

        stack._stage_lifecycle_subscriber_disabled(env)

        self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
        self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])

    def test_up_refuses_enabled_subscriber_without_owner_snapshot_inputs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            target = {"sharedRoot": str(root / "shared")}
            stack._write_private(state / "target.json", json.dumps(target), 0o600)
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "workspace-id",
            })

            with mock.patch.object(stack, "_run") as run:
                with self.assertRaisesRegex(
                        stack.StackError, "requires an owner policy snapshot path and SHA-256"):
                    stack.up_target(state, pathlib.Path(target["sharedRoot"]))
            run.assert_not_called()

    def test_up_builds_current_auth_gateway_before_starting_services(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
                "tenant": "media-local",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            calls = []
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}

            def compose(_state, _shared, args, **_kwargs):
                calls.append(("compose", args))
                if args == ["config", "--format", "json"]:
                    return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")
                return subprocess.CompletedProcess([], 0, stdout=b"", stderr=b"")

            def run(args, **_kwargs):
                calls.append(("run", args))
                if args[:2] == ["docker", "compose"] and args[-3:] == ["config", "--format", "json"]:
                    return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"same-project-container\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"same-project-container\tlocal-media-test\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")

            ingester_membership = {
                "action": "grant", "tenantId": "media-local", "workspaceId": "ingester-workspace",
                "principalId": "oidc:issuer-hash:licensed-source-ingester-sub", "requestId": "request-id",
                "expectedRevision": "0", "scopes": stack.LICENSE_INGESTER_SCOPES,
                "expiresAt": "2099-12-31T23:59:59Z",
            }

            def apply_membership(_state, _shared, request, _target):
                calls.append(("membership", request))
                return {"status": "APPLIED", "membershipRevision": "1"}

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_require_runtime_candidate"),  \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run) as run_mock, \
                 mock.patch.dict(os.environ, {"MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT": "ambient-override"}), \
                 mock.patch.object(stack, "_ensure_document_intelligence_identity"), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_ensure_license_registrar_identity",
                                   return_value="license-registrar-sub") as ensure_registrar, \
                 mock.patch.object(stack, "_ensure_product_license_registrar_identity",
                                   return_value="product-license-registrar-sub") as ensure_product_registrar, \
                 mock.patch.object(stack, "_ensure_license_ingester_identity",
                                   return_value="licensed-source-ingester-sub") as ensure_ingester, \
                 mock.patch.object(stack, "_license_ingester_membership_request",
                                   return_value=ingester_membership) as membership_request, \
                 mock.patch.object(stack, "_apply_membership_grant", side_effect=apply_membership) as apply_grant, \
                 mock.patch.object(stack, "_exec_migrations_and_bind"), \
                 mock.patch.object(stack, "_wait_http") as wait_shared_health, \
                 mock.patch.object(stack, "_wait_media_readiness", return_value={
                     "readinessScope": "CORE_EXECUTION",
                     "coreExecutionReady": True,
                     "fullProductReady": False,
                 }) as wait_media, \
                 contextlib.redirect_stdout(io.StringIO()) as stdout:
                stack.up_target(state, shared)

            build_index = calls.index(("compose", ["build", "auth-gateway"]))
            up_index = next(index for index, (kind, args) in enumerate(calls)
                            if kind == "run" and args[-5:] == ["up", "-d", "auth-gateway", "shared-https", "media"])
            membership_index = next(index for index, (kind, _args) in enumerate(calls) if kind == "membership")
            restart_index = next(index for index, (kind, args) in enumerate(calls)
                                 if kind == "run" and args[-2:] == ["restart", "media"])
            self.assertLess(build_index, up_index)
            self.assertLess(up_index, membership_index)
            self.assertLess(membership_index, restart_index)
            compose_runs = [call for call in run_mock.call_args_list
                            if call.args[0][:2] == ["docker", "compose"]]
            self.assertTrue(compose_runs)
            preflight_config_runs = [call for call in compose_runs
                                     if call.args[0][-3:] == ["config", "--format", "json"]]
            self.assertEqual(1, len(preflight_config_runs))
            self.assertEqual("preflight-only-unresolved", preflight_config_runs[0].kwargs["env"].get(
                "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"))
            self.assertEqual("preflight-only-unresolved", preflight_config_runs[0].kwargs["env"].get(
                "MEDIA_LICENSE_REGISTRAR_SUBJECT"))
            operational_compose_runs = [call for call in compose_runs if call not in preflight_config_runs]
            self.assertTrue(all("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT" not in call.kwargs["env"]
                                for call in operational_compose_runs))
            self.assertTrue(all("MEDIA_LICENSE_REGISTRAR_SUBJECT" not in call.kwargs["env"]
                                for call in operational_compose_runs))
            install_tls.assert_called_once()
            ensure_registrar.assert_called_once_with(state, stack._env_values(state))
            ensure_product_registrar.assert_called_once_with(state, stack._env_values(state))
            ensure_ingester.assert_called_once_with(state, stack._env_values(state))
            membership_request.assert_called_once_with(state, mock.ANY, "licensed-source-ingester-sub")
            apply_grant.assert_called_once_with(state, shared, ingester_membership, mock.ANY)
            self.assertEqual("1", stack._load_json(state / "target.json")[
                "licensedSourceIngesterMembershipRevision"])
            self.assertEqual(2, wait_shared_health.call_count)
            wait_shared_health.assert_called_with(
                "https://127.0.0.1:18443/health", timeout=180,
                ca_path=state / "certs/shared-https.crt")
            wait_media.assert_called_once_with("http://127.0.0.1:18090/health/ready", timeout=180)
            self.assertIn("CORE_EXECUTION; fullProductReady=false", stdout.getvalue())

    def test_up_refuses_port_owned_by_another_compose_project_before_build_or_containers(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}
            commands = []

            def compose(_state, _shared, args, **_kwargs):
                commands.append(("compose", args))
                return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")

            def run(args, **_kwargs):
                commands.append(("run", args))
                if args[:2] == ["docker", "info"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"other-container-id\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"other-container-id\tother-compose-project\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                self.fail(f"unexpected command in offline preflight: {args}")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_require_runtime_candidate"),  \
                 mock.patch.object(stack, "_compose_config_for_port_preflight",
                                   return_value=subprocess.CompletedProcess(
                                       [], 0, stdout=json.dumps(config).encode(), stderr=b"")), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(
                        stack.StackError,
                        r"required local loopback port 18180 is already owned by project other-compose-project"):
                    stack.up_target(state, shared)

            self.assertNotIn(("compose", ["build", "auth-gateway"]), commands)
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_up_refuses_unlabeled_container_port_and_reports_short_container_id(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}
            commands = []

            def compose(_state, _shared, args, **_kwargs):
                commands.append(("compose", args))
                return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")

            def run(args, **_kwargs):
                commands.append(("run", args))
                if args[:2] == ["docker", "info"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"0123456789abcdef\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"0123456789abcdef\t<unlabelled>\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                self.fail(f"unexpected command in offline preflight: {args}")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_require_runtime_candidate"),  \
                 mock.patch.object(stack, "_compose_config_for_port_preflight",
                                   return_value=subprocess.CompletedProcess(
                                       [], 0, stdout=json.dumps(config).encode(), stderr=b"")), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(
                        stack.StackError,
                        r"required local loopback port 18180 is already owned by project <unlabelled> "
                        r"\(container 0123456789ab\)"):
                    stack.up_target(state, shared)

            self.assertNotIn(("compose", ["build", "auth-gateway"]), commands)
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_preflight_detects_listener_outside_selected_docker_context(self):
        with stack.socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            port = listener.getsockname()[1]
            config = {"services": {"media": {"ports": [{"published": str(port)}]}}}
            with (mock.patch.object(stack, "_load_json", return_value={"composeProject": "local-media"}),
                  mock.patch.object(stack, "_compose_config_for_port_preflight", return_value=subprocess.CompletedProcess(
                      [], 0, stdout=json.dumps(config).encode())),
                  mock.patch.object(stack, "_run", return_value=subprocess.CompletedProcess([], 0, stdout=b""))):
                with self.assertRaisesRegex(stack.StackError, f"port {port} is unavailable"):
                    stack._preflight_compose_ports(pathlib.Path("."), pathlib.Path("."))
                listener.close()
                stack._preflight_compose_ports(pathlib.Path("."), pathlib.Path("."))

    def test_up_does_not_start_services_when_auth_gateway_build_fails(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            run = mock.Mock(side_effect=lambda args, **_kwargs: subprocess.CompletedProcess(
                [], 0, stdout=b"" if args == ["docker", "ps", "--quiet"] else b"local", stderr=b""))
            config = {"services": {"keycloak": {"ports": [{"published": "0"}]}}}
            compose_calls = []

            def compose(_state, _shared, args, **_kwargs):
                compose_calls.append(args)
                if args == ["config", "--format", "json"]:
                    return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")
                raise stack.StackError("build failed")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_require_runtime_candidate"),  \
                 mock.patch.object(stack, "_compose_config_for_port_preflight",
                                   return_value=subprocess.CompletedProcess(
                                       [], 0, stdout=json.dumps(config).encode(), stderr=b"")), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(stack.StackError, "build failed"):
                    stack.up_target(state, shared)

            self.assertEqual([["build", "auth-gateway"]], compose_calls)
            self.assertEqual(1, run.call_count)  # Docker info, no fixed host port.
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_owner_policy_snapshot_requires_both_inputs_and_exact_digest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            snapshot = root / "owner-policy.json"
            snapshot.write_bytes(b'{"policy":"owner-provided"}\n')
            digest = hashlib.sha256(snapshot.read_bytes()).hexdigest()

            self.assertIsNone(stack._require_lifecycle_subscriber_policy_configuration({
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
            }))
            for env in (
                {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                 "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot)},
                {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
                 "MEDIA_POLICY_SNAPSHOT_SHA256": digest},
            ):
                with self.subTest(env=env), self.assertRaisesRegex(
                        stack.StackError, "configured together|requires an owner policy"):
                    stack._require_lifecycle_subscriber_policy_configuration(env)

            with self.assertRaisesRegex(stack.StackError, "64 lowercase hexadecimal"):
                stack._owner_policy_snapshot_configuration({
                    "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                    "MEDIA_POLICY_SNAPSHOT_SHA256": "A" * 64,
                })
            with self.assertRaisesRegex(stack.StackError, "SHA-256 does not match"):
                stack._owner_policy_snapshot_configuration({
                    "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                    "MEDIA_POLICY_SNAPSHOT_SHA256": "0" * 64,
                })

    def test_owner_policy_snapshot_rejects_relative_missing_symlink_directory_and_oversize_paths(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            regular = root / "owner-policy.json"
            regular.write_bytes(b"policy")
            digest = hashlib.sha256(regular.read_bytes()).hexdigest()
            symlink = root / "owner-policy-link.json"
            symlink.symlink_to(regular)
            oversized = root / "oversized-policy.json"
            oversized.write_bytes(b"x" * (stack.MAX_OWNER_POLICY_SNAPSHOT_BYTES + 1))

            for path in (pathlib.Path("relative-policy.json"), root / "missing.json",
                         symlink, root, oversized):
                with self.subTest(path=path), self.assertRaises(stack.StackError):
                    stack._owner_policy_snapshot_configuration({
                        "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(path),
                        "MEDIA_POLICY_SNAPSHOT_SHA256": digest,
                    })

    def test_valid_owner_policy_snapshot_adds_read_only_mount_and_media_path_and_digest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared_compose = root / "shared/shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({"composeProject": "media-local-test"}))
            snapshot = root / "owner-policy.json"
            snapshot.write_bytes(b'{"policy":"owner-provided"}\n')
            digest = hashlib.sha256(snapshot.read_bytes()).hexdigest()
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "workspace-id",
                "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                "MEDIA_POLICY_SNAPSHOT_SHA256": digest,
            })

            config = stack._require_lifecycle_subscriber_policy_configuration(stack._env_values(state))
            self.assertEqual((str(snapshot), digest), config)
            args = stack._compose_args(state, shared_compose.parent.parent.parent,
                                       owner_policy_snapshot=config is not None)
            self.assertIn(str(stack.OWNER_POLICY_COMPOSE_FILE), args)

            source = stack.OWNER_POLICY_COMPOSE_FILE.read_text()
            self.assertIn("MEDIA_POLICY_SNAPSHOT_PATH: /run/media/owner-policy-snapshot.json", source)
            self.assertIn("MEDIA_POLICY_SNAPSHOT_SHA256: ${MEDIA_POLICY_SNAPSHOT_SHA256:?", source)
            self.assertIn("source: ${MEDIA_POLICY_SNAPSHOT_HOST_PATH:?", source)
            self.assertIn("target: /run/media/owner-policy-snapshot.json", source)
            self.assertIn("read_only: true", source)
            self.assertIn("create_host_path: false", source)

    def test_source_rights_allowlist_is_optional_and_requires_one_exact_target(self):
        target_id = "0123456789abcdef"
        target = {
            "id": target_id,
            "mediaDatabase": "media_" + target_id,
            "bucket": "media-local-" + target_id,
        }
        env = {
            "MEDIA_DB_URL": f"jdbc:postgresql://db:5432/media_{target_id}?sslmode=verify-full&sslrootcert=/run/media/ca.crt",
            "MEDIA_BUCKET": "media-local-" + target_id,
        }
        self.assertIsNone(stack._source_rights_allowlist_configuration(env, target))

        expected = stack._expected_source_rights_target(target, env)
        document = {"schema": stack.SOURCE_RIGHTS_ALLOWLIST_SCHEMA, "targets": [expected]}
        raw = json.dumps(document, separators=(",", ":")).encode()
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared_compose = root / "shared/shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({"composeProject": "media-local-test"}))
            stack._write_private(state / ".env", "MEDIA_LOCAL_DEV_ROOT=" + str(state) + "\n")
            host_file = root / "root-owned-allowlist.json"
            env[stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV] = str(host_file)
            with mock.patch.object(stack, "_read_root_owned_source_rights_allowlist", return_value=raw):
                self.assertEqual(str(host_file), stack._source_rights_allowlist_configuration(env, target))

            args = stack._compose_args(state, shared_compose.parent.parent.parent, source_rights_allowlist=True)
            self.assertIn(str(stack.SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE), args)

        self.assertEqual(expected, document["targets"][0])

    def test_source_rights_allowlist_rejects_malformed_stale_or_broad_bindings(self):
        target_id = "0123456789abcdef"
        target = {
            "id": target_id,
            "mediaDatabase": "media_" + target_id,
            "bucket": "media-local-" + target_id,
        }
        env = {
            "MEDIA_DB_URL": f"jdbc:postgresql://db:5432/media_{target_id}?sslmode=verify-full&sslrootcert=/run/media/ca.crt",
            "MEDIA_BUCKET": "media-local-" + target_id,
        }
        expected = stack._expected_source_rights_target(target, env)
        valid = {"schema": stack.SOURCE_RIGHTS_ALLOWLIST_SCHEMA, "targets": [expected]}
        stack._parse_source_rights_allowlist(json.dumps(valid).encode(), expected)

        mismatched_target = {**expected, "s3Bucket": "another-bucket"}
        cases = (
            b"{",
            b'{"schema":"wrong","targets":[]}',
            b'{"schema":"media.dev.source-rights-target-allowlist.v1","schema":"duplicate","targets":[]}',
            json.dumps({**valid, "targets": [expected, expected]}).encode(),
            json.dumps({"schema": valid["schema"], "targets": [mismatched_target]}).encode(),
            json.dumps({**valid, "unexpected": True}).encode(),
            b"x" * (stack.MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES + 1),
        )
        for raw in cases:
            with self.subTest(raw_length=len(raw)), self.assertRaises(stack.StackError):
                stack._parse_source_rights_allowlist(raw, expected)

        with self.assertRaisesRegex(stack.StackError, "absolute"):
            stack._source_rights_allowlist_configuration({
                **env, stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV: "relative/allowlist.json",
            }, target)
        with tempfile.TemporaryDirectory() as temp:
            ordinary_file = pathlib.Path(temp) / "allowlist.json"
            ordinary_file.write_text(json.dumps(valid))
            with self.assertRaises(stack.StackError):
                stack._read_root_owned_source_rights_allowlist(ordinary_file)

    def test_source_rights_allowlist_up_preflight_fails_before_docker_and_override_is_read_only(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            stack._write_private(state / "target.json", json.dumps({
                "id": "0123456789abcdef", "mediaDatabase": "media_0123456789abcdef",
                "bucket": "media-local-0123456789abcdef", "composeProject": "media-local-test",
            }))
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
                stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV: "relative/allowlist.json",
            })
            with mock.patch.object(stack, "_run") as run:
                with self.assertRaisesRegex(stack.StackError, "must be absolute"):
                    stack.up_target(state, shared)
                run.assert_not_called()

            source = stack.SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE.read_text()
            self.assertIn("MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE: /run/media/source-rights-target-allowlist.json", source)
            self.assertIn("${MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_HOST_PATH:?", source)
            self.assertIn("target: /run/media/source-rights-target-allowlist.json", source)
            self.assertIn("read_only: true", source)
            self.assertIn("create_host_path: false", source)

    def test_lifecycle_subscriber_command_stages_grant_without_enabling_worker(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, _, _, owner_request, target = self._owner_target_fixture(pathlib.Path(temp))
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "stale-workspace",
            })
            grants = [
                {"scopes": stack.OWNER_SCOPES},
                {"scopes": stack.LIFECYCLE_SUBSCRIBER_SCOPES},
            ]
            stdout = io.StringIO()
            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_lifecycle_subscriber_identity",
                                   return_value="subscriber-service-account-subject"), \
                 mock.patch.object(stack, "_apply_membership_grant", side_effect=grants) as apply_grant, \
                 contextlib.redirect_stdout(stdout):
                stack.lifecycle_subscriber_target(state, shared, "media-owner")

            env = stack._env_values(state)
            self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
            self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])
            self.assertIn("remains disabled", stdout.getvalue())
            self.assertEqual(2, apply_grant.call_count)
            self.assertEqual(stack.LIFECYCLE_SUBSCRIBER_SCOPES,
                             apply_grant.call_args_list[1].args[2]["scopes"])
            self.assertEqual(owner_request["workspaceId"],
                             stack._load_json(state / "target.json")["lifecycleSubscriberWorkspaceId"])

    def test_new_owner_can_select_vision_in_initial_grant(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, _, target = self._owner_target_fixture(pathlib.Path(temp))
            owner_file.with_name(owner_file.stem + "-membership-request.json").unlink()
            with (mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_verify_compose_paths"),
                  mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)),
                  mock.patch.object(stack, "_compose", side_effect=lambda *a, **kw: self._membership_result(
                      json.loads(kw["input_bytes"]), target)) as compose,
                  contextlib.redirect_stdout(io.StringIO())):
                stack.owner_target(state, shared, "media-owner", "media-local", initial_vision_scope=True)
                initial = json.loads(compose.call_args.kwargs["input_bytes"])
                self.assertEqual(initial["expectedRevision"], "0")
                self.assertEqual(initial["scopes"], stack.VISION_OWNER_SCOPES)
                self.assertEqual(initial, stack._owner_workspace_request(state, "media-owner"))
                stack.owner_target(state, shared, "media-owner", "media-local")
                self.assertEqual(initial, json.loads(compose.call_args.kwargs["input_bytes"]))
                stack.owner_target(state, shared, "media-owner", "media-local", initial_vision_scope=True)
                self.assertEqual(initial, json.loads(compose.call_args.kwargs["input_bytes"]))

    def test_existing_initial_owner_vision_update_uses_confirmed_revision(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, original, target = self._owner_target_fixture(pathlib.Path(temp))
            with (mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_verify_compose_paths"),
                  mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)),
                  mock.patch.object(stack, "_apply_membership_grant") as admin,
                  mock.patch.object(stack, "_compose", side_effect=lambda *a, **kw: self._membership_result(
                      json.loads(kw["input_bytes"]), target)) as compose,
                  contextlib.redirect_stdout(io.StringIO())):
                with self.assertRaisesRegex(stack.StackError, "update-vision-scope"):
                    stack.owner_target(state, shared, "media-owner", "media-local", initial_vision_scope=True)
                compose.assert_not_called()
                stack.owner_target(state, shared, "media-owner", "media-local", update_vision_scope=True)
                self.assertEqual(admin.call_args.args[2], original)
                updated = json.loads(compose.call_args.kwargs["input_bytes"])
                self.assertEqual(updated["expectedRevision"], "1")
                self.assertEqual(updated["scopes"], stack.VISION_OWNER_SCOPES)
                self.assertEqual(updated["expiresAt"], original["expiresAt"])
                self.assertNotEqual(updated["requestId"], original["requestId"])
                self.assertEqual(updated, stack._owner_workspace_request(state, "media-owner"))
                stack.owner_target(state, shared, "media-owner", "media-local")
                self.assertEqual(updated, json.loads(compose.call_args.kwargs["input_bytes"]))
                admin.assert_called_once()
                updated["workspaceId"] = "different"
                stack._write_private(owner_file.with_name(owner_file.stem + "-membership-request-vision-r2.json"),
                                     json.dumps(updated), 0o400)
                with self.assertRaises(stack.StackError):
                    stack._owner_workspace_request(state, "media-owner")

    def test_vision_owner_update_preserves_binding_and_requires_admin_readback(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, original, target = self._owner_target_fixture(pathlib.Path(temp))
            original["scopes"] = stack.PRE_MULTIMODAL_OWNER_SCOPES
            stack._write_private(owner_file.with_name(owner_file.stem + "-membership-request.json"),
                                 json.dumps(original), 0o400)
            prior = {**original, "requestId": "01a4d470-f9e6-41f5-896b-31d52905f477", "expectedRevision": "1"}
            current = {**prior, "requestId": "a3efef78-4c10-4cea-9b08-9c11c909711b",
                       "expectedRevision": "2", "scopes": stack.OWNER_SCOPES}
            for suffix, request in (("r2", prior), ("r3", current)):
                stack._write_private(owner_file.with_name(owner_file.stem + "-membership-request-" + suffix + ".json"),
                                     json.dumps(request), 0o400)
            def apply_grant(_state, _shared, request, _target):
                return {"scopes": request["scopes"]}
            with (mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_verify_compose_paths"),
                  mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)),
                  mock.patch.object(stack, "_apply_membership_grant", side_effect=apply_grant) as admin,
                  mock.patch.object(stack, "_compose", side_effect=lambda *a, **kw: self._membership_result(
                      json.loads(kw["input_bytes"]), target)) as compose,
                  contextlib.redirect_stdout(io.StringIO())):
                stack.owner_target(state, shared, "media-owner", "media-local", update_vision_scope=True)
            self.assertEqual(admin.call_args.args[2], current)
            updated = json.loads(compose.call_args.kwargs["input_bytes"])
            self.assertEqual(updated["scopes"], stack.VISION_OWNER_SCOPES)
            self.assertEqual(updated["expiresAt"], original["expiresAt"])
            self.assertEqual(updated["expectedRevision"], "3")
            self.assertEqual(updated, stack._owner_workspace_request(state, "media-owner"))
            updated["expiresAt"] = "2099-01-01T00:00:00Z"
            stack._write_private(owner_file.with_name(owner_file.stem + "-membership-request-r4.json"),
                                 json.dumps(updated), 0o400)
            with self.assertRaises(stack.StackError):
                stack._owner_workspace_request(state, "media-owner")

    def test_owner_target_requires_exact_active_target_bound_grant_readback(self):
        invalid_readbacks = (
            {"action": "REVOKE"},
            {"membershipRevision": None},
            {"membershipState": "EXPIRED"},
            {"scopes": ["media.operation-slice.list-projects.v1"]},
            {"scopes": sorted(stack.OWNER_SCOPES) + [stack.OWNER_SCOPES[0]]},
            {"targetBindingRef": "sha256:" + "b" * 64},
        )
        cases = [(None, "APPLIED"), *((overrides, "APPLIED") for overrides in invalid_readbacks),
                 (None, "REJECTED")]
        for overrides, status in cases:
            with self.subTest(readback=overrides, status=status), tempfile.TemporaryDirectory() as temp:
                state, shared, owner_file, subject, request, target = self._owner_target_fixture(pathlib.Path(temp))
                result = self._membership_result(
                    request, target, status=status, readback_overrides=overrides)
                with mock.patch.object(stack, "_env_values", return_value={}), \
                     mock.patch.object(stack, "_verify_compose_paths"), \
                     mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                     mock.patch.object(stack, "_compose", return_value=result) as compose, \
                     contextlib.redirect_stdout(io.StringIO()):
                    if overrides is None and status == "APPLIED":
                        stack.owner_target(state, shared, "media-owner", "media-local")
                    else:
                        with self.assertRaisesRegex(stack.StackError, "exact target-bound membership grant"):
                            stack.owner_target(state, shared, "media-owner", "media-local")
                compose.assert_called_once()
                self.assertEqual(json.dumps(request, separators=(",", ":")).encode(),
                                 compose.call_args.kwargs["input_bytes"])

    def test_existing_owner_scope_update_is_cas_bound_immutable_and_idempotent(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, current, target = self._owner_target_fixture(pathlib.Path(temp))
            original = {**current, "scopes": stack.LEGACY_OWNER_SCOPES}
            request_path = owner_file.with_name(owner_file.stem + "-membership-request.json")
            stack._write_private(request_path, json.dumps(original), 0o400)

            request = stack._owner_scope_update_request(state, "media-owner", original)
            retry = stack._owner_scope_update_request(state, "media-owner", original)
            self.assertEqual(request, retry)
            self.assertEqual("1", request["expectedRevision"])
            self.assertEqual(stack.OWNER_SCOPES, request["scopes"])
            self.assertEqual(original["expiresAt"], request["expiresAt"])
            self.assertNotEqual(original["requestId"], request["requestId"])
            update_path = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
            self.assertEqual(0o400, update_path.stat().st_mode & 0o777)
            self.assertEqual(request, stack._owner_workspace_request(state, "media-owner"))

            applied = self._membership_result(request, target)
            with mock.patch.object(stack, "_env_values", return_value={}), \
                 mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                 mock.patch.object(stack, "_compose", return_value=applied) as compose, \
                 contextlib.redirect_stdout(io.StringIO()):
                stack.owner_target(state, shared, "media-owner", "media-local", update_shared_scopes=True)
            compose.assert_called_once()
            self.assertEqual(request, json.loads(compose.call_args.kwargs["input_bytes"]))

    def test_existing_pre_multimodal_owner_membership_upgrades_with_exact_durable_readback(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, original, target = self._owner_target_fixture(pathlib.Path(temp))
            original = {**original, "scopes": stack.PRE_MULTIMODAL_OWNER_SCOPES}
            original_path = owner_file.with_name(owner_file.stem + "-membership-request.json")
            stack._write_private(original_path, json.dumps(original), 0o400)
            prior = {
                **original,
                "requestId": "01a4d470-f9e6-41f5-896b-31d52905f477",
                "expectedRevision": "1",
                "scopes": stack.PRE_MULTIMODAL_OWNER_SCOPES,
            }
            prior_path = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
            stack._write_private(prior_path, json.dumps(prior), 0o400, exclusive=True)
            with (mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "_verify_compose_paths"),
                  mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)),
                  mock.patch.object(stack, "_compose", return_value=self._membership_result(
                      prior, target, status="REPLAYED")) as compose,
                  contextlib.redirect_stdout(io.StringIO())):
                stack.owner_target(state, shared, "media-owner", "media-local")
            self.assertEqual(prior, json.loads(compose.call_args.kwargs["input_bytes"]))
            self.assertFalse(owner_file.with_name(owner_file.stem + "-membership-request-r3.json").exists())

            request = stack._owner_scope_update_request(state, "media-owner", original)
            self.assertEqual("2", request["expectedRevision"])
            self.assertEqual(stack.OWNER_SCOPES, request["scopes"])
            self.assertEqual(original["expiresAt"], request["expiresAt"])
            self.assertNotEqual(prior["requestId"], request["requestId"])
            update_path = owner_file.with_name(owner_file.stem + "-membership-request-r3.json")
            self.assertEqual(0o400, update_path.stat().st_mode & 0o777)
            self.assertEqual(request, stack._owner_workspace_request(state, "media-owner"))

            applied = self._membership_result(request, target)
            with mock.patch.object(stack, "_env_values", return_value={}), \
                 mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                 mock.patch.object(stack, "_compose", return_value=applied) as compose, \
                 contextlib.redirect_stdout(io.StringIO()):
                stack.owner_target(state, shared, "media-owner", "media-local", update_shared_scopes=True)
            compose.assert_called_once()
            self.assertEqual(request, json.loads(compose.call_args.kwargs["input_bytes"]))

            replayed = self._membership_result(request, target, status="REPLAYED")
            with mock.patch.object(stack, "_env_values", return_value={}), \
                 mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                 mock.patch.object(stack, "_compose", return_value=replayed) as compose, \
                 contextlib.redirect_stdout(io.StringIO()):
                stack.owner_target(state, shared, "media-owner", "media-local")
            compose.assert_called_once()
            self.assertEqual(request, json.loads(compose.call_args.kwargs["input_bytes"]))

    def test_owner_scope_update_refuses_changed_original_binding(self):
        with tempfile.TemporaryDirectory() as temp:
            state, _, owner_file, _, current, _ = self._owner_target_fixture(pathlib.Path(temp))
            original = {**current, "scopes": stack.LEGACY_OWNER_SCOPES}
            request_path = owner_file.with_name(owner_file.stem + "-membership-request.json")
            stack._write_private(request_path, json.dumps(original), 0o400)
            update = stack._owner_scope_update_request(state, "media-owner", original)
            changed = {**original, "workspaceId": original["workspaceId"] + ".other"}
            with self.assertRaisesRegex(stack.StackError, "not bound to the local owner workspace"):
                stack._owner_scope_update_request(state, "media-owner", changed)
            update_path = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
            self.assertEqual(update, stack._load_json(update_path))

    def test_lifecycle_subscriber_rechecks_owner_grant_before_subscriber_grant(self):
        cases = ((True, None), (False, {"targetBindingRef": "sha256:" + "b" * 64}))
        for missing, overrides in cases:
            with self.subTest(readback=overrides), tempfile.TemporaryDirectory() as temp:
                state, shared, _, _, owner_request, target = self._owner_target_fixture(pathlib.Path(temp))
                stack._write_private(state / ".env", "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED=false\n", 0o600)
                result = self._membership_result(
                    owner_request, target, readback_overrides=overrides, missing_readback=missing)
                with mock.patch.object(stack, "_verify_compose_paths"), \
                     mock.patch.object(stack, "_compose", return_value=result) as compose, \
                     mock.patch.object(stack, "_ensure_lifecycle_subscriber_identity") as identity, \
                     mock.patch.object(stack, "_lifecycle_subscriber_membership_request") as subscriber_request:
                    with self.assertRaisesRegex(stack.StackError, "exact target-bound membership grant"):
                        stack.lifecycle_subscriber_target(state, shared, "media-owner")
                compose.assert_called_once()
                identity.assert_not_called()
                subscriber_request.assert_not_called()

    def test_target_binding_is_immutable_and_bound_to_database_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            shared = root / "shared"
            (shared / "shared-services/auth-gateway/src/main/resources/db/migration/auth-gateway").mkdir(parents=True)
            (shared / "platform/java/audit/src/main/resources/db/migration/audit").mkdir(parents=True)
            (shared / "shared-services/auth-gateway/docker-compose.yml").write_text("services: {}\n")
            state = root / "operator-state"
            with mock.patch.object(stack, "_docker_context_endpoint", return_value="unix:///local/docker.sock"):
                stack.init_target(state, shared, new_local_target=True)
            stack._target_binding(state, shared, "1234567890123456789")
            target = stack._load_json(state / "target.json")
            payload = json.loads((state / "shared-bootstrap/target-binding.json").read_text())
            self.assertEqual("1234567890123456789", payload["serverSystemIdentifier"])
            self.assertEqual("DEVELOPMENT", payload["environment"])
            self.assertEqual("auth", payload["databaseName"])
            self.assertEqual(64, len(target["leafCertificateSha256"]))
            self.assertRegex(target["deployerPublicKeySha256"], r"^sha256:[0-9a-f]{64}$")
            bootstrap_path = state / "shared-bootstrap/membership-admin-bootstrap.json"
            bootstrap = json.loads(bootstrap_path.read_text())
            self.assertEqual(target["deployerPublicKeySha256"], bootstrap["deployerPublicKeySha256"])
            for name in ("auth-gateway-workspace-provisioner-username",
                         "auth-gateway-workspace-provisioner-password"):
                self.assertEqual((state / "secrets" / name).read_bytes(),
                                 (state / "shared-bootstrap" / name).read_bytes())
                self.assertEqual(0o400, (state / "shared-bootstrap" / name).stat().st_mode & 0o777)
            # Same exact identity reuses the immutable binding and signature.
            stack._target_binding(state, shared, "1234567890123456789")
            # Existing targets with the original raw-hex pin normalize without
            # changing the signed payload, certificate, key, or DB identity.
            target["deployerPublicKeySha256"] = target["deployerPublicKeySha256"].removeprefix("sha256:")
            bootstrap["deployerPublicKeySha256"] = bootstrap["deployerPublicKeySha256"].removeprefix("sha256:")
            stack._write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
            stack._write_private(bootstrap_path, json.dumps(bootstrap, indent=2, sort_keys=True) + "\n", 0o400)
            stack._target_binding(state, shared, "1234567890123456789")
            target = stack._load_json(state / "target.json")
            bootstrap = json.loads(bootstrap_path.read_text())
            self.assertEqual(target["deployerPublicKeySha256"], bootstrap["deployerPublicKeySha256"])
            self.assertRegex(target["deployerPublicKeySha256"], r"^sha256:[0-9a-f]{64}$")
            with self.assertRaises(stack.StackError):
                stack._target_binding(state, shared, "2234567890123456789")

    def test_existing_target_cannot_be_reinitialized(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "target"
            state.mkdir()
            with mock.patch.object(stack, "_docker_context_endpoint") as context:
                with self.assertRaisesRegex(stack.StackError, "reinitialization is refused"):
                    stack.init_target(state, pathlib.Path(temp), new_local_target=True)
                context.assert_not_called()

    def test_remote_docker_context_is_refused(self):
        calls = [
            mock.Mock(stdout=b"remote-prod\n"),
            mock.Mock(stdout=b'[{"Endpoints":{"docker":{"Host":"tcp://prod.example:2376"}}}]'),
        ]
        with mock.patch.object(stack, "_run", side_effect=calls):
            with self.assertRaisesRegex(stack.StackError, "remote Docker contexts are refused"):
                stack._docker_context_endpoint()

    def test_runner_rejects_arbitrary_selector_before_gradle(self):
        with mock.patch.object(stack, "_run") as run:
            with self.assertRaises(stack.StackError):
                stack.run_test("; rm -rf /")
            run.assert_not_called()

    def test_journey_selectors_come_only_from_the_validated_manifest(self):
        output = json.dumps({
            "journeyId": "J-03",
            "testSelectors": ["com.ghatana.media.integration.SampleIT.exactMethod"],
            "requirements": {
                "needsLocalModel": False, "needsChromium": False, "needsNode": False,
                "needsFfmpeg": True, "requiresVerifiedLicenseCatalog": True,
            },
        })
        with mock.patch.object(stack.subprocess, "run", return_value=subprocess.CompletedProcess(
                ["node"], 0, output, "")) as run:
            selectors, requires_license = stack._journey_test_selectors("J-03")
            self.assertEqual((("com.ghatana.media.integration.SampleIT", "exactMethod"),), selectors)
            self.assertTrue(requires_license)
        self.assertEqual(["node", str(stack.MEDIA_ROOT / "scripts/check-journey-selectors.mjs"),
                          "--print", "J-03", "--json"], run.call_args.args[0])
        self.assertFalse(run.call_args.kwargs.get("shell", False))

        with mock.patch.object(stack.subprocess, "run", return_value=subprocess.CompletedProcess(
                ["node"], 0, json.dumps({
                    "journeyId": "J-03",
                    "testSelectors": ["org.example.UntrustedIT"],
                    "requirements": {
                        "needsLocalModel": False, "needsChromium": False, "needsNode": False,
                        "needsFfmpeg": False, "requiresVerifiedLicenseCatalog": False,
                    },
                }), "")):
            with self.assertRaisesRegex(stack.StackError, "out-of-scope"):
                stack._journey_test_selectors("J-03")
        with mock.patch.object(stack.subprocess, "run") as run:
            with self.assertRaisesRegex(stack.StackError, "J-01 through J-30"):
                stack._journey_test_selectors("J-31")
            run.assert_not_called()

    def test_journey_junit_result_requires_every_exact_method_and_clean_summary(self):
        test_class = "com.ghatana.media.integration.SampleIT"
        xml = (f'<testsuite tests="2" skipped="0" failures="0" errors="0">'
               f'<testcase classname="{test_class}" name="first()" />'
               f'<testcase classname="{test_class}" name="second()" />'
               "</testsuite>").encode()
        self.assertEqual((2, 0, 0, 0), stack._validate_journey_junit_result(
            xml, "J-03", test_class, ("first", "second")))
        for invalid in (
            (xml.replace(b'name="second()"', b'name="unselected()"'), ("first", "second")),
            (xml.replace(b'name="second()"', b'name="first()"'), ("first", "second")),
            (xml.replace(b'tests="2"', b'tests="3"'), ("first", "second")),
            (xml.replace(b'skipped="0"', b'skipped="1"'), ("first", "second")),
        ):
            with self.subTest(xml=invalid[0]), self.assertRaises(stack.StackError):
                stack._validate_journey_junit_result(invalid[0], "J-03", test_class, invalid[1])

    def test_journey_failure_diagnostics_only_name_fresh_selected_tests(self):
        test_class = "com.ghatana.media.integration.SampleIT"
        with tempfile.TemporaryDirectory() as temp:
            report = pathlib.Path(temp) / "report.xml"
            report.write_text(
                f'<testsuite><testcase classname="{test_class}" name="selected()">'
                '<failure message="private token">secret output</failure></testcase>'
                f'<testcase classname="{test_class}" name="unselected()"><error /></testcase>'
                '<testcase classname="other.Class" name="selected()"><failure /></testcase></testsuite>')
            reports = {test_class: report}
            selected = {test_class: {"selected"}}
            signature = stack._report_signature(report)
            self.assertEqual([], stack._journey_failure_cases(reports, {test_class: signature}, 0, selected))
            self.assertEqual([], stack._journey_failure_cases(reports, {test_class: None}, signature[3] + 1, selected))
            self.assertEqual([f"{test_class}.selected"], stack._journey_failure_cases(
                reports, {test_class: None}, 0, selected))
            report.write_text("<broken")
            self.assertEqual([], stack._journey_failure_cases(reports, {test_class: None}, 0, selected))

    def test_failed_journey_reports_selected_method_without_test_output(self):
        test_class = "com.ghatana.media.integration.SampleIT"
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)

            def execute(command, cwd, env, *, capture=False, timeout=7200):
                report = stack._journey_report_path(test_class)
                report.parent.mkdir(parents=True, exist_ok=True)
                report.write_text(f'<testsuite><testcase classname="{test_class}" name="selected()">'
                                  '<failure message="secret token" /></testcase></testsuite>')
                return subprocess.CompletedProcess(command, 1,
                    journey_task_output(command, failed=True), b"secret token")

            with (mock.patch.object(stack, "MEDIA_ROOT", root),
                  mock.patch.object(stack, "_journey_test_selectors", return_value=(((test_class, "selected"),), False)),
                  mock.patch.object(stack, "_gradle_environment", return_value={}),
                  mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
                  mock.patch.object(stack, "_execute_gradle", side_effect=execute)):
                with self.assertRaises(stack.StackError) as failure:
                    stack.run_journey_test("J-02", state=root)
            self.assertIn(f"{test_class}.selected", str(failure.exception))
            self.assertNotIn("secret token", str(failure.exception))

    def test_failed_journey_keeps_fresh_failure_when_task_output_is_missing(self):
        test_class = "com.ghatana.media.integration.SampleIT"
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)

            def execute(command, cwd, env, *, capture=False, timeout=7200):
                report = stack._journey_report_path(test_class)
                report.parent.mkdir(parents=True, exist_ok=True)
                report.write_text(f'<testsuite><testcase classname="{test_class}" name="selected()">'
                                  '<failure message="secret token" /></testcase></testsuite>')
                return subprocess.CompletedProcess(command, 1, b"secret token", b"")

            with (mock.patch.object(stack, "MEDIA_ROOT", root),
                  mock.patch.object(stack, "_journey_test_selectors", return_value=(((test_class, "selected"),), False)),
                  mock.patch.object(stack, "_gradle_environment", return_value={}),
                  mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
                  mock.patch.object(stack, "_execute_gradle", side_effect=execute)):
                with self.assertRaises(stack.StackError) as failure:
                    stack.run_journey_test("J-02", state=root)
            self.assertIn(f"{test_class}.selected", str(failure.exception))
            self.assertIn("Gradle exit 1", str(failure.exception))
            self.assertNotIn("secret token", str(failure.exception))

    def test_journey_requires_actual_gradle_test_task_execution(self):
        task = "> Task :services:media:integration-tests:test"
        run_id = "b" * 32
        start = f"MEDIA_JOURNEY_TASK {run_id} START"
        end = f"MEDIA_JOURNEY_TASK {run_id} END"
        for lines in ([task, start, end], [task, start, "> Task :other:test", task, end]):
            stack._require_journey_test_task_execution("progress\r" + "\r\n".join(lines), run_id)
        stack._require_journey_test_task_execution(f"{task}\n{start}\n{task} FAILED\n", run_id, allow_failed=True)
        for lines in ([], [task], [task, task], [start, end], [task, start], [task, end, start],
                      [task, start, end, start, end], [task, start, start, end], [task, start, end, end],
                      [task, start.replace(run_id, "c" * 32), end], [task, start, task + " FAILED"],
                      *([task + " " + status, start, end] for status in
                        ("UP-TO-DATE", "FROM-CACHE", "SKIPPED", "NO-SOURCE", "FAILED"))):
            with self.subTest(lines=lines), self.assertRaisesRegex(stack.StackError, "did not execute"):
                stack._require_journey_test_task_execution("\n".join(lines), run_id)
        for lines in ([task, start, task + " SKIPPED"], [task, start, task + " FAILED", task + " FAILED"]):
            with self.subTest(lines=lines), self.assertRaisesRegex(stack.StackError, "did not execute"):
                stack._require_journey_test_task_execution("\n".join(lines), run_id, allow_failed=True)

    def test_journey_gradle_runner_keeps_exact_filters_in_full_composite(self):
        selectors = (
            ("com.ghatana.media.integration.FirstIT", "firstMethod"),
            ("com.ghatana.media.integration.SecondIT", None),
        )
        command = stack._journey_selector_gradle_command(selectors)
        self.assertIn("-Pghatana.media.compositeScope=FULL", command)
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertEqual([
            "--tests", "com.ghatana.media.integration.FirstIT.firstMethod",
            "--tests", "com.ghatana.media.integration.SecondIT",
            "--offline",
        ], command[command.index("--tests"):])
        self.assertEqual("--offline", command[-1])
        self.assertNotIn("--offline", stack._journey_selector_gradle_command(selectors, offline=False))

    def test_manifest_journey_runner_executes_under_lock_and_reads_every_fresh_report(self):
        selectors = (
            ("com.ghatana.media.integration.FirstIT", "firstMethod"),
            ("com.ghatana.media.integration.FirstIT", "secondMethod"),
            ("com.ghatana.media.integration.SecondIT", None),
        )
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            locked = {"value": False}

            @contextlib.contextmanager
            def gradle_lock():
                locked["value"] = True
                try:
                    yield
                finally:
                    locked["value"] = False

            def execute(command, cwd, env, *, capture=False, timeout=7200):
                self.assertTrue(locked["value"])
                self.assertTrue(capture)
                reports = {
                    "FirstIT": ('<testsuite tests="2" skipped="0" failures="0" errors="0">'
                                '<testcase classname="com.ghatana.media.integration.FirstIT" name="firstMethod()" />'
                                '<testcase classname="com.ghatana.media.integration.FirstIT" name="secondMethod()" />'
                                '</testsuite>'),
                    "SecondIT": ('<testsuite tests="1" skipped="0" failures="0" errors="0">'
                                 '<testcase classname="com.ghatana.media.integration.SecondIT" name="wholeClassMethod()" />'
                                 '</testsuite>'),
                }
                for short_name, xml in reports.items():
                    test_class = f"com.ghatana.media.integration.{short_name}"
                    report = stack._journey_report_path(test_class)
                    report.parent.mkdir(parents=True, exist_ok=True)
                    report.write_text(xml)
                    now = time.time_ns()
                    os.utime(report, ns=(now, now))
                return subprocess.CompletedProcess(
                    command, 0, journey_task_output(command), b"")

            with (
                mock.patch.object(stack, "MEDIA_ROOT", root),
                mock.patch.object(stack, "_journey_test_selectors", return_value=(selectors, False)),
                mock.patch.object(stack, "_gradle_environment", return_value={}),
                mock.patch.object(stack, "_licensed_source_test_environment") as license_env,
                mock.patch.object(stack, "_gradle_lock", side_effect=gradle_lock),
                mock.patch.object(stack, "_execute_gradle", side_effect=execute) as run,
            ):
                stack.run_test("J-01", state=root / "target")

            self.assertFalse(locked["value"])
            license_env.assert_not_called()
            self.assertIn("--tests", run.call_args.args[0])

    def test_product_catalog_journeys_request_the_product_registrar_environment(self):
        test_class = "com.ghatana.media.integration.SampleLicensedIT"
        for selection in ("J-07", "J-17", "J-19"):
            with self.subTest(selection=selection), tempfile.TemporaryDirectory() as temp:
                root = pathlib.Path(temp)
                method = f"licensed{selection.replace('-', '')}"

                def execute(command, cwd, env, *, capture=False, timeout=7200):
                    report = stack._journey_report_path(test_class)
                    report.parent.mkdir(parents=True, exist_ok=True)
                    report.write_text(
                        '<testsuite tests="1" skipped="0" failures="0" errors="0">'
                        f'<testcase classname="{test_class}" name="{method}()" />'
                        '</testsuite>')
                    now = time.time_ns()
                    os.utime(report, ns=(now, now))
                    return subprocess.CompletedProcess(
                        command, 0, journey_task_output(command), b"")

                with (
                    mock.patch.object(stack, "MEDIA_ROOT", root),
                    mock.patch.object(stack, "_journey_test_selectors",
                                      return_value=(((test_class, method),), True)),
                    mock.patch.object(stack, "_gradle_environment", return_value={}),
                    mock.patch.object(stack, "_licensed_source_test_environment") as license_env,
                    mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
                    mock.patch.object(stack, "_execute_gradle", side_effect=execute),
                ):
                    stack.run_journey_test(selection, state=root / "target")

                license_env.assert_called_once_with(
                    root / "target", {}, include_product_license_registrar=True)

    def test_jdk27_detection_accepts_the_feature_release_version_format(self):
        self.assertTrue(stack._is_jdk27('openjdk version "27" 2026-09-15'))
        self.assertTrue(stack._is_jdk27('openjdk version "27.0.1" 2026-09-15'))
        self.assertFalse(stack._is_jdk27('openjdk version "127" 2026-09-15'))

    def test_junit_result_requires_exact_selected_method_and_clean_outcome(self):
        selector = "j18-canonical"
        test_class = stack.TEST_SELECTORS[selector]
        test_method = stack.TEST_SELECTOR_METHODS[selector]
        xml = (f'<testsuite tests="1" skipped="0" failures="0" errors="0">'
               f'<testcase classname="{test_class}" name="{test_method}()" />'
               "</testsuite>").encode()
        self.assertEqual((1, 0, 0, 0), stack._validate_junit_result(xml, selector))

        for case in (
            f'<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="someOtherMethod()" /></testsuite>',
            '<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="unrelated.Test" name="canonicalJ18RenderPublishesAndReplaysAcrossLauncherRestart()" /></testsuite>',
            f'<testsuite tests="1" skipped="1" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()"><skipped /></testcase></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="1" errors="0"><testcase classname="{test_class}" name="{test_method}()"><failure /></testcase></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="0" errors="1"><testcase classname="{test_class}" name="{test_method}()"><error /></testcase></testsuite>',
        ):
            with self.subTest(case=case), self.assertRaises(stack.StackError):
                stack._validate_junit_result(case.encode(), selector)

    def test_junit_result_rejects_missing_cases_and_malformed_xml(self):
        for xml in (b"<testsuite />", b"<testsuite><testcase"):
            with self.subTest(xml=xml), self.assertRaises(stack.StackError):
                stack._validate_junit_result(xml, "j18-canonical")

    def test_junit_result_rejects_unexpected_root_and_inconsistent_summary(self):
        test_class = stack.TEST_SELECTORS["j18-canonical"]
        test_method = stack.TEST_SELECTOR_METHODS["j18-canonical"]
        xmls = (
            f'<other tests="1"><testcase classname="{test_class}" name="{test_method}()" /></other>',
            f'<testsuite tests="2" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()" /></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()"><failure /></testcase></testsuite>',
            f'<testsuites tests="2" skipped="0" failures="0" errors="0"><testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()" /></testsuite></testsuites>',
        )
        for xml in xmls:
            with self.subTest(xml=xml), self.assertRaises(stack.StackError):
                stack._validate_junit_result(xml.encode(), "j18-canonical")

    def test_junit_capture_rejects_in_place_mutation(self):
        with tempfile.TemporaryDirectory() as root:
            report = pathlib.Path(root) / "report.xml"
            with self.assertRaisesRegex(stack.StackError, "no readable JUnit XML"):
                stack._capture_junit_result(report, "j18-canonical")
            report.write_text("<testsuite />")
            before = mock.Mock(st_dev=1, st_ino=2, st_size=10, st_mtime_ns=3)
            after = mock.Mock(st_dev=1, st_ino=2, st_size=11, st_mtime_ns=4)
            with mock.patch.object(stack.os, "fstat", side_effect=[before, after]):
                with self.assertRaisesRegex(stack.StackError, "changed while"):
                    stack._capture_junit_result(report, "j18-canonical")

    def test_junit_result_rejects_a_stale_unchanged_report(self):
        signature = (1, 2, 3, 4)
        with self.assertRaisesRegex(stack.StackError, "stale"):
            stack._validate_junit_freshness(signature, signature, 4, reused=False)
        with self.assertRaisesRegex(stack.StackError, "stale"):
            stack._validate_junit_freshness(None, (1, 2, 3, 4), 5, reused=False)
        stack._validate_junit_freshness(signature, signature, 5, reused=True)

    def test_failed_selector_does_not_echo_private_subprocess_output(self):
        with (mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
              mock.patch.object(stack, "_execute_gradle", return_value=subprocess.CompletedProcess(
                  [], 1, stdout=b"private transcript", stderr=b"Bearer credential"))):
            with self.assertRaises(stack.StackError) as failure:
                stack.run_test("j18-canonical")
            self.assertEqual(str(failure.exception), "focused Gradle selector j18-canonical failed with exit 1")

    def test_test_runner_keeps_host_lock_through_junit_capture_and_validation(self):
        selector = "j18-canonical"
        active = {"locked": False}
        original_capture = stack._capture_junit_result
        original_validate = stack._validate_junit_result

        @contextlib.contextmanager
        def lock():
            active["locked"] = True
            try:
                yield
            finally:
                active["locked"] = False

        def capture(*args, **kwargs):
            self.assertTrue(active["locked"], "JUnit capture must remain under the Gradle host lock")
            return original_capture(*args, **kwargs)

        def validate(*args, **kwargs):
            self.assertTrue(active["locked"], "JUnit validation must remain under the Gradle host lock")
            return original_validate(*args, **kwargs)

        with tempfile.TemporaryDirectory() as root:
            root_path = pathlib.Path(root)
            report = root_path / "integration-tests/build/test-results/test" / f"TEST-{stack.TEST_SELECTORS[selector]}.xml"
            report.parent.mkdir(parents=True)
            xml = (
                f'<testsuite tests="1" skipped="0" failures="0" errors="0">'
                f'<testcase classname="{stack.TEST_SELECTORS[selector]}" '
                f'name="{stack.TEST_SELECTOR_METHODS[selector]}()" /></testsuite>'
            )

            def run(command, *args, **kwargs):
                self.assertTrue(active["locked"])
                report.write_text(xml)
                # The mock completes within one filesystem clock tick.
                now = time.time_ns()
                os.utime(report, ns=(now, now))
                return subprocess.CompletedProcess(command, 0, b"", b"")

            with (
                mock.patch.object(stack, "MEDIA_ROOT", root_path),
                mock.patch.object(stack, "_gradle_lock", side_effect=lock),
                mock.patch.object(stack, "_capture_junit_result", side_effect=capture),
                mock.patch.object(stack, "_validate_junit_result", side_effect=validate),
                mock.patch.object(stack, "_gradle_environment", return_value={}),
                mock.patch.object(stack, "_execute_gradle", side_effect=run),
            ):
                stack.run_test(selector)
        self.assertFalse(active["locked"])

    @unittest.skipUnless(sys.platform == "linux", "managed Linux worker")
    def test_gradle_clean_waits_for_interrupted_writer_but_isolated_build_runs(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.ExitStack() as cleanup:
            base = pathlib.Path(tmp)
            fake_jdk = base / "jdk-27"
            java_bin = fake_jdk / "bin" / "java"
            java_bin.parent.mkdir(parents=True)
            java_bin.write_text("#!/bin/sh\nprintf 'openjdk version \"27.0.1\"\\n'\n")
            java_bin.chmod(0o755)

            def workspace(name):
                root = base / name / "media"
                root.mkdir(parents=True)
                stack._save_env(root, {"MEDIA_DOCUMENT_INTELLIGENCE_ENABLED": "false"})
                wrapper = root / "gradlew"
                wrapper.write_text(
                    "#!/bin/sh\n"
                    "case \"$*\" in\n"
                    "*:launcher:build*) (trap '' HUP TERM; touch started; "
                    "while ! test -e release; do sleep .05; done; touch finished) & wait;;\n"
                    "*) touch ran;;\n"
                    "esac\n")
                wrapper.chmod(0o755)
                return root

            def launch(root, operation):
                script = ("import pathlib,stack; stack.MEDIA_ROOT=pathlib.Path.cwd(); "
                          "raise SystemExit(stack.main(['gradle', %r]))" % operation)
                return cleanup.enter_context(subprocess.Popen(
                    [sys.executable, "-c", script], cwd=root,
                    env=dict(os.environ, PYTHONPATH=str(STACK_PATH.resolve().parent),
                             MEDIA_LOCAL_DEV_HOME=str(root), MEDIA_SHARED_ROOT=str(root.parent / "ghatana-shared"),
                             JAVA_HOME=str(fake_jdk))))

            root, peer, other = map(workspace, ("one", "two", "three"))
            shared = root.parent / "ghatana-shared"
            shared.mkdir()
            (peer.parent / "ghatana-shared").symlink_to(shared)
            build = launch(root, "build")
            try:
                deadline = time.monotonic() + 10
                while not (root / "started").exists():
                    self.assertIsNone(build.poll())
                    self.assertLess(time.monotonic(), deadline)
                    time.sleep(.02)
                clean = launch(peer, "clean")
                build.terminate()
                self.assertEqual(0, launch(other, "help").wait(timeout=10))
                self.assertTrue((other / "ran").exists())
                self.assertIsNone(build.poll())
                self.assertIsNone(clean.poll())
                self.assertFalse((peer / "ran").exists())
            finally:
                (root / "release").touch()
            self.assertEqual(2, build.wait(timeout=10))
            self.assertTrue((root / "finished").exists())
            self.assertEqual(0, clean.wait(timeout=10))
            self.assertTrue((peer / "ran").exists())

    def test_gradle_failure_never_consumes_previous_green_xml(self):
        with (mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
              mock.patch.object(stack, "_execute_gradle", return_value=subprocess.CompletedProcess([], 1, b"", b"")),
              mock.patch.object(stack, "_capture_junit_result") as capture):
            with self.assertRaisesRegex(stack.StackError, "exit 1"):
                stack.run_test("j18-canonical")
            capture.assert_not_called()

    def test_gradle_install_uses_composite_shared_root_and_stops_on_failure(self):
        with (mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_execute_gradle", side_effect=stack.StackError("failed")) as execute,
              mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext())):
            with self.assertRaisesRegex(stack.StackError, "Shared checkout"):
                stack.run_gradle("install", stack.MEDIA_ROOT)
            execute.assert_not_called()
            with self.assertRaisesRegex(stack.StackError, "failed"):
                stack.run_gradle("install", stack.MEDIA_ROOT.parent / "ghatana-shared")
            self.assertEqual(1, execute.call_count)
            self.assertIn(":shared-services:auth-gateway:installDist", execute.call_args.args[0])

    def test_gradle_install_enables_and_pins_optional_di_client_repository(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "target"
            state.mkdir()
            repository = state / "artifacts/media-install-set"
            shared = stack.MEDIA_ROOT.parent / "ghatana-shared"
            with (mock.patch.object(stack, "_gradle_environment", return_value={}),
                  mock.patch.object(stack, "_env_values", return_value={
                      "MEDIA_DOCUMENT_INTELLIGENCE_ENABLED": "true"}),
                  mock.patch.object(stack, "_stage_document_intelligence_client_repository",
                                    return_value=repository) as stage,
                  mock.patch.object(stack, "_execute_gradle", return_value=subprocess.CompletedProcess([], 0)) as execute,
                  mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext())):
                stack.run_gradle("install", shared, state=state)

            stage.assert_called_once_with(state, {})
            commands = [call.args[0] for call in execute.call_args_list]
            media_install = commands[-1]
            self.assertIn("-Pghatana.media.documentIntelligenceClient=true", media_install)
            self.assertIn(
                f"-Pghatana.media.documentIntelligenceClientRepository={repository.as_uri()}", media_install)
            self.assertIn(":services:media:launcher:installDist", media_install)
            self.assertIn("-Pghatana.media.managedInstall=true", media_install)

    def test_legacy_target_derives_missing_di_setting_from_existing_model_cache(self):
        with tempfile.TemporaryDirectory() as temp:
            model_cache = pathlib.Path(temp) / "models"
            model_cache.mkdir()
            with (mock.patch.object(stack, "_env_values", return_value={}),
                  mock.patch.object(stack, "DOCUMENT_INTELLIGENCE_MODEL_CACHE", model_cache)):
                self.assertTrue(stack._document_intelligence_enabled(pathlib.Path(temp) / "target"))
            with (mock.patch.object(stack, "_env_values", return_value={
                      "MEDIA_DOCUMENT_INTELLIGENCE_ENABLED": "false"}),
                  mock.patch.object(stack, "DOCUMENT_INTELLIGENCE_MODEL_CACHE", model_cache)):
                self.assertFalse(stack._document_intelligence_enabled(pathlib.Path(temp) / "target"))

    def test_di_reuse_verifies_current_sources_and_never_packages_a_cache_hit(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            repo = state / "artifacts/media-install-set"
            repo.mkdir(parents=True)
            with (mock.patch.object(stack.shutil, "which", return_value="/usr/bin/node"),
                  mock.patch.object(stack, "_run", return_value=subprocess.CompletedProcess([], 0)) as run):
                self.assertEqual(repo, stack._stage_document_intelligence_client_repository(state, {}))
                run.assert_called_once()
                self.assertEqual(["scripts/verify-media-install-set.mjs", str(repo), "--current-source"],
                                 run.call_args.args[0][1:])

    def test_di_failed_cache_refresh_preserves_prior_install(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp)
            repo = state / "artifacts/media-install-set"
            repo.mkdir(parents=True)
            (repo / "old").touch()
            with (mock.patch.object(stack.shutil, "which", return_value="/usr/bin/node"),
                  mock.patch.object(stack, "_run", side_effect=[
                      subprocess.CompletedProcess([], 1), stack.StackError("failed packaging")]) as run):
                with self.assertRaisesRegex(stack.StackError, "failed packaging"):
                    stack._stage_document_intelligence_client_repository(state, {})
                command = run.call_args.args[0]
                self.assertEqual("scripts/package-media-install-set.mjs", command[1])
                self.assertEqual(["--reuse-di-from", str(repo)], command[-2:])
                self.assertTrue((repo / "old").exists())
                self.assertEqual([repo], list(repo.parent.iterdir()))

    def test_installed_dispatch_rejects_unhealthy_foreign_and_retagged_services(self):
        target = {"composeProject": "media-target", "databaseSystemIdentifier": "123"}
        env = {"WORKSPACE_OIDC_ISSUER": stack.ISSUER}
        image = "sha256:" + "a" * 64
        state = pathlib.Path("/tmp/j06-test")
        with (mock.patch.object(stack, "_load_json", return_value=target),
              mock.patch.object(stack, "_env_values", return_value=env),
              mock.patch.object(stack, "_expected_source_rights_target"),
              mock.patch.object(stack, "_database_identity", return_value="123") as db,
              mock.patch.object(stack, "_compose", return_value=mock.Mock(stdout=b"c" * 64)),
              mock.patch.object(stack, "_run") as run):
            for project, health in (("wrong", "healthy"), ("media-target", "starting")):
                run.return_value.stdout = f"{project}|keycloak|{image}|local|running|{health}".encode()
                with self.assertRaisesRegex(stack.StackError, "ownership or health"):
                    stack._verify_installed_dispatch(state, state)
            run.side_effect = [mock.Mock(stdout=f"media-target|keycloak|{image}|local|running|healthy".encode()),
                               mock.Mock(stdout=b"sha256:" + b"b" * 64)]
            with self.assertRaisesRegex(stack.StackError, "image changed"):
                stack._verify_installed_dispatch(state, state)
            db.return_value = "replacement"
            with self.assertRaisesRegex(stack.StackError, "database identity"):
                stack._verify_installed_dispatch(state, state)

    def test_j06_installed_requires_explicit_owner_scope_and_preexisting_consent_coordinates(self):
        target = {"mediaRoot": str(stack.MEDIA_ROOT), "tenant": "media-local",
                  "sharedRoot": str((stack.MEDIA_ROOT.parent / "ghatana-shared").resolve())}
        with (mock.patch.object(stack, "_load_json", return_value=target),
              mock.patch.object(stack, "_document_intelligence_enabled", return_value=True),
              mock.patch.object(stack, "_owner_workspace_request") as membership,
              mock.patch.object(stack, "_docker_context_endpoint") as docker):
            state = pathlib.Path("/tmp/j06-test")
            with self.assertRaisesRegex(stack.StackError, "MEDIA_J06_OWNER_USERNAME"):
                stack._j06_installed_environment(state, {})
            membership.return_value = {"scopes": stack.PRE_MULTIMODAL_OWNER_SCOPES}
            with self.assertRaisesRegex(stack.StackError, "multimodal workspace grant"):
                stack._j06_installed_environment(state, {"MEDIA_J06_OWNER_USERNAME": "test"})
            membership.return_value = {"scopes": stack.OWNER_SCOPES}
            with self.assertRaisesRegex(stack.StackError, "MEDIA_J06_SOURCE_VERSION"):
                stack._j06_installed_environment(state, {
                    "MEDIA_J06_OWNER_USERNAME": "test", "MEDIA_J06_SOURCE_ID": "source"})
            docker.assert_not_called()

    def test_frame_socket_refuses_shared_or_linked_directory_and_unpinned_image(self):
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory).resolve()
            socket = stack._frame_socket(state)
            self.assertEqual(socket, state / "frames/extract.sock")
            self.assertEqual(socket.parent.stat().st_mode & 0o777, 0o700)
            with self.assertRaises(stack.StackError):
                stack._frame_worker(state, "worker:latest")
            socket.parent.chmod(0o755)
            with self.assertRaises(stack.StackError):
                stack._frame_socket(state)
            socket.parent.rename(state / "outside")
            socket.parent.symlink_to(state / "outside")
            with self.assertRaises(stack.StackError):
                stack._frame_socket(state)

    def test_frame_worker_pins_verified_unix_endpoint_without_inheriting_context(self):
        image = "sha256:" + "a" * 64
        endpoint = "unix:///run/docker.sock"
        with (tempfile.TemporaryDirectory() as directory,
              mock.patch.dict(os.environ, {"DOCKER_CONTEXT": "selected", "DOCKER_CONFIG": "/other"}),
              mock.patch.object(stack, "_env_values", return_value={}),
              mock.patch.object(stack, "_grounded_model_root", return_value=directory),
              mock.patch.object(stack, "_run", return_value=mock.Mock(stdout=(image + " linux/amd64").encode())),
              mock.patch.object(stack, "_docker_context_endpoint", return_value=endpoint) as current,
              mock.patch.object(os, "execvpe") as execute):
            state = pathlib.Path(directory).resolve()
            (state / "target.json").write_text(json.dumps({"dockerBinding": {"endpoint": endpoint}}))
            (state / "target.json").chmod(0o600)
            stack._frame_worker(state, image)
            env = execute.call_args.args[2]
            self.assertEqual(env["DOCKER_HOST"], endpoint)
            self.assertNotIn("DOCKER_CONTEXT", env)
            self.assertNotIn("DOCKER_CONFIG", env)
            current.return_value = "unix:///run/other.sock"
            with self.assertRaisesRegex(stack.StackError, "pinned local Unix"):
                stack._frame_worker(state, image)
            execute.assert_called_once()

    def test_frame_worker_socket_reuse_stale_cleanup_and_unsafe_file(self):
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory).resolve()
            path = stack._frame_socket(state)
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
                listener.bind(str(path))
                path.chmod(0o600)
                listener.listen(4)
                self.assertTrue(stack._frame_worker_listening(path))
                with mock.patch.object(stack.subprocess, "Popen") as start:
                    with stack._grounded_frame_worker(state):
                        self.assertTrue(path.exists())
                    start.assert_not_called()
            self.assertFalse(stack._frame_worker_listening(path))
            self.assertFalse(path.exists())
            path.write_text("not a socket")
            with self.assertRaisesRegex(stack.StackError, "owner-only Unix socket"):
                stack._frame_worker_listening(path)

    def test_grounded_frame_worker_requires_pin_and_stops_only_its_own_process(self):
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory).resolve()
            with mock.patch.object(stack, "_env_values", return_value={}):
                with self.assertRaisesRegex(stack.StackError, "target-pinned"):
                    with stack._grounded_frame_worker(state):
                        self.fail("missing pin must fail closed")
            image = "sha256:" + "a" * 64
            process = mock.Mock()
            process.poll.return_value = None
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
                def start_worker(*args, **kwargs):
                    path = stack._frame_socket(state)
                    listener.bind(str(path))
                    path.chmod(0o600)
                    listener.listen(4)
                    return process

                with (mock.patch.object(stack, "_env_values", return_value={"MEDIA_DEV_FRAME_WORKER_IMAGE": image}),
                      mock.patch.object(stack, "_gradle_environment", return_value={}),
                      mock.patch.object(stack.subprocess, "Popen", side_effect=start_worker) as start):
                    with stack._grounded_frame_worker(state):
                        self.assertEqual(start.call_args.args[0][-2:], ["--image", image])
                    process.terminate.assert_called_once()
                    process.wait.assert_called_once()

    def test_minio_key_persists_and_refuses_rotation_or_loss(self):
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory)
            stack._write_private(state / "target.json", '{"id":"target"}')
            stack._ensure_minio_key(state)
            key = state / "secrets/media-minio-key"
            original = stack._read_private(key)
            stack._ensure_minio_key(state)
            self.assertEqual(original, key.read_bytes())
            stack._write_private(key, b"media-target:" + b"A" * 43 + b"=")
            with self.assertRaises(stack.StackError):
                stack._ensure_minio_key(state)
            key.unlink()
            with self.assertRaises(stack.StackError):
                stack._ensure_minio_key(state)
            self.assertFalse(key.exists())

    def test_installed_bbb_di_requires_separate_owner_exact_version_and_current_multimodal_scope(self):
        state = pathlib.Path("/tmp/installed-bbb")
        target = {"mediaRoot": str(stack.MEDIA_ROOT), "tenant": "media-local",
                  "sharedRoot": str((stack.MEDIA_ROOT.parent / "ghatana-shared").resolve())}
        env = {"MEDIA_J06_OWNER_USERNAME": "other", "MEDIA_J06_SOURCE_VERSION": "other"}
        with (mock.patch.object(stack, "_load_json", return_value=target),
              mock.patch.object(stack, "_document_intelligence_enabled", return_value=True) as enabled,
              mock.patch.object(stack, "_owner_workspace_request") as membership,
              mock.patch.object(stack, "_check_execution_target") as target_check):
            with self.assertRaisesRegex(stack.StackError, "MEDIA_A6_OWNER_USERNAME"):
                stack._installed_owner_environment(state, env, "A6")
            env.update(MEDIA_A6_OWNER_USERNAME="owner", MEDIA_A6_SOURCE_ID="bbb")
            membership.return_value = {"scopes": stack.PRE_MULTIMODAL_OWNER_SCOPES}
            with self.assertRaisesRegex(stack.StackError, "multimodal workspace grant"):
                stack._installed_owner_environment(state, env, "A6")
            membership.return_value = {"scopes": stack.OWNER_SCOPES}
            with self.assertRaisesRegex(stack.StackError, "MEDIA_A6_SOURCE_VERSION"):
                stack._installed_owner_environment(state, env, "A6")
            with self.assertRaisesRegex(stack.StackError, "owner and membership"):
                stack._installed_owner_environment(state, env, "A6", prepare=True)
            enabled.return_value = False
            with self.assertRaisesRegex(stack.StackError, "required profile"):
                stack._installed_owner_environment(state, env, "A6")
            target_check.assert_not_called()
        command = stack._selector_gradle_command("vision-di-installed-bbb")
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertIn("com.ghatana.media.integration.MediaDevInstalledBbbSceneTextIT", command)

    def test_installed_offline_edit_requires_its_own_selected_owner_and_checks_the_listener(self):
        state = pathlib.Path("/tmp/j23-selected")
        owner = {"username": "offline-owner", "subject": "person", "tenant": "media-local",
                 "issuer": stack.ISSUER, "clientId": "ghatana-media-explorer"}
        shared = (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve()
        target = {"mediaRoot": str(stack.MEDIA_ROOT), "sharedRoot": str(shared), "tenant": "media-local"}
        principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":person"
        membership = {"principalId": principal, "workspaceId": "ws"}
        env = {"MEDIA_J06_OWNER_USERNAME": "unrelated"}
        with (mock.patch.object(stack, "_load_json", side_effect=lambda path: target if path.name == "target.json" else owner),
              mock.patch.object(stack, "_owner_workspace_request", return_value=membership),
              mock.patch.object(stack, "_check_execution_target"),
              mock.patch.object(stack, "_preflight_compose_ports"),
              mock.patch.object(stack, "_verify_installed_dispatch", return_value={"keycloak": "kc", "media": "media"}),
              mock.patch.object(stack, "_verify_di_container") as di,
              mock.patch.object(stack, "_run") as run):
            with self.assertRaisesRegex(stack.StackError, "MEDIA_J23_OWNER_USERNAME"):
                stack._installed_owner_environment(state, env, "J23")
            env["MEDIA_J23_OWNER_USERNAME"] = owner["username"]
            run.return_value.stdout = b"8080/tcp -> 0.0.0.0:18180"
            with self.assertRaisesRegex(stack.StackError, "loopback"):
                stack._installed_owner_environment(state, env, "J23")
            self.assertNotIn("MEDIA_J23_OWNER_FILE", env)
            run.side_effect = [mock.Mock(stdout=b"8080/tcp -> 127.0.0.1:18180"),
                               mock.Mock(stdout=b"8090/tcp -> 127.0.0.1:18090")]
            stack._installed_owner_environment(state, env, "J23")
            self.assertEqual(env["MEDIA_J23_WORKSPACE"], "ws")
            self.assertEqual(env["MEDIA_J23_PRINCIPAL"], principal)
            di.assert_not_called()

    def test_j23_clip_requires_exact_owner_selected_source_before_installed_checks(self):
        state = pathlib.Path("/tmp/j23-selected")
        env = {}
        with mock.patch.object(stack, "_installed_owner_environment") as installed:
            with self.assertRaisesRegex(stack.StackError, "MEDIA_J23_CLIP_PROJECT_ID"):
                stack._j23_clip_environment(state, env)
            for field in ("PROJECT_ID", "HEAD_REVISION", "TIMELINE_ID", "TRACK_ID", "SOURCE_ID", "SOURCE_VERSION"):
                env["MEDIA_J23_CLIP_" + field] = "selected-" + field.lower()
            with self.assertRaisesRegex(stack.StackError, "MEDIA_J23_CLIP_SOURCE_SHA256"):
                stack._j23_clip_environment(state, env)
            env.update(MEDIA_J23_CLIP_SOURCE_SHA256="a" * 64, MEDIA_J23_CLIP_SOURCE_OUT_TICKS="24",
                       MEDIA_J23_CLIP_RATE="24")
            stack._j23_clip_environment(state, env)
            installed.assert_called_once_with(state, env, "J23")
        command = stack._selector_gradle_command("j23-clip-installed")
        self.assertIn("com.ghatana.media.integration.MediaDevInstalledOfflineClipIT", command)

    def test_j06_restart_refuses_a_replaced_launcher(self):
        def installed(state, env):
            env["MEDIA_J06_CONTAINER"] = "b" * 64
        with (mock.patch.dict(os.environ, {"MEDIA_J06_CONTAINER": "a" * 64}),
              mock.patch.object(stack, "_j06_installed_environment", side_effect=installed),
              mock.patch.object(stack, "_run") as run):
            with self.assertRaisesRegex(stack.StackError, "container changed"):
                stack._restart_j06_media(pathlib.Path("/tmp/j06-test"))
            run.assert_not_called()

    def test_j06_restart_recreates_current_managed_mounts(self):
        def installed(state, env):
            env["MEDIA_J06_CONTAINER"] = "a" * 64
        state = pathlib.Path("/tmp/j06-test")
        with (mock.patch.dict(os.environ, {"MEDIA_J06_CONTAINER": "a" * 64}),
              mock.patch.object(stack, "_j06_installed_environment", side_effect=installed),
              mock.patch.object(stack, "recreate_media_target") as recreate):
            stack._restart_j06_media(state)
            recreate.assert_called_once_with(state, (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True))

    def test_di_image_must_be_running_and_match_selected_build(self):
        expected = "sha256:" + "b" * 64
        with (mock.patch.object(stack, "_compose", return_value=subprocess.CompletedProcess([], 0, b"a"*64)),
              mock.patch.object(stack, "_run") as inspect, contextlib.redirect_stdout(io.StringIO())):
            inspect.return_value.stdout = f"{expected} true 0 false healthy".encode()
            stack._verify_di_container(None, None, expected)
            with self.assertRaisesRegex(stack.StackError, "does not match"):
                stack._verify_di_container(None, None, "sha256:" + "c" * 64)
            for health in ("starting", "unhealthy", "missing"):
                inspect.return_value.stdout = f"{expected} true 0 false {health}".encode()
                with self.assertRaisesRegex(stack.StackError, "readiness probe"):
                    stack._verify_di_container(None, None, expected)
            inspect.return_value.stdout = f"{expected} false 137 true unhealthy".encode()
            with self.assertRaisesRegex(stack.StackError, "exit=137, OOMKilled=true"):
                stack._verify_di_container(None, None, expected)

    def test_di_client_repository_is_staged_from_and_validated_against_source_install_set(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "target"
            state.mkdir()

            def stage_command(args, **kwargs):
                if args[1].endswith("package-media-install-set.mjs"):
                    output = pathlib.Path(args[args.index("--out") + 1])
                    output.mkdir(parents=True)
                    (output / "media-install-manifest.json").write_text(json.dumps({
                        "source": {"externalComponents": {"documentIntelligenceJavaClient": {
                            "repository": "samujjwal/ghatana",
                            "path": "services/document-intelligence/clients/java",
                            "sourceTreeFingerprint": "f" * 64,
                        }}},
                        "mavenArtifacts": [{
                            "groupId": "dev.ghatana.documentintelligence",
                            "artifactId": "document-intelligence-java-client",
                            "version": "0.1.0-SNAPSHOT",
                        }],
                    }))
                return subprocess.CompletedProcess(args, 0)

            with (mock.patch.object(stack.shutil, "which", return_value="/usr/bin/node"),
                  mock.patch.object(stack, "_run", side_effect=stage_command) as run):
                repository = stack._stage_document_intelligence_client_repository(state, {})

            self.assertEqual(state / "artifacts/media-install-set", repository)
            self.assertTrue((repository / "media-install-manifest.json").is_file())
            self.assertTrue(any(call.args[0][1].endswith("verify-media-install-set.mjs")
                                for call in run.call_args_list))

    @unittest.skipUnless(sys.platform == "linux", "managed Linux worker")
    def test_gradle_timeout_drains_detached_result_writer_before_returning(self):
        with tempfile.TemporaryDirectory() as tmp:
            # A detached writer outlives its wrapper even after the supervisor
            # kills the wrapper on timeout. It must finish before we return.
            writer = ("import pathlib,time; time.sleep(0.6); "
                      "pathlib.Path('result').write_text('final')")
            wrapper = ("import subprocess,sys,time; "
                       f"subprocess.Popen([sys.executable,'-c',{writer!r}],start_new_session=True); "
                       "time.sleep(30)")
            with self.assertRaisesRegex(stack.StackError, "timed out"):
                stack._execute_gradle([sys.executable, "-c", wrapper], pathlib.Path(tmp),
                                      os.environ, timeout=0.3)
            self.assertEqual("final", (pathlib.Path(tmp) / "result").read_text())

    @unittest.skipUnless(sys.platform == "linux", "managed Linux worker")
    def test_gradle_reaps_orphan_while_wrapper_is_waiting_for_its_exit(self):
        wrapper = """
import os, sys, subprocess, time
pid = int(subprocess.check_output([sys.executable, '-c',
    'import os; pid=os.fork(); os._exit(0) if not pid else print(pid)']))
while True:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        break
    time.sleep(.02)
print(sys.argv[-1])
sys.exit(7)
"""
        result = stack._execute_gradle([sys.executable, "-c", wrapper], stack.MEDIA_ROOT,
                                       os.environ, capture=True, timeout=5)
        self.assertEqual(7, result.returncode)
        self.assertEqual(b"--no-daemon", result.stdout.strip())

    def test_selector_runner_uses_the_focused_runtime_integration_closure(self):
        command = stack._selector_gradle_command("j13")
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertNotIn("-Pghatana.media.compositeScope=FULL", command)

    def test_http_parity_and_postgres_consent_selectors_keep_exact_module_scopes(self):
        contract = stack._selector_gradle_command("http-contract-parity")
        self.assertIn("-Pghatana.media.focusedModules=launcher", contract)
        self.assertIn(":services:media:launcher:test", contract)
        self.assertEqual("com.ghatana.media.launcher.MediaHttpContractParityTest",
                         contract[contract.index("--tests") + 1])

        routes = stack._selector_gradle_command("http-declared-route-parity")
        self.assertEqual("com.ghatana.media.launcher.MediaHttpDeclaredRouteParityTest",
                         routes[routes.index("--tests") + 1])

        postgres = stack._selector_gradle_command("postgres-consent-authority")
        self.assertIn("-Pghatana.media.compositeScope=FULL", postgres)
        self.assertIn(":services:media:providers:aws-postgresql:test", postgres)
        self.assertEqual(
            "com.ghatana.media.provider.aws.PostgresqlMediaConsentAuthorityTest",
            postgres[postgres.index("--tests") + 1],
        )

        storyboard_planner = stack._selector_gradle_command("storyboard-planner")
        self.assertIn("-Pghatana.media.compositeScope=FULL", storyboard_planner)
        self.assertIn(":services:media:modules:production:timeline:test", storyboard_planner)
        self.assertEqual(
            "com.ghatana.media.production.timeline.StoryboardPlannerTest",
            storyboard_planner[storyboard_planner.index("--tests") + 1],
        )

        storyboard_http = stack._selector_gradle_command("storyboard-http")
        self.assertIn("-Pghatana.media.focusedModules=launcher", storyboard_http)
        self.assertIn(":services:media:launcher:test", storyboard_http)
        self.assertEqual(
            "com.ghatana.media.launcher.MediaDevProjectTimelineHttpTest",
            storyboard_http[storyboard_http.index("--tests") + 1],
        )

        storyboard_authority = stack._selector_gradle_command("postgres-storyboard-authority")
        self.assertIn("-Pghatana.media.compositeScope=FULL", storyboard_authority)
        self.assertIn(":services:media:providers:aws-postgresql:test", storyboard_authority)
        self.assertEqual(
            "com.ghatana.media.provider.aws.PostgresqlStoryboardPlanAuthorityTest",
            storyboard_authority[storyboard_authority.index("--tests") + 1],
        )

        timeline_contracts = stack._selector_gradle_command("timeline-contracts")
        self.assertIn("-Pghatana.media.focusedModules=launcher", timeline_contracts)
        self.assertIn(":services:media:runtime-contracts:test", timeline_contracts)
        self.assertEqual(
            "com.ghatana.media.runtime.MediaProjectTimelineContractsTest",
            timeline_contracts[timeline_contracts.index("--tests") + 1],
        )

    def test_online_selector_keeps_the_managed_command_but_omits_offline(self):
        command = stack._selector_gradle_command("http-contract-parity", offline=False)
        self.assertIn("./gradlew", command)
        self.assertIn("--tests", command)
        self.assertNotIn("--offline", command)

    def test_storyboard_render_selector_targets_the_existing_real_render_fault_suite(self):
        command = stack._selector_gradle_command("storyboard-render")
        self.assertIn("-Pghatana.media.compositeScope=FULL", command)
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertEqual(
            "com.ghatana.media.integration.MediaDevStoryboardFaultIT.persistedScenePlanRendersFromPostgresAfterLauncherRestart",
            command[command.index("--tests") + 1],
        )
        self.assertIn("--offline", command)

    def test_storyboard_render_binding_selector_targets_only_the_launcher_handler_test(self):
        command = stack._selector_gradle_command("storyboard-render-binding")
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=launcher", command)
        self.assertIn(":services:media:launcher:test", command)
        self.assertEqual(
            "com.ghatana.media.launcher.MediaDevProjectRenderHttpTest."
            "testOnlyProjectRenderAuthorityExecutesStoryboardPlanAndDenialHasNoEffects",
            command[command.index("--tests") + 1],
        )
        self.assertIn("--offline", command)

    def test_online_gradle_operation_uses_existing_lock_and_command(self):
        shared = stack.MEDIA_ROOT.parent / "ghatana-shared"
        with (mock.patch.object(stack, "_gradle_environment", return_value={}),
              mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
              mock.patch.object(stack, "_execute_gradle", return_value=subprocess.CompletedProcess([], 0)) as execute):
            stack.run_gradle("help", shared, offline=False)
        command = execute.call_args.args[0]
        self.assertIn("./gradlew", command)
        self.assertNotIn("--offline", command)

    def test_workload_delegation_selector_targets_authority_restart_integration(self):
        selector = "workload-delegation"
        test_class = "com.ghatana.media.launcher.MediaWorkloadDelegationAuthorityRestartIT"
        self.assertIn(selector, stack.TEST_SELECTORS)
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class, command[command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertIn("--offline", command)

    def test_job_recovery_selector_targets_one_browser_test_and_class_report(self):
        selector = "job-recovery"
        test_class = "com.ghatana.media.integration.MediaDevIssuerHeadlessRestartIT"
        test_method = "ownerIssuedDevIdentityCompletesAndReadsBackUploadAndTranscodeAcrossRestart"
        self.assertIn(selector, stack.TEST_SELECTORS)
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual(test_method, stack.TEST_SELECTOR_METHODS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class + "." + test_method, command[command.index("--tests") + 1])
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/test"
            / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_timeline_restart_selector_is_exact_and_runner_uses_its_bounded_timeout(self):
        selector = "timeline-restart"
        test_class = "com.ghatana.media.integration.MediaDevProjectTimelineRestartIT"
        test_method = "ownerProjectTimelineCanBeReopenedAfterLauncherRestart"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual(test_method, stack.TEST_SELECTOR_METHODS[selector])
        self.assertEqual(30 * 60, stack.TEST_SELECTOR_TIMEOUT_SECONDS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class + "." + test_method, command[command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

        completed = subprocess.CompletedProcess(command, 0, b"", b"")
        with (
            mock.patch.object(stack, "_gradle_environment", return_value={}),
            mock.patch.object(stack, "_gradle_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(stack, "_report_signature", return_value=None),
            mock.patch.object(stack, "_execute_gradle", return_value=completed) as execute,
            mock.patch.object(stack, "_capture_junit_result", return_value=((1, 2, 3, 4), (1, 0, 0, 0))),
            mock.patch.object(stack, "_validate_junit_freshness"),
        ):
            stack.run_test(selector)
        self.assertEqual(30 * 60, execute.call_args.kwargs["timeout"])

    def test_verified_license_ingestion_selector_targets_exact_runtime_journey(self):
        selector = "verified-license-ingestion"
        test_class = "com.ghatana.media.integration.MediaProductVerifiedLicenseIngestionIT"
        test_method = "exactLicensedUploadAutomaticallyRegistersPostgresqlRightsAndReplaysAfterRestart"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual(test_method, stack.TEST_SELECTOR_METHODS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class + "." + test_method, command[command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_first_use_selectors_are_exact_and_soak_timeout_is_explicit(self):
        first_use_class = "com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT"
        first_use_method = "keycloakSignInCreatesProjectAndResumableUploadResumesAfterLauncherRestartWithFaultSuite"
        self.assertEqual(first_use_method, stack.TEST_SELECTOR_METHODS["first-use"])
        first_use_command = stack._selector_gradle_command("first-use")
        self.assertEqual(first_use_class + "." + first_use_method,
                         first_use_command[first_use_command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:test", first_use_command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/test" / f"TEST-{first_use_class}.xml",
            stack._selector_report_path("first-use"),
        )

        selector = "first-use-soak"
        test_class = first_use_class
        test_method = "pkceSessionRenewsForTwentyFourHoursAcrossMidpointLauncherRestart"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual(test_method, stack.TEST_SELECTOR_METHODS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class + "." + test_method, command[command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:integrationSoakTest", command)
        self.assertIn("--offline", command)
        self.assertEqual(26 * 60 * 60, stack.TEST_SELECTOR_TIMEOUT_SECONDS[selector])
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/integrationSoakTest"
            / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

        smoke_selector = "first-use-soak-smoke"
        smoke_method = "pkceSessionRenewsAcrossShortSmokeSoakAndMidpointLauncherRestart"
        self.assertEqual(smoke_method, stack.TEST_SELECTOR_METHODS[smoke_selector])
        smoke_command = stack._selector_gradle_command(smoke_selector)
        self.assertEqual(test_class + "." + smoke_method, smoke_command[smoke_command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:integrationSoakTest", smoke_command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/integrationSoakTest"
            / f"TEST-{test_class}.xml",
            stack._selector_report_path(smoke_selector),
        )

        setup_selector = "first-use-soak-setup"
        setup_method = "oneHourPkceTokenCanCreateAProjectBeforeExpiry"
        self.assertEqual(setup_method, stack.TEST_SELECTOR_METHODS[setup_selector])
        setup_command = stack._selector_gradle_command(setup_selector)
        self.assertEqual(test_class + "." + setup_method, setup_command[setup_command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:integrationSoakTest", setup_command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/integrationSoakTest"
            / f"TEST-{test_class}.xml",
            stack._selector_report_path(setup_selector),
        )

    def test_verified_license_catalog_selector_targets_exact_launcher_test_class(self):
        selector = "verified-license-catalog"
        test_class = "com.ghatana.media.launcher.MediaDevVerifiedLicenseCatalogTest"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual("launcher", stack.TEST_SELECTOR_MODULES[selector])

        command = stack._selector_gradle_command(selector)
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=launcher", command)
        self.assertIn(":services:media:launcher:test", command)
        self.assertEqual(test_class, command[command.index("--tests") + 1])
        self.assertEqual(
            stack.MEDIA_ROOT / "launcher/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_verified_license_ingestion_unit_selector_targets_exact_launcher_test_class(self):
        selector = "verified-license-ingestion-unit"
        test_class = "com.ghatana.media.launcher.MediaVerifiedLicenseIngestionTest"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual("launcher", stack.TEST_SELECTOR_MODULES[selector])

        command = stack._selector_gradle_command(selector)
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=launcher", command)
        self.assertIn(":services:media:launcher:test", command)
        self.assertEqual(test_class, command[command.index("--tests") + 1])
        self.assertEqual(
            stack.MEDIA_ROOT / "launcher/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_verified_license_provenance_bounds_selector_targets_exact_runtime_contracts_class(self):
        selector = "verified-license-provenance-bounds"
        test_class = "com.ghatana.media.runtime.MediaRightsConsentAuthorityTest"
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual("runtime-contracts", stack.TEST_SELECTOR_MODULES[selector])

        command = stack._selector_gradle_command(selector)
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=launcher", command)
        self.assertIn(":services:media:runtime-contracts:test", command)
        self.assertEqual(test_class, command[command.index("--tests") + 1])
        self.assertEqual(
            stack.MEDIA_ROOT / "runtime-contracts/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_document_intelligence_vision_selectors_use_the_vision_source_allowlist(self):
        cases = {
            "vision-di-ocr-only": "com.ghatana.audio.video.vision.grpc.ProductionVisionGrpcServiceOcrOnlyTest",
            "vision-di-runtime-factory": "com.ghatana.audio.video.vision.grpc.VisionGrpcServerRuntimePortFactoryTest",
            "vision-di-grpc-contract": "com.ghatana.audio.video.vision.grpc.VisionGrpcServiceInProcessIntegrationTest",
        }
        for selector, test_class in cases.items():
            with self.subTest(selector=selector):
                command = stack._selector_gradle_command(selector)
                self.assertIn("-Pghatana.media.focusedModules=vision", command)
                self.assertIn(":services:media:modules:vision:vision-service:test", command)
                self.assertEqual(test_class, command[command.index("--tests") + 1])
                self.assertEqual(
                    stack.MEDIA_ROOT / "modules/vision/vision-service/build/test-results/test"
                    / f"TEST-{test_class}.xml",
                    stack._selector_report_path(selector),
                )

    def test_document_intelligence_launcher_selector_enables_optional_client_source_set(self):
        selector = "vision-di-launcher-grounded"
        test_class = "com.ghatana.media.launcher.MediaDevGroundedAnswerTest"
        command = stack._selector_gradle_command(selector)
        self.assertIn("-Pghatana.media.focusedModules=launcher", command)
        self.assertIn(":services:media:launcher:test", command)
        self.assertIn("missingDocumentIntelligenceIsTypedUnavailableEvenWhenPartialIsAllowed",
                      command[command.index("--tests") + 1])
        self.assertIn(selector, stack.VISION_DI_CLIENT_TEST_SELECTORS)
        self.assertEqual(
            stack.MEDIA_ROOT / "launcher/build/test-results/test" / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_licensed_source_selectors_use_exact_full_composite_methods(self):
        cases = {
            "j07-licensed": (
                "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
                "kenneyCc0J07RestorationUsesExactLicenseRegistrationAndSurvivesRestart",
            ),
            "j08-licensed": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBbbRestorationUsesNoiseBlurColorSourceAndMeasuresAgainstIndependentReference",
            ),
            "j08-browser": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBbbExplorerComparisonReadsBackAfterRestartAndDeniesAfterRegistrarRevocation",
            ),
            "j08-faults": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBbbRestorationFaultsFailClosedAndRecoverAcrossRestartAndKilledFfmpeg",
            ),
            "j10-licensed": (
                "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
                "blenderCcByJ10ReferenceScenePreservesExactLicenseLineageAcrossRestart",
            ),
            "j17-licensed": (
                "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
                "kenneyCc0J17MasteringUsesExactLicenseRegistrationsAndSurvivesRestart",
            ),
            "j18-licensed-rights": (
                "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
                "j18LicensedCandidatesRegisterExactProcessingRightsAndSurviveRestart",
            ),
            "j19-licensed": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBigBuckBunnySearchUsesFrozenBoundsAndReplaysFromPostgresAndS3",
            ),
            "j19-faults": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBbbSearchAbstainsAndRecoversAfterCancellationAndKilledEncode",
            ),
        }
        for selector, (test_class, method) in cases.items():
            with self.subTest(selector=selector):
                self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
                self.assertEqual(method, stack.TEST_SELECTOR_METHODS[selector])
                self.assertIn(selector, stack.LICENSED_SOURCE_TEST_SELECTORS)
                if selector in {"j07-licensed", "j17-licensed", "j19-licensed", "j19-faults"}:
                    self.assertIn(selector, stack.PRODUCT_LICENSE_TEST_SELECTORS)
                command = stack._selector_gradle_command(selector)
                self.assertIn("-Pghatana.media.compositeScope=FULL", command)
                self.assertIn(":services:media:integration-tests:test", command)
                self.assertEqual(test_class + "." + method, command[command.index("--tests") + 1])

    def test_fault_selectors_target_the_original_exact_fault_journeys(self):
        cases = {
            "j07-faults": (
                "com.ghatana.media.integration.MediaDevAudioRestorationFaultIT",
                "faultsLeaveExactlyTheRightRegistrationsAndNeverRunTheEngineWhenRefused",
            ),
            "j17-faults": (
                "com.ghatana.media.integration.MediaDevMasterIT",
                "realLauncherMastersOriginalStemsToTheTargetAndSurvivesTheFaultSuite",
            ),
            "j19-faults": (
                "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
                "licensedBbbSearchAbstainsAndRecoversAfterCancellationAndKilledEncode",
            ),
        }
        for selector, (test_class, method) in cases.items():
            with self.subTest(selector=selector):
                self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
                self.assertEqual(method, stack.TEST_SELECTOR_METHODS[selector])
                self.assertIn(selector, stack.FULL_COMPOSITE_TEST_SELECTORS)
                command = stack._selector_gradle_command(selector)
                self.assertIn("-Pghatana.media.compositeScope=FULL", command)
                self.assertIn(":services:media:integration-tests:test", command)
                self.assertEqual(test_class + "." + method, command[command.index("--tests") + 1])
        self.assertNotIn("j17-faults", stack.PRODUCT_LICENSE_TEST_SELECTORS)

    def test_render_tool_environment_maps_media_paths_without_overriding_ghatana_values(self):
        env = {
            "PATH": "/task/bin",
            "MEDIA_DEV_RENDER_FFMPEG": "/media/ffmpeg",
            "MEDIA_DEV_RENDER_FFPROBE": "/media/ffprobe",
            "GHATANA_MEDIA_FFMPEG": "/owner/ffmpeg",
        }
        with mock.patch.object(stack.shutil, "which") as which:
            stack._configure_render_tool_environment(env)

        which.assert_not_called()
        self.assertEqual("/media/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/media/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])
        self.assertEqual("/owner/ffmpeg", env["GHATANA_MEDIA_FFMPEG"])
        self.assertEqual("/media/ffprobe", env["GHATANA_MEDIA_FFPROBE"])

    def test_render_tool_environment_maps_installed_tools_when_environment_is_missing(self):
        env = {"PATH": "/task/bin"}
        with mock.patch.object(
                stack.shutil, "which", side_effect=["/usr/bin/ffmpeg", "/usr/bin/ffprobe"]) as which:
            stack._configure_render_tool_environment(env)

        self.assertEqual(2, which.call_count)
        self.assertEqual("/usr/bin/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/usr/bin/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])
        self.assertEqual("/usr/bin/ffmpeg", env["GHATANA_MEDIA_FFMPEG"])
        self.assertEqual("/usr/bin/ffprobe", env["GHATANA_MEDIA_FFPROBE"])

    def test_render_tool_environment_uses_explicit_ghatana_paths_before_path_fallback(self):
        env = {
            "PATH": "/task/bin",
            "GHATANA_MEDIA_FFMPEG": "/owner/ffmpeg",
            "GHATANA_MEDIA_FFPROBE": "/owner/ffprobe",
        }
        with mock.patch.object(stack.shutil, "which") as which:
            stack._configure_render_tool_environment(env)

        which.assert_not_called()
        self.assertEqual("/owner/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/owner/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])

    def test_local_identity_api_json_uses_the_http_helper_contract(self):
        with mock.patch.object(stack, "_container_api", return_value=(200, b'{"enabled":true}')) as request:
            status, value = stack._api_json("GET", "/admin/realms/ghatana-media/clients", "worker-token")
        self.assertEqual((200, {"enabled": True}), (status, value))
        request.assert_called_once_with(
            "GET", "/admin/realms/ghatana-media/clients", token="worker-token", body=None)

    def test_workspace_tenant_mapper_uses_the_owner_profile_attribute(self):
        expected = next(mapper for mapper in stack._workspace_mappers()
                        if mapper["name"] == "workspace-tenant-id")
        existing = {**expected, "id": "mapper-id", "config": {**expected["config"], "user.attribute": "tenantId"}}
        with mock.patch.object(stack, "_api_json", side_effect=[(200, [existing]), (204, None)]) as request:
            stack._ensure_protocol_mappers("admin-token", "client-id", [expected], "local Explorer")
        self.assertEqual("tenant_id", request.call_args.args[3]["config"]["user.attribute"])
        self.assertEqual("mapper-id", request.call_args.args[3]["id"])

    def test_explorer_reconciliation_removes_roles_scope_and_creates_all_managed_mappers(self):
        calls = []
        scope_reads = {"default-client-scopes": 0, "optional-client-scopes": 0}
        mapper_reads = 0

        def api(method, path, token, body=None):
            nonlocal mapper_reads
            calls.append((method, path, body))
            for endpoint, others in (("default-client-scopes", [{"id": "profile-scope-id", "name": "profile"}]),
                                     ("optional-client-scopes", [{"id": "phone-scope-id", "name": "phone"}])):
                if method == "GET" and path.endswith("/" + endpoint):
                    scope_reads[endpoint] += 1
                    if scope_reads[endpoint] == 1:
                        return 200, [{"id": "roles-scope-id", "name": "roles"}, *others]
                    return 200, others
            if method == "GET" and path.endswith("/protocol-mappers/models"):
                mapper_reads += 1
                if mapper_reads == 1:
                    return 200, []
                installed = [body for verb, _, body in calls if verb == "POST" and body is not None]
                return 200, [{**mapper, "id": f"mapper-{mapper['name']}",
                              "config": {**mapper["config"], "keycloak-default": "false"}}
                             for mapper in installed]
            if method == "DELETE":
                return 204, None
            if method == "POST":
                return 201, None
            self.fail(f"unexpected Keycloak request: {method} {path}")

        with mock.patch.object(stack, "_api_json", side_effect=api):
            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")

        deletes = [path for method, path, _ in calls if method == "DELETE"]
        self.assertEqual(2, len(deletes))
        self.assertTrue(any("/default-client-scopes/roles-scope-id" in path for path in deletes))
        self.assertTrue(any("/optional-client-scopes/roles-scope-id" in path for path in deletes))
        self.assertEqual({"default-client-scopes": 2, "optional-client-scopes": 2}, scope_reads)
        self.assertEqual(2, mapper_reads)
        installed = [body for method, _, body in calls if method == "POST"]
        self.assertEqual({mapper["name"] for mapper in stack._explorer_mappers()},
                         {mapper["name"] for mapper in installed})
        direct_roles = next(mapper for mapper in installed
                            if mapper["name"] == "media-explorer-realm-roles")
        self.assertEqual("oidc-usermodel-realm-role-mapper", direct_roles["protocolMapper"])
        self.assertEqual("realm_access.roles", direct_roles["config"]["claim.name"])
        self.assertEqual("true", direct_roles["config"]["access.token.claim"])

    def test_explorer_reconciliation_fails_closed_on_scope_or_mapper_readback_mismatch(self):
        for mismatch in ("scope", "mapper"):
            with self.subTest(mismatch=mismatch):
                scope_reads = {"default-client-scopes": 0, "optional-client-scopes": 0}
                mapper_reads = 0
                calls = []

                def api(method, path, token, body=None):
                    nonlocal mapper_reads
                    calls.append((method, path, body))
                    for endpoint in scope_reads:
                        if method == "GET" and path.endswith("/" + endpoint):
                            scope_reads[endpoint] += 1
                            if scope_reads[endpoint] == 1:
                                return 200, [{"id": f"{endpoint}-roles", "name": "roles"}]
                            if mismatch == "scope" and endpoint == "default-client-scopes":
                                return 200, [{"id": f"{endpoint}-roles", "name": "roles"}]
                            return 200, []
                    if method == "GET" and path.endswith("/protocol-mappers/models"):
                        mapper_reads += 1
                        if mapper_reads == 1:
                            return 200, []
                        installed = [entry[2] for entry in calls if entry[0] == "POST" and entry[2] is not None]
                        readback = [{**mapper, "id": f"mapper-{mapper['name']}"} for mapper in installed]
                        if mismatch == "mapper":
                            readback[0] = {**readback[0],
                                           "config": {**readback[0]["config"], "claim.value": "wrong"}}
                        return 200, readback
                    if method == "DELETE":
                        return 204, None
                    if method == "POST":
                        return 201, None
                    self.fail(f"unexpected Keycloak request: {method} {path}")

                with mock.patch.object(stack, "_api_json", side_effect=api):
                    if mismatch == "scope":
                        with self.assertRaisesRegex(stack.StackError, "role scope remains assigned"):
                            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")
                        self.assertEqual(2, scope_reads["optional-client-scopes"])
                        self.assertEqual(0, mapper_reads)
                    else:
                        with self.assertRaisesRegex(stack.StackError, "mapper readback does not match"):
                            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")
                        self.assertEqual(2, mapper_reads)

    def test_explorer_protocol_mapper_reconciliation_updates_drift_and_creates_missing(self):
        expected = stack._explorer_mappers()[:2]
        drifted = {**expected[0], "id": "workspace-purpose-id",
                   "config": {**expected[0]["config"], "claim.value": "wrong-purpose"}}
        calls = []

        def api(method, path, token, body=None):
            calls.append((method, path, body))
            if method == "GET":
                return 200, [drifted]
            if method == "PUT":
                return 204, None
            if method == "POST":
                return 201, None
            self.fail(f"unexpected Keycloak request: {method} {path}")

        with mock.patch.object(stack, "_api_json", side_effect=api):
            stack._ensure_protocol_mappers("admin-token", "explorer-client-id", expected, "test Explorer")

        updates = [call for call in calls if call[0] == "PUT"]
        creates = [call for call in calls if call[0] == "POST"]
        self.assertEqual(1, len(updates))
        self.assertEqual("workspace-purpose-id", updates[0][2]["id"])
        self.assertEqual(expected[0]["config"], updates[0][2]["config"])
        self.assertEqual([expected[1]], [call[2] for call in creates])

    def test_s3_bucket_bootstrap_sends_credentials_only_over_stdin(self):
        env = {"MINIO_ROOT_USER": "local-user", "MINIO_ROOT_PASSWORD": "private-s3-password"}
        results = [subprocess.CompletedProcess([], 0), subprocess.CompletedProcess([], 0)]
        with mock.patch.object(stack, "_compose", side_effect=results) as compose:
            stack._create_bucket(pathlib.Path("state"), pathlib.Path("shared"), env, "media-local-bucket")
        first_args = compose.call_args_list[0].args[2]
        first_input = compose.call_args_list[0].kwargs["input_bytes"]
        second_args = compose.call_args_list[1].args[2]
        self.assertIn("alias", first_args)
        self.assertIn("mb", second_args)
        self.assertNotIn("local-user", " ".join(first_args))
        self.assertNotIn("private-s3-password", " ".join(first_args))
        self.assertEqual(b"local-user\nprivate-s3-password\n", first_input)

    def test_compose_sources_keep_endpoints_loopback_only_and_no_latest_images(self):
        source = (STACK_PATH.parent / "compose.yml").read_text()
        self.assertIn('127.0.0.1:${MEDIA_LOCAL_KEYCLOAK_PORT:-18180}:8080', source)
        self.assertIn('127.0.0.1:${MEDIA_LOCAL_SHARED_PORT:-18443}:8443', source)
        self.assertIn('127.0.0.1:${MEDIA_LOCAL_MEDIA_PORT:-18090}:8090', source)
        self.assertIn('127.0.0.1:${MEDIA_LOCAL_S3_PORT:-19000}:9000', source)
        self.assertNotIn('5432:5432', source)
        self.assertNotIn(":latest", source)
        self.assertIn("MEDIA_JOB_WORKLOAD_CLIENT_SECRET_FILE", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED: ${MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED:-false}", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL", source)
        self.assertIn("media-lifecycle-subscriber-client-secret:/run/secrets/media-lifecycle-subscriber-client-secret:ro", source)
        self.assertIn("/run/media/trust.p12:ro", source)
        self.assertIn("/run/media/ca.crt:ro", source)
        self.assertIn("trustStorePassword", source)
        self.assertIn("MEDIA_DEV_JWT_HMAC_SECRET", source)
        self.assertIn("MEDIA_DEV_IDENTITY_ENABLED: ${MEDIA_DEV_IDENTITY_ENABLED:-false}", source)
        self.assertIn("MEDIA_DEV_JWT_HMAC_SECRET: ${MEDIA_DEV_JWT_HMAC_SECRET:-}", source)
        self.assertIn("MEDIA_RIGHTS_DEV_ENABLED: ${MEDIA_RIGHTS_DEV_ENABLED:-false}", source)
        self.assertIn('MEDIA_JOB_DELEGATION_REQUIRED: "true"', source)
        self.assertIn("MEDIA_OIDC_REQUIRED: ${MEDIA_OIDC_REQUIRED:-true}", source)
        self.assertIn(
            'MEDIA_OIDC_JWKS_URI: "${MEDIA_OIDC_JWKS_URI:-https://shared-https:9443/', source
        )
        self.assertIn("MEDIA_OIDC_TENANT_CLAIM: ${MEDIA_OIDC_TENANT_CLAIM:-tenant_id}", source)
        self.assertIn(
            "MEDIA_OIDC_PERMISSION_CLAIMS: ${MEDIA_OIDC_PERMISSION_CLAIMS:-realm_access.roles}", source
        )
        example = (STACK_PATH.parents[2] / ".env.example").read_text()
        for key in (
            "WORKSPACE_OIDC_ISSUER",
            "WORKSPACE_OIDC_JWKS_URL",
            "WORKSPACE_OIDC_AUDIENCE",
            "VITE_MEDIA_OIDC_ISSUER",
            "VITE_MEDIA_OIDC_CLIENT_ID",
            "MEDIA_OIDC_ISSUER",
            "MEDIA_OIDC_AUDIENCE",
            "MEDIA_OIDC_REQUIRED",
            "MEDIA_OIDC_JWKS_URI",
            "MEDIA_OIDC_TENANT_CLAIM",
            "MEDIA_OIDC_PERMISSION_CLAIMS",
            "MEDIA_DEV_IDENTITY_ENABLED",
            "MEDIA_DEV_JWT_HMAC_SECRET",
            "MEDIA_RIGHTS_DEV_ENABLED",
        ):
            self.assertRegex(example, rf"(?m)^{key}=.*$")
        self.assertRegex(example, r"(?m)^MEDIA_DEV_IDENTITY_ENABLED=false$")
        self.assertRegex(example, r"(?m)^MEDIA_DEV_JWT_HMAC_SECRET=$")
        self.assertRegex(example, r"(?m)^MEDIA_RIGHTS_DEV_ENABLED=false$")
        self.assertNotIn("MEDIA_OIDC_JWKS_URI: http://keycloak", source)
        self.assertIn("MEDIA_TIMELINE_DB_URL", source)
        self.assertIn('MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED: "true"', source)
        self.assertIn("media-dev-entrypoint", source)
        self.assertIn("MEDIA_DEV_RENDER_FFMPEG: /usr/bin/ffmpeg", source)
        dockerfile = (STACK_PATH.parent / "Media.Dockerfile").read_text()
        self.assertIn("ffmpeg=8.1.4-r0", dockerfile)
        self.assertIn("socat=1.8.1.3-r0", dockerfile)
        self.assertIn("!deploy/local-dev/media-dev-entrypoint.sh", (STACK_PATH.parents[2] / ".dockerignore").read_text())


if __name__ == "__main__":
    unittest.main()
