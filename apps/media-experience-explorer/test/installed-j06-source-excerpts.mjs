import assert from 'node:assert/strict';

// Check exact excerpts independently of the server's selector. Authored scene checks
// remain separate and must also pass in the installed J06 scenario.
export function checkSourceExcerpts(document, modalities) {
  assert.deepEqual(document.excerptModalities, modalities);
  assert.deepEqual(document.missingExcerptModalities, []);
  assert.equal(document.answer.status, 'GROUNDED');
  assert.equal(document.answer.modelClaimCount, 0);
  assert.deepEqual(document.answer.flaggedClaims, []);
  const items = new Map(document.evidence.map(item => [item.evidenceId, item]));
  const kinds = {
    TRANSCRIPT_SEGMENT: ['SPEECH', 'Speech transcript'],
    FRAME: ['FRAME', 'Frame caption'],
    FRAME_OBJECT: ['FRAME', 'Detected object label'],
    FRAME_TEXT: ['SCREEN', 'On-screen OCR'],
  };
  const seen = new Set();
  const cited = [];
  assert.ok(document.answer.claims.length > 0 && document.answer.claims.length <= 8);
  for (const claim of document.answer.claims) {
    assert.equal(claim.status, 'GROUNDED');
    assert.equal(claim.evidenceIds.length, 1);
    const [id] = claim.evidenceIds;
    assert.ok(!cited.includes(id));
    const item = items.get(id);
    assert.ok(item && kinds[item.kind]);
    const [modality, label] = kinds[item.kind];
    assert.ok(modalities.includes(modality));
    const start = String(item.startMicros / 1e6);
    const end = String(item.endMicros / 1e6);
    assert.equal(claim.text, `${label} at ${start === end ? start : start + '–' + end} s: ${item.text}`);
    seen.add(modality);
    cited.push(id);
  }
  assert.deepEqual(document.evidenceOffered, cited);
  assert.deepEqual([...seen].sort(), [...modalities].sort());
}
