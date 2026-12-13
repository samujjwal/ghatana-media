import { createDevArtifactContentClient } from "./dev-artifact-content-client";

export interface DevRigHostResponse { readonly status: number; readonly body: unknown }

/** Typed host failure. `status` 0 means no response was observed (outcome unknown). `details` names the JSON path of a refusal. */
export class DevRigHostError extends Error {
  constructor(readonly code: string, readonly status: number, message: string, readonly details?: Readonly<Record<string, unknown>>) {
    super(message);
    this.name = "DevRigHostError";
  }
}

export interface DevRigPort {
  getStatus(): Promise<DevRigHostResponse>;
  reopen(renderId: string): Promise<DevRigHostResponse>;
  render(request: { readonly requestId: string; readonly spec: unknown; readonly encoder?: { readonly crf: number } }): Promise<DevRigHostResponse>;
  readArtifactContent: ReturnType<typeof createDevArtifactContentClient>;
}

interface RigArtifactRef {
  readonly artifactId?: unknown;
  readonly artifactVersionId?: unknown;
  readonly sha256?: unknown;
  readonly contentType?: unknown;
  readonly sizeBytes?: unknown;
}

const EXACT_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const DIGEST_VERSION = /^(?:sha256:)?[0-9a-f]{64}$/iu;

function isRegisteredArtifact(actual: RigArtifactRef | undefined, contentType: string): actual is RigArtifactRef {
  return typeof actual?.artifactId === "string" && EXACT_ID.test(actual.artifactId)
    && typeof actual.artifactVersionId === "string" && EXACT_ID.test(actual.artifactVersionId)
    && !DIGEST_VERSION.test(actual.artifactVersionId)
    && typeof actual.sha256 === "string" && /^[a-f0-9]{64}$/u.test(actual.sha256)
    && actual.contentType === contentType
    && typeof actual.sizeBytes === "number" && Number.isSafeInteger(actual.sizeBytes) && actual.sizeBytes > 0;
}

function matchesArtifact(actual: RigArtifactRef | undefined, expected: RigArtifactRef | undefined, contentType: string): boolean {
  return isRegisteredArtifact(actual, contentType) && expected != null
    && expected.artifactId === actual.artifactId && expected.artifactVersionId === actual.artifactVersionId
    && expected.sha256 === actual.sha256;
}

function isBoundResult(body: unknown, exact: { renderId: string } | { requestId: string }): boolean {
  const result = body as {
    schema?: unknown;
    scope?: unknown;
    renderId?: unknown;
    manifestArtifact?: RigArtifactRef;
    video?: RigArtifactRef;
    glb?: RigArtifactRef;
    manifest?: { schema?: unknown; scope?: unknown; requestId?: unknown; video?: RigArtifactRef; glb?: RigArtifactRef;
      glbExport?: { bytes?: unknown } };
  } | null;
  return result?.schema === "media.dev.rig-render.v1" && result.scope === "DEV_ONLY"
    && typeof result.renderId === "string" && EXACT_ID.test(result.renderId)
    && isRegisteredArtifact(result.manifestArtifact, "application/json")
    && result.manifestArtifact.artifactId === result.renderId
    && result.manifest?.schema === "media.dev.rig-manifest.v1" && result.manifest.scope === "DEV_ONLY"
    && ("renderId" in exact ? result.renderId === exact.renderId : result.manifest.requestId === exact.requestId)
    && matchesArtifact(result.video, result.manifest.video, "video/mp4")
    && matchesArtifact(result.glb, result.manifest.glb, "model/gltf-binary")
    && result.manifest.glbExport?.bytes === result.glb?.sizeBytes;
}

/**
 * Loopback fetch adapter for the DEV_ONLY deterministic 3D rig render routes. The token is read from page memory per call and
 * never stored. A mutation whose outcome cannot be observed is status 0 / OUTCOME_UNKNOWN so the page retries the same requestId.
 */
export function createDevRigClient(options: {
  readonly origin: string;
  readonly bearerToken: () => string | Promise<string>;
  readonly fetch?: typeof fetch;
}): DevRigPort {
  const fetcher = options.fetch ?? fetch;

  async function call(method: "GET" | "POST", path: string, body: unknown, mutating: boolean): Promise<DevRigHostResponse> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevRigHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    let response: Response;
    try {
      response = await fetcher.call(globalThis, `${options.origin}${path}`, {
        method, credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
    } catch {
      throw new DevRigHostError(mutating ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The local Media host did not return a response.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      throw new DevRigHostError(mutating ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
    if (response.ok) return { status: response.status, body: parsed };
    const error = (parsed as { error?: { code?: unknown; message?: unknown; details?: unknown } } | null)?.error;
    const code = typeof error?.code === "string" && error.code ? error.code : "HTTP_ERROR";
    const message = typeof error?.message === "string" && error.message ? error.message : "The local Media request failed.";
    const details = error?.details && typeof error.details === "object" ? error.details as Record<string, unknown> : undefined;
    throw new DevRigHostError(code, response.status, message, details);
  }

  return {
    getStatus: () => call("GET", "/dev/v1/rigs/status", undefined, false),
    reopen: async (renderId) => {
      if (!EXACT_ID.test(renderId)) {
        throw new DevRigHostError("INVALID_RENDER_ID", 0, "Enter an exact render ID.");
      }
      const response = await call("GET", `/dev/v1/rigs/renders/${encodeURIComponent(renderId)}`, undefined, false);
      if (!isBoundResult(response.body, { renderId })) {
        throw new DevRigHostError("INVALID_RESPONSE", response.status, "The stored render did not match the requested ID and exact video and GLB versions.");
      }
      return response;
    },
    render: async (request) => {
      const response = await call("POST", "/dev/v1/rigs/renders", request, true);
      if (!isBoundResult(response.body, { requestId: request.requestId })) {
        throw new DevRigHostError("OUTCOME_UNKNOWN", response.status, "The host response did not bind the exact video and GLB versions to this request.");
      }
      return response;
    },
    readArtifactContent: createDevArtifactContentClient(options),
  };
}
