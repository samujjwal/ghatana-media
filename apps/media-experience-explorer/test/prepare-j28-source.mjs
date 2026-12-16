import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const digest = '7dccafdfc201094f785f58109762cac571be4bf26d8e5d72dc77fc75b5f5ab1e';
const catalogId = 'media-verified-generated-j28-sphere-v1';
const file = 'examples/media-reference-pack/j28-generated-sphere-v1/prepared/sphere.mp4';

async function run() {
  const owner = JSON.parse(readFileSync(process.env.MEDIA_J28_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, process.env.MEDIA_J28_OWNER_USERNAME);
  const bytes = readFileSync(file);
  assert.equal(sha(bytes), digest);
  const token = await signIn(owner);
  const base = 'http://127.0.0.1:18090';
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    const binary = Buffer.isBuffer(body);
    const response = await fetch(base + path, { method, redirect: 'error', signal: AbortSignal.timeout(60000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body) });
    assert.ok([expected].flat().includes(response.status),
      method + ' ' + path.split('/').slice(0, 4).join('/') + ' HTTP ' + response.status);
    if (response.status === 204) return null;
    return path.includes('/content?') ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: process.env.MEDIA_J28_WORKSPACE }, 204);
  let artifactId = process.env.MEDIA_J28_SOURCE_ID;
  let artifactVersionId = process.env.MEDIA_J28_SOURCE_VERSION;
  if (process.argv[2] === '--upload') {
    const key = 'j28-' + sha(process.env.MEDIA_J28_WORKSPACE + ':' + digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      selectedAuthorizedWorkspaceId: process.env.MEDIA_J28_WORKSPACE, title: 'Generated spatial panorama', requestId: key,
    }, [200, 201]);
    assert.ok(project.projectId);
    const path = '/api/v1/artifacts/uploads';
    const session = await call(path, 'POST', { tenantId: owner.tenant, principalId: process.env.MEDIA_J28_PRINCIPAL,
      fileName: 'j28-sphere.mp4', contentType: 'video/mp4', expectedSizeBytes: bytes.length,
      expectedSha256: digest, classification: 'INTERNAL', retention: 'P30D', metadata: {},
    }, 201, { 'Idempotency-Key': key });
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
  if (process.argv[2] === '--register') {
    // The existing scoped registrar owns registration. Never send its credential to Media.
    const path = process.env.MEDIA_J28_REGISTRAR_SECRET_FILE;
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
    const registered = await call('/dev/v1/rights/license-registrations', 'POST', {
      catalogEntryId: catalogId, artifactId, artifactVersionId,
    }, [200, 201], { Authorization: 'Bearer ' + registrar });
    assert.equal(registered.artifactId, artifactId);
    assert.equal(registered.artifactVersionId, artifactVersionId);
    assert.equal(registered.contentSha256, digest);
  }
  if (['--verify', '--register'].includes(process.argv[2])) {
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifactId) + '/versions/'
      + encodeURIComponent(artifactVersionId) + '/attestations');
    for (const purpose of ['media.spatial.export', 'media.interactive.demo']) {
      assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED', purpose);
    }
    assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
      && a.licenseProvenance.catalogEntryId === catalogId));
  }
  console.log(JSON.stringify({ artifactId, artifactVersionId, sha256: digest }));
}

run().catch(error => { console.error('J28 source preparation failed:', error.message); process.exitCode = 1; });
