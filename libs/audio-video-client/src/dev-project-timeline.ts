/**
 * Browser/Node client for the Media DEV_ONLY project and timeline preview.
 * This transport is deliberately separate from canonical Media operations.
 */

export type DevProjectErrorCode =
  | "INVALID_CONFIGURATION"
  | "INVALID_REQUEST"
  | "INVALID_RESPONSE"
  | "TRANSPORT_ERROR"
  | "OUTCOME_UNKNOWN"
  | string;

export class MediaDevProjectTimelineError extends Error {
  constructor(
    readonly code: DevProjectErrorCode,
    readonly status: number,
    message: string,
    readonly details?: Readonly<Record<string, unknown>>,
  ) {
    super(message);
    this.name = "MediaDevProjectTimelineError";
  }
}

export interface DevProjectTimelineClientOptions {
  /** Absolute loopback host URL. Bearer credentials are never sent to another host. */
  readonly baseUrl: string;
  /** Raw short-lived DEV_ONLY JWT or a callback that reads it from host memory. */
  readonly bearerToken: string | (() => string | Promise<string>);
  readonly fetch?: typeof fetch;
}

export interface DevProjectContext {
  readonly tenantId: string;
  readonly principalId: string;
  readonly selectedAuthorizedWorkspaceId: string;
  readonly workspaceName: string;
  readonly authority: string;
  readonly capabilities: DevProjectCapabilities;
  readonly scope: "DEV_ONLY";
}

/** Capabilities projected by the authenticated local Media host from the verified token. */
export interface DevProjectCapabilities {
  readonly artifactUpload: boolean;
  readonly artifactRead: boolean;
}

/** Principal scoped artifact locator exposed for local clip-source selection. */
export interface DevOwnedArtifact {
  readonly tenantId: string;
  readonly principalId: string;
  readonly artifactId: string;
  readonly artifactVersionId: string;
  readonly fileName: string;
  readonly contentType: string;
  readonly sha256: string;
}

/** Project-scoped DEV_ONLY source metadata observation; it carries no source-use authority. */
export interface DevProjectSourceArtifact extends DevOwnedArtifact {
  readonly projectId: string;
  readonly sizeBytes: number;
  readonly observedAt: string;
  readonly scope: "DEV_ONLY";
}

/** Runtime transfer bound projected from the authenticated DEV_ONLY Media host. */
export interface DevArtifactUploadPolicy {
  readonly schemaVersion: "media.dev.artifact-upload-policy.v1";
  readonly scope: "DEV_ONLY";
  readonly maxChunkBytes: number;
}

export interface DevProject {
  readonly tenantId: string;
  readonly projectId: string;
  readonly workspaceId: string;
  readonly ownerPrincipalId: string;
  readonly title: string;
  readonly headRevisionId: string;
}

/** Metadata-only row from one point-in-time project-list observation. */
export interface DevProjectListRecord {
  readonly projectId: string;
  readonly workspaceId: string;
  readonly title: string;
  readonly projectState: string;
  readonly headRevisionId: string;
}

export interface DevProjectListObserved {
  readonly operationRef: "media.operation-slice.list-projects";
  readonly outcome: "OBSERVED";
  readonly tenantId: string;
  readonly principalId: string;
  readonly workspaceId: string;
  readonly queryFingerprint: string;
  readonly snapshotRef: string;
  readonly observedAt: string;
  readonly records: readonly DevProjectListRecord[];
  readonly nextPageToken: string | null;
}

export interface DevProjectListUnknown {
  readonly operationRef: "media.operation-slice.list-projects";
  readonly outcome: "UNKNOWN_OBSERVATION";
  readonly reason: "AUTHORITY_UNAVAILABLE" | "SNAPSHOT_UNAVAILABLE" | "PAGE_TOKEN_INVALID" | "QUERY_UNAVAILABLE";
}

export type DevProjectListResult = DevProjectListObserved | DevProjectListUnknown;

export interface DevTimelineGraph {
  readonly timelineId: string;
  readonly scenes: readonly Readonly<Record<string, unknown>>[];
  readonly tracks: readonly DevTimelineTrack[];
  readonly clips: readonly DevTimelineClip[];
}

/** Lossless decimal-string wire representation of a signed-64-bit rational clock coordinate. */
export interface DevRationalTime {
  readonly ticks: string;
  readonly rateNumerator: string;
  readonly rateDenominator: string;
  readonly clock: "SOURCE_PRESENTATION" | "STORY";
}

export interface DevTimelineSourceVersion {
  readonly artifactId: string;
  readonly artifactVersionId: string;
}

/** Immutable selectors only. Voice consent and owner approval are resolved at use time. */
export interface DevFileNarrationSource {
  readonly narrationId: string;
  readonly approvedScript: { readonly artifactId: string; readonly versionId: string };
  readonly locale: string;
  readonly purposeRef: string;
  readonly contentSha256: string;
  readonly performanceApprovalRef: string;
  readonly voiceRightsRef: string;
  readonly timeMapRef: string;
}

export interface DevFileNarrationApprovalTarget {
  readonly projectId: string;
  readonly revisionId: string;
  readonly timelineVersion: string;
  readonly clipId: string;
  readonly performanceApprovalRef: string;
}

export interface DevFileNarrationApproval extends DevFileNarrationApprovalTarget {
  readonly workspaceId: string;
  readonly narrationId: string;
  readonly scriptArtifactId: string;
  readonly scriptVersionId: string;
  readonly scriptSha256: string;
  readonly audioArtifactId: string;
  readonly audioVersionId: string;
  readonly audioSha256: string;
  readonly purposeRef: string;
  readonly voiceRightsRef: string;
  readonly timeMapRef: string;
  readonly locale: string;
  readonly approvedByPrincipalId: string;
  readonly approvedAt: string;
  readonly expiresAt: string;
  readonly approvalRecordStatus: "REVOKED" | "EXPIRED" | "RECORDED";
  readonly currentUseAdmitted: boolean;
  readonly revocation: null | { readonly revokedByPrincipalId: string; readonly revokedAt: string; readonly reason: string };
  readonly scope: "DEV_ONLY";
  readonly establishesLegalApproval: false;
}

export interface DevTimelineClip {
  readonly fileNarrationSource?: DevFileNarrationSource;
  /** Readback only. The timeline edit route cannot register or attach a credit. */
  readonly registeredCreditSource?: {
    readonly authoredRevisionId: string;
    readonly candidateSha256: string;
    readonly registrationRequestId: string;
    readonly registrationReceiptRef: string;
  };
  readonly clipId: string;
  readonly sceneId: string;
  readonly trackId: string;
  readonly source: DevTimelineSourceVersion;
  readonly sourceIn: DevRationalTime;
  readonly sourceOut: DevRationalTime;
  readonly storyStart: DevRationalTime;
  readonly storyDuration: DevRationalTime;
}

export interface DevTimelineSnapshot {
  readonly semanticVersionId: string;
  readonly graph: DevTimelineGraph;
}

export interface DevProjectRevision {
  readonly tenantId: string;
  readonly projectId: string;
  readonly revisionId: string;
  readonly parentRevisionId: string | null;
  readonly timelines: readonly DevTimelineSnapshot[];
}

export interface DevProjectCreated {
  readonly project: DevProject;
  readonly initialRevision: DevProjectRevision;
  readonly createdNow: boolean;
  readonly scope: "DEV_ONLY";
}

export interface DevProjectRead {
  readonly project: DevProject;
  readonly currentRevision: DevProjectRevision;
  readonly scope: "DEV_ONLY";
}

export interface DevRevisionRead {
  readonly revision: DevProjectRevision;
  readonly scope: "DEV_ONLY";
}

export interface CreateDevProjectRequest {
  readonly selectedAuthorizedWorkspaceId: string;
  readonly title: string;
  readonly requestId: string;
}

export interface CreateDevTimelineRequest {
  readonly expectedHeadRevisionId: string;
  readonly timelineId: string;
  readonly requestId: string;
}

export type DevTimelineTrackKind = "VIDEO" | "AUDIO" | "CAPTION" | "OVERLAY";
export type DevTimelineSemanticRole = "CREDIT";

export interface DevTimelineTrack {
  readonly trackId: string;
  readonly sceneId: string;
  readonly kind: DevTimelineTrackKind;
  readonly order: number;
  readonly semanticRole?: DevTimelineSemanticRole;
}

export type DevTimelineEdit =
  | { readonly type: "addScene"; readonly sceneId: string; readonly order: number }
  | { readonly type: "removeScene"; readonly sceneId: string }
  | { readonly type: "addTrack"; readonly trackId: string; readonly sceneId: string;
      readonly trackKind: DevTimelineTrackKind; readonly order: number; readonly semanticRole?: DevTimelineSemanticRole }
  | { readonly type: "removeTrack"; readonly trackId: string }
  | { readonly type: "putClip"; readonly clip: DevTimelineClip }
  | { readonly type: "removeClip"; readonly clipId: string };

export type DevTimelineEditReceipt =
  | { readonly outcome: "APPLIED"; readonly requestId: string; readonly revisionId: string }
  | { readonly outcome: "OUTCOME_UNKNOWN" | "IDEMPOTENCY_CONFLICT"; readonly requestId: string };

export type DevTimelineCreateReceipt =
  | { readonly outcome: "APPLIED"; readonly requestId: string; readonly revisionId: string }
  | { readonly outcome: "OUTCOME_UNKNOWN" | "IDEMPOTENCY_CONFLICT"; readonly requestId: string };

export interface EditDevTimelineRequest {
  readonly expectedHeadRevisionId: string;
  readonly edits: readonly DevTimelineEdit[];
  readonly requestId: string;
}

export interface RestoreDevProjectRevisionRequest {
  readonly expectedHeadRevisionId: string;
  readonly targetRevisionId: string;
  readonly requestId: string;
}

export interface DevCanonicalReference {
  readonly objectType: string;
  readonly identity: Readonly<Record<string, string>>;
}

/** Authored versioned brief/scene/shot data; the DEV host validates exact source and STORY references. */
export interface DevStoryboardAuthoredDraft {
  readonly projectRevisionRef: DevCanonicalReference;
  readonly storyTimebase: Readonly<Record<string, unknown>>;
  readonly brief: Readonly<Record<string, unknown>>;
  readonly scenes: readonly Readonly<Record<string, unknown>>[];
  readonly transitionSpecs: readonly Readonly<Record<string, unknown>>[];
}

export interface SaveDevStoryboardPlanRequest {
  readonly requestId: string;
  readonly expectedParentOrRevision: DevCanonicalReference;
  readonly scenePlanRef: DevCanonicalReference;
  readonly sceneRefs: readonly DevCanonicalReference[];
  readonly timelineRef: DevCanonicalReference;
  readonly authoredDraft: DevStoryboardAuthoredDraft;
}

export interface DevStoryboardPlanAcknowledged {
  readonly operationRef: "media.operation.action.save-storyboard-revision";
  readonly actionRef: "media.action.save-storyboard-revision";
  readonly outcome: "ACKNOWLEDGED";
  readonly requestId: string;
  readonly targetRefs: readonly DevCanonicalReference[];
  readonly ownerReceipt: {
    readonly operationRef: "media.operation.action.save-storyboard-revision";
    readonly actionRef: "media.action.save-storyboard-revision";
    readonly requestId: string;
    readonly targetDigest: string;
    readonly acceptedAt: string;
    readonly receiptDigest: string;
    readonly storeReceiptRef: string;
  };
  readonly persistedEdition: Readonly<Record<string, unknown>>;
  readonly boundRefs: Readonly<Record<string, unknown>>;
  readonly observedAt: string;
}

/** Exact metadata-only observation after a ScenePlan edition has been persisted. */
export interface DevStoryboardSceneGraphObservation {
  readonly resolution: "RESOLVED_EXACT" | "NOT_FOUND_IN_CALLER_SCOPE" | "STALE" | "UNKNOWN";
  readonly observedAt: string;
  readonly scenePlanRef?: Readonly<Record<string, string>>;
  readonly projectRevisionRef?: Readonly<Record<string, string>>;
  readonly timelineRef?: Readonly<Record<string, string>>;
  readonly sceneGraphs: readonly Readonly<Record<string, unknown>>[];
  readonly sourceRightsDisposition: "UNKNOWN";
  readonly reviewDisposition: "UNKNOWN";
  readonly contentBytesReturned: false;
  readonly renderAdmission: "NOT_ADMITTED";
}

type JsonRecord = Record<string, unknown>;
type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const OPAQUE_ARTIFACT_VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const REQUEST_ID = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;

/** A small explicit client for the loopback-only, noncanonical DEV_ONLY endpoints. */
export class MediaDevProjectTimelineClient {
  private readonly origin: string;
  private readonly fetcher: FetchLike;

  constructor(private readonly options: DevProjectTimelineClientOptions) {
    this.origin = validateLoopbackOrigin(options.baseUrl);
    this.fetcher = options.fetch ?? globalThis.fetch;
    if (typeof this.fetcher !== "function") {
      throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "A Fetch implementation is required.");
    }
  }

  async getContext(signal?: AbortSignal): Promise<DevProjectContext> {
    const value = await this.request("GET", "/dev/v1/context", undefined, signal, false);
    const context = record(value, "context response");
    const capabilities = record(context.capabilities, "context capabilities");
    if (context.scope !== "DEV_ONLY"
      || !isNonEmpty(context.tenantId)
      || !isNonEmpty(context.principalId)
      || !isNonEmpty(context.selectedAuthorizedWorkspaceId)
      || !isNonEmpty(context.workspaceName)
      || !isNonEmpty(context.authority)
      || typeof capabilities.artifactUpload !== "boolean"
      || typeof capabilities.artifactRead !== "boolean") {
      throw invalidResponse("DEV_ONLY context response is incomplete or outside its declared scope.");
    }
    return context as unknown as DevProjectContext;
  }

  async getArtifactUploadPolicy(signal?: AbortSignal): Promise<DevArtifactUploadPolicy> {
    const value = await this.request("GET", "/dev/v1/artifact-upload-policy", undefined, signal, false);
    const policy = record(value, "artifact upload policy response");
    if (Object.keys(policy).length !== 3
      || policy.schemaVersion !== "media.dev.artifact-upload-policy.v1"
      || policy.scope !== "DEV_ONLY"
      || !Number.isSafeInteger(policy.maxChunkBytes)
      || (policy.maxChunkBytes as number) < 1
      || (policy.maxChunkBytes as number) > 32 * 1024 * 1024) {
      throw invalidResponse("Artifact upload policy is malformed or outside its declared DEV_ONLY scope.");
    }
    return policy as unknown as DevArtifactUploadPolicy;
  }

  async getOwnedArtifact(artifactId: string, signal?: AbortSignal): Promise<DevOwnedArtifact> {
    const id = validateOpaqueId(artifactId, "artifactId");
    const context = await this.getContext(signal);
    if (!context.capabilities.artifactRead) {
      throw new MediaDevProjectTimelineError(
        "ARTIFACT_READ_PERMISSION_REQUIRED", 403,
        "The verified DEV_ONLY identity does not have permission to inspect source artifacts.",
      );
    }
    const value = await this.request("GET", `/api/v1/artifacts/${id}`, undefined, signal, false);
    const artifact = record(value, "owned artifact response");
    const artifactVersionId = artifact.artifactVersionId;
    const sha256 = artifact.sha256;
    if (artifact.tenantId !== context.tenantId || artifact.principalId !== context.principalId
      || artifact.artifactId !== artifactId || !isNonEmpty(artifact.fileName) || !isNonEmpty(artifact.contentType)
      || !isOpaqueArtifactVersionId(artifactVersionId)
      || typeof sha256 !== "string" || !/^[a-f0-9]{64}$/u.test(sha256)) {
      throw invalidResponse("Artifact response does not match the authenticated DEV_ONLY owner identity.");
    }
    return {
      tenantId: context.tenantId,
      principalId: context.principalId,
      artifactId,
      artifactVersionId,
      fileName: artifact.fileName,
      contentType: artifact.contentType,
      sha256,
    };
  }

  async getProjectSourceArtifact(projectId: string, artifactId: string, signal?: AbortSignal): Promise<DevProjectSourceArtifact> {
    const project = validateOpaqueId(projectId, "projectId");
    const id = validateOpaqueId(artifactId, "artifactId");
    const context = await this.getContext(signal);
    if (!context.capabilities.artifactRead) {
      throw new MediaDevProjectTimelineError(
        "ARTIFACT_READ_PERMISSION_REQUIRED", 403,
        "The verified DEV_ONLY identity does not have permission to inspect source artifacts.",
      );
    }
    const value = await this.request("GET",
      `/dev/v1/projects/${encodeURIComponent(project)}/source-artifacts/${encodeURIComponent(id)}/metadata`,
      undefined, signal, false);
    const artifact = record(value, "project source artifact metadata response");
    if (!exactKeys(artifact, ["projectId", "artifactId", "artifactVersionId", "fileName", "contentType",
      "sizeBytes", "sha256", "observedAt", "scope"])) {
      throw invalidResponse("Project source artifact metadata does not match its declared DEV_ONLY shape.");
    }
    const artifactVersionId = artifact.artifactVersionId;
    const sha256 = artifact.sha256;
    const observedAt = artifact.observedAt;
    if (artifact.projectId !== project || artifact.artifactId !== id
      || !isOpaqueArtifactVersionId(artifactVersionId)
      || !isNonEmpty(artifact.fileName) || !isNonEmpty(artifact.contentType)
      || !Number.isSafeInteger(artifact.sizeBytes) || (artifact.sizeBytes as number) < 1
      || typeof sha256 !== "string" || !/^[a-f0-9]{64}$/u.test(sha256)
      || !isNonEmpty(observedAt) || !/^\d{4}-\d{2}-\d{2}T[^\s]+Z$/u.test(observedAt)
      || !Number.isFinite(Date.parse(observedAt)) || artifact.scope !== "DEV_ONLY") {
      throw invalidResponse("Project source metadata does not match the requested owner scope or exact artifact version.");
    }
    return {
      tenantId: context.tenantId,
      principalId: context.principalId,
      projectId: project,
      artifactId: id,
      artifactVersionId,
      fileName: artifact.fileName,
      contentType: artifact.contentType,
      sizeBytes: artifact.sizeBytes as number,
      sha256,
      observedAt,
      scope: "DEV_ONLY",
    };
  }

  async createProject(request: CreateDevProjectRequest, signal?: AbortSignal): Promise<DevProjectCreated> {
    validateProjectRequest(request);
    const value = await this.request("POST", "/dev/v1/projects", request, signal, true, request.requestId);
    const result = record(value, "project creation response");
    const project = parseProject(result.project);
    const initialRevision = parseRevision(result.initialRevision);
    if (result.scope !== "DEV_ONLY" || typeof result.createdNow !== "boolean"
      || initialRevision.projectId !== project.projectId || initialRevision.tenantId !== project.tenantId
      || project.workspaceId !== request.selectedAuthorizedWorkspaceId || initialRevision.timelines.length !== 0) {
      throw invalidResponse("Project creation response does not match the requested DEV_ONLY workspace and empty initial revision.");
    }
    return result as unknown as DevProjectCreated;
  }

  async getProject(projectId: string, signal?: AbortSignal): Promise<DevProjectRead> {
    const value = await this.request("GET", `/dev/v1/projects/${validateOpaqueId(projectId, "projectId")}`, undefined, signal, false);
    const result = record(value, "project read response");
    const project = parseProject(result.project);
    const currentRevision = parseRevision(result.currentRevision);
    if (result.scope !== "DEV_ONLY" || project.projectId !== projectId || currentRevision.projectId !== project.projectId
      || currentRevision.tenantId !== project.tenantId || currentRevision.revisionId !== project.headRevisionId) {
      throw invalidResponse("Project read response does not match its current revision head.");
    }
    return result as unknown as DevProjectRead;
  }

  /**
   * Reads one metadata-only page from the host's point-in-time project snapshot.
   * The search control is intentionally local to observed rows; the wire request
   * carries only the selected workspace and optional opaque continuation token.
   */
  async listProjects(workspaceId: string, pageToken?: string, signal?: AbortSignal): Promise<DevProjectListResult> {
    validateOpaqueId(workspaceId, "workspaceId");
    if (pageToken !== undefined && (typeof pageToken !== "string"
      || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}$/u.test(pageToken))) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "pageToken must be an opaque value of at most 2048 characters.");
    }
    const context = await this.getContext(signal);
    if (workspaceId !== context.selectedAuthorizedWorkspaceId) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Project listing is limited to the workspace selected by the verified DEV_ONLY host context.");
    }
    const expectedFingerprint = await projectListQueryFingerprint(
      workspaceId, pageToken, context.tenantId, context.principalId,
    );
    const query = new URLSearchParams({ workspaceId });
    if (pageToken !== undefined) query.set("pageToken", pageToken);
    const value = await this.request("GET", `/dev/v1/projects?${query.toString()}`, undefined, signal, false);
    const page = await parseProjectListResult(value, context, workspaceId, expectedFingerprint);
    if (page.outcome === "OBSERVED" && page.nextPageToken === pageToken) {
      throw invalidResponse("Project list observation repeated the requested page token.");
    }
    return page;
  }

  async createTimeline(projectId: string, request: CreateDevTimelineRequest, signal?: AbortSignal): Promise<DevRevisionRead> {
    const id = validateOpaqueId(projectId, "projectId");
    validateOpaqueId(request.expectedHeadRevisionId, "expectedHeadRevisionId");
    validateOpaqueId(request.timelineId, "timelineId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["expectedHeadRevisionId", "timelineId", "requestId"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline creation request fields do not match its declared type.");
    }
    const value = await this.request("POST", `/dev/v1/projects/${id}/timelines`, request, signal, true, request.requestId);
    const result = record(value, "timeline creation response");
    const revision = parseRevision(result.revision);
    const matchingTimelines = revision.timelines.filter((timeline) => timeline.graph.timelineId === request.timelineId);
    if (result.scope !== "DEV_ONLY" || revision.projectId !== projectId
      || revision.parentRevisionId !== request.expectedHeadRevisionId || matchingTimelines.length !== 1
      || matchingTimelines[0]!.graph.scenes.length !== 0
      || matchingTimelines[0]!.graph.tracks.length !== 0
      || matchingTimelines[0]!.graph.clips.length !== 0) {
      throw invalidResponse("Timeline creation response does not match the requested project head and empty timeline graph.");
    }
    return result as unknown as DevRevisionRead;
  }

  async readTimelineCreateReceipt(projectId: string, request: CreateDevTimelineRequest,
                                  signal?: AbortSignal): Promise<DevTimelineCreateReceipt> {
    const project = validateOpaqueId(projectId, "projectId");
    validateOpaqueId(request.expectedHeadRevisionId, "expectedHeadRevisionId");
    validateOpaqueId(request.timelineId, "timelineId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["expectedHeadRevisionId", "timelineId", "requestId"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline create receipt request fields are invalid.");
    }
    const result = record(await this.request("POST",
      `/dev/v1/projects/${project}/timelines/receipt`, request, signal, false), "timeline create receipt");
    if (result.scope !== "DEV_ONLY" || result.requestId !== request.requestId) {
      throw invalidResponse("Timeline create receipt does not match the original request identity.");
    }
    if (result.outcome === "APPLIED"
      && exactKeys(result, ["scope", "outcome", "requestId", "revisionId"])
      && typeof result.revisionId === "string" && result.revisionId !== request.expectedHeadRevisionId) {
      validateOpaqueId(result.revisionId, "revisionId");
      return { outcome: result.outcome, requestId: request.requestId, revisionId: result.revisionId };
    }
    if ((result.outcome === "OUTCOME_UNKNOWN" || result.outcome === "IDEMPOTENCY_CONFLICT")
      && exactKeys(result, ["scope", "outcome", "requestId"])) {
      return { outcome: result.outcome, requestId: request.requestId };
    }
    throw invalidResponse("Timeline create receipt does not match the original request.");
  }

  async editTimeline(projectId: string, timelineId: string, request: EditDevTimelineRequest,
                     signal?: AbortSignal): Promise<DevRevisionRead> {
    const project = validateOpaqueId(projectId, "projectId");
    const timeline = validateOpaqueId(timelineId, "timelineId");
    validateOpaqueId(request.expectedHeadRevisionId, "expectedHeadRevisionId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["expectedHeadRevisionId", "edits", "requestId"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline edit request fields do not match its declared type.");
    }
    validateTimelineEdits(request.edits);
    const value = await this.request("POST", `/dev/v1/projects/${project}/timelines/${timeline}/edits`,
      request, signal, true, request.requestId);
    const result = record(value, "timeline edit response");
    const revision = parseRevision(result.revision);
    const matchingTimelines = revision.timelines.filter((snapshot) => snapshot.graph.timelineId === timelineId);
    if (result.scope !== "DEV_ONLY" || revision.projectId !== projectId
      || revision.parentRevisionId !== request.expectedHeadRevisionId || matchingTimelines.length !== 1
      || revision.revisionId === request.expectedHeadRevisionId) {
      throw invalidResponse("Timeline edit response does not match the requested project head and timeline.");
    }
    const clips = matchingTimelines[0]!.graph.clips;
    const finalClipEdits = new Map<string, DevTimelineClip | null>();
    for (const edit of request.edits) {
      if (edit.type === "putClip") {
        finalClipEdits.set(edit.clip.clipId, edit.clip);
      } else if (edit.type === "removeClip") {
        finalClipEdits.set(edit.clipId, null);
      }
    }
    for (const [clipId, expected] of finalClipEdits) {
      const matches = clips.filter((clip) => clip.clipId === clipId);
      if (expected === null ? matches.length !== 0
        : matches.length !== 1 || !sameClip(matches[0]!, expected)) {
        throw invalidResponse("Timeline edit response does not preserve the requested clip operation identity and exact source/time values.");
      }
    }
    return result as unknown as DevRevisionRead;
  }

  async readEditReceipt(projectId: string, timelineId: string, request: EditDevTimelineRequest,
                        signal?: AbortSignal): Promise<DevTimelineEditReceipt> {
    const project = validateOpaqueId(projectId, "projectId");
    const timeline = validateOpaqueId(timelineId, "timelineId");
    validateOpaqueId(request.expectedHeadRevisionId, "expectedHeadRevisionId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["expectedHeadRevisionId", "edits", "requestId"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline receipt request fields are invalid.");
    }
    validateTimelineEdits(request.edits);
    const result = record(await this.request("POST",
      `/dev/v1/projects/${project}/timelines/${timeline}/edits/receipt`, request, signal, false),
      "timeline edit receipt");
    if (result.scope === "DEV_ONLY" && result.requestId === request.requestId) {
      if (result.outcome === "APPLIED" && exactKeys(result, ["scope", "outcome", "requestId", "revisionId"])
        && typeof result.revisionId === "string" && result.revisionId !== request.expectedHeadRevisionId) {
        validateOpaqueId(result.revisionId, "revisionId");
        return { outcome: result.outcome, requestId: request.requestId, revisionId: result.revisionId };
      }
      if ((result.outcome === "OUTCOME_UNKNOWN" || result.outcome === "IDEMPOTENCY_CONFLICT")
        && exactKeys(result, ["scope", "outcome", "requestId"])) {
        return { outcome: result.outcome, requestId: request.requestId };
      }
    }
    throw invalidResponse("Timeline edit receipt does not match the original request.");
  }

  async restoreRevision(projectId: string, request: RestoreDevProjectRevisionRequest,
                        signal?: AbortSignal): Promise<DevRevisionRead> {
    const project = validateOpaqueId(projectId, "projectId");
    if (!request || typeof request !== "object") {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "A revision restore request is required.");
    }
    validateOpaqueId(request.expectedHeadRevisionId, "expectedHeadRevisionId");
    validateOpaqueId(request.targetRevisionId, "targetRevisionId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["expectedHeadRevisionId", "targetRevisionId", "requestId"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Restore request fields do not match its declared type.");
    }
    const target = await this.getRevision(projectId, request.targetRevisionId, signal);
    const value = await this.request("POST", `/dev/v1/projects/${project}/restore`, request, signal, true, request.requestId);
    const result = record(value, "revision restore response");
    const revision = parseRevision(result.revision);
    if (result.scope !== "DEV_ONLY" || revision.projectId !== projectId
      || revision.tenantId !== target.revision.tenantId
      || revision.parentRevisionId !== request.expectedHeadRevisionId
      || revision.revisionId === request.expectedHeadRevisionId
      || revision.revisionId === request.targetRevisionId
      || !sameTimelineGraphState(revision, target.revision)) {
      throw invalidResponse("Restore response does not match the requested target revision and project head.");
    }
    return result as unknown as DevRevisionRead;
  }

  /** Saves an immutable source-bound ScenePlan through the authenticated local DEV host. */
  async saveStoryboardPlan(projectId: string, request: SaveDevStoryboardPlanRequest,
                            signal?: AbortSignal): Promise<DevStoryboardPlanAcknowledged> {
    const project = validateOpaqueId(projectId, "projectId");
    validateRequestId(request.requestId);
    if (!exactKeys(request, ["requestId", "expectedParentOrRevision", "scenePlanRef", "sceneRefs", "timelineRef", "authoredDraft"])) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard save request fields do not match its declared type.");
    }
    const parentObject = record(request.expectedParentOrRevision, "storyboard expected parent");
    const parentType = parentObject.objectType;
    if (parentType !== "media.domain.project-revision" && parentType !== "media.domain.scene-plan") {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard parent must be a ProjectRevision or ScenePlan.");
    }
    const authoredDraft = record(request.authoredDraft, "authored storyboard draft") as unknown as DevStoryboardAuthoredDraft;
    const context = await this.getContext(signal);
    const planRef = validateDevCanonicalReference(request.scenePlanRef, "media.domain.scene-plan",
      { tenantId: context.tenantId, projectId: project });
    const parentRef = validateDevCanonicalReference(request.expectedParentOrRevision,
      parentType, { tenantId: context.tenantId, projectId: project });
    const timelineRef = validateDevCanonicalReference(request.timelineRef, "media.domain.timeline",
      { tenantId: context.tenantId, projectId: project });
    if (!Array.isArray(request.sceneRefs) || request.sceneRefs.length < 1 || request.sceneRefs.length > 256) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard sceneRefs must contain 1-256 exact versions.");
    }
    const sceneRefs = request.sceneRefs.map((ref) => validateDevCanonicalReference(ref,
      "media.domain.scene-graph", { tenantId: context.tenantId, projectId: project }));
    if (new Set(sceneRefs.map(canonicalJson)).size !== sceneRefs.length) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard sceneRefs must be unique.");
    }
    const authoredRevision = validateDevCanonicalReference(authoredDraft.projectRevisionRef,
      "media.domain.project-revision", { tenantId: context.tenantId, projectId: project });
    if (parentType === "media.domain.project-revision") {
      if (canonicalJson(parentRef) !== canonicalJson(authoredRevision)) {
        throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Expected project revision must equal the authored project revision.");
      }
    } else if (parentRef.identity.scenePlanId !== planRef.identity.scenePlanId
      || parentRef.identity.semanticVersion === planRef.identity.semanticVersion) {
        throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard parent must be an earlier edition of this ScenePlan.");
    }
    if (!Array.isArray(authoredDraft.scenes) || authoredDraft.scenes.length !== sceneRefs.length
      || !Array.isArray(authoredDraft.transitionSpecs)) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Authored scenes must map one-to-one to the exact ordered SceneGraph references.");
    }
    const effect = {
      operationRef: "media.operation.action.save-storyboard-revision",
      actionRef: "media.action.save-storyboard-revision",
      requestId: request.requestId,
      exactTarget: planRef,
      expectedParentOrRevision: parentRef,
      payload: {
        scenePlanRef: planRef,
        sceneRefs,
        timelineRef,
        authoredDraft,
      },
    };
    const targetDigest = await digestCanonical(planRef);
    const body = {
      ...effect,
      explicitConfirmation: {
        confirmed: true,
        targetRef: planRef,
        effectDigest: await digestCanonical(effect),
      },
    };
    const value = await this.request("POST", `/dev/v1/projects/${project}/storyboard-plans`, body,
      signal, true, request.requestId);
    const result = record(value, "storyboard save response");
    if (!exactKeys(result, ["operationRef", "actionRef", "outcome", "requestId", "targetRefs", "ownerReceipt",
      "persistedEdition", "boundRefs", "observedAt"])
      || result.operationRef !== "media.operation.action.save-storyboard-revision"
      || result.actionRef !== "media.action.save-storyboard-revision"
      || result.outcome !== "ACKNOWLEDGED" || result.requestId !== request.requestId
      || !Array.isArray(result.targetRefs) || result.targetRefs.length !== 1
      || canonicalJson(result.targetRefs[0]) !== canonicalJson(planRef)
      || !isNonEmpty(result.observedAt) || !Number.isFinite(Date.parse(result.observedAt))) {
      throw invalidResponse("Storyboard result does not match the exact requested action, target, or request identity.");
    }
    const receipt = record(result.ownerReceipt, "storyboard ownerReceipt");
    if (!exactKeys(receipt, ["operationRef", "actionRef", "requestId", "targetDigest", "acceptedAt", "receiptDigest", "storeReceiptRef"])
      || receipt.operationRef !== effect.operationRef || receipt.actionRef !== effect.actionRef
      || receipt.requestId !== request.requestId || receipt.targetDigest !== targetDigest
      || typeof receipt.acceptedAt !== "string" || !Number.isFinite(Date.parse(receipt.acceptedAt))
      || typeof receipt.receiptDigest !== "string" || !/^sha256:[a-f0-9]{64}$/u.test(receipt.receiptDigest)
      || typeof receipt.storeReceiptRef !== "string" || !isNonEmpty(receipt.storeReceiptRef)) {
      throw invalidResponse("Storyboard receipt is incomplete or does not identify the exact durable save.");
    }
    const expectedReceiptDigest = await digestText(`${request.requestId}\u0000${targetDigest}\u0000${receipt.storeReceiptRef}\u0000${receipt.acceptedAt}`);
    if (receipt.receiptDigest !== expectedReceiptDigest) throw invalidResponse("Storyboard receipt digest does not match its saved receipt fields.");

    const edition = record(result.persistedEdition, "persisted storyboard edition");
    if (!exactKeys(edition, ["scenePlanRef", "projectRevisionRef", "storyTimebase", "brief", "scenes", "transitionSpecs", "state"])
      || canonicalJson(edition.scenePlanRef) !== canonicalJson(planRef)
      || canonicalJson(edition.projectRevisionRef) !== canonicalJson(authoredRevision)
      || edition.state !== "PERSISTED_DRAFT" || !Array.isArray(edition.scenes)
      || !Array.isArray(edition.transitionSpecs)) {
      throw invalidResponse("Persisted storyboard edition does not match the exact target and project revision.");
    }
    assertPersistedStoryboardMatches(edition, authoredDraft);
    const bound = record(result.boundRefs, "storyboard boundRefs");
    if (!exactKeys(bound, ["projectRevisionRef", "timelineRef", "orderedSceneRefs"])
      || canonicalJson(bound.projectRevisionRef) !== canonicalJson(authoredRevision)
      || canonicalJson(bound.timelineRef) !== canonicalJson(timelineRef)
      || canonicalJson(bound.orderedSceneRefs) !== canonicalJson(sceneRefs)) {
      throw invalidResponse("Persisted storyboard bindings differ from the exact ordered references submitted.");
    }
    return result as unknown as DevStoryboardPlanAcknowledged;
  }

  /** Reads the exact persisted plan bindings and SceneGraph metadata; this grants no rights, review, or render admission. */
  async resolveStoryboardSceneGraphs(projectId: string, request: SaveDevStoryboardPlanRequest,
                                     signal?: AbortSignal): Promise<DevStoryboardSceneGraphObservation> {
    const project = validateOpaqueId(projectId, "projectId");
    const context = await this.getContext(signal);
    const scope = { tenantId: context.tenantId, projectId: project };
    const planRef = validateDevCanonicalReference(request.scenePlanRef, "media.domain.scene-plan", scope);
    const projectRevisionRef = validateDevCanonicalReference(request.authoredDraft.projectRevisionRef,
      "media.domain.project-revision", scope);
    const timelineRef = validateDevCanonicalReference(request.timelineRef, "media.domain.timeline", scope);
    if (!Array.isArray(request.sceneRefs) || request.sceneRefs.length < 1 || request.sceneRefs.length > 256) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard sceneRefs must contain 1-256 exact versions.");
    }
    const sceneRefs = request.sceneRefs.map((ref) => validateDevCanonicalReference(ref,
      "media.domain.scene-graph", scope));
    if (new Set(sceneRefs.map(canonicalJson)).size !== sceneRefs.length) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard sceneRefs must be unique.");
    }
    const body = {
      scenePlanRef: { projectId: project, scenePlanId: planRef.identity.scenePlanId!, semanticVersion: planRef.identity.semanticVersion! },
      projectRevisionRef: { projectId: project, revisionId: projectRevisionRef.identity.revisionId! },
      timelineRef: { projectId: project, timelineId: timelineRef.identity.timelineId!, semanticVersionId: timelineRef.identity.semanticVersionId! },
      sceneRefs: sceneRefs.map((ref) => ({ projectId: project, sceneGraphId: ref.identity.sceneGraphId!, semanticVersion: ref.identity.semanticVersion! })),
    };
    const value = await this.request("POST", `/dev/v1/projects/${project}/storyboard-scene-graphs/resolve`,
      body, signal, false);
    const result = record(value, "storyboard SceneGraph metadata observation");
    const expectedBaseKeys = ["resolution", "observedAt", "sceneGraphs", "sourceRightsDisposition", "reviewDisposition", "contentBytesReturned", "renderAdmission"];
    const supportedResolutions = new Set(["RESOLVED_EXACT", "NOT_FOUND_IN_CALLER_SCOPE", "STALE", "UNKNOWN"]);
    if (typeof result.resolution !== "string" || !supportedResolutions.has(result.resolution)
      || typeof result.observedAt !== "string" || !Number.isFinite(Date.parse(result.observedAt))
      || !Array.isArray(result.sceneGraphs) || result.sourceRightsDisposition !== "UNKNOWN"
      || result.reviewDisposition !== "UNKNOWN" || result.contentBytesReturned !== false
      || result.renderAdmission !== "NOT_ADMITTED") {
      throw invalidResponse("Storyboard metadata result must preserve UNKNOWN rights/review and NOT_ADMITTED rendering.");
    }
    if (result.resolution !== "RESOLVED_EXACT") {
      if (!exactKeys(result, expectedBaseKeys) || result.sceneGraphs.length !== 0) {
        throw invalidResponse("A negative storyboard metadata result must contain no partial graph observations.");
      }
      return result as unknown as DevStoryboardSceneGraphObservation;
    }
    if (!exactKeys(result, [...expectedBaseKeys, "scenePlanRef", "projectRevisionRef", "timelineRef"])
      || !sameResolvedReference(result.scenePlanRef, planRef.identity, ["tenantId", "projectId", "scenePlanId", "semanticVersion"])
      || !sameResolvedReference(result.projectRevisionRef, projectRevisionRef.identity, ["tenantId", "projectId", "revisionId"])
      || !sameResolvedReference(result.timelineRef, timelineRef.identity, ["tenantId", "projectId", "timelineId", "semanticVersionId"])
      || result.sceneGraphs.length !== sceneRefs.length) {
      throw invalidResponse("Resolved storyboard metadata must match the exact persisted plan, revision, timeline, and ordered graph references.");
    }
    for (let index = 0; index < sceneRefs.length; index += 1) {
      const graph = record(result.sceneGraphs[index], `resolved SceneGraph ${index + 1}`);
      if (!exactKeys(graph, ["sceneGraphRef", "contentDigest", "assetVersionRefs"])
        || typeof graph.contentDigest !== "string" || !/^sha256:[a-f0-9]{64}$/u.test(graph.contentDigest)
        || !Array.isArray(graph.assetVersionRefs)
        || !sameResolvedReference(graph.sceneGraphRef, sceneRefs[index]!.identity,
          ["tenantId", "projectId", "sceneGraphId", "semanticVersion"])) {
        throw invalidResponse(`Resolved SceneGraph ${index + 1} does not match its exact ordered reference or metadata schema.`);
      }
      for (let assetIndex = 0; assetIndex < graph.assetVersionRefs.length; assetIndex += 1) {
        const asset = record(graph.assetVersionRefs[assetIndex], `SceneGraph ${index + 1} asset ${assetIndex + 1}`);
        if (!exactKeys(asset, ["mediaAssetRef", "artifactVersionRef"])) {
          throw invalidResponse(`SceneGraph ${index + 1} asset ${assetIndex + 1} has an invalid exact reference shape.`);
        }
        const mediaAsset = record(asset.mediaAssetRef, "SceneGraph media asset reference");
        const artifactVersion = record(asset.artifactVersionRef, "SceneGraph artifact version reference");
        if (!exactKeys(mediaAsset, ["tenantId", "projectId", "assetId"])
          || !exactKeys(artifactVersion, ["tenantId", "artifactId", "versionId"])
          || mediaAsset.tenantId !== context.tenantId || mediaAsset.projectId !== project
          || artifactVersion.tenantId !== context.tenantId
          || typeof mediaAsset.assetId !== "string" || !OPAQUE_ID.test(mediaAsset.assetId)
          || typeof artifactVersion.artifactId !== "string" || !OPAQUE_ID.test(artifactVersion.artifactId)
          || typeof artifactVersion.versionId !== "string" || !OPAQUE_ARTIFACT_VERSION_ID.test(artifactVersion.versionId)) {
          throw invalidResponse(`SceneGraph ${index + 1} asset ${assetIndex + 1} is outside the exact caller/project scope.`);
        }
      }
    }
    return result as unknown as DevStoryboardSceneGraphObservation;
  }

  async getRevision(projectId: string, revisionId: string, signal?: AbortSignal): Promise<DevRevisionRead> {
    const project = validateOpaqueId(projectId, "projectId");
    const revision = validateOpaqueId(revisionId, "revisionId");
    const value = await this.request("GET", `/dev/v1/projects/${project}/revisions/${revision}`, undefined, signal, false);
    const result = record(value, "revision read response");
    const snapshot = parseRevision(result.revision);
    if (result.scope !== "DEV_ONLY" || snapshot.projectId !== projectId || snapshot.revisionId !== revisionId) {
      throw invalidResponse("Revision read response does not match the requested identity.");
    }
    return result as unknown as DevRevisionRead;
  }

  /** Issue exactly once. Resolve a lost response by reading the immutable approval reference. */
  async approveFileNarration(target: DevFileNarrationApprovalTarget, expiresAt: string,
                             signal?: AbortSignal): Promise<DevFileNarrationApproval> {
    const expected = approvalTarget(target);
    // Use an exactly representable expiry, including across PostgreSQL timestamp readback.
    if (!isInstant(expiresAt) || /\.\d{4,}Z$/u.test(expiresAt)) throw invalidEditFields();
    const { projectId, revisionId, timelineVersion, clipId } = expected;
    const { revision } = await this.getRevision(projectId, revisionId, signal);
    const timelines = revision.timelines.filter(t => t.semanticVersionId === timelineVersion);
    const clips = timelines.length === 1 ? timelines[0]!.graph.clips.filter(c => c.clipId === clipId) : [];
    const clip = clips[0];
    const file = clip?.fileNarrationSource;
    if (clips.length !== 1 || !clip || !file || file.performanceApprovalRef !== expected.performanceApprovalRef) {
      throw invalidResponse("The immutable revision does not identify the selected FILE narration approval.");
    }
    const observed = await this.mutateApproval(expected, APPROVAL_PATH,
      { projectId, revisionId, timelineVersion, clipId, expiresAt }, signal);
    if (observed.audioArtifactId !== clip.source.artifactId || observed.audioVersionId !== clip.source.artifactVersionId
        || observed.scriptArtifactId !== file.approvedScript.artifactId || observed.scriptVersionId !== file.approvedScript.versionId
        || observed.narrationId !== file.narrationId || observed.audioSha256 !== file.contentSha256
        || observed.locale !== file.locale || observed.timeMapRef !== file.timeMapRef
        || observed.purposeRef !== file.purposeRef || observed.voiceRightsRef !== file.voiceRightsRef) {
      throw new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "FILE approval does not match its source clip.");
    }
    return observed;
  }

  async getFileNarrationApproval(target: DevFileNarrationApprovalTarget,
                                 signal?: AbortSignal): Promise<DevFileNarrationApproval> {
    const expected = approvalTarget(target);
    const path = APPROVAL_PATH + "/" + encodeURIComponent(expected.performanceApprovalRef);
    return parseApproval(await this.request("GET", path, undefined, signal, false), expected);
  }

  async revokeFileNarrationApproval(target: DevFileNarrationApprovalTarget, reason: string,
                                    signal?: AbortSignal): Promise<DevFileNarrationApproval> {
    const expected = approvalTarget(target);
    if (!isNonEmpty(reason) || reason.trim() !== reason || reason.length > 2000 || /[\x00-\x1f\x7f-\x9f]/u.test(reason)) {
      throw invalidEditFields();
    }
    const current = await this.getFileNarrationApproval(expected, signal);
    if (current.revocation) {
      if (current.revocation.reason === reason) return current;
      throw new MediaDevProjectTimelineError("APPROVAL_ALREADY_REVOKED", 409, "The existing revocation reason differs.");
    }
    return this.mutateApproval(expected, APPROVAL_PATH + "/" + encodeURIComponent(expected.performanceApprovalRef)
      + "/revoke", { reason }, signal);
  }

  private async mutateApproval(expected: DevFileNarrationApprovalTarget, path: string,
                               body: { reason: string } | { expiresAt: string; projectId: string; revisionId: string; timelineVersion: string; clipId: string }, signal?: AbortSignal) {
    try {
      const value = await this.request("POST", path, body, signal, true);
      const observed = parseApproval(value, expected);
      if ("reason" in body ? observed.revocation?.reason !== body.reason
          : !sameExpiry(observed.expiresAt, body.expiresAt) || observed.revocation !== null) {
        throw invalidResponse("FILE approval result does not match the requested decision.");
      }
      return observed;
    } catch (error) {
      if (!(error instanceof MediaDevProjectTimelineError)
          || !["OUTCOME_UNKNOWN", "INVALID_RESPONSE"].includes(error.code)) throw error;
      try {
        const found = await this.getFileNarrationApproval(expected, signal);
        if ("reason" in body ? found.revocation?.reason === body.reason
            : sameExpiry(found.expiresAt, body.expiresAt) && found.revocation === null) return found;
      } catch { /* A failed read cannot disprove an earlier append. */ }
      throw new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", error.status,
        "Read the exact FILE narration approval before retrying.", { performanceApprovalRef: expected.performanceApprovalRef });
    }
  }

  private async request(method: "GET" | "POST", path: string, body: unknown,
                        signal: AbortSignal | undefined, mutating: boolean, requestId?: string): Promise<unknown> {
    let token: string;
    try { token = typeof this.options.bearerToken === "function" ? await this.options.bearerToken() : this.options.bearerToken; }
    catch { throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "The DEV_ONLY bearer token is unavailable."); }
    if (!isNonEmpty(token) || token.startsWith("Bearer ")) {
      throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "A raw DEV_ONLY bearer token is required.");
    }
    let response: Response;
    try {
      response = await this.fetcher.call(globalThis, `${this.origin}${path}`, {
        method,
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: "application/json",
          ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
        credentials: "omit",
        redirect: "error",
        cache: "no-store",
        signal,
      });
    } catch {
      throw new MediaDevProjectTimelineError(
        mutating ? "OUTCOME_UNKNOWN" : "TRANSPORT_ERROR",
        0,
        mutating
          ? "The project mutation outcome is unknown; read the exact project before retrying."
          : "The local Media development host did not return a response.",
        requestId ? { requestId } : undefined,
      );
    }
    let parsed: unknown;
    try { parsed = await response.json(); }
    catch {
      if (mutating) {
        throw new MediaDevProjectTimelineError(
          "OUTCOME_UNKNOWN", response.status,
          "The Media host returned an unreadable response to a mutation; read the exact project head before retrying.",
          requestId ? { requestId } : undefined,
        );
      }
      throw invalidResponse("The Media development host returned a non-JSON response.");
    }
    if (!response.ok) {
      if (mutating && (response.status === 408 || response.status === 425
          || response.status === 429 || response.status >= 500)) {
        const payload = parsed && typeof parsed === "object" && !Array.isArray(parsed)
          ? parsed as JsonRecord
          : undefined;
        const error = payload?.error && typeof payload.error === "object" && !Array.isArray(payload.error)
          ? payload.error as JsonRecord
          : undefined;
        const responseCode = error && isNonEmpty(error.code) ? error.code : "HTTP_ERROR";
        const details = error?.details && typeof error.details === "object" && !Array.isArray(error.details)
          ? error.details as Readonly<Record<string, unknown>>
          : undefined;
        throw new MediaDevProjectTimelineError(
          "OUTCOME_UNKNOWN", response.status,
          "The Media host did not confirm whether the mutation committed; read the exact project head before retrying.",
          { responseCode, ...(details ?? {}), ...(requestId ? { requestId } : {}) },
        );
      }
      const payload = record(parsed, "error response");
      const error = record(payload.error, "error response body");
      const code = isNonEmpty(error.code) ? error.code : "HTTP_ERROR";
      const message = isNonEmpty(error.message) ? error.message : "The local Media request failed.";
      const details = error.details && typeof error.details === "object" && !Array.isArray(error.details)
        ? error.details as Readonly<Record<string, unknown>>
        : undefined;
      throw new MediaDevProjectTimelineError(code, response.status, message, details);
    }
    return parsed;
  }
}

function validateLoopbackOrigin(value: string): string {
  let url: URL;
  try { url = new URL(value); }
  catch { throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "The DEV_ONLY host URL must be absolute."); }
  const host = url.hostname.toLowerCase();
  if (!(host === "localhost" || host === "127.0.0.1" || host === "[::1]" || host === "::1")
    || !(url.protocol === "http:" || url.protocol === "https:")
    || url.username || url.password || url.pathname !== "/" || url.search || url.hash) {
    throw new MediaDevProjectTimelineError(
      "INVALID_CONFIGURATION", 0,
      "DEV_ONLY credentials can be used only with an absolute loopback origin without path or URL credentials.",
    );
  }
  return url.origin;
}

function validateProjectRequest(request: CreateDevProjectRequest): void {
  validateOpaqueId(request.selectedAuthorizedWorkspaceId, "selectedAuthorizedWorkspaceId");
  if (typeof request.title !== "string" || !/\S/u.test(request.title) || [...request.title].length > 200) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Project title must be nonblank and at most 200 Unicode code points.");
  }
  if (typeof request.requestId !== "string" || !REQUEST_ID.test(request.requestId)) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Project requestId must be a 1-128 character opaque request identity.");
  }
}

function validateRequestId(requestId: string): void {
  if (typeof requestId !== "string" || !REQUEST_ID.test(requestId)) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline requestId must be a 1-128 character opaque idempotency key.");
  }
}

function validateTimelineEdits(edits: readonly DevTimelineEdit[]): void {
  if (!Array.isArray(edits) || edits.length < 1 || edits.length > 10_000) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline edits must contain between one and 10000 operations.");
  }
  for (const edit of edits) {
    if (!edit || typeof edit !== "object") {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Every timeline edit must be an object.");
    }
    switch (edit.type) {
      case "addScene":
        if (!exactKeys(edit, ["type", "sceneId", "order"])) throw invalidEditFields();
        validateOpaqueId(edit.sceneId, "sceneId");
        validateOrder(edit.order, "scene order");
        break;
      case "removeScene":
        if (!exactKeys(edit, ["type", "sceneId"])) throw invalidEditFields();
        validateOpaqueId(edit.sceneId, "sceneId");
        break;
      case "addTrack":
        if (!exactKeys(edit, ["type", "trackId", "sceneId", "trackKind", "order"])
          && !exactKeys(edit, ["type", "trackId", "sceneId", "trackKind", "order", "semanticRole"])) {
          throw invalidEditFields();
        }
        validateOpaqueId(edit.trackId, "trackId");
        validateOpaqueId(edit.sceneId, "sceneId");
        if (!["VIDEO", "AUDIO", "CAPTION", "OVERLAY"].includes(edit.trackKind)) {
          throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Track kind must be VIDEO, AUDIO, CAPTION, or OVERLAY.");
        }
        if ("semanticRole" in edit) {
          if (edit.semanticRole !== "CREDIT") {
            throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline semanticRole must be CREDIT when provided.");
          }
          if (edit.trackKind !== "OVERLAY") {
            throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "CREDIT semanticRole is valid only on an OVERLAY track.");
          }
        }
        validateOrder(edit.order, "track order");
        break;
      case "removeTrack":
        if (!exactKeys(edit, ["type", "trackId"])) throw invalidEditFields();
        validateOpaqueId(edit.trackId, "trackId");
        break;
      case "putClip":
        if (!exactKeys(edit, ["type", "clip"])) throw invalidEditFields();
        validateClip(edit.clip);
        break;
      case "removeClip":
        if (!exactKeys(edit, ["type", "clipId"])) throw invalidEditFields();
        validateOpaqueId(edit.clipId, "clipId");
        break;
      default:
        throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline edit type is not supported by this DEV_ONLY client.");
    }
  }
}

function exactKeys(value: object, expected: readonly string[]): boolean {
  const actual = Object.keys(value).sort();
  const wanted = [...expected].sort();
  return actual.length === wanted.length && actual.every((key, index) => key === wanted[index]);
}

function sameResolvedReference(value: unknown, expected: Readonly<Record<string, string>>,
                               keys: readonly string[]): boolean {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  const actual = value as Record<string, unknown>;
  return exactKeys(actual, keys) && keys.every((key) => actual[key] === expected[key]);
}

function validateOrder(value: number, label: string): void {
  if (!Number.isSafeInteger(value) || value < 0 || value > 2_147_483_647) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `${label} must be a non-negative 32-bit integer.`);
  }
}

function invalidEditFields(): MediaDevProjectTimelineError {
  return new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Timeline edit fields do not match its declared type.");
}

function sameTimelineGraphState(left: DevProjectRevision, right: DevProjectRevision): boolean {
  if (left.timelines.length !== right.timelines.length) return false;
  const leftById = new Map(left.timelines.map((snapshot) => [snapshot.graph.timelineId, snapshot.graph]));
  const rightById = new Map(right.timelines.map((snapshot) => [snapshot.graph.timelineId, snapshot.graph]));
  if (leftById.size !== rightById.size) return false;
  return [...leftById.entries()].every(([timelineId, graph]) => {
    const target = rightById.get(timelineId);
    return target !== undefined && canonicalJson(graph) === canonicalJson(target);
  });
}

function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(",")}]`;
  if (value && typeof value === "object") {
    const entries = Object.entries(value).sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0);
    return `{${entries.map(([key, nested]) => `${JSON.stringify(key)}:${canonicalJson(nested)}`).join(",")}}`;
  }
  return JSON.stringify(value) ?? "null";
}

function validateDevCanonicalReference(value: unknown, expectedType: string,
                                       scope: { readonly tenantId: string; readonly projectId: string }): DevCanonicalReference {
  const ref = record(value, "storyboard reference");
  if (!exactKeys(ref, ["objectType", "identity"]) || ref.objectType !== expectedType) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard reference type is invalid.");
  }
  const identity = record(ref.identity, "storyboard reference identity");
  const fields: Readonly<Record<string, readonly string[]>> = {
    "media.domain.project-revision": ["tenantId", "projectId", "revisionId"],
    "media.domain.scene-plan": ["tenantId", "projectId", "scenePlanId", "semanticVersion"],
    "media.domain.scene-graph": ["tenantId", "projectId", "sceneGraphId", "semanticVersion"],
    "media.domain.timeline": ["tenantId", "projectId", "timelineId", "semanticVersionId"],
    "media.domain.artifact-version": ["tenantId", "artifactId", "versionId"],
  };
  const expected = fields[expectedType];
  if (!expected || !exactKeys(identity, expected) || identity.tenantId !== scope.tenantId
    || ("projectId" in identity && identity.projectId !== scope.projectId)) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard reference identity is outside the authenticated project scope.");
  }
  for (const key of expected) {
    const field = identity[key];
    if (typeof field !== "string" || field.length === 0 || field !== field.trim()) {
      throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `Storyboard reference ${key} is invalid.`);
    }
    if (key === "semanticVersion" || key === "semanticVersionId") {
      if (!/^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$/u.test(field)) {
        throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `Storyboard reference ${key} is invalid.`);
      }
    } else if (key === "versionId") {
      if (!OPAQUE_ARTIFACT_VERSION_ID.test(field)) {
        throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Storyboard artifact version is invalid.");
      }
    } else validateOpaqueId(field, `storyboard reference ${key}`);
  }
  return { objectType: expectedType, identity: identity as Record<string, string> };
}

function assertPersistedStoryboardMatches(edition: JsonRecord, authoredDraft: DevStoryboardAuthoredDraft): void {
  const timebase = record(edition.storyTimebase, "persisted storyboard timebase");
  const authoredTimebase = record(authoredDraft.storyTimebase, "authored storyboard timebase");
  if (!sameStoryTimebase(timebase, authoredTimebase)) throw invalidResponse("Persisted STORY timebase differs from the authored clock identity or rate.");

  const expectedBrief = record(authoredDraft.brief, "authored storyboard brief");
  const savedBrief = record(edition.brief, "persisted storyboard brief");
  if (!exactKeys(savedBrief, ["briefId", "semanticVersion", "purpose", "narrative", "exactReferences"])
    || savedBrief.briefId !== expectedBrief.briefId || savedBrief.semanticVersion !== expectedBrief.semanticVersion
    || savedBrief.purpose !== expectedBrief.purpose || savedBrief.narrative !== expectedBrief.narrative
    || !sameCanonicalReferenceSet(savedBrief.exactReferences, expectedBrief.exactReferences)) {
    throw invalidResponse("Persisted SceneBrief differs from the authored versioned brief or exact source versions.");
  }

  const authoredScenes = authoredDraft.scenes;
  const savedScenes = edition.scenes as unknown[];
  if (!Array.isArray(authoredScenes) || savedScenes.length !== authoredScenes.length) {
    throw invalidResponse("Persisted scene list does not preserve the authored scene count and order.");
  }
  for (let index = 0; index < authoredScenes.length; index++) {
    const expected = record(authoredScenes[index], `authored scene ${index + 1}`);
    const saved = record(savedScenes[index], `persisted scene ${index + 1}`);
    if (!exactKeys(saved, ["sceneId", "order", "intent", "sourceVersionRefs", "interval", "continuity", "shots"])
      || saved.sceneId !== expected.sceneId || saved.order !== index || expected.order !== index
      || saved.intent !== expected.intent || saved.continuity !== expected.continuity
      || !sameCanonicalReferenceSet(saved.sourceVersionRefs, expected.sourceVersionRefs)
      || !sameStoryInterval(saved.interval, expected.interval, timebase)
      || !Array.isArray(saved.shots) || !Array.isArray(expected.shots) || saved.shots.length !== expected.shots.length) {
      throw invalidResponse(`Persisted scene ${index + 1} differs from its authored identity, source, interval, or order.`);
    }
    for (let shotIndex = 0; shotIndex < expected.shots.length; shotIndex++) {
      const expectedShot = record(expected.shots[shotIndex], `authored shot ${shotIndex + 1}`);
      const savedShot = record(saved.shots[shotIndex], `persisted shot ${shotIndex + 1}`);
      if (!exactKeys(savedShot, ["shotId", "order", "intent", "sourceVersionRefs", "interval"])
        || savedShot.shotId !== expectedShot.shotId || savedShot.order !== shotIndex || expectedShot.order !== shotIndex
        || savedShot.intent !== expectedShot.intent
        || !sameCanonicalReferenceSet(savedShot.sourceVersionRefs, expectedShot.sourceVersionRefs)
        || !sameStoryInterval(savedShot.interval, expectedShot.interval, timebase)) {
        throw invalidResponse(`Persisted shot ${shotIndex + 1} in scene ${index + 1} differs from the authored exact shot.`);
      }
    }
  }

  const expectedTransitions = authoredDraft.transitionSpecs;
  const savedTransitions = edition.transitionSpecs as unknown[];
  if (!Array.isArray(expectedTransitions) || savedTransitions.length !== expectedTransitions.length) {
    throw invalidResponse("Persisted transition list does not preserve the authored transition count and order.");
  }
  for (let index = 0; index < expectedTransitions.length; index++) {
    const expected = record(expectedTransitions[index], `authored transition ${index + 1}`);
    const saved = record(savedTransitions[index], `persisted transition ${index + 1}`);
    if (!exactKeys(saved, ["transitionId", "versionId", "fromSceneRef", "toSceneRef", "duration", "kind"])
      || saved.transitionId !== expected.transitionId || saved.versionId !== expected.versionId
      || saved.kind !== expected.kind || canonicalJson(saved.fromSceneRef) !== canonicalJson(expected.fromSceneRef)
      || canonicalJson(saved.toSceneRef) !== canonicalJson(expected.toSceneRef)
      || !sameStoryTime(saved.duration, expected.duration)
      || !storyTimeMatchesTimebase(saved.duration, timebase)) {
      throw invalidResponse(`Persisted transition ${index + 1} differs from its authored exact references or duration.`);
    }
  }
}

function sameCanonicalReferenceSet(left: unknown, right: unknown): boolean {
  if (!Array.isArray(left) || !Array.isArray(right) || left.length !== right.length) return false;
  const leftSet = left.map(canonicalJson).sort();
  const rightSet = right.map(canonicalJson).sort();
  return leftSet.every((item, index) => item === rightSet[index]);
}

function sameStoryTimebase(left: JsonRecord, right: JsonRecord): boolean {
  if (!exactKeys(left, ["clockKind", "clockId", "streamId", "originRef", "secondsPerTick", "originTicks", "unit"])
    || !exactKeys(right, ["clockKind", "clockId", "streamId", "originRef", "secondsPerTick", "originTicks", "unit"])) return false;
  const leftRate = record(left.secondsPerTick, "persisted STORY rate");
  const rightRate = record(right.secondsPerTick, "authored STORY rate");
  return left.clockKind === "story" && right.clockKind === "story" && left.unit === "tick" && right.unit === "tick"
    && left.clockId === right.clockId && left.streamId === right.streamId && left.originRef === right.originRef
    && left.originTicks === right.originTicks && sameRate(leftRate, rightRate);
}

function sameStoryInterval(leftValue: unknown, rightValue: unknown, timebase: JsonRecord): boolean {
  const left = record(leftValue, "persisted storyboard interval");
  const right = record(rightValue, "authored storyboard interval");
  if (!exactKeys(left, ["start", "end"]) || !exactKeys(right, ["start", "end"])) return false;
  return sameStoryTime(left.start, right.start) && sameStoryTime(left.end, right.end)
    && storyTimeMatchesTimebase(right.start, timebase) && storyTimeMatchesTimebase(right.end, timebase)
    && BigInt((record(right.end, "authored STORY interval end")).ticks as string)
      > BigInt((record(right.start, "authored STORY interval start")).ticks as string);
}

function sameStoryTime(leftValue: unknown, rightValue: unknown): boolean {
  const left = record(leftValue, "persisted STORY time");
  const right = record(rightValue, "authored STORY time");
  if (!exactKeys(left, ["clockKind", "clockId", "streamId", "originRef", "ticks", "secondsPerTick"])
    || !exactKeys(right, ["clockKind", "clockId", "streamId", "originRef", "ticks", "secondsPerTick"])) return false;
  const leftRate = record(left.secondsPerTick, "persisted STORY rate");
  const rightRate = record(right.secondsPerTick, "authored STORY rate");
  return left.clockKind === "story" && right.clockKind === "story" && left.clockId === right.clockId
    && left.streamId === right.streamId && left.originRef === right.originRef && left.ticks === right.ticks
    && sameRate(leftRate, rightRate);
}

function storyTimeMatchesTimebase(timeValue: unknown, timebase: JsonRecord): boolean {
  const time = record(timeValue, "storyboard STORY time");
  const base = record(timebase.secondsPerTick, "storyboard STORY timebase rate");
  const rate = record(time.secondsPerTick, "storyboard STORY time rate");
  return time.clockKind === "story" && time.clockId === timebase.clockId && time.streamId === timebase.streamId
    && time.originRef === timebase.originRef && sameRate(rate, base)
    && typeof time.ticks === "string" && /^(0|[1-9][0-9]*)$/u.test(time.ticks)
    && BigInt(time.ticks) <= 9_223_372_036_854_775_807n;
}

function sameRate(left: JsonRecord, right: JsonRecord): boolean {
  if (!exactKeys(left, ["numerator", "denominator"]) || !exactKeys(right, ["numerator", "denominator"])) return false;
  try {
    const leftNumerator = BigInt(requiredResponseString(left.numerator, "rate numerator"));
    const leftDenominator = BigInt(requiredResponseString(left.denominator, "rate denominator"));
    const rightNumerator = BigInt(requiredResponseString(right.numerator, "rate numerator"));
    const rightDenominator = BigInt(requiredResponseString(right.denominator, "rate denominator"));
    return leftNumerator > 0n && leftDenominator > 0n && rightNumerator > 0n && rightDenominator > 0n
      && leftNumerator * rightDenominator === rightNumerator * leftDenominator;
  } catch { return false; }
}

async function digestCanonical(value: unknown): Promise<string> {
  return digestText(canonicalJson(value));
}

async function digestText(value: string): Promise<string> {
  if (!globalThis.crypto?.subtle) {
    throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "Web Crypto is required for target-bound storyboard confirmation.");
  }
  const bytes = new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(value)));
  return `sha256:${[...bytes].map((byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

function validateOpaqueId(value: string, field: string): string {
  if (typeof value !== "string" || !OPAQUE_ID.test(value)) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `${field} must be a 1-128 character opaque identifier.`);
  }
  return value;
}

function parseProject(value: unknown): DevProject {
  const project = record(value, "project");
  for (const field of ["tenantId", "projectId", "workspaceId", "ownerPrincipalId", "title", "headRevisionId"] as const) {
    if (!isNonEmpty(project[field])) throw invalidResponse(`Project response is missing ${field}.`);
  }
  return project as unknown as DevProject;
}

async function parseProjectListResult(value: unknown, context: DevProjectContext, requestedWorkspaceId: string,
                                      expectedFingerprint: string): Promise<DevProjectListResult> {
  const result = record(value, "project list response");
  const operationRef = "media.operation-slice.list-projects";
  if (result.operationRef !== operationRef) throw invalidResponse("Project list response has the wrong operation identity.");
  if (result.outcome === "UNKNOWN_OBSERVATION") {
    if (!exactKeys(result, ["operationRef", "outcome", "reason"])
      || !["AUTHORITY_UNAVAILABLE", "SNAPSHOT_UNAVAILABLE", "PAGE_TOKEN_INVALID", "QUERY_UNAVAILABLE"].includes(String(result.reason))) {
      throw invalidResponse("Unknown project list response is malformed or contains partial observation data.");
    }
    return result as unknown as DevProjectListUnknown;
  }
  if (result.outcome !== "OBSERVED" || !exactKeys(result, [
    "operationRef", "outcome", "tenantId", "principalId", "workspaceId", "queryFingerprint",
    "snapshotRef", "observedAt", "records", "nextPageToken",
  ])) {
    throw invalidResponse("Project list response does not match the exact observation shape.");
  }
  if (result.tenantId !== context.tenantId || result.principalId !== context.principalId
    || result.workspaceId !== requestedWorkspaceId || result.workspaceId !== context.selectedAuthorizedWorkspaceId) {
    throw invalidResponse("Project list observation is outside the verified DEV_ONLY owner workspace.");
  }
  if (result.queryFingerprint !== expectedFingerprint
    || typeof result.snapshotRef !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$/u.test(result.snapshotRef)
    || typeof result.observedAt !== "string"
    || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/u.test(result.observedAt)
    || !Number.isFinite(Date.parse(result.observedAt))
    || !Array.isArray(result.records) || result.records.length > 1000
    || !(result.nextPageToken === null
      || typeof result.nextPageToken === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}$/u.test(result.nextPageToken))) {
    throw invalidResponse("Project list observation contains invalid scope, page, or snapshot metadata.");
  }
  const records = result.records.map((value): DevProjectListRecord => {
    const project = record(value, "project list record");
    if (!exactKeys(project, ["projectId", "workspaceId", "title", "projectState", "headRevisionId"])
      || typeof project.projectId !== "string" || !OPAQUE_ID.test(project.projectId)
      || project.workspaceId !== requestedWorkspaceId
      || typeof project.title !== "string" || project.title.length < 1 || project.title.length > 255
      || typeof project.projectState !== "string" || project.projectState.length < 1 || project.projectState.length > 64
      || typeof project.headRevisionId !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(project.headRevisionId)) {
      throw invalidResponse("Project list record is malformed or outside its requested workspace.");
    }
    return project as unknown as DevProjectListRecord;
  });
  if (new Set(records.map((project) => project.projectId)).size !== records.length) {
    throw invalidResponse("Project list observation contains duplicate project identities.");
  }
  return { ...result, records } as unknown as DevProjectListObserved;
}

async function projectListQueryFingerprint(workspaceId: string, pageToken: string | undefined,
                                           tenantId: string, principalId: string): Promise<string> {
  const fields = [String(pageToken === undefined ? 3 : 4), workspaceId,
    ...(pageToken === undefined ? [] : [pageToken]), tenantId, principalId];
  const canonical = fields.map((field) => `${field.length}:${field}`).join("");
  const subtle = globalThis.crypto?.subtle;
  if (!subtle) {
    throw new MediaDevProjectTimelineError("INVALID_CONFIGURATION", 0, "Web Crypto is required to validate project-list scope fingerprints.");
  }
  const digest = new Uint8Array(await subtle.digest("SHA-256", new TextEncoder().encode(canonical)));
  const hex = [...digest].map((byte) => byte.toString(16).padStart(2, "0")).join("");
  return `sha256:${hex}`;
}

function parseRevision(value: unknown): DevProjectRevision {
  const revision = record(value, "project revision");
  if (!isNonEmpty(revision.tenantId) || !isNonEmpty(revision.projectId) || !isNonEmpty(revision.revisionId)
    || !(revision.parentRevisionId === null || isNonEmpty(revision.parentRevisionId))
    || !Array.isArray(revision.timelines)) {
    throw invalidResponse("Project revision response is incomplete.");
  }
  for (const value of revision.timelines) {
    const timeline = record(value, "timeline snapshot");
    const graph = record(timeline.graph, "timeline graph");
    if (!isNonEmpty(timeline.semanticVersionId) || !isNonEmpty(graph.timelineId)
      || !Array.isArray(graph.scenes) || !Array.isArray(graph.tracks) || !Array.isArray(graph.clips)) {
      throw invalidResponse("Project timeline snapshot is incomplete.");
    }
    for (const track of graph.tracks) parseTrack(track);
    for (const clip of graph.clips) parseClip(clip);
  }
  return revision as unknown as DevProjectRevision;
}

function parseTrack(value: unknown): DevTimelineTrack {
  const track = record(value, "timeline track");
  const hasSemanticRole = Object.prototype.hasOwnProperty.call(track, "semanticRole");
  if (!exactKeys(track, hasSemanticRole
    ? ["trackId", "sceneId", "kind", "order", "semanticRole"]
    : ["trackId", "sceneId", "kind", "order"])) {
    throw invalidResponse("Timeline track response contains unexpected or missing fields.");
  }
  if (!isNonEmpty(track.trackId) || !isNonEmpty(track.sceneId)
    || !["VIDEO", "AUDIO", "CAPTION", "OVERLAY"].includes(String(track.kind))
    || !Number.isSafeInteger(track.order) || Number(track.order) < 0 || Number(track.order) > 2_147_483_647) {
    throw invalidResponse("Timeline track response is malformed.");
  }
  if (hasSemanticRole && (track.semanticRole !== "CREDIT" || track.kind !== "OVERLAY")) {
    throw invalidResponse("Timeline track semanticRole must be CREDIT on an OVERLAY track.");
  }
  return {
    trackId: track.trackId,
    sceneId: track.sceneId,
    kind: track.kind as DevTimelineTrackKind,
    order: track.order as number,
    ...(hasSemanticRole ? { semanticRole: "CREDIT" as const } : {}),
  };
}

const APPROVAL_PATH = "/dev/v1/recorder/file-narration-approvals";

function approvalTarget(t: DevFileNarrationApprovalTarget): DevFileNarrationApprovalTarget {
  const { projectId, revisionId, timelineVersion, clipId, performanceApprovalRef } = t;
  validateOpaqueId(projectId, "projectId");
  validateOpaqueId(revisionId, "revisionId");
  validateOpaqueId(clipId, "clipId");
  if (!isNonEmpty(timelineVersion) || timelineVersion.length > 384 || !isOpaqueArtifactVersionId(performanceApprovalRef)) {
    throw invalidEditFields();
  }
  return { projectId, revisionId, timelineVersion, clipId, performanceApprovalRef };
}

function sameExpiry(actual: string, expected: string): boolean {
  return !/\.\d{4,}Z$/u.test(actual) && Date.parse(actual) === Date.parse(expected);
}

function isInstant(value: unknown): value is string {
  return typeof value === "string" && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/u.test(value)
    && Number.isFinite(Date.parse(value));
}

function parseApproval(value: unknown, expected: DevFileNarrationApprovalTarget): DevFileNarrationApproval {
  const a = record(value, "FILE narration approval");
  const revoked = a.approvalRecordStatus === "REVOKED";
  const revocation = revoked ? record(a.revocation, "FILE narration revocation") : null;
  if (a.scope !== "DEV_ONLY" || a.establishesLegalApproval !== false
      || Object.entries(expected).some(([key, expectedValue]) => a[key] !== expectedValue)
      || ![a.workspaceId, a.narrationId, a.scriptArtifactId, a.audioArtifactId, a.approvedByPrincipalId,
        a.purposeRef, a.voiceRightsRef, a.timeMapRef, a.locale].every(isNonEmpty)
      || !isOpaqueArtifactVersionId(a.scriptVersionId) || !isOpaqueArtifactVersionId(a.audioVersionId)
      || ![a.scriptSha256, a.audioSha256].every(v => typeof v === "string" && /^[a-f0-9]{64}$/u.test(v))
      || !isInstant(a.approvedAt) || !isInstant(a.expiresAt) || Date.parse(a.expiresAt) <= Date.parse(a.approvedAt)
      || !["RECORDED", "REVOKED", "EXPIRED"].includes(String(a.approvalRecordStatus))
      || typeof a.currentUseAdmitted !== "boolean" || (a.currentUseAdmitted && a.approvalRecordStatus !== "RECORDED")
      || (revocation ? !isInstant(revocation.revokedAt) || !isNonEmpty(revocation.reason)
        || revocation.revokedByPrincipalId !== a.approvedByPrincipalId : a.revocation !== null)) {
    throw invalidResponse("FILE narration approval readback does not match its immutable target.");
  }
  return a as unknown as DevFileNarrationApproval;
}

function validateClip(clip: DevTimelineClip, readback = false): void {
  if (!clip || typeof clip !== "object" || !exactKeys(clip, [
    "clipId", "sceneId", "trackId", "source", "sourceIn", "sourceOut", "storyStart", "storyDuration",
    ...(clip.fileNarrationSource ? ["fileNarrationSource"] : []),
    ...(readback && clip.registeredCreditSource ? ["registeredCreditSource"] : []),
  ])) throw invalidEditFields();
  const file = clip.fileNarrationSource;
  if (file) {
    if (!exactKeys(file, ["narrationId", "approvedScript", "locale", "purposeRef", "contentSha256",
        "performanceApprovalRef", "voiceRightsRef", "timeMapRef"])
      || !file.approvedScript || !exactKeys(file.approvedScript, ["artifactId", "versionId"])
      || !isOpaqueArtifactVersionId(file.approvedScript.versionId)
      || !isOpaqueArtifactVersionId(file.performanceApprovalRef)
      || ![file.purposeRef, file.voiceRightsRef, file.timeMapRef].every(v => isNonEmpty(v) && OPAQUE_ARTIFACT_VERSION_ID.test(v))
      || !isNonEmpty(file.locale) || !/^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$/u.test(file.locale)
      || !isNonEmpty(file.contentSha256) || !/^[a-f0-9]{64}$/u.test(file.contentSha256)) throw invalidEditFields();
    validateOpaqueId(file.narrationId, "narrationId");
    validateOpaqueId(file.approvedScript.artifactId, "scriptArtifactId");
  }
  const credit = clip.registeredCreditSource;
  if (credit) {
    if (file || !exactKeys(credit, ["authoredRevisionId", "candidateSha256", "registrationRequestId", "registrationReceiptRef"])
        || !isNonEmpty(credit.candidateSha256) || !/^sha256:[a-f0-9]{64}$/u.test(credit.candidateSha256)
        || !isNonEmpty(credit.registrationReceiptRef) || !OPAQUE_ARTIFACT_VERSION_ID.test(credit.registrationReceiptRef)) {
      throw invalidEditFields();
    }
    validateOpaqueId(credit.authoredRevisionId, "authoredRevisionId");
    validateRequestId(credit.registrationRequestId);
  }
  validateOpaqueId(clip.clipId, "clipId");
  validateOpaqueId(clip.sceneId, "sceneId");
  validateOpaqueId(clip.trackId, "trackId");
  if (!clip.source || typeof clip.source !== "object" || !exactKeys(clip.source, ["artifactId", "artifactVersionId"])) {
    throw invalidEditFields();
  }
  validateOpaqueId(clip.source.artifactId, "artifactId");
  if (!isOpaqueArtifactVersionId(clip.source.artifactVersionId)) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "artifactVersionId must be a 1-128 character opaque version identity.");
  }
  for (const [name, time, clock] of [
    ["sourceIn", clip.sourceIn, "SOURCE_PRESENTATION"],
    ["sourceOut", clip.sourceOut, "SOURCE_PRESENTATION"],
    ["storyStart", clip.storyStart, "STORY"],
    ["storyDuration", clip.storyDuration, "STORY"],
  ] as const) validateRationalTime(time, name, clock);
  if (compareTimes(clip.sourceIn, clip.sourceOut) >= 0 || BigInt(clip.storyDuration.ticks) === 0n) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, "Clip source interval and story duration must be positive.");
  }
}

function validateRationalTime(value: DevRationalTime, field: string, clock: DevRationalTime["clock"]): void {
  if (!value || typeof value !== "object" || !exactKeys(value, ["ticks", "rateNumerator", "rateDenominator", "clock"])) {
    throw invalidEditFields();
  }
  if (value.clock !== clock) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `${field} must use the ${clock} clock domain.`);
  }
  const ticks = decimalInt64(value.ticks, `${field}.ticks`, false);
  const numerator = decimalInt64(value.rateNumerator, `${field}.rateNumerator`, true);
  const denominator = decimalInt64(value.rateDenominator, `${field}.rateDenominator`, true);
  if (ticks < 0n || numerator < 1n || denominator < 1n) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `${field} ticks and rates are outside the rational-time bounds.`);
  }
}

function decimalInt64(value: string, field: string, positive: boolean): bigint {
  const pattern = positive ? /^[1-9][0-9]*$/u : /^(0|[1-9][0-9]*)$/u;
  if (typeof value !== "string" || !pattern.test(value) || BigInt(value) > 9_223_372_036_854_775_807n) {
    throw new MediaDevProjectTimelineError("INVALID_REQUEST", 0, `${field} must be a canonical signed-64-bit decimal integer.`);
  }
  return BigInt(value);
}

function parseClip(value: unknown): DevTimelineClip {
  const clip = record(value, "timeline clip");
  if (!exactKeys(clip, ["clipId", "sceneId", "trackId", "source", "sourceIn", "sourceOut", "storyStart", "storyDuration",
      ...(clip.fileNarrationSource ? ["fileNarrationSource"] : []),
      ...(clip.registeredCreditSource ? ["registeredCreditSource"] : [])])) {
    throw invalidResponse("Timeline clip response contains unexpected or missing fields.");
  }
  const source = record(clip.source, "timeline clip source");
  if (!exactKeys(source, ["artifactId", "artifactVersionId"])
    || !isNonEmpty(source.artifactId) || !isNonEmpty(source.artifactVersionId)) {
    throw invalidResponse("Timeline clip source response is malformed.");
  }
  const parsed: DevTimelineClip = {
    ...(clip.fileNarrationSource ? { fileNarrationSource: clip.fileNarrationSource as DevFileNarrationSource } : {}),
    ...(clip.registeredCreditSource ? { registeredCreditSource: clip.registeredCreditSource as DevTimelineClip["registeredCreditSource"] } : {}),
    clipId: requiredResponseString(clip.clipId, "clipId"),
    sceneId: requiredResponseString(clip.sceneId, "sceneId"),
    trackId: requiredResponseString(clip.trackId, "trackId"),
    source: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId },
    sourceIn: parseRationalTime(clip.sourceIn, "sourceIn"),
    sourceOut: parseRationalTime(clip.sourceOut, "sourceOut"),
    storyStart: parseRationalTime(clip.storyStart, "storyStart"),
    storyDuration: parseRationalTime(clip.storyDuration, "storyDuration"),
  };
  try { validateClip(parsed, true); }
  catch { throw invalidResponse("Timeline clip response violates its exact identity or clock contract."); }
  return parsed;
}

function parseRationalTime(value: unknown, field: string): DevRationalTime {
  const time = record(value, `timeline clip ${field}`);
  if (!exactKeys(time, ["ticks", "rateNumerator", "rateDenominator", "clock"])
    || !["SOURCE_PRESENTATION", "STORY"].includes(String(time.clock))) {
    throw invalidResponse(`Timeline clip ${field} response is malformed.`);
  }
  const result = {
    ticks: requiredResponseString(time.ticks, `${field}.ticks`),
    rateNumerator: requiredResponseString(time.rateNumerator, `${field}.rateNumerator`),
    rateDenominator: requiredResponseString(time.rateDenominator, `${field}.rateDenominator`),
    clock: time.clock as DevRationalTime["clock"],
  };
  try { validateRationalTime(result, field, result.clock); }
  catch { throw invalidResponse(`Timeline clip ${field} response violates its exact rational-time contract.`); }
  return result;
}

function sameClip(left: DevTimelineClip, right: DevTimelineClip): boolean {
  const a = left.fileNarrationSource;
  const b = right.fileNarrationSource;
  if (left.registeredCreditSource || right.registeredCreditSource || (a || b) && (!a || !b
      || a.narrationId !== b.narrationId || a.approvedScript.artifactId !== b.approvedScript.artifactId
      || a.approvedScript.versionId !== b.approvedScript.versionId || a.locale !== b.locale
      || a.purposeRef !== b.purposeRef || a.contentSha256 !== b.contentSha256
      || a.performanceApprovalRef !== b.performanceApprovalRef || a.voiceRightsRef !== b.voiceRightsRef
      || a.timeMapRef !== b.timeMapRef)) return false;
  return left.clipId === right.clipId && left.sceneId === right.sceneId && left.trackId === right.trackId
    && left.source.artifactId === right.source.artifactId
    && left.source.artifactVersionId === right.source.artifactVersionId
    && sameTime(left.sourceIn, right.sourceIn) && sameTime(left.sourceOut, right.sourceOut)
    && sameTime(left.storyStart, right.storyStart) && sameTime(left.storyDuration, right.storyDuration);
}

function sameTime(left: DevRationalTime, right: DevRationalTime): boolean {
  return left.clock === right.clock
    && BigInt(left.ticks) * BigInt(left.rateDenominator) * BigInt(right.rateNumerator)
      === BigInt(right.ticks) * BigInt(right.rateDenominator) * BigInt(left.rateNumerator);
}

function compareTimes(left: DevRationalTime, right: DevRationalTime): number {
  return BigInt(left.ticks) * BigInt(left.rateDenominator) * BigInt(right.rateNumerator)
    < BigInt(right.ticks) * BigInt(right.rateDenominator) * BigInt(left.rateNumerator) ? -1 : 1;
}

function requiredResponseString(value: unknown, field: string): string {
  if (!isNonEmpty(value)) throw invalidResponse(`Timeline clip response is missing ${field}.`);
  return value;
}

function record(value: unknown, label: string): JsonRecord {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw invalidResponse(`${label} must be an object.`);
  return value as JsonRecord;
}

function isNonEmpty(value: unknown): value is string { return typeof value === "string" && value.length > 0; }

function isOpaqueArtifactVersionId(value: unknown): value is string {
  return typeof value === "string" && OPAQUE_ARTIFACT_VERSION_ID.test(value)
    && !/^sha256:[0-9a-f]{64}$/u.test(value) && !/^[0-9a-f]{64}$/u.test(value);
}

function invalidResponse(message: string): MediaDevProjectTimelineError {
  return new MediaDevProjectTimelineError("INVALID_RESPONSE", 0, message);
}
