import { describe, expect, it, vi } from "vitest";
import { createDevRigClient } from "../src/dev-rig-client";

const ref = (artifactId: string) => ({ artifactId, artifactVersionId: `av1_${artifactId}`, sha256: "a".repeat(64) });
const response = () => ({
  schema: "media.dev.rig-render.v1", scope: "DEV_ONLY", renderId: "manifest",
  manifestArtifact: { ...ref("manifest"), contentType: "application/json", sizeBytes: 256 },
  video: { ...ref("video"), contentType: "video/mp4", sizeBytes: 512 },
  glb: { ...ref("glb"), contentType: "model/gltf-binary", sizeBytes: 128 },
  manifest: { schema: "media.dev.rig-manifest.v1", scope: "DEV_ONLY", requestId: "rid",
    video: ref("video"), glb: ref("glb"), glbExport: { bytes: 128 } },
});

describe("rig registered playback binding", () => {
  it("joins the registered GLB length to the export and requires exact manifest registration", async () => {
    const body = response();
    const fetch = vi.fn(async (_target: RequestInfo | URL, init?: RequestInit) =>
      Response.json(body, { status: init?.method === "POST" ? 201 : 200 }));
    const client = createDevRigClient({ origin: "http://127.0.0.1:8090", bearerToken: () => "fixture", fetch });
    await expect(client.reopen("manifest")).resolves.toMatchObject({ body });
    body.manifest.glbExport.bytes += 1;
    await expect(client.reopen("manifest")).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    await expect(client.render({ requestId: "rid", spec: {} })).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN" });
    body.manifest.glbExport.bytes -= 1;
    body.manifestArtifact.artifactVersionId = "a".repeat(64);
    await expect(client.reopen("manifest")).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetch.mock.calls.map(([, init]) => init?.method)).toEqual(["GET", "GET", "POST", "GET"]);
  });
});
