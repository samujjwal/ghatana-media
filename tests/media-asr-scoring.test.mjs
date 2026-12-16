import test from 'node:test';
import assert from 'node:assert/strict';
import { editDistance, scoreLocale } from '../scripts/qualification/asr-scoring.mjs';

test('ASR scoring counts word and Unicode character errors', () => {
  assert.equal(editDistance(['a', 'b'], ['a']), 1);
  const score = scoreLocale([{ clipId: 'one', transcript: 'Hello world' },
    { clipId: 'two', transcript: 'नमस्ते' }],
  [{ clipId: 'one', text: 'hello there' }, { clipId: 'two', text: 'नमस्ते' }]);
  assert.equal(score.wordErrors, 1);
  assert.equal(score.referenceWords, 3);
  assert.equal(score.wer, 1 / 3);
  assert.ok(score.cer > 0);
});

test('ASR scoring refuses missing, extra and duplicate predictions', () => {
  const clips = [{ clipId: 'one', transcript: 'hello' }];
  assert.throws(() => scoreLocale(clips, []));
  assert.throws(() => scoreLocale(clips, [{ clipId: 'one', text: '' }, { clipId: 'one', text: '' }]));
  assert.throws(() => scoreLocale(clips, [{ clipId: 'one', text: '' }, { clipId: 'two', text: '' }]));
  assert.equal(scoreLocale(clips, [{ clipId: 'one', text: '' }]).wer, 1);
});
