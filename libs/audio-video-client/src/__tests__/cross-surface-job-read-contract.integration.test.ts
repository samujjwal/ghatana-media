import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { afterEach, describe, expect, it } from "vitest";
import { createMediaCanonicalClient, type CanonicalProcessingJob } from "../canonical-operations.js";
import { runLocalDevelopmentCli } from "../cli.js";

/**
 * Cross-surface protocol contract only: the SDK and CLI use a real loopback
 * HTTP socket against a deterministic local peer. This does not start the Media
 * launcher or establish database, authority, provider, rights, or output evidence.
 */
const timestamp = "2026-12-15T12:00:00.000Z";
const tenantId = "contract-tenant";
const principalId = "contract-principal";
const jobId = "contract-job-1";

function tokenFor(principal: string, permissions = ["media:job:read"]): string {
  const now = Math.floor(Date.now() / 1_000);
  const claims = {
    sub: principal,
    tenant_id: tenantId,
    iss: "urn:ghatana:media:dev-only",
    aud: "ghatana-media-dev",
    dev_only: true,
    iat: now,
    exp: now + 120,
    permissions,
  };
  return `contract.${Buffer.from(JSON.stringify(claims)).toString("base64url")}.test-only`;
}

function job(status: CanonicalProcessingJob["status"], version: number): CanonicalProcessingJob {
  return {
    jobId,
    requestId: "contract-request-1",
    tenantId,
    principalId,
    artifactId: "contract-artifact-1",
    jobType: "TRANSCODE",
    providerId: null,
    status,
    createdAt: timestamp,
    startedAt: timestamp,
    completedAt: status === "COMPLETED" ? "2026-12-15T12:00:01.000Z" : null,
    result: status === "COMPLETED" ? { fixtureMarker: "contract-peer-only" } : {},
    failureCode: status === "OUTCOME_UNKNOWN" ? "PROCESSING_OUTCOME_UNKNOWN" : null,
    version,
    expectedArtifactVersion: "",
    requestFingerprint: `sha256:${"c".repeat(64)}`,
  };
}

interface PeerRequest {
  readonly method: string;
  readonly path: string;
  readonly tenant: string | undefined;
  readonly principal: string | undefined;
  readonly authorization: string | undefined;
}

const servers: Server[] = [];

async function withContractPeer(
  handler: (request: IncomingMessage, response: ServerResponse) => void,
  run: (endpoint: string) => Promise<void>,
): Promise<void> {
  const server = createServer(handler);
  servers.push(server);
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("Contract peer did not bind a loopback port.");
  await run(`http://127.0.0.1:${address.port}`);
}

afterEach(async () => {
  await Promise.all(servers.splice(0).map((server) => new Promise<void>((resolve) => {
    server.close(() => resolve());
  })));
});

async function captureLocalCli(args: readonly string[], token: string): Promise<{
  readonly exitCode: number;
  readonly stdout: string;
  readonly stderr: string;
}> {
  const originalOut = process.stdout.write;
  const originalErr = process.stderr.write;
  const priorExit = process.exitCode;
  let stdout = "";
  let stderr = "";
  process.exitCode = undefined;
  process.stdout.write = ((chunk: unknown) => { stdout += String(chunk); return true; }) as typeof process.stdout.write;
  process.stderr.write = ((chunk: unknown) => { stderr += String(chunk); return true; }) as typeof process.stderr.write;
  try {
    await runLocalDevelopmentCli(args, token);
    return { exitCode: Number(process.exitCode ?? 0), stdout, stderr };
  } finally {
    process.stdout.write = originalOut;
    process.stderr.write = originalErr;
    process.exitCode = priorExit;
  }
}

function cliJobGet(endpoint: string, principal: string): string[] {
  return ["job", "get", "--endpoint", endpoint, "--tenant", tenantId,
    "--principal", principal, "--job", jobId];
}

function singleHeader(value: string | string[] | undefined): string | undefined {
  return typeof value === "string" ? value : undefined;
}

describe("SDK and CLI against a deterministic local job-read contract peer", () => {
  it("preserves UNKNOWN, exact same-job readback, scope parity, and denial over loopback HTTP", async () => {
    const ownerToken = tokenFor(principalId);
    const deniedPrincipal = "contract-other-principal";
    const deniedToken = tokenFor(deniedPrincipal);
    const identities = new Map([
      [ownerToken, principalId],
      [deniedToken, deniedPrincipal],
    ]);
    const requests: PeerRequest[] = [];
    let ownerReadCount = 0;

    await withContractPeer((request, response) => {
      const authorization = request.headers.authorization;
      const principal = authorization?.startsWith("Bearer ")
        ? identities.get(authorization.slice("Bearer ".length))
        : undefined;
      const requestTenant = singleHeader(request.headers["x-tenant-id"]);
      const requestPrincipal = singleHeader(request.headers["x-principal-id"]);
      requests.push({
        method: request.method ?? "",
        path: request.url ?? "",
        tenant: requestTenant,
        principal: requestPrincipal,
        authorization,
      });
      const json = (body: unknown, status = 200): void => {
        response.writeHead(status, { "content-type": "application/json" });
        response.end(JSON.stringify(body));
      };

      if (request.method !== "GET" || request.url !== `/api/v1/jobs/${jobId}`) {
        json({ error: { code: "NOT_FOUND", message: "Only the exact job GET is in this contract fixture." } }, 404);
        return;
      }
      if (!principal || requestTenant !== tenantId || requestPrincipal !== principal) {
        json({ error: { code: "FORBIDDEN", message: "The local contract peer denied this scoped read.", retryable: false } }, 403);
        return;
      }
      if (principal !== principalId) {
        json({ error: { code: "FORBIDDEN", message: "The local contract peer denied this scoped read.", retryable: false } }, 403);
        return;
      }
      ownerReadCount++;
      json(ownerReadCount === 1 ? job("OUTCOME_UNKNOWN", 9) : job("COMPLETED", 10));
    }, async (endpoint) => {
      const sdk = createMediaCanonicalClient({
        baseUrl: endpoint,
        tenantId,
        defaultHeaders: { "X-Principal-Id": principalId },
        getAccessToken: () => ownerToken,
      });

      const unknownRead = await sdk.getJob(jobId);
      expect(unknownRead).toEqual(job("OUTCOME_UNKNOWN", 9));

      const cliRead = await captureLocalCli(cliJobGet(endpoint, principalId), ownerToken);
      expect(cliRead.exitCode).toBe(0);
      expect(cliRead.stderr).toBe("");
      expect(JSON.parse(cliRead.stdout)).toEqual({
        schemaVersion: "media.cli-result.v1",
        commandId: "media.cli.local-development.job.get",
        job: job("COMPLETED", 10),
      });

      const deniedRead = await captureLocalCli(cliJobGet(endpoint, deniedPrincipal), deniedToken);
      expect(deniedRead.exitCode).toBe(1);
      expect(deniedRead.stdout).toBe("");
      expect(JSON.parse(deniedRead.stderr)).toMatchObject({
        schemaVersion: "media.cli-error.v1",
        commandId: "media.cli.local-development.job.get",
        code: "FORBIDDEN",
        statusCode: 403,
      });
      expect(deniedRead.stderr).not.toContain(deniedToken);
    });

    expect(requests).toEqual([
      { method: "GET", path: `/api/v1/jobs/${jobId}`, tenant: tenantId, principal: principalId, authorization: `Bearer ${ownerToken}` },
      { method: "GET", path: `/api/v1/jobs/${jobId}`, tenant: tenantId, principal: principalId, authorization: `Bearer ${ownerToken}` },
      { method: "GET", path: `/api/v1/jobs/${jobId}`, tenant: tenantId, principal: deniedPrincipal, authorization: `Bearer ${deniedToken}` },
    ]);
    expect(requests.every(({ method }) => method === "GET")).toBe(true);
    expect(ownerReadCount).toBe(2);
  });
});
