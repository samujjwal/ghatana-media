import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { buildCrosswalk } from "../scripts/generate-media-capability-implementation-crosswalk.mjs";

const root = resolve(fileURLToPath(new URL("..", import.meta.url)));
const requireTools = createRequire(resolve(root, "../ghatana-tools/package.json"));
const { parse: parseYaml } = requireTools("yaml");

const artifact = JSON.parse(readFileSync(resolve(root, "docs/development/capability-implementation-crosswalk.v1.json"), "utf8"));
const capabilities = parseYaml(readFileSync(resolve(root, ".product-experience/pdp-0-product-truth/capabilities.yaml"), "utf8"));
const register = JSON.parse(readFileSync(resolve(root, "docs/development/remaining-work.json"), "utf8"));
const taskState = new Map(register.tasks.map((task) => [task.id, task.state]));

test("checked-in crosswalk matches current source and status without changing its conservative classification", () => {
  assert.deepEqual(buildCrosswalk(root), artifact);
  assert.equal(artifact.summary.leafCount, 470);
  assert.equal(artifact.summary.byClassification.NOT_IMPLEMENTED, 464);
  assert.equal(artifact.records.filter(row => row.id === "media.job.reconcile-outcome").length, 1);
  assert.equal(artifact.summary.byClassification.OPTIONAL_DEFERRED, 6);
  assert.equal(artifact.summary.byClassification.IMPLEMENTED ?? 0, 0);
});

test("every authored capability leaf is classified exactly once with no unknown intents", () => {
  const leafIds = capabilities.capabilities.map((leaf) => leaf.id);
  const recordIds = artifact.records.map((record) => record.id);
  assert.equal(recordIds.length, new Set(recordIds).size, "crosswalk records are unique");
  assert.deepEqual([...recordIds].sort(), [...leafIds].sort(), "crosswalk covers every PDP-0 capability leaf exactly");
  assert.equal(artifact.records.filter((record) => !["IMPLEMENTED", "DELEGATED", "OPTIONAL_DEFERRED", "NOT_IMPLEMENTED"].includes(record.classification)).length, 0,
    "no unclassified active intent remains");
  assert.equal(artifact.summary.leafCount, leafIds.length);
});

test("deferred leaves are OPTIONAL_DEFERRED and carry no fabricated blocking work", () => {
  const deferred = capabilities.capabilities.filter((leaf) => leaf.scopeStatus === "DEFERRED").map((leaf) => leaf.id);
  const deferredRecords = artifact.records.filter((record) => record.classification === "OPTIONAL_DEFERRED");
  assert.deepEqual(deferredRecords.map((record) => record.id).sort(), deferred.sort());
  for (const record of deferredRecords) {
    assert.deepEqual(record.blockingTaskRefs, [], `${record.id} must not fake progress through unrelated tasks`);
    assert.deepEqual(record.verifiedTaskRefs, [], `${record.id} must not carry unrelated verified task receipts`);
  }
});

test("no leaf claims IMPLEMENTED without a VERIFIED register task, and all task refs resolve", () => {
  const implemented = artifact.records.filter((record) => record.classification === "IMPLEMENTED");
  for (const record of implemented) {
    assert.ok(record.verifiedTaskRefs.length > 0, `${record.id} claims IMPLEMENTED without VERIFIED evidence`);
  }
  for (const record of artifact.records) {
    for (const taskId of record.blockingTaskRefs) {
      assert.ok(taskState.has(taskId), `${record.id} references missing register task ${taskId}`);
    }
    assert.equal(record.classification === "NOT_IMPLEMENTED" ? record.blockingTaskRefs.length > 0 : true, true,
      `${record.id} NOT_IMPLEMENTED must carry exact blocking task references`);
  }
  for (const record of artifact.records) {
    assert.deepEqual(record.verifiedTaskRefs, record.blockingTaskRefs.filter((id) => taskState.get(id) === "VERIFIED"));
  }
});

test("external dependency attribution stays delegated-consumption, never a hidden second owner", () => {
  const sceneText = artifact.records.filter((record) => record.familyId === "media.vision.scene-text");
  assert.equal(sceneText.length, 2);
  for (const record of sceneText) {
    assert.ok(record.delegatedDependencies.some((dep) => dep.startsWith("document-intelligence-v1-public-client")),
      `${record.id} records the DI public-client dependency per MDI-001`);
    assert.equal(record.classification, "NOT_IMPLEMENTED", `${record.id} is Media-owned scene semantics, not delegated OCR execution`);
    assert.ok(record.blockingTaskRefs.includes("media.dev.vision-document-intelligence"));
  }
  assert.ok(Object.keys(artifact.externalOwnedDependencies).includes("data-cloud-optional-downstream"),
    "Data Cloud remains an explicitly optional downstream dependency, not a core task");
});

test("local evidence is test-backed, never changes classification, and partial entries name their gaps", () => {
  const withEvidence = artifact.records.filter((record) => record.localEvidence);
  assert.ok(withEvidence.length > 0, "expected at least one local evidence entry");
  for (const record of withEvidence) {
    assert.notEqual(record.classification, "IMPLEMENTED", `${record.id} local evidence must not promote classification`);
    assert.ok(record.localEvidence.tests.length > 0);
    if (record.localEvidence.status === "LOCAL_DEV_ONLY_PARTIAL") assert.ok(record.localEvidence.gaps.length > 0);
  }
});

test("local evidence overlay rejects unknown leaves and missing tests", async () => {
  const { mkdtempSync, mkdirSync, writeFileSync } = await import("node:fs");
  const { tmpdir } = await import("node:os");
  const { loadLocalEvidence } = await import("../scripts/generate-media-capability-implementation-crosswalk.mjs");
  const fixture = mkdtempSync(resolve(tmpdir(), "crosswalk-evidence-"));
  mkdirSync(resolve(fixture, "docs/development"), { recursive: true });
  const write = (entries) => writeFileSync(resolve(fixture, "docs/development/capability-local-evidence.v1.json"),
    JSON.stringify({ statusVocabulary: { LOCAL_DEV_ONLY_TESTED: "x", LOCAL_DEV_ONLY_PARTIAL: "y" }, entries }));
  writeFileSync(resolve(fixture, "real.test"), "");
  const base = { status: "LOCAL_DEV_ONLY_TESTED", operations: ["op"], tests: ["real.test"], gaps: [] };
  write([{ ...base, capabilityId: "leaf.unknown" }]);
  assert.throws(() => loadLocalEvidence(fixture, ["leaf.a"]), /unknown capability leaf/);
  write([{ ...base, capabilityId: "leaf.a", tests: ["missing.test"] }]);
  assert.throws(() => loadLocalEvidence(fixture, ["leaf.a"]), /missing test/);
  write([{ ...base, capabilityId: "leaf.a", status: "LOCAL_DEV_ONLY_PARTIAL" }]);
  assert.throws(() => loadLocalEvidence(fixture, ["leaf.a"]), /must name its gaps/);
  write([{ ...base, capabilityId: "leaf.a" }]);
  assert.equal(loadLocalEvidence(fixture, ["leaf.a"]).get("leaf.a").status, "LOCAL_DEV_ONLY_TESTED");
});
