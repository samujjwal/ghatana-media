import React from "react";
import { DevQualityHostError, type DevQualityHostResponse, type DevQualityPort } from "./dev-quality-optimization-client";

type Json = Record<string, unknown>;
type Phase = "idle" | "running" | "failed";
type ProjectApplyState = Json & {
  projectId: string; timelineId: string; clipId: string; requestId: string;
  applyRevisionId: string; previousRevisionId: string;
};

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const asRecord = (value: unknown): Json => (value && typeof value === "object" && !Array.isArray(value) ? value as Json : {});
const asList = (value: unknown): Json[] => (Array.isArray(value) ? value.map(asRecord) : []);
const text = (value: unknown): string => (value === null || value === undefined ? "—" : String(value));
function readLineage(value: unknown, expectedId: string): Json {
  const lineage = asRecord(value);
  if (lineage.lineageId !== expectedId) {
    throw new DevQualityHostError("INVALID_RESPONSE", 0, "The host returned a different lineage.");
  }
  return lineage;
}

const unknownUndo = () => new DevQualityHostError("OUTCOME_UNKNOWN", 0,
  "The exact undo and restored head could not be verified. Retry undo to reconcile the same request.");

export function readQualityUndo(
  response: DevQualityHostResponse, reread: DevQualityHostResponse,
  expected: { readonly lineageId: string; readonly requestId: string; readonly previousHead: Json },
): Json {
  const receipt = asRecord(response.body);
  const lineage = asRecord(reread.body);
  const sameEvent = (a: Json, b: Json): boolean =>
    typeof a.seq === "number" && Number.isSafeInteger(a.seq) && a.seq > 0 && a.seq === b.seq
    && typeof a.artifactId === "string" && a.artifactId !== "" && a.artifactId === b.artifactId
    && typeof a.artifactVersionId === "string" && a.artifactVersionId !== "" && a.artifactVersionId === b.artifactVersionId
    && a.kind === b.kind;
  const head = asRecord(lineage.head);
  const matchingUndo = asList(lineage.events).filter((event) => event.requestId === expected.requestId);
  const undo = matchingUndo[0];
  if (receipt.schema !== "media.dev.quality-undo.v1" || receipt.scope !== "DEV_ONLY"
    || typeof receipt.replayed !== "boolean" || response.status !== (receipt.replayed ? 200 : 201)
    || receipt.lineageId !== expected.lineageId || lineage.lineageId !== expected.lineageId || reread.status !== 200
    || !sameEvent(asRecord(receipt.undone), expected.previousHead)
    || matchingUndo.length !== 1 || undo?.kind !== "UNDO" || undo.undoesSeq !== expected.previousHead.seq
    || undo.artifactId !== expected.previousHead.artifactId || undo.artifactVersionId !== expected.previousHead.artifactVersionId
    || !sameEvent(head, asRecord(receipt.head))) throw unknownUndo();
  return lineage;
}

export function readOptimization(value: unknown, request: {
  requestId: string; artifactId: string; artifactVersionId: string;
  comparisonBasis?: "SOURCE_RELATIVE_ENCODING_FIDELITY" | "INDEPENDENT_REFERENCE";
  reference?: { artifactId: string; artifactVersionId: string; provenanceRef: string };
  target: { type: string; metric: string; minQuality?: number; maxBytes?: number };
}): Json {
  const body = asRecord(value);
  const report = asRecord(body.report);
  const source = asRecord(report.source);
  const reference = asRecord(report.reference);
  const objective = asRecord(report.objective);
  const objectiveSource = asRecord(objective.source);
  const objectiveReference = asRecord(objective.reference);
  const sourceFidelity = asRecord(report.sourceRelativeEncodingFidelity);
  const legacySchema = report.schema === "media.dev.quality-optimization-report.v1"
    || report.schema === "media.dev.quality-optimization-report.v2";
  const priorV3Schema = report.schema === "media.dev.quality-optimization-report.v3";
  const currentV4Schema = report.schema === "media.dev.quality-optimization-report.v4";
  const legacyWithoutBasis = legacySchema && report.comparisonBasis === undefined
    && objective.comparisonBasis === undefined;
  const comparisonBasis = legacyWithoutBasis ? "INDEPENDENT_REFERENCE"
    : request.comparisonBasis ?? report.comparisonBasis ?? "INDEPENDENT_REFERENCE";
  const sourceRelative = comparisonBasis === "SOURCE_RELATIVE_ENCODING_FIDELITY";
  const attemptRows = asList(report.attempts);
  const resourcePresent = body.resourceConsumption !== undefined;
  const resource = asRecord(body.resourceConsumption);
  const attemptResources = asList(resource.attempts);
  const validResourceRows = attemptRows.every((row, index) => {
    const measured = attemptResources[index];
    return measured !== undefined && measured.attempt === row.attempt
      && Number.isSafeInteger(measured.encodeElapsedMillis) && Number(measured.encodeElapsedMillis) >= 0
      && Number.isSafeInteger(measured.candidateOutputBytes) && measured.candidateOutputBytes === row.bytes
      && Number.isSafeInteger(measured.comparedFrames) && measured.comparedFrames === row.alignedFrames;
  });
  const resourceRowsMatch = resourcePresent && resource.attemptCount === attemptRows.length
    && attemptResources.length === attemptRows.length && validResourceRows
    && Number.isSafeInteger(resource.totalEncodeElapsedMillis)
    && resource.totalEncodeElapsedMillis === attemptResources.reduce((sum, row) => sum + Number(row.encodeElapsedMillis), 0)
    && Number.isSafeInteger(resource.totalCandidateOutputBytes)
    && resource.totalCandidateOutputBytes === attemptResources.reduce((sum, row) => sum + Number(row.candidateOutputBytes), 0)
    && Number.isSafeInteger(resource.peakCandidateOutputBytes)
    && resource.peakCandidateOutputBytes === attemptResources.reduce((peak, row) =>
      Math.max(peak, Number(row.candidateOutputBytes)), 0)
    && Number.isSafeInteger(resource.totalComparedFrames)
    && resource.totalComparedFrames === attemptResources.reduce((sum, row) => sum + Number(row.comparedFrames), 0);
  const legacyResourceMatches = resourceRowsMatch
    && resource.scope === "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA";
  const priorBoundedResourceMatches = resourceRowsMatch
    && resource.scope === "CHILD_SEARCH_AND_DEADLINE_AWARE_CANONICAL_PROVIDER_CALLS";
  const boundedResourceMatches = resourceRowsMatch
    && resource.scope === "CHILD_SEARCH_AND_DEADLINE_AWARE_CANONICAL_PROVIDER_CALLS"
    && resource.maxSearchDurationMillis === 300_000
    && resource.maxConcurrentSearches === 1
    && resource.finalizationReserveMillis === 10_000
    && Number.isSafeInteger(resource.totalSearchElapsedMillis)
    && Number(resource.totalSearchElapsedMillis) >= 0 && Number(resource.totalSearchElapsedMillis) <= 300_000
    && Number.isSafeInteger(resource.maxCandidateStorageBytes) && resource.maxCandidateStorageBytes === 64 * 1024 * 1024
    && Number(resource.totalCandidateOutputBytes) <= Number(resource.maxCandidateStorageBytes);
  const resourceMatches = legacySchema ? (!resourcePresent || legacyResourceMatches)
    : priorV3Schema ? (legacyResourceMatches || priorBoundedResourceMatches) : boundedResourceMatches;
  const basisBindingMatches = legacyWithoutBasis
    ? comparisonBasis === "INDEPENDENT_REFERENCE" && request.reference !== undefined
      && (request.comparisonBasis === undefined || request.comparisonBasis === "INDEPENDENT_REFERENCE")
    : report.comparisonBasis === comparisonBasis && objective.comparisonBasis === comparisonBasis
      && (request.comparisonBasis === undefined || request.comparisonBasis === comparisonBasis);
  const targetMatches = (value: unknown): boolean => {
    const target = asRecord(value);
    return target.type === request.target.type && target.metric === request.target.metric &&
      target.minQuality === request.target.minQuality && target.maxBytes === request.target.maxBytes;
  };
  const refuse = (): never => {
    throw new DevQualityHostError("OUTCOME_UNKNOWN", 0,
      "The response does not match the submitted source, target or chosen attempt. Retry with the same request id to reconcile.");
  };
  const referenceMatches = sourceRelative
    ? report.reference === null && objective.reference === null && objective.referenceProvenanceRef === null
      && asRecord(report.referenceImprovement).status === "UNAVAILABLE"
      && asRecord(report.referenceImprovement).reason === "NO_INDEPENDENT_REFERENCE_SUPPLIED"
      && asRecord(objective.referenceImprovement).status === "UNAVAILABLE"
      && asRecord(objective.referenceImprovement).reason === "NO_INDEPENDENT_REFERENCE_SUPPLIED"
      && sourceFidelity.status === (report.outcome === "SELECTED" ? "MEASURED" : "NOT_EVALUATED")
      && sourceFidelity.reason === (report.outcome === "SELECTED" ? null : "NO_CANDIDATE_SELECTED")
      && (report.outcome === "SELECTED" ? sourceFidelity.candidateArtifactVersionRef !== null
        : sourceFidelity.candidateArtifactVersionRef === null)
      && sourceFidelity.sourceArtifactVersionRef !== null
      && asRecord(sourceFidelity.sourceArtifactVersionRef).artifactId === source.artifactId
      && asRecord(sourceFidelity.sourceArtifactVersionRef).artifactVersionId === source.artifactVersionId
      && asRecord(sourceFidelity.sourceArtifactVersionRef).sha256 === source.sha256
    : request.reference !== undefined
      && reference.artifactId === request.reference.artifactId
      && reference.artifactVersionId === request.reference.artifactVersionId
      && reference.provenanceRef === request.reference.provenanceRef
      && objectiveReference.artifactId === request.reference.artifactId
      && objectiveReference.artifactVersionId === request.reference.artifactVersionId
      && typeof reference.sha256 === "string" && SHA256.test(reference.sha256)
      && typeof objectiveReference.sha256 === "string" && SHA256.test(objectiveReference.sha256)
      && objectiveReference.sha256 === reference.sha256
      && objective.referenceProvenanceRef === request.reference.provenanceRef;
  const reportBasis = report.comparisonBasis ?? "INDEPENDENT_REFERENCE";
  if (body.scope !== "DEV_ONLY" || report.outcome !== body.outcome || !targetMatches(report.target)
      || source.artifactId !== request.artifactId || source.artifactVersionId !== request.artifactVersionId
      || typeof source.sha256 !== "string" || !SHA256.test(source.sha256)
      || reportBasis !== comparisonBasis || !basisBindingMatches
      || !referenceMatches || !resourceMatches
      || objectiveSource.artifactId !== request.artifactId
      || objectiveSource.artifactVersionId !== request.artifactVersionId
      || typeof objectiveSource.sha256 !== "string" || !SHA256.test(objectiveSource.sha256)
      || objectiveSource.sha256 !== source.sha256
      || typeof report.objectiveSha256 !== "string" || !SHA256.test(report.objectiveSha256)
      || typeof asRecord(report.presentationClock).exactPresentationInstantsSha256 !== "string"
      || !Array.isArray(asRecord(report.presentationClock).exactPresentationInstants)
      || (!sourceRelative && (asRecord(report.originalMeasurement).metric !== request.target.metric
        || asRecord(report.originalMeasurement).status !== "OBSERVED"
        || asRecord(report.originalMeasurement).currentness !== "CURRENT"))) return refuse();
  if (body.outcome === "ABSTAINED") {
    if (report.chosenAttempt !== null || body.chosen !== null
      || (sourceRelative && asRecord(report.sourceRelativeEncodingFidelity).candidateArtifactVersionRef !== null)) return refuse();
    const declineCandidate = asRecord(body.declineCandidate);
    if (!sourceRelative && currentV4Schema) {
      const candidateRef = asRecord(report.candidateArtifactVersionRef);
      const candidateLineage = asRecord(declineCandidate.lineage);
      const candidateSource = asRecord(candidateLineage.source);
      const optimization = asRecord(candidateLineage.optimization);
      const measured = asRecord(optimization.measured);
      const declineAttemptIndex = report.declineCandidateAttempt;
      const matches = attemptRows.filter((attempt) => attempt.attempt === declineAttemptIndex);
      const attempt = matches[0];
      const exactCandidate = (value: unknown): boolean => {
        const ref = asRecord(value);
        return ref.artifactId === declineCandidate.artifactId
          && ref.artifactVersionId === declineCandidate.artifactVersionId
          && ref.sha256 === declineCandidate.sha256;
      };
      const validReviewCandidate = report.candidateDisposition === "INELIGIBLE_DECLINE_REVIEW_ONLY"
        && typeof declineAttemptIndex === "number" && Number.isSafeInteger(declineAttemptIndex)
        && matches.length === 1 && attempt?.feasible === false && attempt.status === "OBSERVED"
        && attempt.currentness === "CURRENT" && attempt.qualityMetric === request.target.metric
        && typeof attempt.qualityValue === "number" && Number.isFinite(attempt.qualityValue)
        && attempt.bytes === declineCandidate.sizeBytes && typeof attempt.bytes === "number"
        && Number.isSafeInteger(attempt.bytes) && attempt.bytes > 0
        && exactCandidate(candidateRef) && exactCandidate(attempt.candidateArtifactVersionRef)
        && candidateLineage.requestId === request.requestId
        && candidateLineage.candidateDisposition === "INELIGIBLE_DECLINE_REVIEW_ONLY"
        && candidateSource.artifactId === request.artifactId
        && candidateSource.artifactVersionId === request.artifactVersionId
        && candidateSource.sha256 === source.sha256
        && candidateLineage.comparisonBasis === comparisonBasis
        && candidateLineage.objectiveSha256 === report.objectiveSha256
        && optimization.attempt === declineAttemptIndex && targetMatches(optimization.target)
        && optimization.candidateDisposition === "INELIGIBLE_DECLINE_REVIEW_ONLY"
        && measured.attempt === declineAttemptIndex && measured.bytes === attempt.bytes
        && measured.qualityMetric === attempt.qualityMetric && measured.qualityValue === attempt.qualityValue
        && measured.feasible === false
        && exactCandidate(measured.candidateArtifactVersionRef)
        && candidateLineage.resultSha256 === declineCandidate.sha256
        && typeof declineCandidate.artifactId === "string" && declineCandidate.artifactId.length > 0
        && typeof declineCandidate.artifactVersionId === "string" && declineCandidate.artifactVersionId.length > 0
        && typeof declineCandidate.sha256 === "string" && SHA256.test(declineCandidate.sha256);
      if (!validReviewCandidate) return refuse();
    } else if (body.declineCandidate !== null && body.declineCandidate !== undefined) return refuse();
    return body;
  }
  const chosen = asRecord(body.chosen);
  const candidate = asRecord(report.candidateArtifactVersionRef);
  const lineage = asRecord(chosen.lineage);
  const chosenSource = asRecord(lineage.source);
  const optimization = asRecord(lineage.optimization);
  const attempts = asList(report.attempts).filter((attempt) => attempt.attempt === report.chosenAttempt);
  const attempt = attempts[0];
  const bytes = attempt?.bytes;
  const quality = attempt?.qualityValue;
  const exactCandidateBinding = (value: unknown): boolean => {
    const ref = asRecord(value);
    return ref.artifactId === chosen.artifactId && ref.artifactVersionId === chosen.artifactVersionId
      && ref.sha256 === chosen.sha256;
  };
  const measured = asRecord(optimization.measured);
  const withinTarget = typeof bytes === "number" && Number.isSafeInteger(bytes) && bytes > 0
    && attempt?.qualityMetric === request.target.metric && typeof quality === "number" && Number.isFinite(quality)
    && (request.target.type === "MIN_BYTES_AT_QUALITY"
      ? typeof request.target.minQuality === "number" && quality >= request.target.minQuality
        && typeof source.sizeBytes === "number" && Number.isSafeInteger(source.sizeBytes) && bytes < source.sizeBytes
      : request.target.type === "MAX_QUALITY_UNDER_BYTES"
        && typeof request.target.maxBytes === "number" && bytes <= request.target.maxBytes);
  if (body.outcome !== "SELECTED" || typeof report.chosenAttempt !== "number"
      || lineage.requestId !== request.requestId || chosenSource.artifactId !== request.artifactId
      || chosenSource.artifactVersionId !== request.artifactVersionId || chosenSource.sha256 !== source.sha256
      || candidate.artifactId !== chosen.artifactId || candidate.artifactVersionId !== chosen.artifactVersionId
      || candidate.sha256 !== chosen.sha256
      || !exactCandidateBinding(attempt?.candidateArtifactVersionRef)
      || !exactCandidateBinding(measured.candidateArtifactVersionRef)
      || (sourceRelative && (asRecord(sourceFidelity.candidateArtifactVersionRef).artifactId !== chosen.artifactId
        || asRecord(sourceFidelity.candidateArtifactVersionRef).artifactVersionId !== chosen.artifactVersionId
        || asRecord(sourceFidelity.candidateArtifactVersionRef).sha256 !== chosen.sha256))
      || (legacySchema
        ? ((lineage.comparisonBasis !== undefined && lineage.comparisonBasis !== comparisonBasis)
          || (attempt?.comparisonBasis !== undefined && attempt.comparisonBasis !== comparisonBasis))
        : (lineage.comparisonBasis !== comparisonBasis || attempt?.comparisonBasis !== comparisonBasis))
      || optimization.attempt !== report.chosenAttempt || !targetMatches(optimization.target)
      || attempts.length !== 1 || attempt?.feasible !== true || bytes !== chosen.sizeBytes || !withinTarget
      || (currentV4Schema && report.candidateDisposition !== "TARGET_ELIGIBLE_SUCCESSOR")
      || (currentV4Schema && body.declineCandidate !== null)
      || (currentV4Schema && (measured.attempt !== report.chosenAttempt || measured.bytes !== bytes
        || measured.qualityMetric !== attempt?.qualityMetric || measured.qualityValue !== quality
        || measured.feasible !== true))
      || typeof chosen.sha256 !== "string" || !SHA256.test(chosen.sha256) || lineage.resultSha256 !== chosen.sha256) {
    return refuse();
  }
  return body;
}

/** Exact observed paired row for the submitted source and optimizer-produced candidate against one reference. */
export function readPairedQualityMetricResults(reportValue: unknown, chosenValue: unknown): Json[] {
  const report = asRecord(reportValue);
  const chosen = asRecord(chosenValue);
  const source = asRecord(report.source);
  const reference = asRecord(report.reference);
  const comparisonBasis = report.comparisonBasis ?? "INDEPENDENT_REFERENCE";
  const sourceRelative = comparisonBasis === "SOURCE_RELATIVE_ENCODING_FIDELITY";
  const clock = asRecord(report.presentationClock);
  const originalMeasurement = asRecord(report.originalMeasurement);
  const candidateAttempt = report.outcome === "SELECTED" ? report.chosenAttempt : report.declineCandidateAttempt;
  const attempt = asList(report.attempts).find((row) => row.attempt === candidateAttempt);
  const metric = sourceRelative ? String(attempt?.qualityMetric ?? "")
    : typeof originalMeasurement.metric === "string" ? originalMeasurement.metric : "";
  const originalRawValue = metric === "ssim" ? originalMeasurement.meanSsimY
    : metric === "psnr" ? originalMeasurement.globalPsnrY : undefined;
  if (!metric || !attempt || attempt.qualityMetric !== metric || typeof attempt.qualityValue !== "number"
    || (!sourceRelative && typeof originalRawValue !== "number") || typeof chosen.artifactId !== "string"
    || typeof chosen.artifactVersionId !== "string" || typeof chosen.sha256 !== "string") {
    throw new DevQualityHostError("INVALID_RESPONSE", 0, "The exact paired source and candidate measurements are unavailable.");
  }
  const metricRef = `media.quality.metric.${metric}.luma.v1`;
  return [{
    metricRef,
    metric,
    scope: "LUMA_FRAME_SEQUENCE",
    comparability: "SAME_DECLARED_SCOPE",
    status: "OBSERVED",
    currentness: "CURRENT",
    comparisonBasis,
    methodRef: "media.dev.quality-measurement.luma.v1",
    methodVersion: "1",
    referenceArtifactVersionRef: sourceRelative ? null : {
      artifactId: reference.artifactId, artifactVersionId: reference.artifactVersionId, sha256: reference.sha256,
    },
    objectiveSha256: report.objectiveSha256,
    presentationClock: clock,
    candidateArtifactVersionRef: {
      artifactId: chosen.artifactId, artifactVersionId: chosen.artifactVersionId, sha256: chosen.sha256,
    },
    ...(sourceRelative ? {
      sourceArtifactVersionRef: {
        artifactId: source.artifactId, artifactVersionId: source.artifactVersionId, sha256: source.sha256,
      },
      sourceRelativeFidelity: { rawValue: attempt.qualityValue, status: "OBSERVED", currentness: "CURRENT" },
      referenceImprovement: { status: "UNAVAILABLE", reason: "NO_INDEPENDENT_REFERENCE_SUPPLIED" },
    } : {
      originalArtifactVersionRef: {
        artifactId: source.artifactId, artifactVersionId: source.artifactVersionId, sha256: source.sha256,
      },
      original: { rawValue: originalRawValue, status: "OBSERVED", currentness: "CURRENT" },
      candidate: { rawValue: attempt.qualityValue, status: "OBSERVED", currentness: "CURRENT" },
    }),
  }];
}

const newRequestId = (): string => `opt-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;

export type FrozenProjectCommand<T> = {
  readonly key: string;
  readonly request: T;
  /** True once any response failed to prove whether this owner command took effect. */
  readonly outcomeUnknown: boolean;
};
export type ProjectCommandOperation = "apply" | "undo";

export function canRecordLocalChoice(
  choiceLocked: boolean, choiceInFlight: boolean, pendingProjectCommand: ProjectCommandOperation | null,
): boolean {
  return !choiceLocked && !choiceInFlight && pendingProjectCommand === null;
}

export function canRetryProjectCommand(
  pendingProjectCommand: ProjectCommandOperation | null, requestedOperation: ProjectCommandOperation,
): boolean {
  return pendingProjectCommand === null || pendingProjectCommand === requestedOperation;
}

/** A typed 4xx can prove no effect for a first request; it cannot resolve an earlier unknown attempt. */
export function isDefinitiveProjectNoEffectRejection(error: unknown): boolean {
  return error instanceof DevQualityHostError && error.code !== "OUTCOME_UNKNOWN"
    && error.status >= 400 && error.status < 500 && ![408, 425, 429].includes(error.status);
}

/** Preserve the exact owner request whenever a previous response left its effect uncertain. */
export function transitionProjectCommandFailure<T>(
  current: FrozenProjectCommand<T>, error: unknown,
): { readonly attempt: FrozenProjectCommand<T> | null; readonly definitiveNoEffect: boolean } {
  if (current.outcomeUnknown) return { attempt: current, definitiveNoEffect: false };
  if (isDefinitiveProjectNoEffectRejection(error)) {
    return { attempt: null, definitiveNoEffect: true };
  }
  return { attempt: { ...current, outcomeUnknown: true }, definitiveNoEffect: false };
}

/** Keep the exact owner request across an unknown acknowledgment; changed command identity gets a new request. */
export function freezeProjectCommand<T>(
  current: FrozenProjectCommand<T> | null,
  key: string,
  prefix: "quality-apply-" | "quality-undo-",
  build: (requestId: string) => T,
  requestIdFactory: () => string = newRequestId,
): FrozenProjectCommand<T> {
  if (current?.key === key) return current;
  const requestId = `${prefix}${requestIdFactory()}`;
  return { key, request: build(requestId), outcomeUnknown: false };
}

/**
 * The DEV_ONLY bounded quality optimization panel. It shows exactly what the host measured: every attempt (including the
 * ones that failed the target), the chosen attempt or the typed abstention, the head of the lineage and an undo that
 * restores the previous version. Nothing is computed in the browser and no verdict is colour-only.
 */
export function DevQualityPanel({ quality }: { readonly quality: DevQualityPort }): React.JSX.Element {
  const [requestId, setRequestId] = React.useState(newRequestId);
  const [lineageId, setLineageId] = React.useState("");
  const [artifactId, setArtifactId] = React.useState("");
  const [versionId, setVersionId] = React.useState("");
  const [referenceArtifactId, setReferenceArtifactId] = React.useState("");
  const [referenceVersionId, setReferenceVersionId] = React.useState("");
  const [referenceProvenanceRef, setReferenceProvenanceRef] = React.useState("");
  const [comparisonBasis, setComparisonBasis] = React.useState<"SOURCE_RELATIVE_ENCODING_FIDELITY" | "INDEPENDENT_REFERENCE">("INDEPENDENT_REFERENCE");
  const [goal, setGoal] = React.useState("MIN_BYTES_AT_QUALITY");
  const [metric, setMetric] = React.useState("ssim");
  const [threshold, setThreshold] = React.useState("0.90");
  const [crfMin, setCrfMin] = React.useState("16");
  const [crfMax, setCrfMax] = React.useState("40");
  const [maxAttempts, setMaxAttempts] = React.useState("6");
  const [phase, setPhase] = React.useState<Phase>("idle");
  const [announce, setAnnounce] = React.useState("");
  const [lineageBusy, setLineageBusy] = React.useState(false);
  const [failure, setFailure] = React.useState<{ code: string; message: string } | null>(null);
  const [result, setResult] = React.useState<Json | null>(null);
  const [lineage, setLineage] = React.useState<Json | null>(null);
  const [undoNote, setUndoNote] = React.useState("");
  const [choiceReceipt, setChoiceReceipt] = React.useState<Json | null>(null);
  const [choiceBusy, setChoiceBusy] = React.useState(false);
  const [choiceLockedForSession, setChoiceLockedForSession] = React.useState(false);
  const [projectBusy, setProjectBusy] = React.useState(false);
  const [pendingProjectCommand, setPendingProjectCommand] = React.useState<ProjectCommandOperation | null>(null);
  const [projectId, setProjectId] = React.useState("");
  const [timelineId, setTimelineId] = React.useState("");
  const [clipId, setClipId] = React.useState("");
  const [expectedProjectHead, setExpectedProjectHead] = React.useState("");
  const [projectApply, setProjectApply] = React.useState<ProjectApplyState | null>(null);
  const [projectNote, setProjectNote] = React.useState("");
  const [bounds, setBounds] = React.useState<Json | null>(null);
  const resultTitle = React.useRef<HTMLHeadingElement>(null);
  const lineageTitle = React.useRef<HTMLHeadingElement>(null);

  const undoAttempt = React.useRef<{ key: string; requestId: string } | null>(null);
  const projectApplyAttempt = React.useRef<FrozenProjectCommand<{
    projectId: string; timelineId: string; clipId: string;
    body: { requestId: string; expectedHeadRevisionId: string; choiceReceipt: Json };
  }> | null>(null);
  const projectUndoAttempt = React.useRef<FrozenProjectCommand<{
    projectId: string; timelineId: string; clipId: string;
    body: { requestId: string; expectedHeadRevisionId: string; applyRevisionId: string; previousRevisionId: string;
      applyRequestId: string; choiceReceipt: Json };
  }> | null>(null);
  const choiceReceiptRef = React.useRef<Json | null>(null);
  const choiceLockedRef = React.useRef(false);
  const choiceInFlightRef = React.useRef(false);
  const pendingProjectCommandRef = React.useRef<ProjectCommandOperation | null>(null);
  const focusResult = React.useRef(false);
  const focusLineage = React.useRef(false);
  // Focus moves to a heading only after React has rendered it (a microtask would run before the commit).
  React.useEffect(() => {
    if (focusResult.current && result) { focusResult.current = false; resultTitle.current?.focus(); }
  }, [result]);
  React.useEffect(() => {
    if (focusLineage.current && lineage) { focusLineage.current = false; lineageTitle.current?.focus(); }
  }, [lineage]);

  React.useEffect(() => {
    let live = true;
    quality.status().then((response) => { if (live) setBounds(asRecord(asRecord(response.body).bounds)); }).catch(() => undefined);
    return () => { live = false; };
  }, [quality]);

  const fail = (error: unknown): void => {
    const known = error instanceof DevQualityHostError;
    setFailure({
      code: known ? error.code : "UNEXPECTED",
      message: known ? error.message : "The request failed unexpectedly.",
    });
    setPhase("failed");
    setAnnounce(known ? `Failed: ${error.code}. ${error.message}` : "Failed.");
  };

  const run = async (event: React.FormEvent): Promise<void> => {
    event.preventDefault();
    if (choiceLockedRef.current || pendingProjectCommandRef.current !== null) return;
    if (busy || lineageBusy || choiceBusy || projectBusy) return;
    setFailure(null);
    setResult(null);
    setChoiceReceipt(null);
    setProjectApply(null);
    setProjectNote("");
    if (!OPAQUE_ID.test(requestId) || !OPAQUE_ID.test(lineageId) || !OPAQUE_ID.test(artifactId)
      || !OPAQUE_ID.test(versionId) || (comparisonBasis === "INDEPENDENT_REFERENCE"
        && (!OPAQUE_ID.test(referenceArtifactId) || !OPAQUE_ID.test(referenceVersionId)
          || !OPAQUE_ID.test(referenceProvenanceRef)))) {
      fail(new DevQualityHostError("INVALID_INPUT", 0, "Request and source identifiers are required; independent-reference mode also requires an exact lossless reference."));
      return;
    }
    const numeric = (value: string): number => Number(value);
    const target = goal === "MIN_BYTES_AT_QUALITY"
      ? { type: goal, metric, minQuality: numeric(threshold) }
      : { type: goal, metric, maxBytes: numeric(threshold) };
    setPhase("running");
    setAnnounce("Running the bounded search. Each attempt is a real encode followed by a measurement.");
    try {
      const request = {
        requestId, lineageId, artifactId, artifactVersionId: versionId,
        comparisonBasis,
        ...(comparisonBasis === "INDEPENDENT_REFERENCE" ? { reference: { artifactId: referenceArtifactId,
          artifactVersionId: referenceVersionId, provenanceRef: referenceProvenanceRef } } : {}), target,
        search: { crfMin: numeric(crfMin), crfMax: numeric(crfMax), maxAttempts: numeric(maxAttempts) },
      };
      const response = await quality.optimize(request);
      const body = readOptimization(response.body, request);
      const lin = body.lineage === undefined ? null : readLineage(body.lineage, lineageId);
      setResult(body);
      setLineage(lin);
      setPhase("idle");
      setUndoNote("");
      setAnnounce(body.outcome === "SELECTED"
        ? `Selected attempt ${text(asRecord(body.report).chosenAttempt)} of ${asList(asRecord(body.report).attempts).length}.`
        : body.declineCandidate
          ? "No attempt met the target. One exact measured candidate is available for an explicit decline choice only; nothing is selected and the head did not move."
          : "No attempt met the target within the bounds. Nothing was chosen and the head did not move.");
      setRequestId(newRequestId());
      focusResult.current = true;
    } catch (error) {
      fail(error);
    }
  };

  const recordChoice = async (choice: "SELECT_SUCCESSOR" | "DECLINE_SUCCESSOR"): Promise<void> => {
    const reportArtifact = asRecord(result && asRecord(result.reportArtifact));
    if (!result || typeof reportArtifact.artifactId !== "string"
      || typeof reportArtifact.artifactVersionId !== "string"
      || (choice === "SELECT_SUCCESSOR" && result.outcome !== "SELECTED")
      || !canRecordLocalChoice(choiceLockedRef.current, choiceInFlightRef.current, pendingProjectCommandRef.current)
      || choiceBusy || projectBusy || choiceReceiptRef.current !== null) return;
    const selectedOutcome = result.outcome === "SELECTED";
    const candidate = asRecord(selectedOutcome ? result.chosen : result.declineCandidate);
    if (typeof candidate.artifactId !== "string" || typeof candidate.artifactVersionId !== "string"
      || typeof candidate.sha256 !== "string") return;
    choiceInFlightRef.current = true;
    setFailure(null);
    setChoiceBusy(true);
    try {
      const response = await quality.localChoice(reportArtifact.artifactId, {
        reportArtifactVersionId: reportArtifact.artifactVersionId, choice,
      });
      const receipt = asRecord(response.body);
      const reportRef = asRecord(receipt.reportArtifactVersionRef);
      const originalRef = asRecord(receipt.originalArtifactVersionRef);
      const candidateRef = asRecord(receipt.candidateArtifactVersionRef);
      const selectedRef = asRecord(receipt.selectedArtifactVersionRef);
      const declinedCandidateRef = asRecord(receipt.declinedCandidateArtifactVersionRef);
      const expectedMetricResults = readPairedQualityMetricResults(asRecord(result.report), candidate);
      if (receipt.schema !== "media.dev.quality-successor-choice.local.v1" || receipt.scope !== "DEV_ONLY"
        || receipt.choice !== choice || receipt.effect !== "LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION"
        || receipt.comparisonBasis !== asRecord(result.report).comparisonBasis
        || reportRef.artifactId !== reportArtifact.artifactId
        || reportRef.artifactVersionId !== reportArtifact.artifactVersionId
        || !Array.isArray(receipt.metricRefs) || !Array.isArray(receipt.metricResults)
        || JSON.stringify(receipt.metricRefs) !== JSON.stringify(expectedMetricResults.map((row) => row.metricRef))
        || JSON.stringify(receipt.metricResults) !== JSON.stringify(expectedMetricResults)
        || originalRef.artifactId !== artifactId || originalRef.artifactVersionId !== versionId
        || candidateRef.artifactId !== candidate.artifactId
        || candidateRef.artifactVersionId !== candidate.artifactVersionId
        || candidateRef.sha256 !== candidate.sha256
        || (choice === "SELECT_SUCCESSOR" && selectedRef.artifactVersionId !== candidateRef.artifactVersionId)
        || (choice === "SELECT_SUCCESSOR" && receipt.declinedCandidateArtifactVersionRef !== null)
        || (choice === "DECLINE_SUCCESSOR" && (receipt.selectedArtifactVersionRef !== null
          || declinedCandidateRef.artifactId !== candidate.artifactId
          || declinedCandidateRef.artifactVersionId !== candidate.artifactVersionId
          || declinedCandidateRef.sha256 !== candidate.sha256))) {
        throw new DevQualityHostError("INVALID_RESPONSE", 0, "The host returned a choice for a different measured report.");
      }
      choiceReceiptRef.current = receipt;
      choiceLockedRef.current = true;
      setChoiceLockedForSession(true);
      setChoiceReceipt(receipt);
      setProjectApply(null);
      projectApplyAttempt.current = null;
      projectUndoAttempt.current = null;
      setProjectNote(choice === "SELECT_SUCCESSOR"
        ? "Local choice recorded. No project changed. Apply is a separate project command."
        : "Local decline recorded. No project changed.");
      setAnnounce(choice === "SELECT_SUCCESSOR" ? "Local selection recorded. No project changed." : "Local decline recorded. No project changed.");
    } catch (error) {
      fail(error);
    } finally {
      choiceInFlightRef.current = false;
      setChoiceBusy(false);
    }
  };

  const setPendingProjectOperation = (operation: ProjectCommandOperation | null): void => {
    pendingProjectCommandRef.current = operation;
    setPendingProjectCommand(operation);
  };

  const handleProjectCommandFailure = (operation: ProjectCommandOperation, error: unknown): void => {
    let hadUnknownOutcome = false;
    let definitiveNoEffect = false;
    if (operation === "apply") {
      const current = projectApplyAttempt.current;
      if (current !== null) {
        hadUnknownOutcome = current.outcomeUnknown;
        const transition = transitionProjectCommandFailure(current, error);
        projectApplyAttempt.current = transition.attempt;
        definitiveNoEffect = transition.definitiveNoEffect;
      }
    } else {
      const current = projectUndoAttempt.current;
      if (current !== null) {
        hadUnknownOutcome = current.outcomeUnknown;
        const transition = transitionProjectCommandFailure(current, error);
        projectUndoAttempt.current = transition.attempt;
        definitiveNoEffect = transition.definitiveNoEffect;
      }
    }
    const hasAttempt = operation === "apply" ? projectApplyAttempt.current !== null : projectUndoAttempt.current !== null;
    if (!hasAttempt) {
      if (!definitiveNoEffect) setPendingProjectOperation(operation);
      else setPendingProjectOperation(null);
      if (definitiveNoEffect) {
        setProjectNote("The host explicitly rejected this command without an effect. Correct the project details before trying again.");
      } else {
        setProjectNote(`Outcome is unresolved. Retry the exact ${operation} request to reconcile it; project identity is locked until then.`);
      }
    } else if (definitiveNoEffect) {
      setPendingProjectOperation(null);
      setProjectNote("The host explicitly rejected this command without an effect. Correct the project details before trying again.");
    } else {
      setPendingProjectOperation(operation);
      setProjectNote(hadUnknownOutcome && isDefinitiveProjectNoEffectRejection(error)
        ? `The retry was rejected, but an earlier ${operation} attempt may have committed. Retry the exact request to reconcile it; project identity remains locked.`
        : `Outcome is unresolved. Retry the exact ${operation} request to reconcile it; project identity is locked until then.`);
    }
    fail(error);
  };

  const applyProjectChoice = async (): Promise<void> => {
    if (!choiceReceipt || choiceReceipt.choice !== "SELECT_SUCCESSOR" || projectBusy
      || !canRetryProjectCommand(pendingProjectCommandRef.current, "apply")) return;
    if (![projectId, timelineId, clipId, expectedProjectHead].every((value) => OPAQUE_ID.test(value))) {
      fail(new DevQualityHostError("INVALID_INPUT", 0, "Enter the exact project, timeline, clip, and current project head."));
      return;
    }
    const key = JSON.stringify([projectId, timelineId, clipId, expectedProjectHead, choiceReceipt.receiptDigest]);
    const projectAttempt = pendingProjectCommandRef.current === "apply" && projectApplyAttempt.current
      ? projectApplyAttempt.current
      : freezeProjectCommand(projectApplyAttempt.current, key, "quality-apply-", (requestId) => ({
        projectId, timelineId, clipId,
        body: { requestId, expectedHeadRevisionId: expectedProjectHead, choiceReceipt },
      }));
    projectApplyAttempt.current = projectAttempt;
    const { projectId: targetProjectId, timelineId: targetTimelineId, clipId: targetClipId, body: request } = projectAttempt.request;
    setPendingProjectOperation("apply");
    setFailure(null);
    setProjectBusy(true);
    try {
      const response = await quality.applyProject(targetProjectId, targetTimelineId, targetClipId, request);
      const applied = asRecord(response.body);
      if (applied.schema !== "media.dev.quality-project-apply.v1" || applied.scope !== "DEV_ONLY"
        || typeof applied.requestId !== "string" || applied.requestId !== request.requestId
        || applied.choiceDigest !== choiceReceipt.receiptDigest
        || typeof applied.applyRevisionId !== "string" || typeof applied.previousRevisionId !== "string") {
        throw new DevQualityHostError("OUTCOME_UNKNOWN", 0, "The exact project apply receipt could not be reconciled.");
      }
      setProjectApply({ ...applied, projectId: targetProjectId, timelineId: targetTimelineId, clipId: targetClipId,
        requestId: applied.requestId, applyRevisionId: applied.applyRevisionId,
        previousRevisionId: applied.previousRevisionId });
      projectApplyAttempt.current = null;
      setPendingProjectOperation(null);
      setProjectNote(`Applied in project revision ${applied.applyRevisionId}. The J-19 local choice remains unchanged.`);
      setAnnounce("The selected candidate was applied to the exact project clip.");
    } catch (error) {
      handleProjectCommandFailure("apply", error);
    } finally {
      setProjectBusy(false);
    }
  };

  const undoProjectChoice = async (): Promise<void> => {
    if (!choiceReceipt || !projectApply || projectBusy
      || !canRetryProjectCommand(pendingProjectCommandRef.current, "undo")) return;
    const applyProjectId = typeof projectApply.projectId === "string" ? projectApply.projectId : projectId;
    const applyTimelineId = typeof projectApply.timelineId === "string" ? projectApply.timelineId : timelineId;
    const applyClipId = typeof projectApply.clipId === "string" ? projectApply.clipId : clipId;
    const key = JSON.stringify([applyProjectId, applyTimelineId, applyClipId, projectApply.applyRevisionId,
      projectApply.previousRevisionId, projectApply.requestId, choiceReceipt.receiptDigest]);
    const projectAttempt = pendingProjectCommandRef.current === "undo" && projectUndoAttempt.current
      ? projectUndoAttempt.current
      : freezeProjectCommand(projectUndoAttempt.current, key, "quality-undo-", (requestId) => ({
        projectId: applyProjectId, timelineId: applyTimelineId, clipId: applyClipId,
        body: {
          requestId, expectedHeadRevisionId: projectApply.applyRevisionId,
          applyRevisionId: projectApply.applyRevisionId, previousRevisionId: projectApply.previousRevisionId,
          applyRequestId: projectApply.requestId, choiceReceipt,
        },
      }));
    projectUndoAttempt.current = projectAttempt;
    const { projectId: targetProjectId, timelineId: targetTimelineId, clipId: targetClipId, body: request } = projectAttempt.request;
    setPendingProjectOperation("undo");
    setFailure(null);
    setProjectBusy(true);
    try {
      const response = await quality.undoProject(targetProjectId, targetTimelineId, targetClipId, request);
      const undone = asRecord(response.body);
      if (undone.schema !== "media.dev.quality-project-undo.v1" || undone.scope !== "DEV_ONLY"
        || undone.requestId !== request.requestId || undone.applyRevisionId !== projectApply.applyRevisionId
        || undone.previousRevisionId !== projectApply.previousRevisionId
        || typeof undone.restoredRevisionId !== "string") {
        throw new DevQualityHostError("OUTCOME_UNKNOWN", 0, "The exact project undo receipt could not be reconciled.");
      }
      setProjectNote(`Restored through project revision ${undone.restoredRevisionId}.`);
      setProjectApply(null);
      projectUndoAttempt.current = null;
      setPendingProjectOperation(null);
      setExpectedProjectHead(undone.restoredRevisionId);
      setAnnounce("The exact project apply was undone through the project owner.");
    } catch (error) {
      handleProjectCommandFailure("undo", error);
    } finally {
      setProjectBusy(false);
    }
  };

  const cancel = async (): Promise<void> => {
    try {
      await quality.cancel(requestId);
      setAnnounce("Cancellation requested; the running encode is being stopped.");
    } catch (error) {
      fail(error);
    }
  };

  const openLineage = async (): Promise<void> => {
    setFailure(null);
    setLineageBusy(true);
    try {
      const response = await quality.getLineage(lineageId);
      setLineage(readLineage(response.body, lineageId));
      setUndoNote("");
      setAnnounce("Lineage loaded.");
      focusLineage.current = true;
    } catch (error) {
      fail(error);
    } finally {
      setLineageBusy(false);
    }
  };

  const undo = async (): Promise<void> => {
    setFailure(null);
    const loadedId = lineage?.lineageId;
    const head = asRecord(lineage?.head);
    if (typeof loadedId !== "string" || typeof head.artifactVersionId !== "string" || lineage?.undoable !== true) return;
    const key = JSON.stringify([loadedId, head.seq, head.artifactId, head.artifactVersionId]);
    if (undoAttempt.current?.key !== key) undoAttempt.current = { key, requestId: `undo-${newRequestId()}` };
    const requestId = undoAttempt.current.requestId;
    setLineageBusy(true);
    setUndoNote("");
    try {
      const response = await quality.undo(loadedId, {
        requestId,
        expectedHeadArtifactVersionId: head.artifactVersionId,
      });
      const reread = await quality.getLineage(loadedId).catch(() => { throw unknownUndo(); });
      const observed = readQualityUndo(response, reread, { lineageId: loadedId, requestId, previousHead: head });
      undoAttempt.current = null;
      const restoredVersion = text(asRecord(observed.head).artifactVersionId);
      setLineage(observed);
      setUndoNote(`Undone: the head is again ${restoredVersion}.`);
      setAnnounce(`Undone. The head is again version ${restoredVersion}.`);
      focusLineage.current = true;
    } catch (error) {
      fail(error);
    } finally {
      setLineageBusy(false);
    }
  };

  const report = asRecord(result?.report);
  const sourceRelativeComparison = report.comparisonBasis === "SOURCE_RELATIVE_ENCODING_FIDELITY";
  const boundComparisonBasis = typeof report.comparisonBasis === "string" ? report.comparisonBasis
    : report.reference !== null && report.reference !== undefined ? "INDEPENDENT_REFERENCE (legacy report)" : "Unknown";
  const referenceImprovement = asRecord(report.referenceImprovement);
  const resourceConsumption = asRecord(result?.resourceConsumption);
  const resourceForAttempt = (attemptId: unknown): Json =>
    asList(resourceConsumption.attempts).find((row) => row.attempt === attemptId) ?? {};
  const attempts = asList(report.attempts);
  const chosenIndex = typeof report.chosenAttempt === "number" ? report.chosenAttempt : null;
  const declineCandidateIndex = typeof report.declineCandidateAttempt === "number"
    ? report.declineCandidateAttempt : null;
  const chosen = asRecord(result?.chosen);
  const declineCandidate = asRecord(result?.declineCandidate);
  const hasDeclineReviewCandidate = result?.outcome === "ABSTAINED"
    && typeof declineCandidate.artifactId === "string";
  const candidateForChoice = result?.outcome === "SELECTED" ? chosen : declineCandidate;
  const hasChoiceCandidate = result?.outcome === "SELECTED" || hasDeclineReviewCandidate;
  const pairedMetricResults = hasChoiceCandidate
    ? readPairedQualityMetricResults(report, candidateForChoice) : [];
  const head = asRecord(lineage?.head);
  const events = asList(lineage?.events);
  const minQualityGoal = goal === "MIN_BYTES_AT_QUALITY";
  const busy = phase === "running";

  return (
    <section className="quality" aria-labelledby="quality-title">
      <h2 id="quality-title">Bounded quality optimization</h2>
      <p aria-live="polite" role="status" data-quality-status>{announce}</p>
      {bounds ? <p className="quality-hint" data-quality-bounds>Host bounds: at most {text(bounds.maxAttempts)} attempts, CRF {text(bounds.crfFloor)} to {text(bounds.crfCeiling)}, {text(bounds.maxFrames)} frames.</p> : null}
      <form onSubmit={(event) => { void run(event); }} aria-describedby="quality-help">
        <p id="quality-help" className="quality-hint">Choose source-relative encoding fidelity or comparison against an independent lossless reference. Source-relative results measure candidate fidelity only and cannot establish reference improvement.</p>
        <fieldset disabled={pendingProjectCommand !== null || choiceBusy}>
          <legend>Source</legend>
          <div className="quality-field"><label htmlFor="quality-lineage">Lineage id</label><input id="quality-lineage" value={lineageId} onChange={(e) => setLineageId(e.target.value)} required autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-artifact">Video artifact id</label><input id="quality-artifact" value={artifactId} onChange={(e) => setArtifactId(e.target.value)} required autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-version">Video artifact version id</label><input id="quality-version" value={versionId} onChange={(e) => setVersionId(e.target.value)} required autoComplete="off" /></div>
        </fieldset>
        <fieldset disabled={pendingProjectCommand !== null || choiceBusy}>
          <legend>Comparison basis</legend>
          <div className="quality-field"><label htmlFor="quality-comparison-basis">Measure candidate against</label>
            <select id="quality-comparison-basis" value={comparisonBasis} onChange={(e) => setComparisonBasis(e.target.value as typeof comparisonBasis)}>
              <option value="SOURCE_RELATIVE_ENCODING_FIDELITY">Exact source (encoding fidelity)</option>
              <option value="INDEPENDENT_REFERENCE">Independent lossless reference</option>
            </select></div>
        </fieldset>
        {comparisonBasis === "INDEPENDENT_REFERENCE" ? <fieldset disabled={pendingProjectCommand !== null || choiceBusy}>
          <legend>Independent lossless reference</legend>
          <div className="quality-field"><label htmlFor="quality-reference-artifact">Reference artifact id</label><input id="quality-reference-artifact" value={referenceArtifactId} onChange={(e) => setReferenceArtifactId(e.target.value)} required autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-reference-version">Reference artifact version id</label><input id="quality-reference-version" value={referenceVersionId} onChange={(e) => setReferenceVersionId(e.target.value)} required autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-reference-provenance">Reference provenance reference</label><input id="quality-reference-provenance" value={referenceProvenanceRef} onChange={(e) => setReferenceProvenanceRef(e.target.value)} required autoComplete="off" /></div>
        </fieldset> : null}
        <fieldset disabled={pendingProjectCommand !== null || choiceBusy}>
          <legend>Target</legend>
          <div className="quality-field"><label htmlFor="quality-goal">Goal</label>
            <select id="quality-goal" value={goal} onChange={(e) => { setGoal(e.target.value); setThreshold(e.target.value === "MIN_BYTES_AT_QUALITY" ? (metric === "ssim" ? "0.90" : "35") : "200000"); }}>
              <option value="MIN_BYTES_AT_QUALITY">Smallest file at a minimum quality</option>
              <option value="MAX_QUALITY_UNDER_BYTES">Best quality within a byte budget</option>
            </select></div>
          <div className="quality-field"><label htmlFor="quality-metric">Quality metric</label>
            <select id="quality-metric" value={metric} onChange={(e) => { setMetric(e.target.value); if (minQualityGoal) setThreshold(e.target.value === "ssim" ? "0.90" : "35"); }}>
              <option value="ssim">Luma SSIM (0.5 to 0.9999)</option>
              <option value="psnr">Luma PSNR in dB (20 to 80)</option>
            </select></div>
          <div className="quality-field"><label htmlFor="quality-threshold">{minQualityGoal ? "Minimum quality" : "Maximum bytes"}</label>
            <input id="quality-threshold" value={threshold} onChange={(e) => setThreshold(e.target.value)} required inputMode="decimal" autoComplete="off" /></div>
        </fieldset>
        <fieldset disabled={pendingProjectCommand !== null || choiceBusy}>
          <legend>Search bounds</legend>
          <div className="quality-field"><label htmlFor="quality-crf-min">Lowest CRF to try</label><input id="quality-crf-min" value={crfMin} onChange={(e) => setCrfMin(e.target.value)} required inputMode="numeric" autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-crf-max">Highest CRF to try</label><input id="quality-crf-max" value={crfMax} onChange={(e) => setCrfMax(e.target.value)} required inputMode="numeric" autoComplete="off" /></div>
          <div className="quality-field"><label htmlFor="quality-attempts">Maximum attempts</label><input id="quality-attempts" value={maxAttempts} onChange={(e) => setMaxAttempts(e.target.value)} required inputMode="numeric" autoComplete="off" /></div>
        </fieldset>
        <div>
          <button type="submit" disabled={busy || lineageBusy || choiceLockedForSession || pendingProjectCommand !== null}>Run search</button>{" "}
          <button type="button" onClick={() => { void cancel(); }} disabled={!busy}>Cancel search</button>{" "}
          <button type="button" onClick={() => { void openLineage(); }} disabled={busy || lineageBusy || lineageId.length === 0}>Open lineage</button>
        </div>
      </form>
      {failure ? <div className="quality-failure" role="alert" data-quality-failure><p><strong>{failure.code}</strong></p><p>{failure.message}</p></div> : null}
      {result ? (
        <div className="quality-result" data-quality-result data-outcome={text(result.outcome)}>
          <h3 id="quality-result-title" tabIndex={-1} ref={resultTitle}>{result.outcome === "SELECTED" ? `Selected attempt ${text(chosenIndex)}` : "Abstained: no attempt met the target"}</h3>
          <p data-quality-summary>{result.outcome === "SELECTED"
            ? `The chosen attempt is a new immutable version; the source is untouched.`
            : hasDeclineReviewCandidate
              ? `Reason ${text(report.abstainReason)}. The measured candidate is ineligible and is retained only for explicit decline review. Nothing was selected and the head did not move.`
              : `Reason ${text(report.abstainReason)}. Nothing was chosen and the head did not move.`}
            {" "}Search stopped: {text(report.stopReason)}. {result.replayed === true ? "This is a replay of an earlier identical request." : ""}</p>
          <dl data-quality-comparison-summary>
            <dt>Comparison basis</dt><dd>{boundComparisonBasis}</dd>
            <dt>Independent-reference improvement</dt><dd>{text(referenceImprovement.status)}
              {referenceImprovement.reason ? ` · ${text(referenceImprovement.reason)}` : ""}</dd>
            <dt>Total encode time</dt><dd>{text(resourceConsumption.totalEncodeElapsedMillis)} ms</dd>
            <dt>Total candidate bytes</dt><dd>{text(resourceConsumption.totalCandidateOutputBytes)}</dd>
            <dt>Decoded frame comparisons</dt><dd>{text(resourceConsumption.totalComparedFrames)}</dd>
          </dl>
          <div className="quality-scroll" role="region" aria-label="Attempts table, scrollable" tabIndex={0}>
            <table data-attempt-table>
              <caption>Every attempt, in the order it was run</caption>
              <thead><tr><th scope="col">#</th><th scope="col">CRF</th><th scope="col">Bytes</th><th scope="col">Encode ms</th><th scope="col">Size vs source</th><th scope="col">SSIM</th><th scope="col">PSNR dB</th><th scope="col">Verdict</th><th scope="col">Choice status</th></tr></thead>
              <tbody>
                {attempts.map((attempt) => (
                  <tr key={text(attempt.attempt)} data-attempt={text(attempt.attempt)} data-crf={text(attempt.crf)} data-feasible={text(attempt.feasible)} data-chosen={String(attempt.attempt === chosenIndex)} data-decline-review-candidate={String(hasDeclineReviewCandidate && attempt.attempt === declineCandidateIndex)}>
                    <th scope="row">{text(attempt.attempt)}</th>
                    <td>{text(attempt.crf)}</td><td>{text(attempt.bytes)}</td>
                    <td>{text(resourceForAttempt(attempt.attempt).encodeElapsedMillis)}</td><td>{text(attempt.sizeRatioVsSource)}</td>
                    <td>{text(attempt.meanSsimY)}</td><td>{text(attempt.globalPsnrY)}</td>
                    <td>{text(attempt.verdict)}</td><td>{attempt.attempt === chosenIndex ? "Chosen" : hasDeclineReviewCandidate && attempt.attempt === declineCandidateIndex ? "Decline review only" : "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {result.outcome === "SELECTED" ? (
            <dl data-quality-chosen>
              <dt>Chosen artifact id</dt><dd data-chosen-artifact>{text(chosen.artifactId)}</dd>
              <dt>Chosen version</dt><dd data-chosen-version>{text(chosen.artifactVersionId)}</dd>
              <dt>Chosen size</dt><dd>{text(chosen.sizeBytes)} bytes</dd>
              <dt>Chosen SHA-256</dt><dd><code>{text(chosen.sha256)}</code></dd>
              <dt>Report artifact</dt><dd data-report-artifact>{text(asRecord(result.reportArtifact).artifactId)}</dd>
            </dl>
          ) : hasDeclineReviewCandidate ? (
            <dl data-quality-decline-candidate>
              <dt>Decline review candidate artifact id</dt><dd data-decline-candidate-artifact>{text(declineCandidate.artifactId)}</dd>
              <dt>Candidate version</dt><dd data-decline-candidate-version>{text(declineCandidate.artifactVersionId)}</dd>
              <dt>Candidate size</dt><dd>{text(declineCandidate.sizeBytes)} bytes</dd>
              <dt>Candidate SHA-256</dt><dd><code>{text(declineCandidate.sha256)}</code></dd>
              <dt>Report artifact</dt><dd data-report-artifact>{text(asRecord(result.reportArtifact).artifactId)}</dd>
            </dl>
          ) : <p>Report artifact <code data-report-artifact>{text(asRecord(result.reportArtifact).artifactId)}</code></p>}
          {hasChoiceCandidate ? (
            <section aria-label="Local successor choice" data-local-choice>
              <h4>{hasDeclineReviewCandidate ? "Decline the measured candidate" : "Choose the measured candidate"}</h4>
              <p>{hasDeclineReviewCandidate
                ? "This candidate missed the declared target and is retained only to identify what the user explicitly declines. It is not eligible for selection; no project changed. "
                : "The explicit choice is local-only and does not change a project or stored version. "}{sourceRelativeComparison
                ? "These measurements show candidate fidelity to the exact source; independent-reference improvement is unavailable."
                : "Review these exact paired observations first; no difference or winner is inferred."}</p>
              <dl data-quality-pair-refs>
                <dt>Original source</dt><dd>{text(asRecord(report.source).artifactId)} · {text(asRecord(report.source).artifactVersionId)}</dd>
                <dt>{sourceRelativeComparison ? "Reference comparison" : "Independent reference"}</dt><dd>{sourceRelativeComparison
                  ? "Unavailable for source-relative fidelity" : `${text(asRecord(report.reference).artifactId)} · ${text(asRecord(report.reference).artifactVersionId)}`}</dd>
                <dt>Measured candidate</dt><dd>{text(candidateForChoice.artifactId)} · {text(candidateForChoice.artifactVersionId)}</dd>
                <dt>Objective digest</dt><dd><code>{text(report.objectiveSha256)}</code></dd>
                <dt>Presentation clock digest</dt><dd><code>{text(asRecord(report.presentationClock).exactPresentationInstantsSha256)}</code></dd>
              </dl>
              <div className="quality-scroll" role="region" aria-label="Exact paired metric observations" tabIndex={0}>
                <table data-quality-metric-results>
                  <caption>{sourceRelativeComparison
                    ? "Observed candidate fidelity to the exact source; reference improvement is unavailable"
                    : "Observed original and candidate values against the same exact reference"}</caption>
                  <thead><tr><th scope="col">Metric / scope</th><th scope="col">Method</th>
                    <th scope="col">{sourceRelativeComparison ? "Independent reference" : "Reference version"}</th>
                    <th scope="col">{sourceRelativeComparison ? "Source version / basis" : "Original version / observed value"}</th>
                    <th scope="col">{sourceRelativeComparison ? "Candidate version / source-relative fidelity" : "Candidate version / observed value"}</th><th scope="col">PTS clock</th></tr></thead>
                  <tbody>{pairedMetricResults.map((row) => (
                    <tr key={text(row.metricRef)} data-metric-ref={text(row.metricRef)}>
                      <td>{text(row.metric)} · {text(row.scope)}</td><td>{text(row.methodRef)} v{text(row.methodVersion)}</td>
                      <td>{sourceRelativeComparison ? "Not supplied" : <code>{text(asRecord(row.referenceArtifactVersionRef).artifactVersionId)}</code>}</td>
                      <td>{sourceRelativeComparison
                        ? <><code>{text(asRecord(row.sourceArtifactVersionRef).artifactVersionId)}</code> · exact source basis</>
                        : <><code>{text(asRecord(row.originalArtifactVersionRef).artifactVersionId)}</code> · {text(asRecord(row.original).rawValue)}</>}</td>
                      <td><code>{text(asRecord(row.candidateArtifactVersionRef).artifactVersionId)}</code> · {text(asRecord(sourceRelativeComparison ? row.sourceRelativeFidelity : row.candidate).rawValue)}</td>
                      <td><code>{text(asRecord(row.presentationClock).exactPresentationInstantsSha256)}</code></td>
                    </tr>
                  ))}</tbody>
                </table>
              </div>
              {!hasDeclineReviewCandidate ? <><button type="button" onClick={() => { void recordChoice("SELECT_SUCCESSOR"); }} disabled={choiceBusy || projectBusy || choiceLockedForSession || pendingProjectCommand !== null}>Select this measured candidate</button>{" "}</> : null}
              <button type="button" onClick={() => { void recordChoice("DECLINE_SUCCESSOR"); }} disabled={choiceBusy || projectBusy || choiceLockedForSession || pendingProjectCommand !== null}>Decline this candidate</button>
              {choiceReceipt ? <p data-local-choice-result role="status">{text(choiceReceipt.choice)} · LOCAL_ONLY · no project changed. This choice is fixed for this page session.</p> : null}
            </section>
          ) : null}
        </div>
      ) : null}
      {choiceReceipt?.choice === "SELECT_SUCCESSOR" ? (
        <section className="quality-project-followup" aria-label="Separate project apply command" data-project-followup>
          <h3>Optional project follow-up</h3>
          <p>This authenticated command is a separate confirmation after the local choice. It replaces only the exact clip source and checks current project membership, source-use policy, and PROCESSING rights.</p>
          <fieldset disabled={projectBusy || pendingProjectCommand !== null || projectApply !== null}
            data-project-identity={pendingProjectCommand || projectApply ? "locked" : "editable"}>
            <legend>Exact project target</legend>
            <div className="quality-field"><label htmlFor="quality-project-id">Project id</label><input id="quality-project-id" value={projectId} onChange={(e) => setProjectId(e.target.value)} autoComplete="off" /></div>
            <div className="quality-field"><label htmlFor="quality-timeline-id">Timeline id</label><input id="quality-timeline-id" value={timelineId} onChange={(e) => setTimelineId(e.target.value)} autoComplete="off" /></div>
            <div className="quality-field"><label htmlFor="quality-clip-id">Stable clip occurrence id</label><input id="quality-clip-id" value={clipId} onChange={(e) => setClipId(e.target.value)} autoComplete="off" /></div>
            <div className="quality-field"><label htmlFor="quality-project-head">Expected current project head revision</label><input id="quality-project-head" value={expectedProjectHead} onChange={(e) => setExpectedProjectHead(e.target.value)} autoComplete="off" /></div>
          </fieldset>
          {!projectApply ? <button type="button" onClick={() => { void applyProjectChoice(); }} disabled={projectBusy || !canRetryProjectCommand(pendingProjectCommand, "apply")}>
            {pendingProjectCommand === "apply" ? "Retry exact apply to reconcile" : "Apply selected candidate to this exact clip"}</button>
            : <button type="button" onClick={() => { void undoProjectChoice(); }} disabled={projectBusy || !canRetryProjectCommand(pendingProjectCommand, "undo")}>
              {pendingProjectCommand === "undo" ? "Retry exact undo to reconcile" : "Undo this exact project apply"}</button>}
          <p data-project-followup-result role="status" aria-live="polite">{projectNote}</p>
          {projectApply ? <dl data-project-apply-receipt>
            <dt>Previous project revision</dt><dd>{text(projectApply.previousRevisionId)}</dd>
            <dt>Applied project revision</dt><dd>{text(projectApply.applyRevisionId)}</dd>
            <dt>Project owner request id</dt><dd><code>{text(projectApply.ownerRequestId)}</code></dd>
          </dl> : null}
        </section>
      ) : null}
      {lineage ? (
        <div className="quality-lineage" data-quality-lineage>
          <h3 id="quality-lineage-title" tabIndex={-1} ref={lineageTitle}>Lineage head</h3>
          <dl>
            <dt>Lineage id</dt><dd data-loaded-lineage>{text(lineage.lineageId)}</dd>
            <dt>Head version</dt><dd data-head-version>{text(head.artifactVersionId)}</dd>
            <dt>Head artifact</dt><dd data-head-artifact>{text(head.artifactId)}</dd>
            <dt>Head kind</dt><dd data-head-kind>{text(head.kind)}</dd>
            <dt>Undo available</dt><dd data-undoable>{lineage.undoable === true ? "Yes" : "No"}</dd>
          </dl>
          <p data-undo-note role="status" aria-live="polite">{undoNote}</p>
          <button type="button" onClick={() => { void undo(); }} disabled={busy || lineageBusy || lineage.undoable !== true}>Undo to the previous version</button>
          <div className="quality-scroll" role="region" aria-label="Head history, scrollable" tabIndex={0}>
            <table data-event-table>
              <caption>Head history (append-only)</caption>
              <thead><tr><th scope="col">Seq</th><th scope="col">Kind</th><th scope="col">Version</th></tr></thead>
              <tbody>{events.map((event) => (<tr key={text(event.seq)} data-seq={text(event.seq)} data-kind={text(event.kind)}><th scope="row">{text(event.seq)}</th><td>{text(event.kind)}</td><td><code>{text(event.artifactVersionId)}</code></td></tr>))}</tbody>
            </table>
          </div>
        </div>
      ) : null}
    </section>
  );
}
