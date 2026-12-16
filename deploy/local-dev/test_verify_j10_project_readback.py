import copy
import hashlib
import json
import unittest

import stack
import verify_j10_project_readback as readback


class ProjectReadbackTest(unittest.TestCase):
    def fixture(self):
        refs = [{"artifactId": name, "artifactVersionId": "v1"} for name in ("video", "scene0", "scene1", "scene2", "source")]
        candidate = {"candidate": refs[0], "observation": {"artifactId": "observation", "artifactVersionId": "v1"},
                     "sourceId": "source", "sourceVersion": "v1", "runId": "run"}
        graphs = []
        for i in range(3):
            content = json.dumps({"schema": "media.dev.reference-scene-graph.v1", "runId": "run", "sceneIndex": i,
                                  "candidate": refs[0], "observation": candidate["observation"], "source": refs[-1],
                                  "sceneArtifact": refs[i + 1], "generator": {"generativeModelUsed": False}}).encode()
            graphs.append({"id": f"graph{i}", "version": "v1", "contentHex": content.hex(),
                           "sha256": hashlib.sha256(content).hexdigest(),
                           "assets": [{**refs[j], "assetId": str(j)} for j in (0, i + 1, 4)]})
        binding = {"principal": "owner", "workspace": "workspace", "revisionId": "revision", "timelineId": "timeline",
                   "sceneGraphs": [{"sceneGraphId": f"graph{i}", "semanticVersion": "v1"} for i in range(3)]}
        timelines = [{"graph": {"timelineId": "timeline", "clips": [{"source": r} for r in refs]}}]
        observed = {"owner": "owner", "workspace": "workspace", "head": "revision", "revision": "revision", "parent": "prior",
                    "timelines": timelines, "parentTimelines": copy.deepcopy(timelines), "graphs": graphs,
                    "members": [{**r, "assetId": str(i)} for i, r in enumerate(refs)]}
        return binding, candidate, observed

    def test_exact_graphs_and_membership(self):
        readback.validate(*self.fixture())

    def test_rejects_changed_graph_bytes_and_membership(self):
        binding, candidate, observed = self.fixture()
        observed["graphs"][0]["contentHex"] = "00"
        with self.assertRaises(stack.StackError):
            readback.validate(binding, candidate, observed)
        binding, candidate, observed = self.fixture()
        observed["graphs"][0]["assets"][0]["assetId"] = "another-asset"
        with self.assertRaises(stack.StackError):
            readback.validate(binding, candidate, observed)

    def test_rejects_changed_head_or_prior_revision(self):
        binding, candidate, observed = self.fixture()
        observed["head"] = "other"
        with self.assertRaises(stack.StackError):
            readback.validate(binding, candidate, observed)
        binding, candidate, observed = self.fixture()
        observed["parentTimelines"] = []
        with self.assertRaises(stack.StackError):
            readback.validate(binding, candidate, observed)


if __name__ == "__main__":
    unittest.main()
