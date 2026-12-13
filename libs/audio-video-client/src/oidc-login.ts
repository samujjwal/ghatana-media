/**
 * Provider-neutral OIDC sign-in for Media browser hosts: authorization code flow with PKCE (S256), no client secret.
 *
 * Access tokens are returned to the caller for page-memory use. Provider refresh tokens stay in private in-memory
 * session state and never appear on the public session object or browser storage. Only the short-lived PKCE verifier,
 * state and redirect URI survive the redirect, in sessionStorage (cleared as soon as the callback is handled).
 * Nothing here is provider specific: endpoints come from the issuer's discovery document, which must name the
 * configured issuer. The login option is hidden unless an issuer and client id are configured.
 */

export interface OidcLoginConfig {
  readonly issuer: string;
  readonly clientId: string;
  readonly redirectUri: string;
  readonly scope: string;
}

export interface OidcDiscovery {
  readonly authorizationEndpoint: string;
  readonly tokenEndpoint: string;
}

export interface OidcLoginDeps {
  readonly fetch: typeof fetch;
  readonly storage: Pick<Storage, "getItem" | "setItem" | "removeItem">;
  readonly randomBytes: (length: number) => Uint8Array;
  readonly sha256: (value: string) => Promise<Uint8Array>;
  readonly now: () => number;
}

export interface OidcSession {
  readonly accessToken: string;
  /** Epoch milliseconds, from the provider's expires_in; the host re-verifies the token on every request. */
  readonly expiresAtMs: number;
}

interface OidcSessionState {
  readonly issuer: string;
  readonly clientId: string;
  readonly tokenEndpoint: string;
  accessToken: string;
  expiresInMs: number;
  expiresAtMs: number;
  refreshToken: string | null;
  refreshPromise: Promise<OidcSession> | null;
  discarded: boolean;
}

// Refresh credentials never appear on the public OidcSession object or in browser storage. A WeakMap keeps
// them private to this module while the stable session object lets existing page connections see new access tokens.
const sessionState = new WeakMap<OidcSession, OidcSessionState>();

/** Treat the exact expiry instant (and an invalid expiry) as expired. */
export function isOidcSessionExpired(session: Pick<OidcSession, "expiresAtMs">, nowMs = Date.now()): boolean {
  return !Number.isFinite(session.expiresAtMs) || nowMs >= session.expiresAtMs;
}

export class OidcLoginError extends Error {
  constructor(readonly code: string, message: string, readonly retryable = false) {
    super(message);
    this.name = "OidcLoginError";
  }
}

const STORAGE_KEY = "media.oidc.pkce.pending";
const MAX_PENDING_AGE_MS = 10 * 60 * 1000;

/** Returns null when OIDC login is not configured; callers must keep authenticated features unavailable. */
export function readOidcConfig(
  env: { readonly VITE_MEDIA_OIDC_ISSUER?: string; readonly VITE_MEDIA_OIDC_CLIENT_ID?: string; readonly VITE_MEDIA_OIDC_SCOPE?: string },
  location: { readonly origin: string; readonly pathname: string },
): OidcLoginConfig | null {
  const issuer = env.VITE_MEDIA_OIDC_ISSUER?.trim();
  const clientId = env.VITE_MEDIA_OIDC_CLIENT_ID?.trim();
  if (!issuer || !clientId) return null;
  requireSecureEndpoint(issuer, "issuer");
  return { issuer, clientId, redirectUri: `${location.origin}${location.pathname}`, scope: env.VITE_MEDIA_OIDC_SCOPE?.trim() || "openid" };
}

/** https is required except for loopback hosts, which exist only for local development. */
export function requireSecureEndpoint(value: string, label: string): URL {
  let url: URL;
  try { url = new URL(value); } catch { throw new OidcLoginError("OIDC_ENDPOINT_INVALID", `The ${label} is not an absolute URL.`); }
  const loopback = url.hostname === "localhost" || url.hostname === "127.0.0.1" || url.hostname === "[::1]" || url.hostname.endsWith(".localhost");
  if (url.username || url.password || !(url.protocol === "https:" || (url.protocol === "http:" && loopback))) {
    throw new OidcLoginError("OIDC_ENDPOINT_INSECURE", `The ${label} must use https (http is allowed only on loopback).`);
  }
  return url;
}

export async function discover(config: OidcLoginConfig, deps: Pick<OidcLoginDeps, "fetch">): Promise<OidcDiscovery> {
  const base = config.issuer.endsWith("/") ? config.issuer.slice(0, -1) : config.issuer;
  const response = await deps.fetch(`${base}/.well-known/openid-configuration`, { headers: { Accept: "application/json" }, credentials: "omit" });
  if (!response.ok) throw new OidcLoginError("OIDC_DISCOVERY_FAILED", "The identity provider's discovery document is unavailable.");
  const document = await response.json() as Record<string, unknown>;
  if (document.issuer !== config.issuer) throw new OidcLoginError("OIDC_ISSUER_MISMATCH", "The discovery document names a different issuer.");
  const authorizationEndpoint = typeof document.authorization_endpoint === "string" ? document.authorization_endpoint : "";
  const tokenEndpoint = typeof document.token_endpoint === "string" ? document.token_endpoint : "";
  requireSecureEndpoint(authorizationEndpoint, "authorization endpoint");
  requireSecureEndpoint(tokenEndpoint, "token endpoint");
  return { authorizationEndpoint, tokenEndpoint };
}

const base64Url = (bytes: Uint8Array): string => {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/gu, "-").replace(/\//gu, "_").replace(/=+$/u, "");
};

/** RFC 7636: a 43+ character verifier from 32 random bytes and its S256 challenge. */
export async function createPkcePair(deps: Pick<OidcLoginDeps, "randomBytes" | "sha256">): Promise<{ verifier: string; challenge: string }> {
  const verifier = base64Url(deps.randomBytes(32));
  return { verifier, challenge: base64Url(await deps.sha256(verifier)) };
}

/** Builds the authorization URL and remembers the PKCE verifier and state for the callback. */
export async function beginLogin(config: OidcLoginConfig, deps: OidcLoginDeps): Promise<string> {
  const discovery = await discover(config, deps);
  const { verifier, challenge } = await createPkcePair(deps);
  const state = base64Url(deps.randomBytes(24));
  deps.storage.setItem(STORAGE_KEY, JSON.stringify({ state, verifier, redirectUri: config.redirectUri, createdAtMs: deps.now() }));
  const url = new URL(discovery.authorizationEndpoint);
  url.searchParams.set("response_type", "code");
  url.searchParams.set("client_id", config.clientId);
  url.searchParams.set("redirect_uri", config.redirectUri);
  url.searchParams.set("scope", config.scope);
  url.searchParams.set("state", state);
  url.searchParams.set("code_challenge", challenge);
  url.searchParams.set("code_challenge_method", "S256");
  return url.toString();
}

/** True when the current URL looks like an authorization response for this page. */
export function isCallback(search: string): boolean {
  const params = new URLSearchParams(search);
  return params.has("state") && (params.has("code") || params.has("error"));
}

interface PendingLogin { state?: string; verifier?: string; redirectUri?: string; createdAtMs?: number }

function parsePending(raw: string | null): PendingLogin | null {
  if (!raw) return null;
  try { return JSON.parse(raw) as PendingLogin; } catch { return null; }
}

function createSession(config: OidcLoginConfig, tokenEndpoint: string, body: Record<string, unknown>, nowMs: number): OidcSession {
  const accessToken = typeof body.access_token === "string" ? body.access_token : "";
  if (!accessToken || (typeof body.token_type === "string" && body.token_type.toLowerCase() !== "bearer")) {
    throw new OidcLoginError("OIDC_TOKEN_INVALID", "The identity provider returned an unusable token.");
  }
  const expiresIn = typeof body.expires_in === "number" && Number.isFinite(body.expires_in) && body.expires_in > 0
    ? body.expires_in : 60;
  const refreshToken = typeof body.refresh_token === "string" && body.refresh_token.trim().length > 0
    ? body.refresh_token : null;
  const state: OidcSessionState = {
    issuer: config.issuer,
    clientId: config.clientId,
    tokenEndpoint,
    accessToken,
    expiresInMs: expiresIn * 1000,
    expiresAtMs: nowMs + expiresIn * 1000,
    refreshToken,
    refreshPromise: null,
    discarded: false,
  };
  const session = Object.freeze({
    get accessToken() { return state.accessToken; },
    get expiresAtMs() { return state.expiresAtMs; },
  });
  sessionState.set(session, state);
  return session;
}

/** Validates state, exchanges the code with the stored verifier and returns the in-memory session. */
export async function completeLogin(config: OidcLoginConfig, search: string, deps: OidcLoginDeps): Promise<OidcSession> {
  const params = new URLSearchParams(search);
  const raw = deps.storage.getItem(STORAGE_KEY);
  deps.storage.removeItem(STORAGE_KEY);
  const pending = parsePending(raw);
  if (!pending || !pending.state || !pending.verifier || !pending.redirectUri || typeof pending.createdAtMs !== "number") {
    throw new OidcLoginError("OIDC_NO_PENDING_LOGIN", "No sign-in is in progress. Start again.");
  }
  if (deps.now() - pending.createdAtMs > MAX_PENDING_AGE_MS) throw new OidcLoginError("OIDC_LOGIN_EXPIRED", "The sign-in took too long. Start again.");
  if (params.get("state") !== pending.state) throw new OidcLoginError("OIDC_STATE_MISMATCH", "The sign-in response did not match this browser's request.");
  if (params.has("error")) throw new OidcLoginError("OIDC_LOGIN_REFUSED", "The identity provider refused the sign-in.");
  const code = params.get("code");
  if (!code) throw new OidcLoginError("OIDC_CODE_MISSING", "The sign-in response carried no authorization code.");
  if (pending.redirectUri !== config.redirectUri) throw new OidcLoginError("OIDC_REDIRECT_MISMATCH", "The sign-in began on a different page.");

  const discovery = await discover(config, deps);
  const response = await deps.fetch(discovery.tokenEndpoint, {
    method: "POST",
    credentials: "omit",
    redirect: "error",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
    body: new URLSearchParams({
      grant_type: "authorization_code",
      client_id: config.clientId,
      code,
      redirect_uri: config.redirectUri,
      code_verifier: pending.verifier,
    }).toString(),
  });
  if (!response.ok) throw new OidcLoginError("OIDC_TOKEN_EXCHANGE_FAILED", "The identity provider did not issue a token.");
  const body = await response.json() as Record<string, unknown>;
  return createSession(config, discovery.tokenEndpoint, body, deps.now());
}

/** Whether the provider issued a refresh token; this reveals no token material. */
export function canRefreshOidcSession(session: OidcSession): boolean {
  const state = sessionState.get(session);
  return !!state && !state.discarded && state.refreshToken !== null;
}

/** Discards all in-memory token material for a session, including a refresh request still in flight. */
export function discardOidcSession(session: OidcSession): void {
  const state = sessionState.get(session);
  if (!state) return;
  state.discarded = true;
  state.accessToken = "";
  state.expiresAtMs = 0;
  state.refreshToken = null;
  state.refreshPromise = null;
  sessionState.delete(session);
}

/** Renews a session in place. Concurrent callers share one provider exchange and receive the same session handle. */
export function refreshOidcSession(
  config: OidcLoginConfig,
  session: OidcSession,
  deps: Pick<OidcLoginDeps, "fetch" | "now">,
  signal?: AbortSignal,
): Promise<OidcSession> {
  const state = sessionState.get(session);
  if (!state || state.discarded) {
    return Promise.reject(new OidcLoginError("OIDC_SESSION_INACTIVE", "The signed-in identity is no longer active."));
  }
  if (state.issuer !== config.issuer || state.clientId !== config.clientId) {
    return Promise.reject(new OidcLoginError("OIDC_CONFIG_MISMATCH", "The signed-in identity belongs to a different OIDC client."));
  }
  if (state.refreshPromise) return state.refreshPromise;
  if (!state.refreshToken) {
    return Promise.reject(new OidcLoginError("OIDC_REFRESH_UNAVAILABLE", "The identity provider did not issue a refresh token."));
  }

  const operation = (async (): Promise<OidcSession> => {
    let response: Response;
    try {
      response = await deps.fetch(state.tokenEndpoint, {
        method: "POST",
        credentials: "omit",
        redirect: "error",
        headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
        body: new URLSearchParams({
          grant_type: "refresh_token",
          client_id: config.clientId,
          refresh_token: state.refreshToken!,
        }).toString(),
        ...(signal ? { signal } : {}),
      });
    } catch {
      if (signal?.aborted || state.discarded) {
        throw new OidcLoginError("OIDC_REFRESH_CANCELLED", "The sign-in renewal was cancelled.");
      }
      throw new OidcLoginError("OIDC_REFRESH_UNAVAILABLE", "The identity provider could not renew the sign-in.", true);
    }
    if (!response.ok) {
      const transient = response.status === 408 || response.status === 429 || response.status >= 500;
      throw new OidcLoginError("OIDC_REFRESH_REJECTED", "The identity provider did not renew the sign-in.", transient);
    }
    let body: Record<string, unknown>;
    try { body = await response.json() as Record<string, unknown>; }
    catch { throw new OidcLoginError("OIDC_REFRESH_INVALID", "The identity provider returned an unusable renewal response."); }
    const nextAccessToken = typeof body.access_token === "string" ? body.access_token : "";
    if (!nextAccessToken || (typeof body.token_type === "string" && body.token_type.toLowerCase() !== "bearer")) {
      throw new OidcLoginError("OIDC_REFRESH_INVALID", "The identity provider returned an unusable renewal response.");
    }
    if (body.refresh_token !== undefined
        && (typeof body.refresh_token !== "string" || body.refresh_token.trim().length === 0)) {
      throw new OidcLoginError("OIDC_REFRESH_INVALID", "The identity provider returned an unusable renewal response.");
    }
    if (signal?.aborted || state.discarded) {
      throw new OidcLoginError("OIDC_REFRESH_CANCELLED", "The sign-in renewal was cancelled.");
    }
    const expiresIn = typeof body.expires_in === "number" && Number.isFinite(body.expires_in) && body.expires_in > 0
      ? body.expires_in : 60;
    state.accessToken = nextAccessToken;
    state.expiresInMs = expiresIn * 1000;
    state.expiresAtMs = deps.now() + expiresIn * 1000;
    if (typeof body.refresh_token === "string") state.refreshToken = body.refresh_token;
    return session;
  })();
  state.refreshPromise = operation;
  void operation.then(
    () => { if (state.refreshPromise === operation) state.refreshPromise = null; },
    () => { if (state.refreshPromise === operation) state.refreshPromise = null; },
  );
  return operation;
}

export interface OidcSessionRenewalScheduler {
  setTimeout(callback: () => void, delayMs: number): ReturnType<typeof setTimeout>;
  clearTimeout(handle: ReturnType<typeof setTimeout>): void;
}

const DEFAULT_RENEWAL_SCHEDULER: OidcSessionRenewalScheduler = {
  setTimeout: (callback, delayMs) => globalThis.setTimeout(callback, delayMs),
  clearTimeout: (handle) => globalThis.clearTimeout(handle),
};

/** Renews one active browser session in place without replacing the session handle used by page clients. */
export class OidcSessionRenewal {
  private session: OidcSession | null = null;
  private expiryTimer: ReturnType<typeof setTimeout> | null = null;
  private refreshTimer: ReturnType<typeof setTimeout> | null = null;
  private controller: AbortController | null = null;
  private refreshing: Promise<OidcSession> | null = null;
  private retryAtMs: number | null = null;
  private onExpired: (() => void) | null = null;
  private generation = 0;
  private readonly onVisibilityChange = (): void => {
    if (typeof document === "undefined" || document.visibilityState !== "visible") return;
    void this.refreshIfNeeded().catch(() => undefined);
  };

  constructor(
    private readonly config: OidcLoginConfig,
    private readonly deps: Pick<OidcLoginDeps, "fetch" | "now">,
    private readonly scheduler: OidcSessionRenewalScheduler = DEFAULT_RENEWAL_SCHEDULER,
    private readonly refreshEarlyMs = 30_000,
    private readonly retryMs = 5_000,
  ) {}

  activate(session: OidcSession, onExpired: () => void): void {
    const previous = this.session;
    this.detachVisibilityListener();
    this.cancelScheduledWork();
    this.generation += 1;
    if (previous !== null && previous !== session) discardOidcSession(previous);
    const generation = ++this.generation;
    this.session = session;
    this.onExpired = onExpired;
    if (typeof document !== "undefined") document.addEventListener("visibilitychange", this.onVisibilityChange);
    this.scheduleExpiry(session, generation, onExpired);
    this.scheduleRefresh(session, generation, onExpired);
  }

  clear(): void {
    this.generation += 1;
    this.detachVisibilityListener();
    this.cancelScheduledWork();
    const session = this.session;
    this.session = null;
    this.onExpired = null;
    if (session !== null) discardOidcSession(session);
  }

  /** Starts renewal on resume or request preflight when the access token enters the safety window. */
  refreshIfNeeded(session?: OidcSession): Promise<OidcSession> {
    const active = this.session;
    const onExpired = this.onExpired;
    const generation = this.generation;
    if (!active || !onExpired || (session && session !== active)) {
      return Promise.reject(new OidcLoginError("OIDC_SESSION_INACTIVE", "The signed-in identity is no longer active."));
    }
    if (isOidcSessionExpired(active, this.deps.now())) {
      if (canRefreshOidcSession(active)) return this.performRefresh(active, generation, onExpired);
      this.expire(active, generation, onExpired);
      return Promise.reject(new OidcLoginError("OIDC_SESSION_EXPIRED", "The signed-in access token expired."));
    }
    if (this.refreshing) return this.refreshing;
    if (this.retryAtMs !== null) {
      if (this.deps.now() < this.retryAtMs) return Promise.resolve(active);
      this.retryAtMs = null;
    }
    if (!canRefreshOidcSession(active) || active.expiresAtMs - this.deps.now() > this.refreshWindowMs(active)) {
      return Promise.resolve(active);
    }
    return this.performRefresh(active, generation, onExpired);
  }

  private cancelScheduledWork(): void {
    if (this.expiryTimer !== null) this.scheduler.clearTimeout(this.expiryTimer);
    if (this.refreshTimer !== null) this.scheduler.clearTimeout(this.refreshTimer);
    this.expiryTimer = null;
    this.refreshTimer = null;
    this.controller?.abort();
    this.controller = null;
    this.refreshing = null;
    this.retryAtMs = null;
  }

  private detachVisibilityListener(): void {
    if (typeof document !== "undefined") document.removeEventListener("visibilitychange", this.onVisibilityChange);
  }

  private isCurrent(session: OidcSession, generation: number): boolean {
    return this.session === session && this.generation === generation;
  }

  private refreshWindowMs(session: OidcSession): number {
    // Keep the normal safety window for ordinary tokens, but scale it down for short-lived TEST/IdP tokens.
    // Otherwise a token shorter than the fixed early window is refreshed immediately after every response.
    const lifetimeMs = sessionState.get(session)?.expiresInMs ?? this.refreshEarlyMs * 2;
    return Math.min(this.refreshEarlyMs, lifetimeMs / 2);
  }

  private scheduleExpiry(session: OidcSession, generation: number, onExpired: () => void): void {
    if (this.expiryTimer !== null) this.scheduler.clearTimeout(this.expiryTimer);
    this.expiryTimer = this.scheduler.setTimeout(() => {
      this.expiryTimer = null;
      if (!this.isCurrent(session, generation)) return;
      if (isOidcSessionExpired(session, this.deps.now()) && !canRefreshOidcSession(session)) {
        this.expire(session, generation, onExpired);
      } else if (isOidcSessionExpired(session, this.deps.now())) {
        void this.performRefresh(session, generation, onExpired).catch(() => undefined);
      } else {
        this.scheduleExpiry(session, generation, onExpired);
      }
    }, Math.min(Math.max(0, session.expiresAtMs - this.deps.now()), 2_147_483_647));
  }

  private scheduleRefresh(session: OidcSession, generation: number, onExpired: () => void, retry = false): void {
    if (this.refreshTimer !== null) this.scheduler.clearTimeout(this.refreshTimer);
    this.refreshTimer = null;
    if (!this.isCurrent(session, generation) || !canRefreshOidcSession(session)) return;
    const remaining = session.expiresAtMs - this.deps.now();
    if (remaining <= 0) {
      void this.performRefresh(session, generation, onExpired).catch(() => undefined);
      return;
    }
    const delayMs = retry ? Math.min(this.retryMs, remaining)
      : Math.max(0, remaining - this.refreshWindowMs(session));
    this.refreshTimer = this.scheduler.setTimeout(() => {
      this.refreshTimer = null;
      if (!this.isCurrent(session, generation)) return;
      if (isOidcSessionExpired(session, this.deps.now()) && !canRefreshOidcSession(session)) {
        this.expire(session, generation, onExpired);
        return;
      }
      void this.performRefresh(session, generation, onExpired).catch(() => undefined);
    }, Math.min(delayMs, 2_147_483_647));
  }

  private performRefresh(session: OidcSession, generation: number, onExpired: () => void): Promise<OidcSession> {
    if (this.refreshing) return this.refreshing;
    this.retryAtMs = null;
    if (this.refreshTimer !== null) this.scheduler.clearTimeout(this.refreshTimer);
    this.refreshTimer = null;
    const controller = new AbortController();
    this.controller = controller;
    const operation = refreshOidcSession(this.config, session, this.deps, controller.signal).then(() => {
      if (!this.isCurrent(session, generation)) return session;
      this.scheduleExpiry(session, generation, onExpired);
      this.scheduleRefresh(session, generation, onExpired);
      return session;
    }).catch((error: unknown) => {
      if (!this.isCurrent(session, generation) || controller.signal.aborted) return session;
      if (isOidcSessionExpired(session, this.deps.now())) {
        this.expire(session, generation, onExpired);
      } else if (error instanceof OidcLoginError && error.retryable) {
        this.retryAtMs = this.deps.now() + Math.min(this.retryMs, session.expiresAtMs - this.deps.now());
        this.scheduleRefresh(session, generation, onExpired, true);
      } else {
        this.expire(session, generation, onExpired);
      }
      throw error;
    });
    const tracked = operation.finally(() => {
      if (this.controller === controller) this.controller = null;
      if (this.refreshing === tracked) this.refreshing = null;
    });
    this.refreshing = tracked;
    return tracked;
  }

  private expire(session: OidcSession, generation: number, onExpired: () => void): void {
    if (!this.isCurrent(session, generation)) return;
    this.clear();
    onExpired();
  }
}

/** Browser dependencies backed by Web Crypto and sessionStorage. */
export function browserDeps(): OidcLoginDeps {
  return {
    fetch: (input, init) => globalThis.fetch(input, init),
    storage: window.sessionStorage,
    randomBytes: (length) => globalThis.crypto.getRandomValues(new Uint8Array(length)),
    sha256: async (value) => new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(value))),
    now: () => Date.now(),
  };
}
