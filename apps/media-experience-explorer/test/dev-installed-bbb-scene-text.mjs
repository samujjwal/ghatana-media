// A6 checks authenticated DI readback on a pre-existing licensed source.
// Observations are model outputs, not ground truth. Never upload, grant, restart or retry.
import assert from 'node:assert/strict';
import { postGrounded } from './installed-grounded-http.mjs';
import { createHash, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const env = process.env;
const digest = 'f8130cdbccae06da5267122719ad1a919fbbcb461f1334bd396c4599f4bf7e43';
let step = 'owner selection';

async function verify() {
  assert.equal(env.MEDIA_A6_SOURCE_SHA, digest);
  const owner = JSON.parse(readFileSync(env.MEDIA_A6_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, env.MEDIA_A6_OWNER_USERNAME);
  const artifactId = env.MEDIA_A6_SOURCE_ID;
  const artifactVersionId = env.MEDIA_A6_SOURCE_VERSION;
  const id = encodeURIComponent(artifactId);
  step = 'owner PKCE';
  const token = await signIn(owner);
  async function call(path, method = 'GET', data, status = 200, binary = false) {
    const headers = { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' };
    const response = method === 'POST' && path === '/dev/v1/grounded-answers'
      ? await postGrounded(headers, JSON.stringify(data))
      : await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(1200000),
      headers,
      body: JSON.stringify(data),
    });
    if (response.status !== status) {
      step += ' HTTP ' + response.status;
      const error = (await response.json().catch(() => ({})))?.error;
      const code = error?.code;
      const reason = error?.details?.children?.[0]?.reason;
      if (typeof reason === 'string' && /^[A-Z_]{1,100}$/u.test(reason)) step += ' ' + reason;
      if (typeof code === 'string' && /^[A-Z_]{1,80}$/u.test(code)) step += ' ' + code;
      throw new Error();
    }
    if (binary) return Buffer.from(await response.arrayBuffer());
    if (status !== 204) return response.json();
  }
  step = 'workspace';
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_A6_WORKSPACE }, 204);
  const answers = '/dev/v1/grounded-answers';
  step = 'installed DI binding';
  assert.equal((await call(answers + '/status')).documentIntelligence.status, 'CONFIGURED');
  step = 'exact verified license';
  const rights = await call('/dev/v1/rights/artifacts/' + id + '/versions/' + encodeURIComponent(artifactVersionId)
    + '/attestations');
  assert.equal(rights.processingAdmissionByPurpose['grounded-answer'].verdict, 'ADMITTED');
  assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
    && a.artifactId === artifactId && a.artifactVersionId === artifactVersionId
    && a.licenseProvenance.catalogEntryId === 'blender-big-buck-bunny-j19-degraded-source'));
  step = 'immutable source bytes';
  const query = new URLSearchParams({ versionId: artifactVersionId, version: 'sha256:' + digest });
  const source = await call('/dev/v1/artifacts/' + id + '/content?' + query, 'GET', undefined, 200, true);
  assert.equal(createHash('sha256').update(source).digest('hex'), digest);
  step = 'DI processing';
  const requestId = randomUUID();
  const result = await call(answers, 'POST', { requestId, artifactId, artifactVersionId,
    question: 'Is there any readable text in this silent animation excerpt?', language: 'en',
    allowPartial: false, sceneTextOnly: true }, 200);
  step = 'completed DI result';
  const { children, observations, ...sceneText } = result;
  assert.ok(Array.isArray(observations));
  assert.equal(children.length, 1);
  const [di] = children;
  assert.equal(di.kind, 'DOCUMENT_INTELLIGENCE');
  assert.equal(di.status, 'COMPLETED');
  assert.equal(di.evidenceCount, observations.length);
  assert.equal(di.droppedEvidenceItems, 0);
  assert.deepEqual(di.model, { providerRef: 'ghatana.paddleocr', providerVersion: '0.1.0',
    modelRef: 'PP-OCRv5-en', modelVersion: 'PP-OCRv5-local-en', workerCapabilityVersion: 'document-intelligence-worker.v1' });
  step = 'clock, source version and exact frame and PNG crop hashes';
  const frames = [[0, 0], [24, 1000], [47, 1958]].map(([ordinal, pts]) => {
    const hashes = env['MEDIA_A6_FRAME_' + ordinal];
    assert.match(hashes, /^[a-f0-9]{64}:[a-f0-9]{64}$/u);
    const [frameSha256, cropSha256] = hashes.split(':');
    return { ordinal, pts, timebase: '1/1000', ptsUs: pts * 1000, width: 640, height: 360, frameSha256, cropSha256 };
  });
  assert.deepEqual(sceneText, { scope: 'DEV_ONLY', requestId, artifactId, artifactVersionId, sha256: digest,
    roi: 'FULL_FRAME', frames });
  step = 'recognized text provenance and geometry';
  const seen = new Set();
  for (const item of observations) {
    assert.equal(item.kind, 'FRAME_TEXT');
    assert.equal(item.origin, 'Document Intelligence/ghatana.paddleocr@0.1.0/PP-OCRv5-en');
    assert.ok(item.text.trim() && item.evidenceId && !seen.has(item.evidenceId));
    seen.add(item.evidenceId);
    const frame = frames.find(f => f.ordinal === item.frame.frameNumber);
    assert.ok(frame);
    assert.deepEqual(item.frame, { frameNumber: frame.ordinal, ptsTicks: frame.pts,
      timebase: frame.timebase, width: frame.width, height: frame.height });
    assert.equal(item.startMicros, frame.ptsUs);
    assert.equal(item.endMicros, frame.ptsUs);
    const { x, y, width, height } = item.box;
    assert.ok([x, y, width, height].every(Number.isFinite));
    assert.ok(x >= 0 && y >= 0 && width >= 1 && height >= 1 && x + width <= frame.width && y + height <= frame.height);
  }
  // JSON object member order, including Java Map.of box coordinates, varies across JVMs.
  const ordered = (_, value) => value && typeof value === 'object' && !Array.isArray(value)
    ? Object.fromEntries(Object.keys(value).sort().map(key => [key, value[key]])) : value;
  console.log(JSON.stringify({ requestId, frames: frames.length, observations: observations.length,
    observationSha256: createHash('sha256').update(JSON.stringify(observations, ordered)).digest('hex') }));
}

verify().catch(() => {
  console.error('Installed BBB scene-text check failed at ' + step);
  process.exitCode = 1;
});
