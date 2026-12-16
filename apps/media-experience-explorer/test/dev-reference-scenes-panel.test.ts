import { describe, expect, it } from "vitest";
import { assertReferenceSceneBinding, assertReferenceSetBinding, readRegenerationProof } from "../src/dev-reference-scenes-panel";

const sha = "a".repeat(64);
const scene = { index: 0, canonicalPngSha256: sha };
const row = {
  index: 0, regeneratedCanonicalPngSha256: sha, manifestCanonicalPngSha256: sha, storedArtifactMinusTagSha256: sha,
  manifestMatches: true, storedBytesMatch: true, metricsMatch: true,
};
const proof = { schema: "media.dev.reference-scene-regeneration.v1", scope: "DEV_ONLY", runId: "run-1",
  byteIdentical: true, rightsRechecked: true, artifactsCreated: 0, scenes: [row] };

describe("reference source binding", () => {
  const requested = [{ referenceId: "hero", artifactId: "image-1", artifactVersionId: "version-1" }];
  const source = { ...requested[0]!, sha256: sha, contentType: "image/png" };
  const artifact = { artifactId: "set-1", artifactVersionId: "set-version", sha256: sha,
    contentType: "application/json", sizeBytes: 100 };
  const set = { schema: "media.dev.reference-set.v1", scope: "DEV_ONLY", referenceSetId: "set-1", artifact,
    document: { schema: "media.dev.reference-set.v1", references: [source] } };
  const request = { referenceSetId: "set-1", template: { id: "reference-stage", version: 1 }, seed: 42,
    sceneCount: 3, parameters: { slots: [{ referenceId: "hero" }] } };
  const manifest = { set: { artifactId: "set-1", artifactVersionId: "set-version", sha256: sha },
    request: { template: request.template, seed: 42, sceneCount: 3, parameters: request.parameters },
    references: [{ assetId: "hero", artifactId: "image-1", artifactVersionId: "version-1", sha256: sha, contentType: "image/png" }] };

  it("accepts exact registered source versions and their generated manifest", () => {
    expect(() => assertReferenceSetBinding(set, requested)).not.toThrow();
    expect(() => assertReferenceSceneBinding(manifest, request, set)).not.toThrow();
  });

  it("rejects substituted versions, sets, source digests and request slots", () => {
    expect(() => assertReferenceSetBinding({ ...set, document: { ...set.document,
      references: [{ ...source, artifactVersionId: "other-version" }] } }, requested)).toThrow();
    for (const changed of [
      { ...manifest, set: { ...manifest.set, artifactVersionId: "other-set-version" } },
      { ...manifest, references: [{ ...manifest.references[0]!, sha256: "b".repeat(64) }] },
      { ...manifest, references: [{ ...manifest.references[0]!, artifactVersionId: "other-version" }] },
      { ...manifest, request: { ...manifest.request, parameters: { slots: [{ referenceId: "other" }] } } },
    ]) expect(() => assertReferenceSceneBinding(changed, request, set)).toThrow();
  });
});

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
