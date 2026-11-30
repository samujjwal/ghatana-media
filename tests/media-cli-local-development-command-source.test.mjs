import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const { parse } = createRequire(resolve(root, '../ghatana-tools/package.json'))('yaml');
const readYaml = path => parse(readFileSync(resolve(root, path), 'utf8'));
const productionIds = [
  'media.cli.artifact.inspect',
  'media.cli.job.get',
  'media.cli.job.submit',
  'media.cli.job.list',
  'media.cli.job.cancel',
];

test('seven local-development CLI definitions stay separate from fixture and production populations', () => {
  const source = readYaml('.product-experience/pdp-3-product-experience/cli/local-development-command-registry.yaml');
  const crosswalk = readYaml('.product-experience/pdp-3-product-experience/cli/source-crosswalk.yaml');
  const p2 = readYaml('.product-experience/pdp-2-design-interface-system/cli-language.yaml');
  const production = readYaml('.product-experience/pdp-3-product-experience/cli/production-command-registry.yaml');
  const fixture = readYaml('.product-experience/pdp-3-product-experience/cli/command-registry.yaml');
  const parity = readYaml('.product-experience/interface-parity/operation-parity.yaml');
  const packageJson = JSON.parse(readFileSync(resolve(root, 'libs/audio-video-client/package.json'), 'utf8'));
  const packageReadme = readFileSync(resolve(root, 'libs/audio-video-client/README.md'), 'utf8');
  const cliSource = readFileSync(resolve(root, 'libs/audio-video-client/src/cli.ts'), 'utf8');
  const expectedIds = [
    'media.cli.local-development.artifact.upload',
    'media.cli.local-development.artifact.inspect',
    'media.cli.local-development.artifact.get',
    'media.cli.local-development.job.get',
    'media.cli.local-development.job.submit',
    'media.cli.local-development.batch.run',
    'media.cli.local-development.job.cancel',
  ];
  const implementedIds = expectedIds.filter(id => id !== 'media.cli.local-development.batch.run');

  assert.deepEqual(source.commands.map(command => command.id), expectedIds);
  assert.equal(source.sourceDisposition.scope, 'explicit-local-development-source-contract-extension');
  assert.equal(source.sourceDisposition.decisionRef, '.product-experience/decision-log.md#PXD-051');
  assert.equal(source.sourceDisposition.supersedesPlanConflict, true);
  assert.match(source.sourceDisposition.clarification, /PXD-276 adds one exact-version metadata-only read/u);
  assert.equal(source.sourceDisposition.productionAdmission, 'OPEN');
  assert.equal(source.executionScope.binary, 'libs/audio-video-client/package.json#bin.ghatanamedia-api-dev');
  assert.equal(source.executionScope.runtimeProfile, 'MEDIA_PROFILE-exactly-dev');
  assert.equal(source.executionScope.endpointConstraint, 'HTTP-or-HTTPS-loopback-only');
  assert.equal(source.executionScope.credentialSource, 'GHATANA_MEDIA_BEARER_TOKEN-environment-only');
  assert.equal(source.executionScope.expectedIssuer, 'urn:ghatana:media:dev-only');
  assert.equal(source.executionScope.expectedAudience, 'ghatana-media-dev');
  assert.match(source.executionScope.signatureValidation, /Media-host-verifies-HMAC/u);
  assert.equal(source.productionAdmission.status, 'OPEN');
  assert.equal(source.productionAdmission.productionIdentityCount, productionIds.length);
  assert.deepEqual(source.productionAdmission.productionIdentities, productionIds);

  assert.equal(crosswalk.populations.localDevelopmentCommandDefinitions.count, 7);
  assert.equal(crosswalk.populations.localDevelopmentCommandDefinitions.entrypoint, 'libs/audio-video-client/src/cli-dev.ts');
  assert.equal(crosswalk.populations.localDevelopmentCommandDefinitions.implementation,
    'libs/audio-video-client/src/cli.ts#runLocalDevelopmentCli');
  assert.equal(crosswalk.verification.localDevelopmentSourceTest, 'tests/media-cli-local-development-command-source.test.mjs');
  assert.deepEqual(crosswalk.populations.localDevelopmentCommandDefinitions.identities.map(item => item.commandId), expectedIds);
  assert.equal(crosswalk.populations.localDevelopmentCommandDefinitions.productionAdmission, 'OPEN');
  assert.equal(production.productionCommandPopulation.count, productionIds.length);
  assert.deepEqual(production.commands.map(command => command.id), productionIds);
  assert.equal(fixture.commands.length, 11);
  assert.equal(packageJson.bin['ghatanamedia-api-dev'], './dist/cli-dev.js');

  const batch = source.commands.find(command => command.id === 'media.cli.local-development.batch.run');
  const batchContract = p2.ownerDefinedLocalDevelopmentCommandCompositions.contracts
    .find(contract => contract.id === 'media.cli.local-development.batch.run.v1');
  assert.equal(batch.canonicalCommand, 'ghatanamedia-api-dev batch run');
  assert.equal(batch.ownerDecisionRefs[0], '.product-experience/decision-log.md#PXD-245');
  assert.deepEqual(batch.journeyRefs, ['J-24']);
  assert.deepEqual(batch.operationRefs, ['media.operation-slice.submit-job']);
  assert.equal(batch.compositionContractRef,
    '.product-experience/pdp-2-design-interface-system/cli-language.yaml#ownerDefinedLocalDevelopmentCommandCompositions/contracts/@id=media.cli.local-development.batch.run.v1');
  assert.equal(batch.runtimeBinding, 'IMPLEMENTED_DEV_ONLY_LOCAL_COMPOSITION');
  assert.equal(batch.runtimeImplementationRef, 'libs/audio-video-client/src/cli.ts#runBatchCommand');
  assert.match(batch.runtimeVerificationRef, /MediaDevStructuredCliBatchIT\.java/u);
  assert.equal(batch.productionAdmission, 'NOT_ADMITTED');
  assert.equal(batch.productionEvidence, 'NONE');
  assert.equal(batch.executionAdmission,
    'DEV_ONLY_LOCAL_VERIFICATION_ONLY; privileged-and-production-effects-NOT_ADMITTED');
  assert.equal(batch.runtimeState,
    'LOCAL_DEV_ONLY_INTEGRATION_TESTED; production-runtime-NOT_EVALUATED');
  assert.deepEqual(batch.composedCommandIds, ['media.cli.local-development.job.submit']);
  assert.deepEqual(batch.operationRefs, ['media.operation-slice.submit-job']);
  assert.deepEqual(batch.httpOperations, []);
  assert.equal(batch.p3ActionStateScenarioChannelBinding,
    'BOUNDED_LOCAL_DEVELOPMENT_SUBSET_SOURCE_DEFINED; FULL_J24_ACCEPTANCE_PENDING');
  assert.match(batch.scenarioScope, /full-J-24-verified-output-experience-remains-open/u);
  const crosswalkBatch = crosswalk.populations.localDevelopmentCommandDefinitions.identities
    .find(item => item.commandId === batch.id);
  assert.equal(crosswalkBatch.runtimeBinding, 'IMPLEMENTED_DEV_ONLY_LOCAL_COMPOSITION');
  assert.equal(crosswalkBatch.runtimeImplementationRef, batch.runtimeImplementationRef);
  assert.equal(crosswalkBatch.runtimeVerificationRef, batch.runtimeVerificationRef);
  assert.deepEqual(crosswalkBatch.httpOperations, []);
  assert.equal(crosswalkBatch.productionAdmission, 'NOT_ADMITTED');
  assert.equal(crosswalkBatch.productionEvidence, 'NONE');
  assert.equal(batchContract.ownerDecisionRef, '.product-experience/decision-log.md#PXD-245');
  assert.deepEqual(batchContract.requiredOptions, ['--endpoint', '--tenant', '--principal', '--file', '--confirm-sha256']);
  assert.equal(batchContract.planConfirmation.digestInput, 'exact-file-bytes-read-by-the-cli');
  assert.deepEqual(batchContract.planFile.items.exactItemKeys, ['id', 'command', 'options']);
  assert.deepEqual(batchContract.planFile.items.options.exactKeys,
    ['artifact', 'request-id', 'job-type', 'await-finality-ms']);
  assert.equal(batchContract.planFile.items.maxItems, 16);
  assert.equal(batchContract.executionAdmission,
    'DEV_ONLY_LOCAL_VERIFICATION_ONLY; privileged-and-production-effects-NOT_ADMITTED');
  assert.equal(batchContract.productionAdmission, 'NOT_ADMITTED');
  assert.equal(batchContract.independentPdp3Acceptance, 'OPEN');
  assert.match(packageReadme, /--confirm-sha256/u);
  assert.match(packageReadme, /1–16 independent items/u);
  assert.match(packageReadme, /command is only `job submit`/u);
  assert.doesNotMatch(packageReadme, /--continue-on-error|\$ref|1 to 25 items/u);

  const localDispatch = cliSource.match(/const LOCAL_DEVELOPMENT_COMMAND_IDS: Readonly<Record<string, string>> = \{([\s\S]*?)\n\};/u);
  assert.ok(localDispatch, 'local-development identities are implemented in the documented dispatcher');
  assert.deepEqual(
    [...localDispatch[1].matchAll(/'([^']+)': '([^']+)'/gu)]
      .filter(([, , identity]) => expectedIds.includes(identity))
      .map(([, command, identity]) => `${command}:${identity}`),
    [
      'artifact upload:media.cli.local-development.artifact.upload',
      'artifact inspect:media.cli.local-development.artifact.inspect',
      'artifact get:media.cli.local-development.artifact.get',
      'job get:media.cli.local-development.job.get',
      'job submit:media.cli.local-development.job.submit',
      'job cancel:media.cli.local-development.job.cancel',
    ],
  );
  assert.match(cliSource, /command === 'batch run'/u);
  const productionDispatch = cliSource.match(/const PRODUCTION_COMMAND_IDS: Readonly<Record<string, string>> = \{([\s\S]*?)\n\};/u);
  assert.ok(productionDispatch, 'production command identities remain separately declared');
  assert.deepEqual(
    [...productionDispatch[1].matchAll(/'([^']+)': '([^']+)'/gu)].map(([, command, identity]) => `${command}:${identity}`),
    [
      'artifact inspect:media.cli.artifact.inspect',
      'job get:media.cli.job.get',
      'job submit:media.cli.job.submit',
      'job list:media.cli.job.list',
      'job cancel:media.cli.job.cancel',
    ],
  );

  const localParity = parity.surfaces.find(surface => surface.surface === 'CLI local-development command definitions');
  const productionParity = parity.surfaces.find(surface => surface.surface === 'CLI host-configured runtime consumers');
  assert.equal(localParity.denominator, implementedIds.length);
  assert.deepEqual(localParity.identities, implementedIds);
  assert.deepEqual(productionParity.identities, productionIds);
  assert.equal(localParity.productionAdmission, 'OPEN');
});

test('local-dev bindings are exact and cancellation stays isolated from production admission', () => {
  const source = readYaml('.product-experience/pdp-3-product-experience/cli/local-development-command-registry.yaml');
  const crosswalk = readYaml('.product-experience/pdp-3-product-experience/cli/source-crosswalk.yaml');
  const production = readYaml('.product-experience/pdp-3-product-experience/cli/production-command-registry.yaml');
  const operations = readYaml('.product-experience/pdp-1-domain-data/operations.yaml');
  const openapi = readYaml('contracts/openapi/media.yaml');
  const rows = operations.individualOperationContracts.records;
  const operationRows = new Map(rows.map(row => [row.id, row]));
  const getOperation = operationId => Object.values(openapi.paths)
    .flatMap(item => Object.values(item))
    .find(operation => operation?.operationId === operationId);
  const ownerOperation = id => rows.find(item => item.id === id);

  const routeIds = {
    beginMediaUpload: ['POST', '/api/v1/artifacts/uploads'],
    getMediaUpload: ['GET', '/api/v1/artifacts/uploads/{uploadId}'],
    appendMediaChunk: ['PUT', '/api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}'],
    completeMediaUpload: ['POST', '/api/v1/artifacts/uploads/{uploadId}/complete'],
    getMediaArtifact: ['GET', '/api/v1/artifacts/{artifactId}'],
    getMediaJob: ['GET', '/api/v1/jobs/{jobId}'],
    cancelMediaJob: ['POST', '/api/v1/jobs/{jobId}/cancel'],
  };
  for (const [operationId, [method, route]] of Object.entries(routeIds)) {
    const operation = getOperation(operationId);
    assert.ok(operation, `${operationId} exists in OpenAPI`);
    assert.equal(openapi.paths[route][method.toLowerCase()].operationId, operationId);
  }

  for (const command of source.commands.filter(item => !item.id.endsWith('.job.cancel')
    && !item.id.endsWith('.batch.run') && !item.id.endsWith('.artifact.get'))) {
    for (const [index, operationRef] of command.operationRefs.entries()) {
      const row = operationRows.get(operationRef);
      assert.ok(row, `${command.id} references current owner operation ${operationRef}`);
      assert.equal(row.sourceOperation, command.httpOperations[index], `${command.id} operation order is exact`);
    }
  }

  const upload = source.commands.find(item => item.id.endsWith('.artifact.upload'));
  assert.deepEqual(upload.operationRefs, [
    'media.operation-slice.begin-upload',
    'media.operation-slice.inspect-upload',
    'media.operation-slice.append-upload-chunk',
    'media.operation-slice.complete-upload',
  ]);
  assert.deepEqual(upload.httpOperations, ['beginMediaUpload', 'getMediaUpload', 'appendMediaChunk', 'completeMediaUpload']);
  assert.match(upload.unknownOutcome, /no-blind-retry/u);

  const inspect = source.commands.find(item => item.id.endsWith('.artifact.inspect'));
  assert.deepEqual(inspect.operationRefs, ['media.operation-slice.inspect-artifact']);
  assert.deepEqual(inspect.httpOperations, ['getMediaArtifact']);

  const artifactGet = source.commands.find(item => item.id.endsWith('.artifact.get'));
  assert.equal(artifactGet.canonicalCommand, 'ghatanamedia-api-dev artifact get');
  assert.deepEqual(artifactGet.journeyRefs, ['J-02']);
  assert.equal(artifactGet.actionRef, 'media.action.inspect-source');
  assert.deepEqual(artifactGet.operationRefs, ['media.operation-slice.inspect-artifact-version']);
  assert.equal(artifactGet.route,
    'GET-/dev/v1/artifacts/{artifactId}/metadata?versionId=<opaque-artifactVersionId>');
  assert.deepEqual(artifactGet.requiredOptions, ['--endpoint', '--tenant', '--principal', '--request-json']);
  assert.equal(artifactGet.productionAdmission, 'NOT_ADMITTED');
  assert.match(artifactGet.exactResult, /integrity-and-lifecycle-UNKNOWN-without-an-exact-version-record/u);
  const crosswalkArtifactGet = crosswalk.populations.localDevelopmentCommandDefinitions.identities
    .find(item => item.commandId === artifactGet.id);
  assert.equal(crosswalkArtifactGet.route, artifactGet.route);
  assert.equal(crosswalkArtifactGet.actionRef, 'media.action.inspect-source');
  assert.equal(crosswalkArtifactGet.productionAdmission, 'NOT_ADMITTED');

  const jobRead = source.commands.find(item => item.id.endsWith('.job.get'));
  assert.deepEqual(jobRead.operationRefs, ['media.operation-slice.inspect-job']);
  assert.deepEqual(jobRead.httpOperations, ['getMediaJob']);
  assert.match(jobRead.outcome, /not-a-provider-finality-receipt/u);

  const submit = source.commands.find(item => item.id.endsWith('.job.submit'));
  const ownerSubmit = ownerOperation('media.operation-slice.submit-job');
  const openApiSubmit = getOperation('submitMediaJob');
  assert.equal(submit.canonicalCommand, 'ghatanamedia-api-dev job submit');
  assert.equal(submit.runtimeBinding, 'EXISTING_DEV_ONLY_LOOPBACK_HTTP_OPERATION');
  assert.deepEqual(submit.operationRefs, ['media.operation-slice.submit-job']);
  assert.deepEqual(submit.httpOperations, ['submitMediaJob']);
  assert.deepEqual(submit.requiredOptions, ['--endpoint', '--tenant', '--principal', '--artifact', '--request-id']);
  assert.deepEqual(submit.optionalOptions, ['--job-type', '--provider-hint', '--await-finality-ms']);
  assert.equal(submit.ownerDecisionRefs[0], '.product-experience/decision-log.md#PXD-042');
  assert.match(submit.submissionSemantics, /202-is-a-submission-receipt-only/u);
  assert.match(submit.unknownOutcome, /preserve-the-original-requestId-idempotencyKey-and-payload/u);
  assert.match(submit.unknownOutcome, /job-readback-requires-a-known-jobId/u);
  assert.deepEqual(submit.exclusions, [
    'no-rights-or-consent-proof', 'no-provider-qualification',
    'no-production-host-admission', 'no-jobId-from-requestId-inference',
  ]);
  assert.equal(submit.productionAdmission, 'OPEN');
  assert.equal(ownerSubmit.sourceOperation, 'submitMediaJob');
  assert.match(ownerSubmit.finality, /202\/ACCEPTED is submission receipt/u);
  assert.equal(openApiSubmit.requestBody.required, true);
  const crosswalkSubmit = crosswalk.populations.localDevelopmentCommandDefinitions.identities
    .find(item => item.commandId === submit.id);
  assert.equal(crosswalkSubmit.httpOperation, 'submitMediaJob');
  assert.equal(crosswalkSubmit.route, 'POST-/api/v1/jobs');
  assert.equal(crosswalkSubmit.runtimeBinding, 'EXISTING_DEV_ONLY_LOOPBACK_HTTP_OPERATION');
  assert.deepEqual(crosswalkSubmit.sourceRefs, [
    'docs/development/FEATURE-COMPLETE-EXECUTION.md#usable-headless-artifact-and-job-api',
    '.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.submit-job',
    '.product-experience/pdp-2-design-interface-system/cli/conventions.yaml',
    '.product-experience/pdp-2-design-interface-system/api/retry-timeout-unknown-outcome.yaml',
  ]);
  assert.match(crosswalkSubmit.unknownOutcome, /no-read-by-requestId-without-known-jobId/u);
  assert.equal(crosswalkSubmit.productionAdmission, 'OPEN');

  const cancel = source.commands.find(item => item.id.endsWith('.job.cancel'));
  const ownerCancel = ownerOperation('media.operation-slice.cancel-job');
  const openApiCancel = getOperation('cancelMediaJob');
  assert.equal(cancel.operationRefCandidate, 'media.operation-slice.cancel-job');
  assert.equal(cancel.observedHostRoute, 'POST-/dev/v1/jobs/{jobId}/cancel');
  assert.equal(cancel.runtimeBinding, 'EXISTING_DEV_ONLY_LOOPBACK_HTTP_OPERATION');
  assert.equal(cancel.wireContract, 'media.dev.job-cancellation-result.v1');
  assert.match(cancel.semantics.join(' '), /durably-reserve-request-before-provider-cancel/u);
  assert.match(cancel.semantics.join(' '), /same-request-replay-never-redispatches/u);
  assert.match(cancel.semantics.join(' '), /cancellation-requested-is-not-provider-finality/u);
  assert.equal(cancel.productionAdmission, 'OPEN');
  const crosswalkCancel = crosswalk.populations.localDevelopmentCommandDefinitions.identities
    .find(item => item.commandId === cancel.id);
  assert.equal(crosswalkCancel.operationRefCandidate, 'media.operation-slice.cancel-job');
  assert.equal(crosswalkCancel.observedHostRoute, 'POST-/dev/v1/jobs/{jobId}/cancel');
  assert.equal(crosswalkCancel.runtimeBinding, 'EXISTING_DEV_ONLY_LOOPBACK_HTTP_OPERATION');
  assert.equal(crosswalkCancel.wireContract, 'media.dev.job-cancellation-result.v1');
  assert.match(crosswalkCancel.semantics, /durable-request-reservation/u);
  assert.match(crosswalkCancel.semantics, /multimodal-child-finality-preserved/u);
  assert.equal(crosswalkCancel.productionAdmission, 'OPEN');
  assert.ok(!openapi.paths['/dev/v1/jobs/{jobId}/cancel'], 'DEV_ONLY cancellation stays outside canonical OpenAPI');
  assert.ok(ownerCancel.ownerDefinition.requestSchema.required.includes('requestId'));
  // The canonical production CLI carries the durable request identity and expected-version CAS.
  assert.equal(openApiCancel.requestBody.required, true);
  assert.equal(openApiCancel.requestBody.content['application/json'].schema.$ref,
    '#/components/schemas/JobCancellationRequest');
  assert.ok(openApiCancel.parameters.some(parameter => parameter.$ref === '#/components/parameters/IdempotencyKeyHeader'));
  assert.equal(openApiCancel['x-ghatana-idempotency'].required, true);
  assert.equal(ownerCancel.status, 'proposed-local-source-contract');
  assert.match(ownerCancel.ownerDefinition.scopeStatus, /runtime-NOT_ADMITTED/u);
  assert.ok(ownerCancel.ownerDefinition.requestSchema.required.includes('requestId'));
  assert.ok(ownerCancel.ownerDefinition.requestSchema.properties.expectedJobVersion);
  assert.ok(ownerCancel.ownerDefinition.requestSchema.properties.reason);
  assert.deepEqual(ownerCancel.ownerDefinition.resultSchema.fields, [
    'jobId', 'requestId', 'cancellationRequestId', 'currentJobState', 'currentAttemptStates', 'observedAt',
  ]);
  assert.match(ownerCancel.ownerDefinition.authority, /current-trusted-principal-and-current-job-cancel-policy/u);
  assert.match(ownerCancel.ownerDefinition.guards.join(' '), /current-attempt-and-dispatch-evidence/u);
  const childCancellationScope = ownerCancel.ownerDefinition.childCancellationRule.scopeStatus;
  assert.match(childCancellationScope, /complete fan-out.*remain NOT_EVALUATED/u);
  assert.match(childCancellationScope, /current attempt\/fence.*remain NOT_EVALUATED/u);
  assert.equal(production.productionCommandPopulation.count, productionIds.length);
  assert.deepEqual(production.commands.map(command => command.id), productionIds);
  assert.equal(source.productionAdmission.status, 'OPEN');
});
