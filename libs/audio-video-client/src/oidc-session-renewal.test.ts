import { describe, expect, it, vi } from "vitest";
import {
  OidcSessionRenewal,
  beginLogin,
  completeLogin,
  type OidcLoginConfig,
  type OidcLoginDeps,
} from "./oidc-login.js";
import { MediaDevProjectTimelineClient } from "./dev-project-timeline.js";
import { MediaDevArtifactMetadataClient } from "./dev-artifact-metadata.js";

const issuer = "http://127.0.0.1:8180/realms/media";
const config: OidcLoginConfig = {
  issuer,
  clientId: "media-browser",
  redirectUri: "http://127.0.0.1:4178/",
  scope: "openid",
};
const discoveryDocument = {
  issuer,
  authorization_endpoint: `${issuer}/protocol/openid-connect/auth`,
  token_endpoint: `${issuer}/protocol/openid-connect/token`,
};

function memoryStorage() {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => { values.set(key, value); },
    removeItem: (key: string) => { values.delete(key); },
  };
}

function json(body: unknown): Response {
  return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
}

describe("OIDC session renewal after suspension", () => {
  it("uses an accelerated configured token lifetime to renew before expiry before a Media request", async () => {
    // The local IdP contract supplies expires_in; a short fixture lifetime exercises
    // the real renewal scheduler without a wall-clock soak or production setting change.
    const accessTokenLifetimeSeconds = 4;
    const refreshEarlyMs = 1_000;
    let now = 1_000_000;
    let requestCounter = 0;
    let nextTimerId = 0;
    const timers = new Map<number, { callback: () => void; delayMs: number }>();
    const refreshTokens: string[] = [];
    let reportRefreshStarted!: () => void;
    const refreshStarted = new Promise<void>((resolve) => { reportRefreshStarted = resolve; });
    const deps: OidcLoginDeps = {
      fetch: vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(_input);
        if (url.endsWith("/.well-known/openid-configuration")) return json(discoveryDocument);
        const form = new URLSearchParams(init?.body as string);
        if (form.get("grant_type") === "authorization_code") {
          return json({
            access_token: "short-lived-access-0",
            refresh_token: "fixture-refresh-0",
            token_type: "Bearer",
            expires_in: accessTokenLifetimeSeconds,
          });
        }
        refreshTokens.push(form.get("refresh_token") ?? "");
        reportRefreshStarted();
        return json({
          access_token: "short-lived-access-1",
          refresh_token: "fixture-refresh-1",
          token_type: "Bearer",
          expires_in: accessTokenLifetimeSeconds,
        });
      }) as unknown as typeof fetch,
      storage: memoryStorage(),
      randomBytes: (length) => new Uint8Array(length).fill(++requestCounter),
      sha256: async (value) => new TextEncoder().encode(`sha256(${value})`),
      now: () => now,
    };
    const state = new URL(await beginLogin(config, deps)).searchParams.get("state");
    const session = await completeLogin(config, `?code=code&state=${state}`, deps);
    const scheduler = {
      setTimeout(callback: () => void, delayMs: number) {
        const id = ++nextTimerId;
        timers.set(id, { callback, delayMs });
        return id as unknown as ReturnType<typeof setTimeout>;
      },
      clearTimeout(handle: ReturnType<typeof setTimeout>) { timers.delete(Number(handle)); },
    };
    const manager = new OidcSessionRenewal(config, deps, scheduler, refreshEarlyMs, 25);
    const onExpired = vi.fn();
    manager.activate(session, onExpired);
    const apiFetch = vi.fn<typeof fetch>().mockResolvedValue(json({
      tenantId: "tenant-dev",
      principalId: "principal-dev",
      selectedAuthorizedWorkspaceId: "workspace-dev",
      workspaceName: "Local DEV",
      authority: "test",
      capabilities: { artifactUpload: false, artifactRead: false },
      scope: "DEV_ONLY",
    }));
    const client = new MediaDevProjectTimelineClient({
      baseUrl: "http://127.0.0.1:8093",
      bearerToken: async () => {
        await manager.refreshIfNeeded(session);
        return session.accessToken;
      },
      fetch: apiFetch,
    });

    try {
      const refreshTimer = [...timers.entries()].find(([, timer]) =>
        timer.delayMs === accessTokenLifetimeSeconds * 1_000 - refreshEarlyMs);
      expect(refreshTimer).toBeDefined();
      const [refreshTimerId, scheduledRefresh] = refreshTimer!;
      now += scheduledRefresh.delayMs;
      timers.delete(refreshTimerId);
      scheduledRefresh.callback();
      await refreshStarted;
      await manager.refreshIfNeeded(session);

      expect(now).toBeLessThan(session.expiresAtMs);
      expect(session.accessToken).toBe("short-lived-access-1");
      expect(refreshTokens).toEqual(["fixture-refresh-0"]);
      await expect(client.getContext()).resolves.toMatchObject({ principalId: "principal-dev" });
      expect(apiFetch).toHaveBeenCalledTimes(1);
      expect(new Headers(apiFetch.mock.calls[0]?.[1]?.headers).get("authorization"))
        .toBe("Bearer short-lived-access-1");
      expect(onExpired).not.toHaveBeenCalled();
    } finally {
      manager.clear();
    }
  });

  it("waits for renewal before timeline and HTTP-core API requests instead of sending an expired bearer", async () => {
    let now = 1_000_000;
    let requestCounter = 0;
    let finishRefresh!: (response: Response) => void;
    let reportRefreshStarted!: () => void;
    const refreshStarted = new Promise<void>((resolve) => { reportRefreshStarted = resolve; });
    const refreshResponse = new Promise<Response>((resolve) => { finishRefresh = resolve; });
    const deps: OidcLoginDeps = {
      fetch: vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(_input);
        if (url.endsWith("/.well-known/openid-configuration")) return json(discoveryDocument);
        const form = new URLSearchParams(init?.body as string);
        if (form.get("grant_type") === "authorization_code") {
          return json({ access_token: "expired-access", refresh_token: "private-refresh", token_type: "Bearer", expires_in: 1 });
        }
        reportRefreshStarted();
        return refreshResponse;
      }) as unknown as typeof fetch,
      storage: memoryStorage(),
      randomBytes: (length) => new Uint8Array(length).fill(++requestCounter),
      sha256: async (value) => new TextEncoder().encode(`sha256(${value})`),
      now: () => now,
    };
    const state = new URL(await beginLogin(config, deps)).searchParams.get("state");
    const session = await completeLogin(config, `?code=code&state=${state}`, deps);
    const scheduler = {
      setTimeout: (_callback: () => void) => 1 as unknown as ReturnType<typeof setTimeout>,
      clearTimeout: (_handle: ReturnType<typeof setTimeout>) => undefined,
    };
    const manager = new OidcSessionRenewal(config, deps, scheduler);
    manager.activate(session, vi.fn());
    now = session.expiresAtMs + 1;
    const apiFetch = vi.fn<typeof fetch>().mockResolvedValue(json({
      tenantId: "tenant-dev",
      principalId: "principal-dev",
      selectedAuthorizedWorkspaceId: "workspace-dev",
      workspaceName: "Local DEV",
      authority: "test",
      capabilities: { artifactUpload: false, artifactRead: false },
      scope: "DEV_ONLY",
    }));
    const client = new MediaDevProjectTimelineClient({
      baseUrl: "http://127.0.0.1:8093",
      bearerToken: async () => {
        await manager.refreshIfNeeded(session);
        return session.accessToken;
      },
      fetch: apiFetch,
    });
    const metadataFetch = vi.fn<typeof fetch>().mockResolvedValue(json({
      operationRef: "media.operation-slice.inspect-artifact-version",
      outcome: "SUCCEEDED",
      observedAt: "2026-12-13T00:00:00Z",
      outputs: [
        { artifactType: "authorized-artifact-version-summary", payload: {
          artifactId: "artifact-dev", versionId: "version-dev", declaredMediaType: "audio/wav", declaredByteLength: 8,
        } },
        { artifactType: "integrity-and-lifecycle-disposition", payload: {
          value: { integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN" },
        } },
      ],
    }));
    const metadataClient = new MediaDevArtifactMetadataClient({
      baseUrl: "http://127.0.0.1:8093",
      tenantId: "tenant-dev",
      getAccessToken: async () => {
        await manager.refreshIfNeeded(session);
        return session.accessToken;
      },
      fetchImpl: metadataFetch,
    });

    try {
      const request = client.getContext();
      const metadataRequest = metadataClient.inspectArtifactVersion("artifact-dev", "version-dev");
      await refreshStarted;
      expect(apiFetch).not.toHaveBeenCalled();
      expect(metadataFetch).not.toHaveBeenCalled();

      finishRefresh(json({ access_token: "fresh-access", token_type: "Bearer", expires_in: 120 }));
      await expect(request).resolves.toMatchObject({ principalId: "principal-dev" });
      await expect(metadataRequest).resolves.toMatchObject({ outcome: "SUCCEEDED" });
      expect(apiFetch).toHaveBeenCalledTimes(1);
      expect(new Headers(apiFetch.mock.calls[0]?.[1]?.headers).get("authorization"))
        .toBe("Bearer fresh-access");
      expect(metadataFetch).toHaveBeenCalledTimes(1);
      expect(new Headers(metadataFetch.mock.calls[0]?.[1]?.headers).get("authorization"))
        .toBe("Bearer fresh-access");
    } finally {
      manager.clear();
    }
  });

  it("uses a private refresh token when the expiry timer wakes after access-token expiry", async () => {
    let now = 1_000_000;
    let nextTimerId = 0;
    const timers = new Map<number, () => void>();
    const scheduler = {
      setTimeout(callback: () => void) {
        const id = ++nextTimerId;
        timers.set(id, callback);
        return id as unknown as ReturnType<typeof setTimeout>;
      },
      clearTimeout(handle: ReturnType<typeof setTimeout>) { timers.delete(Number(handle)); },
    };
    let refreshCount = 0;
    let requestCounter = 0;
    const deps: OidcLoginDeps = {
      fetch: vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(_input);
        if (url.endsWith("/.well-known/openid-configuration")) return json(discoveryDocument);
        const form = new URLSearchParams(init?.body as string);
        if (form.get("grant_type") === "authorization_code") {
          return json({ access_token: "before-suspension", refresh_token: "private-refresh", token_type: "Bearer", expires_in: 1 });
        }
        refreshCount += 1;
        return json({ access_token: "after-resume", token_type: "Bearer", expires_in: 120 });
      }) as unknown as typeof fetch,
      storage: memoryStorage(),
      randomBytes: (length) => new Uint8Array(length).fill(++requestCounter),
      sha256: async (value) => new TextEncoder().encode(`sha256(${value})`),
      now: () => now,
    };
    const state = new URL(await beginLogin(config, deps)).searchParams.get("state");
    const session = await completeLogin(config, `?code=code&state=${state}`, deps);
    const manager = new OidcSessionRenewal(config, deps, scheduler);
    const onExpired = vi.fn();
    manager.activate(session, onExpired);
    try {
      // A suspended tab can wake after both the pre-expiry and expiry timers should have fired.
      now = session.expiresAtMs + 1;
      const overdueExpiry = timers.get(1);
      expect(overdueExpiry).toBeDefined();
      timers.delete(1);
      overdueExpiry!();
      await manager.refreshIfNeeded(session);

      expect(refreshCount).toBe(1);
      expect(session.accessToken).toBe("after-resume");
      expect(session.expiresAtMs).toBe(now + 120_000);
      expect(onExpired).not.toHaveBeenCalled();
    } finally {
      manager.clear();
    }
  });
});
