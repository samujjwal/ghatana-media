// Only run through verify_j26.py. The sole erasable input is generated in this process.
import assert from 'node:assert/strict';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const env = process.env;
const channel = createInterface({ input: process.stdin });
const lines = channel[Symbol.asyncIterator]();
const send = data => process.stdout.write(JSON.stringify(data) + '\n');
let step = 'owner';
async function signal(phase) {
  const value = JSON.parse((await lines.next()).value);
  assert.equal(value.phase, phase);
  assert.equal(value.container, env.MEDIA_J26_DISPOSABLE_ID);
  assert.match(value.container, /^[a-f0-9]{64}$/u);
  assert.notEqual(value.container, env.MEDIA_J26_CONTAINER);
  assert.ok(Number.isInteger(value.port) && value.port > 20000 && value.port < 65536);
  return value;
}

async function run() {
  const owner = JSON.parse(readFileSync(env.MEDIA_J26_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.username, env.MEDIA_J26_OWNER_USERNAME);
  assert.equal(owner.tenant, 'media-local');
  const principalId = env.MEDIA_J26_PRINCIPAL;
  const workspaceId = env.MEDIA_J26_WORKSPACE;
  let target = await signal('fresh');
  let token = await signIn(owner);
  const { realm_access: roles } = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
  for (const permission of ['media:project:dev:write', 'media:project:dev:read',
    'media:artifact:read', 'media:artifact:write', 'media:artifact:create']) assert.ok(roles.roles.includes(permission));
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    const binary = Buffer.isBuffer(body);
    const r = await fetch('http://127.0.0.1:' + target.port + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body),
    });
    if (r.status !== expected) {
      const code = (await r.json().catch(() => null))?.error?.code;
      step += ' ' + r.status + ' ' + (/^[A-Z_]+$/u.test(code) ? code : '');
      throw new Error('Unexpected response');
    }
    if (expected !== 204) return r.json();
  }
  const context = async () => {
    assert.equal((await call('/dev/v1/context')).principalId, principalId);
    await call('/api/v1/workspace-context', 'PUT', { workspaceId }, 204);
  };
  await context();
  // Mono unsigned 8-bit PCM noise. No recordings or external source data.
  const data = randomBytes(1024);
  data.write('RIFF', 0);
  data.writeUInt32LE(data.length - 8, 4);
  data.write('WAVEfmt ', 8);
  data.writeUInt32LE(16, 16);
  data.writeUInt16LE(1, 20);
  data.writeUInt16LE(1, 22);
  data.writeUInt32LE(8000, 24);
  data.writeUInt32LE(8000, 28);
  data.writeUInt16LE(1, 32);
  data.writeUInt16LE(8, 34);
  data.write('data', 36);
  data.writeUInt32LE(data.length - 44, 40);
  const sha256 = createHash('sha256').update(data).digest('hex');
  const key = 'j26-' + randomUUID();
  const uploads = '/api/v1/artifacts/uploads';
  const upload = await call(uploads, 'POST', { tenantId: owner.tenant, principalId,
    fileName: key + '.wav', contentType: 'audio/wav', expectedSizeBytes: data.length,
    expectedSha256: sha256, classification: 'INTERNAL', retention: 'P1D', metadata: {} },
  201, { 'Idempotency-Key': key });
  assert.equal(upload.nextChunkIndex, 0);
  assert.equal(upload.bytesReceived, 0);
  const path = uploads + '/' + encodeURIComponent(upload.uploadId);
  await call(path + '/chunks/0', 'PUT', data, 200, { 'X-Chunk-SHA256': sha256 });
  const artifact = await call(path + '/complete', 'POST', undefined, 201);
  assert.equal(artifact.sha256, sha256);
  const artifactId = artifact.artifactId;
  assert.match(artifactId, /^[a-f0-9-]{36}$/u);
  const plan = async () => {
    const p = await call('/dev/v1/erasure-plans/' + artifactId);
    assert.equal(p.scope, 'DEV_ONLY');
    assert.equal(p.rootArtifactId, artifactId);
    assert.equal(p.erasable, true);
    assert.deepEqual(p.blockingHolds, []);
    assert.equal(p.artifactCount, 1);
    assert.equal(p.artifacts.length, 1);
    assert.equal(p.artifacts[0].artifactId, artifactId);
    assert.equal(p.artifacts[0].sha256, sha256);
    assert.equal(p.artifacts[0].sizeBytes, data.length);
  };
  await plan();
  send({ phase: 'planned', artifactId, sha256, erasureId: key });
  const verified = await signal('verified');
  assert.equal(verified.port, target.port);
  assert.equal(verified.sha256, sha256);
  assert.equal(verified.artifactId, artifactId);
  await plan();
  data.fill(0);
  const command = { artifactId, erasureId: key, confirm: true, expectedArtifactCount: 1 };
  const holds = '/dev/v1/legal-holds';
  const hold = await call(holds, 'POST', { artifactId, requestId: 'hold-' + key,
    reason: 'TEST temporary hold on generated noise for isolated J-26 verification' }, 201);
  assert.equal(hold.placedBy, principalId);
  assert.equal(hold.placedIdentityAssurance, 'OIDC_VERIFIED');
  assert.equal(hold.rootArtifactId, artifactId);
  assert.equal(hold.state, 'ACTIVE');
  const refused = await call('/dev/v1/erasures', 'POST', command, 409);
  assert.equal(refused.error.code, 'LEGAL_HOLD_ACTIVE');
  assert.deepEqual(refused.error.details.holdIds, [hold.holdId]);
  send({ phase: 'held' });
  assert.equal((await signal('release')).port, target.port);
  const release = await call(holds + '/' + encodeURIComponent(hold.holdId) + '/release', 'POST',
    { reason: 'TEST isolated hold check completed' });
  assert.equal(release.holdId, hold.holdId);
  assert.equal(release.state, 'RELEASED');
  assert.equal(release.releasedBy, principalId);
  assert.equal(release.releasedIdentityAssurance, 'OIDC_VERIFIED');
  await plan();
  const receipt = await call('/dev/v1/erasures', 'POST', command, 201);
  assert.equal(receipt.requestedBy, principalId);
  assert.equal(receipt.erasureId, key);
  assert.equal(receipt.rootArtifactId, artifactId);
  assert.equal(receipt.phase, 'COMPLETED');
  assert.ok(receipt.items.some(item => item.kind === 'S3_OBJECT' && item.digests.includes(sha256)));
  send({ phase: 'completed' });
  target = await signal('restarted');
  token = await signIn(owner);
  await context();
  assert.deepEqual(await call('/dev/v1/erasures/' + key), receipt);
  assert.deepEqual(await call('/dev/v1/erasures', 'POST', command, 201), receipt);
  const denied = await call('/dev/v1/artifacts/' + artifactId + '/content', 'GET', undefined, 410);
  assert.equal(denied.error.code, 'ARTIFACT_ERASED');
  assert.equal(denied.error.details.erasureId, key);
  send({ phase: 'confirmed' });
}
try {
  await run();
} catch (error) {
  console.error('J-26 failed during ' + step + ' (' + error.name + ')');
  process.exitCode = 1;
} finally {
  channel.close();
  process.stdin.destroy();
}
