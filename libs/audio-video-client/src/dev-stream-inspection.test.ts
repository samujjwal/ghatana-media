import { describe, expect, it, vi } from "vitest";
import { MediaDevOnlyStreamInspectionClient } from "./dev-stream-inspection";

const sessionId = "session:exact-1";
const readVersion = "postgresql-stream-session-row-v1:9223372036854775807";
const observed = {
  disposition: "OBSERVED",
  canonicalStateRef: ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/DEGRADED",
  stateAuthorityRef: "media.authority.stream-session-store.postgresql.v1",
  stateEvidenceRef: `media.evidence.stream-session-row.v1:${readVersion}`,
};
const result = { sessionId, observedAt: "2026-12-02T12:00:00.123456Z", readVersion, observation: observed };
const config = {
  baseUrl: "http://127.0.0.1:8093", tenantId: "tenant-owner",
  defaultHeaders: { "X-Principal-Id": "principal-owner" },
  getAccessToken: () => "dev-token-fixture",
};

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

describe("PXD-278 DEV_ONLY stream inspection", () => {
  it("reads exactly one scoped snapshot without a stream credential or mutation", async () => {
    const fetchImpl = vi.fn<typeof fetch>(async () => json(result));
    const client = new MediaDevOnlyStreamInspectionClient({ ...config, fetchImpl });

    await expect(client.inspectStream(sessionId)).resolves.toEqual(result);
    expect(fetchImpl).toHaveBeenCalledOnce();
    const [url, request] = fetchImpl.mock.calls[0]!;
    expect(url).toBe("http://127.0.0.1:8093/api/v2/streams/session%3Aexact-1");
    expect(request).toMatchObject({ method: "GET" });
    expect(request?.body).toBeUndefined();
    const headers = new Headers(request?.headers);
    expect(headers.get("Authorization")).toBe("Bearer dev-token-fixture");
    expect(headers.get("X-Tenant-Id")).toBe("tenant-owner");
    expect(headers.get("X-Principal-Id")).toBe("principal-owner");
    expect(headers.has("X-Stream-Token")).toBe(false);
  });

  it("preserves a readable row whose state is UNKNOWN without inferring authority", async () => {
    const unknown = { ...result, observation: { disposition: "UNKNOWN" } };
    const client = new MediaDevOnlyStreamInspectionClient({ ...config, fetchImpl: async () => json(unknown) });
    await expect(client.inspectStream(sessionId)).resolves.toEqual(unknown);
  });

  it.each([
    { sessionId: "foreign" },
    { observedAt: "2026-02-30T12:00:00Z" },
    { readVersion: "postgresql-stream-session-row-v1:9223372036854775808" },
    { connectionToken: "unexpected-credential" },
    { observation: { ...observed, stateEvidenceRef: "media.evidence.stream-session-row.v1:another-version" } },
    { observation: { ...observed, stateAuthorityRef: "different-issuer" } },
    { observation: { ...observed, canonicalStateRef: "DRAINING" } },
    { observation: { disposition: "UNKNOWN", canonicalStateRef: observed.canonicalStateRef } },
  ])("rejects an incoherent snapshot %o", async override => {
    const client = new MediaDevOnlyStreamInspectionClient({
      ...config, fetchImpl: async () => json({ ...result, ...override }),
    });
    await expect(client.inspectStream(sessionId)).rejects.toBeInstanceOf(TypeError);
  });

  it("preserves typed caller-scope absence and rejects invalid addressing before transport", async () => {
    const fetchImpl = vi.fn<typeof fetch>(async () =>
      json({ error: { code: "NOT_FOUND_IN_CALLER_SCOPE", message: "not visible", retryable: false },
        meta: { correlationId: "corr-inspect" } }, 404));
    const client = new MediaDevOnlyStreamInspectionClient({ ...config, fetchImpl });
    await expect(client.inspectStream(" x")).rejects.toThrow(/opaque/u);
    expect(fetchImpl).not.toHaveBeenCalled();
    await expect(client.inspectStream(sessionId)).rejects.toMatchObject({
      statusCode: 404, detail: { code: "NOT_FOUND_IN_CALLER_SCOPE" },
    });
    expect(() => new MediaDevOnlyStreamInspectionClient({ ...config, baseUrl: "https://media.example" })).toThrow(/loopback/u);
    expect(() => new MediaDevOnlyStreamInspectionClient({ ...config, defaultHeaders: {} })).toThrow(/X-Principal-Id/u);
    expect(() => new MediaDevOnlyStreamInspectionClient({
      ...config, defaultHeaders: { ...config.defaultHeaders, "x-stream-token": "unneeded" },
    })).toThrow(/connection token/u);
  });
});
