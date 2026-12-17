// Prepare or inspect a dedicated DEV machine-authored J18 alternative using the verified owner session.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { creativeClips, loadCreativeSources } from '../../../scripts/media-dev-j18-creative.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const structure = [
  { type: 'addScene', sceneId: 'scene-main', order: 0 },
  ...[['video-main', 'VIDEO'], ['narration-main', 'AUDIO'], ['music-main', 'AUDIO'],
    ['caption-main', 'CAPTION'], ['overlay-main', 'OVERLAY']].map(([trackId, trackKind], order) =>
    ({ type: 'addTrack', trackId, trackKind, sceneId: 'scene-main', order })),
];
let step = 'owner configuration';
let roleInProgress = '';
try {
  const env = process.env;
  const owner = JSON.parse(readFileSync(env.MEDIA_J18_OWNER_FILE, 'utf8'));
  assert.equal(owner.username, env.MEDIA_J18_OWNER_USERNAME);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  const sources = await loadCreativeSources();
  const roles = ['videoA', 'videoB', 'music', 'caption', 'overlay', 'narration'];
  const token = await signIn(owner);
  async function call(path, method = 'GET', data, statuses = [200], extra = {}) {
    step = method + ' ' + path.split('/').slice(0, 5).join('/')
      + (path.endsWith('/complete') ? '/complete' : '');
    const binary = Buffer.isBuffer(data);
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      ...(data === undefined ? {} : { body: binary ? data : JSON.stringify(data) }),
    });
    if (!statuses.includes(response.status)) {
      const failure = await response.json().catch(() => null);
      const code = failure?.error?.code ?? failure?.code ?? failure?.errorCode;
      throw new Error('HTTP ' + response.status + (typeof code === 'string' && /^[A-Z_]{1,80}$/.test(code) ? ' ' + code : ''));
    }
    return response.status === 204 ? null : response.json();
  }
  const identity = await call('/dev/v1/context');
  assert.equal(identity.principalId, env.MEDIA_J18_PRINCIPAL);
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J18_WORKSPACE }, [204]);
  const bindingPath = join(env.MEDIA_LOCAL_DEV_HOME, 'j18-generated-creative-binding.json');
  const mode = process.argv[2] ?? '--prepare';
  assert.ok(['--prepare', '--inspect-current', '--attach'].includes(mode));
  let projectId, refs = {};
  if (mode === '--prepare') {
    const key = 'j18-generated-creative-' + sha(env.MEDIA_J18_WORKSPACE + ':' + sources.overlay.digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      requestId: key, selectedAuthorizedWorkspaceId: env.MEDIA_J18_WORKSPACE,
      title: 'DEV machine-authored J18 alternative',
    }, [200, 201]);
    projectId = project.projectId;
    let revision = (await call('/dev/v1/projects/' + encodeURIComponent(projectId))).currentRevision;
    const base = '/dev/v1/projects/' + encodeURIComponent(projectId);
    if (!revision.timelines.length) {
      await call(base + '/timelines', 'POST', { requestId: key + '-timeline',
        expectedHeadRevisionId: revision.revisionId, timelineId: 'timeline-main' }, [201]);
      revision = (await call(base)).currentRevision;
    }
    const graph = revision.timelines.find(t => t.graph.timelineId === 'timeline-main')?.graph;
    assert.ok(graph);
    if (!graph.scenes.length && !graph.tracks.length) {
      await call(base + '/timelines/timeline-main/edits', 'POST', { requestId: key + '-structure',
        expectedHeadRevisionId: revision.revisionId, edits: structure }, [201]);
    }
    for (const role of roles) {
      roleInProgress = role;
      const source = sources[role];
      const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant,
        principalId: env.MEDIA_J18_PRINCIPAL, fileName: source.filename, contentType: source.contentType,
        expectedSizeBytes: source.bytes.length, expectedSha256: source.digest, classification: 'INTERNAL',
        retention: 'P1D', metadata: {},
      }, [201], { 'Idempotency-Key': key + '-format-v3-' + role });
      const uploadPath = '/api/v1/artifacts/uploads/' + encodeURIComponent(upload.uploadId);
      assert.ok(upload.bytesReceived === 0 || upload.bytesReceived === source.bytes.length);
      if (!upload.bytesReceived) await call(uploadPath + '/chunks/0', 'PUT', source.bytes, [200],
        { 'X-Chunk-SHA256': source.digest });
      const artifact = await call(uploadPath + '/complete', 'POST', undefined, [201]);
      assert.equal(artifact.sha256, source.digest);
      refs[role] = { artifactId: artifact.artifactId };
    }
    roleInProgress = '';
  } else {
    const binding = JSON.parse(readFileSync(bindingPath, 'utf8'));
    projectId = binding.project;
    refs = binding.sources;
  }
  const base = '/dev/v1/projects/' + encodeURIComponent(projectId);
  async function inspect() {
    const { project, currentRevision: revision } = await call(base);
    assert.equal(project.ownerPrincipalId, env.MEDIA_J18_PRINCIPAL);
    assert.equal(project.workspaceId, env.MEDIA_J18_WORKSPACE);
    assert.equal(project.title, 'DEV machine-authored J18 alternative');
    assert.equal(project.headRevisionId, revision.revisionId);
    const timeline = revision.timelines.find(t => t.graph.timelineId === 'timeline-main');
    assert.ok(timeline && timeline.graph.scenes.length === 1 && timeline.graph.tracks.length === 5);
    const exact = {};
    for (const role of roles) {
      roleInProgress = role;
      const metadata = await call(base + '/source-artifacts/' + encodeURIComponent(refs[role].artifactId) + '/metadata');
      assert.equal(metadata.sha256, sources[role].digest);
      if (refs[role].versionId) assert.equal(metadata.artifactVersionId, refs[role].versionId);
      const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(metadata.artifactId)
        + '/versions/' + encodeURIComponent(metadata.artifactVersionId) + '/attestations');
      assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === sources[role].digest
        && a.licenseProvenance.catalogEntryId === sources[role].entry.id
        && a.licenseProvenance.catalogVersion === sources[role].entry.catalogVersion));
      for (const purpose of ['media.project.source-asset.attach', 'media.recording.render']) {
        assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED');
      }
      exact[role] = { artifactId: metadata.artifactId, versionId: metadata.artifactVersionId, sha256: metadata.sha256 };
    }
    roleInProgress = '';
    const clips = creativeClips(exact);
    const actual = timeline.graph.clips;
    if (actual.length) assert.deepEqual(actual, clips);
    return { project: projectId, head: revision.revisionId, timeline: 'timeline-main',
      timelineVersion: timeline.semanticVersionId, sources: exact, attached: actual.length > 0,
      creativeScenario: 'DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE', ownerAuthored: false,
      satisfiesPxd299OwnerOverlay: false };
  }
  let binding = await inspect();
  if (mode === '--attach' && !binding.attached) {
    await call(base + '/timelines/timeline-main/edits', 'POST', {
      requestId: 'j18-creative-attach-' + sha(projectId + ':' + binding.head),
      expectedHeadRevisionId: binding.head, edits: creativeClips(binding.sources).map(clip => ({ type: 'putClip', clip })),
    }, [201]);
    binding = await inspect();
    assert.ok(binding.attached);
  }
  console.log(JSON.stringify(binding));
} catch (error) {
  const detail = /^HTTP [0-9]{3}( [A-Z_]{1,80})?$/.test(error.message) ? ' (' + error.message + ')' : '';
  console.error('J-18 creative preparation failed at ' + step + (roleInProgress ? ' [' + roleInProgress + ']' : '') + detail);
  process.exitCode = 1;
}
