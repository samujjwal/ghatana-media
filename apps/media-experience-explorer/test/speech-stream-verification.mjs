import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

// Read RIFF chunks rather than assuming the PCM starts at byte 44.
export function wavPcm(wav) {
  assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
  assert.equal(wav.toString('ascii', 8, 12), 'WAVE');
  assert.equal(wav.readUInt32LE(4) + 8, wav.length);
  let format, pcm;
  for (let offset = 12; offset + 8 <= wav.length;) {
    const type = wav.toString('ascii', offset, offset + 4);
    const length = wav.readUInt32LE(offset + 4);
    const start = offset + 8;
    assert.ok(start + length <= wav.length);
    if (type === 'fmt ') {
      assert.equal(format, undefined);
      assert.ok(length >= 16);
      format = { encoding: wav.readUInt16LE(start), channels: wav.readUInt16LE(start + 2),
        rate: wav.readUInt32LE(start + 4), bits: wav.readUInt16LE(start + 14) };
    }
    if (type === 'data') {
      assert.equal(pcm, undefined);
      pcm = wav.subarray(start, start + length);
    }
    offset = start + length + (length & 1);
    assert.ok(offset <= wav.length);
  }
  assert.deepEqual(format, { encoding: 1, channels: 1, rate: 24000, bits: 16 });
  assert.ok(pcm?.length && pcm.length % 2 === 0);
  return pcm;
}

export function verifyStream(text, wav, artifact) {
  assert.ok(Buffer.byteLength(text) <= 8 * 1024 * 1024);
  const events = text.trimEnd().split('\n').map(line => JSON.parse(line));
  assert.ok(events.length >= 2);
  const final = events.pop();
  assert.equal(final.event, 'final');
  assert.equal(final.artifactId, artifact.artifactId);
  assert.equal(final.artifactVersionId, artifact.artifactVersionId);
  assert.equal(final.sha256, artifact.sha256);
  assert.equal(final.sampleRate, 24000);
  assert.equal(final.replayed, true);
  let sample = 0;
  const chunks = events.map((event, sequence) => {
    assert.equal(event.event, 'audio');
    assert.equal(event.sequence, sequence);
    assert.equal(event.sampleStart, sample);
    assert.equal(event.sampleRate, 24000);
    assert.equal(event.encoding, 'PCM_S16LE_MONO');
    const bytes = Buffer.from(event.data, 'base64');
    assert.equal(bytes.toString('base64'), event.data);
    assert.ok(bytes.length > 0 && bytes.length % 2 === 0 && bytes.length <= 32768);
    sample += bytes.length / 2;
    return bytes;
  });
  const pcm = Buffer.concat(chunks);
  assert.equal(final.sampleCount, sample);
  assert.deepEqual(pcm, wavPcm(wav));
  assert.equal(createHash('sha256').update(wav).digest('hex'), artifact.sha256);
}
