import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { createHash } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import { mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const devBin = fileURLToPath(new URL('../dist/cli-dev.js', import.meta.url));
const endpoint = 'http://127.0.0.1:43127';
let directory: string;
let preload: string;
let logPath: string;
let missingBatchPath: string;
let confirmedBatchPath: string;
let confirmedBatchHash: string;
let successPreload: string;
let successLogPath: string;

const token = (() => {
  const iat = Math.floor(Date.now() / 1_000);
  const claims = {
    sub: 'principal-a', tenant_id: 'tenant-a', iss: 'urn:ghatana:media:dev-only', aud: 'ghatana-media-dev',
    dev_only: true, iat, exp: iat + 120, permissions: ['media:job:create', 'media:job:read'],
  };
  return `test.${Buffer.from(JSON.stringify(claims)).toString('base64url')}.fixture`;
})();

beforeAll(async () => {
  directory = await mkdtemp(join(tmpdir(), 'media-cli-unbound-batch-'));
  preload = join(directory, 'fetch.mjs');
  logPath = join(directory, 'requests.jsonl');
  missingBatchPath = join(directory, 'not-admitted-batch.json');
  confirmedBatchPath = join(directory, 'confirmed-batch.json');
  successPreload = join(directory, 'success-fetch.mjs');
  successLogPath = join(directory, 'success-requests.jsonl');
  const plan = JSON.stringify({
    schemaVersion: 'media.dev.batch.v1',
    items: [{
      id: 'item-a',
      command: 'job submit',
      options: { artifact: 'artifact-a', 'request-id': 'request-a', 'job-type': 'TRANSCODE', 'await-finality-ms': 5_000 },
    }],
  });
  await writeFile(confirmedBatchPath, plan);
  confirmedBatchHash = `sha256:${createHash('sha256').update(plan).digest('hex')}`;
  await writeFile(preload, `
import { appendFileSync } from 'node:fs';
globalThis.fetch = async (input, init = {}) => {
  appendFileSync(process.env.FIXTURE_LOG, JSON.stringify({ url: String(input), method: init.method ?? 'GET' }) + '\\n');
  return new Response(JSON.stringify({ error: { code: 'NOT_FOUND', message: 'fixture response', retryable: false } }), {
    status: 404, headers: { 'content-type': 'application/json' },
  });
};
`);
  // This test-only token satisfies the CLI's local claim-shape preflight. The
  // injected fetch replaces transport entirely; no host signature, policy, or
  // production admission is evaluated by this consumer-process fixture.
  await writeFile(successPreload, `
import { appendFileSync } from 'node:fs';
const createdAt = '2026-11-29T12:00:00.000Z';
const json = (body, status) => new Response(JSON.stringify(body), {
  status, headers: { 'content-type': 'application/json' },
});
const job = (request, status, completedAt = null) => ({
  jobId: 'job-request-a', requestId: request.requestId, tenantId: request.tenantId,
  principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType,
  providerId: null, status, createdAt, startedAt: status === 'ACCEPTED' ? null : createdAt,
  completedAt, result: {}, failureCode: null, version: status === 'ACCEPTED' ? 1 : 2,
  expectedArtifactVersion: '', requestFingerprint: 'sha256:' + 'b'.repeat(64),
});
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const headers = new Headers(init.headers);
  const method = init.method ?? 'GET';
  const request = {
    method, path: url.pathname, tenant: headers.get('x-tenant-id'),
    principal: headers.get('x-principal-id'), idempotencyKey: headers.get('idempotency-key'),
    authenticated: /^Bearer .+$/u.test(headers.get('authorization') ?? ''),
    ...(method === 'POST' ? { body: JSON.parse(String(init.body)) } : {}),
  };
  appendFileSync(process.env.SUCCESS_LOG, JSON.stringify(request) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') {
    const body = request.body;
    return json(job(body, 'ACCEPTED'), 202);
  }
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-request-a') {
    return json(job({ tenantId: 'tenant-a', principalId: 'principal-a', artifactId: 'artifact-a',
      requestId: 'request-a', jobType: 'TRANSCODE' }, 'COMPLETED', createdAt), 200);
  }
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected fixture route', retryable: false } }, 500);
};
`);
});

afterAll(async () => { await rm(directory, { recursive: true, force: true }); });

async function invokeChild(args: string[], extraEnvironment: NodeJS.ProcessEnv) {
  const outputDirectory = await mkdtemp(join(tmpdir(), 'media-cli-batch-output-'));
  const stdoutPath = join(outputDirectory, 'stdout');
  const stderrPath = join(outputDirectory, 'stderr');
  const stdoutFile = await open(stdoutPath, 'w');
  const stderrFile = await open(stderrPath, 'w');
  try {
    const status = await new Promise<number | null>((resolve, reject) => {
      let spawnError: Error | undefined;
      const child = spawn(process.execPath, args, {
        env: { ...process.env, ...extraEnvironment, GHATANA_MEDIA_BEARER_TOKEN: token },
        stdio: ['ignore', stdoutFile.fd, stderrFile.fd],
      });
      const timer = setTimeout(() => child.kill('SIGKILL'), 10_000);
      child.on('error', error => { spawnError = error; });
      child.on('close', result => {
        clearTimeout(timer);
        if (spawnError) reject(spawnError);
        else resolve(result);
      });
    });
    const [stdout, stderr] = await Promise.all([readFile(stdoutPath, 'utf8'), readFile(stderrPath, 'utf8')]);
    return { status, stdout, stderr };
  } finally {
    await Promise.all([stdoutFile.close(), stderrFile.close()]);
    await rm(outputDirectory, { recursive: true, force: true });
  }
}

function invoke(options: { endpoint?: string; confirmation?: string } = {}) {
  const args = ['--import', preload, devBin, 'batch', 'run', '--endpoint', options.endpoint ?? endpoint,
    '--tenant', 'tenant-a', '--principal', 'principal-a', '--file', missingBatchPath];
  if (options.confirmation !== undefined) args.push('--confirm-sha256', options.confirmation);
  return invokeChild(args, { FIXTURE_LOG: logPath });
}

function invokeConfirmedBatch() {
  return invokeChild(['--import', successPreload, devBin, 'batch', 'run', '--endpoint', endpoint,
    '--tenant', 'tenant-a', '--principal', 'principal-a', '--file', confirmedBatchPath,
    '--confirm-sha256', confirmedBatchHash], { SUCCESS_LOG: successLogPath });
}

async function writePlan(name: string, items: readonly unknown[]) {
  const planPath = join(directory, name);
  const source = JSON.stringify({ schemaVersion: 'media.dev.batch.v1', items });
  await writeFile(planPath, source);
  return { planPath, fingerprint: `sha256:${createHash('sha256').update(source).digest('hex')}` };
}

function batchItem(requestId: string, awaitFinalityMs: number) {
  return {
    id: 'item-a', command: 'job submit',
    options: { artifact: 'artifact-a', 'request-id': requestId, 'job-type': 'TRANSCODE', 'await-finality-ms': awaitFinalityMs },
  };
}

function invokePlan(planPath: string, fingerprint: string, fixturePath: string, env: NodeJS.ProcessEnv) {
  return invokeChild(['--import', fixturePath, devBin, 'batch', 'run', '--endpoint', endpoint,
    '--tenant', 'tenant-a', '--principal', 'principal-a', '--file', planPath,
    '--confirm-sha256', fingerprint], env);
}

describe('ghatanamedia-api-dev batch command confirmation boundary', () => {
  it('requires exact-file confirmation before reading the plan or dispatching an item', async () => {
    const result = await invoke();
    expect(result.status).toBe(2);
    expect(result.stdout).toBe('');
    expect(JSON.parse(result.stderr)).toMatchObject({
      schemaVersion: 'media.cli-error.v1', commandId: 'media.cli.local-development.batch.run', code: 'INVALID_INVOCATION',
    });
    expect(JSON.parse(result.stderr).message).toContain('--confirm-sha256');
    expect(result.stderr).not.toContain(token);
    await expect(readFile(logPath, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
  });

  it('rejects a non-loopback endpoint before reading the plan or dispatching', async () => {
    const result = await invoke({
      endpoint: 'https://media.example.test',
      confirmation: `sha256:${'0'.repeat(64)}`,
    });
    expect(result.status).toBe(3);
    expect(result.stdout).toBe('');
    expect(JSON.parse(result.stderr)).toMatchObject({
      schemaVersion: 'media.cli-error.v1',
      commandId: 'media.cli.local-development.batch.run',
      code: 'LOCAL_DEV_ENDPOINT_REQUIRED',
    });
    expect(result.stderr).not.toContain(token);
    expect(result.stderr).not.toContain('BATCH_FILE_INVALID');
    await expect(readFile(logPath, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
  });

  it('executes a confirmed plan through the child CLI and succeeds only after exact terminal readback', async () => {
    const result = await invokeConfirmedBatch();
    expect(result.status).toBe(0);
    expect(result.stderr).toBe('');
    const report = JSON.parse(result.stdout);
    expect(report).toMatchObject({
      schemaVersion: 'media.cli-batch-result.v1',
      commandId: 'media.cli.local-development.batch.run',
      planFingerprint: confirmedBatchHash,
      batchId: confirmedBatchHash,
      items: [{
        id: 'item-a', command: 'job submit', requestId: 'request-a', status: 'SUCCESS',
        finality: 'COMPLETED', exitCode: 0, jobId: 'job-request-a',
      }],
      summary: { total: 1, succeeded: 1, failed: 0, outcomeUnknown: 0, notRun: 0, atomic: false, success: true },
    });
    expect(result.stdout).not.toContain(token);

    const requests = (await readFile(successLogPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests).toHaveLength(2);
    expect(requests[0]).toMatchObject({
      method: 'POST', path: '/api/v1/jobs', tenant: 'tenant-a', principal: 'principal-a',
      idempotencyKey: 'request-a', authenticated: true,
      body: {
        tenantId: 'tenant-a', principalId: 'principal-a', artifactId: 'artifact-a',
        requestId: 'request-a', jobType: 'TRANSCODE',
      },
    });
    expect(requests[1]).toMatchObject({
      method: 'GET', path: '/api/v1/jobs/job-request-a', tenant: 'tenant-a', principal: 'principal-a',
    });
    expect(JSON.stringify(requests)).not.toContain(token);
  });

  it('keeps a job UNKNOWN when SIGINT interrupts its final readback', async () => {
    const plan = await writePlan('sigint-after-final-readback.json', [batchItem('request-final-sigint', 5_000)]);
    const fixture = join(directory, 'sigint-after-final-readback-fetch.mjs');
    const requestsPath = join(directory, 'sigint-after-final-readback-requests.jsonl');
    await writeFile(fixture, `
import { appendFileSync } from 'node:fs';
const json = (body, status) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const createdAt = '2026-11-29T12:00:00.000Z';
const job = (request, status) => ({
  jobId: 'job-final-sigint', requestId: request.requestId, tenantId: request.tenantId,
  principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType,
  providerId: null, status, createdAt, startedAt: status === 'ACCEPTED' ? null : createdAt,
  completedAt: status === 'COMPLETED' ? createdAt : null, result: {}, failureCode: null,
  version: status === 'ACCEPTED' ? 1 : 2, expectedArtifactVersion: '',
  requestFingerprint: 'sha256:' + 'f'.repeat(64),
});
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  appendFileSync(process.env.SIGINT_FINAL_LOG, JSON.stringify({ method, path: url.pathname }) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') {
    return json(job(JSON.parse(String(init.body)), 'ACCEPTED'), 202);
  }
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-final-sigint') {
    process.kill(process.pid, 'SIGINT');
    await new Promise(resolve => setTimeout(resolve, 25));
    return json(job({ tenantId: 'tenant-a', principalId: 'principal-a', artifactId: 'artifact-a',
      requestId: 'request-final-sigint', jobType: 'TRANSCODE' }, 'COMPLETED'), 200);
  }
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected', retryable: false } }, 500);
};
`);
    const result = await invokePlan(plan.planPath, plan.fingerprint, fixture, { SIGINT_FINAL_LOG: requestsPath });
    expect(result.status).toBe(130);
    expect(result.stderr).toBe('');
    expect(JSON.parse(result.stdout)).toMatchObject({
      items: [{ id: 'item-a', requestId: 'request-final-sigint', status: 'OUTCOME_UNKNOWN', finality: 'UNKNOWN' }],
      summary: { total: 1, succeeded: 0, outcomeUnknown: 1, notRun: 0, success: false },
    });
    const requests = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests).toEqual([
      { method: 'POST', path: '/api/v1/jobs' },
      { method: 'GET', path: '/api/v1/jobs/job-final-sigint' },
    ]);
  });

  it('keeps transport-defined definitive submit rejections typed while a 422 stays unknown', async () => {
    const plan = await writePlan('typed-submit-rejections.json', [
      batchItem('request-first', 5_000),
      { ...batchItem('request-later', 5_000), id: 'item-b' },
    ]);
    const fixture = join(directory, 'typed-submit-rejection-fetch.mjs');
    await writeFile(fixture, `
import { appendFileSync } from 'node:fs';
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  appendFileSync(process.env.REJECTION_LOG, JSON.stringify({ method, path: url.pathname }) + '\\n');
  const status = Number(process.env.REJECTION_STATUS);
  const code = process.env.REJECTION_CODE;
  return new Response(JSON.stringify({ code, message: 'typed submit rejection',
    correlationId: 'correlation-rejection', retryable: false,
    category: status === 409 ? 'CONFLICT' : 'VALIDATION' }), {
    status, headers: { 'content-type': 'application/json' },
  });
};
`);

    for (const [status, code, expectedBatchCode, expectedStatus] of [
      [400, 'INVALID_REQUEST', 'INVALID_REQUEST', 'ERROR'],
      [409, 'IDEMPOTENCY_CONFLICT', 'IDEMPOTENCY_CONFLICT', 'ERROR'],
      [409, 'VERSION_CONFLICT', 'VERSION_CONFLICT', 'ERROR'],
      [422, 'SOURCE_NOT_ADMITTED', 'OUTCOME_UNKNOWN', 'OUTCOME_UNKNOWN'],
    ] as const) {
      const requestLog = join(directory, `typed-submit-${status}-${code}.jsonl`);
      const result = await invokePlan(plan.planPath, plan.fingerprint, fixture, {
        REJECTION_LOG: requestLog,
        REJECTION_STATUS: String(status),
        REJECTION_CODE: code,
      });
      const report = JSON.parse(result.stdout);
      const unknown = expectedStatus === 'OUTCOME_UNKNOWN';
      expect(result.status).toBe(unknown ? 10 : 1);
      expect(result.stderr).toBe('');
      expect(report.items).toMatchObject([
        { id: 'item-a', requestId: 'request-first', status: expectedStatus,
          finality: unknown ? 'UNKNOWN' : null,
          error: { code: expectedBatchCode, ...(unknown ? {} : { statusCode: status }) } },
        { id: 'item-b', requestId: 'request-later', status: 'NOT_RUN', finality: null },
      ]);
      expect(report.summary).toMatchObject({
        total: 2,
        failed: unknown ? 0 : 1,
        outcomeUnknown: unknown ? 1 : 0,
        notRun: 1,
        success: false,
      });
      const requests = (await readFile(requestLog, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
      expect(requests).toEqual([{ method: 'POST', path: '/api/v1/jobs' }]);
    }
  });

  it('rejects unadmitted commands and malformed confirmed plans before dispatch', async () => {
    for (const command of ['capture start', 'recorder start']) {
      const plan = await writePlan(`${command.replaceAll(' ', '-')}.json`, [{ id: 'item-a', command, options: {} }]);
      const result = await invokePlan(plan.planPath, plan.fingerprint, preload, { FIXTURE_LOG: logPath });
      expect(result.status).toBe(2);
      expect(result.stdout).toBe('');
      expect(JSON.parse(result.stderr)).toMatchObject({
        schemaVersion: 'media.cli-error.v1', commandId: 'media.cli.local-development.batch.run',
        code: 'BATCH_UNKNOWN_COMMAND', jsonPath: 'items[0].command',
      });
      await expect(readFile(logPath, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
    }

    const invalid = await writePlan('invalid-schema.json', [batchItem('request-invalid', 0)]);
    const invalidResult = await invokePlan(invalid.planPath, invalid.fingerprint, preload, { FIXTURE_LOG: logPath });
    expect(invalidResult.status).toBe(2);
    expect(invalidResult.stdout).toBe('');
    expect(JSON.parse(invalidResult.stderr)).toMatchObject({
      schemaVersion: 'media.cli-error.v1', commandId: 'media.cli.local-development.batch.run',
      code: 'BATCH_SCHEMA_INVALID', jsonPath: 'items[0].options.await-finality-ms',
    });
    await expect(readFile(logPath, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
  });

  it.skipIf(process.platform === 'win32')('rejects a confirmed FIFO plan without waiting for a writer or dispatching', async () => {
    const fifo = join(directory, 'plan.fifo');
    const requestLog = join(directory, 'fifo-requests.jsonl');
    execFileSync('mkfifo', [fifo]);

    const result = await invokePlan(fifo, `sha256:${'0'.repeat(64)}`, preload, { FIXTURE_LOG: requestLog });
    expect(result.status).toBe(2);
    expect(result.stdout).toBe('');
    expect(JSON.parse(result.stderr)).toMatchObject({
      schemaVersion: 'media.cli-error.v1', commandId: 'media.cli.local-development.batch.run',
      code: 'BATCH_FILE_INVALID',
    });
    await expect(readFile(requestLog, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
  }, 15_000);

  it('reports a timed-out job read as OUTCOME_UNKNOWN in the child CLI JSON result', async () => {
    const plan = await writePlan('timeout-unknown.json', [batchItem('request-timeout', 5_000)]);
    const fixture = join(directory, 'timeout-fetch.mjs');
    const requestsPath = join(directory, 'timeout-requests.jsonl');
    await writeFile(fixture, `
const json = (body, status) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const createdAt = '2026-11-29T12:00:00.000Z';
const job = (request, status) => ({ jobId: 'job-timeout', requestId: request.requestId, tenantId: request.tenantId,
  principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType, providerId: null,
  status, createdAt, startedAt: null, completedAt: null, result: {}, failureCode: null, version: 1,
  expectedArtifactVersion: '', requestFingerprint: 'sha256:' + 'c'.repeat(64) });
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  const fs = await import('node:fs');
  fs.appendFileSync(process.env.TIMEOUT_LOG, JSON.stringify({ method, path: url.pathname }) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') return json(job(JSON.parse(String(init.body)), 'ACCEPTED'), 202);
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-timeout') return new Promise((resolve, reject) => {
    const signal = init.signal;
    const abort = () => reject(new DOMException('Timed out by request bound.', 'AbortError'));
    if (signal?.aborted) abort(); else signal?.addEventListener('abort', abort, { once: true });
  });
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected', retryable: false } }, 500);
};
`);
    const result = await invokePlan(plan.planPath, plan.fingerprint, fixture, {
      TIMEOUT_LOG: requestsPath, GHATANA_MEDIA_REQUEST_TIMEOUT_MS: '25',
    });
    expect(result.status).toBe(10);
    expect(result.stderr).toBe('');
    expect(JSON.parse(result.stdout)).toMatchObject({
      schemaVersion: 'media.cli-batch-result.v1', commandId: 'media.cli.local-development.batch.run',
      items: [{ id: 'item-a', requestId: 'request-timeout', status: 'OUTCOME_UNKNOWN', finality: 'UNKNOWN', exitCode: 10 }],
      summary: { total: 1, succeeded: 0, failed: 0, outcomeUnknown: 1, notRun: 0, success: false },
    });
    const requests = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests.map(request => request.method)).toEqual(['POST', 'GET']);
  });

  it('keeps a dispatched job UNKNOWN when the owner readback schema is malformed', async () => {
    const plan = await writePlan('malformed-readback.json', [batchItem('request-malformed', 5_000)]);
    const fixture = join(directory, 'malformed-readback-fetch.mjs');
    const requestsPath = join(directory, 'malformed-readback-requests.jsonl');
    await writeFile(fixture, `
import { appendFileSync } from 'node:fs';
const json = (body, status) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const createdAt = '2026-11-29T12:00:00.000Z';
const job = (request, status) => ({
  jobId: 'job-malformed', requestId: request.requestId, tenantId: request.tenantId,
  principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType,
  providerId: null, status, createdAt, startedAt: status === 'ACCEPTED' ? null : createdAt,
  completedAt: status === 'COMPLETED' ? createdAt : null, result: {}, failureCode: null,
  version: status === 'ACCEPTED' ? 1 : 2, expectedArtifactVersion: '',
  requestFingerprint: 'sha256:' + 'e'.repeat(64),
});
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  appendFileSync(process.env.MALFORMED_READBACK_LOG, JSON.stringify({ method, path: url.pathname }) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') {
    return json(job(JSON.parse(String(init.body)), 'ACCEPTED'), 202);
  }
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-malformed') {
    const malformed = job({
      tenantId: 'tenant-a', principalId: 'principal-a', artifactId: 'artifact-a',
      requestId: 'request-malformed', jobType: 'TRANSCODE',
    }, 'COMPLETED');
    delete malformed.requestFingerprint;
    return json(malformed, 200);
  }
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected', retryable: false } }, 500);
};
`);
    const result = await invokePlan(plan.planPath, plan.fingerprint, fixture, {
      MALFORMED_READBACK_LOG: requestsPath,
    });

    expect(result.status).toBe(10);
    expect(result.stderr).toBe('');
    expect(JSON.parse(result.stdout)).toMatchObject({
      schemaVersion: 'media.cli-batch-result.v1',
      commandId: 'media.cli.local-development.batch.run',
      items: [{
        id: 'item-a', requestId: 'request-malformed', status: 'OUTCOME_UNKNOWN',
        finality: 'UNKNOWN', exitCode: 10, jobId: 'job-malformed',
      }],
      summary: { succeeded: 0, failed: 0, outcomeUnknown: 1, notRun: 0, success: false },
    });
    const requests = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests).toEqual([
      { method: 'POST', path: '/api/v1/jobs' },
      { method: 'GET', path: '/api/v1/jobs/job-malformed' },
    ]);
  });

  it('retains the accepted owner job on SIGINT and leaves later items unsubmitted', async () => {
    const plan = await writePlan('interrupted-batch.json', [
      batchItem('request-interrupted', 5_000),
      { ...batchItem('request-later', 5_000), id: 'item-b' },
    ]);
    const fixture = join(directory, 'interrupt-fetch.mjs');
    const requestsPath = join(directory, 'interrupt-requests.jsonl');
    await writeFile(fixture, `
import { appendFileSync } from 'node:fs';
globalThis.fetch = async (input, init = {}) => {
  const method = init.method ?? 'GET';
  const path = new URL(String(input)).pathname;
  appendFileSync(process.env.INTERRUPT_LOG, JSON.stringify({ method, path }) + '\\n');
  if (method === 'POST' && path === '/api/v1/jobs') {
    const request = JSON.parse(String(init.body));
    return new Response(JSON.stringify({
      jobId: 'job-interrupted', requestId: request.requestId, tenantId: request.tenantId,
      principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType,
      providerId: null, status: 'ACCEPTED', createdAt: '2026-11-29T12:00:00.000Z', startedAt: null,
      completedAt: null, result: {}, failureCode: null, version: 1, expectedArtifactVersion: '',
      requestFingerprint: 'sha256:' + 'd'.repeat(64),
    }), { status: 202, headers: { 'content-type': 'application/json' } });
  }
  process.kill(process.pid, 'SIGINT');
  return new Promise((_, reject) => {
    const abort = () => reject(init.signal.reason);
    if (init.signal.aborted) abort();
    else init.signal.addEventListener('abort', abort, { once: true });
  });
};
`);
    const interrupted = await invokePlan(plan.planPath, plan.fingerprint, fixture, { INTERRUPT_LOG: requestsPath });
    expect(interrupted.status).toBe(130);
    expect(interrupted.stderr).toBe('');
    expect(JSON.parse(interrupted.stdout)).toMatchObject({
      items: [
        { id: 'item-a', requestId: 'request-interrupted', jobId: 'job-interrupted', status: 'OUTCOME_UNKNOWN', finality: 'UNKNOWN' },
        { id: 'item-b', requestId: 'request-later', status: 'NOT_RUN', finality: null },
      ],
    });
    const requests = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests).toEqual([
      { method: 'POST', path: '/api/v1/jobs' },
      { method: 'GET', path: '/api/v1/jobs/job-interrupted' },
    ]);
  });

  it('recovers a SIGINT before submit acknowledgement through a read-only scoped lookup', async () => {
    const plan = await writePlan('interrupt-before-ack.json', [
      batchItem('request-lost-ack', 5_000), { ...batchItem('request-never-run', 5_000), id: 'item-b' },
    ]);
    const fixture = join(directory, 'lost-ack-fetch.mjs');
    const state = join(directory, 'lost-ack-state.json');
    const log = join(directory, 'lost-ack-log.jsonl');
    await writeFile(fixture, `
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const createdAt = '2026-11-29T12:00:00.000Z';
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  appendFileSync(process.env.LOST_LOG, JSON.stringify({ method, path: url.pathname }) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') {
    const request = JSON.parse(String(init.body));
    writeFileSync(process.env.LOST_STATE, JSON.stringify({ jobId: 'job-lost-ack', requestId: request.requestId,
      tenantId: request.tenantId, principalId: request.principalId, artifactId: request.artifactId,
      jobType: request.jobType, providerId: null, status: 'COMPLETED', createdAt, startedAt: createdAt,
      completedAt: createdAt, result: {}, failureCode: null, version: 3, expectedArtifactVersion: '',
      requestFingerprint: 'sha256:' + 'd'.repeat(64) }));
    process.kill(process.pid, 'SIGINT');
    return new Promise((_, reject) => {
      const abort = () => reject(init.signal.reason);
      if (init.signal.aborted) abort();
      else init.signal.addEventListener('abort', abort, { once: true });
    });
  }
  const job = JSON.parse(readFileSync(process.env.LOST_STATE, 'utf8'));
  if (method === 'GET' && url.pathname === '/api/v1/jobs') {
    return json({ jobs: [job], observedAt: createdAt, readVersion: 'snapshot-1' });
  }
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-lost-ack') return json(job);
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected', retryable: false } }, 500);
};
`);
    const env = { LOST_STATE: state, LOST_LOG: log };
    const interrupted = await invokePlan(plan.planPath, plan.fingerprint, fixture, env);
    expect(interrupted.status).toBe(130);
    expect(JSON.parse(interrupted.stdout)).toMatchObject({ items: [
      { requestId: 'request-lost-ack', status: 'OUTCOME_UNKNOWN', finality: 'UNKNOWN' },
      { requestId: 'request-never-run', status: 'NOT_RUN' },
    ] });
    const reportPath = join(directory, 'lost-ack-report.json');
    await writeFile(reportPath, interrupted.stdout);
    const inspected = await invokeChild(['--import', fixture, devBin, 'batch', 'inspect',
      '--endpoint', endpoint, '--tenant', 'tenant-a', '--principal', 'principal-a',
      '--file', plan.planPath, '--confirm-sha256', plan.fingerprint, '--report', reportPath], env);
    expect(inspected.status).toBe(10);
    expect(JSON.parse(inspected.stdout)).toMatchObject({ summary: { success: false, readOnly: true }, items: [
      { requestId: 'request-lost-ack', jobId: 'job-lost-ack', status: 'SUCCESS', finality: 'COMPLETED' },
      { requestId: 'request-never-run', status: 'NOT_RUN' },
    ] });
    const requests = (await readFile(log, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests).toEqual([{ method: 'POST', path: '/api/v1/jobs' }, { method: 'GET', path: '/api/v1/jobs' },
      { method: 'GET', path: '/api/v1/jobs/job-lost-ack' }]);
  });

  it('reconciles the same request after CLI restart without creating a second job', async () => {
    const plan = await writePlan('restart-reconcile.json', [batchItem('request-restart', 500)]);
    const fixture = join(directory, 'restart-fetch.mjs');
    const statePath = join(directory, 'restart-state.json');
    const requestsPath = join(directory, 'restart-requests.jsonl');
    await writeFile(fixture, `
import { appendFileSync, existsSync, readFileSync, writeFileSync } from 'node:fs';
const json = (body, status) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const createdAt = '2026-11-29T12:00:00.000Z';
const job = (request, status) => ({ jobId: 'job-restart', requestId: request.requestId, tenantId: request.tenantId,
  principalId: request.principalId, artifactId: request.artifactId, jobType: request.jobType, providerId: null,
  status, createdAt, startedAt: status === 'ACCEPTED' ? null : createdAt,
  completedAt: status === 'COMPLETED' ? createdAt : null, result: {}, failureCode: null,
  version: { ACCEPTED: 1, RUNNING: 2, COMPLETED: 3 }[status], expectedArtifactVersion: '',
  requestFingerprint: 'sha256:' + 'd'.repeat(64) });
globalThis.fetch = async (input, init = {}) => {
  const url = new URL(String(input));
  const method = init.method ?? 'GET';
  const body = method === 'POST' ? JSON.parse(String(init.body)) : undefined;
  appendFileSync(process.env.RESTART_LOG, JSON.stringify({ method, path: url.pathname, requestId: body?.requestId ?? null }) + '\\n');
  if (method === 'POST' && url.pathname === '/api/v1/jobs') {
    let state = existsSync(process.env.RESTART_STATE) ? JSON.parse(readFileSync(process.env.RESTART_STATE, 'utf8')) : null;
    if (state === null) {
      state = { createCount: 1, request: body };
      writeFileSync(process.env.RESTART_STATE, JSON.stringify(state));
    } else if (state.request.requestId !== body.requestId || state.request.artifactId !== body.artifactId) {
      return json({ error: { code: 'IDEMPOTENCY_CONFLICT', message: 'changed request', retryable: false } }, 409);
    }
    return json(job(state.request, 'ACCEPTED'), 202);
  }
  if (method === 'GET' && url.pathname === '/api/v1/jobs/job-restart') {
    const state = JSON.parse(readFileSync(process.env.RESTART_STATE, 'utf8'));
    return json(job(state.request, process.env.RESTART_STATUS), 200);
  }
  return json({ error: { code: 'UNEXPECTED_ROUTE', message: 'unexpected', retryable: false } }, 500);
};
`);

    const unknown = await invokePlan(plan.planPath, plan.fingerprint, fixture, {
      RESTART_STATE: statePath, RESTART_LOG: requestsPath, RESTART_STATUS: 'RUNNING',
    });
    expect(unknown.status).toBe(10);
    expect(unknown.stderr).toBe('');
    expect(JSON.parse(unknown.stdout)).toMatchObject({
      schemaVersion: 'media.cli-batch-result.v1',
      items: [{ id: 'item-a', requestId: 'request-restart', status: 'OUTCOME_UNKNOWN', finality: 'UNKNOWN', jobId: 'job-restart' }],
    });

    const reportPath = join(directory, 'restart-report.json');
    await writeFile(reportPath, unknown.stdout);
    const inspected = await invokeChild(['--import', fixture, devBin, 'batch', 'inspect',
      '--endpoint', endpoint, '--tenant', 'tenant-a', '--principal', 'principal-a',
      '--file', plan.planPath, '--confirm-sha256', plan.fingerprint, '--report', reportPath], {
      RESTART_STATE: statePath, RESTART_LOG: requestsPath, RESTART_STATUS: 'COMPLETED',
    });
    expect(inspected.status).toBe(0);
    expect(JSON.parse(inspected.stdout)).toMatchObject({
      schemaVersion: 'media.cli-batch-inspection.v1', summary: { success: true, readOnly: true },
      items: [{ id: 'item-a', requestId: 'request-restart', jobId: 'job-restart', status: 'SUCCESS', finality: 'COMPLETED' }],
    });
    const afterInspection = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(afterInspection.filter(request => request.method === 'POST')).toHaveLength(1);

    const completed = await invokePlan(plan.planPath, plan.fingerprint, fixture, {
      RESTART_STATE: statePath, RESTART_LOG: requestsPath, RESTART_STATUS: 'COMPLETED',
    });
    expect(completed.status).toBe(0);
    expect(completed.stderr).toBe('');
    expect(JSON.parse(completed.stdout)).toMatchObject({
      schemaVersion: 'media.cli-batch-result.v1',
      items: [{ id: 'item-a', requestId: 'request-restart', status: 'SUCCESS', finality: 'COMPLETED', jobId: 'job-restart' }],
    });
    expect(JSON.parse(await readFile(statePath, 'utf8'))).toMatchObject({
      createCount: 1, request: { requestId: 'request-restart', artifactId: 'artifact-a' },
    });
    const requests = (await readFile(requestsPath, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
    expect(requests.filter(request => request.method === 'POST').map(request => request.requestId))
      .toEqual(['request-restart', 'request-restart']);
  });
});
