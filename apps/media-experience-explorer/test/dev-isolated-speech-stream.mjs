// Run only in the disposable J-26 target with an explicitly scoped stock voice grant.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { verifyStream } from './speech-stream-verification.mjs';

const env = process.env;
const channel = createInterface({ input: process.stdin });
const lines = channel[Symbol.asyncIterator]();
const send = value => process.stdout.write(JSON.stringify(value) + '\n');
let stage = 'owner';
async function signal(phase) {
  const value = JSON.parse((await lines.next()).value);
  assert.equal(value.phase, phase);
  assert.equal(value.container, env.MEDIA_J26_DISPOSABLE_ID);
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
  let target = await signal('fresh');
  let token = await signIn(owner);
  const headers = () => ({ Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
    'Content-Type': 'application/json' });
  const url = path => 'http://127.0.0.1:' + target.port + path;
  const request = (path, body, method = 'POST') => fetch(url(path), { method, headers: headers(),
    body: body === undefined ? undefined : JSON.stringify(body), redirect: 'error', signal: AbortSignal.timeout(210000) });
  async function json(path, body, status, method = 'POST') {
    const response = await request(path, body, method);
    assert.equal(response.status, status, path);
    return response.json();
  }
  async function context() {
    assert.equal((await json('/dev/v1/context', undefined, 200, 'GET')).principalId, env.MEDIA_J26_PRINCIPAL);
    const selected = await request('/api/v1/workspace-context', { workspaceId: env.MEDIA_J26_WORKSPACE }, 'PUT');
    assert.equal(selected.status, 204);
  }
  await context();
  stage = 'stock synthesis';
  const synthesis = { requestId: 'j26-stream-' + randomUUID(), text: 'Ready.', voice: 'af_heart',
    locale: 'en-US', speakingRate: 1.0 };
  const result = await json('/dev/v1/speech/syntheses', synthesis, 201);
  const artifact = result.artifact;
  assert.equal(result.lineage.voice, 'af_heart');
  const query = new URLSearchParams({ versionId: artifact.artifactVersionId, version: 'sha256:' + artifact.sha256 });
  const content = await fetch(url('/dev/v1/artifacts/' + artifact.artifactId + '/content?' + query), {
    headers: { ...headers(), Range: 'bytes=0-' + (artifact.sizeBytes - 1) }, signal: AbortSignal.timeout(30000) });
  assert.equal(content.status, 206);
  const wav = Buffer.from(await content.arrayBuffer());
  // Discard the stream before its final acknowledgement and recover only by the same request identity.
  const interrupted = await request('/dev/v1/speech/syntheses/stream/replay', synthesis);
  assert.equal(interrupted.status, 200);
  const reader = interrupted.body.getReader();
  assert.equal((await reader.read()).done, false);
  await reader.cancel();
  send({ phase: 'speech-created', artifactId: artifact.artifactId, sha256: artifact.sha256, requestId: synthesis.requestId });
  stage = 'restart and replay';
  target = await signal('speech-restarted');
  token = await signIn(owner);
  await context();
  const stream = async () => {
    const response = await request('/dev/v1/speech/syntheses/stream/replay', synthesis);
    if (response.status === 429) {
      const error = await response.json();
      assert.equal(error.error.code, 'RENDER_CAPACITY_EXHAUSTED');
      return false;
    }
    if (response.status !== 200) {
      const body = await response.json().catch(() => null);
      const code = body?.error?.code;
      console.error('Unexpected replay response HTTP ' + response.status + ' code=' +
        (typeof code === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/u.test(code) ? code : 'UNAVAILABLE'));
    }
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /application\/x-ndjson/u);
    verifyStream(await response.text(), wav, artifact);
    return true;
  };
  const outcomes = [];
  for (const clients of [1, 16, 64]) {
    const batch = await Promise.all(Array.from({ length: clients }, stream));
    assert.ok(batch.some(Boolean));
    const refused = batch.filter(ok => !ok).length;
    // Retry only the explicit pre-effect capacity refusals, preserving the exact identity.
    for (let i = 0; i < refused; i++) {
      let ok = false;
      for (let attempt = 0; attempt < 5 && !ok; attempt++) {
        await delay(1000);
        ok = await stream();
      }
      assert.equal(ok, true);
    }
    outcomes.push({ clients, completed: clients - refused, capacityRefused: refused, recovered: refused });
  }
  stage = 'denial';
  for (const [change, code] of [[{ locale: 'zz-ZZ' }, 'LOCALE_NOT_ADMITTED'], [{ voice: 'zz_fake' }, 'VOICE_NOT_ADMITTED']]) {
    const denied = await json('/dev/v1/speech/syntheses', { ...synthesis, ...change, requestId: 'j26-denied-' + randomUUID() }, 422);
    assert.equal(denied.error.code, code);
  }
  send({ phase: 'speech-tested', outcomes });
  stage = 'erase';
  await signal('speech-erase');
  const receipt = await json('/dev/v1/erasures', { artifactId: artifact.artifactId,
    erasureId: 'erase-' + synthesis.requestId, confirm: true, expectedArtifactCount: 1 }, 201);
  assert.equal(receipt.phase, 'COMPLETED');
  assert.ok(receipt.items.some(item => item.kind === 'LOCAL_SPOOL_ENTRY' && item.digests.includes(artifact.sha256)));
  const denied = await json('/dev/v1/artifacts/' + artifact.artifactId + '/content', undefined, 410, 'GET');
  assert.equal(denied.error.code, 'ARTIFACT_ERASED');
  wav.fill(0);
  send({ phase: 'speech-erased' });
}
try { await run(); }
catch (error) {
  // Keep assertion values and response bodies out of logs. Locations identify the failing check.
  const locations = String(error.stack || '').split('\n').filter(line => /^\s+at /u.test(line)).slice(0, 4);
  console.error('Speech stream check failed during ' + stage + ' (' + error.name + ')\n' + locations.join('\n'));
  process.exitCode = 1;
}
finally { channel.close(); process.stdin.destroy(); }
