import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

const SHA256 = /^[a-f0-9]{64}$/u;
const J18_RESULT_SCHEMA = "media.render-result-contract.j18-multitrack-master.v1";
const J18_PROFILE = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";

function requireText(value, label) {
  assert.equal(typeof value, "string", `${label} must be a string`);
  assert.ok(value.length > 0, `${label} must be nonempty`);
  return value;
}

function requireDigest(value, label) {
  assert.match(value, SHA256, `${label} must be a lower-case SHA-256 digest`);
  return value;
}

function assertVersionIdentity(reference, tenantId, label, scoped = true) {
  assert.ok(reference && typeof reference === "object", `${label} must be an artifact version reference`);
  if (scoped) assert.equal(reference.tenantId, tenantId, `${label} tenant must match the published job`);
  requireText(reference.artifactId, `${label} artifactId`);
  requireText(reference.versionId, `${label} versionId`);
}

/** Select and check the SDK's mutually exclusive published recorder or J18 result variant. */
export function selectPublishedRenderResult(observation) {
  assert.equal(observation?.outcome, "OBSERVED");
  assert.equal(observation?.readObservation?.effectFinality, "PUBLISHED");
  const job = observation.job;
  assert.equal(job?.jobType, "RENDER");
  assert.equal(job?.status, "COMPLETED");
  requireText(job.jobId, "jobId");
  requireText(job.requestId, "requestId");
  assert.equal(observation.readObservation.tenantId, observation.tenantId);
  assert.equal(observation.readObservation.principalId, observation.principalId);
  assert.equal(job.tenantId, observation.tenantId);
  assert.equal(job.principalId, observation.principalId);

  const hasJ18 = Object.hasOwn(observation, "j18MultitrackRenderResult");
  const hasRecorder = Object.hasOwn(observation, "recorderRenderResult");
  assert.notEqual(hasJ18, hasRecorder, "published readback must expose exactly one typed result variant");
  const kind = hasJ18 ? "J18_MULTITRACK_RENDER" : "RECORDER_RENDER";
  const result = hasJ18 ? observation.j18MultitrackRenderResult : observation.recorderRenderResult;
  assert.ok(result && typeof result === "object", "published render result is required");

  assert.equal(result.logicalJobId, job.jobId, "typed result job identity must match the inspected job");
  assert.equal(result.requestId, job.requestId, "typed result request identity must match the inspected job");
  assert.match(job.requestFingerprint, /^sha256:[a-f0-9]{64}$/u);
  assert.equal(result.requestFingerprint, job.requestFingerprint.slice("sha256:".length),
    "typed result fingerprint must match the inspected job");
  assert.equal(result.jobRevisionRef.tenantId, job.tenantId);
  assert.equal(result.jobRevisionRef.jobId, job.jobId);
  assert.equal(result.jobRevisionRef.revision, job.version);

  const authority = result.resultAuthorityRef;
  assert.equal(authority.owner, "media_processing_jobs");
  assert.equal(authority.tenantId, job.tenantId);
  assert.equal(authority.jobId, job.jobId);
  assert.equal(authority.revision, job.version);

  const output = result.artifactVersionRef;
  assertVersionIdentity(output, job.tenantId, "published output", kind === "J18_MULTITRACK_RENDER");
  requireDigest(result.contentDigest, "published output contentDigest");
  const outputReceipt = result.registrationReceiptRef;
  assert.equal(outputReceipt.owner, "media_processing_attempt_outputs");
  assert.equal(outputReceipt.tenantId, job.tenantId);
  assert.equal(outputReceipt.jobId, job.jobId);
  assert.equal(outputReceipt.attemptNumber, authority.attemptNumber);
  assertVersionIdentity(outputReceipt.artifactVersionRef, job.tenantId, "output registration receipt artifact",
    kind === "J18_MULTITRACK_RENDER");
  assert.equal(outputReceipt.artifactVersionRef.artifactId, output.artifactId,
    "output registration receipt artifact must match the typed result");
  assert.equal(outputReceipt.artifactVersionRef.versionId, output.versionId,
    "output registration receipt version must match the typed result");

  if (kind === "J18_MULTITRACK_RENDER") {
    assert.equal(result.schemaVersion, J18_RESULT_SCHEMA);
    assert.equal(output.tenantId, job.tenantId);
    assert.equal(result.renderProfileRef, J18_PROFILE);
    assert.equal(result.renderProfileVersionRef.profileRef, J18_PROFILE);
    assert.equal(result.renderProfileVersionRef.profileVersion, "1");
    assert.equal(result.projectRevisionRef.tenantId, job.tenantId);
    assert.equal(result.timelineRef.tenantId, job.tenantId);
    assert.equal(result.timelineRef.projectId, result.projectRevisionRef.projectId);
  } else {
    assert.equal(result.schemaVersion, "media.recorder.render-result.v2");
  }

  const companions = result.companionArtifacts;
  requireText(result.expectedOutputSlotRef, "expectedOutputSlotRef");
  assert.ok(Array.isArray(companions), "published caption companion list is required");
  assert.equal(companions.length, 1, "the published result must include one caption sidecar");
  const [caption] = companions;
  assert.equal(caption.kind, "CAPTION_WEBVTT_SIDECAR");
  assert.equal(caption.expectedOutputSlotRef, result.expectedOutputSlotRef);
  assert.equal(caption.tenantId, job.tenantId);
  assertVersionIdentity(caption.artifactVersionRef, job.tenantId, "caption sidecar");
  assert.ok(caption.artifactVersionRef.artifactId !== output.artifactId
    || caption.artifactVersionRef.versionId !== output.versionId,
  "caption sidecar must have a distinct artifact version");
  requireDigest(caption.contentDigest, "caption contentDigest");
  assert.match(caption.captionCueTimingDigest, /^sha256:[a-f0-9]{64}$/u);
  assert.ok(Array.isArray(caption.exactCaptionSourceVersionRefs)
    && caption.exactCaptionSourceVersionRefs.length > 0, "exact caption source versions are required");
  for (const source of caption.exactCaptionSourceVersionRefs) {
    assertVersionIdentity(source, job.tenantId, "exact caption source");
    assert.ok(result.exactSourceVersionRefs.some((exactSource) => exactSource.tenantId === source.tenantId
      && exactSource.artifactId === source.artifactId && exactSource.versionId === source.versionId),
    "caption source must occur in the exact render source manifest");
  }
  const captionReceipt = caption.registrationReceiptRef;
  assert.equal(captionReceipt.owner, "media_processing_attempt_outputs");
  assert.equal(captionReceipt.tenantId, job.tenantId);
  assert.equal(captionReceipt.jobId, job.jobId);
  assert.equal(captionReceipt.attemptNumber, authority.attemptNumber);
  assertVersionIdentity(captionReceipt.artifactVersionRef, job.tenantId, "caption registration receipt artifact");
  assert.equal(captionReceipt.artifactVersionRef.artifactId, caption.artifactVersionRef.artifactId);
  assert.equal(captionReceipt.artifactVersionRef.versionId, caption.artifactVersionRef.versionId);

  return { kind, result, caption };
}

async function main() {
  const [port, tenantId, principalId, acknowledgmentFile, outputFile] = process.argv.slice(2);
  const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
  assert.ok(token, "development bearer token is required");
  const baseUrl = `http://127.0.0.1:${port}`;
  const clientPackage = resolve("libs/audio-video-client/dist");
  const { MediaCanonicalClient } = await import(pathToFileURL(resolve(clientPackage, "canonical-operations.js")));
  const { readFinalRenderJobOutcome } = await import(pathToFileURL(resolve(clientPackage, "recorder-orchestrator.js")));
  const { MediaDevOnlyProjectRenderClient } = await import(pathToFileURL(resolve(clientPackage, "dev-project-render.js")));
  const clientConfig = {
    baseUrl,
    tenantId,
    getAccessToken: () => token,
    defaultHeaders: { "X-Principal-Id": principalId },
    requestTimeoutMs: 10_000,
  };
  const client = new MediaCanonicalClient(clientConfig);

  const acknowledgment = JSON.parse(await readFile(acknowledgmentFile, "utf8"));
  const observation = await readFinalRenderJobOutcome(acknowledgment, client);
  const { kind, result } = selectPublishedRenderResult(observation);
  const projectRenderClient = new MediaDevOnlyProjectRenderClient(clientConfig);
  const bundle = kind === "J18_MULTITRACK_RENDER"
    ? await projectRenderClient.readJ18MultitrackPlaybackBundle(observation)
    : await projectRenderClient.readRecorderPlaybackBundle(observation);
  const video = Buffer.from(bundle.video);
  const captions = Buffer.from(bundle.captions ?? []);
  assert.ok(captions.length > 0, "published render must include its verified caption sidecar bytes");
  assert.equal(createHash("sha256").update(video).digest("hex"), result.contentDigest);
  assert.equal(createHash("sha256").update(captions).digest("hex"), result.companionArtifacts[0].contentDigest);
  const captionText = captions.toString("utf8");
  assert.match(captionText, /^WEBVTT/);
  assert.match(captionText, /Synthetic opening caption/);
  assert.match(captionText, /Synthetic closing caption/);
  await writeFile(outputFile, video);
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  await main();
}
