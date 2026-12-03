import { describe, expect, it } from "vitest";
import { readOptimization } from "../src/dev-quality-optimization-panel";

const source = { artifactId: "source", artifactVersionId: "source-v1", sha256: "a".repeat(64), sizeBytes: 200 };
const target = { type: "MIN_BYTES_AT_QUALITY", metric: "ssim", minQuality: 0.9 };
const request = { requestId: "request-1", ...source, target };

function selected(reportTarget: { type: string; metric: string; minQuality?: number; maxBytes?: number } = target,
  lineageTarget = reportTarget) {
  const sha256 = "b".repeat(64);
  return {
    scope: "DEV_ONLY", outcome: "SELECTED",
    report: { outcome: "SELECTED", source, target: reportTarget, chosenAttempt: 1, attempts: [{ attempt: 1, feasible: true, bytes: 100, qualityMetric: reportTarget.metric, qualityValue: 0.95 }] },
    chosen: { sizeBytes: 100, sha256, lineage: { requestId: request.requestId, source, resultSha256: sha256,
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
    const response = {
      scope: "DEV_ONLY", outcome: "ABSTAINED", chosen: null,
      report: { outcome: "ABSTAINED", source, target: budget, chosenAttempt: null },
    };
    expect(readOptimization(response, budgetRequest)).toBe(response);
    const mismatch = { ...response, report: { ...response.report, target: { ...budget, maxBytes: 100 } } };
    expect(() => readOptimization(mismatch, budgetRequest)).toThrow(expect.objectContaining({ code: "OUTCOME_UNKNOWN" }));
  });
});
