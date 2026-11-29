#!/usr/bin/env node
/**
 * Structural contract drift audit. This intentionally does not turn proposed
 * PDP-1/PDP-3 links into accepted semantic mappings. YAML readers below are
 * narrow source extractors for the repository's authored formats, not YAML
 * parsers or semantic validators.
 */
import { createHash } from "node:crypto";
import { readdirSync, readFileSync, statSync } from "node:fs";
import { createRequire } from "node:module";
import { join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(fileURLToPath(new URL("..", import.meta.url)));
const read = (path) => readFileSync(join(root, path), "utf8");
const requireTools = createRequire(resolve(root, "../ghatana-tools/package.json"));
const { parse: parseYaml } = requireTools("yaml");
const parsedYamlSources = new Map();
const parseYamlSource = (source) => {
  if (!parsedYamlSources.has(source)) parsedYamlSources.set(source, parseYaml(source));
  return parsedYamlSources.get(source);
};

const DEFINITION_ONLY_DEFERRED = "DEFERRED_NOT_REQUIRED_FOR_DEVELOPMENT_COMPLETION";
const TOOL_CONVENTIONS_PATH = ".product-experience/pdp-2-design-interface-system/agent-tools/conventions.yaml";
const OPERATION_REVIEW_PATH = ".product-experience/pdp-1-domain-data/operations-current-source-review.json";

/**
 * A strict parity finding may be dispositioned only when every observed tool
 * has a source-pinned, fail-closed runtime boundary. This is not handler
 * parity: request/result/operation/authority remain explicitly unsupported
 * and the registry must continue to deny execution.
 */
function exactAgentToolNotAdmittedDisposition(input) {
  try {
    const registry = parseYamlSource(input.agentToolRegistry ?? "");
    const conventions = parseYamlSource(input.agentToolConventions ?? "");
    const tools = registry?.tools;
    const contracts = conventions?.mediaOwnedToolDefinitionContracts?.contracts;
    const dispositions = input.agentToolRuntimeDispositions
      ? JSON.parse(input.agentToolRuntimeDispositions)
      : undefined;
    if (!Array.isArray(tools) || tools.length !== 4 || !Array.isArray(contracts) || contracts.length !== 4
      || dispositions?.schemaVersion !== "media.agent-tool-runtime-dispositions.v1"
      || dispositions?.status !== "ALL_TOOLS_NOT_ADMITTED") return false;
    const rows = dispositions.tools;
    if (!Array.isArray(rows) || rows.length !== 4 || new Set(rows.map((row) => row?.toolId)).size !== 4) return false;
    const byId = new Map(rows.map((row) => [row.toolId, row]));
    const boundaryKeys = ["requestMapping", "resultErrorMapping", "operationMapping", "authorityExecution"];
    for (const tool of tools) {
      const row = byId.get(tool.id);
      const contract = contracts.find((item) => item.toolId === tool.id);
      if (!row || !contract || tool.executionAdmitted !== false || contract.runtimeAdmission !== "NOT_ADMITTED"
        || row.handlerSource !== tool.handlerSource || row.handlerSource !== contract.handlerSource
        || row.status !== "NOT_ADMITTED") return false;
      for (const key of boundaryKeys) {
        const boundary = row[key];
        const allowedDisposition = key === "operationMapping" ? "NOT_ADMITTED" : "UNSUPPORTED_NO_DISPATCH";
        if (!boundary || boundary.disposition !== allowedDisposition
          || typeof boundary.reason !== "string" || boundary.reason.trim().length < 24) return false;
      }
    }
    return rows.every((row) => tools.some((tool) => tool.id === row.toolId));
  } catch {
    return false;
  }
}

function resolveYamlSelector(source, selector) {
  let value = source;
  for (const part of selector.split("/").filter(Boolean)) {
    const keyed = /^@id=(.+)$/u.exec(part);
    if (keyed) {
      if (!Array.isArray(value)) return undefined;
      const matches = value.filter((row) => row?.id === keyed[1]);
      if (matches.length !== 1) return undefined;
      [value] = matches;
    } else value = Array.isArray(value) && /^\d+$/u.test(part) ? value[Number(part)] : value?.[part];
  }
  return value;
}

function exactAgentDefinitionBoundary(input) {
  try {
    const conventions = parseYamlSource(input.agentToolConventions ?? "");
    const registry = parseYamlSource(input.agentToolRegistry ?? "");
    const operations = parseYamlSource(input.pdp1Operations ?? "");
    const definition = conventions?.mediaOwnedToolDefinitionContracts;
    const contracts = definition?.contracts;
    const tools = registry?.tools;
    if (definition?.status !== "MEDIA_OWNER_DEFINITION_ONLY; public-runtime-binding-pending"
      || definition.sharedBinding?.status !== "NOT_BOUND"
      || !Array.isArray(contracts) || contracts.length !== 4
      || !Array.isArray(tools) || tools.length !== 4
      || new Set(contracts.map((row) => row.id)).size !== 4
      || new Set(contracts.map((row) => row.toolId)).size !== 4
      || new Set(tools.map((row) => row.id)).size !== 4) return false;
    const contractByTool = new Map(contracts.map((row) => [row.toolId, row]));
    const operationBindingProfiles = {
      "owner-defined-operation-candidate; adapter-mapping-and-runtime-pending": {
        contractStatus: "OWNER_DEFINED_OPERATION_CANDIDATE; adapter mapping and runtime admission pending",
        requestAdapterStatus: "NOT_IMPLEMENTED",
        resultAdapterStatus: "NOT_IMPLEMENTED",
      },
      "source-bound-by-PXD-238/PXD-240; request-mapping-implemented-but-not-wired; result-and-runtime-pending": {
        contractStatus: "OWNER_DEFINED_CANONICAL_OPERATION_BINDING; request mapping implemented but not wired, result adapter, independent review, and runtime admission pending",
        requestAdapterStatus: "SOURCE_BOUND_IMPLEMENTED_NOT_WIRED",
        resultAdapterStatus: "SOURCE_BOUND_NOT_IMPLEMENTED",
        sourceDecisionRefs: [".product-experience/decision-log.md#PXD-238", ".product-experience/decision-log.md#PXD-239"],
        artifactMetadataDecisionRef: ".product-experience/decision-log.md#PXD-240",
      },
    };
    for (const tool of tools) {
      const contract = contractByTool.get(tool.id);
      const operationBindingProfile = operationBindingProfiles[tool.operationBinding?.status];
      if (!contract || tool.mediaDefinitionContractRef !== `${TOOL_CONVENTIONS_PATH}#mediaOwnedToolDefinitionContracts/contracts/@id=${contract.id}`
        || tool.executionAdmitted !== false
        || !operationBindingProfile
        || contract.operationBindingStatus !== operationBindingProfile.contractStatus
        || contract.runtimeAdmission !== "NOT_ADMITTED"
        || contract.requestAdapter?.status !== operationBindingProfile.requestAdapterStatus
        || contract.resultAdapter?.status !== operationBindingProfile.resultAdapterStatus) return false;
      if (operationBindingProfile.sourceDecisionRefs
        && (!operationBindingProfile.sourceDecisionRefs.includes(contract.sourceDecisionRef)
          || !operationBindingProfile.sourceDecisionRefs.includes(contract.resultContentDecisionRef)
          || contract.requestAdapter?.artifactMetadataDecisionRef !== operationBindingProfile.artifactMetadataDecisionRef)) return false;
      const ref = contract.canonicalOperationRef;
      const [sourcePath, selector] = typeof ref === "string" ? ref.split("#", 2) : [];
      const operation = sourcePath === ".product-experience/pdp-1-domain-data/operations.yaml"
        ? resolveYamlSelector(operations, selector ?? "") : undefined;
      if (!operation || operation.id !== tool.operationBinding.value || !operation.id.startsWith("media.operation.")) return false;
      const bound = resolveYamlSelector(operations, `capabilityOperationContracts/bounds/@id=${contract.executionBudgetBoundsRef?.split("@id=")[1] ?? ""}`);
      if (!bound || contract.executionBudgetBoundsRef !== `.product-experience/pdp-1-domain-data/operations.yaml#capabilityOperationContracts/bounds/@id=${bound.id}`) return false;
    }
    return true;
  } catch {
    return false;
  }
}

function exactOperationSourceReview(input) {
  try {
    const review = JSON.parse(input.operationCurrentSourceReview ?? "null");
    const sha256 = createHash("sha256").update(input.pdp1Operations ?? "").digest("hex");
    const wireSha256 = createHash("sha256").update(input.ownerActionWireContracts ?? "").digest("hex");
    const operations = parseYamlSource(input.pdp1Operations ?? "");
    const wire = parseYamlSource(input.ownerActionWireContracts ?? "");
    const reconciliations = review?.currentSemanticReconciliation?.records;
    const currentDelta = review?.currentSourceDeltaReview;
    const currentDeltaGroups = currentDelta?.sourceChangeGroups;
    const currentDeltaRefs = [
      ".product-experience/decision-log.md#PXD-238",
      ".product-experience/decision-log.md#PXD-239",
      ".product-experience/decision-log.md#PXD-242",
      ".product-experience/decision-log.md#PXD-250",
      ".product-experience/decision-log.md#PXD-258",
      ".product-experience/decision-log.md#PXD-260",
    ];
    const currentDeltaTestPaths = [
      "tests/media-agent-tool-definition-contracts.test.mjs",
      "tests/pdp1-requiredness-regression.test.mjs",
      "tests/pdp1-pxd250-noise-suppression-source-binding.test.mjs",
      "tests/pdp1-stream-source-binding-delta.test.mjs",
    ];
    const currentDeltaTestPins = currentDelta?.focusedVerification?.testSourcePins;
    const operationCatalog = operations?.capabilityOperationContracts;
    const jobListOperation = operations?.ownerDefinedOperationContracts?.records?.find(
      ({ id }) => id === "media.operation.job-list.v1",
    );
    const crossModalOperation = operationCatalog?.records?.find(
      ({ id }) => id === "media.operation.capability.media-multimodal-analyze-cross-modal",
    );
    const crossModalOutput = operationCatalog?.outputPayloadSchemas?.find(
      ({ id }) => id === "media.typed-output.source-grounded-cross-modal-result-with-provenance-and-uncertainty",
    );
    const noiseOperation = operationCatalog?.records?.find(
      ({ id }) => id === "media.operation.capability.media-enhance-audio-noise-suppression",
    );
    const streamOpenOperation = operationCatalog?.records?.find(
      ({ id }) => id === "media.operation.capability.media-stream-session-open",
    );
    const streamInput = operationCatalog?.inputPayloadSchemas?.find(
      ({ id }) => id === "media.typed-input.stream-session-request",
    );
    const streamReconnectInput = operationCatalog?.inputPayloadSchemas?.find(
      ({ id }) => id === "media.typed-input.stream-session-reconnect-request",
    );
    const streamClockDomain = streamInput?.schema?.properties?.payload?.properties?.clockDomainRef;
    const childCancellationScope = operations?.individualOperationContracts?.records?.find(
      ({ id }) => id === "media.operation-slice.cancel-job",
    )?.ownerDefinition?.childCancellationRule?.scopeStatus;
    const exactCurrentDeltaReview = currentDelta?.reviewId === "PDP1-OPERATIONS-CURRENT-SOURCE-DELTA-2026-11-29"
      && currentDelta.status === "INTERNAL_SOURCE_REVIEW_COMPLETE; PHASE_ACCEPTANCE_NOT_CLAIMED"
      && currentDelta.sourcePath === ".product-experience/pdp-1-domain-data/operations.yaml"
      && currentDelta.currentSourceSha256 === sha256
      && currentDelta.baseline?.commit === "ebcbdfca77aecfd8a1d1b3b252259fe914fd0208"
      && currentDelta.baseline?.sourceSha256 === "3e11254e703f6a827891f3523007144d93979ef009e41dec1ca2c1077e90516b"
      && currentDelta.relatedOwnerSource?.path === ".product-experience/pdp-1-domain-data/owner-action-wire-contracts.yaml"
      && currentDelta.relatedOwnerSource?.recordCount === 79
      && currentDelta.relatedOwnerSource?.currentSourceSha256 === wireSha256
      && Array.isArray(currentDeltaGroups)
      && currentDeltaGroups.length === currentDeltaRefs.length
      && currentDeltaRefs.every((id) => currentDeltaGroups.some((row) => row?.decisionRef === id))
      && currentDeltaGroups.every((row) => row?.selectors?.length > 0 && row?.reconciledMeaning?.length > 40
        && row?.focusedTests?.length > 0 && row.focusedTests.every((path) => currentDeltaTestPaths.includes(path)))
      && Array.isArray(currentDeltaTestPins)
      && currentDeltaTestPins.length === currentDeltaTestPaths.length
      && currentDeltaTestPaths.every((path) => currentDeltaTestPins.some((pin) => pin?.path === path
        && pin.sha256 === createHash("sha256").update(read(path)).digest("hex")))
      && currentDelta.focusedVerification?.aggregate?.tests === 14
      && currentDelta.focusedVerification.aggregate.failures === 0
      && currentDelta.focusedVerification.aggregate.errors === 0
      && currentDelta.focusedVerification.aggregate.skipped === 0
      && currentDelta.focusedVerification.aggregate.status === "PASS"
      && currentDelta.boundaries?.definitionStatus === "SOURCE_RECONCILED_FOR_DEVELOPMENT"
      && currentDelta.boundaries?.ownerAcceptance === "NOT_CLAIMED"
      && currentDelta.boundaries?.independentReview === "OPEN"
      && currentDelta.boundaries?.runtimeAdmission === "NOT_ADMITTED"
      && currentDelta.boundaries?.transportAdmission === "NOT_ADMITTED"
      && currentDelta.boundaries?.phaseAcceptanceClaim === "NONE"
      && currentDelta.boundaries?.denominatorChanged === false
      && jobListOperation?.decisionRef === ".product-experience/decision-log.md#PXD-242"
      && /one coherent store snapshot for the exact bounded query/u.test(jobListOperation.readSemantics ?? "")
      && crossModalOperation?.requestSchema?.required?.includes("input2")
      && crossModalOperation.requestSchema.properties?.input2?.properties?.payload?.required?.includes("criteria")
      && crossModalOutput?.contentSchemaRef === "media.multimodal.result-content.cross-modal.v1"
      && crossModalOutput.contentSchema?.sourceDecisionRef === ".product-experience/decision-log.md#PXD-239"
      && noiseOperation?.requestSchema?.properties?.parameters?.properties?.profileRef?.const === "RMS_BLOCK_GATE_V1"
      && noiseOperation.requestSchema.properties?.parameters?.properties?.noiseOnlyFrameRange?.additionalProperties === false
      && streamOpenOperation?.decisionRef === ".product-experience/decision-log.md#PXD-260"
      && ["sessionDisposition", "sourceRef", "sequenceStart", "clockDomainRef"].every((field) =>
        streamInput?.schema?.properties?.payload?.required?.includes(field))
      && streamClockDomain?.maxLength === 128
      && streamClockDomain?.pattern === "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$"
      && JSON.stringify(streamReconnectInput?.schema?.properties?.payload?.properties?.clockDomainRef) === JSON.stringify(streamClockDomain)
      && currentDelta.implementationStatusOnlyDelta?.currentValue === childCancellationScope
      && /IMPLEMENTATION_STATUS_ONLY/u.test(currentDelta.implementationStatusOnlyDelta?.disposition ?? "");
    return review?.schemaVersion === "media.pdp1-operation-current-source-review.v1"
      && review.sourcePath === ".product-experience/pdp-1-domain-data/operations.yaml"
      && review.currentSourceSha256 === sha256
      && exactCurrentDeltaReview
      && review.relatedOwnerSourceReconciliation?.sourcePath === ".product-experience/pdp-1-domain-data/owner-action-wire-contracts.yaml"
      && review.relatedOwnerSourceReconciliation?.recordCount === 79
      && review.relatedOwnerSourceReconciliation?.currentSourceSha256 === wireSha256
      && wire?.records?.length === 79
      && review.scope?.definitionStatus === "SOURCE_RECONCILED_FOR_DEVELOPMENT"
      && review.scope?.runtimeAdmission === "NOT_ADMITTED"
      && review.scope?.implementationClaim === "NONE"
      && review.scope?.phaseAcceptanceClaim === "NONE"
      && Array.isArray(reconciliations) && reconciliations.length === 11
      && new Set(reconciliations.map((row) => row?.id)).size === 11
      && new Set(reconciliations.map((row) => row?.selector)).size === 11
      && [
        "media.operation-slice.inspect-upload",
        "media.operation-slice.inspect-artifact",
        "media.operation-slice.inspect-job",
        "media.operation-slice.submit-job",
        "media.operation-slice.begin-upload",
        "media.operation-slice.append-upload-chunk",
        "media.operation-slice.complete-upload",
        "media.operation-slice.inspect-provenance",
        "media.operation.action.inspect-job-retry-policy",
        "media.operation.job.submit.v1",
        "media.operation.stream-session.inspect-execution-recovery.v1",
      ].every((id) => reconciliations.some((row) => row?.id === id))
      && reconciliations.every((row) => {
        const selectorMatch = /^(individualOperationContracts|ownerDefinedOperationContracts)\.records\[@id=([^\]]+)\](?:\.(.+))?$/u.exec(row.selector ?? "");
        if (!selectorMatch || !row.id || row.meaning?.length <= 30) return false;
        const [, collection, recordId, fieldPath] = selectorMatch;
        const recordPath = `${collection}/records/@id=${recordId}`;
        const record = resolveYamlSelector(operations, recordPath);
        const selected = fieldPath
          ? resolveYamlSelector(operations, `${recordPath}/${fieldPath.replaceAll(".", "/")}`)
          : record;
        return record?.id === row.id && selected !== undefined;
      })
      && (() => {
        const provenance = reconciliations.find(({ id }) => id === "media.operation-slice.inspect-provenance");
        return provenance?.selector === "ownerDefinedOperationContracts.records[@id=media.operation-slice.inspect-provenance]"
          && provenance.decisionRef === ".product-experience/decision-log.md#PXD-152"
          && /exact opaque reference/u.test(provenance.meaning)
          && /ProcessingJob or JobAttempt/u.test(provenance.meaning)
          && /MediaRun is excluded/u.test(provenance.meaning)
          && /runtime and transport remain NOT_ADMITTED/iu.test(provenance.meaning);
      })()
      && (() => {
        const retryPolicy = reconciliations.find(({ id }) => id === "media.operation.action.inspect-job-retry-policy");
        return retryPolicy?.selector === "ownerDefinedOperationContracts.records[@id=media.operation.action.inspect-job-retry-policy]"
          && retryPolicy.decisionRef === ".product-experience/decision-log.md#PXD-155"
          && retryPolicy.observationContractRef === ".product-experience/pdp-1-domain-data/operations.yaml#ownerTypedObservationContracts/records/@id=media.observation-contract.retry-policy-current-read.v1"
          && /definitive no-effect or retryable-failure outcome/u.test(retryPolicy.meaning)
          && /runtime observation, and retry execution remain NOT_ADMITTED/u.test(retryPolicy.meaning);
      })()
      && (() => {
        const jobSubmit = reconciliations.find(({ id }) => id === "media.operation.job.submit.v1");
        const wrapperSchema = resolveYamlSelector(operations,
          "ownerDefinedOperationContracts/records/@id=media.operation.job.submit.v1/ownerWireSchema/requestSchema/definitions/typedInputs/preservation-and-enhancement-policy");
        const canonical = operations?.capabilityOperationContracts?.inputPayloadSchemas?.filter(
          (row) => row?.id === "media.typed-input.preservation-and-enhancement-policy");
        const canonicalSchema = canonical?.length === 1 ? canonical[0].schema : undefined;
        const same = (left, right) => JSON.stringify(left) === JSON.stringify(right);
        return jobSubmit?.selector === "ownerDefinedOperationContracts.records[@id=media.operation.job.submit.v1].ownerWireSchema.requestSchema.definitions.typedInputs.preservation-and-enhancement-policy"
          && jobSubmit.decisionRef === ".product-experience/decision-log.md#PXD-157"
          && /job\.submit wrapper exactly preserves the canonical closed preservation-and-enhancement-policy typed input/u.test(jobSubmit.meaning)
          && wrapperSchema && canonicalSchema && same(wrapperSchema, canonicalSchema)
          && wrapperSchema.additionalProperties === false
          && wrapperSchema.properties?.payload?.additionalProperties === false
          && wrapperSchema.properties?.payload?.properties?.rightsEvidenceRefs?.items?.format === "opaque-reference"
          && wrapperSchema.properties?.payload?.properties?.rightsEvidenceRefs?.uniqueItems === true
          && wrapperSchema.properties?.payload?.allOf?.some((rule) => rule?.then?.required?.includes("consentRef")
            && rule.then.required.includes("enhancementDecisionRef"));
      })()
      && (() => {
        const recovery = reconciliations.find(({ id }) => id === "media.operation.stream-session.inspect-execution-recovery.v1");
        const record = resolveYamlSelector(operations,
          "ownerDefinedOperationContracts/records/@id=media.operation.stream-session.inspect-execution-recovery.v1");
        return recovery?.selector === "ownerDefinedOperationContracts.records[@id=media.operation.stream-session.inspect-execution-recovery.v1]"
          && recovery.decisionRef === ".product-experience/decision-log.md#PXD-160"
          && /exact-session recovery QUERY/u.test(recovery.meaning)
          && /host-attested tenant\/principal and one coherent read snapshot/u.test(recovery.meaning)
          && /source-selected prior-effect interval/u.test(recovery.meaning)
          && /incomplete or mismatched evidence is UNKNOWN/u.test(recovery.meaning)
          && /No execution-reference identity, dispatch, replay, endpoint, or runtime admission/u.test(recovery.meaning)
          && record?.operationKind === "QUERY"
          && record?.executionAdmission === "NOT_ADMITTED"
          && record?.trustedContext?.tenantId === "host-attested"
          && record?.trustedContext?.principalId === "host-attested";
      })();
  } catch {
    return false;
  }
}

/** The top-level operations list is a proposal inventory. Its unresolved
 * summaries remain useful diagnostics, but they are not the definition-only
 * denominator: interface populations and the separately pinned wire review
 * are checked by their own gates. Defer only this exact, still-proposal-shaped
 * inventory after the current source review has been verified. */
function exactProposalOperationInventory(input) {
  try {
    const catalog = parseYamlSource(input.pdp1Operations ?? "");
    const records = catalog?.operations;
    const ids = records?.map((row) => row?.id);
    return catalog?.schemaVersion === "media.pdp-1.operations.v1"
      && catalog?.artifactId === "media.pdp-1.operations"
      && catalog?.scopeStatus === "proposal-only; nine-organizational-families-with-distinct-operation-identities; cross-interface-bindings-and-owner-review-pending"
      && catalog?.mappingRules?.observationVsProposal === "observedBindings and sourceDenominators describe source records only; domainIntent and operationContract are proposals, not approved behavior"
      && Array.isArray(records) && records.length === 14
      && ids.every((id) => typeof id === "string" && /^media\.operation\.[a-z0-9-]+$/u.test(id))
      && new Set(ids).size === 14
      && records.every((row) => ["COMMAND", "QUERY"].includes(row.operationKind)
        && typeof row.scopeStatus === "string" && row.scopeStatus.length > 0);
  } catch {
    return false;
  }
}

export function discoverSdkSourceFiles(repositoryRoot, sourceDirectory = "libs/audio-video-client/src") {
  const rootPath = resolve(repositoryRoot);
  const directoryPath = resolve(rootPath, sourceDirectory);
  const files = [];
  const visit = (directory) => {
    for (const entry of readdirSync(directory).sort()) {
      const path = join(directory, entry);
      const stats = statSync(path);
      if (stats.isDirectory()) {
        if (entry !== "__tests__") visit(path);
      } else if (stats.isFile() && entry.endsWith(".ts") && !entry.endsWith(".test.ts") && !entry.endsWith(".spec.ts") && !entry.endsWith(".d.ts")) {
        files.push(path);
      }
    }
  };
  visit(directoryPath);
  return Object.fromEntries(files.map((path) => [relative(rootPath, path).split(sep).join("/"), readFileSync(path, "utf8")]));
}

const TYPED_CONTRACT_ROLES = new Set([
  "DOMAIN_VALUE_PROJECTION", "DOMAIN_RECORD_PROJECTION", "DOMAIN_RECORD_AND_OPERATION_PROJECTION",
  "OPERATION_KIND_ENUM_PROJECTION", "DOMAIN_STATE_PROJECTION", "COMPATIBILITY_ADAPTER",
  "CAPABILITY_PROJECTION", "DOMAIN_OPERATION_INPUT_PROJECTION", "DOMAIN_OPERATION_RESULT_PROJECTION",
  "DOMAIN_OPERATION_INPUT_COMPONENT", "DOMAIN_OPERATION_ACKNOWLEDGEMENT_PROJECTION", "NOT_ADMITTED",
]);
const TYPED_CONTRACT_STATUSES = new Set(["PROPOSAL_ROLE_ONLY", "COMPATIBILITY_SOURCE_ONLY", "NOT_ADMITTED"]);
const UNQUALIFIED_SPECIALIZED_OPERATIONS = new Set(["SEPARATE_STEMS", "TRAIN_VOICE_MODEL", "CONVERT_VOICE", "EXPORT", "DELETE"]);

function yamlPdp1Ids(text, kind) {
  const prefix = kind === "domain" ? "media.domain" : "media.operation";
  return new Set([...text.matchAll(new RegExp(`^  - id: (${prefix.replaceAll(".", "\\.")}\\.[^\\s]+)$`, "gmu"))].map((match) => match[1]));
}

function operationEnumValues(source) {
  const body = source.match(/^export const MediaOperationKindSchema = z\.enum\(\[([\s\S]*?)\]\);/mu)?.[1] ?? "";
  return [...body.matchAll(/^\s*"([A-Z_]+)",?\s*$/gmu)].map((match) => match[1]);
}

/** Validate the structural role catalog only. This does not establish wire or
 * semantic equivalence, canonical ownership, or runtime support. */
export function validateTypedContractBindings(manifest, typesSource, domainObjects, operations) {
  const errors = [];
  const types = [...typesSource.matchAll(/^export type (\w+)\s*=/gmu)].map((match) => match[1]);
  const schemas = [...typesSource.matchAll(/^export const (\w+)Schema\s*=/gmu)].map((match) => `${match[1]}Schema`);
  const domainIds = yamlPdp1Ids(domainObjects, "domain");
  const operationIds = yamlPdp1Ids(operations, "operation");
  const pdp1Ids = new Set([...domainIds, ...operationIds]);
  const entries = manifest?.bindings ?? [];
  const schemaIds = entries.map((entry) => entry.schema);
  const typeIds = entries.flatMap((entry) => entry.type == null ? [] : [entry.type]);
  const duplicates = (ids) => [...new Set(ids.filter((id, index) => ids.indexOf(id) !== index))];

  if (!Array.isArray(manifest?.bindings)) errors.push("typed contract binding catalog is missing bindings array");
  for (const id of duplicates(types)) errors.push(`duplicate source exported type identity: ${id}`);
  for (const id of duplicates(schemas)) errors.push(`duplicate source public schema identity: ${id}`);
  for (const id of duplicates(schemaIds)) errors.push(`duplicate schema binding: ${id}`);
  for (const id of duplicates(typeIds)) errors.push(`duplicate type binding: ${id}`);
  for (const id of schemas) if (!schemaIds.includes(id)) errors.push(`missing schema binding: ${id}`);
  for (const id of schemaIds) if (!schemas.includes(id)) errors.push(`stale schema binding: ${id}`);
  for (const id of types) if (!typeIds.includes(id)) errors.push(`missing type binding: ${id}`);
  for (const id of typeIds) if (!types.includes(id)) errors.push(`stale type binding: ${id}`);

  for (const entry of entries) {
    if (!TYPED_CONTRACT_ROLES.has(entry.role)) errors.push(`${entry.schema}: unsupported role ${entry.role}`);
    if (!TYPED_CONTRACT_STATUSES.has(entry.bindingStatus)) errors.push(`${entry.schema}: unsupported binding status ${entry.bindingStatus}`);
    const expectedType = entry.schema === "MultimodalSourceSchema" ? null : entry.schema.replace(/Schema$/u, "");
    if (entry.type !== expectedType) errors.push(`${entry.schema}: type must pair with ${expectedType ?? "no exported type"}`);
    if (!Array.isArray(entry.pdp1Refs)) errors.push(`${entry.schema}: pdp1Refs must be an array`);
    for (const ref of entry.pdp1Refs ?? []) if (!pdp1Ids.has(ref)) errors.push(`${entry.schema}: unsupported PDP-1 reference ${ref}`);
    if (entry.runtimeSupport !== false) errors.push(`${entry.schema}: runtime support must remain explicitly false`);
    if ((entry.role === "NOT_ADMITTED" || entry.bindingStatus === "NOT_ADMITTED")
      && (entry.role !== "NOT_ADMITTED" || entry.bindingStatus !== "NOT_ADMITTED" || entry.pdp1Refs?.length)) {
      errors.push(`${entry.schema}: NOT_ADMITTED disposition is inconsistent or has PDP-1 refs`);
    }
  }
  for (const schema of ["VoiceTrainingRequestSchema", "VoiceConversionRequestSchema", "MediaCanonicalErrorSchema"]) {
    const entry = entries.find((candidate) => candidate.schema === schema);
    if (entry && (entry.role !== "NOT_ADMITTED" || entry.bindingStatus !== "NOT_ADMITTED" || entry.pdp1Refs?.length)) {
      errors.push(`${schema}: source contract must remain NOT_ADMITTED`);
    }
  }

  if (manifest?.denominators?.exportedTypes !== types.length) errors.push(`exported type denominator must be ${types.length}`);
  if (manifest?.denominators?.publicSchemas !== schemas.length) errors.push(`public schema denominator must be ${schemas.length}`);
  if (manifest?.runtimeSupportImplied !== false) errors.push("catalog must not imply runtime support");
  if (manifest?.semanticOperationParity !== "UNRESOLVED") errors.push("semantic operation parity must remain independent and unresolved");
  if (manifest?.wireParity !== "UNRESOLVED") errors.push("wire parity must remain independent and unresolved");

  const enumBinding = entries.find((entry) => entry.schema === "MediaOperationKindSchema");
  if (enumBinding || operationEnumValues(typesSource).length) {
    const dispositions = enumBinding?.operationValueDispositions ?? [];
    const dispositionIds = dispositions.map((entry) => entry.value);
    const sourceValues = operationEnumValues(typesSource);
    for (const id of duplicates(dispositionIds)) errors.push(`duplicate operation value disposition: ${id}`);
    for (const value of sourceValues) if (!dispositionIds.includes(value)) errors.push(`missing operation value disposition: ${value}`);
    for (const value of dispositionIds) if (!sourceValues.includes(value)) errors.push(`stale operation value disposition: ${value}`);
    for (const entry of dispositions) {
      if (UNQUALIFIED_SPECIALIZED_OPERATIONS.has(entry.value)
        && (entry.disposition !== "NOT_ADMITTED" || entry.pdp1Ref)) {
        errors.push(`${entry.value}: specialized operation must remain NOT_ADMITTED`);
      }
      if (entry.disposition === "NOT_ADMITTED" && entry.pdp1Ref) errors.push(`${entry.value}: non-admitted operation has PDP-1 ref`);
      if (entry.disposition !== "NOT_ADMITTED"
        && (!entry.pdp1Ref || !operationIds.has(entry.pdp1Ref))) {
        errors.push(`${entry.value}: proposal operation value lacks a valid PDP-1 operation ref`);
      }
    }
  }
  return errors;
}

/** Validate the earlier type/role manifest format still consumed by existing
 * migration tests. This checks source roles, not wire or runtime acceptance. */
export function analyzeTypedContractBindings({ typeNames, schemaNames, typedContractBindings, domainObjectSource = "", stateModelSource = "", operationSource = "" }) {
  const problems = [];
  if (!typedContractBindings) {
    problems.push("TypeScript role-binding source is absent; do not treat types as canonical operation contracts");
    return problems;
  }
  let manifest;
  try { manifest = typeof typedContractBindings === "string" ? JSON.parse(typedContractBindings) : typedContractBindings; }
  catch { return ["TypeScript typed-contract binding manifest is not valid JSON"]; }
  if (manifest.schemaVersion !== "media.typed-interface-binding.v1" || manifest.source !== "libs/audio-video-types/src/contracts.ts")
    problems.push("TypeScript binding manifest identity/source mismatch");
  if (!Array.isArray(manifest.bindings) || !Array.isArray(manifest.schemaOnly))
    return [...problems, "TypeScript binding manifest has no complete binding collections"];
  const rows = manifest.bindings;
  const names = rows.map((row) => row.type);
  const declared = new Set(typeNames);
  const schemas = new Set(schemaNames.map((name) => name.endsWith("Schema") ? name : `${name}Schema`));
  const usedSchemas = new Set();
  const validRoles = new Set(manifest.roles ?? []);
  if (new Set(names).size !== names.length) problems.push("duplicate TypeScript role binding");
  for (const name of declared) if (!names.includes(name)) problems.push(`missing TypeScript role binding: ${name}`);
  for (const row of rows) {
    if (!declared.has(row.type)) problems.push(`stale TypeScript role binding: ${row.type}`);
    if (!schemas.has(row.schema)) problems.push(`TypeScript ${row.type} references missing schema ${row.schema}`);
    if (usedSchemas.has(row.schema)) problems.push(`TypeScript schema reused ambiguously: ${row.schema}`);
    usedSchemas.add(row.schema);
    if (!validRoles.has(row.role) || !row.reason || row.admission !== "SOURCE_ROLE_ONLY")
      problems.push(`invalid or prematurely admitted TypeScript role binding: ${row.type}`);
    if (["OPERATION_INPUT", "OPERATION_OUTPUT", "ACCEPTANCE_ACK"].includes(row.role)
      && (!row.semanticRef || !operationSource.includes(`- id: ${row.semanticRef}`)))
      problems.push(`TypeScript operation role lacks exact PDP-1 family: ${row.type}`);
    if (row.role === "DOMAIN_OBJECT" && (!row.semanticRef || !domainObjectSource.includes(`- id: ${row.semanticRef}`)))
      problems.push(`TypeScript object role lacks exact PDP-1 identity: ${row.type}`);
    if (row.role === "STATE_PROJECTION" && (!row.semanticRef || !stateModelSource.includes(`modelId: ${row.semanticRef}`)))
      problems.push(`TypeScript state role lacks exact machine identity: ${row.type}`);
    if (row.role === "NOT_ADMITTED_SPECIALIZED_OPERATION" && row.semanticRef)
      problems.push(`unadmitted TypeScript specialized operation cannot claim canonical binding: ${row.type}`);
  }
  for (const row of manifest.schemaOnly) {
    if (!schemas.has(row.schema) || !validRoles.has(row.role) || row.role !== "SUPPORTING_SCHEMA" || row.admission !== "SOURCE_ROLE_ONLY")
      problems.push(`unresolved TypeScript schema-only role: ${row.schema}`);
    if (usedSchemas.has(row.schema)) problems.push(`duplicate TypeScript schema role: ${row.schema}`);
    usedSchemas.add(row.schema);
  }
  for (const schema of schemas) if (!usedSchemas.has(schema)) problems.push(`missing TypeScript schema role: ${schema}`);
  return problems;
}

const routeKey = ({ method, path }) => `${method.toUpperCase()} ${path}`;
const uniqueBy = (rows, key, label, gaps) => {
  const seen = new Set();
  for (const row of rows) {
    const value = key(row);
    if (seen.has(value)) gaps.push(`ambiguous ${label}: duplicate ${value}`);
    seen.add(value);
  }
};

function parseYamlHttpRows(text) {
  return [...text.matchAll(/    method: (GET|POST|PUT|PATCH|DELETE)\n    path: "([^"]+)"\n    operationId: ([^\n]+)/g)]
    .map((m) => ({ method: m[1], path: m[2], operationId: m[3].trim() }));
}

function parseOpenApiRows(text) {
  const rows = [];
  const pathRe = /^  (\/[^\n]+):\s*$/gm;
  const paths = [...text.matchAll(pathRe)];
  for (let i = 0; i < paths.length; i += 1) {
    const start = paths[i].index + paths[i][0].length;
    const block = text.slice(start, paths[i + 1]?.index ?? text.length);
    for (const match of block.matchAll(/^    (get|post|put|patch|delete):[\s\S]*?^      operationId: ([^\n]+)/gm)) {
      rows.push({ method: match[1].toUpperCase(), path: paths[i][1], operationId: match[2].trim() });
    }
  }
  return rows;
}

function parseRuntimeRows(json) {
  const manifest = JSON.parse(json);
  return (manifest.routes ?? []).map(({ method, path, operationId }) => ({ method, path, operationId }));
}

/** Registry method tokens must also exist as public class/facade methods. This
 * source check excludes keywords and built-ins accidentally captured by the
 * earlier broad token scan (for, if, clearTimeout) without hiding real APIs. */
export function parseSdkRegistryMethods(registry, sourceByPath) {
  const declarations = new Map();
  const nonApiTokens = new Set(["for", "if", "clearTimeout"]);
  for (const [source, code] of Object.entries(sourceByPath)) {
    const classes = new Map();
    for (const classMatch of code.matchAll(/^export class ([^{]+)\{([\s\S]*?)^\}/gm)) {
      const className = classMatch[1].split(/[\s<{]/u)[0];
      const names = new Set();
      for (const match of classMatch[2].matchAll(/^  (?:(public|private|protected)\s+)?(?:async\s+)?([A-Za-z_$][\w$]*)(?:<[^\n>]+>)?\s*\(/gm)) {
        const [, visibility, name] = match;
        // Only exported class-member declarations count; private/protected
        // members, interface signatures, control flow, and nested calls do not.
        if (!nonApiTokens.has(name) && visibility !== "private" && visibility !== "protected" && name !== "constructor") names.add(name);
      }
      classes.set(className, names);
    }
    declarations.set(source, classes);
  }
  return registry.split(/(?=^  - id: )/m).flatMap((record) => {
    const id = record.match(/^  - id: ([^\n]+)/m)?.[1]?.trim();
    const method = record.match(/^    method: ([^\n]+)/m)?.[1]?.trim();
    const visibility = record.match(/^    visibility: ([^\n]+)/m)?.[1]?.trim();
    const source = record.match(/^    source: ([^\n]+)/m)?.[1]?.trim();
    const declaringClass = record.match(/^    declaringClass: ([^\n]+)/m)?.[1]?.trim();
    if (!id || !method || visibility !== "public" || !source || nonApiTokens.has(method)) return [];
    const classes = declarations.get(source);
    const matches = declaringClass
      ? classes?.get(declaringClass)?.has(method) ?? false
      : [...(classes?.values() ?? [])].some((names) => names.has(method));
    return matches ? [{ id, method, source, ...(declaringClass ? { declaringClass } : {}) }] : [];
  });
}

function normalizeRoutePath(path) {
  return path.replace(/\$\{[^}]+\}/g, "{}").replace(/\{[^/{}]+\}/g, "{}");
}

function routeDispositionKey({ source, method, path }) {
  return `${source} ${method.toUpperCase()} ${normalizeRoutePath(path)}`;
}

export function parseNotAdmittedSdkRoutes(parityMatrix) {
  let document;
  try {
    document = parseYamlSource(parityMatrix);
  } catch {
    return [];
  }
  const findings = document?.compatibilityRouteFindings;
  if (!findings?.disposition?.startsWith("NOT_ADMITTED_TO_CURRENT_RUNTIME_ROUTE_MANIFEST")) return [];
  return (Array.isArray(findings.sourceFindings) ? findings.sourceFindings : [])
    .filter((entry) => entry?.source && entry?.method && entry?.path
      // Path identity and method dispatch are separate axes. When the source
      // supplies the explicit identity classification, only retained path
      // identities participate in this route-disposition projection; a
      // fail-closed retained method remains unadmitted. Keep the legacy rule
      // for older/parity test fixtures without the new field.
      && (entry.pathIdentityStatus !== undefined
        ? entry.pathIdentityStatus === "RETAINED_LEGACY_CANDIDATE"
          && entry.methodDispatchStatus === "DISPATCHABLE"
        : !String(entry.currentObservation ?? "").startsWith("RETIRED_FROM_SOURCE")))
    .map((entry) => ({ source: String(entry.source).trim(), method: entry.method, path: entry.path, disposition: "NOT_ADMITTED" }));
}

export function parseSdkOpenApiDispositions(parityMatrix) {
  let document;
  try {
    document = parseYamlSource(parityMatrix);
  } catch {
    return [];
  }
  const records = Array.isArray(document?.typedMethodDispositions) ? document.typedMethodDispositions : [];
  return records.map((record) => ({
    identity: typeof record?.identity === "string" ? record.identity.trim() : record?.identity,
    type: record?.type,
    operationId: record?.openApiOperationId,
    ownerDecisionRef: record?.ownerDecisionRef,
    disposition: record?.openApiBindingDisposition,
  }))
    .filter((entry) => entry.identity && entry.disposition);
}

/** Extract only SDK call-sites where the source makes method and path visible. */
export function parseSdkHttpCalls(source, sourceName = "SDK source") {
  const code = source.replace(/\/\*[\s\S]*?\*\//g, "").replace(/^\s*\/\/.*$/gm, "");
  const calls = [];
  const routeVariables = new Map();
  const add = (method, path) => {
    const routePath = path.match(/\/(?:api\/)?[^\s"'`]+/)?.[0] ?? path;
    if (routePath.startsWith("/")) calls.push({ source: sourceName, method: method?.toUpperCase(), path: routePath.replace(/\$\{[^}]+\}/g, "{parameter}") });
  };
  // Shared SDK mutation wrappers fix the HTTP verb to POST. Record their exact
  // first-argument route just like a direct request() call.
  for (const match of code.matchAll(/\.requestMutation\(\s*(["'`])([^"'`]+)\1\s*,/g)) add("POST", match[2]);
  // Resolve source-local route variables passed to fetchRaw as baseUrl + path.
  // This captures the actual path expression without inferring from a method name.
  for (const match of code.matchAll(/\bconst\s+(\w+)\s*=\s*`([^`]+)`\s*;/g)) {
    if (match[2].startsWith("/")) routeVariables.set(match[1], match[2]);
  }
  for (const match of code.matchAll(/\.fetchRaw\(\s*`([^`]*)`\s*,\s*\{\s*method:\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
    const [, expression, method] = match;
    const variable = [...expression.matchAll(/\$\{([A-Za-z_$][\w$]*)\}/g)].at(-1)?.[1];
    const route = variable ? routeVariables.get(variable) : undefined;
    if (route && expression.endsWith(`\${${variable}}`)) add(method, route);
  }
  // fetchRawMutation shares the fetchRaw(urlTemplate, { method }) call shape;
  // without it bounded upload/stream mutations are invisible to the census.
  for (const match of code.matchAll(/\.fetchRawMutation\(\s*`([^`]*)`\s*,\s*\{\s*method:\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
    const [, expression, method] = match;
    const variable = [...expression.matchAll(/\$\{([A-Za-z_$][\w$]*)\}/g)].at(-1)?.[1];
    const route = variable ? routeVariables.get(variable) : undefined;
    if (route && expression.endsWith(`\${${variable}}`)) add(method, route);
  }
  for (const match of code.matchAll(/\.request\(\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*,\s*(["'`])([^"'`]+)\2/g)) add(match[1], match[3]);
  for (const match of code.matchAll(/\.submit\(\s*(["'`])([^"'`]+)\1/g)) add("POST", match[2]);
  for (const match of code.matchAll(/\.fetchImpl\(\s*(["'`])([^"'`]+)\1\s*,\s*\{\s*method:\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) add(match[3], match[2]);
  for (const match of code.matchAll(/\.fetchRaw\(\s*(["'`])([^"'`]+)\1\s*,\s*\{\s*method:\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) add(match[3], match[2]);
  for (const match of code.matchAll(/\.callService(?:<[^\n(]+>)?\(\s*\{([\s\S]*?)^\s*\}\s*\)/gm)) {
    const method = match[1].match(/\bmethod:\s*['"](GET|POST|PUT|PATCH|DELETE)['"]/i)?.[1];
    const path = match[1].match(/\bpath:\s*(['"])([^'"]+)\1/)?.[2];
    if (path) add(method, path);
  }
  return calls;
}

function compareRoutes(left, right, leftName, rightName, gaps) {
  uniqueBy(left, routeKey, leftName, gaps);
  uniqueBy(right, routeKey, rightName, gaps);
  const rightMap = new Map(right.map((row) => [routeKey(row), row]));
  const leftMap = new Map(left.map((row) => [routeKey(row), row]));
  for (const row of left) {
    const other = rightMap.get(routeKey(row));
    if (!other) gaps.push(`${leftName} route missing from ${rightName}: ${routeKey(row)}`);
    else if (row.operationId !== other.operationId) gaps.push(`${leftName}/${rightName} operationId drift at ${routeKey(row)}: ${row.operationId} != ${other.operationId}`);
  }
  for (const row of right) if (!leftMap.has(routeKey(row))) gaps.push(`${rightName} route missing from ${leftName}: ${routeKey(row)}`);
}

function parseProtoRpcs(text) {
  const services = [...text.matchAll(/^service\s+(\w+)\s*\{/gm)];
  const rows = [];
  for (let i = 0; i < services.length; i += 1) {
    const start = services[i].index + services[i][0].length;
    const block = text.slice(start, services[i + 1]?.index ?? text.length);
    for (const rpc of block.matchAll(/^\s*rpc\s+(\w+)\s*\(/gm)) rows.push(`${services[i][1]}.${rpc[1]}`);
  }
  return rows;
}

/** Inspect only logical operation summaries. The operations.yaml file also
 * contains ownerNormativeRuleRecords whose IDs share the media.operation.
 * prefix; those rules are not operations and must not enter this denominator.
 * Proposal/NOT_ADMITTED labels alone are not a development blocker, but
 * unresolved meaning in an operation's semantic fields remains one. */
export function canonicalOperationAcceptance(source) {
  let catalog;
  try {
    catalog = parseYamlSource(source);
  } catch {
    return { recordCount: 0, unresolvedIds: [], complete: false };
  }
  const records = Array.isArray(catalog?.operations) ? catalog.operations : [];
  const detailedRecords = [
    ...(catalog?.individualOperationContracts?.records ?? []),
    ...(catalog?.ownerDefinedOperationContracts?.records ?? []),
  ];
  const isCompleteDetailedOperation = (detail) => {
    const required = Object.hasOwn(detail ?? {}, 'sourceOperation')
      ? ['sourceOperation', 'sourceRef', 'requestIdentity', 'stateBinding', 'outcomes', 'authority', 'preconditions', 'finality', 'negativeCases', 'ownerWireSchema']
      : ['sourceRefs', 'capabilityRefs', 'requestSchema', 'authority', 'preconditions', 'resultSchema', 'finality', 'errors', 'retry', 'negativeCases', 'ownerWireSchema'];
    return ['COMMAND', 'QUERY'].includes(detail?.operationKind)
      && Array.isArray(detail?.actionIntentRefs)
      && required.every((key) => detail[key] !== undefined && detail[key] !== null && detail[key] !== '');
  };
  const semanticFields = [
    'consumerActor', 'authority', 'context', 'preconditions', 'inputSemantics',
    'effect', 'transition', 'events', 'risk', 'reversibility', 'commitFinality',
    'downstreamEffects', 'failure', 'partialSuccess', 'unknownOutcome', 'retry',
    'idempotency', 'recovery',
  ];
  const unresolvedIds = records.filter((record) => {
    const incompleteField = semanticFields.some((field) => {
      const value = record?.[field];
      if (value === undefined || value === null || value === '') return true;
      const values = [];
      const collect = (item) => {
        if (typeof item === 'string') values.push(item);
        else if (Array.isArray(item)) item.forEach(collect);
        else if (item && typeof item === 'object') Object.values(item).forEach(collect);
      };
      collect(value);
      return values.some((item) => /\b(?:unresolved|pending|unassessed)\b/iu.test(item));
    });
    // A proposal summary is superseded only when exact detailed operation
    // records account for every action meaning it declares. A matching family
    // label, operation ID, wire schema, or route is not enough to prove that.
    const actionRefs = Array.isArray(record?.actionRefs) ? record.actionRefs : [];
    const actionRefsCovered = actionRefs.length > 0 && actionRefs.every((actionRef) =>
      detailedRecords.some((detail) => isCompleteDetailedOperation(detail)
        && detail.actionIntentRefs.includes(actionRef)));
    return !record?.id?.startsWith('media.operation.')
      || !['COMMAND', 'QUERY'].includes(record.operationKind)
      || incompleteField
      || !actionRefsCovered;
  }).map((record) => record.id ?? '(missing operation id)');
  return { recordCount: records.length, unresolvedIds, complete: records.length > 0 && unresolvedIds.length === 0 };
}

export function retiredSdkRetryFindings(sources = {}) {
  const path = 'libs/audio-video-client/src/operations.ts';
  const body = sources[path]?.match(/public async retryOperation<T>\([\s\S]*?\n  \}/u)?.[0];
  const findings = [];
  if (body?.includes('throw new MediaOperationNotAdmittedError(') && !/this\.request\(|fetch\(/u.test(body)) findings.push({ source: path, method: 'POST', path: '/api/v1/media/operations/{parameter}:retry',
    disposition: 'RETIRED_NOT_ADMITTED_BEFORE_DISPATCH', ownerDecisionRef: '.product-experience/decision-log.md#PXD-041' });
  // MPSEM-0023-C002 disposition: the legacy multimodal call site is kept as
  // source-compatible API but is explicitly non-dispatching. The retired
  // finding exists only while the live method body proves the fail-closed
  // throw and carries no request call; a re-introduced dispatch removes the
  // finding and resurfaces the route as a live client-path divergence.
  const multimodalBody = sources[path]?.match(/public async analyzeMultimodal\([\s\S]*?\n  \}/u)?.[0];
  if (multimodalBody?.includes('throw new MediaOperationNotAdmittedError("media.sdk.analyzeMultimodal")')
      && !/this\.(?:request|submit|requestMutation)\(|fetch\(|transport\./u.test(multimodalBody)) {
    findings.push({ source: path, method: 'POST', path: '/api/v1/media/multimodal-analyses',
      disposition: 'RETIRED_NOT_ADMITTED_BEFORE_DISPATCH',
      ownerDecisionRef: '.product-experience/interface-parity/operation-parity.yaml#compatibilityRouteFindings' });
  }
  // Legacy SDK methods below used to dispatch to endpoints that are absent
  // from both the active route manifest and OpenAPI. They remain source
  // compatible, but have been made explicitly non-dispatching until a
  // canonical operation is admitted. Count them as retired only while each
  // method body contains its exact fail-closed marker and no transport call.
  for (const [method, httpMethod, route] of [
    ['listProviderCapabilities', 'GET', '/api/v1/media/providers/capabilities'],
    ['transcribe', 'POST', '/api/v1/media/transcriptions'],
    ['synthesize', 'POST', '/api/v1/media/syntheses'],
    ['trainVoiceModel', 'POST', '/api/v1/media/voice-models:train'],
    ['convertVoice', 'POST', '/api/v1/media/voice-conversions'],
    ['getOperation', 'GET', '/api/v1/media/operations/{parameter}'],
    ['cancelOperation', 'POST', '/api/v1/media/operations/{parameter}:cancel'],
    ['getOperationResult', 'GET', '/api/v1/media/operations/{parameter}/result'],
  ]) {
    const methodBody = sources[path]?.match(new RegExp(`public (?:async )?${method}(?:<[^>]+>)?\\([\\s\\S]*?\\n  \\}`, 'u'))?.[0];
    const exactFailure = methodBody?.includes(`MediaOperationNotAdmittedError("media.sdk.${method}")`);
    if (exactFailure && !/this\.(?:request|submit|requestMutation)\(|fetch\(|transport\./u.test(methodBody)) {
      findings.push({ source: path, method: httpMethod, path: route,
        disposition: 'RETIRED_NOT_ADMITTED_BEFORE_DISPATCH',
        ownerDecisionRef: '.product-experience/interface-parity/operation-parity.yaml#compatibilityRouteFindings' });
    }
  }
  const artifactRead = sources[path]?.match(/public async getArtifact\([\s\S]*?\n  \}/u)?.[0];
  if (artifactRead?.includes('Promise<CanonicalMediaArtifactObservation>')
      && artifactRead.includes('/api/v1/artifacts/') && !artifactRead.includes('/api/v1/media/artifacts/')) {
    findings.push({ source: path, method: 'GET', path: '/api/v1/media/artifacts/{parameter}',
      disposition: 'REPLACED_WITH_EXACT_CANONICAL_READ', ownerDecisionRef: '.product-experience/decision-log.md#PXD-044' });
  }
  for (const [method, httpMethod, oldPath, fragment] of [
    ['createUploadSession', 'POST', '/api/v1/media/uploads', '/api/v1/artifacts/uploads'],
    ['uploadPart', 'PUT', '/api/v1/media/uploads/{parameter}/parts/{parameter}', '/chunks/'],
    ['completeUploadSession', 'POST', '/api/v1/media/uploads/{parameter}:complete', '/complete'],
  ]) {
    const methodBody = sources[path]?.match(new RegExp(`public async ${method}\\([\\s\\S]*?\\n  \\}`, 'u'))?.[0];
    if (methodBody?.includes('/api/v1/artifacts/uploads') && methodBody.includes(fragment)
        && !methodBody.includes('/api/v1/media/uploads')) {
      findings.push({ source: path, method: httpMethod, path: oldPath,
        disposition: 'REPLACED_WITH_RUNTIME_WIRE_OBSERVATION; COMMAND_ADMISSION_UNQUALIFIED',
        ownerDecisionRef: '.product-experience/decision-log.md#PXD-045' });
    }
  }
  return findings;
}

/** Inputs are overridable for deterministic drift tests. */
export function analyzeContractParity(input, { mode = "strict" } = {}) {
  if (!new Set(["strict", "definition-only"]).has(mode)) throw new Error(`unsupported contract parity mode: ${mode}`);
  const gaps = [];
  const reconciledFindings = [];
  const deferredFindings = [];
  const openapi = parseOpenApiRows(input.openapi);
  const runtime = parseRuntimeRows(input.runtimeManifest);
  const httpRegistry = parseYamlHttpRows(input.httpRegistry);
  compareRoutes(openapi, runtime, "OpenAPI", "runtime route manifest", gaps);
  compareRoutes(openapi, httpRegistry, "OpenAPI", "PDP-3 HTTP registry", gaps);

  const operationIds = new Set(openapi.map((row) => row.operationId));
  const sdkOpenApiDispositions = new Map((input.sdkOpenApiDispositions ?? []).map((entry) => [entry.identity, entry]));
  const sdkOperationIdSet = new Set(input.sdkOperationIds ?? []);
  for (const id of input.sdkOperationIds ?? []) {
    if (operationIds.has(id)) continue;
    const finding = `SDK operation has no explicit OpenAPI binding: ${id}`;
    const disposition = sdkOpenApiDispositions.get(id);
    const canonicalRead = disposition?.disposition === "BOUNDED_CANONICAL_READ"
      && disposition.type === "DOMAIN_QUERY" && operationIds.has(disposition.operationId)
      && disposition.ownerDecisionRef === '.product-experience/decision-log.md#PXD-044'
      && id === 'media.sdk.getArtifact'
      && input.sdkSourceFiles?.['libs/audio-video-client/src/operations.ts']?.includes('Promise<CanonicalMediaArtifactObservation>')
      && (input.sdkCalls ?? []).some(call => call.method === 'GET' && call.path === '/api/v1/artifacts/{parameter}');
    const uploadReadSource = input.sdkSourceFiles?.['libs/audio-video-client/src/operations.ts'] ?? '';
    const canonicalUploadRead = disposition?.disposition === "BOUNDED_CANONICAL_READ"
      && disposition.type === "DOMAIN_QUERY" && disposition.operationId === 'getMediaUpload'
      && operationIds.has('getMediaUpload')
      && disposition.ownerDecisionRef === '.product-experience/decision-log.md#PXD-040'
      && id === 'media.sdk.getUploadSession'
      && /public async getUploadSession\([\s\S]*?Promise<CanonicalMediaUploadSessionObservation>[\s\S]*?\n  \}/u.test(uploadReadSource)
      && /public async getUploadSession\([\s\S]*?"GET"[\s\S]*?\/api\/v1\/artifacts\/uploads\/\$\{encodeURIComponent\(requestedUploadId\)\}[\s\S]*?\n  \}/u.test(uploadReadSource)
      && (input.sdkCalls ?? []).some(call => call.method === 'GET' && call.path === '/api/v1/artifacts/uploads/{parameter}');
    const boundedUploadSpecs = {
      'media.sdk.createUploadSession': { method: 'POST', path: '/api/v1/artifacts/uploads', operationId: 'beginMediaUpload', sourceMethod: 'createUploadSession' },
      'media.sdk.uploadPart': { method: 'PUT', path: '/api/v1/artifacts/uploads/{parameter}/chunks/{parameter}', operationId: 'appendMediaChunk', sourceMethod: 'uploadPart' },
      'media.sdk.completeUploadSession': { method: 'POST', path: '/api/v1/artifacts/uploads/{parameter}/complete', operationId: 'completeMediaUpload', sourceMethod: 'completeUploadSession' },
    };
    const boundedSpec = boundedUploadSpecs[id];
    const boundedMethodBody = boundedSpec && uploadReadSource.match(new RegExp(`public async ${boundedSpec.sourceMethod}\\([\\s\\S]*?\\n  \\}`, 'u'))?.[0];
    const boundedMethodCalls = boundedMethodBody ? parseSdkHttpCalls(boundedMethodBody, 'libs/audio-video-client/src/operations.ts') : [];
    const boundedCanonicalOperation = Boolean(boundedSpec && disposition?.disposition === 'BOUNDED_CANONICAL_OPERATION'
      && disposition.type === 'DOMAIN_COMMAND' && disposition.operationId
      && disposition.operationId === boundedSpec.operationId && operationIds.has(disposition.operationId)
      && disposition.ownerDecisionRef === '.product-experience/decision-log.md#PXD-051'
      && boundedMethodCalls.some(call => call.method === boundedSpec.method && normalizeRoutePath(call.path) === normalizeRoutePath(boundedSpec.path))
      && (input.sdkCalls ?? []).some(call => call.source === 'libs/audio-video-client/src/operations.ts'
        && call.method === boundedSpec.method && normalizeRoutePath(call.path) === normalizeRoutePath(boundedSpec.path)));
    if (canonicalRead || canonicalUploadRead || boundedCanonicalOperation || (disposition && ["CLIENT_ONLY", "TRANSPORT_ONLY", "PROVIDER_ADMIN", "NOT_ADMITTED"].includes(disposition.disposition))) {
      reconciledFindings.push({ finding, disposition: disposition.disposition });
    } else {
      gaps.push(finding);
    }
  }
  for (const entry of sdkOpenApiDispositions.values()) {
    if (!sdkOperationIdSet.has(entry.identity)) gaps.push(`stale SDK OpenAPI disposition has no current SDK identity: ${entry.identity}`);
  }
  const sdkCalls = input.sdkCalls ?? input.sdkPaths ?? [];
  const routeDispositions = input.sdkRouteDispositions ?? [];
  const dispositionMap = new Map(routeDispositions.map((entry) => [routeDispositionKey(entry), entry]));
  const usedRouteDispositions = new Set();
  for (const entry of sdkCalls) {
    if (!entry.method || !/^(GET|POST|PUT|PATCH|DELETE)$/i.test(entry.method)) {
      gaps.push(`HTTP method unparsed/ambiguous: ${entry.source} ${entry.path}; not compared with runtime route`);
      continue;
    }
    const normalizedPath = normalizeRoutePath(entry.path);
    if (runtime.some((route) => route.method.toUpperCase() === entry.method.toUpperCase()
      && normalizeRoutePath(route.path) === normalizedPath)) continue;
    const samePath = runtime.filter((route) => normalizeRoutePath(route.path) === normalizedPath);
    const finding = samePath.length
      ? `client method divergence: ${entry.source} ${entry.method.toUpperCase()} ${entry.path} conflicts with runtime ${samePath.map(routeKey).join(", ")}`
      : `client path divergence: ${entry.source} ${entry.method.toUpperCase()} ${entry.path} is absent from runtime route manifest`;
    const dispositionKey = routeDispositionKey(entry);
    const explicitDisposition = dispositionMap.get(dispositionKey);
    if (explicitDisposition?.disposition === "NOT_ADMITTED") {
      usedRouteDispositions.add(dispositionKey);
      reconciledFindings.push({ finding, disposition: explicitDisposition.disposition });
      continue;
    }
    gaps.push(finding);
  }
  for (const [key, entry] of dispositionMap) {
    if (!usedRouteDispositions.has(key)) gaps.push(`stale SDK route disposition has no matching current divergence: ${entry.source} ${entry.method} ${entry.path}`);
  }
  if ((input.sdkRegistryOperationCount ?? 0) > (input.sdkRegistryHttpVerbCount ?? 0)) {
    const methodCoverageIsSourceParsed = sdkCalls.every((entry) => entry.method && /^(GET|POST|PUT|PATCH|DELETE)$/i.test(entry.method));
    const finding = `HTTP method unparsed/ambiguous: SDK operation registry has ${input.sdkRegistryOperationCount} entries but only ${input.sdkRegistryHttpVerbCount} explicit HTTP-verb bindings; source call-sites below are checked independently`;
    if (methodCoverageIsSourceParsed) {
      reconciledFindings.push({
        finding,
        disposition: "registry-method-fields-and-source-call-sites-are-distinct-populations; all-observed-call-sites-have-source-parsed-verbs",
      });
    } else {
      gaps.push(finding);
    }
  }

  const protoIds = (input.protoFiles ?? []).flatMap(parseProtoRpcs);
  const grpcRegistryIds = [...(input.grpcRegistry ?? "").matchAll(/^    service: (\w+)\n    method: (\w+)/gm)].map((m) => `${m[1]}.${m[2]}`);
  uniqueBy(protoIds, (v) => v, "protobuf RPC identity", gaps);
  uniqueBy(grpcRegistryIds, (v) => v, "gRPC registry identity", gaps);
  for (const id of protoIds) if (!grpcRegistryIds.includes(id)) gaps.push(`protobuf RPC missing from gRPC registry: ${id}`);
  for (const id of grpcRegistryIds) if (!protoIds.includes(id)) gaps.push(`gRPC registry entry missing from protobuf: ${id}`);

  const toolIds = [...(input.agentToolRegistry ?? "").matchAll(/^  - id: ([^\n]+)/gm)].map((m) => m[1].trim());
  const typeNames = [...(input.types ?? "").matchAll(/^export type (\w+)\s*=/gm)].map((m) => m[1]);
  const schemaNames = [...(input.types ?? "").matchAll(/^export const (\w+)Schema\s*=/gm)].map((m) => m[1]);
  if (!toolIds.length) gaps.push("Agent Tool contract inventory is missing or empty");
  if (!typeNames.length && !schemaNames.length) gaps.push("TypeScript contract inventory is missing or empty");
  if (typeNames.length || schemaNames.length) {
    let typedBindingManifest;
    try {
      typedBindingManifest = typeof input.typedContractBindings === "string"
        ? JSON.parse(input.typedContractBindings)
        : input.typedContractBindings;
    } catch (error) {
      gaps.push(`typed contract binding catalog is invalid JSON: ${error.message}`);
    }
    if (typedBindingManifest?.schemaVersion === "media.typed-interface-binding.v1") {
      gaps.push(...analyzeTypedContractBindings({
        typeNames,
        schemaNames,
        typedContractBindings: typedBindingManifest,
        domainObjectSource: input.pdp1DomainObjects,
        stateModelSource: input.pdp0StateModels,
        operationSource: input.pdp1Operations,
      }));
    } else {
      const typedBindingErrors = validateTypedContractBindings(
        typedBindingManifest,
        input.types ?? "",
        input.pdp1DomainObjects ?? "",
        input.pdp1Operations ?? "",
      );
      for (const error of typedBindingErrors) gaps.push(`typed contract binding: ${error}`);
    }
  }
  if (toolIds.length) {
    const finding = `Agent Tool structural inventory found ${toolIds.length} tools; operation bindings and complete input/result contract parity remain pending`;
    if (toolIds.length === 4 && exactAgentToolNotAdmittedDisposition(input)) {
      reconciledFindings.push({
        finding,
        disposition: "all-four-tool-boundaries-explicitly-unsupported-and-execution-NOT_ADMITTED",
      });
    } else {
      gaps.push(finding);
    }
  }
  // SDK method identities and HTTP call sites are different populations. The
  // call-site parser above reports an unparsed method individually; a registry
  // record without an `httpMethod` is not evidence that the source call site is
  // ambiguous, so do not emit the old aggregate false positive.

  const operationStatus = input.pdp1Operations.match(/^scopeStatus:\s*([^\n]+)/m)?.[1]?.trim() ?? "missing";
  const operationAcceptance = canonicalOperationAcceptance(input.pdp1Operations);
  const semanticUnresolved = !operationAcceptance.complete;
  const retiredFindings = retiredSdkRetryFindings(input.sdkSourceFiles);
  if (semanticUnresolved) gaps.push(`semantic binding unresolved: PDP-1 operations remain ${operationStatus}; structural identities are not accepted mappings`);
  // Source-currentness survives acceptance: a completed operation inventory whose source or wire
  // file drifted past its pinned current-source review is a stale-review finding, never silently absorbed.
  if (!semanticUnresolved && input.operationCurrentSourceReview && !exactOperationSourceReview(input)) {
    gaps.push("semantic binding review stale: PDP-1 operations or wire source changed after pinned current-source review");
  }
  if (!input.pdp1Operations.includes("bindingStatus:")) gaps.push("semantic binding unresolved: PDP-1 binding status is absent");
  if (mode === "definition-only") {
    const toolFinding = gaps.find((gap) => gap === `Agent Tool structural inventory found ${toolIds.length} tools; operation bindings and complete input/result contract parity remain pending`);
    if (toolFinding && toolIds.length === 4 && exactAgentDefinitionBoundary(input)) {
      gaps.splice(gaps.indexOf(toolFinding), 1);
      deferredFindings.push({
        id: "agent-tool-runtime-and-shared-admission",
        status: DEFINITION_ONLY_DEFERRED,
        finding: toolFinding,
        reason: "The four exact Media definitions and source joins are present; runtime and Shared admission are separate from development definition completion.",
      });
    } else if (toolFinding) {
      gaps.push("definition-only prerequisite failed: exact four-tool source definitions, operation joins, or NOT_ADMITTED/NOT_BOUND boundary are invalid");
    } else {
      const dispositionedToolFinding = reconciledFindings.find(({ finding }) => finding === `Agent Tool structural inventory found ${toolIds.length} tools; operation bindings and complete input/result contract parity remain pending`);
      if (dispositionedToolFinding && toolIds.length === 4 && exactAgentDefinitionBoundary(input)) {
        reconciledFindings.splice(reconciledFindings.indexOf(dispositionedToolFinding), 1);
        deferredFindings.push({
          id: "agent-tool-runtime-and-shared-admission",
          status: DEFINITION_ONLY_DEFERRED,
          finding: dispositionedToolFinding.finding,
          reason: "All four exact handler boundaries are deliberately unsupported and NOT_ADMITTED; execution and Shared admission are separate from development definition completion.",
        });
      } else if (dispositionedToolFinding && toolIds.length === 4) {
        reconciledFindings.splice(reconciledFindings.indexOf(dispositionedToolFinding), 1);
        gaps.push("definition-only prerequisite failed: exact four-tool source definitions, operation joins, or NOT_ADMITTED/NOT_BOUND boundary are invalid");
      }
    }
    const operationFinding = gaps.find((gap) => gap === `semantic binding unresolved: PDP-1 operations remain ${operationStatus}; structural identities are not accepted mappings`);
    if (operationFinding && operationStatus.startsWith("proposal-only;")
      && exactProposalOperationInventory(input) && exactOperationSourceReview(input)) {
      gaps.splice(gaps.indexOf(operationFinding), 1);
      deferredFindings.push({
        id: "pdp1-owner-acceptance-and-runtime-admission",
        status: DEFINITION_ONLY_DEFERRED,
        finding: operationFinding,
        reason: "The exact 14-row proposal inventory remains diagnostic; current operation and 79-wire source reviews are pinned and reconciled, while owner acceptance and runtime admission are not development-definition exit criteria.",
      });
    }
  }
  // Keep the frozen source-observation census separate from newer typed
  // contract validation gaps. A new Media-owned type reference can add a
  // definition blocker, but it does not rewrite the historical 47-finding
  // inventory or its two open acceptance findings.
  const historicalGaps = [...gaps, ...deferredFindings.map(({ finding }) => finding)]
    .filter((gap) => gap.startsWith("Agent Tool structural inventory")
      || gap.startsWith("semantic binding unresolved:"));
  const typedContractGaps = gaps.filter((gap) => gap.startsWith("typed contract binding:"));

  return {
    structural: {
      openapiRoutes: openapi.length,
      runtimeRoutes: runtime.length,
      httpRegistryRoutes: httpRegistry.length,
      grpcRegistryRpcs: grpcRegistryIds.length,
      protobufRpcs: protoIds.length,
      typescriptTypes: typeNames.length,
      typescriptSchemas: schemaNames.length,
      agentTools: toolIds.length,
      sdkOperationIds: (input.sdkOperationIds ?? []).length,
      sdkHttpCallSites: sdkCalls.length,
    },
    semanticStatus: semanticUnresolved ? "UNRESOLVED" : "REVIEW_REQUIRED",
    mode,
    deferredFindings,
    observedFindingCount: gaps.length + deferredFindings.length + reconciledFindings.length,
    historicalObservedFindingCount: historicalGaps.length + reconciledFindings.length,
    operationAcceptance,
    retiredFindings,
    historicalFindingCount: historicalGaps.length + reconciledFindings.length + retiredFindings.length,
    historicalDispositionedCount: reconciledFindings.length + retiredFindings.length,
    historicalUnresolvedCount: historicalGaps.length,
    typedContractGaps,
    reconciledFindings,
    gaps,
    passed: gaps.length === 0,
  };
}

export function collectLiveInput() {
  const operationFiles = [
    "modules/speech/stt-service/src/main/proto/stt_service.proto",
    "modules/speech/tts-service/src/main/proto/tts_service.proto",
    "modules/vision/vision-service/src/main/proto/vision_service.proto",
    "modules/intelligence/multimodal-service/src/main/proto/multimodal_service.proto",
  ];
  const operationClient = read("libs/audio-video-client/src/operations.ts");
  const facadeClient = read("libs/audio-video-client/src/index.ts");
  const sdkSourceFiles = discoverSdkSourceFiles(root);
  const operationRegistry = read(".product-experience/pdp-3-product-experience/sdk/operation-registry.yaml");
  const operationParity = read(".product-experience/interface-parity/operation-parity.yaml");
  const sdkCalls = [
    ...parseSdkHttpCalls(operationClient, "libs/audio-video-client/src/operations.ts"),
    ...parseSdkHttpCalls(facadeClient, "libs/audio-video-client/src/index.ts"),
  ];
  const sdkRegistryOperationCount = [...operationRegistry.matchAll(/^  - id:/gm)].length;
  const sdkRegistryHttpVerbCount = [...operationRegistry.matchAll(/^\s+httpMethod:/gm)].length;
  return {
    openapi: read("contracts/openapi/media.yaml"),
    runtimeManifest: read("config/route-manifest.json"),
    httpRegistry: read(".product-experience/pdp-3-product-experience/api/api-registry.yaml"),
    grpcRegistry: read(".product-experience/pdp-3-product-experience/grpc/service-registry.yaml"),
    protoFiles: operationFiles.map(read),
    sdkOperationIds: parseSdkRegistryMethods(operationRegistry, sdkSourceFiles).map(({ id }) => id),
    sdkCalls,
    sdkSourceFiles,
    sdkRouteDispositions: parseNotAdmittedSdkRoutes(operationParity),
    sdkOpenApiDispositions: parseSdkOpenApiDispositions(operationParity),
    sdkRegistryOperationCount,
    sdkRegistryHttpVerbCount,
    types: read("libs/audio-video-types/src/contracts.ts"),
    typedContractBindings: read(".product-experience/interface-parity/typed-contract-bindings.json"),
    pdp1DomainObjects: read(".product-experience/pdp-1-domain-data/domain-objects.yaml"),
    agentToolRegistry: read(".product-experience/pdp-3-product-experience/agent-tools/tool-registry.yaml"),
    agentToolRuntimeDispositions: read(".product-experience/pdp-3-product-experience/agent-tools/runtime-dispositions.json"),
    agentToolConventions: read(TOOL_CONVENTIONS_PATH),
    ownerActionWireContracts: read(".product-experience/pdp-1-domain-data/owner-action-wire-contracts.yaml"),
    operationCurrentSourceReview: read(OPERATION_REVIEW_PATH),
    pdp1Operations: read(".product-experience/pdp-1-domain-data/operations.yaml"),
    pdp0StateModels: read(".product-experience/pdp-0-product-truth/state-models.yaml"),
  };
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))) {
  const args = process.argv.slice(2);
  const unknownArgs = args.filter((arg) => arg !== "--definition-only");
  if (unknownArgs.length) {
    console.error(`unknown argument(s): ${unknownArgs.join(", ")}`);
    process.exitCode = 2;
  } else {
  const mode = args.includes("--definition-only") ? "definition-only" : "strict";
  const result = analyzeContractParity(collectLiveInput(), { mode });
  console.log(`Media contract parity${mode === "definition-only" ? " (definition-only)" : ""}: ${result.passed ? "PASS" : "NON-GREEN"}`);
  console.log(`  structural inventory: ${JSON.stringify(result.structural)}`);
  console.log(`  semantic binding: ${result.semanticStatus}`);
  console.log(`  source findings audited: ${result.observedFindingCount} (${result.reconciledFindings.length} dispositioned; ${result.gaps.length} unresolved)`);
  console.log(`  historical source findings: ${result.historicalFindingCount} (${result.historicalDispositionedCount} dispositioned; ${result.historicalUnresolvedCount} unresolved; ${result.retiredFindings.length} retired routes)`);
  if (result.typedContractGaps.length) console.log(`  current typed-contract definition gaps: ${result.typedContractGaps.length}`);
  if (result.reconciledFindings.length) {
    console.log(`  source-dispositioned findings: ${result.reconciledFindings.length}`);
  }
  if (result.deferredFindings.length) {
    console.log(`  deferred for development completion: ${result.deferredFindings.length}`);
    for (const row of result.deferredFindings) console.log(`  - ${row.id}: ${row.status}`);
  }
  if (result.gaps.length) {
    console.error(`  explicit gaps (${result.gaps.length}):`);
    for (const gap of result.gaps) console.error(`  - ${gap}`);
    process.exitCode = 1;
  }
  }
}
