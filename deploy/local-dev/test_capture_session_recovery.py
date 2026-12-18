import importlib.util
from pathlib import Path
import unittest
from unittest.mock import Mock, patch


SPEC = importlib.util.spec_from_file_location(
    "capture_session_recovery", Path(__file__).with_name("capture-session-recovery.py"))
RECOVERY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RECOVERY)


class CaptureRecoveryTargetTest(unittest.TestCase):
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
