// Installed J-28 spatial export and independently decoded orientation checks.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname } from 'node:path';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
import { verifyInteractive } from './verify-j28-interactive.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const digest = '7dccafdfc201094f785f58109762cac571be4bf26d8e5d72dc77fc75b5f5ab1e';
const manifest = JSON.parse(readFileSync('examples/media-reference-pack/j28-generated-sphere-v1/manifest.json', 'utf8'));
async function run() {
  const env = process.env;
  const owner = JSON.parse(readFileSync(env.MEDIA_J28_OWNER_FILE, 'utf8'));
  const binding = JSON.parse(readFileSync(env.MEDIA_J28_BINDING_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.username, env.MEDIA_J28_OWNER_USERNAME);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(binding.principal, env.MEDIA_J28_PRINCIPAL);
  assert.equal(binding.workspace, env.MEDIA_J28_WORKSPACE);
  const source = readFileSync('examples/media-reference-pack/j28-generated-sphere-v1/prepared/sphere.mp4');
  assert.equal(sha(source), digest);
  const token = await signIn(owner);
  async function call(path, method = 'GET', body, expected = 200, extra = {}) {
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(180000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': 'application/json', ...extra }, body: JSON.stringify(body),
    });
    if (![expected].flat().includes(response.status)) {
      const error = await response.json().catch(() => ({}));
      throw new Error(method + ' ' + path.split('?')[0].split('/').slice(0, 5).join('/') + ' HTTP '
        + response.status + ' ' + (error.error?.code ?? ''));
    }
    if (response.status === 204) return null;
    return path.includes('/content?') || path.endsWith('/package.zip')
      ? Buffer.from(await response.arrayBuffer()) : response.json();
  }
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J28_WORKSPACE }, 204);
  if (process.argv.includes('--readback')) {
    const saved = JSON.parse(readFileSync(env.MEDIA_J28_RESULT_FILE, 'utf8'));
    assert.equal(saved.principal, binding.principal);
    assert.equal(saved.workspace, binding.workspace);
    assert.equal(saved.target, binding.target);
    const { report, consumer, demo } = saved;
    assert.equal(report.sourceArtifactId, binding.artifactId);
    assert.equal(report.sourceVersionId, binding.artifactVersionId);
    assert.equal(report.sourceSha256, digest);
    const exported = await call('/dev/v1/spatial/exports/' + encodeURIComponent(report.artifactId));
    assert.equal(exported.artifact.artifactVersionId, report.artifactVersionId);
    assert.equal(exported.artifact.sha256, report.sha256);
    const query = new URLSearchParams({ versionId: report.artifactVersionId, version: 'sha256:' + report.sha256 });
    const bytes = await call('/dev/v1/artifacts/' + encodeURIComponent(report.artifactId) + '/content?' + query,
      'GET', undefined, 206, { Range: 'bytes=0-' + (report.sizeBytes - 1) });
    assert.equal(sha(bytes), report.sha256);
    const packageBytes = await call('/dev/v1/interactive-demos/' + encodeURIComponent(demo.demoId) + '/package.zip');
    assert.equal(sha(packageBytes), demo.zipSha256);
    const receipt = JSON.parse(execFileSync('python3', ['deploy/local-dev/j28_local_consumer.py',
      '--state', dirname(env.MEDIA_J28_BINDING_FILE), '--readback'], {
      input: Buffer.concat([Buffer.from(JSON.stringify(report) + '\n'), bytes]), timeout: 30000,
    }).toString());
    assert.deepEqual(receipt, consumer);
    console.log(JSON.stringify(saved));
    return;
  }
  const sourceRef = { artifactId: binding.artifactId, artifactVersionId: binding.artifactVersionId };
  // The historical export predates format admission. This distinct, declared initial view
  // produces a new verifiable output while preserving the original completed request.
  const key = 'j28-v2-' + sha(env.MEDIA_J28_WORKSPACE + ':' + digest);
  const request = { requestId: key, ...sourceRef,
    declaration: { projection: 'EQUIRECTANGULAR', stereoMode: 'MONO',
      initialView: { yawDegrees: 10, pitchDegrees: 0, rollDegrees: 0 } } };
  // Cancel a separate in-flight export before its registration fence.
  const faultRun = randomUUID();
  const cancelRequest = { ...request, requestId: key + '-cancel-' + faultRun };
  const pending = call('/dev/v1/spatial/exports', 'POST', cancelRequest, [200, 201, 409]);
  let cancelled = false;
  for (let attempt = 0; attempt < 100 && !cancelled; attempt++) {
    const response = await call('/dev/v1/spatial/exports/cancellations', 'POST',
      { requestId: cancelRequest.requestId, ...sourceRef }, [202, 404, 409]);
    cancelled = response.state === 'CANCEL_REQUESTED';
    if (!cancelled && response.error?.code !== 'SPATIAL_EXPORT_NOT_ACTIVE') break;
    if (!cancelled) await new Promise(resolve => setTimeout(resolve, 25));
  }
  const cancelledResult = await pending;
  assert.equal(cancelled, true, 'cancellation must reach the active export before commit');
  assert.equal(cancelledResult.error?.code, 'SPATIAL_EXPORT_CANCELLED');
  // Drop the response only after the real launcher has completed the export.
  // Replaying the same identity must recover its single registered effect.
  const lostRequest = { ...request, requestId: key + '-lost-' + faultRun };
  let upstreamStatus;
  let proxyFailure;
  const proxy = createServer(async (_incoming, response) => {
    try {
      const upstream = await fetch('http://127.0.0.1:18090/dev/v1/spatial/exports', {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(180000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' },
        body: JSON.stringify(lostRequest),
      });
      upstreamStatus = upstream.status;
      await upstream.arrayBuffer();
    } catch (error) { proxyFailure = error; }
    finally { response.destroy(); }
  });
  await new Promise((resolve, reject) => { proxy.once('error', reject); proxy.listen(0, '127.0.0.1', resolve); });
  try {
    await assert.rejects(fetch('http://127.0.0.1:' + proxy.address().port, {
      method: 'POST', signal: AbortSignal.timeout(180000),
    }));
    if (proxyFailure) throw proxyFailure;
    assert.equal(upstreamStatus, 201, 'the lost response must follow an actual registration');
  } finally { proxy.closeAllConnections(); await new Promise(resolve => proxy.close(resolve)); }
  const recovered = await call('/dev/v1/spatial/exports', 'POST', lostRequest);
  assert.equal(recovered.replayed, true);
  const recoveredRead = await call('/dev/v1/spatial/exports/' + encodeURIComponent(recovered.exportId));
  assert.equal(recoveredRead.artifact.sha256, recovered.artifact.sha256);
  const result = await call('/dev/v1/spatial/exports', 'POST', request, [200, 201]);
  const denied = await call('/dev/v1/spatial/exports', 'POST',
    { ...request, requestId: key + '-denied', declaration: { ...request.declaration, projection: 'UNKNOWN' } }, 422);
  assert.equal(denied.error.code, 'PROJECTION_NOT_SUPPORTED');
  assert.equal(result.lineage.source.artifactId, sourceRef.artifactId);
  assert.equal(result.lineage.source.artifactVersionId, sourceRef.artifactVersionId);
  assert.equal(result.lineage.source.sha256, digest);
  const artifact = result.artifact;
  const query = new URLSearchParams({ versionId: artifact.artifactVersionId, version: 'sha256:' + artifact.sha256 });
  const output = await call('/dev/v1/artifacts/' + encodeURIComponent(result.exportId) + '/content?' + query,
    'GET', undefined, 206, { Range: 'bytes=0-' + (artifact.sizeBytes - 1) });
  assert.equal(sha(output), artifact.sha256);
  function inspect(bytes) {
    return JSON.parse(execFileSync('/usr/bin/ffprobe', ['-v', 'error', '-count_frames',
      '-show_streams', '-of', 'json', 'pipe:0'], { input: bytes, timeout: 30000 }));
  }
  const probe = inspect(output);
  const sourceProbe = inspect(source);
  assert.deepEqual(sourceProbe.streams.map(s => s.codec_type), ['video']);
  assert.deepEqual(probe.streams.map(s => s.codec_type), ['video']);
  const stream = probe.streams[0];
  assert.equal(stream.width, 640); assert.equal(stream.height, 320);
  assert.equal(Number(stream.nb_read_frames), 20);
  assert.ok(stream.side_data_list.some(s => s.side_data_type === 'Spherical Mapping' && s.projection === 'equirectangular'));
  assert.ok(stream.side_data_list.some(s => s.side_data_type === 'Stereo 3D'));
  function packetHash(bytes) {
    return execFileSync('/usr/bin/ffmpeg', ['-v', 'error', '-i', 'pipe:0', '-map', '0:v:0',
      '-c', 'copy', '-f', 'hash', '-hash', 'sha256', '-'], { input: bytes, timeout: 30000 }).toString().trim().replace(/^SHA256=/u, '');
  }
  const videoPacketSha256 = packetHash(source);
  assert.equal(videoPacketSha256, packetHash(output));
  assert.equal(stream.time_base, sourceProbe.streams[0].time_base);
  assert.equal(stream.nb_read_frames, sourceProbe.streams[0].nb_read_frames);
  for (const marker of manifest.groundTruth.markers) {
    const view = await call('/dev/v1/spatial/viewports', 'POST', {
      artifactId: result.exportId, artifactVersionId: artifact.artifactVersionId, frameIndex: 10,
      yawDegrees: marker.yaw, pitchDegrees: marker.pitch, fovDegrees: 40, width: 200, height: 200,
    });
    const png = Buffer.from(view.pngBase64, 'base64');
    assert.equal(sha(png), view.pngSha256);
    const expectedX = Math.floor((marker.yaw / 360 + 0.5) * 640);
    const expectedY = Math.floor((0.5 - marker.pitch / 180) * 320);
    assert.equal(view.sourcePixel.x, expectedX); assert.equal(view.sourcePixel.y, expectedY);
    const rgb = JSON.parse(execFileSync('python3', ['-c',
      'import io,json,sys; from PIL import Image; im=Image.open(io.BytesIO(sys.stdin.buffer.read())); ' +
      'assert im.size==(200,200); print(json.dumps(im.convert("RGB").getpixel((100,100))))'],
    { input: png, timeout: 15000 }));
    assert.ok(rgb.every((c, i) => Math.abs(c - marker.rgb[i]) <= 40), 'independent marker orientation');
    assert.deepEqual(rgb, [view.viewportCentre.r, view.viewportCentre.g, view.viewportCentre.b]);
  }
  const boundaries = [];
  for (const [yawDegrees, pitchDegrees, x, y] of [
    [-180, 0, 0, 160], [180, 0, 639, 160], [0, 90, 320, 0], [0, -90, 320, 319],
  ]) {
    const view = await call('/dev/v1/spatial/viewports', 'POST', {
      artifactId: result.exportId, artifactVersionId: artifact.artifactVersionId, frameIndex: 10,
      yawDegrees, pitchDegrees, fovDegrees: 40, width: 200, height: 200,
    });
    assert.deepEqual([view.sourcePixel.x, view.sourcePixel.y], [x, y]);
    assert.equal(sha(Buffer.from(view.pngBase64, 'base64')), view.pngSha256);
    boundaries.push(view.viewportCentre);
  }
  for (const channel of ['r', 'g', 'b']) {
    assert.ok(Math.abs(boundaries[0][channel] - boundaries[1][channel]) <= 4, 'seam continuity');
  }
  const replay = await call('/dev/v1/spatial/exports', 'POST', request);
  assert.equal(replay.exportId, result.exportId); assert.equal(replay.replayed, true);
  const conflict = await call('/dev/v1/spatial/exports', 'POST', { ...request,
    declaration: { ...request.declaration, initialView: { yawDegrees: 20, pitchDegrees: 0, rollDegrees: 0 } } }, 409);
  assert.equal(conflict.error.code, 'VIDEO_REQUEST_ID_REUSED');
  const reopened = await call('/dev/v1/spatial/exports/' + encodeURIComponent(result.exportId));
  assert.equal(reopened.artifact.sha256, artifact.sha256);
  // The declared local consumer receives the exact authenticated download and conversion report.
  const report = { schema: 'media.dev.spatial-conversion-report.v1', target: binding.target,
    destination: 'media-local-private-download', artifactId: result.exportId,
    artifactVersionId: artifact.artifactVersionId, sha256: artifact.sha256, sizeBytes: output.length,
    sourceArtifactId: sourceRef.artifactId, sourceVersionId: sourceRef.artifactVersionId, sourceSha256: digest,
    sourceLicense: manifest.license, sourceOrigin: manifest.origin, projection: 'EQUIRECTANGULAR', stereoMode: 'MONO',
    initialView: request.declaration.initialView, videoPacketSha256, frames: Number(stream.nb_read_frames),
    timeBase: stream.time_base, width: stream.width, height: stream.height,
    lossyFeatures: [], unsupportedRequestedFeatures: [] };
  const receive = () => JSON.parse(execFileSync('python3', ['deploy/local-dev/j28_local_consumer.py',
    '--state', dirname(env.MEDIA_J28_BINDING_FILE)], {
    input: Buffer.concat([Buffer.from(JSON.stringify(report) + '\n'), output]), timeout: 30000,
  }).toString());
  const receipt = receive();
  assert.equal(receipt.artifactSha256, artifact.sha256);
  assert.deepEqual(receive(), receipt, 'consumer replay reads the same package');
  const demo = await verifyInteractive(call, token, owner.tenant,
    { artifactId: result.exportId, artifactVersionId: artifact.artifactVersionId }, artifact.sha256, key);
  console.log(JSON.stringify({ exportId: result.exportId, version: artifact.artifactVersionId,
    sha256: artifact.sha256, consumer: receipt, demo, report }));
}
run().catch(error => { console.error('J-28 spatial check failed:', error.message); process.exitCode = 1; });
