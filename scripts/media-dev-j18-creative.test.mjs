import assert from "node:assert/strict";
import { cp, mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { creativeClips, loadCreativeSources, validateOrigin } from "./media-dev-j18-creative.mjs";
import { J18_GENERATED_PROFILE, runJ18ClientAction } from "./lib/media-dev-j18-client.mjs";

async function copyCreativeInputs(root) {
  await mkdir(join(root, "examples/media-reference-pack"), { recursive: true });
  await mkdir(join(root, "config/development"), { recursive: true });
  await cp(resolve("examples/media-reference-pack/j18-licensed-v1"), join(root, "examples/media-reference-pack/j18-licensed-v1"), { recursive: true });
  await cp(resolve("examples/media-reference-pack/j18-generated-creative-v1"), join(root, "examples/media-reference-pack/j18-generated-creative-v1"), { recursive: true });
  await cp(resolve("examples/media-reference-pack/prepare-j18-generated-credit.py"), join(root, "examples/media-reference-pack/prepare-j18-generated-credit.py"));
  await cp(resolve("config/development/verified-source-license-catalog.json"), join(root, "config/development/verified-source-license-catalog.json"));
}

test("all seven exact catalog sources resolve and the six canonical clips have bounded clocks", async () => {
  const sources = await loadCreativeSources();
  assert.equal(Object.keys(sources).length, 7);
  assert.equal(sources.overlay.contentType, "image/png");
  assert.equal(sources.narration.contentType, "audio/wav");
  const refs = Object.fromEntries(Object.keys(sources).map((key) => [key, { artifactId: key, versionId: "av1_" + key }]));
  const clips = creativeClips(refs);
  assert.deepEqual(clips.map((clip) => clip.clipId), ["video-a", "video-b", "aud-nar", "aud-mus", "caption-1", "ov-1"]);
  assert.equal(clips[1].storyStart.ticks, "4000");
  assert.equal(clips[2].storyDuration.ticks, "8000");
  assert.equal(clips[5].source.artifactId, "overlay");
  assert.equal(clips[5].storyStart.ticks, "2000");
  assert.throws(() => creativeClips({}), /artifactId/u);
});

test("tampered bytes fail before any registration", async () => {
  const root = await mkdtemp(join(tmpdir(), "media-j18-pack-"));
  try {
    await copyCreativeInputs(root);
    await writeFile(join(root, "examples/media-reference-pack/j18-generated-creative-v1/generated-credit.png"), "tampered");
    await assert.rejects(loadCreativeSources(root), /Manifest digest mismatch/u);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

test("generated sources cannot change their authorship or provenance under an existing catalog entry", async () => {
  const root = await mkdtemp(join(tmpdir(), "media-j18-provenance-"));
  try {
    await copyCreativeInputs(root);
    const path = join(root, "examples/media-reference-pack/j18-generated-creative-v1/manifest.json");
    const { readFile } = await import("node:fs/promises");
    const manifest = JSON.parse(await readFile(path, "utf8"));
    await writeFile(path, JSON.stringify({ ...manifest, ownerAuthored: true }));
    await assert.rejects(loadCreativeSources(root));
    await writeFile(path, JSON.stringify({ ...manifest, boundary: "changed provenance" }));
    await assert.rejects(loadCreativeSources(root), /Generated manifest differs from catalog/u);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

test("only uncredentialed loopback origins are accepted", () => {
  assert.equal(validateOrigin("http://127.0.0.1:8080"), "http://127.0.0.1:8080");
  for (const origin of ["https://example.com", "http://user@localhost:8080", "http://localhost:8080/path",
    "http://localhost:8080/?token=secret", "file:///tmp/x"]) assert.throws(() => validateOrigin(origin));
});

test("generated preparation explicitly selects its profile without changing the original branch", async () => {
  const originalProfile = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
  const tracks = [ ["video-main", "VIDEO"], ["narration-main", "AUDIO"], ["music-main", "AUDIO"],
    ["caption-main", "CAPTION"], ["overlay-main", "OVERLAY"] ]
    .map(([trackId, kind], order) => ({ trackId, kind, order, sceneId: "scene-main" }));
  const snapshot = { semanticVersionId: "semantic", graph: { timelineId: "timeline", scenes: [{ sceneId: "scene-main" }], tracks, clips: [] } };
  const revision = { tenantId: "tenant", projectId: "project", revisionId: "revision", timelines: [snapshot] };
  const project = { tenantId: "tenant", ownerPrincipalId: "owner", workspaceId: "workspace", projectId: "project", headRevisionId: "revision" };
  const calls = [];
  const ports = {
    timelineClient: {
      getContext: async () => ({ scope: "DEV_ONLY", tenantId: "tenant", principalId: "owner", selectedAuthorizedWorkspaceId: "workspace" }),
      getProject: async () => ({ scope: "DEV_ONLY", project, currentRevision: revision }),
    },
    canonicalClient: { prepareJ18FinalRenderJob: async (...args) => {
      calls.push(args);
      return { profile: { profileRef: args[5].creativeProfile === "generated" ? J18_GENERATED_PROFILE : originalProfile },
        summary: { timelineRef: { timelineId: "timeline", semanticVersionId: "semantic" } } };
    } },
  };
  const input = { action: "prepare", tenantId: "tenant", principalId: "owner", projectId: "project",
    expectedHeadRevisionId: "revision", timelineId: "timeline", requestId: "request", purposeRef: "purpose" };
  assert.equal((await runJ18ClientAction({ ...input, expectedProfile: J18_GENERATED_PROFILE }, ports)).outcome, "PREPARED");
  assert.equal((await runJ18ClientAction(input, ports)).outcome, "PREPARED");
  assert.equal(calls[0][5].creativeProfile, "generated");
  assert.equal(calls[1][5].creativeProfile, undefined);
});
