import { MediaHttpTransport, safeIdentityHeader, type MediaTransportConfig } from "./http-core.js";
import { parseCanonicalUtcInstant } from "./operations.js";

const STATE_PREFIX = ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/";
const AUTHORITY_REF = "media.authority.stream-session-store.postgresql.v1";
const EVIDENCE_PREFIX = "media.evidence.stream-session-row.v1:";
const READ_VERSION = /^postgresql-stream-session-row-v1:([1-9][0-9]{0,18})$/u;
const STATE_REFS = new Set(["OPEN", "CONNECTED", "DEGRADED", "DRAINING", "CLOSED", "FAILED"]
  .map(state => STATE_PREFIX + state));
const SESSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

export interface DevStreamInspection {
  readonly sessionId: string;
  readonly observedAt: string;
  readonly readVersion: string;
  readonly observation: { readonly disposition: "UNKNOWN" } | {
    readonly disposition: "OBSERVED";
    readonly canonicalStateRef: string;
    readonly stateAuthorityRef: typeof AUTHORITY_REF;
    readonly stateEvidenceRef: string;
  };
}

function exactRecord(input: unknown, fields: readonly string[]): Record<string, unknown> {
  if (input === null || typeof input !== "object" || Array.isArray(input)
    || Object.keys(input).length !== fields.length || !fields.every(field => Object.hasOwn(input, field))) {
    throw new TypeError("DEV_ONLY stream inspection fields do not match the declared observation.");
  }
  return input as Record<string, unknown>;
}

function parseInspection(input: unknown, sessionId: string): DevStreamInspection {
  const value = exactRecord(input, ["sessionId", "observedAt", "readVersion", "observation"]);
  const { readVersion } = value;
  const version = typeof readVersion === "string" ? READ_VERSION.exec(readVersion) : null;
  if (value.sessionId !== sessionId || typeof readVersion !== "string" || !version
    || BigInt(version[1]!) > 9_223_372_036_854_775_807n) {
    throw new TypeError("DEV_ONLY stream inspection identity or read revision is invalid.");
  }
  const observedAt = parseCanonicalUtcInstant(value.observedAt, "DEV_ONLY stream inspection observedAt").value;
  const observation = value.observation;
  if (observation !== null && typeof observation === "object"
    && "disposition" in observation && observation.disposition === "UNKNOWN") {
    exactRecord(observation, ["disposition"]);
    return { sessionId, observedAt, readVersion, observation: { disposition: "UNKNOWN" } };
  }
  const result = exactRecord(observation, ["disposition", "canonicalStateRef", "stateAuthorityRef", "stateEvidenceRef"]);
  if (result.disposition !== "OBSERVED" || typeof result.canonicalStateRef !== "string"
    || !STATE_REFS.has(result.canonicalStateRef) || result.stateAuthorityRef !== AUTHORITY_REF
    || result.stateEvidenceRef !== EVIDENCE_PREFIX + readVersion) {
    throw new TypeError("DEV_ONLY stream inspection state receipt is invalid.");
  }
  return { sessionId, observedAt, readVersion, observation: {
    disposition: "OBSERVED", canonicalStateRef: result.canonicalStateRef,
    stateAuthorityRef: AUTHORITY_REF, stateEvidenceRef: result.stateEvidenceRef,
  } };
}

/** Passive PXD-278 state inspection. The receipt describes one read and cannot authorize reconnect or replay. */
export class MediaDevOnlyStreamInspectionClient {
  private readonly transport: MediaHttpTransport;

  public constructor(config: MediaTransportConfig) {
    const endpoint = new URL(config.baseUrl);
    if (!["localhost", "127.0.0.1", "[::1]"].includes(endpoint.hostname.toLowerCase())) {
      throw new Error("DEV_ONLY stream inspection requires a loopback Media endpoint.");
    }
    this.transport = new MediaHttpTransport(config);
    const headers = Object.entries(this.transport.callerDefaultHeaders());
    const principal = headers.find(([name]) => name.toLowerCase() === "x-principal-id")?.[1];
    if (!safeIdentityHeader("principalId", principal)) {
      throw new Error("DEV_ONLY stream inspection requires the caller's X-Principal-Id scope header.");
    }
    if (headers.some(([name]) => name.toLowerCase() === "x-stream-token")) {
      throw new Error("DEV_ONLY stream inspection does not accept a stream connection token.");
    }
  }

  public async inspectStream(sessionId: string, signal?: AbortSignal): Promise<DevStreamInspection> {
    if (typeof sessionId !== "string" || !SESSION_ID.test(sessionId)) {
      throw new Error("sessionId must be a bounded opaque stream session identity.");
    }
    return this.transport.request(
      "GET", `/api/v2/streams/${encodeURIComponent(sessionId)}`, undefined,
      { parse: input => parseInspection(input, sessionId) }, signal,
    );
  }
}
