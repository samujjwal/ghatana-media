import {
  beginLogin,
  browserDeps,
  completeLogin,
  discardOidcSession,
  isCallback,
  isOidcSessionExpired,
  OidcLoginError,
  OidcSessionRenewal,
  readOidcConfig,
  type OidcLoginConfig,
  type OidcSession,
} from "./oidc-login";

/** Config-backed PKCE session for local DEV pages; access and refresh tokens remain memory-only. */
export interface DevOidcConnection {
  readonly configured: boolean;
  accessTokenFor(session: OidcSession): Promise<string>;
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
  const renewal = config ? new OidcSessionRenewal(config, browserDeps()) : null;

  let activeSession: OidcSession | null = null;
  let generation = 0;

  const clear = (): void => {
    generation += 1;
    if (activeSession !== null) discardOidcSession(activeSession);
    activeSession = null;
    renewal?.clear();
  };

  const expire = (session: OidcSession, expectedGeneration: number): void => {
    if (activeSession !== session || generation !== expectedGeneration) return;
    clear();
    loginButton.disabled = false;
    onExpired();
  };

  const accessTokenFor = async (session: OidcSession): Promise<string> => {
    if (activeSession !== session) throw new Error("The signed-in identity is no longer active.");
    await renewal?.refreshIfNeeded(session);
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
      const callbackGeneration = generation;
      let completionGeneration = callbackGeneration;
      completeLogin(config, search, browserDeps()).then(async (session) => {
        if (generation !== callbackGeneration) {
          discardOidcSession(session);
          return;
        }
        if (!session.accessToken || isOidcSessionExpired(session)) throw new OidcLoginError("OIDC_SESSION_EXPIRED", "The sign-in expired before the host could be connected. Sign in again.");
        activeSession = session;
        const expectedGeneration = ++generation;
        completionGeneration = expectedGeneration;
        renewal?.activate(session, () => expire(session, expectedGeneration));
        await onSession(session);
      }).catch((error) => {
        if (generation !== completionGeneration) return;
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
