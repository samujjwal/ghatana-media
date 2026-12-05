import { describe, expect, it } from "vitest";
import { MediaDevOnlyRecoveredOutcomeClient } from "./dev-job-outcome-reconciliation.js";

const request = { jobId: "job-1", requestId: "reconcile~1", expectedJobVersion: 7 } as const;
const result = (overrides: Record<string, unknown> = {}) => ({
  operationRef: "media.operation-slice.reconcile-job-outcome",
  outcome: "SUCCEEDED",
  jobId: request.jobId,
  requestId: request.requestId,
  reconciliationRequestFingerprint: `sha256:${"a".repeat(64)}`,
  reconciliationReceiptRef: "media-reconciliation-receipt:one",
  acceptedRequestSnapshotRef: "media-request-snapshot:one",
  originalSubmissionFingerprint: `sha256:${"b".repeat(64)}`,
  resolvedAttemptId: "media-attempt-v1:one",
  jobVersion: 8,
  outputs: [{ artifactVersionRef: "media-artifact-version:v1:cGFja2FnZQ:djE" }],
  observedAt: "2026-12-04T12:00:00.000Z",
  ...overrides,
});

function response(value: unknown, status = 200): Response {
  return new Response(JSON.stringify(value), { status, headers: { "content-type": "application/json" } });
}

function client(fetchImpl: typeof fetch, baseUrl = "http://127.0.0.1:8093") {
  return new MediaDevOnlyRecoveredOutcomeClient({
    baseUrl, tenantId: "tenant-1", defaultHeaders: { "X-Principal-Id": "principal-1" },
    getAccessToken: () => "dev-token-fixture", fetchImpl,
  });
}

describe("MediaDevOnlyRecoveredOutcomeClient", () => {
  it("posts only the closed body to the exact loopback DEV_ONLY route and returns the owner result", async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const fetchImpl = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init: init ?? {} });
      return response(result());
    }) as typeof fetch;

    const actual = await client(fetchImpl).reconcile(request);
    expect(actual).toEqual(result());
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe("http://127.0.0.1:8093/dev/v1/jobs/job-1/reconcile-outcome");
    expect(calls[0]!.init.method).toBe("POST");
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({
      requestId: request.requestId, expectedJobVersion: request.expectedJobVersion,
    });
    const headers = new Headers(calls[0]!.init.headers);
    expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
    expect(headers.get("Authorization")).toBe("Bearer dev-token-fixture");
  });

  it("rejects a non-loopback endpoint before dispatch", () => {
    expect(() => client(fetch, "https://media.example.test"))
      .toThrow("DEV_ONLY recovered-outcome reconciliation requires a loopback Media endpoint.");
  });

  it("preserves UNKNOWN_OUTCOME without output claims", async () => {
    const fetchImpl = (async () => response(result({ outcome: "UNKNOWN_OUTCOME", outputs: [] }))) as typeof fetch;
    const actual = await client(fetchImpl).reconcile(request);
    expect(actual.outcome).toBe("UNKNOWN_OUTCOME");
    expect(actual.outputs).toEqual([]);
  });

  it.each([
    ["extra result field", result({ inferredSuccess: true })],
    ["wrong job", result({ jobId: "job-other" })],
    ["wrong request", result({ requestId: "request-other" })],
    ["success without package output", result({ outputs: [] })],
    ["unknown with output claim", result({ outcome: "UNKNOWN_OUTCOME", outputs: [{ artifactVersionRef: "x" }] })],
    ["rejected owner result", result({ outcome: "REJECTED", outputs: [] })],
    ["noncanonical package reference", result({ outputs: [{ artifactVersionRef: "urn:media-artifact:package:v1" }] })],
    ["extra output field", result({ outputs: [{ artifactVersionRef: "media-artifact-version:v1:cGFja2FnZQ:djE", inferred: true }] })],
    ["multiple package outputs", result({ outputs: [
      { artifactVersionRef: "media-artifact-version:v1:cGFja2FnZQ:djE" },
      { artifactVersionRef: "media-artifact-version:v1:b3RoZXI:dg" },
    ] })],
  ])("treats %s as an ambiguous owner response", async (_name, value) => {
    const fetchImpl = (async () => response(value)) as typeof fetch;
    await expect(client(fetchImpl).reconcile(request)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", requestId: request.requestId,
      path: "/dev/v1/jobs/job-1/reconcile-outcome",
    });
  });

  it("rejects invalid caller request identities before dispatch", async () => {
    let calls = 0;
    const fetchImpl = (async () => { calls++; return response(result()); }) as typeof fetch;
    await expect(client(fetchImpl).reconcile({ ...request, expectedJobVersion: 0 })).rejects.toThrow();
    expect(calls).toBe(0);
  });
});
