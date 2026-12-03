import { describe, expect, it } from "vitest";
import { readRegenerationProof } from "../src/dev-reference-scenes-panel";

const sha = "a".repeat(64);
const scene = { index: 0, canonicalPngSha256: sha };
const row = {
  index: 0, regeneratedCanonicalPngSha256: sha, manifestCanonicalPngSha256: sha, storedArtifactMinusTagSha256: sha,
  manifestMatches: true, storedBytesMatch: true, metricsMatch: true,
};
const proof = { schema: "media.dev.reference-scene-regeneration.v1", scope: "DEV_ONLY", runId: "run-1",
  byteIdentical: true, rightsRechecked: true, artifactsCreated: 0, scenes: [row] };

describe("reference scene regeneration proof", () => {
  it("accepts byte-identical evidence bound to the stored run", () => {
    expect(readRegenerationProof(proof, "run-1", [scene])).toBe(proof);
  });

  it("preserves a genuine differences report", () => {
    const different = { ...proof, byteIdentical: false, scenes: [{ ...row, metricsMatch: false }] };
    expect(readRegenerationProof(different, "run-1", [scene])).toBe(different);
  });

  it.each([
    { runId: "other-run" },
    { rightsRechecked: false },
    { artifactsCreated: 1 },
    { scenes: [] },
    { scenes: [{ ...row, index: 1 }] },
    { scenes: [{ ...row, manifestCanonicalPngSha256: "b".repeat(64) }] },
    { scenes: [{ ...row, storedArtifactMinusTagSha256: "c".repeat(64) }] },
    { scenes: [{ ...row, metricsMatch: false }] },
  ])("rejects unrelated or contradictory proof %j", (mismatch) => {
    expect(() => readRegenerationProof({ ...proof, ...mismatch }, "run-1", [scene]))
      .toThrow(expect.objectContaining({ code: "INVALID_RESPONSE" }));
  });
});
