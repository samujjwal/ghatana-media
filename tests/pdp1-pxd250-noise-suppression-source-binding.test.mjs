import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { join } from "node:path";

const { parse } = createRequire(join(process.cwd(), "../ghatana-tools/package.json"))("yaml");
const decisionLog = readFileSync(".product-experience/decision-log.md", "utf8");
const operationsSource = readFileSync(".product-experience/pdp-1-domain-data/operations.yaml", "utf8");
const cliSource = readFileSync(".product-experience/pdp-2-design-interface-system/cli-language.yaml", "utf8");

function selectSequenceItem(source, indentation, id) {
  const lines = source.split("\n");
  const item = new RegExp(`^ {${indentation}}- id: ${id.replaceAll(".", "\\.")}$`, "u");
  const nextItem = new RegExp(`^ {${indentation}}- id: `, "u");
  const start = lines.findIndex((line) => item.test(line));
  if (start < 0) throw new Error(`Missing YAML sequence item ${id}`);
  let end = start + 1;
  while (end < lines.length && !nextItem.test(lines[end])) end += 1;
  return lines.slice(start, end).map((line) => line.slice(indentation)).join("\n");
}

function readOperation() {
  const record = parse(selectSequenceItem(
    operationsSource,
    4,
    "media.operation.capability.media-enhance-audio-noise-suppression",
  ))[0];
  return record;
}

function readCliCommand() {
  return parse(selectSequenceItem(cliSource, 2, "media.cli.command.audio-denoise.v1"))[0];
}

test("PXD-250 noise suppression binds the exact caller span and fixed profile without admitting CLI execution", () => {
  const operation = readOperation();
  const cliCommand = readCliCommand();
  const decision = decisionLog.match(/### PXD-250 — Bind audio noise suppression to a caller-designated noise span\n([\s\S]*?)(?=\n### PXD-|$)/u)?.[1];

  assert.ok(decision, "PXD-250 decision must remain present");
  assert.equal(operation.id, "media.operation.capability.media-enhance-audio-noise-suppression");
  assert.equal(operation.capabilityRef, "media.enhance.audio.noise-suppression");
  assert.equal(operation.requestSchema.additionalProperties, false);

  const parameters = operation.requestSchema.properties.parameters;
  assert.equal(parameters.additionalProperties, false);
  assert.deepEqual(parameters.required, ["noiseOnlyFrameRange", "profileRef"]);
  assert.deepEqual(Object.keys(parameters.properties).sort(), ["noiseOnlyFrameRange", "profileRef"]);

  const frameRange = parameters.properties.noiseOnlyFrameRange;
  assert.equal(frameRange.type, "object");
  assert.equal(frameRange.additionalProperties, false);
  assert.deepEqual(frameRange.required, ["startFrame", "endFrame"]);
  assert.deepEqual(frameRange.properties.startFrame, { type: "integer", minimum: 0, maximum: 6_000_000 });
  assert.deepEqual(frameRange.properties.endFrame, { type: "integer", minimum: 1, maximum: 6_000_000 });
  assert.match(frameRange.description, /half-open decoded PCM frame span \[startFrame,endFrame\)/iu);
  assert.match(frameRange.description, /caller-designated noise-only audio from the exact input1 artifact\/version/u);
  assert.match(frameRange.description, /must be non-empty, in source bounds, and no longer than 2,000,000 frames/u);
  assert.match(frameRange.description, /Media never infers or classifies this span/u);

  const profile = parameters.properties.profileRef;
  assert.equal(profile.const, "RMS_BLOCK_GATE_V1");
  assert.match(profile.description, /thresholdMultiple=2\.0, floorGain=0\.08, blockFrames=256/u);
  assert.match(profile.description, /No profile values or method overrides are accepted/u);
  assert.equal(operation.admission.executionAdmission, "NOT_ADMITTED");
  assert.equal(operation.effect.preserveSource, true);

  assert.match(decision, /Reject malformed, out-of-bounds, or over-limit ranges before producing a candidate/u);
  assert.match(decision, /never interpret frame indices as interleaved sample indices/u);
  assert.match(decision, /never bind a span to a different source artifact\/version than `input1`/u);
  assert.match(decision, /never permit caller overrides for threshold, floor gain, block length, or method/u);
  assert.match(decision, /without a separately supplied independent reference, reference-based SNR values remain absent/u);
  assert.match(decision, /admit production execution/u);

  assert.equal(cliCommand.operationContractRef, ".product-experience/pdp-1-domain-data/operations.yaml#capabilityOperationContracts/records/@id=media.operation.capability.media-enhance-audio-noise-suppression");
  assert.equal(cliCommand.typedSchemaBindingStatus, "EXACT_OPERATION_TYPED_REQUEST_AND_RESULT_SCHEMAS");
  assert.equal(cliCommand.admissionState, "NOT_ADMITTED");
  assert.equal(cliCommand.runtimeState, "NOT_EVALUATED");
  assert.deepEqual(cliCommand.argumentContract, {
    encoding: "ONE_CLOSED_JSON_REQUEST_OBJECT",
    option: "--request-json",
    schemaRef: `${cliCommand.operationContractRef}/requestSchema`,
    positionalData: "FORBIDDEN",
    additionalProperties: "REJECT",
    validationOrder: "BEFORE_AUTHORIZED_EFFECT_OR_DISPATCH",
  });
});
