/** Canonical video capture recovery against an already authorized DEV source and consent. */
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { open, readFile, realpath, rename, unlink } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { session } from './capture-video-owner.mjs';

const id = value => {
  assert.ok(typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(value), 'Invalid identity');
  return value;
};
const sha = value => createHash('sha256').update(value).digest('hex');

export function videoBufferBytes(frames) {
  // The diagnostic provider accounts for the entire canonical video wire
  // frame (sequence, key-frame flag, timestamp, payload length), including EOS.
  const header = 4 + 1 + 8 + 4;
  let bytes = header;
  for (const frame of frames) {
    assert.ok(Number.isSafeInteger(frame.length) && frame.length > 0, 'Invalid frame length');
    bytes += header + frame.length;
    assert.ok(bytes <= 1_073_741_824, 'Video exceeds the canonical session buffer');
  }
  return bytes;
}

export function pinnedVideo(indexBytes, env) {
  assert.equal(sha(indexBytes), env.MEDIA_CAPTURE_SOURCE_INDEX_SHA256, 'Capture index digest changed');
  const index = JSON.parse(indexBytes);
  assert.equal(index.schemaVersion, 'media.capture.source-index.v3');
  assert.ok(Array.isArray(index.sources) && index.sources.length === 1);
  const [source] = index.sources;
  assert.equal(source.kind, 'VIDEO');
  assert.equal(source.sealed, true);
  assert.equal(source.sequenceStart, 0);
  assert.equal(id(source.source), env.MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF);
  assert.equal(id(source.version), env.MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_VERSION);
  assert.equal(id(source.clockEpoch), env.MEDIA_CAPTURE_GRPC_VIDEO_CLOCK_EPOCH);
  assert.ok(Array.isArray(source.frames) && source.frames.length >= 2 && source.frames.length <= 10000);
  assert.ok(Number.isSafeInteger(source.firstCursor) && source.firstCursor >= 0
    && Number.isSafeInteger(source.firstCursor + source.frames.length));
  return source;
}

function consentRecord(value, binding) {
  assert.equal(value.tenantId, binding.tenant);
  assert.equal(value.principalId, binding.principal);
  assert.equal(value.consentId, binding.consentId);
  assert.deepEqual(value.purposes, ['capture'], 'A dedicated capture consent is required');
  assert.deepEqual(value.allowedRegions, ['local']);
  assert.equal(value.externalProcessingAllowed, false);
  assert.equal(value.biometricProcessingAllowed, false);
  assert.ok(Number.isSafeInteger(value.version) && value.version > 0, 'Invalid consent version');
  return { version: value.version, grantedAt: value.grantedAt, expiresAt: value.expiresAt, revokedAt: value.revokedAt };
}

export function activeGrant(value, binding, now = Date.now()) {
  const grant = consentRecord(value, binding);
  assert.equal(grant.revokedAt, null);
  assert.ok(grant.version < Number.MAX_SAFE_INTEGER && typeof grant.grantedAt === 'string'
    && Date.parse(grant.grantedAt) <= now && typeof grant.expiresAt === 'string'
    && Date.parse(grant.expiresAt) > now, 'A current expiring consent is required');
  return grant;
}

export async function revokeCheckpointed(state, persist, call) {
  assert.equal(state.pending, null, 'An ambiguous operation requires manual recovery');
  const { binding } = state;
  const path = '/api/v1/consents/' + encodeURIComponent(id(binding.consentId));
  const grant = activeGrant(await call(path), binding);
  assert.deepEqual(grant, binding.grant, 'Capture consent changed before revocation');
  state.pending = 'revoke';
  state.revocationRequestId = 'j29-revoke-' + sha(binding.consentId + ':' + grant.version);
  await persist(state);
  const revoked = await call(path, 'DELETE', undefined, 200, {
    'If-Match': '"' + grant.version + '"', 'Idempotency-Key': state.revocationRequestId });
  assert.equal(revoked.outcome, 'CONSENT_REVOKED');
  assert.equal(revoked.requestId, state.revocationRequestId);
  assert.ok(typeof revoked.revokedAt === 'string' && Date.parse(revoked.revokedAt) >= Date.parse(grant.grantedAt)
    && Date.parse(revoked.revokedAt) < Date.parse(grant.expiresAt), 'Revocation outside the grant');
  const expected = { ...grant, version: grant.version + 1, revokedAt: revoked.revokedAt };
  assert.deepEqual(consentRecord(revoked, binding), expected);
  assert.deepEqual(consentRecord(await call(path), binding), expected, 'Consent revocation was not confirmed');
  // Keep the revoke pending until the terminal endpoint also refuses disclosure.
}

export function checkTerminal(value, sequence) {
  assert.equal(value.sequence, sequence);
  assert.equal(value.frameOutcome, 'EOS_ACKNOWLEDGED');
  assert.ok(typeof value.attemptId === 'string' && value.attemptId.trim() && value.attemptId.length <= 128
    && !/\p{Cc}/u.test(value.attemptId), 'Invalid terminal attempt');
  for (const field of ['receiptSessionVersion', 'currentSessionVersion', 'acknowledgementRevision']) {
    assert.ok(Number.isSafeInteger(value[field]) && value[field] > 0, 'Invalid terminal ' + field);
  }
  assert.ok(value.currentSessionVersion >= value.receiptSessionVersion, 'Terminal session regressed');
  assert.ok((value.sessionState === 'DRAINING' && value.sessionFinality === 'NONE')
    || (value.sessionState === 'CLOSED' && value.sessionFinality === 'FINAL_ACKNOWLEDGED'),
  'Terminal session is not draining or successfully closed');
}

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

// The ordinary session view binds this DEV exercise to a host-issued session.
// It cannot establish the separate PXD-160 execution/recovery observation.
export function checkCaptureSession(value, state, maximumBufferedBytes, lastSequence, allowedStates, now = Date.now()) {
  assert.equal(value.sessionId, id(state.sessionId), 'Wrong capture session');
  assert.equal(value.tenantId, state.binding.tenant, 'Wrong capture tenant');
  assert.equal(value.principalId, state.binding.principal, 'Wrong capture principal');
  assert.equal(value.providerId, 'local-stream-diagnostic');
  assert.equal(value.streamKind, 'VIDEO');
  assert.equal(value.maximumBufferedBytes, maximumBufferedBytes);
  assert.equal(value.metadata?.['capture.grpc.clockDomainRef'], id(state.binding.clock), 'Capture clock changed');
  assert.equal(value.metadata?.['governance.consentId'], state.binding.consentId, 'Wrong capture consent');
  assert.equal(value.metadata?.['governance.purpose'], 'capture');
  assert.equal(value.metadata?.['governance.externalProcessingAllowed'], false);
  assert.equal(value.metadata?.['governance.biometricProcessingAllowed'], false);
  assert.equal(value.metadata?.['capture.grpc.versionDigest'], sha(state.binding.version), 'Source version changed');
  assert.equal(value.lastSequence, lastSequence, 'Capture prefix changed');
  assert.ok(allowedStates.includes(value.state) && value.finality === 'NONE', 'Unexpected capture state');
  assert.ok(typeof value.leaseExpiresAt === 'string' && Date.parse(value.leaseExpiresAt) > now, 'Capture lease expired');
  assert.ok(Number.isSafeInteger(value.version) && value.version > 0, 'Invalid capture session version');
  for (const key of ['reconnectCount', 'acknowledgementRevision']) {
    assert.ok(Number.isSafeInteger(value[key]) && value[key] >= 0, 'Invalid capture ' + key);
  }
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

export async function runRecovery(args, authenticate) {
  const [mode, indexFile, checkpointFile, consentId, revoke] = args;
  assert.ok(['start', 'finish'].includes(mode) && resolve(indexFile) === indexFile
    && resolve(checkpointFile) === checkpointFile, 'Invalid arguments');
  id(consentId);
  if (mode === 'finish') assert.equal(revoke, '--revoke-dedicated-consent', 'Explicit consent revocation authorization required');
  const indexBytes = await readFile(indexFile);
  const source = pinnedVideo(indexBytes, process.env);
  const maximumBufferedBytes = videoBufferBytes(source.frames);
  const { call, owner, workspace } = await authenticate();
  const principal = id(process.env.MEDIA_CAPTURE_PRINCIPAL);
  assert.equal(source.tenant, owner.tenant);
  assert.equal(source.principal, principal);
  assert.equal(source.workspace, workspace);
  assert.equal(source.purpose, 'capture');
  const binding = { tenant: owner.tenant, principal, workspace, source: id(source.source), version: id(source.version),
    clock: id(source.clockEpoch), indexSha256: sha(indexBytes), consentId };
  binding.grant = activeGrant(await call('/api/v1/consents/' + encodeURIComponent(consentId)), binding);
  const baseFor = state => '/api/v1/streams/' + encodeURIComponent(id(state.sessionId));
  const streamCall = (state, suffix, method = 'GET', expected = 200) => call(baseFor(state) + suffix,
    method, undefined, expected, { 'X-Stream-Token': state.token });
  const connect = (state, before) => connectCheckpointed(state, value => save(checkpointFile, value), async () => {
    const connected = await streamCall(state, '/connect', 'POST');
    checkCaptureSession(connected, state, maximumBufferedBytes, before.lastSequence, ['CONNECTED']);
    assert.equal(connected.reconnectCount, before.reconnectCount + 1, 'Expected exactly one connection');
    assert.equal(connected.version, before.version + 1, 'Connection did not bind the observed revision');
    assert.equal(connected.acknowledgementRevision, before.acknowledgementRevision + 1);
    return connected;
  });
  const receipt = async (state, seq) => {
    const value = await streamCall(state, '/capture/' + seq + '/receipt');
    checkReceipt(value, seq, source.firstCursor + seq);
    return value;
  };
  const pull = async (state, prefix) => {
    const seq = state.receipts.length;
    assert.ok(seq < source.frames.length);
    const last = seq + 1 === source.frames.length;
    if (last) assert.equal(prefix?.lastSequence, seq - 1, 'Terminal capture requires the complete prefix');
    // An interrupted mutation remains pending and must never be automatically replayed.
    state.pending = 'capture/' + seq;
    await save(checkpointFile, state);
    const result = await streamCall(state, '/capture/' + seq, 'POST');
    assert.equal(result.disposition, last ? 'EOS' : 'ACCEPTED');
    assert.equal(result.acknowledgedFrames, 1, 'Configure the video batch limit to one');
    assert.equal(result.lastSourceCursor, String(source.firstCursor + seq));
    if (!last) state.receipts.push(await receipt(state, seq));
    else {
      const terminal = await streamCall(state, '/terminal/' + source.frames.length + '/receipt');
      checkTerminal(terminal, source.frames.length);
      assert.ok(terminal.receiptSessionVersion > prefix.version
        && terminal.acknowledgementRevision > prefix.acknowledgementRevision, 'Terminal did not advance the prefix');
      state.terminal = terminal;
    }
    state.pending = null;
    await save(checkpointFile, state);
  };
  if (mode === 'start') {
    const state = { schema: 'media.dev.j29-capture-recovery.v1', binding, pending: 'open', receipts: [],
      correlationId: 'j29-' + randomBytes(12).toString('hex') };
    await save(checkpointFile, state, true);
    const opened = await call('/api/v1/streams/capture', 'POST', { tenantId: owner.tenant, principalId: principal,
      correlationId: state.correlationId, streamKind: 'VIDEO', providerHint: 'local-stream-diagnostic',
      maximumBufferedBytes, leaseDuration: 'PT10M', metadata: {},
      clockDomainRef: source.clockEpoch, governanceContext: { consentId, purpose: 'capture', classification: 'INTERNAL',
        residency: 'local', allowedRegions: ['local'], externalProcessingAllowed: false, retentionPolicy: 'none',
        providerRetentionAllowed: false, biometricProcessingAllowed: false } }, 201);
    state.sessionId = id(opened.session.sessionId);
    checkCaptureSession(opened.session, state, maximumBufferedBytes, -1, ['OPEN']);
    assert.equal(opened.session.reconnectCount, 0);
    assert.ok(typeof opened.connectionToken === 'string' && opened.connectionToken.length > 0);
    state.token = opened.connectionToken;
    state.pending = null;
    await save(checkpointFile, state);
    await connect(state, opened.session);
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
    checkCaptureSession(before, state, maximumBufferedBytes, 0, ['CONNECTED', 'DEGRADED']);
    assert.equal(before.version, state.receipts[0].sessionVersion, 'Session changed after prefix read');
    assert.equal(before.reconnectCount, 1, 'Unexpected connection since checkpoint');
    assert.ok(!state.terminal, 'Initial checkpoint cannot already be terminal');
    const connected = await connect(state, before);
    while (state.receipts.length < source.frames.length - 1) await pull(state);
    // Frame inspection requires a connected session. EOS seals the prefix and
    // permits only the independently authorized terminal receipt.
    const prefix = await streamCall(state, '');
    checkCaptureSession(prefix, state, maximumBufferedBytes, source.frames.length - 2, ['CONNECTED']);
    assert.equal(prefix.reconnectCount, connected.reconnectCount, 'Concurrent reconnect before EOS');
    assert.equal(prefix.version, state.receipts.length === 1 ? connected.version : state.receipts.at(-1).sessionVersion);
    for (let seq = 0; seq < state.receipts.length; seq++) {
      const observed = await receipt(state, seq);
      checkCommittedReceipt(observed, state.receipts[seq], seq, source.firstCursor + seq);
      assert.equal(observed.sessionVersion, prefix.version, 'Mixed committed-prefix session versions');
    }
    assert.equal(state.receipts.length, source.frames.length - 1, 'Committed interval is incomplete');
    await pull(state, prefix);
    await streamCall(state, '/capture/0/receipt', 'GET', 403);
    const terminal = await streamCall(state, '/terminal/' + source.frames.length + '/receipt');
    checkTerminal(terminal, source.frames.length);
    for (const field of ['sequence', 'attemptId', 'frameOutcome', 'receiptSessionVersion', 'acknowledgementRevision']) {
      assert.equal(terminal[field], state.terminal[field], 'Terminal receipt changed: ' + field);
    }
    assert.ok(terminal.currentSessionVersion >= state.terminal.currentSessionVersion, 'Session version regressed');
    await revokeCheckpointed(state, value => save(checkpointFile, value), call);
    await streamCall(state, '/terminal/' + source.frames.length + '/receipt', 'GET', 403);
    state.pending = null;
    state.revoked = true;
    await save(checkpointFile, state);
    console.log(JSON.stringify({ outcome: 'DRAINED_AND_REVOKED', sessionId: state.sessionId,
      frames: source.frames.length, terminal: 'EOS_ACKNOWLEDGED' }));
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  runRecovery(process.argv.slice(2), session).catch(error => {
    console.error(String(error.message).slice(0, 256));
    process.exitCode = 1;
  });
}
