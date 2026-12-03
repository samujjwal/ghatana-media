import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import test from 'node:test';

const { parse } = createRequire(resolve(process.cwd(), '../ghatana-tools/package.json'))('yaml');
const readYaml = (sourcePath) => parse(readFileSync(sourcePath, 'utf8'));
const p0 = readYaml('.product-experience/pdp-0-product-truth/journey-catalog.yaml');
const p1 = readYaml('.product-experience/pdp-1-domain-data/operations.yaml');
const outcomes = readYaml('.product-experience/pdp-1-domain-data/action-contracts.yaml');
const journey = readYaml('.product-experience/pdp-3-product-experience/journey-contracts/long-running-job-observation-and-recovery.yaml');

test('J20 source-bound completion disposition preserves exact identity and UNKNOWN semantics', () => {
  const definition = journey.completionDisposition;
  const p0Journey = p0.journeys.find(({ id }) => id === 'J-20');
  const scopedQuery = p1.ownerDefinedOperationProfiles.profiles.find(({ id }) => id === 'media.operation-profile.scoped-query.v1');
  const observationBinding = journey.pdp1ResultEvidence.operationResultBindings.find(({ operationRef }) => operationRef === 'media.operation.action.view-job-status');

  assert.ok(p0Journey && scopedQuery);
  assert.equal(definition.status, 'SOURCE_BOUND_DEFINITION_ONLY; RUNTIME_NOT_ADMITTED; OWNER_EVIDENCE_NOT_ASSERTED');
  assert.deepEqual(definition.sourceRefs, [
    '.product-experience/pdp-0-product-truth/journey-catalog.yaml#journeys/@id=J-20/completion',
    '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationProfiles/profiles/@id=media.operation-profile.scoped-query.v1/resultEnvelope',
    '.product-experience/pdp-1-domain-data/action-contracts.yaml#outcomes/@id=UNKNOWN_OUTCOME',
  ]);
  assert.match(p0Journey.completion, /User observes completion or known uncertainty/u);
  assert.match(p0Journey.completion, /preserves completed work/u);
  assert.match(definition.completion, /owner-confirmed completion or a known uncertainty/u);
  assert.match(definition.completion, /preserves already completed work/u);
  assert.match(definition.identity, /exact requestId and job identity \(exactTargetRef\)/u);
  assert.match(definition.unknownDisposition, /retain UNKNOWN for that same requestId and job/u);
  assert.match(definition.unknownDisposition, /do not infer success, failure, cancellation, or absence from timeout/u);
  assert.match(definition.recoveryDisposition, /inspect\/reconcile the existing job first/u);
  assert.match(definition.recoveryDisposition, /Preserve completed work and prior-attempt history/u);
  assert.match(definition.evidenceBoundary, /no owner receipt, runtime result, transport admission, or completion evidence is asserted/u);
  assert.equal(definition.runtimeAdmission, 'NOT_ADMITTED');
  assert.ok(observationBinding);
  assert.equal(observationBinding.requestSchemaRef, '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationProfiles/profiles/@id=media.operation-profile.scoped-query.v1/requestEnvelope');
  assert.equal(observationBinding.resultSchemaRef, '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationProfiles/profiles/@id=media.operation-profile.scoped-query.v1/resultEnvelope');
  assert.match(observationBinding.exactResult, /requestId, exactTargetRef, ownerReceipt, and observedAt/u);
  assert.match(observationBinding.unknownDisposition, /Missing, stale, unavailable, or incomplete evidence remains UNKNOWN/u);
  assert.ok(scopedQuery.resultEnvelope.absence.includes('never global absence'));
  assert.ok(outcomes.outcomes.some(({ id }) => id === 'UNKNOWN_OUTCOME'));
});

test('J20 reconciliation step binds success, rejection, and UNKNOWN postconditions to P1', () => {
  const step = journey.steps[7];
  assert.equal(step.action, 'media.action.reconcile-job-outcome');
  assert.equal(step.canonicalOperationRef, 'media.operation-slice.reconcile-job-outcome');
  assert.equal(step.canonicalOperationVersion, 2);
  assert.equal(step.postconditions.length, 5);
  assert.match(step.postconditions[0], /package registration, T05 terminal commit, durable receipt, and exact terminal readback/u);
  assert.match(step.postconditions[1], /REJECTED carries no output or registration claim/u);
  assert.match(step.postconditions[1], /changed request binding conflicts without mutation/u);
  assert.match(step.postconditions[2], /UNKNOWN_OUTCOME preserves private output/u);
  assert.match(step.postconditions[2], /only the same command request identity may resume/u);
  assert.match(step.postconditions[3], /same request ID and fingerprint returns or resumes the same durable receipt/u);
  assert.match(step.postconditions[4], /Retry remains unavailable until the existing attempt has an authoritative finality classification/u);
  assert.equal(step.bindingStatus.decisionRef, 'PXD-285; independent review remains open');
});

test('J20 canonical transcode acceptance requires the typed target and original snapshot', () => {
  const domain = readYaml('.product-experience/pdp-1-domain-data/domain-objects.yaml');
  const job = domain.objects.find(({ id }) => id === 'media.domain.processing-job');
  const boundary = job.reconciliationLedger.transcodeSubmissionBoundary;
  const transcode = p1.capabilityOperationContracts.records.find(({ id }) =>
    boundary.targetOperationSource.endsWith('/@id=' + id));
  assert.equal(transcode.id, 'media.operation.capability.media-deliver-transcode');
  assert.equal(transcode.operationVersion, boundary.targetOperationVersion);
  assert.deepEqual(transcode.requestSchema.properties.parameters.required,
    ['destinationRef', 'deliveryProfileRef', 'expectedSourceVersionRefs']);
  const submit = p1.ownerDefinedOperationContracts.records.find(({ id }) => id === 'media.operation.job.submit.v1');
  assert.ok(boundary.snapshotSource.endsWith('/@id=' + submit.id + '/dispatchProtocol/acceptedRequestSnapshot'));
  const snapshot = submit.dispatchProtocol.acceptedRequestSnapshot;
  for (const field of ['requestFingerprint', 'orderedTypedInputs', 'purposeRef']) {
    assert.ok(snapshot.createdAtomicallyWith.includes(field), field);
  }
  assert.match(boundary.legacyDisposition, /cannot establish the canonical target or recreate a missing accepted snapshot/u);
  assert.match(boundary.dispatchBoundary, /cannot dispatch a provider, deliver to a destination/u);
  assert.equal(boundary.runtimeAdmission, 'NOT_ADMITTED');
  const adapters = readYaml('.product-experience/pdp-2-design-interface-system/api/http-canonical-adapters.yaml');
  const jobAdapter = adapters.records.find(({ identity }) => identity === 'submitMediaJob');
  const candidate = jobAdapter.transcodeSubmissionCandidate;
  assert.deepEqual(candidate.canonicalHttpOperation, jobAdapter.canonicalHttpOperation);
  assert.equal(candidate.targetOperationRef, transcode.id);
  assert.equal(candidate.targetOperationVersion, transcode.operationVersion);
  assert.equal(candidate.targetCapabilityRef, transcode.capabilityRef);
  assert.deepEqual(Object.keys(candidate.targetRequestProjection).sort(), [...transcode.requestSchema.required].sort());
  assert.deepEqual(candidate.targetRequestProjection, {
    input1: '/typedInputs/0', input2: '/typedInputs/1', parameters: '/parameters', requestId: '/requestId',
  });
  assert.equal(candidate.directRequestFields, 'ABSENT_OR_EMPTY');
  assert.equal(candidate.runtimeAdmission, 'NOT_ADMITTED');
});
