import { randomUUID } from 'node:crypto';

/**
 * Session-local caption draft for J-03 caption correction, implementing the
 * media.operation.caption-draft-write snapshot definition. A draft is a
 * session-local snapshot — never a durable record, caption version, or remote
 * command. The trusted host binds draftId to tenant/principal/activeSessionId
 * at construction; callers can never select or override session ownership.
 */

export type CaptionSegmentOrigin = 'RECOGNIZED' | 'USER_EDITED';
export type ParentVersionKind = 'TRANSCRIPT_VERSION' | 'CAPTION_VERSION';

export type CaptionSegmentTiming =
  | { tag: 'NOT_SUPPLIED' }
  | { tag: 'PROVIDER_TIME_UNQUALIFIED'; start: number; end: number; declaredUnit: string }
  | { tag: 'SOURCE_TICKS'; startTick: number; endTick: number; sourceClockId: string; ticksPerSecond: number; sourceDurationTicks: number };

export interface CaptionSegment {
  segmentId: string;
  text: string;
  origin: CaptionSegmentOrigin;
  timing: CaptionSegmentTiming;
  languageDisposition?: 'NOT_SELECTED' | 'DECLARED_BY_USER' | 'UNCERTAIN';
  languageTag?: string;
  uncertaintyObservations?: readonly string[];
  evidenceRefs?: readonly string[];
}

export type TimingAvailability = 'NOT_SUPPLIED' | 'PROVIDER_TIME_UNQUALIFIED' | 'SOURCE_CLOCK_BOUND' | 'MIXED';

export function timingAvailability(segments: readonly CaptionSegment[]): TimingAvailability {
  if (segments.length === 0) throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
  for (const segment of segments) {
    const t = segment?.timing;
    if (t?.tag !== 'NOT_SUPPLIED' && t?.tag !== 'PROVIDER_TIME_UNQUALIFIED'
      && (t?.tag !== 'SOURCE_TICKS' || !validSourceTiming(t))) {
      throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
    }
  }
  const tags = new Set(segments.map((s) => s.timing.tag));
  if (tags.size > 1) return 'MIXED';
  const tag = segments[0].timing.tag;
  if (tag === 'NOT_SUPPLIED') return 'NOT_SUPPLIED';
  if (tag === 'PROVIDER_TIME_UNQUALIFIED') return 'PROVIDER_TIME_UNQUALIFIED';
  const clocks = new Set(segments.map((s) => {
    const t = s.timing as Extract<CaptionSegmentTiming, { tag: 'SOURCE_TICKS' }>;
    return `${t.sourceClockId}\u0000${t.ticksPerSecond}\u0000${t.sourceDurationTicks}`;
  }));
  return clocks.size === 1 ? 'SOURCE_CLOCK_BOUND' : 'MIXED';
}

export type CaptionDraftErrorCode =
  | 'INVALID_REQUEST'
  | 'DRAFT_NOT_FOUND_IN_CALLER_SCOPE'
  | 'DRAFT_INITIALIZATION_BLOCKED'
  | 'SOURCE_IDENTITY_MISMATCH'
  | 'PARENT_VERSION_STALE'
  | 'DRAFT_REVISION_CONFLICT'
  | 'DRAFT_REVISION_EXHAUSTED'
  | 'DRAFT_UNDO_NOT_AVAILABLE'
  | 'CAPTION_SEGMENT_NOT_FOUND'
  | 'SOURCE_CLOCK_UNAVAILABLE'
  | 'CAPTION_TIMING_INVALID'
  | 'UNAVAILABLE';

export class CaptionDraftError extends Error {
  constructor(public readonly code: CaptionDraftErrorCode) {
    super(`Caption draft operation rejected: ${code}`);
    this.name = 'CaptionDraftError';
  }
}

export interface CaptionDraftSnapshot {
  draftId: string;
  draftRevision: number;
  sourceArtifactId: string;
  sourceArtifactVersionId: string;
  parentVersionKind: ParentVersionKind;
  parentVersionId: string;
  segments: readonly CaptionSegment[];
  timingAvailability: TimingAvailability;
  observedAt: string;
}

export type CaptionDraftEdit =
  | { editKind: 'TEXT_CORRECTION'; text: string }
  | { editKind: 'TIMING_ALIGNMENT'; startTick: number; endTick: number };

export interface SourceClockContext {
  sourceClockId: string;
  ticksPerSecond: number;
  sourceDurationTicks: number;
}

export interface CaptionDraftScope {
  tenantId: string;
  principalId: string;
  activeSessionId: string;
}

const ID = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}$/u;

const validId = (value: unknown): value is string => typeof value === 'string' && ID.test(value);

interface DraftState {
  current: CaptionDraftSnapshot;
  history: CaptionDraftSnapshot[];
  sourceArtifactId: string;
  sourceArtifactVersionId: string;
  parentVersionKind: ParentVersionKind;
  parentVersionId: string;
}

const safeInt = (v: unknown): v is number => typeof v === 'number' && Number.isSafeInteger(v) && v >= 0;

function validClock(clock: SourceClockContext | null): clock is SourceClockContext {
  return !!clock && validId(clock.sourceClockId)
    && safeInt(clock.ticksPerSecond) && clock.ticksPerSecond > 0
    && safeInt(clock.sourceDurationTicks) && clock.sourceDurationTicks > 0;
}

function validSourceTiming(t: Extract<CaptionSegmentTiming, { tag: 'SOURCE_TICKS' }>): boolean {
  return validClock(t) && safeInt(t.startTick) && safeInt(t.endTick)
    && t.startTick < t.endTick && t.endTick <= t.sourceDurationTicks;
}

function cloneSegment(segment: CaptionSegment): CaptionSegment {
  let timing: CaptionSegmentTiming;
  switch (segment.timing.tag) {
    case 'NOT_SUPPLIED':
      timing = { tag: 'NOT_SUPPLIED' };
      break;
    case 'PROVIDER_TIME_UNQUALIFIED':
      timing = {
        tag: 'PROVIDER_TIME_UNQUALIFIED',
        start: segment.timing.start,
        end: segment.timing.end,
        declaredUnit: segment.timing.declaredUnit,
      };
      break;
    case 'SOURCE_TICKS':
      timing = {
        tag: 'SOURCE_TICKS',
        startTick: segment.timing.startTick,
        endTick: segment.timing.endTick,
        sourceClockId: segment.timing.sourceClockId,
        ticksPerSecond: segment.timing.ticksPerSecond,
        sourceDurationTicks: segment.timing.sourceDurationTicks,
      };
      break;
    default:
      throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
  }
  return {
    segmentId: segment.segmentId,
    text: segment.text,
    origin: segment.origin,
    timing,
    ...(segment.languageDisposition === undefined ? {} : { languageDisposition: segment.languageDisposition }),
    ...(segment.languageTag === undefined ? {} : { languageTag: segment.languageTag }),
    ...(segment.uncertaintyObservations === undefined ? {} : { uncertaintyObservations: [...segment.uncertaintyObservations] }),
    ...(segment.evidenceRefs === undefined ? {} : { evidenceRefs: [...segment.evidenceRefs] }),
  };
}

function freezeSegment(segment: CaptionSegment): CaptionSegment {
  const frozen = cloneSegment(segment);
  Object.freeze(frozen.timing);
  if (frozen.uncertaintyObservations !== undefined) Object.freeze(frozen.uncertaintyObservations);
  if (frozen.evidenceRefs !== undefined) Object.freeze(frozen.evidenceRefs);
  return Object.freeze(frozen);
}

function freezeSnapshot(snapshot: CaptionDraftSnapshot): CaptionDraftSnapshot {
  const segments = Object.freeze(snapshot.segments.map(freezeSegment));
  return Object.freeze({ ...snapshot, segments });
}

function validateSegments(segments: readonly CaptionSegment[]): CaptionSegment[] {
  if (!Array.isArray(segments) || segments.length === 0 || segments.length > 4_096) {
    throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
  }
  const seen = new Set<string>();
  return segments.map((segment) => {
    if (!segment || !validId(segment.segmentId) || typeof segment.text !== 'string' || seen.has(segment.segmentId)
      || (segment.origin !== 'RECOGNIZED' && segment.origin !== 'USER_EDITED')) {
      throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
    }
    seen.add(segment.segmentId);
    const t = segment.timing;
    if (!t || (t.tag === 'NOT_SUPPLIED' && Object.keys(t).length !== 1)
      || (t.tag === 'PROVIDER_TIME_UNQUALIFIED' && (!(safeInt(t.start) && safeInt(t.end) && t.end >= t.start) || typeof t.declaredUnit !== 'string' || t.declaredUnit.length === 0 || t.declaredUnit.length > 64))
      || (t.tag === 'SOURCE_TICKS' && !validSourceTiming(t))
      || (t.tag !== 'NOT_SUPPLIED' && t.tag !== 'PROVIDER_TIME_UNQUALIFIED' && t.tag !== 'SOURCE_TICKS')) {
      throw new CaptionDraftError('DRAFT_INITIALIZATION_BLOCKED');
    }
    return cloneSegment(segment);
  });
}

/**
 * Host-bound session scope. One manager instance represents one trusted
 * tenant/principal/activeSessionId triple; every lookup fails closed outside it.
 */
export class CaptionDraftSession {
  private readonly drafts = new Map<string, DraftState>();
  private readonly clockContext: (sourceArtifactVersionId: string) => SourceClockContext | null;

  constructor(
    public readonly scope: CaptionDraftScope,
    clockContext: (sourceArtifactVersionId: string) => SourceClockContext | null,
  ) {
    if (!scope || !validId(scope.tenantId) || !validId(scope.principalId) || !validId(scope.activeSessionId)) {
      throw new CaptionDraftError('INVALID_REQUEST');
    }
    this.scope = Object.freeze({ tenantId: scope.tenantId, principalId: scope.principalId, activeSessionId: scope.activeSessionId });
    this.clockContext = clockContext;
  }

  /**
   * Prepare the revision-zero snapshot from one exact canonical parent. Blocks
   * when the parent has no faithful segments — it never segments joined text,
   * generates IDs, or infers language/timing.
   */
  initialize(input: {
    sourceArtifactId: string; sourceArtifactVersionId: string;
    parentVersionKind: ParentVersionKind; parentVersionId: string;
    segments: readonly CaptionSegment[];
  }): CaptionDraftSnapshot {
    if (!input || !validId(input.sourceArtifactId) || !validId(input.sourceArtifactVersionId)
      || !validId(input.parentVersionId)
      || (input.parentVersionKind !== 'TRANSCRIPT_VERSION' && input.parentVersionKind !== 'CAPTION_VERSION')) {
      throw new CaptionDraftError('INVALID_REQUEST');
    }
    const segments = validateSegments(input.segments);
    const draftId = `draft-${randomUUID()}`;
    const snapshot = freezeSnapshot({
      draftId, draftRevision: 0,
      sourceArtifactId: input.sourceArtifactId,
      sourceArtifactVersionId: input.sourceArtifactVersionId,
      parentVersionKind: input.parentVersionKind,
      parentVersionId: input.parentVersionId,
      segments,
      timingAvailability: timingAvailability(segments),
      observedAt: new Date().toISOString(),
    });
    this.drafts.set(draftId, {
      current: snapshot, history: [],
      sourceArtifactId: input.sourceArtifactId,
      sourceArtifactVersionId: input.sourceArtifactVersionId,
      parentVersionKind: input.parentVersionKind,
      parentVersionId: input.parentVersionId,
    });
    return snapshot;
  }

  /** Apply one edit with expectedDraftRevision compare-and-swap. */
  write(input: {
    draftId: string; expectedDraftRevision: number;
    sourceArtifactId: string; sourceArtifactVersionId: string;
    parentVersionKind: ParentVersionKind; parentVersionId: string;
    segmentId: string; edit: CaptionDraftEdit;
  }): CaptionDraftSnapshot {
    const state = this.state(input?.draftId);
    if (!safeInt(input.expectedDraftRevision)) throw new CaptionDraftError('INVALID_REQUEST');
    if (input.sourceArtifactId !== state.sourceArtifactId || input.sourceArtifactVersionId !== state.sourceArtifactVersionId) {
      throw new CaptionDraftError('SOURCE_IDENTITY_MISMATCH');
    }
    if (input.parentVersionKind !== state.parentVersionKind || input.parentVersionId !== state.parentVersionId) {
      throw new CaptionDraftError('PARENT_VERSION_STALE');
    }
    if (input.expectedDraftRevision !== state.current.draftRevision) {
      throw new CaptionDraftError('DRAFT_REVISION_CONFLICT');
    }
    if (state.current.draftRevision >= Number.MAX_SAFE_INTEGER) {
      throw new CaptionDraftError('DRAFT_REVISION_EXHAUSTED');
    }
    const index = state.current.segments.findIndex((s) => s.segmentId === input.segmentId);
    if (index < 0) throw new CaptionDraftError('CAPTION_SEGMENT_NOT_FOUND');
    const edit = input.edit;
    const segments = state.current.segments.map(cloneSegment);
    if (edit.editKind === 'TEXT_CORRECTION') {
      const keys = Object.keys(edit).sort();
      if (typeof edit.text !== 'string' || keys.join(',') !== 'editKind,text') throw new CaptionDraftError('INVALID_REQUEST');
      segments[index].text = edit.text;
      segments[index].origin = 'USER_EDITED';
    } else if (edit.editKind === 'TIMING_ALIGNMENT') {
      const keys = Object.keys(edit).sort();
      if (keys.join(',') !== 'editKind,endTick,startTick' || !safeInt(edit.startTick) || !safeInt(edit.endTick)) {
        throw new CaptionDraftError('INVALID_REQUEST');
      }
      let clock: SourceClockContext | null;
      try {
        clock = this.clockContext(state.sourceArtifactVersionId);
      } catch {
        throw new CaptionDraftError('SOURCE_CLOCK_UNAVAILABLE');
      }
      if (!validClock(clock)) throw new CaptionDraftError('SOURCE_CLOCK_UNAVAILABLE');
      // The host lookup can re-enter this session and change or discard the draft.
      if (this.state(input.draftId).current.draftRevision !== input.expectedDraftRevision) {
        throw new CaptionDraftError('DRAFT_REVISION_CONFLICT');
      }
      if (edit.endTick <= edit.startTick || edit.endTick > clock.sourceDurationTicks) {
        throw new CaptionDraftError('CAPTION_TIMING_INVALID');
      }
      segments[index].timing = {
        tag: 'SOURCE_TICKS', startTick: edit.startTick, endTick: edit.endTick,
        sourceClockId: clock.sourceClockId, ticksPerSecond: clock.ticksPerSecond,
        sourceDurationTicks: clock.sourceDurationTicks,
      };
      segments[index].origin = 'USER_EDITED';
    } else {
      throw new CaptionDraftError('INVALID_REQUEST');
    }
    return this.commit(state, segments);
  }

  /** Restore the prior snapshot content as a new revision; no ABA rollback. */
  undo(input: { draftId: string; expectedDraftRevision: number }): CaptionDraftSnapshot {
    const state = this.state(input?.draftId);
    if (!safeInt(input.expectedDraftRevision) || input.expectedDraftRevision !== state.current.draftRevision
      || state.history.length === 0 || state.current.draftRevision >= Number.MAX_SAFE_INTEGER) {
      throw new CaptionDraftError('DRAFT_UNDO_NOT_AVAILABLE');
    }
    const prior = state.history[state.history.length - 1];
    return this.commit(state, prior.segments, 'undo');
  }

  /** Remove only this session-local draft after ownership check. */
  discard(draftId: string): void {
    const state = this.state(draftId);
    this.drafts.delete(state.current.draftId);
  }

  /** Explicit rebase: a distinct new draftId at revision zero; the stale draft is preserved. */
  rebase(input: {
    draftId: string;
    sourceArtifactId: string; sourceArtifactVersionId: string;
    parentVersionKind: ParentVersionKind; parentVersionId: string;
  }): CaptionDraftSnapshot {
    const state = this.state(input?.draftId);
    if (!validId(input.sourceArtifactId) || !validId(input.sourceArtifactVersionId) || !validId(input.parentVersionId)
      || (input.parentVersionKind !== 'TRANSCRIPT_VERSION' && input.parentVersionKind !== 'CAPTION_VERSION')) {
      throw new CaptionDraftError('INVALID_REQUEST');
    }
    // A new parent may retain edits only on the same immutable source.
    if (input.sourceArtifactId !== state.sourceArtifactId || input.sourceArtifactVersionId !== state.sourceArtifactVersionId) {
      throw new CaptionDraftError('SOURCE_IDENTITY_MISMATCH');
    }
    return this.initialize({
      sourceArtifactId: input.sourceArtifactId,
      sourceArtifactVersionId: input.sourceArtifactVersionId,
      parentVersionKind: input.parentVersionKind,
      parentVersionId: input.parentVersionId,
      segments: state.current.segments,
    });
  }

  read(draftId: string): CaptionDraftSnapshot {
    return this.state(draftId).current;
  }

  private state(draftId: string): DraftState {
    const state = typeof draftId === 'string' ? this.drafts.get(draftId) : undefined;
    if (!state) throw new CaptionDraftError('DRAFT_NOT_FOUND_IN_CALLER_SCOPE');
    return state;
  }

  private commit(state: DraftState, segments: readonly CaptionSegment[], action: 'write' | 'undo' = 'write'): CaptionDraftSnapshot {
    const snapshot = freezeSnapshot({
      ...state.current,
      draftRevision: state.current.draftRevision + 1,
      segments,
      timingAvailability: timingAvailability(segments),
      observedAt: new Date().toISOString(),
    });
    if (action === 'undo') state.history.pop();
    else state.history.push(state.current);
    state.current = snapshot;
    return snapshot;
  }
}
