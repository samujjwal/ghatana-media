import { matchesRigGlbExport, readRigGlbDocument } from "../src/dev-rig-glb.ts";
import { readRigPreview, rigPreviewGeometry } from "../src/dev-rig-preview.ts";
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

test("the rig page uses configured PKCE, memory-only session state, and same-origin requests", async () => {
  const [html, source, adapter, css] = await Promise.all([
    read("dev-rig.html"), read("src/dev-rig.tsx"), read("src/dev-rig-client.ts"), read("src/dev-rig.css"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /oidc-login/u);
  assert.doesNotMatch(html, /dev-token|type="password"/u);
  assert.match(html, /src="\/src\/dev-rig\.tsx"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html), "no inline style attribute (strict CSP)");
  assert.ok(css.length > 0);
  for (const forbidden of ["localStorage", "sessionStorage", "indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden) && !adapter.includes(forbidden), `${forbidden} must not persist the token`);
  }
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /configureDevOidcConnection/u);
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
  for (const declarations of [{ animations: [{ channels: [{}] }] }, { accessors: [{}] }, { bufferViews: [{}] }]) {
    assert.throws(() => readRigGlbDocument(glb({ ...staticRig, ...declarations })), /Invalid GLB binary chunk/u);
  }
  const paddedRig = { ...staticRig, buffers: [{ byteLength: 5 }] };
  const paddedGlb = glb(paddedRig, 8);
  assert.deepEqual(readRigGlbDocument(paddedGlb), paddedRig);
  paddedGlb[paddedGlb.length - 1] = 1;
  assert.throws(() => readRigGlbDocument(paddedGlb), /Invalid GLB binary chunk padding/u);
  assert.throws(() => readRigGlbDocument(glb(animatedRig, 4, 8)), /Invalid GLB binary chunk length/u);
  assert.throws(() => readRigGlbDocument(glb(staticRig, 4)), /Invalid GLB binary chunk length/u);
});


test("verified rig GLB declarations match the render's coordinate frame, loss and exact source versions", () => {
  const coordinateFrame = {
    frameRef: "frame:media-dev-rig", frameVersionRef: "v1", handedness: "RIGHT_HANDED", upAxis: "Y",
    axisDirections: ["POS_X", "POS_Y", "POS_Z"], positionUnitRef: "urn:media:spatial:unit:metre:v1",
    orientationUnitRef: "urn:media:spatial:orientation:unit-quaternion-xyzw:v1",
  };
  const glbExport = {
    sourceProjectRevisionRef: "source-revision", timeEncoding: "FLOAT32_SECONDS", lossDisposition: "FLOAT32_APPROXIMATION",
    sourceVersions: [{ tenantId: "tenant", artifactId: "asset", versionId: "asset-version" }],
  };
  const glb = { nodes: [], extras: { mediaSpatial: { ...coordinateFrame, ...glbExport } } };
  assert.equal(matchesRigGlbExport(glb, { coordinateFrame, glbExport }), true);
  assert.equal(matchesRigGlbExport(glb, { coordinateFrame: { ...coordinateFrame, frameVersionRef: "v2" }, glbExport }), false);
  assert.equal(matchesRigGlbExport(glb, { coordinateFrame, glbExport: { ...glbExport, lossDisposition: "LOSSLESS" } }), false);
  assert.equal(matchesRigGlbExport(glb, { coordinateFrame, glbExport: {
    ...glbExport, sourceVersions: [{ ...glbExport.sourceVersions[0], versionId: "different-version" }],
  } }), false);
});


test("local GLB skeleton preview bounds unsupported geometry and cyclic hierarchies", () => {
  const bytes = new Uint8Array();
  const doc = {
    asset: { generator: "Ghatana Media bounded spatial rig" }, scene: 0, scenes: [{ nodes: [0] }],
    nodes: [
      { name: "root", children: [1], translation: [0, 0, 0], rotation: [0, 0, 0, 1] },
      { name: "child", translation: [1, 0, 0], rotation: [0, 0, 0, 1] },
    ],
  };
  const rig = readRigPreview(bytes, doc);
  assert.deepEqual(rigPreviewGeometry(rig, 0, 0), { points: [0, 0, 0.9, 0], lines: [0, 0, 0.9, 0] });
  assert.throws(() => readRigPreview(bytes, { ...doc, meshes: [{}] }), /Unsupported rig GLB preview/u);
  assert.throws(() => readRigPreview(bytes, {
    ...doc, scenes: [{ nodes: [] }], nodes: [doc.nodes[0], { ...doc.nodes[1], children: [0] }],
  }), /Unsupported rig GLB preview/u);
});
