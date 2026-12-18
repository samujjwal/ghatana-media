import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtemp, mkdir, readFile, readdir, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { execFileSync } from "node:child_process";
import { exportPinned, verifyCopy, MANIFEST_NAME } from "../scripts/prepare-media-historical-export.mjs";

const git = (cwd, ...args) => execFileSync("git", args, { cwd, encoding: "utf8" }).trim();
const sha = (bytes) => createHash("sha256").update(bytes).digest("hex");
const blobSha = (bytes) => createHash("sha1").update(`blob ${bytes.length}\0`).update(bytes).digest("hex");
const pin = (commit, artifacts, tree = commit) => ({ schemaVersion: "media.historical-content-preservation.v1",
  sourceCommit: commit, sourceTree: tree, total: artifacts.length,
  bytes: artifacts.reduce((total, item) => total + item.bytes, 0), artifacts });

test("exports pinned blobs and verifies byte, SHA-256, and Git blob identity", async (t) => {
  const temp = await mkdtemp(join(tmpdir(), "media-historical-export-")); t.after(() => rm(temp, { recursive: true, force: true }));
  const repo = join(temp, "repo"), destination = join(temp, "copy");
  await mkdir(join(repo, "nested"), { recursive: true });
  git(repo, "init", "-q"); git(repo, "config", "user.email", "test@example.invalid"); git(repo, "config", "user.name", "Fixture");
  const bytes = Buffer.from("fixture blob\0with binary bytes\n");
  await writeFile(join(repo, "nested/data.bin"), bytes);
  git(repo, "add", "."); git(repo, "commit", "-qm", "fixture");
  const commit = git(repo, "rev-parse", "HEAD");
  const tree = git(repo, "rev-parse", "HEAD^{tree}");
  const preservation = join(temp, "preservation.json");
  const artifacts = [{ path: "nested/data.bin", bytes: bytes.length, sha256: sha(bytes), gitBlobSha: blobSha(bytes) }];
  await writeFile(preservation, JSON.stringify(pin(commit, artifacts, tree)));
  const result = await exportPinned({ repo, destination, preservation });
  assert.equal(result.objects.length, 1);
  assert.deepEqual(await readFile(join(destination, "nested/data.bin")), bytes);
  assert.equal((await verifyCopy({ destination, preservation })).verified, 1);
  assert.equal(JSON.parse(await readFile(join(destination, MANIFEST_NAME), "utf8")).objects[0].gitBlobSha, blobSha(bytes));
  assert.equal(result.sourceTree, tree);
  const wrongTree = join(temp, "wrong-tree.json"), wrongDestination = join(temp, "wrong-tree-copy");
  await writeFile(wrongTree, JSON.stringify(pin(commit, artifacts, commit)));
  await assert.rejects(exportPinned({ repo, destination: wrongDestination, preservation: wrongTree }), /commit or tree does not match/u);
  await assert.rejects(readdir(wrongDestination), { code: "ENOENT" });
  const manifestPath = join(temp, "untrusted-manifest.json");
  const manifest = JSON.parse(await readFile(join(destination, MANIFEST_NAME), "utf8"));
  for (const altered of [
    { ...manifest, objects: [] },
    { ...manifest, sourceCommit: "0".repeat(40) },
    { ...manifest, sourceTree: "0".repeat(40) },
    { ...manifest, objects: [{ ...manifest.objects[0], sha256: sha(Buffer.from("substituted")) }] },
    { ...manifest, objects: [{ ...manifest.objects[0], path: "other.bin" }] },
  ]) {
    await writeFile(manifestPath, JSON.stringify(altered));
    await assert.rejects(verifyCopy({ destination, preservation, manifestPath }), /pinned (?:source inventory|identity)/u);
  }
  await writeFile(join(destination, "nested/data.bin"), Buffer.from("tampered"));
  await assert.rejects(verifyCopy({ destination, preservation }), /copy verification failed/u);

  const duplicatePin = join(temp, "duplicate-preservation.json");
  await writeFile(duplicatePin, JSON.stringify(pin(commit, [
      { path: "nested/data.bin", bytes: bytes.length, sha256: sha(bytes), gitBlobSha: blobSha(bytes) },
      { path: "nested/data.bin", bytes: bytes.length, sha256: sha(bytes), gitBlobSha: blobSha(bytes) },
    ], tree)));
  await assert.rejects(exportPinned({ repo, destination: join(temp, "duplicate-copy"), preservation: duplicatePin }), /duplicate pinned path/u);

  const incorrectPin = join(temp, "incorrect-preservation.json"), incorrectDestination = join(temp, "incorrect-copy");
  await writeFile(incorrectPin, JSON.stringify(pin(commit,
    [{ path: "nested/data.bin", bytes: bytes.length, sha256: sha(Buffer.from("wrong")), gitBlobSha: blobSha(bytes) }], tree)));
  await assert.rejects(exportPinned({ repo, destination: incorrectDestination, preservation: incorrectPin }), /written blob verification failed/u);
  assert.deepEqual(await readdir(join(incorrectDestination, "nested")), []);
});

test("verify-copy rejects traversal and symlink escapes", async (t) => {
  const temp = await mkdtemp(join(tmpdir(), "media-historical-export-")); t.after(() => rm(temp, { recursive: true, force: true }));
  const destination = join(temp, "copy"); await mkdir(destination);
  const bytes = Buffer.from("safe");
  const entry = { bytes: bytes.length, sha256: sha(bytes), gitBlobSha: blobSha(bytes) };
  const manifestPath = join(temp, "manifest.json");
  const preservation = join(temp, "preservation.json"), commit = "a".repeat(40);
  await writeFile(preservation, JSON.stringify(pin(commit, [{ ...entry, path: "linked/file" }])));
  const manifest = { schemaVersion: "media.historical-export-manifest/v1", sourceCommit: commit, sourceTree: commit };
  await writeFile(manifestPath, JSON.stringify({ ...manifest, objects: [{ ...entry, path: "../escape" }] }));
  await assert.rejects(verifyCopy({ destination, manifestPath, preservation }), /unsafe artifact path/u);
  await writeFile(manifestPath, JSON.stringify({ ...manifest, objects: [{ ...entry, path: "linked/file" }] }));
  await symlink(temp, join(destination, "linked"));
  await assert.rejects(verifyCopy({ destination, manifestPath, preservation }), /unsafe directory component/u);
});
