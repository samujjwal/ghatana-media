#!/usr/bin/env python3
"""Private, persistent local Media development target. Secrets are never printed."""

from __future__ import annotations

import argparse
import base64
import contextlib
import ctypes
import datetime as dt
import fcntl
import hashlib
import ipaddress
import importlib.util
import json
import os
import pathlib
import re
import secrets
import shutil
import signal
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET


MEDIA_ROOT = pathlib.Path(__file__).resolve().parents[2]
COMPOSE_FILE = MEDIA_ROOT / "deploy/local-dev/compose.yml"
OWNER_POLICY_COMPOSE_FILE = MEDIA_ROOT / "deploy/local-dev/compose.owner-policy-snapshot.yml"
OWNER_POLICY_CONTAINER_PATH = "/run/media/owner-policy-snapshot.json"
MAX_OWNER_POLICY_SNAPSHOT_BYTES = 1024 * 1024
SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE = MEDIA_ROOT / "deploy/local-dev/compose.source-rights-target-allowlist.yml"
SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV = "MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_HOST_PATH"
SOURCE_RIGHTS_ALLOWLIST_SCHEMA = "media.dev.source-rights-target-allowlist.v1"
MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES = 16 * 1024
DELIVERY_RECEIVER_URL_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_URL"
DELIVERY_RECEIVER_IDENTITY_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_IDENTITY"
DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL_REFERENCE"
DELIVERY_RECEIVER_CREDENTIAL_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL"
DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY_REFERENCE"
DELIVERY_RECEIVER_ACK_KEY_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY"
DELIVERY_RECEIVER_TENANTS_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_TENANTS"
DELIVERY_RECEIVER_TIMEOUT_ENV = "MEDIA_DELIVERY_DEV_RECEIVER_TIMEOUT_MS"
DELIVERY_DISPATCH_LEASE_ENV = "MEDIA_DELIVERY_DEV_DISPATCH_LEASE_MS"
DELIVERY_ENABLED_ENV = "MEDIA_DELIVERY_DEV_ENABLED"
DELIVERY_RECEIVER_CREDENTIAL_REFERENCE = f"secret:env:{DELIVERY_RECEIVER_CREDENTIAL_ENV}"
DELIVERY_RECEIVER_ACK_KEY_REFERENCE = f"secret:env:{DELIVERY_RECEIVER_ACK_KEY_ENV}"
DELIVERY_RECEIVER_ENV_DEFAULTS = {
    DELIVERY_ENABLED_ENV: "false",
    DELIVERY_RECEIVER_URL_ENV: "",
    DELIVERY_RECEIVER_IDENTITY_ENV: "",
    DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV: DELIVERY_RECEIVER_CREDENTIAL_REFERENCE,
    DELIVERY_RECEIVER_CREDENTIAL_ENV: "",
    DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV: DELIVERY_RECEIVER_ACK_KEY_REFERENCE,
    DELIVERY_RECEIVER_ACK_KEY_ENV: "",
    DELIVERY_RECEIVER_TENANTS_ENV: "",
    DELIVERY_RECEIVER_TIMEOUT_ENV: "15000",
    DELIVERY_DISPATCH_LEASE_ENV: "300000",
}
DELIVERY_RECEIVER_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\Z")
DELIVERY_RECEIVER_SECRET = re.compile(r"[A-Za-z0-9._~+/=-]{1,4096}\Z")
LOCAL_MEDIA_S3_ENDPOINT = "http://minio:9000"
LOCAL_MEDIA_S3_PREFIX = "media-runtime"
PROJECT_PREFIX = "media-local-"
REALM = "ghatana-media"
_port_offset = os.environ.get("MEDIA_LOCAL_DEV_PORT_OFFSET", "0")
if not re.fullmatch(r"0|[1-9][0-9]{0,4}", _port_offset) or int(_port_offset) > 40000:
    raise ValueError("MEDIA_LOCAL_DEV_PORT_OFFSET must be an integer from 0 to 40000")
PORT_OFFSET = int(_port_offset)
MEDIA_PORT = 18090 + PORT_OFFSET
KEYCLOAK_PORT = 18180 + PORT_OFFSET
SHARED_PORT = 18443 + PORT_OFFSET
S3_PORT = 19000 + PORT_OFFSET
MEDIA_ORIGIN = f"http://127.0.0.1:{MEDIA_PORT}"
KEYCLOAK_ORIGIN = f"http://127.0.0.1:{KEYCLOAK_PORT}"
SHARED_ORIGIN = f"https://127.0.0.1:{SHARED_PORT}"
S3_ORIGIN = f"http://127.0.0.1:{S3_PORT}"
LOCAL_PORT_ENV = {
    "MEDIA_LOCAL_MEDIA_PORT": MEDIA_PORT,
    "MEDIA_LOCAL_KEYCLOAK_PORT": KEYCLOAK_PORT,
    "MEDIA_LOCAL_SHARED_PORT": SHARED_PORT,
    "MEDIA_LOCAL_S3_PORT": S3_PORT,
}
ISSUER = KEYCLOAK_ORIGIN + "/realms/ghatana-media"
AUDIENCE = "ghatana-media"
WORKLOAD_AUDIENCE = "ghatana-media-workloads"
WORKLOAD_CLIENT = "media-job-worker"
WORKLOAD_ROLE = "media:job:execute"
WORKSPACE_PURPOSE = "workspace-membership"
WORKLOAD_PURPOSE = "media-job-worker"
LIFECYCLE_SUBSCRIBER_CLIENT = "media-lifecycle-subscriber"
LICENSE_REGISTRAR_CLIENT = "media-license-source-registrar"
LICENSE_REGISTRAR_ROLE = "media:source-rights:dev:license-register"
LICENSE_REGISTRAR_PURPOSE = "media-license-source-registrar"
PRODUCT_LICENSE_REGISTRAR_CLIENT = "media-license-registrar"
PRODUCT_LICENSE_REGISTRAR_ROLE = "media:source-rights:license-register"
PRODUCT_LICENSE_REVOKE_ROLE = "media:source-rights:license-revoke"
PRODUCT_LICENSE_REGISTRAR_ROLES = {
    PRODUCT_LICENSE_REGISTRAR_ROLE,
    PRODUCT_LICENSE_REVOKE_ROLE,
}
PRODUCT_LICENSE_REGISTRAR_PURPOSE = "media-license-registrar"
DOCUMENT_INTELLIGENCE_CLIENT = "media-document-intelligence"
DOCUMENT_INTELLIGENCE_AUDIENCE = "ghatana-document-intelligence"
DOCUMENT_INTELLIGENCE_PURPOSE = "document-intelligence-parse"
DOCUMENT_INTELLIGENCE_CATALOG_ROLE = "media:document-intelligence:catalog:read"
DOCUMENT_INTELLIGENCE_PARSE_ROLE = "media:document-intelligence:parse"
DOCUMENT_INTELLIGENCE_ROLES = {
    DOCUMENT_INTELLIGENCE_CATALOG_ROLE,
    DOCUMENT_INTELLIGENCE_PARSE_ROLE,
}
DOCUMENT_INTELLIGENCE_MODEL_CACHE = pathlib.Path.home() / ".local/share/ghatana-media-di-models"
LICENSE_INGESTER_CLIENT = "media-licensed-source-ingester"
LICENSE_INGESTER_PURPOSE = "workspace-membership"
LICENSE_INGESTER_ROLES = [
    "media:project:dev:create",
    "media:project:dev:read",
    "media:project:dev:write",
    "media:artifact:create",
    "media:artifact:read",
    "media:artifact:write",
]
LICENSE_INGESTER_SCOPES = [
    "media.operation-slice.list-projects.v1",
    "media.operation-slice.create-project.v1",
    "media.operation-slice.begin-upload.v1",
    "media.operation-slice.append-upload-chunk.v1",
    "media.operation-slice.complete-upload.v1",
    "media.operation.artifact.derive.v1",
    "media.operation.project-timeline.read.v1",
    "media.operation.project-timeline.write.v1",
]
LIFECYCLE_SUBSCRIBER_SCOPES = [
    "media.operation.lifecycle-events.checkpoint.ack.v1",
    "media.operation.lifecycle-events.checkpoint.read.v1",
    "media.operation.lifecycle-events.projection.apply.v1",
    "media.operation.lifecycle-events.read.v1",
]
PROVISIONER_ROLE = "auth_gateway_workspace_provisioner"
MAX_LIFETIME_SECONDS = 3600

TEST_SELECTORS = {
    "j06-installed": "com.ghatana.media.integration.MediaDevInstalledGroundedAnswerIT",
    "vision-di-installed-bbb": "com.ghatana.media.integration.MediaDevInstalledBbbSceneTextIT",
    "j23-faults": "com.ghatana.media.integration.MediaDevExplorerOfflineReconnectLiveIT",
    "j23-installed": "com.ghatana.media.integration.MediaDevInstalledOfflineEditIT",
    "j23-clip-installed": "com.ghatana.media.integration.MediaDevInstalledOfflineClipIT",
    "first-use": "com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT",
    "first-use-soak": "com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT",
    "first-use-soak-smoke": "com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT",
    "first-use-soak-setup": "com.ghatana.media.integration.MediaDevOidcFirstUseJourneyIT",
    "j07": "com.ghatana.media.integration.MediaDevExplorerAudioRestorationLiveIT",
    "j07-faults": "com.ghatana.media.integration.MediaDevAudioRestorationFaultIT",
    "j08-faults": "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
    "j08-browser": "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
    "j17": "com.ghatana.media.integration.MediaDevExplorerMasterLiveIT",
    "j17-faults": "com.ghatana.media.integration.MediaDevMasterIT",
    "j07-licensed": "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
    "j17-licensed": "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
    "j18-licensed-rights": "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
    "j08-licensed": "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
    "j10-licensed": "com.ghatana.media.integration.MediaDevLicensedAudioJourneyIT",
    "j19-licensed": "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
    "j19-faults": "com.ghatana.media.integration.MediaDevQualityOptimizationIT",
    "j12": "com.ghatana.media.integration.MediaDevExplorerAnimationLiveIT",
    "j13": "com.ghatana.media.integration.MediaDevExplorerRigLiveIT",
    "source-rights": "com.ghatana.media.integration.MediaDevSourceRightsProvisioningIT",
    "events": "com.ghatana.media.launcher.MediaNativeLifecycleSubscriberLostAckIT",
    "workload-delegation": "com.ghatana.media.launcher.MediaWorkloadDelegationAuthorityRestartIT",
    "job-recovery": "com.ghatana.media.integration.MediaDevIssuerHeadlessRestartIT",
    "timeline-restart": "com.ghatana.media.integration.MediaDevProjectTimelineRestartIT",
    "verified-license-ingestion": "com.ghatana.media.integration.MediaProductVerifiedLicenseIngestionIT",
    "j18-canonical": "com.ghatana.media.integration.MediaDevIssuerHeadlessRestartIT",
    "j18-preparation-readback": "com.ghatana.media.integration.MediaStudioJ18PreparationIT",
    "dubbing-stale-alignment": "com.ghatana.media.production.dubbing.DubbingOrchestratorTest",
    "http-contract-parity": "com.ghatana.media.launcher.MediaHttpContractParityTest",
    "http-declared-route-parity": "com.ghatana.media.launcher.MediaHttpDeclaredRouteParityTest",
    "verified-license-ingestion-unit": "com.ghatana.media.launcher.MediaVerifiedLicenseIngestionTest",
    "verified-license-catalog": "com.ghatana.media.launcher.MediaDevVerifiedLicenseCatalogTest",
    "postgres-consent-authority": "com.ghatana.media.provider.aws.PostgresqlMediaConsentAuthorityTest",
    "postgres-source-authorization": "com.ghatana.media.provider.aws.PostgresqlMediaSourceAuthorizationAuthorityTest",
    "storyboard-http": "com.ghatana.media.launcher.MediaDevProjectTimelineHttpTest",
    "storyboard-planner": "com.ghatana.media.production.timeline.StoryboardPlannerTest",
    "postgres-storyboard-authority": "com.ghatana.media.provider.aws.PostgresqlStoryboardPlanAuthorityTest",
    "storyboard-render": "com.ghatana.media.integration.MediaDevStoryboardFaultIT",
    "storyboard-render-binding": "com.ghatana.media.launcher.MediaDevProjectRenderHttpTest",
    "timeline-contracts": "com.ghatana.media.runtime.MediaProjectTimelineContractsTest",
    "verified-license-provenance-bounds": "com.ghatana.media.runtime.MediaRightsConsentAuthorityTest",
    "vision-di-ocr-only": "com.ghatana.audio.video.vision.grpc.ProductionVisionGrpcServiceOcrOnlyTest",
    "vision-di-runtime-factory": "com.ghatana.audio.video.vision.grpc.VisionGrpcServerRuntimePortFactoryTest",
    "vision-di-grpc-contract": "com.ghatana.audio.video.vision.grpc.VisionGrpcServiceInProcessIntegrationTest",
    "vision-di-launcher-grounded": "com.ghatana.media.launcher.MediaDevGroundedAnswerTest",
}
TEST_SELECTOR_MODULES = {
    "http-contract-parity": "launcher",
    "http-declared-route-parity": "launcher",
    "verified-license-ingestion-unit": "launcher",
    "verified-license-catalog": "launcher",
    "verified-license-provenance-bounds": "runtime-contracts",
    "postgres-consent-authority": "providers:aws-postgresql",
    "postgres-source-authorization": "providers:aws-postgresql",
    "storyboard-http": "launcher",
    "storyboard-planner": "modules:production:timeline",
    "postgres-storyboard-authority": "providers:aws-postgresql",
    "storyboard-render": "integration-tests",
    "storyboard-render-binding": "launcher",
    "timeline-contracts": "runtime-contracts",
    "vision-di-ocr-only": "modules:vision:vision-service",
    "vision-di-runtime-factory": "modules:vision:vision-service",
    "vision-di-grpc-contract": "modules:vision:vision-service",
    "vision-di-launcher-grounded": "launcher",
}
VISION_DI_CLIENT_TEST_SELECTORS = {"vision-di-launcher-grounded"}
VISION_DI_FOCUSED_SELECTORS = {
    "vision-di-ocr-only", "vision-di-runtime-factory", "vision-di-grpc-contract",
    "vision-di-launcher-grounded",
}
FULL_COMPOSITE_TEST_SELECTORS = {
    "dubbing-stale-alignment", "postgres-consent-authority", "postgres-source-authorization",
    "postgres-storyboard-authority", "storyboard-render",
    "storyboard-planner", "j07-licensed", "j07-faults", "j08-licensed", "j08-browser", "j10-licensed", "j17-licensed",
    "j08-faults",
    "j18-licensed-rights",
    "j17-faults",
    "j19-licensed", "j19-faults", "j23-installed",
}
LICENSED_SOURCE_TEST_SELECTORS = {"j07-licensed", "j08-licensed", "j08-browser", "j08-faults", "j10-licensed", "j17-licensed",
                                  "j18-licensed-rights", "j19-licensed", "j19-faults"}
PRODUCT_LICENSE_TEST_SELECTORS = {"j07-licensed", "j17-licensed", "j19-licensed", "j19-faults"}
TEST_SELECTOR_METHODS = {
    "first-use": "keycloakSignInCreatesProjectAndResumableUploadResumesAfterLauncherRestartWithFaultSuite",
    "first-use-soak": "pkceSessionRenewsForTwentyFourHoursAcrossMidpointLauncherRestart",
    "first-use-soak-smoke": "pkceSessionRenewsAcrossShortSmokeSoakAndMidpointLauncherRestart",
    "first-use-soak-setup": "oneHourPkceTokenCanCreateAProjectBeforeExpiry",
    "j07-licensed": "kenneyCc0J07RestorationUsesExactLicenseRegistrationAndSurvivesRestart",
    "j07-faults": "faultsLeaveExactlyTheRightRegistrationsAndNeverRunTheEngineWhenRefused",
    "j08-faults": "licensedBbbRestorationFaultsFailClosedAndRecoverAcrossRestartAndKilledFfmpeg",
    "j08-browser": "licensedBbbExplorerComparisonReadsBackAfterRestartAndDeniesAfterRegistrarRevocation",
    "j08-licensed": "licensedBbbRestorationUsesNoiseBlurColorSourceAndMeasuresAgainstIndependentReference",
    "j10-licensed": "blenderCcByJ10ReferenceScenePreservesExactLicenseLineageAcrossRestart",
    "j17-licensed": "kenneyCc0J17MasteringUsesExactLicenseRegistrationsAndSurvivesRestart",
    "j18-licensed-rights": "j18LicensedCandidatesRegisterExactProcessingRightsAndSurviveRestart",
    "j17-faults": "realLauncherMastersOriginalStemsToTheTargetAndSurvivesTheFaultSuite",
    "j19-licensed": "licensedBigBuckBunnySearchUsesFrozenBoundsAndReplaysFromPostgresAndS3",
    "j19-faults": "licensedBbbSearchAbstainsAndRecoversAfterCancellationAndKilledEncode",
    "job-recovery": "ownerIssuedDevIdentityCompletesAndReadsBackUploadAndTranscodeAcrossRestart",
    "timeline-restart": "ownerProjectTimelineCanBeReopenedAfterLauncherRestart",
    "verified-license-ingestion":
        "exactLicensedUploadAutomaticallyRegistersPostgresqlRightsAndReplaysAfterRestart",
    "j18-canonical": "canonicalJ18RenderPublishesAndReplaysAcrossLauncherRestart",
    "j18-preparation-readback": "licensedUploadRegistersExactProcessingRightsButTimelineAttachFailsClosedWithoutPolicy",
    "dubbing-stale-alignment": "alignmentResultBoundToPriorSourceVersionCannotExposeDubbedAudio",
    "storyboard-render-binding": "testOnlyProjectRenderAuthorityExecutesStoryboardPlanAndDenialHasNoEffects",
    "storyboard-render": "persistedScenePlanRendersFromPostgresAfterLauncherRestart",
    "postgres-source-authorization": "licensedSourceRegistrationCanonicalizesSubMillisecondExpiryAndReadsBackExactStoredBinding",
    "vision-di-launcher-grounded": "missingDocumentIntelligenceIsTypedUnavailableEvenWhenPartialIsAllowed",
}
TEST_SELECTOR_TIMEOUT_SECONDS = {
    "first-use-soak": 26 * 60 * 60,
    "timeline-restart": 30 * 60,
}
SOAK_TEST_SELECTORS = {"first-use-soak", "first-use-soak-smoke", "first-use-soak-setup"}
JOURNEY_SELECTOR_PATTERN = re.compile(r"J-(?:0[1-9]|[12][0-9]|30)\Z")
JOURNEY_TEST_FILTER_PATTERN = re.compile(
    r"(com\.ghatana\.media\.(?:integration|launcher)\.[A-Za-z_$][A-Za-z0-9_$]*)"
    r"(?:\.([A-Za-z_$][A-Za-z0-9_$]*))?\Z")

OWNER_SCOPES = [
    "media.operation-slice.list-projects.v1",
    "media.operation-slice.create-project.v1",
    "media.operation-slice.begin-upload.v1",
    "media.operation-slice.append-upload-chunk.v1",
    "media.operation-slice.complete-upload.v1",
    "media.operation-slice.submit-job.v1",
    "media.operation.job.submit.v1",
    "media.operation.project-timeline.read.v1",
    "media.operation.project-timeline.write.v1",
    "media.operation.artifact.derive.v1",
    "media.operation.multimodal-analysis.v1",
]
VISION_OWNER_SCOPES = [*OWNER_SCOPES, "media.operation.vision-analysis.v1"]
PRE_MULTIMODAL_OWNER_SCOPES = [
    scope for scope in OWNER_SCOPES if scope != "media.operation.multimodal-analysis.v1"
]
LEGACY_OWNER_SCOPES = [
    scope for scope in OWNER_SCOPES
    if scope not in {"media.operation.job.submit.v1", "media.operation.multimodal-analysis.v1"}
]

OWNER_REALM_ROLES = [
    "media:project:dev:create",
    "media:project:dev:read",
    "media:project:dev:write",
    "media:artifact:create",
    "media:artifact:read",
    "media:artifact:write",
    "media:job:create",
    "media:job:read",
    "media:job:cancel",
    "media:source-rights:dev:provision",
]

class StackError(RuntimeError):
    pass


@contextlib.contextmanager
def _private_umask():
    previous = os.umask(0o077)
    try:
        yield
    finally:
        os.umask(previous)


def default_state_dir() -> pathlib.Path:
    return pathlib.Path(os.environ.get(
        "MEDIA_LOCAL_DEV_HOME",
        pathlib.Path.home() / ".local/share/ghatana-media-local-dev",
    )).expanduser().absolute()


def _write_private(path: pathlib.Path, data: bytes | str, mode: int = 0o600, *, exclusive: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(path.parent, 0o700)
    if path.is_symlink():
        raise StackError("private target file may not be a symbolic link")
    if not exclusive:
        fd, temp_name = tempfile.mkstemp(prefix=".private-", dir=path.parent)
        temp_path = pathlib.Path(temp_name)
    else:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode)
        temp_path = path
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data.encode("utf-8") if isinstance(data, str) else data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temp_path, mode)
        if not exclusive:
            os.replace(temp_path, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.close(fd)
        if not exclusive:
            temp_path.unlink(missing_ok=True)
        raise


def _read_private(path: pathlib.Path, *, max_bytes: int = 1_000_000) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise StackError("private target input is missing or unsafe")
    st = path.stat(follow_symlinks=False)
    if st.st_size > max_bytes or st.st_mode & 0o077:
        raise StackError("private target input permissions or size are unsafe")
    return path.read_bytes()


def _load_json(path: pathlib.Path) -> dict:
    try:
        value = json.loads(_read_private(path).decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise StackError("private target metadata is invalid") from exc
    if not isinstance(value, dict):
        raise StackError("private target metadata is invalid")
    return value


def _docker_failure_category(stderr: bytes) -> str | None:
    # Compose diagnostics may contain interpolated credentials. Return only fixed labels.
    message = stderr.lower()
    categories = (
        (b"no space left on device", "disk capacity exhausted"),
        (b"port is already allocated", "published port already allocated"),
        (b"address already in use", "address already in use"),
        (b"bind source path does not exist", "bind source missing"),
        (b"mounts denied", "host mount denied"),
        (b"permission denied", "permission denied"),
        (b"manifest unknown", "image manifest unavailable"),
        (b"pull access denied", "image pull denied"),
        (b"context deadline exceeded", "daemon deadline exceeded"),
        (b"i/o timeout", "I/O timeout"),
        (b"connection refused", "connection refused"),
        (b"failed to create shim task", "container runtime task creation failed"),
        (b"failed to start", "container startup failed"),
    )
    return next((label for marker, label in categories if marker in message), None)


def _run(args: list[str], *, cwd: pathlib.Path | None = None, env: dict | None = None,
         input_bytes: bytes | None = None, timeout: int = 120, check: bool = True,
         capture: bool = True) -> subprocess.CompletedProcess:
    try:
        result = subprocess.run(
            args, cwd=cwd, env=env, input=input_bytes,
            stdout=subprocess.PIPE if capture else None,
            stderr=subprocess.PIPE if capture else None,
            timeout=timeout, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise StackError(f"command unavailable or timed out: {pathlib.Path(args[0]).name}") from exc
    if check and result.returncode != 0:
        # External diagnostics can contain host paths or secret-bearing Compose values.
        command = pathlib.Path(args[0]).name
        category = _docker_failure_category(result.stderr or b"") if command == "docker" else None
        detail = f" ({category})" if category else ""
        raise StackError(f"{command} failed with exit {result.returncode}{detail}")
    return result


def _docker_context_endpoint() -> str:
    shown = _run(["docker", "context", "show"], timeout=15).stdout.decode().strip()
    if not shown or "\n" in shown:
        raise StackError("Docker context is not a single named local context")
    raw = _run(["docker", "context", "inspect", shown], timeout=15).stdout
    try:
        endpoint = json.loads(raw)[0]["Endpoints"]["docker"]["Host"]
    except (ValueError, KeyError, IndexError, TypeError) as exc:
        raise StackError("Docker context endpoint could not be verified") from exc
    if not isinstance(endpoint, str) or not endpoint.startswith(("unix://", "npipe://")):
        raise StackError("remote Docker contexts are refused")
    return endpoint


def _check_port_binding(target: dict, env: dict[str, str]) -> None:
    # Existing targets predate port offsets and are bound to the default ports.
    offset = target.get("localPortOffset", 0)
    if type(offset) is not int or offset != PORT_OFFSET:
        raise StackError("local port offset differs from the initialized target")
    for name, port in LOCAL_PORT_ENV.items():
        if env.get(name, str(port) if offset == 0 else "") != str(port):
            raise StackError("local port configuration differs from the initialized target")
    if env.get("WORKSPACE_OIDC_ISSUER", ISSUER if offset == 0 else "") != ISSUER:
        raise StackError("local OIDC issuer differs from the initialized target")


def _endpoint_certificate_uri() -> str:
    # The Shared v1 binding signs the database leaf fingerprint. Embed the
    # isolated endpoint identity in that leaf so it is covered by the same signature.
    digest = hashlib.sha256(ISSUER.encode()).hexdigest()
    return f"urn:ghatana:media-local:oidc-sha256:{digest}:port-offset:{PORT_OFFSET}"


def _check_certificate_port_binding(state: pathlib.Path, target: dict) -> None:
    cert = state / "certs/db.crt"
    names = _openssl(["x509", "-in", str(cert), "-noout", "-ext", "subjectAltName"]).decode()
    bindings = re.findall(r"URI:(urn:ghatana:media-local:oidc-sha256:[^,\s]+)", names)
    if bindings != ([_endpoint_certificate_uri()] if PORT_OFFSET else []):
        raise StackError("database certificate does not bind the local OIDC endpoint")
    if not target.get("targetBindingRef"):
        return
    payload = _read_private(state / "shared-bootstrap/target-binding.json")
    public = state / "shared-bootstrap/deployer-public-key.pem"
    public_der = _openssl(["pkey", "-pubin", "-in", str(public), "-outform", "DER"])
    public_hash = hashlib.sha256(public_der).hexdigest()
    der = _openssl(["x509", "-in", str(cert), "-outform", "DER"])
    try:
        binding = json.loads(payload)
    except ValueError as exc:
        raise StackError("signed target binding is invalid") from exc
    if (target.get("targetBindingRef") != "sha256:" + hashlib.sha256(payload).hexdigest()
            or target.get("deployerPublicKeySha256") not in (public_hash, "sha256:" + public_hash)
            or binding.get("leafCertificateSha256") != hashlib.sha256(der).hexdigest()
            or binding.get("serverSystemIdentifier") != target.get("databaseSystemIdentifier")):
        raise StackError("signed target endpoint binding changed")
    _run(["openssl", "pkeyutl", "-verify", "-rawin", "-pubin", "-inkey", str(public),
          "-sigfile", str(state / "shared-bootstrap/target-binding.sig"),
          "-in", str(state / "shared-bootstrap/target-binding.json")], timeout=15)


def _check_execution_target(state: pathlib.Path, shared_root: pathlib.Path, *, pin: bool = False) -> None:
    """Bind existing target state to the local daemon that owns its database."""
    target = _load_json(state / "target.json")
    env = _env_values(state)
    _check_port_binding(target, env)
    if target.get("targetBindingRef"):
        _check_certificate_port_binding(state, target)
    if (state.resolve() != pathlib.Path(env.get("MEDIA_LOCAL_DEV_ROOT", "")).resolve()
            or target.get("mediaRoot") != str(MEDIA_ROOT)
            or target.get("sharedRoot") != str(shared_root.resolve())
            or env.get("MEDIA_ROOT") != str(MEDIA_ROOT)
            or not target.get("composeProject") or target["composeProject"] != env.get("COMPOSE_PROJECT_NAME")):
        raise StackError("Media checkout, state directory or Compose project differs from the selected target")
    if os.environ.get("DOCKER_HOST"):
        raise StackError("select the local Docker context without a DOCKER_HOST override")
    endpoint = _docker_context_endpoint()
    daemon = _run(["docker", "info", "--format", "{{.ID}}"], timeout=20).stdout.decode().strip()
    if not daemon or any(c.isspace() for c in daemon):
        raise StackError("Docker daemon identity unavailable")
    binding = {"endpoint": endpoint, "daemonId": daemon}
    if "dockerBinding" in target:
        if target["dockerBinding"] != binding:
            raise StackError("Docker daemon or endpoint changed from the selected target")
        return
    # Do not adopt an arbitrary local daemon when upgrading a recovered target.
    if target.get("databaseSystemIdentifier"):
        if _database_identity(state, shared_root) != target["databaseSystemIdentifier"]:
            raise StackError("Docker database does not match the recovered target")
    elif target.get("targetBindingRef"):
        raise StackError("bound target lacks its database identity")
    if pin:
        target["dockerBinding"] = binding
        _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")


def _compose_args(state: pathlib.Path, shared_root: pathlib.Path, *,
                  owner_policy_snapshot: bool = False,
                  source_rights_allowlist: bool = False) -> list[str]:
    _check_port_binding(_load_json(state / "target.json"), _env_values(state))
    # Render profiles reserve disk space beyond the small /tmp tmpfs. Keep each
    # target's scratch on its private host filesystem and owned by the Media UID.
    render_work = state / "render-work"
    render_work.mkdir(mode=0o700, exist_ok=True)
    info = render_work.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise StackError("private Media render scratch must be an owner-only directory")
    shared_compose = shared_root / "shared-services/auth-gateway/docker-compose.yml"
    if not shared_compose.is_file():
        raise StackError("Shared Auth Gateway Compose file is missing")
    args = [
        "docker", "compose", "--project-directory", str(shared_compose.parent),
        "--env-file", str(state / ".env"),
        "-f", str(shared_compose), "-f", str(COMPOSE_FILE),
        "-p", _load_json(state / "target.json")["composeProject"],
    ]
    selection = state / "runtime-candidate.env"
    if selection.is_file():
        args[args.index("-f"):args.index("-f")] = ["--env-file", str(selection)]
    if _private_ack_configuration(state) is not None:
        args[args.index("-p"):args.index("-p")] = ["-f", str(COMPOSE_FILE.with_name("compose.private-ack.yml"))]
    if owner_policy_snapshot:
        if not OWNER_POLICY_COMPOSE_FILE.is_file():
            raise StackError("owner policy snapshot Compose override is unavailable")
        project_index = args.index("-p")
        args[project_index:project_index] = ["-f", str(OWNER_POLICY_COMPOSE_FILE)]
    if source_rights_allowlist:
        if not SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE.is_file():
            raise StackError("source-rights target allowlist Compose override is unavailable")
        project_index = args.index("-p")
        args[project_index:project_index] = ["-f", str(SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE)]
    speech = _speech_grpc_override(state, _env_values(state))
    project_index = args.index("-p")
    args[project_index:project_index] = speech
    tiny = _whisper_tiny_overrides(state) + _whisper_small_overrides(state)
    if tiny:
        # Keep the selected Whisper overlay last so its binary wins over
        # the grounded profile.
        args += tiny
    return args


def _whisper_small_overrides(state: pathlib.Path, *, require_selected: bool = True) -> list[str]:
    """Verify the target-bound Small candidate, optionally for an isolated test."""
    env = _env_values(state)
    root = env.get("MEDIA_WHISPER_SMALL_ROOT")
    if root is None and require_selected:
        return []
    expected = state.resolve() / "whisper-small"
    if (env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve()) or root not in (None, str(expected))
            or expected.is_symlink() or (require_selected and env.get("MEDIA_WHISPER_TINY_ROOT") is not None)):
        raise StackError("Small requires its exclusive selected private target bundle")
    import whisper_tiny
    try:
        args, _ = whisper_tiny.verified_overlay(expected, "small")
        return args
    except (OSError, ValueError, KeyError, TypeError) as failure:
        raise StackError("the selected private Small bundle failed verification") from failure


def _whisper_tiny_overrides(state: pathlib.Path, *, require_selected: bool = True) -> list[str]:
    """Installed services require opt-in. Isolated tests can verify the same private bundle offline."""
    env = _env_values(state)
    root = env.get("MEDIA_WHISPER_TINY_ROOT")
    if root is not None and env.get("MEDIA_WHISPER_SMALL_ROOT") is not None:
        raise StackError("select only one Whisper DEV candidate")
    if root is None and require_selected:
        return []
    expected = state.resolve() / "whisper-tiny"
    if (env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve()) or root not in (None, str(expected))
            or expected.is_symlink()):
        raise StackError("Tiny requires the selected private target bundle")
    import whisper_tiny
    try:
        args, _ = whisper_tiny.verified_overlay(expected)
        return args
    except (OSError, ValueError, KeyError, TypeError) as failure:
        raise StackError("the selected private Tiny bundle failed verification") from failure


def _private_ack_configuration(state: pathlib.Path) -> dict | None:
    """Validate the target-bound receiver provision before including its Compose service."""
    root = state / "private-ack"
    marker = root / "config.json"
    if not marker.exists():
        if root.is_symlink():
            raise StackError("private receiver directory must not be a symlink")
        return None
    info = root.lstat()
    if root.is_symlink() or not root.is_dir() or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise StackError("private receiver directory is not owner-only")
    config = _load_json(marker)
    target = _load_json(state / "target.json")
    env = _env_values(state)
    identity = "media-dev-ack-" + hashlib.sha256(target["id"].encode()).hexdigest()[:16]
    expected = {
        DELIVERY_ENABLED_ENV: "true",
        DELIVERY_RECEIVER_URL_ENV: "http://127.0.0.1:18922",
        DELIVERY_RECEIVER_IDENTITY_ENV: identity,
        DELIVERY_RECEIVER_TENANTS_ENV: target["tenant"],
    }
    if (config != {"schema": "media.dev.private-ack.v1", "targetId": target["id"],
                   "tenant": target["tenant"], "identity": identity}
            or any(env.get(key) != value for key, value in expected.items())
            or _read_private(root / "upload-credential").decode() != env.get(DELIVERY_RECEIVER_CREDENTIAL_ENV)
            or _read_private(root / "ack-signing-key").decode() != env.get(DELIVERY_RECEIVER_ACK_KEY_ENV)):
        raise StackError("private receiver configuration does not match this target")
    _validate_delivery_receiver_configuration(env)
    data = root / "data"
    info = data.lstat()
    if data.is_symlink() or not data.is_dir() or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise StackError("private receiver storage is not owner-only")
    return config


def _compose(state: pathlib.Path, shared_root: pathlib.Path, args: list[str], *,
             input_bytes: bytes | None = None, timeout: int = 600, check: bool = True,
             capture: bool = True) -> subprocess.CompletedProcess:
    return _run(_compose_args(state, shared_root) + args, cwd=MEDIA_ROOT,
                input_bytes=input_bytes, timeout=timeout, check=check, capture=capture,
                env=_compose_process_environment())


def _compose_process_environment() -> dict[str, str]:
    # Generated target subjects and source-license workload token endpoints
    # are the authority for Compose interpolation. Docker Compose otherwise lets
    # a caller's environment override the private target .env file, replace a
    # pinned OIDC subject, or redirect a client-secret POST to another HTTPS URL.
    env = os.environ.copy()
    for name in (
        "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT",
        "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL",
        "MEDIA_DEV_LICENSE_INPUT_SUBJECT",
        "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL",
        "MEDIA_LICENSE_REGISTRAR_SUBJECT",
        "MEDIA_LICENSE_REGISTRAR_TOKEN_URL",
        "MEDIA_POLICY_SNAPSHOT_HOST_PATH",
        "MEDIA_POLICY_SNAPSHOT_SHA256",
        "MEDIA_WHISPER_TINY_ROOT", "MEDIA_WHISPER_SMALL_ROOT",
        "MEDIA_DEV_QWEN_CPU_PROFILE",
        "MEDIA_DEV_QWEN_MEMORY_LIMIT",
        "GROUNDED_ROOT", "GROUNDED_IMAGE", "DINO_DEV_ROOT", "DINO_DEV_IMAGE", "DINO_DEV_TARGET",
        "MEDIA_RUNTIME_CANDIDATE",
    ):
        env.pop(name, None)
    # Receiver identity and credentials are provisioned only in this target's
    # owner-only .env. An inherited shell value must never redirect a delivery
    # or replace its protected receiver secrets.
    for name in list(env):
        if name in DELIVERY_RECEIVER_ENV_DEFAULTS or name in LOCAL_PORT_ENV or name.startswith(("MEDIA_CAPTURE_GRPC_", "MEDIA_CAPTURE_SOURCE_", "MEDIA_DEV_SPEECH_GRPC_", "MEDIA_DOCUMENT_INTELLIGENCE_", "DOCUMENT_INTELLIGENCE_")) or name in {
                "MEDIA_ROOT", "MEDIA_LOCAL_DEV_ROOT", "COMPOSE_PROJECT_NAME"}:
            env.pop(name, None)
    return env


def _compose_config_for_port_preflight(state: pathlib.Path, shared_root: pathlib.Path) -> subprocess.CompletedProcess:
    # Compose requires this value even for `config`, but an existing target may
    # predate the automatically provisioned registrar. Port discovery does not
    # start a service or use the subject as authority, so provide an explicitly
    # non-authoritative placeholder only to this read-only config operation.
    # `up_target` provisions and pins the real subject before launching Media.
    env = _compose_process_environment()
    env["MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"] = "preflight-only-unresolved"
    env["MEDIA_LICENSE_REGISTRAR_SUBJECT"] = "preflight-only-unresolved"
    return _run(_compose_args(state, shared_root) + ["config", "--format", "json"],
                cwd=MEDIA_ROOT, timeout=30, env=env)


def _env_values(state: pathlib.Path) -> dict[str, str]:
    values = {}
    for line in _read_private(state / ".env").decode().splitlines():
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep or not re.fullmatch(r"[A-Z0-9_]+", key):
            raise StackError("private Compose environment is invalid")
        if key.startswith(("MEDIA_CAPTURE_GRPC_", "MEDIA_CAPTURE_SOURCE_", "MEDIA_DEV_SPEECH_GRPC_")) and key in values:
            raise StackError("duplicate capture setting")
        values[key] = value
    return values


def _save_env(state: pathlib.Path, values: dict[str, str], *, exclusive: bool = False) -> None:
    text = "".join(f"{key}={value}\n" for key, value in sorted(values.items()))
    _write_private(state / ".env", text, 0o600, exclusive=exclusive)


def _ensure_delivery_receiver_env_defaults(env: dict[str, str]) -> bool:
    """Add optional J-22 defaults without replacing an operator's private config."""
    changed = False
    for key, value in DELIVERY_RECEIVER_ENV_DEFAULTS.items():
        if key not in env:
            env[key] = value
            changed = True
    return changed


def _validate_delivery_receiver_configuration(env: dict[str, str]) -> bool:
    """Validate only an explicitly enabled HTTP receiver; absent J-22 config is inert."""
    enabled = env.get(DELIVERY_ENABLED_ENV, "false")
    if enabled not in ("true", "false"):
        raise StackError(f"{DELIVERY_ENABLED_ENV} must be exactly true or false")
    url = env.get(DELIVERY_RECEIVER_URL_ENV, "")
    if enabled != "true" or not url:
        return False

    if (url != url.strip() or "$" in url
            or any(ord(character) < 0x20 or ord(character) == 0x7f for character in url)):
        raise StackError(f"{DELIVERY_RECEIVER_URL_ENV} contains unsafe whitespace or characters")
    try:
        parsed = urllib.parse.urlsplit(url)
        host = parsed.hostname
        port = parsed.port
        address = ipaddress.ip_address(host) if host and "%" not in host else None
    except ValueError as exc:
        raise StackError(f"{DELIVERY_RECEIVER_URL_ENV} must be a bare loopback HTTP origin") from exc
    if (parsed.scheme != "http" or host is None or port is None or not 1 <= port <= 65535
            or parsed.username is not None or parsed.password is not None
            or parsed.path not in ("", "/") or parsed.query or parsed.fragment
            or address is None or not address.is_loopback):
        raise StackError(f"{DELIVERY_RECEIVER_URL_ENV} must be a bare loopback HTTP origin")

    identity = env.get(DELIVERY_RECEIVER_IDENTITY_ENV, "")
    if not DELIVERY_RECEIVER_ID.fullmatch(identity):
        raise StackError(f"{DELIVERY_RECEIVER_IDENTITY_ENV} is required and must be a bounded opaque id")
    tenant_text = env.get(DELIVERY_RECEIVER_TENANTS_ENV, "")
    tenants = [tenant.strip() for tenant in tenant_text.split(",")]
    if (not tenant_text or any(not DELIVERY_RECEIVER_ID.fullmatch(tenant) for tenant in tenants)
            or len(set(tenants)) != len(tenants)):
        raise StackError(f"{DELIVERY_RECEIVER_TENANTS_ENV} must list unique bounded tenant ids")

    credential_reference = env.get(DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV, "")
    ack_reference = env.get(DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV, "")
    credential = env.get(DELIVERY_RECEIVER_CREDENTIAL_ENV, "")
    ack_key = env.get(DELIVERY_RECEIVER_ACK_KEY_ENV, "")
    if credential_reference != DELIVERY_RECEIVER_CREDENTIAL_REFERENCE or not DELIVERY_RECEIVER_SECRET.fullmatch(credential):
        raise StackError(f"{DELIVERY_RECEIVER_CREDENTIAL_REFERENCE_ENV} must use its protected local secret reference")
    if (ack_reference != DELIVERY_RECEIVER_ACK_KEY_REFERENCE
            or not DELIVERY_RECEIVER_SECRET.fullmatch(ack_key) or len(ack_key.encode("utf-8")) < 16):
        raise StackError(f"{DELIVERY_RECEIVER_ACK_KEY_REFERENCE_ENV} must use its protected local secret reference")

    for name, minimum, maximum in (
            (DELIVERY_RECEIVER_TIMEOUT_ENV, 200, 120_000),
            (DELIVERY_DISPATCH_LEASE_ENV, 1_000, 300_000)):
        raw = env.get(name, "")
        if not re.fullmatch(r"[0-9]{1,6}", raw) or not minimum <= int(raw) <= maximum:
            raise StackError(f"{name} is out of range")
    return True


def _openssl(args: list[str], *, input_bytes: bytes | None = None) -> bytes:
    return _run(["openssl", *args], input_bytes=input_bytes, timeout=30).stdout


def _check_path_component(path: pathlib.Path) -> None:
    if path.exists() and path.is_symlink():
        raise StackError("target path may not be a symbolic link")
    parent = path.parent
    while parent != parent.parent:
        if parent.exists() and parent.is_symlink():
            raise StackError("target parent may not be a symbolic link")
        parent = parent.parent


def _mapper(name: str, mapper: str, config: dict) -> dict:
    return {
        "name": name,
        "protocol": "openid-connect",
        "protocolMapper": mapper,
        "consentRequired": False,
        "config": {key: str(value).lower() if isinstance(value, bool) else str(value)
                   for key, value in config.items()},
    }


def _workspace_mappers() -> list[dict]:
    return [
        _mapper("workspace-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": WORKSPACE_PURPOSE, "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("workspace-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("workspace-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _worker_mappers() -> list[dict]:
    return [
        _mapper("media-workload-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-workload-audience", "oidc-audience-mapper", {
            "included.custom.audience": WORKLOAD_AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True}),
        _mapper("media-workload-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": WORKLOAD_PURPOSE, "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-workload-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-workload-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-workload-tenantId", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _lifecycle_subscriber_mappers() -> list[dict]:
    return [
        *_workspace_mappers(),
        _mapper("media-lifecycle-subscriber-audience", "oidc-audience-mapper", {
            "included.custom.audience": AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True,
            "userinfo.token.claim": False}),
    ]


def _explorer_mappers() -> list[dict]:
    return [
        *_workspace_mappers(),
        _mapper("media-audience", "oidc-audience-mapper", {
            "included.custom.audience": AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True}),
        _mapper("media-explorer-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _lifecycle_subscriber_client(secret: str) -> dict:
    return {
        "clientId": LIFECYCLE_SUBSCRIBER_CLIENT,
        "name": "Media local lifecycle subscriber",
        "description": "Private lifecycle subscriber identity for the isolated local Media target",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": secret,
        "defaultClientScopes": ["service_account"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _lifecycle_subscriber_mappers(),
    }


def _license_registrar_mappers() -> list[dict]:
    return [
        _mapper("media-license-registrar-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-registrar-tenantId", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-registrar-audience", "oidc-audience-mapper", {
            "included.custom.audience": AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True,
            "userinfo.token.claim": False}),
        _mapper("media-license-registrar-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-registrar-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": LICENSE_REGISTRAR_PURPOSE, "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-registrar-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _license_registrar_client(secret: str) -> dict:
    return {
        "clientId": LICENSE_REGISTRAR_CLIENT,
        "name": "Media verified-license source registrar",
        "description": "Confined workload for exact-version licensed-source PROCESSING registration and revocation",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": secret,
        "defaultClientScopes": ["service_account"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _license_registrar_mappers(),
    }


def _license_ingester_mappers() -> list[dict]:
    return [
        _mapper("media-license-ingester-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-ingester-audience", "oidc-audience-mapper", {
            "included.custom.audience": AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True,
            "userinfo.token.claim": False}),
        _mapper("media-license-ingester-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": LICENSE_INGESTER_PURPOSE, "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-ingester-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-ingester-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-license-ingester-tenantId", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _license_ingester_client(secret: str) -> dict:
    return {
        "clientId": LICENSE_INGESTER_CLIENT,
        "name": "Media public-license source ingester",
        "description": "Local DEV input workload with artifact and project read/write permissions only",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": secret,
        "defaultClientScopes": ["service_account"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _license_ingester_mappers(),
    }


def _product_license_registrar_mappers() -> list[dict]:
    return [
        _mapper("media-product-license-registrar-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-product-license-registrar-tenantId", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-product-license-registrar-audience", "oidc-audience-mapper", {
            "included.custom.audience": AUDIENCE, "id.token.claim": False,
            "access.token.claim": True, "introspection.token.claim": True,
            "userinfo.token.claim": False}),
        _mapper("media-product-license-registrar-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-product-license-registrar-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": PRODUCT_LICENSE_REGISTRAR_PURPOSE,
            "jsonType.label": "String", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-product-license-registrar-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _product_license_registrar_client(secret: str) -> dict:
    return {
        "clientId": PRODUCT_LICENSE_REGISTRAR_CLIENT,
        "name": "Media product verified-license registrar",
        "description": "Confined product upload workload for catalog-scoped PROCESSING authorization",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": secret,
        "defaultClientScopes": ["service_account"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _product_license_registrar_mappers(),
    }


def _document_intelligence_mappers() -> list[dict]:
    return [
        _mapper("media-document-intelligence-tenant-id", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-document-intelligence-tenantId", "oidc-usermodel-attribute-mapper", {
            "user.attribute": "tenant_id", "claim.name": "tenantId", "jsonType.label": "String",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-document-intelligence-audience", "oidc-audience-mapper", {
            "included.custom.audience": DOCUMENT_INTELLIGENCE_AUDIENCE,
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-document-intelligence-realm-roles", "oidc-usermodel-realm-role-mapper", {
            "claim.name": "realm_access.roles", "jsonType.label": "String", "multivalued": True,
            "user.attribute": "foo", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-document-intelligence-purpose", "oidc-hardcoded-claim-mapper", {
            "claim.name": "purpose", "claim.value": DOCUMENT_INTELLIGENCE_PURPOSE,
            "jsonType.label": "String", "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
        _mapper("media-document-intelligence-not-before", "oidc-hardcoded-claim-mapper", {
            "claim.name": "nbf", "claim.value": "1700000000", "jsonType.label": "long",
            "id.token.claim": False, "access.token.claim": True,
            "introspection.token.claim": True, "userinfo.token.claim": False}),
    ]


def _document_intelligence_client(secret: str) -> dict:
    return {
        "clientId": DOCUMENT_INTELLIGENCE_CLIENT,
        "name": "Media Document Intelligence caller",
        "description": "Narrow service identity for the frozen Document Intelligence parse and catalog API",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": secret,
        "defaultClientScopes": ["service_account"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _document_intelligence_mappers(),
    }


def _require_local_pkce_client(client: dict) -> None:
    attributes = client.get("attributes") or {}
    redirect_uris = client.get("redirectUris") or []
    web_origins = client.get("webOrigins") or []
    loopback_redirects = {"http://127.0.0.1:4178/*", "http://localhost:4178/*"}
    loopback_origins = {"http://127.0.0.1:4178", "http://localhost:4178"}
    if (client.get("enabled") is not True
            or client.get("publicClient") is not True
            or client.get("protocol") != "openid-connect"
            or client.get("standardFlowEnabled") is not True
            or client.get("implicitFlowEnabled") is not False
            or client.get("directAccessGrantsEnabled") is not False
            or client.get("serviceAccountsEnabled") is not False
            or client.get("secret") not in (None, "")
            or attributes.get("pkce.code.challenge.method") != "S256"
            or not isinstance(redirect_uris, list)
            or not all(uri in redirect_uris for uri in loopback_redirects)
            or not isinstance(web_origins, list)
            or not all(origin in web_origins for origin in loopback_origins)):
        raise StackError(
            "existing Media Explorer client must be public authorization-code PKCE S256 for loopback port 4178")


def _keycloak_client_field_matches(client: dict, key: str, expected: object) -> bool:
    actual = client.get(key)
    if key == "authorizationServicesEnabled" and key not in client and expected is False:
        actual = False
    return actual == expected


def _generate_realm(state: pathlib.Path, worker_secret: str, lifecycle_subscriber_secret: str,
                    license_registrar_secret: str, license_ingester_secret: str,
                    product_license_registrar_secret: str,
                    document_intelligence_secret: str) -> None:
    base = MEDIA_ROOT / "deploy/keycloak/realm/ghatana-media-realm.json"
    realm = json.loads(base.read_text(encoding="utf-8"))
    roles = realm.setdefault("roles", {}).setdefault("realm", [])
    if not any(role.get("name") == WORKLOAD_ROLE for role in roles):
        roles.append({"name": WORKLOAD_ROLE,
                      "description": "Confined local background job worker execution identity"})
    if not any(role.get("name") == LICENSE_REGISTRAR_ROLE for role in roles):
        roles.append({"name": LICENSE_REGISTRAR_ROLE,
                      "description": "Exact-version verified-license PROCESSING registrar workload"})
    if not any(role.get("name") == PRODUCT_LICENSE_REGISTRAR_ROLE for role in roles):
        roles.append({"name": PRODUCT_LICENSE_REGISTRAR_ROLE,
                      "description": "Catalog-scoped product upload PROCESSING authorization workload"})
    if not any(role.get("name") == PRODUCT_LICENSE_REVOKE_ROLE for role in roles):
        roles.append({"name": PRODUCT_LICENSE_REVOKE_ROLE,
                      "description": "Exact catalog-backed product license revocation workload"})
    if not any(role.get("name") == DOCUMENT_INTELLIGENCE_CATALOG_ROLE for role in roles):
        roles.append({"name": DOCUMENT_INTELLIGENCE_CATALOG_ROLE,
                      "description": "Read the admitted Document Intelligence provider catalog"})
    if not any(role.get("name") == DOCUMENT_INTELLIGENCE_PARSE_ROLE for role in roles):
        roles.append({"name": DOCUMENT_INTELLIGENCE_PARSE_ROLE,
                      "description": "Call the admitted Document Intelligence parse and cancel operations"})
    for role_name in LICENSE_INGESTER_ROLES:
        if not any(role.get("name") == role_name for role in roles):
            roles.append({"name": role_name,
                          "description": "Narrow local DEV artifact and project access for licensed inputs"})
    clients = realm.setdefault("clients", [])
    user_client = next((c for c in clients if c.get("clientId") == "ghatana-media-explorer"), None)
    if user_client is None:
        raise StackError("existing public Media Keycloak client is unavailable")
    _require_local_pkce_client(user_client)
    user_client["defaultClientScopes"] = ["web-origins", "acr", "profile", "basic", "email"]
    user_client["optionalClientScopes"] = []
    managed_mapper_names = {mapper["name"] for mapper in _explorer_mappers()}
    maps = user_client.setdefault("protocolMappers", [])
    maps[:] = [mapper for mapper in maps if mapper.get("name") not in managed_mapper_names]
    maps.extend(_explorer_mappers())
    worker = next((c for c in clients if c.get("clientId") == WORKLOAD_CLIENT), None)
    if worker is not None:
        raise StackError("base realm unexpectedly contains the private worker client")
    clients.append({
        "clientId": WORKLOAD_CLIENT,
        "name": "Media local job worker",
        "description": "Private workload identity for the isolated local Media target",
        "enabled": True,
        "protocol": "openid-connect",
        "publicClient": False,
        "clientAuthenticatorType": "client-secret",
        "secret": worker_secret,
        "defaultClientScopes": ["web-origins", "service_account", "acr", "profile", "basic", "email"],
        "standardFlowEnabled": False,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": True,
        "authorizationServicesEnabled": False,
        "protocolMappers": _worker_mappers(),
    })
    if any(c.get("clientId") == LIFECYCLE_SUBSCRIBER_CLIENT for c in clients):
        raise StackError("base realm unexpectedly contains the lifecycle subscriber client")
    clients.append(_lifecycle_subscriber_client(lifecycle_subscriber_secret))
    if any(c.get("clientId") == LICENSE_REGISTRAR_CLIENT for c in clients):
        raise StackError("base realm unexpectedly contains the verified-license registrar client")
    clients.append(_license_registrar_client(license_registrar_secret))
    if any(c.get("clientId") == LICENSE_INGESTER_CLIENT for c in clients):
        raise StackError("base realm unexpectedly contains the licensed-source ingester client")
    clients.append(_license_ingester_client(license_ingester_secret))
    if any(c.get("clientId") == PRODUCT_LICENSE_REGISTRAR_CLIENT for c in clients):
        raise StackError("base realm unexpectedly contains the product verified-license registrar client")
    clients.append(_product_license_registrar_client(product_license_registrar_secret))
    if any(c.get("clientId") == DOCUMENT_INTELLIGENCE_CLIENT for c in clients):
        raise StackError("base realm unexpectedly contains the Document Intelligence client")
    clients.append(_document_intelligence_client(document_intelligence_secret))
    import_dir = state / "realm-import"
    import_dir.mkdir(mode=0o700)
    _write_private(import_dir / "ghatana-media-realm.json",
                   json.dumps(realm, indent=2, sort_keys=True) + "\n", 0o600, exclusive=True)


def _generate_certificates(state: pathlib.Path) -> None:
    cert_dir = state / "certs"
    cert_dir.mkdir(mode=0o700)
    # Key and certificate material lives only in this operator-owned directory.
    with _private_umask():
        _openssl(["req", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", "825",
                  "-subj", "/CN=Ghatana Media Private Local DEV CA",
                  "-keyout", str(cert_dir / "ca.key"), "-out", str(cert_dir / "ca.crt")])
    os.chmod(cert_dir / "ca.key", 0o600)
    os.chmod(cert_dir / "ca.crt", 0o444)
    db_sans = "DNS:db" + (",URI:" + _endpoint_certificate_uri() if PORT_OFFSET else "")
    for name, sans in (("db", db_sans),
                       ("shared-https", "DNS:shared-https,DNS:localhost,IP:127.0.0.1")):
        key = cert_dir / f"{name}.key"
        csr = cert_dir / f"{name}.csr"
        cert = cert_dir / f"{name}.crt"
        ext = cert_dir / f"{name}.ext"
        with _private_umask():
            _openssl(["req", "-new", "-newkey", "rsa:3072", "-nodes", "-subj", f"/CN={name}",
                      "-keyout", str(key), "-out", str(csr)])
        _write_private(ext, f"subjectAltName={sans}\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n", 0o600)
        _openssl(["x509", "-req", "-in", str(csr), "-CA", str(cert_dir / "ca.crt"),
                  "-CAkey", str(cert_dir / "ca.key"), "-CAcreateserial", "-days", "397",
                  "-extfile", str(ext), "-out", str(cert)])
        os.chmod(key, 0o600)
        os.chmod(cert, 0o444)
        csr.unlink(missing_ok=True)
        ext.unlink(missing_ok=True)
    trust_password = secrets.token_hex(24)
    _write_private(state / "secrets/truststore-password", trust_password, 0o400, exclusive=True)
    _run(["keytool", "-importcert", "-noprompt", "-storetype", "PKCS12", "-keystore",
          str(cert_dir / "trust.p12"), "-storepass:file", str(state / "secrets/truststore-password"), "-alias", "media-local-ca",
          "-file", str(cert_dir / "ca.crt")], timeout=30)
    os.chmod(cert_dir / "trust.p12", 0o600)


def _new_env(state: pathlib.Path, target: dict, shared_root: pathlib.Path, secrets_map: dict[str, str]) -> dict[str, str]:
    project = target["composeProject"]
    env = {
        "COMPOSE_PROJECT_NAME": project,
        "MEDIA_ROOT": str(MEDIA_ROOT),
        "MEDIA_REPO_ROOT": str(MEDIA_ROOT),
        "MEDIA_LOCAL_DEV_ROOT": str(state),
        "SHARED_REPO_ROOT": str(shared_root),
        "LOCAL_UID": str(os.getuid()),
        "LOCAL_GID": str(os.getgid()),
        "POSTGRES_USER": "media_local_migrator",
        "POSTGRES_PASSWORD": secrets_map["migration"],
        "POSTGRES_DB": "auth",
        "LOCAL_DB_ADMIN_USER": "media_local_migrator",
        "LOCAL_DB_ADMIN_PASSWORD": secrets_map["migration"],
        "AUTH_DB_RUNTIME_USER": "auth_gateway_runtime",
        "AUTH_DB_RUNTIME_PASSWORD": secrets_map["auth_runtime"],
        "AUTH_DB_URL": "jdbc:postgresql://db:5432/auth?sslmode=verify-full&sslrootcert=/run/media-local-dev-bootstrap/db-ca.crt",
        "AUTH_GATEWAY_MEMBERSHIP_ADMIN_BOOTSTRAP_PATH": "/run/media-local-dev-bootstrap/membership-admin-bootstrap.json",
        "PROVISIONER_DB_PASSWORD": secrets_map["provisioner"],
        "MEDIA_DB_NAME": target["mediaDatabase"],
        "MEDIA_DB_USER": target["mediaDatabaseUser"],
        "MEDIA_DB_PASSWORD": secrets_map["media_runtime"],
        "MEDIA_DEV_JWT_HMAC_SECRET": secrets_map["media_dev_jwt"],
        "MEDIA_DB_URL": f"jdbc:postgresql://db:5432/{target['mediaDatabase']}?sslmode=verify-full&sslrootcert=/run/media/ca.crt",
        "MEDIA_TIMELINE_DB_USER": target["mediaTimelineDatabaseUser"],
        "MEDIA_TIMELINE_DB_PASSWORD": secrets_map["media_timeline"],
        "MEDIA_TIMELINE_DB_URL": f"jdbc:postgresql://localhost:15432/{target['mediaDatabase']}?sslmode=verify-ca&sslrootcert=/run/media/ca.crt",
        "MEDIA_BUCKET": target["bucket"],
        "MINIO_ROOT_USER": "media-local-" + target["id"][:8],
        "MINIO_ROOT_PASSWORD": secrets_map["minio"],
        "MEDIA_S3_ACCESS_KEY": "media-local-" + target["id"][:8],
        "MEDIA_S3_SECRET_KEY": secrets_map["minio"],
        "KEYCLOAK_ADMIN_USERNAME": "media-local-admin",
        "KEYCLOAK_ADMIN_PASSWORD": secrets_map["keycloak_admin"],
        "MEDIA_JOB_WORKER_CLIENT_SECRET": secrets_map["worker_client"],
        "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
        "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "",
        "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL":
            "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
        "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID": LIFECYCLE_SUBSCRIBER_CLIENT,
        "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE":
            "/run/secrets/media-lifecycle-subscriber-client-secret",
        "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE": "/run/media/verified-source-license-catalog.json",
        "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT": "pending-local-keycloak-service-account",
        "MEDIA_DEV_LICENSE_INPUT_SUBJECT": "pending-local-keycloak-service-account",
        "MEDIA_RIGHTS_AUTHORITY": "postgresql",
        "MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID": "postgresql-media-source-authorization",
        "MEDIA_LICENSE_SOURCE_CATALOG_FILE": "/run/media/verified-source-license-catalog.json",
        "MEDIA_LICENSE_EVIDENCE_ROOT": "/run/media/license-evidence",
        "MEDIA_LICENSE_REGISTRAR_SUBJECT": "pending-local-keycloak-service-account",
        "MEDIA_LICENSE_REGISTRAR_TOKEN_URL":
            "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
        "MEDIA_LICENSE_REGISTRAR_CLIENT_ID": PRODUCT_LICENSE_REGISTRAR_CLIENT,
        "MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE": "/run/secrets/media-product-license-registrar-client-secret",
        "MEDIA_RIGHTS_DEV_ENABLED": "true",
        "TRUSTSTORE_PASSWORD": _read_private(state / "secrets/truststore-password").decode().strip(),
        "MEDIA_WORKLOAD_DELEGATION_MAX_LIFETIME_SECONDS": str(MAX_LIFETIME_SECONDS),
        "MEDIA_LIFECYCLE_FEED_TOKEN_KEY": secrets_map["lifecycle_feed"],
        "MEDIA_LIFECYCLE_REDACTION_KEY": secrets_map["lifecycle_redaction"],
        "JWT_ACTIVE_KEY_ID": "media-local-auth-1",
        "JWT_KEY_RING": "media-local-auth-1=" + secrets_map["shared_jwt"],
        "PLATFORM_JWT_ACTIVE_KEY_ID": "media-local-platform-1",
        "PLATFORM_JWT_KEY_RING": "media-local-platform-1=" + secrets_map["platform_jwt"],
        "ADMIN_USERNAME": "media-local-internal-admin",
        "ADMIN_PASSWORD": secrets_map["shared_admin"],
        "WORKSPACE_AUTH_POLICY": "OIDC_RS256",
        "WORKSPACE_OIDC_ISSUER": ISSUER,
        "WORKSPACE_OIDC_JWKS_URL": "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/certs",
        "WORKSPACE_OIDC_AUDIENCE": AUDIENCE,
        "WORKSPACE_OIDC_PURPOSE": WORKSPACE_PURPOSE,
        "WORKSPACE_OIDC_MAX_LIFETIME_SECONDS": "900",
        "WORKSPACE_OIDC_CLOCK_SKEW_SECONDS": "30",
        "WORKLOAD_OIDC_ISSUER": ISSUER,
        "WORKLOAD_OIDC_JWKS_URL": "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/certs",
        "WORKLOAD_OIDC_AUDIENCE": WORKLOAD_AUDIENCE,
        "WORKLOAD_OIDC_PURPOSE": WORKLOAD_PURPOSE,
        "WORKLOAD_OIDC_CLIENT_ID": WORKLOAD_CLIENT,
        "WORKLOAD_OIDC_MAX_LIFETIME_SECONDS": "300",
        "WORKLOAD_OIDC_CLOCK_SKEW_SECONDS": "30",
        "WORKLOAD_OIDC_SUBJECT": "pending-local-keycloak-service-account",
        "MEDIA_JOB_WORKLOAD_TOKEN_URL": "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
        "MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_ID": DOCUMENT_INTELLIGENCE_CLIENT,
        "MEDIA_DOCUMENT_INTELLIGENCE_TENANT_ID": "media-local",
        "MEDIA_DOCUMENT_INTELLIGENCE_SERVICE_SUBJECT": "pending-local-keycloak-service-account",
        "MEDIA_DOCUMENT_INTELLIGENCE_TOKEN_URL":
            "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
        "MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE":
            "/run/secrets/media-document-intelligence-client-secret",
        "MEDIA_DOCUMENT_INTELLIGENCE_ENABLED": str(DOCUMENT_INTELLIGENCE_MODEL_CACHE.is_dir()).lower(),
        "MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT": (
            "https://shared-https:9444" if DOCUMENT_INTELLIGENCE_MODEL_CACHE.is_dir() else ""),
        "MEDIA_DOCUMENT_INTELLIGENCE_TRUST_ZONE": "media-controlled-local",
        "MEDIA_DOCUMENT_INTELLIGENCE_PROFILE": "increment4a-en-v1",
        "MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_BOUNDARY": "LOCAL",
        "MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_REGION": "local",
        "MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_REF": "ghatana.paddleocr",
        "MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_VERSION": "0.1.0",
        "MEDIA_DOCUMENT_INTELLIGENCE_MODEL_REF": "PP-OCRv5-en",
        "MEDIA_DOCUMENT_INTELLIGENCE_MODEL_VERSION": "PP-OCRv5-local-en",
        "MEDIA_DOCUMENT_INTELLIGENCE_WORKER_CAPABILITY_VERSION": "document-intelligence-worker.v1",
        "MEDIA_DOCUMENT_INTELLIGENCE_MODEL_CACHE_ROOT": str(DOCUMENT_INTELLIGENCE_MODEL_CACHE),
        "DOCUMENT_INTELLIGENCE_OIDC_ISSUER": ISSUER,
        "DOCUMENT_INTELLIGENCE_OIDC_JWKS_URI":
            "http://keycloak:8080/realms/ghatana-media/protocol/openid-connect/certs",
        "DOCUMENT_INTELLIGENCE_OIDC_AUDIENCE": DOCUMENT_INTELLIGENCE_AUDIENCE,
        "DOCUMENT_INTELLIGENCE_OIDC_CLIENT_ID": DOCUMENT_INTELLIGENCE_CLIENT,
        "DOCUMENT_INTELLIGENCE_OIDC_SUBJECT": "pending-local-keycloak-service-account",
        "DOCUMENT_INTELLIGENCE_OIDC_TENANT_ID": "media-local",
        "DOCUMENT_INTELLIGENCE_OIDC_PURPOSE": DOCUMENT_INTELLIGENCE_PURPOSE,
        "DOCUMENT_INTELLIGENCE_OIDC_MAX_LIFETIME_SECONDS": "300",
        "DOCUMENT_INTELLIGENCE_OIDC_CLOCK_SKEW_SECONDS": "30",
        "MEDIA_SHARED_HTTPS_URL": "https://shared-https:8443",
        "MEDIA_HTTP_PORT": "8090",
        "S3_COMPATIBLE_IMAGE": "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329",
    }
    env.update({name: str(port) for name, port in LOCAL_PORT_ENV.items()})
    env.update(DELIVERY_RECEIVER_ENV_DEFAULTS)
    return env


def init_target(state: pathlib.Path, shared_root: pathlib.Path, *, new_local_target: bool) -> None:
    if not new_local_target:
        raise StackError("initialization requires the explicit --new-local-target selector")
    if state.exists() or state.is_symlink():
        raise StackError("target already exists; reinitialization is refused")
    _check_path_component(state)
    shared_root = shared_root.resolve(strict=True)
    required = [
        shared_root / "shared-services/auth-gateway/docker-compose.yml",
        shared_root / "shared-services/auth-gateway/src/main/resources/db/migration/auth-gateway",
        shared_root / "platform/java/audit/src/main/resources/db/migration/audit",
    ]
    if not all(path.exists() for path in required):
        raise StackError("the existing Shared Auth Gateway Compose/migrations are incomplete")
    _docker_context_endpoint()
    for command in ("openssl", "keytool", "docker"):
        if shutil.which(command) is None:
            raise StackError(f"required local tool is missing: {command}")
    umask_before = os.umask(0o077)
    try:
        state.mkdir(parents=True, mode=0o700)
        os.chmod(state, 0o700)
        (state / "secrets").mkdir(mode=0o700)
        target_id = secrets.token_hex(8)
        target = {
            "format": "media.private-local-dev-target.v1",
            "id": target_id,
            "composeProject": PROJECT_PREFIX + target_id,
            "localPortOffset": PORT_OFFSET,
            "tenant": "media-local",
            "mediaDatabase": "media_" + target_id,
            "mediaDatabaseUser": "media_" + target_id,
            "mediaTimelineDatabaseUser": "timeline_" + target_id,
            "bucket": "media-local-" + target_id,
            "databaseSystemIdentifier": None,
            "initializedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
            "mediaRoot": str(MEDIA_ROOT),
            "sharedRoot": str(shared_root),
        }
        _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n", exclusive=True)
        generated = {
            "migration": secrets.token_hex(32),
            "auth_runtime": secrets.token_hex(32),
            "provisioner": secrets.token_hex(32),
            "media_runtime": secrets.token_hex(32),
            "media_timeline": secrets.token_hex(32),
            "media_dev_jwt": secrets.token_hex(32),
            "minio": secrets.token_hex(32),
            "keycloak_admin": secrets.token_hex(32),
            "worker_client": secrets.token_hex(32),
            "lifecycle_subscriber_client": secrets.token_hex(32),
            "license_registrar_client": secrets.token_hex(32),
            "license_ingester_client": secrets.token_hex(32),
            "product_license_registrar_client": secrets.token_hex(32),
        "document_intelligence_client": secrets.token_hex(32),
            "shared_jwt": secrets.token_hex(32),
            "platform_jwt": secrets.token_hex(32),
            "shared_admin": secrets.token_hex(32),
            "lifecycle_feed": secrets.token_hex(32),
            "lifecycle_redaction": secrets.token_hex(32),
        }
        secret_paths = {
            "auth-gateway-workspace-provisioner-username": PROVISIONER_ROLE,
            "auth-gateway-workspace-provisioner-password": generated["provisioner"],
            "media-job-worker-client-secret": generated["worker_client"],
            "media-lifecycle-subscriber-client-secret": generated["lifecycle_subscriber_client"],
            "media-license-source-registrar-client-secret": generated["license_registrar_client"],
            "media-licensed-source-ingester-client-secret": generated["license_ingester_client"],
            "media-product-license-registrar-client-secret": generated["product_license_registrar_client"],
            "media-document-intelligence-client-secret": generated["document_intelligence_client"],
            "keycloak-admin-password": generated["keycloak_admin"],
            "media-runtime-db-password": generated["media_runtime"],
            "media-timeline-db-password": generated["media_timeline"],
            "media-dev-jwt-hmac-secret": generated["media_dev_jwt"],
        }
        for name, value in secret_paths.items():
            _write_private(state / "secrets" / name, value, 0o400, exclusive=True)
        _generate_certificates(state)
        _generate_realm(state, generated["worker_client"], generated["lifecycle_subscriber_client"],
                        generated["license_registrar_client"], generated["license_ingester_client"],
                        generated["product_license_registrar_client"],
                        generated["document_intelligence_client"])
        env = _new_env(state, target, shared_root, generated)
        _save_env(state, env, exclusive=True)
    finally:
        os.umask(umask_before)
    print("Initialized a new private local target. Generated credentials and keys were not displayed.")
    print(f"Target ID: {target_id}")
    print("Run the documented installDist commands, then `python3 deploy/local-dev/stack.py up`.")


def _container_api(method: str, path: str, *, token: str | None = None,
                   body: dict | None = None) -> tuple[int, bytes]:
    url = f"{KEYCLOAK_ORIGIN}" + path
    headers = {}
    data = None
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        data = json.dumps(body, separators=(",", ":")).encode()
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            return response.status, response.read(1_000_000)
    except urllib.error.HTTPError as error:
        return error.code, error.read(1_000_000)
    except (OSError, TimeoutError) as exc:
        raise StackError("local Keycloak API is unavailable") from exc


def _keycloak_admin_token(env: dict[str, str]) -> str:
    fields = urllib.parse.urlencode({
        "grant_type": "password", "client_id": "admin-cli",
        "username": env["KEYCLOAK_ADMIN_USERNAME"],
        "password": env["KEYCLOAK_ADMIN_PASSWORD"],
    }).encode()
    req = urllib.request.Request(f"{KEYCLOAK_ORIGIN}/realms/master/protocol/openid-connect/token",
                                 data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(req, timeout=8) as response:
            payload = json.loads(response.read())
        token = payload.get("access_token")
        if not isinstance(token, str) or not token:
            raise StackError("local Keycloak admin authentication failed")
        return token
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local Keycloak admin authentication failed") from exc


def _api_json(method: str, path: str, token: str, body: dict | list | None = None) -> tuple[int, object]:
    if isinstance(body, list):
        request = urllib.request.Request(f"{KEYCLOAK_ORIGIN}" + path,
            data=json.dumps(body, separators=(",", ":")).encode(),
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method=method)
        try:
            with urllib.request.urlopen(request, timeout=8) as response:
                status, raw = response.status, response.read(1_000_000)
        except urllib.error.HTTPError as error:
            status, raw = error.code, error.read(1_000_000)
        except (OSError, TimeoutError) as exc:
            raise StackError("local Keycloak admin API is unavailable") from exc
    else:
        status, raw = _container_api(method, path, token=token, body=body)
    if not raw:
        return status, None
    try:
        return status, json.loads(raw)
    except ValueError:
        return status, None


def _ensure_worker_token_surface(token: str, client_id: str, client: dict) -> None:
    default_scopes = client.get("defaultClientScopes")
    if not isinstance(default_scopes, list) or not all(isinstance(scope, str) for scope in default_scopes):
        raise StackError("local worker default scopes are invalid")
    if "roles" in default_scopes:
        status, scopes = _api_json("GET", f"/admin/realms/{REALM}/client-scopes", token)
        roles_scope = next((scope for scope in scopes if isinstance(scope, dict)
                            and scope.get("name") == "roles" and isinstance(scope.get("id"), str)), None) \
            if status == 200 and isinstance(scopes, list) else None
        if roles_scope is None:
            raise StackError("local worker role scope is unavailable")
        status, _ = _api_json("DELETE",
            f"/admin/realms/{REALM}/clients/{client_id}/default-client-scopes/{roles_scope['id']}", token)
        if status not in (200, 204):
            raise StackError("broad local worker role scope could not be removed")

    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", token)
    if status != 200 or not isinstance(mappers, list):
        raise StackError("local worker protocol mappers are unavailable")
    for expected in _worker_mappers():
        if expected.get("name") not in {"media-workload-realm-roles", "media-workload-tenant-id", "media-workload-tenantId"}:
            continue
        existing = next((mapper for mapper in mappers
                         if isinstance(mapper, dict) and mapper.get("name") == expected["name"]), None)
        if existing is None:
            status, _ = _api_json(
                "POST", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", token, expected)
            if status not in (201, 204):
                raise StackError("pinned local worker identity mapper could not be installed")
        elif existing.get("protocolMapper") != expected["protocolMapper"]:
            raise StackError("local worker identity mapper differs from the pinned contract")
        elif existing.get("config") != expected["config"]:
            mapper_id = existing.get("id")
            if not isinstance(mapper_id, str):
                raise StackError("local worker identity mapper has no stable identifier")
            replacement = {**expected, "id": mapper_id}
            status, _ = _api_json(
                "PUT", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models/{mapper_id}",
                token, replacement)
            if status not in (200, 204):
                raise StackError("pinned local worker identity mapper could not be updated")


def _protocol_mapper_matches(actual: object, expected: dict) -> bool:
    if not isinstance(actual, dict):
        return False
    if any(actual.get(key) != value for key, value in expected.items() if key != "config"):
        return False
    actual_config = actual.get("config")
    expected_config = expected.get("config")
    return (isinstance(actual_config, dict) and isinstance(expected_config, dict)
            and all(actual_config.get(key) == value for key, value in expected_config.items()))


def _ensure_protocol_mappers(token: str, client_id: str, expected_mappers: list[dict], label: str) -> None:
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", token)
    if status != 200 or not isinstance(mappers, list):
        raise StackError(f"{label} protocol mappers are unavailable")
    for expected in expected_mappers:
        existing = next((mapper for mapper in mappers
                         if isinstance(mapper, dict) and mapper.get("name") == expected["name"]), None)
        if existing is None:
            status, _ = _api_json(
                "POST", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", token, expected)
            if status not in (201, 204):
                raise StackError(f"{label} protocol mapper could not be installed")
        elif not _protocol_mapper_matches(existing, expected):
            mapper_id = existing.get("id")
            if not isinstance(mapper_id, str):
                raise StackError(f"{label} protocol mapper has no stable identifier")
            status, _ = _api_json(
                "PUT", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models/{mapper_id}",
                token, {**expected, "id": mapper_id})
            if status not in (200, 204):
                raise StackError(f"{label} protocol mapper could not be updated")


def _ensure_explorer_token_surface(token: str, client_id: str) -> None:
    assignments = (
        ("default-client-scopes", "default"),
        ("optional-client-scopes", "optional"),
    )
    for endpoint, label in assignments:
        status, scopes = _api_json(
            "GET", f"/admin/realms/{REALM}/clients/{client_id}/{endpoint}", token)
        if status != 200 or not isinstance(scopes, list):
            raise StackError(f"local Explorer {label} scopes are invalid")
        roles_scope = next((scope for scope in scopes if isinstance(scope, dict)
                            and scope.get("name") == "roles" and isinstance(scope.get("id"), str)), None)
        if roles_scope is not None:
            status, _ = _api_json(
                "DELETE", f"/admin/realms/{REALM}/clients/{client_id}/{endpoint}/{roles_scope['id']}", token)
            if status not in (200, 204):
                raise StackError(f"broad local Explorer {label} role scope could not be removed")

    remaining_roles = []
    for endpoint, label in assignments:
        status, scopes = _api_json(
            "GET", f"/admin/realms/{REALM}/clients/{client_id}/{endpoint}", token)
        if status != 200 or not isinstance(scopes, list):
            raise StackError(f"local Explorer {label} scope readback is unavailable")
        if any(isinstance(scope, dict) and scope.get("name") == "roles" for scope in scopes):
            remaining_roles.append(label)
    if remaining_roles:
        raise StackError("broad local Explorer role scope remains assigned: " + ", ".join(remaining_roles))

    _ensure_protocol_mappers(token, client_id, _explorer_mappers(), "local Explorer identity")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", token)
    if status != 200 or not isinstance(mappers, list):
        raise StackError("local Explorer identity mapper readback is unavailable")
    for expected in _explorer_mappers():
        actual = next((mapper for mapper in mappers
                       if isinstance(mapper, dict) and mapper.get("name") == expected["name"]), None)
        if actual is None or not _protocol_mapper_matches(actual, expected):
            raise StackError(f"local Explorer identity mapper readback does not match {expected['name']}")


def _grounded_dev_client(target_id: str) -> dict:
    if not isinstance(target_id, str) or not target_id:
        raise StackError("isolated target identity is required for grounded verification")
    binding = hashlib.sha256(target_id.encode()).hexdigest()[:16]
    return {
        "clientId": "ghatana-media-grounded-dev-" + binding,
        "name": "Media isolated grounded verification " + binding,
        "description": "Target-bound temporary PKCE client for Media grounded verification " + binding,
        "enabled": True, "protocol": "openid-connect", "publicClient": True,
        "standardFlowEnabled": True, "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False, "serviceAccountsEnabled": False,
        "authorizationServicesEnabled": False,
        "redirectUris": ["http://127.0.0.1:4178/dev-project-timeline.html"],
        "webOrigins": ["http://127.0.0.1:4178"],
        "attributes": {"pkce.code.challenge.method": "S256", "access.token.lifespan": "900"},
        "defaultClientScopes": ["web-origins", "acr", "profile", "basic", "email"],
        "optionalClientScopes": [], "protocolMappers": _explorer_mappers(),
    }


def _grounded_client_readback(token: str, expected: dict) -> dict | None:
    client_name = expected["clientId"]
    status, matches = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={client_name}", token)
    if status != 200 or not isinstance(matches, list) or len(matches) > 1:
        raise StackError("grounded DEV client lookup is unavailable or ambiguous")
    if not matches:
        return None
    match = matches[0]
    if not isinstance(match, dict) or match.get("clientId") != client_name or not re.fullmatch(
            r"[A-Za-z0-9-]{1,128}", str(match.get("id", ""))):
        raise StackError("grounded DEV client identity does not match")
    client_id = match["id"]
    base = f"/admin/realms/{REALM}/clients/{client_id}"
    status, client = _api_json("GET", base, token)
    if status != 200 or not isinstance(client, dict):
        raise StackError("grounded DEV client readback is unavailable")
    for key in ("clientId", "name", "description", "enabled", "protocol", "publicClient", "standardFlowEnabled",
                "implicitFlowEnabled", "directAccessGrantsEnabled", "serviceAccountsEnabled",
                "redirectUris", "webOrigins"):
        if client.get(key) != expected[key]:
            raise StackError(f"grounded DEV client {key} differs from its target binding")
    if client.get("authorizationServicesEnabled") not in (None, False):
        raise StackError("grounded DEV client authorization services must be disabled")
    if client.get("secret") not in (None, "") or any(
            (client.get("attributes") or {}).get(k) != v for k, v in expected["attributes"].items()):
        raise StackError("grounded DEV client authentication attributes differ")
    for endpoint, key in (("default-client-scopes", "defaultClientScopes"),
                          ("optional-client-scopes", "optionalClientScopes")):
        status, scopes = _api_json("GET", base + "/" + endpoint, token)
        if (status != 200 or not isinstance(scopes, list) or
                sorted(s.get("name", "") for s in scopes if isinstance(s, dict)) != sorted(expected[key])):
            raise StackError("grounded DEV client scopes differ")
    status, mappers = _api_json("GET", base + "/protocol-mappers/models", token)
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected["protocolMappers"]):
        raise StackError("grounded DEV client identity mappers differ")
    for mapper in expected["protocolMappers"]:
        found = next((m for m in mappers if isinstance(m, dict) and m.get("name") == mapper["name"]), None)
        if not _protocol_mapper_matches(found, mapper):
            raise StackError("grounded DEV client identity mapper differs")
    return client


def _remove_grounded_client(token: str, expected: dict, known_id: str | None) -> None:
    name = expected["clientId"]
    status, matches = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={name}", token)
    if status != 200 or not isinstance(matches, list) or len(matches) != 1:
        raise StackError("grounded DEV client cleanup identity is unavailable")
    match = matches[0]
    client_id = match.get("id", "") if isinstance(match, dict) else ""
    if not isinstance(client_id, str) or not re.fullmatch(r"[A-Za-z0-9-]{1,128}", client_id) or (
            known_id is not None and client_id != known_id):
        raise StackError("grounded DEV client changed before cleanup")
    base = f"/admin/realms/{REALM}/clients/{client_id}"
    status, client = _api_json("GET", base, token)
    if status != 200 or not isinstance(client, dict) or any(
            client.get(key) != expected[key] for key in ("clientId", "name", "description")):
        raise StackError("grounded DEV client ownership changed before cleanup")
    status, _ = _api_json("DELETE", base, token)
    if status not in (200, 204) or _grounded_client_readback(token, expected) is not None:
        raise StackError("grounded DEV client cleanup could not be verified")


@contextlib.contextmanager
def _grounded_verification_client(state: pathlib.Path):
    """Provision only the target-bound public PKCE client, then remove it after verification."""
    shared = (MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
    _check_execution_target(state, shared)
    target = _load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise StackError("grounded verification requires the isolated Media tenant")
    expected = _grounded_dev_client(target["id"])
    fd = os.open(state, os.O_RDONLY | os.O_DIRECTORY)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise StackError("another grounded verification owns this target") from exc
        token = _keycloak_admin_token(_env_values(state))
        current = _grounded_client_readback(token, expected)
        owned = current is not None
        try:
            if current is None:
                owned = True  # A lost create response is reconciled by target-bound identity during cleanup.
                status, _ = _api_json("POST", f"/admin/realms/{REALM}/clients", token, expected)
                if status != 201:
                    owned = False
                    raise StackError("grounded DEV client creation failed")
                current = _grounded_client_readback(token, expected)
                if current is None:
                    raise StackError("grounded DEV client creation readback failed")
            yield expected["clientId"]
        finally:
            if owned:
                token = _keycloak_admin_token(_env_values(state))
                _remove_grounded_client(token, expected, current["id"] if current is not None else None)
    finally:
        os.close(fd)


def _ensure_worker_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    token = _keycloak_admin_token(env)
    _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={WORKLOAD_CLIENT}", token)
    if not isinstance(clients, list) or len(clients) != 1:
        raise StackError("local worker client was not imported exactly once")
    client_id = clients[0].get("id")
    if not isinstance(client_id, str):
        raise StackError("local worker client identity is invalid")
    _ensure_worker_token_surface(token, client_id, clients[0])
    status, account = _api_json("GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local Keycloak service-account identity is unavailable")
    subject = account["id"]
    account["attributes"] = {**(account.get("attributes") or {}), "tenant_id": ["media-local"]}
    status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", token, account)
    if status not in (200, 204):
        raise StackError("local worker tenant binding could not be installed")
    status, role = _api_json("GET", f"/admin/realms/{REALM}/roles/{urllib.parse.quote(WORKLOAD_ROLE, safe='')}", token)
    if status != 200 or not isinstance(role, dict) or not isinstance(role.get("id"), str):
        raise StackError("local worker role is unavailable")
    status, _ = _api_json("POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", token, [role])
    if status not in (200, 204):
        raise StackError("local worker role binding could not be installed")
    target = _load_json(state / "target.json")
    pinned = target.get("workloadSubject")
    if pinned is not None and pinned != subject:
        raise StackError("local workload subject changed; target trust is not replaced")
    target["workloadSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    env["WORKLOAD_OIDC_SUBJECT"] = subject
    _save_env(state, env)
    _assert_workload_token(env)
    return subject


def _decode_jwt_claims(token: str) -> dict:
    parts = token.split(".")
    if len(parts) != 3:
        raise StackError("local identity provider issued a malformed access token")
    try:
        payload = base64.urlsafe_b64decode(parts[1] + "=" * (-len(parts[1]) % 4))
        claims = json.loads(payload)
    except (ValueError, json.JSONDecodeError) as exc:
        raise StackError("local identity provider issued malformed access-token claims") from exc
    if not isinstance(claims, dict):
        raise StackError("local identity provider issued malformed access-token claims")
    return claims


def _assert_workload_token(env: dict[str, str]) -> None:
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": WORKLOAD_CLIENT,
        "client_secret": env["MEDIA_JOB_WORKER_CLIENT_SECRET"],
    }).encode()
    request = urllib.request.Request(
        f"{KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
        data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local worker client_credentials token could not be issued") from exc
    claims = _decode_jwt_claims(token)
    audience = claims.get("aud")
    exact_audience = audience == WORKLOAD_AUDIENCE or (
        isinstance(audience, list) and len(audience) == 1 and audience[0] == WORKLOAD_AUDIENCE)
    roles = claims.get("realm_access", {}).get("roles", []) if isinstance(claims.get("realm_access"), dict) else []
    now = int(time.time())
    valid = (
        claims.get("iss") == ISSUER and claims.get("azp") == WORKLOAD_CLIENT
        and claims.get("sub") == env.get("WORKLOAD_OIDC_SUBJECT")
        and exact_audience and claims.get("purpose") == WORKLOAD_PURPOSE
        and claims.get("typ") == "Bearer" and claims.get("tenant_id") == "media-local"
        and claims.get("tenantId") == "media-local" and WORKLOAD_ROLE in roles
        and isinstance(claims.get("jti"), str) and bool(claims["jti"])
        and isinstance(claims.get("iat"), int) and isinstance(claims.get("nbf"), int)
        and isinstance(claims.get("exp"), int) and claims["nbf"] <= now < claims["exp"]
        and claims["iat"] <= now + 30 and claims["iat"] >= now - 330
        and claims["exp"] > claims["iat"] and claims["exp"] - claims["iat"] <= 300
    )
    if not valid:
        # Never include the token or claim values in local diagnostics.
        raise StackError("Keycloak worker access-token claim projection does not match the pinned contract")


def _lifecycle_subscriber_claims_valid(claims: dict, subject: str, now: int) -> bool:
    audience = claims.get("aud")
    exact_audience = audience == AUDIENCE or (isinstance(audience, list) and audience == [AUDIENCE])
    return (
        claims.get("iss") == ISSUER and claims.get("azp") == LIFECYCLE_SUBSCRIBER_CLIENT
        and claims.get("sub") == subject and exact_audience
        and claims.get("purpose") == WORKSPACE_PURPOSE and claims.get("typ") == "Bearer"
        and claims.get("tenant_id") == "media-local" and claims.get("tenantId") == "media-local"
        and isinstance(claims.get("jti"), str) and bool(claims["jti"])
        and isinstance(claims.get("iat"), int) and isinstance(claims.get("nbf"), int)
        and isinstance(claims.get("exp"), int) and claims["nbf"] <= now < claims["exp"]
        and claims["iat"] <= now + 30 and claims["iat"] >= now - 930
        and claims["exp"] > claims["iat"] and claims["exp"] - claims["iat"] <= 900
    )


def _assert_lifecycle_subscriber_token(state: pathlib.Path, subject: str) -> None:
    secret = _read_private(state / "secrets/media-lifecycle-subscriber-client-secret", max_bytes=4_096).decode().strip()
    # The local provisioner talks to loopback Keycloak; the Media container uses the internal HTTPS proxy.
    token_url = f"{KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token"
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": LIFECYCLE_SUBSCRIBER_CLIENT,
        "client_secret": secret,
    }).encode()
    request = urllib.request.Request(token_url, data=fields,
        headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local lifecycle subscriber client_credentials token could not be issued") from exc
    if not isinstance(token, str):
        raise StackError("local lifecycle subscriber access token is unavailable")
    claims = _decode_jwt_claims(token)
    if not _lifecycle_subscriber_claims_valid(claims, subject, int(time.time())):
        raise StackError("Keycloak lifecycle subscriber access-token claim projection does not match the pinned contract")


def _license_registrar_claims_valid(claims: dict, subject: str, now: int) -> bool:
    audience = claims.get("aud")
    exact_audience = audience == AUDIENCE or (isinstance(audience, list) and audience == [AUDIENCE])
    roles = claims.get("realm_access", {}).get("roles", []) \
        if isinstance(claims.get("realm_access"), dict) else []
    return (
        claims.get("iss") == ISSUER and claims.get("azp") == LICENSE_REGISTRAR_CLIENT
        and claims.get("sub") == subject and exact_audience
        and claims.get("purpose") == LICENSE_REGISTRAR_PURPOSE and claims.get("typ") == "Bearer"
        and claims.get("tenant_id") == "media-local" and claims.get("tenantId") == "media-local"
        and isinstance(roles, list) and all(isinstance(role, str) for role in roles)
        and {role for role in roles if role.startswith("media:")} == {LICENSE_REGISTRAR_ROLE}
        and isinstance(claims.get("jti"), str) and bool(claims.get("jti"))
        and isinstance(claims.get("iat"), int) and isinstance(claims.get("nbf"), int)
        and isinstance(claims.get("exp"), int) and claims["nbf"] <= now < claims["exp"]
        and claims["iat"] <= now + 30 and claims["iat"] >= now - 330
        and claims["exp"] > claims["iat"] and claims["exp"] - claims["iat"] <= 300
    )


def _license_ingester_claims_valid(claims: dict, subject: str, now: int) -> bool:
    audience = claims.get("aud")
    exact_audience = audience == AUDIENCE or (isinstance(audience, list) and audience == [AUDIENCE])
    roles = claims.get("realm_access", {}).get("roles", []) \
        if isinstance(claims.get("realm_access"), dict) else []
    return (
        claims.get("iss") == ISSUER and claims.get("azp") == LICENSE_INGESTER_CLIENT
        and claims.get("sub") == subject and exact_audience
        and claims.get("purpose") == LICENSE_INGESTER_PURPOSE and claims.get("typ") == "Bearer"
        and claims.get("tenant_id") == "media-local" and claims.get("tenantId") == "media-local"
        and isinstance(roles, list) and all(isinstance(role, str) for role in roles)
        and {role for role in roles if role.startswith("media:")} == set(LICENSE_INGESTER_ROLES)
        and isinstance(claims.get("jti"), str) and bool(claims.get("jti"))
        and isinstance(claims.get("iat"), int) and isinstance(claims.get("nbf"), int)
        and isinstance(claims.get("exp"), int) and claims["nbf"] <= now < claims["exp"]
        and claims["iat"] <= now + 30 and claims["iat"] >= now - 330
        and claims["exp"] > claims["iat"] and claims["exp"] - claims["iat"] <= 300
    )


def _product_license_registrar_claims_valid(claims: dict, subject: str, now: int) -> bool:
    audience = claims.get("aud")
    exact_audience = audience == AUDIENCE or (isinstance(audience, list) and audience == [AUDIENCE])
    roles = claims.get("realm_access", {}).get("roles", []) \
        if isinstance(claims.get("realm_access"), dict) else []
    return (
        claims.get("iss") == ISSUER and claims.get("azp") == PRODUCT_LICENSE_REGISTRAR_CLIENT
        and claims.get("sub") == subject and exact_audience
        and claims.get("purpose") == PRODUCT_LICENSE_REGISTRAR_PURPOSE and claims.get("typ") == "Bearer"
        and claims.get("tenant_id") == "media-local" and claims.get("tenantId") == "media-local"
        and isinstance(roles, list) and all(isinstance(role, str) for role in roles)
        and {role for role in roles if role.startswith("media:")} == PRODUCT_LICENSE_REGISTRAR_ROLES
        and isinstance(claims.get("jti"), str) and bool(claims.get("jti"))
        and isinstance(claims.get("iat"), int) and isinstance(claims.get("nbf"), int)
        and isinstance(claims.get("exp"), int) and claims["nbf"] <= now < claims["exp"]
        and claims["iat"] <= now + 30 and claims["iat"] >= now - 330
        and claims["exp"] > claims["iat"] and claims["exp"] - claims["iat"] <= 300
    )


def _document_intelligence_claims_valid(claims: dict, subject: str, now: int) -> bool:
    audience = claims.get("aud")
    exact_audience = audience == DOCUMENT_INTELLIGENCE_AUDIENCE or (
        isinstance(audience, list) and audience == [DOCUMENT_INTELLIGENCE_AUDIENCE])
    realm_access = claims.get("realm_access")
    roles = realm_access.get("roles") if isinstance(realm_access, dict) else None
    if not isinstance(roles, list) or any(not isinstance(role, str) for role in roles):
        return False
    di_roles = {role for role in roles if role.startswith("media:")}
    issued_at = claims.get("iat")
    not_before = claims.get("nbf")
    expires_at = claims.get("exp")
    if not all(isinstance(value, int) and not isinstance(value, bool)
               for value in (issued_at, not_before, expires_at)):
        return False
    return (
        claims.get("iss") == ISSUER and claims.get("azp") == DOCUMENT_INTELLIGENCE_CLIENT
        and claims.get("sub") == subject and exact_audience
        and claims.get("purpose") == DOCUMENT_INTELLIGENCE_PURPOSE and claims.get("typ") == "Bearer"
        and claims.get("tenant_id") == "media-local" and claims.get("tenantId") == "media-local"
        and isinstance(claims.get("jti"), str) and bool(claims.get("jti"))
        and di_roles == DOCUMENT_INTELLIGENCE_ROLES
        and not_before <= now + 30 and now < expires_at
        and issued_at <= now + 30 and issued_at >= now - 330
        and expires_at > issued_at and expires_at - issued_at <= 300
    )


def _assert_license_registrar_token(state: pathlib.Path, subject: str) -> None:
    secret = _read_private(state / "secrets/media-license-source-registrar-client-secret",
                           max_bytes=4_096).decode().strip()
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": LICENSE_REGISTRAR_CLIENT,
        "client_secret": secret,
    }).encode()
    request = urllib.request.Request(
        f"{KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
        data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local verified-license registrar client_credentials token could not be issued") from exc
    if not isinstance(token, str):
        raise StackError("local verified-license registrar access token is unavailable")
    claims = _decode_jwt_claims(token)
    if not _license_registrar_claims_valid(claims, subject, int(time.time())):
        raise StackError("Keycloak verified-license registrar token projection does not match its pinned contract")


def _assert_product_license_registrar_token(state: pathlib.Path, subject: str) -> None:
    secret = _read_private(state / "secrets/media-product-license-registrar-client-secret",
                           max_bytes=4_096).decode().strip()
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": PRODUCT_LICENSE_REGISTRAR_CLIENT,
        "client_secret": secret,
    }).encode()
    request = urllib.request.Request(
        f"{KEYCLOAK_ORIGIN}/realms/{REALM}/protocol/openid-connect/token",
        data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local product verified-license registrar client_credentials token could not be issued") from exc
    if not isinstance(token, str):
        raise StackError("local product verified-license registrar access token is unavailable")
    claims = _decode_jwt_claims(token)
    if not _product_license_registrar_claims_valid(claims, subject, int(time.time())):
        raise StackError("Keycloak product registrar token projection does not match the pinned contract")


def _assert_license_ingester_token(state: pathlib.Path, subject: str) -> None:
    secret = _read_private(state / "secrets/media-licensed-source-ingester-client-secret",
                           max_bytes=4_096).decode().strip()
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": LICENSE_INGESTER_CLIENT,
        "client_secret": secret,
    }).encode()
    request = urllib.request.Request(
        f"{KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
        data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local licensed-source ingester client_credentials token could not be issued") from exc
    if not isinstance(token, str):
        raise StackError("local licensed-source ingester access token is unavailable")
    claims = _decode_jwt_claims(token)
    if not _license_ingester_claims_valid(claims, subject, int(time.time())):
        raise StackError("Keycloak licensed-source ingester token projection does not match its pinned contract")


def _assert_document_intelligence_token(state: pathlib.Path, subject: str) -> None:
    secret = _read_private(state / "secrets/media-document-intelligence-client-secret",
                           max_bytes=4_096).decode().strip()
    fields = urllib.parse.urlencode({
        "grant_type": "client_credentials", "client_id": DOCUMENT_INTELLIGENCE_CLIENT,
        "client_secret": secret,
    }).encode()
    request = urllib.request.Request(
        f"{KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
        data=fields, headers={"Content-Type": "application/x-www-form-urlencoded"})
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            token = json.loads(response.read()).get("access_token")
    except (OSError, TimeoutError, ValueError, urllib.error.HTTPError) as exc:
        raise StackError("local Document Intelligence client_credentials token could not be issued") from exc
    if not isinstance(token, str):
        raise StackError("local Document Intelligence access token is unavailable")
    claims = _decode_jwt_claims(token)
    if not _document_intelligence_claims_valid(claims, subject, int(time.time())):
        raise StackError("Keycloak Document Intelligence token projection does not match its pinned contract")


def _ensure_local_realm_role(admin_token: str, role_name: str, description: str) -> dict:
    role_path = f"/admin/realms/{REALM}/roles/{urllib.parse.quote(role_name, safe='')}"
    status, role = _api_json("GET", role_path, admin_token)
    if status == 404:
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/roles", admin_token,
                              {"name": role_name, "description": description})
        if status not in (201, 204):
            raise StackError("local licensed-source permission role could not be created")
        status, role = _api_json("GET", role_path, admin_token)
    if status != 200 or not isinstance(role, dict) or role.get("name") != role_name:
        raise StackError("local licensed-source permission role is unavailable")
    return role


def _ensure_document_intelligence_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    target = _load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise StackError("a media-local target is required for Document Intelligence identity provisioning")
    admin_token = _keycloak_admin_token(env)
    _, clients = _api_json(
        "GET", f"/admin/realms/{REALM}/clients?clientId={DOCUMENT_INTELLIGENCE_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) > 1:
        raise StackError("local Document Intelligence client identity is ambiguous")
    secret_path = state / "secrets/media-document-intelligence-client-secret"
    if not secret_path.exists():
        if clients:
            raise StackError("Document Intelligence client exists without its pinned private credential file")
        _write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = _read_private(secret_path, max_bytes=4_096).decode().strip()
    if not secret or any(ord(char) < 0x20 for char in secret):
        raise StackError("local Document Intelligence credential file is invalid")

    if not clients:
        status, _ = _api_json(
            "POST", f"/admin/realms/{REALM}/clients", admin_token,
            _document_intelligence_client(secret))
        if status not in (201, 204):
            raise StackError("local Document Intelligence client could not be created")
        _, clients = _api_json(
            "GET", f"/admin/realms/{REALM}/clients?clientId={DOCUMENT_INTELLIGENCE_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local Document Intelligence client was not installed exactly once")
    client = clients[0]
    client_id = client["id"]
    expected_client = _document_intelligence_client(secret)
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType",
                "defaultClientScopes", "standardFlowEnabled", "implicitFlowEnabled",
                "directAccessGrantsEnabled", "serviceAccountsEnabled", "authorizationServicesEnabled"):
        if not _keycloak_client_field_matches(client, key, expected_client[key]):
            raise StackError("local Document Intelligence client differs from its pinned contract")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", admin_token)
    expected_mappers = {mapper["name"]: mapper for mapper in _document_intelligence_mappers()}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected_mappers):
        raise StackError("local Document Intelligence protocol mappers do not match the pinned contract")
    for mapper in mappers:
        expected = expected_mappers.get(mapper.get("name"))
        if expected is None or mapper.get("protocolMapper") != expected.get("protocolMapper") \
                or mapper.get("config") != expected.get("config"):
            raise StackError("local Document Intelligence protocol mapper differs from the pinned contract")

    status, account = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", admin_token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local Document Intelligence service-account identity is unavailable")
    subject = account["id"]
    pinned_subject = target.get("documentIntelligenceSubject")
    if pinned_subject is not None and pinned_subject != subject:
        raise StackError("local Document Intelligence subject changed; target trust is not replaced")
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise StackError("local Document Intelligence tenant binding differs from the target")
    if attributes.get("tenant_id") != ["media-local"]:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", admin_token, account)
        if status not in (200, 204):
            raise StackError("local Document Intelligence tenant binding could not be installed")

    expected_roles = {}
    for role_name, description in (
        (DOCUMENT_INTELLIGENCE_CATALOG_ROLE, "Read the admitted Document Intelligence provider catalog"),
        (DOCUMENT_INTELLIGENCE_PARSE_ROLE, "Call the admitted Document Intelligence parse and cancel operations"),
    ):
        role = _ensure_local_realm_role(admin_token, role_name, description)
        if not isinstance(role.get("id"), str):
            raise StackError("local Document Intelligence permission role is unavailable")
        expected_roles[role_name] = role
    status, assigned_roles = _api_json(
        "GET", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token)
    if status != 200 or not isinstance(assigned_roles, list):
        raise StackError("local Document Intelligence role readback is unavailable")
    assigned_media_roles = {
        role.get("name") for role in assigned_roles
        if isinstance(role, dict) and isinstance(role.get("name"), str)
        and role["name"].startswith("media:")
    }
    if not assigned_media_roles.issubset(DOCUMENT_INTELLIGENCE_ROLES):
        raise StackError("local Document Intelligence service account has an unapproved DI permission")
    missing_roles = [role for name, role in expected_roles.items() if name not in assigned_media_roles]
    if missing_roles:
        status, _ = _api_json(
            "POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token, missing_roles)
        if status not in (200, 204):
            raise StackError("local Document Intelligence permissions could not be installed")
    status, assigned_roles = _api_json(
        "GET", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token)
    if status != 200 or not isinstance(assigned_roles, list):
        raise StackError("local Document Intelligence permission readback is unavailable")
    assigned_media_roles = {
        role.get("name") for role in assigned_roles
        if isinstance(role, dict) and isinstance(role.get("name"), str)
        and role["name"].startswith("media:")
    }
    if assigned_media_roles != DOCUMENT_INTELLIGENCE_ROLES:
        raise StackError("local Document Intelligence permission readback differs from the pinned contract")

    _assert_document_intelligence_token(state, subject)
    target["documentIntelligenceSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    env["DOCUMENT_INTELLIGENCE_OIDC_SUBJECT"] = subject
    env["DOCUMENT_INTELLIGENCE_OIDC_ISSUER"] = ISSUER
    env["DOCUMENT_INTELLIGENCE_OIDC_JWKS_URI"] = (
        "http://keycloak:8080/realms/ghatana-media/protocol/openid-connect/certs")
    env["DOCUMENT_INTELLIGENCE_OIDC_AUDIENCE"] = DOCUMENT_INTELLIGENCE_AUDIENCE
    env["DOCUMENT_INTELLIGENCE_OIDC_CLIENT_ID"] = DOCUMENT_INTELLIGENCE_CLIENT
    env["DOCUMENT_INTELLIGENCE_OIDC_TENANT_ID"] = "media-local"
    env["DOCUMENT_INTELLIGENCE_OIDC_PURPOSE"] = DOCUMENT_INTELLIGENCE_PURPOSE
    env["DOCUMENT_INTELLIGENCE_OIDC_MAX_LIFETIME_SECONDS"] = "300"
    env["DOCUMENT_INTELLIGENCE_OIDC_CLOCK_SKEW_SECONDS"] = "30"
    env["MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_ID"] = DOCUMENT_INTELLIGENCE_CLIENT
    env["MEDIA_DOCUMENT_INTELLIGENCE_TENANT_ID"] = "media-local"
    env["MEDIA_DOCUMENT_INTELLIGENCE_SERVICE_SUBJECT"] = subject
    env["MEDIA_DOCUMENT_INTELLIGENCE_CLIENT_SECRET_FILE"] = (
        "/run/secrets/media-document-intelligence-client-secret")
    env["MEDIA_DOCUMENT_INTELLIGENCE_TOKEN_URL"] = (
        "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token")
    model_cache_root = DOCUMENT_INTELLIGENCE_MODEL_CACHE
    requested = env.get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED", str(model_cache_root.is_dir()).lower())
    if requested not in {"true", "false"} or (requested == "true" and not model_cache_root.is_dir()):
        raise StackError("Document Intelligence requires an explicit valid setting and available model cache")
    di_enabled = requested == "true"
    env["MEDIA_DOCUMENT_INTELLIGENCE_MODEL_CACHE_ROOT"] = str(model_cache_root)
    env["MEDIA_DOCUMENT_INTELLIGENCE_ENABLED"] = str(di_enabled).lower()
    env["MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT"] = (
        "https://shared-https:9444" if di_enabled else "")
    env["MEDIA_DOCUMENT_INTELLIGENCE_TRUST_ZONE"] = "media-controlled-local"
    env["MEDIA_DOCUMENT_INTELLIGENCE_PROFILE"] = "increment4a-en-v1"
    env["MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_BOUNDARY"] = "LOCAL"
    env["MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_REGION"] = "local"
    env["MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_REF"] = "ghatana.paddleocr"
    env["MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_VERSION"] = "0.1.0"
    env["MEDIA_DOCUMENT_INTELLIGENCE_MODEL_REF"] = "PP-OCRv5-en"
    env["MEDIA_DOCUMENT_INTELLIGENCE_MODEL_VERSION"] = "PP-OCRv5-local-en"
    env["MEDIA_DOCUMENT_INTELLIGENCE_WORKER_CAPABILITY_VERSION"] = "document-intelligence-worker.v1"
    _save_env(state, env)
    return subject


def _ensure_license_registrar_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    target = _load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise StackError("a media-local target is required for verified-license registrar provisioning")
    admin_token = _keycloak_admin_token(env)
    _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LICENSE_REGISTRAR_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) > 1:
        raise StackError("local verified-license registrar client identity is ambiguous")
    secret_path = state / "secrets/media-license-source-registrar-client-secret"
    if not secret_path.exists():
        if clients:
            raise StackError("verified-license registrar exists without its pinned private credential file")
        _write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = _read_private(secret_path, max_bytes=4_096).decode().strip()
    if not secret or any(ord(char) < 0x20 for char in secret):
        raise StackError("local verified-license registrar credential file is invalid")

    if not clients:
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/clients", admin_token,
                              _license_registrar_client(secret))
        if status not in (201, 204):
            raise StackError("local verified-license registrar client could not be created")
        _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LICENSE_REGISTRAR_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local verified-license registrar client was not installed exactly once")
    client_id = clients[0]["id"]
    client = clients[0]
    expected_client = _license_registrar_client(secret)
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType",
                "defaultClientScopes", "standardFlowEnabled", "implicitFlowEnabled",
                "directAccessGrantsEnabled", "serviceAccountsEnabled", "authorizationServicesEnabled"):
        if not _keycloak_client_field_matches(client, key, expected_client[key]):
            raise StackError("local verified-license registrar client differs from its pinned contract")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", admin_token)
    expected_mappers = {mapper["name"]: mapper for mapper in _license_registrar_mappers()}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected_mappers):
        raise StackError("local verified-license registrar protocol mappers do not match the pinned contract")
    for mapper in mappers:
        expected = expected_mappers.get(mapper.get("name"))
        if expected is None or mapper.get("protocolMapper") != expected.get("protocolMapper") \
                or mapper.get("config") != expected.get("config"):
            raise StackError("local verified-license registrar protocol mapper differs from the pinned contract")

    status, account = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", admin_token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local verified-license registrar service-account identity is unavailable")
    subject = account["id"]
    pinned_subject = target.get("licenseRegistrarSubject")
    if pinned_subject is not None and pinned_subject != subject:
        raise StackError("local verified-license registrar subject changed; target trust is not replaced")
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise StackError("local verified-license registrar tenant binding differs from the target")
    if attributes.get("tenant_id") != ["media-local"]:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", admin_token, account)
        if status not in (200, 204):
            raise StackError("local verified-license registrar tenant binding could not be installed")
    role = _ensure_local_realm_role(
        admin_token, LICENSE_REGISTRAR_ROLE,
        "Exact-version verified-license PROCESSING registrar workload")
    if not isinstance(role.get("id"), str):
        raise StackError("local verified-license registrar permission role is unavailable")
    status, assigned_roles = _api_json(
        "GET", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token)
    if status != 200 or not isinstance(assigned_roles, list):
        raise StackError("local verified-license registrar role readback is unavailable")
    if not any(isinstance(item, dict) and item.get("id") == role["id"] for item in assigned_roles):
        status, _ = _api_json(
            "POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token, [role])
        if status not in (200, 204):
            raise StackError("local verified-license registrar permission could not be installed")
    _assert_license_registrar_token(state, subject)
    target["licenseRegistrarSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    env["MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"] = subject
    env["MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE"] = "/run/media/verified-source-license-catalog.json"
    _save_env(state, env)
    return subject


def _ensure_product_license_registrar_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    target = _load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise StackError("a media-local target is required for product verified-license registrar provisioning")
    admin_token = _keycloak_admin_token(env)
    _, clients = _api_json(
        "GET", f"/admin/realms/{REALM}/clients?clientId={PRODUCT_LICENSE_REGISTRAR_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) > 1:
        raise StackError("local product verified-license registrar client identity is ambiguous")
    secret_path = state / "secrets/media-product-license-registrar-client-secret"
    if not secret_path.exists():
        if clients:
            raise StackError("product verified-license registrar exists without its pinned private credential file")
        _write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = _read_private(secret_path, max_bytes=4_096).decode().strip()
    if not secret or any(ord(char) < 0x20 for char in secret):
        raise StackError("local product verified-license registrar credential file is invalid")

    if not clients:
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/clients", admin_token,
                              _product_license_registrar_client(secret))
        if status not in (201, 204):
            raise StackError("local product verified-license registrar client could not be created")
        _, clients = _api_json(
            "GET", f"/admin/realms/{REALM}/clients?clientId={PRODUCT_LICENSE_REGISTRAR_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local product verified-license registrar client was not installed exactly once")
    client_id = clients[0]["id"]
    expected_client = _product_license_registrar_client(secret)
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType",
                "defaultClientScopes", "standardFlowEnabled", "implicitFlowEnabled",
                "directAccessGrantsEnabled", "serviceAccountsEnabled", "authorizationServicesEnabled"):
        if not _keycloak_client_field_matches(clients[0], key, expected_client[key]):
            raise StackError("local product verified-license registrar client differs from its pinned contract")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", admin_token)
    expected_mappers = {mapper["name"]: mapper for mapper in _product_license_registrar_mappers()}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected_mappers):
        raise StackError("local product verified-license registrar protocol mappers do not match the pinned contract")
    for mapper in mappers:
        expected = expected_mappers.get(mapper.get("name"))
        if expected is None or mapper.get("protocolMapper") != expected.get("protocolMapper") \
                or mapper.get("config") != expected.get("config"):
            raise StackError("local product verified-license registrar mapper differs from the pinned contract")

    status, account = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", admin_token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local product verified-license registrar service-account identity is unavailable")
    subject = account["id"]
    pinned_subject = target.get("productLicenseRegistrarSubject")
    if pinned_subject is not None and pinned_subject != subject:
        raise StackError("local product registrar subject changed; target trust is not replaced")
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise StackError("local product registrar tenant binding differs from the target")
    if attributes.get("tenant_id") != ["media-local"]:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", admin_token, account)
        if status not in (200, 204):
            raise StackError("local product registrar tenant binding could not be installed")
    registrar_roles = (
        (PRODUCT_LICENSE_REGISTRAR_ROLE,
         "Catalog-scoped product upload PROCESSING authorization workload"),
        (PRODUCT_LICENSE_REVOKE_ROLE,
         "Exact catalog-backed product license revocation workload"),
    )
    role_records = []
    for role_name, description in registrar_roles:
        role = _ensure_local_realm_role(admin_token, role_name, description)
        if not isinstance(role.get("id"), str):
            raise StackError("local product registrar permission role is unavailable")
        role_records.append(role)
    status, assigned_roles = _api_json(
        "GET", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token)
    if status != 200 or not isinstance(assigned_roles, list):
        raise StackError("local product registrar role readback is unavailable")
    missing_roles = [role for role in role_records
                     if not any(isinstance(item, dict) and item.get("id") == role["id"]
                                for item in assigned_roles)]
    if missing_roles:
        status, _ = _api_json(
            "POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token, missing_roles)
        if status not in (200, 204):
            raise StackError("local product registrar permission could not be installed")
    _assert_product_license_registrar_token(state, subject)
    target["productLicenseRegistrarSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    env.update({
        "MEDIA_LICENSE_REGISTRAR_SUBJECT": subject,
        "MEDIA_LICENSE_SOURCE_CATALOG_FILE": "/run/media/verified-source-license-catalog.json",
        "MEDIA_LICENSE_EVIDENCE_ROOT": "/run/media/license-evidence",
        "MEDIA_LICENSE_REGISTRAR_TOKEN_URL":
            f"https://shared-https:9443/realms/{REALM}/protocol/openid-connect/token",
        "MEDIA_LICENSE_REGISTRAR_CLIENT_ID": PRODUCT_LICENSE_REGISTRAR_CLIENT,
        "MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE":
            "/run/secrets/media-product-license-registrar-client-secret",
    })
    _save_env(state, env)
    return subject


def _ensure_license_ingester_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    target = _load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise StackError("a media-local target is required for licensed-source ingester provisioning")
    admin_token = _keycloak_admin_token(env)
    _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LICENSE_INGESTER_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) > 1:
        raise StackError("local licensed-source ingester client identity is ambiguous")
    secret_path = state / "secrets/media-licensed-source-ingester-client-secret"
    if not secret_path.exists():
        if clients:
            raise StackError("licensed-source ingester exists without its pinned private credential file")
        _write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = _read_private(secret_path, max_bytes=4_096).decode().strip()
    if not secret or any(ord(char) < 0x20 for char in secret):
        raise StackError("local licensed-source ingester credential file is invalid")

    if not clients:
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/clients", admin_token,
                              _license_ingester_client(secret))
        if status not in (201, 204):
            raise StackError("local licensed-source ingester client could not be created")
        _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LICENSE_INGESTER_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local licensed-source ingester client was not installed exactly once")
    client_id = clients[0]["id"]
    expected_client = _license_ingester_client(secret)
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType",
                "defaultClientScopes", "standardFlowEnabled", "implicitFlowEnabled",
                "directAccessGrantsEnabled", "serviceAccountsEnabled", "authorizationServicesEnabled"):
        if not _keycloak_client_field_matches(clients[0], key, expected_client[key]):
            raise StackError("local licensed-source ingester client differs from its pinned contract")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", admin_token)
    expected_mappers = {mapper["name"]: mapper for mapper in _license_ingester_mappers()}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected_mappers):
        raise StackError("local licensed-source ingester protocol mappers do not match the pinned contract")
    for mapper in mappers:
        expected = expected_mappers.get(mapper.get("name"))
        if expected is None or mapper.get("protocolMapper") != expected.get("protocolMapper") \
                or mapper.get("config") != expected.get("config"):
            raise StackError("local licensed-source ingester protocol mapper differs from the pinned contract")

    status, account = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", admin_token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local licensed-source ingester service-account identity is unavailable")
    subject = account["id"]
    pinned_subject = target.get("licensedSourceIngesterSubject")
    if pinned_subject is not None and pinned_subject != subject:
        raise StackError("local licensed-source ingester subject changed; target trust is not replaced")
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise StackError("local licensed-source ingester tenant binding differs from the target")
    if attributes.get("tenant_id") != ["media-local"]:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", admin_token, account)
        if status not in (200, 204):
            raise StackError("local licensed-source ingester tenant binding could not be installed")
    status, current_roles = _api_json(
        "GET", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token)
    if status != 200 or not isinstance(current_roles, list):
        raise StackError("local licensed-source ingester role readback is unavailable")
    assigned = {item.get("name") for item in current_roles if isinstance(item, dict)}
    for role_name in LICENSE_INGESTER_ROLES:
        if role_name in assigned:
            continue
        role = _ensure_local_realm_role(
            admin_token, role_name, "Narrow local DEV artifact and project access for licensed inputs")
        if not isinstance(role.get("id"), str):
            raise StackError("licensed-source ingester permission role is unavailable")
        status, _ = _api_json(
            "POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", admin_token, [role])
        if status not in (200, 204):
            raise StackError("licensed-source ingester permission could not be installed")
    _assert_license_ingester_token(state, subject)
    target["licensedSourceIngesterSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    env["MEDIA_DEV_LICENSE_INPUT_SUBJECT"] = subject
    _save_env(state, env)
    return subject


def _ensure_lifecycle_subscriber_identity(state: pathlib.Path, env: dict[str, str]) -> str:
    target = _load_json(state / "target.json")
    if not target.get("targetBindingRef") or not target.get("databaseSystemIdentifier"):
        raise StackError("local target must be database-bound before subscriber identity provisioning")
    admin_token = _keycloak_admin_token(env)
    _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LIFECYCLE_SUBSCRIBER_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) > 1:
        raise StackError("local lifecycle subscriber client identity is ambiguous")
    secret_path = state / "secrets/media-lifecycle-subscriber-client-secret"
    if not secret_path.exists():
        if clients:
            raise StackError("lifecycle subscriber client exists without its pinned private credential file")
        _write_private(secret_path, secrets.token_hex(32), 0o400, exclusive=True)
    secret = _read_private(secret_path, max_bytes=4_096).decode().strip()
    if not secret or any(ord(c) < 0x20 for c in secret):
        raise StackError("local lifecycle subscriber credential file is invalid")

    if not clients:
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/clients", admin_token,
                              _lifecycle_subscriber_client(secret))
        if status not in (201, 204):
            raise StackError("local lifecycle subscriber client could not be created")
        _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId={LIFECYCLE_SUBSCRIBER_CLIENT}", admin_token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local lifecycle subscriber client was not installed exactly once")
    client = clients[0]
    client_id = client["id"]
    expected_client = _lifecycle_subscriber_client(secret)
    for key in ("clientId", "enabled", "protocol", "publicClient", "clientAuthenticatorType",
                "defaultClientScopes", "standardFlowEnabled", "implicitFlowEnabled",
                "directAccessGrantsEnabled", "serviceAccountsEnabled", "authorizationServicesEnabled"):
        if not _keycloak_client_field_matches(client, key, expected_client[key]):
            raise StackError("local lifecycle subscriber client differs from its pinned contract")
    status, mappers = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/protocol-mappers/models", admin_token)
    expected_mappers = {mapper["name"]: mapper for mapper in _lifecycle_subscriber_mappers()}
    if status != 200 or not isinstance(mappers, list) or len(mappers) != len(expected_mappers):
        raise StackError("local lifecycle subscriber protocol mappers do not match the pinned contract")
    for mapper in mappers:
        expected = expected_mappers.get(mapper.get("name"))
        if expected is None or mapper.get("protocolMapper") != expected.get("protocolMapper") \
                or mapper.get("config") != expected.get("config"):
            raise StackError("local lifecycle subscriber protocol mapper differs from its pinned contract")

    status, account = _api_json(
        "GET", f"/admin/realms/{REALM}/clients/{client_id}/service-account-user", admin_token)
    if status != 200 or not isinstance(account, dict) or not isinstance(account.get("id"), str):
        raise StackError("local lifecycle subscriber service-account identity is unavailable")
    subject = account["id"]
    target_subject = target.get("lifecycleSubscriberSubject")
    if target_subject is not None and target_subject != subject:
        raise StackError("local lifecycle subscriber subject changed; target trust is not replaced")
    attributes = account.get("attributes") or {}
    if attributes.get("tenant_id") not in (None, ["media-local"]):
        raise StackError("local lifecycle subscriber tenant binding differs from the target")
    if attributes.get("tenant_id") != ["media-local"]:
        account["attributes"] = {**attributes, "tenant_id": ["media-local"]}
        status, _ = _api_json("PUT", f"/admin/realms/{REALM}/users/{subject}", admin_token, account)
        if status not in (200, 204):
            raise StackError("local lifecycle subscriber tenant binding could not be installed")
    _assert_lifecycle_subscriber_token(state, subject)
    target["lifecycleSubscriberSubject"] = subject
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    return subject


def _owner_workspace_request(state: pathlib.Path, username: str) -> dict:
    if not re.fullmatch(r"[A-Za-z0-9._-]{3,64}", username):
        raise StackError("owner username must be 3-64 safe characters")
    owner_stem = hashlib.sha256(username.encode()).hexdigest()[:16]
    owner_dir = state / "owners"
    update_path = owner_dir / f"{owner_stem}-membership-request-r2.json"
    multimodal_update_path = owner_dir / f"{owner_stem}-membership-request-r3.json"
    original_path = owner_dir / f"{owner_stem}-membership-request.json"
    direct_vision_path = owner_dir / f"{owner_stem}-membership-request-vision-r2.json"
    vision_path = owner_dir / f"{owner_stem}-membership-request-r4.json"
    if original_path.exists():
        original = _load_json(original_path)
        if original.get("scopes") == VISION_OWNER_SCOPES or direct_vision_path.exists():
            principal = original.get("principalId")
            if not isinstance(principal, str) or any(
                    path.exists() for path in (update_path, multimodal_update_path, vision_path)):
                raise StackError("saved vision owner membership has conflicting revisions")
            original_scopes = original.get("scopes")
            if original_scopes not in (OWNER_SCOPES, VISION_OWNER_SCOPES):
                raise StackError("saved vision owner membership has unexpected initial scopes")
            _validate_owner_membership_request(original, "media-local", principal,
                                               expected_revision="0", scopes=original_scopes)
            if not direct_vision_path.exists():
                return original
            if original_scopes != OWNER_SCOPES:
                raise StackError("saved vision owner membership has an unexpected extra revision")
            request = _load_json(direct_vision_path)
            _validate_owner_membership_request(request, "media-local", principal,
                                               expected_revision="1", scopes=VISION_OWNER_SCOPES)
            if (any(request.get(field) != original.get(field) for field in
                    ("tenantId", "workspaceId", "principalId", "expiresAt"))
                    or request.get("requestId") == original.get("requestId")):
                raise StackError("saved vision scope update differs from the prior membership binding")
            return request
    if multimodal_update_path.exists():
        original = _load_json(original_path)
        request = _load_json(multimodal_update_path)
        prior = _load_json(update_path)
        principal = original.get("principalId")
        if not isinstance(principal, str):
            raise StackError("saved owner membership request is not bound to the local owner workspace")
        _validate_owner_membership_request(prior, "media-local", principal,
                                           expected_revision="1", scopes=PRE_MULTIMODAL_OWNER_SCOPES)
        _validate_owner_membership_request(request, "media-local", principal,
                                           expected_revision="2", scopes=OWNER_SCOPES)
        for field in ("tenantId", "workspaceId", "principalId", "expiresAt"):
            if request.get(field) != original.get(field) or prior.get(field) != original.get(field):
                raise StackError("saved owner scope update differs from the original membership binding")
        if request.get("requestId") == prior.get("requestId"):
            raise StackError("saved owner multimodal scope update reuses the prior membership request ID")
        if vision_path.exists():
            vision = _load_json(vision_path)
            _validate_owner_membership_request(vision, "media-local", principal,
                                               expected_revision="3", scopes=VISION_OWNER_SCOPES)
            if (any(vision.get(field) != request.get(field) for field in
                    ("tenantId", "workspaceId", "principalId", "expiresAt"))
                    or vision.get("requestId") == request.get("requestId")):
                raise StackError("saved vision scope update differs from the prior membership binding")
            return vision
        return request
    if update_path.exists():
        original = _load_json(original_path)
        request = _load_json(update_path)
        principal = original.get("principalId")
        if not isinstance(principal, str):
            raise StackError("saved owner membership request is not bound to the local owner workspace")
        scopes = request.get("scopes")
        if scopes not in (PRE_MULTIMODAL_OWNER_SCOPES, OWNER_SCOPES):
            raise StackError("saved owner membership request is not bound to the local owner workspace")
        _validate_owner_membership_request(request, "media-local", principal,
                                           expected_revision="1", scopes=scopes)
        for field in ("tenantId", "workspaceId", "principalId", "expiresAt"):
            if request.get(field) != original.get(field):
                raise StackError("saved owner scope update differs from the original membership binding")
        return request
    request_path = original_path
    request = _load_json(request_path)
    principal = request.get("principalId")
    issuer_principal_prefix = "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":"
    if not isinstance(principal, str) or not principal.startswith(issuer_principal_prefix) \
            or not principal[len(issuer_principal_prefix):]:
        raise StackError("saved owner membership request is not bound to the local owner workspace")
    scopes = request.get("scopes")
    if scopes not in (LEGACY_OWNER_SCOPES, PRE_MULTIMODAL_OWNER_SCOPES, OWNER_SCOPES):
        raise StackError("saved owner membership request is not bound to the local owner workspace")
    _validate_owner_membership_request(request, "media-local", principal,
                                       expected_revision="0", scopes=scopes)
    return request


def _validate_owner_membership_request(
        request: dict, tenant: str, principal: str, *, expected_revision: str = "0",
        scopes: list[str] = OWNER_SCOPES) -> None:
    issuer_principal_prefix = "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":"
    expected = {
        "action": "grant",
        "tenantId": tenant,
        "workspaceId": _workspace_id(tenant, principal),
        "principalId": principal,
        "expectedRevision": expected_revision,
        "scopes": scopes,
    }
    if (tenant != "media-local" or not principal.startswith(issuer_principal_prefix)
            or not principal[len(issuer_principal_prefix):]
            or any(request.get(key) != value for key, value in expected.items())):
        raise StackError("saved owner membership request is not bound to the local owner workspace")
    try:
        request_id = uuid.UUID(request.get("requestId", ""))
        expiry = dt.datetime.fromisoformat(request.get("expiresAt", "").replace("Z", "+00:00"))
    except (ValueError, AttributeError, TypeError) as exc:
        raise StackError("saved owner membership request is incomplete") from exc
    if (str(request_id) != request.get("requestId") or request.get("expectedRevision") != expected_revision
            or expiry.tzinfo is None or expiry <= dt.datetime.now(dt.timezone.utc)):
        raise StackError("saved owner membership request is stale or malformed")


def _owner_scope_update_request(state: pathlib.Path, username: str, original: dict, *,
                                allow_new_revision: bool = True) -> dict:
    owner_stem = hashlib.sha256(username.encode()).hexdigest()[:16]
    prior_update_path = state / "owners" / f"{owner_stem}-membership-request-r2.json"
    next_update_path = state / "owners" / f"{owner_stem}-membership-request-r3.json"
    principal = original.get("principalId")
    if not isinstance(principal, str):
        raise StackError("saved owner membership request is not bound to the local owner workspace")
    original_scopes = original.get("scopes")
    if original_scopes not in (LEGACY_OWNER_SCOPES, PRE_MULTIMODAL_OWNER_SCOPES):
        raise StackError("saved owner membership request is not bound to the local owner workspace")
    _validate_owner_membership_request(original, "media-local", principal,
                                       expected_revision="0", scopes=original_scopes)
    if prior_update_path.exists():
        prior = _load_json(prior_update_path)
        prior_scopes = prior.get("scopes")
        if prior_scopes not in (PRE_MULTIMODAL_OWNER_SCOPES, OWNER_SCOPES):
            raise StackError("saved owner scope update has an unexpected scope set")
        prior_revision = "1"
        _validate_owner_membership_request(prior, "media-local", principal,
                                           expected_revision=prior_revision, scopes=prior_scopes)
        for field in ("tenantId", "workspaceId", "principalId", "expiresAt"):
            if prior.get(field) != original.get(field):
                raise StackError("saved owner scope update differs from the original membership binding")
        if prior_scopes == OWNER_SCOPES:
            if next_update_path.exists():
                raise StackError("saved owner multimodal scope update has an unexpected extra revision")
            return prior
        if not allow_new_revision and not next_update_path.exists():
            return prior
        expected_revision = "2"
        update_path = next_update_path
        binding = prior
    else:
        expected_revision = "1"
        update_path = prior_update_path
        binding = original
    if update_path.exists():
        update = _load_json(update_path)
        _validate_owner_membership_request(update, "media-local", principal,
                                           expected_revision=expected_revision, scopes=OWNER_SCOPES)
        for field in ("tenantId", "workspaceId", "principalId", "expiresAt"):
            if update.get(field) != binding.get(field):
                raise StackError("saved owner scope update differs from the prior membership binding")
        if update.get("requestId") == binding.get("requestId"):
            raise StackError("saved owner scope update reuses the prior membership request ID")
        return update
    update = {
        **(prior if prior_update_path.exists() else original),
        "requestId": str(uuid.uuid4()),
        "expectedRevision": expected_revision,
        "scopes": OWNER_SCOPES,
    }
    _write_private(update_path, json.dumps(update, indent=2, sort_keys=True) + "\n", 0o400, exclusive=True)
    return update


def _membership_grant_readback(result: subprocess.CompletedProcess, request: dict, target: dict) -> dict:
    target_binding_ref = target.get("targetBindingRef")
    request_scopes = request.get("scopes")
    expected_revision = request.get("expectedRevision")
    expected_readback_revision = None
    if isinstance(expected_revision, str) and re.fullmatch(r"0|[1-9][0-9]{0,19}", expected_revision):
        revision = int(expected_revision)
        if revision < 18_446_744_073_709_551_615:
            expected_readback_revision = str(revision + 1)
    if (request.get("action") != "grant" or request.get("tenantId") != "media-local"
            or not isinstance(request.get("workspaceId"), str)
            or not isinstance(request.get("principalId"), str)
            or not isinstance(request_scopes, list)
            or any(not isinstance(scope, str) for scope in request_scopes)
            or len(request_scopes) != len(set(request_scopes))
            or expected_readback_revision is None
            or not isinstance(target_binding_ref, str)
            or not re.fullmatch(r"sha256:[0-9a-f]{64}", target_binding_ref)):
        raise StackError("membership grant request or current target binding is invalid")
    try:
        response = json.loads(result.stdout or b"{}")
    except (ValueError, TypeError) as exc:
        raise StackError("Shared membership administrator returned an unreadable result") from exc
    readback = response.get("readback") if isinstance(response, dict) else None
    if (result.returncode != 0 or not isinstance(response, dict)
            or response.get("status") not in ("APPLIED", "REPLAYED")
            or not isinstance(readback, dict)
            or readback.get("action") != "GRANT"
            or readback.get("membershipRevision") != expected_readback_revision
            or readback.get("membershipState") != "ACTIVE"
            or not _same_duplicate_free_scope_set(readback.get("scopes"), request_scopes)
            or readback.get("targetBindingRef") != target_binding_ref):
        raise StackError("exact target-bound membership grant was not read back")
    # Shared's bounded safe readback intentionally omits tenant, workspace and principal IDs.
    # The exact saved request is validated before submission; the response confirms its grant
    # action/scopes remain ACTIVE on this immutable target binding.
    return readback


def _same_duplicate_free_scope_set(readback_scopes: object, request_scopes: list[str]) -> bool:
    if not isinstance(readback_scopes, list) or any(not isinstance(scope, str) for scope in readback_scopes):
        return False
    return (len(readback_scopes) == len(set(readback_scopes))
            and set(readback_scopes) == set(request_scopes))


def _apply_membership_grant(state: pathlib.Path, shared_root: pathlib.Path,
                            request: dict, target: dict) -> dict:
    result = _compose(state, shared_root,
        ["exec", "--user", "0:0", "-T", "auth-gateway", "/app/bin/auth-gateway", "--workspace-membership-admin"],
        input_bytes=json.dumps(request, separators=(",", ":")).encode(), timeout=60, check=False)
    return _membership_grant_readback(result, request, target)


def _stage_lifecycle_subscriber_disabled(env: dict[str, str]) -> None:
    env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"] = "false"
    env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"] = ""


def _owner_policy_snapshot_configuration(env: dict[str, str]) -> tuple[str, str] | None:
    host_path_value = env.get("MEDIA_POLICY_SNAPSHOT_HOST_PATH", "")
    expected_digest = env.get("MEDIA_POLICY_SNAPSHOT_SHA256", "")
    if not host_path_value and not expected_digest:
        return None
    if not host_path_value or not expected_digest:
        raise StackError("owner policy snapshot path and SHA-256 must be configured together")
    if not re.fullmatch(r"[0-9a-f]{64}", expected_digest):
        raise StackError("MEDIA_POLICY_SNAPSHOT_SHA256 must be 64 lowercase hexadecimal characters")
    host_path = pathlib.Path(host_path_value)
    if not host_path.is_absolute():
        raise StackError("MEDIA_POLICY_SNAPSHOT_HOST_PATH must be absolute")
    nofollow = getattr(os, "O_NOFOLLOW", None)
    if nofollow is None:
        raise StackError("owner policy snapshot validation requires no-follow file opens")
    try:
        descriptor = os.open(host_path, os.O_RDONLY | nofollow
                             | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NONBLOCK", 0))
    except (OSError, ValueError) as exc:
        raise StackError("owner policy snapshot must be an existing regular non-symlink file") from exc
    try:
        with os.fdopen(descriptor, "rb") as snapshot:
            metadata = os.fstat(snapshot.fileno())
            if not stat.S_ISREG(metadata.st_mode):
                raise StackError("owner policy snapshot must be an existing regular non-symlink file")
            if metadata.st_size > MAX_OWNER_POLICY_SNAPSHOT_BYTES:
                raise StackError("owner policy snapshot must be no larger than 1 MiB")
            digest = hashlib.sha256()
            total_bytes = 0
            while chunk := snapshot.read(65536):
                total_bytes += len(chunk)
                if total_bytes > MAX_OWNER_POLICY_SNAPSHOT_BYTES:
                    raise StackError("owner policy snapshot must be no larger than 1 MiB")
                digest.update(chunk)
    except OSError as exc:
        raise StackError("owner policy snapshot could not be read safely") from exc
    if not secrets.compare_digest(digest.hexdigest(), expected_digest):
        raise StackError("owner policy snapshot SHA-256 does not match")
    return str(host_path.absolute()), expected_digest


def _reject_duplicate_json_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key")
        result[key] = value
    return result


def _expected_source_rights_target(target: dict, env: dict[str, str]) -> dict[str, object]:
    target_id = target.get("id")
    database = target.get("mediaDatabase")
    bucket = target.get("bucket")
    if (not isinstance(target_id, str) or not re.fullmatch(r"[0-9a-f]{16}", target_id)
            or database != "media_" + target_id or bucket != "media-local-" + target_id):
        raise StackError("local source-rights target identity is invalid")
    expected_jdbc = f"jdbc:postgresql://db:5432/{database}?sslmode=verify-full&sslrootcert=/run/media/ca.crt"
    if env.get("MEDIA_DB_URL") != expected_jdbc or env.get("MEDIA_BUCKET") != bucket:
        raise StackError("local source-rights database or bucket binding changed")
    return {
        "environment": "development",
        "postgresHost": "db",
        "postgresPort": 5432,
        "postgresDatabase": database,
        "s3Endpoint": LOCAL_MEDIA_S3_ENDPOINT,
        "s3Bucket": bucket,
        "s3Prefix": LOCAL_MEDIA_S3_PREFIX,
    }


def _parse_source_rights_allowlist(raw: bytes, expected_target: dict[str, object]) -> None:
    if not raw or len(raw) > MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES:
        raise StackError("source-rights target allowlist is empty or too large")
    try:
        document = json.loads(raw.decode("utf-8"), object_pairs_hook=_reject_duplicate_json_keys)
    except (UnicodeError, json.JSONDecodeError, ValueError) as exc:
        raise StackError("source-rights target allowlist JSON is malformed") from exc
    if (not isinstance(document, dict) or set(document) != {"schema", "targets"}
            or document.get("schema") != SOURCE_RIGHTS_ALLOWLIST_SCHEMA):
        raise StackError("source-rights target allowlist schema is invalid")
    targets = document.get("targets")
    if not isinstance(targets, list) or len(targets) != 1:
        raise StackError("source-rights target allowlist must contain exactly this local target")
    entry = targets[0]
    if not isinstance(entry, dict) or set(entry) != set(expected_target):
        raise StackError("source-rights target allowlist fields are invalid")
    if type(entry.get("postgresPort")) is not int or entry != expected_target:
        raise StackError("source-rights target allowlist does not match this isolated target")


def _read_root_owned_source_rights_allowlist(path: pathlib.Path) -> bytes:
    if not path.is_absolute() or path != pathlib.Path(os.path.normpath(str(path))):
        raise StackError("source-rights allowlist path must be absolute and normalized")
    current = pathlib.Path(path.anchor)
    try:
        root_metadata = current.lstat()
    except OSError as exc:
        raise StackError("source-rights allowlist root path is unavailable") from exc
    if not stat.S_ISDIR(root_metadata.st_mode) or root_metadata.st_uid != 0 or root_metadata.st_mode & 0o022:
        raise StackError("source-rights allowlist root path must be root-owned and not group/world writable")
    for index, segment in enumerate(path.parts[1:]):
        current = current / segment
        try:
            metadata = current.lstat()
        except OSError as exc:
            raise StackError("source-rights allowlist path is unavailable or unsafe") from exc
        final = index == len(path.parts[1:]) - 1
        if stat.S_ISLNK(metadata.st_mode) or metadata.st_uid != 0 or metadata.st_mode & 0o022:
            raise StackError("source-rights allowlist path must be root-owned and not group/world writable")
        if final:
            if (not stat.S_ISREG(metadata.st_mode) or metadata.st_size < 1
                    or metadata.st_size > MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES
                    or not metadata.st_mode & 0o400):
                raise StackError("source-rights allowlist must be a readable regular file no larger than 16 KiB")
        elif not stat.S_ISDIR(metadata.st_mode):
            raise StackError("source-rights allowlist parent path is not a directory")

    nofollow = getattr(os, "O_NOFOLLOW", None)
    if nofollow is None:
        raise StackError("source-rights allowlist validation requires no-follow file opens")
    try:
        descriptor = os.open(path, os.O_RDONLY | nofollow
                             | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NONBLOCK", 0))
    except (OSError, ValueError) as exc:
        raise StackError("source-rights allowlist must be an existing readable regular file") from exc
    try:
        with os.fdopen(descriptor, "rb") as source:
            metadata = os.fstat(source.fileno())
            if (not stat.S_ISREG(metadata.st_mode) or metadata.st_uid != 0
                    or metadata.st_mode & 0o022 or metadata.st_size < 1
                    or metadata.st_size > MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES
                    or not metadata.st_mode & 0o400):
                raise StackError("source-rights allowlist file ownership or permissions are unsafe")
            raw = source.read(MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES + 1)
            if len(raw) > MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES:
                raise StackError("source-rights allowlist must be no larger than 16 KiB")
            return raw
    except OSError as exc:
        raise StackError("source-rights allowlist could not be read safely") from exc


def _source_rights_allowlist_configuration(env: dict[str, str], target: dict) -> str | None:
    configured_path = env.get(SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV, "")
    if configured_path == "":
        return None
    if (configured_path != configured_path.strip()
            or "$" in configured_path
            or any(ord(character) < 0x20 or ord(character) == 0x7f for character in configured_path)):
        raise StackError(f"{SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV} contains unsafe whitespace or characters")
    host_path = pathlib.Path(configured_path)
    if not host_path.is_absolute():
        raise StackError(f"{SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV} must be absolute")
    if not SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE.is_file():
        raise StackError("source-rights target allowlist Compose override is unavailable")
    raw = _read_root_owned_source_rights_allowlist(host_path)
    _parse_source_rights_allowlist(raw, _expected_source_rights_target(target, env))
    return str(host_path)


def _require_lifecycle_subscriber_policy_configuration(
        env: dict[str, str]) -> tuple[str, str] | None:
    snapshot = _owner_policy_snapshot_configuration(env)
    if snapshot is not None and not OWNER_POLICY_COMPOSE_FILE.is_file():
        raise StackError("owner policy snapshot Compose override is unavailable")
    enabled = env.get("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED", "false")
    if enabled == "true" and snapshot is None:
        raise StackError(
            "native lifecycle subscriber requires an owner policy snapshot path and SHA-256")
    if enabled not in ("true", "false"):
        raise StackError("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED must be exactly true or false")
    return snapshot


def _lifecycle_subscriber_membership_request(
        state: pathlib.Path, target: dict, owner_request: dict, subject: str) -> dict:
    if not target.get("targetBindingRef") or not target.get("databaseSystemIdentifier"):
        raise StackError("local target must be database-bound before subscriber membership provisioning")
    principal = "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":" + subject
    path = state / "secrets/media-lifecycle-subscriber-membership-request.json"
    expected = {
        "action": "grant",
        "tenantId": "media-local",
        "workspaceId": owner_request["workspaceId"],
        "principalId": principal,
        "expectedRevision": "0",
        "scopes": LIFECYCLE_SUBSCRIBER_SCOPES,
    }
    if path.exists():
        saved = _load_json(path)
        if any(saved.get(key) != value for key, value in expected.items()):
            raise StackError("saved lifecycle subscriber membership request binding changed")
        try:
            request_id = uuid.UUID(saved.get("requestId", ""))
            expiry = dt.datetime.fromisoformat(saved.get("expiresAt", "").replace("Z", "+00:00"))
        except (ValueError, AttributeError, TypeError) as exc:
            raise StackError("saved lifecycle subscriber membership request is incomplete") from exc
        if (str(request_id) != saved.get("requestId") or expiry.tzinfo is None
                or expiry <= dt.datetime.now(dt.timezone.utc)):
            raise StackError("saved lifecycle subscriber membership request is stale or malformed")
        return saved
    expires = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=30)).isoformat().replace("+00:00", "Z")
    request = {**expected, "requestId": str(uuid.uuid4()), "expiresAt": expires}
    _write_private(path, json.dumps(request, indent=2, sort_keys=True) + "\n", 0o400, exclusive=True)
    return request


def _license_ingester_membership_request(state: pathlib.Path, target: dict, subject: str) -> dict:
    target_binding_ref = target.get("targetBindingRef")
    if (target.get("tenant") != "media-local"
            or not isinstance(target_binding_ref, str)
            or not re.fullmatch(r"sha256:[0-9a-f]{64}", target_binding_ref)
            or not isinstance(target.get("databaseSystemIdentifier"), str)
            or not target["databaseSystemIdentifier"]
            or not isinstance(subject, str) or not subject or target.get("licensedSourceIngesterSubject") != subject):
        raise StackError("database-bound media-local target is required for licensed-source membership")
    principal = "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":" + subject
    workspace = _workspace_id("media-local", principal)
    path = state / "secrets/media-licensed-source-ingester-membership-request.json"
    expected_binding = {
        "action": "grant",
        "tenantId": "media-local",
        "workspaceId": workspace,
        "principalId": principal,
        "scopes": LICENSE_INGESTER_SCOPES,
    }
    revision_value = target.get("licensedSourceIngesterMembershipRevision", "0")
    if (not isinstance(revision_value, str)
            or not re.fullmatch(r"0|[1-9][0-9]{0,19}", revision_value)
            or int(revision_value) > 18_446_744_073_709_551_615):
        raise StackError("saved licensed-source membership revision is invalid")
    current_revision = int(revision_value)
    if path.exists():
        saved = _load_json(path)
        if any(saved.get(key) != value for key, value in expected_binding.items()):
            raise StackError("saved licensed-source membership request binding changed")
        try:
            request_id = uuid.UUID(saved.get("requestId", ""))
            expiry = dt.datetime.fromisoformat(saved.get("expiresAt", "").replace("Z", "+00:00"))
            saved_revision = saved.get("expectedRevision")
        except (ValueError, AttributeError, TypeError) as exc:
            raise StackError("saved licensed-source membership request is incomplete") from exc
        if (not isinstance(saved_revision, str)
                or not re.fullmatch(r"0|[1-9][0-9]{0,19}", saved_revision)
                or int(saved_revision) > 18_446_744_073_709_551_615):
            raise StackError("saved licensed-source membership revision is invalid")
        remaining = expiry - dt.datetime.now(dt.timezone.utc) if expiry.tzinfo is not None else dt.timedelta(0)
        if (request_id.version != 4 or str(request_id) != saved.get("requestId")
                or expiry.tzinfo is None or remaining > dt.timedelta(days=30, minutes=1)):
            raise StackError("saved licensed-source membership request is stale or malformed")
        if remaining > dt.timedelta(0):
            # Exact replays remain valid after the local target has recorded the successful
            # grant's next revision. A request older than one revision indicates drift.
            if ("licensedSourceIngesterMembershipRevision" in target
                    and int(saved_revision) not in {current_revision, max(0, current_revision - 1)}):
                raise StackError("saved licensed-source membership request revision is stale")
            return saved
        # The old request is no longer current. Rebase it on the last confirmed revision
        # (or on its own applied revision when upgrading state created before revision
        # readback was persisted), then issue a fresh request ID and finite expiry.
        if "licensedSourceIngesterMembershipRevision" not in target:
            current_revision = int(saved_revision) + 1
        if current_revision >= 18_446_744_073_709_551_615:
            raise StackError("licensed-source membership revision cannot be renewed")
    expected = {**expected_binding, "expectedRevision": str(current_revision)}
    expires = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=30)).isoformat().replace("+00:00", "Z")
    request = {**expected, "requestId": str(uuid.uuid4()), "expiresAt": expires}
    _write_private(path, json.dumps(request, indent=2, sort_keys=True) + "\n", 0o400,
                   exclusive=not path.exists())
    return request


def lifecycle_subscriber_target(state: pathlib.Path, shared_root: pathlib.Path, owner_username: str) -> None:
    target = _load_json(state / "target.json")
    if (target.get("tenant") != "media-local" or target.get("databaseSystemIdentifier") is None
            or not isinstance(target.get("targetBindingRef"), str)):
        raise StackError("database-bound media-local target is required")
    env = _env_values(state)
    shared_root = shared_root.resolve(strict=True)
    if str(shared_root) != target.get("sharedRoot"):
        raise StackError("Shared Compose root changed from the initialized target")
    _verify_compose_paths(state, shared_root)
    owner_request = _owner_workspace_request(state, owner_username)
    _apply_membership_grant(state, shared_root, owner_request, target)
    subject = _ensure_lifecycle_subscriber_identity(state, env)
    target = _load_json(state / "target.json")
    request = _lifecycle_subscriber_membership_request(state, target, owner_request, subject)
    _apply_membership_grant(state, shared_root, request, target)
    _stage_lifecycle_subscriber_disabled(env)
    env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL"] = (
        "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token")
    env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID"] = LIFECYCLE_SUBSCRIBER_CLIENT
    env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE"] = (
        "/run/secrets/media-lifecycle-subscriber-client-secret")
    target["lifecycleSubscriberWorkspaceId"] = owner_request["workspaceId"]
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    _save_env(state, env)
    print("Staged the exact lifecycle subscriber membership for the existing local owner workspace.")
    print("The subscriber remains disabled until a real owner policy snapshot and durable audit sink are mounted and configured.")
    print("No client credential, token, or owner credential was displayed.")


def _runtime_tree_digest(root: pathlib.Path) -> str:
    """Hash names, modes and bytes of a distribution or evidence tree."""
    if root.is_symlink() or not root.is_dir():
        raise StackError("runtime candidate tree is unavailable or is a symlink")
    digest = hashlib.sha256()
    for path in sorted(root.rglob("*")):
        mode = path.lstat().st_mode
        if not (stat.S_ISREG(mode) or stat.S_ISDIR(mode)):
            raise StackError("runtime candidate contains a symlink or special file")
        name = path.relative_to(root).as_posix().encode()
        digest.update(len(name).to_bytes(4, "big") + name + stat.S_IMODE(mode).to_bytes(2, "big"))
        digest.update(b"f" if stat.S_ISREG(mode) else b"d")
        if stat.S_ISREG(mode):
            digest.update(bytes.fromhex(_runtime_file_digest(path)))
    return digest.hexdigest()


def _runtime_file_digest(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _runtime_candidate_manifest(candidate: pathlib.Path) -> dict:
    catalog = candidate / "catalog.json"
    if catalog.is_symlink() or not catalog.is_file() or not (candidate / "launcher/bin/launcher").is_file():
        raise StackError("runtime candidate distribution or catalog is missing")
    return {
        "schemaVersion": 1,
        "launcherSha256": _runtime_tree_digest(candidate / "launcher"),
        "catalogSha256": _runtime_file_digest(catalog),
        "evidenceSha256": _runtime_tree_digest(candidate / "evidence"),
    }


def _runtime_candidate_id(manifest: dict) -> str:
    return hashlib.sha256(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def _runtime_selection_path(state: pathlib.Path) -> pathlib.Path | None:
    selection = state / "runtime-candidate.env"
    if not selection.exists():
        return None
    if selection.is_symlink():
        raise StackError("runtime candidate selection may not be a symlink")
    value = selection.read_text()
    prefix = f"MEDIA_RUNTIME_CANDIDATE='{state.resolve() / 'runtime-candidates'}/"
    if not value.startswith(prefix) or not value.endswith("'\n"):
        raise StackError("runtime candidate selection is malformed")
    identity = value[len(prefix):-2]
    if not re.fullmatch(r"[0-9a-f]{64}", identity):
        raise StackError("runtime candidate identity is malformed")
    candidate = state.resolve() / "runtime-candidates" / identity
    if candidate.is_symlink() or _runtime_candidate_id(_runtime_candidate_manifest(candidate)) != identity:
        raise StackError("selected runtime candidate has changed; restore a verified candidate")
    return candidate


def _select_runtime_candidate(state: pathlib.Path, identity: str, *, validated: bool = False) -> None:
    if not re.fullmatch(r"[0-9a-f]{64}", identity):
        raise StackError("runtime candidate identity is malformed")
    root = state.resolve()
    if any(char in str(root) for char in "'\n\r$\\"):
        raise StackError("runtime candidate state path cannot be represented in Compose")
    candidate = root / "runtime-candidates" / identity
    if candidate.is_symlink() or _runtime_candidate_id(_runtime_candidate_manifest(candidate)) != identity:
        raise StackError("runtime candidate has changed or is unavailable")
    if not validated:
        _probe_runtime_catalog(candidate)
    _write_private(root / "runtime-candidate.env", f"MEDIA_RUNTIME_CANDIDATE='{candidate}'\n")


def _probe_runtime_catalog(candidate: pathlib.Path) -> None:
    # Run the actual installed loader against the exact bytes and evidence to be mounted.
    java_env = _gradle_environment()
    java = pathlib.Path(java_env["JAVA_HOME"]) / "bin/java"
    result = _run([str(java), "-cp", str(candidate / "launcher/lib/*"),
                   str(COMPOSE_FILE.with_name("LicenseCatalogProbe.java")),
                   str(candidate / "catalog.json"), str(candidate / "evidence")],
                  env=java_env, timeout=60, check=False)
    if result.returncode:
        raise StackError("installed launcher cannot read the selected license catalog or evidence; "
                         "build a compatible launcher with 'gradle install' before staging")


def stage_runtime_candidate(state: pathlib.Path) -> str:
    """Snapshot and validate a coherent installed launcher/catalog without touching services."""
    # The installed distribution is a managed Gradle output. Never copy it
    # while another managed build can replace its jars.
    with _gradle_lock():
        return _stage_runtime_candidate_locked(state)


def _stage_runtime_candidate_locked(state: pathlib.Path) -> str:
    source = MEDIA_ROOT / "launcher/build/managed-install/launcher"
    catalog = MEDIA_ROOT / "config/development/verified-source-license-catalog.json"
    if not (source / "bin/launcher").is_file() or not catalog.is_file():
        raise StackError("managed Media installDist or verified license catalog is missing; run 'gradle install'")
    root = state.resolve() / "runtime-candidates"
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    if root.is_symlink():
        raise StackError("runtime candidate directory may not be a symlink")
    with tempfile.TemporaryDirectory(prefix=".stage-", dir=root) as temporary:
        candidate = pathlib.Path(temporary)
        # Reject symlinks before copying, and verify the snapshot itself below.
        _runtime_tree_digest(source)
        shutil.copytree(source, candidate / "launcher")
        shutil.copyfile(catalog, candidate / "catalog.json")
        evidence = candidate / "evidence"
        evidence.mkdir()
        try:
            entries = json.loads((candidate / "catalog.json").read_bytes())["entries"]
            for entry in entries:
                for field in ("verificationEvidenceRef", "preparationManifestRef"):
                    reference = entry.get(field, "")
                    if not reference:
                        continue
                    if "repo:" not in reference:
                        raise ValueError("missing repository reference")
                    relative = pathlib.PurePosixPath(reference.rsplit("repo:", 1)[1])
                    if relative.is_absolute() or not relative.parts or ".." in relative.parts:
                        raise ValueError("invalid repository reference")
                    original = MEDIA_ROOT.joinpath(*relative.parts)
                    if original.resolve(strict=True) != original or not original.is_file():
                        raise ValueError("invalid evidence file")
                    target = evidence.joinpath(*relative.parts)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(original, target)
        except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
            raise StackError("license catalog evidence cannot be staged") from error
        _probe_runtime_catalog(candidate)
        identity = _runtime_candidate_id(_runtime_candidate_manifest(candidate))
        destination = root / identity
        if destination.exists():
            if destination.is_symlink() or _runtime_candidate_id(_runtime_candidate_manifest(destination)) != identity:
                raise StackError("existing runtime candidate has changed")
        else:
            # TemporaryDirectory tolerates its directory being moved on exit.
            candidate.rename(destination)
        _select_runtime_candidate(state, identity, validated=True)
        return identity


def _require_runtime_candidate(state: pathlib.Path) -> pathlib.Path:
    selected = _runtime_selection_path(state)
    if selected is None:
        stage_runtime_candidate(state)
        selected = _runtime_selection_path(state)
    if selected is None:
        raise StackError("runtime candidate selection is unavailable")
    return selected


def _verify_compose_paths(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    if not (shared_root / "shared-services/auth-gateway/docker-compose.yml").is_file():
        raise StackError("the existing Shared Auth Gateway Compose file is unavailable")
    _docker_context_endpoint()


def _wait_http(url: str, *, timeout: int = 90, ca_path: pathlib.Path | None = None) -> None:
    context = ssl.create_default_context(cafile=str(ca_path)) if url.startswith("https:") and ca_path else None
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2, context=context) as response:
                if response.status < 500:
                    return
        except (OSError, TimeoutError, urllib.error.URLError):
            time.sleep(1)
    raise StackError(f"local service readiness timed out: {urllib.parse.urlsplit(url).netloc}")


def _parse_media_readiness_response(status_code: int, body: bytes) -> dict | None:
    """Accept only an explicit ready response at the scope the local stack can provide."""
    if status_code != 200:
        raise StackError(f"Media readiness endpoint returned HTTP {status_code}")
    try:
        payload = json.loads(body)
    except (TypeError, ValueError) as exc:
        raise StackError("Media readiness endpoint returned invalid JSON") from exc
    if not isinstance(payload, dict):
        raise StackError("Media readiness endpoint returned an invalid response")
    scope = payload.get("readinessScope")
    if scope not in ("CORE_EXECUTION", "FULL_PRODUCT"):
        raise StackError("Media readiness endpoint returned an unsupported readiness scope")
    if payload.get("status") not in ("READY", "NOT_READY"):
        raise StackError("Media readiness endpoint returned an invalid status")
    core_ready = payload.get("coreExecutionReady")
    full_ready = payload.get("fullProductReady")
    if not isinstance(core_ready, bool) or not isinstance(full_ready, bool):
        raise StackError("Media readiness endpoint omitted readiness flags")
    if payload["status"] != "READY" or not core_ready:
        return None
    if scope == "FULL_PRODUCT" and not full_ready:
        return None
    return {
        "readinessScope": scope,
        "coreExecutionReady": core_ready,
        "fullProductReady": full_ready,
    }


def _wait_media_readiness(url: str, *, timeout: int = 180) -> dict:
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        try:
            # Readiness probes may verify durable stores and multiple providers. Allow
            # one bounded probe to finish before issuing another request.
            with urllib.request.urlopen(url, timeout=min(60, remaining)) as response:
                body = response.read(65_537)
                if len(body) > 65_536:
                    raise StackError("Media readiness response exceeded its size limit")
                ready = _parse_media_readiness_response(response.status, body)
                if ready is not None:
                    return ready
        except urllib.error.HTTPError as error:
            if error.code < 500:
                raise StackError(f"Media readiness endpoint returned HTTP {error.code}") from error
        except (OSError, TimeoutError, urllib.error.URLError):
            pass
        remaining = deadline - time.monotonic()
        if remaining > 0:
            time.sleep(min(1, remaining))
    raise StackError(f"local service readiness timed out: {urllib.parse.urlsplit(url).netloc}")


def _psql(state: pathlib.Path, shared_root: pathlib.Path, db: str, sql: str) -> bytes:
    result = _compose(state, shared_root, ["exec", "-T", "db", "psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1",
                                          "-U", "media_local_migrator", "-d", db],
                      input_bytes=sql.encode("utf-8"), timeout=30)
    return result.stdout


def _install_membership_admin_database_secrets(state: pathlib.Path, shared_dir: pathlib.Path) -> None:
    for name in ("auth-gateway-workspace-provisioner-username",
                 "auth-gateway-workspace-provisioner-password"):
        source = state / "secrets" / name
        destination = shared_dir / name
        value = _read_private(source, max_bytes=4_096)
        if destination.exists() or destination.is_symlink():
            if _read_private(destination, max_bytes=4_096) != value:
                raise StackError("Shared membership bootstrap secret differs from its private source")
        else:
            _write_private(destination, value, 0o400, exclusive=True)


def _database_identity(state: pathlib.Path, shared_root: pathlib.Path) -> str:
    raw = _psql(state, shared_root, "auth",
                "SELECT system_identifier::text FROM pg_catalog.pg_control_system();\n")
    value = raw.decode("utf-8", "strict").strip().splitlines()
    if len(value) != 1 or not re.fullmatch(r"[1-9][0-9]{0,19}", value[0]):
        raise StackError("local PostgreSQL system identity could not be verified")
    return value[0]


def _target_binding(state: pathlib.Path, shared_root: pathlib.Path, system_id: str) -> None:
    target = _load_json(state / "target.json")
    _check_certificate_port_binding(state, target)
    cert = state / "certs/db.crt"
    der = _openssl(["x509", "-in", str(cert), "-outform", "DER"])
    leaf_sha = hashlib.sha256(der).hexdigest()
    payload = {
        "format": "auth-gateway-workspace-target-binding.v1",
        "environment": "DEVELOPMENT",
        "tlsHostname": "db",
        "databasePort": 5432,
        "leafCertificateSha256": leaf_sha,
        "serverSystemIdentifier": system_id,
        "databaseName": "auth",
    }
    payload_bytes = (json.dumps(payload, separators=(",", ":"), sort_keys=True) + "\n").encode()
    payload_path = state / "shared-bootstrap/target-binding.json"
    sig_path = state / "shared-bootstrap/target-binding.sig"
    pub_path = state / "shared-bootstrap/deployer-public-key.pem"
    cert_path = state / "shared-bootstrap/db-leaf.crt"
    shared_dir = state / "shared-bootstrap"
    shared_dir.mkdir(mode=0o700, exist_ok=True)
    os.chmod(shared_dir, 0o700)
    existing = target.get("databaseSystemIdentifier")
    if existing is not None:
        if existing != system_id or _read_private(payload_path) != payload_bytes:
            raise StackError("PostgreSQL identity or leaf trust changed; reinitialization is refused")
        public_der = _openssl(["pkey", "-pubin", "-in", str(pub_path), "-outform", "DER"])
        public_digest = hashlib.sha256(public_der).hexdigest()
        public_ref = "sha256:" + public_digest
        if target.get("deployerPublicKeySha256") not in (public_digest, public_ref):
            raise StackError("deployer trust key changed; reinitialization is refused")
        if hashlib.sha256(der).hexdigest() != target.get("leafCertificateSha256"):
            raise StackError("database leaf certificate changed; reinitialization is refused")
        _run(["openssl", "pkeyutl", "-verify", "-rawin", "-pubin", "-inkey", str(pub_path),
              "-sigfile", str(sig_path), "-in", str(payload_path)], timeout=15)
        bootstrap = _load_json(shared_dir / "membership-admin-bootstrap.json")
        if (bootstrap.get("targetBindingRef") != target.get("targetBindingRef")
                or bootstrap.get("deployerPublicKeySha256") not in (public_digest, public_ref)):
            raise StackError("membership bootstrap no longer matches the signed target")
        # Normalize the legacy raw hex pin to the required sha256:<hex> ref.
        if target.get("deployerPublicKeySha256") != public_ref:
            target["deployerPublicKeySha256"] = public_ref
            _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
        if bootstrap.get("deployerPublicKeySha256") != public_ref:
            bootstrap["deployerPublicKeySha256"] = public_ref
            _write_private(shared_dir / "membership-admin-bootstrap.json",
                           json.dumps(bootstrap, indent=2, sort_keys=True) + "\n", 0o400)
        _install_membership_admin_database_secrets(state, shared_dir)
        return
    if any(path.exists() for path in (payload_path, sig_path, pub_path, cert_path)):
        raise StackError("incomplete target binding exists; trust is not replaced")
    private_key = state / "secrets/deployer-ed25519-private.pem"
    public_key = state / "secrets/deployer-ed25519-public.pem"
    with _private_umask():
        _run(["openssl", "genpkey", "-algorithm", "ED25519", "-out", str(private_key)], timeout=15)
        _run(["openssl", "pkey", "-in", str(private_key), "-pubout", "-out", str(public_key)], timeout=15)
    os.chmod(private_key, 0o400)
    os.chmod(public_key, 0o444)
    pub_der = _openssl(["pkey", "-pubin", "-in", str(public_key), "-outform", "DER"])
    pub_digest = "sha256:" + hashlib.sha256(pub_der).hexdigest()
    _write_private(payload_path, payload_bytes, 0o400, exclusive=True)
    _write_private(cert_path, cert.read_bytes(), 0o444, exclusive=True)
    _write_private(shared_dir / "db-ca.crt", (state / "certs/ca.crt").read_bytes(), 0o444, exclusive=True)
    _write_private(pub_path, public_key.read_bytes(), 0o444, exclusive=True)
    with tempfile.NamedTemporaryFile(dir=state, delete=False) as payload_file:
        temp_payload = pathlib.Path(payload_file.name)
        payload_file.write(payload_bytes)
    try:
        signature = _run(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(private_key),
                          "-in", str(temp_payload)], timeout=15).stdout
    finally:
        temp_payload.unlink(missing_ok=True)
    if len(signature) != 64:
        raise StackError("target binding signature could not be created")
    _write_private(sig_path, signature, 0o400, exclusive=True)
    username_path = state / "secrets/auth-gateway-workspace-provisioner-username"
    password_path = state / "secrets/auth-gateway-workspace-provisioner-password"
    _install_membership_admin_database_secrets(state, shared_dir)
    bootstrap = {
        "format": "auth-gateway-membership-admin-bootstrap.v1",
        "targetBindingRef": "sha256:" + hashlib.sha256(payload_bytes).hexdigest(),
        "bindingPayloadPath": "/run/media-local-dev-bootstrap/target-binding.json",
        "bindingSignaturePath": "/run/media-local-dev-bootstrap/target-binding.sig",
        "deployerPublicKeyPath": "/run/media-local-dev-bootstrap/deployer-public-key.pem",
        "deployerPublicKeySha256": pub_digest,
        "leafCertificatePath": "/run/media-local-dev-bootstrap/db-leaf.crt",
        "databaseUsernamePath": "/run/media-local-dev-bootstrap/auth-gateway-workspace-provisioner-username",
        "databasePasswordPath": "/run/media-local-dev-bootstrap/auth-gateway-workspace-provisioner-password",
    }
    _write_private(state / "shared-bootstrap/membership-admin-bootstrap.json",
                   json.dumps(bootstrap, indent=2, sort_keys=True) + "\n", 0o400, exclusive=True)
    target["databaseSystemIdentifier"] = system_id
    target["targetBindingRef"] = bootstrap["targetBindingRef"]
    target["leafCertificateSha256"] = leaf_sha
    target["deployerPublicKeySha256"] = pub_digest
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")


def _prepare_db_roles(state: pathlib.Path, shared_root: pathlib.Path, env: dict[str, str]) -> None:
    target = _load_json(state / "target.json")
    media_user = target["mediaDatabaseUser"]
    media_db = target["mediaDatabase"]
    auth_pw = _read_private(state / "secrets/auth-gateway-workspace-provisioner-password").decode().strip()
    # Passwords are random hex. SQL is sent through stdin and never appears in a process list or output.
    statements = f"""
    ALTER ROLE auth_gateway_workspace_provisioner LOGIN PASSWORD '{auth_pw}';
    SELECT 'CREATE ROLE {env['AUTH_DB_RUNTIME_USER']} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD ''{env['AUTH_DB_RUNTIME_PASSWORD']}'''
      WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = '{env['AUTH_DB_RUNTIME_USER']}')\\gexec
    ALTER ROLE {env['AUTH_DB_RUNTIME_USER']} PASSWORD '{env['AUTH_DB_RUNTIME_PASSWORD']}';
    GRANT CONNECT ON DATABASE auth TO {env['AUTH_DB_RUNTIME_USER']};
    GRANT USAGE ON SCHEMA public TO {env['AUTH_DB_RUNTIME_USER']};
    GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO {env['AUTH_DB_RUNTIME_USER']};
    GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA public TO {env['AUTH_DB_RUNTIME_USER']};
    ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO {env['AUTH_DB_RUNTIME_USER']};
    ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT, UPDATE ON SEQUENCES TO {env['AUTH_DB_RUNTIME_USER']};
    SELECT 'CREATE ROLE {media_user} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD ''{env['MEDIA_DB_PASSWORD']}'''
      WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = '{media_user}')\\gexec
    ALTER ROLE {media_user} PASSWORD '{env['MEDIA_DB_PASSWORD']}';
    SELECT 'CREATE DATABASE {media_db} OWNER {media_user}'
      WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_database WHERE datname = '{media_db}')\\gexec
    SELECT 'CREATE ROLE {target['mediaTimelineDatabaseUser']} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD ''{env['MEDIA_TIMELINE_DB_PASSWORD']}'''
      WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = '{target['mediaTimelineDatabaseUser']}')\\gexec
    ALTER ROLE {target['mediaTimelineDatabaseUser']} PASSWORD '{env['MEDIA_TIMELINE_DB_PASSWORD']}';
    GRANT CONNECT, CREATE ON DATABASE {media_db} TO {target['mediaTimelineDatabaseUser']};
    """
    _psql(state, shared_root, "auth", statements)


def _create_bucket(state: pathlib.Path, shared_root: pathlib.Path, env: dict[str, str], bucket: str) -> None:
    alias = "media-local-target"
    credentials = (env["MINIO_ROOT_USER"] + "\n" + env["MINIO_ROOT_PASSWORD"] + "\n").encode("utf-8")
    configured = _compose(state, shared_root,
        ["exec", "-T", "minio", "mcli", "alias", "set", alias,
         "http://127.0.0.1:9000", "--api", "S3v4"],
        input_bytes=credentials, timeout=30, check=False)
    if configured.returncode != 0:
        raise StackError("local private object-storage credentials were refused")
    created = _compose(state, shared_root,
        ["exec", "-T", "minio", "mcli", "mb", "--ignore-existing", alias + "/" + bucket],
        timeout=30, check=False)
    if created.returncode != 0:
        raise StackError("local private object bucket creation failed")


def _ensure_minio_key(state: pathlib.Path) -> None:
    """Pin one persistent SSE-S3 key. Never regenerate a previously pinned key."""
    target = _load_json(state / "target.json")
    key = state / "secrets/media-minio-key"
    prefix = ("media-" + target["id"] + ":").encode("ascii")
    if "minioKeySha256" not in target and not key.exists():
        _write_private(key, prefix + base64.b64encode(secrets.token_bytes(32)), exclusive=True)
    data = _read_private(key, max_bytes=128)
    digest = hashlib.sha256(data).hexdigest()
    if (not data.startswith(prefix) or not re.fullmatch(rb"[A-Za-z0-9+/]{43}=", data[len(prefix):])
            or target.get("minioKeySha256", digest) != digest):
        raise StackError("local object encryption key changed or invalid, restore the original private key")
    if "minioKeySha256" not in target:
        target["minioKeySha256"] = digest
        _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")


def _install_tls_target(state: pathlib.Path, shared_root: pathlib.Path, env: dict[str, str]) -> None:
    _ensure_minio_key(state)
    compose = _compose_args(state, shared_root)
    # The compose call starts only the new target's infrastructure, never another project.
    reuse = bool(_load_json(state / "target.json").get("reusedImages"))
    _run(compose + ["up", "-d", *(["--no-build", "--pull", "never"] if reuse else []),
                    "db-tls-init", "keycloak-realm-init", "db", "keycloak", "minio"],
         cwd=MEDIA_ROOT, timeout=900, env=_compose_process_environment())
    _wait_http(ISSUER + "/.well-known/openid-configuration", timeout=120)
    _wait_http(f"{S3_ORIGIN}/minio/health/ready", timeout=120)
    _database_identity(state, shared_root)


def _exec_migrations_and_bind(state: pathlib.Path, shared_root: pathlib.Path, env: dict[str, str]) -> None:
    compose = _compose_args(state, shared_root)
    identity = _database_identity(state, shared_root)
    _target_binding(state, shared_root, identity)
    target = _load_json(state / "target.json")
    if target.get("databaseSystemIdentifier") != identity:
        raise StackError("target database identity changed")
    pull = ["--pull", "never"] if target.get("reusedImages") else []
    _run(compose + ["run", "--rm", *pull, "auth-migrate"], cwd=MEDIA_ROOT, timeout=900,
         env=_compose_process_environment())
    _run(compose + ["run", "--rm", *pull, "audit-migrate"], cwd=MEDIA_ROOT, timeout=900,
         env=_compose_process_environment())
    _prepare_db_roles(state, shared_root, env)
    _ensure_worker_identity(state, env)
    _create_bucket(state, shared_root, env, target["bucket"])


def _compose_published_ports(configuration: dict) -> set[int]:
    services = configuration.get("services")
    if not isinstance(services, dict):
        raise StackError("local Compose port configuration is invalid")
    ports: set[int] = set()
    for service in services.values():
        if not isinstance(service, dict):
            raise StackError("local Compose port configuration is invalid")
        bindings = service.get("ports", [])
        if bindings is None:
            continue
        if not isinstance(bindings, list):
            raise StackError("local Compose port configuration is invalid")
        for binding in bindings:
            if isinstance(binding, dict):
                published = binding.get("published")
            elif isinstance(binding, str):
                parts = binding.split(":")
                published = parts[-2] if len(parts) >= 2 else None
            else:
                raise StackError("local Compose port configuration is invalid")
            if published in (None, "", 0, "0"):
                continue
            text = str(published)
            match = re.fullmatch(r"([0-9]+)(?:-([0-9]+))?", text)
            if not match:
                raise StackError("local Compose published port is invalid")
            first = int(match.group(1))
            last = int(match.group(2) or first)
            if first < 1 or last > 65535 or last < first:
                raise StackError("local Compose published port is invalid")
            ports.update(range(first, last + 1))
    return ports


def _preflight_compose_ports(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    target = _load_json(state / "target.json")
    project = target.get("composeProject")
    if not isinstance(project, str) or not project:
        raise StackError("local Compose project identity is invalid")
    configured = _compose_config_for_port_preflight(state, shared_root)
    try:
        configuration = json.loads(configured.stdout)
    except (TypeError, ValueError) as exc:
        raise StackError("local Compose port configuration is invalid") from exc
    required_ports = _compose_published_ports(configuration)
    if not required_ports:
        return

    listed = _run(["docker", "ps", "--quiet"], timeout=20)
    container_ids = listed.stdout.decode("utf-8").split()
    template = ('{{.Id}}\t{{with index .Config.Labels "com.docker.compose.project"}}'
                '{{.}}{{else}}<unlabelled>{{end}}\t{{json .NetworkSettings.Ports}}')
    output = (_run(["docker", "inspect", "--format", template, *container_ids], timeout=30).stdout
              if container_ids else b"")
    conflicts: dict[int, set[tuple[str, str]]] = {}
    owned = set()
    for line in output.decode("utf-8").splitlines():
        fields = line.split("\t", 2)
        if len(fields) != 3:
            raise StackError("Docker port ownership preflight returned invalid container data")
        container_id, owner_project, encoded_ports = fields
        try:
            port_bindings = json.loads(encoded_ports)
        except ValueError as exc:
            raise StackError("Docker port ownership preflight returned invalid container data") from exc
        if not isinstance(port_bindings, dict):
            continue
        for bindings in port_bindings.values():
            if not isinstance(bindings, list):
                continue
            for binding in bindings:
                if not isinstance(binding, dict):
                    continue
                host_port = binding.get("HostPort")
                if isinstance(host_port, str) and host_port.isdigit():
                    port = int(host_port)
                    if owner_project == project:
                        owned.add(port)
                    elif port in required_ports:
                        conflicts.setdefault(port, set()).add((owner_project, container_id[:12]))
    if conflicts:
        port = min(conflicts)
        owners = ", ".join(
            f"project {owner_project} (container {container_id})"
            for owner_project, container_id in sorted(conflicts[port]))
        raise StackError(f"required local loopback port {port} is already owned by {owners}")
    # Docker Desktop and the native daemon can both run locally. The selected
    # daemon cannot enumerate the other's listeners (or non-Docker services).
    for port in sorted(required_ports - owned):
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                probe.bind(("127.0.0.1", port))
        except OSError as exc:
            raise StackError(f"required local loopback port {port} is unavailable; "
                             "verify the Docker context and existing target state directory") from exc


def _di_image_id(project: str) -> str:
    image = _run(["docker", "image", "inspect", "--format", "{{.Id}}",
                  f"{project}-document-intelligence:local"], timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
        raise StackError("Document Intelligence image identity is unavailable")
    return image


def _verify_di_container(state: pathlib.Path, shared_root: pathlib.Path, expected: str, *,
                         startup_timeout: int = 0) -> None:
    container = _compose(state, shared_root, ["--profile", "document-intelligence", "ps", "--all",
                                              "--quiet", "document-intelligence"],
                         timeout=30).stdout.decode().strip()
    if not re.fullmatch(r"[0-9a-f]{12,64}", container):
        raise StackError("expected exactly one Document Intelligence container for this target")
    deadline = time.monotonic() + startup_timeout
    while True:
        fields = _run(["docker", "inspect", "--type", "container", "--format",
                       "{{.Image}} {{.State.Running}} {{.State.ExitCode}} {{.State.OOMKilled}} "
                       "{{if .State.Health}}{{.State.Health.Status}}{{else}}missing{{end}}", container],
                      timeout=20).stdout.decode().split()
        if len(fields) != 5 or fields[0] != expected:
            raise StackError("running Document Intelligence image does not match the selected target image")
        if fields[1] != "true":
            raise StackError(f"Document Intelligence stopped (exit={fields[2]}, OOMKilled={fields[3]})")
        if fields[4] == "healthy":
            print(f"Document Intelligence readiness probe passed for image {expected}.")
            return
        if fields[4] != "starting" or time.monotonic() >= deadline:
            raise StackError(f"Document Intelligence readiness probe has not passed ({fields[4]})")
        time.sleep(3)


def _transcode_override(state: pathlib.Path, env: dict[str, str]) -> pathlib.Path | None:
    enabled = env.get("MEDIA_DEV_TRANSCODE_ENABLED", "false")
    if enabled == "false":
        return None
    if enabled != "true" or env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve()):
        raise StackError("transcode requires the exact selected private target")
    for suffix in ("IMAGE_ID", "FFMPEG_DIGEST", "FFPROBE_DIGEST", "CONFIGURATION_DIGEST", "SCHEMA_DIGEST"):
        if not re.fullmatch("sha256:[a-f0-9]{64}", env.get("MEDIA_DEV_TRANSCODE_" + suffix, "")):
            raise StackError("transcode requires the qualified " + suffix + " pin")
    spool = state / "transcode-spool"
    spool.mkdir(mode=0o700, exist_ok=True)
    info = spool.lstat()
    if (spool.is_symlink() or not spool.is_dir() or info.st_uid != os.getuid()
            or info.st_mode & 0o777 != 0o700):
        raise StackError("transcode spool must be a private owner-only directory")
    return COMPOSE_FILE.with_name("compose.transcode.yml")


def _speech_grpc_override(state: pathlib.Path, env: dict[str, str]) -> list[str]:
    """Select the private speech listener using only target-owned TLS material."""
    prefix = "MEDIA_DEV_SPEECH_GRPC_"
    settings = {key.removeprefix(prefix): value for key, value in env.items() if key.startswith(prefix)}
    if not settings:
        return []
    if (set(settings) != {"PORT"} or not re.fullmatch(r"[1-9][0-9]{0,4}", settings["PORT"])
            or int(settings["PORT"]) > 65535 or env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve())
            or (state / ".env").stat().st_uid != os.getuid()):
        raise StackError("speech gRPC requires a valid port and the current owner's private target")
    directory = state / "secrets"
    if (directory.is_symlink() or not directory.is_dir() or directory.stat().st_uid != os.getuid()
            or directory.stat().st_mode & 0o077):
        raise StackError("speech gRPC requires a private target secrets directory")
    for name in ("trust-roots", "server-cert", "server-key"):
        path = directory / ("media-speech-grpc-" + name + ".pem")
        if path.is_symlink() or not path.is_file() or not os.access(path, os.R_OK):
            raise StackError("missing or unsafe speech gRPC PEM " + name)
        info = path.stat(follow_symlinks=False)
        if (not info.st_size or info.st_uid != os.getuid() or info.st_mode & 0o022
                or (name == "server-key" and stat.S_IMODE(info.st_mode) not in (0o400, 0o600))):
            raise StackError("unsafe speech gRPC PEM permissions or size " + name)
    return ["-f", str(COMPOSE_FILE.with_name("compose.speech-grpc.yml"))]


def _capture_grpc_overrides(state: pathlib.Path, env: dict[str, str]) -> list[str]:
    """Select only fully pinned modalities. No caller-selected credential paths."""
    prefix = "MEDIA_CAPTURE_GRPC_"
    settings = {k.removeprefix(prefix): v for k, v in env.items() if k.startswith(prefix)}
    if not settings:
        return []
    if env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve()) or (state / ".env").stat().st_uid != os.getuid():
        raise StackError("capture requires the current owner's private target")
    host = settings.pop("HOST", "")
    try:
        ipaddress.ip_address(host)
        valid_host = "%" not in host
    except ValueError:
        valid_host = (len(host) <= 253 and not re.fullmatch(r"[0-9.]+", host)
                      and all(re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?", label)
                              for label in host.split(".")))
    if not valid_host:
        raise StackError("invalid capture peer host")
    for name, default, maximum in (("PORT", "", 65535), ("TIMEOUT_MS", "5000", 30000),
                                   ("BATCH_FRAMES", "128", 128), ("BATCH_VIDEO_FRAMES", "128", 128)):
        value = settings.pop(name, default)
        if not re.fullmatch(r"[1-9][0-9]{0,4}", value) or int(value) > maximum:
            raise StackError("invalid capture peer " + name)
    files = ["compose.capture-grpc.yml"]
    for kind in ("AUDIO", "VIDEO", "MULTIMODAL"):
        if any(key.startswith(kind + "_") for key in settings):
            for field in ("SOURCE_REF", "SOURCE_VERSION", "CLOCK_EPOCH"):
                value = settings.pop(kind + "_" + field, "")
                if not re.fullmatch(r"[A-Za-z0-9._~:/@%+,-]+", value):
                    raise StackError("missing or invalid capture pin " + kind + "_" + field)
            start = settings.pop(kind + "_SEQUENCE_START", "0")
            if not re.fullmatch(r"0|[1-9][0-9]{0,9}", start) or int(start) > 2147483646:
                raise StackError("invalid capture pin " + kind + "_SEQUENCE_START")
            files.append("compose.capture-grpc-" + kind.lower() + ".yml")
    if settings or len(files) == 1:
        raise StackError("unknown capture setting or missing source pins")
    directory = state / "secrets"
    if directory.is_symlink() or not directory.is_dir() or directory.stat().st_mode & 0o077 \
            or directory.stat().st_uid != os.getuid():
        raise StackError("capture requires a private target secrets directory")
    for name in ("trust-roots", "client-cert", "client-key"):
        path = directory / ("media-capture-grpc-" + name + ".pem")
        if path.is_symlink() or not path.is_file() or not os.access(path, os.R_OK):
            raise StackError("missing or unsafe capture PEM " + name)
        info = path.stat(follow_symlinks=False)
        if (not info.st_size or info.st_uid != os.getuid() or info.st_mode & 0o022
                or (name == "client-key" and stat.S_IMODE(info.st_mode) not in (0o400, 0o600))):
            raise StackError("unsafe capture PEM permissions or size " + name)
    return [arg for file in files for arg in ("-f", str(COMPOSE_FILE.with_name(file)))]


def _capture_source_overrides(state: pathlib.Path, env: dict[str, str]) -> list[str]:
    """Mount only deployment-owned source data and TLS files for the private listener."""
    prefix = "MEDIA_CAPTURE_SOURCE_"
    settings = {key.removeprefix(prefix): value for key, value in env.items() if key.startswith(prefix)}
    if not settings:
        return []
    if (set(settings) != {"PORT", "INDEX_SHA256"}
            or not re.fullmatch(r"[1-9][0-9]{0,4}", settings["PORT"]) or int(settings["PORT"]) > 65535
            or not re.fullmatch(r"[a-f0-9]{64}", settings["INDEX_SHA256"])
            or env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve())):
        raise StackError("invalid private capture source configuration")
    directory = state / "capture-source"
    secrets_dir = state / "secrets"
    for folder in (directory, secrets_dir):
        if (folder.is_symlink() or not folder.is_dir() or folder.stat().st_uid != os.getuid()
                or stat.S_IMODE(folder.stat().st_mode) != 0o700):
            raise StackError("capture source requires private target directories")
    paths = [directory / "index.json"] + [
        secrets_dir / ("media-capture-source-" + name + ".pem")
        for name in ("trust-roots", "server-cert", "server-key")]
    if any(path.is_symlink() or not path.is_file() or path.stat().st_uid != os.getuid() for path in paths):
        raise StackError("capture source files must be owned by the selected target owner")
    index = _read_private(directory / "index.json", max_bytes=32 * 1024 * 1024)
    if hashlib.sha256(index).hexdigest() != settings["INDEX_SHA256"]:
        raise StackError("capture source index digest mismatch")
    for name in ("trust-roots", "server-cert", "server-key"):
        if not _read_private(secrets_dir / ("media-capture-source-" + name + ".pem")):
            raise StackError("empty capture source TLS file")
    return ["-f", str(COMPOSE_FILE.with_name("compose.capture-source.yml"))]


def _frame_socket(state: pathlib.Path) -> pathlib.Path:
    directory = state / "frames"
    directory.mkdir(mode=0o700, exist_ok=True)
    socket = directory / "extract.sock"
    if (directory.resolve(strict=True) != directory or directory.stat().st_uid != os.getuid()
            or stat.S_IMODE(directory.stat().st_mode) != 0o700 or len(os.fsencode(socket)) >= 108):
        raise StackError("frame worker needs a private, short, canonical socket directory")
    return socket


def _frame_worker(state: pathlib.Path, image: str) -> None:
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", image):
        raise StackError("frame worker requires an exact local image ID")
    if _grounded_model_root(state, _env_values(state)) is None:
        raise StackError("frame worker requires the local grounded model profile")
    identity = _run(["docker", "image", "inspect", image, "--format", "{{.Id}} {{.Os}}/{{.Architecture}}"],
                    timeout=20).stdout.decode().strip()
    if identity != image + " linux/amd64":
        raise StackError("frame worker image identity or platform mismatch")
    # main already bound the target to this local daemon. Do not let a subsequent
    # context switch redirect the long-lived worker to a different endpoint.
    binding = _load_json(state / "target.json").get("dockerBinding")
    endpoint = binding.get("endpoint") if isinstance(binding, dict) else None
    if not isinstance(endpoint, str) or not endpoint.startswith("unix:///") or endpoint != _docker_context_endpoint():
        raise StackError("frame worker requires the pinned local Unix Docker endpoint")
    env = {key: os.environ[key] for key in ("PATH", "HOME", "JAVA_HOME") if key in os.environ}
    env.update(DOCKER_HOST=endpoint, MEDIA_RUNTIME_ENVIRONMENT="dev", MEDIA_PROFILE="dev",
               MEDIA_DEV_FRAME_SOCKET=str(_frame_socket(state)),
               GHATANA_MEDIA_VISION_WORKER_IMAGE=image, GHATANA_MEDIA_VISION_WORKER_PLATFORM="linux/amd64")
    java = str(pathlib.Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    selected = _runtime_selection_path(state)
    distribution = selected / "launcher" if selected else MEDIA_ROOT / "launcher/build/install/launcher"
    os.execvpe(java, [java, "-Xmx512m", "-cp", str(distribution / "lib/*"),
                      "com.ghatana.audio.video.vision.video.DevFrameExtractionHost"], env)


def _frame_worker_listening(path: pathlib.Path) -> bool:
    """Check the private DEV socket without submitting a frame request."""
    try:
        info = path.lstat()
    except FileNotFoundError:
        return False
    if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o600:
        raise StackError("frame worker socket is not an owner-only Unix socket")
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as probe:
            probe.settimeout(1)
            probe.connect(str(path))
        return True
    except ConnectionRefusedError:
        # Remove only the same owned socket that was observed to be stale.
        current = path.lstat()
        if (current.st_dev, current.st_ino) != (info.st_dev, info.st_ino):
            raise StackError("frame worker socket changed during inspection")
        path.unlink()
        return False
    except OSError as failure:
        raise StackError("frame worker socket could not be verified") from failure


@contextlib.contextmanager
def _grounded_frame_worker(state: pathlib.Path):
    """Reuse the local worker or start the target's pinned worker for this check only."""
    path = _frame_socket(state)
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    process = None
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as failure:
            raise StackError("another grounded check owns the frame worker") from failure
        if not _frame_worker_listening(path):
            image = _env_values(state).get("MEDIA_DEV_FRAME_WORKER_IMAGE", "")
            if not re.fullmatch(r"sha256:[a-f0-9]{64}", image):
                raise StackError("grounded verification needs a target-pinned DEV frame worker image")
            env = _gradle_environment()  # The installed worker requires JDK 27.
            process = subprocess.Popen(
                [sys.executable, str(pathlib.Path(__file__).resolve()), "--state-dir", str(state),
                 "--shared-root", str(MEDIA_ROOT.parent / "ghatana-shared"), "frame-worker", "--image", image],
                cwd=MEDIA_ROOT, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            deadline = time.monotonic() + 30
            while True:
                # The new listener sets its owner-only mode immediately after bind.
                # Never connect until that mode is in place.
                try:
                    ready_mode = stat.S_IMODE(path.lstat().st_mode) == 0o600
                except FileNotFoundError:
                    ready_mode = False
                if ready_mode and _frame_worker_listening(path):
                    break
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise StackError("pinned DEV frame worker did not become ready")
                time.sleep(0.2)
        yield
    finally:
        try:
            if process is not None and process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
        finally:
            os.close(fd)


def _validate_qwen_cpu_profile(env: dict[str, str]) -> None:
    profile = env.get("MEDIA_DEV_QWEN_CPU_PROFILE", "nf4")
    memory = env.get("MEDIA_DEV_QWEN_MEMORY_LIMIT", "20g")
    if (profile, memory) not in {("nf4", "20g"), ("fp32", "48g")}:
        raise StackError("Qwen CPU profile and memory ceiling must be nf4/20g or fp32/48g")


def _dino_sidecar_configuration(state: pathlib.Path, env: dict[str, str]) -> dict[str, str] | None:
    """Resolve the optional isolated DEV detector from the private target configuration."""
    enabled = env.get("MEDIA_DEV_GROUNDING_DINO_SIDECAR_ENABLED", "false")
    if enabled == "false":
        return None
    if (enabled != "true" or sys.platform != "linux" or os.uname().machine != "x86_64"
            or env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve())):
        raise StackError("DINO sidecar requires the selected Linux x86_64 target")
    if any(env.get(name) for name in (
            "MEDIA_DEV_GROUNDING_DINO_BROKER_SOCKET", "MEDIA_DEV_GROUNDING_DINO_BROKER_TOKEN_FILE",
            "MEDIA_DEV_GROUNDING_DINO_BROKER_PROFILE", "MEDIA_DEV_GROUNDING_DINO_BROKER_IMAGE")):
        raise StackError("DINO sidecar and protected broker configurations are exclusive")
    image = env.get("MEDIA_DEV_GROUNDING_DINO_SIDECAR_IMAGE", "")
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
        raise StackError("DINO sidecar requires an immutable local image ID")
    config_path = MEDIA_ROOT / "config/qualification/grounding-dino-tiny-candidate.v1.json"
    if hashlib.sha256(config_path.read_bytes()).hexdigest() != "ca042ddae92977b2c0af258459f40cf968c19d05ee654127578200fdf4bb7bb0":
        raise StackError("DINO candidate configuration does not match the pinned profile")
    candidate = json.loads(config_path.read_text())
    target = env.get("MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS", "")
    if target not in candidate["classVocabulary"]:
        raise StackError("DINO sidecar requires a target from the pinned class vocabulary")
    root = pathlib.Path.home() / ".local/share/ghatana-media"
    model = root / "models/grounding-dino-tiny"
    packages = root / "runtimes/vision-venv/lib/python3.12/site-packages"
    if (not model.is_dir() or model.resolve() != model
            or {p.name for p in model.iterdir()} != set(candidate["files"])
            or any(p.is_symlink() or not p.is_file() for p in model.iterdir())
            or not packages.is_dir() or packages.resolve() != packages):
        raise StackError("pinned DINO model or Python 3.12 vision environment is missing or unsafe")
    # The worker verifies all model file digests and imported package versions before serving.
    token = state / "secrets/grounding-dino-token"
    if token.parent.is_symlink():
        raise StackError("unsafe DINO token directory")
    if not token.exists():
        _write_private(token, secrets.token_hex(32), exclusive=True)
    if token.stat().st_uid != os.getuid() or not re.fullmatch(rb"[0-9a-f]{64}", _read_private(token, max_bytes=64)):
        raise StackError("invalid private target DINO token")
    actual = _run(["docker", "image", "inspect", "--format", "{{.Id}} {{.Os}} {{.Architecture}}", image],
                  timeout=20).stdout.decode().split()
    if actual != [image, "linux", "amd64"]:
        raise StackError("DINO sidecar local image identity or platform does not match")
    return {"DINO_DEV_ROOT": str(root), "DINO_DEV_IMAGE": image, "DINO_DEV_TARGET": target}


def _start_dino_sidecar(compose: list[str], env: dict[str, str]) -> None:
    # Rejoin Media's final network namespace after each Media recreation.
    _run(compose + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate",
                    "--wait", "--wait-timeout", "240", "dino-dev-sidecar"], env=env, timeout=270)
    container = _run(compose + ["ps", "--quiet", "dino-dev-sidecar"], env=env, timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"[0-9a-f]{12,64}", container):
        raise StackError("expected exactly one DINO DEV sidecar")
    actual = _run(["docker", "inspect", "--type", "container", "--format",
                   "{{.Image}} {{.State.Health.Status}}", container], timeout=20).stdout.decode().split()
    if actual != [env["DINO_DEV_IMAGE"], "healthy"]:
        raise StackError("DINO DEV sidecar failed image or health verification")


def _remove_dino_sidecar(project: str) -> None:
    """Remove only this target's DEV sidecar when disabled or stopped."""
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", project):
        raise StackError("invalid Compose project for DINO sidecar cleanup")
    containers = _run(["docker", "ps", "--all", "--quiet", "--no-trunc",
                       "--filter", f"label=com.docker.compose.project={project}",
                       "--filter", "label=com.docker.compose.service=dino-dev-sidecar"],
                      timeout=20).stdout.decode().split()
    if any(not re.fullmatch(r"[0-9a-f]{64}", container) for container in containers):
        raise StackError("unexpected DINO DEV sidecar identity")
    for container in containers:
        labels = _run(["docker", "inspect", "--type", "container", "--format",
                       '{{index .Config.Labels "com.docker.compose.project"}} '
                       '{{index .Config.Labels "com.docker.compose.service"}}', container],
                      timeout=20).stdout.decode().split()
        if labels != [project, "dino-dev-sidecar"]:
            raise StackError("DINO DEV sidecar ownership could not be verified")
        _run(["docker", "rm", "--force", container], timeout=30)


def _grounded_model_root(state: pathlib.Path, env: dict[str, str], *,
                         provision: bool = True) -> pathlib.Path | None:
    enabled = env.get("MEDIA_DEV_GROUNDED_MODELS_ENABLED", "false")
    if enabled == "false":
        return None
    if (enabled != "true" or env.get("MEDIA_LOCAL_DEV_ROOT") != str(state.resolve())
            or env.get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED") != "true"
            or os.uname().machine != "x86_64" or sys.platform != "linux"):
        raise StackError("grounded models require the selected Linux x86_64 target and DI profile")
    _validate_qwen_cpu_profile(env)
    root = pathlib.Path.home() / ".local/share/ghatana-media"
    pins = {
        "models/whisper-large-v3-turbo/manifest.json":
            "c555468e7cdb8fb49402e2948c37e5abadb01dd19ae58dafd0ba19a3ca2ad742",
        "models/qwen2.5-vl-7b-instruct/ghatana-model-manifest.json":
            "e863ee1c96f78c1aec826d88a59f71bdbdf14e4d926f5b116416f20e4253f53c",
        "models/florence-2-large/ghatana-model-manifest.json":
            "879a7da5d88ac4b651cf50275adf1673beaa6519e1a71e3e5a23513d82ec57aa",
        "runtimes/whisper.cpp-src/build-vulkan/bin/whisper-cli":
            "eea8da280ceb90fd6f8621314894a176646472cbbee27339bd68e8f7b5036c61",
    }
    for relative, digest in pins.items():
        path = root / relative
        if (not path.is_file() or path.resolve() != path or path.stat().st_size > 64 * 1024 * 1024
                or hashlib.sha256(path.read_bytes()).hexdigest() != digest):
            raise StackError("grounded model manifest or Whisper executable does not match the installed profile")
    packages = root / "runtimes/vision-venv/lib/python3.12/site-packages"
    if not packages.is_dir() or packages.resolve() != packages:
        raise StackError("installed vision environment is missing or unsafe")
    for library in ("libgomp.so.1", "libvulkan.so.1", "libstdc++.so.6", "libm.so.6",
                    "libgcc_s.so.1", "libc.so.6", "ld-linux-x86-64.so.2"):
        if not (pathlib.Path("/usr/lib/x86_64-linux-gnu") / library).is_file():
            raise StackError("the installed Whisper ABI needs its Linux x86_64 runtime libraries")
    if not pathlib.Path("/lib64/ld-linux-x86-64.so.2").is_file():
        raise StackError("the installed Whisper ABI needs its glibc loader")
    if provision:
        _frame_socket(state)
    secret = state / "secrets/vision-token"
    if secret.parent.is_symlink():
        raise StackError("unsafe vision token directory")
    if not secret.exists():
        if not provision:
            raise StackError("existing target vision token required")
        _write_private(secret, secrets.token_hex(32), exclusive=True)
    if secret.stat().st_uid != os.getuid() or not re.fullmatch(rb"[0-9a-f]{64}", _read_private(secret, max_bytes=64)):
        raise StackError("invalid target vision token")
    return root


def _start_grounded_sidecar(compose: list[str], env: dict[str, str]) -> None:
    # Media has completed its last restart, so the sidecar joins its final network namespace.
    _run(compose + ["exec", "-T", "media", "/opt/grounded/whisper-cli", "-h"],
         env=env, timeout=30)
    _run(compose + ["up", "--no-deps", "--wait", "--wait-timeout", "100", "vision-sidecar"],
         env=env, timeout=120)
    _verified_grounded_sidecar(compose, env)


def _verified_grounded_sidecar(compose: list[str], env: dict[str, str]) -> str:
    container = _run(compose + ["ps", "--quiet", "vision-sidecar"], env=env, timeout=20).stdout.decode().strip()
    if not re.fullmatch(r"[0-9a-f]{12,64}", container):
        raise StackError("expected exactly one grounded vision container")
    actual = _run(["docker", "inspect", "--type", "container", "--format",
                   "{{.Image}} {{.State.Health.Status}}", container], timeout=20).stdout.decode().split()
    if actual != [env["GROUNDED_IMAGE"], "healthy"]:
        raise StackError("grounded vision container failed image or health verification")
    return container


# Runs in the verified container. HTTPConnection never follows redirects or environment
# proxies, and neither the bearer nor model content crosses the docker exec boundary.
_WARM_QWEN_CLIENT = b"""
import http.client, json, pathlib
token = pathlib.Path("/run/secrets/vision-token").read_text().strip()
connection = http.client.HTTPConnection("127.0.0.1", 18637, timeout=600)
try:
    connection.request("POST", "/v1/warmup/qwen", body=b"", headers={"Authorization": "Bearer " + token})
    response = connection.getresponse()
    if response.status == 409:
        raise SystemExit(9)
    if response.status != 200:
        raise SystemExit(1)
    data = response.read(1025)
    if len(data) > 1024 or json.loads(data).get("qwenLoaded") is not True:
        raise SystemExit(1)
finally:
    connection.close()
"""

_WARM_FLORENCE_CLIENT = _WARM_QWEN_CLIENT.replace(b"qwen", b"florence")


def _warm_vision(state: pathlib.Path, shared_root: pathlib.Path, model: str) -> None:
    clients = {"qwen": _WARM_QWEN_CLIENT, "florence": _WARM_FLORENCE_CLIENT}
    if model not in clients:
        raise StackError("unsupported vision warm-up model")
    root = _grounded_model_root(state, _env_values(state), provision=False)
    if root is None:
        raise StackError(f"warm-{model} requires the enabled grounded model profile")
    project = _load_json(state / "target.json")["composeProject"]
    env = _compose_process_environment()
    env.update(GROUNDED_ROOT=str(root), GROUNDED_IMAGE=_di_image_id(project))
    compose = _compose_args(state, shared_root)
    compose.extend(["-f", str(COMPOSE_FILE.with_name("compose.grounded-models.yml"))])
    container = _verified_grounded_sidecar(compose, env)
    result = _run(["docker", "exec", "-i", container, "/usr/local/bin/python", "-B", "-"],
                  input_bytes=clients[model], timeout=600, check=False)
    if result.returncode == 9:
        raise StackError("vision engine busy; no warm-up was queued")
    if result.returncode:
        raise StackError(f"{model.capitalize()} warm-up could not be confirmed")
    print(f"{model.capitalize()} loaded in the selected CPU sidecar; no inference requested")


def _warm_qwen(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    _warm_vision(state, shared_root, "qwen")


def _warm_florence(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    _warm_vision(state, shared_root, "florence")


def _pin_reused_images(state: pathlib.Path, requested: list[str] | None) -> bool:
    """Reuse exact local images only for an explicitly isolated target."""
    target = _load_json(state / "target.json")
    saved = target.get("reusedImages")
    if requested is None and saved is None:
        return False
    project = target.get("composeProject", "")
    if (not PORT_OFFSET or target.get("localPortOffset") != PORT_OFFSET
            or not re.fullmatch(r"media-local-[0-9a-f]{16}", project)
            or project != PROJECT_PREFIX + str(target.get("id", ""))):
        raise StackError("image reuse requires a distinct initialized local target")
    if requested is not None and saved is not None and requested != saved:
        raise StackError("reused image identities differ from the initialized target")
    if requested is not None and saved is None and target.get("databaseSystemIdentifier") is not None:
        raise StackError("image reuse must be selected before initializing the target database")
    images = saved if saved is not None else requested
    if (not isinstance(images, list) or len(images) != 2
            or any(not isinstance(image, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", image)
                   for image in images)):
        raise StackError("image reuse requires exact local Media and Auth Gateway image IDs")
    tags = [project + "-media-runtime:local", project + "-auth-gateway:latest"]
    missing = []
    for image, tag in zip(images, tags):
        resolved = _run(["docker", "image", "inspect", "--format", "{{.Id}}", image], timeout=20).stdout.decode().strip()
        if resolved != image:
            raise StackError("reused local image identity changed")
        existing = _run(["docker", "image", "inspect", "--format", "{{.Id}}", tag], timeout=20, check=False)
        if existing.returncode == 0 and existing.stdout.decode().strip() != image:
            raise StackError("isolated target image tag already belongs to another image")
        if existing.returncode != 0:
            missing.append((image, tag))
    if saved is None:
        target["reusedImages"] = images
        _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    for image, tag in missing:
        _run(["docker", "image", "tag", image, tag], timeout=20)
    return True


def up_target(state: pathlib.Path, shared_root: pathlib.Path, *, reuse_images: list[str] | None = None) -> None:
    target = _load_json(state / "target.json")
    env = _env_values(state)
    if (reuse_images is not None or target.get("reusedImages") is not None) and env.get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED") == "true":
        raise StackError("image reuse requires Document Intelligence to be disabled on this isolated target")
    capture_overrides = _capture_grpc_overrides(state, env) + _capture_source_overrides(state, env)
    if _ensure_delivery_receiver_env_defaults(env):
        _save_env(state, env)
    _validate_delivery_receiver_configuration(env)
    owner_policy_snapshot = _require_lifecycle_subscriber_policy_configuration(env)
    source_rights_allowlist = _source_rights_allowlist_configuration(env, target)
    shared_root = shared_root.resolve(strict=True)
    if str(shared_root) != target.get("sharedRoot"):
        raise StackError("Shared Compose root changed from the initialized target")
    _verify_compose_paths(state, shared_root)
    if _runtime_selection_path(state) is None and env.get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED") == "true":
        # Bootstrap the explicitly enabled DI profile before freezing the launcher.
        run_gradle("install", shared_root, state=state)
    _require_runtime_candidate(state)
    transcode_override = _transcode_override(state, env)
    grounded_root = _grounded_model_root(state, env)
    dino_configuration = _dino_sidecar_configuration(state, env)
    _run(["docker", "info", "--format", "{{.Name}}"], timeout=20)
    if dino_configuration is None:
        _remove_dino_sidecar(target["composeProject"])
    _preflight_compose_ports(state, shared_root)
    # `compose up` reuses an existing image even when the Shared source has changed.
    # Build only the source-backed Auth Gateway; Docker's layer cache keeps unchanged
    # starts cheap and refreshes the continuation routes when their source changes.
    reused = _pin_reused_images(state, reuse_images)
    if not reused:
        _compose(state, shared_root, ["build", "auth-gateway"], timeout=1800)
    _install_tls_target(state, shared_root, env)
    _ensure_license_registrar_identity(state, env)
    _ensure_product_license_registrar_identity(state, env)
    _ensure_document_intelligence_identity(state, env)
    ingester_subject = _ensure_license_ingester_identity(state, env)
    if "MEDIA_RIGHTS_DEV_ENABLED" not in env:
        env["MEDIA_RIGHTS_DEV_ENABLED"] = "true"
        _save_env(state, env)
    _exec_migrations_and_bind(state, shared_root, env)
    compose = _compose_args(state, shared_root,
                            owner_policy_snapshot=owner_policy_snapshot is not None,
                            source_rights_allowlist=source_rights_allowlist is not None)
    index = compose.index("-p")
    compose[index:index] = capture_overrides
    if transcode_override:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(transcode_override)]
    di_image = None
    services = ["auth-gateway", "shared-https", "media"]
    if env.get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED") == "true":
        _compose(state, shared_root, ["build", "document-intelligence"], timeout=2400)
        di_image = _di_image_id(target["composeProject"])
        services.append("document-intelligence")
    runtime_env = _compose_process_environment()
    if grounded_root is not None:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(grounded_root), GROUNDED_IMAGE=di_image)
    if dino_configuration is not None:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(COMPOSE_FILE.with_name("compose.dino-dev.yml"))]
        runtime_env.update(dino_configuration)
    _run(compose + ["up", "-d", *(["--no-build", "--pull", "never"] if reused else []), *services],
         cwd=MEDIA_ROOT, timeout=1200, env=runtime_env)
    if di_image is not None:
        _verify_di_container(state, shared_root, di_image, startup_timeout=480)
        # Compose cannot see changes to the bind-mounted nginx configuration.
        # Reload only after nginx validates the private DI listener configuration.
        _compose(state, shared_root, ["exec", "-T", "shared-https", "nginx", "-t"], timeout=30)
        _compose(state, shared_root, ["exec", "-T", "shared-https", "nginx", "-s", "reload"], timeout=30)
    _wait_http(f"{SHARED_ORIGIN}/health", timeout=180,
               ca_path=state / "certs/shared-https.crt")
    target = _load_json(state / "target.json")
    ingester_membership = _license_ingester_membership_request(state, target, ingester_subject)
    membership_readback = _apply_membership_grant(state, shared_root, ingester_membership, target)
    target["licensedSourceIngesterMembershipRevision"] = membership_readback["membershipRevision"]
    _write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
    # Media runs the installed distribution through a bind mount, which Compose
    # cannot fingerprint. Restart only Media so a fresh installDist takes effect.
    _run(compose + ["restart", "media"], cwd=MEDIA_ROOT, timeout=120, env=runtime_env)
    if _private_ack_configuration(state) is not None:
        _run(compose + ["up", "-d", "--no-deps", "--wait", "--wait-timeout", "90",
                        "private-ack-receiver"], cwd=MEDIA_ROOT, timeout=120, env=runtime_env)
    if grounded_root is not None:
        _start_grounded_sidecar(compose, runtime_env)
    if dino_configuration is not None:
        _start_dino_sidecar(compose, runtime_env)
    # Pin the generated loopback server certificate for the host-side probe.
    # This keeps name and validity checks while avoiding dependence on platform
    # CA handling of the private, locally generated root certificate.
    _wait_http(f"{SHARED_ORIGIN}/health", timeout=180,
               ca_path=state / "certs/shared-https.crt")
    readiness = _wait_media_readiness(f"{MEDIA_ORIGIN}/health/ready", timeout=180)
    print("Private local stack is ready "
          f"({readiness['readinessScope']}; fullProductReady={str(readiness['fullProductReady']).lower()}): "
          f"Keycloak {KEYCLOAK_PORT}, Shared HTTPS {SHARED_PORT}, Media {MEDIA_PORT}.")
    print("Generated credentials and tokens were not displayed.")


def _ensure_owner(state: pathlib.Path, env: dict[str, str], username: str) -> tuple[str, pathlib.Path]:
    if not re.fullmatch(r"[A-Za-z0-9._-]{3,64}", username):
        raise StackError("owner username must be 3-64 safe characters")
    owner_dir = state / "owners"
    owner_dir.mkdir(mode=0o700, exist_ok=True)
    os.chmod(owner_dir, 0o700)
    owner_path = owner_dir / (hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    token = _keycloak_admin_token(env)
    _, clients = _api_json("GET", f"/admin/realms/{REALM}/clients?clientId=ghatana-media-explorer", token)
    if not isinstance(clients, list) or len(clients) != 1 or not isinstance(clients[0].get("id"), str):
        raise StackError("local Media owner client was not imported exactly once")
    _ensure_explorer_token_surface(token, clients[0]["id"])
    had_owner_record = owner_path.exists()
    if had_owner_record:
        owner = _load_json(owner_path)
        if owner.get("username") != username or owner.get("tenant") != "media-local":
            raise StackError("saved local owner identity does not match")
        password = owner.get("password")
        if not isinstance(password, str) or not password:
            raise StackError("saved local owner credential record is incomplete")
    else:
        status, existing_users = _api_json("GET", f"/admin/realms/{REALM}/users?exact=true&username={urllib.parse.quote(username)}", token)
        if status != 200 or not isinstance(existing_users, list):
            raise StackError("local owner lookup failed")
        if existing_users:
            raise StackError("local owner already exists without its private credential record; refusing reset")
        password = secrets.token_urlsafe(36)
        owner = {"format": "media.private-local-dev-owner.v1", "username": username,
                 "subject": None, "tenant": "media-local", "password": password,
                 "createdAt": dt.datetime.now(dt.timezone.utc).isoformat(),
                 "issuer": ISSUER, "clientId": "ghatana-media-explorer"}
        # Persist before the remote-local Keycloak write so a lost response can retry safely.
        _write_private(owner_path, json.dumps(owner, indent=2, sort_keys=True) + "\n", 0o600, exclusive=True)
    status, users = _api_json("GET", f"/admin/realms/{REALM}/users?exact=true&username={urllib.parse.quote(username)}", token)
    if status != 200 or not isinstance(users, list):
        raise StackError("local owner lookup failed")
    if len(users) > 1:
        raise StackError("local owner identity is ambiguous")
    if not users:
        if owner.get("subject") is not None:
            raise StackError("saved local owner no longer exists; refusing credential replacement")
        payload = {
            "username": username, "enabled": True, "emailVerified": False,
            "attributes": {"tenant_id": ["media-local"]},
            "credentials": [{"type": "password", "value": password, "temporary": False}],
        }
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/users", token, payload)
        if status not in (201, 204):
            raise StackError("local owner account could not be created")
        status, users = _api_json("GET", f"/admin/realms/{REALM}/users?exact=true&username={urllib.parse.quote(username)}", token)
        if status != 200 or not isinstance(users, list) or len(users) != 1:
            raise StackError("local owner account readback failed")
    elif not had_owner_record:
        owner_path.unlink(missing_ok=True)
        raise StackError("local owner already exists without its private credential record; refusing reset")
    user = users[0]
    subject = user.get("id")
    if not isinstance(subject, str) or not subject:
        raise StackError("local owner identity is invalid")
    attributes = user.get("attributes") or {}
    if attributes.get("tenant_id") != ["media-local"]:
        raise StackError("local owner tenant attributes do not match the target")
    pinned_subject = owner.get("subject")
    if pinned_subject is not None and pinned_subject != subject:
        raise StackError("local owner subject changed; refusing identity replacement")
    for role_name in OWNER_REALM_ROLES:
        status, role = _api_json("GET", f"/admin/realms/{REALM}/roles/{urllib.parse.quote(role_name, safe='')}", token)
        if status != 200 or not isinstance(role, dict):
            raise StackError("required local owner route role is unavailable")
        status, _ = _api_json("POST", f"/admin/realms/{REALM}/users/{subject}/role-mappings/realm", token, [role])
        if status not in (200, 204):
            raise StackError("local owner route role could not be assigned")
    owner["subject"] = subject
    _write_private(owner_path, json.dumps(owner, indent=2, sort_keys=True) + "\n", 0o400)
    return subject, owner_path


def _workspace_id(tenant: str, principal: str) -> str:
    digest = hashlib.sha256((tenant + "\0" + principal).encode()).hexdigest()[:32]
    return "dev-workspace." + digest


def owner_target(
        state: pathlib.Path, shared_root: pathlib.Path, username: str, tenant: str, *,
        update_shared_scopes: bool = False, update_vision_scope: bool = False,
        initial_vision_scope: bool = False) -> None:
    if tenant != "media-local":
        raise StackError("the isolated local target only provisions tenant media-local")
    if initial_vision_scope and (update_shared_scopes or update_vision_scope):
        raise StackError("initial vision scope cannot be combined with an owner scope update")
    target = _load_json(state / "target.json")
    env = _env_values(state)
    _verify_compose_paths(state, shared_root)
    if (target.get("tenant") != tenant or target.get("databaseSystemIdentifier") is None
            or not isinstance(target.get("targetBindingRef"), str)):
        raise StackError("local target has not completed its database binding")
    subject, owner_file = _ensure_owner(state, env, username)
    # Shared principal mapping is exactly oidc:<first 12 bytes SHA-256(issuer)>:<Keycloak sub>.
    principal = "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":" + subject
    workspace = _workspace_id(tenant, principal)
    owner_request_file = owner_file.with_name(owner_file.stem + "-membership-request.json")
    owner_update_request_file = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
    vision_file = owner_file.with_name(owner_file.stem + "-membership-request-r4.json")
    direct_vision_file = owner_file.with_name(owner_file.stem + "-membership-request-vision-r2.json")
    if initial_vision_scope and owner_request_file.exists():
        original = _load_json(owner_request_file)
        if original.get("scopes") != VISION_OWNER_SCOPES:
            raise StackError("existing owners require --update-vision-scope")
    if vision_file.exists() or direct_vision_file.exists():
        request = _owner_workspace_request(state, username)
    elif update_vision_scope:
        prior = _owner_workspace_request(state, username)
        if prior["scopes"] == VISION_OWNER_SCOPES:
            request = prior
        elif prior["scopes"] != OWNER_SCOPES or prior["expectedRevision"] not in ("0", "2"):
            raise StackError("vision scope requires the existing exact multimodal membership revision")
        else:
            # The Shared administrator must confirm the prior grant before a new revision is prepared.
            _apply_membership_grant(state, shared_root, prior, target)
            next_revision = str(int(prior["expectedRevision"]) + 1)
            request = {**prior, "requestId": str(uuid.uuid4()), "expectedRevision": next_revision,
                       "scopes": VISION_OWNER_SCOPES}
            _validate_owner_membership_request(request, tenant, principal,
                                               expected_revision=next_revision, scopes=VISION_OWNER_SCOPES)
            destination = direct_vision_file if next_revision == "1" else vision_file
            _write_private(destination, json.dumps(request, indent=2, sort_keys=True) + "\n",
                           0o400, exclusive=True)
    elif owner_update_request_file.exists():
        original = _load_json(owner_request_file)
        request = _owner_scope_update_request(state, username, original, allow_new_revision=update_shared_scopes)
        _validate_owner_membership_request(request, tenant, principal,
                                           expected_revision=request["expectedRevision"], scopes=request["scopes"])
    elif owner_request_file.exists():
        original = _load_json(owner_request_file)
        original_scopes = original.get("scopes")
        if original_scopes in (LEGACY_OWNER_SCOPES, PRE_MULTIMODAL_OWNER_SCOPES) and update_shared_scopes:
            request = _owner_scope_update_request(state, username, original)
            _validate_owner_membership_request(request, tenant, principal,
                                               expected_revision=request["expectedRevision"], scopes=OWNER_SCOPES)
        elif original_scopes in (LEGACY_OWNER_SCOPES, PRE_MULTIMODAL_OWNER_SCOPES):
            request = original
            _validate_owner_membership_request(request, tenant, principal, expected_revision="0",
                                               scopes=original_scopes)
        else:
            request = original
            scopes = original_scopes if original_scopes == VISION_OWNER_SCOPES else OWNER_SCOPES
            _validate_owner_membership_request(request, tenant, principal,
                                               expected_revision="0", scopes=scopes)
    else:
        expires = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=30)).isoformat().replace("+00:00", "Z")
        scopes = VISION_OWNER_SCOPES if initial_vision_scope else OWNER_SCOPES
        request = {
            "action": "grant", "tenantId": tenant, "workspaceId": workspace,
            "principalId": principal, "requestId": str(uuid.uuid4()), "expectedRevision": "0",
            "scopes": scopes, "expiresAt": expires,
        }
        _write_private(owner_request_file, json.dumps(request, indent=2, sort_keys=True) + "\n", 0o400, exclusive=True)
        _validate_owner_membership_request(request, tenant, principal,
                                           expected_revision="0", scopes=scopes)
    _membership_grant_readback(
        _compose(state, shared_root,
            ["exec", "--user", "0:0", "-T", "auth-gateway", "/app/bin/auth-gateway", "--workspace-membership-admin"],
            input_bytes=json.dumps(request, separators=(",", ":")).encode(), timeout=60, check=False),
        request, target)
    print(f"Provisioned local owner {username} for tenant {tenant}.")
    print(f"Password is saved in the private owner credential file: {owner_file}")
    print("No credentials or tokens were displayed.")
    print("Shared membership was durably applied and read back by its private administrator.")


@contextlib.contextmanager
def _gradle_lock() -> object:
    # Lock checkout inodes, never a build directory that clean can unlink.
    # Composite siblings can be symlinks shared by otherwise distinct worktrees.
    root = MEDIA_ROOT.resolve(strict=True)
    siblings = ("ghatana", "ghatana-shared", "ghatana-kernel", "ghatana-tools", "ghatana-lifecycle")
    roots = {root, *((root.parent / name).resolve() for name in siblings
                     if (root.parent / name).is_dir())}
    with contextlib.ExitStack() as handles:
        for path in sorted(roots):
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
            handles.callback(os.close, fd)
            fcntl.flock(fd, fcntl.LOCK_EX)
        yield


@contextlib.contextmanager
def _build_processes():
    # This single-purpose CLI has no unrelated children. Even a single-use
    # Gradle daemon can detach from its client's process group. Adopt it on
    # client exit and drain descendants before reading XML or releasing locks.
    if not sys.platform.startswith("linux"):
        raise StackError("managed Gradle execution requires a Linux worker")
    prctl = ctypes.CDLL(None).prctl
    set_child_subreaper = 36
    if prctl(set_child_subreaper, 1, 0, 0, 0) != 0:
        raise StackError("cannot supervise Gradle descendants")

    def interrupt(signum, frame):
        raise StackError("managed Gradle execution interrupted")

    previous = {sig: signal.signal(sig, interrupt)
                for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT)}
    try:
        yield
    finally:
        for sig in previous:
            signal.signal(sig, signal.SIG_IGN)
        try:
            cleanup_deadline = time.monotonic() + 5
            termination_sent = False
            kill_sent = False
            while True:
                try:
                    child_pid, _ = os.waitpid(-1, os.WNOHANG)
                except ChildProcessError:
                    break
                if child_pid > 0:
                    continue
                children_file = pathlib.Path(f"/proc/{os.getpid()}/task/{os.getpid()}/children")
                try:
                    children = [int(value) for value in children_file.read_text().split()]
                except (OSError, ValueError):
                    children = []
                if not children:
                    break
                now = time.monotonic()
                if now >= cleanup_deadline and not termination_sent:
                    for child in children:
                        with contextlib.suppress(ProcessLookupError):
                            os.kill(child, signal.SIGTERM)
                    termination_sent = True
                    cleanup_deadline = now + 2
                elif now >= cleanup_deadline and not kill_sent:
                    for child in children:
                        with contextlib.suppress(ProcessLookupError):
                            os.kill(child, signal.SIGKILL)
                    kill_sent = True
                    cleanup_deadline = now + 5
                elif now >= cleanup_deadline:
                    raise StackError("managed Gradle descendants did not exit after bounded process-tree cleanup")
                time.sleep(0.05)
        finally:
            prctl(set_child_subreaper, 0, 0, 0, 0)
            for sig, handler in previous.items():
                signal.signal(sig, handler)


def _is_jdk27(version_text: str) -> bool:
    return re.search(r'"27(?:[.+-]|"|$)', version_text) is not None


def _selector_module(selector: str) -> str:
    return TEST_SELECTOR_MODULES.get(
        selector, "modules:production:dubbing" if selector == "dubbing-stale-alignment" else "integration-tests")


def _selector_gradle_task(selector: str) -> str:
    return "integrationSoakTest" if selector in SOAK_TEST_SELECTORS else "test"


def _selector_gradle_command(selector: str, *, offline: bool = True) -> list[str]:
    if selector not in TEST_SELECTORS:
        raise StackError("test selector is not in the local runner allowlist")
    test_filter = TEST_SELECTORS[selector]
    method = TEST_SELECTOR_METHODS.get(selector)
    if method is not None:
        test_filter = f"{test_filter}.{method}"
    if selector in FULL_COMPOSITE_TEST_SELECTORS:
        profile = ["-Pghatana.media.compositeScope=FULL"]
    else:
        if selector in VISION_DI_FOCUSED_SELECTORS:
            focused_module = "vision" if selector.startswith("vision-di-") \
                    and selector != "vision-di-launcher-grounded" else "launcher"
        else:
            focused_module = "launcher" if selector in TEST_SELECTOR_MODULES else "runtime-integration"
        profile = ["-Pghatana.media.compositeScope=FOCUSED",
                   f"-Pghatana.media.focusedModules={focused_module}"]
    offline_args = ["--offline"] if offline else []
    return [
        "./gradlew", "-Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE",
        *profile, f":services:media:{_selector_module(selector)}:{_selector_gradle_task(selector)}",
        "--tests", test_filter, *offline_args,
    ]


def _selector_report_path(selector: str) -> pathlib.Path:
    if selector not in TEST_SELECTORS:
        raise StackError("test selector is not in the local runner allowlist")
    # Gradle writes one XML report per test class, even when --tests selects one method.
    module = MEDIA_ROOT.joinpath(*_selector_module(selector).split(":"))
    return module / "build/test-results" / _selector_gradle_task(selector) / f"TEST-{TEST_SELECTORS[selector]}.xml"


def _journey_test_plan(selection: str) -> tuple[tuple[tuple[str, str | None], ...], dict[str, bool]]:
    """Resolve filters and runtime needs through the source validator, never caller-supplied metadata."""
    if not JOURNEY_SELECTOR_PATTERN.fullmatch(selection):
        raise StackError("journey selector must be J-01 through J-30")
    script = MEDIA_ROOT / "scripts/check-journey-selectors.mjs"
    try:
        result = subprocess.run(
            ["node", str(script), "--print", selection, "--json"],
            cwd=MEDIA_ROOT,
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise StackError("journey selector manifest validation could not run") from exc
    if result.returncode != 0:
        raise StackError("journey selector manifest validation failed")
    try:
        plan = json.loads(result.stdout)
    except json.JSONDecodeError as exc:
        raise StackError("journey selector manifest returned malformed metadata") from exc
    return _parse_journey_test_plan(selection, plan)


def _parse_journey_test_plan(
        selection: str, plan: object) -> tuple[tuple[tuple[str, str | None], ...], dict[str, bool]]:
    requirements = plan.get("requirements") if isinstance(plan, dict) else None
    names = {"needsLocalModel", "needsChromium", "needsNode", "needsFfmpeg", "requiresVerifiedLicenseCatalog"}
    if (not isinstance(plan, dict) or plan.get("journeyId") != selection
            or set(plan) != {"journeyId", "testSelectors", "requirements"}
            or not isinstance(requirements, dict) or set(requirements) != names
            or any(type(value) is not bool for value in requirements.values())
            or not isinstance(plan.get("testSelectors"), list)):
        raise StackError("journey selector manifest returned malformed metadata")
    selected: list[tuple[str, str | None]] = []
    seen: set[tuple[str, str | None]] = set()
    for value in plan["testSelectors"]:
        if not isinstance(value, str):
            raise StackError("journey selector manifest returned malformed test filters")
        match = JOURNEY_TEST_FILTER_PATTERN.fullmatch(value)
        if match is None:
            raise StackError("journey selector manifest returned an out-of-scope test filter")
        entry = (match.group(1), match.group(2))
        if entry in seen:
            raise StackError("journey selector manifest returned a duplicate test filter")
        seen.add(entry)
        selected.append(entry)
    if not selected:
        raise StackError("journey selector manifest returned no test filters")
    return tuple(selected), requirements


def _journey_test_plans(
        selections: list[str]) -> list[tuple[tuple[tuple[str, str | None], ...], dict[str, bool]]]:
    """Validate the source tree once for the entire batch."""
    if (len(selections) < 2 or len(set(selections)) != len(selections)
            or any(not JOURNEY_SELECTOR_PATTERN.fullmatch(item) for item in selections)):
        raise StackError("a journey batch needs distinct J-01 through J-30 IDs")
    script = MEDIA_ROOT / "scripts/check-journey-selectors.mjs"
    try:
        result = subprocess.run(["node", str(script), "--batch-json", *selections], cwd=MEDIA_ROOT,
                                capture_output=True, text=True, timeout=30, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise StackError("journey selector manifest validation could not run") from exc
    if result.returncode != 0:
        raise StackError("journey selector manifest validation failed")
    try:
        plans = json.loads(result.stdout)
    except json.JSONDecodeError as exc:
        raise StackError("journey selector manifest returned malformed metadata") from exc
    if not isinstance(plans, list) or len(plans) != len(selections):
        raise StackError("journey selector manifest returned malformed batch metadata")
    return [_parse_journey_test_plan(selection, plan) for selection, plan in zip(selections, plans)]


def _journey_test_selectors(selection: str) -> tuple[tuple[tuple[str, str | None], ...], bool]:
    selectors, requirements = _journey_test_plan(selection)
    return selectors, requirements["requiresVerifiedLicenseCatalog"]


def _journey_selector_gradle_command(
        selectors: tuple[tuple[str, str | None], ...], *, offline: bool = True) -> list[str]:
    if not selectors:
        raise StackError("journey selector manifest returned no test filters")
    command = [
        "./gradlew", "-Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE",
        "-Pghatana.media.compositeScope=FULL", ":services:media:integration-tests:test",
        "--console=plain",
    ]
    for test_class, method in selectors:
        command.extend(("--tests", test_class if method is None else f"{test_class}.{method}"))
    if offline:
        command.append("--offline")
    return command


def _require_journey_test_task_execution(output: str, run_id: str, *, allow_failed: bool = False) -> None:
    # Gradle may repeat a plain heading when it interleaves task output. Only
    # the test task actions identify actual execution. A skipped or cached
    # task cannot produce this invocation's ordered pair of markers.
    output = "\n".join(output.splitlines())
    outcomes = re.findall(
        r"^> Task :services:media:integration-tests:test(?: (UP-TO-DATE|FROM-CACHE|SKIPPED|NO-SOURCE|FAILED))?[ 	]*$",
        output, flags=re.MULTILINE)
    markers = [line for line in output.splitlines() if line.startswith("MEDIA_JOURNEY_TASK ")]
    start = f"MEDIA_JOURNEY_TASK {run_id} START"
    end = f"MEDIA_JOURNEY_TASK {run_id} END"
    completed = outcomes and not any(outcomes) and markers == [start, end]
    failed = (allow_failed and outcomes and outcomes[-1] == "FAILED" and not any(outcomes[:-1])
              and markers == [start])
    if not (completed or failed):
        raise StackError("journey integration test task did not execute exactly once")


def _journey_report_path(test_class: str) -> pathlib.Path:
    if not re.fullmatch(JOURNEY_TEST_FILTER_PATTERN, test_class):
        raise StackError("journey test class is outside the integration-test package")
    return MEDIA_ROOT / "integration-tests/build/test-results/test" / f"TEST-{test_class}.xml"


def _validate_journey_junit_result(
        xml_bytes: bytes, selection: str, test_class: str,
        class_selectors: tuple[str, ...] | None, *, require_clean: bool = True) -> tuple[int, int, int, int]:
    try:
        root = ET.fromstring(xml_bytes)
    except ET.ParseError as exc:
        raise StackError("journey JUnit result is unreadable") from exc
    if root.tag not in ("testsuite", "testsuites"):
        raise StackError("journey JUnit result has an unexpected XML root")
    suites = [root] if root.tag == "testsuite" else list(root.findall("testsuite"))
    if not suites or any(suite.find("testsuite") is not None for suite in suites):
        raise StackError("journey JUnit result has an invalid suite structure")
    cases = [case for suite in suites for case in suite.findall("testcase")]
    if not cases:
        raise StackError(f"journey {selection} produced no test cases for {test_class}")
    names: set[str] = set()
    for case in cases:
        if case.attrib.get("classname") != test_class:
            raise StackError("journey JUnit result contains an unrelated test class")
        method_name = case.attrib.get("name", "").removesuffix("()")
        if class_selectors is not None and method_name not in class_selectors:
            raise StackError("journey JUnit result contains an unselected test method")
        names.add(method_name)
    if class_selectors is not None and not set(class_selectors).issubset(names):
        raise StackError("journey JUnit result omitted a selected test method")

    failures = sum(len(case.findall("failure")) for case in cases)
    errors = sum(len(case.findall("error")) for case in cases)
    skipped = sum(len(case.findall("skipped")) for case in cases)
    counts = (len(cases), skipped, failures, errors)
    for suite in suites:
        direct_cases = suite.findall("testcase")
        try:
            declared = tuple(int(suite.attrib.get(name, "0"))
                             for name in ("tests", "skipped", "failures", "errors"))
        except ValueError as exc:
            raise StackError("journey JUnit suite summary is invalid") from exc
        actual = (len(direct_cases),
                  sum(len(case.findall("skipped")) for case in direct_cases),
                  sum(len(case.findall("failure")) for case in direct_cases),
                  sum(len(case.findall("error")) for case in direct_cases))
        if declared != actual:
            raise StackError("journey JUnit suite summary does not match its test cases")
    if root.tag == "testsuites" and any(name in root.attrib for name in ("tests", "skipped", "failures", "errors")):
        try:
            declared = tuple(int(root.attrib.get(name, "0"))
                             for name in ("tests", "skipped", "failures", "errors"))
        except ValueError as exc:
            raise StackError("journey JUnit root summary is invalid") from exc
        if declared != counts:
            raise StackError("journey JUnit root summary does not match its test cases")
    if require_clean and (skipped or failures or errors):
        raise StackError(
            f"journey JUnit result is not clean (tests={len(cases)}, skipped={skipped}, "
            f"failures={failures}, errors={errors})")
    return counts


def _report_signature(path: pathlib.Path) -> tuple[int, int, int, int] | None:
    try:
        result = path.stat()
    except FileNotFoundError:
        return None
    return (result.st_dev, result.st_ino, result.st_size, result.st_mtime_ns)


def _validate_junit_result(xml_bytes: bytes, selector: str) -> tuple[int, int, int, int]:
    """Validate the exact class/method selected by the local runner."""
    try:
        root = ET.fromstring(xml_bytes)
    except ET.ParseError as exc:
        raise StackError("focused JUnit result is unreadable") from exc
    if root.tag not in ("testsuite", "testsuites"):
        raise StackError("focused JUnit result has an unexpected XML root")

    expected_class = TEST_SELECTORS[selector]
    expected_method = TEST_SELECTOR_METHODS.get(selector)
    suites = [root] if root.tag == "testsuite" else list(root.findall("testsuite"))
    if not suites or any(suite.find("testsuite") is not None for suite in suites):
        raise StackError("focused JUnit result has an invalid suite structure")
    cases = [case for suite in suites for case in suite.findall("testcase")]
    if not cases:
        raise StackError("focused JUnit result contains no test cases")

    selected = []
    for case in cases:
        class_name = case.attrib.get("classname")
        if class_name != expected_class:
            raise StackError("focused JUnit result contains an unrelated test class")
        if expected_method is not None:
            # Gradle's JUnit XML commonly appends () to the Java method name.
            method_name = case.attrib.get("name", "").removesuffix("()")
            if method_name != expected_method:
                raise StackError("focused JUnit result does not match the selected test method")
        selected.append(case)

    failures = sum(len(case.findall("failure")) for case in selected)
    errors = sum(len(case.findall("error")) for case in selected)
    skipped = sum(len(case.findall("skipped")) for case in selected)
    suite_counts = (len(selected), skipped, failures, errors)
    for suite in suites:
        direct_cases = suite.findall("testcase")
        direct_failures = sum(len(case.findall("failure")) for case in direct_cases)
        direct_errors = sum(len(case.findall("error")) for case in direct_cases)
        direct_skipped = sum(len(case.findall("skipped")) for case in direct_cases)
        try:
            declared = tuple(int(suite.attrib.get(name, "0")) for name in ("tests", "skipped", "failures", "errors"))
        except ValueError as exc:
            raise StackError("focused JUnit suite summary is invalid") from exc
        actual = (len(direct_cases), direct_skipped, direct_failures, direct_errors)
        if declared != actual:
            raise StackError("focused JUnit suite summary does not match its test cases")
    if root.tag == "testsuites" and any(name in root.attrib for name in ("tests", "skipped", "failures", "errors")):
        try:
            declared = tuple(int(root.attrib.get(name, "0")) for name in ("tests", "skipped", "failures", "errors"))
        except ValueError as exc:
            raise StackError("focused JUnit root summary is invalid") from exc
        if declared != suite_counts:
            raise StackError("focused JUnit root summary does not match its test cases")
    if skipped or failures or errors:
        raise StackError(
            f"focused JUnit result is not clean (tests={len(selected)}, skipped={skipped}, "
            f"failures={failures}, errors={errors})"
        )
    return (len(selected), skipped, failures, errors)


def _capture_junit_result(path: pathlib.Path, selector: str) -> tuple[tuple[int, int, int, int], tuple[int, int, int, int]]:
    try:
        with path.open("rb") as stream:
            metadata = os.fstat(stream.fileno())
            xml_bytes = stream.read()
            after_read = os.fstat(stream.fileno())
    except OSError as exc:
        raise StackError(f"focused Gradle selector {selector} produced no readable JUnit XML result") from exc
    signature = (metadata.st_dev, metadata.st_ino, metadata.st_size, metadata.st_mtime_ns)
    final_signature = (after_read.st_dev, after_read.st_ino, after_read.st_size, after_read.st_mtime_ns)
    if signature != final_signature:
        raise StackError("focused JUnit result changed while it was being captured")
    counts = _validate_junit_result(xml_bytes, selector)
    return signature, counts


def _capture_journey_junit_result(
        path: pathlib.Path, selection: str, test_class: str,
        class_selectors: tuple[str, ...] | None) -> tuple[tuple[int, int, int, int], tuple[int, int, int, int]]:
    try:
        with path.open("rb") as stream:
            metadata = os.fstat(stream.fileno())
            xml_bytes = stream.read()
            after_read = os.fstat(stream.fileno())
    except OSError as exc:
        raise StackError(f"journey {selection} produced no readable JUnit result for {test_class}") from exc
    signature = (metadata.st_dev, metadata.st_ino, metadata.st_size, metadata.st_mtime_ns)
    final_signature = (after_read.st_dev, after_read.st_ino, after_read.st_size, after_read.st_mtime_ns)
    if signature != final_signature:
        raise StackError("journey JUnit result changed while it was being captured")
    counts = _validate_journey_junit_result(xml_bytes, selection, test_class, class_selectors)
    return signature, counts


def _journey_failure_cases(
        reports: dict[str, pathlib.Path], previous: dict[str, tuple[int, int, int, int] | None],
        started_ns: int, class_methods: dict[str, set[str] | None]) -> list[str]:
    """Identify fresh selected failures without exposing test output or credentials."""
    failures = []
    for test_class, path in reports.items():
        signature = _report_signature(path)
        if signature is None or signature == previous[test_class] or signature[3] < started_ns:
            continue
        try:
            root = ET.parse(path).getroot()
        except (OSError, ET.ParseError):
            continue
        for case in root.iter("testcase"):
            method = case.attrib.get("name", "").removesuffix("()")
            selected = class_methods[test_class]
            if (case.attrib.get("classname") != test_class or not re.fullmatch(r"[A-Za-z_$][\w$]*", method)
                    or (selected is not None and method not in selected)):
                continue
            if case.find("failure") is not None or case.find("error") is not None:
                failures.append(f"{test_class}.{method}")
    return failures[:10]


def _validate_junit_freshness(
    before: tuple[int, int, int, int] | None,
    after: tuple[int, int, int, int],
    started_ns: int,
    *,
    reused: bool,
) -> None:
    # Gradle may legitimately retain a report for an UP-TO-DATE task. Otherwise,
    # require an output produced during this invocation, not a leftover report.
    if reused:
        return
    if before is not None and before == after:
        raise StackError("focused Gradle selector did not replace its stale JUnit result")
    if after[3] < started_ns:
        raise StackError("focused Gradle selector produced a stale JUnit result")


def _configure_render_tool_environment(env: dict[str, str]) -> None:
    for variable, source in (
        ("MEDIA_DEV_RENDER_FFMPEG", "GHATANA_MEDIA_FFMPEG"),
        ("MEDIA_DEV_RENDER_FFPROBE", "GHATANA_MEDIA_FFPROBE"),
    ):
        if not env.get(variable, "").strip():
            configured = env.get(source, "").strip()
            if configured:
                env[variable] = configured

    for variable, executable in (
        ("MEDIA_DEV_RENDER_FFMPEG", "ffmpeg"),
        ("MEDIA_DEV_RENDER_FFPROBE", "ffprobe"),
    ):
        if not env.get(variable, "").strip():
            resolved = shutil.which(executable, path=env.get("PATH"))
            if resolved:
                env[variable] = resolved

    for variable, source in (
        ("GHATANA_MEDIA_FFMPEG", "MEDIA_DEV_RENDER_FFMPEG"),
        ("GHATANA_MEDIA_FFPROBE", "MEDIA_DEV_RENDER_FFPROBE"),
    ):
        if not env.get(variable, "").strip():
            resolved = env.get(source, "").strip()
            if resolved:
                env[variable] = resolved


def _configure_playwright_browser_environment(env: dict[str, str], managed_browser: pathlib.Path,
                                              default_browser: pathlib.Path) -> None:
    # Respect explicit configuration and never download browsers during a test.
    if "PLAYWRIGHT_BROWSERS_PATH" in env:
        return
    executable = pathlib.Path("chromium-1243/chrome-linux64/chrome")
    if not (default_browser / executable).is_file() and (managed_browser / executable).is_file():
        env["PLAYWRIGHT_BROWSERS_PATH"] = str(managed_browser)


def _gradle_environment() -> dict[str, str]:
    jdk_root = pathlib.Path.home() / ".gradle/jdks"
    candidates = sorted(jdk_root.glob("*/bin/java"), reverse=True)
    java = None
    for candidate in candidates:
        result = _run([str(candidate), "-version"], timeout=5, check=False)
        text = (result.stderr + result.stdout).decode(errors="replace")
        if result.returncode == 0 and _is_jdk27(text):
            java = candidate.resolve().parent.parent
            break
    if java is None:
        current = os.environ.get("JAVA_HOME")
        if current:
            version = _run([str(pathlib.Path(current) / "bin/java"), "-version"], timeout=5, check=False)
            if _is_jdk27((version.stderr + version.stdout).decode(errors="replace")):
                java = pathlib.Path(current)
    if java is None:
        raise StackError("JDK 27 is required for the exact offline integration selectors")
    env = os.environ.copy()
    env["JAVA_HOME"] = str(java)
    env["PATH"] = str(java / "bin") + os.pathsep + env.get("PATH", "")
    _configure_playwright_browser_environment(env, pathlib.Path("/tmp/ghatana-playwright-browsers"),
                                              pathlib.Path.home() / ".cache/ms-playwright")
    _configure_render_tool_environment(env)
    return env


def _dino_tracking_test_environment(env: dict[str, str]) -> None:
    """Select the installed DEV candidate without downloading or changing model files."""
    root = pathlib.Path.home() / ".local/share/ghatana-media"
    python = pathlib.Path(env.get("MEDIA_DINO_SMOKE_PYTHON", str(root / "runtimes/vision-venv/bin/python")))
    model = pathlib.Path(env.get("MEDIA_DINO_SMOKE_MODEL_DIR", str(root / "models/grounding-dino-tiny")))
    if not python.is_file() or not os.access(python, os.X_OK) or not model.is_dir():
        raise StackError("J-05 requires an installed DINO Python runtime and pinned model; "
                         "set MEDIA_DINO_SMOKE_PYTHON and MEDIA_DINO_SMOKE_MODEL_DIR")
    env["MEDIA_DINO_SMOKE_REPO"] = str(MEDIA_ROOT)
    # Preserve the venv executable path so Python can discover its pyvenv.cfg.
    env["MEDIA_DINO_SMOKE_PYTHON"] = str(python.absolute())
    env["MEDIA_DINO_SMOKE_MODEL_DIR"] = str(model.resolve())


def _licensed_source_test_environment(
        state: pathlib.Path, env: dict[str, str], *, include_product_license_registrar: bool = False) -> None:
    private_env = _env_values(state)
    registrar_subject = _ensure_license_registrar_identity(state, private_env)
    ingester_subject = _ensure_license_ingester_identity(state, private_env)
    registrar_secret_file = state / "secrets/media-license-source-registrar-client-secret"
    ingester_secret_file = state / "secrets/media-licensed-source-ingester-client-secret"
    # Secret values stay in owner-only files; the integration test reads them in-memory only
    # to request short-lived client_credentials tokens from the local OIDC issuer.
    _read_private(registrar_secret_file, max_bytes=4_096)
    _read_private(ingester_secret_file, max_bytes=4_096)
    token_url = f"{KEYCLOAK_ORIGIN}/realms/{REALM}/protocol/openid-connect/token"
    env.update({
        "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT": registrar_subject,
        "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID": LICENSE_REGISTRAR_CLIENT,
        "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE": str(registrar_secret_file.resolve(strict=True)),
        "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL": token_url,
        "MEDIA_DEV_LICENSE_INPUT_SUBJECT": ingester_subject,
        "MEDIA_DEV_LICENSE_INPUT_CLIENT_ID": LICENSE_INGESTER_CLIENT,
        "MEDIA_DEV_LICENSE_INPUT_CLIENT_SECRET_FILE": str(ingester_secret_file.resolve(strict=True)),
        "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL": token_url,
        "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE":
            str(MEDIA_ROOT / "config/development/verified-source-license-catalog.json"),
        "MEDIA_DEV_LICENSE_EVIDENCE_ROOT": str(MEDIA_ROOT.resolve()),
        "MEDIA_RIGHTS_DEV_ENABLED": "true",
        "MEDIA_DEV_IDENTITY_ENABLED": "false",
        "MEDIA_OIDC_REQUIRED": "true",
        "MEDIA_OIDC_ISSUER": ISSUER,
        "MEDIA_OIDC_JWKS_URI": f"{KEYCLOAK_ORIGIN}/realms/{REALM}/protocol/openid-connect/certs",
        "MEDIA_OIDC_AUDIENCE": AUDIENCE,
        "MEDIA_OIDC_TENANT_CLAIM": "tenant_id",
        "MEDIA_OIDC_PERMISSION_CLAIMS": "realm_access.roles",
        "MEDIA_OIDC_CLOCK_SKEW_SECONDS": "30",
    })
    if include_product_license_registrar:
        product_registrar_subject = _ensure_product_license_registrar_identity(state, private_env)
        product_registrar_secret_file = state / "secrets/media-product-license-registrar-client-secret"
        _read_private(product_registrar_secret_file, max_bytes=4_096)
        env.update({
            "MEDIA_LICENSE_REGISTRAR_SUBJECT": product_registrar_subject,
            "MEDIA_LICENSE_REGISTRAR_CLIENT_ID": PRODUCT_LICENSE_REGISTRAR_CLIENT,
            "MEDIA_LICENSE_REGISTRAR_TOKEN_URL": token_url,
            "MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE": str(product_registrar_secret_file.resolve(strict=True)),
            "MEDIA_LICENSE_SOURCE_CATALOG_FILE":
                str(MEDIA_ROOT / "config/development/verified-source-license-catalog.json"),
            "MEDIA_LICENSE_EVIDENCE_ROOT": str(MEDIA_ROOT.resolve()),
        })


def _execute_gradle(command, cwd, env, *, capture=False, timeout=7200):
    args = [*command, "--no-daemon"]

    def expired(signum, frame):
        raise StackError("managed Gradle execution timed out")

    # Keep the supervisor free to reap adopted children while Gradle is
    # running. Crash tests wait for orphaned encoder PIDs to disappear before
    # continuing, so waiting only for the wrapper here would deadlock them.
    with tempfile.TemporaryFile() if capture else contextlib.nullcontext() as log:
        with _build_processes():
            try:
                process = subprocess.Popen(
                    args, cwd=cwd, env=env, stdout=log, stderr=log, start_new_session=True)
            except OSError as exc:
                raise StackError("Gradle wrapper unavailable") from exc
            previous = signal.signal(signal.SIGALRM, expired)
            try:
                signal.setitimer(signal.ITIMER_REAL, timeout)
                while process.returncode is None:
                    pid, status = os.waitpid(-1, 0)
                    if pid == process.pid:
                        process.returncode = os.waitstatus_to_exitcode(status)
            finally:
                signal.setitimer(signal.ITIMER_REAL, 0)
                signal.signal(signal.SIGALRM, previous)
                if process.returncode is None:
                    with contextlib.suppress(ProcessLookupError):
                        os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        with contextlib.suppress(ProcessLookupError):
                            os.killpg(process.pid, signal.SIGKILL)
                        try:
                            process.wait(timeout=5)
                        except subprocess.TimeoutExpired as cleanup_timeout:
                            raise StackError(
                                "managed Gradle wrapper did not exit after forced process-tree termination"
                            ) from cleanup_timeout
        if not capture and process.returncode:
            raise StackError(f"Gradle failed with exit {process.returncode}")
        if log is not None:
            log.seek(0)
        return subprocess.CompletedProcess(args, process.returncode, log.read() if log else b"", b"")


GRADLE_OPERATIONS = {
    "help": ("runtime-integration", "help"),
    "build": ("launcher", ":services:media:launcher:build"),
    "install": ("launcher", ":services:media:launcher:installDist"),
    "clean": ("runtime-integration", "clean"),
    "source-rights-installed": ("runtime-integration",
                                ":services:media:integration-tests:sourceRightsInstalledDistributionTest"),
}


def _stage_document_intelligence_client_repository(state: pathlib.Path, env: dict[str, str]) -> pathlib.Path:
    """Build and validate the source-free client install set under this target's private state."""
    artifacts = state / "artifacts"
    artifacts.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(artifacts, 0o700)
    repository = artifacts / "media-install-set"
    if repository.is_symlink():
        raise StackError("Document Intelligence install-set repository may not be a symbolic link")
    node = shutil.which("node", path=env.get("PATH"))
    if not node:
        raise StackError("Node.js is required to stage the source-free Document Intelligence client")

    # Packaging invokes Gradle. Check the complete install set first, while the
    # managed checkout lock protects both cache lookup and consumption.
    env = {**env, "GHATANA_ROOT": str(MEDIA_ROOT.parent / "ghatana")}

    def verify(candidate: pathlib.Path, *, required: bool) -> bool:
        result = _run([node, "scripts/verify-media-install-set.mjs", str(candidate), "--current-source"],
                      cwd=MEDIA_ROOT, env=env, timeout=120, check=required, capture=not required)
        return result.returncode == 0

    if repository.is_dir() and verify(repository, required=False):
        return repository.resolve(strict=True)

    staging_root = pathlib.Path(tempfile.mkdtemp(prefix=".media-install-set-", dir=artifacts))
    staged_repository = staging_root / "repository"
    try:
        package_command = [node, "scripts/package-media-install-set.mjs", "--out", str(staged_repository)]
        if repository.is_dir():
            package_command.extend(["--reuse-di-from", str(repository)])
        _run(package_command,
             cwd=MEDIA_ROOT, env=env, timeout=5400, capture=False)
        verify(staged_repository, required=True)

        backup = artifacts / ".media-install-set-previous"
        if backup.is_symlink():
            raise StackError("previous Document Intelligence install set may not be a symbolic link")
        if backup.exists():
            shutil.rmtree(backup)
        if repository.exists():
            os.replace(repository, backup)
        try:
            os.replace(staged_repository, repository)
        except OSError:
            if backup.exists() and not repository.exists():
                os.replace(backup, repository)
            raise
        if backup.exists():
            shutil.rmtree(backup)
        return repository.resolve(strict=True)
    except StackError:
        raise
    except OSError as failure:
        raise StackError("could not stage the verified Document Intelligence client repository") from failure
    finally:
        shutil.rmtree(staging_root, ignore_errors=True)


def _document_intelligence_enabled(state: pathlib.Path) -> bool:
    configured = _env_values(state).get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED")
    if configured is None:
        return DOCUMENT_INTELLIGENCE_MODEL_CACHE.is_dir()
    if configured not in {"true", "false"}:
        raise StackError("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED must be true or false")
    return configured == "true"


def run_gradle(operation: str, shared_root: pathlib.Path, *, offline: bool = True,
               state: pathlib.Path | None = None) -> None:
    module, task = GRADLE_OPERATIONS[operation]
    env = _gradle_environment()
    if shared_root.resolve() != (MEDIA_ROOT.parent / "ghatana-shared").resolve():
        raise StackError("managed builds require the Shared checkout used by the Media composite")
    offline_args = ["--offline"] if offline else []
    with _gradle_lock():
        if operation == "install":
            _execute_gradle(["./gradlew", ":shared-services:auth-gateway:installDist", *offline_args],
                            shared_root, env)
        command = ["./gradlew", "-Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE",
                         "-Pghatana.media.compositeScope=FOCUSED",
                         f"-Pghatana.media.focusedModules={module}"]
        if operation == "install":
            command.append("-Pghatana.media.managedInstall=true")
        if state is not None and operation in {"build", "install"} \
                and _document_intelligence_enabled(state):
            repository = _stage_document_intelligence_client_repository(state, env)
            command.extend([
                "-Pghatana.media.documentIntelligenceClient=true",
                f"-Pghatana.media.documentIntelligenceClientRepository={repository.as_uri()}",
            ])
        command.extend([task, *offline_args])
        _execute_gradle(command, MEDIA_ROOT, env)


def _verify_installed_dispatch(state: pathlib.Path, shared: pathlib.Path) -> dict[str, str]:
    """Check the live process identities before any owner login or installed restart."""
    target = _load_json(state / "target.json")
    private = _env_values(state)
    _expected_source_rights_target(target, private)
    if (private.get("WORKSPACE_OIDC_ISSUER") != ISSUER or not target.get("databaseSystemIdentifier")
            or _database_identity(state, shared) != target["databaseSystemIdentifier"]):
        raise StackError("installed issuer or database identity changed")
    containers = {}
    for service in ("keycloak", "media", "minio", "db"):
        container = _compose(state, shared, ["ps", "--quiet", service], timeout=20).stdout.decode().strip()
        if not re.fullmatch(r"[0-9a-f]{64}", container):
            raise StackError(f"missing or ambiguous installed {service} container")
        template = ('{{index .Config.Labels "com.docker.compose.project"}}|'
                    '{{index .Config.Labels "com.docker.compose.service"}}|{{.Image}}|{{.Config.Image}}|'
                    '{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}')
        fields = _run(["docker", "inspect", "--format", template, container], timeout=20).stdout.decode().strip().split("|")
        if (len(fields) != 6 or fields[:2] != [target["composeProject"], service]
                or not re.fullmatch(r"sha256:[0-9a-f]{64}", fields[2])
                or fields[4] != "running" or fields[5] not in {"healthy", "none"}):
            raise StackError(f"installed {service} ownership or health changed")
        image = private["S3_COMPATIBLE_IMAGE"] if service == "minio" else fields[3]
        if service == "media":
            image = (private.get("MEDIA_DEV_TRANSCODE_IMAGE_ID", "")
                     if private.get("MEDIA_DEV_TRANSCODE_ENABLED") == "true"
                     else target["composeProject"] + "-media-runtime:local")
        if not image or image.startswith("-") or _run(
                ["docker", "image", "inspect", "--format", "{{.Id}}", image],
                timeout=20).stdout.decode().strip() != fields[2]:
            raise StackError(f"installed {service} image changed")
        containers[service] = container
    return containers


def _installed_owner_environment(state: pathlib.Path, env: dict[str, str], journey: str, *, prepare: bool = False) -> None:
    if journey not in {"J05", "J06", "J10", "J11", "J18", "J28", "J23", "J26", "A6"}:
        raise StackError("unknown installed journey")
    _configure_playwright_browser_environment(env, pathlib.Path("/tmp/ghatana-playwright-browsers"),
                                              pathlib.Path.home() / ".cache/ms-playwright")
    needs_di = journey in {"J06", "A6"}
    target = _load_json(state / "target.json")
    shared = (MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
    if (target.get("mediaRoot") != str(MEDIA_ROOT) or target.get("sharedRoot") != str(shared)
            or target.get("tenant") != "media-local" or (needs_di and not _document_intelligence_enabled(state))):
        raise StackError("selected installed Media target or required profile missing")
    username = env.get(f"MEDIA_{journey}_OWNER_USERNAME", "")
    if not username:
        raise StackError(f"explicitly select MEDIA_{journey}_OWNER_USERNAME")
    membership = _owner_workspace_request(state, username)
    if journey == "J05" and "media.operation.vision-analysis.v1" not in membership["scopes"]:
        raise StackError("J05 requires the current owner vision-analysis workspace grant")
    if journey == "J10" and "media.operation.artifact.derive.v1" not in membership["scopes"]:
        raise StackError("J10 requires the current owner artifact-derive workspace grant")
    if journey == "J11" and not prepare and not {
        "media.operation.vision-analysis.v1", "media.operation.artifact.derive.v1"
    }.issubset(membership["scopes"]):
        raise StackError("J11 requires current owner vision-analysis and artifact-derive workspace grants")
    if needs_di and "media.operation.multimodal-analysis.v1" not in membership["scopes"]:
        raise StackError(f"{journey} requires a current owner multimodal workspace grant")
    if (needs_di or journey == "J11") and not prepare:
        for key in (f"MEDIA_{journey}_SOURCE_ID", f"MEDIA_{journey}_SOURCE_VERSION"):
            if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", env.get(key, "")):
                raise StackError(f"{journey} needs {key} for the exact registered source")
    owner_file = state / "owners" / (hashlib.sha256(username.encode()).hexdigest()[:16] + ".json")
    owner = _load_json(owner_file)
    if (owner.get("username") != username or owner.get("issuer") != ISSUER
            or owner.get("tenant") != "media-local" or owner.get("clientId") != "ghatana-media-explorer"
            or not owner.get("subject") or membership["principalId"] != (
                "oidc:" + hashlib.sha256(ISSUER.encode()).hexdigest()[:24] + ":" + owner["subject"])):
        raise StackError("installed target selected owner and membership do not match")
    _check_execution_target(state, shared)
    _preflight_compose_ports(state, shared)
    if needs_di:
        _verify_di_container(state, shared, _di_image_id(target["composeProject"]))
    containers = _verify_installed_dispatch(state, shared)
    # Require positive ownership of both listeners before sending any credentials.
    for service, port in (("keycloak", str(KEYCLOAK_PORT)), ("media", str(MEDIA_PORT))):
        container = containers[service]
        bindings = _run(["docker", "port", container], timeout=20).stdout.decode().splitlines()
        if not any(line.endswith(" -> 127.0.0.1:" + port) for line in bindings):
            raise StackError(f"installed target selected {service} does not own its loopback endpoint")
        if service == "media":
            env[f"MEDIA_{journey}_CONTAINER"] = container
    env.update({"MEDIA_LOCAL_DEV_HOME": str(state), f"MEDIA_{journey}_OWNER_FILE": str(owner_file),
                f"MEDIA_{journey}_PRINCIPAL": membership["principalId"], f"MEDIA_{journey}_WORKSPACE": membership["workspaceId"]})
    if journey in {"J06", "A6"}:
        private = _env_values(state)
        _validate_qwen_cpu_profile(private)
        env[f"MEDIA_{journey}_EXPECTED_QWEN_PROFILE"] = (
            "qwen-cpu-fp32" if private.get("MEDIA_DEV_QWEN_CPU_PROFILE", "nf4") == "fp32" else "qwen-nf4")


def _j06_installed_environment(state: pathlib.Path, env: dict[str, str], *, prepare: bool = False) -> None:
    _installed_owner_environment(state, env, "J06", prepare=prepare)


def _j23_clip_environment(state: pathlib.Path, env: dict[str, str]) -> None:
    if env.get("MEDIA_J23_MANAGED_POLICY") == "1":
        binding = _load_json(state / "j23-clip-binding.json")
        fields = {"PROJECT_ID": "project", "HEAD_REVISION": "head", "TIMELINE_ID": "timeline",
                  "TRACK_ID": "track", "SOURCE_ID": "source", "SOURCE_VERSION": "version",
                  "SOURCE_SHA256": "sha256"}
        values = {"MEDIA_J23_CLIP_" + key: binding.get(value, "") for key, value in fields.items()}
        # The pinned J-18 source is 25 fps and the test selects its first second.
        values.update(MEDIA_J23_CLIP_RATE="25", MEDIA_J23_CLIP_SOURCE_OUT_TICKS="25")
        if any(key in env and env[key] != value for key, value in values.items()):
            raise StackError("explicit J-23 clip inputs differ from the managed source binding")
        env.update(values)
    # The owner selects the dedicated project, immutable source and video track.
    # Validate before checking or contacting the installed services.
    for field in ("PROJECT_ID", "HEAD_REVISION", "TIMELINE_ID", "TRACK_ID", "SOURCE_ID", "SOURCE_VERSION"):
        key = "MEDIA_J23_CLIP_" + field
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", env.get(key, "")):
            raise StackError(f"J-23 clip needs {key} from the project owner")
    for field, pattern in (("SOURCE_SHA256", r"[a-f0-9]{64}"),
                           ("SOURCE_OUT_TICKS", r"[1-9][0-9]{0,8}"), ("RATE", r"[1-9][0-9]{0,8}")):
        key = "MEDIA_J23_CLIP_" + field
        if not re.fullmatch(pattern, env.get(key, "")):
            raise StackError(f"J-23 clip needs valid {key} from the project owner")
    _installed_owner_environment(state, env, "J23")


def _restart_j06_media(state: pathlib.Path) -> None:
    env = os.environ.copy()
    expected = env.pop("MEDIA_J06_CONTAINER", None)
    _j06_installed_environment(state, env)
    if not expected or expected != env["MEDIA_J06_CONTAINER"]:
        raise StackError("J-06 selected Media container changed before restart")
    # Recreate from the current managed Compose definition so new license-evidence
    # mounts and the restarted sidecar's network namespace are applied together.
    shared = (MEDIA_ROOT.parent / "ghatana-shared").resolve(strict=True)
    recreate_media_target(state, shared)


def recreate_media_target(state: pathlib.Path, shared: pathlib.Path) -> None:
    """Recreate only the bound Media service with its current private configuration."""
    _check_execution_target(state, shared)
    _verify_installed_dispatch(state, shared)
    _verify_compose_paths(state, shared)
    _require_runtime_candidate(state)
    env = _env_values(state)
    owner_policy = _require_lifecycle_subscriber_policy_configuration(env)
    target = _load_json(state / "target.json")
    rights = _source_rights_allowlist_configuration(env, target)
    compose = _compose_args(state, shared, owner_policy_snapshot=owner_policy is not None,
                            source_rights_allowlist=rights is not None)
    overrides = _capture_grpc_overrides(state, env) + _capture_source_overrides(state, env)
    transcode = _transcode_override(state, env)
    if transcode is not None:
        overrides += ["-f", str(transcode)]
    index = compose.index("-p")
    compose[index:index] = overrides
    runtime_env = _compose_process_environment()
    runtime_env.update({key: value for key, value in env.items() if key.startswith("MEDIA_DEV_TRANSCODE_")})
    root = _grounded_model_root(state, env)
    if root is not None:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(root), GROUNDED_IMAGE=_di_image_id(target["composeProject"]))
    dino_configuration = _dino_sidecar_configuration(state, env)
    if dino_configuration is not None:
        index = compose.index("-p")
        compose[index:index] = ["-f", str(COMPOSE_FILE.with_name("compose.dino-dev.yml"))]
        runtime_env.update(dino_configuration)
    else:
        _remove_dino_sidecar(target["composeProject"])
    _recreate_media_and_peers(state, compose, runtime_env, root, dino_configuration)


def _recreate_media_and_peers(state: pathlib.Path, compose: list[str], runtime_env: dict[str, str],
                              root: pathlib.Path | None, dino_configuration: dict[str, str] | None) -> None:
    """Rebind every enabled service that shares Media's network namespace after replacement."""
    _run(compose + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate", "media"],
         cwd=MEDIA_ROOT, env=runtime_env, timeout=180)
    if _private_ack_configuration(state) is not None:
        _run(compose + ["up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate",
                        "--wait", "--wait-timeout", "90", "private-ack-receiver"],
             cwd=MEDIA_ROOT, env=runtime_env, timeout=120)
    if root is not None:
        _start_grounded_sidecar(compose, runtime_env)
    if dino_configuration is not None:
        _start_dino_sidecar(compose, runtime_env)
    _wait_media_readiness(f"{MEDIA_ORIGIN}/health/ready", timeout=180)


def _build_packed_client() -> None:
    # The installed SDK and CLI tests pack ignored dist trees. Always rebuild
    # the client and its types under the same lock as the consuming test.
    _run(["pnpm", "--filter", "@audio-video/client", "build"], cwd=MEDIA_ROOT, timeout=300)


def run_test(selector: str, *, offline: bool = True, state: pathlib.Path | None = None) -> None:
    if selector not in TEST_SELECTORS:
        if JOURNEY_SELECTOR_PATTERN.fullmatch(selector):
            run_journey_test(selector, offline=offline, state=state or default_state_dir())
            return
        raise StackError("test selector is not in the local runner allowlist")
    gradle = _selector_gradle_command(selector, offline=offline)
    env = _gradle_environment()
    if selector == "j23-installed":
        if state is None:
            raise StackError("J-23 needs the selected installed target")
        _installed_owner_environment(state, env, "J23")
    if selector == "j23-clip-installed":
        if state is None:
            raise StackError("J-23 clip needs the selected installed target")
        _j23_clip_environment(state, env)
    if selector == "vision-di-installed-bbb":
        if state is None:
            raise StackError("A6 needs the selected installed target")
        _installed_owner_environment(state, env, "A6")
    if selector == "j06-installed":
        if state is None:
            raise StackError("J-06 needs the selected installed target")
        _j06_installed_environment(state, env)
    if selector in LICENSED_SOURCE_TEST_SELECTORS:
        if state is None:
            raise StackError("verified-license selectors require the selected persistent local target state")
        _licensed_source_test_environment(
            state, env, include_product_license_registrar=selector in PRODUCT_LICENSE_TEST_SELECTORS)
    report = _selector_report_path(selector)
    with _gradle_lock():
        if selector == "j23-installed":
            _build_packed_client()
        if selector in VISION_DI_CLIENT_TEST_SELECTORS:
            if state is None:
                raise StackError("Document Intelligence selectors require the selected persistent local target state")
            repository = _stage_document_intelligence_client_repository(state, env)
            gradle.extend([
                "-Pghatana.media.documentIntelligenceClient=true",
                f"-Pghatana.media.documentIntelligenceClientRepository={repository.as_uri()}",
            ])
        previous_report = _report_signature(report)
        started_ns = time.time_ns()
        result = _execute_gradle(
            gradle, MEDIA_ROOT, env, capture=True,
            timeout=TEST_SELECTOR_TIMEOUT_SECONDS.get(selector, 7200))
        if result.returncode != 0:
            # Test processes can include bearer credentials, owner paths and media in either stream.
            raise StackError(f"focused Gradle selector {selector} failed with exit {result.returncode}")
        task_output = (result.stdout + result.stderr).decode(errors="replace")
        reused = re.search(
            rf":services:media:{_selector_module(selector)}:{_selector_gradle_task(selector)} "
            r"(?:UP-TO-DATE|FROM-CACHE)", task_output) is not None
        signature, counts = _capture_junit_result(report, selector)
        _validate_junit_freshness(previous_report, signature, started_ns, reused=reused)
    tests, skipped, failures, errors = counts
    outcome = "reused compatible Gradle result" if reused else "executed"
    print(f"Selector {selector}: {outcome}; JUnit tests={tests}, skipped=0, failures=0, errors=0.")


def _caption_speech_environment(state: pathlib.Path, env: dict[str, str], *, isolated: bool = False) -> None:
    """Bind the verified private Tiny bundle without changing the installed service selection."""
    if not _whisper_tiny_overrides(state, require_selected=not isolated):
        raise StackError("Caption journeys require the selected private verified Whisper Tiny bundle")
    env["MEDIA_WHISPER_TINY_ROOT"] = str(state.resolve() / "whisper-tiny")


def _validate_j16_recorder_configuration(env: dict[str, str]) -> None:
    """Validate separate host render tools and the protected OCI recorder binding."""
    image = env.get("MEDIA_DEV_J16_RECORDER_IMAGE", "")
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", image):
        raise StackError("J-16 requires an immutable MEDIA_DEV_J16_RECORDER_IMAGE")
    tools = ("FFMPEG", "FFPROBE")
    pins = {tool: env.get(f"MEDIA_DEV_J16_RECORDER_{tool}_SHA256", "") for tool in tools}
    if any(not re.fullmatch(r"[a-f0-9]{64}", pin) for pin in pins.values()):
        raise StackError("J-16 requires both pinned recorder digests")
    # These tools serve other host-side operations, including video frame extraction.
    # The OCI fixture proves the separately pinned recorder tools inside the image.
    for tool in tools:
        executable = pathlib.Path(env.get(f"MEDIA_DEV_RENDER_{tool}", ""))
        if not executable.is_file() or not os.access(executable, os.X_OK):
            raise StackError(f"J-16 requires a host {tool} executable for media operations")


@contextlib.contextmanager
def _j16_journey_environment(state: pathlib.Path, env: dict[str, str]):
    """Bind the managed journey to the verified speech and protected recorder inputs."""
    if not _whisper_small_overrides(state, require_selected=False):
        raise StackError("J-16 requires the selected private verified Whisper Small bundle")
    env["MEDIA_DEV_J16_WHISPER_SMALL_ROOT"] = str(state.resolve() / "whisper-small")
    env.setdefault("MEDIA_DEV_J16_LOCAL_OIDC", "true")
    shared = pathlib.Path(env.get("MEDIA_DEV_KOKORO_SHARED_ROOT", str(pathlib.Path.home() / ".local/share/ghatana-media"))).resolve()
    module_path = MEDIA_ROOT / "tools/model-runtimes/kokoro_staging.py"
    spec = importlib.util.spec_from_file_location("media_kokoro_staging", module_path)
    if spec is None or spec.loader is None:
        raise StackError("J-16 Kokoro staging helper is unavailable")
    staging = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(staging)
    _validate_j16_recorder_configuration(env)
    with staging.stage_kokoro(MEDIA_ROOT, shared) as root:
        env.update(MEDIA_LOCAL_MODEL_ROOT=str(root), MEDIA_LOCAL_VISION_MODELS_ROOT=str(shared / "models"),
                   MEDIA_DEV_LICENSE_EVIDENCE_ROOT=str(MEDIA_ROOT.resolve()))
        yield


def run_journey_test(selection: str, *, offline: bool = True, state: pathlib.Path) -> None:
    """Run one manifest-validated journey under the same managed host lock and JUnit admission as fixed selectors."""
    selectors, requires_verified_license_catalog = _journey_test_selectors(selection)
    env = _gradle_environment()
    if selection == "J-23":
        # J-23 includes the source-bound clip journey, whose exact policy follows
        # the project head and can require a managed Media-only recreation.
        env.setdefault("MEDIA_J23_MANAGED_POLICY", "1")
        _j23_clip_environment(state, env)
    elif selection == "J-06":
        _j06_installed_environment(state, env)
    elif selection == "J-03":
        # All eight J03 cases start their own issuer, license registrar and storage.
        # Do not provision live target credentials for an isolated browser or gRPC test.
        if not requires_verified_license_catalog or not (
                MEDIA_ROOT / "config/development/verified-source-license-catalog.json").is_file():
            raise StackError("J-03 requires the verified source license catalog")
        _caption_speech_environment(state, env, isolated=True)
    elif requires_verified_license_catalog and not (
            selection == "J-16" and env.get("MEDIA_DEV_J16_LOCAL_OIDC", "true") == "true"):
        _licensed_source_test_environment(
            state, env, include_product_license_registrar=selection in {"J-07", "J-17", "J-19", "J-25"})
    if selection == "J-16":
        # System tools selected by the generic environment are not the pinned
        # recorder. Stage the latter from its image unless explicitly configured.
        for tool in ("FFMPEG", "FFPROBE"):
            if not (os.environ.get(f"MEDIA_DEV_RENDER_{tool}") or os.environ.get(f"GHATANA_MEDIA_{tool}")):
                env.pop(f"MEDIA_DEV_RENDER_{tool}", None)
        with _j16_journey_environment(state, env):
            _execute_journey_selection(selection, selectors, env, offline=offline)
        return
    if selection == "J-25":
        _caption_speech_environment(state, env)
    if selection == "J-05":
        _dino_tracking_test_environment(env)
    if selection == "J-13":
        # The selected hosted Studio method requires its explicit browser opt-in.
        env["MEDIA_J13_STUDIO_BROWSER"] = "true"
    _execute_journey_selection(selection, selectors, env, offline=offline)


def _journey_union(plans: list[tuple[tuple[str, str | None], ...]]) -> tuple[tuple[str, str | None], ...]:
    """Select each test once. A class selector subsumes its individual methods."""
    methods: dict[str, set[str] | None] = {}
    for plan in plans:
        for test_class, method in plan:
            if method is None:
                methods[test_class] = None
            elif test_class not in methods:
                methods[test_class] = {method}
            elif methods[test_class] is not None:
                methods[test_class].add(method)
    return tuple((name, method) for name, selected in sorted(methods.items())
                 for method in ([None] if selected is None else sorted(selected)))


def run_journey_batch(selections: list[str], *, offline: bool = True, state: pathlib.Path) -> None:
    """Run compatible source-free journeys once, sharing overlapping test selectors."""
    if len(selections) < 2 or len(selections) != len(set(selections)):
        raise StackError("a journey batch needs at least two distinct journey IDs")
    plans = []
    needs_catalog = False
    for selection, (selectors, requirements) in zip(selections, _journey_test_plans(selections)):
        if selection in {"J-06", "J-23", "J-26"} or requirements["needsLocalModel"]:
            raise StackError(f"{selection} requires a separate installed or model run")
        plans.append(selectors)
        needs_catalog |= requirements["requiresVerifiedLicenseCatalog"]
    env = _gradle_environment()
    if needs_catalog:
        _licensed_source_test_environment(state, env,
            include_product_license_registrar=bool(set(selections) & {"J-07", "J-17", "J-19"}))
    if "J-13" in selections:
        env["MEDIA_J13_STUDIO_BROWSER"] = "true"
    _execute_journey_selection(",".join(selections), _journey_union(plans), env, offline=offline,
                               journey_plans=dict(zip(selections, plans)))


def _journey_batch_readback(
        plans: dict[str, tuple[tuple[str, str | None], ...]], reports: dict[str, pathlib.Path],
        previous: dict[str, tuple[int, int, int, int] | None], started_ns: int,
        class_methods: dict[str, set[str] | None], *, reused: bool) -> dict[str, tuple[int, int, int, int] | None]:
    """Attribute fresh JUnit cases to each journey without treating skips as passes."""
    cases_by_class = {}
    for test_class, path in reports.items():
        try:
            signature = _report_signature(path)
            if signature is None:
                continue
            _validate_junit_freshness(previous[test_class], signature, started_ns, reused=reused)
            data = path.read_bytes()
            if signature != _report_signature(path):
                continue
            methods = class_methods[test_class]
            # Validate the complete report first. A missing selected method is
            # attributed below to its own journey, so other journeys retain
            # their independently observed results.
            _validate_journey_junit_result(data, "batch", test_class, None, require_clean=False)
            root = ET.fromstring(data)
            if methods is not None and any(case.attrib.get("name", "").removesuffix("()") not in methods
                                           for case in root.iter("testcase")):
                continue
            cases_by_class[test_class] = [
                (case.attrib.get("name", "").removesuffix("()"),
                 bool(case.findall("skipped")), bool(case.findall("failure")), bool(case.findall("error")))
                for case in root.iter("testcase")]
        except (OSError, StackError, ET.ParseError):
            continue
    outcomes = {}
    for journey, selectors in plans.items():
        if any(test_class not in cases_by_class or
               (method is not None and not any(case[0] == method for case in cases_by_class[test_class]))
               for test_class, method in selectors):
            outcomes[journey] = None
            continue
        selected = {(test_class, method) for test_class, method in selectors}
        cases = [case for test_class in {name for name, _ in selectors}
                 for case in cases_by_class[test_class]
                 if (test_class, None) in selected or (test_class, case[0]) in selected]
        outcomes[journey] = (len(cases), sum(c[1] for c in cases), sum(c[2] for c in cases),
                             sum(c[3] for c in cases)) if cases else None
    return outcomes


def _execute_journey_selection(selection: str, selectors: tuple[tuple[str, str | None], ...],
                               env: dict[str, str], *, offline: bool,
                               journey_plans: dict[str, tuple[tuple[str, str | None], ...]] | None = None) -> None:
    class_methods: dict[str, set[str] | None] = {}
    for test_class, method in selectors:
        if method is None:
            class_methods[test_class] = None
        elif test_class not in class_methods:
            class_methods[test_class] = {method}
        elif class_methods[test_class] is not None:
            class_methods[test_class].add(method)
    gradle = _journey_selector_gradle_command(selectors, offline=offline)
    run_id = secrets.token_hex(16)
    gradle.append(f"-Pghatana.media.journeyRun={run_id}")
    reports = {test_class: _journey_report_path(test_class) for test_class in class_methods}
    with _gradle_lock():
        if {"J-23", "J-24"}.intersection(selection.split(",")):
            _build_packed_client()
        previous_reports = {test_class: _report_signature(report) for test_class, report in reports.items()}
        started_ns = time.time_ns()
        result = _execute_gradle(gradle, MEDIA_ROOT, env, capture=True)
        task_output = (result.stdout + result.stderr).decode(errors="replace")
        # A failed Gradle invocation may still contain useful fresh test results,
        # but only when the integration task actually executed and failed.
        try:
            _require_journey_test_task_execution(task_output, run_id, allow_failed=result.returncode != 0)
        except StackError as exc:
            # Preserve useful diagnostics even when Gradle's task line is missing
            # or duplicated. A fresh failing report is never accepted as a pass.
            failures = _journey_failure_cases(reports, previous_reports, started_ns, class_methods)
            task_lines = [line.strip() for line in task_output.splitlines()
                          if line.strip().startswith("> Task :services:media:integration-tests:test")]
            detail = f"; Gradle exit {result.returncode}; task lines {len(task_lines)}"
            if failures:
                detail += f"; failing tests: {', '.join(failures)}"
            raise StackError(f"{exc}{detail}") from exc
        # Runtime authorities and providers are external Gradle inputs. The
        # integration task is deliberately non-cacheable and must execute.
        reused = False
        if journey_plans is not None:
            outcomes = _journey_batch_readback(journey_plans, reports, previous_reports, started_ns,
                                              class_methods, reused=reused)
            for journey, counts in outcomes.items():
                if counts is None:
                    print(f"Journey {journey}: no complete fresh JUnit result.")
                else:
                    tests, skipped, failures, errors = counts
                    print(f"Journey {journey}: JUnit tests={tests}, skipped={skipped}, "
                          f"failures={failures}, errors={errors}.")
            if result.returncode or any(counts is None or any(counts[1:]) for counts in outcomes.values()):
                raise StackError(f"journey batch did not pass completely (Gradle exit {result.returncode})")
            return
        if result.returncode != 0:
            failures = _journey_failure_cases(reports, previous_reports, started_ns, class_methods)
            detail = f". Failing tests: {', '.join(failures)}" if failures else ". No fresh selected test failures reported"
            raise StackError(f"focused Gradle journey {selection} failed with exit {result.returncode}{detail}")
        total_tests = 0
        for test_class, methods in class_methods.items():
            class_selectors = None if methods is None else tuple(sorted(methods))
            signature, counts = _capture_journey_junit_result(
                reports[test_class], selection, test_class, class_selectors)
            _validate_junit_freshness(
                previous_reports[test_class], signature, started_ns, reused=reused)
            total_tests += counts[0]
    print(f"Journey {selection}: executed; selectors={len(selectors)}, JUnit tests={total_tests}, "
          "skipped=0, failures=0, errors=0.")


def down_target(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    _docker_context_endpoint()
    target = _load_json(state / "target.json")
    _check_port_binding(target, _env_values(state))
    _remove_dino_sidecar(target["composeProject"])
    _compose(state, shared_root, ["down"], timeout=300)
    print("Local target containers and network stopped. Persistent volumes were preserved.")


def status_target(state: pathlib.Path, shared_root: pathlib.Path) -> None:
    _docker_context_endpoint()
    try:
        _preflight_compose_ports(state, shared_root)
    except StackError as exc:
        raise StackError(
            f"cannot verify the running target from selected state directory {state}; "
            "set DOCKER_CONTEXT and MEDIA_LOCAL_DEV_HOME together to the same target "
            f"and confirm its port ownership ({exc})"
        ) from exc
    _compose(state, shared_root, ["ps"], timeout=30, capture=False)
    if _env_values(state).get("MEDIA_DOCUMENT_INTELLIGENCE_ENABLED") == "true":
        _verify_di_container(state, shared_root, _di_image_id(_load_json(state / "target.json")["composeProject"]))


def _paging_environment(state: pathlib.Path) -> dict[str, str]:
    directory = state / "paging"
    data = directory / "data"
    for folder in (directory, data):
        if folder == data:
            folder.mkdir(mode=0o700, exist_ok=True)
        if (folder.is_symlink() or not folder.is_dir() or folder.stat().st_uid != os.getuid()
                or folder.stat().st_mode & 0o077 or os.getuid() == 0):
            raise StackError("operator paging requires a private non-root directory")

    def field(name):
        path = directory / name
        raw = _read_private(path, max_bytes=4096)
        if path.stat().st_uid != os.getuid() or not raw.isascii():
            raise StackError("invalid operator paging input")
        return raw.decode("ascii").removesuffix("\n")

    url = field("url")
    try:
        parsed = urllib.parse.urlsplit(url)
        valid = (url.startswith("https://") and parsed.hostname and parsed.port != 0
                 and not re.search(r"[\x00-\x20\x7f@?#\\]", url))
    except ValueError:
        valid = False
    if not valid or not re.fullmatch(r"[A-Za-z0-9._~+/-]+=*", field("token")):
        raise StackError("invalid operator paging endpoint or credential")
    return {"MEDIA_PAGING_DIR": str(directory.resolve()),
            "MEDIA_PAGING_USER": f"{os.getuid()}:{os.getgid()}"}


def _operator_paging(project: str) -> bool:
    return bool(_run(["docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + project + "-monitor",
                      "--filter", "label=media.operator-paging=enabled"]).stdout.strip())


def monitor_target(state: pathlib.Path, shared: pathlib.Path, action: str) -> None:
    target = _load_json(state / "target.json")
    project = target["composeProject"]
    env = _compose_process_environment()
    env["MEDIA_TARGET_PROJECT"] = project
    command = ["docker", "compose", "-p", project + "-monitor",
               "-f", str(COMPOSE_FILE.with_name("compose.monitoring.yml"))]
    if action == "down":
        _run(command + ["down"], env=env, capture=False)
        return
    if action in ("up", "up-paging"):
        if _database_identity(state, shared) != target.get("databaseSystemIdentifier"):
            raise StackError("monitoring target database changed")
        media = _compose(state, shared, ["ps", "--quiet", "media"]).stdout.decode().strip()
        if not re.fullmatch(r"[0-9a-f]{64}", media):
            raise StackError("monitoring needs one installed Media launcher")
        if action == "up-paging":
            env.update(_paging_environment(state))
            command.extend(["-f", str(COMPOSE_FILE.with_name("compose.monitoring-paging.yml"))])
            # Rebind atomically replaced credential files on rotation.
            _run(command + ["up", "-d", "--no-build", "--force-recreate", "alertmanager"],
                 env=env, capture=False)
        elif _operator_paging(project):
            raise StackError("stop operator paging with monitor down before selecting local alerts")
        _run(command + ["up", "-d", "--no-build"], env=env, capture=False)
    for service, port in (("prometheus", "9090"), ("alertmanager", "9093")):
        if service == "alertmanager" and _operator_paging(project):
            deadline = time.monotonic() + 60
            while _run(command + ["exec", "-T", service, "amtool", "--alertmanager.url=http://localhost:9093",
                                  "alert", "query"], env=env, check=False, timeout=10).returncode:
                if time.monotonic() >= deadline:
                    raise StackError("internal Alertmanager API unavailable")
                time.sleep(1)
            print("alertmanager operator paging configured, API internal only")
            continue
        address = _run(command + ["port", service, port], env=env).stdout.decode().strip()
        if not re.fullmatch(r"127[.]0[.]0[.]1:[0-9]+", address):
            raise StackError("monitoring API must bind loopback only")
        _wait_http("http://" + address + "/-/ready", timeout=60)
        print(service + " http://" + address)


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Private local Media development stack")
    p.add_argument("--state-dir", type=pathlib.Path, default=default_state_dir())
    default_shared = pathlib.Path(os.environ.get("MEDIA_SHARED_ROOT", MEDIA_ROOT.parent / "ghatana-shared"))
    p.add_argument("--shared-root", type=pathlib.Path, default=default_shared)
    sub = p.add_subparsers(dest="command", required=True)
    monitor = sub.add_parser("monitor", help="manage the local launcher scrape and alert receiver")
    monitor.add_argument("action", choices=("up", "up-paging", "status", "down"))
    managed = sub.add_parser("gradle", help="Run a managed build in the composite workspace (offline by default)")
    managed.add_argument("operation", choices=GRADLE_OPERATIONS)
    managed.add_argument("--online", action="store_true",
                         help="allow Gradle to resolve declared dependencies from configured repositories")
    sub.add_parser("stage-runtime", help="validate and select the installed launcher and exact license catalog")
    select = sub.add_parser("select-runtime", help="select a previously staged, verified runtime without restarting")
    select.add_argument("digest", help="runtime candidate SHA-256")
    init = sub.add_parser("init", help="create one new, private local target")
    init.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    init.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    init.add_argument("--new-local-target", action="store_true", required=True)
    up = sub.add_parser("up", help="start only the named local target")
    up.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    up.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    up.add_argument("--reuse-images", nargs=2, metavar=("MEDIA_IMAGE_ID", "AUTH_IMAGE_ID"),
                    help="pin existing local images for a new isolated target with a nonzero port offset")
    owner = sub.add_parser("owner", help="create a least-privilege local owner and workspace membership")
    owner.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    owner.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    owner.add_argument("--username", required=True)
    owner.add_argument("--tenant", required=True)
    owner.add_argument("--update-shared-scopes", action="store_true",
                       help="append the current exact owner scopes using a target-bound CAS grant")
    owner.add_argument("--update-vision-scope", action="store_true",
                       help="append only vision-analysis to the existing isolated owner membership")
    owner.add_argument("--vision-scope", action="store_true",
                       help="include vision-analysis in a new owner's initial membership grant")
    subscriber = sub.add_parser("lifecycle-subscriber",
                                help="grant the private subscriber exact lifecycle scopes in an existing owner workspace")
    subscriber.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    subscriber.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    subscriber.add_argument("--owner-username", required=True)
    test = sub.add_parser("test", help="run one allowlisted integration or manifest-backed journey selector")
    test.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    test.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    test.add_argument("selector", help="fixed selector name or exact journey ID J-01 through J-30")
    test.add_argument("--online", action="store_true",
                      help="allow Gradle to resolve declared dependencies from configured repositories")
    batch = sub.add_parser("test-batch", help="run compatible source-free journey selectors once")
    batch.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    batch.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    batch.add_argument("selectors", nargs="+", help="distinct J-01 through J-30 IDs")
    batch.add_argument("--online", action="store_true")
    j26 = sub.add_parser("verify-j26-owner", help="erase one generated file in disposable stores via installed PKCE")
    j26.add_argument("--owner-username", required=True)
    j26.add_argument("--provider-sha256", help="use only this digest of the locally built PostgreSQL provider")
    j26.add_argument("--tts-provider-sha256", help="overlay this exact built TTS provider in the disposable speech host")
    j26.add_argument("--speech-spool", action="store_true",
                     help="also verify stock Kokoro spool erasure using a temporary target-bound scope")
    j26.add_argument("--speech-stream", action="store_true",
                     help="verify isolated stock speech streaming, restart and bounded replay")
    j26.add_argument("--voice-ui", action="store_true",
                     help="verify hosted stock voice playback and durable isolated readback")
    worker = sub.add_parser("frame-worker", help="serve isolated exact-frame extraction for the local DEV launcher")
    worker.add_argument("--image", required=True)
    sub.add_parser("prepare-a6-source", help="prepare the licensed nonhuman OCR source without issuing policy")
    sub.add_parser("prepare-j06-source", help="upload and verify the licensed source without issuing consent")
    sub.add_parser("requalify-j06-source", help="requalify the existing exact licensed source with bounded retention")
    j06 = sub.add_parser("verify-j06-installed", help="verify grounded answers with a temporary isolated PKCE client")
    j06.add_argument("--owner-username", required=True)
    j06.add_argument("--source-id", required=True)
    j06.add_argument("--source-version", required=True)
    j06.add_argument("--excerpts", action="store_true", help="verify the separate source-excerpts scenario")
    sub.add_parser("prepare-j28-source", help="register the generated spherical source with the scoped registrar")
    sub.add_parser("verify-j28-source", help="verify the exact spherical source and current rights")
    j28 = sub.add_parser("verify-j28-installed", help="verify the installed spatial export and viewport")
    j28.add_argument("--readback", action="store_true", help="read the previously verified result")
    sub.add_parser("prepare-j11-source", help="upload the generated video-only source without issuing rights")
    sub.add_parser("verify-j11-source", help="read back the exact J-11 source and its current rights")
    j10 = sub.add_parser("verify-j10-installed", help="verify the installed licensed reference-scene journey")
    j10.add_argument("--owner-username", required=True)
    j10_mode = j10.add_mutually_exclusive_group()
    j10_mode.add_argument("--readback", action="store_true", help="read the previously verified run without generating")
    j10_mode.add_argument("--prepare-project-binding", action="store_true", help="read the J10 timeline edit binding")
    j10_mode.add_argument("--prepare-project-graphs", action="store_true", help="read the J10 graph binding after timeline placement")
    j10_mode.add_argument("--bind-project", action="store_true", help="bind and read back the exact J10 project graphs")
    warm = sub.add_parser("warm-qwen", help="load Qwen in the running DEV CPU sidecar without inference")
    warm.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    warm.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    warm = sub.add_parser("warm-florence", help="load Florence in the running DEV CPU sidecar without inference")
    warm.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    warm.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    sub.add_parser("restart-j06-media", help="recreate the pinned J-06 launcher with current managed mounts")
    down = sub.add_parser("down", help="stop local containers without removing persistent volumes")
    down.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    down.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    status = sub.add_parser("status", help="show this target's container status")
    status.add_argument("--state-dir", type=pathlib.Path, default=argparse.SUPPRESS)
    status.add_argument("--shared-root", type=pathlib.Path, default=argparse.SUPPRESS)
    return p


def main(argv: list[str] | None = None) -> int:
    args = parser().parse_args(argv)
    state = args.state_dir.expanduser().absolute()
    shared_root = args.shared_root.expanduser().absolute()
    try:
        if args.command in {"warm-qwen", "warm-florence"}:
            _check_execution_target(state, shared_root)
            _warm_vision(state, shared_root, args.command.removeprefix("warm-"))
            return 0
        if args.command in {"frame-worker", "monitor", "up", "owner", "lifecycle-subscriber", "down", "restart-j06-media", "status", "test-batch"}:
            _check_execution_target(state, shared_root, pin=args.command != "status")
        elif args.command == "test" and (args.selector in LICENSED_SOURCE_TEST_SELECTORS
                or args.selector in {"j23-installed", "j23-clip-installed", "j06-installed", "vision-di-installed-bbb", "J-23", "J-06", "J-07", "J-17", "J-19"}):
            _check_execution_target(state, shared_root, pin=True)
        if args.command == "init":
            init_target(state, shared_root, new_local_target=args.new_local_target)
        elif args.command == "frame-worker":
            _frame_worker(state, args.image)
        elif args.command == "monitor":
            monitor_target(state, shared_root, args.action)
        elif args.command == "test":
            run_test(args.selector, offline=not args.online, state=state)
        elif args.command == "test-batch":
            run_journey_batch(args.selectors, offline=not args.online, state=state)
        elif args.command == "gradle":
            run_gradle(args.operation, shared_root, offline=not args.online, state=state)
            if args.operation == "install" and (state / "target.json").is_file():
                _check_execution_target(state, shared_root)
                identity = stage_runtime_candidate(state)
                print(f"Selected verified runtime candidate {identity}; recreate Media to activate it.")
        elif args.command in {"stage-runtime", "select-runtime"}:
            _check_execution_target(state, shared_root)
            if args.command == "stage-runtime":
                identity = stage_runtime_candidate(state)
            else:
                _select_runtime_candidate(state, args.digest)
                identity = args.digest
            print(f"Selected verified runtime candidate {identity}; recreate Media to activate it.")
        elif args.command == "up":
            up_target(state, shared_root, reuse_images=args.reuse_images)
        elif args.command == "owner":
            owner_target(state, shared_root, args.username, args.tenant,
                         update_shared_scopes=args.update_shared_scopes, update_vision_scope=args.update_vision_scope,
                         initial_vision_scope=args.vision_scope)
        elif args.command == "lifecycle-subscriber":
            lifecycle_subscriber_target(state, shared_root, args.owner_username)
        elif args.command == "verify-j26-owner":
            _check_execution_target(state, shared_root)
            import verify_j26
            try:
                if sum((args.speech_spool, args.speech_stream, args.voice_ui)) > 1:
                    raise StackError("choose only one speech verification mode")
                if args.tts_provider_sha256 and not any((args.speech_spool, args.speech_stream, args.voice_ui)):
                    raise StackError("TTS provider overlay requires a speech verification mode")
                if args.voice_ui:
                    verify_j26.run(state.resolve(strict=True), args.owner_username, args.provider_sha256, voice_ui=True,
                                   tts_provider_sha256=args.tts_provider_sha256)
                elif args.speech_stream:
                    verify_j26.run(state.resolve(strict=True), args.owner_username, args.provider_sha256, speech_stream=True,
                                   tts_provider_sha256=args.tts_provider_sha256)
                elif args.speech_spool:
                    verify_j26.run(state.resolve(strict=True), args.owner_username, args.provider_sha256, speech_spool=True,
                                   tts_provider_sha256=args.tts_provider_sha256)
                else:
                    verify_j26.run(state.resolve(strict=True), args.owner_username, args.provider_sha256)
            except verify_j26.stack.StackError as error:
                raise StackError(str(error)) from error
        elif args.command in {"prepare-j28-source", "verify-j28-source", "verify-j28-installed"}:
            env = os.environ.copy()
            _installed_owner_environment(state, env, "J28", prepare=True)
            binding_path = state / "j28-source-binding-v3.json"
            owner_binding = {"principal": env["MEDIA_J28_PRINCIPAL"], "workspace": env["MEDIA_J28_WORKSPACE"],
                             "target": _load_json(state / "target.json")["targetBindingRef"]}
            command = ["node", "apps/media-experience-explorer/test/prepare-j28-source.mjs"]
            if args.command == "prepare-j28-source":
                uploaded = json.loads(_run(command + ["--upload"], cwd=MEDIA_ROOT, env=env, timeout=300).stdout)
            else:
                uploaded = json.loads(_read_private(binding_path, max_bytes=4096))
                if any(uploaded.get(key) != value for key, value in owner_binding.items()):
                    raise StackError("J-28 source binding does not match the selected owner and target")
            for field, name in (("artifactId", "SOURCE_ID"), ("artifactVersionId", "SOURCE_VERSION")):
                if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", uploaded.get(field, "")):
                    raise StackError("J-28 source returned an invalid identity")
                env["MEDIA_J28_" + name] = uploaded[field]
            # Completing the upload invokes the product's scoped license ingester.
            # Read its exact binding instead of submitting it as a different registrar.
            _run(command + ["--verify"], cwd=MEDIA_ROOT, env=env, timeout=300)
            if args.command == "prepare-j28-source":
                bound = {**uploaded, **owner_binding}
                if binding_path.exists():
                    if json.loads(_read_private(binding_path, max_bytes=4096)) != bound:
                        raise StackError("J-28 source binding changed")
                else:
                    _write_private(binding_path, json.dumps(bound) + "\n", 0o400, exclusive=True)
            if args.command == "verify-j28-installed":
                env["MEDIA_J28_BINDING_FILE"] = str(binding_path)
                result_path = state / "j28-installed-binding-v3.json"
                saved = json.loads(_read_private(result_path, max_bytes=16384)) if result_path.exists() else None
                if saved is not None and any(saved.get(k) != v for k, v in owner_binding.items()):
                    raise StackError("J-28 result does not match the selected owner and target")
                if args.readback and saved is None:
                    raise StackError("J-28 has no previously verified result")
                env["MEDIA_J28_RESULT_FILE"] = str(result_path)
                command = ["node", "apps/media-experience-explorer/test/dev-installed-spatial.mjs"]
                if args.readback:
                    command.append("--readback")
                result = _run(command, cwd=MEDIA_ROOT, env=env, timeout=900)
                binding = json.loads(result.stdout)
                if (not all(isinstance(binding.get(key), str) for key in ("exportId", "version", "sha256"))
                        or not all(isinstance(binding.get(key), dict) for key in ("report", "consumer", "demo"))
                        or binding["report"].get("sourceArtifactId") != uploaded["artifactId"]
                        or binding["report"].get("sourceVersionId") != uploaded["artifactVersionId"]
                        or binding["report"].get("artifactId") != binding["exportId"]
                        or binding["report"].get("artifactVersionId") != binding["version"]
                        or binding["report"].get("sha256") != binding["sha256"]):
                    raise StackError("J-28 returned an invalid export")
                if args.readback:
                    if binding != saved:
                        raise StackError("J-28 readback differs from the verified result")
                else:
                    bound = {**binding, **owner_binding}
                    if saved is not None and saved != bound:
                        raise StackError("J-28 verified result changed")
                    if saved is None:
                        _write_private(result_path, json.dumps(bound, sort_keys=True) + "\n", 0o400, exclusive=True)
                print("J-28 exact spatial export, independent decode, orientation and consumer readback verified."
                      if not args.readback else "J-28 exact export, demo and local consumer package read back.")
            else:
                print("J-28 exact spherical source and current rights verified.")
        elif args.command in {"prepare-j11-source", "verify-j11-source"}:
            env = os.environ.copy()
            _installed_owner_environment(state, env, "J11", prepare=args.command == "prepare-j11-source")
            _run(["node", "apps/media-experience-explorer/test/prepare-j11-source.mjs",
                  "--upload" if args.command == "prepare-j11-source" else "--verify"],
                 cwd=MEDIA_ROOT, env=env, timeout=300, capture=False)
        elif args.command == "verify-j10-installed":
            import verify_j10
            stage = ("prepare-project-binding" if args.prepare_project_binding else
                     "prepare-project-graphs" if args.prepare_project_graphs else
                     "bind-project" if args.bind_project else None)
            verify_j10.run(state.resolve(strict=True), args.owner_username, args.readback, project_stage=stage)
        elif args.command == "verify-j06-installed":
            env = os.environ.copy()
            env.update(MEDIA_J06_OWNER_USERNAME=args.owner_username, MEDIA_J06_SOURCE_ID=args.source_id,
                       MEDIA_J06_SOURCE_VERSION=args.source_version)
            _configure_render_tool_environment(env)
            _j06_installed_environment(state, env)
            with _grounded_frame_worker(state), _grounded_verification_client(state) as client:
                env["MEDIA_J06_GROUNDED_CLIENT"] = client
                _run(["node", "apps/media-experience-explorer/test/dev-installed-grounded-answer.mjs",
                      *(["--excerpts"] if args.excerpts else [])],
                     cwd=MEDIA_ROOT, env=env, timeout=1800, capture=False)
        elif args.command in {"prepare-j06-source", "requalify-j06-source", "prepare-a6-source"}:
            env = os.environ.copy()
            _configure_render_tool_environment(env)
            a6 = args.command == "prepare-a6-source"
            _installed_owner_environment(state, env, "A6" if a6 else "J06", prepare=True)
            _run(["node", "apps/media-experience-explorer/test/dev-installed-grounded-answer.mjs",
                  "--prepare-a6-source" if a6 else "--requalify-source"
                  if args.command == "requalify-j06-source" else "--prepare-source"],
                 cwd=MEDIA_ROOT, env=env, timeout=300, capture=False)
        elif args.command == "restart-j06-media":
            _restart_j06_media(state)
        elif args.command == "down":
            down_target(state, shared_root)
        elif args.command == "status":
            status_target(state, shared_root)
        return 0
    except StackError as error:
        print(f"local-dev: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
