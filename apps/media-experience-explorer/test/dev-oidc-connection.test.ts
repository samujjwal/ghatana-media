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
    expect(connection.accessTokenFor(session)).toBe("test-access-token");
    expect(window.location.search).toBe("");
    expect(window.sessionStorage.length).toBe(0);

    await vi.advanceTimersByTimeAsync(1_000);
    expect(onExpired).toHaveBeenCalledTimes(1);
    expect(loginButton.disabled).toBe(false);
    expect(() => connection.accessTokenFor(session)).toThrow("no longer active");
  });
});
