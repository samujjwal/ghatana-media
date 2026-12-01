import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import test from "node:test";

const root = resolve(new URL("..", import.meta.url).pathname);
const require = createRequire(resolve(root, "../ghatana-tools/package.json"));
const review = require("yaml").parse(readFileSync(resolve(
  root,
  ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml",
), "utf8"));
const capabilities = require("yaml").parse(readFileSync(resolve(
  root,
  ".product-experience/pdp-0-product-truth/capabilities.yaml",
), "utf8"));
const phaseMatrices = ["pdp0", "pdp1", "pdp2", "pdp3"].map((phase) => JSON.parse(readFileSync(resolve(
  root,
  `docs/implementation/verification/pdp-38/${phase}-surface-phase-status-matrix.json`,
), "utf8")));
const canonicalSurfaceIds = new Set(phaseMatrices.flatMap(({ surfaces }) =>
  surfaces.map(({ surfaceId }) => surfaceId)));
const phaseCellIds = new Set(phaseMatrices.flatMap(({ campaign, surfaces }) =>
  surfaces.map(({ surfaceId }) => `${surfaceId}::${campaign.phase}`)));

const activeSections = [
  "ownerCapabilityLeafAdjudication",
  "ownerTrustReconstructionDispositions",
  "currentVersionExtensionOwnerAndTrust",
];
const p0Prefix = ".product-experience/pdp-0-product-truth/";

function collectKeys(value, found = new Set()) {
  if (!value || typeof value !== "object") return found;
  if (Array.isArray(value)) {
    for (const item of value) collectKeys(item, found);
    return found;
  }
  for (const [key, nested] of Object.entries(value)) {
    found.add(key);
    collectKeys(nested, found);
  }
  return found;
}

test("capability leaf review distinguishes active P0 authority from retained historical evidence", () => {
  const boundary = review.authorityBoundary;
  assert.deepEqual(boundary.activePdp0Authority.sections, activeSections);
  assert.match(boundary.activePdp0Authority.sourceRule, /no PDP-1 operation, wire schema, or domain-object identity is required/u);
  assert.equal(boundary.activePdp0Authority.provenanceObservations.section, "ownerTrustReconstructionDispositions");
  assert.equal(boundary.activePdp0Authority.provenanceObservations.currentVersionExtensionSection,
    "currentVersionExtensionOwnerAndTrust");
  assert.equal(boundary.activePdp0Authority.provenanceObservations.currentVersionExtensionRecordsPath,
    "trustReconstructionDispositions[]");
  assert.equal(boundary.activePdp0Authority.independentAcceptance, "P0-010-independent-review-open");
  assert.equal(boundary.activePdp0Authority.executionAdmission, "NOT_ADMITTED");
  assert.equal(boundary.activePdp0Authority.qualification, "NOT_EVALUATED");

  const historical = boundary.historicalReviewEvidenceOnly;
  assert.equal(historical.gating, false);
  assert.match(historical.meaning, /do not establish current PDP-0 authority/u);
  for (const section of ["sourceInventory", "sourceReferences", "leaves", "ownerOperationBindingAdjudication", "sourcePinReconciliations", "ownerDefinitionSourceReconciliation"]) {
    assert.ok(historical.sections.includes(section), `${section} is historical review evidence`);
    assert.ok(Object.hasOwn(review, section), `${section} remains available to legacy consumers`);
  }
  assert.equal(boundary.downstreamConsumerCompatibility.section, "pdp0ToPdp1ConsumerHandoff");
  assert.equal(boundary.downstreamConsumerCompatibility.gatingForPdp0, false);

  const classified = new Set([
    ...boundary.activePdp0Authority.sections,
    ...historical.sections,
    ...(boundary.downstreamConsumerCompatibility.relatedSections
      ?? [boundary.downstreamConsumerCompatibility.section]),
  ]);
  for (const section of Object.keys(review)) {
    if (!["schemaVersion", "artifactId", "productId", "status", "purpose", "authorityBoundary"].includes(section)) {
      assert.ok(classified.has(section), `${section} has an explicit authority classification`);
    }
  }

  const capabilityAuthority = review.ownerCapabilityLeafAdjudication;
  assert.equal(capabilityAuthority.records.length, 462);
  assert.ok(capabilityAuthority.records.every(({ independentAcceptance }) =>
    independentAcceptance === "P0-010-independent-review-open"),
  "each active P0 leaf keeps only the explicitly open P0-010 review");
  assert.ok(capabilityAuthority.records.every(({ independentAcceptance }) =>
    independentAcceptance !== "P0-010-and-independent-PDP1-review-open"),
  "PDP-1 review is not a prerequisite for active P0 leaf authority");
  assert.ok(capabilityAuthority.sourceRefs.every((ref) => ref.startsWith(p0Prefix)));
  assert.ok(capabilityAuthority.records.every(({ capabilitySourceRef }) => capabilitySourceRef.startsWith(p0Prefix)));

  const trustAuthority = review.ownerTrustReconstructionDispositions;
  assert.equal(trustAuthority.records.length, 462);
  assert.ok(trustAuthority.policyRef.startsWith(p0Prefix));
  const trustRefs = trustAuthority.records.flatMap(({ sourceRefs, outputBranches }) => [
    ...sourceRefs,
    ...outputBranches.map(({ sourceArtifactTypeRef }) => sourceArtifactTypeRef),
  ]);
  assert.ok(trustRefs.every((ref) => ref.startsWith(p0Prefix)));
  const currentExtension = review.currentVersionExtensionOwnerAndTrust;
  assert.equal(currentExtension.sourceOwnerDecisionRef, ".product-experience/decision-log.md#PXD-226");
  assert.equal(currentExtension.population.historicalBaseCount, 462);
  assert.equal(currentExtension.population.currentVersionExtensionCount, 1);
  assert.equal(currentExtension.population.futureVersionExtensionCount, 6);
  assert.equal(currentExtension.population.currentVersionTotal, 463);
  assert.equal(currentExtension.population.totalCapabilityDefinitions, 469);
  assert.equal(canonicalSurfaceIds.size, 56);
  assert.equal(phaseCellIds.size, 224);
  // PXD-226 preserves its 54-surface / 216-cell decision snapshot. Live PDP-0 has 56 surface rows/cells;
  // 224 is the arithmetic sum across the PDP-0 through PDP-3 projections, not the PDP-0 count.
  assert.equal(currentExtension.population.surfaceIdentityCount, 54);
  assert.equal(currentExtension.population.phaseCellCount, 216);
  assert.equal(currentExtension.ownerAdjudications.length, 1);
  assert.equal(currentExtension.trustReconstructionDispositions.length, 1);
  const sourceSuccessor = currentExtension.pdp0SourceSuccessors;
  assert.equal(sourceSuccessor.sourceOwnerDecisionRef, ".product-experience/decision-log.md#PXD-283");
  assert.deepEqual(sourceSuccessor.population, {
    historicalBaseCount: 462,
    pxd226CurrentVersionTotal: 463,
    pxd226TotalCapabilityDefinitions: 469,
    successorCapabilityCount: 1,
    aggregateCurrentVersionTotal: 464,
    aggregateCapabilityDefinitions: 470,
  });
  assert.equal(sourceSuccessor.ownerAdjudications.length, 1);
  assert.equal(sourceSuccessor.ownerAdjudications[0].capabilityRef, "media.job.reconcile-outcome");
  assert.deepEqual(sourceSuccessor.ownerAdjudications[0].channelApplicability
    .filter(({ disposition }) => disposition === "SOURCE_DECLARED_DEFINITION_APPLICABLE")
    .map(({ channelRef }) => channelRef), ["media.channel.web", "media.channel.http-api", "media.channel.cli"]);
  assert.equal(sourceSuccessor.trustReconstructionDispositions.length, 1);
  assert.equal(sourceSuccessor.trustReconstructionDispositions[0].capabilityRef, "media.job.reconcile-outcome");
  assert.equal(sourceSuccessor.phaseStatusEffect, "NONE");
  assert.equal(sourceSuccessor.ownerAcceptance, "NOT_CLAIMED");
  assert.equal(sourceSuccessor.independentAcceptance, "NOT_CLAIMED");
  assert.equal(sourceSuccessor.trustReconstructionDispositions[0].runtimeAdmission, "NOT_ADMITTED");
  assert.equal(currentExtension.qualityApplicability.status,
    "SOURCE_OWNER_DECIDED_DEFINITION_ONLY");
  assert.equal(currentExtension.qualityApplicability.sourceOwnerDecisionRef,
    ".product-experience/decision-log.md#PXD-229");
  assert.equal(currentExtension.qualityApplicability.measurementState, "NOT_EVALUATED");
  assert.equal(currentExtension.qualityApplicability.qualificationState, "NOT_EVALUATED");
  assert.equal(currentExtension.qualityApplicability.acceptanceEffect, "none");
  assert.equal(currentExtension.ownerAcceptance, "NOT_CLAIMED");
  assert.equal(currentExtension.independentAcceptance, "NOT_CLAIMED");
  assert.equal(currentExtension.phaseStatusEffect, "NONE");
  const activeKeys = new Set([
    ...collectKeys(capabilityAuthority),
    ...collectKeys(trustAuthority),
  ]);
  for (const key of ["operationRefs", "operationContractRef", "operationKind", "wireSchemaRefs", "domainObjectRefs", "payloadSchemaRef"]) {
    assert.ok(!activeKeys.has(key), `active P0 authority has no ${key}`);
  }
  const activeText = JSON.stringify({ capabilityAuthority, trustAuthority, currentExtension });
  assert.doesNotMatch(activeText, /\.product-experience\/pdp-[13]-/u);
});

test("active P0 owner adjudications match current outputs except exact PXD-212 source successors", () => {
  const sourceById = new Map(capabilities.capabilities.map((record) => [record.id, record]));
  const records = review.ownerCapabilityLeafAdjudication.records;
  assert.equal(records.length, 462);
  const ownerReviewSourceSuccessors = new Set([
    "media.edit.inpaint",
    "media.edit.matte",
    "media.edit.retime-slow-motion-speed-ramp",
  ]);
  const mismatches = [];
  for (const record of records) {
    const source = sourceById.get(record.capabilityRef);
    assert.ok(source, `${record.capabilityRef} resolves to a current P0 capability`);
    assert.deepEqual(
      source.outputArtifactTypes,
      source.ownerDefinition.successOutputs.map(({ artifactType }) => artifactType),
      `${record.capabilityRef} current P0 source agrees with its owner-defined success outputs`,
    );
    if (JSON.stringify(record.outputArtifactTypes) !== JSON.stringify(source.outputArtifactTypes)) {
      mismatches.push(record.capabilityRef);
    }
  }
  assert.deepEqual(mismatches.sort(), [...ownerReviewSourceSuccessors].sort(),
    "only the three PXD-212 current-source meaning successors remain separate from the original owner adjudication records");
});
