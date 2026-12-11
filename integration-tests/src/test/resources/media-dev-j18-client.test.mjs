import assert from "node:assert/strict";
import test from "node:test";
import {
  assertContextIdentity, assertJ18AdmissionAck, assertProjectReadback,
  buildJ18SubmissionInput, runJ18ClientAction,
} from "./media-dev-j18-client.mjs";

const tenantId = "tenant-j18";
const principalId = "principal-j18";
const workspaceId = "workspace-j18";
const clip = {
  clipId: "clip-video", sceneId: "scene-main", trackId: "video-main",
  source: { artifactId: "asset-video", artifactVersionId: "asset-video-v1" },
  sourceIn: { ticks: "0", rateNumerator: "25", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
  sourceOut: { ticks: "50", rateNumerator: "25", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
  storyStart: { ticks: "0", rateNumerator: "25", rateDenominator: "1", clock: "STORY" },
  storyDuration: { ticks: "50", rateNumerator: "25", rateDenominator: "1", clock: "STORY" },
};
const graph = {
  timelineId: "timeline-j18", scenes: [{ sceneId: "scene-main", order: 0 }],
  tracks: [
    { trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 },
    { trackId: "narration-main", sceneId: "scene-main", kind: "AUDIO", order: 1 },
    { trackId: "music-main", sceneId: "scene-main", kind: "AUDIO", order: 2 },
    { trackId: "caption-main", sceneId: "scene-main", kind: "CAPTION", order: 3 },
    { trackId: "overlay-main", sceneId: "scene-main", kind: "OVERLAY", order: 4 },
  ], clips: [clip],
};
const snapshot = { semanticVersionId: "timeline-semantic-v2", graph };
const project = {
  tenantId, projectId: "project-j18", workspaceId, ownerPrincipalId: principalId,
  title: "J18 source project", headRevisionId: "revision-2",
};
const revision = { tenantId, projectId: project.projectId, revisionId: project.headRevisionId,
  parentRevisionId: "revision-1", timelines: [snapshot] };
const readback = { scope: "DEV_ONLY", project, currentRevision: revision };
const context = {
  tenantId, principalId, selectedAuthorizedWorkspaceId: workspaceId,
  scope: "DEV_ONLY", workspaceName: "Fixture", authority: "fixture",
  capabilities: { artifactUpload: true, artifactRead: true },
};
const input = {
  tenantId, principalId, projectId: project.projectId, timelineId: graph.timelineId,
  expectedHeadRevisionId: project.headRevisionId,
};

function j18Request(sourceClips = [clip]) {
  const digest = `sha256:${"a".repeat(64)}`;
  const sourceSnapshot = {
    snapshotId: "snapshot-j18", snapshotDigest: digest, projectBacked: true,
    projectRevisionRef: { objectType: "media.domain.project-revision",
      identity: { tenantId, projectId: project.projectId, revisionId: revision.revisionId } },
    artifactVersionRefs: sourceClips.map((sourceClip) => ({ objectType: "media.domain.artifact-version",
      identity: { tenantId, artifactId: sourceClip.source.artifactId, versionId: sourceClip.source.artifactVersionId } })),
  };
  const target = { objectType: "media.domain.resolved-plan",
    identity: { tenantId, planId: "plan-j18" }, exactVersion: { planId: "plan-j18", fingerprint: digest } };
  const profile = { profileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
    profileVersion: "1", profileVersionRef: "profile-version:1", configurationDigest: digest };
  return {
    operationRef: "media.operation.job.submit.v1", targetOperationRef: "media.operation.action.submit-render",
    requestId: "request-j18", purpose: "media.recording.render", purposeRef: "purpose-render",
    directRequestFields: {
      exactTargetRefs: [target], renderProfileRef: profile.profileRef,
      sourceSnapshot, explicitConfirmation: { confirmed: true, targetRef: target, effectDigest: digest },
    }, typedInputs: [], profile,
    deadline: { maximumDurationMs: 60000 },
    resourceBudget: { maximumInputBytes: 1000, maximumOutputBytes: 2000, maximumAttempts: 1, maximumCostUnits: 0 },
  };
}

test("checks the verified identity and selected workspace", () => {
  assert.equal(assertContextIdentity(context, { tenantId, principalId }), workspaceId);
  assert.throws(() => assertContextIdentity(context, { tenantId, principalId: "other" }), /principalId/u);
  assert.throws(() => assertContextIdentity(context, { tenantId, principalId, expectedWorkspaceId: "other" }), /workspace/u);
  assert.equal(assertProjectReadback(readback, { tenantId, principalId }, workspaceId).revision.revisionId, "revision-2");
  assert.throws(() => assertProjectReadback({ ...readback, project: { ...project, headRevisionId: "stale" } },
    { tenantId, principalId }, workspaceId), /current revision/u);
});

test("builds a J18 submit only for the exact current project and included timeline sources", () => {
  const request = j18Request();
  const built = buildJ18SubmissionInput(request, { ...input, revision });
  assert.equal(built.requestId, request.requestId);
  assert.equal(built.sourceSnapshot.projectRevisionRef.identity.revisionId, revision.revisionId);
  assert.throws(() => buildJ18SubmissionInput({ ...request, purposeRef: "wrong" }, { ...input, revision }), /purposeRef/u);
  assert.throws(() => buildJ18SubmissionInput(request, { ...input, expectedHeadRevisionId: "stale", revision }), /exact current/u);
});

test("keeps typedInputs empty and rejects extra or reordered source snapshot refs", () => {
  const second = { ...clip, clipId: "clip-narration", trackId: "narration-main",
    source: { artifactId: "asset-audio", artifactVersionId: "asset-audio-v1" } };
  const twoClipRevision = { ...revision, timelines: [{ ...snapshot, graph: { ...graph, clips: [clip, second] } }] };
  const request = j18Request([clip, second]);
  assert.doesNotThrow(() => buildJ18SubmissionInput(request, { ...input, revision: twoClipRevision }));
  const populatedTypedInputs = { ...request, typedInputs: structuredClone(request.directRequestFields.sourceSnapshot.artifactVersionRefs) };
  assert.throws(() => buildJ18SubmissionInput(populatedTypedInputs, { ...input, revision: twoClipRevision }), /typedInputs/u);
  const extra = j18Request([clip, second, { ...second, source: { artifactId: "extra", artifactVersionId: "extra-v1" } }]);
  assert.throws(() => buildJ18SubmissionInput(extra, { ...input, revision: twoClipRevision }), /source snapshot refs/u);
  const reversed = j18Request([second, clip]);
  assert.throws(() => buildJ18SubmissionInput(reversed, { ...input, revision: twoClipRevision }), /source snapshot refs/u);
  const snapshotMismatch = j18Request([clip, second]);
  snapshotMismatch.directRequestFields.sourceSnapshot.artifactVersionRefs.reverse();
  assert.throws(() => buildJ18SubmissionInput(snapshotMismatch, { ...input, revision: twoClipRevision }), /source snapshot refs/u);
});

test("accepts validated new and replay acknowledgements and rejects mismatched replay identity", () => {
  const request = j18Request();
  const base = { outcome: "REQUEST_ACKNOWLEDGED", requestId: request.requestId,
    logicalJobId: "job-j18", requestFingerprint: `sha256:${"b".repeat(64)}`,
    sourceSnapshotDigest: request.directRequestFields.sourceSnapshot.snapshotDigest,
    renderProfileRef: request.profile.profileRef, renderProfileVersionRef: request.profile,
    durableAdmissionReceipt: { replayDisposition: "NEW_LOGICAL_REQUEST" } };
  assert.equal(assertJ18AdmissionAck(base, request).replayDisposition, "NEW_LOGICAL_REQUEST");
  assert.equal(assertJ18AdmissionAck({ ...base, durableAdmissionReceipt: { replayDisposition: "SAME_REQUEST_REPLAY" } },
    request).replayDisposition, "SAME_REQUEST_REPLAY");
  assert.throws(() => assertJ18AdmissionAck({ ...base, requestId: "other" }, request), /request identity/u);
  assert.deepEqual(assertJ18AdmissionAck({ outcome: "OUTCOME_UNKNOWN", requestId: request.requestId, reason: "uncertain" }, request),
    { outcome: "OUTCOME_UNKNOWN", requestId: request.requestId, reason: "uncertain" });
});

test("attach requires and advances the exact current project head", async () => {
  const calls = [];
  const timelineClient = {
    getContext: async () => context,
    getProject: async () => readback,
    editTimeline: async (projectId, timelineId, edit) => {
      calls.push({ projectId, timelineId, edit });
      return { revision: { ...revision, revisionId: "revision-3", parentRevisionId: "revision-2",
        timelines: [{ ...snapshot, semanticVersionId: "timeline-semantic-v3", graph: { ...graph, clips: [clip] } }] } };
    },
  };
  const result = await runJ18ClientAction({ ...input, action: "attach", requestId: "attach-j18", clips: [clip] }, { timelineClient });
  assert.equal(result.revisionId, "revision-3");
  assert.equal(calls[0].edit.expectedHeadRevisionId, "revision-2");
  await assert.rejects(runJ18ClientAction({ ...input, action: "attach", expectedHeadRevisionId: "old",
    requestId: "attach-j18", clips: [clip] }, { timelineClient }), /caller expected head/u);
});

test("submit passes the reconstructed request and returns replay or unknown once without retry", async () => {
  const request = j18Request();
  const timelineClient = {
    getContext: async () => context,
    getProject: async () => readback,
  };
  const ack = {
    outcome: "REQUEST_ACKNOWLEDGED", requestId: request.requestId, logicalJobId: "job-j18",
    requestFingerprint: `sha256:${"b".repeat(64)}`,
    sourceSnapshotDigest: request.directRequestFields.sourceSnapshot.snapshotDigest,
    renderProfileRef: request.profile.profileRef, renderProfileVersionRef: request.profile,
    durableAdmissionReceipt: { replayDisposition: "SAME_REQUEST_REPLAY" },
  };
  let calls = 0;
  const canonicalClient = { submitFinalRenderJob: async (submitted) => {
    calls += 1;
    assert.deepEqual(submitted, buildJ18SubmissionInput(request, { ...input, revision }));
    return ack;
  } };
  const action = { ...input, action: "submit", expectedClipCount: 1, request };
  const replay = await runJ18ClientAction(action, { timelineClient, canonicalClient });
  assert.equal(replay.replayDisposition, "SAME_REQUEST_REPLAY");
  assert.equal(calls, 1);

  canonicalClient.submitFinalRenderJob = async () => {
    calls += 1;
    return { outcome: "OUTCOME_UNKNOWN", requestId: request.requestId, reason: "response lost" };
  };
  const unknown = await runJ18ClientAction(action, { timelineClient, canonicalClient });
  assert.equal(unknown.outcome, "OUTCOME_UNKNOWN");
  assert.equal(calls, 2, "each explicit submit action makes one attempt and never retries UNKNOWN");
});
