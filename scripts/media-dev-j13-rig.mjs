#!/usr/bin/env node
/** Run J13 against already registered, authorized sources in a current project.
 * Set GHATANA_MEDIA_BASE_URL and GHATANA_MEDIA_BEARER_TOKEN, then run
 * node scripts/media-dev-j13-rig.mjs verify input.json
 * node scripts/media-dev-j13-rig.mjs render input.json new-state.json
 * node scripts/media-dev-j13-rig.mjs reopen state.json
 * Input contains projectId, revisionId, requestId, and rigSpec and texture
 * objects with artifactId and versionId. Render performs one submission.
 * To prepare the spec after registering the exact texture, run
 * node scripts/media-dev-j13-rig.mjs prepare <texture-artifact-id> <texture-version-id> <new-file.json>
 */
import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import { open, readFile, rename, unlink, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const ROOT = resolve(fileURLToPath(new URL("..", import.meta.url)));
const PACK = "examples/media-reference-pack/geometry-animation-v1";
const PURPOSES = ["media.project.render", "media.spatial.export"];
const sha256 = bytes => createHash("sha256").update(bytes).digest("hex");
const id = value => {
  assert.ok(typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(value), "Invalid opaque ID");
  return value;
};
const versionId = value => {
  assert.ok(typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(value), "Invalid opaque version ID");
  return value;
};

export function localOrigin(value) {
  const url = new URL(value);
  assert.ok(["http:", "https:"].includes(url.protocol) && ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
    && url.pathname === "/" && !url.username && !url.password && !url.search && !url.hash, "A loopback origin is required");
  return url.origin;
}

export function prepareRigSpec(spec, texture) {
  id(texture.artifactId); versionId(texture.versionId);
  const expected = structuredClone(spec);
  assert.equal(expected.assets.length, 1);
  expected.assets[0].artifactId = texture.artifactId;
  expected.assets[0].artifactVersionId = texture.versionId;
  return expected;
}

/** Human MEDIA_RIGHTS declarations cover PROCESSING; licensed records require exact purpose decisions. */
export function requireProcessing(rights, ref, purposes = PURPOSES) {
  assert.equal(rights.scope, "DEV_ONLY");
  assert.equal(rights.artifactId, ref.artifactId);
  assert.equal(rights.artifactVersionId, ref.versionId);
  const matches = decision => rights.attestations.filter(a => decision?.attestationIds?.includes(a.attestationId)
    && a.artifactId === ref.artifactId && a.artifactVersionId === ref.versionId
    && a.statementKind === "MEDIA_RIGHTS" && !a.revocation);
  const attestations = [];
  for (const purpose of purposes) {
    const specific = rights.processingAdmissionByPurpose?.[purpose];
    const decision = specific ?? rights.admission?.PROCESSING;
    assert.equal(decision?.verdict, "ADMITTED", `Current ${purpose} rights required`);
    const admitted = matches(decision).filter(a => specific || (a.origin === "HUMAN_DECLARATION"
      && a.statementKind === "MEDIA_RIGHTS" && a.scopes?.includes("PROCESSING")));
    assert.ok(admitted.length > 0, "Exact admitted rights attestation required");
    attestations.push(...admitted);
  }
  return attestations;
}

export function checkProject(readback, context, input) {
  const { project, currentRevision: revision } = readback;
  assert.equal(readback.scope, "DEV_ONLY");
  assert.equal(project.tenantId, context.tenantId);
  assert.equal(project.ownerPrincipalId, context.principalId);
  assert.equal(project.workspaceId, context.selectedAuthorizedWorkspaceId);
  assert.equal(project.projectId, input.projectId);
  assert.equal(project.headRevisionId, input.revisionId, "Project revision changed");
  assert.equal(revision.tenantId, context.tenantId);
  assert.equal(revision.projectId, input.projectId);
  assert.equal(revision.revisionId, input.revisionId);
  const sources = revision.timelines.flatMap(t => t.graph.clips.map(c => c.source));
  for (const ref of [input.rigSpec, input.texture]) {
    assert.ok(sources.some(s => s.artifactId === ref.artifactId && s.artifactVersionId === ref.versionId),
      "Current project revision must contain both exact source versions");
  }
}

/** All rights checks precede any source content read. The server independently rechecks at dispatch. */
export async function verifyRigInputs(input, request, pack) {
  id(input.projectId); id(input.revisionId); id(input.requestId);
  for (const ref of [input.rigSpec, input.texture]) { id(ref.artifactId); versionId(ref.versionId); }
  const context = await request("GET", "/dev/v1/context");
  assert.equal(context.scope, "DEV_ONLY");
  for (const value of [context.tenantId, context.principalId, context.selectedAuthorizedWorkspaceId]) {
    assert.ok(typeof value === "string" && value.length > 0 && value.length <= 512, "Invalid authenticated context");
  }
  assert.ok(context.capabilities?.artifactRead && context.capabilities?.artifactUpload, "Artifact permissions required");
  checkProject(await request("GET", `/dev/v1/projects/${input.projectId}`), context, input);
  const sources = [input.rigSpec, input.texture];
  const checked = [];
  for (const ref of sources) {
    const path = `/dev/v1/artifacts/${ref.artifactId}`;
    const meta = await request("GET", `${path}/metadata?versionId=${encodeURIComponent(ref.versionId)}`);
    assert.equal(meta.outcome, "SUCCEEDED");
    const summary = meta.outputs.find(o => o.artifactType === "authorized-artifact-version-summary")?.payload;
    assert.equal(summary?.artifactId, ref.artifactId);
    assert.equal(summary?.versionId, ref.versionId);
    const rights = await request("GET", `/dev/v1/rights/artifacts/${ref.artifactId}/versions/${encodeURIComponent(ref.versionId)}/attestations`);
    const attestations = requireProcessing(rights, ref);
    const hashes = new Set(attestations.map(a => a.contentSha256));
    assert.equal(hashes.size, 1);
    checked.push({ ref, summary, sha256: [...hashes][0], path });
  }
  const content = [];
  for (const { ref, summary, sha256: digest, path } of checked) {
    assert.ok(/^[a-f0-9]{64}$/u.test(digest));
    assert.ok(Number.isSafeInteger(summary.declaredByteLength) && summary.declaredByteLength > 0
      && summary.declaredByteLength <= 1024 * 1024, "Unexpected source size");
    const bytes = await request("GET", `${path}/content?versionId=${encodeURIComponent(ref.versionId)}`,
      undefined, { "If-Match": `sha256:${digest}` }, summary.declaredByteLength);
    assert.equal(bytes.length, summary.declaredByteLength);
    assert.equal(sha256(bytes), digest);
    content.push(bytes);
  }
  assert.equal(checked[0].summary.declaredMediaType, "application/json");
  assert.equal(checked[1].summary.declaredMediaType, "image/png");
  assert.equal(sha256(content[1]), pack.textureSha256, "Texture differs from the generated source pack");
  const expected = prepareRigSpec(pack.spec, input.texture);
  assert.deepEqual(JSON.parse(content[0].toString("utf8")), expected, "Rig differs from the generated source pack");
  // Detect a project edit during preflight. The host also revalidates the revision at dispatch.
  checkProject(await request("GET", `/dev/v1/projects/${input.projectId}`), context, input);
  return checked.map(({ ref, sha256 }) => ({ tenantId: context.tenantId, ...ref, sha256 }));
}

export async function runRig(action, input, request, pack, hooks = {}) {
  assert.ok(["verify", "render"].includes(action), "Use verify or render");
  if (action === "render") assert.ok(hooks.beforeSubmit && hooks.afterSubmit, "Durable submission fence required");
  const sources = await verifyRigInputs(input, request, pack);
  if (action === "verify") return { outcome: "VERIFIED_INPUTS", sources };
  const body = { requestId: input.requestId, projectRevision: { projectId: input.projectId, revisionId: input.revisionId },
    rigSpec: input.rigSpec, animationIntent: "Animate the supplied rig using its exact registered keyframes.", encoder: { crf: 14 } };
  await hooks.beforeSubmit?.(sources);
  // A transport failure after POST has unknown outcome. Never automatically submit again.
  const result = await request("POST", "/dev/v1/rigs/renders", body);
  assert.equal(result.scope, "DEV_ONLY");
  id(result.renderId);
  await hooks.afterSubmit?.(result);
  return reopenRig(result, sources, request, input);
}

export async function reopenRig(result, sources, request, input) {
  assert.equal(result.scope, "DEV_ONLY");
  let reopened;
  try {
    reopened = await request("GET", `/dev/v1/rigs/renders/${id(result.renderId)}`);
  } catch {
    throw new Error(`Render ${result.renderId} was submitted but readback failed. Reconcile before retrying.`);
  }
  assert.equal(reopened.renderId, result.renderId);
  assert.deepEqual(reopened.glb, result.glb);
  assert.equal(reopened.manifest?.projectBinding?.tenantId, sources[0].tenantId);
  assert.equal(reopened.manifest.projectBinding.projectId, input.projectId);
  assert.equal(reopened.manifest.projectBinding.revisionId, input.revisionId);
  const sourceRefs = sources.map(s => ({ tenantId: s.tenantId, artifactId: s.artifactId, versionId: s.versionId }));
  const sortRefs = refs => [...refs].sort((a, b) => a.tenantId.localeCompare(b.tenantId)
    || a.artifactId.localeCompare(b.artifactId) || a.versionId.localeCompare(b.versionId));
  assert.deepEqual(sortRefs(reopened.manifest.sourceVersions), sortRefs(sourceRefs));
  return { outcome: "REOPENED_DEV_RENDER", sources, renderId: result.renderId, glb: result.glb, video: result.video };
}

async function syncDirectory(path) {
  const directory = await open(dirname(path), "r");
  try { await directory.sync(); } finally { await directory.close(); }
}

/** Exclusive creation and fsync fence dispatch across processes and interruptions. */
export async function createIntent(path, state) {
  const file = await open(path, "wx", 0o600);
  try {
    await file.writeFile(JSON.stringify(state, null, 2) + "\n");
    await file.sync();
  } finally { await file.close(); }
  await syncDirectory(path);
}

export async function saveState(path, state) {
  const temporary = `${path}.${randomUUID()}.tmp`;
  try {
    const file = await open(temporary, "wx", 0o600);
    try {
      await file.writeFile(JSON.stringify(state, null, 2) + "\n");
      await file.sync();
    } finally { await file.close(); }
    await rename(temporary, path);
    await syncDirectory(path);
  } finally { await unlink(temporary).catch(() => {}); }
}

export async function submitRigOnce(path, origin, input, request, pack) {
  let state;
  return runRig("render", input, request, pack, {
    beforeSubmit: async sources => {
      const context = await request("GET", "/dev/v1/context");
      assert.ok(sources.every(s => s.tenantId === context.tenantId), "Authenticated tenant changed");
      state = { schemaVersion: 1, origin, tenantId: context.tenantId, principalId: context.principalId,
        workspaceId: context.selectedAuthorizedWorkspaceId, input, sources, phase: "SUBMISSION_INTENT" };
      try { await createIntent(path, state); } catch (error) {
        if (error.code === "EEXIST") throw new Error("Prior submission requires read-only reconciliation; use reopen with the saved state.");
        throw error;
      }
    },
    afterSubmit: async result => {
      state.phase = "RENDER_IDENTIFIED";
      state.result = result;
      await saveState(path, state);
    },
  });
}

export async function reopenSavedRig(path, origin, request) {
  const state = JSON.parse(await readFile(path, "utf8"));
  assert.equal(state.schemaVersion, 1);
  assert.equal(state.origin, origin, "Saved origin differs");
  const context = await request("GET", "/dev/v1/context");
  assert.equal(context.scope, "DEV_ONLY");
  assert.equal(context.tenantId, state.tenantId);
  assert.equal(context.principalId, state.principalId);
  assert.equal(context.selectedAuthorizedWorkspaceId, state.workspaceId);
  assert.ok(state.phase === "RENDER_IDENTIFIED" && state.result?.renderId,
    "Render outcome unknown. Reconcile the saved requestId with the host before any further submission.");
  return reopenRig(state.result, state.sources, request, state.input);
}

async function main() {
  const [action, inputPath, third, outputPath] = process.argv.slice(2);
  const textureVersion = third;
  assert.ok(inputPath, "Usage: node scripts/media-dev-j13-rig.mjs verify|render|reopen <input-or-state.json> [new-state.json] or prepare <texture-id> <texture-version> <new-file.json>");
  const manifest = JSON.parse(await readFile(resolve(ROOT, PACK, "manifest.json"), "utf8"));
  const specFile = manifest.artifacts.find(a => a.path === "j13-rig-geometry.spec.json");
  const textureFile = manifest.artifacts.find(a => a.path === "j13-courtyard-tile.png");
  const spec = await readFile(resolve(ROOT, PACK, specFile.path));
  const texture = await readFile(resolve(ROOT, PACK, textureFile.path));
  assert.equal(sha256(spec), specFile.sha256); assert.equal(sha256(texture), textureFile.sha256);
  if (action === "prepare") {
    assert.ok(textureVersion && outputPath, "Texture identity and a new output file are required");
    const prepared = Buffer.from(JSON.stringify(prepareRigSpec(JSON.parse(spec), {
      artifactId: inputPath, versionId: textureVersion,
    }), null, 2) + "\n");
    await writeFile(outputPath, prepared, { flag: "wx", mode: 0o600 });
    console.log(JSON.stringify({ outcome: "PREPARED_LOCAL_SPEC", sha256: sha256(prepared) }));
    return;
  }
  const origin = localOrigin(process.env.GHATANA_MEDIA_BASE_URL);
  const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
  assert.ok(token && !token.startsWith("Bearer "), "A raw DEV bearer is required");
  const request = async (method, path, body, extra = {}, limit) => {
    let response;
    try {
      response = await fetch(origin + path, { method, redirect: "error", cache: "no-store", credentials: "omit",
        signal: AbortSignal.timeout(120_000), headers: { Authorization: `Bearer ${token}`, ...extra,
          ...(body ? { "Content-Type": "application/json" } : {}) }, ...(body ? { body: JSON.stringify(body) } : {}) });
    } catch {
      throw new Error(method === "POST" ? "Render outcome unknown. Reconcile the same requestId before retrying."
        : "Media host unavailable");
    }
    if (method === "POST" && response.status >= 500) {
      throw new Error("Render outcome unknown. Reconcile the same requestId before retrying.");
    }
    assert.ok(response.ok, `Media ${method} ${path.split("?")[0]} returned ${response.status}`);
    if (!limit) {
      try { return await response.json(); } catch (error) {
        if (method === "POST") throw new Error("Render outcome unknown. Reconcile the same requestId before retrying.");
        throw error;
      }
    }
    const reader = response.body.getReader(); const chunks = []; let size = 0;
    try {
      for (;;) {
        const { done, value } = await reader.read(); if (done) break;
        size += value.length; assert.ok(size <= limit, "Source exceeds its declared size"); chunks.push(Buffer.from(value));
      }
    } finally { await reader.cancel().catch(() => {}); }
    return Buffer.concat(chunks);
  };
  const pack = { spec: JSON.parse(spec), textureSha256: textureFile.sha256 };
  if (action === "reopen") {
    console.log(JSON.stringify(await reopenSavedRig(inputPath, origin, request)));
    return;
  }
  const input = JSON.parse(await readFile(inputPath, "utf8"));
  if (action === "render") {
    assert.ok(third, "A new durable state file is required for render");
    console.log(JSON.stringify(await submitRigOnce(third, origin, input, request, pack)));
  } else {
    assert.equal(action, "verify", "Use verify, render, reopen, or prepare");
    console.log(JSON.stringify(await runRig(action, input, request, pack)));
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => { console.error(String(error.message).slice(0, 512)); process.exitCode = 1; });
}
