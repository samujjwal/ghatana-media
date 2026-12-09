import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { DevAudioHostError, DevAudioRestorationPanel } from "@audio-video/ui/screens";
import { OidcLoginError, beginLogin, browserDeps, completeLogin, isCallback, isOidcSessionExpired, readOidcConfig, type OidcSession } from "./oidc-login";
import { createDevAudioRestorationClient } from "./dev-audio-restoration-client";

const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const oidcButton = byId<HTMLButtonElement>("oidc-login");
const oidcHelp = byId<HTMLParagraphElement>("oidc-help");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const status = byId<HTMLParagraphElement>("connection-status");
const root: Root = createRoot(byId<HTMLDivElement>("audio-root"));
interface HostContext { tenantId: string; principalId: string; }

let connection: AbortController | null = null;
let oidcSession: OidcSession | null = null;
let hostContext: HostContext | null = null;
let panelMounted = false;
let sessionExpiryTimer: number | null = null;
let sessionGeneration = 0;
const MAX_TIMEOUT_MS = 2_147_483_647;
const lockedAudio = createDevAudioRestorationClient({
  origin,
  bearerToken: () => { throw new DevAudioHostError("NOT_CONNECTED", 401, "Sign in to the DEV_ONLY host before making audio requests."); },
});

const renderPanel = (audio: ReturnType<typeof createDevAudioRestorationClient>, locked: boolean): void => {
  panelMounted = true;
  root.render(<DevAudioRestorationPanel audio={audio} locked={locked} />);
};

const clearSessionExpiry = (): void => {
  sessionGeneration += 1;
  if (sessionExpiryTimer !== null) window.clearTimeout(sessionExpiryTimer);
  sessionExpiryTimer = null;
};

const forget = (): void => {
  clearSessionExpiry();
  connection?.abort();
  connection = null;
  oidcSession = null;
  hostContext = null;
  if (panelMounted) renderPanel(lockedAudio, true);
  oidcButton.disabled = !oidcConfig;
  disconnectButton.disabled = true;
};

const expireSession = (expectedSession: OidcSession, expectedGeneration: number): void => {
  if (oidcSession !== expectedSession || sessionGeneration !== expectedGeneration) return;
  forget();
  status.textContent = "Signed-in access token expired. Sign in again.";
};

const accessTokenFor = (expectedSession: OidcSession, attempt: AbortController, generation: number): string => {
  if (connection !== attempt || oidcSession !== expectedSession || sessionGeneration !== generation) {
    throw new DevAudioHostError("NOT_CONNECTED", 0, "The signed-in identity is no longer active.");
  }
  if (isOidcSessionExpired(expectedSession)) {
    expireSession(expectedSession, generation);
    throw new DevAudioHostError("OIDC_SESSION_EXPIRED", 401, "The signed-in access token expired; sign in again.");
  }
  return expectedSession.accessToken;
};

const scheduleSessionExpiry = (expectedSession: OidcSession, attempt: AbortController, generation: number): void => {
  if (sessionExpiryTimer !== null) window.clearTimeout(sessionExpiryTimer);
  sessionExpiryTimer = window.setTimeout(() => {
    sessionExpiryTimer = null;
    if (sessionGeneration !== generation || oidcSession !== expectedSession || connection !== attempt) return;
    if (isOidcSessionExpired(expectedSession)) expireSession(expectedSession, generation);
    else scheduleSessionExpiry(expectedSession, attempt, generation);
  }, Math.min(Math.max(0, expectedSession.expiresAtMs - Date.now()), MAX_TIMEOUT_MS));
};

async function connectWithSession(session: OidcSession): Promise<void> {
  forget();
  if (!session.accessToken || isOidcSessionExpired(session)) {
    status.textContent = "The sign-in expired before the host could be connected. Sign in again.";
    return;
  }
  const attempt = new AbortController();
  connection = attempt;
  oidcSession = session;
  const generation = sessionGeneration;
  scheduleSessionExpiry(session, attempt, generation);
  oidcButton.disabled = true;
  disconnectButton.disabled = false;
  status.textContent = "Validating signed-in DEV_ONLY identity…";
  try {
    const accessToken = accessTokenFor(session, attempt, generation);
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${accessToken}` }, credentials: "omit", redirect: "error", cache: "no-store",
      signal: attempt.signal,
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403
      ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const value: unknown = await response.json();
    if (!value || typeof value !== "object"
      || (value as { scope?: unknown }).scope !== "DEV_ONLY"
      || typeof (value as { tenantId?: unknown }).tenantId !== "string"
      || !(value as { tenantId: string }).tenantId.trim()
      || typeof (value as { principalId?: unknown }).principalId !== "string"
      || !(value as { principalId: string }).principalId.trim()) {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    attempt.signal.throwIfAborted();
    accessTokenFor(session, attempt, generation);
    hostContext = {
      tenantId: (value as { tenantId: string }).tenantId,
      principalId: (value as { principalId: string }).principalId,
    };
    const scopedFetch: typeof fetch = (input, options = {}) => {
      const headers = new Headers(options.headers);
      headers.set("X-Tenant-Id", hostContext!.tenantId);
      headers.set("X-Principal-Id", hostContext!.principalId);
      return fetch(input, {
        ...options,
        headers,
        credentials: "omit",
        redirect: "error",
        cache: "no-store",
        signal: attempt.signal,
      });
    };
    status.textContent = `Connected to local DEV_ONLY host as ${hostContext.principalId}. Restoration and comparison remain subject to host authorization.`;
    renderPanel(createDevAudioRestorationClient({
      origin,
      bearerToken: () => accessTokenFor(session, attempt, generation),
      fetch: scopedFetch,
    }), false);
  } catch (error) {
    if (attempt.signal.aborted) return;
    forget();
    status.textContent = error instanceof Error ? error.message : "Unable to connect.";
  }
}

const oidcConfig = (() => {
  try { return readOidcConfig(import.meta.env, window.location); }
  catch (error) {
    status.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in is not configured safely.";
    return null;
  }
})();

if (oidcConfig) {
  oidcButton.hidden = false;
  oidcHelp.hidden = false;
  oidcButton.addEventListener("click", async () => {
    oidcButton.disabled = true;
    status.textContent = "Redirecting to the identity provider…";
    try { window.location.assign(await beginLogin(oidcConfig, browserDeps())); }
    catch (error) {
      oidcButton.disabled = false;
      status.textContent = error instanceof OidcLoginError ? error.message : "Unable to start OIDC sign-in.";
    }
  });
  if (isCallback(window.location.search)) {
    const search = window.location.search;
    window.history.replaceState(null, "", window.location.pathname);
    completeLogin(oidcConfig, search, browserDeps())
      .then(connectWithSession)
      .catch((error) => {
        status.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in could not be completed.";
        oidcButton.disabled = false;
      });
  }
} else {
  if (isCallback(window.location.search)) window.history.replaceState(null, "", window.location.pathname);
  if (status.textContent === "Not connected.") status.textContent = "OIDC sign-in is not configured for this page.";
}

disconnectButton.addEventListener("click", () => {
  forget();
  status.textContent = "Disconnected. In-memory identity cleared.";
});
window.addEventListener("beforeunload", forget);
