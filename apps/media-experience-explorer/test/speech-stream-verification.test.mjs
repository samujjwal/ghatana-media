import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { verifyStream, wavPcm } from './speech-stream-verification.mjs';

function fixture() {
  const wav = Buffer.alloc(52);
  wav.write('RIFF'); wav.writeUInt32LE(44, 4); wav.write('WAVEfmt ', 8); wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20); wav.writeUInt16LE(1, 22); wav.writeUInt32LE(24000, 24);
  wav.writeUInt32LE(48000, 28); wav.writeUInt16LE(2, 32); wav.writeUInt16LE(16, 34);
  wav.write('data', 36); wav.writeUInt32LE(8, 40); wav.writeInt16LE(100, 44); wav.writeInt16LE(-100, 46);
  const artifact = { artifactId: 'a', artifactVersionId: 'v', sha256: createHash('sha256').update(wav).digest('hex') };
  const events = [{ event: 'audio', sequence: 0, sampleStart: 0, sampleRate: 24000, encoding: 'PCM_S16LE_MONO',
    data: wav.subarray(44).toString('base64') }, { event: 'final', artifactId: 'a', artifactVersionId: 'v',
    sha256: artifact.sha256, sampleRate: 24000, sampleCount: 4, replayed: true }];
  return { wav, artifact, events };
}
const encode = events => events.map(event => JSON.stringify(event)).join('\n') + '\n';
test('verifies exact replayed PCM and artifact identity', () => {
  const { wav, artifact, events } = fixture();
  assert.equal(wavPcm(wav).length, 8);
  verifyStream(encode(events), wav, artifact);
});
test('rejects missing finality, gaps, changed bytes and wrong identity', () => {
  for (const change of [e => e.pop(), e => { e[0].sampleStart = 1; }, e => { e[0].data = 'AAAAAA=='; },
    e => { e[1].artifactVersionId = 'other'; }, e => { e[1].replayed = false; }]) {
    const { wav, artifact, events } = fixture();
    change(events);
    assert.throws(() => verifyStream(encode(events), wav, artifact));
  }
});
