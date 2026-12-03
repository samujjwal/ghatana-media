import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

const [port, tenantId, principalId, acknowledgmentFile, outputFile] = process.argv.slice(2);
const token = process.env.GHATANA_MEDIA_BEARER_TOKEN;
assert.ok(token, "development bearer token is required");
const baseUrl = `http://127.0.0.1:${port}`;
const clientPackage = resolve("libs/audio-video-client/dist");
const { MediaCanonicalClient } = await import(pathToFileURL(resolve(clientPackage, "canonical-operations.js")));
const { readFinalRenderJobOutcome } = await import(pathToFileURL(resolve(clientPackage, "recorder-orchestrator.js")));
const client = new MediaCanonicalClient({
  baseUrl,
  tenantId,
  getAccessToken: () => token,
  defaultHeaders: { "X-Principal-Id": principalId },
  requestTimeoutMs: 10_000,
});

const acknowledgment = JSON.parse(await readFile(acknowledgmentFile, "utf8"));
const observation = await readFinalRenderJobOutcome(acknowledgment, client);
assert.equal(observation.outcome, "OBSERVED");
assert.equal(observation.readObservation.effectFinality, "PUBLISHED");
const result = observation.recorderRenderResult;
assert.ok(result);
assert.equal(result.companionArtifacts?.length, 1);

async function download({ artifactId, versionId }, digest, contentType) {
  const url = new URL(`/dev/v1/artifacts/${encodeURIComponent(artifactId)}/content`, baseUrl);
  url.searchParams.set("versionId", versionId);
  const response = await fetch(url, {
    redirect: "error",
    headers: { Authorization: `Bearer ${token}`, "If-Match": `sha256:${digest}` },
    signal: AbortSignal.timeout(10_000),
  });
  assert.equal(response.status, 200, `artifact content endpoint returned HTTP ${response.status}`);
  assert.equal(response.headers.get("content-type")?.split(";")[0], contentType);
  const bytes = Buffer.from(await response.arrayBuffer());
  assert.equal(createHash("sha256").update(bytes).digest("hex"), digest);
  return bytes;
}

const sidecar = result.companionArtifacts[0];
const [video, captions] = await Promise.all([
  download(result.artifactVersionRef, result.contentDigest, "video/mp4"),
  download(sidecar.artifactVersionRef, sidecar.contentDigest, "text/vtt"),
]);
assert.match(captions.toString("utf8"), /^WEBVTT/);
assert.match(captions.toString("utf8"), /Synthetic opening caption/);
assert.match(captions.toString("utf8"), /Synthetic closing caption/);
await writeFile(outputFile, video);
