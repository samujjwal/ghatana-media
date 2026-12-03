import { readRigGlbDocument } from "../src/dev-rig-glb.ts";
import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { artifactProxyGuard, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");

test("rig routes are allow-listed with exact methods and canonical spellings", () => {
  const allowed = [
    ["GET", "/dev/v1/rigs/status"],
    ["POST", "/dev/v1/rigs/renders"],
    ["GET", "/dev/v1/rigs/renders/0f8fad5b-d9cb-469f-a165-70867728950e"],
    ["GET", "/dev/v1/artifacts/artifact-1/content"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  const rejected = [
    ["POST", "/dev/v1/rigs/status"],
    ["GET", "/dev/v1/rigs/renders"],
    ["PUT", "/dev/v1/rigs/renders"],
    ["DELETE", "/dev/v1/rigs/renders/abc"],
    ["POST", "/dev/v1/rigs/renders/abc"],
    ["GET", "/dev/v1/rigs/renders/a/b"],
    ["GET", "/dev/v1/rigs/renders/bad%2fid"],
    ["GET", "/dev/v1/rigs/renders/../projects"],
    ["POST", "/dev/v1/rigs/renders?x=1"],
    ["POST", "/dev/v1/rigs/renders/"],
    ["POST", "/dev/v1//rigs/renders"],
    ["GET", "/dev/v1/rigs"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "DELETE", url: "/dev/v1/rigs/renders/abc" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
  calledNext = false;
  artifactProxyGuard({ method: "POST", url: "/dev/v1/rigs/renders" }, response, () => { calledNext = true; });
  assert.equal(calledNext, true);
});

test("the rig page is DEV_ONLY, memory-token only and same-origin", async () => {
  const [html, source, adapter, css] = await Promise.all([
    read("dev-rig.html"), read("src/dev-rig.tsx"), read("src/dev-rig-client.ts"), read("src/dev-rig.css"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /type="password" autocomplete="off"/u);
  assert.match(html, /src="\/src\/dev-rig\.tsx"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html), "no inline style attribute (strict CSP)");
  assert.ok(css.length > 0);
  for (const forbidden of ["localStorage", "sessionStorage", "indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden) && !adapter.includes(forbidden), `${forbidden} must not persist the token`);
  }
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /RigPanel/u);
  assert.match(adapter, /credentials: "omit"/u);
  assert.match(adapter, /redirect: "error"/u);
  assert.match(adapter, /OUTCOME_UNKNOWN/u);
  assert.match(adapter, /\/dev\/v1\/rigs\/status/u);
  assert.match(adapter, /\/dev\/v1\/rigs\/renders/u);
  assert.ok(!/https?:\/\//u.test(adapter), "the adapter never names another origin");
});

test("GLB readback refuses incomplete or mismatched animation binary chunks", () => {
  function glb(document, binaryLength, recordedLength = binaryLength) {
    const json = Buffer.from(JSON.stringify(document));
    const paddedLength = Math.ceil(json.length / 4) * 4;
    const binaryOffset = 20 + paddedLength;
    const output = Buffer.alloc(binaryOffset + (binaryLength === undefined ? 0 : 8 + binaryLength));
    output.writeUInt32LE(0x46546c67, 0);
    output.writeUInt32LE(2, 4);
    output.writeUInt32LE(output.length, 8);
    output.writeUInt32LE(paddedLength, 12);
    output.writeUInt32LE(0x4e4f534a, 16);
    output.fill(0x20, 20, binaryOffset);
    json.copy(output, 20);
    if (binaryLength !== undefined) {
      output.writeUInt32LE(recordedLength, binaryOffset);
      output.writeUInt32LE(0x004e4942, binaryOffset + 4);
    }
    return output;
  }

  const staticRig = { asset: { version: "2.0" }, nodes: [{ name: "bone" }] };
  const animatedRig = { ...staticRig, buffers: [{ byteLength: 4 }] };
  assert.deepEqual(readRigGlbDocument(glb(staticRig)), staticRig);
  assert.deepEqual(readRigGlbDocument(glb(animatedRig, 4)), animatedRig);
  assert.throws(() => readRigGlbDocument(glb(animatedRig)), /Invalid GLB binary chunk/u);
  assert.throws(() => readRigGlbDocument(glb(animatedRig, 4, 8)), /Invalid GLB binary chunk length/u);
  assert.throws(() => readRigGlbDocument(glb(staticRig, 4)), /Invalid GLB binary chunk length/u);
});
