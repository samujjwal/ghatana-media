import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { setTimeout } from 'node:timers/promises';
import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';
import { MediaDevOnlyProjectRenderClient } from '@audio-video/client/dev-project-render';
import { readFinalRenderJobOutcome } from '@audio-video/client/recorder-orchestrator';

const [baseUrl, tenantId, principalId, playablePath, captionPath] = process.argv.slice(2);
const token = process.env.MEDIA_RECORDER_FIXTURE_TOKEN;
assert.ok(token, 'the signed recorder fixture token is required');
const config = {
  baseUrl, tenantId, defaultHeaders: { 'X-Principal-Id': principalId },
  getAccessToken: () => token, requestTimeoutMs: 5000,
};
const client = createMediaCanonicalClient(config);
const canonical = JSON.parse(readFileSync(0, 'utf8'));
const direct = canonical.directRequestFields;
const input = {
  requestId: canonical.requestId, authenticatedContext: { tenantId, principalId },
  resolvedPlan: direct.exactTargetRefs[0].exactVersion,
  explicitConfirmation: direct.explicitConfirmation, sourceSnapshot: direct.sourceSnapshot,
  profile: canonical.profile, deadline: canonical.deadline, resourceBudget: canonical.resourceBudget,
  purpose: canonical.purpose, purposeRef: canonical.purposeRef,
};

const accepted = await client.submitFinalRenderJob(input);
assert.equal(accepted.outcome, 'REQUEST_ACKNOWLEDGED', JSON.stringify(accepted));
const deadline = Date.now() + 45_000;
let result;
while (Date.now() < deadline) {
  const observed = await readFinalRenderJobOutcome(accepted, client);
  assert.equal(observed.outcome, 'OBSERVED', JSON.stringify(observed));
  if (observed.recorderRenderResult) {
    result = observed.recorderRenderResult;
    break;
  }
  assert.ok(['ACCEPTED', 'QUEUED', 'RUNNING'].includes(observed.job.status), JSON.stringify(observed.job));
  await setTimeout(150);
}
assert.ok(result, 'the acknowledged recorder job did not publish its exact result');
assert.deepEqual(result.resolvedPlanVersionRef, { tenantId, ...input.resolvedPlan });
assert.equal(result.logicalJobId, accepted.logicalJobId);
assert.equal(result.registrationReceiptRef.attemptNumber, 1);
assert.deepEqual(result.registrationReceiptRef.artifactVersionRef, result.artifactVersionRef);

const replay = await client.submitFinalRenderJob(input);
assert.equal(replay.outcome, 'REQUEST_ACKNOWLEDGED');
assert.equal(replay.logicalJobId, accepted.logicalJobId);
assert.equal(replay.requestFingerprint, accepted.requestFingerprint);
assert.equal(replay.durableAdmissionReceipt.acceptedAt, accepted.durableAdmissionReceipt.acceptedAt);
assert.equal(replay.durableAdmissionReceipt.replayDisposition, 'SAME_REQUEST_REPLAY');
const publishedReadback = await readFinalRenderJobOutcome(replay, client);
assert.deepEqual(publishedReadback.recorderRenderResult, result);

assert.equal(result.companionArtifacts?.length, 1);
const companion = result.companionArtifacts[0];
const playback = new MediaDevOnlyProjectRenderClient(config);
const { video, captions } = await playback.readRecorderPlaybackBundle(publishedReadback);
assert.ok(captions, 'the published recorder job must include the authorized caption companion');
assert.equal(createHash('sha256').update(video).digest('hex'), result.contentDigest);
assert.equal(createHash('sha256').update(captions).digest('hex'), companion.contentDigest);
writeFileSync(playablePath, video);
writeFileSync(captionPath, captions);
process.stdout.write(JSON.stringify({ accepted, replay, result }));
