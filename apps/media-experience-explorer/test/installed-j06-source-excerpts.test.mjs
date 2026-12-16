import test from 'node:test';
import assert from 'node:assert/strict';
import { checkSourceExcerpts } from './installed-j06-source-excerpts.mjs';
import { groundedRequestId } from './installed-grounded-lineage.mjs';

test('excerpt scenario verifies exact observations and distinct request identity', () => {
  const modalities = ['SPEECH', 'FRAME', 'SCREEN'];
  const evidence = [
    { evidenceId: 'T0', kind: 'TRANSCRIPT_SEGMENT', startMicros: 1000000, endMicros: 1500000, text: 'spoken' },
    { evidenceId: 'F0', kind: 'FRAME', startMicros: 1000000, endMicros: 1000000, text: 'a scene' },
    { evidenceId: 'D0', kind: 'FRAME_TEXT', startMicros: 1000000, endMicros: 1000000, text: 'TEXT' },
  ];
  const claims = [
    { status: 'GROUNDED', evidenceIds: ['T0'], text: 'Speech transcript at 1–1.5 s: spoken' },
    { status: 'GROUNDED', evidenceIds: ['F0'], text: 'Frame caption at 1 s: a scene' },
    { status: 'GROUNDED', evidenceIds: ['D0'], text: 'On-screen OCR at 1 s: TEXT' },
  ];
  const doc = { excerptModalities: modalities, missingExcerptModalities: [], evidence,
    evidenceOffered: ['T0', 'F0', 'D0'], answer: { status: 'GROUNDED', modelClaimCount: 0,
      flaggedClaims: [], claims } };
  checkSourceExcerpts(doc, modalities);
  assert.throws(() => checkSourceExcerpts({ ...doc, missingExcerptModalities: ['SCREEN'] }, modalities));
  assert.throws(() => checkSourceExcerpts({ ...doc, answer: { ...doc.answer,
    claims: [{ ...claims[0], text: 'An invented fact' }, ...claims.slice(1)] } }, modalities));
  const source = { artifactId: 'a', artifactVersionId: 'v', sha256: 'hash' };
  assert.notEqual(groundedRequestId(false, source, true), groundedRequestId(false, source));
  const reuse = { artifactId: 'prior', artifactVersionId: 'v1', sha256: 'digest' };
  assert.notEqual(groundedRequestId(false, source, true, reuse), groundedRequestId(false, source, true));
  assert.notEqual(groundedRequestId(false, source, true, reuse),
    groundedRequestId(false, source, true, { ...reuse, artifactVersionId: 'v2' }));
  assert.notEqual(groundedRequestId(false, source, true, reuse, 'source-excerpts-v2'),
    groundedRequestId(false, source, true, reuse));
  assert.notEqual(groundedRequestId(false, source, true, reuse, 'speech-guided-excerpts-v1'),
    groundedRequestId(false, source, true, reuse, 'source-excerpts-v2'));
  assert.throws(() => groundedRequestId(false, source, true, null, 'speech-guided-excerpts-v1'));
});

test('corroboration must resolve to a different modality at overlapping source time', () => {
  const modalities = ['SPEECH', 'FRAME'];
  const evidence = [
    { evidenceId: 'T', kind: 'TRANSCRIPT_SEGMENT', startMicros: 1000000, endMicros: 2000000, text: 'silver bicycle' },
    { evidenceId: 'F', kind: 'FRAME', startMicros: 1500000, endMicros: 1500000, text: 'silver bicycle' },
  ];
  const doc = { excerptContract: 'source-excerpts-v2', excerptModalities: modalities, missingExcerptModalities: [], evidence,
    evidenceOffered: ['T', 'F'], excerptCorroboration: { T: ['F'], F: ['T'] }, answer: { status: 'GROUNDED',
      modelClaimCount: 0, flaggedClaims: [], claims: [
        { status: 'GROUNDED', evidenceIds: ['T'], text: 'Speech transcript at 1–2 s: silver bicycle' },
        { status: 'GROUNDED', evidenceIds: ['F'], text: 'Frame caption at 1.5 s: silver bicycle' },
      ] } };
  checkSourceExcerpts(doc, modalities);
  checkSourceExcerpts({ ...doc, excerptContract: 'speech-guided-excerpts-v1' }, modalities);
  assert.throws(() => checkSourceExcerpts({ ...doc, excerptCorroboration: { T: ['T'], F: ['T'] } }, modalities));
  assert.throws(() => checkSourceExcerpts({ ...doc, evidence: [evidence[0], { ...evidence[1], startMicros: 3000000,
    endMicros: 3000000 }] }, modalities));
});
