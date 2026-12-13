import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { DevGroundedAnswerPanel } from "@audio-video/ui/screens";
import { createDevGroundedAnswerClient } from "./dev-grounded-answer-client";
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
const root: Root = createRoot(byId<HTMLDivElement>("grounded-root"));
let oidcSession: OidcSession | null = null;
let connection: AbortController | null = null;

const forget = (): void => {
  auth.clear();
  connection?.abort();
  connection = null;
  oidcSession = null;
  root.render(null);
  loginButton.hidden = !auth.configured;
  loginButton.disabled = false;
  disconnectButton.disabled = true;
};

async function connectWithSession(session: OidcSession): Promise<void> {
  connection?.abort();
  root.render(null);
  const attempt = new AbortController();
  connection = attempt;
  oidcSession = session;
  loginButton.disabled = true;
  disconnectButton.disabled = false;
  const scopedFetch: typeof fetch = (input, options) => fetch(input, { ...options, signal: attempt.signal });
  status.textContent = "Validating signed-in DEV_ONLY identity…";
  try {
    const response = await scopedFetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` },
      credentials: "omit", redirect: "error", cache: "no-store",
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403
      ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    if (connection !== attempt || attempt.signal.aborted) return;
    await auth.accessTokenFor(session);
    status.textContent = "Connected to local DEV_ONLY host. Grounded answers are subject to the host's owner, artifact and rights permissions.";
    root.render(<DevGroundedAnswerPanel answers={createDevGroundedAnswerClient({
      origin,
      bearerToken: () => connection === attempt && oidcSession === session ? auth.accessTokenFor(session) : "",
      fetch: scopedFetch,
    })} />);
  } catch (error) {
    if (connection !== attempt) return;
    forget();
    status.textContent = error instanceof Error ? error.message : "Unable to connect to the configured DEV_ONLY host.";
  }
}

const auth = configureDevOidcConnection({
  loginButton,
  status,
  onSession: connectWithSession,
  onExpired: () => {
    forget();
    status.textContent = "Signed-in access token expired. Sign in again.";
  },
});

disconnectButton.addEventListener("click", () => {
  forget();
  status.textContent = "Disconnected. The in-memory OIDC session was cleared.";
  if (!loginButton.hidden) loginButton.focus();
});
window.addEventListener("beforeunload", forget);
