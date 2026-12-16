"""Run or read back J-10 against the selected installed owner and catalog."""
import json
import os
import re

import stack


def run(state, username, readback=False):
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
    elif readback:
        raise stack.StackError("J-10 has no previously verified binding")
    env["MEDIA_J10_BINDING_FILE"] = str(binding_file)
    command = ["node", "apps/media-experience-explorer/test/dev-installed-reference-scene.mjs"]
    if readback:
        command.append("--readback")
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
    fields = ("runId", "referenceSetId", "sourceId", "sourceVersion")
    if any(not isinstance(binding.get(key), str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", binding[key])
           for key in fields):
        raise stack.StackError("J-10 returned an invalid identity")
    if not readback:
        if saved is not None and any(saved.get(key) != binding[key] for key in fields):
            raise stack.StackError("J-10 changed the existing request binding")
        if not binding_file.exists():
            stack._write_private(binding_file, json.dumps({**binding, **owner}) + "\n", 0o400, exclusive=True)
    print("J-10 authored template, exact stored PNG pixels, replay and typed unavailability verified."
          if not readback else "J-10 exact stored PNG pixels and run read back.")
