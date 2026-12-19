#!/usr/bin/env python3
"""Stage a privately authorized video for the existing DEV capture service. Never grants rights."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import ssl
import subprocess
import tempfile

import stack

HERE = Path(__file__).resolve().parent
IDENTITY = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")
PURPOSE = re.compile(r"[a-z][a-z0-9._:-]{0,127}")


def identity(value):
    if not isinstance(value, str) or not IDENTITY.fullmatch(value):
        raise stack.StackError("invalid exact capture identity")
    return value


def validate_record(record, owner, artifact, version, purpose, measured):
    """Check the current source-holder record and stored clock before routing any bytes."""
    def includes(key, value):
        field = record.get(key)
        return isinstance(field, str) and value in field.split(",")

    pairs = record.get("pairs") if isinstance(record, dict) else None
    if not isinstance(record, dict) or record.get("tenant") != "media-local" \
            or record.get("artifact") != artifact or record.get("version") != version \
            or record.get("sha256") != measured["sha256"] or record.get("principal") != owner["principalId"] \
            or record.get("sourceOwner") != owner["principalId"] or record.get("workspace") != owner["workspaceId"] \
            or record.get("artifactPrincipal") != owner["principalId"] or record.get("contentType") != "video/mp4" \
            or record.get("artifactWorkspace") != owner["workspaceId"] or record.get("artifactCurrent") is not True \
            or record.get("revoked") is not False or record.get("kind") != "ORIGINAL_NONHUMAN" \
            or record.get("consent") != "NOT_APPLICABLE_HUMAN_CONSENT" or record.get("consentId") != "" \
            or record.get("regions") != "local" or record.get("retention") != "NONE" \
            or not includes("operations", "stream:video") or not includes("purposes", purpose) \
            or not isinstance(pairs, str) or not pairs.startswith("PAIR_V1:") \
            or "stream:video=" + purpose not in pairs.removeprefix("PAIR_V1:").split(",") \
            or record.get("clockEvidence") != measured["metadata"].get("sourceClockEvidenceRef") \
            or not record.get("provenance") or record["provenance"].startswith("fixture:"):
        raise stack.StackError("current exact source-holder video rights do not match")
    metadata = record.get("metadata")
    if not isinstance(metadata, dict) or any(metadata.get(k) != v for k, v in measured["metadata"].items()):
        raise stack.StackError("registered source clock metadata differs from the measured video")


def read_record(state, shared, artifact, version):
    target = stack._load_json(state / "target.json")
    # IDs have been restricted to the identifier alphabet before reaching SQL.
    artifact, version = identity(artifact), identity(version)
    query = f"""SELECT json_build_object(
      'tenant',s.tenant_id,'artifact',s.artifact_id,'version',s.source_version,'sha256',s.source_sha256,
      'principal',s.principal_id,'sourceOwner',s.source_owner_id,'workspace',s.source_workspace_id,
      'kind',s.source_kind,'consent',s.human_consent_disposition,'consentId',s.consent_decision_id,
      'clockEvidence',s.source_clock_evidence_ref,
      'operations',s.allowed_operations_csv,'purposes',s.allowed_purposes_csv,
      'pairs',s.allowed_operation_purpose_pairs_csv,'regions',s.allowed_regions_csv,
      'retention',s.allowed_provider_retentions_csv,'provenance',s.provenance_ref,
      'revoked',(s.revoked_at IS NOT NULL OR s.expires_at <= (extract(epoch FROM now())*1000)::bigint),
      'artifactPrincipal',a.principal_id,'artifactWorkspace',a.workspace_id,
      'artifactCurrent',(a.expires_at > (extract(epoch FROM now())*1000)::bigint),
      'contentType',a.content_type,'metadata',a.metadata_json::json)
      FROM media_source_records s JOIN media_artifacts a ON a.tenant_id=s.tenant_id
        AND a.artifact_id=s.artifact_id AND a.version_id=s.source_version AND a.sha256=s.source_sha256
      WHERE s.tenant_id='media-local' AND s.artifact_id='{artifact}' AND s.source_version='{version}'"""
    try:
        return json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (TypeError, ValueError) as error:
        raise stack.StackError("exact registered source record is unavailable") from error


def node(script, arguments, env):
    result = stack._run(["node", str(HERE / script), *map(str, arguments)], cwd=stack.MEDIA_ROOT,
                        env=env, timeout=180)
    return json.loads(result.stdout)


def owner_environment(state, username):
    owner = stack._owner_workspace_request(state, username)
    owner_file = state / "owners" / (hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    stack._read_private(owner_file)
    credential = stack._load_json(owner_file)
    principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":" + str(credential.get("subject", ""))
    if (credential.get("username") != username or credential.get("issuer") != stack.ISSUER
            or credential.get("tenant") != "media-local" or credential.get("clientId") != "ghatana-media-explorer"
            or not credential.get("subject") or owner["principalId"] != principal):
        raise stack.StackError("capture owner does not match the target membership")
    env = {**os.environ, "MEDIA_CAPTURE_OWNER_FILE": str(owner_file),
           "MEDIA_CAPTURE_OWNER_USERNAME": username, "MEDIA_CAPTURE_WORKSPACE": owner["workspaceId"],
           "MEDIA_CAPTURE_PRINCIPAL": owner["principalId"], "MEDIA_CAPTURE_ISSUER": stack.ISSUER,
           "MEDIA_CAPTURE_MEDIA_ORIGIN": stack.MEDIA_ORIGIN}
    return owner, env


def verify_owner_target(state, shared):
    """Confirm listener ownership before sending owner credentials or bearer tokens."""
    stack._check_execution_target(state, shared, pin=False)
    stack._preflight_compose_ports(state, shared)
    containers = stack._verify_installed_dispatch(state, shared)
    for service, port in (("keycloak", stack.KEYCLOAK_PORT), ("media", stack.MEDIA_PORT)):
        bindings = stack._run(["docker", "port", containers[service]], timeout=20).stdout.decode().splitlines()
        if not any(line.endswith(" -> 127.0.0.1:" + str(port)) for line in bindings):
            raise stack.StackError("capture target does not own its " + service + " loopback endpoint")


def require_tls(state):
    secrets = state / "secrets"
    paths = {}
    for name in ("source-trust-roots", "source-server-cert", "source-server-key",
                 "grpc-trust-roots", "grpc-client-cert", "grpc-client-key"):
        path = secrets / ("media-capture-" + name + ".pem")
        stack._read_private(path)
        paths[name] = path
    for roots, cert, purpose, extra in (
        ("grpc-trust-roots", "source-server-cert", "sslserver", ["-verify_ip", "127.0.0.1"]),
        ("source-trust-roots", "grpc-client-cert", "sslclient", []),
    ):
        result = subprocess.run(["/usr/bin/openssl", "verify", "-CAfile", str(paths[roots]), "-purpose", purpose,
                                 *extra, str(paths[cert])], capture_output=True, timeout=15)
        if result.returncode:
            raise stack.StackError("deployment TLS certificates do not authorize the loopback capture connection")
    # Chain validation alone cannot detect an independently rotated key. The
    # launcher uses unattended TLS, so never ask for a key password here.
    for role in ("source-server", "grpc-client"):
        try:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER if role == "source-server" else ssl.PROTOCOL_TLS_CLIENT)
            context.load_cert_chain(paths[role + "-cert"], paths[role + "-key"], password=b"")
        except (OSError, ValueError) as error:
            raise stack.StackError("deployment capture TLS certificate and key do not match") from error
    return paths


def provision_local_tls(state, shared, username):
    """Issue transport-only DEV certificates for this bound local target."""
    verify_owner_target(state, shared)
    owner_environment(state, username)
    directory = state / "secrets"
    if (directory.is_symlink() or not directory.is_dir() or directory.stat().st_uid != os.getuid()
            or directory.stat().st_mode & 0o077):
        raise stack.StackError("capture TLS requires the private target secrets directory")
    names = ("source-trust-roots", "source-server-cert", "source-server-key",
             "grpc-trust-roots", "grpc-client-cert", "grpc-client-key")
    destinations = {name: directory / ("media-capture-" + name + ".pem") for name in names}
    lock_path = directory / "media-capture-install.lock"
    fd = os.open(lock_path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        current = stack._env_values(state)
        if (any(k.startswith(("MEDIA_CAPTURE_SOURCE_", "MEDIA_CAPTURE_GRPC_")) for k in current)
                or any(path.exists() or path.is_symlink() for path in destinations.values())):
            raise stack.StackError("existing capture TLS or configuration will not be replaced")
        owned = []
        try:
            # This dedicated, short-lived CA is used only for this local transport.
            # Its signing key is discarded after issuing the two restricted leaves.
            with tempfile.TemporaryDirectory(prefix="capture-tls-", dir=directory) as scratch:
                root = Path(scratch)
                with stack._private_umask():
                    stack._openssl(["req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                                    "-nodes", "-days", "90", "-subj", "/CN=Ghatana Media Local Capture DEV CA",
                                    "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
                                    "-addext", "keyUsage=critical,keyCertSign,cRLSign",
                                    "-keyout", str(root / "ca.key"), "-out", str(root / "ca.crt")])
                    for role, usage in (("source-server", "serverAuth"), ("grpc-client", "clientAuth")):
                        key, csr, cert, ext = (root / (role + suffix) for suffix in (".key", ".csr", ".crt", ".ext"))
                        stack._openssl(["req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                                        "-nodes", "-subj", "/CN=media-local-" + role,
                                        "-keyout", str(key), "-out", str(csr)])
                        extension = "basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n"
                        extension += "extendedKeyUsage=" + usage + "\n"
                        if role == "source-server":
                            extension += "subjectAltName=IP:127.0.0.1\n"
                        ext.write_text(extension)
                        stack._openssl(["x509", "-req", "-in", str(csr), "-CA", str(root / "ca.crt"),
                                        "-CAkey", str(root / "ca.key"), "-set_serial", hex(secrets.randbits(128) | 1),
                                        "-days", "89", "-extfile", str(ext), "-out", str(cert)])
                for name, path in destinations.items():
                    source = root / "ca.crt"
                    if name.endswith("-cert"):
                        source = root / (name.removesuffix("-cert") + ".crt")
                    elif name.endswith("-key"):
                        source = root / (name.removesuffix("-key") + ".key")
                    content = source.read_bytes()
                    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
                    owned.append(path)
                    with os.fdopen(descriptor, "wb") as output:
                        output.write(content)
                        output.flush()
                        os.fsync(output.fileno())
                require_tls(state)
        except BaseException:
            for path in owned:
                path.unlink(missing_ok=True)
            raise
    return {"outcome": "PROVISIONED_LOCAL_DEV_TRANSPORT_TLS", "rightsGranted": False, "restartRequired": False}


def preflight(state, shared, username, artifact, version, purpose, file, ffprobe, port, loopback_client):
    """Inspect local prerequisites without signing in, granting rights or staging files."""
    checks = {}

    def check(name, operation):
        try:
            value = operation()
            checks[name] = "PASS"
            return value
        except (stack.StackError, OSError, ValueError, KeyError, subprocess.SubprocessError):
            checks[name] = "FAIL"
            return None

    def arguments():
        identity(artifact)
        identity(version)
        if not PURPOSE.fullmatch(purpose) or not 1 <= port <= 65535:
            raise stack.StackError("invalid capture purpose or port")
        if re.fullmatch(r"(?:sha256:)?[a-f0-9]{64}", version):
            raise stack.StackError("an opaque version ID is required")
        return True

    def available_configuration():
        current = stack._env_values(state)
        if (any(k.startswith("MEDIA_CAPTURE_SOURCE_") for k in current)
                or (loopback_client and any(k.startswith("MEDIA_CAPTURE_GRPC_") for k in current))
                or (state / "capture-source").exists() or (state / "capture-source").is_symlink()):
            raise stack.StackError("capture configuration already exists")
        return True

    valid = check("arguments", arguments)
    target = check("bound_live_target", lambda: (verify_owner_target(state, shared), True)[1])
    measured = check("measured_video", lambda: node("capture-video-owner.mjs", ["measure", file, ffprobe], os.environ.copy()))
    tls = check("loopback_tls", lambda: require_tls(state))
    available = check("unused_capture_configuration", available_configuration) if target else None
    owner = check("local_owner_binding", lambda: owner_environment(state, username)[0]) if target else None

    def source_rights():
        validate_record(read_record(state, shared, artifact, version), owner, artifact, version, purpose, measured)
        return True

    if valid and target and owner and measured:
        check("exact_source_rights", source_rights)
    for name in ("unused_capture_configuration", "local_owner_binding", "exact_source_rights"):
        checks.setdefault(name, "NOT_CHECKED")
    # These require the authenticated owner and the separately authorized live session.
    checks["authenticated_processing_rights"] = "NOT_CHECKED"
    checks["live_session_consent"] = "NOT_CHECKED"
    return {"scope": "LOCAL_PREREQUISITES_ONLY", "checks": checks,
            "readyForAuthenticatedInspection": bool(valid and target and measured and tls and available and owner
                                                     and checks["exact_source_rights"] == "PASS")}


def install(state, shared, username, artifact, version, purpose, file, ffprobe, port, loopback_client):
    if not PURPOSE.fullmatch(purpose) or not 1 <= port <= 65535:
        raise stack.StackError("invalid capture purpose or port")
    identity(artifact)
    identity(version)
    verify_owner_target(state, shared)
    current = stack._env_values(state)
    if any(k.startswith("MEDIA_CAPTURE_SOURCE_") for k in current):
        raise stack.StackError("capture source is already configured; preserve or remove it explicitly")
    if loopback_client and any(k.startswith("MEDIA_CAPTURE_GRPC_") for k in current):
        raise stack.StackError("capture client is already configured")
    if (state / "capture-source").exists() or (state / "capture-source").is_symlink():
        raise stack.StackError("capture source directory already exists")
    paths = require_tls(state)
    owner, env = owner_environment(state, username)
    measured = node("capture-video-owner.mjs", ["inspect", file, ffprobe, artifact, version, purpose], env)
    validate_record(read_record(state, shared, artifact, version), owner, artifact, version, purpose, measured)
    descriptor = {"kind": "VIDEO", "tenant": "media-local", "principal": owner["principalId"],
                  "workspace": owner["workspaceId"], "purpose": purpose, "source": artifact, "version": version,
                  "fileSha256": measured["sha256"], "clockEpoch": measured["metadata"]["sourceClockId"]}
    # Stage under a new directory only. The source service independently probes and authorizes every read.
    with tempfile.TemporaryDirectory(prefix="capture-descriptor-", dir=state) as scratch:
        descriptor_path = Path(scratch) / "descriptor.json"
        descriptor_path.write_text(json.dumps(descriptor))
        result = json.loads(stack._run(["node", str(stack.MEDIA_ROOT / "scripts/media-dev-capture-index.mjs"),
            str(descriptor_path), str(file), str(paths["grpc-client-cert"]), str(state / "capture-source"),
            str(ffprobe)], cwd=stack.MEDIA_ROOT, timeout=180).stdout)
    directory = state / "capture-source"
    try:
        values = dict(current)
        values.update(MEDIA_CAPTURE_SOURCE_PORT=str(port), MEDIA_CAPTURE_SOURCE_INDEX_SHA256=result["indexSha256"])
        if loopback_client:
            values.update(MEDIA_CAPTURE_GRPC_HOST="127.0.0.1", MEDIA_CAPTURE_GRPC_PORT=str(port),
                          MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF=artifact, MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_VERSION=version,
                          MEDIA_CAPTURE_GRPC_VIDEO_CLOCK_EPOCH=descriptor["clockEpoch"],
                          MEDIA_CAPTURE_GRPC_VIDEO_SEQUENCE_START="0")
            if purpose == "capture":
                # J29 must observe a durable prefix before the sealed terminal frame.
                values["MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES"] = "1"
        stack._capture_source_overrides(state, values)
        if loopback_client:
            stack._capture_grpc_overrides(state, values)
        # Prevent overwriting a concurrently changed target configuration.
        lock_path = state / "secrets" / "media-capture-install.lock"
        fd = os.open(lock_path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if stack._env_values(state) != current:
                raise stack.StackError("target configuration changed during capture staging")
            # Native packet inspection may outlive a grant. Recheck the registered
            # version before publishing the staged pins, without minting any rights.
            validate_record(read_record(state, shared, artifact, version), owner, artifact, version, purpose, measured)
            stack._save_env(state, values)
    except BaseException:
        shutil.rmtree(directory)
        raise
    return {"outcome": "STAGED_CAPTURE_SOURCE", "indexSha256": result["indexSha256"],
            "peerSha256": result["peerSha256"], "restartRequired": True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("provision-tls", help="issue dedicated transport certificates for this bound local DEV target")
    upload = sub.add_parser("upload", help="upload a locally generated video with measured clock metadata; grants no rights")
    upload.add_argument("file", type=Path)
    upload.add_argument("--ffprobe", type=Path, required=True)
    upload.add_argument("--ffmpeg", type=Path, required=True)
    stage = sub.add_parser("install", help="stage only an already authorized exact source; restart separately")
    stage.add_argument("artifact")
    stage.add_argument("version")
    stage.add_argument("purpose")
    stage.add_argument("file", type=Path)
    stage.add_argument("--ffprobe", type=Path, required=True)
    stage.add_argument("--port", type=int, required=True)
    stage.add_argument("--loopback-client", action="store_true", help="also configure the existing Media capture client")
    inspect = sub.add_parser("preflight", help="read-only local checks before authenticated inspection or staging")
    inspect.add_argument("artifact")
    inspect.add_argument("version")
    inspect.add_argument("purpose")
    inspect.add_argument("file", type=Path)
    inspect.add_argument("--ffprobe", type=Path, required=True)
    inspect.add_argument("--port", type=int, required=True)
    inspect.add_argument("--loopback-client", action="store_true")
    args = parser.parse_args()
    try:
        state, shared = args.state_dir.resolve(strict=True), args.shared_root.resolve(strict=True)
        if args.command == "provision-tls":
            result = provision_local_tls(state, shared, args.owner_username)
        elif args.command == "upload":
            file, ffprobe = args.file.resolve(strict=True), args.ffprobe.resolve(strict=True)
            verify_owner_target(state, shared)
            _, env = owner_environment(state, args.owner_username)
            ffmpeg = args.ffmpeg.resolve(strict=True)
            result = node("capture-video-owner.mjs", ["upload", file, ffprobe, ffmpeg], env)
        elif args.command == "preflight":
            file, ffprobe = args.file.resolve(strict=True), args.ffprobe.resolve(strict=True)
            result = preflight(state, shared, args.owner_username, args.artifact, args.version, args.purpose,
                               file, ffprobe, args.port, args.loopback_client)
        else:
            file, ffprobe = args.file.resolve(strict=True), args.ffprobe.resolve(strict=True)
            result = install(state, shared, args.owner_username, args.artifact, args.version, args.purpose,
                             file, ffprobe, args.port, args.loopback_client)
        print(json.dumps(result, sort_keys=True))
        if args.command == "preflight" and not result["readyForAuthenticatedInspection"]:
            raise SystemExit(1)
    except (stack.StackError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, "Capture video preparation failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
