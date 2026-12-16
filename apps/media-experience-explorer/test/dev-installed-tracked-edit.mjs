// Installed J-11 uses the real tracker and region renderer. Run --track first,
// then --edit with the returned track identity, and --reopen after a managed restart.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { closeSync, mkdtempSync, openSync, readFileSync, readSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { postInstalledInference } from './installed-grounded-http.mjs';

const sha = data => createHash('sha256').update(data).digest('hex');
const projectVariant = process.env.MEDIA_J11_PROJECT_VARIANT === '1';
const sourceDigest = projectVariant ? '54085bf0aa1ca7bc2c713b855e46191b781c87edecc00616dd5a67e6b7a6f532'
  : '07188badcd49a1510b4ce9ad03ac94d074617e8ff265cb15813422f4e70df994';
const root = projectVariant ? 'examples/media-reference-pack/j11-generated-project-tracked-v1/prepared/j11-project-tracked.mp4'
  : 'examples/media-reference-pack/j11-generated-tracked-v1/prepared/j11-tracked-geometry.mp4';
const truth = JSON.parse(readFileSync('examples/media-reference-pack/j06-generated-grounded-v1/manifest.json')).scenes;
const source = { artifactId: process.env.MEDIA_J11_SOURCE_ID, artifactVersionId: process.env.MEDIA_J11_SOURCE_VERSION };
const mode = process.argv[2];
let step = 'configuration';
function iou(box, xyxy) {
  const [x0, y0, x1, y1] = xyxy;
  const w = Math.max(0, Math.min(box.x + box.width, x1) - Math.max(box.x, x0));
  const h = Math.max(0, Math.min(box.y + box.height, y1) - Math.max(box.y, y0));
  return w * h / (box.width * box.height + (x1 - x0) * (y1 - y0) - w * h);
}
function score(track) {
  const observations = track.observations;
  if (!Array.isArray(observations) || observations.length < 2) return 0;
  const scores = observations.map(o => {
    const scene = truth.find(s => s.firstFrame <= o.frameIndex && o.frameIndex < s.endFrameExclusive);
    return scene ? iou(o.box, scene.frameBoxesXyxy[o.frameIndex - scene.firstFrame]) : 0;
  });
  return scores.reduce((a, b) => a + b, 0) / scores.length;
}
function verifyPixels(sourceBytes, editedBytes, manifest) {
  const dir = mkdtempSync(join(tmpdir(), 'j11-pixels-'));
  const ffmpeg = process.env.MEDIA_DEV_RENDER_FFMPEG, ffprobe = process.env.MEDIA_DEV_RENDER_FFPROBE;
  const run = (exe, args) => execFileSync(exe, args, { timeout: 300000, maxBuffer: 8 * 1024 * 1024 });
  try {
    const files = ['source', 'edited'].map(name => join(dir, name + '.mp4'));
    writeFileSync(files[0], sourceBytes); writeFileSync(files[1], editedBytes);
    const pts = file => JSON.parse(run(ffprobe, ['-v', 'error', '-select_streams', 'v:0', '-show_entries',
      'stream=width,height,time_base:frame=pts', '-of', 'json', file]));
    const a = pts(files[0]), b = pts(files[1]);
    assert.deepEqual(b, a);
    const { width, height } = a.streams[0], frameBytes = width * height * 3 / 2;
    assert.equal(width, 640); assert.equal(height, 360);
    assert.equal(manifest.frames.length, a.frames.length);
    const raw = files.map(file => {
      const out = file + '.yuv';
      run(ffmpeg, ['-nostdin', '-v', 'error', '-i', file, '-map', '0:v:0', '-pix_fmt', 'yuv420p',
        '-fps_mode', 'passthrough', '-f', 'rawvideo', '-y', out]);
      return openSync(out, 'r');
    });
    let insideChanged = 0, masked = 0;
    try {
      const buffers = [Buffer.alloc(frameBytes), Buffer.alloc(frameBytes)];
      for (let i = 0; i < a.frames.length; i++) {
        for (let j = 0; j < 2; j++) assert.equal(readSync(raw[j], buffers[j]), frameBytes);
        const frame = manifest.frames[i], r = frame.mask;
        assert.equal(frame.pts, a.frames[i].pts);
        if (r) masked++;
        for (let p = 0; p < frameBytes; p++) {
          const luma = p < width * height;
          const q = luma ? p : (p - width * height) % (width * height / 4);
          const x = luma ? q % width : (q % (width / 2)) * 2;
          const y = luma ? Math.floor(q / width) : Math.floor(q / (width / 2)) * 2;
          const inside = r && x >= r.x && x < r.x + r.width && y >= r.y && y < r.y + r.height;
          if (buffers[0][p] !== buffers[1][p]) {
            if (!inside) throw new Error('pixel changed outside mask at frame ' + i);
            insideChanged++;
          }
        }
      }
    } finally { raw.forEach(closeSync); }
    assert.ok(masked > 1 && insideChanged > 0);
    return { frames: a.frames.length, masked, insideChanged };
  } finally { rmSync(dir, { recursive: true, force: true }); }
}

async function run() {
  assert.ok(['--track', '--refresh-track', '--edit', '--refresh-edit', '--reopen', '--cancel'].includes(mode));
  const owner = JSON.parse(readFileSync(process.env.MEDIA_J11_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer); assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local'); assert.equal(owner.username, process.env.MEDIA_J11_OWNER_USERNAME);
  assert.equal(sha(readFileSync(root)), sourceDigest);
  assert.ok(source.artifactId && source.artifactVersionId);
  let token = await signIn(owner);
  async function call(path, method = 'GET', body, expected = 200, raw = false, headers = {}) {
    step = method + ' ' + path.split('/').slice(0, 4).join('/');
    const requestHeaders = { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
      'Content-Type': 'application/json', ...headers };
    const inference = method === 'POST' && (path === '/dev/v1/vision/tracks'
      || /^\/dev\/v1\/region-edits\/lineages\/[A-Za-z0-9._:-]{1,128}\/edits$/u.test(path));
    const response = inference ? await postInstalledInference(path, requestHeaders, JSON.stringify(body))
      : await fetch('http://127.0.0.1:18090' + path, { method, redirect: 'error',
        signal: AbortSignal.timeout(1200000), headers: requestHeaders, body: JSON.stringify(body) });
    if (![expected].flat().includes(response.status)) {
      const error = await response.json().catch(() => ({}));
      throw new Error('HTTP ' + response.status + ' ' + (error.error?.code ?? ''));
    }
    if (response.status === 204) return null;
    return raw ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: process.env.MEDIA_J11_WORKSPACE }, 204);
  async function content(artifact) {
    const query = new URLSearchParams({ versionId: artifact.artifactVersionId, version: 'sha256:' + artifact.sha256 });
    const bytes = await call('/dev/v1/artifacts/' + encodeURIComponent(artifact.artifactId) + '/content?' + query,
      'GET', undefined, [200, 206], true, { Range: 'bytes=0-' + (artifact.sizeBytes - 1) });
    assert.equal(bytes.length, artifact.sizeBytes); assert.equal(sha(bytes), artifact.sha256);
    return bytes;
  }
  const sourceArtifact = { ...source, sha256: sourceDigest, sizeBytes: readFileSync(root).length };
  const sourceBytes = await content(sourceArtifact);
  const key = sha(source.artifactId + ':' + source.artifactVersionId + ':' + sourceDigest);
  if (mode === '--track' || mode === '--refresh-track') {
    const refresh = mode === '--refresh-track';
    const result = await call('/dev/v1/vision/tracks', 'POST', {
      requestId: (refresh ? 'j11-track-7-' : 'j11-track-') + key, ...source,
      maxFrames: refresh ? 7 : 6, strideFrames: 3, minIou: .3, maxMissedFrames: 1,
    }, [200, 201]);
    const document = JSON.parse(await content(result.artifact));
    assert.equal(document.source.artifactId, source.artifactId);
    assert.equal(document.source.artifactVersionId, source.artifactVersionId);
    assert.equal(document.source.sha256, sourceDigest);
    const ranked = document.tracks.map(track => ({ track, iou: score(track) })).sort((a, b) => b.iou - a.iou);
    const selected = ranked.find(item => item.track.observations.length >= 2 && item.iou >= .5);
    if (!selected) throw new Error('No independently qualified track at mean IoU 0.5; best=' + (ranked[0]?.iou ?? 0));
    console.log(JSON.stringify({ artifactId: result.artifact.artifactId,
      artifactVersionId: result.artifact.artifactVersionId, trackId: selected.track.trackId,
      observations: selected.track.observations.length, meanIoU: selected.iou }));
    return;
  }
  const track = { artifactId: process.env.MEDIA_J11_TRACKS_ID, artifactVersionId: process.env.MEDIA_J11_TRACKS_VERSION,
    trackId: process.env.MEDIA_J11_TRACK_ID };
  assert.ok(Object.values(track).every(Boolean));
  const lineageId = 'j11-' + key.slice(0, 40);
  const path = '/dev/v1/region-edits/lineages', lineage = path + '/' + lineageId;
  const edit = { requestId: 'j11-edit-' + key, baseVersion: 1, track,
    effect: { type: 'FILL', color: '#000000' }, paddingPx: 4, holdEnds: false, encoder: { crf: 0 } };
  if (mode === '--refresh-edit') {
    const history = await call(lineage);
    const request = { ...edit, requestId: 'j11-project-padding-6-' + sha(key + ':' + track.artifactVersionId),
      baseVersion: 3, paddingPx: 6 };
    assert.ok(history.headVersion === 3 || (history.headVersion === 4
      && history.versions[3].requestId === request.requestId));
    assert.equal(history.versions[2].kind, 'UNDO');
    assert.deepEqual(await content(history.versions[2].artifact), sourceBytes);
    const result = await call(lineage + '/edits', 'POST', request, [200, 201]);
    assert.equal(result.version.kind, 'EDIT'); assert.equal(result.version.versionNumber, 4);
    assert.notEqual(result.version.artifact.sha256, history.versions[1].artifact.sha256);
    const measurements = verifyPixels(sourceBytes, await content(result.version.artifact), result.manifest);
    console.log(JSON.stringify({ lineageId, version: 4, artifact: result.version.artifact, measurements }));
    return;
  }
  if (mode === '--cancel') {
    const cancelId = 'j11-cancel-' + key.slice(0, 40);
    const cancelLineage = path + '/' + cancelId;
    await call(path, 'POST', { lineageId: cancelId, ...source }, [200, 201]);
    const command = { ...edit, requestId: 'j11-cancel-edit-' + key };
    const headers = { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' };
    const pending = postInstalledInference(cancelLineage + '/edits', headers, JSON.stringify(command));
    let accepted = false;
    for (let attempt = 0; attempt < 100; attempt++) {
      const response = await fetch('http://127.0.0.1:18090' + cancelLineage + '/cancel', {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(10000), headers,
        body: JSON.stringify({ requestId: command.requestId }),
      });
      const result = await response.json();
      if (response.status === 202) { assert.equal(result.state, 'CANCEL_REQUESTED'); accepted = true; break; }
      assert.equal(response.status, 404); assert.equal(result.error.code, 'REGION_EDIT_NOT_ACTIVE');
      await new Promise(resolve => setTimeout(resolve, 50));
    }
    const outcome = await pending;
    assert.ok(accepted, 'active render was not observed for cancellation');
    assert.equal(outcome.status, 409);
    assert.equal((await outcome.json()).error.code, 'REGION_EDIT_CANCELLED');
    assert.equal((await call(cancelLineage)).headVersion, 1);
    console.log(JSON.stringify({ lineageId: cancelId, cancelled: true, headVersion: 1 }));
    return;
  }
  if (mode === '--edit') {
    const created = await call(path, 'POST', { lineageId, ...source }, [200, 201]);
    assert.ok(created.headVersion >= 1);
    const result = await call(lineage + '/edits', 'POST', edit, [200, 201]);
    assert.equal(result.version.kind, 'EDIT'); assert.equal(result.version.versionNumber, 2);
    const edited = await content(result.version.artifact);
    const measurements = verifyPixels(sourceBytes, edited, result.manifest);
    const stale = await call(lineage + '/edits', 'POST', { ...edit, requestId: 'j11-stale-' + key }, 409);
    assert.equal(stale.error.code, 'STALE_BASE_VERSION');
    const undone = await call(lineage + '/undo', 'POST', { requestId: 'j11-undo-' + key, baseVersion: 2 }, [200, 201]);
    assert.equal(undone.version.kind, 'UNDO'); assert.equal(undone.version.restoresVersionNumber, 1);
    assert.deepEqual(undone.version.artifact, created.versions[0].artifact);
    assert.deepEqual(await content(undone.version.artifact), sourceBytes);
    console.log(JSON.stringify({ lineageId, editedSha256: result.version.artifact.sha256, measurements }));
    return;
  }
  const history = await call(lineage);
  assert.equal(history.headVersion, 3); assert.equal(history.versions[2].kind, 'UNDO');
  assert.deepEqual(await content(history.versions[2].artifact), sourceBytes);
  const replay = await call(lineage + '/edits', 'POST', edit);
  assert.equal(replay.replayed, true);
  assert.equal(replay.version.artifact.sha256, history.versions[1].artifact.sha256);
  verifyPixels(sourceBytes, await content(replay.version.artifact), replay.manifest);
  console.log(JSON.stringify({ lineageId, reopened: true, replayed: true }));
}
run().catch(error => { console.error('J11 installed check failed at', step, error.message); process.exitCode = 1; });
