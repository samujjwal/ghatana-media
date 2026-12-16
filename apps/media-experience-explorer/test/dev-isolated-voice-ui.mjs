// Bridge a real isolated OIDC owner to the existing hosted voice-browser check.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { readFileSync, realpathSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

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

async function browserCheck(port, token) {
  const app = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const vite = realpathSync(resolve(app, 'node_modules/vite/bin/vite.js'));
  const playwright = realpathSync(resolve(app, 'node_modules/playwright/index.mjs'));
  const viteVersion = JSON.parse(readFileSync(resolve(dirname(vite), '../package.json'), 'utf8')).version;
  const script = resolve(app, 'test/dev-voice-synthesis-live-browser.mjs');
  const child = spawn(process.execPath, [script], { env: { ...env, MEDIA_DEV_VOICE_BROWSER_TOKEN: token,
    MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(port), MEDIA_DEV_VITE_BINARY: vite,
    MEDIA_DEV_VITE_VERSION: viteVersion, MEDIA_DEV_PLAYWRIGHT_MODULE: playwright,
    MEDIA_DEV_VOICE_BROWSER_STOCK_VOICE: 'af_heart', MEDIA_DEV_VOICE_BROWSER_SAFE_DIAGNOSTICS: 'true',
    PLAYWRIGHT_BROWSERS_PATH: env.PLAYWRIGHT_BROWSERS_PATH || '/tmp/ghatana-playwright-browsers' },
    stdio: ['ignore', 'pipe', 'pipe'] });
  let output = '', size = 0;
  const timeout = setTimeout(() => child.kill('SIGTERM'), 300000);
  child.stdout.on('data', chunk => {
    size += chunk.length;
    if (size > 65536) child.kill('SIGTERM');
    else output += chunk.toString('utf8');
  });
  // Browser diagnostics may contain UI input. Keep them out of the result stream.
  let diagnostics = '';
  child.stderr.setEncoding('utf8').on('data', chunk => {
    if (diagnostics.length < 4096) diagnostics += chunk.slice(0, 4096 - diagnostics.length);
  });
  try {
    const exit = await new Promise((resolveExit, reject) => {
      child.once('error', reject);
      child.once('close', resolveExit);
    });
    const checkpoint = /VOICE_BROWSER_CHECKPOINT ([a-z-]+) (AssertionError|TimeoutError|Error)/u.exec(diagnostics);
    if (exit !== 0 && checkpoint) console.error('Hosted voice browser checkpoint ' + checkpoint[1] + ' (' + checkpoint[2] + ')');
    assert.equal(exit, 0, 'hosted voice browser check failed');
    return JSON.parse(output.trim());
  } finally { clearTimeout(timeout); }
}

async function run() {
  const owner = JSON.parse(readFileSync(env.MEDIA_J26_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.username, env.MEDIA_J26_OWNER_USERNAME);
  let target = await signal('fresh');
  let token = await signIn(owner);
  const headers = () => ({ Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant });
  async function context() {
    const base = 'http://127.0.0.1:' + target.port;
    const identity = await fetch(base + '/dev/v1/context', { headers: headers() });
    assert.equal(identity.status, 200);
    assert.equal((await identity.json()).principalId, env.MEDIA_J26_PRINCIPAL);
    const workspace = await fetch(base + '/api/v1/workspace-context', { method: 'PUT',
      headers: { ...headers(), 'Content-Type': 'application/json' }, body: JSON.stringify({ workspaceId: env.MEDIA_J26_WORKSPACE }) });
    assert.equal(workspace.status, 204);
  }
  await context();
  stage = 'hosted browser';
  const result = await browserCheck(target.port, token);
  assert.equal(result.event, 'synthesized');
  assert.ok(result.playbackSeconds > 0.2);
  assert.equal(result.clips.length, 2);
  assert.notEqual(result.clips[0].artifactId, result.clips[1].artifactId);
  // A generated stock clip has no person-consent statement. Exercise the real
  // refusal boundary without creating any consent or further audio artifacts.
  stage = 'voice authorization denials';
  const clip = result.clips[0];
  assert.match(clip.artifactId, /^[a-f0-9-]{36}$/u);
  assert.match(clip.artifactVersionId, /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
  const reference = { artifactId: clip.artifactId, artifactVersionId: clip.artifactVersionId };
  for (const [change, statuses, codes] of [
    [{ locale: 'zz-ZZ' }, [422], ['LOCALE_NOT_ADMITTED']],
    [{ voice: 'unknown_voice' }, [422], ['VOICE_NOT_ADMITTED']],
    [{ voice: 'am_michael' }, [422], ['VOICE_NOT_ADMITTED']],
    [{ voiceReference: reference }, [403, 422], ['RIGHTS_DECISION_DENIED', 'RIGHTS_AUTHORITY_UNAVAILABLE']],
    [{ likenessReference: reference }, [403, 422], ['RIGHTS_DECISION_DENIED', 'RIGHTS_AUTHORITY_UNAVAILABLE']],
  ]) {
    const response = await fetch('http://127.0.0.1:' + target.port + '/dev/v1/speech/syntheses', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { ...headers(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ requestId: 'j04-denied-' + randomUUID(), text: 'Stock voice check.',
        voice: 'af_heart', locale: 'en-US', ...change }),
    });
    assert.ok(statuses.includes(response.status), 'unauthorized voice request must be refused');
    assert.ok(codes.includes((await response.json()).error.code), 'unexpected voice refusal');
  }
  send({ phase: 'voice-tested', clips: result.clips });
  stage = 'restart readback';
  target = await signal('voice-restarted');
  token = await signIn(owner);
  await context();
  for (const clip of result.clips) {
    assert.match(clip.artifactId, /^[a-f0-9-]{36}$/u);
    assert.match(clip.sha256, /^[a-f0-9]{64}$/u);
    const query = new URLSearchParams({ versionId: clip.artifactVersionId, version: 'sha256:' + clip.sha256 });
    const response = await fetch('http://127.0.0.1:' + target.port + '/dev/v1/artifacts/' + clip.artifactId
      + '/content?' + query, { headers: headers(), signal: AbortSignal.timeout(30000) });
    assert.equal(response.status, 200);
    const bytes = Buffer.from(await response.arrayBuffer());
    assert.equal(bytes.toString('ascii', 0, 4), 'RIFF');
    assert.equal(createHash('sha256').update(bytes).digest('hex'), clip.sha256);
    const erased = await fetch('http://127.0.0.1:' + target.port + '/dev/v1/erasures', { method: 'POST',
      headers: { ...headers(), 'Content-Type': 'application/json' }, signal: AbortSignal.timeout(30000),
      body: JSON.stringify({ artifactId: clip.artifactId, erasureId: 'erase-' + clip.requestId,
        confirm: true, expectedArtifactCount: 1 }) });
    assert.equal(erased.status, 201);
    assert.equal((await erased.json()).phase, 'COMPLETED');
    bytes.fill(0);
  }
  send({ phase: 'voice-reopened' });
}
try { await run(); }
catch (error) { console.error('Isolated voice UI failed during ' + stage + ' (' + error.name + ')'); process.exitCode = 1; }
finally { channel.close(); process.stdin.destroy(); }
