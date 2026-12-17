import { DevCreativeHostError, type DevCreativeOutputsPort } from "@audio-video/ui/screens";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";

export interface StudioCreativeIdentity {
  readonly tenantId: string;
  readonly principalId: string;
  readonly workspaceId: string;
}

/** DEV_ONLY creative operations bound to the current authenticated Studio workspace. */
export function createStudioCreativeOutputsPort(options: StudioCreativeIdentity & {
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly fetcher?: typeof fetch;
  readonly signal?: AbortSignal;
}): DevCreativeOutputsPort & { checkIdentity(): Promise<void> } {
  const baseFetch = options.fetcher ?? fetch;
  const fetcher: typeof fetch = (input, init) => baseFetch(input, { ...init, signal: options.signal ?? init?.signal });
  const identity = async (): Promise<string> => {
    const token = (await options.getAccessToken())?.trim();
    if (!token || token.startsWith("Bearer ") || !options.tenantId || !options.principalId || !options.workspaceId) {
      throw new DevCreativeHostError("CALLER_CONTEXT_UNAVAILABLE", 401, "A verified Studio workspace identity is required.");
    }
    let response: Response;
    try {
      response = await fetcher("/dev/v1/context", { method: "GET", credentials: "omit", cache: "no-store", redirect: "error",
        mode: "same-origin", signal: options.signal, headers: { Authorization: `Bearer ${token}`, "X-Tenant-ID": options.tenantId } });
    } catch {
      throw new DevCreativeHostError("CALLER_CONTEXT_UNAVAILABLE", 0, "The host could not verify the Studio workspace identity.");
    }
    const context = await response.json().catch(() => null) as Record<string, unknown> | null;
    if (response.status !== 200 || !context || context.scope !== "DEV_ONLY" || context.tenantId !== options.tenantId
      || context.principalId !== options.principalId || context.selectedAuthorizedWorkspaceId !== options.workspaceId) {
      throw new DevCreativeHostError("CALLER_CONTEXT_MISMATCH", response.status, "The host did not confirm this Studio workspace identity.");
    }
    return token;
  };
  const call = async (method: "GET" | "POST", path: string, body?: unknown) => {
    const token = await identity();
    let response: Response;
    try {
      response = await fetcher(path, { method, credentials: "omit", cache: "no-store", redirect: "error", mode: "same-origin",
        signal: options.signal, headers: { Authorization: `Bearer ${token}`, "X-Tenant-ID": options.tenantId,
          "X-Principal-Id": options.principalId, Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
    } catch {
      throw new DevCreativeHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The Media host did not return a response.");
    }
    const parsed = await response.json().catch(() => undefined);
    if (parsed === undefined) throw new DevCreativeHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status,
      "The Media host returned an unreadable response.");
    if (!response.ok) {
      const error = (parsed as { error?: { code?: string; message?: string; details?: Record<string, unknown> } } | null)?.error;
      throw new DevCreativeHostError(error?.code || "HTTP_ERROR", response.status, error?.message || "The Media host refused the request.", error?.details);
    }
    return { status: response.status, body: parsed };
  };
  return {
    checkIdentity: async () => { await identity(); },
    repairAudio: request => call("POST", "/dev/v1/creative-outputs/audio-repairs", request),
    simulate: request => call("POST", "/dev/v1/creative-outputs/simulations", request),
    exportSpatialGlb: request => call("POST", "/dev/v1/creative-outputs/spatial-glb", request),
    getOutput: id => {
      if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(id)) {
        throw new DevCreativeHostError("INVALID_REQUEST", 400, "Enter a bounded creative output ID.");
      }
      return call("GET", `/dev/v1/creative-outputs/${encodeURIComponent(id)}`);
    },
    readArtifactContent: async request => {
      const token = await identity();
      const outputs = createMediaStudioDevProjectOutputsPort(token, options.tenantId, options.principalId, fetcher);
      if (!outputs.readArtifactContent) throw new DevCreativeHostError("UNAVAILABLE", 503, "Verified artifact readback is unavailable.");
      return outputs.readArtifactContent(request);
    },
  };
}
