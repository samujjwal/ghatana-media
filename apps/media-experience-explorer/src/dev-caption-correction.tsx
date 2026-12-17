import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { CaptionCorrectionEditor, DevReviewSection, DevVerifiedContent, type DevCaptionVersion, type DevReviewSubjectChoice } from "@audio-video/ui/screens";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { createDevCaptionClient } from "./dev-caption-client";
import { createDevTranscriptionStreamClient } from "./dev-transcription-stream-client";
import { DevTranscriptionStream } from "./dev-transcription-stream";
import { createDevProjectOutputsClient } from "./dev-project-outputs-client";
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
const root: Root = createRoot(byId<HTMLDivElement>("caption-root"));
let oidcSession: OidcSession | null = null;
let connection: AbortController | null = null;

/** Editor plus the existing DEV_ONLY review section bound to the exact caption version being edited. */
function CaptionWorkspace(props: { readonly principalId: string; readonly session: OidcSession; readonly attempt: AbortController; readonly fetcher: typeof fetch }): React.ReactElement {
  const bearerToken = React.useCallback(() => connection === props.attempt && oidcSession === props.session
    ? auth.accessTokenFor(props.session) : "", [props.attempt, props.session]);
  const captions = React.useMemo(() => createDevCaptionClient({ origin, bearerToken, fetch: props.fetcher }), [bearerToken, props.fetcher]);
  const outputs = React.useMemo(() => createDevProjectOutputsClient({ origin, bearerToken, principalId: props.principalId, fetch: props.fetcher }), [bearerToken, props.fetcher, props.principalId]);
  const contentReader = React.useMemo(() => ({ readArtifactContent: createDevArtifactContentClient({ origin, bearerToken, fetch: props.fetcher }) }), [bearerToken, props.fetcher]);
  const streamClient = React.useMemo(() => createDevTranscriptionStreamClient({ origin, bearerToken, fetch: props.fetcher }), [bearerToken, props.fetcher]);
  const [initialCaptionId, setInitialCaptionId] = React.useState<string | undefined>();
  const [caption, setCaption] = React.useState<DevCaptionVersion | null>(null);
  const choices: readonly DevReviewSubjectChoice[] = caption ? [{
    id: "render",
    label: <>Caption version {caption.captionId}</>,
    subject: { kind: "ARTIFACT_VERSION", artifactId: caption.captionId, artifactVersionId: caption.artifactVersionId },
    wantedReference: `artifact_version:${caption.captionId}@${caption.artifactVersionId}`,
  }] : [];
  const newRequestId = React.useCallback(() => `ui-${crypto.randomUUID()}`, []);
  return <>
    <DevTranscriptionStream client={streamClient} onCaptionReady={(id) => { setCaption(null); setInitialCaptionId(id); }} />
    <CaptionCorrectionEditor key={initialCaptionId ?? "manual"} initialCaptionId={initialCaptionId} captions={captions} onCaptionChange={setCaption} />
    {caption?.sourceAudio && <DevVerifiedContent
      key={`source:${caption.captionId}@${caption.artifactVersionId}:${caption.sourceAudio.sha256}`}
      reader={contentReader} artifact={caption.sourceAudio} kind="wav" displayName="Source audio" />}
    {caption && !caption.sourceAudio && <p role="note">The caption has no complete source-audio reference for verified playback.</p>}
    {caption && <DevVerifiedContent key={`${caption.captionId}@${caption.artifactVersionId}:${caption.sha256}`}
      reader={contentReader} artifact={{ ...caption, artifactId: caption.captionId }} kind="vtt" maxBytes={1024 * 1024} />}
    <section aria-labelledby="caption-review-title" className="caption-review">
      <h2 id="caption-review-title">Review a caption version</h2>
      <p>Owners open a case on the exact version above and assign a different DEV_ONLY principal as reviewer; an assigned reviewer opens the case by id and decides. No decision is an approval.</p>
      <DevReviewSection key={props.principalId} outputs={outputs} locked={false} newRequestId={newRequestId}
        projectId={null} headKey={caption ? `${caption.captionId}@${caption.artifactVersionId}` : null} subjectChoices={choices} />
    </section>
  </>;
}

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
  const scopedFetch: typeof fetch = (input, options) => fetch(input, { ...options, signal: options?.signal ? AbortSignal.any([attempt.signal, options.signal]) : attempt.signal });
  status.textContent = "Validating signed-in DEV_ONLY identity…";
  try {
    const response = await scopedFetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` },
      credentials: "omit", redirect: "error", cache: "no-store",
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403
      ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context = await response.json() as { scope?: unknown; principalId?: unknown };
    if (!context || typeof context !== "object" || context.scope !== "DEV_ONLY" || typeof context.principalId !== "string") {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    if (connection !== attempt || attempt.signal.aborted) return;
    await auth.accessTokenFor(session);
    status.textContent = "Connected to local DEV_ONLY host. Each lane is subject to the host's owner and artifact permissions.";
    root.render(<CaptionWorkspace principalId={context.principalId} session={session} attempt={attempt} fetcher={scopedFetch} />);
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
