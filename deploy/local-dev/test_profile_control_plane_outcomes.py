"""Keep client-side shedding distinct from canonical server rejections."""
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

import profile_control_plane as profile


class ProfileOutcomeTest(unittest.TestCase):
    def test_drained_run_rejects_journal_from_another_run(self):
        report = {
            "schema": "media.dev.capacity-profile.v1", "scope": "DEV_ONLY_CONTROL_PLANE",
            "runId": "a" * 32, "submitted": 1, "targetRestored": True, "cancelRoleRestored": True,
            "unknownRequestIds": [], "unresolvedJobIds": [],
            "externalWork": {"state": "EXCLUDED_BY_INSTALLED_HOLD", "intervals": []},
        }
        events = [{"state": "SUBMITTING", "requestId": "pxd296-" + "b" * 32 + "-1"}]
        with patch.object(profile.stack, "_load_json", return_value=report), \
             patch.object(profile, "_journal_events", return_value=iter(events)), \
             patch.object(profile.transcode, "transcode_request", return_value={}):
            with self.assertRaisesRegex(profile.stack.StackError, "reported run"):
                profile.verify_drained_run(Path("."), None, {"targetBindingRef": "target"},
                                           {"targetBindingRef": "target"})

    def test_busy_lane_is_client_shed(self):
        release = threading.Event()

        class Driver:
            halted = threading.Event()

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                return 1

            def cancel(self, job):
                release.wait(0.1)

            def submit(self, arrival, on_dispatch=None):
                on_dispatch()
                return "replacement", 1

        result = profile.run_window(Driver(), ["job"], 12, 1000)["admission"]
        self.assertGreater(result["clientShed"], 0)
        self.assertEqual(result["rejected"], 0)
        self.assertEqual(result["offered"], result["startedWorkflows"] + result["clientShed"])
        self.assertEqual(result["startedWorkflows"], result["succeeded"])

    def test_canonical_rejection_is_not_client_shed(self):
        class Driver:
            halted = threading.Event()

            def read(self, job, index, on_dispatch=None):
                on_dispatch()
                return 1

            def cancel(self, job):
                pass

            def submit(self, arrival, on_dispatch=None):
                on_dispatch()
                raise profile.Rejected("canonical rejection")

        result = profile.run_window(Driver(), ["job"], 1, 50)["admission"]
        self.assertEqual(result["rejected"], 1)
        self.assertEqual(result["clientShed"], 0)
        self.assertEqual(result["startedWorkflows"], 1)


if __name__ == "__main__":
    unittest.main()
