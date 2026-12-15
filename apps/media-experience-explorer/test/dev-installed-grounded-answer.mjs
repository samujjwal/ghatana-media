// J-06 uses the installed loopback target only. The browser never sends owner
// credentials to Media and the authorization code never leaves this process.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { chromium } from 'playwright';

const issuer = 'http://127.0.0.1:18180/realms/ghatana-media';
const redirect = 'http://127.0.0.1:4178/dev-project-timeline.html';
const client = 'ghatana-media-explorer';
const sha = data => createHash('sha256').update(data).digest('hex');
const nonce = () => randomBytes(32).toString('base64url');
const media = 'http://127.0.0.1:18090';
const answers = '/dev/v1/grounded-answers';
let step = 'configuration';

async function signIn(owner) {
  step = 'owner PKCE';
  const verifier = nonce();
  const state = nonce();
  const query = new URLSearchParams({
    client_id: client, redirect_uri: redirect, response_type: 'code', scope: 'openid', state,
    code_challenge: createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256',
  });
  const browser = await chromium.launch({ headless: true });
  try {
    const page = await browser.newPage({ serviceWorkers: 'block' });
    let callback;
    await page.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin === new URL(issuer).origin) {
        // Playwright does not route every hop of an HTTP redirect chain. Consume
        // the issuer's callback locally before it can reach another loopback process.
        if (route.request().isNavigationRequest() && route.request().method() === 'POST') {
          const response = await route.fetch({ maxRedirects: 0 });
          const location = response.headers().location;
          if (location && [302, 303].includes(response.status())) {
            const next = new URL(location, issuer);
            if (next.origin + next.pathname === redirect) {
              callback = next.searchParams;
              return route.fulfill({ status: 200, contentType: 'text/plain', body: 'Signed in' });
            }
            return route.abort();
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
    const params = callback;
    assert.ok(params);
    assert.equal(params.get('state'), state);
    assert.ok(params.get('code'));
    const response = await fetch(issuer + '/protocol/openid-connect/token', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15000),
      body: new URLSearchParams({ grant_type: 'authorization_code', client_id: client, redirect_uri: redirect,
        code: params.get('code'), code_verifier: verifier }),
    });
    assert.equal(response.status, 200);
    const { access_token: token } = await response.json();
    const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
    assert.equal(claims.iss, issuer);
    assert.equal(claims.sub, owner.subject);
    assert.equal(claims.tenant_id, owner.tenant);
    return token;
  } finally {
    await browser.close();
  }
}

function validateDocument(document, source, request, frames) {
  step = 'source and evidence binding';
  assert.equal(document.requestId, request.requestId);
  assert.equal(document.question, request.question);
  assert.equal(document.evidenceCompleteness, 'COMPLETE');
  for (const name of ['artifactId', 'artifactVersionId', 'sha256']) assert.equal(document.source[name], source[name]);
  assert.deepEqual(document.children.map(child => child.kind).sort(), ['DOCUMENT_INTELLIGENCE', 'STT', 'VISION']);
  for (const child of document.children) {
    assert.equal(child.status, 'COMPLETED');
    assert.ok(child.evidenceCount > 0);
  }
  const items = new Map(document.evidence.map(item => [item.evidenceId, item]));
  assert.equal(items.size, document.evidence.length);
  const text = document.evidence.filter(item => item.kind === 'FRAME_TEXT');
  assert.ok(text.length > 0);
  for (const item of text) {
    assert.match(item.origin, /^Document Intelligence\/ghatana\.paddleocr@/u);
    assert.ok(item.text.trim());
    const frame = frames.frames[item.frame.frameNumber];
    assert.equal(item.frame.ptsTicks, frame.pts);
    assert.equal(item.frame.timebase, frames.streams[0].time_base);
    assert.equal(item.startMicros, Math.round(Number(frame.pts_time) * 1e6));
    assert.equal(item.endMicros, item.startMicros);
    assert.equal(item.frame.width, frame.width);
    assert.equal(item.frame.height, frame.height);
    const { x, y, width, height } = item.box;
    assert.ok(x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= frame.width && y + height <= frame.height);
  }
  step = 'cross-modal citations';
  const cited = new Set();
  for (const claim of document.answer.claims) {
    assert.equal(claim.status, 'GROUNDED');
    assert.ok(claim.evidenceIds.length);
    for (const id of claim.evidenceIds) {
      assert.ok(document.evidenceOffered.includes(id));
      cited.add(items.get(id).kind);
    }
  }
  assert.ok(cited.has('FRAME_TEXT') && cited.has('TRANSCRIPT_SEGMENT') && (cited.has('FRAME') || cited.has('FRAME_OBJECT')));
}

async function run() {
  const env = process.env;
  const owner = JSON.parse(readFileSync(env.MEDIA_J06_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, env.MEDIA_J06_OWNER_USERNAME);
  const sourceFile = 'test-fixtures/journeys/J-06/tears-of-steel-cross-modal-v1/prepared/tears-of-steel-dialogue-and-credit-roll.mp4';
  const bytes = readFileSync(sourceFile);
  const digest = sha(bytes);
  assert.equal(digest, '93dca2e12921689b681dbb21fc761fb852b1753279171a992ce848e2789f24f7');
  const frames = JSON.parse(execFileSync(env.MEDIA_DEV_RENDER_FFPROBE, ['-v', 'error', '-select_streams', 'v:0',
    '-show_entries', 'stream=time_base:frame=pts,pts_time,width,height', '-of', 'json', sourceFile],
  { maxBuffer: 4 * 1024 * 1024, timeout: 60000 }));
  const workspaceId = env.MEDIA_J06_WORKSPACE;
  let token = await signIn(owner);
  async function call(path, method = 'GET', data, status = 200, extra = {}, raw = false) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    const binary = Buffer.isBuffer(data);
    const response = await fetch(media + path, { method, redirect: 'error', signal: AbortSignal.timeout(1200000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? data : JSON.stringify(data) });
    if (![status].flat().includes(response.status)) {
      step += ' HTTP ' + response.status;
      throw new Error('unexpected response');
    }
    if (raw) return Buffer.from(await response.arrayBuffer());
    if (status !== 204) return response.json();
  }
  const select = () => call('/api/v1/workspace-context', 'PUT', { workspaceId }, 204);
  await select();
  const prepare = process.argv[2] === '--prepare-source';
  let source;
  if (prepare) {
    // Reuse a durable upload and project on interruption. Never issue performer consent here.
    const key = 'j06-' + sha(workspaceId + ':' + digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      selectedAuthorizedWorkspaceId: workspaceId, title: 'Tears of Steel grounding', requestId: key }, [200, 201]);
    const uploads = '/api/v1/artifacts/uploads';
    const session = await call(uploads, 'POST', {
      tenantId: owner.tenant, principalId: env.MEDIA_J06_PRINCIPAL, fileName: sourceFile.split('/').at(-1),
      contentType: 'video/mp4', expectedSizeBytes: bytes.length, expectedSha256: digest,
      classification: 'INTERNAL', retention: 'P30D', metadata: {},
    }, 201, { 'Idempotency-Key': key });
    assert.equal(session.expectedSha256, digest);
    const upload = uploads + '/' + encodeURIComponent(session.uploadId);
    const chunkSize = 1024 * 1024;
    let index = session.nextChunkIndex;
    assert.equal(session.bytesReceived, Math.min(index * chunkSize, bytes.length));
    for (let offset = session.bytesReceived; offset < bytes.length; offset += chunkSize) {
      const chunk = bytes.subarray(offset, offset + chunkSize);
      await call(upload + '/chunks/' + index++, 'PUT', chunk, 200, { 'X-Chunk-SHA256': sha(chunk) });
    }
    const artifact = await call(upload + '/complete', 'POST', undefined, 201);
    assert.equal(artifact.sha256, digest);
    source = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId) + '/source-artifacts/'
      + encodeURIComponent(artifact.artifactId) + '/metadata');
    assert.equal(source.artifactId, artifact.artifactId);
    assert.equal(source.sha256, digest);
    assert.ok(source.artifactVersionId);
  } else {
    const status = await call(answers + '/status');
    step = 'installed DI configuration';
    assert.equal(status.documentIntelligence.status, 'CONFIGURED');
    // A fresh upload would have a different identity from the one bound to consent.
    source = { artifactId: env.MEDIA_J06_SOURCE_ID, artifactVersionId: env.MEDIA_J06_SOURCE_VERSION, sha256: digest };
  }
  const id = encodeURIComponent(source.artifactId);
  const sourceQuery = new URLSearchParams({ versionId: source.artifactVersionId, version: 'sha256:' + digest });
  const sourceDigest = createHash('sha256');
  for (let offset = 0; offset < bytes.length; offset += 4 * 1024 * 1024) {
    const end = Math.min(offset + 4 * 1024 * 1024, bytes.length) - 1;
    const chunk = await call('/dev/v1/artifacts/' + id + '/content?' + sourceQuery, 'GET', undefined, 206,
      { Range: 'bytes=' + offset + '-' + end }, true);
    assert.equal(chunk.length, end - offset + 1);
    sourceDigest.update(chunk);
  }
  assert.equal(sourceDigest.digest('hex'), digest);
  const rights = await call('/dev/v1/rights/artifacts/' + id + '/versions/' + encodeURIComponent(source.artifactVersionId) + '/attestations');
  assert.equal(rights.processingAdmissionByPurpose['grounded-answer'].verdict, 'ADMITTED');
  assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
    && a.artifactId === source.artifactId && a.artifactVersionId === source.artifactVersionId
    && a.licenseProvenance.catalogEntryId === 'blender-tears-of-steel-j06-cross-modal-source'));
  if (prepare) {
    console.log(JSON.stringify({ artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
      sha256: digest }));
    return;
  }
  const request = { requestId: randomUUID(), artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
    question: 'What is said, what is visible and what text is printed? Cite speech, frame and on-screen text separately.',
    allowPartial: false, language: 'en' };
  const answer = await call(answers, 'POST', request, 201);
  assert.equal(answer.replayed, false);
  assert.equal(answer.admission.verdict, 'ADMITTED');
  validateDocument(answer.document, source, request, frames);
  // CPU OCR, speech and vision may outlive the original short-lived access token.
  token = await signIn(owner);
  await select();
  const output = answer.artifact;
  assert.equal(output.artifactId, answer.outputId);
  const content = async () => {
    const query = new URLSearchParams({ versionId: output.artifactVersionId, version: 'sha256:' + output.sha256 });
    const result = await call('/dev/v1/artifacts/' + encodeURIComponent(answer.outputId) + '/content?' + query,
      'GET', undefined, 200, {}, true);
    assert.equal(sha(result), output.sha256);
    assert.deepEqual(JSON.parse(result), answer.document);
  };
  await content();
  step = 'restart selected launcher';
  execFileSync('python3', ['deploy/local-dev/stack.py', '--state-dir', env.MEDIA_LOCAL_DEV_HOME, 'restart-j06-media'],
    { timeout: 320000, stdio: 'ignore' });
  token = await signIn(owner);
  await select();
  for (const reopened of [await call(answers + '/' + encodeURIComponent(answer.outputId)), await call(answers, 'POST', request)]) {
    assert.deepEqual(reopened.document, answer.document);
    assert.deepEqual(reopened.artifact, output);
    assert.deepEqual(reopened.lineage, answer.lineage);
    assert.equal(reopened.replayed, true);
  }
  await content();
}
run().catch(() => {
  console.error('J-06 installed check failed at ' + step);
  process.exitCode = 1;
});
