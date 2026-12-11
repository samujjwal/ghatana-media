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
  return {
    scope: "DEV_ONLY", outcome: "SELECTED",
    report: { outcome: "SELECTED", source, reference, target: reportTarget,
      objective: { source: { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId },
        reference: { artifactId: reference.artifactId, artifactVersionId: reference.artifactVersionId } },
      objectiveSha256: "d".repeat(64), originalMeasurement: { metric: reportTarget.metric, status: "OBSERVED",
        currentness: "CURRENT", meanSsimY: 0.91, globalPsnrY: 34.5 },
      presentationClock: { exactPresentationInstants: ["0/1", "1/25"], exactPresentationInstantsSha256: "e".repeat(64) },
      candidateArtifactVersionRef: { artifactId: "candidate", artifactVersionId: "candidate-v1", sha256 },
      chosenAttempt: 1, attempts: [{ attempt: 1, feasible: true, bytes: 100, qualityMetric: reportTarget.metric, qualityValue: 0.95 }] },
    chosen: { artifactId: "candidate", artifactVersionId: "candidate-v1", sizeBytes: 100, sha256,
      lineage: { requestId: request.requestId, source, resultSha256: sha256,
      optimization: { attempt: 1, target: lineageTarget } } },
  };
}

describe("quality optimization comparison evidence", () => {
  it("accepts a selection measured against the submitted target", () => {
    const response = selected();
    expect(readOptimization(response, request)).toBe(response);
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
