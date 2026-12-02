/** Validate only the three owner-reviewed, principal-scoped Media read slices.
 * Family status never admits an individual contract or a production identity host. */
const READS = {
  'media.operation-slice.inspect-upload': ['upload', 'getMediaUpload', 'UPLOAD_NOT_FOUND', 'UploadSession'],
  'media.operation-slice.inspect-artifact': ['artifact', 'getMediaArtifact', 'ARTIFACT_NOT_FOUND', 'MediaArtifact'],
  'media.operation-slice.inspect-job': ['job', 'getMediaJob', 'JOB_NOT_FOUND', 'ProcessingJob'],
};

export function validateCanonicalMediaReads({ operations, openapi, authority, runtimeSource, handlerSource }) {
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
    const storeRead = resource === 'job' ? 'jobStore.find' : `artifactStore.${resource}`;
    if (!runtimeBody?.includes(`return ${storeRead}(tenantId, ${resource}Id)`)
      || !runtimeBody.includes('ensureOpen();') || !runtimeBody.includes('requirePrincipal(principalId);')
      || !runtimeBody?.includes('.principalId().equals(principalId)')) errors.push(`${id}: principal-scoped runtime guard missing`);
    const handlerBody = handlerSource.split(`private void ${resource}(HttpExchange exchange, String tenantId, String principalId, String ${resource}Id)`)[1]?.split('\n    }')[0];
    if (!handlerBody?.includes(`runtime.${resource}(tenantId, principalId, ${resource}Id)`)
      || !handlerBody?.includes(`error(exchange, 404, "${errorCode}"`)
      || !handlerBody?.includes('json(exchange, 200,')) errors.push(`${id}: handler scope/status drifted`);

    if (resource === 'job') {
      const readAuthorityRef = '.product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead';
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
        || !ownerRead?.separation?.includes('distinct-from-jobStatusRead')) {
        errors.push(`${id}: inspect-job owner read/digest/rights authority is incomplete or mis-scoped`);
      }
      if (semantics?.readAuthorityRef !== readAuthorityRef
        || semantics?.observedAt !== 'canonical-UTC-millisecond-host-time-sampled-after-the-job-read-and-after-all-current-source-rights-revalidations-required-for-PUBLISHED-recorder-render-disclosure'
        || !semantics?.resultDigest?.includes('excluding-only-readObservation.resultDigest')
        || !semantics?.recorderRenderDisclosure?.includes('every-source-rights-decision-is-revalidated')) {
        errors.push(`${id}: inspect-job PDP-1 read semantics do not bind its host receipt`);
      }
      const canonical = record.canonicalRecorderRenderReadbackBinding;
      if (canonical?.method !== 'GET' || canonical.path !== '/api/v2/jobs/{jobId}'
        || canonical.handlerRef !== 'launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java#canonicalJob'
        || canonical.readAuthorityRef !== readAuthorityRef
        || JSON.stringify(canonical.successResponses) !== JSON.stringify(['200-OBSERVED', '200-OBSERVATION_UNAVAILABLE'])
        || canonical.absentOrInaccessibleResponse !== '404-NOT_FOUND_IN_CALLER_SCOPE; never-proves-no-prior-effect') {
        errors.push(`${id}: canonical PXD-288 inspect-job binding is missing or unsafe`);
      }

      const canonicalPath = '/api/v2/jobs/{jobId}';
      const canonicalWire = openapi?.paths?.[canonicalPath]?.get;
      const canonicalResponse = canonicalWire?.responses?.['200']?.content?.['application/json']?.schema?.$ref;
      const missingResponse = canonicalWire?.responses?.['404']?.content?.['application/json']?.schema?.$ref;
      if (canonicalWire?.operationId !== 'inspectCanonicalMediaJob'
        || canonicalResponse !== '#/components/schemas/MediaCanonicalInspectJobResponse'
        || missingResponse !== '#/components/schemas/MediaCanonicalInspectJobNotFound') {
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
      const withheld = resultVariants.find(variant =>
        variant.properties?.disposition?.const === 'RENDER_RESULT_WITHHELD');
      const absent = resultVariants.find(variant =>
        variant.properties?.disposition?.const === 'RESULT_NOT_PRESENT');
      const published = resultVariants.find(variant =>
        (variant.required ?? []).includes('recorderRenderResult')
        || (variant.required ?? []).includes('outputVersionRefs'));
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
      const nonPublishedPayloadGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.not?.const === 'COMPLETED'
          && jobCondition?.result?.required?.includes('recorderRenderResult')
          && result?.not?.required?.includes('recorderRenderResult');
      });
      const nonRenderPayloadGuard = p1AllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const result = variant.then?.properties?.job?.properties?.result;
        return jobCondition?.jobType?.not?.const === 'RENDER'
          && jobCondition?.result?.required?.includes('recorderRenderResult')
          && result?.not?.required?.includes('recorderRenderResult');
      });
      const openapiObservedAllOf = openapi?.components?.schemas?.MediaCanonicalInspectJobObserved?.allOf ?? [];
      const openapiPublishedGuard = openapiObservedAllOf.some(variant => {
        const jobCondition = variant.if?.properties?.job?.properties;
        const finality = variant.if?.properties?.readObservation?.properties?.effectFinality;
        return jobCondition?.jobType?.const === 'RENDER'
          && jobCondition?.status?.const === 'COMPLETED'
          && finality?.const === 'PUBLISHED'
          && variant.then?.properties?.job?.properties?.result?.$ref
            === '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection'
          && variant.else?.properties?.job?.properties?.result?.not?.$ref
            === '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection';
      });
      const openapiResultVariants = openapi?.components?.schemas?.MediaCanonicalInspectJobResult?.oneOf ?? [];
      const openapiWithheld = openapi?.components?.schemas?.MediaCanonicalInspectJobRenderResultWithheld;
      const openapiAbsent = openapi?.components?.schemas?.MediaCanonicalInspectJobResultNotPresent;
      const openapiPublished = openapi?.components?.schemas?.MediaCanonicalInspectJobRecorderResultProjection;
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
        || !published || !((published.required ?? []).includes('recorderRenderResult')
          && (published.required ?? []).includes('outputVersionRefs'))
        || !openapiRenderCondition || openapiRenderCondition.then?.properties?.artifactId?.const !== ''
        || openapiNonRenderCondition?.then?.properties?.artifactId?.minLength !== 1
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobRenderResultWithheld')
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobResultNotPresent')
        || !openapiResultVariants.some(variant => variant.$ref === '#/components/schemas/MediaCanonicalInspectJobRecorderResultProjection')
        || !closedObject(openapiWithheld) || openapiWithheld.properties?.disposition?.const !== 'RENDER_RESULT_WITHHELD'
        || openapiWithheld.properties?.reason?.const !== 'PUBLISHED_FINALITY_NOT_ESTABLISHED'
        || !closedObject(openapiAbsent) || openapiAbsent.properties?.disposition?.const !== 'RESULT_NOT_PRESENT'
        || !closedObject(openapiPublished)
        || !openapiPublished.required?.includes('recorderRenderResult')
        || !publishedFinalityGuard || !nonPublishedPayloadGuard || !nonRenderPayloadGuard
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
