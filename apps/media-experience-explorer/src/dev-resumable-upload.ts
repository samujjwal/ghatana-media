import { sha256 } from "@noble/hashes/sha2.js";
import { hashFileSha256 } from "./dev-artifact-hasher";
import { OidcLoginError, beginLogin, browserDeps, completeLogin, isCallback, isOidcSessionExpired, readOidcConfig, type OidcSession } from "./oidc-login";

/**
 * DEV_ONLY resumable upload page. The OIDC access token lives in page memory only. Progress is what the SERVER acknowledged: after
 * any interruption (pause, lost connection, host restart) the page re-reads the upload session and continues from the
 * server's next chunk index, so no acknowledged chunk is sent again and none is skipped. Each chunk carries its own
 * SHA-256 so corruption in transit is refused by the host before anything is appended.
 */
const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const oidcButton = byId<HTMLButtonElement>("oidc-login");
const oidcHelp = byId<HTMLParagraphElement>("oidc-help");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const connectionStatus = byId<HTMLParagraphElement>("connection-status");
const fileInput = byId<HTMLInputElement>("file");
const lineageInput = byId<HTMLInputElement>("lineage");
const chunkSelect = byId<HTMLSelectElement>("chunk-size");
const paceInput = byId<HTMLInputElement>("pace");
const startButton = byId<HTMLButtonElement>("start");
const pauseButton = byId<HTMLButtonElement>("pause");
const resumeButton = byId<HTMLButtonElement>("resume");
const loadVersionsButton = byId<HTMLButtonElement>("load-versions");
const progress = byId<HTMLProgressElement>("progress");
const progressText = byId<HTMLParagraphElement>("progress-text");
const uploadError = byId<HTMLParagraphElement>("upload-error");
const versionsBody = byId<HTMLTableSectionElement>("versions-body");
const registerStatus = byId<HTMLParagraphElement>("register-status");
const basisInput = byId<HTMLInputElement>("basis");
const attestButton = byId<HTMLButtonElement>("attest");
const rightsStatus = byId<HTMLParagraphElement>("rights-status");

interface HostContext { tenantId: string; principalId: string; }
interface Session {
  uploadId: string; tenantId: string; principalId: string; expectedSizeBytes: number; expectedSha256: string;
  status: string; nextChunkIndex: number; bytesReceived: number;
}
interface UploadCheckpoint {
  version: 1; identityBinding: string; lineageBinding: string;
  requestId: string; fileFingerprint: string; uploadId?: string;
}
interface Version {
  lineageId: string; versionNumber: number; parentArtifactVersionId: string | null; artifactId: string; artifactVersionId: string; sha256: string;
  sizeBytes: number; probe: { format?: { durationSeconds?: number }; streams?: { codecType: string; codecName: string }[] } | null;
  processingAdmission: { verdict: string; usableForProcessing: boolean; reasons: string[] };
}
interface CompletedArtifact { artifactId: string; artifactVersionId: string; }
class HostError extends Error {
  constructor(readonly code: string, readonly status: number, message: string) { super(message); }
}

let token: string | null = null;
let tokenExpiresAtMs: number | null = null;
let tokenExpiryTimer: number | null = null;
let tokenExpiryGeneration = 0;
let connection = new AbortController();
let context: HostContext | null = null;
let maxChunkBytes = 0;
let file: File | null = null;
let fileSha = "";
let session: Session | null = null;
let checkpoint: UploadCheckpoint | null = null;
let checkpointProblem: string | null = null;
let paused = false;
let running = false;
let latestVersion: Version | null = null;
let readingVersions = false;
let lineageId = "";
const delay = (ms: number) => new Promise<void>((done) => setTimeout(done, ms));
const MAX_TIMEOUT_MS = 2_147_483_647;

function clearTokenExpiry(): void {
  tokenExpiryGeneration += 1;
  if (tokenExpiryTimer !== null) window.clearTimeout(tokenExpiryTimer);
  tokenExpiryTimer = null;
  tokenExpiresAtMs = null;
}

function expireSession(expectedExpiry?: number): void {
  if (expectedExpiry !== undefined && tokenExpiresAtMs !== expectedExpiry) return;
  forget();
  connectionStatus.textContent = "Signed-in access token expired. Sign in again.";
}

function scheduleTokenExpiry(expiresAtMs: number): void {
  if (tokenExpiryTimer !== null) window.clearTimeout(tokenExpiryTimer);
  const generation = tokenExpiryGeneration;
  tokenExpiryTimer = window.setTimeout(() => {
    tokenExpiryTimer = null;
    if (tokenExpiryGeneration !== generation || tokenExpiresAtMs !== expiresAtMs) return;
    if (isOidcSessionExpired({ expiresAtMs })) expireSession(expiresAtMs);
    else scheduleTokenExpiry(expiresAtMs);
  }, Math.min(Math.max(0, expiresAtMs - Date.now()), MAX_TIMEOUT_MS));
}

function requireFreshAccessToken(signal: AbortSignal): void {
  signal.throwIfAborted();
  if (!token) throw new HostError("NOT_CONNECTED", 0, "Sign in to the DEV_ONLY host first.");
  const expiresAtMs = tokenExpiresAtMs;
  if (expiresAtMs === null || isOidcSessionExpired({ expiresAtMs })) {
    expireSession(expiresAtMs ?? undefined);
    throw new HostError("OIDC_SESSION_EXPIRED", 401, "The signed-in access token expired; sign in again.");
  }
}

async function call(method: string, path: string, body?: unknown, extra: Record<string, string> = {}, raw?: Uint8Array): Promise<unknown> {
  if (!token || !context) throw new HostError("NOT_CONNECTED", 0, "Sign in to the DEV_ONLY host first.");
  const { signal } = connection;
  const headers: Record<string, string> = { Authorization: `Bearer ${token}`, Accept: "application/json",
    "X-Tenant-Id": context.tenantId, "X-Principal-Id": context.principalId, ...extra };
  let payload: BodyInit | undefined;
  if (raw) { headers["Content-Type"] = "application/octet-stream"; payload = raw as unknown as BodyInit; }
  else if (body !== undefined) { headers["Content-Type"] = "application/json"; payload = JSON.stringify(body); }
  let response: Response;
  try {
    requireFreshAccessToken(signal);
    response = await fetch(`${origin}${path}`, { method, headers, body: payload, credentials: "omit", redirect: "error", cache: "no-store", signal });
  } catch {
    signal.throwIfAborted();
    throw new HostError("HOST_UNREACHABLE", 0, "The local Media host did not answer.");
  }
  let parsed: unknown = null;
  try { parsed = await response.json(); } catch { /* empty or non-JSON body */ }
  signal.throwIfAborted();
  if (response.ok) return parsed;
  const error = (parsed as { error?: { code?: string; message?: string } } | null)?.error;
  // A proxy error while the host is down (no typed host error, or the proxy's OUTCOME_UNKNOWN) is a transport loss, not a host verdict.
  const transportCode = error?.code === "OUTCOME_UNKNOWN" || error?.code === undefined;
  if ([500, 502, 503, 504].includes(response.status) && transportCode) throw new HostError("HOST_UNREACHABLE", response.status, "The local Media host is not reachable.");
  throw new HostError(error?.code ?? "HTTP_ERROR", response.status, error?.message ?? `Request failed (${response.status}).`);
}

const hex = (bytes: Uint8Array): string => Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
const LINEAGE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$/u;
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const DIGEST_VERSION_ID = /^(?:sha256:)?[0-9a-f]{64}$/u;
const CHECKPOINT_STORAGE_KEY = "media.dev.resumable-upload.checkpoint.v1";
const CHECKPOINT_MAX_CHARS = 2048;
const RIGHTS_ATTEMPT_STORAGE_PREFIX = "media.dev.rights-attempt.v1.";
const UPLOAD_REQUEST_ID = /^resumable-[0-9a-f]{48}$/u;
const mib = (n: number): string => `${(n / 1048576).toFixed(2)} MiB`;
const showError = (message: string): void => { uploadError.textContent = message; };

function safeIdentityId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 255
    && /^[\x21-\x7e]+$/u.test(value);
}

function parseUploadCheckpoint(value: unknown): UploadCheckpoint | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const candidate = value as Record<string, unknown>;
  const keys = Object.keys(candidate);
  if (keys.some((key) => !["version", "identityBinding", "lineageBinding", "requestId", "fileFingerprint", "uploadId"].includes(key))
    || !["version", "identityBinding", "lineageBinding", "requestId", "fileFingerprint"].every((key) => keys.includes(key))
    || candidate.version !== 1 || typeof candidate.identityBinding !== "string" || !/^[0-9a-f]{64}$/u.test(candidate.identityBinding)
    || typeof candidate.lineageBinding !== "string" || !/^[0-9a-f]{64}$/u.test(candidate.lineageBinding)
    || typeof candidate.requestId !== "string" || !UPLOAD_REQUEST_ID.test(candidate.requestId)
    || typeof candidate.fileFingerprint !== "string" || !/^[0-9a-f]{64}$/u.test(candidate.fileFingerprint)
    || (candidate.uploadId !== undefined && (typeof candidate.uploadId !== "string" || !OPAQUE_ID.test(candidate.uploadId)))) return null;
  return {
    version: 1, identityBinding: candidate.identityBinding, lineageBinding: candidate.lineageBinding,
    requestId: candidate.requestId, fileFingerprint: candidate.fileFingerprint,
    ...(candidate.uploadId === undefined ? {} : { uploadId: candidate.uploadId }),
  };
}

function loadUploadCheckpoint(): void {
  try {
    const serialized = window.sessionStorage.getItem(CHECKPOINT_STORAGE_KEY);
    if (serialized === null) return;
    if (serialized.length > CHECKPOINT_MAX_CHARS) throw new Error("oversized checkpoint");
    checkpoint = parseUploadCheckpoint(JSON.parse(serialized));
    if (!checkpoint) throw new Error("invalid checkpoint");
  } catch {
    checkpoint = null;
    checkpointProblem = "The saved upload checkpoint cannot be verified. Clear this tab's session storage before starting another upload.";
  }
}

function attestationAttemptKey(identity: HostContext, version: Version): string {
  // Store only a one-way retry marker.
  const binding = JSON.stringify({ schema: "media.dev.rights-attempt.v1", tenantId: identity.tenantId,
    principalId: identity.principalId, artifactId: version.artifactId, artifactVersionId: version.artifactVersionId,
    sha256: version.sha256, statementKind: "MEDIA_RIGHTS", scopes: ["PROCESSING"] });
  return hex(sha256(new TextEncoder().encode(binding)));
}

function rightsAttemptStorageKey(key: string): string {
  if (!/^[0-9a-f]{64}$/u.test(key)) throw new HostError("RIGHTS_ATTEMPT_STATE_UNAVAILABLE", 0,
    "The exact-version retry key is invalid; no rights statement was sent.");
  return RIGHTS_ATTEMPT_STORAGE_PREFIX + key;
}

function hasRightsAttemptMarker(key: string): boolean {
  try {
    const value = window.localStorage.getItem(rightsAttemptStorageKey(key));
    if (value === null) return false;
    if (value !== "PENDING") throw new Error("invalid retry marker");
    return true;
  } catch {
    throw new HostError("RIGHTS_ATTEMPT_STATE_UNAVAILABLE", 0,
      "The shared exact-version retry guard cannot be verified; no rights statement was sent.");
  }
}

function markRightsAttemptPending(key: string): void {
  try { window.localStorage.setItem(rightsAttemptStorageKey(key), "PENDING"); }
  catch {
    throw new HostError("RIGHTS_ATTEMPT_STATE_UNAVAILABLE", 0,
      "The shared exact-version retry guard cannot be stored; no rights statement was sent.");
  }
}

function clearRightsAttemptPending(key: string): void {
  try { window.localStorage.removeItem(rightsAttemptStorageKey(key)); }
  catch { /* A stale marker is safe: the next tab will reconcile its exact-version readback. */ }
}

function withRightsAttemptLock<T>(key: string, operation: () => Promise<T>): Promise<T> {
  if (typeof navigator === "undefined" || !navigator.locks || typeof navigator.locks.request !== "function") {
    return Promise.reject(new HostError("RIGHTS_ATTEMPT_LOCK_UNAVAILABLE", 0,
      "This browser cannot safely serialize exact-version rights submissions; no statement was sent."));
  }
  return navigator.locks.request(`${RIGHTS_ATTEMPT_STORAGE_PREFIX}${key}`, { mode: "exclusive" }, operation);
}

function saveUploadCheckpoint(next: UploadCheckpoint): void {
  const serialized = JSON.stringify(next);
  if (serialized.length > CHECKPOINT_MAX_CHARS) throw new HostError("CHECKPOINT_INVALID", 0, "The upload checkpoint is too large.");
  try { window.sessionStorage.setItem(CHECKPOINT_STORAGE_KEY, serialized); }
  catch {
    checkpoint = null;
    checkpointProblem = "The browser could not save a tab-local upload checkpoint; no upload was started.";
    throw new HostError("CHECKPOINT_UNAVAILABLE", 0, checkpointProblem);
  }
  checkpoint = next;
  checkpointProblem = null;
}

function clearUploadCheckpoint(): void {
  try {
    window.sessionStorage.removeItem(CHECKPOINT_STORAGE_KEY);
    checkpoint = null;
    checkpointProblem = null;
  } catch {
    checkpointProblem = "The upload completed, but its tab-local checkpoint could not be cleared.";
  }
}

function fingerprintFile(fileDigest: string, selectedFile: File): string {
  const identity = JSON.stringify({ schema: "media.dev.upload-file-fingerprint.v1", sha256: fileDigest,
    sizeBytes: selectedFile.size, fileName: selectedFile.name.slice(0, 200) || "upload",
    contentType: selectedFile.type || "application/octet-stream" });
  return hex(sha256(new TextEncoder().encode(identity)));
}

function fingerprintIdentity(identity: HostContext): string {
  return hex(sha256(new TextEncoder().encode(JSON.stringify({ tenantId: identity.tenantId, principalId: identity.principalId }))));
}

function fingerprintLineage(value: string): string {
  return hex(sha256(new TextEncoder().encode(value)));
}

loadUploadCheckpoint();

function parseCompletedArtifact(value: unknown): CompletedArtifact {
  const result = value as {
    operationRef?: unknown; outcome?: unknown;
    outputs?: { artifactType?: unknown; payload?: { artifactId?: unknown; versionId?: unknown } }[];
  } | null;
  const output = result?.outputs?.[0];
  const artifact = output?.payload;
  if (result?.operationRef !== "media.operation-slice.complete-upload" || result.outcome !== "SUCCEEDED"
    || !Array.isArray(result.outputs) || result.outputs.length !== 1
    || output?.artifactType !== "artifact-version-reference-only-after-owner-confirmed-registration"
    || typeof artifact?.artifactId !== "string" || !OPAQUE_ID.test(artifact.artifactId)
    || typeof artifact.versionId !== "string" || !OPAQUE_ID.test(artifact.versionId)
    || DIGEST_VERSION_ID.test(artifact.versionId)) {
    throw new HostError("INVALID_RESPONSE", 200, "The host did not confirm an exact artifact version.");
  }
  return { artifactId: artifact.artifactId, artifactVersionId: artifact.versionId };
}

/** Verify the create receipt and durable exact-version rights readback before showing success. */
function verifyExactProcessingAttestationReadback(
  createdValue: unknown,
  listingValue: unknown,
  expected: { artifactId: string; artifactVersionId: string; sha256: string; principalId: string; basis: string },
): string {
  type VerifiedAttestation = Record<string, unknown> & {
    attestationId: string; artifactId: string; artifactVersionId: string; contentSha256: string;
    attestingPrincipalId: string; statementKind: string; scopes: string[]; basis: string;
    status: string; requiresSecondPersonConfirmation: boolean;
  };
  const fail = (message: string): never => { throw new HostError("RIGHTS_READBACK_MISMATCH", 200, message); };
  const isRecord = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === "object" && !Array.isArray(value);
  const opaqueId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
  const digest = /^[0-9a-f]{64}$/u;
  const validateRecord = (value: unknown): VerifiedAttestation => {
    if (!isRecord(value) || value.scope !== "DEV_ONLY" || value.establishesApproval !== false
      || typeof value.attestationId !== "string" || !opaqueId.test(value.attestationId)
      || value.artifactId !== expected.artifactId || value.artifactVersionId !== expected.artifactVersionId
      || value.contentSha256 !== expected.sha256 || !digest.test(value.contentSha256)
      || typeof value.attestingPrincipalId !== "string" || typeof value.statementKind !== "string"
      || !Array.isArray(value.scopes) || !value.scopes.every((scope) => typeof scope === "string") || typeof value.basis !== "string"
      || typeof value.status !== "string" || typeof value.requiresSecondPersonConfirmation !== "boolean") {
      fail("The host did not return a DEV_ONLY attestation for this exact artifact version and digest.");
    }
    return value as VerifiedAttestation;
  };
  const matchesSubmittedStatement = (record: VerifiedAttestation): boolean => record.artifactId === expected.artifactId
    && record.artifactVersionId === expected.artifactVersionId
    && record.contentSha256 === expected.sha256
    && record.attestingPrincipalId === expected.principalId
    && record.statementKind === "MEDIA_RIGHTS"
    && record.scopes.length === 1 && record.scopes[0] === "PROCESSING"
    && record.basis === expected.basis
    && record.status === "NOT_REQUIRED_TO_CONFIRM"
    && record.requiresSecondPersonConfirmation === false;

  const created = validateRecord(createdValue);
  if (!matchesSubmittedStatement(created)) {
    fail("The created statement does not match the submitted basis, actor, scope, digest, or exact version.");
  }
  if (!isRecord(listingValue) || listingValue.scope !== "DEV_ONLY" || listingValue.establishesApproval !== false
    || listingValue.artifactId !== expected.artifactId || listingValue.artifactVersionId !== expected.artifactVersionId
    || !Array.isArray(listingValue.attestations)) {
    fail("The host did not return a DEV_ONLY rights listing for this exact artifact version.");
  }
  const listing = listingValue as Record<string, unknown>;
  const persisted = (listing.attestations as unknown[]).map((record: unknown) => validateRecord(record))
    .find((record) => record.attestationId === created.attestationId);
  if (!persisted || !matchesSubmittedStatement(persisted)) {
    fail("The just-created statement was not read back with its exact submitted fields.");
  }
  const processing = isRecord(listing.admission) ? listing.admission.PROCESSING : null;
  if (!isRecord(processing) || processing.scope !== "PROCESSING" || processing.verdict !== "ADMITTED"
    || !Array.isArray(processing.attestationIds) || !processing.attestationIds.includes(created.attestationId)) {
    fail("The exact statement is not included in an ADMITTED PROCESSING result.");
  }
  return created.attestationId;
}

/** Find an already-recorded exact statement in a DEV_ONLY exact-version listing. */
function findExactProcessingAttestationReadback(
  listingValue: unknown,
  expected: { artifactId: string; artifactVersionId: string; sha256: string; principalId: string; basis: string },
): string | null {
  type Attestation = Record<string, unknown> & {
    attestationId: string; artifactId: string; artifactVersionId: string; contentSha256: string;
    attestingPrincipalId: string; statementKind: string; scopes: string[]; basis: string;
    status: string; requiresSecondPersonConfirmation: boolean;
  };
  const fail = (message: string): never => { throw new HostError("RIGHTS_READBACK_MISMATCH", 200, message); };
  const isRecord = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === "object" && !Array.isArray(value);
  const opaqueId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
  const digest = /^[0-9a-f]{64}$/u;
  if (!isRecord(listingValue) || listingValue.scope !== "DEV_ONLY" || listingValue.establishesApproval !== false
    || listingValue.artifactId !== expected.artifactId || listingValue.artifactVersionId !== expected.artifactVersionId
    || !Array.isArray(listingValue.attestations)) {
    fail("The host did not return a DEV_ONLY rights listing for this exact artifact version.");
  }
  const listing = listingValue as Record<string, unknown>;
  const records = (listing.attestations as unknown[]).map((value): Attestation => {
    if (!isRecord(value) || value.scope !== "DEV_ONLY" || value.establishesApproval !== false
      || typeof value.attestationId !== "string" || !opaqueId.test(value.attestationId)
      || value.artifactId !== expected.artifactId || value.artifactVersionId !== expected.artifactVersionId
      || value.contentSha256 !== expected.sha256 || !digest.test(value.contentSha256)
      || typeof value.attestingPrincipalId !== "string" || typeof value.statementKind !== "string"
      || !Array.isArray(value.scopes) || !value.scopes.every((scope) => typeof scope === "string")
      || typeof value.basis !== "string" || typeof value.status !== "string"
      || typeof value.requiresSecondPersonConfirmation !== "boolean") {
      fail("The host returned an invalid attestation in this exact-version rights listing.");
    }
    return value as Attestation;
  });
  const sameSubmittedTuple = (record: Attestation): boolean => record.artifactId === expected.artifactId
    && record.artifactVersionId === expected.artifactVersionId && record.contentSha256 === expected.sha256
    && record.attestingPrincipalId === expected.principalId && record.statementKind === "MEDIA_RIGHTS"
    && record.scopes.length === 1 && record.scopes[0] === "PROCESSING" && record.basis === expected.basis;
  const matching = records.filter(sameSubmittedTuple);
  if (matching.length === 0) return null;
  if (matching.length !== 1) fail("More than one matching statement exists; the exact version remains unconfirmed.");
  const [record] = matching;
  const admission = isRecord(listing.admission) ? listing.admission.PROCESSING : null;
  if (record.status !== "NOT_REQUIRED_TO_CONFIRM" || record.requiresSecondPersonConfirmation !== false
    || !isRecord(admission) || admission.scope !== "PROCESSING" || admission.verdict !== "ADMITTED"
    || !Array.isArray(admission.attestationIds) || !admission.attestationIds.includes(record.attestationId)) {
    fail("The matching statement is not included in an ADMITTED PROCESSING result.");
  }
  return record.attestationId;
}

function setButtons(): void {
  const connected = context !== null;
  oidcButton.disabled = connected;
  for (const element of [fileInput, lineageInput, chunkSelect]) element.disabled = !connected || running;
  startButton.disabled = !connected || checkpointProblem !== null || running || readingVersions || file === null || session?.status === "OPEN";
  pauseButton.disabled = !running || paused;
  resumeButton.disabled = !(connected && session !== null && !running && session.status === "OPEN");
  loadVersionsButton.disabled = !connected || running || readingVersions || session?.status === "OPEN";
  attestButton.disabled = !(connected && !readingVersions && latestVersion !== null && basisInput.value.trim().length >= 2);
}
function render(text: string): void {
  if (file && session) { progress.max = file.size; progress.value = session.bytesReceived; }
  progressText.textContent = text;
}

function enableForm(on: boolean): void {
  for (const element of [fileInput, lineageInput, chunkSelect, paceInput, basisInput]) element.disabled = !on;
  setButtons();
}

async function connectWithSession(session: OidcSession): Promise<void> {
  clearTokenExpiry();
  if (!session.accessToken || isOidcSessionExpired(session)) {
    forget();
    connectionStatus.textContent = "The sign-in expired before the host could be connected. Sign in again.";
    return;
  }
  const { signal } = connection;
  token = session.accessToken;
  tokenExpiresAtMs = session.expiresAtMs;
  scheduleTokenExpiry(session.expiresAtMs);
  oidcButton.disabled = true;
  disconnectButton.disabled = false;
  connectionStatus.textContent = "Validating signed-in DEV_ONLY identity…";
  try {
    requireFreshAccessToken(signal);
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${token}` }, credentials: "omit", redirect: "error", cache: "no-store", signal,
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const ctx = await response.json() as { scope?: string; tenantId?: string; principalId?: string; capabilities?: { artifactUpload?: boolean } };
    signal.throwIfAborted();
    if (ctx.scope !== "DEV_ONLY" || !safeIdentityId(ctx.tenantId) || !safeIdentityId(ctx.principalId)) {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    if (ctx.capabilities?.artifactUpload !== true) throw new Error("This identity cannot upload artifacts.");
    const resolvedContext: HostContext = { tenantId: ctx.tenantId, principalId: ctx.principalId };
    if (checkpointProblem) throw new HostError("CHECKPOINT_UNAVAILABLE", 0, checkpointProblem);
    if (checkpoint && checkpoint.identityBinding !== fingerprintIdentity(resolvedContext)) {
      throw new HostError("UPLOAD_IDENTITY_MISMATCH", 403, "The saved upload belongs to a different DEV_ONLY identity. Sign in as the same tenant and principal to resume it.");
    }
    context = resolvedContext;
    const policy = await call("GET", "/dev/v1/artifact-upload-policy") as { maxChunkBytes?: number };
    maxChunkBytes = Number(policy.maxChunkBytes ?? 0);
    for (const option of Array.from(chunkSelect.options)) option.disabled = Number(option.value) > maxChunkBytes;
    connectionStatus.textContent = checkpoint
      ? "Connected to the same DEV_ONLY identity. Reselect the same file and enter its original lineage to resume."
      : `Connected as ${context.principalId}. Scope: DEV_ONLY.`;
    enableForm(true);
  } catch (error) {
    if (signal.aborted) return;
    forget();
    connectionStatus.textContent = error instanceof Error ? error.message : "Unable to connect.";
  }
}

const oidcConfig = (() => {
  try { return readOidcConfig(import.meta.env, window.location); }
  catch (error) {
    connectionStatus.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in is not configured safely.";
    return null;
  }
})();
if (oidcConfig) {
  oidcButton.hidden = false;
  oidcHelp.hidden = false;
  oidcButton.addEventListener("click", async () => {
    oidcButton.disabled = true;
    connectionStatus.textContent = "Redirecting to the identity provider…";
    try { window.location.assign(await beginLogin(oidcConfig, browserDeps())); }
    catch (error) {
      oidcButton.disabled = false;
      connectionStatus.textContent = error instanceof OidcLoginError ? error.message : "Unable to start OIDC sign-in.";
    }
  });
  if (isCallback(window.location.search)) {
    const search = window.location.search;
    window.history.replaceState(null, "", window.location.pathname);
    completeLogin(oidcConfig, search, browserDeps())
      .then(connectWithSession)
      .catch((error) => {
        if (error instanceof OidcLoginError) connectionStatus.textContent = error.message;
        else connectionStatus.textContent = "OIDC sign-in could not be completed.";
        oidcButton.disabled = false;
      });
  }
} else {
  if (isCallback(window.location.search)) window.history.replaceState(null, "", window.location.pathname);
  if (connectionStatus.textContent === "Not connected.") {
    connectionStatus.textContent = "OIDC sign-in is not configured for this page.";
  }
}

function forget(): void {
  clearTokenExpiry();
  connection.abort();
  connection = new AbortController();
  token = null; context = null; session = null; paused = false; running = false; readingVersions = false;
  file = null; fileSha = ""; fileInput.value = "";
  latestVersion = null; lineageId = "";
  versionsBody.replaceChildren();
  registerStatus.textContent = "";
  rightsStatus.textContent = "";
  oidcButton.disabled = false; disconnectButton.disabled = true;
  enableForm(false);
}
disconnectButton.addEventListener("click", () => { forget(); connectionStatus.textContent = "Disconnected. In-memory identity cleared."; });
window.addEventListener("beforeunload", () => { clearTokenExpiry(); token = null; context = null; });
fileInput.addEventListener("change", () => { file = fileInput.files?.[0] ?? null; session = null; fileSha = ""; progress.value = 0; setButtons(); });
basisInput.addEventListener("input", setButtons);

function exactSession(value: unknown, uploadId: string): Session {
  const current = value as Session | null;
  if (current?.uploadId !== uploadId) {
    throw new HostError("INVALID_RESPONSE", 200, "The host returned a different upload session.");
  }
  if (!context || !file || current.tenantId !== context.tenantId || current.principalId !== context.principalId
    || current.expectedSizeBytes !== file.size || current.expectedSha256 !== fileSha
    || !["OPEN", "COMPLETED", "ABORTED", "EXPIRED"].includes(current.status)
    || !Number.isSafeInteger(current.bytesReceived) || current.bytesReceived < 0 || current.bytesReceived > file.size
    || !Number.isSafeInteger(current.nextChunkIndex) || current.nextChunkIndex < 0) {
    throw new HostError("INVALID_RESPONSE", 200, "The host session does not match this file and DEV_ONLY identity.");
  }
  return current;
}

async function readSession(uploadId: string): Promise<Session> {
  return exactSession(await call("GET", `/api/v1/artifacts/uploads/${uploadId}`), uploadId);
}

/** Waits (polling the session read) until the host answers again; returns the server's authoritative state. */
async function reconnect(uploadId: string, signal: AbortSignal): Promise<Session> {
  for (let attempt = 0; ; attempt += 1) {
    if (paused) throw new HostError("PAUSED", 0, "Paused.");
    render(`Connection lost. Waiting for the host to resume from its acknowledged offset (attempt ${attempt + 1})…`);
    await delay(Math.min(500 + attempt * 250, 2000));
    signal.throwIfAborted();
    try { return await readSession(uploadId); } catch (error) {
      if (!(error instanceof HostError) || error.code !== "HOST_UNREACHABLE") throw error;
    }
  }
}

async function transfer(readServerSession = true): Promise<void> {
  if (!file || !context || !session) return;
  running = true; paused = false; setButtons(); showError("");
  const { signal } = connection;
  const uploadId = session.uploadId;
  const chunkBytes = Number(chunkSelect.value);
  try {
    if (readServerSession) session = await readSession(uploadId); // use the host's acknowledged byte offset
    while (session.status === "OPEN") {
      const offset = session.bytesReceived;
      const index = session.nextChunkIndex;
      if (!Number.isSafeInteger(offset) || offset < 0 || offset > file.size
        || !Number.isSafeInteger(index) || index < 0) {
        throw new HostError("INVALID_RESPONSE", 200, "The host returned an invalid upload checkpoint.");
      }
      if (offset === file.size) break;
      if (paused) { render(`Paused at ${mib(session.bytesReceived)} of ${mib(file.size)}. Press Resume to continue from the server offset.`); return; }
      const end = Math.min(file.size, offset + chunkBytes);
      const totalChunks = index + Math.ceil((file.size - offset) / chunkBytes);
      const slice = new Uint8Array(await file.slice(offset, end).arrayBuffer());
      signal.throwIfAborted();
      try {
        session = exactSession(await call("PUT", `/api/v1/artifacts/uploads/${uploadId}/chunks/${index}`, undefined,
          { "X-Chunk-SHA256": hex(sha256(slice)) }, slice), uploadId);
      } catch (error) {
        if (error instanceof HostError && error.code === "HOST_UNREACHABLE") { session = await reconnect(uploadId, signal); continue; }
        throw error;
      }
      if (session.bytesReceived !== end || session.nextChunkIndex !== index + 1) {
        throw new HostError("INVALID_RESPONSE", 200, "The host acknowledged a different upload checkpoint.");
      }
      render(`Chunk ${session.nextChunkIndex} of ${totalChunks} acknowledged: ${mib(session.bytesReceived)} of ${mib(file.size)}.`);
      const pace = Number(paceInput.value);
      if (pace > 0) await delay(pace);
      signal.throwIfAborted();
    }
    if (session.status === "OPEN") await finish(signal);
    else if (session.status === "COMPLETED") await finish(signal);
    else showError(`The upload session is ${session.status}; start again to begin a new session.`);
  } catch (error) {
    if (signal.aborted) return;
    if (error instanceof HostError && error.code === "PAUSED") { render("Paused."); return; }
    showError(error instanceof HostError ? `${error.code}: ${error.message}` : "The upload stopped unexpectedly.");
  } finally { if (!signal.aborted) { running = false; setButtons(); } }
}

async function finish(signal: AbortSignal): Promise<void> {
  render("All chunks acknowledged. Asking the host to verify the whole file…");
  let artifact: CompletedArtifact;
  for (;;) {
    signal.throwIfAborted();
    try { artifact = parseCompletedArtifact(await call("POST", `/dev/v1/artifacts/uploads/${session!.uploadId}/completion`)); break; }
    catch (error) {
      if (error instanceof HostError && error.code === "HOST_UNREACHABLE") { await delay(500); continue; }   // complete is idempotent
      throw error;
    }
  }
  const inspection = await call("GET", `/dev/v1/artifacts/${encodeURIComponent(artifact.artifactId)}/metadata?versionId=${encodeURIComponent(artifact.artifactVersionId)}`) as {
    operationRef?: unknown; outcome?: unknown;
    outputs?: { artifactType?: unknown; payload?: { artifactId?: unknown; versionId?: unknown; declaredByteLength?: unknown } }[];
  } | null;
  const summary = inspection?.outputs?.[0];
  if (inspection?.operationRef !== "media.operation-slice.inspect-artifact-version" || inspection.outcome !== "SUCCEEDED"
    || !Array.isArray(inspection.outputs) || inspection.outputs.length !== 2
    || summary?.artifactType !== "authorized-artifact-version-summary"
    || summary.payload?.artifactId !== artifact.artifactId || summary.payload.versionId !== artifact.artifactVersionId
    || summary.payload.declaredByteLength !== file!.size) {
    throw new HostError("VERIFICATION_MISMATCH", 0, "The host did not confirm metadata for the exact artifact version and byte length.");
  }
  session = { ...session!, status: "COMPLETED", bytesReceived: file!.size };
  render("The host confirmed the exact artifact version. Registering the version…");
  try {
    const registered = await call("POST", "/dev/v1/intakes", { lineageId, artifactId: artifact.artifactId, artifactVersionId: artifact.artifactVersionId }) as Version & { deduplicated: boolean };
    if (registered.artifactId !== artifact.artifactId || registered.artifactVersionId !== artifact.artifactVersionId
      || registered.sha256 !== fileSha || registered.sizeBytes !== file!.size) {
      throw new HostError("VERIFICATION_MISMATCH", 0, "The intake receipt does not match the exact artifact version and uploaded bytes.");
    }
    registerStatus.textContent = registered.deduplicated
      ? `This exact content is already version ${registered.versionNumber}; no new version was created.`
      : `Registered as version ${registered.versionNumber}.`;
  } catch (error) {
    if (signal.aborted) return;
    registerStatus.textContent = error instanceof HostError ? `Intake not confirmed (${error.code}): ${error.message}` : "Intake not confirmed.";
    render("Upload completed, but the exact intake version is unconfirmed.");
    return;
  }
  clearUploadCheckpoint();
  await refreshVersions();
  if (!signal.aborted) render("Upload complete.");
}

async function refreshVersions(): Promise<void> {
  const rows: HTMLTableRowElement[] = [];
  const requestedLineage = lineageId;
  const identity = context;
  const addRow = (cells: string[], span = 0): HTMLTableRowElement => {
    const row = document.createElement("tr");
    for (const text of cells) { const cell = document.createElement("td"); cell.textContent = text; if (span) cell.colSpan = span; row.append(cell); }
    rows.push(row);
    return row;
  };
  try {
    const view = await call("GET", `/dev/v1/intakes/${encodeURIComponent(requestedLineage)}`) as {
      scope?: unknown; lineageId?: unknown; establishesApproval?: unknown; versions?: Version[];
    };
    if (identity !== context || requestedLineage !== lineageId) return;
    if (view?.scope !== "DEV_ONLY" || view.lineageId !== requestedLineage || view.establishesApproval !== false
      || !Array.isArray(view.versions) || view.versions.some((version) => !version || version.lineageId !== requestedLineage
        || typeof version.artifactId !== "string" || !OPAQUE_ID.test(version.artifactId)
        || typeof version.artifactVersionId !== "string" || !OPAQUE_ID.test(version.artifactVersionId)
        || DIGEST_VERSION_ID.test(version.artifactVersionId) || typeof version.sha256 !== "string"
        || !/^[0-9a-f]{64}$/u.test(version.sha256) || !Number.isSafeInteger(version.sizeBytes) || version.sizeBytes < 1)) {
      throw new HostError("INVALID_RESPONSE", 200, "The host did not return the requested lineage and exact version IDs.");
    }
    latestVersion = view.versions[view.versions.length - 1] ?? null;
    for (const version of view.versions) {
      const streams = (version.probe?.streams ?? []).map((s) => `${s.codecType}: ${s.codecName}`).join(", ");
      const duration = version.probe?.format?.durationSeconds;
      const processing = version.processingAdmission.usableForProcessing
        ? "Usable: rights statement present"
        : `Not usable: ${version.processingAdmission.reasons.join(", ") || version.processingAdmission.verdict}`;
      const row = addRow([`v${version.versionNumber}`, version.parentArtifactVersionId ? `${version.parentArtifactVersionId.slice(7, 19)}…` : "none",
        `${version.sha256.slice(0, 16)}…`, mib(version.sizeBytes), duration === undefined ? "n/a" : `${duration.toFixed(2)} s`, streams || "n/a", processing, `${version.artifactId} / ${version.artifactVersionId}`]);
      row.dataset.artifactId = version.artifactId;
      row.dataset.artifactVersionId = version.artifactVersionId;
    }
  } catch (error) {
    if (identity !== context || requestedLineage !== lineageId) return;
    latestVersion = null;
    rows.length = 0;
    addRow([error instanceof HostError && error.status === 404 ? "No version registered yet." : "Versions could not be read."], 8);
  }
  versionsBody.replaceChildren(...rows);   // swap in one step: the table is never observed half-empty
  setButtons();
}

byId<HTMLFormElement>("upload-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!file || !context || running || readingVersions) return;
  const requestedLineage = lineageInput.value.trim();
  if (!LINEAGE_ID.test(requestedLineage)) { showError("The lineage name is not valid."); lineageInput.focus(); return; }
  const { signal } = connection;
  const selectedFile = file;
  lineageId = requestedLineage;
  showError(""); registerStatus.textContent = ""; running = true; setButtons();
  try {
    if (checkpointProblem) throw new HostError("CHECKPOINT_UNAVAILABLE", 0, checkpointProblem);
    render("Hashing the file in this browser before upload…");
    const digest = await hashFileSha256(selectedFile, signal);
    signal.throwIfAborted();
    fileSha = digest;
    const body = { tenantId: context.tenantId, principalId: context.principalId, fileName: selectedFile.name.slice(0, 200) || "upload",
      contentType: selectedFile.type || "application/octet-stream", expectedSizeBytes: selectedFile.size, expectedSha256: fileSha,
      classification: "INTERNAL", retention: "P30D", metadata: { scope: "DEV_ONLY", surface: "resumable-upload-page" } };
    const requestId = `resumable-${fileSha.slice(0, 48)}`;
    const fileFingerprint = fingerprintFile(fileSha, selectedFile);
    const identityBinding = fingerprintIdentity(context);
    const lineageBinding = fingerprintLineage(requestedLineage);
    if (checkpoint) {
      if (checkpoint.identityBinding !== identityBinding) {
        throw new HostError("UPLOAD_IDENTITY_MISMATCH", 403, "The saved upload belongs to a different DEV_ONLY identity.");
      }
      if (checkpoint.lineageBinding !== lineageBinding) {
        throw new HostError("UPLOAD_REQUEST_MISMATCH", 409, "Use the saved lineage name to continue this upload.");
      }
      if (checkpoint.requestId !== requestId || checkpoint.fileFingerprint !== fileFingerprint) {
        throw new HostError("UPLOAD_FILE_MISMATCH", 409, "Reselect the exact file used for the saved upload; no upload request was sent.");
      }
    } else {
      checkpoint = {
        version: 1, identityBinding, lineageBinding, requestId, fileFingerprint,
      };
      saveUploadCheckpoint(checkpoint);
    }
    let uploadId = checkpoint.uploadId;
    let sessionWasRead = false;
    if (!uploadId) {
      for (;;) {
        signal.throwIfAborted();
        try {
          const createdValue = await call("POST", "/api/v1/artifacts/uploads", body,
            { "Idempotency-Key": checkpoint.requestId }) as { uploadId?: unknown } | null;
          if (typeof createdValue?.uploadId !== "string" || !OPAQUE_ID.test(createdValue.uploadId)) {
            throw new HostError("INVALID_RESPONSE", 200, "The host did not return a valid upload session ID.");
          }
          const created = exactSession(createdValue, createdValue.uploadId);
          uploadId = created.uploadId;
          saveUploadCheckpoint({ ...checkpoint, uploadId });
          session = created;
          break;
        } catch (error) {
          if (error instanceof HostError && error.code === "HOST_UNREACHABLE") { await delay(500); continue; }
          throw error;
        }
      }
    } else {
      session = await readSession(uploadId);
      sessionWasRead = true;
    }
    running = false;
    render(session.nextChunkIndex > 0 ? `Found a session at ${mib(session.bytesReceived)}; continuing from the server offset.` : "Upload session opened.");
    // A stored upload ID already had an authoritative GET above; new sessions get one before sending chunks.
    await transfer(!sessionWasRead);
  } catch (error) {
    if (signal.aborted) return;
    showError(error instanceof HostError ? `${error.code}: ${error.message}` : error instanceof Error ? error.message : "Could not start the upload.");
    running = false; setButtons();
  }
});
loadVersionsButton.addEventListener("click", async () => {
  if (!context || running || readingVersions || session?.status === "OPEN") return;
  const requestedLineage = lineageInput.value.trim();
  if (!LINEAGE_ID.test(requestedLineage)) { showError("The lineage name is not valid."); lineageInput.focus(); return; }
  const identity = context;
  lineageId = requestedLineage;
  latestVersion = null;
  versionsBody.replaceChildren();
  readingVersions = true;
  showError("");
  registerStatus.textContent = "Loading versions…";
  rightsStatus.textContent = "";
  setButtons();
  await refreshVersions();
  if (identity === context) {
    readingVersions = false;
    registerStatus.textContent = latestVersion ? `Loaded versions for ${requestedLineage}.` : "";
    setButtons();
  }
});
pauseButton.addEventListener("click", () => { paused = true; pauseButton.disabled = true; render("Pausing after the current chunk…"); });
resumeButton.addEventListener("click", () => { void transfer(); });

byId<HTMLFormElement>("rights-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!latestVersion || !context || readingVersions) return;
  const version = latestVersion;
  const identity = context;
  const { signal } = connection;
  const basis = basisInput.value.trim();
  readingVersions = true;
  setButtons();
  const tuple = attestationAttemptKey(identity, version);
  const listingPath = `/dev/v1/rights/artifacts/${version.artifactId}/versions/${version.artifactVersionId}/attestations`;
  const expected = { artifactId: version.artifactId, artifactVersionId: version.artifactVersionId,
    sha256: version.sha256, principalId: identity.principalId, basis };
  const verifiedStatus = (attestationId: string): string =>
    `Verified statement ${attestationId} for ${version.artifactId} / ${version.artifactVersionId} (SHA-256 ${version.sha256}); PROCESSING is ADMITTED. DEV_ONLY; this does not establish approval.`;
  const unknownStatus = (details: string): string =>
    `Statement outcome unknown for version ${version.versionNumber}: ${details} Processing remains unconfirmed. No automatic retry was sent; submit again to re-read this exact version before deciding whether a new statement is needed.`;
  try {
    // Keep preflight, marker check, POST and reconciliation inside one cross-tab lock.
    const outcome = await withRightsAttemptLock(tuple, async () => {
      if (signal.aborted || identity !== context) return { kind: "unknown" as const, details: "The signed-in context changed before submission." };
      let preflight: unknown;
      try { preflight = await call("GET", listingPath); }
      catch (error) {
        return { kind: "unknown" as const,
          details: `The exact-version preflight could not be completed (${error instanceof HostError ? error.code : "READBACK_FAILED"}).` };
      }
      let existingId: string | null;
      try { existingId = findExactProcessingAttestationReadback(preflight, expected); }
      catch (error) {
        try { markRightsAttemptPending(tuple); }
        catch { /* No POST follows an unverifiable exact-version readback. */ }
        return { kind: "unknown" as const,
          details: error instanceof Error ? error.message : "The exact-version preflight could not be verified." };
      }
      if (existingId) {
        clearRightsAttemptPending(tuple);
        return { kind: "verified" as const, attestationId: existingId };
      }
      let markerExists: boolean;
      try { markerExists = hasRightsAttemptMarker(tuple); }
      catch (error) {
        return { kind: "unknown" as const, details: error instanceof Error ? error.message : "The shared retry guard could not be verified." };
      }
      if (markerExists) {
        return { kind: "unknown" as const,
          details: "An earlier statement may still be committing; the shared marker prevents a duplicate POST." };
      }
      try { markRightsAttemptPending(tuple); }
      catch (error) {
        return { kind: "unknown" as const, details: error instanceof Error ? error.message : "The shared retry guard could not be stored." };
      }

      try {
        const receipt = await call("POST", "/dev/v1/rights/attestations", { artifactId: version.artifactId,
          artifactVersionId: version.artifactVersionId, statementKind: "MEDIA_RIGHTS", scopes: ["PROCESSING"], basis });
        rightsStatus.textContent = `Statement created for version ${version.versionNumber}. Reading its exact record and admission…`;
        const listing = await call("GET", listingPath);
        const attestationId = verifyExactProcessingAttestationReadback(receipt, listing, expected);
        clearRightsAttemptPending(tuple);
        return { kind: "verified" as const, attestationId };
      } catch (error) {
        if (signal.aborted) {
          return { kind: "unknown" as const, details: "The request was interrupted; the shared marker remains for exact-version reconciliation." };
        }
        const definiteRejection = error instanceof HostError && error.status >= 400 && error.status < 500 && error.status !== 408;
        if (definiteRejection) {
          clearRightsAttemptPending(tuple);
          return { kind: "rejected" as const, code: error.code, details: error.message };
        }
        try {
          const listing = await call("GET", listingPath);
          const attestationId = findExactProcessingAttestationReadback(listing, expected);
          if (attestationId) {
            clearRightsAttemptPending(tuple);
            return { kind: "verified" as const, attestationId };
          }
        } catch { /* Keep the shared marker when exact-version readback cannot prove admission. */ }
        return { kind: "unknown" as const,
          details: error instanceof Error ? error.message : "The host could not confirm the exact statement." };
      }
    });
    if (signal.aborted || identity !== context) return;
    if (outcome.kind === "verified") {
      rightsStatus.textContent = verifiedStatus(outcome.attestationId);
      await refreshVersions();
    } else if (outcome.kind === "rejected") {
      rightsStatus.textContent = `Not recorded (${outcome.code}): ${outcome.details}`;
    } else {
      rightsStatus.textContent = unknownStatus(outcome.details);
    }
  } catch (error) {
    if (signal.aborted) return;
    rightsStatus.textContent = unknownStatus(error instanceof Error ? error.message : "The shared retry guard could not be acquired.");
  } finally {
    readingVersions = false;
    setButtons();
  }
});
if (checkpoint) render("A tab-local upload is available. Sign in as the same DEV_ONLY identity, reselect the same file and re-enter its original lineage to resume.");
else if (checkpointProblem) showError(checkpointProblem);
setButtons();
