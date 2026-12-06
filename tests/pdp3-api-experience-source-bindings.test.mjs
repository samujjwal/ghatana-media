import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import test from "node:test";

const parse = createRequire(new URL("../../ghatana-tools/package.json", import.meta.url))("yaml").parse;
const p1 = ".product-experience/pdp-1-domain-data";
const p3 = ".product-experience/pdp-3-product-experience";
const [mapping, actionRegistry, ownerWire, operations, p3ApiRegistry, sdkRegistry, p2Conventions, devOpenApi, routeManifest, publicOpenApi, p1Events, p3EventRegistry, declarativeExperience] = await Promise.all([
  readFile(`${p3}/api-experience-mapping.yaml`, "utf8").then(parse),
  readFile(`${p3}/action-registry.yaml`, "utf8").then(parse),
  readFile(`${p1}/owner-action-wire-contracts.yaml`, "utf8").then(parse),
  readFile(`${p1}/operations.yaml`, "utf8").then(parse),
  readFile(`${p3}/api/api-registry.yaml`, "utf8").then(parse),
  readFile(`${p3}/sdk/operation-registry.yaml`, "utf8").then(parse),
  readFile(".product-experience/pdp-2-design-interface-system/api/conventions.yaml", "utf8").then(parse),
  readFile("contracts/openapi/media-dev.v1.yaml", "utf8").then(parse),
  readFile("config/route-manifest.json", "utf8").then(JSON.parse),
  readFile("contracts/openapi/media.yaml", "utf8").then(parse),
  readFile(`${p1}/events.yaml`, "utf8").then(parse),
  readFile(`${p3}/events/event-registry.yaml`, "utf8").then(parse),
  readFile(`${p3}/declarative-production-experience.yaml`, "utf8").then(parse),
]);

function collectIds(value, result = new Set()) {
  if (Array.isArray(value)) {
    for (const entry of value) collectIds(entry, result);
  } else if (value && typeof value === "object") {
    for (const key of ["id", "operationId"]) if (typeof value[key] === "string") result.add(value[key]);
    for (const entry of Object.values(value)) collectIds(entry, result);
  }
  return result;
}

const actionIds = new Set(actionRegistry.actions.map(({ id }) => id));
const ownerWireByAction = new Map(ownerWire.records.map((record) => [record.actionRef, record]));
const operationIds = collectIds(operations);

test("API experience mappings use exact action and operation identities and reuse available owner wire contracts", () => {
  assert.ok(mapping.mappings.length > 0);
  assert.equal(new Set(mapping.mappings.map(({ actionRef }) => actionRef)).size, mapping.mappings.length);
  for (const row of mapping.mappings) {
    const binding = row.sourceContractBindings;
    assert.ok(actionIds.has(row.actionRef), `${row.actionRef} exists in the action registry`);
    assert.equal(binding.actionDefinitionRef, `${p3}/action-registry.yaml#actions/@id=${row.actionRef}`);
    assert.deepEqual(binding.channels, row.channels, `${row.actionRef} channel bindings remain exact`);
    assert.equal(binding.runtimeAdmission, "NOT_ADMITTED", `${row.actionRef} must not imply runtime admission`);
    for (const field of ["request", "result", "errors", "authority", "finality", "retry", "transportBinding"]) {
      assert.equal(typeof binding[field], "string", `${row.actionRef} omits ${field}`);
      assert.ok(binding[field].length > 0);
    }

    const existingOwnerWire = ownerWireByAction.get(row.actionRef);
    if (existingOwnerWire) {
      assert.equal(binding.ownerWireDisposition, "OWNER_TYPED_WIRE_CONTRACT", `${row.actionRef} has a reusable typed wire record`);
      assert.equal(binding.ownerWireContractRef, `${p1}/owner-action-wire-contracts.yaml#records/@actionRef=${row.actionRef}`);
    } else {
      assert.equal(binding.ownerWireContractRef, null, `${row.actionRef} must not invent a wire record`);
      assert.match(binding.ownerWireDisposition, /^NO_OWNER_ACTION_WIRE_RECORD;/u);
    }

    if (binding.canonicalOperationRef === null) {
      assert.equal(binding.operationBinding, "NOT_DECLARED_FOR_ACTION", `${row.actionRef} null operation requires an explicit disposition`);
    } else {
      const operationId = binding.canonicalOperationRef.includes("#")
        ? binding.canonicalOperationRef.match(/@id=([^/]+)/u)?.[1]
        : binding.canonicalOperationRef;
      assert.ok(operationId && operationIds.has(operationId), `${row.actionRef} operation ${binding.canonicalOperationRef} exists in PDP-1`);
      assert.equal(binding.operationBinding, "EXACT_ACTION_SOURCE_REFERENCE");
    }
  }
});

test("PXD-260 binds the headless canonical stream API without changing the legacy inventory", async () => {
  const binding = p3ApiRegistry.ownerDefinedCanonicalBindings.bindings.find(({ id }) => id === "media.http.open-stream.v2");
  const action = actionRegistry.ownerDefinedActions.find(({ id }) => id === "media.action.open-stream");
  const adapterDoc = await readFile(
    ".product-experience/pdp-2-design-interface-system/api/http-canonical-adapters.yaml", "utf8",
  ).then(parse);
  const adapter = adapterDoc.records.find(({ id }) => id === "media.http.adapter.open-stream.v2");
  const legacy = p3ApiRegistry.operations.find(({ id }) => id === "media.http.openMediaStream");
  assert.ok(binding && action && adapter && legacy);
  assert.equal(binding.decisionRef, ".product-experience/decision-log.md#PXD-260");
  assert.equal(binding.actionRef, action.id);
  assert.equal(binding.operationRef, action.operationRef);
  assert.deepEqual([binding.method, binding.path], ["POST", "/api/v2/streams"]);
  assert.deepEqual(adapter.canonicalHttpOperation, {
    method: "POST", path: "/api/v2/streams", operationRef: binding.operationRef,
  });
  assert.equal(binding.requestDisposition, "CREATE_NEW only; RESUME_EXISTING remains NOT_ADMITTED under PXD-260");
  assert.match(binding.failClosed, /unknown.*rights.*consent.*rejects before effect/u);
  assert.match(binding.successBoundary, /committed CREATE_NEW OPEN session and its V016 intent/u);
  assert.match(binding.frameBoundary, /No frame is sent/u);
  assert.equal(binding.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(binding.productionRouteManifest, "NOT_ASSERTED");
  assert.equal(legacy.path, "/api/v1/streams");
  assert.equal(p3ApiRegistry.operations.length, 38);
});

test("PXD-232 keeps seven DEV_ONLY route operations one-to-one with their canonical SDK methods", () => {
  const api = p3ApiRegistry.developmentOnlyCatalog;
  const sdk = sdkRegistry.developmentOnlyMethods;
  const p2 = p2Conventions.ownerDefinedDevelopmentOnlyApiCandidate;
  assert.equal(api.authorityDecisionRef, ".product-experience/decision-log.md#PXD-232");
  assert.equal(sdk.authorityDecisionRef, api.authorityDecisionRef);
  assert.equal(api.operations.length, 7);
  assert.equal(sdk.methods.length, 7);
  assert.equal(p2.routeSdkBindings.length, 7);
  assert.equal(api.implementationStatus, "NOT_ASSERTED");
  assert.equal(sdk.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(api.productionRouteManifest, "excluded");
  assert.equal(api.productionOpenApi, "excluded");
  assert.equal(p3ApiRegistry.operations.length, 38, "the production API inventory includes 32 current OpenAPI identities, two PXD-293/PXD-294 routes, and four PXD-268 source-defined routes");

  const methodIdentity = (method, path) => `${method.toUpperCase()} ${path}`;
  assert.equal(new Set(api.operations.map(({ id }) => id)).size, 7, "candidate API identities are unique");
  assert.equal(new Set(api.operations.map(({ method, path }) => methodIdentity(method, path))).size, 7,
    "candidate route method/path pairs are unique");
  assert.equal(new Set(sdk.methods.map(({ apiOperationRef }) => apiOperationRef)).size, 7,
    "each candidate route maps to one distinct SDK method");

  for (const operation of api.operations) {
    assert.equal(p3ApiRegistry.operations.some(({ id }) => id === operation.id), false,
      `${operation.id} stays outside the production API inventory`);
    const sdkMethod = sdk.methods.find(({ apiOperationRef }) => apiOperationRef === operation.id);
    const p2Binding = p2.routeSdkBindings.find(({ apiOperationId }) => apiOperationId === operation.id);
    const openApiOperation = devOpenApi.paths[operation.path]?.[operation.method.toLowerCase()];
    assert.ok(sdkMethod, `${operation.id} has exactly one SDK method`);
    assert.ok(p2Binding, `${operation.id} has an owning PDP-2 binding`);
    assert.equal(sdkMethod.httpMethod, operation.method);
    assert.equal(sdkMethod.httpPath, operation.path);
    assert.equal(p2Binding.method, operation.method);
    assert.equal(p2Binding.path, operation.path);
    assert.deepEqual(
      openApiOperation["x-media-required-permissions"],
      p2Binding.routePermission,
      `${operation.id} OpenAPI permissions match the owner-defined PDP-2 route binding`,
    );
    assert.equal(openApiOperation.operationId, operation.operationId);
    assert.equal(openApiOperation["x-media-candidate-operation-id"], operation.id);
    assert.equal(openApiOperation["x-media-sdk-source"], `${sdkMethod.source}#${sdkMethod.declaringClass}.${sdkMethod.method}`);
    assert.ok(Array.isArray(openApiOperation["x-media-required-permissions"]));
    assert.ok(existsSync(sdkMethod.source), `${operation.id} SDK source exists`);
    assert.ok(existsSync(p2Binding.handlerSource), `${operation.id} handler source exists`);
    assert.ok(existsSync(sdkMethod.testSelector), `${operation.id} focused SDK test selector exists`);
    assert.ok(existsSync(p2Binding.hostIntegrationSelector.split("#")[0]), `${operation.id} host test selector exists`);
  }

  assert.equal(routeManifest.routes.some(({ path }) => path.startsWith("/dev/v1/")), false,
    "candidate development routes remain outside the production route manifest");
  assert.equal(Object.keys(publicOpenApi.paths).some((path) => path.startsWith("/dev/v1/")), false,
    "candidate development routes remain outside the production OpenAPI document");
});

test("J-15 simulation POST is a DEV_ONLY supporting route without canonical action equivalence", () => {
  const p2 = p2Conventions.ownerDefinedDevelopmentOnlyApiCandidate;
  const route = p2.excludedSupportingRoutes.find(({ path }) => path === "/dev/v1/simulations");
  assert.ok(route, "simulation creation remains outside PXD-232's seven operations");
  const binding = route.ownerDefinedConsumerBindings.find(({ id }) =>
    id === "media.dev.http-support.j15-hosted-simulation-run.v1");
  assert.ok(binding, "PXD-273 binds the DEV_ONLY run to the PXD-244 scenario");
  assert.equal(binding.decisionRef, ".product-experience/decision-log.md#PXD-273");
  assert.equal(binding.journeyRef, "J-15");
  assert.equal(binding.method, "POST");
  assert.equal(binding.path, "/dev/v1/simulations");
  assert.deepEqual(binding.request.requiredFields, ["requestId", "scenario"]);
  assert.equal(binding.request.scenario.schema, "media.dev.simulation-scenario.v1");
  assert.equal(binding.request.scenario.exactExampleRef, ".product-experience/decision-log.md#PXD-244");
  assert.deepEqual(binding.response.outcomeValues, ["COMPLETED", "ABSTAINED"]);
  assert.equal(binding.response.firstRunStatus, 201);
  assert.equal(binding.response.exactReplayStatus, 200);
  assert.equal(binding.canonicalOperationRef, null);
  assert.match(binding.canonicalOperationEquivalence, /^NOT_ESTABLISHED;/u);
  assert.equal(binding.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(binding.journeyAcceptance, "OPEN");
  assert.equal(p2.routeSdkBindings.length, 7, "supporting simulation POST does not change PXD-232's denominator");

  const scenario = declarativeExperience.sourceBoundScenarios.find(({ id }) =>
    id === "media.declarative.p3.scenario.j15-hosted-simulation-output.v1");
  assert.ok(scenario, "the existing PXD-244 J-15 scenario remains the experience owner");
  const run = scenario.developmentOnlyExample.runRequestBinding;
  assert.equal(run.transportBindingRef,
    ".product-experience/pdp-2-design-interface-system/api/conventions.yaml#ownerDefinedDevelopmentOnlyApiCandidate/excludedSupportingRoutes/@path=/dev/v1/simulations/ownerDefinedConsumerBindings/@id=media.dev.http-support.j15-hosted-simulation-run.v1");
  assert.equal(run.method, "POST");
  assert.equal(run.canonicalActionRef, null);
  assert.equal(run.canonicalOperationRef, null);
  assert.match(run.canonicalOperationEquivalence, /^NOT_ESTABLISHED;/u);
  assert.equal(run.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(run.journeyAcceptance, "OPEN");
  assert.equal(p3ApiRegistry.operations.some(({ id }) => id === "media.dev.http.runSimulation"), false,
    "the local run route remains outside the production API inventory");
});

test("J-14 PXD-252 Newton run uses the DEV_ONLY supporting route without changing PXD-232", () => {
  const p2 = p2Conventions.ownerDefinedDevelopmentOnlyApiCandidate;
  const route = p2.excludedSupportingRoutes.find(({ path }) => path === "/dev/v1/simulations");
  assert.ok(route, "simulation creation remains a supporting route");
  const binding = route.ownerDefinedConsumerBindings.find(({ id }) =>
    id === "media.dev.http-support.j14-pxd252-newton-simulation-run.v1");
  assert.ok(binding, "PXD-252 J-14 has a separately scoped DEV_ONLY run binding");
  assert.equal(binding.decisionRef, ".product-experience/decision-log.md#PXD-252");
  assert.equal(binding.journeyRef, "J-14");
  assert.equal(binding.method, "POST");
  assert.equal(binding.path, "/dev/v1/simulations");
  assert.equal(binding.sdkClass, "MediaDevOnlySimulationClient");
  assert.equal(binding.sdkMethod, "runSimulation");
  assert.deepEqual(binding.request.requiredFields, ["requestId", "scenario"]);
  assert.equal(binding.request.scenario.schema, "media.dev.simulation-scenario.v1");
  assert.deepEqual(binding.request.scenario.requiredFields, ["model", "initial", "solver"]);
  assert.match(binding.exactScenario, /mass=2000g; force=6000mN/u);
  assert.match(binding.exactScenario, /initial position=0m and velocity=0m\/s; duration=2000ms/u);
  assert.match(binding.exactScenario, /maxStep=0\.5s, minStep=0\.0001s/u);
  assert.match(binding.expectedModelOutput, /acceleration=3m\/s2; velocity=6m\/s; position=6m/u);
  assert.deepEqual(binding.response.outcomeValues, ["COMPLETED", "ABSTAINED"]);
  assert.equal(binding.response.firstRunStatus, 201);
  assert.equal(binding.response.exactReplayStatus, 200);
  assert.equal(binding.response.evidenceClass, "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE");
  assert.equal(binding.response.productionEligible, false);
  assert.equal(binding.canonicalActionRef, null);
  assert.equal(binding.canonicalOperationRef, null);
  assert.match(binding.canonicalOperationEquivalence, /^NOT_ESTABLISHED;/u);
  assert.match(binding.p1MachineState, /^NONE;/u);
  assert.match(binding.scope, /excluded from PXD-232/u);
  assert.equal(binding.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(binding.journeyAcceptance, "OPEN");
  assert.equal(p2.routeSdkBindings.length, 7, "the supporting route does not change PXD-232's denominator");

  const scenario = declarativeExperience.sourceBoundScenarios.find(({ id }) =>
    id === "media.declarative.p3.scenario.newton-constant-force.v1");
  assert.ok(scenario, "the existing PXD-252 Newton scenario remains the experience owner");
  const run = scenario.developmentOnlyExample.runRequestBinding;
  assert.equal(run.sourceRef, binding.decisionRef);
  assert.equal(run.transportBindingRef,
    ".product-experience/pdp-2-design-interface-system/api/conventions.yaml#ownerDefinedDevelopmentOnlyApiCandidate/excludedSupportingRoutes/@path=/dev/v1/simulations/ownerDefinedConsumerBindings/@id=media.dev.http-support.j14-pxd252-newton-simulation-run.v1");
  assert.equal(run.method, binding.method);
  assert.equal(run.route, binding.path);
  assert.equal(run.sdkSource, "libs/audio-video-client/src/dev-simulation.ts#MediaDevOnlySimulationClient.runSimulation");
  assert.equal(run.exactScenario, binding.exactScenario);
  assert.equal(run.expectedModelOutput, binding.expectedModelOutput);
  assert.equal(run.canonicalActionRef, null);
  assert.equal(run.canonicalOperationRef, null);
  assert.match(run.canonicalOperationEquivalence, /^NOT_ESTABLISHED;/u);
  assert.match(run.p1MachineState, /^NONE;/u);
  assert.equal(run.evidenceClass, "DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE");
  assert.equal(run.productionEligible, false);
  assert.equal(run.runtimeAdmission, "NOT_ADMITTED");
  assert.equal(run.journeyAcceptance, "OPEN");
  assert.equal(p3ApiRegistry.operations.some(({ id }) => id === "media.dev.http.runSimulation"), false,
    "the local run route remains outside the production API inventory");
  assert.equal(routeManifest.routes.some(({ path }) => path.startsWith("/dev/v1/")), false);
  assert.equal(Object.keys(publicOpenApi.paths).some((path) => path.startsWith("/dev/v1/")), false);
});

test("PXD-280 binds exact revision read and restore only as DEV_ONLY supporting routes", () => {
  const p2 = p2Conventions.ownerDefinedDevelopmentOnlyApiCandidate;
  const revisionRoute = p2.excludedSupportingRoutes.find(({ path }) =>
    path === "/dev/v1/projects/{projectId}/revisions/{revisionId}");
  const restoreRoute = p2.excludedSupportingRoutes.find(({ path }) =>
    path === "/dev/v1/projects/{projectId}/restore");
  assert.ok(revisionRoute, "exact revision read remains a supporting route");
  assert.ok(restoreRoute, "restore remains a supporting route");

  const revisionRead = revisionRoute.ownerDefinedConsumerBindings.find(({ id }) =>
    id === "media.dev.http-support.j18-observed-project-revision-read.v1");
  const restore = restoreRoute.ownerDefinedConsumerBindings.find(({ id }) =>
    id === "media.dev.http-support.j18-observed-project-revision-restore.v1");
  assert.ok(revisionRead);
  assert.ok(restore);
  for (const binding of [revisionRead, restore]) {
    assert.equal(binding.decisionRef, ".product-experience/decision-log.md#PXD-280");
    assert.equal(binding.journeyRef, "J-18");
    assert.equal(binding.actionRef, "media.action.restore-observed-project-revision");
    assert.equal(binding.runtimeAdmission, "NOT_ADMITTED");
    assert.equal(binding.journeyAcceptance, "OPEN");
    assert.equal(binding.canonicalApi, "unchanged; no route or response field is added to /api/v1");
    assert.equal(binding.productionManifest,
      "excluded from config/route-manifest.json and contracts/openapi/media.yaml");
    assert.equal(binding.pairCount, "excluded from PXD-232 route/SDK pair population");
  }

  assert.equal(revisionRead.method, "GET");
  assert.equal(revisionRead.path, revisionRoute.path);
  assert.equal(revisionRead.canonicalOperationRef, null);
  assert.match(revisionRead.canonicalOperationEquivalence, /^NOT_ESTABLISHED;/u);
  assert.match(revisionRead.canonicalOperationEquivalence, /no arbitrary historical-revision query/u);
  assert.match(revisionRead.request.pathOnly, /exact opaque projectId and revisionId/u);
  assert.match(revisionRead.request.clientEligibility, /same active workspace session/u);
  assert.match(revisionRead.request.clientEligibility, /does not enumerate revision history/u);
  assert.deepEqual(revisionRead.request.currentPermissions, ["media:project:dev:read"]);
  assert.match(revisionRead.request.enforcement, /recheck current project-read authority/u);
  assert.match(revisionRead.request.serverEnforcement, /does not infer prior client observation/u);
  assert.deepEqual(revisionRead.response.fields, ["revision", "scope"]);
  assert.match(revisionRead.response.exactness, /never substitute the current head or another revision/u);
  assert.equal(revisionRead.response.scope, "DEV_ONLY");
  assert.match(revisionRead.refusal.NOT_FOUND_IN_CALLER_SCOPE, /without-global-existence-detail/u);
  assert.match(revisionRead.boundary, /does not enumerate history/u);

  assert.equal(restore.method, "POST");
  assert.equal(restore.path, restoreRoute.path);
  assert.equal(restore.operationRef, "media.operation.capability.media-project-restore");
  assert.ok(operationIds.has(restore.operationRef), "restore semantics reference the exact P1 operation");
  assert.deepEqual(restore.request.requiredFields, ["expectedHeadRevisionId", "targetRevisionId", "requestId"]);
  assert.equal(restore.request.additionalProperties, false);
  assert.match(restore.request.mappingToP1Semantics, /projectId=.*artifactId/u);
  assert.match(restore.request.mappingToP1Semantics, /targetRevisionId=.*versionId/u);
  assert.match(restore.request.mappingToP1Semantics, /expectedHeadRevisionId=.*parameters/u);
  assert.match(restore.request.p1WireProjection, /^NOT_EQUIVALENT;/u);
  assert.deepEqual(restore.request.currentPermissions, ["media:project:dev:read", "media:project:dev:write"]);
  assert.match(restore.request.clientPrecondition, /same active workspace session/u);
  assert.match(restore.request.enforcement, /route rechecks current project-write authority/u);
  assert.match(restore.request.enforcement, /pre-read and post-readback separately require current project-read authority/u);
  assert.match(restore.request.enforcement, /atomically compare expectedHeadRevisionId/u);
  assert.match(restore.request.idempotency, /same request identity reconciles the same restore/u);
  assert.match(restore.response.status, /201.*not the P1 result envelope or a restoreReceipt/u);
  assert.match(restore.response.candidateChecks, /re-read current head/u);
  assert.match(restore.response.candidateChecks, /new revision distinct from target and prior head/u);
  assert.match(restore.response.finality, /201 alone does not confirm success/u);
  assert.match(restore.response.uncertainty, /UNKNOWN.*same requestId/u);
  assert.match(restore.refusal.CONFLICT, /expectedHeadRevisionId-is-stale/u);
  assert.match(restore.refusal.UNKNOWN, /reconcile-same-requestId/u);
  assert.match(restore.boundary, /distinct from PXD-075 local-draft Undo\/Redo/u);

  assert.equal(p2.routeSdkBindings.length, 7, "PXD-280 support routes do not change PXD-232's denominator");
  assert.equal(routeManifest.routes.some(({ path }) =>
    [revisionRoute.path, restoreRoute.path].includes(path)), false,
  "PXD-280 routes remain outside the production route manifest");
  assert.equal([revisionRoute.path, restoreRoute.path]
    .some((path) => Object.hasOwn(publicOpenApi.paths, path)), false,
  "PXD-280 routes remain outside production OpenAPI");
});

test("PXD-268 lifecycle routes cross-reference exact P1/P3 definitions and remain NOT_ADMITTED", () => {
  const successor = p1Events.ownerEventContracts.standaloneDeliverySuccessor;
  const p1Operations = successor.nativeDelivery.operations;
  const p3Crosswalk = p3EventRegistry.publicV1NativeFeedCrosswalk;
  const expectedRoutes = [
    {
      p1Key: "feedRead",
      p3Key: "feed",
      id: "media.http.listMediaLifecycleEvents",
      operationId: "listMediaLifecycleEvents",
      method: "GET",
      path: "/api/v1/lifecycle-events",
      permission: "media:event:read",
      admissionMarker: "runtime-not-admitted",
    },
    {
      p1Key: "checkpointRead",
      p3Key: "checkpointRead",
      id: "media.http.getMediaLifecycleCheckpoint",
      operationId: "getMediaLifecycleCheckpoint",
      method: "GET",
      path: "/api/v1/lifecycle-events/checkpoint",
      permission: "media:event:read",
      admissionMarker: "runtime-not-admitted",
    },
    {
      p1Key: "checkpointAck",
      p3Key: "checkpointAck",
      id: "media.http.acknowledgeMediaLifecycleEvents",
      operationId: "acknowledgeMediaLifecycleEvents",
      method: "PUT",
      path: "/api/v1/lifecycle-events/checkpoint",
      permission: "media:event:checkpoint",
      admissionMarker: "delivery-receipt-only; runtime-not-admitted",
    },
    {
      p1Key: "terminalJobReadback",
      p3Key: "terminalReadback",
      id: "media.http.getMediaJobByLifecycleRef",
      operationId: "getMediaJobByLifecycleRef",
      method: "GET",
      path: "/api/v1/jobs/by-lifecycle-ref/{aggregateRef}",
      permission: "media:job:read",
      admissionMarker: "runtime-not-admitted",
    },
  ];

  assert.equal(successor.decisionRef, ".product-experience/decision-log.md#PXD-268");
  assert.equal(successor.status, "OWNER_DEFINED_DEFINITION_ONLY");
  assert.match(p3Crosswalk.admission, /no native feed, consumer effect, route admission, or runtime qualification is claimed/u);
  assert.equal(p3ApiRegistry.operations.length, 38);

  for (const expected of expectedRoutes) {
    const p1Binding = p1Operations[expected.p1Key];
    const p3 = p3Crosswalk.operations[expected.p3Key];
    const api = p3ApiRegistry.operations.find(({ id }) => id === expected.id);
    const openApiOperation = publicOpenApi.paths[expected.path]?.[expected.method.toLowerCase()];
    const route = routeManifest.routes.find(({ method, path }) => method === expected.method && path === expected.path);
    assert.equal(p1Binding.experienceRef, expected.id, `${expected.id} matches the P1 native-delivery operation binding`);
    assert.deepEqual(
      { id: p3.id, method: p3.method, path: p3.path, permission: p3.permission },
      { id: expected.id, method: expected.method, path: expected.path, permission: expected.permission },
      `${expected.id} matches the P3 event crosswalk`,
    );
    assert.ok(api, `${expected.id} exists in the source API registry`);
    assert.deepEqual(
      { method: api.method, path: api.path, operationId: api.operationId },
      { method: expected.method, path: expected.path, operationId: expected.operationId },
      `${expected.id} API registry route identity matches P1/P3`,
    );
    assert.match(api.experienceBinding, /PXD-268/u);
    assert.match(api.experienceBinding, new RegExp(expected.admissionMarker.replace(/[.*+?^${}()|[\]\\]/gu, "\\$&"), "u"));
    assert.ok(api.requestSchema === "none" || api.requestSchema.startsWith(`${p1}/events.yaml#ownerEventContracts/standaloneDeliverySuccessor/publicV1Crosswalk/schemas/`),
      `${expected.id} request schema is P1-bound when present`);
    assert.ok(api.responseSchema.startsWith(`${p1}/events.yaml#ownerEventContracts/standaloneDeliverySuccessor/publicV1Crosswalk/schemas/`),
      `${expected.id} response schema is P1-bound`);
    assert.equal(openApiOperation?.operationId, expected.operationId, `${expected.id} OpenAPI declaration matches`);
    assert.equal(openApiOperation?.["x-ghatana-routeId"], `${expected.method} ${expected.path}`);
    assert.equal(openApiOperation?.["x-ghatana-operationId"], expected.operationId);
    assert.deepEqual(openApiOperation?.["x-ghatana-security"]?.requiredPermissions, [expected.permission]);
    assert.equal(route?.operationId, expected.operationId, `${expected.id} is listed in the source route manifest`);
  }
});
