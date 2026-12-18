import assert from 'node:assert/strict';
import { createHash, X509Certificate } from 'node:crypto';
import { execFile } from 'node:child_process';
import { constants } from 'node:fs';
import { access, mkdir, mkdtemp, open, realpath, rm, rmdir, unlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, isAbsolute, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { promisify } from 'node:util';

const MAX_WAV = 32 * 1024 * 1024;
const MAX_VIDEO = 128 * 1024 * 1024;
const RATE = 48_000;
const FRAME_BYTES = 960 * 4; // 20 ms of stereo PCM16
const CONTAINER_ROOT = '/run/media/capture-source';
const sha256 = data => createHash('sha256').update(data).digest('hex');
const execute = promisify(execFile);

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

/** Project native FFprobe video packets. The serving runtime independently verifies the clock and rights. */
export function videoCaptureIndex(bytes, input, peerSha256, description, nativeFrames) {
  assert.match(peerSha256, /^[a-f0-9]{64}$/u, 'Invalid public certificate fingerprint');
  for (const key of ['tenant', 'principal', 'workspace', 'purpose', 'source', 'version']) identifier(input[key], key);
  assert.match(input.purpose, /^[a-z][a-z0-9._:-]*$/u);
  assert.ok(!/^(?:sha256:)?[a-f0-9]{64}$/u.test(input.version), 'An opaque version ID is required');
  assert.ok(bytes.length > 0 && bytes.length <= MAX_VIDEO, 'Video size is outside capture limits');
  assert.match(input.fileSha256, /^[a-f0-9]{64}$/u);
  assert.equal(sha256(bytes), input.fileSha256, 'Video differs from the registered source');
  assert.match(input.clockEpoch, /^container-clock:[a-f0-9]{16}:[a-f0-9]{16}$/u);
  assert.equal(input.clockEpoch.split(':')[1], input.fileSha256.slice(0, 16), 'Clock belongs to another source');
  assert.ok(Number(description.format?.start_time) === 0 && typeof description.format?.duration === 'string'
    && Number(description.format.duration) > 0, 'A zero-origin, timed container is required');
  const stream = description.streams?.find(s => s.codec_type === 'video');
  assert.ok(stream && stream.start_pts === 0 && /^\d+\/\d+$/u.test(stream.time_base), 'A zero-origin video clock is required');
  const [numerator, denominator] = stream.time_base.split('/').map(Number);
  assert.ok(Number.isSafeInteger(numerator) && numerator > 0 && Number.isSafeInteger(denominator)
    && denominator > 0, 'Invalid native video timebase');
  assert.ok(Array.isArray(nativeFrames) && nativeFrames.length > 0 && nativeFrames.length <= 100_000,
    'Invalid native video frame count');
  const sequenceStart = input.sequenceStart ?? 0, firstCursor = input.firstCursor ?? 0;
  assert.ok(Number.isSafeInteger(sequenceStart) && sequenceStart >= 0
    && sequenceStart <= 2_147_483_646 - nativeFrames.length, 'Invalid sequence start');
  assert.ok(Number.isSafeInteger(firstCursor) && firstCursor >= 0
    && firstCursor <= Number.MAX_SAFE_INTEGER - nativeFrames.length, 'Invalid first cursor');
  let previousEnd = 0, previousPts = -1;
  const integer = (value, name) => {
    assert.ok((typeof value === 'number' && Number.isSafeInteger(value))
      || (typeof value === 'string' && /^(0|[1-9][0-9]*)$/u.test(value)), `Invalid native ${name}`);
    const n = Number(value);
    assert.ok(Number.isSafeInteger(n) && n >= 0, `Invalid native ${name}`);
    return n;
  };
  const frames = nativeFrames.map(frame => {
    const ticks = integer(frame.pts, 'PTS'), offset = integer(frame.pkt_pos, 'offset');
    const length = integer(frame.pkt_size, 'length'), key = integer(frame.key_frame, 'key frame');
    assert.ok(ticks > previousPts && offset >= previousEnd && length > 0 && offset + length <= bytes.length
      && key <= 1, 'Invalid or unordered native video frame');
    previousPts = ticks; previousEnd = offset + length;
    const millis = BigInt(ticks) * BigInt(numerator) * 1000n / BigInt(denominator);
    assert.ok(millis <= BigInt(Number.MAX_SAFE_INTEGER), 'Video timestamp exceeds capture bounds');
    return { offset, length, sha256: sha256(bytes.subarray(offset, offset + length)), transportMillis: Number(millis),
      video: { ticks, numerator, denominator, keyFrame: key === 1 } };
  });
  return { schemaVersion: 'media.capture.source-index.v3', sources: [{ peerSha256,
    tenant: input.tenant, principal: input.principal, workspace: input.workspace, purpose: input.purpose,
    source: input.source, version: input.version, clockEpoch: input.clockEpoch, kind: 'VIDEO', sequenceStart, firstCursor,
    file: `${CONTAINER_ROOT}/${input.fileSha256}.mp4`, fileSha256: input.fileSha256, frames, sealed: true }] };
}

async function probeVideo(bytes, executable) {
  assert.ok(typeof executable === 'string' && isAbsolute(executable)
    && await realpath(executable) === executable, 'An absolute, resolved FFprobe executable is required');
  await access(executable, constants.X_OK);
  const directory = await mkdtemp(join(tmpdir(), 'media-capture-probe-'));
  try {
    const file = join(directory, 'source.mp4');
    await writeFile(file, bytes, { flag: 'wx', mode: 0o400 });
    const base = ['-v', 'error', '-protocol_whitelist', 'file', '-f', 'mov', '-threads', '1', '-of', 'json'];
    const run = async (options, maxBuffer) => JSON.parse((await execute(executable, [...base, ...options, file],
      { timeout: 120_000, maxBuffer, windowsHide: true })).stdout);
    const description = await run(['-show_entries',
      'format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate'], 256 * 1024);
    const frames = await run(['-select_streams', 'v:0', '-show_frames', '-show_entries',
      'frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data='], 4 * 1024 * 1024);
    return [description, frames.frames];
  } finally { await rm(directory, { recursive: true, force: true }); }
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

export async function stageCaptureIndex(descriptor, sourcePath, certificate, output, ffprobe) {
  assert.ok(descriptor && sourcePath && certificate && output,
    'Usage: node scripts/media-dev-capture-index.mjs <descriptor.json> <registered-media> <client-public-cert.pem> <new-directory> [absolute-ffprobe]');
  const input = JSON.parse((await readRegular(descriptor, 16 * 1024)).toString('utf8'));
  assert.ok(input.kind === undefined || input.kind === 'AUDIO' || input.kind === 'VIDEO', 'Invalid capture kind');
  const video = input.kind === 'VIDEO';
  const bytes = await readRegular(sourcePath, video ? MAX_VIDEO : MAX_WAV);
  assert.match(input.fileSha256, /^[a-f0-9]{64}$/u, 'An exact registered source digest is required');
  assert.equal(sha256(bytes), input.fileSha256, 'Media differs from the registered source');
  const pem = (await readRegular(certificate, 64 * 1024)).toString('ascii').trim();
  assert.match(pem, /^-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----$/u,
    'Provide one public certificate only');
  const peerSha256 = sha256(new X509Certificate(pem).raw);
  const projected = video
    ? videoCaptureIndex(bytes, input, peerSha256, ...await probeVideo(bytes, ffprobe))
    : captureIndex(bytes, input, peerSha256);
  const index = Buffer.from(JSON.stringify(projected, null, 2) + '\n');
  const directory = resolve(output);
  assert.equal(await realpath(dirname(directory)), dirname(directory), 'Output parent must not contain symlinks');
  await mkdir(directory, { mode: 0o700 }); // never replace an installed or existing index
  const mediaOutput = join(directory, `${input.fileSha256}.${video ? 'mp4' : 'wav'}`);
  const indexOutput = join(directory, 'index.json');
  const owned = [];
  const writeOwned = async (path, bytes) => {
    const file = await open(path, 'wx', 0o400);
    owned.push(path);
    try { await file.writeFile(bytes); await file.sync(); } finally { await file.close(); }
  };
  try {
    await writeOwned(mediaOutput, bytes);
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
