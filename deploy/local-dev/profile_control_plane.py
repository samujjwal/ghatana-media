#!/usr/bin/env python3
"""Execute PXD-296 against the isolated, pinned DEV transcode target.

The DEV provider holds exact-source attempts before any FFmpeg effect. Every
offered admission replaces one held job after confirmed cancellation. Unknown
submissions are never replayed. The ordinary Media configuration is restored
only after every dispatched request has a known, terminal outcome.
"""
import argparse
import concurrent.futures as futures
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import re
import shutil
import stat
import threading
import time
import uuid
import zipfile

import stack
import transcode_target as transcode
import transcode_cli_faults as faults

PROFILES = {1: (2, 4096, 128, 4096), 16: (4, 8192, 128, 4096), 64: (10, 16384, 256, 4096)}
# PXD-296 permits 1,000 initiated operations or five minutes at fixed rate.
RATE, WARMUP, MEASURED, REPETITIONS = 50, 30, 1000, 3
MAX_SUBMISSIONS = sum(PROFILES) + len(PROFILES) * REPETITIONS * (WARMUP + MEASURED)
MAX_JOURNAL_BYTES = 512 * 1024 * 1024
JOURNAL_SLOT = 8192
UNUSED_SLOT = b" " * (JOURNAL_SLOT - 1) + b"\n"
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")


def require_isolated_target(target):
    """Require the separately initialized, image-pinned target before any mutation."""
    if not isinstance(target, dict):
        raise stack.StackError("capacity requires a separately bound target with pinned images")
    project = target.get("composeProject", "")
    images = target.get("reusedImages")
    target_id = target.get("id")
    if (not stack.PORT_OFFSET or target.get("localPortOffset") != stack.PORT_OFFSET
            or not isinstance(project, str) or not re.fullmatch(r"media-local-[0-9a-f]{16}", project)
            or not isinstance(target_id, str) or project != stack.PROJECT_PREFIX + target_id
            or not isinstance(images, list) or len(images) != 2
            or any(not isinstance(image, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", image)
                   for image in images)):
        raise stack.StackError("capacity requires a separately bound target with pinned images")


def require_host_capacity(images=None):
    """Check the Docker host's resource floor and any exact local image identities."""
    result = stack._run(["docker", "info", "--format", "{{.NCPU}} {{.MemTotal}}"], timeout=20)
    match = re.fullmatch(r"([1-9][0-9]*) ([1-9][0-9]*)", result.stdout.decode().strip())
    if not match:
        raise stack.StackError("Docker host capacity could not be verified")
    cpu, memory = map(int, match.groups())
    required_cpu = max(profile[0] for profile in PROFILES.values())
    required_memory = max(profile[1] for profile in PROFILES.values()) * 1024 * 1024
    if cpu < required_cpu or memory < required_memory:
        raise stack.StackError(f"Docker host has {cpu} CPUs and {memory} bytes; fixed PXD-296 "
                               f"requires at least {required_cpu} CPUs and {required_memory} bytes")
    if images is not None:
        if (not isinstance(images, list) or len(images) != 2 or
                any(not isinstance(image, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", image)
                    for image in images)):
            raise stack.StackError("exact local Media and Auth Gateway image IDs required")
        for image in images:
            inspected = stack._run(["docker", "image", "inspect", "--format", "{{.Id}}", image],
                                   timeout=20, check=False)
            if inspected.returncode != 0 or inspected.stdout.decode().strip() != image:
                raise stack.StackError("required exact local image is unavailable")
    return {"dockerCpuCores": cpu, "dockerMemoryBytes": memory, "requiredCpuCores": required_cpu,
            "requiredMemoryBytes": required_memory, "images": images, "qualified": False}
# Only classify fixed messages emitted by the canonical transcode owner. Never
# retain arbitrary response text, which may contain sensitive diagnostics.
RECEIPT_UNKNOWN_REASONS = {
    "current Shared workload authority could not be verified before dispatch": "SHARED_WORKLOAD_AUTHORITY",
    "canonical transcode admission could not be durably verified": "DURABLE_ADMISSION_VERIFICATION",
    "the original durable transcode snapshot could not be verified": "ORIGINAL_SNAPSHOT_VERIFICATION",
    "the original durable transcode reservation could not be verified": "ORIGINAL_RESERVATION_VERIFICATION",
}


CANONICAL_REJECTION_CODES = frozenset({
    "NOT_ADMITTED", "WORKLOAD_USER_BEARER_REQUIRED", "WORKSPACE_CONTEXT_REQUIRED", "DURABLE_STORE_UNAVAILABLE",
    "PROFILE_NOT_ADMITTED", "SOURCE_RIGHTS_UNAVAILABLE", "SOURCE_NOT_FOUND_OR_STALE", "PROVIDER_UNAVAILABLE",
    "RESOURCE_BUDGET_NOT_ADMITTED", "SOURCE_NOT_ADMITTED", "SOURCE_RIGHTS_NOT_ADMITTED", "CONSENT_NOT_ADMITTED",
    "IDEMPOTENCY_CONFLICT", "WORKLOAD_DELEGATION_DENIED", "WORKLOAD_DELEGATION_CONFLICT",
})


class Rejected(RuntimeError):
    """A definitive canonical rejection with no admission receipt."""


def percentile(values, q):
    ordered = sorted(values)
    return ordered[max(0, int(len(ordered) * q + 0.999999) - 1)] if ordered else None


def summary(values):
    return {"p50Ms": percentile(values, .5), "p95Ms": percentile(values, .95), "p99Ms": percentile(values, .99)}


class LocalHttpClient:
    """Reuse a connection per worker against the fixed DEV origin. Never replay requests."""
    def __init__(self, connection_factory=None):
        self.factory = connection_factory or (lambda: http.client.HTTPConnection("127.0.0.1", stack.MEDIA_PORT, timeout=60))
        self.local = threading.local()
        self.lock = threading.Lock()
        self.connections = set()

    def discard(self, connection):
        connection.close()
        with self.lock:
            self.connections.discard(connection)
        self.local.connection = None

    def __call__(self, token, path, method="GET", body=None, expected=200, headers=None):
        self.local.server_timing = None
        if not path.startswith("/") or path.startswith("//") or "\r" in path or "\n" in path:
            raise stack.StackError("invalid local destination path")
        hdr = {"Authorization": "Bearer " + token, "X-Tenant-Id": "media-local", **(headers or {})}
        if body is not None and not isinstance(body, bytes):
            body = transcode.canonical(body)
            hdr["Content-Type"] = "application/json"
        elif isinstance(body, bytes):
            hdr["Content-Type"] = "application/octet-stream"
        connection = getattr(self.local, "connection", None)
        if connection is None:
            connection = self.factory()
            self.local.connection = connection
            with self.lock:
                self.connections.add(connection)
        try:
            connection.request(method, path, body=body, headers=hdr)
            response = connection.getresponse()
            header = response.getheader("Server-Timing") if hasattr(response, "getheader") else None
            match = re.fullmatch(r"media-handler;dur=([0-9]{1,6}\.[0-9]{3}), workspace-authority;dur=([0-9]{1,6}\.[0-9]{3})(?:, gateway-dispatch;dur=([0-9]{1,6}\.[0-9]{3}))?", header or "")
            if match:
                handler_ms, authority_ms = map(float, match.groups()[:2])
                if 0 <= authority_ms <= handler_ms <= 600000:
                    self.local.server_timing = {"handlerMs": handler_ms, "workspaceAuthorityMs": authority_ms}
                    if match[3] is not None and float(match[3]) <= 600000:
                        self.local.server_timing["gatewayDispatchMs"] = float(match[3])
            data = response.read(1048577)
            if response.will_close or len(data) > 1048576:
                self.discard(connection)
            if response.status not in ((expected,) if isinstance(expected, int) else expected):
                raise stack.StackError(f"destination {method} {path.split('?')[0]} returned HTTP {response.status}")
            if len(data) > 1048576:
                raise stack.StackError("destination response exceeds the bound")
        except (OSError, http.client.HTTPException) as error:
            self.discard(connection)
            raise stack.StackError("destination request failed; outcome may be unknown") from error
        return json.loads(data) if data else None

    def server_timing(self):
        return getattr(self.local, "server_timing", None)

    def close(self):
        with self.lock:
            connections = list(self.connections)
            self.connections.clear()
        for connection in connections:
            connection.close()
        self.local.connection = None


class Journal:
    def __init__(self, path):
        self.fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        self.lock = threading.Lock()
        self.used = self.reserved = 0
        self.failed = False
        try:
            # Durably publish the private file before the first dispatch.
            os.fsync(self.fd)
            directory = os.open(Path(path).parent, os.O_DIRECTORY | os.O_RDONLY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
            self._reserve()
        except BaseException:
            os.close(self.fd)
            raise

    def _reserve(self):
        # Initialize a bounded extent once. Each event then occupies its own
        # aligned slot, with no change to file length on the dispatch path.
        slots = min(128, (MAX_JOURNAL_BYTES - self.reserved) // JOURNAL_SLOT)
        if not slots:
            raise RuntimeError("capacity journal limit reached")
        block = UNUSED_SLOT * slots
        if os.pwrite(self.fd, block, self.reserved) != len(block):
            raise RuntimeError("capacity journal reservation was incomplete")
        os.fsync(self.fd)
        self.reserved += len(block)

    def write(self, event):
        data = transcode.canonical(event) + b"\n"
        with self.lock:
            if self.failed:
                raise RuntimeError("capacity journal requires inspection")
            self.failed = True
            if len(data) > JOURNAL_SLOT or os.fstat(self.fd).st_size != self.reserved:
                raise RuntimeError("capacity journal event or file size is invalid")
            if self.used == self.reserved:
                self._reserve()
            if os.pwrite(self.fd, data.rjust(JOURNAL_SLOT), self.used) != JOURNAL_SLOT:
                raise RuntimeError("capacity journal write was incomplete")
            # Persist every event before releasing its caller. The extent and
            # directory entry were already synced. No event is ever overwritten.
            os.fdatasync(self.fd)
            self.used += JOURNAL_SLOT
            self.failed = False

    def close(self):
        with self.lock:
            try:
                if not self.failed:
                    os.ftruncate(self.fd, self.used)
                    os.fsync(self.fd)
            finally:
                os.close(self.fd)


class Backend:
    def __init__(self, facts, token, gate, journal, call=transcode.media_call):
        self.facts, self.token, self.gate, self.journal, self.call = facts, token, gate, journal, call
        self.run = uuid.uuid4().hex
        self.lock = threading.Lock()
        self.owned = {}
        self.held_versions = {}
        self.unknown = set()
        self.cancel_pending = set()
        self.halted = threading.Event()
        self.sequence = 0
        self.failure = None
        # Keep independent reads off the mutation lock, which protects journal
        # fsync and ownership changes. Counters never authorize a dispatch.
        self.request_lock = threading.Lock()
        self.requests = dict.fromkeys(("status", "admission", "holdReadback", "cleanupReadback", "cleanupCancel"), 0)
        self.local = threading.local()

    def admission_timing(self):
        return getattr(self.local, "admission_timing", None)

    def cleanup_timing(self):
        return getattr(self.local, "cleanup_timing", None)

    def request_counts(self):
        with self.request_lock:
            return dict(self.requests)

    def record_request(self, purpose):
        with self.request_lock:
            self.requests[purpose] += 1

    def get_job(self, job, on_dispatch=None, purpose="holdReadback"):
        token = self.token()
        if on_dispatch is not None:
            on_dispatch()
        self.record_request(purpose)
        result = self.call(token, "/api/v1/jobs/" + job["jobId"])
        self.require_job_identity(job, result)
        return result

    def require_job_identity(self, job, result):
        if any(result.get(k) != job[k] for k in ("jobId", "requestId", "requestFingerprint")) or (
                result.get("tenantId") != self.facts["tenantId"] or result.get("principalId") != self.facts["principalId"]
                or result.get("artifactId") != self.facts["artifactId"] or result.get("jobType") != "TRANSCODE"):
            raise RuntimeError("job readback differs from the acknowledged submission")

    def submit(self, arrival=None, on_dispatch=None):
        self.local.admission_timing = {}
        with self.lock:
            if self.halted.is_set() or self.sequence >= MAX_SUBMISSIONS:
                raise RuntimeError("capacity run stopped")
            self.sequence += 1
            request_id = "pxd296-" + self.run + "-" + str(self.sequence)
            request = transcode.transcode_request(self.facts, request_id)
            digest = transcode.digest(transcode.canonical(request))
            self.journal.write({"state": "SUBMITTING", "requestId": request_id, "requestDigest": digest})
            self.unknown.add(request_id)
        stage = "TOKEN"
        dispatched = False
        try:
            token = self.token()
            if self.halted.is_set():
                stage = "PRE_DISPATCH"
                raise RuntimeError("capacity run stopped before dispatch")
            stage = "SUBMISSION"
            if on_dispatch is not None:
                on_dispatch()
            self.record_request("admission")
            started = time.monotonic()
            dispatched = True
            response = self.call(token, "/api/v2/jobs", "POST", request, (202, 422, 503))
            stage = "RECEIPT"
            received = time.monotonic()
            elapsed = (received - started) * 1000
            timing = getattr(self.call, "server_timing", lambda: None)()
            if timing and timing["handlerMs"] <= elapsed:
                self.local.admission_timing = {**timing, "outsideHandlerMs": elapsed - timing["handlerMs"]}
            receipt = response.get("durableAdmissionReceipt", {})
            if response.get("outcome") == "REJECTED" and response.get("requestId") == request_id:
                raw_code = (response.get("error") or {}).get("code")
                code = raw_code if isinstance(raw_code, str) and raw_code in CANONICAL_REJECTION_CODES else "UNRECOGNIZED"
                with self.lock:
                    self.unknown.discard(request_id)
                    self.journal.write({"state": "REJECTED", "requestId": request_id, "code": code})
                    if self.failure is None:
                        self.failure = {"stage": "SUBMISSION", "type": "CANONICAL_REJECTION", "code": code}
                raise Rejected("canonical admission rejected: " + code)
            if (response.get("outcome") != "REQUEST_ACKNOWLEDGED" or response.get("requestId") != request_id
                    or not ID.fullmatch(receipt.get("jobId", ""))
                    or not re.fullmatch(r"sha256:[0-9a-f]{64}", receipt.get("requestFingerprint", ""))):
                outcome = response.get("outcome", "")
                error = response.get("error") or {}
                code = error.get("code", "")
                self.halted.set()
                with self.lock:
                    failure = {"stage": stage, "type": "INVALID_OR_UNKNOWN_RECEIPT"}
                    if isinstance(outcome, str) and re.fullmatch(r"[A-Z_]{1,64}", outcome):
                        failure["outcome"] = outcome
                    if isinstance(code, str) and re.fullmatch(r"[A-Z_]{1,64}", code):
                        failure["code"] = code
                    message = error.get("message")
                    if outcome == "UNKNOWN_OUTCOME" and code == "UNKNOWN_OUTCOME" and isinstance(message, str):
                        reason = RECEIPT_UNKNOWN_REASONS.get(message)
                        if reason is not None:
                            failure["reason"] = reason
                    if self.failure is None:
                        self.failure = failure
                    self.journal.write({"state": "SUBMISSION_UNKNOWN", "requestId": request_id,
                                        "requestDigest": digest, "failure": failure})
                raise RuntimeError("admission receipt unavailable")
            job = {"jobId": receipt["jobId"], "requestId": request_id,
                   "requestFingerprint": receipt["requestFingerprint"]}
            with self.lock:
                if job["jobId"] in self.owned:
                    raise RuntimeError("duplicate durable job receipt")
                self.journal.write({"state": "ACKNOWLEDGED", **job})
                self.owned[job["jobId"]] = job
                self.unknown.discard(request_id)
            stage = "HOLD_READBACK"
            hold_started = time.monotonic()
            self.verify_hold(job)
            self.local.admission_timing.update(
                receiptAndJournalMs=(hold_started - received) * 1000,
                holdVerificationMs=(time.monotonic() - hold_started) * 1000)
            return job, elapsed
        except Rejected:
            raise
        except Exception as error:
            self.halted.set()
            with self.lock:
                if self.failure is None:
                    self.failure = {"stage": stage, "type": type(error).__name__}
                # A token or pre-dispatch failure cannot have sent this request. Persist that
                # fact before releasing the in-memory fence. A journal failure stays unknown.
                if not dispatched:
                    self.journal.write({"state": "NOT_SENT", "requestId": request_id, "requestDigest": digest})
                    self.unknown.discard(request_id)
            raise

    def verify_hold(self, job):
        deadline = time.monotonic() + 5
        marker = self.gate / ("qualification-" + job["jobId"])
        next_probe = time.monotonic() + .25
        while time.monotonic() < deadline:
            # The provider creates this private marker when the hold starts. Avoid
            # repeatedly querying the API while it is absent. The marker never
            # substitutes for the canonical job readback below.
            now = time.monotonic()
            if marker.is_symlink():
                raise RuntimeError("qualification hold marker is unsafe")
            if not marker.is_file() and now < next_probe:
                time.sleep(.005)
                continue
            observed = self.get_job(job)
            next_probe = time.monotonic() + .25
            if observed.get("status") == "RUNNING" and marker.is_file() and not marker.is_symlink():
                expected = [job["jobId"], job["requestId"], self.facts["sha256"]]
                if marker.read_text().splitlines() != expected:
                    raise RuntimeError("qualification hold identity differs")
                # The verified RUNNING observation already supplies the version
                # for cancellation's compare-and-set. Reuse it to avoid another
                # read on every replacement. Terminal readback remains mandatory.
                if observed.get("version") is not None:
                    with self.lock:
                        self.held_versions[job["jobId"]] = (job["requestId"], job["requestFingerprint"], observed["version"])
                return
            if observed.get("status") in ("FAILED", "CANCELLED", "COMPLETED", "OUTCOME_UNKNOWN"):
                break
            time.sleep(.01)
        raise RuntimeError("real durable qualification hold was not observed")

    def verify_lanes(self, lanes):
        with futures.ThreadPoolExecutor(max_workers=min(16, len(lanes))) as pool:
            list(pool.map(self.verify_hold, lanes))

    def cancel(self, job):
        self.local.cleanup_timing = None
        try:
            return self._cancel(job)
        except Exception as error:
            # Preserve the first failure without retaining HTTP bodies or credentials.
            # An uncertain cancellation remains fenced by cancel_pending.
            with self.lock:
                if self.failure is None:
                    self.failure = {"stage": "CANCELLATION", "type": type(error).__name__}
            self.halted.set()
            raise

    @staticmethod
    def require_terminal_cancellation(observed, command):
        # A job can also be cancelled by a different caller. Only this exact
        # fenced request and a proven no-effect outcome release a held lane.
        result = observed.get("result")
        cancellation = result.get("cancellationRequest") if isinstance(result, dict) else None
        version = observed.get("version")
        if (observed.get("status") != "CANCELLED" or type(version) is not int
                or version <= command["expectedJobVersion"] or not isinstance(cancellation, dict)
                or cancellation.get("requestId") != command["requestId"]
                or type(cancellation.get("expectedJobVersion")) is not int
                or cancellation["expectedJobVersion"] != command["expectedJobVersion"]
                or cancellation.get("state") != "CANCELLED"
                or cancellation.get("providerOutcome") != "NO_EFFECT_PROVEN"):
            raise RuntimeError("terminal cancellation projection differs from the request")

    def _cancel(self, job):
        started = time.monotonic()
        terminal_readback = None
        with self.lock:
            held = self.held_versions.get(job["jobId"])
        if held is not None and held[:2] == (job["requestId"], job["requestFingerprint"]):
            observed = {"status": "RUNNING", "version": held[2]}
        else:
            observed = self.get_job(job, purpose="cleanupReadback")
        if observed.get("status") == "RUNNING":
            if type(observed.get("version")) is not int or not 1 <= observed["version"] < 2**53:
                raise RuntimeError("held job has no valid version for cancellation")
            with self.lock:
                if job["jobId"] in self.cancel_pending:
                    raise RuntimeError("previous cancellation outcome is unknown; do not resend")
                self.cancel_pending.add(job["jobId"])
            request_id = "pxd296-cancel-" + job["jobId"]
            command = {"requestId": request_id, "expectedJobVersion": observed["version"]}
            self.journal.write({"state": "CANCEL_SUBMITTING", **job, "cancellation": command})
            token = self.token()
            self.record_request("cleanupCancel")
            dispatched = time.monotonic()
            result = self.call(token, "/api/v1/jobs/" + job["jobId"] + "/cancel", "POST", command,
                               (200, 202), headers={"Idempotency-Key": request_id})
            received = time.monotonic()
            if (result.get("state") not in ("CANCEL_REQUESTED", "ALREADY_TERMINAL")
                    or result.get("requestId") != request_id or result.get("cancellationRequestId") != request_id
                    or result.get("jobId") != job["jobId"]):
                raise RuntimeError("canonical cancellation outcome is unknown")
            # The canonical cancellation response projects its freshly read durable job.
            # Reuse that observation only when it proves this exact cancellation and job
            # are terminal. A request acknowledgement alone is never terminal evidence.
            if result.get("currentJobState") == "CANCELLED":
                projected = result.get("job")
                if not isinstance(projected, dict):
                    raise RuntimeError("terminal cancellation projection is unavailable")
                self.require_job_identity(job, projected)
                self.require_terminal_cancellation(projected, command)
                terminal_readback = projected
        else:
            raise RuntimeError("held job has unexpected finality")
        deadline = time.monotonic() + 10
        interval = .005
        while terminal_readback is None:
            observed = self.get_job(job, purpose="cleanupReadback")
            if observed.get("status") == "CANCELLED":
                self.require_terminal_cancellation(observed, command)
                break
            if observed.get("status") != "RUNNING" or time.monotonic() >= deadline:
                raise RuntimeError("cancellation readback is not terminal")
            time.sleep(interval)
            interval = min(.05, interval * 2)
        confirmed = time.monotonic()
        with self.lock:
            self.journal.write({"state": "CANCELLED", **job})
            self.owned.pop(job["jobId"], None)
            self.held_versions.pop(job["jobId"], None)
            self.cancel_pending.discard(job["jobId"])
        self.local.cleanup_timing = {
            "beforePostMs": (dispatched - started) * 1000,
            "postMs": (received - dispatched) * 1000,
            "terminalProofMs": (confirmed - received) * 1000,
            "journalAndReleaseMs": (time.monotonic() - confirmed) * 1000,
        }

    def read(self, job, index, on_dispatch=None):
        started = None
        def dispatch():
            nonlocal started
            if on_dispatch is not None:
                on_dispatch()
            started = time.monotonic()
        if index % 2:
            token = self.token()
            dispatch()
            self.record_request("status")
            result = self.call(token, "/api/v1/artifacts/" + self.facts["artifactId"])
            if (result.get("artifactId") != self.facts["artifactId"] or result.get("sha256") != self.facts["sha256"]
                    or result.get("principalId") != self.facts["principalId"]):
                raise RuntimeError("source metadata readback differs")
        else:
            self.get_job(job, dispatch, "status")
        return (time.monotonic() - started) * 1000


def run_status_window(backend, job, count, rate):
    """Measure bounded status and metadata reads without changing any job."""
    if count < 1 or rate < 1 or rate > RATE:
        raise ValueError("invalid status measurement schedule")
    slots = threading.BoundedSemaphore(64)
    lock = threading.Lock()
    result = {"scheduled": count, "initiated": 0, "succeeded": 0, "failed": 0,
              "clientShed": 0, "lateBeforeDispatch": 0}
    latencies = []
    start = time.monotonic() + 1 / rate

    def read(index, arrival):
        late = False

        def dispatch():
            nonlocal late
            with lock:
                if time.monotonic() - arrival >= 1 / rate:
                    result["lateBeforeDispatch"] += 1
                    late = True
                    raise RuntimeError("status arrival missed its interval")
                result["initiated"] += 1

        try:
            elapsed = backend.read(job, index, on_dispatch=dispatch)
            with lock:
                result["succeeded"] += 1
                latencies.append(elapsed)
        except Exception:
            with lock:
                if not late:
                    result["failed"] += 1
        finally:
            slots.release()

    with futures.ThreadPoolExecutor(max_workers=64) as pool:
        pending = []
        for index in range(count):
            arrival = start + index / rate
            delay = arrival - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            if not slots.acquire(blocking=False):
                result["clientShed"] += 1
                continue
            pending.append(pool.submit(read, index, arrival))
        for task in pending:
            task.result()
    result.update(summary(latencies))
    result["latencyScope"] = "ENDPOINT_RESPONSE"
    return result


def run_window(backend, lanes, count, rate):
    """Schedule endpoint arrivals independently of bounded, pre-scheduled lane cleanup.

    A lane is reusable only after its original job has a terminal cancellation
    readback. If cleanup misses an arrival, that arrival is client-shed and
    cannot qualify the tier. No mutation is queued or replayed.
    """
    if not lanes or count < 1 or rate <= 0 or any(job is None for job in lanes):
        raise ValueError("a positive rate, count and fully held lanes are required")
    counts_before = backend.request_counts() if hasattr(backend, "request_counts") else None
    results = {name: {"scheduled": count, "offered": 0, "notOffered": 0,
                      "endpointInitiated": 0, "startedWorkflows": 0, "clientShed": 0, "lateBeforeDispatch": 0,
                      "succeeded": 0, "failed": 0, "rejected": 0, "unknown": 0,
                      "peakInFlight": 0}
               for name in ("status", "admission")}
    samples = {name: [] for name in results}
    workflows = {name: [] for name in results}
    dispatch_lag = {name: [] for name in results}
    admission_timings = {name: [] for name in ("handlerMs", "workspaceAuthorityMs", "gatewayDispatchMs",
                                               "outsideHandlerMs", "receiptAndJournalMs", "holdVerificationMs")}
    cleanup_timings = {name: [] for name in ("beforePostMs", "postMs", "terminalProofMs", "journalAndReleaseMs")}
    blocked_by = dict.fromkeys(("cancellation", "admissionOrHold", "held"), 0)
    cleanup = {"started": 0, "succeeded": 0, "failed": 0, "peakInFlight": 0}
    cleanup_times = []
    lock = threading.Lock()
    busy = [None] * len(lanes)
    wanted = [None] * len(lanes)
    status_jobs = list(lanes)
    in_flight = {"status": 0, "admission": 0}
    cleaning = 0
    status_slots = threading.BoundedSemaphore(64)
    pending = []

    def dispatch(kind, arrival):
        with lock:
            lag = max(0, time.monotonic() - arrival)
            # Never turn a delayed scheduler into a catch-up burst. An arrival
            # that misses its entire interval is unserviced and cannot qualify.
            if lag >= 1 / rate:
                results[kind]["lateBeforeDispatch"] += 1
                raise RuntimeError("capacity arrival missed its dispatch interval")
            results[kind]["endpointInitiated"] += 1
            dispatch_lag[kind].append(lag * 1000)

    def clean(lane, job):
        nonlocal cleaning
        started = time.monotonic()
        cancelled = False
        with lock:
            cleanup["started"] += 1
            cleaning += 1
            cleanup["peakInFlight"] = max(cleanup["peakInFlight"], cleaning)
        try:
            backend.cancel(job)
            timing = getattr(backend, "cleanup_timing", lambda: None)()
            with lock:
                if timing:
                    for name, values in cleanup_timings.items():
                        if name in timing:
                            values.append(timing[name])
                cleanup["succeeded"] += 1
                cancelled = True
        except Exception:
            backend.halted.set()
            with lock:
                cleanup["failed"] += 1
        finally:
            with lock:
                if cancelled:
                    lanes[lane] = None
                cleanup_times.append((time.monotonic() - started) * 1000)
                cleaning -= 1
                busy[lane] = None

    def status_work(job, index, arrival):
        try:
            latency = backend.read(job, index,
                                   on_dispatch=lambda: dispatch("status", arrival))
            with lock:
                results["status"]["succeeded"] += 1
                samples["status"].append(latency)
                workflows["status"].append((time.monotonic() - arrival) * 1000)
        except Exception:
            with lock:
                results["status"]["failed"] += 1
        finally:
            with lock:
                in_flight["status"] -= 1
            status_slots.release()

    def admission_work(lane, arrival):
        sent = False
        def on_dispatch():
            nonlocal sent
            dispatch("admission", arrival)
            sent = True
        try:
            job, latency = backend.submit(arrival, on_dispatch=on_dispatch)
            timing = getattr(backend, "admission_timing", lambda: None)()
            with lock:
                if timing:
                    for name, values in admission_timings.items():
                        if name in timing:
                            values.append(timing[name])
                lanes[lane] = job
                status_jobs[lane] = job
                results["admission"]["succeeded"] += 1
                samples["admission"].append(latency)
                workflows["admission"].append((time.monotonic() - arrival) * 1000)
        except Rejected:
            with lock:
                results["admission"]["rejected"] += 1
        except Exception:
            backend.halted.set()
            with lock:
                # A failure before the endpoint is initiated is not a server outcome.
                results["admission"]["unknown" if sent else "failed"] += 1
        finally:
            with lock:
                in_flight["admission"] -= 1
                next_job = lanes[lane] if wanted[lane] is not None else None
                busy[lane] = "cancellation" if next_job is not None else None
            # A cleanup deadline may have arrived while this admission was
            # completing. Start its cancellation immediately, outside the lock.
            if next_job is not None:
                clean(lane, next_job)

    # Begin cancellation ahead of each arrival, retaining other held lanes.
    # At tier 1 the maximum lead is one inter-arrival interval. The lead is
    # bounded at 100 ms for larger tiers to limit time spent below the target.
    lead = min(.1, len(lanes) / rate)
    start = time.monotonic() + lead
    events = sorted([(start + i / rate - lead, 0, i) for i in range(count)]
                    + [(start + i / rate, 1, i) for i in range(count)])
    with futures.ThreadPoolExecutor(max_workers=64 + len(lanes)) as pool:
        for deadline, event, index in events:
            if backend.halted.is_set():
                break
            delay = deadline - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            if backend.halted.is_set():
                break
            lane = index % len(lanes)
            if event == 0:
                with lock:
                    # A missed arrival cannot erase cleanup owed by an admission
                    # still in progress. Its worker will cancel as soon as it holds a job.
                    wanted[lane] = index
                    job = lanes[lane]
                    if busy[lane] or job is None:
                        continue
                    busy[lane] = "cancellation"
                pending.append(pool.submit(clean, lane, job))
                continue
            arrival = start + index / rate
            with lock:
                for kind in results:
                    results[kind]["offered"] += 1
                if status_slots.acquire(blocking=False):
                    results["status"]["startedWorkflows"] += 1
                    in_flight["status"] += 1
                    results["status"]["peakInFlight"] = max(results["status"]["peakInFlight"], in_flight["status"])
                    start_status = True
                    status_job = lanes[lane] if lanes[lane] is not None else status_jobs[lane]
                else:
                    results["status"]["clientShed"] += 1
                    start_status = False
                if busy[lane] or lanes[lane] is not None:
                    results["admission"]["clientShed"] += 1
                    blocked_by[busy[lane] or "held"] += 1
                    start_admission = False
                else:
                    if wanted[lane] is not None and wanted[lane] <= index:
                        wanted[lane] = None
                    busy[lane] = "admissionOrHold"
                    results["admission"]["startedWorkflows"] += 1
                    in_flight["admission"] += 1
                    results["admission"]["peakInFlight"] = max(results["admission"]["peakInFlight"], in_flight["admission"])
                    start_admission = True
            if start_status:
                pending.append(pool.submit(status_work, status_job, index, arrival))
            if start_admission:
                pending.append(pool.submit(admission_work, lane, arrival))
        for task in pending:
            task.result()
    unfilled = sum(job is None for job in lanes)
    if unfilled:
        backend.halted.set()
    for kind in results:
        results[kind]["notOffered"] = count - results[kind]["offered"]
        results[kind]["latencySamples"] = len(samples[kind])
        results[kind]["invalidLatencySamples"] = sum(
            type(value) not in (int, float) or not math.isfinite(value) or value < 0 for value in samples[kind])
        results[kind].update(summary([] if results[kind]["invalidLatencySamples"] else samples[kind]))
        results[kind]["workflowLatency"] = summary(workflows[kind])
        results[kind]["dispatchLag"] = summary(dispatch_lag[kind])
        results[kind]["latencyScope"] = "ENDPOINT_RESPONSE"
        results[kind]["scheduledIntervalMs"] = 1000 / rate
        results[kind]["drainMs"] = max(0, time.monotonic() - (start + (count - 1) / rate)) * 1000
        results[kind]["elapsedMs"] = (time.monotonic() - start) * 1000
    results["admission"]["serverTiming"] = {
        "observed": len(admission_timings["handlerMs"]),
        "handler": summary(admission_timings["handlerMs"]),
        "workspaceAuthority": summary(admission_timings["workspaceAuthorityMs"]),
        "outsideHandler": summary(admission_timings["outsideHandlerMs"]),
        "outsideHandlerScope": "TRANSPORT_SECURITY_AND_PRE_HANDLER_QUEUE",
        "gatewayDispatch": summary(admission_timings["gatewayDispatchMs"]),
        "gatewayDispatchObservations": len(admission_timings["gatewayDispatchMs"]),
        "gatewayDispatchScope": "HTTP_EXECUTOR_SUBMISSION_TO_TASK_START",
    }
    results["admission"]["clientShedByStage"] = blocked_by
    results["admission"]["afterResponse"] = {
        name: summary(admission_timings[name]) for name in ("receiptAndJournalMs", "holdVerificationMs")}
    results["admission"]["cleanup"] = {**cleanup, "latency": summary(cleanup_times), "unfilledLanes": unfilled,
                                        "stages": {name: summary(values) for name, values in cleanup_timings.items()}}
    if counts_before is not None:
        counts_after = backend.request_counts()
        results["admission"]["requestCounts"] = {
            key: counts_after[key] - value for key, value in counts_before.items()
        }
    return results


def window_complete(window, count):
    """Only actual endpoint successes at the declared schedule can qualify."""
    if count < 1 or set(window) != {"status", "admission"}:
        return False
    for row in window.values():
        if any(row.get(k) != count for k in ("scheduled", "offered", "startedWorkflows", "endpointInitiated",
                                              "succeeded", "latencySamples")):
            return False
        if any(row.get(k) != 0 for k in ("notOffered", "clientShed", "lateBeforeDispatch", "failed", "rejected",
                                         "unknown", "invalidLatencySamples")):
            return False
        p95 = row.get("p95Ms")
        if type(p95) not in (float, int) or not math.isfinite(p95) or p95 < 0:
            return False
    cleanup = window["admission"].get("cleanup", {})
    return (cleanup.get("started") == cleanup.get("succeeded") == count
            and cleanup.get("failed") == cleanup.get("unfilledLanes") == 0)


def verify_limits(container, tier):
    cpu, memory, tasks, descriptors = PROFILES[tier]
    # Check effective cgroup v2 limits and PID 1's inherited descriptor limit.
    command = ("cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/memory.max /sys/fs/cgroup/pids.max; "
               "grep '^Max open files' /proc/1/limits")
    raw = stack._run(["docker", "exec", container, "sh", "-c", command], timeout=20).stdout.decode().splitlines()
    if len(raw) != 4:
        raise stack.StackError("effective capacity limits are unavailable")
    quota, period = map(int, raw[0].split())
    limits = raw[3].split()
    if (quota != cpu * period or int(raw[1]) != memory * 1024 * 1024 or int(raw[2]) != tasks
            or limits[-3:-1] != [str(descriptors), str(descriptors)]):
        raise stack.StackError("effective capacity limits differ from the reference tier")
    return {"cpuCores": cpu, "memoryMiB": memory, "tasks": tasks, "fileDescriptors": descriptors}


def reservation_within_limits(tier):
    # PXD-296 reserves 0.5 CPU, 1024 MiB, 64 tasks and 128 descriptors,
    # plus 0.1 CPU, 128 MiB and 8 descriptors for each active job.
    cpu, memory, tasks, descriptors = PROFILES[tier]
    reserved = (5 + tier, 1024 + 128 * tier, 64, 128 + 8 * tier)
    hard = (10 * cpu, memory, tasks, descriptors)
    return all(5 * used <= 4 * limit for used, limit in zip(reserved, hard))


class Resources:
    def __init__(self, container):
        self.container = container
        self.samples = []
        self.failed = False
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.loop, daemon=True)

    def sample(self):
        command = ("set -e; grep '^usage_usec ' /sys/fs/cgroup/cpu.stat; cat /sys/fs/cgroup/memory.current "
                   "/sys/fs/cgroup/pids.current; fds=$(ls /proc/1/fd); printf '%s\\n' \"$fds\" | wc -l")
        lines = stack._run(["docker", "exec", self.container, "sh", "-c", command], timeout=20).stdout.decode().splitlines()
        if len(lines) != 4 or not lines[0].startswith("usage_usec "):
            raise RuntimeError("capacity resource sample is unavailable")
        values = (int(lines[0].split()[1]), *(int(v.strip()) for v in lines[1:]))
        if values[0] < 0 or any(v <= 0 for v in values[1:]):
            raise RuntimeError("capacity resource sample is invalid")
        return (time.monotonic(), *values)

    def loop(self):
        while not self.stop.is_set():
            try:
                self.samples.append(self.sample())
            except Exception:
                self.failed = True
                return
            self.stop.wait(5)

    def start(self):
        self.thread.start()

    def finish(self, tier):
        self.stop.set()
        self.thread.join(25)
        if self.thread.is_alive() or self.failed or not self.samples:
            return {"state": "NOT_MEASURED"}
        if len(self.samples) == 1:
            # A failed warmup can end before the next periodic sample. Preserve a
            # diagnostic interval through drain, never use it to qualify headroom.
            first = self.samples[0]
            try:
                last = self.sample()
            except Exception:
                return {"state": "NOT_MEASURED"}
            if last[0] <= first[0] or last[1] < first[1]:
                return {"state": "NOT_MEASURED"}
            elapsed = last[0] - first[0]
            return {"state": "NOT_MEASURED", "periodicSamples": 1,
                    "throughDrain": {"seconds": elapsed,
                                     "cpuUtilization": (last[1] - first[1]) / (elapsed * 1_000_000 * PROFILES[tier][0]),
                                     "memoryBytes": last[2], "tasks": last[3], "fileDescriptors": last[4]}}
        first, last = self.samples[0], self.samples[-1]
        cpu, memory, tasks, descriptors = PROFILES[tier]
        intervals = list(zip(self.samples, self.samples[1:]))
        if any(b[0] <= a[0] or b[1] < a[1] for a, b in intervals):
            return {"state": "NOT_MEASURED"}
        peak_cpu = max((b[1] - a[1]) / ((b[0] - a[0]) * 1_000_000 * cpu) for a, b in intervals)
        peak_memory = max(s[2] for s in self.samples)
        peak_tasks = max(s[3] for s in self.samples)
        peak_fds = max(s[4] for s in self.samples)
        return {"state": "MEASURED", "samples": len(self.samples), "peakMemoryBytes": peak_memory,
                "peakTasks": peak_tasks, "peakFileDescriptors": peak_fds,
                "meanCpuUtilization": (last[1] - first[1]) / ((last[0] - first[0]) * 1_000_000 * cpu),
                "peakCpuUtilization": peak_cpu, "reservationWithinLimits": reservation_within_limits(tier),
                "withinLimits": reservation_within_limits(tier) and peak_cpu <= .8
                    and 5 * peak_memory <= 4 * memory * 1024 * 1024
                    and 5 * peak_tasks <= 4 * tasks and 5 * peak_fds <= 4 * descriptors}


class PostgresDiagnostics:
    """Sample only aggregate transaction and lock ages in the isolated Media database."""

    INTERVAL_SECONDS = 5
    MAX_SAMPLES = 10000
    # The observer is excluded. No query text, PID, user, application or database
    # names are returned. A lock can briefly have no waitstart, in which case
    # its age cannot be established from this snapshot.
    QUERY = """BEGIN READ ONLY;
SET LOCAL statement_timeout = '3s';
WITH stamp AS MATERIALIZED (SELECT clock_timestamp() AS ts),
sessions AS MATERIALIZED (
  SELECT pid, xact_start, wait_event_type FROM pg_stat_activity
  WHERE datname = current_database() AND pid <> pg_backend_pid()
), waiting AS MATERIALIZED (
  SELECT l.pid, min(l.waitstart) AS started FROM pg_locks l
  JOIN sessions s ON s.pid = l.pid WHERE NOT l.granted GROUP BY l.pid
)
SELECT json_build_object(
  'visible', (SELECT rolsuper FROM pg_roles WHERE rolname = current_user)
             OR pg_has_role(current_user, 'pg_read_all_stats', 'USAGE'),
  'transactions', count(*) FILTER (WHERE s.xact_start IS NOT NULL),
  'maxTransactionAgeMs', coalesce(max(greatest(0, floor(extract(epoch FROM
      (stamp.ts - s.xact_start)) * 1000)::bigint)) FILTER (WHERE s.xact_start IS NOT NULL), 0),
  'lockWaiters', count(*) FILTER (WHERE s.wait_event_type = 'Lock'),
  'unknownLockWaitAges', count(*) FILTER (WHERE s.wait_event_type = 'Lock' AND w.started IS NULL),
  'maxLockWaitAgeMs', coalesce(max(greatest(0, floor(extract(epoch FROM
      (stamp.ts - w.started)) * 1000)::bigint)) FILTER (WHERE s.wait_event_type = 'Lock'), 0)
)
FROM sessions s CROSS JOIN stamp LEFT JOIN waiting w ON w.pid = s.pid;
COMMIT;"""

    def __init__(self, state, shared, database):
        self.state, self.shared, self.database = state, shared, database
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.count = 0
        self.peaks = dict.fromkeys(("transactions", "maxTransactionAgeMs", "lockWaiters", "maxLockWaitAgeMs"), 0)
        self.failed = False

    def sample(self):
        raw = stack._psql(self.state, self.shared, self.database, self.QUERY)
        value = json.loads(raw)
        keys = set(self.peaks) | {"visible", "unknownLockWaitAges"}
        if (not isinstance(value, dict) or set(value) != keys or value["visible"] is not True
                or any(type(value[k]) is not int or not 0 <= value[k] <= 2**63 - 1 for k in keys - {"visible"})
                or value["unknownLockWaitAges"] != 0
                or (value["transactions"] == 0 and value["maxTransactionAgeMs"] != 0)
                or (value["lockWaiters"] == 0 and value["maxLockWaitAgeMs"] != 0)):
            raise ValueError("PostgreSQL diagnostics unavailable")
        return {k: value[k] for k in self.peaks}

    def loop(self):
        while not self.stop.is_set():
            try:
                if self.count >= self.MAX_SAMPLES:
                    raise ValueError("PostgreSQL diagnostics sample limit reached")
                sample = self.sample()
                self.count += 1
                for key, value in sample.items():
                    self.peaks[key] = max(self.peaks[key], value)
            except Exception:
                # External errors can include connection details. Never retain them.
                self.failed = True
                return
            self.stop.wait(self.INTERVAL_SECONDS)

    def start(self):
        self.thread.start()

    def close(self):
        self.stop.set()
        # stack._psql has a 30-second command timeout.
        if self.thread.ident is not None:
            self.thread.join(35)

    def finish(self):
        self.close()
        if self.thread.is_alive() or self.failed or not self.count:
            return {"state": "NOT_MEASURED"}
        if self.count == 1:
            return {"state": "NOT_MEASURED", "periodicSamples": 1, "singleObservation": dict(self.peaks)}
        return {"state": "MEASURED", "samples": self.count, "intervalSeconds": self.INTERVAL_SECONDS,
                "peakTransactions": self.peaks["transactions"],
                "peakTransactionAgeMs": self.peaks["maxTransactionAgeMs"],
                "peakLockWaiters": self.peaks["lockWaiters"],
                "peakLockWaitAgeMs": self.peaks["maxLockWaitAgeMs"]}


POOL_METRICS_LIMIT = 8 * 1024 * 1024
POOL_TIMERS = {"checkout": "media_postgresql_pool_checkout_duration_seconds",
               "usage": "media_postgresql_pool_usage_duration_seconds"}
POOL_TIMEOUTS = "media_postgresql_pool_checkout_timeouts_total"
POOL_NUMBER = re.compile(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
ADMISSION_TIMER = "media_transcode_admission_duration_seconds"
SOURCE_TIMER = "media_source_authorization_duration_seconds"
SOURCE_STAGES = ("source_read", "source_policy", "project_policy", "issue", "evidence_read")
ADMISSION_STAGES = ("total", "gateway_queue", "oidc_verification", "source_workspace", "workspace_authority", "auth_gateway", "auth_gateway_round_trip",
                    "profile", "source", "rights", "consent", "durable_read", "durable_write", "delegation",
                    "dispatch", "activation_queue", "activation", "effect_authority", "effect_persist",
                    "delegation_create", "delegation_persist", "delegation_binding", "delegation_resolve")


def parse_admission_metrics(text):
    """Read only the fixed Media transcode stage histograms, without caller labels."""
    return parse_stage_metrics(text, ADMISSION_TIMER, ADMISSION_STAGES)


def parse_source_metrics(text):
    return parse_stage_metrics(text, SOURCE_TIMER, SOURCE_STAGES)


def parse_stage_metrics(text, timer, names):
    stages = {stage: {"buckets": {}} for stage in names}
    wanted = {timer + suffix for suffix in ("_bucket", "_count", "_sum")}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        name = re.split(r"[ {\t]", line, maxsplit=1)[0]
        if name not in wanted:
            continue
        match = re.fullmatch(r"[a-zA-Z0-9_:]+\{([^{}]+)\}\s+([^\s]+)(?:\s+[0-9]+)?", line)
        if not match or not POOL_NUMBER.fullmatch(match[2]):
            raise ValueError("invalid admission metric")
        pairs = [re.fullmatch(r'([a-z_]+)="([^"\\]+)"', item) for item in match[1].split(",")]
        if not all(pairs):
            raise ValueError("invalid admission labels")
        labels = {pair[1]: pair[2] for pair in pairs}
        if len(labels) != len(pairs) or labels.get("stage") not in stages:
            raise ValueError("invalid admission labels")
        value = float(match[2])
        if not math.isfinite(value) or value < 0:
            raise ValueError("invalid admission value")
        stage = stages[labels["stage"]]
        if name.endswith("_bucket"):
            bound = labels.get("le", "")
            if set(labels) != {"stage", "le"} or (bound != "+Inf" and not POOL_NUMBER.fullmatch(bound)):
                raise ValueError("invalid admission bucket")
            upper = math.inf if bound == "+Inf" else float(bound)
            if (upper < 0 or (not math.isfinite(upper) and bound != "+Inf") or upper in stage["buckets"]
                    or not value.is_integer() or value > 2**53):
                raise ValueError("invalid admission bucket")
            stage["buckets"][upper] = int(value)
        else:
            key = "count" if name.endswith("_count") else "seconds"
            if set(labels) != {"stage"} or key in stage:
                raise ValueError("invalid admission labels")
            if key == "count" and (not value.is_integer() or value > 2**53):
                raise ValueError("invalid admission count")
            stage[key] = int(value) if key == "count" else value
    for stage in stages.values():
        buckets = sorted(stage["buckets"].items())
        if (set(stage) != {"count", "seconds", "buckets"} or len(buckets) < 2
                or buckets[-1] != (math.inf, stage["count"])
                or any(a[1] > b[1] for a, b in zip(buckets, buckets[1:]))
                or (stage["count"] == 0 and stage["seconds"] != 0)):
            raise ValueError("incomplete admission histogram")
    return stages


def admission_delta(before, after):
    return stage_delta(before, after, ADMISSION_STAGES)


def stage_delta(before, after, names):
    """Summarize independent stage counters for the same running Media instance."""
    unavailable = {"state": "NOT_MEASURED"}
    if before is None or after is None or before[0] != after[0]:
        return unavailable
    result = {"state": "MEASURED", "stages": {}}
    for name in names:
        a, b = before[1][name], after[1][name]
        count, seconds = b["count"] - a["count"], b["seconds"] - a["seconds"]
        if count < 0 or seconds < 0 or a["buckets"].keys() != b["buckets"].keys():
            return unavailable
        buckets = sorted((bound, b["buckets"][bound] - value) for bound, value in a["buckets"].items())
        if (any(value < 0 for _, value in buckets) or buckets[-1] != (math.inf, count)
                or any(x[1] > y[1] for x, y in zip(buckets, buckets[1:])) or (count == 0 and seconds != 0)):
            return unavailable
        rank = (95 * count + 99) // 100
        upper = next((bound for bound, value in buckets if value >= rank), None) if count else None
        result["stages"][name] = {"observations": count, "meanMs": 1000 * seconds / count if count else None,
                                  "p95UpperBoundMs": 1000 * upper if upper is not None and math.isfinite(upper) else None}
    return result


def parse_pool_metrics(text):
    """Read the bridge's unlabelled counters and cumulative Prometheus histograms."""
    values = {}
    buckets = {name: {} for name in POOL_TIMERS.values()}
    wanted = {POOL_TIMEOUTS} | {name + suffix for name in POOL_TIMERS.values() for suffix in ("_count", "_sum")}
    bucket_names = {name + "_bucket": name for name in POOL_TIMERS.values()}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        name = re.split(r"[ {\t]", line, maxsplit=1)[0]
        if name not in wanted and name not in bucket_names:
            continue
        match = re.fullmatch(r"([a-zA-Z0-9_:]+)(?:\{([^{}]*)\})?\s+([^\s]+)(?:\s+[0-9]+)?", line)
        if not match:
            raise ValueError("invalid pool metric")
        _, labels, raw = match.groups()
        if not POOL_NUMBER.fullmatch(raw):
            raise ValueError("invalid pool metric value")
        number = float(raw)
        if not math.isfinite(number) or number < 0:
            raise ValueError("invalid pool metric value")
        if name in bucket_names:
            bound = re.fullmatch(r'le="([^"\\]+)"', labels or "")
            if not bound or not number.is_integer() or number > 2**53:
                raise ValueError("invalid pool histogram bucket")
            if bound[1] != "+Inf" and not POOL_NUMBER.fullmatch(bound[1]):
                raise ValueError("invalid pool histogram bound")
            upper = math.inf if bound[1] == "+Inf" else float(bound[1])
            if upper < 0 or math.isnan(upper) or (not math.isfinite(upper) and bound[1] != "+Inf"):
                raise ValueError("invalid pool histogram bound")
            histogram = buckets[bucket_names[name]]
            if upper in histogram:
                raise ValueError("duplicate pool histogram bucket")
            histogram[upper] = int(number)
        else:
            if labels is not None or name in values:
                raise ValueError("invalid pool metric labels")
            if name.endswith("_count") or name == POOL_TIMEOUTS:
                if not number.is_integer() or number > 2**53:
                    raise ValueError("invalid pool counter")
                number = int(number)
            values[name] = number
    if set(values) != wanted:
        raise ValueError("pool metrics unavailable")
    result = {"timeouts": values[POOL_TIMEOUTS], "timers": {}}
    for kind, name in POOL_TIMERS.items():
        histogram = buckets[name]
        ordered = sorted(histogram.items())
        count, total = values[name + "_count"], values[name + "_sum"]
        if (len(ordered) < 2 or ordered[-1] != (math.inf, count)
                or any(a[1] > b[1] for a, b in zip(ordered, ordered[1:]))
                or (count == 0 and total != 0)):
            raise ValueError("incomplete pool histogram")
        result["timers"][kind] = {"count": count, "seconds": total, "buckets": histogram}
    return result


def metrics_snapshot(container, parser):
    """Read a bounded local scrape and bind it to the running container incarnation."""
    try:
        identity = stack._run(["docker", "inspect", "--format", "{{.Id}} {{.State.StartedAt}} {{.State.Running}}", container],
                              timeout=10).stdout.decode().strip()
        if not re.fullmatch(r"[0-9a-f]{64} [0-9T:.+Z-]+ true", identity):
            return None
        connection = http.client.HTTPConnection("127.0.0.1", stack.MEDIA_PORT, timeout=5)
        try:
            connection.request("GET", "/metrics", headers={"Accept": "text/plain; version=0.0.4"})
            response = connection.getresponse()
            if response.status != 200:
                return None
            body = response.read(POOL_METRICS_LIMIT + 1)
            if len(body) > POOL_METRICS_LIMIT:
                return None
            return identity, parser(body.decode("utf-8"))
        finally:
            connection.close()
    except Exception:
        # Scrape and process diagnostics can contain private details.
        return None


def pool_snapshot(container):
    return metrics_snapshot(container, parse_pool_metrics)


def admission_snapshot(container):
    return metrics_snapshot(container, parse_admission_metrics)


def pool_delta(before, after):
    """Calculate per-tier observations without treating resets as zero waits."""
    unavailable = {"state": "NOT_MEASURED"}
    if before is None or after is None or before[0] != after[0]:
        return unavailable
    first, last = before[1], after[1]
    timeouts = last["timeouts"] - first["timeouts"]
    if timeouts < 0:
        return unavailable
    result = {"state": "MEASURED", "checkoutTimeouts": timeouts}
    for kind in POOL_TIMERS:
        a, b = first["timers"][kind], last["timers"][kind]
        count, seconds = b["count"] - a["count"], b["seconds"] - a["seconds"]
        if count <= 0 or seconds < 0 or a["buckets"].keys() != b["buckets"].keys():
            return unavailable
        buckets = sorted((bound, b["buckets"][bound] - value) for bound, value in a["buckets"].items())
        if (any(value < 0 for _, value in buckets) or buckets[-1] != (math.inf, count)
                or any(x[1] > y[1] for x, y in zip(buckets, buckets[1:]))):
            return unavailable
        rank = (95 * count + 99) // 100
        upper = next((bound for bound, value in buckets if value >= rank), None) if count else None
        result[kind] = {"observations": count, "meanMs": 1000 * seconds / count if count else None,
                        "p95UpperBoundMs": 1000 * upper if upper is not None and math.isfinite(upper) else None}
    return result


def provision(state, shared, tier, source, policy):
    """Recreate only the pinned Media service with the selected reference limits."""
    require_isolated_target(stack._load_json(state / "target.json"))
    stack._check_execution_target(state, shared)
    stack._verify_installed_dispatch(state, shared)
    env = stack._env_values(state)
    transcode_override = stack._transcode_override(state, env)
    if transcode_override is None:
        raise stack.StackError("the pinned transcode target is required")
    target = stack._load_json(state / "target.json")
    owner_policy = stack._require_lifecycle_subscriber_policy_configuration(env)
    if owner_policy is None or owner_policy != policy:
        raise stack.StackError("capacity deployment policy changed before provisioning")
    rights = stack._source_rights_allowlist_configuration(env, target)
    compose = stack._compose_args(state, shared, owner_policy_snapshot=owner_policy is not None,
                                  source_rights_allowlist=rights is not None)
    overrides = stack._capture_grpc_overrides(state, env) + stack._capture_source_overrides(state, env)
    overrides += ["-f", str(transcode_override), "-f", str(stack.COMPOSE_FILE.with_name("compose.capacity.yml"))]
    index = compose.index("-p")
    compose[index:index] = overrides
    cpu, memory, tasks, _ = PROFILES[tier]
    runtime_env = stack._compose_process_environment()
    runtime_env.update({k: v for k, v in env.items() if k.startswith("MEDIA_DEV_TRANSCODE_")})
    runtime_env.update(MEDIA_DEV_CAPACITY_CPUS=str(cpu), MEDIA_DEV_CAPACITY_MEMORY=str(memory) + "m",
                       MEDIA_DEV_CAPACITY_PIDS=str(tasks), MEDIA_DEV_CAPACITY_TIER=str(tier),
                       MEDIA_DEV_CAPACITY_SOURCE=source)
    root = stack._grounded_model_root(state, env)
    if root is not None:
        compose[compose.index("-p"):compose.index("-p")] = ["-f", str(stack.COMPOSE_FILE.with_name("compose.grounded-models.yml"))]
        runtime_env.update(GROUNDED_ROOT=str(root), GROUNDED_IMAGE=stack._di_image_id(target["composeProject"]))
    dino = stack._dino_sidecar_configuration(state, env)
    if dino is not None:
        compose[compose.index("-p"):compose.index("-p")] = ["-f", str(stack.COMPOSE_FILE.with_name("compose.dino-dev.yml"))]
        runtime_env.update(dino)
    stack._recreate_media_and_peers(state, compose, runtime_env, root, dino)
    container = stack._verify_installed_dispatch(state, shared)["media"]
    return verify_limits(container, tier)


def require_idle(state, shared, target):
    active = stack._psql(state, shared, target["mediaDatabase"],
        "SELECT count(*) FROM media_processing_jobs WHERE status IN ('ACCEPTED','RUNNING');").decode().strip()
    if active != "0":
        raise stack.StackError("other Media jobs are active; capacity provisioning deferred")


def require_current_profile(state, shared, target, facts):
    """Fail before changing roles or containers. The launcher still decides each admission."""
    request = transcode.transcode_request(facts, "capacity-preflight")
    # Count current decisions before matching digests. An overlapping decision
    # makes the tuple ambiguous even if only one digest matches the request.
    query = f"""SELECT coalesce(json_agg(candidate), '[]'::json) FROM (
        SELECT provider_profile_ref AS "profileRef", provider_profile_version AS "profileVersion",
               profile_version_ref AS "profileVersionRef", configuration_digest AS "configurationDigest",
               target_schema_digest AS "schemaDigest", destination_classification AS "classification",
               maximum_input_bytes AS "maximumInputBytes", maximum_output_bytes AS "maximumOutputBytes",
               maximum_attempts AS "maximumAttempts", maximum_cost_units AS "maximumCostUnits",
               maximum_duration_ms AS "maximumDurationMs"
          FROM media_transcode_profile_approvals a
         WHERE profile_id={transcode.sql_text(facts['profileId'])}
           AND profile_version={transcode.sql_text(facts['profileVersion'])}
           AND destination_ref={transcode.sql_text(facts['destinationRef'])}
           AND approval_state='APPROVED' AND qualification_state='QUALIFIED' AND destination_state='APPROVED'
           AND approved_at<=now() AND valid_from<=now() AND valid_until>now()
           AND NOT EXISTS (SELECT 1 FROM media_transcode_profile_approval_events e
                            WHERE e.decision_ref=a.decision_ref AND e.event_kind='REVOKED')
         LIMIT 2) candidate"""
    rows = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    expected = {**request["profile"], **request["resourceBudget"], **request["deadline"],
                "schemaDigest": facts["schemaDigest"], "classification": "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION"}
    if rows != [expected] or facts["schemaDigest"] != transcode.target_schema():
        raise stack.StackError("no unique current approval for the exact transcode profile, schema and private destination")


def require_admitted_source(facts, token, call=transcode.media_call):
    """Check the actual runtime lookup and current exact rights before changing limits."""
    artifact = call(token, "/api/v1/artifacts/" + facts["artifactId"])
    if any(artifact.get(k) != facts[k] for k in ("tenantId", "principalId", "artifactId", "sha256")):
        raise stack.StackError("capacity source metadata differs")
    rights = call(token, "/dev/v1/rights/artifacts/" + facts["artifactId"] + "/versions/"
                  + facts["artifactVersionId"] + "/attestations")
    if (rights.get("processingAdmissionByPurpose", {}).get("media.deliver.transcode", {}).get("verdict") != "ADMITTED"
            or not any(a.get("origin") == "VERIFIED_LICENSE" and a.get("contentSha256") == facts["sha256"]
                       and a.get("artifactId") == facts["artifactId"]
                       and a.get("artifactVersionId") == facts["artifactVersionId"]
                       and a.get("licenseProvenance", {}).get("catalogEntryId") == facts["licenseCatalogEntryId"]
                       for a in rights.get("attestations", []))):
        raise stack.StackError("capacity source rights are not currently admitted")


def verify_drained_run(state, shared, target, facts):
    """Verify a fully cancelled run without treating an incomplete measurement as passing."""
    report = stack._load_json(state / "capacity-profile-result.json")
    count = report.get("submitted")
    run_id = report.get("runId")
    if run_id is not None and (not isinstance(run_id, str) or not re.fullmatch(r"[0-9a-f]{32}", run_id)):
        raise stack.StackError("invalid capacity run identity")
    if (not target.get("targetBindingRef") or facts.get("targetBindingRef") != target["targetBindingRef"]
            or report.get("schema") != "media.dev.capacity-profile.v1" or report.get("scope") != "DEV_ONLY_CONTROL_PLANE"
            or report.get("targetRestored") is not True or report.get("cancelRoleRestored") is not True
            or report.get("unknownRequestIds") != [] or report.get("unresolvedJobIds") != []
            or report.get("externalWork") != {"state": "EXCLUDED_BY_INSTALLED_HOLD", "intervals": []}
            or type(count) is not int or not 1 <= count <= MAX_SUBMISSIONS):
        raise stack.StackError("previous capacity run lacks a complete restoration and hold record")

    # Parallel lanes interleave. Each request must follow the entire durable protocol.
    steps = ("SUBMITTING", "ACKNOWLEDGED", "CANCEL_SUBMITTING", "CANCELLED")
    progress, jobs, versions = {}, {}, {}
    prefix = None
    for event in _journal_events(state):
        request = event.get("requestId", "")
        step = progress.get(request, 0)
        if step == len(steps) or event.get("state") != steps[step]:
            raise stack.StackError("invalid capacity journal transition")
        if step == 0:
            if not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", request):
                raise stack.StackError("invalid capacity journal request")
            prefix = prefix or request.rsplit("-", 1)[0]
            if run_id is not None and prefix != "pxd296-" + run_id:
                raise stack.StackError("capacity journal does not bind the reported run")
            expected = transcode.transcode_request(facts, request)
            if (len(progress) >= count or request != f"{prefix}-{len(progress) + 1}"
                    or event.get("requestDigest") != transcode.digest(transcode.canonical(expected))):
                raise stack.StackError("capacity journal does not bind the original run and source")
        else:
            job, fingerprint = event.get("jobId", ""), event.get("requestFingerprint", "")
            if (not ID.fullmatch(job) or not re.fullmatch(r"sha256:[0-9a-f]{64}", fingerprint)
                    or jobs.setdefault(request, (job, fingerprint)) != (job, fingerprint)):
                raise stack.StackError("capacity journal receipt identity changed")
            if step == 2:
                cancel = event.get("cancellation") or {}
                version = cancel.get("expectedJobVersion")
                if (cancel.get("requestId") != "pxd296-cancel-" + job
                        or type(version) is not int or not 1 <= version < 2**53):
                    raise stack.StackError("capacity journal cancellation differs")
                versions[request] = version
        progress[request] = step + 1
    if len(progress) != count or any(step != len(steps) for step in progress.values()):
        raise stack.StackError("capacity journal is incomplete")

    # One snapshot for the entire run. A held provider has an operation and receipt
    # before it is cancelled, unlike the separate pre-dispatch recovery protocol.
    query = f"""SELECT coalesce(json_agg(r), '[]'::json) FROM (
        SELECT j.request_id AS request, j.job_id AS job, j.request_fingerprint AS fingerprint,
               j.status, j.version, j.result_json::jsonb->'cancellationRequest' AS cancel,
               a.state, a.provider_operation_id AS operation, a.provider_receipt_id AS receipt
        FROM media_processing_jobs j JOIN media_processing_attempts a
          ON a.tenant_id=j.tenant_id AND a.job_id=j.job_id
        WHERE j.tenant_id={transcode.sql_text(facts["tenantId"])}
          AND j.principal_id={transcode.sql_text(facts["principalId"])}
          AND j.workspace_id={transcode.sql_text(facts["workspaceId"])}
          AND j.artifact_id={transcode.sql_text(facts["artifactId"])} AND j.job_type='TRANSCODE'
          AND j.expected_artifact_version={transcode.sql_text("sha256:" + facts["sha256"])}
          AND j.request_id LIKE '{prefix}-%' AND a.request_id=j.request_id
          AND j.request_fingerprint='sha256:' || a.request_fingerprint AND a.attempt_number=1
          AND j.lease_owner IS NULL AND j.lease_expires_at IS NULL
          AND NOT a.outputs_recorded
          AND (SELECT count(*) FROM media_processing_lifecycle_outbox e
               WHERE e.tenant_id=j.tenant_id AND e.aggregate_type='processing-job'
                 AND e.aggregate_id=j.job_id AND e.aggregate_version=j.version
                 AND e.event_type='media.job.cancelled') = 1
          AND NOT EXISTS (SELECT FROM media_processing_attempts b WHERE b.tenant_id=j.tenant_id
                          AND b.job_id=j.job_id AND b.attempt_number<>1)
          AND NOT EXISTS (SELECT FROM media_processing_attempt_outputs o
                          WHERE o.tenant_id=j.tenant_id AND o.job_id=j.job_id)
        LIMIT {count + 1}) r"""
    rows = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    if (not isinstance(rows, list) or len(rows) != count
            or {r.get("request") for r in rows} != set(progress)):
        raise stack.StackError("capacity job readback is incomplete or ambiguous")
    for row in rows:
        request = row["request"]
        job, fingerprint = jobs[request]
        operation = f"local-ffmpeg-transcode:{job}:1"
        receipt = hashlib.sha256((operation + ":" + fingerprint[7:]).encode()).hexdigest()
        if (row.get("job") != job or row.get("fingerprint") != fingerprint or row.get("operation") != operation
                or row.get("receipt") != receipt or row.get("state") != "NO_EFFECT_PROVEN"):
            raise stack.StackError("capacity provider readback differs from the held attempt")
        try:
            Backend.require_terminal_cancellation(
                {"status": row.get("status"), "version": row.get("version"), "result": {"cancellationRequest": row.get("cancel")}},
                {"requestId": "pxd296-cancel-" + job, "expectedJobVersion": versions[request]})
        except RuntimeError as error:
            raise stack.StackError("capacity cancellation readback differs") from error
    return prefix


def verify_unstarted_run(state, shared, target, facts):
    """Preserve a provisioning failure only when neither the journal nor the database saw work."""
    journal = state / "capacity-profile-journal.jsonl"
    result = state / "capacity-profile-result.json"
    report = stack._load_json(result)
    created = journal.stat().st_mtime_ns
    if (not target.get("targetBindingRef") or facts.get("targetBindingRef") != target["targetBindingRef"]
            or report.get("schema") != "media.dev.capacity-profile.v1" or report.get("scope") != "DEV_ONLY_CONTROL_PLANE"
            or report.get("deploymentPolicySha256") != require_policy_snapshot(state)[1]
            or report.get("qualified") is not False or report.get("tiers") != []
            or type(report.get("submitted")) is not int or report["submitted"] != 0
            or report.get("unknownRequestIds") != [] or report.get("unresolvedJobIds") != []
            or report.get("targetRestored") is not True or report.get("cancelRoleRestored") is not True
            or report.get("externalWork") != {"state": "NOT_MEASURED", "intervals": None}
            or not 0 < created <= result.stat().st_mtime_ns <= time.time_ns()
            or next(_journal_events(state), None) is not None or journal.stat().st_size != 0):
        raise stack.StackError("empty capacity journal lacks a restored zero-submission result")
    # The journal is opened exclusively before provisioning. Older reports have no
    # run identifier, so also exclude every capacity job since before its creation.
    since = created // 1_000_000 - 60_000
    run = report.get("runId")
    if "runId" in report and (not isinstance(run, str) or not re.fullmatch(r"[0-9a-f]{32}", run)):
        raise stack.StackError("invalid unstarted capacity run identity")
    same_run = f" OR request_id LIKE 'pxd296-{run}-%'" if run else ""
    query = f"""SELECT count(*) FROM media_processing_jobs
                 WHERE status IN ('ACCEPTED','RUNNING')
                    OR (request_id LIKE 'pxd296-%' AND created_at >= {since}){same_run}"""
    if stack._psql(state, shared, target["mediaDatabase"], query).decode().strip() != "0":
        raise stack.StackError("empty capacity journal conflicts with durable work")
    return "unstarted-" + (run or str(created))


def archive_recovered_journal(state, target, facts, shared=None):
    """Retain a fenced, read-only reconciled run before starting a fresh one."""
    journal = state / "capacity-profile-journal.jsonl"
    if not journal.exists():
        return
    prior = inspect_journal(state)
    unknown = prior["unknownSubmissions"]
    jobs = prior["unresolvedJobs"]
    rejected = prior["rejectedSubmissions"]
    if journal.stat().st_size == 0 and shared is not None:
        request = verify_unstarted_run(state, shared, target, facts)
    elif not unknown and not jobs and not rejected and not prior["notSentSubmissions"] and shared is not None:
        request = verify_drained_run(state, shared, target, facts)
    elif not unknown and not jobs and len(rejected) == 1 and not prior["notSentSubmissions"] and shared is not None:
        request, digest = next(iter(rejected.items()))
        report = stack._load_json(state / "capacity-profile-result.json")
        if (report.get("targetRestored") is not True or facts.get("targetBindingRef") != target.get("targetBindingRef")
                or not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", request)
                or digest != transcode.digest(transcode.canonical(transcode.transcode_request(facts, request)))):
            raise stack.StackError("previous rejected capacity request does not bind the restored target")
        query = ("SELECT count(*) FROM media_processing_jobs WHERE tenant_id=" + transcode.sql_text(facts["tenantId"])
                 + " AND principal_id=" + transcode.sql_text(facts["principalId"])
                 + " AND request_id=" + transcode.sql_text(request) + ";")
        if stack._psql(state, shared, target["mediaDatabase"], query).decode().strip() != "0":
            raise stack.StackError("previous rejected capacity request has a durable job")
    elif not unknown and not jobs and prior["notSentSubmissions"]:
        not_sent = prior["notSentSubmissions"]
        report = stack._load_json(state / "capacity-profile-result.json")
        if (report.get("targetRestored") is not True or facts.get("targetBindingRef") != target.get("targetBindingRef")
                or any(not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", r)
                       or d != transcode.digest(transcode.canonical(transcode.transcode_request(facts, r)))
                       for r, d in not_sent.items())):
            raise stack.StackError("previous unsent capacity requests do not bind the restored target")
        request = sorted(not_sent)[0]
    elif not unknown and len(jobs) == 1 and shared is not None:
        job, record = next(iter(jobs.items()))
        if not ID.fullmatch(job) or not ID.fullmatch(record.get("requestId", "")):
            raise stack.StackError("previous capacity job identity is invalid")
        proof = stack._load_json(state / ("capacity-profile-recovery-" + job + ".json"))
        if (proof.get("targetBindingRef") != target["targetBindingRef"] or proof.get("jobId") != job
                or proof.get("requestId") != record["requestId"]
                or proof.get("requestFingerprint") != record["requestFingerprint"]
                or proof.get("outcome") != "RUNTIME_JOB_UNKNOWN_PROVIDER_SPOOL_ABSENT_AFTER_FENCE"
                or proof.get("targetRestored") is not True or proof.get("redispatched") is not False):
            raise stack.StackError("previous capacity job recovery does not bind the original job")
        query = f"""SELECT json_build_object('status',j.status,'request',j.request_id,
          'fingerprint',j.request_fingerprint,'owner',j.principal_id,'source',j.artifact_id,
          'attemptState',a.state,'operation',a.provider_operation_id)
          FROM media_processing_jobs j JOIN media_processing_attempts a USING(tenant_id,job_id)
          WHERE j.tenant_id='media-local' AND j.job_id={transcode.sql_text(job)};"""
        observed = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
        if (observed.get("status") != "OUTCOME_UNKNOWN" or observed.get("attemptState") != "OUTCOME_UNKNOWN"
                or observed.get("request") != record["requestId"]
                or observed.get("fingerprint") != record["requestFingerprint"]
                or observed.get("owner") != facts["principalId"] or observed.get("source") != facts["artifactId"]
                or not observed.get("operation")):
            raise stack.StackError("previous capacity job readback differs")
        spool = state / "transcode-spool" / hashlib.sha256(observed["operation"].encode()).hexdigest()[:40]
        if spool.exists() or spool.is_symlink():
            raise stack.StackError("previous capacity provider spool is present")
        request = job
    elif len(unknown) == 1 and not jobs:
        request, digest = next(iter(unknown.items()))
        if not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", request):
            raise stack.StackError("previous capacity request identity is invalid")
        proof = stack._load_json(state / ("capacity-profile-recovery-" + request + ".json"))
        if (proof.get("targetBindingRef") != target["targetBindingRef"] or proof.get("requestId") != request
                or proof.get("requestDigest") != digest
                or digest != transcode.digest(transcode.canonical(transcode.transcode_request(facts, request)))
                or proof.get("targetRestored") is not True):
            raise stack.StackError("previous capacity recovery does not bind the original request")
        if proof.get("outcome") == "NO_DURABLE_ADMISSION_AFTER_MEDIA_FENCE":
            if proof.get("readback") != {"matches": 0, "attempts": 0, "delegations": 0}:
                raise stack.StackError("previous capacity absence proof differs")
        elif proof.get("outcome") == "DURABLE_ADMISSION_CANCELLED_AFTER_MEDIA_FENCE" and shared is not None:
            job = proof.get("jobId", "")
            cancellation = proof.get("cancellation", {}).get("requestId")
            if (not ID.fullmatch(job) or not isinstance(cancellation, str) or not ID.fullmatch(cancellation)
                    or proof.get("cancellationRequestId") != cancellation or proof.get("redispatched") is not False
                    or proof.get("readback") != {"status": "CANCELLED", "attemptState": "NO_EFFECT_PROVEN",
                                                 "attempts": 1, "outputs": 0}):
                raise stack.StackError("previous capacity cancellation proof is invalid")
            query = f"""SELECT json_build_object('status',j.status,'request',j.request_id,
              'fingerprint',j.request_fingerprint,'owner',j.principal_id,'source',j.artifact_id,
              'cancel',j.result_json::jsonb->'cancellationRequest',
              'attempts',(SELECT count(*) FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),
              'attemptState',(SELECT a.state FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id AND a.attempt_number=1),
              'marked',(SELECT a.transcode_effect_started IS NOT NULL OR a.provider_operation_id IS NOT NULL OR a.provider_receipt_id IS NOT NULL OR a.outputs_recorded FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id AND a.attempt_number=1),
              'outputs',(SELECT count(*) FROM media_processing_attempt_outputs o WHERE o.tenant_id=j.tenant_id AND o.job_id=j.job_id))
              FROM media_processing_jobs j WHERE j.tenant_id={transcode.sql_text(facts['tenantId'])}
              AND j.job_id={transcode.sql_text(job)};"""
            observed = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
            cancel = observed.get("cancel") or {}
            if (observed.get("status") != "CANCELLED" or observed.get("request") != request
                    or observed.get("fingerprint") != proof.get("requestFingerprint")
                    or observed.get("owner") != facts["principalId"] or observed.get("source") != facts["artifactId"]
                    or observed.get("attempts") != 1 or observed.get("attemptState") != "NO_EFFECT_PROVEN"
                    or observed.get("marked") is not False or observed.get("outputs") != 0
                    or cancel.get("requestId") != cancellation or cancel.get("providerOutcome") != "NO_DISPATCH_PROVEN"):
                raise stack.StackError("previous capacity cancellation readback differs")
        else:
            raise stack.StackError("previous capacity recovery requires bound readback")
    else:
        raise stack.StackError("previous capacity journal requires reconciliation")
    records = (journal, state / "capacity-profile-result.json")
    for path in records:
        if not path.exists() or path.is_symlink() or path.stat().st_mode & 0o077:
            raise stack.StackError("previous capacity records are unsafe")
        archive = path.with_name(path.name + ".recovered-" + request)
        if archive.exists():
            if not os.path.samefile(path, archive):
                raise stack.StackError("capacity archive conflicts with an existing record")
        else:
            os.link(path, archive, follow_symlinks=False)
    for path in records:
        path.unlink()


def require_installed_hold(container, state):
    """Bind the running Compose mount to the installed launcher containing the hold."""
    mounts = json.loads(stack._run(["docker", "inspect", "--format", "{{json .Mounts}}", container],
                                  timeout=20).stdout)
    selected = stack._runtime_selection_path(state)
    expected = (selected / "launcher" if selected else
                stack.MEDIA_ROOT / "launcher/build/install/launcher").resolve()
    required = {"/opt/media": expected}
    if selected:
        required.update({
            "/run/media/verified-source-license-catalog.json": selected / "catalog.json",
            "/run/media/license-evidence": selected / "evidence",
        })
    for destination, source in required.items():
        matches = [m for m in mounts if m.get("Destination") == destination]
        if (len(matches) != 1 or not matches[0].get("Source")
                or Path(matches[0]["Source"]).resolve() != source.resolve()
                or matches[0].get("RW") is not False):
            raise stack.StackError("the Media runtime mounts differ from the selected installed target")
    helper = "com/ghatana/media/launcher/MediaDevTranscodeQualificationHold.class"
    provider = "com/ghatana/media/launcher/MediaDevFfmpegTranscodeProvider.class"
    matches = []
    for jar in (expected / "lib").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            names = set(archive.namelist())
            if helper in names and provider in names:
                matches.append(b"MediaDevTranscodeQualificationHold" in archive.read(provider))
    if matches != [True]:
        raise stack.StackError("the installed launcher does not contain the exact qualification hold")


class Token:
    def __init__(self, state, binding, initial):
        self.state, self.binding, self.value = state, binding, initial
        self.until = time.monotonic() + 120
        self.lock = threading.Lock()
        self.roles = set(stack._decode_jwt_claims(initial).get("realm_access", {}).get("roles", []))

    def __call__(self):
        with self.lock:
            if time.monotonic() >= self.until:
                secret = stack._read_private(self.state / "secrets/transcode-submitter-client-secret", max_bytes=4096).decode().strip()
                response = transcode.request_json(f"{stack.KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
                    {"grant_type": "client_credentials", "client_id": self.binding["clientId"], "client_secret": secret},
                    {"Content-Type": "application/x-www-form-urlencoded"})
                token = response.get("access_token", "")
                claims = stack._decode_jwt_claims(token)
                if (claims.get("sub") != self.binding["subject"] or claims.get("azp") != self.binding["clientId"]
                        or claims.get("iss") != stack.ISSUER or claims.get("tenant_id") != "media-local"
                        or claims.get("tenantId") != "media-local" or claims.get("typ") != "Bearer"
                        or claims.get("purpose") != "workspace-membership"
                        or set(claims.get("realm_access", {}).get("roles", [])) != self.roles
                        or claims.get("aud") not in (stack.AUDIENCE, [stack.AUDIENCE])
                        or not isinstance(claims.get("exp"), int) or claims["exp"] <= time.time() + 30
                        or not isinstance(claims.get("iat"), int) or not 0 < claims["exp"] - claims["iat"] <= 300):
                    raise stack.StackError("refreshed capacity identity differs")
                self.value, self.until = token, time.monotonic() + 120
            return self.value


def measure_status(state, shared):
    """Measure only the read side of a recovered target. Never creates or cancels jobs."""
    stack._check_execution_target(state, shared)
    target = stack._load_json(state / "target.json")
    facts = stack._load_json(state / "transcode-source.json")
    if facts.get("targetBindingRef") != target.get("targetBindingRef") or facts.get("tenantId") != "media-local":
        raise stack.StackError("exact bound transcode source required")
    pending = inspect_journal(state)
    if len(pending["unknownSubmissions"]) != 1 or pending["unresolvedJobs"]:
        raise stack.StackError("one recovered original capacity request is required")
    request_id, digest = next(iter(pending["unknownSubmissions"].items()))
    if not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", request_id):
        raise stack.StackError("invalid original capacity request")
    proof = stack._load_json(state / ("capacity-profile-recovery-" + request_id + ".json"))
    if (proof.get("targetBindingRef") != target["targetBindingRef"] or proof.get("requestId") != request_id
            or proof.get("requestDigest") != digest or proof.get("targetRestored") is not True
            or proof.get("redispatched") is not False
            or not ID.fullmatch(proof.get("jobId", ""))
            or proof.get("outcome") != "DURABLE_ADMISSION_CANCELLED_AFTER_MEDIA_FENCE"
            or proof.get("readback") != {"status": "CANCELLED", "attemptState": "NO_EFFECT_PROVEN",
                                        "attempts": 1, "outputs": 0}):
        raise stack.StackError("original capacity recovery proof differs")
    observation = inspect_submission(state, shared, request_id)
    job = recovery_job_readback(state, shared, target, facts, proof.get("jobId", ""))
    require_recovery_binding(observation, job, facts, proof["jobId"], request_id)
    cancellation = job.get("cancel") or {}
    if (job.get("status") != "CANCELLED" or job["attempts"][0].get("state") != "NO_EFFECT_PROVEN"
            or observation.get("requestFingerprint") != proof.get("requestFingerprint")
            or cancellation.get("requestId") != proof.get("cancellationRequestId")
            or cancellation.get("providerOutcome") != "NO_DISPATCH_PROVEN"):
        raise stack.StackError("recovered original job is not durably fenced")
    require_idle(state, shared, target)
    binding = stack._load_json(state / "secrets/transcode-submitter-binding.json")
    roles = set(transcode.DESTINATION_ROLES) | {"media:job:create", "media:job:read", "media:job:reconcile"}
    if (binding.get("targetBindingRef") != target["targetBindingRef"] or binding.get("principal") != facts["principalId"]
            or binding.get("workspaceId") != facts["workspaceId"] or faults.source_media_roles(state, binding) != roles):
        raise stack.StackError("capacity read identity differs")
    token = recovery_token(state, binding, roles)
    transcode.media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    require_admitted_source(facts, token)
    client = LocalHttpClient()
    backend = Backend(facts, Token(state, binding, token), None, None, client)
    original = {"jobId": proof["jobId"], "requestId": request_id,
                "requestFingerprint": proof["requestFingerprint"]}
    try:
        rows = []
        for _ in range(REPETITIONS):
            warmup = run_status_window(backend, original, WARMUP, RATE)
            measured = run_status_window(backend, original, MEASURED, RATE)
            rows.append({"warmup": warmup, "measured": measured})
        return {"scope": "DEV_ONLY_STATUS_READS", "qualified": False, "rate": RATE, "repetitions": rows,
                "reason": "admission, offered job concurrency and resource limits were not measured"}
    finally:
        client.close()


def require_policy_snapshot(state):
    """Require the deployment-owned policy before changing the measured target."""
    snapshot = stack._owner_policy_snapshot_configuration(stack._env_values(state))
    if snapshot is None:
        raise stack.StackError("an existing owner-provided deployment policy snapshot is required")
    return snapshot


def require_installed_policy(state, container, policy):
    """Check the mounted bytes, including an old bind mount left after atomic replacement."""
    if require_policy_snapshot(state) != policy:
        raise stack.StackError("capacity deployment policy changed")
    destination = stack.OWNER_POLICY_CONTAINER_PATH
    mounts = json.loads(stack._run(["docker", "inspect", "--format", "{{json .Mounts}}", container],
                                  timeout=20).stdout)
    selected = [row for row in mounts if row.get("Destination") == destination]
    if (len(selected) != 1 or selected[0].get("RW") is not False or selected[0].get("Type") != "bind"
            or selected[0].get("Source") != policy[0]):
        raise stack.StackError("capacity requires the selected read-only deployment policy mount")
    mounted = stack._run(["docker", "exec", container, "sha256sum", destination], timeout=20, check=False)
    if mounted.returncode or mounted.stdout.decode().split() != [policy[1], destination]:
        raise stack.StackError("capacity deployment policy readback differs")


def require_source_binding(state, target):
    facts = stack._load_json(state / "transcode-source.json")
    if (facts.get("targetBindingRef") != target["targetBindingRef"] or facts.get("tenantId") != "media-local"
            or not re.fullmatch(r"[0-9a-f]{64}", facts.get("sha256", ""))):
        raise stack.StackError("exact bound transcode source required")
    return facts


def preflight(state, shared):
    """Inspect the read-only prerequisites for a full run without provisioning or dispatching."""
    checks = {}

    def check(name, operation):
        try:
            value = operation()
            checks[name] = "PASS"
            return value
        except (stack.StackError, OSError, ValueError, KeyError, TypeError):
            checks[name] = "FAIL"
            return None

    def require_value(value, message):
        if value is None or value is False:
            raise stack.StackError(message)
        return value

    def binding():
        stack._check_execution_target(state, shared)
        target = stack._load_json(state / "target.json")
        require_isolated_target(target)
        return target

    target = check("targetBinding", binding)
    if target is None:
        return {"checks": checks, "preliminaryChecksPassed": False, "qualified": False}
    check("hostResourcesAndImages", lambda: require_host_capacity(target["reusedImages"]))
    installed = check("installedDispatch", lambda: stack._verify_installed_dispatch(state, shared))
    policy = check("ownerPolicy", lambda: require_policy_snapshot(state))
    facts = check("sourceBinding", lambda: require_source_binding(state, target))
    # The allowlist is needed for source-rights provisioning, not for every existing grant.
    check("sourceRightsProvisioningAllowlist", lambda: require_value(
        stack._source_rights_allowlist_configuration(stack._env_values(state), target), "allowlist not configured"))
    if installed:
        check("installedHold", lambda: require_installed_hold(installed["media"], state))
        check("poolTelemetry", lambda: require_value(pool_snapshot(installed["media"]), "telemetry unavailable"))
        if policy:
            check("installedPolicy", lambda: require_installed_policy(state, installed["media"], policy))
        else:
            checks["installedPolicy"] = "NOT_CHECKED"
        check("idleJobs", lambda: require_idle(state, shared, target))
        if facts:
            check("currentProfileApproval", lambda: require_current_profile(state, shared, target, facts))
        else:
            checks["currentProfileApproval"] = "NOT_CHECKED"
    else:
        for name in ("installedHold", "poolTelemetry", "installedPolicy", "idleJobs", "currentProfileApproval"):
            checks[name] = "NOT_CHECKED"
    required = {name: status for name, status in checks.items() if name != "sourceRightsProvisioningAllowlist"}
    return {"checks": checks, "preliminaryChecksPassed": all(status == "PASS" for status in required.values()),
            "qualified": False}


def execute(state, shared):
    stack._check_execution_target(state, shared)
    target = stack._load_json(state / "target.json")
    require_isolated_target(target)
    policy = require_policy_snapshot(state)
    require_host_capacity(target["reusedImages"])
    installed = stack._verify_installed_dispatch(state, shared)
    require_installed_hold(installed["media"], state)
    require_installed_policy(state, installed["media"], policy)
    # Missing checkout histograms make every tier unqualifiable. Detect an old
    # installation before taking cancellation access or replacing the service.
    # The in-tier snapshots below still bind deltas to each new container.
    if pool_snapshot(installed["media"]) is None:
        raise stack.StackError("required PostgreSQL pool telemetry unavailable on the installed launcher")
    facts = require_source_binding(state, target)
    require_current_profile(state, shared, target, facts)
    spool = state / "transcode-spool"
    if (spool.is_symlink() or not spool.is_dir() or spool.stat().st_uid != os.getuid()
            or spool.stat().st_mode & 0o077):
        raise stack.StackError("private transcode spool required")
    gate = spool / "fault-gates"
    gate.mkdir(mode=0o700, exist_ok=True)
    if gate.is_symlink() or not gate.is_dir() or gate.stat().st_uid != os.getuid() or gate.stat().st_mode & 0o077:
        raise stack.StackError("private transcode gate directory required")
    legacy_hold = gate / ("hold-before-effect-" + facts["sha256"][:16])
    if legacy_hold.exists() or any(gate.glob("qualification-*")):
        raise stack.StackError("a transcode gate or qualification is already active")
    if shutil.disk_usage(state).free < MAX_JOURNAL_BYTES * 2:
        raise stack.StackError("insufficient private journal capacity")
    # Do not interrupt other journeys when changing the isolated Media container.
    require_idle(state, shared, target)
    # Resolve and read back the base identity before granting the temporary role.
    binding, initial = transcode.destination_identity(state, shared, source=True)
    base_roles = set(transcode.DESTINATION_ROLES) | {"media:job:create", "media:job:read", "media:job:reconcile"}
    if (binding.get("targetBindingRef") != target["targetBindingRef"] or binding["principal"] != facts["principalId"]
            or binding["workspaceId"] != facts["workspaceId"] or faults.source_media_roles(state, binding) != base_roles):
        raise stack.StackError("capacity source identity differs")
    require_admitted_source(facts, initial)
    archive_recovered_journal(state, target, facts, shared)
    report = None
    try:
        # Set the fence before the call. A lost grant response may still have applied.
        faults.cancel_role(state, binding, True)
        if faults.source_media_roles(state, binding) != base_roles | {"media:job:cancel"}:
            raise stack.StackError("temporary cancellation role readback differs")
        cancel_binding, cancel_token = transcode.destination_identity(state, shared, source=True, cancel=True)
        if cancel_binding != binding:
            raise stack.StackError("capacity cancellation identity changed")
        report = _execute_profile(state, shared, target, facts, gate, legacy_hold, binding, policy, cancel_token)
    finally:
        # Revoke even if the grant or its readback failed. Never repair the base roles here.
        cleanup_ok = True
        try:
            faults.cancel_role(state, binding, False)
        except Exception:
            cleanup_ok = False
        try:
            cleanup_ok = faults.source_media_roles(state, binding) == base_roles and cleanup_ok
        except Exception:
            cleanup_ok = False
        if report is not None:
            report["cancelRoleRestored"] = cleanup_ok
            if not cleanup_ok:
                report["qualified"] = False
                report["reason"] = "temporary cancellation role cleanup could not be verified"
            stack._write_private(state / "capacity-profile-result.json", json.dumps(report, sort_keys=True) + "\n")
        if not cleanup_ok:
            raise stack.StackError("temporary cancellation role cleanup could not be verified")
    return report


def _execute_profile(state, shared, target, facts, gate, legacy_hold, binding, policy, initial):
    transcode.media_call(initial, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
    journal = Journal(state / "capacity-profile-journal.jsonl")
    client = LocalHttpClient()
    backend = Backend(facts, Token(state, binding, initial), gate, journal, client)
    report = {"schema": "media.dev.capacity-profile.v1", "scope": "DEV_ONLY_CONTROL_PLANE", "qualified": False,
              "runId": backend.run,
              "deploymentPolicySha256": policy[1],
              "schedule": {"rate": RATE, "warmups": WARMUP, "measured": MEASURED, "repetitions": REPETITIONS},
              "externalWork": {"state": "NOT_MEASURED", "intervals": None},
              "connectionPoolWait": {"state": "NOT_MEASURED"},
              "tiers": []}
    can_restore = False
    resources = None
    postgres = None
    pool_tiers_measured = 0
    targets_passed = True
    incomplete_warmup = False
    created_hold = False
    provision_attempted = False
    try:
        stack._write_private(legacy_hold, "hold\n", exclusive=True)
        created_hold = True
        for tier in PROFILES:
            require_idle(state, shared, target)
            provision_attempted = True
            limits = provision(state, shared, tier, facts["sha256"], policy)
            container = stack._verify_installed_dispatch(state, shared)["media"]
            require_installed_policy(state, container, policy)
            require_current_profile(state, shared, target, facts)
            # Workspace selection is a runtime authority and must be re-established
            # against the newly recreated Media instance before any submission.
            transcode.media_call(backend.token(), "/api/v1/workspace-context", "PUT",
                                 {"workspaceId": binding["workspaceId"]}, 204)
            require_admitted_source(facts, backend.token())
            pool_before = pool_snapshot(container)
            admission_before = admission_snapshot(container)
            source_before = metrics_snapshot(container, parse_source_metrics)
            resources = Resources(container)
            resources.start()
            postgres = PostgresDiagnostics(state, shared, target["mediaDatabase"])
            postgres.start()
            # The legacy gate also prevents effects if an older launcher is installed.
            with futures.ThreadPoolExecutor(max_workers=16) as pool:
                seeded = list(pool.map(lambda _: backend.submit()[0], range(tier)))
            client.close()
            lanes = seeded
            backend.verify_lanes(lanes)
            client.close()
            for repetition in range(1, REPETITIONS + 1):
                warm = run_window(backend, lanes, WARMUP, RATE)
                client.close()
                row = {"tier": tier, "repetition": repetition, "limits": limits, "warmup": warm}
                report["tiers"].append(row)
                if backend.halted.is_set() or not window_complete(warm, WARMUP):
                    # Later arrivals cannot repair a missed mandatory warmup. Drain
                    # existing work through the normal fences without adding jobs.
                    row["stoppedAfter"] = "INCOMPLETE_WARMUP"
                    incomplete_warmup = True
                    targets_passed = False
                    break
                backend.verify_lanes(lanes)
                client.close()
                measured = run_window(backend, lanes, MEASURED, RATE)
                client.close()
                row["measured"] = measured
                if not backend.halted.is_set():
                    backend.verify_lanes(lanes)
                    client.close()
                    row["heldJobsReadback"] = len(lanes)
                if (not window_complete(measured, MEASURED)
                        or measured["status"]["p95Ms"] > 300 or measured["admission"]["p95Ms"] > 500):
                    targets_passed = False
                if backend.halted.is_set():
                    break
            for job in list(backend.owned.values()):
                backend.cancel(job)
            readings = resources.finish(tier)
            resources = None
            database_readings = postgres.finish()
            postgres = None
            # Keep Docker inspections outside the sampled resource interval.
            require_installed_policy(state, container, policy)
            pool_readings = pool_delta(pool_before, pool_snapshot(container))
            admission_readings = admission_delta(admission_before, admission_snapshot(container))
            source_readings = stage_delta(source_before, metrics_snapshot(container, parse_source_metrics), SOURCE_STAGES)
            if pool_readings["state"] == "MEASURED":
                pool_tiers_measured += 1
            else:
                targets_passed = False
            for row in report["tiers"]:
                if row["tier"] == tier:
                    row["resources"] = readings
                    row["postgresql"] = database_readings
                    row["connectionPoolWait"] = pool_readings
                    row["admissionStages"] = admission_readings
                    row["sourceAuthorizationStages"] = source_readings
            if readings.get("state") != "MEASURED" or not readings.get("withinLimits"):
                targets_passed = False
            if database_readings.get("state") != "MEASURED":
                targets_passed = False
            if backend.halted.is_set() or incomplete_warmup:
                break
        can_restore = not backend.unknown and not backend.owned
        if pool_tiers_measured == len(PROFILES):
            report["connectionPoolWait"] = {"state": "MEASURED", "scope": "PER_TIER"}
        if can_restore:
            report["externalWork"] = {"state": "EXCLUDED_BY_INSTALLED_HOLD", "intervals": []}
        report["qualified"] = can_restore and targets_passed and not backend.halted.is_set() and len(report["tiers"]) == 9
        if incomplete_warmup:
            report["reason"] = "mandatory warmup incomplete; remaining arrivals were not dispatched"
        elif not report["qualified"]:
            report["reason"] = "schedule, latency, resource, or finality requirements were not met"
    except Exception:
        report["reason"] = "execution incomplete; inspect original journal before any retry"
        backend.halted.set()
        for job in list(backend.owned.values()):
            try:
                backend.cancel(job)
            except Exception:
                pass
        can_restore = not backend.unknown and not backend.owned
    finally:
        if resources is not None:
            resources.stop.set()
            resources.thread.join(25)
        if postgres is not None:
            postgres.close()
            for row in report["tiers"]:
                if row["tier"] == tier:
                    row["postgresql"] = {"state": "NOT_MEASURED"}
        report["unknownRequestIds"] = sorted(backend.unknown)
        report["unresolvedJobIds"] = sorted(backend.owned)
        if backend.failure is not None:
            report["failure"] = backend.failure
        report["submitted"] = backend.sequence
        journal.close()
        client.close()
        if can_restore:
            try:
                if provision_attempted:
                    require_idle(state, shared, target)
                    stack.recreate_media_target(state, shared)
                    restored = stack._verify_installed_dispatch(state, shared)["media"]
                    require_installed_policy(state, restored, policy)
                if created_hold:
                    legacy_hold.unlink(missing_ok=True)
                report["targetRestored"] = True
            except Exception:
                report["targetRestored"] = False
                report["qualified"] = False
                report["reason"] = "ordinary Media target restoration failed"
        else:
            report["targetRestored"] = False
    return report


def _journal_events(state):
    path = state / "capacity-profile-journal.jsonl"
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077 or info.st_size > MAX_JOURNAL_BYTES:
            raise stack.StackError("capacity journal is not private and bounded")
        with os.fdopen(fd, "rb", closefd=False) as stream:
            unused = False
            while line := stream.readline(JOURNAL_SLOT + 1):
                if len(line) > JOURNAL_SLOT or not line.endswith(b"\n"):
                    raise stack.StackError("capacity journal contains an incomplete or oversized event")
                # After an interruption only whole, untouched trailing slots
                # may remain. A hole or a torn record must never hide a request.
                if line == UNUSED_SLOT and stream.tell() % JOURNAL_SLOT == 0:
                    unused = True
                    continue
                if unused:
                    raise stack.StackError("capacity journal contains an interior gap")
                yield json.loads(line.decode("utf-8"))
    finally:
        os.close(fd)


def inspect_journal(state):
    """Read original identities only. Never redispatch an uncertain mutation."""
    unknown, jobs, not_sent, rejected = {}, {}, {}, {}
    for event in _journal_events(state):
        state_name, request = event.get("state"), event.get("requestId")
        if state_name == "SUBMITTING":
            unknown[request] = event.get("requestDigest")
        elif state_name == "REJECTED":
            digest = unknown.pop(request, None)
            if digest is not None:
                rejected[request] = digest
        elif state_name in ("ACKNOWLEDGED", "NOT_SENT"):
            unknown.pop(request, None)
        if state_name == "NOT_SENT":
            not_sent[request] = event.get("requestDigest")
        if state_name == "ACKNOWLEDGED":
            jobs[event["jobId"]] = {"requestId": request, "requestFingerprint": event["requestFingerprint"]}
        elif state_name == "CANCEL_SUBMITTING" and event["jobId"] in jobs:
            jobs[event["jobId"]]["cancellation"] = event["cancellation"]
        elif state_name == "CANCELLED":
            jobs.pop(event["jobId"], None)
    return {"unknownSubmissions": unknown, "unresolvedJobs": jobs, "notSentSubmissions": not_sent,
            "rejectedSubmissions": rejected, "mutationAttempted": False}


def inspect_submission(state, shared, request_id):
    """Observe one journaled request without dispatching, cancelling, or asserting a fence."""
    if not re.fullmatch(r"pxd296-[0-9a-f]{32}-[1-9][0-9]*", request_id):
        raise stack.StackError("invalid capacity request identity")
    pending = inspect_journal(state)["unknownSubmissions"]
    facts = stack._load_json(state / "transcode-source.json")
    target = stack._load_json(state / "target.json")
    request = transcode.transcode_request(facts, request_id)
    if (facts.get("targetBindingRef") != target.get("targetBindingRef")
            or pending.get(request_id) != transcode.digest(transcode.canonical(request))):
        raise stack.StackError("capacity request does not bind the original journal and target")
    stack._check_execution_target(state, shared)
    query = f"""SELECT coalesce(json_agg(record), '[]'::json) FROM (
      SELECT j.job_id AS "jobId",j.request_id AS "requestId",j.principal_id AS "principalId",
        j.artifact_id AS "artifactId",j.expected_artifact_version AS "sourceContentVersion",
        j.workspace_id AS "workspaceId",j.job_type AS "jobType",j.status,
        j.request_fingerprint AS "requestFingerprint",j.canonical_target_operation_ref AS "operationRef",
        j.canonical_target_operation_version AS "operationVersion",
        j.transcode_submission_snapshot::jsonb AS snapshot,
        coalesce((SELECT json_agg(json_build_object('number',a.attempt_number,'requestId',a.request_id,
          'fingerprint',a.request_fingerprint,'state',a.state,'reservation',a.transcode_reservation,
          'effectRecorded',a.transcode_effect_started IS NOT NULL OR a.provider_operation_id IS NOT NULL
            OR a.provider_receipt_id IS NOT NULL OR a.outputs_recorded) ORDER BY a.attempt_number)
          FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id), '[]'::json) AS attempts,
        (SELECT count(*) FROM media_job_workload_delegation_refs d WHERE d.tenant_id=j.tenant_id AND d.job_id=j.job_id) AS delegations,
        (SELECT count(*) FROM media_processing_attempt_outputs o WHERE o.tenant_id=j.tenant_id AND o.job_id=j.job_id) AS outputs
      FROM media_processing_jobs j WHERE j.tenant_id={transcode.sql_text(facts['tenantId'])}
        AND j.principal_id={transcode.sql_text(facts['principalId'])} AND j.request_id={transcode.sql_text(request_id)}
    ) record;"""
    rows = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    observation = {"requestId": request_id, "requestDigest": pending[request_id],
                   "outcome": "NOT_OBSERVED_UNFENCED", "mutationAttempted": False}
    if rows == []:
        return observation
    if not isinstance(rows, list) or len(rows) != 1:
        raise stack.StackError("capacity request readback is ambiguous")
    job = rows[0]
    snapshot = job.get("snapshot") or {}
    inputs = snapshot.get("inputs") or {}
    source = inputs.get("source") or {}
    expected_ref = request["typedInputs"][0]["payload"]["sourceRef"]
    fingerprint = job.get("requestFingerprint", "")
    attempts = job.get("attempts") or []
    expected_facts = {"profileConfigurationDigest": facts["configurationDigest"], **request["resourceBudget"]}
    if (not ID.fullmatch(job.get("jobId", "")) or not re.fullmatch(r"sha256:[0-9a-f]{64}", fingerprint)
            or job.get("requestId") != request_id or job.get("principalId") != facts["principalId"]
            or job.get("artifactId") != facts["artifactId"] or job.get("sourceContentVersion") != "sha256:" + facts["sha256"]
            or job.get("workspaceId") != facts["workspaceId"] or job.get("jobType") != "TRANSCODE"
            or job.get("operationRef") != request["targetOperationRef"] or job.get("operationVersion") != 1
            or snapshot.get("schemaVersion") != "media.transcode-submission-snapshot.v1"
            or snapshot.get("tenantId") != facts["tenantId"] or snapshot.get("principalId") != facts["principalId"]
            or snapshot.get("jobId") != job["jobId"] or snapshot.get("originalSubmitRequestId") != request_id
            or snapshot.get("originalSubmissionFingerprint") != fingerprint
            or snapshot.get("targetOperationRef") != request["targetOperationRef"]
            or snapshot.get("targetOperationVersion") != 1 or snapshot.get("capabilityRef") != request["capabilityRef"]
            or snapshot.get("profileRef") != request["profile"]["profileRef"]
            or snapshot.get("profileVersion") != request["profile"]["profileVersion"]
            or snapshot.get("profileVersionRef") != request["profile"]["profileVersionRef"]
            or snapshot.get("acceptedPurpose") != request["purpose"] or snapshot.get("acceptedPurposeRef") != request["purposeRef"]
            or inputs.get("sourceKind") != "accepted-media-artifact"
            or source != {"artifactId": facts["artifactId"], "versionId": facts["artifactVersionId"]}
            or inputs.get("sourceRef") != expected_ref or inputs.get("profileId") != facts["profileId"]
            or inputs.get("profileVersion") != facts["profileVersion"] or inputs.get("destinationRef") != facts["destinationRef"]
            or inputs.get("deliveryProfileRef") != request["parameters"]["deliveryProfileRef"]
            or inputs.get("expectedSourceVersionRefs") != [expected_ref] or len(attempts) != 1
            or attempts[0].get("number") != 1 or attempts[0].get("requestId") != request_id
            or attempts[0].get("fingerprint") != fingerprint.removeprefix("sha256:")
            or any((attempts[0].get("reservation") or {}).get("facts", {}).get(k) != v for k, v in expected_facts.items())):
        raise stack.StackError("capacity request durable binding differs; manual reconciliation required")
    observation.update(outcome="BOUND_JOB_OBSERVED_UNFENCED", jobId=job["jobId"], requestFingerprint=fingerprint,
                       status=job["status"], attemptState=attempts[0]["state"], effectRecorded=attempts[0]["effectRecorded"],
                       delegations=job["delegations"], outputs=job["outputs"])
    return observation


def recovery_job_readback(state, shared, target, facts, job_id):
    """Read the exact job and all effect fences in one database snapshot."""
    query = f"""SELECT json_build_object('jobId',j.job_id,'requestId',j.request_id,'tenantId',j.tenant_id,
      'principalId',j.principal_id,'artifactId',j.artifact_id,'workspaceId',j.workspace_id,
      'fingerprint',j.request_fingerprint,'status',j.status,'version',j.version,
      'cancel',j.result_json::jsonb->'cancellationRequest',
      'attempts',coalesce((SELECT json_agg(json_build_object('number',a.attempt_number,'state',a.state,
         'effect',a.transcode_effect_started IS NOT NULL OR a.provider_operation_id IS NOT NULL
            OR a.provider_receipt_id IS NOT NULL OR a.outputs_recorded) ORDER BY a.attempt_number)
         FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),'[]'::json),
      'delegations',(SELECT count(*) FROM media_job_workload_delegation_refs d WHERE d.tenant_id=j.tenant_id AND d.job_id=j.job_id),
      'outputs',(SELECT count(*) FROM media_processing_attempt_outputs o WHERE o.tenant_id=j.tenant_id AND o.job_id=j.job_id),
      'otherActive',(SELECT count(*) FROM media_processing_jobs x WHERE x.tenant_id=j.tenant_id AND x.job_id<>j.job_id
         AND x.status IN ('ACCEPTED','RUNNING')))
      FROM media_processing_jobs j WHERE j.tenant_id={transcode.sql_text(facts['tenantId'])}
      AND j.job_id={transcode.sql_text(job_id)};"""
    try:
        value = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (ValueError, TypeError) as error:
        raise stack.StackError("capacity recovery job is unavailable") from error
    if not isinstance(value, dict):
        raise stack.StackError("capacity recovery job is unavailable")
    if value.get("delegations") == 1:
        # A durable delegation is not a provider effect. Verify its exact
        # cross-service binding before allowing cancellation of this job.
        ref_query = f"""SELECT json_build_object('ref',delegation_ref,'attempt',attempt_number)
          FROM media_job_workload_delegation_refs WHERE tenant_id={transcode.sql_text(facts['tenantId'])}
          AND job_id={transcode.sql_text(job_id)};"""
        ref = json.loads(stack._psql(state, shared, target["mediaDatabase"], ref_query))
        if not isinstance(ref, dict) or ref.get("attempt") != 1 or not isinstance(ref.get("ref"), str):
            raise stack.StackError("capacity recovery delegation reference differs")
        env = stack._env_values(state)
        expected = {"tenant_id": facts["tenantId"], "actor_principal_id": facts["principalId"],
                    "workspace_id": facts["workspaceId"],
                    "operation_ref": "media.operation.capability.media-deliver-transcode", "operation_version": 1,
                    "operation_scope": "media.operation.job.submit.v1", "job_id": job_id, "attempt_id": 1,
                    "workload_issuer": env["WORKLOAD_OIDC_ISSUER"], "workload_client_id": env["WORKLOAD_OIDC_CLIENT_ID"],
                    "workload_subject": env["WORKLOAD_OIDC_SUBJECT"]}
        checks = " AND ".join(f"{key}={transcode.sql_text(str(val))}" for key, val in expected.items())
        query = f"""SELECT count(*) FROM auth_media_workload_delegation
          WHERE delegation_ref={transcode.sql_text(ref['ref'])} AND {checks}
          AND expires_at>created_at AND expires_at<=membership_expires_at
          AND request_fingerprint ~ '^[0-9a-f]{{64}}$';"""
        value["delegationVerified"] = stack._psql(state, shared, "auth", query).strip() == b"1"
    return value


def require_recovery_binding(observation, job, facts, job_id, request_id):
    """Only the original single undispatched attempt can enter cancellation recovery."""
    if (observation.get("outcome") != "BOUND_JOB_OBSERVED_UNFENCED" or observation.get("jobId") != job_id
            or observation.get("requestId") != request_id or job.get("jobId") != job_id
            or job.get("requestId") != request_id or job.get("tenantId") != facts["tenantId"]
            or job.get("principalId") != facts["principalId"] or job.get("artifactId") != facts["artifactId"]
            or job.get("workspaceId") != facts["workspaceId"]
            or job.get("fingerprint") != observation.get("requestFingerprint")
            or type(job.get("version")) is not int or not 0 < job["version"] <= 9007199254740991
            or not (job.get("delegations") == 0 or
                    (job.get("delegations") == 1 and job.get("delegationVerified") is True))
            or job.get("outputs") != 0 or job.get("otherActive") != 0
            or len(job.get("attempts", [])) != 1 or job["attempts"][0].get("number") != 1
            or job["attempts"][0].get("effect") is not False):
        raise stack.StackError("capacity recovery is not bound to one effect-free original job")


def recovery_token(state, binding, roles):
    """Obtain a token for the existing bound client without provisioning anything."""
    secret = stack._read_private(state / "secrets/transcode-submitter-client-secret", max_bytes=4096).decode().strip()
    response = transcode.request_json(f"{stack.KEYCLOAK_ORIGIN}/realms/ghatana-media/protocol/openid-connect/token",
        {"grant_type": "client_credentials", "client_id": binding["clientId"], "client_secret": secret},
        {"Content-Type": "application/x-www-form-urlencoded"})
    token = response.get("access_token", "")
    claims = stack._decode_jwt_claims(token)
    now = time.time()
    if (claims.get("sub") != binding["subject"] or claims.get("azp") != binding["clientId"]
            or claims.get("iss") != stack.ISSUER or claims.get("tenant_id") != "media-local"
            or claims.get("tenantId") != "media-local" or claims.get("typ") != "Bearer"
            or claims.get("purpose") != "workspace-membership"
            or {r for r in claims.get("realm_access", {}).get("roles", []) if r.startswith("media:")} != roles
            or claims.get("aud") not in (stack.AUDIENCE, [stack.AUDIENCE])
            or type(claims.get("exp")) is not int or claims["exp"] <= now + 30
            or type(claims.get("iat")) is not int or not 0 < claims["exp"] - claims["iat"] <= 300):
        raise stack.StackError("capacity recovery workload token differs")
    return token


def recover_submission(state, shared, request_id, job_id):
    """Cancel one proved-undispatched original request and fence it by managed restart. Never resubmit."""
    if not ID.fullmatch(job_id):
        raise stack.StackError("invalid capacity recovery job identity")
    stack._check_execution_target(state, shared)
    installed = stack._verify_installed_dispatch(state, shared)
    require_installed_hold(installed["media"], state)
    target = stack._load_json(state / "target.json")
    facts = stack._load_json(state / "transcode-source.json")
    if (facts.get("targetBindingRef") != target.get("targetBindingRef") or facts.get("tenantId") != "media-local"
            or not re.fullmatch(r"[0-9a-f]{64}", facts.get("sha256", ""))):
        raise stack.StackError("exact bound transcode source required")
    gate = state / "transcode-spool/fault-gates" / ("hold-before-effect-" + facts["sha256"][:16])
    if stack._read_private(gate, max_bytes=16) != b"hold\n":
        raise stack.StackError("capacity recovery hold differs")
    journal = inspect_journal(state)
    if set(journal["unknownSubmissions"]) != {request_id} or journal["unresolvedJobs"]:
        raise stack.StackError("capacity recovery requires exactly one unresolved original request")
    observation = inspect_submission(state, shared, request_id)
    job = recovery_job_readback(state, shared, target, facts, job_id)
    require_recovery_binding(observation, job, facts, job_id, request_id)
    intent_path = state / ("capacity-profile-recovery-" + request_id + "-intent.json")
    proof_path = state / ("capacity-profile-recovery-" + request_id + ".json")
    if proof_path.exists():
        raise stack.StackError("capacity recovery proof already exists; inspect it before any action")
    cancellation_id = "pxd296-recovery-cancel-" + job_id
    binding = stack._load_json(state / "secrets/transcode-submitter-binding.json")
    base_roles = set(transcode.DESTINATION_ROLES) | {"media:job:create", "media:job:read", "media:job:reconcile"}
    if (binding.get("targetBindingRef") != target["targetBindingRef"] or binding.get("principal") != facts["principalId"]
            or binding.get("workspaceId") != facts["workspaceId"] or faults.source_media_roles(state, binding) != base_roles):
        raise stack.StackError("capacity recovery submitter binding or roles differ")
    if intent_path.exists():
        intent = stack._load_json(intent_path)
        if (intent.get("targetBindingRef") != target["targetBindingRef"] or intent.get("requestId") != request_id
                or intent.get("requestDigest") != observation["requestDigest"] or intent.get("jobId") != job_id
                or intent.get("requestFingerprint") != observation["requestFingerprint"]
                or intent.get("cancellation", {}).get("requestId") != cancellation_id
                or type(intent.get("cancellation", {}).get("expectedJobVersion")) is not int
                or not 0 < intent["cancellation"]["expectedJobVersion"] <= 9007199254740991):
            raise stack.StackError("capacity recovery intent differs")
    else:
        if job.get("status") != "ACCEPTED" or job["attempts"][0].get("state") != "DISPATCH_INTENDED" or job.get("cancel"):
            raise stack.StackError("capacity recovery cannot prove undispatched admission")
        token = recovery_token(state, binding, base_roles)
        transcode.media_call(token, "/api/v1/workspace-context", "PUT", {"workspaceId": binding["workspaceId"]}, 204)
        public = transcode.media_call(token, "/api/v1/jobs/" + job_id)
        if (any(public.get(k) != job.get(k) for k in ("jobId", "requestId", "tenantId", "principalId", "artifactId", "status", "version"))
                or public.get("requestFingerprint") != job.get("fingerprint")):
            raise stack.StackError("capacity recovery public job differs")
        command = {"requestId": cancellation_id, "expectedJobVersion": job["version"]}
        intent = {"targetBindingRef": target["targetBindingRef"], "requestId": request_id,
                  "requestDigest": observation["requestDigest"], "jobId": job_id,
                  "requestFingerprint": observation["requestFingerprint"], "cancellation": command}
        try:
            faults.cancel_role(state, binding, True)
            if faults.source_media_roles(state, binding) != base_roles | {"media:job:cancel"}:
                raise stack.StackError("temporary cancellation role was not confirmed")
            cancel_token = recovery_token(state, binding, base_roles | {"media:job:cancel"})
            stack._write_private(intent_path, json.dumps(intent, sort_keys=True) + "\n", 0o400, exclusive=True)
            response = transcode.media_call(cancel_token, "/api/v1/jobs/" + job_id + "/cancel", "POST", command,
                                            (200, 202), {"Idempotency-Key": cancellation_id})
            if (response.get("jobId") != job_id or response.get("requestId") != cancellation_id
                    or response.get("cancellationRequestId") != cancellation_id
                    or response.get("state") not in ("CANCEL_REQUESTED", "ALREADY_TERMINAL")):
                raise stack.StackError("capacity cancellation response is uncertain; do not resend")
        finally:
            faults.cancel_role(state, binding, False)
            if faults.source_media_roles(state, binding) != base_roles:
                raise stack.StackError("temporary cancellation role cleanup was not confirmed")
    command = intent["cancellation"]
    job = recovery_job_readback(state, shared, target, facts, job_id)
    require_recovery_binding(observation, job, facts, job_id, request_id)
    cancel = job.get("cancel") or {}
    if (cancel.get("requestId") != cancellation_id or cancel.get("expectedJobVersion") != command["expectedJobVersion"]
            or cancel.get("providerOutcome") not in ("NO_DISPATCH", "NO_DISPATCH_PROVEN")
            or job.get("status") not in ("ACCEPTED", "CANCELLED")
            or job["attempts"][0].get("state") not in ("DISPATCH_INTENDED", "NO_EFFECT_PROVEN")):
        raise stack.StackError("capacity cancellation is not durably proven; do not resend")
    # Restore the ordinary target only after the sole outstanding job has a
    # durable no-dispatch cancellation. Startup reconciles its attempt.
    if job["status"] == "CANCELLED":
        require_idle(state, shared, target)
    stack.recreate_media_target(state, shared)
    job = recovery_job_readback(state, shared, target, facts, job_id)
    require_recovery_binding(observation, job, facts, job_id, request_id)
    cancel = job.get("cancel") or {}
    if (job.get("status") != "CANCELLED" or job["attempts"][0].get("state") != "NO_EFFECT_PROVEN"
            or cancel.get("requestId") != cancellation_id or cancel.get("providerOutcome") != "NO_DISPATCH_PROVEN"):
        raise stack.StackError("capacity terminal no-effect readback differs")
    require_idle(state, shared, target)
    if gate.is_symlink():
        raise stack.StackError("capacity hold is unsafe")
    gate.unlink(missing_ok=True)
    proof = {"targetBindingRef": target["targetBindingRef"], "requestId": request_id,
             "requestDigest": observation["requestDigest"], "jobId": job_id,
             "requestFingerprint": observation["requestFingerprint"], "cancellation": command,
             "cancellationRequestId": cancellation_id, "outcome": "DURABLE_ADMISSION_CANCELLED_AFTER_MEDIA_FENCE",
             "targetRestored": True, "redispatched": False,
             "readback": {"status": "CANCELLED", "attemptState": "NO_EFFECT_PROVEN", "attempts": 1, "outputs": 0}}
    stack._write_private(proof_path, json.dumps(proof, sort_keys=True, indent=2) + "\n", 0o400, exclusive=True)
    return proof


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--preflight", action="store_true", help="inspect live prerequisites without changing the target")
    mode.add_argument("--check-host", action="store_true", help="check Docker resource floor and local images without provisioning")
    mode.add_argument("--measure-status", action="store_true", help="measure status reads on a recovered target")
    mode.add_argument("--inspect-journal", action="store_true", help="read unresolved original identities without mutation")
    mode.add_argument("--inspect-submission", metavar="REQUEST_ID", help="read one original request without mutation")
    mode.add_argument("--recover-submission", metavar="REQUEST_ID", help="cancel and fence one proved undispatched request")
    mode.add_argument("--execute-full", action="store_true", help="recreate only the bound Media service and run the full load")
    parser.add_argument("--job-id", help="exact original job for --recover-submission")
    parser.add_argument("--images", nargs=2, metavar=("MEDIA_ID", "AUTH_ID"), help="exact local image IDs for --check-host")
    args = parser.parse_args()
    if args.check_host != bool(args.images):
        parser.error("--check-host requires --images, which is only valid with --check-host")
    if not (args.check or args.check_host or args.state_dir):
        parser.error("--state-dir is required for target operations")
    if bool(args.recover_submission) != bool(args.job_id):
        parser.error("--recover-submission and --job-id must be supplied together")
    if args.check:
        print(json.dumps({"profiles": PROFILES, "rate": RATE, "warmups": WARMUP, "measured": MEASURED,
                          "repetitions": REPETITIONS, "maximumSubmissions": MAX_SUBMISSIONS, "qualified": False}))
        return
    if args.check_host:
        try:
            report = require_host_capacity(args.images)
        except stack.StackError as error:
            parser.exit(1, f"{error}\n")
        print(json.dumps(report, sort_keys=True))
        return
    if args.preflight:
        report = preflight(args.state_dir.resolve(), args.shared_root.resolve())
        print(json.dumps(report, sort_keys=True))
        if not report["preliminaryChecksPassed"]:
            raise SystemExit(1)
        return
    if args.measure_status:
        print(json.dumps(measure_status(args.state_dir.resolve(), args.shared_root.resolve()), sort_keys=True))
        return
    if args.inspect_journal:
        print(json.dumps(inspect_journal(args.state_dir.resolve()), sort_keys=True))
        return
    if args.inspect_submission:
        print(json.dumps(inspect_submission(args.state_dir.resolve(), args.shared_root.resolve(), args.inspect_submission), sort_keys=True))
        return
    if args.recover_submission:
        proof = recover_submission(args.state_dir.resolve(), args.shared_root.resolve(), args.recover_submission, args.job_id)
        print(json.dumps({k: proof[k] for k in ("jobId", "outcome", "targetRestored", "redispatched", "readback")}, sort_keys=True))
        return
    report = execute(args.state_dir.resolve(), args.shared_root.resolve())
    print(json.dumps({"qualified": report["qualified"], "submitted": report["submitted"],
                      "reason": report.get("reason"), "unresolved": len(report["unresolvedJobIds"]),
                      "unknown": len(report["unknownRequestIds"])}))
    if not report["qualified"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
