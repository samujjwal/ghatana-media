import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import test from 'node:test';
import { assertDinoOutput, DINO_IDENTITY } from './j05-dino-output.mjs';
import { localPortOffset } from './installed-owner-pkce.mjs';

const source = { artifactId: 'source', artifactVersionId: 'version', sha256: 'a'.repeat(64) };
function result(model = { ...DINO_IDENTITY }) {
  const bytes = Buffer.from(JSON.stringify({
    schema: 'media.dev.vision-tracks.v1', kind: 'LOCAL_VISION_TRACKS', scope: 'DEV_ONLY',
    source, tracking: { detector: 'Grounding DINO single requested class' }, model,
  }));
  const outputSha = createHash('sha256').update(bytes).digest('hex');
  const metadata = { scope: 'DEV_ONLY', outputId: 'output',
    artifact: { artifactId: 'output', sha256: outputSha, sizeBytes: bytes.length },
    lineage: { models: [model], rightsDecision: { productionGrant: false } } };
  const expected = { outputId: 'output', outputSha, videoId: source.artifactId,
    videoVersion: source.artifactVersionId, videoSha256: source.sha256 };
  return { bytes, metadata, expected };
}

test('accepts only the pinned DEV DINO dog output and matching lineage', () => {
  const { bytes, metadata, expected } = result();
  assert.deepEqual(assertDinoOutput(metadata, bytes, expected),
    { id: 'IDEA-Research/grounding-dino-tiny', qualification: 'DEV_ONLY' });
  for (const change of [{ id: 'Florence-2' }, { qualification: 'PRODUCTION' },
    { targetClass: 'person' }, { transport: 'OCI_DEV_BROKER' }, { fileSetSha256: 'b'.repeat(64) }]) {
    const invalid = result({ ...DINO_IDENTITY, ...change });
    assert.throws(() => assertDinoOutput(invalid.metadata, invalid.bytes, invalid.expected));
  }
  metadata.lineage.models = [];
  assert.throws(() => assertDinoOutput(metadata, bytes, expected));
  assert.throws(() => assertDinoOutput(result().metadata, Buffer.from('{}'), expected));
});

test('installed owner accepts only bounded local port offsets', () => {
  assert.equal(localPortOffset(), 0);
  assert.equal(localPortOffset('10000'), 10000);
  assert.equal(localPortOffset('40000'), 40000);
  for (const invalid of ['-1', '010', '40001', 'http://example.com']) assert.throws(() => localPortOffset(invalid));
});
