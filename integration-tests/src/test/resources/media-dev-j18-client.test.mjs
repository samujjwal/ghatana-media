import assert from "node:assert/strict";
import test from "node:test";
import {
  assertContextIdentity, assertJ18AdmissionAck, assertProjectReadback, J18_GENERATED_PROFILE,
  runJ18ClientAction,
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

test("generated creative preparation and acknowledgement bind the selected profile", async () => {
  const request = j18Request();
  request.profile.profileRef = J18_GENERATED_PROFILE;
  request.directRequestFields.renderProfileRef = J18_GENERATED_PROFILE;
  const ack = { outcome: "REQUEST_ACKNOWLEDGED", requestId: request.requestId,
    logicalJobId: "job-generated", requestFingerprint: "fingerprint",
    sourceSnapshotDigest: request.directRequestFields.sourceSnapshot.snapshotDigest,
    renderProfileRef: J18_GENERATED_PROFILE, renderProfileVersionRef: request.profile,
    durableAdmissionReceipt: { replayDisposition: "NEW_LOGICAL_REQUEST" } };
  assert.equal(assertJ18AdmissionAck(ack, request).renderProfileRef, J18_GENERATED_PROFILE);
  assert.throws(() => assertJ18AdmissionAck({ ...ack, renderProfileRef: "wrong" }, request));
  const preparation = { profile: request.profile,
    summary: { timelineRef: { timelineId: graph.timelineId, semanticVersionId: snapshot.semanticVersionId } } };
  let limits;
  const ports = { timelineClient: { getContext: async () => context, getProject: async () => readback },
    canonicalClient: { prepareJ18FinalRenderJob: async (...args) => { limits = args[5]; return preparation; } } };
  const action = { ...input, action: "prepare", requestId: request.requestId, purposeRef: request.purposeRef,
    expectedProfile: J18_GENERATED_PROFILE, resourceBudget: { creativeProfile: "generated" } };
  assert.equal((await runJ18ClientAction(action, ports)).preparation, preparation);
  assert.deepEqual(limits, { creativeProfile: "generated" });
  await assert.rejects(runJ18ClientAction({ ...action, expectedProfile: "wrong" }, ports));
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

test("submit uses the saved preparation and returns replay or unknown once without retry", async () => {
  const request = j18Request();
  const preparation = {
    projectRevisionRef: { projectId: project.projectId, revisionId: revision.revisionId },
    profile: request.profile,
    requestId: request.requestId, purposeRef: request.purposeRef,
    effectDigest: request.directRequestFields.explicitConfirmation.effectDigest,
  };
  const ack = {
    outcome: "REQUEST_ACKNOWLEDGED", requestId: request.requestId, logicalJobId: "job-j18",
    requestFingerprint: `sha256:${"b".repeat(64)}`,
    sourceSnapshotDigest: request.directRequestFields.sourceSnapshot.snapshotDigest,
    renderProfileRef: request.profile.profileRef, renderProfileVersionRef: request.profile,
    durableAdmissionReceipt: { replayDisposition: "SAME_REQUEST_REPLAY" },
  };
  let calls = 0;
  const canonicalClient = {
    createPreparedFinalRenderJobSubmission: (actualPreparation, confirmation) => {
      assert.equal(actualPreparation, preparation);
      assert.deepEqual(confirmation, { confirmed: true, effectDigest: preparation.effectDigest });
      return request;
    },
    submitPreparedFinalRenderJob: async (actualPreparation, confirmation) => {
      calls += 1;
      assert.equal(actualPreparation, preparation);
      assert.deepEqual(confirmation, { confirmed: true, effectDigest: preparation.effectDigest });
      return ack;
    },
  };
  const action = { ...input, action: "submit", requestId: request.requestId, purposeRef: request.purposeRef,
    confirmedEffectDigest: preparation.effectDigest, preparation };
  const replay = await runJ18ClientAction(action, { canonicalClient });
  assert.equal(replay.replayDisposition, "SAME_REQUEST_REPLAY");
  assert.equal(calls, 1);

  canonicalClient.submitPreparedFinalRenderJob = async () => {
    calls += 1;
    return { outcome: "OUTCOME_UNKNOWN", requestId: request.requestId, reason: "response lost" };
  };
  const unknown = await runJ18ClientAction(action, { canonicalClient });
  assert.equal(unknown.outcome, "OUTCOME_UNKNOWN");
  assert.equal(calls, 2, "each explicit submit action makes one attempt and never retries UNKNOWN");
});
