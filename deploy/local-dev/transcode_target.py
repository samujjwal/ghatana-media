#!/usr/bin/env python3
"""Qualify the pinned local transcode image without granting runtime authority."""
import argparse
import base64
import datetime as dt
import ctypes
import ctypes.util
import fcntl
import hashlib
import io
import json
import math
import pathlib
import re
import secrets
import struct
import stat
import os
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import wave

import stack


def digest(data):
    return "sha256:" + hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode()


def target_schema():
    # Bind the consumed request, trusted context and result schemas.
    source = (stack.MEDIA_ROOT / ".product-experience/pdp-1-domain-data/operations.yaml").read_text()
    marker = "    - id: media.operation.capability.media-deliver-transcode\n"
    if source.count(marker) != 1:
        raise stack.StackError("transcode operation identity is ambiguous")
    block = source.split(marker, 1)[1].split("\n    - id: ", 1)[0]
    if block.count("      requestSchema:\n") != 1 or block.count("      inputSlots:\n") != 1:
        raise stack.StackError("transcode operation schema is incomplete")
    return digest(("      requestSchema:\n" + block.split("      requestSchema:\n", 1)[1]
                   .split("      inputSlots:\n", 1)[0]).encode())


def fixture():
    # Deterministic, generated stereo PCM; no external content or speech.
    data = io.BytesIO()
    with wave.open(data, "wb") as out:
        out.setnchannels(2)
        out.setsampwidth(2)
        out.setframerate(44100)
        out.writeframes(b"".join(struct.pack("<hh", int(12000 * math.sin(2 * math.pi * 440 * i / 44100)),
                                            int(12000 * math.sin(2 * math.pi * 440 * i / 44100)))
                                 for i in range(44100)))
    return data.getvalue()


class SoundInfo(ctypes.Structure):
    _fields_ = [("frames", ctypes.c_int64), ("samplerate", ctypes.c_int), ("channels", ctypes.c_int),
                ("format", ctypes.c_int), ("sections", ctypes.c_int), ("seekable", ctypes.c_int)]


def independently_decode(flac):
    library = ctypes.util.find_library("sndfile")
    if not library:
        raise stack.StackError("independent libsndfile decoder unavailable")
    snd = ctypes.CDLL(library)
    snd.sf_open.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.POINTER(SoundInfo)]
    snd.sf_open.restype = ctypes.c_void_p
    snd.sf_readf_short.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_short), ctypes.c_int64]
    snd.sf_readf_short.restype = ctypes.c_int64
    snd.sf_close.argtypes = [ctypes.c_void_p]
    with tempfile.TemporaryDirectory() as directory:
        path = pathlib.Path(directory) / "output.flac"
        path.write_bytes(flac)
        info = SoundInfo()
        handle = snd.sf_open(str(path).encode(), 0x10, ctypes.byref(info))
        if not handle:
            raise stack.StackError("independent FLAC decode failed")
        try:
            if (info.samplerate != 8000 or info.channels != 1
                    or info.format & 0x0fff0000 != 0x170000):
                raise stack.StackError("decoded format or duration differs from the profile")
            # A pipe has no finalized FLAC frame count in its stream header.
            # Read one extra frame to establish the actual decoded duration.
            samples = (ctypes.c_short * 8001)()
            if snd.sf_readf_short(handle, samples, 8001) != 8000:
                raise stack.StackError("independent FLAC decode was incomplete")
            reference = [math.sin(2 * math.pi * 440 * i / 8000) for i in range(8000)]
            energy = sum(float(s) ** 2 for s in samples[:8000])
            correlation = sum(s * r for s, r in zip(samples, reference)) / math.sqrt(energy * sum(r*r for r in reference)) if energy else 0
            if correlation < 0.98:
                raise stack.StackError("decoded signal fails independent reference comparison")
            return {"frames": 8000, "sampleRateHz": info.samplerate, "channels": info.channels,
                    "referenceCorrelation": round(correlation, 8)}
        finally:
            snd.sf_close(handle)


def qualify(state, shared):
    stack._check_execution_target(state, shared)
    containers = stack._verify_installed_dispatch(state, shared)
    image = stack._run(["docker", "inspect", "--format", "{{.Image}}", containers["media"]]).stdout.decode().strip()
    return qualify_image(image)


def qualify_image(image):
    """Measure an exact local image without requiring a running Media process."""
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
        raise stack.StackError("installed Media image is not pinned")
    base = ["docker", "run", "--rm", "--network", "none", "--read-only", "--entrypoint"]
    hashes = stack._run(base + ["/usr/bin/sha256sum", image, "/usr/bin/ffmpeg", "/usr/bin/ffprobe"], timeout=60).stdout.decode().splitlines()
    pins = {}
    for line in hashes:
        match = re.fullmatch(r"([0-9a-f]{64})\s+(/usr/bin/(?:ffmpeg|ffprobe))", line)
        if not match:
            raise stack.StackError("unrecognized codec digest")
        pins[pathlib.Path(match[2]).name] = "sha256:" + match[1]
    if set(pins) != {"ffmpeg", "ffprobe"}:
        raise stack.StackError("codec digests are incomplete")
    command = ["docker", "run", "--rm", "-i", "--network", "none", "--read-only", "--entrypoint"]
    source = fixture()
    result = stack._run(command + ["/usr/bin/ffmpeg", image, "-nostdin", "-v", "error", "-i", "pipe:0", "-vn",
                        "-map_metadata", "-1", "-ac", "1", "-ar", "8000", "-fflags", "+bitexact", "-flags:a", "+bitexact",
                        "-f", "flac", "pipe:1"], input_bytes=source, timeout=60).stdout
    if not result.startswith(b"fLaC") or len(result) > 1048576:
        raise stack.StackError("transcode output is not a bounded FLAC")
    probe = stack._run(command + ["/usr/bin/ffprobe", image, "-v", "error", "-select_streams", "a:0",
                       "-show_entries", "stream=codec_name,sample_rate,channels:format=format_name", "-of", "json", "-i", "pipe:0"],
                       input_bytes=result, timeout=60).stdout
    data = json.loads(probe)
    if data.get("streams") != [{"codec_name": "flac", "sample_rate": "8000", "channels": 1}] or data.get("format", {}).get("format_name") != "flac":
        raise stack.StackError("ffprobe output differs from the profile")
    measured = independently_decode(result)
    config = {"provider": "local-ffmpeg-transcode-v1", "image": image, **pins, "schema": target_schema(),
              "profile": "media.dev.transcode.flac-8khz-mono:1", "destination": "delivery-destination:media.dev.private-artifact-registration:1",
              "maximumInputBytes": 1048576, "maximumOutputBytes": 1048576, "maximumAttempts": 1,
              "maximumCostUnits": 1, "maximumDurationMs": 20000}
    return {"configuration": config, "configurationDigest": digest(canonical(config)), "sourceDigest": digest(source),
            "outputDigest": digest(result), "outputBytes": len(result), "independentDecode": measured}


DESTINATION_ROLES = ("media:artifact:create", "media:artifact:write", "media:artifact:read",
                     "media:project:dev:create", "media:project:dev:read")
DESTINATION_SCOPES = ("media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                      "media.operation-slice.complete-upload.v1", "media.operation-slice.create-project.v1",
                      "media.operation-slice.list-projects.v1", "media.operation.project-timeline.read.v1")


def request_json(url, data, headers=None):
    request = urllib.request.Request(url, data=urllib.parse.urlencode(data).encode(),
                                     headers=headers or {}, method="POST")
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return json.loads(response.read(65536))
    except (OSError, ValueError, urllib.error.HTTPError) as exc:
        raise stack.StackError("local workload token request failed") from exc


def _transcode_membership(state, shared, target, purpose, binding, scopes):
    """Replay or renew only the exact target-bound workload grant."""
    path = state / ("secrets/transcode-" + purpose + "-membership.json")
    lock_path = path.with_suffix(".lock")
    expected = {"action": "grant", "tenantId": "media-local", "workspaceId": binding["workspaceId"],
                "principalId": binding["principal"], "scopes": list(scopes)}
    flags = os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | getattr(os, "O_CLOEXEC", 0)
    fd = os.open(lock_path, flags, 0o600)
    with os.fdopen(fd, "rb+") as lock:
        metadata = os.fstat(lock.fileno())
        if not stat.S_ISREG(metadata.st_mode) or metadata.st_mode & 0o077:
            raise stack.StackError("destination membership lock is unsafe")
        fcntl.flock(lock, fcntl.LOCK_EX)
        now = dt.datetime.now(dt.timezone.utc)
        if path.exists():
            membership = stack._load_json(path)
            if (set(membership) != set(expected) | {"expectedRevision", "requestId", "expiresAt"}
                    or any(membership.get(k) != v for k, v in expected.items())):
                raise stack.StackError("destination membership binding changed")
            try:
                request_id = uuid.UUID(membership["requestId"])
                expiry = dt.datetime.fromisoformat(membership["expiresAt"].replace("Z", "+00:00"))
                revision = membership["expectedRevision"]
            except (ValueError, AttributeError, TypeError, KeyError) as exc:
                raise stack.StackError("destination membership request is malformed") from exc
            if (request_id.version != 4 or str(request_id) != membership["requestId"]
                    or expiry.tzinfo is None or expiry - now > dt.timedelta(days=1, minutes=1)
                    or not isinstance(revision, str) or not re.fullmatch(r"0|[1-9][0-9]{0,19}", revision)
                    or int(revision) >= 18_446_744_073_709_551_615):
                raise stack.StackError("destination membership request is malformed")
        else:
            membership = {**expected, "expectedRevision": "0", "requestId": str(uuid.uuid4()),
                          "expiresAt": (now + dt.timedelta(days=1)).isoformat()}
            expiry = now + dt.timedelta(days=1)
            stack._write_private(path, json.dumps(membership, sort_keys=True) + "\n", 0o400, exclusive=True)

        readback = stack._apply_membership_grant(state, shared, membership, target)
        if expiry > now:
            return
        # Preserve the exact previous request before writing its successor. The
        # administrator's readback supplies the revision and checks the target.
        revision = readback["membershipRevision"]
        if int(revision) >= 18_446_744_073_709_551_615:
            raise stack.StackError("destination membership revision cannot be renewed")
        history = path.with_name(path.stem + "-revision-" + revision + path.suffix)
        if history.exists():
            if stack._load_json(history) != membership:
                raise stack.StackError("destination membership history changed")
        else:
            stack._write_private(history, json.dumps(membership, sort_keys=True) + "\n", 0o400, exclusive=True)
        renewed = {**expected, "expectedRevision": revision, "requestId": str(uuid.uuid4()),
                   "expiresAt": (now + dt.timedelta(days=1)).isoformat()}
        stack._write_private(path, json.dumps(renewed, sort_keys=True) + "\n", 0o400)
        stack._apply_membership_grant(state, shared, renewed, target)


def destination_identity(state, shared, *, source=False, cancel=False):
    """Provision a distinct, narrowly scoped workload through the existing authorities."""
    target = stack._load_json(state / "target.json")
    if target.get("tenant") != "media-local" or not re.fullmatch(r"sha256:[0-9a-f]{64}", target.get("targetBindingRef", "")):
        raise stack.StackError("a bound media-local target is required")
    purpose = "submitter" if source else "destination"
    if cancel and not source:
        raise stack.StackError("cancellation requires the source identity")
    roles_required = (DESTINATION_ROLES + (("media:job:create", "media:job:read", "media:job:reconcile") if source else ())
                      + (("media:job:cancel",) if cancel else ()))
    scopes_required = DESTINATION_SCOPES + (("media.operation-slice.submit-job.v1",
                                            "media.operation.job.submit.v1") if source else ())
    client_name = "media-dev-transcode-" + purpose + "-" + target["targetBindingRef"][7:19]
    secret_path = state / ("secrets/transcode-" + purpose + "-client-secret")
    binding_path = state / ("secrets/transcode-" + purpose + "-binding.json")
    token = stack._keycloak_admin_token(stack._env_values(state))
    endpoint = f"/admin/realms/{stack.REALM}/clients"
    status, clients = stack._api_json("GET", endpoint + "?clientId=" + client_name, token)
    if status != 200 or not isinstance(clients, list) or len(clients) > 1:
        raise stack.StackError("destination client identity is ambiguous")
    if not secret_path.exists():
        if clients or binding_path.exists():
            raise stack.StackError("destination identity lacks its pinned credential")
        stack._write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = stack._read_private(secret_path, max_bytes=4096).decode().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", secret):
        raise stack.StackError("destination credential is invalid")
    expected = stack._license_ingester_client(secret)
    expected.update(clientId=client_name, name="Media transcode " + purpose,
                    description="Local private transcode " + purpose)
    if not clients:
        status, _ = stack._api_json("POST", endpoint, token, expected)
        if status not in (201, 204):
            raise stack.StackError("destination client provisioning failed")
        status, clients = stack._api_json("GET", endpoint + "?clientId=" + client_name, token)
    if status != 200 or not isinstance(clients, list) or len(clients) != 1:
        raise stack.StackError("destination client could not be read back")
    client = clients[0]
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType", "defaultClientScopes",
                "standardFlowEnabled", "implicitFlowEnabled", "directAccessGrantsEnabled", "serviceAccountsEnabled",
                "authorizationServicesEnabled"):
        if not stack._keycloak_client_field_matches(client, key, expected[key]):
            raise stack.StackError("destination client contract changed")
    cid = client["id"]
    status, mappers = stack._api_json("GET", endpoint + "/" + cid + "/protocol-mappers/models", token)
    wanted = {m["name"]: m for m in expected["protocolMappers"]}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(wanted) or any(
            m.get("name") not in wanted or m.get("protocolMapper") != wanted[m["name"]]["protocolMapper"]
            or m.get("config") != wanted[m["name"]]["config"] for m in mappers):
        raise stack.StackError("destination token mapper contract changed")
    status, account = stack._api_json("GET", endpoint + "/" + cid + "/service-account-user", token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise stack.StackError("destination service account is unavailable")
    subject = account["id"]
    principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":" + subject
    binding = {"targetBindingRef": target["targetBindingRef"], "clientId": client_name, "subject": subject,
               "principal": principal, "workspaceId": stack._workspace_id("media-local", principal)}
    if binding_path.exists() and stack._load_json(binding_path) != binding:
        raise stack.StackError("destination service identity changed")
    if not binding_path.exists():
        stack._write_private(binding_path, json.dumps(binding, sort_keys=True) + "\n", 0o400, exclusive=True)
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise stack.StackError("destination tenant binding changed")
    if attributes.get("tenant_id") is None:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = stack._api_json("PUT", f"/admin/realms/{stack.REALM}/users/{subject}", token, account)
        if status not in (200, 204):
            raise stack.StackError("destination tenant binding failed")
    roles_endpoint = f"/admin/realms/{stack.REALM}/users/{subject}/role-mappings/realm"
    status, roles = stack._api_json("GET", roles_endpoint, token)
    if status != 200 or not isinstance(roles, list):
        raise stack.StackError("destination roles unavailable")
    media_roles = {r.get("name") for r in roles if str(r.get("name", "")).startswith("media:")}
    if not media_roles.issubset(roles_required):
        raise stack.StackError("destination has unexpected Media roles")
    for name in sorted(set(roles_required) - media_roles):
        role = stack._ensure_local_realm_role(token, name, "Media local transcode destination qualification")
        status, _ = stack._api_json("POST", roles_endpoint, token, [role])
        if status not in (200, 204):
            raise stack.StackError("destination role assignment failed")
    _transcode_membership(state, shared, target, purpose, binding, scopes_required)
    fields = {"grant_type": "client_credentials", "client_id": client_name, "client_secret": secret}
    response = request_json(f"{stack.KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token", fields,
                            {"Content-Type": "application/x-www-form-urlencoded"})
    access = response.get("access_token", "")
    claims = stack._decode_jwt_claims(access)
    roles = claims.get("realm_access", {}).get("roles", [])
    if (claims.get("iss") != stack.ISSUER or claims.get("azp") != client_name or claims.get("sub") != subject
            or claims.get("tenant_id") != "media-local" or claims.get("tenantId") != "media-local"
            or claims.get("purpose") != "workspace-membership" or claims.get("typ") != "Bearer"
            or {r for r in roles if r.startswith("media:")} != set(roles_required)
            or claims.get("aud") not in (stack.AUDIENCE, [stack.AUDIENCE])
            or not isinstance(claims.get("exp"), int) or claims["exp"] <= time.time()
            or not isinstance(claims.get("iat"), int) or not 0 < claims["exp"] - claims["iat"] <= 300):
        raise stack.StackError("destination workload token differs from its bounded contract")
    return binding, access


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def media_call(token, path, method="GET", body=None, expected=200, headers=None, raw=False):
    # Only the fixed loopback target is allowed to receive this workload token.
    hdr = {"Authorization": "Bearer " + token, "X-Tenant-Id": "media-local", **(headers or {})}
    if body is not None and not isinstance(body, bytes):
        body = canonical(body)
        hdr["Content-Type"] = "application/json"
    elif isinstance(body, bytes):
        hdr["Content-Type"] = "application/octet-stream"
    request = urllib.request.Request(f"{stack.MEDIA_ORIGIN}" + path, data=body, headers=hdr, method=method)
    try:
        with urllib.request.build_opener(NoRedirect).open(request, timeout=60) as response:
            if response.status not in ((expected,) if isinstance(expected, int) else expected):
                raise stack.StackError("unexpected destination response status")
            data = response.read(1048577)
    except urllib.error.HTTPError as exc:
        if exc.code not in ((expected,) if isinstance(expected, int) else expected):
            raise stack.StackError(f"destination {method} {path.split('?')[0]} returned HTTP {exc.code}") from None
        data = exc.read(1048577)
    except OSError as exc:
        raise stack.StackError("destination request failed") from exc
    if len(data) > 1048576:
        raise stack.StackError("destination response exceeds the bound")
    return data if raw else (json.loads(data) if data else None)


def verify_destination(state, shared, report, *, existing_filename=None, renewal_of=None):
    """Register actual codec output and verify exact private version bytes through Media."""
    binding, token = destination_identity(state, shared)
    media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    context = media_call(token, "/dev/v1/context")
    if context.get("principalId") != binding["principal"]:
        raise stack.StackError("destination authenticated principal differs")
    key = "transcode-qualification-" + report["configurationDigest"][7:39]
    if existing_filename is not None:
        key += "-requalification"
    if renewal_of is not None:
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", renewal_of):
            raise stack.StackError("invalid destination renewal binding")
        key += "-renew-" + renewal_of[7:23]
    project = media_call(token, "/dev/v1/projects", "POST", {
        "selectedAuthorizedWorkspaceId": binding["workspaceId"], "title": "Transcode qualification",
        "requestId": key}, (200, 201))["project"]
    image = report["configuration"]["image"]
    output = stack._run(["docker", "run", "--rm", "-i", "--network", "none", "--read-only",
                         "--entrypoint", "/usr/bin/ffmpeg", image, "-nostdin", "-v", "error", "-i", "pipe:0",
                         "-vn", "-map_metadata", "-1", "-ac", "1", "-ar", "8000", "-fflags", "+bitexact",
                         "-flags:a", "+bitexact", "-f", "flac", "pipe:1"], input_bytes=fixture(), timeout=60).stdout
    if digest(output) != report["outputDigest"] or len(output) != report["outputBytes"]:
        raise stack.StackError("qualification output changed")
    sha = digest(output)[7:]
    upload = media_call(token, "/api/v1/artifacts/uploads", "POST", {
        "tenantId": "media-local", "principalId": binding["principal"], "fileName": existing_filename or key + ".flac",
        "contentType": "audio/flac", "expectedSizeBytes": len(output), "expectedSha256": sha,
        "classification": "INTERNAL", "retention": "PT1H" if existing_filename else "P1D", "metadata": {}}, 201, {"Idempotency-Key": key})
    upload_id = str(uuid.UUID(upload["uploadId"]))
    base = "/api/v1/artifacts/uploads/" + upload_id
    if upload["bytesReceived"] == 0:
        media_call(token, base + "/chunks/0", "PUT", output, 200, {"X-Chunk-SHA256": sha})
    elif upload["bytesReceived"] != len(output) or upload["nextChunkIndex"] != 1:
        raise stack.StackError("destination upload checkpoint differs")
    artifact = media_call(token, base + "/complete", "POST", expected=201)
    if artifact.get("sha256") != sha or artifact.get("sizeBytes") != len(output) or artifact.get("classification") != "INTERNAL":
        raise stack.StackError("registered destination metadata differs")
    artifact_id = str(uuid.UUID(artifact["artifactId"]))
    meta = media_call(token, "/dev/v1/projects/" + urllib.parse.quote(project["projectId"], safe="")
                      + "/source-artifacts/" + artifact_id + "/metadata")
    version = meta["artifactVersionId"]
    if not re.fullmatch(r"av1_[0-9a-f]{32}", version) or meta.get("sha256") != sha:
        raise stack.StackError("destination version identity differs")
    query = urllib.parse.urlencode({"versionId": version, "version": "sha256:" + sha})
    readback = media_call(token, "/dev/v1/artifacts/" + artifact_id + "/content?" + query,
                          expected=200, raw=True)
    if readback != output:
        raise stack.StackError("private destination byte readback differs")
    # An unauthenticated request must not disclose the registered bytes.
    try:
        urllib.request.build_opener(NoRedirect).open(
            f"{stack.MEDIA_ORIGIN}/dev/v1/artifacts/" + artifact_id + "/content?" + query, timeout=15)
    except urllib.error.HTTPError as exc:
        if exc.code not in (401, 403):
            raise stack.StackError("destination privacy check returned an unexpected status") from None
    else:
        raise stack.StackError("destination allowed unauthenticated readback")
    return {"destination": "delivery-destination:media.dev.private-artifact-registration:1",
            "principal": binding["principal"], "artifactId": artifact_id, "artifactVersionId": version,
            "sha256": sha, "sizeBytes": len(output), "classification": "INTERNAL", "privateReadback": True,
            "unauthenticatedReadDenied": True, "configurationDigest": report["configurationDigest"]}


def reread_destination(state, shared, report, destination):
    binding, token = destination_identity(state, shared)
    media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    if (destination.get("principal") != binding["principal"]
            or destination.get("configurationDigest") != report["configurationDigest"]
            or "sha256:" + str(destination.get("sha256", "")) != report["outputDigest"]
            or destination.get("destination") != report["configuration"]["destination"]
            or destination.get("privateReadback") is not True
            or destination.get("unauthenticatedReadDenied") is not True):
        raise stack.StackError("cached destination proof does not bind the qualification")
    artifact = str(uuid.UUID(destination["artifactId"]))
    version = destination["artifactVersionId"]
    if not re.fullmatch(r"av1_[0-9a-f]{32}", version):
        raise stack.StackError("cached destination version is invalid")
    query = urllib.parse.urlencode({"versionId": version, "version": "sha256:" + destination["sha256"]})
    data = media_call(token, "/dev/v1/artifacts/" + artifact + "/content?" + query, raw=True)
    if len(data) != destination["sizeBytes"] or digest(data) != "sha256:" + destination["sha256"]:
        raise stack.StackError("cached destination no longer reads back exactly")


def prepare_source(state, shared, report, *, requalify=False, cancel=False):
    """Register the exact CC0 J17 kick under a dedicated submitter identity."""
    binding, token = destination_identity(state, shared, source=True, cancel=cancel)
    media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    if media_call(token, "/dev/v1/context").get("principalId") != binding["principal"]:
        raise stack.StackError("transcode submitter identity differs")
    source_path = stack.MEDIA_ROOT / "examples/media-reference-pack/j17-licensed-kenney-v1/kick.wav"
    source = source_path.read_bytes()
    sha = hashlib.sha256(source).hexdigest()
    catalog = json.loads((stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json").read_text())
    entries = [entry for entry in catalog["entries"] if entry.get("id") == "kenney-impact-sounds-j17-kick"
               and entry.get("preparedArtifactSha256") == sha
               and "media.deliver.transcode" in entry.get("allowedProcessingPurposes", [])
               and entry.get("licenseId") == "CC0-1.0"]
    if len(entries) != 1 or len(source) > 1048576:
        raise stack.StackError("transcode source does not match the exact licensed catalog entry")
    key = "transcode-j17-kick-" + sha[:24]
    project = media_call(token, "/dev/v1/projects", "POST", {
        "selectedAuthorizedWorkspaceId": binding["workspaceId"], "title": "Transcode licensed source",
        "requestId": key}, (200, 201))["project"]
    upload = media_call(token, "/api/v1/artifacts/uploads", "POST", {
        "tenantId": "media-local", "principalId": binding["principal"], "fileName": "kick.wav",
        "contentType": "audio/wav", "expectedSizeBytes": len(source), "expectedSha256": sha,
        "classification": "INTERNAL", "retention": "PT1H" if requalify else "P30D", "metadata": {}}, 201,
        {"Idempotency-Key": key + "-requalification" if requalify else key})
    upload_id = str(uuid.UUID(upload["uploadId"]))
    base = "/api/v1/artifacts/uploads/" + upload_id
    if upload["bytesReceived"] == 0:
        media_call(token, base + "/chunks/0", "PUT", source, 200, {"X-Chunk-SHA256": sha})
    elif upload["bytesReceived"] != len(source) or upload["nextChunkIndex"] != 1:
        raise stack.StackError("transcode source upload checkpoint differs")
    artifact = media_call(token, base + "/complete", "POST", expected=201)
    artifact_id = str(uuid.UUID(artifact["artifactId"]))
    meta = media_call(token, "/dev/v1/projects/" + urllib.parse.quote(project["projectId"], safe="")
                      + "/source-artifacts/" + artifact_id + "/metadata")
    version = meta["artifactVersionId"]
    if not re.fullmatch(r"av1_[0-9a-f]{32}", version) or meta.get("sha256") != sha:
        raise stack.StackError("transcode source version differs")
    query = urllib.parse.urlencode({"versionId": version, "version": "sha256:" + sha})
    if media_call(token, "/dev/v1/artifacts/" + artifact_id + "/content?" + query, raw=True) != source:
        raise stack.StackError("transcode source byte readback differs")
    rights = media_call(token, "/dev/v1/rights/artifacts/" + artifact_id + "/versions/" + version + "/attestations")
    if (rights.get("processingAdmissionByPurpose", {}).get("media.deliver.transcode", {}).get("verdict") != "ADMITTED"
            or not any(a.get("origin") == "VERIFIED_LICENSE" and a.get("contentSha256") == sha
                       and a.get("artifactId") == artifact_id and a.get("artifactVersionId") == version
                       and a.get("licenseProvenance", {}).get("catalogEntryId") == entries[0]["id"]
                       for a in rights.get("attestations", []))):
        raise stack.StackError("exact licensed transcode rights were not read back")
    facts = {"targetBindingRef": stack._load_json(state / "target.json")["targetBindingRef"],
             "tenantId": "media-local", "principalId": binding["principal"], "workspaceId": binding["workspaceId"],
             "artifactId": artifact_id, "artifactVersionId": version, "sha256": sha, "sizeBytes": len(source),
             "contentType": "audio/wav", "licenseCatalogEntryId": entries[0]["id"],
             "configurationDigest": report["configurationDigest"], "schemaDigest": report["configuration"]["schema"],
             "profileId": "media.dev.transcode.flac-8khz-mono", "profileVersion": "1",
             "destinationRef": "delivery-destination:media.dev.private-artifact-registration:1",
             "purpose": "media.deliver.transcode"}
    path = state / "transcode-source.json"
    if path.exists():
        if stack._load_json(path) != facts:
            raise stack.StackError("transcode source binding changed")
    else:
        stack._write_private(path, json.dumps(facts, sort_keys=True, indent=2) + "\n", exclusive=True)
    return facts


def transcode_request(facts, request_id):
    def encode(value):
        return base64.urlsafe_b64encode(value.encode()).decode().rstrip("=")

    ref = "media-artifact-version:v1:" + encode(facts["artifactId"]) + ":" + encode(facts["artifactVersionId"])
    return {"operationRef": "media.operation.job.submit.v1", "operationVersion": 1,
            "capabilityRef": "media.deliver.transcode",
            "targetOperationRef": "media.operation.capability.media-deliver-transcode",
            "targetOperationVersion": 1, "requestId": request_id,
            "typedInputs": [
                {"artifactType": "accepted-media-artifact-or-composition",
                 "payload": {"kind": "accepted-media-artifact", "artifactId": facts["artifactId"],
                             "versionId": facts["artifactVersionId"], "sourceRef": ref}},
                {"artifactType": "requested-delivery-profile-and-destination",
                 "payload": {"profileId": facts["profileId"], "profileVersion": facts["profileVersion"]}}],
            "parameters": {"destinationRef": facts["destinationRef"],
                           "deliveryProfileRef": "delivery-profile:" + facts["profileId"] + ":" + facts["profileVersion"],
                           "expectedSourceVersionRefs": [ref]},
            "profile": {"profileRef": "local-ffmpeg-transcode", "profileVersion": "local-ffmpeg-transcode-v1",
                        "profileVersionRef": facts["profileId"] + ":" + facts["profileVersion"],
                        "configurationDigest": facts["configurationDigest"]},
            "fallbackPolicy": {"mode": "DENY", "alternatives": []},
            "deadline": {"maximumDurationMs": 20000},
            "resourceBudget": {"maximumInputBytes": 1048576, "maximumOutputBytes": 1048576,
                               "maximumAttempts": 1, "maximumCostUnits": 1},
            "purpose": "media.deliver.transcode", "purposeRef": "media.deliver.transcode@v1"}


def verify_registered_output(token, job):
    """Read the exact registered FLAC bytes and decode them independently of the provider."""
    result = job.get("result", {})
    transcode = result.get("transcodeResult", {})
    refs = result.get("outputVersionRefs", [])
    if (transcode.get("operationRef") != "media.deliver.transcode" or transcode.get("artifactType") != "DELIVERY_PACKAGE"
            or len(refs) != 1 or transcode.get("result", {}).get("artifactVersionRef") != refs[0]):
        raise stack.StackError("transcode result does not bind one registered output")
    match = re.fullmatch(r"media-artifact-version:v1:([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)", refs[0])
    if not match:
        raise stack.StackError("transcode output reference is invalid")
    def decode(part):
        return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)).decode("utf-8")
    artifact, version = decode(match[1]), decode(match[2])
    if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", artifact)
            or not re.fullmatch(r"av1_[0-9a-f]{32}", version)):
        raise stack.StackError("transcode output identity is invalid")
    meta = media_call(token, "/api/v1/artifacts/" + urllib.parse.quote(artifact, safe=""))
    sha = meta.get("sha256", "")
    if (meta.get("artifactId") != artifact or meta.get("tenantId") != job.get("tenantId")
            or meta.get("principalId") != job.get("principalId") or meta.get("contentType") != "audio/flac"
            or not re.fullmatch(r"[0-9a-f]{64}", sha) or not 0 < meta.get("sizeBytes", 0) <= 1048576):
        raise stack.StackError("transcode output metadata differs from the selected profile")
    query = urllib.parse.urlencode({"versionId": version, "version": "sha256:" + sha})
    data = media_call(token, "/dev/v1/artifacts/" + urllib.parse.quote(artifact, safe="") + "/content?" + query, raw=True)
    if len(data) != meta["sizeBytes"] or hashlib.sha256(data).hexdigest() != sha or not data.startswith(b"fLaC"):
        raise stack.StackError("registered transcode bytes differ from the exact output")
    library = ctypes.util.find_library("sndfile")
    if not library:
        raise stack.StackError("independent libsndfile decoder unavailable")
    snd = ctypes.CDLL(library)
    snd.sf_open.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.POINTER(SoundInfo)]
    snd.sf_open.restype = ctypes.c_void_p
    snd.sf_readf_short.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_short), ctypes.c_int64]
    snd.sf_readf_short.restype = ctypes.c_int64
    snd.sf_close.argtypes = [ctypes.c_void_p]
    with tempfile.TemporaryDirectory() as directory:
        path = pathlib.Path(directory) / "output.flac"
        path.write_bytes(data)
        info = SoundInfo()
        handle = snd.sf_open(str(path).encode(), 0x10, ctypes.byref(info))
        if not handle:
            raise stack.StackError("independent registered FLAC decode failed")
        try:
            if info.samplerate != 8000 or info.channels != 1 or info.format & 0x0fff0000 != 0x170000:
                raise stack.StackError("registered FLAC format differs from the profile")
            samples = (ctypes.c_short * 8192)()
            frames = 0
            while frames <= 8000 * 60:
                n = snd.sf_readf_short(handle, samples, 8192)
                if n <= 0:
                    break
                frames += n
            # Streaming FLAC may use libsndfile's INT64_MAX for an unknown header length.
            if not 0 < frames <= 8000 * 60 or 0 < info.frames < (1 << 63) - 1 and frames != info.frames:
                raise stack.StackError("registered FLAC duration or decode is invalid")
        finally:
            snd.sf_close(handle)
    return {"artifactId": artifact, "versionId": version, "sha256": sha, "sizeBytes": len(data),
            "decodedFrames": frames, "sampleRateHz": 8000, "channels": 1}


def accepted_without_dispatch(state, shared, facts, request_id, token):
    """Read the exact durable acceptance before replaying an ambiguous pre-dispatch request."""
    if not re.fullmatch(r"transcode-j20-[0-9a-f]{32}-v2", request_id):
        raise stack.StackError("invalid transcode request identity")
    target = stack._load_json(state / "target.json")
    query = f"""SELECT json_build_object('jobId',j.job_id,'status',j.status,'workspace',j.workspace_id,
      'attempts',(SELECT count(*) FROM media_processing_job_attempts a
        WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),
      'delegations',(SELECT count(*) FROM media_job_workload_delegation_refs d
        WHERE d.tenant_id=j.tenant_id AND d.job_id=j.job_id))
      FROM media_processing_jobs j WHERE j.tenant_id='media-local' AND j.request_id='{request_id}';"""
    try:
        record = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (ValueError, TypeError) as exc:
        raise stack.StackError("no unique durable transcode acceptance exists") from exc
    job_id = record.get("jobId", "")
    if (record.get("status") != "ACCEPTED" or record.get("workspace") != facts["workspaceId"]
            or record.get("attempts") != 0 or record.get("delegations") != 0
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", job_id)):
        raise stack.StackError("transcode is not proven un-dispatched")
    job = media_call(token, "/api/v1/jobs/" + job_id, headers={"X-Request-ID": request_id})
    if (job.get("jobId") != job_id or job.get("requestId") != request_id or job.get("status") != "ACCEPTED"
            or job.get("tenantId") != facts["tenantId"] or job.get("principalId") != facts["principalId"]
            or job.get("artifactId") != facts["artifactId"] or job.get("jobType") != "TRANSCODE"
            or not job.get("requestFingerprint")):
        raise stack.StackError("accepted transcode does not match the authenticated source")
    return job


def submit_j20(state, shared, retry_rejected=False, resume_accepted=False):
    facts = stack._load_json(state / "transcode-source.json")
    target = stack._load_json(state / "target.json")
    if facts["targetBindingRef"] != target["targetBindingRef"]:
        raise stack.StackError("transcode source belongs to a different target")
    binding, token = destination_identity(state, shared, source=True)
    if binding["principal"] != facts["principalId"] or binding["workspaceId"] != facts["workspaceId"]:
        raise stack.StackError("transcode submitter binding changed")
    media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    request_id = "transcode-j20-" + digest(canonical(facts))[7:39] + "-v2"
    request = transcode_request(facts, request_id)
    receipt_path = state / "transcode-j20-v2-receipt.json"
    accepted = None
    if receipt_path.exists():
        receipt = stack._load_json(receipt_path)
        if receipt.get("requestId") != request_id or receipt.get("requestDigest") != digest(canonical(request)):
            raise stack.StackError("transcode submission identity changed")
        if not receipt.get("jobId") and not (retry_rejected and receipt.get("outcome") in ("REJECTED", "HTTP_422")):
            if not resume_accepted or receipt.get("outcome") != "UNKNOWN_OUTCOME":
                raise stack.StackError("transcode submission outcome unknown; reconcile the original request before retrying")
            accepted = accepted_without_dispatch(state, shared, facts, request_id, token)
    if not receipt_path.exists() or (not receipt.get("jobId") and (retry_rejected or accepted is not None)):
        receipt = {"requestId": request_id, "requestDigest": digest(canonical(request)), "outcome": "UNKNOWN_OUTCOME"}
        stack._write_private(receipt_path, json.dumps(receipt, sort_keys=True) + "\n", exclusive=not receipt_path.exists())
        response = media_call(token, "/api/v2/jobs", "POST", request, (202, 422, 503))
        if response.get("requestId") != request_id:
            raise stack.StackError("transcode response does not bind request")
        if response.get("outcome") != "REQUEST_ACKNOWLEDGED":
            # A definitive rejection has no effect; keep its exact code for diagnosis.
            receipt["outcome"] = response.get("outcome")
            receipt["code"] = response.get("error", {}).get("code")
            stack._write_private(receipt_path, json.dumps(receipt, sort_keys=True) + "\n")
            raise stack.StackError("transcode submission " + str(receipt["outcome"]) + ": " + str(receipt["code"]))
        admission = response["durableAdmissionReceipt"]
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", admission["jobId"]):
            raise stack.StackError("transcode admission job ID is invalid")
        if accepted is not None and (admission["jobId"] != accepted["jobId"]
                or admission["requestFingerprint"] != accepted["requestFingerprint"]):
            raise stack.StackError("replayed transcode differs from its original durable acceptance")
        receipt.update(jobId=admission["jobId"], requestFingerprint=admission["requestFingerprint"])
        stack._write_private(receipt_path, json.dumps(receipt, sort_keys=True) + "\n")
    return facts, token, request_id, receipt


def run_j20(state, shared, retry_rejected=False):
    facts, token, request_id, receipt = submit_j20(state, shared, retry_rejected)
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        job = media_call(token, "/api/v1/jobs/" + receipt["jobId"], headers={"X-Request-ID": request_id})
        if (job.get("jobId") != receipt["jobId"] or job.get("requestId") != request_id
                or job.get("tenantId") != facts["tenantId"] or job.get("principalId") != facts["principalId"]
                or job.get("artifactId") != facts["artifactId"] or job.get("jobType") != "TRANSCODE"
                or job.get("requestFingerprint") != receipt.get("requestFingerprint")):
            raise stack.StackError("transcode job readback differs")
        if job.get("status") == "COMPLETED":
            result = job.get("result", {})
            if result.get("transcodeResult", {}).get("artifactType") != "DELIVERY_PACKAGE" or not result.get("outputVersionRefs"):
                raise stack.StackError("transcode completed without a registered delivery package")
            verify_registered_output(token, job)
            stack._write_private(state / "transcode-j20-result.json", json.dumps(job, sort_keys=True, indent=2) + "\n")
            return receipt["jobId"]
        if job.get("status") in ("FAILED", "CANCELLED"):
            raise stack.StackError("transcode job ended " + job["status"] + ": " + str(job.get("failureCode")))
        time.sleep(0.5)
    raise stack.StackError("transcode job not final; resume readback of the same job")


def hold_j20(state, shared, retry_rejected=False, resume_accepted=False):
    """Hold the real provider after its durable commit; prepare exact-job recovery authority."""
    facts = stack._load_json(state / "transcode-source.json")
    gate = state / "transcode-spool/fault-gates"
    gate.mkdir(mode=0o700, exist_ok=True)
    if gate.is_symlink() or gate.stat().st_uid != os.getuid() or gate.stat().st_mode & 0o077:
        raise stack.StackError("transcode fault gate must be private")
    tag = "after-commit-" + facts["sha256"][:16]
    hold, reached = gate / ("hold-" + tag), gate / ("reached-" + tag)
    if not hold.exists():
        if reached.exists() or (state / "transcode-j20-recovery-command.json").exists():
            raise stack.StackError("recovery has already been attempted; read the original command")
        stack._write_private(hold, "hold\n", exclusive=True)
    facts, token, request_id, receipt = submit_j20(state, shared, retry_rejected, resume_accepted)
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        job = media_call(token, "/api/v1/jobs/" + receipt["jobId"], headers={"X-Request-ID": request_id})
        if (job.get("jobId") != receipt["jobId"] or job.get("requestId") != request_id
                or job.get("principalId") != facts["principalId"] or job.get("tenantId") != facts["tenantId"]
                or job.get("artifactId") != facts["artifactId"] or job.get("jobType") != "TRANSCODE"
                or job.get("requestFingerprint") != receipt["requestFingerprint"]):
            raise stack.StackError("held transcode job identity differs")
        if reached.exists() and job.get("status") == "RUNNING":
            import transcode_reconciliation_policy
            transcode_reconciliation_policy.provision(state, facts, job)
            stack._write_private(state / "transcode-j20-held.json", json.dumps(job, sort_keys=True) + "\n")
            return receipt["jobId"]
        if job.get("status") in ("COMPLETED", "FAILED", "CANCELLED", "OUTCOME_UNKNOWN"):
            raise stack.StackError("transcode did not reach the durable commit gate")
        time.sleep(0.5)
    raise stack.StackError("transcode has not reached the durable commit gate; inspect the original job")


def recover_j20(state, shared):
    """After the managed restart, finalize the original committed effect with current authority."""
    facts, token, request_id, receipt = submit_j20(state, shared)
    held = stack._load_json(state / "transcode-j20-held.json")
    if held.get("jobId") != receipt["jobId"] or held.get("requestFingerprint") != receipt["requestFingerprint"]:
        raise stack.StackError("held transcode binding differs")
    job = media_call(token, "/api/v1/jobs/" + receipt["jobId"], headers={"X-Request-ID": request_id})
    if (job.get("jobId") != receipt["jobId"] or job.get("requestId") != request_id
            or job.get("tenantId") != facts["tenantId"] or job.get("principalId") != facts["principalId"]
            or job.get("requestFingerprint") != receipt["requestFingerprint"] or job.get("status") != "OUTCOME_UNKNOWN"):
        raise stack.StackError("the restarted transcode must have the exact UNKNOWN outcome")
    version = job.get("version")
    if type(version) is not int or version < 1:
        raise stack.StackError("the restarted transcode has no durable version")
    command = {"requestId": "transcode-reconcile-" + digest(canonical(held))[7:39], "expectedJobVersion": version}
    path = state / "transcode-j20-recovery-command.json"
    if path.exists():
        if stack._load_json(path) != command:
            raise stack.StackError("reconciliation command differs; inspect the original command")
    else:
        stack._write_private(path, json.dumps(command, sort_keys=True) + "\n", exclusive=True)
    response = media_call(token, "/dev/v1/jobs/" + receipt["jobId"] + "/reconcile-outcome", "POST", command)
    if (response.get("outcome") != "SUCCEEDED" or response.get("jobId") != receipt["jobId"]
            or response.get("requestId") != command["requestId"] or not response.get("reconciliationReceiptRef")):
        raise stack.StackError("transcode reconciliation did not establish the original output")
    stack._write_private(state / "transcode-j20-recovery-result.json", json.dumps(response, sort_keys=True) + "\n")
    tag = "after-commit-" + facts["sha256"][:16]
    (state / "transcode-spool/fault-gates" / ("hold-" + tag)).unlink(missing_ok=True)
    return run_j20(state, shared)


def verify_j24_package(package, client):
    """Verify installed built outputs against the current local client and type builds."""
    for name, source in (("client", client), ("types", client.parent / "audio-video-types")):
        installed = package / "consumer/node_modules/@audio-video" / name
        if installed.is_symlink() or not installed.is_dir():
            raise stack.StackError("J24 installed package contents are unavailable")
        for directory in ("dist", "dist-cjs"):
            def files(root):
                base = root / directory
                if base.is_symlink() or not base.is_dir():
                    raise stack.StackError("J24 package build output is unavailable")
                entries = list(base.rglob("*"))
                if any(p.is_symlink() for p in entries):
                    raise stack.StackError("J24 package build output contains a symbolic link")
                return {str(p.relative_to(base)): digest(p.read_bytes()) for p in entries if p.is_file()}
            expected = files(source)
            if not expected or files(installed) != expected:
                raise stack.StackError("J24 installed package differs from the current build")


def prepare_j24_package(state):
    client = stack.MEDIA_ROOT / "libs/audio-video-client"
    package_pin = digest(canonical({str(p.relative_to(client)): digest(p.read_bytes())
        for directory in (client / "dist", client / "dist-cjs") for p in sorted(directory.rglob("*")) if p.is_file()}))
    marker = state / "transcode-j24-package.json"
    directory = "transcode-j24-package-" + package_pin[7:]
    if marker.exists():
        saved = stack._load_json(marker)
        if saved.get("packageDigest") != package_pin or saved.get("packageDirectory", "transcode-j24-package") not in (
                directory, "transcode-j24-package"):
            raise stack.StackError("J24 installed package differs from the current build")
        directory = saved.get("packageDirectory", "transcode-j24-package")
    package = state / directory
    if not marker.exists():
        if package.exists():
            raise stack.StackError("unbound J24 package installation exists")
        stack._run(["node", str(client / "scripts/test-isolated-package-consumer.mjs"), "--install-only", str(package)], timeout=180)
        verify_j24_package(package, client)
        stack._write_private(marker, json.dumps({"packageDigest": package_pin, "packageDirectory": directory}) + "\n", exclusive=True)
    else:
        verify_j24_package(package, client)
    return package, package_pin


def run_j24(state, shared):
    """Run the installed DEV CLI with an explicit, pinned selection of the J20 profile."""
    facts = stack._load_json(state / "transcode-source.json")
    result = stack._load_json(state / "transcode-j20-result.json")
    receipt = stack._load_json(state / "transcode-j20-v2-receipt.json")
    report = stack._load_json(state / "transcode-qualification.json")
    destination = stack._load_json(state / "transcode-destination.json")
    request_id = "transcode-j20-" + digest(canonical(facts))[7:39] + "-v2"
    if (result.get("status") != "COMPLETED" or result.get("jobType") != "TRANSCODE"
            or result.get("artifactId") != facts["artifactId"] or result.get("tenantId") != facts["tenantId"]
            or result.get("principalId") != facts["principalId"] or result.get("requestId") != request_id
            or receipt.get("requestId") != request_id
            or receipt.get("requestDigest") != digest(canonical(transcode_request(facts, request_id)))
            or not receipt.get("jobId") or result.get("jobId") != receipt["jobId"]
            or not receipt.get("requestFingerprint") or result.get("requestFingerprint") != receipt["requestFingerprint"]
            or facts.get("configurationDigest") != report.get("configurationDigest")
            or facts.get("configurationDigest") != destination.get("configurationDigest")
            or facts.get("targetBindingRef") != report.get("targetBindingRef")):
        raise stack.StackError("J20 must complete against the same source before the J24 batch")
    binding, token = destination_identity(state, shared, source=True)
    if (binding["principal"] != facts["principalId"] or binding["workspaceId"] != facts["workspaceId"]
            or facts["targetBindingRef"] != stack._load_json(state / "target.json")["targetBindingRef"]):
        raise stack.StackError("J24 source identity differs from the admitted J20 source")
    media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    current = media_call(token, "/api/v1/jobs/" + receipt["jobId"], headers={"X-Request-ID": request_id})
    for field in ("jobId", "requestId", "requestFingerprint", "tenantId", "principalId", "artifactId", "jobType", "status"):
        if current.get(field) != result.get(field):
            raise stack.StackError("J20 durable readback differs from the original completed request")
    if current.get("result", {}).get("outputVersionRefs") != result.get("result", {}).get("outputVersionRefs"):
        raise stack.StackError("J20 durable output differs from the original completed request")
    selection = {"schemaVersion": "media.dev.transcode-binding.v1", "tenantId": facts["tenantId"],
                 "principalId": facts["principalId"], "artifactId": facts["artifactId"],
                 "artifactVersionId": facts["artifactVersionId"], "profileId": facts["profileId"],
                 "profileVersion": facts["profileVersion"], "destinationRef": facts["destinationRef"],
                 "configurationDigest": facts["configurationDigest"], "maximumDurationMs": 20000,
                 "resourceBudget": {"maximumInputBytes": 1048576, "maximumOutputBytes": 1048576,
                                    "maximumAttempts": 1, "maximumCostUnits": 1}}
    selection_bytes = canonical(selection)
    pin = digest(selection_bytes)
    selection_path = state / "transcode-j24-binding.json"
    plan_path = state / "transcode-j24-plan.json"
    report_path = state / "transcode-j24-report.json"
    attempt_path = state / "transcode-j24-attempt.json"
    plan = {"schemaVersion": "media.dev.batch.v1", "items": [
        {"id": "transcode-" + str(i), "command": "job submit", "options": {
            "artifact": facts["artifactId"], "request-id": "transcode-j24-" + pin[7:] + "-" + str(i),
            "job-type": "TRANSCODE", "await-finality-ms": 90000}} for i in (1, 2)]}
    plan_bytes = canonical(plan)
    plan_pin = digest(plan_bytes)
    for path, content in ((selection_path, selection_bytes), (plan_path, plan_bytes)):
        if path.exists():
            if stack._read_private(path) != content:
                raise stack.StackError("J24 existing input differs; reconcile the original batch")
        else:
            stack._write_private(path, content, exclusive=True)
    if report_path.exists():
        report = stack._load_json(report_path)
        if report.get("planFingerprint") != plan_pin or report.get("summary", {}).get("success") is not True:
            raise stack.StackError("J24 batch has an unresolved result; inspect the original report")
        return [item["jobId"] for item in report["items"]]
    if attempt_path.exists():
        raise stack.StackError("J24 dispatch was attempted; reconcile the original batch before retrying")
    package, package_pin = prepare_j24_package(state)
    binary = package / "consumer/node_modules/.bin/ghatanamedia-api-dev"
    if not binary.is_file():
        raise stack.StackError("J24 installed CLI is unavailable")
    env = {**os.environ, "GHATANA_MEDIA_BEARER_TOKEN": token, "MEDIA_OIDC_ISSUER": stack.ISSUER,
           "MEDIA_OIDC_AUDIENCE": stack.AUDIENCE, "GHATANA_MEDIA_DEV_TRANSCODE_BINDING": str(selection_path),
           "GHATANA_MEDIA_DEV_TRANSCODE_BINDING_SHA256": pin}
    stack._write_private(attempt_path, json.dumps({"planFingerprint": plan_pin, "bindingDigest": pin,
        "packageDigest": package_pin}, sort_keys=True) + "\n", exclusive=True)
    completed = stack._run([str(binary), "batch", "run", "--endpoint", f"{stack.MEDIA_ORIGIN}",
        "--tenant", facts["tenantId"], "--principal", facts["principalId"], "--file", str(plan_path),
        "--confirm-sha256", plan_pin], env=env, timeout=240, check=False)
    try:
        report = json.loads(completed.stdout)
    except (ValueError, TypeError) as exc:
        raise stack.StackError("J24 CLI did not return a structured result; reconcile the original request IDs") from exc
    stack._write_private(report_path, json.dumps(report, sort_keys=True, indent=2) + "\n", exclusive=True)
    if (completed.returncode != 0 or report.get("planFingerprint") != plan_pin
            or report.get("summary", {}).get("success") is not True or len(report.get("items", [])) != 2
            or any(item.get("status") != "SUCCESS" or item.get("finality") != "COMPLETED"
                   or item.get("requestId") != plan["items"][i]["options"]["request-id"]
                   or item.get("result", {}).get("job", {}).get("result", {}).get("transcodeResult", {}).get("artifactType")
                      != "DELIVERY_PACKAGE" for i, item in enumerate(report.get("items", [])))):
        raise stack.StackError("J24 batch did not complete every exact transcode; inspect the saved report")
    for item in report["items"]:
        verify_registered_output(token, item["result"]["job"])
    return [item["jobId"] for item in report["items"]]


def database_name(state):
    env = stack._env_values(state)
    match = re.fullmatch(r"jdbc:postgresql://db(?::5432)?/([a-z0-9_]+)(?:\?.*)?", env.get("MEDIA_DB_URL", ""))
    if not match:
        raise stack.StackError("bound Media database URL is invalid")
    return match[1]


def sql_text(value):
    return "'" + str(value).replace("'", "''") + "'"


def decision_connection(state, shared, db, role, password, sql):
    env = stack._compose_process_environment()
    env["PGPASSWORD"] = password
    args = stack._compose_args(state, shared) + ["exec", "-T", "-e", "PGPASSWORD", "-e", "PGSSLMODE=verify-full",
        "-e", "PGSSLROOTCERT=/var/lib/postgresql/tls/ca.crt", "db", "psql", "-X", "-qAt",
        "-v", "ON_ERROR_STOP=1", "-h", "db", "-U", role, "-d", db]
    return stack._run(args, cwd=stack.MEDIA_ROOT, env=env, input_bytes=sql.encode(), timeout=40).stdout.decode().strip()


def provision_decisions(state, shared, report, destination):
    """Use three separately authenticated TLS logins and the existing protected writer."""
    if (destination.get("configurationDigest") != report["configurationDigest"]
            or not destination.get("privateReadback") or not destination.get("unauthenticatedReadDenied")
            or "sha256:" + str(destination.get("sha256", "")) != report["outputDigest"]):
        raise stack.StackError("destination qualification does not bind the codec result")
    target = stack._load_json(state / "target.json")
    db = database_name(state)
    if target.get("tenant") != "media-local" or not re.fullmatch(r"sha256:[0-9a-f]{64}", target.get("targetBindingRef", "")):
        raise stack.StackError("bound development target is required")
    suffix = target["targetBindingRef"][7:19]
    purposes = ("qualification", "destination", "profile")
    roles = {purpose: "media_pxd291_" + purpose[:1] + "_" + suffix for purpose in purposes}
    credential_path = state / "secrets/transcode-decision-logins.json"
    existing = stack._psql(state, shared, db, "SELECT to_regnamespace('media_pxd291') IS NOT NULL;").decode().strip()
    names = ",".join(sql_text(role) for role in roles.values())
    existing_roles = int(stack._psql(state, shared, db,
        "SELECT count(*) FROM pg_roles WHERE rolname IN (" + names + ");").decode().strip())
    if credential_path.exists():
        credential = stack._load_json(credential_path)
        if credential.get("targetBindingRef") != target["targetBindingRef"] or credential.get("roles") != roles:
            raise stack.StackError("transcode login binding changed")
    else:
        if existing != "f" or existing_roles:
            raise stack.StackError("refusing to adopt unbound transcode authority")
        credential = {"targetBindingRef": target["targetBindingRef"], "roles": roles,
                      "passwords": {purpose: secrets.token_hex(32) for purpose in purposes}}
        stack._write_private(credential_path, json.dumps(credential, sort_keys=True) + "\n", 0o400, exclusive=True)
    passwords = credential["passwords"]
    if set(passwords) != set(purposes) or any(not re.fullmatch(r"[0-9a-f]{64}", p) for p in passwords.values()):
        raise stack.StackError("invalid transcode login credentials")
    if not existing_roles and existing == "f":
        sql = ["BEGIN;"]
        for purpose in purposes:
            group, role = "media_pxd291_" + purpose, roles[purpose]
            sql += [f"CREATE ROLE {group} NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;",
                    f"CREATE ROLE {role} LOGIN INHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS "
                    f"PASSWORD {sql_text(passwords[purpose])} IN ROLE {group};",
                    f"GRANT CONNECT ON DATABASE {db} TO {role};"]
        sql.append("COMMIT;")
        stack._psql(state, shared, db, "\n".join(sql))
    elif existing_roles != len(roles):
        raise stack.StackError("transcode login provisioning is incomplete")
    if existing == "f":
        installer = pathlib.Path(__file__).with_name("transcode-authority.sql").read_text()
        stack._psql(state, shared, db, installer)
    for purpose in purposes:
        role = roles[purpose]
        check = decision_connection(state, shared, db, role, passwords[purpose],
            "SELECT json_build_object('user',session_user,'tls',(SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()),"
            "'super',(SELECT rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls FROM pg_roles WHERE rolname=session_user),"
            "'directWrite',has_table_privilege(session_user,'public.media_transcode_profile_approvals','INSERT,UPDATE,DELETE,TRUNCATE') "
            "OR has_table_privilege(session_user,'public.media_transcode_profile_approval_events','INSERT,UPDATE,DELETE,TRUNCATE'),"
            "'qualification',pg_has_role(session_user,'media_pxd291_qualification','MEMBER'),"
            "'destination',pg_has_role(session_user,'media_pxd291_destination','MEMBER'),"
            "'profile',pg_has_role(session_user,'media_pxd291_profile','MEMBER'));")
        data = json.loads(check)
        if (data.get("user") != role or data.get("tls") is not True or data.get("super") is not False
                or data.get("directWrite") is not False or any(data.get(p) != (p == purpose) for p in purposes)):
            raise stack.StackError("transcode decision login is not isolated")
    proposal_id = digest(canonical({"target": target["targetBindingRef"], "configuration": report["configurationDigest"],
                                    "destination": destination}))
    decision_path = state / "secrets/transcode-decision-proposal.json"
    if decision_path.exists() and stack._load_json(decision_path).get("id") != proposal_id:
        # Preserve each historical decision when a materially different image is qualified.
        decision_path = state / ("secrets/transcode-decision-" + proposal_id[7:] + ".json")
    proposal = {"id": proposal_id, "configurationDigest": report["configurationDigest"],
                "schemaDigest": report["configuration"]["schema"], "destinationDigest": digest(canonical(destination))}
    if decision_path.exists():
        saved = stack._load_json(decision_path)
        if any(saved.get(k) != v for k, v in proposal.items()):
            raise stack.StackError("existing transcode decision binds different evidence; withdraw it before replacement")
        proposal = saved
    else:
        proposal["validUntil"] = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=24)).isoformat()
        stack._write_private(decision_path, json.dumps(proposal, sort_keys=True) + "\n", 0o400, exclusive=True)
    expiry = dt.datetime.fromisoformat(proposal["validUntil"])
    if expiry <= dt.datetime.now(dt.timezone.utc):
        raise stack.StackError("transcode decision expired; withdraw before issuing a new decision")
    ref = "media-dev-transcode:" + proposal_id[7:]
    config = report["configuration"]
    values = [ref, ref + ":profile", ref + ":qualification", ref + ":destination",
              "local-ffmpeg-transcode", "local-ffmpeg-transcode-v1", "media.dev.transcode.flac-8khz-mono:1",
              report["configurationDigest"], config["schema"], proposal["validUntil"]]
    row = ",".join(sql_text(value) for value in values) + ",1048576,1048576,1,1,20000"
    for purpose in purposes:
        sql = "SELECT media_pxd291.decide(" + sql_text(purpose) + ",ROW(" + row + ")::media_pxd291.proposal);"
        result = decision_connection(state, shared, db, roles[purpose], passwords[purpose], sql)
        if result not in (purpose + " recorded", ref):
            raise stack.StackError("transcode decision was not confirmed")
    return ref


def renew_decisions(state, shared):
    """Renew an expired DEV decision using freshly verified private output."""
    stack._check_execution_target(state, shared)
    target = stack._load_json(state / "target.json")
    containers = stack._verify_installed_dispatch(state, shared)
    report = stack._load_json(state / "transcode-qualification.json")
    destination_path = state / "transcode-destination.json"
    destination = stack._load_json(destination_path)
    image = stack._run(["docker", "inspect", "--format", "{{.Image}}", containers["media"]]).stdout.decode().strip()
    if (report.get("targetBindingRef") != target.get("targetBindingRef")
            or report.get("configuration", {}).get("image") != image
            or report.get("configuration", {}).get("schema") != target_schema()):
        raise stack.StackError("renewal does not bind the installed DEV image")
    active = stack._psql(state, shared, target["mediaDatabase"],
                         "SELECT count(*) FROM media_processing_jobs WHERE status IN ('ACCEPTED','RUNNING');")
    if active.decode().strip() != "0":
        raise stack.StackError("cannot renew transcode decisions with active jobs")
    verified = qualify_image(image)
    if verified != {k: v for k, v in report.items() if k != "targetBindingRef"}:
        raise stack.StackError("renewal codec evidence differs from the pinned qualification")
    binding = {"target": target["targetBindingRef"], "configuration": report["configurationDigest"],
               "destination": destination}
    proposal_id = digest(canonical(binding))
    proposal = stack._load_json(state / "secrets/transcode-decision-proposal.json")
    if proposal.get("id") != proposal_id:
        proposal = stack._load_json(state / ("secrets/transcode-decision-" + proposal_id[7:] + ".json"))
    if (proposal.get("id") != proposal_id or proposal.get("configurationDigest") != report["configurationDigest"]
            or proposal.get("schemaDigest") != report["configuration"]["schema"]
            or proposal.get("destinationDigest") != digest(canonical(destination))):
        raise stack.StackError("previous DEV decision evidence differs")
    credentials = stack._load_json(state / "secrets/transcode-decision-logins.json")
    expected_roles = {purpose: "media_pxd291_" + purpose[:1] + "_" + target["targetBindingRef"][7:19]
                      for purpose in ("qualification", "destination", "profile")}
    if credentials.get("targetBindingRef") != target["targetBindingRef"] or credentials.get("roles") != expected_roles:
        raise stack.StackError("previous DEV decision authority binding differs")
    ref = "media-dev-transcode:" + proposal_id[7:]
    query = ("SELECT json_build_object('configuration',configuration_digest,'schema',target_schema_digest,"
             "'profile',profile_id,'version',profile_version,'destination',destination_ref,"
             "'provider',provider_profile_ref,'providerVersion',provider_profile_version,"
             "'profileVersionRef',profile_version_ref,'issuer',approved_by_principal_id,"
             "'classification',destination_classification,'limits',json_build_array(maximum_input_bytes,"
             "maximum_output_bytes,maximum_attempts,maximum_cost_units,maximum_duration_ms),"
             "'until',valid_until,'revoked',EXISTS(SELECT FROM media_transcode_profile_approval_events e "
             "WHERE e.decision_ref=a.decision_ref AND e.event_kind='REVOKED')) FROM media_transcode_profile_approvals a "
             "WHERE decision_ref=" + sql_text(ref) + " AND approval_state='APPROVED' "
             "AND qualification_state='QUALIFIED' AND destination_state='APPROVED';")
    try:
        row = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
        until = dt.datetime.fromisoformat(row["until"].replace("Z", "+00:00"))
        proposed_until = dt.datetime.fromisoformat(proposal["validUntil"].replace("Z", "+00:00"))
    except (ValueError, TypeError, KeyError, AttributeError) as exc:
        raise stack.StackError("previous DEV approval could not be read back") from exc
    if (row.get("configuration") != report["configurationDigest"] or row.get("schema") != report["configuration"]["schema"]
            or row.get("profile") != "media.dev.transcode.flac-8khz-mono" or row.get("version") != "1"
            or row.get("destination") != "delivery-destination:media.dev.private-artifact-registration:1"
            or row.get("provider") != "local-ffmpeg-transcode" or row.get("providerVersion") != "local-ffmpeg-transcode-v1"
            or row.get("profileVersionRef") != "media.dev.transcode.flac-8khz-mono:1"
            or row.get("issuer") != expected_roles["profile"]
            or row.get("classification") != "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION"
            or row.get("limits") != [1048576, 1048576, 1, 1, 20000]
            or row.get("revoked") is not False or until != proposed_until):
        raise stack.StackError("previous DEV approval differs or was withdrawn")
    if until > dt.datetime.now(dt.timezone.utc):
        reread_destination(state, shared, report, destination)
        return provision_decisions(state, shared, report, destination)
    journal = state / ("transcode-decision-renewal-" + proposal_id[7:] + ".json")
    if journal.exists():
        saved = stack._load_json(journal)
        if (saved.get("targetBindingRef") != target["targetBindingRef"] or saved.get("previousDecision") != ref
                or saved.get("report") != report or saved.get("previousDestination") != destination):
            raise stack.StackError("DEV decision renewal history differs")
        fresh = saved["destination"]
    else:
        fresh = verify_destination(state, shared, report, renewal_of=proposal_id)
        saved = {"targetBindingRef": target["targetBindingRef"], "previousDecision": ref, "report": report,
                 "previousDestination": destination, "destination": fresh}
        stack._write_private(journal, json.dumps(saved, sort_keys=True) + "\n", 0o400, exclusive=True)
    if fresh.get("artifactId") == destination.get("artifactId"):
        raise stack.StackError("renewed destination is not a fresh private artifact")
    reread_destination(state, shared, report, fresh)
    renewed = provision_decisions(state, shared, report, fresh)
    stack._write_private(destination_path, json.dumps(fresh, sort_keys=True, indent=2) + "\n")
    return renewed


def promotion_container(state, shared, previous_image, next_image):
    """Check ownership without resolving the deleted image of the old container."""
    stack._check_execution_target(state, shared)
    target = stack._load_json(state / "target.json")
    if stack._database_identity(state, shared) != target.get("databaseSystemIdentifier"):
        raise stack.StackError("promotion database identity changed")
    container = stack._compose(state, shared, ["ps", "--all", "--quiet", "media"], timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", container):
        raise stack.StackError("promotion Media container is ambiguous")
    fields = stack._run(["docker", "inspect", "--format",
        '{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.service"}}|{{.Image}}',
        container], timeout=20).stdout.decode().strip().split("|")
    if len(fields) != 3 or fields[:2] != [target["composeProject"], "media"] or fields[2] not in (previous_image, next_image):
        raise stack.StackError("promotion Media container changed")
    tag = target["composeProject"] + "-media-runtime:local"
    actual = stack._run(["docker", "image", "inspect", "--format", "{{.Id}}", tag], timeout=20).stdout.decode().strip()
    if actual != next_image:
        raise stack.StackError("promotion image tag changed")


def withdraw_previous_decision(state, shared, report, destination):
    """Withdraw only the exact superseded decision using the existing profile authority."""
    proposal_id = digest(canonical({"target": stack._load_json(state / "target.json")["targetBindingRef"],
                                    "configuration": report["configurationDigest"], "destination": destination}))
    ref = "media-dev-transcode:" + proposal_id[7:]
    proposal = stack._load_json(state / "secrets/transcode-decision-proposal.json")
    if proposal.get("id") != proposal_id:
        proposal = stack._load_json(state / ("secrets/transcode-decision-" + proposal_id[7:] + ".json"))
    if proposal.get("id") != proposal_id or proposal.get("configurationDigest") != report["configurationDigest"]:
        raise stack.StackError("superseded decision binding differs")
    db = database_name(state)
    event = "media-dev-transcode-replacement:" + proposal_id[7:]
    query = ("SELECT json_build_object('approved',count(*),'withdrawn',count(e.event_ref)) "
             "FROM media_transcode_profile_approvals a LEFT JOIN media_transcode_profile_approval_events e "
             "ON e.decision_ref=a.decision_ref AND e.event_ref=" + sql_text(event) +
             " " + "WHERE a.decision_ref=" + sql_text(ref) + " GROUP BY a.decision_ref;")
    try:
        status = json.loads(stack._psql(state, shared, db, query))
    except (ValueError, TypeError) as exc:
        raise stack.StackError("superseded decision is unavailable") from exc
    if status == {"approved": 1, "withdrawn": 1}:
        return
    if status != {"approved": 1, "withdrawn": 0}:
        raise stack.StackError("superseded decision is ambiguous")
    credential = stack._load_json(state / "secrets/transcode-decision-logins.json")
    decision_connection(state, shared, db, credential["roles"]["profile"], credential["passwords"]["profile"],
        "SELECT media_pxd291.withdraw(" + sql_text(ref) + "," + sql_text(event) + "," +
        sql_text("Replaced by separately qualified local image after proving no transcode dispatch") + ");")


def validate_promotion(old, report):
    old_config, new_config = old["report"]["configuration"], report["configuration"]
    if ({k: v for k, v in old_config.items() if k != "image"} != {k: v for k, v in new_config.items() if k != "image"}
            or old["report"]["outputDigest"] != report["outputDigest"]
            or old["report"]["outputBytes"] != report["outputBytes"]
            or old["report"]["sourceDigest"] != report["sourceDigest"]):
        raise stack.StackError("rebuilt image changed codec, schema or independently checked output")
    if (old["facts"]["configurationDigest"] != old["report"]["configurationDigest"]
            or old["destination"]["configurationDigest"] != old["report"]["configurationDigest"]
            or "sha256:" + old["destination"]["sha256"] != report["outputDigest"]):
        raise stack.StackError("old qualification bindings differ")


def promote_image(state, shared):
    """Promote a local rebuild only after identical codec output and an undispatched J20 are proven."""
    target = stack._load_json(state / "target.json")
    tag = target["composeProject"] + "-media-runtime:local"
    image = stack._run(["docker", "image", "inspect", "--format", "{{.Id}}", tag], timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
        raise stack.StackError("promotion image is not pinned")
    journal = state / ("transcode-promotion-" + image[7:] + ".json")
    if journal.exists():
        saved = stack._load_json(journal)
        old = saved["old"]
        candidate = saved["candidate"]
        if saved.get("targetBindingRef") != target.get("targetBindingRef") or candidate["report"]["configuration"]["image"] != image:
            raise stack.StackError("promotion journal binding changed")
    else:
        old = {"report": stack._load_json(state / "transcode-qualification.json"),
               "destination": stack._load_json(state / "transcode-destination.json"),
               "facts": stack._load_json(state / "transcode-source.json"),
               "receipt": stack._load_json(state / "transcode-j20-v2-receipt.json")}
        outcome_names = ("transcode-j20-result.json", "transcode-j20-held.json", "transcode-j20-recovery-command.json",
                         "transcode-j24-binding.json", "transcode-j24-plan.json", "transcode-j24-report.json",
                         "transcode-j24-attempt.json", "transcode-j24-package.json")
        old["outcomes"] = {name: stack._load_json(state / name) for name in outcome_names if (state / name).exists()}
        previous = old["report"]["configuration"]["image"]
        if previous == image:
            raise stack.StackError("promotion requires a different image")
        promotion_container(state, shared, previous, image)
        report = qualify_image(image)
        report["targetBindingRef"] = target["targetBindingRef"]
        validate_promotion(old, report)
        candidate = {"report": report, "destination": {**old["destination"], "configurationDigest": report["configurationDigest"]},
                     "facts": {**old["facts"], "configurationDigest": report["configurationDigest"]}}
        saved = {"targetBindingRef": target["targetBindingRef"], "old": old, "candidate": candidate}
        stack._write_private(journal, json.dumps(saved, sort_keys=True, indent=2) + "\n", 0o400, exclusive=True)
    previous = old["report"]["configuration"]["image"]
    validate_promotion(old, candidate["report"])
    if (digest(canonical(candidate["report"]["configuration"])) != candidate["report"]["configurationDigest"]
            or candidate["facts"] != {**old["facts"], "configurationDigest": candidate["report"]["configurationDigest"]}
            or candidate["destination"] != {**old["destination"], "configurationDigest": candidate["report"]["configurationDigest"]}):
        raise stack.StackError("promotion candidate bindings differ")
    promotion_container(state, shared, previous, image)
    receipt = old["receipt"]
    request_id = "transcode-j20-" + digest(canonical(old["facts"]))[7:39] + "-v2"
    if (receipt.get("requestId") != request_id or receipt.get("outcome") != "UNKNOWN_OUTCOME"
            or receipt.get("requestDigest") != digest(canonical(transcode_request(old["facts"], request_id)))):
        raise stack.StackError("promotion original request is not bound")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", request_id):
        raise stack.StackError("invalid original request identity")
    history_ids = set()
    for path in state.glob("transcode-promotion-*.json"):
        if path == journal:
            continue
        historic = stack._load_json(path)
        prior = historic["old"]
        prior_id = prior["receipt"].get("requestId", "")
        if (historic.get("targetBindingRef") != target["targetBindingRef"]
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", prior_id)
                or prior["receipt"].get("requestDigest") != digest(canonical(transcode_request(prior["facts"], prior_id)))):
            raise stack.StackError("promotion history binding differs")
        history_ids.add(prior_id)
    history_filter = " AND x.request_id NOT IN (" + ",".join(sql_text(i) for i in sorted(history_ids)) + ")" if history_ids else ""
    query = f"""SELECT json_build_object('jobId',j.job_id,'status',j.status,'workspace',j.workspace_id,
      'artifact',j.artifact_id,'attempts',(SELECT count(*) FROM media_processing_attempts a
        WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),
      'succeededAttempts',(SELECT count(*) FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id
        AND a.job_id=j.job_id AND a.state='SUCCEEDED'),
      'delegations',(SELECT count(*) FROM media_job_workload_delegation_refs d
        WHERE d.tenant_id=j.tenant_id AND d.job_id=j.job_id),
      'otherActive',(SELECT count(*) FROM media_processing_jobs x WHERE x.tenant_id='media-local'
        AND x.job_type='TRANSCODE' AND x.job_id<>j.job_id AND x.status NOT IN ('COMPLETED','FAILED','CANCELLED'){history_filter}),
      'unsafeHistory',(SELECT count(*) FROM media_processing_jobs x WHERE x.tenant_id='media-local'
        AND x.job_type='TRANSCODE' AND x.request_id IN ({','.join(sql_text(i) for i in sorted(history_ids)) or 'NULL'})
        AND (x.status NOT IN ('COMPLETED','FAILED','CANCELLED','ACCEPTED')
          OR (x.status='ACCEPTED' AND (EXISTS (SELECT FROM media_processing_attempts a WHERE a.tenant_id=x.tenant_id AND a.job_id=x.job_id
              AND (a.state<>'DISPATCH_INTENDED' OR a.provider_operation_id IS NOT NULL OR a.provider_receipt_id IS NOT NULL))
            OR EXISTS (SELECT FROM media_job_workload_delegation_refs d WHERE d.tenant_id=x.tenant_id AND d.job_id=x.job_id))))))
      FROM media_processing_jobs j WHERE j.tenant_id='media-local' AND j.request_id='{request_id}' AND j.job_type='TRANSCODE';"""
    try:
        job = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (ValueError, TypeError) as exc:
        raise stack.StackError("promotion original job is ambiguous") from exc
    completed = old.get("outcomes", {}).get("transcode-j20-result.json", {})
    undispatched = job.get("status") == "ACCEPTED" and job.get("attempts") == 0 and job.get("delegations") == 0
    finalized = (job.get("status") == "COMPLETED" and job.get("attempts") == 1 and job.get("succeededAttempts") == 1 and job.get("delegations") == 1
                 and completed.get("jobId") == job.get("jobId") == receipt.get("jobId")
                 and completed.get("status") == "COMPLETED"
                 and completed.get("requestFingerprint") == receipt.get("requestFingerprint"))
    if (not (undispatched or finalized) or job.get("workspace") != old["facts"]["workspaceId"]
            or job.get("artifact") != old["facts"]["artifactId"] or job.get("otherActive") != 0
            or job.get("unsafeHistory") != 0):
        raise stack.StackError("promotion requires an undispatched or verified terminal original and no other active transcodes")
    for name, key in (("transcode-qualification.json", "report"), ("transcode-destination.json", "destination"),
                      ("transcode-source.json", "facts")):
        path = state / name
        if stack._load_json(path) not in (old[key], candidate[key]):
            raise stack.StackError("promotion active binding changed")
    receipt_path = state / "transcode-j20-v2-receipt.json"
    if receipt_path.exists() and stack._load_json(receipt_path) != receipt:
        raise stack.StackError("promotion receipt changed")
    withdraw_previous_decision(state, shared, old["report"], old["destination"])
    provision_decisions(state, shared, candidate["report"], candidate["destination"])
    for name, key in (("transcode-qualification.json", "report"), ("transcode-destination.json", "destination"),
                      ("transcode-source.json", "facts")):
        stack._write_private(state / name, json.dumps(candidate[key], sort_keys=True, indent=2) + "\n")
    receipt_path.unlink(missing_ok=True)  # Original remains in the immutable promotion journal.
    for name, value in old.get("outcomes", {}).items():
        path = state / name
        if path.exists():
            if stack._load_json(path) != value:
                raise stack.StackError("promotion outcome changed")
            path.unlink()  # Preserved in the immutable promotion journal.
    config = candidate["report"]["configuration"]
    env = stack._env_values(state)
    env.update({"MEDIA_DEV_TRANSCODE_ENABLED": "true", "MEDIA_DEV_TRANSCODE_IMAGE_ID": image,
                "MEDIA_DEV_TRANSCODE_FFMPEG_DIGEST": config["ffmpeg"], "MEDIA_DEV_TRANSCODE_FFPROBE_DIGEST": config["ffprobe"],
                "MEDIA_DEV_TRANSCODE_CONFIGURATION_DIGEST": candidate["report"]["configurationDigest"],
                "MEDIA_DEV_TRANSCODE_SCHEMA_DIGEST": config["schema"]})
    stack._save_env(state, env)
    return previous, image


def restart_media(state, shared, *, promotion=None):
    """Recreate only the pinned Media service and network-sharing sidecars."""
    stack._check_execution_target(state, shared)
    if promotion is None:
        stack._verify_installed_dispatch(state, shared)
    else:
        promotion_container(state, shared, *promotion)
    stack._verify_compose_paths(state, shared)
    env = stack._env_values(state)
    override = stack._transcode_override(state, env)
    if override is None:
        raise stack.StackError("transcode is not activated")
    owner_policy = stack._require_lifecycle_subscriber_policy_configuration(env)
    target = stack._load_json(state / "target.json")
    rights = stack._source_rights_allowlist_configuration(env, target)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=owner_policy is not None,
                                  source_rights_allowlist=rights is not None)
    index = compose.index("-p")
    compose[index:index] = stack._capture_grpc_overrides(state, env) + ["-f", str(override)]
    runtime_env = stack._compose_process_environment()
    for key, value in env.items():
        if key.startswith("MEDIA_DEV_TRANSCODE_"):
            runtime_env[key] = value
    root = stack._grounded_model_root(state, env)
    if root is not None:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(stack.COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(root), GROUNDED_IMAGE=stack._di_image_id(target["composeProject"]))
    stack._run(compose + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate", "media"],
               cwd=stack.MEDIA_ROOT, env=runtime_env, timeout=180)
    if stack._private_ack_configuration(state) is not None:
        stack._run(compose + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate",
                              "--wait", "--wait-timeout", "90", "private-ack-receiver"],
                   cwd=stack.MEDIA_ROOT, env=runtime_env, timeout=120)
    if root is not None:
        stack._start_grounded_sidecar(compose, runtime_env)
    ready = stack._wait_media_readiness(f"{stack.MEDIA_ORIGIN}/health/ready", timeout=180)
    if promotion is not None:
        stack._verify_installed_dispatch(state, shared)
        reread_destination(state, shared, stack._load_json(state / "transcode-qualification.json"),
                           stack._load_json(state / "transcode-destination.json"))
    print("Media restarted with pinned transcode profile: " + ready["readinessScope"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", required=True, type=pathlib.Path)
    parser.add_argument("--shared", required=True, type=pathlib.Path)
    parser.add_argument("--retry-rejected", action="store_true",
                        help="retry the same request only after a recorded definitive rejection")
    parser.add_argument("--resume-accepted", action="store_true",
                        help="replay only after proving the original accepted job has no attempt or delegation")
    parser.add_argument("action", choices=("qualify", "prepare", "prepare-source", "renew-decision", "activate", "restart", "promote-image", "restart-promoted", "run-j20",
                                          "hold-j20", "recover-j20", "run-j24"))
    args = parser.parse_args()
    try:
        state, shared = args.state.resolve(strict=True), args.shared.resolve(strict=True)
        stack._check_execution_target(state, shared)
        if args.action == "renew-decision":
            print("Verified DEV transcode decision: " + renew_decisions(state, shared))
            return
        if args.action == "promote-image":
            previous, image = promote_image(state, shared)
            print("Qualified and staged replacement transcode image: " + previous + " -> " + image)
            return
        if args.action == "restart-promoted":
            image = stack._env_values(state).get("MEDIA_DEV_TRANSCODE_IMAGE_ID", "")
            if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
                raise stack.StackError("promoted image is not pinned")
            journal = stack._load_json(state / ("transcode-promotion-" + image[7:] + ".json"))
            if (journal["targetBindingRef"] != stack._load_json(state / "target.json")["targetBindingRef"]
                    or journal["candidate"]["report"] != stack._load_json(state / "transcode-qualification.json")):
                raise stack.StackError("promoted image journal differs")
            restart_media(state, shared, promotion=(journal["old"]["report"]["configuration"]["image"], image))
            return
        if args.action == "restart":
            restart_media(state, shared)
            return
        if args.action == "run-j20":
            print("Completed canonical transcode job: " + run_j20(state, shared, args.retry_rejected))
            return
        if args.action == "hold-j20":
            print("Held committed transcode job for restart: " + hold_j20(
                state, shared, args.retry_rejected, args.resume_accepted))
            return
        if args.action == "recover-j20":
            print("Recovered canonical transcode job: " + recover_j20(state, shared))
            return
        if args.action == "run-j24":
            print("Completed installed CLI transcode batch: " + ", ".join(run_j24(state, shared)))
            return
        target = stack._load_json(state / "target.json")
        report_path = state / "transcode-qualification.json"
        destination_path = state / "transcode-destination.json"
        if report_path.exists():
            report = stack._load_json(report_path)
            containers = stack._verify_installed_dispatch(state, shared)
            image = stack._run(["docker", "inspect", "--format", "{{.Image}}", containers["media"]]).stdout.decode().strip()
            if (report.get("targetBindingRef") != target.get("targetBindingRef")
                    or report["configuration"]["image"] != image or report["configuration"]["schema"] != target_schema()
                    or digest(canonical(report["configuration"])) != report["configurationDigest"]):
                raise stack.StackError("cached qualification no longer matches the target")
        else:
            if args.action == "activate":
                raise stack.StackError("qualification has not been completed")
            report = qualify(state, shared)
            report["targetBindingRef"] = target["targetBindingRef"]
            stack._write_private(report_path, json.dumps(report, indent=2, sort_keys=True) + "\n", exclusive=True)
        if args.action == "qualify":
            print("Qualified local codec image: " + report["configurationDigest"])
            return
        if args.action == "prepare-source":
            facts = prepare_source(state, shared, report)
            print("Registered licensed transcode source: " + facts["artifactId"] + " / " + facts["artifactVersionId"])
            return
        if destination_path.exists():
            destination = stack._load_json(destination_path)
            reread_destination(state, shared, report, destination)
        else:
            if args.action == "activate":
                raise stack.StackError("destination verification has not been completed")
            destination = verify_destination(state, shared, report)
            stack._write_private(destination_path, json.dumps(destination, indent=2, sort_keys=True) + "\n", exclusive=True)
        if args.action == "prepare":
            ref = provision_decisions(state, shared, report, destination)
            print("Recorded transcode profile decision: " + ref)
            return
        # Read back the protected decisions again before enabling the pinned runtime.
        ref = provision_decisions(state, shared, report, destination)
        config = report["configuration"]
        env = stack._env_values(state)
        env.update({"MEDIA_DEV_TRANSCODE_ENABLED": "true", "MEDIA_DEV_TRANSCODE_IMAGE_ID": config["image"],
                    "MEDIA_DEV_TRANSCODE_FFMPEG_DIGEST": config["ffmpeg"],
                    "MEDIA_DEV_TRANSCODE_FFPROBE_DIGEST": config["ffprobe"],
                    "MEDIA_DEV_TRANSCODE_CONFIGURATION_DIGEST": report["configurationDigest"],
                    "MEDIA_DEV_TRANSCODE_SCHEMA_DIGEST": config["schema"]})
        spool = state / "transcode-spool"
        spool.mkdir(mode=0o700, exist_ok=True)
        if spool.is_symlink() or spool.stat().st_mode & 0o077:
            raise stack.StackError("transcode spool must be private")
        stack._save_env(state, env)
        print("Configured transcode profile: " + ref + "; restart Media using the managed stack")
    except (stack.StackError, OSError, ValueError) as exc:
        raise SystemExit("Transcode qualification failed: " + str(exc)) from exc


if __name__ == "__main__":
    main()
