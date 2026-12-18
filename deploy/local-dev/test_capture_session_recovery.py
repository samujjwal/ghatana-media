import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch


SPEC = importlib.util.spec_from_file_location(
    "capture_session_recovery", Path(__file__).with_name("capture-session-recovery.py"))
RECOVERY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RECOVERY)


class CaptureRecoveryTargetTest(unittest.TestCase):
    def test_requires_both_verified_overlays_and_sequence_zero_before_sign_in(self):
        state, shared = Path("/private/state"), Path("/private/shared")
        for grpc, source, start in (([], ["source"], "0"), (["grpc"], [], "0"), (["grpc"], ["source"], "1")):
            installer = {"verify_owner_target": Mock(), "owner_environment": Mock()}
            settings = {"MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES": "1", "MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF": "asset",
                        "MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START": start}
            with (self.subTest(grpc=grpc, source=source, start=start),
                  patch.object(RECOVERY.runpy, "run_path", return_value=installer),
                  patch.object(RECOVERY.stack, "_env_values", return_value=settings),
                  patch.object(RECOVERY.stack, "_capture_grpc_overrides", return_value=grpc),
                  patch.object(RECOVERY.stack, "_capture_source_overrides", return_value=source)):
                with self.assertRaisesRegex(RECOVERY.stack.StackError, "staged video"):
                    RECOVERY.run(state, shared, "owner", "consent")
                installer["owner_environment"].assert_not_called()

    def test_rechecks_listener_and_capture_binding_after_restart_before_second_sign_in(self):
        for failure in ("listener", "pins", "unchanged", None):
            listener = Mock(side_effect=[None, RECOVERY.stack.StackError("listener") if failure == "listener" else None])
            owner = Mock(side_effect=lambda *_: ({}, {}))
            pins = {"MEDIA_CAPTURE_SOURCE_INDEX_SHA256": "a" * 64}
            installer = {"verify_owner_target": listener, "owner_environment": owner}
            with (self.subTest(failure=failure), tempfile.TemporaryDirectory() as tmp,
                  patch.object(RECOVERY.runpy, "run_path", return_value=installer),
                  patch.object(RECOVERY, "capture_pins", side_effect=[pins, {} if failure == "pins" else pins]),
                  patch.object(RECOVERY, "container_id", side_effect=["one", "one" if failure == "unchanged" else "two"]),
                  patch.object(RECOVERY.stack, "recreate_media_target") as restart,
                  patch.object(RECOVERY.stack, "_run", side_effect=[Mock(stdout=b'{"outcome":"CHECKPOINTED"}'),
                               Mock(stdout=b'{"outcome":"DRAINED_AND_REVOKED"}')]) as dispatch):
                state = Path(tmp)
                if failure:
                    with self.assertRaises(RECOVERY.stack.StackError):
                        RECOVERY.run(state, state, "owner", "consent")
                else:
                    self.assertEqual(RECOVERY.run(state, state, "owner", "consent")["outcome"], "DRAINED_AND_REVOKED")
                restart.assert_called_once_with(state, state)
                self.assertEqual(listener.call_count, 2)
                self.assertEqual(owner.call_count, 1 if failure else 2)
                self.assertEqual(dispatch.call_count, owner.call_count)
                for call in dispatch.call_args_list:
                    self.assertEqual(call.kwargs["env"], pins)

    def test_rejects_unverified_listener_before_reading_owner_credentials(self):
        verify = Mock(side_effect=RECOVERY.stack.StackError("wrong listener"))
        state, shared = Path("/private/state"), Path("/private/shared")
        with patch.object(RECOVERY.runpy, "run_path", return_value={"verify_owner_target": verify}) as load, \
                patch.object(RECOVERY.stack, "_owner_workspace_request") as owner:
            with self.assertRaisesRegex(RECOVERY.stack.StackError, "wrong listener"):
                RECOVERY.run(state, shared, "owner", "consent")
            load.assert_called_once_with(str(RECOVERY.HERE / "capture-video-target.py"))
            verify.assert_called_once_with(state, shared)
            owner.assert_not_called()


if __name__ == "__main__":
    unittest.main()
