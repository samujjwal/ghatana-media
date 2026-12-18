/**
 * DEV_ONLY render and review host boundary for the project workspace.
 *
 * The port is deliberately transport-neutral: a host adapter resolves with the
 * exact HTTP status and JSON body for 2xx responses and rejects with
 * {@link DevOutputsHostError} for everything else (status 0 means the request
 * outcome is unknown). Nothing here claims approval, export or delivery.
 */

import type { DevArtifactContentReader } from "./devArtifactContent";
import type { DevRightsPort } from "./devRights";

export type DevRenderFormat = "gif" | "mp4";

export interface DevStoryboardShotClipBinding {
  readonly sceneId: string;
  readonly shotId: string;
  readonly clipId: string;
  readonly layerOrder: number;
}

export interface DevStoryboardRenderBinding {
  readonly scenePlanId: string;
  readonly semanticVersion: string;
  readonly gapPolicy: "BLACK";
  readonly shotBindings: readonly DevStoryboardShotClipBinding[];
}

export interface DevRenderRequest {
  readonly requestId: string;
  readonly revisionId: string;
  readonly timelineId: string;
  readonly width: number;
  readonly height: number;
  readonly framesPerSecond: number;
  readonly format: DevRenderFormat;
  readonly storyboardRenderBinding?: DevStoryboardRenderBinding;
}

/** Exact acknowledged ScenePlan target used to prepare an explicit shot-to-clip render binding. */
export interface DevStoryboardRenderPlan {
  readonly scenePlanId: string;
  readonly semanticVersion: string;
  readonly projectRevisionId: string;
  readonly timelineId: string;
  readonly timelineSemanticVersionId: string;
  readonly hasTransitions: boolean;
  readonly scenes: readonly {
    readonly sceneId: string;
    readonly shots: readonly {
      readonly shotId: string;
      readonly exactSources: readonly { readonly artifactId: string; readonly artifactVersionId: string }[];
    }[];
  }[];
}

export type DevReviewSubject =
  | { readonly kind: "PROJECT_REVISION"; readonly projectId: string; readonly revisionId: string }
  | { readonly kind: "ARTIFACT_VERSION"; readonly artifactId: string; readonly artifactVersionId: string };

export type DevCommentDisposition = "OPEN" | "RESOLVED" | "NEEDS_OWNER_RESPONSE";
export type DevReviewDecision = "ACCEPT" | "REJECT" | "REQUEST_CHANGES" | "DEFER";

export interface DevReviewCommentRequest {
  readonly requestId: string;
  readonly expectedCaseRevision: number;
  readonly text: string;
  readonly disposition: DevCommentDisposition;
}

export type DevReviewScope = "QUALITY" | "RIGHTS" | "PROVENANCE" | "APPROVAL";
export const DEV_REVIEW_SCOPES: readonly DevReviewScope[] = ["QUALITY", "RIGHTS", "PROVENANCE", "APPROVAL"];

export interface DevReviewAssignRequest {
  readonly requestId: string;
  readonly expectedCaseRevision: number;
  readonly reviewerPrincipalId: string;
  readonly scopes: readonly DevReviewScope[];
  /** ISO-8601 UTC instant, in the future and at most 30 days ahead. */
  readonly expiresAt: string;
}

export interface DevReviewRevokeRequest {
  readonly requestId: string;
  readonly expectedCaseRevision: number;
}

export interface DevReviewDecisionRequest {
  readonly requestId: string;
  readonly expectedCaseRevision: number;
  readonly decision: DevReviewDecision;
  readonly scope: DevReviewScope;
  readonly reason: string;
  readonly confirmed: true;
}

export interface DevHostResponse {
  readonly status: number;
  readonly body: unknown;
}

export interface DevProjectOutputsPort extends Partial<DevRightsPort> {
  /**
   * The verified principal id of the page's DEV_ONLY identity (from /dev/v1/context), when known. Review
   * decision eligibility is derived from it plus the case's assignments; unknown means decisions stay disabled.
   */
  readonly principalId?: string;
  requestRender(projectId: string, request: DevRenderRequest): Promise<DevHostResponse>;
  getRender(projectId: string, renderId: string): Promise<DevHostResponse>;
  openReview(subject: DevReviewSubject): Promise<DevHostResponse>;
  getReview(reviewCaseId: string): Promise<DevHostResponse>;
  addReviewComment(reviewCaseId: string, request: DevReviewCommentRequest): Promise<DevHostResponse>;
  recordReviewDecision(reviewCaseId: string, request: DevReviewDecisionRequest): Promise<DevHostResponse>;
  /** POST /dev/v1/reviews/{caseId}/assignments (owner only). */
  assignReviewer(reviewCaseId: string, request: DevReviewAssignRequest): Promise<DevHostResponse>;
  /** POST /dev/v1/reviews/{caseId}/assignments/{assignmentId}/revoke (owner only). */
  revokeReviewAssignment(reviewCaseId: string, assignmentId: string, request: DevReviewRevokeRequest): Promise<DevHostResponse>;
  /** POST /dev/v1/exports. Resolves 200/201/202 with the exact status; everything else rejects. */
  requestExport(request: DevExportRequest): Promise<DevHostResponse>;
  /** GET /dev/v1/exports/{requestId}. */
  getExport(requestId: string): Promise<DevHostResponse>;
  /**
   * Optional exact-version content read (GET /dev/v1/artifacts/{id}/content) used for the verified preview and
   * download. A host without that route omits it and the panel says so.
   */
  readArtifactContent?: DevArtifactContentReader["readArtifactContent"];
}

/** Minimal host surface required by the exact-version review section. */
export type DevReviewPort = Pick<DevProjectOutputsPort,
  | "principalId"
  | "openReview"
  | "getReview"
  | "addReviewComment"
  | "recordReviewDecision"
  | "assignReviewer"
  | "revokeReviewAssignment"
>;

export interface DevExportRequest {
  readonly requestId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly destinationId: string;
}

/** Typed host failure. `status` 0 means no authoritative HTTP status is available (outcome unknown). */
export class DevOutputsHostError extends Error {
  constructor(
    readonly code: string,
    readonly status: number,
    message: string,
    readonly details?: Readonly<Record<string, unknown>>,
  ) {
    super(message);
    this.name = "DevOutputsHostError";
  }
}

type Json = Record<string, unknown>;
const isRecord = (value: unknown): value is Json => !!value && typeof value === "object" && !Array.isArray(value);
const str = (value: unknown): string | null => typeof value === "string" && value.length > 0 ? value : null;
const ARTIFACT_VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:\x2d]{0,127}$/u;
const SEMANTIC_VERSION = /^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const isOpaqueArtifactVersionId = (value: string): boolean => ARTIFACT_VERSION_ID.test(value)
  && !/^sha256:[0-9a-f]{64}$/u.test(value) && !/^[0-9a-f]{64}$/u.test(value);

export interface RenderSource {
  readonly clipId: string;
  readonly trackId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly startFrame: number | null;
  readonly endFrameExclusive: number | null;
  readonly trackKind: string | null;
}
export interface RenderEncoding {
  readonly videoCodec: string;
  readonly audioCodec: string;
  readonly videoPtsExact: boolean;
  readonly videoFrameCount: number | null;
  readonly expectedDurationSeconds: number | null;
  readonly manifestSha256: string | null;
}
export interface RenderView {
  readonly renderId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly contentType: string;
  readonly sizeBytes: number | null;
  readonly sha256: string;
  readonly replayed: boolean;
  readonly projectId: string;
  readonly revisionId: string;
  readonly timelineId: string;
  readonly timelineSemanticVersionId: string | null;
  readonly engine: string;
  readonly format: DevRenderFormat;
  readonly frameCount: number | null;
  readonly sources: readonly RenderSource[];
  readonly encoding: RenderEncoding | null;
  readonly storyboardPlanId?: string;
  readonly storyboardPlanSemanticVersion?: string;
  readonly storyboardGapPolicy?: "BLACK";
  readonly storyboardShots?: readonly { readonly sceneId: string; readonly shotId: string; readonly clipId: string; readonly layerOrder: number }[];
}

const num = (value: unknown): number | null => typeof value === "number" && Number.isFinite(value) ? value : null;

/**
 * Accept a render body only when it is internally consistent and matches what was asked.
 * Anything else is an invalid host response, never a success.
 */
export function parseRenderView(raw: unknown, expected: { projectId: string; revisionId?: string; timelineId?: string; format?: DevRenderFormat; storyboardRenderBinding?: DevStoryboardRenderBinding;
  geometry?: { readonly width: number; readonly height: number; readonly framesPerSecond: number } }): RenderView {
  if (!isRecord(raw) || raw.scope !== "DEV_ONLY") throw new Error("Render response is not a DEV_ONLY body.");
  const artifact = raw.artifact;
  const lineage = raw.lineage;
  if (!isRecord(artifact) || !isRecord(lineage)) throw new Error("Render response lacks artifact or lineage.");
  const renderId = str(raw.renderId);
  const artifactId = str(artifact.artifactId);
  const artifactVersionId = str(artifact.artifactVersionId);
  const sha256 = str(artifact.sha256);
  const contentType = str(artifact.contentType);
  const format = lineage.format === "mp4" ? "mp4" : lineage.format === "gif" ? "gif" : null;
  if (!renderId || !artifactId || !artifactVersionId || !sha256 || !contentType || !format
    || renderId !== artifactId || !isOpaqueArtifactVersionId(artifactVersionId) || !SHA256.test(sha256)
    || (format === "gif" ? contentType !== "image/gif" : contentType !== "video/mp4")
    || typeof raw.replayed !== "boolean") {
    throw new Error("Render artifact identity is inconsistent.");
  }
  const revisionId = str(lineage.revisionId);
  const timelineId = str(lineage.timelineId);
  const engine = str(lineage.engine);
  if (lineage.projectId !== expected.projectId || !revisionId || !timelineId || !engine
    || (expected.revisionId !== undefined && revisionId !== expected.revisionId)
    || (expected.timelineId !== undefined && timelineId !== expected.timelineId)
    || (expected.format !== undefined && format !== expected.format)) {
    throw new Error("Render lineage does not match the requested exact project revision.");
  }
  if (expected.geometry && (lineage.width !== expected.geometry.width || lineage.height !== expected.geometry.height
    || lineage.framesPerSecond !== expected.geometry.framesPerSecond)) {
    throw new Error("Render lineage does not match the requested output geometry and frame rate.");
  }
  if (!Array.isArray(lineage.sources) || lineage.sources.length === 0) throw new Error("Render lineage has no exact sources.");
  const sources = lineage.sources.map((entry): RenderSource => {
    if (!isRecord(entry)) throw new Error("Render source is malformed.");
    const clipId = str(entry.clipId); const trackId = str(entry.trackId);
    const sourceArtifact = str(entry.artifactId); const sourceVersion = str(entry.artifactVersionId);
    if (!clipId || !trackId || !sourceArtifact || !sourceVersion || !isOpaqueArtifactVersionId(sourceVersion)) {
      throw new Error("Render source lacks a bounded opaque exact version.");
    }
    return { clipId, trackId, artifactId: sourceArtifact, artifactVersionId: sourceVersion,
      startFrame: num(entry.startFrame), endFrameExclusive: num(entry.endFrameExclusive), trackKind: str(entry.trackKind) };
  });
  const storyboardKeys = ["storyboardPlanId", "storyboardPlanSemanticVersion", "storyboardGapPolicy", "storyboardShots"];
  const hasStoryboardLineage = storyboardKeys.some((key) => Object.hasOwn(lineage, key));
  let storyboardPlanId: string | undefined;
  let storyboardPlanSemanticVersion: string | undefined;
  let storyboardGapPolicy: "BLACK" | undefined;
  let storyboardShots: readonly { readonly sceneId: string; readonly shotId: string; readonly clipId: string; readonly layerOrder: number }[] | undefined;
  if (hasStoryboardLineage || expected.storyboardRenderBinding) {
    storyboardPlanId = str(lineage.storyboardPlanId) ?? undefined;
    storyboardPlanSemanticVersion = str(lineage.storyboardPlanSemanticVersion) ?? undefined;
    storyboardGapPolicy = lineage.storyboardGapPolicy === "BLACK" ? "BLACK" : undefined;
    if (!storyboardPlanId || !ARTIFACT_VERSION_ID.test(storyboardPlanId)
      || !storyboardPlanSemanticVersion || !SEMANTIC_VERSION.test(storyboardPlanSemanticVersion) || !storyboardGapPolicy
      || !Array.isArray(lineage.storyboardShots) || lineage.storyboardShots.length < 1 || lineage.storyboardShots.length > 4096) {
      throw new Error("Storyboard render lineage is incomplete.");
    }
    const seen = new Set<string>();
    const seenClips = new Set<string>();
    const seenLayers = new Set<number>();
    storyboardShots = lineage.storyboardShots.map((entry) => {
      if (!isRecord(entry)) throw new Error("Storyboard render shot lineage is malformed.");
      const sceneId = str(entry.sceneId); const shotId = str(entry.shotId); const clipId = str(entry.clipId);
      const layerOrder = num(entry.layerOrder);
      if (!sceneId || !ARTIFACT_VERSION_ID.test(sceneId) || !shotId || !ARTIFACT_VERSION_ID.test(shotId)
        || !clipId || !ARTIFACT_VERSION_ID.test(clipId) || !Number.isSafeInteger(layerOrder) || (layerOrder as number) < 0
        || seen.has(`${sceneId}\u0000${shotId}`) || seenClips.has(clipId) || seenLayers.has(layerOrder as number)) {
        throw new Error("Storyboard render shot lineage is inconsistent.");
      }
      seen.add(`${sceneId}\u0000${shotId}`); seenClips.add(clipId); seenLayers.add(layerOrder as number);
      return { sceneId, shotId, clipId, layerOrder: layerOrder as number };
    });
    const requested = expected.storyboardRenderBinding;
    if (requested && (storyboardPlanId !== requested.scenePlanId
      || storyboardPlanSemanticVersion !== requested.semanticVersion || storyboardGapPolicy !== requested.gapPolicy
      || storyboardShots.length !== requested.shotBindings.length
      || storyboardShots.some((shot, index) => {
        const expectedShot = requested.shotBindings[index];
        return !expectedShot || shot.sceneId !== expectedShot.sceneId || shot.shotId !== expectedShot.shotId
          || shot.clipId !== expectedShot.clipId || shot.layerOrder !== expectedShot.layerOrder;
      }))) throw new Error("Storyboard render lineage does not match the exact requested plan and shot-to-clip binding.");
  }
  let encoding: RenderEncoding | null = null;
  if (format === "mp4") {
    const e = lineage.encoding;
    if (!isRecord(e) || !str(e.videoCodec) || !str(e.audioCodec) || typeof e.videoPtsExact !== "boolean") {
      throw new Error("MP4 render response lacks its verified encoding block.");
    }
    encoding = { videoCodec: String(e.videoCodec), audioCodec: String(e.audioCodec), videoPtsExact: e.videoPtsExact,
      videoFrameCount: num(e.videoFrameCount), expectedDurationSeconds: num(e.expectedDurationSeconds),
      manifestSha256: str(e.manifestSha256) };
  }
  return { renderId, artifactId, artifactVersionId, contentType, sizeBytes: num(artifact.sizeBytes), sha256,
    replayed: raw.replayed, projectId: expected.projectId, revisionId, timelineId,
    timelineSemanticVersionId: str(lineage.timelineSemanticVersionId), engine, format,
    frameCount: num(lineage.frameCount), sources, encoding,
    ...(storyboardPlanId ? { storyboardPlanId, storyboardPlanSemanticVersion, storyboardGapPolicy, storyboardShots } : {}) };
}

export type Currentness = "CURRENT" | "STALE" | "UNKNOWN";
export interface ReviewRecord {
  readonly appendRecordId: string;
  readonly requestId: string | null;
  readonly caseRevision: number;
  readonly kind: "COMMENT" | "DECISION";
  readonly text: string | null;
  readonly disposition: string | null;
  readonly decision: string | null;
  readonly reason: string | null;
  readonly currentness: Currentness;
  /** DEV_ONLY_ACCEPT (synthetic owner, legacy) or DEV_ASSIGNED_REVIEWER_ACCEPT; both are DEV-only and never approval. */
  readonly recordedAs: string | null;
  readonly scope: DevReviewScope | null;
  readonly principalId: string | null;
}
export type AssignmentStatus = "ACTIVE" | "REVOKED" | "EXPIRED";
export interface ReviewAssignmentView {
  readonly assignmentId: string;
  readonly reviewerPrincipalId: string;
  readonly assignedByPrincipalId: string;
  readonly scopes: readonly DevReviewScope[];
  readonly expiresAt: string;
  readonly status: AssignmentStatus;
  readonly assignmentVersion: number;
}
export interface ReviewView {
  readonly reviewCaseId: string;
  readonly created: boolean | null;
  readonly subjectReference: string;
  readonly subjectKind: string;
  readonly currentness: Currentness;
  readonly caseRevision: number;
  readonly status: string;
  readonly records: readonly ReviewRecord[];
  readonly assignments: readonly ReviewAssignmentView[];
  /** Host observation time (ms since epoch) used to judge expiry; null when absent. */
  readonly observedAtMs: number | null;
  readonly establishesApproval: false;
  readonly humanReviewApproval: false;
  readonly authority: string;
  readonly note: string;
}
export interface ReviewReceipt {
  readonly reviewCaseId: string;
  readonly requestId: string;
  readonly caseRevision: number;
  readonly currentness: Currentness;
  readonly replayed: boolean;
  readonly establishesApproval: false;
  readonly appendRecordId: string;
}

const currentnessOf = (value: unknown): Currentness => value === "CURRENT" || value === "STALE" || value === "UNKNOWN" ? value : "UNKNOWN";
const nonNegInt = (value: unknown): number | null => typeof value === "number" && Number.isSafeInteger(value) && value >= 0 ? value : null;

export function parseAssignment(entry: unknown): ReviewAssignmentView {
  if (!isRecord(entry)) throw new Error("Review assignment is malformed.");
  const assignmentId = str(entry.assignmentId); const reviewer = str(entry.reviewerPrincipalId);
  const by = str(entry.assignedByPrincipalId); const expiresAt = str(entry.expiresAt);
  const version = nonNegInt(entry.assignmentVersion);
  const status = entry.status === "ACTIVE" || entry.status === "REVOKED" || entry.status === "EXPIRED" ? entry.status : null;
  if (!assignmentId || !reviewer || !by || !expiresAt || version === null || !status || !Array.isArray(entry.scopes)) {
    throw new Error("Review assignment is malformed.");
  }
  const scopes = entry.scopes.map((scope) => {
    const found = DEV_REVIEW_SCOPES.find((candidate) => candidate === scope);
    if (!found) throw new Error("Review assignment has an unknown scope.");
    return found;
  });
  return { assignmentId, reviewerPrincipalId: reviewer, assignedByPrincipalId: by, scopes, expiresAt, status, assignmentVersion: version };
}

/** Receipt of an assignment or revocation; never approval. */
export function parseAssignmentChange(raw: unknown, reviewCaseId: string): { readonly assignment: ReviewAssignmentView; readonly replayed: boolean } {
  if (!isRecord(raw) || raw.scope !== "DEV_ONLY" || raw.establishesApproval !== false || raw.humanReviewApproval !== false
    || raw.reviewCaseId !== reviewCaseId || typeof raw.replayed !== "boolean") {
    throw new Error("Assignment response is not a DEV_ONLY non-approval receipt for this review case.");
  }
  return { assignment: parseAssignment(raw.assignment), replayed: raw.replayed };
}

export type DecisionGate =
  | { readonly allowed: true; readonly scopes: readonly DevReviewScope[] }
  | { readonly allowed: false; readonly reason: "UNKNOWN_IDENTITY" | "OWNER" | "NOT_ASSIGNED" | "REVOKED" | "EXPIRED"; readonly text: string };

/**
 * Derive whether the CURRENT page identity may record decisions, from the host-observed assignments only.
 * The host remains the authority (it re-checks); this just explains why a control is disabled instead of
 * letting the user discover a 403.
 */
export function decisionGate(view: ReviewView, principalId: string | undefined, nowMs: number = Date.now()): DecisionGate {
  if (!principalId) return { allowed: false, reason: "UNKNOWN_IDENTITY",
    text: "Decisions are disabled: this page's DEV_ONLY identity is not known, so assigned-reviewer authority cannot be shown." };
  if (view.assignments.some((assignment) => assignment.assignedByPrincipalId === principalId)) {
    return { allowed: false, reason: "OWNER",
      text: "Decisions are disabled: the case owner cannot decide. The owner may comment and assign or revoke a reviewer; an assigned reviewer connects with their own DEV_ONLY token to decide." };
  }
  const mine = view.assignments.filter((assignment) => assignment.reviewerPrincipalId === principalId);
  if (mine.length === 0) return { allowed: false, reason: "NOT_ASSIGNED",
    text: "Decisions are disabled: this identity holds no reviewer assignment on this case (REVIEWER_NOT_ASSIGNED). The case owner cannot decide either; the owner must assign a different principal." };
  const now = view.observedAtMs ?? nowMs;
  const live = mine.filter((assignment) => assignment.status === "ACTIVE" && Date.parse(assignment.expiresAt) > now);
  if (live.length === 0) {
    return mine.some((assignment) => assignment.status === "EXPIRED" || (assignment.status === "ACTIVE" && Date.parse(assignment.expiresAt) <= now))
      ? { allowed: false, reason: "EXPIRED", text: "Decisions are disabled: your reviewer assignment has expired (REVIEW_ASSIGNMENT_EXPIRED). Ask the owner to assign you again." }
      : { allowed: false, reason: "REVOKED", text: "Decisions are disabled: your reviewer assignment was revoked by the owner (REVIEWER_NOT_ASSIGNED)." };
  }
  const scopes = DEV_REVIEW_SCOPES.filter((scope) => live.some((assignment) => assignment.scopes.includes(scope)));
  return { allowed: true, scopes };
}

/** A host body that claims approval is rejected outright: DEV_ONLY review can never establish it. */
export function parseReviewView(raw: unknown): ReviewView {
  if (!isRecord(raw) || raw.scope !== "DEV_ONLY") throw new Error("Review response is not a DEV_ONLY body.");
  const state = raw.reviewState;
  const subject = raw.subject;
  if (!isRecord(state) || !isRecord(subject)) throw new Error("Review response lacks state or subject.");
  if (state.establishesApproval !== false || state.humanReviewApproval !== false) {
    throw new Error("Host body claimed approval; a DEV_ONLY review never establishes approval.");
  }
  const reviewCaseId = str(raw.reviewCaseId); const caseRevision = nonNegInt(raw.caseRevision);
  const reference = str(subject.reference); const kind = str(subject.kind); const status = str(state.status);
  if (!reviewCaseId || caseRevision === null || !reference || !kind || !status) throw new Error("Review response is incomplete.");
  const records = (Array.isArray(raw.records) ? raw.records : []).map((entry): ReviewRecord => {
    if (!isRecord(entry)) throw new Error("Review record is malformed.");
    const appendRecordId = str(entry.appendRecordId); const revision = nonNegInt(entry.caseRevision);
    if (!appendRecordId || revision === null || (entry.kind !== "COMMENT" && entry.kind !== "DECISION")) throw new Error("Review record is malformed.");
    const scope = DEV_REVIEW_SCOPES.find((candidate) => candidate === entry.scope) ?? null;
    return { appendRecordId, requestId: str(entry.requestId), caseRevision: revision, kind: entry.kind, text: str(entry.text), disposition: str(entry.disposition),
      decision: str(entry.decision), reason: str(entry.reason), currentness: currentnessOf(entry.currentness),
      recordedAs: str(entry.recordedAs), scope, principalId: str(entry.principalId) };
  });
  const assignments = (Array.isArray(raw.assignments) ? raw.assignments : []).map(parseAssignment);
  const observed = typeof raw.observedAt === "string" ? Date.parse(raw.observedAt) : Number.NaN;
  return { reviewCaseId, created: typeof raw.created === "boolean" ? raw.created : null, subjectReference: reference,
    subjectKind: kind, currentness: currentnessOf(raw.currentness), caseRevision, status, records,
    assignments, observedAtMs: Number.isFinite(observed) ? observed : null,
    establishesApproval: false, humanReviewApproval: false,
    authority: str(raw.authority) ?? "DEV_ONLY synthetic owner; not an issued human reviewer authority",
    note: str(raw.note) ?? "" };
}

export function parseReviewReceipt(raw: unknown, reviewCaseId: string, requestId: string): ReviewReceipt {
  if (!isRecord(raw) || raw.scope !== "DEV_ONLY" || raw.establishesApproval !== false) {
    throw new Error("Review receipt is not a DEV_ONLY non-approval receipt.");
  }
  const caseRevision = nonNegInt(raw.caseRevision); const appendRecordId = str(raw.appendRecordId);
  if (raw.reviewCaseId !== reviewCaseId || raw.requestId !== requestId
    || caseRevision === null || !appendRecordId || typeof raw.replayed !== "boolean") {
    throw new Error("Review receipt does not match the review case.");
  }
  return { reviewCaseId, requestId, caseRevision, currentness: currentnessOf(raw.currentness), replayed: raw.replayed,
    establishesApproval: false, appendRecordId };
}

export type OutcomeTone = "error" | "unknown" | "denied" | "unavailable";
export interface Outcome {
  readonly tone: OutcomeTone;
  readonly code: string;
  readonly text: string;
  /** Retrying with the same requestId is safe and is what the UI offers. */
  readonly retrySameRequest: boolean;
  /** The recorded requestId can no longer be reused with this payload. */
  readonly discardRequest: boolean;
}

const RENDER_422: Readonly<Record<string, string>> = {
  TRACK_KIND_NOT_SUPPORTED: "This timeline has a track kind the DEV_ONLY renderer does not support. Remove it or render a different timeline; nothing was produced.",
  SOURCE_FORMAT_NOT_SUPPORTED: "A clip source is not a supported still image or media format for this render. Nothing was produced.",
  RENDER_EMPTY_TIMELINE: "The selected timeline has no clips to render. Nothing was produced.",
  RENDER_LIMIT_EXCEEDED: "The render exceeds a DEV_ONLY size, frame or source limit. Nothing was produced.",
  RENDER_UNSUPPORTED_FRAME_GEOMETRY: "MP4 rendering needs even width and height. Nothing was produced.",
  RENDER_UNSUPPORTED_AUDIO_LAYOUT: "A source audio layout is not supported by the MP4 renderer. Nothing was produced.",
  RENDER_UNSUPPORTED_TIMELINE: "The timeline composition is not supported by this renderer. Nothing was produced.",
  TIMELINE_NOT_FOUND: "The selected timeline is not in that exact revision. Nothing was produced.",
};

export function describeRenderFailure(error: unknown): Outcome {
  if (!(error instanceof DevOutputsHostError)) {
    return { tone: "unknown", code: "OUTCOME_UNKNOWN", retrySameRequest: true, discardRequest: false,
      text: "The render outcome is unknown. Retry with the same request identity; a duplicate returns the same artifact rather than a second one." };
  }
  const { status, code } = error;
  if (status === 0 || code === "OUTCOME_UNKNOWN" || code === "INVALID_RESPONSE") {
    return { tone: "unknown", code, retrySameRequest: true, discardRequest: false,
      text: "The render outcome is unknown. Retry with the same request identity; a duplicate returns the same artifact rather than a second one." };
  }
  if (status === 409) {
    return { tone: "error", code, retrySameRequest: false, discardRequest: true,
      text: "CONFLICT: this request identity was already used for a different render. No second output was created. The next request will use a new identity." };
  }
  if (status === 422) {
    return { tone: "error", code, retrySameRequest: false, discardRequest: false,
      text: RENDER_422[code] ?? `The host refused this render (${code}). Nothing was produced.` };
  }
  if (status === 503 && code === "RENDER_CODEC_UNAVAILABLE") {
    return { tone: "unavailable", code, retrySameRequest: true, discardRequest: false,
      text: "MP4 encoding is unavailable on this host (FFmpeg pipeline not configured or not runnable). No output exists. GIF may still be available." };
  }
  if (status === 502 && (code === "RENDER_REGISTRATION_FAILED" || code === "RENDER_EXECUTION_FAILED")) {
    return { tone: "error", code, retrySameRequest: true, discardRequest: false,
      text: code === "RENDER_REGISTRATION_FAILED"
        ? "The rendered bytes were not registered as an artifact. No output is available yet. Retry with the same request identity to resume."
        : "The render did not produce a verified output. No output is available. Retry with the same request identity." };
  }
  if (status === 403 || code === "PROJECT_ACCESS_DENIED" || code === "ARTIFACT_PERMISSION_REQUIRED") {
    return { tone: "denied", code, retrySameRequest: false, discardRequest: false,
      text: "Denied: this DEV_ONLY principal lacks permission to render this project (project write plus artifact read and create). Nothing was produced." };
  }
  if (status === 404) {
    return { tone: "error", code, retrySameRequest: false, discardRequest: false,
      text: code === "SOURCE_VERSION_NOT_FOUND"
        ? "A clip's exact source artifact version is not available to this DEV_ONLY principal. Nothing was produced."
        : `Not found (${code}) in this project and owner scope.` };
  }
  if (status >= 500) {
    return { tone: "unknown", code, retrySameRequest: true, discardRequest: false,
      text: `The host failed with ${code}; the outcome is unknown. Retry with the same request identity.` };
  }
  return { tone: "error", code, retrySameRequest: false, discardRequest: false,
    text: `The host refused this request (${status} ${code}). Nothing was changed.` };
}

export function describeReviewFailure(error: unknown): Outcome {
  if (!(error instanceof DevOutputsHostError) || error.status === 0 || error.code === "OUTCOME_UNKNOWN" || error.code === "INVALID_RESPONSE") {
    return { tone: "unknown", code: error instanceof DevOutputsHostError ? error.code : "OUTCOME_UNKNOWN",
      retrySameRequest: true, discardRequest: false,
      text: "The review outcome is unknown. Re-read the case; retrying the same request identity is idempotent." };
  }
  const { status, code } = error;
  const make = (tone: OutcomeTone, text: string, extra: Partial<Outcome> = {}): Outcome =>
    ({ tone, code, text, retrySameRequest: false, discardRequest: false, ...extra });
  if (code === "REVIEW_SUBJECT_STALE") return make("error", "STALE: the reviewed exact version changed, so new decisions on it are refused. Comments are still recorded as STALE. Open a review on the new exact version. No approval exists.");
  if (code === "REVIEW_CASE_REVISION_CONFLICT") return make("error", "The review case changed. It was re-read; submit again against the current case revision.", { discardRequest: true });
  if (code === "REVIEW_REQUEST_ID_REUSED") return make("error", "This request identity was already used with different content. The next submission uses a new identity.", { discardRequest: true });
  if (code === "REVIEW_CONFIRMATION_REQUIRED") return make("error", "Explicit confirmation is required to record a decision. Nothing was recorded.");
  if (code === "REVIEWER_NOT_ASSIGNED") return make("denied", "Denied: this identity holds no active reviewer assignment on this case. The case owner cannot decide; the owner must assign a different DEV_ONLY principal. Nothing was recorded.");
  if (code === "REVIEW_SCOPE_NOT_ASSIGNED") return make("denied", "Denied: your reviewer assignment does not include the chosen scope. Choose an assigned scope or ask the owner to widen it. Nothing was recorded.");
  if (code === "REVIEW_ASSIGNMENT_EXPIRED") return make("denied", "Denied: your reviewer assignment has expired. Ask the owner to assign you again. Nothing was recorded.");
  if (code === "REVIEW_AUTHORITY_CHANGED") return make("error", "Reviewer authority changed while recording. The case was re-read; check your assignment and submit again. Nothing was recorded.", { discardRequest: true });
  if (code === "REVIEW_SELF_ASSIGNMENT_REFUSED") return make("error", "The owner cannot assign themselves as reviewer; assign a different DEV_ONLY principal. Nothing was changed.");
  if (code === "REVIEW_ASSIGNMENT_ALREADY_ACTIVE") return make("error", "That reviewer already holds an active assignment on this case; revoke it first. Nothing was changed.");
  if (code === "REVIEW_ASSIGNMENT_ALREADY_REVOKED") return make("error", "That assignment is already revoked. Nothing was changed.");
  if (code === "REVIEW_ASSIGNMENT_NOT_FOUND") return make("error", "That assignment is not on this review case. Nothing was changed.");
  if (code === "REVIEW_REVISION_EXHAUSTED") return make("error", "This review case cannot advance any further. Nothing was changed.");
  if (status === 400) return make("error", `The host refused the request as invalid (${code}); for an assignment, check the principal id, scopes and an expiry within 30 days. Nothing was changed.`);
  if (status === 403) return make("denied", "Denied: this DEV_ONLY principal may not use this review case or its exact subject. Nothing was recorded.");
  if (status === 404) return make("error", code === "REVIEW_SUBJECT_NOT_FOUND"
    ? "The exact subject version is not available to this DEV_ONLY owner. No review case was opened."
    : `Not found (${code}) in this owner scope.`);
  if (status === 503 || code === "REVIEW_UNAVAILABLE") return make("unavailable", "The DEV_ONLY review host is unavailable or not enabled. Nothing was recorded.", { retrySameRequest: true });
  if (status >= 500) return make("unknown", `The host failed with ${code}; the outcome is unknown. Re-read the case before another action.`, { retrySameRequest: true });
  return make("error", `The host refused this request (${status} ${code}). Nothing was changed.`);
}

export interface ExportView {
  readonly requestId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly artifactDigest: string;
  readonly destinationId: string;
  readonly status: string;
  readonly acknowledgedBytes: number | null;
  /** True only when the host reports a destination readback receipt that matches the artifact digest. */
  readonly destinationConfirmed: boolean;
  /** Present only when {@link destinationConfirmed}; an unconfirmed export never carries a receipt. */
  readonly receiptRef: string | null;
  readonly replayed: boolean;
}

const bareSha = (value: string): string => value.startsWith("sha256:") ? value.slice("sha256:".length) : value;

/**
 * Accept an export body only when it is bound to exactly the requested artifact version and destination.
 * "Confirmed" requires status DESTINATION_CONFIRMED, a receipt reference, and a destination digest equal
 * to the exact artifact sha256; anything inconsistent is rejected rather than shown as delivered.
 */
export function parseExportView(raw: unknown, expected: DevExportRequest & { readonly sha256: string; readonly sizeBytes: number | null }): ExportView {
  if (!isRecord(raw) || raw.scope !== "DEV_ONLY") throw new Error("Export response is not a DEV_ONLY body.");
  const requestId = str(raw.requestId); const artifactId = str(raw.artifactId);
  const artifactVersionId = str(raw.artifactVersionId); const destinationId = str(raw.destinationId);
  const digest = str(raw.artifactDigest); const status = str(raw.status);
  if (!requestId || !artifactId || !artifactVersionId || !destinationId || !digest || !status
    || typeof raw.destinationConfirmed !== "boolean" || typeof raw.replayed !== "boolean") {
    throw new Error("Export response is incomplete.");
  }
  if (!isOpaqueArtifactVersionId(artifactVersionId)) throw new Error("Export artifact version ID is not a bounded opaque identity.");
  if (requestId !== expected.requestId || artifactId !== expected.artifactId
    || artifactVersionId !== expected.artifactVersionId || destinationId !== expected.destinationId) {
    throw new Error("Export response does not match the requested exact artifact version and destination.");
  }
  if (bareSha(digest) !== expected.sha256) throw new Error("Export artifact digest does not match the rendered artifact.");
  const confirmedStatus = status === "DESTINATION_CONFIRMED";
  if (confirmedStatus !== raw.destinationConfirmed) throw new Error("Export status and destinationConfirmed disagree.");
  const acknowledgedBytes = nonNegInt(raw.acknowledgedBytes);
  const receiptRef = str(raw.destinationReceiptRef);
  if (confirmedStatus) {
    if (!receiptRef) throw new Error("Export claims destination confirmation without a receipt.");
    if (expected.sizeBytes !== null && acknowledgedBytes !== expected.sizeBytes) {
      throw new Error("Destination receipt byte count does not match the artifact size.");
    }
  }
  return { requestId, artifactId, artifactVersionId, artifactDigest: bareSha(digest), destinationId, status,
    acknowledgedBytes, destinationConfirmed: confirmedStatus, receiptRef: confirmedStatus ? receiptRef : null,
    replayed: raw.replayed };
}

export function describeExportFailure(error: unknown): Outcome {
  const unknownText = "The export outcome is unknown and is not confirmed delivered. Retry with the same request identity; a duplicate never writes a second copy.";
  if (!(error instanceof DevOutputsHostError)) {
    return { tone: "unknown", code: "OUTCOME_UNKNOWN", retrySameRequest: true, discardRequest: false, text: unknownText };
  }
  const { status, code } = error;
  const make = (tone: OutcomeTone, text: string, extra: Partial<Outcome> = {}): Outcome =>
    ({ tone, code, text, retrySameRequest: false, discardRequest: false, ...extra });
  if (status === 0 || code === "OUTCOME_UNKNOWN" || code === "INVALID_RESPONSE" || status === 502) return make("unknown", unknownText, { retrySameRequest: true });
  if (status === 409 && code.startsWith("EXPORT_REVIEW_")) {
    const reason = code === "EXPORT_REVIEW_STALE" || code === "EXPORT_REVIEW_SUPERSEDED"
      ? "The reviewed version is no longer current. Review the current version before exporting."
      : code === "EXPORT_REVIEW_AUTHORITY_UNAVAILABLE"
        ? "The exact-version review authority is unavailable."
        : "A current assigned-reviewer ACCEPT in the APPROVAL scope is required for this exact version.";
    return make("denied", `Not exported: ${reason} Nothing was delivered.`);
  }
  if (status === 409) return make("error", "CONFLICT: this request identity is already bound to a different artifact version or destination. Nothing new was exported. The next export uses a new identity.", { discardRequest: true });
  if (status === 404) {
    if (code === "DESTINATION_NOT_FOUND") return make("error", "That destination is not configured on this DEV_ONLY host. Nothing was exported.");
    if (code === "ARTIFACT_VERSION_NOT_FOUND") return make("error", "The exact artifact version is not available to this DEV_ONLY principal. Nothing was exported.");
    if (code === "EXPORT_NOT_FOUND") return make("unknown", "No export record is visible for this request identity in this owner scope. Retry with the same request identity.", { retrySameRequest: true });
    return make("unavailable", "The export lane is not available on this host. Nothing was exported.");
  }
  if (status === 403 && code === "EXPORT_RIGHTS_NOT_ADMITTED") {
    const rights = error.details && typeof error.details.rights === "object" && error.details.rights !== null ? error.details.rights as Record<string, unknown> : {};
    const verdict = typeof rights.verdict === "string" ? rights.verdict : "DENIED";
    const reasons = Array.isArray(rights.reasons) ? rights.reasons.filter((reason): reason is string => typeof reason === "string").join(", ") : "";
    return make("denied", `Not exported: external delivery needs a current rights statement for this exact version, confirmed by a second person (rights verdict ${verdict}${reasons ? `: ${reasons}` : ""}). Use the Rights and consent section to state and confirm EXTERNAL_DELIVERY rights.`);
  }
  if (status === 403) return make("denied", "Denied: this DEV_ONLY principal lacks permission to export this artifact (delivery export plus artifact read). Nothing was exported.");
  if (status === 422) return make("error", code === "EXPORT_LIMIT_EXCEEDED"
    ? "The artifact exceeds the DEV_ONLY export size limit. Nothing was exported."
    : `The host refused this export (${code}). Nothing was exported.`);
  if (status === 503 && code === "EXPORT_RIGHTS_AUTHORITY_UNAVAILABLE") {
    return make("unavailable", "The rights and consent authority is unavailable on this host, so external delivery is refused. Nothing was exported.");
  }
  if (status === 503) return make("unavailable", code === "DELIVERY_DESTINATION_UNAVAILABLE"
    ? "The delivery destination is unavailable. No delivery is confirmed. Retry with the same request identity once it is available."
    : `The export lane is unavailable (${code}). No delivery is confirmed. Retry with the same request identity.`, { retrySameRequest: true });
  if (status >= 500) return make("unknown", unknownText, { retrySameRequest: true });
  return make("error", `The host refused this export (${status} ${code}). Nothing was exported.`);
}
