// Render the exact prepared DEV creative alternative through the canonical SDK.
import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { mkdir, readFile, rename, unlink, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { creativeClips, loadCreativeSources, loadPorts } from '../../../scripts/media-dev-j18-creative.mjs';
import { assertProjectReadback, assertTimelineStructure, runJ18ClientAction } from '../../../scripts/lib/media-dev-j18-client.mjs';

const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const readJson = async path => JSON.parse(await readFile(path, 'utf8'));
async function save(path, value) {
  const tmp = path + '.' + randomUUID() + '.tmp';
  try {
    await writeFile(tmp, JSON.stringify(value, null, 2) + '\n', { mode: 0o600, flag: 'wx' });
    await rename(tmp, path);
  } finally { await unlink(tmp).catch(() => {}); }
}

let step = 'configuration';
try {
  const [mode, argument] = process.argv.slice(2);
  assert.ok(['prepare', 'submit', 'inspect', 'download'].includes(mode));
  const env = process.env;
  const owner = await readJson(env.MEDIA_J18_OWNER_FILE);
  assert.equal(owner.username, env.MEDIA_J18_OWNER_USERNAME);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  const binding = await readJson(join(env.MEDIA_LOCAL_DEV_HOME, 'j18-creative-binding.json'));
  assert.equal(binding.attached, true);
  const sources = await loadCreativeSources();
  for (const [role, ref] of Object.entries(binding.sources)) assert.equal(ref.sha256, sources[role]?.digest);
  assert.equal(Object.keys(binding.sources).length, 6);
  const token = await signIn(owner);
  const identity = { tenantId: owner.tenant, principalId: env.MEDIA_J18_PRINCIPAL,
    expectedWorkspaceId: env.MEDIA_J18_WORKSPACE };
  const ports = await loadPorts({ baseUrl: 'http://127.0.0.1:18090', tenantId: owner.tenant,
    getAccessToken: () => token, defaultHeaders: { 'X-Principal-Id': identity.principalId },
    requestTimeoutMs: 15000, fetchImpl: (url, init) => fetch(url, { ...init, redirect: 'error' }) });
  step = 'project readback';
  const context = await ports.timelineClient.getContext();
  assert.equal(context.scope, 'DEV_ONLY');
  assert.equal(context.tenantId, identity.tenantId);
  assert.equal(context.principalId, identity.principalId);
  assert.equal(context.selectedAuthorizedWorkspaceId, identity.expectedWorkspaceId);
  const read = await ports.timelineClient.getProject(binding.project);
  const checked = assertProjectReadback(read, identity, identity.expectedWorkspaceId);
  assert.equal(checked.project.title, 'DEV machine-authored J18 alternative');
  assert.equal(checked.revision.revisionId, binding.head);
  const timeline = assertTimelineStructure(checked.revision, binding.timeline, creativeClips(binding.sources));
  assert.equal(timeline.semanticVersionId, binding.timelineVersion);
  const statePath = join(env.MEDIA_LOCAL_DEV_HOME, 'j18-creative-render.json');
  const requestId = 'j18-render-' + digest(binding.project + ':' + binding.head);
  const request = { ...identity, projectId: binding.project, expectedHeadRevisionId: binding.head,
    timelineId: binding.timeline, requestId, purposeRef: 'purpose-render' };
  let state;
  try { state = await readJson(statePath); } catch (error) {
    if (error.code !== 'ENOENT' || mode !== 'prepare') throw error;
    state = { schemaVersion: 1, tenantId: identity.tenantId, principalId: identity.principalId,
      workspaceId: identity.expectedWorkspaceId, projectId: binding.project, revisionId: binding.head,
      timelineVersion: binding.timelineVersion, requestId, ownerAuthored: false, satisfiesPxd299OwnerOverlay: false };
  }
  for (const [key, value] of Object.entries({ tenantId: identity.tenantId, principalId: identity.principalId,
    workspaceId: identity.expectedWorkspaceId, projectId: binding.project, revisionId: binding.head,
    timelineVersion: binding.timelineVersion, requestId })) assert.equal(state[key], value);
  if (mode === 'prepare') {
    step = 'canonical preparation';
    if (!state.preparation) {
      const result = await runJ18ClientAction({ ...request, action: 'prepare',
        resourceBudget: { maximumInputBytes: 16 * 1024 * 1024, maximumOutputBytes: 64 * 1024 * 1024 } }, ports);
      state.preparation = result.preparation;
      await save(statePath, state);
    }
    console.log(JSON.stringify({ outcome: 'PREPARED', effectDigest: state.preparation.effectDigest,
      satisfiesPxd299OwnerOverlay: false }));
  } else if (mode === 'submit') {
    step = 'confirmed canonical submission';
    assert.equal(typeof argument, 'string');
    assert.equal(argument, state.preparation?.effectDigest, 'An explicit exact prepared effect digest is required');
    state.admission = await runJ18ClientAction({ ...request, action: 'submit',
      preparation: state.preparation, confirmedEffectDigest: argument }, ports);
    await save(statePath, state);
    console.log(JSON.stringify({ outcome: state.admission.outcome, logicalJobId: state.admission.logicalJobId,
      satisfiesPxd299OwnerOverlay: false }));
  } else {
    step = 'canonical publication readback';
    assert.equal(state.admission?.outcome, 'REQUEST_ACKNOWLEDGED');
    const ack = state.admission;
    const observation = await ports.canonicalClient.getFinalRenderJobReadback(
      ack.logicalJobId, ack.requestId, ack.requestFingerprint);
    if (observation.outcome === 'OBSERVED' && observation.readObservation.effectFinality === 'PUBLISHED') {
      assert.equal(observation.j18MultitrackRenderResult?.sourceSnapshotDigest, ack.sourceSnapshotDigest);
      assert.equal(observation.j18MultitrackRenderResult?.renderProfileRef, ack.renderProfileRef);
    }
    if (mode === 'download') {
      assert.ok(argument && observation.readObservation?.effectFinality === 'PUBLISHED');
      const bundle = await ports.render.readJ18MultitrackPlaybackBundle(observation,
        { maxVideoBytes: 64 * 1024 * 1024, maxCaptionBytes: 1024 * 1024 });
      await mkdir(resolve(argument), { mode: 0o700 });
      await writeFile(join(resolve(argument), 'master.mp4'), bundle.video, { mode: 0o600, flag: 'wx' });
      await writeFile(join(resolve(argument), 'captions.vtt'), bundle.captions, { mode: 0o600, flag: 'wx' });
      console.log(JSON.stringify({ outcome: 'DOWNLOADED', videoSha256: digest(bundle.video),
        captionsSha256: digest(bundle.captions), satisfiesPxd299OwnerOverlay: false }));
    } else {
      console.log(JSON.stringify({ outcome: observation.outcome,
        effectFinality: observation.readObservation?.effectFinality ?? 'UNKNOWN', satisfiesPxd299OwnerOverlay: false }));
    }
  }
} catch {
  console.error('J-18 creative render failed at ' + step);
  process.exitCode = 1;
}
