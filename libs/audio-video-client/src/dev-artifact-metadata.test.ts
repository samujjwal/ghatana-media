import { describe, expect, it, vi } from "vitest";
import { MediaDevArtifactMetadataClient } from "./dev-artifact-metadata.js";

const completion = (artifactId = "artifact-1", versionId = "av1_exact_1") => ({
  operationRef: "media.operation-slice.complete-upload",
  outcome: "SUCCEEDED",
  observedAt: "2026-12-05T12:00:00Z",
  outputs: [{
    artifactType: "artifact-version-reference-only-after-owner-confirmed-registration",
    payload: { artifactId, versionId },
  }],
});

const inspection = (artifactId = "artifact-1", versionId = "av1_exact_1") => ({
  operationRef: "media.operation-slice.inspect-artifact-version",
  outcome: "SUCCEEDED",
  observedAt: "2026-12-05T12:00:01Z",
  outputs: [
    { artifactType: "authorized-artifact-version-summary", payload: {
      artifactId, versionId, declaredMediaType: "audio/wav", declaredByteLength: 3,
    } },
    { artifactType: "integrity-and-lifecycle-disposition", payload: {
      value: { integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN" },
    } },
  ],
});

const json = (value: unknown, status: number) => new Response(JSON.stringify(value), {
  status, headers: { "Content-Type": "application/json" },
});

const config = (fetchImpl: typeof fetch, baseUrl = "http://127.0.0.1:8093") => ({
  baseUrl,
  tenantId: "tenant-1",
  getAccessToken: () => "verified-oidc-token",
  fetchImpl,
});

describe("MediaDevArtifactMetadataClient completion handoff", () => {
  it("replays the same upload completion and inspects only its owner-issued exact version", async () => {
    const calls: Array<{ url: string; method: string; body?: BodyInit | null; headers: Headers }> = [];
    const fetchImpl = vi.fn<typeof fetch>(async (input, init) => {
      calls.push({ url: String(input), method: init?.method ?? "GET", body: init?.body,
        headers: new Headers(init?.headers) });
      return init?.method === "POST" ? json(completion(), 201) : json(inspection(), 200);
    });
    const client = new MediaDevArtifactMetadataClient(config(fetchImpl));

    await expect(client.inspectCompletedUpload("upload-1", "artifact-1")).resolves.toMatchObject({
      artifactId: "artifact-1", versionId: "av1_exact_1",
      completionObservedAt: "2026-12-05T12:00:00Z",
      metadata: { outcome: "SUCCEEDED", outputs: [
        { payload: { artifactId: "artifact-1", versionId: "av1_exact_1" } },
        { payload: { value: { integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN" } } },
      ] },
    });
    expect(calls.map(({ url, method, body }) => ({ url, method, body }))).toEqual([
      { url: "http://127.0.0.1:8093/dev/v1/artifacts/uploads/upload-1/completion", method: "POST", body: undefined },
      { url: "http://127.0.0.1:8093/dev/v1/artifacts/artifact-1/metadata?versionId=av1_exact_1", method: "GET", body: undefined },
    ]);
    expect(calls.every(({ headers }) => headers.get("Authorization") === "Bearer verified-oidc-token"
      && headers.get("X-Tenant-ID") === "tenant-1")).toBe(true);
    expect(calls.every(({ headers }) => !headers.has("X-Principal-ID"))).toBe(true);
  });

  it("stops before metadata when completion replay returns another artifact", async () => {
    const fetchImpl = vi.fn<typeof fetch>(async () => json(completion("artifact-other"), 201));
    const client = new MediaDevArtifactMetadataClient(config(fetchImpl));
    await expect(client.inspectCompletedUpload("upload-1", "artifact-1"))
      .rejects.toThrow(/different artifact identity/u);
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it.each(["a".repeat(64), `sha256:${"b".repeat(64)}`])(
    "rejects digest aliases instead of treating them as an opaque version (%s)", async (versionId) => {
      const fetchImpl = vi.fn<typeof fetch>(async () => json(completion("artifact-1", versionId), 201));
      const client = new MediaDevArtifactMetadataClient(config(fetchImpl));
      await expect(client.inspectCompletedUpload("upload-1", "artifact-1"))
        .rejects.toThrow(/invalid opaque artifact version/u);
      expect(fetchImpl).toHaveBeenCalledTimes(1);
    });

  it("refuses a remote origin before acquiring credentials or dispatching completion", async () => {
    const fetchImpl = vi.fn<typeof fetch>();
    const client = new MediaDevArtifactMetadataClient(config(fetchImpl, "https://media.example"));
    await expect(client.inspectCompletedUpload("upload-1", "artifact-1"))
      .rejects.toThrow(/loopback Media origin/u);
    expect(fetchImpl).not.toHaveBeenCalled();
  });
});
