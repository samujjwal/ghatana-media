/** Private DEV capture preparation. Clock facts are measured from bytes; no rights are issued. */
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { constants } from 'node:fs';
import { access, mkdir, mkdtemp, open, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { isAbsolute, join, resolve } from 'node:path';
import { promisify } from 'node:util';
import { pathToFileURL } from 'node:url';
import { videoCaptureIndex } from '../../scripts/media-dev-capture-index.mjs';

const exec = promisify(execFile);
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const sorted = value => Array.isArray(value) ? value.map(sorted)
  : value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(k => [k, sorted(value[k])])) : value;
const round = (n, d) => {
  const a = n < 0n ? -n : n;
  const result = a / d + (a % d * 2n >= d ? 1n : 0n);
  const signed = n < 0n ? -result : result;
  const number = Number(signed);
  assert.ok(Number.isSafeInteger(number));
  return number;
};
function micros(text) {
  const m = /^(-?)(\d+)(?:\.(\d+))?$/u.exec(String(text));
  assert.ok(m, 'Missing decimal clock');
  const fraction = m[3] ?? '';
  return round(BigInt((m[1] || '') + m[2] + fraction) * 1_000_000n, 10n ** BigInt(fraction.length));
}
function streamString(stream) {
  if (!stream) return 'Stream[index=-1, timebaseNum=1, timebaseDen=1, startPts=0, startMicros=0, width=0, height=0, sampleRate=0]';
  const [num, den] = String(stream.time_base).split('/').map(Number);
  const pts = stream.start_pts, index = stream.index;
  assert.ok([num, den, pts, index].every(Number.isSafeInteger) && num > 0 && den > 0 && index >= 0);
  const start = round(BigInt(pts) * BigInt(num) * 1_000_000n, BigInt(den));
  return `Stream[index=${index}, timebaseNum=${num}, timebaseDen=${den}, startPts=${pts}, startMicros=${start}, width=${stream.width ?? 0}, height=${stream.height ?? 0}, sampleRate=${Number(stream.sample_rate ?? 0)}]`;
}

/** Mirrors the canonical native clock representation; Media independently re-probes at startup. */
export function clockMetadata(bytes, description, nativeFrames) {
  const digest = sha(bytes);
  const start = micros(description.format?.start_time), duration = micros(description.format?.duration);
  const video = description.streams?.find(s => s.codec_type === 'video');
  const audio = description.streams?.find(s => s.codec_type === 'audio');
  assert.ok(start === 0 && duration > 0 && video?.start_pts === 0, 'A zero-origin video is required');
  const clockId = 'container-clock:' + digest.slice(0, 16) + ':' + sha(
    `${digest}|${start}|${duration}|${streamString(video)}|${streamString(audio)}`).slice(0, 16);
  // Use the existing staging projection for byte ranges, ordering, timestamps and hashes.
  const descriptor = { tenant: 'probe', principal: 'probe', workspace: 'probe', purpose: 'probe',
    source: 'probe', version: 'probe', fileSha256: digest, clockEpoch: clockId };
  const frames = videoCaptureIndex(bytes, descriptor, '0'.repeat(64), description, nativeFrames).sources[0].frames;
  const { numerator, denominator } = frames[0].video;
  const observations = frames.map(f => ({ pts: f.video.ticks, offset: f.offset, size: f.length,
    key: f.video.keyFrame, sha256: f.sha256 }));
  const receipt = { schema: 'media.capture.video-clock.v1', sourceSha256: digest, clockId,
    numerator, denominator, frames: observations };
  const evidence = 'sha256:' + sha(JSON.stringify(sorted(receipt)));
  const ticks = round(BigInt(duration) * BigInt(denominator), BigInt(numerator) * 1_000_000n);
  assert.ok(ticks > 0);
  return { scope: 'DEV_ONLY', sourceClockId: clockId, sourceClockTimebaseNumerator: numerator,
    sourceClockTimebaseDenominator: denominator, sourceDurationTicks: ticks,
    sourceClockEvidenceRef: evidence, sourceClockMappingEvidenceRef: evidence };
}

export async function describeVideo(file, ffprobe) {
  assert.ok(isAbsolute(file) && await realpath(file) === file, 'A canonical source path is required');
  assert.ok(isAbsolute(ffprobe) && await realpath(ffprobe) === ffprobe, 'A canonical FFprobe path is required');
  await access(ffprobe, constants.X_OK);
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW);
  let bytes;
  try {
    const stat = await handle.stat();
    assert.ok(stat.isFile() && stat.size > 0 && stat.size <= 128 * 1024 * 1024);
    bytes = await handle.readFile();
    assert.equal(bytes.length, stat.size);
  } finally { await handle.close(); }
  const dir = await mkdtemp(join(tmpdir(), 'media-capture-clock-'));
  try {
    const snapshot = join(dir, 'source.mp4');
    await writeFile(snapshot, bytes, { flag: 'wx', mode: 0o400 });
    const base = ['-v', 'error', '-protocol_whitelist', 'file', '-f', 'mov', '-threads', '1', '-of', 'json'];
    const probe = async (options, maxBuffer) => JSON.parse((await exec(ffprobe, [...base, ...options, snapshot],
      { timeout: 120000, maxBuffer })).stdout);
    const description = await probe(['-show_entries',
      'format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate'], 262144);
    const nativeFrames = await probe(['-select_streams', 'v:0', '-show_frames', '-show_entries',
      'frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data='], 4 * 1024 * 1024);
    return { bytes, sha256: sha(bytes), metadata: clockMetadata(bytes, description, nativeFrames.frames) };
  } finally { await rm(dir, { recursive: true, force: true }); }
}

/** Generate original test-pattern pixels without B-frames, whose packet order differs from presentation order. */
export async function generateVideo(directory, ffmpeg, ffprobe) {
  assert.ok(isAbsolute(directory) && await realpath(resolve(directory, '..')) === resolve(directory, '..'));
  assert.ok(isAbsolute(ffmpeg) && await realpath(ffmpeg) === ffmpeg);
  await access(ffmpeg, constants.X_OK);
  await mkdir(directory, { mode: 0o700 });
  try {
    const file = join(directory, 'generated.mp4');
    await exec(ffmpeg, ['-nostdin', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=64x64:rate=25',
      '-frames:v', '8', '-c:v', 'mpeg4', '-bf', '0', '-g', '4', '-y', file], { timeout: 30000 });
    const result = await describeVideo(file, ffprobe);
    const manifest = { schema: 'media.dev.generated-capture-video.v1', generator: 'ffmpeg-lavfi-testsrc2-mpeg4-no-b-v1',
      ffmpegSha256: sha(await (await import('node:fs/promises')).readFile(ffmpeg)),
      sha256: result.sha256, metadata: result.metadata };
    await writeFile(join(directory, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n',
      { flag: 'wx', mode: 0o400 });
    return manifest;
  } catch (error) {
    await rm(directory, { recursive: true, force: true });
    throw error;
  }
}

async function main() {
  const [mode, ...args] = process.argv.slice(2);
  if (mode === 'describe' && args.length === 2) {
    const { sha256, metadata } = await describeVideo(...args);
    console.log(JSON.stringify({ sha256, metadata }));
  } else if (mode === 'generate' && args.length === 3) {
    console.log(JSON.stringify(await generateVideo(...args)));
  } else {
    throw new Error('Use describe <absolute-video> <absolute-ffprobe> or generate <new-directory> <absolute-ffmpeg> <absolute-ffprobe>');
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => { console.error(String(error.message).slice(0, 256)); process.exitCode = 1; });
}
