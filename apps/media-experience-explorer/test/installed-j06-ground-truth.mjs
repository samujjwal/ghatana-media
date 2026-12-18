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
  function checkObjectGeometry(item, scene) {
    const labelWords = words(item.text);
    const sceneWords = words(scene.speech);
    // Other detected objects can describe the printed text or background. The
    // authored shape is the object for which this fixture supplies a box.
    const shapeFacts = [...knownShapes, ...knownColors].filter(word => labelWords.has(word));
    if (!shapeFacts.length) return;
    assert.ok(shapeFacts.every(word => sceneWords.has(word)), 'object label must match its authored scene');
    const frameNumber = item.frame?.frameNumber;
    assert.ok(Number.isSafeInteger(frameNumber), 'object must identify an authored frame');
    const expected = scene.frameBoxesXyxy[frameNumber - scene.firstFrame];
    assert.ok(expected?.length === 4, 'object must have an authored frame box');
    const box = item.box;
    assert.ok(box && [box.x, box.y, box.width, box.height].every(Number.isFinite)
      && box.width > 0 && box.height > 0, 'object must have a finite positive box');
    const [left, top, right, bottom] = expected;
    const intersection = Math.max(0, Math.min(right, box.x + box.width) - Math.max(left, box.x))
      * Math.max(0, Math.min(bottom, box.y + box.height) - Math.max(top, box.y));
    const union = (right - left) * (bottom - top) + box.width * box.height - intersection;
    assert.ok(intersection / union >= 0.5, 'object box must overlap its authored frame box at IoU >= 0.5');
  }
  for (const claim of document.answer.claims) {
    const citedScenes = claim.evidenceIds.flatMap(id => {
      const item = evidence.get(id);
      assert.ok(item, 'citation must resolve to evidence');
      const matches = scenesFor(item);
      assert.ok(matches.length, 'citation must overlap an authored scene or speech interval');
      if (item.kind === 'FRAME_OBJECT') {
        assert.equal(matches.length, 1);
        checkObjectGeometry(item, matches[0]);
      }
      return matches;
    });
    const claimWords = words(claim.text);
    const facts = [...knownShapes, ...knownColors, ...directions].filter(word => claimWords.has(word));
    assert.ok(facts.length, 'fixture claim must identify an authored scene fact');
    assert.ok(citedScenes.some(scene => facts.every(word => words(scene.speech).has(word))),
      'claimed facts must match a cited scene at its authored time');
  }
}
