import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { checkGeneratedGroundTruth } from './installed-j06-ground-truth.mjs';

const manifest = JSON.parse(readFileSync('examples/media-reference-pack/j06-generated-grounded-v1/manifest.json', 'utf8'));
const digest = manifest.files.find(file => file.path.endsWith('.mp4')).sha256;
function document(text, evidence) {
  return { evidence: [evidence], answer: { claims: [{ text, evidenceIds: [evidence.evidenceId] }] } };
}

test('fixture claims are checked against the cited scene and speech intervals', () => {
  const frame = { evidenceId: 'F0', kind: 'FRAME', frame: { frameNumber: 20 } };
  checkGeneratedGroundTruth(document('Blue square moves right', frame), manifest, digest);
  assert.throws(() => checkGeneratedGroundTruth(document('Red circle moves down', frame), manifest, digest));
  const speech = { evidenceId: 'T0', kind: 'TRANSCRIPT_SEGMENT', startMicros: 250000, endMicros: 2250000 };
  checkGeneratedGroundTruth(document('Blue square', speech), manifest, digest);
  assert.throws(() => checkGeneratedGroundTruth(document('Green triangle', speech), manifest, digest));
  assert.throws(() => checkGeneratedGroundTruth(document('Blue square', frame), manifest, 'wrong-digest'));
});
