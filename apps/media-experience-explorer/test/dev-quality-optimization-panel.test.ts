import { describe, expect, it } from "vitest";
import { DevQualityHostError } from "../src/dev-quality-optimization-client";
import { canRecordLocalChoice, canRetryProjectCommand, freezeProjectCommand, isDefinitiveProjectNoEffectRejection,
  type FrozenProjectCommand, readOptimization, readPairedQualityMetricResults, readQualityUndo,
  transitionProjectCommandFailure } from "../src/dev-quality-optimization-panel";

const source = { artifactId: "source", artifactVersionId: "source-v1", sha256: "a".repeat(64), sizeBytes: 200 };
const reference = { artifactId: "reference", artifactVersionId: "reference-v1", sha256: "c".repeat(64), provenanceRef: "fixture.reference.v1" };
const target = { type: "MIN_BYTES_AT_QUALITY", metric: "ssim", minQuality: 0.9 };
const request = { requestId: "request-1", ...source, reference: {
  artifactId: reference.artifactId, artifactVersionId: reference.artifactVersionId,
  provenanceRef: reference.provenanceRef,
}, target };

function selected(reportTarget: { type: string; metric: string; minQuality?: number; maxBytes?: number } = target,
  lineageTarget = reportTarget) {
  const sha256 = "b".repeat(64);
  const candidateArtifactVersionRef = { artifactId: "candidate", artifactVersionId: "candidate-v1", sha256 };
  const sourceRef = { ...source };
  const referenceRef = { ...reference };
  return {
    scope: "DEV_ONLY", outcome: "SELECTED",
    report: { schema: "media.dev.quality-optimization-report.v2", outcome: "SELECTED", source: sourceRef,
      reference: referenceRef, target: reportTarget,
      objective: { source: { ...sourceRef },
        reference: { ...referenceRef }, referenceProvenanceRef: referenceRef.provenanceRef },
      objectiveSha256: "d".repeat(64), originalMeasurement: { metric: reportTarget.metric, status: "OBSERVED",
        currentness: "CURRENT", meanSsimY: 0.91, globalPsnrY: 34.5 },
      presentationClock: { exactPresentationInstants: ["0/1", "1/25"], exactPresentationInstantsSha256: "e".repeat(64) },
      candidateArtifactVersionRef,
      chosenAttempt: 1, attempts: [{ attempt: 1, feasible: true, bytes: 100, alignedFrames: 2,
        qualityMetric: reportTarget.metric, qualityValue: 0.95, candidateArtifactVersionRef }] },
    resourceConsumption: { scope: "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA",
      attempts: [{ attempt: 1, encodeElapsedMillis: 12, candidateOutputBytes: 100, comparedFrames: 2 }],
      attemptCount: 1, totalEncodeElapsedMillis: 12, totalCandidateOutputBytes: 100,
      peakCandidateOutputBytes: 100, totalComparedFrames: 2 },
    chosen: { artifactId: "candidate", artifactVersionId: "candidate-v1", sizeBytes: 100, sha256,
      lineage: { requestId: request.requestId, source: { ...sourceRef }, resultSha256: sha256,
      optimization: { attempt: 1, target: lineageTarget, measured: { candidateArtifactVersionRef } } } },
  };
}

function abstainedWithDeclineReviewCandidate() {
  const response = selected();
  const candidate = response.chosen;
  const candidateRef = response.report.candidateArtifactVersionRef;
  const attempt = { ...response.report.attempts[0]!, feasible: false, qualityValue: 0.8,
    meanSsimY: 0.8, verdict: "BELOW_QUALITY_TARGET",
    status: "OBSERVED", currentness: "CURRENT" };
  const report = {
    ...response.report,
    schema: "media.dev.quality-optimization-report.v4",
    comparisonBasis: "INDEPENDENT_REFERENCE",
    objective: { ...response.report.objective, comparisonBasis: "INDEPENDENT_REFERENCE" },
    outcome: "ABSTAINED",
    chosenAttempt: null,
    declineCandidateAttempt: 1,
    candidateDisposition: "INELIGIBLE_DECLINE_REVIEW_ONLY",
    abstainReason: "NO_ATTEMPT_MET_TARGET",
    attempts: [attempt],
  };
  const candidateLineage = {
    requestId: request.requestId,
    source: { ...source },
    resultSha256: candidate.sha256,
    comparisonBasis: "INDEPENDENT_REFERENCE",
    candidateDisposition: "INELIGIBLE_DECLINE_REVIEW_ONLY",
    objectiveSha256: report.objectiveSha256,
    optimization: { attempt: 1, target, candidateDisposition: "INELIGIBLE_DECLINE_REVIEW_ONLY",
      measured: { ...attempt, candidateArtifactVersionRef: candidateRef } },
  };
  const declineCandidate = { ...candidate, lineage: candidateLineage };
  attempt.candidateArtifactVersionRef = candidateRef;
  return {
    ...response,
    outcome: "ABSTAINED",
    chosen: null,
    declineCandidate,
    report,
    resourceConsumption: {
      ...response.resourceConsumption,
      scope: "CHILD_SEARCH_AND_DEADLINE_AWARE_CANONICAL_PROVIDER_CALLS",
      totalSearchElapsedMillis: 250,
      maxSearchDurationMillis: 300_000,
      maxConcurrentSearches: 1,
      finalizationReserveMillis: 10_000,
      maxCandidateStorageBytes: 64 * 1024 * 1024,
    },
  };
}

describe("quality optimization comparison evidence", () => {
  it("accepts a selection measured against the submitted target", () => {
    const response = selected();
    expect(readOptimization(response, request)).toBe(response);
  });

  it("retains an exact measured ineligible candidate for explicit decline only", () => {
    const response = abstainedWithDeclineReviewCandidate();
    expect(readOptimization(response, request)).toBe(response);
    expect(readPairedQualityMetricResults(response.report, response.declineCandidate)).toMatchObject([{
      candidateArtifactVersionRef: response.report.candidateArtifactVersionRef,
      originalArtifactVersionRef: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
        sha256: source.sha256 },
      candidate: { rawValue: 0.8, status: "OBSERVED", currentness: "CURRENT" },
    }]);

    const fabricated = abstainedWithDeclineReviewCandidate();
    fabricated.declineCandidate.lineage.optimization.measured.candidateArtifactVersionRef.sha256 = "f".repeat(64);
    expect(() => readOptimization(fabricated, request))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const selectedIneligible = abstainedWithDeclineReviewCandidate();
    selectedIneligible.report.attempts[0]!.feasible = true;
    expect(() => readOptimization(selectedIneligible, request))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it.each([
    ["goal", { ...target, type: "MAX_QUALITY_UNDER_BYTES" }],
    ["metric", { ...target, metric: "psnr" }],
    ["threshold", { ...target, minQuality: 0.8 }],
  ])("withholds a report or selection with a different %s", (_field, mismatch) => {
    expect(() => readOptimization(selected(mismatch, target), request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    expect(() => readOptimization(selected(target, mismatch), request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("binds both exact source and reference versions into the pinned objective", () => {
    const mismatch = selected();
    mismatch.report.reference = { ...reference, artifactVersionId: "reference-v2" };
    expect(() => readOptimization(mismatch, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const mismatchedObjective = selected();
    mismatchedObjective.report.objective.reference.artifactVersionId = "reference-v2";
    expect(() => readOptimization(mismatchedObjective, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const mismatchedObjectiveDigest = selected();
    mismatchedObjectiveDigest.report.objective.reference.sha256 = "f".repeat(64);
    expect(() => readOptimization(mismatchedObjectiveDigest, request))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const mismatchedObjectiveProvenance = selected();
    mismatchedObjectiveProvenance.report.objective.referenceProvenanceRef = "different.provenance";
    expect(() => readOptimization(mismatchedObjectiveProvenance, request))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const mismatchedProvenance = selected();
    mismatchedProvenance.report.reference.provenanceRef = "different.provenance";
    expect(() => readOptimization(mismatchedProvenance, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it.each([
    ["missing report digest", (response: ReturnType<typeof selected>) => {
      Reflect.deleteProperty(response.report.reference, "sha256");
    }],
    ["malformed report digest", (response: ReturnType<typeof selected>) => {
      response.report.reference.sha256 = "not-a-sha256";
    }],
    ["missing objective digest", (response: ReturnType<typeof selected>) => {
      Reflect.deleteProperty(response.report.objective.reference, "sha256");
    }],
    ["malformed objective digest", (response: ReturnType<typeof selected>) => {
      response.report.objective.reference.sha256 = "f".repeat(63);
    }],
    ["missing objective source digest", (response: ReturnType<typeof selected>) => {
      Reflect.deleteProperty(response.report.objective.source, "sha256");
    }],
    ["malformed objective source digest", (response: ReturnType<typeof selected>) => {
      response.report.objective.source.sha256 = "g".repeat(64);
    }],
  ] as const)("rejects an invalid pinned %s", (_case, corrupt) => {
    const response = selected();
    corrupt(response);
    expect(() => readOptimization(response, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("requires v3 comparison basis to agree across the report, objective, selected attempt and lineage", () => {
    const response = selected();
    response.report.schema = "media.dev.quality-optimization-report.v3";
    response.report.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.report.objective.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.report.attempts[0]!.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.chosen.lineage.comparisonBasis = "INDEPENDENT_REFERENCE";
    expect(readOptimization(response, { ...request, comparisonBasis: "INDEPENDENT_REFERENCE" })).toBe(response);

    const mismatchedAttempt = selected();
    mismatchedAttempt.report.schema = "media.dev.quality-optimization-report.v3";
    mismatchedAttempt.report.comparisonBasis = "INDEPENDENT_REFERENCE";
    mismatchedAttempt.report.objective.comparisonBasis = "INDEPENDENT_REFERENCE";
    mismatchedAttempt.report.attempts[0]!.comparisonBasis = "SOURCE_RELATIVE_ENCODING_FIDELITY";
    mismatchedAttempt.chosen.lineage.comparisonBasis = "INDEPENDENT_REFERENCE";
    expect(() => readOptimization(mismatchedAttempt,
      { ...request, comparisonBasis: "INDEPENDENT_REFERENCE" }))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));

    const mismatchedLineage = selected();
    mismatchedLineage.report.schema = "media.dev.quality-optimization-report.v3";
    mismatchedLineage.report.comparisonBasis = "INDEPENDENT_REFERENCE";
    mismatchedLineage.report.objective.comparisonBasis = "INDEPENDENT_REFERENCE";
    mismatchedLineage.report.attempts[0]!.comparisonBasis = "INDEPENDENT_REFERENCE";
    mismatchedLineage.chosen.lineage.comparisonBasis = "SOURCE_RELATIVE_ENCODING_FIDELITY";
    expect(() => readOptimization(mismatchedLineage,
      { ...request, comparisonBasis: "INDEPENDENT_REFERENCE" }))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("rejects current reports with inconsistent per-attempt resource totals", () => {
    const response = selected();
    response.report.schema = "media.dev.quality-optimization-report.v3";
    response.report.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.report.objective.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.report.attempts[0]!.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.chosen.lineage.comparisonBasis = "INDEPENDENT_REFERENCE";
    response.resourceConsumption.totalEncodeElapsedMillis = 13;
    expect(() => readOptimization(response, { ...request, comparisonBasis: "INDEPENDENT_REFERENCE" }))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("requires resource accounting for v3 while preserving v1/v2 readback", () => {
    const current = selected();
    current.report.schema = "media.dev.quality-optimization-report.v3";
    current.report.comparisonBasis = "INDEPENDENT_REFERENCE";
    current.report.objective.comparisonBasis = "INDEPENDENT_REFERENCE";
    current.report.attempts[0]!.comparisonBasis = "INDEPENDENT_REFERENCE";
    current.chosen.lineage.comparisonBasis = "INDEPENDENT_REFERENCE";
    Reflect.deleteProperty(current, "resourceConsumption");
    expect(() => readOptimization(current, { ...request, comparisonBasis: "INDEPENDENT_REFERENCE" }))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));

    const legacy = selected();
    Reflect.deleteProperty(legacy, "resourceConsumption");
    expect(readOptimization(legacy, request)).toBe(legacy);

    const malformedLegacy = selected();
    malformedLegacy.resourceConsumption.totalComparedFrames += 1;
    expect(() => readOptimization(malformedLegacy, request))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it.each([
    ["attempt binding differs", (response: ReturnType<typeof selected>) => {
      response.report.attempts[0]!.candidateArtifactVersionRef.sha256 = "f".repeat(64);
    }],
    ["attempt binding is missing", (response: ReturnType<typeof selected>) => {
      Reflect.deleteProperty(response.report.attempts[0]!, "candidateArtifactVersionRef");
    }],
    ["lineage measured binding differs", (response: ReturnType<typeof selected>) => {
      response.chosen.lineage.optimization.measured.candidateArtifactVersionRef.artifactVersionId = "candidate-v2";
    }],
    ["lineage measured binding is missing", (response: ReturnType<typeof selected>) => {
      Reflect.deleteProperty(response.chosen.lineage.optimization.measured, "candidateArtifactVersionRef");
    }],
  ] as const)("withholds a selected candidate when its %s", (_case, corrupt) => {
    const response = selected();
    corrupt(response);
    expect(() => readOptimization(response, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("shows the exact source and candidate metric rows against the same reference without a derived delta", () => {
    const response = selected();
    const rows = readPairedQualityMetricResults(response.report, response.chosen);
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({
      metric: "ssim", scope: "LUMA_FRAME_SEQUENCE", methodVersion: "1",
      referenceArtifactVersionRef: { artifactId: reference.artifactId, artifactVersionId: reference.artifactVersionId },
      originalArtifactVersionRef: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId },
      candidateArtifactVersionRef: { artifactId: "candidate", artifactVersionId: "candidate-v1" },
      original: { rawValue: 0.91, status: "OBSERVED", currentness: "CURRENT" },
      candidate: { rawValue: 0.95, status: "OBSERVED", currentness: "CURRENT" },
    });
    expect(rows[0]).not.toHaveProperty("delta");
    expect(rows[0]).not.toHaveProperty("winner");
  });

  it("accepts source-relative fidelity only when reference comparison is explicitly unavailable", () => {
    const candidateRef = { artifactId: "candidate", artifactVersionId: "candidate-v1", sha256: "b".repeat(64) };
    const response = {
      scope: "DEV_ONLY", outcome: "SELECTED",
      report: {
        schema: "media.dev.quality-optimization-report.v3", outcome: "SELECTED",
        comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY", source, reference: null,
        target, objective: { comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY", source,
          reference: null, referenceProvenanceRef: null, referenceImprovement: { status: "UNAVAILABLE",
            reason: "NO_INDEPENDENT_REFERENCE_SUPPLIED" } },
        objectiveSha256: "d".repeat(64), referenceImprovement: { status: "UNAVAILABLE",
          reason: "NO_INDEPENDENT_REFERENCE_SUPPLIED" },
        sourceRelativeEncodingFidelity: { status: "MEASURED", reason: null, sourceArtifactVersionRef: source,
          candidateArtifactVersionRef: candidateRef },
        presentationClock: { exactPresentationInstants: ["0/1", "1/25"],
          exactPresentationInstantsSha256: "e".repeat(64) },
        chosenAttempt: 1, attempts: [{ attempt: 1, comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY",
          feasible: true, bytes: 100, alignedFrames: 2,
          qualityMetric: "ssim", qualityValue: 0.95,
          candidateArtifactVersionRef: candidateRef }],
        candidateArtifactVersionRef: candidateRef,
      },
      chosen: { artifactId: candidateRef.artifactId, artifactVersionId: candidateRef.artifactVersionId,
        sizeBytes: 100, sha256: candidateRef.sha256,
        lineage: { requestId: "request-1", source, comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY",
          resultSha256: candidateRef.sha256, optimization: { attempt: 1, target,
            measured: { candidateArtifactVersionRef: candidateRef } } } },
      resourceConsumption: { scope: "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA",
        attempts: [{ attempt: 1, encodeElapsedMillis: 12, candidateOutputBytes: 100, comparedFrames: 2 }],
        attemptCount: 1, totalEncodeElapsedMillis: 12, totalCandidateOutputBytes: 100,
        peakCandidateOutputBytes: 100, totalComparedFrames: 2 },
    };
    const sourceRequest = { requestId: "request-1", artifactId: source.artifactId,
      artifactVersionId: source.artifactVersionId, comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY" as const,
      target };
    expect(readOptimization(response, sourceRequest)).toBe(response);
    const rows = readPairedQualityMetricResults(response.report, response.chosen);
    expect(rows).toMatchObject([{
      comparisonBasis: "SOURCE_RELATIVE_ENCODING_FIDELITY", referenceArtifactVersionRef: null,
      sourceArtifactVersionRef: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
        sha256: source.sha256 },
      candidateArtifactVersionRef: candidateRef,
      sourceRelativeFidelity: { rawValue: 0.95, status: "OBSERVED", currentness: "CURRENT" },
      referenceImprovement: { status: "UNAVAILABLE", reason: "NO_INDEPENDENT_REFERENCE_SUPPLIED" },
    }]);
    expect(rows[0]).not.toHaveProperty("original");
    expect(rows[0]).not.toHaveProperty("delta");

    const abstention = { ...response, outcome: "ABSTAINED", chosen: null,
      resourceConsumption: { scope: "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA", attempts: [], attemptCount: 0,
        totalEncodeElapsedMillis: 0, totalCandidateOutputBytes: 0, peakCandidateOutputBytes: 0,
        totalComparedFrames: 0 },
      report: { ...response.report, outcome: "ABSTAINED", chosenAttempt: null, attempts: [],
        candidateArtifactVersionRef: null, sourceRelativeEncodingFidelity: {
          ...response.report.sourceRelativeEncodingFidelity, status: "NOT_EVALUATED",
          reason: "NO_CANDIDATE_SELECTED", candidateArtifactVersionRef: null,
        } },
    };
    expect(readOptimization(abstention, sourceRequest)).toBe(abstention);

    const mismatched = { ...response, report: { ...response.report, reference } };
    expect(() => readOptimization(mismatched, sourceRequest))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const unbound = { ...response, report: { ...response.report, objective: {
      ...response.report.objective, comparisonBasis: "INDEPENDENT_REFERENCE",
    } } };
    expect(() => readOptimization(unbound, sourceRequest))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    const missingObjectiveBasis = { ...response, report: { ...response.report, objective: {
      ...response.report.objective,
    } } };
    Reflect.deleteProperty(missingObjectiveBasis.report.objective, "comparisonBasis");
    expect(() => readOptimization(missingObjectiveBasis, sourceRequest))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it.each([
    { qualityMetric: "psnr" },
    { qualityValue: 0.89 },
    { bytes: source.sizeBytes },
  ])("withholds falsely feasible selected comparisons (%j)", (invalid) => {
    const response = selected();
    Object.assign(response.report.attempts[0]!, invalid);
    response.chosen.sizeBytes = response.report.attempts[0]!.bytes;
    expect(() => readOptimization(response, request)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("withholds a falsely feasible selection above the submitted byte budget", () => {
    const budget = { type: "MAX_QUALITY_UNDER_BYTES", metric: "ssim", maxBytes: 99 };
    const response = selected(budget, budget);
    expect(() => readOptimization(response, { ...request, target: budget }))
      .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });

  it("binds a byte-budget abstention to the submitted budget", () => {
    const budget = { type: "MAX_QUALITY_UNDER_BYTES", metric: "psnr", maxBytes: 50 };
    const budgetRequest = { ...request, target: budget };
    const response = selected(budget);
    response.outcome = "ABSTAINED";
    response.chosen = null;
    response.report.outcome = "ABSTAINED";
    response.report.chosenAttempt = null;
    response.report.attempts = [];
    response.resourceConsumption = { scope: "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA", attempts: [],
      attemptCount: 0, totalEncodeElapsedMillis: 0, totalCandidateOutputBytes: 0,
      peakCandidateOutputBytes: 0, totalComparedFrames: 0 };
    expect(readOptimization(response, budgetRequest)).toBe(response);
    const mismatch = { ...response, report: { ...response.report, target: { ...budget, maxBytes: 100 } } };
    expect(() => readOptimization(mismatch, budgetRequest)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });
});


describe("quality undo readback", () => {
  const lineageId = "lineage-1";
  const requestId = "undo-1";
  const previousHead = { seq: 2, kind: "APPLY", artifactId: "chosen", artifactVersionId: "av-chosen" };
  const restored = { seq: 1, kind: "BASE", artifactId: "source", artifactVersionId: "av-source" };
  const undo = { ...previousHead, seq: 3, kind: "UNDO", undoesSeq: 2, requestId };
  const expected = { lineageId, requestId, previousHead };
  const ack = { status: 201, body: { schema: "media.dev.quality-undo.v1", scope: "DEV_ONLY",
    replayed: false, lineageId, undone: previousHead, head: restored } };
  const read = { status: 200, body: { lineageId, head: restored, events: [restored, previousHead, undo] } };

  it("accepts an exact newly committed undo or same-key replay", () => {
    expect(readQualityUndo(ack, read, expected)).toBe(read.body);
    expect(readQualityUndo({ status: 200, body: { ...ack.body, replayed: true } }, read, expected)).toBe(read.body);
  });

  it("withholds success for a changed head, missing undo, wrong request or wrong prior artifact", () => {
    for (const row of [
      { ...read.body, head: previousHead },
      { ...read.body, events: [restored, previousHead] },
      { ...read.body, events: [restored, previousHead, { ...undo, requestId: "different-undo" }] },
      { ...read.body, events: [restored, previousHead, { ...undo, artifactId: "different-artifact" }] },
    ]) {
      expect(() => readQualityUndo(ack, { status: 200, body: row }, expected))
        .toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
    }
  });
});

describe("separate project command retry identity", () => {
  it.each([
    ["apply", "quality-apply-", { expectedHeadRevisionId: "head-1", choiceReceipt: { receiptDigest: "digest-1" } }],
    ["undo", "quality-undo-", { expectedHeadRevisionId: "apply-rev", applyRevisionId: "apply-rev",
      previousRevisionId: "parent-rev", applyRequestId: "apply-request", choiceReceipt: { receiptDigest: "digest-1" } }],
  ] as const)("retries a lost %s acknowledgment with the identical request ID and payload", async (_operation, prefix, fields) => {
    let generated = 0;
    let attempt: FrozenProjectCommand<Record<string, unknown>> | null = null;
    const sent: Array<Record<string, unknown>> = [];
    const route = { projectId: "project-1", timelineId: "timeline-1", clipId: "clip-1" };
    const sendWithLostFirstAck = async (request: Record<string, unknown>): Promise<void> => {
      sent.push(request);
      if (sent.length === 1) throw new Error("OUTCOME_UNKNOWN: response was lost after owner commit");
    };
    const makeAttempt = (): void => {
      attempt = freezeProjectCommand(attempt, "exact-command-key", prefix, (requestId) => ({
        ...route, body: { requestId, ...fields },
      }),
        () => `fixed-${++generated}`);
    };

    makeAttempt();
    await expect(sendWithLostFirstAck(attempt!.request)).rejects.toThrow("OUTCOME_UNKNOWN");
    makeAttempt();
    await sendWithLostFirstAck(attempt!.request);

    expect(generated).toBe(1);
    expect(sent).toHaveLength(2);
    expect(sent[1]).toEqual(sent[0]);
    expect(sent[0]).toMatchObject({ ...route, body: fields });
    expect((sent[0]?.body as Record<string, unknown>).requestId).toBe(`${prefix}fixed-1`);
  });

  it.each(["apply", "undo"] as const)("keeps a frozen %s locked after an unknown acknowledgment followed by a typed 4xx", (operation) => {
    const prefix = operation === "apply" ? "quality-apply-" : "quality-undo-";
    const request = { requestId: `${prefix}fixed`, expectedHeadRevisionId: "head-1", choiceDigest: "choice-1" };
    const initial: FrozenProjectCommand<typeof request> = {
      key: "exact-command-key", request, outcomeUnknown: false,
    };

    const unknown = transitionProjectCommandFailure(initial, new Error("response lost after owner commit"));
    expect(unknown.definitiveNoEffect).toBe(false);
    expect(unknown.attempt).toMatchObject({ key: initial.key, request, outcomeUnknown: true });
    const unresolved = unknown.attempt!;

    const retryRejected = transitionProjectCommandFailure(
      unresolved, new DevQualityHostError("PROJECT_AUTHORITY_REVOKED", 403, "retry denied"),
    );
    expect(retryRejected.definitiveNoEffect).toBe(false);
    expect(retryRejected.attempt).toBe(unresolved);
    expect(retryRejected.attempt?.request).toBe(request);
    expect(canRetryProjectCommand(operation, operation)).toBe(true);
    expect(canRetryProjectCommand(operation, operation === "apply" ? "undo" : "apply")).toBe(false);
    expect(canRecordLocalChoice(false, false, operation)).toBe(false);

    const sameKeyRetry = freezeProjectCommand(retryRejected.attempt, initial.key, prefix, () => ({
      requestId: "new-id-must-not-be-used", expectedHeadRevisionId: "changed-head", choiceDigest: "changed-choice",
    }));
    expect(sameKeyRetry).toBe(unresolved);
    expect(sameKeyRetry.request).toEqual(request);
  });
});

describe("quality panel command locks", () => {
  it("locks local choice after a receipt and during an in-flight command", () => {
    expect(canRecordLocalChoice(false, false, null)).toBe(true);
    expect(canRecordLocalChoice(true, false, null)).toBe(false);
    expect(canRecordLocalChoice(false, true, null)).toBe(false);
    expect(canRecordLocalChoice(false, false, "apply")).toBe(false);
  });

  it("allows only retrying the unresolved project operation and classifies explicit no-effect rejection", () => {
    expect(canRetryProjectCommand("apply", "apply")).toBe(true);
    expect(canRetryProjectCommand("apply", "undo")).toBe(false);
    expect(canRetryProjectCommand("undo", "undo")).toBe(true);
    expect(canRetryProjectCommand(null, "apply")).toBe(true);
    expect(isDefinitiveProjectNoEffectRejection(new DevQualityHostError("QUALITY_APPLY_HEAD_MOVED", 409, "stale"))).toBe(true);
    expect(isDefinitiveProjectNoEffectRejection(new DevQualityHostError("OUTCOME_UNKNOWN", 0, "unknown"))).toBe(false);
    expect(isDefinitiveProjectNoEffectRejection(new DevQualityHostError("INTERNAL_ERROR", 500, "server error"))).toBe(false);
    expect(isDefinitiveProjectNoEffectRejection(new DevQualityHostError("REQUEST_TIMEOUT", 408, "timed out"))).toBe(false);
  });
});
