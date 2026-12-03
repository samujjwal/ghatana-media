import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
import { parse } from 'yaml';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const toolsRequire = createRequire(new URL('../../ghatana-tools/package.json', import.meta.url));
const Ajv2020 = toolsRequire('ajv/dist/2020.js').default;
const readYaml = file => parse(fs.readFileSync(path.join(root, file), 'utf8'));

const assertUniqueSemanticCommands = records => {
  const commandIds = records.map(record => record.semanticCommandId);
  assert.ok(commandIds.every(Boolean), 'every proposal has a semantic command identity');
  assert.equal(new Set(commandIds).size, commandIds.length, 'one proposal per semantic command');
};

test('PDP-1 Recorder Studio definitions preserve canonical owner reuse and all 52 typed manual edit kinds', () => {
  const recorder = readYaml('.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml');
  const domain = readYaml('.product-experience/pdp-1-domain-data/domain-objects.yaml');
  const operations = readYaml('.product-experience/pdp-1-domain-data/operations.yaml');
  const versioning = readYaml('.product-experience/pdp-1-domain-data/versioning.yaml');
  const handoff = readYaml('.product-experience/pdp-1-domain-data/handoff-contracts.yaml');
  assert.equal(recorder.sourcePhase, 'PDP-1');
  assert.equal(recorder.status, 'SOURCE_AUTHORED_DEFINITION_ONLY');
  assert.equal(recorder.editKindParameterContracts.status, 'SOURCE_AUTHORED_DEFINITION_ONLY');
  assert.equal(domain.recorderStudioDomainSpecialization.status, 'SOURCE_AUTHORED_CURRENT_PDP1_DEVELOPMENT_REVIEWED');
  assert.equal(versioning.recorderStudioRevisionSemantics.status, 'SOURCE_AUTHORED_CURRENT_PDP1_DEVELOPMENT_REVIEWED');
  assert.equal(handoff.handoffs.pdp1ToPdp2CanonicalDomain.declarativeProductionSpecialization.status,
    'SOURCE_AUTHORED_CURRENT_PDP1_DEVELOPMENT_REVIEWED');
  assert.match(domain.recorderStudioDomainSpecialization.nonClaims.join(' '), /no-independent-PDP1-acceptance/u);
  assert.equal(versioning.recorderStudioRevisionSemantics.runtimeAdmission, 'NOT_ADMITTED');

  const domainIds = new Set(domain.objects.map(object => object.id));
  const reusedDomainIds = Object.values(recorder.canonicalOwnerReuse)
    .filter(value => typeof value === 'string' && value.startsWith('media.domain.'));
  assert.equal(reusedDomainIds.length, 12);
  for (const id of reusedDomainIds) assert.ok(domainIds.has(id), `canonical Media owner is missing: ${id}`);
  assert.ok(recorder.canonicalOwnerReuse.reuseRule.toLowerCase()
    .includes('no object in this extension may create a second canonical repository'));

  const objectIds = recorder.objects.map(object => object.id);
  assert.equal(new Set(objectIds).size, objectIds.length);
  const project = recorder.objects.find(object => object.id === 'media.recorder.production-project');
  const run = recorder.objects.find(object => object.id === 'media.recorder.production-run');
  assert.equal(project.extends, 'media.domain.project-revision');
  assert.equal(run.extends, 'media.domain.media-run');

  const edit = recorder.objects.find(object => object.id === 'media.recorder.edit-operation');
  const contracts = recorder.editKindParameterContracts;
  assert.deepEqual(contracts.originalEditKindAuthority,
    '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#objects/@id=media.recorder.edit-operation/operationKinds');
  assert.deepEqual(contracts.globalEnvelopeRequired,
    ['tenantId', 'projectId', 'expectedRevisionId', 'editOperationId', 'actorRef', 'sourceVersionRefs', 'stableTargetAnchor', 'purposePolicyRef', 'idempotencyKey']);
  const envelope = contracts.globalEnvelopeSchema;
  const envelopeFields = Object.keys(envelope.properties);
  assert.equal(envelope.type, 'object');
  assert.equal(envelope.additionalProperties, false);
  assert.deepEqual([...envelope.required].sort(), [...contracts.globalEnvelopeRequired].sort());
  assert.deepEqual([...envelopeFields].sort(), [...contracts.globalEnvelopeRequired].sort());
  for (const [field, definition] of Object.entries(envelope.properties)) {
    assert.ok(definition['x-ghatana-typeRuleRef'], `${field}: exact source-bound field/type rule`);
    assert.ok(definition['x-ghatana-semanticInvariant'], `${field}: semantic scope rule`);
    const [sourcePath, selector] = definition['x-ghatana-typeRuleRef'].split('#');
    assert.ok(sourcePath && selector, `${field}: source-bound type selector`);
    if (sourcePath.endsWith('/operations.yaml')) {
      const scalarTypeId = selector.match(/capabilityOperationContracts\/scalarTypes\/([^/]+)$/)?.[1];
      assert.ok(scalarTypeId, `${field}: exact scalar type selector`);
      assert.ok(operations.capabilityOperationContracts.scalarTypes[scalarTypeId], `${field}: canonical scalar type exists`);
    } else {
      const parameterType = selector.match(/editKindParameterContracts\/paramTypeRules\/([^/]+)$/)?.[1];
      assert.ok(parameterType, `${field}: exact local parameter type selector`);
      assert.ok(contracts.paramTypeRules[parameterType], `${field}: parameter type rule exists`);
    }
  }
  assert.equal(envelope.properties.tenantId['x-ghatana-origin'], 'TRUSTED_HOST_CONTEXT');
  assert.match(envelope.properties.expectedRevisionId['x-ghatana-semanticInvariant'], /same-tenant-and-project-current-revision/);
  assert.match(envelope.properties.sourceVersionRefs['x-ghatana-semanticInvariant'], /immutable-source-version-in-the-same-tenant-and-project-scope/);
  assert.match(envelope.properties.stableTargetAnchor['x-ghatana-semanticInvariant'], /specified-project-revision-and-source-version/);
  assert.match(envelope.properties.purposePolicyRef['x-ghatana-semanticInvariant'], /current-tenant-and-purpose-scoped/);
  assert.match(envelope.properties.sourceVersionRefs.items['x-ghatana-typeRuleRef'], /paramTypeRules\/SourceAssetVersionRef$/);
  assert.match(envelope.properties.stableTargetAnchor['x-ghatana-typeRuleRef'], /paramTypeRules\/StableAnchorRef$/);
  assert.match(envelope.properties.purposePolicyRef['x-ghatana-typeRuleRef'], /paramTypeRules\/PolicyRef$/);
  assert.match(envelope.properties.idempotencyKey.pattern, /\[A-Za-z0-9/);
  assert.ok(envelope.crossFieldInvariants.length >= 5);
  for (const negativeCase of [
    'caller-supplied-tenant-disagrees-with-trusted-tenant-deny-before-reference-resolution',
    'expectedRevisionId-from-another-project-or-tenant-deny-without-CAS-or-write',
    'sourceVersionRefs-empty-duplicate-stale-or-cross-tenant-deny-before-CAS',
    'stableTargetAnchor-from-another-revision-or-source-clock-deny-without-rebase-guess',
    'purposePolicyRef-revoked-wrong-tenant-or-wrong-purpose-deny-before-any-derived-effect',
  ]) assert.ok(envelope.negativeCases.includes(negativeCase), `missing envelope negative case: ${negativeCase}`);
  const identityContracts = domain.ownerTypedIdentityContracts.records;
  for (const ref of [
    envelope.properties.tenantId['x-ghatana-ownerIdentityRef'],
    envelope.properties.projectId['x-ghatana-ownerIdentityRef'],
    envelope.properties.expectedRevisionId['x-ghatana-ownerIdentityRef'],
  ]) {
    const match = ref.match(/#ownerTypedIdentityContracts\/records\/@id=([^/]+)\/identityComponents\/@field=([^/]+)$/);
    assert.ok(match, `identity selector has exact record and component: ${ref}`);
    const record = identityContracts.find(item => item.id === match[1]);
    assert.ok(record, `identity contract exists: ${match[1]}`);
    assert.ok(record.identityComponents.some(item => item.field === match[2]), `identity component exists: ${match[2]}`);
  }
  const validateEnvelope = new Ajv2020({ allErrors: true, strict: false }).compile(envelope);
  const validEnvelope = {
    tenantId: 'tenant-1',
    projectId: 'project-1',
    expectedRevisionId: 'revision-1',
    editOperationId: 'edit-1',
    actorRef: 'actor-1',
    sourceVersionRefs: [{
      tenantId: 'tenant-1',
      assetId: 'asset-1',
      immutableAssetVersionId: 'version-1',
      digest: `sha256:${'a'.repeat(64)}`,
      rightsScopeId: 'rights-1',
      provenanceRef: 'provenance:1',
    }],
    stableTargetAnchor: 'anchor:revision-1:source-1',
    purposePolicyRef: 'policy:tenant-1:demo',
    idempotencyKey: 'request-1',
  };
  assert.equal(validateEnvelope(validEnvelope), true, 'closed schema accepts a well-typed envelope');
  for (const invalidEnvelope of [
    { ...validEnvelope, unexpected: true },
    { ...validEnvelope, tenantId: 17 },
    { ...validEnvelope, idempotencyKey: 'bad/key' },
    { ...validEnvelope, sourceVersionRefs: [] },
    { ...validEnvelope, sourceVersionRefs: [{ ...validEnvelope.sourceVersionRefs[0], digest: 'not-a-digest' }] },
    { ...validEnvelope, sourceVersionRefs: [{ tenantId: 'tenant-1', assetId: 'asset-1' }] },
  ]) assert.equal(validateEnvelope(invalidEnvelope), false, 'closed schema rejects malformed envelope fields');

  assert.equal(envelope.structuralOracleChecks.status, 'DEFINITION_TEST_ORACLE_ONLY_NO_RUNTIME_PROOF');
  assert.deepEqual(envelope.structuralOracleChecks.checks,
    ['envelope-tenant-equals-each-inline-sourceVersionRefs-tenantId']);
  const structurallyConsistent = value => value.sourceVersionRefs.every(ref => ref.tenantId === value.tenantId);
  assert.equal(structurallyConsistent(validEnvelope), true);
  assert.equal(structurallyConsistent({
    ...validEnvelope,
    sourceVersionRefs: [{ ...validEnvelope.sourceVersionRefs[0], tenantId: 'tenant-2' }],
  }), false, 'structural cross-field oracle rejects source tenant mismatch');
  const resolverOracle = contracts.globalEnvelopeSchema.resolverOracleContract;
  assert.equal(resolverOracle.status, 'DEFINITION_TEST_ORACLE_ONLY_NO_RUNTIME_PROOF');
  assert.equal(resolverOracle.decision, 'DENY');
  assert.deepEqual(resolverOracle.before, ['reference-resolution', 'project-revision-CAS', 'derived-or-external-effect']);
  assert.equal(resolverOracle.sideEffects, 'NONE');
  assert.deepEqual(resolverOracle.cases.map(item => item.id), [
    'MEDIA-REC-P1-EDIT-ENV-ORACLE-001',
    'MEDIA-REC-P1-EDIT-ENV-ORACLE-002',
    'MEDIA-REC-P1-EDIT-ENV-ORACLE-003',
    'MEDIA-REC-P1-EDIT-ENV-ORACLE-004',
    'MEDIA-REC-P1-EDIT-ENV-ORACLE-005',
  ]);
  for (const oracleCase of resolverOracle.cases) {
    assert.equal(oracleCase.requiredDecision, 'DENY');
    assert.equal(oracleCase.requiredSideEffects, 'NONE');
    assert.ok(oracleCase.requiredBefore.length > 0, `${oracleCase.id}: denial ordering oracle`);
  }
  assert.equal(Object.keys(contracts.paramTypeRules).length, 60);
  assert.equal(contracts.kinds.length, 52);
  assert.equal(edit.operationKinds.length, 52);
  assert.deepEqual([...contracts.kinds.map(item => item.kind)].sort(), [...edit.operationKinds].sort());
  assert.equal(new Set(contracts.kinds.map(item => item.kind)).size, 52);
  for (const kind of contracts.kinds) {
    assert.equal(kind.commitOwner, 'media.recorder.operation.edit.commit.v1', `${kind.kind}: canonical edit owner`);
    assert.deepEqual([...Object.keys(kind.parameters)].sort(), [...kind.requiredFields].sort(), `${kind.kind}: typed required parameters`);
    for (const type of Object.values(kind.parameters)) {
      assert.ok(contracts.paramTypeRules[type], `${kind.kind}: unresolved parameter type ${type}`);
    }
    assert.equal(kind.fieldValidation, 'typed-and-unit-bounded-current-source-revision', `${kind.kind}: validation rule`);
    assert.ok(kind.acceptanceCaseRefs.length > 0, `${kind.kind}: acceptance trace`);
    assert.ok(kind.negative, `${kind.kind}: negative case`);
    assert.ok(kind.positiveEffect, `${kind.kind}: positive result`);
    assert.ok(kind.unavailableBehavior, `${kind.kind}: unavailable result`);
  }

  assert.equal(recorder.canonicalOperationProposals.status,
    'PDP1_DEFINITION_ONLY_NO_NEW_PUBLIC_ROUTE_OR_RUNTIME_ADMISSION');
  assert.equal(recorder.canonicalOperationProposals.identityListAuthority,
    'SOLE_AUTHORITATIVE_PROPOSAL_IDENTITY_LIST');
  assert.equal(recorder.operations, undefined, 'no parallel top-level operation proposal list');
  const proposed = recorder.canonicalOperationProposals.records;
  const canonicalOperations = new Set(operations.ownerDefinedOperationContracts.records.map(operation => operation.id));
  assert.equal(proposed.length, 15);
  assert.equal(new Set(proposed.map(operation => operation.id)).size, proposed.length);
  assertUniqueSemanticCommands(proposed);
  const duplicateSemanticCommand = proposed.map(operation => ({ ...operation }));
  duplicateSemanticCommand[1].semanticCommandId = duplicateSemanticCommand[0].semanticCommandId;
  assert.throws(() => assertUniqueSemanticCommands(duplicateSemanticCommand), /one proposal per semantic command/);
  const proposalIds = new Set(proposed.map(operation => operation.id));
  const existingRenderOperation = 'media.operation.action.submit-render';
  assert.ok(canonicalOperations.has(existingRenderOperation), 'PXD-288 selects an existing operation');
  assert.ok(!proposalIds.has(existingRenderOperation), 'submit-render has no duplicate recorder proposal');
  const recorderRenderSpecializationId = 'media.recorder.operation.render.request.v1';
  const specialization = proposed.find(({ id }) => id === recorderRenderSpecializationId);
  assert.equal(specialization.canonicalOperationRef, existingRenderOperation);
  assert.match(specialization.operationIdentityDisposition, /NO_SECOND_PUBLIC_OPERATION_OR_JOB_AUTHORITY/u);
  const productionRun = recorder.objects.find(({ id }) => id === 'media.recorder.production-run');
  const processing = productionRun.finalRenderPlanBinding.durableJobSnapshot.renderProcessingBinding;
  assert.equal(processing.location, 'acceptedRequestSnapshot.resolvedPurposeAndRightsDecisionRefs.renderProcessingBinding');
  assert.deepEqual(processing.toolchainIdentity.tools, ['ffmpeg', 'ffprobe']);
  assert.deepEqual(processing.toolchainIdentity.perToolFields, [
    'executableSha256', 'buildIdentitySha256', 'capabilityEvidenceSha256',
  ]);
  assert.match(processing.acceptance, /measure-both-tools-before-accepting-the-job/u);
  assert.match(processing.effectAndRecovery, /require-exact-equality.*substitution-prevented/u);
  assert.match(processing.historicalJobs, /preserve-accepted-snapshots-and-readbacks.*cannot-be-inferred-or-backfilled/u);
  assert.ok(processing.negativeCases.includes('reject-same-version-different-executable'));
  const allowedCrosswalkIds = new Set([...proposalIds, existingRenderOperation]);
  allowedCrosswalkIds.delete(recorderRenderSpecializationId);
  const crosswalkCases = recorder.pdp0CaseOperationCrosswalk.groups.flatMap(group => {
    for (const operationId of group.proposedPdp1OperationRefs) {
      assert.ok(allowedCrosswalkIds.has(operationId), `${group.groupId}: source-defined operation exists for ${operationId}`);
    }
    return group.acceptanceCaseIds;
  });
  assert.equal(crosswalkCases.length, 84);
  assert.equal(new Set(crosswalkCases).size, 84, 'each P0 case is mapped exactly once');
  const crosswalkOperationIds = new Set(recorder.pdp0CaseOperationCrosswalk.groups
    .flatMap(group => group.proposedPdp1OperationRefs));
  assert.deepEqual([...crosswalkOperationIds].sort(), [...allowedCrosswalkIds].sort(),
    'the crosswalk uses the canonical render identity in place of its specialization');
  for (const operation of proposed) {
    assert.equal(operation.runtimeStatus, 'NOT_ADMITTED', `${operation.id}: no runtime admission`);
    assert.equal(canonicalOperations.has(operation.id), false, `${operation.id}: proposal is not a second canonical operation`);
    assert.ok(operation.requestFields?.length, `${operation.id}: typed request`);
    assert.ok(operation.resultVariants?.length, `${operation.id}: typed result`);
    assert.ok(operation.negativeCases?.length, `${operation.id}: negative outcomes`);
    assert.ok(operation.invariant, `${operation.id}: explicit invariant`);
  }
});

test('PDP-1 edit commit binds typed CAS, replay, conflict, and unknown-outcome semantics to versioning authority', () => {
  const recorder = readYaml('.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml');
  const versioning = readYaml('.product-experience/pdp-1-domain-data/versioning.yaml');
  const operation = recorder.canonicalOperationProposals.records
    .find(({ id }) => id === 'media.recorder.operation.edit.commit.v1');
  const contract = operation.resultContract;
  const schema = contract.resultSchema;
  const revisionRules = versioning.ownerDefinedRevisionSemantics.projectRevision;
  const idempotencyRules = versioning.ownerDefinedRevisionSemantics.idempotency;

  assert.equal(operation.revisionSemanticsRef,
    '.product-experience/pdp-1-domain-data/versioning.yaml#ownerDefinedRevisionSemantics/projectRevision');
  assert.equal(revisionRules.success,
    'A successful mutation creates exactly one successor revision and returns its exact revision ID.');
  assert.match(revisionRules.stale, /CONFLICT.*no mutation, automatic merge or overwrite/u);
  assert.match(idempotencyRules.duplicate, /original receipt without a second effect/u);
  assert.match(idempotencyRules.conflict, /different digest is rejected/u);
  assert.match(idempotencyRules.unknown, /reconciled before retry/u);
  assert.equal(contract.status, 'SOURCE_AUTHORED_DEFINITION_ONLY');

  const variants = schema.oneOf;
  assert.deepEqual(variants.map(({ properties }) => properties.outcome.const),
    ['APPLIED', 'CONFLICT', 'DENIED', 'OUTCOME_UNKNOWN']);
  const validate = new Ajv2020({ allErrors: true, strict: false }).compile(schema);
  const revision = (revisionId) => ({
    objectType: 'media.domain.project-revision',
    identity: { tenantId: 'tenant-1', projectId: 'project-1', revisionId },
  });
  const request = {
    tenantId: 'tenant-1', projectId: 'project-1', expectedRevisionId: 'revision-1',
    editOperationIds: ['edit-1'], editorActorRef: 'actor-1', idempotencyKey: 'key-1',
    payload: { kind: 'trim', clipId: 'clip-1', boundary: '00:00:03' },
  };
  const fingerprint = 'sha256:request-fingerprint-1';
  const applied = {
    outcome: 'APPLIED', tenantId: request.tenantId, projectId: request.projectId,
    expectedRevisionId: request.expectedRevisionId, successorRevisionRef: revision('revision-2'),
    editOperationIds: request.editOperationIds, idempotencyKey: request.idempotencyKey,
    requestFingerprint: fingerprint, receiptRef: 'receipt-1',
  };
  assert.equal(validate(applied), true, JSON.stringify(validate.errors));
  const appliedSemantics = (submitted, result) => result.outcome === 'APPLIED'
    && result.tenantId === submitted.tenantId
    && result.projectId === submitted.projectId
    && result.expectedRevisionId === submitted.expectedRevisionId
    && result.successorRevisionRef.identity.tenantId === submitted.tenantId
    && result.successorRevisionRef.identity.projectId === submitted.projectId
    && result.successorRevisionRef.identity.revisionId !== submitted.expectedRevisionId
    && result.editOperationIds.length === submitted.editOperationIds.length
    && result.editOperationIds.every((id, index) => id === submitted.editOperationIds[index]);
  assert.equal(appliedSemantics(request, applied), true, 'APPLIED returns one exact successor for the submitted project revision');

  const conflict = {
    outcome: 'CONFLICT', tenantId: request.tenantId, projectId: request.projectId,
    expectedRevisionId: request.expectedRevisionId, disclosure: 'AUTHORIZED',
    currentHeadRevisionRef: revision('revision-3'), idempotencyKey: request.idempotencyKey,
    requestFingerprint: fingerprint,
  };
  assert.equal(validate(conflict), true, JSON.stringify(validate.errors));
  const withheldConflict = { ...conflict, disclosure: 'WITHHELD' };
  delete withheldConflict.currentHeadRevisionRef;
  assert.equal(validate(withheldConflict), true, 'unauthorized disclosure omits the current-head reference');
  assert.equal(validate({ ...conflict, disclosure: 'WITHHELD' }), false,
    'current head cannot be disclosed when authorization is withheld');
  assert.equal(validate({ ...conflict, disclosure: 'AUTHORIZED', currentHeadRevisionRef: undefined }), false,
    'authorized conflict must return the exact current head');
  assert.equal(contract.conflictRule,
    'atomically-compare-expectedRevisionId-to-current-head; no-project-write-no-automatic-merge-no-overwrite; current-head-reference-only-when-disclosure-is-authorized');
  const conflictSemantics = (result) => result.outcome === 'CONFLICT'
    && result.expectedRevisionId === request.expectedRevisionId
    && (result.disclosure === 'WITHHELD'
      ? !Object.hasOwn(result, 'currentHeadRevisionRef')
      : result.disclosure === 'AUTHORIZED'
        && result.currentHeadRevisionRef?.identity.tenantId === result.tenantId
        && result.currentHeadRevisionRef?.identity.projectId === result.projectId
        && result.currentHeadRevisionRef?.identity.revisionId !== result.expectedRevisionId)
    && contract.conflictRule.includes('no-project-write-no-automatic-merge-no-overwrite');
  assert.equal(conflictSemantics(conflict), true, 'stale CAS reports current head without merge or mutation');
  assert.equal(conflictSemantics(withheldConflict), true, 'WITHHELD conflict contains no current-head reference');
  assert.equal(conflictSemantics({
    ...conflict,
    currentHeadRevisionRef: {
      ...revision('revision-3'),
      identity: { ...revision('revision-3').identity, tenantId: 'tenant-2' },
    },
  }), false, 'authorized conflict cannot disclose a head from another tenant');
  assert.equal(conflictSemantics({
    ...conflict,
    currentHeadRevisionRef: {
      ...revision('revision-3'),
      identity: { ...revision('revision-3').identity, projectId: 'project-2' },
    },
  }), false, 'authorized conflict cannot disclose a head from another project');
  assert.equal(conflictSemantics({
    ...conflict,
    currentHeadRevisionRef: revision(request.expectedRevisionId),
  }), false, 'a conflict head must differ from the expected revision');
  assert.equal(conflictSemantics({
    ...withheldConflict,
    currentHeadRevisionRef: revision('revision-3'),
  }), false, 'WITHHELD cannot carry a current-head reference');
  assert.match(contract.conflictHeadInvariant, /tenantId-and-projectId-equal-result-scope.*revisionId-differs-from-expectedRevisionId/u);
  assert.match(contract.disclosureRule, /server-governing-policy-authorizes-current-head-disclosure.*caller-authorization-alone-is-insufficient/u);

  const ledger = new Map();
  const submitOracle = (key, payloadFingerprint, receipt) => {
    const prior = ledger.get(key);
    if (!prior) {
      ledger.set(key, { fingerprint: payloadFingerprint, receipt });
      return { disposition: 'APPLIED', receipt };
    }
    if (prior.fingerprint !== payloadFingerprint) return { disposition: 'IDEMPOTENCY_CONFLICT' };
    return { disposition: 'REPLAY', receipt: prior.receipt };
  };
  const first = submitOracle(request.idempotencyKey, fingerprint, 'receipt-1');
  assert.deepEqual(first, { disposition: 'APPLIED', receipt: 'receipt-1' });
  assert.deepEqual(submitOracle(request.idempotencyKey, fingerprint, 'receipt-2'),
    { disposition: 'REPLAY', receipt: 'receipt-1' }, 'same key and fingerprint reuses original receipt without a second effect');
  assert.deepEqual(submitOracle(request.idempotencyKey, 'sha256:different-payload', 'receipt-3'),
    { disposition: 'IDEMPOTENCY_CONFLICT' }, 'same key with a different payload is rejected');
  assert.match(contract.idempotencyRule, /same-key-same-fingerprint-returns-original-receipt.*same-key-different-fingerprint-is-rejected/u);

  const unknown = {
    outcome: 'OUTCOME_UNKNOWN', tenantId: request.tenantId, projectId: request.projectId,
    expectedRevisionId: request.expectedRevisionId, idempotencyKey: request.idempotencyKey,
    requestFingerprint: fingerprint, reconciliationRef: 'reconciliation-1',
  };
  assert.equal(validate(unknown), true, JSON.stringify(validate.errors));
  let reconciled = false;
  const mayRetry = (submitted, reconciliation) => reconciled
    && reconciliation.tenantId === submitted.tenantId
    && reconciliation.projectId === submitted.projectId
    && reconciliation.idempotencyKey === submitted.idempotencyKey
    && reconciliation.requestFingerprint === fingerprint;
  const exactReconciliation = {
    tenantId: request.tenantId, projectId: request.projectId,
    idempotencyKey: request.idempotencyKey, requestFingerprint: fingerprint,
  };
  assert.equal(mayRetry(request, exactReconciliation), false, 'UNKNOWN blocks resubmission before exact readback');
  reconciled = true;
  assert.equal(mayRetry(request, exactReconciliation), true, 'only exact same-request reconciliation permits recovery');
  assert.equal(mayRetry(request, { ...exactReconciliation, idempotencyKey: 'new-key' }), false,
    'recovery cannot allocate a new semantic request identity');
  assert.match(contract.unknownRule, /before-retry.*no-new-key-or-resubmission/u);
});

test('capture finalization binds one authorized attempt to exact registered media before recorder use', () => {
  const recorder = readYaml('.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml');
  const capture = recorder.objects.find(({ id }) => id === 'media.recorder.capture-source').finalizationBinding;
  const stop = recorder.canonicalOperationProposals.records.find(({ id }) => id === 'media.recorder.operation.capture.stop.v1');
  assert.equal(capture.runtimeStatus, 'NOT_ADMITTED');
  assert.equal(stop.runtimeStatus, 'NOT_ADMITTED');
  assert.deepEqual(stop.resultVariants, ['STOP_REQUESTED', 'STOP_ACKNOWLEDGED', 'STOP_CONFIRMED', 'OUTCOME_UNKNOWN']);
  assert.deepEqual(capture.idempotency.identity, capture.preconditions.attemptIdentity);
  assert.deepEqual(capture.idempotency.identity, ['tenantId', 'runId', 'sourceId', 'captureAttemptId']);
  assert.match(capture.idempotency.replay, /changed actor, purpose, source version/u);
  for (const field of ['captureSessionRef', 'captureFenceRef', 'uploadId', 'exactArtifactVersionRef', 'registrationReceiptRef']) {
    assert.ok(capture.receipt.fields.includes(field), field);
  }
  for (const field of ['encoderProfileVersion', 'byteLength', 'contentSha256', 'clockMapping']) {
    assert.ok(capture.encodedOutput.fields.includes(field), field);
  }
  for (const negative of ['stop-ack-only', 'revoked-rights-or-consent', 'unverified-artifact-registration',
    'registration-without-durable-reservation', 'rebound-upload-key-or-session', 'unknown-commit']) {
    assert.ok(capture.negativeCases.includes(negative), negative);
  }
  const registration = capture.registrationBinding;
  assert.match(registration.beginRef, /@id=media\.operation-slice\.begin-upload$/u);
  assert.match(registration.completeRef, /@id=media\.operation-slice\.complete-upload$/u);
  for (const field of ['attemptIdentity', 'principalId', 'captureFenceRef', 'encodedOutput',
    'uploadIdempotencyKey', 'canonicalUploadRequest', 'canonicalUploadRequestFingerprint']) {
    assert.ok(registration.reservationFields.includes(field), field);
  }
  assert.match(registration.reserveBeforeRegistration, /durably pins.*before calling the artifact owner/u);
  assert.match(registration.recoverExistingRegistration, /same tenant, principal, upload key, and exact canonical upload request/u);
  assert.match(registration.recoverExistingRegistration, /No new upload key, new upload identity/u);
  assert.match(registration.commitAfterReadback, /exact reservation compare-and-set after current source-use authorization/u);
  assert.match(registration.unprovenRegistration, /No recorder source is exposed/u);
});

test('PXD-289 reads the capture receipt selected by an exact committed VIDEO occurrence', () => {
  const path = '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml';
  const recorder = readYaml(path);
  const capture = recorder.objects.find(({ id }) => id === 'media.recorder.capture-source').finalizationBinding;
  const binding = capture.renderPlanConsumption;
  assert.equal(binding.owner, 'existing-project-revision-and-timeline-owner');
  assert.deepEqual(binding.occurrenceIdentity, [
    'tenantId', 'projectId', 'revisionId', 'timelineId', 'timelineSemanticVersionId', 'clipId',
  ]);
  assert.deepEqual(binding.provenance.bindingFields, ['occurrenceIdentity', 'provenanceClass', 'exactArtifactVersionRef']);
  assert.deepEqual(binding.provenance.captureOnlyFields,
    ['runId', 'sourceId', 'captureAttemptId', 'captureFinalizationReceiptRef']);
  assert.match(binding.provenance.applicability, /RECORDER_CAPTURE requires this receipt/u);
  assert.match(binding.provenance.applicability, /OTHER_REGISTERED_VIDEO uses the existing exact-artifact/u);
  assert.match(binding.provenance.applicability, /absent classification.*cannot establish either provenance class/u);
  assert.match(binding.provenance.committedSelection, /Caller input.*artifact-only reverse lookup.*supply no producer selection/u);
  assert.match(binding.provenance.successorRule, /changed clip source or producer binding requires a successor revision/u);
  assert.deepEqual(binding.ownerReceiptReadback.selector, [
    'tenantId', ...binding.provenance.captureOnlyFields, 'exactArtifactVersionRef',
  ]);
  assert.match(binding.ownerReceiptReadback.authority, /authenticates the plan reader.*checks current disclosure/u);
  assert.match(binding.ownerReceiptReadback.exactMatch, /already committed capture receipt.*authoritative existing registration/u);
  assert.match(binding.ownerReceiptReadback.exactMatch, /clip source interval.*supported encoded presentation clock/u);
  assert.match(binding.ownerReceiptReadback.result, /stale, mismatched or uncertain evidence leaves the recorder source unresolved/u);
  assert.match(binding.ownerReceiptReadback.effectBoundary, /Do not reserve, begin or complete uploads, invoke final receipt commit/u);

  const design = readYaml('.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml');
  const consumer = design.pdp0AcceptanceCaseProjection.groups.find(({ id }) => id === 'media.recorder.p2.group.pipe.v1')
    .finalRenderInteraction.producerReceiptConsumption;
  assert.equal(consumer.capturePlanConsumptionRef,
    `${path}#objects/@id=media.recorder.capture-source/finalizationBinding/renderPlanConsumption`);
  assert.equal(consumer.runtimeStatus, 'NOT_ADMITTED');
});

test('PXD-289 host readiness projects both exact producer receipts through the existing recorder interaction', () => {
  const p2Path = '.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml';
  const interfaceSource = readYaml(p2Path);
  const experience = readYaml('.product-experience/pdp-3-product-experience/recorder-studio-experience.yaml');
  const groupId = 'media.recorder.p2.group.pipe.v1';
  const interaction = interfaceSource.pdp0AcceptanceCaseProjection.groups.find(({ id }) => id === groupId)
    .finalRenderInteraction;
  const render = experience.stepOperationBindingSemantics.scopedOwnerMappings.find(
    ({ selectedExistingOperationRef }) => selectedExistingOperationRef === 'media.operation.action.submit-render',
  );
  const readiness = render.producerSourceReadiness;
  const projectionPath = `${p2Path}#pdp0AcceptanceCaseProjection/groups/@id=${groupId}/finalRenderInteraction`;
  assert.equal(readiness.producerReceiptConsumptionRef, `${projectionPath}/producerReceiptConsumption`);
  assert.equal(readiness.preparationRef, `${projectionPath}/hostPreparation`);
  assert.equal(readiness.confirmationRef, `${projectionPath}/hostConfirmation`);
  assert.equal(readiness.decisionRef, interaction.producerReceiptConsumption.decisionRef);
  assert.match(interaction.producerReceiptConsumption.captureFinalizationRef, /media\.recorder\.capture-source\/finalizationBinding$/u);
  assert.match(interaction.producerReceiptConsumption.captionMaterializationRef, /media\.domain\.caption-version\/recorderWebVttSourceBinding$/u);
  assert.match(interaction.hostPreparation.boundary, /without-source-materialization-job-creation-or-separate-resolver-operation/u);
  assert.equal(interaction.hostConfirmation.boundary, 'no-separate-confirmation-route-or-operation');
  assert.equal(interaction.producerReceiptConsumption.runtimeStatus, 'NOT_ADMITTED');
  assert.match(interaction.producerReceiptConsumption.captionPreparationRef, /scene\.compile\.v1\/captionCandidatePreparation$/u);
  assert.equal(interaction.producerReceiptConsumption.captionPreparationProfileCandidateRef,
    `${interaction.producerReceiptConsumption.captionPreparationRef}/devOnlyCandidate`);
  assert.match(readiness.captionCandidateOutcome, /remains pending/u);
  assert.match(readiness.captionCandidateOutcome, /durable receipt readback/u);
  assert.equal(readiness.runtimeAdmission, 'NOT_ADMITTED');
  assert.equal(render.transportBinding.runtimeAdmission, 'NOT_ADMITTED');
  assert.deepEqual(render.transportBinding.canonicalHttpOperation, { method: 'POST', path: '/api/v2/jobs' });
});

test('PXD-289 caption preparation is a private handoff on the existing scene compiler', () => {
  const recorder = readYaml('.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml');
  const domain = readYaml('.product-experience/pdp-1-domain-data/domain-objects.yaml');
  const compileId = 'media.recorder.operation.scene.compile.v1';
  const compile = recorder.canonicalOperationProposals.records.find(({ id }) => id === compileId);
  const preparation = compile.captionCandidatePreparation;
  const caption = domain.objects.find(({ id }) => id === 'media.domain.caption-version').recorderWebVttSourceBinding;
  assert.equal(compile.effectBoundary, 'LOCAL_CANDIDATE_OR_DRAFT');
  assert.deepEqual(compile.resultVariants, ['CANDIDATE', 'DENIED', 'NEEDS_REVIEW']);
  assert.equal(preparation.decisionRef, caption.decisionRef);
  assert.match(caption.candidatePreparationRef, /media\.recorder\.operation\.scene\.compile\.v1\/captionCandidatePreparation$/u);
  assert.match(preparation.applicability, /exact owner-approved compilation profile/u);
  assert.match(preparation.handoff, /separately authorized artifact-owner registration/u);
  assert.match(preparation.effectBoundary, /does not register an artifact, edit the timeline, or start rendering/u);
  const profile = preparation.devOnlyCandidate;
  assert.equal(profile.profileId, 'media.recorder.profile.dev-caption-webvtt-preparation');
  assert.equal(profile.profileVersion, '1');
  assert.deepEqual(profile.identityTuple, ['tenantId', 'projectId', 'revisionId', 'profileId', 'profileVersion']);
  assert.equal(profile.configurationRef, preparation.profileRef);
  assert.match(profile.approval, /owner must approve the exact profile/u);
  assert.equal(profile.runtimeStatus, 'NOT_ADMITTED');
  assert.equal(preparation.runtimeStatus, 'NOT_ADMITTED');
});

test('title and credit producers preserve committed revision, approved inputs and the fixed recorder slate', () => {
  const recorder = readYaml('.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml');
  const edit = recorder.objects.find(({ id }) => id === 'media.recorder.edit-operation');
  const binding = edit.creditTitleSourceBinding;
  assert.deepEqual(binding.authoredEditKinds, ['title', 'credits']);
  assert.deepEqual(binding.orderedSegments.identity, ['tenantId', 'projectId', 'revisionId', 'editOperationId', 'layerRef']);
  assert.deepEqual(binding.orderedSegments.fields, [
    'approvedTextVersionRef', 'locale', 'exactStoryInterval', 'layoutRef', 'typographyRef', 'sourceRightsDecisionRefs',
  ]);
  assert.match(binding.producerHandoff.candidatePreparationRef, /scene\.compile\.v1$/u);
  assert.match(binding.producerHandoff.artifactRegistrationRef, /artifact\.output\.register\.v1$/u);
  assert.match(binding.recorderCreditProjection.profile, /one registered opaque full-frame PNG for exactly the final five STORY seconds/u);
  assert.match(binding.recorderCreditProjection.profile, /does not .*define a TITLE role/u);
  assert.equal(binding.runtimeStatus, 'NOT_ADMITTED');
  const profile = recorder.canonicalOperationProposals.records
    .find(({ id }) => id === 'media.recorder.operation.scene.compile.v1').creditSlateCandidatePreparation;
  assert.equal(profile.profileId, 'media.recorder.profile.dev-static-credit-slate-preparation');
  assert.equal(profile.profileVersion, '1');
  assert.equal(profile.scope, 'DEV_ONLY');
  assert.equal(profile.runtimeStatus, 'NOT_ADMITTED');
  assert.match(binding.recorderCreditProjection.preparationProfileRef, /scene\.compile\.v1\/creditSlateCandidatePreparation$/u);
  assert.deepEqual(profile.layout.canvas, { widthPx: 640, heightPx: 360, backgroundRgb: '#000000', foregroundRgb: '#FFFFFF' });
  const { firstBaselineYPx, baselineStepPx, maximum } = profile.layout.rows;
  assert.ok(firstBaselineYPx + baselineStepPx * (maximum - 1) < profile.layout.safeArea.bottomExclusivePx);
  assert.match(profile.immutableTooling, /owner-approved exact font artifact version and digest/u);
  assert.match(profile.approval, /separately authorized compilation and artifact registration/u);
  assert.match(profile.refusal, /non-credit selections.*do not emit a partial candidate/iu);
  const interfacePath = '.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml';
  const interfaceSource = readYaml(interfacePath);
  const experience = readYaml('.product-experience/pdp-3-product-experience/recorder-studio-experience.yaml');
  for (const kind of binding.authoredEditKinds) {
    const projected = interfaceSource.manualOperationParity.operations.find((item) => item.kind === kind);
    const path = experience.manualEditExperience.editPaths.find((item) => item.kind === kind);
    assert.match(projected.producerBindingRef, /media\.recorder\.edit-operation\/creditTitleSourceBinding$/u);
    assert.equal(path.producerBindingRef, `${interfacePath}#manualOperationParity/operations/@kind=${kind}/producerBindingRef`);
    assert.match(path.producerOutcome, /pending until an exact registered artifact and current rights/u);
    assert.equal(projected.owningProjectMutation, 'media.recorder.operation.edit.commit.v1');
    const parameters = recorder.editKindParameterContracts.kinds.find((row) => row.kind === kind);
    assert.equal(parameters.closedParameters, true);
    assert.deepEqual(Object.keys(parameters.parameters).sort(), [...parameters.requiredFields].sort());
    assert.ok(!parameters.requiredFields.includes('sourceRightsDecisionRefs'));
    assert.deepEqual(parameters.ownerResolvedReadback.identity, binding.orderedSegments.identity);
    assert.deepEqual(parameters.ownerResolvedReadback.fields, binding.orderedSegments.fields);
    if (kind === 'credits') {
      assert.equal(projected.slatePreparationProfileRef, binding.recorderCreditProjection.preparationProfileRef);
      assert.equal(path.slatePreparationProfileRef, `${interfacePath}#manualOperationParity/operations/@kind=credits/slatePreparationProfileRef`);
    } else {
      assert.equal(projected.slatePreparationProfileRef, undefined);
      assert.equal(path.slatePreparationProfileRef, undefined);
    }
  }
  assert.equal(experience.manualEditExperience.runtimeAdmission, 'NOT_ADMITTED');
});

test('recorder narration binds approved FILE or TTS output to the exact committed AUDIO clip', () => {
  const p1Path = '.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml';
  const p2Path = '.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml';
  const recorder = readYaml(p1Path);
  const operations = readYaml('.product-experience/pdp-1-domain-data/operations.yaml');
  const design = readYaml(p2Path);
  const experience = readYaml('.product-experience/pdp-3-product-experience/recorder-studio-experience.yaml');
  const narration = recorder.derivedValueObjects.find(({ id }) => id === 'media.recorder.value.audio-narration.v1');
  const binding = narration.recorderSourceBinding;
  const bindingRef = `${p1Path}#derivedValueObjects/@id=${narration.id}/recorderSourceBinding`;
  assert.deepEqual(binding.acceptanceCaseRefs, ['MEDIA-REC-P0-AC-026', 'MEDIA-REC-P0-AC-036']);
  assert.deepEqual(binding.bindingIdentity, ['tenantId', 'projectId', 'revisionId', 'narrationId', 'sceneId', 'trackId', 'clipId']);
  assert.deepEqual(Object.keys(binding.sourceModes), ['FILE', 'TTS', 'NONE']);
  assert.match(binding.sourceModes.FILE.rule, /durable registration and current purpose-scoped use rights/u);
  assert.match(binding.sourceModes.TTS.requestOriginRef, /#ownerDefinedTtsRequestOriginContract$/u);
  assert.equal(operations.ownerDefinedTtsRequestOriginContract.definitionValidator.executionAdmission, 'NOT_ADMITTED');
  assert.match(binding.sourceModes.TTS.rule, /accepted request's text and locale to the owner-resolved approved script version/u);
  assert.match(binding.sourceModes.NONE.rule, /no narration clip or artifact/u);
  assert.match(binding.timelineProjection.roleRef, /clipRoleMapping\/AUDIO$/u);
  assert.match(binding.timelineProjection.rule, /exact AUDIO clip occurrence.*independently of other clips/u);
  assert.equal(binding.runtimeStatus, 'NOT_ADMITTED');

  const manual = design.manualOperationParity.operations.find(({ kind }) => kind === 'narration');
  const edit = experience.manualEditExperience.editPaths.find(({ kind }) => kind === 'narration');
  assert.equal(manual.producerBindingRef, bindingRef);
  assert.equal(edit.producerBindingRef, `${p2Path}#manualOperationParity/operations/@kind=narration/producerBindingRef`);
  assert.match(edit.producerOutcome, /unknown registration against the original request/u);

  const pipe = design.pdp0AcceptanceCaseProjection.groups.find(({ id }) => id === 'media.recorder.p2.group.pipe.v1');
  const render = experience.stepOperationBindingSemantics.scopedOwnerMappings.find(
    ({ selectedExistingOperationRef }) => selectedExistingOperationRef === 'media.operation.action.submit-render',
  );
  assert.equal(pipe.finalRenderInteraction.narrationSourceBindingRef, bindingRef);
  assert.equal(render.narrationSourceDispositionRef,
    `${p2Path}#pdp0AcceptanceCaseProjection/groups/@id=${pipe.id}/finalRenderInteraction/narrationSourceDisposition`);
});
