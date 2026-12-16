// J-06 uses the installed loopback target only. The browser never sends owner
// credentials to Media and the authorization code never leaves this process.
import assert from 'node:assert/strict';
import { postGrounded } from './installed-grounded-http.mjs';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { checkGroundedLineage, groundedPostMode, groundedRequestId, GroundedAnswerDispositionError } from './installed-grounded-lineage.mjs';
import { checkGeneratedGroundTruth } from './installed-j06-ground-truth.mjs';
import { checkSourceExcerpts } from './installed-j06-source-excerpts.mjs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';
const sha = data => createHash('sha256').update(data).digest('hex');
const media = 'http://127.0.0.1:18090';
const answers = '/dev/v1/grounded-answers';
let step = 'configuration';

function validateDocument(document, source, request, frames) {
  step = 'source and evidence binding';
  assert.equal(document.requestId, request.requestId);
  assert.equal(document.question, request.question);
  if (excerpts) {
    assert.equal(document.answerModel.execution, 'DETERMINISTIC');
    assert.equal(document.answerModel.generationContract, request.excerptContract);
  } else {
    assert.equal(document.answerModel.id, 'Qwen/Qwen2.5-VL-7B-Instruct');
    assert.equal(document.answerModel.executionProfile,
      bbb ? process.env.MEDIA_A6_EXPECTED_QWEN_PROFILE : process.env.MEDIA_J06_EXPECTED_QWEN_PROFILE);
    assert.equal(document.answerModel.generationContract, bbb ? 'grounded-claims-v3' : 'grounded-claims-v4');
  }
  assert.equal(document.evidenceCompleteness, 'COMPLETE');
  for (const name of ['artifactId', 'artifactVersionId', 'sha256']) assert.equal(document.source[name], source[name]);
  assert.deepEqual(document.children.map(child => child.kind).sort(), ['DOCUMENT_INTELLIGENCE', 'STT', 'VISION']);
  for (const child of document.children) {
    assert.equal(child.status, 'COMPLETED');
    assert.ok(child.evidenceCount > 0);
  }
  const items = new Map(document.evidence.map(item => [item.evidenceId, item]));
  assert.equal(items.size, document.evidence.length);
  const start = Math.round(Number(frames.format.start_time) * 1e6);
  const duration = Math.round(Number(frames.format.duration) * 1e6);
  assert.equal(document.sourceClock.containerStartMicros, start);
  assert.equal(document.sourceClock.containerDurationMicros, duration);
  assert.equal(document.sourceClock.video.timebase, frames.streams[0].time_base);
  for (const item of document.evidence) {
    assert.ok(item.text.trim());
    assert.ok(Number.isSafeInteger(item.startMicros) && Number.isSafeInteger(item.endMicros));
    assert.ok(item.startMicros >= start && item.endMicros >= item.startMicros && item.endMicros <= start + duration);
    if (item.kind === 'TRANSCRIPT_SEGMENT') {
      assert.match(item.origin, /^whisper\.cpp\//u);
      continue;
    }
    if (item.kind === 'FRAME_TEXT') assert.match(item.origin, /^Document Intelligence\/ghatana\.paddleocr@/u);
    else {
      assert.ok(['FRAME', 'FRAME_OBJECT'].includes(item.kind));
      assert.match(item.origin, /^florence-2-large /u);
    }
    const frame = frames.frames[item.frame.frameNumber];
    assert.equal(item.frame.ptsTicks, frame.pts);
    assert.equal(item.frame.timebase, frames.streams[0].time_base);
    assert.equal(item.startMicros, Math.round(Number(frame.pts_time) * 1e6));
    assert.equal(item.endMicros, item.startMicros);
    assert.equal(item.frame.width, frame.width);
    assert.equal(item.frame.height, frame.height);
    if (item.kind === 'FRAME') continue;
    const { x, y, width, height } = item.box;
    assert.ok(x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= frame.width && y + height <= frame.height);
  }
  step = 'cross-modal citations';
  const cited = new Set();
  for (const claim of document.answer.claims) {
    assert.equal(claim.status, 'GROUNDED');
    assert.ok(claim.evidenceIds.length);
    for (const id of claim.evidenceIds) {
      assert.ok(document.evidenceOffered.includes(id));
      cited.add(items.get(id).kind);
    }
  }
  assert.ok(cited.has('FRAME_TEXT') && cited.has('TRANSCRIPT_SEGMENT') && (cited.has('FRAME') || cited.has('FRAME_OBJECT')));
  if (!bbb) {
    const manifest = JSON.parse(readFileSync('examples/media-reference-pack/j06-generated-grounded-v1/manifest.json', 'utf8'));
    if (excerpts) checkSourceExcerpts(document, request.excerptModalities);
    checkGeneratedGroundTruth(document, manifest, source.sha256);
  }
}

const bbb = process.argv[2] === '--prepare-a6-source';
const excerpts = process.argv[2] === '--excerpts';
const guided = excerpts && process.env.MEDIA_J06_SPEECH_GUIDED === '1';
async function run() {
  const env = process.env;
  const owner = JSON.parse(readFileSync(bbb ? env.MEDIA_A6_OWNER_FILE : env.MEDIA_J06_OWNER_FILE, 'utf8'));
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.clientId, client);
  assert.equal(owner.tenant, 'media-local');
  assert.equal(owner.username, bbb ? env.MEDIA_A6_OWNER_USERNAME : env.MEDIA_J06_OWNER_USERNAME);
  const sourceFile = bbb
    ? 'test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/prepared/big-buck-bunny-02401-02448-24fps-h264-crf32.mp4'
    : 'examples/media-reference-pack/j06-generated-grounded-v1/prepared/j06-grounded-geometry.mp4';
  const bytes = readFileSync(sourceFile);
  const digest = sha(bytes);
  assert.equal(digest, bbb ? 'f8130cdbccae06da5267122719ad1a919fbbcb461f1334bd396c4599f4bf7e43'
    : '7c8b7066110f514a359a542e7747ffaeb66542e965281f3fad1599a9ee8b2e08');
  const frames = JSON.parse(execFileSync(env.MEDIA_DEV_RENDER_FFPROBE, ['-v', 'error', '-select_streams', 'v:0',
    '-show_entries', 'format=start_time,duration:stream=time_base:frame=pts,pts_time,width,height', '-of', 'json', sourceFile],
  { maxBuffer: 4 * 1024 * 1024, timeout: 60000 }));
  const workspaceId = bbb ? env.MEDIA_A6_WORKSPACE : env.MEDIA_J06_WORKSPACE;
  step = 'owner PKCE';
  const authenticate = () => signIn(owner, bbb ? undefined : env.MEDIA_J06_GROUNDED_CLIENT || undefined);
  let token = await authenticate();
  let groundedMode;
  async function call(path, method = 'GET', data, status = 200, extra = {}, raw = false) {
    step = method + ' ' + (path.startsWith('/api/v1/artifacts/uploads/')
      ? '/api/v1/artifacts/uploads/:id/' + path.split('/').slice(6).join('/')
      : path.split('/').slice(0, 5).join('/'));
    const binary = Buffer.isBuffer(data);
    const headers = { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant,
        'Content-Type': binary ? 'application/octet-stream' : 'application/json', ...extra };
    const response = method === 'POST' && path === '/dev/v1/grounded-answers'
      ? await postGrounded(headers, JSON.stringify(data))
      : await fetch(media + path, { method, redirect: 'error', signal: AbortSignal.timeout(1200000),
      headers,
      body: binary ? data : JSON.stringify(data) });
    if (![status].flat().includes(response.status)) {
      step += ' HTTP ' + response.status;
      const failure = await response.json().catch(() => null);
      const code = failure?.error?.code ?? failure?.code;
      if (typeof code === 'string' && /^[A-Z][A-Z0-9_]{0,79}$/u.test(code)) step += ' ' + code;
      const children = failure?.error?.details?.children ?? failure?.details?.children;
      if (Array.isArray(children)) {
        const codes = children.filter(child => child && /^[A-Z_]{1,40}$/u.test(child.kind)
          && /^[A-Z_]{1,40}$/u.test(child.status))
          .map(child => [child.kind, child.status, child.reason]
            .filter(value => typeof value === 'string' && /^[A-Z0-9_:.-]{1,100}$/u.test(value)).join('/'));
        if (codes.length) step += ' ' + codes.join(',');
      }
      throw new Error('unexpected response');
    }
    if (raw) return Buffer.from(await response.arrayBuffer());
    if (status !== 204) {
      const result = await response.json();
      if (method === 'POST' && path === answers) groundedMode = groundedPostMode(response.status, result);
      return result;
    }
  }
  const select = () => call('/api/v1/workspace-context', 'PUT', { workspaceId }, 204);
  await select();
  const reverifyFormat = process.argv[2] === '--reverify-format';
  const prepare = bbb || ['--prepare-source', '--requalify-source', '--reverify-format'].includes(process.argv[2]);
  let source;
  if (prepare) {
    // Reuse a durable upload and project on interruption. Never issue performer consent here.
    const key = (bbb ? 'a6-' : 'j06-') + sha(workspaceId + ':' + digest);
    const { project } = await call('/dev/v1/projects', 'POST', {
      selectedAuthorizedWorkspaceId: workspaceId, title: bbb ? 'Big Buck Bunny scene text' : 'Generated geometry grounding', requestId: key }, [200, 201]);
    const uploads = '/api/v1/artifacts/uploads';
    const session = await call(uploads, 'POST', {
      tenantId: owner.tenant, principalId: bbb ? env.MEDIA_A6_PRINCIPAL : env.MEDIA_J06_PRINCIPAL, fileName: sourceFile.split('/').at(-1),
      contentType: 'video/mp4', expectedSizeBytes: bytes.length, expectedSha256: digest,
      classification: 'INTERNAL', retention: reverifyFormat ? 'P7D'
        : process.argv[2] === '--requalify-source' ? 'PT1H' : 'P30D', metadata: {},
    }, 201, { 'Idempotency-Key': reverifyFormat ? key + '-format-verification-v3'
      : process.argv[2] === '--requalify-source' ? key + '-requalification-v2' : key });
    assert.equal(session.expectedSha256, digest);
    const upload = uploads + '/' + encodeURIComponent(session.uploadId);
    const chunkSize = 1024 * 1024;
    let index = session.nextChunkIndex;
    assert.equal(session.bytesReceived, Math.min(index * chunkSize, bytes.length));
    for (let offset = session.bytesReceived; offset < bytes.length; offset += chunkSize) {
      const chunk = bytes.subarray(offset, offset + chunkSize);
      await call(upload + '/chunks/' + index++, 'PUT', chunk, 200, { 'X-Chunk-SHA256': sha(chunk) });
    }
    const artifact = await call(upload + '/complete', 'POST', undefined, 201);
    assert.equal(artifact.sha256, digest);
    source = await call('/dev/v1/projects/' + encodeURIComponent(project.projectId) + '/source-artifacts/'
      + encodeURIComponent(artifact.artifactId) + '/metadata');
    assert.equal(source.artifactId, artifact.artifactId);
    assert.equal(source.sha256, digest);
    assert.ok(source.artifactVersionId);
  } else {
    const status = await call(answers + '/status');
    step = 'installed DI configuration';
    assert.equal(status.documentIntelligence.status, 'CONFIGURED');
    // A fresh upload would have a different identity from the one bound to consent.
    source = { artifactId: env.MEDIA_J06_SOURCE_ID, artifactVersionId: env.MEDIA_J06_SOURCE_VERSION, sha256: digest };
  }
  const id = encodeURIComponent(source.artifactId);
  const sourceQuery = new URLSearchParams({ versionId: source.artifactVersionId, version: 'sha256:' + digest });
  const sourceDigest = createHash('sha256');
  for (let offset = 0; offset < bytes.length; offset += 4 * 1024 * 1024) {
    const end = Math.min(offset + 4 * 1024 * 1024, bytes.length) - 1;
    const chunk = await call('/dev/v1/artifacts/' + id + '/content?' + sourceQuery, 'GET', undefined, 206,
      { Range: 'bytes=' + offset + '-' + end }, true);
    assert.equal(chunk.length, end - offset + 1);
    sourceDigest.update(chunk);
  }
  assert.equal(sourceDigest.digest('hex'), digest);
  const rights = await call('/dev/v1/rights/artifacts/' + id + '/versions/' + encodeURIComponent(source.artifactVersionId) + '/attestations');
  assert.equal(rights.processingAdmissionByPurpose['grounded-answer'].verdict, 'ADMITTED');
  assert.ok(rights.attestations.some(a => a.origin === 'VERIFIED_LICENSE' && a.contentSha256 === digest
    && a.artifactId === source.artifactId && a.artifactVersionId === source.artifactVersionId
    && a.licenseProvenance.catalogEntryId === (bbb ? 'blender-big-buck-bunny-j19-degraded-source'
      : 'media-verified-generated-j06-grounded-v1')));
  if (prepare || process.argv[2] === '--check-source') {
    console.log(JSON.stringify({ artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
      sha256: digest }));
    return;
  }
  const reuseValues = [env.MEDIA_J06_EXCERPT_SOURCE_ID, env.MEDIA_J06_EXCERPT_SOURCE_VERSION,
    env.MEDIA_J06_EXCERPT_SOURCE_SHA256];
  let reuse = reuseValues.some(Boolean) ? {
    artifactId: reuseValues[0], artifactVersionId: reuseValues[1], sha256: reuseValues[2],
  } : null;
  let savedReuse;
  if (excerpts && !reuse) {
    // Read the exact prior v6 outcome. Never fall back to a new child dispatch.
    const priorRequestId = groundedRequestId(false, source);
    const outcome = await call('/dev/v1/request-outcomes/grounded.answer/' + encodeURIComponent(priorRequestId));
    assert.equal(outcome.schema, 'media.dev.request-outcome.v1');
    assert.equal(outcome.lane, 'grounded.answer');
    assert.equal(outcome.requestId, priorRequestId);
    assert.equal(outcome.state, 'COMPLETED');
    assert.equal(outcome.outputs.length, 1);
    const [ref] = outcome.outputs;
    assert.equal(ref.role, 'answer');
    savedReuse = await call(answers + '/' + encodeURIComponent(ref.artifactId));
    assert.equal(savedReuse.artifact.artifactId, ref.artifactId);
    assert.equal(savedReuse.artifact.artifactVersionId, ref.versionId);
    reuse = { artifactId: ref.artifactId, artifactVersionId: ref.versionId, sha256: savedReuse.artifact.sha256 };
  }
  if (reuse) {
    assert.ok(excerpts && !bbb && reuse.artifactId && reuse.artifactVersionId && /^[a-f0-9]{64}$/u.test(reuse.sha256));
  }
  let prior;
  if (reuse) {
    step = 'previous grounded evidence readback';
    const saved = savedReuse ?? await call(answers + '/' + encodeURIComponent(reuse.artifactId));
    assert.equal(saved.artifact.artifactId, reuse.artifactId);
    assert.equal(saved.artifact.artifactVersionId, reuse.artifactVersionId);
    assert.equal(saved.artifact.sha256, reuse.sha256);
    assert.equal(saved.lineage.resultSha256, reuse.sha256);
    for (const key of ['artifactId', 'artifactVersionId', 'sha256']) assert.equal(saved.document.source[key], source[key]);
    assert.equal(saved.document.evidenceCompleteness, 'COMPLETE');
    assert.deepEqual(saved.document.children.map(child => child.kind).sort(), ['DOCUMENT_INTELLIGENCE', 'STT', 'VISION']);
    for (const child of saved.document.children) assert.equal(child.status, 'COMPLETED');
    const query = new URLSearchParams({ versionId: reuse.artifactVersionId, version: 'sha256:' + reuse.sha256 });
    const bytes = await call('/dev/v1/artifacts/' + encodeURIComponent(reuse.artifactId) + '/content?' + query,
      'GET', undefined, 200, {}, true);
    assert.equal(sha(bytes), reuse.sha256);
    prior = JSON.parse(bytes);
    assert.deepEqual(prior, saved.document);
  }
  const contract = guided ? 'speech-guided-excerpts-v1' : excerpts ? 'source-excerpts-v2' : null;
  const request = { requestId: groundedRequestId(bbb, source, excerpts, reuse, contract),
    artifactId: source.artifactId, artifactVersionId: source.artifactVersionId,
    question: 'What is said, what is visible and what text is printed? Cite speech, frame and on-screen text separately.',
    allowPartial: false, language: 'en' };
  if (excerpts) {
    request.excerptModalities = ['SPEECH', 'FRAME', 'SCREEN'];
    request.excerptContract = contract;
  }
  if (reuse) request.excerptSource = reuse;
  const answer = await call(answers, 'POST', request, [200, 201]);
  step = 'development artifact lineage';
  checkGroundedLineage(answer, source, request, groundedMode);
  validateDocument(answer.document, source, request, frames);
  if (prior && guided) {
    assert.deepEqual(answer.document.sourceClock, prior.sourceClock);
    const speech = doc => doc.evidence.filter(item => item.kind === 'TRANSCRIPT_SEGMENT');
    assert.deepEqual(speech(answer.document), speech(prior));
    const sampling = answer.document.speechGuidedSampling;
    assert.equal(sampling.contract, contract);
    assert.deepEqual(sampling.speechSource, reuse);
    assert.equal(sampling.speechExecution, 'REUSED_VERIFIED_RESULT');
    assert.equal(sampling.videoTimebase, frames.streams[0].time_base);
    assert.ok(sampling.frames.length > 0 && sampling.frames.length <= 3);
    for (const selected of sampling.frames) {
      assert.equal(frames.frames[selected.frameNumber].pts, selected.ptsTicks);
      const time = Math.round(Number(frames.frames[selected.frameNumber].pts_time) * 1e6);
      assert.ok(speech(prior).some(item => item.startMicros <= time && time <= item.endMicros));
    }
    for (const item of answer.document.evidence.filter(item => item.kind !== 'TRANSCRIPT_SEGMENT')) {
      assert.ok(sampling.frames.some(selected => selected.frameNumber === item.frame?.frameNumber
        && selected.ptsTicks === item.frame.ptsTicks));
    }
  } else if (prior) {
    for (const key of ['sourceClock', 'children', 'evidence']) assert.deepEqual(answer.document[key], prior[key]);
  }
  // CPU OCR, speech and vision may outlive the original short-lived access token.
  token = await authenticate();
  await select();
  const output = answer.artifact;
  assert.equal(output.artifactId, answer.outputId);
  const content = async () => {
    const query = new URLSearchParams({ versionId: output.artifactVersionId, version: 'sha256:' + output.sha256 });
    const result = await call('/dev/v1/artifacts/' + encodeURIComponent(answer.outputId) + '/content?' + query,
      'GET', undefined, 200, {}, true);
    assert.equal(result.length, output.sizeBytes);
    assert.equal(sha(result), output.sha256);
    assert.deepEqual(JSON.parse(result), answer.document);
  };
  await content();
  step = 'restart selected launcher';
  execFileSync('python3', ['deploy/local-dev/stack.py', '--state-dir', env.MEDIA_LOCAL_DEV_HOME, 'restart-j06-media'],
    { timeout: 320000, stdio: 'ignore' });
  token = await authenticate();
  await select();
  for (const mode of ['reopen', 'replay']) {
    const reopened = mode === 'reopen' ? await call(answers + '/' + encodeURIComponent(answer.outputId))
      : await call(answers, 'POST', request);
    step = 'development artifact ' + mode + ' lineage';
    checkGroundedLineage(reopened, source, request, mode);
    assert.deepEqual(reopened.document, answer.document);
    assert.deepEqual(reopened.artifact, output);
    assert.deepEqual(reopened.lineage, answer.lineage);
    await content();
  }
}
run().catch(error => {
  // Report only a source location. Assertion values can contain private media or tokens.
  const location = String(error?.stack ?? '').match(
    /((?:installed-grounded-lineage|installed-j06-ground-truth|dev-installed-grounded-answer)\.mjs:\d+:\d+)/u);
  console.error((bbb ? 'A6' : 'J-06') + ' installed check failed at ' + step
    + (location ? ' (' + location[1] + ')' : '')
    + (error instanceof GroundedAnswerDispositionError ? ' ' + JSON.stringify(error.summary) : ''));
  process.exitCode = 1;
});
