import assert from "node:assert/strict";
import test from "node:test";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";
import { readSpatialExport } from "../src/dev-spatial-export.ts";

const read = (path) => readFile(resolve(import.meta.dirname, "..", path), "utf8");

const schema = "media.dev.spatial-export.v1";
const sha256 = "a".repeat(64);
const artifact = { artifactId: "export", artifactVersionId: "av1_export", contentType: "video/mp4", sizeBytes: 1024, sha256 };
const pose = { yawDegrees: 30.5, pitchDegrees: -15.25, rollDegrees: 0 };
const geometry = { width: 1024, height: 512, aspect: "2:1" };
const source = { artifactId: "source", artifactVersionId: "av1_source", sha256: "b".repeat(64), contentType: "video/mp4" };
const fixture = () => ({
  schema, scope: "DEV_ONLY", exportId: "export", artifact: { ...artifact },
  lineage: { videoSchema: schema, scope: "DEV_ONLY", kind: "SPATIAL_VIDEO_EXPORT", resultSha256: sha256,
    source: { ...source }, parent: { ...source },
    declaration: { projection: "EQUIRECTANGULAR", stereoMode: "MONO", initialView: { ...pose } }, geometry: { ...geometry },
    verification: {
      timeline: { ptsEqualInstants: true, width: 1024, height: 512, frameCount: 30,
        sourceTimeBase: "1/1000", outputTimeBase: "1/15360", firstPtsMicros: 0, lastPtsMicros: 966667 },
      sideData: { projection: "equirectangular", stereoMode: "MONO", projectionBounds: "FULL_SPHERE",
        frame: { width: 1024, height: 512 }, ...pose,
        yawFixed1616: 30.5 * 65536, pitchFixed1616: -15.25 * 65536, rollFixed1616: 0 },
    },
  },
});

test("read-only 360 preview proxy permits only the exact export read", () => {
  assert.equal(isAllowedDevProjectProxyRequest("GET", "/dev/v1/spatial/exports/export"), true);
  assert.equal(isAllowedDevProjectProxyRequest("POST", "/dev/v1/spatial/exports"), false);
  assert.equal(isAllowedDevProjectProxyRequest("POST", "/dev/v1/spatial/viewports"), false);
  assert.equal(isAllowedDevProjectProxyRequest("GET", "/dev/v1/spatial/exports/export/other"), false);
});

test("360 preview sign-in uses configured PKCE and contains no bearer-token field", async () => {
  const [html, source] = await Promise.all([read("dev-spatial-preview.html"), read("src/dev-spatial-preview.ts")]);
  assert.match(html, /oidc-login/u);
  assert.match(source, /configureDevOidcConnection/u);
  assert.doesNotMatch(html + source, /spatial-token|dev-token|type="password"/u);
  assert.match(html, /id="disconnect"/u);
  assert.match(source, /accessTokenFor/u);
});

test("preview accepts only exact mono, full-sphere, zero-roll metadata and verified timing tied to the export digest", () => {
  assert.deepEqual(readSpatialExport(fixture(), "export"), { artifact, source, width: 1024, height: 512, yaw: 30.5, pitch: -15.25,
    timing: { frameCount: 30, firstPtsMicros: 0, lastPtsMicros: 966667, sourceTimeBase: "1/1000", outputTimeBase: "1/15360" } });
  for (const damage of [
    (value) => { value.lineage.resultSha256 = "b".repeat(64); },
    (value) => { delete value.lineage.source; },
    (value) => { value.lineage.parent.artifactVersionId = "av1_other"; },
    (value) => { value.lineage.source.sha256 = "not-a-digest"; },
    (value) => { value.lineage.source.contentType = "application/octet-stream"; },
    (value) => { value.lineage.verification.sideData.projection = "cubemap"; },
    (value) => { value.lineage.verification.sideData.projectionBounds = "CROPPED"; },
    (value) => { value.lineage.verification.sideData.rollFixed1616 = 1; },
    (value) => { value.lineage.verification.sideData.frame.height = 480; },
    (value) => { value.lineage.declaration.initialView.yawDegrees = 0; },
    (value) => { delete value.lineage.verification.timeline; },
    (value) => { value.lineage.verification.timeline.ptsEqualInstants = false; },
    (value) => { value.lineage.verification.timeline.width = 960; },
    (value) => { value.lineage.verification.timeline.frameCount = 0; },
    (value) => { value.lineage.verification.timeline.outputTimeBase = "1/0"; },
    (value) => { value.lineage.verification.timeline.lastPtsMicros = -1; },
  ]) {
    const invalid = fixture();
    damage(invalid);
    assert.equal(readSpatialExport(invalid, "export"), undefined);
  }
});

test("preview accepts a valid pose quantized to the yaw seam but rejects out-of-range declarations", () => {
  const value = fixture();
  const initial = value.lineage.declaration.initialView;
  const measured = value.lineage.verification.sideData;
  initial.yawDegrees = 180 - 0.25 / 65536;
  measured.yawDegrees = 180;
  measured.yawFixed1616 = 180 * 65536;
  assert.equal(readSpatialExport(value, "export")?.yaw, 180);

  initial.yawDegrees = 180;
  assert.equal(readSpatialExport(value, "export"), undefined);
  initial.yawDegrees = 180 - 0.25 / 65536;
  initial.pitchDegrees = 90 + 0.25 / 65536;
  measured.pitchDegrees = 90;
  measured.pitchFixed1616 = 90 * 65536;
  assert.equal(readSpatialExport(value, "export"), undefined);
});
