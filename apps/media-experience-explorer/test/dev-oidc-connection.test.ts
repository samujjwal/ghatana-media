// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { beginLogin, browserDeps, readOidcConfig, type OidcSession } from "../src/oidc-login";
import { configureDevOidcConnection } from "../src/dev-oidc-connection";

describe("configured DEV OIDC connection", () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
    window.sessionStorage.clear();
    window.history.replaceState(null, "", window.location.pathname);
  });

  it("completes PKCE from config, keeps the token in memory, and clears the host session at expiry", async () => {
    vi.useFakeTimers();
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      if (url === tokenEndpoint) return Response.json({ access_token: "test-access-token", token_type: "Bearer", expires_in: 1 });
      throw new Error(`unexpected OIDC request: ${new URL(url).pathname}`);
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    expect(config).not.toBeNull();
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);

    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onSession = vi.fn((_session: OidcSession) => undefined);
    const onExpired = vi.fn();
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });

    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];
    expect(connection.configured).toBe(true);
    await expect(connection.accessTokenFor(session)).resolves.toBe("test-access-token");
    expect(window.location.search).toBe("");
    expect(window.sessionStorage.length).toBe(0);

    await vi.advanceTimersByTimeAsync(1_000);
    expect(onExpired).toHaveBeenCalledTimes(1);
    expect(loginButton.disabled).toBe(false);
    await expect(connection.accessTokenFor(session)).rejects.toThrow("no longer active");
  });

  it("renews before expiry without replacing the session or aborting the active page connection", async () => {
    vi.useFakeTimers();
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    const tokenRequests: URLSearchParams[] = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      const form = new URLSearchParams(init?.body as string);
      tokenRequests.push(form);
      return form.get("grant_type") === "authorization_code"
        ? Response.json({ access_token: "initial-access", refresh_token: "private-refresh", token_type: "Bearer", expires_in: 60 })
        : Response.json({ access_token: "renewed-access", refresh_token: "rotated-refresh", token_type: "Bearer", expires_in: 120 });
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);
    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onExpired = vi.fn();
    let activePageConnection: { readonly session: OidcSession; readonly controller: AbortController } | null = null;
    const onSession = vi.fn((session: OidcSession) => {
      activePageConnection = { session, controller: new AbortController() };
    });
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });
    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];
    const pageConnectionBeforeRenewal = activePageConnection;
    await expect(connection.accessTokenFor(session)).resolves.toBe("initial-access");
    expect(window.sessionStorage.length).toBe(0);
    expect(window.localStorage.length).toBe(0);

    await vi.advanceTimersByTimeAsync(30_000);
    expect(tokenRequests.map((form) => form.get("grant_type"))).toEqual(["authorization_code", "refresh_token"]);
    await expect(connection.accessTokenFor(session)).resolves.toBe("renewed-access");
    expect(onSession).toHaveBeenCalledTimes(1);
    expect(activePageConnection).toBe(pageConnectionBeforeRenewal);
    expect(activePageConnection?.session).toBe(session);
    expect(activePageConnection?.controller.signal.aborted).toBe(false);
    expect(onExpired).not.toHaveBeenCalled();
    expect(window.sessionStorage.length).toBe(0);
    expect(window.localStorage.length).toBe(0);
  });

  it("renews on tab resume when background timer throttling passed the safety window", async () => {
    vi.useFakeTimers();
    vi.setSystemTime(1_000_000);
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    const tokenRequests: URLSearchParams[] = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      const form = new URLSearchParams(init?.body as string);
      tokenRequests.push(form);
      return form.get("grant_type") === "authorization_code"
        ? Response.json({ access_token: "before-background-delay", refresh_token: "private-refresh", token_type: "Bearer", expires_in: 60 })
        : Response.json({ access_token: "after-background-resume", refresh_token: "rotated-private-refresh", token_type: "Bearer", expires_in: 120 });
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);
    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onSession = vi.fn((_session: OidcSession) => undefined);
    const onExpired = vi.fn();
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });
    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];

    // Model a background tab whose 30-second refresh timer was delayed past the safety window.
    vi.setSystemTime(1_051_000);
    Object.defineProperty(document, "visibilityState", { configurable: true, value: "visible" });
    document.dispatchEvent(new Event("visibilitychange"));
    await vi.waitFor(() => expect(tokenRequests.map((form) => form.get("grant_type")))
      .toEqual(["authorization_code", "refresh_token"]));
    await vi.waitFor(() => expect(session.accessToken).toBe("after-background-resume"));
    await expect(connection.accessTokenFor(session)).resolves.toBe("after-background-resume");
    expect(onSession).toHaveBeenCalledTimes(1);
    expect(onExpired).not.toHaveBeenCalled();
    connection.clear();
  });

  it("waits for renewal when the first host request arrives after expiry", async () => {
    vi.useFakeTimers();
    vi.setSystemTime(2_000_000);
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    let resolveRefresh: ((response: Response) => void) | null = null;
    let refreshCalls = 0;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      const form = new URLSearchParams(init?.body as string);
      if (form.get("grant_type") === "authorization_code") {
        return Response.json({ access_token: "expired-access", refresh_token: "private-refresh", token_type: "Bearer", expires_in: 60 });
      }
      refreshCalls += 1;
      return await new Promise<Response>((resolve) => { resolveRefresh = resolve; });
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);
    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onSession = vi.fn((_session: OidcSession) => undefined);
    const onExpired = vi.fn();
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });
    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];

    // Model a throttled background timer: the first resumed host request, not the timer,
    // discovers that the access token expired and must wait for the provider's refresh.
    vi.setSystemTime(session.expiresAtMs + 1);
    let settled = false;
    const tokenRequest = connection.accessTokenFor(session).then((token) => {
      settled = true;
      return token;
    });
    await vi.waitFor(() => expect(refreshCalls).toBe(1));
    expect(settled).toBe(false);
    expect(session.accessToken).toBe("expired-access");
    expect(resolveRefresh).not.toBeNull();
    resolveRefresh!(Response.json({
      access_token: "renewed-after-expiry",
      refresh_token: "rotated-private-refresh",
      token_type: "Bearer",
      expires_in: 120,
    }));

    await expect(tokenRequest).resolves.toBe("renewed-after-expiry");
    expect(session.accessToken).toBe("renewed-after-expiry");
    expect(onExpired).not.toHaveBeenCalled();
    expect(window.sessionStorage.length).toBe(0);
    expect(window.localStorage.length).toBe(0);
    connection.clear();
  });

  it("retries a temporary refresh failure while the access token is valid", async () => {
    vi.useFakeTimers();
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    let refreshCalls = 0;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      const form = new URLSearchParams(init?.body as string);
      if (form.get("grant_type") === "authorization_code") {
        return Response.json({ access_token: "still-valid", refresh_token: "refresh", expires_in: 60 });
      }
      refreshCalls += 1;
      if (refreshCalls === 1) return Response.json({ error: "temporarily_unavailable" }, { status: 503 });
      return Response.json({ access_token: "renewed-after-retry", refresh_token: "refresh-2", expires_in: 120 });
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);
    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onSession = vi.fn((_session: OidcSession) => undefined);
    const onExpired = vi.fn();
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });
    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];

    await vi.advanceTimersByTimeAsync(30_000);
    expect(refreshCalls).toBe(1);
    await expect(connection.accessTokenFor(session)).resolves.toBe("still-valid");
    expect(onExpired).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(5_000);
    expect(refreshCalls).toBe(2);
    await expect(connection.accessTokenFor(session)).resolves.toBe("renewed-after-retry");
    expect(onSession).toHaveBeenCalledTimes(1);
    expect(onExpired).not.toHaveBeenCalled();
  });

  it("clears the session when the provider rejects renewal", async () => {
    vi.useFakeTimers();
    vi.stubEnv("VITE_MEDIA_OIDC_ISSUER", "http://127.0.0.1:18180/realms/ghatana-media");
    vi.stubEnv("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
    const issuer = import.meta.env.VITE_MEDIA_OIDC_ISSUER;
    const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
    const authorizationEndpoint = `${issuer}/protocol/openid-connect/auth`;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/.well-known/openid-configuration")) {
        return Response.json({ issuer, authorization_endpoint: authorizationEndpoint, token_endpoint: tokenEndpoint });
      }
      const form = new URLSearchParams(init?.body as string);
      return form.get("grant_type") === "authorization_code"
        ? Response.json({ access_token: "before-rejection", refresh_token: "invalidated-refresh", expires_in: 60 })
        : Response.json({ error: "invalid_grant" }, { status: 400 });
    }));

    const config = readOidcConfig(import.meta.env, window.location);
    const authorizationUrl = new URL(await beginLogin(config!, browserDeps()));
    window.history.replaceState(null, "", `${window.location.pathname}?state=${authorizationUrl.searchParams.get("state")}&code=test-code`);
    const loginButton = document.createElement("button");
    const status = document.createElement("p");
    const onSession = vi.fn((_session: OidcSession) => undefined);
    const onExpired = vi.fn();
    const connection = configureDevOidcConnection({ loginButton, status, onSession, onExpired });
    await vi.waitFor(() => expect(onSession).toHaveBeenCalledTimes(1));
    const session = onSession.mock.calls[0]![0];

    await vi.advanceTimersByTimeAsync(30_000);
    expect(onExpired).toHaveBeenCalledTimes(1);
    expect(loginButton.disabled).toBe(false);
    await expect(connection.accessTokenFor(session)).rejects.toThrow("no longer active");
  });
});
