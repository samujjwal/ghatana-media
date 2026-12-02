// Checks the Recorder/Studio DISCOVERY successor source identities and negative cases.
// This is a source-definition verifier, not a phase exit, runtime admission or certification.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseDocument } from 'yaml';

const defaultRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const paths = {
  registry: '.product-experience/surface-registry.yaml',
  topology: '.product-experience/surfaces/media-physical-topology.v1.json',
  requirements: '.product-experience/pdp-0-product-truth/requirements.yaml',
  leafReview: '.product-experience/pdp-0-product-truth/capability-leaf-review.yaml',
  campaignExtensions: '.product-experience/pdp-0-product-truth/campaign-extensions.yaml',
  applicationsChannels: '.product-experience/pdp-0-product-truth/applications-channels.yaml',
  actorCatalog: '.product-experience/pdp-0-product-truth/actors-responsibilities.yaml',
  capabilities: '.product-experience/pdp-0-product-truth/capabilities.yaml',
  p0: '.product-experience/pdp-0-product-truth/recorder-studio-extension.yaml',
  domain: '.product-experience/pdp-1-domain-data/domain-objects.yaml',
  p1: '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml',
  p1Operations: '.product-experience/pdp-1-domain-data/operations.yaml',
  p2: '.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml',
  journeyCatalog: '.product-experience/pdp-0-product-truth/journey-catalog.yaml',
  domainVersioning: '.product-experience/pdp-1-domain-data/versioning.yaml',
  interfaceGrammar: '.product-experience/pdp-2-design-interface-system/interface-grammar.yaml',
  editingGrammar: '.product-experience/pdp-2-design-interface-system/media-editing-grammar.yaml',
  componentContracts: '.product-experience/pdp-2-design-interface-system/component-contracts.yaml',
  templates: '.product-experience/pdp-2-design-interface-system/gui/templates/catalog.yaml',
  recipes: '.product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml',
  layouts: '.product-experience/pdp-2-design-interface-system/gui/layout.yaml',
};
const newSurfaceIds = [
  'media.surface.recorder-orchestrator',
  'media.surface.capture-adapters',
  'media.surface.production-studio',
  'media.surface.interactive-demo-player',
];
const stableCaseId = /^MEDIA-REC-P0-AC-\d{3}$/u;
const extract = (source, regex, group = 1) => [...source.matchAll(regex)].map(x => x[group]);
const sameSet = (left, right) =>
  left.length === right.length && new Set(left).size === left.length &&
  new Set(right).size === right.length && left.every(x => right.includes(x));
const yamlList = text => text.split(',').map(s => s.trim()).filter(Boolean);
const refPath = ref => String(ref).split('#', 1)[0];

export function verifyRecorderStudioDefinitions({root = defaultRoot, overrides = {}} = {}) {
  const errors = [];
  const fail = message => errors.push(message);
  const read = id => {
    const filename = paths[id];
    if (Object.prototype.hasOwnProperty.call(overrides, id)) return overrides[id];
    return fs.readFileSync(path.join(root, filename), 'utf8');
  };
  const original = Object.fromEntries(Object.keys(paths).map(k => [k, read(k)]));
  const parsedDocs = {};
  // Syntax and duplicate mapping keys are source-level errors, even when
  // count-based selectors coincidentally find every expected line.
  for (const id of ['registry', 'requirements', 'leafReview', 'campaignExtensions', 'applicationsChannels', 'actorCatalog', 'p0', 'journeyCatalog', 'domain', 'domainVersioning', 'p1', 'p1Operations', 'interfaceGrammar', 'editingGrammar', 'p2', 'templates', 'recipes', 'layouts']) {
    const document = parseDocument(original[id], {uniqueKeys:true, strict:true});
    parsedDocs[id] = document;
    for (const issue of document.errors) fail(id+': invalid or duplicate YAML mapping: '+issue.message);
  }
  if (errors.length) return {errors, stats: {sourceDocumentsValid:false}};
  let topology;
  try {
    topology = JSON.parse(original.topology);
  } catch (error) {
    return {errors: ['topology: invalid JSON: '+error.message], stats: {sourceDocumentsValid:false}};
  }
  const registry = original.registry;
  const registryIds = extract(registry, /^  - surfaceId: (\S+)/gm);
  const old = topology.recorderStudioConsumerSuccessor?.historicalConsumerIds ?? [];
  const added = topology.recorderStudioConsumerSuccessor?.addedLogicalConsumerSurfaceIds ?? [];
  const consumers = topology.consumerCrosswalk ?? [];
  const consumerIds = consumers.map(c => c.surfaceId);
  const physicals = topology.manifestCandidates ?? [];
  const physicalIds = physicals.map(c => c.surfaceId);
  const domains = extract(original.domain, /^\s+- id: (media\.domain\.\S+)/gm);
  const historicalPhysicalCount = topology.recorderStudioConsumerSuccessor?.historicalPhysicalCount;
  if (historicalPhysicalCount !== 26)
    fail('historical physical candidate denominator changed');
  if (!Number.isInteger(topology.activeManifestCandidateCount) ||
      physicals.length !== topology.activeManifestCandidateCount)
    fail('active physical candidate denominator differs from topology manifest');
  if (topology.compositions?.length !== 7) fail('historical composition denominator changed');
  if (old.length !== 17 || added.length !== 4 || topology.recorderStudioConsumerSuccessor?.historicalPhaseCells !== 200)
    fail('historical 50×4 PDP population not preserved');
  if (!sameSet(added, newSurfaceIds)) fail('four proposed recorder/studio logical surface identities drifted');
  if (consumers.length !== 21 || topology.recorderStudioConsumerSuccessor?.currentConsumerCount !== 21)
    fail('successor consumer denominator is not 21');
  if (topology.recorderStudioConsumerSuccessor?.successorProposedPhaseCells !== 216)
    fail('successor proposed PDP denominator is not 54×4=216');
  if (!sameSet(registryIds, consumerIds)) fail('surface-registry and consumer crosswalk identities mismatch');
  if (old.some(id => !consumerIds.includes(id)) || old.some(id => added.includes(id)))
    fail('historical consumer identities were dropped or reused');
  if (new Set(physicalIds).size !== physicalIds.length) fail('physical candidate identity duplicated');

  // The new surfaces are logical child contracts of canonical consumer surfaces.
  // The owning PDP-0 Product Truth states the intent; registry and physical
  // crosswalk must project its exact parent, rather than creating orphaned or
  // mutually contradictory surface trees.
  let productSurfaceSpecs = [], registrySurfaceSpecs = [];
  try {
    productSurfaceSpecs = parseDocument(original.p0, {uniqueKeys:true, strict:true}).toJS()?.surfaces ?? [];
    registrySurfaceSpecs = parseDocument(original.registry, {uniqueKeys:true, strict:true}).toJS()?.surfaces ?? [];
  } catch (error) {
    fail('Recorder Studio parent hierarchy cannot be read from valid YAML: '+error.message);
  }
  const actorDocument = parseDocument(original.actorCatalog, {uniqueKeys:true, strict:true}).toJS();
  const canonicalActorIds = new Set((actorDocument?.actors ?? []).map(x => x.id));
  const p0Document = parseDocument(original.p0, {uniqueKeys:true, strict:true}).toJS();
  const declaredActorIds = p0Document?.actors ?? [];
  if (canonicalActorIds.size < 8 || declaredActorIds.length < 1)
    fail('Recorder Studio requires a source-grounded set of canonical participant actors');
  for (const ref of declaredActorIds)
    if (!canonicalActorIds.has(ref)) fail('Recorder Studio declares an unknown canonical actor '+ref);
  const specs = new Map(productSurfaceSpecs.map(x => [x.id, x]));
  const registered = new Map(registrySurfaceSpecs.map(x => [x.surfaceId, x]));
  if (specs.size !== newSurfaceIds.length || productSurfaceSpecs.length !== newSurfaceIds.length)
    fail('PDP-0 must have exactly four distinct new logical surface definitions');
  for (const id of newSurfaceIds) {
    const sourceSurface = specs.get(id);
    const registeredSurface = registered.get(id);
    const consumer = consumers.find(x => x.surfaceId === id);
    const parentId = sourceSurface?.parent;
    if (!parentId || parentId === id || !old.includes(parentId)
      || !consumers.some(x => x.surfaceId === parentId))
      fail(id+': PDP-0 parent is not a retained canonical consumer surface');
    if (registeredSurface?.parentSurfaceId !== parentId)
      fail(id+': surface registry parent differs from PDP-0 parent');
    if (consumer?.parentSurfaceId !== parentId)
      fail(id+': physical consumer crosswalk parent differs from PDP-0 parent');
    if (registeredSurface?.surfaceType !== consumer?.consumerType)
      fail(id+': registry surface type differs from consumer crosswalk type');
    if (registeredSurface?.semanticStatus !== 'PROPOSED'
      || registeredSurface?.implementationStatus !== 'SOURCE_ONLY'
      || registeredSurface?.qualificationStatus !== 'PENDING')
      fail(id+': successor consumer must remain explicitly source-only and unqualified');
    if (sourceSurface?.interfaceRequired !== true)
      fail(id+': PDP-0 must declare applicable interface design even for headless surfaces');
  }

  // Every new consumer is a declared logical contract/host-dependent boundary,
  // never a disguised deployed recorder or invented physical package.
  for (const id of newSurfaceIds) {
    const c = consumers.find(x => x.surfaceId === id);
    if (!c || !['HOST_DEPENDENT', 'CONTRACT_ONLY'].includes(c.bindingState)
        || c.physicalRefs?.length === 0 || !c.statusReason?.length
        || !c.sourceContracts?.length) {
      fail(id + ': missing explicit proposed host-only admission/contract record');
    }
    for (const ref of c?.physicalRefs ?? []) {
      if (!physicalIds.includes(ref)) fail(id + ': ungrounded physical host '+ref);
    }
    for (const ref of c?.sourceContracts ?? []) {
      if (!fs.existsSync(path.join(root, refPath(ref)))) fail(id + ': missing source '+ref);
    }
  }
  for (const p of physicals) {
    const inverse = consumers.filter(c => c.physicalRefs?.includes(p.surfaceId)).map(c => c.surfaceId).sort();
    if (!sameSet(inverse, p.consumerSurfaceRefs ?? []))
      fail(p.surfaceId + ': physical-to-consumer reverse refs not reconciled');
  }

  const p0 = original.p0, p1 = original.p1, p2 = original.p2;
  const requirementsDocument = parsedDocs.requirements.toJS();
  const requirementLeaves = new Map((requirementsDocument?.requirements ?? [])
    .map(r => [r.id, new Set(r.capabilityIds ?? [])]));
  const allCapIds = extract(original.capabilities.slice(original.capabilities.indexOf('\ncapabilities:\n')), /^  - id: (media\.[^\s]+)$/gm);
  const canonCaps = new Set(allCapIds);
  const canonicalRequirementRows = requirementsDocument?.requirements ?? [];
  const canonicalRequirementIds = canonicalRequirementRows.map(requirement => requirement?.id);
  const canonReqIds = new Set(canonicalRequirementIds);
  const leafReviewDocument = parsedDocs.leafReview.toJS();
  const campaignExtensionDocument = parsedDocs.campaignExtensions.toJS();
  const currentDefinitionPopulation = campaignExtensionDocument?.currentDefinitionPopulation ?? {};
  const ownerAdjudicationRows = leafReviewDocument?.ownerCapabilityLeafAdjudication?.records ?? [];
  const ownerAdjudicationIds = ownerAdjudicationRows.map(row => row.capabilityRef);
  const ownerAdjudicationSet = new Set(ownerAdjudicationIds);
  const definitionExtensionRows = currentDefinitionPopulation.records ?? [];
  const definitionExtensionIds = definitionExtensionRows.map(row => row.capabilityId);
  const definitionExtensionSet = new Set(definitionExtensionIds);
  const sourceSuccessorPopulation = currentDefinitionPopulation.pdp0SourceSuccessors ?? {};
  const sourceSuccessorRows = sourceSuccessorPopulation.records ?? [];
  const sourceSuccessorIds = sourceSuccessorRows.map(row => row.capabilityId);
  const sourceSuccessorSet = new Set(sourceSuccessorIds);
  const currentCapabilityIds = new Set(allCapIds);
  const joinedCapabilityIds = new Set([...ownerAdjudicationSet, ...definitionExtensionSet]);
  const aggregateCapabilityIds = new Set([...joinedCapabilityIds, ...sourceSuccessorSet]);
  if (allCapIds.length !== 470 || canonCaps.size !== 470
      || currentDefinitionPopulation.aggregateCurrentCapabilityDefinitionsIncludingSourceSuccessors !== 470
      || sourceSuccessorPopulation.aggregateCapabilityDefinitionCount !== 470) {
    fail('aggregate P0 capability definition denominator including the separate PXD-283 source successor must be 470');
  }
  if (ownerAdjudicationRows.length !== 462 || ownerAdjudicationSet.size !== 462
      || leafReviewDocument?.ownerCapabilityLeafAdjudication?.exactLeafCount !== 462
      || leafReviewDocument?.ownerCapabilityLeafAdjudication?.uniqueLeafCount !== 462) {
    fail('owner-adjudicated capability denominator must remain 462');
  }
  if (definitionExtensionRows.length !== 7 || definitionExtensionSet.size !== 7
      || currentDefinitionPopulation.historicalCapabilityLeavesPreserved !== 462
      || currentDefinitionPopulation.currentCapabilityDefinitions !== 469
      || currentDefinitionPopulation.definitionExtensionCapabilityLeaves !== 7
      || currentDefinitionPopulation.ownerAdjudications !== 462
      || currentDefinitionPopulation.ownerApproval !== 'NOT_CLAIMED'
      || currentDefinitionPopulation.independentAcceptance !== 'NOT_CLAIMED'
      || [...definitionExtensionSet].some(id => ownerAdjudicationSet.has(id))
      || joinedCapabilityIds.size !== 469
      || [...joinedCapabilityIds].some(id => !currentCapabilityIds.has(id))) {
    fail('PXD-226 capability population must partition into 462 owner-adjudicated leaves and seven separately recorded definition extensions');
  }
  const expectedPxd283Successor = 'media.job.reconcile-outcome';
  if (sourceSuccessorRows.length !== 1 || sourceSuccessorSet.size !== 1
      || sourceSuccessorIds[0] !== expectedPxd283Successor
      || sourceSuccessorPopulation.sourceDecisionRef !== '.product-experience/decision-log.md#PXD-283'
      || sourceSuccessorPopulation.historicalOwnerAdjudicationDenominator !== 462
      || sourceSuccessorPopulation.successorCapabilityCount !== 1
      || sourceSuccessorPopulation.aggregateCurrentCapabilityCount !== 464
      || sourceSuccessorPopulation.ownerApproval !== 'NOT_CLAIMED'
      || sourceSuccessorPopulation.independentAcceptance !== 'NOT_CLAIMED'
      || sourceSuccessorPopulation.runtimeAdmission !== 'NOT_ADMITTED'
      || sourceSuccessorRows[0]?.capabilityRef !== '.product-experience/pdp-0-product-truth/capabilities.yaml#capabilities/@id=media.job.reconcile-outcome'
      || sourceSuccessorRows[0]?.decisionRef !== '.product-experience/decision-log.md#PXD-283'
      || [...sourceSuccessorSet].some(id => ownerAdjudicationSet.has(id) || definitionExtensionSet.has(id))
      || aggregateCapabilityIds.size !== 470
      || [...currentCapabilityIds].some(id => !aggregateCapabilityIds.has(id))
      || [...aggregateCapabilityIds].some(id => !currentCapabilityIds.has(id))) {
    fail('P0 capability catalog must add exactly one separate PXD-283 PDP-0 source successor to the unchanged 462+7 population');
  }
  if (canonicalRequirementRows.length !== 38 || canonReqIds.size !== 38 ||
      canonicalRequirementIds.some(id => typeof id !== 'string' || !/^MEDIA-REQ-CAP-[A-Z-]+$/u.test(id)))
    fail('current requirement family denominator must be 38');
  const recorderStudioProfile = requirementsDocument?.recorderStudioProfile;
  if (!recorderStudioProfile) return { errors: [...errors, 'canonical Recorder Studio requirements profile is missing'], stats: {} };
  const clauses = recorderStudioProfile.acceptanceClauses ?? [];
  const caseIds = [], positiveAndDenied = [];
  const caseDetails = new Map();
  for (const clause of clauses) {
    const id = clause?.id;
    caseIds.push(id);
    const parent = clause?.parentRequirementId;
    const cap = clause?.capabilityLeafId;
    const surface = clause?.surfaceId;
    if (!canonReqIds.has(parent)) fail(id+': missing canonical parent requirement '+parent);
    if (!canonCaps.has(cap)) fail(id+': missing canonical capability leaf '+cap);
    if (!requirementLeaves.get(parent)?.has(cap))
      fail(id+': canonical parent requirement does not own capability leaf '+cap);
    if (!newSurfaceIds.includes(surface)) fail(id+': missing intended owner surface');
    if (['given', 'when', 'then', 'rejection'].some(field =>
      typeof clause?.[field] !== 'string' || clause[field].trim().length === 0))
      fail(id+': complete given/when/then/negative scenario is required');
    positiveAndDenied.push(id);
    caseDetails.set(id, {cap, surface, group: clause?.group});
  }
  if (caseIds.length !== 84 || new Set(caseIds).size !== 84 || caseIds.some(id => !stableCaseId.test(id)))
    fail('exactly 84 stable unique canonical Recorder Studio acceptance cases required');
  const requiredCaseCount = Number(recorderStudioProfile.requiredClauseCount);
  const p0CaseCount = Number(p0.match(/^  scopedProfileCaseCount: (\d+)$/m)?.[1]);
  if (requiredCaseCount !== 84 || p0CaseCount !== 84 || requiredCaseCount !== caseIds.length)
    fail('Recorder Studio requirement and PDP-0 scoped case counts must agree at exactly 84');
  if (!sameSet(caseIds, Array.from({length:84}, (_, i) => 'MEDIA-REC-P0-AC-'+String(i+1).padStart(3,'0'))))
    fail('Recorder Studio canonical acceptance case IDs must be contiguous and lossless');
  const historicalReqCount = Number(recorderStudioProfile.historicalFamilyRequirementsPreserved);
  const historicalCapCount = Number(recorderStudioProfile.historicalCapabilityLeavesPreserved);
  if (historicalReqCount !== canonReqIds.size || historicalCapCount !== ownerAdjudicationSet.size)
    fail('Recorder Studio profile must retain the 38 requirement families and 462 owner-adjudicated capability leaves');

  const capGroupRecords = [...p0.matchAll(/^  (REC-C\d{2}): \[([^\]]+)\]$/gm)];
  const capGroupCapabilities = new Map(capGroupRecords.map(m => [m[1], new Set(yamlList(m[2]))]));
  const p0BindingChunks = extract(p0, /^  REC-C\d{2}: \[([^\]]+)\]/gm);
  if (p0BindingChunks.length !== 8) fail('all eight previous Recorder Studio P0 capability groups must be present');
  for (const refs of p0BindingChunks) for (const cap of yamlList(refs))
    if (!canonCaps.has(cap)) fail('P0 Recorder Studio proposal has unbound capability '+cap);
  const p0SourceCases = extract(p0, /^    acceptanceCaseRefs: \[([^\]]+)\]/gm).flatMap(yamlList);
  if (!sameSet(p0SourceCases, caseIds)) fail('P0 feature profiles must exactly cover 84 canonical acceptance cases once');
  const p0FeatureIds = extract(p0, /^  - id: (media\.recorder\.profile\.[^\s]+)/gm);
  if (p0FeatureIds.length !== 16 || new Set(p0FeatureIds).size !== 16)
    fail('P0 sixteen profile areas must each have unique source identity');

  // A valid global acceptance-case set is insufficient: every case must belong
  // to the exact capability group AND owning consumer surface of its feature.
  // Otherwise a case may silently move between features without changing any
  // structural denominator or breaking the previous coverage check.
  const featureSection = p0.split('\nfeatureProfiles:\n')[1]?.split('\ncrossCuttingPolicies:\n')[0] ?? '';
  const featureChunks = featureSection.split(/^  - id: (media\.recorder\.profile\.[^\s]+)\s*$/gm);
  const locallyBoundCaseIds = [];
  const locallyBoundActorRefs = [];
  for (let i = 1; i + 1 < featureChunks.length; i += 2) {
    const featureId = featureChunks[i], body = featureChunks[i + 1];
    const group = body.match(/^    ownerCapabilityGroup: (\S+)/m)?.[1];
    const surface = body.match(/^    ownerSurface: (\S+)/m)?.[1];
    const caseRefs = yamlList(body.match(/^    acceptanceCaseRefs: \[([^\]]+)\]/m)?.[1] ?? '');
    const participantActors = yamlList(body.match(/^    participantActorRefs: \[([^\]]+)\]/m)?.[1] ?? '');
    if (participantActors.length === 0 || new Set(participantActors).size !== participantActors.length)
      fail(featureId+': unique canonical participant actor references are required');
    for (const ref of participantActors) {
      locallyBoundActorRefs.push(ref);
      if (!canonicalActorIds.has(ref) || !declaredActorIds.includes(ref))
        fail(featureId+': unknown or unscoped canonical participant actor '+ref);
    }
    if (!capGroupCapabilities.has(group)) fail(featureId+': unrecognized owner capability group '+group);
    if (!newSurfaceIds.includes(surface)) fail(featureId+': unrecognized owner surface '+surface);
    if (!caseRefs.length) fail(featureId+': missing local acceptance cases');
    for (const caseId of caseRefs) {
      locallyBoundCaseIds.push(caseId);
      const detail = caseDetails.get(caseId);
      if (!detail) {
        fail(featureId+': unknown acceptance case '+caseId);
        continue;
      }
      if (detail.surface !== surface)
        fail(featureId+': '+caseId+' case surface differs from feature owner surface');
      if (!capGroupCapabilities.get(group)?.has(detail.cap))
        fail(featureId+': '+caseId+' capability leaf not bound by feature capability group '+group);
    }
  }
  if (!sameSet([...new Set(locallyBoundActorRefs)], declaredActorIds))
    fail('PDP-0 participant actor aggregate differs from feature-level actor references');
  if (!p0.includes('actorBindingRule:') || !p0.includes('interactiveAudienceRule:'))
    fail('actor participants may not imply grants, domain effects, publication or viewer authority');
  if (!sameSet(locallyBoundCaseIds, caseIds))
    fail('P0 feature-local acceptance cases must exactly cover canonical cases once');
  if (featureChunks.length !== 1 + 2 * p0FeatureIds.length)
    fail('P0 feature section parser did not account for every feature identity');
  if (!p0.includes('negativeApplicability:') || !p0.includes('noFakeUserInterfaceForApiCli'))
    fail('P0 unsupported/non-GUI and fail-closed applicability missing');

  // Reuse exact Media domain identities; no second job store or conflated run/attempt.
  for (const name of ['media.domain.project-revision','media.domain.processing-job',
      'media.domain.job-attempt','media.domain.media-run','media.domain.artifact-version',
      'media.domain.timeline','media.domain.render-outcome']) {
    if (!domains.includes(name) || !p1.includes(name)) fail('PDP1 Recorder Studio misses existing canonical domain '+name);
  }
  if (p1.includes('extends: media.domain.media-job') || p1.includes('identity: [tenantId, jobId, attemptId]'))
    fail('PDP1 incorrectly merges Media job and attempt identity');
  const manualKinds = yamlList(p1.match(/^    operationKinds: \[([^\]]+)\]/m)?.[1] ?? '');
  const parityKinds = extract(p2, /^  - kind: ([a-z][a-z0-9-]+)$/gm);
  const declaredManualParityCount = Number(p2.match(/^  canonicalOperationCount: (\d+)$/m)?.[1]);
  if (declaredManualParityCount !== manualKinds.length)
    fail('PDP-2 manual operation parity denominator differs from owning PDP-1 discriminants');
  if (manualKinds.length !== 52 || !sameSet(manualKinds, parityKinds))
    fail('all 52 versioned PDP1 edit discriminants need exactly one PDP2 GUI/keyboard/CLI parity record');
  const p1ProposedOperations = extract(p1, /^    - id: (media\.recorder\.operation\.\S+)$/gm);
  if (p1ProposedOperations.length !== 15 || new Set(p1ProposedOperations).size !== 15)
    fail('PDP1 15 typed proposal operation contracts missing/duplicate');
  // Check semantic ownership rather than accepting a green count for 84
  // source cases and 52 edit kinds that might be incorrectly cross-bound.
  const domainObjectsDoc = parsedDocs.domain.toJS();
  const p1Doc = parsedDocs.p1.toJS(), p1OperationsDoc = parsedDocs.p1Operations.toJS(), p2Doc = parsedDocs.p2.toJS();
  const ownedOperations = p1Doc.canonicalOperationProposals?.records ?? [];
  const recorderRenderBinding = p1Doc.objects?.find(row => row?.id === 'media.recorder.production-run')?.finalRenderPlanBinding;
  const durableJobSnapshot = recorderRenderBinding?.durableJobSnapshot;
  const confirmationReceipt = durableJobSnapshot?.hostObservedConfirmationReceipt;
  const expectedConfirmationReceiptFields = [
    'actorPrincipalId', 'requestId', 'operationRef', 'operationVersion', 'planIdentity', 'planVersion',
    'immutableInputFingerprint', 'effectDigest', 'observedAt',
  ];
  const expectedEffectDigestMaterial = [
    'trustedContext.tenantId', 'authenticated-trustedContext.principalId', 'requestId',
    'operationRef', 'operationVersion', 'planIdentity', 'planVersion', 'immutableInputFingerprint',
  ];
  if (!durableJobSnapshot?.fields?.includes('hostObservedConfirmationReceipt')
      || confirmationReceipt?.schemaId !== 'media.operation.action.submit-render.confirmation-receipt.v1'
      || !confirmationReceipt.confirmationAction?.includes('submit-render-request-itself')
      || !confirmationReceipt.confirmationAction?.includes('explicitConfirmation.confirmed-is-true')
      || !confirmationReceipt.intentOnly?.includes('does-not-establish-actor-authority')
      || confirmationReceipt.mutability !== 'immutable-after-persistence-in-the-acceptedRequestSnapshot'
      || !sameSet(confirmationReceipt.untrustedCallerFields ?? [], ['timestamp', 'principalId', 'explicitConfirmation.effectDigest'])
      || !sameSet(confirmationReceipt.fields ?? [], expectedConfirmationReceiptFields)
      || confirmationReceipt.actorPrincipalId !== 'authenticated-trustedContext.principalId; caller-supplied-principal-is-ignored'
      || confirmationReceipt.operationIdentity?.[0] !== 'media.operation.action.submit-render'
      || confirmationReceipt.operationIdentity?.[1] !== 1
      || !confirmationReceipt.immutableInputFingerprint?.algorithm?.includes('MediaJobRequestFingerprint.canonicalJson')
      || !confirmationReceipt.immutableInputFingerprint?.material?.includes('exclude-the-entire-explicitConfirmation-object')
      || !confirmationReceipt.effectDigest?.algorithm?.includes('MediaJobRequestFingerprint.canonicalJson')
      || !sameSet(confirmationReceipt.effectDigest?.material ?? [], expectedEffectDigestMaterial)
      || !confirmationReceipt.effectDigest?.callerValue?.includes('must-match-or-be-denied')
      || !confirmationReceipt.observedAt?.includes('host-clock-time')
      || !confirmationReceipt.persistence?.includes('inside-the-existing-media.operation.job.submit.v1-acceptedRequestSnapshot')
      || !confirmationReceipt.persistence?.includes('no-new-store')
      || !confirmationReceipt.authorityBoundary?.includes('not-a-human-signature-legal-approval-or-source-rights-approval'))
    fail('PXD-288 requires a host-observed, exact-effect confirmation receipt in the existing acceptedRequestSnapshot');
  const planIdentity = recorderRenderBinding?.exactTargetIdentity;
  const sourceSnapshot = recorderRenderBinding?.sourceSnapshot;
  const renderProfileVersion = recorderRenderBinding?.renderProfileVersion;
  const resolvedPlanBinding = domainObjectsDoc.objects?.find(row => row?.id === 'media.domain.resolved-plan')?.recorderFinalRenderBinding;
  const projectBackedTimelinePlan = resolvedPlanBinding?.projectBackedTimelinePlan;
  const devRenderProfile = p1Doc.derivedValueObjects?.find(row => row?.id === 'media.recorder.value.render-profile.v1')?.devOnlyCandidate;
  const artifactRegistrationPolicy = devRenderProfile?.output?.artifactRegistrationPolicy;
  const pxd288SubmitRender = p1OperationsDoc.ownerDefinedOperationContracts?.records
    ?.find(row => row?.id === 'media.operation.action.submit-render');
  const recorderResultSpecialization = pxd288SubmitRender?.recorderOutputResultSpecialization;
  const inspectJobResult = p1OperationsDoc.individualOperationContracts?.records
    ?.find(row => row?.id === 'media.operation-slice.inspect-job')?.ownerWireSchema?.resultSchema;
  const inspectJobResultUnion = inspectJobResult?.oneOf?.[0]?.properties?.job?.properties?.result?.oneOf ?? [];
  const publishedRecorderResultVariant = inspectJobResultUnion
    .find(variant => variant?.properties?.recorderRenderResult);
  const publishedRecorderResult = publishedRecorderResultVariant?.properties?.recorderRenderResult;
  const companionArtifactsSchema = publishedRecorderResult?.properties?.companionArtifacts;
  const p2PipeInteraction = p2Doc.pdp0AcceptanceCaseProjection?.groups
    ?.find(row => row?.id === 'media.recorder.p2.group.pipe.v1')?.finalRenderInteraction;
  if (recorderRenderBinding?.canonicalPlanRef !== 'media.domain.resolved-plan'
      || JSON.stringify(planIdentity?.identityTuple) !== JSON.stringify(['trustedContext.tenantId', 'planId'])
      || JSON.stringify(planIdentity?.exactVersionTuple) !== JSON.stringify(['planId', 'fingerprint'])
      || !planIdentity?.equality?.includes('exactVersionTuple.planId-must-equal-identityTuple.planId')
      || !resolvedPlanBinding?.exactPlanIdentity?.issuance?.includes('canonical-resolved-plan-owner-issues-planId-and-recomputes')
      || !resolvedPlanBinding?.exactPlanIdentity?.issuer?.includes('existing-exact-media.domain.project-revision-owner')
      || !sameSet(resolvedPlanBinding?.exactPlanIdentity?.canonicalPlanMaterial ?? [], [
        'schemaVersion', 'trustedContext.tenantId', 'exactProjectRevisionRef', 'exactTimelineSnapshotIdentity',
        'canonicalTimelineGraphWithRoleMappingAndExactRationalTimes', 'orderedFullArtifactVersionRefs',
        'persistedMediaRunRefs', 'renderProfileIdentityAndConfigurationDigest', 'outputSlotAndPolicy',
      ])
      || !resolvedPlanBinding?.exactPlanIdentity?.planIdAlgorithm?.includes('first-24-bytes-of-SHA-256')
      || !resolvedPlanBinding?.exactPlanIdentity?.fingerprintAlgorithm?.includes('full-256-bit-fingerprint-separately')
      || !resolvedPlanBinding?.exactPlanIdentity?.callerSelectorRule?.includes('untrusted-selectors-only')
      || !resolvedPlanBinding?.exactPlanIdentity?.collisionRule?.includes('different-full-fingerprint-is-a-conflict')
      || !resolvedPlanBinding?.exactPlanIdentity?.storageRule?.includes('no-separate-plan-store-or-resolver-API')
      || resolvedPlanBinding?.sourceSnapshot?.projectBacked !== true
      || !resolvedPlanBinding?.sourceSnapshot?.orderedArtifactVersionRefs?.includes('complete-host-resolved-plan-source-manifest')
      || !resolvedPlanBinding?.sourceSnapshot?.orderedArtifactVersionRefs?.includes('projectSource.orderedArtifactVersionRefs-are-only-the-timeline-derived-subset')
      || !sameSet(resolvedPlanBinding?.nonClaims ?? [], [
        'timeline-derived-project-source-refs-alone-do-not-establish-a-complete-plan-source-manifest',
        'this-binding-does-not-create-scene-runs; timeline-only-final-renders-carry-an-empty-sceneRunRefs-list',
      ])
      || resolvedPlanBinding?.renderProfileVersion?.ownerRef !== '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1'
      || resolvedPlanBinding?.explicitConfirmation?.source !== 'authorized-host-action'
      || !resolvedPlanBinding?.explicitConfirmation?.binds?.includes('trustedContext.principalId')
      || !resolvedPlanBinding?.explicitConfirmation?.callerConfirmation?.includes('never-establishes-actor-authority')
      || projectBackedTimelinePlan?.identityTuple?.length !== 5
      || projectBackedTimelinePlan?.graphRef !== 'exact-TimelineSnapshot.graph'
      || !projectBackedTimelinePlan?.ordering?.includes('preserve-scenes-by-order')
      || !projectBackedTimelinePlan?.ordering?.includes('storyStart-then-clipId')
      || !projectBackedTimelinePlan?.rationalTime?.includes('no-float-rounding-rescaling-or-clock-conversion')
      || JSON.stringify(projectBackedTimelinePlan?.clipRoleMapping) !== JSON.stringify({
        VIDEO: 'capture-source-version',
        AUDIO: 'narration-source-version',
        CAPTION: 'caption-source-version',
        OVERLAY: 'require-track.semanticRole=CREDIT-for-this-profile; all-other-overlay-role-semantics-remain-undefined',
      })
      || JSON.stringify(projectBackedTimelinePlan?.sceneRunRefs?.timelineOnly) !== JSON.stringify([])
      || !projectBackedTimelinePlan?.sceneRunRefs?.persistedRuns?.includes('exact-existing-media.domain.media-run-owner-refs-only')
      || !projectBackedTimelinePlan?.sceneRunRefs?.persistedRuns?.includes('never-synthesize-a-run-or-scene-run-ref')
      || projectBackedTimelinePlan?.creditSlate?.track !== 'exactly-one-OVERLAY-track-with-semanticRole-CREDIT'
      || projectBackedTimelinePlan?.creditSlate?.clip !== 'exactly-one-clip-on-that-track-with-one-exact-same-tenant-artifactVersionRef'
      || !projectBackedTimelinePlan?.creditSlate?.interval?.includes('exact-rational-five-seconds')
      || !projectBackedTimelinePlan?.creditSlate?.presentation?.includes('one-full-frame-final-credit-slate')
      || !projectBackedTimelinePlan?.creditSlate?.finalPlanDuration?.includes('exact-STORY-end-of-the-VIDEO-sequence')
      || !projectBackedTimelinePlan?.creditSlate?.minimumDuration?.includes('at-least-exactly-five-STORY-seconds')
      || !projectBackedTimelinePlan?.creditSlate?.unsupported?.includes('may-not-extend-it')
      || !projectBackedTimelinePlan?.frameMapping?.includes('exact-integer-frame')
      || !projectBackedTimelinePlan?.unsupported?.includes('do-not-infer-transition-or-mix-policy')
      || !sameSet(recorderRenderBinding?.binds ?? [], [
        'ordered-scene-run-refs', 'exact-capture-narration-caption-and-credit-version-refs',
        'rational-clock-and-timebase', 'duration', 'output-policy', 'render-profile-ref-and-version',
      ])
      || !sourceSnapshot?.owner?.includes('media.domain.resolved-plan')
      || !sameSet(sourceSnapshot?.fields ?? [], [
        'snapshotId', 'orderedArtifactVersionRefs', 'snapshotDigest', 'projectBacked', 'projectRevisionRef-when-project-backed',
      ])
      || !sourceSnapshot?.digest?.includes('sha256-of-canonical-json-v1')
      || !sourceSnapshot?.canonicalization?.includes('lexicographically sorted object keys')
      || !sourceSnapshot?.canonicalization?.includes('exact array order preserved')
      || !sourceSnapshot?.projectRevisionRefResolution?.includes('resolve-exact-tenant-project-revision')
      || sourceSnapshot?.projectBackedRecorderManifestRef !== '.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.resolved-plan/recorderFinalRenderBinding/projectBackedTimelinePlan'
      || !sourceSnapshot?.projectBackedManifestOrder?.includes('VIDEO-AUDIO-CAPTION-and-CREDIT')
      || !sourceSnapshot?.projectBackedManifestOrder?.includes('preserve-repeated-occurrences')
      || !renderProfileVersion?.owner?.includes('media.recorder.value.render-profile.v1')
      || JSON.stringify(renderProfileVersion?.identityTuple) !== JSON.stringify([
        'trustedContext.tenantId', 'projectId', 'revisionId', 'profileId', 'profileVersion',
      ])
      || renderProfileVersion?.devOnlyCandidateProfileId !== 'media.recorder.profile.dev-final-mp4-h264-aac-cfr30'
      || renderProfileVersion?.devOnlyCandidateProfileVersion !== '1'
      || !renderProfileVersion?.issuance?.includes('no-separate-profile-store-or-mutable-latest-pointer')
      || renderProfileVersion?.configurationDigestCanonicalizationRef !== '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1/devOnlyCandidate/canonicalVersionAndConfigurationDigest'
      || !renderProfileVersion?.configurationDigest?.includes('sha256-of-canonical-json-v1')
      || !renderProfileVersion?.callerDigest?.includes('untrusted-until-recomputed-by-the-profile-owner')
      || renderProfileVersion?.devOnlyCandidateRef !== '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1/devOnlyCandidate'
      || devRenderProfile?.profileId !== 'media.recorder.profile.dev-final-mp4-h264-aac-cfr30'
      || devRenderProfile?.profileVersion !== '1'
      || devRenderProfile?.scope !== 'DEV_ONLY'
      || devRenderProfile?.configuration?.containerProfileRef !== 'MP4-faststart'
      || JSON.stringify(devRenderProfile?.configuration?.frameRateRational) !== JSON.stringify({numerator:30,denominator:1})
      || devRenderProfile?.configuration?.frameRateModeRef !== 'CFR'
      || !devRenderProfile?.configuration?.codecProfileRef?.includes('H.264-libx264')
      || !devRenderProfile?.configuration?.codecProfileRef?.includes('AAC-128-kbps')
      || !devRenderProfile?.configuration?.captionTreatmentRef?.includes('mux-MP4-mov_text-subtitle-track')
      || !devRenderProfile?.configuration?.captionTreatmentRef?.includes('exactly-one-durable-WebVTT-companion-only-when-CAPTION-sources-are-present')
      || devRenderProfile?.configuration?.maxOutputBytes !== 2147483648
      || devRenderProfile?.output?.requiredOutputSlotCount !== 1
      || !devRenderProfile?.output?.companionArtifacts?.includes('exactly-one-caption-WebVTT-companion-iff-sourceSnapshot-contains-CAPTION-source-versions')
      || devRenderProfile?.output?.partialSuccessAllowed !== false
      || !devRenderProfile?.canonicalVersionAndConfigurationDigest?.canonicalization?.includes('canonical-json-v1')
      || !devRenderProfile?.canonicalVersionAndConfigurationDigest?.payload?.includes('every-declared-configuration-output-and-resource-budget-field')
      || !devRenderProfile?.canonicalVersionAndConfigurationDigest?.callerDigest?.includes('recomputed')
      || devRenderProfile?.qualification?.codec !== 'NOT_ESTABLISHED'
      || devRenderProfile?.qualification?.license !== 'NOT_ASSERTED'
      || devRenderProfile?.qualification?.production !== 'NOT_ADMITTED'
      || p2PipeInteraction?.projectBackedTimelinePlanRef !== '.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.resolved-plan/recorderFinalRenderBinding/projectBackedTimelinePlan'
      || !p2PipeInteraction?.renderProfile?.includes('selected-development-candidate=.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1/devOnlyCandidate')
      || !p2PipeInteraction?.renderProfileDisclosure?.includes('codec-license-and-production-qualification-are-NOT_ASSERTED')
      || !p2PipeInteraction?.creditSlatePrecondition?.includes('semanticRole=CREDIT')
      || !p2PipeInteraction?.terminalResultBinding?.publishedPredicate?.includes('exactly one required playable outputVersionRef')
      || !p2PipeInteraction?.terminalResultBinding?.publishedPredicate?.includes('required CAPTION_WEBVTT_SIDECAR iff the immutable host-derived snapshot requires it')
      || !p2PipeInteraction?.terminalResultBinding?.publishedPredicate?.includes('companion artifacts never increase playable-slot count')
      || !p2PipeInteraction?.terminalOutput?.includes('conditional-caption-sidecar-is-a-registered-companion-not-a-slot')
      || p2PipeInteraction?.terminalResultBinding?.companionRequirementRef !== '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#objects/@id=media.recorder.production-run/finalRenderPlanBinding/durableJobSnapshot/requiredCompanionArtifacts'
      || p2PipeInteraction?.terminalResultBinding?.companionResultRef !== '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/recorderOutputResultSpecialization/companionArtifacts'
      || !p2PipeInteraction?.typedInputsBinding?.includes('exact-ordered-media.domain.artifact-version-identities-equal-sourceSnapshot.artifactVersionRefs')
      || !durableJobSnapshot?.inputEquality?.includes('outer-media.operation.job.submit.v1.typedInputs-equals-the-exact-ordered-media.domain.artifact-version-identities')
      || !durableJobSnapshot?.inputEquality?.includes('acceptedRequestSnapshot.typedInputs-and-sourceSnapshot.artifactVersionRefs-must-remain-identical')
      || !durableJobSnapshot?.inputEquality?.includes('identical-in-length-identity-and-order')
      || durableJobSnapshot?.storageOwner !== 'media.domain.processing-job'
      || !durableJobSnapshot?.persistence?.includes('existing-media.operation.job.submit.v1-acceptedRequestSnapshot')
      || !sameSet(durableJobSnapshot?.fields ?? [], [
        'requestId', 'requestFingerprint', 'targetOperationRef', 'targetOperationVersion', 'resolvedPlanRef',
        'resolvedPlanVersion', 'sourceSnapshot', 'requiredCompanionArtifacts', 'explicitConfirmation', 'hostObservedConfirmationReceipt',
        'renderProfileRef', 'renderProfileVersion', 'typedInputs', 'resolvedPurposeAndRightsDecisionRefs',
      ])
      || durableJobSnapshot?.requiredCompanionArtifacts?.persistence !== 'immutable-host-derived-field-inside-the-existing-acceptedRequestSnapshot; never-a-caller-request-field-or-worker-assertion'
      || !durableJobSnapshot?.requiredCompanionArtifacts?.derivation?.includes('iff-one-or-more-CAPTION-source-clip-occurrences-exist')
      || !durableJobSnapshot?.requiredCompanionArtifacts?.commitRule?.includes('without-project-re-resolution')
      || !durableJobSnapshot?.requiredCompanionArtifacts?.fingerprintBinding?.includes('included-in-the-host-computed-immutableInputFingerprint')
      || recorderRenderBinding?.requiredOutputSlots !== 'exactly-one-final-playable-recording'
      || recorderRenderBinding?.companionArtifactPolicy?.outputVersionRefs !== 'contains-only-the-one-playable-MP4-artifact-version; companion-is-exposed-only-through-the-typed-recorder-result'
      || recorderRenderBinding?.companionArtifactPolicy?.captionWebVttSidecar !== 'exactly-one-durable-companion-when-the-exact-resolved-plan-has-one-or-more-CAPTION-source-versions; none-when-it-has-no-CAPTION-sources'
      || recorderRenderBinding?.partialSuccessAllowed !== false
      || recorderRenderBinding?.immutablePerJob !== true)
    fail('PXD-288 requires the exact owner-resolved plan, ordered source manifest and immutable profile versions in the existing job snapshot');
  if (devRenderProfile?.configuration?.durationPolicyRef === undefined
      || !devRenderProfile.configuration.durationPolicyRef.includes('exact-STORY-end-of-the-VIDEO-sequence')
      || !devRenderProfile.configuration.durationPolicyRef.includes('CREDIT-slate-occupies-only-the-final-five-seconds-and-does-not-extend-duration')) {
    fail('PXD-288 development profile duration must end with the VIDEO sequence while CREDIT stays within its final five seconds');
  }
  if (artifactRegistrationPolicy?.appliesTo !== 'single-required-playable-output-and-any-required-caption-WebVTT-companion'
      || artifactRegistrationPolicy?.classification?.source !== 'host-resolved-exact-sourceSnapshot.artifactVersionRefs-and-their-persisted-artifact-classifications'
      || artifactRegistrationPolicy?.classification?.sourceRefs !== 'every-exact-source-version-including-caption-and-credit-sources; preserve-snapshot-order-and-repeated-occurrences'
      || !artifactRegistrationPolicy?.classification?.rule?.includes('maximum-of-INTERNAL-and-every-exact-source-artifact-classification')
      || JSON.stringify(artifactRegistrationPolicy?.classification?.classOrder) !== JSON.stringify([
        'PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED',
      ])
      || artifactRegistrationPolicy?.classification?.publicRule !== 'PUBLIC-source-classification-is-below-the-INTERNAL-floor'
      || artifactRegistrationPolicy?.classification?.unknownOrMissing !== 'reject'
      || artifactRegistrationPolicy?.classification?.callerClassification !== 'never-authoritative; any-caller-value-must-equal-the-host-derived-classification-or-be-denied'
      || artifactRegistrationPolicy?.expiresAt?.anchor !== 'host-output-registration-time'
      || !artifactRegistrationPolicy?.expiresAt?.rule?.includes('minimum-of-registration-time-plus-30-days')
      || !artifactRegistrationPolicy?.expiresAt?.rule?.includes('every-exact-source-artifact-expiresAt')
      || !artifactRegistrationPolicy?.expiresAt?.rule?.includes('every-accepted-current-source-rights-decision-expiresAt')
      || artifactRegistrationPolicy?.expiresAt?.exactSourceRefs !== 'every-exact-sourceSnapshot.artifactVersionRef-including-caption-and-credit-sources'
      || artifactRegistrationPolicy?.expiresAt?.rightsRefs !== 'every-current-source-rights-decision-bound-to-the-exact-sourceSnapshot-version'
      || artifactRegistrationPolicy?.expiresAt?.storageRetention !== 'expiresAt-minus-host-output-registration-time'
      || artifactRegistrationPolicy?.expiresAt?.remainingLifetime !== 'must-be-strictly-positive-at-registration'
      || artifactRegistrationPolicy?.expiresAt?.callerExpiryOrRetention !== 'never-authoritative; any-caller-value-must-equal-the-host-derived-bound-or-be-denied'
      || artifactRegistrationPolicy?.cap !== '30-days; reused-existing-development-artifact-retention-cap'
      || !artifactRegistrationPolicy?.failureCases?.includes('missing-or-malformed-source-classification')
      || !artifactRegistrationPolicy?.failureCases?.includes('unknown-source-classification')
      || !artifactRegistrationPolicy?.failureCases?.includes('caller-classification-downgrade')
      || !artifactRegistrationPolicy?.failureCases?.includes('source-artifact-expired-at-registration')
      || !artifactRegistrationPolicy?.failureCases?.includes('source-rights-decision-expired-at-registration')
      || !artifactRegistrationPolicy?.failureCases?.includes('output-expiry-after-any-source-or-rights-expiry')
      || !artifactRegistrationPolicy?.failureCases?.includes('output-expiry-after-30-day-cap')
      || !artifactRegistrationPolicy?.failureCases?.includes('nonpositive-computed-retention')
      || !devRenderProfile?.negativeCases?.includes('reject-missing-or-malformed-exact-source-artifact-classification')
      || !devRenderProfile?.negativeCases?.includes('reject-unknown-exact-source-artifact-classification')
      || !devRenderProfile?.negativeCases?.includes('reject-output-classification-below-max-INTERNAL-and-all-exact-source-classifications')
      || !devRenderProfile?.negativeCases?.includes('reject-caller-asserted-or-downgraded-output-classification')
      || !devRenderProfile?.negativeCases?.includes('reject-source-artifact-or-accepted-current-source-rights-decision-expired-at-registration')
      || !devRenderProfile?.negativeCases?.includes('reject-output-expiry-beyond-any-exact-source-or-current-rights-expiry')
      || !devRenderProfile?.negativeCases?.includes('reject-output-expiry-beyond-the-30-day-development-artifact-cap')
      || !devRenderProfile?.negativeCases?.includes('reject-nonpositive-computed-output-retention')) {
    fail('PXD-288 development profile must bind host-derived output classification and source/right-bounded expiry');
  }
  const existingOwnerOperations = [
    ...(p1OperationsDoc.individualOperationContracts?.records ?? []),
    ...(p1OperationsDoc.ownerDefinedOperationContracts?.records ?? []),
  ];
  const submitRenderOperationId = 'media.operation.action.submit-render';
  const submitRenderOwnerRecords = existingOwnerOperations.filter(row => row?.id === submitRenderOperationId);
  const submitRenderOwner = submitRenderOwnerRecords[0];
  const submitRenderSchema = submitRenderOwner?.requestSchema;
  const submitRenderMapping = submitRenderOwner?.recorderFinalRenderBinding;
  if (submitRenderOwnerRecords.length === 1 && (
      submitRenderSchema?.additionalProperties !== false
      || !sameSet(submitRenderSchema?.required ?? [], [
        'requestId', 'exactTargetRefs', 'admittedOperationRef', 'explicitConfirmation',
        'sourceSnapshot', 'renderProfileRef', 'destinationOptions',
      ])
      || submitRenderSchema?.properties?.exactTargetRefs?.items?.properties?.objectType?.const !== 'media.domain.resolved-plan'
      || submitRenderSchema?.properties?.admittedOperationRef?.const !== submitRenderOperationId
      || JSON.stringify(submitRenderSchema?.properties?.destinationOptions?.const) !== JSON.stringify([])
      || submitRenderMapping?.operationIdentity !== submitRenderOperationId
      || submitRenderMapping?.requestMapping?.admittedOperationRef !== submitRenderOperationId
      || !submitRenderMapping?.requestMapping?.renderProfileRef?.includes('media.recorder.profile.dev-final-mp4-h264-aac-cfr30')
      || !submitRenderMapping?.requestMapping?.renderProfileRef?.includes('profileVersion-1')
      || submitRenderMapping?.requestMapping?.destinationOptions?.length !== 0
      || !submitRenderMapping?.requestMapping?.typedInputs?.includes('exact-ordered-projection-of-sourceSnapshot.artifactVersionRefs')
      || !submitRenderMapping?.transportBinding?.typedInputs?.projection?.input1?.includes('payload.inputs-equals-the-exact-ordered-sourceSnapshot.artifactVersionRefs')
      || submitRenderMapping?.transportBinding?.typedInputs?.targetOperationHasNoSeparateTypedInputsField !== true
      || !submitRenderMapping?.transportBinding?.typedInputs?.equalityChecks?.some(value => value.includes('outer.typedInputs=directRequestFields.sourceSnapshot.artifactVersionRefs'))
      || !submitRenderMapping?.transportBinding?.typedInputs?.validation?.includes('acceptedRequestSnapshot.typedInputs-must-equal-sourceSnapshot.artifactVersionRefs')
      || submitRenderMapping?.transportBinding?.outerOperationRef !== 'media.operation.job.submit.v1'
      || submitRenderMapping?.transportBinding?.canonicalHttpOperation?.method !== 'POST'
      || submitRenderMapping?.transportBinding?.canonicalHttpOperation?.path !== '/api/v2/jobs'
      || submitRenderMapping?.transportBinding?.targetOperationRef !== submitRenderOperationId
      || submitRenderMapping?.transportBinding?.targetOperationVersion !== 1))
    fail('PXD-288 must preserve the closed submit-render v1 request and bind it through the existing job-submit transport');
  const requiredCompanionFields = [
    'kind', 'expectedOutputSlotRef', 'tenantId', 'artifactVersionRef', 'contentDigest',
    'exactCaptionSourceVersionRefs', 'captionCueTimingDigest', 'registrationReceiptRef',
  ];
  const sidecarSchema = companionArtifactsSchema?.items;
  if (!recorderResultSpecialization?.expectedOutputSet?.companionArtifacts?.includes('exactly-one-CAPTION_WEBVTT_SIDECAR-when-the-host-derived-requiredCompanionArtifacts-snapshot-entry-exists')
      || !recorderResultSpecialization?.expectedOutputSet?.companionArtifacts?.includes('otherwise-none')
      || !recorderResultSpecialization?.expectedOutputSet?.companionJoin?.includes('same-expectedOutputSlotRef-tenant-artifact-version-contentDigest-registration-receipt-attempt-and-captionCueTimingDigest')
      || !recorderResultSpecialization?.exactResultBindings?.required?.includes('companionArtifacts')
      || !recorderResultSpecialization?.exactResultBindings?.companionArtifacts?.includes('list-is-empty-only-when-the-host-derived-requiredCompanionArtifacts-snapshot-is-empty')
      || !recorderResultSpecialization?.exactResultBindings?.captionTimingDigest?.includes('same-digest-is-recomputed-from-the-registered-WebVTT-sidecar')
      || publishedRecorderResultVariant?.properties?.outputVersionRefs?.maxItems !== 1
      || !publishedRecorderResultVariant?.required?.includes('outputVersionRefs')
      || !publishedRecorderResultVariant?.required?.includes('recorderRenderResult')
      || !publishedRecorderResult?.required?.includes('companionArtifacts')
      || companionArtifactsSchema?.maxItems !== 1
      || !sameSet(sidecarSchema?.required ?? [], requiredCompanionFields)
      || sidecarSchema?.properties?.kind?.const !== 'CAPTION_WEBVTT_SIDECAR'
      || sidecarSchema?.properties?.registrationReceiptRef?.properties?.owner?.const !== 'media_processing_attempt_outputs'
      || !recorderResultSpecialization?.terminalFinality?.publishedRequires?.includes('required-caption-sidecar-present-only-when-snapshot-requires-it')
      || !recorderResultSpecialization?.terminalFinality?.partialSuccess?.includes('absent-or-invalid-required-sidecar-cannot-yield-COMPLETED-PARTIALLY_SUCCEEDED-or-PUBLISHED'))
    fail('PXD-288 requires the conditional VTT artifact to be durably joined as a companion without adding a playable output slot');
  const p1Crosswalk = p1Doc.pdp0CaseOperationCrosswalk?.groups ?? [];
  const p2Crosswalk = p2Doc.pdp0AcceptanceCaseProjection?.groups ?? [];
  const p1Groups = new Map(p1Crosswalk.map(row => [row.groupId, row]));
  const p2Groups = new Map(p2Crosswalk.map(row => [
    String(row.id ?? '').split('.group.')[1]?.replace('.v1', '').toUpperCase(), row
  ]));
  const groups = new Set([...caseDetails.values()].map(row => row.group));
  if (p1Groups.size !== 16 || p2Groups.size !== 16 || groups.size !== 16)
    fail('PDP0-PDP1-PDP2 16 unique feature group identities are required');
  // Recorder proposals are authored here; existing Media operations remain
  // owned by operations.yaml and are valid crosswalk targets only when that
  // canonical source contains the exact operation identity.
  const opIds = new Set(p1ProposedOperations);
  if (submitRenderOwnerRecords.length === 1) opIds.add(submitRenderOperationId);
  else if (submitRenderOwnerRecords.length > 1)
    fail('PDP1 canonical owner operation media.operation.action.submit-render is duplicated');
  for (const group of groups) {
    const actualCases = caseIds.filter(id => caseDetails.get(id)?.group === group);
    const p1Group=p1Groups.get(group), p2Group=p2Groups.get(group);
    if (!p1Group || !p2Group) { fail(group+': missing source feature group'); continue; }
    if (!sameSet(actualCases,p1Group.acceptanceCaseIds ?? []))
      fail(group+': wrong canonical PDP1 case-to-operation binding');
    if (!sameSet(actualCases,p2Group.cases ?? []))
      fail(group+': wrong canonical PDP2 case-to-interface binding');
    if (!sameSet(p1Group.proposedPdp1OperationRefs ?? [],p2Group.pdp1OperationRefs ?? []))
      fail(group+': PDP1/PDP2 operation selection mismatch');
    for (const op of [...(p1Group.proposedPdp1OperationRefs ?? []),...(p2Group.pdp1OperationRefs ?? [])])
      if (!opIds.has(op)) fail(group+': missing PDP1 proposed operation '+op);
    if (group !== 'PIPE' && (p1Group.proposedPdp1OperationRefs ?? []).includes(submitRenderOperationId))
      fail(group+': PXD-288 submit-render binding is limited to PIPE');
    const owner=caseDetails.get(actualCases[0])?.surface;
    if (owner !== p2Group.surfaceId || !actualCases.every(id => caseDetails.get(id)?.surface === owner))
      fail(group+': wrong PDP2 owner surface');
    if (!p2Group.presentation || !p2Group.denialRecovery)
      fail(group+': PDP2 requires visible presentation and safe denial/recovery');
  }
  for (const op of ownedOperations) {
    if (!['OBSERVATION_ONLY','LOCAL_CANDIDATE_OR_DRAFT','CANONICAL_PRODUCT_STATE_CHANGE','GOVERNED_EXTERNAL_REQUEST'].includes(op.effectBoundary)
        || !Array.isArray(op.requestFields) || !op.requestFields.length
        || !Array.isArray(op.resultVariants) || !op.resultVariants.length
        || !Array.isArray(op.negativeCases) || !op.negativeCases.includes('wrong-tenant')
        || !op.invariant || op.runtimeStatus !== 'NOT_ADMITTED')
      fail('PDP1 proposed operation missing typed effect/request/result/tenant denial/currentness: '+op.id);
  }
  const manualParity=p2Doc.manualOperationParity?.operations ?? [];
  if (manualParity.length !== 52 || p2Doc.manualOperationParity?.canonicalOperationCount !== 52)
    fail('PDP2 manual parity count must match 52 canonical edit operations');
  for (const op of manualParity) {
    if (op.owningProjectMutation !== 'media.recorder.operation.edit.commit.v1'
        || op.cliSdkApiIntent !== 'media.recorder.edit-operation.'+op.kind
        || op.expectedRevisionRequired !== true || !op.gui || !op.keyboardAndTextEquivalent
        || !op.denial || !op.manualLockAndUndoPolicy)
      fail('PDP2 manual operation missing exact GUI/keyboard/CLI/API/version/denial parity: '+op.kind);
  }
  // Parameter schemas are PDP-1-owned and bind 1:1 to the 52 manual kinds.
  // PDP-2 may project them only through existing canonical Media components.
  const kindContracts=p1Doc.editKindParameterContracts;
  const typedKinds=kindContracts?.kinds ?? [];
  if (typedKinds.length!==52 || !sameSet(manualKinds,typedKinds.map(x=>x.kind)))
    fail('PDP1 every manual edit kind requires one typed parameter contract');
  const declaredParamTypes=new Set(Object.keys(kindContracts?.paramTypeRules??{}));
  for (const item of typedKinds) for (const name of Object.values(item.parameters??{}))
    if (!declaredParamTypes.has(name))
      fail('PDP1 manual edit parameter uses unresolved typed value: '+item.kind+'/'+name);
  const canonicalComponents=new Set(extract(original.componentContracts,/^- id: (media\.component\.\S+)/gm));
  const viewCompositions=p2Doc.recorderStudioComponentCompositions?.surfaceContracts ?? [];
  if (!sameSet(viewCompositions.map(x=>x.surfaceId),newSurfaceIds))
    fail('PDP2 must compose existing components for all four new logical surfaces');
  for (const view of viewCompositions) {
    if (!Array.isArray(view.components)||!view.components.length||!view.narrow||!view.headlessEquivalent||!view.negative)
      fail('PDP2 surface component composition lacks responsive/accessibility/denial: '+view.surfaceId);
    for (const c of view.components??[]) if (!canonicalComponents.has(c))
      fail('PDP2 composed component not in canonical component catalog: '+c);
  }
  // PDP-2 page-level composition authority must cover every Studio workspace.
  // PDP-3 descriptions cannot substitute for template/layout/recipe design.
  const designPageSource = p2Doc.productionStudioPageCompositionContracts;
  const designedPages = designPageSource?.pages ?? [];
  const workspaceKeys = p2Doc.productionStudioNavigation?.workspace ?? [];
  if (designPageSource?.ownerSurface !== 'media.surface.production-studio' ||
      workspaceKeys.length !== 13 ||
      !sameSet(designedPages.map(page => page.workspaceKey), workspaceKeys))
    fail('PDP2 Studio page-level design must bind the 13 canonical workspace keys');
  for (const boundary of ['no-new-screen', 'no-runtime-UI', 'no-Shared-package-admission', 'no-PDP3-phase-exit']) {
    if (!designPageSource?.nonClaims?.includes(boundary))
      fail('PDP2 Studio page design must preserve deferred admission boundary: '+boundary);
  }
  const templates = parsedDocs.templates.toJS()?.templates ?? [];
  const recipes = parsedDocs.recipes.toJS()?.recipes ?? [];
  const layouts = parsedDocs.layouts.toJS()?.layouts ?? [];
  const studioComponents = viewCompositions.find(x=>x.surfaceId==='media.surface.production-studio')?.components ?? [];
  const requiredPageStates = p2Doc.surfaceInterfaces?.find(
    item => item.surfaceId === 'media.surface.production-studio'
  )?.states ?? [];
  if (requiredPageStates.length !== 9 ||
      designPageSource?.presentationStateAuthority !==
        paths.p2+'#surfaceInterfaces/@surfaceId=media.surface.production-studio/states' ||
      designPageSource?.nonhappyPresentationAuthority !== paths.p2+'#viewStateContracts')
    fail('PDP2 Studio page states must inherit one canonical surface and nonhappy presentation authority');
  for (const page of designedPages) {
    const key=page.workspaceKey;
    const template=templates.find(x=>x.id===page.templateRef);
    const layout=layouts.find(x=>x.id===page.layoutRef);
    const recipe=recipes.find(x=>x.id===page.recipeRef);
    if (!template || !layout || !recipe ||
        !template.recipeRefs?.includes(page.recipeRef) ||
        !template.compatibleLayoutRefs?.includes(page.layoutRef) ||
        !layout.compatibleTemplateRefs?.includes(page.templateRef) ||
        recipe.templateRef!==page.templateRef)
      fail('PDP2 Studio page has ungrounded template/layout/recipe chain: '+key);
    if (!page.componentRefs?.length ||
        !page.componentRefs.every(ref=>canonicalComponents.has(ref) && studioComponents.includes(ref)))
      fail('PDP2 Studio page references component outside canonical Media Studio composition: '+key);
    if (!page.acceptanceCaseRefs?.length ||
        !page.acceptanceCaseRefs.every(ref=>caseIds.includes(ref)) ||
        new Set(page.acceptanceCaseRefs).size!==page.acceptanceCaseRefs.length)
      fail('PDP2 Studio page has missing, duplicate or unbound PDP0 acceptance cases: '+key);
    if (page.proposedPdp3WorkspaceId!=='media.recorder.p3.workspace.'+key+'.v1' ||
        !page.wideIntent || !page.narrowIntent || !page.keyboardAndTextEquivalent ||
        !page.headlessEquivalent || !page.denialAndUnknownRecovery ||
        page.admission!=='DESIGN_SOURCE_ONLY_NOT_CANONICAL_SCREEN' ||
        !sameSet(page.requiredStates ?? [],requiredPageStates))
      fail('PDP2 Studio page lacks responsive/accessibility/headless/denial/admission meaning: '+key);
  }
  for (const item of typedKinds) {
    const parity=manualParity.find(p=>p.kind===item.kind);
    if (!item.parameters||typeof item.parameters!=='object'||Object.keys(item.parameters).length<2
        ||!sameSet(Object.keys(item.parameters),item.requiredFields??[])
        ||!item.positiveEffect||!item.negative||!item.unavailableBehavior
        ||!Array.isArray(item.acceptanceCaseRefs)||!item.acceptanceCaseRefs.length
        ||item.acceptanceCaseRefs.some(x=>!caseIds.includes(x)))
      fail('PDP1 manual edit kind has incomplete typed parameters/rights/negative/case trace: '+item.kind);
    if (!parity || parity.parameterContractRef!==paths.p1+'#editKindParameterContracts/kinds/@kind='+item.kind
        ||!canonicalComponents.has(parity.componentRef)
        ||!viewCompositions.some(v=>v.components?.includes(parity.componentRef)))
      fail('PDP2 manual edit kind missing PDP1 schema and existing component binding: '+item.kind);
  }
  const valueDefs = parsedDocs.p1.toJS()?.derivedValueObjects ?? [];
  const designBindings = parsedDocs.p2.toJS()?.sourceBoundEditorValueContracts?.definitions ?? [];
  const requiredBoundedValues = ['transform','effect','render-profile','run-receipt'];
  for (const name of requiredBoundedValues) {
    const valueId = 'media.recorder.value.'+name+'.v1';
    const source = valueDefs.find(v => v.id === valueId);
    const binding = designBindings.find(v => v.valueRef === valueId);
    if (!source || !source.fields?.length || !source.acceptanceCaseRefs?.length
        || source.classification !== 'SCOPED_PROJECTION_OF_EXISTING_MEDIA_DOMAIN_NOT_NEW_INDEPENDENT_STORE')
      fail('PDP1 source-bound Studio value projection missing or duplicating authority: '+valueId);
    if (!binding || !binding.editor || !binding.keyboardTextParity || !binding.denial)
      fail('PDP2 Studio value needs editor/keyboard/API and denial parity: '+valueId);
  }
  if (!p1.includes('OUTCOME_UNKNOWN') || !p1.includes('no-product-proof-manufactured'))
    fail('PDP1 explicit business truth/unknown finality missing');
  if (!p1.includes('SCOPED_PROJECTION_OF_EXISTING_MEDIA_DOMAIN_NOT_NEW_INDEPENDENT_STORE'))
    fail('PDP1 canonical nonduplicate identity rule missing');

  const p2Cases = extract(p2, /^      cases: \[([^\]]+)\]/gm).flatMap(yamlList);
  if (!sameSet(p2Cases, caseIds)) fail('PDP2 surface interface profiles must cover all 84 acceptance cases exactly once');
  if (extract(p2, /^    - id: media\.recorder\.p2\.group\./gm, 0).length !== 16)
    fail('PDP2 sixteen surface feature groups missing');
  if (!p2.includes('no-fictitious-product-screenshot') || !p2.includes('CONTENT_SECURITY_POLICY') && !p2.includes('content-security-policy'))
    fail('PDP2 headless no-GUI and interactive player security required');
  const currentPdp2SuccessorStatus = 'SOURCE_AUTHORED_PDP2_DEFINITION';
  if (p2Doc.status !== currentPdp2SuccessorStatus ||
      p2Doc.recorderStudioComponentCompositions?.status !== currentPdp2SuccessorStatus ||
      p2Doc.productionStudioPageCompositionContracts?.status !== currentPdp2SuccessorStatus ||
      parsedDocs.editingGrammar.toJS()?.recorderStudioTimelineSpecialization?.status !== currentPdp2SuccessorStatus)
    fail('PDP2 successor records must be source-current without declaring phase DEV_COMPLETE or Build admission');
  const interfaceSuccessor = parsedDocs.interfaceGrammar.toJS()?.recorderStudioInterfaceSpecialization;
  if (interfaceSuccessor?.status !== currentPdp2SuccessorStatus ||
      interfaceSuccessor?.pdp3BindingStatus !== 'PDP3_BINDINGS_PENDING')
    fail('PDP2 interface specialization must be current while keeping PDP3 binding pending');
  return {
    errors,
    stats: {
      historicalPhysical:historicalPhysicalCount,activePhysicalCandidates:physicals.length,
      historicalCompositions:7,historicalConsumers:17,
      successorConsumers:consumers.length,historicalPdpCells:200,proposedPdpCells:216,
      capabilityLeaves:canonCaps.size,parentRequirements:canonReqIds.size,
      recorderCases:caseIds.length,p0Groups:p0FeatureIds.length,
      p1OperationProposals:p1ProposedOperations.length,manualEditKinds:manualKinds.length,
      surfaceCount:newSurfaceIds.length,studioPageDesignContracts:designedPages.length,
    }
  };
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const result = verifyRecorderStudioDefinitions();
  if (result.errors.length) {
    for (const error of result.errors) console.error('FAIL:', error);
    process.exitCode = 1;
  } else {
    console.log('Media Recorder Studio Discovery source contracts structurally reconciled');
    console.log(JSON.stringify(result.stats, null, 2));
    console.log('Definition validation only: phase DEV_COMPLETE, acceptance, runtime, and release are NOT asserted.');
  }
}
