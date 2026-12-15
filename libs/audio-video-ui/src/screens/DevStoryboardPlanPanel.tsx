import React from "react";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type {
  DevCanonicalReference,
  DevProject,
  DevProjectRevision,
  DevTimelineSourceVersion,
  DevStoryboardPlanAcknowledged,
  DevStoryboardSceneGraphObservation,
  MediaDevProjectTimelineClient,
  SaveDevStoryboardPlanRequest,
} from "@audio-video/client/dev-project-timeline";
import type { DevStoryboardRenderPlan } from "./devProjectOutputs";

export interface DevStoryboardPlanPanelProps {
  readonly client: Pick<MediaDevProjectTimelineClient, "saveStoryboardPlan" | "resolveStoryboardSceneGraphs">;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly locked: boolean;
  readonly newRequestId?: () => string;
  readonly onRefreshHead: () => Promise<void>;
  /** Exposes only a server-acknowledged exact edition for the existing DEV_ONLY renderer. */
  readonly onPersistedForRender?: (plan: DevStoryboardRenderPlan | null) => void;
}

type TargetScope = { readonly tenantId: string; readonly projectId: string; readonly workspaceId: string;
  readonly ownerPrincipalId: string; readonly revisionId: string };
type PendingAttempt = { readonly scope: TargetScope; readonly request: SaveDevStoryboardPlanRequest };
type SourceDraft = { readonly artifactId: string; readonly versionId: string };
type ShotDraft = { readonly shotId: string; readonly intent: string; readonly startTicks: string; readonly endTicks: string; readonly sources: readonly SourceDraft[] };
type SceneDraft = { readonly sceneGraphId: string; readonly sceneGraphVersion: string; readonly sceneId: string; readonly intent: string;
  readonly startTicks: string; readonly endTicks: string; readonly continuity: "needs-review" | "unknown";
  readonly sources: readonly SourceDraft[]; readonly shots: readonly ShotDraft[] };
type TransitionDraft = { readonly transitionId: string; readonly versionId: string; readonly fromScene: string; readonly toScene: string;
  readonly durationTicks: string; readonly kind: "cut" | "dissolve" | "wipe" | "other-explicit" };
type GuidedDraft = { readonly clockId: string; readonly streamId: string; readonly originRef: string; readonly originTicks: string;
  readonly secondsPerTickNumerator: string; readonly secondsPerTickDenominator: string; readonly briefId: string;
  readonly briefVersion: string; readonly purpose: string; readonly narrative: string; readonly briefSources: readonly SourceDraft[];
  readonly scenes: readonly SceneDraft[]; readonly transitions: readonly TransitionDraft[] };
type AuthoringMode = "guided" | "advanced";
const OPAQUE = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SEMANTIC = /^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$/u;
const SOURCE_VERSION = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const TICKS = /^(0|[1-9][0-9]*)$/u;
const SIGNED_TICKS = /^(0|-?[1-9][0-9]*)$/u;
const MAX_INT64 = 9_223_372_036_854_775_807n;
function sameTargetScope(left: TargetScope, right: TargetScope): boolean {
  return left.tenantId === right.tenantId && left.projectId === right.projectId
    && left.workspaceId === right.workspaceId && left.ownerPrincipalId === right.ownerPrincipalId
    && left.revisionId === right.revisionId;
}
let requestCounter = 0;
const freshRequestId = (): string => `storyboard-ui-${typeof globalThis.crypto?.randomUUID === "function"
  ? globalThis.crypto.randomUUID() : `${Date.now().toString(36)}-${(requestCounter++).toString(36)}`}`;

function blankShot(): ShotDraft { return { shotId: "", intent: "", startTicks: "", endTicks: "", sources: [{ artifactId: "", versionId: "" }] }; }
function blankScene(): SceneDraft { return { sceneGraphId: "", sceneGraphVersion: "", sceneId: "", intent: "", startTicks: "", endTicks: "",
  continuity: "needs-review", sources: [{ artifactId: "", versionId: "" }], shots: [blankShot()] }; }
function blankGuidedDraft(): GuidedDraft { return { clockId: "", streamId: "", originRef: "", originTicks: "",
  secondsPerTickNumerator: "", secondsPerTickDenominator: "", briefId: "", briefVersion: "", purpose: "", narrative: "",
  briefSources: [{ artifactId: "", versionId: "" }], scenes: [blankScene()], transitions: [] }; }

function requiredOpaque(value: string, label: string): string {
  const exact = value.trim();
  if (!OPAQUE.test(exact)) throw new Error(`${label} must be a canonical 1–128 character identifier.`);
  return exact;
}
function requiredSemantic(value: string, label: string): string {
  const exact = value.trim();
  if (!SEMANTIC.test(exact)) throw new Error(`${label} must be a canonical semantic version.`);
  return exact;
}
function requiredText(value: string, label: string): string {
  if (!value || value !== value.trim()) throw new Error(`${label} must be nonblank and have no leading or trailing whitespace.`);
  return value;
}
function validTicks(value: string, label: string, positive = false): string {
  if (!TICKS.test(value) || BigInt(value) > MAX_INT64 || (positive && value === "0")) {
    throw new Error(`${label} must be a ${positive ? "positive" : "non-negative"} signed-64-bit tick value.`);
  }
  return value;
}
function requiredTimeIdentity(value: string, label: string): string {
  if (!value || value !== value.trim() || value.length > 256) throw new Error(`${label} must be an exact nonblank identity of at most 256 characters.`);
  return value;
}
function exactSourceRefs(project: DevProject, sources: readonly SourceDraft[], label: string): readonly DevCanonicalReference[] {
  if (sources.length < 1 || sources.length > 4096) throw new Error(`${label} requires at least one exact artifact version.`);
  const refs = sources.map((source, index) => {
    const artifactId = requiredOpaque(source.artifactId, `${label} artifact ${index + 1}`);
    const versionId = source.versionId.trim();
    if (!SOURCE_VERSION.test(versionId)) throw new Error(`${label} version ${index + 1} must be an exact opaque artifact version.`);
    return { objectType: "media.domain.artifact-version", identity: { tenantId: project.tenantId, artifactId, versionId } };
  });
  if (new Set(refs.map((ref) => JSON.stringify(ref.identity))).size !== refs.length) throw new Error(`${label} repeats an exact artifact version.`);
  return refs;
}
function graphRef(project: DevProject, scene: SceneDraft, index: number): DevCanonicalReference {
  return { objectType: "media.domain.scene-graph", identity: { tenantId: project.tenantId, projectId: project.projectId,
    sceneGraphId: requiredOpaque(scene.sceneGraphId, `Scene ${index + 1} SceneGraph ID`),
    semanticVersion: requiredSemantic(scene.sceneGraphVersion, `Scene ${index + 1} SceneGraph version`) } };
}
function exactStoryTime(draft: GuidedDraft, ticks: string, label: string): Readonly<Record<string, string | Readonly<Record<string, string>>>> {
  return { clockKind: "story", clockId: requiredTimeIdentity(draft.clockId, "STORY clock ID"),
    streamId: requiredTimeIdentity(draft.streamId, "STORY stream ID"), originRef: requiredTimeIdentity(draft.originRef, "STORY origin reference"),
    ticks: validTicks(ticks, label), secondsPerTick: {
      numerator: positiveRate(draft.secondsPerTickNumerator, "seconds-per-tick numerator"),
      denominator: positiveRate(draft.secondsPerTickDenominator, "seconds-per-tick denominator"),
    } };
}
function positiveRate(value: string, label: string): string {
  if (!/^[1-9][0-9]*$/u.test(value) || BigInt(value) > MAX_INT64) throw new Error(`${label} must be a positive signed-64-bit integer.`);
  return value;
}
function exactInterval(draft: GuidedDraft, start: string, end: string, label: string): Readonly<Record<string, unknown>> {
  const startValue = validTicks(start, `${label} start`);
  const endValue = validTicks(end, `${label} end`, true);
  if (BigInt(endValue) <= BigInt(startValue)) throw new Error(`${label} end must be greater than its start.`);
  return { start: exactStoryTime(draft, startValue, `${label} start`), end: exactStoryTime(draft, endValue, `${label} end`) };
}
function buildGuidedContent(project: DevProject, draft: GuidedDraft): {
  readonly sceneRefs: readonly DevCanonicalReference[];
  readonly authoredFields: Omit<SaveDevStoryboardPlanRequest["authoredDraft"], "projectRevisionRef">;
} {
  if (draft.scenes.length < 1 || draft.scenes.length > 256) throw new Error("Add 1–256 ordered scenes.");
  const sceneRefs = draft.scenes.map((scene, index) => graphRef(project, scene, index));
  const scenes = draft.scenes.map((scene, index) => ({
    sceneId: requiredOpaque(scene.sceneId, `Scene ${index + 1} ID`), order: index,
    intent: requiredText(scene.intent, `Scene ${index + 1} intent`),
    sourceVersionRefs: exactSourceRefs(project, scene.sources, `Scene ${index + 1}`),
    interval: exactInterval(draft, scene.startTicks, scene.endTicks, `Scene ${index + 1} STORY interval`),
    continuity: scene.continuity,
    shots: scene.shots.map((shot, shotIndex) => ({
      shotId: requiredOpaque(shot.shotId, `Scene ${index + 1} shot ${shotIndex + 1} ID`), order: shotIndex,
      intent: requiredText(shot.intent, `Scene ${index + 1} shot ${shotIndex + 1} intent`),
      sourceVersionRefs: exactSourceRefs(project, shot.sources, `Scene ${index + 1} shot ${shotIndex + 1}`),
      interval: exactInterval(draft, shot.startTicks, shot.endTicks, `Scene ${index + 1} shot ${shotIndex + 1} STORY interval`),
    })),
  }));
  const transitions = draft.transitions.map((transition, index) => {
    const from = Number(transition.fromScene); const to = Number(transition.toScene);
    if (!Number.isInteger(from) || !Number.isInteger(to) || to !== from + 1 || from < 0 || to >= sceneRefs.length) {
      throw new Error(`Transition ${index + 1} must connect two adjacent authored scenes in order.`);
    }
    return {
      transitionId: requiredOpaque(transition.transitionId, `Transition ${index + 1} ID`),
      versionId: requiredSemantic(transition.versionId, `Transition ${index + 1} version`),
      fromSceneRef: sceneRefs[from], toSceneRef: sceneRefs[to],
      duration: exactStoryTime(draft, validTicks(transition.durationTicks, `Transition ${index + 1} duration`, true),
        `Transition ${index + 1} duration`), kind: transition.kind,
    };
  });
  const originTicks = draft.originTicks;
  if (!SIGNED_TICKS.test(originTicks) || BigInt(originTicks) > MAX_INT64 || BigInt(originTicks) < -MAX_INT64 - 1n) {
    throw new Error("STORY origin ticks must be a canonical signed-64-bit integer.");
  }
  return {
    sceneRefs,
    authoredFields: {
      storyTimebase: { clockKind: "story", clockId: requiredTimeIdentity(draft.clockId, "STORY clock ID"),
        streamId: requiredTimeIdentity(draft.streamId, "STORY stream ID"), originRef: requiredTimeIdentity(draft.originRef, "STORY origin reference"),
        secondsPerTick: { numerator: positiveRate(draft.secondsPerTickNumerator, "seconds-per-tick numerator"),
          denominator: positiveRate(draft.secondsPerTickDenominator, "seconds-per-tick denominator") }, originTicks, unit: "tick" },
      brief: { briefId: requiredOpaque(draft.briefId, "SceneBrief ID"), semanticVersion: requiredSemantic(draft.briefVersion, "SceneBrief version"),
        purpose: requiredText(draft.purpose, "SceneBrief purpose"), narrative: requiredText(draft.narrative, "SceneBrief narrative"),
        exactReferences: exactSourceRefs(project, draft.briefSources, "SceneBrief") },
      scenes, transitionSpecs: transitions,
    },
  };
}

function exactObject(value: unknown, label: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error(`${label} must be a JSON object.`);
  return value as Record<string, unknown>;
}

function exactKeys(value: Record<string, unknown>, expected: readonly string[]): boolean {
  const keys = Object.keys(value).sort();
  const wanted = [...expected].sort();
  return keys.length === wanted.length && keys.every((key, index) => key === wanted[index]);
}

function sameOrderedSceneRefs(saved: unknown, expected: readonly DevCanonicalReference[]): boolean {
  if (!Array.isArray(saved) || saved.length !== expected.length) return false;
  return saved.every((candidate, index) => {
    if (!candidate || typeof candidate !== "object" || Array.isArray(candidate)) return false;
    const value = candidate as Record<string, unknown>;
    const ref = expected[index]!;
    if (value.objectType !== ref.objectType || !value.identity || typeof value.identity !== "object"
      || Array.isArray(value.identity)) return false;
    const identity = value.identity as Record<string, unknown>;
    return identity.tenantId === ref.identity.tenantId && identity.projectId === ref.identity.projectId
      && identity.sceneGraphId === ref.identity.sceneGraphId
      && identity.semanticVersion === ref.identity.semanticVersion;
  });
}

function sceneRefsFromJson(raw: string): readonly DevCanonicalReference[] {
  const refs: unknown = JSON.parse(raw);
  if (!Array.isArray(refs) || refs.length < 1 || refs.length > 256) {
    throw new Error("Enter 1–256 exact SceneGraph references in the same order as the authored scenes.");
  }
  return refs.map((value, index) => {
    const ref = exactObject(value, `SceneGraph reference ${index + 1}`);
    const identity = exactObject(ref.identity, `SceneGraph reference ${index + 1} identity`);
    if (!exactKeys(ref, ["objectType", "identity"]) || ref.objectType !== "media.domain.scene-graph"
      || typeof identity.sceneGraphId !== "string" || typeof identity.semanticVersion !== "string") {
      throw new Error(`SceneGraph reference ${index + 1} must use the canonical SceneGraph reference shape.`);
    }
    return value as DevCanonicalReference;
  });
}

function authoredFieldsFromJson(raw: string): Omit<SaveDevStoryboardPlanRequest["authoredDraft"], "projectRevisionRef"> {
  const value = exactObject(JSON.parse(raw), "Storyboard draft");
  if (!exactKeys(value, ["storyTimebase", "brief", "scenes", "transitionSpecs"])
    || !value.storyTimebase || typeof value.storyTimebase !== "object"
    || !value.brief || typeof value.brief !== "object"
    || !Array.isArray(value.scenes) || !Array.isArray(value.transitionSpecs)) {
    throw new Error("Draft JSON must contain exactly storyTimebase, brief, scenes, and transitionSpecs.");
  }
  if (value.scenes.length < 1 || value.scenes.length > 256) throw new Error("Draft scenes must contain 1–256 ordered scenes.");
  return value as Omit<SaveDevStoryboardPlanRequest["authoredDraft"], "projectRevisionRef">;
}

function formatError(error: unknown): { readonly text: string; readonly uncertain: boolean } {
  if (error instanceof MediaDevProjectTimelineError) {
    const uncertain = error.status === 0 || error.status >= 500 || error.code === "INVALID_RESPONSE" || error.code === "OUTCOME_UNKNOWN";
    return { text: `${error.code}: ${error.message}`, uncertain };
  }
  return { text: error instanceof Error ? error.message : "Storyboard save failed.", uncertain: true };
}

function renderPlanFromAcknowledgement(saved: DevStoryboardPlanAcknowledged,
  request: SaveDevStoryboardPlanRequest): DevStoryboardRenderPlan | null {
  const edition = saved.persistedEdition;
  const bound = saved.boundRefs;
  if (saved.outcome !== "ACKNOWLEDGED" || saved.requestId !== request.requestId
    || !edition || !bound || typeof edition !== "object" || typeof bound !== "object") return null;
  const rawPlanRef = edition.scenePlanRef;
  const rawRevisionRef = edition.projectRevisionRef;
  const rawTimelineRef = bound.timelineRef;
  if (!rawPlanRef || typeof rawPlanRef !== "object" || !rawRevisionRef || typeof rawRevisionRef !== "object"
    || !rawTimelineRef || typeof rawTimelineRef !== "object") return null;
  const planRef = rawPlanRef as DevCanonicalReference;
  const revisionRef = rawRevisionRef as DevCanonicalReference;
  const timelineRef = rawTimelineRef as DevCanonicalReference;
  if (planRef.objectType !== "media.domain.scene-plan"
    || planRef.identity?.tenantId !== request.scenePlanRef.identity.tenantId
    || planRef.identity?.projectId !== request.scenePlanRef.identity.projectId
    || planRef.identity?.scenePlanId !== request.scenePlanRef.identity.scenePlanId
    || planRef.identity?.semanticVersion !== request.scenePlanRef.identity.semanticVersion
    || revisionRef.objectType !== "media.domain.project-revision"
    || revisionRef.identity?.tenantId !== request.authoredDraft.projectRevisionRef.identity.tenantId
    || revisionRef.identity?.projectId !== request.authoredDraft.projectRevisionRef.identity.projectId
    || revisionRef.identity?.revisionId !== request.authoredDraft.projectRevisionRef.identity.revisionId
    || timelineRef.objectType !== "media.domain.timeline"
    || timelineRef.identity?.tenantId !== request.timelineRef.identity.tenantId
    || timelineRef.identity?.projectId !== request.timelineRef.identity.projectId
    || timelineRef.identity?.timelineId !== request.timelineRef.identity.timelineId
    || timelineRef.identity?.semanticVersionId !== request.timelineRef.identity.semanticVersionId
    || edition.state !== "PERSISTED_DRAFT" || !Array.isArray(edition.scenes)
    || !Array.isArray(edition.transitionSpecs) || edition.transitionSpecs.length > 4096
    || !sameOrderedSceneRefs(bound.orderedSceneRefs, request.sceneRefs)) return null;
  const scenePlanId = planRef.identity.scenePlanId;
  const semanticVersion = planRef.identity.semanticVersion;
  const projectRevisionId = revisionRef.identity.revisionId;
  const timelineId = timelineRef.identity.timelineId;
  const timelineSemanticVersionId = timelineRef.identity.semanticVersionId;
  if (typeof scenePlanId !== "string" || !OPAQUE.test(scenePlanId)
    || typeof semanticVersion !== "string" || !SEMANTIC.test(semanticVersion)
    || typeof projectRevisionId !== "string" || !OPAQUE.test(projectRevisionId)
    || typeof timelineId !== "string" || !OPAQUE.test(timelineId)
    || typeof timelineSemanticVersionId !== "string" || !OPAQUE.test(timelineSemanticVersionId)) return null;
  const scenes: DevStoryboardRenderPlan["scenes"][number][] = [];
  for (const rawScene of edition.scenes) {
    if (!rawScene || typeof rawScene !== "object" || Array.isArray(rawScene)) return null;
    const scene = rawScene as Record<string, unknown>;
    const sceneId = scene.sceneId;
    const rawShots = scene.shots;
    if (typeof sceneId !== "string" || !Array.isArray(rawShots)) return null;
    const shots: DevStoryboardRenderPlan["scenes"][number]["shots"][number][] = [];
    for (const rawShot of rawShots) {
      if (!rawShot || typeof rawShot !== "object" || Array.isArray(rawShot)) return null;
      const shot = rawShot as Record<string, unknown>;
      const shotId = shot.shotId;
      const rawSources = shot.sourceVersionRefs;
      if (typeof shotId !== "string" || !Array.isArray(rawSources)) return null;
      const exactSources: { artifactId: string; artifactVersionId: string }[] = [];
      for (const rawSource of rawSources) {
        if (!rawSource || typeof rawSource !== "object" || Array.isArray(rawSource)) return null;
        const ref = rawSource as DevCanonicalReference;
        const identity = ref.identity;
        if (ref.objectType !== "media.domain.artifact-version" || typeof identity?.artifactId !== "string"
          || typeof identity.versionId !== "string") return null;
        exactSources.push({ artifactId: identity.artifactId, artifactVersionId: identity.versionId });
      }
      shots.push({ shotId, exactSources });
    }
    scenes.push({ sceneId, shots });
  }
  return { scenePlanId, semanticVersion, projectRevisionId, timelineId, timelineSemanticVersionId,
    hasTransitions: edition.transitionSpecs.length > 0, scenes };
}

/** Exact-reference owner composer. All writes use the authenticated host and retain retry identity after uncertainty. */
export function DevStoryboardPlanPanel({ client, project, revision, locked, newRequestId, onRefreshHead, onPersistedForRender }: DevStoryboardPlanPanelProps): React.ReactElement {
  const timelines = revision.timelines;
  const scope: TargetScope = { tenantId: project.tenantId, projectId: project.projectId,
    workspaceId: project.workspaceId, ownerPrincipalId: project.ownerPrincipalId, revisionId: revision.revisionId };
  const currentScope = React.useRef(scope);
  currentScope.current = scope;
  const [timelineId, setTimelineId] = React.useState(timelines[0]?.graph.timelineId ?? "");
  const [planId, setPlanId] = React.useState("");
  const [semanticVersion, setSemanticVersion] = React.useState("");
  const [parentSemanticVersion, setParentSemanticVersion] = React.useState("");
  const [authoringMode, setAuthoringMode] = React.useState<AuthoringMode>("guided");
  const [guided, setGuided] = React.useState<GuidedDraft>(blankGuidedDraft);
  const [sceneRefsText, setSceneRefsText] = React.useState("[]");
  const [draftText, setDraftText] = React.useState("");
  const [confirmed, setConfirmed] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [message, setMessage] = React.useState("No storyboard draft saved.");
  const [result, setResult] = React.useState<DevStoryboardPlanAcknowledged | null>(null);
  const [sceneGraphObservation, setSceneGraphObservation] = React.useState<DevStoryboardSceneGraphObservation | null>(null);
  const [metadataPending, setMetadataPending] = React.useState(false);
  const [metadataError, setMetadataError] = React.useState<string | null>(null);
  const [unknown, setUnknown] = React.useState(false);
  const pending = React.useRef<PendingAttempt | null>(null);
  const previousScope = React.useRef(scope);
  const isHead = project.projectId === revision.projectId && project.tenantId === revision.tenantId
    && project.headRevisionId === revision.revisionId;
  const selectedTimeline = timelines.find((row) => row.graph.timelineId === timelineId);
  const hasPending = pending.current !== null;
  const pendingMatchesCurrentScope = !pending.current || sameTargetScope(pending.current.scope, scope);
  const formLocked = locked || busy || unknown || !isHead;
  const timelineSources = selectedTimeline?.graph.clips
    .map((clip) => clip.source)
    .filter((source, index, all): source is DevTimelineSourceVersion =>
      OPAQUE.test(source.artifactId) && SOURCE_VERSION.test(source.artifactVersionId)
      && all.findIndex((candidate) => candidate.artifactId === source.artifactId
        && candidate.artifactVersionId === source.artifactVersionId) === index) ?? [];

  React.useEffect(() => {
    const prior = previousScope.current;
    const projectChanged = prior.tenantId !== scope.tenantId || prior.projectId !== scope.projectId
      || prior.workspaceId !== scope.workspaceId || prior.ownerPrincipalId !== scope.ownerPrincipalId;
    const revisionChanged = prior.revisionId !== scope.revisionId;
    previousScope.current = scope;
    if (!projectChanged && !revisionChanged) return;
    if (pending.current) {
      setUnknown(true);
      setResult(null); setSceneGraphObservation(null); setMetadataPending(false); setMetadataError(null);
      if (projectChanged) {
        setTimelineId(timelines[0]?.graph.timelineId ?? "");
        setPlanId(""); setSemanticVersion(""); setParentSemanticVersion("");
        setAuthoringMode("guided"); setGuided(blankGuidedDraft());
        setSceneRefsText("[]"); setDraftText(""); setConfirmed(false);
      }
      setMessage("A storyboard save is still unresolved for a different project or revision. Return to its original project and revision to reconcile the exact request; it will not be sent to the currently displayed project.");
      return;
    }
    if (!projectChanged) {
      if (!timelines.some((row) => row.graph.timelineId === timelineId)) setTimelineId(timelines[0]?.graph.timelineId ?? "");
      setConfirmed(false);
      setMessage("The project head changed. Your authored brief, scenes, shots, intervals, and exact references are retained; review the current timeline and confirm again before saving.");
      return;
    }
    setTimelineId(timelines[0]?.graph.timelineId ?? "");
    setPlanId(""); setSemanticVersion(""); setParentSemanticVersion("");
    setAuthoringMode("guided"); setGuided(blankGuidedDraft());
    setSceneRefsText("[]"); setDraftText(""); setConfirmed(false); setResult(null); setUnknown(false);
    setSceneGraphObservation(null); setMetadataPending(false); setMetadataError(null);
    setMessage("No storyboard draft saved.");
  }, [scope.tenantId, scope.projectId, scope.workspaceId, scope.ownerPrincipalId, scope.revisionId,
    timelines]);

  const buildAttempt = (): SaveDevStoryboardPlanRequest => {
    if (!isHead) throw new Error("Refresh the exact project head before saving a storyboard edition.");
    if (!selectedTimeline) throw new Error("Create or select a timeline in the current project revision first.");
    const exactPlanId = planId.trim();
    const exactVersion = semanticVersion.trim();
    if (!OPAQUE.test(exactPlanId)) throw new Error("ScenePlan ID must be a canonical 1–128 character identifier.");
    if (!SEMANTIC.test(exactVersion)) throw new Error("ScenePlan semantic version must be a canonical version identifier.");
    const { sceneRefs, authoredFields } = authoringMode === "guided"
      ? buildGuidedContent(project, guided)
      : { sceneRefs: sceneRefsFromJson(sceneRefsText), authoredFields: authoredFieldsFromJson(draftText) };
    if (authoredFields.scenes.length !== sceneRefs.length) {
      throw new Error("SceneGraph references must map one-to-one to authored scene array positions.");
    }
    const scenePlanRef = {
      objectType: "media.domain.scene-plan",
      identity: { tenantId: project.tenantId, projectId: project.projectId,
        scenePlanId: exactPlanId, semanticVersion: exactVersion },
    } as const;
    const projectRevisionRef = {
      objectType: "media.domain.project-revision",
      identity: { tenantId: project.tenantId, projectId: project.projectId, revisionId: revision.revisionId },
    } as const;
    const expectedParentOrRevision = parentSemanticVersion.trim()
      ? {
        objectType: "media.domain.scene-plan",
        identity: { tenantId: project.tenantId, projectId: project.projectId,
          scenePlanId: exactPlanId, semanticVersion: parentSemanticVersion.trim() },
      } as const
      : projectRevisionRef;
    if (parentSemanticVersion.trim() && (!SEMANTIC.test(parentSemanticVersion.trim())
      || parentSemanticVersion.trim() === exactVersion)) {
      throw new Error("Parent semantic version must identify a different earlier edition of this ScenePlan.");
    }
    const timelineRef = {
      objectType: "media.domain.timeline",
      identity: { tenantId: project.tenantId, projectId: project.projectId,
        timelineId: selectedTimeline.graph.timelineId, semanticVersionId: selectedTimeline.semanticVersionId },
    } as const;
    const authoredDraft = { projectRevisionRef, ...authoredFields };
    return {
      requestId: (newRequestId ?? freshRequestId)(), expectedParentOrRevision,
      scenePlanRef, sceneRefs, timelineRef, authoredDraft,
    };
  };

  const submit = async (retry: boolean): Promise<void> => {
    if (busy || locked || (!retry && !confirmed) || (!retry && !isHead)) return;
    let attempt = pending.current;
    if (!retry) {
      try { attempt = { scope: currentScope.current, request: buildAttempt() }; }
      catch (error) { setMessage(error instanceof Error ? error.message : "Storyboard draft is incomplete."); return; }
      pending.current = attempt;
    }
    if (!attempt) return;
    if (!sameTargetScope(attempt.scope, currentScope.current)) {
      setUnknown(true);
      setMessage("The exact save belongs to a different project or revision. Return to that original context before reconciling; no request was sent to the current project.");
      return;
    }
    const { request } = attempt;
    setBusy(true); setMessage(`${retry ? "Reconciling" : "Saving"} exact ScenePlan ${request.scenePlanRef.identity.scenePlanId}@${request.scenePlanRef.identity.semanticVersion}…`);
    try {
      const saved = await client.saveStoryboardPlan(attempt.scope.projectId, request);
      if (!sameTargetScope(attempt.scope, currentScope.current)) {
        setUnknown(true);
        setMessage("The exact save completed while a different project or revision was displayed. Its receipt is retained for reconciliation; no result is shown for the current project.");
        return;
      }
      setResult(saved); pending.current = null; setUnknown(false); setConfirmed(false);
      onPersistedForRender?.(renderPlanFromAcknowledgement(saved, request));
      setSceneGraphObservation(null); setMetadataError(null); setMetadataPending(true);
      setMessage(`Persisted draft ${request.scenePlanRef.identity.scenePlanId}@${request.scenePlanRef.identity.semanticVersion}; checking exact SceneGraph metadata…`);
      try {
        const observation = await client.resolveStoryboardSceneGraphs(attempt.scope.projectId, request);
        if (!sameTargetScope(attempt.scope, currentScope.current)) return;
        setSceneGraphObservation(observation);
        setMessage(`Persisted draft ${request.scenePlanRef.identity.scenePlanId}@${request.scenePlanRef.identity.semanticVersion}. Exact SceneGraph metadata: ${observation.resolution}. Rights and review remain UNKNOWN; render admission is NOT_ADMITTED.`);
      } catch (readError) {
        if (!sameTargetScope(attempt.scope, currentScope.current)) return;
        const detail = readError instanceof MediaDevProjectTimelineError
          ? `${readError.code}: ${readError.message}`
          : readError instanceof Error ? readError.message : "The exact metadata observation is unavailable.";
        setMetadataError(detail);
        setMessage(`Persisted draft ${request.scenePlanRef.identity.scenePlanId}@${request.scenePlanRef.identity.semanticVersion} with its durable receipt. Exact SceneGraph metadata is UNKNOWN; rights and review remain UNKNOWN, and render admission is NOT_ADMITTED.`);
      } finally {
        if (sameTargetScope(attempt.scope, currentScope.current)) setMetadataPending(false);
      }
    } catch (error) {
      if (!sameTargetScope(attempt.scope, currentScope.current)) {
        setUnknown(true);
        setMessage("The exact save request returned after the displayed project or revision changed. Keep it for reconciliation from its original context; no result is shown for the current project.");
        return;
      }
      const failure = formatError(error);
      setUnknown(failure.uncertain);
      if (!failure.uncertain) pending.current = null;
      setMessage(`${failure.text}${failure.uncertain ? " The exact request identity and draft are retained for reconciliation." : " No successful save is reported."}`);
      if (!failure.uncertain && error instanceof MediaDevProjectTimelineError && error.status === 409) {
        void onRefreshHead();
      }
    } finally { setBusy(false); }
  };

  const changeDraft = (update: () => void): void => {
    if (hasPending) return;
    update(); setConfirmed(false); setMessage(result
      ? "Draft changed; the last persisted edition and its exact receipt remain shown below. Confirm the new target and authored content before saving."
      : "Draft changed; confirm the exact target and authored content before saving.");
  };
  const updateGuided = (update: (current: GuidedDraft) => GuidedDraft): void =>
    changeDraft(() => setGuided(update(guided)));
  const updateScene = <K extends keyof SceneDraft,>(index: number, key: K, value: SceneDraft[K]): void =>
    updateGuided((current) => ({ ...current, scenes: current.scenes.map((scene, sceneIndex) =>
      sceneIndex === index ? { ...scene, [key]: value } : scene) }));
  const updateShot = <K extends keyof ShotDraft,>(sceneIndex: number, shotIndex: number, key: K, value: ShotDraft[K]): void =>
    updateGuided((current) => ({ ...current, scenes: current.scenes.map((scene, index) => index === sceneIndex
      ? { ...scene, shots: scene.shots.map((shot, childIndex) => childIndex === shotIndex ? { ...shot, [key]: value } : shot) }
      : scene) }));
  const moveScene = (index: number, offset: -1 | 1): void => updateGuided((current) => {
    const next = [...current.scenes]; const destination = index + offset;
    if (destination < 0 || destination >= next.length) return current;
    [next[index], next[destination]] = [next[destination]!, next[index]!];
    const remapScene = (scene: string): string => scene === String(index) ? String(destination)
      : scene === String(destination) ? String(index) : scene;
    return { ...current, scenes: next, transitions: current.transitions.map((transition) => ({
      ...transition, fromScene: remapScene(transition.fromScene), toScene: remapScene(transition.toScene),
    })) };
  });
  const removeScene = (index: number): void => {
    if (guided.transitions.some((transition) => transition.fromScene === String(index) || transition.toScene === String(index))) {
      setMessage(`Scene ${index + 1} is referenced by an explicit transition. Remove or reassign those transitions before removing the scene; the draft is unchanged.`);
      return;
    }
    updateGuided((current) => ({
      ...current,
      scenes: current.scenes.filter((_, sceneIndex) => sceneIndex !== index),
      transitions: current.transitions.map((transition) => {
        const shiftAfterRemoval = (scene: string): string => {
          const sceneIndex = Number(scene);
          return Number.isInteger(sceneIndex) && sceneIndex > index ? String(sceneIndex - 1) : scene;
        };
        return { ...transition, fromScene: shiftAfterRemoval(transition.fromScene), toScene: shiftAfterRemoval(transition.toScene) };
      }),
    }));
  };
  const moveShot = (sceneIndex: number, shotIndex: number, offset: -1 | 1): void => updateGuided((current) => ({
    ...current, scenes: current.scenes.map((scene, index) => {
      if (index !== sceneIndex) return scene;
      const shots = [...scene.shots]; const destination = shotIndex + offset;
      if (destination < 0 || destination >= shots.length) return scene;
      [shots[shotIndex], shots[destination]] = [shots[destination]!, shots[shotIndex]!];
      return { ...scene, shots };
    }),
  }));

  return <section aria-labelledby="dev-storyboard-plan-title" data-storyboard-state={unknown ? "unknown" : result ? "persisted" : busy ? "busy" : "idle"}>
    <h3 id="dev-storyboard-plan-title">Storyboard and shot plan</h3>
    <p>Save a versioned brief with explicit scene order, shot order, source versions, and exact STORY intervals against the displayed project head and selected timeline. SceneGraph references must be exact versions from the current project; the host validates membership before persisting. Metadata reads do not establish source-use rights or human review, so both remain UNKNOWN and render admission stays NOT_ADMITTED. Authored plan intervals are not sent to the existing timeline renderer.</p>
    <dl aria-label="Storyboard authority status">
      <div><dt>Source-use rights</dt><dd data-storyboard-rights="UNKNOWN">UNKNOWN</dd></div>
      <div><dt>Human review</dt><dd data-storyboard-review="UNKNOWN">UNKNOWN</dd></div>
      <div><dt>Render admission</dt><dd data-storyboard-render-admission="NOT_ADMITTED">NOT_ADMITTED</dd></div>
    </dl>
    {!isHead && <p role="alert">Displayed revision is not the current project head. Refresh the exact project head before authoring.</p>}
    {timelines.length === 0
      ? <p>No timeline exists in this project revision. Create an empty timeline, then author the plan against that exact revision.</p>
      : <form aria-label="Save storyboard plan" onSubmit={(event) => { event.preventDefault(); void submit(false); }}>
        <label htmlFor="storyboard-timeline">Bound timeline</label>
        <select id="storyboard-timeline" value={timelineId} onChange={(event) => changeDraft(() => setTimelineId(event.currentTarget.value))} disabled={formLocked}>
          {timelines.map((row) => <option key={row.graph.timelineId} value={row.graph.timelineId}>{row.graph.timelineId} · {row.semanticVersionId}</option>)}
        </select>
        <label htmlFor="storyboard-plan-id">ScenePlan ID</label>
        <input id="storyboard-plan-id" value={planId} autoComplete="off" onChange={(event) => changeDraft(() => setPlanId(event.currentTarget.value))} disabled={formLocked || hasPending} required maxLength={128} />
        <label htmlFor="storyboard-version">New semantic version</label>
        <input id="storyboard-version" value={semanticVersion} autoComplete="off" onChange={(event) => changeDraft(() => setSemanticVersion(event.currentTarget.value))} disabled={formLocked || hasPending} required maxLength={128} />
        <label htmlFor="storyboard-parent">Earlier ScenePlan version (leave blank for first edition)</label>
        <input id="storyboard-parent" value={parentSemanticVersion} autoComplete="off" onChange={(event) => changeDraft(() => setParentSemanticVersion(event.currentTarget.value))} disabled={formLocked || hasPending} maxLength={128} />
        <p>ProjectRevision <code>{revision.revisionId}</code> is bound automatically. For an update, enter the exact earlier semantic version of the same ScenePlan as its parent.</p>
        <fieldset aria-labelledby="storyboard-authoring-mode">
          <legend id="storyboard-authoring-mode">Authoring mode</legend>
          <label><input type="radio" name="storyboard-authoring-mode" value="guided" checked={authoringMode === "guided"}
            onChange={() => changeDraft(() => setAuthoringMode("guided"))} disabled={formLocked || hasPending} /> Guided scene and shot fields</label>
          <label><input type="radio" name="storyboard-authoring-mode" value="advanced" checked={authoringMode === "advanced"}
            onChange={() => changeDraft(() => setAuthoringMode("advanced"))} disabled={formLocked || hasPending} /> Advanced JSON</label>
        </fieldset>
        {authoringMode === "advanced" ? <>
          <label htmlFor="storyboard-scene-refs">Exact ordered SceneGraph references (JSON array)</label>
          <textarea id="storyboard-scene-refs" value={sceneRefsText} onChange={(event) => changeDraft(() => setSceneRefsText(event.currentTarget.value))} disabled={formLocked || hasPending} rows={5} spellCheck={false} aria-describedby="storyboard-scene-refs-help" />
          <p id="storyboard-scene-refs-help">Order must match the authored scenes below. Each reference must be a current exact member of this project revision.</p>
          <label htmlFor="storyboard-draft-json">Versioned brief, scenes, shots, and transitions (JSON)</label>
          <textarea id="storyboard-draft-json" value={draftText} onChange={(event) => changeDraft(() => setDraftText(event.currentTarget.value))} disabled={formLocked || hasPending} rows={20} spellCheck={false} aria-describedby="storyboard-draft-help" />
          <p id="storyboard-draft-help">Include exact artifact-version references for brief, scene, and shot sources. Every interval and transition duration must carry the same complete STORY clock identity and rational seconds-per-tick as storyTimebase. Caller text cannot assert validated continuity.</p>
        </> : <>
          <fieldset aria-labelledby="storyboard-clock-title">
            <legend id="storyboard-clock-title">Authored STORY timebase</legend>
            <label htmlFor="storyboard-clock-id">Clock ID</label>
            <input id="storyboard-clock-id" value={guided.clockId} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, clockId: value })); }} disabled={formLocked || hasPending} required maxLength={256} />
            <label htmlFor="storyboard-stream-id">Stream ID</label>
            <input id="storyboard-stream-id" value={guided.streamId} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, streamId: value })); }} disabled={formLocked || hasPending} required maxLength={256} />
            <label htmlFor="storyboard-origin-ref">Clock origin reference</label>
            <input id="storyboard-origin-ref" value={guided.originRef} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, originRef: value })); }} disabled={formLocked || hasPending} required maxLength={256} />
            <label htmlFor="storyboard-origin-ticks">Origin ticks</label>
            <input id="storyboard-origin-ticks" value={guided.originTicks} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, originTicks: value })); }} disabled={formLocked || hasPending} required inputMode="numeric" />
            <label htmlFor="storyboard-rate-numerator">Seconds per tick numerator</label>
            <input id="storyboard-rate-numerator" value={guided.secondsPerTickNumerator} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, secondsPerTickNumerator: value })); }} disabled={formLocked || hasPending} required inputMode="numeric" />
            <label htmlFor="storyboard-rate-denominator">Seconds per tick denominator</label>
            <input id="storyboard-rate-denominator" value={guided.secondsPerTickDenominator} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, secondsPerTickDenominator: value })); }} disabled={formLocked || hasPending} required inputMode="numeric" />
          </fieldset>
          <fieldset aria-labelledby="storyboard-brief-title">
            <legend id="storyboard-brief-title">Versioned SceneBrief</legend>
            <label htmlFor="storyboard-brief-id">Brief ID</label>
            <input id="storyboard-brief-id" value={guided.briefId} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, briefId: value })); }} disabled={formLocked || hasPending} required />
            <label htmlFor="storyboard-brief-version">Brief semantic version</label>
            <input id="storyboard-brief-version" value={guided.briefVersion} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, briefVersion: value })); }} disabled={formLocked || hasPending} required />
            <label htmlFor="storyboard-brief-purpose">Purpose</label>
            <input id="storyboard-brief-purpose" value={guided.purpose} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, purpose: value })); }} disabled={formLocked || hasPending} required maxLength={256} />
            <label htmlFor="storyboard-brief-narrative">Narrative</label>
            <textarea id="storyboard-brief-narrative" value={guided.narrative} onChange={(event) => { const value = event.currentTarget.value; updateGuided((current) => ({ ...current, narrative: value })); }} disabled={formLocked || hasPending} required maxLength={16384} rows={4} />
            <ArtifactSourceRows idPrefix="storyboard-brief-source" label="Brief exact source versions" sources={guided.briefSources}
              availableSources={timelineSources} disabled={formLocked || hasPending}
              onChange={(sources) => updateGuided((current) => ({ ...current, briefSources: sources }))} />
          </fieldset>
          <section aria-labelledby="storyboard-scenes-title">
            <h4 id="storyboard-scenes-title">Scenes in authored order</h4>
            <p>List position defines order. Each SceneGraph ID and semantic version must identify an exact current project member.</p>
            {guided.scenes.map((scene, sceneIndex) => <fieldset key={`scene-${sceneIndex}`} aria-labelledby={`storyboard-scene-${sceneIndex}-title`}>
              <legend id={`storyboard-scene-${sceneIndex}-title`}>Scene {sceneIndex + 1} · authored order {sceneIndex}</legend>
              <label htmlFor={`storyboard-scene-${sceneIndex}-graph-id`}>Exact SceneGraph ID</label>
              <input id={`storyboard-scene-${sceneIndex}-graph-id`} value={scene.sceneGraphId} onChange={(event) => updateScene(sceneIndex, "sceneGraphId", event.currentTarget.value)} disabled={formLocked || hasPending} required />
              <label htmlFor={`storyboard-scene-${sceneIndex}-graph-version`}>Exact SceneGraph semantic version</label>
              <input id={`storyboard-scene-${sceneIndex}-graph-version`} value={scene.sceneGraphVersion} onChange={(event) => updateScene(sceneIndex, "sceneGraphVersion", event.currentTarget.value)} disabled={formLocked || hasPending} required />
              <label htmlFor={`storyboard-scene-${sceneIndex}-id`}>Scene ID</label>
              <input id={`storyboard-scene-${sceneIndex}-id`} value={scene.sceneId} onChange={(event) => updateScene(sceneIndex, "sceneId", event.currentTarget.value)} disabled={formLocked || hasPending} required />
              <label htmlFor={`storyboard-scene-${sceneIndex}-intent`}>Scene intent</label>
              <textarea id={`storyboard-scene-${sceneIndex}-intent`} value={scene.intent} onChange={(event) => updateScene(sceneIndex, "intent", event.currentTarget.value)} disabled={formLocked || hasPending} required maxLength={4096} rows={2} />
              <label htmlFor={`storyboard-scene-${sceneIndex}-start`}>Scene STORY start tick</label>
              <input id={`storyboard-scene-${sceneIndex}-start`} value={scene.startTicks} onChange={(event) => updateScene(sceneIndex, "startTicks", event.currentTarget.value)} disabled={formLocked || hasPending} required inputMode="numeric" />
              <label htmlFor={`storyboard-scene-${sceneIndex}-end`}>Scene STORY end tick</label>
              <input id={`storyboard-scene-${sceneIndex}-end`} value={scene.endTicks} onChange={(event) => updateScene(sceneIndex, "endTicks", event.currentTarget.value)} disabled={formLocked || hasPending} required inputMode="numeric" />
              <label htmlFor={`storyboard-scene-${sceneIndex}-continuity`}>Continuity state</label>
              <select id={`storyboard-scene-${sceneIndex}-continuity`} value={scene.continuity} onChange={(event) => updateScene(sceneIndex, "continuity", event.currentTarget.value as SceneDraft["continuity"])} disabled={formLocked || hasPending}>
                <option value="needs-review">Needs review</option><option value="unknown">Unknown</option>
              </select>
              <ArtifactSourceRows idPrefix={`storyboard-scene-${sceneIndex}-source`} label={`Scene ${sceneIndex + 1} exact source versions`}
                sources={scene.sources} availableSources={timelineSources} disabled={formLocked || hasPending}
                onChange={(sources) => updateScene(sceneIndex, "sources", sources)} />
              <section aria-labelledby={`storyboard-scene-${sceneIndex}-shots-title`}>
                <h5 id={`storyboard-scene-${sceneIndex}-shots-title`}>Shots in authored order</h5>
                {scene.shots.map((shot, shotIndex) => <fieldset key={`shot-${shotIndex}`} aria-labelledby={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-title`}>
                  <legend id={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-title`}>Shot {shotIndex + 1} · authored order {shotIndex}</legend>
                  <label htmlFor={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-id`}>Shot ID</label>
                  <input id={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-id`} value={shot.shotId} onChange={(event) => updateShot(sceneIndex, shotIndex, "shotId", event.currentTarget.value)} disabled={formLocked || hasPending} required />
                  <label htmlFor={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-intent`}>Shot intent</label>
                  <textarea id={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-intent`} value={shot.intent} onChange={(event) => updateShot(sceneIndex, shotIndex, "intent", event.currentTarget.value)} disabled={formLocked || hasPending} required maxLength={4096} rows={2} />
                  <label htmlFor={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-start`}>Shot STORY start tick</label>
                  <input id={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-start`} value={shot.startTicks} onChange={(event) => updateShot(sceneIndex, shotIndex, "startTicks", event.currentTarget.value)} disabled={formLocked || hasPending} required inputMode="numeric" />
                  <label htmlFor={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-end`}>Shot STORY end tick</label>
                  <input id={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-end`} value={shot.endTicks} onChange={(event) => updateShot(sceneIndex, shotIndex, "endTicks", event.currentTarget.value)} disabled={formLocked || hasPending} required inputMode="numeric" />
                  <ArtifactSourceRows idPrefix={`storyboard-scene-${sceneIndex}-shot-${shotIndex}-source`} label={`Shot ${shotIndex + 1} exact source versions`}
                    sources={shot.sources} availableSources={timelineSources} disabled={formLocked || hasPending}
                    onChange={(sources) => updateShot(sceneIndex, shotIndex, "sources", sources)} />
                  <div>
                    <button type="button" onClick={() => moveShot(sceneIndex, shotIndex, -1)} disabled={formLocked || hasPending || shotIndex === 0}>Move shot up</button>
                    <button type="button" onClick={() => moveShot(sceneIndex, shotIndex, 1)} disabled={formLocked || hasPending || shotIndex === scene.shots.length - 1}>Move shot down</button>
                    <button type="button" onClick={() => updateScene(sceneIndex, "shots", scene.shots.filter((_, index) => index !== shotIndex))} disabled={formLocked || hasPending || scene.shots.length === 1}>Remove shot</button>
                  </div>
                </fieldset>)}
                <button type="button" onClick={() => updateScene(sceneIndex, "shots", [...scene.shots, blankShot()])} disabled={formLocked || hasPending || scene.shots.length >= 1024}>Add shot</button>
              </section>
              <div>
                <button type="button" onClick={() => moveScene(sceneIndex, -1)} disabled={formLocked || hasPending || sceneIndex === 0}>Move scene up</button>
                <button type="button" onClick={() => moveScene(sceneIndex, 1)} disabled={formLocked || hasPending || sceneIndex === guided.scenes.length - 1}>Move scene down</button>
                <button type="button" onClick={() => removeScene(sceneIndex)} disabled={formLocked || hasPending || guided.scenes.length === 1}>Remove scene</button>
              </div>
            </fieldset>)}
            <button type="button" onClick={() => updateGuided((current) => ({ ...current, scenes: [...current.scenes, blankScene()] }))} disabled={formLocked || hasPending || guided.scenes.length >= 256}>Add scene</button>
          </section>
          <section aria-labelledby="storyboard-transitions-title">
            <h4 id="storyboard-transitions-title">Explicit transitions</h4>
            <p>Transition references are selected from the adjacent exact SceneGraph versions above. No transition is inferred.</p>
            {guided.transitions.map((transition, index) => <fieldset key={`transition-${index}`} aria-labelledby={`storyboard-transition-${index}-title`}>
              <legend id={`storyboard-transition-${index}-title`}>Transition {index + 1}</legend>
              <label htmlFor={`storyboard-transition-${index}-id`}>Transition ID</label>
              <input id={`storyboard-transition-${index}-id`} value={transition.transitionId} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, transitionId: event.currentTarget.value } : item) }))} disabled={formLocked || hasPending} required />
              <label htmlFor={`storyboard-transition-${index}-version`}>Transition semantic version</label>
              <input id={`storyboard-transition-${index}-version`} value={transition.versionId} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, versionId: event.currentTarget.value } : item) }))} disabled={formLocked || hasPending} required />
              <label htmlFor={`storyboard-transition-${index}-from`}>From scene</label>
              <select id={`storyboard-transition-${index}-from`} value={transition.fromScene} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, fromScene: event.currentTarget.value } : item) }))} disabled={formLocked || hasPending}>
                {guided.scenes.map((scene, sceneIndex) => <option key={sceneIndex} value={sceneIndex}>{sceneIndex} · {scene.sceneId || "Unnamed scene"}</option>)}
              </select>
              <label htmlFor={`storyboard-transition-${index}-to`}>To scene</label>
              <select id={`storyboard-transition-${index}-to`} value={transition.toScene} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, toScene: event.currentTarget.value } : item) }))} disabled={formLocked || hasPending}>
                {guided.scenes.map((scene, sceneIndex) => <option key={sceneIndex} value={sceneIndex}>{sceneIndex} · {scene.sceneId || "Unnamed scene"}</option>)}
              </select>
              <label htmlFor={`storyboard-transition-${index}-duration`}>Duration in STORY ticks</label>
              <input id={`storyboard-transition-${index}-duration`} value={transition.durationTicks} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, durationTicks: event.currentTarget.value } : item) }))} disabled={formLocked || hasPending} required inputMode="numeric" />
              <label htmlFor={`storyboard-transition-${index}-kind`}>Transition kind</label>
              <select id={`storyboard-transition-${index}-kind`} value={transition.kind} onChange={(event) => updateGuided((current) => ({ ...current, transitions: current.transitions.map((item, i) => i === index ? { ...item, kind: event.currentTarget.value as TransitionDraft["kind"] } : item) }))} disabled={formLocked || hasPending}>
                <option value="cut">Cut</option><option value="dissolve">Dissolve</option><option value="wipe">Wipe</option><option value="other-explicit">Other explicit</option>
              </select>
              <button type="button" onClick={() => updateGuided((current) => ({ ...current, transitions: current.transitions.filter((_, i) => i !== index) }))} disabled={formLocked || hasPending}>Remove transition</button>
            </fieldset>)}
            <button type="button" onClick={() => updateGuided((current) => ({ ...current, transitions: [...current.transitions,
              { transitionId: "", versionId: "", fromScene: "0", toScene: "1", durationTicks: "", kind: "cut" }] }))}
              disabled={formLocked || hasPending || guided.scenes.length < 2 || guided.transitions.length >= 255}>Add transition</button>
          </section>
        </>}
        <label><input type="checkbox" checked={confirmed} onChange={(event) => setConfirmed(event.currentTarget.checked)} disabled={formLocked || hasPending} />
          I confirm this exact ScenePlan target and authored content should be saved as an immutable DEV_ONLY draft.</label>
        <button type="submit" disabled={formLocked || hasPending || !confirmed}>Save immutable storyboard draft</button>
      </form>}
    {unknown && <div>
      <p role="alert">{pendingMatchesCurrentScope
        ? "Save outcome is unknown. Reconcile with the same request identity and unchanged content before editing or creating another edition."
        : "This exact save belongs to another project or revision. Return to its original context to reconcile; it will not be sent to the displayed project."}</p>
      <button type="button" onClick={() => void submit(true)}
        disabled={busy || locked || !pendingMatchesCurrentScope}>Retry exact request to reconcile</button>
    </div>}
    <button type="button" onClick={() => void onRefreshHead()} disabled={busy || locked || unknown} aria-label="Refresh storyboard project head">Refresh exact project head</button>
    <p id="storyboard-status" role="status" aria-live="polite" aria-atomic="true" aria-busy={busy}>{message}</p>
    {result && <article aria-label="Persisted storyboard edition" data-persisted-state="PERSISTED_DRAFT">
      <h4>Persisted immutable draft</h4>
      <dl>
        <div><dt>ScenePlan</dt><dd><code>{result.targetRefs[0]?.identity.scenePlanId}@{result.targetRefs[0]?.identity.semanticVersion}</code></dd></div>
        <div><dt>Project revision</dt><dd><code>{String((result.boundRefs.projectRevisionRef as Record<string, unknown>).revisionId ?? "unknown")}</code></dd></div>
        <div><dt>Durable store receipt</dt><dd><code>{result.ownerReceipt.storeReceiptRef}</code></dd></div>
        <div><dt>Accepted at</dt><dd><time dateTime={result.ownerReceipt.acceptedAt}>{result.ownerReceipt.acceptedAt}</time></dd></div>
      </dl>
      <p>This persisted draft has not been reviewed, approved, rendered, or production admitted.</p>
      <p>Scene order, shot order, exact source versions, STORY timebase, and current bindings were read back from the persisted edition.</p>
      <details>
        <summary>Inspect persisted scene and shot data</summary>
        <pre>{JSON.stringify(result.persistedEdition, null, 2)}</pre>
      </details>
      <section aria-labelledby="storyboard-metadata-readback-title" data-metadata-state={metadataPending ? "LOADING" : sceneGraphObservation?.resolution ?? (metadataError ? "UNKNOWN" : "UNKNOWN")}>
        <h5 id="storyboard-metadata-readback-title">Exact SceneGraph metadata readback</h5>
        {metadataPending ? <p role="status">Reading the same ScenePlan, project revision, timeline, and ordered SceneGraph versions…</p>
          : sceneGraphObservation ? <>
            <p>Resolution: <strong>{sceneGraphObservation.resolution}</strong> · observed at <time dateTime={sceneGraphObservation.observedAt}>{sceneGraphObservation.observedAt}</time></p>
            {sceneGraphObservation.resolution === "RESOLVED_EXACT"
              ? <details><summary>Inspect exact SceneGraph versions and integrity digests</summary><pre>{JSON.stringify(sceneGraphObservation.sceneGraphs, null, 2)}</pre></details>
              : <p>No SceneGraph metadata was resolved. The saved draft and receipt remain valid as a save acknowledgment; do not infer rendering readiness.</p>}
          </> : <p role="status">Resolution: UNKNOWN{metadataError ? ` · ${metadataError}` : " · exact metadata has not been observed"}. The persisted draft receipt is shown above.</p>}
        <p>Source-use rights: UNKNOWN · human review: UNKNOWN · render admission: NOT_ADMITTED.</p>
      </section>
    </article>}
  </section>;
}

function ArtifactSourceRows({ idPrefix, label, sources, availableSources, disabled, onChange }: {
  readonly idPrefix: string;
  readonly label: string;
  readonly sources: readonly SourceDraft[];
  readonly availableSources: readonly DevTimelineSourceVersion[];
  readonly disabled: boolean;
  readonly onChange: (sources: readonly SourceDraft[]) => void;
}): React.ReactElement {
  return <fieldset aria-label={label}>
    <legend>{label}</legend>
    <p>Sources below are exact versions already referenced by clips in the selected timeline. Selecting one copies its reference into the draft; rights remain UNKNOWN.</p>
    {sources.map((source, index) => <div key={`${idPrefix}-${index}`}>
      <label htmlFor={`${idPrefix}-${index}-timeline-source`}>Copy exact source version from selected timeline</label>
      <select id={`${idPrefix}-${index}-timeline-source`} value="" disabled={disabled || availableSources.length === 0}
        onChange={(event) => {
          const selected = availableSources.find((candidate) =>
            JSON.stringify([candidate.artifactId, candidate.artifactVersionId]) === event.currentTarget.value);
          if (selected) onChange(sources.map((item, itemIndex) => itemIndex === index
            ? { artifactId: selected.artifactId, versionId: selected.artifactVersionId } : item));
        }}>
        <option value="">{availableSources.length === 0 ? "No exact source versions in this timeline" : "Choose an existing timeline source…"}</option>
        {availableSources.map((candidate) => <option key={JSON.stringify([candidate.artifactId, candidate.artifactVersionId])}
          value={JSON.stringify([candidate.artifactId, candidate.artifactVersionId])}>
          {candidate.artifactId}@{candidate.artifactVersionId}
        </option>)}
      </select>
      <label htmlFor={`${idPrefix}-${index}-artifact`}>Artifact ID {index + 1}</label>
      <input id={`${idPrefix}-${index}-artifact`} value={source.artifactId} onChange={(event) => {
        const value = event.currentTarget.value;
        onChange(sources.map((item, itemIndex) => itemIndex === index ? { ...item, artifactId: value } : item));
      }} disabled={disabled} required maxLength={128} />
      <label htmlFor={`${idPrefix}-${index}-version`}>Exact artifact version ID {index + 1}</label>
      <input id={`${idPrefix}-${index}-version`} value={source.versionId} onChange={(event) => {
        const value = event.currentTarget.value;
        onChange(sources.map((item, itemIndex) => itemIndex === index ? { ...item, versionId: value } : item));
      }} disabled={disabled} required maxLength={128} />
      <button type="button" onClick={() => onChange(sources.filter((_, itemIndex) => itemIndex !== index))}
        disabled={disabled}>Remove source version</button>
    </div>)}
    <button type="button" onClick={() => onChange([...sources, { artifactId: "", versionId: "" }])}
      disabled={disabled || sources.length >= 4096}>Add exact source version</button>
  </fieldset>;
}
