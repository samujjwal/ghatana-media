import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { checkGroundedLineage, groundedPostMode, groundedRequestId, groundedDispositionSummary,
  GroundedAnswerDispositionError } from './installed-grounded-lineage.mjs';

const source = { artifactId: 'input', artifactVersionId: 'v1', sha256: 'b'.repeat(64), contentType: 'video/mp4' };
const request = { artifactId: 'input', artifactVersionId: 'v1', question: 'fixture?', requestId: 'req' };
function fixture() {
  const schema = 'media.dev.grounded-answer.v1';
  const common = { scope: 'DEV_ONLY', kind: 'LOCAL_GROUNDED_ANSWER', source, question: request.question,
    requestId: request.requestId, evidenceCompleteness: 'COMPLETE' };
  const children = ['STT', 'VISION', 'DOCUMENT_INTELLIGENCE'].map(kind => ({ kind, status: 'COMPLETED' }));
  const right = { scope: 'PROCESSING', verdict: 'ADMITTED', resolverId: 'fixture-resolver' };
  const artifact = { artifactId: 'out', artifactVersionId: 'v2', artifactPath: '/api/v1/artifacts/out',
    sizeBytes: 200, contentType: 'application/json', sha256: 'c'.repeat(64) };
  return { schema, scope: common.scope, outputId: 'out', replayed: false, artifact,
    admission: { ...right, attestationIds: ['test'] },
    document: { ...common, schema, sourceClock: { clockId: 'clock' }, answer: { status: 'GROUNDED', flaggedClaims: [] },
      children: children.map(child => ({ ...child, model: { id: child.kind } })), answerModel: { id: 'qa' } },
    lineage: { ...structuredClone(common), groundedSchema: schema, sourceClockId: 'clock', answerStatus: 'GROUNDED',
      children, models: [...children.map(child => ({ id: child.kind })), { id: 'qa' }],
      rightsDecision: { ...right, kind: 'RIGHTS_CONSENT_ATTESTATION', productionGrant: false },
      resultSha256: artifact.sha256 } };
}

test('revised J06 prompt uses a new stable namespace while A6 retains its identity', () => {
  const digest = createHash('sha256').update('input:v1:' + source.sha256).digest('hex');
  assert.equal(groundedRequestId(false, source), 'j06-cited-v6-' + digest);
  assert.equal(groundedRequestId(true, source), 'a6-cited-v3-' + digest);
  assert.notEqual(groundedRequestId(false, { ...source, artifactVersionId: 'v2' }), groundedRequestId(false, source));
});

test('POST status must agree with the durable replay marker', () => {
  const view = fixture();
  assert.equal(groundedPostMode(201, view), 'create');
  assert.throws(() => groundedPostMode(200, view));
  view.replayed = true;
  assert.equal(groundedPostMode(200, view), 'replay');
  assert.throws(() => groundedPostMode(201, view));
  assert.throws(() => groundedPostMode(202, view));
  checkGroundedLineage(view, source, request, groundedPostMode(200, view));
  view.lineage.resultSha256 = 'd'.repeat(64);
  assert.throws(() => checkGroundedLineage(view, source, request, groundedPostMode(200, view)));
});

test('disposition diagnostics contain only fixed enums and bounded counts', () => {
  const view = fixture();
  view.document.answer = { status: 'PARTIALLY_GROUNDED', claims: [{ status: 'GROUNDED', text: 'private' }],
    flaggedClaims: [{ status: 'NOT_GROUNDED', flags: ['private'], evidenceIds: ['secret'] }] };
  view.document.evidence = [{ kind: 'FRAME', text: 'private' }, { kind: 'secret' }, ...Array(5000).fill({ kind: 'FRAME_TEXT' })];
  const summary = groundedDispositionSummary(view.document);
  assert.equal(summary.status, 'PARTIALLY_GROUNDED');
  assert.equal(summary.claims.GROUNDED, 1);
  assert.equal(summary.flaggedClaims.NOT_GROUNDED, 1);
  assert.equal(summary.evidence.FRAME, 1);
  assert.equal(summary.evidence.OTHER, 1);
  assert.equal(summary.evidence.FRAME_TEXT, 4094);
  assert.doesNotMatch(JSON.stringify(summary), /private|secret/u);
  assert.throws(() => checkGroundedLineage(view, source, request, 'create'), error =>
    error instanceof GroundedAnswerDispositionError && assert.deepEqual(error.summary, summary) === undefined);
  view.document.answer.status = 'secret';
  assert.equal(groundedDispositionSummary(view.document).status, 'OTHER');
});

test('historical GET and currently admitted replay are distinct', () => {
  const view = fixture();
  checkGroundedLineage(view, source, request, 'create');
  view.replayed = true;
  checkGroundedLineage(view, source, request, 'replay');
  delete view.admission;
  checkGroundedLineage(view, source, request, 'reopen');
  assert.throws(() => checkGroundedLineage(view, source, request, 'replay'));
});

test('extractive provenance is bound independently of model-generated answers', () => {
  const view = fixture();
  const excerptRequest = { ...request, excerptModalities: ['SPEECH', 'SCREEN'] };
  view.document.excerptModalities = excerptRequest.excerptModalities;
  view.lineage.excerptModalities = excerptRequest.excerptModalities;
  view.document.answerModel = { execution: 'DETERMINISTIC', generationContract: 'source-excerpts-v1' };
  view.document.modelReply = { applicable: false };
  view.lineage.models.pop();
  checkGroundedLineage(view, source, excerptRequest, 'create');
  view.lineage.excerptModalities = ['FRAME'];
  assert.throws(() => checkGroundedLineage(view, source, excerptRequest, 'create'));
});
for (const [name, change] of Object.entries({
  digest: v => { v.lineage.resultSha256 = 'd'.repeat(64); },
  scope: v => { v.document.scope = 'PRODUCTION'; },
  version: v => { v.lineage.source.artifactVersionId = 'other'; },
  clock: v => { v.lineage.sourceClockId = 'other'; },
  child: v => { v.lineage.children[0].status = 'UNAVAILABLE'; },
  model: v => { v.lineage.models[1].id = 'other'; },
  authority: v => { v.admission.verdict = 'DENIED'; },
  partial: v => { v.document.answer.flaggedClaims.push({}); },
  grant: v => { v.lineage.rightsDecision.productionGrant = true; },
})) test('rejects mismatched ' + name, () => {
  const view = fixture();
  change(view);
  assert.throws(() => checkGroundedLineage(view, source, request, 'create'));
});
