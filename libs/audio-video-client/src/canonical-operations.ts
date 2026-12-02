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
import { submitFinalRenderJob as orchestrateFinalRenderJob } from "./recorder-orchestrator.js";
import type {
  CanonicalFinalRenderJobSubmitPort,
  CanonicalFinalRenderJobSubmitRequest,
  FinalRenderJobSubmissionInput,
  FinalRenderJobSubmissionResult,
} from "./recorder-orchestrator.js";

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

export type CanonicalLifecycleEventType = MediaLifecycleEventType;
export type CanonicalPublicLifecycleEvent = MediaPublicLifecycleEvent;
export type CanonicalNativeLifecycleFeedRecord = MediaNativeLifecycleFeedRecord;
export type CanonicalLifecycleEventPage = MediaLifecycleEventPage;
export type CanonicalLifecycleCheckpoint = MediaLifecycleCheckpoint;
export type CanonicalLifecycleCheckpointAck = LifecycleCheckpointAck;
export type CanonicalLifecycleJobReadback = MediaLifecycleJobReadback;
export type CanonicalTranscodeResult = MediaTranscodeResult;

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

function requiredDateTime(value: unknown, label: string): string {
  const match = typeof value === "string"
    ? /^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?([Zz]|[+-]\d{2}:\d{2})$/u.exec(value)
    : null;
  if (!match) throw new TypeError(`Canonical Media job ${label} must be an RFC 3339 date-time.`);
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
    throw new TypeError(`Canonical Media job ${label} must be an RFC 3339 date-time.`);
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
      throw new TypeError(`Canonical Media job ${label} must be an RFC 3339 date-time.`);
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

function parseCanonicalLifecycleEventPage(input: unknown, limit: number): CanonicalLifecycleEventPage {
  const value = asRecord(input, "Media lifecycle event page");
  exactFields(value, ["authorityRef", "records", "checkpointVersion"], ["nextCursor", "deliveryReceipt"], "Media lifecycle event page");
  if (!Array.isArray(value.records) || value.records.length > limit) throw new TypeError("Media lifecycle records exceed the requested limit.");
  const records = value.records.map(parseCanonicalNativeLifecycleFeedRecord);
  const nextCursor = value.nextCursor === undefined ? undefined : requiredBoundedText(value, "nextCursor", "Media lifecycle event page", 16384);
  const deliveryReceipt = value.deliveryReceipt === undefined ? undefined : requiredBoundedText(value, "deliveryReceipt", "Media lifecycle event page", 16384);
  if (records.length === 0 ? nextCursor !== undefined || deliveryReceipt !== undefined : !deliveryReceipt) {
    throw new TypeError("Media lifecycle page token presence does not match its records.");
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
  const closedAt = nullableText(value, "closedAt", "Canonical Media stream session");
  return {
    tenantId: requiredText(value, "tenantId", "Canonical Media stream session"),
    sessionId: requiredText(value, "sessionId", "Canonical Media stream session"),
    principalId: requiredText(value, "principalId", "Canonical Media stream session"),
    streamKind: streamKind as CanonicalStreamKind,
    providerId: requiredText(value, "providerId", "Canonical Media stream session"),
    state: state as CanonicalStreamState,
    lastSequence: requiredInt(value, "lastSequence", -1, "Canonical Media stream session"),
    bufferedBytes: requiredInt(value, "bufferedBytes", 0, "Canonical Media stream session"),
    maximumBufferedBytes: requiredInt(value, "maximumBufferedBytes", 1, "Canonical Media stream session", 1_073_741_824),
    reconnectCount: requiredInt(value, "reconnectCount", 0, "Canonical Media stream session"),
    leaseExpiresAt: requiredText(value, "leaseExpiresAt", "Canonical Media stream session"),
    createdAt: requiredText(value, "createdAt", "Canonical Media stream session"),
    updatedAt: requiredText(value, "updatedAt", "Canonical Media stream session"),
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

/**
 * Client bound to the canonical job and stream routes. The caller's
 * X-Principal-Id scope header is required, but it is routing scope. OpenAPI
 * permits bearer or API-key authentication; a principal header alone cannot
 * dispatch a request.
 */
export class MediaCanonicalClient {
  private readonly transport: MediaHttpTransport;

  public constructor(config: MediaTransportConfig) {
    this.transport = new MediaHttpTransport(config);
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
      { parse: (input: unknown) => parseCanonicalLifecycleEventPage(input, limit) }, options.signal,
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
    if (!request || !Number.isSafeInteger(request.expectedVersion) || request.expectedVersion < 0) {
      throw new Error("Lifecycle checkpoint ACK must contain a safe expectedVersion and opaque receipt.");
    }
    const deliveryReceipt = requiredOpaqueToken(request.deliveryReceipt, "Lifecycle delivery receipt");
    return this.transport.request("PUT", canonicalMediaHttpRoutes.acknowledgeLifecycleEvents,
      { expectedVersion: request.expectedVersion, deliveryReceipt },
      { parse: parseCanonicalLifecycleCheckpoint }, signal);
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
    const principalId = this.requirePrincipalId("stream open");
    const allowed = new Set(["correlationId", "streamKind", "providerHint",
      "maximumBufferedBytes", "leaseDuration", "metadata"]);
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
    const body = {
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
        "POST", "/api/v1/streams", body, parser, signal, {},
        (id) => { dispatched = true; requestId = id; },
      );
      this.assertSessionScope(registration.session, principalId);
    } catch (failure) {
      if (dispatched && !isDefinitiveClientRejection(failure)) {
        throw new MediaOperationAmbiguousError("/api/v1/streams", failure, { requestId });
      }
      throw failure;
    }
    return registration;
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
          return parseCanonicalStreamAck(await response.json());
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
