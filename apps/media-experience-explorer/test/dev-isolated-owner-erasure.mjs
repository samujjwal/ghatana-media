// Only run through verify_j26.py. Inputs are generated noise, a pinned CC0 reference and optional stock speech.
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
      method, redirect: 'error', signal: AbortSignal.timeout(path === '/dev/v1/speech/syntheses' ? 210000 : 30000),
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
  assert.equal((await signal('revoke-license')).port, target.port);
  const reference = readFileSync(env.MEDIA_J26_LICENSE_SOURCE);
  const referenceSha = createHash('sha256').update(reference).digest('hex');
  assert.equal(referenceSha, '4b79d476123db27bbac38735fa59e8dbb13b4ad8317317990650a21851484a4e');
  const licenseKey = 'j26-license-' + randomUUID();
  const licensedUpload = await call(uploads, 'POST', { tenantId: owner.tenant, principalId,
    fileName: licenseKey + '.wav', contentType: 'audio/wav', expectedSizeBytes: reference.length,
    expectedSha256: referenceSha, classification: 'INTERNAL', retention: 'P1D', metadata: {} },
  201, { 'Idempotency-Key': licenseKey });
  assert.equal(licensedUpload.bytesReceived, 0);
  const licensedPath = uploads + '/' + encodeURIComponent(licensedUpload.uploadId);
  await call(licensedPath + '/chunks/0', 'PUT', reference, 200, { 'X-Chunk-SHA256': referenceSha });
  const licensed = await call(licensedPath + '/complete', 'POST', undefined, 201);
  assert.equal(licensed.sha256, referenceSha);
  assert.match(licensed.artifactId, /^[a-f0-9-]{36}$/u);
  send({ phase: 'license-uploaded', artifactId: licensed.artifactId, sha256: referenceSha });
  const { version: versionId } = await signal('license-version');
  assert.match(versionId, /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u);
  const rightsPath = '/dev/v1/rights/artifacts/' + encodeURIComponent(licensed.artifactId)
    + '/versions/' + encodeURIComponent(versionId) + '/attestations';
  const rights = await call(rightsPath);
  const catalogId = 'kenney-music-jingles-j07-clean-reference';
  const grant = rights.attestations.find(a => a.origin === 'VERIFIED_LICENSE'
    && a.contentSha256 === referenceSha && a.licenseProvenance?.catalogEntryId === catalogId);
  assert.ok(grant);
  assert.equal(rights.processingAdmissionByPurpose['audio.restore'].verdict, 'ADMITTED');
  // Create a real, licensed derivative through the canonical audio runtime.
  const restoreRequest = { requestId: 'j26-restore-' + randomUUID(), artifactId: licensed.artifactId,
    artifactVersionId: versionId, operations: { normalize: { targetLufs: -16 } } };
  const restored = await call('/dev/v1/audio/restorations', 'POST', restoreRequest, 201);
  assert.equal(restored.lineage.source.artifactId, licensed.artifactId);
  assert.equal(restored.lineage.source.artifactVersionId, versionId);
  const derivative = restored.artifact;
  assert.notEqual(derivative.artifactId, licensed.artifactId);
  const repeated = await call('/dev/v1/audio/restorations', 'POST', restoreRequest);
  assert.equal(repeated.artifact.artifactId, derivative.artifactId);
  assert.equal(repeated.replayed, true);
  const contentQuery = new URLSearchParams({ versionId: derivative.artifactVersionId,
    version: 'sha256:' + derivative.sha256 });
  const content = await fetch('http://127.0.0.1:' + target.port + '/dev/v1/artifacts/'
    + encodeURIComponent(derivative.artifactId) + '/content?' + contentQuery, {
    headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
      Range: 'bytes=0-' + (derivative.sizeBytes - 1) }, signal: AbortSignal.timeout(30000),
  });
  assert.equal(content.status, 206);
  assert.equal(createHash('sha256').update(Buffer.from(await content.arrayBuffer())).digest('hex'), derivative.sha256);
  send({ phase: 'license-derived', artifactId: licensed.artifactId, derivativeId: derivative.artifactId,
    derivativeSha256: derivative.sha256 });
  assert.equal((await signal('confirm-derived')).port, target.port);
  step = 'product registrar authentication';
  const secret = readFileSync(env.MEDIA_J26_REGISTRAR_SECRET_FILE, 'utf8').trim();
  const auth = await fetch(issuer + '/protocol/openid-connect/token', {
    method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15000),
    body: new URLSearchParams({ grant_type: 'client_credentials', client_id: 'media-license-registrar',
      client_secret: secret }),
  });
  assert.equal(auth.status, 200);
  const registrarToken = (await auth.json()).access_token;
  const revokePath = '/api/v1/rights/verified-license-registrations/' + encodeURIComponent(grant.attestationId) + '/revoke';
  const revokeBody = { catalogEntryId: catalogId, artifactId: licensed.artifactId,
    artifactVersionId: versionId, reason: 'Isolated J-26 rights revocation verification' };
  const registrarHeaders = { Authorization: 'Bearer ' + registrarToken };
  const revoked = await call(revokePath, 'POST', revokeBody, 200, registrarHeaders);
  assert.equal(revoked.status, 'REVOKED');
  assert.equal(revoked.contentSha256, referenceSha);
  assert.equal(revoked.artifactVersionId, versionId);
  assert.equal((await call(revokePath, 'POST', revokeBody, 200, registrarHeaders)).replayed, true);
  const revokedRights = await call(rightsPath);
  assert.notEqual(revokedRights.processingAdmissionByPurpose['audio.restore'].verdict, 'ADMITTED');
  send({ phase: 'license-revoked' });
  assert.equal((await signal('confirm-license-erasure')).port, target.port);
  const licensedPlan = await call('/dev/v1/erasure-plans/' + licensed.artifactId);
  assert.equal(licensedPlan.erasable, true);
  assert.equal(licensedPlan.artifactCount, 2);
  assert.deepEqual(new Set(licensedPlan.artifacts.map(a => a.artifactId)),
    new Set([licensed.artifactId, derivative.artifactId]));
  const childHold = await call(holds, 'POST', { artifactId: derivative.artifactId,
    requestId: 'child-hold-' + licenseKey, reason: 'TEST isolated derivative hold' }, 201);
  const blocked = await call('/dev/v1/erasures', 'POST', {
    artifactId: licensed.artifactId, erasureId: licenseKey, confirm: true, expectedArtifactCount: 2,
  }, 409);
  assert.equal(blocked.error.code, 'LEGAL_HOLD_ACTIVE');
  assert.ok(blocked.error.details.holdIds.includes(childHold.holdId));
  const released = await call(holds + '/' + encodeURIComponent(childHold.holdId) + '/release', 'POST',
    { reason: 'TEST isolated derivative hold completed' });
  assert.equal(released.state, 'RELEASED');
  const licensedReceipt = await call('/dev/v1/erasures', 'POST', {
    artifactId: licensed.artifactId, erasureId: licenseKey, confirm: true, expectedArtifactCount: 2,
  }, 201);
  assert.equal(licensedReceipt.phase, 'COMPLETED');
  const erasedLicense = await call('/dev/v1/artifacts/' + licensed.artifactId + '/content', 'GET', undefined, 410);
  assert.equal(erasedLicense.error.code, 'ARTIFACT_ERASED');
  const erasedDerivative = await call('/dev/v1/artifacts/' + derivative.artifactId + '/content', 'GET', undefined, 410);
  assert.equal(erasedDerivative.error.code, 'ARTIFACT_ERASED');
  send({ phase: 'license-erased' });
  if (env.MEDIA_J26_SPEECH_SPOOL !== 'true') return;
  assert.equal((await signal('speech-create')).port, target.port);
  // This is authored test text and a bundled stock voice. No voice reference or consent is asserted.
  const requestId = 'j26-speech-' + randomUUID();
  const synthesisRequest = { requestId, text: 'The isolated speech spool is ready for verification.',
    voice: 'af_heart', locale: 'en-US', speakingRate: 1.0 };
  const synth = await call('/dev/v1/speech/syntheses', 'POST', synthesisRequest, 201);
  assert.equal(synth.lineage.kind, 'LOCAL_TTS_AUDIO');
  assert.equal(synth.lineage.requestId, requestId);
  assert.equal(synth.lineage.voice, 'af_heart');
  assert.equal(synth.lineage.inputTextSha256, createHash('sha256').update(synthesisRequest.text).digest('hex'));
  assert.equal(synth.lineage.audio.voiceCloning, 'NOT_SUPPORTED');
  const audio = synth.artifact;
  const replay = await call('/dev/v1/speech/syntheses', 'POST', synthesisRequest);
  assert.equal(replay.replayed, true);
  assert.equal(replay.artifact.artifactId, audio.artifactId);
  const query = new URLSearchParams({ versionId: audio.artifactVersionId, version: 'sha256:' + audio.sha256 });
  const response = await fetch('http://127.0.0.1:' + target.port + '/dev/v1/artifacts/'
    + encodeURIComponent(audio.artifactId) + '/content?' + query, {
    headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
      Range: 'bytes=0-' + (audio.sizeBytes - 1) }, signal: AbortSignal.timeout(30000),
  });
  assert.equal(response.status, 206);
  const bytes = Buffer.from(await response.arrayBuffer());
  assert.equal(bytes.toString('ascii', 0, 4), 'RIFF');
  assert.equal(bytes.toString('ascii', 8, 12), 'WAVE');
  assert.equal(createHash('sha256').update(bytes).digest('hex'), audio.sha256);
  const spoolKey = createHash('sha256').update(['media-local', principalId, requestId].join('\0')).digest('hex');
  send({ phase: 'speech-created', artifactId: audio.artifactId, sha256: audio.sha256, requestId });
  assert.equal((await signal('speech-erase')).port, target.port);
  const erase = { artifactId: audio.artifactId, erasureId: 'erase-' + requestId, confirm: true, expectedArtifactCount: 1 };
  const speechReceipt = await call('/dev/v1/erasures', 'POST', erase, 201);
  assert.equal(speechReceipt.phase, 'COMPLETED');
  assert.equal(speechReceipt.requestedBy, principalId);
  assert.ok(speechReceipt.items.some(item => item.kind === 'LOCAL_SPOOL_ENTRY' && item.digests.includes(audio.sha256)));
  assert.ok(speechReceipt.items.some(item => item.kind === 'SPEECH_SPOOL_ABSENCE' && item.digests.includes(spoolKey)));
  assert.deepEqual(await call('/dev/v1/erasures/' + erase.erasureId), speechReceipt);
  assert.deepEqual(await call('/dev/v1/erasures', 'POST', erase, 201), speechReceipt);
  const erased = await call('/dev/v1/artifacts/' + audio.artifactId + '/content', 'GET', undefined, 410);
  assert.equal(erased.error.code, 'ARTIFACT_ERASED');
  bytes.fill(0);
  send({ phase: 'speech-erased' });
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
