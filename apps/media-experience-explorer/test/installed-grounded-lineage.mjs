import assert from 'node:assert/strict';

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
  assert.equal(doc.answer.status, 'GROUNDED');
  assert.deepEqual(doc.answer.flaggedClaims, []);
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
  assert.deepEqual(lineage.models, [...models, doc.answerModel]);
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
