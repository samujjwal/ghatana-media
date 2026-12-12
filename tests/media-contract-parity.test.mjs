import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createRequire } from "node:module";
import { createHash } from "node:crypto";
import { analyzeContractParity, canonicalOperationAcceptance, collectLiveInput, discoverSdkSourceFiles, parseNotAdmittedSdkRoutes, parseSdkHttpCalls, parseSdkOpenApiDispositions, parseSdkRegistryMethods, validateTypedContractBindings } from "../scripts/check-media-contract-parity.mjs";

const typedBindingFixture = {
  schemaVersion: "media.interface-parity.typed-contract-bindings.v1",
  denominators: { exportedTypes: 1, publicSchemas: 1 },
  runtimeSupportImplied: false,
  semanticOperationParity: "UNRESOLVED",
  wireParity: "UNRESOLVED",
  bindings: [{ schema: "MediaJobSchema", type: "MediaJob", role: "NOT_ADMITTED", pdp1Refs: [], bindingStatus: "NOT_ADMITTED", runtimeSupport: false }],
};

const validStructuralInput = (overrides = {}) => ({
  openapi: `  /api/v1/jobs:\n    post:\n      operationId: submitJob\n`,
  runtimeManifest: JSON.stringify({ routes: [{ method: "POST", path: "/api/v1/jobs", operationId: "submitJob" }] }),
  httpRegistry: `    method: POST\n    path: "/api/v1/jobs"\n    operationId: submitJob\n`,
  grpcRegistry: `    service: STTService\n    method: Transcribe\n`,
  protoFiles: [`service STTService {\n  rpc Transcribe (Request) returns (Response);\n}`],
  sdkOperationIds: ["submitJob"],
  sdkPaths: [],
  types: `export const MediaJobSchema = z.object({});\nexport type MediaJob = {};\n`,
  typedContractBindings: typedBindingFixture,
  pdp1DomainObjects: "",
  agentToolRegistry: `  - id: av.speech-to-text\n`,
  pdp1Operations: `scopeStatus: proposal-only; exact-operation-bindings-and-owner-review-pending\nbindingStatus: proposed only\n`,
  ...overrides,
});

test("typed contract catalog validation rejects missing, duplicate, stale, and non-admitted operation bindings", () => {
  const currentManifest = JSON.parse(readFileSync(".product-experience/interface-parity/typed-contract-bindings.json", "utf8"));
  const types = readFileSync("libs/audio-video-types/src/contracts.ts", "utf8");
  const domainObjects = readFileSync(".product-experience/pdp-1-domain-data/domain-objects.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const validate = (manifest, source = types) => validateTypedContractBindings(manifest, source, domainObjects, operations);

  const duplicateSchema = structuredClone(currentManifest);
  duplicateSchema.bindings.push({ ...duplicateSchema.bindings[0] });
  assert.ok(validate(duplicateSchema).some((error) => error.includes("duplicate schema binding")));

  const staleRef = structuredClone(currentManifest);
  staleRef.bindings[0].pdp1Refs.push("media.domain.not-in-pdp1");
  assert.ok(validate(staleRef).some((error) => error.includes("unsupported PDP-1 reference")));

  const futureSource = `${types}\nexport const NewlyAddedSchema = z.string();\nexport type NewlyAdded = z.infer<typeof NewlyAddedSchema>;\n`;
  assert.ok(validate(currentManifest, futureSource).some((error) => error.includes("missing schema binding: NewlyAddedSchema")));
  assert.ok(validate(currentManifest, futureSource).some((error) => error.includes("missing type binding: NewlyAdded")));

  const admittedSpecialized = structuredClone(currentManifest);
  const voiceTraining = admittedSpecialized.bindings.find((entry) => entry.schema === "VoiceTrainingRequestSchema");
  voiceTraining.role = "DOMAIN_OPERATION_INPUT_PROJECTION";
  voiceTraining.bindingStatus = "PROPOSAL_ROLE_ONLY";
  voiceTraining.pdp1Refs = ["media.operation.synthesis"];
  assert.ok(validate(admittedSpecialized).some((error) => error.includes("VoiceTrainingRequestSchema: source contract must remain NOT_ADMITTED")));

  const operationKind = currentManifest.bindings.find((entry) => entry.schema === "MediaOperationKindSchema");
  assert.equal(operationKind.role, "OPERATION_KIND_ENUM_PROJECTION");
  assert.equal(operationKind.bindingStatus, "PROPOSAL_ROLE_ONLY");
  assert.equal(operationKind.runtimeSupport, false);
  assert.equal(currentManifest.semanticOperationParity, "UNRESOLVED");

  const promotedEnum = structuredClone(currentManifest);
  promotedEnum.bindings.find((entry) => entry.schema === "MediaOperationKindSchema").role = "OPERATION_INPUT";
  assert.ok(validate(promotedEnum).some((error) => error.includes("MediaOperationKindSchema: unsupported role OPERATION_INPUT")));
});

test("preserves matching OpenAPI/runtime/PDP-3 route identity while reporting semantic proposals non-green", () => {
  const result = analyzeContractParity(validStructuralInput());
  assert.equal(result.structural.openapiRoutes, 1);
  assert.equal(result.structural.runtimeRoutes, 1);
  assert.equal(result.structural.httpRegistryRoutes, 1);
  assert.equal(result.gaps.some((gap) => gap.includes("OpenAPI/runtime route manifest")), false);
  assert.equal(result.semanticStatus, "UNRESOLVED");
  assert.equal(result.passed, false);
  assert.match(result.gaps.join("\n"), /not accepted mappings/);
});

test("dispositions the four unadmitted Agent Tool boundaries without accepting operation parity", () => {
  const toolRegistry = readFileSync(".product-experience/pdp-3-product-experience/agent-tools/tool-registry.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const conventions = readFileSync(".product-experience/pdp-2-design-interface-system/agent-tools/conventions.yaml", "utf8");
  const { parse } = createRequire(join(process.cwd(), "../ghatana-tools/package.json"))("yaml");
  const parsedRegistry = parse(toolRegistry);
  const inputSchemaVersions = parsedRegistry.tools.filter(({ inputSchema }) => inputSchema?.schemaVersion?.value === null && inputSchema?.schemaVersion?.status === "not-declared-by-handler");
  const resultSchemaVersions = parsedRegistry.tools.filter(({ observedResult }) => observedResult?.schemaVersion?.value === null && observedResult?.schemaVersion?.status === "not-declared-by-handler-or-delegate-contract");
  const operationCandidates = parsedRegistry.tools.filter(({ operationBinding }) => /^media\.operation\./u.test(operationBinding?.value ?? "") && operationBinding?.status === "owner-defined-operation-candidate; adapter-mapping-and-runtime-pending");
  const sourceBoundButUnwired = parsedRegistry.tools.filter(({ operationBinding }) => operationBinding?.status === "source-bound-by-PXD-238/PXD-240; request-mapping-implemented-but-not-wired; result-and-runtime-pending");

  // The four Media definition schemas and operation candidates are explicit,
  // but their current Java handlers stop before dispatch. Generic validator
  // utilities do not establish canonical handler/API parity or admission.
  assert.equal(inputSchemaVersions.length, 4);
  assert.equal(resultSchemaVersions.length, 4);
  assert.equal(operationCandidates.length, 3);
  assert.deepEqual(sourceBoundButUnwired.map(({ id, executionAdmitted }) => [id, executionAdmitted]), [["av.multimodal-inference", false]]);
  assert.match(toolRegistry, /adapter-mapping-and-runtime-pending/u);
  assert.match(conventions, /mediaOwnedToolDefinitionContracts/u);
  assert.match(conventions, /status: NOT_IMPLEMENTED/u);
  assert.match(parsedRegistry.contractObservationPolicy.inputSchema, /closed top-level key sets and local field validation/u);
  assert.match(parsedRegistry.contractObservationPolicy.inputSchema, /not a published JSON Schema/u);
  assert.match(parsedRegistry.contractObservationPolicy.outputSchema, /AgentToolInput\.dispatch validates a successful delegate output against the supplied ToolContract outputSchema \(Draft 2020-12/u);
  assert.match(parsedRegistry.contractObservationPolicy.delegateInputForwarding, /None of the four current handlers dispatches/u);
  assert.match(parsedRegistry.contractObservationPolicy.outputSchema, /does not bind the four YAML descriptors as public result schemas/u);
  assert.match(parsedRegistry.contractObservationPolicy.outputSchema, /an empty schema remains unresolved/u);
  assert.match(conventions, /no tool is admitted, callable, or authorized by this convention/u);

  // The operation catalog explicitly remains proposal-only, with cross-
  // interface bindings and owner review pending. Those source facts make the
  // second finding a real semantic dependency, not a structural mismatch.
  assert.match(operations, /^scopeStatus: proposal-only;[\s\S]*?cross-interface-bindings-and-owner-review-pending$/mu);
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  assert.match(parity, /bindingStatus: names align to existing operation family names; handler\s+schema\/authority contract and semantic-owner acceptance remain pending/u);
  assert.match(parity, /bindingStatus: 18-domain-operation-candidates-remain-proposed;\s+eight-source-evidenced-health-or-metrics-identities-are-transport-only;\s+ten-model-or-voice-administration-identities-are-provider-admin;\s+four-STT-profile-operations-have-exact-owner-definitions-but-legacy-adapters-are-required-and-wire-parity-is-not-established;\s+three-TTS-profile-RPCs-are-source-backed-engine-profile-administration-not-Media-domain-operations;\s+SubmitFeedback-is-explicitly-unimplemented-pending-persistence-and-learning-provider/u);

  const actual = analyzeContractParity(validStructuralInput({
    agentToolRegistry: toolRegistry,
    agentToolConventions: conventions,
    agentToolRuntimeDispositions: readFileSync(".product-experience/pdp-3-product-experience/agent-tools/runtime-dispositions.json", "utf8"),
    pdp1Operations: operations,
  }));
  assert.deepEqual(actual.gaps.filter((gap) => gap.startsWith("Agent Tool structural inventory")), [],
    "the exact unsupported Agent Tool boundary is dispositioned");
  assert.deepEqual(actual.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"],
    "the separate proposal-only job-lifecycle semantics remain unresolved");
  assert.equal(actual.gaps.filter((gap) => gap.startsWith("semantic binding unresolved:")).length, 1);
  assert.ok(actual.reconciledFindings.some(({ finding, disposition }) =>
    finding.startsWith("Agent Tool structural inventory found 4 tools")
      && disposition === "all-four-tool-boundaries-explicitly-unsupported-and-execution-NOT_ADMITTED"));
  assert.equal(parsedRegistry.tools.some(({ executionAdmitted }) => executionAdmitted !== false), false);
});

test("does not disposition Agent Tool parity when a boundary reason or fail-closed status is missing", () => {
  const toolRegistry = readFileSync(".product-experience/pdp-3-product-experience/agent-tools/tool-registry.yaml", "utf8");
  const conventions = readFileSync(".product-experience/pdp-2-design-interface-system/agent-tools/conventions.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const dispositions = JSON.parse(readFileSync(".product-experience/pdp-3-product-experience/agent-tools/runtime-dispositions.json", "utf8"));
  dispositions.tools[0].requestMapping.reason = "";
  const result = analyzeContractParity(validStructuralInput({
    agentToolRegistry: toolRegistry,
    agentToolConventions: conventions,
    agentToolRuntimeDispositions: JSON.stringify(dispositions),
    pdp1Operations: operations,
  }));
  assert.ok(result.gaps.some((gap) => gap.startsWith("Agent Tool structural inventory found 4 tools")));

  dispositions.tools[0].requestMapping.reason = "A sufficiently detailed boundary reason that remains explicitly closed.";
  dispositions.tools[0].authorityExecution.disposition = "ADMITTED";
  const admittedBoundary = analyzeContractParity(validStructuralInput({
    agentToolRegistry: toolRegistry,
    agentToolConventions: conventions,
    agentToolRuntimeDispositions: JSON.stringify(dispositions),
    pdp1Operations: operations,
  }));
  assert.ok(admittedBoundary.gaps.some((gap) => gap.startsWith("Agent Tool structural inventory found 4 tools")));
});

test("detects HTTP route or operation identity drift", () => {
  const result = analyzeContractParity(validStructuralInput({
    runtimeManifest: JSON.stringify({ routes: [{ method: "POST", path: "/api/v1/jobs", operationId: "differentOperation" }] }),
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("operationId drift")));
});

test("rejects SDK client path divergence from the runtime routes", () => {
  const result = analyzeContractParity(validStructuralInput({
    sdkCalls: [{ source: "sdk-client", method: "GET", path: "/api/v1/media/jobs" }],
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("client path divergence") && gap.includes("/api/v1/media/jobs")));
});

test("source-dispositioned legacy paths reconcile individually without becoming OpenAPI bindings", () => {
  const disposition = `compatibilityRouteFindings:\n  disposition: NOT_ADMITTED_TO_CURRENT_RUNTIME_ROUTE_MANIFEST; exact source evidence\n  sourceFindings:\n    - {source: sdk-client, method: GET, path: '/legacy/jobs/{parameter}'}\n\ntypedUiActionDispositions:\n  denominator: 0\n`;
  const routeDispositions = parseNotAdmittedSdkRoutes(disposition);
  assert.equal(routeDispositions.length, 1);
  const result = analyzeContractParity(validStructuralInput({
    sdkCalls: [{ source: "sdk-client", method: "GET", path: "/legacy/jobs/{id}" }],
    sdkRouteDispositions: routeDispositions,
  }));
  assert.equal(result.reconciledFindings.length, 1);
  assert.match(result.reconciledFindings[0].finding, /client path divergence/u);
  assert.equal(result.gaps.some((gap) => /client path divergence/u.test(gap)), false);
  assert.equal(result.observedFindingCount, result.gaps.length + 1);
  assert.equal(result.passed, false, "other unresolved structural/semantic findings remain non-green");
});

test("retained but fail-closed SDK path identities do not become current route divergences", () => {
  const disposition = `compatibilityRouteFindings:
  disposition: NOT_ADMITTED_TO_CURRENT_RUNTIME_ROUTE_MANIFEST
  sourceFindings:
    - {source: sdk-client, method: GET, path: '/legacy/live', pathIdentityStatus: RETAINED_LEGACY_CANDIDATE, methodDispatchStatus: DISPATCHABLE}
    - {source: sdk-client, method: GET, path: '/legacy/closed', pathIdentityStatus: RETAINED_LEGACY_CANDIDATE, methodDispatchStatus: FAIL_CLOSED_BEFORE_TRANSPORT}
    - {source: sdk-client, method: GET, path: '/legacy/retired', pathIdentityStatus: RETIRED_OPERATION_METHOD, methodDispatchStatus: FAIL_CLOSED_BEFORE_TRANSPORT}
`;
  assert.deepEqual(parseNotAdmittedSdkRoutes(disposition), [{
    source: "sdk-client", method: "GET", path: "/legacy/live", disposition: "NOT_ADMITTED",
  }]);
});

test("definition-only mode rejects an unrecognized Agent Tool operation-binding status", () => {
  const input = collectLiveInput();
  const source = input.agentToolRegistry.replace(
    "source-bound-by-PXD-238/PXD-240; request-mapping-implemented-but-not-wired; result-and-runtime-pending",
    "unreviewed operation status",
  );
  assert.notEqual(source, input.agentToolRegistry, "fixture must change the current source value");
  const result = analyzeContractParity({ ...input, agentToolRegistry: source }, { mode: "definition-only" });
  assert.equal(result.passed, false);
  assert.ok(result.gaps.some((gap) => gap.startsWith("definition-only prerequisite failed:")));
  assert.equal(result.deferredFindings.some(({ id }) => id === "agent-tool-runtime-and-shared-admission"), false);
  assert.equal(result.reconciledFindings.some(({ finding }) => finding.startsWith("Agent Tool structural inventory found 4 tools")), false);
});

test("four SDK identities without OpenAPI routes have explicit NOT_ADMITTED parity dispositions", () => {
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const dispositions = parseSdkOpenApiDispositions(parity);
  const unresolvedRouteMethods = [
    "media.sdk.legacy.AudioVideoClient.transcribe",
    "media.sdk.legacy.AudioVideoClient.synthesize",
    "media.sdk.retryOperation",
    "media.sdk.getOperationResult",
  ];
  const byIdentity = new Map(dispositions.map((entry) => [entry.identity, entry]));

  for (const identity of unresolvedRouteMethods) {
    assert.equal(byIdentity.get(identity)?.disposition, "NOT_ADMITTED", `${identity} must stay outside OpenAPI binding`);
  }
  const expectedSemanticBindings = new Map([
    ["media.sdk.legacy.AudioVideoClient.transcribe", "legacy-provider-call-not-equivalent-to-transcript-version-operation"],
    ["media.sdk.legacy.AudioVideoClient.synthesize", "legacy-provider-call-not-equivalent-to-canonical-synthesis"],
    ["media.sdk.retryOperation", "not-admitted-to-current-media-runtime"],
    ["media.sdk.getOperationResult", "legacy-unvalidated-result-observation-not-canonical-result"],
  ]);
  for (const [identity, semanticBinding] of expectedSemanticBindings) {
    const identityBlock = parity.match(new RegExp(
      `- identity: ${identity.replaceAll(".", "\\.")}\\n([\\s\\S]*?)(?=\\n- identity:|\\ntypedInterfaceIdentityDispositions:)`,
      "u",
    ))?.[1] ?? "";
    assert.match(identityBlock, new RegExp(`semanticBinding: ${semanticBinding}`, "u"), `${identity} retains its source-backed semantic disposition`);
    assert.match(identityBlock, /openApiBindingDisposition: NOT_ADMITTED/u, `${identity} remains outside OpenAPI binding`);
  }

  const reconciled = analyzeContractParity(validStructuralInput({
    sdkOperationIds: unresolvedRouteMethods,
    sdkOpenApiDispositions: dispositions.filter((entry) => unresolvedRouteMethods.includes(entry.identity)),
  }));
  assert.equal(reconciled.gaps.some((gap) => gap.startsWith("SDK operation has no explicit OpenAPI binding:")), false);
  assert.equal(reconciled.reconciledFindings.filter((item) => item.finding.startsWith("SDK operation has no explicit OpenAPI binding:")).length, 4);

  const missingOne = analyzeContractParity(validStructuralInput({
    sdkOperationIds: unresolvedRouteMethods,
    sdkOpenApiDispositions: dispositions.filter((entry) => entry.identity !== unresolvedRouteMethods[0]),
  }));
  assert.ok(missingOne.gaps.includes(`SDK operation has no explicit OpenAPI binding: ${unresolvedRouteMethods[0]}`));
});

test("binds the exact existing upload-session SDK read to the individually approved inspect-upload query only", () => {
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const disposition = parseSdkOpenApiDispositions(parity).find((entry) => entry.identity === "media.sdk.getUploadSession");
  assert.deepEqual(disposition, {
    identity: "media.sdk.getUploadSession",
    type: "DOMAIN_QUERY",
    operationId: "getMediaUpload",
    ownerDecisionRef: ".product-experience/decision-log.md#PXD-040",
    disposition: "BOUNDED_CANONICAL_READ",
  });
  const source = [
    "export class MediaOperationClient {",
    "  public async getUploadSession(uploadId: string): Promise<CanonicalMediaUploadSessionObservation> {",
    "    return this.request(\"GET\", `/api/v1/artifacts/uploads/${encodeURIComponent(requestedUploadId)}`, undefined, parser, signal);",
    "  }",
    "}",
  ].join("\n");
  const routes = {
    openapi: "  /api/v1/artifacts/uploads/{uploadId}:\n    get:\n      operationId: getMediaUpload\n",
    runtimeManifest: JSON.stringify({ routes: [{ method: "GET", path: "/api/v1/artifacts/uploads/{uploadId}", operationId: "getMediaUpload" }] }),
    httpRegistry: '    method: GET\n    path: "/api/v1/artifacts/uploads/{uploadId}"\n    operationId: getMediaUpload\n',
  };
  const result = analyzeContractParity(validStructuralInput({
    ...routes,
    sdkOperationIds: ["media.sdk.getUploadSession"],
    sdkCalls: [{ source: "libs/audio-video-client/src/operations.ts", method: "GET", path: "/api/v1/artifacts/uploads/{parameter}" }],
    sdkSourceFiles: { "libs/audio-video-client/src/operations.ts": source },
    sdkOpenApiDispositions: [disposition],
  }));
  assert.equal(result.gaps.some((gap) => gap.startsWith("SDK operation has no explicit OpenAPI binding:")), false);
  assert.equal(result.reconciledFindings.filter((entry) => entry.disposition === "BOUNDED_CANONICAL_READ").length, 1);

  const wrongRoute = analyzeContractParity(validStructuralInput({
    ...routes,
    sdkOperationIds: ["media.sdk.getUploadSession"],
    sdkCalls: [{ source: "libs/audio-video-client/src/operations.ts", method: "GET", path: "/api/v1/artifacts/{parameter}" }],
    sdkSourceFiles: { "libs/audio-video-client/src/operations.ts": source },
    sdkOpenApiDispositions: [disposition],
  }));
  assert.ok(wrongRoute.gaps.includes("SDK operation has no explicit OpenAPI binding: media.sdk.getUploadSession"));

  const wrongAuthority = analyzeContractParity(validStructuralInput({
    ...routes,
    sdkOperationIds: ["media.sdk.getUploadSession"],
    sdkCalls: [{ source: "libs/audio-video-client/src/operations.ts", method: "GET", path: "/api/v1/artifacts/uploads/{parameter}" }],
    sdkSourceFiles: { "libs/audio-video-client/src/operations.ts": source },
    sdkOpenApiDispositions: [{ ...disposition, ownerDecisionRef: ".product-experience/decision-log.md#PXD-045" }],
  }));
  assert.ok(wrongAuthority.gaps.includes("SDK operation has no explicit OpenAPI binding: media.sdk.getUploadSession"));
});

test("maps each existing SDK upload command only to its exact method, active route, operation ID, and bounded decision", () => {
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const dispositions = parseSdkOpenApiDispositions(parity);
  const cases = [
    {
      id: "media.sdk.createUploadSession", method: "POST", path: "/api/v1/artifacts/uploads", operationId: "beginMediaUpload",
      sourceMethod: "createUploadSession", source: 'public async createUploadSession() {\n    return this.request("POST", "/api/v1/artifacts/uploads", body);\n  }',
    },
    {
      id: "media.sdk.uploadPart", method: "PUT", path: "/api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}", operationId: "appendMediaChunk",
      sourceMethod: "uploadPart", source: 'public async uploadPart() {\n    return this.fetchImpl(`/api/v1/artifacts/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`, { method: "PUT" });\n  }',
    },
    {
      id: "media.sdk.completeUploadSession", method: "POST", path: "/api/v1/artifacts/uploads/{uploadId}/complete", operationId: "completeMediaUpload",
      sourceMethod: "completeUploadSession", source: 'public async completeUploadSession() {\n    return this.request("POST", `/api/v1/artifacts/uploads/${encodeURIComponent(uploadId)}/complete`, undefined);\n  }',
    },
  ];
  const createInput = (entry, overrides = {}) => {
    const disposition = dispositions.find(item => item.identity === entry.id);
    const source = `export class MediaOperationClient { ${entry.source} }`;
    return validStructuralInput({
      openapi: `  ${entry.path}:\n    ${entry.method.toLowerCase()}:\n      operationId: ${entry.operationId}\n`,
      runtimeManifest: JSON.stringify({ routes: [{ method: entry.method, path: entry.path, operationId: entry.operationId }] }),
      httpRegistry: `    method: ${entry.method}\n    path: "${entry.path}"\n    operationId: ${entry.operationId}\n`,
      sdkOperationIds: [entry.id],
      sdkCalls: [{ source: "libs/audio-video-client/src/operations.ts", method: entry.method, path: entry.path.replaceAll("{uploadId}", "{parameter}").replaceAll("{chunkIndex}", "{parameter}") }],
      sdkSourceFiles: { "libs/audio-video-client/src/operations.ts": source },
      sdkOpenApiDispositions: [disposition],
      ...overrides,
    });
  };
  for (const entry of cases) {
    const disposition = dispositions.find(item => item.identity === entry.id);
    assert.equal(disposition?.disposition, "BOUNDED_CANONICAL_OPERATION");
    assert.equal(disposition?.operationId, entry.operationId);
    assert.equal(disposition?.ownerDecisionRef, ".product-experience/decision-log.md#PXD-051");
    const result = analyzeContractParity(createInput(entry));
    assert.equal(result.gaps.some(gap => gap.startsWith("SDK operation has no explicit OpenAPI binding:")), false, entry.id);
    assert.equal(result.reconciledFindings.some(row => row.disposition === "BOUNDED_CANONICAL_OPERATION"), true, entry.id);

    const swapped = analyzeContractParity(createInput(entry, {
      sdkOpenApiDispositions: [{ ...disposition, operationId: cases.find(other => other !== entry).operationId }],
    }));
    assert.ok(swapped.gaps.includes(`SDK operation has no explicit OpenAPI binding: ${entry.id}`), `${entry.id} rejects another existing operation ID`);

    const wrongRoute = analyzeContractParity(createInput(entry, {
      sdkCalls: [{ source: "libs/audio-video-client/src/operations.ts", method: "GET", path: "/api/v1/artifacts/{parameter}" }],
    }));
    assert.ok(wrongRoute.gaps.includes(`SDK operation has no explicit OpenAPI binding: ${entry.id}`), `${entry.id} rejects route/method drift`);

    const wrongAuthority = analyzeContractParity(createInput(entry, {
      sdkOpenApiDispositions: [{ ...disposition, ownerDecisionRef: ".product-experience/decision-log.md#PXD-045" }],
    }));
    assert.ok(wrongAuthority.gaps.includes(`SDK operation has no explicit OpenAPI binding: ${entry.id}`), `${entry.id} rejects unrelated owner decision`);
  }
});

test("reports stale route dispositions instead of silently changing the parity denominator", () => {
  const result = analyzeContractParity(validStructuralInput({
    sdkCalls: [],
    sdkRouteDispositions: [{ source: "sdk-client", method: "GET", path: "/legacy/jobs", disposition: "NOT_ADMITTED" }],
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("stale SDK route disposition") && gap.includes("/legacy/jobs")));
});

test("reconciles the SDK registry-method count warning only when all source call sites parsed", () => {
  const input = validStructuralInput({
    sdkCalls: [{ source: "sdk-client", method: "POST", path: "/api/v1/jobs" }],
    sdkRegistryOperationCount: 27,
    sdkRegistryHttpVerbCount: 0,
  });
  const result = analyzeContractParity(input);
  assert.equal(result.observedFindingCount, result.gaps.length + result.reconciledFindings.length);
  assert.ok(result.reconciledFindings.some((item) => item.finding.includes("SDK operation registry has 27 entries")));
  assert.equal(result.gaps.some((gap) => gap.includes("SDK operation registry has 27 entries")), false);

  const unparsed = analyzeContractParity({
    ...input,
    sdkCalls: [{ source: "sdk-client", path: "/api/v1/jobs" }],
  });
  assert.ok(unparsed.gaps.some((gap) => gap.includes("SDK operation registry has 27 entries")));
});

test("rejects an SDK HTTP method mismatch even when the normalized path matches", () => {
  const result = analyzeContractParity(validStructuralInput({
    sdkCalls: [{ source: "sdk-client", method: "GET", path: "/api/v1/jobs" }],
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("client method divergence")
    && gap.includes("GET /api/v1/jobs") && gap.includes("POST /api/v1/jobs")));
});

test("normalizes SDK path parameters before comparing method and route", () => {
  const result = analyzeContractParity(validStructuralInput({
    openapi: `  /api/v1/jobs/{jobId}:\n    get:\n      operationId: getJob\n`,
    runtimeManifest: JSON.stringify({ routes: [{ method: "GET", path: "/api/v1/jobs/{jobId}", operationId: "getJob" }] }),
    httpRegistry: `    method: GET\n    path: "/api/v1/jobs/{jobId}"\n    operationId: getJob\n`,
    sdkCalls: [{ source: "sdk-client", method: "GET", path: "/api/v1/jobs/{parameter}" }],
  }));
  assert.equal(result.gaps.some((gap) => gap.includes("client method divergence") || gap.includes("client path divergence")), false);
});

test("extracts explicit verbs from request, fetch, submit, and facade call sites", () => {
  const calls = parseSdkHttpCalls([
    'this.request("POST", "/api/v1/jobs", body);',
    'this.fetchImpl(`/api/v1/jobs/${encodeURIComponent(id)}`, { method: "PUT" });',
    'this.submit("/api/v1/jobs", body);',
    "this.callService({\n  method: 'GET',\n  path: '/health',\n});",
  ].join("\n"), "fixture-sdk");
  assert.deepEqual(calls.map(({ method, path }) => ({ method, path })), [
    { method: "POST", path: "/api/v1/jobs" },
    { method: "POST", path: "/api/v1/jobs" },
    { method: "PUT", path: "/api/v1/jobs/{parameter}" },
    { method: "GET", path: "/health" },
  ]);
});

test("extracts routes passed through mutation helpers and source-local fetchRaw paths", () => {
  const calls = parseSdkHttpCalls([
    'this.requestMutation("/api/v1/artifacts/uploads", body, parser);',
    'this.requestMutation(`/api/v1/artifacts/uploads/${encodeURIComponent(uploadId)}/complete`, undefined, parser);',
    'const path = `/api/v1/artifacts/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`;',
    'this.transport.fetchRaw(`${this.transport.baseUrl}${path}`, { method: "PUT", body }, signal);',
  ].join("\n"), "fixture-sdk");
  assert.deepEqual(calls.map(({ method, path }) => ({ method, path })), [
    { method: "POST", path: "/api/v1/artifacts/uploads" },
    { method: "POST", path: "/api/v1/artifacts/uploads/{parameter}/complete" },
    { method: "PUT", path: "/api/v1/artifacts/uploads/{parameter}/chunks/{parameter}" },
  ]);
});

test("SDK registry method extraction excludes control tokens and built-in calls but retains public methods", () => {
  const registry = ["getStatus", "for", "if", "clearTimeout", "cancel"].map((method) =>
    `  - id: media.sdk.${method}\n    method: ${method}\n    visibility: public\n    source: sdk.ts`).join("\n");
  const methods = parseSdkRegistryMethods(registry, {
    "sdk.ts": `export class Client {\n  public getStatus(): string { return \"ok\"; }\n  public cancel(): void { clearTimeout(timer); if (true) {} for (;;) break; }\n}`,
  });
  assert.deepEqual(methods.map(({ method }) => method), ["getStatus", "cancel"]);
});

test("SDK source discovery includes a third recursively discovered public class source", () => {
  const temporaryRoot = mkdtempSync(join(tmpdir(), "ghatana-media-sdk-sources-"));
  try {
    const src = join(temporaryRoot, "libs/audio-video-client/src");
    mkdirSync(join(src, "extra"), { recursive: true });
    writeFileSync(join(src, "index.ts"), "export class MainClient {\n  public open(): void {}\n}\n");
    writeFileSync(join(src, "operations.ts"), "export class OperationClient {\n  public submit(): void {}\n}\n");
    writeFileSync(join(src, "extra", "derived.ts"), "export class DerivedClient {\n  public inspect(): void {}\n}\n");

    const discovered = discoverSdkSourceFiles(temporaryRoot);
    assert.deepEqual(Object.keys(discovered), [
      "libs/audio-video-client/src/extra/derived.ts",
      "libs/audio-video-client/src/index.ts",
      "libs/audio-video-client/src/operations.ts",
    ]);
    const registry = "  - id: media.sdk.derived.inspect\n    method: inspect\n    visibility: public\n    source: libs/audio-video-client/src/extra/derived.ts\n    declaringClass: DerivedClient\n";
    assert.deepEqual(parseSdkRegistryMethods(registry, discovered), [{
      id: "media.sdk.derived.inspect",
      method: "inspect",
      source: "libs/audio-video-client/src/extra/derived.ts",
      declaringClass: "DerivedClient",
    }]);
  } finally {
    rmSync(temporaryRoot, { recursive: true, force: true });
  }
});

test("typed UI action dispositions reconcile current and historical action identity snapshots", () => {
  const actionRegistry = readFileSync(".product-experience/pdp-3-product-experience/action-registry.yaml", "utf8");
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const sourceIds = [
    ...[...actionRegistry.matchAll(/^- id: (media\.action\.[^\n]+)/gmu)].map((m) => m[1]),
    ...[...(actionRegistry.split(/^ownerDefinedActions:\s*$/mu)[1] ?? "").matchAll(/^\s{2}- id: (media\.action\.[^\n]+)/gmu)].map((m) => m[1]),
  ];
  assert.equal(sourceIds.length, 153, "the current action registry and owner-defined actions establish the live denominator");
  const ui = parity.split("\ntypedUiActionDispositions:\n")[1];
  assert.ok(ui, "typed UI action disposition section is present");
  assert.match(ui, /^  denominator: 153$/mu);
  assert.match(ui, /^    denominator: 146$/mu);
  const entriesText = ui.split("\n  entries:\n")[1].split(/\n(?=[a-zA-Z][\w-]*:)/u)[0];
  const entries = entriesText.trimEnd().split(/(?=^    - identity: )/mu).map((text) => {
    const [, identity, body] = text.match(/^    - identity: (media\.action\.[^\n]+)\n([\s\S]*)$/u) ?? [];
    return [text, identity, body];
  });
  const typedIds = entries.map((entry) => entry[1]);
  assert.equal(typedIds.length, 153);
  assert.equal(new Set(typedIds).size, 153, "current typed identities are unique");
  assert.deepEqual([...typedIds].sort(), [...sourceIds].sort());

  const allowed = new Set([
    "DOMAIN_COMMAND", "DOMAIN_QUERY", "CLIENT_ONLY", "NAVIGATION_OR_PRESENTATION",
    "TRANSPORT_ONLY", "PROVIDER_ADMIN", "EVENT_NOTIFICATION", "INTERNAL_ONLY", "NOT_ADMITTED",
  ]);
  const counts = {};
  for (const [, identity, body] of entries) {
    const type = body.match(/^      type: ([A-Z_]+)$/mu)?.[1];
    assert.ok(allowed.has(type), `${identity} has an approved typed disposition`);
    counts[type] = (counts[type] ?? 0) + 1;
    const operationRef = body.match(/^      operationRef: (media\.operation(?:-slice)?\.[^\n]+)$/mu)?.[1];
    const ownerOperationIntentRef = body.match(/^      ownerOperationIntentRef: (media\.operation(?:-slice)?\.[^\n]+)$/mu)?.[1];
    if (type === "DOMAIN_COMMAND") {
      const ownerDefinedExactOperationRef = body.match(/^      ownerDefinedExactOperationRef: (media\.operation(?:-slice)?\.[^\n]+)$/mu)?.[1];
      assert.ok(operationRef || ownerOperationIntentRef || ownerDefinedExactOperationRef, `${identity} command has an exact PDP-1 operation intent`);
      if (ownerDefinedExactOperationRef) {
        assert.equal(identity, "media.action.confirm-selected-fallback");
        assert.equal(ownerDefinedExactOperationRef, "media.operation.fallback-selection.confirm.v1");
      }
    }
    if (operationRef) {
      const operationBlock = operationRef.startsWith("media.operation.capability.")
        ? (operations.includes(`${identity}: ${operationRef}`) ? `${identity}: ${operationRef}` : undefined)
        : operations.match(new RegExp(`- id: ${operationRef}\\n([\\s\\S]*?)(?=\\n  - id: media\\.operation\\.|\\nchannelFamilies:)`))?.[1];
      assert.ok(operationBlock, `${identity} references an existing PDP-1 operation`);
      assert.match(operationBlock, new RegExp(identity.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")));
    }
    assert.match(body, /sourceRecord: \.product-experience\/pdp-3-product-experience\/action-registry\.yaml#(?:actions|ownerDefinedActions)\[media\.action\./u);
    for (const field of ["label", "preconditions", "effect", "reversible", "finality"]) assert.match(body, new RegExp(`    - ${field}\\n`, "u"));
  }
  assert.deepEqual(counts, {
    CLIENT_ONLY: 48, DOMAIN_COMMAND: 15, DOMAIN_QUERY: 50,
    NOT_ADMITTED: 29, NAVIGATION_OR_PRESENTATION: 11,
  });
  for (const [actionId, operationId] of [
    ["media.action.request-transcription", "media.operation.transcription-submission"],
    ["media.action.review-transcript", "media.operation.transcript-version-read"],
    ["media.action.correct-caption", "media.operation.caption-draft-write"],
    ["media.action.align-caption-timing", "media.operation.caption-draft-write"],
    ["media.action.save-caption-version", "media.operation.caption-version-write"],
    ["media.action.compare-caption-versions", "media.operation.caption-version-read"],
  ]) {
    const entry = entries.find(([, identity]) => identity === actionId)?.[2];
    assert.match(entry, new RegExp(`^      operationRef: ${operationId}$`, "mu"));
  }
  const reconnectEntry = entries.find(([, identity]) => identity === "media.action.request-live-session-reconnect")?.[2];
  assert.match(reconnectEntry, /^      ownerOperationIntentRef: media\.operation\.capability\.media-stream-session-reconnect$/mu);
  assert.match(reconnectEntry, /operationAssociationStatus: owner-defined-operation-intent-only; not part of\s+PXD-029 accepted set/u);
  assert.match(reconnectEntry, /^      runtimeAdmission: NOT_ADMITTED$/mu);
  const openStreamEntry = entries.find(([, identity]) => identity === "media.action.open-stream")?.[2];
  assert.match(openStreamEntry, /^      ownerOperationIntentRef: media\.operation\.capability\.media-stream-session-open$/mu);
  assert.match(openStreamEntry, /^      decisionRef: \.product-experience\/decision-log\.md#PXD-260$/mu);
  assert.match(openStreamEntry, /^      runtimeAdmission: NOT_ADMITTED$/mu);
});

test("the two UI action binding views reconcile exact PDP-1 refs and preserve every other action unresolved", () => {
  const actionRegistry = readFileSync(".product-experience/pdp-3-product-experience/action-registry.yaml", "utf8");
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const sourceIds = [
    ...[...actionRegistry.matchAll(/^- id: (media\.action\.[^\n]+)/gmu)].map((match) => match[1]),
    ...[...(actionRegistry.split(/^ownerDefinedActions:\s*$/mu)[1] ?? "").matchAll(/^\s{2}- id: (media\.action\.[^\n]+)/gmu)].map((match) => match[1]),
  ];
  const sourceSection = parity.match(/- surface: UI action registry\n([\s\S]*?)\n  - surface: HTTP/u)?.[1];
  assert.ok(sourceSection, "source-denominator UI action section is present");
  const sourceDenominatorSection = operations.match(/uiProductActions:\n([\s\S]*?)\n  httpOperations:/u)?.[1];
  assert.ok(sourceDenominatorSection, "PDP-1 source denominator and exact refs are present");
  assert.match(sourceDenominatorSection, /^    count: 151$/mu, "PDP-1 denominator covers the current root action registry");
  const typedSection = parity.match(/\ntypedUiActionDispositions:\n([\s\S]*?)(?=\n[a-zA-Z][\w-]*:)/u)?.[1];
  assert.ok(typedSection, "typed UI action section ends at the next top-level artifact section");
  assert.ok(typedSection, "typed UI action section is present");

  const parseCounts = (section) => {
    const matches = [...section.matchAll(/operationBindingCounts:\s*\{([^}]+)\}|operationBindingCounts:\s*\n([\s\S]*?)(?=\n\s+dispositionCounts:)/gu)];
    const last = matches.at(-1);
    const match = last?.[1] ?? last?.[2];
    assert.ok(match, "operation binding counts are explicit");
    return Object.fromEntries([...match.matchAll(/(mappedProposal|ownerDefinedIntentOnly|ambiguous|unresolved):\s*(\d+)/gu)]
      .map(([, key, value]) => [key, Number(value)]));
  };
  const sourceCounts = parseCounts(sourceSection);
  const typedCounts = parseCounts(typedSection);
  assert.deepEqual(sourceCounts, { mappedProposal: 18, ownerDefinedIntentOnly: 2, ambiguous: 0, unresolved: 133 });
  assert.deepEqual(typedCounts, sourceCounts, "both views of the UI action denominator agree");
  assert.match(sourceSection, /^\s+denominator: 153$/mu, "the interface parity snapshot covers current actions and owner-defined action intent");
  assert.match(typedSection, /^  denominator: 153$/mu, "the typed parity snapshot covers current actions and owner-defined action intent");
  assert.match(sourceSection, /historicalSnapshot:\n\s+denominator: 146/u);
  assert.match(typedSection, /historicalSnapshot:\n\s+denominator: 146/u);

  const explicitOperationIds = new Map([...sourceDenominatorSection.matchAll(/^      (media\.action\.[^\n:]+): (media\.operation(?:-slice)?\.[^\n]+)$/gmu)]
    .map((match) => [match[1], match[2]]));
  const typedEntries = typedSection.trimEnd().split(/(?=^    - identity: )/mu).flatMap((body) => {
    const identity = body.match(/^    - identity: ([^\n]+)/mu)?.[1];
    if (!identity) return [];
    const operationRef = body.match(/^      operationRef: (media\.operation(?:-slice)?\.[^\n]+)$/mu)?.[1];
    const type = body.match(/^      type: ([A-Z_]+)$/mu)?.[1];
    return [{ identity, operationRef, type, body }];
  });
  const typedRefs = new Map(typedEntries.filter((entry) => entry.operationRef).map(({ identity, operationRef }) => [identity, operationRef]));
  assert.deepEqual([...typedRefs].sort(), [...explicitOperationIds].sort(), "typed refs match only exact source-denominator mappings");
  assert.equal(typedRefs.size, 18);
  assert.equal(explicitOperationIds.size, 18);
  assert.match(sourceDenominatorSection, /^    ambiguousOperationCandidates: \[\]$/mu);
  const ownerAssociations = sourceSection.match(/ownerApprovedActionIntentAssociations:\n([\s\S]*?)(?=\n    ambiguous:)/u)?.[1] ?? "";
  const ownerAssociationIds = [...ownerAssociations.matchAll(/media\.action\.[a-z0-9.-]+/gu)].filter((match) => match[0] !== "media.action").map((match) => match[0]);
  const expectedOwnerAssociations = [
    "media.action.request-transcription", "media.action.review-transcript", "media.action.correct-caption",
    "media.action.align-caption-timing", "media.action.save-caption-version", "media.action.compare-caption-versions",
  ];
  assert.deepEqual([...new Set(ownerAssociationIds)].sort(), [...expectedOwnerAssociations].sort());
  assert.match(parity, /^  accepted: 0$/mu, "cross-interface accepted binding count remains zero");
  assert.match(ownerAssociations, /semantic-intent-association-only/u);
  for (const identity of expectedOwnerAssociations) {
    const entry = typedEntries.find((candidate) => candidate.identity === identity);
    assert.equal(entry?.operationRef, explicitOperationIds.get(identity));
    assert.match(entry?.body ?? "", /operationAssociationStatus: owner-approved-semantic-intent-only; PXD-029/u);
  }

  const sourceDispositionText = [...sourceSection.matchAll(/dispositionCounts:\s*\{([^}]+)\}/gu)].at(-1)?.[1] ?? "";
  const sourceDispositionCounts = Object.fromEntries([...sourceDispositionText.matchAll(/([A-Z_]+):\s*(\d+)/gu)]
    .map((match) => [match[1], Number(match[2])]));
  const typedDispositionCounts = typedEntries.reduce((counts, entry) => {
    counts[entry.type] = (counts[entry.type] ?? 0) + 1;
    return counts;
  }, {});
  assert.deepEqual(typedDispositionCounts, sourceDispositionCounts, "both views of current action dispositions agree");

  const unresolvedText = sourceDenominatorSection.split("    unresolvedActionIds:\n")[1] ?? "";
  const unresolvedIds = [...unresolvedText.matchAll(/^      - (media\.action\.[^\n]+)$/gmu)].map(([, id]) => id);
  const expectedUnresolved = sourceIds.filter((identity) => !explicitOperationIds.has(identity)
    && identity !== "media.action.request-live-session-reconnect"
    && identity !== "media.action.open-stream");
  assert.equal(unresolvedIds.length, 133);
  assert.equal(new Set(unresolvedIds).size, 133);
  assert.deepEqual([...unresolvedIds].sort(), [...expectedUnresolved].sort(), "all identities without exact refs remain unresolved");
  assert.deepEqual(typedEntries.filter((entry) => !entry.operationRef && !entry.body.includes("ownerOperationIntentRef:")).map((entry) => entry.identity).sort(), [...expectedUnresolved].sort());
  const reconnect = typedEntries.find((entry) => entry.identity === "media.action.request-live-session-reconnect");
  assert.equal(reconnect?.type, "DOMAIN_COMMAND");
  assert.match(reconnect?.body ?? "", /^      ownerOperationIntentRef: media\.operation\.capability\.media-stream-session-reconnect$/mu);
  assert.match(reconnect?.body ?? "", /not part of\s+PXD-029 accepted set/u);

  const fallbackAction = actionRegistry.match(/^- id: media\.action\.confirm-selected-fallback\n([\s\S]*?)(?=^- id: media\.action\.|^ownerDefinedActions:)/mu)?.[1] ?? "";
  assert.match(fallbackAction, /exactOperationRefs: \[media\.operation\.fallback-selection\.confirm\.v1\]/u);
  assert.match(fallbackAction, /operationRef: media\.operation\.fallback-selection\.confirm\.v1/u);
  assert.match(fallbackAction, /sourceRef: \.product-experience\/pdp-1-domain-data\/operations\.yaml#ownerDefinedOperationContracts\/records\/@id=media\.operation\.fallback-selection\.confirm\.v1/u);
  const fallbackOperation = operations.match(/^    - id: media\.operation\.fallback-selection\.confirm\.v1\n([\s\S]*?)(?=^    - id: media\.operation\.|^  [a-zA-Z])/mu)?.[1] ?? "";
  assert.ok(fallbackOperation, "the exact fallback confirmation operation is present in current PDP-1 sources");
  assert.match(fallbackOperation, /operationKind: COMMAND/u);
  assert.match(fallbackOperation, /scopeStatus: OWNER_DEFINED_SELECTION_DEFINITION_ONLY/u);
  assert.match(fallbackOperation, /no fallback execution/u);

  const individualOperationContracts = operations.match(/^individualOperationContracts:\n([\s\S]*?)(?=^[A-Za-z][\w-]*:)/mu)?.[1] ?? "";
  const ownerDefinedOperationContracts = operations.match(/^ownerDefinedOperationContracts:\n([\s\S]*?)(?=^[A-Za-z][\w-]*:)/mu)?.[1] ?? "";
  const capabilityOperationContracts = operations.split(/^capabilityOperationContracts:\n/mu)[1] ?? "";
  const ownerDefinedJourneyOperationBindings = operations.match(/^ownerDefinedJourneyOperationBindings:\n([\s\S]*?)(?=^[A-Za-z][\w-]*:)/mu)?.[1] ?? "";
  for (const [identity, operationRef] of typedRefs) {
    if (operationRef === "media.operation.capability.media-project-restore") {
      const capabilityOperation = capabilityOperationContracts.match(new RegExp(`^    - id: ${operationRef}\\n([\\s\\S]*?)(?=^    - id: media\\.operation\\.capability\\.|^  [A-Za-z])`, "mu"))?.[1];
      const restoreBinding = ownerDefinedJourneyOperationBindings.match(/^    - id: media\.pdp1\.journey-operation-binding\.compose-and-render-reviewed-media\.index-6\n([\s\S]*?)(?=^    - id: |^  [A-Za-z])/mu)?.[1];
      assert.ok(capabilityOperation, `${identity} points to a current PDP-1 capability operation`);
      assert.equal(explicitOperationIds.get(identity), operationRef,
        "restore remains bound through its exact PDP-1 source-denominator operation path");
      assert.match(restoreBinding ?? "", /actionRef: media\.action\.restore-observed-project-revision\n/u);
      assert.match(restoreBinding ?? "", /operationDefinitionRef: \.product-experience\/pdp-1-domain-data\/operations\.yaml#capabilityOperationContracts\/records\/@id=media\.operation\.capability\.media-project-restore/u);
      continue;
    }
    const operationBlock = operations.match(new RegExp(`^  - id: ${operationRef}\\n([\\s\\S]*?)(?=^  - id: media\\.operation\\.|^channelFamilies:)`, "mu"))?.[1]
      ?? (operationRef.startsWith("media.operation-slice.")
        ? individualOperationContracts.match(new RegExp(`^    - id: ${operationRef}\\n([\\s\\S]*?)(?=^    - id: |^  [A-Za-z])`, "mu"))?.[1]
          ?? ownerDefinedOperationContracts.match(new RegExp(`^    - id: ${operationRef}\\n([\\s\\S]*?)(?=^    - id: |^  [A-Za-z])`, "mu"))?.[1]
        : undefined);
    assert.ok(operationBlock, `${identity} points to a current PDP-1 operation`);
    assert.match(operationBlock, new RegExp(identity.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")), `${identity} is present in that operation's actionRefs`);
  }
});

test("reports an unparsed HTTP method instead of silently passing the route", () => {
  const result = analyzeContractParity(validStructuralInput({
    sdkCalls: [{ source: "sdk-client", path: "/api/v1/jobs" }],
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("HTTP method unparsed/ambiguous") && gap.includes("/api/v1/jobs")));
});

test("compares protobuf RPC identities with the gRPC registry", () => {
  const result = analyzeContractParity(validStructuralInput({
    grpcRegistry: `    service: STTService\n    method: Transcribe\n`,
    protoFiles: [`service STTService {\n  rpc Transcribe (Request) returns (Response);\n  rpc StreamTranscribe (Request) returns (Response);\n}`],
  }));
  assert.ok(result.gaps.some((gap) => gap.includes("protobuf RPC missing from gRPC registry: STTService.StreamTranscribe")));
});

test("semantic candidates never contradict the HTTP and gRPC typed role dispositions", () => {
  const parity = readFileSync(".product-experience/interface-parity/operation-parity.yaml", "utf8");
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const httpSurface = parity.match(/- surface: HTTP\n([\s\S]*?)(?=\n  - surface: gRPC)/u)?.[1];
  const grpcSurface = parity.match(/- surface: gRPC\n([\s\S]*?)(?=\n  - surface: CLI fixture commands)/u)?.[1];
  const typed = parity.match(/typedInterfaceIdentityDispositions:\n([\s\S]*?)(?=\ncompatibilityRouteFindings:)/u)?.[1];
  const typedHttp = typed?.match(/^  http:\n([\s\S]*?)(?=^  grpc:)/mu)?.[1];
  const typedGrpc = typed?.match(/^  grpc:\n([\s\S]*?)(?=^  cliFixture:)/mu)?.[1];
  assert.ok(httpSurface && grpcSurface && typedHttp && typedGrpc, "HTTP/gRPC source and typed role sections exist");

  const inlineList = (text, field) => {
    const body = text.match(new RegExp(`^    ${field}:\\s*\\[([^\\]]*)\\]`, "mu"))?.[1] ?? "";
    return body.split(",").map((value) => value.trim()).filter(Boolean);
  };
  const candidateIds = (surface) => {
    const candidateBlock = surface.match(/proposedSemanticCandidates:\n([\s\S]*?)(?=\n    unresolved:|\n    dispositionCounts:)/u)?.[1] ?? "";
    return [...candidateBlock.matchAll(/\[([^\]]*)\]/gu)].flatMap((match) => match[1].split(",").map((id) => id.trim()));
  };
  const httpRoleOnly = inlineList(typedHttp, "transportOnly");
  const httpReadinessReadModel = inlineList(typedHttp, "readinessReadModel");
  const sourceTransportOnlyBlock = httpSurface.match(/sourceBackedNonOperationDispositions:\n      TRANSPORT_ONLY:\n([\s\S]*?)(?=\n    dispositionCounts:)/u)?.[1] ?? "";
  const sourceTransportOnly = [...sourceTransportOnlyBlock.matchAll(/^        - ([^\n]+)$/gmu)]
    .map(([, id]) => id).filter((id) => id !== "getMediaProviders");
  const httpUnresolved = inlineList(httpSurface, "unresolved");
  assert.deepEqual(httpRoleOnly.sort(), sourceTransportOnly.sort(), "typed HTTP transport roles reconcile to exact source dispositions");
  const sourceReadinessReadModelBlock = httpSurface.match(/sourceBackedNonOperationDispositions:\n[\s\S]*?      READINESS_READ_MODEL:\n([\s\S]*?)(?=\n    dispositionCounts:)/u)?.[1] ?? "";
  const sourceReadinessReadModel = [...sourceReadinessReadModelBlock.matchAll(/^        - ([^\n]+)$/gmu)].map(([, id]) => id);
  assert.deepEqual(httpReadinessReadModel, sourceReadinessReadModel, "typed provider-readiness read model reconciles to its exact source disposition");
  assert.deepEqual(httpReadinessReadModel, ["getMediaProviders"]);
  assert.deepEqual(httpUnresolved, [],
    "source-bound v2 job operations are represented by their P1/P3 bindings");
  assert.equal(httpRoleOnly.some((identity) => candidateIds(httpSurface).includes(identity)), false,
    "transport-only HTTP identities cannot be proposed as domain operations");
  assert.match(httpSurface, /dispositionCounts:\s*\{\s*mappedProposal: 16,\s*boundedDefinition: 8,\s*transportOnly: 9,\s*readinessReadModel: 1,\s*sourceBoundNotAdmitted: 4,\s*unresolved: 0\s*\}/u);

  const grpcRoleOnly = [
    ...inlineList(typedGrpc, "transportOnly"),
    ...inlineList(typedGrpc, "providerAdmin"),
    ...inlineList(typedGrpc, "legacyProviderProfileAdmin"),
    ...inlineList(typedGrpc, "unimplementedEndpoint"),
  ];
  const grpcOwnerAdapterRequired = inlineList(typedGrpc, "ownerAdapterRequired");
  const sourceGrpcNonOperationBlock = grpcSurface.match(/sourceBackedNonOperationDispositions:\n([\s\S]*?)(?=\n    dispositionCounts:)/u)?.[1] ?? "";
  const sourceGrpcNonOperation = [...sourceGrpcNonOperationBlock.matchAll(/^        - ([^\n]+)$/gmu)].map(([, id]) => id);
  assert.deepEqual(grpcRoleOnly.sort(), sourceGrpcNonOperation.sort(), "typed gRPC transport/admin roles reconcile to exact source dispositions");
  const grpcCandidateIds = candidateIds(grpcSurface);
  const grpcUnresolvedRoleIds = [...grpcSurface.match(/    unresolved:\n([\s\S]*?)(?=\n    sourceBackedNonOperationDispositions:)/u)?.[1]?.matchAll(/^      (\w+): \[([^\]]*)\]$/gmu) ?? []]
    .flatMap(([, service, methods]) => methods.split(",").filter((method) => method.trim()).map((method) => `${service}.${method.trim()}`));
  assert.deepEqual(grpcOwnerAdapterRequired.sort(), ["STTService.AdaptModel", "STTService.CreateProfile", "STTService.GetProfile", "STTService.UpdateProfile"]);
  assert.deepEqual(inlineList(typedGrpc, "legacyProviderProfileAdmin").sort(), [
    "TTSService.CreateProfile", "TTSService.GetProfile", "TTSService.UpdateProfile",
  ]);
  assert.deepEqual(inlineList(typedGrpc, "unimplementedEndpoint"), ["TTSService.SubmitFeedback"]);
  assert.deepEqual(grpcUnresolvedRoleIds, ["VisionService.ResolveSourceFrame"],
    "the new source-frame read remains unresolved until its owner defines the operation/query identity");
  assert.equal(grpcRoleOnly.some((identity) => grpcCandidateIds.includes(identity)), false,
    "transport-only/provider-admin gRPC identities cannot be proposed as domain operations");
  assert.match(grpcSurface, /dispositionCounts:\s*\{\s*mappedProposal: 18,\s*transportOnly: 8,\s*providerAdmin: 10,\s*legacyProviderProfileAdmin: 3,\s*unimplementedEndpoint: 1,\s*ownerAdapterRequired: 4,\s*unresolved: 1\s*\}/u);

  const grpcSource = operations.match(/^  grpcRpcs:\n([\s\S]*?)(?=^  cliSimulationCommands:)/mu)?.[1];
  assert.ok(grpcSource, "PDP-1 gRPC source observation section exists");
  const memberProposals = grpcSource.match(/^    explicitMemberOperationIds:\n([\s\S]*?)(?=^    unresolvedIdentitiesByService:)/mu)?.[1] ?? "";
  for (const identity of grpcRoleOnly) {
    assert.doesNotMatch(memberProposals, new RegExp(`^      ${identity.replace(".", "\\.")}:`, "mu"),
      `${identity} must not carry a proposed logical-operation binding`);
  }
});

// Source-level owner status cannot substitute for per-operation semantics.
test("changing global operation scope to accepted cannot bypass exact record review", () => {
  const result = analyzeContractParity(validStructuralInput({
    pdp1Operations: 'scopeStatus: accepted\nbindingStatus: accepted\noperations:\n  - id: media.operation.fake\n    scopeStatus: accepted\n',
  }));
  assert.equal(result.semanticStatus, 'UNRESOLVED');
  assert.equal(result.operationAcceptance.complete, false);
  assert.ok(result.gaps.some(gap => gap.startsWith('semantic binding unresolved:')));
});
test("retired legacy routes remain in historical finding census only while source proves no dispatch", () => {
  const source = readFileSync('libs/audio-video-client/src/operations.ts', 'utf8');
  const input = validStructuralInput({sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source}});
  const result = analyzeContractParity(input);
  assert.equal(result.retiredFindings.length, 14);
  assert.equal(result.historicalFindingCount, result.historicalObservedFindingCount + 14);
  const unsafe = {...input, sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source.replace('throw new MediaOperationNotAdmittedError("media.operation.retry");', 'return this.request("POST", "/retry");')}};
  assert.equal(analyzeContractParity(unsafe).retiredFindings.some(row => row.path.endsWith(':retry')), false);
  assert.equal(analyzeContractParity(unsafe).retiredFindings.length, 13);
  const unsafeMultimodal = {...input, sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source.replace('throw new MediaOperationNotAdmittedError("media.sdk.analyzeMultimodal");', 'return this.submit("/api/v1/media/multimodal-analyses", request, MediaArtifactSchema, request.idempotencyKey, signal);')}};
  assert.equal(analyzeContractParity(unsafeMultimodal).retiredFindings.some(row => row.path.endsWith('multimodal-analyses')), false,
    "a re-introduced multimodal dispatch loses the retired-route classification");
  const unsafeTranscription = {...input, sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source.replace('throw new MediaOperationNotAdmittedError("media.sdk.transcribe");', 'return this.request("POST", "/api/v1/media/transcriptions", request);')}};
  assert.equal(analyzeContractParity(unsafeTranscription).retiredFindings.some(row => row.path === '/api/v1/media/transcriptions'), false,
    "a re-introduced legacy transcription dispatch loses the retired-route classification");
  const legacyArtifact = {...input, sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source.replace('`/api/v1/artifacts/${', '`/api/v1/media/artifacts/${')}};
  assert.equal(analyzeContractParity(legacyArtifact).retiredFindings.some(row => row.path.includes('/artifacts/')), false);
  assert.equal(analyzeContractParity(legacyArtifact).retiredFindings.length, 13);
  const legacyUpload = {...input, sdkSourceFiles: {'libs/audio-video-client/src/operations.ts': source.replaceAll('/api/v1/artifacts/uploads', '/api/v1/media/uploads')}};
  assert.equal(analyzeContractParity(legacyUpload).retiredFindings.length, 11);
});

test("live source finding census retires fail-closed legacy SDK routes", () => {
  const result = analyzeContractParity(collectLiveInput());
  // Source-compatible unsupported SDK methods fail before dispatch. Their
  // original route observations remain in the historical census only.
  assert.equal(result.historicalObservedFindingCount, 38);
  assert.equal(result.observedFindingCount, 38);
  assert.equal(result.reconciledFindings.length, 37);
  assert.equal(result.gaps.length, 1);
  assert.match(result.gaps[0], /^semantic binding unresolved: PDP-1 operations remain proposal-only;/u,
    "the source census is clean while the actual proposal-only operation gap remains visible");
  assert.equal(result.historicalFindingCount, 52);
  assert.equal(result.historicalDispositionedCount, 51);
  assert.equal(result.historicalUnresolvedCount, 1);
  assert.equal(result.typedContractGaps.length, 0);
  assert.equal(result.retiredFindings.length, 14);
  assert.ok(result.retiredFindings.some((row) => row.path === "/api/v1/media/multimodal-analyses"
    && row.disposition === "RETIRED_NOT_ADMITTED_BEFORE_DISPATCH"),
    "the multimodal route is counted as retired, source-proven non-dispatching");
  assert.ok(result.retiredFindings.some((row) => row.path === "/api/v1/media/transcriptions"
    && row.disposition === "RETIRED_NOT_ADMITTED_BEFORE_DISPATCH"),
    "the legacy transcription route is counted as retired, source-proven non-dispatching");
  assert.doesNotMatch(result.gaps.join("\n"), /Agent Tool structural inventory found 4 tools/u);
  assert.equal(result.operationAcceptance.complete, false);
  assert.deepEqual(result.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
});

test("definition-only mode keeps unresolved operation semantics visible when the current review is outdated", () => {
  const result = analyzeContractParity(collectLiveInput(), { mode: "definition-only" });
  assert.equal(result.mode, "definition-only");
  assert.equal(result.passed, false, "the unresolved operation semantics remain an active gate");
  assert.equal(result.operationAcceptance.recordCount, 14);
  assert.deepEqual(result.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.equal(result.gaps.filter((gap) => gap.startsWith("semantic binding unresolved:")).length, 1);
  assert.equal(result.gaps.some((gap) => gap.startsWith("semantic binding review stale:")), false,
    "an incomplete semantic inventory is not reported as a stale completed review");
  assert.deepEqual(result.deferredFindings.map(({ id, status }) => [id, status]), [
    ["agent-tool-runtime-and-shared-admission", "DEFERRED_NOT_REQUIRED_FOR_DEVELOPMENT_COMPLETION"],
  ]);
  assert.equal(result.semanticStatus, "UNRESOLVED", "definition-only mode does not promote incomplete operation semantics");
  assert.equal(result.historicalUnresolvedCount, 2, "the operation gap and deferred Agent Tool admission remain explicit");
  assert.equal(result.observedFindingCount, 38);
});

test("operation semantic denominator excludes owner rules and requires detailed exact coverage for each family summary", () => {
  const operations = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
  const result = canonicalOperationAcceptance(operations);
  assert.equal(result.recordCount, 14, "only the logical operations collection belongs in this denominator");
  assert.deepEqual(result.unresolvedIds, ["media.operation.job-lifecycle"],
    "the job-lifecycle operation stays unresolved until its exact semantics and action coverage are complete");

  const semanticallyCompleteProposal = `operations:\n  - id: media.operation.example\n    operationKind: COMMAND\n    actionRefs: [media.action.example]\n    consumerActor: media-user\n    authority: media-owner\n    context: exact-tenant-context\n    preconditions: current-authorization-required\n    inputSemantics: exact-typed-request\n    effect: bounded-domain-effect\n    transition: exact-state-transition\n    events: exact-domain-event\n    risk: bounded-content-risk\n    reversibility: irreversible-effect-explicit\n    commitFinality: durable-receipt-only\n    downstreamEffects: explicit-no-inference\n    failure: typed-definitive-failure\n    partialSuccess: explicitly-disallowed\n    unknownOutcome: preserve-unknown-and-reconcile\n    retry: no-blind-replay\n    idempotency: exact-request-identity\n    recovery: inspect-exact-resource\n    scopeStatus: proposal-only; runtime-NOT_ADMITTED\nindividualOperationContracts:\n  records:\n    - id: media.operation-slice.example\n      sourceOperation: executeExample\n      sourceRef: exact-source-reference\n      requestIdentity: canonical-request-identity\n      stateBinding: exact-state-projection\n      outcomes: definitive-outcomes\n      authority: media-owner\n      preconditions: current-authorization-required\n      finality: durable-receipt-only\n      negativeCases: fail-closed-cases\n      ownerWireSchema: exact-closed-schema\n      actionIntentRefs: [media.action.example]\n      operationKind: COMMAND\nownerDefinedOperationContracts:\n  records: []\nownerNormativeRuleRecords:\n  - id: media.operation.non-operation-rule.v1\n    status: unresolved-rule-body\n`;
  const complete = canonicalOperationAcceptance(semanticallyCompleteProposal);
  assert.equal(complete.recordCount, 1);
  assert.deepEqual(complete.unresolvedIds, [], "owner/runtime status and similarly prefixed rule IDs do not invalidate a complete, exactly covered operation");
});

test("definition-only mode still fails exact RPC/source identity, typed schema, and orphan disposition gaps", () => {
  const input = collectLiveInput();
  const missingRpc = analyzeContractParity({
    ...input,
    grpcRegistry: input.grpcRegistry.replace("    method: Transcribe", "    method: TranscribeRenamed"),
  }, { mode: "definition-only" });
  assert.equal(missingRpc.passed, false);
  assert.ok(missingRpc.gaps.some((gap) => gap.includes("protobuf RPC missing from gRPC registry: STTService.Transcribe")));

  const invalidTypedSchema = JSON.parse(input.typedContractBindings);
  invalidTypedSchema.bindings.push({ ...invalidTypedSchema.bindings[0], schema: "OrphanSchema", type: "Orphan" });
  const typeError = analyzeContractParity({ ...input, typedContractBindings: invalidTypedSchema }, { mode: "definition-only" });
  assert.equal(typeError.passed, false);
  assert.ok(typeError.gaps.some((gap) => gap.includes("duplicate type binding") || gap.includes("stale schema binding: OrphanSchema")));

  const orphan = analyzeContractParity({
    ...input,
    sdkOpenApiDispositions: [...(input.sdkOpenApiDispositions ?? []), {
      identity: "media.sdk.orphaned", disposition: "NOT_ADMITTED",
    }],
  }, { mode: "definition-only" });
  assert.equal(orphan.passed, false);
  assert.ok(orphan.gaps.some((gap) => gap.includes("stale SDK OpenAPI disposition has no current SDK identity: media.sdk.orphaned")));

  const staleOperationPin = analyzeContractParity({
    ...input,
    pdp1Operations: `${input.pdp1Operations}\n# source changed after current review`,
  }, { mode: "definition-only" });
  assert.equal(staleOperationPin.passed, false);
  assert.deepEqual(staleOperationPin.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.equal(staleOperationPin.gaps.some((gap) => gap.startsWith("semantic binding review stale:")), false,
    "a comment-only change does not turn an incomplete semantic inventory into a completed stale review");
  assert.equal(staleOperationPin.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false);

  const staleWirePin = analyzeContractParity({
    ...input,
    ownerActionWireContracts: `${input.ownerActionWireContracts}\n# wire source changed after current review`,
  }, { mode: "definition-only" });
  assert.equal(staleWirePin.passed, false);
  assert.deepEqual(staleWirePin.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.equal(staleWirePin.gaps.some((gap) => gap.startsWith("semantic binding review stale:")), false,
    "a comment-only change does not turn an incomplete semantic inventory into a completed stale review");
  assert.equal(staleWirePin.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false);

  const malformedOperations = input.pdp1Operations
    .replace("scopeStatus: proposal-only;", "scopeStatus: approved;")
    .replace(/    consumerActor:[^\n]*/, "    consumerActor: unresolved");
  const malformedReview = JSON.parse(input.operationCurrentSourceReview);
  malformedReview.currentSourceSha256 = createHash("sha256").update(malformedOperations).digest("hex");
  const malformedStatus = analyzeContractParity({
    ...input,
    pdp1Operations: malformedOperations,
    operationCurrentSourceReview: JSON.stringify(malformedReview),
  }, { mode: "definition-only" });
  assert.equal(malformedStatus.passed, false);
  assert.ok(malformedStatus.gaps.some((gap) => gap.startsWith("semantic binding unresolved:")));
  assert.equal(malformedStatus.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false);

  const wrongExecutionReferenceDecision = JSON.parse(input.operationCurrentSourceReview);
  wrongExecutionReferenceDecision.currentSemanticReconciliation.records
    .find(({ id }) => id === "media.operation-slice.inspect-provenance").decisionRef = ".product-experience/decision-log.md#PXD-146";
  const unreviewedExecutionReference = analyzeContractParity({
    ...input,
    operationCurrentSourceReview: JSON.stringify(wrongExecutionReferenceDecision),
  }, { mode: "definition-only" });
  assert.equal(unreviewedExecutionReference.passed, false);
  assert.deepEqual(unreviewedExecutionReference.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.ok(unreviewedExecutionReference.gaps.some((gap) => gap.startsWith("semantic binding unresolved:")));
  assert.equal(unreviewedExecutionReference.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false,
    "the proposal-only operation gap cannot be deferred without the exact reviewed PXD-152 decision");

  const wrongJobSubmitDecision = JSON.parse(input.operationCurrentSourceReview);
  wrongJobSubmitDecision.currentSemanticReconciliation.records
    .find(({ id }) => id === "media.operation.job.submit.v1").decisionRef = ".product-experience/decision-log.md#PXD-152";
  const unreviewedJobSubmitSchema = analyzeContractParity({
    ...input,
    operationCurrentSourceReview: JSON.stringify(wrongJobSubmitDecision),
  }, { mode: "definition-only" });
  assert.equal(unreviewedJobSubmitSchema.passed, false);
  assert.deepEqual(unreviewedJobSubmitSchema.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.ok(unreviewedJobSubmitSchema.gaps.some((gap) => gap.startsWith("semantic binding unresolved:")));
  assert.equal(unreviewedJobSubmitSchema.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false,
    "the exact job-submit wrapper/canonical-schema reconciliation requires PXD-157");

  const unreviewedRecoveryDecision = JSON.parse(input.operationCurrentSourceReview);
  unreviewedRecoveryDecision.currentSemanticReconciliation.records
    .find(({ id }) => id === "media.operation.stream-session.inspect-execution-recovery.v1").decisionRef = ".product-experience/decision-log.md#PXD-152";
  const unreviewedRecovery = analyzeContractParity({
    ...input,
    operationCurrentSourceReview: JSON.stringify(unreviewedRecoveryDecision),
  }, { mode: "definition-only" });
  assert.equal(unreviewedRecovery.passed, false);
  assert.deepEqual(unreviewedRecovery.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
  assert.ok(unreviewedRecovery.gaps.some((gap) => gap.startsWith("semantic binding unresolved:")));
  assert.equal(unreviewedRecovery.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false,
    "the J-29 recovery definition requires its exact PXD-160 reconciliation");

  for (const alterRecords of [
    (records) => { records[9] = { ...records[9], id: records[8].id, selector: records[8].selector }; },
    (records) => { records.splice(10, 1); records.push({ ...records[0] }); },
  ]) {
    const incompleteReview = JSON.parse(input.operationCurrentSourceReview);
    alterRecords(incompleteReview.currentSemanticReconciliation.records);
    const incompleteCoverage = analyzeContractParity({
      ...input,
      operationCurrentSourceReview: JSON.stringify(incompleteReview),
    }, { mode: "definition-only" });
    assert.equal(incompleteCoverage.passed, false);
    assert.deepEqual(incompleteCoverage.operationAcceptance.unresolvedIds, ["media.operation.job-lifecycle"]);
    assert.ok(incompleteCoverage.gaps.some((gap) => gap.startsWith("semantic binding unresolved:")));
    assert.equal(incompleteCoverage.deferredFindings.some(({ id }) => id === "pdp1-owner-acceptance-and-runtime-admission"), false,
      "duplicate or missing semantic reconciliation records cannot satisfy the source review gate");
  }

  for (const result of [missingRpc, typeError, orphan]) {
    assert.deepEqual(result.deferredFindings.map(({ id }) => id), [
      "agent-tool-runtime-and-shared-admission",
    ]);
  }
  for (const result of [staleOperationPin, staleWirePin]) {
    assert.deepEqual(result.deferredFindings.map(({ id }) => id), [
      "agent-tool-runtime-and-shared-admission",
    ], "the independent agent-tool deferment still applies when only the operations review pin is stale");
  }
  assert.deepEqual(malformedStatus.deferredFindings.map(({ id }) => id), [],
    "an approved scopeStatus with an unresolved record cannot be deferred");
});
