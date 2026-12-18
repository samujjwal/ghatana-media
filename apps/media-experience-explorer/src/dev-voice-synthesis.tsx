import React from "react";
import { createRoot, type Root } from "react-dom/client";
// The page links the structural CSS externally. The package barrel would inject it again under strict CSP.
import { VoiceProductionWorkflow } from "@ghatana/ai-voice-ui-react/voice-production-workflow";
import { DevMasterPanel, VoiceSynthesisPanel } from "@audio-video/ui/screens";
import { createDevMasterClient } from "./dev-master-client";
import { createDevProjectOutputsClient } from "./dev-project-outputs-client";
import { createDevVoiceSynthesisClient } from "./dev-voice-synthesis-client";
import { DevVerifiedVoicePlayer } from "./dev-verified-voice-player";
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
const root: Root = createRoot(byId<HTMLDivElement>("voice-root"));
const workflowElement = byId<HTMLDivElement>("voice-workflow-root");
workflowElement.tabIndex = -1;
const workflowRoot: Root = createRoot(workflowElement);
const mixerRoot: Root = createRoot(byId<HTMLDivElement>("voice-mixer-root"));
const sourceForm = byId<HTMLFormElement>("voice-source-form");
const sourceArtifactField = byId<HTMLInputElement>("voice-source-artifact-id");
const sourceVersionField = byId<HTMLInputElement>("voice-source-version-id");
const sourceInspectButton = byId<HTMLButtonElement>("voice-source-inspect");
let oidcSession: OidcSession | null = null;
let connection: AbortController | null = null;
let hostContext: { readonly tenantId: string; readonly principalId: string } | null = null;
let rightsClient: ReturnType<typeof createDevProjectOutputsClient> | null = null;

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

const forget = (): void => {
  auth.clear();
  connection?.abort();
  connection = null;
  oidcSession = null;
  hostContext = null;
  rightsClient = null;
  root.render(null);
  workflowRoot.render(null);
  mixerRoot.render(null);
  sourceForm.reset();
  sourceInspectButton.disabled = true;
  loginButton.hidden = !auth.configured;
  loginButton.disabled = false;
  disconnectButton.disabled = true;
};

async function connectWithSession(session: OidcSession): Promise<void> {
  connection?.abort();
  hostContext = null;
  rightsClient = null;
  sourceInspectButton.disabled = true;
  root.render(null);
  workflowRoot.render(null);
  mixerRoot.render(null);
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
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY"
      || typeof (context as { tenantId?: unknown }).tenantId !== "string"
      || !(context as { tenantId: string }).tenantId.trim()
      || typeof (context as { principalId?: unknown }).principalId !== "string"
      || !(context as { principalId: string }).principalId.trim()) {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    if (connection !== attempt || attempt.signal.aborted) return;
    await auth.accessTokenFor(session);
    if (connection !== attempt || attempt.signal.aborted || oidcSession !== session) return;
    hostContext = {
      tenantId: (context as { tenantId: string }).tenantId.trim(),
      principalId: (context as { principalId: string }).principalId.trim(),
    };
    rightsClient = createDevProjectOutputsClient({
      origin,
      bearerToken: () => connection === attempt && oidcSession === session ? auth.accessTokenFor(session) : "",
      principalId: hostContext.principalId,
      fetch: scopedFetch,
    });
    sourceInspectButton.disabled = false;
    status.textContent = "Connected to local DEV_ONLY host. Each lane is subject to the host's owner and artifact permissions.";
    const bearerToken = () => connection === attempt && oidcSession === session ? auth.accessTokenFor(session) : "";
    const masters = createDevMasterClient({ origin, bearerToken, fetch: scopedFetch });
    root.render(<VoiceSynthesisPanel voice={createDevVoiceSynthesisClient({ origin, bearerToken, fetch: scopedFetch })}
      onInspectSourceRights={(artifact) => {
        if (connection !== attempt || attempt.signal.aborted || oidcSession !== session) return;
        sourceArtifactField.value = artifact.artifactId;
        sourceVersionField.value = artifact.artifactVersionId;
        inspectSourceRights(artifact.artifactId, artifact.artifactVersionId);
        workflowElement.focus();
      }}
      renderWavPlayer={(url, artifact) => <DevVerifiedVoicePlayer key={artifact.artifactVersionId} url={url} artifact={artifact} />}
      onOpenInMixer={(artifact) => {
        if (connection !== attempt || attempt.signal.aborted || oidcSession !== session) return;
        mixerRoot.render(<>
          <p><button type="button" onClick={() => mixerRoot.render(null)}>Close mixer</button></p>
          <DevMasterPanel key={JSON.stringify([artifact.artifactId, artifact.artifactVersionId, artifact.sha256])}
            masters={masters} initialSource={artifact} />
        </>);
      }} />);
    workflowRoot.render(<p role="status">Enter a registered exact source version above to inspect its DEV_ONLY rights statements.</p>);
  } catch (error) {
    if (connection !== attempt) return;
    forget();
    status.textContent = error instanceof Error ? error.message : "Unable to connect to the configured DEV_ONLY host.";
  }
}

// Never leave declaration or revocation controls for a previously inspected source beside edited IDs.
sourceForm.addEventListener("input", () => {
  if (hostContext) workflowRoot.render(<p role="status">Inspect the selected artifact and version to see its rights statements.</p>);
});

function inspectSourceRights(artifactId: string, versionId: string): void {
  if (!hostContext || !rightsClient || !OPAQUE_ID.test(artifactId) || !OPAQUE_ID.test(versionId)) {
    workflowRoot.render(<p role="alert">Enter a valid artifact ID and version ID after connecting to the host.</p>);
    return;
  }
  workflowRoot.render(<VoiceProductionWorkflow
    key={JSON.stringify([hostContext.tenantId, artifactId, versionId])}
    projectName="Voice source rights"
    currentStep="capture"
    source={{
      artifactId,
      fileName: `${artifactId}@${versionId}`,
      artifactVersionRef: { tenantId: hostContext.tenantId, artifactId, versionId },
    }}
    sourceRightsPort={rightsClient}
    consent={{ rightsAttested: false }}
    capabilities={{ capture: "ACTIVE" }}
  />);
}

sourceForm.addEventListener("submit", (event) => {
  event.preventDefault();
  inspectSourceRights(sourceArtifactField.value.trim(), sourceVersionField.value.trim());
});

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
