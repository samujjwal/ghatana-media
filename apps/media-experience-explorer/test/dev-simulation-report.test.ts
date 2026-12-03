import { createHash } from "node:crypto";
import { expect, it, vi } from "vitest";
import { parseSimulationView, readRegisteredSimulationReport } from "../src/dev-simulation-panel";

it("uses the exact registered report on both submission and reopen and withholds substituted constraints", async () => {
  const source = { outcome: "COMPLETED", verification: { constraints: [
    { id: "position-limit", observable: "POSITION_X", aggregate: "MAX", op: "LE", limitSi: 1, observedSi: 0.5, satisfied: true },
  ] } };
  const bytes = new TextEncoder().encode(JSON.stringify(source));
  const artifact = { artifactId: "simulation-1", artifactVersionId: "av1_result", contentType: "application/json",
    sizeBytes: bytes.length, sha256: createHash("sha256").update(bytes).digest("hex") };
  const readArtifactContent = vi.fn(async () => ({ status: 200, contentType: "application/json", bytes }));
  const port = { readArtifactContent };
  await expect(readRegisteredSimulationReport(port, artifact, source, "submitted")).resolves.toEqual(source);
  expect(readArtifactContent).toHaveBeenCalledWith(expect.objectContaining({
    artifactId: artifact.artifactId, artifactVersionId: artifact.artifactVersionId, sha256: artifact.sha256,
  }));

  const inconsistent = structuredClone(source);
  inconsistent.verification.constraints[0]!.observedSi = 5;
  await expect(readRegisteredSimulationReport(port, artifact, inconsistent, "submitted"))
    .rejects.toMatchObject({ code: "OUTCOME_UNKNOWN" });
  await expect(readRegisteredSimulationReport(port, artifact, inconsistent, "reopened"))
    .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
});


it("accepts an abstention only when its failed constraint is named and actually violated", () => {
  const requestId = "request-1";
  const scenarioSha256 = "a".repeat(64);
  const declared = { id: "position-limit", observable: "POSITION_X", aggregate: "MAX", op: "LE", limitSi: 1 };
  const reason = { code: "CONSTRAINT_VIOLATED", path: "$.constraints[0]", message: "Declared constraint failed",
    details: { constraintId: declared.id, observable: declared.observable, aggregate: declared.aggregate,
      op: declared.op, limitSi: declared.limitSi, observedSi: 1.5 } };
  const body = {
    scope: "DEV_ONLY", simulationId: "simulation-1", outcome: "ABSTAINED",
    resultArtifact: { artifactId: "simulation-1", artifactVersionId: "av1_result", contentType: "application/json",
      sizeBytes: 200, sha256: "b".repeat(64) },
    lineage: { kind: "SIMULATION_RESULT", scope: "DEV_ONLY", requestId, scenarioSha256, outcome: "ABSTAINED" },
    result: { outcome: "ABSTAINED", requestId, scenarioSha256, scenario: { constraints: [declared] }, reasons: [reason] },
  };
  expect(parseSimulationView(body, { requestId }).outcome).toBe("ABSTAINED");

  for (const details of [
    { ...reason.details, observedSi: 1 },
    { ...reason.details, constraintId: "other-constraint" },
    { ...reason.details, limitSi: 0.5 },
  ]) {
    expect(() => parseSimulationView({ ...body, result: { ...body.result, reasons: [{ ...reason, details }] } }, { requestId }))
      .toThrow(expect.objectContaining({ code: "INVALID_RESPONSE" }));
  }
  expect(() => parseSimulationView({
    ...body, result: { ...body.result, reasons: [{ ...reason, path: "$.constraints[1]" }] },
  }, { requestId })).toThrow(expect.objectContaining({ code: "INVALID_RESPONSE" }));
});
