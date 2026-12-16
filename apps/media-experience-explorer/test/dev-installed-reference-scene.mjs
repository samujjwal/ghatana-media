// Installed J-10: exact reference, authored video, independently decoded continuity and readback.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const env = process.env;
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const digest = '54a41726fe34a405d95502505d0fa225f1024bb2671a7996bfc0d197c355a760';
const file = 'test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/source/png/big_buck_bunny_02401.png';
const base = '/dev/v1/reference-scenes';

async function run() {
  const owner = JSON.parse(readFileSync(env.MEDIA_J10_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, env.MEDIA_J10_OWNER_USERNAME);
  const token = await signIn(owner);
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    // Graph binding is restricted to Media's own loopback interface. The installed
    // target verifier pins this container before we send the OIDC token on stdin.
    if (method === 'POST' && /^\/dev\/v1\/projects\/[a-f0-9-]+\/scene-graphs\/bindings$/.test(path)) {
      const container = env.MEDIA_J10_CONTAINER;
      assert.match(container ?? '', /^[a-f0-9]{64}$/);
      const payload = Buffer.from(JSON.stringify(body));
      const headers = Buffer.from(`POST ${path} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${token}\r\n`
        + `X-Tenant-Id: ${owner.tenant}\r\nContent-Type: application/json\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n`);
      const raw = execFileSync('docker', ['exec', '-i', container, 'nc', '-w', '120', '127.0.0.1', '8090'],
        { input: Buffer.concat([headers, payload]), timeout: 130000, maxBuffer: 5 * 1024 * 1024 });
      const split = raw.indexOf('\r\n\r\n');
      assert.ok(split > 0 && split < 16384);
      const responseHeaders = raw.subarray(0, split).toString('ascii');
      const status = Number(/^HTTP\/1\.[01] (\d{3})/.exec(responseHeaders)?.[1]);
      const length = Number(/\r\nContent-length: (\d+)/i.exec(responseHeaders)?.[1]);
      const responseBody = raw.subarray(split + 4);
      assert.equal(responseBody.length, length);
      const result = { status, body: JSON.parse(responseBody) };
      if (![expected].flat().includes(result.status)) {
        throw new Error(method + ' ' + path + ' HTTP ' + result.status + ' ' + (result.body.error?.code ?? ''));
      }
      return result.body;
    }
    const binary = Buffer.isBuffer(body);
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(120000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
      body: binary ? body : JSON.stringify(body),
    });
    if (![expected].flat().includes(response.status)) {
      const error = await response.json().catch(() => ({}));
      throw new Error(method + ' ' + path.split('?')[0] + ' HTTP '
        + response.status + ' ' + (error.error?.code ?? ''));
    }
    if (response.status === 204) return null;
    return path.includes('/content?') ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J10_WORKSPACE }, 204);
  async function content(artifact) {
    const query = new URLSearchParams({ versionId: artifact.artifactVersionId, version: 'sha256:' + artifact.sha256 });
    const bytes = await call('/dev/v1/artifacts/' + encodeURIComponent(artifact.artifactId) + '/content?' + query,
      'GET', undefined, 206, { Range: 'bytes=0-' + (artifact.sizeBytes - 1) });
    assert.equal(sha(bytes), artifact.sha256);
    return bytes;
  }
  async function verify(result) {
    assert.equal(result.outcome, 'CONTINUITY_PASSED');
    assert.equal(result.manifest.generator.kind, 'AUTHORED_TEMPLATE');
    assert.equal(result.manifest.generator.generativeModelUsed, false);
    assert.equal(result.manifest.continuityBindingVersion, 1);
    assert.equal(result.scenes.length, 3);
    const sceneBytes = [];
    for (const [index, scene] of result.scenes.entries()) {
      const observation = result.manifest.scenes[index].continuityObservation;
      assert.deepEqual(observation.candidate, result.manifest.scenes[index].artifact);
      assert.equal(observation.candidate.artifactId, scene.artifactId);
      assert.equal(observation.candidate.artifactVersionId, scene.artifactVersionId);
      assert.equal(observation.candidate.sha256, scene.sha256);
      assert.deepEqual(observation.referenceSet, result.manifest.set);
      assert.equal(observation.specSha256, result.manifest.specSha256);
      assert.deepEqual(observation.metrics, result.manifest.scenes[index].metrics);
      assert.equal(observation.method, 'DETERMINISTIC_PIXEL_METRICS');
      const bytes = await content(scene);
      sceneBytes.push(bytes);
      const script = `import sys,io,hashlib
from PIL import Image
im=Image.open(io.BytesIO(sys.stdin.buffer.read())).convert("RGBA")
assert im.size == (320,180)
raw=im.tobytes()
argb=bytearray(len(raw))
argb[0::4],argb[1::4],argb[2::4],argb[3::4]=raw[3::4],raw[0::4],raw[1::4],raw[2::4]
print(hashlib.sha256(argb).hexdigest())`;
      const pixelDigest = execFileSync('python3', ['-c', script], { input: bytes, timeout: 15000 }).toString().trim();
      assert.equal(pixelDigest, result.manifest.scenes[index].pixelSha256);
      assert.ok(result.manifest.scenes[index].metrics);
    }
    return sceneBytes;
  }
  async function verifyVideo(result, sceneBytes, candidate, observation) {
    assert.equal(candidate.contentType, 'video/mp4');
    assert.equal(observation.contentType, 'application/json');
    const video = await content(candidate);
    const measured = JSON.parse((await content(observation)).toString('utf8'));
    assert.equal(measured.schema, 'media.dev.reference-video-continuity.v1');
    assert.equal(measured.candidate.artifactId, candidate.artifactId);
    assert.equal(measured.candidate.artifactVersionId, candidate.artifactVersionId);
    assert.equal(measured.candidate.sha256, candidate.sha256);
    assert.equal(measured.run.artifactId, result.runId);
    assert.deepEqual(measured.referenceSet, result.manifest.set);
    assert.deepEqual(measured.sceneObservations, result.manifest.scenes);
    assert.equal(measured.outcome, 'CONTINUITY_PASSED');
    assert.equal(measured.metrics.frameCount, 36);
    assert.equal(measured.metrics.passed, true);
    const independent = `import sys,json,base64,io,subprocess,math
from PIL import Image
v=json.load(sys.stdin); video=base64.b64decode(v['video']); scenes=[Image.open(io.BytesIO(base64.b64decode(x))).convert('RGB') for x in v['scenes']]
probe=json.loads(subprocess.run(['ffprobe','-v','error','-select_streams','v:0','-show_entries','stream=codec_name,width,height,avg_frame_rate,nb_frames','-of','json','pipe:0'],input=video,stdout=subprocess.PIPE,check=True).stdout)['streams'][0]
assert (probe['codec_name'],probe['width'],probe['height'],probe['avg_frame_rate'],int(probe['nb_frames']))==('h264',320,180,'12/1',36)
raw=subprocess.run(['ffmpeg','-v','error','-xerror','-i','pipe:0','-map','0:v:0','-pix_fmt','rgb24','-f','rawvideo','pipe:1'],input=video,stdout=subprocess.PIPE,check=True).stdout
size=320*180*3; assert len(raw)==size*36
def luma(b): return [(299*b[i]+587*b[i+1]+114*b[i+2])//1000 for i in range(0,len(b),3)]
refs=[luma(x.tobytes()) for x in scenes]; minimum=1.0
for n in range(36):
 a=luma(raw[n*size:(n+1)*size]); b=refs[n//12]; count=len(a); ma=sum(a)/count; mb=sum(b)/count
 va=sum((x-ma)**2 for x in a)/count; vb=sum((x-mb)**2 for x in b)/count; cov=sum((x-ma)*(y-mb) for x,y in zip(a,b))/count
 score=((2*ma*mb+6.5025)*(2*cov+58.5225))/((ma*ma+mb*mb+6.5025)*(va+vb+58.5225)); minimum=min(minimum,score)
assert minimum>=0.90,minimum
print(minimum)`;
    const payload = JSON.stringify({ video: video.toString('base64'), scenes: sceneBytes.map(b => b.toString('base64')) });
    const minimum = Number(execFileSync('python3', ['-c', independent], { input: payload, timeout: 60000, maxBuffer: 1024 * 1024 }).toString());
    assert.ok(minimum >= 0.90);
  }
  async function createVideo(result) {
    const key = 'j10-video-' + sha(result.runId).slice(0, 32);
    const output = { width: 320, height: 180, frameRate: { numerator: 12, denominator: 1 },
      durationMilliseconds: 3000, outputProfileRef: 'media.dev.reference-template.h264-320x180-12fps.v1' };
    const path = base + '/runs/' + encodeURIComponent(result.runId) + '/candidate-videos';
    const video = await call(path, 'POST', { requestId: key, output }, [200, 201]);
    assert.equal(video.document.generator.kind, 'AUTHORED_TEMPLATE');
    assert.equal(video.document.run.artifactId, result.runId);
    const continuityPath = base + '/candidate-videos/' + encodeURIComponent(video.artifact.artifactId) + '/continuity';
    const observation = await call(continuityPath, 'POST', { requestId: key + '-continuity' }, [200, 201]);
    assert.equal((await call(path, 'POST', { requestId: key, output })).artifact.artifactId, video.artifact.artifactId);
    assert.equal((await call(continuityPath, 'POST', { requestId: key + '-continuity' })).artifact.artifactId, observation.artifact.artifactId);
    return { candidate: video.artifact, observation: observation.artifact };
  }
  if (['--register-project-license', '--prepare-project-candidate'].includes(process.argv[2])) {
    const binding = JSON.parse(readFileSync(env.MEDIA_J10_BINDING_FILE, 'utf8'));
    assert.equal(binding.bindingRevision, 2);
    const bytes = readFileSync(file);
    assert.equal(sha(bytes), digest);
    if (process.argv[2] === '--register-project-license') {
      // Older exact uploads can predate the format-verification requirement.
      // Re-submit these same licensed bytes only if the current owner-scoped
      // project lookup refuses them. Dedup must preserve the exact source.
      const key = 'j10-' + sha(env.MEDIA_J10_WORKSPACE + ':' + digest);
      const { project } = await call('/dev/v1/projects', 'POST', {
        selectedAuthorizedWorkspaceId: env.MEDIA_J10_WORKSPACE, title: 'J-10 licensed reference', requestId: key,
      }, [200, 201]);
      const metadataPath = '/dev/v1/projects/' + encodeURIComponent(project.projectId)
        + '/source-artifacts/' + encodeURIComponent(binding.sourceId) + '/metadata';
      const response = await fetch('http://127.0.0.1:18090' + metadataPath, {
        redirect: 'error', signal: AbortSignal.timeout(30000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant },
      });
      const metadata = await response.json();
      if (response.status === 404) {
        assert.equal(metadata.error?.code, 'SOURCE_ARTIFACT_NOT_FOUND');
        const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant,
          principalId: env.MEDIA_J10_PRINCIPAL, fileName: 'big-buck-bunny-02401.png', contentType: 'image/png',
          expectedSizeBytes: bytes.length, expectedSha256: digest, classification: 'INTERNAL', retention: 'PT1H',
          metadata: {} }, 201, { 'Idempotency-Key': key + '-project-format-v1' });
        const path = '/api/v1/artifacts/uploads/' + encodeURIComponent(upload.uploadId);
        if (upload.bytesReceived === 0) await call(path + '/chunks/0', 'PUT', bytes, 200, { 'X-Chunk-SHA256': digest });
        else assert.equal(upload.bytesReceived, bytes.length);
        const artifact = await call(path + '/complete', 'POST', undefined, 201);
        assert.equal(artifact.artifactId, binding.sourceId);
        assert.equal(artifact.sha256, digest);
      } else {
        assert.equal(response.status, 200);
        assert.equal(metadata.artifactVersionId, binding.sourceVersion);
        assert.equal(metadata.sha256, digest);
      }
      const verified = await call(metadataPath);
      assert.equal(verified.artifactVersionId, binding.sourceVersion);
      assert.equal(verified.sha256, digest);
      const rightsPath = '/dev/v1/rights/artifacts/' + encodeURIComponent(binding.sourceId)
        + '/versions/' + encodeURIComponent(binding.sourceVersion) + '/attestations';
      const current = await call(rightsPath);
      const renewed = current.attestations.some(a => a.origin === 'VERIFIED_LICENSE'
        && a.contentSha256 === digest
        && a.licenseProvenance.catalogEntryId === 'blender-big-buck-bunny-j10-reference-frame-02401'
        && a.licenseProvenance.catalogVersion === '1.4')
        && ['reference-scene.run', 'media.project.source-asset.attach']
          .every(purpose => current.processingAdmissionByPurpose[purpose]?.verdict === 'ADMITTED');
      if (!renewed) {
        const secretPath = env.MEDIA_J10_REGISTRAR_SECRET_FILE;
        const stat = lstatSync(secretPath);
        assert.ok(stat.isFile() && (stat.mode & 0o077) === 0, 'private scoped registrar credential required');
        const auth = await fetch(issuer + '/protocol/openid-connect/token', { method: 'POST', redirect: 'error',
          signal: AbortSignal.timeout(15000), body: new URLSearchParams({ grant_type: 'client_credentials',
            client_id: 'media-license-source-registrar', client_secret: readFileSync(secretPath, 'utf8').trim() }) });
        assert.equal(auth.status, 200, 'scoped registrar authentication');
        const registrar = (await auth.json()).access_token;
        assert.ok(typeof registrar === 'string' && registrar.length > 16);
        const registered = await call('/dev/v1/rights/license-registrations', 'POST', {
          catalogEntryId: 'blender-big-buck-bunny-j10-reference-frame-02401', artifactId: binding.sourceId,
          artifactVersionId: binding.sourceVersion,
        }, [200, 201], { Authorization: 'Bearer ' + registrar });
        assert.equal(registered.contentSha256, digest);
        assert.equal(registered.licenseProvenance.catalogVersion, '1.4');
      }
    }
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(binding.sourceId)
      + '/versions/' + encodeURIComponent(binding.sourceVersion) + '/attestations');
    for (const purpose of ['reference-scene.run', 'media.project.source-asset.attach']) {
      assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED');
    }
    assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
      && a.licenseProvenance.catalogEntryId === 'blender-big-buck-bunny-j10-reference-frame-02401'
      && a.licenseProvenance.catalogVersion === '1.4'));
    if (process.argv[2] === '--register-project-license') {
      console.log(JSON.stringify({ sourceId: binding.sourceId, sourceVersion: binding.sourceVersion, sha256: digest }));
      return;
    }
    const setRequestId = 'j10-project-set-' + sha(binding.referenceSetId + ':license-1.4').slice(0, 32);
    const set = await call(base + '/reference-sets', 'POST', { requestId: setRequestId,
      name: 'Licensed project frame', references: [{ referenceId: 'hero', artifactId: binding.sourceId,
        artifactVersionId: binding.sourceVersion }] }, [200, 201]);
    assert.notEqual(set.referenceSetId, binding.referenceSetId);
    const requestId = 'j10-project-run-' + sha(binding.runId + ':license-1.4').slice(0, 32);
    const request = { requestId, mode: 'TEMPLATE', referenceSetId: set.referenceSetId,
      template: { id: 'product-spotlight', version: 1 }, seed: 12, sceneCount: 3,
      parameters: { palette: ['#101828', '#334155', '#FACC15'], subject: { referenceId: 'hero', height: 0.5 }, sparkles: 12 } };
    const result = await call(base + '/runs', 'POST', request, [200, 201]);
    const scenes = await verify(result);
    const video = await createVideo(result);
    await verifyVideo(result, scenes, video.candidate, video.observation);
    console.log(JSON.stringify({ bindingRevision: 2, runId: result.runId, referenceSetId: set.referenceSetId,
      sourceId: binding.sourceId, sourceVersion: binding.sourceVersion, ...video }));
    return;
  }
  if (['--prepare-project-binding', '--prepare-project-graphs', '--bind-project'].includes(process.argv[2])) {
    const binding = JSON.parse(readFileSync(env.MEDIA_J10_BINDING_FILE, 'utf8'));
    assert.equal(binding.bindingRevision, 2);
    const result = await call(base + '/runs/' + encodeURIComponent(binding.runId));
    assert.equal(result.manifestArtifact.artifactId, binding.runId);
    assert.equal(result.manifest.references[0].artifactId, binding.sourceId);
    assert.equal(result.manifest.references[0].artifactVersionId, binding.sourceVersion);
    const key = 'j10-' + sha(env.MEDIA_J10_WORKSPACE + ':' + digest);
    const created = await call('/dev/v1/projects', 'POST', {
      selectedAuthorizedWorkspaceId: env.MEDIA_J10_WORKSPACE, title: 'J-10 licensed reference', requestId: key,
    }, [200, 201]);
    const projectId = created.project.projectId;
    const projectPath = '/dev/v1/projects/' + encodeURIComponent(projectId);
    const timelineId = 'reference-timeline';
    const { revision: timeline } = await call(projectPath + '/timelines', 'POST', {
      expectedHeadRevisionId: created.initialRevision.revisionId, timelineId, requestId: key + '-timeline',
    }, 201);
    const source = (artifactId, artifactVersionId) => ({ artifactId, artifactVersionId });
    const original = source(binding.sourceId, binding.sourceVersion);
    const candidate = source(binding.candidate.artifactId, binding.candidate.artifactVersionId);
    const scenes = result.manifest.scenes;
    const sources = [candidate, ...scenes.map(scene => source(scene.artifact.artifactId,
      scene.artifact.artifactVersionId)), original];
    function facts(stage, revision) {
      const selected = revision.timelines.find(t => t.graph.timelineId === timelineId);
      assert.ok(selected);
      return { stage, projectId, workspaceId: env.MEDIA_J10_WORKSPACE, revisionId: revision.revisionId,
        timelineId, timelineSemanticVersionId: selected.semanticVersionId, sources,
        sourceDigests: [binding.candidate.sha256, ...scenes.map(scene => scene.artifact.sha256), digest] };
    }
    if (process.argv[2] === '--prepare-project-binding') {
      console.log(JSON.stringify(facts('TIMELINE_EDIT', timeline)));
      return;
    }
    const time = (ticks, clock) => ({ ticks: String(ticks), rateNumerator: '1000', rateDenominator: '1', clock });
    const edits = [];
    for (const [i, scene] of scenes.entries()) {
      const sceneId = 'scene-' + i;
      edits.push({ type: 'addScene', sceneId, order: i });
      const assets = [candidate, source(scene.artifact.artifactId, scene.artifact.artifactVersionId), original];
      for (const [layer, asset] of assets.entries()) {
        const trackId = 'track-' + i + '-' + layer;
        edits.push({ type: 'addTrack', trackId, sceneId, trackKind: 'VIDEO', order: layer });
        const sourceStart = layer === 0 ? i * 1000 : 0;
        edits.push({ type: 'putClip', clip: { clipId: 'clip-' + i + '-' + layer, sceneId, trackId, source: asset,
          sourceIn: time(sourceStart, 'SOURCE_PRESENTATION'), sourceOut: time(sourceStart + 1000, 'SOURCE_PRESENTATION'),
          storyStart: time(i * 1000, 'STORY'), storyDuration: time(1000, 'STORY') } });
      }
    }
    const { revision: edited } = await call(projectPath + '/timelines/' + timelineId + '/edits', 'POST', {
      expectedHeadRevisionId: timeline.revisionId, requestId: key + '-timeline-edit', edits,
    }, 201);
    if (process.argv[2] === '--prepare-project-graphs') {
      console.log(JSON.stringify(facts('SCENE_GRAPH_BIND', edited)));
      return;
    }
    const graphs = scenes.map((scene, i) => ({ sceneGraphId: 'reference-graph-' + i, semanticVersion: 'v1',
      content: { schema: 'media.dev.reference-scene-graph.v1', runId: binding.runId, sceneIndex: i,
        generator: result.manifest.generator, candidate,
        observation: source(binding.observation.artifactId, binding.observation.artifactVersionId),
        source: original, sceneArtifact: source(scene.artifact.artifactId, scene.artifact.artifactVersionId),
        placed: scene.placed },
      sources: [candidate, source(scene.artifact.artifactId, scene.artifact.artifactVersionId), original]
        .map(s => ({ artifactId: s.artifactId, versionId: s.artifactVersionId })) }));
    const request = { expectedHeadRevisionId: edited.revisionId, timelineId, requestId: key + '-graph-bind', graphs };
    const saved = await call(projectPath + '/scene-graphs/bindings', 'POST', request, 201);
    assert.equal(saved.revision.parentRevisionId, edited.revisionId);
    assert.equal(saved.sceneGraphs.length, graphs.length);
    for (const [i, graph] of saved.sceneGraphs.entries()) {
      assert.equal(graph.sceneGraphRef.sceneGraphId, graphs[i].sceneGraphId);
      assert.equal(graph.assetVersionRefs.length, 3);
    }
    const replay = await call(projectPath + '/scene-graphs/bindings', 'POST', request, 201);
    assert.deepEqual(replay, saved);
    console.log(JSON.stringify({ projectId, revisionId: saved.revision.revisionId, timelineId,
      sceneGraphs: saved.sceneGraphs.map(g => g.sceneGraphRef), candidate: binding.candidate.artifactId }));
    return;
  }
  if (process.argv[2] === '--faults-project') {
    const binding = JSON.parse(readFileSync(env.MEDIA_J10_BINDING_FILE, 'utf8'));
    assert.equal(binding.bindingRevision, 2);
    const result = await call(base + '/runs/' + encodeURIComponent(binding.runId));
    assert.equal(result.manifestArtifact.artifactId, binding.runId);
    const request = { requestId: result.manifest.requestId, mode: 'TEMPLATE', referenceSetId: binding.referenceSetId,
      template: { id: 'product-spotlight', version: 1 }, seed: 12, sceneCount: 3,
      parameters: { palette: ['#101828', '#334155', '#FACC15'], subject: { referenceId: 'hero', height: 0.5 }, sparkles: 12 } };
    const replay = await call(base + '/runs', 'POST', request);
    assert.equal(replay.runId, binding.runId);
    assert.equal(replay.replayed, true);
    const conflict = await call(base + '/runs', 'POST', { ...request, seed: 13 }, 409);
    assert.equal(conflict.error.code, 'REFERENCE_SCENE_REQUEST_ID_REUSED');
    const invalid = await call(base + '/runs', 'POST', { ...request, requestId: request.requestId + '-missing',
      parameters: { ...request.parameters, subject: { referenceId: 'not-in-set', height: 0.5 } } }, 422);
    assert.equal(invalid.error.code, 'REFERENCE_NOT_IN_SET');
    const strict = await call(base + '/runs', 'POST', { ...request, requestId: request.requestId + '-strict',
      parameters: { ...request.parameters, subject: { ...request.parameters.subject, tint: { color: '#00FF00', strength: 1 } } },
      continuity: { maxHistogramDistance: 0.0001 } }, 422);
    assert.equal(strict.error.code, 'CONTINUITY_THRESHOLD_FAILED');
    assert.equal(strict.error.details.artifactsCreated, 0);
    const unavailable = await call(base + '/runs', 'POST', { requestId: request.requestId + '-model', mode: 'MODEL',
      seed: 12, prompt: 'A product spotlight' }, 503);
    assert.equal(unavailable.error.code, 'MODEL_UNAVAILABLE');
    assert.equal(unavailable.error.details.artifactsCreated, 0);
    console.log(JSON.stringify({ runId: binding.runId, replay: true, conflict: true, missingReference: true,
      continuityFailure: true, modelUnavailable: true }));
    return;
  }
  if (process.argv[2] === '--readback') {
    const binding = JSON.parse(readFileSync(env.MEDIA_J10_BINDING_FILE, 'utf8'));
    assert.equal(binding.bindingRevision, 2);
    const result = await call(base + '/runs/' + encodeURIComponent(binding.runId));
    assert.equal(result.manifestArtifact.artifactId, binding.runId);
    const scenes = await verify(result);
    await verifyVideo(result, scenes, binding.candidate, binding.observation);
    console.log(JSON.stringify(binding));
    return;
  }
  const bytes = readFileSync(file);
  assert.equal(sha(bytes), digest);
  const key = 'j10-' + sha(env.MEDIA_J10_WORKSPACE + ':' + digest);
  const { project } = await call('/dev/v1/projects', 'POST', {
    selectedAuthorizedWorkspaceId: env.MEDIA_J10_WORKSPACE, title: 'J-10 licensed reference', requestId: key,
  }, [200, 201]);
  const uploads = '/api/v1/artifacts/uploads';
  const upload = await call(uploads, 'POST', { tenantId: owner.tenant, principalId: env.MEDIA_J10_PRINCIPAL,
    fileName: 'big-buck-bunny-02401.png', contentType: 'image/png', expectedSizeBytes: bytes.length,
    expectedSha256: digest, classification: 'INTERNAL', retention: 'P7D', metadata: {} },
  201, { 'Idempotency-Key': key + '-format-v2' });
  const uploadPath = uploads + '/' + encodeURIComponent(upload.uploadId);
  if (!upload.bytesReceived) await call(uploadPath + '/chunks/0', 'PUT', bytes, 200, { 'X-Chunk-SHA256': digest });
  const artifact = await call(uploadPath + '/complete', 'POST', undefined, 201);
  assert.equal(artifact.sha256, digest);
  const metadata = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId)
    + '/source-artifacts/' + encodeURIComponent(artifact.artifactId) + '/metadata');
  const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifact.artifactId)
    + '/versions/' + encodeURIComponent(metadata.artifactVersionId) + '/attestations');
  for (const purpose of ['reference-scene.set', 'reference-scene.run']) {
    assert.equal(rights.processingAdmissionByPurpose[purpose].verdict, 'ADMITTED');
  }
  const set = await call(base + '/reference-sets', 'POST', { requestId: key + '-bound-set-v1', name: 'Licensed frame',
    references: [{ referenceId: 'hero', artifactId: artifact.artifactId,
      artifactVersionId: metadata.artifactVersionId }] }, [200, 201]);
  const request = { requestId: key + '-bound-run-v1', mode: 'TEMPLATE', referenceSetId: set.referenceSetId,
    template: { id: 'product-spotlight', version: 1 }, seed: 11, sceneCount: 3,
    parameters: { palette: ['#101828', '#334155', '#FACC15'], subject: { referenceId: 'hero', height: 0.5 },
      sparkles: 12 } };
  const result = await call(base + '/runs', 'POST', request, [200, 201]);
  assert.equal(result.manifest.references[0].artifactId, artifact.artifactId);
  assert.equal(result.manifest.references[0].artifactVersionId, metadata.artifactVersionId);
  const scenes = await verify(result);
  const video = await createVideo(result);
  await verifyVideo(result, scenes, video.candidate, video.observation);
  assert.equal((await call(base + '/runs/' + encodeURIComponent(result.runId) + '/regenerations', 'POST', {})).byteIdentical, true);
  const replay = await call(base + '/runs', 'POST', request);
  assert.equal(replay.runId, result.runId);
  assert.equal(replay.replayed, true);
  const conflict = await call(base + '/runs', 'POST', { ...request, seed: 12 }, 409);
  assert.equal(conflict.error.code, 'REFERENCE_SCENE_REQUEST_ID_REUSED');
  const strict = await call(base + '/runs', 'POST', { ...request, requestId: key + '-strict',
    parameters: { ...request.parameters, subject: { ...request.parameters.subject,
      tint: { color: '#00FF00', strength: 1 } } }, continuity: { maxHistogramDistance: 0.0001 } }, 422);
  assert.equal(strict.error.code, 'CONTINUITY_THRESHOLD_FAILED');
  assert.equal(strict.error.details.artifactsCreated, 0);
  const unavailable = await call(base + '/runs', 'POST', { requestId: key + '-model', mode: 'MODEL',
    seed: 11, prompt: 'A product spotlight' }, 503);
  assert.equal(unavailable.error.code, 'MODEL_UNAVAILABLE');
  console.log(JSON.stringify({ bindingRevision: 2, runId: result.runId, referenceSetId: set.referenceSetId,
    sourceId: artifact.artifactId, sourceVersion: metadata.artifactVersionId, ...video }));
}
run().catch(error => { console.error('J-10 installed check failed:', error.message); process.exitCode = 1; });
