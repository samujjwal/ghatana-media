import test from 'node:test';
import assert from 'node:assert/strict';
import { registerGeneratedVideo } from './capture-video-owner.mjs';

const source = { bytes: Buffer.from('video'), sha256: 'a'.repeat(64), metadata: { sourceClockId: 'clock' } };

function fixture({ resumed = false, corrupt = false } = {}) {
  const calls = [];
  const call = async (path, method, body, expected, headers) => {
    calls.push({ path, method, body, expected, headers });
    if (path === '/dev/v1/projects') return { project: { projectId: 'project' } };
    if (path === '/api/v1/artifacts/uploads') return { uploadId: 'upload', expectedSha256: source.sha256,
      nextChunkIndex: resumed ? 1 : 0, bytesReceived: resumed ? source.bytes.length : 0 };
    if (path.endsWith('/chunks/0')) return {};
    if (path.endsWith('/complete')) return { artifactId: 'artifact', principalId: 'owner', sha256: source.sha256,
      sizeBytes: source.bytes.length, contentType: 'video/mp4' };
    if (path.endsWith('/metadata')) return { artifactVersionId: 'version', sha256: source.sha256,
      sizeBytes: source.bytes.length, contentType: 'video/mp4' };
    if (path.startsWith('/dev/v1/artifacts/artifact/content?')) return corrupt ? Buffer.from('other') : source.bytes;
    throw new Error('Unexpected route');
  };
  return { calls, call };
}

test('registers or resumes using authenticated completion and verifies exact bytes', async () => {
  for (const resumed of [false, true]) {
    const { calls, call } = fixture({ resumed });
    assert.deepEqual(await registerGeneratedVideo(call, { tenant: 'media-local' }, 'workspace', 'owner', source),
      { artifactId: 'artifact', version: 'version', sha256: source.sha256, metadata: source.metadata });
    assert.equal(calls.some(c => c.path.endsWith('/chunks/0')), !resumed);
    assert.ok(calls.some(c => c.path === '/api/v1/artifacts/uploads/upload/complete'));
    assert.ok(calls.at(-1).path.includes('versionId=version'));
    assert.ok(calls.at(-1).path.includes('version=sha256%3A'));
  }
});

test('rejects changed registered bytes', async () => {
  const { call } = fixture({ corrupt: true });
  await assert.rejects(registerGeneratedVideo(call, { tenant: 'media-local' }, 'workspace', 'owner', source),
    /Registered video bytes differ/);
});
