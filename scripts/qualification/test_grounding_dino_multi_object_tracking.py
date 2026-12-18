"""Tests for independent multi-object track matching."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location(
    "multi_object_probe", Path(__file__).with_name("verify-grounding-dino-multi-object-tracking.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class TrackMatchingTest(unittest.TestCase):
    def setUp(self):
        self.gold = [[[0, 0, 10, 10], [20, 0, 30, 10]] for _ in range(4)]

    def test_distinct_tracks_must_cover_same_frames(self):
        tracks = {"a": [{"frame": i, "box": [0, 0, 10, 10]} for i in range(4)],
                  "b": [{"frame": i, "box": [20, 0, 10, 10]} for i in range(1, 4)]}
        self.assertEqual(probe.match_tracks(tracks, self.gold), {"tracks": ["a", "b"], "frames": [1, 2, 3]})

    def test_one_track_cannot_count_twice(self):
        tracks = {"a": [{"frame": i, "box": [0, 0, 10, 10]} for i in range(4)]}
        self.assertEqual(probe.match_tracks(tracks, self.gold), {"tracks": [], "frames": []})

    def test_disjoint_observations_do_not_count_as_simultaneous(self):
        tracks = {"a": [{"frame": 0, "box": [0, 0, 10, 10]}],
                  "b": [{"frame": 1, "box": [20, 0, 10, 10]}]}
        self.assertEqual(probe.match_tracks(tracks, self.gold)["frames"], [])


if __name__ == "__main__":
    unittest.main()
