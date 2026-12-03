import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { DevProviderStatusPanel } from "@audio-video/ui/screens";
import { createDevProviderCatalogClient } from "./dev-provider-status-client";

const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const tokenInput = byId<HTMLInputElement>("dev-token");
const connectButton = byId<HTMLFormElement>("connect-form").querySelector<HTMLButtonElement>("button[type=submit]")!;
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const status = byId<HTMLParagraphElement>("connection-status");
const root: Root = createRoot(byId<HTMLDivElement>("provider-root"));
let connection: AbortController | null = null;

const forget = (): void => { connection?.abort(); connection = null; root.render(null); };
byId<HTMLFormElement>("connect-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const raw = tokenInput.value.trim();
  if (!raw) return;
  const attempt = new AbortController();
  connection?.abort();
  connection = attempt;
  tokenInput.value = "";
  tokenInput.disabled = true;
  connectButton.disabled = true;
  disconnectButton.disabled = false;
  status.textContent = "Validating DEV_ONLY identity…";
  try {
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${raw}` }, signal: attempt.signal,
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY context.");
    if (connection !== attempt) return;
    status.textContent = "Connected to local DEV_ONLY host. Provider readiness is read-only and observed live.";
    root.render(<DevProviderStatusPanel catalog={createDevProviderCatalogClient({
      origin, bearerToken: () => connection === attempt ? raw : "", connectionSignal: attempt.signal,
    })} />);
  } catch (error) {
    if (connection !== attempt) return;
    forget();
    status.textContent = error instanceof Error ? error.message : "Unable to connect.";
    tokenInput.disabled = false; connectButton.disabled = false; disconnectButton.disabled = true;
  }
});
disconnectButton.addEventListener("click", () => {
  forget();
  tokenInput.disabled = false; connectButton.disabled = false; disconnectButton.disabled = true;
  status.textContent = "Disconnected. In-memory token cleared.";
});
window.addEventListener("beforeunload", forget);
