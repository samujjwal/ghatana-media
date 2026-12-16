// Shared, locale-independent word and Unicode-codepoint error scoring.
function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function normalized(value) {
  return value.normalize('NFC').toLocaleLowerCase().trim().replace(/\s+/gu, ' ');
}

function tokens(value) {
  const text = normalized(value);
  return text === '' ? [] : text.split(' ');
}

function codepoints(value) {
  return [...normalized(value)];
}

export function editDistance(reference, hypothesis) {
  let previous = Array.from({ length: hypothesis.length + 1 }, (_, i) => i);
  for (let i = 1; i <= reference.length; i += 1) {
    const current = [i];
    for (let j = 1; j <= hypothesis.length; j += 1) {
      current[j] = Math.min(
        current[j - 1] + 1,
        previous[j] + 1,
        previous[j - 1] + (reference[i - 1] === hypothesis[j - 1] ? 0 : 1),
      );
    }
    previous = current;
  }
  return previous[hypothesis.length];
}

export function scoreLocale(clips, predictions) {
  assert(Array.isArray(clips), 'gold clips must be an array');
  assert(Array.isArray(predictions), 'predictions must be an array');
  for (const prediction of predictions) {
    assert(prediction !== null && typeof prediction === 'object' && !Array.isArray(prediction),
      'prediction must be an object');
    assert(typeof prediction.clipId === 'string' && prediction.clipId.trim().length > 0,
      'prediction clipId is required');
    // An empty string is a valid measured model failure and scores as a full error.
    assert(typeof prediction.text === 'string', `prediction text must be a string for ${prediction.clipId}`);
  }
  const byId = new Map(predictions.map((item) => [item.clipId, item.text]));
  assert(byId.size === predictions.length, 'duplicate prediction clipId');
  let wordErrors = 0;
  let referenceWords = 0;
  let charErrors = 0;
  let referenceCodepoints = 0;
  for (const clip of clips) {
    assert(byId.has(clip.clipId), `missing prediction for ${clip.clipId}`);
    const refWords = tokens(clip.transcript);
    const hypWords = tokens(byId.get(clip.clipId));
    const refChars = codepoints(clip.transcript);
    const hypChars = codepoints(byId.get(clip.clipId));
    wordErrors += editDistance(refWords, hypWords);
    referenceWords += refWords.length;
    charErrors += editDistance(refChars, hypChars);
    referenceCodepoints += refChars.length;
  }
  assert(byId.size === clips.length, 'predictions include unknown clipId');
  assert(referenceWords > 0 && referenceCodepoints > 0, 'empty gold reference denominator');
  return {
    clipCount: clips.length,
    wordErrors,
    referenceWords,
    wer: wordErrors / referenceWords,
    charErrors,
    referenceCodepoints,
    cer: charErrors / referenceCodepoints,
  };
}
