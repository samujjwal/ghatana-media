#!/usr/bin/env node
/** DEV-only machine-authored J18 alternative. This does not satisfy owner-authored PXD-299. */
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { J18_GENERATED_PROFILE, runJ18ClientAction } from "./lib/media-dev-j18-client.mjs";
import { assertJ18Published, reconcileJ18ReadOnly, saveJ18State, submitJ18Once, verifyJ18Master } from "./lib/media-dev-j18-publication.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const ATTACH = "media.project.source-asset.attach";
const RENDER = "media.recording.render";
const SOURCE_IDS = Object.freeze({
  videoA: "media.verified-license.j18.video-a.v1",
  videoB: "media.verified-license.j18.video-b.v1",
  music: "media.verified-license.j18.music-jingle.v1",
  tone: "media.verified-license.j18.digital-tone.v1",
  caption: "media.verified-license.j18.descriptive-vtt.v1",
  overlay: "media-verified-generated-j18-credit-v1",
  narration: "media-verified-generated-j18-narration-v1",
});
const TYPES = { ".mp4": "video/mp4", ".wav": "audio/wav", ".vtt": "text/vtt", ".png": "image/png" };
const sha256 = (bytes) => createHash("sha256").update(bytes).digest("hex");
const json = async (path) => JSON.parse(await readFile(path, "utf8"));
const safeId = (value, name) => {
  assert.ok(typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(value), `Invalid ${name}`);
  return value;
};

/** Read and verify the entire bounded pack before any remote mutation. */
export async function loadCreativeSources(root = ROOT) {
  const licensedDir = resolve(root, "examples/media-reference-pack/j18-licensed-v1/prepared");
  const generatedDir = resolve(root, "examples/media-reference-pack/j18-generated-creative-v1");
  const [licensed, generated, catalog] = await Promise.all([
    json(resolve(licensedDir, "manifest.json")), json(resolve(generatedDir, "manifest.json")),
    json(resolve(root, "config/development/verified-source-license-catalog.json")),
  ]);
  assert.equal(generated.schemaVersion, "ghatana.media.j18-generated-creative.v1");
  assert.equal(generated.scope, "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE");
  assert.equal(generated.ownerAuthored, false);
  assert.equal(generated.satisfiesPxd299OwnerOverlay, false);
  assert.equal(generated.generator?.path, "prepare-j18-generated-credit.py");
  assert.equal(sha256(await readFile(resolve(root, "examples/media-reference-pack", generated.generator.path))),
    generated.generator.sha256, "Generated creative recipe changed");
  assert.equal(generated.sourcePack?.path, "examples/media-reference-pack/j18-licensed-v1/prepared/manifest.json");
  assert.equal(sha256(await readFile(resolve(root, generated.sourcePack.path))), generated.sourcePack.sha256,
    "Generated creative source pack changed");
  assert.equal(generated.voice?.modelId, "hexgrad/Kokoro-82M");
  assert.equal(generated.voice?.revision, "f3ff3571791e39611d31c381e3a41a3af07b4987");
  assert.equal(generated.voice?.spdxLicense, "Apache-2.0");
  assert.equal(generated.voice?.voice, "af_heart");
  assert.equal(generated.voice?.cloning, false);
  const generatedManifestDigest = sha256(await readFile(resolve(generatedDir, "manifest.json")));
  const generatedLicenseDigest = sha256(await readFile(resolve(generatedDir, "LICENSE.txt")));
  const roles = {
    videoA: [licensedDir, "video-a.mp4"], videoB: [licensedDir, "video-b.mp4"],
    music: [licensedDir, "music-jingle.wav"], tone: [licensedDir, "digital-tone.wav"],
    caption: [licensedDir, "captions.vtt"], overlay: [generatedDir, "generated-credit.png"],
    narration: [generatedDir, "stock-narration.wav"],
  };
  const result = {};
  for (const [role, [directory, filename]] of Object.entries(roles)) {
    const entries = catalog.entries.filter((entry) => entry.id === SOURCE_IDS[role]);
    assert.equal(entries.length, 1, `Catalog entry missing or ambiguous for ${role}`);
    const entry = entries[0];
    const manifest = directory === licensedDir ? licensed : generated;
    if (directory === generatedDir) {
      assert.equal(entry.preparationManifestSha256, generatedManifestDigest, `Generated manifest differs from catalog for ${role}`);
      assert.equal(entry.verificationEvidenceSha256, generatedLicenseDigest, `Generated license differs from catalog for ${role}`);
      assert.equal(entry.licenseId, "CC0-1.0");
    }
    const files = manifest.files.filter((file) => file.path === filename);
    assert.equal(files.length, 1, `Manifest entry missing or ambiguous for ${role}`);
    assert.equal(entry.scope, "PROCESSING");
    assert.ok(!entry.requiresHumanConsent && Date.parse(entry.expiresAt) > Date.now(), `Catalog entry unavailable for ${role}`);
    assert.ok([ATTACH, RENDER].every((purpose) => entry.allowedProcessingPurposes.includes(purpose)));
    const bytes = await readFile(resolve(directory, filename));
    assert.ok(bytes.length > 0 && bytes.length <= 4 * 1024 * 1024, `Source size out of bounds for ${role}`);
    const digest = sha256(bytes);
    assert.equal(digest, files[0].sha256, `Manifest digest mismatch for ${role}`);
    assert.equal(digest, entry.preparedArtifactSha256, `Catalog digest mismatch for ${role}`);
    const contentType = Object.entries(TYPES).find(([ext]) => filename.endsWith(ext))?.[1];
    assert.ok(contentType);
    if (directory === generatedDir) {
      assert.equal(files[0].sizeBytes, bytes.length, `Generated size mismatch for ${role}`);
      assert.equal(files[0].contentType, contentType, `Generated type mismatch for ${role}`);
    }
    result[role] = { filename, contentType, bytes, digest, entry };
  }
  return result;
}

export function creativeClips(sources) {
  const time = (ticks, clock) => ({ ticks: String(ticks), rateNumerator: "1000", rateDenominator: "1", clock });
  const clip = (clipId, trackId, role, sourceOut, storyStart, duration) => {
    const source = sources[role];
    return { clipId, sceneId: "scene-main", trackId,
      source: { artifactId: safeId(source?.artifactId, "artifactId"),
        artifactVersionId: safeId(source?.versionId, "versionId") },
      sourceIn: time(0, "SOURCE_PRESENTATION"), sourceOut: time(sourceOut, "SOURCE_PRESENTATION"),
      storyStart: time(storyStart, "STORY"), storyDuration: time(duration, "STORY") };
  };
  // The canonical profile has exactly two audio clips. The separately licensed tone is registered
  // for reuse and is not inserted as a third audio layer into this profile.
  // ov-1 is the profile's clip slot. Authorship belongs to the exact source's
  // catalog provenance; the generated source never establishes PXD-299.
  return [
    clip("video-a", "video-main", "videoA", 4000, 0, 4000),
    clip("video-b", "video-main", "videoB", 4000, 4000, 4000),
    clip("aud-nar", "narration-main", "narration", 8000, 0, 8000),
    clip("aud-mus", "music-main", "music", 8000, 0, 8000),
    clip("caption-1", "caption-main", "caption", 8000, 0, 8000),
    clip("ov-1", "overlay-main", "overlay", 2000, 2000, 2000),
  ];
}

export function validateOrigin(value) {
  const url = new URL(value);
  assert.ok(["http:", "https:"].includes(url.protocol) && ["127.0.0.1", "localhost", "[::1]"].includes(url.hostname)
    && !url.username && !url.password && url.pathname === "/" && !url.search && !url.hash,
  "An uncredentialed loopback Media origin is required");
  return url.origin;
}

export async function loadPorts(config) {
  const dist = resolve(ROOT, "libs/audio-video-client/dist");
  const [operations, metadata, timeline, canonical, render] = await Promise.all([
    import(pathToFileURL(resolve(dist, "operations.js"))),
    import(pathToFileURL(resolve(dist, "dev-artifact-metadata.js"))),
    import(pathToFileURL(resolve(dist, "dev-project-timeline.js"))),
    import(pathToFileURL(resolve(dist, "canonical-operations.js"))),
    import(pathToFileURL(resolve(dist, "dev-render-export.js"))),
  ]);
  return {
    uploads: new operations.MediaOperationClient(config),
    metadata: new metadata.MediaDevArtifactMetadataClient(config),
    timelineClient: new timeline.MediaDevProjectTimelineClient(config),
    canonicalClient: new canonical.MediaCanonicalClient(config),
    render: new render.MediaDevOnlyRenderExportClient(config),
  };
}

async function registerSources(state, sources, ports, config, checkpoint) {
  const send = async (path, token, method, body) => {
    const response = await fetch(config.baseUrl + path, { method, redirect: "error",
      signal: AbortSignal.timeout(15000), headers: { Authorization: `Bearer ${token}`,
        "X-Tenant-Id": state.tenantId, "Content-Type": "application/json" },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
    if (![200, 201].includes(response.status)) throw new Error(`License operation failed with HTTP ${response.status}`);
    return response.json();
  };
  for (const [role, source] of Object.entries(sources)) {
    const entry = source.entry;
    const record = state.sources[role] ??= {};
    if (!record.uploadId) {
      const session = await ports.uploads.createUploadSession({
        fileName: source.filename, contentType: source.contentType, expectedSizeBytes: source.bytes.length,
        expectedSha256: source.digest, classification: "INTERNAL", retention: "P30D",
        idempotencyKey: `j18-creative-${state.runId}-${role}`,
        metadata: { scope: "DEV_ONLY", creativeScenario: "J18_MACHINE_AUTHORED_ALTERNATIVE",
          catalogEntryId: entry.id, preparedSha256: source.digest, sourceUrl: entry.sourceUrl,
          upstreamArchiveSha256: entry.upstreamArchiveSha256 ?? entry.upstreamAssetSha256,
          licenseId: entry.licenseId, licenseVersion: entry.licenseVersion },
      });
      record.uploadId = session.uploadId;
      await checkpoint();
    }
    let session = await ports.uploads.getUploadSession(record.uploadId);
    assert.equal(session.expectedSha256, source.digest);
    assert.equal(session.expectedSizeBytes, source.bytes.length);
    if (session.status === "OPEN" && session.bytesReceived === 0) {
      session = await ports.uploads.uploadPart(session, 0, new Blob([source.bytes]));
    }
    assert.equal(session.bytesReceived, source.bytes.length, `Incomplete upload for ${role}; reconcile its existing session`);
    const completed = await ports.uploads.completeUploadSession(session);
    assert.equal(completed.sha256, source.digest);
    assert.equal(completed.sizeBytes, source.bytes.length);
    const inspection = await ports.metadata.inspectCompletedUpload(record.uploadId, completed.artifactId);
    record.artifactId = inspection.artifactId;
    record.versionId = inspection.versionId;
    await checkpoint();
    const rights = await send(`/dev/v1/rights/artifacts/${encodeURIComponent(record.artifactId)}/versions/${encodeURIComponent(record.versionId)}/attestations`,
      process.env.GHATANA_MEDIA_BEARER_TOKEN, "GET");
    // Upload completion registers catalog licenses through the product registrar. Reissuing
    // that decision as a different registrar conflicts with the original durable identity.
    const matches = rights.attestations.filter((a) => a.origin === "VERIFIED_LICENSE"
      && a.contentSha256 === source.digest && a.licenseProvenance?.catalogEntryId === entry.id
      && a.licenseProvenance?.catalogVersion === entry.catalogVersion);
    assert.equal(matches.length, 1, "Exact automatic catalog registration must be available");
    assert.ok([ATTACH, RENDER].every((p) => rights.processingAdmissionByPurpose?.[p]?.verdict === "ADMITTED"));
    record.attestationId = matches[0].attestationId;
    await checkpoint();
  }
}

async function main() {
  const [action, statePath, confirmation, outputDir] = process.argv.slice(2);
  assert.ok(["register", "create", "attach", "prepare", "submit", "inspect", "download"].includes(action) && statePath,
    "Usage: node scripts/media-dev-j18-creative.mjs <register|create|attach|prepare|submit|inspect|download> <state.json> [effect-digest] [output-dir]");
  const baseUrl = validateOrigin(process.env.GHATANA_MEDIA_BASE_URL);
  const tenantId = safeId(process.env.GHATANA_MEDIA_TENANT_ID, "tenant");
  const principalId = safeId(process.env.GHATANA_MEDIA_PRINCIPAL_ID, "principal");
  const workspaceId = safeId(process.env.GHATANA_MEDIA_WORKSPACE_ID, "workspace");
  const runId = safeId(process.env.GHATANA_MEDIA_J18_RUN_ID, "run ID");
  const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
  assert.ok(token, "An authorized Media bearer is required");
  const sources = await loadCreativeSources();
  let state;
  try { state = await json(statePath); } catch (error) {
    if (error.code !== "ENOENT" || action !== "register") throw error;
    state = { schemaVersion: 2, scenario: "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE",
      ownerAuthored: false, satisfiesPxd299OwnerOverlay: false, baseUrl, tenantId, principalId, workspaceId, runId, sources: {} };
  }
  for (const [key, value] of Object.entries({ baseUrl, tenantId, principalId, workspaceId, runId })) {
    assert.equal(state[key], value, `State ${key} does not match current authorized context`);
  }
  if (!["inspect", "download"].includes(action)) {
    assert.equal(state.schemaVersion, 2, "Legacy state requires read-only reconciliation before further effects");
  }
  const config = { baseUrl, tenantId, getAccessToken: () => token,
    defaultHeaders: { "X-Principal-Id": principalId }, requestTimeoutMs: 15000,
    fetchImpl: (url, init) => fetch(url, { ...init, redirect: "error" }) };
  const ports = await loadPorts(config);
  const checkpoint = () => saveJ18State(statePath, state);
  const identity = { tenantId, principalId, expectedWorkspaceId: workspaceId };
  const act = (input) => runJ18ClientAction({ ...identity, ...input }, ports);
  if (action === "register") {
    await registerSources(state, sources, ports, config, checkpoint);
  } else {
    assert.ok(Object.keys(SOURCE_IDS).every((role) => state.sources[role]?.attestationId), "Register all exact sources first");
    if (action === "create") {
      if (!state.project) {
        state.project = await act({ action, projectTitle: "DEV machine-authored J18 alternative",
          projectRequestId: `j18-project-${runId}`, timelineId: "timeline-main",
          timelineRequestId: `j18-timeline-${runId}`, structureRequestId: `j18-structure-${runId}` });
        await checkpoint();
      }
    } else if (action === "attach") {
      assert.ok(state.project, "Create the project first");
      if (!state.attached) {
        state.attached = await act({ action, projectId: state.project.projectId,
          expectedHeadRevisionId: state.project.revisionId, timelineId: state.project.timelineId,
          requestId: `j18-attach-${runId}`, clips: creativeClips(state.sources) });
        await checkpoint();
      }
    } else if (action === "prepare") {
      assert.ok(state.attached, "Attach sources with current project source-use authority first");
      assert.ok(!state.submissionIntent && !state.admission, "Prior submission requires reconciliation");
      const prepared = await act({ action, projectId: state.project.projectId,
        expectedHeadRevisionId: state.attached.revisionId, timelineId: state.project.timelineId,
        requestId: `j18-render-${runId}`, purposeRef: "purpose-render", expectedProfile: J18_GENERATED_PROFILE });
      state.requestId = prepared.preparation.requestId;
      state.preparation = prepared.preparation;
      await checkpoint();
      console.log(JSON.stringify({ outcome: "PREPARED", effectDigest: state.preparation.effectDigest,
        ownerAuthored: false, satisfiesPxd299OwnerOverlay: false }));
      return;
    } else if (action === "submit") {
      assert.ok(state.schemaVersion === 2 && state.preparation && confirmation === state.preparation.effectDigest,
        "Explicit confirmation of the exact prepared effect digest is required");
      state.admission = await submitJ18Once(statePath, { baseUrl, tenantId, principalId, workspaceId, runId },
        preparation => act({ action, projectId: state.project.projectId,
          expectedHeadRevisionId: state.attached.revisionId, requestId: state.requestId,
          purposeRef: "purpose-render", preparation, confirmedEffectDigest: confirmation,
          expectedProfile: J18_GENERATED_PROFILE }));
    } else {
      let ack = state.admission;
      let readback;
      if (ack?.outcome === "REQUEST_ACKNOWLEDGED") {
        readback = await ports.canonicalClient.getFinalRenderJobReadback(
          ack.logicalJobId, ack.requestId, ack.requestFingerprint);
      } else {
        assert.equal(action, "inspect", "An acknowledged and verified publication is required for download");
        const reconciliation = await reconcileJ18ReadOnly(state, ports.canonicalClient);
        if (reconciliation.outcome !== "OBSERVED") {
          console.log(JSON.stringify(reconciliation));
          return;
        }
        ack = reconciliation.observed;
        readback = reconciliation.readback;
      }
      if (readback.outcome === "OBSERVED" && readback.readObservation.effectFinality === "PUBLISHED") {
        const result = assertJ18Published(readback, ack, { tenantId, projectId: state.project.projectId,
          revisionId: state.attached.revisionId, timelineId: state.project.timelineId,
          timelineVersion: state.attached.semanticVersionId }, state.preparation);
        if (action === "download") {
          assert.ok(outputDir, "A new output directory is required");
          const bundle = await ports.render.readJ18MultitrackPlaybackBundle(readback,
            { maxVideoBytes: 64 * 1024 * 1024, maxCaptionBytes: 1024 * 1024 });
          const { mkdir } = await import("node:fs/promises");
          await mkdir(outputDir, { mode: 0o700 });
          await writeFile(resolve(outputDir, "master.mp4"), bundle.video, { mode: 0o600, flag: "wx" });
          await writeFile(resolve(outputDir, "captions.vtt"), bundle.captions, { mode: 0o600, flag: "wx" });
          const verified = await verifyJ18Master(resolve(outputDir), bundle.video, bundle.captions, result,
            sources.caption.bytes, sources.overlay.bytes);
          console.log(JSON.stringify({ outcome: "DOWNLOADED_AND_DECODED", ...verified,
            ownerAuthored: false, satisfiesPxd299OwnerOverlay: false }));
          return;
        }
      }
      console.log(JSON.stringify({ outcome: readback.outcome,
        effectFinality: readback.readObservation?.effectFinality ?? "UNKNOWN",
        ownerAuthored: false, satisfiesPxd299OwnerOverlay: false }));
      return;
    }
  }
  console.log(JSON.stringify({ outcome: action.toUpperCase(), ownerAuthored: false, satisfiesPxd299OwnerOverlay: false }));
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch((error) => {
    console.error(`${error.name}: ${String(error.message).slice(0, 512)}`);
    process.exitCode = 1;
  });
}
