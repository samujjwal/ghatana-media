import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

const J18_PROFILE = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
export const J18_GENERATED_PROFILE = "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25";
const MAX_RESULT_BYTES = 16 * 1024;
const STRUCTURE = Object.freeze([
  { type: "addScene", sceneId: "scene-main", order: 0 },
  { type: "addTrack", trackId: "video-main", sceneId: "scene-main", trackKind: "VIDEO", order: 0 },
  { type: "addTrack", trackId: "narration-main", sceneId: "scene-main", trackKind: "AUDIO", order: 1 },
  { type: "addTrack", trackId: "music-main", sceneId: "scene-main", trackKind: "AUDIO", order: 2 },
  { type: "addTrack", trackId: "caption-main", sceneId: "scene-main", trackKind: "CAPTION", order: 3 },
  { type: "addTrack", trackId: "overlay-main", sceneId: "scene-main", trackKind: "OVERLAY", order: 4 },
]);

function requireText(value, label) {
  assert.equal(typeof value, "string", `${label} must be a string`);
  assert.ok(value.length > 0 && value.length <= 256 && value === value.trim(), `${label} must be bounded text`);
  return value;
}

export function assertContextIdentity(context, input) {
  assert.equal(context?.scope, "DEV_ONLY", "host context must be DEV_ONLY");
  assert.equal(context.tenantId, requireText(input.tenantId, "tenantId"),
    "verified context tenantId must match the requested tenant");
  assert.equal(context.principalId, requireText(input.principalId, "principalId"),
    "verified context principalId must match the requested principal");
  if (input.expectedWorkspaceId !== undefined) {
    assert.equal(context.selectedAuthorizedWorkspaceId, input.expectedWorkspaceId,
      "selected authorized workspace must match the expected workspace");
  }
  return context.selectedAuthorizedWorkspaceId;
}

export function assertProjectReadback(readback, input, workspaceId) {
  const project = readback?.project;
  const revision = readback?.currentRevision;
  assert.equal(readback?.scope, "DEV_ONLY");
  assert.equal(project?.tenantId, input.tenantId);
  assert.equal(project?.ownerPrincipalId, input.principalId);
  assert.equal(project?.workspaceId, workspaceId);
  assert.equal(revision?.tenantId, input.tenantId);
  assert.equal(revision?.projectId, project?.projectId);
  assert.equal(revision?.revisionId, project?.headRevisionId, "current revision must equal project head");
  return { project, revision };
}

function timelineSnapshot(revision, timelineId) {
  const matches = revision?.timelines?.filter((item) => item?.graph?.timelineId === timelineId) ?? [];
  assert.equal(matches.length, 1, "exactly one requested timeline must exist");
  return matches[0];
}

export function assertTimelineStructure(revision, timelineId, clipsExpected = undefined) {
  const snapshot = timelineSnapshot(revision, timelineId);
  const graph = snapshot.graph;
  assert.deepEqual(graph.scenes.map((scene) => scene.sceneId), ["scene-main"]);
  assert.deepEqual(graph.tracks.map(({ trackId, sceneId, kind, order }) => ({ trackId, sceneId, kind, order })), [
    { trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 },
    { trackId: "narration-main", sceneId: "scene-main", kind: "AUDIO", order: 1 },
    { trackId: "music-main", sceneId: "scene-main", kind: "AUDIO", order: 2 },
    { trackId: "caption-main", sceneId: "scene-main", kind: "CAPTION", order: 3 },
    { trackId: "overlay-main", sceneId: "scene-main", kind: "OVERLAY", order: 4 },
  ]);
  if (clipsExpected !== undefined) assert.deepEqual(graph.clips, clipsExpected);
  return snapshot;
}

export function assertJ18AdmissionAck(ack, request) {
  assert.ok(ack && typeof ack === "object");
  assert.equal(ack.requestId, request.requestId, "ack request identity must match the submitted intent");
  if (ack.outcome === "REQUEST_ACKNOWLEDGED") {
    assert.equal(ack.sourceSnapshotDigest, request.directRequestFields.sourceSnapshot.snapshotDigest);
    const profile = request.directRequestFields.renderProfileRef;
    assert.ok([J18_PROFILE, J18_GENERATED_PROFILE].includes(profile), "unsupported J18 profile");
    assert.equal(ack.renderProfileRef, profile);
    requireText(ack.logicalJobId, "logicalJobId");
    requireText(ack.requestFingerprint, "requestFingerprint");
    const replayDisposition = ack.durableAdmissionReceipt?.replayDisposition;
    assert.ok(replayDisposition === "NEW_LOGICAL_REQUEST" || replayDisposition === "SAME_REQUEST_REPLAY",
      "durable ACK must carry a recognized replay disposition");
    return {
      outcome: ack.outcome,
      requestId: ack.requestId,
      logicalJobId: ack.logicalJobId,
      requestFingerprint: ack.requestFingerprint,
      sourceSnapshotDigest: ack.sourceSnapshotDigest,
      renderProfileRef: ack.renderProfileRef,
      renderProfileVersionRef: ack.renderProfileVersionRef,
      replayDisposition,
    };
  }
  assert.ok(ack.outcome === "NOT_ADMITTED" || ack.outcome === "OUTCOME_UNKNOWN",
    "submission must return a canonical admission outcome");
  return { outcome: ack.outcome, requestId: ack.requestId, reason: String(ack.reason ?? "").slice(0, 512) };
}

function projectIdOf(readback, input) {
  return requireText(input.projectId ?? readback.project.projectId, "projectId");
}

/** Action runner accepts SDK ports so the pure authority checks are locally fakeable. */
export async function runJ18ClientAction(input, ports) {
  assert.ok(["create", "attach", "prepare", "build", "submit"].includes(input?.action),
    "action must be create, attach, prepare, build, or submit");
  if (input.action === "build") {
    const preparation = input.preparation;
    const effectDigest = requireText(input.confirmedEffectDigest, "confirmedEffectDigest");
    if (input.projectId !== undefined) {
      assert.equal(preparation?.projectRevisionRef?.projectId, requireText(input.projectId, "projectId"));
    }
    if (input.expectedHeadRevisionId !== undefined) {
      assert.equal(preparation?.projectRevisionRef?.revisionId,
        requireText(input.expectedHeadRevisionId, "expectedHeadRevisionId"));
    }
    if (input.requestId !== undefined) {
      assert.equal(preparation?.requestId, requireText(input.requestId, "requestId"));
    }
    if (input.purposeRef !== undefined) {
      assert.equal(preparation?.purposeRef, requireText(input.purposeRef, "purposeRef"));
    }
    assert.equal(effectDigest, preparation?.effectDigest,
      "confirmation must bind the exact prepared effect digest");
    const submission = ports.canonicalClient.createPreparedFinalRenderJobSubmission(preparation, {
      confirmed: true, effectDigest,
    });
    return { outcome: "BUILT", submission };
  }
  if (input.action === "submit") {
    const preparation = input.preparation;
    assert.equal(preparation?.profile?.profileRef, input.expectedProfile ?? J18_PROFILE);
    assert.equal(preparation?.projectRevisionRef?.projectId, requireText(input.projectId, "projectId"));
    assert.equal(preparation?.projectRevisionRef?.revisionId,
      requireText(input.expectedHeadRevisionId, "expectedHeadRevisionId"));
    assert.equal(preparation?.requestId, requireText(input.requestId, "requestId"));
    assert.equal(preparation?.purposeRef, requireText(input.purposeRef, "purposeRef"));
    const effectDigest = requireText(input.confirmedEffectDigest, "confirmedEffectDigest");
    assert.equal(effectDigest, preparation?.effectDigest,
      "user confirmation must match the exact prepared effect digest");
    const confirmation = { confirmed: true, effectDigest };
    const submission = ports.canonicalClient.createPreparedFinalRenderJobSubmission(preparation, confirmation);
    const result = await ports.canonicalClient.submitPreparedFinalRenderJob(preparation, confirmation);
    return assertJ18AdmissionAck(result, submission);
  }
  const context = await ports.timelineClient.getContext();
  const workspaceId = assertContextIdentity(context, input);

  if (input.action === "create") {
    const created = await ports.timelineClient.createProject({
      selectedAuthorizedWorkspaceId: workspaceId,
      title: requireText(input.projectTitle, "projectTitle"),
      requestId: requireText(input.projectRequestId, "projectRequestId"),
    });
    const projectId = created.project.projectId;
    let read = await ports.timelineClient.getProject(projectId);
    let checked = assertProjectReadback(read, input, workspaceId);
    assert.equal(checked.revision.timelines.length, 0, "new project must begin with no timelines");
    const timelineId = requireText(input.timelineId, "timelineId");
    const empty = await ports.timelineClient.createTimeline(projectId, {
      expectedHeadRevisionId: checked.project.headRevisionId,
      timelineId,
      requestId: requireText(input.timelineRequestId, "timelineRequestId"),
    });
    const emptyRevision = empty.revision;
    assert.equal(timelineSnapshot(emptyRevision, timelineId).graph.clips.length, 0);
    const structured = await ports.timelineClient.editTimeline(projectId, timelineId, {
      expectedHeadRevisionId: emptyRevision.revisionId,
      edits: STRUCTURE,
      requestId: requireText(input.structureRequestId, "structureRequestId"),
    });
    const snapshot = assertTimelineStructure(structured.revision, timelineId, []);
    read = await ports.timelineClient.getProject(projectId);
    checked = assertProjectReadback(read, input, workspaceId);
    assert.equal(checked.revision.revisionId, structured.revision.revisionId);
    return {
      outcome: "CREATED", projectId, workspaceId, revisionId: checked.revision.revisionId,
      timelineId, semanticVersionId: snapshot.semanticVersionId,
    };
  }

  const read = await ports.timelineClient.getProject(requireText(input.projectId, "projectId"));
  const checked = assertProjectReadback(read, input, workspaceId);
  assert.equal(checked.project.headRevisionId, requireText(input.expectedHeadRevisionId, "expectedHeadRevisionId"),
    "caller expected head must still be current");
  const projectId = projectIdOf(read, input);
  const timelineId = requireText(input.timelineId, "timelineId");
  const before = assertTimelineStructure(checked.revision, timelineId);

  if (input.action === "attach") {
    assert.ok(Array.isArray(input.clips) && input.clips.length > 0, "exact source clips are required");
    const requestId = requireText(input.requestId, "requestId");
    const edits = input.clips.map((clip) => ({ type: "putClip", clip }));
    const result = await ports.timelineClient.editTimeline(projectId, timelineId, {
      expectedHeadRevisionId: checked.project.headRevisionId, edits, requestId,
    });
    const snapshot = assertTimelineStructure(result.revision, timelineId, input.clips);
    return {
      outcome: "ATTACHED", projectId, timelineId, revisionId: result.revision.revisionId,
      semanticVersionId: snapshot.semanticVersionId,
      sourceVersionRefs: input.clips.map((clip) => ({ ...clip.source })),
    };
  }

  if (input.action === "prepare") {
    const preparation = await ports.canonicalClient.prepareJ18FinalRenderJob(
      projectId,
      checked.project.headRevisionId,
      requireText(input.requestId, "requestId"),
      requireText(input.purposeRef, "purposeRef"),
      undefined,
      { ...input.resourceBudget, ...(input.expectedProfile === J18_GENERATED_PROFILE ? { creativeProfile: "generated" } : {}) },
    );
    assert.equal(preparation.profile.profileRef, input.expectedProfile ?? J18_PROFILE);
    assert.equal(preparation.summary.timelineRef.timelineId, timelineId);
    assert.equal(preparation.summary.timelineRef.semanticVersionId,
      timelineSnapshot(checked.revision, timelineId).semanticVersionId);
    return { outcome: "PREPARED", preparation };
  }

  assert.equal(before.graph.clips.length, input.expectedClipCount ?? before.graph.clips.length);
  throw new Error("unsupported J18 client action");
}

export async function main() {
  const [inputPath, outputPath] = process.argv.slice(2);
  assert.ok(inputPath && outputPath, "usage: node media-dev-j18-client.mjs <input.json> <output.json>");
  const input = JSON.parse(await readFile(inputPath, "utf8"));
  const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
  assert.ok(token, "development bearer token is required");
  const clientPackage = resolve("libs/audio-video-client/dist");
  const [{ MediaDevProjectTimelineClient }, { MediaCanonicalClient }] = await Promise.all([
    import(pathToFileURL(resolve(clientPackage, "dev-project-timeline.js"))),
    import(pathToFileURL(resolve(clientPackage, "canonical-operations.js"))),
  ]);
  const clientConfig = {
    baseUrl: requireText(input.baseUrl, "baseUrl"), bearerToken: token,
    tenantId: input.tenantId, getAccessToken: () => token,
    defaultHeaders: { "X-Principal-Id": input.principalId }, requestTimeoutMs: 10_000,
  };
  const timelineClient = new MediaDevProjectTimelineClient(clientConfig);
  const canonicalClient = new MediaCanonicalClient(clientConfig);
  const result = await runJ18ClientAction(input, { timelineClient, canonicalClient });
  const output = JSON.stringify(result);
  assert.ok(Buffer.byteLength(output, "utf8") <= MAX_RESULT_BYTES, "result exceeds the bounded output limit");
  await writeFile(outputPath, output, { encoding: "utf8", mode: 0o600 });
}

export function runJ18ClientCli() {
  main().catch((error) => {
    process.stderr.write(`${error?.name ?? "Error"}: ${String(error?.message ?? error).slice(0, 1024)}\n`);
    process.exitCode = 1;
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  runJ18ClientCli();
}
