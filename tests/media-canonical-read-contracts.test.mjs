import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { validateCanonicalMediaReads } from '../scripts/lib/media-canonical-read-contracts.mjs';
const root = resolve(new URL('..', import.meta.url).pathname);
const { parse } = createRequire(resolve(root, '../ghatana-tools/package.json'))('yaml');
const read = path => readFileSync(resolve(root, path), 'utf8');
const httpAdaptersYaml = read('.product-experience/pdp-2-design-interface-system/api/http-canonical-adapters.yaml');
const getMediaJobStart = httpAdaptersYaml.indexOf('\n  - identity: getMediaJob');
const nextHttpAdapter = httpAdaptersYaml.indexOf('\n  - identity:', getMediaJobStart + 1);
const getMediaJobYaml = httpAdaptersYaml.slice(getMediaJobStart + 1, nextHttpAdapter);
const sourceFixture = {
  operations: parse(read('.product-experience/pdp-1-domain-data/operations.yaml')),
  authority: parse(read('.product-experience/pdp-1-domain-data/authority.yaml')),
  httpAdapters: parse(`records:\n${getMediaJobYaml}`),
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
test('inspect-job preserves the exact PXD-288 profile and binds the J18 typed projection to current published rights', () => {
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
  const recorderProjection = resultVariants.find(v => v.required?.includes('recorderRenderResult'));
  const j18Projection = resultVariants.find(v => v.required?.includes('j18MultitrackRenderResult'));
  assert.deepEqual([...j18Projection.required].sort(), ['j18MultitrackRenderResult', 'outputVersionRefs']);
  assert.equal(j18Projection.properties.j18MultitrackRenderResult.$ref, '#/$defs/j18MultitrackRenderResult');
  assert.equal(recorderProjection.properties.recorderRenderResult.additionalProperties, false);
  assert.equal(recorderProjection.properties.recorderRenderResult.properties.schemaVersion.const,
    'media.recorder.render-result.v2');
  const j18Result = inspect.ownerWireSchema.resultSchema.$defs.j18MultitrackRenderResult;
  assert.equal(j18Result.additionalProperties, false);
  assert.equal(j18Result.properties.schemaVersion.const, 'media.render-result-contract.j18-multitrack-master.v1');
  assert.ok(j18Result.properties.sourceRightsDecisionRefs.items.required.includes('revocationEpoch'));
  assert.ok(j18Result.properties.sourceRightsDecisionRefs.items.required.includes('expiresAt'));
  assert.equal(j18Result.properties.companionArtifacts.maxItems, 1);
  const j18Required = source.operations.ownerDefinedOperationContracts.records
    .find(r => r.id === 'media.operation.action.submit-render')
    .j18MultitrackOutputResultSpecialization.exactResultBindings.required;
  assert.deepEqual([...j18Result.required].sort(), [...j18Required].sort());
  const pxdBinding = inspect.canonicalRecorderRenderReadbackBinding;
  assert.equal(pxdBinding.decisionRef,
    '.product-experience/decision-log.md#pxd-288--bind-final-recorder-rendering-to-the-existing-governed-render-job-operation');
  assert.equal(pxdBinding.appliesWhen,
    'completed-RENDER-with-the-exact-media.recorder.profile.dev-final-mp4-h264-aac-cfr30-profile-version-and-recorder-result-schema');
  assert.equal(pxdBinding.resultPath, 'job.result.recorderRenderResult');
  assert.ok(!pxdBinding.appliesWhen.includes('j18'));
  assert.equal(source.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.id,
    'media.authority.job-owner-inspect-read.v1');
  const authorityJ18 = source.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead.j18MultitrackRenderDisclosure;
  assert.ok(authorityJ18.PUBLISHED.includes('current revocation epoch'));
  assert.ok(authorityJ18.PUBLISHED.includes('purpose'));
  assert.ok(authorityJ18.nonPublished.includes('do-not-disclose-j18MultitrackRenderResult-or-outputVersionRefs'));
  assert.ok(authorityJ18.unavailableRightsOwner.includes('UNKNOWN'));
  const semantics = inspect.readSemantics;
  assert.ok(semantics.j18MultitrackRenderDisclosure.includes('PUBLISHED-only'));
  assert.ok(semantics.j18MultitrackRenderDisclosure.includes('same-tenant-principal-purpose-source-version-and-revocation-epoch'));
  const j18Binding = inspect.canonicalJ18MultitrackRenderReadbackBinding;
  assert.equal(j18Binding.resultProjectionRef,
    '.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.inspect-job/ownerWireSchema/resultSchema/$defs/j18MultitrackRenderResult');
  assert.equal(j18Binding.resultPath, 'job.result.j18MultitrackRenderResult');
  const adapter = source.httpAdapters.records.find(r => r.identity === 'getMediaJob');
  assert.equal(adapter.j18MultitrackFinalRenderReadbackBinding.specializationRef,
    '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/j18MultitrackOutputResultSpecialization');
  assert.ok(adapter.j18MultitrackFinalRenderReadbackBinding.publishedPredicate.includes('current-rights'));
  assert.equal(adapter.recorderFinalRenderReadbackBinding.appliesWhen,
    'ownerResult.job.jobType=RENDER-and-ownerResult.job.result.recorderRenderResult.schemaVersion=media.recorder.render-result.v2-and-renderProfileRef=media.recorder.profile.dev-final-mp4-h264-aac-cfr30');
  assert.ok(!adapter.recorderFinalRenderReadbackBinding.appliesWhen.includes('j18'));
  assert.equal(source.openapi.paths['/api/v2/jobs/{jobId}'].get.responses['200'].content['application/json'].schema.$ref,
    '#/components/schemas/MediaCanonicalInspectJobResponse');
  assert.equal(source.openapi.paths['/api/v2/jobs/{jobId}'].get.responses['404'].content['application/json'].schema.$ref,
    '#/components/schemas/MediaCanonicalInspectJobNotFound');
  const observedOpenApi = source.openapi.components.schemas.MediaCanonicalInspectJobObserved;
  const publishedRender = observedOpenApi.allOf.find(v =>
    v.if?.properties?.job?.properties?.jobType?.const === 'RENDER'
    && v.if?.properties?.job?.properties?.status?.const === 'COMPLETED'
    && v.if?.properties?.readObservation?.properties?.effectFinality?.const === 'PUBLISHED');
  assert.deepEqual(publishedRender.then.properties.job.properties.result.oneOf.map(v => v.$ref).sort(), [
    '#/components/schemas/MediaCanonicalInspectJobJ18MultitrackResultProjection',
    '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection',
  ].sort());
  assert.deepEqual(publishedRender.else.properties.job.properties.result.not.anyOf.map(v => v.$ref).sort(), [
    '#/components/schemas/MediaCanonicalInspectJobJ18MultitrackResultProjection',
    '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection',
  ].sort());
  const openapiJ18Projection = source.openapi.components.schemas.MediaCanonicalInspectJobJ18MultitrackResultProjection;
  assert.deepEqual([...openapiJ18Projection.required].sort(), ['j18MultitrackRenderResult', 'outputVersionRefs']);
  assert.equal(openapiJ18Projection.properties.j18MultitrackRenderResult.$ref,
    '#/components/schemas/MediaJ18MultitrackRenderResult');
  assert.equal(openapiJ18Projection['x-ghatana-source-schema-ref'],
    '.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.inspect-job/ownerWireSchema/resultSchema/$defs/j18MultitrackRenderResult');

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

  const j18AdverseCases = fixture();
  const j18ReadAuthority = j18AdverseCases.authority.ownerDefinedPdp10AuthorityScopes.jobOwnerInspectRead;
  const originalJ18NonPublished = j18ReadAuthority.j18MultitrackRenderDisclosure.nonPublished;
  j18ReadAuthority.j18MultitrackRenderDisclosure.nonPublished = 'may expose j18MultitrackRenderResult without PUBLISHED finality';
  assert.ok(validateCanonicalMediaReads(j18AdverseCases).length > 0);
  j18ReadAuthority.j18MultitrackRenderDisclosure.nonPublished = originalJ18NonPublished;

  const recorderAdapter = j18AdverseCases.httpAdapters.records.find(r => r.identity === 'getMediaJob')
    .recorderFinalRenderReadbackBinding;
  const originalPxdScope = recorderAdapter.appliesWhen;
  recorderAdapter.appliesWhen = 'ownerResult.job.jobType=RENDER-and-renderProfileRef=media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25';
  assert.ok(validateCanonicalMediaReads(j18AdverseCases).length > 0);
  recorderAdapter.appliesWhen = originalPxdScope;

  const observedWithoutJ18Guard = j18AdverseCases.operations.individualOperationContracts.records
    .find(r => r.id === 'media.operation-slice.inspect-job').ownerWireSchema.resultSchema.oneOf
    .find(v => v.properties.outcome.const === 'OBSERVED');
  const originalP1Guards = observedWithoutJ18Guard.allOf;
  observedWithoutJ18Guard.allOf = observedWithoutJ18Guard.allOf.filter(v =>
    !(v.if?.properties?.job?.properties?.status?.not?.const === 'COMPLETED'
      && v.if?.properties?.job?.properties?.result?.required?.includes('j18MultitrackRenderResult')));
  assert.ok(validateCanonicalMediaReads(j18AdverseCases).length > 0);
  observedWithoutJ18Guard.allOf = originalP1Guards;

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
