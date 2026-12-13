import { DevAnimationHostError } from "@audio-video/ui/screens";
import type { DevAnimationHostResponse, DevAnimationPort } from "@audio-video/ui/screens";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";

/**
 * Loopback fetch adapter for the DEV_ONLY deterministic 2D animation routes. The token is read from page memory per call and never
 * stored. A mutation whose outcome cannot be observed is status 0 / OUTCOME_UNKNOWN so the UI retries the same requestId. Typed host
 * errors keep their `details` (a refusal names the JSON path of the offending value).
 */
export function createDevAnimationClient(options: {
  readonly origin: string;
  readonly bearerToken: () => string | Promise<string>;
  readonly fetch?: typeof fetch;
}): DevAnimationPort {
  const fetcher = options.fetch ?? fetch;

  async function call(method: "GET" | "POST", path: string, body: unknown, mutating: boolean): Promise<DevAnimationHostResponse> {
    const token = await options.bearerToken();
    if (!token || token.startsWith("Bearer ")) throw new DevAnimationHostError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    let response: Response;
    try {
      response = await fetcher.call(globalThis, `${options.origin}${path}`, {
        method, credentials: "omit", redirect: "error", cache: "no-store",
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
    } catch {
      throw new DevAnimationHostError(mutating ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR", 0, "The local Media host did not return a response.");
    }
    let parsed: unknown;
    try { parsed = await response.json(); } catch {
      throw new DevAnimationHostError(mutating ? "OUTCOME_UNKNOWN" : "INVALID_RESPONSE", response.status, "The host returned an unreadable response.");
    }
    if (response.ok) return { status: response.status, body: parsed };
    const error = (parsed as { error?: { code?: unknown; message?: unknown; details?: unknown } } | null)?.error;
    const code = typeof error?.code === "string" && error.code ? error.code : "HTTP_ERROR";
    const message = typeof error?.message === "string" && error.message ? error.message : "The local Media request failed.";
    const details = error?.details && typeof error.details === "object" ? error.details as Record<string, unknown> : undefined;
    throw new DevAnimationHostError(code, response.status, message, details);
  }

  return {
    getStatus: () => call("GET", "/dev/v1/animations/status", undefined, false),
    render: (request) => call("POST", "/dev/v1/animations/renders", request, true),
    reopen: (renderId) => {
      if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(renderId)) {
        throw new DevAnimationHostError("INVALID_RENDER_ID", 0, "Enter the exact render ID.");
      }
      return call("GET", `/dev/v1/animations/renders/${renderId}`, undefined, false);
    },
    readArtifactContent: createDevArtifactContentClient(options),
  };
}
