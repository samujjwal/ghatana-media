// Prepare only a dedicated owner-scoped J-23 project from the licensed J-18 clip.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
let step = 'owner configuration';
try {
  const env = process.env;
  const owner = JSON.parse(readFileSync(env.MEDIA_J23_OWNER_FILE, 'utf8'));
  assert.equal(owner.username, env.MEDIA_J23_OWNER_USERNAME);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  const bytes = readFileSync('examples/media-reference-pack/j18-licensed-v1/prepared/video-a.mp4');
  const digest = sha(bytes);
  assert.equal(digest, 'fe7f01f1673d5489ebb32120f66685fff21c0725879fd4e26a8a2df2379ee4bd');
  const token = await signIn(owner);
  async function call(path, method = 'GET', data, statuses = [200], extra = {}) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    const binary = Buffer.isBuffer(data);
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? data : JSON.stringify(data),
    });
    assert.ok(statuses.includes(response.status), 'HTTP ' + response.status);
    return response.status === 204 ? null : response.json();
  }
  const identity = await call('/dev/v1/context');
  assert.equal(identity.principalId, env.MEDIA_J23_PRINCIPAL);
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J23_WORKSPACE }, [204]);
  if (process.argv.includes('--requalify-source') || process.argv.includes('--ensure-source-format')) {
    const binding = JSON.parse(readFileSync(join(env.MEDIA_LOCAL_DEV_HOME, 'j23-clip-binding.json'), 'utf8'));
    const selected = await call('/dev/v1/projects/' + encodeURIComponent(binding.project));
    assert.equal(selected.project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
    assert.equal(selected.project.workspaceId, env.MEDIA_J23_WORKSPACE);
    const metadataPath = '/dev/v1/projects/' + encodeURIComponent(binding.project)
      + '/source-artifacts/' + encodeURIComponent(binding.source) + '/metadata';
    if (process.argv.includes('--ensure-source-format')) {
      const response = await fetch('http://127.0.0.1:18090' + metadataPath, {
        redirect: 'error', signal: AbortSignal.timeout(30000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant },
      });
      const metadata = await response.json();
      if (response.status === 200) {
        assert.equal(metadata.artifactId, binding.source);
        assert.equal(metadata.artifactVersionId, binding.version);
        assert.equal(metadata.sha256, digest);
        console.log('Exact J-23 source format already verified');
        process.exit(0);
      }
      assert.equal(response.status, 404);
      assert.equal(metadata.error?.code, 'SOURCE_ARTIFACT_NOT_FOUND');
    }
    const key = 'j23-clip-' + sha(env.MEDIA_J23_WORKSPACE + ':' + digest);
    const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant,
      principalId: env.MEDIA_J23_PRINCIPAL, fileName: 'video-a.mp4', contentType: 'video/mp4',
      expectedSizeBytes: bytes.length, expectedSha256: digest, classification: 'INTERNAL',
      retention: 'PT1H', metadata: {} }, [201], { 'Idempotency-Key': key + '-requalification' });
    const path = '/api/v1/artifacts/uploads/' + encodeURIComponent(upload.uploadId);
    if (upload.bytesReceived === 0) await call(path + '/chunks/0', 'PUT', bytes, [200], { 'X-Chunk-SHA256': digest });
    else assert.equal(upload.bytesReceived, bytes.length);
    const artifact = await call(path + '/complete', 'POST', undefined, [201]);
    assert.equal(artifact.artifactId, binding.source);
    assert.equal(artifact.sha256, digest);
    const source = await call(metadataPath);
    assert.equal(source.artifactVersionId, binding.version);
    assert.equal(source.sha256, digest);
    console.log('Exact J-23 source format verified');
  } else if (process.argv.includes('--inspect-current')) {
    const binding = JSON.parse(readFileSync(join(env.MEDIA_LOCAL_DEV_HOME, 'j23-clip-binding.json'), 'utf8'));
    const selected = await call('/dev/v1/projects/' + encodeURIComponent(binding.project));
    assert.equal(selected.project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
    assert.equal(selected.project.workspaceId, env.MEDIA_J23_WORKSPACE);
    assert.equal(selected.project.title, 'J-23 licensed offline clip');
    const timeline = selected.currentRevision.timelines.find(t => t.graph.timelineId === binding.timeline);
    const track = timeline?.graph.tracks.find(t => t.trackId === binding.track);
    assert.ok(track && track.kind === 'VIDEO');
    for (const clip of timeline.graph.clips) {
      assert.equal(clip.trackId, binding.track);
      assert.deepEqual(clip.source, { artifactId: binding.source, artifactVersionId: binding.version });
      assert.match(clip.clipId, /^j23-[a-f0-9-]{36}-[abc]$/u);
    }
    const source = await call('/dev/v1/projects/' + encodeURIComponent(binding.project)
      + '/source-artifacts/' + encodeURIComponent(binding.source) + '/metadata');
    assert.equal(source.artifactVersionId, binding.version);
    assert.equal(source.sha256, digest);
    console.log(JSON.stringify({ ...binding, head: selected.currentRevision.revisionId,
      timelineVersion: timeline.semanticVersionId }));
  } else {
  const key = 'j23-clip-' + sha(env.MEDIA_J23_WORKSPACE + ':' + digest);
  const { project } = await call('/dev/v1/projects', 'POST', {
    requestId: key, selectedAuthorizedWorkspaceId: env.MEDIA_J23_WORKSPACE,
    title: 'J-23 licensed offline clip',
  }, [200, 201]);
  assert.equal(project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
  assert.equal(project.workspaceId, env.MEDIA_J23_WORKSPACE);
  assert.equal(project.title, 'J-23 licensed offline clip');
  const base = '/dev/v1/projects/' + encodeURIComponent(project.projectId);
  let revision = (await call(base)).currentRevision;
  if (!revision.timelines.length) {
    await call(base + '/timelines', 'POST', { requestId: key + '-timeline',
      expectedHeadRevisionId: revision.revisionId, timelineId: 'offline' }, [201]);
    revision = (await call(base)).currentRevision;
  }
  let graph = revision.timelines.find(t => t.graph.timelineId === 'offline')?.graph;
  assert.ok(graph);
  if (!graph.scenes.length && !graph.tracks.length) {
    await call(base + '/timelines/offline/edits', 'POST', { requestId: key + '-track',
      expectedHeadRevisionId: revision.revisionId, edits: [
        { type: 'addScene', sceneId: 'scene', order: 0 },
        { type: 'addTrack', trackId: 'video', sceneId: 'scene', trackKind: 'VIDEO', order: 0 },
      ] }, [201]);
    revision = (await call(base)).currentRevision;
    graph = revision.timelines.find(t => t.graph.timelineId === 'offline').graph;
  }
  assert.equal(graph.scenes.length, 1);
  assert.equal(graph.tracks.length, 1);
  assert.equal(graph.tracks[0].trackId, 'video');
  assert.equal(graph.tracks[0].kind, 'VIDEO');
  assert.equal(graph.clips.length, 0);
  const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant,
    principalId: env.MEDIA_J23_PRINCIPAL, fileName: 'video-a.mp4', contentType: 'video/mp4',
    expectedSizeBytes: bytes.length, expectedSha256: digest, classification: 'INTERNAL', retention: 'P30D', metadata: {},
  }, [201], { 'Idempotency-Key': key });
  const uploadPath = '/api/v1/artifacts/uploads/' + encodeURIComponent(upload.uploadId);
  assert.ok(upload.bytesReceived === 0 || upload.bytesReceived === bytes.length);
  if (!upload.bytesReceived) await call(uploadPath + '/chunks/0', 'PUT', bytes, [200], { 'X-Chunk-SHA256': digest });
  const artifact = await call(uploadPath + '/complete', 'POST', undefined, [201]);
  assert.equal(artifact.sha256, digest);
  const source = await call(base + '/source-artifacts/' + encodeURIComponent(artifact.artifactId) + '/metadata');
  const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(source.artifactId)
    + '/versions/' + encodeURIComponent(source.artifactVersionId) + '/attestations');
  assert.equal(rights.processingAdmissionByPurpose['media.project.source-asset.attach'].verdict, 'ADMITTED');
  assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
    && a.licenseProvenance.catalogEntryId === 'media.verified-license.j18.video-a.v1'));
  assert.equal(source.sha256, digest);
  console.log(JSON.stringify({ project: project.projectId, head: revision.revisionId,
    timeline: 'offline', timelineVersion: revision.timelines.find(t => t.graph.timelineId === 'offline').semanticVersionId,
    track: 'video', source: source.artifactId, version: source.artifactVersionId, sha256: digest }));
  }
} catch {
  console.error('J-23 clip preparation failed at ' + step);
  process.exitCode = 1;
}
