import assert from 'node:assert/strict';
import { createHash, X509Certificate } from 'node:crypto';
import { mkdtemp, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { captureIndex, stageCaptureIndex } from './media-dev-capture-index.mjs';

const digest = bytes => createHash('sha256').update(bytes).digest('hex');
function wav(samples) {
  const bytes = Buffer.alloc(44 + samples * 4 + 12);
  bytes.write('RIFF', 0); bytes.writeUInt32LE(bytes.length - 8, 4); bytes.write('WAVEfmt ', 8);
  bytes.writeUInt32LE(16, 16); bytes.writeUInt16LE(1, 20); bytes.writeUInt16LE(2, 22);
  bytes.writeUInt32LE(48_000, 24); bytes.writeUInt32LE(192_000, 28);
  bytes.writeUInt16LE(4, 32); bytes.writeUInt16LE(16, 34); bytes.write('data', 36);
  bytes.writeUInt32LE(samples * 4, 40); bytes.write('LIST', 44 + samples * 4);
  return bytes;
}
const descriptor = bytes => ({ tenant: 'tenant', principal: 'owner', workspace: 'workspace', purpose: 'media.stream.audio.capture',
  source: 'artifact', version: 'version', fileSha256: digest(bytes) });

test('projects complete native PCM frames and exact byte and clock identities', () => {
  const bytes = wav(1921);
  const result = captureIndex(bytes, { ...descriptor(bytes), sequenceStart: 7, firstCursor: 42 }, 'a'.repeat(64));
  assert.equal(result.schemaVersion, 'media.capture.source-index.v3');
  const source = result.sources[0];
  assert.equal(source.session, undefined);
  assert.equal(source.clockEpoch, `pcm-sample-clock:v1:${digest(Buffer.from(`${digest(bytes)}\0${48000}\0${1921}`))}`);
  assert.deepEqual(source.frames.map(f => [f.offset, f.length, f.transportMillis]), [[44, 3840, 0], [3884, 3840, 20], [7724, 4, 40]]);
  for (const f of source.frames) assert.equal(f.sha256, digest(bytes.subarray(f.offset, f.offset + f.length)));
  assert.equal(source.file, `/run/media/capture-source/${digest(bytes)}.wav`);
  assert.equal(source.sealed, true);
});

test('rejects altered bytes, noncanonical clocks and invalid selectors', () => {
  const bytes = wav(10), input = descriptor(bytes), peer = 'b'.repeat(64);
  assert.throws(() => captureIndex(bytes, { ...input, fileSha256: '0'.repeat(64) }, peer));
  assert.throws(() => captureIndex(bytes, { ...input, sequenceStart: 2_147_483_647 }, peer));
  assert.throws(() => captureIndex(bytes, { ...input, firstCursor: -1 }, peer));
  assert.throws(() => captureIndex(bytes, { ...input, workspace: '../other' }, peer));
  assert.throws(() => captureIndex(bytes, { ...input, version: `sha256:${'a'.repeat(64)}` }, peer));
  assert.throws(() => captureIndex(bytes, { ...input, purpose: 'Capture' }, peer));
  assert.throws(() => captureIndex(bytes, input, 'invalid'));
  const changed = Buffer.from(bytes); changed.writeUInt32LE(44_100, 24);
  assert.throws(() => captureIndex(changed, descriptor(changed), peer));
  const truncated = bytes.subarray(0, 45); truncated.writeUInt32LE(truncated.length - 8, 4);
  assert.throws(() => captureIndex(truncated, descriptor(truncated), peer));
});

test('stages a private new directory using only a public certificate', async () => {
  const root = await mkdtemp(join(tmpdir(), 'media-capture-index-'));
  try {
    const bytes = wav(960), input = descriptor(bytes);
    const desc = join(root, 'descriptor.json'), source = join(root, 'source.wav'), output = join(root, 'staged');
    const cert = new URL('../libs/common/src/test/resources/tls/rotation-a-cert.pem', import.meta.url).pathname;
    await writeFile(desc, JSON.stringify(input)); await writeFile(source, bytes);
    const result = await stageCaptureIndex(desc, source, cert, output);
    const index = await readFile(join(output, 'index.json'));
    assert.equal(result.indexSha256, digest(index));
    assert.equal(JSON.parse(index).sources[0].peerSha256, digest(new X509Certificate(await readFile(cert)).raw));
    assert.deepEqual(await readFile(join(output, `${digest(bytes)}.wav`)), bytes);
    assert.equal((await stat(output)).mode & 0o777, 0o700);
    assert.equal((await stat(join(output, 'index.json'))).mode & 0o777, 0o400);
    await assert.rejects(stageCaptureIndex(desc, source, cert, output));
    assert.deepEqual(await readFile(join(output, 'index.json')), index);
    const invalidCertificate = join(root, 'not-a-certificate.pem');
    await writeFile(invalidCertificate, '-----BEGIN PRIVATE KEY-----\nAA==\n-----END PRIVATE KEY-----');
    await assert.rejects(stageCaptureIndex(desc, source, invalidCertificate, join(root, 'bad')));
  } finally { await rm(root, { recursive: true, force: true }); }
});
