import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import crypto from 'node:crypto';
import { projectPdp0DefinitionExtensionApplicability, readSources, validatePdp0SurfaceDenominator } from '../scripts/check-media-pdp0-surface-denominator.mjs';
import { pdp0PhaseScopedSourcePins } from '../scripts/report-media-pdp-readiness.mjs';
import { fingerprintPxdDecisionSection } from '../scripts/lib/pdp0-phase-scoped-source-fingerprints.mjs';

const sourceBaseline = readSources();
const cloneSources = () => structuredClone(sourceBaseline);
const codes = (result) => result.findings.map((finding) => finding.code);

test('PDP-0 denominator recomputes exact source populations and validates current source refs', () => {
  const { registry, topology } = cloneSources();
  const result = validatePdp0SurfaceDenominator(registry, topology);
  assert.equal(result.ok, true);
  assert.deepEqual(result.stats, {
      physicalManifestCandidates: 28,
      compositions: 7,
      logicalConsumers: 21,
      registrySurfaces: 21,
      archivedConsumers: 1,
      activeLogicalConsumers: 20,
      activeLogicalScopesResolved: 20,
      applicablePhysicalPdp0: 16,
      notApplicableSupportPhysicalPdp0: 9,
      noImplementationAdmittedPhysicalPdp0: 3,
      denominator: 56,
  });
  assert.deepEqual(result.findings, []);
  assert.equal(result.consumerScopes.length, 20);
  assert.equal(pdp0PhaseScopedSourcePins()['.product-experience/decision-log.md#PXD-230-section'],
    fingerprintPxdDecisionSection(readFileSync('.product-experience/decision-log.md', 'utf8'), 'PXD-230').sha256);
});

test('PXD-230 preserves the 54 status preimage and all 56 topology identities in its additive successor', () => {
  const predecessorBytes = readFileSync('docs/implementation/verification/pdp-38/pdp-0-phase-dev-status.predecessor-pxd230-2026-11-16.json');
  const predecessor = JSON.parse(predecessorBytes);
  const successor = JSON.parse(readFileSync('docs/implementation/verification/pdp-38/pdp0-status-denominator-successor-pxd230-2026-11-16.json', 'utf8'));
  const { topology } = cloneSources();
  const currentRows = [
    ...topology.manifestCandidates.map(row => ({ surfaceId: row.surfaceId, type: 'PHYSICAL' })),
    ...topology.compositions.map(row => ({ surfaceId: row.surfaceId, type: 'COMPOSITION' })),
    ...topology.consumerCrosswalk.map(row => ({ surfaceId: row.surfaceId, type: 'LOGICAL' })),
  ].sort((a, b) => a.surfaceId.localeCompare(b.surfaceId));
  assert.equal(successor.decisionRef, '.product-experience/decision-log.md#PXD-230');
  assert.equal(successor.predecessor.statusSha256, crypto.createHash('sha256').update(predecessorBytes).digest('hex'));
  assert.equal(successor.predecessor.reportedDenominator.denominator, 54);
  assert.equal(predecessor.campaignDenominator.denominator, 54);
  assert.equal(successor.currentDenominator.total, 56);
  assert.deepEqual(successor.identityProjection.rows, currentRows);
  assert.deepEqual(successor.identityPreservation, {
    predecessorIdentityCount: 56,
    currentIdentityCount: 56,
    removed: [],
    added: [],
    changedType: [],
    allPredecessorIdentitiesRetained: true,
  });
  assert.equal(successor.currentSourceFingerprints['.product-experience/decision-log.md#PXD-230-section'],
    fingerprintPxdDecisionSection(readFileSync('.product-experience/decision-log.md', 'utf8'), 'PXD-230').sha256);
  assert.equal(successor.phaseStatusEffect, 'NONE');
  assert.equal(successor.ownerAcceptance, 'NOT_CLAIMED');
  assert.equal(successor.independentAcceptance, 'NOT_CLAIMED');
});

test('preserves PXD-226 and PXD-207 populations while binding the PXD-283 successor to its direct channels', () => {
  const { registry, topology, authority } = cloneSources();
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  const applicability = result.proposalApplicability;
  const pxd226Population = authority.capabilityLeafReview.currentVersionExtensionOwnerAndTrust.population;
  const pxd283Successor = authority.capabilityLeafReview.currentVersionExtensionOwnerAndTrust.pdp0SourceSuccessors;
  assert.equal(authority.capabilities.capabilities.length, 470);
  assert.equal(pxd226Population.totalCapabilityDefinitions, 469);
  assert.equal(pxd283Successor.population.pxd226TotalCapabilityDefinitions, 469);
  assert.equal(pxd283Successor.population.successorCapabilityCount, 1);
  assert.equal(pxd283Successor.population.aggregateCapabilityDefinitions, 470);
  assert.deepEqual(result.capabilityPopulation, {
    pxd226CapabilityDefinitions: 469,
    pxd283SourceSuccessorDefinitions: 1,
    aggregateCapabilityDefinitions: 470,
  });
  assert.deepEqual(pxd283Successor.ownerAdjudications.map(row => row.capabilityRef), ['media.job.reconcile-outcome']);
  const pxd283Channels = pxd283Successor.ownerAdjudications[0].channelApplicability;
  assert.equal(pxd283Channels.length, 11);
  assert.deepEqual(
    pxd283Channels.filter(row => row.disposition === 'SOURCE_DECLARED_DEFINITION_APPLICABLE').map(row => row.channelRef).sort(),
    ['media.channel.cli', 'media.channel.http-api', 'media.channel.web'],
  );
  assert.equal(pxd283Channels.every(row => row.executionAdmission === 'NOT_ADMITTED'), true);
  const invalidMatrix = cloneSources();
  invalidMatrix.authority.capabilityLeafReview.currentVersionExtensionOwnerAndTrust.pdp0SourceSuccessors.ownerAdjudications[0]
    .channelApplicability.find(row => row.channelRef === 'media.channel.grpc-api').disposition = 'SOURCE_DECLARED_DEFINITION_APPLICABLE';
  const invalidMatrixResult = validatePdp0SurfaceDenominator(invalidMatrix.registry, invalidMatrix.topology, invalidMatrix.authority);
  assert.equal(invalidMatrixResult.ok, false);
  assert.ok(codes(invalidMatrixResult).includes('PDP0_SOURCE_SUCCESSOR_AUTHORITY'));
  assert.equal(authority.capabilityLeafReview.ownerCapabilityLeafAdjudication.records.length, 462);
  assert.equal(authority.campaignExtensions.currentDefinitionPopulation.records.length, 7);
  const scopeBySurface = new Map(result.consumerScopes.map(row => [row.surfaceId, row]));
  assert.deepEqual(
    result.consumerScopes.filter(row => row.capabilityIntentRefs.includes('media.job.reconcile-outcome')).map(row => row.surfaceId).sort(),
    ['media.surface.cli', 'media.surface.public-http', 'media.surface.web'],
  );
  for (const surfaceId of ['media.surface.service-grpc', 'media.surface.types-library', 'media.surface.ui-library', 'media.surface.agent-tools']) {
    assert.equal(scopeBySurface.get(surfaceId).capabilityIntentRefs.includes('media.job.reconcile-outcome'), false);
  }
  assert.equal(scopeBySurface.get('media.surface.agent-tools').capabilityIntentRefs.length, 14);
  assert.equal(scopeBySurface.get('media.surface.agent-tools').capabilityIntentRefs.includes('media.multimodal.analyze.cross-modal'), true);
  assert.equal(applicability.records.length, 7 * 11 * 56);
  assert.equal(applicability.surfaceCellCount, 7 * 56);
  assert.equal(applicability.channelCount, 11);
  assert.deepEqual(applicability.surfaceCounts, {
    OWNER_DECIDED_APPLICABLE: 14,
    DERIVED_AGGREGATE_OWNER_DECISION: 21,
    NOT_APPLICABLE_OWNER_DECISION: 287,
    NOT_APPLICABLE_SUPPORT: 63,
    NOT_APPLICABLE_ARCHIVED: 7,
  });
  assert.deepEqual(applicability.counts, {
    OWNER_DECIDED_APPLICABLE: 14,
    DERIVED_AGGREGATE_OWNER_DECISION: 21,
    NOT_APPLICABLE_OWNER_DECISION: 3507,
    NOT_APPLICABLE_SUPPORT: 693,
    NOT_APPLICABLE_ARCHIVED: 77,
  });
  assert.equal(applicability.status, 'SOURCE_CURRENT_OWNER_DECISIONS_COMPLETE');
  assert.equal(applicability.records.every(row => row.decisionRef === '.product-experience/decision-log.md#PXD-207'), true);
  assert.equal(applicability.records.every(row => row.ownerApproval === 'NOT_CLAIMED'
    && row.independentAcceptance === 'NOT_CLAIMED' && row.executionAdmission === 'NOT_ADMITTED'), true);
  assert.equal(applicability.records.some(row => row.capabilityRef === 'media.job.reconcile-outcome'), false);
  assert.equal(applicability.records.some(row => row.disposition === 'UNKNOWN_PENDING_OWNER_DECISION' || row.disposition === 'NOT_APPLICABLE' || row.disposition === 'N/A'), false);
  assert.deepEqual(
    [...new Set(applicability.records.filter(row => ['OWNER_DECIDED_APPLICABLE', 'DERIVED_AGGREGATE_OWNER_DECISION'].includes(row.disposition)).map(row => row.capabilityRef))].sort(),
    authority.campaignExtensions.currentDefinitionPopulation.records.map(row => row.capabilityId).sort(),
  );
});

test('binds version decision refs to the exact future capability identity', () => {
  const { registry, topology, authority } = cloneSources();
  const futureProjectProposal = authority.campaignExtensions.currentDefinitionPopulation.versionDisposition.futureVersionProposals
    .find(row => row.capabilityId === 'media.project.scene.patch-merge');
  futureProjectProposal.decisionRef = '.product-experience/decision-log.md#PXD-226';
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  assert.equal(result.ok, false);
  assert.ok(codes(result).includes('PDP0_VERSION_SCOPE_PARTITION'));

  const projectionAuthority = cloneSources().authority;
  projectionAuthority.campaignExtensions.currentDefinitionPopulation.versionDisposition.futureVersionProposals
    .find(row => row.capabilityId === 'media.project.scene.patch-merge').decisionRef = '.product-experience/decision-log.md#PXD-226';
  const projection = projectPdp0DefinitionExtensionApplicability(cloneSources().registry, cloneSources().topology, projectionAuthority);
  assert.equal(projection.ok, false);
  assert.ok(projection.findings.some(row => row.code === 'PDP0_VERSION_SCOPE_PARTITION'));
});

test('rejects extension applicability that promotes an unmatched API map or changes the owner boundary', () => {
  const badChannel = cloneSources();
  badChannel.authority.applications.coordinatorDefinitionExtensionApplicability.records
    .find(row => row.capabilityRef === 'media.recipe.specification.compile').candidateChannelRef = 'media.channel.api';
  assert.ok(codes(validatePdp0SurfaceDenominator(badChannel.registry, badChannel.topology, badChannel.authority)).includes('PDP0_EXTENSION_APPLICABILITY_RECORD'));

  const badAuthority = cloneSources();
  badAuthority.authority.applications.coordinatorDefinitionExtensionApplicability.ownerApproval = 'APPROVED';
  assert.ok(codes(validatePdp0SurfaceDenominator(badAuthority.registry, badAuthority.topology, badAuthority.authority)).includes('PDP0_EXTENSION_APPLICABILITY_AUTHORITY'));
});

test('rejects missing explicit owner-decided channel or surface rationale', () => {
  const badSurface = cloneSources();
  const extension = badSurface.authority.applications.coordinatorDefinitionExtensionApplicability.records[0];
  extension.decision.excludedSurfaceRefs.pop();
  assert.ok(codes(validatePdp0SurfaceDenominator(badSurface.registry, badSurface.topology, badSurface.authority)).includes('PDP0_EXTENSION_APPLICABILITY_RECORD'));

  const badChannel = cloneSources();
  const row = badChannel.authority.applications.coordinatorDefinitionExtensionApplicability.records[0].decision.excludedChannelRefs[0];
  row.rationale = '';
  assert.ok(codes(validatePdp0SurfaceDenominator(badChannel.registry, badChannel.topology, badChannel.authority)).includes('PDP0_EXTENSION_APPLICABILITY_RECORD'));
});

test('rejects duplicate consumer identities', () => {
  const { registry, topology } = cloneSources();
  topology.consumerCrosswalk.push(structuredClone(topology.consumerCrosswalk[0]));
  assert.ok(codes(validatePdp0SurfaceDenominator(registry, topology)).includes('CONSUMER_ID_DUPLICATE'));
});

test('rejects a missing consumer surface and a missing registry mapping', () => {
  const { registry, topology } = cloneSources();
  const missing = topology.consumerCrosswalk.findIndex((row) => row.surfaceId === 'media.surface.sdk');
  topology.consumerCrosswalk.splice(missing, 1);
  const result = validatePdp0SurfaceDenominator(registry, topology);
  assert.ok(codes(result).includes('REGISTRY_CONSUMER_UNMAPPED'));
  const { registry: registry2, topology: topology2 } = cloneSources();
  topology2.consumerCrosswalk[0].surfaceId = 'media.surface.missing';
  assert.ok(codes(validatePdp0SurfaceDenominator(registry2, topology2)).includes('CONSUMER_REGISTRY_MISSING'));
});

test('rejects missing and unknown physical PDP-0 dispositions', () => {
  for (const disposition of [undefined, 'PDP-1_ONLY']) {
    const { registry, topology } = cloneSources();
    const physical = topology.manifestCandidates[0];
    if (disposition === undefined) delete physical.phaseApplicability['PDP-0'];
    else physical.phaseApplicability['PDP-0'].disposition = disposition;
    assert.ok(codes(validatePdp0SurfaceDenominator(registry, topology)).includes('PHYSICAL_PDP0_DISPOSITION'));
  }
});

test('rejects non-applicable physical/composite rows without rationale', () => {
  const { registry, topology } = cloneSources();
  const support = topology.manifestCandidates.find((row) => row.phaseApplicability['PDP-0'].disposition === 'NOT_APPLICABLE_SUPPORT');
  support.phaseApplicability['PDP-0'].rationale = '  ';
  const result = validatePdp0SurfaceDenominator(registry, topology);
  assert.ok(codes(result).includes('PHYSICAL_PDP0_RATIONALE'));
  const { registry: registry2, topology: topology2 } = cloneSources();
  topology2.compositions[1].phaseApplicability['PDP-0'].rationale = '';
  assert.ok(codes(validatePdp0SurfaceDenominator(registry2, topology2)).includes('COMPOSITION_PDP0_RATIONALE'));
});

test('requires source-backed direct meaning refs for applicable compositions', () => {
  const { registry, topology } = cloneSources();
  const composite = topology.compositions.find((row) => row.phaseApplicability['PDP-0'].disposition === 'DIRECT_CROSS_CHILD_MEANING');
  composite.phaseApplicability['PDP-0'].requirementIds = [];
  composite.phaseApplicability['PDP-0'].capabilityFamilyIds = [];
  composite.phaseApplicability['PDP-0'].capabilityIntentIds = [];
  composite.phaseApplicability['PDP-0'].intentIds = [];
  const result = validatePdp0SurfaceDenominator(registry, topology);
  assert.ok(codes(result).includes('COMPOSITION_PDP0_REFS'));
});

test('requires physical authority source refs to exist', () => {
  const { registry, topology } = cloneSources();
  const physical = topology.manifestCandidates.find((row) => row.phaseApplicability['PDP-0'].disposition === 'APPLICABLE');
  physical.phaseApplicability['PDP-0'].authorityRef = '.product-experience/not-a-real-pdp0-authority.yaml';
  assert.ok(codes(validatePdp0SurfaceDenominator(registry, topology)).includes('SOURCE_REF_MISSING'));
});

test('resolves all active logical consumers through source-current exact PDP-0 scopes', () => {
  const { registry, topology, authority } = cloneSources();
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  assert.equal(result.stats.activeLogicalConsumers, 20);
  assert.equal(result.stats.activeLogicalScopesResolved, 20);
  assert.equal(result.ok, true);
});

test('P0-07 exact declarative acceptance-case scope resolves all 61 case-to-surface-leaf pairs', () => {
  const { registry, topology, authority } = cloneSources();
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  const clauses = authority.requirements.declarativeProductionProfile.acceptanceClauses;
  const bySurface = new Map([
    ['media.surface.production-studio', 24],
    ['media.surface.interactive-demo-player', 13],
    ['media.surface.recorder-orchestrator', 24],
  ]);
  assert.equal(clauses.length, 61);
  assert.equal(result.ok, true);
  for (const [surfaceId, count] of bySurface) {
    const expectedCaseRefs = clauses.filter(clause => clause.surfaceId === surfaceId).map(clause => clause.id).sort();
    const scope = result.consumerScopes.find(item => item.surfaceId === surfaceId);
    assert.equal(expectedCaseRefs.length, count);
    assert.deepEqual(scope.declarativeAcceptanceCaseRefs, expectedCaseRefs);
    assert.equal(scope.capabilityIntentRefs.length, {
      'media.surface.production-studio': 37,
      'media.surface.interactive-demo-player': 8,
      'media.surface.recorder-orchestrator': 25,
    }[surfaceId]);
  }
  const scopedRefs = result.consumerScopes.flatMap(scope => scope.declarativeAcceptanceCaseRefs);
  assert.equal(scopedRefs.length, 61);
  assert.equal(new Set(scopedRefs).size, 61);
});

test('P0-07 rejects missing, duplicate, unknown, cross-surface, and channel-inapplicable declarative case bindings', () => {
  const missing = cloneSources();
  missing.authority.applications.logicalConsumerPdp0Scope.records
    .find(record => record.surfaceRef === 'media.surface.production-studio')
    .declarativeAcceptanceCaseRefs.pop();
  assert.ok(codes(validatePdp0SurfaceDenominator(missing.registry, missing.topology, missing.authority)).includes('CONSUMER_PDP0_ACCEPTANCE_CASE_UNBOUND'));

  const duplicate = cloneSources();
  const duplicateScope = duplicate.authority.applications.logicalConsumerPdp0Scope.records
    .find(record => record.surfaceRef === 'media.surface.production-studio');
  duplicateScope.declarativeAcceptanceCaseRefs.push(duplicateScope.declarativeAcceptanceCaseRefs[0]);
  assert.ok(codes(validatePdp0SurfaceDenominator(duplicate.registry, duplicate.topology, duplicate.authority)).includes('CONSUMER_PDP0_ACCEPTANCE_CASE_REFS'));

  const unknown = cloneSources();
  unknown.authority.applications.logicalConsumerPdp0Scope.records
    .find(record => record.surfaceRef === 'media.surface.production-studio')
    .declarativeAcceptanceCaseRefs.push('MEDIA-DECL-P0-AC-UNKNOWN');
  assert.ok(codes(validatePdp0SurfaceDenominator(unknown.registry, unknown.topology, unknown.authority)).includes('CONSUMER_PDP0_ACCEPTANCE_CASE_REF_UNKNOWN'));

  const crossSurface = cloneSources();
  crossSurface.authority.requirements.declarativeProductionProfile.acceptanceClauses
    .find(clause => clause.id === 'MEDIA-DECL-P0-AC-001').surfaceId = 'media.surface.recorder-orchestrator';
  assert.ok(codes(validatePdp0SurfaceDenominator(crossSurface.registry, crossSurface.topology, crossSurface.authority)).includes('CONSUMER_PDP0_ACCEPTANCE_CASE_SURFACE'));

  const channelMismatch = cloneSources();
  channelMismatch.authority.capabilityLeafReview.ownerCapabilityLeafAdjudication.records
    .find(record => record.capabilityRef === 'media.simulation.output.timestamped-state')
    .channelApplicability.find(row => row.channelRef === 'media.channel.embedded').disposition = 'OWNER_SELECTED_NOT_APPLICABLE_TO_THIS_LEAF';
  assert.ok(codes(validatePdp0SurfaceDenominator(channelMismatch.registry, channelMismatch.topology, channelMismatch.authority)).includes('CONSUMER_PDP0_ACCEPTANCE_CASE_CHANNEL'));
});

test('keeps generic Web partition exact and records delegated Studio scope without owner-approval claims', () => {
  const { registry, topology, authority } = cloneSources();
  const web = authority.applications.channels.find((channel) => channel.id === 'media.channel.web').ownerDefinitionApplicability;
  const applicable = web.familyConsumers.flatMap((family) => family.webApplicableCapabilityRefs ?? []);
  const nonApplicable = web.familyConsumers.flatMap((family) => family.webNonApplicableCapabilityRefs ?? []);
  const studioRecord = web.consumerSpecificApplicability.records.find((record) => record.surfaceRef === 'media.surface.production-studio');
  const studioScope = authority.applications.logicalConsumerPdp0Scope.records.find((record) => record.surfaceRef === 'media.surface.production-studio');
  const profileGroups = [...new Set(authority.recorderStudio.featureProfiles
    .filter((profile) => profile.ownerSurface === 'media.surface.production-studio')
    .map((profile) => profile.ownerCapabilityGroup))];
  const profileLeafIds = [...new Set(profileGroups.flatMap((group) => authority.recorderStudio.capabilityBindings[group] ?? []))];
  assert.equal(applicable.length, 77);
  assert.equal(nonApplicable.length, 385);
  assert.equal(new Set([...applicable, ...nonApplicable]).size, 462);
  assert.equal(applicable.some((id) => nonApplicable.includes(id)), false);
  const studioCases = authority.requirements.declarativeProductionProfile.acceptanceClauses
    .filter(clause => clause.surfaceId === 'media.surface.production-studio');
  const studioCaseLeafIds = [...new Set(studioCases.map(clause => clause.capabilityLeafId))];
  assert.deepEqual([...studioRecord.capabilityIntentRefs].sort(), [...new Set([
    ...profileLeafIds.filter((id) => nonApplicable.includes(id)),
    ...studioCaseLeafIds.filter((id) => nonApplicable.includes(id)),
  ])].sort());
  assert.equal(studioRecord.capabilityIntentRefs.length, 32);
  assert.equal(studioRecord.status, 'DELEGATED_SOURCE_DEFINITION_SELECTION; DEFINITION_ONLY');
  assert.equal(studioRecord.acceptanceCaseSourceRef, '.product-experience/pdp-0-product-truth/requirements.yaml#/declarativeProductionProfile/acceptanceClauses');
  assert.match(studioRecord.rationale, /owner approval.*not implied/i);
  assert.match(authority.applications.logicalConsumerPdp0Scope.authority, /source-definition-coordinator/);
  assert.match(authority.applications.logicalConsumerPdp0Scope.status, /owner-acceptance-and-runtime-admission-pending/);
  assert.match(studioScope.consumerApplicabilityRef, /consumerSpecificApplicability/);
  assert.equal(validatePdp0SurfaceDenominator(registry, topology, authority).ok, true);

  const mutation = cloneSources();
  mutation.authority.applications.channels.find((channel) => channel.id === 'media.channel.web')
    .ownerDefinitionApplicability.consumerSpecificApplicability.records[0].capabilityIntentRefs.pop();
  assert.ok(codes(validatePdp0SurfaceDenominator(mutation.registry, mutation.topology, mutation.authority)).includes('PDP0_WEB_CONSUMER_APPLICABILITY'));

  const falseOwnerApproval = cloneSources();
  falseOwnerApproval.authority.applications.logicalConsumerPdp0Scope.status = 'OWNER_APPROVED';
  assert.ok(codes(validatePdp0SurfaceDenominator(falseOwnerApproval.registry, falseOwnerApproval.topology, falseOwnerApproval.authority)).includes('PDP0_SCOPE_AUTHORITY_BOUNDARY'));

  const staleScopeContract = cloneSources();
  staleScopeContract.authority.applications.logicalConsumerPdp0Scope.status = 'SOURCE_CURRENT_DEFINITION_SCOPE; acceptance-and-admission-pending';
  const staleResult = validatePdp0SurfaceDenominator(staleScopeContract.registry, staleScopeContract.topology, staleScopeContract.authority);
  assert.ok(codes(staleResult).includes('PDP0_SCOPE_AUTHORITY_BOUNDARY'));
  assert.equal(staleResult.stats.activeLogicalScopesResolved, 0);
});

test('rejects a missing or duplicate logical-consumer scope record', () => {
  const missing = cloneSources();
  missing.authority.applications.logicalConsumerPdp0Scope.records = missing.authority.applications.logicalConsumerPdp0Scope.records.filter((record) => record.surfaceRef !== 'media.surface.agent-tools');
  const missingResult = validatePdp0SurfaceDenominator(missing.registry, missing.topology, missing.authority);
  assert.ok(codes(missingResult).includes('CONSUMER_PDP0_SCOPE_MISSING'));
  assert.equal(missingResult.stats.activeLogicalScopesResolved, 19);

  const duplicate = cloneSources();
  duplicate.authority.applications.logicalConsumerPdp0Scope.records.push(structuredClone(duplicate.authority.applications.logicalConsumerPdp0Scope.records[0]));
  assert.ok(codes(validatePdp0SurfaceDenominator(duplicate.registry, duplicate.topology, duplicate.authority)).includes('CONSUMER_PDP0_SCOPE_DUPLICATE'));
});

test('rejects duplicate channel candidates and missing agent/event surface bindings', () => {
  const duplicate = cloneSources();
  duplicate.registry.channelSurfaceProposals.mappings.find((mapping) => mapping.channelRef === 'media.channel.agent').candidateSurfaceRefs.push('media.surface.agent-tools');
  assert.ok(codes(validatePdp0SurfaceDenominator(duplicate.registry, duplicate.topology, duplicate.authority)).includes('CHANNEL_CANDIDATE_DUPLICATE'));

  const missing = cloneSources();
  missing.registry.channelSurfaceProposals.mappings = missing.registry.channelSurfaceProposals.mappings.filter((mapping) => mapping.channelRef !== 'media.channel.event');
  assert.ok(codes(validatePdp0SurfaceDenominator(missing.registry, missing.topology, missing.authority)).includes('CONSUMER_PDP0_CHANNEL_UNMAPPED'));
});

test('rejects a Recorder capability leaf treated as applicable when its P0 channel row says N/A', () => {
  const { registry, topology, authority } = cloneSources();
  const leaf = authority.capabilityLeafReview.ownerCapabilityLeafAdjudication.records.find((record) => record.capabilityRef === 'media.deliver.interactive-scene-bundle');
  leaf.channelApplicability.find((row) => row.channelRef === 'media.channel.embedded').disposition = 'OWNER_SELECTED_NOT_APPLICABLE_TO_THIS_LEAF';
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  assert.ok(result.findings.some((finding) => finding.code === 'CONSUMER_PDP0_CHANNEL_LEAF_MISMATCH' && finding.owner === 'media.surface.interactive-demo-player'));
});

test('requires all 462 exact leaf records and complete unique channel matrices', () => {
  const { registry, topology, authority } = cloneSources();
  authority.capabilityLeafReview.ownerCapabilityLeafAdjudication.records[0].channelApplicability.pop();
  const result = validatePdp0SurfaceDenominator(registry, topology, authority);
  assert.ok(codes(result).includes('PDP0_LEAF_CHANNEL_MATRIX'));
  assert.equal(result.stats.activeLogicalScopesResolved, 0);
});

test('rejects a changed exact scope count and an inherited physical leaf outside all inherited channels', () => {
  const countMutation = cloneSources();
  countMutation.authority.capabilityLeafReview.ownerCapabilityLeafAdjudication.records
    .find((record) => record.capabilityRef === 'media.artifact.inspect')
    .channelApplicability.find((row) => row.channelRef === 'media.channel.agent').disposition = 'OUTSIDE_SELECTED_ACTOR_SCOPE';
  const countResult = validatePdp0SurfaceDenominator(countMutation.registry, countMutation.topology, countMutation.authority);
  assert.ok(countResult.findings.some((finding) => finding.code === 'CONSUMER_PDP0_LEAF_COUNT' && finding.owner === 'media.surface.agent-tools'));

  const inheritedMutation = cloneSources();
  inheritedMutation.authority.applications.logicalConsumerPdp0Scope.records
    .find((record) => record.surfaceRef === 'media.surface.types-library').inheritedChannelRefs = ['media.channel.web'];
  const inheritedResult = validatePdp0SurfaceDenominator(inheritedMutation.registry, inheritedMutation.topology, inheritedMutation.authority);
  assert.ok(inheritedResult.findings.some((finding) => finding.code === 'INHERITED_SCOPE_CHANNEL_LEAF_MISMATCH' && finding.owner === 'media.surface.types-library'));
});
