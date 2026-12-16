import test from 'node:test';
import assert from 'node:assert/strict';
import { diagnostic, runFixedRate, schedule, summarize, validateTemplate }
  from '../scripts/qualification/profile-control-plane.mjs';

function config() {
  return {
    tenantId: 'media-local', principalId: 'owner', statusJobId: 'job-original',
    requestTemplate: {
      operationRef: 'media.operation.job.submit.v1', targetOperationRef: 'media.operation.capability.media-deliver-transcode',
      capabilityRef: 'media.deliver.transcode',
      typedInputs: [
        { payload: { kind: 'accepted-media-artifact', artifactId: 'source', versionId: 'version-1' } },
        { payload: { profileId: 'media.dev.transcode.flac-8khz-mono', profileVersion: '1' } },
      ],
      profile: { configurationDigest: 'sha256:' + 'a'.repeat(64) },
      parameters: { destinationRef: 'delivery-destination:media.dev.private-artifact-registration:1' },
      fallbackPolicy: { mode: 'DENY' },
    },
  };
}

test('profile rejects different operations and reports empty percentiles', () => {
  const bad = config().requestTemplate;
  bad.targetOperationRef = 'other';
  assert.throws(() => validateTemplate(bad));
  assert.deepEqual(summarize([]), { p50Ms: null, p95Ms: null, p99Ms: null });
  assert.deepEqual(summarize([4, 1, 3, 2]), { p50Ms: 2, p95Ms: 4, p99Ms: 4 });
  assert.deepEqual(schedule.tiers, [1, 16, 64]);
});

test('uncertain operations halt further offered work', async () => {
  const result = await runFixedRate({ count: 4, rate: 1000, concurrency: 1, operation: async () => 'unknown' });
  assert.equal(result.unknown, 1);
  assert.equal(result.rejected, 3);
});

test('diagnostic journals unknown submissions without replaying them', async () => {
  const events = [];
  let posts = 0;
  const fetcher = async (_url, options) => {
    if (options.method === 'POST') { posts++; throw new Error('connection lost'); }
    return { status: 200, json: async () => ({ outcome: 'OBSERVED', tenantId: 'media-local',
      principalId: 'owner', job: { jobId: 'job-original' } }) };
  };
  const result = await diagnostic(config(), 'a'.repeat(20), fetcher, e => events.push(e));
  assert.equal(result.outcome, 'INCOMPLETE');
  assert.equal(posts, 1);
  assert.deepEqual(events.map(e => e.state), ['SUBMITTING', 'UNKNOWN']);
  assert.equal(events[0].requestId, events[1].requestId);
});
