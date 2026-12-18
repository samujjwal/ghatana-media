import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync } from 'node:fs';
import { client, issuer, mediaOrigin, signIn } from './installed-owner-pkce.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const digest = '6cd1f1a3b2cc861e15d644c8461bbbd178797f776a61c7fc1146937f24ed9538';
const catalogId = 'open-images-dog-tracking-268f2cec5f170637-v1';
const file = 'examples/media-reference-pack/open-images-dog-tracking-dev-v1/video.mp4';

async function run() {
  const owner = JSON.parse(readFileSync(process.env.MEDIA_J05_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, process.env.MEDIA_J05_OWNER_USERNAME);
  const bytes = readFileSync(file);
  assert.equal(sha(bytes), digest);
  const token = await signIn(owner);
  const base = mediaOrigin;
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    const binary = Buffer.isBuffer(body);
    const response = await fetch(base + path, { method, redirect: 'error', signal: AbortSignal.timeout(60000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body) });
    if (![expected].flat().includes(response.status)) {
      const code = (await response.json().catch(() => null))?.error?.code;
      const route = path.startsWith('/api/v1/artifacts/uploads/')
        ? '/api/v1/artifacts/uploads/:id/' + path.split('/').slice(6).join('/')
        : path.split('/').slice(0, 5).join('/');
      throw new Error(method + ' ' + route + ' HTTP ' + response.status
        + (typeof code === 'string' && /^[A-Z_]+$/u.test(code) ? ' ' + code : ''));
    }
    if (response.status === 204) return null;
    return path.includes('/content?') ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: process.env.MEDIA_J05_WORKSPACE }, 204);
  let artifactId = process.env.MEDIA_J05_SOURCE_ID;
  let artifactVersionId = process.env.MEDIA_J05_SOURCE_VERSION;
  if (['--upload', '--requalify'].includes(process.argv[2])) {
    const key = 'j05-' + sha(process.env.MEDIA_J05_WORKSPACE + ':' + digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      selectedAuthorizedWorkspaceId: process.env.MEDIA_J05_WORKSPACE, title: 'J-05 licensed dog tracking source', requestId: key,
    }, [200, 201]);
    assert.ok(project.projectId);
    const path = '/api/v1/artifacts/uploads';
    const session = await call(path, 'POST', { tenantId: owner.tenant, principalId: process.env.MEDIA_J05_PRINCIPAL,
      fileName: 'j05-dog-tracking.mp4', contentType: 'video/mp4', expectedSizeBytes: bytes.length,
      expectedSha256: digest, classification: 'INTERNAL',
      retention: process.argv[2] === '--requalify' ? 'PT1H' : 'P30D', metadata: {},
    }, 201, { 'Idempotency-Key': process.argv[2] === '--requalify' ? key + '-requalification' : key });
    const upload = path + '/' + encodeURIComponent(session.uploadId);
    assert.equal(session.expectedSha256, digest);
    assert.ok([0, 1].includes(session.nextChunkIndex));
    assert.equal(session.bytesReceived, session.nextChunkIndex === 0 ? 0 : bytes.length);
    if (session.nextChunkIndex === 0) {
      await call(upload + '/chunks/0', 'PUT', bytes, 200, { 'X-Chunk-SHA256': digest });
    }
    const artifact = await call(upload + '/complete', 'POST', undefined, 201);
    assert.equal(artifact.sha256, digest);
    artifactId = artifact.artifactId;
    const metadata = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId) + '/source-artifacts/'
      + encodeURIComponent(artifactId) + '/metadata');
    assert.equal(metadata.artifactId, artifactId);
    artifactVersionId = metadata.artifactVersionId;
  }
  assert.ok(artifactId && artifactVersionId);
  const query = new URLSearchParams({ versionId: artifactVersionId, version: 'sha256:' + digest });
  const actual = await call('/dev/v1/artifacts/' + encodeURIComponent(artifactId) + '/content?' + query,
    'GET', undefined, 206, { Range: 'bytes=0-' + (bytes.length - 1) });
  assert.equal(sha(actual), digest);
  if (['--register', '--revoke'].includes(process.argv[2])) {
    // The existing scoped registrar owns registration. Never send its credential to Media.
    const path = process.env.MEDIA_J05_REGISTRAR_SECRET_FILE;
    const stat = lstatSync(path);
    assert.ok(stat.isFile() && (stat.mode & 0o077) === 0, 'private registrar credential required');
    const auth = await fetch(issuer + '/protocol/openid-connect/token', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15000),
      body: new URLSearchParams({ grant_type: 'client_credentials', client_id: 'media-license-source-registrar',
        client_secret: readFileSync(path, 'utf8').trim() }),
    });
    assert.equal(auth.status, 200, 'scoped registrar authentication');
    const registrar = (await auth.json()).access_token;
    assert.ok(typeof registrar === 'string' && registrar.length > 16);
    if (process.argv[2] === '--register') {
      const registered = await call('/dev/v1/rights/license-registrations', 'POST', {
        catalogEntryId: catalogId, artifactId, artifactVersionId,
      }, [200, 201], { Authorization: 'Bearer ' + registrar });
      assert.equal(registered.artifactId, artifactId);
      assert.equal(registered.artifactVersionId, artifactVersionId);
      assert.equal(registered.contentSha256, digest);
    } else {
      const path = '/dev/v1/rights/artifacts/' + encodeURIComponent(artifactId) + '/versions/'
        + encodeURIComponent(artifactVersionId) + '/attestations';
      const rights = await call(path);
      assert.equal(rights.processingAdmissionByPurpose['vision.track'].verdict, 'ADMITTED');
      const matches = rights.attestations.filter(a => a.origin === 'VERIFIED_LICENSE'
        && a.artifactId === artifactId && a.artifactVersionId === artifactVersionId
        && a.contentSha256 === digest && a.licenseProvenance?.catalogEntryId === catalogId);
      assert.equal(matches.length, 1, 'one exact J-05 license is required');
      assert.equal(matches[0].revocation, null);
      assert.deepEqual(rights.processingAdmissionByPurpose['vision.track'].attestationIds,
        [matches[0].attestationId], 'only the dedicated license may admit this source');
      const revoked = await call('/dev/v1/rights/license-registrations/'
        + encodeURIComponent(matches[0].attestationId) + '/revoke', 'POST',
        { reason: 'J-05 installed DEV tracking rights-revocation verification' }, 200,
        { Authorization: 'Bearer ' + registrar });
      assert.equal(revoked.attestationId, matches[0].attestationId);
      assert.equal(revoked.status, 'REVOKED');
      const after = await call(path);
      assert.equal(after.processingAdmissionByPurpose['vision.track'].verdict, 'REVOKED');
    }
  }
  if (['--verify', '--register'].includes(process.argv[2])) {
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifactId) + '/versions/'
      + encodeURIComponent(artifactVersionId) + '/attestations');
    for (const purpose of ['vision.track']) {
      assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED', purpose);
    }
    assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
      && a.licenseProvenance.catalogEntryId === catalogId));
  }
  console.log(JSON.stringify({ artifactId, artifactVersionId, sha256: digest }));
}

run().catch(error => { console.error('J05 source preparation failed:', error.message); process.exitCode = 1; });
