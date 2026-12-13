import { describe, expect, it, vi } from "vitest";
import {
  applyJ01ProjectPage,
  consumeJ01ReturnTarget,
  EMPTY_J01_PAGE,
  J01ApiError,
  J01FirstUseClient,
  J01_RETURN_TARGET,
  preserveJ01ReturnTarget,
  readOidcIdentityAssertion,
  type J01AccessSession,
  type J01ObservedPage,
} from "../src/j01-first-use-client.js";

const TENANT = "tenant-1";
const PRINCIPAL = "principal-1";
const WORKSPACE = "workspace-1";
const SESSION: J01AccessSession = {
  tenantId: TENANT,
  principalId: PRINCIPAL,
  accessToken: "signed-token",
  expiresAtMs: 2_000,
};

function observedPage(overrides: Partial<J01ObservedPage> = {}): J01ObservedPage {
  return {
    operationRef: "media.operation-slice.list-projects",
    outcome: "OBSERVED",
    tenantId: TENANT,
    principalId: PRINCIPAL,
    workspaceId: WORKSPACE,
    queryFingerprint: `sha256:${"a".repeat(64)}`,
    snapshotRef: "snapshot-1",
    observedAt: "2026-12-04T12:00:00Z",
    records: [{ projectId: "project-1", workspaceId: WORKSPACE, title: "Project", projectState: "ACTIVE", headRevisionId: "revision-1" }],
    nextPageToken: null,
    ...overrides,
  };
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

describe("J-01 first-use destination", () => {
  it("persists only the fixed allowlisted return target and consumes it once", () => {
    const values = new Map<string, string>();
    const storage = {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => { values.set(key, value); },
      removeItem: (key: string) => { values.delete(key); },
    };
    preserveJ01ReturnTarget(storage);
    expect([...values.values()]).toEqual([J01_RETURN_TARGET]);
    expect(consumeJ01ReturnTarget(storage)).toBe(J01_RETURN_TARGET);
    expect(consumeJ01ReturnTarget(storage)).toBeNull();
    values.set("media.j01.return-target", "https://outside.example/");
    expect(() => consumeJ01ReturnTarget(storage)).toThrow(/not allowed/u);
  });

  it("derives Media's canonical OIDC principal from the issuer and subject claims", async () => {
    const encode = (value: unknown) => btoa(JSON.stringify(value)).replace(/\+/gu, "-").replace(/\//gu, "_").replace(/=+$/gu, "");
    const issuer = "https://issuer.example/realms/media";
    const token = `e30.${encode({ iss: issuer, tenant_id: TENANT, sub: PRINCIPAL })}.signature`;
    expect(await readOidcIdentityAssertion(token)).toEqual({
      tenantId: TENANT,
      principalId: `oidc:8cffc0540b3641c58d9a9636:${PRINCIPAL}`,
    });
    const emailSubject = "principal@example.com";
    expect(await readOidcIdentityAssertion(`e30.${encode({ iss: issuer, tenant_id: TENANT, sub: emailSubject })}.signature`))
      .toEqual({ tenantId: TENANT, principalId: `oidc:8cffc0540b3641c58d9a9636:${emailSubject}` });
    const nonBreakingSpaceSubject = "\u00a0principal";
    expect(await readOidcIdentityAssertion(`e30.${encode({ iss: issuer, tenant_id: TENANT, sub: nonBreakingSpaceSubject })}.signature`))
      .toEqual({ tenantId: TENANT, principalId: `oidc:8cffc0540b3641c58d9a9636:${nonBreakingSpaceSubject}` });
    expect(await readOidcIdentityAssertion(`e30.${encode({ iss: issuer, tenant_id: "t".repeat(129), sub: PRINCIPAL })}.signature`)).toBeNull();
    expect(await readOidcIdentityAssertion("opaque-token")).toBeNull();
    expect(await readOidcIdentityAssertion(`e30.${encode({ tenant_id: TENANT, sub: PRINCIPAL })}.signature`)).toBeNull();
  });
});

describe("J-01 workspace and project host routes", () => {
  it("sends only the selected workspaceId and navigates only after an exact 204", async () => {
    const fetcher = vi.fn(async () => new Response(null, { status: 204 }));
    const client = new J01FirstUseClient(() => SESSION, fetcher, () => 1_000);
    await expect(client.confirmWorkspaceSelection(WORKSPACE)).resolves.toBeUndefined();
    expect(fetcher).toHaveBeenCalledOnce();
    const [path, init] = fetcher.mock.calls[0] as unknown as [string, RequestInit];
    expect(path).toBe("/api/v1/workspace-context");
    expect(init.method).toBe("PUT");
    expect(JSON.parse(init.body as string)).toEqual({ workspaceId: WORKSPACE });
    expect(init.headers).toEqual({
      Accept: "application/json",
      Authorization: "Bearer signed-token",
      "Content-Type": "application/json",
      "X-Tenant-Id": TENANT,
    });
    expect(init.credentials).toBe("omit");
    expect(init.cache).toBe("no-store");
    expect(init.redirect).toBe("error");
  });

  it("waits for OIDC token renewal before sending the selected workspace request", async () => {
    let resolveToken!: (token: string) => void;
    const renewal = new Promise<string>((resolve) => { resolveToken = resolve; });
    const fetcher = vi.fn(async () => new Response(null, { status: 204 }));
    const client = new J01FirstUseClient(() => ({ ...SESSION, getAccessToken: () => renewal }), fetcher, () => 1_000);

    const request = client.confirmWorkspaceSelection(WORKSPACE);
    await Promise.resolve();
    expect(fetcher).not.toHaveBeenCalled();

    resolveToken("renewed-token");
    await expect(request).resolves.toBeUndefined();
    expect(fetcher).toHaveBeenCalledOnce();
    const [, init] = fetcher.mock.calls[0] as unknown as [string, RequestInit];
    expect(new Headers(init.headers).get("authorization")).toBe("Bearer renewed-token");
  });

  it("keeps a 403 DENIED distinct and treats non-204 or transport failure as UNKNOWN", async () => {
    const denied = new J01FirstUseClient(() => SESSION, vi.fn(async () => new Response(null, { status: 403 })), () => 1_000);
    await expect(denied.confirmWorkspaceSelection(WORKSPACE)).rejects.toMatchObject({ outcome: "DENIED" });
    const unconfirmed = new J01FirstUseClient(() => SESSION, vi.fn(async () => json({}, 200)), () => 1_000);
    await expect(unconfirmed.confirmWorkspaceSelection(WORKSPACE)).rejects.toMatchObject({ outcome: "UNKNOWN", httpStatus: 200 });
    const unauthenticated = new J01FirstUseClient(() => SESSION, vi.fn(async () => new Response(null, { status: 401 })), () => 1_000);
    await expect(unauthenticated.confirmWorkspaceSelection(WORKSPACE)).rejects.toMatchObject({ outcome: "UNKNOWN", httpStatus: 401 });
    const unavailable = new J01FirstUseClient(() => SESSION, vi.fn(async () => { throw new Error("offline"); }), () => 1_000);
    await expect(unavailable.confirmWorkspaceSelection(WORKSPACE)).rejects.toBeInstanceOf(J01ApiError);
    await expect(unavailable.confirmWorkspaceSelection(WORKSPACE)).rejects.toMatchObject({ outcome: "UNKNOWN" });
  });

  it("asserts the exact workspace on every page and preserves the optional opaque cursor", async () => {
    const page = observedPage();
    const fetcher = vi.fn(async () => json(page));
    const client = new J01FirstUseClient(() => SESSION, fetcher, () => 1_000);
    expect(await client.listProjects(WORKSPACE, "opaque.cursor-1")).toEqual(page);
    const [path, init] = fetcher.mock.calls[0] as unknown as [string, RequestInit];
    expect(path).toBe("/api/v1/projects?workspaceId=workspace-1&pageToken=opaque.cursor-1");
    expect(init.method).toBe("GET");
    expect(init.headers).toEqual({ Accept: "application/json", Authorization: "Bearer signed-token", "X-Tenant-Id": TENANT });
    expect(init.cache).toBe("no-store");
    expect(init.credentials).toBe("omit");
  });

  it("distinguishes DENIED and typed UNKNOWN, rejecting malformed or mismatched observations", async () => {
    const denied = new J01FirstUseClient(() => SESSION, vi.fn(async () => new Response(null, { status: 403 })), () => 1_000);
    expect(await denied.listProjects(WORKSPACE)).toEqual({ outcome: "DENIED" });
    const unknownBody = { operationRef: "media.operation-slice.list-projects", outcome: "UNKNOWN_OBSERVATION", reason: "AUTHORITY_UNAVAILABLE" };
    const unknown = new J01FirstUseClient(() => SESSION, vi.fn(async () => json(unknownBody)), () => 1_000);
    expect(await unknown.listProjects(WORKSPACE)).toEqual({ outcome: "UNKNOWN", reason: "AUTHORITY_UNAVAILABLE" });
    const mismatched = new J01FirstUseClient(() => SESSION, vi.fn(async () => json(observedPage({ workspaceId: "workspace-other" }))), () => 1_000);
    expect(await mismatched.listProjects(WORKSPACE)).toEqual({ outcome: "UNKNOWN", reason: "QUERY_UNAVAILABLE" });
    const malformedUnknown = new J01FirstUseClient(() => SESSION, vi.fn(async () => json({ ...unknownBody, records: [observedPage().records[0]] })), () => 1_000);
    expect(await malformedUnknown.listProjects(WORKSPACE)).toEqual({ outcome: "UNKNOWN", reason: "QUERY_UNAVAILABLE" });
  });

  it("clears every prior row when a later page is denied, unknown, stale, or inconsistent", () => {
    const first = applyJ01ProjectPage(EMPTY_J01_PAGE, observedPage({ nextPageToken: "cursor-2" }), {
      tenantId: TENANT, principalId: PRINCIPAL, workspaceId: WORKSPACE,
    }, true);
    expect(first.records).toHaveLength(1);
    expect(applyJ01ProjectPage(first, { outcome: "DENIED" }, {
      tenantId: TENANT, principalId: PRINCIPAL, workspaceId: WORKSPACE,
    }, false).records).toEqual([]);
    expect(applyJ01ProjectPage(first, { outcome: "UNKNOWN", reason: "AUTHORITY_UNAVAILABLE" }, {
      tenantId: TENANT, principalId: PRINCIPAL, workspaceId: WORKSPACE,
    }, false).nextPageToken).toBeNull();
    expect(applyJ01ProjectPage(first, observedPage({ snapshotRef: "snapshot-new" }), {
      tenantId: TENANT, principalId: PRINCIPAL, workspaceId: WORKSPACE,
    }, false).records).toEqual([]);
    expect(applyJ01ProjectPage(first, observedPage({ records: [first.records[0]] }), {
      tenantId: TENANT, principalId: PRINCIPAL, workspaceId: WORKSPACE,
    }, false).records).toEqual([]);
  });
});
