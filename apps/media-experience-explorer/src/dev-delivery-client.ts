/** The DEV_ONLY export view returned by the host. Only fields the page renders are typed. */
export interface DevExportView {
  readonly requestId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly artifactDigest: string;
  readonly destinationId: string;
  readonly status: string;
  readonly ackState: "DELIVERED" | "UNKNOWN" | "NOT_DELIVERED";
  readonly failure: string | null;
  readonly acknowledgedBytes: number;
  readonly destinationReceivedBytes: number | null;
  readonly destinationConfirmed: boolean;
  readonly destinationReceiptRef: string | null;
  readonly replayed: boolean;
  readonly observedAt: string | null;
}

export class DevDeliveryHostError extends Error {
  readonly code: string;
  readonly httpStatus: number;

  constructor(code: string, httpStatus: number, message: string) {
    super(message);
    this.name = "DevDeliveryHostError";
    this.code = code;
    this.httpStatus = httpStatus;
  }
}

/** A mutation may have reached the host, but its response was not observed. */
class LostDeliveryResponse extends DevDeliveryHostError {
  constructor(status: number, message: string) { super("OUTCOME_UNKNOWN", status, message); }
}

type ExportIdentity = Pick<DevExportView, "requestId" | "artifactId" | "artifactVersionId" | "destinationId">;
type SelectedExport = Partial<Omit<ExportIdentity, "requestId">>;
type ExpectedExport = Pick<ExportIdentity, "requestId"> & SelectedExport & Partial<Pick<DevExportView, "artifactDigest">>;

const STATUS = new Set(["QUEUED", "SENT", "DESTINATION_CONFIRMED", "OUTCOME_UNKNOWN", "REVOKED", "UNAVAILABLE"]);
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA256 = /^(?:sha256:)?[0-9a-f]{64}$/u;
const count = (value: unknown): boolean => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
const text = (value: unknown): value is string => typeof value === "string" && value.trim().length > 0;

function matchesDeliveryResponse(value: unknown, expected: ExpectedExport): value is DevExportView {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return false;
  const view = value as Record<string, unknown>;
  if (view.scope !== "DEV_ONLY" || view.requestId !== expected.requestId
    || ![view.requestId, view.artifactId, view.artifactVersionId, view.destinationId].every((id) => typeof id === "string" && ID.test(id))
    || typeof view.artifactVersionId !== "string" || /^(?:sha256:)?[0-9a-f]{64}$/u.test(view.artifactVersionId)
    || typeof view.artifactDigest !== "string" || !SHA256.test(view.artifactDigest)
    || (expected.artifactId !== undefined && view.artifactId !== expected.artifactId)
    || (expected.artifactVersionId !== undefined && view.artifactVersionId !== expected.artifactVersionId)
    || (expected.destinationId !== undefined && view.destinationId !== expected.destinationId)
    || (expected.artifactDigest !== undefined && view.artifactDigest !== expected.artifactDigest)
    || typeof view.status !== "string" || !STATUS.has(view.status)
    || !count(view.acknowledgedBytes) || (view.destinationReceivedBytes !== null && !count(view.destinationReceivedBytes))
    || (view.failure !== null && !text(view.failure))
    || (view.observedAt !== null && !text(view.observedAt))
    || typeof view.replayed !== "boolean") return false;

  if (view.status === "DESTINATION_CONFIRMED") {
    return view.ackState === "DELIVERED" && view.destinationConfirmed === true
      && text(view.destinationReceiptRef) && view.failure === null;
  }
  if (view.destinationConfirmed !== false || view.destinationReceiptRef !== null) return false;
  return view.status === "SENT" || view.status === "OUTCOME_UNKNOWN"
    ? view.ackState === "UNKNOWN" || view.ackState === "NOT_DELIVERED"
    : view.ackState === "NOT_DELIVERED";
}

export interface DevDeliveryClient {
  exportArtifact(request: { requestId: string; artifactId: string; artifactVersionId: string; destinationId: string }): Promise<{ status: number; view: DevExportView }>;
  read(requestId: string, selected?: SelectedExport): Promise<{ status: number; view: DevExportView }>;
  reconcile(requestId: string, resume: boolean, selected?: SelectedExport): Promise<{ status: number; view: DevExportView }>;
}

/**
 * Loopback fetch adapter for the DEV_ONLY export routes. The token is read from page memory per call and never stored.
 * A mutation whose outcome cannot be observed rejects as OUTCOME_UNKNOWN so the page tells the owner to reconcile the
 * same request id rather than to export again.
 */
export function createDevDeliveryClient(options: { readonly origin: string; readonly bearerToken: () => string | Promise<string>; readonly signal?: AbortSignal }): DevDeliveryClient {
  async function call(method: "GET" | "POST", path: string, body: unknown, mutating: boolean, expected: ExpectedExport): Promise<{ status: number; view: DevExportView }> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevDeliveryHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    let response: Response;
    try {
      response = await fetch(`${options.origin}${path}`, {
        method, credentials: "omit", redirect: "error", cache: "no-store", signal: options.signal,
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
    } catch {
      if (mutating) throw new LostDeliveryResponse(0, "The local Media host did not return a response.");
      throw new DevDeliveryHostError("TRANSPORT_ERROR", 0, "The local Media host did not return a response.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      if (mutating) throw new LostDeliveryResponse(response.status, "The host returned an unreadable response.");
      throw new DevDeliveryHostError("INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
    if (mutating && response.status >= 500) throw new LostDeliveryResponse(response.status, "The host could not confirm the operation.");
    if (response.ok) {
      if (!matchesDeliveryResponse(parsed, expected)
        || response.status !== (path !== "/dev/v1/exports" ? 200
          : !parsed.destinationConfirmed ? 202 : parsed.replayed ? 200 : 201)) {
        throw new DevDeliveryHostError(mutating ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status,
          "The host response did not confirm the exact delivery request.");
      }
      return { status: response.status, view: parsed };
    }
    const error = (parsed as { error?: { code?: unknown; message?: unknown } } | null)?.error;
    throw new DevDeliveryHostError(
      typeof error?.code === "string" && error.code ? error.code : "HTTP_ERROR", response.status,
      typeof error?.message === "string" && error.message ? error.message : "The local Media request failed.");
  }
  async function observeAfterLostResponse(action: () => Promise<{ status: number; view: DevExportView }>, expected: ExpectedExport) {
    try {
      return await action();
    } catch (error) {
      if (!(error instanceof LostDeliveryResponse) || options.signal?.aborted) throw error;
      // The ledger read cannot dispatch delivery. Never repeat the mutation after losing its response.
      try {
        return await call("GET", `/dev/v1/exports/${encodeURIComponent(expected.requestId)}`, undefined, false, expected);
      } catch {
        throw error;
      }
    }
  }
  return {
    exportArtifact: (request) => observeAfterLostResponse(
      () => call("POST", "/dev/v1/exports", request, true, request), request),
    read: (requestId, selected) => call("GET", `/dev/v1/exports/${encodeURIComponent(requestId)}`, undefined, false, { ...selected, requestId }),
    async reconcile(requestId, resume, selected) {
      const path = `/dev/v1/exports/${encodeURIComponent(requestId)}`;
      let expected: ExpectedExport = { ...selected, requestId };
      if (resume) {
        const { view } = await call("GET", path, undefined, false, expected);
        expected = { requestId, artifactId: view.artifactId, artifactVersionId: view.artifactVersionId,
          artifactDigest: view.artifactDigest, destinationId: view.destinationId };
      }
      return observeAfterLostResponse(() => call("POST", `${path}/reconcile`, { resume }, true, expected), expected);
    },
  };
}
