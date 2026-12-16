"""Target-bound, temporary stock-speech admission for the isolated J-26 runner."""
import contextlib
import fcntl
import hashlib
import json
import os
import pathlib
import platform
import re
import uuid

import stack

SCOPE = "media.operation.synthesis.v1"
RENDER_SCOPE = "media.operation.action.submit-render.v1"
JOURNALS = {SCOPE: "-j26-speech-membership.json", RENDER_SCOPE: "-j18-render-membership.json"}
MODEL_ROOT = pathlib.Path.home() / ".local/share/ghatana-media"
CONTAINER_ROOT = "/opt/j26-kokoro"
STOCK_VOICE = "af_heart"
LIBRARIES = ("libc.so.6", "libm.so.6", "libpthread.so.0", "libdl.so.2", "libutil.so.1",
             "librt.so.1", "libstdc++.so.6", "libgcc_s.so.1", "libgomp.so.1", "libz.so.1",
             "libsndfile.so.1", "libFLAC.so.14", "libvorbis.so.0", "libvorbisenc.so.2", "libopus.so.0",
             "libogg.so.0", "libmpg123.so.0", "libmp3lame.so.0", "libmvec.so.1")


def require(condition, message):
    if not condition:
        raise stack.StackError(message)


def file_sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_stock_binding(model, script, worker):
    """Match the selected publisher revision, stock voice and both runtime scripts to their pins."""
    pin = json.loads((stack.MEDIA_ROOT / "config/model-runtimes/kokoro-82m.manifest.example.json").read_text())
    manifest_path = model / "manifest.json"
    require(manifest_path.is_file() and manifest_path.resolve(strict=True) == manifest_path,
            "Kokoro manifest must be a regular file inside the selected model directory")
    manifest = json.loads(manifest_path.read_text())
    require(all(manifest.get(key) == pin[key] for key in ("modelKey", "modelId", "modality", "source"))
            and manifest.get("license", {}).get("spdx") == "Apache-2.0"
            and manifest.get("voiceCloning") == "NOT_SUPPORTED"
            and "en" in manifest.get("verifiedLanguages", []), "pinned stock Kokoro model is unavailable")
    entries = manifest.get("files", [])
    by_path = {entry["path"]: entry for entry in entries}
    require(len(by_path) == len(entries), "duplicate Kokoro manifest entries")
    required = {"kokoro-v1_0.pth", "config.json", "voices/" + STOCK_VOICE + ".pt",
                "LICENSE-Apache-2.0.txt", "README.md"}
    for expected in (entry for entry in pin["files"] if entry["path"] in required):
        relative = expected["path"]
        path = model / relative
        actual = by_path.get(relative, {})
        require(actual.get("role") == expected["role"] and actual.get("sha256") == expected["sha256"]
                and path.is_file() and path.resolve(strict=True) == path and file_sha256(path) == expected["sha256"],
                "Kokoro artifact differs from its publisher pin: " + relative)
    require(required.issubset({entry["path"] for entry in pin["files"]}), "incomplete Kokoro publisher pins")
    runtime = manifest.get("runtime", {})
    workers = [runtime.get("workerSha256", ""), *runtime.get("additionalWorkerSha256", [])]
    require(runtime.get("name") == "kokoro" and all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)
                                                   for value in workers)
            and script.is_file() and not script.is_symlink() and file_sha256(script) == runtime.get("executableSha256")
            and worker.is_file() and not worker.is_symlink() and file_sha256(worker) in workers,
            "Kokoro runtime differs from the pinned model manifest")


def runtime_mounts(root=MODEL_ROOT):
    """Bind only the pinned model, interpreter, environment and necessary host ABI libraries."""
    require(platform.machine() == "x86_64", "J-26 Kokoro bindings require Linux x86_64")
    model = root / "models/kokoro-82m"
    venv = root / "runtimes/kokoro-venv"
    script = stack.MEDIA_ROOT / "tools/model-runtimes/kokoro_synth.py"
    worker = stack.MEDIA_ROOT / "tools/model-runtimes/kokoro_worker.py"
    verify_stock_binding(model, script, worker)
    python = venv / "bin/python"
    require(python.is_file() and (venv / "pyvenv.cfg").is_file(), "Kokoro Python environment is unavailable")
    # The venv's Python is an absolute symlink. Mount its complete base installation
    # at that exact path so Python can also resolve its standard library.
    executable = python.readlink()
    require(executable.is_absolute() and executable.name == "python3.12" and executable.parent.name == "bin",
            "unsupported Kokoro Python environment layout")
    base = executable.parent.parent
    require((base / "lib/python3.12").is_dir(), "Kokoro base Python is unavailable")
    config = dict(line.split(" = ", 1) for line in (venv / "pyvenv.cfg").read_text().splitlines() if " = " in line)
    home = pathlib.Path(config.get("home", ""))
    require(home.is_absolute() and home.resolve(strict=True) == base.parent.joinpath(base.name, "bin").resolve(),
            "Kokoro Python home does not match its executable")
    pairs = [(model, CONTAINER_ROOT + "/models/kokoro-82m"), (venv, CONTAINER_ROOT + "/venv"),
             (base, str(base)), (script, CONTAINER_ROOT + "/kokoro_synth.py"),
             (worker, CONTAINER_ROOT + "/kokoro_worker.py"),
             (pathlib.Path("/lib64/ld-linux-x86-64.so.2"), "/lib64/ld-linux-x86-64.so.2")]
    if home.parent != base:
        pairs.append((base, str(home.parent)))
    pairs.extend((pathlib.Path("/usr/lib/x86_64-linux-gnu") / lib, "/lib/x86_64-linux-gnu/" + lib)
                 for lib in LIBRARIES)
    # SoundFile falls back to this unversioned name on Alpine, which has no glibc ldconfig.
    pairs.append((pathlib.Path("/usr/lib/x86_64-linux-gnu/libsndfile.so.1"), "/lib/x86_64-linux-gnu/libsndfile.so"))
    require(all(source.exists() for source, _ in pairs), "required Kokoro ABI library is unavailable")
    mounts = [arg for source, destination in pairs for arg in ("-v", f"{source.resolve()}:{destination}:ro")]
    env = {"MEDIA_LOCAL_MODEL_ROOT": CONTAINER_ROOT, "MEDIA_KOKORO_PYTHON": CONTAINER_ROOT + "/venv/bin/python",
           "MEDIA_KOKORO_SCRIPT": CONTAINER_ROOT + "/kokoro_synth.py", "MEDIA_KOKORO_WORKER": "true",
           "MEDIA_KOKORO_WORKER_SCRIPT": CONTAINER_ROOT + "/kokoro_worker.py", "MEDIA_KOKORO_DEVICE": "cpu",
           "MEDIA_KOKORO_VOICES": STOCK_VOICE}
    return mounts, env


def requests_for(base, revision, scope=SCOPE):
    """Make two exact CAS requests, retaining the original scope set and expiry on restore."""
    require(base.get("action") == "grant" and base.get("tenantId") == "media-local"
            and scope in JOURNALS and scope not in base.get("scopes", [])
            and re.fullmatch(r"0|[1-9][0-9]{0,18}", str(revision)),
            "invalid J-26 baseline membership")
    grant = dict(base, requestId=str(uuid.uuid4()), expectedRevision=str(revision), scopes=[*base["scopes"], scope])
    restore = dict(base, requestId=str(uuid.uuid4()), expectedRevision=str(int(revision) + 1))
    return grant, restore


def validate_journal(journal, base, target, scope=SCOPE):
    require(scope in JOURNALS, "unsupported temporary membership scope")
    require(journal.get("targetBindingRef") == target.get("targetBindingRef")
            and re.fullmatch(r"sha256:[0-9a-f]{64}", str(journal.get("targetBindingRef"))),
            "J-26 membership journal belongs to another target")
    grant, restore = journal["grant"], journal["restore"]
    for request, scopes in ((grant, [*base["scopes"], scope]), (restore, base["scopes"])):
        require(set(request) == {"action", "tenantId", "workspaceId", "principalId", "requestId", "expectedRevision",
                                 "scopes", "expiresAt"}
                and all(request[k] == base[k] for k in ("action", "tenantId", "workspaceId", "principalId", "expiresAt"))
                and request["scopes"] == scopes and str(uuid.UUID(request["requestId"])) == request["requestId"]
                and re.fullmatch(r"0|[1-9][0-9]{0,18}", request["expectedRevision"]),
                "J-26 membership journal is inconsistent")
    require(grant["requestId"] != restore["requestId"] and int(restore["expectedRevision"]) == int(grant["expectedRevision"]) + 1
            and int(grant["expectedRevision"]) >= int(base["expectedRevision"]) + 1,
            "J-26 membership journal revision is inconsistent")


def current_baseline(state, username, target):
    """Include an existing, exactly bound J-03 grant without widening it."""
    base = stack._owner_workspace_request(state, username)
    stem = hashlib.sha256(username.encode()).hexdigest()[:16]
    path = state / ("j03-owner-scope-" + stem + ".json")
    if path.exists():
        import j03_target
        saved = json.loads(stack._read_private(path))
        request = j03_target.scope_request(base, target, saved["request"]["requestId"])
        require(saved == {"targetBindingRef": target["targetBindingRef"], "priorRequestId": base["requestId"],
                          "request": request}, "J-03 membership journal differs from the current binding")
        return base, request
    return base, base


@contextlib.contextmanager
def temporary_scope(state, username, scope=SCOPE):
    """Use Shared's authenticated CAS writer and persist the restoration before granting.

    A crash leaves a journal for the next invocation to reconcile. An unrelated
    membership update causes the CAS to fail rather than overwrite that update.
    """
    target = stack._load_json(state / "target.json")
    original, base = current_baseline(state, username, target)
    shared = (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
    stem = hashlib.sha256(username.encode()).hexdigest()[:16]
    require(scope in JOURNALS, "unsupported temporary membership scope")
    lock_path = state / "owners" / (stem + "-j26-speech-membership.lock")
    with lock_path.open("a") as lock:
        os.fchmod(lock.fileno(), 0o600)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)

        def save(path, value):
            stack._write_private(path, json.dumps(value, sort_keys=True) + "\n")
            fd = os.open(path.parent, os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)

        # Replay the original and any recorded J-03 command through the authority
        # before using the latter's scopes and revision as the CAS baseline.
        stack._apply_membership_grant(state, shared, original, target)
        if base != original:
            stack._apply_membership_grant(state, shared, base, target)
        revision = int(base["expectedRevision"]) + 1
        history = []
        for prior_scope, suffix in JOURNALS.items():
            path = state / "owners" / (stem + suffix)
            paths = ([path] if path.exists() else []) + list(path.parent.glob(path.stem + "-r*.json"))
            require(len(paths) <= 128, "temporary membership history exceeds its bounded retention")
            for previous in paths:
                journal = json.loads(stack._read_private(previous))
                validate_journal(journal, base, target, prior_scope)
                history.append((int(journal["grant"]["expectedRevision"]), previous, journal))
        for index, (expected, path, journal) in enumerate(sorted(history, key=lambda item: item[0])):
            # Older runners retained only the latest completed speech cycle. Its
            # restored command is independently replayed through Shared below.
            if index == 0 and expected > revision and journal.get("state") == "RESTORED":
                revision = expected
            require(expected == revision, "temporary membership history has an unverified revision gap")
            if journal.get("state") == "RESTORED":
                stack._apply_membership_grant(state, shared, journal["restore"], target)
            else:
                require(journal.get("state") == "PENDING", "unknown J-26 membership journal state")
                stack._apply_membership_grant(state, shared, journal["grant"], target)
                stack._apply_membership_grant(state, shared, journal["restore"], target)
                journal["state"] = "RESTORED"
                save(path, journal)
            revision = int(journal["restore"]["expectedRevision"]) + 1
        if scope in base["scopes"]:
            yield
            return
        journal_path = state / "owners" / (stem + JOURNALS[scope])
        if journal_path.exists():
            journal_path = journal_path.with_name(journal_path.stem + "-r" + str(revision) + ".json")
        require(not journal_path.exists(), "temporary membership journal already exists")
        grant, restore = requests_for(base, revision, scope)
        journal = {"targetBindingRef": target["targetBindingRef"], "state": "PENDING", "grant": grant, "restore": restore}
        validate_journal(journal, base, target, scope)
        save(journal_path, journal)
        try:
            stack._apply_membership_grant(state, shared, grant, target)
            yield
        finally:
            # Replay the same grant first to reconcile an ambiguous commit, then
            # restore using the pre-recorded revision. Leave PENDING on failure.
            stack._apply_membership_grant(state, shared, grant, target)
            stack._apply_membership_grant(state, shared, restore, target)
            journal["state"] = "RESTORED"
            save(journal_path, journal)
