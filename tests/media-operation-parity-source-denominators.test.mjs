import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { parse as parseYaml } from "yaml";
import { buildCrosswalk, enumerateDeclarations } from "../scripts/generate-media-sdk-declaration-crosswalk.mjs";

const parityPath = ".product-experience/interface-parity/operation-parity.yaml";
const openApiPath = "contracts/openapi/media.yaml";
const protoPaths = [
  "modules/speech/stt-service/src/main/proto/stt_service.proto",
  "modules/speech/tts-service/src/main/proto/tts_service.proto",
  "modules/vision/vision-service/src/main/proto/vision_service.proto",
  "modules/intelligence/multimodal-service/src/main/proto/multimodal_service.proto",
];

const parity = readFileSync(parityPath, "utf8");
const openApi = readFileSync(openApiPath, "utf8");
const ownerOperations = parseYaml(readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8"));
const actionRegistry = parseYaml(readFileSync(".product-experience/pdp-3-product-experience/action-registry.yaml", "utf8"));
const operationParity = parseYaml(parity);
const routeManifest = JSON.parse(readFileSync("config/route-manifest.json", "utf8"));
const apiRegistry = readFileSync(".product-experience/pdp-3-product-experience/api/api-registry.yaml", "utf8");
const protos = protoPaths.map((path) => ({ path, text: readFileSync(path, "utf8") }));

function surface(name, nextName) {
  const start = parity.indexOf(`  - surface: ${name}\n`);
  assert.notEqual(start, -1, `${name} parity surface exists`);
  const end = parity.indexOf(`\n  - surface: ${nextName}`, start + 1);
  return parity.slice(start, end < 0 ? undefined : end);
}

function inlineList(text, key) {
  const escaped = key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = text.match(new RegExp(`^\\s*${escaped}: \\[([^\\]]*)\\]$`, "mu"));
  assert.ok(match, `parity source contains ${key} identity list`);
  return match[1].split(",").map((value) => value.trim()).filter(Boolean);
}

function httpSourceIds(source) {
  return [...source.matchAll(/^\s+operationId:\s*([^\s#]+)\s*$/gmu)].map(([, id]) => id);
}

function protoSourceIds(sources) {
  return sources.flatMap(({ text }) => {
    const services = [...text.matchAll(/^service\s+(\w+)\s*\{/gmu)];
    return services.flatMap((service, index) => {
      const start = service.index + service[0].length;
      const end = services[index + 1]?.index ?? text.length;
      return [...text.slice(start, end).matchAll(/^\s*rpc\s+(\w+)\s*\(/gmu)]
        .map(([, method]) => `${service[1]}.${method}`);
    });
  });
}

function candidateIds(surfaceText) {
  const block = surfaceText.match(/\n    (?:proposedSemanticCandidates|explicitlyProposed):\n([\s\S]*?)(?=\n    (?:ownerAdapterRequired|unresolved):)/u)?.[1] ?? "";
  return [...block.matchAll(/\[([^\]]*)\]/gu)]
    .flatMap(([, values]) => values.split(",").map((value) => value.trim()).filter(Boolean));
}

function grpcUnresolvedIds(surfaceText) {
  const block = surfaceText.match(/\n    unresolved:\n([\s\S]*?)(?=\n    sourceBackedNonOperationDispositions:)/u)?.[1] ?? "";
  return [...block.matchAll(/^      (\w+): \[([^\]]*)\]$/gmu)]
    .flatMap(([, serviceName, values]) => values.split(",").filter((method) => method.trim()).map((method) => `${serviceName}.${method.trim()}`));
}

function grpcOwnerAdapterRequiredIds(surfaceText) {
  const block = surfaceText.match(/\n    ownerAdapterRequired:\n([\s\S]*?)(?=\n    unresolved:)/u)?.[1] ?? "";
  return [...block.matchAll(/^      (\w+): \[([^\]]*)\]$/gmu)]
    .flatMap(([, serviceName, values]) => values.split(",").map((method) => method.trim()).filter(Boolean).map((method) => `${serviceName}.${method}`));
}

function grpcNonOperationIds(surfaceText) {
  const block = surfaceText.match(/\n    sourceBackedNonOperationDispositions:\n([\s\S]*?)(?=\n    dispositionCounts:)/u)?.[1] ?? "";
  return [...block.matchAll(/^\s+- ([A-Za-z][A-Za-z0-9_.]+)$/gmu)].map(([, id]) => id);
}

function typedHttpContract(identity) {
  const start = parity.indexOf(`  - identity: ${identity}\n`, parity.indexOf("typedHttpOperationContracts:\n"));
  assert.notEqual(start, -1, `${identity} typed HTTP contract exists`);
  const end = parity.indexOf("\n  - identity:", start + 1);
  return parity.slice(start, end < 0 ? undefined : end);
}

function assertExactPartition(sourceIds, partitionIds, label) {
  assert.equal(new Set(sourceIds).size, sourceIds.length, `${label} source identities are unique`);
  assert.equal(new Set(partitionIds).size, partitionIds.length, `${label} crosswalk identities are unique`);
  assert.deepEqual([...partitionIds].sort(), [...sourceIds].sort(), `${label} crosswalk covers exactly the source identities`);
}

test("top-level P1 UI action denominator matches the current action registry and typed proposal crosswalk", () => {
  const ui = ownerOperations.sourceDenominators.uiProductActions;
  const rootActionIds = actionRegistry.actions.map(({ id }) => id);
  const ownerDefinedActionIds = actionRegistry.ownerDefinedActions.map(({ id }) => id);
  const identityPopulation = ui.currentActionIdentityPopulation;

  assert.equal(ownerOperations.sourceDenominators.status,
    "observed-counts; member-to-operation-semantic-bindings-incomplete");
  assert.match(ownerOperations.scopeStatus, /^proposal-only;/u,
    "the P1 operation semantics remain proposal-only");
  assert.equal(operationParity.status,
    "source-inventory-reconciliation; no-cross-interface-bindings-owner-accepted");
  assert.equal(ui.source, ".product-experience/pdp-3-product-experience/action-registry.yaml#/actions");
  assert.equal(ui.count, rootActionIds.length);
  assert.equal(identityPopulation.rootActionCount, rootActionIds.length);
  assert.equal(identityPopulation.separatelyOwnerDefinedActionCount, ownerDefinedActionIds.length);
  assert.equal(identityPopulation.totalIdentityCount, rootActionIds.length + ownerDefinedActionIds.length);
  assert.deepEqual(identityPopulation.separatelyOwnerDefinedActionRefs.slice().sort(), ownerDefinedActionIds.slice().sort());
  assert.equal(ui.historicalSnapshot.runtimeAdmission, "NOT_ADMITTED");
  assert.deepEqual(ui.ambiguousOperationCandidates, []);

  const mappedActionIds = Object.keys(ui.explicitOperationIds);
  assertExactPartition(rootActionIds, [...mappedActionIds, ...ui.unresolvedActionIds],
    "top-level P1 UI action");

  const typedProposalRefs = Object.fromEntries(operationParity.typedUiActionDispositions.entries
    .filter(({ operationRef }) => operationRef)
    .map(({ identity, operationRef }) => [identity, operationRef]));
  const exactOwnerReviewedActionSlices = Object.fromEntries(
    Object.entries(ui.exactOwnerReviewedSliceBindings).filter(([identity]) => identity.startsWith("media.action.")),
  );
  const expectedTypedRefs = { ...ui.explicitOperationIds, ...exactOwnerReviewedActionSlices };
  assert.deepEqual(typedProposalRefs, expectedTypedRefs,
    "typed UI parity reflects top-level P1 proposal mappings with exact owner-reviewed action slices applied");
  assert.deepEqual(operationParity.typedUiActionDispositions.operationBindingCounts, {
    mappedProposal: mappedActionIds.length,
    ownerDefinedIntentOnly: ownerDefinedActionIds.length,
    ambiguous: 0,
    unresolved: ui.unresolvedActionIds.length,
  });
});

test("HTTP and gRPC proposal/unresolved crosswalks partition exact current source identities", () => {
  const http = surface("HTTP", "gRPC");
  const httpSource = httpSourceIds(openApi);
  const manifestIds = routeManifest.routes.map(({ operationId }) => operationId);
  const boundedHttpIds = [...http.matchAll(/^        (\w+): media\.operation(?:-slice)?\.[^\n]+$/gmu)].map(([, identity]) => identity);
  const httpTransportOnlyIds = [...http.matchAll(/^        - (\w+)$/gmu)].map(([, identity]) => identity);
  const httpSourceBoundNotAdmitted = inlineList(http, "sourceBoundNotAdmitted");
  assert.deepEqual(httpSourceBoundNotAdmitted.sort(), [
    "getMediaJobByLifecycleRef",
    "getMediaLifecycleCheckpoint",
    "listMediaLifecycleEvents",
    "acknowledgeMediaLifecycleEvents",
  ].sort(), "the four PXD-268 lifecycle HTTP operations remain source-bound but not admitted");
  assert.match(http, /sourceBoundNotAdmittedBindings:[\s\S]*?decisionRef: \.product-experience\/decision-log\.md#PXD-268[\s\S]*?runtimeAdmission: NOT_ADMITTED/u);
  const httpCrosswalk = [...candidateIds(http), ...boundedHttpIds, ...inlineList(http, "unresolved"), ...httpTransportOnlyIds, ...httpSourceBoundNotAdmitted];
  assert.equal(httpSource.length, 38, "OpenAPI currently exposes 38 HTTP operation identities");
  assert.equal(routeManifest.routes.length, 38, "the committed runtime route manifest has 38 route identities");
  assert.deepEqual([...manifestIds].sort(), [...httpSource].sort(), "OpenAPI and route manifest expose the exact same HTTP identity set");
  assert.ok(httpTransportOnlyIds.includes("selectAndConfirmWorkspaceContext"), "the PXD-293 Shared handoff adapter has no Media domain operation");
  assert.equal(candidateIds(http).includes("listMediaProjects"), false, "PXD-294 binds project listing to its exact P1 query");
  assert.match(http, /listMediaProjects: media\.operation-slice\.list-projects/u);
  assert.deepEqual(inlineList(http, "unresolved"), [], "all source-bound HTTP operations have an owner mapping");
  assert.match(apiRegistry, /PXD-293\/PXD-294 source-bound route IDs/u);
  for (const identity of ["submitCanonicalMediaJob", "inspectCanonicalMediaJob"]) {
    assert.match(apiRegistry, new RegExp(`id: media\\.http\\.${identity}[\\s\\S]*?pdp1OperationRef: media\\.operation`),
      `${identity} has a source-linked P1 binding in P3`);
  }
  assertExactPartition(httpSource, httpCrosswalk, "HTTP");

  const grpc = surface("gRPC", "CLI fixture commands");
  const grpcSource = protoSourceIds(protos);
  const grpcAdapterRequired = grpcOwnerAdapterRequiredIds(grpc);
  const grpcCrosswalk = [...candidateIds(grpc), ...grpcAdapterRequired, ...grpcUnresolvedIds(grpc), ...grpcNonOperationIds(grpc)];
  assert.equal(grpcSource.length, 45);
  assertExactPartition(grpcSource, grpcCrosswalk, "gRPC");
  assert.equal(candidateIds(grpc).length, 18, "the recorded gRPC candidate count remains source-inventory-only");
  assert.equal(grpcAdapterRequired.length, 4, "four STT profile methods have exact owner definitions and still need field-level adapters");
  assert.deepEqual(grpcUnresolvedIds(grpc), ["VisionService.ResolveSourceFrame"],
    "source-frame resolution remains unbound until an owner-defined PDP-1 operation identity exists");
  assert.equal(grpcNonOperationIds(grpc).length, 22, "health, provider administration, legacy TTS profiles, and unimplemented feedback retain explicit non-domain dispositions");
});

test("HTTP and gRPC source partitions reject stale, missing, and duplicate crosswalk identities", () => {
  const grpc = surface("gRPC", "CLI fixture commands");
  const sourceIds = protoSourceIds(protos);
  const candidates = candidateIds(grpc);
  const adapterRequired = grpcOwnerAdapterRequiredIds(grpc);
  const unresolved = grpcUnresolvedIds(grpc);
  const nonOperation = grpcNonOperationIds(grpc);
  const expectRejected = (ids, reason) => assert.throws(() => assertExactPartition(sourceIds, ids, "gRPC"), reason);

  expectRejected([...candidates, ...adapterRequired.slice(1), ...unresolved, ...nonOperation], /covers exactly the source identities/u);
  expectRejected([...candidates, ...adapterRequired, ...unresolved, ...nonOperation, "VisionService.StaleMethod"], /covers exactly the source identities/u);
  expectRejected([...candidates, ...adapterRequired, ...unresolved, ...nonOperation, candidates[0]], /crosswalk identities are unique/u);

  const http = surface("HTTP", "gRPC");
  const httpIds = httpSourceIds(openApi);
  const boundedHttpIds = [...http.matchAll(/^        (\w+): media\.operation-slice\.[^\n]+$/gmu)].map(([, identity]) => identity);
  const httpTransportOnlyIds = [...http.matchAll(/^        - (\w+)$/gmu)].map(([, identity]) => identity);
  const httpCrosswalk = [...candidateIds(http), ...boundedHttpIds, ...inlineList(http, "unresolved"), ...httpTransportOnlyIds];
  assert.throws(() => assertExactPartition(httpIds, httpCrosswalk.slice(1), "HTTP"), /covers exactly the source identities/u);
  assert.throws(() => assertExactPartition(httpIds, [...httpCrosswalk, "staleHttpOperation"], "HTTP"), /covers exactly the source identities/u);
  assert.throws(() => assertExactPartition(httpIds, [...httpCrosswalk, httpCrosswalk[0]], "HTTP"), /crosswalk identities are unique/u);
});

test("new HTTP route identities retain their exact source and non-admission boundaries", () => {
  const workspace = typedHttpContract("selectAndConfirmWorkspaceContext");
  assert.match(workspace, /^  - identity: selectAndConfirmWorkspaceContext\n    sourceRef: contracts\/openapi\/media\.yaml#\/paths\/~1api~1v1~1workspace-context\/put$/mu);
  assert.match(workspace, /bindingStatus: TRANSPORT_ONLY\n    fieldParityStatus: SOURCE_BACKED_NON_OPERATION; canonical-operation-field-parity-not-applicable\n    canonicalOperationRef: null/u);
  assert.match(workspace, /PXD-293[\s\S]*external Shared identity handoff[\s\S]*non-authoritative workspace preference[\s\S]*no Media domain operation or mutation/u);

  const projects = typedHttpContract("listMediaProjects");
  assert.match(projects, /^  - identity: listMediaProjects\n    sourceRef: contracts\/openapi\/media\.yaml#\/paths\/~1api~1v1~1projects\/get$/mu);
  assert.match(projects, /bindingStatus: BOUNDED_DEFINITION[\s\S]*?canonicalOperationRef: media\.operation-slice\.list-projects/u);
  assert.match(projects, /PXD-294[\s\S]*Shared membership and per-project read policy[\s\S]*Runtime admission remains NOT_ADMITTED/u);

  for (const [identity, route] of [
    ["submitCanonicalMediaJob", "~1api~1v2~1jobs/post"],
    ["inspectCanonicalMediaJob", "~1api~1v2~1jobs~1{jobId}/get"],
  ]) {
    const contract = typedHttpContract(identity);
    assert.ok(contract.startsWith(`  - identity: ${identity}\n    sourceRef: contracts/openapi/media.yaml#/paths/${route}`),
      `${identity} records its exact OpenAPI source pointer`);
    assert.match(contract, /bindingStatus: BOUNDED_DEFINITION[\s\S]*?canonicalOperationRef: media\.operation/u);
    assert.match(contract, /PXD-288[\s\S]*Runtime admission remains NOT_ADMITTED/u);
    assert.match(apiRegistry, new RegExp(`id: media\\.http\\.${identity}`));
  }
});

test("CLI crosswalk is exact and SDK registry reports exact source-pair discrepancies", () => {
  const cliSurface = surface("CLI fixture commands", "SDK registry");
  const cliRegistry = readFileSync(".product-experience/pdp-3-product-experience/cli/command-registry.yaml", "utf8");
  const cliSourceIds = [...cliRegistry.matchAll(/^\s+- id: (media\.fixture-cli\.[^\n]+)$/gmu)].map(([, id]) => id);
  assert.equal(cliSourceIds.length, 11);
  assertExactPartition(cliSourceIds, [...candidateIds(cliSurface), ...inlineList(cliSurface, "unresolved")], "CLI fixture command");

  const sdkSurface = surface("SDK registry", "Agent Tool handlers");
  const sdkRegistry = readFileSync(".product-experience/pdp-3-product-experience/sdk/operation-registry.yaml", "utf8");
  const sdkRows = sdkRegistry.split(/(?=^  - id: )/mu).flatMap((record) => {
    const id = record.match(/^  - id: ([^\n]+)/mu)?.[1];
    const method = record.match(/^    method: ([^\n]+)/mu)?.[1];
    const visibility = record.match(/^    visibility: ([^\n]+)/mu)?.[1];
    const source = record.match(/^    source: ([^\n]+)/mu)?.[1];
    const declaringClass = record.match(/^    declaringClass: ([^\n]+)/mu)?.[1];
    return id && method && visibility === "public" && source ? [{ id, method, source, declaringClass }] : [];
  });
  assert.equal(sdkRows.length, 33, "SDK registry methodEntryCount must match the raw method rows");
  assert.match(sdkRegistry, /^  methodEntryCount: 33$/mu);
  const parserArtifactIds = inlineList(sdkSurface, "parserArtifactTokensExcludedFromMethodDenominator");
  const artifactIds = new Set(parserArtifactIds);
  const transportOnlyIds = inlineList(sdkSurface, "TRANSPORT_ONLY");
  const clientOnlyIds = inlineList(sdkSurface, "CLIENT_ONLY");
  const providerAdapterIds = inlineList(sdkSurface, "PROVIDER_ADAPTER");
  const legacyCatalogReadIds = inlineList(sdkSurface, "LEGACY_PROVIDER_CATALOG_READ");
  const notAdmittedIds = inlineList(sdkSurface, "NOT_ADMITTED");
  const boundedCanonicalReadIds = inlineList(sdkSurface, "boundedCanonicalReads");
  const boundedCanonicalOperationIds = inlineList(sdkSurface, "boundedCanonicalOperations");
  const legacyDispositionBlock = sdkSurface.match(/\n    sourceBackedUnadmittedLegacyDispositions:\n([\s\S]*?)(?=\n    (?:parserArtifactTokensExcludedFromMethodDenominator|dispositionCounts):)/u)?.[1] ?? "";
  const legacyDispositionIds = [...legacyDispositionBlock.matchAll(/\[([^\]]*)\]/gu)]
    .flatMap(([, values]) => values.split(",").map((value) => value.trim()).filter(Boolean));
  assert.deepEqual(providerAdapterIds, ["media.sdk.documentIntelligenceSceneTextAdapter.recognizeFrame"]);
  assert.deepEqual(notAdmittedIds.sort(), ["media.sdk.retry", "media.sdk.retryOperation"]);
  assert.deepEqual(boundedCanonicalReadIds.sort(), ["media.sdk.getArtifact", "media.sdk.getUploadSession"]);
  assert.deepEqual(boundedCanonicalOperationIds.sort(), ["media.sdk.completeUploadSession", "media.sdk.createUploadSession", "media.sdk.uploadPart"]);
  const nonOperationIds = [...transportOnlyIds, ...clientOnlyIds];
  assert.deepEqual(transportOnlyIds.sort(), ["media.sdk.getAllServicesStatus", "media.sdk.getServiceStatus"]);
  assert.deepEqual(clientOnlyIds.sort(), ["media.sdk.addEventListener", "media.sdk.removeEventListener", "media.sdk.wait"]);
  assert.deepEqual(legacyCatalogReadIds, ["media.sdk.listProviderCapabilities"]);
  const semanticPartition = [...candidateIds(sdkSurface), ...boundedCanonicalOperationIds, ...boundedCanonicalReadIds, ...inlineList(sdkSurface, "unresolved"), ...nonOperationIds, ...providerAdapterIds, ...legacyCatalogReadIds, ...notAdmittedIds, ...legacyDispositionIds];
  assert.equal(new Set(sdkRows.map(({ id }) => id)).size, sdkRows.length, "SDK registry identities are unique");
  assertExactPartition(
    sdkRows.filter(({ id }) => !artifactIds.has(id)).map(({ id }) => id),
    semanticPartition,
    "SDK registry method identity",
  );

  const declarationPairs = enumerateDeclarations(process.cwd())
    .filter((record) => (record.kind === "classMethod" || record.kind === "classMethodSignature")
      && record.visibility === "public" && record.exported)
    .map(({ source, declaringClass, name }) => `${source}#${declaringClass}#${name}`);
  const declarationNames = new Set(declarationPairs);
  const crosswalk = JSON.parse(readFileSync(".product-experience/pdp-3-product-experience/sdk/declaration-crosswalk.v1.json", "utf8"));
  assert.deepEqual(crosswalk, buildCrosswalk(process.cwd()),
    "the checked-in SDK declaration crosswalk matches the current TypeScript AST and operation registry");
  const censusValue = (field) => Number(sdkRegistry.match(new RegExp(`^  ${field}: (\\d+)$`, "mu"))?.[1]);
  assert.deepEqual({
    sourceFileCount: censusValue("sourceFileCount"),
    publicClassMemberDeclarations: censusValue("publicClassMemberDeclarations"),
    registryBackedPublicMethods: censusValue("registryBackedPublicMethods"),
    overloadSignatures: censusValue("overloadSignatures"),
    unregisteredPublicMethods: censusValue("unregisteredPublicMethods"),
    exportedFunctions: censusValue("exportedFunctions"),
    parserArtifactRows: censusValue("parserArtifactRows"),
  }, {
    sourceFileCount: crosswalk.summary.sourceFileCount,
    publicClassMemberDeclarations: crosswalk.summary.publicClassMemberDeclarations,
    registryBackedPublicMethods: crosswalk.summary.registryBackedPublicMethods,
    overloadSignatures: crosswalk.summary.overloadSignatures,
    unregisteredPublicMethods: crosswalk.summary.unregisteredPublicMethods,
    exportedFunctions: crosswalk.summary.exportedFunctions,
    parserArtifactRows: crosswalk.summary.parserArtifactRows,
  }, "the authored SDK census matches the generated source crosswalk");
  const publicClassMemberIds = crosswalk.declarations
    .filter((record) => (record.kind === "classMethod" || record.kind === "classMethodSignature") && record.visibility === "public" && record.exported)
    .map((record) => record.id);
  assert.deepEqual(declarationPairs.sort(), publicClassMemberIds.sort(),
    "the current TypeScript-AST census and checked-in crosswalk enumerate identical public class-member declarations");
  const overloadPairs = declarationPairs.filter((pair, index) => declarationPairs.indexOf(pair) !== index);
  const overloadIds = crosswalk.declarations.filter((record) => record.classification === "overloadSignature").map((record) => record.id);
  assert.deepEqual(overloadPairs, overloadIds, 'only the documented completion overload signatures repeat a logical source identity');
  assert.equal(declarationPairs.length, crosswalk.summary.publicClassMemberDeclarations,
    'public class-member declarations equal the AST crosswalk census');
  const unregisteredIds = crosswalk.declarations.filter((record) => record.classification === "unregisteredPublicMethod").map((record) => record.id);
  assert.equal(unregisteredIds.length, crosswalk.summary.unregisteredPublicMethods);
  assert.ok(sdkRows.every(({ source, declaringClass, method }) => !unregisteredIds.includes(`${source}#${declaringClass}#${method}`)),
    "unregistered public declarations are classified, never silently promoted into registry method rows");
  const logicalDeclarationPairs = [...new Set(declarationPairs)];
  assert.equal(logicalDeclarationPairs.length, crosswalk.summary.registryBackedPublicMethods + unregisteredIds.length);

  const devStoryboardRegistry = sdkRegistry.slice(sdkRegistry.indexOf("\ndevelopmentOnlyActionBoundMethods:") + 1);
  assert.match(devStoryboardRegistry, /^developmentOnlyActionBoundMethods:\n/u,
    "the source-bound storyboard SDK call is registered outside the product-operation rows");
  assert.match(devStoryboardRegistry, /\n  count: 1\n/u);
  assert.match(devStoryboardRegistry, /\n    - id: media\.sdk\.dev\.saveStoryboardPlan\n      method: saveStoryboardPlan\n      declaringClass: MediaDevProjectTimelineClient\n      source: libs\/audio-video-client\/src\/dev-project-timeline\.ts\n      operationRef: media\.operation\.action\.save-storyboard-revision\n      actionRef: media\.action\.save-storyboard-revision\n      httpMethod: POST\n      httpPath: \/dev\/v1\/projects\/\{projectId\}\/storyboard-plans/u);
  assert.equal(sdkRows.some(({ id }) => id === "media.sdk.dev.saveStoryboardPlan"), false,
    "the DEV_ONLY storyboard action does not inflate the 33 product-method denominator");
  const storyboardDeclaration = crosswalk.declarations.find((record) => record.id
    === "libs/audio-video-client/src/dev-project-timeline.ts#MediaDevProjectTimelineClient#saveStoryboardPlan");
  assert.equal(storyboardDeclaration?.classification, "unregisteredPublicMethod");
  assert.equal(storyboardDeclaration?.unregisteredKind, "developmentOnlyProjectHostMethod");

  const nonArtifactRows = sdkRows.filter(({ id }) => !artifactIds.has(id));
  const candidateIdsAndUnresolved = new Set(semanticPartition);
  const crosswalkPairs = nonArtifactRows
    .filter(({ id }) => candidateIdsAndUnresolved.has(id))
    .map(({ source, declaringClass, method }) => `${source}#${declaringClass}#${method}`);
  assert.equal(new Set(crosswalkPairs).size, crosswalkPairs.length, "SDK source pairs are unique in the crosswalk");
  assertExactPartition(
    logicalDeclarationPairs,
    [...crosswalkPairs, ...unregisteredIds],
    "SDK public source/class/method",
  );
  assert.deepEqual(parserArtifactIds.sort(), ["media.sdk.clearTimeout", "media.sdk.for", "media.sdk.if"]);
  for (const id of parserArtifactIds) {
    const row = sdkRows.find((candidate) => candidate.id === id);
    assert.ok(row, `${id} remains explicitly represented as a parser-artifact registry row`);
    assert.equal(row.declaringClass, "none; parser-artifact", `${id} is explicitly marked as a parser artifact`);
    assert.equal(declarationNames.has(`${row.source}#${row.declaringClass}#${row.method}`), false, `${id} is not an exported public method declaration in its declared source/class`);
  }
  for (const row of nonArtifactRows) {
    assert.ok(row.declaringClass, `${row.id} declares its source class`);
    assert.equal(declarationNames.has(`${row.source}#${row.declaringClass}#${row.method}`), true, `${row.id} method ${row.method} is declared in its recorded source/class`);
  }
  const adapterRow = nonArtifactRows.find(({ id }) => id === providerAdapterIds[0]);
  assert.equal(adapterRow?.source, "libs/audio-video-client/src/scene-text-adapter.ts");
  assert.equal(adapterRow?.declaringClass, "DocumentIntelligenceSceneTextAdapter");
  assert.equal(adapterRow?.method, "recognizeFrame");
  const retry = nonArtifactRows.find(({ id }) => id === "media.sdk.retryOperation");
  assert.equal(retry?.source, "libs/audio-video-client/src/operations.ts");
  assert.equal(retry?.declaringClass, "MediaOperationClient");

  const uploadRead = nonArtifactRows.find(({ id }) => id === "media.sdk.getUploadSession");
  assert.equal(uploadRead?.source, "libs/audio-video-client/src/operations.ts");
  assert.equal(uploadRead?.declaringClass, "MediaOperationClient");
  assert.equal(uploadRead?.method, "getUploadSession");

  const sdkTyped = parity.slice(parity.indexOf("typedMethodDispositions:"), parity.indexOf("typedInterfaceIdentityDispositions:"));
  assert.match(sdkTyped, /- identity: media\.sdk\.documentIntelligenceSceneTextAdapter\.recognizeFrame\n    type: COMPATIBILITY_ADAPTER\n    semanticBinding: not-a-media-http-operation/u);
  assert.match(sdkTyped, /- identity: media\.sdk\.retryOperation\n    type: NOT_ADMITTED\n    semanticBinding: not-admitted-to-current-media-runtime/u);
  assert.match(sdkTyped, /- identity: media\.sdk\.getUploadSession\n    type: DOMAIN_QUERY\n    semanticBinding: accepted-bounded-wire-read[\s\S]*?openApiOperationId: getMediaUpload[\s\S]*?ownerDecisionRef: \.product-experience\/decision-log\.md#PXD-040/u);
  assert.doesNotMatch(parity, /source: libs\/audio-video-client\/src\/operations\.ts, method: POST, path: '\/api\/v1\/media\/operations\/\{parameter\}:retry'/u,
    "retry route must not be reported as an active source call after the SDK fails closed");
  assert.match(sdkRegistry, /targetContractSource: services\/document-intelligence\/contracts\/protocol-v1\.md\n    targetClientPackageObservation: '@ghatana\/document-intelligence-client@0\.1\.0'\n    targetClientAdmission: NOT_CONSUMED; package-peer-is-@ghatana\/document-extraction@0\.1\.0-SNAPSHOT/u,
    "adapter provenance records the observed public DI contract and explicitly denies claiming package consumption");
  assert.match(sdkRegistry, /media\.sdk\.retryOperation[\s\S]*?experienceBinding: SOURCE_COMPATIBLE_BUT_NOT_ADMITTED; MediaOperationNotAdmittedError-before-transport/u);
});
