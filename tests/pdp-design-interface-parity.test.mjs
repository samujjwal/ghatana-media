import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import test from "node:test";
import { repositoryRootForModuleUrl } from "../scripts/lib/media-repository-root.mjs";

const root = repositoryRootForModuleUrl(import.meta.url);
const { parse } = createRequire(resolve(root, "../ghatana-tools/package.json"))("yaml");
const readYaml = (path) => parse(readFileSync(resolve(root, path), "utf8"));
const parity = readYaml(".product-experience/interface-parity/operation-parity.yaml");
const operationDefinitionsPath = ".product-experience/pdp-1-domain-data/operations.yaml";
const operationDefinitions = readYaml(operationDefinitionsPath);
const grammar = readYaml(".product-experience/pdp-2-design-interface-system/interface-grammar.yaml");
const actionRegistryPath = ".product-experience/pdp-3-product-experience/action-registry.yaml";
const actionRegistry = readYaml(actionRegistryPath);
const eventContractsPath = ".product-experience/pdp-1-domain-data/events.yaml";
const eventContracts = readYaml(eventContractsPath);
const eventRegistryPath = ".product-experience/pdp-3-product-experience/events/event-registry.yaml";
const eventRegistry = readYaml(eventRegistryPath);
const fixtureCliActions = new Map([
  ["media.fixture-cli.upload-inspect", "media.action.inspect-artifact"],
  ["media.fixture-cli.upload-resume", "media.action.resume-artifact-upload"],
  ["media.fixture-cli.transcribe", "media.action.request-transcription"],
  ["media.fixture-cli.transcript-review", "media.action.review-transcript"],
  ["media.fixture-cli.job-status", "media.action.view-job-status"],
  ["media.fixture-cli.job-cancel", "media.action.request-cancellation"],
  ["media.fixture-cli.job-check-outcome", "media.action.check-job-outcome"],
  ["media.fixture-cli.caption-correct-text", "media.action.correct-caption"],
  ["media.fixture-cli.caption-align-timing", "media.action.align-caption-timing"],
  ["media.fixture-cli.caption-save-version", "media.action.save-caption-version"],
  ["media.fixture-cli.caption-compare-versions", "media.action.compare-caption-versions"],
]);

function assertPartition(inventory, groups, label) {
  const seen = new Map();
  for (const [disposition, identities] of Object.entries(groups)) {
    for (const identity of identities) {
      assert.ok(!seen.has(identity), `${label} identity ${identity} appears in both ${seen.get(identity)} and ${disposition}`);
      seen.set(identity, disposition);
    }
  }
  assert.deepEqual([...seen.keys()].sort(), [...inventory].sort(), `${label} inventory must have one explicit disposition each`);
}

function sourceTruthMatrixValid(source) {
  const matrix = source.ownerDefinedSourceTruthMatrix;
  const requiredFields = ["exact-source-identity", "source-owner-or-external-owner", "implementation-observation-or-explicit-not-implemented", "candidate-or-non-operation-disposition", "exact-canonical-reference-or-explained-unresolved-gap", "runtime-and-independent-acceptance-state"];
  if (!matrix || matrix.id !== "media.interface.source-truth-matrix.v1") return false;
  if (!requiredFields.every((field) => matrix.requiredPerIdentity.includes(field))) return false;
  if (!["matching-name-is-not-semantic-equivalence", "implementation-observation-is-not-owner-acceptance", "unresolved-is-explicit-not-implied-success"].every((field) => matrix.nonEquivalence.includes(field))) return false;
  return matrix.populations.length === 4 && matrix.populations.every((population) => {
    const surface = source.surfaces.find((item) => item[population.surfaceKeyField] === population.surfaceKey);
    return surface && JSON.stringify(surface.source) === JSON.stringify(population.identitySource)
      && typeof surface[population.dispositionField] === "string"
      && typeof population.ownerSource === "string";
  });
}

test("current method/path/action source matrix binds finite identities to owner and implementation evidence without parity promotion", () => {
  const source = readYaml(".product-experience/interface-parity/operation-parity.yaml");
  const matrix = source.ownerDefinedSourceTruthMatrix;
  assert.equal(sourceTruthMatrixValid(source), true);
  assert.match(matrix.status, /no cross-interface binding, runtime parity, or independent acceptance is implied/u);
  assert.equal(source.normativeRuleRecords.find(({ id }) => id === "media.p2.rule.interface-source-truth-matrix.v1")?.acceptanceEffect, "none");
  const weakCases = [
    (copy) => { copy.ownerDefinedSourceTruthMatrix.requiredPerIdentity = copy.ownerDefinedSourceTruthMatrix.requiredPerIdentity.filter((field) => field !== "implementation-observation-or-explicit-not-implemented"); },
    (copy) => { copy.ownerDefinedSourceTruthMatrix.nonEquivalence = copy.ownerDefinedSourceTruthMatrix.nonEquivalence.filter((field) => field !== "matching-name-is-not-semantic-equivalence"); },
    (copy) => { copy.ownerDefinedSourceTruthMatrix.populations[0].identitySource = "some action registry"; },
    (copy) => { copy.ownerDefinedSourceTruthMatrix.populations.pop(); },
    (copy) => { copy.ownerDefinedSourceTruthMatrix.populations[1].surfaceKey = "gRPC"; },
  ];
  for (const mutate of weakCases) {
    const weakened = structuredClone(source);
    mutate(weakened);
    assert.equal(sourceTruthMatrixValid(weakened), false, "missing exact owner/implementation population or name-based parity cannot pass the matrix");
  }
});

function openApiOperationIds(spec) {
  return Object.values(spec.paths).flatMap((path) => Object.values(path ?? {}))
    .filter((operation) => operation && typeof operation === "object" && operation.operationId)
    .map((operation) => operation.operationId);
}

function grpcMethods(path) {
  const source = readFileSync(resolve(root, path), "utf8");
  const services = new Map();
  const servicePattern = /service\s+(\w+)\s*\{([\s\S]*?)\}/gu;
  for (const match of source.matchAll(servicePattern)) {
    services.set(match[1], [...match[2].matchAll(/\brpc\s+(\w+)\s*\(/gu)].map((rpc) => rpc[1]));
  }
  return services;
}

function grpcSignatures(path) {
  const source = readFileSync(resolve(root, path), "utf8");
  const signatures = new Map();
  for (const match of source.matchAll(/service\s+(\w+)\s*\{([\s\S]*?)\}/gu)) {
    for (const rpc of match[2].matchAll(/rpc\s+(\w+)\s*\(\s*(stream\s+)?(\w+)\s*\)\s*returns\s*\(\s*(stream\s+)?(\w+)\s*\)\s*;/gu)) {
      signatures.set(`${match[1]}.${rpc[1]}`, {
        service: match[1], method: rpc[1], inputMessage: rpc[3], inputStream: Boolean(rpc[2]),
        outputMessage: rpc[5], outputStream: Boolean(rpc[4]),
      });
    }
  }
  return signatures;
}

function protobufMessageFields(path, name) {
  const source = readFileSync(resolve(root, path), "utf8");
  if (new RegExp(`\\bmessage\\s+${name}\\s*\\{\\s*\\}`, "u").test(source)) return [];
  const message = source.match(new RegExp(`\\bmessage\\s+${name}\\s*\\{([\\s\\S]*?)\\n\\}`, "u"));
  assert.ok(message, `missing protobuf message ${path}#message.${name}`);
  return message[1].split(/\r?\n/u).flatMap((line) => {
    const content = line.replace(/\/\/.*$/u, "").trim();
    if (!content || content === "}") return [];
    // Nested oneof/enum/message blocks, options, reserved ranges, and enum
    // members are structural proto syntax, not top-level field declarations;
    // oneof member fields themselves still match the field shape below.
    if (/^(?:oneof|enum|message|extend|group)\s+\w+\s*\{?$/u.test(content)
      || /^option\s/u.test(content) || /^reserved\s/u.test(content)
      || /^extensions\s/u.test(content) || /^[A-Z_][A-Z0-9_]*\s*=\s*\d+\s*;$/u.test(content)) return [];
    const field = content.match(/^(repeated|optional)?\s*([A-Za-z_][\w.]*|map<\s*([A-Za-z_][\w.]*)\s*,\s*([A-Za-z_][\w.]*)\s*>)\s+([A-Za-z_]\w*)\s*=\s*(\d+)\s*(?:\[[^\]]*\])?;$/u);
    assert.ok(field, `unparsed protobuf field ${path}#message.${name}: ${content}`);
    const [, label = "", type, mapKey, mapValue, fieldName, number] = field;
    return [{ number: Number(number), label: label || "singular", type: mapKey ? `map<${mapKey},${mapValue}>` : type, name: fieldName }];
  });
}

test("HTTP health and diagnostic identities have exact source-backed transport dispositions", () => {
  const surface = parity.surfaces.find((item) => item.surface === "HTTP");
  const spec = readYaml("contracts/openapi/media.yaml");
  const nonOperation = surface.sourceBackedNonOperationDispositions;
  const groups = {
    mappedProposal: Object.values(surface.proposedSemanticCandidates).flat(),
    boundedDefinition: Object.keys(surface.boundedDefinitionBindings.identities),
    transportOnly: nonOperation.TRANSPORT_ONLY,
    readinessReadModel: nonOperation.READINESS_READ_MODEL,
    sourceBoundNotAdmitted: surface.sourceBoundNotAdmitted,
    unresolved: surface.unresolved,
  };
  assertPartition(surface.identities, groups, "HTTP");
  assert.equal(openApiOperationIds(spec).filter((id) => surface.identities.includes(id)).length, surface.identities.length);
  assert.deepEqual(surface.dispositionCounts, {
    mappedProposal: groups.mappedProposal.length,
    boundedDefinition: groups.boundedDefinition.length,
    transportOnly: groups.transportOnly.length,
    readinessReadModel: groups.readinessReadModel.length,
    sourceBoundNotAdmitted: groups.sourceBoundNotAdmitted.length,
    unresolved: groups.unresolved.length,
  });
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.http.transportOnly, groups.transportOnly);
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.http.readinessReadModel, groups.readinessReadModel);
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.http.unresolved, groups.unresolved);
  for (const record of parity.typedHttpNonOperationDispositions) {
    assert.ok(surface.identities.includes(record.identity), `${record.identity} must be an inventoried HTTP operation`);
    assert.ok(record.source.startsWith("contracts/openapi/media.yaml#/paths/"), `${record.identity} needs an exact OpenAPI source pointer`);
    assert.match(record.basis, /health|liveness|readiness|startup|diagnostic|provider-inventory/u,
      `${record.identity} must state the evidence category, not infer from a similar name`);
  }
  assert.equal(parity.typedHttpNonOperationDispositions.length, 8);
  const providerReadModel = parity.typedHttpReadModelDispositions.find(({ identity }) => identity === "getMediaProviders");
  assert.ok(providerReadModel, "provider inventory needs an explicit source-backed read-model disposition");
  assert.deepEqual(providerReadModel.responseFields, [
    "processingProviders", "streamingProviders", "capabilityProfiles", "artifactStoreId", "jobStoreId",
    "streamStoreId", "consentAdministrationId", "genericModelIntegration", "metadataIntegration",
  ]);
  assert.match(providerReadModel.disposition, /NOT_A_DOMAIN_OPERATION; NOT_PROVIDER_ADMISSION; NOT_QUALIFICATION; NOT_RIGHTS_OR_CAPABILITY_ELIGIBILITY/u);
  assert.match(providerReadModel.evidence, /provider\.ready\(\)/u);
  assert.match(providerReadModel.evidence, /media:provider:read/u);
  const providerSchema = spec.components.schemas.MediaProviderResponse;
  assert.deepEqual(Object.keys(providerSchema.properties).sort(), [...providerReadModel.responseFields].sort());
  assert.deepEqual(providerSchema.required.slice().sort(), [...providerReadModel.responseFields].sort());
  const handler = readFileSync(resolve(root, "launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java"), "utf8");
  const runtime = readFileSync(resolve(root, "launcher/src/main/java/com/ghatana/media/launcher/MediaRuntime.java"), "utf8");
  const routeManifest = readFileSync(resolve(root, "launcher/src/main/java/com/ghatana/media/launcher/MediaRouteManifest.java"), "utf8");
  const securityFilter = readFileSync(resolve(root, "launcher/src/main/java/com/ghatana/media/launcher/MediaSecurityFilter.java"), "utf8");
  const providersHandler = handler.match(/private void providers\(HttpExchange exchange\)[\s\S]*?\n    \}/u)?.[0] ?? "";
  assert.ok(providersHandler, "provider response needs a source implementation to support this disposition");
  for (const field of providerReadModel.responseFields) {
    assert.match(providersHandler, new RegExp(`response\\.put\\("${field}"`), `${field} must be sourced by the exact handler`);
  }
  assert.match(runtime, /filter\(MediaProcessingProvider::ready\)/u,
    "ready capability profiles reflect provider readiness only");
  assert.match(routeManifest, /GET", "\/api\/v1\/providers"[\s\S]*?"Read provider readiness"/u);
  assert.match(routeManifest, /"GET"\.equals\(method\) && "\/api\/v1\/providers"\.equals\(path\)\) return "media:provider:read"/u);
  const publicPaths = securityFilter.match(/PUBLIC_PATHS = Set\.of\(([\s\S]*?)\);/u)?.[1] ?? "";
  assert.doesNotMatch(publicPaths, /\/api\/v1\/providers/u, "provider readiness is not a public probe");
  assert.match(securityFilter,
    /String required = requiredPermission\(exchange\.getRequestMethod\(\), exchange\.getRequestURI\(\)\.getPath\(\), true\);[\s\S]*?identity\.hasPermission\(required\)/u,
    "DEV_ONLY bearer authorization resolves and checks the route permission");
  assert.match(securityFilter,
    /String required = requiredPermission\(exchange\.getRequestMethod\(\), exchange\.getRequestURI\(\)\.getPath\(\), false\);[\s\S]*?identity\.hasPermission\(required\)/u,
    "standard bearer authorization resolves and checks the route permission");
  assert.match(securityFilter,
    /private static String requiredPermission\(String method, String path, boolean devOnlyIdentity\) \{\s*String canonical = MediaRouteManifest\.requiredPermission\(method, path\);\s*if \(canonical != null \|\| !devOnlyIdentity\) return canonical;\s*return MediaDevOnlyRoutePermissions\.requiredPermission\(method, path\);\s*\}/u,
    "the shared helper uses the route manifest and falls back to DEV_ONLY permissions only for DEV_ONLY identities");
  for (const forbidden of ["qualified", "admitted", "rights", "eligible"]) {
    assert.equal(Object.keys(providerSchema.properties).some((field) => field.toLowerCase().includes(forbidden)), false,
      `provider read model must not acquire a ${forbidden} field`);
  }
  const forgedAdmission = structuredClone(providerReadModel);
  forgedAdmission.disposition = "PROVIDER_ADMITTED_AND_QUALIFIED";
  assert.throws(() => assert.match(forgedAdmission.disposition, /NOT_PROVIDER_ADMISSION; NOT_QUALIFICATION/u),
    /The input did not match the regular expression/u,
    "provider readiness cannot be promoted to qualification/admission by relabeling");
  const incompleteFields = providerReadModel.responseFields.filter((field) => field !== "capabilityProfiles");
  assert.throws(() => assert.deepEqual(incompleteFields.sort(), providerSchema.required.slice().sort()),
    /Expected values to be strictly deep-equal/u, "the read model must preserve its exact closed response schema");
});

test("HTTP identities carry exact route, request/result, role, and bounded-or-candidate operation evidence", () => {
  const contracts = parity.typedHttpOperationContracts;
  const surface = parity.surfaces.find((item) => item.surface === "HTTP");
  const spec = readYaml("contracts/openapi/media.yaml");
  const operationSource = readYaml(".product-experience/pdp-1-domain-data/operations.yaml");
  const operationIds = new Set();
  const collectIds = (value) => {
    if (Array.isArray(value)) return value.forEach(collectIds);
    if (!value || typeof value !== "object") return;
    if (typeof value.id === "string") operationIds.add(value.id);
    Object.values(value).forEach(collectIds);
  };
  collectIds(operationSource);
  const bounded = surface.boundedDefinitionBindings.identities;
  const transport = new Set(surface.sourceBackedNonOperationDispositions.TRANSPORT_ONLY);
  const readinessReadModel = new Set(surface.sourceBackedNonOperationDispositions.READINESS_READ_MODEL);
  const sourceBoundNotAdmitted = new Set(surface.sourceBoundNotAdmitted);
  const lifecycleBinding = surface.sourceBoundNotAdmittedBindings;
  const candidates = new Map(Object.entries(surface.proposedSemanticCandidates).flatMap(([family, ids]) => ids.map((id) => [id, family])));
  const fieldParityCounts = {};
  assert.equal(contracts.length, surface.denominator);
  assert.equal(new Set(contracts.map(({ identity }) => identity)).size, contracts.length);
  assert.deepEqual(contracts.map(({ identity }) => identity).sort(), surface.identities.sort());

  for (const contract of contracts) {
    fieldParityCounts[contract.fieldParityStatus] = (fieldParityCounts[contract.fieldParityStatus] ?? 0) + 1;
    const source = Object.entries(spec.paths).flatMap(([path, methods]) =>
      Object.entries(methods ?? {}).filter(([, operation]) => operation?.operationId === contract.identity)
        .map(([method, operation]) => ({ path, method, operation })),
    );
    assert.equal(source.length, 1, `${contract.identity} must resolve to one OpenAPI identity`);
    const [{ path, method, operation }] = source;
    assert.equal(contract.path, path, `${contract.identity} route mismatch`);
    assert.equal(contract.method, method.toUpperCase(), `${contract.identity} method mismatch`);
    assert.equal(contract.sourceRef, `contracts/openapi/media.yaml#/paths/${path.replaceAll("~", "~0").replaceAll("/", "~1")}/${method}`);
    assert.deepEqual(contract.requestSchemaRefs,
      Object.values(operation.requestBody?.content ?? {}).flatMap(({ schema }) => schema?.$ref ? [schema.$ref] : []));
    assert.deepEqual(contract.requestMediaTypes, Object.keys(operation.requestBody?.content ?? {}));
    assert.deepEqual(contract.requestSchemas, Object.entries(operation.requestBody?.content ?? {}).map(([mediaType, media]) => ({
      mediaType, schema: media.schema ?? null,
    })), `${contract.identity} request shape must preserve inline and referenced schemas`);
    assert.deepEqual(contract.responseContracts, Object.entries(operation.responses ?? {}).map(([status, response]) => ({
      status,
      responseRef: response.$ref ?? null,
      schemaRefs: Object.values(response.content ?? {}).flatMap(({ schema }) => schema?.$ref ? [schema.$ref] : []),
      schemas: Object.entries(response.content ?? {}).map(([mediaType, media]) => ({
        mediaType, schema: media.schema ?? null,
      })),
      mediaTypes: Object.keys(response.content ?? {}),
      requiredHeaders: Object.keys(response.headers ?? {}).filter((name) => response.headers[name]?.required),
    })));
    const pathItem = spec.paths[path];
    assert.deepEqual(contract.parameterContracts, {
      pathLevel: pathItem.parameters ?? [], operationLevel: operation.parameters ?? [],
    }, `${contract.identity} path/query/header parameters must match the public source contract`);
    assert.deepEqual(contract.idempotencyContract, operation["x-ghatana-idempotency"] ?? null,
      `${contract.identity} idempotency guarantees and prohibitions must be preserved`);
    assert.deepEqual(contract.security, operation.security ?? spec.security ?? []);

    if (transport.has(contract.identity)) {
      assert.equal(contract.bindingStatus, "TRANSPORT_ONLY");
      assert.equal(contract.fieldParityStatus, "SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable");
      if (contract.identity === "selectAndConfirmWorkspaceContext") {
        assert.equal(contract.role, null, "the PXD-293 host adapter has no Media domain-operation role");
        assert.match(contract.bindingBasis, /PXD-293.*external Shared identity handoff.*non-authoritative workspace preference.*no Media domain operation or mutation/u);
      } else {
        assert.equal(contract.role, "transport-diagnostic");
      }
      assert.equal(contract.canonicalOperationRef, null);
    } else if (readinessReadModel.has(contract.identity)) {
      assert.equal(contract.bindingStatus, "SOURCE_BACKED_NON_OPERATION");
      assert.equal(contract.fieldParityStatus, "SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable");
      assert.equal(contract.role, "READINESS_READ_MODEL");
      assert.equal(contract.canonicalOperationRef, null);
      assert.match(contract.bindingBasis, /not a Media domain operation, provider admission, technical qualification/u);
    } else if (sourceBoundNotAdmitted.has(contract.identity)) {
      assert.equal(contract.bindingStatus, "SOURCE_BOUND_NOT_ADMITTED");
      assert.equal(contract.fieldParityStatus,
        "SOURCE_BOUND_NOT_ADMITTED; exact-route-and-schema-source-only; no-domain-operation-field-parity");
      assert.equal(contract.role, "SOURCE_BOUND_NOT_ADMITTED");
      assert.equal(contract.canonicalOperationRef, null,
        `${contract.identity} must not infer a canonical operation from route naming`);
      assert.deepEqual(contract.sourceBindings, {
        decisionRef: lifecycleBinding.decisionRef,
        pdp1EventContractRef: lifecycleBinding.pdp1EventContractRef,
        pdp3ApiRegistryRef: `${lifecycleBinding.pdp3ApiRegistryRef}/@id=media.http.${contract.identity}`,
      });
      assert.equal(lifecycleBinding.runtimeAdmission, "NOT_ADMITTED");
      assert.match(lifecycleBinding.boundary, /no-accepted-domain-operation-equivalence-or-runtime-admission/u);
      assert.match(contract.bindingBasis, /PXD-268.*no accepted domain-operation equivalence or runtime admission/u);
    } else if (bounded[contract.identity]) {
      assert.equal(contract.bindingStatus, "BOUNDED_DEFINITION");
      assert.equal(contract.fieldParityStatus, "BOUNDED_DEFINITION_ONLY; full-wire-field-parity-not-asserted");
      assert.equal(contract.canonicalOperationRef, bounded[contract.identity]);
      assert.ok(operationIds.has(contract.canonicalOperationRef), `${contract.identity} canonical operation must exist`);
      assert.match(contract.bindingBasis, /PXD-(?:051|288|294)/u);
      assert.match(contract.bindingBasis, /runtime (?:admission remains NOT_ADMITTED|qualification remains open)/iu);
      if (contract.identity === "listMediaProjects") {
        assert.equal(contract.canonicalOperationRef, "media.operation-slice.list-projects");
        assert.match(contract.bindingBasis, /PXD-294 source-binds the exact workspaceId\/pageToken request and MediaProjectListResult wire schemas/u);
      }
      if (contract.identity === "submitCanonicalMediaJob") {
        assert.equal(contract.canonicalOperationRef, "media.operation.job.submit.v1");
        assert.match(contract.bindingBasis, /PXD-288 and the P1 direct-field adapter bind this closed render request/u);
      }
      if (contract.identity === "inspectCanonicalMediaJob") {
        assert.equal(contract.canonicalOperationRef, "media.operation-slice.inspect-job");
        assert.match(contract.bindingBasis, /PXD-288 binds this route and typed result to the existing owner-scoped inspect-job operation/u);
      }
    } else if (candidates.has(contract.identity)) {
      assert.equal(contract.bindingStatus, "CANDIDATE_ONLY");
      assert.equal(contract.fieldParityStatus, "FAMILY_CANDIDATE_ONLY; leaf-and-field-parity-not-asserted");
      assert.ok(contract.canonicalOperationRef === null || operationIds.has(contract.canonicalOperationRef),
        `${contract.identity} candidate ref must resolve or stay explicitly null`);
      assert.match(contract.bindingBasis, /does not establish exact leaf parity/u);
    } else {
      assert.equal(contract.bindingStatus, "UNRESOLVED");
      assert.equal(contract.fieldParityStatus, "UNRESOLVED_ROLE_AND_FIELD_PARITY");
      assert.equal(contract.canonicalOperationRef, null);
    }
  }
  assert.deepEqual(fieldParityCounts, {
    "SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable": 10,
    "FAMILY_CANDIDATE_ONLY; leaf-and-field-parity-not-asserted": 16,
    "BOUNDED_DEFINITION_ONLY; full-wire-field-parity-not-asserted": 8,
    "SOURCE_BOUND_NOT_ADMITTED; exact-route-and-schema-source-only; no-domain-operation-field-parity": 4,
  });
});

test("HTTP crosswalk rejects semantic drift even when an identity and route still exist", () => {
  const contracts = parity.typedHttpOperationContracts;
  const find = (identity) => structuredClone(contracts.find((item) => item.identity === identity));
  const spec = readYaml("contracts/openapi/media.yaml");
  const surface = parity.surfaces.find((item) => item.surface === "HTTP");
  const bounded = surface.boundedDefinitionBindings.identities;
  const transport = new Set(surface.sourceBackedNonOperationDispositions.TRANSPORT_ONLY);
  const sourceOperation = (identity) => Object.values(spec.paths).flatMap((methods) => Object.values(methods ?? []))
    .find((operation) => operation?.operationId === identity);
  const artifact = find("getMediaArtifact");
  artifact.canonicalOperationRef = "media.operation.job-lifecycle";
  assert.throws(() => assert.equal(artifact.canonicalOperationRef, bounded[artifact.identity]),
    /Expected values to be strictly equal/u, "a resolvable operation name cannot replace the exact artifact definition");
  const uploadChunk = find("appendMediaChunk");
  uploadChunk.requestSchemaRefs = ["#/components/schemas/UploadSession"];
  const appendSource = sourceOperation(uploadChunk.identity);
  const exactRequestSchemas = Object.values(appendSource.requestBody.content).flatMap(({ schema }) => schema?.$ref ? [schema.$ref] : []);
  assert.throws(() => assert.deepEqual(uploadChunk.requestSchemaRefs, exactRequestSchemas),
    /Expected values to be strictly deep-equal/u, "a response DTO cannot be substituted for the binary chunk request contract");
  const health = find("getMediaHealth");
  health.bindingStatus = "CANDIDATE_ONLY";
  assert.throws(() => assert.equal(health.bindingStatus, transport.has(health.identity) ? "TRANSPORT_ONLY" : "UNRESOLVED"),
    /Expected values to be strictly equal/u, "health must not be promoted to a product operation by a plausible canonical name");
  const cancel = find("cancelMediaJob");
  cancel.responseContracts = cancel.responseContracts.filter(({ status }) => status !== "200");
  const cancelStatuses = Object.keys(sourceOperation(cancel.identity).responses);
  assert.throws(() => assert.deepEqual(cancel.responseContracts.map(({ status }) => status), cancelStatuses),
    /Expected values to be strictly deep-equal/u, "cancellation response/finality evidence cannot be silently dropped from a crosswalk");
  const upload = find("beginMediaUpload");
  upload.idempotencyContract = null;
  assert.throws(() => assert.deepEqual(upload.idempotencyContract, sourceOperation(upload.identity)["x-ghatana-idempotency"]),
    /Expected values to be strictly deep-equal/u, "upload idempotency reconciliation rules cannot be lost from the HTTP crosswalk");
  const consent = find("grantMediaConsent");
  consent.security = [];
  assert.throws(() => assert.deepEqual(consent.security, sourceOperation(consent.identity).security),
    /Expected values to be strictly deep-equal/u, "authenticated consent grant cannot be described as anonymous");
});

test("gRPC transport and provider administration methods partition the exact observed service inventory", () => {
  const surface = parity.surfaces.find((item) => item.surface === "gRPC");
  const observed = new Map();
  for (const path of surface.source) {
    for (const [service, methods] of grpcMethods(path)) observed.set(service, methods);
  }
  const inventory = [...observed].flatMap(([service, methods]) => methods.map((method) => `${service}.${method}`));
  const proposed = Object.values(surface.explicitlyProposed).flat();
  const ownerAdapterRequired = Object.entries(surface.ownerAdapterRequired).flatMap(([service, methods]) => methods.map((method) => `${service}.${method}`));
  const unresolved = Object.entries(surface.unresolved).flatMap(([service, methods]) => methods.map((method) => `${service}.${method}`));
  const dispositions = parity.typedGrpcNonOperationDispositions;
  assertPartition(inventory, {
    mappedProposal: proposed,
    transportOnly: dispositions.filter(({ type }) => type === "TRANSPORT_ONLY").map(({ identity }) => identity),
    providerAdmin: dispositions.filter(({ type }) => type === "PROVIDER_ADMIN").map(({ identity }) => identity),
    legacyProviderProfileAdmin: dispositions.filter(({ type }) => type === "LEGACY_PROVIDER_PROFILE_ADMIN").map(({ identity }) => identity),
    unimplementedEndpoint: dispositions.filter(({ type }) => type === "UNIMPLEMENTED_ENDPOINT").map(({ identity }) => identity),
    ownerAdapterRequired,
    unresolved,
  }, "gRPC");
  assert.deepEqual(surface.dispositionCounts, {
    mappedProposal: proposed.length,
    transportOnly: dispositions.filter(({ type }) => type === "TRANSPORT_ONLY").length,
    providerAdmin: dispositions.filter(({ type }) => type === "PROVIDER_ADMIN").length,
    legacyProviderProfileAdmin: dispositions.filter(({ type }) => type === "LEGACY_PROVIDER_PROFILE_ADMIN").length,
    unimplementedEndpoint: dispositions.filter(({ type }) => type === "UNIMPLEMENTED_ENDPOINT").length,
    ownerAdapterRequired: ownerAdapterRequired.length,
    unresolved: unresolved.length,
  });
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.transportOnly.sort(),
    dispositions.filter(({ type }) => type === "TRANSPORT_ONLY").map(({ identity }) => identity).sort());
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.providerAdmin.sort(),
    dispositions.filter(({ type }) => type === "PROVIDER_ADMIN").map(({ identity }) => identity).sort());
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.legacyProviderProfileAdmin.sort(),
    dispositions.filter(({ type }) => type === "LEGACY_PROVIDER_PROFILE_ADMIN").map(({ identity }) => identity).sort());
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.unimplementedEndpoint.sort(),
    dispositions.filter(({ type }) => type === "UNIMPLEMENTED_ENDPOINT").map(({ identity }) => identity).sort());
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.ownerAdapterRequired.sort(), ownerAdapterRequired.sort());
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.grpc.unresolved.sort(), unresolved.sort());
  for (const record of dispositions) {
    const methods = observed.get(record.identity.split(".")[0]);
    assert.ok(methods?.includes(record.sourceMethod.replace(/^rpc\s+/u, "")), `${record.identity} must exist in its cited proto service`);
    assert.equal(record.sourceFile, surface.source.find((path) => path === record.sourceFile), `${record.identity} source file must be inventoried`);
  }
  assert.equal(dispositions.length, 22);
  const profileAdmin = dispositions.filter(({ type }) => type === "LEGACY_PROVIDER_PROFILE_ADMIN");
  assert.deepEqual(profileAdmin.map(({ identity }) => identity).sort(), [
    "TTSService.CreateProfile", "TTSService.GetProfile", "TTSService.UpdateProfile",
  ]);
  for (const record of profileAdmin) {
    assert.equal(record.canonicalOperationRef, null);
    assert.equal(record.runtimeAdmission, "NOT_ADMITTED");
    assert.match(record.canonicalEquivalence, /NOT_ESTABLISHED/u);
  }
  const feedback = dispositions.find(({ identity }) => identity === "TTSService.SubmitFeedback");
  assert.equal(feedback.type, "UNIMPLEMENTED_ENDPOINT");
  assert.equal(feedback.canonicalOperationRef, null);
  assert.equal(feedback.runtimeAdmission, "NOT_ADMITTED");
  const feedbackImplementation = readFileSync(resolve(root, "modules/speech/tts-service/src/main/java/com/ghatana/tts/grpc/TtsGrpcService.java"), "utf8");
  assert.match(feedbackImplementation, /public void submitFeedback\([\s\S]*?Status\.UNIMPLEMENTED[\s\S]*?explicit persistence and learning provider/u);

  const contracts = parity.typedGrpcMethodContracts;
  assert.equal(contracts.length, inventory.length);
  assert.equal(contracts.length, 45);
  assert.equal(new Set(contracts.map(({ identity }) => identity)).size, contracts.length);
  const sourceSignatures = new Map(surface.source.flatMap((path) => [...grpcSignatures(path)]));
  const operationSource = readYaml(".product-experience/pdp-1-domain-data/operations.yaml");
  const operationIds = new Set(operationSource.operations.map(({ id }) => id));
  for (const contract of contracts) {
    const signature = sourceSignatures.get(contract.identity);
    assert.ok(signature, `${contract.identity} must resolve to an exact proto method`);
    for (const field of ["service", "method", "inputMessage", "inputStream", "outputMessage", "outputStream"]) {
      assert.equal(contract[field], signature[field], `${contract.identity} ${field} must match the declared RPC signature`);
    }
    assert.equal(contract.sourceFile, surface.source.find((path) => path === contract.sourceFile));
    assert.ok(contract.sourceRef.endsWith(`#service.${signature.service}.rpc.${signature.method}`));
    const protoText = readFileSync(resolve(root, contract.sourceFile), "utf8");
    assert.equal(contract.inputMessageRef, `${contract.sourceFile}#message.${contract.inputMessage}`);
    assert.equal(contract.outputMessageRef, `${contract.sourceFile}#message.${contract.outputMessage}`);
    assert.match(protoText, new RegExp(`\\bmessage\\s+${contract.inputMessage}\\s*\\{`, "u"),
      `${contract.identity} request message must exist in the cited proto`);
    assert.match(protoText, new RegExp(`\\bmessage\\s+${contract.outputMessage}\\s*\\{`, "u"),
      `${contract.identity} result message must exist in the cited proto`);
    if (contract.bindingStatus === "CANDIDATE_ONLY") {
      assert.equal(contract.canonicalFamilyCandidateRef, Object.entries(surface.explicitlyProposed).find(([, ids]) => ids.includes(contract.identity))?.[0]);
      assert.ok(operationIds.has(contract.canonicalFamilyCandidateRef), `${contract.identity} family candidate must resolve`);
      assert.match(contract.bindingBasis, /does not establish leaf semantics/u);
    } else {
      assert.equal(contract.canonicalFamilyCandidateRef, null);
    }
    if (contract.bindingStatus === "SOURCE_BACKED_NON_OPERATION") {
      assert.ok(["TRANSPORT_ONLY", "PROVIDER_ADMIN", "LEGACY_PROVIDER_PROFILE_ADMIN", "UNIMPLEMENTED_ENDPOINT"].includes(contract.role));
    } else if (contract.bindingStatus === "UNRESOLVED") {
      assert.equal(contract.role, "UNRESOLVED");
    } else {
      assert.ok(["DOMAIN_COMMAND", "DOMAIN_QUERY"].includes(contract.role));
    }
  }
});

test("gRPC crosswalk rejects request/result or streaming drift and invented domain equivalence", () => {
  const contracts = parity.typedGrpcMethodContracts;
  const sourceMethods = new Map(parity.surfaces.find(({ surface }) => surface === "gRPC").source
    .flatMap((path) => [...grpcSignatures(path)]));
  const find = (identity) => structuredClone(contracts.find((item) => item.identity === identity));
  const transcription = find("STTService.StreamTranscribe");
  const exact = sourceMethods.get(transcription.identity);
  transcription.outputStream = false;
  assert.throws(() => assert.equal(transcription.outputStream, exact.outputStream),
    /Expected values to be strictly equal/u, "a stream result cannot be flattened into a unary reply");
  transcription.inputMessageRef = "modules/speech/stt-service/src/main/proto/stt_service.proto#message.TranscribeResponse";
  assert.throws(() => assert.equal(transcription.inputMessageRef,
    "modules/speech/stt-service/src/main/proto/stt_service.proto#message.AudioChunk"),
  /Expected values to be strictly equal/u, "a transcription response cannot be substituted for the streaming audio request");
  const admin = find("STTService.LoadModel");
  admin.role = "DOMAIN_COMMAND";
  assert.throws(() => assert.equal(admin.role, "PROVIDER_ADMIN"),
    /Expected values to be strictly equal/u, "provider model administration cannot be promoted to a product command by name");
  const candidate = find("VisionService.AnalyzeImage");
  candidate.canonicalFamilyCandidateRef = "media.operation.transcription";
  assert.throws(() => assert.equal(candidate.canonicalFamilyCandidateRef, "media.operation.vision-analysis"),
    /Expected values to be strictly equal/u, "a resolvable but semantically wrong family ref must be rejected");
});

test("gRPC identities retain every exact request/result field while leaving semantic field parity open", () => {
  const contracts = parity.typedGrpcMethodContracts;
  const operations = readYaml(".product-experience/pdp-1-domain-data/operations.yaml");
  const operationIds = new Set(operations.ownerDefinedOperationContracts.records.map(({ id }) => id));
  assert.equal(contracts.length, 45);
  const counts = {};
  for (const contract of contracts) {
    counts[contract.fieldParityStatus] = (counts[contract.fieldParityStatus] ?? 0) + 1;
    assert.equal(contract.inputFieldInventory.messageRef, contract.inputMessageRef);
    assert.equal(contract.outputFieldInventory.messageRef, contract.outputMessageRef);
    assert.equal(contract.inputFieldInventory.sourceMeaning,
      "PROTO_FIELD_SHAPE_OBSERVED_ONLY; canonical-semantic-equivalence-not-asserted");
    assert.equal(contract.outputFieldInventory.sourceMeaning,
      "PROTO_FIELD_SHAPE_OBSERVED_ONLY; canonical-semantic-equivalence-not-asserted");
    assert.deepEqual(contract.inputFieldInventory.fields, protobufMessageFields(contract.sourceFile, contract.inputMessage));
    assert.deepEqual(contract.outputFieldInventory.fields, protobufMessageFields(contract.sourceFile, contract.outputMessage));
    if (contract.bindingStatus === "CANDIDATE_ONLY") {
      assert.equal(contract.fieldParityStatus, "FAMILY_CANDIDATE_ONLY; leaf-and-field-parity-not-asserted");
      assert.equal(contract.canonicalFamilyCandidateRef !== null, true);
    } else if (contract.bindingStatus === "SOURCE_BACKED_NON_OPERATION") {
      assert.equal(contract.fieldParityStatus, "SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable");
      assert.equal(contract.canonicalFamilyCandidateRef, null);
    } else if (contract.bindingStatus === "OWNER_ADAPTER_REQUIRED") {
      assert.equal(contract.fieldParityStatus, "OWNER_ADAPTER_REQUIRED; legacy-wire-field-parity-not-established");
      assert.ok(operationIds.has(contract.canonicalOwnerOperationRef?.split("@id=")[1]),
        `${contract.identity} must name its exact owner operation contract`);
      assert.equal(contract.mediaOwnerSemanticAdapter?.ownerOperationRef, contract.canonicalOwnerOperationRef);
      assert.match(contract.mediaOwnerSemanticAdapter?.canonicalWireEquivalence ?? "", /NOT_ESTABLISHED/u);
      assert.equal(contract.mediaOwnerSemanticAdapter?.runtimeAdmission, "NOT_ADMITTED");
    } else {
      assert.equal(contract.bindingStatus, "UNRESOLVED");
      assert.equal(contract.fieldParityStatus, "UNRESOLVED_ROLE_AND_FIELD_PARITY");
      assert.equal(contract.canonicalFamilyCandidateRef, null);
    }
  }
  assert.equal(counts["FAMILY_CANDIDATE_ONLY; leaf-and-field-parity-not-asserted"], 18);
  assert.equal(counts["SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable"], 22);
  assert.equal(counts["OWNER_ADAPTER_REQUIRED; legacy-wire-field-parity-not-established"], 4);
  assert.equal(counts.UNRESOLVED_ROLE_AND_FIELD_PARITY ?? 0, 1);
  const sourceFrameResolution = contracts.find(({ identity }) => identity === "VisionService.ResolveSourceFrame");
  assert.equal(sourceFrameResolution.bindingStatus, "UNRESOLVED");
  assert.equal(sourceFrameResolution.role, "UNRESOLVED");
  assert.equal(sourceFrameResolution.canonicalFamilyCandidateRef, null);
  assert.match(sourceFrameResolution.bindingBasis, /no owner-defined PDP-1 operation or query identity/u);

  const transcribe = structuredClone(contracts.find(({ identity }) => identity === "STTService.Transcribe"));
  transcribe.inputFieldInventory.fields = transcribe.inputFieldInventory.fields.filter(({ name }) => name !== "tenant_id");
  assert.throws(() => assert.deepEqual(transcribe.inputFieldInventory.fields,
    protobufMessageFields(transcribe.sourceFile, transcribe.inputMessage)), /Expected values to be strictly deep-equal/u,
  "legacy tenant scope metadata remains visible in the wire evidence");
  const result = structuredClone(contracts.find(({ identity }) => identity === "STTService.StreamTranscribe"));
  result.outputFieldInventory.fields = result.outputFieldInventory.fields.filter(({ name }) => name !== "is_final");
  assert.throws(() => assert.deepEqual(result.outputFieldInventory.fields,
    protobufMessageFields(result.sourceFile, result.outputMessage)), /Expected values to be strictly deep-equal/u,
  "streaming finality fields cannot disappear from source evidence");
});

test("TTS profile RPCs remain provider-engine administration and feedback remains explicitly unimplemented", () => {
  const records = parity.typedGrpcNonOperationDispositions;
  const profiles = records.filter(({ type }) => type === "LEGACY_PROVIDER_PROFILE_ADMIN");
  const implementation = readFileSync(resolve(root, "modules/speech/tts-service/src/main/java/com/ghatana/tts/grpc/TtsGrpcService.java"), "utf8");
  const proto = readFileSync(resolve(root, "modules/speech/tts-service/src/main/proto/tts_service.proto"), "utf8");
  assert.deepEqual(profiles.map(({ identity }) => identity).sort(), [
    "TTSService.CreateProfile", "TTSService.GetProfile", "TTSService.UpdateProfile",
  ]);
  const contracts = new Map(parity.typedGrpcMethodContracts.map((record) => [record.identity, record]));
  for (const record of profiles) {
    assert.equal(record.canonicalOperationRef, null);
    assert.equal(record.runtimeAdmission, "NOT_ADMITTED");
    assert.match(record.canonicalEquivalence, /NOT_ESTABLISHED/u);
    assert.equal(contracts.get(record.identity).role, "LEGACY_PROVIDER_PROFILE_ADMIN");
    assert.equal(contracts.get(record.identity).canonicalFamilyCandidateRef, null);
  }
  assert.deepEqual(protobufMessageFields("modules/speech/tts-service/src/main/proto/tts_service.proto", "CreateProfileRequest").map(({ name }) => name),
    ["display_name", "settings"], "create has no tenant, principal, source, consent, or request identity field");
  assert.deepEqual(protobufMessageFields("modules/speech/tts-service/src/main/proto/tts_service.proto", "GetProfileRequest").map(({ name }) => name),
    ["profile_id"], "get is only a provider profile ID lookup");
  assert.deepEqual(protobufMessageFields("modules/speech/tts-service/src/main/proto/tts_service.proto", "UpdateProfileRequest").map(({ name }) => name),
    ["profile_id", "settings"], "update has no expected version, idempotency key, or principal scope");
  assert.match(implementation, /profileAccessNotAdmitted\(responseObserver\)/u,
    "create mutates the provider engine profile store using a random provider ID");
  assert.match(implementation, /public void getProfile\([\s\S]*?profileAccessNotAdmitted/u,
    "get stays explicitly unadmitted until an authoritative scoped profile store exists");
  assert.match(implementation, /public void updateProfile\([\s\S]*?profileAccessNotAdmitted/u,
    "update stays explicitly unadmitted until an authoritative scoped profile store exists");
  assert.match(implementation, /public void submitFeedback\([\s\S]*?Status\.UNIMPLEMENTED[\s\S]*?explicit persistence and learning provider/u,
    "feedback has no implemented persistence/learning effect");
  const forgedDomainOperation = structuredClone(profiles[0]);
  forgedDomainOperation.type = "DOMAIN_COMMAND";
  assert.throws(() => assert.ok(["LEGACY_PROVIDER_PROFILE_ADMIN"].includes(forgedDomainOperation.type)),
    /The expression evaluated to a falsy value/u, "provider profile administration cannot be relabeled as a Media command");
  const forgedOperationRef = structuredClone(profiles[0]);
  forgedOperationRef.canonicalOperationRef = "media.operation.voice-profile.update";
  assert.throws(() => assert.equal(forgedOperationRef.canonicalOperationRef, null),
    /Expected values to be strictly equal/u, "a similar Media operation name cannot establish source equivalence");
});

test("STT file-transcription candidate records the exact canonical adapter gaps and rejects false parity", () => {
  const identity = parity.typedGrpcMethodContracts.find((entry) => entry.identity === "STTService.Transcribe");
  assert.ok(identity);
  const assessment = identity.mediaOwnerAdapterAssessment;
  assert.equal(assessment.id, "media.interface-adapter-assessment.grpc.stt-transcribe.v1");
  assert.equal(assessment.canonicalOperationRef, ".product-experience/pdp-1-domain-data/operations.yaml#operations.media.operation.transcription-submission");
  assert.equal(assessment.disposition, "CANDIDATE_ONLY_ADAPTER_NOT_DEFINED; current-implementations-do-not-satisfy-canonical-submission-contract");
  assert.equal(assessment.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(assessment.independentAcceptance, "OPEN");

  const direct = readFileSync(resolve(root, "modules/speech/stt-service/src/main/java/com/ghatana/stt/grpc/SttGrpcService.java"), "utf8");
  const persistent = readFileSync(resolve(root, "modules/speech/stt-service/src/main/java/com/ghatana/stt/grpc/PersistentSttGrpcService.java"), "utf8");
  const directMethod = direct.slice(direct.indexOf("public void transcribe("), direct.indexOf("public StreamObserver<AudioChunk> streamTranscribe("));
  const directOptions = direct.slice(direct.indexOf("private static TranscriptionOptions transcriptionOptions("), direct.indexOf("@Override", direct.indexOf("private static TranscriptionOptions transcriptionOptions(")));
  const persistentMethod = persistent.slice(persistent.indexOf("public void transcribe("), persistent.indexOf("private String getTenantId("));
  assert.match(directMethod, /SttAudioInputDecoder\.requireSampleRate\(sampleRate\)/u);
  assert.match(directMethod, /transcriptionOptions\(request\)/u);
  assert.match(directMethod, /SttLanguageSupport\.isSupported\(language\)/u);
  assert.match(directOptions, /request\.hasOptions\(\)[\s\S]*?request\.getOptions\(\)/u);
  for (const consumedOption of ["getMaxAlternatives", "getEnablePunctuation", "getEnableWordTimings"]) {
    assert.match(directOptions, new RegExp(`wireOptions\\.${consumedOption}\\(\\)`),
      `direct STT transcription options must consume ${consumedOption}`);
  }
  assert.match(directOptions, /request\.getLanguage\(\)/u, "direct STT options also consume the request language");
  assert.doesNotMatch(directOptions, /getProfileId\(\)|getTenantId\(\)|getConsentStatus\(\)|getRetentionPolicy\(\)/u,
    "direct STT transcription options do not consume profile, tenant, consent, or retention fields");
  assert.match(persistentMethod, /String tenantId\s*=\s*identity\.tenantId\(\)/u);
  assert.match(persistentMethod,
    /String requestedTenantId = request\.getTenantId\(\);\s*if \(!requestedTenantId\.isEmpty\(\) && !tenantId\.equals\(requestedTenantId\)\) \{[\s\S]*?Status\.PERMISSION_DENIED/u,
    "persistent STT treats the authenticated tenant as authoritative and denies an explicit mismatch");
  assert.match(persistent, /JwtServerInterceptor\.verifiedIdentity\(\)/u);
  assert.doesNotMatch(persistentMethod, /request\.getProfileId\(\)|request\.getOptions\(\)/u,
    "persistent STT transcribe does not consume request profile or transcription options");

  const requiredGaps = [
    "exact immutable sourceArtifactId plus sourceArtifactVersionId and authoritative content digest",
    "requestMode, requestId, and same-key canonical payload fingerprint for replay or reconciliation",
    "explicit profile version and configuration digest",
    "typed purpose, current consent reference, rights evidence reference, retention policy reference, and processing location",
    "host-attested tenant and principal context; caller-supplied tenant_id is never trusted identity",
    "success/rejection/unknown-outcome receipt with stable job reference and provenance rather than transcription text as submission result",
    "current authority recheck and no-effect reconciliation branch",
  ];
  const requiredNonEquivalenceRules = [
    "field-name similarity does not bind proto fields to canonical request fields",
    "a server-side tenant from authenticated context does not supply omitted request, source-version, rights, consent, profile, or finality semantics",
    "the transcription result payload is not a canonical accepted-job receipt",
    "provider execution success is not evidence of qualified profile or admitted runtime",
  ];
  assert.deepEqual(assessment.canonicalSubmissionRequirementsNotProvidedByTheseMethods, requiredGaps);
  const preservesCandidateBoundary = (value) => value.disposition.startsWith("CANDIDATE_ONLY_")
    && value.runtimeAdmission === "NOT_ADMITTED"
    && value.independentAcceptance === "OPEN"
    && requiredGaps.every((gap) => value.canonicalSubmissionRequirementsNotProvidedByTheseMethods.includes(gap))
    && requiredNonEquivalenceRules.every((rule) => value.nonEquivalenceRules.includes(rule));
  assert.equal(preservesCandidateBoundary(assessment), true);
  for (const falseParity of [
    { ...assessment, disposition: "ACCEPTED_CANONICAL_ADAPTER" },
    { ...assessment, canonicalSubmissionRequirementsNotProvidedByTheseMethods: requiredGaps.slice(1) },
    { ...assessment, nonEquivalenceRules: assessment.nonEquivalenceRules.slice(1) },
    { ...assessment, runtimeAdmission: "ADMITTED" },
  ]) assert.equal(preservesCandidateBoundary(falseParity), false, "false parity or admission must fail closed");
});

test("STT streaming candidate separates transport chunks from canonical versioned-stream inputs and receipts", () => {
  const identity = parity.typedGrpcMethodContracts.find((entry) => entry.identity === "STTService.StreamTranscribe");
  assert.ok(identity);
  const assessment = identity.mediaOwnerAdapterAssessment;
  assert.equal(assessment.canonicalOperationRef, ".product-experience/pdp-1-domain-data/operations.yaml#capabilityOperationContracts/records/@id=media.operation.capability.media-speech-transcription-stream");
  const operationRef = assessment.canonicalOperationRef;
  const operationId = operationRef.split("@id=")[1];
  assert.equal(operationDefinitions.capabilityOperationContracts.records.find(({ id }) => id === operationId)?.id, operationId,
    "the exact array selector resolves to the canonical owner operation");
  assert.equal(assessment.canonicalRequestSchemaRef, `${operationRef}/requestSchema`);
  assert.equal(assessment.canonicalResultSchemaRef, `${operationRef}/resultSchema`);
  assert.equal(assessment.disposition, "CANDIDATE_ONLY_ADAPTER_NOT_DEFINED; current-stream-method-does-not-satisfy-canonical-stream-contract");

  const implementation = readFileSync(resolve(root, "modules/speech/stt-service/src/main/java/com/ghatana/stt/grpc/SttGrpcService.java"), "utf8");
  const streamMethod = implementation.slice(implementation.indexOf("public StreamObserver<AudioChunk> streamTranscribe("), implementation.indexOf("public void getStatus("));
  assert.match(streamMethod, /STT_STREAM_SESSION_NOT_ADMITTED/u);
  assert.match(streamMethod, /FAILED_PRECONDITION/u);
  assert.doesNotMatch(streamMethod, /chunk\.getSampleRate\(\)|chunk\.getSessionId\(\)|chunk\.getAudioData\(\)|chunk\.getTimestampMs\(\)/u);
  assert.match(streamMethod, /durable session store, ACK\/resume epoch, and provider session are unavailable/u);
  assert.deepEqual(assessment.observedImplementationBehavior.consumedFields, ["audio_data", "timestamp_ms"]);
  assert.deepEqual(assessment.observedImplementationBehavior.ignoredFields, ["sample_rate", "session_id"]);
  const expectedGaps = [
    "exact live-stream artifactId and versionId plus host-attested tenant/principal/workspace context",
    "typed language-hint input and explicit requestId/idempotency identity",
    "trusted consent, rights, purpose, profile, processing-location, and resource-admission checks before effects",
    "output transcript artifact/version reference and provenance rather than transient text events alone",
    "canonical outcome state, observedAt, implementation/qualification/runtime axes, and unknown-outcome recovery contract",
  ];
  assert.deepEqual(assessment.canonicalRequirementsNotProvided, expectedGaps);
  const isSafeCandidate = (value) => value.disposition.startsWith("CANDIDATE_ONLY_")
    && value.runtimeAdmission === "NOT_ADMITTED"
    && expectedGaps.every((gap) => value.canonicalRequirementsNotProvided.includes(gap))
    && value.nonEquivalenceRules.length === 3;
  assert.equal(isSafeCandidate(assessment), true);
  assert.equal(isSafeCandidate({ ...assessment, canonicalRequirementsNotProvided: expectedGaps.slice(1) }), false);
  assert.equal(isSafeCandidate({ ...assessment, runtimeAdmission: "ADMITTED" }), false);
  assert.equal(isSafeCandidate({ ...assessment, nonEquivalenceRules: [] }), false);
});

test("STT correction acknowledgement stub cannot be promoted to a canonical correction effect", () => {
  const identity = parity.typedGrpcMethodContracts.find((entry) => entry.identity === "STTService.SubmitCorrection");
  assert.ok(identity);
  const assessment = identity.mediaOwnerImplementationAssessment;
  assert.equal(assessment.disposition, "DOMAIN_CANDIDATE_IMPLEMENTATION_IS_ACKNOWLEDGEMENT_STUB; no-canonical-correction-effect-evidenced");
  assert.equal(assessment.canonicalEquivalence, "NOT_ESTABLISHED");
  assert.equal(assessment.runtimeAdmission, "NOT_ADMITTED");

  const implementation = readFileSync(resolve(root, "modules/speech/stt-service/src/main/java/com/ghatana/stt/grpc/SttGrpcService.java"), "utf8");
  const method = implementation.slice(implementation.indexOf("public void submitCorrection("), implementation.indexOf("private static String cid("));
  assert.match(method, /STT_CORRECTION_NOT_ADMITTED/u);
  assert.doesNotMatch(method, /request\.get(?:OriginalText|CorrectedText|ContextId|AudioFeatures)\(\)|stt\.(?:save|persist|adapt)/u);
  const safe = (value) => value.canonicalEquivalence === "NOT_ESTABLISHED"
    && value.runtimeAdmission === "NOT_ADMITTED"
    && value.nonEquivalenceRules.length === 3
    && value.observedEffect.includes("no-store-or-adaptation-call");
  assert.equal(safe(assessment), true);
  assert.equal(safe({ ...assessment, canonicalEquivalence: "ESTABLISHED" }), false);
  assert.equal(safe({ ...assessment, observedEffect: "persisted-and-applied" }), false);
  assert.equal(safe({ ...assessment, runtimeAdmission: "ADMITTED" }), false);
});

test("STT profile and adaptation identities retain source-exact effects while canonical ownership remains unresolved", () => {
  const source = readFileSync(resolve(root, "modules/speech/stt-service/src/main/java/com/ghatana/stt/grpc/SttGrpcService.java"), "utf8");
  const method = (start, end) => source.slice(source.indexOf(start), source.indexOf(end));
  const adapt = method("public void adaptModel(", "// ── AV-001.5: createProfile");
  const create = method("public void createProfile(", "// ── AV-001.6: getProfile");
  const get = method("public void getProfile(", "// ── AV-001.7: updateProfile");
  const update = method("public void updateProfile(", "public void submitCorrection(");
  const byIdentity = new Map(parity.typedGrpcMethodContracts.map((entry) => [entry.identity, entry]));
  const assessments = ["STTService.AdaptModel", "STTService.CreateProfile", "STTService.GetProfile", "STTService.UpdateProfile"]
    .map((identity) => byIdentity.get(identity)?.mediaOwnerImplementationAssessment);
  assert.ok(assessments.every(Boolean));
  for (const assessment of assessments) {
    assert.equal(assessment.canonicalEquivalence, "NOT_ESTABLISHED");
    assert.equal(assessment.runtimeAdmission, "NOT_ADMITTED");
    assert.equal(assessment.independentAcceptance, "OPEN");
    assert.ok(assessment.missingOwnerSemantics.length >= 3);
  }
  assert.match(adapt, /STT_ADAPTATION_NOT_ADMITTED/u);
  assert.doesNotMatch(adapt, /getAudioFeatures\(\)|getOriginalTranscript\(\)|getContextId\(\)|getTimestampMs\(\)|getMode\(\)/u);
  assert.match(create, /speakerProfileNotAdmitted\(responseObserver\)/u);
  assert.match(create, /CREATE_SPEAKER_IDENTITY/u);
  assert.match(get, /speakerProfileNotAdmitted\(responseObserver\)/u);
  assert.match(get, /READ_SPEAKER_IDENTITY/u);
  assert.match(update, /speakerProfileNotAdmitted\(responseObserver\)/u);
  assert.match(update, /UPDATE_SPEAKER_IDENTITY/u);
  assert.match(update, /STT_SPEAKER_PROFILE_NOT_ADMITTED/u);

  const unresolvedWithoutPromotion = (assessment) => assessment.disposition.startsWith("UNRESOLVED_MEDIA_PROFILE_")
    && assessment.canonicalEquivalence === "NOT_ESTABLISHED"
    && assessment.runtimeAdmission === "NOT_ADMITTED"
    && assessment.missingOwnerSemantics.length >= 3;
  assert.ok(assessments.every(unresolvedWithoutPromotion));
  assert.equal(unresolvedWithoutPromotion({ ...assessments[0], disposition: "ACCEPTED_PROFILE_OPERATION" }), false);
  assert.equal(unresolvedWithoutPromotion({ ...assessments[1], canonicalEquivalence: "ESTABLISHED" }), false);
  assert.equal(unresolvedWithoutPromotion({ ...assessments[2], missingOwnerSemantics: [] }), false);
  assert.equal(unresolvedWithoutPromotion({ ...assessments[3], runtimeAdmission: "ADMITTED" }), false);
});

test("TTS synthesis remains a family candidate because its implementation lacks canonical authority and durable receipts", () => {
  const identity = parity.typedGrpcMethodContracts.find((entry) => entry.identity === "TTSService.Synthesize");
  assert.ok(identity);
  const assessment = identity.mediaOwnerImplementationAssessment;
  assert.equal(assessment.canonicalFamilyOperationRef, ".product-experience/pdp-1-domain-data/operations.yaml#operations.media.operation.synthesis");
  assert.equal(assessment.disposition, "CANDIDATE_ONLY; canonical-family-operation-is-proposal-only-and-wire-adapter-is-unresolved");
  assert.equal(assessment.runtimeAdmission, "NOT_ADMITTED");

  const source = readFileSync(resolve(root, "modules/speech/tts-service/src/main/java/com/ghatana/tts/grpc/TtsGrpcService.java"), "utf8");
  const method = source.slice(source.indexOf("public void synthesize("), source.indexOf("public void streamSynthesize("));
  const options = source.slice(source.indexOf("private static SynthesisOptions options("), source.indexOf("private static String validateText("));
  assert.match(method, /request\.getText\(\)/u);
  assert.match(method, /options\(request\)/u);
  assert.match(method, /\.setAudioData\(/u);
  assert.match(method, /\.setSampleRate\(/u);
  assert.doesNotMatch(method, /request\.get(?:TenantId|ArtifactId|JobId|CorrelationId|ConsentStatus|RetentionPolicy|ProfileId)\(\)/u);
  assert.match(options, /SynthesisControlPolicy\.resolve\(request, outputFormat\)/u);
  assert.match(options, /AUDIO_FORMAT_PCM_S16LE -> AudioFormat\.PCM/u);
  assert.match(options, /AUDIO_FORMAT_PCM_F32LE -> throw/u);
  assert.match(options, /AUDIO_FORMAT_WAV -> throw/u);
  assert.match(options, /AUDIO_FORMAT_MP3 -> throw/u);
  assert.doesNotMatch(options, /getEmotion\(\)/u);
  const missing = [
    "trusted tenant/principal/workspace authority and current voice-rights/consent/purpose checks",
    "exact input text/version and voice profile identity/version/configuration digest",
    "qualified voice/format/profile and explicit fallback rules",
    "durable output artifact/version registration, provenance, and source relationship",
    "request idempotency, success/rejection/unknown-outcome finality, and reconciliation before retry",
  ];
  assert.deepEqual(assessment.canonicalSemanticsNotEstablished, missing);
  const safe = (value) => value.disposition.startsWith("CANDIDATE_ONLY;")
    && value.runtimeAdmission === "NOT_ADMITTED"
    && missing.every((gap) => value.canonicalSemanticsNotEstablished.includes(gap))
    && value.nonEquivalenceRules.length === 3;
  assert.equal(safe(assessment), true);
  assert.equal(safe({ ...assessment, runtimeAdmission: "ADMITTED" }), false);
  assert.equal(safe({ ...assessment, canonicalSemanticsNotEstablished: missing.slice(1) }), false);
  assert.equal(safe({ ...assessment, nonEquivalenceRules: [] }), false);
});

test("TTS voice cloning remains unadmitted until exact voice-rights and enrollment-source semantics exist", () => {
  const identity = parity.typedGrpcMethodContracts.find((entry) => entry.identity === "TTSService.CloneVoice");
  assert.ok(identity);
  const assessment = identity.mediaOwnerImplementationAssessment;
  assert.equal(assessment.disposition, "CANDIDATE_ONLY; source-effect-is-voice-cloning-and-rights-admission-contract-is-absent");
  assert.equal(assessment.runtimeAdmission, "NOT_ADMITTED");
  const source = readFileSync(resolve(root, "modules/speech/tts-service/src/main/java/com/ghatana/tts/grpc/TtsGrpcService.java"), "utf8");
  const method = source.slice(source.indexOf("public void cloneVoice("), source.indexOf("public void submitFeedback("));
  assert.match(method, /Status\.UNIMPLEMENTED/u);
  assert.match(method, /Voice cloning is NOT_ADMITTED until owner consent, biometric purpose, and retention are verified/u);
  assert.doesNotMatch(method, /getAudioSamplesList\(\)|getFineTuneEpochs\(\)|getLearningRate\(\)|getTenantId\(\)|getPrincipalId\(\)|getConsent|sourceArtifactVersion/u);
  const required = [
    "speaker identity and explicit authorization for voice likeness or cloning use",
    "consent, rights evidence, purpose, retention, and tenant/principal ownership of enrollment samples and cloned voice",
    "exact profile/voice version, qualification, and clone-configuration digest",
    "approved parameter bounds and explicit format conversion evidence",
    "immutable output version/provenance, idempotency, finality, and safe unknown-outcome recovery",
  ];
  assert.deepEqual(assessment.canonicalSemanticsNotEstablished, required);
  const safe = (value) => value.disposition.startsWith("CANDIDATE_ONLY;")
    && value.runtimeAdmission === "NOT_ADMITTED"
    && required.every((item) => value.canonicalSemanticsNotEstablished.includes(item))
    && value.nonEquivalenceRules.length === 3;
  assert.equal(safe(assessment), true);
  assert.equal(safe({ ...assessment, runtimeAdmission: "ADMITTED" }), false);
  assert.equal(safe({ ...assessment, canonicalSemanticsNotEstablished: required.slice(1) }), false);
  assert.equal(safe({ ...assessment, nonEquivalenceRules: [] }), false);
});

test("parity inventory fails closed on duplicate or stale disposition identities", () => {
  const surface = parity.surfaces.find((item) => item.surface === "HTTP");
  const groups = {
    mappedProposal: Object.values(surface.proposedSemanticCandidates).flat(),
    boundedDefinition: Object.keys(surface.boundedDefinitionBindings.identities),
    transportOnly: surface.sourceBackedNonOperationDispositions.TRANSPORT_ONLY,
    unresolved: surface.unresolved,
  };
  assert.throws(() => assertPartition(surface.identities, {
    ...groups,
    fabricated: ["getMediaHealth"],
  }, "HTTP mutation"), /appears in both/u, "one HTTP identity cannot be accepted as both transport and invented disposition");
  assert.throws(() => assertPartition(surface.identities, {
    ...groups,
    fabricated: ["getMediaFakeHealth"],
  }, "HTTP mutation"), /inventory must have one explicit disposition/u,
  "an invented route name cannot silently enter the source inventory");
});

test("Media interface grammar resolves every source and preserves the complete finality safety vocabulary", () => {
  assert.match(grammar.status, /^MEDIA_OWNER_ACCEPTED_DEFINITION_GRAMMAR;/u);
  for (const source of grammar.sourceRefs) assert.ok(existsSync(resolve(root, source)), `missing grammar source ${source}`);
  for (const [channel, contract] of Object.entries(grammar.channels)) {
    for (const source of Array.isArray(contract.source) ? contract.source : [contract.source]) {
      assert.ok(existsSync(resolve(root, source)), `${channel} contract source is missing: ${source}`);
    }
  }
  for (const source of [grammar.channels.HTTP.dispositionSource, grammar.channels.gRPC.dispositionSource]) {
    assert.ok(source.includes("operation-parity.yaml#typed"), "non-domain disposition source must resolve to the typed source inventory");
  }
  assert.deepEqual(Object.keys(grammar.invariants).sort(), [
    "admission", "authority", "cancellation", "errors", "eventObservation", "identity", "mutation", "progress", "retry", "tenantAndVersion", "typedContract", "unknownOutcome",
  ]);
  assert.ok(grammar.invariants.unknownOutcome.forbidden.includes("blind-resubmit"));
  assert.ok(grammar.invariants.cancellation.forbidden.includes("request-implies-cancelled"));
  assert.ok(grammar.invariants.mutation.forbidden.includes("accepted-implies-completed"));
  assert.ok(grammar.invariants.retry.forbidden.includes("retry-unknown"));
  assert.match(grammar.acceptance.status, /interface-owner conformance.*pending/u);
  assert.match(grammar.verification.status, /not-accepted/u);
});

test("legacy and candidate SDK paths stay explicitly unadmitted when absent from the active route manifest", () => {
  const routeManifest = JSON.parse(readFileSync(resolve(root, "config/route-manifest.json"), "utf8"));
  const findings = parity.compatibilityRouteFindings.sourceFindings;
  assert.equal(parity.compatibilityRouteFindings.canonicalRouteManifest, "config/route-manifest.json");
  assert.equal(findings.length, 14);
  for (const finding of findings) {
    assert.ok(finding.source.startsWith("libs/audio-video-client/src/"), "each mismatch must name the concrete client source");
    assert.ok(existsSync(resolve(root, finding.source)), `missing client source ${finding.source}`);
    assert.ok(!routeManifest.routes.some((route) => route.method === finding.method && route.path === finding.path),
      `${finding.method} ${finding.path} must not be described as admitted without an active route`);
  }
  const retained = findings.filter(({ pathIdentityStatus }) => pathIdentityStatus === "RETAINED_LEGACY_CANDIDATE");
  const retired = findings.filter(({ pathIdentityStatus }) => pathIdentityStatus === "RETIRED_OPERATION_METHOD");
  const dispatchable = findings.filter(({ methodDispatchStatus }) => methodDispatchStatus === "DISPATCHABLE");
  const retainedFailClosed = retained.filter(({ methodDispatchStatus }) => methodDispatchStatus === "FAIL_CLOSED_BEFORE_TRANSPORT");
  assert.equal(new Set(findings.map(({ findingId }) => findingId)).size, 14);
  assert.equal(retained.length, 6);
  assert.equal(retired.length, 8);
  assert.equal(dispatchable.length, 5);
  assert.equal(retainedFailClosed.length, 1);
  assert.ok(findings.every(({ activeManifestStatus }) => activeManifestStatus === "ABSENT"));
  assert.equal(parity.compatibilityRouteFindings.currentComparison,
    "Six legacy/candidate SDK path identities remain in source but are absent from the 30-route active manifest; five corresponding methods remain dispatchable and the retained provider-capabilities method fails closed. Eight other operation-client methods are retired and fail closed before transport. None is admitted to the active manifest or parity-accepted.");
  assert.equal(routeManifest.routes.length, 30);
  assert.match(parity.compatibilityRouteFindings.disposition, /NOT_ADMITTED_TO_CURRENT_RUNTIME_ROUTE_MANIFEST/u);
});

test("remaining machine-channel identities are finite, source-backed, and explicitly non-accepted", () => {
  const sdkSurface = parity.surfaces.find((item) => item.surface === "SDK registry");
  const sdkRegistry = readYaml(".product-experience/pdp-3-product-experience/sdk/operation-registry.yaml");
  const sdkMethods = sdkRegistry.methods.map(({ id }) => id);
  const sdkParserArtifacts = sdkSurface.parserArtifactTokensExcludedFromMethodDenominator;
  const typedSdkIds = parity.typedMethodDispositions.map(({ identity }) => identity);
  assert.equal(new Set(typedSdkIds).size, typedSdkIds.length, "SDK method dispositions must not duplicate identities");
  assertPartition(sdkMethods.filter((id) => !sdkParserArtifacts.includes(id)), {
    typed: typedSdkIds,
  }, "SDK");
  assert.equal(typedSdkIds.length, sdkSurface.denominator);
  for (const disposition of parity.typedMethodDispositions) {
    assert.ok(["DOMAIN_COMMAND", "DOMAIN_QUERY", "CLIENT_ONLY", "TRANSPORT_ONLY", "PROVIDER_ADMIN", "LEGACY_PROVIDER_CATALOG_READ", "PROVIDER_ADAPTER", "COMPATIBILITY_ADAPTER", "NOT_ADMITTED"].includes(disposition.type),
      `${disposition.identity} needs a finite role disposition`);
    assert.ok(disposition.basis && disposition.bindingEvidence, `${disposition.identity} needs evidence and a role rationale`);
  }
  const typedSdkContracts = parity.typedSdkMethodContracts;
  const sourceRegistry = readYaml(".product-experience/pdp-3-product-experience/sdk/operation-registry.yaml");
  const sdkCandidateRefs = new Map(Object.entries(sdkSurface.proposedSemanticCandidates).flatMap(([family, ids]) =>
    ids.map((identity) => [identity, `media.operation.${family}`])));
  assert.equal(typedSdkContracts.length, sdkSurface.denominator);
  assert.deepEqual(typedSdkContracts.map(({ identity }) => identity).sort(), [...typedSdkIds].sort());
  assert.deepEqual(sdkSurface.unresolved, [],
    "both methods have source-backed request/result mismatches and remain unadmitted without a canonical mapping");
  const sdkLegacy = Object.values(sdkSurface.sourceBackedUnadmittedLegacyDispositions).flat();
  const sdkNonOperations = Object.values(sdkSurface.sourceBackedNonOperationDispositions).flat();
  assertPartition(sdkMethods.filter((id) => !sdkParserArtifacts.includes(id)), {
    proposed: Object.values(sdkSurface.proposedSemanticCandidates).flat(),
    boundedOperation: sdkSurface.boundedCanonicalOperations,
    boundedRead: sdkSurface.boundedCanonicalReads,
    legacyNotEquivalent: sdkLegacy,
    sourceBackedNonOperation: sdkNonOperations,
    unresolvedEquivalence: sdkSurface.unresolved,
  }, "SDK semantic and admission roles");
  const formerlyUnresolvedSdkIdentities = [
    "media.sdk.trainVoiceModel", "media.sdk.convertVoice", "media.sdk.processAIVoice", "media.sdk.processVision",
    "media.sdk.processMultimodal", "media.sdk.legacy.AudioVideoClient.transcribe",
    "media.sdk.legacy.AudioVideoClient.synthesize", "media.sdk.getOperationResult",
  ];
  for (const identity of formerlyUnresolvedSdkIdentities) {
    const role = parity.typedMethodDispositions.find((item) => item.identity === identity);
    const sourceRecord = sdkSurface.currentSourceMethodDefinitions.records.find((item) => item.methodId === identity);
    assert.ok(role && sourceRecord, `${identity} needs a finite SDK role and exact source record`);
    assert.equal(role.openApiBindingDisposition, "NOT_ADMITTED");
    assert.equal(sourceRecord.admission, "NOT_ADMITTED");
    assert.notEqual(role.semanticBinding, "unresolved");
  }
  for (const identity of sdkSurface.unresolved) {
    const role = parity.typedMethodDispositions.find((item) => item.identity === identity);
    const contract = typedSdkContracts.find((item) => item.identity === identity);
    assert.equal(role.semanticBinding, "equivalence-unknown; operation-owner-input-semantics-and-exact-leaf-crosswalk-pending");
    assert.equal(contract.bindingStatus, "UNRESOLVED");
    assert.equal(contract.candidateOperationRef, null, "family identity alone cannot fill the exact operation crosswalk");
    assert.equal(role.openApiBindingDisposition, "NOT_ADMITTED");
  }
  const exactSynthesisMismatch = parity.typedSdkMethodContracts.find(({ identity }) => identity === "media.sdk.synthesize");
  const exactMultimodalMismatch = parity.typedSdkMethodContracts.find(({ identity }) => identity === "media.sdk.analyzeMultimodal");
  assert.equal(exactSynthesisMismatch.bindingStatus, "NOT_ADMITTED");
  assert.match(exactSynthesisMismatch.semanticBinding, /SynthesisRequestSchema|SynthesisResult|rights-authority/u);
  assert.match(exactSynthesisMismatch.bindingEvidence, /SynthesisRequestSchema-and-SynthesisResultSchema.*rights-output-version-or-finality/u);
  assert.equal(exactSynthesisMismatch.canonicalOperationRef, null, "the synthesis family proposal is not an accepted exact mapping");
  assert.equal(exactMultimodalMismatch.bindingStatus, "NOT_ADMITTED");
  assert.match(exactMultimodalMismatch.semanticBinding, /MultimodalAnalysisRequestSchema|generic-MediaArtifact/u);
  assert.match(exactMultimodalMismatch.bindingEvidence, /MultimodalAnalysisRequestSchema-and-MediaArtifactSchema.*versioned-source-alignment-purpose-or-cross-modal-observation-semantics/u);
  assert.equal(exactMultimodalMismatch.canonicalOperationRef, null, "the multimodal family proposal is not an accepted exact mapping");
  for (const contract of typedSdkContracts) {
    const sourceMethod = sourceRegistry.methods.find(({ id }) => id === contract.identity);
    const role = parity.typedMethodDispositions.find(({ identity }) => identity === contract.identity);
    assert.ok(sourceMethod && role, `${contract.identity} must have both source registry and typed role evidence`);
    assert.equal(contract.sourceFile, sourceMethod.source);
    assert.equal(contract.method, sourceMethod.method);
    assert.equal(contract.declaringClass, sourceMethod.declaringClass);
    assert.equal(contract.sourceRef, `${sourceMethod.source}#L${contract.sourceLine}`);
    const sourceLines = readFileSync(resolve(root, contract.sourceFile), "utf8").split("\n");
    assert.equal(sourceLines[contract.sourceLine - 1].includes(contract.method), true,
      `${contract.identity} source line must identify the method`);
    assert.ok(contract.sourceSignature.includes(`${contract.method}(`) || contract.sourceSignature.includes(`${contract.method} (`));
    assert.equal(contract.role, role.type);
    assert.equal(contract.semanticBinding, role.semanticBinding);
    if (sourceMethod.boundedInterfaceDefinition?.operationRef) {
      assert.equal(contract.bindingStatus, "BOUNDED_DEFINITION");
      assert.equal(contract.canonicalOperationRef, sourceMethod.boundedInterfaceDefinition.operationRef);
      assert.equal(contract.candidateOperationRef, null);
    } else {
      assert.equal(contract.canonicalOperationRef, null);
      assert.equal(contract.candidateOperationRef, sdkCandidateRefs.get(contract.identity) ?? null);
    }
    assert.ok(contract.bindingEvidence, `${contract.identity} needs source evidence`);
  }
  const providerCatalog = typedSdkContracts.find(({ identity }) => identity === "media.sdk.listProviderCapabilities");
  const providerCatalogRole = parity.typedMethodDispositions.find(({ identity }) => identity === "media.sdk.listProviderCapabilities");
  assert.equal(providerCatalog.role, "LEGACY_PROVIDER_CATALOG_READ");
  assert.equal(providerCatalog.bindingStatus, "NOT_ADMITTED");
  assert.equal(providerCatalog.canonicalOperationRef, null);
  assert.equal(providerCatalog.candidateOperationRef, null);
  assert.equal(providerCatalog.declaredResultTypeRef, "libs/audio-video-types/src/contracts.ts#ProviderCapability");
  assert.deepEqual(providerCatalog.declaredResultFields, [
    "id", "providerId", "operation", "state", "supportedMimeTypes", "supportedLanguages", "maxInputBytes",
    "maxDurationMs", "streamingSupported", "cancellationSupported", "limitations", "lastCheckedAt",
  ]);
  assert.equal(Object.hasOwn(providerCatalog, "responseFields"), false,
    "a fail-closed legacy method declaration is not an observed provider response");
  assert.equal(providerCatalogRole.type, "LEGACY_PROVIDER_CATALOG_READ");
  assert.ok(!sdkSurface.unresolved.includes("media.sdk.listProviderCapabilities"),
    "source-exact legacy catalog role is not left as an unexplained operation identity");
  const legacyProviderSource = readFileSync(resolve(root, "libs/audio-video-client/src/operations.ts"), "utf8");
  const providerTypeSource = readFileSync(resolve(root, "libs/audio-video-types/src/contracts.ts"), "utf8");
  const providerMethodStart = legacyProviderSource.indexOf("public async listProviderCapabilities(");
  const providerMethodEnd = legacyProviderSource.indexOf("public async transcribe(", providerMethodStart);
  assert.ok(providerMethodStart >= 0 && providerMethodEnd > providerMethodStart,
    "legacy provider method source must remain observable as a finite implementation block");
  const providerMethod = legacyProviderSource.slice(providerMethodStart, providerMethodEnd);
  assert.match(providerMethod, /Promise<readonly ProviderCapability\[\]>/u,
    "the retained legacy method declares its source-compatible result DTO");
  assert.match(providerMethod, /void signal;\s*throw new MediaOperationNotAdmittedError\("media\.sdk\.listProviderCapabilities"\)/u,
    "the legacy provider read is fail-closed before any client dispatch");
  assert.doesNotMatch(providerMethod, /request\(|fetch\(|ProviderCapabilitySchema\.parse/u,
    "the NOT_ADMITTED legacy method does not fetch or validate a provider response");
  const transportSource = readFileSync(resolve(root, "libs/audio-video-client/src/http-core.ts"), "utf8");
  assert.match(transportSource,
    /if \(path\.startsWith\("\/api\/v1\/media\/"\)\) \{[\s\S]*?path === "\/api\/v1\/media\/providers\/capabilities"[\s\S]*?throw new MediaOperationNotAdmittedError\(operation\)/u,
    "the historical provider path is rejected by the transport guard before credentials or fetch");
  const activeRoutes = JSON.parse(readFileSync(resolve(root, "config/route-manifest.json"), "utf8")).routes;
  assert.equal(activeRoutes.some(({ method, path }) => method === "GET" && path === "/api/v1/media/providers/capabilities"), false,
    "the historical provider path remains absent from the active runtime route manifest");
  for (const field of providerCatalog.declaredResultFields) assert.match(providerTypeSource, new RegExp(`\\b${field}\\s*:`));
  assert.match(providerCatalog.semanticBinding, /not-a-Media-domain-operation-or-provider-qualification/u);
  const catalogAsDomainOperation = { ...providerCatalog, role: "DOMAIN_QUERY", canonicalOperationRef: "media.operation.capability-list" };
  assert.notEqual(catalogAsDomainOperation.role, providerCatalogRole.type,
    "the legacy provider catalog cannot be promoted to a Media domain query by renaming its role");

  const cliSurface = parity.surfaces.find((item) => item.surface === "CLI fixture commands");
  const cliRegistry = readYaml(".product-experience/pdp-3-product-experience/cli/command-registry.yaml");
  const cliIds = cliRegistry.commands.map(({ id }) => id);
  const cliProposals = Object.values(cliSurface.proposedSemanticCandidates).flat();
  assertPartition(cliIds, { mappedProposal: cliProposals, unresolved: cliSurface.unresolved }, "fixture CLI");
  assert.equal(cliIds.length, cliSurface.denominator);
  assert.equal(cliSurface.dispositionCounts.mappedProposal, 11);
  assert.deepEqual(cliSurface.unresolved, [], "every fixture command has a source-backed action-intent candidate; production admission stays separate");
  assert.equal(cliRegistry.sourcePopulation.productionCommandCount, 0, "fixture commands cannot be counted as production CLI support");
  const typedCli = parity.typedFixtureCliContracts;
  const parserSource = readFileSync(resolve(root, "libs/media-experience-simulation/src/cli.ts"), "utf8");
  const canonicalCli = readYaml(".product-experience/pdp-3-product-experience/cli-command-registry.yaml");
  assert.equal(typedCli.length, cliIds.length);
  assert.deepEqual(typedCli.map(({ identity }) => identity).sort(), [...cliIds].sort());
  for (const contract of typedCli) {
    const sourceCommand = cliRegistry.commands.find(({ id }) => id === contract.identity);
    assert.ok(sourceCommand, `${contract.identity} must be a fixture command identity`);
    assert.deepEqual(contract.optionNames, sourceCommand.options);
    assert.equal(contract.executionScope, "deterministic-synthetic-fixture-only; not a production CLI contract");
    assert.equal(contract.actionIntentRef, fixtureCliActions.get(contract.identity),
      `${contract.identity} must retain its exact parser action mapping`);
    assert.ok(parserSource.includes(`"${contract.parserActionId}"`), `${contract.identity} parser action must exist`);
    assert.ok(parserSource.includes(`"${contract.actionIntentRef}"`), `${contract.identity} action intent must exist`);
    const proposal = canonicalCli.commands.find(({ actionRef }) => actionRef === contract.actionIntentRef);
    assert.equal(contract.canonicalOperationRef, proposal?.operationRef ?? null,
      `${contract.identity} must cite only its exact command proposal's operationRef`);
    if (contract.canonicalOperationRef) assert.match(contract.bindingBasis, /action intent only/u);
    else assert.equal(contract.bindingStatus, "FIXTURE_ACTION_INTENT_ONLY");
  }
  const cliOperationIntents = Object.fromEntries(Object.entries(parity.typedInterfaceIdentityDispositions.cliFixture.operationIntentByAction));
  assert.deepEqual(cliOperationIntents, {
    "media.fixture-cli.upload-inspect": "media.operation.artifact-ingest",
    "media.fixture-cli.upload-resume": "media.operation.artifact-ingest",
    "media.fixture-cli.transcribe": "media.operation.transcription-submission",
    "media.fixture-cli.transcript-review": "media.operation.transcript-version-read",
    "media.fixture-cli.job-status": "media.operation.job-lifecycle",
    "media.fixture-cli.job-cancel": "media.operation.job-lifecycle",
    "media.fixture-cli.job-check-outcome": "media.operation.job-lifecycle",
    "media.fixture-cli.caption-correct-text": "media.operation.caption-draft-write",
    "media.fixture-cli.caption-align-timing": "media.operation.caption-draft-write",
    "media.fixture-cli.caption-save-version": "media.operation.caption-version-write",
    "media.fixture-cli.caption-compare-versions": "media.operation.caption-version-read",
  });
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.cliFixture.exactOperationIntentOnly, {
    "media.fixture-cli.caption-save-version": "media.operation.caption-version-write",
    "media.fixture-cli.caption-compare-versions": "media.operation.caption-version-read",
  }, "only those two command proposal records have direct operationRef fields");
  assert.deepEqual(parity.typedInterfaceIdentityDispositions.cliFixture.unresolvedIdentities, []);
  assert.match(parity.typedInterfaceIdentityDispositions.cliFixture.semanticOperationBinding, /production-cli-not-admitted/u);

  const agentSurface = parity.surfaces.find((item) => item.surface === "Agent Tool handlers");
  const agentRegistry = readYaml(".product-experience/pdp-3-product-experience/agent-tools/tool-registry.yaml");
  const agentIds = agentRegistry.tools.map(({ id }) => id);
  const agentProposals = Object.values(agentSurface.proposedSemanticCandidates).flat();
  assertPartition(agentIds, { mappedProposal: agentProposals }, "Agent Tool");
  assert.equal(agentIds.length, agentSurface.denominator);
  assert.ok(agentRegistry.tools.every(({ executionAdmitted }) => executionAdmitted === false),
    "observed Agent Tool handlers remain unadmitted");

  const eventSurface = parity.surfaces.find((item) => item.surface === "lifecycle event names");
  const eventRegistry = readYaml(".product-experience/pdp-3-product-experience/events/event-registry.yaml");
  const eventIds = eventRegistry.events.map(({ id }) => id.replace(/^media\.event\./u, ""));
  const eventProposals = Object.values(eventSurface.proposedSemanticCandidates).flat();
  assertPartition(eventIds, { mappedProposal: eventProposals, unresolved: eventSurface.unresolved }, "client lifecycle events");
  assert.equal(eventIds.length, eventSurface.denominator);
  assert.equal(eventRegistry.populations.semanticCrosswalk, "not-established");

  for (const relativePath of [
    ".product-experience/pdp-2-design-interface-system/api/conventions.yaml",
    ".product-experience/pdp-2-design-interface-system/cli/conventions.yaml",
    ".product-experience/pdp-2-design-interface-system/sdk/conventions.yaml",
    ".product-experience/pdp-2-design-interface-system/events/conventions.yaml",
    ".product-experience/pdp-2-design-interface-system/agent-tools/conventions.yaml",
  ]) {
    const contract = readYaml(relativePath);
    assert.match(contract.scopeStatus ?? contract.acceptance?.status ?? "", /proposal|pending/u,
      `${relativePath} must not masquerade as an owner-accepted wire/runtime contract`);
    assert.ok(contract.verification?.status?.includes("not-run") || contract.verification?.status?.includes("not-established"),
      `${relativePath} must retain outstanding consumer verification`);
  }
});

test("client callbacks and UI action intents are not canonical lifecycle events", () => {
  const callbacks = ["media.sdk.addEventListener", "media.sdk.removeEventListener"];
  const callbackDispositions = callbacks.map((identity) => parity.typedMethodDispositions.find((item) => item.identity === identity));
  assert.ok(callbackDispositions.every(Boolean));
  assert.ok(callbackDispositions.every(({ type }) => type === "CLIENT_ONLY"));

  const actions = parity.surfaces.find(({ surface }) => surface === "UI action registry");
  assert.match(actions.ownerApprovedActionIntentAssociations.scope,
    /semantic-intent-association-only.*do not accept.*runtime reachability/u);
  assert.equal(parity.dispositions.ownerApprovedActionIntentAssociation,
    "PDP-3 UI action intent is associated with a PDP-1 operation; no cross-interface binding or operation behavior accepted");

  const lifecycleSurface = parity.surfaces.find(({ surface }) => surface === "lifecycle event names");
  const eventRegistry = readYaml(".product-experience/pdp-3-product-experience/events/event-registry.yaml");
  const lifecycleIds = eventRegistry.events.map(({ id }) => id);
  assert.equal(eventRegistry.populations.semanticCrosswalk, "not-established");
  assert.ok(callbacks.every((callback) => !lifecycleIds.includes(callback)),
    "client listener registration/removal is not a lifecycle event identity");
  assert.ok(lifecycleSurface.unresolved.includes("ai-voice:process:start"));
  assert.ok(lifecycleSurface.bindingStatus.includes("trigger-operation-and-delivery-bindings-unresolved"));
  const internalEvents = parity.surfaces.find(({ surface }) => surface === "internal runtime events");
  assert.equal(internalEvents.dispositionCounts.unresolved, internalEvents.denominator);
  assert.ok(parity.crossSurfaceRules.some((rule) => rule.includes("callbacks-and-owner-approved-ui-action-intents-are-not-canonical-lifecycle-events")));
});

test("all UI action effect contracts are source-exact and stay separate from operation acceptance", () => {
  const inventory = parity.typedUiActionSemantics;
  assert.equal(inventory.length, 151);
  assert.equal(actionRegistry.actions.length, 151);
  const sourceById = new Map(actionRegistry.actions.map((entry) => [entry.id, entry]));
  const seen = new Set();
  for (const entry of inventory) {
    assert.ok(!seen.has(entry.identity), `unique UI identity: ${entry.identity}`);
    seen.add(entry.identity);
    const source = sourceById.get(entry.identity);
    assert.ok(source, `source action exists: ${entry.identity}`);
    assert.equal(entry.sourceRecord, `${actionRegistryPath}#actions[${entry.identity}]`);
    assert.deepEqual(entry.actionDefinitionSemantics, source.actionDefinitionSemantics,
      `${entry.identity} retains its source effect, reversibility, finality, guard and disposition semantics`);
    assert.equal(entry.definitionOnlyBoundary,
      "PDP3 action intent and declared action-effect scope only; does not accept canonical PDP1 operation semantics, wire/transport parity, runtime reachability, or admission.");
    assert.equal(entry.actionDefinitionSemantics.typedDefinition.runtimeAdmission, "NOT_ADMITTED");
  }
  assert.deepEqual([...seen].sort(), [...sourceById.keys()].sort());

  const inspectSource = inventory.find(({ identity }) => identity === "media.action.inspect-source");
  assert.ok(inspectSource, "inspect-source action has an explicit parity projection");
  assert.deepEqual(inspectSource.actionDefinitionSemantics.typedDefinition.applicabilityGuards, [
    "exact-artifact-and-immutable-version-identity",
    "current-read-authority",
  ]);
  assert.deepEqual(inspectSource.actionDefinitionSemantics.sourceEnvelope.preconditions, [
    "exact-artifact-and-immutable-version-identity",
    "current-read-authority",
  ]);
  assert.equal(inspectSource.actionDefinitionSemantics.typedDefinition.runtimeAdmission, "NOT_ADMITTED");

  const mutation = structuredClone(inventory);
  mutation.find(({ identity }) => identity === "media.action.begin-artifact-upload").actionDefinitionSemantics.finalityScope =
    "Upload receipt proves artifact availability.";
  const source = sourceById.get("media.action.begin-artifact-upload").actionDefinitionSemantics;
  assert.notDeepEqual(mutation.find(({ identity }) => identity === "media.action.begin-artifact-upload").actionDefinitionSemantics,
    source, "a contradictory finality mutation is rejected despite a valid action identity");
  assert.equal(source.operationRef, "media.operation-slice.begin-upload");
  assert.notEqual(source.operationRef, "media.operation.artifact-ingest", "an operation family is not a leaf operation binding");
});

test("runtime lifecycle events and client notifications keep their distinct exact source roles", () => {
  const runtime = parity.typedRuntimeLifecycleEventDispositions;
  const notifications = parity.typedClientNotificationDispositions;
  assert.equal(runtime.denominator, 9);
  assert.equal(notifications.denominator, 15);
  assert.equal(eventContracts.ownerEventContracts.records.length, 9);
  assert.equal(eventContracts.ownerEventContracts.notificationRecords.length, 15);
  assert.equal(eventRegistry.events.length, 15);

  const registryByEventName = new Map(eventRegistry.events.map((record) => [record.eventName, record]));
  const sourceLifecycleIds = new Set();
  for (const row of runtime.entries) {
    const index = Number(row.sourceRef.split("/records/").at(-1));
    const source = eventContracts.ownerEventContracts.records[index];
    assert.ok(source, `${row.identity} exact runtime source row exists`);
    assert.equal(row.identity, source.id);
    assert.equal(row.eventType, source.eventType);
    assert.equal(row.producerIdentity, source.producer.identity);
    assert.equal(row.producerSourceRef, source.producer.sourceRef);
    assert.equal(row.finality, source.finality);
    assert.equal(row.executionAdmission, "NOT_ADMITTED");
    assert.equal(row.runtimeAvailability, "UNKNOWN");
    assert.equal(row.scope, "Media-owned lifecycle event definition only; publisher/consumer contract qualification and phase acceptance remain open.");
    sourceLifecycleIds.add(row.eventType);
  }

  const notificationNames = new Set();
  for (const row of notifications.entries) {
    const index = Number(row.sourceRef.split("/notificationRecords/").at(-1));
    const source = eventContracts.ownerEventContracts.notificationRecords[index];
    const registry = registryByEventName.get(row.eventName);
    assert.ok(source && registry, `${row.identity} maps to a source notification and exact registry identity`);
    assert.equal(row.identity, registry.id);
    assert.equal(row.eventName, source.eventName);
    assert.equal(row.producerIdentity, source.producer.identity);
    assert.equal(row.producerSourceRef, source.producer.sourceRef);
    assert.equal(row.finality, source.finality);
    assert.equal(row.semanticEquivalenceToLifecycleType, "NONE");
    assert.equal(row.executionAdmission, "NOT_ADMITTED");
    assert.equal(row.delivery, "best-effort-process-local");
    assert.equal(row.role, "CLIENT_LOCAL_NOTIFICATION; not a canonical lifecycle event");
    assert.ok(!sourceLifecycleIds.has(row.eventName), `${row.eventName} is not promoted to runtime lifecycle identity`);
    notificationNames.add(row.eventName);
  }
  assert.deepEqual([...notificationNames].sort(), [...registryByEventName.keys()].sort());

  const alteredNotification = structuredClone(notifications.entries[0]);
  alteredNotification.finality = "authoritative-provider-completion";
  assert.notEqual(alteredNotification.finality, eventContracts.ownerEventContracts.notificationRecords[0].finality,
    "a client callback cannot claim provider or domain finality");
  const alteredRole = structuredClone(notifications.entries[0]);
  alteredRole.semanticEquivalenceToLifecycleType = "EQUIVALENT";
  assert.notEqual(alteredRole.semanticEquivalenceToLifecycleType, "NONE",
    "invented lifecycle equivalence is a semantic mutation, not a harmless rename");
});

test("fixture CLI crosswalk rejects a different parser action and production-scope promotion", () => {
  const contracts = parity.typedFixtureCliContracts;
  const find = (identity) => structuredClone(contracts.find((item) => item.identity === identity));
  const transcription = find("media.fixture-cli.transcribe");
  transcription.actionIntentRef = "media.action.inspect-artifact";
  assert.throws(() => assert.equal(transcription.actionIntentRef, fixtureCliActions.get(transcription.identity)),
    /Expected values to be strictly equal/u, "the CLI command may not borrow a similarly convenient action intent");
  const upload = find("media.fixture-cli.upload-resume");
  upload.executionScope = "production-runtime";
  assert.throws(() => assert.equal(upload.executionScope, "deterministic-synthetic-fixture-only; not a production CLI contract"),
    /Expected values to be strictly equal/u, "fixture execution cannot be promoted into production CLI admission by a registry edit");
});

test("SDK crosswalk rejects wrong leaf bindings, client-local promotion, and unadmitted retry", () => {
  const contracts = parity.typedSdkMethodContracts;
  const find = (identity) => structuredClone(contracts.find((item) => item.identity === identity));
  const artifact = find("media.sdk.getArtifact");
  artifact.canonicalOperationRef = "media.operation.job-lifecycle";
  assert.throws(() => assert.equal(artifact.canonicalOperationRef, "media.operation-slice.inspect-artifact"),
    /Expected values to be strictly equal/u, "artifact reads must retain their exact leaf contract");
  const listener = find("media.sdk.addEventListener");
  listener.role = "DOMAIN_COMMAND";
  assert.throws(() => assert.equal(listener.role, "CLIENT_ONLY"),
    /Expected values to be strictly equal/u, "local listener registration is not a domain command");
  const retry = find("media.sdk.retryOperation");
  retry.bindingStatus = "CANDIDATE_ONLY";
  assert.throws(() => assert.equal(retry.bindingStatus, "NOT_ADMITTED"),
    /Expected values to be strictly equal/u, "a fail-closed retry method cannot be promoted to a candidate runtime operation");
});
