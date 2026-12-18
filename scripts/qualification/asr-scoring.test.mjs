import test from 'node:test';
import assert from 'node:assert/strict';
import { editDistance, scoreLocale } from './asr-scoring.mjs';

test('scoring uses locale-independent Unicode case folding', () => {
  const original = String.prototype.toLocaleLowerCase;
  String.prototype.toLocaleLowerCase = function () {
    throw new Error('host locale must not influence qualification scores');
  };
  try {
    const result = scoreLocale([{ clipId: 'one', transcript: 'INDIA नमस्ते' }],
      [{ clipId: 'one', text: 'india नमस्ते' }]);
    assert.equal(result.wer, 0);
    assert.equal(result.cer, 0);
  } finally {
    String.prototype.toLocaleLowerCase = original;
  }
});

function referenceDistance(a, b) {
  let previous = Array.from({ length: b.length + 1 }, (_, i) => i);
  for (let i = 1; i <= a.length; i += 1) {
    const current = [i];
    for (let j = 1; j <= b.length; j += 1) {
      current[j] = Math.min(current[j - 1] + 1, previous[j] + 1,
        previous[j - 1] + Number(a[i - 1] !== b[j - 1]));
    }
    previous = current;
  }
  return previous[b.length];
}

test('long decoder output retains exact edit distance', () => {
  let state = 1234567;
  const random = () => {
    state = (state * 48271) % 2147483647;
    return ['a', 'b', 'क', ' '][state % 4];
  };
  for (let i = 0; i < 8; i += 1) {
    const a = Array.from({ length: 330 + i }, random);
    const b = Array.from({ length: 350 - i }, random);
    assert.equal(editDistance(a, b), referenceDistance(a, b));
    assert.equal(editDistance(b, a), referenceDistance(a, b));
  }
  assert.equal(editDistance(['a', 'b'], Array(100000).fill('a')), 99999);
});
