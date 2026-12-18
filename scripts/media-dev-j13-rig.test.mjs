import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { checkProject, localOrigin, prepareRigSpec, reopenSavedRig, requireProcessing, submitRigOnce, verifyRigInputs } from "./media-dev-j13-rig.mjs";
import { loadPack, rigBytes, sourceClips } from "./media-dev-j13-stage.mjs";

const digest = b => createHash("sha256").update(b).digest("hex");
const input = { projectId: "project", revisionId: "revision", requestId: "request",
  rigSpec: { artifactId: "rig", versionId: "rig-version" }, texture: { artifactId: "tile", versionId: "tile-version" } };
const context = { scope: "DEV_ONLY", tenantId: "tenant", principalId: "owner", selectedAuthorizedWorkspaceId: "workspace",
  capabilities: { artifactRead: true, artifactUpload: true } };
const pack = { spec: { width: 320, assets: [{ id: "courtyard-tile", artifactId: "placeholder", artifactVersionId: "placeholder" }] } };
const tile = Buffer.from("tile bytes");
pack.textureSha256 = digest(tile);
const rig = Buffer.from(JSON.stringify({ ...pack.spec, assets: [{ id: "courtyard-tile", ...input.texture,
  artifactVersionId: input.texture.versionId }] }));
// The rig file uses artifactVersionId, not versionId.
const exactRig = Buffer.from(JSON.stringify({ ...pack.spec, assets: [{ id: "courtyard-tile",
  artifactId: input.texture.artifactId, artifactVersionId: input.texture.versionId }] }));
const project = { scope: "DEV_ONLY", project: { tenantId: "tenant", ownerPrincipalId: "owner", workspaceId: "workspace",
  projectId: "project", headRevisionId: "revision" }, currentRevision: { tenantId: "tenant", projectId: "project",
  revisionId: "revision", timelines: [{ graph: { clips: [input.rigSpec, input.texture].map(ref => ({ source: {
    artifactId: ref.artifactId, artifactVersionId: ref.versionId } })) } }] } };

function host({ denied = false, changed = false, badRig = false } = {}) {
  const calls = [];
  const bytes = { rig: badRig ? rig : exactRig, tile };
  const request = async (method, path, body, headers, limit) => {
    calls.push({ method, path, body });
    if (path === "/dev/v1/context") return context;
    if (path === "/dev/v1/projects/project") {
      return changed && calls.filter(c => c.path === path).length > 1
        ? { ...project, project: { ...project.project, headRevisionId: "new" } } : project;
    }
    const match = path.match(/\/(rig|tile)\/metadata/u);
    if (match) {
      const key = match[1];
      return { outcome: "SUCCEEDED", outputs: [{ artifactType: "authorized-artifact-version-summary", payload: {
        artifactId: key, versionId: `${key}-version`, declaredByteLength: bytes[key].length,
        declaredMediaType: key === "rig" ? "application/json" : "image/png" } }] };
    }
    const rights = path.match(/\/artifacts\/(rig|tile)\/versions\/(\S+)\/attestations/u);
    if (rights) {
      const key = rights[1]; const attestationId = `att-${key}`;
      return { scope: "DEV_ONLY", artifactId: key, artifactVersionId: `${key}-version`,
        processingAdmissionByPurpose: Object.fromEntries(["media.project.render", "media.spatial.export"].map(p => [p,
          { verdict: denied && p === "media.spatial.export" ? "DENIED" : "ADMITTED", attestationIds: [attestationId] }])),
        attestations: [{ attestationId, artifactId: key, artifactVersionId: `${key}-version`,
          statementKind: "MEDIA_RIGHTS", contentSha256: digest(bytes[key]) }] };
    }
    const content = path.match(/\/artifacts\/(rig|tile)\/content/u);
    if (content) { assert.equal(headers["If-Match"], `sha256:${digest(bytes[content[1]])}`); return bytes[content[1]]; }
    if (method === "POST" && path === "/dev/v1/rigs/renders") return { scope: "DEV_ONLY", renderId: "render", glb: { id: "glb" }, video: {} };
    if (path === "/dev/v1/rigs/renders/render") return { renderId: "render", glb: { id: "glb" }, video: {}, manifest: {
      projectBinding: { tenantId: "tenant", projectId: input.projectId, revisionId: input.revisionId },
      sourceVersions: [input.texture, input.rigSpec].map(ref => ({ tenantId: "tenant", ...ref })) } };
    throw new Error(`Unexpected ${method} ${path}`);
  };
  return { calls, request };
}

test("requires loopback and exact current project", () => {
  assert.equal(localOrigin("http://127.0.0.1:8090"), "http://127.0.0.1:8090");
  assert.throws(() => localOrigin("https://example.com"));
  assert.throws(() => checkProject(project, context, { ...input, revisionId: "old" }));
});

test("denied rights prevent all content reads and render", async () => {
  const h = host({ denied: true });
  await assert.rejects(submitRigOnce("unused-state.json", "http://localhost", input, h.request, pack));
  assert.ok(h.calls.every(c => !c.path.includes("/content") && c.method !== "POST"));
});

test("rejects changed revisions and modified geometry", async () => {
  for (const options of [{ changed: true }, { badRig: true }]) {
    const h = host(options);
    await assert.rejects(verifyRigInputs(input, h.request, pack));
    assert.ok(h.calls.every(c => c.method !== "POST"));
  }
});

test("renders once and reopens the exact GLB and source lineage", async t => {
  const dir = await mkdtemp(join(tmpdir(), "j13-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const state = join(dir, "state.json");
  const h = host();
  assert.equal((await submitRigOnce(state, "http://localhost", input, h.request, pack)).outcome, "REOPENED_DEV_RENDER");
  assert.equal((await reopenSavedRig(state, "http://localhost", h.request)).outcome, "REOPENED_DEV_RENDER");
  await assert.rejects(submitRigOnce(state, "http://localhost", input, h.request, pack), /reconciliation/u);
  await assert.rejects(reopenSavedRig(state, "http://other", h.request), /origin/u);
  assert.equal(h.calls.filter(c => c.method === "POST").length, 1);
  assert.deepEqual(h.calls.find(c => c.method === "POST").body.rigSpec, input.rigSpec);
});

test("interrupted submission is fenced across invocations", async t => {
  const dir = await mkdtemp(join(tmpdir(), "j13-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const state = join(dir, "state.json");
  const h = host();
  let posts = 0;
  const interrupted = async (...args) => {
    if (args[0] === "POST") { posts++; throw new Error("connection lost after dispatch"); }
    return h.request(...args);
  };
  await assert.rejects(submitRigOnce(state, "http://localhost", input, interrupted, pack), /connection lost/u);
  assert.equal(JSON.parse(await readFile(state, "utf8")).phase, "SUBMISSION_INTENT");
  await assert.rejects(submitRigOnce(state, "http://localhost", input, interrupted, pack), /reconciliation/u);
  await assert.rejects(reopenSavedRig(state, "http://localhost", interrupted), /outcome unknown/u);
  assert.equal(posts, 1);
});

test("prepares a spec without changing the source template", () => {
  const prepared = prepareRigSpec(pack.spec, input.texture);
  assert.equal(prepared.assets[0].artifactVersionId, input.texture.versionId);
  assert.equal(pack.spec.assets[0].artifactVersionId, "placeholder");
});

test("only current exact human rights can cover purposes absent from the license projection", () => {
  const ref = input.texture;
  const rights = { scope: "DEV_ONLY", artifactId: ref.artifactId, artifactVersionId: ref.versionId,
    admission: { PROCESSING: { verdict: "ADMITTED", attestationIds: ["att"] } }, processingAdmissionByPurpose: {},
    attestations: [{ attestationId: "att", artifactId: ref.artifactId, artifactVersionId: ref.versionId,
      origin: "HUMAN_DECLARATION", statementKind: "MEDIA_RIGHTS", scopes: ["PROCESSING"], revocation: null }] };
  assert.equal(requireProcessing(rights, ref).length, 2);
  for (const mutate of [r => { r.attestations[0].origin = "VERIFIED_LICENSE"; },
    r => { r.attestations[0].revocation = {}; }, r => { r.admission.PROCESSING.verdict = "REVOKED"; },
    r => { r.attestations[0].artifactVersionId = "other"; }]) {
    const changed = structuredClone(rights); mutate(changed);
    assert.throws(() => requireProcessing(changed, ref));
  }
});

test("stages the exact pinned pack with issued texture IDs and separate timeline clips", async () => {
  const original = await loadPack();
  const spec = JSON.parse(rigBytes(original, input.texture));
  assert.equal(spec.assets[0].artifactId, input.texture.artifactId);
  assert.equal(spec.assets[0].artifactVersionId, input.texture.versionId);
  const clips = sourceClips({ texture: input.texture, rigSpec: input.rigSpec });
  assert.deepEqual(clips.map(c => c.clip.source.artifactVersionId), [input.texture.versionId, input.rigSpec.versionId]);
  assert.equal(clips[1].clip.storyStart.ticks, "24");
});
