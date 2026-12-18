/** Canonical video capture recovery against an already authorized DEV source and consent. */
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { lstat, open, readFile, realpath, rename, unlink } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { session } from './capture-video-owner.mjs';

const id = value => {
  assert.ok(typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(value), 'Invalid identity');
  return value;
};
const sha = value => createHash('sha256').update(value).digest('hex');

export function checkReceipt(receipt, sequence, cursor) {
  assert.equal(receipt.disposition, 'ACKNOWLEDGED', 'Frame is not acknowledged');
  assert.equal(receipt.sequence, sequence, 'Receipt sequence changed');
  assert.equal(receipt.sourceCursor, String(cursor), 'Receipt cursor changed');
  assert.ok(Number.isSafeInteger(receipt.sessionVersion) && receipt.sessionVersion > 0, 'Invalid receipt version');
}

export function checkCommittedReceipt(receipt, previous, sequence, cursor) {
  checkReceipt(previous, sequence, cursor);
  checkReceipt(receipt, sequence, cursor);
  // The endpoint reports the current session version, which can advance on reconnect and capture.
  assert.ok(receipt.sessionVersion >= previous.sessionVersion, 'Session version regressed');
}

export async function connectCheckpointed(state, persist, connect) {
  assert.equal(state.pending, null, 'An ambiguous operation requires manual recovery');
  state.pending = 'connect';
  await persist(state);
  const result = await connect();
  state.pending = null;
  await persist(state);
  return result;
}

async function privateRead(file) {
  assert.equal(await realpath(file), file, 'Checkpoint path must be canonical');
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const stat = await handle.stat();
    assert.ok(stat.isFile() && stat.uid === process.getuid() && !(stat.mode & 0o077), 'Unsafe checkpoint');
    return JSON.parse(await handle.readFile('utf8'));
  } finally { await handle.close(); }
}
async function save(file, value, create = false) {
  assert.equal(await realpath(dirname(file)), dirname(file));
  const temp = create ? file : file + '.' + randomBytes(12).toString('hex');
  const handle = await open(temp, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
  try { await handle.writeFile(JSON.stringify(value) + '\n'); await handle.sync(); }
  finally { await handle.close(); }
  if (!create) {
    try { await privateRead(file); await rename(temp, file); }
    finally { await unlink(temp).catch(() => {}); }
  }
  const dir = await open(dirname(file), constants.O_RDONLY);
  try { await dir.sync(); } finally { await dir.close(); }
}

async function run() {
  const [mode, indexFile, checkpointFile, consentId, revoke] = process.argv.slice(2);
  assert.ok(['start', 'finish'].includes(mode) && resolve(indexFile) === indexFile
    && resolve(checkpointFile) === checkpointFile, 'Invalid arguments');
  id(consentId);
  if (mode === 'finish') assert.equal(revoke, '--revoke-dedicated-consent', 'Explicit consent revocation authorization required');
  const indexBytes = await readFile(indexFile);
  const index = JSON.parse(indexBytes);
  assert.equal(index.schemaVersion, 'media.capture.source-index.v3');
  assert.equal(index.sources.length, 1);
  const source = index.sources[0];
  assert.equal(source.kind, 'VIDEO');
  assert.equal(source.sealed, true);
  assert.equal(source.sequenceStart, 0);
  assert.ok(Array.isArray(source.frames) && source.frames.length >= 2 && source.frames.length <= 10000);
  assert.ok(Number.isSafeInteger(source.firstCursor) && source.firstCursor >= 0
    && Number.isSafeInteger(source.firstCursor + source.frames.length));
  const { call, owner, workspace } = await session();
  const principal = id(process.env.MEDIA_CAPTURE_PRINCIPAL);
  assert.equal(source.tenant, owner.tenant);
  assert.equal(source.principal, principal);
  assert.equal(source.workspace, workspace);
  assert.equal(source.purpose, 'capture');
  const binding = { tenant: owner.tenant, principal, workspace, source: id(source.source), version: id(source.version),
    clock: id(source.clockEpoch), indexSha256: sha(indexBytes), consentId };
  const consent = await call('/api/v1/consents/' + encodeURIComponent(consentId));
  assert.equal(consent.tenantId, owner.tenant);
  assert.equal(consent.principalId, principal);
  assert.equal(consent.consentId, consentId);
  assert.deepEqual(consent.purposes, ['capture'], 'A dedicated capture consent is required');
  assert.deepEqual(consent.allowedRegions, ['local']);
  assert.equal(consent.externalProcessingAllowed, false);
  assert.equal(consent.biometricProcessingAllowed, false);
  assert.equal(consent.revokedAt, null);
  assert.ok(consent.expiresAt && Date.parse(consent.expiresAt) > Date.now(), 'A current expiring consent is required');
  const baseFor = state => '/api/v1/streams/' + encodeURIComponent(id(state.sessionId));
  const streamCall = (state, suffix, method = 'GET', expected = 200) => call(baseFor(state) + suffix,
    method, undefined, expected, { 'X-Stream-Token': state.token });
  const receipt = async (state, seq) => {
    const value = await streamCall(state, '/capture/' + seq + '/receipt');
    checkReceipt(value, seq, source.firstCursor + seq);
    return value;
  };
  const pull = async state => {
    const seq = state.receipts.length;
    assert.ok(seq < source.frames.length);
    // An interrupted mutation remains pending and must never be automatically replayed.
    state.pending = 'capture/' + seq;
    await save(checkpointFile, state);
    const result = await streamCall(state, '/capture/' + seq, 'POST');
    const last = seq + 1 === source.frames.length;
    assert.equal(result.disposition, last ? 'EOS' : 'ACCEPTED');
    assert.equal(result.acknowledgedFrames, 1, 'Configure the video batch limit to one');
    assert.equal(result.lastSourceCursor, String(source.firstCursor + seq));
    if (!last) state.receipts.push(await receipt(state, seq));
    else {
      const terminal = await streamCall(state, '/terminal/' + source.frames.length + '/receipt');
      assert.equal(terminal.frameOutcome, 'EOS_ACKNOWLEDGED');
      assert.equal(terminal.sequence, source.frames.length);
      state.terminal = terminal;
    }
    state.pending = null;
    await save(checkpointFile, state);
  };
  if (mode === 'start') {
    const state = { schema: 'media.dev.j29-capture-recovery.v1', binding, pending: 'open', receipts: [] };
    await save(checkpointFile, state, true);
    const opened = await call('/api/v1/streams/capture', 'POST', { tenantId: owner.tenant, principalId: principal,
      correlationId: 'j29-' + randomBytes(12).toString('hex'), streamKind: 'VIDEO', providerHint: 'local-stream-diagnostic',
      maximumBufferedBytes: source.frames.reduce((n, frame) => n + frame.length, 1), leaseDuration: 'PT10M', metadata: {},
      clockDomainRef: source.clockEpoch, governanceContext: { consentId, purpose: 'capture', classification: 'INTERNAL',
        residency: 'local', allowedRegions: ['local'], externalProcessingAllowed: false, retentionPolicy: 'none',
        providerRetentionAllowed: false, biometricProcessingAllowed: false } }, 201);
    state.sessionId = id(opened.session.sessionId);
    assert.ok(typeof opened.connectionToken === 'string' && opened.connectionToken.length > 0);
    state.token = opened.connectionToken;
    state.pending = null;
    await save(checkpointFile, state);
    await connectCheckpointed(state, value => save(checkpointFile, value), () => streamCall(state, '/connect', 'POST'));
    await pull(state);
    assert.equal(state.receipts.length, 1);
    console.log(JSON.stringify({ outcome: 'CHECKPOINTED', sessionId: state.sessionId, frames: 1 }));
  } else {
    const state = await privateRead(checkpointFile);
    assert.equal(state.schema, 'media.dev.j29-capture-recovery.v1');
    assert.deepEqual(state.binding, binding, 'Capture binding changed');
    assert.equal(state.pending, null, 'An ambiguous operation requires manual recovery');
    assert.equal(state.receipts.length, 1, 'Expected the initial single-frame checkpoint');
    assert.deepEqual(await receipt(state, 0), state.receipts[0], 'Committed receipt changed across restart');
    const before = await streamCall(state, '');
    assert.equal(before.lastSequence, 0);
    await connectCheckpointed(state, value => save(checkpointFile, value), async () => {
      const connected = await streamCall(state, '/connect', 'POST');
      assert.ok(connected.reconnectCount > before.reconnectCount, 'Reconnect was not recorded');
    });
    while (!state.terminal) await pull(state);
    // Reconcile the complete committed interval before revoking disclosure authority.
    for (let seq = 0; seq < state.receipts.length; seq++) {
      checkCommittedReceipt(await receipt(state, seq), state.receipts[seq], seq, source.firstCursor + seq);
    }
    assert.equal(state.receipts.length, source.frames.length - 1, 'Committed interval is incomplete');
    const terminal = await streamCall(state, '/terminal/' + source.frames.length + '/receipt');
    for (const field of ['sequence', 'attemptId', 'frameOutcome', 'receiptSessionVersion', 'acknowledgementRevision']) {
      assert.equal(terminal[field], state.terminal[field], 'Terminal receipt changed: ' + field);
    }
    assert.ok(terminal.currentSessionVersion >= state.terminal.currentSessionVersion, 'Session version regressed');
    state.pending = 'revoke';
    await save(checkpointFile, state);
    const revoked = await call('/api/v1/consents/' + encodeURIComponent(consentId), 'DELETE', undefined, 200,
      { 'If-Match': '"' + consent.version + '"', 'Idempotency-Key': 'j29-revoke-' + randomBytes(12).toString('hex') });
    assert.equal(revoked.outcome, 'CONSENT_REVOKED');
    await streamCall(state, '/terminal/' + source.frames.length + '/receipt', 'GET', 403);
    state.pending = null;
    state.revoked = true;
    await save(checkpointFile, state);
    console.log(JSON.stringify({ outcome: 'DRAINED_AND_REVOKED', sessionId: state.sessionId,
      frames: source.frames.length, terminal: 'EOS_ACKNOWLEDGED' }));
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  run().catch(error => { console.error(String(error.message).slice(0, 256)); process.exitCode = 1; });
}
