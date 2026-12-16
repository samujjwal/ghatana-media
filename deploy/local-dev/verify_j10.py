"""Run or read back J-10 against the selected installed owner and catalog."""
import json
import os
import re

import stack


def run(state, username, readback=False, project_stage=None):
    env = dict(os.environ, MEDIA_J10_OWNER_USERNAME=username)
    stack._installed_owner_environment(state, env, "J10")
    target = stack._load_json(state / "target.json")
    binding_file = state / "j10-reference-binding.json"
    owner = {"principal": env["MEDIA_J10_PRINCIPAL"], "workspace": env["MEDIA_J10_WORKSPACE"],
             "target": target["targetBindingRef"]}
    saved = None
    if binding_file.exists():
        saved = json.loads(stack._read_private(binding_file, max_bytes=4096))
        if any(saved.get(key) != value for key, value in owner.items()):
            raise stack.StackError("J-10 binding does not match the selected owner and target")
        if readback and saved.get("bindingRevision") != 2:
            raise stack.StackError("run J-10 once to establish candidate-bound continuity before readback")
    elif readback or project_stage:
        raise stack.StackError("J-10 has no previously verified binding")
    env["MEDIA_J10_BINDING_FILE"] = str(binding_file)
    command = ["node", "apps/media-experience-explorer/test/dev-installed-reference-scene.mjs"]
    if readback:
        command.append("--readback")
    if project_stage:
        if saved.get("bindingRevision") != 2 or project_stage not in {
                "prepare-project-binding", "prepare-project-graphs", "bind-project"}:
            raise stack.StackError("J-10 requires a current candidate-bound result")
        binding_file = state / "j10-project-candidate.json"
        if not binding_file.exists():
            raise stack.StackError("prepare the separately licensed J-10 project candidate first")
        saved = json.loads(stack._read_private(binding_file, max_bytes=4096))
        if saved.get("bindingRevision") != 2 or any(saved.get(key) != value for key, value in owner.items()):
            raise stack.StackError("J-10 project candidate does not match the selected owner and target")
        env["MEDIA_J10_BINDING_FILE"] = str(binding_file)
        command.append("--" + project_stage)
    result = stack._run(command, cwd=stack.MEDIA_ROOT, env=env, timeout=600, check=False)
    if result.returncode:
        diagnostic = result.stderr.decode(errors="replace")
        match = re.search(r"J-10 installed check failed: ((?:GET|POST|PUT) /[A-Za-z0-9/_-]+ HTTP [0-9]{3} [A-Z_]*)(?:\n|$)",
                          diagnostic)
        raise stack.StackError("J-10 failed" + (": " + match.group(1) if match else " during verification"))
    try:
        binding = json.loads(result.stdout)
    except (ValueError, TypeError) as error:
        raise stack.StackError("J-10 returned an invalid result") from error
    if project_stage:
        return project_result(state, owner, saved, project_stage, binding)
    fields = ("runId", "referenceSetId", "sourceId", "sourceVersion")
    if any(not isinstance(binding.get(key), str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", binding[key])
           for key in fields):
        raise stack.StackError("J-10 returned an invalid identity")
    for name, content_type in (("candidate", "video/mp4"), ("observation", "application/json")):
        artifact = binding.get(name, {})
        if (artifact.get("contentType") != content_type or not isinstance(artifact.get("artifactId"), str)
                or not isinstance(artifact.get("artifactVersionId"), str)
                or not re.fullmatch(r"[0-9a-f]{64}", str(artifact.get("sha256", "")))
                or not isinstance(artifact.get("sizeBytes"), int) or artifact["sizeBytes"] <= 0):
            raise stack.StackError("J-10 returned an invalid video or observation binding")
    if not readback:
        if binding.get("bindingRevision") != 2:
            raise stack.StackError("J-10 returned no candidate-bound continuity revision")
        if saved is not None:
            same_source = all(saved.get(key) == binding[key] for key in ("sourceId", "sourceVersion"))
            same_result = all(saved.get(key) == binding[key] for key in ("referenceSetId", "runId"))
            if not same_source or (saved.get("bindingRevision") in (1, 2) and not same_result):
                raise stack.StackError("J-10 changed the existing source or request binding")
            if saved.get("bindingRevision") == 2 and any(saved.get(key) != binding[key] for key in ("candidate", "observation")):
                raise stack.StackError("J-10 changed the existing video or observation binding")
        if saved is None or saved.get("bindingRevision") != 2:
            previous = {"previousRunId": saved["runId"], "previousReferenceSetId": saved["referenceSetId"]} if saved else {}
            stack._write_private(binding_file, json.dumps({**binding, **owner, **previous}) + "\n", 0o400,
                                 exclusive=saved is None)
    print("J-10 authored video, candidate-bound continuity, independent decode and replay verified."
          if not readback else "J-10 exact stored video, continuity observation and source frames read back.")


def project_result(state, owner, saved, stage, result):
    opaque = lambda value: isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", value)
    if not isinstance(result, dict) or not opaque(result.get("projectId")) or not opaque(result.get("timelineId")):
        raise stack.StackError("J-10 returned an invalid project binding")
    if stage == "bind-project":
        if (not opaque(result.get("revisionId")) or result.get("candidate") != saved["candidate"]["artifactId"]
                or not isinstance(result.get("sceneGraphs"), list) or len(result["sceneGraphs"]) != 3):
            raise stack.StackError("J-10 returned an invalid graph binding")
        path = state / "j10-project-binding.json"
        binding = {**result, **owner, "runId": saved["runId"]}
        if path.exists():
            if json.loads(stack._read_private(path)) != binding:
                raise stack.StackError("J-10 project binding changed")
        else:
            stack._write_private(path, json.dumps(binding, sort_keys=True) + "\n", 0o400, exclusive=True)
    else:
        expected = "TIMELINE_EDIT" if stage == "prepare-project-binding" else "SCENE_GRAPH_BIND"
        sources = result.get("sources")
        digests = result.get("sourceDigests")
        if (result.get("stage") != expected or result.get("workspaceId") != owner["workspace"]
                or not opaque(result.get("revisionId")) or not opaque(result.get("timelineSemanticVersionId"))
                or not isinstance(sources, list) or len(sources) != 5
                or not isinstance(digests, list) or len(digests) != len(sources)
                or any(not isinstance(d, str) or not re.fullmatch(r"[0-9a-f]{64}", d) for d in digests)
                or digests[0] != saved["candidate"]["sha256"]
                or any(not isinstance(s, dict) or not opaque(s.get("artifactId"))
                       or not opaque(s.get("artifactVersionId")) for s in sources)
                or sources[0] != {k: saved["candidate"][k] for k in ("artifactId", "artifactVersionId")}
                or sources[-1] != {"artifactId": saved["sourceId"], "artifactVersionId": saved["sourceVersion"]}):
            raise stack.StackError("J-10 returned invalid exact project sources")
    print(json.dumps(result, sort_keys=True))
    return result
