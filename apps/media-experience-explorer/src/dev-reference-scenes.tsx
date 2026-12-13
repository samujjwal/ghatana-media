import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { configureDevOidcConnection } from "./dev-oidc-connection";
import type { OidcSession } from "./oidc-login";
import { ReferenceScenesPanel } from "./dev-reference-scenes-panel";
import { createReferenceScenesClient } from "./dev-reference-scenes-client";

const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const loginButton = byId<HTMLButtonElement>("oidc-login");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const status = byId<HTMLParagraphElement>("connection-status");
const root: Root = createRoot(byId<HTMLDivElement>("reference-scenes-root"));
let oidcSession: OidcSession | null = null;
let connection: AbortController | null = null;
const forget = (): void => { connection?.abort(); connection = null; root.render(null); };
const auth = configureDevOidcConnection({
  loginButton,
  status,
  onSession: async (session) => {
    oidcSession = session;
    const attempt = new AbortController();
    connection?.abort(); connection = attempt;
    const scopedFetch: typeof fetch = (input, init) => fetch(input, { ...init,
      signal: init?.signal ? AbortSignal.any([attempt.signal, init.signal]) : attempt.signal });
    disconnectButton.disabled = false;
    status.textContent = "Validating DEV_ONLY identity…";
  try {
    const response = await scopedFetch(`${origin}/dev/v1/context`, { headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` }, credentials: "omit", redirect: "error", cache: "no-store" });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY context.");
    if (connection !== attempt) return;
    status.textContent = "Connected to local DEV_ONLY host. Each lane is subject to the host's owner and artifact permissions.";
    const bearerToken = async (): Promise<string> => connection === attempt && oidcSession === session ? auth.accessTokenFor(session) : "";
    root.render(<ReferenceScenesPanel scenes={createReferenceScenesClient({ origin, bearerToken, fetch: scopedFetch })} readContent={createDevArtifactContentClient({ origin, bearerToken, fetch: scopedFetch })} />);
  } catch (error) {
    if (connection !== attempt) return;
    forget();
    oidcSession = null;
    disconnectButton.disabled = true;
    throw error;
  }
  },
  onExpired: () => { forget(); oidcSession = null; disconnectButton.disabled = true; status.textContent = "Signed-in access token expired. Sign in again."; },
});
disconnectButton.addEventListener("click", () => {
  auth.clear(); forget(); oidcSession = null; disconnectButton.disabled = true;
  status.textContent = "Disconnected. The in-memory OIDC session was cleared.";
  if (!loginButton.hidden) loginButton.focus();
});
window.addEventListener("beforeunload", () => { auth.clear(); forget(); });
