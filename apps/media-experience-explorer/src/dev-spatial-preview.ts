import { readVerifiedContent } from "@audio-video/ui/screens";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { readSpatialExport, type SpatialExport } from "./dev-spatial-export";
import { createSpatialViewport } from "./dev-spatial-viewport";
import { configureDevOidcConnection } from "./dev-oidc-connection";
import type { OidcSession } from "./oidc-login";

const field = <T extends HTMLElement>(id: string): T => document.getElementById(id) as T;
const form = field<HTMLFormElement>("spatial-open");
const loginButton = field<HTMLButtonElement>("oidc-login");
const disconnectButton = field<HTMLButtonElement>("disconnect");
const exportId = field<HTMLInputElement>("spatial-export-id");
const status = field("spatial-status");
const preview = field("spatial-preview");
const canvas = field<HTMLCanvasElement>("spatial-canvas");
const video = field<HTMLVideoElement>("spatial-video");
const yaw = field<HTMLInputElement>("spatial-yaw");
const pitch = field<HTMLInputElement>("spatial-pitch");
const time = field<HTMLInputElement>("spatial-time");
const play = field<HTMLButtonElement>("spatial-play");
const open = form.querySelector("button")!;
let opening: AbortController | undefined;
let oidcSession: OidcSession | null = null;
let url: string | undefined;
let output: SpatialExport | undefined;
let animation: number | undefined;
let viewport: ReturnType<typeof createSpatialViewport> | undefined;

function close(): void {
  opening?.abort();
  opening = undefined;
  open.disabled = false;
  if (animation !== undefined) window.cancelAnimationFrame(animation);
  animation = undefined;
  video.pause();
  video.removeAttribute("src");
  video.load();
  if (url) URL.revokeObjectURL(url);
  url = undefined;
  output = undefined;
  for (const id of ["spatial-source", "spatial-source-digest", "spatial-frame-count", "spatial-pts", "spatial-time-bases"]) {
    field(id).textContent = "";
  }
  preview.hidden = true;
  canvas.removeAttribute("data-preview-ready");
  play.textContent = "Play";
}

const draw = (): void => {
  animation = undefined;
  if (!output || !viewport || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) return;
  if (output.width !== video.videoWidth || output.height !== video.videoHeight) {
    close();
    status.textContent = "Decoded dimensions disagree with the verified projection. Preview unavailable.";
    return;
  }
  try { viewport.draw(video, yaw.valueAsNumber, pitch.valueAsNumber); }
  catch {
    close();
    status.textContent = "The browser could not display the verified video texture.";
    return;
  }
  canvas.dataset.previewReady = "true";
  if (!video.paused && !video.ended) {
    time.value = String(video.currentTime);
    scheduleDraw();
  }
};

function scheduleDraw(): void {
  if (animation === undefined) animation = window.requestAnimationFrame(draw);
}

for (const control of [yaw, pitch]) control.addEventListener("input", scheduleDraw);
time.addEventListener("input", () => { if (output) video.currentTime = time.valueAsNumber; });
for (const event of ["loadeddata", "seeked", "play", "pause", "ended"]) video.addEventListener(event, scheduleDraw);
video.addEventListener("loadedmetadata", () => { time.max = String(video.duration); time.value = "0"; });
video.addEventListener("error", () => {
  if (output) { close(); status.textContent = "The verified export could not be decoded."; }
});
canvas.addEventListener("webglcontextlost", (event) => {
  event.preventDefault();
  viewport = undefined;
  close();
  status.textContent = "WebGL was lost. Preview unavailable.";
});
canvas.addEventListener("webglcontextrestored", () => { status.textContent = "WebGL restored. Open the export again."; });
video.addEventListener("play", () => { play.textContent = "Pause"; });
for (const event of ["pause", "ended"]) video.addEventListener(event, () => { play.textContent = "Play"; });
play.addEventListener("click", () => {
  if (!video.paused) video.pause();
  else {
    const playingUrl = url;
    void video.play().catch(() => {
      if (playingUrl === url) status.textContent = "The browser could not play the verified export.";
    });
  }
});
field("spatial-close").addEventListener("click", () => { close(); status.textContent = "Preview closed."; exportId.focus(); });
window.addEventListener("pagehide", close);

const auth = configureDevOidcConnection({
  loginButton,
  status,
  onSession: async (session) => {
    const response = await fetch(`${window.location.origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(session)}` },
      credentials: "omit", redirect: "error", cache: "no-store",
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const context: unknown = await response.json();
    if (!context || typeof context !== "object" || (context as { scope?: unknown }).scope !== "DEV_ONLY") throw new TypeError("Host returned an invalid DEV_ONLY context.");
    oidcSession = session;
    open.disabled = false;
    disconnectButton.disabled = false;
    status.textContent = "Connected to local DEV_ONLY host. Opening an export remains subject to current owner and artifact permissions.";
  },
  onExpired: () => {
    close(); oidcSession = null; open.disabled = true; disconnectButton.disabled = true;
    status.textContent = "Signed-in access token expired. Sign in again.";
  },
});

disconnectButton.addEventListener("click", () => {
  auth.clear(); close(); oidcSession = null; open.disabled = true; disconnectButton.disabled = true;
  status.textContent = "Disconnected. The in-memory OIDC session was cleared.";
  if (!loginButton.hidden) loginButton.focus();
});

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (open.disabled) return;
  close();
  const id = exportId.value.trim();
  if (!oidcSession || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(id)) {
    status.textContent = "Sign in with the configured identity provider and enter an exact export ID.";
    return;
  }
  const controller = new AbortController();
  const { signal } = controller;
  opening = controller;
  open.disabled = true;
  status.textContent = "Reading the owner’s registered export…";
  try {
    const response = await fetch(`/dev/v1/spatial/exports/${encodeURIComponent(id)}`, {
      headers: { Authorization: `Bearer ${await auth.accessTokenFor(oidcSession)}`, Accept: "application/json" },
      credentials: "omit", redirect: "error", cache: "no-store", signal,
    });
    signal.throwIfAborted();
    if (!response.ok) {
      status.textContent = `The owner did not provide the export (${response.status}). Preview unavailable.`;
      return;
    }
    const registered = readSpatialExport(await response.json(), id);
    signal.throwIfAborted();
    if (!registered) {
      status.textContent = "The export did not contain a verified supported 360 projection. Preview unavailable.";
      return;
    }
    const content = await readVerifiedContent({
      readArtifactContent: createDevArtifactContentClient({
        origin: window.location.origin,
        bearerToken: () => oidcSession ? auth.accessTokenFor(oidcSession) : "",
        fetch: (input, init) => fetch(input, { ...init, signal }),
      }),
    }, registered.artifact);
    signal.throwIfAborted();
    try { viewport ??= createSpatialViewport(canvas); }
    catch { status.textContent = "WebGL is unavailable in this browser."; return; }
    yaw.value = String(registered.yaw);
    pitch.value = String(registered.pitch);
    url = URL.createObjectURL(new Blob([content.bytes as BlobPart], { type: content.contentType }));
    output = registered;
    field("spatial-source").textContent = `${registered.source.artifactId}@${registered.source.artifactVersionId}`;
    field("spatial-source-digest").textContent = registered.source.sha256;
    field("spatial-frame-count").textContent = String(registered.timing.frameCount);
    field("spatial-pts").textContent = `${registered.timing.firstPtsMicros} to ${registered.timing.lastPtsMicros} µs`;
    field("spatial-time-bases").textContent = `${registered.timing.sourceTimeBase} / ${registered.timing.outputTimeBase}`;
    preview.hidden = false;
    video.src = url;
    status.textContent = "Registered video and projection verified.";
  } catch {
    if (signal.aborted) return;
    close();
    status.textContent = "The registered export could not be verified. Preview unavailable.";
  } finally {
    if (opening === controller) {
      opening = undefined;
      open.disabled = false;
    }
  }
});
