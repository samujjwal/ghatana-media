// Prepare a dedicated project and empty video track. Source attachment remains
// subject to the existing project/source authority when the project is used.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

let step = 'owner configuration';
try {
  const env = process.env;
  const owner = JSON.parse(readFileSync(env.MEDIA_J11_OWNER_FILE, 'utf8'));
  assert.equal(owner.username, env.MEDIA_J11_OWNER_USERNAME);
  assert.equal(owner.issuer, issuer); assert.equal(owner.clientId, client); assert.equal(owner.tenant, 'media-local');
  const source = env.MEDIA_J11_SOURCE_ID, version = env.MEDIA_J11_SOURCE_VERSION;
  assert.match(source ?? '', /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
  assert.match(version ?? '', /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
  const digest = '54085bf0aa1ca7bc2c713b855e46191b781c87edecc00616dd5a67e6b7a6f532';
  const token = await signIn(owner);
  async function call(path, method = 'GET', body, statuses = [200]) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    assert.ok(statuses.includes(response.status), 'HTTP ' + response.status);
    return response.status === 204 ? null : response.json();
  }
  assert.equal((await call('/dev/v1/context')).principalId, env.MEDIA_J11_PRINCIPAL);
  const inspect = process.argv.includes('--inspect');
  if (!inspect) await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J11_WORKSPACE }, [204]);
  const key = 'j11-project-' + createHash('sha256').update(env.MEDIA_J11_WORKSPACE + ':' + source + ':' + version).digest('hex');
  let project;
  if (process.argv.includes('--inspect-rendered')) {
    const id = env.MEDIA_J11_PROJECT_ID;
    assert.match(id ?? '', /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
    ({ project } = await call('/dev/v1/projects/' + encodeURIComponent(id)));
  } else {
    ({ project } = await call('/dev/v1/projects', 'POST', { requestId: key,
      selectedAuthorizedWorkspaceId: env.MEDIA_J11_WORKSPACE, title: 'J-11 tracked region' }, [200, 201]));
  }
  assert.equal(project.ownerPrincipalId, env.MEDIA_J11_PRINCIPAL);
  assert.equal(project.workspaceId, env.MEDIA_J11_WORKSPACE);
  const base = '/dev/v1/projects/' + encodeURIComponent(project.projectId);
  const current = async () => (await call(base)).currentRevision;
  let revision = await current();
  if (!inspect && !revision.timelines.length) {
    await call(base + '/timelines', 'POST', { requestId: key + '-timeline',
      expectedHeadRevisionId: revision.revisionId, timelineId: 'region' }, [201]);
    revision = await current();
  }
  let graph = revision.timelines.find(t => t.graph.timelineId === 'region')?.graph;
  assert.ok(graph);
  if (!inspect && !graph.scenes.length && !graph.tracks.length) {
    await call(base + '/timelines/region/edits', 'POST', { requestId: key + '-track',
      expectedHeadRevisionId: revision.revisionId, edits: [
        { type: 'addScene', sceneId: 'scene', order: 0 },
        { type: 'addTrack', trackId: 'video', sceneId: 'scene', trackKind: 'VIDEO', order: 0 },
      ] }, [201]);
    revision = await current();
    graph = revision.timelines.find(t => t.graph.timelineId === 'region')?.graph;
  }
  assert.equal(graph.scenes.length, 1); assert.equal(graph.tracks.length, 1);
  assert.equal(graph.tracks[0].trackId, 'video'); assert.equal(graph.tracks[0].kind, 'VIDEO');
  for (const clip of graph.clips) {
    assert.equal(clip.trackId, 'video');
    if (clip.source.artifactId === source && clip.source.artifactVersionId === version) continue;
    // An applied edit must be the exact derivative of this source-bound J11 lineage.
    const key = createHash('sha256').update(source + ':' + version + ':' + digest).digest('hex');
    const lineage = await call('/dev/v1/region-edits/lineages/j11-' + key.slice(0, 40));
    assert.equal(lineage.versions[0].artifact.artifactId, source);
    assert.equal(lineage.versions[0].artifact.artifactVersionId, version);
    const edited = lineage.versions.find(v => v.kind === 'EDIT'
      && v.artifact.artifactId === clip.source.artifactId
      && v.artifact.artifactVersionId === clip.source.artifactVersionId);
    assert.ok(edited);
    assert.deepEqual(clip.source, { artifactId: edited.artifact.artifactId,
      artifactVersionId: edited.artifact.artifactVersionId });
  }
  let timelineVersion = revision.timelines.find(t => t.graph.timelineId === 'region').semanticVersionId;
  assert.ok(timelineVersion);
  let restoreRevision;
  if (process.argv.includes('--inspect-undo')) {
    assert.equal(revision.revisionId, env.MEDIA_J11_APPLIED_REVISION);
    assert.equal(revision.parentRevisionId, env.MEDIA_J11_ATTACHED_REVISION);
    assert.ok(graph.clips.length === 1 && graph.clips[0].clipId === 'tracked');
    const prior = (await call(base + '/revisions/' + encodeURIComponent(revision.parentRevisionId))).revision;
    assert.equal(prior.revisionId, revision.parentRevisionId);
    const timeline = prior.timelines.find(t => t.graph.timelineId === 'region');
    assert.ok(timeline?.semanticVersionId && timeline.graph.clips.length === 1);
    assert.equal(timeline.graph.clips[0].clipId, 'tracked');
    assert.deepEqual(timeline.graph.clips[0].source, { artifactId: source, artifactVersionId: version });
    restoreRevision = prior.revisionId;
    timelineVersion = timeline.semanticVersionId;
  }
  let rendered;
  if (inspect) {
    const sourceKey = createHash('sha256').update(source + ':' + version + ':' + digest).digest('hex');
    const lineage = await call('/dev/v1/region-edits/lineages/j11-' + sourceKey.slice(0, 40));
    assert.equal(lineage.versions[0].artifact.artifactId, source);
    assert.equal(lineage.versions[0].artifact.artifactVersionId, version);
    const edit = lineage.versions.findLast(v => v.kind === 'EDIT');
    assert.ok(edit?.artifact?.sha256);
    rendered = { artifactId: edit.artifact.artifactId, artifactVersionId: edit.artifact.artifactVersionId,
      sha256: edit.artifact.sha256 };
  }
  console.log(JSON.stringify({ project: project.projectId, head: revision.revisionId, timeline: 'region', timelineVersion, track: 'video',
    source, version, sha256: digest, principal: env.MEDIA_J11_PRINCIPAL, workspace: env.MEDIA_J11_WORKSPACE,
    ...(restoreRevision ? { revision: restoreRevision } : {}),
    ...(rendered ? { rendered } : {}) }));
} catch (error) {
  console.error('J-11 project preparation failed at ' + step + ': ' + error.message);
  process.exitCode = 1;
}
