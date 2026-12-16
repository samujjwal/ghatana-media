// Exercise a dedicated, exact licensed synthetic WAV through the installed DEV runtime.
// The correction is machine driven; this script never records a human review.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const catalogId = 'media-verified-generated-j03-stock-speech-v1';
const dir = 'examples/media-reference-pack/j03-generated-stock-v1/';
const manifest = JSON.parse(readFileSync(dir + 'manifest.json', 'utf8'));
const bytes = readFileSync(dir + 'stock-speech.wav');
const digest = sha(bytes);
assert.equal(digest, '635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef');
assert.equal(manifest.voice.cloning, false);
assert.equal(manifest.voice.spdxLicense, 'Apache-2.0');
// The prepared source is mono PCM16. Derive its duration from the bytes so
// caption timing is checked independently of the recognizer's timestamps.
assert.equal(bytes.toString('ascii', 0, 4), 'RIFF');
assert.equal(bytes.toString('ascii', 8, 12), 'WAVE');
assert.equal(bytes.readUInt16LE(20), 1);
assert.equal(bytes.readUInt16LE(22), 1);
assert.equal(bytes.readUInt16LE(34), 16);
assert.equal(bytes.toString('ascii', 36, 40), 'data');
const sourceDurationMillis = Math.floor(bytes.readUInt32LE(40) / 2 / bytes.readUInt32LE(24) * 1000);
assert.equal(sourceDurationMillis, (manifest.crop.endSampleExclusive - manifest.crop.startSample) * 1000 / manifest.crop.sampleRate);
function timestamp(ms) {
  const pad = (value, width = 2) => String(value).padStart(width, '0');
  return `${pad(Math.floor(ms / 3600000))}:${pad(Math.floor(ms / 60000) % 60)}:${pad(Math.floor(ms / 1000) % 60)}.${pad(ms % 1000, 3)}`;
}
const env = process.env;
const owner = JSON.parse(readFileSync(env.MEDIA_J03_OWNER_FILE, 'utf8'));
assert.equal(owner.issuer, issuer);
assert.equal(owner.clientId, client);
assert.equal(owner.tenant, 'media-local');
assert.equal(owner.username, env.MEDIA_J03_OWNER_USERNAME);
const token = await signIn(owner);
let step = 'context';
async function call(path, method = 'GET', body, statuses = [200], extra = {}) {
  step = method + ' ' + path.split('/').slice(0, 4).join('/');
  const binary = Buffer.isBuffer(body);
  const response = await fetch('http://127.0.0.1:18090' + path, {
    method, redirect: 'error', signal: AbortSignal.timeout(180_000),
    headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
      'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra },
    ...(body === undefined ? {} : { body: binary ? body : JSON.stringify(body) }),
  });
  const value = response.status === 204 ? null : await response.json().catch(() => null);
  if (!statuses.includes(response.status)) {
    throw new Error('HTTP ' + response.status + ' ' + (value?.error?.code ?? ''));
  }
  return value;
}

try {
  const mode = process.argv[2];
  assert.ok(['--prepare', '--register', '--verify', '--run', '--readback', '--revoke', '--denied'].includes(mode));
  const identity = await call('/dev/v1/context');
  assert.equal(identity.principalId, env.MEDIA_J03_PRINCIPAL);
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: env.MEDIA_J03_WORKSPACE }, [204]);
  let artifactId = env.MEDIA_J03_SOURCE_ID, artifactVersionId = env.MEDIA_J03_SOURCE_VERSION;
  if (mode === '--prepare') {
    const key = 'j03-stock-' + sha(env.MEDIA_J03_WORKSPACE + ':' + digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      requestId: key, selectedAuthorizedWorkspaceId: env.MEDIA_J03_WORKSPACE,
      title: 'DEV J03 licensed stock speech',
    }, [200, 201]);
    const upload = await call('/api/v1/artifacts/uploads', 'POST', { tenantId: owner.tenant,
      principalId: env.MEDIA_J03_PRINCIPAL, fileName: 'stock-speech.wav', contentType: 'audio/wav',
      expectedSizeBytes: bytes.length, expectedSha256: digest, classification: 'INTERNAL', retention: 'P30D', metadata: {},
    }, [201], { 'Idempotency-Key': key + '-upload' });
    const base = '/api/v1/artifacts/uploads/' + encodeURIComponent(upload.uploadId);
    assert.ok(upload.bytesReceived === 0 || upload.bytesReceived === bytes.length);
    if (!upload.bytesReceived) await call(base + '/chunks/0', 'PUT', bytes, [200], { 'X-Chunk-SHA256': digest });
    const artifact = await call(base + '/complete', 'POST', undefined, [201]);
    assert.equal(artifact.sha256, digest);
    const metadata = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId)
      + '/source-artifacts/' + encodeURIComponent(artifact.artifactId) + '/metadata');
    assert.equal(metadata.sha256, digest);
    artifactId = metadata.artifactId;
    artifactVersionId = metadata.artifactVersionId;
  }
  assert.ok(artifactId && artifactVersionId);
  if (mode === '--revoke') {
    const path = env.MEDIA_J03_REGISTRAR_SECRET_FILE;
    const stat = lstatSync(path);
    assert.ok(stat.isFile() && (stat.mode & 0o077) === 0);
    const auth = await fetch(issuer + '/protocol/openid-connect/token', { method: 'POST', redirect: 'error',
      signal: AbortSignal.timeout(15000), body: new URLSearchParams({ grant_type: 'client_credentials',
        client_id: 'media-license-registrar',
        client_secret: readFileSync(path, 'utf8').trim() }) });
    assert.equal(auth.status, 200);
    const registrar = (await auth.json()).access_token;
    assert.ok(typeof registrar === 'string' && registrar.length > 16);
    const grant = { catalogEntryId: catalogId, artifactId, artifactVersionId };
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifactId) + '/versions/'
      + encodeURIComponent(artifactVersionId) + '/attestations');
    const attestation = rights.attestations.find(a => a.origin === 'VERIFIED_LICENSE'
      && a.contentSha256 === digest && a.licenseProvenance.catalogEntryId === catalogId);
    assert.ok(attestation);
    const revoked = await call('/api/v1/rights/verified-license-registrations/' + encodeURIComponent(attestation.attestationId)
      + '/revoke', 'POST', { ...grant, reason: 'J03 isolated revocation check' }, [200],
      { Authorization: 'Bearer ' + registrar });
    assert.equal(revoked.status, 'REVOKED');
    assert.equal(revoked.artifactVersionId, artifactVersionId);
    assert.equal(revoked.contentSha256, digest);
  }
  // Upload completion already registers this catalog source with the product registrar.
  if (mode === '--verify' || mode === '--register') {
    const rights = await call('/dev/v1/rights/artifacts/' + encodeURIComponent(artifactId) + '/versions/'
      + encodeURIComponent(artifactVersionId) + '/attestations');
    assert.equal(rights.processingAdmissionByPurpose.transcription.verdict, 'ADMITTED');
    assert.equal(rights.processingAdmissionByPurpose['caption-correction'].verdict, 'ADMITTED');
    assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
      && a.licenseProvenance.catalogEntryId === catalogId));
  }
  const request = { requestId: 'j03-stt-' + sha(artifactId + ':' + artifactVersionId),
    artifactId, artifactVersionId, language: 'en' };
  function correctionFor(base) {
    let reference = manifest.referenceText;
    // An already exact transcript can still receive a text-layout correction.
    const original = base.cues.map(c => c.text).join(' ');
    if (reference === original) reference = reference.replace(' ', '\n');
    assert.notEqual(reference, original);
    return { requestId: 'j03-transcript-rev-' + sha(base.artifact.artifactId + ':' + base.artifact.artifactVersionId),
      baseArtifactId: base.artifact.artifactId, expectedVersionId: base.artifact.artifactVersionId, correctedText: reference };
  }
  if (mode === '--run' || mode === '--readback') {
    if (mode === '--readback') {
      // Never redispatch recognition when the durable result is missing.
      const outcome = await call('/dev/v1/request-outcomes/speech.transcribe/' + encodeURIComponent(request.requestId));
      assert.equal(outcome.state, 'COMPLETED');
      assert.equal(outcome.requestId, request.requestId);
      assert.ok(outcome.outputs.some(output => output.role === 'transcript'));
    }
    const stt = await call('/dev/v1/speech/transcriptions', 'POST', request,
      mode === '--run' ? [201, 200] : [200]);
    assert.ok(stt.text?.trim() && stt.cueCount > 0);
    const machine = stt.captions.artifact;
    const base = await call('/dev/v1/captions/' + encodeURIComponent(machine.artifactId));
    assert.equal(base.artifact.artifactVersionId, machine.artifactVersionId);
    assert.equal(base.lineage.source.artifactVersionId, artifactVersionId);
    assert.ok(base.cues.length);
    const correction = correctionFor(base);
    // Discard the first response as a client with an unknown outcome would; retry the same identity.
    if (mode === '--run') await call('/dev/v1/captions/transcript-revisions', 'POST', correction, [200, 201]);
    const replay = await call('/dev/v1/captions/transcript-revisions', 'POST', correction, [200]);
    assert.equal(replay.replayed, true);
    assert.equal(replay.lineage.parent.artifactId, machine.artifactId);
    assert.equal(replay.lineage.parent.artifactVersionId, machine.artifactVersionId);
    assert.equal(replay.lineage.source.artifactVersionId, artifactVersionId);
    assert.equal(replay.review.acceptedByAssignedReviewer, false);
    assert.deepEqual(replay.cues, [{ startMillis: base.cues[0].startMillis,
      endMillis: base.cues.at(-1).endMillis, text: correction.correctedText }]);
    const revised = replay.lineage.transcript;
    assert.notEqual(revised.artifactId, stt.transcript.artifact.artifactId);
    const transcriptQuery = new URLSearchParams({ versionId: revised.artifactVersionId, version: 'sha256:' + revised.sha256 });
    const transcriptResponse = await fetch('http://127.0.0.1:18090/dev/v1/artifacts/' + encodeURIComponent(revised.artifactId)
      + '/content?' + transcriptQuery, { redirect: 'error', signal: AbortSignal.timeout(30000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant } });
    assert.equal(transcriptResponse.status, 200);
    const transcriptBytes = Buffer.from(await transcriptResponse.arrayBuffer());
    assert.equal(sha(transcriptBytes), revised.sha256);
    const transcript = JSON.parse(transcriptBytes.toString('utf8'));
    assert.equal(transcript.schema, 'media.dev.speech-transcript-revision.v1');
    assert.equal(transcript.text, correction.correctedText);
    assert.deepEqual(transcript.segments, replay.cues);
    let previousEnd = 0;
    for (const cue of replay.cues) {
      assert.ok(Number.isSafeInteger(cue.startMillis) && Number.isSafeInteger(cue.endMillis));
      assert.ok(cue.startMillis >= previousEnd && cue.endMillis > cue.startMillis && cue.endMillis <= sourceDurationMillis,
        'corrected caption must fit the independently decoded source duration');
      previousEnd = cue.endMillis;
    }
    const caption = replay.artifact;
    const query = new URLSearchParams({ versionId: caption.artifactVersionId, version: 'sha256:' + caption.sha256 });
    const response = await fetch('http://127.0.0.1:18090/dev/v1/artifacts/' + encodeURIComponent(caption.artifactId)
      + '/content?' + query, { redirect: 'error', signal: AbortSignal.timeout(30000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant } });
    assert.equal(response.status, 200);
    const rendered = Buffer.from(await response.arrayBuffer());
    assert.equal(rendered.length, caption.sizeBytes);
    assert.equal(sha(rendered), caption.sha256);
    const expected = 'WEBVTT\n\n' + replay.cues.map((cue, index) =>
      `${index + 1}\n${timestamp(cue.startMillis)} --> ${timestamp(cue.endMillis)}\n${cue.text}\n\n`).join('');
    assert.equal(rendered.toString('utf8'), expected, 'registered WebVTT must match the corrected cues');
    console.log(JSON.stringify({ artifactId, artifactVersionId, sha256: digest, transcriptId: stt.transcript.artifact.artifactId,
      machineCaptionId: machine.artifactId, machineCaptionVersion: machine.artifactVersionId, correctedCaptionId: replay.captionId,
      correctedVersion: replay.artifact.artifactVersionId, replayed: replay.replayed, scope: 'DEV_ONLY_NO_HUMAN_REVIEW' }));
  } else {
    if (mode === '--denied') {
      await call('/dev/v1/speech/transcriptions', 'POST', request, [403, 422]);
      assert.ok(env.MEDIA_J03_MACHINE_ID && env.MEDIA_J03_MACHINE_VERSION);
      const base = await call('/dev/v1/captions/' + encodeURIComponent(env.MEDIA_J03_MACHINE_ID));
      assert.equal(base.artifact.artifactVersionId, env.MEDIA_J03_MACHINE_VERSION);
      await call('/dev/v1/captions/transcript-revisions', 'POST', correctionFor(base), [403, 422]);
    }
    console.log(JSON.stringify({ artifactId, artifactVersionId, sha256: digest }));
  }
} catch (error) {
  console.error('J03 installed check failed at ' + step + ': ' + (error.message?.match(/^HTTP \d+ [A-Z_]*$/)?.[0] ?? 'contract mismatch'));
  process.exitCode = 1;
}
