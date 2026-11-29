import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import test from "node:test";
import { validateOwnerClosedJsonSchema } from "../scripts/lib/pdp-owner-leaf-wire-validation.mjs";

const root = resolve(new URL("..", import.meta.url).pathname);
const parse = createRequire(resolve(root, "../ghatana-tools/package.json"))("yaml").parse;
const operations = parse(readFileSync(resolve(root, ".product-experience/pdp-1-domain-data/operations.yaml"), "utf8"));
const domainObjects = parse(readFileSync(resolve(root, ".product-experience/pdp-1-domain-data/domain-objects.yaml"), "utf8"));
const decisionLog = readFileSync(resolve(root, ".product-experience/decision-log.md"), "utf8");

const createOperationId = "media.operation.capability.media-vision-scene-text-observation-create";
const genericOutputId = "media.typed-output.timestamped-scene-text-observation-with-source-reference";
const createOutputId = "media.typed-output.timestamped-scene-text-observation-create.v1";
const contentSchemaId = "media.vision.scene-text-observation.v1";
const mediaType = "application/vnd.ghatana.media.scene-text-observation+json";
const outputType = "timestamped-scene-text-observation-with-source-reference";

function visit(value, predicate) {
  if (!value || typeof value !== "object") return undefined;
  if (predicate(value)) return value;
  for (const child of Object.values(value)) {
    const found = visit(child, predicate);
    if (found) return found;
  }
  return undefined;
}

const operationRecords = operations.capabilityOperationContracts.records;
const createOperation = operationRecords.find(({ id }) => id === createOperationId);
const regionTrackOperation = operationRecords.find(({ capabilityRef }) => capabilityRef === "media.vision.scene-text.region.track");
const outputSchemas = operations.capabilityOperationContracts.outputPayloadSchemas;
const genericOutput = outputSchemas.find(({ id }) => id === genericOutputId);
const createOutput = outputSchemas.find(({ id }) => id === createOutputId);
const contentContract = createOutput?.contentSchema;
const contentSchema = contentContract?.schema;
const domainMapping = visit(domainObjects, (node) => node.artifactType === outputType && node.disposition === "EXACT_OUTPUT_TYPE_TO_DOMAIN_OBJECT_OWNER_MAPPING");

function sampleContent(overrides = {}) {
  return {
    schemaVersion: contentSchemaId,
    observedAt: "2026-11-28T12:00:00Z",
    input1: {
      artifactType: "video-or-frame-reference",
      payload: { kind: "video", artifactId: "video-1", versionId: "video-v4", sourceRef: "source:video-1:v4" },
    },
    input2: {
      artifactType: "time-range-and-region-context",
      payload: {
        timeRange: { start: 120, end: 240, clockDomainRef: "clock:source-presentation" },
        region: { coordinateSystemRef: "coordinates:normalized-frame", coordinates: [0.1, 0.2, 0.6, 0.8] },
      },
    },
    input3: {
      artifactType: "public-document-intelligence-result-reference",
      payload: { artifactId: "di-result-8", versionId: "di-result-8-v2" },
    },
    ...overrides,
  };
}

function sampleResult(outputs, outcome = "SUCCEEDED") {
  return {
    outcome,
    observedAt: "2026-11-28T12:00:00Z",
    outputs,
    provenance: { operationRef: createOperationId, observedAt: "2026-11-28T12:00:00Z", sourceRefs: [] },
    implementationState: "UNKNOWN",
    qualificationState: "NOT_EVALUATED",
    runtimeAvailability: "UNKNOWN",
  };
}

function sampleOutput(overrides = {}) {
  return {
    artifactType: outputType,
    payload: {
      artifactId: "observation-4",
      versionId: "observation-4-v1",
      contentSchemaRef: contentSchemaId,
      declaredMediaType: mediaType,
      declaredByteLength: 512,
      ...overrides,
    },
  };
}

test("scene-text observation output identity maps to existing Media artifact identities", () => {
  assert.ok(domainMapping);
  assert.deepEqual(domainMapping.domainObjectRefs, ["media.domain.artifact", "media.domain.artifact-version"]);
  assert.equal(domainMapping.sourceDecisionRef, ".product-experience/decision-log.md#PXD-270");
  assert.equal(domainMapping.implementationState, "UNKNOWN");
  assert.equal(domainMapping.qualificationState, "NOT_EVALUATED");
  assert.match(domainMapping.reason, /region\.track retains distinct unresolved content semantics/u);
  assert.match(decisionLog, /PXD-270[\s\S]*?scene-text\.region\.track[\s\S]*?remains unresolved by this decision/u);
});

test("only observation.create v1 binds the reference-only scene-text content schema", () => {
  assert.ok(createOperation);
  assert.ok(regionTrackOperation);
  assert.ok(genericOutput);
  assert.ok(createOutput);
  assert.equal(genericOutput.artifactType, createOutput.artifactType);
  assert.equal(genericOutput.contentSchemaRef, undefined);
  assert.equal(genericOutput.contentSchema, undefined);
  assert.equal(createOutput.contentSchemaRef, contentSchemaId);
  assert.equal(createOutput.sourceDecisionRef, ".product-experience/decision-log.md#PXD-270");
  assert.equal(createOutput.payloadKind, "IMMUTABLE_ARTIFACT_OR_SOURCE_REFERENCE");
  assert.ok(createOperation.successOutputs.some(({ payloadSchemaRef, contentSchemaRef }) =>
    payloadSchemaRef === createOutputId && contentSchemaRef === contentSchemaId));
  assert.ok(regionTrackOperation.successOutputs.some(({ payloadSchemaRef }) => payloadSchemaRef === genericOutputId));
  assert.ok(regionTrackOperation.successOutputs.every(({ contentSchemaRef }) => contentSchemaRef === undefined));
  assert.equal(contentContract.mediaType, mediaType);
  assert.equal(contentContract.maximumBytes, 65_536);
  assert.equal(contentContract.bindingRules.operationRef, createOperation.id);
  assert.equal(contentContract.bindingRules.operationVersion, 1);
  assert.match(contentContract.ownerDefinition, /reference-only, non-derived observation/u);
  assert.match(contentContract.ownerDefinition, /does not define region\.track content/u);
});

test("reference-only observation content preserves typed inputs and rejects payload copies", () => {
  assert.equal(validateOwnerClosedJsonSchema(contentSchema, sampleContent()).valid, true);
  assert.equal(validateOwnerClosedJsonSchema(contentSchema, sampleContent({ recognizedText: "copied OCR" })).valid, false);
  assert.equal(validateOwnerClosedJsonSchema(contentSchema, sampleContent({ input3: {
    artifactType: "public-document-intelligence-result-reference",
    payload: { artifactId: "di-result-8" },
  } })).valid, false, "DI version identity is required");
  assert.equal(validateOwnerClosedJsonSchema(contentSchema, sampleContent({ input2: {
    artifactType: "time-range-and-region-context",
    payload: { timeRange: { start: 120, end: 240 } },
  } })).valid, false, "clock-domain reference is required and ticks stay unqualified");

  const timeRangeGuard = createOperation.guards.preconditions.find((guard) => guard.includes("timeRange.start is strictly less than"));
  assert.match(timeRangeGuard, /both integers are unchanged ticks in the exact declared clockDomainRef/u);
  assert.match(timeRangeGuard, /no implicit unit conversion or clock qualification/u);
  assert.match(contentContract.ownerDefinition, /no recognized text, OCR blocks, DI payload, crop, or raw media/u);
  assert.match(contentContract.ownerDefinition, /reference-only, non-derived observation with no source content\/correction copy, source-derived lineage edge, or relationship claim/u);
  assert.match(contentContract.ownerDefinition, /proves no rights or text correctness/u);

  const rules = contentContract.bindingRules;
  assert.deepEqual(rules.observedAt, {
    contentPointer: "$.observedAt",
    authority: "MEDIA",
    assignmentMoment: "FIRST_DURABLE_ACCEPTANCE_OF_EXACT_OPERATION_REQUEST",
    requestIdentity: "EXACT_OPERATION_IDEMPOTENCY_IDENTITY_AND_PAYLOAD_FINGERPRINT",
    retryRecovery: "PERSIST_AND_REUSE_FOR_SAME_IDEMPOTENCY_IDENTITY",
    meaning: "ACCEPTANCE_AND_REFERENCE_BINDING_TIME",
    excludes: ["SOURCE_MEDIA_TIME", "EXTERNAL_DI_TIME"],
  });
  assert.equal(rules.inputVersionResolution.requiredBefore, "SUCCESSFUL_ARTIFACT_COMMIT");
  assert.equal(rules.inputVersionResolution.exactAuthorizedCurrentOwnerVersionRequired, true);
  assert.deepEqual(rules.inputVersionResolution.inputs.map(({ slotId }) => slotId), ["input1", "input3"]);
  assert.equal(rules.inputVersionResolution.inputs[0].unresolvedFrameReference, "FAIL_CLOSED_NO_SUCCESSFUL_ARTIFACT");
  assert.equal(rules.outputArtifactMetadata.classification.rule, "MOST_RESTRICTIVE_OF_EXACT_INPUT_CLASSIFICATIONS");
  assert.equal(rules.outputArtifactMetadata.classification.missingAuthority, "NO_SUCCESSFUL_ARTIFACT");
  assert.equal(rules.outputArtifactMetadata.classification.missingValue, "NO_SUCCESSFUL_ARTIFACT");
  assert.equal(rules.outputArtifactMetadata.expiry.rule, "NO_LATER_THAN_EARLIEST_EXACT_INPUT_EXPIRY");
  assert.equal(rules.outputArtifactMetadata.expiry.missingAuthority, "NO_SUCCESSFUL_ARTIFACT");
  assert.equal(rules.outputArtifactMetadata.expiry.missingValue, "NO_SUCCESSFUL_ARTIFACT");
  assert.deepEqual(rules.lineage, {
    contentClassification: "REFERENCE_ONLY_NON_DERIVED_OBSERVATION",
    preservesExactDeclaredReferences: true,
    copiesSourceContentOrCorrection: false,
    sourceDerivedLineageEdge: "NONE",
    sourceRelationshipClaim: "NONE",
  });
  assert.match(createOperation.guards.preconditions.join(" "), /exact authorized current owner versions before success/u);
  assert.match(createOperation.guards.preconditions.join(" "), /missing input authority, classification, or expiry blocks successful artifact creation/u);
  assert.match(createOperation.finality, /classification\/expiry satisfy the contentSchema\.bindingRules/u);
  assert.match(decisionLog, /first durable acceptance[\s\S]*not source-media time or external Document Intelligence time/u);
  assert.match(decisionLog, /reference-only, non-derived observation[\s\S]*creates no source-derived lineage edge/u);
});

test("success requires one exact bounded committed artifact reference; empty success is invalid", () => {
  const valid = validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([sampleOutput()]));
  assert.equal(valid.valid, true, JSON.stringify(valid.errors));
  assert.equal(validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([])).valid, false,
    "empty output cannot satisfy SUCCEEDED");
  assert.equal(validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([], "REJECTED")).valid, true);
  assert.equal(validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([sampleOutput({ declaredByteLength: 65_537 })])).valid, false);
  assert.equal(validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([sampleOutput({ declaredMediaType: "application/json" })])).valid, false);
  assert.equal(validateOwnerClosedJsonSchema(createOperation.resultSchema, sampleResult([sampleOutput({ contentSchemaRef: "media.vision.other.v1" })])).valid, false);
  assert.equal(createOperation.resultSchema.properties.implementationState.const, "UNKNOWN");
  assert.equal(createOperation.resultSchema.properties.qualificationState.const, "NOT_EVALUATED");
  assert.equal(createOperation.resultSchema.properties.runtimeAvailability.const, "UNKNOWN");
  assert.equal(createOperation.admission.executionAdmission, "NOT_ADMITTED");
});
