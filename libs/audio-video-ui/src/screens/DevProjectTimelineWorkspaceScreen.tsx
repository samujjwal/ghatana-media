import React from "react";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type {
  DevProjectSourceArtifact,
  DevProject,
  DevProjectRevision,
  DevRevisionRead,
  DevTimelineClip,
  DevTimelineEdit,
  DevTimelineSnapshot,
  MediaDevProjectTimelineClient,
} from "@audio-video/client/dev-project-timeline";
import { DevProjectOutputsPanel } from "./DevProjectOutputsPanel";
import { DevStoryboardPlanPanel } from "./DevStoryboardPlanPanel";
import type { DevProjectOutputsPort, DevStoryboardRenderPlan } from "./devProjectOutputs";
import { compareProjectRevisions, type ProjectRevisionComparison } from "./projectTimelineRevisionComparison";

/** Typed loopback development host boundary. */
export type DevProjectTimelineWorkspacePort = Pick<MediaDevProjectTimelineClient,
  "getProjectSourceArtifact" | "getProject" | "getRevision" | "createTimeline" | "editTimeline" | "restoreRevision">
  & Partial<Pick<MediaDevProjectTimelineClient,
    "readTimelineCreateReceipt" | "readEditReceipt" | "saveStoryboardPlan" | "resolveStoryboardSceneGraphs">>;

export interface DevProjectTimelineWorkspaceScreenProps {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  /** Verified host identity; enables same-identity HMR state preservation without crossing principals. */
  readonly principalId?: string;
  /** Reports an exact server-observed head so the authenticated host can bind adjacent review UI to it. */
  readonly onRevisionObserved?: (project: DevProject, revision: DevProjectRevision) => void;
  /** Optional host-specific clarification of authentication and workspace-authority checks. */
  readonly scopeNotice?: string;
  /** Optional DEV_ONLY render/review host. Absent means render and review are shown as unavailable. */
  readonly outputs?: DevProjectOutputsPort;
  readonly newRequestId?: () => string;
}

type PendingMutation =
  | { readonly kind: "timeline"; readonly timelineId: string; readonly baseRevisionId: string; readonly requestId: string }
  | { readonly kind: "edit"; readonly timelineId: string; readonly edit: DevTimelineEdit; readonly baseRevisionId: string; readonly requestId: string }
  | { readonly kind: "restore"; readonly targetRevisionId: string; readonly baseRevisionId: string; readonly requestId: string; readonly historyAction?: "undo" | "redo" };
type PendingOperation = PendingMutation | { readonly kind: "reopen"; readonly baseRevisionId: string }
  | { readonly kind: "timeline-unrecoverable"; readonly baseRevisionId: string };
type ViewState =
  | { readonly kind: "ready"; readonly project: DevProject; readonly revision: DevProjectRevision; readonly message: string }
  | { readonly kind: "busy"; readonly project: DevProject; readonly revision: DevProjectRevision; readonly message: string }
  | { readonly kind: "unknown"; readonly project: DevProject; readonly revision: DevProjectRevision; readonly pending: PendingOperation; readonly retryConfirmed: boolean; readonly message: string };
type ObservedRevision = { readonly scopeKey: string; readonly revision: DevProjectRevision };
type ObservedArtifact = { readonly scopeKey: string; readonly artifact: DevProjectSourceArtifact };
type ObservedStoryboardPlan = { readonly scopeKey: string; readonly revisionId: string; readonly plan: DevStoryboardRenderPlan };
const ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9._:\\x2d]{0,127}";
const ID = new RegExp(`^${ID_PATTERN}$`, "u");
const SHA256 = /^[0-9a-f]{64}$/u;
const isOpaqueArtifactVersionId = (value: string): boolean => ID.test(value)
  && !/^sha256:[0-9a-f]{64}$/u.test(value) && !/^[0-9a-f]{64}$/u.test(value);
const DECIMAL = /^(0|[1-9][0-9]*)$/u;
const MAX_INT64 = 9_223_372_036_854_775_807n;
const TIMELINE_CREATE_RECOVERY_PREFIX = "media.dev.timeline-create-recovery.v1:";
type TimelineCreateRecoveryScope = {
  readonly tenantId: string;
  readonly workspaceId: string;
  readonly ownerPrincipalId: string;
  readonly projectId: string;
  readonly principalId: string;
};
type TimelineCreateRecovery = {
  readonly version: 1;
  readonly scope: TimelineCreateRecoveryScope;
  readonly request: { readonly expectedHeadRevisionId: string; readonly timelineId: string; readonly requestId: string };
  readonly dispatchState: "MAY_HAVE_BEEN_SENT";
};
type TimelineCreateRecoveryRead =
  | { readonly kind: "none" }
  | { readonly kind: "pending"; readonly pending: Extract<PendingMutation, { readonly kind: "timeline" }> }
  | { readonly kind: "unrecoverable"; readonly message: string };
const recoveryScopeFor = (project: DevProject, principalId: string): TimelineCreateRecoveryScope => ({
  tenantId: project.tenantId,
  workspaceId: project.workspaceId,
  ownerPrincipalId: project.ownerPrincipalId,
  projectId: project.projectId,
  principalId,
});
const recoveryProjectKey = (scope: TimelineCreateRecoveryScope): string =>
  `${TIMELINE_CREATE_RECOVERY_PREFIX}${encodeURIComponent(JSON.stringify([
    scope.tenantId, scope.workspaceId, scope.ownerPrincipalId, scope.projectId,
  ]))}`;
const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);
const hasExactKeys = (value: Record<string, unknown>, keys: readonly string[]): boolean =>
  Object.keys(value).length === keys.length && keys.every((key) => Object.hasOwn(value, key));
const recoveryScopeIsValid = (value: unknown): value is TimelineCreateRecoveryScope =>
  isRecord(value) && hasExactKeys(value, ["tenantId", "workspaceId", "ownerPrincipalId", "projectId", "principalId"])
  && [value.tenantId, value.workspaceId, value.ownerPrincipalId, value.projectId, value.principalId]
    .every((part) => typeof part === "string" && ID.test(part));
const sameRecoveryScope = (left: TimelineCreateRecoveryScope, right: TimelineCreateRecoveryScope): boolean =>
  left.tenantId === right.tenantId && left.workspaceId === right.workspaceId
  && left.ownerPrincipalId === right.ownerPrincipalId && left.projectId === right.projectId
  && left.principalId === right.principalId;
const parseTimelineCreateRecovery = (value: unknown): TimelineCreateRecovery | null => {
  if (!isRecord(value) || !hasExactKeys(value, ["version", "scope", "request", "dispatchState"])
    || value.version !== 1 || value.dispatchState !== "MAY_HAVE_BEEN_SENT" || !recoveryScopeIsValid(value.scope)
    || !isRecord(value.request) || !hasExactKeys(value.request, ["expectedHeadRevisionId", "timelineId", "requestId"])
    || typeof value.request.expectedHeadRevisionId !== "string" || !ID.test(value.request.expectedHeadRevisionId)
    || typeof value.request.timelineId !== "string" || !ID.test(value.request.timelineId)
    || typeof value.request.requestId !== "string" || !ID.test(value.request.requestId)) return null;
  return value as unknown as TimelineCreateRecovery;
};
const recoveryIdentityIsValid = (project: DevProject, principalId: string | undefined): principalId is string =>
  Boolean(principalId && [project.tenantId, project.workspaceId, project.ownerPrincipalId, project.projectId, principalId]
    .every((part) => ID.test(part)));
const readTimelineCreateRecovery = (project: DevProject, principalId: string | undefined): TimelineCreateRecoveryRead => {
  if (!recoveryIdentityIsValid(project, principalId)) return { kind: "none" };
  let raw: string | null | undefined;
  try {
    raw = globalThis.window?.sessionStorage.getItem(recoveryProjectKey(recoveryScopeFor(project, principalId)));
  } catch {
    return { kind: "unrecoverable", message: "Saved timeline-create state could not be read. The previous request may be unresolved; no create or replay is allowed." };
  }
  if (raw === null || raw === undefined) return { kind: "none" };
  let persisted: unknown;
  try { persisted = JSON.parse(raw) as unknown; }
  catch { return { kind: "unrecoverable", message: "A saved timeline-create record is malformed. No create or replay is allowed until its exact outcome can be resolved." }; }
  const recovery = parseTimelineCreateRecovery(persisted);
  if (!recovery) return { kind: "unrecoverable", message: "A saved timeline-create record is malformed. No create or replay is allowed until its exact outcome can be resolved." };
  if (!sameRecoveryScope(recovery.scope, recoveryScopeFor(project, principalId))) {
    return { kind: "unrecoverable", message: "A saved timeline-create request belongs to a different verified principal or project scope. It is fenced from this context; no create or replay is allowed." };
  }
  return { kind: "pending", pending: {
    kind: "timeline", timelineId: recovery.request.timelineId,
    baseRevisionId: recovery.request.expectedHeadRevisionId, requestId: recovery.request.requestId,
  } };
};
const writeTimelineCreateRecovery = (project: DevProject, principalId: string | undefined,
  pending: Extract<PendingMutation, { readonly kind: "timeline" }>): boolean => {
  if (!recoveryIdentityIsValid(project, principalId)) return false;
  const scope = recoveryScopeFor(project, principalId);
  const recovery: TimelineCreateRecovery = {
    version: 1, scope,
    request: { expectedHeadRevisionId: pending.baseRevisionId, timelineId: pending.timelineId, requestId: pending.requestId },
    dispatchState: "MAY_HAVE_BEEN_SENT",
  };
  try {
    const storage = globalThis.window?.sessionStorage;
    if (!storage) return false;
    const key = recoveryProjectKey(scope);
    if (storage.getItem(key) !== null) return false;
    const serialized = JSON.stringify(recovery);
    storage.setItem(key, serialized);
    return storage.getItem(key) === serialized;
  } catch {
    return false;
  }
};
const clearTimelineCreateRecovery = (project: DevProject, principalId: string | undefined,
  pending: Extract<PendingMutation, { readonly kind: "timeline" }>): void => {
  if (!recoveryIdentityIsValid(project, principalId)) return;
  const scope = recoveryScopeFor(project, principalId);
  try {
    const storage = globalThis.window?.sessionStorage;
    if (!storage) return;
    const key = recoveryProjectKey(scope);
    const recovery = parseTimelineCreateRecovery(JSON.parse(storage.getItem(key) ?? "null") as unknown);
    if (recovery && sameRecoveryScope(recovery.scope, scope)
      && recovery.request.expectedHeadRevisionId === pending.baseRevisionId
      && recovery.request.timelineId === pending.timelineId
      && recovery.request.requestId === pending.requestId) storage.removeItem(key);
  } catch {
    // Keep unresolved recovery state fail-closed if storage cannot be read or cleared.
  }
};
let requestCounter = 0;
const defaultRequestId = (): string => {
  const random = typeof globalThis.crypto?.randomUUID === "function"
    ? globalThis.crypto.randomUUID()
    : `${Date.now().toString(36)}-${(requestCounter++).toString(36)}`;
  return `timeline-ui-${random}`;
};
const isCurrentHead = (project: DevProject, revision: DevProjectRevision): boolean =>
  project.projectId === revision.projectId && project.tenantId === revision.tenantId && project.headRevisionId === revision.revisionId;
const graphFor = (revision: DevProjectRevision, timelineId: string) =>
  revision.timelines.find((timeline) => timeline.graph.timelineId === timelineId)?.graph;
const stableJson = (value: unknown): string => JSON.stringify(value, (_key, nested: unknown) => {
  if (!nested || typeof nested !== "object" || Array.isArray(nested)) return nested;
  return Object.fromEntries(Object.entries(nested as Record<string, unknown>).sort(([a], [b]) => a.localeCompare(b)));
});
const sameGraph = (left: DevProjectRevision, right: DevProjectRevision): boolean =>
  stableJson(left.timelines.map((snapshot) => snapshot.graph)) === stableJson(right.timelines.map((snapshot) => snapshot.graph));
function timeOrder(left: DevTimelineClip["sourceIn"], right: DevTimelineClip["sourceIn"]): number {
  if (left.clock !== right.clock) throw new Error("Cannot compare different timeline clock domains.");
  const leftValue = BigInt(left.ticks) * BigInt(left.rateDenominator) * BigInt(right.rateNumerator);
  const rightValue = BigInt(right.ticks) * BigInt(right.rateDenominator) * BigInt(left.rateNumerator);
  return leftValue < rightValue ? -1 : leftValue > rightValue ? 1 : 0;
}
function sameClip(left: DevTimelineClip, right: DevTimelineClip): boolean {
  return left.clipId === right.clipId && left.sceneId === right.sceneId && left.trackId === right.trackId
    && left.source.artifactId === right.source.artifactId
    && left.source.artifactVersionId === right.source.artifactVersionId
    && timeOrder(left.sourceIn, right.sourceIn) === 0
    && timeOrder(left.sourceOut, right.sourceOut) === 0
    && timeOrder(left.storyStart, right.storyStart) === 0
    && timeOrder(left.storyDuration, right.storyDuration) === 0;
}
function int64(value: string, positive = false): boolean {
  if (!DECIMAL.test(value)) return false;
  const parsed = BigInt(value);
  return parsed <= MAX_INT64 && (!positive || parsed > 0n);
}
const clientKeys = new WeakMap<object, number>();
let nextClientKey = 1;
function clientKey(client: DevProjectTimelineWorkspacePort): number {
  let key = clientKeys.get(client as object);
  if (key === undefined) { key = nextClientKey++; clientKeys.set(client as object, key); }
  return key;
}

/** Reusable local workspace; its route and all host effects remain DEV_ONLY/NOT_ADMITTED. */
export function DevProjectTimelineWorkspaceScreen({ client, project, revision, principalId, onRevisionObserved, scopeNotice, outputs, newRequestId }: DevProjectTimelineWorkspaceScreenProps): React.ReactElement {
  const scopeKey = JSON.stringify([project.tenantId, project.workspaceId, project.ownerPrincipalId, project.projectId, principalId ?? null]);
  const key = principalId ? scopeKey : `${clientKey(client)}:${scopeKey}`;
  return <DevProjectTimelineWorkspaceInstance key={key} client={client} project={project} revision={revision} principalId={principalId} onRevisionObserved={onRevisionObserved} scopeNotice={scopeNotice} outputs={outputs} newRequestId={newRequestId} />;
}

function DevProjectTimelineWorkspaceInstance({ client, project, revision, principalId, onRevisionObserved, scopeNotice, outputs, newRequestId }: DevProjectTimelineWorkspaceScreenProps): React.ReactElement {
  const scopeKey = JSON.stringify([project.tenantId, project.workspaceId, project.ownerPrincipalId, project.projectId, principalId ?? null]);
  const [recoveryRead] = React.useState<TimelineCreateRecoveryRead>(() => readTimelineCreateRecovery(project, principalId));
  const initial: ViewState = recoveryRead.kind === "pending"
    ? { kind: "unknown", project, revision, pending: recoveryRead.pending, retryConfirmed: false,
      message: `OUTCOME_UNKNOWN: recovered timeline-create request ${recoveryRead.pending.requestId} for ${recoveryRead.pending.timelineId}. Read its exact receipt before taking another action.` }
    : recoveryRead.kind === "unrecoverable"
      ? { kind: "unknown", project, revision, pending: { kind: "timeline-unrecoverable", baseRevisionId: revision.revisionId }, retryConfirmed: false, message: recoveryRead.message }
      : isCurrentHead(project, revision)
        ? { kind: "ready", project, revision, message: recoveryIdentityIsValid(project, principalId)
          ? "Project head observed."
          : "Project head observed. Timeline creation requires a verified principal from the authenticated host." }
        : { kind: "unknown", project, revision, pending: { kind: "reopen", baseRevisionId: revision.revisionId }, retryConfirmed: false, message: "Project and revision identities do not match. Reopen the project head before editing." };
  const [record, setRecord] = React.useState<{ readonly scopeKey: string; readonly client: DevProjectTimelineWorkspacePort; readonly principalId?: string; readonly view: ViewState }>(
    { scopeKey, client, principalId, view: initial },
  );
  const sameAuthorizedScope = principalId
    ? record.principalId === principalId
    : record.client === client;
  const view = record.scopeKey === scopeKey && sameAuthorizedScope ? record.view : initial;
  const [observedRecord, setObservedRecord] = React.useState<ObservedRevision | null>(null);
  const observedRevision = observedRecord?.scopeKey === scopeKey ? observedRecord.revision : null;
  const [storyboardPlanRecord, setStoryboardPlanRecord] = React.useState<ObservedStoryboardPlan | null>(null);
  const storyboardPlan = storyboardPlanRecord?.scopeKey === scopeKey
    && storyboardPlanRecord.revisionId === view.revision.revisionId ? storyboardPlanRecord.plan : null;
  React.useEffect(() => {
    setStoryboardPlanRecord(null);
  }, [scopeKey, view.revision.revisionId]);
  const [undoTargets, setUndoTargets] = React.useState<readonly DevProjectRevision[]>([]);
  const [redoTargets, setRedoTargets] = React.useState<readonly DevProjectRevision[]>([]);
  const [timelineId, setTimelineId] = React.useState(recoveryRead.kind === "pending" ? recoveryRead.pending.timelineId : "");
  const [activeTimelineId, setActiveTimelineId] = React.useState<string | null>(revision.timelines[0]?.graph.timelineId ?? null);
  const [sceneId, setSceneId] = React.useState("");
  const [sceneOrder, setSceneOrder] = React.useState("0");
  const [trackId, setTrackId] = React.useState("");
  const [trackSceneId, setTrackSceneId] = React.useState("");
  const [trackKind, setTrackKind] = React.useState<"VIDEO" | "AUDIO" | "CAPTION" | "OVERLAY">("VIDEO");
  const [trackOrder, setTrackOrder] = React.useState("0");
  const [removeSceneId, setRemoveSceneId] = React.useState("");
  const [removeTrackId, setRemoveTrackId] = React.useState("");
  const [sourceArtifactLookupId, setSourceArtifactLookupId] = React.useState("");
  const [observedArtifactRecord, setObservedArtifactRecord] = React.useState<ObservedArtifact | null>(null);
  const observedArtifact = observedArtifactRecord?.scopeKey === scopeKey ? observedArtifactRecord.artifact : null;
  const [clipId, setClipId] = React.useState("");
  const [clipTrackId, setClipTrackId] = React.useState("");
  const [sourceInTicks, setSourceInTicks] = React.useState("0");
  const [sourceOutTicks, setSourceOutTicks] = React.useState("");
  const [sourceRateNumerator, setSourceRateNumerator] = React.useState("");
  const [sourceRateDenominator, setSourceRateDenominator] = React.useState("1");
  const [storyStartTicks, setStoryStartTicks] = React.useState("0");
  const [storyDurationTicks, setStoryDurationTicks] = React.useState("");
  const [storyRateNumerator, setStoryRateNumerator] = React.useState("");
  const [storyRateDenominator, setStoryRateDenominator] = React.useState("1");
  const [removeClipId, setRemoveClipId] = React.useState("");
  const [revisionId, setRevisionId] = React.useState("");
  const [readbackRecord, setReadbackRecord] = React.useState<ObservedRevision | null>(null);
  const [readbackKind, setReadbackKind] = React.useState<"revision" | "project-head">("revision");
  const [comparison, setComparison] = React.useState<ProjectRevisionComparison | null>(null);
  const readback = readbackRecord?.scopeKey === scopeKey ? readbackRecord.revision : null;
  const setReadback = (value: DevProjectRevision | null): void => {
    setReadbackRecord(value ? { scopeKey, revision: value } : null);
    setReadbackKind("revision");
  };
  const busy = view.kind === "busy";
  const locked = busy || view.kind === "unknown";
  const selectedTimelineId = activeTimelineId && graphFor(view.revision, activeTimelineId)
    ? activeTimelineId : view.revision.timelines[0]?.graph.timelineId ?? null;
  const graph = selectedTimelineId ? graphFor(view.revision, selectedTimelineId) : undefined;
  const selectedTimelineSnapshot: DevTimelineSnapshot | null = selectedTimelineId
    ? view.revision.timelines.find((item) => item.graph.timelineId === selectedTimelineId) ?? null : null;

  React.useEffect(() => {
    if (view.kind === "ready" && isCurrentHead(view.project, view.revision)) {
      onRevisionObserved?.(view.project, view.revision);
    }
  }, [view.kind, view.project, view.revision, onRevisionObserved]);

  React.useEffect(() => {
    setObservedRecord(null);
    setComparison(null);
    setReadback(null);
    setRevisionId("");
    if (recoveryRead.kind !== "pending") setTimelineId("");
    setActiveTimelineId(revision.timelines[0]?.graph.timelineId ?? null);
    setSceneId(""); setSceneOrder("0"); setTrackId(""); setTrackSceneId(""); setTrackKind("VIDEO"); setTrackOrder("0");
    setRemoveSceneId(""); setRemoveTrackId("");
    setSourceArtifactLookupId(""); setObservedArtifactRecord(null); setClipId(""); setClipTrackId("");
    setSourceInTicks("0"); setSourceOutTicks(""); setSourceRateNumerator(""); setSourceRateDenominator("1");
    setStoryStartTicks("0"); setStoryDurationTicks(""); setStoryRateNumerator(""); setStoryRateDenominator("1");
    setRemoveClipId("");
  }, [client, project.tenantId, project.projectId]);

  const save = (next: ViewState): void => setRecord({ scopeKey, client, principalId, view: next });
  const acceptedProjectRead = async (): Promise<{ project: DevProject; revision: DevProjectRevision }> => {
    const current = await client.getProject(project.projectId);
    if (current.scope !== "DEV_ONLY" || current.project.projectId !== project.projectId
      || current.project.tenantId !== project.tenantId
      || current.project.workspaceId !== project.workspaceId
      || current.project.ownerPrincipalId !== project.ownerPrincipalId
      || !isCurrentHead(current.project, current.currentRevision)) {
      throw new Error("Project head read did not match the requested DEV_ONLY project identity.");
    }
    return { project: current.project, revision: current.currentRevision };
  };
  const setBusy = (message: string): void => save({ kind: "busy", project: view.project, revision: view.revision, message });
  const setReady = (nextProject: DevProject, nextRevision: DevProjectRevision, message: string): void =>
    save({ kind: "ready", project: nextProject, revision: nextRevision, message });
  const nextRequestId = (): string => (newRequestId ?? defaultRequestId)();
  const recordCommittedEdit = (before: DevProjectRevision): void => {
    setUndoTargets((targets) => [...targets, before]);
    setRedoTargets([]);
  };
  const recordHistoryRestore = (action: "undo" | "redo" | undefined, before: DevProjectRevision): void => {
    if (action === "undo") {
      setUndoTargets((targets) => targets.slice(0, -1));
      setRedoTargets((targets) => [...targets, before]);
    } else if (action === "redo") {
      setRedoTargets((targets) => targets.slice(0, -1));
      setUndoTargets((targets) => [...targets, before]);
    } else {
      recordCommittedEdit(before);
    }
  };
  const clearHistory = (): void => {
    setUndoTargets([]);
    setRedoTargets([]);
  };

  const recoverRevisionConflict = async (
    error: unknown,
    pending: PendingMutation,
    action: string,
  ): Promise<boolean> => {
    if (!(error instanceof MediaDevProjectTimelineError)
      || error.status !== 409 || error.code !== "REVISION_CONFLICT") return false;
    if (pending.kind === "timeline") clearTimelineCreateRecovery(project, principalId, pending);
    try {
      let base = view.revision;
      if (pending.baseRevisionId !== view.revision.revisionId) {
        const baseRead = await client.getRevision(project.projectId, pending.baseRevisionId);
        if (baseRead.scope !== "DEV_ONLY") throw new Error("The attempted project revision was not read in DEV_ONLY scope.");
        base = baseRead.revision;
      }
      if (base.projectId !== project.projectId || base.tenantId !== project.tenantId
        || base.revisionId !== pending.baseRevisionId) {
        throw new Error("The attempted project revision could not be verified.");
      }
      const current = await acceptedProjectRead();
      setComparison(compareProjectRevisions(base, current.revision));
      setReadback(current.revision);
      clearHistory();
      setReady(current.project, current.revision,
        `REVISION_CONFLICT: ${action} was not applied. The current owner head is ${current.revision.revisionId}; review the revision changes below before explicitly submitting a new command.`);
    } catch {
      save({ kind: "unknown", project: view.project, revision: view.revision,
        pending: { kind: "reopen", baseRevisionId: pending.baseRevisionId }, retryConfirmed: false,
        message: `REVISION_CONFLICT: ${action} was not applied. The current owner head could not be refreshed; read it before reviewing or submitting a new command.` });
    }
    return true;
  };

  const mutationResult = async (pending: PendingMutation, result: DevRevisionRead): Promise<{ project: DevProject; revision: DevProjectRevision }> => {
    const next = result.revision;
    if (pending.kind === "restore" && next.revisionId === pending.targetRevisionId) {
      throw new Error("Restore response must identify a distinct successor revision.");
    }
    if (result.scope !== "DEV_ONLY" || next.projectId !== project.projectId || next.tenantId !== project.tenantId
      || next.parentRevisionId !== pending.baseRevisionId || next.revisionId === pending.baseRevisionId) {
      throw new Error("The mutation response did not match the DEV_ONLY project head request.");
    }
    const current = await acceptedProjectRead();
    if (current.revision.revisionId !== next.revisionId) throw new Error("The committed revision was not observed as the current project head.");
    if (stableJson(current.revision) !== stableJson(next)) {
      throw new Error("The mutation response and owner head disagree on the immutable revision content.");
    }
    if (pending.kind === "edit" && !effectPresent(pending, current.revision)) {
      throw new Error("The owner head does not contain the requested edit.");
    }
    return current;
  };

  const createTimeline = async (event: React.FormEvent<HTMLFormElement>): Promise<void> => {
    event.preventDefault();
    const id = timelineId.trim();
    if (!ID.test(id) || locked) return;
    if (!recoveryIdentityIsValid(project, principalId)) {
      setReady(view.project, view.revision, "Timeline creation requires a verified tenant, workspace, owner, project, and principal identity from the authenticated host; no mutation was sent.");
      return;
    }
    const existing = graphFor(view.revision, id);
    if (existing) { setActiveTimelineId(id); save({ kind: "ready", project: view.project, revision: view.revision, message: `Timeline ${id} is already present in the current owner head ${view.revision.revisionId}; no mutation was sent.` }); return; }
    const pending: PendingMutation = {
      kind: "timeline", timelineId: id, baseRevisionId: view.revision.revisionId, requestId: nextRequestId(),
    };
    if (!writeTimelineCreateRecovery(project, principalId, pending)) {
      setReady(view.project, view.revision, "The exact timeline-create request could not be saved to this scoped browser session; no mutation was sent.");
      return;
    }
    setBusy(`Creating empty timeline ${id}…`);
    try {
      const result = await client.createTimeline(project.projectId, {
        expectedHeadRevisionId: pending.baseRevisionId, timelineId: id, requestId: pending.requestId,
      });
      const snapshot = result.revision.timelines.filter((item) => item.graph.timelineId === id);
      if (snapshot.length !== 1 || snapshot[0]!.graph.scenes.length || snapshot[0]!.graph.tracks.length || snapshot[0]!.graph.clips.length) throw new Error("Timeline creation was not empty or unique.");
      const current = await mutationResult(pending, result);
      clearTimelineCreateRecovery(project, principalId, pending);
      setActiveTimelineId(id); setReadback(current.revision);
      recordCommittedEdit(view.revision);
      setReady(current.project, current.revision, `Created empty timeline ${id}; exact revision ${current.revision.revisionId} reopened.`);
    } catch (error) {
      if (await recoverRevisionConflict(error, pending, `Creating timeline ${id}`)) return;
      save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false, message: `OUTCOME_UNKNOWN: the owner head could not confirm timeline ${id}. Reconcile before retrying.` });
    }
  };

  const edit = async (operation: DevTimelineEdit, retryConfirmed = false, requestId?: string): Promise<void> => {
    if ((locked && !retryConfirmed) || !selectedTimelineId || !graph) return;
    let problem: string | null = null;
    if (operation.type === "addScene"
      && (graph.scenes.some((scene) => scene.sceneId === operation.sceneId)
        || graph.scenes.some((scene) => scene.order === operation.order))) {
      problem = `Scene ID or order already exists in timeline ${selectedTimelineId}; no mutation was sent.`;
    } else if (operation.type === "addTrack"
      && (!graph.scenes.some((scene) => scene.sceneId === operation.sceneId)
        || graph.tracks.some((track) => track.trackId === operation.trackId)
        || graph.tracks.some((track) => track.sceneId === operation.sceneId && track.order === operation.order))) {
      problem = `Track identity, scene, or order is invalid for timeline ${selectedTimelineId}; no mutation was sent.`;
    } else if (operation.type === "removeScene" && !graph.scenes.some((scene) => scene.sceneId === operation.sceneId)) {
      problem = `Scene ID ${operation.sceneId} is not in the current timeline; no mutation was sent.`;
    } else if (operation.type === "removeScene" && graph.tracks.some((track) => track.sceneId === operation.sceneId)) {
      problem = `Scene ID ${operation.sceneId} still owns tracks. Remove its tracks before removing the scene; no mutation was sent.`;
    } else if (operation.type === "removeTrack" && !graph.tracks.some((track) => track.trackId === operation.trackId)) {
      problem = `Track ID ${operation.trackId} is not in the current timeline; no mutation was sent.`;
    } else if (operation.type === "removeTrack" && graph.clips.some((clip) => clip.trackId === operation.trackId)) {
      problem = `Track ID ${operation.trackId} still owns clips. Remove its clips before removing the track; no mutation was sent.`;
    } else if (operation.type === "putClip") {
      const source = observedArtifact;
      const track = graph.tracks.find((candidate) => candidate.trackId === operation.clip.trackId);
      if (!source || source.tenantId !== project.tenantId || source.principalId !== view.project.ownerPrincipalId
        || source.artifactId !== operation.clip.source.artifactId
        || source.artifactVersionId !== operation.clip.source.artifactVersionId) {
        problem = "Read an exact owner source artifact before adding a clip; no mutation was sent.";
      } else if (!track || track.sceneId !== operation.clip.sceneId
        || !graph.scenes.some((scene) => scene.sceneId === operation.clip.sceneId)) {
        problem = "Clip scene and track must belong to the current timeline; no mutation was sent.";
      }
    } else if (operation.type === "removeClip" && !graph.clips.some((clip) => clip.clipId === operation.clipId)) {
      problem = `Clip ID ${operation.clipId} is not in the current timeline; no mutation was sent.`;
    }
    if (problem) { save({ kind: "ready", project: view.project, revision: view.revision, message: problem }); return; }
    const pending: PendingMutation = {
      kind: "edit", timelineId: selectedTimelineId, edit: operation, baseRevisionId: view.revision.revisionId,
      requestId: requestId ?? nextRequestId(),
    };
    setBusy(`Saving ${operation.type}…`);
    try {
      const result = await client.editTimeline(project.projectId, selectedTimelineId, {
        expectedHeadRevisionId: pending.baseRevisionId, edits: [operation], requestId: pending.requestId,
      });
      const current = await mutationResult(pending, result);
      setActiveTimelineId(selectedTimelineId); setReadback(current.revision);
      recordCommittedEdit(view.revision);
      save({ kind: "ready", project: current.project, revision: current.revision, message: `Committed and reopened ${operation.type} in revision ${current.revision.revisionId}.` });
    } catch (error) {
      if (await recoverRevisionConflict(error, pending, operation.type)) return;
      if (operation.type === "putClip" && error instanceof Error && "status" in error
        && ((error as { status?: unknown }).status === 403 || (error as { status?: unknown }).status === 404)) {
        setObservedArtifactRecord(null);
        setReady(view.project, view.revision,
          "The exact source artifact version is no longer readable by this DEV_ONLY principal. The project head was not changed; inspect the source again.");
        return;
      }
      save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false, message: `OUTCOME_UNKNOWN: ${operation.type} may have committed. Reopen the project head before another mutation.` });
    }
  };

  const effectPresent = (pending: Extract<PendingMutation, { readonly kind: "timeline" | "edit" }>, current: DevProjectRevision): boolean => {
    // A matching direct successor only tells us which request to replay. It
    // does not prove that this request created the revision; another writer
    // may have committed the same graph from the same base.
    if (current.revisionId === pending.baseRevisionId || current.parentRevisionId !== pending.baseRevisionId) return false;
    if (pending.kind === "timeline") return graphFor(current, pending.timelineId) !== undefined;
    const currentGraph = graphFor(current, pending.timelineId);
    if (!currentGraph) return false;
    const edit = pending.edit;
    if (edit.type === "addScene") return currentGraph.scenes.some((scene) => scene.sceneId === edit.sceneId && scene.order === edit.order);
    if (edit.type === "removeScene") return !currentGraph.scenes.some((scene) => scene.sceneId === edit.sceneId);
    if (edit.type === "addTrack") return currentGraph.tracks.some((track) => track.trackId === edit.trackId && track.sceneId === edit.sceneId && track.order === edit.order && track.kind === edit.trackKind);
    if (edit.type === "removeTrack") return !currentGraph.tracks.some((track) => track.trackId === edit.trackId);
    if (edit.type === "putClip") return currentGraph.clips.some((clip) => sameClip(clip, edit.clip));
    return !currentGraph.clips.some((clip) => clip.clipId === edit.clipId);
  };

  const reconcile = async (): Promise<void> => {
    if (view.kind !== "unknown") return;
    const pending = view.pending;
    if (pending.kind === "timeline-unrecoverable") {
      save({ ...view, message: "Timeline-create recovery state is malformed, unreadable, or belongs to another verified identity. No remote request was made; preserve this record for its original context and do not create again." });
      return;
    }
    if (pending.kind === "restore") {
      // A matching graph on the current head cannot prove that this restore
      // request created it. Replay the same owner command and let its response
      // plus the exact head readback resolve the UNKNOWN outcome.
      await restoreObserved(pending.targetRevisionId, pending, pending.historyAction);
      return;
    }
    setBusy("Reading the current project head to resolve the outstanding operation…");
    if (pending.kind === "timeline") {
      if (client.readTimelineCreateReceipt) {
        try {
          const receipt = await client.readTimelineCreateReceipt(project.projectId, {
            expectedHeadRevisionId: pending.baseRevisionId,
            timelineId: pending.timelineId,
            requestId: pending.requestId,
          });
          if (receipt.requestId !== pending.requestId) {
            throw new Error("The timeline-create receipt does not match the original request identity.");
          }
          if (receipt.outcome === "APPLIED") {
            const [applied, current] = await Promise.all([
              client.getRevision(project.projectId, receipt.revisionId),
              acceptedProjectRead(),
            ]);
            const appliedRevision = applied.revision;
            const createdTimelines = appliedRevision.timelines.filter(
              (snapshot) => snapshot.graph.timelineId === pending.timelineId,
            );
            if (applied.scope !== "DEV_ONLY" || appliedRevision.tenantId !== project.tenantId
              || appliedRevision.projectId !== project.projectId || appliedRevision.revisionId !== receipt.revisionId
              || appliedRevision.parentRevisionId !== pending.baseRevisionId
              || receipt.revisionId === pending.baseRevisionId || createdTimelines.length !== 1
              || createdTimelines[0]!.graph.scenes.length !== 0
              || createdTimelines[0]!.graph.tracks.length !== 0
              || createdTimelines[0]!.graph.clips.length !== 0) {
              throw new Error("The exact timeline-create receipt revision did not preserve its requested empty successor.");
            }
            clearTimelineCreateRecovery(project, principalId, pending);
            setReadback(appliedRevision);
            setActiveTimelineId(graphFor(current.revision, pending.timelineId) ? pending.timelineId : "");
            if (current.revision.revisionId === appliedRevision.revisionId) recordCommittedEdit(view.revision);
            else clearHistory();
            setReady(current.project, current.revision,
              `Exact timeline-create receipt confirms request ${pending.requestId} applied in revision ${appliedRevision.revisionId}; current owner head is ${current.revision.revisionId}.`);
          } else {
            const current = await acceptedProjectRead();
            clearHistory();
            save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: false,
              message: receipt.outcome === "IDEMPOTENCY_CONFLICT"
                ? "The exact request ID has a conflicting timeline-create receipt fingerprint. Outcome remains UNKNOWN; no retry was sent."
                : "The exact timeline-create receipt is not final. Outcome remains UNKNOWN; no retry was sent." });
          }
        } catch {
          try {
            const current = await acceptedProjectRead();
            clearHistory();
            save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: false,
              message: `The read-only timeline-create receipt could not be verified at owner head ${current.revision.revisionId}. Outcome remains UNKNOWN; no retry was sent.` });
          } catch {
            save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false,
              message: "The read-only timeline-create receipt and current project head are unavailable. Outcome remains UNKNOWN; no retry was sent." });
          }
        }
        return;
      }
      try {
        const current = await acceptedProjectRead();
        const present = graphFor(current.revision, pending.timelineId) !== undefined;
        clearHistory();
        save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: false,
          message: present
            ? `Timeline ${pending.timelineId} is visible in owner head ${current.revision.revisionId}, but this host has no exact timeline-create receipt contract. Outcome remains UNKNOWN; no retry was sent.`
            : `Owner head ${current.revision.revisionId} does not show timeline ${pending.timelineId}, but absence is not an exact create receipt. Outcome remains UNKNOWN; no retry was sent.` });
      } catch {
        save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false,
          message: "The current project head is unavailable and no exact timeline-create receipt contract exists. Outcome remains UNKNOWN; no retry was sent." });
      }
      return;
    }
    if (pending.kind === "edit" && client.readEditReceipt) {
      try {
        const receipt = await client.readEditReceipt(project.projectId, pending.timelineId, {
          expectedHeadRevisionId: pending.baseRevisionId, edits: [pending.edit], requestId: pending.requestId,
        });
        if (receipt.requestId !== pending.requestId) throw new Error("The edit receipt does not match the original request identity.");
        if (receipt.outcome === "APPLIED") {
          const [applied, current] = await Promise.all([
            client.getRevision(project.projectId, receipt.revisionId),
            acceptedProjectRead(),
          ]);
          const appliedRevision = applied.revision;
          if (applied.scope !== "DEV_ONLY" || appliedRevision.tenantId !== project.tenantId
            || appliedRevision.projectId !== project.projectId || appliedRevision.revisionId !== receipt.revisionId
            || appliedRevision.parentRevisionId !== pending.baseRevisionId || !effectPresent(pending, appliedRevision)) {
            throw new Error("The exact edit receipt revision did not preserve the requested successor and effect.");
          }
          setReadback(appliedRevision);
          setActiveTimelineId(pending.timelineId);
          if (current.revision.revisionId === appliedRevision.revisionId) recordCommittedEdit(view.revision);
          else clearHistory();
          setReady(current.project, current.revision,
            `Exact receipt confirms request ${pending.requestId} applied in revision ${appliedRevision.revisionId}; current owner head is ${current.revision.revisionId}.`);
        } else {
          const current = await acceptedProjectRead();
          clearHistory();
          save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: false,
            message: receipt.outcome === "IDEMPOTENCY_CONFLICT"
              ? "The exact request ID has a conflicting receipt fingerprint. Outcome remains UNKNOWN; no retry was sent."
              : "The exact edit receipt is not final. Outcome remains UNKNOWN; no retry was sent." });
        }
      } catch {
        save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false,
          message: "The exact edit receipt could not be verified. Outcome remains UNKNOWN; no retry was sent." });
      }
      return;
    }
    let exactReplayAttempted = false;
    try {
      const current = await acceptedProjectRead();
      if (pending.kind === "reopen") {
        setReadback(current.revision);
        setReadbackKind("project-head");
        setActiveTimelineId(current.revision.timelines[0]?.graph.timelineId ?? null);
        setReady(current.project, current.revision,
          `Reopened project ${project.projectId} at head ${current.revision.revisionId}.`);
        return;
      }
      if (effectPresent(pending, current.revision)) {
        // Replay the exact command identity before claiming its outcome. A
        // committed command returns its durable receipt; a same-effect sibling
        // or a missing receipt conflicts against the now-advanced head.
        exactReplayAttempted = true;
        const result = await client.editTimeline(project.projectId, pending.timelineId, {
          expectedHeadRevisionId: pending.baseRevisionId, edits: [pending.edit], requestId: pending.requestId,
        });
        const confirmed = await mutationResult(pending, result);
        setReadback(confirmed.revision); setActiveTimelineId(pending.timelineId);
        recordCommittedEdit(view.revision);
        const message = `Graph edit outcome reconciled: ${pending.edit.type} is present in owner head ${confirmed.revision.revisionId}.`;
        setReady(confirmed.project, confirmed.revision, message);
      } else if (current.revision.revisionId === pending.baseRevisionId) {
        const message = "Owner head confirms this graph edit is absent. You may retry that same action.";
        save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: true, message });
      } else {
        clearHistory();
        save({ kind: "unknown", project: current.project, revision: current.revision, pending, retryConfirmed: false, message: "Owner head changed but the requested effect is not visible. No retry is enabled." });
      }
    } catch {
      const message = exactReplayAttempted
        ? "The matching graph effect is visible, but the exact request replay did not confirm it. No completion is claimed and no retry is enabled."
        : "The current project head is still unavailable. No retry is enabled.";
      save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false, message });
    }
  };

  const retryPending = async (): Promise<void> => {
    if (view.kind !== "unknown" || !view.retryConfirmed) return;
    const pending = view.pending;
    if (pending.kind === "reopen" || pending.kind === "timeline" || pending.kind === "timeline-unrecoverable") return;
    if (pending.kind === "edit") {
      setReady(view.project, view.revision, "Retrying graph edit after owner-head absence was confirmed.");
      await edit(pending.edit, true, pending.requestId);
    } else {
      setReady(view.project, view.revision, "Retrying restore after owner-head absence was confirmed.");
      await restoreObserved(pending.targetRevisionId, pending, pending.historyAction);
    }
  };

  const reopen = async (): Promise<void> => {
    if (busy) return;
    if (view.kind === "unknown") { await reconcile(); return; }
    setBusy("Reopening current project head…");
    try {
      const current = await acceptedProjectRead(); setReadback(current.revision);
      setReadbackKind("project-head");
      setReady(current.project, current.revision, `Reopened project ${project.projectId} at head ${current.revision.revisionId}.`);
    } catch { save({ kind: "unknown", project: view.project, revision: view.revision, pending: { kind: "reopen", baseRevisionId: view.revision.revisionId }, retryConfirmed: false, message: "Project head is unavailable or has a mismatched identity. Read the current project head before editing." }); }
  };

  const readExactRevision = async (event: React.FormEvent<HTMLFormElement>): Promise<void> => {
    event.preventDefault();
    const id = revisionId.trim();
    if (!ID.test(id) || locked) return;
    setBusy(`Reading exact revision ${id}…`);
    try {
      const result = await client.getRevision(project.projectId, id);
      if (result.scope !== "DEV_ONLY" || result.revision.projectId !== project.projectId || result.revision.tenantId !== project.tenantId || result.revision.revisionId !== id) throw new Error("Exact revision scope mismatch.");
      setObservedRecord({ scopeKey, revision: result.revision }); setReadback(result.revision);
      setComparison(null);
      setReady(view.project, view.revision, `Read exact revision ${id} from project ${project.projectId}.`);
    } catch { setObservedRecord(null); setReady(view.project, view.revision, `Exact revision ${id} is unavailable or could not be verified.`); }
  };

  const readSourceArtifact = async (event: React.FormEvent<HTMLFormElement>): Promise<void> => {
    event.preventDefault();
    const id = sourceArtifactLookupId.trim();
    if (!ID.test(id) || locked) return;
    setObservedArtifactRecord(null);
    setBusy(`Reading exact owner source artifact ${id}…`);
    try {
      const artifact = await client.getProjectSourceArtifact(project.projectId, id);
      if (artifact.scope !== "DEV_ONLY" || artifact.projectId !== project.projectId
        || artifact.tenantId !== project.tenantId || artifact.principalId !== view.project.ownerPrincipalId
        || artifact.artifactId !== id || !isOpaqueArtifactVersionId(artifact.artifactVersionId)
        || !SHA256.test(artifact.sha256) || !Number.isSafeInteger(artifact.sizeBytes) || artifact.sizeBytes < 1
        || !Number.isFinite(Date.parse(artifact.observedAt))) {
        throw new Error("Source artifact identity did not match the DEV_ONLY project owner.");
      }
      setObservedArtifactRecord({ scopeKey, artifact });
      setReady(view.project, view.revision,
        `Observed owner artifact ${artifact.artifactId} at immutable version ${artifact.artifactVersionId}; source-use rights remain separate.`);
    } catch (error) {
      const denied = error instanceof Error && "code" in error
        && (error as { code?: unknown }).code === "ARTIFACT_READ_PERMISSION_REQUIRED";
      setReady(view.project, view.revision, denied
        ? "Source artifact inspection is not admitted by the verified DEV_ONLY host context."
        : `Exact source artifact ${id} is unavailable to this DEV_ONLY project owner.`);
    }
  };

  const restoreObserved = async (
    targetRevisionId = observedRevision?.revisionId,
    retry?: Extract<PendingMutation, { readonly kind: "restore" }>,
    historyAction?: "undo" | "redo",
    exactTarget?: DevProjectRevision,
  ): Promise<void> => {
    if (!targetRevisionId || busy) return;
    let target = exactTarget ?? (targetRevisionId === observedRevision?.revisionId ? observedRevision : null);
    if (!target && !retry) return;
    let pending: PendingMutation = retry ?? {
      kind: "restore", targetRevisionId, baseRevisionId: view.revision.revisionId, requestId: nextRequestId(), historyAction,
    };
    setBusy(`Restoring exact revision ${targetRevisionId} as a successor…`);
    try {
      if (retry) {
        try {
          const targetRead = await client.getRevision(project.projectId, targetRevisionId);
          if (targetRead.scope !== "DEV_ONLY" || targetRead.revision.projectId !== project.projectId
            || targetRead.revision.tenantId !== project.tenantId || targetRead.revision.revisionId !== targetRevisionId) {
            throw new Error("Exact restore target identity mismatch.");
          }
          target = targetRead.revision;
          setReadback(target);
        } catch {
          save({ kind: "unknown", project: view.project, revision: view.revision, pending: retry, retryConfirmed: false,
            message: `OUTCOME_UNKNOWN: The exact restore target ${targetRevisionId} could not be reverified. No retry was sent. The original restore remains unresolved.` });
          return;
        }
      }
      if (!target) {
        setReady(view.project, view.revision,
          `The exact restore target ${targetRevisionId} is unavailable; no restore was sent.`);
        return;
      }
      const current = retry
        ? { project: view.project, revision: view.revision }
        : await acceptedProjectRead();
      if (historyAction && current.revision.revisionId !== view.revision.revisionId) {
        setReadback(current.revision);
        clearHistory();
        setReady(current.project, current.revision,
          `REVISION_CONFLICT: ${historyAction === "undo" ? "Undo" : "Redo"} was not applied because the owner head changed. Review the refreshed head before editing.`);
        return;
      }
      pending = {
        kind: "restore", targetRevisionId, historyAction,
        baseRevisionId: retry?.baseRevisionId ?? current.revision.revisionId,
        requestId: pending.requestId,
      };
      const result = await client.restoreRevision(project.projectId, {
        expectedHeadRevisionId: pending.baseRevisionId, targetRevisionId, requestId: pending.requestId,
      });
      const restored = await mutationResult(pending, result);
      if (!sameGraph(target, restored.revision)) {
        throw new Error("The successor head did not contain the exact restored project graph.");
      }
      setReadback(restored.revision); setObservedRecord(null);
      recordHistoryRestore(historyAction, view.revision);
      setReady(restored.project, restored.revision, historyAction
        ? `${historyAction === "undo" ? "Undo" : "Redo"} restored exact project revision ${targetRevisionId} as new head ${restored.revision.revisionId}.`
        : `Restored exact graph state from ${targetRevisionId} as new head ${restored.revision.revisionId}; prior revisions remain available.`);
    } catch (error) {
      if (await recoverRevisionConflict(error, pending, "Restore")) return;
      save({ kind: "unknown", project: view.project, revision: view.revision, pending, retryConfirmed: false,
        message: `OUTCOME_UNKNOWN: restore is still unresolved for ${targetRevisionId}. Reconcile by replaying the exact same restore request.` });
    }
  };

  const restoreHistoryTarget = async (action: "undo" | "redo"): Promise<void> => {
    if (locked || busy) return;
    const target = action === "undo" ? undoTargets.at(-1) : redoTargets.at(-1);
    if (!target) return;
    setBusy(`Reading exact ${action} revision ${target.revisionId}…`);
    try {
      const read = await client.getRevision(project.projectId, target.revisionId);
      if (read.scope !== "DEV_ONLY" || read.revision.projectId !== project.projectId
        || read.revision.tenantId !== project.tenantId || read.revision.revisionId !== target.revisionId) {
        throw new Error("History target identity could not be verified.");
      }
      setReadback(read.revision);
      await restoreObserved(read.revision.revisionId, undefined, action, read.revision);
    } catch {
      setReady(view.project, view.revision, `The exact ${action} revision could not be verified; no restore was sent.`);
    }
  };

  const compareObserved = (): void => {
    if (!observedRevision) return;
    try {
      setComparison(compareProjectRevisions(observedRevision, view.revision));
    } catch {
      setComparison(null);
    }
  };

  const selectedSceneOptions = graph?.scenes ?? [];
  const selectedTrackOptions = graph?.tracks ?? [];
  const selectedClipOptions = graph?.clips ?? [];
  React.useEffect(() => {
    const sceneIds = selectedSceneOptions.map((scene) => String(scene.sceneId));
    const trackIds = selectedTrackOptions.map((track) => String(track.trackId));
    const clipIds = selectedClipOptions.map((clip) => clip.clipId);
    setTrackSceneId((current) => sceneIds.includes(current) ? current : sceneIds[0] ?? "");
    setRemoveSceneId((current) => sceneIds.includes(current) ? current : sceneIds[0] ?? "");
    setRemoveTrackId((current) => trackIds.includes(current) ? current : trackIds[0] ?? "");
    setClipTrackId((current) => trackIds.includes(current) ? current : trackIds[0] ?? "");
    setRemoveClipId((current) => clipIds.includes(current) ? current : clipIds[0] ?? "");
  }, [scopeKey, selectedTimelineId, graph]);
  const zeroOrder = (raw: string): number | null => /^\d+$/u.test(raw) && Number.isSafeInteger(Number(raw)) && Number(raw) <= 2_147_483_647 ? Number(raw) : null;
  const createTimelineEnabled = !locked && recoveryIdentityIsValid(project, principalId) && ID.test(timelineId.trim());
  const addSceneEnabled = !locked && Boolean(graph) && ID.test(sceneId.trim()) && zeroOrder(sceneOrder) !== null;
  const addTrackEnabled = !locked && Boolean(graph) && ID.test(trackId.trim())
    && selectedSceneOptions.some((scene) => String(scene.sceneId) === trackSceneId) && zeroOrder(trackOrder) !== null;
  const clipTrack = selectedTrackOptions.find((track) => String(track.trackId) === clipTrackId);
  const sourceRangeValid = int64(sourceInTicks) && int64(sourceOutTicks) && BigInt(sourceOutTicks) > BigInt(sourceInTicks);
  const sourceRateValid = int64(sourceRateNumerator, true) && int64(sourceRateDenominator, true);
  const storyStartValid = int64(storyStartTicks);
  const storyDurationValid = int64(storyDurationTicks, true);
  const storyRateValid = int64(storyRateNumerator, true) && int64(storyRateDenominator, true);
  const storyEndValid = storyStartValid && storyDurationValid
    && BigInt(storyStartTicks) + BigInt(storyDurationTicks) <= MAX_INT64;
  const clipDraft: DevTimelineClip | null = observedArtifact && graph && clipTrack && ID.test(clipId.trim())
    && sourceRangeValid && sourceRateValid && storyEndValid && storyRateValid
    ? {
      clipId: clipId.trim(), sceneId: String(clipTrack.sceneId), trackId: String(clipTrack.trackId),
      source: { artifactId: observedArtifact.artifactId, artifactVersionId: observedArtifact.artifactVersionId },
      sourceIn: { ticks: sourceInTicks, rateNumerator: sourceRateNumerator, rateDenominator: sourceRateDenominator, clock: "SOURCE_PRESENTATION" },
      sourceOut: { ticks: sourceOutTicks, rateNumerator: sourceRateNumerator, rateDenominator: sourceRateDenominator, clock: "SOURCE_PRESENTATION" },
      storyStart: { ticks: storyStartTicks, rateNumerator: storyRateNumerator, rateDenominator: storyRateDenominator, clock: "STORY" },
      storyDuration: { ticks: storyDurationTicks, rateNumerator: storyRateNumerator, rateDenominator: storyRateDenominator, clock: "STORY" },
    }
    : null;
  const removeSceneEnabled = !locked && selectedSceneOptions.some((scene) => String(scene.sceneId) === removeSceneId);
  const removeTrackEnabled = !locked && selectedTrackOptions.some((track) => String(track.trackId) === removeTrackId);
  const removeClipEnabled = !locked && selectedClipOptions.some((clip) => clip.clipId === removeClipId);

  return <section className="media-screen-body" aria-labelledby="dev-timeline-workspace-title">
    <aside role="note" aria-label="Development scope"><strong>DEV_ONLY · NOT_ADMITTED</strong><p>{scopeNotice ?? "Local development data only. This screen does not authenticate users or determine workspace membership; its host must supply authentication and authorization. It does not establish production authority."}</p></aside>
    <header><h2 id="dev-timeline-workspace-title">Project timeline workspace</h2><p>Timelines are empty when first added. Each timeline edit or restore advances one project head revision. Undo and redo restore exact revisions as new heads for changes observed in this workspace session.</p></header>
    <dl>
      <div><dt>Project</dt><dd>{view.project.title} · <code>{view.project.projectId}</code></dd></div>
      <div><dt>Project head</dt><dd aria-label="Project head revision"><code>{view.project.headRevisionId}</code></dd></div>
      <div><dt>Displayed revision</dt><dd aria-label="Displayed project revision"><code>{view.revision.revisionId}</code></dd></div>
      <div><dt>Timelines in this revision</dt><dd>{view.revision.timelines.length}</dd></div>
    </dl>
    {outputs ? <DevProjectOutputsPanel outputs={outputs} project={view.project} revision={view.revision}
      timelineId={selectedTimelineId} timelineSnapshot={selectedTimelineSnapshot} storyboardPlan={storyboardPlan}
      clipCount={graph?.clips.length ?? 0} locked={locked} newRequestId={newRequestId} />
      : <section aria-labelledby="render-availability-title" data-engine-state="UNAVAILABLE">
        <h3 id="render-availability-title">Render engine unavailable</h3>
        <p>Rendering is not available in this DEV_ONLY workspace. No render request has been submitted and no output is implied.</p>
      </section>}
    {client.saveStoryboardPlan && client.resolveStoryboardSceneGraphs
      ? <DevStoryboardPlanPanel client={client as Pick<MediaDevProjectTimelineClient, "saveStoryboardPlan" | "resolveStoryboardSceneGraphs">}
        project={view.project} revision={view.revision} locked={locked} newRequestId={newRequestId}
        onRefreshHead={reopen} onPersistedForRender={(plan) => setStoryboardPlanRecord(plan
          ? { scopeKey, revisionId: plan.projectRevisionId, plan } : null)} />
      : <section aria-labelledby="storyboard-unavailable-title" data-storyboard-state="UNAVAILABLE">
        <h3 id="storyboard-unavailable-title">Storyboard save unavailable</h3>
        <p>The authenticated local host does not expose the exact versioned storyboard action.</p>
      </section>}
    <p id="workspace-status" role="status" aria-live="polite" aria-atomic="true" aria-busy={busy} data-state={view.kind}>{busy ? view.message : view.message}</p>
    {view.kind === "unknown" && <div>
      <button type="button" onClick={() => void reconcile()} disabled={busy}>
        {view.pending.kind === "reopen" ? "Read current project head"
          : view.pending.kind === "restore" ? "Reconcile by replaying exact restore request"
            : "Reconcile timeline outcome"}
      </button>
      {view.retryConfirmed && view.pending.kind !== "reopen" && <button type="button" onClick={() => void retryPending()} disabled={busy}>Retry after absence confirmed</button>}
    </div>}
    <form id="timeline-form" onSubmit={(event) => void createTimeline(event)}>
      <label htmlFor="timeline-id">Timeline ID</label><input id="timeline-id" value={timelineId} onChange={(event) => setTimelineId(event.currentTarget.value)} required pattern={ID_PATTERN} disabled={locked} />
      <button type="submit" disabled={!createTimelineEnabled}>Create timeline</button>
    </form>
    <section aria-labelledby="timeline-list-title"><h3 id="timeline-list-title">Timelines in the current revision</h3>
      {view.revision.timelines.length === 0 ? <p>No timelines yet.</p> : <ul>{view.revision.timelines.map((item) => <li key={item.graph.timelineId}>
        <button type="button" aria-pressed={selectedTimelineId === item.graph.timelineId} onClick={() => setActiveTimelineId(item.graph.timelineId)} disabled={locked}>{item.graph.timelineId}</button>
        <span> · semantic version <code>{item.semanticVersionId}</code> · {item.graph.scenes.length} scenes, {item.graph.tracks.length} tracks, {item.graph.clips.length} clips</span>
      </li>)}</ul>}
    </section>
    {graph && selectedTimelineId && <section id="graph-editor" aria-labelledby="graph-editor-title"><h3 id="graph-editor-title">Edit timeline content · {selectedTimelineId}</h3>
      <form id="scene-form" onSubmit={(event) => { event.preventDefault(); const order = zeroOrder(sceneOrder); if (order !== null) void edit({ type: "addScene", sceneId: sceneId.trim(), order }); }}>
        <label htmlFor="scene-id">New scene ID</label><input id="scene-id" value={sceneId} onChange={(event) => setSceneId(event.currentTarget.value)} required pattern={ID_PATTERN} disabled={locked} />
        <label htmlFor="scene-order">Scene order</label><input id="scene-order" type="number" min="0" max="2147483647" step="1" value={sceneOrder} onChange={(event) => setSceneOrder(event.currentTarget.value)} required disabled={locked} />
        <button type="submit" disabled={!addSceneEnabled}>Add scene</button>
      </form>
      <form id="track-form" onSubmit={(event) => { event.preventDefault(); const order = zeroOrder(trackOrder); if (order !== null) void edit({ type: "addTrack", trackId: trackId.trim(), sceneId: trackSceneId.trim(), trackKind, order }); }}>
        <label htmlFor="track-id">New track ID</label><input id="track-id" value={trackId} onChange={(event) => setTrackId(event.currentTarget.value)} required pattern={ID_PATTERN} disabled={locked} />
        <fieldset aria-labelledby="track-scene-legend">
          <legend id="track-scene-legend">Parent scene ID</legend>
          {selectedSceneOptions.length === 0 ? <p>No scenes in this timeline yet.</p> : selectedSceneOptions.map((scene) => <label key={String(scene.sceneId)}>
            <input type="radio" name="track-parent-scene" value={String(scene.sceneId)} checked={trackSceneId === String(scene.sceneId)} onChange={(event) => setTrackSceneId(event.currentTarget.value)} required disabled={locked} />
            {String(scene.sceneId)}
          </label>)}
        </fieldset>
        <fieldset aria-labelledby="track-kind-legend">
          <legend id="track-kind-legend">Track kind</legend>
          {(["VIDEO", "AUDIO", "CAPTION", "OVERLAY"] as const).map((kind) => <label key={kind}>
            <input type="radio" name="track-kind" value={kind} checked={trackKind === kind} onChange={(event) => setTrackKind(event.currentTarget.value as typeof trackKind)} disabled={locked} />
            {kind.charAt(0) + kind.slice(1).toLowerCase()}
          </label>)}
        </fieldset>
        <label htmlFor="track-order">Order within scene</label><input id="track-order" type="number" min="0" max="2147483647" step="1" value={trackOrder} onChange={(event) => setTrackOrder(event.currentTarget.value)} required disabled={locked} />
        <button type="submit" disabled={!addTrackEnabled}>Add track</button>
      </form>
      <section aria-labelledby="clip-editor-title">
        <h4 id="clip-editor-title">Attach an exact source version</h4>
        <p>Adding a clip stores an owner-readable artifact version and declared rational source and story times. The metadata observation is not source-use authorization; this DEV_ONLY editor does not verify decoder clock mapping, current rights, or render output. Overlap and transition behavior are not defined here.</p>
        <form id="source-artifact-form" onSubmit={(event) => void readSourceArtifact(event)}>
          <label htmlFor="source-artifact-id">Source artifact ID to inspect</label>
          <input id="source-artifact-id" value={sourceArtifactLookupId}
            onChange={(event) => { setSourceArtifactLookupId(event.currentTarget.value); setObservedArtifactRecord(null); }}
            required pattern={ID_PATTERN} disabled={locked} />
          <button type="submit" disabled={locked || !ID.test(sourceArtifactLookupId.trim())}>Read source artifact</button>
        </form>
        {observedArtifact && <p aria-label="Inspected source artifact">
          {observedArtifact.fileName} · {observedArtifact.contentType} · {observedArtifact.sizeBytes} bytes · <code>{observedArtifact.artifactId}</code> · immutable version <code>{observedArtifact.artifactVersionId}</code> · SHA-256 <code>{observedArtifact.sha256}</code> · observed at {observedArtifact.observedAt}
        </p>}
        <form id="clip-form" onSubmit={(event) => { event.preventDefault(); if (clipDraft) void edit({ type: "putClip", clip: clipDraft }); }}>
          <label htmlFor="clip-id">Clip ID</label>
          <input id="clip-id" value={clipId} onChange={(event) => setClipId(event.currentTarget.value)} required
            pattern={ID_PATTERN} disabled={locked} />
          <fieldset aria-labelledby="clip-track-legend">
            <legend id="clip-track-legend">Clip track</legend>
            {selectedTrackOptions.length === 0 ? <p>Add a track before attaching a clip.</p> : selectedTrackOptions.map((track) => <label key={String(track.trackId)}>
              <input type="radio" name="clip-track-id" value={String(track.trackId)}
                checked={clipTrackId === String(track.trackId)} onChange={(event) => setClipTrackId(event.currentTarget.value)}
                required disabled={locked} />
              {String(track.trackId)} · {String(track.kind)} · {String(track.sceneId)}
            </label>)}
          </fieldset>
          <fieldset aria-labelledby="source-time-legend">
            <legend id="source-time-legend">Declared source presentation interval</legend>
            <label htmlFor="source-in-ticks">Source in ticks</label>
            <input id="source-in-ticks" type="text" inputMode="numeric" pattern="(0|[1-9][0-9]*)" maxLength={19}
              value={sourceInTicks} onChange={(event) => setSourceInTicks(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="source-out-ticks">Source out ticks</label>
            <input id="source-out-ticks" type="text" inputMode="numeric" pattern="(0|[1-9][0-9]*)" maxLength={19}
              value={sourceOutTicks} onChange={(event) => setSourceOutTicks(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="source-rate-numerator">Source rate numerator</label>
            <input id="source-rate-numerator" type="text" inputMode="numeric" pattern="[1-9][0-9]*" maxLength={19}
              value={sourceRateNumerator} onChange={(event) => setSourceRateNumerator(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="source-rate-denominator">Source rate denominator</label>
            <input id="source-rate-denominator" type="text" inputMode="numeric" pattern="[1-9][0-9]*" maxLength={19}
              value={sourceRateDenominator} onChange={(event) => setSourceRateDenominator(event.currentTarget.value)} required disabled={locked} />
          </fieldset>
          <fieldset aria-labelledby="story-time-legend">
            <legend id="story-time-legend">Declared story interval</legend>
            <label htmlFor="story-start-ticks">Story start ticks</label>
            <input id="story-start-ticks" type="text" inputMode="numeric" pattern="(0|[1-9][0-9]*)" maxLength={19}
              value={storyStartTicks} onChange={(event) => setStoryStartTicks(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="story-duration-ticks">Story duration ticks</label>
            <input id="story-duration-ticks" type="text" inputMode="numeric" pattern="[1-9][0-9]*" maxLength={19}
              value={storyDurationTicks} onChange={(event) => setStoryDurationTicks(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="story-rate-numerator">Story rate numerator</label>
            <input id="story-rate-numerator" type="text" inputMode="numeric" pattern="[1-9][0-9]*" maxLength={19}
              value={storyRateNumerator} onChange={(event) => setStoryRateNumerator(event.currentTarget.value)} required disabled={locked} />
            <label htmlFor="story-rate-denominator">Story rate denominator</label>
            <input id="story-rate-denominator" type="text" inputMode="numeric" pattern="[1-9][0-9]*" maxLength={19}
              value={storyRateDenominator} onChange={(event) => setStoryRateDenominator(event.currentTarget.value)} required disabled={locked} />
          </fieldset>
          <button type="submit" disabled={!clipDraft || locked}>Add or update clip reference</button>
        </form>
        {selectedClipOptions.length === 0 ? <p>No clips in this timeline yet.</p> : <ul aria-label="Current timeline clips">
          {selectedClipOptions.map((clip) => <li key={clip.clipId}>
            <code>{clip.clipId}</code> · {clip.source.artifactId}@{clip.source.artifactVersionId} · track {clip.trackId} · source {clip.sourceIn.ticks}/{clip.sourceIn.rateNumerator}:{clip.sourceIn.rateDenominator}–{clip.sourceOut.ticks}/{clip.sourceOut.rateNumerator}:{clip.sourceOut.rateDenominator} · story {clip.storyStart.ticks}/{clip.storyStart.rateNumerator}:{clip.storyStart.rateDenominator}+{clip.storyDuration.ticks}/{clip.storyDuration.rateNumerator}:{clip.storyDuration.rateDenominator}
          </li>)}
        </ul>}
        <form id="remove-clip-form" onSubmit={(event) => { event.preventDefault(); if (removeClipId) void edit({ type: "removeClip", clipId: removeClipId }); }}>
          <fieldset aria-labelledby="remove-clip-legend">
            <legend id="remove-clip-legend">Clip ID to remove</legend>
            {selectedClipOptions.length === 0 ? <p>No clips to remove.</p> : selectedClipOptions.map((clip) => <label key={clip.clipId}>
              <input type="radio" name="remove-clip-id" value={clip.clipId} checked={removeClipId === clip.clipId}
                onChange={(event) => setRemoveClipId(event.currentTarget.value)} required disabled={locked} />
              {clip.clipId}
            </label>)}
          </fieldset>
          <button type="submit" disabled={!removeClipEnabled}>Remove clip</button>
        </form>
      </section>
      <form id="remove-scene-form" onSubmit={(event) => { event.preventDefault(); if (removeSceneId) void edit({ type: "removeScene", sceneId: removeSceneId }); }}>
        <fieldset aria-labelledby="remove-scene-legend">
          <legend id="remove-scene-legend">Scene ID to remove</legend>
          {selectedSceneOptions.length === 0 ? <p>No scenes to remove.</p> : selectedSceneOptions.map((scene) => <label key={String(scene.sceneId)}>
            <input type="radio" name="remove-scene-id" value={String(scene.sceneId)} checked={removeSceneId === String(scene.sceneId)} onChange={(event) => setRemoveSceneId(event.currentTarget.value)} required disabled={locked} />
            {String(scene.sceneId)}
          </label>)}
        </fieldset>
        <button type="submit" disabled={!removeSceneEnabled}>Remove scene</button>
      </form>
      <form id="remove-track-form" onSubmit={(event) => { event.preventDefault(); if (removeTrackId) void edit({ type: "removeTrack", trackId: removeTrackId }); }}>
        <fieldset aria-labelledby="remove-track-legend">
          <legend id="remove-track-legend">Track ID to remove</legend>
          {selectedTrackOptions.length === 0 ? <p>No tracks to remove.</p> : selectedTrackOptions.map((track) => <label key={String(track.trackId)}>
            <input type="radio" name="remove-track-id" value={String(track.trackId)} checked={removeTrackId === String(track.trackId)} onChange={(event) => setRemoveTrackId(event.currentTarget.value)} required disabled={locked} />
            {String(track.trackId)}
          </label>)}
        </fieldset>
        <button type="submit" disabled={!removeTrackEnabled}>Remove track</button>
      </form>
    </section>}
    <button type="button" onClick={() => void reopen()} disabled={busy || view.kind === "unknown"}>Reopen current project</button>
    <button type="button" onClick={() => void restoreHistoryTarget("undo")} disabled={locked || undoTargets.length === 0}>Undo last project revision</button>
    <button type="button" onClick={() => void restoreHistoryTarget("redo")} disabled={locked || redoTargets.length === 0}>Redo project revision</button>
    <form id="revision-form" onSubmit={(event) => void readExactRevision(event)}>
      <label htmlFor="revision-id">Exact revision ID</label><input id="revision-id" value={revisionId} onChange={(event) => setRevisionId(event.currentTarget.value)} required disabled={locked} />
      <button type="submit" disabled={locked || !ID.test(revisionId.trim())}>Read exact revision</button>
    </form>
    {observedRevision && <section aria-labelledby="exact-revision-title"><h3 id="exact-revision-title">Immutable revision readback</h3>
      <p>Read exact revision <code>{observedRevision.revisionId}</code> from project {project.projectId}.</p>
      <p>Comparison reports stored scene, track, and clip reference changes only. It does not evaluate source rights, clock mapping, overlap behavior, or rendered output.</p>
      <button type="button" onClick={compareObserved} disabled={locked}>Compare with displayed revision</button>
    </section>}
    {comparison && <section aria-labelledby="revision-comparison-title" aria-live="polite">
      <h3 id="revision-comparison-title">Exact revision comparison</h3>
      <p>From <code>{comparison.fromRevisionId}</code> to <code>{comparison.toRevisionId}</code></p>
      {comparison.addedTimelineIds.length > 0 && <p>Timelines added: {comparison.addedTimelineIds.join(", ")}</p>}
      {comparison.removedTimelineIds.length > 0 && <p>Timelines removed: {comparison.removedTimelineIds.join(", ")}</p>}
      {comparison.changes.length === 0 && comparison.addedTimelineIds.length === 0 && comparison.removedTimelineIds.length === 0
        ? <p>No stored timeline graph changes.</p>
        : <ul aria-label="Timeline graph changes">{comparison.changes.map((change) => <li key={`${change.timelineId}:${change.kind}:${change.entityId}`}>
          {change.change} {change.kind} <code>{change.entityId}</code> in timeline <code>{change.timelineId}</code>
        </li>)}</ul>}
    </section>}
    <button type="button" onClick={() => void restoreObserved()} disabled={locked || !observedRevision}>Restore as new project head</button>
    <button type="button" onClick={() => readback && document.getElementById("timeline-json")?.scrollIntoView({ block: "nearest" })} disabled={!readback}>Show last revision readback</button>
    <pre id="timeline-json" aria-label="Latest timeline revision JSON" hidden={!readback}>{readback ? JSON.stringify({ scope: "DEV_ONLY", revision: readback }, null, 2) : ""}</pre>
    <pre id="readback-json" aria-label="Latest project revision readback JSON" hidden={!readback}>{readback ? JSON.stringify(readbackKind === "project-head"
      ? { scope: "DEV_ONLY", project: view.project, currentRevision: readback }
      : { scope: "DEV_ONLY", revision: readback }, null, 2) : ""}</pre>
  </section>;
}
