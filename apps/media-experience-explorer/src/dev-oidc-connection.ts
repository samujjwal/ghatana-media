import {
  beginLogin,
  browserDeps,
  completeLogin,
  isCallback,
  isOidcSessionExpired,
  OidcLoginError,
  readOidcConfig,
  type OidcLoginConfig,
  type OidcSession,
} from "./oidc-login";

const MAX_TIMEOUT_MS = 2_147_483_647;

/** Config-backed PKCE session for local DEV pages; access tokens remain memory-only. */
export interface DevOidcConnection {
  readonly configured: boolean;
  accessTokenFor(session: OidcSession): string;
  clear(): void;
}

export function configureDevOidcConnection(options: {
  readonly loginButton: HTMLButtonElement;
  readonly status: HTMLElement;
  readonly onSession: (session: OidcSession) => Promise<void> | void;
  readonly onExpired: () => void;
}): DevOidcConnection {
  const { loginButton, status, onSession, onExpired } = options;
  let config: OidcLoginConfig | null = null;
  try { config = readOidcConfig(import.meta.env, window.location); }
  catch (error) {
    status.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in is not configured safely.";
  }

  let activeSession: OidcSession | null = null;
  let expiryTimer: number | null = null;
  let generation = 0;

  const clear = (): void => {
    generation += 1;
    activeSession = null;
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = null;
  };

  const expire = (session: OidcSession, expectedGeneration: number): void => {
    if (activeSession !== session || generation !== expectedGeneration) return;
    clear();
    loginButton.disabled = false;
    onExpired();
  };

  const scheduleExpiry = (session: OidcSession, expectedGeneration: number): void => {
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = window.setTimeout(() => {
      expiryTimer = null;
      if (activeSession !== session || generation !== expectedGeneration) return;
      if (isOidcSessionExpired(session)) expire(session, expectedGeneration);
      else scheduleExpiry(session, expectedGeneration);
    }, Math.min(Math.max(0, session.expiresAtMs - Date.now()), MAX_TIMEOUT_MS));
  };

  const accessTokenFor = (session: OidcSession): string => {
    if (activeSession !== session) throw new Error("The signed-in identity is no longer active.");
    if (isOidcSessionExpired(session)) {
      const expectedGeneration = generation;
      expire(session, expectedGeneration);
      throw new Error("The signed-in access token expired. Sign in again.");
    }
    return session.accessToken;
  };

  loginButton.hidden = config === null;
  if (config) {
    loginButton.addEventListener("click", async () => {
      loginButton.disabled = true;
      status.textContent = "Opening the configured identity provider…";
      try { window.location.assign(await beginLogin(config!, browserDeps())); }
      catch (error) {
        loginButton.disabled = false;
        status.textContent = error instanceof OidcLoginError ? error.message : "Unable to start OIDC sign-in.";
      }
    });
    if (isCallback(window.location.search)) {
      const search = window.location.search;
      window.history.replaceState(null, "", window.location.pathname);
      completeLogin(config, search, browserDeps()).then(async (session) => {
        if (!session.accessToken || isOidcSessionExpired(session)) throw new OidcLoginError("OIDC_SESSION_EXPIRED", "The sign-in expired before the host could be connected. Sign in again.");
        activeSession = session;
        const expectedGeneration = ++generation;
        scheduleExpiry(session, expectedGeneration);
        await onSession(session);
      }).catch((error) => {
        clear();
        loginButton.disabled = false;
        status.textContent = error instanceof OidcLoginError ? error.message
          : error instanceof Error ? error.message : "OIDC sign-in could not be completed.";
      });
    }
  } else if (isCallback(window.location.search)) {
    window.history.replaceState(null, "", window.location.pathname);
  }
  if (config === null && status.textContent === "Not connected.") {
    status.textContent = "OIDC sign-in is not configured for this local page.";
  }

  return { configured: config !== null, accessTokenFor, clear };
}
