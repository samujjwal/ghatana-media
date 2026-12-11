import assert from "node:assert/strict";
import test from "node:test";
import { selectPublishedRenderResult } from "./media-dev-recorder-download.mjs";

const tenantId = "tenant-j18-fixture";
const principalId = "principal-j18-fixture";
const jobId = "job-j18-fixture";
const requestId = "request-j18-fixture";
const sourceVersion = { tenantId, artifactId: "caption-source", versionId: "caption-source-v1" };
const digest = (digit) => digit.repeat(64);

function renderResult(kind = "J18_MULTITRACK_RENDER") {
  const j18 = kind === "J18_MULTITRACK_RENDER";
  const artifactVersionRef = j18
    ? { tenantId, artifactId: "render-output", versionId: "render-output-v1" }
    : { artifactId: "render-output", versionId: "render-output-v1" };
  const captionArtifactVersionRef = {
    tenantId, artifactId: "caption-output", versionId: "caption-output-v1",
  };
  const receiptArtifactVersionRef = j18
    ? { ...artifactVersionRef }
    : { artifactId: artifactVersionRef.artifactId, versionId: artifactVersionRef.versionId };
  const attemptNumber = 2;
  const outputSlot = "recorder-output-slot:final-v1";
  return {
    schemaVersion: j18
      ? "media.render-result-contract.j18-multitrack-master.v1"
      : "media.recorder.render-result.v2",
    requestId,
    requestFingerprint: digest("a"),
    logicalJobId: jobId,
    jobRevisionRef: { tenantId, jobId, revision: 7 },
    sourceSnapshotId: "source-snapshot-j18",
    sourceSnapshotDigest: digest("b"),
    exactSourceVersionRefs: [sourceVersion],
    ...(j18 ? {
      projectRevisionRef: { tenantId, projectId: "project-j18", revisionId: "project-revision-v1" },
      timelineRef: { tenantId, projectId: "project-j18", timelineId: "timeline-main", semanticVersionId: "timeline-v1" },
    } : {}),
    resolvedPlanRef: { tenantId, planId: "plan-j18" },
    resolvedPlanVersionRef: { tenantId, planId: "plan-j18", fingerprint: digest("c") },
    renderProfileRef: j18
      ? "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25"
      : "media.render-profile.final.v1",
    renderProfileVersionRef: {
      profileRef: j18 ? "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25" : "media.render-profile.final.v1",
      profileVersion: "1",
      profileVersionRef: "render-profile-version:1",
      configurationDigest: digest("d"),
    },
    expectedOutputSlotRef: outputSlot,
    artifactVersionRef,
    contentDigest: digest("e"),
    registrationReceiptRef: {
      owner: "media_processing_attempt_outputs",
      tenantId,
      jobId,
      attemptNumber,
      artifactVersionRef: receiptArtifactVersionRef,
    },
    decoderProbeEvidenceRef: "decoder-probe-evidence:j18-fixture",
    purposeBinding: { purpose: "media.recording.render", purposeRef: "purpose:media.recording.render" },
    sourceRightsDecisionRefs: [],
    resultAuthorityRef: {
      owner: "media_processing_jobs", tenantId, jobId, revision: 7, attemptNumber, fencingToken: 9,
    },
    companionArtifacts: [{
      kind: "CAPTION_WEBVTT_SIDECAR",
      expectedOutputSlotRef: outputSlot,
      tenantId,
      artifactVersionRef: captionArtifactVersionRef,
      contentDigest: digest("f"),
      exactCaptionSourceVersionRefs: [sourceVersion],
      captionCueTimingDigest: `sha256:${digest("1")}`,
      registrationReceiptRef: {
        owner: "media_processing_attempt_outputs", tenantId, jobId, attemptNumber,
        artifactVersionRef: captionArtifactVersionRef,
      },
    }],
  };
}

function publishedReadback(kind = "J18_MULTITRACK_RENDER") {
  const job = {
    jobId, requestId, tenantId, principalId, artifactId: "", jobType: "RENDER", providerId: null,
    status: "COMPLETED", createdAt: "2026-12-10T00:00:00.000Z", startedAt: "2026-12-10T00:00:01.000Z",
    completedAt: "2026-12-10T00:00:02.000Z", failureCode: null, version: 7,
    requestFingerprint: `sha256:${digest("a")}`,
  };
  return {
    outcome: "OBSERVED", tenantId, principalId, job,
    readObservation: { tenantId, principalId, effectFinality: "PUBLISHED" },
    ...(kind === "J18_MULTITRACK_RENDER"
      ? { j18MultitrackRenderResult: renderResult(kind) }
      : { recorderRenderResult: renderResult(kind) }),
  };
}

test("selects and validates the exact J18 result and caption companion", () => {
  const selected = selectPublishedRenderResult(publishedReadback());
  assert.equal(selected.kind, "J18_MULTITRACK_RENDER");
  assert.equal(selected.result.artifactVersionRef.versionId, "render-output-v1");
  assert.equal(selected.caption.artifactVersionRef.versionId, "caption-output-v1");
});

test("preserves legacy recorder result selection", () => {
  const selected = selectPublishedRenderResult(publishedReadback("RECORDER_RENDER"));
  assert.equal(selected.kind, "RECORDER_RENDER");
  assert.equal(selected.result.schemaVersion, "media.recorder.render-result.v2");
});

test("rejects result identity, output registration, or caption digest mismatches", () => {
  const wrongJob = publishedReadback();
  wrongJob.j18MultitrackRenderResult.logicalJobId = "different-job";
  assert.throws(() => selectPublishedRenderResult(wrongJob), /typed result job identity/u);

  const wrongOutputVersion = publishedReadback();
  wrongOutputVersion.j18MultitrackRenderResult.registrationReceiptRef.artifactVersionRef.versionId = "other-v1";
  assert.throws(() => selectPublishedRenderResult(wrongOutputVersion), /output registration receipt version/u);

  const wrongCaptionDigest = publishedReadback();
  wrongCaptionDigest.j18MultitrackRenderResult.companionArtifacts[0].contentDigest = "not-a-digest";
  assert.throws(() => selectPublishedRenderResult(wrongCaptionDigest), /lower-case SHA-256/u);
});

