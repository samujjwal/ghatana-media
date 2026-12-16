// Apply and undo an already-rendered, source-bound J11 region edit in a real project.
// Each phase takes the exact revision IDs returned by the preceding phase.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

let step = 'configuration';
try {
  const env = process.env, phase = process.argv[2];
  assert.ok(['--attach', '--apply', '--undo', '--verify'].includes(phase));
  const owner = JSON.parse(readFileSync(env.MEDIA_J11_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer); assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local'); assert.equal(owner.username, env.MEDIA_J11_OWNER_USERNAME);
  const id = name => {
    const value = env['MEDIA_J11_PROJECT_' + name];
    assert.match(value ?? '', /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
    return value;
  };
  const project = id('ID'), source = env.MEDIA_J11_SOURCE_ID, version = env.MEDIA_J11_SOURCE_VERSION;
  const editVersion = Number(env.MEDIA_J11_PROJECT_EDIT_VERSION ?? 2);
  assert.ok(editVersion === 2 || editVersion === 4);
  assert.ok(source && version);
  const token = await signIn(owner);
  async function request(path, method = 'GET', body, authenticated = true) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    return fetch('http://127.0.0.1:18090' + path, { method, redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { ...(authenticated ? { Authorization: 'Bearer ' + token } : {}),
        'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  }
  async function call(path, method, body, statuses = [200]) {
    const response = await request(path, method, body);
    assert.ok(statuses.includes(response.status), 'HTTP ' + response.status);
    return response.status === 204 ? null : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J11_WORKSPACE }, [204]);
  const base = '/dev/v1/projects/' + encodeURIComponent(project);
  const current = async () => {
    const read = await call(base);
    assert.equal(read.project.ownerPrincipalId, env.MEDIA_J11_PRINCIPAL);
    assert.equal(read.project.workspaceId, env.MEDIA_J11_WORKSPACE);
    const revision = read.currentRevision, graph = revision.timelines.find(t => t.graph.timelineId === 'region')?.graph;
    assert.ok(graph && graph.tracks.some(t => t.trackId === 'video' && t.kind === 'VIDEO'));
    return { revision, clip: graph.clips.find(c => c.clipId === 'tracked') };
  };
  const original = { artifactId: source, artifactVersionId: version };
  const now = await current();
  const key = createHash('sha256').update(source + ':' + version + ':'
    + '54085bf0aa1ca7bc2c713b855e46191b781c87edecc00616dd5a67e6b7a6f532').digest('hex');
  const lineage = '/dev/v1/region-edits/lineages/j11-' + key.slice(0, 40);
  if (phase === '--attach') {
    if (now.clip) {
      assert.deepEqual(now.clip.source, original);
      console.log(JSON.stringify({ revisionId: now.revision.revisionId }));
    } else {
      assert.equal(now.revision.revisionId, id('HEAD'));
      const time = (ticks, clock) => ({ ticks, rateNumerator: '24', rateDenominator: '1', clock });
      const clip = { clipId: 'tracked', sceneId: 'scene', trackId: 'video', source: original,
        sourceIn: time('0', 'SOURCE_PRESENTATION'), sourceOut: time('360', 'SOURCE_PRESENTATION'),
        storyStart: time('0', 'STORY'), storyDuration: time('360', 'STORY') };
      const result = await call(base + '/timelines/region/edits', 'POST', { requestId: 'j11-attach-' + key,
        expectedHeadRevisionId: now.revision.revisionId, edits: [{ type: 'putClip', clip }] }, [200, 201]);
      const after = await current();
      assert.equal(after.revision.parentRevisionId, now.revision.revisionId);
      assert.equal(after.revision.revisionId, result.revision.revisionId);
      assert.deepEqual(after.clip.source, original);
      console.log(JSON.stringify({ revisionId: after.revision.revisionId }));
    }
  } else {
    const previousRevisionId = id('ATTACHED');
    const command = { projectId: project, timelineId: 'region', clipId: 'tracked', version: editVersion, previousRevisionId };
    if (phase === '--apply') {
      assert.equal(now.revision.revisionId, previousRevisionId); assert.deepEqual(now.clip.source, original);
      const denied = await request(lineage + '/project-apply', 'POST', command, false);
      assert.equal(denied.status, 401);
      // Discard the first acknowledgement, then reconcile the exact committed head and replay.
      const first = await request(lineage + '/project-apply', 'POST', command);
      if (first.status !== 200) {
        const error = await first.json().catch(() => ({}));
        throw new Error('HTTP ' + first.status + ' ' + (error.error?.code ?? ''));
      }
      await first.body?.cancel();
      const applied = await current();
      assert.equal(applied.revision.parentRevisionId, previousRevisionId);
      assert.notDeepEqual(applied.clip.source, original);
      const replay = await call(lineage + '/project-apply', 'POST', command);
      assert.equal(replay.revisionId, applied.revision.revisionId);
      console.log(JSON.stringify({ revisionId: applied.revision.revisionId, source: applied.clip.source }));
    } else {
      command.applyRevisionId = id('APPLIED');
      if (phase === '--undo') {
        assert.equal(now.revision.revisionId, command.applyRevisionId); assert.notDeepEqual(now.clip.source, original);
        const result = await call(lineage + '/project-undo', 'POST', command);
        const restored = await current();
        assert.equal(restored.revision.parentRevisionId, command.applyRevisionId);
        assert.equal(restored.revision.revisionId, result.revisionId); assert.deepEqual(restored.clip.source, original);
        console.log(JSON.stringify({ revisionId: restored.revision.revisionId }));
      } else {
        assert.equal(now.revision.revisionId, id('RESTORED'));
        assert.equal(now.revision.parentRevisionId, command.applyRevisionId); assert.deepEqual(now.clip.source, original);
        const stale = await request(lineage + '/project-apply', 'POST', { ...command, applyRevisionId: undefined });
        assert.equal(stale.status, 409);
        console.log(JSON.stringify({ revisionId: now.revision.revisionId, restored: true }));
      }
    }
  }
} catch (error) {
  console.error('J11 project check failed at ' + step + ': ' + error.message);
  process.exitCode = 1;
}
