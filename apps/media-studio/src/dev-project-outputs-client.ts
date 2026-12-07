import {
  DevContentError,
  DevOutputsHostError,
  type DevProjectOutputsPort,
  type DevArtifactContentRequest,
  type DevExportRequest,
  type DevRenderRequest,
} from "@audio-video/ui/screens";

type JsonRecord = Record<string, unknown>;
const isRecord = (value: unknown): value is JsonRecord =>
  !!value && typeof value === "object" && !Array.isArray(value);
const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const OPAQUE_ARTIFACT_VERSION = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;

function pathSegment(value: string, label: string): string {
  if (!OPAQUE_ID.test(value)) {
    throw new DevOutputsHostError("INVALID_REQUEST", 400, `${label} must be a bounded opaque identifier.`);
  }
  return encodeURIComponent(value);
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
  accessToken: string | null,
  tenantId: string | null,
  principalId: string | null,
  fetchImpl: typeof fetch,
): DevProjectOutputsPort {
  const identity = (): { token: string; tenant: string } => {
    const token = accessToken?.trim();
    const tenant = tenantId?.trim();
    if (!token || !tenant) {
      throw new DevOutputsHostError("UNAUTHENTICATED", 401, "This DEV_ONLY operation requires the host bearer and tenant context.");
    }
    return { token, tenant };
  };

  const request = async (path: string, method: "GET" | "POST", body?: unknown) => {
    const { token, tenant } = identity();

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
      throw new DevOutputsHostError("INVALID_RESPONSE", response.status, "The Media host returned invalid JSON.");
    }
    if (!response.ok) {
      const failure = readErrorEnvelope(payload);
      throw new DevOutputsHostError(failure.code, response.status, failure.message, failure.details);
    }
    return { status: response.status, body: payload };
  };

  const readArtifactContent = async (content: DevArtifactContentRequest) => {
    const { token, tenant } = (() => {
      try { return identity(); }
      catch (error) {
        const failure = error instanceof DevOutputsHostError ? error : null;
        throw new DevContentError(failure?.code ?? "UNAUTHENTICATED", failure?.status ?? 401,
          failure?.message ?? "This DEV_ONLY content read requires the host bearer and tenant context.");
      }
    })();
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
    requestRender: (projectId: string, render: DevRenderRequest) => request(
      `/dev/v1/projects/${pathSegment(projectId, "projectId")}/renders`, "POST", render),
    getRender: (projectId: string, renderId: string) => request(
      `/dev/v1/projects/${pathSegment(projectId, "projectId")}/renders/${pathSegment(renderId, "renderId")}`, "GET"),
    openReview: (subject) => request("/dev/v1/reviews", "POST", { subject }),
    getReview: (reviewCaseId) => request(`/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}`, "GET"),
    addReviewComment: (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/comments`, "POST", payload),
    recordReviewDecision: (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/decisions`, "POST", payload),
    assignReviewer: (reviewCaseId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/assignments`, "POST", payload),
    revokeReviewAssignment: (reviewCaseId, assignmentId, payload) => request(
      `/dev/v1/reviews/${pathSegment(reviewCaseId, "reviewCaseId")}/assignments/${pathSegment(assignmentId, "assignmentId")}/revoke`,
      "POST", payload),
    requestExport: (exportRequest: DevExportRequest) => request("/dev/v1/exports", "POST", exportRequest),
    getExport: (requestId: string) => request(`/dev/v1/exports/${pathSegment(requestId, "requestId")}`, "GET"),
    readArtifactContent,
  };
}
