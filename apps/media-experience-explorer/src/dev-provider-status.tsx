import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { DevProviderStatusPanel } from "@audio-video/ui/screens";
import { createDevProviderCatalogClient } from "./dev-provider-status-client";
import { configureDevOidcConnection } from "./dev-oidc-connection";
import type { OidcSession } from "./oidc-login";

const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const loginButton = byId<HTMLButtonElement>("oidc-login");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const status = byId<HTMLParagraphElement>("connection-status");
const root: Root = createRoot(byId<HTMLDivElement>("provider-root"));
let connection: AbortController | null = null;
let oidcSession: OidcSession | null = null;

const forget = (): void => { connection?.abort(); connection = null; root.render(null); };
const auth = configureDevOidcConnection({
  loginButton,
  status,
  onSession: async (session) => {
    oidcSession = session;
  const attempt = new AbortController();
  connection?.abort();
  connection = attempt;
  disconnectButton.disabled = false;
  status.textContent = "Validating DEV_ONLY identity…";
  try {
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` },
      credentials: "omit", redirect: "error", cache: "no-store", signal: attempt.signal,
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY context.");
    if (connection !== attempt) return;
    status.textContent = "Connected to local DEV_ONLY host. Provider readiness is read-only and observed live.";
    root.render(<DevProviderStatusPanel catalog={createDevProviderCatalogClient({
      origin, bearerToken: () => connection === attempt && oidcSession === session ? auth.accessTokenFor(session) : "", connectionSignal: attempt.signal,
    })} />);
  } catch (error) {
    if (connection !== attempt) return;
    forget();
    oidcSession = null;
    disconnectButton.disabled = true;
    throw error;
  }
  },
  onExpired: () => {
    forget();
    oidcSession = null;
    disconnectButton.disabled = true;
    status.textContent = "Signed-in access token expired. Sign in again.";
  },
});
disconnectButton.addEventListener("click", () => {
  auth.clear();
  forget();
  oidcSession = null;
  disconnectButton.disabled = true;
  status.textContent = "Disconnected. The in-memory OIDC session was cleared.";
  if (!loginButton.hidden) loginButton.focus();
});
window.addEventListener("beforeunload", () => { auth.clear(); forget(); });
