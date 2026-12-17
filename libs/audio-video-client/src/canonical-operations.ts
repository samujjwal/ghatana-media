import {
  MediaClientError,
  MediaHttpTransport,
  MediaOperationAmbiguousError,
  MediaOperationNotAdmittedError,
  safeIdentityHeader,
  type MediaTransportConfig,
  type RuntimeParser,
} from "./http-core.js";
import { canonicalMediaHttpRoutes } from "./canonical-routes.js";
import type {
  LifecycleCheckpointAck,
  MediaLifecycleAlias,
  MediaLifecycleCheckpoint,
  MediaLifecycleEventPage,
  MediaLifecycleEventType,
  MediaLifecycleJobReadback,
  MediaNativeLifecycleFeedRecord,
  MediaPublicLifecycleEvent,
  MediaRuntimeStreamState,
  MediaTranscodeResult,
} from "@audio-video/types/contracts";
import {
  createFinalRenderJobSubmission,
  finalRenderSubmissionInputFromPreparation,
  submitFinalRenderJob as orchestrateFinalRenderJob,
} from "./recorder-orchestrator.js";
export type {
  FinalRenderUserConfirmation,
  PreparedJ18FinalRenderJob,
} from "./recorder-orchestrator.js";
import type {
  CanonicalFinalRenderJobSubmitPort,
  CanonicalFinalRenderJobSubmitRequest,
  FinalRenderUserConfirmation,
  FinalRenderJobSubmissionInput,
  FinalRenderJobSubmissionResult,
  PreparedJ18FinalRenderJob,
} from "./recorder-orchestrator.js";

/** Caller-selected tighter ceilings for the DEV-only J18 preparation. */
export interface J18FinalRenderPreparationLimits {
  readonly maximumInputBytes?: number;
  readonly maximumOutputBytes?: number;
  readonly creativeProfile?: "generated";
}

function canonicalJ18PreparationLimits(
  limits: J18FinalRenderPreparationLimits | undefined,
): Readonly<J18FinalRenderPreparationLimits> | undefined {
  if (limits === undefined) return undefined;
  if (!limits || typeof limits !== "object" || Array.isArray(limits)) {
    throw new TypeError("J18 preparation limits must be an object.");
  }
  const keys = Object.keys(limits);
  if (keys.some((key) => key !== "maximumInputBytes" && key !== "maximumOutputBytes" && key !== "creativeProfile")) {
    throw new TypeError("J18 preparation limits contain unsupported fields.");
  }
  const normalized: { maximumInputBytes?: number; maximumOutputBytes?: number; creativeProfile?: "generated" } = {};
  if (limits.creativeProfile !== undefined) {
    if (limits.creativeProfile !== "generated") throw new TypeError("Unsupported J18 creative profile.");
    normalized.creativeProfile = limits.creativeProfile;
  }
  for (const [key, maximum] of [["maximumInputBytes", 268_435_456],
    ["maximumOutputBytes", 1_073_741_824]] as const) {
    const value = limits[key];
    if (value === undefined) continue;
    if (!Number.isSafeInteger(value) || value < 1 || value > maximum) {
      throw new TypeError(`J18 preparation ${key} must be a positive integer within the DEV ceiling.`);
    }
    normalized[key] = value;
  }
  return Object.freeze(normalized);
}

/**
 * Canonical `/api/v1/jobs`, native lifecycle pull, and `/api/v1/streams` client bound to
 * contracts/openapi/media.yaml. Every method validates the exact runtime
 * DTO: required fields, enums, bounds and response scope are verified, and
 * the caller's tenant/principal scope never comes from a request body.
 *
 * Operations absent from the admitted contract (stream watch, raw byte download,
 * and job-list cursor pagination) are explicit NOT_ADMITTED, never invented routes.
 */

export type CanonicalJobType =
  | "TRANSCODE" | "SPEECH_TO_TEXT" | "TEXT_TO_SPEECH" | "VISION" | "MULTIMODAL";

export type CanonicalJobStatus =
  | "ACCEPTED" | "RUNNING" | "OUTCOME_UNKNOWN" | "COMPLETED" | "FAILED" | "CANCELLED";

export type CanonicalReadEffectFinality =
  | "NOT_TERMINAL" | "EFFECT_MAY_BE_ACTIVE" | "OUTCOME_UNKNOWN"
  | "OUTPUT_REGISTRATION_UNVERIFIED" | "PUBLISHED"
  | "CONTINUATION_FINALITY_UNVERIFIED" | "CANCELLATION_EFFECTS_UNFENCED";

interface CanonicalRecorderScopedArtifactVersion {
  readonly tenantId: string;
  readonly artifactId: string;
  readonly versionId: string;
}

export interface CanonicalRecorderCaptionCompanion {
  readonly kind: "CAPTION_WEBVTT_SIDECAR";
  readonly expectedOutputSlotRef: string;
  readonly tenantId: string;
  readonly artifactVersionRef: CanonicalRecorderScopedArtifactVersion;
  readonly contentDigest: string;
  readonly exactCaptionSourceVersionRefs: readonly CanonicalRecorderScopedArtifactVersion[];
  readonly captionCueTimingDigest: string;
  readonly registrationReceiptRef: {
    readonly owner: "media_processing_attempt_outputs";
    readonly tenantId: string;
    readonly jobId: string;
    readonly attemptNumber: number;
    readonly artifactVersionRef: CanonicalRecorderScopedArtifactVersion;
  };
}

export interface CanonicalRecorderRenderResult {
  readonly schemaVersion: "media.recorder.render-result.v2";
  readonly requestId: string;
  /** PDP-1 stores this as the raw lower-case SHA-256 hex value. */
  readonly requestFingerprint: string;
  readonly logicalJobId: string;
  readonly jobRevisionRef: { readonly tenantId: string; readonly jobId: string; readonly revision: number };
  readonly sourceSnapshotId: string;
  readonly sourceSnapshotDigest: string;
  readonly exactSourceVersionRefs: readonly { readonly tenantId: string; readonly artifactId: string; readonly versionId: string }[];
  readonly resolvedPlanRef: { readonly tenantId: string; readonly planId: string };
  readonly resolvedPlanVersionRef: { readonly tenantId: string; readonly planId: string; readonly fingerprint: string };
  readonly renderProfileRef: string;
  readonly renderProfileVersionRef: {
    readonly profileRef: string;
    readonly profileVersion: string;
    readonly profileVersionRef: string;
    readonly configurationDigest: string;
  };
  readonly expectedOutputSlotRef: string;
  readonly artifactVersionRef: { readonly artifactId: string; readonly versionId: string };
  readonly contentDigest: string;
  readonly registrationReceiptRef: {
    readonly owner: "media_processing_attempt_outputs";
    readonly tenantId: string;
    readonly jobId: string;
    readonly attemptNumber: number;
    readonly artifactVersionRef: { readonly artifactId: string; readonly versionId: string };
  };
  /** Present on current v2 hosts, including an empty list for renders without captions. */
  readonly companionArtifacts?: readonly CanonicalRecorderCaptionCompanion[];
  readonly decoderProbeEvidenceRef: string;
  readonly purposeBinding: { readonly purpose: string; readonly purposeRef: string };
  readonly sourceRightsDecisionRefs: readonly {
    readonly authorityId: string;
    readonly decisionId: string;
    readonly exactSourceArtifactVersionRef: { readonly tenantId: string; readonly artifactId: string; readonly versionId: string };
    readonly purpose: string;
    readonly verifiedAt: string;
    readonly expiresAt: string;
    readonly revocationEpoch: number;
  }[];
  readonly resultAuthorityRef: {
    readonly owner: "media_processing_jobs";
    readonly tenantId: string;
    readonly jobId: string;
    readonly revision: number;
    readonly attemptNumber: number;
    readonly fencingToken: number;
  };
}

/** Project-backed J-18 result exposed only by the exact PUBLISHED inspect projection. */
export interface CanonicalJ18MultitrackRenderResult extends Omit<CanonicalRecorderRenderResult,
  "schemaVersion" | "artifactVersionRef" | "registrationReceiptRef"> {
  readonly schemaVersion: "media.render-result-contract.j18-multitrack-master.v1";
  readonly projectRevisionRef: { readonly tenantId: string; readonly projectId: string; readonly revisionId: string };
  readonly timelineRef: {
    readonly tenantId: string; readonly projectId: string; readonly timelineId: string; readonly semanticVersionId: string;
  };
  readonly artifactVersionRef: CanonicalRecorderScopedArtifactVersion;
  readonly registrationReceiptRef: {
    readonly owner: "media_processing_attempt_outputs";
    readonly tenantId: string;
    readonly jobId: string;
    readonly attemptNumber: number;
    readonly artifactVersionRef: CanonicalRecorderScopedArtifactVersion;
  };
  readonly companionArtifacts: readonly CanonicalRecorderCaptionCompanion[];
}

export type CanonicalPublishedRenderResult = CanonicalRecorderRenderResult | CanonicalJ18MultitrackRenderResult;

export interface CanonicalFinalRenderReadObservation {
  readonly tenantId: string;
  readonly principalId: string;
  readonly readVersion: number;
  readonly resultDigest: string;
  readonly observedAt: string;
  /** Opaque reference supplied by the host read authority; the SDK never mints it. */
  readonly readAuthorityRef: string;
  readonly effectFinality: CanonicalReadEffectFinality;
  readonly canonicalStateMapping: {
    readonly sourceStatus: CanonicalJobStatus;
    readonly disposition: "EXACT_CANONICAL_STATE" | "NOT_MAPPED_RUNTIME_ONLY";
    readonly canonicalStateRef?: string | null;
    readonly reason: string;
  };
}

interface CanonicalFinalRenderReadbackJob {
  readonly jobId: string;
  readonly requestId: string;
  readonly tenantId: string;
  readonly principalId: string;
  /** A RENDER job has no single job-level artifact; the typed result owns the exact output version. */
  readonly artifactId: string;
  readonly jobType: "RENDER";
  readonly providerId: string | null;
  readonly status: CanonicalJobStatus;
  readonly createdAt: string;
  readonly startedAt: string | null;
  readonly completedAt: string | null;
  readonly failureCode: string | null;
  readonly version: number;
  readonly requestFingerprint: string;
}

/** Strict PDP-1 inspect-job projection. Result bytes are exposed only on PUBLISHED. */
export type CanonicalFinalRenderJobReadback =
  | {
    readonly outcome: "OBSERVED";
    readonly operationRef: "media.operation-slice.inspect-job";
    readonly operationVersion: 1;
    readonly tenantId: string;
    readonly principalId: string;
    readonly job: CanonicalFinalRenderReadbackJob;
    readonly readObservation: CanonicalFinalRenderReadObservation & { readonly effectFinality: "PUBLISHED" };
    readonly recorderRenderResult: CanonicalRecorderRenderResult;
    readonly j18MultitrackRenderResult?: never;
  }
  | {
    readonly outcome: "OBSERVED";
    readonly operationRef: "media.operation-slice.inspect-job";
    readonly operationVersion: 1;
    readonly tenantId: string;
    readonly principalId: string;
    readonly job: CanonicalFinalRenderReadbackJob;
    readonly readObservation: CanonicalFinalRenderReadObservation & { readonly effectFinality: "PUBLISHED" };
    readonly j18MultitrackRenderResult: CanonicalJ18MultitrackRenderResult;
    readonly recorderRenderResult?: never;
  }
  | {
    readonly outcome: "OBSERVED";
    readonly operationRef: "media.operation-slice.inspect-job";
    readonly operationVersion: 1;
    readonly tenantId: string;
    readonly principalId: string;
    readonly job: CanonicalFinalRenderReadbackJob;
    readonly readObservation: CanonicalFinalRenderReadObservation & { readonly effectFinality: Exclude<CanonicalReadEffectFinality, "PUBLISHED"> };
    readonly recorderRenderResult?: never;
    readonly j18MultitrackRenderResult?: never;
  }
  | {
    readonly outcome: "NOT_FOUND_IN_CALLER_SCOPE";
    readonly operationRef: "media.operation-slice.inspect-job";
    readonly operationVersion: 1;
    readonly tenantId: string;
    readonly principalId: string;
    readonly observationDisposition: "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE";
    readonly observedAt: string;
    readonly effectFinality: "NOT_PROVEN_FROM_ABSENCE";
  }
  | {
    readonly outcome: "OBSERVATION_UNAVAILABLE";
    readonly operationRef: "media.operation-slice.inspect-job";
    readonly operationVersion: 1;
    readonly tenantId: string;
    readonly principalId: string;
    readonly observationDisposition: "READ_UNAVAILABLE";
    readonly observedAt: string;
    readonly effectFinality: "UNKNOWN";
    readonly retryDisposition: "BOUNDED_REOBSERVATION_ONLY";
  };

export type CanonicalStreamKind = "AUDIO" | "VIDEO" | "MULTIMODAL";

const MAX_CANONICAL_ARTIFACT_SIZE_BYTES = 1_099_511_627_776;

/** Exact runtime artifact projection from GET /api/v1/artifacts/{artifactId}. */
export interface CanonicalMediaArtifact {
  readonly tenantId: string;
  readonly principalId: string;
  readonly artifactId: string;
  readonly fileName: string;
  readonly contentType: string;
  readonly sizeBytes: number;
  readonly sha256: string;
  /** Opaque storage reference; never a public URL or byte-read credential. */
  readonly objectReference: string;
  readonly classification: "PUBLIC" | "INTERNAL" | "CONFIDENTIAL" | "RESTRICTED";
  readonly createdAt: string;
  readonly expiresAt: string;
  readonly metadata: Readonly<Record<string, unknown>>;
}

/** Public client alias of the single runtime stream-state type. */
export type CanonicalStreamState = MediaRuntimeStreamState;

/** Exact runtime ProcessingJob projection (tolerates unknown properties). */
export interface CanonicalProcessingJob {
  readonly jobId: string;
  readonly requestId: string;
  readonly tenantId: string;
  readonly principalId: string;
  readonly artifactId: string;
  readonly jobType: CanonicalJobType;
  readonly providerId: string | null;
  readonly status: CanonicalJobStatus;
  readonly createdAt: string;
  readonly startedAt: string | null;
  readonly completedAt: string | null;
  readonly result: Readonly<Record<string, unknown>>;
  readonly failureCode: string | null;
  readonly version: number;
  readonly expectedArtifactVersion: string;
  readonly requestFingerprint: string;
}

/** Closed PDP-1 job-list row; host scope is checked before this projection is returned. */
export interface CanonicalJobListItem {
  readonly jobId: string;
  readonly requestId: string;
  /** The source status spelling is preserved verbatim. */
  readonly status: CanonicalJobStatus;
  readonly createdAt: string;
  readonly version: number;
}

/** One coherent, bounded, host-scoped PDP-1 job-list observation. */
export interface CanonicalJobListResult {
  readonly jobs: readonly CanonicalJobListItem[];
  readonly observedAt: string;
  /** Opaque store-issued read identity; never interpreted by the client. */
  readonly readVersion: string;
}

/** Exact PDP-1 project summary row returned by the PXD-294 list query. */
export interface CanonicalProjectListRecord {
  readonly projectId: string;
  readonly workspaceId: string;
  readonly title: string;
  readonly projectState: string;
  readonly headRevisionId: string;
}

/** One time-scoped, current-authority project-list observation. */
export interface CanonicalProjectListObserved {
  readonly operationRef: "media.operation-slice.list-projects";
  readonly outcome: "OBSERVED";
  readonly tenantId: string;
  readonly principalId: string;
  readonly workspaceId: string;
  readonly queryFingerprint: string;
  readonly snapshotRef: string;
  readonly observedAt: string;
  readonly records: readonly CanonicalProjectListRecord[];
  readonly nextPageToken: string | null;
}

/** The closed PDP-1 unavailable observation; it contains no rows or cursor. */
export interface CanonicalProjectListUnknown {
  readonly operationRef: "media.operation-slice.list-projects";
  readonly outcome: "UNKNOWN_OBSERVATION";
  readonly reason: "AUTHORITY_UNAVAILABLE" | "SNAPSHOT_UNAVAILABLE" | "PAGE_TOKEN_INVALID" | "QUERY_UNAVAILABLE";
}

export type CanonicalProjectListResult = CanonicalProjectListObserved | CanonicalProjectListUnknown;

export type CanonicalLifecycleEventType = MediaLifecycleEventType;
export type CanonicalPublicLifecycleEvent = MediaPublicLifecycleEvent;
export type CanonicalNativeLifecycleFeedRecord = MediaNativeLifecycleFeedRecord;
export type CanonicalLifecycleEventPage = MediaLifecycleEventPage;
export type CanonicalLifecycleCheckpoint = MediaLifecycleCheckpoint;
export type CanonicalLifecycleCheckpointAck = LifecycleCheckpointAck;
export type CanonicalLifecycleJobReadback = MediaLifecycleJobReadback;
export type CanonicalTranscodeResult = MediaTranscodeResult;

/** Exact source-bound PXD-291 submission. The server resolves rights and profile authority. */
export interface CanonicalTranscodeJobRequest {
  readonly operationRef: "media.operation.job.submit.v1";
  readonly operationVersion: 1;
  readonly capabilityRef: "media.deliver.transcode";
  readonly targetOperationRef: "media.operation.capability.media-deliver-transcode";
  readonly targetOperationVersion: 1;
  readonly requestId: string;
  readonly typedInputs: readonly [
    { readonly artifactType: "accepted-media-artifact-or-composition"; readonly payload: {
      readonly kind: "accepted-media-artifact"; readonly artifactId: string; readonly versionId: string;
      readonly sourceRef: string } },
    { readonly artifactType: "requested-delivery-profile-and-destination"; readonly payload: {
      readonly profileId: string; readonly profileVersion: string } },
  ];
  readonly parameters: { readonly destinationRef: string; readonly deliveryProfileRef: string;
    readonly expectedSourceVersionRefs: readonly [string] };
  readonly profile: { readonly profileRef: string; readonly profileVersion: string;
    readonly profileVersionRef: string; readonly configurationDigest: string };
  readonly fallbackPolicy: { readonly mode: "DENY"; readonly alternatives: readonly [] };
  readonly deadline: { readonly maximumDurationMs: number };
  readonly resourceBudget: { readonly maximumInputBytes: number; readonly maximumOutputBytes: number;
    readonly maximumAttempts: 1; readonly maximumCostUnits: number };
  readonly purpose: string;
  readonly purposeRef: string;
}

/** Exact runtime StreamSession projection (additionalProperties: false). */
export interface CanonicalStreamSession {
  readonly tenantId: string;
  readonly sessionId: string;
  readonly principalId: string;
  readonly streamKind: CanonicalStreamKind;
  readonly providerId: string;
  readonly state: CanonicalStreamState;
  readonly lastSequence: number;
  readonly bufferedBytes: number;
  readonly maximumBufferedBytes: number;
  readonly reconnectCount: number;
  readonly leaseExpiresAt: string;
  readonly createdAt: string;
  readonly updatedAt: string;
  readonly closedAt: string | null;
  readonly metadata: Readonly<Record<string, unknown>>;
  readonly version: number;
  readonly acknowledgementRevision: number;
  readonly finality: "NONE" | "FINAL_ACKNOWLEDGED" | "UNKNOWN";
}

/** One-time stream registration: session plus its single-use connect token. */
export interface CanonicalStreamRegistration {
  readonly session: CanonicalStreamSession;
  readonly connectionToken: string;
}

/** Ordered frame acknowledgement and backpressure state. */
export interface CanonicalStreamAck {
  readonly acceptedSequence: number;
  readonly bufferedBytes: number;
  readonly backpressured: boolean;
}

export interface SubmitMediaJobRequest {
  readonly requestId: string;
  readonly correlationId: string;
  readonly artifactId: string;
  readonly jobType: CanonicalJobType;
  readonly providerHint?: string;
  readonly parameters?: Readonly<Record<string, unknown>>;
  /** Required by the contract's idempotency declaration. */
  readonly idempotencyKey: string;
}

export interface CancelCanonicalJobRequest {
  readonly requestId: string;
  readonly expectedJobVersion: number;
  readonly reason?: "USER_REQUEST" | "POLICY_CHANGE" | "ADMINISTRATIVE_STOP";
}

export interface CanonicalJobCancellationResponse {
  readonly operationRef: "media.operation-slice.cancel-job";
  readonly requestId: string;
  readonly cancellationRequestId: string;
  readonly state: "CANCEL_REQUESTED" | "ALREADY_TERMINAL" | "UNKNOWN_OUTCOME";
  readonly replayed: boolean;
  readonly observedAt: string;
  readonly jobId: string;
  readonly currentJobState: CanonicalJobStatus;
  readonly currentAttemptStates: readonly ("DISPATCH_INTENT" | "RUNNING" | "COMPLETED" | "FAILED" | "OUTCOME_UNKNOWN")[];
  readonly reconcilePath: string;
  readonly automaticRetryAllowed: false;
  readonly job: CanonicalProcessingJob;
}

export interface OpenMediaStreamRequest {
  readonly correlationId: string;
  readonly streamKind: CanonicalStreamKind;
  readonly providerHint?: string;
  readonly maximumBufferedBytes: number;
  /** ISO-8601 duration, for example PT30S. */
  readonly leaseDuration: string;
  readonly metadata?: Readonly<Record<string, unknown>>;
}

export interface OpenMediaCaptureStreamRequest extends Omit<OpenMediaStreamRequest, "streamKind"> {
  readonly streamKind: "AUDIO" | "VIDEO";
  readonly clockDomainRef?: string | null;
  readonly governanceContext?: {
    readonly consentId?: string;
    readonly purpose: string;
    readonly residency: string;
    readonly allowedRegions: readonly string[];
    readonly externalProcessingAllowed: boolean;
    readonly biometricProcessingAllowed: boolean;
    readonly retentionPolicy: string;
    readonly providerRetentionAllowed?: boolean;
    readonly biometricProcessingBasis?: string;
    readonly classification?: "PUBLIC" | "INTERNAL" | "CONFIDENTIAL" | "RESTRICTED";
    readonly biometricSensitivity?: "NONE" | "DERIVED" | "TEMPLATE";
    readonly automationRisk?: "ASSISTIVE" | "DECISION_SUPPORT" | "CONSEQUENTIAL";
  };
}

const CAPTURE_DISPOSITIONS = [
  "ACCEPTED", "GAP", "DENIED", "REVOKED", "LEASE_EXPIRED", "UNKNOWN", "NOT_ADMITTED",
  "BACKPRESSURED", "OUTCOME_UNKNOWN", "EOS",
] as const;

/** Explicit continuation after losing the response to one capture batch. */
export interface CaptureStreamRecovery {
  /** Connected checkpoint read immediately before the uncertain pull. */
  readonly resumeAfter: CanonicalStreamSession;
  /** The Media sequence sent in that pull, never the provider source cursor. */
  readonly attemptedSequence: number;
}

export interface StreamCaptureBatchResult {
  readonly disposition: typeof CAPTURE_DISPOSITIONS[number];
  readonly acknowledgedFrames: number;
  /** Signed int64 decimal. "-1" means this batch acknowledged no source frame. */
  readonly lastSourceCursor: string;
}

export function parseStreamCaptureBatchResult(input: unknown): StreamCaptureBatchResult {
  const value = asRecord(input, "Capture batch");
  exactFields(value, ["disposition", "acknowledgedFrames", "lastSourceCursor"], [], "Capture batch");
  const { disposition, acknowledgedFrames, lastSourceCursor } = value;
  if (!CAPTURE_DISPOSITIONS.some(candidate => candidate === disposition)
    || typeof acknowledgedFrames !== "number" || !Number.isInteger(acknowledgedFrames)
    || acknowledgedFrames < 0 || acknowledgedFrames > 128
    || typeof lastSourceCursor !== "string" || !/^(?:-1|0|[1-9][0-9]{0,18})$/u.test(lastSourceCursor)
    || BigInt(lastSourceCursor) > 9223372036854775807n
    || (acknowledgedFrames === 0) !== (lastSourceCursor === "-1")
    || BigInt(lastSourceCursor) < BigInt(acknowledgedFrames - 1)
    || (acknowledgedFrames === 0 && (disposition === "ACCEPTED" || disposition === "BACKPRESSURED"))) {
    throw new TypeError("Invalid capture batch disposition, frame count or source cursor.");
  }
  return Object.freeze({
    disposition: disposition as StreamCaptureBatchResult["disposition"], acknowledgedFrames, lastSourceCursor,
  });
}

const JOB_TYPES = new Set(["TRANSCODE", "SPEECH_TO_TEXT", "TEXT_TO_SPEECH", "VISION", "MULTIMODAL"]);
const JOB_STATUSES = new Set(["ACCEPTED", "RUNNING", "OUTCOME_UNKNOWN", "COMPLETED", "FAILED", "CANCELLED"]);
const CANCELLATION_STATES = new Set(["CANCEL_REQUESTED", "ALREADY_TERMINAL", "UNKNOWN_OUTCOME"]);
const CANCELLATION_REASONS = new Set(["USER_REQUEST", "POLICY_CHANGE", "ADMINISTRATIVE_STOP"]);
const CANCELLATION_ATTEMPT_STATES = new Set(["DISPATCH_INTENT", "RUNNING", "COMPLETED", "FAILED", "OUTCOME_UNKNOWN"]);
const STREAM_KINDS = new Set(["AUDIO", "VIDEO", "MULTIMODAL"]);
const STREAM_STATES = new Set(["OPEN", "CONNECTED", "DEGRADED", "DRAINING", "CLOSED", "FAILED"]);
const FINALITIES = new Set(["NONE", "FINAL_ACKNOWLEDGED", "UNKNOWN"]);
const ARTIFACT_CLASSIFICATIONS = new Set(["PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"]);
const LIFECYCLE_EVENT_TYPES = new Set([
  "media.upload.started", "media.artifact.completed", "media.job.accepted", "media.job.cancelled",
  "media.job.cancel_requested", "media.stream.opened", "media.stream.closed",
  "media.job.completed", "media.job.failed",
]);
const LIFECYCLE_AGGREGATES: Readonly<Record<string, string>> = Object.freeze({
  "media.upload.started": "upload", "media.artifact.completed": "artifact",
  "media.job.accepted": "job", "media.job.cancelled": "job", "media.job.cancel_requested": "job",
  "media.stream.opened": "stream", "media.stream.closed": "stream",
  "media.job.completed": "job", "media.job.failed": "job",
});

/** Only explicit no-effect client statuses and idempotency conflicts are definitive. */
function isDefinitiveClientRejection(failure: unknown): failure is MediaClientError {
  return failure instanceof MediaClientError
    && ([400, 401, 403].includes(failure.statusCode ?? 0)
      || failure.statusCode === 404 && failure.detail.code === "JOB_NOT_FOUND"
      || failure.statusCode === 409 && ["IDEMPOTENCY_CONFLICT", "VERSION_CONFLICT"].includes(failure.detail.code));
}

const STREAM_SESSION_FIELDS = new Set([
  "tenantId", "sessionId", "principalId", "streamKind", "providerId", "state",
  "lastSequence", "bufferedBytes", "maximumBufferedBytes", "reconnectCount",
  "leaseExpiresAt", "createdAt", "updatedAt", "closedAt", "metadata", "version",
  "acknowledgementRevision", "finality",
]);

const PROCESSING_JOB_FIELDS = new Set([
  "jobId", "requestId", "tenantId", "principalId", "artifactId", "jobType",
  "providerId", "status", "createdAt", "startedAt", "completedAt", "result",
  "failureCode", "version", "expectedArtifactVersion", "requestFingerprint",
]);

function requiredText(value: Record<string, unknown>, key: string, dto: string): string {
  const field = value[key];
  if (typeof field !== "string" || field.trim().length === 0) {
    throw new TypeError(`${dto} ${key} must be a non-empty string.`);
  }
  return field;
}

function nullableText(value: Record<string, unknown>, key: string, dto: string): string | null {
  const field = value[key];
  if (field === null) return null;
  if (typeof field !== "string") {
    throw new TypeError(`${dto} ${key} must be a string or null.`);
  }
  return field;
}

function parseCanonicalMediaArtifact(input: unknown): CanonicalMediaArtifact {
  const value = asRecord(input, "Canonical Media artifact");
  const classification = requiredText(value, "classification", "Canonical Media artifact");
  if (!ARTIFACT_CLASSIFICATIONS.has(classification)) {
    throw new TypeError("Canonical Media artifact classification is outside the runtime enum.");
  }
  const sizeBytes = value.sizeBytes;
  if (typeof sizeBytes !== "number" || !Number.isSafeInteger(sizeBytes)
      || sizeBytes < 1 || sizeBytes > MAX_CANONICAL_ARTIFACT_SIZE_BYTES) {
    throw new TypeError("Canonical Media artifact sizeBytes must be a positive bounded integer.");
  }
  const metadata = requiredObject(value, "metadata", "Canonical Media artifact");
  if (Object.keys(metadata).length > 64) throw new TypeError("Canonical Media artifact metadata exceeds the runtime bound.");
  const sha256 = requiredText(value, "sha256", "Canonical Media artifact");
  if (!/^[0-9a-fA-F]{64}$/u.test(sha256)) throw new TypeError("Canonical Media artifact sha256 must be a full digest.");
  return {
    tenantId: requiredText(value, "tenantId", "Canonical Media artifact"),
    principalId: requiredText(value, "principalId", "Canonical Media artifact"),
    artifactId: requiredText(value, "artifactId", "Canonical Media artifact"),
    fileName: requiredText(value, "fileName", "Canonical Media artifact"),
    contentType: requiredText(value, "contentType", "Canonical Media artifact"),
    sizeBytes,
    sha256,
    objectReference: requiredText(value, "objectReference", "Canonical Media artifact"),
    classification: classification as CanonicalMediaArtifact["classification"],
    createdAt: requiredDateTime(value.createdAt, "createdAt"),
    expiresAt: requiredDateTime(value.expiresAt, "expiresAt"),
    metadata,
  };
}

function requiredDateTime(value: unknown, label: string, dto = "Canonical Media job"): string {
  const match = typeof value === "string"
    ? /^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?([Zz]|[+-]\d{2}:\d{2})$/u.exec(value)
    : null;
  if (!match) throw new TypeError(`${dto} ${label} must be an RFC 3339 date-time.`);
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = Number(match[6]);
  const offset = match[8]!;
  const leapYear = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
  const daysPerMonth = [31, leapYear ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
  const offsetHour = offset === "Z" ? 0 : Number(offset.slice(1, 3));
  const offsetMinute = offset === "Z" ? 0 : Number(offset.slice(4, 6));
  if (month < 1 || month > 12 || day < 1 || day > (daysPerMonth[month - 1] ?? 0)
    || hour > 23 || minute > 59 || second > 60
    || offsetHour > 23 || offsetMinute > 59) {
    throw new TypeError(`${dto} ${label} must be an RFC 3339 date-time.`);
  }
  if (second === 60) {
    // RFC 3339 leap seconds occur at the end of a UTC month. Convert the
    // represented local second (using :59 as the preceding instant) by its
    // numeric offset, then verify it is 23:59:59 on that month's final day.
    // Whether a leap second was actually announced for a particular future
    // month is deliberately not inferred by this syntax-only DTO parser.
    const localSecond = new Date(0);
    localSecond.setUTCFullYear(year, month - 1, day);
    localSecond.setUTCHours(hour, minute, 59, 0);
    const offsetSign = offset[0] === "-" ? -1 : 1;
    const offsetMinutes = offset.toUpperCase() === "Z"
      ? 0
      : offsetSign * (offsetHour * 60 + offsetMinute);
    localSecond.setTime(localSecond.getTime() - offsetMinutes * 60_000);
    const utcMonth = localSecond.getUTCMonth();
    const utcYear = localSecond.getUTCFullYear();
    const utcLeapYear = utcYear % 4 === 0 && (utcYear % 100 !== 0 || utcYear % 400 === 0);
    const utcDaysPerMonth = [31, utcLeapYear ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    if (localSecond.getUTCHours() !== 23 || localSecond.getUTCMinutes() !== 59
      || localSecond.getUTCSeconds() !== 59
      || localSecond.getUTCDate() !== utcDaysPerMonth[utcMonth]) {
      throw new TypeError(`${dto} ${label} must be an RFC 3339 date-time.`);
    }
  }
  return value as string;
}

function nullableDateTime(value: Record<string, unknown>, key: string): string | null {
  const field = value[key];
  return field === null ? null : requiredDateTime(field, key);
}

function requiredInt(value: Record<string, unknown>, key: string, min: number, dto: string, max?: number): number {
  const field = value[key];
  if (typeof field !== "number" || !Number.isSafeInteger(field) || field < min
    || (max !== undefined && field > max)) {
    throw new TypeError(`${dto} ${key} must be a bounded safe integer.`);
  }
  return field;
}

function requiredObject(value: Record<string, unknown>, key: string, dto: string): Readonly<Record<string, unknown>> {
  const field = value[key];
  if (!field || typeof field !== "object" || Array.isArray(field)) {
    throw new TypeError(`${dto} ${key} must be an object.`);
  }
  return field as Readonly<Record<string, unknown>>;
}

function asRecord(input: unknown, dto: string): Record<string, unknown> {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    throw new TypeError(`${dto} must be an object.`);
  }
  return input as Record<string, unknown>;
}

const R1_ALIAS = /^r1_[0-9a-f]{64}$/u;
const MEDIA_ARTIFACT_VERSION_REF = /^media-artifact-version:v1:[A-Za-z0-9_-]+:[A-Za-z0-9_-]+$/u;
const TRANSCODE_NO_PACKAGE_REF = /^media-transcode-no-package:v1:media-attempt-v1:[0-9a-f]{64}$/u;
function exactFields(value: Record<string, unknown>, required: readonly string[], optional: readonly string[], dto: string): void {
  const allowed = new Set([...required, ...optional]);
  if (required.some((key) => !Object.hasOwn(value, key)) || Object.keys(value).some((key) => !allowed.has(key))) {
    throw new TypeError(`${dto} fields do not match the strict contract.`);
  }
}

export function parseCanonicalNativeLifecycleFeedRecord(input: unknown): CanonicalNativeLifecycleFeedRecord {
  const value = asRecord(input, "Native Media lifecycle record");
  exactFields(value, ["recordVersion", "event", "data"], [], "Native Media lifecycle record");
  if (value.recordVersion !== 1) throw new TypeError("Native Media lifecycle recordVersion must be 1.");
  const rawEvent = asRecord(value.event, "Public Media lifecycle event");
  const eventFields = ["schemaVersion", "eventRef", "eventType", "tenantRef", "principalRef", "correlationRef",
    "causationRef", "aggregateType", "aggregateRef", "aggregateVersion", "classification", "occurredAt",
    "appendFinality", "terminalReadbackRequired"];
  exactFields(rawEvent, eventFields, [], "Public Media lifecycle event");
  const eventType = requiredText(rawEvent, "eventType", "Public Media lifecycle event");
  const aggregateType = requiredText(rawEvent, "aggregateType", "Public Media lifecycle event");
  if (rawEvent.schemaVersion !== "1.0.0" || !LIFECYCLE_EVENT_TYPES.has(eventType)
    || LIFECYCLE_AGGREGATES[eventType] !== aggregateType
    || !R1_ALIAS.test(requiredText(rawEvent, "eventRef", "Public Media lifecycle event"))
    || !R1_ALIAS.test(requiredText(rawEvent, "tenantRef", "Public Media lifecycle event"))
    || !R1_ALIAS.test(requiredText(rawEvent, "principalRef", "Public Media lifecycle event"))
    || !R1_ALIAS.test(requiredText(rawEvent, "correlationRef", "Public Media lifecycle event"))
    || !R1_ALIAS.test(requiredText(rawEvent, "aggregateRef", "Public Media lifecycle event"))
    || !(rawEvent.causationRef === "" || typeof rawEvent.causationRef === "string" && R1_ALIAS.test(rawEvent.causationRef))
    || !ARTIFACT_CLASSIFICATIONS.has(String(rawEvent.classification))
    || rawEvent.appendFinality !== "NON_FINAL_APPEND"
    || rawEvent.terminalReadbackRequired !== ["media.job.cancelled", "media.job.completed", "media.job.failed"].includes(eventType)) {
    throw new TypeError("Public Media lifecycle event is outside its unchanged v1 envelope.");
  }
  const event = {
    schemaVersion: "1.0.0",
    eventRef: rawEvent.eventRef as string,
    eventType: eventType as CanonicalLifecycleEventType,
    tenantRef: rawEvent.tenantRef as string,
    principalRef: rawEvent.principalRef as string,
    correlationRef: rawEvent.correlationRef as string,
    causationRef: rawEvent.causationRef as string,
    aggregateType: aggregateType as CanonicalPublicLifecycleEvent["aggregateType"],
    aggregateRef: rawEvent.aggregateRef as string,
    aggregateVersion: requiredInt(rawEvent, "aggregateVersion", 1, "Public Media lifecycle event"),
    classification: rawEvent.classification as CanonicalPublicLifecycleEvent["classification"],
    occurredAt: requiredDateTime(rawEvent.occurredAt, "occurredAt"),
    appendFinality: "NON_FINAL_APPEND",
    terminalReadbackRequired: rawEvent.terminalReadbackRequired as boolean,
  } as unknown as CanonicalPublicLifecycleEvent;
  const data = asRecord(value.data, "Native Media lifecycle data");
  const aliasField = eventType === "media.upload.started" ? "uploadId"
    : eventType === "media.artifact.completed" ? "artifactId"
      : eventType === "media.stream.opened" || eventType === "media.stream.closed" ? "streamSessionId" : "jobId";
  if (data[aliasField] !== event.aggregateRef) throw new TypeError("Lifecycle data must reuse the public aggregate alias.");
  const assertAlias = (field: string) => {
    if (typeof data[field] !== "string" || !R1_ALIAS.test(data[field] as string)) {
      throw new TypeError(`Lifecycle ${field} must be a purpose-separated r1 alias.`);
    }
  };
  const assertByteLength = (field: string) => {
    const bytes = data[field];
    if (typeof bytes !== "number" || !Number.isSafeInteger(bytes) || bytes < 0 || bytes > 2_147_483_648) {
      throw new TypeError(`Lifecycle ${field} must satisfy the P1 two-GiB bound.`);
    }
  };
  if (eventType === "media.upload.started") {
    exactFields(data, ["uploadId", "expectedByteLength"], ["declaredMediaType"], "Upload-started data");
    assertAlias("uploadId"); assertByteLength("expectedByteLength");
    if (data.declaredMediaType !== undefined && (typeof data.declaredMediaType !== "string"
      || !/^[A-Za-z0-9!#$&^_.+-]+\/[A-Za-z0-9!#$&^_.+-]+$/u.test(data.declaredMediaType))) {
      throw new TypeError("Lifecycle declaredMediaType must be an IANA media type token.");
    }
  } else if (eventType === "media.artifact.completed") {
    exactFields(data, ["artifactId", "artifactVersionId", "byteLength"], [], "Artifact-completed data");
    assertAlias("artifactId"); assertAlias("artifactVersionId"); assertByteLength("byteLength");
  } else if (eventType === "media.job.accepted") {
    exactFields(data, ["jobId", "operationRef", "admissionState"], [], "Job-accepted data");
    assertAlias("jobId");
    if (data.operationRef !== "media.operation-slice.submit-job" || data.admissionState !== "ACCEPTED") {
      throw new TypeError("Job-accepted data does not match the canonical operation.");
    }
  } else if (eventType === "media.job.cancelled") {
    exactFields(data, ["jobId", "cancellationDisposition"], ["attemptId"], "Job-cancelled data");
    assertAlias("jobId");
    if (data.attemptId !== undefined) assertAlias("attemptId");
    if (data.cancellationDisposition !== "CONFIRMED_CANCELLED") throw new TypeError("Invalid cancellation disposition.");
  } else if (eventType === "media.job.cancel_requested") {
    exactFields(data, ["jobId", "cancellationRequestId", "cancellationDisposition"], [], "Cancel-requested data");
    assertAlias("jobId"); assertAlias("cancellationRequestId");
    if (data.cancellationDisposition !== "REQUESTED_NOT_FINAL") throw new TypeError("Invalid cancellation disposition.");
  } else if (eventType === "media.stream.opened") {
    exactFields(data, ["streamSessionId", "streamKind", "streamState"], [], "Stream-opened data");
    assertAlias("streamSessionId");
    if (!STREAM_KINDS.has(String(data.streamKind)) || data.streamState !== "OPEN") throw new TypeError("Invalid stream-opened data.");
  } else if (eventType === "media.stream.closed") {
    exactFields(data, ["streamSessionId", "lastAcceptedSequence", "streamState"], [], "Stream-closed data");
    assertAlias("streamSessionId");
    if (typeof data.lastAcceptedSequence !== "number" || !Number.isSafeInteger(data.lastAcceptedSequence)
      || data.lastAcceptedSequence < -1 || data.streamState !== "CLOSED") throw new TypeError("Invalid stream-closed data.");
  } else if (eventType === "media.job.completed") {
    exactFields(data, ["jobId", "attemptId", "jobState", "outputVersionRefs"], ["transcodeResult"], "Job-completed data");
    assertAlias("jobId"); assertAlias("attemptId");
    if (data.jobState !== "COMPLETED" || !Array.isArray(data.outputVersionRefs)
      || data.outputVersionRefs.length > 64
      || data.outputVersionRefs.some((item) => typeof item !== "string" || !R1_ALIAS.test(item))
      || new Set(data.outputVersionRefs).size !== data.outputVersionRefs.length) {
      throw new TypeError("Invalid job-completed data.");
    }
    if (data.transcodeResult !== undefined) {
      const transcodeResult = parseTranscodeResult(data.transcodeResult, true);
      if (transcodeResult.artifactType === "DELIVERY_PACKAGE"
        && (data.outputVersionRefs.length !== 1
          || transcodeResult.result.artifactVersionRef !== data.outputVersionRefs[0])) {
        throw new TypeError("DELIVERY_PACKAGE result must match its one public output reference.");
      }
      if (transcodeResult.artifactType === "EXPLICIT_DELIVERY_OUTCOME" && data.outputVersionRefs.length !== 0) {
        throw new TypeError("EXPLICIT_DELIVERY_OUTCOME requires an empty public artifact manifest.");
      }
    }
  } else {
    exactFields(data, ["jobId", "jobState", "failureCode"], ["attemptId"], "Job-failed data");
    assertAlias("jobId");
    if (data.attemptId !== undefined) assertAlias("attemptId");
    if (data.jobState !== "FAILED" || typeof data.failureCode !== "string"
      || !/^[A-Z][A-Z0-9_]{0,127}$/u.test(data.failureCode)) throw new TypeError("Invalid job-failed data.");
  }
  return { recordVersion: 1, event, data: Object.freeze({ ...data }) } as unknown as CanonicalNativeLifecycleFeedRecord;
}

function parseCanonicalLifecycleEventPage(input: unknown, limit: number, requestedCursor: string): CanonicalLifecycleEventPage {
  const value = asRecord(input, "Media lifecycle event page");
  exactFields(value, ["authorityRef", "records", "checkpointVersion"], ["nextCursor", "deliveryReceipt"], "Media lifecycle event page");
  if (!Array.isArray(value.records) || value.records.length > limit) throw new TypeError("Media lifecycle records exceed the requested limit.");
  const records = value.records.map(parseCanonicalNativeLifecycleFeedRecord);
  const nextCursor = value.nextCursor === undefined ? undefined : requiredBoundedText(value, "nextCursor", "Media lifecycle event page", 16384);
  const deliveryReceipt = value.deliveryReceipt === undefined ? undefined : requiredBoundedText(value, "deliveryReceipt", "Media lifecycle event page", 16384);
  if (records.length === 0 ? nextCursor !== undefined || deliveryReceipt !== undefined : !deliveryReceipt) {
    throw new TypeError("Media lifecycle page token presence does not match its records.");
  }
  if (nextCursor !== undefined && nextCursor === requestedCursor) {
    throw new TypeError("Media lifecycle page does not provide a valid forward continuation.");
  }
  if (new Set(records.map((record) => record.event.eventRef)).size !== records.length) {
    throw new TypeError("Media lifecycle page contains duplicate event identities.");
  }
  const tenantRef = records[0]?.event.tenantRef;
  if (records.some((record) => record.event.tenantRef !== tenantRef)) {
    throw new TypeError("Media lifecycle page contains records from different tenants.");
  }
  return {
    authorityRef: requiredText(value, "authorityRef", "Media lifecycle event page"),
    records,
    checkpointVersion: requiredInt(value, "checkpointVersion", 0, "Media lifecycle event page"),
    ...(nextCursor === undefined ? {} : { nextCursor }),
    ...(deliveryReceipt === undefined ? {} : { deliveryReceipt }),
  };
}

function parseCanonicalLifecycleCheckpoint(input: unknown): CanonicalLifecycleCheckpoint {
  const value = asRecord(input, "Media lifecycle checkpoint");
  exactFields(value, ["authorityRef", "consumerGroup", "version", "nativePosition"], ["cursor"], "Media lifecycle checkpoint");
  if (value.consumerGroup !== "media.lifecycle.v1") throw new TypeError("Media lifecycle consumerGroup is fixed.");
  const version = requiredInt(value, "version", 0, "Media lifecycle checkpoint");
  const nativePosition = requiredInt(value, "nativePosition", 0, "Media lifecycle checkpoint");
  const cursor = value.cursor === undefined ? undefined : requiredBoundedText(value, "cursor", "Media lifecycle checkpoint", 16384);
  if ((nativePosition === 0) !== (cursor === undefined) || (nativePosition === 0) !== (version === 0)) {
    throw new TypeError("Media lifecycle checkpoint cursor and initial position do not match.");
  }
  return { authorityRef: requiredText(value, "authorityRef", "Media lifecycle checkpoint"),
    consumerGroup: "media.lifecycle.v1", version, nativePosition, ...(cursor === undefined ? {} : { cursor }) };
}

function parseCanonicalLifecycleJobReadback(input: unknown): CanonicalLifecycleJobReadback {
  const value = asRecord(input, "Media lifecycle job readback");
  exactFields(value, ["authorityRef", "aggregateRef", "jobState", "aggregateVersion", "terminal"], ["transcodeResult"], "Media lifecycle job readback");
  const state = requiredText(value, "jobState", "Media lifecycle job readback");
  if (!R1_ALIAS.test(requiredText(value, "aggregateRef", "Media lifecycle job readback"))
    || !["COMPLETED", "FAILED", "CANCELLED"].includes(state) || value.terminal !== true) {
    throw new TypeError("Media lifecycle job readback is not canonical terminal state.");
  }
  const transcodeResult = value.transcodeResult === undefined
    ? undefined : parseTranscodeResult(value.transcodeResult, false);
  if (transcodeResult !== undefined && state !== "COMPLETED") {
    throw new TypeError("Media transcode result is only valid on a completed job readback.");
  }
  return { authorityRef: requiredText(value, "authorityRef", "Media lifecycle job readback"),
    aggregateRef: value.aggregateRef as MediaLifecycleAlias, jobState: state as CanonicalLifecycleJobReadback["jobState"],
    aggregateVersion: requiredInt(value, "aggregateVersion", 1, "Media lifecycle job readback"), terminal: true,
    ...(transcodeResult === undefined ? {} : { transcodeResult }) };
}

function parseTranscodeResult(input: unknown, publicAlias: boolean): CanonicalTranscodeResult {
  const value = asRecord(input, "Media transcode result");
  exactFields(value, ["operationRef", "artifactType", "result"], [], "Media transcode result");
  if (value.operationRef !== "media.deliver.transcode") throw new TypeError("Media transcode result operationRef is invalid.");
  const result = asRecord(value.result, "Media transcode result variant");
  if (value.artifactType === "DELIVERY_PACKAGE") {
    exactFields(result, ["kind", "artifactVersionRef"], [], "DELIVERY_PACKAGE result");
    const artifactVersionRef = requiredBoundedText(result, "artifactVersionRef", "DELIVERY_PACKAGE result", 384);
    if (result.kind !== "DELIVERY_PACKAGE"
      || !(publicAlias ? R1_ALIAS.test(artifactVersionRef) : MEDIA_ARTIFACT_VERSION_REF.test(artifactVersionRef))) {
      throw new TypeError("DELIVERY_PACKAGE result reference is invalid.");
    }
    return { operationRef: "media.deliver.transcode", artifactType: "DELIVERY_PACKAGE",
      result: { kind: "DELIVERY_PACKAGE", artifactVersionRef } };
  }
  if (value.artifactType === "EXPLICIT_DELIVERY_OUTCOME") {
    exactFields(result, ["kind", "reference", "disposition"], [], "EXPLICIT_DELIVERY_OUTCOME result");
    const reference = requiredBoundedText(result, "reference", "EXPLICIT_DELIVERY_OUTCOME result", 384);
    if (result.kind !== "EXPLICIT_DELIVERY_OUTCOME" || result.disposition !== "NO_RECONSTRUCTION_OR_INFERENCE"
      || !(publicAlias ? R1_ALIAS.test(reference) : TRANSCODE_NO_PACKAGE_REF.test(reference))) {
      throw new TypeError("EXPLICIT_DELIVERY_OUTCOME result is invalid.");
    }
    return { operationRef: "media.deliver.transcode", artifactType: "EXPLICIT_DELIVERY_OUTCOME",
      result: { kind: "EXPLICIT_DELIVERY_OUTCOME", reference, disposition: "NO_RECONSTRUCTION_OR_INFERENCE" } };
  }
  throw new TypeError("Media transcode result artifactType is not registered.");
}

function requiredBoundedText(
  value: Record<string, unknown>,
  key: string,
  dto: string,
  maximumLength: number,
): string {
  const field = requiredText(value, key, dto);
  if (field.length > maximumLength) {
    throw new TypeError(`${dto} ${key} exceeds the ${maximumLength}-character contract bound.`);
  }
  return field;
}

function requiredOpaqueToken(value: unknown, name: string): string {
  if (typeof value !== "string" || value.length < 1 || value.length > 16_384
    || !/^[\x21-\x7e]+$/u.test(value)) {
    throw new Error(`${name} must be a bounded visible-ASCII opaque token.`);
  }
  return value;
}

function parseCanonicalJobListItem(
  input: unknown,
  tenantId: string,
  principalId: string,
): CanonicalJobListItem {
  const value = asRecord(input, "Canonical Media job-list item");
  const observedTenantId = requiredText(value, "tenantId", "Canonical Media job-list item");
  const observedPrincipalId = requiredText(value, "principalId", "Canonical Media job-list item");
  if (observedTenantId !== tenantId || observedPrincipalId !== principalId) {
    throw new TypeError("Canonical Media job-list response is outside the caller's tenant and principal scope.");
  }

  const status = requiredBoundedText(value, "status", "Canonical Media job-list item", 32);
  if (!JOB_STATUSES.has(status)) {
    throw new TypeError("Canonical Media job-list item status is outside the runtime enum.");
  }
  return {
    jobId: requiredBoundedText(value, "jobId", "Canonical Media job-list item", 128),
    requestId: requiredBoundedText(value, "requestId", "Canonical Media job-list item", 128),
    status: status as CanonicalJobStatus,
    createdAt: requiredDateTime(value.createdAt, "createdAt"),
    version: requiredInt(value, "version", 1, "Canonical Media job-list item", Number.MAX_SAFE_INTEGER),
  };
}

function parseCanonicalJobListResult(
  input: unknown,
  tenantId: string,
  principalId: string,
  limit: number,
): CanonicalJobListResult {
  const value = asRecord(input, "Canonical Media job list");
  const resultFields = new Set(["jobs", "observedAt", "readVersion"]);
  if (Object.keys(value).some((key) => !resultFields.has(key))
    || [...resultFields].some((key) => !Object.hasOwn(value, key))) {
    throw new TypeError("Canonical Media job-list result fields do not match the PDP-1 contract.");
  }
  if (!Array.isArray(value.jobs) || value.jobs.length > 1000 || value.jobs.length > limit) {
    throw new TypeError("Canonical Media job-list result jobs must fit the requested bounded limit.");
  }

  // Validate every raw row's host scope before dropping transport-only fields.
  const jobs = value.jobs.map((job) => parseCanonicalJobListItem(job, tenantId, principalId));
  const observedAt = requiredDateTime(value.observedAt, "observedAt");
  const readVersion = requiredBoundedText(value, "readVersion", "Canonical Media job list", 256);
  return { jobs, observedAt, readVersion };
}

const PROJECT_LIST_OPERATION_REF = "media.operation-slice.list-projects" as const;
const PROJECT_LIST_OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]*$/u;
const PROJECT_LIST_HEAD_REVISION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]*$/u;
const PROJECT_LIST_REASONS = new Set([
  "AUTHORITY_UNAVAILABLE", "SNAPSHOT_UNAVAILABLE", "PAGE_TOKEN_INVALID", "QUERY_UNAVAILABLE",
]);

function projectListOpaqueId(value: unknown, label: string, maximumLength: number): string {
  if (typeof value !== "string" || value.length < 1 || value.length > maximumLength
    || !PROJECT_LIST_OPAQUE_ID.test(value)) {
    throw new TypeError(`PDP-1 project-list ${label} must be a bounded opaque identifier.`);
  }
  return value;
}

function parseCanonicalProjectListRecord(input: unknown, workspaceId: string): CanonicalProjectListRecord {
  const value = asRecord(input, "PDP-1 project-list record");
  exactFields(value, ["projectId", "workspaceId", "title", "projectState", "headRevisionId"], [],
    "PDP-1 project-list record");
  const recordWorkspaceId = projectListOpaqueId(value.workspaceId, "record workspaceId", 128);
  if (recordWorkspaceId !== workspaceId) {
    throw new TypeError("PDP-1 project-list record is outside the requested workspace.");
  }
  const headRevisionId = value.headRevisionId;
  if (typeof headRevisionId !== "string" || headRevisionId.length < 1 || headRevisionId.length > 128
    || !PROJECT_LIST_HEAD_REVISION_ID.test(headRevisionId)) {
    throw new TypeError("PDP-1 project-list record headRevisionId must be a bounded opaque version identifier.");
  }
  return {
    projectId: projectListOpaqueId(value.projectId, "record projectId", 128),
    workspaceId: recordWorkspaceId,
    title: requiredBoundedText(value, "title", "PDP-1 project-list record", 255),
    projectState: requiredBoundedText(value, "projectState", "PDP-1 project-list record", 64),
    headRevisionId,
  };
}

function parseCanonicalProjectListResult(
  input: unknown,
  expected: { readonly tenantId: string; readonly workspaceId: string; readonly principalId?: string },
  status: number,
): CanonicalProjectListResult {
  if (status !== 200) {
    throw new TypeError("PDP-1 project-list response must use HTTP 200 for its typed observation.");
  }
  const value = asRecord(input, "PDP-1 project-list result");
  if (value.operationRef !== PROJECT_LIST_OPERATION_REF) {
    throw new TypeError("PDP-1 project-list result operationRef does not match the source contract.");
  }
  if (value.outcome === "UNKNOWN_OBSERVATION") {
    exactFields(value, ["operationRef", "outcome", "reason"], [], "PDP-1 unknown project-list result");
    if (typeof value.reason !== "string" || !PROJECT_LIST_REASONS.has(value.reason)) {
      throw new TypeError("PDP-1 project-list unknown reason is outside the source enum.");
    }
    return {
      operationRef: PROJECT_LIST_OPERATION_REF,
      outcome: "UNKNOWN_OBSERVATION",
      reason: value.reason as CanonicalProjectListUnknown["reason"],
    };
  }
  if (value.outcome !== "OBSERVED") {
    throw new TypeError("PDP-1 project-list result outcome is outside the source contract.");
  }

  exactFields(value, [
    "operationRef", "outcome", "tenantId", "principalId", "workspaceId", "queryFingerprint",
    "snapshotRef", "observedAt", "records", "nextPageToken",
  ], [], "PDP-1 observed project-list result");
  const tenantId = projectListOpaqueId(value.tenantId, "tenantId", 128);
  const principalId = projectListOpaqueId(value.principalId, "principalId", 128);
  const workspaceId = projectListOpaqueId(value.workspaceId, "workspaceId", 128);
  if (tenantId !== expected.tenantId || workspaceId !== expected.workspaceId
    || (expected.principalId !== undefined && principalId !== expected.principalId)) {
    throw new TypeError("PDP-1 project-list result is outside the caller's tenant, principal, or requested workspace scope.");
  }
  const queryFingerprint = requiredText(value, "queryFingerprint", "PDP-1 project-list result");
  if (!/^sha256:[a-f0-9]{64}$/u.test(queryFingerprint)) {
    throw new TypeError("PDP-1 project-list queryFingerprint must be sha256:<hex>.");
  }
  const snapshotRef = projectListOpaqueId(value.snapshotRef, "snapshotRef", 256);
  const observedAt = requiredDateTime(value.observedAt, "observedAt", "PDP-1 project-list result");
  if (!Array.isArray(value.records) || value.records.length > 1000) {
    throw new TypeError("PDP-1 project-list records must fit the bounded source result.");
  }
  const records = value.records.map((record) => parseCanonicalProjectListRecord(record, workspaceId));
  const rawNextPageToken = value.nextPageToken;
  if (rawNextPageToken !== null && (typeof rawNextPageToken !== "string" || rawNextPageToken.length > 2048
    || rawNextPageToken.length < 1 || !PROJECT_LIST_OPAQUE_ID.test(rawNextPageToken))) {
    throw new TypeError("PDP-1 project-list nextPageToken must be null or a bounded opaque cursor.");
  }
  return {
    operationRef: PROJECT_LIST_OPERATION_REF,
    outcome: "OBSERVED",
    tenantId,
    principalId,
    workspaceId,
    queryFingerprint,
    snapshotRef,
    observedAt,
    records,
    nextPageToken: rawNextPageToken,
  };
}

/** Runtime ProcessingJob: required fields exact, unknown properties tolerated. */
export function parseCanonicalProcessingJob(input: unknown): CanonicalProcessingJob {
  const value = asRecord(input, "Canonical Media job");
  for (const key of PROCESSING_JOB_FIELDS) {
    if (!Object.hasOwn(value, key)) {
      throw new TypeError(`Canonical Media job is missing required field ${key}.`);
    }
  }
  const jobType = requiredText(value, "jobType", "Canonical Media job");
  if (!JOB_TYPES.has(jobType)) throw new TypeError("Canonical Media job jobType is outside the runtime enum.");
  const status = requiredText(value, "status", "Canonical Media job");
  if (!JOB_STATUSES.has(status)) throw new TypeError("Canonical Media job status is outside the runtime enum.");
  const requestFingerprint = value.requestFingerprint;
  if (typeof requestFingerprint !== "string"
    || !/^(|sha256:[0-9a-f]{64})$/u.test(requestFingerprint)) {
    throw new TypeError("Canonical Media job requestFingerprint must be empty or sha256:<hex>.");
  }
  const expectedArtifactVersion = value.expectedArtifactVersion;
  if (typeof expectedArtifactVersion !== "string"
    || (expectedArtifactVersion !== "" && !/^sha256:[0-9a-f]{64}$/u.test(expectedArtifactVersion))) {
    throw new TypeError("Canonical Media job expectedArtifactVersion must be empty or sha256:<hex>.");
  }
  return {
    jobId: requiredText(value, "jobId", "Canonical Media job"),
    requestId: requiredText(value, "requestId", "Canonical Media job"),
    tenantId: requiredText(value, "tenantId", "Canonical Media job"),
    principalId: requiredText(value, "principalId", "Canonical Media job"),
    artifactId: requiredText(value, "artifactId", "Canonical Media job"),
    jobType: jobType as CanonicalJobType,
    providerId: nullableText(value, "providerId", "Canonical Media job"),
    status: status as CanonicalJobStatus,
    createdAt: requiredDateTime(value.createdAt, "createdAt"),
    startedAt: nullableDateTime(value, "startedAt"),
    completedAt: nullableDateTime(value, "completedAt"),
    result: requiredObject(value, "result", "Canonical Media job"),
    failureCode: nullableText(value, "failureCode", "Canonical Media job"),
    version: requiredInt(value, "version", 1, "Canonical Media job"),
    expectedArtifactVersion,
    requestFingerprint,
  };
}

const INSPECT_JOB_OPERATION = "media.operation-slice.inspect-job" as const;
const J18_MULTITRACK_RESULT_SCHEMA = "media.render-result-contract.j18-multitrack-master.v1" as const;
const J18_MULTITRACK_PROFILE_REF = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
const J18_MULTITRACK_PROFILE_VERSION = "1";
const J18_MULTITRACK_PURPOSE = "media.recording.render";
const J18_MULTITRACK_PURPOSE_REF = "purpose-render";
const INSPECT_JOB_READ_AUTHORITY_REF = ".product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead";
const INSPECT_EFFECT_FINALITIES = new Set([
  "NOT_TERMINAL", "EFFECT_MAY_BE_ACTIVE", "OUTCOME_UNKNOWN", "OUTPUT_REGISTRATION_UNVERIFIED",
  "PUBLISHED", "CONTINUATION_FINALITY_UNVERIFIED", "CANCELLATION_EFFECTS_UNFENCED",
]);
const INSPECT_EXACT_CANONICAL_STATE = ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/COMPLETED";
const INSPECT_UNKNOWN_CANONICAL_STATE = ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/OUTCOME_UNKNOWN";
type InspectExpectedObservation = {
  readonly effectFinality: CanonicalReadEffectFinality;
  readonly disposition: "EXACT_CANONICAL_STATE" | "NOT_MAPPED_RUNTIME_ONLY";
  readonly reason: string;
  readonly canonicalStateRef?: string;
};
const INSPECT_STATUS_OBSERVATIONS: Record<Exclude<CanonicalJobStatus, "COMPLETED">, InspectExpectedObservation> = {
  ACCEPTED: {
    effectFinality: "NOT_TERMINAL", disposition: "NOT_MAPPED_RUNTIME_ONLY",
    reason: "OpenAPI and runtime contracts state ACCEPTED does not establish durable queueing; PDP-1 QUEUED requires durable registration and no executing attempt.",
  },
  RUNNING: {
    effectFinality: "EFFECT_MAY_BE_ACTIVE", disposition: "NOT_MAPPED_RUNTIME_ONLY",
    reason: "The stored status has no fenced current attempt or admitted-stage evidence; PDP-1 RUNNING requires a current fenced attempt executing an admitted stage.",
  },
  OUTCOME_UNKNOWN: {
    effectFinality: "OUTCOME_UNKNOWN", disposition: "EXACT_CANONICAL_STATE",
    canonicalStateRef: INSPECT_UNKNOWN_CANONICAL_STATE,
    reason: "Both source and PDP-1 explicitly preserve uncertainty that an external effect may have occurred without a known result; this does not establish completion, failure, replay safety, or provider reconciliation.",
  },
  FAILED: {
    effectFinality: "CONTINUATION_FINALITY_UNVERIFIED", disposition: "NOT_MAPPED_RUNTIME_ONLY",
    reason: "The stored response does not establish that no eligible continuation remains or that failure truth is persisted as required by PDP-1 FAILED.",
  },
  CANCELLED: {
    effectFinality: "CANCELLATION_EFFECTS_UNFENCED", disposition: "NOT_MAPPED_RUNTIME_ONLY",
    reason: "The stored response does not establish cancellation finality for every effect that could still mutate the job, as required by PDP-1 CANCELLED.",
  },
};
const INSPECT_COMPLETED_UNVERIFIED: InspectExpectedObservation = {
  effectFinality: "OUTPUT_REGISTRATION_UNVERIFIED" as const,
  disposition: "NOT_MAPPED_RUNTIME_ONLY" as const,
  reason: "The stored response does not establish verified outputs are registered and satisfy the accepted result contract required by PDP-1 COMPLETED.",
};
const INSPECT_COMPLETED_PUBLISHED: InspectExpectedObservation = {
  effectFinality: "PUBLISHED" as const,
  disposition: "EXACT_CANONICAL_STATE" as const,
  canonicalStateRef: INSPECT_EXACT_CANONICAL_STATE,
  reason: "RENDER completion is canonical only when the typed recorder result is joined to the exact request, job revision, successful attempt fence, immutable source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority.",
};
const INSPECT_J18_COMPLETED_PUBLISHED: InspectExpectedObservation = {
  effectFinality: "PUBLISHED" as const,
  disposition: "EXACT_CANONICAL_STATE" as const,
  canonicalStateRef: INSPECT_EXACT_CANONICAL_STATE,
  reason: "RENDER completion is canonical only when the typed J18 result is joined to the exact request, job revision, successful attempt fence, immutable project revision, timeline, source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority.",
};

function boundedText(value: Record<string, unknown>, key: string, dto: string, min: number, max: number): string {
  const text = requiredText(value, key, dto);
  if (text.length < min || text.length > max) throw new TypeError(`${dto} ${key} is outside its length bounds.`);
  return text;
}

function inspectEqual(actual: unknown, expected: unknown, label: string): void {
  if (actual !== expected) throw new TypeError(`Canonical final-render readback ${label} does not match.`);
}

function canonicalArtifactVersionRef(artifactId: string, versionId: string): string {
  const encodePart = (part: string): string => btoa(String.fromCharCode(...new TextEncoder().encode(part)))
    .replace(/\+/gu, "-").replace(/\//gu, "_").replace(/=+$/gu, "");
  return `media-artifact-version:v1:${encodePart(artifactId)}:${encodePart(versionId)}`;
}

const RECORDER_COMPANION_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

function parseCompanionVersion(input: unknown): CanonicalRecorderScopedArtifactVersion {
  const label = "PDP-1 caption companion artifact version";
  const ref = asRecord(input, label);
  exactFields(ref, ["tenantId", "artifactId", "versionId"], [], label);
  const tenantId = boundedText(ref, "tenantId", label, 1, 128);
  const artifactId = boundedText(ref, "artifactId", label, 1, 128);
  const versionId = boundedText(ref, "versionId", label, 1, 128);
  if (!RECORDER_COMPANION_ID.test(tenantId) || !RECORDER_COMPANION_ID.test(artifactId)) {
    throw new TypeError("PDP-1 caption companion artifact identity is invalid.");
  }
  return { tenantId, artifactId, versionId };
}

function parseRecorderCompanions(
  input: unknown,
  render: CanonicalRecorderRenderResult,
): readonly CanonicalRecorderCaptionCompanion[] {
  if (!Array.isArray(input) || input.length > 1) {
    throw new TypeError("PDP-1 recorder companionArtifacts must contain at most one caption sidecar.");
  }
  return input.map((rawCompanion) => {
    const label = "PDP-1 caption companion";
    const companion = asRecord(rawCompanion, label);
    exactFields(companion, ["kind", "expectedOutputSlotRef", "tenantId", "artifactVersionRef", "contentDigest",
      "exactCaptionSourceVersionRefs", "captionCueTimingDigest", "registrationReceiptRef"], [], label);
    if (companion.kind !== "CAPTION_WEBVTT_SIDECAR") throw new TypeError("PDP-1 recorder companion kind is invalid.");
    const expectedOutputSlotRef = boundedText(companion, "expectedOutputSlotRef", label, 1, 384);
    const tenantId = boundedText(companion, "tenantId", label, 1, 128);
    const artifactVersionRef = parseCompanionVersion(companion.artifactVersionRef);
    const contentDigest = boundedText(companion, "contentDigest", label, 64, 64);
    const captionCueTimingDigest = boundedText(companion, "captionCueTimingDigest", label, 71, 71);
    if (!/^[a-f0-9]{64}$/u.test(contentDigest) || !/^sha256:[a-f0-9]{64}$/u.test(captionCueTimingDigest)) {
      throw new TypeError("PDP-1 caption companion digest fields are invalid.");
    }
    const rawSources = companion.exactCaptionSourceVersionRefs;
    if (!Array.isArray(rawSources) || rawSources.length < 1 || rawSources.length > 256) {
      throw new TypeError("PDP-1 caption companion exact sources must contain between one and 256 occurrences.");
    }
    const exactCaptionSourceVersionRefs = rawSources.map(parseCompanionVersion);
    let sourceIndex = 0;
    for (const caption of exactCaptionSourceVersionRefs) {
      const matchesCaption = (source: CanonicalRecorderScopedArtifactVersion): boolean =>
        source.tenantId === caption.tenantId && source.artifactId === caption.artifactId && source.versionId === caption.versionId;
      while (sourceIndex < render.exactSourceVersionRefs.length && !matchesCaption(render.exactSourceVersionRefs[sourceIndex]!)) {
        sourceIndex += 1;
      }
      if (sourceIndex === render.exactSourceVersionRefs.length) {
        throw new TypeError("PDP-1 caption companion sources do not match the exact source manifest order.");
      }
      sourceIndex += 1;
    }
    const receiptLabel = "PDP-1 caption companion registration receipt";
    const receipt = asRecord(companion.registrationReceiptRef, receiptLabel);
    exactFields(receipt, ["owner", "tenantId", "jobId", "attemptNumber", "artifactVersionRef"], [], receiptLabel);
    if (receipt.owner !== "media_processing_attempt_outputs") {
      throw new TypeError("PDP-1 caption companion registration receipt owner is invalid.");
    }
    const receiptTenantId = boundedText(receipt, "tenantId", receiptLabel, 1, 128);
    const jobId = boundedText(receipt, "jobId", receiptLabel, 1, 128);
    const attemptNumber = requiredInt(receipt, "attemptNumber", 1, receiptLabel);
    const receiptVersion = parseCompanionVersion(receipt.artifactVersionRef);
    if (!RECORDER_COMPANION_ID.test(jobId)) throw new TypeError("PDP-1 caption companion receipt job identity is invalid.");
    inspectEqual(expectedOutputSlotRef, render.expectedOutputSlotRef, "caption companion output slot");
    inspectEqual(tenantId, render.jobRevisionRef.tenantId, "caption companion tenant");
    inspectEqual(artifactVersionRef.tenantId, tenantId, "caption companion artifact tenant");
    inspectEqual(receiptTenantId, tenantId, "caption companion receipt tenant");
    inspectEqual(jobId, render.logicalJobId, "caption companion receipt job");
    inspectEqual(attemptNumber, render.resultAuthorityRef.attemptNumber, "caption companion attempt");
    inspectEqual(receiptVersion.tenantId, tenantId, "caption companion receipt artifact tenant");
    inspectEqual(receiptVersion.artifactId, artifactVersionRef.artifactId, "caption companion receipt artifact");
    inspectEqual(receiptVersion.versionId, artifactVersionRef.versionId, "caption companion receipt version");
    if (artifactVersionRef.artifactId === render.artifactVersionRef.artifactId
      && artifactVersionRef.versionId === render.artifactVersionRef.versionId) {
      throw new TypeError("PDP-1 caption companion must have a separate artifact version from the playable output.");
    }
    return {
      kind: companion.kind, expectedOutputSlotRef, tenantId, artifactVersionRef, contentDigest,
      exactCaptionSourceVersionRefs, captionCueTimingDigest,
      registrationReceiptRef: {
        owner: receipt.owner, tenantId: receiptTenantId, jobId, attemptNumber, artifactVersionRef: receiptVersion,
      },
    };
  });
}

function parseRecorderRenderResult(input: unknown): CanonicalRecorderRenderResult {
  const value = asRecord(input, "PDP-1 recorder render result");
  const resultFields = ["schemaVersion", "requestId", "requestFingerprint", "logicalJobId", "jobRevisionRef",
    "sourceSnapshotId", "sourceSnapshotDigest", "exactSourceVersionRefs", "resolvedPlanRef",
    "resolvedPlanVersionRef", "renderProfileRef", "renderProfileVersionRef", "expectedOutputSlotRef",
    "artifactVersionRef", "contentDigest", "registrationReceiptRef", "decoderProbeEvidenceRef",
    "purposeBinding", "sourceRightsDecisionRefs", "resultAuthorityRef"];
  exactFields(value, resultFields, ["companionArtifacts"], "PDP-1 recorder render result");
  if (value.schemaVersion !== "media.recorder.render-result.v2") {
    throw new TypeError("PDP-1 recorder render result schemaVersion is unsupported.");
  }
  const jobRevision = asRecord(value.jobRevisionRef, "PDP-1 jobRevisionRef");
  exactFields(jobRevision, ["tenantId", "jobId", "revision"], [], "PDP-1 jobRevisionRef");
  const sourceSnapshotDigest = boundedText(value, "sourceSnapshotDigest", "PDP-1 recorder render result", 71, 71);
  const requestFingerprint = boundedText(value, "requestFingerprint", "PDP-1 recorder render result", 64, 64);
  const contentDigest = boundedText(value, "contentDigest", "PDP-1 recorder render result", 64, 64);
  if (!/^sha256:[a-f0-9]{64}$/u.test(sourceSnapshotDigest)
    || !/^[a-f0-9]{64}$/u.test(requestFingerprint)
    || !/^[a-f0-9]{64}$/u.test(contentDigest)) {
    throw new TypeError("PDP-1 recorder render result digest fields are invalid.");
  }
  const rawSources = value.exactSourceVersionRefs;
  if (!Array.isArray(rawSources) || rawSources.length < 1) {
    throw new TypeError("PDP-1 exactSourceVersionRefs must contain at least one source.");
  }
  const exactSourceVersionRefs = rawSources.map((rawSource) => {
    const source = asRecord(rawSource, "PDP-1 exact source version reference");
    exactFields(source, ["tenantId", "artifactId", "versionId"], [], "PDP-1 exact source version reference");
    return {
      tenantId: boundedText(source, "tenantId", "PDP-1 exact source version reference", 1, 256),
      artifactId: boundedText(source, "artifactId", "PDP-1 exact source version reference", 1, 256),
      versionId: boundedText(source, "versionId", "PDP-1 exact source version reference", 1, 128),
    };
  });
  const resolvedPlan = asRecord(value.resolvedPlanRef, "PDP-1 resolvedPlanRef");
  exactFields(resolvedPlan, ["tenantId", "planId"], [], "PDP-1 resolvedPlanRef");
  const resolvedPlanVersion = asRecord(value.resolvedPlanVersionRef, "PDP-1 resolvedPlanVersionRef");
  exactFields(resolvedPlanVersion, ["tenantId", "planId", "fingerprint"], [], "PDP-1 resolvedPlanVersionRef");
  const planFingerprint = boundedText(resolvedPlanVersion, "fingerprint", "PDP-1 resolvedPlanVersionRef", 71, 71);
  if (!/^sha256:[a-f0-9]{64}$/u.test(planFingerprint)) throw new TypeError("PDP-1 resolved plan fingerprint is invalid.");
  const profileVersion = asRecord(value.renderProfileVersionRef, "PDP-1 renderProfileVersionRef");
  exactFields(profileVersion, ["profileRef", "profileVersion", "profileVersionRef", "configurationDigest"], [], "PDP-1 renderProfileVersionRef");
  const configurationDigest = boundedText(profileVersion, "configurationDigest", "PDP-1 renderProfileVersionRef", 71, 71);
  if (!/^sha256:[a-f0-9]{64}$/u.test(configurationDigest)) throw new TypeError("PDP-1 render profile digest is invalid.");
  const artifactVersion = asRecord(value.artifactVersionRef, "PDP-1 artifactVersionRef");
  exactFields(artifactVersion, ["artifactId", "versionId"], [], "PDP-1 artifactVersionRef");
  const receipt = asRecord(value.registrationReceiptRef, "PDP-1 registrationReceiptRef");
  exactFields(receipt, ["owner", "tenantId", "jobId", "attemptNumber", "artifactVersionRef"], [], "PDP-1 registrationReceiptRef");
  if (receipt.owner !== "media_processing_attempt_outputs") throw new TypeError("PDP-1 registration receipt owner is invalid.");
  const receiptArtifact = asRecord(receipt.artifactVersionRef, "PDP-1 receipt artifactVersionRef");
  exactFields(receiptArtifact, ["artifactId", "versionId"], [], "PDP-1 receipt artifactVersionRef");
  const purpose = asRecord(value.purposeBinding, "PDP-1 purposeBinding");
  exactFields(purpose, ["purpose", "purposeRef"], [], "PDP-1 purposeBinding");
  const rawRights = value.sourceRightsDecisionRefs;
  if (!Array.isArray(rawRights) || rawRights.length < 1) {
    throw new TypeError("PDP-1 sourceRightsDecisionRefs must contain at least one decision.");
  }
  const sourceRightsDecisionRefs = rawRights.map((rawRight) => {
    const right = asRecord(rawRight, "PDP-1 source rights decision reference");
    exactFields(right, ["authorityId", "decisionId", "exactSourceArtifactVersionRef", "purpose", "verifiedAt", "expiresAt", "revocationEpoch"], [], "PDP-1 source rights decision reference");
    const exactSource = asRecord(right.exactSourceArtifactVersionRef, "PDP-1 rights source reference");
    exactFields(exactSource, ["tenantId", "artifactId", "versionId"], [], "PDP-1 rights source reference");
    return {
      authorityId: boundedText(right, "authorityId", "PDP-1 source rights decision reference", 1, 256),
      decisionId: boundedText(right, "decisionId", "PDP-1 source rights decision reference", 1, 256),
      exactSourceArtifactVersionRef: {
        tenantId: boundedText(exactSource, "tenantId", "PDP-1 rights source reference", 1, 256),
        artifactId: boundedText(exactSource, "artifactId", "PDP-1 rights source reference", 1, 256),
        versionId: boundedText(exactSource, "versionId", "PDP-1 rights source reference", 1, 128),
      },
      purpose: boundedText(right, "purpose", "PDP-1 source rights decision reference", 1, 240),
      verifiedAt: requiredDateTime(right.verifiedAt, "source rights verifiedAt"),
      expiresAt: requiredDateTime(right.expiresAt, "source rights expiresAt"),
      revocationEpoch: requiredInt(right, "revocationEpoch", 0, "PDP-1 source rights decision reference"),
    };
  });
  const authority = asRecord(value.resultAuthorityRef, "PDP-1 resultAuthorityRef");
  exactFields(authority, ["owner", "tenantId", "jobId", "revision", "attemptNumber", "fencingToken"], [], "PDP-1 resultAuthorityRef");
  if (authority.owner !== "media_processing_jobs") throw new TypeError("PDP-1 result authority owner is invalid.");

  const revision = requiredInt(jobRevision, "revision", 1, "PDP-1 jobRevisionRef");
  const attemptNumber = requiredInt(receipt, "attemptNumber", 1, "PDP-1 registrationReceiptRef");
  const result = {
    schemaVersion: "media.recorder.render-result.v2" as const,
    requestId: boundedText(value, "requestId", "PDP-1 recorder render result", 1, 256),
    requestFingerprint,
    logicalJobId: boundedText(value, "logicalJobId", "PDP-1 recorder render result", 1, 256),
    jobRevisionRef: {
      tenantId: boundedText(jobRevision, "tenantId", "PDP-1 jobRevisionRef", 1, 256),
      jobId: boundedText(jobRevision, "jobId", "PDP-1 jobRevisionRef", 1, 256),
      revision,
    },
    sourceSnapshotId: boundedText(value, "sourceSnapshotId", "PDP-1 recorder render result", 1, 256),
    sourceSnapshotDigest,
    exactSourceVersionRefs,
    resolvedPlanRef: {
      tenantId: boundedText(resolvedPlan, "tenantId", "PDP-1 resolvedPlanRef", 1, 256),
      planId: boundedText(resolvedPlan, "planId", "PDP-1 resolvedPlanRef", 1, 256),
    },
    resolvedPlanVersionRef: {
      tenantId: boundedText(resolvedPlanVersion, "tenantId", "PDP-1 resolvedPlanVersionRef", 1, 256),
      planId: boundedText(resolvedPlanVersion, "planId", "PDP-1 resolvedPlanVersionRef", 1, 256),
      fingerprint: planFingerprint,
    },
    renderProfileRef: boundedText(value, "renderProfileRef", "PDP-1 recorder render result", 1, 384),
    renderProfileVersionRef: {
      profileRef: boundedText(profileVersion, "profileRef", "PDP-1 renderProfileVersionRef", 1, 384),
      profileVersion: boundedText(profileVersion, "profileVersion", "PDP-1 renderProfileVersionRef", 1, 128),
      profileVersionRef: boundedText(profileVersion, "profileVersionRef", "PDP-1 renderProfileVersionRef", 1, 512),
      configurationDigest,
    },
    expectedOutputSlotRef: boundedText(value, "expectedOutputSlotRef", "PDP-1 recorder render result", 1, 384),
    artifactVersionRef: {
      artifactId: boundedText(artifactVersion, "artifactId", "PDP-1 artifactVersionRef", 1, 256),
      versionId: boundedText(artifactVersion, "versionId", "PDP-1 artifactVersionRef", 1, 128),
    },
    contentDigest,
    registrationReceiptRef: {
      owner: "media_processing_attempt_outputs" as const,
      tenantId: boundedText(receipt, "tenantId", "PDP-1 registrationReceiptRef", 1, 256),
      jobId: boundedText(receipt, "jobId", "PDP-1 registrationReceiptRef", 1, 256),
      attemptNumber,
      artifactVersionRef: {
        artifactId: boundedText(receiptArtifact, "artifactId", "PDP-1 receipt artifactVersionRef", 1, 256),
        versionId: boundedText(receiptArtifact, "versionId", "PDP-1 receipt artifactVersionRef", 1, 128),
      },
    },
    decoderProbeEvidenceRef: boundedText(value, "decoderProbeEvidenceRef", "PDP-1 recorder render result", 1, 384),
    purposeBinding: {
      purpose: boundedText(purpose, "purpose", "PDP-1 purposeBinding", 1, 240),
      purposeRef: boundedText(purpose, "purposeRef", "PDP-1 purposeBinding", 1, 256),
    },
    sourceRightsDecisionRefs,
    resultAuthorityRef: {
      owner: "media_processing_jobs" as const,
      tenantId: boundedText(authority, "tenantId", "PDP-1 resultAuthorityRef", 1, 256),
      jobId: boundedText(authority, "jobId", "PDP-1 resultAuthorityRef", 1, 256),
      revision: requiredInt(authority, "revision", 1, "PDP-1 resultAuthorityRef"),
      attemptNumber: requiredInt(authority, "attemptNumber", 1, "PDP-1 resultAuthorityRef"),
      fencingToken: requiredInt(authority, "fencingToken", 1, "PDP-1 resultAuthorityRef"),
    },
  };
  inspectEqual(result.resolvedPlanVersionRef.tenantId, result.resolvedPlanRef.tenantId, "resolved plan tenant join");
  inspectEqual(result.resolvedPlanVersionRef.planId, result.resolvedPlanRef.planId, "resolved plan identity join");
  inspectEqual(result.renderProfileVersionRef.profileRef, result.renderProfileRef, "render profile identity join");
  inspectEqual(result.registrationReceiptRef.artifactVersionRef.artifactId, result.artifactVersionRef.artifactId, "receipt artifact join");
  inspectEqual(result.registrationReceiptRef.artifactVersionRef.versionId, result.artifactVersionRef.versionId, "receipt version join");
  inspectEqual(result.resultAuthorityRef.attemptNumber, result.registrationReceiptRef.attemptNumber, "attempt fence join");
  inspectEqual(result.resultAuthorityRef.revision, result.jobRevisionRef.revision, "job revision join");
  inspectEqual(result.resultAuthorityRef.tenantId, result.jobRevisionRef.tenantId, "result authority tenant join");
  inspectEqual(result.resultAuthorityRef.jobId, result.jobRevisionRef.jobId, "result authority job join");
  inspectEqual(result.registrationReceiptRef.tenantId, result.jobRevisionRef.tenantId, "receipt tenant join");
  inspectEqual(result.registrationReceiptRef.jobId, result.jobRevisionRef.jobId, "receipt job join");
  for (const [index, source] of exactSourceVersionRefs.entries()) {
    const right = sourceRightsDecisionRefs[index];
    if (!right) throw new TypeError("PDP-1 source rights do not cover every exact source.");
    inspectEqual(right.exactSourceArtifactVersionRef.tenantId, source.tenantId, "rights source tenant/order join");
    inspectEqual(right.exactSourceArtifactVersionRef.artifactId, source.artifactId, "rights source artifact/order join");
    inspectEqual(right.exactSourceArtifactVersionRef.versionId, source.versionId, "rights source version/order join");
    inspectEqual(right.purpose, result.purposeBinding.purpose, "rights purpose join");
  }
  if (sourceRightsDecisionRefs.length !== exactSourceVersionRefs.length) {
    throw new TypeError("PDP-1 source rights decision count does not match exact sources.");
  }
  return Object.hasOwn(value, "companionArtifacts")
    ? { ...result, companionArtifacts: parseRecorderCompanions(value.companionArtifacts, result) }
    : result;
}

function parseJ18MultitrackRenderResult(input: unknown): CanonicalJ18MultitrackRenderResult {
  const value = asRecord(input, "PDP-1 J-18 multitrack render result");
  exactFields(value, ["schemaVersion", "requestId", "requestFingerprint", "logicalJobId", "jobRevisionRef",
    "sourceSnapshotId", "sourceSnapshotDigest", "exactSourceVersionRefs", "projectRevisionRef", "timelineRef",
    "resolvedPlanRef", "resolvedPlanVersionRef", "renderProfileRef", "renderProfileVersionRef",
    "expectedOutputSlotRef", "artifactVersionRef", "contentDigest", "registrationReceiptRef",
    "decoderProbeEvidenceRef", "purposeBinding", "sourceRightsDecisionRefs", "resultAuthorityRef",
    "companionArtifacts"], [], "PDP-1 J-18 multitrack render result");
  if (value.schemaVersion !== J18_MULTITRACK_RESULT_SCHEMA) {
    throw new TypeError("PDP-1 J-18 multitrack result schemaVersion is unsupported.");
  }
  boundedText(value, "requestId", "PDP-1 J-18 multitrack render result", 1, 128);
  boundedText(value, "logicalJobId", "PDP-1 J-18 multitrack render result", 1, 128);
  const jobRevision = asRecord(value.jobRevisionRef, "PDP-1 J-18 jobRevisionRef");
  exactFields(jobRevision, ["tenantId", "jobId", "revision"], [], "PDP-1 J-18 jobRevisionRef");
  boundedText(jobRevision, "tenantId", "PDP-1 J-18 jobRevisionRef", 1, 128);
  boundedText(jobRevision, "jobId", "PDP-1 J-18 jobRevisionRef", 1, 128);
  requiredInt(jobRevision, "revision", 1, "PDP-1 J-18 jobRevisionRef");
  boundedText(value, "sourceSnapshotId", "PDP-1 J-18 multitrack render result", 1, 256);

  const projectRevision = asRecord(value.projectRevisionRef, "PDP-1 J-18 projectRevisionRef");
  exactFields(projectRevision, ["tenantId", "projectId", "revisionId"], [], "PDP-1 J-18 projectRevisionRef");
  const projectRevisionRef = {
    tenantId: boundedText(projectRevision, "tenantId", "PDP-1 J-18 projectRevisionRef", 1, 128),
    projectId: boundedText(projectRevision, "projectId", "PDP-1 J-18 projectRevisionRef", 1, 128),
    revisionId: boundedText(projectRevision, "revisionId", "PDP-1 J-18 projectRevisionRef", 1, 128),
  };
  const timeline = asRecord(value.timelineRef, "PDP-1 J-18 timelineRef");
  exactFields(timeline, ["tenantId", "projectId", "timelineId", "semanticVersionId"], [], "PDP-1 J-18 timelineRef");
  const timelineRef = {
    tenantId: boundedText(timeline, "tenantId", "PDP-1 J-18 timelineRef", 1, 128),
    projectId: boundedText(timeline, "projectId", "PDP-1 J-18 timelineRef", 1, 128),
    timelineId: boundedText(timeline, "timelineId", "PDP-1 J-18 timelineRef", 1, 128),
    semanticVersionId: boundedText(timeline, "semanticVersionId", "PDP-1 J-18 timelineRef", 1, 128),
  };

  const rawSources = value.exactSourceVersionRefs;
  if (!Array.isArray(rawSources) || rawSources.length < 1 || rawSources.length > 256) {
    throw new TypeError("PDP-1 J-18 exact source references must contain between one and 256 entries.");
  }
  const exactSourceVersionRefs = rawSources.map((rawSource) => {
    const source = asRecord(rawSource, "PDP-1 J-18 exact source version reference");
    exactFields(source, ["tenantId", "artifactId", "versionId"], [], "PDP-1 J-18 exact source version reference");
    boundedText(source, "tenantId", "PDP-1 J-18 exact source version reference", 1, 128);
    boundedText(source, "artifactId", "PDP-1 J-18 exact source version reference", 1, 128);
    boundedText(source, "versionId", "PDP-1 J-18 exact source version reference", 1, 128);
    return source;
  });

  const resolvedPlan = asRecord(value.resolvedPlanRef, "PDP-1 J-18 resolvedPlanRef");
  exactFields(resolvedPlan, ["tenantId", "planId"], [], "PDP-1 J-18 resolvedPlanRef");
  boundedText(resolvedPlan, "tenantId", "PDP-1 J-18 resolvedPlanRef", 1, 128);
  boundedText(resolvedPlan, "planId", "PDP-1 J-18 resolvedPlanRef", 1, 128);
  const resolvedPlanVersion = asRecord(value.resolvedPlanVersionRef, "PDP-1 J-18 resolvedPlanVersionRef");
  exactFields(resolvedPlanVersion, ["tenantId", "planId", "fingerprint"], [], "PDP-1 J-18 resolvedPlanVersionRef");
  boundedText(resolvedPlanVersion, "tenantId", "PDP-1 J-18 resolvedPlanVersionRef", 1, 128);
  boundedText(resolvedPlanVersion, "planId", "PDP-1 J-18 resolvedPlanVersionRef", 1, 128);
  const purpose = asRecord(value.purposeBinding, "PDP-1 J-18 purposeBinding");
  exactFields(purpose, ["purpose", "purposeRef"], [], "PDP-1 J-18 purposeBinding");
  inspectEqual(boundedText(purpose, "purpose", "PDP-1 J-18 purposeBinding", 1, 240),
    J18_MULTITRACK_PURPOSE, "J-18 processing purpose");
  const purposeRef = boundedText(purpose, "purposeRef", "PDP-1 J-18 purposeBinding", 1, 256);
  if (![J18_MULTITRACK_PURPOSE_REF, "studio:j18:final-render:v1", "studio:j18:read-only-preparation:v1"].includes(purposeRef)) {
    inspectEqual(purposeRef, J18_MULTITRACK_PURPOSE_REF, "J-18 processing purpose reference");
  }
  boundedText(value, "expectedOutputSlotRef", "PDP-1 J-18 multitrack render result", 1, 384);
  boundedText(value, "decoderProbeEvidenceRef", "PDP-1 J-18 multitrack render result", 1, 384);
  const rights = value.sourceRightsDecisionRefs;
  if (!Array.isArray(rights) || rights.length < 1 || rights.length > 256) {
    throw new TypeError("PDP-1 J-18 source rights decisions must cover between one and 256 sources.");
  }
  for (const rawRight of rights) {
    const right = asRecord(rawRight, "PDP-1 J-18 source rights decision reference");
    exactFields(right, ["authorityId", "decisionId", "exactSourceArtifactVersionRef", "purpose", "verifiedAt", "expiresAt", "revocationEpoch"], [],
      "PDP-1 J-18 source rights decision reference");
    boundedText(right, "authorityId", "PDP-1 J-18 source rights decision reference", 1, 128);
    boundedText(right, "decisionId", "PDP-1 J-18 source rights decision reference", 1, 128);
    boundedText(right, "purpose", "PDP-1 J-18 source rights decision reference", 1, 240);
    const rightsSource = asRecord(right.exactSourceArtifactVersionRef, "PDP-1 J-18 rights source reference");
    exactFields(rightsSource, ["tenantId", "artifactId", "versionId"], [], "PDP-1 J-18 rights source reference");
    boundedText(rightsSource, "tenantId", "PDP-1 J-18 rights source reference", 1, 128);
    boundedText(rightsSource, "artifactId", "PDP-1 J-18 rights source reference", 1, 128);
    boundedText(rightsSource, "versionId", "PDP-1 J-18 rights source reference", 1, 128);
  }

  const profileVersion = asRecord(value.renderProfileVersionRef, "PDP-1 J-18 renderProfileVersionRef");
  exactFields(profileVersion, ["profileRef", "profileVersion", "profileVersionRef", "configurationDigest"], [],
    "PDP-1 J-18 renderProfileVersionRef");
  const profileRef = boundedText(value, "renderProfileRef", "PDP-1 J-18 multitrack render result", 1, 384);
  const profileVersionRef = boundedText(profileVersion, "profileRef", "PDP-1 J-18 renderProfileVersionRef", 1, 384);
  const profileVersionNumber = boundedText(profileVersion, "profileVersion", "PDP-1 J-18 renderProfileVersionRef", 1, 128);
  if (profileRef !== "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25") {
    inspectEqual(profileRef, J18_MULTITRACK_PROFILE_REF, "J-18 render profile");
  }
  inspectEqual(profileVersionRef, profileRef, "J-18 render profile version identity");
  inspectEqual(profileVersionNumber, J18_MULTITRACK_PROFILE_VERSION, "J-18 render profile version");

  const artifactVersion = asRecord(value.artifactVersionRef, "PDP-1 J-18 artifactVersionRef");
  exactFields(artifactVersion, ["tenantId", "artifactId", "versionId"], [], "PDP-1 J-18 artifactVersionRef");
  const artifactVersionRef = {
    tenantId: boundedText(artifactVersion, "tenantId", "PDP-1 J-18 artifactVersionRef", 1, 128),
    artifactId: boundedText(artifactVersion, "artifactId", "PDP-1 J-18 artifactVersionRef", 1, 128),
    versionId: boundedText(artifactVersion, "versionId", "PDP-1 J-18 artifactVersionRef", 1, 128),
  };
  const receipt = asRecord(value.registrationReceiptRef, "PDP-1 J-18 registrationReceiptRef");
  exactFields(receipt, ["owner", "tenantId", "jobId", "attemptNumber", "artifactVersionRef"], [],
    "PDP-1 J-18 registrationReceiptRef");
  boundedText(receipt, "tenantId", "PDP-1 J-18 registrationReceiptRef", 1, 128);
  boundedText(receipt, "jobId", "PDP-1 J-18 registrationReceiptRef", 1, 128);
  requiredInt(receipt, "attemptNumber", 1, "PDP-1 J-18 registrationReceiptRef");
  const receiptArtifact = asRecord(receipt.artifactVersionRef, "PDP-1 J-18 receipt artifactVersionRef");
  exactFields(receiptArtifact, ["tenantId", "artifactId", "versionId"], [], "PDP-1 J-18 receipt artifactVersionRef");
  const receiptArtifactVersionRef = {
    tenantId: boundedText(receiptArtifact, "tenantId", "PDP-1 J-18 receipt artifactVersionRef", 1, 128),
    artifactId: boundedText(receiptArtifact, "artifactId", "PDP-1 J-18 receipt artifactVersionRef", 1, 128),
    versionId: boundedText(receiptArtifact, "versionId", "PDP-1 J-18 receipt artifactVersionRef", 1, 128),
  };
  const authority = asRecord(value.resultAuthorityRef, "PDP-1 J-18 resultAuthorityRef");
  exactFields(authority, ["owner", "tenantId", "jobId", "revision", "attemptNumber", "fencingToken"], [],
    "PDP-1 J-18 resultAuthorityRef");
  boundedText(authority, "tenantId", "PDP-1 J-18 resultAuthorityRef", 1, 128);
  boundedText(authority, "jobId", "PDP-1 J-18 resultAuthorityRef", 1, 128);

  // Reuse the recorder result validator for all shared digest, rights, attempt, and companion joins.
  const shared = parseRecorderRenderResult({
    schemaVersion: "media.recorder.render-result.v2",
    requestId: value.requestId,
    requestFingerprint: value.requestFingerprint,
    logicalJobId: value.logicalJobId,
    jobRevisionRef: value.jobRevisionRef,
    sourceSnapshotId: value.sourceSnapshotId,
    sourceSnapshotDigest: value.sourceSnapshotDigest,
    exactSourceVersionRefs,
    resolvedPlanRef: value.resolvedPlanRef,
    resolvedPlanVersionRef: value.resolvedPlanVersionRef,
    renderProfileRef: profileRef,
    renderProfileVersionRef: value.renderProfileVersionRef,
    expectedOutputSlotRef: value.expectedOutputSlotRef,
    artifactVersionRef: { artifactId: artifactVersionRef.artifactId, versionId: artifactVersionRef.versionId },
    contentDigest: value.contentDigest,
    registrationReceiptRef: {
      owner: receipt.owner,
      tenantId: receipt.tenantId,
      jobId: receipt.jobId,
      attemptNumber: receipt.attemptNumber,
      artifactVersionRef: {
        artifactId: receiptArtifactVersionRef.artifactId,
        versionId: receiptArtifactVersionRef.versionId,
      },
    },
    decoderProbeEvidenceRef: value.decoderProbeEvidenceRef,
    purposeBinding: value.purposeBinding,
    sourceRightsDecisionRefs: value.sourceRightsDecisionRefs,
    resultAuthorityRef: value.resultAuthorityRef,
    companionArtifacts: value.companionArtifacts,
  });
  inspectEqual(artifactVersionRef.tenantId, shared.jobRevisionRef.tenantId, "J-18 output tenant join");
  inspectEqual(receiptArtifactVersionRef.tenantId, shared.jobRevisionRef.tenantId, "J-18 receipt artifact tenant join");
  inspectEqual(projectRevisionRef.tenantId, shared.jobRevisionRef.tenantId, "J-18 project tenant join");
  inspectEqual(timelineRef.tenantId, projectRevisionRef.tenantId, "J-18 timeline tenant join");
  inspectEqual(timelineRef.projectId, projectRevisionRef.projectId, "J-18 timeline project join");
  return {
    ...shared,
    schemaVersion: J18_MULTITRACK_RESULT_SCHEMA,
    projectRevisionRef,
    timelineRef,
    artifactVersionRef,
    registrationReceiptRef: {
      ...shared.registrationReceiptRef,
      artifactVersionRef: receiptArtifactVersionRef,
    },
    companionArtifacts: shared.companionArtifacts ?? [],
  };
}

type ParsedInspectJobResult =
  | { readonly kind: "RECORDER_RENDER"; readonly outputVersionRef: string; readonly result: CanonicalRecorderRenderResult }
  | { readonly kind: "J18_MULTITRACK_RENDER"; readonly outputVersionRef: string; readonly result: CanonicalJ18MultitrackRenderResult }
  | { readonly kind: "RESULT_NOT_PRESENT" }
  | { readonly kind: "RENDER_RESULT_WITHHELD" }
  | { readonly kind: "OTHER" };

function parseInspectJobResult(input: unknown): ParsedInspectJobResult {
  const value = asRecord(input, "PDP-1 inspect-job result");
  if (Object.hasOwn(value, "j18MultitrackRenderResult")) {
    exactFields(value, ["outputVersionRefs", "j18MultitrackRenderResult"], [], "PDP-1 J-18 result projection");
    if (!Array.isArray(value.outputVersionRefs) || value.outputVersionRefs.length !== 1) {
      throw new TypeError("PDP-1 J-18 outputVersionRefs must contain exactly one output.");
    }
    const outputVersionRef = value.outputVersionRefs[0];
    if (typeof outputVersionRef !== "string" || outputVersionRef.length < 1 || outputVersionRef.length > 384
      || !MEDIA_ARTIFACT_VERSION_REF.test(outputVersionRef)) {
      throw new TypeError("PDP-1 J-18 outputVersionRefs contains an invalid artifact version reference.");
    }
    return {
      kind: "J18_MULTITRACK_RENDER", outputVersionRef,
      result: parseJ18MultitrackRenderResult(value.j18MultitrackRenderResult),
    };
  }
  if (Object.hasOwn(value, "recorderRenderResult") || Object.hasOwn(value, "outputVersionRefs")) {
    exactFields(value, ["outputVersionRefs", "recorderRenderResult"], [], "PDP-1 recorder result projection");
    if (!Array.isArray(value.outputVersionRefs) || value.outputVersionRefs.length !== 1) {
      throw new TypeError("PDP-1 recorder outputVersionRefs must contain exactly one output.");
    }
    const outputVersionRef = value.outputVersionRefs[0];
    if (typeof outputVersionRef !== "string" || outputVersionRef.length < 1 || outputVersionRef.length > 384
      || !MEDIA_ARTIFACT_VERSION_REF.test(outputVersionRef)) {
      throw new TypeError("PDP-1 recorder outputVersionRefs contains an invalid artifact version reference.");
    }
    return { kind: "RECORDER_RENDER", outputVersionRef, result: parseRecorderRenderResult(value.recorderRenderResult) };
  }
  if (value.disposition === "RESULT_NOT_PRESENT") {
    exactFields(value, ["disposition"], [], "PDP-1 result-not-present projection");
    return { kind: "RESULT_NOT_PRESENT" };
  }
  if (value.disposition === "RENDER_RESULT_WITHHELD") {
    exactFields(value, ["disposition", "reason"], [], "PDP-1 withheld-render-result projection");
    if (value.reason !== "PUBLISHED_FINALITY_NOT_ESTABLISHED") {
      throw new TypeError("PDP-1 withheld-render-result reason is unsupported.");
    }
    return { kind: "RENDER_RESULT_WITHHELD" };
  }
  if (value.disposition === "UNVALIDATED_LEGACY_RESULT") {
    exactFields(value, ["disposition", "rawJsonText"], [], "PDP-1 legacy result projection");
    boundedText(value, "rawJsonText", "PDP-1 legacy result projection", 1, 1_048_576);
    return { kind: "OTHER" };
  }
  if (value.disposition === "TARGET_SCHEMA_VALIDATED") {
    exactFields(value, ["disposition", "targetOperationRef", "targetOperationVersion", "targetSchemaDigest", "targetResultSchemaDigest", "resultJsonText"], [], "PDP-1 validated result projection");
    boundedText(value, "targetOperationRef", "PDP-1 validated result projection", 1, 256);
    requiredInt(value, "targetOperationVersion", 1, "PDP-1 validated result projection");
    for (const key of ["targetSchemaDigest", "targetResultSchemaDigest"]) {
      if (!/^sha256:[a-f0-9]{64}$/u.test(boundedText(value, key, "PDP-1 validated result projection", 71, 71))) {
        throw new TypeError(`PDP-1 validated result ${key} is invalid.`);
      }
    }
    boundedText(value, "resultJsonText", "PDP-1 validated result projection", 1, 1_048_576);
    return { kind: "OTHER" };
  }
  throw new TypeError("PDP-1 inspect-job result disposition is unsupported.");
}

function inspectJobArtifactId(jobType: string, artifactId: unknown): string {
  if (jobType === "RENDER") {
    if (artifactId !== "") {
      throw new TypeError("PDP-1 RENDER job artifactId must be empty; its output is joined through recorderRenderResult.");
    }
    return "";
  }
  return boundedText({ artifactId }, "artifactId", "PDP-1 inspect-job job", 1, 256);
}

function canonicalInspectJson(value: unknown): string {
  if (value === null || typeof value !== "object") {
    if (typeof value === "number" && !Number.isFinite(value)) {
      throw new TypeError("PDP-1 inspect-job digest input contains a non-finite number.");
    }
    const encoded = JSON.stringify(value);
    if (encoded === undefined) throw new TypeError("PDP-1 inspect-job digest input is not canonical JSON.");
    return encoded;
  }
  if (Array.isArray(value)) return `[${value.map(canonicalInspectJson).join(",")}]`;
  const entries = Object.entries(value as Record<string, unknown>)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0);
  return `{${entries.map(([key, nested]) => `${JSON.stringify(key)}:${canonicalInspectJson(nested)}`).join(",")}}`;
}

async function canonicalInspectSha256(value: unknown): Promise<string> {
  const digest = await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(canonicalInspectJson(value)));
  return `sha256:${[...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

async function parseCanonicalFinalRenderJobReadback(
  input: unknown,
  expected: { readonly tenantId: string; readonly principalId: string; readonly jobId: string; readonly requestId: string; readonly requestFingerprint: string },
): Promise<CanonicalFinalRenderJobReadback> {
  const envelope = asRecord(input, "PDP-1 inspect-job response");
  const common = ["outcome", "operationRef", "operationVersion", "tenantId", "principalId"];
  if (envelope.operationRef !== INSPECT_JOB_OPERATION || envelope.operationVersion !== 1) {
    throw new TypeError("PDP-1 inspect-job operation identity is unsupported.");
  }
  inspectEqual(envelope.tenantId, expected.tenantId, "envelope tenant scope");
  inspectEqual(envelope.principalId, expected.principalId, "envelope principal scope");
  if (envelope.outcome === "NOT_FOUND_IN_CALLER_SCOPE") {
    exactFields(envelope, [...common, "observationDisposition", "observedAt", "effectFinality"], ["errorCode"], "PDP-1 not-found inspect-job response");
    if (envelope.observationDisposition !== "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE"
      || envelope.effectFinality !== "NOT_PROVEN_FROM_ABSENCE"
      || envelope.errorCode !== undefined && envelope.errorCode !== "JOB_NOT_FOUND") {
      throw new TypeError("PDP-1 not-found inspect-job response semantics are invalid.");
    }
    return {
      outcome: "NOT_FOUND_IN_CALLER_SCOPE", operationRef: INSPECT_JOB_OPERATION, operationVersion: 1,
      tenantId: expected.tenantId, principalId: expected.principalId,
      observationDisposition: "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE",
      observedAt: requiredDateTime(envelope.observedAt, "inspect-job observedAt"),
      effectFinality: "NOT_PROVEN_FROM_ABSENCE",
    };
  }
  if (envelope.outcome === "OBSERVATION_UNAVAILABLE") {
    exactFields(envelope, [...common, "observationDisposition", "observedAt", "effectFinality", "retryDisposition"], [], "PDP-1 unavailable inspect-job response");
    if (envelope.observationDisposition !== "READ_UNAVAILABLE" || envelope.effectFinality !== "UNKNOWN"
      || envelope.retryDisposition !== "BOUNDED_REOBSERVATION_ONLY") {
      throw new TypeError("PDP-1 unavailable inspect-job response semantics are invalid.");
    }
    return {
      outcome: "OBSERVATION_UNAVAILABLE", operationRef: INSPECT_JOB_OPERATION, operationVersion: 1,
      tenantId: expected.tenantId, principalId: expected.principalId,
      observationDisposition: "READ_UNAVAILABLE",
      observedAt: requiredDateTime(envelope.observedAt, "inspect-job observedAt"),
      effectFinality: "UNKNOWN", retryDisposition: "BOUNDED_REOBSERVATION_ONLY",
    };
  }
  exactFields(envelope, [...common, "job", "readObservation"], [], "PDP-1 observed inspect-job response");
  if (envelope.outcome !== "OBSERVED") throw new TypeError("PDP-1 inspect-job outcome is unsupported.");
  const rawJob = asRecord(envelope.job, "PDP-1 inspect-job job");
  exactFields(rawJob, ["jobId", "requestId", "tenantId", "principalId", "artifactId", "jobType", "providerId",
    "status", "createdAt", "startedAt", "completedAt", "result", "failureCode", "version", "requestFingerprint"], [], "PDP-1 inspect-job job");
  inspectEqual(rawJob.tenantId, expected.tenantId, "job tenant scope");
  inspectEqual(rawJob.principalId, expected.principalId, "job principal scope");
  inspectEqual(rawJob.jobId, expected.jobId, "job identity");
  inspectEqual(rawJob.requestId, expected.requestId, "request identity");
  inspectEqual(rawJob.requestFingerprint, expected.requestFingerprint, "request fingerprint");
  const jobType = requiredText(rawJob, "jobType", "PDP-1 inspect-job job");
  const artifactId = inspectJobArtifactId(jobType, rawJob.artifactId);
  if (jobType !== "RENDER") throw new TypeError("PDP-1 final-render readback must identify a RENDER job.");
  const status = requiredText(rawJob, "status", "PDP-1 inspect-job job") as CanonicalJobStatus;
  if (!JOB_STATUSES.has(status)) throw new TypeError("PDP-1 inspect-job status is unsupported.");
  const job: CanonicalFinalRenderReadbackJob = {
    jobId: boundedText(rawJob, "jobId", "PDP-1 inspect-job job", 1, 256),
    requestId: boundedText(rawJob, "requestId", "PDP-1 inspect-job job", 1, 256),
    tenantId: boundedText(rawJob, "tenantId", "PDP-1 inspect-job job", 1, 256),
    principalId: boundedText(rawJob, "principalId", "PDP-1 inspect-job job", 1, 256),
    artifactId,
    jobType: "RENDER",
    providerId: nullableText(rawJob, "providerId", "PDP-1 inspect-job job"),
    status: status as CanonicalJobStatus,
    createdAt: requiredDateTime(rawJob.createdAt, "inspect-job createdAt"),
    startedAt: nullableDateTime(rawJob, "startedAt"),
    completedAt: nullableDateTime(rawJob, "completedAt"),
    failureCode: nullableText(rawJob, "failureCode", "PDP-1 inspect-job job"),
    version: requiredInt(rawJob, "version", 1, "PDP-1 inspect-job job"),
    requestFingerprint: boundedText(rawJob, "requestFingerprint", "PDP-1 inspect-job job", 71, 71),
  };
  if (!/^sha256:[a-f0-9]{64}$/u.test(job.requestFingerprint)) throw new TypeError("PDP-1 job requestFingerprint is invalid.");
  const parsedResult = parseInspectJobResult(rawJob.result);
  const observation = asRecord(envelope.readObservation, "PDP-1 readObservation");
  exactFields(observation, ["tenantId", "principalId", "readVersion", "resultDigest", "observedAt", "readAuthorityRef", "effectFinality", "canonicalStateMapping"], [], "PDP-1 readObservation");
  inspectEqual(observation.tenantId, expected.tenantId, "read observation tenant scope");
  inspectEqual(observation.principalId, expected.principalId, "read observation principal scope");
  const readVersion = requiredInt(observation, "readVersion", 1, "PDP-1 readObservation");
  inspectEqual(readVersion, job.version, "read version/job version join");
  const resultDigest = boundedText(observation, "resultDigest", "PDP-1 readObservation", 71, 71);
  if (!/^sha256:[a-f0-9]{64}$/u.test(resultDigest)) throw new TypeError("PDP-1 readObservation resultDigest is invalid.");
  const readAuthorityRef = boundedText(observation, "readAuthorityRef", "PDP-1 readObservation", 1, 384);
  inspectEqual(readAuthorityRef, INSPECT_JOB_READ_AUTHORITY_REF, "PDP-1 inspect-job read authority");
  const observedAt = requiredDateTime(observation.observedAt, "inspect-job read observedAt");
  const effectFinality = requiredText(observation, "effectFinality", "PDP-1 readObservation");
  if (!INSPECT_EFFECT_FINALITIES.has(effectFinality)) throw new TypeError("PDP-1 readObservation effectFinality is unsupported.");
  if (effectFinality === "PUBLISHED"
    && parsedResult.kind !== "RECORDER_RENDER" && parsedResult.kind !== "J18_MULTITRACK_RENDER") {
    throw new TypeError("PDP-1 PUBLISHED readback requires the exact typed recorder result.");
  }
  const mapping = asRecord(observation.canonicalStateMapping, "PDP-1 canonicalStateMapping");
  exactFields(mapping, ["sourceStatus", "disposition", "reason"], ["canonicalStateRef"], "PDP-1 canonicalStateMapping");
  inspectEqual(mapping.sourceStatus, job.status, "canonical source status/job status join");
  if (mapping.disposition !== "EXACT_CANONICAL_STATE" && mapping.disposition !== "NOT_MAPPED_RUNTIME_ONLY") {
    throw new TypeError("PDP-1 canonical state mapping disposition is unsupported.");
  }
  const reason = boundedText(mapping, "reason", "PDP-1 canonicalStateMapping", 1, Number.MAX_SAFE_INTEGER);
  const canonicalStateRef = mapping.canonicalStateRef === undefined || mapping.canonicalStateRef === null
    ? mapping.canonicalStateRef as null | undefined
    : boundedText(mapping, "canonicalStateRef", "PDP-1 canonicalStateMapping", 1, 384);
  if (mapping.disposition === "EXACT_CANONICAL_STATE" && !canonicalStateRef
    || mapping.disposition === "NOT_MAPPED_RUNTIME_ONLY" && canonicalStateRef) {
    throw new TypeError("PDP-1 canonical state mapping reference does not match its disposition.");
  }
  const observationWithoutDigest = { ...observation };
  delete observationWithoutDigest.resultDigest;
  const digestInput = { ...envelope, readObservation: observationWithoutDigest };
  inspectEqual(resultDigest, await canonicalInspectSha256(digestInput), "PDP-1 inspect-job result digest");
  const expectedObservation = status === "COMPLETED"
    ? parsedResult.kind === "J18_MULTITRACK_RENDER" ? INSPECT_J18_COMPLETED_PUBLISHED
      : parsedResult.kind === "RECORDER_RENDER" ? INSPECT_COMPLETED_PUBLISHED : INSPECT_COMPLETED_UNVERIFIED
    : INSPECT_STATUS_OBSERVATIONS[status];
  inspectEqual(effectFinality, expectedObservation.effectFinality, "status/finality mapping");
  inspectEqual(mapping.disposition, expectedObservation.disposition, "canonical status disposition");
  inspectEqual(reason, expectedObservation.reason, "canonical status reason");
  if (expectedObservation.canonicalStateRef === undefined) {
    if (canonicalStateRef !== undefined) throw new TypeError("PDP-1 canonical status mapping must not name a state.");
  } else {
    inspectEqual(canonicalStateRef, expectedObservation.canonicalStateRef, "canonical status state reference");
  }
  if (effectFinality === "PUBLISHED") {
    if (job.status !== "COMPLETED" || mapping.disposition !== "EXACT_CANONICAL_STATE"
      || canonicalStateRef !== INSPECT_EXACT_CANONICAL_STATE
      || parsedResult.kind !== "RECORDER_RENDER" && parsedResult.kind !== "J18_MULTITRACK_RENDER") {
      throw new TypeError("PDP-1 PUBLISHED readback requires the exact completed typed recorder result joins.");
    }
    const result = parsedResult.result;
    inspectEqual(result.requestId, expected.requestId, "result request identity");
    inspectEqual(result.requestFingerprint, expected.requestFingerprint.slice("sha256:".length), "result request fingerprint join");
    inspectEqual(result.logicalJobId, job.jobId, "result logical job identity");
    inspectEqual(result.jobRevisionRef.tenantId, job.tenantId, "result job revision tenant join");
    inspectEqual(result.jobRevisionRef.jobId, job.jobId, "result job revision identity");
    inspectEqual(result.jobRevisionRef.revision, job.version, "result job revision/version join");
    if (result.exactSourceVersionRefs.some((source) => source.tenantId !== job.tenantId)) {
      throw new TypeError("PDP-1 exact source references cross the observed tenant scope.");
    }
    inspectEqual(parsedResult.outputVersionRef,
      canonicalArtifactVersionRef(result.artifactVersionRef.artifactId, result.artifactVersionRef.versionId),
      "registered output version join");
    inspectEqual(observation.readVersion, result.resultAuthorityRef.revision, "read authority/job revision join");
    for (const right of result.sourceRightsDecisionRefs) {
      const verifiedAt = Date.parse(right.verifiedAt);
      const expiresAt = Date.parse(right.expiresAt);
      const readAt = Date.parse(observedAt);
      if (!Number.isFinite(verifiedAt) || !Number.isFinite(expiresAt) || !Number.isFinite(readAt)
        || verifiedAt > readAt || expiresAt <= readAt) {
        throw new TypeError("PDP-1 source rights evidence is not valid at the host observation time.");
      }
    }
    const publishedReadObservation: CanonicalFinalRenderReadObservation & { readonly effectFinality: "PUBLISHED" } = {
      tenantId: expected.tenantId, principalId: expected.principalId, readVersion, resultDigest,
      observedAt, readAuthorityRef, effectFinality: "PUBLISHED",
      canonicalStateMapping: {
        sourceStatus: job.status, disposition: "EXACT_CANONICAL_STATE",
        canonicalStateRef: INSPECT_EXACT_CANONICAL_STATE, reason,
      },
    };
    const publishedReadback = {
      outcome: "OBSERVED" as const, operationRef: INSPECT_JOB_OPERATION, operationVersion: 1 as const,
      tenantId: expected.tenantId, principalId: expected.principalId, job,
      readObservation: publishedReadObservation,
    };
    if (parsedResult.kind === "RECORDER_RENDER") {
      return { ...publishedReadback, recorderRenderResult: parsedResult.result };
    }
    return { ...publishedReadback, j18MultitrackRenderResult: parsedResult.result };
  }
  if (parsedResult.kind === "RECORDER_RENDER" || parsedResult.kind === "J18_MULTITRACK_RENDER") {
    throw new TypeError("PDP-1 recorder render result cannot be exposed without PUBLISHED finality.");
  }
  return {
    outcome: "OBSERVED", operationRef: INSPECT_JOB_OPERATION, operationVersion: 1,
    tenantId: expected.tenantId, principalId: expected.principalId, job,
    readObservation: {
      tenantId: expected.tenantId, principalId: expected.principalId, readVersion, resultDigest,
      observedAt, readAuthorityRef, effectFinality: effectFinality as Exclude<CanonicalReadEffectFinality, "PUBLISHED">,
      canonicalStateMapping: {
        sourceStatus: job.status,
        disposition: mapping.disposition,
        ...(canonicalStateRef === undefined ? {} : { canonicalStateRef }),
        reason,
      },
    },
  };
}

function parseCanonicalFinalRenderJobStatus(
  input: unknown,
  expected: {
    readonly tenantId: string;
    readonly principalId: string;
    readonly jobId: string;
    readonly requestId: string;
    readonly requestFingerprint: string;
  },
): CanonicalJobStatus {
  const value = asRecord(input, "Canonical Media final-render job status");
  for (const key of PROCESSING_JOB_FIELDS) {
    if (!Object.hasOwn(value, key)) {
      throw new TypeError(`Canonical Media final-render job is missing required field ${key}.`);
    }
  }
  if (value.tenantId !== expected.tenantId || value.principalId !== expected.principalId) {
    throw new TypeError("Canonical Media final-render job is outside the caller's tenant and principal scope.");
  }
  if (value.jobId !== expected.jobId) {
    throw new TypeError("Canonical Media final-render job identity does not match the requested job.");
  }
  if (value.jobType !== "RENDER") {
    throw new TypeError("Canonical Media final-render readback must identify a RENDER job.");
  }
  if (value.requestId !== expected.requestId) {
    throw new TypeError("Canonical Media final-render job requestId does not match the expected request.");
  }
  if (value.requestFingerprint !== expected.requestFingerprint) {
    throw new TypeError("Canonical Media final-render job requestFingerprint does not match the expected request.");
  }
  const status = requiredText(value, "status", "Canonical Media final-render job");
  if (!JOB_STATUSES.has(status)) {
    throw new TypeError("Canonical Media final-render job status is outside the runtime enum.");
  }
  return status as CanonicalJobStatus;
}

function parseCanonicalJobCancellationResponse(input: unknown): CanonicalJobCancellationResponse {
  const value = asRecord(input, "Canonical Media job cancellation");
  const fields = new Set(["operationRef", "requestId", "cancellationRequestId", "state", "replayed", "observedAt",
    "jobId", "currentJobState", "currentAttemptStates", "reconcilePath", "automaticRetryAllowed", "job"]);
  if (Object.keys(value).some((key) => !fields.has(key))
    || [...fields].some((key) => !Object.hasOwn(value, key))) {
    throw new TypeError("Canonical Media job cancellation fields do not match the runtime DTO.");
  }
  const state = requiredText(value, "state", "Canonical Media job cancellation");
  if (!CANCELLATION_STATES.has(state)) {
    throw new TypeError("Canonical Media job cancellation state is outside the runtime enum.");
  }
  if (value.operationRef !== "media.operation-slice.cancel-job") {
    throw new TypeError("Canonical Media job cancellation operationRef does not match the request.");
  }
  if (typeof value.replayed !== "boolean") {
    throw new TypeError("Canonical Media job cancellation replayed must be a boolean.");
  }
  if (value.automaticRetryAllowed !== false) {
    throw new TypeError("Canonical Media job cancellation must not permit automatic retry.");
  }
  const jobId = requiredText(value, "jobId", "Canonical Media job cancellation");
  const currentJobState = requiredText(value, "currentJobState", "Canonical Media job cancellation");
  if (!JOB_STATUSES.has(currentJobState)) {
    throw new TypeError("Canonical Media job cancellation currentJobState is outside the runtime enum.");
  }
  if (!Array.isArray(value.currentAttemptStates)
    || value.currentAttemptStates.some((state) => typeof state !== "string" || !CANCELLATION_ATTEMPT_STATES.has(state))) {
    throw new TypeError("Canonical Media job cancellation currentAttemptStates is outside the runtime enum.");
  }
  const reconcilePath = requiredText(value, "reconcilePath", "Canonical Media job cancellation");
  const job = parseCanonicalProcessingJob(value.job);
  if (jobId !== job.jobId || currentJobState !== job.status
    || reconcilePath !== `/api/v1/jobs/${encodeURIComponent(job.jobId)}`) {
    throw new TypeError("Canonical Media cancellation reconciliation identity does not match the job.");
  }
  return {
    operationRef: "media.operation-slice.cancel-job",
    requestId: requiredText(value, "requestId", "Canonical Media job cancellation"),
    cancellationRequestId: requiredText(value, "cancellationRequestId", "Canonical Media job cancellation"),
    state: state as CanonicalJobCancellationResponse["state"],
    replayed: value.replayed,
    observedAt: requiredDateTime(value.observedAt, "observedAt"),
    jobId,
    currentJobState: currentJobState as CanonicalJobStatus,
    currentAttemptStates: value.currentAttemptStates as CanonicalJobCancellationResponse["currentAttemptStates"],
    reconcilePath,
    automaticRetryAllowed: false,
    job,
  };
}

/** Runtime StreamSession: strict — the contract declares additionalProperties: false. */
export function parseCanonicalStreamSession(input: unknown): CanonicalStreamSession {
  const value = asRecord(input, "Canonical Media stream session");
  if (Object.keys(value).some((key) => !STREAM_SESSION_FIELDS.has(key))
    || [...STREAM_SESSION_FIELDS].some((key) => !Object.hasOwn(value, key))) {
    throw new TypeError("Canonical Media stream session fields do not match the runtime DTO.");
  }
  const streamKind = requiredText(value, "streamKind", "Canonical Media stream session");
  if (!STREAM_KINDS.has(streamKind)) throw new TypeError("Canonical Media stream session streamKind is outside the runtime enum.");
  const state = requiredText(value, "state", "Canonical Media stream session");
  if (!STREAM_STATES.has(state)) throw new TypeError("Canonical Media stream session state is outside the runtime enum.");
  const finality = requiredText(value, "finality", "Canonical Media stream session");
  if (!FINALITIES.has(finality)) throw new TypeError("Canonical Media stream session finality is outside the runtime enum.");
  const dto = "Canonical Media stream session";
  const closedAt = value.closedAt === null ? null : requiredDateTime(value.closedAt, "closedAt", dto);
  const bufferedBytes = requiredInt(value, "bufferedBytes", 0, "Canonical Media stream session");
  const maximumBufferedBytes = requiredInt(value, "maximumBufferedBytes", 1, "Canonical Media stream session", 1_073_741_824);
  if (bufferedBytes > maximumBufferedBytes) {
    throw new TypeError("Canonical Media stream checkpoint exceeds the session buffer limit.");
  }
  return {
    tenantId: requiredText(value, "tenantId", "Canonical Media stream session"),
    sessionId: requiredText(value, "sessionId", "Canonical Media stream session"),
    principalId: requiredText(value, "principalId", "Canonical Media stream session"),
    streamKind: streamKind as CanonicalStreamKind,
    providerId: requiredText(value, "providerId", "Canonical Media stream session"),
    state: state as CanonicalStreamState,
    lastSequence: requiredInt(value, "lastSequence", -1, "Canonical Media stream session"),
    bufferedBytes, maximumBufferedBytes,
    reconnectCount: requiredInt(value, "reconnectCount", 0, "Canonical Media stream session"),
    leaseExpiresAt: requiredDateTime(value.leaseExpiresAt, "leaseExpiresAt", dto),
    createdAt: requiredDateTime(value.createdAt, "createdAt", dto),
    updatedAt: requiredDateTime(value.updatedAt, "updatedAt", dto),
    closedAt,
    metadata: requiredObject(value, "metadata", "Canonical Media stream session"),
    version: requiredInt(value, "version", 1, "Canonical Media stream session"),
    acknowledgementRevision: requiredInt(value, "acknowledgementRevision", 0, "Canonical Media stream session"),
    finality: finality as CanonicalStreamSession["finality"],
  };
}

export function parseCanonicalStreamAck(input: unknown): CanonicalStreamAck {
  const value = asRecord(input, "Canonical Media stream ack");
  if (Object.keys(value).some((key) => !["acceptedSequence", "bufferedBytes", "backpressured"].includes(key))
    || !Object.hasOwn(value, "acceptedSequence") || !Object.hasOwn(value, "bufferedBytes")
    || !Object.hasOwn(value, "backpressured")) {
    throw new TypeError("Canonical Media stream ack fields do not match the runtime DTO.");
  }
  if (typeof value.backpressured !== "boolean") {
    throw new TypeError("Canonical Media stream ack backpressured must be a boolean.");
  }
  return {
    acceptedSequence: requiredInt(value, "acceptedSequence", 0, "Canonical Media stream ack"),
    bufferedBytes: requiredInt(value, "bufferedBytes", 0, "Canonical Media stream ack"),
    backpressured: value.backpressured,
  };
}

function safePathSegment(name: string, value: string): string {
  const checked = safeIdentityHeader(name, value);
  if (!checked || checked === "." || checked === ".." || /[\\/]/u.test(checked)) {
    throw new Error(`${name} must be a safe single path-segment identity.`);
  }
  return checked;
}

const J18_RENDER_PROFILE_REF = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
const J18_GENERATED_PROFILE_REF = "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25";
const PREPARED_RENDER_REQUEST_ID = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;

function freezePreparedProjection<T>(value: T): T {
  if (value === null || typeof value !== "object" || Object.isFrozen(value)) return value;
  for (const child of Object.values(value as Record<string, unknown>)) freezePreparedProjection(child);
  return Object.freeze(value);
}

function parsePreparedJ18FinalRenderJob(
  input: unknown,
  expected: { readonly tenantId: string; readonly principalId: string; readonly projectId: string;
    readonly revisionId: string; readonly requestId: string; readonly purposeRef: string;
    readonly maximumInputBytes: number; readonly maximumOutputBytes: number; readonly generatedCreative: boolean },
): PreparedJ18FinalRenderJob {
  const response = asRecord(input, "J18 render preparation response");
  exactFields(response, ["scope", "renderPreparation"], [], "J18 render preparation response");
  if (response.scope !== "DEV_ONLY") throw new TypeError("J18 render preparation is outside DEV_ONLY scope.");
  const raw = asRecord(response.renderPreparation, "J18 render preparation");
  exactFields(raw, ["schemaVersion", "authenticatedContext", "projectRevisionRef", "requestId", "resolvedPlan",
    "sourceSnapshot", "profile", "deadline", "resourceBudget", "purpose", "purposeRef",
    "requiredCompanionArtifacts", "immutableInputFingerprint", "effectDigest", "summary"], [], "J18 render preparation");
  if (raw.schemaVersion !== (expected.generatedCreative
    ? "media.canonical-render-preparation.j18-generated.v1" : "media.canonical-render-preparation.j18.v1")) {
    throw new TypeError("J18 render preparation schemaVersion is unsupported.");
  }
  const context = asRecord(raw.authenticatedContext, "J18 render preparation authenticatedContext");
  exactFields(context, ["tenantId", "principalId"], [], "J18 render preparation authenticatedContext");
  const projectRevision = asRecord(raw.projectRevisionRef, "J18 render preparation projectRevisionRef");
  exactFields(projectRevision, ["tenantId", "projectId", "revisionId"], [], "J18 render preparation projectRevisionRef");
  const plan = asRecord(raw.resolvedPlan, "J18 render preparation resolvedPlan");
  exactFields(plan, ["planId", "fingerprint"], [], "J18 render preparation resolvedPlan");
  const source = asRecord(raw.sourceSnapshot, "J18 render preparation sourceSnapshot");
  exactFields(source, ["snapshotId", "artifactVersionRefs", "snapshotDigest", "projectBacked", "projectRevisionRef"], [],
    "J18 render preparation sourceSnapshot");
  const sourceRevision = asRecord(source.projectRevisionRef, "J18 render preparation sourceSnapshot.projectRevisionRef");
  exactFields(sourceRevision, ["objectType", "identity"], [], "J18 render preparation sourceSnapshot.projectRevisionRef");
  const sourceRevisionIdentity = asRecord(sourceRevision.identity, "J18 render preparation source revision identity");
  exactFields(sourceRevisionIdentity, ["tenantId", "projectId", "revisionId"], [], "J18 render preparation source revision identity");
  const profile = asRecord(raw.profile, "J18 render preparation profile");
  exactFields(profile, ["profileRef", "profileVersion", "profileVersionRef", "configurationDigest"], [],
    "J18 render preparation profile");
  const deadline = asRecord(raw.deadline, "J18 render preparation deadline");
  exactFields(deadline, ["maximumDurationMs"], [], "J18 render preparation deadline");
  const budget = asRecord(raw.resourceBudget, "J18 render preparation resourceBudget");
  exactFields(budget, ["maximumInputBytes", "maximumOutputBytes", "maximumAttempts", "maximumCostUnits"], [],
    "J18 render preparation resourceBudget");
  const summary = asRecord(raw.summary, "J18 render preparation summary");
  exactFields(summary, ["timelineRef", "sourceSnapshotDigest", "sourceCount", "durationFrames",
    "frameRateNumerator", "frameRateDenominator", "captionCompanionRequired"], [], "J18 render preparation summary");
  const timeline = asRecord(summary.timelineRef, "J18 render preparation summary.timelineRef");
  exactFields(timeline, ["tenantId", "projectId", "timelineId", "semanticVersionId"], [],
    "J18 render preparation summary.timelineRef");
  if (!Array.isArray(raw.requiredCompanionArtifacts) || raw.requiredCompanionArtifacts.length > 1) {
    throw new TypeError("J18 render preparation companion set must contain zero or one exact sidecar requirement.");
  }
  for (const [index, rawCompanion] of raw.requiredCompanionArtifacts.entries()) {
    const companion = asRecord(rawCompanion, `J18 render preparation companion[${index}]`);
    exactFields(companion, ["kind", "expectedOutputSlotRef", "exactOrderedCaptionSourceVersionRefs", "timingBinding"], [],
      `J18 render preparation companion[${index}]`);
    if (companion.kind !== "CAPTION_WEBVTT_SIDECAR" || !Array.isArray(companion.exactOrderedCaptionSourceVersionRefs)) {
      throw new TypeError("J18 render preparation companion kind or exact source list is invalid.");
    }
    for (const [sourceIndex, rawReference] of companion.exactOrderedCaptionSourceVersionRefs.entries()) {
      const reference = asRecord(rawReference, `J18 render preparation caption source[${sourceIndex}]`);
      exactFields(reference, ["objectType", "identity"], [], `J18 render preparation caption source[${sourceIndex}]`);
      const identity = asRecord(reference.identity, `J18 render preparation caption source identity[${sourceIndex}]`);
      exactFields(identity, ["tenantId", "artifactId", "versionId"], [],
        `J18 render preparation caption source identity[${sourceIndex}]`);
    }
    const timing = asRecord(companion.timingBinding, `J18 render preparation companion[${index}].timingBinding`);
    exactFields(timing, ["schemaId", "planDigest", "comparisonRule"], [],
      `J18 render preparation companion[${index}].timingBinding`);
    if (timing.schemaId !== "media.recorder.caption-timing-binding.v1") {
      throw new TypeError("J18 render preparation caption timing schema is unsupported.");
    }
    preparedRenderDigest(timing.planDigest, `caption companion[${index}].timingBinding.planDigest`);
    preparedRenderText(timing.comparisonRule, `caption companion[${index}].timingBinding.comparisonRule`, 512);
  }
  if (context.tenantId !== expected.tenantId || context.principalId !== expected.principalId
    || projectRevision.tenantId !== expected.tenantId || projectRevision.projectId !== expected.projectId
    || projectRevision.revisionId !== expected.revisionId || raw.requestId !== expected.requestId
    || raw.purposeRef !== expected.purposeRef || raw.purpose !== "media.recording.render"
    || budget.maximumInputBytes !== expected.maximumInputBytes
    || budget.maximumOutputBytes !== expected.maximumOutputBytes
    || deadline.maximumDurationMs !== 60_000
    || budget.maximumAttempts !== 1
    || budget.maximumCostUnits !== 0
    || profile.profileRef !== (expected.generatedCreative ? J18_GENERATED_PROFILE_REF : J18_RENDER_PROFILE_REF)
    || source.projectBacked !== true || sourceRevision.objectType !== "media.domain.project-revision"
    || sourceRevisionIdentity.tenantId !== projectRevision.tenantId
    || sourceRevisionIdentity.projectId !== projectRevision.projectId
    || sourceRevisionIdentity.revisionId !== projectRevision.revisionId
    || timeline.tenantId !== projectRevision.tenantId || timeline.projectId !== projectRevision.projectId
    || summary.sourceSnapshotDigest !== source.snapshotDigest
    || summary.captionCompanionRequired !== (raw.requiredCompanionArtifacts.length === 1)) {
    throw new TypeError("J18 render preparation does not join the authenticated request, project revision, plan and caption requirement.");
  }
  if (!PREPARED_RENDER_REQUEST_ID.test(requiredText(raw, "requestId", "J18 render preparation"))
    || requiredText(raw, "purposeRef", "J18 render preparation") !== expected.purposeRef
    || !Array.isArray(source.artifactVersionRefs) || source.artifactVersionRefs.length < 1
    || typeof summary.captionCompanionRequired !== "boolean"
    || requiredInt(summary, "sourceCount", 1, "J18 render preparation summary") !== source.artifactVersionRefs.length
    || requiredInt(summary, "durationFrames", 1, "J18 render preparation summary") < 1
    || summary.frameRateNumerator !== 25 || summary.frameRateDenominator !== 1) {
    throw new TypeError("J18 render preparation request or review summary is malformed.");
  }
  preparedRenderText(plan.planId, "J18 render preparation.resolvedPlan.planId", 128);
  preparedRenderDigest(plan.fingerprint, "J18 render preparation.resolvedPlan.fingerprint");
  preparedRenderText(source.snapshotId, "J18 render preparation.sourceSnapshot.snapshotId", 256);
  preparedRenderDigest(source.snapshotDigest, "J18 render preparation.sourceSnapshot.snapshotDigest");
  preparedRenderDigest(raw.immutableInputFingerprint, "J18 render preparation.immutableInputFingerprint");
  preparedRenderDigest(raw.effectDigest, "J18 render preparation.effectDigest");
  preparedRenderText(profile.profileVersion, "J18 render preparation.profile.profileVersion", 128);
  preparedRenderText(profile.profileVersionRef, "J18 render preparation.profile.profileVersionRef", 384);
  preparedRenderDigest(profile.configurationDigest, "J18 render preparation.profile.configurationDigest");
  requiredInt(deadline, "maximumDurationMs", 1, "J18 render preparation deadline", 600_000);
  requiredInt(budget, "maximumInputBytes", 1, "J18 render preparation resourceBudget", 1_073_741_824);
  requiredInt(budget, "maximumOutputBytes", 1, "J18 render preparation resourceBudget", 1_073_741_824);
  requiredInt(budget, "maximumAttempts", 1, "J18 render preparation resourceBudget", 4);
  requiredInt(budget, "maximumCostUnits", 0, "J18 render preparation resourceBudget", 100_000_000);
  for (const [index, rawReference] of source.artifactVersionRefs.entries()) {
    const reference = asRecord(rawReference, `J18 render preparation source[${index}]`);
    exactFields(reference, ["objectType", "identity"], [], `J18 render preparation source[${index}]`);
    const identity = asRecord(reference.identity, `J18 render preparation source identity[${index}]`);
    exactFields(identity, ["tenantId", "artifactId", "versionId"], [],
      `J18 render preparation source identity[${index}]`);
    if (reference.objectType !== "media.domain.artifact-version" || identity.tenantId !== expected.tenantId) {
      throw new TypeError(`J18 render preparation source[${index}] is outside the exact tenant scope.`);
    }
    preparedRenderText(identity.artifactId, `J18 render preparation source[${index}].artifactId`, 128);
    preparedRenderText(identity.versionId, `J18 render preparation source[${index}].versionId`, 128);
  }
  const snapshotSourceKeys = source.artifactVersionRefs.map((rawReference) => {
    const reference = asRecord(rawReference, "J18 render preparation source");
    const identity = asRecord(reference.identity, "J18 render preparation source identity");
    return `${identity.tenantId}\u0000${identity.artifactId}\u0000${identity.versionId}`;
  });
  for (const [companionIndex, rawCompanion] of raw.requiredCompanionArtifacts.entries()) {
    const companion = asRecord(rawCompanion, `J18 render preparation companion[${companionIndex}]`);
    const captionReferences = companion.exactOrderedCaptionSourceVersionRefs as unknown[];
    if (captionReferences.length === 0) throw new TypeError("J18 caption companion source list must not be empty.");
    let sourceIndex = 0;
    for (const rawReference of captionReferences) {
      const reference = asRecord(rawReference, "J18 render preparation caption source");
      const identity = asRecord(reference.identity, "J18 render preparation caption source identity");
      const key = `${identity.tenantId}\u0000${identity.artifactId}\u0000${identity.versionId}`;
      while (sourceIndex < snapshotSourceKeys.length && snapshotSourceKeys[sourceIndex] !== key) sourceIndex++;
      if (reference.objectType !== "media.domain.artifact-version" || sourceIndex === snapshotSourceKeys.length) {
        throw new TypeError("J18 caption companion sources must preserve the exact source snapshot order and occurrences.");
      }
      sourceIndex++;
    }
    preparedRenderText(companion.expectedOutputSlotRef, "J18 render preparation companion output slot", 128);
  }
  preparedRenderText(timeline.timelineId, "J18 render preparation summary.timelineRef.timelineId", 128);
  preparedRenderText(timeline.semanticVersionId, "J18 render preparation summary.timelineRef.semanticVersionId", 128);
  const prepared = freezePreparedProjection(raw) as unknown as PreparedJ18FinalRenderJob;
  return prepared;
}

function preparedRenderText(value: unknown, label: string, maximumLength: number): string {
  if (typeof value !== "string" || value.length < 1 || value.length > maximumLength
    || value !== value.trim()
    || /[\u0000-\u001f\u007f]/u.test(value)) {
    throw new TypeError(`${label} is invalid or outside its bounded canonical form.`);
  }
  return value;
}

function preparedRenderDigest(value: unknown, label: string): string {
  const digest = preparedRenderText(value, label, 71);
  if (!/^sha256:[a-f0-9]{64}$/u.test(digest)) throw new TypeError(`${label} must be a sha256-prefixed digest.`);
  return digest;
}

/**
 * Client bound to the canonical job and stream routes. The caller's
 * X-Principal-Id scope header is required, but it is routing scope. OpenAPI
 * permits bearer or API-key authentication; a principal header alone cannot
 * dispatch a request.
 */
export class MediaCanonicalClient {
  private readonly transport: MediaHttpTransport;
  /** Direct-user project listing excludes caller principal, role, delegation, and API-key headers. */
  private readonly projectListTransport: MediaHttpTransport;

  public constructor(config: MediaTransportConfig) {
    this.transport = new MediaHttpTransport(config);
    this.projectListTransport = new MediaHttpTransport({
      baseUrl: config.baseUrl,
      tenantId: config.tenantId,
      ...(config.fetchImpl === undefined ? {} : { fetchImpl: config.fetchImpl }),
      ...(config.getAccessToken === undefined ? {} : { getAccessToken: config.getAccessToken }),
      ...(config.requestTimeoutMs === undefined ? {} : { requestTimeoutMs: config.requestTimeoutMs }),
      ...(config.pollIntervalMs === undefined ? {} : { pollIntervalMs: config.pollIntervalMs }),
    });
  }

  /**
   * Read the exact J18 project revision through the existing authenticated revision GET.
   * The opt-in projection contains owner-derived plan, snapshot and profile data only;
   * this method does not create a submission or imply user confirmation.
   */
  public async prepareJ18FinalRenderJob(
    projectId: string,
    revisionId: string,
    requestId: string,
    purposeRef: string,
    signal?: AbortSignal,
    limits?: J18FinalRenderPreparationLimits,
  ): Promise<PreparedJ18FinalRenderJob> {
    const principalId = this.requirePrincipalId("J18 render preparation");
    if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(projectId)
      || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(revisionId)
      || !PREPARED_RENDER_REQUEST_ID.test(requestId)
      || typeof purposeRef !== "string" || purposeRef.trim().length === 0
      || purposeRef !== purposeRef.trim() || purposeRef.length > 256) {
      throw new TypeError("J18 render preparation requires bounded project, revision, request and purpose identities.");
    }
    const canonicalLimits = canonicalJ18PreparationLimits(limits);
    const maximumInputBytes = canonicalLimits?.maximumInputBytes ?? 268_435_456;
    const maximumOutputBytes = canonicalLimits?.maximumOutputBytes ?? 1_073_741_824;
    const generatedCreative = canonicalLimits?.creativeProfile === "generated";
    const query = new URLSearchParams({ prepareRender: generatedCreative ? "j18-generated" : "j18", requestId, purposeRef });
    if (canonicalLimits?.maximumInputBytes !== undefined) {
      query.set("maximumInputBytes", String(canonicalLimits.maximumInputBytes));
    }
    if (canonicalLimits?.maximumOutputBytes !== undefined) {
      query.set("maximumOutputBytes", String(canonicalLimits.maximumOutputBytes));
    }
    return this.transport.request(
      "GET",
      `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(revisionId)}?${query.toString()}`,
      undefined,
      { parse: (value) => parsePreparedJ18FinalRenderJob(value, {
        tenantId: this.tenantId, principalId, projectId, revisionId, requestId, purposeRef,
        maximumInputBytes, maximumOutputBytes, generatedCreative,
      }) },
      signal,
    );
  }

  /** Submit only after the user confirms the exact effect digest returned by prepareJ18FinalRenderJob. */
  public submitPreparedFinalRenderJob(
    preparation: PreparedJ18FinalRenderJob,
    confirmation: FinalRenderUserConfirmation,
    signal?: AbortSignal,
  ): Promise<FinalRenderJobSubmissionResult> {
    const input = finalRenderSubmissionInputFromPreparation(preparation, confirmation);
    return this.submitFinalRenderJob(input, signal);
  }

  /** Build the exact job.submit.v1 wire DTO after explicit confirmation, without dispatching it. */
  public createPreparedFinalRenderJobSubmission(
    preparation: PreparedJ18FinalRenderJob,
    confirmation: FinalRenderUserConfirmation,
  ): CanonicalFinalRenderJobSubmitRequest {
    const input = finalRenderSubmissionInputFromPreparation(preparation, confirmation);
    let principalId: string;
    try { principalId = this.requirePrincipalId("J18 render submission preparation"); }
    catch { throw new MediaOperationNotAdmittedError("media.operation.action.submit-render"); }
    if (input.authenticatedContext.tenantId !== this.tenantId
      || input.authenticatedContext.principalId !== principalId) {
      throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
    }
    return createFinalRenderJobSubmission(input);
  }

  /**
   * Submit the immutable canonical render intent through the existing job route.
   * This records admission only; the host job owns rendering and publication.
   */
  public submitFinalRenderJob(
    input: FinalRenderJobSubmissionInput,
    signal?: AbortSignal,
  ): Promise<FinalRenderJobSubmissionResult> {
    const scopedSubmitter: CanonicalFinalRenderJobSubmitPort = {
      submitJob: (request, submitSignal) => {
        let principalId: string;
        try {
          principalId = this.requirePrincipalId("render job submit");
        } catch {
          throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
        }
        if (input.authenticatedContext.tenantId !== this.tenantId
          || input.authenticatedContext.principalId !== principalId) {
          throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
        }
        return this.submitCanonicalFinalRenderJob(request, submitSignal);
      },
    };
    return orchestrateFinalRenderJob(input, scopedSubmitter, signal);
  }

  private get tenantId(): string {
    return this.transport.tenantId;
  }

  private requirePrincipalId(operation: string): string {
    const value = Object.entries(this.transport.callerDefaultHeaders())
      .find(([name]) => name.toLowerCase() === "x-principal-id")?.[1];
    const principalId = safeIdentityHeader("principalId", value);
    if (!principalId) throw new Error(`Canonical ${operation} require the caller's X-Principal-Id scope header.`);
    return principalId;
  }

  private assertJobScope(job: CanonicalProcessingJob, principalId: string): CanonicalProcessingJob {
    if (job.tenantId !== this.tenantId || job.principalId !== principalId) {
      throw new TypeError("Canonical Media job response is outside the caller's tenant and principal scope.");
    }
    return job;
  }

  private assertArtifactScope(artifact: CanonicalMediaArtifact, principalId: string): CanonicalMediaArtifact {
    if (artifact.tenantId !== this.tenantId || artifact.principalId !== principalId) {
      throw new TypeError("Canonical Media artifact response is outside the caller's tenant and principal scope.");
    }
    return artifact;
  }

  private assertSessionScope(session: CanonicalStreamSession, principalId: string): CanonicalStreamSession {
    if (session.tenantId !== this.tenantId || session.principalId !== principalId) {
      throw new TypeError("Canonical Media stream session is outside the caller's tenant and principal scope.");
    }
    return session;
  }

  /** POST /api/v1/jobs — submit with the contract-required idempotency key. */
  public async submitJob(
    request: SubmitMediaJobRequest,
    signal?: AbortSignal,
  ): Promise<CanonicalProcessingJob> {
    const principalId = this.requirePrincipalId("job submit");
    const allowed = new Set(["requestId", "correlationId", "artifactId", "jobType",
      "providerHint", "parameters", "idempotencyKey"]);
    if (!request || Object.keys(request).some((key) => !allowed.has(key))) {
      throw new Error("Job submit contains fields outside the canonical request.");
    }
    const idempotencyKey = safeIdentityHeader("idempotencyKey", request.idempotencyKey);
    if (!idempotencyKey) throw new Error("idempotencyKey is required by the declared HTTP contract.");
    if (!JOB_TYPES.has(request.jobType)) throw new Error("jobType is outside the runtime enum.");
    const body = {
      requestId: safeIdentityHeader("requestId", request.requestId),
      tenantId: this.tenantId,
      principalId,
      correlationId: safeIdentityHeader("correlationId", request.correlationId),
      artifactId: safeIdentityHeader("artifactId", request.artifactId),
      jobType: request.jobType,
      ...(request.providerHint === undefined ? {} : { providerHint: request.providerHint }),
      parameters: request.parameters ?? {},
    };
    if (!body.requestId || !body.correlationId || !body.artifactId) {
      throw new Error("requestId, correlationId and artifactId are required.");
    }
    let job: CanonicalProcessingJob;
    let dispatched = false;
    let requestId: string | undefined;
    try {
      job = await this.transport.request(
        "POST", canonicalMediaHttpRoutes.submitJob, body,
        { parse: parseCanonicalProcessingJob }, signal,
        { "Idempotency-Key": idempotencyKey },
        (id) => { dispatched = true; requestId = id; },
      );
      this.assertJobScope(job, principalId);
      if (job.requestId !== body.requestId || job.artifactId !== body.artifactId || job.jobType !== body.jobType) {
        throw new TypeError("Canonical Media job response does not bind the submitted request identity and operation.");
      }
    } catch (failure) {
      // A post-dispatch abort is OUTCOME_UNKNOWN — never a clean failure that
      // invites a duplicate submit.
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError("/api/v1/jobs", failure, { requestId, requestKey: idempotencyKey });
      }
      throw failure;
    }
    return job;
  }

  /** Submit the exact PXD-291 request; an acknowledgement establishes admission only. */
  public async submitTranscodeJob(
    request: CanonicalTranscodeJobRequest,
    signal?: AbortSignal,
  ): Promise<{ readonly jobId: string; readonly requestFingerprint: string }> {
    const route = canonicalMediaHttpRoutes.submitFinalRenderJob;
    const requestId = request?.requestId;
    let body: string;
    try {
      this.requirePrincipalId("transcode job submit");
      if (typeof requestId !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(requestId)
        || request.operationRef !== "media.operation.job.submit.v1"
        || request.targetOperationRef !== "media.operation.capability.media-deliver-transcode") throw new Error();
      body = JSON.stringify(request);
    } catch {
      throw new MediaOperationNotAdmittedError("media.deliver.transcode");
    }
    let dispatched = false;
    try {
      return await this.transport.fetchRawMutation(
        `${this.transport.baseUrl}${route}`, { method: "POST", body },
        { "X-Request-ID": requestId, "Content-Type": "application/json" },
        async response => {
          const value: unknown = await response.json();
          if (!value || typeof value !== "object" || Array.isArray(value)) throw new TypeError("Invalid transcode response.");
          const result = value as Record<string, unknown>;
          if (result.requestId !== requestId || result.operationRef !== "media.operation.capability.media-deliver-transcode"
            || result.operationVersion !== 1) throw new TypeError("Transcode response does not bind the request.");
          if (response.status === 422 && result.outcome === "REJECTED") {
            throw new MediaOperationNotAdmittedError("media.deliver.transcode");
          }
          const receipt = result.durableAdmissionReceipt as Record<string, unknown> | undefined;
          if (response.status !== 202 || result.outcome !== "REQUEST_ACKNOWLEDGED" || !receipt
            || typeof receipt.jobId !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(receipt.jobId)
            || typeof receipt.requestFingerprint !== "string" || !/^sha256:[0-9a-f]{64}$/u.test(receipt.requestFingerprint)
            || receipt.attemptNumber !== 1 || receipt.snapshotSchemaVersion !== "media.transcode-submission-snapshot.v1") {
            throw new TypeError("Transcode admission is unconfirmed.");
          }
          return { jobId: receipt.jobId, requestFingerprint: receipt.requestFingerprint };
        }, signal, () => { dispatched = true; },
      );
    } catch (failure) {
      if (failure instanceof MediaOperationNotAdmittedError) throw failure;
      if (dispatched) throw new MediaOperationAmbiguousError(route, failure, { requestId, requestKey: requestId });
      throw new MediaOperationNotAdmittedError("media.deliver.transcode");
    }
  }

  /**
   * POST /api/v2/jobs — submit the exact canonical recorder DTO. The route's
   * stable body requestId is the idempotency identity; tenant and principal
   * are supplied only by this client's authenticated transport configuration.
   * Typed 202/422/503 bodies are returned intact for the recorder response
   * parser to validate. Any malformed or unexpected dispatched response is
   * ambiguous and must be reconciled using the same request identity.
   */
  private async submitCanonicalFinalRenderJob(
    request: CanonicalFinalRenderJobSubmitRequest,
    signal?: AbortSignal,
  ): Promise<unknown> {
    const route = canonicalMediaHttpRoutes.submitFinalRenderJob;
    let stableRequestId: string;
    let serializedBody: string;
    try {
      this.requirePrincipalId("render job submit");
      stableRequestId = safeIdentityHeader("requestId", request?.requestId) ?? "";
      if (!/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(stableRequestId)) {
        throw new Error("Canonical render requestId is invalid.");
      }
      // Capture the exact DTO before asynchronous token acquisition.
      serializedBody = JSON.stringify(request);
      if (typeof serializedBody !== "string") throw new Error("Canonical render request is not serializable.");
    } catch {
      throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
    }

    let dispatched = false;
    let transportRequestId: string | undefined;
    try {
      return await this.transport.fetchRawMutation(
        `${this.transport.baseUrl}${route}`,
        { method: "POST", body: serializedBody },
        { "X-Request-ID": stableRequestId, "Content-Type": "application/json" },
        async (response) => {
          const expectedOutcome = response.status === 202 ? "REQUEST_ACKNOWLEDGED"
            : response.status === 422 ? "REJECTED"
              : response.status === 503 ? "UNKNOWN_OUTCOME" : undefined;
          if (expectedOutcome !== undefined) {
            const value: unknown = await response.json();
            const outcome = value && typeof value === "object" && !Array.isArray(value)
              ? (value as Record<string, unknown>).outcome : undefined;
            if (outcome !== expectedOutcome) {
              throw new TypeError(`Canonical render HTTP ${response.status} response outcome is invalid.`);
            }
            return value;
          }
          if (!response.ok) throw await this.transport.errorFromResponse(response);
          throw new TypeError(`Canonical render submit returned unexpected HTTP ${response.status}.`);
        },
        signal,
        (id) => { dispatched = true; transportRequestId = id; },
      );
    } catch (failure) {
      if (dispatched && isDefinitiveClientRejection(failure)) {
        throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
      }
      if (dispatched) {
        throw new MediaOperationAmbiguousError(route, failure, {
          requestId: transportRequestId ?? stableRequestId,
          requestKey: stableRequestId,
        });
      }
      throw new MediaOperationNotAdmittedError("media.operation.action.submit-render");
    }
  }

  /** GET /api/v1/jobs/{jobId} — scope-verified point-in-time job read. */
  public async getJob(jobId: string, signal?: AbortSignal): Promise<CanonicalProcessingJob> {
    return this.readJob(jobId, undefined, signal);
  }

  /**
   * GET /api/v1/jobs/{jobId}?requestId=... — exact request-bound readback for
   * recovery when the caller has the accepted request identity. The optional
   * query is an existing read-only route contract; it does not authorize replay.
   */
  public async getJobByRequest(
    jobId: string,
    requestId: string,
    signal?: AbortSignal,
  ): Promise<CanonicalProcessingJob> {
    const requestedRequestId = safeIdentityHeader("requestId", requestId);
    if (!requestedRequestId || requestedRequestId.length > 255) {
      throw new Error("Canonical job requestId must contain between 1 and 255 visible characters.");
    }
    return this.readJob(jobId, requestedRequestId, signal);
  }

  /**
   * GET /api/v2/jobs/{jobId} — verify the exact RENDER job identity and return
   * only its point-in-time status. This method does not interpret `result` or
   * turn COMPLETED into a publication claim.
   */
  public async getFinalRenderJobStatus(
    jobId: string,
    expectedRequestId: string,
    expectedRequestFingerprint: string,
    signal?: AbortSignal,
  ): Promise<CanonicalJobStatus> {
    const principalId = this.requirePrincipalId("final-render job reads");
    const requestedJobId = safePathSegment("jobId", jobId);
    const requestId = safeIdentityHeader("requestId", expectedRequestId);
    if (!requestId || !/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(requestId)) {
      throw new Error("Canonical final-render requestId is invalid.");
    }
    if (!/^sha256:[a-f0-9]{64}$/u.test(expectedRequestFingerprint)) {
      throw new Error("Canonical final-render requestFingerprint must be sha256:<hex>.");
    }
    return this.transport.request(
      "GET",
      canonicalMediaHttpRoutes.getFinalRenderJob.replace("{jobId}", encodeURIComponent(requestedJobId)),
      undefined,
      {
        parse: (input) => parseCanonicalFinalRenderJobStatus(input, {
          tenantId: this.tenantId,
          principalId,
          jobId: requestedJobId,
          requestId,
          requestFingerprint: expectedRequestFingerprint,
        }),
      },
      signal,
    );
  }

  /**
   * GET /api/v2/jobs/{jobId} — parse the source-defined PDP-1 inspect-job
   * envelope and expose recorderRenderResult only when the host readback
   * declares PUBLISHED and all result/job/scope joins agree. The SDK validates
   * the host's projection; it does not mint or independently establish the
   * read authority, registration receipt, source-rights authority, or fencing.
   */
  public async getFinalRenderJobReadback(
    jobId: string,
    expectedRequestId: string,
    expectedRequestFingerprint: string,
    signal?: AbortSignal,
  ): Promise<CanonicalFinalRenderJobReadback> {
    const principalId = this.requirePrincipalId("final-render job readbacks");
    const requestedJobId = safePathSegment("jobId", jobId);
    const requestId = safeIdentityHeader("requestId", expectedRequestId);
    if (!requestId || !/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(requestId)) {
      throw new Error("Canonical final-render requestId is invalid.");
    }
    if (!/^sha256:[a-f0-9]{64}$/u.test(expectedRequestFingerprint)) {
      throw new Error("Canonical final-render requestFingerprint must be sha256:<hex>.");
    }
    const response = await this.transport.fetchRaw(
      canonicalMediaHttpRoutes.getFinalRenderJob.replace("{jobId}", encodeURIComponent(requestedJobId)),
      { method: "GET", headers: { Accept: "application/json" } },
      signal,
    );
    if (response.status !== 200 && response.status !== 404) {
      throw await this.transport.errorFromResponse(response);
    }
    const input: unknown = await response.json();
    const readback = await parseCanonicalFinalRenderJobReadback(input, {
      tenantId: this.tenantId,
      principalId,
      jobId: requestedJobId,
      requestId,
      requestFingerprint: expectedRequestFingerprint,
    });
    if (response.status === 404 && readback.outcome !== "NOT_FOUND_IN_CALLER_SCOPE"
      || response.status === 200 && readback.outcome === "NOT_FOUND_IN_CALLER_SCOPE") {
      throw new TypeError("PDP-1 inspect-job HTTP status does not match its typed observation outcome.");
    }
    return readback;
  }

  private async readJob(
    jobId: string,
    requestId: string | undefined,
    signal?: AbortSignal,
  ): Promise<CanonicalProcessingJob> {
    const principalId = this.requirePrincipalId("job reads");
    const requested = safePathSegment("jobId", jobId);
    const route = canonicalMediaHttpRoutes.getJob.replace("{jobId}", encodeURIComponent(requested));
    const path = requestId === undefined ? route : `${route}?requestId=${encodeURIComponent(requestId)}`;
    const job = await this.transport.request(
      "GET", path, undefined,
      { parse: parseCanonicalProcessingJob }, signal,
    );
    this.assertJobScope(job, principalId);
    if (job.jobId !== requested) {
      throw new TypeError("Canonical Media job response identity does not match the request.");
    }
    if (requestId !== undefined && job.requestId !== requestId) {
      throw new TypeError("Canonical Media job response requestId does not match the requested reconciliation identity.");
    }
    return job;
  }

  /** GET /api/v1/artifacts/{artifactId} — scoped metadata read only. */
  public async getArtifact(artifactId: string, signal?: AbortSignal): Promise<CanonicalMediaArtifact> {
    const principalId = this.requirePrincipalId("artifact reads");
    const requested = safePathSegment("artifactId", artifactId);
    const artifact = await this.transport.request(
      "GET", canonicalMediaHttpRoutes.getArtifact.replace("{artifactId}", encodeURIComponent(requested)), undefined,
      { parse: parseCanonicalMediaArtifact }, signal,
    );
    this.assertArtifactScope(artifact, principalId);
    if (artifact.artifactId !== requested) {
      throw new TypeError("Canonical Media artifact response identity does not match the request.");
    }
    return artifact;
  }

  /**
   * GET /api/v1/jobs?limit=N — the only admitted pagination is the bounded
   * limit parameter; the contract declares no cursor, so none is offered.
   */
  public async listJobs(
    options: { readonly limit?: number; readonly signal?: AbortSignal } = {},
  ): Promise<CanonicalJobListResult> {
    const principalId = this.requirePrincipalId("job lists");
    const limit = options.limit ?? 100;
    if (!Number.isSafeInteger(limit) || limit < 1 || limit > 1000) {
      throw new Error("listJobs limit must be a safe integer in 1..1000 per the contract.");
    }
    return this.transport.request(
      "GET", `${canonicalMediaHttpRoutes.listJobs}?limit=${limit}`, undefined,
      { parse: (input: unknown) => parseCanonicalJobListResult(input, this.tenantId, principalId, limit) },
      options.signal,
    );
  }

  /**
   * GET /api/v1/projects — observe the exact host-authorized project page.
   * The workspace is a selector assertion only; identity, current Shared
   * membership, and per-project READ policy remain host responsibilities.
   */
  public async listProjects(
    workspaceId: string,
    pageToken?: string,
    signal?: AbortSignal,
  ): Promise<CanonicalProjectListResult> {
    const requestedWorkspaceId = projectListOpaqueId(workspaceId, "request workspaceId", 128);
    if (pageToken !== undefined) projectListOpaqueId(pageToken, "request pageToken", 2048);
    const query = new URLSearchParams({ workspaceId: requestedWorkspaceId });
    if (pageToken !== undefined) query.set("pageToken", pageToken);

    // The configured principal header is used only as an optional local
    // response-scope assertion. The dedicated transport above never sends it.
    const configuredPrincipalId = new Headers(this.transport.callerDefaultHeaders()).get("X-Principal-Id") ?? undefined;
    if (configuredPrincipalId !== undefined
      && !PROJECT_LIST_OPAQUE_ID.test(configuredPrincipalId)) {
      throw new Error("Canonical project-list local principal assertion must be an opaque identity.");
    }

    return this.projectListTransport.request(
      "GET",
      `${canonicalMediaHttpRoutes.listProjects}?${query.toString()}`,
      undefined,
      {
        parse: (input) => parseCanonicalProjectListResult(input, {
          tenantId: this.transport.tenantId,
          workspaceId: requestedWorkspaceId,
          ...(configuredPrincipalId === undefined ? {} : { principalId: configuredPrincipalId }),
        }, 200),
        parseWithStatus: (input, status) => parseCanonicalProjectListResult(input, {
          tenantId: this.transport.tenantId,
          workspaceId: requestedWorkspaceId,
          ...(configuredPrincipalId === undefined ? {} : { principalId: configuredPrincipalId }),
        }, status),
      },
      signal,
    );
  }

  /** GET /api/v1/lifecycle-events — bounded, replayable native records; this call never advances the checkpoint. */
  public async listLifecycleEvents(
    options: { readonly limit?: number; readonly cursor?: string; readonly signal?: AbortSignal } = {},
  ): Promise<CanonicalLifecycleEventPage> {
    this.requirePrincipalId("lifecycle event reads");
    const limit = options.limit ?? 50;
    if (!Number.isSafeInteger(limit) || limit < 1 || limit > 100) {
      throw new Error("listLifecycleEvents limit must be a safe integer in 1..100.");
    }
    const cursor = options.cursor === undefined ? "" : requiredOpaqueToken(options.cursor, "Lifecycle cursor");
    const query = new URLSearchParams({ limit: String(limit) });
    if (cursor) query.set("cursor", cursor);
    return this.transport.request(
      "GET", `${canonicalMediaHttpRoutes.listLifecycleEvents}?${query.toString()}`, undefined,
      { parse: (input: unknown) => parseCanonicalLifecycleEventPage(input, limit, cursor) }, options.signal,
    );
  }

  /** GET /api/v1/lifecycle-events/checkpoint — reads only the fixed principal-scoped group checkpoint. */
  public async getLifecycleCheckpoint(signal?: AbortSignal): Promise<CanonicalLifecycleCheckpoint> {
    this.requirePrincipalId("lifecycle checkpoint reads");
    return this.transport.request("GET", canonicalMediaHttpRoutes.getLifecycleCheckpoint, undefined,
      { parse: parseCanonicalLifecycleCheckpoint }, signal);
  }

  /** PUT /api/v1/lifecycle-events/checkpoint — ACKs exactly the receipt range using its page version. */
  public async acknowledgeLifecycleEvents(
    request: CanonicalLifecycleCheckpointAck,
    signal?: AbortSignal,
  ): Promise<CanonicalLifecycleCheckpoint> {
    this.requirePrincipalId("lifecycle checkpoint ACK");
    const expectedVersion = request?.expectedVersion;
    if (!Number.isSafeInteger(expectedVersion) || expectedVersion < 0 || expectedVersion >= Number.MAX_SAFE_INTEGER) {
      throw new Error("Lifecycle checkpoint ACK must contain an incrementable safe expectedVersion.");
    }
    const deliveryReceipt = requiredOpaqueToken(request.deliveryReceipt, "Lifecycle delivery receipt");
    const path = canonicalMediaHttpRoutes.acknowledgeLifecycleEvents;
    let transportRequestId: string | undefined;
    try {
      return await this.transport.request("PUT", path,
        { expectedVersion, deliveryReceipt },
        { parse: (input: unknown) => {
          const checkpoint = parseCanonicalLifecycleCheckpoint(input);
          // An exact replay can return the current checkpoint after additional ranges have been acknowledged.
          if (checkpoint.version <= expectedVersion) {
            throw new TypeError("Lifecycle checkpoint ACK did not advance beyond its expectedVersion.");
          }
          return checkpoint;
        } }, signal, undefined, (id) => { transportRequestId = id; });
    } catch (failure) {
      if (transportRequestId !== undefined && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(path, failure, { requestId: transportRequestId });
      }
      throw failure;
    }
  }

  /** GET /api/v1/jobs/by-lifecycle-ref/{aggregateRef}; returns no raw canonical job identifier. */
  public async getJobByLifecycleRef(aggregateRef: string, signal?: AbortSignal): Promise<CanonicalLifecycleJobReadback> {
    this.requirePrincipalId("lifecycle job readback");
    const requested = safeIdentityHeader("aggregateRef", aggregateRef);
    if (!requested || !R1_ALIAS.test(requested)) throw new Error("aggregateRef must be a public r1 alias.");
    const path = canonicalMediaHttpRoutes.getJobByLifecycleRef
      .replace("{aggregateRef}", encodeURIComponent(requested));
    const result = await this.transport.request("GET", path, undefined,
      { parse: parseCanonicalLifecycleJobReadback }, signal);
    if (result.aggregateRef !== requested) throw new TypeError("Lifecycle job readback alias does not match the request.");
    return result;
  }

  /** POST /api/v1/jobs/{jobId}/cancel — durable request; finality remains on the job. */
  public async cancelJob(
    jobId: string,
    request: CancelCanonicalJobRequest,
    signal?: AbortSignal,
  ): Promise<CanonicalJobCancellationResponse> {
    const principalId = this.requirePrincipalId("job cancellation");
    const requested = safePathSegment("jobId", jobId);
    const allowed = new Set(["requestId", "expectedJobVersion", "reason"]);
    if (!request || Object.keys(request).some((key) => !allowed.has(key))) {
      throw new Error("Job cancellation contains fields outside the canonical request.");
    }
    const requestId = safeIdentityHeader("requestId", request.requestId);
    if (!requestId || !/^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u.test(requestId)) {
      throw new Error("Job cancellation requestId must be a bounded opaque identity.");
    }
    if (!Number.isSafeInteger(request.expectedJobVersion) || request.expectedJobVersion < 1) {
      throw new Error("expectedJobVersion must be a positive safe integer.");
    }
    const reason = request.reason ?? "USER_REQUEST";
    if (!CANCELLATION_REASONS.has(reason)) {
      throw new Error("Job cancellation reason is outside the canonical enum.");
    }
    const path = canonicalMediaHttpRoutes.cancelJob.replace("{jobId}", encodeURIComponent(requested));
    let dispatched = false;
    let transportRequestId: string | undefined;
    let response: CanonicalJobCancellationResponse;
    try {
      response = await this.transport.request(
        "POST", path,
        { requestId, expectedJobVersion: request.expectedJobVersion, reason },
        { parse: parseCanonicalJobCancellationResponse }, signal,
        { "Idempotency-Key": requestId },
        (id) => { dispatched = true; transportRequestId = id; },
      );
      this.assertJobScope(response.job, principalId);
      if (response.job.jobId !== requested || response.requestId !== requestId
        || response.cancellationRequestId !== requestId) {
        throw new TypeError("Canonical Media cancellation response identity does not match the request.");
      }
    } catch (failure) {
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(path, failure, {
          requestId,
          requestKey: requestId,
        });
      }
      throw failure;
    }
    return response;
  }

  /**
   * POST /api/v1/streams — open a session and receive the one-time token.
   * The contract has no durable replay receipt, so a lost acknowledgement is
   * OUTCOME_UNKNOWN and must not be retried automatically.
   */
  public async openStream(
    request: OpenMediaStreamRequest,
    signal?: AbortSignal,
  ): Promise<CanonicalStreamRegistration> {
    return this.openStreamAt(canonicalMediaHttpRoutes.openStream, request, signal);
  }

  /** Open the server-pinned source at sequence zero. Connect before pulling a batch. */
  public async openCaptureStream(
    request: OpenMediaCaptureStreamRequest, signal?: AbortSignal,
  ): Promise<CanonicalStreamRegistration> {
    return this.openStreamAt(canonicalMediaHttpRoutes.openCaptureStream, request, signal);
  }

  private async openStreamAt(
    route: typeof canonicalMediaHttpRoutes.openStream | typeof canonicalMediaHttpRoutes.openCaptureStream,
    request: OpenMediaStreamRequest | OpenMediaCaptureStreamRequest, signal?: AbortSignal,
  ): Promise<CanonicalStreamRegistration> {
    const principalId = this.requirePrincipalId("stream open");
    const allowed = new Set(["correlationId", "streamKind", "providerHint",
      "maximumBufferedBytes", "leaseDuration", "metadata"]);
    const capture = route === canonicalMediaHttpRoutes.openCaptureStream;
    if (capture) {
      allowed.add("clockDomainRef");
      allowed.add("governanceContext");
    }
    if (!request || Object.keys(request).some((key) => !allowed.has(key))) {
      throw new Error("Stream open contains fields outside the canonical request.");
    }
    if (!STREAM_KINDS.has(request.streamKind)) throw new Error("streamKind is outside the runtime enum.");
    if (!Number.isSafeInteger(request.maximumBufferedBytes)
      || request.maximumBufferedBytes < 1 || request.maximumBufferedBytes > 1_073_741_824) {
      throw new Error("maximumBufferedBytes must be a safe integer in 1..1GiB per the contract.");
    }
    if (!request.leaseDuration.trim()) throw new Error("leaseDuration ISO-8601 duration is required.");
    const correlationId = safeIdentityHeader("correlationId", request.correlationId);
    if (!correlationId) throw new Error("correlationId is required.");
    const { clockDomainRef, governanceContext } = capture ? request as OpenMediaCaptureStreamRequest : {};
    if (capture && (request.streamKind === "MULTIMODAL"
      || (clockDomainRef != null && (typeof clockDomainRef !== "string"
        || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(clockDomainRef))))) {
      throw new TypeError("Capture requires AUDIO or VIDEO and a valid clockDomainRef.");
    }
    const body = {
      ...(capture ? { clockDomainRef, governanceContext } : {}),
      tenantId: this.tenantId,
      principalId,
      correlationId,
      streamKind: request.streamKind,
      ...(request.providerHint === undefined ? {} : { providerHint: request.providerHint }),
      maximumBufferedBytes: request.maximumBufferedBytes,
      leaseDuration: request.leaseDuration,
      metadata: request.metadata ?? {},
    };
    const parser: RuntimeParser<CanonicalStreamRegistration> = {
      parse: (input: unknown) => {
        const value = asRecord(input, "Canonical Media stream registration");
        if (Object.keys(value).some((key) => key !== "session" && key !== "connectionToken")
          || !Object.hasOwn(value, "session") || !Object.hasOwn(value, "connectionToken")) {
          throw new TypeError("Canonical Media stream registration fields do not match the runtime DTO.");
        }
        const token = value.connectionToken;
        if (typeof token !== "string" || token.length < 32) {
          throw new TypeError("Canonical Media stream registration connectionToken must be >= 32 chars.");
        }
        return { session: parseCanonicalStreamSession(value.session), connectionToken: token };
      },
    };
    let registration: CanonicalStreamRegistration;
    let dispatched = false;
    let requestId: string | undefined;
    try {
      registration = await this.transport.request(
        "POST", route, body, { parseWithStatus: (input, status) => {
          if (capture && status !== 201) throw new TypeError("Expected capture registration status 201.");
          return parser.parse(input);
        } }, signal, {},
        (id) => { dispatched = true; requestId = id; },
      );
      const opened = this.assertSessionScope(registration.session, principalId);
      if (opened.streamKind !== body.streamKind || opened.maximumBufferedBytes !== body.maximumBufferedBytes
        || opened.state !== "OPEN" || opened.lastSequence !== -1 || opened.bufferedBytes !== 0
        || opened.acknowledgementRevision !== 0 || opened.finality !== "NONE") {
        throw new TypeError("Canonical Media stream registration does not bind the requested stream and initial checkpoint.");
      }
    } catch (failure) {
      if (capture && failure instanceof MediaClientError && failure.statusCode === 503
        && failure.detail.code === "CAPTURE_UNAVAILABLE") throw failure;
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(route, failure, { requestId });
      }
      throw failure;
    }
    return registration;
  }

  /** Pull once. Explicit recovery first requires durable progress past the uncertain sequence. */
  public async captureStreamBatch(
    sessionId: string, connectionToken: string, position: number | CaptureStreamRecovery, signal?: AbortSignal,
  ): Promise<StreamCaptureBatchResult> {
    const principal = this.requirePrincipalId("stream capture");
    const requested = safePathSegment("sessionId", sessionId);
    const token = this.requireStreamToken(connectionToken);
    let sequence: number;
    if (typeof position === "number") {
      sequence = position;
    } else {
      const { resumeAfter, attemptedSequence } = position;
      const before = this.assertSessionScope(parseCanonicalStreamSession(resumeAfter), principal);
      const pin = before.metadata["capture.grpc.versionDigest"];
      if (before.sessionId !== requested || before.streamKind === "MULTIMODAL"
        || before.state !== "CONNECTED" || before.closedAt !== null || before.finality !== "NONE"
        || typeof pin !== "string" || !/^[a-f0-9]{64}$/u.test(pin)
        || !Number.isSafeInteger(attemptedSequence) || attemptedSequence !== before.lastSequence + 1) {
        throw new TypeError("Invalid capture recovery checkpoint or attempted sequence.");
      }
      // A GET failure is not an ambiguous mutation. Keep it outside the dispatch catch.
      const current = await this.getStream(requested, signal);
      const progress = current.lastSequence - before.lastSequence;
      if (current.state !== "CONNECTED" || current.closedAt !== null || current.finality !== "NONE"
        || current.streamKind !== before.streamKind || current.providerId !== before.providerId
        || current.createdAt !== before.createdAt || current.maximumBufferedBytes !== before.maximumBufferedBytes
        || current.metadata["capture.grpc.versionDigest"] !== pin
        || current.reconnectCount !== before.reconnectCount || current.leaseExpiresAt !== before.leaseExpiresAt
        || !(Date.parse(current.leaseExpiresAt) > Date.now()) || current.bufferedBytes >= current.maximumBufferedBytes
        || progress < 1 || progress > 128 || current.version <= before.version
        || current.acknowledgementRevision - before.acknowledgementRevision !== progress) {
        throw new Error("Capture progress is unconfirmed or the session changed. No batch was sent.");
      }
      sequence = current.lastSequence + 1;
    }
    if (!Number.isSafeInteger(sequence) || sequence < 0) throw new TypeError("Invalid capture sequence.");
    const route = canonicalMediaHttpRoutes.captureStreamBatch
      .replace("{sessionId}", encodeURIComponent(requested)).replace("{sequence}", String(sequence));
    let requestId: string | undefined;
    try {
      return await this.transport.request("POST", route, undefined, {
        parseWithStatus(input, status) {
          if (status !== 200) throw new TypeError("Expected capture batch status 200.");
          return parseStreamCaptureBatchResult(input);
        },
      }, signal, { "X-Stream-Token": token }, id => { requestId = id; });
    } catch (failure) {
      if (failure instanceof MediaClientError && (
        failure.statusCode === 409 && failure.detail.code === "MEDIA_STATE_CONFLICT"
        || failure.statusCode === 404 && failure.detail.code === "STREAM_NOT_FOUND"
        || failure.statusCode === 503 && failure.detail.code === "CAPTURE_UNAVAILABLE")) throw failure;
      if (requestId !== undefined && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(route, failure, { requestId });
      }
      throw failure;
    }
  }

  /** GET /api/v1/streams/{sessionId} — session read without the token. */
  public async getStream(
    sessionId: string, signal?: AbortSignal,
  ): Promise<CanonicalStreamSession> {
    const principalId = this.requirePrincipalId("stream reads");
    const requested = safePathSegment("sessionId", sessionId);
    const session = await this.transport.request(
      "GET", `/api/v1/streams/${encodeURIComponent(requested)}`, undefined,
      { parse: parseCanonicalStreamSession }, signal,
    );
    this.assertSessionScope(session, principalId);
    if (session.sessionId !== requested) {
      throw new TypeError("Canonical Media stream session identity does not match the request.");
    }
    return session;
  }

  /**
   * POST /api/v1/streams/{sessionId}/connect — attach or reconnect with the
   * one-time token. The contract declares no replay-safe idempotency; a
   * post-dispatch abort is OUTCOME_UNKNOWN, never retried.
   */
  public async connectStream(
    sessionId: string, connectionToken: string, signal?: AbortSignal,
  ): Promise<CanonicalStreamSession> {
    const principalId = this.requirePrincipalId("stream connect");
    const requested = safePathSegment("sessionId", sessionId);
    const token = this.requireStreamToken(connectionToken);
    let session: CanonicalStreamSession;
    let dispatched = false;
    let requestId: string | undefined;
    try {
      session = await this.transport.request(
        "POST", `/api/v1/streams/${encodeURIComponent(requested)}/connect`, {},
        { parse: parseCanonicalStreamSession }, signal,
        { "X-Stream-Token": token },
        (id) => { dispatched = true; requestId = id; },
      );
      this.assertSessionScope(session, principalId);
      if (session.sessionId !== requested) {
        throw new TypeError("Canonical Media stream connect response identity does not match the request.");
      }
      if (session.state !== "CONNECTED" || session.finality !== "NONE" || session.closedAt !== null) {
        throw new TypeError("Canonical Media stream connect response does not confirm an active resumable session.");
      }
    } catch (failure) {
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(`/api/v1/streams/${requested}/connect`, failure, { requestId });
      }
      throw failure;
    }
    return session;
  }

  /**
   * POST /api/v1/streams/{sessionId}/frames/{sequence} — ordered frame
   * submit with the contract-required idempotency scope
   * (tenantId|sessionId|sequence). A post-dispatch abort is OUTCOME_UNKNOWN.
   */
  public async submitStreamFrame(
    sessionId: string,
    connectionToken: string,
    sequence: number,
    frame: Blob,
    options: { readonly endOfStream?: boolean; readonly signal?: AbortSignal } = {},
  ): Promise<CanonicalStreamAck> {
    this.requirePrincipalId("stream frame submit");
    const requested = safePathSegment("sessionId", sessionId);
    const token = this.requireStreamToken(connectionToken);
    if (!Number.isSafeInteger(sequence) || sequence < 0) {
      throw new Error("sequence must be a non-negative safe integer per the contract.");
    }
    if (!(frame instanceof Blob)) throw new Error("frame must be a Blob of bounded wire bytes.");
    if (frame.size > 16 * 1024 * 1024) {
      throw new Error("frame payload exceeds the bounded wire size.");
    }
    const headers = {
      "Content-Type": "application/octet-stream",
      "X-Stream-Token": token,
      ...(options.endOfStream ? { "X-End-Of-Stream": "true" } : {}),
    };
    let dispatched = false;
    let requestId: string | undefined;
    try {
      const acknowledgement = await this.transport.fetchRawMutation(
        `${this.transport.baseUrl}/api/v1/streams/${encodeURIComponent(requested)}/frames/${sequence}`,
        { method: "POST", body: frame },
        headers,
        async (response) => {
          if (!response.ok) throw await this.transport.errorFromResponse(response);
          const ack = parseCanonicalStreamAck(await response.json());
          if (ack.acceptedSequence !== sequence) {
            throw new TypeError("Canonical Media stream acknowledgement did not match the submitted sequence.");
          }
          return ack;
        },
        options.signal,
        (id) => { dispatched = true; requestId = id; },
      );
      return acknowledgement;
    } catch (failure) {
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(
          `/api/v1/streams/${requested}/frames/${sequence}`, failure, { requestId });
      }
      throw failure;
    }
  }

  /** POST /api/v1/streams/{sessionId}/close — terminal close with the token. */
  public async closeStream(
    sessionId: string, connectionToken: string, signal?: AbortSignal,
  ): Promise<CanonicalStreamSession> {
    const principalId = this.requirePrincipalId("stream close");
    const requested = safePathSegment("sessionId", sessionId);
    const token = this.requireStreamToken(connectionToken);
    let session: CanonicalStreamSession;
    let dispatched = false;
    let requestId: string | undefined;
    try {
      session = await this.transport.request(
        "POST", `/api/v1/streams/${encodeURIComponent(requested)}/close`, {},
        { parse: parseCanonicalStreamSession }, signal,
        { "X-Stream-Token": token },
        (id) => { dispatched = true; requestId = id; },
      );
      this.assertSessionScope(session, principalId);
      if (session.sessionId !== requested) {
        throw new TypeError("Canonical Media stream close response identity does not match the request.");
      }
      if ((session.state !== "CLOSED" && session.state !== "FAILED") || session.closedAt === null) {
        throw new TypeError("Canonical Media stream close response did not confirm a terminal session.");
      }
    } catch (failure) {
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError(`/api/v1/streams/${requested}/close`, failure, { requestId });
      }
      throw failure;
    }
    return session;
  }

  /**
   * No stream watch route exists; native lifecycle pulls remain separate from per-stream watch.
   */
  public watchStream(_sessionId: string): Promise<never> {
    return Promise.reject(new MediaOperationNotAdmittedError("media.stream.watch"));
  }

  /** No check-outcome route exists; job status reads go through getJob. */
  public checkOutcome(_operationId: string): Promise<never> {
    return Promise.reject(new MediaOperationNotAdmittedError("media.operation.check-outcome"));
  }

  /** No job-list cursor pagination exists in the contract; use listJobs({limit}). */
  public listJobsPage(_cursor: string): Promise<never> {
    return Promise.reject(new MediaOperationNotAdmittedError("media.job.list-cursor"));
  }

  /**
   * PDP-1's seven-dimension status observation has no admitted route. getJob
   * remains a point-in-time read of the runtime ProcessingJob projection only.
   */
  public readJobStatusDimensions(_jobId: string): Promise<never> {
    return Promise.reject(new MediaOperationNotAdmittedError("media.operation.job-status.read-dimensions.v1"));
  }

  private requireStreamToken(connectionToken: string): string {
    const token = safeIdentityHeader("connectionToken", connectionToken);
    if (!token || token.length < 32) {
      throw new Error("connectionToken must be the one-time token returned by openStream.");
    }
    return token;
  }
}

export function createMediaCanonicalClient(
  config: MediaTransportConfig,
): MediaCanonicalClient {
  return new MediaCanonicalClient(config);
}
