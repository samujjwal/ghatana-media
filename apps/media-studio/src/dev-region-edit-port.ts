import { DevRegionEditHostError, type DevRegionEditPort } from "@audio-video/ui/screens";

/** Same-origin DEV_ONLY region routes. The bearer is resolved anew for each request. */
export function createStudioRegionEditPort(options: {
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly tenantId: string;
  readonly principalId: string;
  readonly readArtifactContent?: DevRegionEditPort["readArtifactContent"];
  readonly fetcher?: typeof fetch;
}): DevRegionEditPort {
  const fetcher = options.fetcher ?? fetch;
  const call = async (method: "GET" | "POST", path: string, body?: unknown) => {
    const token = (await options.getAccessToken())?.trim();
    if (!token || token.startsWith("Bearer ")) throw new DevRegionEditHostError("UNAUTHENTICATED", 401, "A current host bearer is required.");
    let response: Response;
    try {
      response = await fetcher(path, { method, credentials: "omit", cache: "no-store", redirect: "error", mode: "same-origin",
        headers: { Authorization: `Bearer ${token}`, "X-Tenant-ID": options.tenantId, "X-Principal-Id": options.principalId,
          Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
    } catch {
      throw new DevRegionEditHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The local Media host did not respond.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      throw new DevRegionEditHostError(method === "POST" ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
    if (!response.ok) {
      const error = (parsed as { error?: { code?: string; message?: string; details?: Record<string, unknown> } } | null)?.error;
      throw new DevRegionEditHostError(error?.code ?? "HTTP_ERROR", response.status, error?.message ?? "The host refused the request.", error?.details);
    }
    return { status: response.status, body: parsed };
  };
  const lineage = (id: string) => {
    if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(id)) throw new DevRegionEditHostError("INVALID_REQUEST", 400, "Invalid lineage ID.");
    return `/dev/v1/region-edits/lineages/${encodeURIComponent(id)}`;
  };
  return {
    getStatus: () => call("GET", "/dev/v1/region-edits/status"),
    createLineage: request => call("POST", "/dev/v1/region-edits/lineages", request),
    getLineage: id => call("GET", lineage(id)),
    edit: (id, request) => call("POST", `${lineage(id)}/edits`, request),
    undo: (id, request) => call("POST", `${lineage(id)}/undo`, request),
    projectEdit: (id, request) => call("POST", `${lineage(id)}/project-${request.applyRevisionId === undefined ? "apply" : "undo"}`, request),
    readArtifactContent: options.readArtifactContent,
  };
}
