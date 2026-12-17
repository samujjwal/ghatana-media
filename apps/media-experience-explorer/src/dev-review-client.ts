/** Typed refusal from the DEV_ONLY review host; `status` 0 means no response could be observed. */
export class DevReviewHostError extends Error {
  constructor(readonly code: string, readonly status: number, message: string) {
    super(message);
    this.name = "DevReviewHostError";
  }
}

// eslint-disable-next-line @typescript-eslint/no-explicit-any
export interface DevReviewResponse { readonly status: number; readonly body: any }

export interface DevReviewDecisionAttempt {
  readonly caseId: string;
  readonly subjectReference: string;
  readonly expectedCaseRevision: number;
  readonly requestId: string;
  readonly principalId: string;
  readonly decision: string;
  readonly scope: string;
  readonly reason: string;
}

/** A confirmation belongs to the displayed subject, revision, identity and exact decision intent. */
export function devReviewConfirmationKey(intent: Omit<DevReviewDecisionAttempt, "requestId"> & { readonly currentness: string }): string {
  return JSON.stringify([intent.caseId, intent.subjectReference, intent.expectedCaseRevision, intent.principalId,
    intent.currentness, intent.decision, intent.scope, intent.reason]);
}

/** Bind the append receipt and independently read record to the submitted, exact review subject. */
export function requireDevReviewDecisionReadback(
  response: DevReviewResponse, readback: DevReviewResponse, expected: DevReviewDecisionAttempt,
): void {
  const receipt = response.body;
  const found = readback.body;
  const saved = Array.isArray(found?.records)
    ? found.records.find((record: DevReviewResponse["body"]) => record?.appendRecordId === receipt?.appendRecordId)
    : undefined;
  const revision = expected.expectedCaseRevision + 1;
  if ((response.status !== 201 && response.status !== 200) || readback.status !== 200
    || receipt?.scope !== "DEV_ONLY" || receipt.establishesApproval !== false
    || receipt.reviewCaseId !== expected.caseId || receipt.requestId !== expected.requestId
    || receipt.subject?.reference !== expected.subjectReference || receipt.caseRevision !== revision
    || typeof receipt.appendRecordId !== "string" || !receipt.appendRecordId
    || receipt.replayed !== (response.status === 200)
    || found?.reviewCaseId !== expected.caseId || found.subject?.reference !== expected.subjectReference
    || !Number.isSafeInteger(found.caseRevision) || found.caseRevision < revision
    || saved?.kind !== "DECISION" || saved.requestId !== expected.requestId || saved.caseRevision !== revision
    || saved.principalId !== expected.principalId || saved.decision !== expected.decision
    || saved.scope !== expected.scope || saved.reason !== expected.reason) {
    throw new DevReviewHostError("OUTCOME_UNKNOWN", response.status, "The exact decision readback could not be verified.");
  }
}

/** Verify revocation against the exact case and independently read assignment. */
export function requireDevReviewRevocationReadback(
  response: DevReviewResponse, readback: DevReviewResponse,
  expected: { caseId: string; subjectReference: string; assignmentId: string; reviewerId: string },
): void {
  const receipt = response.body;
  const found = readback.body;
  const assignment = receipt?.assignment;
  const saved = Array.isArray(found?.assignments)
    ? found.assignments.find((item: DevReviewResponse["body"]) => item?.assignmentId === expected.assignmentId) : undefined;
  if (response.status !== 200 || readback.status !== 200 || receipt?.scope !== "DEV_ONLY"
    || receipt.establishesApproval !== false || receipt.reviewCaseId !== expected.caseId
    || assignment?.assignmentId !== expected.assignmentId || assignment.reviewerPrincipalId !== expected.reviewerId
    || assignment.status !== "REVOKED" || !Number.isSafeInteger(assignment.assignmentVersion)
    || found?.reviewCaseId !== expected.caseId || found.subject?.reference !== expected.subjectReference
    || saved?.status !== "REVOKED" || saved.reviewerPrincipalId !== expected.reviewerId
    || saved.assignmentVersion !== assignment.assignmentVersion) {
    throw new DevReviewHostError("OUTCOME_UNKNOWN", response.status, "The exact assignment revocation could not be verified.");
  }
}

/**
 * Loopback fetch adapter for the DEV_ONLY versioned review routes. The token is read from page memory per call and never
 * stored; a response that cannot be read is an unknown outcome and the page does not retry on its own.
 */
export interface DevReviewClient {
  getContext(): Promise<DevReviewResponse>;
  listAssigned(): Promise<DevReviewResponse>;
  getCase(caseId: string): Promise<DevReviewResponse>;
  getVersions(caseId: string): Promise<DevReviewResponse>;
  getLineage(lineageId: string): Promise<DevReviewResponse>;
  openReview(artifactId: string, artifactVersionId: string): Promise<DevReviewResponse>;
  comment(caseId: string, body: unknown): Promise<DevReviewResponse>;
  decide(caseId: string, body: unknown): Promise<DevReviewResponse>;
  assign(caseId: string, body: unknown): Promise<DevReviewResponse>;
  revoke(caseId: string, assignmentId: string, body: unknown): Promise<DevReviewResponse>;
  readContent(caseId: string): Promise<{ readonly bytes: ArrayBuffer; readonly contentType: string; readonly sha256: string }>;
}

export function createDevReviewClient(options: { readonly origin: string; readonly bearerToken: () => string | Promise<string>; readonly fetch?: typeof fetch }): DevReviewClient {
  const fetcher = options.fetch ?? fetch;

  async function raw(method: "GET" | "POST", path: string, body: unknown): Promise<Response> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevReviewHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    try {
      return await fetcher.call(globalThis, `${options.origin}${path}`, {
        method, credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${token}`, ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
    } catch {
      throw new DevReviewHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The local Media host did not return a response.");
    }
  }

  async function refusal(response: Response): Promise<DevReviewHostError> {
    let parsed: { error?: { code?: unknown; message?: unknown } } | null = null;
    try { parsed = await response.json(); } catch { /* unreadable body */ }
    const code = typeof parsed?.error?.code === "string" && parsed.error.code ? parsed.error.code : "HTTP_ERROR";
    const message = typeof parsed?.error?.message === "string" && parsed.error.message ? parsed.error.message : "The local Media request failed.";
    return new DevReviewHostError(code, response.status, message);
  }

  async function call(method: "GET" | "POST", path: string, body?: unknown): Promise<DevReviewResponse> {
    const response = await raw(method, path, body);
    if (method === "POST" && response.status >= 500) {
      await response.body?.cancel().catch(() => undefined);
      throw new DevReviewHostError("OUTCOME_UNKNOWN", response.status, "The local Media host did not confirm the review change.");
    }
    if (!response.ok) throw await refusal(response);
    try { return { status: response.status, body: await response.json() }; } catch {
      throw new DevReviewHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
  }

  const id = encodeURIComponent;
  async function getCase(caseId: string): Promise<DevReviewResponse> {
    const result = await call("GET", `/dev/v1/reviews/${id(caseId)}`);
    const { body, status } = result;
    const subject = body?.subject;
    const opaqueId = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
    const version = subject?.artifactVersionId;
    if (body?.schema !== "media.dev.versioned-review.v1" || body.scope !== "DEV_ONLY" || body.reviewCaseId !== caseId
      || subject?.kind !== "ARTIFACT_VERSION" || typeof subject.artifactId !== "string" || !opaqueId.test(subject.artifactId)
      || typeof version !== "string" || !opaqueId.test(version) || /^(?:(?:sha256:)?[0-9a-f]{64}|latest|current)$/iu.test(version)
      || subject.reference !== `artifact_version:${subject.artifactId}@${version}`) {
      throw new DevReviewHostError("INVALID_RESPONSE", status, "The response does not identify the requested exact artifact review case.");
    }
    return result;
  }

  return {
    getContext: () => call("GET", "/dev/v1/context"),
    listAssigned: () => call("GET", "/dev/v1/reviews"),
    getCase,
    getVersions: (caseId) => call("GET", `/dev/v1/reviews/${id(caseId)}/versions`),
    getLineage: (lineageId) => call("GET", `/dev/v1/review-lineages/${id(lineageId)}`),
    openReview: (artifactId, artifactVersionId) => call("POST", "/dev/v1/reviews", { subject: { kind: "ARTIFACT_VERSION", artifactId, artifactVersionId } }),
    comment: (caseId, body) => call("POST", `/dev/v1/reviews/${id(caseId)}/comments`, body),
    decide: (caseId, body) => call("POST", `/dev/v1/reviews/${id(caseId)}/decisions`, body),
    assign: (caseId, body) => call("POST", `/dev/v1/reviews/${id(caseId)}/assignments`, body),
    revoke: (caseId, assignmentId, body) => call("POST", `/dev/v1/reviews/${id(caseId)}/assignments/${id(assignmentId)}/revoke`, body),
    readContent: async (caseId) => {
      const response = await raw("GET", `/dev/v1/reviews/${id(caseId)}/content`, undefined);
      if (!response.ok) throw await refusal(response);
      const etag = response.headers.get("ETag");
      const match = etag === null ? null : /^"sha256:([0-9a-f]{64})"$/u.exec(etag);
      if (!match) throw new DevReviewHostError("INVALID_RESPONSE", response.status, "Review content did not include a strong SHA-256 ETag.");
      return { bytes: await response.arrayBuffer(), contentType: response.headers.get("Content-Type") ?? "application/octet-stream", sha256: match[1]! };
    },
  };
}
