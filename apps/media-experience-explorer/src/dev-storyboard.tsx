import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { createStoryboardClient } from "./dev-storyboard-client";
import { StoryboardPanel } from "./dev-storyboard-panel";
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
const root: Root = createRoot(byId<HTMLDivElement>("storyboard-root"));
let oidcSession: OidcSession | null = null;

const forget = (): void => {
  auth.clear();
  oidcSession = null;
  root.render(null);
  loginButton.hidden = !auth.configured;
  loginButton.disabled = false;
  disconnectButton.disabled = true;
};

async function connectWithSession(session: OidcSession): Promise<void> {
  oidcSession = session;
  loginButton.disabled = true;
  disconnectButton.disabled = false;
  status.textContent = "Validating signed-in DEV_ONLY identity…";
  try {
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` },
      credentials: "omit", redirect: "error", cache: "no-store",
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY context.");
    if (oidcSession !== session) return;
    await auth.accessTokenFor(session);
    status.textContent = "Connected to local DEV_ONLY host. Each lane is subject to current owner and artifact permissions.";
    const options = { origin, bearerToken: () => oidcSession === session ? auth.accessTokenFor(session) : "" };
    root.render(<StoryboardPanel port={createStoryboardClient(options)} readContent={createDevArtifactContentClient(options)} />);
  } catch (error) {
    if (oidcSession !== session) return;
    forget();
    status.textContent = error instanceof Error ? error.message : "Unable to connect.";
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
