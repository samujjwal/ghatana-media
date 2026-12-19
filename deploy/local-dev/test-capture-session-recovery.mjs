import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { activeGrant, checkCaptureSession, checkReceipt, checkCommittedReceipt, checkTerminal, connectCheckpointed,
  pinnedVideo, revokeCheckpointed, runRecovery, videoBufferBytes } from './capture-session-recovery.mjs';

test('reserves the exact payload plus each canonical video header and the EOS header', () => {
  assert.equal(videoBufferBytes([{ length: 15 }, { length: 19 }]), 15 + 19 + 3 * 17);
  assert.equal(videoBufferBytes([{ length: 1_073_741_824 - 34 }]), 1_073_741_824);
  for (const length of [0, 1.1, -1, '42', 1_073_741_824 - 33, Number.MAX_SAFE_INTEGER]) {
    assert.throws(() => videoBufferBytes([{ length }]));
  }
});

test('checks the staged source digest, video identity, clock and sequence before sign-in', () => {
  const source = { source: 'asset', version: 'version', clockEpoch: 'clock', kind: 'VIDEO', sealed: true,
    sequenceStart: 0, firstCursor: 10, frames: [{ length: 20 }, { length: 21 }] };
  const bytes = Buffer.from(JSON.stringify({ schemaVersion: 'media.capture.source-index.v3', sources: [source] }));
  const pins = { MEDIA_CAPTURE_SOURCE_INDEX_SHA256: createHash('sha256').update(bytes).digest('hex'),
    MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF: 'asset', MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_VERSION: 'version',
    MEDIA_CAPTURE_GRPC_VIDEO_CLOCK_EPOCH: 'clock' };
  assert.deepEqual(pinnedVideo(bytes, pins), source);
  for (const name of Object.keys(pins)) assert.throws(() => pinnedVideo(bytes, { ...pins, [name]: 'changed' }));
});

test('requires a complete terminal receipt for a successful EOS', () => {
  const terminal = { sequence: 4, attemptId: 'eos-4', frameOutcome: 'EOS_ACKNOWLEDGED',
    receiptSessionVersion: 6, currentSessionVersion: 7, acknowledgementRevision: 5,
    sessionState: 'DRAINING', sessionFinality: 'NONE' };
  checkTerminal(terminal, 4);
  checkTerminal({ ...terminal, sessionState: 'CLOSED', sessionFinality: 'FINAL_ACKNOWLEDGED' }, 4);
  for (const field of Object.keys(terminal)) assert.throws(() => checkTerminal({ ...terminal, [field]: undefined }, 4));
  for (const change of [{ sessionState: 'FAILED' }, { sessionFinality: 'UNKNOWN' }, { attemptId: 'x\ny' },
    { sequence: 3 }, { receiptSessionVersion: 8 }, { acknowledgementRevision: 0 }, { currentSessionVersion: '7' }]) {
    assert.throws(() => checkTerminal({ ...terminal, ...change }, 4));
  }
});

function dedicatedConsent() {
  const now = Date.now();
  const consent = { tenantId: 'tenant', principalId: 'principal', consentId: 'dedicated', purposes: ['capture'],
    allowedRegions: ['local'], externalProcessingAllowed: false, biometricProcessingAllowed: false, version: 3,
    grantedAt: new Date(now - 60000).toISOString(), expiresAt: new Date(now + 60000).toISOString(), revokedAt: null };
  const binding = { tenant: 'tenant', principal: 'principal', consentId: 'dedicated' };
  binding.grant = activeGrant(consent, binding, now);
  const state = { binding, pending: null };
  const revoked = { ...consent, version: 4, revokedAt: new Date(now).toISOString() };
  return { consent, revoked, state };
}

function captureSession(binding) {
  return { tenantId: binding.tenant, principalId: binding.principal, sessionId: 'session', streamKind: 'VIDEO',
    providerId: 'local-stream-diagnostic', maximumBufferedBytes: 100, state: 'CONNECTED', lastSequence: 0,
    version: 4, reconnectCount: 1, acknowledgementRevision: 2, finality: 'NONE',
    leaseExpiresAt: new Date(Date.now() + 60000).toISOString(),
    metadata: { 'governance.consentId': binding.consentId, 'governance.purpose': 'capture',
      'governance.externalProcessingAllowed': false, 'governance.biometricProcessingAllowed': false,
      'capture.grpc.clockDomainRef': binding.clock,
      'capture.grpc.versionDigest': createHash('sha256').update(binding.version).digest('hex') } };
}

test('the current host session must match the exact source, owner, scope, grant and lease', () => {
  const { state } = dedicatedConsent();
  state.sessionId = 'session';
  state.binding.version = 'version';
  state.binding.clock = 'clock';
  const current = captureSession(state.binding);
  const check = view => checkCaptureSession(view, state, 100, 0, ['CONNECTED', 'DEGRADED']);
  check(current);
  check({ ...current, state: 'DEGRADED' });
  assert.throws(() => checkCaptureSession({ ...current, metadata: { ...current.metadata, 'capture.grpc.clockDomainRef': undefined } },
    { ...state, binding: { ...state.binding, clock: undefined } }, 100, 0, ['CONNECTED']));
  for (const key of Object.keys(current)) assert.throws(() => check({ ...current, [key]: undefined }));
  for (const key of Object.keys(current.metadata)) {
    assert.throws(() => check({ ...current, metadata: { ...current.metadata, [key]: 'wrong' } }));
  }
  for (const change of [{ leaseExpiresAt: new Date(0).toISOString() }, { version: '4' }, { reconnectCount: -1 },
    { lastSequence: 1 }, { maximumBufferedBytes: 101 }, { finality: 'UNKNOWN' }, { sessionId: 'foreign' }]) {
    assert.throws(() => check({ ...current, ...change }));
  }
});

test('recovery binds each read to a single prefix, preserving ambiguity and withholding later effects', async t => {
  const root = await mkdtemp(join(tmpdir(), 'media-j29-recovery-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const source = { kind: 'VIDEO', sealed: true, sequenceStart: 0, firstCursor: 20, source: 'asset', version: 'version',
    tenant: 'tenant', principal: 'principal', workspace: 'workspace', purpose: 'capture', clockEpoch: 'clock',
    frames: [{ length: 10 }, { length: 11 }, { length: 11 }] };
  const index = join(root, 'index.json');
  const bytes = Buffer.from(JSON.stringify({ schemaVersion: 'media.capture.source-index.v3', sources: [source] }));
  await writeFile(index, bytes);
  const pins = { MEDIA_CAPTURE_SOURCE_INDEX_SHA256: createHash('sha256').update(bytes).digest('hex'),
    MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF: source.source, MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_VERSION: source.version,
    MEDIA_CAPTURE_GRPC_VIDEO_CLOCK_EPOCH: source.clockEpoch, MEDIA_CAPTURE_PRINCIPAL: source.principal };
  for (const [key, value] of Object.entries(pins)) {
    const prior = process.env[key];
    process.env[key] = value;
    t.after(() => { if (prior === undefined) delete process.env[key]; else process.env[key] = prior; });
  }
  for (const failure of ['lost-open', 'wrong-session', 'double-connect', 'mixed-prefix', 'stale-terminal', 'ok']) {
    const checkpoint = join(root, failure);
    const { consent, revoked, state } = dedicatedConsent();
    const session = { ...captureSession({ ...state.binding, version: source.version, clock: source.clockEpoch }), state: 'OPEN',
      version: 1, lastSequence: -1, reconnectCount: 0, acknowledgementRevision: 0 };
    let revocations = 0, pulls = 0;
    const call = async (path, method = 'GET', body, expected, headers) => {
      if (path === '/api/v1/consents/dedicated') {
        if (method === 'DELETE') {
          revocations++;
          return { ...revoked, requestId: headers['Idempotency-Key'], outcome: 'CONSENT_REVOKED' };
        }
        return revocations ? revoked : consent;
      }
      if (path === '/api/v1/streams/capture') {
        const saved = JSON.parse(await readFile(checkpoint, 'utf8'));
        assert.equal(saved.pending, 'open');
        assert.match(saved.correlationId, /^j29-[0-9a-f]{24}$/u);
        assert.equal(saved.correlationId, body.correlationId);
        if (failure === 'lost-open') throw new Error('lost open response');
        return { session: { ...session }, connectionToken: 'test-stream' };
      }
      assert.equal(headers['X-Stream-Token'], 'test-stream');
      const base = '/api/v1/streams/session';
      assert.ok(path.startsWith(base));
      const suffix = path.slice(base.length);
      if (!suffix) return { ...session, sessionId: failure === 'wrong-session' ? 'other' : 'session' };
      if (suffix === '/connect') {
        session.state = 'CONNECTED';
        session.version++; session.acknowledgementRevision++;
        session.reconnectCount += session.reconnectCount && failure === 'double-connect' ? 2 : 1;
        return { ...session };
      }
      if (expected === 403) return {};
      if (suffix === '/terminal/3/receipt') {
        return { sequence: 3, attemptId: 'terminal', frameOutcome: 'EOS_ACKNOWLEDGED',
          receiptSessionVersion: failure === 'stale-terminal' ? session.version - 2 : session.version,
          currentSessionVersion: session.version, acknowledgementRevision: session.acknowledgementRevision,
          sessionState: 'DRAINING', sessionFinality: 'NONE' };
      }
      const sequence = Number(suffix.split('/')[2]);
      if (method === 'POST') {
        assert.equal(sequence, pulls++);
        session.lastSequence = sequence;
        session.version += 2; session.acknowledgementRevision++;
        return { disposition: sequence === 2 ? 'EOS' : 'ACCEPTED', acknowledgedFrames: 1,
          lastSourceCursor: String(20 + sequence) };
      }
      const mixed = failure === 'mixed-prefix' && session.lastSequence === 1 && sequence === 0;
      return { disposition: 'ACKNOWLEDGED', sequence, sourceCursor: String(20 + sequence),
        sessionVersion: session.version + (mixed ? 1 : 0) };
    };
    const authenticate = async () => ({ call, owner: { tenant: source.tenant }, workspace: source.workspace });
    const args = [index, checkpoint, consent.consentId];
    const start = runRecovery(['start', ...args], authenticate);
    if (failure === 'lost-open') {
      await assert.rejects(start, /lost open response/u);
      await assert.rejects(runRecovery(['finish', ...args, '--revoke-dedicated-consent'], authenticate), /manual recovery/u);
      assert.equal(pulls, 0);
      assert.equal(revocations, 0);
      continue;
    }
    await start;
    const finish = runRecovery(['finish', ...args, '--revoke-dedicated-consent'], authenticate);
    if (failure === 'ok') await finish;
    else await assert.rejects(finish);
    const saved = JSON.parse(await readFile(checkpoint, 'utf8'));
    assert.equal(revocations, failure === 'ok' ? 1 : 0);
    assert.equal(pulls, { 'wrong-session': 1, 'double-connect': 1, 'mixed-prefix': 2, 'stale-terminal': 3, ok: 3 }[failure]);
    if (failure === 'double-connect') assert.equal(saved.pending, 'connect');
    if (failure === 'stale-terminal') assert.equal(saved.pending, 'capture/2');
    if (failure === 'ok') assert.equal(saved.revoked, true);
  }
});

test('never revokes a replaced, expired, broadened or malformed grant', async () => {
  const { consent, state } = dedicatedConsent();
  for (const change of [{ version: 4 }, { version: '3' }, { version: Number.MAX_SAFE_INTEGER },
    { principalId: 'other' }, { tenantId: 'other' }, { consentId: 'other' }, { purposes: ['capture', 'share'] },
    { allowedRegions: ['remote'] }, { externalProcessingAllowed: true }, { biometricProcessingAllowed: true },
    { revokedAt: consent.grantedAt }, { grantedAt: consent.expiresAt }, { grantedAt: '2025-01-01T00:00:00Z' },
    { expiresAt: null }, { expiresAt: consent.grantedAt }, { expiresAt: '2100-01-01T00:00:00Z' }]) {
    const calls = [];
    await assert.rejects(revokeCheckpointed(state, async () => calls.push('write'), async (_, method = 'GET') => {
      calls.push(method);
      return { ...consent, ...change };
    }));
    assert.deepEqual(calls, ['GET']);
    assert.equal(state.pending, null);
  }
});

test('persists a version-bound request before revocation and requires durable exact readback', async () => {
  for (const failure of ['checkpoint', 'lost', 'request', 'version', 'stale', 'principal', null]) {
    const { consent, revoked, state } = dedicatedConsent();
    const steps = [];
    let saved;
    const operation = revokeCheckpointed(state, async value => {
      steps.push('save');
      if (failure === 'checkpoint') throw new Error('disk');
      saved = structuredClone(value);
    }, async (path, method = 'GET', body, expected, headers) => {
      assert.equal(path, '/api/v1/consents/dedicated');
      steps.push(method);
      if (steps.length === 1) return consent;
      if (method === 'DELETE') {
        assert.equal(saved.pending, 'revoke');
        assert.equal(headers['If-Match'], '"3"');
        assert.equal(headers['Idempotency-Key'], saved.revocationRequestId);
        if (failure === 'lost') throw new Error('lost response');
        return { ...revoked, outcome: 'CONSENT_REVOKED', version: failure === 'version' ? 5 : 4,
          requestId: failure === 'request' ? 'other' : saved.revocationRequestId };
      }
      return failure === 'stale' ? consent : failure === 'principal' ? { ...revoked, principalId: 'other' } : revoked;
    });
    if (failure) await assert.rejects(operation);
    else await operation;
    assert.equal(state.pending, 'revoke');
    const count = failure === 'checkpoint' ? 2 : ['lost', 'request', 'version'].includes(failure) ? 3 : 4;
    assert.deepEqual(steps, ['GET', 'save', 'DELETE', 'GET'].slice(0, count));
    await assert.rejects(revokeCheckpointed(state, () => {}, () => {}), /manual recovery/u);
  }
});

test('accepts only the exact committed frame position', () => {
  const receipt = { disposition: 'ACKNOWLEDGED', sequence: 0, sourceCursor: '1000', sessionVersion: 2 };
  checkReceipt(receipt, 0, 1000);
  for (const change of [{ disposition: 'UNKNOWN' }, { sequence: 1 }, { sourceCursor: '1001' },
    { sessionVersion: 0 }, { sessionVersion: '2' }]) {
    assert.throws(() => checkReceipt({ ...receipt, ...change }, 0, 1000));
  }
});

test('reconciles exact committed positions without accepting a regressed session', () => {
  const previous = { disposition: 'ACKNOWLEDGED', sequence: 2, sourceCursor: '1002', sessionVersion: 4 };
  checkCommittedReceipt({ ...previous, sessionVersion: 7 }, previous, 2, 1002);
  for (const change of [{ sequence: 3 }, { sourceCursor: '1003' }, { disposition: 'UNKNOWN' },
    { sessionVersion: 3 }]) {
    assert.throws(() => checkCommittedReceipt({ ...previous, ...change }, previous, 2, 1002));
  }
});

test('checkpoints connect before dispatch and preserves ambiguity on failure', async () => {
  const state = { pending: null };
  const writes = [];
  const persist = async value => { writes.push(value.pending); };
  assert.equal(await connectCheckpointed(state, persist, async () => {
    assert.deepEqual(writes, ['connect']);
    return 'connected';
  }), 'connected');
  assert.deepEqual(writes, ['connect', null]);
  await assert.rejects(connectCheckpointed(state, persist, async () => { throw new Error('lost response'); }));
  assert.equal(state.pending, 'connect');
  await assert.rejects(connectCheckpointed(state, persist, async () => { throw new Error('must not dispatch'); }),
    /manual recovery/u);
});

test('does not dispatch connect if its checkpoint cannot be persisted', async () => {
  let dispatched = false;
  await assert.rejects(connectCheckpointed({ pending: null }, async () => { throw new Error('disk'); },
    async () => { dispatched = true; }), /disk/u);
  assert.equal(dispatched, false);
});
