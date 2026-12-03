import { readVerifiedContent } from "@audio-video/ui/screens";
import { createDevArtifactContentClient } from "./dev-artifact-content-client";
import { readSpatialExport, type SpatialExport } from "./dev-spatial-export";
import { createSpatialViewport } from "./dev-spatial-viewport";

const field = <T extends HTMLElement>(id: string): T => document.getElementById(id) as T;
const form = field<HTMLFormElement>("spatial-open");
const bearer = field<HTMLInputElement>("spatial-token");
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

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (open.disabled) return;
  close();
  const id = exportId.value.trim();
  const token = bearer.value.trim();
  bearer.value = "";
  if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(id) || !token || token.startsWith("Bearer ")) {
    status.textContent = "Enter an exact export ID and a raw DEV_ONLY bearer token.";
    return;
  }
  const controller = new AbortController();
  const { signal } = controller;
  opening = controller;
  open.disabled = true;
  status.textContent = "Reading the owner’s registered export…";
  try {
    const response = await fetch(`/dev/v1/spatial/exports/${encodeURIComponent(id)}`, {
      headers: { Authorization: `Bearer ${token}`, Accept: "application/json" },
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
        bearerToken: () => token,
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
