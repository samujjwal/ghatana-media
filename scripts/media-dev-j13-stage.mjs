#!/usr/bin/env node
/** Stage exact J13 bytes, then bind only after the owner has provisioned current rights.
 * stage <run-id> <new-state.json> | bind <state.json>
 * Uses GHATANA_MEDIA_BASE_URL and GHATANA_MEDIA_BEARER_TOKEN. No rights are issued here.
 */
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { open, readFile, unlink } from "node:fs/promises";
import { resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { checkProject, createIntent, localOrigin, prepareRigSpec, requireProcessing, saveState } from "./media-dev-j13-rig.mjs";

const ROOT = resolve(fileURLToPath(new URL("..", import.meta.url)));
const PACK = resolve(ROOT, "examples/media-reference-pack/geometry-animation-v1");
const sha = bytes => createHash("sha256").update(bytes).digest("hex");
const safe = value => {
  assert.ok(typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,95}$/u.test(value), "Invalid run ID");
  return value;
};

export async function loadPack() {
  const manifest = JSON.parse(await readFile(resolve(PACK, "manifest.json"), "utf8"));
  const read = async name => {
    const entry = manifest.artifacts.find(a => a.path === name);
    assert.ok(entry);
    const bytes = await readFile(resolve(PACK, name));
    assert.equal(bytes.length, entry.bytes); assert.equal(sha(bytes), entry.sha256);
    return bytes;
  };
  return { texture: await read("j13-courtyard-tile.png"), spec: JSON.parse(await read("j13-rig-geometry.spec.json")) };
}

export function rigBytes(pack, texture) {
  return Buffer.from(JSON.stringify(prepareRigSpec(pack.spec, texture), null, 2) + "\n");
}

export function sourceClips(sources) {
  const time = (ticks, clock) => ({ ticks: String(ticks), rateNumerator: "24", rateDenominator: "1", clock });
  return [sources.texture, sources.rigSpec].map((source, index) => ({ type: "putClip", clip: {
    clipId: `rig-source-${index}`, sceneId: "rig-sources", trackId: `rig-track-${index}`,
    source: { artifactId: source.artifactId, artifactVersionId: source.versionId },
    sourceIn: time(0, "SOURCE_PRESENTATION"), sourceOut: time(1, "SOURCE_PRESENTATION"),
    storyStart: time(index * 24, "STORY"), storyDuration: time(24, "STORY"),
  } }));
}

function contextMatches(context, state) {
  assert.equal(context.scope, "DEV_ONLY");
  assert.equal(context.tenantId, state.tenantId);
  assert.equal(context.principalId, state.principalId);
  assert.equal(context.selectedAuthorizedWorkspaceId, state.workspaceId);
}

async function readExactContent(origin, token, tenantId, ref, expected) {
  const url = `${origin}/dev/v1/artifacts/${encodeURIComponent(ref.artifactId)}/content?versionId=${encodeURIComponent(ref.versionId)}`;
  const response = await fetch(url, { redirect: "error", cache: "no-store", signal: AbortSignal.timeout(60000),
    headers: { Authorization: `Bearer ${token}`, "X-Tenant-Id": tenantId, "If-Match": `sha256:${ref.sha256}` } });
  assert.ok(response.ok, `Exact source read returned ${response.status}`);
  const reader = response.body.getReader(); const chunks = []; let length = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read(); if (done) break;
      length += value.length; assert.ok(length <= expected.length, "Source exceeds expected length");
      chunks.push(Buffer.from(value));
    }
  } finally { await reader.cancel().catch(() => {}); }
  assert.equal(length, expected.length);
  assert.equal(sha(Buffer.concat(chunks)), ref.sha256);
}

async function main() {
  const [action, arg, stagePath] = process.argv.slice(2);
  assert.ok((action === "stage" && arg && stagePath) || (action === "bind" && arg),
    "Usage: stage <run-id> <new-state.json> | bind <state.json>");
  const origin = localOrigin(process.env.GHATANA_MEDIA_BASE_URL);
  const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
  assert.ok(token && !token.startsWith("Bearer "), "A raw DEV bearer is required");
  const pack = await loadPack();
  let context;
  const call = async (path, method = "GET", body) => {
    let response;
    try {
      response = await fetch(origin + path, { method, redirect: "error", cache: "no-store",
        signal: AbortSignal.timeout(60_000), headers: { Authorization: `Bearer ${token}`,
          ...(context ? { "X-Tenant-Id": context.tenantId } : {}),
          ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
    } catch { throw new Error(`${method} failed. Reconcile any recorded intent before retrying.`); }
    assert.ok(response.ok, `${method} ${path.split("?")[0]} returned ${response.status}; reconcile recorded intent`);
    return response.status === 204 ? null : response.json();
  };
  context = await call("/dev/v1/context");
  assert.equal(context.scope, "DEV_ONLY");
  assert.ok(context.capabilities?.artifactRead && context.capabilities?.artifactUpload);
  const statePath = action === "stage" ? stagePath : arg;
  if (action === "stage") {
    const runId = safe(arg);
    const state = { schemaVersion: 1, origin, runId, tenantId: context.tenantId, principalId: context.principalId,
      workspaceId: context.selectedAuthorizedWorkspaceId, phase: "INITIAL", sources: {} };
    await createIntent(statePath, state);
    const effect = async (label, fn) => {
      state.phase = `${label}_INTENT`; await saveState(statePath, state);
      const result = await fn();
      state.phase = `${label}_COMPLETE`; await saveState(statePath, state);
      return result;
    };
    await effect("WORKSPACE", () => call("/api/v1/workspace-context", "PUT", { workspaceId: state.workspaceId }));
    const dist = resolve(ROOT, "libs/audio-video-client/dist");
    const [{ MediaOperationClient }, { MediaDevArtifactMetadataClient }] = await Promise.all([
      import(pathToFileURL(resolve(dist, "operations.js"))), import(pathToFileURL(resolve(dist, "dev-artifact-metadata.js"))),
    ]);
    const config = { baseUrl: origin, tenantId: state.tenantId, getAccessToken: () => token,
      defaultHeaders: { "X-Principal-Id": state.principalId },
      fetchImpl: (url, init) => fetch(url, { ...init, redirect: "error" }) };
    const uploads = new MediaOperationClient(config), metadata = new MediaDevArtifactMetadataClient(config);
    const upload = async (role, filename, contentType, bytes) => {
      const digest = sha(bytes);
      const session = await effect(`${role}_CREATE`, async () => {
        const s = await uploads.createUploadSession({ fileName: filename, contentType,
          expectedSizeBytes: bytes.length, expectedSha256: digest, classification: "INTERNAL", retention: "P30D",
          idempotencyKey: `j13-${runId}-${role}`, metadata: { scope: "DEV_ONLY", scenario: "J13_GENERATED_GEOMETRY" } });
        state[`${role}UploadId`] = s.uploadId;
        return s;
      });
      assert.equal(session.bytesReceived, 0, "Reconcile an existing upload before proceeding");
      const full = await effect(`${role}_CHUNK`, () => uploads.uploadPart(session, 0, new Blob([bytes])));
      const ref = await effect(`${role}_COMPLETE`, async () => {
        const completed = await uploads.completeUploadSession(full);
        assert.equal(completed.sha256, digest); assert.equal(completed.sizeBytes, bytes.length);
        const inspection = await metadata.inspectCompletedUpload(full.uploadId, completed.artifactId);
        const value = { artifactId: inspection.artifactId, versionId: inspection.versionId, sha256: digest };
        state.sources[role] = value;
        return value;
      });
      return ref;
    };
    const texture = await upload("texture", "j13-courtyard-tile.png", "image/png", pack.texture);
    const rigSpec = await upload("rigSpec", "j13-rig-geometry.json", "application/json", rigBytes(pack, texture));
    state.sources = { texture, rigSpec }; state.phase = "STAGED"; await saveState(statePath, state);
    console.log(JSON.stringify({ outcome: "STAGED_RIGHTS_REQUIRED", sources: state.sources }));
    return;
  }
  const lock = await open(statePath + ".bind-lock", "wx", 0o600);
  try {
    const state = JSON.parse(await readFile(statePath, "utf8"));
    assert.equal(state.schemaVersion, 1); assert.equal(state.origin, origin); contextMatches(context, state);
    assert.equal(state.phase, "STAGED", "Prior effects require reconciliation");
    for (const [role, ref] of Object.entries(state.sources)) {
      const expected = role === "texture" ? sha(pack.texture) : sha(rigBytes(pack, state.sources.texture));
      assert.equal(ref.sha256, expected);
      const rights = await call(`/dev/v1/rights/artifacts/${encodeURIComponent(ref.artifactId)}/versions/${encodeURIComponent(ref.versionId)}/attestations`);
      const attestations = requireProcessing(rights, ref, ["media.project.source-asset.attach", "media.project.render", "media.spatial.export"]);
      assert.ok(attestations.every(a => a.contentSha256 === expected), "Rights digest differs");
      await readExactContent(origin, token, state.tenantId, ref, role === "texture" ? pack.texture : rigBytes(pack, state.sources.texture));
    }
    const effect = async (label, fn) => {
      state.phase = `${label}_INTENT`; await saveState(statePath, state);
      const result = await fn();
      state.phase = `${label}_COMPLETE`; await saveState(statePath, state);
      return result;
    };
    const prefix = `j13-${safe(state.runId)}`;
    const created = await effect("PROJECT", async () => {
      const result = await call("/dev/v1/projects", "POST", { selectedAuthorizedWorkspaceId: state.workspaceId,
        title: "J13 generated rig inputs", requestId: `${prefix}-project` });
      state.projectId = result.project.projectId; state.revisionId = result.initialRevision.revisionId; return result;
    });
    assert.equal(created.project.ownerPrincipalId, state.principalId);
    const base = `/dev/v1/projects/${encodeURIComponent(state.projectId)}`;
    const timelineId = "rig-inputs";
    await effect("TIMELINE", async () => {
      const result = await call(base + "/timelines", "POST", { expectedHeadRevisionId: state.revisionId,
        timelineId, requestId: `${prefix}-timeline` }); state.revisionId = result.revision.revisionId;
    });
    const edits = [{ type: "addScene", sceneId: "rig-sources", order: 0 }, ...[0, 1].map(i => ({
      type: "addTrack", trackId: `rig-track-${i}`, sceneId: "rig-sources", trackKind: "VIDEO", order: i }))];
    await effect("SCAFFOLD", async () => {
      const result = await call(base + `/timelines/${timelineId}/edits`, "POST", { expectedHeadRevisionId: state.revisionId,
        requestId: `${prefix}-scaffold`, edits }); state.revisionId = result.revision.revisionId;
    });
    await effect("ATTACH", async () => {
      const result = await call(base + `/timelines/${timelineId}/edits`, "POST", { expectedHeadRevisionId: state.revisionId,
        requestId: `${prefix}-attach`, edits: sourceClips(state.sources) }); state.revisionId = result.revision.revisionId;
    });
    const input = { projectId: state.projectId, revisionId: state.revisionId, requestId: `${prefix}-render`,
      rigSpec: { artifactId: state.sources.rigSpec.artifactId, versionId: state.sources.rigSpec.versionId },
      texture: { artifactId: state.sources.texture.artifactId, versionId: state.sources.texture.versionId } };
    checkProject(await call(base), context, input);
    state.input = input; state.phase = "BOUND"; await saveState(statePath, state);
    console.log(JSON.stringify({ outcome: "BOUND", input }));
  } finally { await lock.close(); await unlink(statePath + ".bind-lock"); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => { console.error(String(error.message).slice(0, 512)); process.exitCode = 1; });
}
