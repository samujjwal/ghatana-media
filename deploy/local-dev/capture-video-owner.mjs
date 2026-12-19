/** Authenticated owner upload and readback. This client never creates rights or consent. */
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { createRequire } from 'node:module';
import { lstat, mkdtemp, readFile, realpath, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, isAbsolute, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { describeVideo, generateVideo } from './capture-video-source.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const id = value => {
  assert.ok(typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(value));
  return value;
};
// The existing installed owner flow uses PKCE. The target may have a port offset.
async function signIn(owner, issuer) {
  const require = createRequire(new URL('../../apps/media-experience-explorer/package.json', import.meta.url));
  const { chromium } = require('playwright');
  const redirect = 'http://127.0.0.1:4178/dev-project-timeline.html';
  const nonce = () => randomBytes(32).toString('base64url');
  const verifier = nonce(), state = nonce();
  const query = new URLSearchParams({ client_id: owner.clientId, redirect_uri: redirect, response_type: 'code',
    scope: 'openid', state, code_challenge: createHash('sha256').update(verifier).digest('base64url'),
    code_challenge_method: 'S256' });
  const browser = await chromium.launch({ headless: true,
    ...(process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE ? { executablePath: process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE } : {}) });
  try {
    const page = await browser.newPage({ serviceWorkers: 'block' });
    let callback;
    await page.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin === new URL(issuer).origin) {
        if (route.request().isNavigationRequest() && route.request().method() === 'POST') {
          const response = await route.fetch({ maxRedirects: 0 });
          if ([302, 303].includes(response.status()) && response.headers().location) {
            const next = new URL(response.headers().location, issuer);
            if (next.origin + next.pathname === redirect) {
              callback = next.searchParams;
              return route.fulfill({ status: 200, body: 'Signed in' });
            }
          }
          return route.fulfill({ response });
        }
        return route.continue();
      }
      if (url.origin + url.pathname === redirect) return route.fulfill({ status: 200, body: 'Signed in' });
      return route.abort();
    });
    await page.goto(issuer + '/protocol/openid-connect/auth?' + query);
    assert.equal(new URL(page.url()).origin, new URL(issuer).origin);
    await page.locator('#username').fill(owner.username);
    await page.locator('#password').fill(owner.password);
    await page.locator('#kc-login').click();
    await page.getByText('Signed in', { exact: true }).waitFor();
    assert.equal(callback?.get('state'), state);
    assert.ok(callback.get('code'));
    const response = await fetch(issuer + '/protocol/openid-connect/token', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15000),
      body: new URLSearchParams({ grant_type: 'authorization_code', client_id: owner.clientId,
        redirect_uri: redirect, code: callback.get('code'), code_verifier: verifier }),
    });
    assert.equal(response.status, 200);
    const { access_token: token } = await response.json();
    const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
    assert.equal(claims.iss, issuer);
    assert.equal(claims.sub, owner.subject);
    assert.equal(claims.tenant_id, owner.tenant);
    return token;
  } finally { await browser.close(); }
}
export async function session() {
  const file = process.env.MEDIA_CAPTURE_OWNER_FILE;
  assert.ok(file && isAbsolute(file) && await realpath(file) === file);
  const stat = await lstat(file);
  assert.ok(stat.isFile() && stat.uid === process.getuid() && (stat.mode & 0o077) === 0);
  const owner = JSON.parse(await readFile(file, 'utf8'));
  const issuer = process.env.MEDIA_CAPTURE_ISSUER;
  const origin = process.env.MEDIA_CAPTURE_MEDIA_ORIGIN;
  assert.match(issuer, /^http:\/\/127\.0\.0\.1:[0-9]+\/realms\/ghatana-media$/u);
  assert.match(origin, /^http:\/\/127\.0\.0\.1:[0-9]+$/u);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, 'ghatana-media-explorer');
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, process.env.MEDIA_CAPTURE_OWNER_USERNAME);
  const token = await signIn(owner, issuer);
  return selectWorkspace(owner, token, origin);
}

export async function selectWorkspace(owner, token, origin) {
  assert.match(origin, /^http:\/\/127\.0\.0\.1:[0-9]+$/u);
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    const binary = Buffer.isBuffer(body);
    const response = await fetch(origin + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(60000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body),
    });
    assert.ok([expected].flat().includes(response.status), 'Owner request failed with HTTP ' + response.status);
    if (method === 'DELETE' && path.startsWith('/api/v1/consents/') && response.status === 200) {
      assert.ok(response.headers.get('X-Media-Consent-Receipt')?.trim(), 'Missing consent receipt');
    }
    if (response.status === 204) return null;
    return path.includes('/content?') ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  const workspace = id(process.env.MEDIA_CAPTURE_WORKSPACE);
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: workspace }, 204);
  return { call, owner, workspace };
}

// Use the authenticated upload route. The DEV projection requires a loopback
// peer and therefore cannot be used through Docker's published port.
export async function registerGeneratedVideo(call, owner, workspace, principal, source) {
  const key = 'capture-video-' + sha(workspace + ':' + source.sha256);
  const { project } = await call('/dev/v1/projects', 'POST', {
    selectedAuthorizedWorkspaceId: workspace, title: 'Generated capture source', requestId: key,
  }, [200, 201]);
  const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant, principalId: principal,
    fileName: 'generated-capture.mp4', contentType: 'video/mp4', expectedSizeBytes: source.bytes.length,
    expectedSha256: source.sha256, classification: 'INTERNAL', retention: 'P7D', metadata: source.metadata,
  }, 201, { 'Idempotency-Key': key });
  assert.equal(upload.expectedSha256, source.sha256);
  assert.ok(upload.nextChunkIndex === 0 || upload.nextChunkIndex === 1);
  const path = '/api/v1/artifacts/uploads/' + encodeURIComponent(id(upload.uploadId));
  if (upload.nextChunkIndex === 0) {
    assert.equal(upload.bytesReceived, 0);
    await call(path + '/chunks/0', 'PUT', source.bytes, 200, { 'X-Chunk-SHA256': source.sha256 });
  } else assert.equal(upload.bytesReceived, source.bytes.length);
  const artifact = await call(path + '/complete', 'POST', undefined, 201);
  assert.equal(artifact.sha256, source.sha256);
  assert.equal(artifact.sizeBytes, source.bytes.length);
  assert.equal(artifact.contentType, 'video/mp4');
  assert.equal(artifact.principalId, principal);
  const metadata = await call('/dev/v1/projects/' + encodeURIComponent(id(project.projectId))
    + '/source-artifacts/' + encodeURIComponent(id(artifact.artifactId)) + '/metadata');
  assert.equal(metadata.sha256, source.sha256);
  assert.equal(metadata.sizeBytes, source.bytes.length);
  assert.equal(metadata.contentType, 'video/mp4');
  const artifactId = id(artifact.artifactId), version = id(metadata.artifactVersionId);
  const query = new URLSearchParams({ versionId: version, version: 'sha256:' + source.sha256 });
  const readback = await call('/dev/v1/artifacts/' + encodeURIComponent(artifactId) + '/content?' + query);
  assert.deepEqual(readback, source.bytes, 'Registered video bytes differ');
  return { artifactId, version,
    sha256: source.sha256, metadata: source.metadata };
}

async function main() {
  const [mode, file, ffprobe, ...args] = process.argv.slice(2);
  const source = await describeVideo(file, ffprobe);
  if (mode === 'measure') {
    assert.equal(args.length, 0, 'measure accepts only a file and ffprobe');
    console.log(JSON.stringify({ sha256: source.sha256, metadata: source.metadata }));
  } else if (mode === 'upload') {
    assert.equal(args.length, 1, 'upload requires the canonical FFmpeg executable');
    const manifest = JSON.parse(await readFile(join(dirname(file), 'manifest.json'), 'utf8'));
    assert.equal(manifest.schema, 'media.dev.generated-capture-video.v1');
    assert.equal(manifest.generator, 'ffmpeg-lavfi-testsrc2-mpeg4-no-b-v1');
    assert.equal(manifest.sha256, source.sha256);
    assert.deepEqual(manifest.metadata, source.metadata);
    // A manifest alone cannot establish how the source was generated. Reproduce the bytes
    // with the pinned executable before sending anything to the owner-authenticated API.
    const scratch = await mkdtemp(join(tmpdir(), 'media-capture-reproduce-'));
    try {
      const reproduced = await generateVideo(join(scratch, 'generated'), args[0], ffprobe);
      assert.deepEqual(reproduced, manifest, 'Generated source does not reproduce with the pinned FFmpeg');
    } finally { await rm(scratch, { recursive: true, force: true }); }
    const { call, owner, workspace } = await session();
    const principal = id(process.env.MEDIA_CAPTURE_PRINCIPAL);
    console.log(JSON.stringify(await registerGeneratedVideo(call, owner, workspace, principal, source)));
  } else if (mode === 'inspect') {
    assert.equal(args.length, 3, 'inspect requires artifact, version and purpose');
    const [artifact, version, purpose] = args.map(id);
    assert.match(purpose, /^[a-z][a-z0-9._:-]*$/u);
    const { call } = await session();
    const query = new URLSearchParams({ versionId: version, version: 'sha256:' + source.sha256 });
    const digest = createHash('sha256');
    for (let offset = 0; offset < source.bytes.length; offset += 4 * 1024 * 1024) {
      const end = Math.min(offset + 4 * 1024 * 1024, source.bytes.length) - 1;
      const content = await call('/dev/v1/artifacts/' + encodeURIComponent(artifact) + '/content?' + query,
        'GET', undefined, 206, { Range: 'bytes=' + offset + '-' + end });
      assert.equal(content.length, end - offset + 1);
      digest.update(content);
    }
    assert.equal(digest.digest('hex'), source.sha256, 'Registered source differs from the local file');
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifact) + '/versions/'
      + encodeURIComponent(version) + '/attestations');
    assert.equal(rights.admission?.PROCESSING?.verdict, 'ADMITTED', 'Current processing rights required');
    console.log(JSON.stringify({ sha256: source.sha256, metadata: source.metadata }));
  } else throw new Error('Use measure <video> <ffprobe>, upload <generated.mp4> <ffprobe> <ffmpeg> or inspect <video> <ffprobe> <artifact> <version> <purpose>');
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch(error => { console.error(String(error.message).slice(0, 256)); process.exitCode = 1; });
}
