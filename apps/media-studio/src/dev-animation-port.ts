import { DevAnimationHostError, type DevAnimationPort } from "@audio-video/ui/screens";
import type { DevProjectOutputsPort } from "@audio-video/ui/screens";

/** Authenticated DEV_ONLY animation transport. Output reads use the existing verified content port. */
export function createStudioAnimationPort(
  token: () => string | null | Promise<string | null>,
  tenantId: string,
  readArtifactContent: NonNullable<DevProjectOutputsPort["readArtifactContent"]>,
  fetcher: typeof fetch = fetch,
): DevAnimationPort {
  async function call(method: "GET" | "POST", path: string, body?: unknown) {
    const bearer = await token();
    if (!bearer || bearer.startsWith("Bearer ") || !tenantId) {
      throw new DevAnimationHostError("CALLER_CONTEXT_UNAVAILABLE", 401, "A verified Studio identity is required.");
    }
    let response: Response;
    try {
      response = await fetcher(path, { method, credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${bearer}`, "X-Tenant-ID": tenantId, Accept: "application/json",
          ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
    } catch {
      throw new DevAnimationHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0,
        "The Media host did not return a response.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      throw new DevAnimationHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status,
        "The Media host returned an unreadable response.");
    }
    if (!response.ok) {
      const error = (parsed as { error?: { code?: string; message?: string; details?: Record<string, unknown> } } | null)?.error;
      throw new DevAnimationHostError(error?.code || "HTTP_ERROR", response.status, error?.message || "The Media host refused the request.", error?.details);
    }
    return { status: response.status, body: parsed };
  }
  return {
    getStatus: () => call("GET", "/dev/v1/animations/status"),
    render: (request) => call("POST", "/dev/v1/animations/renders", request),
    reopen: (id) => {
      if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(id)) {
        throw new DevAnimationHostError("INVALID_RENDER_ID", 400, "Enter the exact render ID.");
      }
      return call("GET", `/dev/v1/animations/renders/${encodeURIComponent(id)}`);
    },
    readArtifactContent,
  };
}
