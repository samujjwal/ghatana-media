// Source-only PDP-3 Recorder/Studio consistency checker. Not a phase/Build gate.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseDocument } from 'yaml';

const defaultRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const paths = {
  "p0": ".product-experience/pdp-0-product-truth/recorder-studio-extension.yaml",
  "req": ".product-experience/pdp-0-product-truth/requirements.yaml",
  "p1": ".product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml",
  "p1Operations": ".product-experience/pdp-1-domain-data/operations.yaml",
  "p2": ".product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml",
  "p3": ".product-experience/pdp-3-product-experience/recorder-studio-experience.yaml",
  "journeys": ".product-experience/pdp-3-product-experience/journey-registry.yaml",
  "screens": ".product-experience/pdp-3-product-experience/screen-registry.yaml",
  "templates": ".product-experience/pdp-2-design-interface-system/gui/templates/catalog.yaml",
  "layouts": ".product-experience/pdp-2-design-interface-system/gui/layout.yaml",
  "recipes": ".product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml",
  "identities": ".product-experience/artifact-identities.yaml",
  "components": ".product-experience/pdp-2-design-interface-system/component-contracts.yaml",
  "registry": ".product-experience/surface-registry.yaml",
  "topology": ".product-experience/surfaces/media-physical-topology.v1.json"
};
const uniqueSet = xs => new Set(xs).size === xs.length;
const sameIds = (a,b) => Array.isArray(a) && Array.isArray(b) && a.length===b.length && uniqueSet(a) && uniqueSet(b) && a.every(x=>b.includes(x));
const lowerGroup = id => typeof id==='string' ? id.match(/profile\.([a-z0-9]+)\.v1$/u)?.[1]?.toUpperCase() : undefined;
export function verifyRecorderStudioExperience({ root=defaultRoot, overrides={} }={}) {
  const errors=[]; const fail = s=>errors.push(s);
  const sources={};
  for (const [k,filename] of Object.entries(paths)) {
    try {
      const raw=Object.hasOwn(overrides,k) ? overrides[k] : fs.readFileSync(path.join(root,filename),'utf8');
      if(k==='topology') {
        sources[k]=JSON.parse(raw);
      } else {
        const parsed=parseDocument(raw,{uniqueKeys:true,strict:true});
        if(parsed.errors.length) {
          for(const error of parsed.errors)fail(k+': invalid or duplicate YAML: '+error.message);
        } else sources[k]=parsed.toJS();
      }
    } catch(error) {fail(k+': unreadable source: '+error.message);}
  }
  const screenContractRows=[];
  const screenContractsDirectory='.product-experience/pdp-3-product-experience/screen-contracts';
  try {
    const directory=path.join(root,screenContractsDirectory);
    const files=fs.readdirSync(directory).filter(file=>file.endsWith('.yaml')).sort();
    for(const file of files) {
      try {
        const parsed=parseDocument(fs.readFileSync(path.join(directory,file),'utf8'),{uniqueKeys:true,strict:true});
        if(parsed.errors.length) {
          for(const error of parsed.errors)fail('screen-contracts/'+file+': invalid or duplicate YAML: '+error.message);
        } else screenContractRows.push({file,document:parsed.toJS()});
      } catch(error) {fail('screen-contracts/'+file+': unreadable source: '+error.message);}
    }
  } catch(error) {fail('screen-contracts: unreadable directory: '+error.message);}
  if(errors.length)return { errors, stats:{sourceDocumentsValid:false} };
  const {p0,p1,p1Operations,p2,p3,req,journeys,screens,templates,layouts,recipes,identities,components,registry,topology}=sources;
  if(!p0 || !p1 || !p1Operations || !p2 || !p3 || !req || !journeys || !screens || !templates || !layouts || !recipes || !identities || !components || !registry || !topology) {
    return {errors:['Missing source document contents'],stats:{sourceDocumentsValid:false}};
  }
  const pxd288DecisionRef='.product-experience/decision-log.md#pxd-288--bind-final-recorder-rendering-to-the-existing-governed-render-job-operation';
  const pxd288Operation='media.operation.action.submit-render';
  const pxd288Mapping=(p3.stepOperationBindingSemantics?.scopedOwnerMappings??[])
    .find(x=>x.decisionRef===pxd288DecisionRef);
  const pxd288Flow=(p3.flowContracts??[]).find(x=>x.id==='media.recorder.p3.flow.pipe.v1');
  const pxd288Readback=pxd288Mapping?.transportBinding?.exactReadback;
  const pxd288Steps=pxd288Flow?.stepContracts??[];
  const pxd288ResultSpecialization=(p1Operations.ownerDefinedOperationContracts?.records??[])
    .find(x=>x.id===pxd288Operation)?.recorderOutputResultSpecialization;
  if(!pxd288Mapping || !sameIds(pxd288Mapping.appliesTo??[],[
      'media.recorder.p3.flow.pipe.v1','media.recorder.p3.step.037.v1','media.recorder.p3.step.039.v1']) ||
     pxd288Mapping.selectedExistingOperationRef!==pxd288Operation ||
     pxd288Mapping.selectedOperationSourceRef!=='.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render' ||
     pxd288Mapping.projectBackedTimelinePlanRef!=='.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.resolved-plan/recorderFinalRenderBinding/projectBackedTimelinePlan' ||
     pxd288Mapping.creditSlateRuleRef!=='.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.resolved-plan/recorderFinalRenderBinding/projectBackedTimelinePlan/creditSlate' ||
     !pxd288Mapping.creditDurationAnchor?.includes('exact VIDEO sequence end') ||
     !pxd288Mapping.creditDurationAnchor?.includes('cannot extend the sequence') ||
     pxd288Mapping.renderProfileCandidateRef!=='.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1/devOnlyCandidate' ||
     pxd288Mapping.profileDigestRuleRef!=='.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#derivedValueObjects/@id=media.recorder.value.render-profile.v1/devOnlyCandidate/canonicalVersionAndConfigurationDigest' ||
     pxd288Mapping.jobSnapshotInputEqualityRef!=='.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#objects/@id=media.recorder.production-run/finalRenderPlanBinding/durableJobSnapshot/inputEquality' ||
     pxd288Mapping.requiredCompanionArtifactsRef!=='.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#objects/@id=media.recorder.production-run/finalRenderPlanBinding/durableJobSnapshot/requiredCompanionArtifacts' ||
     pxd288Mapping.companionResultRef!=='.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/recorderOutputResultSpecialization/companionArtifacts' ||
     !pxd288Mapping.timelineRoleMapping?.includes('VIDEO=capture-source-version') ||
     !pxd288Mapping.timelineRoleMapping?.includes('OVERLAY.semanticRole=CREDIT') ||
     !pxd288Mapping.sceneRunDisposition?.includes('Empty for timeline-only plans') ||
     !pxd288Mapping.sceneRunDisposition?.includes('never synthesize') ||
     !pxd288Mapping.profileAndTimeDisposition?.includes('exact rational STORY times') ||
     !pxd288Mapping.profileAndTimeDisposition?.includes('NOT_ADMITTED') ||
     !pxd288Mapping.profileAndTimeDisposition?.includes('without rounding') ||
     pxd288Mapping.transportBinding?.outerOperationRef!=='media.operation.job.submit.v1' ||
     pxd288Mapping.transportBinding?.outerOperationVersion!==1 ||
     pxd288Mapping.transportBinding?.canonicalHttpOperation?.method!=='POST' ||
     pxd288Mapping.transportBinding?.canonicalHttpOperation?.path!=='/api/v2/jobs' ||
     pxd288Mapping.transportBinding?.targetOperationRef!==pxd288Operation ||
     pxd288Mapping.transportBinding?.targetOperationVersion!==1 ||
     !pxd288Mapping.transportBinding?.requestTransportShape?.includes('typedInputs equals the exact ordered artifact-version identities in directRequestFields.sourceSnapshot.artifactVersionRefs') ||
     pxd288Mapping.transportBinding?.typedRequestSchemaRef!=='.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/requestSchema' ||
     pxd288Mapping.transportBinding?.runtimeAdmission!=='NOT_ADMITTED' ||
     pxd288Flow?.decisionRef!==pxd288DecisionRef ||
     pxd288Flow?.selectedOperationRef!==pxd288Operation ||
     pxd288Flow?.operationSelectionStatus!=='STEP_PRIMARY_PROPOSAL_NOT_OWNER_OR_RUNTIME_ADMITTED' ||
     !pxd288Flow?.operationCandidateRefs?.includes(pxd288Operation) ||
     !['037','039'].every(suffix=>pxd288Steps.some(step=>step.id===`media.recorder.p3.step.${suffix}.v1` &&
       step.primaryPdp1OperationRef===pxd288Operation &&
       step.bindingDisposition==='PROPOSED_PRIMARY_OPERATION_NOT_RUNTIME_ADMITTED')) ||
     pxd288Readback?.operationRef!=='media.operation-slice.inspect-job' ||
     pxd288Readback?.operationVersion!==1 ||
     pxd288Readback?.canonicalHttpOperation?.method!=='GET' ||
     pxd288Readback?.canonicalHttpOperation?.path!=='/api/v2/jobs/{jobId}' ||
     pxd288Readback?.resultPath!=='job.result.recorderRenderResult' ||
     pxd288Readback?.companionArtifactsRef!=='.product-experience/pdp-1-domain-data/operations.yaml#ownerDefinedOperationContracts/records/@id=media.operation.action.submit-render/recorderOutputResultSpecialization/companionArtifacts' ||
     !pxd288Readback?.predicate?.includes('exactly one playable outputVersionRef') ||
     !pxd288Readback?.predicate?.includes('immutable host-derived requiredCompanionArtifacts snapshot') ||
     !pxd288Readback?.predicate?.includes('sidecar is not an outputVersionRef or playable slot') ||
     !pxd288Readback?.predicate?.includes('current per-source rights') ||
     !pxd288Readback?.predicate?.includes('PUBLISHED') ||
     !pxd288ResultSpecialization?.expectedOutputSet?.playableOutputVersionRefs?.includes('exactly-one-final-playable-MP4-artifact-version-only') ||
     !pxd288ResultSpecialization?.exactResultBindings?.companionArtifacts?.includes('otherwise-exactly-one-CAPTION_WEBVTT_SIDECAR'))
    fail('PXD-288 PDP3 flow must bind existing submit-render admission and exact job readback without runtime admission');
  const requiredIdentities=[
    ['.product-experience/pdp-0-product-truth/recorder-studio-extension.yaml','ART-P0-RECORDER-STUDIO-EXTENSION','PRODUCT_TRUTH_AUTHORITY'],
    ['.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml','ART-P1-RECORDER-STUDIO-CONTRACTS','DOMAIN_DATA_AUTHORITY'],
    ['.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml','ART-P2-RECORDER-STUDIO-INTERFACE','DESIGN_INTERFACE_AUTHORITY'],
    ['.product-experience/pdp-3-product-experience/recorder-studio-experience.yaml','ART-P3-RECORDER-STUDIO-EXPERIENCE','PRODUCT_EXPERIENCE_AUTHORITY'],
  ];
  const identityEntries=identities.records??[];
  for(const [sourcePath,sourceId,authorityClass] of requiredIdentities){
    const entry=identityEntries.filter(x=>x.path===sourcePath);
    if(entry.length!==1 || entry[0].artifactId!==sourceId || entry[0].authorityClass!==authorityClass)
      fail('missing or misclassified Recorder Studio manifest identity '+sourcePath);
  }
  if(!uniqueSet(identityEntries.map(x=>x.path)) || !uniqueSet(identityEntries.map(x=>x.artifactId)))
    fail('canonical artifact identities contain duplicate paths or IDs');
  const expectedSurfaces=p0.surfaces??[];
  const surfaceDefs=p3.surfaceExperiences??[];
  if(!sameIds(surfaceDefs.map(x=>x.surfaceId),expectedSurfaces.map(x=>x.id)))
    fail('PDP3 logical surface identities differ from PDP0');
  for(const source of expectedSurfaces) {
    const p=surfaceDefs.find(x=>x.surfaceId===source.id);
    const interfaceDef=(p2.surfaceInterfaces??[]).find(x=>x.surfaceId===source.id);
    if(!p || p.parentSurfaceId!==source.parent || p.channel!==source.channel ||
       p.pdp2Kind!==interfaceDef?.kind || p.hostAdapterStatus!=='CONTRACT_ONLY_NOT_ADMITTED')
      fail(source.id+': parent/channel/interface/runtime-admission mismatch');
    const inRegistry=(registry.surfaces??[]).find(x=>x.surfaceId===source.id);
    const inCrosswalk=(topology.consumerCrosswalk??[]).find(x=>x.surfaceId===source.id);
    const requiredContracts=[paths.p0,paths.p1,paths.p2,paths.p3];
    if(!inRegistry || inRegistry.parentSurfaceId!==source.parent ||
       inRegistry.experienceAuthority!==paths.p3 ||
       inRegistry.implementationStatus!=='SOURCE_ONLY' ||
       !inCrosswalk || inCrosswalk.parentSurfaceId!==source.parent ||
       !sameIds(inCrosswalk.sourceContracts??[],requiredContracts) ||
       inCrosswalk.bindingState==='DEPLOYED' || inCrosswalk.bindingState==='QUALIFIED')
      fail(source.id+': PDP3 surface authority/crosswalk/parent binding is missing or falsely admitted');
  }
  const cases=req.recorderStudioProfile?.acceptanceClauses??[];
  const canonical=new Map(cases.map(x=>[x.id,x]));
  const features=p0.featureProfiles??[];
  const flows=p3.flowContracts??[];
  const groupP1=p1.pdp0CaseOperationCrosswalk?.groups??[];
  const groupP2=p2.pdp0AcceptanceCaseProjection?.groups??[];
  const operationRecords=p1.canonicalOperationProposals?.records??[];
  // Some PDP-3 candidates are existing canonical owner operations, not Recorder Studio-local proposals.
  const ownerOperationRecords=p1Operations.ownerDefinedOperationContracts?.records??[];
  const ownerOperationById=new Map(ownerOperationRecords.map(x=>[x.id,x]));
  const operations=new Set([...operationRecords.map(x=>x.id),...ownerOperationRecords.map(x=>x.id)]);
  const operationById=new Map(operationRecords.map(x=>[x.id,x]));
  if(!sameIds(flows.map(x=>x.sourceProfileRef),features.map(x=>x.id)))
    fail('PDP3 flows must exactly cover the sixteen canonical PDP0 feature profiles');
  if(flows.length!==16||cases.length!==84||features.length!==16)
    fail('Recorder Studio scoped source denominators drifted');
  const allSteps=[];
  let exactOperationSteps=0, explicitNonInvocationSteps=0;
  const bindingPolicy=p3.stepOperationBindingSemantics??{};
  const allowedEvidence=bindingPolicy.allowedEvidenceClasses??[];
  if(bindingPolicy.stepOperationStatus!=='PDP3_AUTHOR_SELECTION_ONLY_PENDING_OWNER_OPERATION_ADMISSION' ||
     !Array.isArray(allowedEvidence) || allowedEvidence.length<15 || !uniqueSet(allowedEvidence))
    fail('PDP3 step operation selection policy or evidence taxonomy missing');
  const allowedJourneyIds=new Set((journeys.journeys??[]).map(x=>x.id));
  // PDP-3 records 41 authored baseline views plus six lane-specific views;
  // those 47 identities each have one canonical contract, while the job-family
  // artifact is a separate specialization of the existing job-status view.
  const baselineScreenIds=(screens.screens??[]).map(x=>x.id);
  const laneScreenIds=(screens.laneViews??[]).map(x=>x.id);
  const canonicalScreenIds=[...baselineScreenIds,...laneScreenIds];
  const canonicalScreenContracts=screenContractRows
    .filter(row=>row.file!=='artifact-verification-job-family.yaml')
    .map(row=>row.document);
  const canonicalScreenContractIds=canonicalScreenContracts.map(contract=>contract.screenId);
  const jobFamilySpecializations=screenContractRows
    .filter(row=>row.file==='artifact-verification-job-family.yaml')
    .map(row=>row.document);
  const screenCoverage=screens.coverage??{};
  const currentContractObservation=screenCoverage.currentContractObservation??{};
  if(allowedJourneyIds.size!==30 || (journeys.journeys??[]).length!==30 ||
     !uniqueSet(baselineScreenIds) || baselineScreenIds.length!==41 ||
     !uniqueSet(laneScreenIds) || laneScreenIds.length!==6 ||
     laneScreenIds.some(id=>baselineScreenIds.includes(id)) ||
     !uniqueSet(canonicalScreenIds) || canonicalScreenIds.length!==47 ||
     !uniqueSet(canonicalScreenContractIds) || canonicalScreenContractIds.length!==47 ||
     !sameIds(canonicalScreenContractIds,canonicalScreenIds) ||
     canonicalScreenContracts.length!==47 || screenContractRows.length!==48 ||
     jobFamilySpecializations.length!==1 ||
     screenCoverage.requiredBaselineViewCount!==41 ||
     screenCoverage.authoredBaselineViewProposalCount!==41 ||
     screenCoverage.acceptedBaselineViewContractCount!==0 ||
     screenCoverage.authoredLaneSpecificViewProposalCount!==6 ||
     currentContractObservation.canonicalScreenContractCount!==47 ||
     currentContractObservation.status!=='source-inventory-only; semantic-acceptance-pending')
    fail('historical PDP3 journey/screen inventory has drifted from the proposed successor reference');
  const jobFamily=jobFamilySpecializations[0];
  if(jobFamily?.schemaVersion!=='media.job-view-specialization.v1' ||
     jobFamily?.productId!=='media' ||
     jobFamily?.screenRef!=='media.view.job-status' ||
     jobFamily?.specializationId!=='media.job-family.artifact-verification' ||
     !String(jobFamily?.status??'').includes('proposal') ||
     !String(jobFamily?.status??'').includes('verification-owner-contract-pending') ||
     !canonicalScreenIds.includes(jobFamily?.screenRef))
    fail('the single artifact-verification job-family specialization must remain a proposal on the canonical job-status view');
  for(const flow of flows) {
    const profile=features.find(x=>x.id===flow.sourceProfileRef);
    if(!profile)continue;
    const groupId=lowerGroup(profile.id);
    const g1=groupP1.find(x=>x.groupId===groupId);
    const g2=groupP2.find(x=>x.id==='media.recorder.p2.group.'+String(groupId??'').toLowerCase()+'.v1');
    const steps=flow.stepContracts??[];
    if(!groupId || flow.sourceFeatureGroup!==groupId || flow.surfaceId!==profile.ownerSurface || 
      !g1 || !g2 || flow.pdp2InterfaceGroupRef!==g2.id || g2.surfaceId!==flow.surfaceId)
      fail(flow.id+': feature/owner/PDP1/PDP2 group mismatch');
    if(!sameIds(steps.map(x=>x.acceptanceCaseRef),profile.acceptanceCaseRefs??[]))
      fail(flow.id+': case-step coverage mismatch');
    if(!Array.isArray(flow.reuseExistingJourneyRefs) || flow.reuseExistingJourneyRefs.length===0 ||
       !flow.reuseExistingJourneyRefs.every(x=>allowedJourneyIds.has(x)))
      fail(flow.id+': missing or invented existing PDP3 journey reference');
    if(flow.operationSelectionStatus!=='STEP_PRIMARY_PROPOSAL_NOT_OWNER_OR_RUNTIME_ADMITTED' ||
       flow.stepDisposition!=='DEFINITION_ONLY_STEP_DISPATCH_UNBOUND_NOT_ADMITTED' ||
       flow.consequencePolicy!=='DENIAL_UNAVAILABLE_ABSTAINED_AND_UNKNOWN_OUTCOME_NEVER_SUCCESS')
      fail(flow.id+': step operation admission or safety not proven');
    if(flow.caseOracleMode!=='LIVE_CANONICAL_PDP0_GIVEN_WHEN_THEN_REJECTION_BY_ACCEPTANCE_CASE_REF')
      fail(flow.id+': canonical case authority must remain the owning PDP0 register');
    if(!sameIds(flow.operationCandidateRefs??[],g1?.proposedPdp1OperationRefs??[]) ||
       !sameIds(flow.operationCandidateRefs??[],g2?.pdp1OperationRefs??[]) ||
       !(flow.operationCandidateRefs??[]).every(x=>operations.has(x)))
      fail(flow.id+': proposed operation candidates drifted from PDP1 and PDP2');
    for(const [index,step] of steps.entries()) {
      allSteps.push(step);
      const source=canonical.get(step.acceptanceCaseRef);
      if(!source || source.surfaceId!==flow.surfaceId || source.group!==groupId || step.order!==index+1)
        fail(step.id+': case step does not match canonical source order/ownership');
      const validCaseId = /^MEDIA-REC-P0-AC-[0-9]{3}$/u.test(String(step.acceptanceCaseRef));
      if(!validCaseId || step.id!=='media.recorder.p3.step.'+step.acceptanceCaseRef.slice(-3)+'.v1')
        fail(String(step.id)+': step identity must derive from canonical acceptance case ID');
      if(!source || !['given','when','then','rejection'].every(k=>typeof source[k]==='string' && source[k].trim()))
        fail(String(step.id)+': canonical PDP0 positive and negative oracles are incomplete');
      if(!allowedEvidence.includes(step.requiredSourceEvidenceClass))
        fail(String(step.id)+': missing or unrecognized source evidence class');
      if(step.bindingDisposition==='PROPOSED_PRIMARY_OPERATION_NOT_RUNTIME_ADMITTED') {
        exactOperationSteps++;
        const operation=operationById.get(step.primaryPdp1OperationRef);
        const ownerOperation=ownerOperationById.get(step.primaryPdp1OperationRef);
        const ownerScopeStatus=String(ownerOperation?.scopeStatus??'');
        const ownerScopeStatusParts=ownerScopeStatus.split(';').map(value=>value.trim()).filter(Boolean);
        const ownerRuntimeNotAdmitted=ownerScopeStatusParts.some(value =>
          value==='runtime-NOT_ADMITTED' || value==='transport/runtime-NOT_ADMITTED');
        const ownerRuntimeAdmitted=ownerScopeStatusParts.some(value =>
          value==='runtime-ADMITTED' || value==='transport/runtime-ADMITTED');
        const localOperationMatches=Boolean(operation &&
          operation.runtimeStatus==='NOT_ADMITTED' &&
          operation.effectBoundary===step.inheritedEffectBoundary);
        const ownerRenderOperationMatches=Boolean(ownerOperation &&
          ownerOperation.operationKind==='COMMAND' &&
          ownerOperation.contractVersion===1 &&
          ownerRuntimeNotAdmitted && !ownerRuntimeAdmitted &&
          ownerOperation.recorderFinalRenderBinding?.operationIdentity===ownerOperation.id &&
          ownerOperation.recorderFinalRenderBinding?.decisionRef===
            '.product-experience/decision-log.md#pxd-288--bind-final-recorder-rendering-to-the-existing-governed-render-job-operation' &&
          ownerOperation.recorderFinalRenderBinding?.requestMapping?.admittedOperationRef===ownerOperation.id &&
          step.inheritedEffectBoundary==='CANONICAL_PRODUCT_STATE_CHANGE');
        if(!(flow.operationCandidateRefs??[]).includes(step.primaryPdp1OperationRef) ||
           !(localOperationMatches || ownerRenderOperationMatches) ||
           !['OBSERVATION_ONLY','LOCAL_CANDIDATE_OR_DRAFT','CANONICAL_PRODUCT_STATE_CHANGE','GOVERNED_EXTERNAL_REQUEST'].includes(step.inheritedEffectBoundary))
          fail(String(step.id)+': exact operation choice is not a matching unadmitted PDP1 candidate');
        if(!sameIds(Object.keys(step),[
          'id','acceptanceCaseRef','order','bindingDisposition','primaryPdp1OperationRef',
          'inheritedEffectBoundary','requiredSourceEvidenceClass']))
          fail(String(step.id)+': source acceptance and operation meaning must not be shadowed per step');
      } else if(step.bindingDisposition==='NO_DIRECT_RECORDER_OPERATION') {
        explicitNonInvocationSteps++;
        if(typeof step.noDirectInvocationReason!=='string' || step.noDirectInvocationReason.trim().length<25)
          fail(String(step.id)+': explicit no-operation disposition needs a case-specific reason');
        if(!sameIds(Object.keys(step),[
          'id','acceptanceCaseRef','order','bindingDisposition','noDirectInvocationReason',
          'requiredSourceEvidenceClass']))
          fail(String(step.id)+': non-invocation cannot smuggle in a product operation or effect');
      } else {
        fail(String(step.id)+': missing explicit step operation or no-direct-invocation disposition');
      }
    }
  }
  if(cases.length!==84 || !sameIds(allSteps.map(x=>x.acceptanceCaseRef),cases.map(x=>x.id)) ||
     !uniqueSet(allSteps.map(x=>x.id)))
    fail('PDP3 acceptance-case step coverage is not one-to-one 84 of 84');
  if(exactOperationSteps!==63 || explicitNonInvocationSteps!==21 ||
     exactOperationSteps+explicitNonInvocationSteps!==allSteps.length ||
     p3.population?.exactProposedPrimaryOperationSteps!==exactOperationSteps ||
     p3.population?.explicitNonInvocationSteps!==explicitNonInvocationSteps)
    fail('Recorder Studio 63 proposed operations and 21 non-invocations have drifted');
  const manual=p2.manualOperationParity?.operations??[];
  const editPaths=p3.manualEditExperience?.editPaths??[];
  if(!sameIds(editPaths.map(x=>x.kind),manual.map(x=>x.kind)) || editPaths.length!==52)
    fail('PDP3 edit path does not match all 52 PDP2/PDP1 manual operation kinds');
  const p1Kinds=(p1.objects??[]).find(x=>x.id==='media.recorder.edit-operation')?.operationKinds??[];
  if(!sameIds(editPaths.map(x=>x.kind),p1Kinds))
    fail('PDP3 manual edit paths differ from canonical PDP1 discriminants');
  if(p3.manualEditExperience?.runtimeAdmission!=='NOT_ADMITTED' ||
     p3.manualEditExperience?.parityAndUndoPolicy!=='EACH_CANONICAL_KIND_REQUIRES_SOURCE_REVISION_CAS_KEYBOARD_TEXT_CLI_SDK_API_EQUIVALENCE_AND_LOCK_PRESERVING_INVERSE')
    fail('PDP3 manual editing must not claim runtime admission or weaken parity/undo policy');
  for(const e of editPaths) {
    const origin=manual.find(x=>x.kind===e.kind);
    if(!origin || e.pdp2CanonicalIntentRef!==origin.cliSdkApiIntent ||
       e.pdp2EditorArea!==origin.gui || e.owningProjectMutation!==origin.owningProjectMutation ||
       e.expectedRevisionRequired!==true)
      fail(e.kind+': manual edit identity, editor parity or revision guard drifted');
    const fields=['kind','pdp2CanonicalIntentRef','pdp2EditorArea','owningProjectMutation','expectedRevisionRequired'];
    if(e.kind==='title' || e.kind==='credits' || e.kind==='narration') {
      fields.push('producerBindingRef','producerOutcome');
      const expectedRef=`.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml#manualOperationParity/operations/@kind=${e.kind}/producerBindingRef`;
      const expectedSource=e.kind==='narration'
        ? '/@id=media.recorder.value.audio-narration.v1/recorderSourceBinding'
        : '/@id=media.recorder.edit-operation/creditTitleSourceBinding';
      const pendingOutcome=e.kind==='narration'
        ? 'pending until an exact registered audio version, current rights and source-time mapping'
        : 'pending until an exact registered artifact and current rights';
      if(e.producerBindingRef!==expectedRef ||
         !origin?.producerBindingRef?.endsWith(expectedSource) ||
         !e.producerOutcome?.includes(pendingOutcome))
        fail(e.kind+': producer binding or pending outcome drifted');
    }
    if(e.kind==='credits') {
      fields.push('slatePreparationProfileRef');
      const profileRef='.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml#canonicalOperationProposals/records/@id=media.recorder.operation.scene.compile.v1/creditSlateCandidatePreparation';
      const projectionRef='.product-experience/pdp-2-design-interface-system/recorder-studio-interface.yaml#manualOperationParity/operations/@kind=credits/slatePreparationProfileRef';
      if(origin?.slatePreparationProfileRef!==profileRef || e.slatePreparationProfileRef!==projectionRef)
        fail('credits: static slate candidate projection drifted');
    }
    if(!sameIds(Object.keys(e),fields))
      fail(e.kind+': duplicated manual semantic authority or runtime status');
  }
  const pages=p3.productionStudioWorkspace?.pages??[];
  const workspace=p2.productionStudioNavigation?.workspace??[];
  const declaredGui=(p2.surfaceInterfaces??[]).find(x=>x.surfaceId==='media.surface.production-studio')?.pages??[];
  if(!sameIds(workspace,declaredGui) || !sameIds(pages.map(x=>x.pdp2WorkspaceKey),workspace) ||
     !uniqueSet(pages.map(x=>x.id)) ||
     pages.length!==13)
    fail('PDP2 Studio page inventory and PDP3 scoped workspace differ');
  const p2PageContracts=p2.productionStudioPageCompositionContracts?.pages??[];
  const p2StudioSurface=(p2.surfaceInterfaces??[]).find(x=>x.surfaceId==='media.surface.production-studio');
  const p2StudioComponents=(p2.recorderStudioComponentCompositions?.surfaceContracts??[])
    .find(x=>x.surfaceId==='media.surface.production-studio')?.components??[];
  const componentIds=(components.components??[]).map(x=>x.id);
  const existingScreenIds=canonicalScreenIds;
  if(p2PageContracts.length!==13 || !sameIds(p2PageContracts.map(x=>x.workspaceKey),workspace))
    fail('PDP2 page composition inventory must match all 13 Studio workspace keys');
  if(!sameIds(canonicalScreenContractIds,existingScreenIds))
    fail('canonical screen baseline must remain unchanged until new candidate admission');
  let reusePageCount=0, newPageCount=0;
  const proposedNewIds=[];
  for(const page of pages) {
    if(!page.semanticIntent || !page.id?.endsWith('.'+page.pdp2WorkspaceKey+'.v1'))
      fail(String(page.id)+': workspace page must retain a named, unique semantic intent');
    if(page.canonicalScreenBinding!=='UNBOUND_PROPOSAL' || page.implementationStatus!=='SOURCE_ONLY' ||
       page.designChainBindingStatus!=='SOURCE_VERIFIED_REUSE_PROPOSAL_SCREEN_INSTANCE_NOT_ADMITTED')
      fail(page.id+': proposed workspace page must not claim canonical screen or implementation admission');
    const template=(templates.templates??[]).find(x=>x.id===page.templateId);
    const layout=(layouts.layouts??[]).find(x=>x.id===page.layoutId);
    const recipe=(recipes.recipes??[]).find(x=>x.id===page.recipeId);
    if(!template || !layout || !recipe ||
       !template.recipeRefs?.includes(page.recipeId) ||
       !template.compatibleLayoutRefs?.includes(page.layoutId) ||
       !layout.compatibleTemplateRefs?.includes(page.templateId) ||
       recipe.templateRef!==page.templateId)
      fail(page.id+': Studio design chain lacks exact compatible template/layout/recipe authority');
    const composition=p2PageContracts.find(x=>x.workspaceKey===page.pdp2WorkspaceKey);
    if(!composition || composition.proposedPdp3WorkspaceId!==page.id ||
       composition.templateRef!==page.templateId ||
       composition.layoutRef!==page.layoutId ||
       composition.recipeRef!==page.recipeId ||
       composition.admission!=='DESIGN_SOURCE_ONLY_NOT_CANONICAL_SCREEN')
      fail(page.id+': PDP2 page composition differs from PDP3 proposed design chain');
    if(!composition || !sameIds(composition.requiredStates??[],p2StudioSurface?.states??[]))
      fail(page.id+': PDP2 page states differ from canonical Studio interface states');
    const ownedComponents=composition?.componentRefs??[];
    if(ownedComponents.length===0 || !uniqueSet(ownedComponents) ||
       !ownedComponents.every(x=>componentIds.includes(x)&&p2StudioComponents.includes(x)))
      fail(page.id+': PDP2 page components missing from existing Studio and Media component authority');
    if(!Array.isArray(composition?.acceptanceCaseRefs) ||
       !composition.acceptanceCaseRefs.length || !uniqueSet(composition.acceptanceCaseRefs) ||
       !composition.acceptanceCaseRefs.every(id=>canonical.has(id)))
      fail(page.id+': PDP2 workspace must bind to real, distinct Recorder acceptance cases');
    for(const name of ['wideIntent','narrowIntent','keyboardAndTextEquivalent','headlessEquivalent','denialAndUnknownRecovery']){
      if(typeof composition?.[name]!=='string' || !composition[name].trim())
        fail(page.id+': PDP2 page missing semantic, accessibility or denial behavior '+name);
    }
    const declaredReuse=page.candidateCanonicalScreenRefs;
    const reuse=Array.isArray(declaredReuse)?declaredReuse:[];
    if(!Array.isArray(declaredReuse) || !uniqueSet(reuse) ||
       !reuse.every(ref=>existingScreenIds.includes(ref)) || !page.unresolvedScreenBehavior?.trim())
      fail(page.id+': invalid or ungrounded existing-screen reuse proposal');
    if(page.screenReuseDisposition==='EXISTING_VIEW_SPECIALIZATION_REQUIRED_NOT_ADMITTED') {
      reusePageCount++;
      if(reuse.length===0 || page.proposedNewScreenIntentId)
        fail(page.id+': existing screen reuse cannot mint unregistered screen IDs');
    } else if(page.screenReuseDisposition==='NEW_SCREEN_CANDIDATE_REQUIRED_NOT_REGISTERED') {
      newPageCount++;
      if(reuse.length!==0 || page.proposedNewScreenIntentId!=='media.recorder.p3.screen.interactive-authoring.candidate.v1' ||
         page.pdp2WorkspaceKey!=='interactive-authoring' ||
         existingScreenIds.includes(page.proposedNewScreenIntentId))
        fail(page.id+': unadmitted interactive-authoring screen candidate is not isolated');
      if(page.proposedNewScreenIntentId)proposedNewIds.push(page.proposedNewScreenIntentId);
    } else {
      fail(page.id+': invalid screen reuse disposition');
    }
  }
  if(reusePageCount!==12 || newPageCount!==1 || !uniqueSet(proposedNewIds))
    fail('Recorder Studio 12 reuse vs 1 unadmitted new-screen candidate scope drifted');
  const candidateDefs=p3.pdp3ScreenCandidates;
  const candidateRecords=candidateDefs?.records??[];
  const authoringWorkspace=pages.find(p=>p.pdp2WorkspaceKey==='interactive-authoring');
  const p2AuthoringPage=p2PageContracts.find(p=>p.workspaceKey==='interactive-authoring');
  if(candidateDefs?.status!=='PROPOSED_UNREGISTERED_NO_CANONICAL_SCREEN_CLAIM' ||
     candidateDefs?.proposedCount!==1 || candidateRecords.length!==1)
    fail('unadmitted interactive screen candidate definition census and status missing');
  const candidate=candidateRecords[0];
  if(!candidate || candidate.id!==authoringWorkspace?.proposedNewScreenIntentId ||
     candidate.ownerSurfaceId!=='media.surface.production-studio' ||
     candidate.workspaceRef!==authoringWorkspace?.id ||
     candidate.canonicalScreenRegistryStatus!=='NOT_REGISTERED' ||
     candidate.implementationAdmission!=='NOT_ADMITTED' ||
     candidate.routeStatus!=='NO_PUBLIC_ROUTE_OR_DEPLOYED_VIEW' ||
     existingScreenIds.includes(candidate.id))
    fail('unadmitted interactive screen candidate cannot claim public route or canonical screen');
  const caseRefs=['MEDIA-REC-P0-AC-050','MEDIA-REC-P0-AC-051','MEDIA-REC-P0-AC-052','MEDIA-REC-P0-AC-053'];
  const candidateOps=['media.recorder.operation.edit.commit.v1','media.recorder.operation.interactive.package.v1'];
  const candidateValues=['media.recorder.value.interactive-graph.v1','media.recorder.value.interactive-hotspot.v1'];
  const p1Values=new Set((p1.derivedValueObjects??[]).map(x=>x.id));
  if(!sameIds(candidate?.sourceAcceptanceCaseRefs??[],caseRefs) ||
     !sameIds(candidate?.sourceAcceptanceCaseRefs??[],p2AuthoringPage?.acceptanceCaseRefs??[]) ||
     !sameIds(candidate?.proposedPdp1OperationRefs??[],candidateOps) ||
     !candidateOps.every(x=>operations.has(x)) ||
     !sameIds(candidate?.projectedPdp1ValueRefs??[],candidateValues) ||
     !candidateValues.every(x=>p1Values.has(x)))
    fail('unadmitted interactive screen candidate must have exact case/operation bindings');
  const caseInteractions=candidate?.interactionContracts??[];
  if(!sameIds(caseInteractions.map(x=>x.caseRef),caseRefs) ||
     caseInteractions.some(x=>!['authoringIntent','observation','denial','recovery']
        .every(name=>typeof x[name]==='string' && x[name].trim())))
    fail('interactive screen candidate lacks exact positive, denial or recovery interaction contract');
  const authoredFixtures=candidate?.authoredFixtureDefinitions??[];
  const fixtureNames=candidate?.requiredScenarioFixtures??[];
  if(!sameIds(authoredFixtures.map(f=>f.id),fixtureNames) || authoredFixtures.length!==6)
    fail('source-authored interactive fixtures must exactly match six named scenarios');
  for(const fixture of authoredFixtures){
    if(fixture.classification!=='SYNTHETIC_PDP3_DEFINITION_ONLY' ||
       fixture.syntheticProjectAuthority!=='MEDIA_PROJECT_FIXTURE_ONLY_NO_CANONICAL_RUNTIME_WRITER' ||
       fixture.status!=='AUTHORED_NOT_EXECUTED_OR_QUALIFIED' ||
       !(p0.actors??[]).includes(fixture.fixtureActorRef) ||
       !Array.isArray(fixture.acceptanceCaseRefs) || fixture.acceptanceCaseRefs.length===0 ||
       !uniqueSet(fixture.acceptanceCaseRefs) ||
       !fixture.acceptanceCaseRefs.every(x=>canonical.has(x)) ||
       !['setup','action','expected','rejection','expectedFinality'].every(x=>typeof fixture[x]==='string' && fixture[x].trim().length>10))
      fail('interactive fixture '+String(fixture.id)+' has invented actor/case, missing oracle, or false execution status');
  }
  if(!sameIds(candidate?.designStates??[],p2StudioSurface?.states??[]) ||
     !Array.isArray(candidate?.preconditions) || candidate.preconditions.length<4 ||
     !uniqueSet(candidate.preconditions) ||
     !Array.isArray(candidate?.nonhappyConsequences) || candidate.nonhappyConsequences.length<7 ||
     !uniqueSet(candidate.nonhappyConsequences) ||
     typeof candidate?.viewAndOperationDistinction!=='string' ||
     !candidate.viewAndOperationDistinction.includes('never prove a product business mutation') ||
     typeof candidate?.manualRevisionRule!=='string' ||
     !candidate.manualRevisionRule.includes('LOCKED') ||
     typeof candidate?.releaseGate!=='string' || !candidate.releaseGate.includes('rights') ||
     !Array.isArray(candidate?.plannedRegions) || candidate.plannedRegions.length<7 ||
     !uniqueSet(candidate.plannedRegions) ||
     !Array.isArray(candidate?.accessibility) || candidate.accessibility.length<5 ||
     !Array.isArray(candidate?.headlessEquivalent) || candidate.headlessEquivalent.length<5 ||
     !Array.isArray(candidate?.requiredScenarioFixtures) || candidate.requiredScenarioFixtures.length<6 ||
     !uniqueSet(candidate.requiredScenarioFixtures) ||
     candidate?.finality!=='LOCAL_PREVIEW_NOT_PUBLISHED_AND_NEVER_PRODUCT_EFFECT' ||
     candidate?.acceptanceStatus!=='SOURCE_DEFINITION_ONLY_TESTS_AND_INDEPENDENT_REVIEW_NOT_RUN')
    fail('interactive candidate screen lacks accessible headless fixture and nonfinal preview limits');
  const scenarioAuthority=p3.surfaceCaseScenarioContracts??{};
  const scenarioContracts=scenarioAuthority.records??[];
  const scenarioIds=scenarioContracts.map(x=>x.id);
  const scenarioOwners=new Set(scenarioContracts.map(x=>x.ownerSurfaceId));
  if(scenarioAuthority.status!=='PDP3_SOURCE_SCENARIO_DESCRIPTIONS_NOT_EXECUTED_OR_HOST_ADMITTED' ||
     scenarioContracts.length!==7 || !uniqueSet(scenarioIds) || scenarioOwners.size!==4 ||
     p3.population?.scopedExperienceScenarios!==scenarioContracts.length)
    fail('seven Recorder Studio source-only scenario definitions must cover all four logical surfaces');
  for(const scenario of scenarioContracts) {
    if(!expectedSurfaces.some(x=>x.id===scenario.ownerSurfaceId) ||
       !Array.isArray(scenario.sourceAcceptanceCaseRefs) ||
       !scenario.sourceAcceptanceCaseRefs.length || !uniqueSet(scenario.sourceAcceptanceCaseRefs) ||
       !scenario.sourceAcceptanceCaseRefs.every(id=>canonical.get(id)?.surfaceId===scenario.ownerSurfaceId))
      fail(String(scenario.id)+': source-authored scenario contracts lack exact surface ownership');
    if(!Array.isArray(scenario.existingJourneyRefs) ||
       !scenario.existingJourneyRefs.length || !uniqueSet(scenario.existingJourneyRefs) ||
       !scenario.existingJourneyRefs.every(x=>allowedJourneyIds.has(x)))
      fail(String(scenario.id)+': source scenario references nonexistent or duplicated canonical journeys');
    if(!['symbolicInputContract','proposedUserExperience','visibleObservationContract',
         'mandatoryDenialAndRecovery','finalityBoundary'].every(k=>
             typeof scenario[k]==='string' && scenario[k].trim().length>20))
      fail(String(scenario.id)+': missing source-grounded input, positive/negative or finality semantics');
    if(scenario.admission!=='SOURCE_DEFINITION_ONLY_NO_ROUTE_OR_RUNTIME_PROOF' ||
       scenario.verification!=='NOT_RUN')
      fail(String(scenario.id)+': scenario source must not claim a deployed route, accepted film or verified product effect');
  }
  if(p3.status!=='SOURCE_AUTHORED_SUCCESSOR_PENDING_NATIVE_VALIDATION_AND_CURRENTNESS' ||
     p3.explorerProjection?.status!=='SPECIFICATION_ONLY_NOT_VERIFIED' ||
     (p3.nonClaims??[]).indexOf('not-PDP3-dev-complete')<0)
    fail('PDP3 successor cannot claim DEV_COMPLETE, Explorer verification or runtime admission');
  const population=p3.population??{};
  for(const [name,value] of Object.entries({logicalSurfaces:4,featureProfiles:16,acceptanceCaseSteps:84,exactProposedPrimaryOperationSteps:63,explicitNonInvocationSteps:21,manualEditPaths:52,studioWorkspaceProposals:13,scopedExperienceScenarios:7,existingTopLevelJourneysPreserved:30,existingCanonicalScreensPreserved:47,physicalPackagesAdded:0}))
    if(population[name]!==value)fail('declared PDP3 population mismatch: '+name);
  return {errors,stats:{sourceDocumentsValid:true,logicalSurfaces:surfaceDefs.length,flowContracts:flows.length,acceptanceCaseSteps:allSteps.length,exactProposedPrimaryOperationSteps:exactOperationSteps,explicitNonInvocationSteps:explicitNonInvocationSteps,manualEditPaths:editPaths.length,workspaceIntents:pages.length,reusedCanonicalScreenViews:reusePageCount,unregisteredScreenCandidates:newPageCount,baselineScreenViews:baselineScreenIds.length,laneSpecificScreenViews:laneScreenIds.length,canonicalScreenContractIdentities:canonicalScreenContractIds.length,jobFamilySpecializations:jobFamilySpecializations.length,interactiveScreenCaseContracts:caseInteractions.length,interactiveFixtureDefinitions:authoredFixtures.length,scopedExperienceScenarios:scenarioContracts.length}};
}
if(process.argv[1] && path.resolve(process.argv[1])===fileURLToPath(import.meta.url)) {
  const report=verifyRecorderStudioExperience();
  console.log(JSON.stringify(report,null,2));
  if(report.errors.length)process.exitCode=1;
}
