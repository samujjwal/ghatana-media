import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

export const DINO_IDENTITY = Object.freeze({
  id: 'IDEA-Research/grounding-dino-tiny',
  revision: 'a2bb814dd30d776dcf7e30523b00659f4f141c71',
  fileSetSha256: 'e6e9230ddaa1829b440023e999092a72b4dcca17c502e2f54542e521f100f008',
  candidateConfigSha256: 'e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875',
  candidateRuntimeSha256: '17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453',
  baseRuntimeSha256: 'ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766',
  qualification: 'DEV_ONLY',
  targetClass: 'dog',
  transport: 'LOOPBACK_DEV_SIDECAR',
});

export function assertDinoOutput(metadata, bytes, { outputId, outputSha, videoId, videoVersion, videoSha256 }) {
  assert.equal(metadata.scope, 'DEV_ONLY');
  assert.equal(metadata.outputId, outputId);
  assert.equal(metadata.artifact.artifactId, outputId);
  assert.equal(metadata.artifact.sha256, outputSha);
  assert.equal(metadata.artifact.sizeBytes, bytes.length);
  assert.equal(createHash('sha256').update(bytes).digest('hex'), outputSha);
  const document = JSON.parse(bytes.toString('utf8'));
  assert.equal(document.schema, 'media.dev.vision-tracks.v1');
  assert.equal(document.kind, 'LOCAL_VISION_TRACKS');
  assert.equal(document.scope, 'DEV_ONLY');
  assert.equal(document.source.artifactId, videoId);
  assert.equal(document.source.artifactVersionId, videoVersion);
  assert.equal(document.source.sha256, videoSha256);
  assert.equal(document.tracking.detector, 'Grounding DINO single requested class');
  for (const [key, value] of Object.entries(DINO_IDENTITY)) assert.equal(document.model[key], value, key);
  assert.deepEqual(metadata.lineage.models, [document.model]);
  assert.equal(metadata.lineage.rightsDecision.productionGrant, false);
  return { id: document.model.id, qualification: document.model.qualification };
}

export async function verifyDinoOutput(origin, token, expected) {
  async function get(path, extra = {}) {
    const response = await fetch(origin + path, {
      headers: { Authorization: 'Bearer ' + token, ...extra },
      redirect: 'error', cache: 'no-store', signal: AbortSignal.timeout(60000),
    });
    assert.equal(response.status, 200, 'DINO output readback');
    return response;
  }
  const metadata = await (await get('/dev/v1/vision/outputs/' + encodeURIComponent(expected.outputId))).json();
  assert.equal(metadata.outputId, expected.outputId);
  assert.equal(metadata.artifact?.sha256, expected.outputSha);
  assert.ok(Number.isSafeInteger(metadata.artifact.sizeBytes) && metadata.artifact.sizeBytes <= 8 * 1024 * 1024,
    'unexpected DINO output size');
  const content = await get('/dev/v1/artifacts/' + encodeURIComponent(expected.outputId)
    + '/content?versionId=' + encodeURIComponent(metadata.artifact.artifactVersionId),
  { 'If-Match': 'sha256:' + expected.outputSha });
  const bytes = Buffer.from(await content.arrayBuffer());
  assert.ok(bytes.length <= 8 * 1024 * 1024, 'unexpected DINO output size');
  return assertDinoOutput(metadata, bytes, expected);
}
