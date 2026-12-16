import { IndexedDbOfflineEditStore } from "@audio-video/client/offline-edit-store";
import { OfflineEditQueue, OfflineEditQueueError, type OfflineEdit, type OfflineEditState } from "@audio-video/client/offline-edit-queue";
import { OfflineReconnectCoordinator, type OfflineReconnectOperations } from "@audio-video/client/offline-reconnect";
import {
  MediaDevProjectTimelineError,
  type DevProjectRead,
  type DevProjectSourceArtifact,
  type DevProjectRevision,
  type DevRevisionRead,
  type DevTimelineEdit,
  type DevTimelineEditReceipt,
  type EditDevTimelineRequest,
} from "@audio-video/client/dev-project-timeline";
import { OfflineDraftKeyCustody, snapshotOfflineDraftKeyScope, type OfflineDraftKeyScope } from "./offlineDraftKeyCustody";

/**
 * Offline drafts for the DEV_ONLY timeline workspace.
 *
 * DECISION (owner-delegated): "Offline key custody is browser-held: each
 * (tenant, principal, project) gets a non-extractable AES-GCM CryptoKey
 * generated with WebCrypto and stored only as a CryptoKey object in IndexedDB;
 * it never leaves the browser and is never derived from the bearer token.
 * Offline edits are inert encrypted drafts bound to the exact base head
 * revision; nothing is replayed automatically. On reconnect the user must
 * explicitly review each draft; replay first re-reads the project head and
 * current authorization, sends the edit with expectedHeadRevisionId (CAS) and
 * the draft's own requestId, and on REVISION_CONFLICT shows the conflict
 * without auto-merging. A revoked or changed principal/tenant discards access
 * to the drafts (key scope mismatch). Clearing site data loses drafts by design."
 *
 * This module reuses the existing OfflineEditQueue / IndexedDbOfflineEditStore /
 * OfflineReconnectCoordinator. The draft's requestId is the queue idempotency
 * key (the durable local replay fence). The optional DEV_ONLY host observer
 * can read the exact persisted receipt without replaying the edit. Writes
 * remain guarded by expectedHeadRevisionId compare-and-set.
 */

export interface TimelineDraftPayload {
  readonly requestId: string;
  readonly timelineId: string;
  readonly edits: readonly DevTimelineEdit[];
  readonly capturedAt: string;
  /** Exact source metadata observed before disconnect. */
  readonly sources?: readonly DevProjectSourceArtifact[];
}

export interface TimelineDraft {
  readonly editId: string;
  readonly requestId: string;
  readonly timelineId: string;
  readonly edits: readonly DevTimelineEdit[];
  /** Exact project head revision the edit was authored against. */
  readonly baseRevisionId: string;
  readonly capturedAt: string;
  readonly state: OfflineEditState;
  readonly sources?: readonly DevProjectSourceArtifact[];
}

export type OfflineDraftsPort = {
  getProject(projectId: string, signal?: AbortSignal): Promise<DevProjectRead>;
  editTimeline(projectId: string, timelineId: string, request: EditDevTimelineRequest, signal?: AbortSignal): Promise<DevRevisionRead & { readonly replayed?: boolean }>;
  getProjectSourceArtifact?(projectId: string, artifactId: string): Promise<DevProjectSourceArtifact>;
  readEditReceipt?(projectId: string, timelineId: string, request: EditDevTimelineRequest): Promise<DevTimelineEditReceipt>;
  /** Exact revision reads provide comparison context. */
  getRevision?(projectId: string, revisionId: string, signal?: AbortSignal): Promise<DevRevisionRead>;
};

export interface OfflineDraftsControllerOptions {
  readonly scope: OfflineDraftKeyScope;
  readonly port: OfflineDraftsPort;
  readonly indexedDB?: IDBFactory;
  readonly crypto?: Crypto;
  readonly newId?: () => string;
  readonly now?: () => Date;
}

export interface DraftReview {
  readonly draft: TimelineDraft;
  readonly headRevisionId: string;
  /** True when the project head moved past the draft's base revision. */
  readonly stale: boolean;
  /**
   * For OUTCOME_UNKNOWN drafts: what the exact owner receipt establishes.
   * The head supplies comparison context, but an unchanged head cannot prove that an
   * ambiguous request had no effect.
   */
  readonly reconciliation?: "OUTCOME_UNKNOWN" | "APPLIED_CONFIRMED" | "IDEMPOTENCY_CONFLICT";
  readonly appliedRevisionId?: string;
  /** For a stale draft: what changed on the server between the draft's base and the current head ("theirs"). */
  readonly theirs?: RevisionChanges;
  /** Exact queue readback the host presented; replay fails closed if it changed. */
  readonly reviewedQueue: readonly OfflineEditReviewEntry<TimelineDraftPayload>[];
}

export type DraftReplayOutcome =
  | { readonly kind: "APPLIED"; readonly editId: string; readonly requestId: string; readonly revisionId: string; readonly httpStatus: 201 }
  /** The owner confirms the exact request identity was already committed and returns its original receipt. */
  | { readonly kind: "REPLAYED"; readonly editId: string; readonly requestId: string; readonly revisionId: string }
  | { readonly kind: "REVISION_CONFLICT"; readonly editId: string; readonly baseRevisionId: string; readonly currentHeadRevisionId: string; readonly message: string }
  /** A typed host refusal. The draft is KEPT (never discarded by a refusal); the user decides what to do with it. */
  | { readonly kind: "REFUSED"; readonly editId: string; readonly status: number; readonly code: string; readonly reason: RefusalReason; readonly draftKept: true; readonly message: string }
  | { readonly kind: "OUTCOME_UNKNOWN"; readonly editId: string; readonly requestId: string; readonly message: string }
  | { readonly kind: "RETRYABLE"; readonly editId: string; readonly reason: "AUTHORIZATION_UNKNOWN" | "VERSION_UNKNOWN" | "OFFLINE"; readonly message: string }
  | { readonly kind: "REVIEW_REQUIRED"; readonly editId: string; readonly message: string }
  /** The local encrypted store could not be read: nothing was sent. */
  | { readonly kind: "UNREADABLE"; readonly editId: string; readonly message: string };

export type RefusalReason = "AUTH_EXPIRED" | "ACCESS_DENIED" | "PROJECT_UNAVAILABLE" | "REJECTED";

export interface RevisionChanges {
  readonly baseRevisionId: string;
  readonly headRevisionId: string;
  /** Human-readable structural differences; empty when none are visible. */
  readonly changes: readonly string[];
  /** True when the exact base revision could not be read, so no comparison is shown. */
  readonly unavailable?: true;
}

/** Typed fail-closed error for a corrupt, tampered or key-orphaned local draft store. Nothing was sent. */
export class OfflineDraftsUnreadableError extends Error {
  public readonly code = "DRAFTS_UNREADABLE";
  public constructor() {
    super("A stored offline draft could not be decrypted or authenticated (it may be corrupted, or its browser key was lost). "
      + "Nothing was sent to the host. You can discard the unreadable local drafts to continue.");
    this.name = "OfflineDraftsUnreadableError";
  }
}

type OfflineEditReviewEntry<T> = { readonly edit: OfflineEdit<T>; readonly state: OfflineEditState };
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const randomId = (): string => globalThis.crypto.randomUUID();

/** A request failure that means "no response": transport failure or an unconfirmed mutation. */
export function isConnectivityFailure(error: unknown): boolean {
  return error instanceof MediaDevProjectTimelineError && error.status === 0
    && (error.code === "TRANSPORT_ERROR" || error.code === "OUTCOME_UNKNOWN");
}

export class OfflineTimelineDrafts {
  private readonly denials = new Map<string, Refusal>();
  private observedHead?: string;
  private conflictHead?: string;
  private readonly editScope: { readonly tenantId: string; readonly projectId: string };

  private constructor(
    private readonly options: OfflineDraftsControllerOptions,
    private readonly queue: OfflineEditQueue,
    private readonly store: IndexedDbOfflineEditStore,
  ) {
    this.editScope = Object.freeze({ tenantId: options.scope.tenantId, projectId: options.scope.projectId });
  }

  /** Opens (creating if needed) the browser-held key and the per-principal encrypted store. */
  public static async open(options: OfflineDraftsControllerOptions): Promise<OfflineTimelineDrafts> {
    const { scope: requested, port, indexedDB, crypto, newId, now } = options;
    const scope = snapshotOfflineDraftKeyScope(requested);
    const bound = Object.freeze({ scope, port, indexedDB, crypto, newId, now });
    const custody = new OfflineDraftKeyCustody({ indexedDB, crypto });
    const key = await custody.getOrCreate(scope);
    // One database per (tenant, principal): another principal or tenant never even lists these rows.
    const principalDb = [scope.tenantId, scope.principalId].map((part) => `${part.length}:${part}`).join("|");
    const store = new IndexedDbOfflineEditStore({
      indexedDB, databaseName: `ghatana-media-offline-drafts-v1:${principalDb}`,
    });
    return new OfflineTimelineDrafts(bound, new OfflineEditQueue({ store, encryptionKey: key }), store);
  }

  public async close(): Promise<void> { await this.store.close(); }

  /** Local-store failures are typed and fail closed: no remote call is ever made on their behalf. */
  private async guard<T>(work: () => Promise<T>): Promise<T> {
    try { return await work(); }
    catch (error) {
      if (error instanceof OfflineEditQueueError
        && (error.code === "STORE_RECORD_INVALID" || error.code === "STORE_SCOPE_MISMATCH")) throw new OfflineDraftsUnreadableError();
      if (error instanceof SyntaxError || (typeof DOMException !== "undefined" && error instanceof DOMException && error.name === "OperationError")) {
        throw new OfflineDraftsUnreadableError();
      }
      throw error;
    }
  }

  /** Stores an inert encrypted draft bound to the exact base head revision. Never sends anything. */
  public async capture(input: { timelineId: string; edits: readonly DevTimelineEdit[]; baseRevisionId: string; sources?: readonly DevProjectSourceArtifact[] }): Promise<TimelineDraft> {
    if (!ID.test(input.timelineId) || !ID.test(input.baseRevisionId) || !Array.isArray(input.edits) || input.edits.length < 1) {
      throw new TypeError("A draft needs a timeline, a base head revision and at least one edit.");
    }
    const sources = input.sources ?? [];
    if (!validDraftSources(input.edits, sources, this.editScope, this.options.scope.principalId)) {
      throw new TypeError("A clip draft requires exact, scoped source metadata.");
    }
    const newId = this.options.newId ?? randomId;
    const requestId = newId();
    const editId = `draft-${newId()}`;
    const capturedAt = (this.options.now?.() ?? new Date()).toISOString();
    const payload: TimelineDraftPayload = { requestId, timelineId: input.timelineId, edits: input.edits, capturedAt, ...(sources.length ? { sources } : {}) };
    await this.guard(() => this.queue.enqueue<TimelineDraftPayload>({
      ...this.editScope, editId, idempotencyKey: requestId, expectedVersion: input.baseRevisionId, payload,
    }));
    return { editId, requestId, timelineId: input.timelineId, edits: input.edits, baseRevisionId: input.baseRevisionId, capturedAt, state: "PENDING", ...(sources.length ? { sources } : {}) };
  }

  public async list(): Promise<readonly TimelineDraft[]> {
    return (await this.guard(() => this.queue.readEdits<TimelineDraftPayload>(this.editScope))).map(toDraft);
  }

  /**
   * Explicit user action after DRAFTS_UNREADABLE: removes every local row of this scope without decrypting it.
   * Rows are never removed by any automatic path.
   */
  public async discardUnreadableLocalDrafts(): Promise<number> {
    const rows = await this.store.list(this.editScope);
    for (const row of rows) await this.store.remove(this.editScope, row.editId);
    return rows.length;
  }

  /** Records a head observation (for the base revision of future drafts). */
  public get lastObservedHead(): string | undefined { return this.observedHead; }

  /**
   * Step 1 of an explicit replay. Re-reads the project head and returns the
   * exact reviewed queue. Nothing is sent. Throws a MediaDevProjectTimelineError
   * when the head cannot be read.
   */
  public async review(editId: string): Promise<DraftReview> {
    const entries = await this.guard(() => this.queue.readEdits<TimelineDraftPayload>(this.editScope));
    const entry = entries.find((candidate) => candidate.edit.editId === editId);
    if (!entry) throw new Error("The draft no longer exists.");
    const draft = toDraft(entry);
    const read = await this.options.port.getProject(this.editScope.projectId);
    this.assertScope(read);
    const headRevisionId = read.project.headRevisionId;
    this.observedHead = headRevisionId;
    const stale = headRevisionId !== draft.baseRevisionId;
    const baseRevision = stale ? await this.readRevision(draft.baseRevisionId) : undefined;
    let reconciliation: DraftReview["reconciliation"];
    let appliedRevisionId: string | undefined;
    if (draft.state === "OUTCOME_UNKNOWN") {
      // A moved head is useful comparison context, not proof that this request
      // committed. An unchanged head is likewise not proof of no effect. Only
      // the operation owner's exact receipt can resolve this request identity.
      reconciliation = "OUTCOME_UNKNOWN";
      try {
        const receipt = await this.options.port.readEditReceipt?.(this.editScope.projectId, draft.timelineId, {
          requestId: draft.requestId, expectedHeadRevisionId: draft.baseRevisionId, edits: draft.edits,
        });
        if (receipt?.requestId === draft.requestId) {
          if (receipt.outcome === "IDEMPOTENCY_CONFLICT") {
            reconciliation = "IDEMPOTENCY_CONFLICT";
          } else if (receipt.outcome === "APPLIED" && typeof receipt.revisionId === "string"
            && receipt.revisionId !== "" && receipt.revisionId !== draft.baseRevisionId) {
            const successor = await this.readRevision(receipt.revisionId);
            if (successor?.parentRevisionId === draft.baseRevisionId) {
              appliedRevisionId = receipt.revisionId;
              reconciliation = "APPLIED_CONFIRMED";
            }
          }
        }
      } catch { /* Receipt unavailability adds no evidence to the head readback. */ }
    }
    const theirs: RevisionChanges | undefined = stale ? baseRevision
      ? { baseRevisionId: draft.baseRevisionId, headRevisionId, changes: summarizeRevisionChanges(baseRevision, read.currentRevision) }
      : { baseRevisionId: draft.baseRevisionId, headRevisionId, changes: [], unavailable: true } : undefined;
    return { draft, headRevisionId, stale, ...(reconciliation ? { reconciliation } : {}),
      ...(appliedRevisionId ? { appliedRevisionId } : {}), ...(theirs ? { theirs } : {}), reviewedQueue: entries };
  }

  private async readRevision(revisionId: string): Promise<DevProjectRevision | undefined> {
    const getRevision = this.options.port.getRevision;
    if (!getRevision) return undefined;
    try {
      const read = await getRevision.call(this.options.port, this.editScope.projectId, revisionId);
      return read.scope === "DEV_ONLY" && read.revision.tenantId === this.editScope.tenantId
        && read.revision.projectId === this.editScope.projectId
        && read.revision.revisionId === revisionId ? read.revision : undefined;
    } catch { return undefined; }
  }

  private async rearmSame(draft: TimelineDraft): Promise<void> {
    await this.guard(() => this.queue.rearmUnknown<TimelineDraftPayload>({
      ...this.editScope, editId: draft.editId, idempotencyKey: draft.requestId, expectedVersion: draft.baseRevisionId,
      payload: { requestId: draft.requestId, timelineId: draft.timelineId, edits: draft.edits, capturedAt: draft.capturedAt,
        ...(draft.sources ? { sources: draft.sources } : {}) },
    }, true));
  }

  public async acknowledgeApplied(review: DraftReview): Promise<void> {
    if (review.draft.state !== "OUTCOME_UNKNOWN" || review.reconciliation !== "APPLIED_CONFIRMED" || !review.appliedRevisionId) {
      throw new Error("The original request needs an exact host receipt before it can be acknowledged.");
    }
    await this.queue.discardUnknown(this.editScope, review.draft.editId, true);
  }

  /** After a REVISION_CONFLICT the user may rebase the same edit onto the shown head (new requestId); still not sent. */
  public async rebaseConflict(editId: string, currentHeadRevisionId: string): Promise<TimelineDraft> {
    const entry = (await this.guard(() => this.queue.readEdits<TimelineDraftPayload>(this.editScope))).find((candidate) => candidate.edit.editId === editId);
    if (!entry || entry.state !== "CONFLICT") throw new Error("Only a conflicted draft can be rebased.");
    const requestId = (this.options.newId ?? randomId)();
    await this.queue.resolveConflict<TimelineDraftPayload>({
      ...this.editScope, editId, idempotencyKey: requestId, expectedVersion: currentHeadRevisionId,
      payload: { ...entry.edit.payload, requestId },
    });
    return { ...toDraft(entry), requestId, baseRevisionId: currentHeadRevisionId, state: "PENDING" };
  }

  /**
   * "Keep mine" replaces the exact pending draft under a new requestId and base.
   * The local CAS prevents a concurrent dispatch from losing its outcome fence.
   * Nothing is sent; the user still reviews and confirms the new compare-and-set.
   */
  public async rebase(review: DraftReview): Promise<TimelineDraft> {
    const { draft } = review;
    if (!review.stale) throw new Error("Only a draft whose base is no longer the head needs a rebase.");
    if (draft.state === "CONFLICT") return this.rebaseConflict(draft.editId, review.headRevisionId);
    if (draft.state !== "PENDING") throw new Error("This draft cannot be rebased: its outcome is not known to be a no-effect.");
    const requestId = (this.options.newId ?? randomId)();
    const payload = { requestId: draft.requestId, timelineId: draft.timelineId, edits: draft.edits,
      capturedAt: draft.capturedAt, ...(draft.sources ? { sources: draft.sources } : {}) };
    await this.guard(() => this.queue.rebasePending<TimelineDraftPayload>({
      ...this.editScope, editId: draft.editId, idempotencyKey: draft.requestId,
      expectedVersion: draft.baseRevisionId, payload,
    }, {
      ...this.editScope, editId: draft.editId, idempotencyKey: requestId, expectedVersion: review.headRevisionId,
      payload: { ...payload, requestId },
    }));
    return { editId: draft.editId, requestId, timelineId: draft.timelineId, edits: draft.edits, baseRevisionId: review.headRevisionId,
      capturedAt: draft.capturedAt, state: "PENDING", ...(draft.sources ? { sources: draft.sources } : {}) };
  }

  /** "Take theirs": the user explicitly gives up this draft. */
  public async discard(editId: string): Promise<void> {
    await this.store.remove(this.editScope, editId);
  }

  /**
   * Step 2: the user confirmed the review. Re-reads authorization and head,
   * sends one edit with expectedHeadRevisionId and the draft's own requestId,
   * and returns a typed outcome. Other drafts are not touched.
   */
  public async replay(review: DraftReview): Promise<DraftReplayOutcome> {
    const editId = review.draft.editId;
    this.denials.delete(editId);
    this.conflictHead = undefined;
    const port = this.options.port;
    const scope = this.editScope;
    const assertScope = (read: DevProjectRead): void => this.assertScope(read);
    const note = (error: unknown): void => { const refusal = refusalFor(error); if (refusal) this.denials.set(editId, refusal); };
    const operations: OfflineReconnectOperations<TimelineDraftPayload> = {
      reauthorize: async (edit) => {
        if (edit.editId !== editId) return { ...scope, disposition: "UNKNOWN" };
        // A fresh read with the CURRENT token. A 401/403/404 is a typed refusal, never a reason to drop the draft.
        try {
          const project = await port.getProject(scope.projectId);
          assertScope(project);
          const sources = edit.payload.sources ?? [];
          if (!validDraftSources(edit.payload.edits, sources, scope, this.options.scope.principalId)) {
            return { ...scope, disposition: "UNKNOWN" };
          }
          for (const source of sources) {
            if (!port.getProjectSourceArtifact) return { ...scope, disposition: "UNKNOWN" };
            const current = await port.getProjectSourceArtifact(scope.projectId, source.artifactId);
            if (!sameDraftSource(source, current) || current.principalId !== project.project.ownerPrincipalId) {
              return { ...scope, disposition: "UNKNOWN" };
            }
          }
          return { ...scope, disposition: "AUTHORIZED" };
        }
        catch (error) { note(error); return { ...scope, disposition: "UNKNOWN" }; }
      },
      readProjectVersion: async () => {
        try {
          const read = await port.getProject(scope.projectId);
          assertScope(read);
          this.observedHead = read.project.headRevisionId;
          this.conflictHead = read.project.headRevisionId;
          return { ...scope, disposition: "CURRENT", version: read.project.headRevisionId };
        } catch (error) { note(error); return { ...scope, disposition: "UNKNOWN" }; }
      },
      applyEdit: async (edit) => {
        const base = { ...scope, editId: edit.editId, idempotencyKey: edit.idempotencyKey, expectedVersion: edit.expectedVersion };
        if (edit.idempotencyKey !== edit.payload.requestId) return { ...base, outcome: "OUTCOME_UNKNOWN" };
        try {
          const applied = await port.editTimeline(scope.projectId, edit.payload.timelineId,
            { expectedHeadRevisionId: edit.expectedVersion, edits: edit.payload.edits, requestId: edit.payload.requestId });
          if (applied.scope !== "DEV_ONLY" || applied.revision.tenantId !== scope.tenantId
            || applied.revision.projectId !== scope.projectId || applied.revision.parentRevisionId !== edit.expectedVersion
            || !applied.revision.revisionId?.trim() || applied.revision.revisionId === edit.expectedVersion) {
            return { ...base, outcome: "OUTCOME_UNKNOWN" };
          }
          const replayed: unknown = applied.replayed;
          if (replayed !== undefined && typeof replayed !== "boolean") return { ...base, outcome: "OUTCOME_UNKNOWN" };
          this.observedHead = applied.revision.revisionId;
          return { ...base, outcome: "APPLIED", receipt: applied.revision.revisionId,
            ...(typeof replayed === "boolean" ? { replayed } : {}) };
        } catch (error) {
          if (error instanceof MediaDevProjectTimelineError && error.code === "REVISION_CONFLICT") {
            const head = error.details?.currentHeadRevisionId;
            this.conflictHead = undefined;
            if (typeof head === "string") {
              this.conflictHead = head;
            } else {
              // A conflict may race the preflight read and omit its head in the
              // error body. Never present that stale preflight value as current.
              try {
                const current = await port.getProject(scope.projectId);
                assertScope(current);
                this.observedHead = current.project.headRevisionId;
                this.conflictHead = current.project.headRevisionId;
              } catch { /* report unknown; a later explicit review can refresh it */ }
            }
            return { ...base, outcome: "CONFLICT" };
          }
          note(error);
          return { ...base, outcome: "OUTCOME_UNKNOWN" };
        }
      },
    };
    const coordinator = new OfflineReconnectCoordinator<TimelineDraftPayload, string>(this.queue, scope, operations);
    const result = await this.guard(() => coordinator.reconnect(true, { reviewedQueue: review.reviewedQueue }));
    if (result.status === "REVIEW_REQUIRED") {
      return { kind: "REVIEW_REQUIRED", editId, message: "The draft queue changed after review. Review the draft again before replaying." };
    }
    if (result.status === "UNAVAILABLE" && result.reason === "OFFLINE_EDIT_STORE_UNAVAILABLE") {
      return { kind: "UNREADABLE", editId, message: new OfflineDraftsUnreadableError().message };
    }
    if (result.status !== "RECONNECTED") {
      return { kind: "RETRYABLE", editId, reason: "OFFLINE", message: "Replay is unavailable in this browser (compare-and-set storage is required)." };
    }
    const mine = result.results.find((entry) => entry.editId === editId);
    const denial = this.denials.get(editId);
    const refused = (refusal: Refusal): DraftReplayOutcome => ({ kind: "REFUSED", editId, status: refusal.status, code: refusal.code,
      reason: refusal.reason, draftKept: true, message: refusal.message });
    switch (mine?.state) {
      case "APPLIED": {
        const revisionId = mine.receipt ?? "";
        await this.store.remove(scope, editId).catch(() => undefined);
        if (mine.replayed === true) return { kind: "REPLAYED", editId, requestId: review.draft.requestId, revisionId };
        return { kind: "APPLIED", editId, requestId: review.draft.requestId, revisionId, httpStatus: 201 };
      }
      case "CONFLICT":
        return { kind: "REVISION_CONFLICT", editId, baseRevisionId: review.draft.baseRevisionId,
          currentHeadRevisionId: this.conflictHead ?? "unknown",
          message: "The project head changed since this draft was authored. Nothing was merged or overwritten; choose to keep yours (rebase) or take theirs." };
      case "REVOKED":
        return refused(denial ?? { status: 403, code: "FORBIDDEN", reason: "ACCESS_DENIED", message: "Access was revoked. The draft is kept; nothing was sent." });
      case "OUTCOME_UNKNOWN": {
        if (denial) {
          // A 4xx before commit is provably not applied: re-arm the very same draft (same requestId) so it is kept PENDING.
          try { await this.rearmSame(review.draft); return refused(denial); }
          catch { /* fall through: stay fenced, never lost */ }
        }
        return { kind: "OUTCOME_UNKNOWN", editId, requestId: review.draft.requestId,
          message: "The host did not confirm whether the edit committed. Review again to look up the original request receipt; the draft stays on this device." };
      }
      case "AUTHORIZATION_UNKNOWN":
        if (denial) return refused(denial);
        return { kind: "RETRYABLE", editId, reason: "AUTHORIZATION_UNKNOWN", message: "Current authorization could not be confirmed; the draft is unchanged." };
      case "VERSION_UNKNOWN":
        if (denial) return refused(denial);
        return { kind: "RETRYABLE", editId, reason: "VERSION_UNKNOWN", message: "The project head could not be read; the draft is unchanged." };
      default:
        return { kind: "REVIEW_REQUIRED", editId, message: "The draft is not pending. Review its state first." };
    }
  }

  private assertScope(read: DevProjectRead): void {
    if (read.scope !== "DEV_ONLY" || read.project.projectId !== this.editScope.projectId
      || read.project.tenantId !== this.editScope.tenantId || !read.project.headRevisionId?.trim()
      || read.currentRevision.tenantId !== this.editScope.tenantId
      || read.currentRevision.projectId !== this.editScope.projectId
      || read.currentRevision.revisionId !== read.project.headRevisionId) {
      throw new MediaDevProjectTimelineError("INVALID_RESPONSE", 0, "Project read did not match the draft scope.");
    }
  }
}

/** Metadata pins identify the source; the host still decides source-use rights on write. */
function sameDraftSource(a: DevProjectSourceArtifact, b: DevProjectSourceArtifact): boolean {
  return b.scope === "DEV_ONLY" && a.tenantId === b.tenantId && a.projectId === b.projectId
    && a.principalId === b.principalId && a.artifactId === b.artifactId
    && a.artifactVersionId === b.artifactVersionId && a.sha256 === b.sha256 && a.sizeBytes === b.sizeBytes;
}

function validDraftSources(edits: readonly DevTimelineEdit[], sources: readonly DevProjectSourceArtifact[],
  scope: { tenantId: string; projectId: string }, principalId: string): boolean {
  const clips = edits.filter((edit) => edit.type === "putClip");
  if (clips.length === 0) return sources.length === 0;
  return sources.length > 0 && sources.every((source) =>
    source.scope === "DEV_ONLY" && source.tenantId === scope.tenantId && source.projectId === scope.projectId
    && source.principalId === principalId && ID.test(source.artifactId) && ID.test(source.artifactVersionId)
    && /^[a-f0-9]{64}$/u.test(source.sha256) && Number.isSafeInteger(source.sizeBytes) && source.sizeBytes > 0)
    && clips.every((clip) => sources.some((source) => source.artifactId === clip.clip.source.artifactId
      && source.artifactVersionId === clip.clip.source.artifactVersionId));
}

interface Refusal { readonly status: number; readonly code: string; readonly reason: RefusalReason; readonly message: string }

/** Maps a typed host refusal to a message. Only definite 4xx answers qualify: transport loss and 5xx are not refusals. */
export function refusalFor(error: unknown): Refusal | undefined {
  if (!(error instanceof MediaDevProjectTimelineError)) return undefined;
  const { status, code } = error;
  if (status === 401) {
    return { status, code, reason: "AUTH_EXPIRED",
      message: "The host rejected the access token (expired or invalid). The draft is kept and nothing was sent; connect with a fresh token and review again." };
  }
  if (status === 403) {
    return { status, code, reason: "ACCESS_DENIED",
      message: "The host denied this principal on the project (project access or a required right was revoked). The draft is kept and nothing was sent." };
  }
  if (status === 404) {
    return { status, code, reason: "PROJECT_UNAVAILABLE",
      message: "The project or timeline is not available to this principal any more. The draft is kept and nothing was sent." };
  }
  if (status >= 400 && status < 500 && status !== 408 && status !== 425 && status !== 429 && code !== "REVISION_CONFLICT") {
    return { status, code, reason: "REJECTED", message: `The host rejected the edit (${code}): ${error.message} The draft is kept.` };
  }
  return undefined;
}

/** Structural differences between two revisions ("theirs" relative to a draft's base). Deterministic order. */
export function summarizeRevisionChanges(base: DevProjectRevision, head: DevProjectRevision): readonly string[] {
  const changes: string[] = [];
  const diff = <T>(label: string, idOf: (item: T) => string, before: readonly T[], after: readonly T[], where: string): void => {
    const was = new Map(before.map((item) => [idOf(item), JSON.stringify(item)]));
    const now = new Map(after.map((item) => [idOf(item), JSON.stringify(item)]));
    for (const id of [...now.keys()].sort()) {
      if (!was.has(id)) changes.push(`Added ${label} ${id} in ${where}`);
      else if (was.get(id) !== now.get(id)) changes.push(`Changed ${label} ${id} in ${where}`);
    }
    for (const id of [...was.keys()].sort()) if (!now.has(id)) changes.push(`Removed ${label} ${id} in ${where}`);
  };
  const before = new Map(base.timelines.map((item) => [item.graph.timelineId, item.graph]));
  for (const { graph } of head.timelines) {
    const prior = before.get(graph.timelineId);
    if (!prior) { changes.push(`Added timeline ${graph.timelineId}`); continue; }
    diff("scene", (scene) => String(scene.sceneId ?? ""), prior.scenes, graph.scenes, graph.timelineId);
    diff("track", (track) => track.trackId, prior.tracks, graph.tracks, graph.timelineId);
    diff("clip", (clip) => clip.clipId, prior.clips, graph.clips, graph.timelineId);
  }
  const after = new Set(head.timelines.map((item) => item.graph.timelineId));
  for (const id of [...before.keys()].sort()) if (!after.has(id)) changes.push(`Removed timeline ${id}`);
  return changes;
}

function toDraft(entry: OfflineEditReviewEntry<TimelineDraftPayload>): TimelineDraft {
  const { edit, state } = entry;
  return {
    editId: edit.editId, requestId: edit.payload.requestId, timelineId: edit.payload.timelineId,
    edits: edit.payload.edits, baseRevisionId: edit.expectedVersion, capturedAt: edit.payload.capturedAt, state,
    ...(edit.payload.sources ? { sources: edit.payload.sources } : {}),
  };
}
