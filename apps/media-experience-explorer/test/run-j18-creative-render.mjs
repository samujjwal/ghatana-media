// Render the exact prepared DEV creative alternative through the canonical SDK.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { creativeClips, loadCreativeSources, loadPorts } from '../../../scripts/media-dev-j18-creative.mjs';
import { assertProjectReadback, assertTimelineStructure, J18_GENERATED_PROFILE, runJ18ClientAction } from '../../../scripts/lib/media-dev-j18-client.mjs';
import { assertJ18Published, saveJ18State, submitJ18Once, verifyJ18Master } from '../../../scripts/lib/media-dev-j18-publication.mjs';

const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const readJson = async path => JSON.parse(await readFile(path, 'utf8'));

let step = 'configuration';
try {
  const [mode, argument] = process.argv.slice(2);
  assert.ok(['prepare', 'submit', 'retry', 'inspect', 'download'].includes(mode));
  const env = process.env;
  const owner = await readJson(env.MEDIA_J18_OWNER_FILE);
  assert.equal(owner.username, env.MEDIA_J18_OWNER_USERNAME);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  const generated = ['3', '4'].includes(env.MEDIA_J18_RENDER_GENERATION);
  const spaceReplacement = env.MEDIA_J18_RENDER_GENERATION === '4';
  const binding = await readJson(join(env.MEDIA_LOCAL_DEV_HOME,
    generated ? 'j18-generated-creative-binding.json' : 'j18-creative-binding.json'));
  if (generated) {
    assert.equal(binding.creativeScenario, 'DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE');
    assert.equal(binding.ownerAuthored, false);
    assert.equal(binding.satisfiesPxd299OwnerOverlay, false);
  }
  assert.equal(binding.attached, true);
  const sources = await loadCreativeSources();
  for (const [role, ref] of Object.entries(binding.sources)) assert.equal(ref.sha256, sources[role]?.digest);
  assert.equal(Object.keys(binding.sources).length, 6);
  const token = await signIn(owner);
  const identity = { tenantId: owner.tenant, principalId: env.MEDIA_J18_PRINCIPAL,
    expectedWorkspaceId: env.MEDIA_J18_WORKSPACE };
  const ports = await loadPorts({ baseUrl: 'http://127.0.0.1:18090', tenantId: owner.tenant,
    bearerToken: token, getAccessToken: () => token, defaultHeaders: { 'X-Principal-Id': identity.principalId },
    requestTimeoutMs: 15000, fetchImpl: (url, init) => fetch(url, { ...init, redirect: 'error' }) });
  step = 'host context readback';
  const context = await ports.timelineClient.getContext();
  assert.equal(context.scope, 'DEV_ONLY');
  assert.equal(context.tenantId, identity.tenantId);
  assert.equal(context.principalId, identity.principalId);
  assert.equal(context.selectedAuthorizedWorkspaceId, identity.expectedWorkspaceId);
  step = 'project readback';
  const read = await ports.timelineClient.getProject(binding.project);
  const checked = assertProjectReadback(read, identity, identity.expectedWorkspaceId);
  assert.equal(checked.project.title, 'DEV machine-authored J18 alternative');
  assert.equal(checked.revision.revisionId, binding.head);
  step = 'timeline readback';
  const timeline = assertTimelineStructure(checked.revision, binding.timeline, creativeClips(binding.sources));
  assert.equal(timeline.semanticVersionId, binding.timelineVersion);
  const replacement = env.MEDIA_J18_RENDER_GENERATION === '2';
  const proof = replacement ? JSON.parse(env.MEDIA_J18_PRIOR_NO_EFFECT) : null;
  if (replacement) {
    const prior = await readJson(join(env.MEDIA_LOCAL_DEV_HOME, 'j18-creative-render.json'));
    assert.equal(prior.admission?.outcome, 'OUTCOME_UNKNOWN');
    assert.equal(proof.requestId, prior.requestId);
    assert.equal(proof.effectDigest, prior.preparation.effectDigest);
    assert.equal(proof.sourceDigest, prior.preparation.sourceSnapshot.snapshotDigest);
    assert.ok(proof.jobId);
  }
  const spaceProof = spaceReplacement ? JSON.parse(env.MEDIA_J18_PRIOR_SPACE_FAILURE) : null;
  if (spaceReplacement) {
    const prior = await readJson(join(env.MEDIA_LOCAL_DEV_HOME, 'j18-generated-creative-render.json'));
    assert.equal(prior.admission?.outcome, 'REQUEST_ACKNOWLEDGED');
    assert.equal(spaceProof.requestId, prior.requestId);
    assert.equal(spaceProof.jobId, prior.admission.logicalJobId);
    assert.equal(spaceProof.effectDigest, prior.preparation.effectDigest);
    assert.equal(spaceProof.sourceDigest, prior.preparation.sourceSnapshot.snapshotDigest);
  }
  const statePath = join(env.MEDIA_LOCAL_DEV_HOME, spaceReplacement ? 'j18-generated-creative-render-r2.json'
    : generated ? 'j18-generated-creative-render.json'
    : replacement ? 'j18-creative-render-r2.json' : 'j18-creative-render.json');
  const requestId = 'j18-render-' + digest(binding.project + ':' + binding.head
    + (spaceReplacement ? ':generated-v2' : generated ? ':generated-v1' : replacement ? ':r2' : ''));
  const request = { ...identity, projectId: binding.project, expectedHeadRevisionId: binding.head,
    timelineId: binding.timeline, requestId, purposeRef: 'purpose-render',
    ...(generated ? { expectedProfile: J18_GENERATED_PROFILE } : {}) };
  let state;
  try { state = await readJson(statePath); } catch (error) {
    if (error.code !== 'ENOENT' || mode !== 'prepare') throw error;
    state = { schemaVersion: 1, tenantId: identity.tenantId, principalId: identity.principalId,
      workspaceId: identity.expectedWorkspaceId, projectId: binding.project, revisionId: binding.head,
      timelineVersion: binding.timelineVersion, requestId, ownerAuthored: false, satisfiesPxd299OwnerOverlay: false };
    if (replacement) state.priorNoEffect = proof;
    if (spaceReplacement) state.priorSpaceFailure = spaceProof;
  }
  if (replacement) assert.deepEqual(state.priorNoEffect, proof);
  if (spaceReplacement) assert.deepEqual(state.priorSpaceFailure, spaceProof);
  for (const [key, value] of Object.entries({ tenantId: identity.tenantId, principalId: identity.principalId,
    workspaceId: identity.expectedWorkspaceId, projectId: binding.project, revisionId: binding.head,
    timelineVersion: binding.timelineVersion, requestId })) assert.equal(state[key], value);
  if (mode === 'prepare') {
    step = 'canonical preparation';
    if (!state.preparation) {
      const result = await runJ18ClientAction({ ...request, action: 'prepare',
        resourceBudget: { maximumInputBytes: 16 * 1024 * 1024, maximumOutputBytes: 64 * 1024 * 1024,
          ...(generated ? { creativeProfile: 'generated' } : {}) } }, ports);
      state.preparation = result.preparation;
      await saveJ18State(statePath, state);
    }
    console.log(JSON.stringify({ outcome: 'PREPARED', effectDigest: state.preparation.effectDigest,
      satisfiesPxd299OwnerOverlay: false }));
  } else if (mode === 'submit' || mode === 'retry') {
    step = 'confirmed canonical submission';
    assert.equal(typeof argument, 'string');
    assert.equal(argument, state.preparation?.effectDigest, 'An explicit exact prepared effect digest is required');
    assert.equal(argument, state.preparation?.effectDigest);
    state.admission = await submitJ18Once(statePath, { requestId, projectId: binding.project,
      revisionId: binding.head, timelineVersion: binding.timelineVersion }, preparation => {
      assert.equal(preparation.effectDigest, argument);
      return runJ18ClientAction({ ...request, action: 'submit', preparation, confirmedEffectDigest: argument }, ports);
      }, mode === 'retry', env.MEDIA_J18_REQUIRE_FRESH_SUBMISSION === '1');
    console.log(JSON.stringify({ outcome: state.admission.outcome, logicalJobId: state.admission.logicalJobId,
      satisfiesPxd299OwnerOverlay: false }));
  } else {
    step = 'canonical publication readback';
    assert.equal(state.admission?.outcome, 'REQUEST_ACKNOWLEDGED');
    const ack = state.admission;
    const observation = await ports.canonicalClient.getFinalRenderJobReadback(
      ack.logicalJobId, ack.requestId, ack.requestFingerprint);
    if (observation.outcome === 'OBSERVED' && observation.readObservation.effectFinality === 'PUBLISHED') {
      assertJ18Published(observation, ack, { tenantId: identity.tenantId, projectId: binding.project,
        revisionId: binding.head, timelineId: binding.timeline, timelineVersion: binding.timelineVersion }, state.preparation);
    }
    if (mode === 'download') {
      assert.ok(argument && observation.readObservation?.effectFinality === 'PUBLISHED');
      const bundle = await ports.render.readJ18MultitrackPlaybackBundle(observation,
        { maxVideoBytes: 64 * 1024 * 1024, maxCaptionBytes: 1024 * 1024 });
      await mkdir(resolve(argument), { mode: 0o700 });
      await writeFile(join(resolve(argument), 'master.mp4'), bundle.video, { mode: 0o600, flag: 'wx' });
      await writeFile(join(resolve(argument), 'captions.vtt'), bundle.captions, { mode: 0o600, flag: 'wx' });
      const verified = await verifyJ18Master(resolve(argument), bundle.video, bundle.captions,
        observation.j18MultitrackRenderResult, sources.caption.bytes);
      console.log(JSON.stringify({ outcome: 'DOWNLOADED_AND_DECODED', ...verified, satisfiesPxd299OwnerOverlay: false }));
    } else {
      console.log(JSON.stringify({ outcome: observation.outcome,
        effectFinality: observation.readObservation?.effectFinality ?? 'UNKNOWN', satisfiesPxd299OwnerOverlay: false }));
    }
  }
} catch (error) {
  console.error('J-18 creative render failed at ' + step + ' (' + (error.code ?? error.name ?? 'error') + ')');
  process.exitCode = 1;
}
