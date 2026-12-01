import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { resolvePdp0CurrentCapabilityPopulation } from '../scripts/lib/media-product-definition-residuals.mjs';

const root = resolve(new URL('..', import.meta.url).pathname);
const parseYaml = createRequire(resolve(root, '../ghatana-tools/package.json'))('yaml').parse;
const readYaml = (path) => parseYaml(readFileSync(resolve(root, path), 'utf8'));

test('future capability decision refs are bound to the exact capability identity', () => {
  const capabilityLeafReview = readYaml('.product-experience/pdp-0-product-truth/capability-leaf-review.yaml');
  const capabilitiesDocument = readYaml('.product-experience/pdp-0-product-truth/capabilities.yaml');
  const campaignExtensionsDocument = readYaml('.product-experience/pdp-0-product-truth/campaign-extensions.yaml');
  const input = { capabilityLeafReview, capabilitiesDocument, campaignExtensionsDocument };

  const current = resolvePdp0CurrentCapabilityPopulation(input);
  assert.equal(current.ok, true);
  assert.equal(current.declaredTotalCount, 470);
  assert.equal(current.declaredCurrentCount + current.sourceSuccessorIds.length, 464);
  assert.deepEqual(current.sourceSuccessorIds, ['media.job.reconcile-outcome']);

  const missingCurrentCompileDecision = structuredClone(campaignExtensionsDocument);
  missingCurrentCompileDecision.currentDefinitionPopulation.versionDisposition.decisionRefs = [
    '.product-experience/decision-log.md#PXD-220',
    '.product-experience/decision-log.md#PXD-221',
  ];
  assert.equal(resolvePdp0CurrentCapabilityPopulation({ ...input, campaignExtensionsDocument: missingCurrentCompileDecision }).ok, false);

  const wrongDecision = structuredClone(campaignExtensionsDocument);
  wrongDecision.currentDefinitionPopulation.versionDisposition.futureVersionProposals
    .find((row) => row.capabilityId === 'media.project.scene.patch-merge').decisionRef = '.product-experience/decision-log.md#PXD-226';
  assert.equal(resolvePdp0CurrentCapabilityPopulation({ ...input, campaignExtensionsDocument: wrongDecision }).ok, false);

  const deferredCompile = structuredClone(campaignExtensionsDocument);
  const version = deferredCompile.currentDefinitionPopulation.versionDisposition;
  version.currentVersionExtensionCapabilityIds = [];
  version.currentVersionCapabilityLeaves = 462;
  version.futureVersionProposalCapabilityLeaves = 7;
  version.decisionRefs = ['.product-experience/decision-log.md#PXD-220', '.product-experience/decision-log.md#PXD-221'];
  version.futureVersionProposals.push({
    capabilityId: 'media.recipe.specification.compile', scopeStatus: 'DEFERRED',
    version: 'later-governed-version', decisionRef: '.product-experience/decision-log.md#PXD-220',
  });
  version.futureVersionProposals.sort((a, b) => a.capabilityId.localeCompare(b.capabilityId));
  const successorPopulation = deferredCompile.currentDefinitionPopulation.pdp0SourceSuccessors;
  successorPopulation.aggregateCurrentCapabilityCount = 463;
  const deferredReview = structuredClone(capabilityLeafReview);
  const pxd226Review = deferredReview.currentVersionExtensionOwnerAndTrust;
  pxd226Review.population.currentVersionExtensionCount = 0;
  pxd226Review.population.futureVersionExtensionCount = 7;
  pxd226Review.population.currentVersionTotal = 462;
  pxd226Review.ownerAdjudications = [];
  pxd226Review.trustReconstructionDispositions = [];
  delete pxd226Review.qualityApplicability;
  delete pxd226Review.downstreamPdp1;
  const sourceSuccessorReview = pxd226Review.pdp0SourceSuccessors;
  sourceSuccessorReview.population.pxd226CurrentVersionTotal = 462;
  sourceSuccessorReview.population.aggregateCurrentVersionTotal = 463;
  const deferredCapabilities = structuredClone(capabilitiesDocument);
  deferredCapabilities.capabilities.find((row) => row.id === 'media.recipe.specification.compile').scopeStatus = 'DEFERRED';
  const deferredInput = {
    capabilityLeafReview: deferredReview,
    capabilitiesDocument: deferredCapabilities,
    campaignExtensionsDocument: deferredCompile,
  };
  const deferred = resolvePdp0CurrentCapabilityPopulation(deferredInput);
  assert.equal(deferred.ok, true, deferred.diagnostics.join('; '));
  assert.equal(deferred.declaredCurrentCount + deferred.sourceSuccessorIds.length, 463);

  const strayCurrentDecision = structuredClone(deferredCompile);
  strayCurrentDecision.currentDefinitionPopulation.versionDisposition.decisionRefs.push('.product-experience/decision-log.md#PXD-226');
  assert.equal(resolvePdp0CurrentCapabilityPopulation({
    ...deferredInput, campaignExtensionsDocument: strayCurrentDecision,
  }).ok, false);

  const missingSourceSuccessorDecision = structuredClone(campaignExtensionsDocument);
  missingSourceSuccessorDecision.currentDefinitionPopulation.pdp0SourceSuccessors.sourceDecisionRef =
    '.product-experience/decision-log.md#PXD-269';
  assert.equal(resolvePdp0CurrentCapabilityPopulation({
    ...input, campaignExtensionsDocument: missingSourceSuccessorDecision,
  }).ok, false);

  const wrongSourceSuccessor = structuredClone(campaignExtensionsDocument);
  wrongSourceSuccessor.currentDefinitionPopulation.pdp0SourceSuccessors.records[0].capabilityId =
    'media.job.check-outcome';
  assert.equal(resolvePdp0CurrentCapabilityPopulation({
    ...input, campaignExtensionsDocument: wrongSourceSuccessor,
  }).ok, false);
});
