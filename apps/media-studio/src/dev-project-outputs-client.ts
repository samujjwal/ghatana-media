import {
  DevContentError,
  DevOutputsHostError,
  type DevProjectOutputsPort,
  type DevArtifactContentRequest,
  type DevExportRequest,
  type DevRenderRequest,
} from "@audio-video/ui/screens";
import {
  MediaDevOnlyProjectRenderClient,
  MediaDevOnlyRenderResponseError,
} from "@audio-video/client/dev-project-render";
import { MediaClientError, MediaOperationAmbiguousError } from "@audio-video/client/http-core";

type JsonRecord = Record<string, unknown>;
type ReviewCommentRequest = Parameters<DevProjectOutputsPort["addReviewComment"]>[1];
type ReviewAssignRequest = Parameters<DevProjectOutputsPort["assignReviewer"]>[1];
type ReviewRevokeRequest = Parameters<DevProjectOutputsPort["revokeReviewAssignment"]>[2];
type ReviewDecisionRequest = Parameters<DevProjectOutputsPort["recordReviewDecision"]>[1];
const isRecord = (value: unknown): value is JsonRecord =>
  !!value && typeof value === "object" && !Array.isArray(value);
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const OPAQUE_ARTIFACT_VERSION = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const REVIEW_COMMENT_KEYS = new Set(["requestId", "expectedCaseRevision", "text", "disposition"]);
const REVIEW_ASSIGN_KEYS = new Set([
  "requestId", "expectedCaseRevision", "reviewerPrincipalId", "scopes", "expiresAt",
]);
const REVIEW_REVOKE_KEYS = new Set(["requestId", "expectedCaseRevision"]);
const REVIEW_DECISION_KEYS = new Set([
  "requestId", "expectedCaseRevision", "decision", "reason", "confirmed", "scope",
]);
const REVIEW_SCOPES = new Set(["QUALITY", "RIGHTS", "PROVENANCE", "APPROVAL"]);

function pathSegment(value: string, label: string): string {
  if (!OPAQUE_ID.test(value)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, `${label} must be a bounded opaque identifier.`);
  }
  return encodeURIComponent(value);
}

function exactReviewCommentRequest(value: ReviewCommentRequest): ReviewCommentRequest {
  const candidate: unknown = value;
  if (!isRecord(candidate)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review comment requests accept only requestId, expectedCaseRevision, text, and disposition.");
  }
  const keys = Object.keys(candidate);
  if (keys.length !== REVIEW_COMMENT_KEYS.size || keys.some((key) => !REVIEW_COMMENT_KEYS.has(key))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review comment requests accept only requestId, expectedCaseRevision, text, and disposition.");
  }
  if (typeof candidate.requestId !== "string" || !OPAQUE_ID.test(candidate.requestId)
    || !Number.isSafeInteger(candidate.expectedCaseRevision) || Number(candidate.expectedCaseRevision) < 0
    || typeof candidate.text !== "string"
    || !["OPEN", "RESOLVED", "NEEDS_OWNER_RESPONSE"].includes(String(candidate.disposition))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, "Review comment request is invalid.");
  }
  return {
    requestId: candidate.requestId,
    expectedCaseRevision: candidate.expectedCaseRevision as number,
    text: candidate.text,
    disposition: candidate.disposition as ReviewCommentRequest["disposition"],
  };
}

function exactReviewDecisionRequest(value: ReviewDecisionRequest): ReviewDecisionRequest {
  const candidate: unknown = value;
  if (!isRecord(candidate)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review decisions accept only requestId, expectedCaseRevision, decision, reason, confirmed, and scope.");
  }
  const keys = Object.keys(candidate);
  if (keys.length !== REVIEW_DECISION_KEYS.size || keys.some((key) => !REVIEW_DECISION_KEYS.has(key))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review decisions accept only requestId, expectedCaseRevision, decision, reason, confirmed, and scope.");
  }
  if (typeof candidate.requestId !== "string" || !OPAQUE_ID.test(candidate.requestId)
    || !Number.isSafeInteger(candidate.expectedCaseRevision) || Number(candidate.expectedCaseRevision) < 0
    || !["ACCEPT", "REJECT", "REQUEST_CHANGES", "DEFER"].includes(String(candidate.decision))
    || typeof candidate.reason !== "string" || candidate.confirmed !== true
    || !["QUALITY", "RIGHTS", "PROVENANCE", "APPROVAL"].includes(String(candidate.scope))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, "Review decision request is invalid.");
  }
  return {
    requestId: candidate.requestId,
    expectedCaseRevision: candidate.expectedCaseRevision as number,
    decision: candidate.decision as ReviewDecisionRequest["decision"],
    reason: candidate.reason,
    confirmed: true,
    scope: candidate.scope as ReviewDecisionRequest["scope"],
  };
}

function exactReviewAssignRequest(value: ReviewAssignRequest): ReviewAssignRequest {
  const candidate: unknown = value;
  if (!isRecord(candidate)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review assignments accept only requestId, expectedCaseRevision, reviewerPrincipalId, scopes, and expiresAt.");
  }
  const keys = Object.keys(candidate);
  if (keys.length !== REVIEW_ASSIGN_KEYS.size || keys.some((key) => !REVIEW_ASSIGN_KEYS.has(key))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review assignments accept only requestId, expectedCaseRevision, reviewerPrincipalId, scopes, and expiresAt.");
  }
  const scopes = candidate.scopes;
  if (typeof candidate.requestId !== "string" || !OPAQUE_ID.test(candidate.requestId)
    || !Number.isSafeInteger(candidate.expectedCaseRevision) || Number(candidate.expectedCaseRevision) < 0
    || typeof candidate.reviewerPrincipalId !== "string" || !OPAQUE_ID.test(candidate.reviewerPrincipalId)
    || !Array.isArray(scopes) || scopes.length === 0 || scopes.length > REVIEW_SCOPES.size
    || scopes.some((scope) => typeof scope !== "string" || !REVIEW_SCOPES.has(scope))
    || new Set(scopes).size !== scopes.length
    || typeof candidate.expiresAt !== "string" || candidate.expiresAt.trim().length === 0) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, "Review assignment request is invalid.");
  }
  return {
    requestId: candidate.requestId,
    expectedCaseRevision: candidate.expectedCaseRevision as number,
    reviewerPrincipalId: candidate.reviewerPrincipalId,
    scopes: [...scopes] as ReviewAssignRequest["scopes"],
    expiresAt: candidate.expiresAt,
  };
}

function exactReviewRevokeRequest(value: ReviewRevokeRequest): ReviewRevokeRequest {
  const candidate: unknown = value;
  if (!isRecord(candidate)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review revocations accept only requestId and expectedCaseRevision.");
  }
  const keys = Object.keys(candidate);
  if (keys.length !== REVIEW_REVOKE_KEYS.size || keys.some((key) => !REVIEW_REVOKE_KEYS.has(key))) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400,
      "Review revocations accept only requestId and expectedCaseRevision.");
  }
  if (typeof candidate.requestId !== "string" || !OPAQUE_ID.test(candidate.requestId)
    || !Number.isSafeInteger(candidate.expectedCaseRevision) || Number(candidate.expectedCaseRevision) < 0) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, "Review revocation request is invalid.");
  }
  return {
    requestId: candidate.requestId,
    expectedCaseRevision: candidate.expectedCaseRevision as number,
  };
}

function readErrorEnvelope(payload: unknown): { code: string; message: string; details?: JsonRecord } {
  const envelope = isRecord(payload) && isRecord(payload.error) ? payload.error : null;
  return {
    code: envelope && typeof envelope.code === "string" ? envelope.code : "INVALID_RESPONSE",
    message: envelope && typeof envelope.message === "string" ? envelope.message : "The Media host refused the request.",
    ...(envelope && isRecord(envelope.details) ? { details: envelope.details } : {}),
  };
}

/** One same-origin DEV_ONLY adapter for project render, review, export and exact artifact bytes. */
export function createMediaStudioDevProjectOutputsPort(
  accessToken: string | null | (() => string | null | Promise<string | null>),
  tenantId: string | null,
  principalId: string | null,
  fetchImpl: typeof fetch,
  baseUrl = "http://127.0.0.1",
): DevProjectOutputsPort {
  const identity = async (): Promise<{ token: string; tenant: string }> => {
    const tokenValue = typeof accessToken === "function" ? await accessToken() : accessToken;
    const token = tokenValue?.trim();
    const tenant = tenantId?.trim();
    if (!token || !tenant) {
      throw new DevOutputsHostError("UNAUTHENTICATED", 401, "This DEV_ONLY operation requires the host bearer and tenant context.");
    }
    return { token, tenant };
  };

  const request = async (path: string, method: "GET" | "POST", body?: unknown) => {
    const { token, tenant } = await identity();

    const headers = new Headers({
      Accept: "application/json",
      Authorization: `Bearer ${token}`,
      "X-Tenant-ID": tenant,
    });
    if (body !== undefined) headers.set("Content-Type", "application/json");

    let response: Response;
    try {
      response = await fetchImpl(path, {
        method,
        headers,
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        mode: "same-origin",
      });
    } catch {
      throw new DevOutputsHostError("OUTCOME_UNKNOWN", 0, "The review host did not return a response.");
    }

    let payload: unknown;
    try {
      payload = await response.json();
    } catch {
      const ambiguousWrite = method === "POST" && (response.ok || response.status >= 500);
      if (ambiguousWrite) {
        throw new DevOutputsHostError("OUTCOME_UNKNOWN", response.status,
          "The Media host may have accepted this write, but its response could not be read. Reconcile the request before retrying.");
      }
      throw new DevOutputsHostError("INVALID_RESPONSE", response.status, "The Media host returned invalid JSON.");
    }
    if (!response.ok) {
      const failure = readErrorEnvelope(payload);
      throw new DevOutputsHostError(failure.code, response.status, failure.message, failure.details);
    }
    return { status: response.status, body: payload };
  };

  const projectRenderClient = principalId?.trim() && tenantId?.trim()
    ? new MediaDevOnlyProjectRenderClient({
      baseUrl,
      tenantId: tenantId.trim(),
      defaultHeaders: { "X-Principal-Id": principalId.trim() },
      getAccessToken: async () => (await identity()).token,
      fetchImpl: (input, init) => fetchImpl(input, {
        ...init,
        credentials: "omit",
        cache: "no-store",
        mode: "same-origin",
      }),
    })
    : null;

  const renderFailure = (failure: unknown): DevOutputsHostError => {
    if (failure instanceof DevOutputsHostError) return failure;
    if (failure instanceof MediaOperationAmbiguousError) {
      return new DevOutputsHostError("OUTCOME_UNKNOWN", 0,
        "The render request may have reached Media, but no authoritative result was returned.");
    }
    if (failure instanceof MediaClientError) {
      return new DevOutputsHostError(failure.detail.code, failure.statusCode ?? 0, failure.detail.message);
    }
    if (failure instanceof MediaDevOnlyRenderResponseError) {
      return new DevOutputsHostError("INVALID_RESPONSE", failure.statusCode,
        "The Media host returned a render result that did not match the requested exact revision.");
    }
    if (failure instanceof TypeError && failure.message.startsWith("Canonical Media DEV_ONLY")) {
      return new DevOutputsHostError("INVALID_RESPONSE", 0,
        "The Media host returned a render result that did not match the requested exact revision.");
    }
    if (failure instanceof SyntaxError) {
      return new DevOutputsHostError("INVALID_RESPONSE", 0,
        "The Media host returned a render response that could not be decoded.");
    }
    return new DevOutputsHostError("OUTCOME_UNKNOWN", 0,
      "The Media host did not return an authoritative render result.");
  };

  const renderClient = (): MediaDevOnlyProjectRenderClient => {
    if (!projectRenderClient) {
      throw new DevOutputsHostError("CALLER_CONTEXT_UNAVAILABLE", 401,
        "Render readback requires the host-verified tenant and principal. No render request was sent.");
    }
    return projectRenderClient;
  };

  const readArtifactContent = async (content: DevArtifactContentRequest) => {
    let identityValue: { token: string; tenant: string };
    try { identityValue = await identity(); }
    catch (error) {
      const failure = error instanceof DevOutputsHostError ? error : null;
      throw new DevContentError(failure?.code ?? "UNAUTHENTICATED", failure?.status ?? 401,
        failure?.message ?? "This DEV_ONLY content read requires the host bearer and tenant context.");
    }
    const { token, tenant } = identityValue;
    if (!OPAQUE_ID.test(content.artifactId)
      || !OPAQUE_ARTIFACT_VERSION.test(content.artifactVersionId)
      || /^(?:[0-9a-f]{64}|sha256:[0-9a-f]{64})$/u.test(content.artifactVersionId)
      || !SHA256.test(content.sha256)
      || !Number.isSafeInteger(content.maxBytes) || content.maxBytes < 1) {
      throw new DevContentError("INVALID_REQUEST", 400, "Content reads require one exact opaque version, SHA-256 and positive byte limit.");
    }

    const headers = new Headers({
      Accept: "application/octet-stream, application/json",
      Authorization: `Bearer ${token}`,
      "X-Tenant-ID": tenant,
      "If-Match": `sha256:${content.sha256}`,
    });
    let response: Response;
    try {
      const path = `/dev/v1/artifacts/${encodeURIComponent(content.artifactId)}/content?versionId=${encodeURIComponent(content.artifactVersionId)}`;
      response = await fetchImpl(path, {
        method: "GET",
        headers,
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        mode: "same-origin",
      });
    } catch {
      throw new DevContentError("OUTCOME_UNKNOWN", 0, "The content host did not return a response. Nothing is shown or saved.");
    }

    if (response.status !== 200) {
      let payload: unknown;
      try { payload = await response.json(); }
      catch { throw new DevContentError("INVALID_RESPONSE", response.status, "The content host returned an invalid error response."); }
      const failure = readErrorEnvelope(payload);
      throw new DevContentError(failure.code, response.status, failure.message);
    }

    const declaredLength = response.headers.get("Content-Length");
    if (declaredLength && /^\d+$/u.test(declaredLength) && Number(declaredLength) > content.maxBytes) {
      await response.body?.cancel().catch(() => undefined);
      throw new DevContentError("CONTENT_TOO_LARGE", response.status,
        `The host declared more than ${content.maxBytes} bytes; the body was refused.`);
    }
    const contentType = response.headers.get("Content-Type");
    const reader = response.body?.getReader();
    if (!reader) return { status: response.status, contentType, bytes: new Uint8Array() };

    const chunks: Uint8Array[] = [];
    let size = 0;
    try {
      for (;;) {
        const next = await reader.read();
        if (next.done) break;
        size += next.value.byteLength;
        if (size > content.maxBytes) {
          await reader.cancel().catch(() => undefined);
          throw new DevContentError("CONTENT_TOO_LARGE", response.status,
            `The host returned more than ${content.maxBytes} bytes; the body was refused.`);
        }
        chunks.push(next.value);
      }
    } catch (error) {
      if (error instanceof DevContentError) throw error;
      throw new DevContentError("OUTCOME_UNKNOWN", 0, "The exact content read was interrupted. Nothing is shown or saved.");
    }
    const bytes = new Uint8Array(size);
    let offset = 0;
    for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
    return { status: response.status, contentType, bytes };
  };

  return {
    principalId: principalId?.trim() || undefined,
    requestRender: async (projectId: string, render: DevRenderRequest) => {
      try {
        const result = await renderClient().renderProject(projectId, render);
        return { status: result.replayed ? 200 : 201, body: result };
      } catch (failure) {
        throw renderFailure(failure);
      }
    },
    getRender: async (projectId: string, renderId: string) => {
      try {
        const result = await renderClient().getRender(projectId, renderId);
        return { status: 200, body: result };
      } catch (failure) {
        throw renderFailure(failure);
      }
    },
    openReview: (subject) => request("/dev/v1/reviews", "POST", { subject }),
    getReview: (reviewCaseId) => request(`/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}`, "GET"),
    addReviewComment: async (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/comments`, "POST",
      exactReviewCommentRequest(payload)),
    recordReviewDecision: async (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/decisions`, "POST",
      exactReviewDecisionRequest(payload)),
    assignReviewer: async (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/assignments`, "POST",
      exactReviewAssignRequest(payload)),
    revokeReviewAssignment: async (reviewCaseId, assignmentId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/assignments/${pathSegment(assignmentId, "assignmentId")}/revoke`,
      "POST", exactReviewRevokeRequest(payload)),
    requestExport: (exportRequest: DevExportRequest) => request("/dev/v1/exports", "POST", exportRequest),
    getExport: (requestId: string) => request(`/dev/v1/exports/${pathSegment(requestId, "requestId")}`, "GET"),
    readArtifactContent,
  };
}
