/**
 * Purpose: DEV_ONLY loopback adapter for the project render and hosted export routes used by the
 * local-development CLI (`media.dev.structured-cli`).
 * Consumers: the local-development CLI and the narrowed `dev-project-render` SDK subpath.
 * Non-goals: production admission, canonical manifest/OpenAPI routes, batch semantics, or inferring
 * success (a render/export is reported only from a strictly validated host response).
 * Change policy: response shapes mirror launcher MediaDevProjectRender/MediaDevDelivery routes exactly.
 */
import {
  MediaClientError,
  MediaHttpTransport,
  MediaOperationAmbiguousError,
  safeIdentityHeader,
  type MediaTransportConfig,
} from "./http-core.js";

import type {
  CanonicalFinalRenderJobReadback,
  CanonicalJ18MultitrackRenderResult,
  CanonicalPublishedRenderResult,
  CanonicalRecorderCaptionCompanion,
  CanonicalRecorderRenderResult,
} from "./canonical-operations.js";
import { MediaDevArtifactMetadataClient } from "./dev-artifact-metadata.js";

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SEMANTIC_VERSION = /^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$/u;
const DIGEST_VERSION_ID = /^(?:sha256:)?[0-9a-f]{64}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const J18_MULTITRACK_PROFILE_REF = "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
const J18_MULTITRACK_PURPOSE = "media.recording.render";
const J18_MULTITRACK_PURPOSE_REF = "purpose-render";
const EXPORT_STATUSES = new Set(["QUEUED", "SENT", "DESTINATION_CONFIRMED", "OUTCOME_UNKNOWN", "REVOKED", "UNAVAILABLE"]);
const RENDER_CONTENT_TYPES: Readonly<Record<string, string>> = { gif: "image/gif", mp4: "video/mp4" };
const DEFINITIVE_STATUSES = new Set([400, 401, 403, 404, 409, 422, 429, 503]);

function isOpaqueArtifactVersionId(value: string): boolean {
  return OPAQUE_ID.test(value) && !DIGEST_VERSION_ID.test(value);
}

function validateStoryboardRenderBinding(value: DevStoryboardRenderBinding): DevStoryboardRenderBinding {
  if (!value || !OPAQUE_ID.test(value.scenePlanId) || !SEMANTIC_VERSION.test(value.semanticVersion)
    || value.gapPolicy !== "BLACK" || !Array.isArray(value.shotBindings)
    || value.shotBindings.length < 1 || value.shotBindings.length > 4096) {
    throw new TypeError("Canonical Media DEV_ONLY storyboard render binding is invalid.");
  }
  const seenShots = new Set<string>();
  const seenClips = new Set<string>();
  const seenLayers = new Set<number>();
  const shotBindings = value.shotBindings.map((row) => {
    if (!row || !OPAQUE_ID.test(row.sceneId) || !OPAQUE_ID.test(row.shotId) || !OPAQUE_ID.test(row.clipId)
      || !Number.isSafeInteger(row.layerOrder) || row.layerOrder < 0) {
      throw new TypeError("Canonical Media DEV_ONLY storyboard shot binding is invalid.");
    }
    const shotKey = `${row.sceneId}\u0000${row.shotId}`;
    if (seenShots.has(shotKey) || seenClips.has(row.clipId) || seenLayers.has(row.layerOrder)) {
      throw new TypeError("Canonical Media DEV_ONLY storyboard shot bindings must be unique.");
    }
    seenShots.add(shotKey); seenClips.add(row.clipId); seenLayers.add(row.layerOrder);
    return { sceneId: row.sceneId, shotId: row.shotId, clipId: row.clipId, layerOrder: row.layerOrder };
  });
  return { scenePlanId: value.scenePlanId, semanticVersion: value.semanticVersion,
    gapPolicy: "BLACK", shotBindings };
}

export type DevRenderFormat = "gif" | "mp4";

/** Exact one-to-one mapping from each persisted storyboard shot to a clip in its bound timeline. */
export interface DevStoryboardShotClipBinding {
  readonly sceneId: string;
  readonly shotId: string;
  readonly clipId: string;
  readonly layerOrder: number;
}

/** Optional exact persisted ScenePlan binding supported by the DEV_ONLY GIF renderer. */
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
  readonly format?: DevRenderFormat;
  readonly storyboardRenderBinding?: DevStoryboardRenderBinding;
}

export interface DevRenderResult {
  readonly scope: "DEV_ONLY";
  readonly renderId: string;
  readonly artifact: {
    readonly artifactId: string;
    readonly artifactVersionId: string;
    readonly sha256: string;
    readonly contentType: string;
    readonly sizeBytes: number;
    readonly artifactPath: string;
  };
  readonly replayed: boolean;
  readonly lineage: DevProjectRenderLineage;
}

export interface DevRenderSourceVersion {
  readonly clipId: string;
  readonly trackId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly trackKind?: string;
  readonly sha256?: string;
  readonly normalizedFrameSha256?: string;
  readonly startFrame?: number;
  readonly endFrameExclusive?: number;
}

export interface DevProjectRenderLineage extends Readonly<Record<string, unknown>> {
  readonly scope: "DEV_ONLY";
  readonly projectId: string;
  readonly revisionId: string;
  readonly timelineId: string;
  readonly timelineSemanticVersionId: string;
  readonly requestId: string;
  readonly engine: string;
  readonly format: DevRenderFormat;
  readonly width: number;
  readonly height: number;
  readonly framesPerSecond: number;
  readonly frameCount: number;
  readonly sourceCount: number;
  readonly sources: readonly DevRenderSourceVersion[];
  readonly encoding?: DevProjectRenderEncoding;
  readonly storyboardPlanId?: string;
  readonly storyboardPlanSemanticVersion?: string;
  readonly storyboardGapPolicy?: "BLACK";
  readonly storyboardShots?: readonly DevStoryboardShotClipBinding[];
}

/** Verified MP4 stream metadata retained for hosts that display a render preview. */
export interface DevProjectRenderEncoding extends Readonly<Record<string, unknown>> {
  readonly manifestSha256: string;
  readonly videoCodec: string;
  readonly audioCodec: string;
  readonly videoFrameCount: number;
  readonly videoPtsExact: boolean;
  readonly expectedDurationSeconds: number;
  readonly streamCount: number;
  readonly ffmpegVersion: string;
  readonly ffprobeVersion: string;
}

/** A successful HTTP response whose body did not satisfy the render contract. */
export class MediaDevOnlyRenderResponseError extends TypeError {
  public constructor(public readonly statusCode: number, message: string) {
    super(message);
    this.name = "MediaDevOnlyRenderResponseError";
  }
}

export interface DevExportRequest {
  readonly requestId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly destinationId: string;
}

export interface DevExportResult {
  readonly scope: "DEV_ONLY";
  readonly requestId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly artifactDigest: string;
  readonly destinationId: string;
  readonly status: string;
  readonly acknowledgedBytes: number;
  readonly destinationConfirmed: boolean;
  readonly destinationReceiptRef: string | null;
  readonly replayed: boolean;
  /** HTTP status the host used (201 confirmed, 200 replay/read, 202 not yet confirmed). */
  readonly httpStatus: number;
  /** Destination acknowledgement observation, present when the host reports it (DELIVERED only when confirmed). */
  readonly ackState?: string;
  readonly failure?: string | null;
  readonly destinationReceivedBytes?: number | null;
  readonly observedAt?: string | null;
}

function record(value: unknown, label: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} must be an object.`);
  }
  return value as Record<string, unknown>;
}

function exactKeys(value: Record<string, unknown>, keys: readonly string[], label: string): void {
  if (Object.keys(value).length !== keys.length || keys.some((key) => !Object.hasOwn(value, key))) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} fields do not match its declared schema.`);
  }
}

function text(value: unknown, label: string, max = 384): string {
  if (typeof value !== "string" || value.length < 1 || value.length > max || value !== value.trim()
    || /[\u0000-\u001f\u007f]/u.test(value)) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} is invalid.`);
  }
  return value;
}

function positiveInt(value: unknown, label: string): number {
  if (!Number.isSafeInteger(value) || (value as number) < 0) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} is invalid.`);
  }
  return value as number;
}

function renderSources(input: unknown): readonly DevRenderSourceVersion[] {
  if (!Array.isArray(input) || input.length < 1 || input.length > 64) {
    throw new TypeError("Canonical Media DEV_ONLY render sources are invalid.");
  }
  return input.map((raw) => {
    const source = record(raw, "render source");
    const result: DevRenderSourceVersion = {
      clipId: text(source.clipId, "render source clip id", 128),
      trackId: text(source.trackId, "render source track id", 128),
      artifactId: text(source.artifactId, "render source artifact id", 128),
      artifactVersionId: text(source.artifactVersionId, "render source artifact version", 384),
      ...(typeof source.trackKind === "string" ? { trackKind: text(source.trackKind, "render source track kind", 64) } : {}),
      ...(typeof source.sha256 === "string" ? { sha256: text(source.sha256, "render source sha256", 64) } : {}),
      ...(typeof source.normalizedFrameSha256 === "string"
        ? { normalizedFrameSha256: text(source.normalizedFrameSha256, "normalized frame sha256", 64) } : {}),
      ...(source.startFrame === undefined ? {} : { startFrame: positiveInt(source.startFrame, "render source start frame") }),
      ...(source.endFrameExclusive === undefined ? {} : { endFrameExclusive: positiveInt(source.endFrameExclusive, "render source end frame") }),
    };
    if (!OPAQUE_ID.test(result.clipId) || !OPAQUE_ID.test(result.trackId) || !OPAQUE_ID.test(result.artifactId)
      || !isOpaqueArtifactVersionId(result.artifactVersionId)
      || (result.sha256 !== undefined && !SHA256.test(result.sha256))
      || (result.normalizedFrameSha256 !== undefined && !SHA256.test(result.normalizedFrameSha256))) {
      throw new TypeError("Canonical Media DEV_ONLY render source lacks an exact artifact version.");
    }
    return result;
  });
}

function parseStoryboardShotBindings(input: unknown): readonly DevStoryboardShotClipBinding[] {
  if (!Array.isArray(input) || input.length < 1 || input.length > 4096) {
    throw new TypeError("Canonical Media DEV_ONLY storyboard lineage shots are invalid.");
  }
  const seenShots = new Set<string>();
  const seenClips = new Set<string>();
  const seenLayers = new Set<number>();
  return input.map((raw) => {
    const value = record(raw, "storyboard lineage shot");
    const sceneId = text(value.sceneId, "storyboard lineage scene id", 128);
    const shotId = text(value.shotId, "storyboard lineage shot id", 128);
    const clipId = text(value.clipId, "storyboard lineage clip id", 128);
    const layerOrder = positiveInt(value.layerOrder, "storyboard lineage layer order");
    const shotKey = `${sceneId}\u0000${shotId}`;
    if (!OPAQUE_ID.test(sceneId) || !OPAQUE_ID.test(shotId) || !OPAQUE_ID.test(clipId)
      || seenShots.has(shotKey) || seenClips.has(clipId) || seenLayers.has(layerOrder)) {
      throw new TypeError("Canonical Media DEV_ONLY storyboard lineage binding is inconsistent.");
    }
    seenShots.add(shotKey); seenClips.add(clipId); seenLayers.add(layerOrder);
    return { sceneId, shotId, clipId, layerOrder };
  });
}

function parseRender(input: unknown, projectId: string, expected: Partial<DevRenderRequest>,
  expectedRenderId?: string): DevRenderResult {
  const value = record(input, "render result");
  exactKeys(value, ["renderId", "artifact", "lineage", "replayed", "scope"], "render result");
  if (value.scope !== "DEV_ONLY" || typeof value.replayed !== "boolean") {
    throw new TypeError("Canonical Media DEV_ONLY render result scope is invalid.");
  }
  const artifact = record(value.artifact, "render artifact");
  exactKeys(artifact, ["artifactId", "artifactVersionId", "contentType", "sizeBytes", "sha256", "artifactPath"], "render artifact");
  const artifactId = text(artifact.artifactId, "render artifact id", 128);
  const renderId = text(value.renderId, "render id", 128);
  const sha256 = text(artifact.sha256, "render sha256", 64);
  const contentType = text(artifact.contentType, "render content type", 127);
  const artifactVersionId = text(artifact.artifactVersionId, "render artifact version", 384);
  const artifactPath = text(artifact.artifactPath, "render artifact path", 512);
  if (renderId !== artifactId || !OPAQUE_ID.test(artifactId) || !SHA256.test(sha256)
    || !isOpaqueArtifactVersionId(artifactVersionId)
    || artifactPath !== `/api/v1/artifacts/${artifactId}`
    || !Object.values(RENDER_CONTENT_TYPES).includes(contentType)
    || !Number.isSafeInteger(artifact.sizeBytes) || (artifact.sizeBytes as number) < 1
    || (expectedRenderId !== undefined && renderId !== expectedRenderId)) {
    throw new TypeError("Canonical Media DEV_ONLY render artifact identity is invalid.");
  }
  const lineage = record(value.lineage, "render lineage");
  const sources = renderSources(lineage.sources);
  const revisionId = text(lineage.revisionId, "render lineage revisionId", 128);
  const timelineId = text(lineage.timelineId, "render lineage timelineId", 128);
  const timelineSemanticVersionId = text(lineage.timelineSemanticVersionId, "render lineage timelineSemanticVersionId", 128);
  const requestId = text(lineage.requestId, "render lineage requestId", 128);
  const engine = text(lineage.engine, "render lineage engine", 160);
  const format = lineage.format === "gif" || lineage.format === "mp4" ? lineage.format : null;
  const width = positiveInt(lineage.width, "render lineage width");
  const height = positiveInt(lineage.height, "render lineage height");
  const framesPerSecond = positiveInt(lineage.framesPerSecond, "render lineage framesPerSecond");
  const frameCount = positiveInt(lineage.frameCount, "render lineage frameCount");
  let encoding: DevProjectRenderEncoding | undefined;
  if (lineage.scope !== "DEV_ONLY" || lineage.projectId !== projectId
    || format === null || contentType !== RENDER_CONTENT_TYPES[format]
    || width < 1 || height < 1 || framesPerSecond < 1 || frameCount < 1
    || (expected.revisionId !== undefined && revisionId !== expected.revisionId)
    || (expected.timelineId !== undefined && timelineId !== expected.timelineId)
    || (expected.requestId !== undefined && requestId !== expected.requestId)
    || (expected.width !== undefined && width !== expected.width)
    || (expected.height !== undefined && height !== expected.height)
    || (expected.framesPerSecond !== undefined && framesPerSecond !== expected.framesPerSecond)
    || (expected.format !== undefined && format !== expected.format)) {
    throw new TypeError("Canonical Media DEV_ONLY render lineage does not match the requested render.");
  }
  const storyboardFields = ["storyboardPlanId", "storyboardPlanSemanticVersion", "storyboardGapPolicy", "storyboardShots"];
  const hasStoryboardLineage = storyboardFields.some((key) => Object.hasOwn(lineage, key));
  let storyboardPlanId: string | undefined;
  let storyboardPlanSemanticVersion: string | undefined;
  let storyboardGapPolicy: "BLACK" | undefined;
  let storyboardShots: readonly DevStoryboardShotClipBinding[] | undefined;
  if (hasStoryboardLineage || expected.storyboardRenderBinding !== undefined) {
    storyboardPlanId = text(lineage.storyboardPlanId, "storyboard plan id", 128);
    storyboardPlanSemanticVersion = text(lineage.storyboardPlanSemanticVersion, "storyboard plan semantic version", 128);
    storyboardGapPolicy = lineage.storyboardGapPolicy === "BLACK" ? "BLACK" : undefined;
    storyboardShots = parseStoryboardShotBindings(lineage.storyboardShots);
    if (!OPAQUE_ID.test(storyboardPlanId) || !SEMANTIC_VERSION.test(storyboardPlanSemanticVersion) || !storyboardGapPolicy) {
      throw new TypeError("Canonical Media DEV_ONLY storyboard plan lineage is invalid.");
    }
    const requested = expected.storyboardRenderBinding;
    if (requested && (storyboardPlanId !== requested.scenePlanId
      || storyboardPlanSemanticVersion !== requested.semanticVersion
      || storyboardGapPolicy !== requested.gapPolicy
      || JSON.stringify(storyboardShots) !== JSON.stringify(requested.shotBindings))) {
      throw new TypeError("Canonical Media DEV_ONLY render lineage does not match the requested storyboard edition and clip binding.");
    }
  }
  if (format === "mp4") {
    const rawEncoding = record(lineage.encoding, "render encoding");
    const manifestSha256 = text(rawEncoding.manifestSha256, "render encoding manifest sha256", 64);
    const videoCodec = text(rawEncoding.videoCodec, "render encoding video codec", 64);
    const audioCodec = text(rawEncoding.audioCodec, "render encoding audio codec", 64);
    const videoFrameCount = positiveInt(rawEncoding.videoFrameCount, "render encoding video frame count");
    const videoPtsExact = rawEncoding.videoPtsExact;
    const expectedDurationSeconds = rawEncoding.expectedDurationSeconds;
    const streamCount = positiveInt(rawEncoding.streamCount, "render encoding stream count");
    const ffmpegVersion = text(rawEncoding.ffmpegVersion, "render encoding FFmpeg version", 128);
    const ffprobeVersion = text(rawEncoding.ffprobeVersion, "render encoding FFprobe version", 128);
    if (!SHA256.test(manifestSha256) || videoPtsExact !== true
      || typeof expectedDurationSeconds !== "number" || !Number.isFinite(expectedDurationSeconds) || expectedDurationSeconds <= 0
      || videoFrameCount !== frameCount || streamCount < 1) {
      throw new TypeError("Canonical Media DEV_ONLY render encoding is invalid.");
    }
    encoding = {
      manifestSha256, videoCodec, audioCodec, videoFrameCount, videoPtsExact,
      expectedDurationSeconds, streamCount, ffmpegVersion, ffprobeVersion,
    };
  }
  const summary: DevProjectRenderLineage = {
    scope: "DEV_ONLY",
    projectId, revisionId, timelineId,
    format, width, height,
    framesPerSecond, frameCount,
    sourceCount: sources.length, sources,
    timelineSemanticVersionId,
    requestId,
    engine,
    ...(encoding ? { encoding } : {}),
    ...(storyboardPlanId ? { storyboardPlanId, storyboardPlanSemanticVersion, storyboardGapPolicy, storyboardShots } : {}),
  };
  return {
    scope: "DEV_ONLY",
    renderId,
    artifact: { artifactId, artifactVersionId, sha256, contentType, sizeBytes: artifact.sizeBytes as number, artifactPath },
    replayed: value.replayed,
    lineage: summary,
  };
}

function parseRenderWithStatus(input: unknown, status: number, projectId: string,
  expected: Partial<DevRenderRequest>, expectedRenderId?: string): DevRenderResult {
  try {
    return parseRender(input, projectId, expected, expectedRenderId);
  } catch (failure) {
    if (failure instanceof TypeError && failure.message.startsWith("Canonical Media DEV_ONLY")) {
      throw new MediaDevOnlyRenderResponseError(status, failure.message);
    }
    throw failure;
  }
}

function parseExport(input: unknown, expected: Partial<DevExportRequest>, httpStatus: number, createRoute: boolean): DevExportResult {
  const value = record(input, "export result");
  // The host (J-22) also reports the destination ack observation; those four keys are all-or-none so a
  // host that predates them and a current host are both accepted, and no other key ever is.
  const ACK_KEYS = ["ackState", "failure", "destinationReceivedBytes", "observedAt"] as const;
  const withAck = ACK_KEYS.every((key) => Object.hasOwn(value, key));
  exactKeys(value, ["requestId", "artifactId", "artifactVersionId", "artifactDigest", "destinationId", "status",
    "acknowledgedBytes", "destinationConfirmed", "destinationReceiptRef", "replayed", "scope",
    ...(withAck ? ACK_KEYS : [])], "export result");
  if (withAck) {
    if (!["DELIVERED", "NOT_DELIVERED", "UNKNOWN"].includes(value.ackState as string)
      || (value.failure !== null && typeof value.failure !== "string")
      || (value.observedAt !== null && typeof value.observedAt !== "string")) {
      throw new TypeError("Canonical Media DEV_ONLY export acknowledgement observation is invalid.");
    }
  }
  const status = text(value.status, "export status", 32);
  if (value.scope !== "DEV_ONLY" || typeof value.replayed !== "boolean"
    || typeof value.destinationConfirmed !== "boolean" || !EXPORT_STATUSES.has(status)) {
    throw new TypeError("Canonical Media DEV_ONLY export result scope or status is invalid.");
  }
  const receipt = value.destinationReceiptRef === null ? null : text(value.destinationReceiptRef, "export receipt");
  const confirmed = value.destinationConfirmed;
  const acknowledgedBytes = positiveInt(value.acknowledgedBytes, "export acknowledged bytes");
  const receivedBytes = !withAck || value.destinationReceivedBytes === null ? null
    : positiveInt(value.destinationReceivedBytes, "export received bytes");
  // Confirmation is only ever the combination of the confirmed status and a non-empty receipt.
  if (confirmed !== (status === "DESTINATION_CONFIRMED") || confirmed !== (receipt !== null)
    || (createRoute ? ![200, 201, 202].includes(httpStatus) || confirmed !== (httpStatus !== 202) : httpStatus !== 200)
    || (withAck && (confirmed !== (value.ackState === "DELIVERED")
      || (confirmed && (value.failure !== null || (receivedBytes !== null && receivedBytes !== acknowledgedBytes)))))) {
    throw new TypeError("Canonical Media DEV_ONLY export confirmation contradicts its status or receipt.");
  }
  const result: DevExportResult = {
    scope: "DEV_ONLY",
    requestId: text(value.requestId, "export request id", 128),
    artifactId: text(value.artifactId, "export artifact id", 128),
    artifactVersionId: text(value.artifactVersionId, "export artifact version", 128),
    artifactDigest: text(value.artifactDigest, "export artifact digest", 71),
    destinationId: text(value.destinationId, "export destination", 128),
    status, acknowledgedBytes,
    destinationConfirmed: confirmed, destinationReceiptRef: receipt, replayed: value.replayed, httpStatus,
    ...(withAck ? { ackState: value.ackState as string, failure: value.failure as string | null,
      destinationReceivedBytes: receivedBytes, observedAt: value.observedAt as string | null } : {}),
  };
  if (!OPAQUE_ID.test(result.requestId) || !OPAQUE_ID.test(result.artifactId)
    || !isOpaqueArtifactVersionId(result.artifactVersionId) || !/^(?:sha256:)?[0-9a-f]{64}$/u.test(result.artifactDigest)
    || !OPAQUE_ID.test(result.destinationId)
    || (expected.requestId !== undefined && result.requestId !== expected.requestId)
    || (expected.artifactId !== undefined && result.artifactId !== expected.artifactId)
    || (expected.artifactVersionId !== undefined && result.artifactVersionId !== expected.artifactVersionId)
    || (expected.destinationId !== undefined && result.destinationId !== expected.destinationId)) {
    throw new TypeError("Canonical Media DEV_ONLY export result does not match the requested export.");
  }
  return result;
}

/** Loopback-only adapter; keeps these DEV_ONLY operations out of the canonical production client. */
export class MediaDevOnlyRenderExportClient {
  private readonly transport: MediaHttpTransport;
  private readonly principalId: string;
  private readonly metadata: MediaDevArtifactMetadataClient;

  public constructor(config: MediaTransportConfig) {
    const endpoint = new URL(config.baseUrl);
    if (!new Set(["localhost", "127.0.0.1", "[::1]"]).has(endpoint.hostname.toLowerCase())) {
      throw new Error("DEV_ONLY render and export require a loopback Media endpoint.");
    }
    this.transport = new MediaHttpTransport(config);
    const principal = Object.entries(this.transport.callerDefaultHeaders())
      .find(([name]) => name.toLowerCase() === "x-principal-id")?.[1];
    const principalId = safeIdentityHeader("principalId", principal);
    if (!principalId) {
      throw new Error("DEV_ONLY render and export require the caller's X-Principal-Id scope header.");
    }
    this.principalId = principalId;
    this.metadata = new MediaDevArtifactMetadataClient(config);
  }

  private async mutate<T>(path: string, body: unknown, requestId: string,
    parse: (input: unknown, status: number) => T, signal?: AbortSignal): Promise<T> {
    let dispatched = false;
    try {
      return await this.transport.request("POST", path, body, { parseWithStatus: parse }, signal, {}, () => { dispatched = true; });
    } catch (failure) {
      const definitive = failure instanceof MediaClientError && DEFINITIVE_STATUSES.has(failure.statusCode ?? 0);
      if (dispatched && !definitive && !(failure instanceof MediaDevOnlyRenderResponseError)
        && !(failure instanceof TypeError && failure.message.startsWith("Canonical Media DEV_ONLY"))
        && !(failure instanceof SyntaxError)) {
        throw new MediaOperationAmbiguousError(path, failure, { requestId });
      }
      throw failure;
    }
  }

  public renderProject(projectId: string, request: DevRenderRequest, signal?: AbortSignal): Promise<DevRenderResult> {
    if (!OPAQUE_ID.test(projectId) || !OPAQUE_ID.test(request.requestId)) {
      throw new Error("projectId and render requestId must be bounded opaque identities.");
    }
    const storyboardRenderBinding = request.storyboardRenderBinding === undefined
      ? undefined : validateStoryboardRenderBinding(request.storyboardRenderBinding);
    const body = { requestId: request.requestId, revisionId: request.revisionId, timelineId: request.timelineId,
      width: request.width, height: request.height, framesPerSecond: request.framesPerSecond,
      ...(request.format === undefined ? {} : { format: request.format }),
      ...(storyboardRenderBinding === undefined ? {} : { storyboardRenderBinding }) };
    const expected = { ...request, format: request.format ?? "gif",
      ...(storyboardRenderBinding === undefined ? {} : { storyboardRenderBinding }) };
    return this.mutate(`/dev/v1/projects/${encodeURIComponent(projectId)}/renders`, body, request.requestId,
      (input, status) => parseRenderWithStatus(input, status, projectId, expected), signal);
  }

  public getRender(projectId: string, renderId: string, signal?: AbortSignal): Promise<DevRenderResult> {
    if (!OPAQUE_ID.test(projectId) || !OPAQUE_ID.test(renderId)) {
      throw new Error("projectId and renderId must be bounded opaque identities.");
    }
    return this.transport.request("GET",
      `/dev/v1/projects/${encodeURIComponent(projectId)}/renders/${encodeURIComponent(renderId)}`, undefined,
      { parseWithStatus: (input, status) => parseRenderWithStatus(input, status, projectId, {}, renderId) }, signal);
  }

  /** Reads the exact registered render version, then verifies its byte count, MIME type and SHA-256. */
  public async readRenderContent(render: DevRenderResult, maxBytes?: number, signal?: AbortSignal): Promise<Uint8Array> {
    if (!render?.artifact || render.renderId !== render.artifact.artifactId
      || !Object.values(RENDER_CONTENT_TYPES).includes(render.artifact.contentType)) {
      throw new TypeError("Canonical Media DEV_ONLY render artifact identity is invalid.");
    }
    return this.readRegisteredContent(render.artifact, maxBytes, signal);
  }

  public async readRecorderPlayback(
    readback: CanonicalFinalRenderJobReadback, maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array> {
    return this.readRecorderArtifact(this.requirePublishedRecorderResult(readback), "video/mp4", maxBytes, signal);
  }

  public async readRecorderCaption(
    readback: CanonicalFinalRenderJobReadback, maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array | undefined> {
    const companions = this.requirePublishedRecorderResult(readback).companionArtifacts ?? [];
    return this.readCaptionCompanion(companions, maxBytes, signal);
  }

  /**
   * Reads J18 playback for the caption-containing multitrack scenario. The accepted plan must require exactly
   * one WebVTT companion; a missing companion fails closed. Caption-free J18 results are outside this helper's
   * contract and need a separate exact-plan-aware playback projection before download is exposed.
   */
  public async readJ18MultitrackPlaybackBundle(
    readback: CanonicalFinalRenderJobReadback,
    options: { readonly maxVideoBytes?: number; readonly maxCaptionBytes?: number; readonly signal?: AbortSignal } = {},
  ): Promise<{ readonly video: Uint8Array; readonly captions: Uint8Array }> {
    const result = this.requirePublishedJ18Result(readback);
    const caption = result.companionArtifacts[0];
    if (result.companionArtifacts.length !== 1 || !caption) {
      throw new TypeError("Published J-18 playback requires its exact WebVTT caption companion.");
    }
    const [video, captions] = await Promise.all([
      this.readRecorderArtifact(result, "video/mp4", options.maxVideoBytes, options.signal),
      this.readRecorderArtifact(caption, "text/vtt", options.maxCaptionBytes, options.signal),
    ]);
    return { video, captions };
  }

  private async readCaptionCompanion(
    companions: readonly CanonicalRecorderCaptionCompanion[], maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array | undefined> {
    if (companions.length === 0) return undefined;
    const [caption] = companions;
    if (companions.length !== 1 || caption?.kind !== "CAPTION_WEBVTT_SIDECAR"
      || caption.tenantId !== this.transport.tenantId || caption.artifactVersionRef.tenantId !== this.transport.tenantId) {
      throw new TypeError("DEV_ONLY recorder playback requires an exact published caption companion in the caller's scope.");
    }
    return this.readRecorderArtifact(caption, "text/vtt", maxBytes, signal);
  }

  private requirePublishedRecorderResult(readback: CanonicalFinalRenderJobReadback): CanonicalRecorderRenderResult {
    if (readback?.outcome !== "OBSERVED" || !readback.recorderRenderResult
      || readback.readObservation.effectFinality !== "PUBLISHED"
      || readback.readObservation.tenantId !== this.transport.tenantId
      || readback.readObservation.principalId !== this.principalId) {
      throw new TypeError("DEV_ONLY recorder playback requires a published render in the caller's scope.");
    }
    return readback.recorderRenderResult;
  }

  private requirePublishedJ18Result(readback: CanonicalFinalRenderJobReadback): CanonicalJ18MultitrackRenderResult {
    if (readback?.outcome !== "OBSERVED") {
      throw new TypeError("J-18 playback requires a PUBLISHED canonical result and its exact required WebVTT companion.");
    }
    const result = readback.j18MultitrackRenderResult;
    if (!result) {
      throw new TypeError("J-18 playback requires a PUBLISHED canonical result and its exact required WebVTT companion.");
    }
    const caption = result.companionArtifacts[0];
    if (readback.readObservation.effectFinality !== "PUBLISHED"
      || readback.readObservation.tenantId !== this.transport.tenantId
      || readback.readObservation.principalId !== this.principalId
      || readback.job.status !== "COMPLETED"
      || readback.job.tenantId !== this.transport.tenantId
      || readback.job.principalId !== this.principalId
      || readback.readObservation.readVersion !== readback.job.version
      || result.schemaVersion !== "media.render-result-contract.j18-multitrack-master.v1"
      || (result.renderProfileRef !== J18_MULTITRACK_PROFILE_REF
        && result.renderProfileRef !== "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25")
      || result.renderProfileVersionRef.profileRef !== result.renderProfileRef
      || result.renderProfileVersionRef.profileVersion !== "1"
      || result.purposeBinding.purpose !== J18_MULTITRACK_PURPOSE
      || ![J18_MULTITRACK_PURPOSE_REF, "studio:j18:final-render:v1", "studio:j18:read-only-preparation:v1"]
        .includes(result.purposeBinding.purposeRef)
      || result.logicalJobId !== readback.job.jobId || result.requestId !== readback.job.requestId
      || `sha256:${result.requestFingerprint}` !== readback.job.requestFingerprint
      || result.jobRevisionRef.tenantId !== readback.job.tenantId
      || result.jobRevisionRef.jobId !== readback.job.jobId
      || result.jobRevisionRef.revision !== readback.job.version
      || result.resultAuthorityRef.tenantId !== readback.job.tenantId
      || result.resultAuthorityRef.jobId !== readback.job.jobId
      || result.resultAuthorityRef.revision !== readback.job.version
      || result.registrationReceiptRef.tenantId !== readback.job.tenantId
      || result.registrationReceiptRef.jobId !== readback.job.jobId
      || result.registrationReceiptRef.attemptNumber !== result.resultAuthorityRef.attemptNumber
      || result.registrationReceiptRef.artifactVersionRef.tenantId !== readback.job.tenantId
      || result.registrationReceiptRef.artifactVersionRef.artifactId !== result.artifactVersionRef.artifactId
      || result.registrationReceiptRef.artifactVersionRef.versionId !== result.artifactVersionRef.versionId
      || result.artifactVersionRef.tenantId !== this.transport.tenantId
      || result.projectRevisionRef.tenantId !== readback.job.tenantId
      || result.timelineRef.tenantId !== result.projectRevisionRef.tenantId
      || result.timelineRef.projectId !== result.projectRevisionRef.projectId
      || result.resolvedPlanVersionRef.tenantId !== result.resolvedPlanRef.tenantId
      || result.resolvedPlanVersionRef.planId !== result.resolvedPlanRef.planId
      || result.renderProfileVersionRef.profileRef !== result.renderProfileRef
      || result.exactSourceVersionRefs.length !== result.sourceRightsDecisionRefs.length
      || !Number.isFinite(Date.parse(readback.readObservation.observedAt))
      || result.sourceRightsDecisionRefs.some((right, index) => {
        const source = result.exactSourceVersionRefs[index];
        const verifiedAt = Date.parse(right.verifiedAt);
        const expiresAt = Date.parse(right.expiresAt);
        const observedAt = Date.parse(readback.readObservation.observedAt);
        return !source || right.exactSourceArtifactVersionRef.tenantId !== source.tenantId
          || right.exactSourceArtifactVersionRef.artifactId !== source.artifactId
          || right.exactSourceArtifactVersionRef.versionId !== source.versionId
          || right.purpose !== result.purposeBinding.purpose
          || !Number.isFinite(verifiedAt) || !Number.isFinite(expiresAt)
          || verifiedAt > observedAt || expiresAt <= observedAt;
      })
      || result.companionArtifacts.length !== 1
      || !caption || caption.kind !== "CAPTION_WEBVTT_SIDECAR"
      || caption.tenantId !== readback.job.tenantId
      || caption.artifactVersionRef.tenantId !== readback.job.tenantId
      || caption.expectedOutputSlotRef !== result.expectedOutputSlotRef
      || caption.registrationReceiptRef.tenantId !== readback.job.tenantId
      || caption.registrationReceiptRef.jobId !== readback.job.jobId
      || caption.registrationReceiptRef.attemptNumber !== result.resultAuthorityRef.attemptNumber
      || caption.registrationReceiptRef.artifactVersionRef.artifactId !== caption.artifactVersionRef.artifactId
      || caption.registrationReceiptRef.artifactVersionRef.versionId !== caption.artifactVersionRef.versionId
      || caption.exactCaptionSourceVersionRefs.length < 1
      || caption.exactCaptionSourceVersionRefs.some((captionSource) =>
        !result.exactSourceVersionRefs.some((source) => source.tenantId === captionSource.tenantId
          && source.artifactId === captionSource.artifactId && source.versionId === captionSource.versionId))) {
      throw new TypeError("J-18 playback requires a PUBLISHED canonical result and its exact required WebVTT companion.");
    }
    return result;
  }

  private async readRecorderArtifact(
    output: Pick<CanonicalPublishedRenderResult, "artifactVersionRef" | "contentDigest">,
    contentType: "video/mp4" | "text/vtt", maxBytes?: number, signal?: AbortSignal,
  ): Promise<Uint8Array> {
    const { artifactVersionRef: { artifactId, versionId }, contentDigest } = output;
    if (!OPAQUE_ID.test(artifactId) || !isOpaqueArtifactVersionId(versionId) || !SHA256.test(contentDigest)) {
      throw new TypeError("DEV_ONLY recorder playback requires an exact artifact version and content digest.");
    }
    const inspection = await this.metadata.inspectArtifactVersion(artifactId, versionId, signal);
    const { declaredMediaType, declaredByteLength } = inspection.outputs[0].payload;
    if (declaredMediaType !== contentType) {
      throw new TypeError(`DEV_ONLY recorder playback requires a published ${contentType} artifact.`);
    }
    return this.readRegisteredContent({
      artifactId, artifactVersionId: versionId, sha256: contentDigest,
      contentType, sizeBytes: declaredByteLength,
    }, maxBytes, signal);
  }

  private async readRegisteredContent(
    registered: Omit<DevRenderResult["artifact"], "artifactPath">, maxBytes = 64 * 1024 * 1024,
    signal?: AbortSignal,
  ): Promise<Uint8Array> {
    if (!Number.isSafeInteger(maxBytes) || maxBytes < 1 || maxBytes > 512 * 1024 * 1024) {
      throw new TypeError("Render content maxBytes must be within [1, 536870912].");
    }
    // Snapshot the receipt so the URL, precondition and digest use the same identity.
    const artifact = { ...registered };
    if (!OPAQUE_ID.test(artifact.artifactId)
      || !isOpaqueArtifactVersionId(artifact.artifactVersionId) || !SHA256.test(artifact.sha256)
      || !Number.isSafeInteger(artifact.sizeBytes) || artifact.sizeBytes < 1) {
      throw new TypeError("Canonical Media DEV_ONLY render artifact identity is invalid.");
    }
    if (artifact.sizeBytes > maxBytes) {
      throw new TypeError(`Render artifact is ${artifact.sizeBytes} bytes, over the ${maxBytes}-byte client limit.`);
    }
    const path = `/dev/v1/artifacts/${encodeURIComponent(artifact.artifactId)}/content?versionId=${encodeURIComponent(artifact.artifactVersionId)}`;
    const response = await this.transport.fetchRaw(path, {
      method: "GET",
      headers: { Accept: artifact.contentType, "If-Match": `sha256:${artifact.sha256}` },
    }, signal);
    if (!response.ok) throw await this.transport.errorFromResponse(response);
    if (response.status !== 200) throw new TypeError(`Canonical Media DEV_ONLY content returned unexpected status ${response.status}.`);
    const responseType = response.headers.get("Content-Type")?.split(";", 1)[0]?.trim().toLowerCase();
    if (responseType !== artifact.contentType.toLowerCase()) {
      await response.body?.cancel().catch(() => undefined);
      throw new TypeError("Canonical Media DEV_ONLY render content type does not match the registered artifact.");
    }
    const declaredLength = response.headers.get("Content-Length");
    if (declaredLength !== null && (!/^\d+$/u.test(declaredLength) || Number(declaredLength) !== artifact.sizeBytes)) {
      await response.body?.cancel().catch(() => undefined);
      throw new TypeError("Canonical Media DEV_ONLY render content length does not match the registered artifact.");
    }
    const reader = response.body?.getReader();
    if (!reader) throw new TypeError("Canonical Media DEV_ONLY render content body is unavailable.");
    const chunks: Uint8Array[] = [];
    let total = 0;
    try {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        total += value.byteLength;
        if (total > maxBytes || total > artifact.sizeBytes) {
          await reader.cancel().catch(() => undefined);
          throw new TypeError("Canonical Media DEV_ONLY render content exceeds its registered size.");
        }
        chunks.push(value);
      }
    } catch (failure) {
      if (failure instanceof TypeError) throw failure;
      throw new TypeError("Canonical Media DEV_ONLY render content stream ended unexpectedly.");
    }
    if (total !== artifact.sizeBytes) throw new TypeError("Canonical Media DEV_ONLY render content size does not match the registered artifact.");
    const bytes = new Uint8Array(total);
    let offset = 0;
    for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
    const digest = new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", bytes));
    const actualSha = Array.from(digest, (byte) => byte.toString(16).padStart(2, "0")).join("");
    if (actualSha !== artifact.sha256) throw new TypeError("Canonical Media DEV_ONLY render content digest does not match the registered artifact.");
    return bytes;
  }

  public createExport(request: DevExportRequest, signal?: AbortSignal): Promise<DevExportResult> {
    if (!OPAQUE_ID.test(request.requestId) || !OPAQUE_ID.test(request.artifactId)
      || !isOpaqueArtifactVersionId(request.artifactVersionId) || !OPAQUE_ID.test(request.destinationId)) {
      throw new Error("export request identities must be bounded opaque values.");
    }
    return this.mutate("/dev/v1/exports", { ...request }, request.requestId,
      (input, status) => parseExport(input, request, status, true), signal);
  }

  public getExport(requestId: string, signal?: AbortSignal): Promise<DevExportResult> {
    if (!OPAQUE_ID.test(requestId)) throw new Error("export requestId must be a bounded opaque identity.");
    return this.transport.request("GET", `/dev/v1/exports/${encodeURIComponent(requestId)}`, undefined,
      { parseWithStatus: (input, status) => parseExport(input, { requestId }, status, false) }, signal);
  }
}
