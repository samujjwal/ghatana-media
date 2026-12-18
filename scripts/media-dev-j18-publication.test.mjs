import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { assertJ18Published, reconcileJ18ReadOnly, saveJ18State, submitJ18Once, verifyJ18Master } from './lib/media-dev-j18-publication.mjs';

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

test('only one explicit workspace refusal may be retried with the same prepared effect', async t => {
  const path = join(await directory(t), 'state.json');
  await saveJ18State(path, { requestId: 'request', preparation: { effectDigest: 'digest' } });
  const refusal = { outcome: 'NOT_ADMITTED', requestId: 'request', reason: 'WORKLOAD_DELEGATION_DENIED: scope' };
  await submitJ18Once(path, {}, async () => refusal);
  const ack = { outcome: 'REQUEST_ACKNOWLEDGED', logicalJobId: 'job' };
  assert.deepEqual(await submitJ18Once(path, {}, async () => ack, true), ack);
  assert.deepEqual(JSON.parse(await readFile(path, 'utf8')).priorRefusals[0].admission, refusal);
  await saveJ18State(path, { requestId: 'request', preparation: { effectDigest: 'digest' },
    admission: { ...refusal, outcome: 'OUTCOME_UNKNOWN' }, submissionIntent: { requestId: 'request', effectDigest: 'digest' } });
  await assert.rejects(submitJ18Once(path, {}, async () => ack, true));
});

test('scoped verification cannot reuse an acknowledged or interrupted submission', async t => {
  const path = join(await directory(t), 'state.json');
  const base = { requestId: 'request', preparation: { effectDigest: 'digest' } };
  let calls = 0;
  for (const previous of [{ admission: { outcome: 'REQUEST_ACKNOWLEDGED' } },
    { submissionIntent: { requestId: 'request' } }]) {
    await saveJ18State(path, { ...base, ...previous });
    await assert.rejects(submitJ18Once(path, {}, async () => { calls++; }, false, true), /fresh submission/);
  }
  await saveJ18State(path, base);
  await submitJ18Once(path, {}, async () => { calls++; return { outcome: 'REQUEST_ACKNOWLEDGED' }; }, false, true);
  assert.equal(calls, 1);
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

test('ambiguous submission reconciliation uses only scoped reads and preserves uncertainty', async () => {
  const state = { requestId: 'request', submissionIntent: { requestId: 'request', effectDigest: 'effect' },
    preparation: { effectDigest: 'effect', sourceSnapshot: { snapshotDigest: 'snapshot' }, profile: { profileRef: 'profile' } } };
  const original = structuredClone(state);
  const calls = [];
  const ports = {
    listJobs: async () => ({ jobs: [{ jobId: 'job', requestId: 'request' }] }),
    getJobByRequest: async (id, requestId) => { calls.push([id, requestId]);
      return { jobId: id, requestId, requestFingerprint: 'sha256:' + 'a'.repeat(64) }; },
    getFinalRenderJobReadback: async (...args) => { calls.push(args); return { outcome: 'OBSERVED' }; },
  };
  const observed = await reconcileJ18ReadOnly(state, ports);
  assert.equal(observed.observed.logicalJobId, 'job');
  assert.equal(calls.length, 2);
  assert.deepEqual(state, original);
  assert.equal((await reconcileJ18ReadOnly(state, { listJobs: async () => ({ jobs: [] }) })).outcome, 'UNKNOWN');
  await assert.rejects(reconcileJ18ReadOnly({ ...state, requestId: 'different' }, ports));
});

test('independent decode verifies the exact master and its generated credit', async t => {
  const dir = await directory(t);
  const captionSource = await readFile(new URL('../examples/media-reference-pack/j18-licensed-v1/prepared/captions.vtt', import.meta.url));
  const graphicPath = new URL('../examples/media-reference-pack/j18-generated-creative-v1/generated-credit.png', import.meta.url);
  const graphicSource = await readFile(graphicPath);
  const captionPath = join(dir, 'captions.vtt');
  const { writeFile } = await import('node:fs/promises');
  await writeFile(captionPath, captionSource);
  const encode = (output, enabled) => exec('ffmpeg', ['-v', 'error', '-f', 'lavfi', '-i', 'color=c=blue:s=640x360:r=25:d=8',
    '-f', 'lavfi', '-i', 'sine=frequency=440:duration=8', '-i', captionPath, '-loop', '1', '-i', graphicPath.pathname,
    '-filter_complex_threads', '1', '-filter_complex', `[0:v][3:v]overlay=20:100:enable='${enabled}'[v]`,
    '-map', '[v]', '-map', '1:a', '-map', '2:s', '-c:v', 'libx264', '-threads', '1', '-preset', 'ultrafast',
    '-pix_fmt', 'yuv420p', '-color_range', 'tv', '-colorspace', 'bt709', '-color_primaries', 'bt709', '-color_trc', 'bt709',
    '-x264-params', 'colorprim=bt709:transfer=bt709:colormatrix=bt709',
    '-c:a', 'aac', '-ar', '48000', '-ac', '2', '-c:s', 'mov_text', '-t', '8', output], { timeout: 60000 });
  await encode(join(dir, 'master.mp4'), 'gte(t,2)*lt(t,4)');
  const video = await readFile(join(dir, 'master.mp4'));
  const result = { contentDigest: hash(video), companionArtifacts: [{ contentDigest: hash(captionSource) }] };
  assert.equal((await verifyJ18Master(dir, video, captionSource, result, captionSource, graphicSource)).frames, 200);
  await assert.rejects(verifyJ18Master(dir, video, Buffer.from('changed'), result, captionSource, graphicSource));
  const other = Buffer.from('another file');
  await assert.rejects(verifyJ18Master(dir, other, captionSource, { ...result, contentDigest: hash(other) },
    captionSource, graphicSource), /decoded file/u);
  const alteredCaptions = join(dir, 'altered.vtt');
  await writeFile(alteredCaptions, captionSource.toString('utf8').replace('A white rabbit', 'A black rabbit'));
  await exec('ffmpeg', ['-v', 'error', '-i', join(dir, 'master.mp4'), '-i', alteredCaptions,
    '-map', '0:v:0', '-map', '0:a:0', '-map', '1:s:0', '-c:v', 'copy', '-c:a', 'copy', '-c:s', 'mov_text',
    join(dir, 'altered.mp4')], { timeout: 60000 });
  const altered = await readFile(join(dir, 'altered.mp4'));
  await writeFile(join(dir, 'master.mp4'), altered);
  await assert.rejects(verifyJ18Master(dir, altered, captionSource, { ...result, contentDigest: hash(altered) },
    captionSource, graphicSource), /Muxed captions/u);
  await encode(join(dir, 'without-credit.mp4'), '0');
  const withoutCredit = await readFile(join(dir, 'without-credit.mp4'));
  await writeFile(join(dir, 'master.mp4'), withoutCredit);
  await assert.rejects(verifyJ18Master(dir, withoutCredit, captionSource, { ...result, contentDigest: hash(withoutCredit) },
    captionSource, graphicSource), /credit contrast/u);
});
