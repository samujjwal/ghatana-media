/**
 * Purpose: DEV_ONLY loopback transport for exact recovered-job-output reconciliation.
 * Consumers: the local-development CLI; never the canonical production client.
 * Non-goals: provider dispatch, retry, or inference of package/job success.
 */
import {
  MediaClientError,
  MediaHttpTransport,
  MediaOperationAmbiguousError,
  safeIdentityHeader,
  type MediaTransportConfig,
} from "./http-core.js";

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const REQUEST_ID = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;
const SHA256 = /^sha256:[a-f0-9]{64}$/u;
const ARTIFACT_VERSION_REF = /^media-artifact-version:v1:([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)$/u;
const RESULT_FIELDS = [
  "operationRef", "outcome", "jobId", "requestId", "reconciliationRequestFingerprint",
  "reconciliationReceiptRef", "acceptedRequestSnapshotRef", "originalSubmissionFingerprint",
  "resolvedAttemptId", "jobVersion", "outputs", "observedAt",
] as const;

export interface DevOnlyRecoveredOutcomeRequest {
  readonly jobId: string;
  readonly requestId: string;
  readonly expectedJobVersion: number;
}

export interface DevOnlyRecoveredOutcomeResult {
  readonly operationRef: "media.operation-slice.reconcile-job-outcome";
  readonly outcome: "SUCCEEDED" | "UNKNOWN_OUTCOME";
  readonly jobId: string;
  readonly requestId: string;
  readonly reconciliationRequestFingerprint: string;
  readonly reconciliationReceiptRef: string;
  readonly acceptedRequestSnapshotRef: string;
  readonly originalSubmissionFingerprint: string;
  readonly resolvedAttemptId: string;
  readonly jobVersion: number;
  readonly outputs: readonly { readonly artifactVersionRef: string }[];
  readonly observedAt: string;
}

function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new TypeError("DEV_ONLY recovered-outcome result must be an object.");
  }
  return value as Record<string, unknown>;
}

function text(value: unknown, field: string, max = 384): string {
  if (typeof value !== "string" || value.length < 1 || value.length > max || value !== value.trim()
    || /[\u0000-\u001f\u007f]/u.test(value)) {
    throw new TypeError(`DEV_ONLY recovered-outcome ${field} is invalid.`);
  }
  return value;
}

function canonicalArtifactVersionRef(value: unknown): value is string {
  if (typeof value !== "string") return false;
  const match = ARTIFACT_VERSION_REF.exec(value);
  if (!match) return false;
  try {
    const decode = (encoded: string): { text: string; bytes: Uint8Array } => {
      const base64 = encoded.replace(/-/gu, "+").replace(/_/gu, "/");
      const padded = base64 + "=".repeat((4 - base64.length % 4) % 4);
      const binary = atob(padded);
      const bytes = Uint8Array.from(binary, (character) => character.charCodeAt(0));
      const decoded = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
      const canonical = btoa(String.fromCharCode(...new TextEncoder().encode(decoded)))
        .replace(/\+/gu, "-").replace(/\//gu, "_").replace(/=+$/gu, "");
      if (!decoded || bytes.length > 128 || /[\u0000-\u001f\u007f]/u.test(decoded) || canonical !== encoded) {
        throw new TypeError("invalid canonical artifact reference component");
      }
      return { text: decoded, bytes };
    };
    const artifactId = decode(match[1]!);
    const versionId = decode(match[2]!);
    return artifactId.text.trim().length > 0 && versionId.text.trim() === versionId.text
      && !/^sha256:[0-9a-f]{64}$/u.test(versionId.text) && !/^[0-9a-f]{64}$/u.test(versionId.text)
      && artifactId.bytes.length > 0 && versionId.bytes.length > 0;
  } catch {
    return false;
  }
}

function parseResult(input: unknown, request: DevOnlyRecoveredOutcomeRequest): DevOnlyRecoveredOutcomeResult {
  const value = object(input);
  if (Object.keys(value).length !== RESULT_FIELDS.length
    || RESULT_FIELDS.some((field) => !Object.hasOwn(value, field))) {
    throw new TypeError("DEV_ONLY recovered-outcome result fields do not match its declared schema.");
  }
  if (value.operationRef !== "media.operation-slice.reconcile-job-outcome"
    || !["SUCCEEDED", "UNKNOWN_OUTCOME"].includes(String(value.outcome))
    || value.jobId !== request.jobId || value.requestId !== request.requestId) {
    throw new TypeError("DEV_ONLY recovered-outcome result identity or outcome is invalid.");
  }
  const fingerprint = text(value.reconciliationRequestFingerprint, "reconciliationRequestFingerprint", 71);
  const originalFingerprint = text(value.originalSubmissionFingerprint, "originalSubmissionFingerprint", 71);
  if (!SHA256.test(fingerprint) || !SHA256.test(originalFingerprint)) {
    throw new TypeError("DEV_ONLY recovered-outcome result fingerprints are invalid.");
  }
  const outputs = value.outputs;
  if (!Array.isArray(outputs) || (value.outcome === "SUCCEEDED" && outputs.length !== 1)
    || (value.outcome === "UNKNOWN_OUTCOME" && outputs.length !== 0)
    || (value.outcome === "SUCCEEDED" && (() => {
      const output = outputs[0];
      return !output || typeof output !== "object" || Array.isArray(output)
        || Object.keys(output).length !== 1 || !Object.hasOwn(output, "artifactVersionRef")
        || !canonicalArtifactVersionRef((output as Record<string, unknown>).artifactVersionRef);
    })())) {
    throw new TypeError("DEV_ONLY recovered-outcome outputs contradict the owner outcome.");
  }
  const observedAt = text(value.observedAt, "observedAt", 64);
  if (!Number.isFinite(Date.parse(observedAt))) {
    throw new TypeError("DEV_ONLY recovered-outcome observedAt is invalid.");
  }
  const jobVersion = value.jobVersion;
  if (!Number.isSafeInteger(jobVersion) || (jobVersion as number) < 1) {
    throw new TypeError("DEV_ONLY recovered-outcome jobVersion is invalid.");
  }
  return {
    operationRef: "media.operation-slice.reconcile-job-outcome",
    outcome: value.outcome as DevOnlyRecoveredOutcomeResult["outcome"],
    jobId: request.jobId,
    requestId: request.requestId,
    reconciliationRequestFingerprint: fingerprint,
    reconciliationReceiptRef: text(value.reconciliationReceiptRef, "reconciliationReceiptRef"),
    acceptedRequestSnapshotRef: text(value.acceptedRequestSnapshotRef, "acceptedRequestSnapshotRef"),
    originalSubmissionFingerprint: originalFingerprint,
    resolvedAttemptId: text(value.resolvedAttemptId, "resolvedAttemptId"),
    jobVersion: jobVersion as number,
    outputs: outputs as DevOnlyRecoveredOutcomeResult["outputs"],
    observedAt,
  };
}

/** DEV_ONLY, loopback-only adapter; not a canonical or production reconciliation route. */
export class MediaDevOnlyRecoveredOutcomeClient {
  private readonly transport: MediaHttpTransport;
  private readonly tenantId: string;
  private readonly principalId: string;

  public constructor(config: MediaTransportConfig) {
    const endpoint = new URL(config.baseUrl);
    if (!new Set(["localhost", "127.0.0.1", "[::1]"]).has(endpoint.hostname.toLowerCase())) {
      throw new Error("DEV_ONLY recovered-outcome reconciliation requires a loopback Media endpoint.");
    }
    this.transport = new MediaHttpTransport(config);
    this.tenantId = this.transport.tenantId;
    const principal = Object.entries(this.transport.callerDefaultHeaders())
      .find(([name]) => name.toLowerCase() === "x-principal-id")?.[1];
    this.principalId = safeIdentityHeader("principalId", principal) ?? "";
    if (!this.principalId) {
      throw new Error("DEV_ONLY recovered-outcome reconciliation requires the caller's X-Principal-Id scope header.");
    }
  }

  public async reconcile(request: DevOnlyRecoveredOutcomeRequest,
    signal?: AbortSignal): Promise<DevOnlyRecoveredOutcomeResult> {
    const jobId = safeIdentityHeader("jobId", request?.jobId) ?? "";
    if (!OPAQUE_ID.test(jobId) || !REQUEST_ID.test(request.requestId)
      || !Number.isSafeInteger(request.expectedJobVersion) || request.expectedJobVersion < 1) {
      throw new Error("Recovered-outcome request requires an opaque jobId, requestId, and positive safe expectedJobVersion.");
    }
    const path = `/dev/v1/jobs/${encodeURIComponent(jobId)}/reconcile-outcome`;
    let dispatched = false;
    try {
      return await this.transport.request("POST", path,
        { requestId: request.requestId, expectedJobVersion: request.expectedJobVersion },
        { parse: (input) => parseResult(input, request) }, signal, {}, () => { dispatched = true; });
    } catch (failure) {
      const definitive = failure instanceof MediaClientError
        && [400, 401, 403, 404, 409, 422].includes(failure.statusCode ?? 0);
      if (dispatched && !definitive) {
        throw new MediaOperationAmbiguousError(path, failure, { requestId: request.requestId });
      }
      throw failure;
    }
  }
}

export function createMediaDevOnlyRecoveredOutcomeClient(config: MediaTransportConfig): MediaDevOnlyRecoveredOutcomeClient {
  return new MediaDevOnlyRecoveredOutcomeClient(config);
}
