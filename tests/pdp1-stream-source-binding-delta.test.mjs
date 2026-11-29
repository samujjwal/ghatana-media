import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";

const root = resolve(new URL("..", import.meta.url).pathname);
const parse = createRequire(resolve(root, "../ghatana-tools/package.json"))("yaml").parse;
const readText = (path) => readFileSync(resolve(root, path), "utf8");
const readYaml = (path) => parse(readText(path));
const p1 = readYaml(".product-experience/pdp-1-domain-data/operations.yaml").capabilityOperationContracts;

function schemaAt(inputSchema, field) {
  return inputSchema?.properties?.payload?.properties?.[field];
}

test("PXD-260 stream-session-open binds the exact source and first Media sequence", () => {
  const decisionLog = readText(".product-experience/decision-log.md");
  const decisionStart = decisionLog.indexOf("### PXD-260 — Bind canonical stream source identity and initial sequence");
  assert.notEqual(decisionStart, -1, "PXD-260 decision exists");
  const nextDecision = decisionLog.indexOf("\n### PXD-", decisionStart + 1);
  const decision = decisionLog.slice(decisionStart, nextDecision === -1 ? undefined : nextDecision);
  assert.match(decision, /Delegated Media technical product-owner decision under the user's explicit instruction/u);
  assert.match(decision, /Preserve `sourceRef` exactly as an opaque, versioned session binding/u);
  assert.match(decision, /Initialize `lastSequence` to `sequenceStart - 1`/u);
  assert.match(decision, /`RESUME_EXISTING` remains NOT_ADMITTED/u);
  assert.match(decision, /Existing legacy sessions remain unbound/u);
  assert.match(decision, /never derive `sourceRef`/u);
  assert.match(decision, /never add these fields to the existing `\/api\/v1` REST\/SDK contract/u);

  const operation = p1.records.find(({ id }) => id === "media.operation.capability.media-stream-session-open");
  assert.ok(operation, "canonical stream-session-open operation exists");
  assert.equal(operation.decisionRef, ".product-experience/decision-log.md#PXD-260");
  assert.equal(operation.decisionAuthority, "user-delegated-Media-technical-product-owner");
  assert.deepEqual(operation.admission, {
    implementationState: "UNKNOWN",
    licenseAdmissionState: "UNKNOWN",
    qualificationState: "NOT_EVALUATED",
    runtimeAvailability: "UNKNOWN",
    executionAdmission: "NOT_ADMITTED",
  });

  const slot = operation.inputSlots.find(({ slotId }) => slotId === "input1");
  assert.equal(slot?.payloadSchemaRef, "media.typed-input.stream-session-request");
  assert.equal(slot?.required, true);
  const reusable = p1.inputPayloadSchemas.find(({ id }) => id === slot.payloadSchemaRef);
  assert.ok(reusable, "stream-session-open references the reusable stream-session request schema");
  assert.equal(reusable.decisionRef, ".product-experience/decision-log.md#PXD-258");

  const typedPayload = reusable.schema.properties.payload;
  const inlinePayload = operation.requestSchema.properties.input1.properties.payload;
  for (const field of ["sessionDisposition", "sourceRef", "sequenceStart", "clockDomainRef"]) {
    assert.ok(typedPayload.required.includes(field), `${field} is required in the reusable input`);
    assert.ok(inlinePayload.required.includes(field), `${field} is required in the canonical operation input`);
    assert.deepEqual(inlinePayload.properties[field], typedPayload.properties[field], `${field} schema matches the reusable input`);
  }
  assert.deepEqual(typedPayload.properties.sessionDisposition.enum, ["CREATE_NEW", "RESUME_EXISTING"]);
  assert.equal(typedPayload.properties.sourceRef.format, "opaque-versioned-reference");
  assert.equal(typedPayload.properties.sourceRef.minLength, 1);
  assert.equal(typedPayload.properties.sourceRef.maxLength, 384);
  assert.equal(typedPayload.properties.sequenceStart.type, "integer");
  assert.equal(typedPayload.properties.sequenceStart.minimum, 0);
  assert.equal(typedPayload.properties.sequenceStart.maximum, Number.MAX_SAFE_INTEGER);

  const createNew = typedPayload.allOf.find(({ if: condition }) => condition?.properties?.sessionDisposition?.const === "CREATE_NEW");
  const resumeExisting = typedPayload.allOf.find(({ if: condition }) => condition?.properties?.sessionDisposition?.const === "RESUME_EXISTING");
  assert.ok(createNew, "CREATE_NEW has an explicit conditional rule");
  assert.deepEqual(createNew.then.not.required, ["streamSessionId"], "CREATE_NEW cannot bind a preexisting session");
  assert.ok(resumeExisting, "RESUME_EXISTING has an explicit conditional rule");
  assert.deepEqual(resumeExisting.then.required, ["streamSessionId"], "resume requires the exact existing session identity");
});
