import assert from 'node:assert/strict';

// The generated fixture's scene and audio intervals are authored before model inference.
export function checkGeneratedGroundTruth(document, manifest, sourceSha256) {
  assert.equal(manifest.schemaVersion, 'ghatana.media.j06-generated-grounded.v1');
  assert.ok(manifest.files.some(file => file.path === 'prepared/j06-grounded-geometry.mp4'
    && file.sha256 === sourceSha256));
  const scenes = manifest.scenes;
  const sampleRate = manifest.clock.sampleRate;
  const evidence = new Map(document.evidence.map(item => [item.evidenceId, item]));
  const words = text => new Set(String(text).toLowerCase().match(/[a-z]+/gu) || []);
  const knownShapes = new Set(scenes.map(scene => scene.shape));
  const knownColors = new Set(scenes.map(scene => [...words(scene.speech)][1]));
  const directions = ['right', 'down', 'still'];
  function scenesFor(item) {
    if (item.kind === 'TRANSCRIPT_SEGMENT') {
      return scenes.filter(scene => {
        const interval = scene.speechInterval;
        const start = interval.startSample * 1e6 / sampleRate;
        const end = interval.endSample * 1e6 / sampleRate;
        return item.startMicros < end && item.endMicros > start;
      });
    }
    return scenes.filter(scene => item.frame && item.frame.frameNumber >= scene.firstFrame
      && item.frame.frameNumber < scene.endFrameExclusive);
  }
  for (const claim of document.answer.claims) {
    const citedScenes = claim.evidenceIds.flatMap(id => {
      const item = evidence.get(id);
      assert.ok(item, 'citation must resolve to evidence');
      const matches = scenesFor(item);
      assert.ok(matches.length, 'citation must overlap an authored scene or speech interval');
      return matches;
    });
    const claimWords = words(claim.text);
    const facts = [...knownShapes, ...knownColors, ...directions].filter(word => claimWords.has(word));
    assert.ok(facts.length, 'fixture claim must identify an authored scene fact');
    assert.ok(citedScenes.some(scene => facts.every(word => words(scene.speech).has(word))),
      'claimed facts must match a cited scene at its authored time');
  }
}
