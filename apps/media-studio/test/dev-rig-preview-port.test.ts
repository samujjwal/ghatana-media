import { describe, expect, it, vi } from "vitest";
import { createStudioRigPreviewPort } from "../src/dev-rig-preview-port";

const hash = async (bytes: Uint8Array) => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new Uint8Array(bytes))),
  byte => byte.toString(16).padStart(2, "0")).join("");
const identity = { tenantId: "tenant-1", principalId: "principal-1", workspaceId: "workspace-1",
  projectId: "project-1", revisionId: "revision-1" };
const spatial = { frameRef: "frame", frameVersionRef: "frame-v1", handedness: "RIGHT_HANDED",
  axisDirections: ["POS_X", "POS_Y", "POS_Z"], positionUnitRef: "urn:media:spatial:unit:metre:v1",
  orientationUnitRef: "urn:media:spatial:orientation:unit-quaternion-xyzw:v1",
  sourceProjectRevisionRef: "project-revision-ref", timeEncoding: "FLOAT32_SECONDS",
  lossDisposition: "FLOAT32_APPROXIMATION", sourceVersions: [] };
async function fixture() {
  const doc = { asset: { version: "2.0", generator: "Ghatana Media bounded spatial rig" }, scene: 0,
    scenes: [{ nodes: [0] }], nodes: [{ name: "root", translation: [0, 0, 0], rotation: [0, 0, 0, 1] }],
    extras: { mediaSpatial: spatial } };
  const json = new TextEncoder().encode(JSON.stringify(doc));
  const padded = new Uint8Array(Math.ceil(json.length / 4) * 4).fill(0x20);
  padded.set(json);
  const glbBytes = new Uint8Array(20 + padded.length);
  const header = new DataView(glbBytes.buffer);
  header.setUint32(0, 0x46546c67, true); header.setUint32(4, 2, true);
  header.setUint32(8, glbBytes.length, true); header.setUint32(12, padded.length, true);
  header.setUint32(16, 0x4e4f534a, true);
  glbBytes.set(padded, 20);
  const glb = { artifactId: "glb-1", artifactVersionId: "version-glb-1", sha256: await hash(glbBytes),
    contentType: "model/gltf-binary", sizeBytes: glbBytes.length };
  const manifest = { schema: "media.dev.rig-manifest.v1", scope: "DEV_ONLY",
    projectBinding: { scope: "DEV_ONLY", tenantId: identity.tenantId, projectId: identity.projectId,
      revisionId: identity.revisionId, revisionDigest: "sha256:" + "a".repeat(64),
      sourceProjectRevisionRef: spatial.sourceProjectRevisionRef },
    coordinateFrame: { ...spatial, upAxis: "Y" },
    glbExport: { ...spatial, bytes: glbBytes.length, projectBindingStatus: "DEV_ONLY_EXACT_PROJECT_REVISION" },
    glb: { artifactId: glb.artifactId, artifactVersionId: glb.artifactVersionId, sha256: glb.sha256 } };
  const manifestBytes = new TextEncoder().encode(JSON.stringify(manifest));
  const manifestArtifact = { artifactId: "render-1", artifactVersionId: "version-manifest-1",
    sha256: await hash(manifestBytes), contentType: "application/json", sizeBytes: manifestBytes.length };
  const result = { schema: "media.dev.rig-render.v1", scope: "DEV_ONLY", renderId: "render-1",
    glb, manifestArtifact, manifest };
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    expect(init?.method).toBe("GET");
    const headers = new Headers(init?.headers);
    expect(headers.get("Authorization")).toBe("Bearer token");
    if (path === "/dev/v1/context") return Response.json({ scope: "DEV_ONLY", tenantId: identity.tenantId,
      principalId: identity.principalId, selectedAuthorizedWorkspaceId: identity.workspaceId });
    if (path === "/dev/v1/rigs/renders/render-1") return Response.json(result);
    const url = new URL(path, "http://localhost");
    const isManifest = url.pathname === "/dev/v1/artifacts/render-1/content";
    const artifact = isManifest ? manifestArtifact : glb;
    expect(url.pathname).toBe(`/dev/v1/artifacts/${artifact.artifactId}/content`);
    expect(url.searchParams.get("versionId")).toBe(artifact.artifactVersionId);
    expect(headers.get("If-Match")).toBe("sha256:" + artifact.sha256);
    const bytes = isManifest ? manifestBytes : glbBytes;
    return new Response(new Uint8Array(bytes), { headers: { "Content-Type": artifact.contentType } });
  });
  return { result, glbBytes, manifestBytes, fetcher };
}
describe("Studio exact-version rig preview", () => {
  it("verifies both registered artifacts and decodes the selected revision", async () => {
    const { fetcher } = await fixture();
    const port = createStudioRigPreviewPort({ ...identity, getAccessToken: () => "token", fetcher });
    const value = await port.load("render-1");
    expect(value.renderId).toBe("render-1");
    expect(value.glb.artifactVersionId).toBe("version-glb-1");
    expect(value.preview.nodes).toHaveLength(1);
    expect(fetcher).toHaveBeenCalledTimes(5);
  });
  it("refuses wrong revision, workspace identity and invalid IDs before reading content", async () => {
    const { result, fetcher } = await fixture();
    result.manifest.projectBinding.revisionId = "other-revision";
    const port = createStudioRigPreviewPort({ ...identity, getAccessToken: () => "token", fetcher });
    await expect(port.load("../bad")).rejects.toThrow("bounded");
    await expect(port.load("render-1")).rejects.toThrow("exact project revision");
    expect(fetcher).toHaveBeenCalledTimes(2);
    const wrong = createStudioRigPreviewPort({ ...identity, workspaceId: "other", getAccessToken: () => "token", fetcher });
    await expect(wrong.load("render-1")).rejects.toThrow("identity");
    expect(fetcher).toHaveBeenCalledTimes(3);
  });
  it("rejects a host report that differs from the registered manifest", async () => {
    const { result, fetcher } = await fixture();
    result.manifest.projectBinding.revisionDigest = "sha256:" + "c".repeat(64);
    const port = createStudioRigPreviewPort({ ...identity, getAccessToken: () => "token", fetcher });
    await expect(port.load("render-1")).rejects.toThrow("exact project revision");
    expect(fetcher).toHaveBeenCalledTimes(3);
  });
  it("rejects modified registered bytes and mismatched GLB references", async () => {
    const { result, glbBytes, fetcher } = await fixture();
    result.manifest.glb.sha256 = "b".repeat(64);
    const port = createStudioRigPreviewPort({ ...identity, getAccessToken: () => "token", fetcher });
    await expect(port.load("render-1")).rejects.toThrow("exact project revision");
    expect(fetcher).toHaveBeenCalledTimes(2);
    result.manifest.glb.sha256 = result.glb.sha256;
    glbBytes[30] ^= 1;
    await expect(port.load("render-1")).rejects.toMatchObject({ code: "CONTENT_DIGEST_MISMATCH" });
  });
});
