#!/usr/bin/env python3
"""Read the exact installed J-10 project revision and immutable graph membership."""
import argparse
import hashlib
import json
from pathlib import Path
import re

import stack
import transcode_policy


def require(condition, message):
    if not condition:
        raise stack.StackError("J-10 project readback: " + message)


def ref(value):
    require(isinstance(value, dict), "invalid artifact reference")
    result = {key: value.get(key) for key in ("artifactId", "artifactVersionId")}
    require(all(isinstance(v, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", v)
                for v in result.values()), "invalid artifact identity")
    return result


def validate(binding, candidate, observed):
    require(observed["owner"] == binding["principal"] and observed["workspace"] == binding["workspace"]
            and observed["head"] == binding["revisionId"] and observed["revision"] == binding["revisionId"]
            and bool(observed["parent"]) and observed["parentTimelines"] == observed["timelines"],
            "project ownership, head or immutable parent differs")
    timelines = observed["timelines"]
    require(len(timelines) == 1 and timelines[0]["graph"]["timelineId"] == binding["timelineId"], "timeline differs")
    clips = timelines[0]["graph"]["clips"]
    timeline_sources = {tuple(ref(c["source"]).values()) for c in clips}
    members = observed["members"]
    require(len(members) == len(timeline_sources) and {tuple(ref(m).values()) for m in members} == timeline_sources
            and len({m["assetId"] for m in members}) == len(members), "asset membership differs")
    by_ref = {tuple(ref(m).values()): m["assetId"] for m in members}
    graphs = observed["graphs"]
    require(len(graphs) == 3 and len(binding["sceneGraphs"]) == 3, "graph count differs")
    for index, (graph, expected) in enumerate(zip(graphs, binding["sceneGraphs"])):
        require(graph["id"] == expected["sceneGraphId"] and graph["version"] == expected["semanticVersion"],
                "graph identity differs")
        content_bytes = bytes.fromhex(graph["contentHex"])
        require(hashlib.sha256(content_bytes).hexdigest() == graph["sha256"], "graph digest differs")
        content = json.loads(content_bytes)
        original = {"artifactId": candidate["sourceId"], "artifactVersionId": candidate["sourceVersion"]}
        require(content["schema"] == "media.dev.reference-scene-graph.v1" and content["runId"] == candidate["runId"]
                and content["sceneIndex"] == index and ref(content["candidate"]) == ref(candidate["candidate"])
                and ref(content["observation"]) == ref(candidate["observation"])
                and ref(content["source"]) == original and content["generator"]["generativeModelUsed"] is False,
                "graph provenance differs")
        expected_refs = [ref(candidate["candidate"]), ref(content["sceneArtifact"]), original]
        require([ref(a) for a in graph["assets"]] == expected_refs
                and all(a["assetId"] == by_ref.get(tuple(ref(a).values())) for a in graph["assets"]),
                "graph asset membership differs")


def run(state, username, faults=False):
    import os
    env = dict(os.environ, MEDIA_J10_OWNER_USERNAME=username)
    stack._installed_owner_environment(state, env, "J10")
    target = stack._load_json(state / "target.json")
    binding = json.loads(stack._read_private(state / "j10-project-binding.json"))
    candidate = json.loads(stack._read_private(state / "j10-project-candidate.json"))
    require(binding["principal"] == env["MEDIA_J10_PRINCIPAL"] and binding["workspace"] == env["MEDIA_J10_WORKSPACE"]
            and binding["target"] == target["targetBindingRef"] and candidate["runId"] == binding["runId"], "target differs")
    project = transcode_policy.literal(binding["projectId"])
    revision = transcode_policy.literal(binding["revisionId"])
    query = f"""SET search_path=media_dev_timeline;
      SELECT json_build_object('owner',p.owner_principal_id,'workspace',p.workspace_id,
        'head',p.head_revision_id,'revision',r.revision_id,'parent',r.parent_revision_id,
        'timelines',r.timeline_snapshots,'parentTimelines',pr.timeline_snapshots,
        'members',coalesce((SELECT json_agg(json_build_object('assetId',m.media_asset_id,'artifactId',m.artifact_id,
            'artifactVersionId',m.artifact_version_id) ORDER BY m.ref_order)
          FROM media_project_revision_asset_version_refs m WHERE m.tenant_id=p.tenant_id
            AND m.project_id=p.project_id AND m.revision_id=r.revision_id), '[]'::json),
        'membershipState',(SELECT evidence_state FROM media_project_revision_asset_memberships m
          WHERE m.tenant_id=p.tenant_id AND m.project_id=p.project_id AND m.revision_id=r.revision_id),
        'graphs',coalesce((SELECT json_agg(json_build_object('id',g.scene_graph_id,'version',g.semantic_version,
          'contentHex',encode(g.content_bytes,'hex'),'sha256',trim(g.content_sha256),
          'assets',coalesce((SELECT json_agg(json_build_object('assetId',a.media_asset_id,'artifactId',a.artifact_id,
            'artifactVersionId',a.artifact_version_id) ORDER BY a.ref_order) FROM media_scene_graph_asset_version_refs a
            WHERE a.tenant_id=g.tenant_id AND a.project_id=g.project_id AND a.scene_graph_id=g.scene_graph_id
              AND a.semantic_version=g.semantic_version),'[]'::json)) ORDER BY g.scene_graph_id)
          FROM media_scene_graph_versions g WHERE g.tenant_id=p.tenant_id AND g.project_id=p.project_id),'[]'::json))
      FROM media_timeline_projects p JOIN media_timeline_revisions r ON r.tenant_id=p.tenant_id
        AND r.project_id=p.project_id AND r.revision_id={revision}
      JOIN media_timeline_revisions pr ON pr.tenant_id=r.tenant_id AND pr.project_id=r.project_id
        AND pr.revision_id=r.parent_revision_id WHERE p.tenant_id='media-local' AND p.project_id={project}"""
    observed = json.loads(stack._psql(state, stack.MEDIA_ROOT.parent / "ghatana-shared", target["mediaDatabase"], query))
    require(observed["membershipState"] == "EXACT", "membership is not exact")
    validate(binding, candidate, observed)
    # The project candidate is a distinct, renewed-license run. The ordinary
    # J-10 readback points to the earlier historical reference binding.
    env["MEDIA_J10_BINDING_FILE"] = str(state / "j10-project-candidate.json")
    result = stack._run(["node", "apps/media-experience-explorer/test/dev-installed-reference-scene.mjs", "--readback"],
                        cwd=stack.MEDIA_ROOT, env=env, timeout=600, check=False)
    require(result.returncode == 0, "candidate or continuity API readback failed")
    require(json.loads(result.stdout) == candidate, "candidate binding changed")
    if faults:
        result = stack._run(["node", "apps/media-experience-explorer/test/dev-installed-reference-scene.mjs", "--faults-project"],
                            cwd=stack.MEDIA_ROOT, env=env, timeout=600, check=False)
        require(result.returncode == 0, "bounded fault checks failed")
        outcome = json.loads(result.stdout)
        require(outcome.get("runId") == candidate["runId"]
                and all(outcome.get(k) is True for k in ("replay", "conflict", "missingReference",
                                                        "continuityFailure", "modelUnavailable")), "fault result differs")
    print("J-10 exact project graph, asset membership, candidate and continuity read back.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("--faults", action="store_true", help="also run bounded fault checks on the existing candidate")
    args = parser.parse_args()
    run(args.state_dir.resolve(strict=True), args.owner_username, args.faults)
