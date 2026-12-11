/** Validate only the three owner-reviewed, principal-scoped Media read slices.
 * Family status never admits an individual contract or a production identity host. */
const READS = {
  'media.operation-slice.inspect-upload': ['upload', 'getMediaUpload', 'UPLOAD_NOT_FOUND', 'UploadSession'],
  'media.operation-slice.inspect-artifact': ['artifact', 'getMediaArtifact', 'ARTIFACT_NOT_FOUND', 'MediaArtifact'],
  'media.operation-slice.inspect-job': ['job', 'getMediaJob', 'JOB_NOT_FOUND', 'ProcessingJob'],
};

const READ_AUTHORITY_REF = '.product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead';
const PXD_288_DECISION_REF = '.product-experience/decision-log.md#pxd-288--bind-final-recorder-rendering-to-the-existing-governed-render-job-operation';
const PXD_288_PROFILE_REF = 'media.recorder.profile.dev-final-mp4-h264-aac-cfr30';
const J18_PROFILE_REF = 'media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25';
const INSPECT_JOB_RESULT_SCHEMA_REF = '.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.inspect-job/ownerWireSchema/resultSchema';
const J18_RESULT_SCHEMA_REF = `${INSPECT_JOB_RESULT_SCHEMA_REF}/$defs/j18MultitrackRenderResult`;
const J18_SPECIALIZATION_REF = '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/j18MultitrackOutputResultSpecialization';
const J18_PROJECTION_SCHEMA = '#/components/schemas/MediaCanonicalInspectJobJ18MultitrackResultProjection';
const RECORDER_PROJECTION_SCHEMA = '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection';

const includesAll = (value, required) => typeof value === 'string' && required.every(part => value.includes(part));
const hasRef = (variants, ref) => (variants ?? []).some(variant => variant?.$ref === ref);

export function validateCanonicalMediaReads({ operations, openapi, authority, httpAdapters, runtimeSource, handlerSource }) {
  const errors = [];
  const records = operations?.individualOperationContracts?.records ?? [];
  for (const [id, [resource, operationId, errorCode, resultType]] of Object.entries(READS)) {
    const matches = records.filter(record => record.id === id);
    if (matches.length !== 1) { errors.push(`${id}: expected one exact contract`); continue; }
    const record = matches[0];
    const binding = record.wireBinding;
    const semantics = record.readSemantics;
    if (record.operationKind !== 'QUERY' || record.contractVersion !== 1
      || record.resourceScope !== 'tenant-and-owning-principal') errors.push(`${id}: invalid query scope/version`);
    if (record.ownerDecisionRef !== '.product-experience/decision-log.md#PXD-040'
      || !record.status?.startsWith('accepted-bounded-read-semantics;')) errors.push(`${id}: missing exact owner disposition`);
    if (JSON.stringify(record.requestFields) !== JSON.stringify(['tenantId', 'principalId', `${resource}Id`]))
      errors.push(`${id}: missing tenant/principal/resource context`);
    if (binding?.method !== 'GET' || binding.operationId !== operationId || binding.successStatus !== 200
      || binding.absentOrInaccessibleStatus !== 404 || binding.absentOrInaccessibleCode !== errorCode)
      errors.push(`${id}: invalid wire/status binding`);
    if (semantics?.mutatesDomainState !== false || semantics?.rightsImplication !== 'none; metadata-read-does-not-authorize-bytes-processing-or-delivery'
      || semantics?.noResultMeaning !== 'absent-in-caller-scope; never-global-nonexistence-or-no-prior-effect')
      errors.push(`${id}: unsafe mutation/rights/absence semantics`);
    if (!record.executionAdmission?.startsWith('LOCAL_CONTRACT_TESTS_ONLY;')) errors.push(`${id}: unqualified production admission`);
    const path = `/api/v1/${resource === 'upload' ? 'artifacts/uploads' : resource === 'artifact' ? 'artifacts' : 'jobs'}/{${resource}Id}`;
    const wire = openapi?.paths?.[path]?.get;
    if (wire?.operationId !== operationId || !wire.responses?.['200'] || !wire.responses?.['404'])
      errors.push(`${id}: OpenAPI source identity or responses drifted`);
    const runtimeSignature = `public Optional<${resultType}> ${resource}(String tenantId, String principalId, String ${resource}Id)`;
    const runtimeBody = runtimeSource.split(runtimeSignature)[1]?.split('\n    }')[0];
    const storeReadPresent = resource === 'job'
      ? runtimeBody?.includes('jobStore.find(tenantId, jobId)')
      : runtimeBody?.includes(`return artifactStore.${resource}(tenantId, ${resource}Id)`);
    if (!storeReadPresent
      || !runtimeBody.includes('ensureOpen();') || !runtimeBody.includes('requirePrincipal(principalId);')
      || !runtimeBody?.includes('.principalId().equals(principalId)')) errors.push(`${id}: principal-scoped runtime guard missing`);
    const handlerBody = handlerSource.split(`private void ${resource}(HttpExchange exchange, String tenantId, String principalId, String ${resource}Id)`)[1]?.split('\n    }')[0];
    if (!handlerBody?.includes(`runtime.${resource}(tenantId, principalId, ${resource}Id)`)
      || !handlerBody?.includes(`error(exchange, 404, "${errorCode}"`)
      || !handlerBody?.includes('json(exchange, 200,')) errors.push(`${id}: handler scope/status drifted`);

    if (resource === 'job') {
      const readAuthorityRef = READ_AUTHORITY_REF;
      const ownerRead = authority?.ownerDefinedPdp10AuthorityScopes?.jobOwnerInspectRead;
      if (ownerRead?.id !== 'media.authority.job-owner-inspect-read.v1'
        || ownerRead?.readAuthorityRef !== readAuthorityRef
        || ownerRead?.resultDigest?.algorithm !== 'SHA-256'
        || ownerRead?.resultDigest?.scope !== 'complete OBSERVED inspect-job envelope after host scope and status mapping, excluding only `readObservation.resultDigest`'
        || !ownerRead?.resultDigest?.encoding?.includes('MediaJobRequestFingerprint.canonicalJson')
        || !ownerRead?.resultDigest?.integrity?.includes('not a signature')
        || !ownerRead?.observedAt?.meaning?.includes('after every exact source-rights decision has been revalidated')
        || !ownerRead?.recorderRenderDisclosure?.PUBLISHED?.includes('current revocation epoch')
        || !ownerRead?.recorderRenderDisclosure?.unavailableRightsOwner?.includes('UNKNOWN')
        || !ownerRead?.recorderRenderDisclosure?.nonPublished?.includes('do-not-disclose-recorderRenderResult-or-outputVersionRefs')
        || ownerRead?.j18MultitrackRenderDisclosure?.appliesWhen !== `completed-render-using-the-exact-J18-profile-version-and-media.render-result-contract.j18-multitrack-master.v1-schema`
        || !includesAll(ownerRead?.j18MultitrackRenderDisclosure?.PUBLISHED, [
          'exact persisted J18 result', 'committed project revision and timeline', 'current revocation epoch', 'purpose',
        ])
        || !ownerRead?.j18MultitrackRenderDisclosure?.staleDeniedMissingOrMismatchedRights?.includes('do-not-disclose-j18MultitrackRenderResult')
        || !ownerRead?.j18MultitrackRenderDisclosure?.unavailableRightsOwner?.includes('UNKNOWN')
        || !ownerRead?.j18MultitrackRenderDisclosure?.unavailableRightsOwner?.includes('no J18 result disclosure')
        || ownerRead?.j18MultitrackRenderDisclosure?.nonPublished !== 'do-not-disclose-j18MultitrackRenderResult-or-outputVersionRefs'
        || !ownerRead?.separation?.includes('distinct-from-jobStatusRead')) {
        errors.push(`${id}: inspect-job owner read/digest/rights authority is incomplete or mis-scoped`);
      }
      if (semantics?.readAuthorityRef !== readAuthorityRef
        || !includesAll(semantics?.observedAt, ['after-the-job-read', 'all-current-source-rights-revalidations', 'PUBLISHED-recorder-or-J18-render-disclosure'])
        || !semantics?.resultDigest?.includes('excluding-only-readObservation.resultDigest')
        || !semantics?.recorderRenderDisclosure?.includes('every-source-rights-decision-is-revalidated')
        || !includesAll(semantics?.j18MultitrackRenderDisclosure, [
          'PUBLISHED-only', 'exact-j18MultitrackRenderResult', 'current', 'same-tenant-principal-purpose-source-version-and-revocation-epoch',
          'otherwise-do-not-expose-j18MultitrackRenderResult-or-outputVersionRefs',
        ])) {
        errors.push(`${id}: inspect-job PDP-1 read semantics do not bind its host receipt`);
      }
      const canonical = record.canonicalRecorderRenderReadbackBinding;
      if (canonical?.decisionRef !== PXD_288_DECISION_REF
        || canonical?.appliesWhen !== `completed-RENDER-with-the-exact-${PXD_288_PROFILE_REF}-profile-version-and-recorder-result-schema`
        || canonical?.resultPath !== 'job.result.recorderRenderResult'
        || canonical?.resultSchemaRef !== INSPECT_JOB_RESULT_SCHEMA_REF
        || canonical?.method !== 'GET' || canonical.path !== '/api/v2/jobs/{jobId}'
        || canonical.handlerRef !== 'launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java#canonicalJob'
        || canonical.readAuthorityRef !== readAuthorityRef
        || JSON.stringify(canonical.successResponses) !== JSON.stringify(['200-OBSERVED', '200-OBSERVATION_UNAVAILABLE'])
        || canonical.absentOrInaccessibleResponse !== '404-NOT_FOUND_IN_CALLER_SCOPE; never-proves-no-prior-effect') {
        errors.push(`${id}: canonical PXD-288 inspect-job binding is missing or unsafe`);
      }
      const canonicalJ18 = record.canonicalJ18MultitrackRenderReadbackBinding;
      if (canonicalJ18?.decisionRef !== '.product-experience/decision-log.md#pxd-299--bind-j-18-to-the-existing-canonical-render-job'
        || !includesAll(canonicalJ18?.appliesWhen, ['completed-RENDER', 'exact-J18-profile-version', 'J18-result-schemaVersion'])
        || canonicalJ18?.method !== 'GET' || canonicalJ18.path !== '/api/v2/jobs/{jobId}'
        || canonicalJ18.handlerRef !== 'launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java#canonicalJob'
        || canonicalJ18.resultPath !== 'job.result.j18MultitrackRenderResult'
        || canonicalJ18.resultProjectionRef !== J18_RESULT_SCHEMA_REF
        || canonicalJ18.resultSchemaRef !== INSPECT_JOB_RESULT_SCHEMA_REF
        || canonicalJ18.readAuthorityRef !== readAuthorityRef
        || !includesAll(canonicalJ18?.publishedPredicate, ['COMPLETED', 'PUBLISHED', 'source', 'attempt', 'fence', 'rights'])
        || JSON.stringify(canonicalJ18.successResponses) !== JSON.stringify(['200-OBSERVED', '200-OBSERVATION_UNAVAILABLE'])
        || canonicalJ18.absentOrInaccessibleResponse !== '404-NOT_FOUND_IN_CALLER_SCOPE; never-proves-no-prior-effect') {
        errors.push(`${id}: canonical J18 inspect-job binding is missing or unsafe`);
      }

      const adapter = httpAdapters?.records?.find(candidate => candidate.identity === 'getMediaJob');
      const pxdAdapter = adapter?.recorderFinalRenderReadbackBinding;
      const j18Adapter = adapter?.j18MultitrackFinalRenderReadbackBinding;
      if (adapter?.canonicalHttpOperation?.method !== 'GET'
        || adapter.canonicalHttpOperation.path !== '/api/v2/jobs/{jobId}'
        || adapter.canonicalOperationRef !== 'media.operation-slice.inspect-job'
        || adapter.canonicalResultSchemaRef !== INSPECT_JOB_RESULT_SCHEMA_REF
        || pxdAdapter?.resultPath !== 'ownerResult.job.result.recorderRenderResult'
        || pxdAdapter?.appliesWhen !== `ownerResult.job.jobType=RENDER-and-ownerResult.job.result.recorderRenderResult.schemaVersion=media.recorder.render-result.v2-and-renderProfileRef=${PXD_288_PROFILE_REF}`
        || pxdAdapter?.appliesWhen?.includes(J18_PROFILE_REF)
        || pxdAdapter?.specializationRef !== '.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/recorderOutputResultSpecialization'
        || !pxdAdapter?.otherJobTypes?.includes(`recorderRenderResult is forbidden outside the exact recorder profile binding`)
        || j18Adapter?.resultPath !== 'ownerResult.job.result.j18MultitrackRenderResult'
        || !j18Adapter?.appliesWhen?.includes(`renderProfileRef=${J18_PROFILE_REF}`)
        || !j18Adapter?.appliesWhen?.includes('schemaVersion=media.render-result-contract.j18-multitrack-master.v1')
        || j18Adapter?.resultSchemaRef !== INSPECT_JOB_RESULT_SCHEMA_REF
        || j18Adapter?.resultProjectionRef !== J18_RESULT_SCHEMA_REF
        || j18Adapter?.specializationRef !== J18_SPECIALIZATION_REF
        || !includesAll(j18Adapter?.publishedPredicate, ['COMPLETED', 'PUBLISHED', 'current-rights', 'outputVersionRefs'])
        || !j18Adapter?.otherJobTypes?.includes(`j18MultitrackRenderResult is allowed only for the exact J18 profile and result schema`)) {
        errors.push(`${id}: PDP-2 canonical readback bindings or exact profile scopes drifted`);
      }

      const canonicalPath = '/api/v2/jobs/{jobId}';
      const canonicalWire = openapi?.paths?.[canonicalPath]?.get;
      const canonicalResponse = canonicalWire?.responses?.['200']?.content?.['application/json']?.schema?.$ref;
      const missingResponse = canonicalWire?.responses?.['404']?.content?.['application/json']?.schema?.$ref;
      if (canonicalWire?.operationId !== 'inspectCanonicalMediaJob'
        || canonicalResponse !== '#/components/schemas/MediaCanonicalInspectJobResponse'
        || missingResponse !== '#/components/schemas/MediaCanonicalInspectJobNotFound'
        || canonicalWire?.['x-ghatana-source-schema-ref'] !== INSPECT_JOB_RESULT_SCHEMA_REF) {
        errors.push(`${id}: canonical OpenAPI route does not expose the closed PDP-1 inspect-job envelopes`);
      }

      const observedSchema = record.ownerWireSchema?.resultSchema?.oneOf
        ?.find(variant => variant.properties?.outcome?.const === 'OBSERVED');
      const observedJob = observedSchema?.properties?.job;
      const renderCondition = observedSchema?.allOf?.find(variant =>
        variant.if?.properties?.job?.properties?.jobType?.const === 'RENDER'
        && variant.then?.properties?.job?.properties?.artifactId !== undefined);
      const nonRenderCondition = observedSchema?.allOf?.find(variant =>
        variant.if?.properties?.job?.properties?.jobType?.not?.const === 'RENDER'
        && variant.then?.properties?.job?.properties?.artifactId !== undefined);
      const artifactIdVariants = observedJob?.properties?.artifactId?.oneOf ?? [];
      const resultVariants = observedJob?.properties?.result?.oneOf ?? [];
      const recorderProjection = resultVariants.find(variant =>
        (variant.required ?? []).includes('recorderRenderResult'));
      const j18Projection = resultVariants.find(variant =>
        (variant.required ?? []).includes('j18MultitrackRenderResult'));
      const withheld = resultVariants.find(variant =>
        variant.properties?.disposition?.const === 'RENDER_RESULT_WITHHELD');
      const absent = resultVariants.find(variant =>
        variant.properties?.disposition?.const === 'RESULT_NOT_PRESENT');
      const j18ResultSchema = observedJob?.properties?.result?.$defs?.j18MultitrackRenderResult
        ?? record.ownerWireSchema?.resultSchema?.$defs?.j18MultitrackRenderResult;
      const submitRender = operations?.ownerDefinedOperationContracts?.records
        ?.find(operation => operation.id === 'media.operation.action.submit-render');
      const j18Specialization = submitRender?.j18MultitrackOutputResultSpecialization;
      const j18Required = j18Specialization?.exactResultBindings?.required ?? [];
      const openapiJ18Projection = openapi?.components?.schemas?.MediaCanonicalInspectJobJ18MultitrackResultProjection;
      const openapiJ18Result = openapi?.components?.schemas?.MediaJ18MultitrackRenderResult;
      const p1J18SchemaRef = `${INSPECT_JOB_RESULT_SCHEMA_REF}/$defs/j18MultitrackRenderResult`;
      const renderSchema = openapi?.components?.schemas?.MediaCanonicalInspectJobRecord;
      const openapiRenderCondition = renderSchema?.allOf?.find(variant =>
        variant.if?.properties?.jobType?.const === 'RENDER');
      const openapiNonRenderCondition = renderSchema?.allOf?.find(variant =>
        variant.if?.properties?.jobType?.not?.const === 'RENDER');
      const p1AllOf = observedSchema?.allOf ?? [];
      const publishedFinalityGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        const observation = variant.then?.properties?.readObservation?.properties;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.const === 'COMPLETED'
          && jobCondition?.result?.required?.includes('recorderRenderResult')
          && observation?.effectFinality?.const === 'PUBLISHED'
          && result?.required?.includes('recorderRenderResult');
      });
      const j18PublishedFinalityGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        const observation = variant.then?.properties?.readObservation?.properties;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.const === 'COMPLETED'
          && jobCondition?.result?.required?.includes('j18MultitrackRenderResult')
          && observation?.effectFinality?.const === 'PUBLISHED'
          && result?.required?.includes('j18MultitrackRenderResult');
      });
      const nonPublishedPayloadGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.not?.const === 'COMPLETED'
          && jobCondition?.result?.required?.includes('recorderRenderResult')
          && result?.not?.required?.includes('recorderRenderResult');
      });
      const nonPublishedJ18PayloadGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.not?.const === 'COMPLETED'
          && jobCondition?.result?.required?.includes('j18MultitrackRenderResult')
          && result?.not?.required?.includes('j18MultitrackRenderResult');
      });
      const nonRenderPayloadGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        const forbiddenInCondition = jobCondition?.result?.not?.anyOf ?? [];
        const forbiddenInResult = result?.not?.anyOf ?? [];
        return jobCondition?.jobType?.not?.const === 'RENDER'
          && forbiddenInCondition.some(schema => schema.required?.includes('recorderRenderResult'))
          && forbiddenInCondition.some(schema => schema.required?.includes('j18MultitrackRenderResult'))
          && forbiddenInResult.some(schema => schema.required?.includes('recorderRenderResult'))
          && forbiddenInResult.some(schema => schema.required?.includes('j18MultitrackRenderResult'));
      });
      const openapiObservedAllOf = openapi?.components?.schemas?.MediaCanonicalInspectJobObserved?.allOf ?? [];
      const openapiPublishedGuard = openapiObservedAllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const finality = variant.if?.properties?.readObservation?.properties?.effectFinality;
        const publishedResultVariants = variant.then?.properties?.job?.properties?.result?.oneOf;
        const withheldResultVariants = variant.else?.properties?.job?.properties?.result?.not?.anyOf;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.const === 'COMPLETED'
          && finality?.const === 'PUBLISHED'
          && hasRef(publishedResultVariants, RECORDER_PROJECTION_SCHEMA)
          && hasRef(publishedResultVariants, J18_PROJECTION_SCHEMA)
          && hasRef(withheldResultVariants, RECORDER_PROJECTION_SCHEMA)
          && hasRef(withheldResultVariants, J18_PROJECTION_SCHEMA);
      });
      const openapiResultVariants = openapi?.components?.schemas?.MediaCanonicalInspectJobResult?.oneOf ?? [];
      const openapiWithheld = openapi?.components?.schemas?.MediaCanonicalInspectJobRenderResultWithheld;
      const openapiAbsent = openapi?.components?.schemas?.MediaCanonicalInspectJobResultNotPresent;
      const openapiPublished = openapi?.components?.schemas?.MediaCanonicalInspectJobRecorderResultProjection;
      const openapiJ18ProjectionRef = '#/components/schemas/MediaCanonicalInspectJobJ18MultitrackResultProjection';
      const closedObject = schema => schema?.type === 'object' && schema.additionalProperties === false;
      if (!observedSchema || artifactIdVariants.length !== 2
        || !artifactIdVariants.some(variant => variant.const === '')
        || !artifactIdVariants.some(variant => variant.type === 'string' && variant.minLength === 1)
        || renderCondition?.then?.properties?.job?.properties?.artifactId?.const !== ''
        || nonRenderCondition?.then?.properties?.job?.properties?.artifactId?.minLength !== 1
        || !withheld || !closedObject(withheld) || withheld.properties?.reason?.const !== 'PUBLISHED_FINALITY_NOT_ESTABLISHED'
        || JSON.stringify([...(withheld.required ?? [])].sort()) !== JSON.stringify(['disposition', 'reason'])
        || !absent || !closedObject(absent)
        || JSON.stringify([...(absent.required ?? [])].sort()) !== JSON.stringify(['disposition'])
        || !recorderProjection || !((recorderProjection.required ?? []).includes('recorderRenderResult')
          && (recorderProjection.required ?? []).includes('outputVersionRefs'))
        || !closedObject(j18Projection)
        || JSON.stringify([...(j18Projection.required ?? [])].sort())
          !== JSON.stringify(['j18MultitrackRenderResult', 'outputVersionRefs'])
        || j18Projection.properties?.j18MultitrackRenderResult?.$ref !== '#/$defs/j18MultitrackRenderResult'
        || j18Projection.properties?.outputVersionRefs?.maxItems !== 1
        || !closedObject(j18ResultSchema)
        || j18ResultSchema.properties?.schemaVersion?.const !== 'media.render-result-contract.j18-multitrack-master.v1'
        || JSON.stringify([...(j18ResultSchema.required ?? [])].sort()) !== JSON.stringify([...j18Required].sort())
        || !j18Required.includes('projectRevisionRef') || !j18Required.includes('timelineRef')
        || !j18Required.includes('renderProfileRef') || !j18Required.includes('sourceRightsDecisionRefs')
        || !j18Required.includes('companionArtifacts')
        || j18ResultSchema.properties?.renderProfileRef?.format !== 'versioned-profile-reference'
        || !j18ResultSchema.properties?.sourceRightsDecisionRefs?.items?.required?.includes('revocationEpoch')
        || !j18ResultSchema.properties?.sourceRightsDecisionRefs?.items?.required?.includes('expiresAt')
        || j18ResultSchema.properties?.companionArtifacts?.maxItems !== 1
        || !openapiRenderCondition || openapiRenderCondition.then?.properties?.artifactId?.const !== ''
        || openapiNonRenderCondition?.then?.properties?.artifactId?.minLength !== 1
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobRenderResultWithheld')
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobResultNotPresent')
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection')
        || !openapiResultVariants.some(variant => variant.$ref === openapiJ18ProjectionRef)
        || !closedObject(openapiWithheld) || openapiWithheld.properties?.disposition?.const !== 'RENDER_RESULT_WITHHELD'
        || openapiWithheld.properties?.reason?.const !== 'PUBLISHED_FINALITY_NOT_ESTABLISHED'
        || !closedObject(openapiAbsent) || openapiAbsent.properties?.disposition?.const !== 'RESULT_NOT_PRESENT'
        || !closedObject(openapiPublished)
        || !openapiPublished.required?.includes('recorderRenderResult')
        || !closedObject(openapiJ18Projection)
        || JSON.stringify([...(openapiJ18Projection.required ?? [])].sort())
          !== JSON.stringify(['j18MultitrackRenderResult', 'outputVersionRefs'])
        || openapiJ18Projection.properties?.j18MultitrackRenderResult?.$ref !== '#/components/schemas/MediaJ18MultitrackRenderResult'
        || openapiJ18Projection.properties?.outputVersionRefs?.maxItems !== 1
        || openapiJ18Projection['x-ghatana-source-schema-ref'] !== p1J18SchemaRef
        || !closedObject(openapiJ18Result)
        || JSON.stringify([...(openapiJ18Result.required ?? [])].sort()) !== JSON.stringify([...j18Required].sort())
        || openapiJ18Result.properties?.schemaVersion?.const !== 'media.render-result-contract.j18-multitrack-master.v1'
        || openapiJ18Result['x-ghatana-source-schema-ref'] !== p1J18SchemaRef
        || !openapiJ18Result.properties?.sourceRightsDecisionRefs?.items?.required?.includes('revocationEpoch')
        || !openapiJ18Result.properties?.sourceRightsDecisionRefs?.items?.required?.includes('expiresAt')
        || openapiJ18Result.properties?.companionArtifacts?.maxItems !== 1
        || !publishedFinalityGuard || !j18PublishedFinalityGuard
        || !nonPublishedPayloadGuard || !nonPublishedJ18PayloadGuard || !nonRenderPayloadGuard
        || !openapiPublishedGuard
        || !handlerSource.includes('if (publishedRenderResult.isEmpty())')
        || !handlerSource.includes('"disposition", "RENDER_RESULT_WITHHELD"')
        || !handlerSource.includes('"disposition", "RESULT_NOT_PRESENT"')) {
        errors.push(`${id}: closed render artifact/result variants or non-PUBLISHED disclosure guard drifted`);
      }

      const canonicalHandlerStart = handlerSource.indexOf('private void canonicalJob(');
      const canonicalHandlerBody = canonicalHandlerStart < 0
        ? '' : handlerSource.slice(canonicalHandlerStart).split('\n    }')[0];
      if (!canonicalHandlerBody.includes('AuthenticatedPrincipal authenticated')
        || !canonicalHandlerBody.includes('runtime.job(authenticated.tenantId(), authenticated.principalId(), jobId)')
        || !canonicalHandlerBody.includes('inspectJobNotFound(authenticated')
        || !canonicalHandlerBody.includes('inspectJobUnavailable(authenticated')
        || !canonicalHandlerBody.includes('inspectJobObserved(authenticated')
        || !canonicalHandlerBody.includes('runtime.readRecorderRenderResult(jobId, authenticated)')
        || !canonicalHandlerBody.includes('recorderReadbackMatchesProjectedJob(job, readback.currentJob())')) {
        errors.push(`${id}: canonical inspect-job handler lacks authenticated owner scope or recorder readback`);
      }
      const coherenceStart = handlerSource.indexOf('private static boolean recorderReadbackMatchesProjectedJob(');
      const coherenceBody = coherenceStart < 0 ? '' : handlerSource.slice(coherenceStart).split('\n    }')[0];
      if (!coherenceBody.includes('projectedJob.version() == current.version()')
        || !coherenceBody.includes('projectedJob.jobId().equals(current.jobId())')
        || !coherenceBody.includes('projectedJob.requestId().equals(current.requestId())')
        || !coherenceBody.includes('canonicalRequestFingerprint(current.requestFingerprint())')
        || !coherenceBody.includes('current.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED')) {
        errors.push(`${id}: second owner job read is not joined to the exact projected revision`);
      }
      if (!handlerSource.includes('MediaJobRequestFingerprint.canonicalJson(response)')
        || !handlerSource.includes('readObservation.put("resultDigest", resultDigest)')
        || !handlerSource.includes(`"${readAuthorityRef}"`)) {
        errors.push(`${id}: canonical inspect-job host digest or read authority binding is missing`);
      }
      const readbackStart = runtimeSource.indexOf('public RecorderRenderReadback readRecorderRenderResult(');
      const readbackBody = readbackStart < 0 ? '' : runtimeSource.slice(readbackStart).split('\n    }')[0];
      const rightsLoop = readbackBody.indexOf('for (SourceRightsDecisionRef reference : references)');
      const observationTime = readbackBody.indexOf('Instant observedAt = clock.instant();');
      if (rightsLoop < 0 || observationTime < rightsLoop
        || !readbackBody.includes('persistedDecisionMatches(')) {
        errors.push(`${id}: recorder publication read time must follow every rights revalidation`);
      }
    }
  }
  return errors;
}
