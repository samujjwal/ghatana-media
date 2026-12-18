import assert from 'node:assert/strict';
import { createHash, X509Certificate } from 'node:crypto';
import { constants } from 'node:fs';
import { mkdir, open, realpath, rmdir, unlink } from 'node:fs/promises';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const MAX_WAV = 32 * 1024 * 1024;
const RATE = 48_000;
const FRAME_BYTES = 960 * 4; // 20 ms of stereo PCM16
const CONTAINER_ROOT = '/run/media/capture-source';
const sha256 = data => createHash('sha256').update(data).digest('hex');

function identifier(value, name) {
  assert.ok(typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(value), `Invalid ${name}`);
  return value;
}

/** Build a routing projection. The runtime independently checks all current rights and session authority. */
export function captureIndex(wav, input, peerSha256) {
  assert.ok(/^[a-f0-9]{64}$/u.test(peerSha256), 'Invalid public certificate fingerprint');
  for (const key of ['tenant', 'principal', 'workspace', 'purpose', 'source', 'version']) identifier(input[key], key);
  assert.match(input.purpose, /^[a-z][a-z0-9._:-]*$/u, 'Invalid source-rights purpose');
  assert.ok(!/^(?:sha256:)?[a-f0-9]{64}$/u.test(input.version), 'An opaque version ID is required');
  assert.ok(/^[a-f0-9]{64}$/u.test(input.fileSha256), 'An exact registered source digest is required');
  assert.equal(sha256(wav), input.fileSha256, 'WAV differs from the registered source');
  assert.ok(wav.length >= 44 && wav.length <= MAX_WAV, 'WAV size is outside capture limits');
  assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
  assert.equal(wav.readUInt32LE(4), wav.length - 8);
  assert.equal(wav.toString('ascii', 8, 16), 'WAVEfmt ');
  assert.equal(wav.readUInt32LE(16), 16);
  assert.equal(wav.readUInt16LE(20), 1);
  assert.equal(wav.readUInt16LE(22), 2);
  assert.equal(wav.readUInt32LE(24), RATE);
  assert.equal(wav.readUInt32LE(28), RATE * 4);
  assert.equal(wav.readUInt16LE(32), 4);
  assert.equal(wav.readUInt16LE(34), 16);
  assert.equal(wav.toString('ascii', 36, 40), 'data');
  const bytes = wav.readUInt32LE(40);
  assert.ok(bytes > 0 && bytes % 4 === 0 && 44 + bytes <= wav.length, 'Invalid PCM data length');
  const sequenceStart = input.sequenceStart ?? 0;
  const firstCursor = input.firstCursor ?? 0;
  const frameCount = Math.ceil(bytes / FRAME_BYTES);
  assert.ok(Number.isSafeInteger(sequenceStart) && sequenceStart >= 0
    && sequenceStart <= 2_147_483_646 - frameCount, 'Invalid sequence start');
  assert.ok(Number.isSafeInteger(firstCursor) && firstCursor >= 0
    && firstCursor <= Number.MAX_SAFE_INTEGER - frameCount, 'Invalid first cursor');
  const frames = [];
  for (let offset = 44; offset < 44 + bytes;) {
    const length = Math.min(FRAME_BYTES, 44 + bytes - offset);
    frames.push({ offset, length, sha256: sha256(wav.subarray(offset, offset + length)),
      transportMillis: Math.floor(((offset - 44) / 4) * 1000 / RATE) });
    offset += length;
  }
  const clockEpoch = 'pcm-sample-clock:v1:' + sha256(Buffer.from(`${input.fileSha256}\0${RATE}\0${bytes / 4}`));
  return { schemaVersion: 'media.capture.source-index.v3', sources: [{ peerSha256,
    tenant: input.tenant, principal: input.principal, workspace: input.workspace, purpose: input.purpose,
    source: input.source, version: input.version, clockEpoch, kind: 'AUDIO', sequenceStart, firstCursor,
    file: `${CONTAINER_ROOT}/${input.fileSha256}.wav`, fileSha256: input.fileSha256, frames, sealed: true }] };
}

async function readRegular(path, max) {
  assert.equal(await realpath(path), resolve(path), 'Input must be a regular file without symlinks');
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const stat = await file.stat();
    assert.ok(stat.isFile() && stat.size > 0 && stat.size <= max, 'Invalid input file size');
    const buffer = Buffer.alloc(stat.size + 1);
    let size = 0;
    while (size < buffer.length) {
      const { bytesRead } = await file.read(buffer, size, buffer.length - size, size);
      if (!bytesRead) break;
      size += bytesRead;
    }
    assert.equal(size, stat.size, 'Input changed while reading');
    return buffer.subarray(0, size);
  } finally { await file.close(); }
}

export async function stageCaptureIndex(descriptor, wavPath, certificate, output) {
  assert.ok(descriptor && wavPath && certificate && output,
    'Usage: node scripts/media-dev-capture-index.mjs <descriptor.json> <registered.wav> <client-public-cert.pem> <new-directory>');
  const input = JSON.parse((await readRegular(descriptor, 16 * 1024)).toString('utf8'));
  const wav = await readRegular(wavPath, MAX_WAV);
  const pem = (await readRegular(certificate, 64 * 1024)).toString('ascii').trim();
  assert.match(pem, /^-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----$/u,
    'Provide one public certificate only');
  const peerSha256 = sha256(new X509Certificate(pem).raw);
  const index = Buffer.from(JSON.stringify(captureIndex(wav, input, peerSha256), null, 2) + '\n');
  const directory = resolve(output);
  assert.equal(await realpath(dirname(directory)), dirname(directory), 'Output parent must not contain symlinks');
  await mkdir(directory, { mode: 0o700 }); // never replace an installed or existing index
  const wavOutput = join(directory, `${input.fileSha256}.wav`);
  const indexOutput = join(directory, 'index.json');
  const owned = [];
  const writeOwned = async (path, bytes) => {
    const file = await open(path, 'wx', 0o400);
    owned.push(path);
    try { await file.writeFile(bytes); await file.sync(); } finally { await file.close(); }
  };
  try {
    await writeOwned(wavOutput, wav);
    await writeOwned(indexOutput, index);
    const dir = await open(directory, 'r');
    try { await dir.sync(); } finally { await dir.close(); }
  } catch (error) {
    for (const path of owned) await unlink(path).catch(() => {});
    await rmdir(directory).catch(() => {});
    throw error;
  }
  return { outcome: 'STAGED_CAPTURE_INDEX', indexSha256: sha256(index), peerSha256 };
}

async function main() {
  console.log(JSON.stringify(await stageCaptureIndex(...process.argv.slice(2))));
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => { console.error(String(error.message).slice(0, 512)); process.exitCode = 1; });
}
