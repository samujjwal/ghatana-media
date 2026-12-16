import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { assertJ18Published, saveJ18State, submitJ18Once, verifyJ18Master } from './lib/media-dev-j18-publication.mjs';

const exec = promisify(execFile);
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
async function directory(t) {
  const path = await mkdtemp(join(tmpdir(), 'j18-publication-'));
  t.after(() => rm(path, { recursive: true, force: true }));
  return path;
}

test('an interrupted dispatch is never repeated, and a durable ACK is reused', async t => {
  const path = join(await directory(t), 'state.json');
  const state = { requestId: 'request', projectId: 'project', preparation: { effectDigest: 'digest' } };
  await saveJ18State(path, state);
  let calls = 0;
  await assert.rejects(submitJ18Once(path, { requestId: 'request' }, async () => {
    calls++;
    throw new Error('response lost');
  }), /response lost/);
  await assert.rejects(submitJ18Once(path, { requestId: 'request' }, async () => { calls++; }), /reconciliation/);
  assert.equal(calls, 1);
  await saveJ18State(path, state);
  const ack = { outcome: 'REQUEST_ACKNOWLEDGED', logicalJobId: 'job' };
  assert.deepEqual(await submitJ18Once(path, {}, async () => { calls++; return ack; }), ack);
  assert.deepEqual(await submitJ18Once(path, {}, async () => { calls++; }), ack);
  assert.equal(calls, 2);
});

test('published output joins the exact project, timeline, and ordered source versions', () => {
  const binding = { tenantId: 'tenant', projectId: 'project', revisionId: 'revision', timelineId: 'timeline', timelineVersion: 'v1' };
  const sources = [{ tenantId: 'tenant', artifactId: 'a', versionId: 'v' }];
  const ack = { requestId: 'request', logicalJobId: 'job', sourceSnapshotDigest: 'digest', renderProfileRef: 'profile' };
  const result = { ...ack, projectRevisionRef: { tenantId: 'tenant', projectId: 'project', revisionId: 'revision' },
    timelineRef: { tenantId: 'tenant', projectId: 'project', timelineId: 'timeline', semanticVersionId: 'v1' },
    exactSourceVersionRefs: sources, companionArtifacts: [{}] };
  const readback = { outcome: 'OBSERVED', readObservation: { effectFinality: 'PUBLISHED' }, j18MultitrackRenderResult: result };
  const preparation = { sourceSnapshot: { artifactVersionRefs: sources.map(identity => ({ identity })) } };
  assert.equal(assertJ18Published(readback, ack, binding, preparation), result);
  result.exactSourceVersionRefs = [];
  assert.throws(() => assertJ18Published(readback, ack, binding, preparation));
});

test('independent decode verifies a real bounded master and rejects altered captions', async t => {
  const dir = await directory(t);
  const captionSource = await readFile(new URL('../examples/media-reference-pack/j18-licensed-v1/prepared/captions.vtt', import.meta.url));
  const captionPath = join(dir, 'captions.vtt');
  const { writeFile } = await import('node:fs/promises');
  await writeFile(captionPath, captionSource);
  await exec('ffmpeg', ['-v', 'error', '-f', 'lavfi', '-i', 'color=c=blue:s=640x360:r=25:d=8',
    '-f', 'lavfi', '-i', 'sine=frequency=440:duration=8', '-i', captionPath, '-map', '0:v', '-map', '1:a', '-map', '2:s',
    '-c:v', 'libx264', '-threads', '1', '-preset', 'ultrafast', '-c:a', 'aac', '-c:s', 'mov_text', '-t', '8', join(dir, 'master.mp4')],
  { timeout: 60000 });
  const video = await readFile(join(dir, 'master.mp4'));
  const result = { contentDigest: hash(video), companionArtifacts: [{ contentDigest: hash(captionSource) }] };
  assert.equal((await verifyJ18Master(dir, video, captionSource, result, captionSource)).frames, 200);
  await assert.rejects(verifyJ18Master(dir, video, Buffer.from('changed'), result, captionSource));
});
