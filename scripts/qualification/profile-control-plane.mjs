// Bounded DEV diagnostic using real canonical transcode admissions and durable job reads.
// This does not establish PXD-296 qualification. Provider execution and held job concurrency
// are not controlled by this client. Never use a replay as a new admission.
import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { appendFileSync, closeSync, constants, fstatSync, fsyncSync, lstatSync, openSync, readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';

export const schedule = Object.freeze({
  rate: 50, warmups: 30, minimumMeasured: 1000, windowSeconds: 300, repetitions: 3,
  tiers: [1, 16, 64], statusP95: 300, admissionP95: 500,
});
const BASE = 'http://127.0.0.1:18090';
const DIAGNOSTIC_ADMISSION_LIMIT = 54;
const idPattern = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

function privateJson(path) {
  const stat = lstatSync(path);
  assert.ok(stat.isFile() && (stat.mode & 0o077) === 0, 'private regular file required');
  return JSON.parse(readFileSync(path, 'utf8'));
}

export function validateTemplate(template) {
  assert.equal(template?.operationRef, 'media.operation.job.submit.v1');
  assert.equal(template?.targetOperationRef, 'media.operation.capability.media-deliver-transcode');
  assert.equal(template?.capabilityRef, 'media.deliver.transcode');
  assert.equal(template?.typedInputs?.[0]?.payload?.kind, 'accepted-media-artifact');
  assert.match(template.typedInputs[0].payload.artifactId, idPattern);
  assert.match(template.typedInputs[0].payload.versionId, idPattern);
  assert.match(template.profile.configurationDigest, /^sha256:[0-9a-f]{64}$/u);
  assert.equal(template.typedInputs[1].payload.profileId, 'media.dev.transcode.flac-8khz-mono');
  assert.equal(template.typedInputs[1].payload.profileVersion, '1');
  assert.equal(template.parameters.destinationRef, 'delivery-destination:media.dev.private-artifact-registration:1');
  assert.equal(template.fallbackPolicy.mode, 'DENY');
  return template;
}

export function summarize(samples) {
  const sorted = [...samples].sort((a, b) => a - b);
  const percentile = q => sorted.length ? sorted[Math.ceil(sorted.length * q) - 1] : null;
  return { p50Ms: percentile(.5), p95Ms: percentile(.95), p99Ms: percentile(.99) };
}

// Fixed arrivals include scheduler delay. There is no unbounded request queue.
export async function runFixedRate({ count, rate, concurrency, operation }) {
  assert.ok(Number.isInteger(count) && count > 0 && count <= 15000);
  assert.ok(Number.isInteger(rate) && rate > 0 && rate <= 1000);
  assert.ok([1, 16, 64].includes(concurrency));
  assert.ok((count - 1) / rate <= 300);
  const start = performance.now();
  const pending = new Set(), samples = [];
  const outcomes = { succeeded: 0, failed: 0, rejected: 0, unknown: 0 };
  let peakOutstanding = 0, halted = false;
  for (let index = 0; index < count; index++) {
    const arrival = start + index * 1000 / rate;
    const delay = arrival - performance.now();
    if (delay > 0) await sleep(delay);
    if (halted || pending.size >= concurrency) {
      outcomes.rejected++;
      continue;
    }
    let task;
    task = Promise.resolve().then(() => operation(index)).then(outcome => {
      assert.ok(['succeeded', 'failed', 'unknown'].includes(outcome));
      outcomes[outcome]++;
      if (outcome === 'unknown') halted = true;
    }).catch(() => {
      outcomes.unknown++;
      halted = true;
    }).finally(() => {
      samples.push(Math.max(0, performance.now() - arrival));
      pending.delete(task);
    });
    pending.add(task);
    peakOutstanding = Math.max(peakOutstanding, pending.size);
  }
  await Promise.all(pending);
  return { offered: count, ...outcomes, peakOutstanding, ...summarize(samples) };
}

export async function diagnostic(config, token, fetcher = fetch, journal = () => {}) {
  const template = validateTemplate(config.requestTemplate);
  assert.match(config.tenantId, idPattern);
  assert.ok(typeof config.principalId === 'string' && config.principalId.length <= 256);
  assert.match(config.statusJobId, idPattern);
  assert.ok(typeof token === 'string' && token.length >= 16);
  const runId = randomUUID(), admitted = new Map(), results = [];
  let admissions = 0;
  const headers = { Authorization: 'Bearer ' + token, 'X-Tenant-Id': config.tenantId,
    'Content-Type': 'application/json' };
  async function call(path, method = 'GET', body) {
    const response = await fetcher(BASE + path, { method, headers, redirect: 'error',
      signal: AbortSignal.timeout(10000), ...(body ? { body: JSON.stringify(body) } : {}) });
    let data;
    try { data = await response.json(); } catch { return { status: response.status, data: null }; }
    return { status: response.status, data };
  }
  async function status(jobId) {
    const { status, data } = await call('/api/v2/jobs/' + encodeURIComponent(jobId));
    return status === 200 && data?.outcome === 'OBSERVED' && data.tenantId === config.tenantId
      && data.principalId === config.principalId && data.job?.jobId === jobId;
  }
  assert.ok(await status(config.statusJobId), 'exact caller-owned status job required');
  for (const tier of schedule.tiers) {
    for (let repetition = 1; repetition <= schedule.repetitions; repetition++) {
      // Two warmups and four measured requests per surface keep this diagnostic at 54 real jobs.
      const submit = async index => {
        if (++admissions > DIAGNOSTIC_ADMISSION_LIMIT) return 'failed';
        const requestId = 'pxd296-' + runId + '-' + tier + '-' + repetition + '-' + index + '-' + admissions;
        const body = { ...structuredClone(template), requestId };
        const requestDigest = createHash('sha256').update(JSON.stringify(body)).digest('hex');
        journal({ state: 'SUBMITTING', requestId, requestDigest });
        let response;
        try { response = await call('/api/v2/jobs', 'POST', body); }
        catch {
          journal({ state: 'UNKNOWN', requestId, requestDigest });
          return 'unknown';
        }
        const { status, data } = response;
        if (status === 422 || data?.outcome === 'REJECTED') {
          journal({ state: 'REJECTED', requestId, requestDigest });
          return 'failed';
        }
        const receipt = data?.durableAdmissionReceipt;
        if (status !== 202 || data?.outcome !== 'REQUEST_ACKNOWLEDGED' || data.requestId !== requestId
          || !idPattern.test(receipt?.jobId ?? '') || !/^sha256:[0-9a-f]{64}$/u.test(receipt?.requestFingerprint ?? ''))
          { journal({ state: 'UNKNOWN', requestId, requestDigest }); return 'unknown'; }
        if (admitted.has(receipt.jobId)) {
          journal({ state: 'UNKNOWN', requestId, requestDigest }); return 'unknown';
        }
        admitted.set(receipt.jobId, requestId);
        journal({ state: 'ACKNOWLEDGED', requestId, requestDigest, jobId: receipt.jobId });
        return 'succeeded';
      };
      const read = async () => await status(config.statusJobId) ? 'succeeded' : 'failed';
      const run = (count, operation) => runFixedRate({ count, rate: schedule.rate, concurrency: tier, operation });
      const [warmStatus, warmAdmission] = await Promise.all([run(2, read), run(2, submit)]);
      if (warmStatus.succeeded !== 2 || warmAdmission.succeeded !== 2)
        return { outcome: 'INCOMPLETE', reason: 'warmup failed or uncertain', results, admitted: admitted.size };
      const [statusResult, admissionResult] = await Promise.all([run(4, read), run(4, submit)]);
      results.push({ tier, repetition, status: statusResult, admission: admissionResult });
      if (statusResult.unknown || admissionResult.unknown)
        return { outcome: 'INCOMPLETE', reason: 'unknown outcome; reconcile original request identities', results,
          admitted: admitted.size };
    }
  }
  let readback = 0;
  for (const jobId of admitted.keys()) if (await status(jobId)) readback++;
  return { outcome: 'DIAGNOSTIC_ONLY', qualified: false, reason: 'provider execution, actual in-flight job tiers and hard limits unverified',
    schedule, admitted: admitted.size, durableReadbacks: readback, results };
}

async function main() {
  const [mode, path] = process.argv.slice(2);
  assert.ok(path && ['--check', '--execute-diagnostic'].includes(mode),
    'usage: profile-control-plane.mjs --check|--execute-diagnostic private-config.json');
  const config = privateJson(path);
  validateTemplate(config.requestTemplate);
  if (mode === '--check') {
    console.log(JSON.stringify({ schedule, diagnosticMaximumAdmissions: DIAGNOSTIC_ADMISSION_LIMIT,
      qualification: 'NOT_EVALUATED' }));
    return;
  }
  const tokenStat = lstatSync(config.tokenFile);
  assert.ok(tokenStat.isFile() && (tokenStat.mode & 0o077) === 0, 'private token file required');
  const token = readFileSync(config.tokenFile, 'utf8').trim();
  const fd = openSync(config.journalFile, constants.O_WRONLY | constants.O_APPEND | constants.O_CREAT | constants.O_NOFOLLOW, 0o600);
  try {
    assert.ok(fstatSync(fd).isFile() && (fstatSync(fd).mode & 0o077) === 0, 'private journal required');
    const journal = entry => { appendFileSync(fd, JSON.stringify(entry) + '\n'); fsyncSync(fd); };
    console.log(JSON.stringify(await diagnostic(config, token, fetch, journal)));
  } finally { closeSync(fd); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)
  main().catch(() => { console.error('Control-plane diagnostic failed; inspect target and reconcile uncertain requests.'); process.exitCode = 1; });
