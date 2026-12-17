/**
 * H-03: data-driven unattended scenario runner for headless recording.
 *
 * A scenario declares typed actors, scenes, source refs, timed narration,
 * captions and track refs. `orchestrateScenario` produces a deterministic
 * run plan: identical scenarios yield identical lineage, and a changed
 * scene re-plans only that scene's lineage. Dry-run is the default — the
 * runner never dispatches capture, browser or user actions; every capture
 * step is gated on the trusted eligibility seam from capture-adapters.
 */

import {
  CaptureNotAdmittedError,
  CaptureOutcomeUnknownError,
  captureWithAdmission,
  noAdmittedCaptureAdapter,
  type CaptureAdapterEligibility,
  type CaptureRequest,
  type CapturedFrame,
} from "./capture-adapters.js";
import type { CanonicalFinalRenderJobReadback, MediaCanonicalClient } from "./canonical-operations.js";
import {
  MediaOperationAmbiguousError,
  MediaOperationNotAdmittedError,
  type MediaOperationClient,
  type CanonicalMediaClassification,
} from "./operations.js";

export interface ScenarioActor {
  readonly actorId: string;
  readonly role: string;
}

export interface NarrationCue {
  readonly atMillis: number;
  readonly trackRef: string;
}

export interface ScenarioScene {
  readonly sceneId: string;
  /** Exact source, purpose, immutable version, controlled-secret and clock refs. */
  readonly sourceRef: CaptureRequest;
  readonly actorRefs: readonly string[];
  readonly narration: readonly NarrationCue[];
  readonly captionRefs: readonly string[];
  readonly durationMillis: number;
}

export interface Scenario {
  readonly scenarioId: string;
  readonly revision: string;
  readonly actors: readonly ScenarioActor[];
  readonly scenes: readonly ScenarioScene[];
}

export interface SceneRun {
  readonly sceneId: string;
  readonly sourceRevision: string;
  /** Stable declared identity: scenario+scene+source revision, not a content digest. */
  readonly lineageId: string;
  readonly capturePlan: CaptureRequest;
  readonly durationMillis: number;
  /** Exact actor identity/role bindings used by this scene. */
  readonly actorBindings: readonly ScenarioActor[];
  readonly narration: readonly NarrationCue[];
  readonly captionRefs: readonly string[];
}

export interface OrchestrationResult {
  readonly scenarioId: string;
  readonly revision: string;
  /** Deterministic bounded descriptor of the complete plan; not a content digest or proof. */
  readonly planIdentity: string;
  readonly sceneRuns: readonly SceneRun[];
  /** Always true: orchestration plans; it never performs effects. */
  readonly dryRunOnly: true;
}

export class ScenarioError extends Error {
  public constructor(code: "INVALID_SCENARIO" | "ACTOR_UNRESOLVED", message: string) {
    super(message);
    this.name = "ScenarioError";
    this.code = code;
  }
  public readonly code: "INVALID_SCENARIO" | "ACTOR_UNRESOLVED";
}

const MAX_SCENES = 256;
const MAX_ACTORS = 64;
const MAX_SCENE_ACTOR_REFS = MAX_ACTORS;
const MAX_SCENE_NARRATION_CUES = 256;
const MAX_SCENE_CAPTION_REFS = 256;
const MAX_PLAN_IDENTITY_CHARS = 1_048_576;
const CAPTURE_SOURCE_KINDS: ReadonlySet<string> = new Set([
  "BROWSER", "DESKTOP", "MOBILE", "TERMINAL", "HTTP_API", "GRPC_API", "CAMERA", "MEDIA_FILE",
]);

/** Freeze the newly-created plain data graph so its identity cannot drift after planning. */
function deepFreezePlan<T>(value: T): T {
  if (value === null || typeof value !== "object" || Object.isFrozen(value)) return value;
  for (const child of Object.values(value as Record<string, unknown>)) {
    deepFreezePlan(child);
  }
  return Object.freeze(value);
}

function requireText(value: string | undefined, field: string): string {
  if (value === undefined || typeof value !== "string"
    || value.trim().length === 0 || value.length > 384 || value !== value.trim()) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} is required, canonical and bounded`);
  }
  return value;
}

function requireTextArray(value: unknown, field: string): string[] {
  if (!Array.isArray(value)) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} must be an array`);
  }
  return value.map((entry: unknown, index: number) =>
    requireText(entry as string | undefined, `${field}[${index}]`));
}

/** Deterministic lineage: scenario identity + scene identity + revision. */
function lineageId(scenarioId: string, sceneId: string, source: CaptureRequest): string {
  // JSON tuple encoding is unambiguous even when caller ids contain separators.
  return `media.scene-lineage.v1:${JSON.stringify([
    scenarioId, sceneId, source.kind, source.sourceIdentity, source.sourceVersionRef,
  ])}`;
}

/**
 * Validates a scenario and emits the deterministic run plan. Actor refs must
 * resolve; scene order is the declared order (no reordering), and every
 * scene's lineage binds its exact source revision — two identical runs
 * produce identical lineage ids, and a bumped scene revision changes only
 * that scene's lineage.
 */
export function orchestrateScenario(scenario: Scenario): OrchestrationResult {
  if (!scenario || typeof scenario !== "object") {
    throw new ScenarioError("INVALID_SCENARIO", "scenario is required");
  }
  const scenarioId = requireText(scenario.scenarioId, "scenarioId");
  const revision = requireText(scenario.revision, "revision");
  if (!Array.isArray(scenario.actors) || scenario.actors.length > MAX_ACTORS) {
    throw new ScenarioError("INVALID_SCENARIO", `actors must contain 0..${MAX_ACTORS}`);
  }
  if (!Array.isArray(scenario.scenes) || scenario.scenes.length < 1
    || scenario.scenes.length > MAX_SCENES) {
    throw new ScenarioError("INVALID_SCENARIO", `scenes must contain 1..${MAX_SCENES}`);
  }
  const actorsById = new Map<string, ScenarioActor>();
  for (const actor of scenario.actors) {
    if (!actor || typeof actor !== "object") {
      throw new ScenarioError("INVALID_SCENARIO", "actors entries must be objects");
    }
    const actorId = requireText(actor.actorId, "actorId");
    const role = requireText(actor.role, "actor.role");
    if (actorsById.has(actorId)) {
      throw new ScenarioError("INVALID_SCENARIO", `duplicate actorId: ${actorId}`);
    }
    actorsById.set(actorId, { actorId, role });
  }
  const seenSceneIds = new Set<string>();
  const identityPrefix = `media.scenario-plan.v1:[${JSON.stringify(scenarioId)},${JSON.stringify(revision)},[`;
  const identitySuffix = "]]";
  const sceneRuns: SceneRun[] = [];
  const sceneDescriptors: string[] = [];
  let planIdentityLength = identityPrefix.length + identitySuffix.length;

  for (const [index, scene] of scenario.scenes.entries()) {
    if (!scene || typeof scene !== "object") {
      throw new ScenarioError("INVALID_SCENARIO", `scenes[${index}] must be an object`);
    }
    const sceneId = requireText(scene.sceneId, `scenes[${index}].sceneId`);
    if (seenSceneIds.has(sceneId)) {
      throw new ScenarioError("INVALID_SCENARIO", `duplicate sceneId: ${sceneId}`);
    }
    seenSceneIds.add(sceneId);
    if (!scene.sourceRef || typeof scene.sourceRef !== "object") {
      throw new ScenarioError("INVALID_SCENARIO", `scenes[${index}].sourceRef must be an object`);
    }
    const sourceRef: CaptureRequest = {
      kind: scene.sourceRef.kind,
      sourceIdentity: requireText(scene.sourceRef.sourceIdentity, `scenes[${index}].sourceRef.sourceIdentity`),
      purposeRef: requireText(scene.sourceRef.purposeRef, `scenes[${index}].sourceRef.purposeRef`),
      exactRightsScope: requireText(scene.sourceRef.exactRightsScope,
        `scenes[${index}].sourceRef.exactRightsScope`),
      sourceVersionRef: requireText(scene.sourceRef.sourceVersionRef, `scenes[${index}].sourceRef.sourceVersionRef`),
      secretsRef: requireText(scene.sourceRef.secretsRef, `scenes[${index}].sourceRef.secretsRef`),
      frameClockRef: requireText(scene.sourceRef.frameClockRef, `scenes[${index}].sourceRef.frameClockRef`),
    };
    if (!CAPTURE_SOURCE_KINDS.has(sourceRef.kind)) {
      throw new ScenarioError("INVALID_SCENARIO",
        `scenes[${index}].sourceRef.kind is outside the supported capture source enum`);
    }
    const sourceRevision = sourceRef.sourceVersionRef;
    const sceneActorIds = new Set<string>();
    const actorRefs = scene.actorRefs === undefined ? []
      : requireTextArray(scene.actorRefs, `scenes[${index}].actorRefs`);
    if (actorRefs.length > MAX_SCENE_ACTOR_REFS) {
      throw new ScenarioError("INVALID_SCENARIO",
        `scene ${sceneId} actorRefs must contain at most ${MAX_SCENE_ACTOR_REFS}`);
    }
    const actorBindings = actorRefs.map((actorRef: string) => {
      if (sceneActorIds.has(actorRef)) {
        throw new ScenarioError("INVALID_SCENARIO",
          `scene ${sceneId} contains duplicate actorRef: ${actorRef}`);
      }
      sceneActorIds.add(actorRef);
      const actor = actorsById.get(actorRef);
      if (!actor) {
        throw new ScenarioError("ACTOR_UNRESOLVED",
          `scene ${sceneId} references undeclared actor ${actorRef}`);
      }
      return actor;
    });
    if (!Number.isSafeInteger(scene.durationMillis) || scene.durationMillis < 1
      || scene.durationMillis > 3_600_000) {
      throw new ScenarioError("INVALID_SCENARIO",
        `scene ${sceneId} durationMillis must be 1..3600000`);
    }
    const narrationEntries = scene.narration === undefined ? [] : scene.narration;
    if (!Array.isArray(narrationEntries)) {
      throw new ScenarioError("INVALID_SCENARIO", `scenes[${index}].narration must be an array`);
    }
    if (narrationEntries.length > MAX_SCENE_NARRATION_CUES) {
      throw new ScenarioError("INVALID_SCENARIO",
        `scene ${sceneId} narration must contain at most ${MAX_SCENE_NARRATION_CUES} cues`);
    }
    const narration = narrationEntries.map((cue: NarrationCue, cueIndex: number) => {
      if (!cue || typeof cue !== "object") {
        throw new ScenarioError("INVALID_SCENARIO",
          `scene ${sceneId} narration[${cueIndex}] must be an object`);
      }
      if (!Number.isSafeInteger(cue.atMillis) || cue.atMillis < 0
        || cue.atMillis > scene.durationMillis) {
        throw new ScenarioError("INVALID_SCENARIO",
          `scene ${sceneId} narration[${cueIndex}] is outside scene duration`);
      }
      return { atMillis: cue.atMillis, trackRef: requireText(cue.trackRef, "trackRef") };
    });
    const captionRefs = scene.captionRefs === undefined ? []
      : requireTextArray(scene.captionRefs, `scenes[${index}].captionRefs`);
    if (captionRefs.length > MAX_SCENE_CAPTION_REFS) {
      throw new ScenarioError("INVALID_SCENARIO",
        `scene ${sceneId} captionRefs must contain at most ${MAX_SCENE_CAPTION_REFS}`);
    }
    const run: SceneRun = {
      sceneId,
      sourceRevision,
      lineageId: lineageId(scenarioId, sceneId, sourceRef),
      capturePlan: sourceRef,
      durationMillis: scene.durationMillis,
      actorBindings,
      narration,
      captionRefs,
    };
    const descriptor = JSON.stringify([
      sceneId,
      sourceRevision,
      run.lineageId,
      sourceRef,
      run.durationMillis,
      actorBindings,
      narration,
      captionRefs,
    ]);
    planIdentityLength += descriptor.length + (sceneDescriptors.length > 0 ? 1 : 0);
    if (planIdentityLength > MAX_PLAN_IDENTITY_CHARS) {
      throw new ScenarioError("INVALID_SCENARIO",
        `serialized scenario plan exceeds ${MAX_PLAN_IDENTITY_CHARS} characters`);
    }
    sceneRuns.push(run);
    sceneDescriptors.push(descriptor);
  }
  const planIdentity = `${identityPrefix}${sceneDescriptors.join(",")}${identitySuffix}`;
  return deepFreezePlan({ scenarioId, revision, planIdentity, sceneRuns, dryRunOnly: true });
}

/**
 * Re-plans one scenario against a prior plan and reports which scenes
 * actually changed — stable lineage ids survive untouched scenes.
 */
export function changedSceneLineages(
  prior: OrchestrationResult,
  next: OrchestrationResult,
): { readonly carried: readonly string[]; readonly replanned: readonly string[]; readonly removed: readonly string[] } {
  assertBoundedSceneRuns(prior, "prior");
  assertBoundedSceneRuns(next, "next");
  const priorRuns = new Map(prior.sceneRuns.map((run) => [run.sceneId, run]));
  const carried: string[] = [];
  const replanned: string[] = [];
  for (const run of next.sceneRuns) {
    const priorRun = priorRuns.get(run.sceneId);
    (priorRun && sameSceneMaterialization(priorRun, run) ? carried : replanned)
      .push(run.sceneId);
  }
  const nextSceneIds = new Set(next.sceneRuns.map((run) => run.sceneId));
  const removed = prior.sceneRuns
    .filter((run) => !nextSceneIds.has(run.sceneId))
    .map((run) => run.sceneId);
  return { carried, replanned, removed };
}

/** Keep this public diff helper within the same limits as scenario planning. */
function assertBoundedSceneRuns(
  plan: OrchestrationResult,
  label: "prior" | "next",
): void {
  if (!plan || typeof plan !== "object" || !Array.isArray(plan.sceneRuns)) {
    throw new ScenarioError("INVALID_SCENARIO", `${label} plan must contain scene runs`);
  }
  if (plan.sceneRuns.length > MAX_SCENES) {
    throw new ScenarioError("INVALID_SCENARIO", `${label} plan exceeds ${MAX_SCENES} scenes`);
  }
  const seenSceneIds = new Set<string>();
  for (const [index, run] of plan.sceneRuns.entries()) {
    if (!run || typeof run !== "object") {
      throw new ScenarioError("INVALID_SCENARIO", `${label} plan sceneRuns[${index}] must be an object`);
    }
    const sceneId = requireText(run.sceneId, `${label} plan sceneRuns[${index}].sceneId`);
    if (seenSceneIds.has(sceneId)) {
      throw new ScenarioError("INVALID_SCENARIO", `${label} plan has duplicate sceneId: ${sceneId}`);
    }
    seenSceneIds.add(sceneId);
  }
}

/** Compare acquisition inputs; lineageId is a stable declared ID, not a content digest. */
function sameCaptureMaterialization(left: SceneRun, right: SceneRun): boolean {
  return left.lineageId === right.lineageId
    && left.sourceRevision === right.sourceRevision
    && left.durationMillis === right.durationMillis
    && left.capturePlan.kind === right.capturePlan.kind
    && left.capturePlan.sourceIdentity === right.capturePlan.sourceIdentity
    && left.capturePlan.purposeRef === right.capturePlan.purposeRef
    && left.capturePlan.exactRightsScope === right.capturePlan.exactRightsScope
    && left.capturePlan.sourceVersionRef === right.capturePlan.sourceVersionRef
    && left.capturePlan.secretsRef === right.capturePlan.secretsRef
    && left.capturePlan.frameClockRef === right.capturePlan.frameClockRef
    && JSON.stringify(left.actorBindings) === JSON.stringify(right.actorBindings);
}

function sameSceneMaterialization(left: SceneRun, right: SceneRun): boolean {
  return sameCaptureMaterialization(left, right)
    && JSON.stringify(left.narration) === JSON.stringify(right.narration)
    && JSON.stringify(left.captionRefs) === JSON.stringify(right.captionRefs);
}

/**
 * Noninteractive bounded recapture: executes at most `maxScenes` capture
 * plans, each through the eligibility seam. Unadmitted scenes fail the run
 * closed. When supplied, onCaptured is awaited once per accepted frame.
 * An unconfirmed handoff stops the run so the caller can reconcile.
 */
export async function recaptureScenario(
  plan: OrchestrationResult,
  eligibility: CaptureAdapterEligibility,
  adapter: { capture(request: CaptureRequest): Promise<CapturedFrame> },
  options: { readonly maxScenes?: number; readonly sceneIds?: readonly string[];
    readonly onCaptured?: (run: SceneRun, frame: CapturedFrame) => void | Promise<void> } = {},
): Promise<readonly CapturedFrame[]> {
  if (!options || typeof options !== "object" || Array.isArray(options)) {
    throw new ScenarioError("INVALID_SCENARIO", "recapture options must be an object");
  }
  if (options.onCaptured !== undefined && typeof options.onCaptured !== "function") {
    throw new ScenarioError("INVALID_SCENARIO", "onCaptured must be a function");
  }
  const maxScenes = options.maxScenes === undefined ? MAX_SCENES : options.maxScenes;
  if (!Number.isSafeInteger(maxScenes) || maxScenes < 1 || maxScenes > MAX_SCENES) {
    throw new ScenarioError("INVALID_SCENARIO",
      `maxScenes must be an integer between 1 and ${MAX_SCENES}`);
  }
  if (!plan || !Array.isArray(plan.sceneRuns)) {
    throw new ScenarioError("INVALID_SCENARIO", "recapture plan must contain scene runs");
  }
  if (plan.sceneRuns.length > MAX_SCENES) {
    throw new ScenarioError("INVALID_SCENARIO", `recapture plan exceeds ${MAX_SCENES} scenes`);
  }
  const runsById = new Map<string, SceneRun>();
  for (const [index, run] of plan.sceneRuns.entries()) {
    if (!run || typeof run !== "object") {
      throw new ScenarioError("INVALID_SCENARIO", `recapture plan sceneRuns[${index}] must be an object`);
    }
    const sceneId = requireText(run.sceneId, `recapture plan sceneRuns[${index}].sceneId`);
    if (runsById.has(sceneId)) {
      throw new ScenarioError("INVALID_SCENARIO", `recapture plan has duplicate sceneId: ${sceneId}`);
    }
    runsById.set(sceneId, run);
  }
  let selected = plan.sceneRuns;
  if (options.sceneIds !== undefined) {
    if (!Array.isArray(options.sceneIds)) {
      throw new ScenarioError("INVALID_SCENARIO", "sceneIds must be an array");
    }
    if (options.sceneIds.length > MAX_SCENES) {
      throw new ScenarioError("INVALID_SCENARIO", `sceneIds exceeds ${MAX_SCENES} selectors`);
    }
    const requestedIds = options.sceneIds.map((id, index) => requireText(id, `sceneIds[${index}]`));
    const requestedIdSet = new Set<string>();
    for (const id of requestedIds) {
      if (requestedIdSet.has(id)) {
        throw new ScenarioError("INVALID_SCENARIO", `duplicate recapture sceneId: ${id}`);
      }
      if (!runsById.has(id)) {
        throw new ScenarioError("INVALID_SCENARIO", `unknown recapture sceneId: ${id}`);
      }
      requestedIdSet.add(id);
    }
    // Preserve canonical plan order for the selected valid subset.
    selected = plan.sceneRuns.filter((run) => requestedIdSet.has(run.sceneId));
  }
  if (selected.length > maxScenes) {
    throw new ScenarioError("INVALID_SCENARIO",
      `recapture of ${selected.length} scenes exceeds bound ${maxScenes}`);
  }
  const frames: CapturedFrame[] = [];
  for (const run of selected) {
    const frame = await captureWithAdmission(eligibility, adapter, run.capturePlan);
    if (options.onCaptured) {
      try {
        await options.onCaptured(run, { ...frame, bytes: frame.bytes.slice() });
      } catch {
        throw new CaptureOutcomeUnknownError(run.capturePlan.kind, "PERSISTENCE_UNCONFIRMED");
      }
    }
    frames.push(frame);
  }
  return frames;
}

export type SceneAttemptOutcome = "CAPTURED" | "NOT_ADMITTED" | "OUTCOME_UNKNOWN";

/**
 * One real attempt record per executed scene. `sourceDigest` is the SHA-256
 * of the captured frame bytes — a real observed digest, never a declared
 * digest. `OUTCOME_UNKNOWN` is retained when a capture crosses the provider
 * boundary without a durable ack; it is never coerced to success or failure.
 */
export interface SceneAttemptRecord {
  readonly sceneId: string;
  readonly lineageId: string;
  readonly sourceRevision: string;
  readonly outcome: SceneAttemptOutcome;
  readonly sourceDigest: string | null;
  readonly capturedBytes: number;
  readonly attemptedAtEpochMillis: number;
}

export interface ScenarioExecutionRecord {
  readonly scenarioId: string;
  readonly revision: string;
  readonly planIdentity: string;
  readonly attempts: readonly SceneAttemptRecord[];
  readonly executedAtEpochMillis: number;
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const digest = await globalThis.crypto.subtle.digest("SHA-256",
    bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Unattended bounded scenario execution: runs each selected scene through the
 * eligibility seam once and records a truthful per-scene attempt outcome.
 * NOT_ADMITTED eligibility denials and lost-ack UNKNOWN outcomes are recorded
 * verbatim — no retry, no coercion — and do not stop remaining bounded scenes.
 */
export async function executeScenario(
  plan: OrchestrationResult,
  eligibility: CaptureAdapterEligibility,
  adapter: { capture(request: CaptureRequest): Promise<CapturedFrame> },
  options: { readonly maxScenes?: number; readonly sceneIds?: readonly string[];
    readonly onCaptured?: (run: SceneRun, frame: CapturedFrame) => void | Promise<void> } = {},
): Promise<ScenarioExecutionRecord> {
  if (!options || typeof options !== "object" || Array.isArray(options)) {
    throw new ScenarioError("INVALID_SCENARIO", "execute options must be an object");
  }
  if (options.onCaptured !== undefined && typeof options.onCaptured !== "function") {
    throw new ScenarioError("INVALID_SCENARIO", "onCaptured must be a function");
  }
  const maxScenes = options.maxScenes === undefined ? MAX_SCENES : options.maxScenes;
  if (!Number.isSafeInteger(maxScenes) || maxScenes < 1 || maxScenes > MAX_SCENES) {
    throw new ScenarioError("INVALID_SCENARIO",
      `maxScenes must be an integer between 1 and ${MAX_SCENES}`);
  }
  assertBoundedSceneRuns(plan, "prior");
  const runsById = new Map(plan.sceneRuns.map((run) => [run.sceneId, run]));
  let selected = plan.sceneRuns;
  if (options.sceneIds !== undefined) {
    if (!Array.isArray(options.sceneIds)) {
      throw new ScenarioError("INVALID_SCENARIO", "sceneIds must be an array");
    }
    const requested = options.sceneIds.map((id, i) => requireText(id, `sceneIds[${i}]`));
    for (const id of requested) {
      if (!runsById.has(id)) {
        throw new ScenarioError("INVALID_SCENARIO", `unknown execute sceneId: ${id}`);
      }
    }
    const idSet = new Set(requested);
    if (idSet.size !== requested.length) {
      throw new ScenarioError("INVALID_SCENARIO", "duplicate execute sceneId selector");
    }
    selected = plan.sceneRuns.filter((run) => idSet.has(run.sceneId));
  }
  if (selected.length > maxScenes) {
    throw new ScenarioError("INVALID_SCENARIO",
      `execution of ${selected.length} scenes exceeds bound ${maxScenes}`);
  }
  const attempts: SceneAttemptRecord[] = [];
  for (const run of selected) {
    const attemptedAt = Date.now();
    let frame: CapturedFrame;
    try {
      frame = await captureWithAdmission(eligibility, adapter, run.capturePlan);
    } catch (error) {
      const denied = error instanceof CaptureNotAdmittedError;
      attempts.push({
        sceneId: run.sceneId,
        lineageId: run.lineageId,
        sourceRevision: run.sourceRevision,
        outcome: denied ? "NOT_ADMITTED" : "OUTCOME_UNKNOWN",
        sourceDigest: null,
        capturedBytes: 0,
        attemptedAtEpochMillis: attemptedAt,
      });
      continue;
    }
    try {
      // Once capture returned a frame, callback errors cannot prove that the
      // source was never dispatched. Treat checkpoint/persistence failure as
      // UNKNOWN so a subsequent run must reconcile instead of recapturing.
      const capturedBytes = frame.bytes.byteLength;
      const sourceDigest = await sha256Hex(frame.bytes);
      await options.onCaptured?.(run, frame);
      attempts.push({
        sceneId: run.sceneId,
        lineageId: run.lineageId,
        sourceRevision: run.sourceRevision,
        outcome: "CAPTURED",
        sourceDigest,
        capturedBytes,
        attemptedAtEpochMillis: attemptedAt,
      });
    } catch {
      attempts.push({
        sceneId: run.sceneId,
        lineageId: run.lineageId,
        sourceRevision: run.sourceRevision,
        outcome: "OUTCOME_UNKNOWN",
        sourceDigest: null,
        capturedBytes: 0,
        attemptedAtEpochMillis: attemptedAt,
      });
    }
  }
  return {
    scenarioId: plan.scenarioId,
    revision: plan.revision,
    planIdentity: plan.planIdentity,
    attempts,
    executedAtEpochMillis: Date.now(),
  };
}

export interface SceneCaptureSelection {
  readonly recapture: readonly string[];
  readonly reuse: readonly string[];
  readonly reconcile: readonly string[];
}

/** Select acquisition work separately from narration and caption revisions. */
export function selectSceneCaptureWork(
  prior: OrchestrationResult,
  next: OrchestrationResult,
  priorAttempts: readonly SceneAttemptRecord[] = [],
): SceneCaptureSelection {
  assertBoundedSceneRuns(prior, "prior");
  assertBoundedSceneRuns(next, "next");
  const priorRuns = new Map(prior.sceneRuns.map((run) => [run.sceneId, run]));
  const attempts = new Map<string, SceneAttemptRecord>();
  for (const attempt of priorAttempts) {
    const run = priorRuns.get(attempt.sceneId);
    if (attempt.outcome === "OUTCOME_UNKNOWN") {
      attempts.set(attempt.sceneId, attempt);
    } else if (run?.lineageId === attempt.lineageId && run.sourceRevision === attempt.sourceRevision) {
      attempts.set(attempt.sceneId, attempt);
    }
  }
  const recapture: string[] = [];
  const reuse: string[] = [];
  const reconcile: string[] = [];
  for (const run of next.sceneRuns) {
    const previous = priorRuns.get(run.sceneId);
    const attempt = attempts.get(run.sceneId);
    if (attempt?.outcome === "OUTCOME_UNKNOWN") {
      reconcile.push(run.sceneId);
    } else if (attempt?.outcome === "CAPTURED" && attempt.capturedBytes > 0
      && attempt.sourceDigest && /^[0-9a-f]{64}$/u.test(attempt.sourceDigest)
      && previous && sameCaptureMaterialization(previous, run)) {
      reuse.push(run.sceneId);
    } else {
      recapture.push(run.sceneId);
    }
  }
  return { recapture, reuse, reconcile };
}

export function scenesRequiringRecapture(
  prior: OrchestrationResult,
  next: OrchestrationResult,
  priorAttempts: readonly SceneAttemptRecord[] = [],
): readonly string[] {
  return selectSceneCaptureWork(prior, next, priorAttempts).recapture;
}

export { noAdmittedCaptureAdapter };

/** Rational rate/time-base values used by the final container contract. */
export interface RenderRational {
  readonly numerator: number;
  readonly denominator: number;
}

export interface RenderCaptionTiming {
  readonly captionRef: string;
  readonly startTicks: number;
  readonly endTicks: number;
}

export interface FinalRenderRequest {
  readonly renderId: string;
  readonly plan: OrchestrationResult;
  readonly frameRate: RenderRational;
  readonly variableFrameRate: boolean;
  readonly timeBase: RenderRational;
  readonly durationTicks: number;
  readonly captions: readonly RenderCaptionTiming[];
  /** Versioned, rights-gated source refs for the closing credit sequence. */
  readonly creditRefs: readonly string[];
  readonly fileName: string;
  readonly retention: string;
  readonly classification: CanonicalMediaClassification;
}

export interface RecorderRenderSourceVersionRef {
  readonly objectType: "media.domain.artifact-version";
  readonly identity: Readonly<{
    readonly tenantId: string;
    readonly artifactId: string;
    readonly versionId: string;
  }>;
}

export interface RecorderRenderSourceSnapshot {
  readonly snapshotId: string;
  /** Canonical full version identities; array order is fingerprint material. */
  readonly artifactVersionRefs: readonly RecorderRenderSourceVersionRef[];
  readonly snapshotDigest: string;
  readonly projectBacked: boolean;
  readonly projectRevisionRef?: Readonly<{
    readonly objectType: "media.domain.project-revision";
    readonly identity: Readonly<{ readonly tenantId: string; readonly projectId: string; readonly revisionId: string }>;
  }>;
}

export interface RecorderRenderProfileIdentity {
  readonly profileRef: string;
  readonly profileVersion: string;
  readonly profileVersionRef: string;
  readonly configurationDigest: string;
}

export interface RecorderRenderExplicitConfirmation {
  readonly confirmed: true;
  readonly targetRef: Readonly<{
    readonly objectType: "media.domain.resolved-plan";
    readonly identity: Readonly<{ readonly tenantId: string; readonly planId: string }>;
  }>;
  readonly effectDigest: string;
}

/** Trusted host context used for identity checks; it is never serialized into job.submit. */
export interface RecorderRenderAuthenticatedContext {
  readonly tenantId: string;
  readonly principalId: string;
}

/** One explicit render intent. requestId is caller-owned and must be reused for exact replay. */
export interface FinalRenderJobSubmissionInput {
  readonly requestId: string;
  readonly authenticatedContext: RecorderRenderAuthenticatedContext;
  readonly resolvedPlan: Readonly<{ readonly planId: string; readonly fingerprint: string }>;
  readonly explicitConfirmation: RecorderRenderExplicitConfirmation;
  readonly sourceSnapshot: RecorderRenderSourceSnapshot;
  readonly profile: RecorderRenderProfileIdentity;
  readonly deadline: Readonly<{ readonly maximumDurationMs: number }>;
  readonly resourceBudget: Readonly<{
    readonly maximumInputBytes: number;
    readonly maximumOutputBytes: number;
    readonly maximumAttempts: number;
    readonly maximumCostUnits: number;
  }>;
  readonly purpose: string;
  readonly purposeRef: string;
}

/** Exact read-only J18 plan projection returned by the authenticated Media host. */
export interface PreparedJ18FinalRenderJob {
  readonly schemaVersion: "media.canonical-render-preparation.j18.v1" | "media.canonical-render-preparation.j18-generated.v1";
  readonly authenticatedContext: RecorderRenderAuthenticatedContext;
  readonly projectRevisionRef: Readonly<{ readonly tenantId: string; readonly projectId: string; readonly revisionId: string }>;
  readonly requestId: string;
  readonly resolvedPlan: Readonly<{ readonly planId: string; readonly fingerprint: string }>;
  readonly sourceSnapshot: RecorderRenderSourceSnapshot;
  readonly profile: RecorderRenderProfileIdentity;
  readonly deadline: Readonly<{ readonly maximumDurationMs: number }>;
  readonly resourceBudget: FinalRenderJobSubmissionInput["resourceBudget"];
  readonly purpose: string;
  readonly purposeRef: string;
  readonly requiredCompanionArtifacts: readonly Readonly<{
    readonly kind: "CAPTION_WEBVTT_SIDECAR";
    readonly expectedOutputSlotRef: string;
    readonly exactOrderedCaptionSourceVersionRefs: readonly RecorderRenderSourceVersionRef[];
    readonly timingBinding: Readonly<{
      readonly schemaId: "media.recorder.caption-timing-binding.v1";
      readonly planDigest: string;
      readonly comparisonRule: string;
    }>;
  }>[];
  readonly immutableInputFingerprint: string;
  readonly effectDigest: string;
  readonly summary: Readonly<{
    readonly timelineRef: Readonly<{
      readonly tenantId: string; readonly projectId: string; readonly timelineId: string;
      readonly semanticVersionId: string;
    }>;
    readonly sourceSnapshotDigest: string;
    readonly sourceCount: number;
    readonly durationFrames: number;
    readonly frameRateNumerator: 25;
    readonly frameRateDenominator: 1;
    readonly captionCompanionRequired: boolean;
  }>;
}

/** Confirmation is a deliberate UI action over the exact digest shown with the preparation summary. */
export interface FinalRenderUserConfirmation {
  readonly confirmed: true;
  readonly effectDigest: string;
}

export interface CanonicalFinalRenderJobSubmitRequest {
  readonly operationRef: "media.operation.job.submit.v1";
  readonly operationVersion: 1;
  readonly capabilityRef: "media.job.submit";
  readonly targetOperationRef: "media.operation.action.submit-render";
  readonly targetOperationVersion: 1;
  readonly directRequestFields: Readonly<{
    readonly exactTargetRefs: readonly [{
      readonly objectType: "media.domain.resolved-plan";
      readonly identity: Readonly<{ readonly tenantId: string; readonly planId: string }>;
      readonly exactVersion: Readonly<{ readonly planId: string; readonly fingerprint: string }>;
    }];
    readonly admittedOperationRef: "media.operation.action.submit-render";
    readonly explicitConfirmation: RecorderRenderExplicitConfirmation;
    readonly sourceSnapshot: RecorderRenderSourceSnapshot;
    readonly renderProfileRef: string;
    readonly destinationOptions: readonly [];
  }>;
  readonly parameters: Readonly<Record<string, never>>;
  readonly requestId: string;
  /** submit-render binds exact sources through sourceSnapshot; its generic typedInputs field stays empty. */
  readonly typedInputs: readonly [];
  readonly profile: RecorderRenderProfileIdentity;
  readonly fallbackPolicy: Readonly<{ readonly mode: "DENY"; readonly alternatives: readonly [] }>;
  readonly deadline: Readonly<{ readonly maximumDurationMs: number }>;
  readonly resourceBudget: FinalRenderJobSubmissionInput["resourceBudget"];
  readonly purpose: string;
  readonly purposeRef: string;
}

export interface CanonicalFinalRenderJobSubmitPort {
  /** The host binds this to the existing POST /api/v2/jobs job.submit.v1 adapter. */
  submitJob(request: CanonicalFinalRenderJobSubmitRequest, signal?: AbortSignal): Promise<unknown>;
}

export interface FinalRenderJobAdmissionReceipt {
  readonly operationRef: "media.operation.action.submit-render";
  readonly operationVersion: 1;
  readonly outcome: "REQUEST_ACKNOWLEDGED";
  readonly requestId: string;
  /** Server-computed canonical fingerprint; never included in the submit request. */
  readonly requestFingerprint: string;
  readonly logicalJobId: string;
  readonly canonicalStatus: "QUEUED";
  readonly sourceSnapshotDigest: string;
  readonly renderProfileRef: string;
  readonly renderProfileVersionRef: string;
  readonly durableAdmissionReceipt: unknown;
}

export type FinalRenderJobSubmissionResult =
  | FinalRenderJobAdmissionReceipt
  | {
    readonly outcome: "NOT_ADMITTED";
    readonly requestId: string;
    readonly requestFingerprint?: string;
    readonly reason: string;
  }
  | {
    readonly outcome: "OUTCOME_UNKNOWN";
    readonly requestId: string;
    readonly submission: CanonicalFinalRenderJobSubmitRequest;
    readonly requestFingerprint?: string;
    readonly reason: string;
    readonly automaticRetryAllowed: false;
  };

const RENDER_JOB_SUBMIT_OPERATION = "media.operation.job.submit.v1" as const;
const RENDER_JOB_SUBMIT_CAPABILITY = "media.job.submit" as const;
const RENDER_ACTION_OPERATION = "media.operation.action.submit-render" as const;
const RESOLVED_PLAN_OBJECT = "media.domain.resolved-plan" as const;
const ARTIFACT_VERSION_OBJECT = "media.domain.artifact-version" as const;
const RENDER_JOB_REQUEST_ID = /^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$/u;
const RENDER_JOB_OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const RENDER_JOB_VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const RENDER_JOB_SHA256 = /^sha256:[a-f0-9]{64}$/u;

function renderJobRecord(
  value: unknown,
  field: string,
  requiredKeys: readonly string[],
  optionalKeys: readonly string[] = [],
): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} must be an object`);
  }
  let keys: string[];
  try {
    keys = Object.keys(value);
  } catch {
    throw new ScenarioError("INVALID_SCENARIO", `${field} must be a readable object`);
  }
  const allowedKeys = [...requiredKeys, ...optionalKeys];
  if (requiredKeys.some((key) => !keys.includes(key)) || keys.some((key) => !allowedKeys.includes(key))) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} contains fields outside the canonical contract`);
  }
  return value as Record<string, unknown>;
}

function renderJobText(value: unknown, field: string, maxLength: number, pattern?: RegExp): string {
  if (typeof value !== "string" || value.length < 1 || value.length > maxLength
    || value !== value.trim() || (pattern && !pattern.test(value))) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} is invalid or outside its canonical bounds`);
  }
  return value;
}

function renderJobDigest(value: unknown, field: string): string {
  const digest = renderJobText(value, field, 71);
  if (!RENDER_JOB_SHA256.test(digest)) {
    throw new ScenarioError("INVALID_SCENARIO", `${field} must be a sha256-prefixed digest`);
  }
  return digest;
}

/** Build the exact current job.submit.v1 wire projection without generating request identity. */
export function createFinalRenderJobSubmission(
  input: FinalRenderJobSubmissionInput,
): CanonicalFinalRenderJobSubmitRequest {
  const requestId = renderJobText(input?.requestId, "requestId", 128, RENDER_JOB_REQUEST_ID);
  const context = renderJobRecord(input.authenticatedContext, "authenticatedContext", ["tenantId", "principalId"]);
  const tenantId = renderJobText(context.tenantId, "authenticatedContext.tenantId", 128, RENDER_JOB_OPAQUE_ID);
  renderJobText(context.principalId, "authenticatedContext.principalId", 128, RENDER_JOB_OPAQUE_ID);

  const plan = renderJobRecord(input.resolvedPlan, "resolvedPlan", ["planId", "fingerprint"]);
  const planId = renderJobText(plan.planId, "resolvedPlan.planId", 128, RENDER_JOB_OPAQUE_ID);
  const planFingerprint = renderJobDigest(plan.fingerprint, "resolvedPlan.fingerprint");
  const identity = Object.freeze({ tenantId, planId });
  const exactTargetRefs = Object.freeze([Object.freeze({
    objectType: RESOLVED_PLAN_OBJECT,
    identity,
    exactVersion: Object.freeze({ planId, fingerprint: planFingerprint }),
  })] as const);

  const confirmation = renderJobRecord(input.explicitConfirmation, "explicitConfirmation",
    ["confirmed", "targetRef", "effectDigest"]);
  if (confirmation.confirmed !== true) {
    throw new ScenarioError("INVALID_SCENARIO", "explicitConfirmation.confirmed must be true");
  }
  const confirmationTarget = renderJobRecord(confirmation.targetRef, "explicitConfirmation.targetRef",
    ["objectType", "identity"]);
  const confirmationIdentity = renderJobRecord(confirmationTarget.identity,
    "explicitConfirmation.targetRef.identity", ["tenantId", "planId"]);
  const confirmedTenant = renderJobText(confirmationIdentity.tenantId,
    "explicitConfirmation.targetRef.identity.tenantId", 128, RENDER_JOB_OPAQUE_ID);
  const confirmedPlanId = renderJobText(confirmationIdentity.planId,
    "explicitConfirmation.targetRef.identity.planId", 128, RENDER_JOB_OPAQUE_ID);
  if (confirmationTarget.objectType !== RESOLVED_PLAN_OBJECT
    || confirmedTenant !== tenantId || confirmedPlanId !== planId) {
    throw new ScenarioError("INVALID_SCENARIO", "explicit confirmation must target the exact resolved plan identity");
  }
  const explicitConfirmation: RecorderRenderExplicitConfirmation = Object.freeze({
    confirmed: true,
    targetRef: Object.freeze({ objectType: RESOLVED_PLAN_OBJECT, identity }),
    effectDigest: renderJobDigest(confirmation.effectDigest, "explicitConfirmation.effectDigest"),
  });

  const source = renderJobRecord(input.sourceSnapshot, "sourceSnapshot",
    input.sourceSnapshot?.projectBacked === true
      ? ["snapshotId", "artifactVersionRefs", "snapshotDigest", "projectBacked", "projectRevisionRef"]
      : ["snapshotId", "artifactVersionRefs", "snapshotDigest", "projectBacked"]);
  const snapshotId = renderJobText(source.snapshotId, "sourceSnapshot.snapshotId", 256,
    /^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$/u);
  const sourceDigest = renderJobDigest(source.snapshotDigest, "sourceSnapshot.snapshotDigest");
  if (typeof source.projectBacked !== "boolean") {
    throw new ScenarioError("INVALID_SCENARIO", "sourceSnapshot.projectBacked must be a boolean");
  }
  if (!Array.isArray(source.artifactVersionRefs) || source.artifactVersionRefs.length === 0) {
    throw new ScenarioError("INVALID_SCENARIO", "sourceSnapshot.artifactVersionRefs must be a non-empty ordered array");
  }
  const artifactVersionRefs = Object.freeze(source.artifactVersionRefs.map((rawReference, index) => {
    const reference = renderJobRecord(rawReference, `sourceSnapshot.artifactVersionRefs[${index}]`,
      ["objectType", "identity"]);
    if (reference.objectType !== ARTIFACT_VERSION_OBJECT) {
      throw new ScenarioError("INVALID_SCENARIO", `sourceSnapshot.artifactVersionRefs[${index}].objectType is invalid`);
    }
    const refIdentity = renderJobRecord(reference.identity,
      `sourceSnapshot.artifactVersionRefs[${index}].identity`, ["tenantId", "artifactId", "versionId"]);
    const sourceTenant = renderJobText(refIdentity.tenantId,
      `sourceSnapshot.artifactVersionRefs[${index}].identity.tenantId`, 128, RENDER_JOB_OPAQUE_ID);
    if (sourceTenant !== tenantId) {
      throw new ScenarioError("INVALID_SCENARIO", "all source artifact versions must match the authenticated tenant");
    }
    return Object.freeze({
      objectType: ARTIFACT_VERSION_OBJECT,
      identity: Object.freeze({
        tenantId,
        artifactId: renderJobText(refIdentity.artifactId,
          `sourceSnapshot.artifactVersionRefs[${index}].identity.artifactId`, 128, RENDER_JOB_OPAQUE_ID),
        versionId: renderJobText(refIdentity.versionId,
          `sourceSnapshot.artifactVersionRefs[${index}].identity.versionId`, 128, RENDER_JOB_VERSION_ID),
      }),
    });
  }));
  const projectBacked = source.projectBacked;
  let projectRevisionRef: RecorderRenderSourceSnapshot["projectRevisionRef"];
  if (projectBacked) {
    const revisionReference = renderJobRecord(source.projectRevisionRef,
      "sourceSnapshot.projectRevisionRef", ["objectType", "identity"]);
    if (revisionReference.objectType !== "media.domain.project-revision") {
      throw new ScenarioError("INVALID_SCENARIO", "sourceSnapshot.projectRevisionRef.objectType is invalid");
    }
    const revisionIdentity = renderJobRecord(revisionReference.identity,
      "sourceSnapshot.projectRevisionRef.identity", ["tenantId", "projectId", "revisionId"]);
    const revisionTenantId = renderJobText(revisionIdentity.tenantId,
      "sourceSnapshot.projectRevisionRef.identity.tenantId", 128, RENDER_JOB_OPAQUE_ID);
    if (revisionTenantId !== tenantId) {
      throw new ScenarioError("INVALID_SCENARIO", "project revision tenant must match the authenticated tenant");
    }
    projectRevisionRef = Object.freeze({
      objectType: "media.domain.project-revision",
      identity: Object.freeze({
        tenantId: revisionTenantId,
        projectId: renderJobText(revisionIdentity.projectId,
          "sourceSnapshot.projectRevisionRef.identity.projectId", 128, RENDER_JOB_OPAQUE_ID),
        revisionId: renderJobText(revisionIdentity.revisionId,
          "sourceSnapshot.projectRevisionRef.identity.revisionId", 128, RENDER_JOB_OPAQUE_ID),
      }),
    });
  } else if (Object.hasOwn(source, "projectRevisionRef")) {
    throw new ScenarioError("INVALID_SCENARIO", "unbacked source snapshots must omit projectRevisionRef");
  }
  const sourceSnapshot: RecorderRenderSourceSnapshot = Object.freeze({
    snapshotId,
    artifactVersionRefs,
    snapshotDigest: sourceDigest,
    projectBacked,
    ...(projectRevisionRef === undefined ? {} : { projectRevisionRef }),
  });

  const profileRecord = renderJobRecord(input.profile, "profile",
    ["profileRef", "profileVersion", "profileVersionRef", "configurationDigest"]);
  const profile: RecorderRenderProfileIdentity = Object.freeze({
    profileRef: renderJobText(profileRecord.profileRef, "profile.profileRef", 384),
    profileVersion: renderJobText(profileRecord.profileVersion, "profile.profileVersion", 128),
    profileVersionRef: renderJobText(profileRecord.profileVersionRef, "profile.profileVersionRef", 384),
    configurationDigest: renderJobDigest(profileRecord.configurationDigest, "profile.configurationDigest"),
  });

  const deadlineRecord = renderJobRecord(input.deadline, "deadline", ["maximumDurationMs"]);
  const deadline = Object.freeze({ maximumDurationMs: deadlineRecord.maximumDurationMs as number });

  const budgetRecord = renderJobRecord(input.resourceBudget, "resourceBudget",
    ["maximumInputBytes", "maximumOutputBytes", "maximumAttempts", "maximumCostUnits"]);
  const resourceBudget = Object.freeze({
    maximumInputBytes: budgetRecord.maximumInputBytes as number,
    maximumOutputBytes: budgetRecord.maximumOutputBytes as number,
    maximumAttempts: budgetRecord.maximumAttempts as number,
    maximumCostUnits: budgetRecord.maximumCostUnits as number,
  });
  const purpose = input.purpose;
  const purposeRef = input.purposeRef;
  const destinationOptions = Object.freeze([]) as readonly [];
  const submission: CanonicalFinalRenderJobSubmitRequest = {
    operationRef: RENDER_JOB_SUBMIT_OPERATION,
    operationVersion: 1,
    capabilityRef: RENDER_JOB_SUBMIT_CAPABILITY,
    targetOperationRef: RENDER_ACTION_OPERATION,
    targetOperationVersion: 1,
    directRequestFields: Object.freeze({
      exactTargetRefs,
      admittedOperationRef: RENDER_ACTION_OPERATION,
      explicitConfirmation,
      sourceSnapshot,
      renderProfileRef: profile.profileRef,
      destinationOptions,
    }),
    parameters: Object.freeze({}),
    requestId,
    typedInputs: Object.freeze([]) as readonly [],
    profile,
    fallbackPolicy: Object.freeze({ mode: "DENY" as const, alternatives: Object.freeze([]) as readonly [] }),
    deadline,
    resourceBudget,
    purpose,
    purposeRef,
  };
  return freezeRenderValue(submission);
}

/**
 * Bind the user's explicit confirmation to the exact owner-provided J18 preparation.
 * This method never derives a fingerprint or effect digest; both remain host-owned.
 */
export function finalRenderSubmissionInputFromPreparation(
  preparation: PreparedJ18FinalRenderJob,
  confirmation: FinalRenderUserConfirmation,
): FinalRenderJobSubmissionInput {
  const prepared = renderJobRecord(preparation, "J18 render preparation", [
    "schemaVersion", "authenticatedContext", "projectRevisionRef", "requestId", "resolvedPlan",
    "sourceSnapshot", "profile", "deadline", "resourceBudget", "purpose", "purposeRef",
    "requiredCompanionArtifacts", "immutableInputFingerprint", "effectDigest", "summary",
  ]);
  const effectDigest = renderJobDigest(prepared.effectDigest, "J18 render preparation.effectDigest");
  renderJobDigest(prepared.immutableInputFingerprint,
    "J18 render preparation.immutableInputFingerprint");
  const confirmationRecord = renderJobRecord(confirmation, "user confirmation", ["confirmed", "effectDigest"]);
  if ((prepared.schemaVersion !== "media.canonical-render-preparation.j18.v1"
    && prepared.schemaVersion !== "media.canonical-render-preparation.j18-generated.v1")
    || confirmationRecord.confirmed !== true
    || renderJobDigest(confirmationRecord.effectDigest, "user confirmation.effectDigest") !== effectDigest) {
    throw new ScenarioError("INVALID_SCENARIO",
      "J18 render submission requires explicit confirmation of the exact prepared effect digest");
  }
  const summary = renderJobRecord(prepared.summary, "J18 render preparation.summary", [
    "timelineRef", "sourceSnapshotDigest", "sourceCount", "durationFrames", "frameRateNumerator",
    "frameRateDenominator", "captionCompanionRequired",
  ]);
  const companions = prepared.requiredCompanionArtifacts;
  if (!Array.isArray(companions)
    || (summary.captionCompanionRequired !== (companions.length === 1))
    || (companions.length > 1)) {
    throw new ScenarioError("INVALID_SCENARIO",
      "J18 render preparation caption requirement does not match its exact required companion set");
  }
  let captionSourceIndex = 0;
  for (const [index, rawCompanion] of companions.entries()) {
    const companion = renderJobRecord(rawCompanion,
      `J18 render preparation.requiredCompanionArtifacts[${index}]`, [
        "kind", "expectedOutputSlotRef", "exactOrderedCaptionSourceVersionRefs", "timingBinding",
      ]);
    if (companion.kind !== "CAPTION_WEBVTT_SIDECAR" || !Array.isArray(companion.exactOrderedCaptionSourceVersionRefs)
      || companion.exactOrderedCaptionSourceVersionRefs.length === 0) {
      throw new ScenarioError("INVALID_SCENARIO", "J18 render preparation caption companion is malformed");
    }
    renderJobText(companion.expectedOutputSlotRef as string, "caption companion.expectedOutputSlotRef", 128);
    for (const [sourceIndex, rawReference] of companion.exactOrderedCaptionSourceVersionRefs.entries()) {
      const reference = renderJobRecord(rawReference,
        `caption companion.exactOrderedCaptionSourceVersionRefs[${sourceIndex}]`, ["objectType", "identity"]);
      const identity = renderJobRecord(reference.identity,
        `caption companion.exactOrderedCaptionSourceVersionRefs[${sourceIndex}].identity`,
        ["tenantId", "artifactId", "versionId"]);
      if (reference.objectType !== ARTIFACT_VERSION_OBJECT
        || identity.tenantId !== preparation.authenticatedContext.tenantId) {
        throw new ScenarioError("INVALID_SCENARIO", "caption companion source is outside the exact render tenant");
      }
      renderJobText(identity.artifactId as string, "caption companion source.artifactId", 128, RENDER_JOB_OPAQUE_ID);
      renderJobText(identity.versionId as string, "caption companion source.versionId", 128, RENDER_JOB_VERSION_ID);
      const sources = preparation.sourceSnapshot?.artifactVersionRefs;
      if (!Array.isArray(sources)) throw new ScenarioError("INVALID_SCENARIO", "caption companion source snapshot is unavailable");
      let found = false;
      while (captionSourceIndex < sources.length) {
        const candidate = sources[captionSourceIndex++]!;
        if (candidate.objectType === ARTIFACT_VERSION_OBJECT && candidate.identity.tenantId === identity.tenantId
          && candidate.identity.artifactId === identity.artifactId && candidate.identity.versionId === identity.versionId) {
          found = true;
          break;
        }
      }
      if (!found) {
        throw new ScenarioError("INVALID_SCENARIO", "caption companion sources must preserve exact snapshot order and occurrences");
      }
    }
    const timingBinding = renderJobRecord(companion.timingBinding,
      `caption companion.timingBinding`, ["schemaId", "planDigest", "comparisonRule"]);
    if (timingBinding.schemaId !== "media.recorder.caption-timing-binding.v1") {
      throw new ScenarioError("INVALID_SCENARIO", "caption companion timing binding schema is invalid");
    }
    renderJobDigest(timingBinding.planDigest, "caption companion.timingBinding.planDigest");
    renderJobText(timingBinding.comparisonRule as string, "caption companion.timingBinding.comparisonRule", 512);
  }

  const expectedProfile = prepared.schemaVersion === "media.canonical-render-preparation.j18-generated.v1"
    ? "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25"
    : "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
  if ((prepared.profile as RecorderRenderProfileIdentity)?.profileRef !== expectedProfile) {
    throw new ScenarioError("INVALID_SCENARIO", "J18 preparation profile does not match its scenario");
  }

  const context = renderJobRecord(prepared.authenticatedContext,
    "J18 render preparation.authenticatedContext", ["tenantId", "principalId"]);
  const plan = renderJobRecord(prepared.resolvedPlan, "J18 render preparation.resolvedPlan", ["planId", "fingerprint"]);
  const tenantId = renderJobText(context.tenantId, "authenticatedContext.tenantId", 128, RENDER_JOB_OPAQUE_ID);
  const planId = renderJobText(plan.planId, "resolvedPlan.planId", 128, RENDER_JOB_OPAQUE_ID);
  const sourceSnapshot = prepared.sourceSnapshot as RecorderRenderSourceSnapshot;
  if (summary.sourceSnapshotDigest !== sourceSnapshot?.snapshotDigest
    || !Number.isSafeInteger(summary.sourceCount)
    || summary.sourceCount !== sourceSnapshot?.artifactVersionRefs?.length
    || summary.frameRateNumerator !== 25 || summary.frameRateDenominator !== 1
    || summary.captionCompanionRequired !== (companions.length === 1)) {
    throw new ScenarioError("INVALID_SCENARIO", "J18 render preparation summary does not match its exact plan snapshot");
  }
  const projectRevision = renderJobRecord(prepared.projectRevisionRef,
    "J18 render preparation.projectRevisionRef", ["tenantId", "projectId", "revisionId"]);
  const projectIdentity = renderJobRecord(sourceSnapshot.projectRevisionRef?.identity,
    "J18 render preparation.sourceSnapshot.projectRevisionRef.identity", ["tenantId", "projectId", "revisionId"]);
  if (projectRevision.tenantId !== projectIdentity.tenantId || projectRevision.projectId !== projectIdentity.projectId
    || projectRevision.revisionId !== projectIdentity.revisionId) {
    throw new ScenarioError("INVALID_SCENARIO", "J18 render preparation source snapshot is for a different project revision");
  }
  const timelineRef = renderJobRecord(summary.timelineRef, "J18 render preparation.summary.timelineRef",
    ["tenantId", "projectId", "timelineId", "semanticVersionId"]);
  if (timelineRef.tenantId !== projectRevision.tenantId || timelineRef.projectId !== projectRevision.projectId) {
    throw new ScenarioError("INVALID_SCENARIO", "J18 render preparation timeline is outside its exact project revision");
  }
  const input: FinalRenderJobSubmissionInput = {
    requestId: renderJobText(prepared.requestId as string, "J18 render preparation.requestId", 128, RENDER_JOB_REQUEST_ID),
    authenticatedContext: context as unknown as RecorderRenderAuthenticatedContext,
    resolvedPlan: { planId, fingerprint: renderJobDigest(plan.fingerprint, "resolvedPlan.fingerprint") },
    explicitConfirmation: {
      confirmed: true,
      targetRef: { objectType: RESOLVED_PLAN_OBJECT, identity: { tenantId, planId } },
      effectDigest,
    },
    sourceSnapshot,
    profile: prepared.profile as RecorderRenderProfileIdentity,
    deadline: prepared.deadline as FinalRenderJobSubmissionInput["deadline"],
    resourceBudget: prepared.resourceBudget as FinalRenderJobSubmissionInput["resourceBudget"],
    purpose: prepared.purpose as string,
    purposeRef: prepared.purposeRef as string,
  };
  // Validate the precise request shape and profile/source joins before the client dispatches it.
  createFinalRenderJobSubmission(input);
  return freezeRenderValue(input);
}

function renderJobDateTime(value: unknown, field: string): string {
  const dateTime = renderJobText(value, field, 64,
    /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/u);
  if (!Number.isFinite(Date.parse(dateTime))) {
    throw new TypeError(`${field} must be a valid RFC 3339 date-time.`);
  }
  return dateTime;
}

function unknownRenderJobSubmission(
  submission: CanonicalFinalRenderJobSubmitRequest,
  reason: string,
  requestFingerprint?: string,
): FinalRenderJobSubmissionResult {
  return {
    outcome: "OUTCOME_UNKNOWN",
    requestId: submission.requestId,
    submission,
    ...(requestFingerprint === undefined ? {} : { requestFingerprint }),
    reason,
    automaticRetryAllowed: false,
  };
}

function parseCanonicalRenderJobSubmitResponse(
  value: unknown,
  submission: CanonicalFinalRenderJobSubmitRequest,
): FinalRenderJobSubmissionResult {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new TypeError("Canonical job.submit.v1 response must be an object.");
  }
  const rawOutcome = (value as Record<string, unknown>).outcome;
  const fields = submission.directRequestFields;
  if (rawOutcome === "REQUEST_ACKNOWLEDGED") {
    const admission = renderJobRecord(value, "submit-render admission ACK", [
      "operationRef", "operationVersion", "outcome", "requestId", "requestFingerprint", "logicalJobId",
      "canonicalStatus", "sourceSnapshotDigest", "renderProfileRef", "renderProfileVersionRef",
      "durableAdmissionReceipt",
    ]);
    const fingerprint = renderJobDigest(admission.requestFingerprint,
      "submit-render admission ACK.requestFingerprint");
    const durableReceipt = renderJobRecord(admission.durableAdmissionReceipt,
      "submit-render admission ACK.durableAdmissionReceipt", [
        "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint", "jobId",
        "canonicalStatus", "observationLocation", "replayDisposition", "acceptedAt",
      ]);
    const durableFingerprint = renderJobDigest(durableReceipt.requestFingerprint,
      "durableAdmissionReceipt.requestFingerprint");
    const jobId = renderJobText(admission.logicalJobId, "submit-render admission ACK.logicalJobId",
      128, RENDER_JOB_OPAQUE_ID);
    const receiptJobId = renderJobText(durableReceipt.jobId, "durableAdmissionReceipt.jobId",
      128, RENDER_JOB_OPAQUE_ID);
    const observation = renderJobRecord(durableReceipt.observationLocation,
      "durableAdmissionReceipt.observationLocation",
      ["operationRef", "jobId", "observedAt"]);
    const snapshotDigest = renderJobDigest(admission.sourceSnapshotDigest,
      "submit-render admission ACK.sourceSnapshotDigest");
    const renderProfileRef = renderJobText(admission.renderProfileRef,
      "submit-render admission ACK.renderProfileRef", 384);
    const renderProfileVersionRef = renderJobText(admission.renderProfileVersionRef,
      "submit-render admission ACK.renderProfileVersionRef", 384);
    if (admission.operationRef !== RENDER_ACTION_OPERATION || admission.operationVersion !== 1
      || admission.outcome !== "REQUEST_ACKNOWLEDGED" || admission.requestId !== submission.requestId
      || admission.canonicalStatus !== "QUEUED"
      || snapshotDigest !== fields.sourceSnapshot.snapshotDigest
      || renderProfileRef !== fields.renderProfileRef
      || renderProfileVersionRef !== submission.profile.profileVersionRef
      || durableReceipt.outcome !== "REQUEST_ACKNOWLEDGED"
      || durableReceipt.operationRef !== RENDER_JOB_SUBMIT_OPERATION || durableReceipt.operationVersion !== 1
      || durableReceipt.requestId !== submission.requestId || durableFingerprint !== fingerprint
      || durableReceipt.canonicalStatus !== "QUEUED" || receiptJobId !== jobId
      || (durableReceipt.replayDisposition !== "NEW_LOGICAL_REQUEST"
        && durableReceipt.replayDisposition !== "SAME_REQUEST_REPLAY")
      || observation.operationRef !== "media.operation-slice.inspect-job" || observation.jobId !== jobId) {
      throw new TypeError("Canonical submit-render admission does not match its durable job receipt or request.");
    }
    renderJobDateTime(observation.observedAt, "durableAdmissionReceipt.observationLocation.observedAt");
    renderJobDateTime(durableReceipt.acceptedAt, "durableAdmissionReceipt.acceptedAt");
    return freezeRenderValue({
      operationRef: RENDER_ACTION_OPERATION,
      operationVersion: 1,
      outcome: "REQUEST_ACKNOWLEDGED",
      requestId: submission.requestId,
      requestFingerprint: fingerprint,
      logicalJobId: jobId,
      canonicalStatus: "QUEUED",
      sourceSnapshotDigest: snapshotDigest,
      renderProfileRef,
      renderProfileVersionRef,
      durableAdmissionReceipt: JSON.parse(JSON.stringify(durableReceipt)) as unknown,
    });
  }
  if (rawOutcome === "UNKNOWN_OUTCOME") {
    const receipt = renderJobRecord(value, "job.submit.v1 UNKNOWN_OUTCOME", [
      "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint", "observedAt",
      "uncertaintyReason",
    ]);
    const fingerprint = renderJobDigest(receipt.requestFingerprint, "job.submit.v1 UNKNOWN_OUTCOME.requestFingerprint");
    if (receipt.outcome !== "UNKNOWN_OUTCOME" || receipt.operationRef !== RENDER_JOB_SUBMIT_OPERATION
      || receipt.operationVersion !== 1 || receipt.requestId !== submission.requestId) {
      throw new TypeError("Canonical job.submit.v1 UNKNOWN_OUTCOME does not match the submitted request identity.");
    }
    renderJobDateTime(receipt.observedAt, "job.submit.v1 UNKNOWN_OUTCOME.observedAt");
    return unknownRenderJobSubmission(submission,
      renderJobText(receipt.uncertaintyReason, "job.submit.v1 UNKNOWN_OUTCOME.uncertaintyReason", 256), fingerprint);
  }
  if (rawOutcome === "REJECTED") {
    const receipt = renderJobRecord(value, "job.submit.v1 REJECTED", [
      "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint", "observedAt", "error",
    ]);
    const fingerprint = renderJobDigest(receipt.requestFingerprint, "job.submit.v1 REJECTED.requestFingerprint");
    if (receipt.outcome !== "REJECTED" || receipt.operationRef !== RENDER_JOB_SUBMIT_OPERATION
      || receipt.operationVersion !== 1 || receipt.requestId !== submission.requestId) {
      throw new TypeError("Canonical job.submit.v1 REJECTED response does not match the submitted request identity.");
    }
    renderJobDateTime(receipt.observedAt, "job.submit.v1 REJECTED.observedAt");
    const error = renderJobRecord(receipt.error, "job.submit.v1 REJECTED.error", ["code"], ["message"]);
    const code = renderJobText(error.code, "job.submit.v1 REJECTED.error.code", 128);
    const message = error.message === undefined ? "" : renderJobText(error.message, "job.submit.v1 REJECTED.error.message", 512);
    return {
      outcome: "NOT_ADMITTED",
      requestId: submission.requestId,
      requestFingerprint: fingerprint,
      reason: message ? `${code}: ${message}` : code,
    };
  }
  throw new TypeError("Canonical job.submit.v1 response outcome is not recognized.");
}

/** Submit the existing canonical render job once; execution and outputs are separate observations. */
export async function submitFinalRenderJob(
  input: FinalRenderJobSubmissionInput,
  submitter: CanonicalFinalRenderJobSubmitPort | undefined,
  signal?: AbortSignal,
): Promise<FinalRenderJobSubmissionResult> {
  const submission = createFinalRenderJobSubmission(input);
  if (signal?.aborted) {
    return { outcome: "NOT_ADMITTED", requestId: submission.requestId, reason: "submission was cancelled before dispatch" };
  }
  if (!submitter) {
    return { outcome: "NOT_ADMITTED", requestId: submission.requestId, reason: "canonical job.submit.v1 transport is unavailable" };
  }
  try {
    return parseCanonicalRenderJobSubmitResponse(await submitter.submitJob(submission, signal), submission);
  } catch (failure) {
    if (failure instanceof MediaOperationNotAdmittedError) {
      return { outcome: "NOT_ADMITTED", requestId: submission.requestId, reason: failure.message };
    }
    return unknownRenderJobSubmission(submission,
      "canonical job acceptance is unconfirmed; reconcile this exact request before any replay");
  }
}

/**
 * Observe an acknowledged render without dispatching any effects. An active,
 * unavailable or ambiguous observation can be read again using the same receipt.
 */
export async function readFinalRenderJobOutcome(
  admission: FinalRenderJobAdmissionReceipt,
  client: Pick<MediaCanonicalClient, "getFinalRenderJobReadback">,
  signal?: AbortSignal,
): Promise<CanonicalFinalRenderJobReadback> {
  const observation = await client.getFinalRenderJobReadback(
    admission.logicalJobId, admission.requestId, admission.requestFingerprint, signal,
  );
  if (observation.outcome === "OBSERVED"
    && (observation.recorderRenderResult || observation.j18MultitrackRenderResult)) {
    const result = observation.recorderRenderResult ?? observation.j18MultitrackRenderResult;
    if (result.sourceSnapshotDigest !== admission.sourceSnapshotDigest
      || result.renderProfileRef !== admission.renderProfileRef
      || result.renderProfileVersionRef.profileVersionRef !== admission.renderProfileVersionRef) {
      throw new TypeError("Published render result does not match the acknowledged source snapshot and profile.");
    }
  }
  return observation;
}

export interface RenderAdmissionDecision {
  readonly status: "ADMITTED" | "NOT_ADMITTED";
  /** Exact authority references returned by the trusted source/rights owner. */
  readonly decisionRefs: readonly string[];
}

/** Host authority is rechecked immediately before render effects. */
export interface FinalRenderAdmissionPort {
  admit(request: FinalRenderRequest): Promise<RenderAdmissionDecision>;
}

export interface RenderedContainer {
  readonly bytes: Uint8Array;
  readonly contentType: string;
  /** Facts observed by the host ffprobe/decode path, not request echoes. */
  readonly probe: {
    readonly container: string;
    readonly frameRate: RenderRational;
    readonly variableFrameRate: boolean;
    readonly timeBase: RenderRational;
    readonly durationTicks: number;
    readonly decodedFrameCount: number;
    readonly audioTrackCount: number;
    /** Source references verified in the muxed audio track inventory. */
    readonly narrationTrackRefs: readonly string[];
    /** Subtitle/caption tracks observed in the decoded container. */
    readonly captionTrackCount: number;
    readonly captionTimings: readonly RenderCaptionTiming[];
    /** Credit source references verified in the rendered closing sequence. */
    readonly creditRefsIncluded: readonly string[];
  };
}

/**
 * This port must be backed by the admitted host codec and decoder/probe. The
 * SDK intentionally ships no codec implementation, so absence is NOT_ADMITTED.
 */
export interface FinalRenderMuxAndProbePort {
  muxAndVerify(request: FinalRenderRequest, signal?: AbortSignal): Promise<RenderedContainer>;
}

export interface FinalRenderPublishResult {
  readonly outcome: "NOT_ADMITTED";
  readonly reason: string;
}

function freezeRenderValue<T>(value: T): T {
  if (value && typeof value === "object" && !Object.isFrozen(value)) {
    for (const nested of Object.values(value as Record<string, unknown>)) freezeRenderValue(nested);
    Object.freeze(value);
  }
  return value;
}


/**
 * @deprecated Direct client-side rendering and upload cannot establish the canonical job claim or terminal
 * result readback. This compatibility entry point fails closed until publication is driven by that host flow.
 */
export async function publishFinalRender(
  _request: FinalRenderRequest,
  _admission: FinalRenderAdmissionPort | undefined,
  _muxer: FinalRenderMuxAndProbePort | undefined,
  _artifactClient: MediaOperationClient | undefined,
  _signal?: AbortSignal,
): Promise<FinalRenderPublishResult> {
  return {
    outcome: "NOT_ADMITTED",
    reason: "direct publication is disabled; submit through the canonical render job and await its terminal result readback",
  };
}
