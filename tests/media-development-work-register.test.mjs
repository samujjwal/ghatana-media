import test from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, resolve } from "node:path";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const read = (path) => JSON.parse(readFileSync(resolve(root, path), "utf8"));
const work = read("docs/development/remaining-work.json");
const preservation = read("docs/development/historical-content-preservation.json");
const inventory = read("docs/implementation/historical-artifact-inventory.v1.json");
const remainingWorkMarkdown = readFileSync(resolve(root, "docs/development/REMAINING-WORK.md"), "utf8");

test("register counts and source identity coverage come from actual rows", () => {
  const ids = work.tasks.map((task) => task.id);
  assert.equal(ids.length, 103);
  assert.equal(new Set(ids).size, ids.length);
  assert.equal(work.surfaces.length, 56);
  assert.equal(work.journeys.length, 30);
  const states = {}, groups = {}, starts = {};
  for (const task of work.tasks) {
    states[task.state] = (states[task.state] ?? 0) + 1;
    groups[task.group] = (groups[task.group] ?? 0) + 1;
    starts[task.workStartReadiness] = (starts[task.workStartReadiness] ?? 0) + 1;
    assert.match(task.id, /^media\.dev\.[a-z0-9-]+$/u, "invalid stable task ID");
    assert.ok(task.workStartReadiness, task.id);
    assert.equal(task.workStartReadiness === "ALREADY_VERIFIED_AS_REPORTED", task.state === "VERIFIED", `${task.id}: readiness contradicts state`);
    assert.equal(task.startApproval, "AUTHORIZED_ORDINARY_MEDIA_ENGINEERING");
    assert.equal(task.externalRightsAndQualifiedEffectsNotImplied, true, task.id);
    assert.equal(new Set(task.requires).size, task.requires.length, task.id);
    if (task.state === "OPEN") {
      assert.match(task.progress, /^NEXT: \S/u, task.id);
      for (const path of task.where) assert.ok(existsSync(resolve(root, path)), `${task.id}: missing ${path}`);
    } else if (task.state === "VERIFIED") {
      assert.doesNotMatch(task.progress ?? "", /^NEXT: /u, task.id);
    }
    assert.deepEqual(task.integrationPrerequisites, task.requires);
    for (const dep of task.requires) assert.ok(ids.includes(dep), task.id + " -> " + dep);
  }
  assert.deepEqual(work.summary.byState, states);
  const current = remainingWorkMarkdown.split("\n").find(line => line.startsWith("**Current register readback"));
  assert.ok(current?.includes(`**${states.VERIFIED} VERIFIED / ${states.OPEN} OPEN / ${states.OPTIONAL_DEFERRED_NO_CORE_BLOCKER} OPTIONAL DEFERRED**`));
  assert.deepEqual(work.summary.byGroup, groups);
  assert.deepEqual(work.summary.byWorkStartReadiness, starts);
  for (const surface of work.surfaces) {
    assert.ok(surface.work.length, surface.id);
    for (const ref of surface.work) assert.ok(ids.includes(ref), surface.id + " -> " + ref);
  }
});
test("integration prerequisites form an acyclic dependency graph", () => {
  const byId = new Map(work.tasks.map((t) => [t.id, t]));
  const visiting = new Set(), visited = new Set();
  const dfs = (id) => {
    if (visited.has(id)) return;
    assert.equal(visiting.has(id), false, "cycle at " + id);
    visiting.add(id);
    for (const child of byId.get(id).requires) dfs(child);
    visiting.delete(id);
    visited.add(id);
  };
  for (const task of work.tasks) dfs(task.id);
  assert.equal(visited.size, 103);
  assert.match(work.dependencySemantics, /not reasons to postpone/i);
});
test("human task paths match the canonical register", () => {
  const byId = new Map(work.tasks.map((task) => [task.id, task]));
  const lines = remainingWorkMarkdown.split("\n");
  const matched = new Set();
  for (let i = 0; i < lines.length; i += 1) {
    const header = lines[i].match(/^\*\*`([^`]+)`\*\* · (OPEN|VERIFIED|OPTIONAL_DEFERRED_NO_CORE_BLOCKER)\b/u);
    if (!header) continue;
    const task = byId.get(header[1]);
    assert.ok(task, `unknown task in Markdown: ${header[1]}`);
    assert.equal(task.state, header[2], `${task.id}: state differs from canonical register`);
    assert.ok(!matched.has(task.id), `duplicate Markdown task: ${task.id}`);
    let whereLine;
    for (let j = i + 1; j < Math.min(lines.length, i + 8); j += 1) {
      if (/^\*\*`[^`]+`\*\* · /u.test(lines[j])) break;
      if (lines[j].startsWith("- **Where:**")) {
        whereLine = lines[j];
        break;
      }
    }
    assert.ok(whereLine, `${task.id}: Markdown is missing its Where row`);
    const paths = [...whereLine.matchAll(/`([^`]+)`/gu)].map((match) => match[1]);
    assert.deepEqual(paths, task.where, `${task.id}: paths differ from canonical register`);
    matched.add(task.id);
  }
  for (const task of work.tasks) {
    if (task.state !== "VERIFIED") assert.ok(matched.has(task.id), `missing Markdown task: ${task.id}`);
  }
});
test("task progress stays bounded so history remains in verificationEvidence", () => {
  for (const task of work.tasks) {
    assert.ok(
      (task.progress ?? "").length <= 1_500,
      `${task.id}: keep progress to the current delta and next blocker; retain exact history in verificationEvidence`,
    );
  }
});
test("42 pinned historical artifacts cannot be deleted without immutable off-main readback", () => {
  const flagged = inventory.artifacts.filter((r) => r.disposition === "EXTERNAL_ARCHIVE");
  const flaggedByPath = new Map(flagged.map((r) => [r.path, r]));
  assert.equal(preservation.total, 42);
  assert.ok(flagged.length >= preservation.total);
  assert.equal(preservation.deletionApproved, false);
  assert.equal(preservation.externalArchiveVerified, false);
  const byPath = new Map(preservation.artifacts.map((r) => [r.path, r]));
  assert.equal(byPath.size, 42);
  let bytes = 0;
  for (const item of preservation.artifacts) {
    const inventoryRow = flaggedByPath.get(item.path);
    assert.ok(inventoryRow, item.path);
    assert.equal(inventoryRow.sha256, item.sha256);
    assert.equal(inventoryRow.bytes, item.bytes);
    assert.match(item.gitBlobSha, /^[a-f0-9]{40}$/u);
    assert.equal(item.deleteApproved, false);
    bytes += item.bytes;
  }
  assert.equal(preservation.bytes, bytes);
});
