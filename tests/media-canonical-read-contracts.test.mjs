import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { validateCanonicalMediaReads } from '../scripts/lib/media-canonical-read-contracts.mjs';
const root = resolve(new URL('..', import.meta.url).pathname);
const { parse } = createRequire(resolve(root, '../ghatana-tools/package.json'))('yaml');
const read = path => readFileSync(resolve(root, path), 'utf8');
const sourceFixture = {
  operations: parse(read('.product-experience/pdp-1-domain-data/operations.yaml')),
  authority: parse(read('.product-experience/pdp-1-domain-data/authority.yaml')),
  openapi: parse(read('contracts/openapi/media.yaml')),
  runtimeSource: read('launcher/src/main/java/com/ghatana/media/launcher/MediaRuntime.java'),
  handlerSource: read('launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java'),
};
// Every mutation starts from the same source cut without reparsing the full
// capability schema population for each adverse case.
const fixture = () => structuredClone(sourceFixture);
test('exact upload/artifact/job queries retain owner-scoped authority and actual handler guards', () => {
  assert.deepEqual(validateCanonicalMediaReads(fixture()), []);
});
test('PXD-288 inspect-job binds the exact read authority, integrity digest, current rights and withheld result shape', () => {
  const source = fixture();
  assert.deepEqual(validateCanonicalMediaReads(source), []);
  const inspect = source.operations.individualOperationContracts.records.find(r => r.id === 'media.operation-slice.inspect-job');
  const observed = inspect.ownerWireSchema.resultSchema.oneOf.find(v => v.properties.outcome.const === 'OBSERVED');
  const job = observed.properties.job;
  const render = observed.allOf.find(v => v.if?.properties?.job?.properties?.jobType?.const === 'RENDER'
    && v.then?.properties?.job?.properties?.artifactId?.const === '');
  const nonRender = observed.allOf.find(v => v.if?.properties?.job?.properties?.jobType?.not?.const === 'RENDER'
    && v.then?.properties?.job?.properties?.artifactId?.minLength === 1);
  assert.deepEqual(job.properties.artifactId.oneOf[0], { const: '' });
  assert.equal(render.then.properties.job.properties.artifactId.const, '');
  assert.equal(nonRender.then.properties.job.properties.artifactId.minLength, 1);
  const resultVariants = job.properties.result.oneOf;
  assert.ok(resultVariants.some(v => v.properties?.disposition?.const === 'RESULT_NOT_PRESENT'));
  const withheld = resultVariants.find(v => v.properties?.disposition?.const === 'RENDER_RESULT_WITHHELD');
  assert.equal(withheld.properties.reason.const, 'PUBLISHED_FINALITY_NOT_ESTABLISHED');
  assert.equal(source.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.id,
    'media.authority.job-owner-inspect-read.v1');
  assert.equal(source.openapi.paths['/api/v2/jobs/{jobId}'].get.responses['200'].content['application/json'].schema.$ref,
    '#/components/schemas/MediaCanonicalInspectJobResponse');
  assert.equal(source.openapi.paths['/api/v2/jobs/{jobId}'].get.responses['404'].content['application/json'].schema.$ref,
    '#/components/schemas/MediaCanonicalInspectJobNotFound');
  const observedOpenApi = source.openapi.components.schemas.MediaCanonicalInspectJobObserved;
  const publishedRender = observedOpenApi.allOf.find(v =>
    v.if?.properties?.job?.properties?.jobType?.const === 'RENDER'
    && v.if?.properties?.job?.properties?.status?.const === 'COMPLETED'
    && v.if?.properties?.readObservation?.properties?.effectFinality?.const === 'PUBLISHED');
  assert.deepEqual(publishedRender.then.properties.job.properties.result,
    { $ref: '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection' });
  assert.deepEqual(publishedRender.else.properties.job.properties.result.not,
    { $ref: '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection' });

  const badAuthority = fixture();
  badAuthority.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.readAuthorityRef =
    '.product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobStatusRead';
  assert.ok(validateCanonicalMediaReads(badAuthority).length > 0);

  const missingAuthority = fixture();
  delete missingAuthority.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead;
  assert.ok(validateCanonicalMediaReads(missingAuthority).length > 0);

  const badDigestScope = fixture();
  badDigestScope.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.resultDigest.scope =
    'only job.result excluding no envelope fields';
  assert.ok(validateCanonicalMediaReads(badDigestScope).length > 0);

  const staleRights = fixture();
  staleRights.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.observedAt.meaning =
    'sample before current source-rights revalidation';
  assert.ok(validateCanonicalMediaReads(staleRights).length > 0);

  const leakedResult = fixture();
  leakedResult.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.recorderRenderDisclosure.nonPublished =
    'may expose recorderRenderResult without PUBLISHED finality';
  assert.ok(validateCanonicalMediaReads(leakedResult).length > 0);

  const missingWithheldVariant = fixture();
  const missingObserved = missingWithheldVariant.operations.individualOperationContracts.records
    .find(r => r.id === 'media.operation-slice.inspect-job').ownerWireSchema.resultSchema.oneOf
    .find(v => v.properties.outcome.const === 'OBSERVED');
  missingObserved.properties.job.properties.result.oneOf = missingObserved.properties.job.properties.result.oneOf
    .filter(v => v.properties?.disposition?.const !== 'RENDER_RESULT_WITHHELD');
  assert.ok(validateCanonicalMediaReads(missingWithheldVariant).length > 0);

  const unguardedOpenApiRender = fixture();
  unguardedOpenApiRender.openapi.components.schemas.MediaCanonicalInspectJobObserved.allOf =
    unguardedOpenApiRender.openapi.components.schemas.MediaCanonicalInspectJobObserved.allOf
      .filter(v => v.if?.properties?.readObservation?.properties?.effectFinality?.const !== 'PUBLISHED');
  assert.ok(validateCanonicalMediaReads(unguardedOpenApiRender).length > 0);

  const staleReadObservation = fixture();
  staleReadObservation.operations.individualOperationContracts.records
    .find(r => r.id === 'media.operation-slice.inspect-job').readSemantics.readAuthorityRef =
    '.product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobStatusRead';
  assert.ok(validateCanonicalMediaReads(staleReadObservation).length > 0);
});
test('family approval cannot bypass per-operation review, context or finality', () => {
  for (const mutate of [
    f => { f.operations.individualOperationContracts.records.find(r => r.id.endsWith('.inspect-artifact')).ownerDecisionRef = ''; },
    f => { f.operations.individualOperationContracts.records.find(r => r.id.endsWith('.inspect-job')).requestFields = ['tenantId', 'jobId']; },
    f => { f.operations.individualOperationContracts.records.find(r => r.id.endsWith('.inspect-upload')).readSemantics.mutatesDomainState = true; },
    f => { f.operations.individualOperationContracts.records.find(r => r.id.endsWith('.inspect-job')).executionAdmission = 'AVAILABLE'; },
  ]) {
    const f = fixture();
    f.operations.scopeStatus = 'accepted';
    mutate(f);
    assert.ok(validateCanonicalMediaReads(f).length > 0);
  }
});
test('renamed route, missing principal guard and leaked absence each reject the exact source binding', () => {
  const wire = fixture(); wire.openapi.paths['/api/v1/jobs/{jobId}'].get.operationId = 'renamed';
  assert.ok(validateCanonicalMediaReads(wire).some(x => x.includes('OpenAPI')));
  const guard = fixture(); guard.runtimeSource = guard.runtimeSource.replaceAll('.principalId().equals(principalId)', '.principalId().equals("other")');
  assert.equal(validateCanonicalMediaReads(guard).filter(x => x.includes('runtime guard')).length, 3);
  const handler = fixture();
  const artifactHandler = 'private void artifact(HttpExchange exchange, String tenantId, String principalId, String artifactId)';
  const artifactHandlerStart = handler.handlerSource.indexOf(artifactHandler);
  assert.notEqual(artifactHandlerStart, -1);
  const artifactHandlerSource = handler.handlerSource.slice(artifactHandlerStart).replace(
    'runtime.artifact(tenantId, principalId, artifactId)', 'runtime.artifact(tenantId, artifactId)');
  handler.handlerSource = handler.handlerSource.slice(0, artifactHandlerStart) + artifactHandlerSource;
  assert.ok(validateCanonicalMediaReads(handler).some(x => x.includes('handler scope')));
  const finality = fixture(); finality.operations.individualOperationContracts.records.find(r => r.id.endsWith('.inspect-job')).readSemantics.noResultMeaning = 'no-external-effect';
  assert.ok(validateCanonicalMediaReads(finality).some(x => x.includes('absence')));
});
