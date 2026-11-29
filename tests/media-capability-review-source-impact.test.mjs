import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";

const root = resolve(new URL("..", import.meta.url).pathname);
const require = createRequire(resolve(root, "../ghatana-tools/package.json"));
const { parse } = require("yaml");
const review = parse(readFileSync(resolve(root, ".product-experience/pdp-0-product-truth/capability-leaf-review.yaml"), "utf8"));
const readYaml = (path) => parse(readFileSync(resolve(root, path), "utf8"));
const hash = (value) => createHash("sha256").update(value).digest("hex");
const reviewedGoalCut = JSON.parse(readFileSync(resolve(root, "docs/implementation/verification/pdp-38/migration-goals-owner-source-impact.json"), "utf8"));
const reviewedOperationCut = JSON.parse(readFileSync(resolve(root, "docs/implementation/verification/pdp-38/owner-query-current-cut-review.json"), "utf8"));
const reviewedIdentityCut = JSON.parse(readFileSync(resolve(root, "docs/implementation/verification/pdp-38/identity-current-cut-review.json"), "utf8"));
const pdp1OperationCut = JSON.parse(readFileSync(resolve(root, ".product-experience/pdp-1-domain-data/operations-current-source-review.json"), "utf8"));
const pdp1IdentityCut = JSON.parse(readFileSync(resolve(root, "docs/implementation/verification/pdp-1/lane-a-current-source-review.json"), "utf8"));
const directCriteriaReview = JSON.parse(readFileSync(resolve(root, "docs/implementation/verification/pdp-38/direct-definition-criteria-review.json"), "utf8"));
const currentP006Record = directCriteriaReview.records.find(({ taskId }) => taskId === "P0-06");
const currentP006Cut = currentP006Record?.currentCorrectiveReview;
const historicalP142Cut = currentP006Record?.historicalCorrectiveReviews?.find(({ decisionRef }) => decisionRef === ".product-experience/decision-log.md#PXD-142");
const historicalP141Cut = directCriteriaReview.records.find(({ taskId }) => taskId === "P0-06")?.historicalCorrectiveReviews?.find(({ decisionRef }) => decisionRef === ".product-experience/decision-log.md#PXD-141");
assert.equal(currentP006Cut?.decisionRef, ".product-experience/decision-log.md#PXD-196");
assert.equal(currentP006Cut?.status, "APPROVED_CURRENT_SOURCE_REVIEW");
assert.equal(historicalP142Cut?.decisionRef, ".product-experience/decision-log.md#PXD-142");
assert.equal(historicalP141Cut?.decisionRef, ".product-experience/decision-log.md#PXD-141");

function reviewedCurrentHash(path, currentOwnerSource) {
  const reviewedHash = path.endsWith("/domain-objects.yaml")
      ? pdp1IdentityCut.sourceFingerprints[path]
      : path.endsWith("/operations.yaml")
        ? pdp1OperationCut.currentSourceSha256
      : path.endsWith("/goals-jtbd.yaml")
        ? historicalP141Cut.sourceFingerprints[path]
        : currentOwnerSource.currentSha256;
  return reviewedHash;
}

function assertCurrentCutIsReviewed(path, currentOwnerSource, sourceText = readFileSync(resolve(root, path))) {
  const reviewedHash = reviewedCurrentHash(path, currentOwnerSource);
  assert.equal(hash(sourceText), reviewedHash,
    `${path} bytes equal the exact current reviewed artifact; unreviewed later changes remain stale`);
}

test("an unreviewed byte change cannot pass the exact current-cut comparison", () => {
  const path = ".product-experience/pdp-1-domain-data/operations.yaml";
  const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path: sourcePath }) => sourcePath === path);
  const reviewedBytes = readFileSync(resolve(root, path));
  assert.throws(() => assertCurrentCutIsReviewed(path, currentOwnerSource, Buffer.concat([reviewedBytes, Buffer.from("\n# unreviewed\n")])), /exact current reviewed artifact/u);
});

function resolvePointer(reference) {
  const separator = reference.indexOf("#");
  const path = separator < 0 ? reference : reference.slice(0, separator);
  let value = readYaml(path);
  if (separator < 0) return value;
  for (const token of reference.slice(separator + 1).replace(/^\//u, "").split("/")) {
    const key = token.replaceAll("~1", "/").replaceAll("~0", "~");
    assert.ok(value !== null && typeof value === "object" && key in value, `stale capability review source ref ${reference}`);
    value = value[key];
  }
  return value;
}

test("capability review source pin changes are reconciled to the reviewed goal semantics", () => {
  const goalPath = ".product-experience/pdp-0-product-truth/goals-jtbd.yaml";
  const goalsText = readFileSync(resolve(root, goalPath));
  const goals = parse(goalsText.toString("utf8"));
  const goalPin = review.sourceInventory.find(({ path }) => path === goalPath);
  const impact = review.sourcePinReconciliations.find(({ path }) => path === goalPath);
  assert.ok(goalPin, "goals remain an explicit capability-review source");
  assert.ok(impact, "the changed goal pin has a semantic impact record");
  const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path }) => path === goalPath);
  assert.ok(currentOwnerSource, "the current owner-definition overlay is separate from the historical source pin");
  assert.equal(reviewedGoalCut.decisionRef, ".product-experience/decision-log.md#PXD-090");
  assert.equal(reviewedGoalCut.sourcePath, goalPath);
  assert.equal(reviewedGoalCut.currentFileSha256, "28b87b3026a8c8ef4c4a16de213bc112432fc37b086d5d02e912214a4d225cea",
    "the PXD-090 source-impact observation remains the immutable historical cut");
  assert.equal(historicalP141Cut.sourceFingerprints[goalPath], hash(goalsText), "PXD-141 remains bound to the separately reviewed historical goal cut");
  assertCurrentCutIsReviewed(goalPath, currentOwnerSource, goalsText);
  assert.equal(currentOwnerSource.currentSha256, "055d8ee224a82899b54531d2b71139bb01f0784e9c439e308ec4a84a9cb2a4ef",
    "the earlier source overlay remains an immutable historical observation, not a silently refreshed pin");
  const definitionDelta = review.definitionOnlySourceReconciliations.find(({ path }) => path === goalPath);
  assert.equal(definitionDelta.previousSha256, impact.currentSha256);
  assert.equal(goalPin.sha256, definitionDelta.currentSha256);
  assert.equal(definitionDelta.ownerDecisionRef, ".product-experience/decision-log.md#PXD-048");
  assert.notEqual(impact.previousSha256, impact.currentSha256);
  assert.match(impact.result, /source-pin-reconciled/u);

  const semanticKeys = impact.reviewedCapabilityEvidence.semanticProjection;
  const semanticProjection = Object.fromEntries(semanticKeys.map((key) => [key, goals[key]]));
  assert.equal(hash(JSON.stringify(semanticProjection)), impact.reviewedCapabilityEvidence.semanticProjectionSha256);
  assert.equal(
    impact.reviewedCapabilityEvidence.previousSemanticProjectionSha256,
    impact.reviewedCapabilityEvidence.semanticProjectionSha256,
    "the source pin changed while every capability-relevant semantic field stayed identical",
  );
  assert.match(impact.reviewedCapabilityEvidence.impact, /unchanged as parsed YAML values/u);
  assert.match(impact.reviewedCapabilityEvidence.authorityMappingImpact, /actorRefs are not capability bindings/u);
  assert.match(impact.reviewedCapabilityEvidence.reviewImpact, /No capability evidence, source link, or coverage disposition changes/u);

  const sourceIntents = new Map(goals.intents.map(({ id, description }) => [id, description]));
  for (const intent of review.intents) {
    const source = resolvePointer(intent.sourceRef);
    assert.equal(source.id, intent.id, `${intent.id} source ref identifies the same intent`);
    assert.equal(source.description, intent.description, `${intent.id} reviewed description matches source`);
    assert.equal(sourceIntents.get(intent.id), intent.description);
  }
  const outcomeIds = new Set(goals.outcomes.map(({ id }) => id));
  for (const leaf of review.leaves) {
    for (const id of leaf.coverageDecision.purposeSpecificOutcomeRefs ?? []) {
      assert.ok(outcomeIds.has(id), `${leaf.id} outcome ${id} still resolves`);
    }
  }

  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.leavesWithUnresolvedApplicability, 383);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.journeyStepDispositions, 77);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.ok(goals.authorityMapping, "the added authority mapping is present in the current goal source");
  assert.equal(goals.successMeasureContracts.records.length, 4);
  assert.ok(goals.successMeasureContracts.records.every(({ metric, unit, denominator, applicability, acceptanceCriterion, evidenceMethod }) =>
    metric && unit && denominator && applicability && acceptanceCriterion && evidenceMethod));
  assert.equal(review.denominatorReconciliation.platformDependencyDispositions, 2);
});

test("operation source changes reconcile affected leaf links without promoting coverage", () => {
  const path = ".product-experience/pdp-1-domain-data/operations.yaml";
  const sourceText = readFileSync(resolve(root, path));
  const operations = parse(sourceText.toString("utf8"));
  const sourcePin = review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path);
  const impact = review.sourcePinReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.ok(sourcePin, "canonical operation families remain an explicit capability-review source");
  assert.ok(impact, "the changed canonical operation source has a semantic reconciliation");
  const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path: sourcePath }) => sourcePath === path);
  assert.ok(currentOwnerSource, "current operation semantics use the additive owner-definition overlay");
  const reviewedOperationHash = reviewedOperationCut.sourceFingerprints[path];
  assert.equal(reviewedOperationCut.decisionRef, ".product-experience/decision-log.md#PXD-094");
  assert.equal(reviewedOperationHash, "16cb028dcb28ec7d91b8698412a2f1a41c05f5779d7164f42cd13facd7389e54");
  assert.equal(reviewedOperationCut.sourceFingerprints[path], "16cb028dcb28ec7d91b8698412a2f1a41c05f5779d7164f42cd13facd7389e54",
    "PXD-094 remains an immutable historical operation cut");
  assert.equal(currentP006Cut.sourceFingerprints[path], undefined,
    "P0-06 does not own the current P1 operation cut");
  assert.equal(pdp1OperationCut.sourcePath, path);
  assert.equal(pdp1OperationCut.currentSourceSha256, hash(sourceText), "the PDP-1 operation review owns the current operation cut");
  assert.equal(currentOwnerSource.currentSha256, "f279538b72a1bdd73a6cf88556eebdaf91c9799a033f460233b796bf8df8f89d",
    "the prior owner-definition overlay is preserved as history");
  assertCurrentCutIsReviewed(path, currentOwnerSource, sourceText);
  const definitionDelta = review.definitionOnlySourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(definitionDelta.previousSha256, review.uploadOwnerDefinitionSourceReconciliation.currentSha256);
  const projectDelta = review.projectDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(projectDelta.previousSha256, definitionDelta.currentSha256, "new project definitions chain from the preserved upload-definition digest");
  const captionDelta = review.captionVersionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(captionDelta.previousSha256, projectDelta.currentSha256, "caption definitions extend rather than replace project-definition history");
  const transcriptDelta = review.transcriptVersionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  const draftDelta = review.captionDraftDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(draftDelta.previousSha256, transcriptDelta.currentSha256);
  const submissionDelta = review.transcriptionSubmissionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(draftDelta.currentSha256, submissionDelta.previousSha256);
  assert.equal(sourcePin.sha256, submissionDelta.currentSha256);
  assert.equal(review.canonicalReadSourceReconciliation.previousSha256, impact.sceneTextAdapterSourceDelta.currentSha256);
  assert.deepEqual(review.canonicalReadSourceReconciliation.exactChangedRecords, [
    'media.operation-slice.inspect-upload', 'media.operation-slice.inspect-artifact',
    'media.operation-slice.inspect-job', 'media.operation-slice.submit-job',
    'media.operation-slice.append-upload-chunk', 'media.operation-slice.complete-upload',
    'media.operation-slice.begin-upload',
  ]);
  assert.match(review.canonicalReadSourceReconciliation.capabilityImpact, /No leaf-level operation/u);
  const uploadDelta = review.uploadMutationSourceReconciliation;
  assert.equal(uploadDelta.previousSha256, review.canonicalReadSourceReconciliation.currentSha256);
  assert.equal(uploadDelta.currentSha256, review.uploadOwnerDefinitionSourceReconciliation.previousSha256);
  assert.equal(review.uploadOwnerDefinitionSourceReconciliation.ownerDecisionRef, ".product-experience/decision-log.md#PXD-046");
  assert.deepEqual(uploadDelta.exactChangedRecords, [
    "media.operation-slice.begin-upload",
    "media.operation-slice.append-upload-chunk",
    "media.operation-slice.complete-upload",
  ]);
  const changedUploadRecords = operations.individualOperationContracts.records.filter(({ id }) => uploadDelta.exactChangedRecords.includes(id));
  assert.equal(changedUploadRecords.length, 3);
  assert.ok(changedUploadRecords.every(({ status, ownerSemantics }) =>
    status === "accepted-bounded-owner-definition; trusted-host-storage-and-independent-admission-open" && ownerSemantics?.reviewStatus === "media-owner-accepted-bounded-definition; implementation-and-independent-qualification-open"));
  assert.match(uploadDelta.semanticImpact, /proposed full-request replay binding, next-index-only chunk sequencing and completion identity constraints/u);
  assert.match(uploadDelta.capabilityImpact, /462-leaf population remains 383 unresolved, with zero machine-operation dispositions/u);
  assert.match(uploadDelta.proofImpact, /do not create Lifecycle cases or receipts/u);
  assert.match(uploadDelta.acceptanceEffect, /No operation family or leaf is accepted/u);
  assert.equal(impact.previousSha256, "e680643b45a5c3f25638b4f06ec0f9d544e2190c69c2c25f9a054445dcb3e085");
  assert.notEqual(impact.previousSha256, impact.currentSha256);
  assert.match(impact.result, /semantic-source-change-reconciled/u);

  const followOn = impact.followOnSourceDelta;
  assert.ok(followOn, "the later RPC proposal narrowing has a separate semantic impact record");
  assert.equal(followOn.previousSha256, "0b73da4d6a57b110393be94405f55289ffa3a938166c2d7d1d17ea39c8b597e9");
  assert.equal(followOn.currentSha256, "173450e104b355820163cecf995e72180730e26ef954ad78be4c4e1c1599f471");
  const removedRpcCandidates = [
    ["STTService", "HealthCheck"],
    ["TTSService", "GetStatus"],
    ["TTSService", "GetMetrics"],
    ["VisionService", "GetStatus"],
    ["VisionService", "HealthCheck"],
    ["MultimodalService", "GetStatus"],
    ["MultimodalService", "HealthCheck"],
  ];
  const explicitRpcBindings = operations.sourceDenominators.grpcRpcs.explicitMemberOperationIds;
  const unresolvedRpcsByService = operations.sourceDenominators.grpcRpcs.unresolvedIdentitiesByService;
  for (const [service, rpc] of removedRpcCandidates) {
    assert.equal(`${service}.${rpc}` in explicitRpcBindings, false, `${service}.${rpc} is no longer proposed as a domain-operation binding`);
    assert.ok(unresolvedRpcsByService[service].includes(rpc), `${service}.${rpc} remains accounted for as unresolved`);
  }
  assert.equal(Object.keys(explicitRpcBindings).length, 17);
  assert.equal(Object.values(unresolvedRpcsByService).flat().length, 26);

  const actionBindings = operations.sourceDenominators.uiProductActions.explicitOperationIds;
  const reconciledActions = impact.reviewedCapabilityEvidence.currentActionBindings;
  assert.equal(followOn.reviewedCapabilityEvidence.currentActionBindingsUnchanged, true);
  for (const [actionRef, operationRef] of Object.entries(reconciledActions)) {
    assert.equal(actionBindings[actionRef], operationRef, `${actionRef} maps to the reconciled canonical operation`);
  }
  const leafOperationBindings = review.leaves.map(({ id, operation }) => ({
    id,
    explicitOperationBindings: operation.explicitOperationBindings,
    ambiguousOperationBindings: operation.ambiguousOperationBindings,
  }));
  const leafOperationBindingsSha256 = hash(JSON.stringify(leafOperationBindings));
  const historicalLeafOperationBindingsSha256 = followOn.reviewedCapabilityEvidence.capabilityLeafOperationBindingsSha256;
  assert.equal(historicalLeafOperationBindingsSha256, followOn.reviewedCapabilityEvidence.previousCapabilityLeafOperationBindingsSha256,
    "the historical SDK follow-on snapshot remains internally chained");
  const draftLeafDelta = review.captionDraftLeafBindingReconciliation;
  assert.equal(draftLeafDelta.previousSha256, historicalLeafOperationBindingsSha256,
    "PXD-069 begins from the historical leaf-binding snapshot without rewriting it");
  assert.equal(draftLeafDelta.currentSha256, leafOperationBindingsSha256,
    "PXD-069 records the current leaf-binding projection hash");
  assert.notEqual(draftLeafDelta.currentSha256, draftLeafDelta.previousSha256,
    "the forced-align non-equivalence removes one active binding");
  assert.equal(draftLeafDelta.decisionRef, '.product-experience/decision-log.md#PXD-069');
  assert.deepEqual(draftLeafDelta.exactChangedLeaves, ['media.speech.transcription.forced-align']);
  assert.deepEqual(followOn.reviewedCapabilityEvidence.coverageCounts, {
    total: 462,
    unresolved: 383,
    journeySteps: 77,
    platformDependencies: 2,
    machineOperations: 0,
  });

  const subsequent = impact.subsequentSourceDelta;
  assert.ok(subsequent, "the SDK census and submission/execution evidence correction have a separate impact record");
  assert.equal(subsequent.previousSha256, followOn.currentSha256);
  const ownerDispositions = impact.ownerDispositionSourceDelta;
  assert.ok(ownerDispositions, "the later four-method source-role decision has a separate impact record");
  assert.equal(subsequent.currentSha256, ownerDispositions.previousSha256);
  assert.equal(ownerDispositions.currentSha256, impact.individualOperationContractDelta.currentSha256);
  const operationSliceDelta = impact.individualOperationContractDelta;
  assert.ok(operationSliceDelta, "individual source contracts have a separate capability impact review");
  assert.equal(operationSliceDelta.currentSha256, impact.sceneTextAdapterSourceDelta.previousSha256);
  assert.equal(operationSliceDelta.addedContracts.length, 10);
  assert.equal(operationSliceDelta.reviewedCapabilityEvidence.coverageCounts.machineOperations, 0);
  assert.equal(operationSliceDelta.reviewedCapabilityEvidence.coverageCounts.unresolved, 383);
  assert.match(operationSliceDelta.semanticImpact, /add no capability-leaf bindings/u);
  const adapterDelta = impact.sceneTextAdapterSourceDelta;
  assert.ok(adapterDelta, "the adapter method source-pair denominator change has a separate capability-impact record");
  assert.equal(adapterDelta.previousSha256, operationSliceDelta.currentSha256);
  assert.equal(adapterDelta.currentSha256, review.canonicalReadSourceReconciliation.previousSha256);
  assert.equal(adapterDelta.reviewedCapabilityEvidence.candidateProviderAdapter,
    "media.sdk.documentIntelligenceSceneTextAdapter.recognizeFrame");
  assert.match(adapterDelta.result, /remains unresolved and unadmitted/u);
  assert.deepEqual(operations.sourceDenominators.sdkMethods.exactObservedRegistryIds, [
    "media.sdk.getStatus", "media.sdk.cancel", "media.sdk.retry", "media.sdk.getResult", "media.sdk.wait",
    "media.sdk.createUploadSession", "media.sdk.uploadPart", "media.sdk.completeUploadSession", "media.sdk.getArtifact",
    "media.sdk.getUploadSession", "media.sdk.listProviderCapabilities", "media.sdk.transcribe", "media.sdk.synthesize", "media.sdk.trainVoiceModel",
    "media.sdk.convertVoice", "media.sdk.analyzeMultimodal", "media.sdk.getOperation", "media.sdk.cancelOperation",
    "media.sdk.retryOperation", "media.sdk.getOperationResult", "media.sdk.for", "media.sdk.processAIVoice",
    "media.sdk.processVision", "media.sdk.processMultimodal", "media.sdk.getServiceStatus", "media.sdk.getAllServicesStatus",
    "media.sdk.addEventListener", "media.sdk.if", "media.sdk.removeEventListener", "media.sdk.clearTimeout",
    "media.sdk.legacy.AudioVideoClient.transcribe", "media.sdk.legacy.AudioVideoClient.synthesize",
    "media.sdk.documentIntelligenceSceneTextAdapter.recognizeFrame",
  ]);
  assert.equal(operations.sourceDenominators.sdkMethods.registryRecords, 33);
  assert.equal(operations.sourceDenominators.sdkMethods.parserDerivedPublicMethodIdentities, 30);
  assert.deepEqual(operations.sourceDenominators.sdkMethods.parserArtifactTokensExcludedFromMethodIdentityInventory,
    ["media.sdk.for", "media.sdk.if", "media.sdk.clearTimeout"]);
  assert.equal(operations.sourceDenominators.sdkMethods.legacySourceMethods.sourceBackedNonOperationDispositions.length, 4);
  for (const id of ["media.sdk.getServiceStatus", "media.sdk.getAllServicesStatus", "media.sdk.addEventListener", "media.sdk.removeEventListener"]) {
    assert.equal(operations.sourceDenominators.sdkMethods.unresolvedOperationIds.includes(id), false, `${id} has an exact non-operation disposition`);
  }
  assert.deepEqual(operations.sourceDenominators.sdkMethods.unresolvedOperationIds, []);
  assert.equal(operations.sourceDenominators.sdkMethods.sourceBackedLegacyNotEquivalentOperationIds.length, 16);
  assert.match(operations.sourceDenominators.sdkMethods.sourceBackedLegacyNonEquivalenceRationale["media.sdk.synthesize"],
    /SynthesisRequestSchema.*rights guards.*output-version.*finality/u);
  assert.match(operations.sourceDenominators.sdkMethods.sourceBackedLegacyNonEquivalenceRationale["media.sdk.analyzeMultimodal"],
    /MultimodalAnalysisRequestSchema.*mutable artifactId.*versioned sources.*temporal scope/u);
  assert.match(operations.sourceDenominators.sdkMethods.bindingStatus,
    /30 public source\/class\/method identities retained; three raw registry tokens are parser artifacts; no family association is treated as an exact binding; 16 legacy identities have source-backed non-equivalence or no-operation roles; synthesis and multimodal request\/result leaves have source-backed mismatches against their owner proposals; transport\/client\/ ?provider roles and retry pre-dispatch rejection remain separate; no cross-interface binding or runtime admission is accepted/u);
  const transcriptionSubmission = operations.operations.find(({ id }) => id === "media.operation.transcription-submission");
  assert.deepEqual(transcriptionSubmission.evidenceAudit.observedRefs, ["STTService.Transcribe"]);
  assert.equal(subsequent.reviewedCapabilityEvidence.currentActionBindingsUnchanged, true);
  assert.equal(subsequent.reviewedCapabilityEvidence.impact, "No capability-leaf operation binding or coverage disposition changed; the SDK method census and submission-versus-execution evidence correction do not establish capability applicability or runtime support.");
  assert.equal(subsequent.reviewedCapabilityEvidence.capabilityLeafOperationBindingsSha256, historicalLeafOperationBindingsSha256);
  assert.equal(subsequent.reviewedCapabilityEvidence.previousCapabilityLeafOperationBindingsSha256, historicalLeafOperationBindingsSha256);
  assert.equal(subsequent.result.endsWith("no capability-leaf impact"), true);
  assert.deepEqual(subsequent.reviewedCapabilityEvidence.coverageCounts, {
    total: 462,
    unresolved: 383,
    journeySteps: 77,
    platformDependencies: 2,
    machineOperations: 0,
  });
  assert.equal(ownerDispositions.reviewedCapabilityEvidence.currentActionBindingsUnchanged, true);
  assert.equal(ownerDispositions.reviewedCapabilityEvidence.capabilityLeafOperationBindingsSha256, historicalLeafOperationBindingsSha256);
  assert.equal(ownerDispositions.reviewedCapabilityEvidence.previousCapabilityLeafOperationBindingsSha256, historicalLeafOperationBindingsSha256);
  assert.equal(ownerDispositions.reviewedCapabilityEvidence.coverageCounts.unresolved, 383);
  assert.match(ownerDispositions.result, /capability leaf bindings and coverage unchanged/u);
  const currentFamilyDeltas = review.ownerDefinitionSourceReconciliation.records
    .find(({ path }) => path === ".product-experience/pdp-1-domain-data/operations.yaml")?.currentFamilyRecordDeltas?.records;
  assert.ok(Array.isArray(currentFamilyDeltas), "current operation-family deltas are an additive review of changed owner fields");
  const deltaById = new Map(currentFamilyDeltas.map((record) => [record.id, record]));
  const historicalObligationRecords = Object.fromEntries(operations.operations
    .filter(({ id }) => id in subsequent.unchangedObligationSourceRecords)
    .map((record) => [record.id, hash(JSON.stringify(record))]));
  assert.deepEqual(Object.fromEntries(Object.entries(subsequent.unchangedObligationSourceRecords)
    .map(([id, digest]) => [id, deltaById.get(id)?.previousJsonSha256])), subsequent.unchangedObligationSourceRecords,
    "the historical nine-record obligation snapshot remains preserved separately");
  assert.deepEqual(historicalObligationRecords, Object.fromEntries(currentFamilyDeltas.map(({ id, currentJsonSha256 }) => [id, currentJsonSha256])),
    "current owner operation-family hashes resolve through the additive source review");
  for (const delta of currentFamilyDeltas) {
    assert.deepEqual(delta.changedFields, ["operationKind"], `${delta.id} changes only its explicit command/query classification`);
    assert.notEqual(delta.previousJsonSha256, delta.currentJsonSha256, `${delta.id} retains distinct historical and current snapshots`);
  }
  for (const binding of impact.reviewedCapabilityEvidence.changedCapabilityLeafBindings) {
    const leaf = review.leaves.find(({ id }) => id === binding.leaf);
    assert.ok(leaf, `${binding.leaf} is still in the preserved capability denominator`);
  }

  const leaf = (id) => review.leaves.find(({ id: leafId }) => leafId === id);
  const exactBindings = (id) => leaf(id).operation.explicitOperationBindings.map(({ operationRef, viaActionRef }) => [viaActionRef, operationRef]);
  assert.deepEqual(exactBindings("media.artifact.inspect"), [
    ["media.action.inspect-artifact", "media.operation.artifact-ingest"],
    ["media.action.review-transcript", "media.operation.transcript-version-read"],
    ["media.action.compare-caption-versions", "media.operation.caption-version-read"],
  ]);
  assert.deepEqual(exactBindings("media.artifact.derive"), [
    ["media.action.correct-caption", "media.operation.caption-draft-write"],
    ["media.action.align-caption-timing", "media.operation.caption-draft-write"],
  ]);
  assert.deepEqual(exactBindings("media.job.submit"), [
    ["media.action.request-transcription", "media.operation.transcription-submission"],
  ]);
  assert.deepEqual(leaf("media.speech.transcription.file").operation.ambiguousOperationBindings[0].candidateOperationRefs, [
    "media.operation.transcription-submission",
    "media.operation.transcription",
  ], "the whole recognition capability remains unresolved across submission and execution semantics");
  assert.deepEqual(exactBindings("media.speech.transcription.forced-align"), [],
    "manual user-entered caption ticks are not a forced-alignment operation binding");
  assert.equal(review.leaves.find(({ id }) => id === "media.speech.transcription.forced-align")
    .manualTimingNonEquivalence.decisionRef, ".product-experience/decision-log.md#PXD-069");
  assert.match(review.leaves.find(({ id }) => id === "media.speech.transcription.forced-align")
    .manualTimingNonEquivalence.status, /HISTORICAL_JOURNEY_TRACE_ONLY/u);

  const transcription = operations.operations.find(({ id }) => id === "media.operation.transcription");
  assert.deepEqual(transcription.observedBindings.gRPC, ["STTService.Transcribe", "STTService.StreamTranscribe", "STTService.SubmitCorrection"]);
  assert.equal(operations.scopeStatus.startsWith("proposal-only"), true);
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
});

test("domain catalog identity changes reconcile to zero capability leaf references", () => {
  const path = ".product-experience/pdp-1-domain-data/domain-objects.yaml";
  const sourceText = readFileSync(resolve(root, path));
  const catalog = parse(sourceText.toString("utf8"));
  const sourcePin = review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path);
  const impact = review.sourcePinReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.ok(sourcePin, "the canonical domain-object catalog remains an explicit capability-review source");
  assert.ok(impact, "the changed domain-object source pin has a semantic impact record");
  const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path: sourcePath }) => sourcePath === path);
  assert.ok(currentOwnerSource, "current domain identity semantics use the additive owner-definition overlay");
  assert.equal(reviewedIdentityCut.sourceFingerprints[path], "1c14a52c09c108e918e12b78774046243748332bc682d82b60c59c3f2efcf6af",
    "PXD-093 remains the immutable historical identity source cut");
  assert.ok(pdp1IdentityCut.historicalPins.identity.includes("#PXD-093"));
  assert.equal(hash(sourceText), pdp1IdentityCut.sourceFingerprints[path], "the PDP-1 identity review owns the exact current object cut");
  const definitionDelta = review.definitionOnlySourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(definitionDelta.previousSha256, impact.currentSha256);
  const projectDelta = review.projectDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(projectDelta.previousSha256, definitionDelta.currentSha256, "new project identities chain from the preserved upload-definition digest");
  const captionDelta = review.captionVersionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(captionDelta.previousSha256, projectDelta.currentSha256, "caption definition chain preserves the prior project object digest");
  const transcriptDelta = review.transcriptVersionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
  assert.equal(sourcePin.sha256, transcriptDelta.currentSha256);
  assert.equal(impact.previousSha256, "b958fc9c56449d87b0113d17eb97838801cbe7d4ec73bf4dc8f1a21d04bc173f");
  assert.notEqual(impact.previousSha256, impact.currentSha256);
  assert.match(impact.result, /semantic-source-change-reconciled/u);

  const semanticProjection = review.leaves.map(({ id, domain }) => ({ id, canonicalDomainObjectRefs: domain.canonicalDomainObjectRefs }));
  assert.equal(review.leaves.length, 462);
  assert.equal(hash(JSON.stringify(semanticProjection)), impact.reviewedCapabilityEvidence.canonicalDomainObjectRefsSha256);
  assert.equal(
    impact.reviewedCapabilityEvidence.previousCanonicalDomainObjectRefsSha256,
    impact.reviewedCapabilityEvidence.canonicalDomainObjectRefsSha256,
    "all leaf-to-domain-object reference lists were empty before and after the catalog-only identity changes",
  );
  assert.deepEqual(impact.reviewedCapabilityEvidence.canonicalDomainObjectRefCounts, { total: 462, empty: 462, populated: 0 });
  assert.ok(review.leaves.every(({ domain }) => Array.isArray(domain.canonicalDomainObjectRefs) && domain.canonicalDomainObjectRefs.length === 0));
  assert.deepEqual(impact.reviewedCapabilityEvidence.coverageCounts, {
    total: 462,
    ownerCoverage: 79,
    unresolved: 383,
    journeySteps: 77,
    platformDependencies: 2,
    machineOperations: 0,
  });
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.leavesWithOwnerCoverageDisposition, 79);
  assert.equal(review.denominatorReconciliation.leavesWithUnresolvedApplicability, 383);
  assert.equal(review.denominatorReconciliation.journeyStepDispositions, 77);
  assert.equal(review.denominatorReconciliation.platformDependencyDispositions, 2);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);

  const captionVersion = catalog.objects.find(({ id }) => id === "media.domain.caption-version");
  assert.ok(captionVersion, "caption-version definition is backed by a named domain object");
  assert.match(captionVersion.kind, /immutable-derived-content-version/u);
  assert.match(captionVersion.scopeStatus, /canonical-owner-semantics-bounded-under-PXD-058.*runtime-NOT_ADMITTED/u);
  assert.match(captionVersion.lifecycle, /append-only-immutable-after-registration/u);
  assert.equal(catalog.objects.length, 40);
  const transcriptVersion = catalog.objects.find(({ id }) => id === 'media.domain.transcript-version');
  assert.ok(transcriptVersion, 'the new canonical transcript version is a separate identity from legacy transcription rows');
  assert.match(transcriptVersion.kind, /immutable-recognition-content-version/u);
  assert.match(transcriptVersion.identity, /opaque-transcriptVersionId/u);
  assert.match(transcriptVersion.scopeStatus, /runtime-NOT_ADMITTED/u);
  const transcriptLeaf = review.leaves.find(({ id }) => id === 'media.artifact.inspect');
  const transcriptSlice = transcriptLeaf?.transcriptVersionDefinitionSlice;
  assert.equal(transcriptSlice?.decisionRef, '.product-experience/decision-log.md#PXD-065');
  assert.deepEqual(transcriptSlice?.journeyStepRefs, ['J03-4']);
  assert.deepEqual(transcriptSlice?.operationRefs, ['media.operation.transcript-version-read']);
  assert.deepEqual(transcriptSlice?.domainObjectRefs, ['media.domain.transcript-version']);
  assert.equal(transcriptSlice?.runtimeAdmission, 'NOT_ADMITTED');
  assert.equal(transcriptSlice?.fullLeafAcceptance, 'NOT_CLAIMED');
  assert.match(impact.reviewedCapabilityEvidence.impact, /unchanged/u);
  assert.match(impact.reviewedCapabilityEvidence.reviewImpact, /all 462 canonicalDomainObjectRefs arrays are empty/u);
});

test("non-inventoried constitution and actor records are not misrepresented as capability evidence", () => {
  const sources = new Set(Object.values(review.sourceReferences));
  const pinned = new Set(review.sourceInventory.map(({ path }) => path));
  for (const path of [
    ".product-experience/pdp-0-product-truth/actors-responsibilities.yaml",
    ".product-experience/pdp-0-product-truth/constitution.yaml",
  ]) {
    assert.equal(sources.has(path), false, `${path} is not claimed as direct capability evidence`);
    assert.equal(pinned.has(path), false, `${path} is not pinned as an input to coverage dispositions`);
  }
  for (const item of review.sourcePinReconciliations[0].unrelatedChangedSources) {
    assert.ok(readFileSync(resolve(root, item.path), "utf8").length > 0);
    assert.match(item.disposition, /not-a-capability-review-source/u);
  }
});

test('selected action definition source change retains historical pins without promoting capability coverage', () => {
  const delta = review.experienceDefinitionSourceReconciliation;
  const historical = review.definitionOnlySourceReconciliations.find(({ path }) => path === delta.path);
  const projectDelta = review.projectDefinitionSourceReconciliations.find(({ path }) => path === delta.path);
  const sourcePin = review.sourceInventory.find(({ path }) => path === delta.path);
  assert.equal(delta.previousSha256, historical.currentSha256);
  assert.equal(projectDelta.previousSha256, delta.currentSha256, "J-01 action definitions preserve the earlier J-02 action-history chain");
  const captionDelta = review.captionVersionDefinitionSourceReconciliations.find(({ path }) => path === delta.path);
  assert.equal(captionDelta.previousSha256, projectDelta.currentSha256, "caption action definitions extend J-01 history without rewriting it");
  const transcriptDelta = review.transcriptVersionDefinitionSourceReconciliations.find(({ path }) => path === delta.path);
  assert.equal(captionDelta.currentSha256, transcriptDelta.previousSha256);
  const draftDelta = review.captionDraftDefinitionSourceReconciliations.find(({ path }) => path === delta.path);
  assert.equal(draftDelta.previousSha256, transcriptDelta.currentSha256);
  const submissionDelta = review.transcriptionSubmissionDefinitionSourceReconciliations.find(({ path }) => path === delta.path);
  assert.equal(draftDelta.currentSha256, submissionDelta.previousSha256);
  const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path }) => path === delta.path);
  assert.ok(currentOwnerSource, "current action semantics are compared through the additive source overlay");
  assert.equal(currentOwnerSource.currentSha256, hash(readFileSync(resolve(root, delta.path))));
  const laterDeltas = currentOwnerSource.laterSourceDeltas ?? [];
  const priorOverlayDelta = laterDeltas.find(({ currentSha256 }) => currentSha256 === "cf371281266f8b5bcbb953cb9a406147451cdcf74cbf0313558c2c181f4a7424");
  assert.ok(priorOverlayDelta, "the prior cf371… source review remains in the additive history");
  assert.equal(priorOverlayDelta.previousSha256, "598537254f897778b9a9fad54b6a700853c3218809b44360ef6751aa73196ffc",
    "the prior overlay digest remains the start of its historical source delta");
  assert.match(priorOverlayDelta.semanticImpact, /29 existing action classifications/u);
  const actionClassificationDelta = laterDeltas.find(({ currentSha256 }) =>
    currentSha256 === "53633fcf162cc0cd3abc98c6f2f17e26465081154dbb1d5298ebda2957952426");
  assert.ok(actionClassificationDelta, "the PXD-052 action source delta remains in history");
  assert.equal(actionClassificationDelta.previousSha256, priorOverlayDelta.currentSha256,
    "the PXD-052 source delta extends the preserved prior overlay");
  assert.ok(actionClassificationDelta.sourceRefs.includes(`${delta.path}#actions/actionDefinitionSemantics`));
  assert.ok(actionClassificationDelta.sourceRefs.includes(`${delta.path}#actions/@id=media.action.inspect-source/preconditions`));
  assert.ok(actionClassificationDelta.sourceRefs.includes(`${delta.path}#actions/@id=media.action.inspect-provenance/capabilityRefs`));
  assert.ok(actionClassificationDelta.sourceRefs.includes(`${delta.path}#actions/@id=media.action.search-product-guidance/journeyRefs`));
  assert.ok(actionClassificationDelta.sourceRefs.includes(`${delta.path}#actions/@id=media.action.submit-simulation/journeyRefs`));
  assert.match(actionClassificationDelta.semanticImpact, /29 existing action classifications/u);
  assert.match(actionClassificationDelta.semanticImpact, /immutable version/u);
  assert.match(actionClassificationDelta.capabilityImpact, /462-leaf denominator.*383 coverage dispositions.*zero/u);
  assert.match(actionClassificationDelta.acceptanceEffect, /runtime admission/u);
  const currentDelta = laterDeltas.at(-1);
  assert.equal(currentDelta.ownerDecisionRef, ".product-experience/decision-log.md#PXD-236");
  assert.equal(currentDelta.previousSha256, actionClassificationDelta.currentSha256);
  assert.equal(currentDelta.currentSha256, currentOwnerSource.currentSha256);
  assert.ok(currentDelta.sourceRefs.includes(`${delta.path}#actions/@id=media.action.save-storyboard-revision/transportBinding`));
  assert.match(currentDelta.semanticImpact, /DEV_ONLY POST \/dev\/v1\/projects\/\{projectId\}\/storyboard-plans/u);
  assert.match(currentDelta.capabilityImpact, /462-leaf denominator.*383 unresolved coverage.*zero/u);
  assert.match(currentDelta.acceptanceEffect, /no capability coverage.*runtime admission/u);
  assert.equal(sourcePin.sha256, submissionDelta.currentSha256);
  assert.equal(delta.ownerDecisionRef, '.product-experience/decision-log.md#PXD-052');
  assert.equal(delta.coverageEffect, 'no-full-leaf-admission-or-denominator-reduction');
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
});

test('project definition source reconciliations retain exact HEAD history and current pins without capability promotion', () => {
  const expectedPreviousHashes = {
    '.product-experience/pdp-1-domain-data/operations.yaml': 'a7e653096364252f388bee5d06361b2a0472e088ef426b2c3602d80a4a71b8b6',
    '.product-experience/pdp-1-domain-data/domain-objects.yaml': '348d755cad07ba1fd88976088191c06602d023593ad4cb5b0b818b8a2725185f',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': '00b766c8e78cbf71ce9c2cee794a68327a61bf14c625ca222d30c9b23d2d491f',
    '.product-experience/pdp-1-domain-data/states.yaml': '2e3576c6ef7f27ca64da3de86f66890a1c119cc015184cc9369878ce40ee9348',
    '.product-experience/pdp-3-product-experience/action-registry.yaml': 'b2c39d7dc1141a22a7c7b73611811dac01462757ff13a8cd3fdcfddd55865073',
  };
  const expectedPaths = Object.keys(expectedPreviousHashes);
  const records = review.projectDefinitionSourceReconciliations;
  assert.deepEqual(records.map(({ path }) => path), expectedPaths);
  assert.equal(new Set(records.map(({ path }) => path)).size, expectedPaths.length);
  for (const record of records) {
    assert.equal(record.previousSha256, expectedPreviousHashes[record.path], `${record.path} preserves its exact HEAD digest`);
    const captionDelta = review.captionVersionDefinitionSourceReconciliations.find(({ path }) => path === record.path);
    if (captionDelta) {
      assert.equal(record.currentSha256, captionDelta.previousSha256, `${record.path} current historical pin remains the next caption chain's previous pin`);
    } else {
      assert.equal(review.sourceInventory.find(({ path }) => path === record.path)?.sha256, record.currentSha256,
        `${record.path} unchanged historical source pin remains current`);
    }
    assert.match(record.ownerDecisionRef, /\.product-experience\/decision-log\.md#PXD-05[45]$/u);
    assert.match(record.semanticImpact, /J-01|project/iu);
    assert.match(record.capabilityImpact, /383.*unresolved/u);
    assert.match(record.acceptanceEffect, /no capability|no .*capability|no .*phase|no runtime/u);
  }
  const byPath = new Map(records.map((record) => [record.path, record]));
  const previousOperations = review.definitionOnlySourceReconciliations.find(({ path }) => path === expectedPaths[0]);
  const previousObjects = review.definitionOnlySourceReconciliations.find(({ path }) => path === expectedPaths[1]);
  assert.equal(byPath.get(expectedPaths[0]).previousSha256, previousOperations.currentSha256);
  assert.equal(byPath.get(expectedPaths[1]).previousSha256, previousObjects.currentSha256);
  assert.equal(byPath.get(expectedPaths[4]).previousSha256, review.experienceDefinitionSourceReconciliation.currentSha256);
  const sourcePin = path => review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path)?.sha256;
  const captionByPath = new Map(review.captionVersionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const transcriptByPath = new Map(review.transcriptVersionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const draftByPath = new Map(review.captionDraftDefinitionSourceReconciliations.map(record => [record.path, record]));
  const submissionByPath = new Map(review.transcriptionSubmissionDefinitionSourceReconciliations.map(record => [record.path, record]));
  for (const path of expectedPaths.filter(path => captionByPath.has(path))) {
    assert.equal(sourcePin(path), submissionByPath.get(path)?.currentSha256 ?? draftByPath.get(path)?.currentSha256 ?? transcriptByPath.get(path)?.currentSha256 ?? captionByPath.get(path).currentSha256);
  }
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.equal(review.leaves.filter(({ coverageDecision }) => coverageDecision.disposition === 'ACCEPTED').length, 0);
});

test('caption-version definition source reconciliations chain from J-01 history without promoting leaves', () => {
  const expectedPreviousHashes = {
    '.product-experience/pdp-1-domain-data/operations.yaml': 'bee4b826a3f5ab15290d80e80184044e51cdf810154eac903aace28099524185',
    '.product-experience/pdp-1-domain-data/domain-objects.yaml': '52c38599cd1d6b429b46fc2e049c68f7344c769b952a7419b27dc5a0d110ce27',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': '122e3fd6e35c46d5a3cfa22951ef36e586a789b75396c4ddb64a66f3c1488851',
    '.product-experience/pdp-3-product-experience/action-registry.yaml': 'ed643131760a1d0ccd98ce418d33595173c1e1d41e15c708ba5c7ef4cb6c3258',
  };
  const expectedChanges = {
    '.product-experience/pdp-1-domain-data/operations.yaml': ['media.operation.caption-version-write', 'media.operation.caption-version-read'],
    '.product-experience/pdp-1-domain-data/domain-objects.yaml': ['media.domain.caption-version'],
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': ['media.action.save-caption-version', 'media.action.compare-caption-versions'],
    '.product-experience/pdp-3-product-experience/action-registry.yaml': ['media.action.save-caption-version', 'media.action.compare-caption-versions'],
  };
  const priorByPath = new Map(review.projectDefinitionSourceReconciliations.map(record => [record.path, record]));
  const draftByPath = new Map(review.captionDraftDefinitionSourceReconciliations.map(record => [record.path, record]));
  const submissionByPath = new Map(review.transcriptionSubmissionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const records = review.captionVersionDefinitionSourceReconciliations;
  assert.deepEqual(records.map(({ path }) => path), Object.keys(expectedPreviousHashes));
  assert.equal(new Set(records.map(({ path }) => path)).size, records.length);
  for (const record of records) {
    const path = record.path;
    assert.equal(record.previousSha256, expectedPreviousHashes[path], `${path} starts at the exact current J-01 HEAD pin`);
    assert.equal(record.previousSha256, priorByPath.get(path)?.currentSha256, `${path} chains from the preserved project-source history`);
    const transcriptDelta = review.transcriptVersionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
    assert.equal(record.currentSha256, transcriptDelta.previousSha256, `${path} caption digest remains the transcript chain's previous pin`);
    assert.equal(review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path)?.sha256,
      submissionByPath.get(path)?.currentSha256 ?? draftByPath.get(path)?.currentSha256 ?? transcriptDelta.currentSha256,
      `${path} active source inventory points at the latest source definition`);
    assert.deepEqual(record.exactChangedRecords, expectedChanges[path]);
    assert.match(record.ownerDecisionRef, path.endsWith('action-registry.yaml') ? /#PXD-060$/u : /#PXD-058$/u);
    if (path.endsWith('action-registry.yaml')) {
      assert.equal(record.sourceGrammarDecisionRef, '.product-experience/decision-log.md#PXD-059');
    }
    assert.match(record.semanticImpact, /caption|immutable|registration|comparison/iu);
    assert.match(record.capabilityImpact, /462.*unchanged/u);
    assert.match(record.capabilityImpact, /383.*unresolved/u);
    assert.match(record.acceptanceEffect, /no .*runtime|runtime.*NOT_ADMITTED|no .*capability|no .*phase/u);
  }

  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.equal(review.leaves.filter(({ coverageDecision }) => coverageDecision.disposition === 'ACCEPTED').length, 0);
});

test('transcript-version source reconciliations chain from caption pins without promoting capability coverage', () => {
  const expectedPreviousHashes = {
    '.product-experience/pdp-1-domain-data/operations.yaml': 'faa1da75605eb9ed1a0100c7f7d8bd77d6007510a517552b2092fc9a781f2322',
    '.product-experience/pdp-1-domain-data/domain-objects.yaml': '51eb27ef620db17780ecbd24a11ad8a32974e76b6b2438031d980cd5216558dd',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': '4c1a8920f8f8060e111179ba39ae98d752c552425925aff38873f5e926158e97',
    '.product-experience/pdp-3-product-experience/action-registry.yaml': 'c9760aec2e556cba9c514b90cc5a519255c16682e2b8e4cec6d2bbf3c41568af',
  };
  const expectedChanges = {
    '.product-experience/pdp-1-domain-data/operations.yaml': ['media.operation.transcript-version-read'],
    '.product-experience/pdp-1-domain-data/domain-objects.yaml': ['media.domain.transcription', 'media.domain.transcript-version'],
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': ['media.operation.transcript-version-read'],
    '.product-experience/pdp-3-product-experience/action-registry.yaml': ['media.action.review-transcript'],
  };
  const captionByPath = new Map(review.captionVersionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const draftByPath = new Map(review.captionDraftDefinitionSourceReconciliations.map(record => [record.path, record]));
  const submissionByPath = new Map(review.transcriptionSubmissionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const records = review.transcriptVersionDefinitionSourceReconciliations;
  assert.deepEqual(records.map(({ path }) => path), Object.keys(expectedPreviousHashes));
  assert.equal(new Set(records.map(({ path }) => path)).size, records.length);
  for (const record of records) {
    const path = record.path;
    assert.equal(record.previousSha256, expectedPreviousHashes[path], `${path} begins at the preserved caption current pin`);
    assert.equal(record.previousSha256, captionByPath.get(path)?.currentSha256, `${path} extends the caption history chain`);
    const draftDelta = draftByPath.get(path);
    const historicalPin = review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path)?.sha256;
    assert.equal(record.currentSha256, draftDelta?.previousSha256 ?? historicalPin,
      `${path} transcript digest remains intact as a historical chain tip`);
    const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path: sourcePath }) => sourcePath === path);
    assert.ok(currentOwnerSource, `${path} current semantics have an additive source overlay`);
    assertCurrentCutIsReviewed(path, currentOwnerSource);
    assert.equal(review.sourceInventory.find(({ path: sourcePath }) => sourcePath === path)?.sha256,
      submissionByPath.get(path)?.currentSha256 ?? draftDelta?.currentSha256 ?? record.currentSha256, `${path} inventory points to the latest chain head`);
    assert.deepEqual(record.exactChangedRecords, expectedChanges[path]);
    assert.match(record.ownerDecisionRef, path.endsWith('action-registry.yaml') ? /#PXD-064$/u : /#PXD-062$/u);
    if (path.endsWith('action-registry.yaml')) {
      assert.equal(record.sourceDefinitionDecisionRef, '.product-experience/decision-log.md#PXD-062');
      assert.equal(record.sourceGrammarDecisionRef, '.product-experience/decision-log.md#PXD-063');
    }
    assert.match(record.semanticImpact, /transcript|immutable|uncertainty|source/u);
    assert.match(record.capabilityImpact, /462.*unchanged/u);
    assert.match(record.capabilityImpact, /383.*unresolved/u);
    assert.match(record.acceptanceEffect, /no .*runtime|runtime.*NOT_ADMITTED|no .*capability|no .*phase/u);
  }
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.equal(review.leaves.filter(({ coverageDecision }) => coverageDecision.disposition === 'ACCEPTED').length, 0);
});

test('caption-draft source reconciliations chain from transcript pins without changing capability coverage', () => {
  const draftLeafDelta = review.captionDraftLeafBindingReconciliation;
  const expectedPreviousHashes = {
    '.product-experience/pdp-1-domain-data/operations.yaml': 'bd82cc079e64848d9b3b0f5f7aaf663a7a9d5e6b6bb28453356ca4977ee97cfa',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': '59d6833fc810038cc5051941fdcbe657b14a1bb020c1a78861b56c60336cee19',
    '.product-experience/pdp-3-product-experience/action-registry.yaml': '2027e497bad4a7f568103bddcfaa19422067900aec3b4ae3eab40a4e0ab44994',
  };
  const expectedChanges = {
    '.product-experience/pdp-1-domain-data/operations.yaml': ['media.operation.caption-draft-write'],
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': ['media.operation.caption-draft-write'],
    '.product-experience/pdp-3-product-experience/action-registry.yaml': ['media.action.correct-caption', 'media.action.align-caption-timing'],
  };
  const transcriptByPath = new Map(review.transcriptVersionDefinitionSourceReconciliations.map(record => [record.path, record]));
  const records = review.captionDraftDefinitionSourceReconciliations;
  assert.deepEqual(records.map(({ path }) => path), Object.keys(expectedPreviousHashes));
  assert.equal(new Set(records.map(({ path }) => path)).size, records.length);
  for (const record of records) {
    const path = record.path;
    assert.equal(record.previousSha256, expectedPreviousHashes[path]);
    assert.equal(record.previousSha256, transcriptByPath.get(path)?.currentSha256, `${path} extends rather than replaces transcript history`);
    const submissionDelta = review.transcriptionSubmissionDefinitionSourceReconciliations.find(({ path: sourcePath }) => sourcePath === path);
    assert.equal(submissionDelta?.previousSha256, record.currentSha256);
    assert.deepEqual(record.exactChangedRecords, expectedChanges[path]);
    assert.equal(record.ownerDecisionRef, path.endsWith('action-registry.yaml')
      ? '.product-experience/decision-log.md#PXD-068'
      : '.product-experience/decision-log.md#PXD-066');
    assert.match(record.semanticImpact, /draft|manual|session-local/u);
    assert.match(record.capabilityImpact, /462.*unchanged/u);
    assert.match(record.capabilityImpact, /383.*unresolved/u);
    assert.match(record.acceptanceEffect, /NOT_ADMITTED|no .*runtime/u);
  }
  const forcedAlign = review.leaves.find(({ id }) => id === 'media.speech.transcription.forced-align');
  assert.equal(forcedAlign.manualTimingNonEquivalence.decisionRef, '.product-experience/decision-log.md#PXD-069');
  assert.match(forcedAlign.manualTimingNonEquivalence.status, /HISTORICAL_JOURNEY_TRACE_ONLY/u);
  assert.deepEqual(forcedAlign.operation.explicitOperationBindings, []);
  assert.deepEqual(draftLeafDelta.previousBindings, [
    { leaf: 'media.speech.transcription.forced-align', actionRef: 'media.action.align-caption-timing', operationRef: 'media.operation.caption-draft-write' },
  ]);
  assert.deepEqual(draftLeafDelta.currentBindings, []);
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.equal(review.leaves.filter(({ coverageDecision }) => coverageDecision.disposition === 'ACCEPTED').length, 0);
});

test('transcription-submission definition reconciliation extends the draft chain without admitting coverage', () => {
  const expectedPreviousHashes = {
    '.product-experience/pdp-1-domain-data/operations.yaml': '1190e27e61882054b7c1ae92e06120b16035f914876a29637b1940203f2b011d',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': 'c500cfb35e83163f7b4cc10480f290b9ff12d399aa3ff3dd23009b504e4978ab',
    '.product-experience/pdp-3-product-experience/action-registry.yaml': '07fb3322b656c61df45e38336cb8375f0c852ddc66504137f53f24e81acd3c5f',
  };
  const expectedChanges = {
    '.product-experience/pdp-1-domain-data/operations.yaml': ['media.operation.transcription-submission'],
    '.product-experience/pdp-1-domain-data/action-contracts.yaml': ['media.operation.transcription-submission'],
    '.product-experience/pdp-3-product-experience/action-registry.yaml': ['media.action.request-transcription'],
  };
  const draftByPath = new Map(review.captionDraftDefinitionSourceReconciliations.map(record => [record.path, record]));
  const records = review.transcriptionSubmissionDefinitionSourceReconciliations;
  assert.deepEqual(records.map(({ path }) => path), Object.keys(expectedPreviousHashes));
  assert.equal(new Set(records.map(({ path }) => path)).size, records.length);
  for (const record of records) {
    assert.equal(record.previousSha256, expectedPreviousHashes[record.path]);
    assert.equal(record.previousSha256, draftByPath.get(record.path)?.currentSha256);
    const currentOwnerSource = review.ownerDefinitionSourceReconciliation.records.find(({ path }) => path === record.path);
    assert.ok(currentOwnerSource, `${record.path} current semantics have an additive source overlay`);
    assertCurrentCutIsReviewed(record.path, currentOwnerSource);
    assert.equal(review.sourceInventory.find(({ path }) => path === record.path)?.sha256, record.currentSha256);
    assert.deepEqual(record.exactChangedRecords, expectedChanges[record.path]);
    assert.equal(record.ownerDecisionRef, record.path.endsWith('action-registry.yaml')
      ? '.product-experience/decision-log.md#PXD-072'
      : '.product-experience/decision-log.md#PXD-070');
    assert.match(record.semanticImpact, /request|submission|receipt/u);
    assert.match(record.capabilityImpact, /462.*unchanged/u);
    assert.match(record.capabilityImpact, /383.*unresolved/u);
    assert.match(record.acceptanceEffect, /NOT_ADMITTED|no .*runtime/u);
  }
  assert.equal(review.denominatorReconciliation.capabilityLeaves, 462);
  assert.equal(review.denominatorReconciliation.unresolvedCoverageDispositions, 383);
  assert.equal(review.denominatorReconciliation.machineOperationDispositions, 0);
  assert.equal(review.leaves.filter(({ coverageDecision }) => coverageDecision.disposition === 'ACCEPTED').length, 0);
});
