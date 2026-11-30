import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { createHash } from 'node:crypto';
import { spawn } from 'node:child_process';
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
});
