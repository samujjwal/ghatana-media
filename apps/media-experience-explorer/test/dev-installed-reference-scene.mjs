// Installed J-10: exact cataloged reference, authored template, independent PNG readback.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const env = process.env;
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const digest = '54a41726fe34a405d95502505d0fa225f1024bb2671a7996bfc0d197c355a760';
const file = 'test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/source/png/big_buck_bunny_02401.png';
const base = '/dev/v1/reference-scenes';

async function run() {
  const owner = JSON.parse(readFileSync(env.MEDIA_J10_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, env.MEDIA_J10_OWNER_USERNAME);
  const token = await signIn(owner);
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    const binary = Buffer.isBuffer(body);
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(120000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body),
    });
    if (![expected].flat().includes(response.status)) {
      const error = await response.json().catch(() => ({}));
      throw new Error(method + ' ' + path.split('/').slice(0, 4).join('/') + ' HTTP '
        + response.status + ' ' + (error.error?.code ?? ''));
    }
    if (response.status === 204) return null;
    return path.includes('/content?') ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J10_WORKSPACE }, 204);
  async function verify(result) {
    assert.equal(result.outcome, 'CONTINUITY_PASSED');
    assert.equal(result.manifest.generator.kind, 'AUTHORED_TEMPLATE');
    assert.equal(result.manifest.generator.generativeModelUsed, false);
    assert.equal(result.manifest.continuityBindingVersion, 1);
    assert.equal(result.scenes.length, 3);
    for (const [index, scene] of result.scenes.entries()) {
      const observation = result.manifest.scenes[index].continuityObservation;
      assert.deepEqual(observation.candidate, result.manifest.scenes[index].artifact);
      assert.equal(observation.candidate.artifactId, scene.artifactId);
      assert.equal(observation.candidate.artifactVersionId, scene.artifactVersionId);
      assert.equal(observation.candidate.sha256, scene.sha256);
      assert.deepEqual(observation.referenceSet, result.manifest.set);
      assert.equal(observation.specSha256, result.manifest.specSha256);
      assert.deepEqual(observation.metrics, result.manifest.scenes[index].metrics);
      assert.equal(observation.method, 'DETERMINISTIC_PIXEL_METRICS');
      const query = new URLSearchParams({ versionId: scene.artifactVersionId, version: 'sha256:' + scene.sha256 });
      const bytes = await call('/dev/v1/artifacts/' + encodeURIComponent(scene.artifactId) + '/content?' + query,
        'GET', undefined, 206, { Range: 'bytes=0-' + (scene.sizeBytes - 1) });
      assert.equal(sha(bytes), scene.sha256);
      const script = `import sys,io,hashlib
from PIL import Image
im=Image.open(io.BytesIO(sys.stdin.buffer.read())).convert("RGBA")
assert im.size == (320,180)
raw=im.tobytes()
argb=bytearray(len(raw))
argb[0::4],argb[1::4],argb[2::4],argb[3::4]=raw[3::4],raw[0::4],raw[1::4],raw[2::4]
print(hashlib.sha256(argb).hexdigest())`;
      const pixelDigest = execFileSync('python3', ['-c', script], { input: bytes, timeout: 15000 }).toString().trim();
      assert.equal(pixelDigest, result.manifest.scenes[index].pixelSha256);
      assert.ok(result.manifest.scenes[index].metrics);
    }
  }
  if (process.argv[2] === '--readback') {
    const binding = JSON.parse(readFileSync(env.MEDIA_J10_BINDING_FILE, 'utf8'));
    assert.equal(binding.bindingRevision, 1);
    const result = await call(base + '/runs/' + encodeURIComponent(binding.runId));
    assert.equal(result.manifestArtifact.artifactId, binding.runId);
    await verify(result);
    assert.equal((await call(base + '/runs/' + encodeURIComponent(binding.runId) + '/regenerations', 'POST', {})).byteIdentical, true);
    console.log(JSON.stringify(binding));
    return;
  }
  const bytes = readFileSync(file);
  assert.equal(sha(bytes), digest);
  const key = 'j10-' + sha(env.MEDIA_J10_WORKSPACE + ':' + digest);
  const { project } = await call('/dev/v1/projects', 'POST', {
    selectedAuthorizedWorkspaceId: env.MEDIA_J10_WORKSPACE, title: 'J-10 licensed reference', requestId: key,
  }, [200, 201]);
  const uploads = '/api/v1/artifacts/uploads';
  const upload = await call(uploads, 'POST', { tenantId: owner.tenant, principalId: env.MEDIA_J10_PRINCIPAL,
    fileName: 'big-buck-bunny-02401.png', contentType: 'image/png', expectedSizeBytes: bytes.length,
    expectedSha256: digest, classification: 'INTERNAL', retention: 'P7D', metadata: {} },
  201, { 'Idempotency-Key': key + '-format-v2' });
  const uploadPath = uploads + '/' + encodeURIComponent(upload.uploadId);
  if (!upload.bytesReceived) await call(uploadPath + '/chunks/0', 'PUT', bytes, 200, { 'X-Chunk-SHA256': digest });
  const artifact = await call(uploadPath + '/complete', 'POST', undefined, 201);
  assert.equal(artifact.sha256, digest);
  const metadata = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId)
    + '/source-artifacts/' + encodeURIComponent(artifact.artifactId) + '/metadata');
  const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifact.artifactId)
    + '/versions/' + encodeURIComponent(metadata.artifactVersionId) + '/attestations');
  for (const purpose of ['reference-scene.set', 'reference-scene.run']) {
    assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED');
  }
  const set = await call(base + '/reference-sets', 'POST', { requestId: key + '-bound-set-v1', name: 'Licensed frame',
    references: [{ referenceId: 'hero', artifactId: artifact.artifactId,
      artifactVersionId: metadata.artifactVersionId }] }, [200, 201]);
  const request = { requestId: key + '-bound-run-v1', mode: 'TEMPLATE', referenceSetId: set.referenceSetId,
    template: { id: 'product-spotlight', version: 1 }, seed: 11, sceneCount: 3,
    parameters: { palette: ['#101828', '#334155', '#FACC15'], subject: { referenceId: 'hero', height: 0.5 },
      sparkles: 12 } };
  const result = await call(base + '/runs', 'POST', request, [200, 201]);
  assert.equal(result.manifest.references[0].artifactId, artifact.artifactId);
  assert.equal(result.manifest.references[0].artifactVersionId, metadata.artifactVersionId);
  await verify(result);
  assert.equal((await call(base + '/runs/' + encodeURIComponent(result.runId) + '/regenerations', 'POST', {})).byteIdentical, true);
  const replay = await call(base + '/runs', 'POST', request);
  assert.equal(replay.runId, result.runId);
  assert.equal(replay.replayed, true);
  const conflict = await call(base + '/runs', 'POST', { ...request, seed: 12 }, 409);
  assert.equal(conflict.error.code, 'REFERENCE_SCENE_REQUEST_ID_REUSED');
  const strict = await call(base + '/runs', 'POST', { ...request, requestId: key + '-strict',
    parameters: { ...request.parameters, subject: { ...request.parameters.subject,
      tint: { color: '#00FF00', strength: 1 } } }, continuity: { maxHistogramDistance: 0.0001 } }, 422);
  assert.equal(strict.error.code, 'CONTINUITY_THRESHOLD_FAILED');
  assert.equal(strict.error.details.artifactsCreated, 0);
  const unavailable = await call(base + '/runs', 'POST', { requestId: key + '-model', mode: 'MODEL',
    seed: 11, prompt: 'A product spotlight' }, 503);
  assert.equal(unavailable.error.code, 'MODEL_UNAVAILABLE');
  console.log(JSON.stringify({ bindingRevision: 1, runId: result.runId, referenceSetId: set.referenceSetId,
    sourceId: artifact.artifactId, sourceVersion: metadata.artifactVersionId }));
}
run().catch(error => { console.error('J-10 installed check failed:', error.message); process.exitCode = 1; });
