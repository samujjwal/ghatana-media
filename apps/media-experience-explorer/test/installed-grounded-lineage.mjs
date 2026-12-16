import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

// The modality-scoped v4 prompt changes generation semantics. A new request ID is needed
// to preserve the previous immutable result and avoid replaying its old answer.
// A6 retains its existing request namespace and result.
export function groundedRequestId(bbb, source, excerpts = false, reuse = null, contract = null) {
  assert.ok(!bbb || !excerpts);
  assert.ok(!reuse || excerpts);
  assert.ok(contract === null || (excerpts && ['source-excerpts-v2', 'speech-guided-excerpts-v1'].includes(contract)));
  if (contract === 'speech-guided-excerpts-v1') assert.ok(reuse);
  if (reuse) {
    const digest = createHash('sha256').update(JSON.stringify([
      source.artifactId, source.artifactVersionId, source.sha256,
      reuse.artifactId, reuse.artifactVersionId, reuse.sha256,
    ])).digest('hex');
    // Spatial OCR lines change the selected evidence. Preserve the earlier immutable result.
    return (contract === 'speech-guided-excerpts-v1' ? 'j06-speech-guided-lines-v2-'
      : contract ? 'j06-reuse-corroborated-v2-' : 'j06-reuse-excerpts-v1-') + digest;
  }
  const digest = createHash('sha256')
    .update(source.artifactId + ':' + source.artifactVersionId + ':' + source.sha256).digest('hex');
  return (bbb ? 'a6-cited-v3-' : contract ? 'j06-corroborated-v2-' : excerpts ? 'j06-excerpts-v1-' : 'j06-cited-v6-') + digest;
}

const ANSWER_STATUSES = ['GROUNDED', 'UNGROUNDED', 'PARTIALLY_GROUNDED'];
const EVIDENCE_KINDS = ['TRANSCRIPT_SEGMENT', 'FRAME', 'FRAME_OBJECT', 'FRAME_TEXT'];
const DIAGNOSTIC_LIMIT = 4096;

// Only fixed enum names and bounded counts can reach the diagnostic output.
export function groundedDispositionSummary(document) {
  const answer = document?.answer;
  const counts = (values, field, allowed) => {
    const result = Object.fromEntries([...allowed, 'OTHER'].map(key => [key, 0]));
    if (Array.isArray(values)) for (const item of values.slice(0, DIAGNOSTIC_LIMIT)) {
      const key = allowed.includes(item?.[field]) ? item[field] : 'OTHER';
      result[key]++;
    }
    return result;
  };
  const claims = Array.isArray(answer?.claims) ? answer.claims : [];
  const flagged = Array.isArray(answer?.flaggedClaims) ? answer.flaggedClaims : [];
  return {
    status: ANSWER_STATUSES.includes(answer?.status) ? answer.status : 'OTHER',
    claims: counts(claims, 'status', ['GROUNDED', 'NOT_GROUNDED']),
    flaggedClaims: counts(flagged, 'status', ['GROUNDED', 'NOT_GROUNDED']),
    evidence: counts(document?.evidence, 'kind', EVIDENCE_KINDS),
  };
}

export class GroundedAnswerDispositionError extends Error {
  constructor(document) {
    super('grounded answer disposition mismatch');
    this.summary = groundedDispositionSummary(document);
  }
}

// A successful POST is either the first registration or an exact durable replay.
// The HTTP status and replay marker must agree before validating the lineage.
export function groundedPostMode(status, view) {
  assert.ok(status === 200 || status === 201);
  assert.equal(view.replayed, status === 200);
  return status === 200 ? 'replay' : 'create';
}

// The installed development result is distinct from the PXD-239 job result.
// Compare independent registration metadata with the bytes read from the artifact.
export function checkGroundedLineage(view, source, request, mode) {
  assert.ok(['create', 'reopen', 'replay'].includes(mode));
  const { document: doc, artifact, lineage } = view;
  assert.equal(view.replayed, mode !== 'create');
  assert.equal(view.schema, 'media.dev.grounded-answer.v1');
  assert.equal(view.scope, 'DEV_ONLY');
  assert.equal(doc.schema, view.schema);
  assert.equal(doc.scope, view.scope);
  assert.equal(doc.kind, 'LOCAL_GROUNDED_ANSWER');
  assert.equal(doc.requestId, request.requestId);
  assert.equal(doc.question, request.question);
  assert.equal(doc.source.artifactId, request.artifactId);
  assert.equal(doc.source.artifactVersionId, request.artifactVersionId);
  for (const key of ['artifactId', 'artifactVersionId', 'sha256']) assert.equal(doc.source[key], source[key]);
  assert.equal(doc.source.contentType, 'video/mp4');
  assert.equal(doc.evidenceCompleteness, 'COMPLETE');
  if (doc.answer?.status !== 'GROUNDED' || !Array.isArray(doc.answer.flaggedClaims)
    || doc.answer.flaggedClaims.length !== 0) throw new GroundedAnswerDispositionError(doc);
  assert.equal(artifact.artifactId, view.outputId);
  assert.notEqual(view.outputId, source.artifactId);
  assert.match(view.outputId, /\S/u);
  assert.match(artifact.artifactVersionId, /\S/u);
  assert.equal(artifact.artifactPath, '/api/v1/artifacts/' + view.outputId);
  assert.equal(artifact.contentType, 'application/json');
  assert.ok(Number.isSafeInteger(artifact.sizeBytes) && artifact.sizeBytes > 0);
  assert.match(artifact.sha256, /^[a-f0-9]{64}$/u);
  assert.equal(lineage.resultSha256, artifact.sha256);
  assert.equal(lineage.groundedSchema, doc.schema);
  for (const key of ['scope', 'kind', 'requestId', 'question', 'source', 'evidenceCompleteness']) {
    assert.deepEqual(lineage[key], doc[key]);
  }
  assert.match(doc.sourceClock.clockId, /\S/u);
  assert.equal(lineage.sourceClockId, doc.sourceClock.clockId);
  assert.equal(lineage.answerStatus, doc.answer.status);
  assert.deepEqual(lineage.children, doc.children.map(({ kind, status }) => ({ kind, status })));
  const models = doc.children.filter(child => child.model).map(child => child.model);
  assert.ok(Object.keys(doc.answerModel).length > 0);
  if (request.excerptModalities) {
    assert.deepEqual(doc.excerptModalities, request.excerptModalities);
    assert.deepEqual(lineage.excerptModalities, request.excerptModalities);
    assert.equal(doc.answerModel.execution, 'DETERMINISTIC');
    assert.equal(doc.answerModel.generationContract, request.excerptContract ?? 'source-excerpts-v1');
    assert.equal(doc.excerptContract, request.excerptContract);
    assert.equal(lineage.excerptContract, request.excerptContract);
    assert.equal(doc.modelReply.applicable, false);
    assert.deepEqual(lineage.models, models);
    if (request.excerptSource) {
      assert.deepEqual(doc.excerptSource, request.excerptSource);
      assert.deepEqual(lineage.excerptSource, request.excerptSource);
    } else {
      assert.equal(doc.excerptSource, undefined);
      assert.equal(lineage.excerptSource, undefined);
    }
    if (request.excerptContract === 'speech-guided-excerpts-v1') {
      assert.deepEqual(doc.speechGuidedSampling, lineage.speechGuidedSampling);
      assert.deepEqual(doc.speechGuidedSampling.speechSource, request.excerptSource);
      assert.equal(doc.speechGuidedSampling.speechExecution, 'REUSED_VERIFIED_RESULT');
    }
  } else {
    assert.deepEqual(lineage.models, [...models, doc.answerModel]);
  }
  const rights = lineage.rightsDecision;
  assert.equal(rights.kind, 'RIGHTS_CONSENT_ATTESTATION');
  assert.equal(rights.scope, 'PROCESSING');
  assert.equal(rights.verdict, 'ADMITTED');
  assert.equal(rights.productionGrant, false);
  assert.match(rights.resolverId, /\S/u);
  // GET carries historical provenance only. Both POSTs must resolve current admission.
  if (mode !== 'reopen') {
    assert.equal(view.admission.scope, rights.scope);
    assert.equal(view.admission.verdict, rights.verdict);
    assert.equal(view.admission.resolverId, rights.resolverId);
    assert.ok(Array.isArray(view.admission.attestationIds) && view.admission.attestationIds.length > 0);
    for (const id of view.admission.attestationIds) assert.match(id, /\S/u);
  }
}
